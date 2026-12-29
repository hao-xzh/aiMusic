package app.pipo.nativeapp.data

import android.content.Context
import app.pipo.nativeapp.data.agent.normalize.CommandTextSignals
import app.pipo.nativeapp.data.agent.normalize.MusicSemanticSignals
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.pow

/**
 * 手动删歌在当前账号下跨列表降权，同类 AI 请求短期避开。只有“不感兴趣”全局排除。
 */
class RecommendationFeedbackLog(context: Context, private val accountKey: () -> String) {
    data class RejectedContext(
        val trackIds: Set<Long>,
        val songKeys: Set<String>,
        val trackRefs: Set<String> = emptySet(),
        val sourceKeys: Set<String> = emptySet(),
        val recordingIds: Set<String> = emptySet(),
    ) {
        fun contains(track: NativeTrack): Boolean {
            val id = track.neteaseId
            return (id != null && id in trackIds) ||
                (sourceKeys.isNotEmpty() && (track.sourceKey in sourceKeys || track.alternateSources.any { it.key in sourceKeys })) ||
                track.recordingId?.takeIf { it.isNotBlank() }?.let { it in recordingIds } == true ||
                (trackRefs.isNotEmpty() && (track.id in trackRefs || TrackDedupe.idKey(track)?.let { it in trackRefs } == true)) ||
                (songKeys.isNotEmpty() && TrackDedupe.compatibleKeys(track).any { it in songKeys })
        }
    }

    class RemovalHistory internal constructor(
        private val weights: Map<String, Double>,
        private val metadata: Set<String>,
    ) {
        fun penalty(track: NativeTrack): Double {
            if (weights.isEmpty()) return 0.0
            var strength = 0.0
            for (key in removalKeys(track, metadata)) {
                strength = maxOf(strength, weights[key] ?: 0.0)
            }
            return strength.coerceAtMost(MAX_STRENGTH) * REMOVAL_PENALTY
        }

        /** 不改变同分曲目的相对顺序，候选不足时仍可补位。 */
        fun deprioritize(candidates: List<NativeTrack>): List<NativeTrack> {
            if (weights.isEmpty() || candidates.size < 2) return candidates
            return candidates.map { it to penalty(it) }.sortedBy { it.second }.map { it.first }
        }
    }

    private data class Event(
        val contextKey: String,
        val trackId: Long?,
        val trackRef: String,
        val songKey: String,
        val sourceKey: String?,
        val recordingId: String?,
        val tsMs: Long,
        val sourceText: String,
        val versionKey: String? = null,
        val strength: Double = 1.0,
    ) {
        fun strengthAt(nowMs: Long): Double =
            strength * 0.5.pow((nowMs - tsMs).coerceAtLeast(0L).toDouble() / HALF_LIFE_MS)

        fun identityKeys(): Set<String> = buildSet {
            sourceKey?.let { add("source:$it") }
            recordingId?.let { add("recording:$it") }
            trackId?.let { add("netease:$it") }
            if (sourceKey == null && trackRef.isNotBlank()) add(trackRef)
            versionKey?.let { add(it) }
        }
    }

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private var bufferKey: String? = null
    private var buffer: MutableList<Event>? = null
    private var cachedRemovals: RemovalHistory? = null
    private var snapshotMinute = -1L

    fun currentAccountKey(): String = accountKey()

    fun recordRemoval(track: NativeTrack, contextText: String? = null, expectedAccountKey: String? = null) {
        val context = contextText?.takeIf { it.isNotBlank() }?.let(::contextKeyForUserText)
        record(listOf(track), context.orEmpty().ifBlank { REMOVAL_CONTEXT }, "", expectedAccountKey)
    }

    fun recordRemovals(tracks: List<NativeTrack>, expectedAccountKey: String) {
        record(tracks, REMOVAL_CONTEXT, "", expectedAccountKey)
    }

    /** 只有用户明确表示不感兴趣时，才在当前账号的所有推荐入口排除。 */
    fun reject(track: NativeTrack, sourceText: String) {
        record(listOf(track), GLOBAL_CONTEXT, sourceText)
    }

