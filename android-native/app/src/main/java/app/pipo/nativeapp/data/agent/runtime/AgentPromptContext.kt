package app.pipo.nativeapp.data.agent.runtime

import org.json.JSONArray
import org.json.JSONObject

/** Stable object keys improve prefix reuse; array order always retains its meaning. */
internal object AgentPromptContext {
    fun messages(messages: List<JSONObject>): String = stringify(JSONArray(messages.map { message ->
        // This checkpoint-only marker must not become an unsupported provider API field.
        if (message.has(AgentContextContinuation.RETAINED_RESULT)) JSONObject(message.toString()).apply {
            remove(AgentContextContinuation.RETAINED_RESULT)
        } else message
    }))

    fun stringify(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") { key ->
            JSONObject.quote(key) + ":" + stringify(value.opt(key))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { stringify(value.opt(it)) }
        is String -> JSONObject.quote(value)
        is Number -> JSONObject.numberToString(value)
        is Boolean -> value.toString()
        else -> JSONObject.quote(value.toString())
    }

    fun tokenCount(usage: JSONObject, key: String): Long? =
        (usage.opt(key) as? Number)?.toLong()?.takeIf { it >= 0 }

    fun usageFields(usage: JSONObject): Map<String, Any> {
        val input = tokenCount(usage, "prompt_tokens") ?: tokenCount(usage, "input_tokens")
        val cached = usage.optJSONObject("prompt_tokens_details")?.let { tokenCount(it, "cached_tokens") }
            ?: usage.optJSONObject("input_tokens_details")?.let { tokenCount(it, "cached_tokens") }
            ?: tokenCount(usage, "prompt_cache_hit_tokens") ?: tokenCount(usage, "cache_hit_tokens")
        val uncached = if (input != null && cached != null && cached <= input) input - cached
            else tokenCount(usage, "prompt_cache_miss_tokens")
        return buildMap {
            input?.let { put("inputTokens", it) }
            (tokenCount(usage, "completion_tokens") ?: tokenCount(usage, "output_tokens"))
                ?.let { put("outputTokens", it) }
            cached?.let { put("cachedInputTokens", it) }
            uncached?.let { put("uncachedInputTokens", it) }
            put("cacheUsageKnown", cached != null)
            if (input != null && input > 0 && cached != null && cached <= input) {
                put("cacheReadRatio", cached.toDouble() / input)
            }
        }
    }
}
