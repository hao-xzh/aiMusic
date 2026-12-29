package app.pipo.nativeapp.data

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.StabilityDiagnostics
import app.pipo.nativeapp.apple.playbackLookupArtist
import app.pipo.nativeapp.apple.selectPlaybackCatalogMatch
import app.pipo.nativeapp.playback.MediaCacheAudioFiles
import app.pipo.nativeapp.playback.PipoMediaCache
import app.pipo.nativeapp.data.agent.lifecycle.AgentStorageLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/**
 * Repository implementation target for the full native build.
 *
 * Repository implementation backed by the Rust/JNI bridge. The demo repository
 * is kept only as a crash-safe fallback while local machines may not have the
 * native library packaged yet.
 *
 * - netease_qr_start / netease_qr_check
 * - netease_account / netease_user_playlists / netease_playlist_detail
 * - netease_song_urls / netease_song_lyric / netease_cloud_lyric
 * - audio_cache_* / audio_get_features
 * - ai_get_config / ai_set_provider / ai_set_api_key / ai_set_model
 */
@androidx.annotation.OptIn(UnstableApi::class)
class RustBridgeRepository(
    private val bridge: RustPipoBridge,
    private val appContext: Context? = null,
    private val fallback: PipoRepository = EmptyPipoRepository(),
) : PipoRepository {
    private val settingsStore = appContext?.let(::LocalSettingsStore)
    private val playlistCache = appContext?.let(::PlaylistCacheStore)
    private val reliableLyricsSource = appContext?.let(::ReliableLyricsSource)
    private val accountState = MutableStateFlow<PipoAccount?>(null)
    private val accountRequestSequence = AtomicLong(0L)
    private val playlistState = MutableStateFlow<List<PipoPlaylist>>(emptyList())
    private val libraryRevisionState = MutableStateFlow(0L)
    override val libraryRevision: Flow<Long> = libraryRevisionState.asStateFlow()
    private val invalidatedPlaylistIds = mutableSetOf<Long>()
    private val favoriteSongsState = MutableStateFlow(FavoriteSongsState())
    override val favoriteSongs: StateFlow<FavoriteSongsState> = favoriteSongsState.asStateFlow()
    private var favoriteRefreshRequested = false
    private var favoriteRefreshGeneration: Long? = null
    private var favoriteMutationRevision = 0L
    private val favoriteChanges = mutableMapOf<Long, Pair<Long, Boolean>>()
    /** 网盘曲目 Flow —— init 从磁盘 cache 恢复，cloudDiskTracks 加载后 emit。让
     *  DistillLibrary 把 cover-flow 那一页的 cover / count 跨重挂载持久化。 */
    private val cloudTracksState = MutableStateFlow<List<NativeTrack>>(emptyList())
    private var cloudLibraryLoaded = false
    private val audioCacheStatsState = MutableStateFlow(AudioCacheStats(0, 0, 0))
    private val aiConfigState = MutableStateFlow(AiConfigView(activeProvider = "", providers = emptyList()))
    private val aiConfigLoadMutex = Mutex()
    @Volatile private var aiConfigTrusted = false

    /** 当前缓存快照是否过期 —— refreshPlaylists 决定要不要后台 revalidate */
    @Volatile
    private var cacheStale: Boolean = false

    /** 上次缓存对应的 userId —— refreshAccount 拿到当前 userId 后比对，不一致就清缓存换账号 */
    @Volatile
    private var cachedUserId: Long? = null

    /** 曲目内存缓存：playlistId → tracks。按访问顺序保存，用于整体歌单 LRU。 */
    private val tracksCacheLock = Any()
    private val tracksMemoryCache = LinkedHashMap<Long, List<NativeTrack>>(
        MAX_CACHED_PLAYLISTS,
        0.75f,
        true,
    )
    private val cloudSearchMatchLock = Any()
    private val cloudSearchMatchCache = mutableMapOf<String, NativeTrack>()
    private val cacheRecoveryLock = Any()
    private var cacheRecoveryApplied = false
    private val cacheGenerationLock = Any()
    private var cacheGeneration = 0L
    private val cacheRecoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheRecovery = cacheRecoveryScope.async {
        playlistCache?.load()?.also(::applyRecoveredSnapshot)
    }

    override val account: StateFlow<PipoAccount?> = accountState.asStateFlow()
    override val playlists: Flow<List<PipoPlaylist>> = playlistState.asStateFlow()
    override val cloudTracks: Flow<List<NativeTrack>> = cloudTracksState.asStateFlow()
    override val distillState: Flow<DistillState> = fallback.distillState
    override val settings: StateFlow<NativeSettings> = settingsStore?.settings ?: fallback.settings
    override val audioCacheStats: Flow<AudioCacheStats> = audioCacheStatsState.asStateFlow()
    override val aiConfig: Flow<AiConfigView> = aiConfigState.asStateFlow()

    private fun nextAccountRequest(): Long = synchronized(cacheGenerationLock) {
        accountRequestSequence.incrementAndGet()
    }

    override suspend fun refreshAccount() = refreshAccountInternal(reportFailure = false)

    override suspend fun refreshAccountForBrowse() = refreshAccountInternal(reportFailure = true)

    private suspend fun refreshAccountInternal(reportFailure: Boolean) {
        val accountRequest = nextAccountRequest()
        awaitCacheRecovery()
        val requestGeneration = currentCacheGeneration()
        val acc = try {
            bridge.neteaseAccount()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (reportFailure) throw e
            return
        }
        val reset = synchronized(cacheGenerationLock) {
            if (requestGeneration != cacheGeneration || accountRequest != accountRequestSequence.get()) return
            accountState.value = acc
            // 账号提交与缓存失效必须原子完成，不能在锁外清掉后来的账号结果。
            val newUserId = acc?.userId
            val oldUserId = cachedUserId
            if (
                (newUserId == null && (oldUserId != null || playlistState.value.isNotEmpty())) ||
                (newUserId != null && oldUserId != null && newUserId != oldUserId)
            ) clearAccountCachesLocked() else null
        }
        reset?.completion?.await()
        scheduleFavoriteSongsRefresh()
    }

    override suspend fun logout() {
        nextAccountRequest()
        awaitCacheRecovery()
        safe({ bridge.neteaseLogout() }, { Unit })
        clearAccountCaches(clearAccountState = true)
    }

    override suspend fun startQrLogin(): QrLoginStart {
        // 不走 safe() —— 之前 safe 吞掉异常返回空 fallback,UI 拿到空二维码 + 泛文案
        // "Login bridge unavailable",根因(网络 / JNI / cookie / 风控)完全看不到。
        // 这里直接抛,让 LoginScreen.runQrFlow 用 runCatching 拿到异常信息显示。
        try {
            return bridge.neteaseQrStart()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw e
        }
    }

    override suspend fun checkQrLogin(key: String): QrLoginStatus {
        try {
            return bridge.neteaseQrCheck(key).also {
                if (it.code == 803) nextAccountRequest()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // checkQrLogin 在轮询里被频繁调,这里返回带异常文案的 status,而不是 throw,
            // 让轮询循环能优雅退出 + 显示信息
            return QrLoginStatus(code = -1, message = "${e.javaClass.simpleName}: ${e.message ?: "bridge error"}")
        }
    }

    override suspend fun sendPhoneCaptcha(phone: String, countryCode: Int): CaptchaSentStatus {
        return bridge.neteaseCaptchaSent(phone, countryCode)
    }

    override suspend fun verifyPhoneCaptcha(
        phone: String,
        captcha: String,
        countryCode: Int,
    ): CaptchaSentStatus {
        return bridge.neteaseCaptchaVerify(phone, captcha, countryCode)
    }

    override suspend fun loginWithPhone(
        phone: String,
        captcha: String,
        countryCode: Int,
    ): PhoneLoginStatus {
        return bridge.neteasePhoneLogin(phone, captcha, countryCode).also {
            if (it.code == 200) nextAccountRequest()
        }
    }

    override suspend fun refreshPlaylists() = refreshPlaylistsInternal(reportFailure = false)

    override suspend fun refreshPlaylistsForBrowse() = refreshPlaylistsInternal(reportFailure = true)

    private suspend fun refreshPlaylistsInternal(reportFailure: Boolean) {
        awaitCacheRecovery()
        val accountRequest = accountRequestSequence.get()
        var requestGeneration = currentCacheGeneration()
        var requestLibraryRevision = libraryRevisionState.value
        // stale-while-revalidate 的**正确**做法:UI 已经从 init 时的 cache 看到内容了,
        // 这里**总是后台拉网**覆盖。
        //
        // 之前的 `if (haveMemory && !cacheStale) return` 是错的 —— 只要冷启动时缓存
        // 不到 24h,refreshPlaylists 永远短路,网易云那边新建/改名/换封面的歌单
        // app 重启都看不到。用户感受是"歌单始终不更新"。
        val fresh = safe(
            {
                val account = accountState.value ?: bridge.neteaseAccount()
                val reset = synchronized(cacheGenerationLock) {
                    if (requestGeneration != cacheGeneration || accountRequest != accountRequestSequence.get()) return@safe emptyList()
                    accountState.value = account
                    if (account != null && cachedUserId != null && cachedUserId != account.userId) {
                        clearAccountCachesLocked().also { requestLibraryRevision = libraryRevisionState.value }
                    } else null
                }
                if (reset != null) {
                    // 只能持有本次清理产生的 epoch，不能在等待后认领 logout 的新 epoch。
                    requestGeneration = reset.generation
                    reset.completion?.await()
                }
                account?.let { bridge.neteaseUserPlaylists(it.userId) }.orEmpty()
            },
            { emptyList() },
            reportFailure = reportFailure,
        )
        if (fresh.isNotEmpty()) {
            synchronized(cacheGenerationLock) {
                if (requestGeneration != cacheGeneration || requestLibraryRevision != libraryRevisionState.value) return
                // 用 updateTime 对比精准 invalidate:网易云对每张歌单维护 updateTime,
                // 同一 id 的歌单 updateTime 变了 = tracks 也可能变了,旧 cache 不可信。
                // 不变的 → cache 仍可复用,省一次 tracksForPlaylist 网络往返。
                val oldByIdTime = playlistState.value.associate { it.id to it.updateTime }
                val tracksSnapshot = synchronized(tracksCacheLock) {
                    for (p in fresh) {
                        val oldTime = oldByIdTime[p.id]
                        if (oldTime != null && p.updateTime != null && oldTime != p.updateTime) {
                            tracksMemoryCache.remove(p.id)
                        }
                    }
                    // 删掉已经不在用户账号下的歌单(用户在网易云端删了/取关了)。
                    // 网盘 sentinel(CLOUD_DISK_PLAYLIST_ID)不是真实歌单，永远不在 freshIds 里，
                    // 必须显式保留——否则每次 refresh 都连带把网盘 in-memory + 落盘 cache 误删，
                    // 进网盘页只能重新拉网（其它歌单 id 在 freshIds 里所以静默更新正常）。
                    val freshIds = fresh.mapTo(HashSet()) { it.id }
                    freshIds.add(CLOUD_DISK_PLAYLIST_ID)
                    tracksMemoryCache.keys.retainAll(freshIds)
                    tracksSnapshotLocked()
                }
                val libraryChanged = playlistState.value != fresh
                playlistState.value = fresh
                if (libraryChanged) libraryRevisionState.value += 1L
                cacheStale = false
                val uid = accountState.value?.userId
                if (uid != null) {
                    cachedUserId = uid
                    playlistCache?.save(uid, fresh, tracksSnapshot)
                }
            }
            scheduleFavoriteSongsRefresh()
        }
    }

    override fun requestFavoriteSongsRefresh() {
        synchronized(cacheGenerationLock) {
            // An app-entry request and a retry may arrive together; share the active read.
            if (favoriteRefreshGeneration == cacheGeneration) return
            favoriteRefreshRequested = true
        }
        scheduleFavoriteSongsRefresh()
    }

    private fun favoritePlaylist(): PipoPlaylist? {
        val userId = accountState.value?.userId ?: return null
        val own = playlistState.value.filter { it.userId == null || it.userId == userId }
        return own.firstOrNull { it.specialType == 5 }
            ?: own.firstOrNull { it.name == "我喜欢的音乐" || it.name.endsWith("喜欢的音乐") }
    }

    private fun scheduleFavoriteSongsRefresh() {
        synchronized(cacheGenerationLock) {
            if (!favoriteRefreshRequested || favoriteRefreshGeneration == cacheGeneration) return
            val userId = accountState.value?.userId ?: return
            val playlist = favoritePlaylist() ?: return
            val generation = cacheGeneration
            val mutationRevision = favoriteMutationRevision
            favoriteRefreshRequested = false
            favoriteRefreshGeneration = generation
            val previous = favoriteSongsState.value.takeIf { it.userId == userId }
                ?: FavoriteSongsState(userId = userId)
            favoriteSongsState.value = previous.copy(isRefreshing = true, errorMessage = null)
            cacheRecoveryScope.launch {
                val startedAt = System.currentTimeMillis()
                DiagnosticsLogStore.record("library", "favorite_snapshot_start")
                try {
                    val ids = bridge.neteasePlaylistSongIds(playlist.id).toMutableSet()
                    val membershipChanged = synchronized(cacheGenerationLock) {
                        if (generation != cacheGeneration || accountState.value?.userId != userId) return@launch
                        val before = favoriteSongsState.value
                        val previousIds = before.songIds?.toMutableSet()?.apply {
                            before.changedSongs.forEach { (id, like) -> if (like) add(id) else remove(id) }
                        } ?: synchronized(tracksCacheLock) {
                            tracksMemoryCache[playlist.id]?.mapNotNullTo(HashSet()) { it.neteaseId }
                        }
                        // A slow app-entry read must not undo a later confirmed like/unlike.
                        favoriteChanges.forEach { (id, change) ->
                            if (change.first > mutationRevision) {
                                if (change.second) ids.add(id) else ids.remove(id)
                            }
                        }
                        favoriteSongsState.value = FavoriteSongsState(
                            userId = userId, songIds = ids, pendingSongs = before.pendingSongs,
                        )
                        favoriteChanges.entries.removeAll { it.value.first <= mutationRevision }
                        previousIds != null && previousIds != ids
                    }
                    // Changes made outside this app must also invalidate library/taste inputs.
                    if (membershipChanged) publishLibraryMutation(userId, generation, setOf(playlist.id))
                    DiagnosticsLogStore.record("library", "favorite_snapshot_loaded", mapOf(
                        "count" to ids.size, "elapsedMs" to (System.currentTimeMillis() - startedAt),
                    ))
                } catch (e: CancellationException) {
                    synchronized(cacheGenerationLock) {
                        if (generation == cacheGeneration) {
                            favoriteSongsState.value = favoriteSongsState.value.copy(isRefreshing = false)
                        }
                    }
                    throw e
                } catch (e: Exception) {
                    synchronized(cacheGenerationLock) {
                        if (generation == cacheGeneration && accountState.value?.userId == userId) {
                            favoriteSongsState.value = favoriteSongsState.value.copy(
                                isRefreshing = false, errorMessage = "暂时无法更新收藏状态，请重试",
                            )
                        }
                    }
                    DiagnosticsLogStore.record("library", "favorite_snapshot_failed", mapOf("errorType" to e.javaClass.simpleName))
                } finally {
                    synchronized(cacheGenerationLock) {
                        if (favoriteRefreshGeneration == generation) favoriteRefreshGeneration = null
                    }
                }
            }
        }
    }

    private fun publishFavoriteChange(userId: Long?, generation: Long, ids: List<Long>, like: Boolean) {
        synchronized(cacheGenerationLock) {
            if (userId == null || generation != cacheGeneration || accountState.value?.userId != userId) return
            favoriteMutationRevision += 1L
            ids.forEach { favoriteChanges[it] = favoriteMutationRevision to like }
            val previous = favoriteSongsState.value.takeIf { it.userId == userId }
                ?: FavoriteSongsState(userId = userId)
            favoriteSongsState.value = previous.copy(changedSongs = previous.changedSongs + ids.associateWith { like })
        }
    }

    override suspend fun tracksForPlaylist(playlistId: Long, forceRefresh: Boolean): List<NativeTrack> {
        awaitCacheRecovery()
        val requestGeneration = currentCacheGeneration()
        val requestLibraryRevision = libraryRevisionState.value
        // 网盘 sentinel 不是真实 NetEase 歌单，neteasePlaylistTracks(-1) 拿不到东西——
        // 路由到 cloudDiskTracks（同样命中 tracksMemoryCache[sentinel] 缓存）。让 AI 的
        // play_playlist / get_playlist_tracks 和蒸馏 DistillEngine 都能把"我的网盘"当普通歌单用。
        if (playlistId == CLOUD_DISK_PLAYLIST_ID) return cloudDiskTracks(forceRefresh)
        if (!forceRefresh) {
            synchronized(tracksCacheLock) {
                tracksMemoryCache[playlistId]
            }?.let {
                DiagnosticsLogStore.record(
                    area = "library",
                    event = "playlist_tracks_cache_hit",
                    fields = mapOf("playlistId" to playlistId, "count" to it.size),
                )
                return it
            }
        } else {
            // Bypass the cache for this read; replace it only after a complete successful response.
            DiagnosticsLogStore.record(
                area = "library",
                event = "playlist_tracks_force_refresh",
                fields = mapOf("playlistId" to playlistId),
            )
        }
        val expectedCount = synchronized(cacheGenerationLock) {
            if (playlistId in invalidatedPlaylistIds) null
            else playlistState.value.firstOrNull { it.id == playlistId }?.trackCount
        }
        val fresh = try {
            bridge.neteasePlaylistTracks(playlistId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (forceRefresh) throw e
            val fallbackTracks = runCatching { fallback.tracksForPlaylist(playlistId) }.getOrDefault(emptyList())
            DiagnosticsLogStore.record(
                area = "library",
                event = "playlist_tracks_fetch_failed",
                fields = mapOf(
                    "playlistId" to playlistId,
                    "expectedCount" to expectedCount,
                    "fallbackCount" to fallbackTracks.size,
                    "errorType" to e::class.java.simpleName,
                    "message" to e.message,
                ),
            )
            if (fallbackTracks.isNotEmpty()) fallbackTracks else throw e
        }
        if (fresh.isEmpty()) {
            val suspiciousEmpty = expectedCount != null && expectedCount > 0
            DiagnosticsLogStore.record(
                area = "library",
                event = if (suspiciousEmpty) "playlist_tracks_fetch_empty_suspect" else "playlist_tracks_fetch_empty",
                fields = mapOf(
                    "playlistId" to playlistId,
                    "expectedCount" to expectedCount,
                ),
            )
            if (suspiciousEmpty) {
                throw IllegalStateException("Playlist $playlistId expected $expectedCount tracks but detail returned empty")
            }
        }
        run {
            DiagnosticsLogStore.record(
                area = "library",
                event = "playlist_tracks_fetch_ok",
                fields = mapOf(
                    "playlistId" to playlistId,
                    "expectedCount" to expectedCount,
                    "count" to fresh.size,
                ),
            )
            synchronized(cacheGenerationLock) {
                if (requestGeneration == cacheGeneration && requestLibraryRevision == libraryRevisionState.value) {
                    invalidatedPlaylistIds.remove(playlistId)
                    val tracksSnapshot = synchronized(tracksCacheLock) {
                        cacheTracksLocked(playlistId, fresh)
                        tracksSnapshotLocked()
                    }
                    // 拉到新一张歌单 tracks 后，把整个 in-memory cache 重新落盘
                    // （save 内部异步 IO，不阻塞调用方）
                    val uid = accountState.value?.userId ?: cachedUserId
                    val playlists = playlistState.value
                    if (uid != null && playlists.isNotEmpty()) {
                        playlistCache?.save(uid, playlists, tracksSnapshot)
                    }
                }
            }
        }
        return fresh
    }

    override fun cachedTracksFor(playlistId: Long): List<NativeTrack>? =
        synchronized(tracksCacheLock) { tracksMemoryCache[playlistId] }

    override suspend fun cloudDiskTracks(forceRefresh: Boolean): List<NativeTrack> =
        cloudDiskTracksInternal(forceRefresh, reportFailure = false)

    override suspend fun cloudDiskTracksForBrowse(forceRefresh: Boolean): List<NativeTrack> =
        cloudDiskTracksInternal(forceRefresh, reportFailure = true)

    private suspend fun cloudDiskTracksInternal(forceRefresh: Boolean, reportFailure: Boolean): List<NativeTrack> {
        awaitCacheRecovery()
        val requestGeneration = currentCacheGeneration()
        // 复用 tracksMemoryCache，用 sentinel ID 走和正常 playlist 一样的缓存/落盘链路。
        // PlaylistCacheStore 用 Long 当 key，负值跟正常 playlistId 永远不会冲突。
        val sentinel = CLOUD_DISK_PLAYLIST_ID
        if (!forceRefresh) {
            synchronized(tracksCacheLock) {
                tracksMemoryCache[sentinel]
            }?.let {
                DiagnosticsLogStore.record(
                    area = "library",
                    event = "cloud_disk_tracks_cache_hit",
                    fields = mapOf("count" to it.size),
                )
                val hydrated = hydrateCloudFirstAvailableCover(it)
                if (hydrated != it) {
                    replaceCloudTracks(hydrated, requestGeneration)
                } else if (cloudTracksState.value !== it) {
                    // 确保 Flow 跟内存 cache 同步（init 已经灌过一次，这里幂等）
                    synchronized(cacheGenerationLock) {
                        if (requestGeneration == cacheGeneration) cloudTracksState.value = it
                    }
                }
                return hydrated
            }
        } else {
            synchronized(cacheGenerationLock) {
                if (requestGeneration == cacheGeneration) {
                    synchronized(tracksCacheLock) { tracksMemoryCache.remove(sentinel) }
                }
            }
            DiagnosticsLogStore.record(area = "library", event = "cloud_disk_tracks_force_refresh")
        }
        val fresh = try {
            bridge.neteaseUserCloudTracks()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DiagnosticsLogStore.record(
                area = "library",
                event = "cloud_disk_tracks_fetch_failed",
                fields = mapOf(
                    "errorType" to e::class.java.simpleName,
                    "message" to e.message,
                ),
            )
            if (reportFailure) throw e
            // 旧播放调用保留兼容 fallback；浏览页必须显示真实失败。
            return runCatching { fallback.cloudDiskTracks(forceRefresh) }.getOrDefault(emptyList())
        }
        val hydratedFresh = hydrateCloudFirstAvailableCover(fresh)
        DiagnosticsLogStore.record(
            area = "library",
            event = "cloud_disk_tracks_fetch_ok",
            fields = mapOf(
                "count" to hydratedFresh.size,
                "availableCover" to hydratedFresh.any { !it.artworkUrl.isNullOrBlank() },
            ),
        )
        replaceCloudTracks(hydratedFresh, requestGeneration)
        return hydratedFresh
    }

    override suspend fun searchTracks(query: String, limit: Int): List<NativeTrack> {
        return try {
            bridge.neteaseSearch(query, limit)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // 搜索不能退回 EmptyPipoRepository：空数组代表服务已成功响应但没有候选。
            throw MusicSearchException(error)
        }
    }

    override suspend fun searchTracksPage(query: String, limit: Int, offset: Int): List<NativeTrack> {
        return try {
            bridge.neteaseSearchPage(query, limit, offset)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw MusicSearchException(error)
        }
    }

    override suspend fun dailyRecommendedTracks(): List<NativeTrack> {
        return recommendationTracks { bridge.neteaseDailyRecommendedTracks() }
    }

    override suspend fun personalFmTracks(): List<NativeTrack> {
        return recommendationTracks { bridge.neteasePersonalFmTracks() }
    }

    override suspend fun similarTracks(trackId: Long): List<NativeTrack> {
        return recommendationTracks { bridge.neteaseSimilarTracks(trackId) }
    }

    private suspend fun recommendationTracks(load: suspend () -> List<NativeTrack>): List<NativeTrack> {
        return try {
            load()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw MusicSearchException(error)
        }
    }

    override suspend fun songUrls(ids: List<Long>, level: String): List<NativeSongUrl> {
        return safe({ bridge.neteaseSongUrls(ids, level) }, { fallback.songUrls(ids, level) })
    }

    private data class LyricKey(
        val generation: Long, val id: String, val source: String?, val title: String?, val artist: String?,
        val appleReference: NativeTrack?,
    )

    private class LyricLoad(
        val preview: CompletableDeferred<List<PipoLyricLine>>,
        val result: Deferred<List<PipoLyricLine>>,
        var readers: Int = 0,
    )

    private val lyricLoads = mutableMapOf<LyricKey, LyricLoad>()

    override suspend fun lyricsForTrack(trackId: String): List<PipoLyricLine> =
        sharedLyrics(trackId, cachedCloudTrackFor(trackId))

    override suspend fun lyricsForTrack(track: NativeTrack): List<PipoLyricLine> =
        sharedLyrics(track.id, track)

    override suspend fun lyricsForPlayback(
        track: NativeTrack, onPreview: (List<PipoLyricLine>) -> Unit,
    ): List<PipoLyricLine> = sharedLyrics(track.id, track, onPreview)

    // 前台、后台服务和智能切歌共享正在进行的请求，最后一位读者离开才取消。
    private suspend fun sharedLyrics(
        trackId: String, track: NativeTrack?, onPreview: ((List<PipoLyricLine>) -> Unit)? = null,
    ): List<PipoLyricLine> = coroutineScope {
        // A late album ID, duration or verified alternate is a new lookup, even if title and artist did not change.
        val appleReference = track?.takeIf { it.musicSource?.providerId == MusicProviders.APPLE }
            ?.copy(artworkUrl = null)
        val key = LyricKey(currentCacheGeneration(), trackId, track?.sourceKey, track?.title, track?.artist, appleReference)
        val load = synchronized(lyricLoads) {
            lyricLoads.getOrPut(key) {
                val preview = CompletableDeferred<List<PipoLyricLine>>()
                val result = cacheRecoveryScope.async {
                    loadLyricsForTrack(trackId, track) { lines -> preview.complete(lines) }
                }
                LyricLoad(preview, result)
            }.also { it.readers++ }
        }
        val observer = if (onPreview != null) launch {
            val lines = load.preview.await()
            if (!load.result.isCompleted) onPreview(lines)
        } else null
        try {
            load.result.await()
        } finally {
            observer?.cancel()
            val lastReader = synchronized(lyricLoads) {
                load.readers--
                if (load.readers == 0) lyricLoads.remove(key) else null
            }
            lastReader?.result?.cancel()
        }
    }

    override suspend fun refineLyricsAlignment(trackId: String): List<PipoLyricLine>? {
        return reliableLyricsSource?.refineWithAudio(trackId)?.lines?.takeIf(::lyricsAreUsable)
    }

    private suspend fun loadLyricsForTrack(
        trackId: String, metadata: NativeTrack?, onPreview: (List<PipoLyricLine>) -> Unit,
    ): List<PipoLyricLine> {
        if (metadata != null && metadata.musicSource?.providerId == MusicProviders.APPLE) {
            return loadAppleLyrics(metadata, onPreview)
        }
        if (metadata?.musicSource?.providerId?.let { it != MusicProviders.NETEASE } == true) {
            return reliableLyricsSource?.lyricsForTrack(trackId, metadata, onPreview = onPreview)?.lines.orEmpty()
        }
        val cloudTrack = cachedCloudTrackFor(trackId)
        var primaryLines = emptyList<PipoLyricLine>()
        var cloudLines = emptyList<PipoLyricLine>()
        suspend fun nativeCandidates(): List<OnlineLyrics> = coroutineScope {
            val cloud = cloudTrack?.let { async { loadCloudLyricsById(trackId, it) } }
            primaryLines = loadLyricsCandidate(trackId)
            cloudLines = cloud?.await().orEmpty()
            listOfNotNull(
                primaryLines.takeIf(::lyricsAreUsable)?.let { OnlineLyrics("netease", trackId, it) },
                cloudLines.takeIf(::lyricsAreUsable)?.let {
                    OnlineLyrics("netease_cloud", cloudTrack?.neteaseId?.toString() ?: trackId, it)
                },
            )
        }
        if (reliableLyricsSource == null) nativeCandidates()
        else reliableLyricsSource.lyricsForTrack(
            trackId,
            metadata ?: cloudTrack,
            onPreview = onPreview,
            loadNative = ::nativeCandidates,
        )?.takeIf { lyricsAreUsable(it.lines) }?.let { selected ->
            return selected.lines
        }
        fun fallbackVocals(lines: List<PipoLyricLine>, track: NativeTrack?) =
            organizeTimedVocals(LyricSingerLabels.apply(lines, OnlineLyricSupport.artistNames(track?.artist.orEmpty())))
        if (lyricsAreUsable(cloudLines)) return fallbackVocals(cloudLines, cloudTrack)
        if (lyricsAreUsable(primaryLines)) return fallbackVocals(primaryLines, metadata)

        if (cloudTrack == null) return emptyList()
        DiagnosticsLogStore.record(
            area = "lyrics",
            event = "cloud_lyric_primary_unusable",
            fields = mapOf(
                "trackId" to trackId,
                "title" to cloudTrack.title,
                "artist" to cloudTrack.artist,
                "lineCount" to primaryLines.size,
                "nonBlankLineCount" to primaryLines.count { it.text.isNotBlank() },
            ),
        )
        val matched = resolveCloudSearchMatch(trackId, cloudTrack, allowSameId = false) ?: return emptyList()
        val matchedId = matched.neteaseId ?: return emptyList()
        // A search match used for cover art is not automatically a safe lyric recording match.
        if (OnlineLyricSupport.matchScore(
                cloudTrack, matched.title, listOf(matched.artist), matched.album, matched.durationMs,
        ) == null
        ) return emptyList()
        val matchedTrackId = matchedId.toString()
        val matchedPrimaryLines = loadLyricsCandidate(matchedTrackId)
        val matchedNeteaseCandidate = matchedPrimaryLines.takeIf(::lyricsAreUsable)?.let {
            OnlineLyrics("netease", matchedTrackId, it)
        }
        val matchedLines = reliableLyricsSource?.lyricsForTrack(
            matchedTrackId,
            matched,
            listOfNotNull(matchedNeteaseCandidate),
        )?.lines?.takeIf(::lyricsAreUsable) ?: fallbackVocals(matchedPrimaryLines, matched)
        if (lyricsAreUsable(matchedLines)) {
            DiagnosticsLogStore.record(
                area = "lyrics",
                event = "cloud_lyric_match_loaded",
                fields = mapOf(
                    "trackId" to trackId,
                    "matchedId" to matchedId,
                    "title" to cloudTrack.title,
                    "matchedTitle" to matched.title,
                    "matchedArtist" to matched.artist,
                    "lineCount" to matchedLines.size,
                ),
            )
            return matchedLines
        } else {
            DiagnosticsLogStore.record(
                area = "lyrics",
                event = "cloud_lyric_match_empty",
                fields = mapOf(
                    "trackId" to trackId,
                    "matchedId" to matchedId,
                    "title" to cloudTrack.title,
                    "matchedTitle" to matched.title,
                    "matchedArtist" to matched.artist,
                    "lineCount" to matchedLines.size,
                    "nonBlankLineCount" to matchedLines.count { it.text.isNotBlank() },
                ),
            )
        }
        return emptyList()
    }

    private suspend fun loadAppleLyrics(
        track: NativeTrack, onPreview: (List<PipoLyricLine>) -> Unit,
    ): List<PipoLyricLine> {
        val resolver = reliableLyricsSource ?: return emptyList()
        suspend fun resolve(reference: NativeTrack): List<PipoLyricLine> {
            // Release the verified ID to the community index as soon as the catalog agrees.
            // A missing NetEase document does not imply a missing TTML entry for that ID.
            val matchedId = CompletableDeferred<String?>()
            return resolver.lyricsForTrack(track.id, reference, onPreview = onPreview, matchedNeteaseId = matchedId) {
                try {
                    loadAppleNeteaseLyrics(reference) { matchedId.complete(it.toString()) }
                } finally {
                    matchedId.complete(null)
                }
            }?.lines.orEmpty()
        }

        // Start with the session and its cached documents. A metadata retry must never
        // delay a usable preview or replace it with an empty result.
        val usable = track.durationMs > 0L
        if (usable) resolve(track).takeIf { it.isNotEmpty() }?.let { return it }
        if (MusicProviders.APPLE !in settings.value.searchProviderIds) return emptyList()
        val exact = try {
            withTimeoutOrNull(3_000L) { AppleMusicCatalog.lyricReference(track) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val changed = exact != null && (exact.title != track.title || exact.artist != track.artist ||
            exact.album != track.album || exact.durationMs != track.durationMs)
        DiagnosticsLogStore.record("lyrics", "apple_lyric_reference", mapOf(
            "trackId" to track.id, "hasDuration" to usable, "confirmed" to (exact != null), "changed" to changed))
        if (exact == null || !changed || MusicProviders.APPLE !in settings.value.searchProviderIds) return emptyList()
        return resolve(exact)
    }

    private suspend fun loadAppleNeteaseLyrics(track: NativeTrack, onMatch: (Long) -> Unit): List<OnlineLyrics> {
        if (MusicProviders.NETEASE !in settings.value.searchProviderIds) return emptyList()

        suspend fun loadCandidate(id: Long): OnlineLyrics? {
            val trackId = id.toString()
            // The synchronous JNI read can finish after the Apple lyric request stops waiting.
            val read = cacheRecoveryScope.async { loadLyricsCandidate(trackId) }
            val lines = try {
                read.await()
            } finally {
                read.cancel()
            }
            return lines.takeIf {
                lyricsAreUsable(it) && OnlineLyricSupport.usableLyricsDocument(it, track.durationMs)
            }?.let { OnlineLyrics("netease", trackId, it) }
        }

        var lookup = "alternate"
        var inspected = 0
        var matched = false
        val candidates = try {
            withTimeoutOrNull(6_000L) {
                val linkedId = track.alternateSources.firstNotNullOfOrNull { it.neteaseId }
                if (linkedId != null) {
                    withTimeoutOrNull(2_500L) { loadCandidate(linkedId) }
                        ?.let { return@withTimeoutOrNull listOf(it) }
                }

                lookup = "catalog"
                val artist = playbackLookupArtist(track) ?: return@withTimeoutOrNull emptyList()
                val primary = "${track.title} $artist"
                val album = track.album.trim().takeUnless { it.isBlank() || it.equals("Unknown album", true) }
                val queries = listOf(primary, if (album == null) track.title else "$primary $album").distinct()
                val hits = mutableListOf<NativeTrack>()
                for ((index, query) in queries.withIndex()) {
                    if (MusicProviders.NETEASE !in settings.value.searchProviderIds) break
                    if (index > 0) lookup = if (album == null) "title" else "album"
                    hits += searchTracks(query, limit = 30).filter { it.musicSource?.neteaseId != null }
                    inspected = hits.size
                    // Keep earlier hits in the set so a narrower search cannot hide ambiguity.
                    val id = selectPlaybackCatalogMatch(track, hits)?.musicSource?.neteaseId ?: continue
                    matched = true
                    if (id == linkedId || MusicProviders.NETEASE !in settings.value.searchProviderIds) break
                    onMatch(id)
                    return@withTimeoutOrNull listOfNotNull(loadCandidate(id))
                }
                emptyList()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            DiagnosticsLogStore.record(
                area = "lyrics", event = "apple_netease_lyric_fallback",
                fields = mapOf("trackId" to track.id, "lookup" to lookup, "outcome" to "failed",
                    "errorType" to error::class.java.simpleName),
            )
            return emptyList()
        }
        DiagnosticsLogStore.record(
            area = "lyrics", event = "apple_netease_lyric_fallback",
            fields = mapOf("trackId" to track.id, "lookup" to lookup, "inspected" to inspected, "outcome" to when {
                candidates == null -> "timeout"
                candidates.isEmpty() && matched -> "no_document"
                candidates.isEmpty() -> "miss"
                else -> "loaded"
            }),
        )
        return candidates.orEmpty()
    }

    private suspend fun loadLyricsById(trackId: String, outcome: String = "fallback"): List<PipoLyricLine> {
        // NetEase may supply translations independently of the selected original word lyrics.
        val lines = LyricCredits.stripLeading(
            safe({ bridge.neteaseSongLyric(trackId) }, { fallback.lyricsForTrack(trackId) }),
        )
        DiagnosticsLogStore.record(
            area = "lyrics", event = "source_resolve",
            fields = mapOf("trackId" to trackId, "source" to "netease", "outcome" to outcome, "lineCount" to lines.size),
        )
        return lines
    }

    private suspend fun loadLyricsCandidate(trackId: String): List<PipoLyricLine> = try {
        loadLyricsById(trackId, outcome = "candidate")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        DiagnosticsLogStore.record(
            area = "lyrics",
            event = "source_resolve",
            fields = mapOf(
                "trackId" to trackId,
                "source" to "netease",
                "outcome" to "candidate_failed",
                "errorType" to e::class.java.simpleName,
            ),
        )
        emptyList()
    }

    private suspend fun loadCloudLyricsById(trackId: String, track: NativeTrack): List<PipoLyricLine> {
        val songId = track.neteaseId ?: trackId.toLongOrNull()
        if (songId == null) {
            DiagnosticsLogStore.record(
                area = "lyrics",
                event = "cloud_lyric_missing_song_id",
                fields = mapOf(
                    "trackId" to trackId,
                    "title" to track.title,
                    "artist" to track.artist,
                ),
            )
            return emptyList()
        }

        val userId = currentUserIdForCloudLyric()
        if (userId == null) {
            DiagnosticsLogStore.record(
                area = "lyrics",
                event = "cloud_lyric_missing_user",
                fields = mapOf(
                    "trackId" to trackId,
                    "songId" to songId,
                    "title" to track.title,
                    "artist" to track.artist,
                ),
            )
            return emptyList()
        }

        val lines = try {
            bridge.neteaseCloudLyric(songId, userId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DiagnosticsLogStore.record(
                area = "lyrics",
                event = "cloud_lyric_load_failed",
                fields = mapOf(
                    "trackId" to trackId,
                    "songId" to songId,
                    "userId" to userId,
                    "title" to track.title,
                    "artist" to track.artist,
                    "errorType" to e::class.java.simpleName,
                    "message" to e.message,
                ),
            )
            emptyList()
        }
        val stripped = LyricCredits.stripLeading(lines)
        DiagnosticsLogStore.record(
            area = "lyrics",
            event = "cloud_lyric_loaded",
            fields = mapOf(
                "trackId" to trackId,
                "songId" to songId,
                "userId" to userId,
                "title" to track.title,
                "artist" to track.artist,
                "lineCount" to stripped.size,
                "nonBlankLineCount" to stripped.count { it.text.isNotBlank() },
                "usable" to lyricsAreUsable(stripped),
            ),
        )
        return stripped
    }

    private suspend fun currentUserIdForCloudLyric(): Long? {
        accountState.value?.userId?.let { return it }
        cachedUserId?.let { return it }
        val accountRequest = accountRequestSequence.get()
        val requestGeneration = currentCacheGeneration()
        val account = try {
            bridge.neteaseAccount()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return synchronized(cacheGenerationLock) {
            if (requestGeneration != cacheGeneration || accountRequest != accountRequestSequence.get()) return@synchronized null
            accountState.value = account
            account?.userId?.also { cachedUserId = it }
        }
    }

    private fun lyricsAreUsable(lines: List<PipoLyricLine>): Boolean {
        if (lines.isEmpty()) return false
        val texts = lines.map { it.text.trim() }.filter { it.isNotBlank() }
        if (texts.isEmpty()) return false
        return texts.any { text -> normalizeLyricPlaceholder(text) !in NO_LYRIC_PLACEHOLDERS }
    }

    private suspend fun hydrateCloudFirstAvailableCover(tracks: List<NativeTrack>): List<NativeTrack> {
        if (tracks.isEmpty() || tracks.any { !it.artworkUrl.isNullOrBlank() }) return tracks
        tracks.take(CLOUD_COVER_MATCH_SCAN_LIMIT).forEachIndexed { index, track ->
            val matched = resolveCloudSearchMatch(track.id, track) ?: return@forEachIndexed
            val cover = matched.artworkUrl?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
            DiagnosticsLogStore.record(
                area = "library",
                event = "cloud_cover_matched",
                fields = mapOf(
                    "trackId" to track.id,
                    "matchedId" to matched.neteaseId,
                    "index" to index,
                    "title" to track.title,
                    "matchedTitle" to matched.title,
                    "matchedArtist" to matched.artist,
                ),
            )
            return tracks.toMutableList().also { it[index] = track.copy(artworkUrl = cover) }
        }
        return tracks
    }

    private fun replaceCloudTracks(tracks: List<NativeTrack>, requestGeneration: Long) {
        synchronized(cacheGenerationLock) {
            if (requestGeneration != cacheGeneration) return
            val tracksSnapshot = synchronized(tracksCacheLock) {
                cacheTracksLocked(CLOUD_DISK_PLAYLIST_ID, tracks)
                tracksSnapshotLocked()
            }
            val libraryChanged = cloudLibraryLoaded && cloudTracksState.value != tracks
            cloudTracksState.value = tracks
            cloudLibraryLoaded = true
            if (libraryChanged) libraryRevisionState.value += 1L
            val uid = accountState.value?.userId ?: cachedUserId
            val playlists = playlistState.value
            if (uid != null && playlists.isNotEmpty()) {
                playlistCache?.save(uid, playlists, tracksSnapshot)
            }
        }
    }

    private fun cachedCloudTrackFor(trackId: String): NativeTrack? =
        synchronized(tracksCacheLock) {
            tracksMemoryCache[CLOUD_DISK_PLAYLIST_ID]
                ?.firstOrNull { it.id == trackId || it.neteaseId?.toString() == trackId }
        }

    private suspend fun resolveCloudSearchMatch(
        trackId: String,
        track: NativeTrack,
        allowSameId: Boolean = true,
    ): NativeTrack? {
        val cacheKey = "$trackId:${if (allowSameId) "any" else "other"}"
        synchronized(cloudSearchMatchLock) {
            if (cloudSearchMatchCache.containsKey(cacheKey)) return cloudSearchMatchCache[cacheKey]
        }
        val query = buildCloudMatchQuery(track) ?: return null
        val hits = safe({ bridge.neteaseSearch(query, 10) }, { fallback.searchTracks(query, 10) })
        val matched = hits
            .asSequence()
            .filter { candidate -> allowSameId || candidate.neteaseId?.toString() != trackId }
            .mapNotNull { candidate ->
                cloudMatchScore(track, candidate)?.let { score -> score to candidate }
            }
            .maxByOrNull { it.first }
            ?.second
        DiagnosticsLogStore.record(
            area = "library",
            event = if (matched != null) "cloud_track_match_found" else "cloud_track_match_missing",
            fields = mapOf(
                "trackId" to trackId,
                "query" to query,
                "title" to track.title,
                "artist" to track.artist,
                "allowSameId" to allowSameId,
                "matchedId" to matched?.neteaseId,
                "matchedTitle" to matched?.title,
                "matchedArtist" to matched?.artist,
            ),
        )
        if (matched != null) {
            synchronized(cloudSearchMatchLock) { cloudSearchMatchCache[cacheKey] = matched }
        }
        return matched
    }

    private fun buildCloudMatchQuery(track: NativeTrack): String? {
        val title = track.title
            .takeIf { !isUnknownValue(it) }
            ?.let(::cleanCloudSearchTerm)
            ?.takeIf { it.isNotBlank() }
            ?: return null
        val artist = track.artist
            .takeIf { !isUnknownValue(it) }
            ?.let(::cleanCloudSearchTerm)
            ?.takeIf { it.isNotBlank() }
        return listOfNotNull(title, artist).joinToString(" ").takeIf { it.isNotBlank() }
    }

    private fun cloudMatchScore(source: NativeTrack, candidate: NativeTrack): Int? {
        val sourceTitle = normalizeTrackText(source.title)
        val candidateTitle = normalizeTrackText(candidate.title)
        if (sourceTitle.isBlank() || candidateTitle.isBlank()) return null
        val titleScore = when {
            sourceTitle == candidateTitle -> 100
            sourceTitle.length >= 2 && candidateTitle.contains(sourceTitle) -> 82
            candidateTitle.length >= 2 && sourceTitle.contains(candidateTitle) -> 82
            else -> return null
        }

        val sourceArtists = artistKeys(source.artist)
        val candidateArtists = artistKeys(candidate.artist)
        val artistMatches = sourceArtists.isNotEmpty() &&
            candidateArtists.isNotEmpty() &&
            sourceArtists.any { sourceArtist ->
                candidateArtists.any { candidateArtist ->
                    sourceArtist == candidateArtist ||
                        sourceArtist.contains(candidateArtist) ||
                        candidateArtist.contains(sourceArtist)
                }
            }
        val titleContainsCandidateArtist = candidateArtists.any { sourceTitle.contains(it) }
        if (sourceArtists.isNotEmpty() && !artistMatches && !titleContainsCandidateArtist) return null

        val durationScore = if (
            source.durationMs > 0L &&
            candidate.durationMs > 0L &&
            kotlin.math.abs(source.durationMs - candidate.durationMs) <= 3_000L
        ) {
            8
        } else {
            0
        }
        return titleScore + (if (artistMatches || titleContainsCandidateArtist) 20 else 0) + durationScore
    }

    private fun normalizeTrackText(value: String): String =
        value
            .lowercase(Locale.ROOT)
            .replace(Regex("\\.(mp3|flac|wav|m4a|aac|ogg)$"), "")
            .replace(Regex("[（(【\\[].*?[）)】\\]]"), "")
            .replace(Regex("[\\s_\\-—–·•《》<>\"'“”‘’，,。.!！?？:：/\\\\]+"), "")
            .trim()

    private fun cleanCloudSearchTerm(value: String): String =
        value
            .trim()
            .replace(Regex("\\.(mp3|flac|wav|m4a|aac|ogg)$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[_\\-—–]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun normalizeLyricPlaceholder(value: String): String =
        value
            .lowercase(Locale.ROOT)
            .replace(Regex("[\\s\\p{Punct}，。！？、；：,.!?;:]+"), "")
            .trim()

    private fun artistKeys(value: String): List<String> =
        value
            .takeIf { !isUnknownValue(it) }
            ?.split(Regex("[,，、/&＋+;；\\s]+"))
            ?.map(::normalizeTrackText)
            ?.filter { it.isNotBlank() }
            ?.distinct()
            .orEmpty()

    private fun isUnknownValue(value: String): Boolean {
        val normalized = value.trim().lowercase(Locale.ROOT)
        return normalized.isBlank() ||
            normalized == "unknown artist" ||
            normalized == "unknown track" ||
            normalized == "unknown album" ||
            normalized == "未知歌手" ||
            normalized == "未知曲目" ||
            normalized == "未知专辑"
    }

    override suspend fun playlistContainsTrack(playlistId: Long, trackId: Long): Boolean {
        val owner = requireNotNull(accountState.value?.userId) { "请先登录网易云" }
        val ids = bridge.neteasePlaylistSongIds(playlistId)
        check(accountState.value?.userId == owner) { "网易云账号已切换" }
        return trackId in ids
    }

    override suspend fun likeSong(id: Long, like: Boolean) {
        // 写操作不能走 safe()：那个 helper 会把所有非 Cancellation 异常吞掉去跑 fallback
        // (EmptyPipoRepository.likeSong = Unit) —— 结果就是 AI 说"加心"接口失败时
        // 上层 runCatching 永远看到 Success，没反馈、没诊断，用户感知就是"没反应"。
        // 改成异常透传给 NativeAiPet 的 runCatching 触发失败消息，并打 diagnostic 让日志能看到。
        val (userId, requestGeneration) = synchronized(cacheGenerationLock) {
            val owner = checkNotNull(accountState.value?.userId) { "请先登录网易云" }
            val previous = favoriteSongsState.value.takeIf { it.userId == owner }
                ?: FavoriteSongsState(userId = owner)
            userCheck(!previous.isPending(id)) { "正在同步这首歌的喜欢状态，请稍后再试" }
            // 所有入口共享待同步状态；弹窗销毁后仍保留即时红心。
            favoriteSongsState.value = previous.copy(pendingSongs = previous.pendingSongs + (id to like))
            owner to cacheGeneration
        }
        try {
            bridge.neteaseLikeSong(id, like)
            publishFavoriteChange(userId, requestGeneration, listOf(id), like)
            publishLibraryMutation(userId, requestGeneration, favoritePlaylist()?.let { setOf(it.id) })
            if (accountState.value?.userId == userId) {
                runCatching { PipoGraph.recommendationLog.logFavorite(id, userId, like) }
            }
            DiagnosticsLogStore.record(
                area = "library",
                event = "like_song_ok",
                fields = mapOf("id" to id, "like" to like),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DiagnosticsLogStore.record(
                area = "library",
                event = "like_song_failed",
                fields = mapOf(
                    "id" to id,
                    "like" to like,
                    "errorType" to e::class.java.simpleName,
                    "message" to e.message,
                ),
            )
            throw e
        } finally {
            synchronized(cacheGenerationLock) {
                if (requestGeneration == cacheGeneration && accountState.value?.userId == userId) {
                    // 成功使用已确认的新值，失败恢复最近的确认值；旧账号响应不能覆盖新账号。
                    val current = favoriteSongsState.value
                    favoriteSongsState.value = current.copy(pendingSongs = current.pendingSongs - id)
                }
            }
        }
    }

    override suspend fun playlistModifyTracks(
        playlistId: Long,
        op: String,
        trackIds: List<Long>,
    ) {
        // 同 likeSong：写操作要让失败可见 —— 不再用 safe 吞错。
        val userId = accountState.value?.userId
        val requestGeneration = currentCacheGeneration()
        try {
            bridge.neteasePlaylistModifyTracks(playlistId, op, trackIds)
            if (favoritePlaylist()?.id == playlistId) {
                publishFavoriteChange(userId, requestGeneration, trackIds, like = op == "add")
            }
            publishLibraryMutation(userId, requestGeneration, setOf(playlistId))
            DiagnosticsLogStore.record(
                area = "library",
                event = "playlist_modify_ok",
                fields = mapOf("playlistId" to playlistId, "op" to op, "count" to trackIds.size),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DiagnosticsLogStore.record(
                area = "library",
                event = "playlist_modify_failed",
                fields = mapOf(
                    "playlistId" to playlistId,
                    "op" to op,
                    "count" to trackIds.size,
                    "errorType" to e::class.java.simpleName,
                    "message" to e.message,
                ),
            )
            throw e
        }
    }

    override suspend fun createPlaylist(name: String): Long {
        val cleanName = name.trim()
        userCheck(cleanName.isNotEmpty()) { "请输入歌单名称" }
        val userId = accountState.value?.userId
        val requestGeneration = currentCacheGeneration()
        return try {
            bridge.neteasePlaylistCreate(cleanName).also { playlistId ->
                publishLibraryMutation(userId, requestGeneration, setOf(playlistId))
                DiagnosticsLogStore.record(
                    area = "library",
                    event = "playlist_create_ok",
                    fields = mapOf("playlistId" to playlistId, "name" to cleanName),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DiagnosticsLogStore.record(
                area = "library",
                event = "playlist_create_failed",
                fields = mapOf(
                    "name" to cleanName,
                    "errorType" to e::class.java.simpleName,
                    "message" to e.message,
                ),
            )
            throw e
        }
    }

    private val settingsWriteMutex = Mutex()

    override suspend fun updateSettings(settings: NativeSettings) = updateSettings { settings }

    internal suspend fun updateSettings(transform: (NativeSettings) -> NativeSettings) {
        settingsWriteMutex.withLock {
            withContext(Dispatchers.IO) {
                settingsStore?.update(transform) ?: fallback.updateSettings(transform(settings.value))
            }
        }
    }

    internal fun settingsAccountGeneration(): Long = currentCacheGeneration()

    internal suspend fun updateUserFacts(
        facts: String,
        generation: Long,
        neteaseId: Long?,
        isQqAccountCurrent: () -> Boolean,
        taste: UserTasteStore,
    ): Boolean = settingsWriteMutex.withLock {
        withContext(Dispatchers.IO) {
            synchronized(cacheGenerationLock) {
                if (generation != cacheGeneration || neteaseId != account.value?.userId || !isQqAccountCurrent()) {
                    return@synchronized false
                }
                taste.updateUserFacts(facts)
                true
            }
        }
    }

    private fun publishLibraryMutation(userId: Long?, generation: Long, playlistIds: Set<Long>?) {
        synchronized(cacheGenerationLock) {
            if (generation != cacheGeneration || userId != accountState.value?.userId) return
            val ids = playlistIds ?: playlistState.value.mapTo(HashSet()) { it.id }
            invalidatedPlaylistIds.addAll(ids)
            val snapshot = synchronized(tracksCacheLock) {
                ids.forEach(tracksMemoryCache::remove)
                tracksSnapshotLocked()
            }
            if (userId != null) playlistCache?.save(userId, playlistState.value, snapshot)
            libraryRevisionState.value += 1
        }
        // The write has already succeeded. A failed metadata refresh must not turn its
        // receipt into a retry that repeats the cloud mutation.
        cacheRecoveryScope.launch {
            try { refreshPlaylists() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* The next explicit refresh can retry the read. */ }
        }
    }

    private val audioCacheSettingsMutex = Mutex()

    /**
     * 音频缓存口径：容量上限包括 Media3 播放缓存和 AI 制作成品，占用另含 Rust 渲染片段
     * 与分析中的临时文件，“清除”会一并清掉。特征/结构分析结果不算缓存、不清除。
     */
    override suspend fun refreshAudioCacheStats() = audioCacheSettingsMutex.withLock {
        publishAudioCacheStats(trim = true)
    }

    private suspend fun publishAudioCacheStats(trim: Boolean = false) {
        val nativeResidue = bridge.audioCacheStats()
        val context = appContext
        audioCacheStatsState.value = if (context == null) {
            nativeResidue
        } else withContext(Dispatchers.IO) {
            // 打开设置页时顺带按当前剩余空间收缩一次（自动档平时靠写入时检查）。
            if (trim) AgentStorageLifecycle.manageAudio(context)
            val media = PipoMediaCache.stats(context)
            AudioCacheStats(
                totalBytes = media.totalBytes + nativeResidue.totalBytes + MediaCacheAudioFiles.residueBytes(context),
                count = media.count,
                maxBytes = media.maxBytes,
                auto = media.auto,
            )
        }
    }

    override suspend fun setCacheMaxMb(mb: Long) = audioCacheSettingsMutex.withLock {
        val context = appContext ?: throw UserFacingException("无法设置缓存容量")
        val maxBytes = if (mb <= AudioCacheStats.AUTO_MAX_MB) null else mb * 1024L * 1024L
        val persisted = withContext(Dispatchers.IO) { PipoMediaCache.setLimit(context, maxBytes) }
        userCheck(persisted) { "保存缓存容量失败，请重试" }
        publishAudioCacheStats(trim = true)
    }

    override suspend fun clearAudioCache() = audioCacheSettingsMutex.withLock {
        var failed = false
        suspend fun clearPart(source: String, action: suspend () -> Boolean) {
            try {
                if (!action()) failed = true
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failed = true
                DiagnosticsLogStore.record("audio_cache", "clear_failed", mapOf("source" to source, "errorType" to error.javaClass.simpleName))
            }
        }
        appContext?.let { context ->
            withContext(Dispatchers.IO) {
                clearPart("playback") { PipoMediaCache.clear(context) }
                clearPart("generated") { AgentStorageLifecycle.manageAudio(context, clear = true) }
                clearPart("analysis") { MediaCacheAudioFiles.clearIdle(context) }
            }
        }
        clearPart("native") { bridge.audioCacheClear(); true }
        try {
            publishAudioCacheStats()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            DiagnosticsLogStore.record("audio_cache", "stats_failed", mapOf("errorType" to error.javaClass.simpleName))
            if (!failed) throw UserFacingException("缓存已清除，容量统计刷新失败")
        }
        userCheck(!failed) { "部分缓存未能清除，请重试" }
    }

    override suspend fun audioFeatures(trackId: Long, url: String, cacheKey: String?): AudioFeatures {
        // 已有分析结果就不为它读/下载音频。
        bridge.audioGetFeatures(trackId, AudioAnalysisSource.CACHED_RESULT_ONLY)?.let { return it }
        return withAnalysisAudio(url, cacheKey) { path ->
            bridge.audioGetFeatures(trackId, AudioAnalysisSource(url = url, path = path))
                ?: throw RustBridgeException("audio_get_features", "empty result")
        }
    }

    override suspend fun audioStructureCached(trackId: Long): TrackStructure? =
        runCatching { bridge.audioGetStructure(trackId, AudioAnalysisSource.CACHED_RESULT_ONLY) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()

    override suspend fun audioStructure(trackId: Long, url: String, cacheKey: String?): TrackStructure? {
        bridge.audioGetStructure(trackId, AudioAnalysisSource.CACHED_RESULT_ONLY)?.let { return it }
        return withAnalysisAudio(url, cacheKey) { path ->
            bridge.audioGetStructure(trackId, AudioAnalysisSource(url = url, path = path))
        }
    }

    override suspend fun audioRenderTransition(pairKey: Long, args: JSONObject): RenderedTransition? {
        bridge.audioRenderTransition(pairKey, JSONObject(args.toString()).put("cacheOnly", true))?.let { return it }
        val outgoing = args.getJSONObject("outgoing")
        val incoming = args.getJSONObject("incoming")
        return withAnalysisAudio(outgoing.optString("url"), outgoing.optString("cacheKey")) { outgoingPath ->
            withAnalysisAudio(incoming.optString("url"), incoming.optString("cacheKey")) { incomingPath ->
                val withAudio = JSONObject(args.toString())
                outgoingPath?.let { withAudio.getJSONObject("outgoing").put("path", it) }
                incomingPath?.let { withAudio.getJSONObject("incoming").put("path", it) }
                bridge.audioRenderTransition(pairKey, withAudio)
            }
        }
    }

    override suspend fun audioDecodeWindow(
        trackId: Long, url: String, cacheKey: String?, startMs: Long, endMs: Long, outputPath: String, targetSampleRate: Int?,
    ): AudioWindow =
        withAnalysisAudio(url, cacheKey) { path ->
            if (path == null) throw RustBridgeException("audio_decode_window", "versioned audio unavailable")
            bridge.audioDecodeWindow(trackId, url, cacheKey, startMs, endMs, outputPath, path, targetSampleRate)
        }

    override suspend fun audioEditStem(args: JSONObject): JSONObject? = bridge.audioEditStem(args)

    override suspend fun audioRenderSplice(pairKey: Long, args: JSONObject): SplicedTransition? {
        val outgoing = args.getJSONObject("outgoing")
        val incoming = args.getJSONObject("incoming")
        // 上一首本身是拼接条目时已经带着本地文件路径，不经过播放缓存。
        suspend fun deckAudio(deck: JSONObject): AnalysisAudio? =
            if (deck.optString("path").isNotBlank()) null
            else acquireAnalysisAudio(deck.optString("url"), deck.optString("cacheKey"))

        suspend fun render(outgoingAudio: AnalysisAudio?, incomingAudio: AnalysisAudio?): SplicedTransition? {
            val withAudio = JSONObject(args.toString())
            outgoingAudio?.let { withAudio.getJSONObject("outgoing").put("path", it.path) }
            incomingAudio?.let { withAudio.getJSONObject("incoming").put("path", it.path) }
            return bridge.audioRenderSplice(pairKey, withAudio)
        }

        if (args.optBoolean("bridgeOnly")) {
            var a: AnalysisAudio? = null
            var b: AnalysisAudio? = null
            try {
                // 同时申请当前曲和下一曲，复用播放缓存正在进行的读取。两份租约都覆盖本次渲染。
                coroutineScope {
                    launch { a = deckAudio(outgoing) }
                    launch { b = deckAudio(incoming) }
                }
                return render(a, b)
            } finally {
                b?.close()
                a?.close()
            }
        }
        return deckAudio(outgoing).use { outgoingAudio ->
            deckAudio(incoming).use { incomingAudio -> render(outgoingAudio, incomingAudio) }
        }
    }

    /**
     * 从 Media3 播放缓存取整曲音频交给 Rust（[block] 收到临时文件路径，返回后删除）。
     * 缓存层自身出错时传 null，由 Rust 按 url 临时下载兜底；网络/HTTP 失败与超时直接失败，
     * 同一个地址让 Rust 再下一遍只会再失败一次。
     */
    private suspend fun <T> withAnalysisAudio(
        url: String,
        cacheKey: String?,
        block: suspend (path: String?) -> T,
    ): T = acquireAnalysisAudio(url, cacheKey).use { block(it?.path) }

    private class AnalysisAudio(
        val path: String,
        private val lease: MediaCacheAudioFiles.Lease? = null,
    ) : Closeable {
        override fun close() {
            lease?.close()
        }
    }

    private suspend fun acquireAnalysisAudio(url: String, cacheKey: String?): AnalysisAudio? {
        val context = appContext
        if (url.startsWith("${MediaCacheAudioFiles.LEASE_SCHEME}:")) {
            val local = context?.let { MediaCacheAudioFiles.activeLeaseFile(it, url) }
                ?: throw RustBridgeException("media_cache_audio_read", "active local audio lease unavailable")
            return AnalysisAudio(local.absolutePath)
        }
        if (context == null || url.isBlank()) return null
        val lease = try {
            MediaCacheAudioFiles.acquire(context, url, cacheKey, ANALYSIS_AUDIO_READ_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recordAnalysisAudioReadFailure(cacheKey ?: url, e::class.java.simpleName, e.message)
            if (e is HttpDataSource.HttpDataSourceException) throw e
            return null
        }
        if (lease == null) {
            recordAnalysisAudioReadFailure(cacheKey ?: url, "Timeout", null)
            throw RustBridgeException("media_cache_audio_read", "timeout after ${ANALYSIS_AUDIO_READ_TIMEOUT_MS / 1000}s")
        }
        return AnalysisAudio(lease.file.absolutePath, lease)
    }

    private fun recordAnalysisAudioReadFailure(cacheKey: String, errorType: String, message: String?) {
        DiagnosticsLogStore.record(
            area = "playback",
            event = "media_cache_audio_read_failed",
            fields = mapOf("cacheKey" to cacheKey, "errorType" to errorType, "message" to message),
        )
    }

    override suspend fun aiLiveCredentials(): AiLiveCredentials = bridge.aiLiveCredentials()

    override suspend fun setAiProvider(providerId: String) {
        safe({ bridge.aiSetProvider(providerId) }, { Unit })
        refreshAiConfig()
    }

    override suspend fun loadAiConfigForRequest(): AiConfigView {
        fun cached(): AiConfigView? {
            val config = aiConfigState.value
            return config.takeIf { aiConfigTrusted && it === aiConfigState.value && isAiConfigReady(it) }
        }
        cached()?.let { return it }
        return aiConfigLoadMutex.withLock {
            cached() ?: bridge.aiGetConfig().also { config ->
                check(isAiConfigReady(config)) { "AI configuration is unavailable" }
                aiConfigTrusted = false
                aiConfigState.value = config
                aiConfigTrusted = true
            }
        }
    }

    private fun isAiConfigReady(config: AiConfigView): Boolean = config.activeProvider.isNotBlank() &&
        config.providers.any { it.id == config.activeProvider && it.model.isNotBlank() }

    override suspend fun refreshAiConfig() {
        aiConfigLoadMutex.withLock {
            var fromBridge = false
            val config = safe(
                { bridge.aiGetConfig().also { fromBridge = true } },
                {
                    AiConfigView(
                        activeProvider = "deepseek",
                        providers = listOf(
                            AiProviderView("deepseek", "DeepSeek", false, null, "deepseek-chat", "https://api.deepseek.com"),
                            AiProviderView("openai", "OpenAI", false, null, "gpt-5.5", "https://api.openai.com/v1"),
                        ),
                    )
                },
            )
            aiConfigTrusted = false
            aiConfigState.value = config
            aiConfigTrusted = fromBridge && isAiConfigReady(config)
        }
    }

    override suspend fun aiListModels(providerId: String): List<ModelOption> {
        return safe({ bridge.aiListModels(providerId) }, { fallback.aiListModels(providerId) })
    }

    override suspend fun aiFetchModels(providerId: String): AiModelCatalog {
        val catalog = bridge.aiFetchModels(providerId)
        refreshAiConfig()
        return catalog
    }

    override suspend fun aiSetBaseUrl(providerId: String, baseUrl: String) {
        bridge.aiSetBaseUrl(providerId, baseUrl)
    }

    override suspend fun aiSetApiKey(providerId: String, key: String) {
        bridge.aiSetApiKey(providerId, key)
        // 立即从 bridge 拉一次最新 config，让 UI 看到 hasKey / keyPreview 更新
        refreshAiConfig()
    }

    override suspend fun aiClearApiKey(providerId: String) {
        safe({ bridge.aiClearApiKey(providerId) }, { Unit })
    }

    override suspend fun aiSetModel(providerId: String, model: String) {
        bridge.aiSetModel(providerId, model)
    }

    override suspend fun aiSetReasoningEffort(providerId: String, effort: String) {
        bridge.aiSetReasoningEffort(providerId, effort)
    }

    override suspend fun aiPing(): String {
        return try {
            bridge.aiPing()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RustBridgeException) {
            throw UserFacingException(AiRequestPolicy.connectionTestMessage(e))
        }
    }

    override suspend fun aiChat(
        system: String?,
        user: String,
        temperature: Float?,
        maxTokens: Int?,
    ): String {
        // 记下提示词 / 回复的字符量：诊断里能看出 AI 用量花在哪（2026-10-29 用户反馈消耗快）。
        return bridgeAiCall(
            "ai_chat",
            extra = mapOf("promptChars" to (system?.length ?: 0) + user.length, "maxTokens" to maxTokens),
            responseChars = { it.length },
        ) { bridge.aiChat(system, user, temperature, maxTokens) }
    }

    override suspend fun aiChatTools(
        messagesJson: String,
        toolsJson: String,
        temperature: Float?,
        maxTokens: Int?,
    ): String {
        return bridgeAiCall("ai_chat_tools") {
            bridge.aiChatTools(messagesJson, toolsJson, temperature, maxTokens)
        }
    }

    override suspend fun aiChatToolsStreaming(
        messagesJson: String,
        toolsJson: String,
        temperature: Float?,
        maxTokens: Int?,
        onText: (String) -> Unit,
    ): String = bridgeAiCall("ai_chat_tools") {
        bridge.aiChatToolsStreaming(messagesJson, toolsJson, temperature, maxTokens, onText)
    }

    override suspend fun aiEmbed(inputs: List<String>): List<FloatArray> {
        return safe({ bridge.aiEmbed(inputs) }, { fallback.aiEmbed(inputs) })
    }

    private suspend fun awaitCacheRecovery() {
        cacheRecovery.await()
    }

    private fun applyRecoveredSnapshot(snap: PlaylistCacheStore.Snapshot) {
        synchronized(cacheRecoveryLock) {
            if (cacheRecoveryApplied) return
            // 不从快照反推登录态；账号仍由 bridge 校验。只恢复 stale-while-revalidate 数据。
            playlistState.value = snap.playlists
            synchronized(tracksCacheLock) {
                snap.tracks.forEach { (playlistId, tracks) -> cacheTracksLocked(playlistId, tracks) }
                tracksMemoryCache[CLOUD_DISK_PLAYLIST_ID]?.let {
                    cloudTracksState.value = it
                    cloudLibraryLoaded = true
                }
            }
            cacheStale = snap.isStale
            cachedUserId = snap.userId
            cacheRecoveryApplied = true
        }
    }

    private fun cacheTracksLocked(playlistId: Long, tracks: List<NativeTrack>) {
        if (tracks.size > MAX_CACHED_TRACKS) {
            tracksMemoryCache.remove(playlistId)
            return
        }
        tracksMemoryCache[playlistId] = tracks
        var cachedTrackCount = tracksMemoryCache.values.sumOf { it.size }
        while (
            tracksMemoryCache.size > MAX_CACHED_PLAYLISTS ||
            cachedTrackCount > MAX_CACHED_TRACKS
        ) {
            val leastRecentlyUsedId = tracksMemoryCache.entries.iterator().next().key
            cachedTrackCount -= tracksMemoryCache.remove(leastRecentlyUsedId)?.size ?: 0
        }
    }

    private fun tracksSnapshotLocked(): Map<Long, List<NativeTrack>> = LinkedHashMap(tracksMemoryCache)

    private fun currentCacheGeneration(): Long = synchronized(cacheGenerationLock) { cacheGeneration }

    private suspend fun clearAccountCaches(clearAccountState: Boolean = false) {
        val reset = synchronized(cacheGenerationLock) { clearAccountCachesLocked(clearAccountState) }
        reset.completion?.await()
    }

    private fun clearAccountCachesLocked(clearAccountState: Boolean = false): CacheReset {
        cacheGeneration += 1L
        invalidatedPlaylistIds.clear()
        favoriteSongsState.value = FavoriteSongsState()
        favoriteRefreshRequested = true
        favoriteRefreshGeneration = null
        favoriteChanges.clear()
        favoriteMutationRevision = 0L
        libraryRevisionState.value += 1L
        if (clearAccountState) accountState.value = null
        playlistState.value = emptyList()
        cloudTracksState.value = emptyList()
        cloudLibraryLoaded = false
        synchronized(tracksCacheLock) {
            tracksMemoryCache.clear()
        }
        cachedUserId = null
        cacheStale = false
        // 将磁盘 clear 屏障也排入同一原子协议，后续新账号保存一定排在它后面。
        return CacheReset(cacheGeneration, playlistCache?.clear())
    }

    private data class CacheReset(val generation: Long, val completion: Deferred<Unit>?)

    private suspend fun <T> safe(call: suspend () -> T, fallbackCall: suspend () -> T, reportFailure: Boolean = false): T {
        return try {
            call()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (reportFailure) throw e
            fallbackCall()
        }
    }

    /** AI bridge 失败不能退成空字符串/演示结果，否则 Agent 会误判为模型正常返回。 */
    private suspend fun <T> bridgeAiCall(
        stage: String,
        extra: Map<String, Any?> = emptyMap(),
        responseChars: ((T) -> Int)? = null,
        call: suspend () -> T,
    ): T {
        val startedAt = SystemClock.elapsedRealtime()
        val startSnapshot = StabilityDiagnostics.requestSnapshot()
        return try {
            call().also {
                DiagnosticsLogStore.record(
                    area = "ai_agent",
                    event = "bridge_ai_stage",
                    fields = mapOf("stage" to stage, "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt), "success" to true) +
                        extra + mapOf("responseChars" to responseChars?.invoke(it)),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            runCatching {
                DiagnosticsLogStore.record(
                    area = "ai_agent",
                    event = "bridge_ai_stage",
                    fields = mapOf(
                        "stage" to stage,
                        "elapsedMs" to elapsedMs,
                        "success" to false,
                        "errorType" to e::class.java.simpleName,
                        "providerError" to AiRequestPolicy.diagnostic(e.message.orEmpty(), e),
                    ) + extra + StabilityDiagnostics.requestFailureFields(startSnapshot),
                )
            }
            throw e
        }
    }

}

/**
 * "我的网盘" 在 tracksMemoryCache / PlaylistCacheStore 里复用的 sentinel id。
 * 用负数永远跟真实 NetEase playlistId（>0）不冲突。提到顶层让 UI 层不用依赖
 * RustBridgeRepository 具体实现，直接 `import app.pipo.nativeapp.data.CLOUD_DISK_PLAYLIST_ID`。
 */
const val CLOUD_DISK_PLAYLIST_ID: Long = -1L

private const val CLOUD_COVER_MATCH_SCAN_LIMIT = 8
private const val MAX_CACHED_PLAYLISTS = 32
private const val MAX_CACHED_TRACKS = 5_000
/** 分析/渲染从播放缓存读整曲的上限，同旧版 Rust 直接下载的 45s 总超时。 */
private const val ANALYSIS_AUDIO_READ_TIMEOUT_MS = 45_000L

private val NO_LYRIC_PLACEHOLDERS = setOf(
    "暂无歌词",
    "暂无歌词敬请期待",
    "此歌曲暂无歌词",
    "此歌曲为没有填词的纯音乐请欣赏",
    "纯音乐请欣赏",
    "instrumental",
    "nolyric",
    "nolyrics",
)

/**
 * 分析音频来源：[path] 是从 Media3 播放缓存读出的临时文件，缺失时 Rust 按 [url] 下载到临时文件、
 * 用完即删；[cacheOnly] 只查 Rust 已缓存的分析结果。
 */
data class AudioAnalysisSource(
    val url: String = "",
    val path: String? = null,
    val cacheOnly: Boolean = false,
) {
    companion object {
        val CACHED_RESULT_ONLY = AudioAnalysisSource(cacheOnly = true)
    }
}

interface RustPipoBridge {
    suspend fun neteaseAccount(): PipoAccount?
    suspend fun neteaseLogout()
    suspend fun neteaseUserPlaylists(userId: Long): List<PipoPlaylist>
    suspend fun neteasePlaylistTracks(playlistId: Long): List<NativeTrack>
    suspend fun neteasePlaylistSongIds(playlistId: Long): Set<Long> =
        neteasePlaylistTracks(playlistId).mapNotNullTo(HashSet()) { it.neteaseId }
    /** 拉用户网盘里全部上传歌曲。和正常歌单一样可以喂给 tracksForPlaylist 用。 */
    suspend fun neteaseUserCloudTracks(): List<NativeTrack>
    suspend fun neteaseSearch(query: String, limit: Int): List<NativeTrack>
    suspend fun neteaseSearchPage(query: String, limit: Int, offset: Int): List<NativeTrack> =
        if (offset == 0) neteaseSearch(query, limit) else emptyList()
    suspend fun neteaseDailyRecommendedTracks(): List<NativeTrack> = emptyList()
    suspend fun neteasePersonalFmTracks(): List<NativeTrack> = emptyList()
    suspend fun neteaseSimilarTracks(trackId: Long): List<NativeTrack> = emptyList()
    suspend fun neteaseQrStart(): QrLoginStart
    suspend fun neteaseQrCheck(key: String): QrLoginStatus
    suspend fun neteaseCaptchaSent(phone: String, countryCode: Int): CaptchaSentStatus
    suspend fun neteaseCaptchaVerify(phone: String, captcha: String, countryCode: Int): CaptchaSentStatus
    suspend fun neteasePhoneLogin(phone: String, captcha: String, countryCode: Int): PhoneLoginStatus
    suspend fun neteaseSongUrls(ids: List<Long>, level: String): List<NativeSongUrl>
    suspend fun neteaseSongLyric(trackId: String): List<PipoLyricLine>
    suspend fun neteaseCloudLyric(songId: Long, userId: Long): List<PipoLyricLine>
    suspend fun neteaseLikeSong(id: Long, like: Boolean)
    suspend fun neteasePlaylistCreate(name: String): Long
    suspend fun neteasePlaylistModifyTracks(playlistId: Long, op: String, trackIds: List<Long>)
    /** Rust 侧残留（渲染片段 + 临时下载）；音频字节本身只在 Media3 播放缓存。 */
    suspend fun audioCacheStats(): AudioCacheStats
    suspend fun audioCacheClear()
    /** [AudioAnalysisSource.cacheOnly] 且没有已缓存结果时返回 null。 */
    suspend fun audioGetFeatures(trackId: Long, source: AudioAnalysisSource): AudioFeatures?
    suspend fun audioGetStructure(trackId: Long, source: AudioAnalysisSource): TrackStructure?
    /** args 带 `cacheOnly: true` 且没有已渲染片段时返回 null。 */
    suspend fun audioRenderTransition(pairKey: Long, args: JSONObject): RenderedTransition?
    suspend fun audioRenderSplice(pairKey: Long, args: JSONObject): SplicedTransition? = null
    suspend fun audioEditStem(args: JSONObject): JSONObject? = null
    suspend fun audioDecodeWindow(
        trackId: Long, url: String, cacheKey: String?, startMs: Long, endMs: Long, outputPath: String, path: String,
        targetSampleRate: Int? = null,
    ): AudioWindow =
        throw IllegalStateException("audio bridge unavailable")
    suspend fun aiSetProvider(providerId: String)
    suspend fun aiGetConfig(): AiConfigView
    suspend fun aiLiveCredentials(): AiLiveCredentials
    suspend fun aiListModels(providerId: String): List<ModelOption>
    suspend fun aiFetchModels(providerId: String): AiModelCatalog
    suspend fun aiSetBaseUrl(providerId: String, baseUrl: String)
    suspend fun aiSetApiKey(providerId: String, key: String)
    suspend fun aiClearApiKey(providerId: String)
    suspend fun aiSetModel(providerId: String, model: String)
    suspend fun aiSetReasoningEffort(providerId: String, effort: String)
    suspend fun aiPing(): String
    suspend fun aiChat(system: String?, user: String, temperature: Float?, maxTokens: Int?): String
    suspend fun aiChatTools(messagesJson: String, toolsJson: String, temperature: Float?, maxTokens: Int?): String
    suspend fun aiChatToolsStreaming(
        messagesJson: String,
        toolsJson: String,
        temperature: Float?,
        maxTokens: Int?,
        onText: (String) -> Unit,
    ): String = aiChatTools(messagesJson, toolsJson, temperature, maxTokens)
    suspend fun aiEmbed(inputs: List<String>): List<FloatArray>
}
