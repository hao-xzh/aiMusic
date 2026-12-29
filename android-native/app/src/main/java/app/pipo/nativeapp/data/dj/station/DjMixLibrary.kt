package app.pipo.nativeapp.data.dj.station

import android.content.Context
import app.pipo.nativeapp.data.BehaviorPreferenceSnapshot
import app.pipo.nativeapp.data.CLOUD_DISK_PLAYLIST_ID
import app.pipo.nativeapp.data.HomeRecommendationStore
import app.pipo.nativeapp.data.MusicProvider
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.NativeTrackJson
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.PipoRepository
import app.pipo.nativeapp.data.RecommendationFeedbackLog
import app.pipo.nativeapp.data.SearchVersionPolicy
import app.pipo.nativeapp.data.TrackDedupe
import app.pipo.nativeapp.data.TrackStructure
import app.pipo.nativeapp.data.UserTasteSnapshot
import app.pipo.nativeapp.data.agent.resolve.ArtistResolver
import app.pipo.nativeapp.data.dj.DjLyricRepeats
import app.pipo.nativeapp.data.dj.DjVersionFilter
import app.pipo.nativeapp.playback.transition.SectionLabels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

/**
 * 一首已分析过的歌的节拍、调性与前后段摘要。
 */
data class DjMixEntry(
    val track: NativeTrack,
    val bpm: Int?,
    /** Camelot 调号（如 8A）；调性不可信时 null。 */
    val camelot: String?,
    /** 第一次开口前的伴奏小节数。 */
    val introBars: Int?,
    /** 最后一句唱完后的伴奏小节数。 */
    val outroBars: Int?,
    /** 开头 / 结尾 8 小节的打击感 0..1；旧缓存没有这个字段时 null。 */
    val drumsHead: Float?,
    val drumsTail: Float?,
    /** 第一段副歌开始的秒数；认不出副歌时 null。 */
    val chorusS: Int?,
    val durationS: Int,
    val updatedAtMs: Long,
    /** 前奏 / 尾奏 / 第一段副歌的和弦进行（相对调级数，如 "4536"，见 [DjChords]）；认不出时 null。 */
    val introChords: String? = null,
    val outroChords: String? = null,
    val chorusChords: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("track", NativeTrackJson.encode(track))
        .put("bpm", bpm ?: JSONObject.NULL)
        .put("camelot", camelot ?: JSONObject.NULL)
        .put("introBars", introBars ?: JSONObject.NULL)
        .put("outroBars", outroBars ?: JSONObject.NULL)
        .put("drumsHead", drumsHead?.toDouble() ?: JSONObject.NULL)
        .put("drumsTail", drumsTail?.toDouble() ?: JSONObject.NULL)
        .put("chorusS", chorusS ?: JSONObject.NULL)
        .put("durationS", durationS)
        .put("updatedAtMs", updatedAtMs)
        .put("introChords", introChords ?: JSONObject.NULL)
        .put("outroChords", outroChords ?: JSONObject.NULL)
        .put("chorusChords", chorusChords ?: JSONObject.NULL)

    companion object {
        fun fromJson(o: JSONObject): DjMixEntry? = runCatching {
            fun optInt(key: String): Int? = if (o.isNull(key)) null else o.optInt(key)
            fun optFloat(key: String): Float? = if (o.isNull(key)) null else o.optDouble(key).toFloat()
            DjMixEntry(
                track = NativeTrackJson.decode(o.getJSONObject("track")) ?: return null,
                bpm = optInt("bpm"),
                camelot = o.optString("camelot").takeIf { it.isNotBlank() && it != "null" },
                introBars = optInt("introBars"),
                outroBars = optInt("outroBars"),
                drumsHead = optFloat("drumsHead"),
                drumsTail = optFloat("drumsTail"),
                chorusS = optInt("chorusS"),
                durationS = o.optInt("durationS"),
                updatedAtMs = o.optLong("updatedAtMs"),
                introChords = o.optString("introChords").takeIf { it.isNotBlank() && it != "null" },
                outroChords = o.optString("outroChords").takeIf { it.isNotBlank() && it != "null" },
                chorusChords = o.optString("chorusChords").takeIf { it.isNotBlank() && it != "null" },
            )
        }.getOrNull()

        /** 由完整结构分析算出摘要；有歌词人声区间时用它判断开口/收口，否则用音频人声能量。 */
        fun from(track: NativeTrack, s: TrackStructure, now: Long): DjMixEntry {
            val vocals = PipoGraph.trackStructureStore.vocals(track.id)
            val bars = s.bars
            fun barAt(ms: Long): Int = s.barIndexAt(ms / 1000f).coerceIn(0, (bars.size - 1).coerceAtLeast(0))
            val firstSoundBar = barAt((s.firstSoundS * 1000).toLong())
            val lastSoundBar = barAt((s.lastSoundS * 1000).toLong())
            val firstVocalBar = vocals?.firstVocalStartMs()?.let(::barAt)
                ?: s.barVocal.indexOfFirst { it >= VOCAL_THRESHOLD }.takeIf { it >= 0 }
            val lastVocalBar = vocals?.lastVocalEndMs()?.let(::barAt)
                ?: s.barVocal.indexOfLast { it >= VOCAL_THRESHOLD }.takeIf { it >= 0 }
            val instrumental = vocals?.instrumental == true || (firstVocalBar == null && lastVocalBar == null)
            val percussive = s.barPercussive.takeIf { it.size == bars.size && bars.isNotEmpty() }
            fun meanPercussive(from: Int, until: Int): Float? {
                percussive ?: return null
                val range = (from.coerceAtLeast(0) until until.coerceAtMost(percussive.size))
                return if (range.isEmpty()) null else range.map { percussive[it] }.average().toFloat()
            }
            val choruses = runCatching { SectionLabels.choruses(s, vocals, DjLyricRepeats.get(track.id)) }.getOrDefault(emptyList())
            // 和弦进行：开口前最后 8 小节、最后一句之后的 8 小节、第一段副歌的前 8 小节（纯音乐取头尾 8 小节）。
            val introFrom = if (instrumental || firstVocalBar == null) firstSoundBar else maxOf(firstSoundBar, firstVocalBar - CHORD_BARS)
            val introUntil = if (instrumental || firstVocalBar == null) firstSoundBar + CHORD_BARS else firstVocalBar
            val outroFrom = if (instrumental || lastVocalBar == null) lastSoundBar - CHORD_BARS + 1 else lastVocalBar + 1
            val chorusBar = choruses.firstOrNull()?.let { barAt(it.startMs) }
            return DjMixEntry(
                track = track,
                bpm = s.bpm?.takeIf { s.bpmConfidence >= MIN_BPM_CONFIDENCE && it > 0f }?.roundToInt(),
                camelot = s.key?.takeIf { s.keyConfidence >= MIN_KEY_CONFIDENCE }?.let { camelot(it, s.minor == true) },
                introBars = if (instrumental) null else firstVocalBar?.let { (it - firstSoundBar).coerceAtLeast(0) },
                outroBars = if (instrumental) null else lastVocalBar?.let { (lastSoundBar - it).coerceAtLeast(0) },
                drumsHead = meanPercussive(firstSoundBar, firstSoundBar + EDGE_BARS),
                drumsTail = meanPercussive(lastSoundBar - EDGE_BARS + 1, lastSoundBar + 1),
                chorusS = choruses.firstOrNull()?.let { (it.startMs / 1000).toInt() },
                durationS = s.durationS.roundToInt(),
                updatedAtMs = now,
                introChords = DjChords.progression(s, introFrom, introUntil, MIN_KEY_CONFIDENCE, CHORD_BARS),
                outroChords = DjChords.progression(s, outroFrom, lastSoundBar + 1, MIN_KEY_CONFIDENCE, CHORD_BARS),
                chorusChords = chorusBar?.let { DjChords.progression(s, it, it + CHORD_BARS, MIN_KEY_CONFIDENCE, CHORD_BARS) },
            )
        }

        /**
         * 上一首交出去那段（尾奏，没有就副歌）和下一首进来那段（前奏，没有就副歌）是不是同一套和弦（0..1）。
         * 排歌时 ≥ [CHORD_MATCH_MIN] 当“同和弦”加分；给 AI 的数据行里也能直接看到。
         */
        fun chordMatch(a: DjMixEntry?, b: DjMixEntry?): Double {
            a ?: return 0.0
            b ?: return 0.0
            return DjChords.match(a.outroChords ?: a.chorusChords, b.introChords ?: b.chorusChords)
        }

        const val CHORD_MATCH_MIN = 0.75
        private const val CHORD_BARS = 8

        /** 标准 Camelot 记号：大调 B、小调 A；C 大调 = 8B，A 小调 = 8A。 */
        fun camelot(tonic: Int, minor: Boolean): String {
            val major = if (minor) (tonic + 3).mod(12) else tonic.mod(12)
            val number = ((major * 7).mod(12) + 7).mod(12) + 1
            return "$number${if (minor) 'A' else 'B'}"
        }

        private const val VOCAL_THRESHOLD = 0.5f
        private const val MIN_BPM_CONFIDENCE = 0.15f
        private const val MIN_KEY_CONFIDENCE = 0.03f
        private const val EDGE_BARS = 8
    }
}

