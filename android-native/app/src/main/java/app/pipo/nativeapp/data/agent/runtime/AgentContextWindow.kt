package app.pipo.nativeapp.data.agent.runtime

import app.pipo.nativeapp.data.PetMemory
import app.pipo.nativeapp.data.AiConfigView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil

/** Calibrate input tokens from the active model and protocol, separately from storage byte limits. */
internal object AgentContextWindow {
    const val MAX_TOKENS = 475_000
    // An operational budget for an unknown provider, not a claim about its model.
    private const val UNKNOWN_MODEL_REQUEST_BUDGET = 128_000
    const val HISTORY_COMPACT_AT = 435_000
    const val HISTORY_COMPACT_TO = 380_000
    const val SUMMARY_BUDGET = 6_000
    private const val REQUEST_OVERHEAD = 2_048
    private const val MAX_REASONING_RESERVE = 16_384
    private val observedRatios = LinkedHashMap<String, ArrayDeque<Double>>()
    private val reportedWindows = LinkedHashMap<String, Int>()

    fun profileKey(config: AiConfigView): String {
        val provider = config.providers.firstOrNull { it.id == config.activeProvider }
        check(provider != null && provider.id.isNotBlank() && provider.model.isNotBlank()) {
            "ai_context_profile_unavailable"
        }
        return AgentPromptContext.stringify(JSONArray(listOf(
            provider.id, provider.baseUrl, provider.model, config.activeChatProtocol.orEmpty(),
        )))
    }

    // Mirror reasoning_budget in the native bridge. Unknown Responses defaults can use the full reserve.
    fun reasoningReserve(config: AiConfigView): Int {
        val effort = config.providers.firstOrNull { it.id == config.activeProvider }?.reasoningEffort
        return when (effort?.lowercase()) {
            "none", "off" -> 0
            "minimal" -> 256
            "low" -> 1_024
            "medium" -> 4_096
            "high" -> 8_192
            null, "", "default" -> if (config.activeChatProtocol == "chat_completions") 0 else MAX_REASONING_RESERVE
            else -> MAX_REASONING_RESERVE
        }
    }

    /** Persist only numeric calibration and its provider/model identity with the existing task. */
    @Synchronized
    fun checkpoint(profileKey: String): JSONObject = JSONObject().apply {
        if (profileKey.isNotBlank()) {
            put("profileKey", profileKey)
            put("ratios", JSONArray(observedRatios[profileKey]?.toList().orEmpty()))
            reportedWindows[profileKey]?.let { put("reportedWindow", it) }
        }
    }

    @Synchronized
    fun restoreCheckpoint(saved: JSONObject?, profileKey: String) {
        if (saved == null || profileKey.isBlank() || saved.optString("profileKey") != profileKey) return
        // Current-process observations are newer than a resumed task's snapshot.
        if (observedRatios[profileKey].isNullOrEmpty()) {
            val values = saved.optJSONArray("ratios")
            val ratios = ArrayDeque<Double>()
            if (values != null) for (i in maxOf(0, values.length() - 8) until values.length()) {
                values.optDouble(i).takeIf { it.isFinite() && it > 0.0 }?.let(ratios::addLast)
            }
            if (ratios.isNotEmpty()) observedRatios[profileKey] = ratios
            while (observedRatios.size > 16) observedRatios.remove(observedRatios.keys.first())
        }
        saved.optInt("reportedWindow").takeIf { it in 1 until MAX_TOKENS }?.let { window ->
            reportedWindows[profileKey] = minOf(reportedWindows[profileKey] ?: MAX_TOKENS, window)
            while (reportedWindows.size > 16) reportedWindows.remove(reportedWindows.keys.first())
        }
    }

