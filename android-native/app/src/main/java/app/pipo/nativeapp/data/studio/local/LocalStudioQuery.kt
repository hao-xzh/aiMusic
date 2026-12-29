package app.pipo.nativeapp.data.studio.local

import org.json.JSONArray
import org.json.JSONObject

/** Explicit, revision-bound reads of the canonical project; no audio work or mutations. */
internal object LocalStudioQuery {
    fun project(source: JSONObject, args: JSONObject): JSONObject {
        val section = args.optString("section", "overview")
        val project = JSONObject().apply {
            for (key in listOf("id", "name", "revision", "sample_rate", "channels", "ppq", "created_at", "updated_at"))
                source.opt(key)?.let { put(key, it) }
        }
        val counts = JSONObject()
        for (key in listOf("tracks", "assets", "tempo_map", "sections")) counts.put(key, source.optJSONArray(key)?.length() ?: 0)
        project.put("counts", counts)
        val result = JSONObject().put("project", project).put("section", section)
        if (section == "overview") return result
            .put("read_sections", JSONArray(listOf("tracks", "assets", "tempo_map", "sections", "metadata")))
        if (section == "metadata") return result.also { project.put("metadata", source.optJSONObject("metadata") ?: JSONObject()) }
        if (section !in setOf("tracks", "assets", "tempo_map", "sections"))
            throw LocalStudioException("invalid_project_section", "请选择 overview/tracks/assets/tempo_map/sections/metadata。")
        val ids = if (args.has("ids")) args.studioStrings("ids").toSet() else emptySet()
        val query = args.optString("query").trim()
        val offset = args.studioLong("offset", 0, 0, Int.MAX_VALUE.toLong()).toInt()
        val limit = args.studioLong("limit", 20, 1, 50).toInt()
        val details = args.studioBoolean("include_details", false)
        val values = source.optJSONArray(section) ?: JSONArray()
        val matching = (0 until values.length()).mapNotNull { values.optJSONObject(it) }.filter { row ->
            (ids.isEmpty() || row.optString("id") in ids) &&
                (query.isBlank() || row.optString("name").contains(query, true) || row.optString("label").contains(query, true))
        }
        val selected = matching.drop(offset).take(limit)
        project.put(section, JSONArray(selected.map { if (details) it else index(it) }))
        return result.put("total", matching.size).put("offset", offset).put("limit", limit)
            .put("include_details", details)
            .put("next_offset", if (offset.toLong() + selected.size < matching.size) offset + selected.size else JSONObject.NULL)
    }

    fun index(source: JSONObject): JSONObject = JSONObject().apply {
        source.keys().forEach { key ->
            val value = source.opt(key)
            when (value) {
                is JSONArray -> put("${key}_count", value.length())
                is JSONObject -> if (key == "metadata") {
                    put(key, JSONObject().apply {
                        value.keys().forEach { name ->
                            val metadata = value.opt(name)
                            if (metadata !is JSONObject && metadata !is JSONArray || name == "tags") put(name, metadata)
                        }
                    })
                }
                else -> put(key, value)
            }
        }
    }
}