/**
 * Mixtape 的“可混曲库”：已经做过结构分析的歌——资料库在充电 + Wi‑Fi 时后台补算的、历次 Mixtape 分析过的——
 * 每首带实测的速度、调性、前奏/尾奏、鼓点、副歌位置。选歌时连同数据交给 AI，让它从“已知能不能接”的歌里挑，
 * 不再只凭记忆写歌名（2026-10-28 复盘：AI 看不到这些数据，按主题选出的 27 首里只凑得出 6 个惊艳接缝）。
 *
 * 唯一持久 owner：`filesDir/dj/mix_library.json`。只存摘要；结构分析本身仍在 Rust 磁盘缓存里。
 */
class DjMixLibrary(private val dir: File, private val repository: PipoRepository) {
    class CandidateFilter internal constructor(
        private val dismissed: RecommendationFeedbackLog.RejectedContext,
        private val taste: UserTasteSnapshot,
    ) {
        fun isAllowed(track: NativeTrack): Boolean {
            val title = track.title.trim()
            if (title.isBlank() || title.lowercase() in PLACEHOLDER_TITLES) return false
            if (dismissed.contains(track)) return false
            if (taste.explicit.isEmpty()) return true
            val semantic = PipoGraph.trackSemanticStore.get(track.id)
            return taste.explicitScore(track, semantic) >= 0.0
        }

        private companion object {
            val PLACEHOLDER_TITLES = setOf("unknown artist", "unknown title", "未知歌手", "未知曲目")
        }
    }

