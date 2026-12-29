package app.pipo.nativeapp.data.agent.runtime

import org.json.JSONArray
import org.json.JSONObject

/** A model-facing view, never the executor's receipt or the source of a subsequent mutation. */
internal object AgentToolResultView {
    private val envelope = setOf(
        "ok", "status", "error", "error_code", "failure", "reason", "message", "warnings", "validation",
        "id", "key", "revision", "source_revision", "saved_revision", "project_revision", "expected_revision",
        "job_id", "project_id", "asset_id", "track_id", "draftId", "takeId", "handoff_id", "operation_id",
        "requires_apply", "applied", "accepted", "actuallyStarted", "acceptedByPlayer", "actually_started",
        "total", "count", "trackTotal", "trackCount", "queueTotal", "next_offset", "offset", "limit",
        "published", "mixedTransitions", "totalTransitions", "missingMixCount", "allTransitionsRequired",
        "requestedTrackCount", "missingRequiredTrackIds", "windowPreflight",
    )
    private val containers = setOf("result", "job", "project", "state")

    fun create(receipt: JSONObject, callId: String, arguments: JSONObject, tool: String): JSONObject {
        // These already return an explicitly scoped, bounded contract/page. Do not page a page.
        if (tool in setOf("get_studio_capabilities", "get_tool_result")) return receipt
        val paths = arguments.optJSONArray("result_paths")?.let { values ->
            (0 until values.length()).map { values.optString(it) }.distinct()
        }.orEmpty()
        val invalidQuery = paths.size > 8 || paths.any { it.length > 1024 }
        val requested = if (invalidQuery) emptyList() else paths
        var omissions = JSONArray()
        var objectLimit = if (tool in setOf("list_playlists", "get_playlist_tracks", "playback_tool", "taste_memory", "get_execution_context")) 50 else 20
        var scalarLimit = 128
        var stringLimit = 2_000
        fun note(pointer: String, total: Int, returned: Int, units: String) {
            omissions.put(JSONObject().put("json_pointer", pointer).put("total", total)
                .put("returned", returned).put("next_offset", returned).put("units", units))
        }
        fun view(value: Any?, pointer: String, depth: Int = 0, exact: Boolean = false): Any {
            if (depth > 24) {
                note(pointer, 1, 0, "subtree")
                return JSONObject.NULL
            }
            return when (value) {
                is JSONObject -> JSONObject().apply {
                    value.keys().forEach { key -> put(key, view(value.opt(key), "$pointer/${escape(key)}", depth + 1, exact)) }
                }
                is JSONArray -> {
                    // Applying a completed job needs job_id/revision, not a copy of every generated edit.
                    val operations = pointer.substringAfterLast('/') == "proposed_operations" && !exact
                    val scalar = (0 until minOf(value.length(), 128)).all { value.opt(it) !is JSONObject && value.opt(it) !is JSONArray }
                    val limit = if (operations) 0 else if (scalar) scalarLimit else objectLimit
                    val count = minOf(value.length(), limit)
                    if (count < value.length()) note(pointer, value.length(), count, "array_items")
                    JSONArray().apply { for (index in 0 until count) put(view(value.opt(index), "$pointer/$index", depth + 1, exact)) }
                }
                is String -> {
                    val length = value.codePointCount(0, value.length)
                    if (length <= stringLimit) value else {
                        note(pointer, length, stringLimit, "unicode_code_points")
                        value.substring(0, value.offsetByCodePoints(0, stringLimit))
                    }
                }
                else -> value ?: JSONObject.NULL
            }
        }
        var missing = JSONArray()
        fun build(): JSONObject {
            omissions = JSONArray()
            missing = JSONArray()
            return if (requested.isNotEmpty() && requested.size <= 8) {
                (view(requiredEnvelope(receipt), "") as JSONObject).put("fields", JSONObject().apply {
                    requested.forEach { pointer ->
                        val value = resolve(receipt, pointer)
                        if (value == null) missing.put(pointer) else put(pointer, view(value, pointer, exact = true))
                    }
                })
            } else view(receipt, "") as JSONObject
        }
        fun size(value: JSONObject) = value.toString().toByteArray(Charsets.UTF_8).size +
            omissions.toString().toByteArray(Charsets.UTF_8).size +
            JSONArray(requested).toString().toByteArray(Charsets.UTF_8).size + 800
        var output = build()
        if (!invalidQuery && requested.isEmpty() && omissions.length() == 0 && size(output) <= 14_000) return receipt
        for (limit in listOf(10, 4, 1)) {
            if (size(output) <= 14_000) break
            objectLimit = limit
            scalarLimit = limit * 4
            stringLimit = 512
            output = build()
        }
        if (size(output) > 14_000) {
            // Do not let the generic emergency projector generate paths relative to `fields`.
            // Keep the real receipt envelope and one reference to the exact original tree.
            output = view(requiredEnvelope(receipt), "") as JSONObject
            omissions = JSONArray().put(JSONObject().put("json_pointer", "").put("units", "subtree"))
        }
        return output.put("_result_view", JSONObject().put("tool_call_id", callId)
            .put("read_tool", "get_tool_result").put("requested_paths", JSONArray(requested))
            .put("missing_paths", missing).put("omitted", omissions)
            .put("query_error", if (invalidQuery) "result_paths accepts at most 8 paths of 1024 characters; returned default view" else JSONObject.NULL)
            .put("note", "仅影响返回视图，执行结果未改变。列表不是完整集合；需要缺失字段时按原 json_pointer 读取一次，不重跑原操作。proposed_operations 的省略不改变 requires_apply；直接按 job_id 应用。"))
    }

    private fun requiredEnvelope(value: JSONObject): JSONObject = JSONObject().apply {
        value.keys().forEach { key ->
            val child = value.opt(key)
            if (key in envelope) put(key, child)
            else if (key in containers) {
                if (child is JSONObject) put(key, requiredEnvelope(child))
                else if (child !is JSONArray) put(key, child)
            }
        }
    }

    private fun resolve(root: JSONObject, pointer: String): Any? {
        if (pointer.isEmpty()) return root
        if (!pointer.startsWith('/') || pointer.length > 4096 || Regex("~(?![01])").containsMatchIn(pointer)) return null
        var current: Any? = root
        for (part in pointer.drop(1).split('/')) {
            val key = part.replace("~1", "/").replace("~0", "~")
            current = when (val value = current) {
                is JSONObject -> if (value.has(key)) value.opt(key) else return null
                is JSONArray -> key.toIntOrNull()?.takeIf { it >= 0 && it < value.length() }?.let(value::opt) ?: return null
                else -> return null
            }
        }
        return current
    }

    private fun escape(key: String) = key.replace("~", "~0").replace("/", "~1")
}
