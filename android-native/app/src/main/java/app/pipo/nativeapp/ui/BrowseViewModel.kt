package app.pipo.nativeapp.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.pipo.nativeapp.BuildConfig
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.CLOUD_SEARCH_SOURCE
import app.pipo.nativeapp.data.ContinuousQueueSource
import app.pipo.nativeapp.data.FunctionalMusicFilter
import app.pipo.nativeapp.data.HomeRecommendationStore
import app.pipo.nativeapp.data.HomeRecommendationCaption
import app.pipo.nativeapp.data.HomeRecommendationQueueSource
import app.pipo.nativeapp.data.MixedTasteLoader
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.NativeSettings
import app.pipo.nativeapp.data.RecordingMatcher
import app.pipo.nativeapp.data.TrackDedupe
import java.time.LocalDate
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.RecommendationFeed
import app.pipo.nativeapp.data.userMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Screen snapshots outlive tab/player navigation and never commit a playback queue. */
internal class BrowseViewModel : ViewModel() {
    private data class SearchOrder(val providers: Set<String>, val preferredProvider: String)

    private fun NativeSettings.searchOrder() = SearchOrder(searchProviderIds, preferredSearchProviderId)

    var accountId by mutableStateOf<Long?>(null)
        private set
    var recommendations by mutableStateOf<List<NativeTrack>>(emptyList())
        private set
    // A preview and its final reranking are one batch. Only a new batch changes the backdrop.
    var homeBatchCoverUrl by mutableStateOf<String?>(null)
        private set
    var recommendationReasons by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var homeMessage by mutableStateOf("")
        private set
    var homeCaption by mutableStateOf("")
        private set
    var dismissedTrack by mutableStateOf<NativeTrack?>(null)
        private set
    private var dismissedIndex = 0
    var homeLoading by mutableStateOf(true)
        private set
    var homeAppending by mutableStateOf(false)
        private set
    var homeError by mutableStateOf<String?>(null)
        private set
    var query by mutableStateOf("")
        private set
    var results by mutableStateOf<List<NativeTrack>>(emptyList())
        private set
    var searchLoading by mutableStateOf(false)
        private set
    var searchError by mutableStateOf<String?>(null)
        private set
    var searchHasMore by mutableStateOf(false)
        private set
    var submitted by mutableStateOf(false)
        private set
    var libraryError by mutableStateOf<String?>(null)
        private set
    var cloudLoading by mutableStateOf(false)
        private set
    var cloudError by mutableStateOf<String?>(null)
        private set
    private var searchJob: Job? = null
    private var searchRevision = 0L
    private var submittedSearchOrder: SearchOrder? = null
    private val searchOffsets = linkedMapOf<String, Int>()
    private val failedSearchSources = linkedSetOf<String>()
    private val searchTracksBySource = linkedMapOf<String, List<NativeTrack>>()
    private var cloudJob: Job? = null
    private var cloudOwner: Long? = null
    private var cloudRevision = 0L
    private var homeJob: Job? = null
    private var captionJob: Job? = null
    private var captionRevision = 0L
    private var captionTrackIds = emptyList<String>()
    private val captionWriter = HomeRecommendationCaption(PipoGraph.repository)
    private var libraryJob: Job? = null

    private val homeMutex = Mutex()
    private var homeAccountKey = "guest"
    private var homeCatalogIds = emptySet<String>()
    private var homeBatchRevision = 0L
    private var homeBatchTracks = emptyList<NativeTrack>()
    private var homeReady = false
    private var refreshDay = ""
    private var homeTasteRevision = -1L
    private var lastHomeAttemptTasteRevision: Long? = null
    val wallRotation = HomeWallRotation(viewModelScope, { recommendations }, ::homeTrackEligibility) { id, next ->
        val index = recommendations.indexOfFirst { it.id == id }
        if (index >= 0 && ownsHomeTaste(homeAccountKey, homeTasteRevision) && !homeLoading && !homeAppending) {
            recommendations = recommendations.toMutableList().apply { set(index, next) }
            // A replacement is for browsing only. Do not enqueue it through pendingTracks().
            homeBatchTracks = homeBatchTracks.filterNot { it.id == id }
            recommendationReasons = recommendationReasons - id
            persistHome()
        }
    }
    private var lastHomeAttemptNanos: Long? = null
    private fun homeSnapshot() = HomeRecommendationStore.Snapshot(
        tracks = recommendations, message = homeMessage, refreshDay = refreshDay,
        caption = homeCaption, tasteRevision = homeTasteRevision, catalogIds = homeCatalogIds,
    )