    private val lock = Any()
    private var loaded = false
    private val entries = LinkedHashMap<String, DjMixEntry>()
    private val file get() = File(dir, "mix_library.json")
    private val dailyRecommendationsMutex = Mutex()
    private var dailyRecommendationsDay = ""
    private val dailyRecommendations = HashMap<Long, List<NativeTrack>>()
    private var batchRecall: Pair<RecallKey, CandidateRecall>? = null

    internal data class RecallAccount(val userId: Long?, val qqId: String?) {
        val libraryKey: String = listOfNotNull(
            userId?.let { "${MusicProviders.NETEASE}:$it" },
            qqId?.let { "${MusicProviders.QQ}:$it" },
        ).joinToString("|")
    }

    private data class RecallKey(val day: String, val batch: Int, val account: RecallAccount)
    private data class CatalogQuery(val provider: MusicProvider, val query: String, val offset: Int = 0, val retry: Boolean = false)
    private data class CatalogResult(val tracks: List<NativeTrack>, val next: CatalogQuery?)

    private fun recallAccount(): RecallAccount = RecallAccount(
        repository.account.value?.userId,
        PipoGraph.music.qqTransport.connection.value.account?.id?.takeIf(String::isNotBlank),
    )

    /** 同一批的电台共享候选顺序，各自决定从哪一页开始筛选。 */
    internal fun candidateRecall(
        day: String,
        batch: Int,
        candidateFilter: CandidateFilter,
        previousBatchKeys: Set<String>,
        chatRequest: DjChatMixRequest? = null,
    ): CandidateRecall = synchronized(lock) {
        val key = RecallKey(day, batch, recallAccount())
        if (chatRequest != null) {
            return@synchronized CandidateRecall(day, batch, key.account, candidateFilter, emptySet(), chatRequest)
        }
        batchRecall?.takeIf { it.first == key }?.second ?: CandidateRecall(day, batch, key.account, candidateFilter, previousBatchKeys)
            .also { batchRecall = key to it }
    }

