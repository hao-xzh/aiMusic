package app.pipo.nativeapp.data.dj.station

import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.NativeTrackJson
import app.pipo.nativeapp.data.dj.DjMode
import app.pipo.nativeapp.playback.PlaybackCacheKeys
import app.pipo.nativeapp.playback.transition.StemRef
import app.pipo.nativeapp.playback.transition.TransitionPlanner
import org.json.JSONArray
import org.json.JSONObject

/** 标识已解析的完整音频版本，供分轨、校验和播放复用。 */
internal fun NativeTrack.mixtapeAudioKey(): String? {
    val source = musicSource ?: return null
    val prefix = "${source.key}:"
    return PlaybackCacheKeys.forTrack(this)?.takeIf { it.startsWith(prefix) && it.length > prefix.length && !it.endsWith(":trial") }
}

/**
 * DJ 电台（“串烧”）：由 DJ agent 每天自动构建的一整串歌，每个接缝都带冻结好的接法，
 * 播放时像一整首歌。模型只放控制与播放所需的事实；分析结果、歌词等仍在各自的缓存里。
 */
enum class DjStationStatus { Planned, Building, Verified, Named, Ready, Failed }

/** 接缝干跑自检（Rust `audio_render_splice` dry_run）的结果。 */
data class DjBoundaryCheck(
    val beatPhaseResidualMs: Double?,
    val beatPhaseConfidence: Double,
    val windowGainDb: Double,
    val limiterReductionDb: Double,
    val passed: Boolean,
    val reason: String?,
    val audibleOverlapMs: Double? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("beatPhaseResidualMs", beatPhaseResidualMs ?: JSONObject.NULL)
        .put("beatPhaseConfidence", beatPhaseConfidence)
        .put("windowGainDb", windowGainDb)
        .put("limiterReductionDb", limiterReductionDb)
        .put("passed", passed)
        .put("reason", reason ?: JSONObject.NULL)
        .put("audibleOverlapMs", audibleOverlapMs ?: JSONObject.NULL)

    companion object {
        fun fromJson(o: JSONObject?): DjBoundaryCheck? {
            o ?: return null
            return DjBoundaryCheck(
                beatPhaseResidualMs = if (o.isNull("beatPhaseResidualMs")) null else o.optDouble("beatPhaseResidualMs"),
                beatPhaseConfidence = o.optDouble("beatPhaseConfidence", 0.0),
                windowGainDb = o.optDouble("windowGainDb", 0.0),
                limiterReductionDb = o.optDouble("limiterReductionDb", 0.0),
                passed = o.optBoolean("passed", true),
                reason = o.optString("reason").takeIf { it.isNotBlank() && it != "null" },
                audibleOverlapMs = if (o.isNull("audibleOverlapMs")) null else o.optDouble("audibleOverlapMs").takeIf { it.isFinite() },
            )
        }
    }
}

/**
 * 一个接缝的冻结计划（时间都是源音频坐标毫秒）。播放时 SmartAutoMixer 对这对歌直接采用它，
 * 不再重新搜索出入点和风格；结构不匹配时才回到实时规划。
 */