    init {
        if (BuildConfig.THREE_CHANNELS) {
            viewModelScope.launch {
                PipoGraph.repository.settings.map { it.searchOrder() }.distinctUntilChanged()
                    .collect { order ->
                        val submittedOrder = submittedSearchOrder ?: return@collect
                        when {
                            submittedOrder.preferredProvider != order.preferredProvider -> search()
                            submittedOrder.providers != order.providers -> resetSearch()
                        }
                    }
            }
        }
        viewModelScope.launch {
            PipoGraph.music.library.state.map { library ->
                library.playlists.flatMap { it.tracks }.map { it.sourceKey }.toSet()
            }.distinctUntilChanged().collectLatest { sources ->
                PipoGraph.library.invalidate()
                if (sources.isNotEmpty()) {
                    val owner = homeAccountKey
                    homeJob?.join()
                    if (owner == homeAccountKey && homeReady && recommendations.isEmpty()) {
                        startHomeRefresh(refreshCollection = false)
                    }
                }
            }
        }
        viewModelScope.launch {
            // A first QQ-only account can acquire its taste sample before any playlist
            // detail is opened. Refill an empty home when that background profile arrives.
            val loader = MixedTasteLoader(PipoGraph.music)
            PipoGraph.tasteProfileStore.flow.map { profile ->
                profile?.let { it.sourceAccountKey to it.derivedAt }
            }.distinctUntilChanged().collectLatest { profile ->
                if (profile == null || profile.first != loader.currentAccountKey()) return@collectLatest
                val owner = homeAccountKey
                homeJob?.join()
                if (owner == homeAccountKey && homeReady && recommendations.isEmpty() &&
                    profile.first == loader.currentAccountKey()) {
                    startHomeRefresh(refreshCollection = false)
                }
            }
        }
        viewModelScope.launch {
            PipoGraph.userTaste.revision.collectLatest { revision ->
                val owner = homeAccountKey
                if (!ownsHomeTaste(owner, revision) || homeTasteRevision == revision) return@collectLatest
                val staleJob = homeJob?.takeIf { lastHomeAttemptTasteRevision != revision }
                staleJob?.cancel()

                val previous = recommendations
                val eligible = filterHomeTracks(previous)
                if (!ownsHomeTaste(owner, revision) || homeTasteRevision == revision) return@collectLatest
                val removed = previous.toSet() - eligible.toSet()
                recommendations = recommendations.filterNot { it in removed }
                homeBatchTracks = homeBatchTracks.filterNot { it in removed }
                recommendationReasons = emptyMap()
                homeMessage = ""
                clearHomeCaption()

                // Coalesce several facts learned from the same conversation.
                delay(750L)
                staleJob?.join()
                if (ownsHomeTaste(owner, revision) && shouldRefreshHome()) startHomeRefresh(refreshCollection = false)
            }
        }
        viewModelScope.launch {
            // Resolve the account before issuing recommendations for an initial null account.
            try { PipoGraph.music.refreshAccounts(onlyIfNeeded = true) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { libraryError = e.userMessage("账号刷新失败") }
            // Enabling a catalog changes the pool. Changing only playback priority keeps this batch.
            combine(PipoGraph.repository.account, PipoGraph.music.qqTransport.connection,
                PipoGraph.repository.settings.map { it.searchProviderIds }.distinctUntilChanged(),
            ) { account, qq, catalogs ->
                Triple(account?.userId, HomeRecommendationStore.qqAccountId(qq), catalogs)
            }.distinctUntilChanged().collectLatest { (userId, qqId, catalogs) ->
                resetSearch()
                if (cloudOwner != userId) {
                    cloudOwner = userId
                    cloudRevision++
                    cloudJob?.cancel()
                    cloudLoading = false
                    cloudError = null
                }
                homeReady = false
                clearHomeCaption()
                homeJob?.cancelAndJoin()
                homeMutex.withLock {
                    accountId = userId
                    lastHomeAttemptNanos = null
                    lastHomeAttemptTasteRevision = null
                    homeAccountKey = HomeRecommendationStore.accountKey(userId, qqId)
                    homeCatalogIds = catalogs
                    homeBatchRevision++
                    wallRotation.reset()
                    recommendations = emptyList()
                    homeBatchCoverUrl = null
                    recommendationReasons = emptyMap()
                    homeMessage = ""
                    homeLoading = true
                    homeAppending = false
                    PipoGraph.library.invalidate()
                    val cached = PipoGraph.homeRecommendationStore.load(homeAccountKey)
                        .takeIf { it.catalogIds == catalogs } ?: HomeRecommendationStore.Snapshot()
                    var revision: Long
                    var tracks: List<NativeTrack>
                    do {
                        revision = PipoGraph.userTaste.revision.value
                        val eligible = filterHomeTracks(cached.tracks)
                        tracks = PipoGraph.recommendationFeedbackLog.removals().deprioritize(eligible)
                    } while (revision != PipoGraph.userTaste.revision.value)
                    recommendations = tracks
                    homeBatchCoverUrl = tracks.firstArtwork()
                    homeBatchTracks = tracks
                    homeTasteRevision = cached.tasteRevision
                    if (tracks == cached.tracks && cached.tasteRevision == revision) {
                        homeMessage = cached.message
                        homeCaption = cached.caption
                        captionTrackIds = if (cached.caption.isNotBlank()) tracks.take(24).map { it.id } else emptyList()
                    }
                    refreshDay = cached.refreshDay
                    dismissedTrack = null
                    homeError = null
                    homeLoading = false
                    homeReady = true
                }
                if (shouldRefreshHome()) refreshHome() else {
                    refreshLibrary()
                    describeCurrentBatch()
                }
            }
        }
    }

    /** Reuses today's feed while it still reflects the current taste revision. */
    fun ensureHome() {
        refreshLibrary()
        if (homeReady && shouldRefreshHome()) refreshHome()
    }

    private fun shouldRefreshHome(): Boolean {
        val revision = PipoGraph.userTaste.revision.value
        if (homeTasteRevision != revision && lastHomeAttemptTasteRevision != revision) return true
        return (homeTasteRevision != revision || refreshDay != LocalDate.now().toString() || recommendations.isEmpty()) &&
            lastHomeAttemptNanos?.let { System.nanoTime() - it >= 30_000_000_000L } != false
    }

    private fun ownsHomeTaste(owner: String, revision: Long): Boolean =
        owner == homeAccountKey && homeReady && revision == PipoGraph.userTaste.revision.value

    private fun homeTrackEligibility(): (NativeTrack) -> Boolean {
        val rejected = PipoGraph.recommendationFeedbackLog.globallyRejected()
        val semantics = PipoGraph.trackSemanticStore
        val taste = PipoGraph.userTaste.explicitTaste
        return { track ->
            !rejected.contains(track) && !FunctionalMusicFilter.isReligious(track) &&
                taste.explicitScore(track, semantics.get(track.id)) >= 0.0
        }
    }

    private suspend fun filterHomeTracks(tracks: List<NativeTrack>): List<NativeTrack> {
        if (tracks.isEmpty()) return tracks
        return withContext(Dispatchers.Default) {
            PipoGraph.trackSemanticStore.awaitLoaded()
            tracks.filter(homeTrackEligibility())
        }
    }

    private fun List<NativeTrack>.firstArtwork() =
        firstNotNullOfOrNull { it.artworkUrl?.takeIf(String::isNotBlank) }

    fun refreshHome() = startHomeRefresh(refreshCollection = true)

    private fun startHomeRefresh(refreshCollection: Boolean) {
        if (!homeReady || homeJob?.isCompleted == false) return
        homeLoading = true
        homeAppending = false
        homeError = null
        val owner = homeAccountKey
        val tasteRevision = PipoGraph.userTaste.revision.value
        val startedAt = System.nanoTime()
        lastHomeAttemptNanos = startedAt
        lastHomeAttemptTasteRevision = tasteRevision
        val refreshId = startedAt.toString()
        DiagnosticsLogStore.record("recommendation", "home_refresh_started",
            mapOf("refreshId" to refreshId, "previousCount" to recommendations.size))
        homeJob = viewModelScope.launch {
            var outcome = "cancelled"
            try {
                homeMutex.withLock {
                    if (!ownsHomeTaste(owner, tasteRevision)) return@withLock
                    val lockWaitMs = (System.nanoTime() - startedAt) / 1_000_000L
                    val publishedKeys = HashSet<String>()
                    var firstBatchPublished = false
                    suspend fun applyFeed(feed: RecommendationFeed, complete: Boolean) = withContext(Dispatchers.Main.immediate) {
                        if (!ownsHomeTaste(owner, tasteRevision)) return@withContext
                        val eligible = feed.tracks.filter(homeTrackEligibility()).distinctBy(TrackDedupe::songKey)
                        val fresh = eligible.filter { publishedKeys.add(TrackDedupe.songKey(it)) }
                        if (fresh.isNotEmpty()) {
                            val first = !firstBatchPublished
                            if (first) {
                                homeBatchRevision++
                                wallRotation.reset()
                                recommendations = fresh
                                homeBatchCoverUrl = fresh.firstArtwork()
                                homeTasteRevision = tasteRevision
                                recommendationReasons = emptyMap()
                                dismissedTrack = null
                                clearHomeCaption()
                                firstBatchPublished = true
                            } else {
                                recommendations = recommendations + fresh
                                if (homeBatchCoverUrl == null) homeBatchCoverUrl = fresh.firstArtwork()
                            }
                            recommendationReasons = recommendationReasons + feed.reasons.filterKeys { id -> fresh.any { it.id == id } }
                            homeBatchTracks = eligible
                            refreshDay = LocalDate.now().toString()
                            homeLoading = false
                            homeAppending = !complete
                            DiagnosticsLogStore.record("recommendation", if (first) "home_first_batch_ready" else "home_batch_appended", mapOf(
                                "refreshId" to refreshId, "addedCount" to fresh.size,
                                "trackCount" to recommendations.size,
                                "elapsedMs" to (System.nanoTime() - startedAt) / 1_000_000L))
                        }
                        if (complete && firstBatchPublished) {
                            // The complete feed includes AI priorities and all taste signals;
                            // preview arrival order must not become the final home ranking.
                            recommendations = eligible
                            recommendationReasons = feed.reasons.filterKeys { id -> eligible.any { it.id == id } }
                            homeBatchTracks = eligible
                        }
                        if (complete) homeMessage = if (eligible.size == feed.tracks.size) feed.message else ""
                        else if (firstBatchPublished) homeMessage = "根据你的口味，混合熟悉的歌和新发现"
                        // Persist the first playable batch too, even if later recall is cancelled.
                        if (fresh.isNotEmpty() || complete) PipoGraph.homeRecommendationStore.save(owner, homeSnapshot())
                    }
                    // Keep cached music immediately usable while collection data refreshes.
                    // Ready-data notifications retry an empty feed without starting more I/O.
                    if (refreshCollection) refreshLibrary()
                    DiagnosticsLogStore.record("recommendation", "home_library_refresh_requested", mapOf(
                        "refreshId" to refreshId, "lockWaitMs" to lockWaitMs,
                        "refreshCollection" to refreshCollection,
                        "elapsedMs" to (System.nanoTime() - startedAt) / 1_000_000L))
                    val exclusions = if (homeTasteRevision == tasteRevision) recommendations else emptyList()
                    val feed = PipoGraph.recommendEngine.homeFeed(
                        excludeIds = exclusions.mapNotNull { it.neteaseId }.toSet(), wantCount = 24,
                        excludeSongKeys = exclusions.mapTo(HashSet()) { TrackDedupe.songKey(it) },
                        onProgress = { applyFeed(it, complete = false) },
                        requestId = refreshId,
                    )
                    applyFeed(feed, complete = true)
                    if (!ownsHomeTaste(owner, tasteRevision)) return@withLock
                    describeCurrentBatch()
                    DiagnosticsLogStore.record("recommendation", "home_feed_ready", mapOf(
                        "refreshId" to refreshId, "trackCount" to feed.tracks.size,
                        "elapsedMs" to (System.nanoTime() - startedAt) / 1_000_000L))
                    outcome = if (feed.tracks.isNotEmpty()) "success" else "empty"
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                outcome = "failed"
                if (ownsHomeTaste(owner, tasteRevision)) homeError = e.userMessage("推荐加载失败")
            }
            finally {
                homeLoading = false
                homeAppending = false
                DiagnosticsLogStore.record("recommendation", "home_refresh_finished", mapOf(
                    "refreshId" to refreshId, "outcome" to outcome,
                    "elapsedMs" to (System.nanoTime() - startedAt) / 1_000_000L))
            }
        }
    }

    private fun clearHomeCaption() {
        captionJob?.cancel()
        captionRevision++
        captionTrackIds = emptyList()
        homeCaption = ""
    }

    /** Caption work never holds up playable recommendations or the next refresh. */
    private fun describeCurrentBatch() {
        val tasteRevision = PipoGraph.userTaste.revision.value
        if (homeTasteRevision != tasteRevision) return
        val tracks = recommendations.take(24)
        val ids = tracks.map { it.id }
        if (ids == captionTrackIds) return
        captionTrackIds = ids
        val revision = ++captionRevision
        captionJob?.cancel()
        homeCaption = ""
        if (tracks.isEmpty()) return
        val owner = homeAccountKey
        val reasons = recommendationReasons.toMap()
        captionJob = viewModelScope.launch {
            val caption = captionWriter.write(tracks, reasons) ?: return@launch
            homeMutex.withLock {
                if (!ownsHomeTaste(owner, tasteRevision) || revision != captionRevision) return@withLock
                homeCaption = caption
                try { PipoGraph.homeRecommendationStore.save(owner, homeSnapshot()) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* Keep the generated caption visible if only persistence failed. */ }
            }
        }
    }

    /** Reuses the player's near-end, in-flight, backoff and final queue dedupe safeguards. */
    fun homeContinuousSource(): ContinuousQueueSource {
        val owner = homeAccountKey
        val batch = homeBatchRevision
        val initialSongKeys = recommendations.mapTo(HashSet()) { TrackDedupe.songKey(it) }
        val continuation = HomeRecommendationQueueSource(owner, recommendations)
        return object : ContinuousQueueSource {
            override fun snapshot() = continuation.snapshot()
            override fun permitsDefaultFallback() = false
            override fun acceptsResolved(track: NativeTrack) = owner == homeAccountKey && homeReady &&
                continuation.acceptsResolved(track)
            override fun pendingTracks(): List<NativeTrack> {
                if (owner != homeAccountKey || !homeReady || batch != homeBatchRevision) return emptyList()
                val accepts = homeTrackEligibility()
                return homeBatchTracks.filter { TrackDedupe.songKey(it) !in initialSongKeys && accepts(it) }
            }
            override suspend fun fetchMore(excludeIds: Set<Long>): List<NativeTrack> {
                // The refresh owns recall already. Do not queue a second network pass
                // behind it while its next ready batch can arrive through pendingTracks.
                if (homeJob?.isActive == true) return emptyList()
                return fetchFresh(excludeIds)
            }
            private suspend fun fetchFresh(excludeIds: Set<Long>): List<NativeTrack> =
                withContext(Dispatchers.Main.immediate) {
                    homeMutex.withLock {
                        if (owner != homeAccountKey || !homeReady) return@withLock emptyList()
                        val tasteRevision = PipoGraph.userTaste.revision.value
                        // Refreshing home does not interrupt an already playing batch. Its
                        // source keeps its own anchor/history and cannot write into the new home.
                        val currentBatch = if (batch == homeBatchRevision) recommendations else emptyList()
                        continuation.rememberTracks(currentBatch)
                        val exclusions = excludeIds + currentBatch.mapNotNull { it.neteaseId }
                        val more = continuation.fetchMore(exclusions)
                        if (owner != homeAccountKey || !homeReady) return@withLock emptyList()
                        // Empty results use the player's bounded backoff, never a frame-by-frame retry.
                        check(more.isNotEmpty()) { "暂时没有合适的新歌，稍后继续补充" }
                        if (batch == homeBatchRevision && ownsHomeTaste(owner, tasteRevision)) {
                            recommendations = (recommendations + more).takeLast(200)
                            describeCurrentBatch()
                            PipoGraph.homeRecommendationStore.save(owner, homeSnapshot())
                        }
                        more
                    }
                }
        }
    }

    fun dismissRecommendation(track: NativeTrack) {
        if (!homeReady) return
        val index = recommendations.indexOfFirst { it.id == track.id }
        if (index < 0) return
        PipoGraph.recommendationFeedbackLog.reject(track, "home_not_interested")
        dismissedTrack = track
        dismissedIndex = index
        recommendations = recommendations.filterNot { it.id == track.id }
        homeMessage = ""
        describeCurrentBatch()
        persistHome()
    }

    fun undoDismissal() {
        val track = dismissedTrack ?: return
        if (!homeReady) return
        PipoGraph.recommendationFeedbackLog.restoreHomeDismissal(track)
        dismissedTrack = null
        val accepts = homeTrackEligibility()
        if (recommendations.none { it.id == track.id } && accepts(track)) {
            recommendations = recommendations.toMutableList().apply {
                add(dismissedIndex.coerceIn(0, size), track)
            }
            homeMessage = ""
            describeCurrentBatch()
            persistHome()
        }
    }

    private fun persistHome() {
        val owner = homeAccountKey
        viewModelScope.launch {
            homeMutex.withLock {
                if (owner == homeAccountKey) {
                    try { PipoGraph.homeRecommendationStore.save(owner, homeSnapshot()) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { DiagnosticsLogStore.record("recommendation", "home_cache_save_failed", mapOf("error" to e.javaClass.simpleName)) }
                }
            }
        }
    }

    fun refreshLibrary() {
        if (libraryJob?.isActive == true) return
        libraryJob = viewModelScope.launch {
            libraryError = null
            try {
                // Tab switches and foregrounding reuse a recent directory read; only a read that
                // actually ran can change the library, so only then drop the recommendation cache.
                if (PipoGraph.music.library.refresh()) PipoGraph.library.invalidate()
                PipoGraph.distillCoordinator.ensureMixed()
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { libraryError = e.userMessage("资料库刷新失败") }
        }
    }

    fun refreshCloud() {
        val repository = PipoGraph.repository
        val owner = repository.account.value?.userId ?: return
        if (cloudLoading && cloudOwner == owner) return
        cloudJob?.cancel()
        cloudOwner = owner
        val revision = ++cloudRevision
        cloudLoading = true
        cloudError = null
        cloudJob = viewModelScope.launch {
            try {
                repository.cloudDiskTracksForBrowse(forceRefresh = true)
                if (revision == cloudRevision && repository.account.value?.userId == owner) PipoGraph.library.invalidate()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (revision == cloudRevision && repository.account.value?.userId == owner) {
                    cloudError = e.userMessage("云盘加载失败，请稍后重试")
                }
            } finally {
                if (revision == cloudRevision) cloudLoading = false
            }
        }
    }

    fun editQuery(value: String) {
        query = value
        resetSearch()
    }

    private fun resetSearch() {
        searchRevision++
        searchJob?.cancel()
        submittedSearchOrder = null
        searchOffsets.clear()
        failedSearchSources.clear()
        searchTracksBySource.clear()
        results = emptyList()
        submitted = false
        searchLoading = false
        searchHasMore = false
        searchError = null
    }

    fun search() {
        if (query.isBlank()) return
        resetSearch()
        if (BuildConfig.THREE_CHANNELS) submittedSearchOrder = PipoGraph.repository.settings.value.searchOrder()
        submitted = true
        searchPage(initial = true)
    }

    fun loadMoreSearch() = searchPage()

    fun retrySearch() {
        if (failedSearchSources.isEmpty()) search() else searchPage(retry = true)
    }

    private fun searchPage(initial: Boolean = false, retry: Boolean = false) {
        if (!submitted || searchLoading) return
        val keyword = query.trim()
        val revision = searchRevision
        val order = submittedSearchOrder
        fun isCurrent(): Boolean = revision == searchRevision &&
            (!BuildConfig.THREE_CHANNELS || order == PipoGraph.repository.settings.value.searchOrder())

        searchLoading = true
        searchJob = viewModelScope.launch {
            try {
                val music = PipoGraph.music
                if (initial) {
                    val sources = music.browseSearchSources()
                    if (!isCurrent()) return@launch
                    sources.forEach { source ->
                        searchOffsets[source] = 0
                        if (BuildConfig.THREE_CHANNELS) searchTracksBySource[source] = emptyList()
                    }
                }
                val sources = searchOffsets.keys.filter { (it in failedSearchSources) == retry }
                suspend fun loadSource(source: String): Boolean {
                    if (!isCurrent()) return false
                    val offset = searchOffsets.getValue(source)
                    val page = try {
                        music.browseSearchPage(source, keyword, limit = 50, offset = offset)
                    } catch (_: TimeoutCancellationException) {
                        currentCoroutineContext().ensureActive()
                        if (isCurrent()) failedSearchSources += source
                        return false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        if (isCurrent()) failedSearchSources += source
                        return false
                    }
                    if (!isCurrent()) return false
                    failedSearchSources -= source
                    if (page.nextOffset == null) searchOffsets.remove(source) else searchOffsets[source] = page.nextOffset
                    val merged = if (BuildConfig.THREE_CHANNELS) {
                        searchTracksBySource[source] = RecordingMatcher.uniqueSources(searchTracksBySource.getValue(source) + page.items)
                        val tracksBySource = searchTracksBySource.values
                        val count = tracksBySource.maxOfOrNull { it.size } ?: 0
                        RecordingMatcher.uniqueSources(buildList {
                            for (index in 0 until count) {
                                for (tracks in tracksBySource) tracks.getOrNull(index)?.let { add(it) }
                            }
                        })
                    } else {
                        RecordingMatcher.displayTracks(results + page.items)
                    }
                    val grew = merged.size > results.size
                    results = merged
                    return grew
                }
                if (BuildConfig.THREE_CHANNELS) {
                    coroutineScope {
                        sources.forEach { source -> launch { loadSource(source) } }
                    }
                } else {
                    for (source in sources) {
                        if (loadSource(source) && !retry) break
                    }
                }
                if (!isCurrent()) return@launch
                searchError = failedSearchSources.takeIf { it.isNotEmpty() }
                    ?.joinToString("、") { if (it == CLOUD_SEARCH_SOURCE) "网易云盘" else MusicProviders.fullLabel(it) }
                    ?.let { "${it}暂时无法搜索，请稍后重试" }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (isCurrent()) searchError = "搜索失败，请检查网络后重试"
            } finally {
                if (isCurrent()) {
                    searchHasMore = searchOffsets.keys.any { it !in failedSearchSources }
                    searchLoading = false
                }
            }
        }
    }
}
