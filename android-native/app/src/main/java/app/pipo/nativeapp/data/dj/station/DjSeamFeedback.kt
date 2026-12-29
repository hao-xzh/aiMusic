package app.pipo.nativeapp.data.dj.station

import app.pipo.nativeapp.DiagnosticsLogStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Mixtape 接缝级听众反馈：一个冻结接缝播出之后，用户很快切走（skipped）还是听下去了（kept）。
 * 之前只有实时混音器的风格偏置（[app.pipo.nativeapp.playback.transition.StyleFeedbackStore]），电台里什么都不记，
 * “用户会不会喜欢”没有任何数据能学。这里按歌对、手法落盘，排歌时给相邻加/扣分，选歌和评审的提示词里当口味证据。
 */
data class DjSeamOutcome(
    val stationId: String,
    val pairKey: String,
    val fromTitle: String,
    val toTitle: String,
    val styleId: String,
    /** 手法标签（[DjSeamMoves]）。 */
    val move: String,
    /** kept / skipped。 */
    val outcome: String,
    val listenedMs: Long,
    val atMs: Long,
    /** 这个接缝冻结时评审给的惊艳度；对着 outcome 看就是评审的准确率。 */
    val wow: Int? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("stationId", stationId)
        .put("pairKey", pairKey)
        .put("fromTitle", fromTitle)
        .put("toTitle", toTitle)
        .put("styleId", styleId)
        .put("move", move)
        .put("outcome", outcome)
        .put("listenedMs", listenedMs)
        .put("atMs", atMs)
        .put("wow", wow ?: JSONObject.NULL)

    companion object {
        const val KEPT = "kept"
        const val SKIPPED = "skipped"

        fun fromJson(o: JSONObject): DjSeamOutcome? = runCatching {
            DjSeamOutcome(
                stationId = o.optString("stationId"),
                pairKey = o.getString("pairKey"),
                fromTitle = o.optString("fromTitle"),
                toTitle = o.optString("toTitle"),
                styleId = o.optString("styleId"),
                move = o.optString("move"),
                outcome = o.getString("outcome"),
                listenedMs = o.optLong("listenedMs", 0L),
                atMs = o.optLong("atMs", 0L),
                wow = if (o.isNull("wow")) null else o.optInt("wow").takeIf { it in 1..5 },
            )
        }.getOrNull()
    }
}

/** 唯一持久 owner：`filesDir/dj/seam_feedback.json`，只留最近 [MAX_ENTRIES] 条。 */
class DjSeamFeedbackStore(private val dir: File) {
    private val lock = Any()
    private var loaded = false
    private val outcomes = ArrayList<DjSeamOutcome>()
    private val file get() = File(dir, "seam_feedback.json")

    fun record(outcome: DjSeamOutcome) {
        synchronized(lock) {
            ensureLoaded()
            outcomes += outcome
            while (outcomes.size > MAX_ENTRIES) outcomes.removeAt(0)
            persist()
        }
        DiagnosticsLogStore.record(
            area = "dj",
            event = "dj_seam_outcome",
            fields = mapOf(
                "station" to outcome.stationId,
                "pairKey" to outcome.pairKey,
                "style" to outcome.styleId,
                "move" to outcome.move,
                "outcome" to outcome.outcome,
                "listenedMs" to outcome.listenedMs,
                "wow" to outcome.wow,
                "titles" to "${outcome.fromTitle} → ${outcome.toTitle}",
            ),
        )
    }

    /** 这对歌的口碑 −1..0.5：跳过过就明显负，听完过略正；没记录 0。 */
    fun pairBias(pairKey: String): Double = synchronized(lock) {
        ensureLoaded()
        val kept = outcomes.count { it.pairKey == pairKey && it.outcome == DjSeamOutcome.KEPT }
        val skipped = outcomes.count { it.pairKey == pairKey && it.outcome == DjSeamOutcome.SKIPPED }
        if (kept + skipped == 0) return 0.0
        ((kept - 2.0 * skipped) / (kept + skipped + 1)).coerceIn(-1.0, 0.5)
    }

    /** 每种手法的口碑 −0.5..0.3（有界，不会把一种手法永久封死）。 */
    fun moveBias(): Map<String, Double> = synchronized(lock) {
        ensureLoaded()
        outcomes.groupBy { it.move }.mapValues { (_, list) ->
            val kept = list.count { it.outcome == DjSeamOutcome.KEPT }
            val skipped = list.count { it.outcome == DjSeamOutcome.SKIPPED }
            ((kept - 2.0 * skipped) / (kept + skipped + 2)).coerceIn(-0.5, 0.3)
        }
    }

    /** 给提示词的口味证据：最近 [limit] 条，跳过的优先（它们信息量大）。 */
    fun promptLines(limit: Int = 10): List<String> = synchronized(lock) {
        ensureLoaded()
        val recent = outcomes.filter { it.atMs >= System.currentTimeMillis() - PROMPT_WINDOW_MS }
        val skipped = recent.filter { it.outcome == DjSeamOutcome.SKIPPED }.takeLast(limit)
        val kept = recent.filter { it.outcome == DjSeamOutcome.KEPT }.takeLast((limit - skipped.size).coerceAtLeast(0))
        (skipped + kept).sortedByDescending { it.atMs }.map {
            val verb = if (it.outcome == DjSeamOutcome.SKIPPED) "很快跳过了" else "听完了"
            "$verb《${it.fromTitle}》→《${it.toTitle}》（${it.move}）"
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        runCatching {
            if (!file.exists()) return
            val o = JSONObject(file.readText())
            if (o.optInt("version", 0) != VERSION) return
            val array = o.optJSONArray("outcomes") ?: return
            for (i in 0 until array.length()) array.optJSONObject(i)?.let(DjSeamOutcome::fromJson)?.let { outcomes += it }
        }
    }

    private fun persist() {
        runCatching {
            dir.mkdirs()
            val array = JSONArray().also { arr -> outcomes.forEach { arr.put(it.toJson()) } }
            file.writeText(JSONObject().put("version", VERSION).put("outcomes", array).toString())
        }
    }

    private companion object {
        const val VERSION = 1
        const val MAX_ENTRIES = 400
        const val PROMPT_WINDOW_MS = 30L * 24 * 60 * 60 * 1000
    }
}
