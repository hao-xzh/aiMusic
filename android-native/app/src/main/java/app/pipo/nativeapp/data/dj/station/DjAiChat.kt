package app.pipo.nativeapp.data.dj.station

import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.PipoRepository
import org.json.JSONArray
import org.json.JSONObject

/** 复用能回传 usage 的聊天接口。空 tools 不会发给模型。 */
internal suspend fun PipoRepository.djAiChat(
    stage: String,
    stationId: String?,
    system: String,
    user: String,
    temperature: Float,
    maxTokens: Int,
): String {
    val messages = JSONArray()
        .put(JSONObject().put("role", "system").put("content", system))
        .put(JSONObject().put("role", "user").put("content", user))
    val reply = JSONObject(aiChatTools(messages.toString(), "[]", temperature, maxTokens))
    val usage = reply.optJSONObject("_pipo_usage")
    fun tokens(key: String): Long? = usage?.optLong(key, -1)?.takeIf { it >= 0 }
    val input = tokens("prompt_tokens")
    val hit = tokens("prompt_cache_hit_tokens")
        ?: usage?.optJSONObject("prompt_tokens_details")?.optLong("cached_tokens", -1)?.takeIf { it >= 0 }
    val miss = tokens("prompt_cache_miss_tokens")
        ?: if (input != null && hit != null && hit <= input) input - hit else null
    DiagnosticsLogStore.record(
        area = "dj",
        event = "dj_ai_usage",
        fields = mapOf(
            "station" to stationId,
            "stage" to stage,
            "inputTokens" to input,
            "cacheHitTokens" to hit,
            "cacheMissTokens" to miss,
            "outputTokens" to tokens("completion_tokens"),
            "promptChars" to system.length + user.length,
        ),
    )
    return reply.optString("content").takeUnless { it.isBlank() || reply.isNull("content") }
        ?: error("AI 返回了空内容")
}
