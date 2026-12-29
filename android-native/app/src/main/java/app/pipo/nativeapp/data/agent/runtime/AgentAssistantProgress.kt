package app.pipo.nativeapp.data.agent.runtime

import android.os.SystemClock
import org.json.JSONObject
import java.util.UUID

/** Only public assistant prose is visible here; reasoning and tool arguments never enter this path. */
internal class AgentAssistantProgress(
    private val publish: (messageId: String, text: String, state: String) -> Unit,
) {
    private val requestId = UUID.randomUUID().toString()
    private val lastPublished = mutableMapOf<String, Long>()

    fun onEvent(event: JSONObject) {
        // Unknown-phase streams could be final answers. Wait for the response envelope
        // before classifying them, instead of duplicating a final answer as work progress.
        if (event.optString("phase") != "commentary") return
        val id = event.optString("itemId").takeIf(String::isNotBlank) ?: return
        val text = event.optString("text").trim()
        if (text.isBlank()) return
        val completed = event.optString("state") == "completed"
        val now = SystemClock.elapsedRealtime()
        // Progress writes are durable; avoid a SharedPreferences commit for every token.
        if (!completed && lastPublished[id]?.let { now - it < 1_000L } == true) return
        publish("$requestId:$id", text, if (completed) "completed" else "streaming")
        lastPublished[id] = now
    }

    /** Returns only the final answer. A commentary-only response deliberately returns blank. */
    fun finish(message: JSONObject, hasToolCalls: Boolean): String {
        val visible = message.optJSONArray("_pipo_visible_messages")
        message.remove("_pipo_visible_messages")
        val parts = buildList {
            if (visible != null) for (index in 0 until visible.length()) {
                val item = visible.optJSONObject(index) ?: continue
                val text = item.optString("text").trim()
                if (text.isNotBlank()) add(Part(
                    item.optString("itemId").ifBlank { "output_$index" },
                    item.optString("phase"), text,
                ))
            }
        }.ifEmpty {
            val content = message.optString("content").takeUnless { message.isNull("content") }.orEmpty().trim()
            if (content.isBlank()) emptyList() else listOf(Part("content", "unknown", content))
        }
        val finalPart = if (hasToolCalls) null else {
            parts.lastOrNull { it.phase == "final_answer" }
                ?: parts.lastOrNull()?.takeIf { it.phase != "commentary" }
        }
        parts.forEach { part ->
            if (part !== finalPart) publish("$requestId:${part.id}", part.text, "completed")
        }
        return finalPart?.text.orEmpty()
    }

    private data class Part(val id: String, val phase: String, val text: String)
}