    inner class CandidateRecall internal constructor(
        private val day: String,
        private val batch: Int,
        private val account: RecallAccount,
        private val candidateFilter: CandidateFilter,
        private val previousBatchKeys: Set<String>,
        private val chatRequest: DjChatMixRequest? = null,
    ) {
        private val mutex = Mutex()
        private val tracks = ArrayList<NativeTrack>()
        private val recent = ArrayList<NativeTrack>()
        private val seen = HashSet<String>()
        private val catalog = ArrayDeque<CatalogQuery>()
        private val catalogRetries = ArrayDeque<CatalogQuery>()
        @Volatile private var replacement: CandidateRecall? = null
        private var score: ((NativeTrack) -> Double)? = null
        private var catalogSeeds = emptyList<String>()
        private var loadedDaily = false
        private var triedDaily = false
        private var startedCatalog = false
        private var searchCount = 0
        private var delivered = 0
        private var deliveredRecent = false
        private val artistKey = chatRequest?.artist?.let { ArtistResolver.identityKey(it) }
        private val scoped = chatRequest != null &&
            (artistKey != null || chatRequest.queries.isNotEmpty() || chatRequest.tracks.isNotEmpty())
        private val requestedIds = chatRequest?.tracks.orEmpty().mapTo(HashSet()) { it.id }

        suspend fun page(offset: Int, limit: Int): List<NativeTrack> {
            replacement?.let { return it.page(offset, limit) }
            val page = pageForAccount(offset, limit)
            if (page.isNotEmpty() || offset != 0) return page
            // Account restoration may replace the initial guest identity. A pool that already emitted tracks cannot switch owners.
            val current = mutex.withLock {
                replacement ?: if (delivered == 0 && !deliveredRecent && !ownsAccount()) {
                    candidateRecall(day, batch, candidateFilter, previousBatchKeys, chatRequest)
                        .takeUnless { it === this }.also { replacement = it }
                } else null
            }
            return current?.pageForAccount(offset, limit) ?: page
        }

        /** Last resort after the caller has tried to form a mix from fresh pages. This only reads recalled metadata. */
        suspend fun recentFallback(limit: Int): List<NativeTrack> {
            replacement?.let { return it.recentFallback(limit) }
            return mutex.withLock {
                if (replacement != null || !ownsAccount()) return@withLock emptyList()
                recent.take(limit.coerceIn(0, RECENT_CANDIDATE_LIMIT)).also { if (it.isNotEmpty()) deliveredRecent = true }
            }
        }

        private suspend fun pageForAccount(offset: Int, limit: Int): List<NativeTrack> = mutex.withLock {
            if (offset !in 0 until RECALL_LIMIT || replacement != null || !ownsAccount()) return@withLock emptyList()
            val end = (offset + limit.coerceIn(1, RECALL_PAGE_SIZE)).coerceAtMost(RECALL_LIMIT)
            if (offset == 0) {
                catalog.addAll(0, catalogRetries)
                catalogRetries.clear()
                triedDaily = false
                if (delivered == 0) loadLocal()
            } else if (score == null) loadLocal()
            if (!scoped && tracks.size < end && !loadedDaily && !triedDaily && account.userId != null && ownsAccount()) {
                triedDaily = true
                val daily = dailyRecommendationsFor(account.userId)
                if (!ownsAccount()) return@withLock emptyList()
                if (daily != null) {
                    append(daily)
                    loadedDaily = true
                }
            }
            if (end > delivered && ownsAccount()) fillFromCatalog(end)
            if (!ownsAccount() || tracks.size <= offset) return@withLock emptyList()
            val to = minOf(end, tracks.size)
            delivered = maxOf(delivered, to)
            tracks.subList(offset, to).toList()
        }

        private fun ownsAccount(): Boolean = recallAccount() == account

        private suspend fun loadLocal() {
            val useLocal = !scoped || artistKey != null
            val local = if (useLocal) currentLibraryTracks(account) else emptyList()
            val home = if (useLocal && PipoGraph.music.accountsReady.value) {
                val owner = HomeRecommendationStore.accountKey(account.userId, account.qqId)
                PipoGraph.homeRecommendationStore.load(owner).tracks.filter { it.canResolveAudio }
            } else emptyList()
            val taste = cachedTaste(account.libraryKey)
            if (!ownsAccount()) return
            val analyzed = synchronized(lock) {
                ensureLoaded()
                entries.values.mapTo(HashSet()) { it.track.sourceKey }
            }
            val favoriteIds = repository.favoriteSongs.value.takeIf { it.userId == account.userId }?.songIds.orEmpty()
            val musicLibrary = PipoGraph.music.library
            val tasteScore = tasteRanker(taste)
            val removals = PipoGraph.recommendationFeedbackLog.removals()
            score = { track ->
                tasteScore(track) + (if (track.id in requestedIds) 1.0 else -removals.penalty(track)) +
                    (if (track.sourceKey in analyzed) 0.10 else 0.0) +
                    (if (track.neteaseId?.let { it in favoriteIds } == true || musicLibrary.isLiked(track) == true) 0.08 else 0.0)
            }
            val initial = chatRequest?.tracks.orEmpty() + local + home
            append(initial)
            catalogSeeds = when {
                chatRequest?.artist != null -> listOf(chatRequest.artist)
                scoped && chatRequest != null -> {
                    val queries = chatRequest.queries
                    val mainQuery = queries.firstOrNull()
                    val preferredQueries = if (mainQuery == null) emptyList() else {
                        taste.preferredArtists(3).map { artist -> "$artist $mainQuery".take(100) }
                    }
                    (queries + preferredQueries).distinct()
                }
                else -> recallQueries(taste, initial)
            }
        }

        private fun append(incoming: List<NativeTrack>, earlyCatalog: Int = 0) {
            val rank = score ?: return
            val ranked = incoming.asSequence()
                .filter { it.musicSource != null && candidateFilter.isAllowed(it) && !DjVersionFilter.isDerivative(it) }
                .filter { track ->
                    artistKey == null || ArtistResolver.identityKey(track.artist) == artistKey ||
                        track.artist.split(CHAT_ARTIST_SEPARATOR).any {
                            ArtistResolver.identityKey(it.trim()) == artistKey
                        }
                }
                .map { track ->
                    val keys = TrackDedupe.compatibleKeys(track)
                    Triple(track, keys, rank(track))
                }
                .filter { (_, keys) -> keys.none { it in seen } }
                .sortedByDescending { it.third }
            var inserted = 0
            for ((track, keys) in ranked) {
                if (keys.any { it in seen }) continue
                val metadata = track.copy(streamUrl = "")
                if (keys.any { it in previousBatchKeys }) {
                    if (recent.size >= RECENT_CANDIDATE_LIMIT || tracks.size + recent.size >= RECALL_LIMIT) continue
                    recent += metadata
                } else {
                    // 本地按口味排在前面，同时每四个位置留一个给曲库新歌。
                    val insertAt = (delivered + inserted * 4 + 3).coerceAtMost(tracks.size)
                        .takeIf { inserted < earlyCatalog && it < RECALL_LIMIT }
                    if (tracks.size + recent.size >= RECALL_LIMIT) {
                        when {
                            recent.isNotEmpty() -> discardTail(recent)
                            insertAt != null && insertAt < tracks.size -> discardTail(tracks)
                            else -> continue
                        }
                    }
                    if (insertAt == null) tracks += metadata else {
                        tracks.add(insertAt, metadata)
                        inserted += 1
                    }
                }
                seen += keys
            }
        }

        private fun discardTail(candidates: ArrayList<NativeTrack>) {
            seen.removeAll(TrackDedupe.compatibleKeys(candidates.removeAt(candidates.lastIndex)))
        }

        private suspend fun fillFromCatalog(end: Int) {
            if (!startedCatalog) {
                val music = PipoGraph.music
                val preferred = music.preferredProviderId()
                if (!ownsAccount()) return
                val providers = music.providers.filter {
                    it.capabilities.search && it.connection.value.configured &&
                        (it.id == preferred || it.connection.value.account != null)
                }.sortedBy { it.id != preferred }
                if (providers.isEmpty()) return
                if (catalogSeeds.isNotEmpty()) {
                    val stride = (RECALL_SEARCH_CONCURRENCY / providers.size).coerceAtLeast(1)
                    val start = Math.floorMod(day.hashCode() + batch * stride, catalogSeeds.size)
                    val rotated = catalogSeeds.drop(start) + catalogSeeds.take(start)
                    rotated.forEach { query -> providers.forEach { provider -> catalog += CatalogQuery(provider, query) } }
                }
                startedCatalog = true
            }
            var earlyCatalog = RECALL_EARLY_CATALOG
            while ((earlyCatalog > 0 || tracks.size < end) && catalog.isNotEmpty() &&
                searchCount < MAX_RECALL_SEARCHES && ownsAccount()
            ) {
                val requests = catalog.take(minOf(RECALL_SEARCH_CONCURRENCY, MAX_RECALL_SEARCHES - searchCount))
                val pages = coroutineScope { requests.map { request -> async { search(request) } }.awaitAll() }
                if (!ownsAccount()) return
                repeat(requests.size) { catalog.removeFirst() }
                searchCount += requests.size
                requests.zip(pages).forEach { (request, page) ->
                    if (page == null && !request.retry) catalogRetries += request.copy(retry = true)
                    page?.next?.let(catalog::addLast)
                }
                append(pages.filterNotNull().flatMap { it.tracks }, earlyCatalog)
                earlyCatalog = 0
            }
        }

        private suspend fun search(request: CatalogQuery): CatalogResult? {
            val page = try {
                // Direct metadata search keeps a catalog miss from refreshing private cloud tracks for artwork.
                withTimeoutOrNull(RECALL_SEARCH_TIMEOUT_MS) {
                    request.provider.search(request.query, RECALL_SEARCH_PAGE_SIZE, request.offset)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            } ?: return null
            // QQ 用 offset / limit 算页码；短页的已返回行数不能当下一页页码。
            val next = page.nextOffset
                ?.takeIf { it > request.offset }
                ?.let { if (request.provider.id == MusicProviders.QQ) request.offset + RECALL_SEARCH_PAGE_SIZE else it }
                ?.takeIf { it < RECALL_SEARCH_PAGE_SIZE * RECALL_SEARCH_PAGES }
                ?.let { request.copy(offset = it, retry = false) }
            val matches = page.items.filter { SearchVersionPolicy.accepts(it, request.query) }.map(PipoGraph.music.library::annotate)
            return CatalogResult(matches, next)
        }
    }

    private suspend fun currentLibraryTracks(account: RecallAccount): List<NativeTrack> {
        val unified = PipoGraph.music.library.state.value.takeIf { it.accountKey == account.libraryKey }
            ?.playlists.orEmpty().flatMap { it.tracks }
        val netease = if (account.userId == null) emptyList() else {
            val playlists = repository.playlists.first()
            (playlists.map { it.id } + CLOUD_DISK_PLAYLIST_ID).distinct().flatMap { repository.cachedTracksFor(it).orEmpty() }
        }
        val confirmed = unified + netease
        // The aggregate and analysis caches don't identify their account. Use them only for sources confirmed above.
        val sourceKeys = confirmed.mapTo(HashSet()) { it.sourceKey }
        val warm = PipoGraph.library.peek().filter { it.sourceKey in sourceKeys && it.alternateSources.all { source -> source.key in sourceKeys } }
        return warm + confirmed
    }

    private fun recallQueries(taste: UserTasteSnapshot, tracks: List<NativeTrack>): List<String> {
        val localArtists = tracks.asSequence().map { it.artist.substringBefore('/').trim() }.filter(String::isNotBlank)
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key }.take(4)
        val genres = taste.explicit.filter { it.liked && it.dimension == "genre" }.map { it.value } +
            taste.profile?.genres.orEmpty().sortedByDescending { it.weight }.map { it.tag }
        val excluded = taste.explicit.filter { !it.liked && it.dimension in setOf("artist", "genre") }
            .mapTo(HashSet()) { it.value.trim().lowercase() }
        return (taste.preferredArtists(6) + genres.take(4) + localArtists + COLD_RECALL_QUERIES)
            .map(String::trim).filter { it.isNotEmpty() && it.lowercase() !in excluded }.distinctBy(String::lowercase)
    }