    @Synchronized
    private fun record(tracks: List<NativeTrack>, contextKey: String, sourceText: String, expectedAccountKey: String? = null) {
        if (tracks.isEmpty()) return
        val owner = accountKey()
        if (expectedAccountKey != null && expectedAccountKey != owner) return
        val now = System.currentTimeMillis()
        val buf = ensureBuffer(owner).toMutableList()
        for (track in tracks) {
            val event = Event(
                contextKey = contextKey,
                trackId = track.neteaseId?.takeIf { it > 0L },
                trackRef = TrackDedupe.idKey(track) ?: track.id,
                songKey = TrackDedupe.songKey(track),
                sourceKey = track.sourceKey.takeIf { it.isNotBlank() },
                recordingId = track.recordingId?.takeIf { it.isNotBlank() },
                tsMs = now,
                sourceText = sourceText,
                versionKey = if (contextKey == GLOBAL_CONTEXT) null else versionKey(track),
            )
            var strength = 1.0
            buf.removeAll { prior ->
                val replace = prior.contextKey == contextKey && sameTrack(prior, event)
                if (replace && contextKey != GLOBAL_CONTEXT) strength += prior.strengthAt(now)
                replace
            }
            buf.add(event.copy(strength = strength.coerceAtMost(MAX_STRENGTH)))
        }
        buffer = trim(buf)
        flush()
    }

    fun restoreAfterFavorite(track: NativeTrack, expectedAccountKey: String, requestedAtMs: Long) {
        reduceRemoval(track, expectedAccountKey, requestedAtMs, 0.0)
    }

    fun onSearchPlayback(track: NativeTrack, expectedAccountKey: String, selectedAtMs: Long) {
        reduceRemoval(track, expectedAccountKey, selectedAtMs, 0.5)
    }

    fun onFullListen(track: NativeTrack, expectedAccountKey: String, startedAtMs: Long) {
        reduceRemoval(track, expectedAccountKey, startedAtMs, 0.75)
    }

    /** 只撤销本次操作之前的软反馈，延迟回执不能清除更新的删除或“不感兴趣”。 */
    @Synchronized
    private fun reduceRemoval(track: NativeTrack, owner: String, actionMs: Long, factor: Double) {
        if (owner != accountKey()) return
        val events = ensureBuffer(owner)
        if (events.isEmpty()) return
        if (removalsFor(events).penalty(track) <= 0.0) return
        val keys = removalKeys(track)
        val matches = events.filter { event ->
            event.contextKey != GLOBAL_CONTEXT && event.tsMs < actionMs &&
                event.identityKeys().any { it in keys }
        }
        if (matches.isEmpty()) return
        // 保留最后一次删除时刻。先听完再收到收藏回执时，不能把听完误认为一次新删除。
        val latest = matches.maxBy { it.tsMs }
        val remaining = matches.sumOf { it.strengthAt(latest.tsMs) }.coerceAtMost(MAX_STRENGTH) * factor
        events.removeAll(matches.toSet())
        if (remaining >= MIN_STRENGTH) {
            // 正向反馈解除同场景短期排除，保留衰减后的跨场景降权。
            events.add(latest.copy(contextKey = REMOVAL_CONTEXT, strength = remaining))
        }
        flush()
    }

    @Synchronized
    fun restoreHomeDismissal(track: NativeTrack) {
        val sourceKey = track.sourceKey
        val recordingId = track.recordingId?.takeIf { it.isNotBlank() }
        val songKey = TrackDedupe.songKey(track)
        buffer = ensureBuffer().filterNot { it.contextKey == GLOBAL_CONTEXT &&
            it.sourceText == HOME_NOT_INTERESTED &&
            ((it.sourceKey != null && it.sourceKey == sourceKey) ||
                (it.recordingId != null && it.recordingId == recordingId) ||
                (it.sourceKey == null && it.recordingId == null && it.songKey == songKey)) }.toMutableList()
        flush()
    }

    /** Global hard negatives, used by every recommendation entry point. */
    @Synchronized
    fun globallyRejected(): RejectedContext {
        val matched = ensureBuffer().filter { it.contextKey == GLOBAL_CONTEXT }
        return rejectedContext(matched)
    }

    @Synchronized
    fun explicitlyDismissed(): RejectedContext {
        val matched = ensureBuffer().filter {
            it.contextKey == GLOBAL_CONTEXT && it.sourceText == HOME_NOT_INTERESTED
        }
        return rejectedContext(matched)
    }

    @Synchronized
    fun rejectedForIntent(intent: PetIntent): RejectedContext {
        val contextKey = contextKeyForIntent(intent)
        if (contextKey.isBlank()) return RejectedContext(emptySet(), emptySet())
        val now = System.currentTimeMillis()
        val matched = ensureBuffer().filter { event ->
            event.contextKey != GLOBAL_CONTEXT && event.contextKey != REMOVAL_CONTEXT &&
                now - event.tsMs <= CONTEXT_TTL_MS && contextMatches(event.contextKey, contextKey)
        }
        return rejectedContext(matched)
    }

