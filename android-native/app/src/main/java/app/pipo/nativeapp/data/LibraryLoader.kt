package app.pipo.nativeapp.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * 用户库聚合 —— 把所有歌单的 tracks 合并成一个 library，用于本地召回管线。
 * 网易云歌单与云盘全量读取；QQ 音乐等其它平台的歌单在后台按歌单抽样读取后并入。
 *
 * 缓存策略：
 *   - 第一次调用：拉所有歌单的 tracks（仓库内存层会按需拉网或拿 cache）
 *   - 后续调用：直接复用上次结果（除非主动 invalidate）
 *   - 用 trackId 去重，跨歌单出现的同一首只保留一份
 */
class LibraryLoader(private val repository: PipoRepository) {

    private data class CacheEntry(
        val revision: Long,
        val generation: Long,
        val tracks: List<NativeTrack>,
        val complete: Boolean,
        val loadedAt: Long,
    )

    private data class LibraryLoad(
        val tracks: List<NativeTrack>,
        val complete: Boolean,
    )

    private data class SourceLoad(
        val tracks: List<NativeTrack>,
        val complete: Boolean,
    )

    private val cacheLock = Any()
    private var cached: CacheEntry? = null
    private var invalidationGeneration = 0L
    private val loadMutex = Mutex()
    private val playlistLoadSemaphore = Semaphore(TRACKS_LOAD_CONCURRENCY)