data class DjBoundaryPlan(
    val fromTrackId: String,
    val toTrackId: String,
    val styleId: String,
    /** TransitionPlanner.Mode 的名字（Render / PhraseRealtime / BlendRealtime）。 */
    val mode: String,
    val outgoingStartMs: Long,
    val outgoingEndMs: Long,
    val incomingStartMs: Long,
    val durationMs: Long,
    val bars: Int,
    val tempoRatio: Double?,
    val handoffT: Float,
    val pitchSemitones: Int,
    val recoveryMs: Long,
    val eventAnchorT: Float?,
    val score: Double,
    val reasons: List<String>,
    val check: DjBoundaryCheck?,
    /** 构建时分离好的伴奏轨（上一首 / 下一首），播放渲染时替代原声；null = 没做分离。 */
    val outgoingStem: StemRef? = null,
    val incomingStem: StemRef? = null,
    /** 规划时按“会分离伴奏”放宽了句边约束：两侧伴奏都要在，不在就不能按这个计划播。 */
    val needsStems: Boolean = false,
    /** 历史接缝评审给这对歌的惊艳度 1–5；null = 没评审过。播出后的去留对着它看就是评审的准确率。 */
    val wow: Int? = null,
    val reviewReason: String? = null,
    val sourceTakeId: String? = null,
    val generatedBridgeNoteCount: Int? = null,
    val generatedBridgeDurationMs: Long? = null,
) {
    val pairKey: String get() = "$fromTrackId->$toTrackId"

    internal val hasValidWindow: Boolean
        get() = durationMs > 0 && incomingStartMs in 0..(Long.MAX_VALUE - durationMs) &&
            outgoingStartMs >= 0 && outgoingEndMs > outgoingStartMs

    internal val hasVerifiedRender: Boolean
        get() = check?.passed == true && TransitionPlanner.isMixtapeStyle(styleId) &&
            mode == TransitionPlanner.Mode.Render.name && tempoRatio == null && pitchSemitones == 0 && recoveryMs == 0L &&
            needsStems && outgoingStem?.let { it.next != null && it.exists() } == true && incomingStem?.exists() == true

    fun toJson(): JSONObject = JSONObject()
        .put("fromTrackId", fromTrackId)
        .put("toTrackId", toTrackId)
        .put("styleId", styleId)
        .put("mode", mode)
        .put("outgoingStartMs", outgoingStartMs)
        .put("outgoingEndMs", outgoingEndMs)
        .put("incomingStartMs", incomingStartMs)
        .put("durationMs", durationMs)
        .put("bars", bars)
        .put("tempoRatio", tempoRatio ?: JSONObject.NULL)
        .put("handoffT", handoffT.toDouble())
        .put("pitchSemitones", pitchSemitones)
        .put("recoveryMs", recoveryMs)
        .put("eventAnchorT", eventAnchorT?.toDouble() ?: JSONObject.NULL)
        .put("score", score)
        .put("reasons", JSONArray(reasons))
        .put("check", check?.toJson() ?: JSONObject.NULL)
        .put("outgoingStem", outgoingStem?.toJson() ?: JSONObject.NULL)
        .put("incomingStem", incomingStem?.toJson() ?: JSONObject.NULL)
        .put("needsStems", needsStems)
        .put("wow", wow ?: JSONObject.NULL)
        .put("reviewReason", reviewReason ?: JSONObject.NULL)
        .put("sourceTakeId", sourceTakeId)
        .put("generatedBridgeNoteCount", generatedBridgeNoteCount)
        .put("generatedBridgeDurationMs", generatedBridgeDurationMs)

    companion object {
        fun fromJson(o: JSONObject): DjBoundaryPlan? = runCatching {
            val reasons = o.optJSONArray("reasons") ?: JSONArray()
            DjBoundaryPlan(
                fromTrackId = o.getString("fromTrackId"),
                toTrackId = o.getString("toTrackId"),
                styleId = o.getString("styleId"),
                mode = o.optString("mode", "Render"),
                outgoingStartMs = o.getLong("outgoingStartMs"),
                outgoingEndMs = o.getLong("outgoingEndMs"),
                incomingStartMs = o.getLong("incomingStartMs"),
                durationMs = o.getLong("durationMs"),
                bars = o.optInt("bars", 8),
                tempoRatio = if (o.isNull("tempoRatio")) null else o.optDouble("tempoRatio"),
                handoffT = o.optDouble("handoffT", 0.85).toFloat(),
                pitchSemitones = o.optInt("pitchSemitones", 0),
                recoveryMs = o.optLong("recoveryMs", 0L),
                eventAnchorT = if (o.isNull("eventAnchorT")) null else o.optDouble("eventAnchorT").toFloat(),
                score = o.optDouble("score", 0.0),
                reasons = (0 until reasons.length()).map { reasons.optString(it) }.filter { it.isNotBlank() },
                check = DjBoundaryCheck.fromJson(o.optJSONObject("check")),
                outgoingStem = StemRef.fromJson(o.optJSONObject("outgoingStem")),
                incomingStem = StemRef.fromJson(o.optJSONObject("incomingStem")),
                needsStems = o.optBoolean("needsStems", false),
                wow = if (o.isNull("wow")) null else o.optInt("wow").takeIf { it in 1..5 },
                reviewReason = o.optString("reviewReason").takeIf { it.isNotBlank() && it != "null" },
                sourceTakeId = o.optString("sourceTakeId").takeUnless { o.isNull("sourceTakeId") || it.isBlank() },
                generatedBridgeNoteCount = o.optInt("generatedBridgeNoteCount", -1).takeIf { it >= 0 },
                generatedBridgeDurationMs = o.optLong("generatedBridgeDurationMs", -1L).takeIf { it >= 0L },
            )
        }.getOrNull()
    }
}