    /** 旧版有上下文的删歌记录也参与降权。快照按批次读取，避免对每首候选读存储。 */
    @Synchronized
    fun removals(): RemovalHistory {
        return removalsFor(ensureBuffer())
    }

    private fun removalsFor(events: List<Event>): RemovalHistory {
        val now = System.currentTimeMillis()
        val minute = now / 60_000L
        cachedRemovals?.takeIf { snapshotMinute == minute }?.let { return it }
        val weights = HashMap<String, Double>()
        val metadata = HashSet<String>()
        for (event in events) {
            if (event.contextKey == GLOBAL_CONTEXT) continue
            val strength = event.strengthAt(now)
            if (strength < MIN_STRENGTH) continue
            event.versionKey?.let { metadata.add(it.substringBeforeLast('|')) }
            for (key in event.identityKeys()) weights[key] = (weights[key] ?: 0.0) + strength
        }
        snapshotMinute = minute
        return RemovalHistory(weights, metadata).also { cachedRemovals = it }
    }

    @Synchronized
    private fun ensureBuffer(owner: String = accountKey()): MutableList<Event> {
        // 旧版全局记录没有账号归属，保留原数据，不把它套到任意一个新登录的账号上。
        val key = "context_rejections_v2:" + owner
        if (bufferKey == key) buffer?.let { return it }
        val raw = prefs.getString(key, null)
        val out = mutableListOf<Event>()
        if (raw != null) {
            runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val key = o.optString("contextKey")
                    val songKey = o.optString("songKey")
                    if (key.isBlank() || songKey.isBlank()) continue
                    out.add(
                        Event(
                            contextKey = key,
                            trackId = o.optLong("trackId")
                                .takeIf { o.has("trackId") && !o.isNull("trackId") && it > 0L },
                            trackRef = o.optString("trackRef", ""),
                            songKey = songKey,
                            sourceKey = o.optString("sourceKey", "").takeIf { it.isNotBlank() },
                            recordingId = o.optString("recordingId", "").takeIf { it.isNotBlank() },
                            tsMs = o.optLong("tsMs", o.optLong("ts") * 1000L),
                            sourceText = o.optString("sourceText"),
                            versionKey = o.optString("versionKey").takeIf { it.isNotBlank() },
                            strength = o.optDouble("strength", 1.0).coerceIn(0.0, MAX_STRENGTH),
                        ),
                    )
                }
            }
        }
        bufferKey = key
        cachedRemovals = null
        buffer = trim(out)
        return buffer!!
    }

    @Synchronized
    private fun flush() {
        cachedRemovals = null
        val arr = JSONArray()
        // 读写期间若发生切号，仍只写回本次操作加载的分区。
        val key = bufferKey ?: return
        val events = buffer ?: return
        events.forEach { event ->
            arr.put(JSONObject().apply {
                put("contextKey", event.contextKey)
                event.trackId?.let { put("trackId", it) }
                if (event.trackRef.isNotBlank()) put("trackRef", event.trackRef)
                put("songKey", event.songKey)
                event.sourceKey?.let { sourceKey -> put("sourceKey", sourceKey) }
                event.recordingId?.let { recordingId -> put("recordingId", recordingId) }
                put("ts", event.tsMs / 1000L)
                put("tsMs", event.tsMs)
                event.versionKey?.let { put("versionKey", it) }
                if (event.strength != 1.0) put("strength", event.strength)
                put("sourceText", event.sourceText)
            })
        }
        prefs.edit().putString(key, arr.toString()).apply()
    }

    private fun trim(events: List<Event>): MutableList<Event> {
        val now = System.currentTimeMillis()
        // 两类反馈不再争用 500 个名额。软反馈按衰减后的有效强度淘汰。
        val (hard, soft) = events.partition { it.contextKey == GLOBAL_CONTEXT }
        return hard.takeLast(MAX_HARD_EVENTS).toMutableList().apply {
            soft.filterTo(this) { it.strengthAt(now) >= MIN_STRENGTH }
        }
    }

    private fun rejectedContext(events: List<Event>): RejectedContext {
        val legacy = events.filter { it.sourceKey.isNullOrBlank() && it.recordingId.isNullOrBlank() }
        return RejectedContext(
            trackIds = events.mapNotNullTo(HashSet()) { it.trackId },
            songKeys = legacy.mapTo(HashSet()) { it.songKey },
            trackRefs = legacy.mapTo(HashSet()) { it.trackRef },
            sourceKeys = events.mapNotNullTo(HashSet()) { it.sourceKey },
            recordingIds = events.mapNotNullTo(HashSet()) { it.recordingId },
        )
    }

    private fun sameTrack(first: Event, second: Event): Boolean {
        if (!first.sourceKey.isNullOrBlank() && first.sourceKey == second.sourceKey) return true
        if (!first.recordingId.isNullOrBlank() && first.recordingId == second.recordingId) return true
        return first.sourceKey.isNullOrBlank() && first.recordingId.isNullOrBlank() &&
            second.sourceKey.isNullOrBlank() && second.recordingId.isNullOrBlank() &&
            (first.trackRef == second.trackRef || first.songKey == second.songKey ||
                (first.trackId != null && first.trackId == second.trackId))
    }

    companion object {
        private const val PREFS_NAME = "claudio_recommendation_feedback"
        private const val MAX_HARD_EVENTS = 300
        private const val CONTEXT_TTL_MS = 30L * 86_400_000
        private const val HALF_LIFE_MS = 60L * 86_400_000
        private const val REMOVAL_PENALTY = 0.22
        private const val MAX_STRENGTH = 4.0
        private const val MIN_STRENGTH = 0.05
        private const val REMOVAL_CONTEXT = "__manual_removal__"
        private const val GLOBAL_CONTEXT = "__global_manual_rejection__"
        private const val HOME_NOT_INTERESTED = "home_not_interested"

        // TrackDedupe.songKey 会去掉 Live、Remix 等版本标识，不能作为软反馈的跨平台依据。
        private fun versionKey(track: NativeTrack, metadata: Set<String>? = null): String? {
            if (track.title.isBlank() || track.artist.isBlank()) return null
            val identity = RecordingMatcher.candidateKey(track)
            if (metadata != null && identity !in metadata) return null
            return identity + "|" + SearchVersionPolicy.versionTags(track).sorted().joinToString(",")
        }

        private fun removalKeys(track: NativeTrack, metadata: Set<String>? = null): Set<String> = buildSet {
            TrackDedupe.sourceKeys(track).forEach { add("source:$it") }
            track.recordingId?.takeIf { it.isNotBlank() }?.let { add("recording:$it") }
            track.neteaseId?.let { add("netease:$it") }
            add(track.id)
            TrackDedupe.idKey(track)?.let(::add)
            versionKey(track, metadata)?.let(::add)
        }

        fun contextKeyForIntent(intent: PetIntent): String {
            val tokens = buildList {
                addAll(intent.hardLanguages.map { "lang:${normalize(it)}" })
                addAll(intent.hardGenres.map { "genre:${normalize(it)}" })
                addAll(intent.softMoods.map { "mood:${normalize(it)}" })
                addAll(intent.softScenes.map { "scene:${normalize(it)}" })
                addAll(intent.refStyles.map { "style:${normalize(it)}" })
                addAll(intent.aiMainStyles.map { "style:${normalize(it)}" })
                addAll(intent.hardArtists.map { "artist:${normalize(it)}" })
                addAll(intent.textArtists.map { "artist:${normalize(it)}" })
            }.filter { !it.endsWith(":") }
            return tokens.distinct().sorted().joinToString("|").ifBlank {
                normalize(intent.queryText).take(80)
            }
        }

        fun contextKeyForUserText(text: String): String {
            val semantics = MusicSemanticSignals.extract(text)
            val tokens = buildList {
                addAll((CommandTextSignals.languageIncludes(text) + semantics.languages).map { "lang:${normalize(it)}" })
                addAll(semantics.genres.map { "genre:${normalize(it)}" })
                addAll(semantics.moods.map { "mood:${normalize(it)}" })
                addAll(semantics.scenes.map { "scene:${normalize(it)}" })
                addAll(semantics.aiMainStyles.map { "style:${normalize(it)}" })
                addAll(CommandTextSignals.primaryArtistHints(text).map { "artist:${normalize(it)}" })
            }.filter { !it.endsWith(":") }
            return tokens.distinct().sorted().joinToString("|").ifBlank {
                normalize(text).take(80)
            }
        }

        private fun contextMatches(eventKey: String, currentKey: String): Boolean {
            if (eventKey == currentKey) return true
            val eventTokens = eventKey.split('|').filter { it.isNotBlank() }.toSet()
            val currentTokens = currentKey.split('|').filter { it.isNotBlank() }.toSet()
            if (eventTokens.isEmpty() || currentTokens.isEmpty()) return false
            return eventTokens.all { it in currentTokens }
        }

        private fun normalize(value: String): String =
            value.lowercase()
                .replace(Regex("[\\s'\"`·・\\-－—_,，。.、!?！？]+"), "")
    }
}
