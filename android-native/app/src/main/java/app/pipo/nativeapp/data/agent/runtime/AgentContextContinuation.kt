package app.pipo.nativeapp.data.agent.runtime

import org.json.JSONObject

/** Keep the active conversation tail intact instead of reducing every tool receipt to prose. */
internal object AgentContextContinuation {
    const val RETAINED_RESULT = "_pipo_retained_context_result"

    data class Tail(val messages: List<JSONObject>, val expandedResults: Int)

    fun retain(
        messages: List<JSONObject>,
        archivedResults: Map<String, String>,
        budget: Int,
        profileKey: String,
    ): Tail {
        if (budget <= 0) return Tail(emptyList(), 0)
        val batches = completeBatches(messages)
        val selected = sortedMapOf<Int, List<JSONObject>>()
        var used = 0
        // Studio is a generic gateway: its concrete argument schema comes from this receipt.
        // Keep the latest schema alongside recent edits so compaction does not force rediscovery.
        val capabilityIndex = batches.indexOfLast { batch -> batch.any {
            it.optString("role") == "tool" && it.optString("name") == "get_studio_capabilities"
        } }
        if (capabilityIndex >= 0) {
            val original = batches[capabilityIndex]
            val spare = if (capabilityIndex == batches.lastIndex) budget else
                (budget - cost(batches.last(), profileKey)).coerceAtLeast(0)
            val full = original.map { source -> JSONObject(source.toString()).apply {
                if (optString("role") == "tool" && optString("name") == "get_studio_capabilities") {
                    archivedResults[optString("tool_call_id")]?.let { raw ->
                        put("content", raw)
                        put(RETAINED_RESULT, true)
                    }
                }
            } }
            val candidate = when {
                cost(full, profileKey) <= minOf(budget / 2, spare) -> full
                cost(original, profileKey) <= minOf(budget / 3, spare) -> original
                else -> null
            }
            if (candidate != null) {
                selected[capabilityIndex] = candidate
                used += cost(candidate, profileKey)
            }
        }
        for (index in batches.indices.reversed()) {
            if (index in selected) continue
            val batch = batches[index]
            val cost = cost(batch, profileKey)
            if (cost > budget - used) break
            selected[index] = batch
            used += cost
        }
        val retained = selected.values.flatMap { batch -> batch.map { JSONObject(it.toString()) } }
        var expanded = retained.count { it.optBoolean(RETAINED_RESULT) }
        // Most recent exact values take priority. Oversized older results remain available by reference.
        for (message in retained.asReversed()) {
            if (message.optString("role") != "tool") continue
            // A scoped view is intentional, not accidental truncation. Never undo it on compaction.
            if (message.optString("content").contains("\"_result_view\"")) continue
            val full = archivedResults[message.optString("tool_call_id")] ?: continue
            val old = message.optString("content")
            if (full == old) continue
            val originalCost = cost(listOf(message), profileKey)
            message.put("content", full)
            val extra = cost(listOf(message), profileKey) - originalCost
            if (extra <= budget - used) {
                used += extra
                expanded++
                message.put(RETAINED_RESULT, true)
            } else message.put("content", old)
        }
        return Tail(retained, expanded)
    }

    /** Tool calls and all of their results are indivisible, including parallel call batches. */
    private fun completeBatches(messages: List<JSONObject>): List<List<JSONObject>> {
        val batches = ArrayList<List<JSONObject>>()
        var index = 1
        while (index < messages.size) {
            val message = messages[index]
            val role = message.optString("role")
            if (role == "system" || role == "tool" ||
                message.optString("content").startsWith("<compacted_task_context>")) {
                index++
                continue
            }
            val calls = message.optJSONArray("tool_calls")
            if (role != "assistant" || calls == null || calls.length() == 0) {
                batches += listOf(message)
                index++
                continue
            }
            val ids = (0 until calls.length()).map { calls.optJSONObject(it)?.optString("id").orEmpty() }
            val batch = arrayListOf(message)
            val resultIds = ArrayList<String>()
            index++
            while (index < messages.size && messages[index].optString("role") == "tool") {
                batch += messages[index]
                resultIds += messages[index].optString("tool_call_id")
                index++
            }
            if (ids.all(String::isNotBlank) && ids.size == ids.distinct().size &&
                resultIds.size == ids.size && resultIds.toSet() == ids.toSet()) batches += batch
        }
        return batches
    }

    private fun cost(messages: List<JSONObject>, profileKey: String): Int =
        AgentContextWindow.textCost(AgentPromptContext.messages(messages), profileKey) + 16
}