    fun size(): Int = synchronized(lock) {
        ensureLoaded()
        entries.size
    }

    fun get(trackId: String): DjMixEntry? = synchronized(lock) {
        ensureLoaded()
        entries[trackId]
    }

    fun candidateFilter(): CandidateFilter = CandidateFilter(
        dismissed = PipoGraph.recommendationFeedbackLog.explicitlyDismissed(),
        taste = UserTasteSnapshot(
            profile = null,
            behavior = BehaviorPreferenceSnapshot.Empty,
            explicit = PipoGraph.userTaste.explicit.value.filterNot { it.liked },
            libraryArtists = emptyList(),
            libraryCount = 0,
        ),
    )

    private suspend fun dailyRecommendationsFor(userId: Long): List<NativeTrack>? = dailyRecommendationsMutex.withLock {
        if (repository.account.value?.userId != userId) return@withLock null
        val day = DjStationScheduler.today()
        if (dailyRecommendationsDay != day) {
            dailyRecommendations.clear()
            dailyRecommendationsDay = day
        }
        dailyRecommendations[userId]?.let { return@withLock it }
        val tracks = try {
            withTimeoutOrNull(DAILY_RECOMMENDATIONS_TIMEOUT_MS) { repository.dailyRecommendedTracks() }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        } ?: return@withLock null
        if (repository.account.value?.userId != userId) return@withLock null
        dailyRecommendations[userId] = tracks
        tracks
    }

