package app.pipo.nativeapp.data.studio

import org.json.JSONArray
import org.json.JSONObject

/** The app exposes editing existing recordings, not original-song production. */
internal object StudioToolScope {
    val tools = setOf(
        "get_studio_capabilities", "list_projects", "open_project", "read_project", "apply_project_ops",
        "apply_job_result", "undo_project_ops", "redo_project_ops", "get_job", "list_jobs", "cancel_job", "retry_job",
        "import_audio", "get_waveform", "search_assets", "tag_assets", "preview_asset", "remove_assets",
        "analyze_audio", "correct_analysis", "list_models", "separate_stems",
        "edit_stems", "arrange_stem_handoff", "detect_slices", "edit_audio_clips", "repair_audio", "stretch_pitch",
        "set_fx_chain", "write_automation", "set_routing", "freeze_track",
        "render_song", "render_preview", "measure_audio", "analyze_render_audio", "normalize_master",
        "compare_versions", "archive_project", "restore_project", "export_deliverables",
    )

    fun containsOriginalProduction(operations: JSONArray): Boolean = (0 until operations.length()).any { index ->
        val op = operations.getJSONObject(index)
        if (op.optString("type") in setOf("add_note", "update_note", "set_track_instrument", "set_track_midi_events")) true
        else {
            val track = when (op.optString("type")) {
                "add_track" -> op.optJSONObject("track")
                "update_track" -> op.optJSONObject("changes")
                else -> null
            }
            track != null && (track.optString("kind") == "midi" ||
                (track.optJSONArray("notes")?.length() ?: 0) > 0 ||
                (track.optJSONArray("midi_events")?.length() ?: 0) > 0 ||
                (track.optJSONObject("instrument")?.length() ?: 0) > 0)
        }
    }

    fun capabilities(receipt: JSONObject): JSONObject {
        val result = receipt.optJSONObject("result") ?: receipt
        val arguments = result.optJSONObject("arguments") ?: JSONObject()
        for (key in listOf("tools", "job_tools", "direct_tools")) {
            val values = result.optJSONArray(key) ?: continue
            result.put(key, JSONArray().apply {
                for (index in 0 until values.length()) {
                    val value = values.get(index)
                    val name = (value as? JSONObject)?.optString("name") ?: value.toString()
                    if (name in tools) {
                        if (key == "tools" && value is JSONObject) {
                            value.optJSONObject("arguments")?.let { parameters ->
                                if (!arguments.has(name)) arguments.put(name, parameters)
                            }
                            value.remove("arguments")
                        }
                        put(value)
                    }
                }
            })
        }
        val registered = registeredTools(result)
        arguments.keys().asSequence().toList().filter { it !in registered }.forEach(arguments::remove)
        result.put("arguments", arguments).put("tool_catalog_version", 2)
        result.optJSONObject("project_edit_operations")?.let { edits ->
            edits.optJSONObject("operations")?.let { operations ->
                listOf("add_note", "update_note", "set_track_instrument", "set_track_midi_events").forEach(operations::remove)
            }
            edits.optJSONObject("fields")?.apply {
                remove("Note"); remove("instrument")
                put("Track", "id?, name?, kind? (audio/bus), clips?:Clip[], gain_db?, pan?, mute?/solo?/locked?, output?, sends?, fx?, automation?")
                put("track_values", "fx and automation are object arrays; their dedicated operations replace the whole field. Existing MIDI data is retained only for reading old projects.")
            }
        }
        result.put("scope", "existing_recording_transitions").put("original_composition_available", false)
        return receipt
    }

    private fun registeredTools(result: JSONObject): Map<String, JSONObject> {
        val registered = linkedMapOf<String, JSONObject>()
        for (key in listOf("tools", "direct_tools", "job_tools")) {
            val values = result.optJSONArray(key) ?: continue
            for (index in 0 until values.length()) {
                val value = values.get(index)
                val name = (value as? JSONObject)?.optString("name") ?: value.toString()
                if (name !in tools) continue
                val row = registered.getOrPut(name) { value as? JSONObject ?: JSONObject().put("name", name) }
                if (key != "tools" && !row.has("execution")) {
                    row.put("execution", if (key == "direct_tools") "direct" else "job")
                }
            }
        }
        return registered
    }

    /** Agent discovery is an index; argument contracts are fetched only for named tools. */
    fun queryCapabilities(receipt: JSONObject, query: JSONObject): JSONObject {
        if (!receipt.optBoolean("ok", true)) return receipt
        val result = receipt.optJSONObject("result") ?: receipt
        val registered = registeredTools(result)
        val requested = query.optJSONArray("tool_names")?.let { names ->
            (0 until names.length()).map { names.optString(it) }.distinct()
        }.orEmpty()
        if (requested.size > 6 || requested.any { it !in registered }) {
            return JSONObject().put("ok", false).put("error", "invalid_capability_query")
                .put("message", "tool_names 每次最多指定 6 个当前后端已注册的工具；留空只读取能力目录。")
        }
        val arguments = result.optJSONObject("arguments") ?: JSONObject()
        result.put("arguments", JSONObject().apply {
            requested.forEach { name -> put(name, arguments.optJSONObject(name) ?: JSONObject()) }
        })
        if ("apply_project_ops" !in requested) result.remove("project_edit_operations")
        arguments.optJSONObject("set_fx_chain")?.optJSONObject("effects")?.let { effects ->
            val names = query.optJSONArray("effect_names")?.let { rows ->
                (0 until rows.length()).map { rows.optString(it) }.distinct()
            }.orEmpty()
            if (names.size > 4 || names.any { !effects.has(it) }) return JSONObject().put("ok", false)
                .put("error", "invalid_effect_query").put("message", "effect_names 每次最多指定 4 个真实效果器名称。")
            arguments.getJSONObject("set_fx_chain").put("available_effect_kinds", JSONArray(effects.keys().asSequence().toList()))
                .put("effects", JSONObject().apply { names.forEach { put(it, effects.get(it)) } })
        }
        if (requested.isEmpty()) result.remove("time_units")
        result.put("tools", JSONArray().apply {
            registered.forEach { (name, row) ->
                if (requested.isEmpty() || name in requested) put(row)
            }
        })
        result.remove("job_tools") // The tools rows already list these names.
        result.put("query", JSONObject().put("tool_names", JSONArray(requested))
            .put("details_included", requested.isNotEmpty()))
        result.put("usage", "目录用于选择能力；执行前按需用 tool_names 一次查询本批要用的工具参数。已有参数和回执直接复用，不遍历读取整个目录。作业统一需要 project_id、expected_revision、operation_id。")
        return receipt
    }
}
