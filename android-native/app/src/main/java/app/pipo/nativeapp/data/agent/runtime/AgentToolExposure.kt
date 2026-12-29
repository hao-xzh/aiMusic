package app.pipo.nativeapp.data.agent.runtime

import org.json.JSONArray

/** The visible Live schema and execution guard share the same permission boundary. */
internal object AgentToolExposure {
    private val readFunctions = setOf(
        "get_execution_context", "get_tool_result", "list_playlists", "get_playlist_tracks",
        "search_tracks", "select_tracks", "draft_queue", "get_mixtape_workbench",
        "get_mixtape_quality", "get_studio_capabilities", "final_response",
    )

    private fun unrestricted(mode: String?): Boolean = mode == null || mode == "action" || mode == "correction"

    private fun functionAllowed(mode: String?, name: String): Boolean = unrestricted(mode) ||
        (mode in setOf("discussion", "memory_update") &&
            (name in readFunctions || name == "taste_memory" || name == "playback_tool"))

    private fun operations(mode: String?, name: String): List<String>? = when {
        unrestricted(mode) -> null
        name == "playback_tool" -> listOf("state")
        name == "taste_memory" && mode == "memory_update" -> listOf("search", "remember", "forget")
        name == "taste_memory" -> listOf("search")
        else -> null
    }

    fun allows(mode: String?, name: String, operation: String, malformed: Boolean): Boolean {
        if (unrestricted(mode)) return true
        if (malformed || !functionAllowed(mode, name)) return false
        return operations(mode, name)?.contains(operation) ?: true
    }

    fun schemas(definitions: JSONArray, chatProtocol: String?, liveIntent: String?, production: Boolean): JSONArray {
        val result = JSONArray()
        for (index in 0 until definitions.length()) {
            val definition = definitions.getJSONObject(index)
            if (definition.optString("type") == "web_search") {
                if (chatProtocol != "chat_completions" &&
                    (unrestricted(liveIntent) || liveIntent in setOf("discussion", "memory_update"))) {
                    result.put(definition)
                }
                continue
            }
            val function = definition.optJSONObject("function") ?: continue
            val name = function.optString("name")
            if (!production && name in AgentToolCatalog.productionTools) continue
            if (!functionAllowed(liveIntent, name)) continue
            operations(liveIntent, name)?.let { allowed ->
                val properties = function.getJSONObject("parameters").getJSONObject("properties")
                properties.getJSONObject("operation").put("enum", JSONArray(allowed))
                val readProperties = when {
                    name == "playback_tool" -> setOf("operation", "platform", "queue_query", "queue_offset", "queue_limit", "result_paths")
                    name == "taste_memory" && liveIntent == "discussion" -> setOf("operation", "query", "offset", "limit", "result_paths")
                    else -> null
                }
                if (readProperties != null) {
                    properties.keys().asSequence().toList().filterNot(readProperties::contains).forEach(properties::remove)
                    function.put("description", when (name) {
                        "playback_tool" -> "Read the real player's current track, playback status, revision and a bounded queue page. This Live turn only permits state."
                        else -> "Search durable user music preferences and their source evidence and revision. This Live discussion only permits search."
                    })
                }
            }
            result.put(definition)
        }
        if (!production && liveIntent == null) result.put(AgentToolCatalog.productionLoader())
        return result
    }
}