    /** 构建中刚分析过的歌（结构已在内存里）收进曲库，下次选歌就能直接用。 */
    fun addAnalyzed(tracks: List<NativeTrack>) {
        val now = System.currentTimeMillis()
        val fresh = tracks.mapNotNull { track ->
            PipoGraph.trackStructureStore.structure(track.id)?.takeIf { it.bars.isNotEmpty() }?.let { DjMixEntry.from(track, it, now) }
        }
        if (fresh.isEmpty()) return
        synchronized(lock) {
            ensureLoaded()
            fresh.forEach {
                entries.remove(it.track.id)
                entries[it.track.id] = it
            }
            persist()
        }
    }

    private suspend fun cachedTaste(accountKey: String): UserTasteSnapshot {
        val behavior = runCatching { PipoGraph.behaviorPreference.current() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(BehaviorPreferenceSnapshot.Empty)
        return UserTasteSnapshot(
            profile = PipoGraph.tasteProfileStore.flow.value?.takeIf { it.sourceAccountKey == accountKey },
            behavior = behavior,
            explicit = PipoGraph.userTaste.explicit.value,
            libraryArtists = emptyList(),
            libraryCount = 0,
        )
    }

    internal suspend fun listenerTaste(): UserTasteSnapshot = cachedTaste(recallAccount().libraryKey)

    internal fun tasteRanker(taste: UserTasteSnapshot): (NativeTrack) -> Double = { track ->
        val semantic = PipoGraph.trackSemanticStore.get(track.id)
        val features = PipoGraph.audioFeaturesStore.get(track.id)
        taste.behavior.scoreTrack(track, semantic, features) + 0.6 * taste.artistAffinity(track) +
            0.4 * taste.explicitScore(track, semantic).coerceAtLeast(0.0)
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        runCatching {
            if (!file.exists()) return
            val o = JSONObject(file.readText())
            if (o.optInt("version", 0) != VERSION) return
            val array = o.optJSONArray("entries") ?: return
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let(DjMixEntry::fromJson)?.let { entries[it.track.id] = it }
            }
        }
    }