    suspend fun library(forceRefresh: Boolean = false): List<NativeTrack> {
        if (!forceRefresh) {
            cachedFor(repository.libraryRevision.first())?.let { return withUnifiedTracks(it, otherProviderTracks()) }
            if (PipoGraph.music.library.state.value.playlists.any { it.tracks.isNotEmpty() }) {
                // The unified library can answer right away, but it only holds favorites and opened
                // playlists. The full NetEase read (every playlist + cloud disk) still runs once in
                // the background and is awaited briefly, instead of never running after a cold start.
                val full = try {
                    withTimeoutOrNull(FAST_PATH_WAIT_MS) { backgroundFullLoad().await() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                return withUnifiedTracks(full ?: synchronized(cacheLock) { cached?.tracks.orEmpty() }, otherProviderTracks())
            }
        }
        return withUnifiedTracks(loadFull(forceRefresh), otherProviderTracks())
    }

    private fun backgroundFullLoad(): Deferred<List<NativeTrack>> = synchronized(cacheLock) {
        fullLoad?.takeIf { it.isActive } ?: backgroundScope.async { loadFull(forceRefresh = false) }.also { fullLoad = it }
    }

    private suspend fun loadFull(forceRefresh: Boolean): List<NativeTrack> = loadMutex.withLock {
        while (true) {
            val loadRevision = repository.libraryRevision.first()
            if (!forceRefresh) cachedFor(loadRevision)?.let { return@withLock it }
            val loadGeneration = synchronized(cacheLock) { invalidationGeneration }
            val load = loadLibrary()
            val tracks = load.tracks
            // A like/add/delete may have changed the library while its playlists were being
            // aggregated. Retry instead of publishing an old snapshot to recommendation.
            if (loadRevision != repository.libraryRevision.first()) continue
            val committed = synchronized(cacheLock) {
                if (loadGeneration != invalidationGeneration) false else {
                    // Incomplete or empty reads are kept briefly too, so an account with no
                    // playlists (or one failing playlist) is not re-read on every call.
                    cached = CacheEntry(loadRevision, loadGeneration, tracks,
                        complete = load.complete && tracks.isNotEmpty(), loadedAt = android.os.SystemClock.elapsedRealtime())
                    true
                }
            }
            if (committed) return@withLock tracks
        }
        error("unreachable")
    }

    private suspend fun loadLibrary(): LibraryLoad {
        var playlists = readPlaylists()
        var playlistMembershipComplete = true
        if (playlists.isEmpty()) {
            playlistMembershipComplete = try {
                repository.refreshAccount()
                repository.refreshPlaylistsForBrowse()
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            playlists = readPlaylists()
        }
        return coroutineScope {
            val deferred = playlists.map { p ->
                async {
                    playlistLoadSemaphore.withPermit {
                        try {
                            val tracks = repository.tracksForPlaylist(p.id)
                            SourceLoad(tracks, tracks.size >= p.trackCount)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            SourceLoad(emptyList(), complete = false)
                        }
                    }
                }
            }
            val cloudDeferred = async {
                try {
                    SourceLoad(repository.cloudDiskTracksForBrowse(), complete = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    SourceLoad(emptyList(), complete = false)
                }
            }
            val seen = HashSet<String>()
            val out = ArrayList<NativeTrack>()
            var complete = playlistMembershipComplete
            deferred.forEach { d ->
                val source = d.await()
                complete = complete && source.complete
                source.tracks.forEach { t ->
                    if (seen.add(t.id)) out.add(t)
                }
            }
            val cloud = cloudDeferred.await()
            complete = complete && cloud.complete
            cloud.tracks.forEach { t ->
                if (seen.add(t.id)) out.add(t)
            }
            LibraryLoad(out, complete)
        }
    }

    private suspend fun readPlaylists(): List<PipoPlaylist> = try {
        repository.playlists.first()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    private fun cachedFor(revision: Long): List<NativeTrack>? = synchronized(cacheLock) {
        cached?.takeIf {
            it.revision == revision && it.generation == invalidationGeneration &&
                (it.complete || android.os.SystemClock.elapsedRealtime() - it.loadedAt < PARTIAL_CACHE_TTL_MS)
        }?.tracks
    }

    private fun withUnifiedTracks(tracks: List<NativeTrack>, otherProviders: List<NativeTrack>): List<NativeTrack> {
        val library = PipoGraph.music.library
        return RecordingMatcher.displayTracks(
            (tracks + library.state.value.playlists.flatMap { it.tracks } + otherProviders).map(library::annotate),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun peek(): List<NativeTrack> = withUnifiedTracks(
        synchronized(cacheLock) { cached?.tracks.orEmpty() },
        synchronized(cacheLock) {
            // getCompleted() rethrows a failed load; peek must never throw.
            otherLoad?.deferred?.takeIf { it.isCompleted && it.getCompletionExceptionOrNull() == null }?.getCompleted()?.tracks
        }.orEmpty(),
    )

    fun invalidate() = synchronized(cacheLock) {
        invalidationGeneration += 1L
        cached = null
        otherLoad = null
    }

    /** [failed] means a playlist directory could not be read, unlike an account that has no playlists. */
    private class OtherProviderResult(val tracks: List<NativeTrack>, val failed: Boolean)
    private class OtherProviderLoad(val accountKey: String, val startedAt: Long, val deferred: Deferred<OtherProviderResult>)
    private var otherLoad: OtherProviderLoad? = null
    private var fullLoad: Deferred<List<NativeTrack>>? = null
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val otherPlaylistSemaphore = Semaphore(TRACKS_LOAD_CONCURRENCY)

    /**
     * Playlists on non-NetEase catalogs (QQ Music created + collected lists). Read in the background
     * with a bounded sample per playlist; callers wait briefly and otherwise get it on the next call.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun otherProviderTracks(): List<NativeTrack> {
        val providers = PipoGraph.music.providers.filter {
            it.id != MusicProviders.NETEASE && it.capabilities.library && it.connection.value.account != null
        }
        if (providers.isEmpty()) return emptyList()
        val accountKey = providers.joinToString(",") { "${it.id}:${it.connection.value.account?.id}" }
        val now = System.currentTimeMillis()
        val load = synchronized(cacheLock) {
            otherLoad?.takeIf { loaded ->
                // A failed directory read is retried sooner; an empty library is a real answer.
                val failed = loaded.deferred.isCompleted &&
                    (loaded.deferred.getCompletionExceptionOrNull() != null || loaded.deferred.completedFailed())
                loaded.accountKey == accountKey &&
                    now - loaded.startedAt < if (failed) OTHER_PROVIDER_RETRY_MS else OTHER_PROVIDER_TTL_MS
            }?.deferred
                ?: backgroundScope.async { loadOtherProviders(providers) }
                    .also { otherLoad = OtherProviderLoad(accountKey, now, it) }
        }
        return try {
            withTimeoutOrNull(OTHER_PROVIDER_WAIT_MS) { load.await() }?.tracks.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun Deferred<OtherProviderResult>.completedFailed(): Boolean = getCompleted().failed

    private suspend fun loadOtherProviders(providers: List<MusicProvider>): OtherProviderResult = coroutineScope {
        var failed = false
        val tracks = providers.map { provider ->
            async {
                val playlists = try {
                    provider.playlistCatalog().playlists.filter { it.trackCount > 0 }.take(OTHER_PROVIDER_PLAYLIST_LIMIT)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failed = true
                    emptyList()
                }
                playlists.map { playlist ->
                    async {
                        otherPlaylistSemaphore.withPermit {
                            try {
                                provider.samplePlaylistTracks(playlist, OTHER_PROVIDER_TRACKS_PER_PLAYLIST).items
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                emptyList()
                            }
                        }
                    }
                }.awaitAll().flatten()
            }
        }.awaitAll().flatten().filter { it.musicSource != null }.distinctBy { it.sourceKey }
        OtherProviderResult(tracks, failed)
    }

    companion object {
        private const val TRACKS_LOAD_CONCURRENCY = 4
        private const val OTHER_PROVIDER_TTL_MS = 30L * 60_000L
        private const val OTHER_PROVIDER_RETRY_MS = 2L * 60_000L
        private const val FAST_PATH_WAIT_MS = 3_000L
        private const val PARTIAL_CACHE_TTL_MS = 5L * 60_000L
        private const val OTHER_PROVIDER_WAIT_MS = 2_500L
        private const val OTHER_PROVIDER_PLAYLIST_LIMIT = 40
        private const val OTHER_PROVIDER_TRACKS_PER_PLAYLIST = 300
    }
}
