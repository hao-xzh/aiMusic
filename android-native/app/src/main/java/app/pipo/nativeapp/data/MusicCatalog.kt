package app.pipo.nativeapp.data

import android.content.Context
import app.pipo.nativeapp.BuildConfig
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.library.UnifiedMusicLibrary
import app.pipo.nativeapp.data.qqnative.QqNativeTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

data class MusicSearchSnapshot(
    val tracks: List<NativeTrack> = emptyList(),
    val loading: Set<String> = emptySet(),
    val errors: Map<String, String> = emptyMap(),
    val nextOffset: Int? = null,
)

internal const val CLOUD_SEARCH_SOURCE = "netease_cloud"

/**
 * Android provider registry. Browse follows the preferred catalog first.
 * Agent lookups ([searchCandidates]) search all eligible catalogs.
 */
class MusicCatalog(context: Context, private val repository: PipoRepository) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val qqTransport = QqNativeTransport(context.applicationContext)
    val providers: List<MusicProvider> = listOf(NetEaseMusicProvider(repository, scope), QqMusicProvider(qqTransport))
    val library = UnifiedMusicLibrary(
        context.applicationContext, providers, scope,
        onUserRemovalConfirmed = { track, owners ->
            PipoGraph.recommendationFeedbackLog.recordRemoval(track, expectedAccountKey = recommendationAccountKey(owners))
        },
        onUserFavoriteConfirmed = { track, owners, requestedAtMs ->
            PipoGraph.recommendationFeedbackLog.restoreAfterFavorite(
                track, expectedAccountKey = recommendationAccountKey(owners), requestedAtMs = requestedAtMs,
            )
        },
    )
    private val accountRefreshMutex = Mutex()
    private val _accountsReady = MutableStateFlow(false)
    val accountsReady = _accountsReady.asStateFlow()
    private val _initialAccountRestoreComplete = MutableStateFlow(false)
    // Completion includes handled provider failures; accountsReady retains its success-only meaning.
    val initialAccountRestoreComplete = _initialAccountRestoreComplete.asStateFlow()
    private val searchCache = ConcurrentHashMap<String, Pair<Long, MusicPage<NativeTrack>>>()
    private val inFlightSearchMutex = Mutex()
    private val inFlightSearches = mutableMapOf<String, InFlightSearch>()
    private val cloudLibrary = NetEaseCloudLibrary(repository)

    private fun recommendationAccountKey(owners: Map<String, String>): String {
        val qqConnection = qqTransport.connection.value
        val qqAccountId = owners[MusicProviders.QQ] ?: qqConnection.takeIf { it.account == null }
            ?.let { HomeRecommendationStore.qqAccountId(it) }
        return HomeRecommendationStore.accountKey(owners[MusicProviders.NETEASE]?.toLongOrNull(), qqAccountId)
    }

    private class InFlightSearch(
        val request: Deferred<MusicPage<NativeTrack>>,
        var waiters: Int,
    )

    private data class AcquiredSearch(
        val cached: MusicPage<NativeTrack>? = null,
        val inFlight: InFlightSearch? = null,
    )

    /** "provider:account" of the signed-in account on [providerId], or null when signed out. */
    fun accountKeyFor(providerId: String): String? = providers.firstOrNull { it.id == providerId }
        ?.connection?.value?.account?.id?.takeIf { it.isNotBlank() }?.let { "$providerId:$it" }

    fun provider(id: String): MusicProvider = providers.firstOrNull { it.id == id }
        ?: throw MusicProviderException(id, MusicProviderError.UNSUPPORTED, "未接入此音乐平台")

    /** A runtime preference only: never overwrite the user's saved default. */
    suspend fun preferredProviderId(): String {
        val settings = repository.settings.first()
        val saved = settings.preferredSearchProviderId
        if (!BuildConfig.THREE_CHANNELS) return subscriptionPreferredProviderId() ?: saved
        // Native-only resolvers (DJ, local playback) cannot consume the external Apple session.
        return saved.takeIf { it in MusicProviders.nativeSearch }
            ?: MusicProviders.nativeSearch.firstOrNull { it in settings.searchProviderIds } ?: MusicProviders.NETEASE
    }

    fun subscriptionPreferredProviderId(): String? {
        val available = providers.filter { it.capabilities.search && it.capabilities.playback }
            .map { it.id to it.connection.value }.filter { it.second.configured }
        val subscribed = available.singleOrNull { it.second.account?.hasMusicSubscription == true }
            ?: return null
        // An unverified signed-in account may also be subscribed. Do not treat it as a non-member.
        if (available.any { (id, connection) ->
                id != subscribed.first && connection.account != null &&
                    connection.account.hasMusicSubscription == null
            }) return null
        return subscribed.first
    }

    private fun enabledSearchSources(): List<String> {
        val enabled = repository.settings.value.searchProviderIds
        val active = providers.filter { it.id in enabled && it.capabilities.search && it.connection.value.configured }
            .map { it.id }
        return buildList {
            addAll(active)
            if (BuildConfig.THREE_CHANNELS && MusicProviders.APPLE in enabled) add(MusicProviders.APPLE)
            if (repository.account.value != null && MusicProviders.NETEASE in enabled) add(CLOUD_SEARCH_SOURCE)
        }
    }

    /** Browse keeps a separate cursor for each catalog, including the private cloud fallback. */
    internal suspend fun browseSearchSources(): List<String> {
        val preferred = if (BuildConfig.THREE_CHANNELS) repository.settings.value.preferredSearchProviderId
            else preferredProviderId()
        return enabledSearchSources().sortedBy { if (it == preferred) 0 else 1 }
    }

    private val recommendationOffsets = LinkedHashMap<String, Int>()

    /** A recommendation reads every enabled catalog. Only playback may prefer a provider. */
    internal suspend fun recommendationCandidates(
        query: String,
        limit: Int,
        rotatePages: Boolean = false,
        acceptCandidate: (NativeTrack) -> Boolean = { true },
    ): List<NativeTrack> = withContext(Dispatchers.Default) {
        val sources = enabledSearchSources()
        if (sources.isEmpty()) return@withContext emptyList()
        fun account(source: String) = if (source == CLOUD_SEARCH_SOURCE) repository.account.value?.userId?.toString()
            else accountKeyFor(source)
        val accounts = sources.associateWith(::account)
        val pages = sources.map { source ->
            async {
                val key = "${accounts[source]}:$source:$limit:$query"
                val offset = if (rotatePages) synchronized(recommendationOffsets) { recommendationOffsets[key] ?: 0 } else 0
                val page = try {
                    withTimeoutOrNull(6_000L) { browseSearchPage(source, query, limit, offset) }
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    null
                } ?: return@async null
                if (rotatePages) synchronized(recommendationOffsets) {
                    recommendationOffsets[key] = page.nextOffset?.takeIf { it in (offset + 1)..10_000 } ?: 0
                    while (recommendationOffsets.size > 256) recommendationOffsets.remove(recommendationOffsets.keys.first())
                }
                source to page.items
            }
        }.awaitAll().filterNotNull()
        if (pages.isEmpty()) throw MusicSearchException()
        val active = enabledSearchSources()
        val current = pages.filter { (source, _) -> source in active && accounts[source] == account(source) }
        // Merge by within-page position before any cap. A full first page must not crowd out
        // another catalog, and a fast network response must not win a duplicate.
        val seenSources = HashSet<String>()
        val seenRecordings = HashSet<String>()
        val seenSongs = HashSet<String>()
        buildList {
            for (index in 0 until (current.maxOfOrNull { it.second.size } ?: 0)) {
                for ((source, items) in current) {
                    val track = items.getOrNull(index) ?: continue
                    val comparable = if (source == CLOUD_SEARCH_SOURCE) track.forCloudComparison() else track
                    if (!SearchVersionPolicy.accepts(comparable, query) || !acceptCandidate(comparable)) continue
                    if (!seenSources.add(track.sourceKey)) continue
                    val recording = track.recordingId?.takeIf(String::isNotBlank)
                    if (recording != null && recording in seenRecordings) continue
                    if (!seenSongs.add(TrackDedupe.songKey(comparable))) continue
                    if (recording != null) seenRecordings.add(recording)
                    add(track)
                }
            }
        }
    }

    internal suspend fun browseSearchPage(
        sourceId: String,
        query: String,
        limit: Int,
        offset: Int,
    ): MusicPage<NativeTrack> = withContext(Dispatchers.Default) {
        val page = if (BuildConfig.THREE_CHANNELS && sourceId == MusicProviders.APPLE) {
            check(sourceId in repository.settings.value.searchProviderIds)
            AppleMusicCatalog.search(query, limit, offset)
        } else if (sourceId == CLOUD_SEARCH_SOURCE) {
            val tracks = RecordingMatcher.displayTracks(cloudLibrary.search(query)
                .filter { SearchVersionPolicy.accepts(it, query) }.map(library::annotate))
            val items = tracks.drop(offset).take(limit)
            MusicPage(items, nextOffset = (offset + items.size).takeIf { it < tracks.size })
        } else {
            val raw = searchPage(provider(sourceId), query, limit, offset)
            val tracks = raw.items.filter { SearchVersionPolicy.accepts(it, query) }.map(library::annotate)
            MusicPage(RecordingMatcher.displayTracks(tracks), nextOffset = raw.nextOffset)
        }
        check(page.nextOffset == null || page.nextOffset > offset) { "搜索分页没有进展" }
        page
    }

    internal data class CatalogSearch(
        val tracks: List<NativeTrack>,
        val unavailable: List<String>,
        val noMatches: List<String>,
        val matchesByTrackId: Map<String, List<String>>,
        val cloudOwner: Long?,
        val preferredPlatform: String,
    )

    private data class CatalogHit(
        val track: NativeTrack,
        val comparisonTrack: NativeTrack,
        val source: String,
        val sourceOrder: Int,
        val position: Int,
        val relevance: Int,
    )

    /** AI discovery reads selected catalogs independently and includes the signed-in private cloud. */
    internal suspend fun searchEnabledCatalogs(query: String, limit: Int, platform: String? = null): CatalogSearch =
        withContext(Dispatchers.Default) { rankEnabledCatalogs(query, limit, platform) }

    private suspend fun rankEnabledCatalogs(query: String, limit: Int, platform: String?): CatalogSearch {
        val settings = repository.settings.value
        val enabled = settings.searchProviderIds
        val preferred = if (BuildConfig.THREE_CHANNELS) settings.preferredSearchProviderId else preferredProviderId()
        val cloudOwner = repository.account.value?.userId
        val sources = buildList {
            val publicSources = if (BuildConfig.THREE_CHANNELS) MusicProviders.searchOptions else MusicProviders.nativeSearch
            addAll(publicSources.filter { it in enabled && (platform == null || it == platform) })
            sortBy { if (it == preferred) 0 else 1 }
            if (MusicProviders.NETEASE in enabled &&
                (platform == CLOUD_SEARCH_SOURCE || cloudOwner != null && (platform == null || platform == MusicProviders.NETEASE))) {
                add(CLOUD_SEARCH_SOURCE)
            }
        }
        val accounts = sources.associateWith(::accountKeyFor)
        val normalize = Regex("[\\p{P}\\p{S}\\s]+")
        fun searchKey(value: String) = RecordingMatcher.normalize(value).replace(normalize, "")
        fun comparisonTrack(track: NativeTrack, source: String) =
            if (source == CLOUD_SEARCH_SOURCE) track.forCloudComparison() else track
        val queryKey = searchKey(query)
        fun relevance(track: NativeTrack): Int {
            val title = searchKey(track.title)
            val artist = searchKey(track.artist)
            return when {
                queryKey.isBlank() -> 3
                queryKey == title || queryKey == title + artist || queryKey == artist + title -> 0
                queryKey == artist || title.isNotBlank() && queryKey.contains(title) -> 1
                title.contains(queryKey) -> 2
                else -> 3
            }
        }
        suspend fun read(source: String): List<NativeTrack>? = try {
            when {
                source == CLOUD_SEARCH_SOURCE -> {
                    if (cloudOwner == null || repository.account.value?.userId != cloudOwner) null
                    else withContext(Dispatchers.Default) {
                        val cloudMatches = cloudLibrary.search(query)
                            .filter { SearchVersionPolicy.accepts(comparisonTrack(it, source), query) }
                            .map(library::annotate)
                            .sortedBy { relevance(comparisonTrack(it, source)) }
                        RecordingMatcher.displayTracks(cloudMatches).take(limit)
                    }
                }
                source in MusicProviders.nativeSearch && !provider(source).connection.value.configured -> null
                else -> browseSearchPage(source, query, limit, 0).items
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
        val pages = coroutineScope { sources.map { source -> async { source to read(source) } }.awaitAll().toMap() }
        val currentPages = pages.mapValues { (source, tracks) ->
            val current = if (source == CLOUD_SEARCH_SOURCE) repository.account.value?.userId == cloudOwner
                else accountKeyFor(source) == accounts[source]
            tracks.takeIf { current }
        }
        val ranked = sources.flatMapIndexed { sourceOrder, source ->
            currentPages[source].orEmpty().mapIndexed { index, track ->
                val comparable = comparisonTrack(track, source)
                CatalogHit(track, comparable, source, sourceOrder, index, relevance(comparable))
            }
        }.sortedWith(compareBy<CatalogHit> { it.relevance }
            .thenBy { if (it.relevance == 0) it.sourceOrder else it.position }
            .thenBy { if (it.relevance == 0) it.position else it.sourceOrder })
        val groups = mutableListOf<MutableList<CatalogHit>>()
        for (hit in ranked) {
            val group = groups.firstOrNull { candidates ->
                val first = candidates.first()
                val match = RecordingMatcher.compare(first.comparisonTrack, hit.comparisonTrack)
                match == RecordingMatcher.Match.SAME_SOURCE || match == RecordingMatcher.Match.CONFIRMED ||
                    (first.source != hit.source &&
                        RecordingMatcher.isPlaybackFallback(first.comparisonTrack, hit.comparisonTrack) &&
                        SearchVersionPolicy.versionTags(first.comparisonTrack) == SearchVersionPolicy.versionTags(hit.comparisonTrack))
            }
            if (group == null) groups.add(mutableListOf(hit)) else group.add(hit)
        }
        val matchesByTrackId = linkedMapOf<String, List<String>>()
        val tracks = groups.map { group ->
            val selected = group.minWith(compareBy(CatalogHit::relevance, CatalogHit::sourceOrder, CatalogHit::position))
            matchesByTrackId[selected.track.id] = (listOf(selected.source) + group.map { it.source }).distinct()
            if (selected.source == MusicProviders.APPLE) return@map selected.track
            val alternates = group.filter { it.source != CLOUD_SEARCH_SOURCE }.flatMap { hit ->
                listOfNotNull(hit.track.musicSource) + hit.track.alternateSources
            }
            selected.track.copy(alternateSources = (selected.track.alternateSources + alternates)
                .filter { it.providerId != MusicProviders.APPLE && it.key != selected.track.sourceKey }
                .distinctBy(MusicSourceRef::key))
        }
        return CatalogSearch(
            tracks, sources.filter { currentPages[it] == null }, sources.filter { currentPages[it]?.isEmpty() == true },
            matchesByTrackId, cloudOwner.takeIf { CLOUD_SEARCH_SOURCE in sources }, preferred,
        )
    }

    fun search(
        query: String,
        limit: Int = 50,
        offset: Int = 0,
        acceptCandidate: (NativeTrack) -> Boolean = { true },
    ): Flow<MusicSearchSnapshot> = flow {
        val preferred = preferredProviderId()
        val active = providers.filter { it.capabilities.search && it.connection.value.configured }
            .sortedBy { if (it.id == preferred) 0 else 1 }
        val errors = linkedMapOf<String, String>()
        var nextOffset: Int? = null
        for (source in active) {
            emit(MusicSearchSnapshot(loading = setOf(source.id)))
            val page = try {
                searchPage(source, query, limit, offset)
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                errors[source.id] = "请求超时，请稍后重试"
                MusicPage<NativeTrack>(emptyList())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                errors[source.id] = "暂时无法搜索，请稍后重试"
                MusicPage<NativeTrack>(emptyList())
            }
            // Eligibility filtering must not make a full source page look exhausted.
            // Even an entirely excluded page can have fresh songs on its next page.
            if (nextOffset == null) nextOffset = page.nextOffset
            val accepted = page.items.filter { SearchVersionPolicy.accepts(it, query) && acceptCandidate(it) }
                .map(library::annotate)
            if (accepted.isNotEmpty()) {
                emit(MusicSearchSnapshot(tracks = RecordingMatcher.displayTracks(accepted), nextOffset = page.nextOffset))
                return@flow
            }
        }
        if (repository.account.value != null) {
            emit(MusicSearchSnapshot(loading = setOf(MusicProviders.NETEASE)))
            val cloudTracks = try {
                cloudLibrary.search(query)
                    .filter { SearchVersionPolicy.accepts(it, query) && acceptCandidate(it) }
                    .map(library::annotate)
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                errors[MusicProviders.NETEASE] = "云盘搜索超时，请稍后重试"
                emptyList()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                errors[MusicProviders.NETEASE] = "暂时无法搜索云盘，请稍后重试"
                emptyList()
            }
            val cloudPage = RecordingMatcher.displayTracks(cloudTracks).drop(offset).take(limit)
            if (cloudPage.isNotEmpty()) {
                emit(MusicSearchSnapshot(
                    tracks = cloudPage,
                    nextOffset = nextOffset ?: (offset + cloudPage.size).takeIf { it < cloudTracks.size },
                ))
                return@flow
            }
        }
        emit(MusicSearchSnapshot(errors = errors, nextOffset = nextOffset))
    }

    /**
     * A same-provider search is safe to share only when the existing cache identity
     * matches exactly. The original query still goes to the provider unchanged.
     */
    private suspend fun searchPage(
        source: MusicProvider,
        query: String,
        limit: Int,
        offset: Int,
    ): MusicPage<NativeTrack> {
        val accountSignature = source.connection.value.account?.id.orEmpty()
        val key = "${source.id}:$accountSignature:$limit:$offset:$query"
        cachedSearch(key)?.let { return it }

        val acquired = inFlightSearchMutex.withLock {
            cachedSearch(key)?.let { return@withLock AcquiredSearch(cached = it) }
            inFlightSearches[key]?.let {
                it.waiters += 1
                return@withLock AcquiredSearch(inFlight = it)
            }
            val request = scope.async(start = CoroutineStart.LAZY) {
                val page = withTimeout(4_000L) { source.search(query, limit, offset) }
                // A request begun for a previous account must neither complete a new
                // account's waiters nor populate its cache entry.
                check(source.connection.value.account?.id.orEmpty() == accountSignature) {
                    "search_account_changed"
                }
                if (searchCache.size > 80) searchCache.clear()
                searchCache[key] = System.currentTimeMillis() to page
                page
            }
            InFlightSearch(request, waiters = 1).also {
                inFlightSearches[key] = it
                request.start()
            }.let { AcquiredSearch(inFlight = it) }
        }
        acquired.cached?.let { return it }
        val inFlight = requireNotNull(acquired.inFlight)
        var discardInFlight = false
        return try {
            inFlight.request.await().also {
                // The shared request can finish while this waiter is suspended. Do
                // not let an account switch in that gap surface old-account results.
                check(source.connection.value.account?.id.orEmpty() == accountSignature) {
                    "search_account_changed"
                }
            }
        } catch (error: CancellationException) {
            // A provider timeout cancels the shared request without cancelling this
            // caller. Drop that completed failure so a subsequent request can retry.
            discardInFlight = currentCoroutineContext().isActive
            throw error
        } catch (error: Exception) {
            discardInFlight = true
            throw error
        } finally {
            // Releasing a bounded in-memory reference must survive collector
            // cancellation; it never waits for the provider request to finish.
            withContext(NonCancellable) {
                releaseSearch(key, inFlight, discardInFlight)
            }
        }
    }

    private fun cachedSearch(key: String): MusicPage<NativeTrack>? =
        searchCache[key]?.takeIf { System.currentTimeMillis() - it.first < 180_000L }?.second

    private suspend fun releaseSearch(
        key: String,
        inFlight: InFlightSearch,
        discardInFlight: Boolean,
    ) {
        val cancelRequest = inFlightSearchMutex.withLock {
            if (inFlightSearches[key] !== inFlight) return@withLock false
            inFlight.waiters -= 1
            if (!discardInFlight && inFlight.waiters > 0) return@withLock false
            inFlightSearches.remove(key)
            !inFlight.request.isCompleted
        }
        if (cancelRequest) inFlight.request.cancel()
    }

    /**
     * Song lookup for the agent and assistant: every connected provider is searched in parallel,
     * each with its own bounded budget. Same-song hits from another provider become alternate
     * sources, so playback can pick a full version when one provider only offers a trial.
     */
    suspend fun searchCandidates(
        query: String,
        limit: Int,
        offset: Int = 0,
        providerIds: Set<String>? = null,
        acceptCandidate: (NativeTrack) -> Boolean = { true },
    ): List<NativeTrack> {
        val preferred = preferredProviderId()
        val enabled = repository.settings.value.searchProviderIds
        // A catalog can often be searched anonymously but not played; QQ playback needs a login.
        // Only the preferred catalog and signed-in ones may supply songs the player must then play.
        val active = providers.filter {
            it.id in enabled && it.capabilities.search && it.connection.value.configured && (providerIds == null || it.id in providerIds) &&
                (it.id == preferred || it.connection.value.account != null)
        }.sortedBy { if (it.id == preferred) 0 else 1 }
        val errors = linkedMapOf<String, String>()
        val pages = coroutineScope {
            active.map { source ->
                async {
                    try {
                        searchPage(source, query, limit, offset).items
                            .filter { SearchVersionPolicy.accepts(it, query) && acceptCandidate(it) }
                            .map(library::annotate)
                    } catch (e: CancellationException) {
                        // A provider timeout cancels only that request, never this search.
                        currentCoroutineContext().ensureActive()
                        synchronized(errors) { errors[source.id] = "请求超时，请稍后重试" }
                        emptyList()
                    } catch (_: Exception) {
                        synchronized(errors) { errors[source.id] = "暂时无法搜索，请稍后重试" }
                        emptyList()
                    }
                }
            }.awaitAll()
        }
        val merged = mergeProviderResults(pages)
        if (merged.isNotEmpty()) return merged
        if (MusicProviders.NETEASE in enabled && repository.account.value != null &&
            (providerIds == null || MusicProviders.NETEASE in providerIds)) {
            try {
                val cloud = cloudLibrary.search(query)
                    .filter { SearchVersionPolicy.accepts(it, query) && acceptCandidate(it) }
                    .map(library::annotate)
                val page = RecordingMatcher.displayTracks(cloud).drop(offset).take(limit)
                if (page.isNotEmpty()) return page
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                errors[MusicProviders.NETEASE] = "云盘搜索超时，请稍后重试"
            } catch (_: Exception) {
                errors[MusicProviders.NETEASE] = "暂时无法搜索云盘，请稍后重试"
            }
        }
        if (errors.isNotEmpty())
            throw IllegalStateException(errors.entries.joinToString("；") { "${MusicProviders.label(it.key)}：${it.value}" })
        return emptyList()
    }

    /** Round-robin by provider rank; a same-song hit from a later provider joins the earlier one as an alternate. */
    private fun mergeProviderResults(pages: List<List<NativeTrack>>): List<NativeTrack> {
        val ranked = buildList {
            for (index in 0 until (pages.maxOfOrNull { it.size } ?: 0)) pages.forEach { page -> page.getOrNull(index)?.let(::add) }
        }
        val merged = mutableListOf<NativeTrack>()
        for (track in RecordingMatcher.displayTracks(ranked)) {
            val provider = track.musicSource?.providerId
            val index = merged.indexOfFirst { existing ->
                existing.musicSource?.providerId != provider &&
                    (existing.alternateSources + listOfNotNull(existing.musicSource)).none { it.providerId == provider } &&
                    RecordingMatcher.isPlaybackFallback(existing, track)
            }
            if (index < 0) {
                merged += track
            } else {
                val existing = merged[index]
                merged[index] = existing.copy(
                    alternateSources = (existing.alternateSources + listOfNotNull(track.musicSource) + track.alternateSources)
                        .filter { it.key != existing.musicSource?.key }.distinctBy(MusicSourceRef::key),
                )
            }
        }
        return merged
    }

    /** Same-song candidates on other signed-in providers, used only when the current source is a trial or unavailable. */
    suspend fun crossProviderPlaybackCandidates(track: NativeTrack): List<NativeTrack> {
        val title = track.title.trim()
        if (title.isBlank() || track.artist.isBlank()) return emptyList()
        val known = (track.alternateSources + listOfNotNull(track.musicSource)).map { it.providerId }.toSet()
        val others = providers.filter {
            it.id !in known && it.capabilities.search && it.capabilities.playback &&
                it.connection.value.configured && it.connection.value.account != null
        }
        if (others.isEmpty()) return emptyList()
        val query = "$title ${track.artist.split(',', '/', '、').first().trim()}"
        return coroutineScope {
            others.map { source ->
                async {
                    try {
                        val items = searchPage(source, query, CROSS_PROVIDER_LIMIT, 0).items
                        items.filter { RecordingMatcher.isPlaybackFallback(track, it) }.also { matched ->
                            DiagnosticsLogStore.record("playback", "cross_provider_lookup", mapOf(
                                "requestedSource" to track.sourceKey, "provider" to source.id,
                                "resultCount" to items.size, "matchedCount" to matched.size,
                                "requestedDurationMs" to track.durationMs,
                                "topResults" to items.take(3).joinToString(" | ") { "${it.title}/${it.artist}/${it.album}/${it.durationMs}" },
                            ))
                        }
                    } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        DiagnosticsLogStore.record("playback", "cross_provider_lookup_failed", mapOf(
                            "requestedSource" to track.sourceKey, "provider" to source.id, "reason" to "timeout",
                        ))
                        emptyList()
                    } catch (error: Exception) {
                        DiagnosticsLogStore.record("playback", "cross_provider_lookup_failed", mapOf(
                            "requestedSource" to track.sourceKey, "provider" to source.id,
                            "reason" to error.message.orEmpty().take(160),
                        ))
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }
    }

    suspend fun searchCandidatesPage(
        query: String,
        limit: Int,
        offset: Int = 0,
        acceptCandidate: (NativeTrack) -> Boolean = { true },
    ): MusicPage<NativeTrack> {
        val snapshot = search(query, limit, offset, acceptCandidate).first { it.loading.isEmpty() }
        if (snapshot.tracks.isEmpty() && snapshot.errors.isNotEmpty())
            throw IllegalStateException(snapshot.errors.entries.joinToString("；") { "${MusicProviders.label(it.key)}：${it.value}" })
        return MusicPage(snapshot.tracks.take(limit), nextOffset = snapshot.nextOffset)
    }

    suspend fun resolveAudio(track: NativeTrack, quality: String): MusicAudioSource? {
        val source = track.musicSource ?: return null
        return provider(source.providerId).resolveAudio(source, quality)
    }

    suspend fun cloudPlaybackCandidates(track: NativeTrack): List<NativeTrack> =
        cloudLibrary.playbackCandidates(track)

    suspend fun refreshAccounts(onlyIfNeeded: Boolean = false) = accountRefreshMutex.withLock {
        if (onlyIfNeeded && _accountsReady.value) return@withLock
        val restored = supervisorScope {
            providers.map { source -> async {
                try {
                    withTimeoutOrNull(12_000L) {
                        source.refreshAccount()
                        true
                    } ?: false
                }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { false }
            } }.awaitAll().all { it }
        }
        // Initial null connections are not evidence of logout/account switching.
        if (restored) _accountsReady.value = true
        _initialAccountRestoreComplete.value = true
    }

    private companion object {
        const val CROSS_PROVIDER_LIMIT = 10
    }
}