    private fun persist() {
        while (entries.size > MAX_ENTRIES) entries.keys.firstOrNull()?.let { entries.remove(it) }
        runCatching {
            dir.mkdirs()
            val array = JSONArray().also { arr -> entries.values.forEach { arr.put(it.toJson()) } }
            file.writeText(JSONObject().put("version", VERSION).put("entries", array).toString())
        }
    }

    companion object {
        @Volatile
        private var shared: DjMixLibrary? = null

        /** 进程内唯一一份（构建器每次取都是新实例，曲库不能跟着各存一份）。 */
        fun shared(context: Context, repository: PipoRepository): DjMixLibrary =
            shared ?: synchronized(this) {
                shared ?: DjMixLibrary(File(context.applicationContext.filesDir, "dj"), repository).also { shared = it }
            }

        /** 2：条目加了和弦进行；旧库整体从 Rust 缓存重建（只读缓存，不下载）。 */
        private const val VERSION = 2
        private const val MAX_ENTRIES = 2000
        internal const val RECALL_PAGE_SIZE = 1_000
        internal const val RECALL_LIMIT = 5_000
        private const val RECENT_CANDIDATE_LIMIT = 200
        private const val RECALL_SEARCH_PAGE_SIZE = 50
        private const val RECALL_SEARCH_PAGES = 8
        private const val RECALL_SEARCH_CONCURRENCY = 4
        private const val RECALL_EARLY_CATALOG = 50
        private const val MAX_RECALL_SEARCHES = 120
        private const val RECALL_SEARCH_TIMEOUT_MS = 4_000L
        private val CHAT_ARTIST_SEPARATOR = Regex("\\s+(?:feat\\.?|ft\\.?)\\s+|[/&,，、;；]", RegexOption.IGNORE_CASE)
        private val COLD_RECALL_QUERIES = listOf("华语流行", "粤语金曲", "经典摇滚", "R&B", "Disco", "爵士", "电子舞曲", "民谣")
        private const val DAILY_RECOMMENDATIONS_TIMEOUT_MS = 6_000L
    }
}