data class DjStation(
    val id: String,
    /** 场景种子（classic_chinese / pop / grammy / rnb / taste / ai_1…），同一天同场景只建一个。 */
    val sceneKey: String,
    /** AI 起的名字与一句话说明。 */
    val name: String,
    val tagline: String,
    val params: DjMode.Params,
    val tracks: List<NativeTrack>,
    val boundaries: List<DjBoundaryPlan>,
    val status: DjStationStatus,
    /** 0..1 的构建进度；Ready = 1。 */
    val progress: Float,
    /** 当前阶段的短文案（“正在找歌”“分析 12/30”“校验接缝 3/15”…）。 */
    val stage: String,
    val createdAtMs: Long,
    val builtAtMs: Long?,
    val error: String?,
    /** 构建日期 yyyy-MM-dd：每天首启按它判断要不要重建。 */
    val day: String,
    /** 冻结接缝计划时的规划器版本（[DjStationBuilder.PLAN_VERSION]）；引擎升级后旧版本的电台只重排接缝、不重选歌。 */
    val planVersion: Int = 0,
    /** 当天第几批（“换一批”+1）。 */
    val batch: Int = 0,
    /** 历史自动生成记录缺失的阶段；继续用于判断旧成品是否完整，不再触发自动补齐。 */
    val degraded: Set<String> = emptySet(),
    /** 历史自动生成记录的补齐次数，保留存储兼容。 */
    val repairAttempts: Int = 0,
    /** 历史自动生成记录的 AI 延后次数，保留存储兼容。 */
    val aiDeferrals: Int = 0,
    val chatRequest: DjChatMixRequest? = null,
    val chatMixNotes: List<String> = emptyList(),
    val chatWorkbench: Boolean = false,
) {
    val totalDurationMs: Long get() = tracks.sumOf { it.durationMs.coerceAtLeast(0L) }


    internal val isChatMix: Boolean get() = DjSceneSeed(sceneKey).isChatMix

    val hasVerifiedMix: Boolean
        get() = status == DjStationStatus.Ready && hasVerifiedPlan

    /** 已发布的对话曲序可自然衔接。个别分轨失效时只影响对应接缝。 */
    val hasPlayableMix: Boolean
        get() = if (isChatMix && chatWorkbench) status == DjStationStatus.Ready && hasPlayableWorkbenchQueue else hasVerifiedMix

    private val hasPlayableWorkbenchQueue: Boolean
        get() = planVersion == DjStationBuilder.PLAN_VERSION && tracks.isNotEmpty() &&
            tracks.all { it.id.isNotBlank() && it.musicSource != null } && tracks.distinctBy { it.id }.size == tracks.size

    internal val hasPlayablePlan: Boolean
        get() = if (isChatMix && chatWorkbench) hasPlayableWorkbenchQueue && hasPlayableBoundaries() else hasVerifiedPlan

    private fun hasPlayableBoundaries(): Boolean {
        val positions = tracks.withIndex().associate { (index, track) -> track.id to index }
        var previousIndex = -2
        var previousIncomingEnd = 0L
        for (seam in boundaries) {
            val index = positions[seam.fromTrackId] ?: return false
            val incoming = tracks.getOrNull(index + 1) ?: return false
            if (index <= previousIndex || incoming.id != seam.toTrackId ||
                tracks[index].mixtapeAudioKey() == null || incoming.mixtapeAudioKey() == null ||
                !seam.hasValidWindow || !seam.hasVerifiedRender ||
                (index == previousIndex + 1 && previousIncomingEnd >= seam.outgoingStartMs)
            ) return false
            previousIndex = index
            previousIncomingEnd = seam.incomingStartMs + seam.durationMs
        }
        return true
    }

    val hasVerifiedPlan: Boolean
        get() = planVersion == DjStationBuilder.PLAN_VERSION &&
            tracks.size >= DjStationBuilder.MIN_TRACKS && boundaries.size == tracks.size - 1 &&
            tracks.all { it.mixtapeAudioKey() != null } &&
            boundaries.indices.all { index ->
                val seam = boundaries[index]
                seam.fromTrackId == tracks[index].id && seam.toTrackId == tracks[index + 1].id && seam.hasVerifiedRender
            }

    fun verifiedAudioTrack(trackId: String): NativeTrack? {
        if (status != DjStationStatus.Ready || planVersion != DjStationBuilder.PLAN_VERSION) return null
        if (chatWorkbench && boundaries.none {
                (it.fromTrackId == trackId || it.toTrackId == trackId) && it.hasVerifiedRender
            }
        ) return null
        return tracks.firstOrNull { it.id == trackId && it.mixtapeAudioKey() != null }
    }

    fun boundary(pairKey: String): DjBoundaryPlan? = boundaries.firstOrNull { it.pairKey == pairKey }?.takeIf {
        !chatWorkbench || (it.hasValidWindow && it.hasVerifiedRender)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("sceneKey", sceneKey)
        .put("name", name)
        .put("tagline", tagline)
        .put("params", params.toJson())
        .put("tracks", JSONArray().also { array ->
            tracks.forEach { track ->
                array.put(NativeTrackJson.encode(track).put("streamCacheKey", track.mixtapeAudioKey()))
            }
        })
        .put("boundaries", JSONArray().also { array -> boundaries.forEach { array.put(it.toJson()) } })
        .put("status", status.name)
        .put("progress", progress.toDouble())
        .put("stage", stage)
        .put("createdAtMs", createdAtMs)
        .put("builtAtMs", builtAtMs ?: JSONObject.NULL)
        .put("error", error ?: JSONObject.NULL)
        .put("day", day)
        .put("planVersion", planVersion)
        .put("batch", batch)
        .put("degraded", JSONArray(degraded.toList()))
        .put("repairAttempts", repairAttempts)
        .put("aiDeferrals", aiDeferrals)
        .put("chatRequest", chatRequest?.toJson())
        .put("chatWorkbench", chatWorkbench)
        .put("chatMixNotes", chatMixNotes.takeIf { it.isNotEmpty() }?.let { JSONArray(it) })

    companion object {
        fun fromJson(o: JSONObject): DjStation? = runCatching {
            val tracks = o.optJSONArray("tracks") ?: JSONArray()
            val boundaries = o.optJSONArray("boundaries") ?: JSONArray()
            DjStation(
                id = o.getString("id"),
                sceneKey = o.optString("sceneKey", "ai"),
                name = o.optString("name"),
                tagline = o.optString("tagline"),
                params = DjMode.Params.fromJson(o.optJSONObject("params")),
                tracks = (0 until tracks.length()).mapNotNull { index ->
                    val track = tracks.optJSONObject(index) ?: return@mapNotNull null
                    NativeTrackJson.decode(track)?.copy(
                        streamCacheKey = if (track.isNull("streamCacheKey")) null else track.optString("streamCacheKey"),
                    )
                },
                boundaries = (0 until boundaries.length()).mapNotNull { boundaries.optJSONObject(it)?.let(DjBoundaryPlan::fromJson) },
                status = DjStationStatus.entries.firstOrNull { it.name == o.optString("status") } ?: DjStationStatus.Failed,
                progress = o.optDouble("progress", 0.0).toFloat(),
                stage = o.optString("stage"),
                createdAtMs = o.optLong("createdAtMs", 0L),
                builtAtMs = if (o.isNull("builtAtMs")) null else o.optLong("builtAtMs"),
                error = o.optString("error").takeIf { it.isNotBlank() && it != "null" },
                day = o.optString("day"),
                planVersion = o.optInt("planVersion", 0),
                batch = o.optInt("batch", 0),
                degraded = (o.optJSONArray("degraded") ?: JSONArray()).let { arr -> (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }.toSet() },
                repairAttempts = o.optInt("repairAttempts", 0),
                aiDeferrals = o.optInt("aiDeferrals", 0),
                chatRequest = o.optJSONObject("chatRequest")?.let(DjChatMixRequest::fromJson),
                chatWorkbench = o.optBoolean("chatWorkbench", false),
                chatMixNotes = o.optJSONArray("chatMixNotes")?.let { notes ->
                    (0 until minOf(notes.length(), 6)).mapNotNull { notes.optString(it).takeIf(String::isNotBlank)?.take(350) }
                }.orEmpty(),
            )
        }.getOrNull()
    }
}