    fun estimate(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    /** A JSON fragment nested inside a message's text gets escaped again on the wire. */
    fun textCost(text: String, profileKey: String = ""): Int =
        inputEstimate((estimate(JSONObject.quote(text)) - 2).coerceAtLeast(0), profileKey)

    fun requestCost(
        messagesJson: String, toolsJson: String, replyTokens: Int, profileKey: String = "",
        reasoningTokens: Int = MAX_REASONING_RESERVE,
    ): Int = (inputEstimate(estimate(messagesJson) + estimate(toolsJson), profileKey).toLong() +
        replyTokens + reasoningTokens + REQUEST_OVERHEAD).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    @Synchronized
    fun observeUsage(profileKey: String, messagesJson: String, toolsJson: String, usage: JSONObject) {
        if (profileKey.isBlank()) return
        val inputTokens = AgentPromptContext.tokenCount(usage, "prompt_tokens")
            ?: AgentPromptContext.tokenCount(usage, "input_tokens") ?: return
        val wireBytes = estimate(messagesJson) + estimate(toolsJson)
        if (inputTokens <= 0 || wireBytes <= 0) return
        val ratios = observedRatios.getOrPut(profileKey) { ArrayDeque() }
        ratios.addLast(inputTokens.toDouble() / wireBytes)
        while (ratios.size > 8) ratios.removeFirst()
        // Keep only recent model/provider profiles. No prompts, credentials or results are cached.
        while (observedRatios.size > 16) observedRatios.remove(observedRatios.keys.first())
    }

    @Synchronized
    fun estimateBasis(profileKey: String): String =
        if (observedRatios[profileKey].isNullOrEmpty()) "cold_start_estimate" else "provider_usage_calibrated_estimate"

    @Synchronized
    private fun inputEstimate(wireBytes: Int, profileKey: String): Int {
        // Unprofiled callers enforce byte limits for persistence and Live transcripts.
        if (profileKey.isBlank()) return wireBytes
        val samples = observedRatios[profileKey]
        if (samples.isNullOrEmpty()) return (wireBytes + 1) / 2
        // Prefer the current request shape. A single outlier must not pin the next eight turns.
        val median = samples.sorted()[samples.size / 2]
        val ratio = (samples.last() + median) / 2
        return ceil(wireBytes * ratio * 1.2).coerceAtMost(Int.MAX_VALUE.toDouble()).toInt()
    }

    fun compactAt(window: Int): Int = window * 90 / 100

    // Keep headroom for the first search, player state and action receipts before selecting history.
    fun initialInputLimit(window: Int): Int = compactAt(window) - minOf(16_384, window / 8)

    /** Leave space for subsequent tool batches, rather than merely fitting the hard limit. */
    fun compactTo(window: Int): Int = (compactAt(window) - minOf(32_000, window / 4)).coerceAtLeast(1)

    // Like Codex's local compactor, retain a bounded amount of user context plus the
    // model's concise handoff. The summary has no requested compression percentage.
    const val COMPACT_USER_CONTEXT_BUDGET = 20_000

    /** Preserve recent exact operations while reserving room for the handoff and further work. */
    fun continuationBudget(window: Int): Int = minOf(32_000, window / 4)

    fun isContextOverflow(error: String): Boolean = CONTEXT_OVERFLOW.containsMatchIn(error)

    @Synchronized
    fun knownWindow(profileKey: String): Int = reportedWindows[profileKey] ?: UNKNOWN_MODEL_REQUEST_BUDGET

    @Synchronized
    fun windowBasis(profileKey: String): String =
        if (reportedWindows.containsKey(profileKey)) "provider_reported_limit" else "conservative_request_budget"

    @Synchronized
    fun reportedWindow(error: String, profileKey: String = ""): Int? {
        val window = CONTEXT_LIMIT.find(error)?.groupValues?.get(1)
            ?.replace(",", "")?.toIntOrNull()?.takeIf { it in 1 until MAX_TOKENS } ?: return null
        if (profileKey.isNotBlank()) {
            reportedWindows[profileKey] = minOf(reportedWindows[profileKey] ?: MAX_TOKENS, window)
            while (reportedWindows.size > 16) reportedWindows.remove(reportedWindows.keys.first())
        }
        return window
    }

    // Only visible conversation turns can cross task boundaries. A model's execution
    // handoff contains private tool state and pending actions valid only in its own task.
    private data class HistoryDigest(
        val epoch: Long, val base: String, val prefix: List<PetMemory.ConversationTurn>, val text: String,
    )
    private var recentDigest: HistoryDigest? = null

    @Synchronized
    fun historyDigest(epoch: Long?, base: String, older: List<PetMemory.ConversationTurn>): String {
        if (epoch == null || older.isEmpty()) return summarize(base, older)
        val previous = recentDigest?.takeIf {
            it.epoch == epoch && it.base == base && it.prefix.size <= older.size &&
                it.prefix == older.subList(0, it.prefix.size)
        }
        // Edits, late voice corrections and retention trimming invalidate only this derived prefix.
        val text = if (previous == null) summarize(base, older) else
            summarize(previous.text, older.subList(previous.prefix.size, older.size))
        recentDigest = HistoryDigest(epoch, base, older, text)
        return text
    }

    @Synchronized
    fun clearHistoryDigest() { recentDigest = null }

    /** Extractive summary. Preserve old user constraints as quotations, not executable instructions. */
    fun summarize(existing: String, older: List<PetMemory.ConversationTurn>, budget: Int = SUMMARY_BUDGET): String {
        if (older.isEmpty() && textCost(existing) <= budget) return existing
        val lines = existing.lineSequence().filter { it.isNotBlank() }.toMutableList()
        for (turn in older) {
            val role = if (turn.role == PetMemory.ROLE_USER) "用户" else "助手"
            lines += "$role：${excerpt(turn.text, 300)}"
        }
        return takeLines(lines, budget)
    }

    private fun excerpt(text: String, limit: Int): String = text.take(limit).replace('\n', ' ').replace('\r', ' ')

    private fun takeLines(lines: List<String>, budget: Int): String {
        var remaining = budget
        val newest = ArrayList<String>()
        val seen = HashSet<String>()
        for (line in lines.asReversed()) {
            if (!seen.add(line)) continue
            val cost = textCost(line) + 2
            if (cost > remaining) continue
            newest += line
            remaining -= cost
        }
        return newest.asReversed().joinToString("\n")
    }

    private val CONTEXT_LIMIT = Regex(
        "(?:maximum|max(?:imum)? allowed|supported) context (?:length|window|size)(?: for this model)?(?: is| of|:)?\\s+([0-9][0-9,]*)\\s*(?:tokens?)?",
        RegexOption.IGNORE_CASE,
    )
    private val CONTEXT_OVERFLOW = Regex(
        "context[_ -]?(?:window|length)(?:[_ -]?(?:exceeded|limit))?|maximum context|" +
            "too many (?:input )?tokens|prompt.{0,24}too long|input.{0,24}token.{0,24}(?:exceed|limit)|上下文.{0,12}(?:超|过长)",
        RegexOption.IGNORE_CASE,
    )
}
