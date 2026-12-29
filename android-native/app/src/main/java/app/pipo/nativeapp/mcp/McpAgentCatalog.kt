package app.pipo.nativeapp.mcp

import android.util.JsonReader
import android.util.JsonToken
import app.pipo.nativeapp.data.agent.runtime.AgentToolCatalog
import app.pipo.nativeapp.data.studio.StudioToolScope
import java.io.IOException
import java.io.StringReader
import java.util.Collections
import org.json.JSONArray
import org.json.JSONObject

internal object McpAgentCatalog {
    private const val PREFIX = "pipo_"
    private const val USER_REQUEST = "user_request"
    private const val OPERATION_ID = "operation_id"
    private const val MAX_OPERATION_ID_LENGTH = 96
    private const val MAX_ARGUMENTS_JSON_DEPTH = 24
    private const val POLL_NOTE = "若返回 running，使用 tool_call_id 调用 pipo_get_tool_result 查询，勿重发。"

    private val descriptions = mapOf(
        "taste_memory" to "查询、记住或忘记长期音乐偏好。写入前 search 取得 expected_revision；user_request 传本次原话，evidence 逐字摘录。相同词条的喜恶直接 remember 更新；改成不同词条时，先按 key forget 旧项，再用新修订号 remember。保留条件和例外，临时点歌不写入。",
        "playback_tool" to "查询或控制当前播放器。先用 state 读取最新 expected_revision；写操作携带 operation_id。用真实 track_keys 和 anchor_key 修改队列；支持选曲、暂停、定位、播放模式及上下首。以实际应用回执为准。",
        "retry_favorite" to "按失败记录重试原曲目、原账号上的收藏操作；无待重试记录时返回 no_pending_favorite。",
        "analyze_online_media" to "读取公开 HTTP(S) 音视频或受支持的网页，分析实际音频的节拍、调性、和弦、响度和段落。可按时间分段；不导入或播放。",
        "get_execution_context" to "按 section 和分页读取本任务已保存的计划、动作、曲目、草稿、制作作业、工具回执或用户输入。优先复用返回的真实标识。",
        "get_tool_result" to "用 tool_call_id 查看本工具调用的执行状态或完整回执。若仍为 running，稍后继续查询同一 ID。可用 RFC 6901 的 json_pointer 或 json_pointers 定向读取和分页。",
        "get_studio_capabilities" to "查看当前制作环境支持的工具。用 tool_names 查询下一步所需的参数契约；可用 effect_names 细查效果器。",
        "studio_tool" to "查看或编辑现有录音。先用 pipo_get_studio_capabilities 获取参数。编辑使用当前 project_id 和 expected_revision。创建工程、编辑、修改作业或生成产物时传 operation_id；读取、试听已有素材和测量分析可省略。open_project 新建时把新项目 UUID 放入 arguments_json.project_id。作业只有 requires_apply=true 或 proposed_operations 非空时才需应用。",
        "prepare_mixtape_audio" to "按真实 track_key 将完整音频准备到制作工作区，返回锁定版本的音源信息，供后续制作使用。",
        "deliver_studio_mixtape" to "将已完成并应用的制作版本交付到对话。提供 job_id、asset_id、expected_revision 和标题；保留历史版本。交付不启动播放。",
        "play_studio_mixtape" to "播放已交付的制作版本，有源曲目映射时按章节播放。传 result_id 指定版本，省略时使用当前对话最新版本。",
        "refresh_studio_mixtape_metadata" to "根据已保存的制作快照修复交付版本的封面和同步歌词，不重做音频或中断播放。",
        "plan_actions" to "为复合请求记录用户要求的各项结果。为每项提供独立 id，执行时用 action_id 关联，仅在完成整项时传 action_complete=true。",
        "list_playlists" to "按名称和可选平台查询真实歌单，支持分页。",
        "get_playlist_tracks" to "按歌单名称或 pipo_list_playlists 返回的 ID 读取真实曲目，可筛选和分页。",
        "search_tracks" to "在已连接的平台按歌曲、歌手或自然描述搜索。用户指定具体歌曲或版本时使用 exact_match，返回真实曲目键和平台。",
        "select_tracks" to "按意图选取并验证曲目，生成可提交的草稿，保持当前播放。指定曲目时按 requested_tracks 的顺序保留版本和歌手要求。",
        "commit_queue" to "用 pipo_select_tracks 的 draft_id 或有序真实 track_keys 提交队列。可立即播放、整组插播或替换；preserve_current=true 时保留当前歌曲。默认续播，用户明确要求有限列表或停止时关闭续播。",
        "skip_current" to "跳到当前队列的下一首。以实际回执为准，不额外选歌。",
        "like_current" to "收藏或取消收藏当前歌曲。明确指定红心或我喜欢时传 favorites_only=true，否则按当前语言收藏规则处理；按回执报告实际去向。",
        "like_track" to "按歌名及可选歌手定位并收藏或取消收藏歌曲。仅在明确指定红心或我喜欢时传 favorites_only=true；按回执报告实际去向。",
        "modify_playlist_current" to "将当前歌曲加入或移出指定歌单。只有用户明确要求替换错误版本，并确认当前曲目是目标版本时，才设置 replace_other_versions。",
        "open_mixtape_workbench" to "创建或继续 Mixtape 草稿。修改已发布版本时设置 resume_previous=true；保留仍适用的目标、曲目和未受影响且可用的 takeIds。",
        "get_mixtape_workbench" to "读取现有 Mixtape 草稿和试做结果，包括失败原因和可复用版本。刚用 pipo_open_mixtape_workbench 取得相同草稿时可直接复用。",
        "check_mixtape_order" to "检查拟定曲序与每个相邻曲对的 take_ids，返回缺失或不合格的接歌及原因，供发布前检查。",
        "publish_mixtape_workbench" to "用最终曲序和验证过的 take_ids 发布 Mixtape。缺失或无效的融合接歌需要修复；仅在用户允许时保留自然切歌。按回执报告结果。",
        "inspect_mixtape_audio" to "检查实际曲目音频。candidates 模式批量筛查源文件；detailed 测量实音频结构。缓存或未验证来源不可当作精确切点依据。",
        "analyze_mixtape_pair" to "测量两首真实歌曲的节奏、调性、人声时序和乐句。可用 cut_window 预检具体出点、入点及重叠，预检不生成音频。",
        "try_mixtape_transition" to "用实测音频确定 cut_window 后试做接歌。有独立声部交接或曲中乐句需求时使用 pipo_studio_tool 的 arrange_stem_handoff。根据实际窗口和编码帧对齐回执选择可用 take。",
        "get_mixtape_quality" to "读取当前播放或最近对话 Mixtape 的生成状态与已有接歌测量。",
        "create_playlist_from_tracks" to "用已确认的真实歌曲创建歌单。playlist_name 指定名称，tracks 提供曲目；默认网易云。以回执核对实际写入的曲目。",
    )

    private val longRunning = setOf(
        "analyze_online_media", "studio_tool", "prepare_mixtape_audio", "deliver_studio_mixtape",
        "search_tracks", "select_tracks", "commit_queue", "inspect_mixtape_audio", "analyze_mixtape_pair",
        "try_mixtape_transition",
    )

    private val memoryWrites = setOf("remember", "forget")
    private val studioWrites = StudioToolScope.tools.intersect(setOf(
        "apply_project_ops", "apply_job_result", "undo_project_ops", "redo_project_ops", "cancel_job", "retry_job",
        "import_audio", "tag_assets", "remove_assets", "correct_analysis", "separate_stems", "edit_stems",
        "arrange_stem_handoff", "edit_audio_clips", "repair_audio", "stretch_pitch", "set_fx_chain",
        "write_automation", "set_routing", "freeze_track", "render_song", "render_preview", "normalize_master",
        "archive_project", "restore_project", "export_deliverables",
    ))

    private val toolReferences = Regex("\\b(?:${descriptions.keys.joinToString("|")})\\b")

    private val byName = buildMap {
        val schemas = AgentToolCatalog.schemas()
        for (index in 0 until schemas.length()) {
            val entry = schemas.getJSONObject(index)
            if (entry.getString("type") != "function") continue
            val function = entry.getJSONObject("function")
            val name = function.getString("name")
            val input = function.getJSONObject("parameters").put("additionalProperties", false)
            val properties = input.getJSONObject("properties")
            prefixToolReferences(input)
            properties.put(USER_REQUEST, JSONObject().put("type", "string").put("maxLength", 2000)
                .put("description", "用户本次听歌指令的原话。写入长期偏好时必填。"))
            if (name == "taste_memory") addMemorySourceSchema(properties)
            if (name in AgentToolCatalog.executionTools) {
                addOperationIdSchema(name, input, properties)
            } else {
                properties.optJSONObject(OPERATION_ID)?.put("description", "完全相同的请求重试时复用原 ID，每个不同的操作使用新 ID。")
            }
            put(name, JSONObject().put("name", PREFIX + name).put("inputSchema", input)
                .put("description", descriptions.getValue(name) + if (name in longRunning) POLL_NOTE else ""))
        }
    }

    val definitions: List<JSONObject> = Collections.unmodifiableList(byName.values.toList())

    fun resolve(publicName: String): String? = publicName.takeIf { it.startsWith(PREFIX) }
        ?.removePrefix(PREFIX)?.takeIf(byName::containsKey)

    fun validationError(name: String, args: JSONObject): String? {
        val schema = byName[name]?.getJSONObject("inputSchema") ?: return "未知工具。"
        validate(args, schema, "arguments")?.let { return it }
        val operationId = args.optString(OPERATION_ID)
        if (name in AgentToolCatalog.executionTools && args.has(OPERATION_ID) &&
            (operationId.isBlank() || operationId.any { it.isISOControl() })) {
            return "operation_id 不能为空白或包含控制字符。"
        }
        val operation = args.optString("operation")
        val studioTool = args.optString("tool")
        val requiresOperationId = when (name) {
            "playback_tool" -> operation != "state"
            "taste_memory" -> operation in memoryWrites
            "studio_tool" -> studioTool in studioWrites
            else -> name in AgentToolCatalog.executionTools
        }
        if (requiresOperationId && operationId.isBlank()) return "写操作缺少 operation_id。"
        if (name == "taste_memory" && operation in memoryWrites) {
            val source = args.optString(USER_REQUEST)
            val evidence = args.optString("evidence")
            if (source.isBlank()) return "写入长期偏好时需要 user_request 原话。"
            if (evidence.isBlank() || !source.contains(evidence)) return "evidence 必须逐字摘自 user_request。"
        }
        val needsCreationId = studioTool == "open_project" && operationId.isBlank() &&
            args.optString("project_id").let { it.isBlank() || it == "null" }
        return (args.opt("arguments_json") as? String)?.let { validateJsonObject(it, "arguments_json", needsCreationId) }
    }

    private fun addMemorySourceSchema(properties: JSONObject) {
        properties.getJSONObject("source_sequence").put("enum", JSONArray().put(0))
            .put("description", "只支持 0，表示本次 user_request。")
        properties.getJSONObject("evidence").put("description", "逐字摘录本次 user_request 中表达长期偏好或要求忘记的原话。")
    }

    private fun addOperationIdSchema(name: String, input: JSONObject, properties: JSONObject) {
        properties.getJSONObject(OPERATION_ID)
            .put("description", "写操作必填。完全相同的请求重试时复用原 ID，每个不同的操作使用新 ID。最多 96 字符，且不得包含控制字符。")
            .put("minLength", 1).put("maxLength", MAX_OPERATION_ID_LENGTH).put("pattern", "\\S")
            .put("not", JSONObject().put("pattern", "[\\u0000-\\u001f\\u007f-\\u009f]"))
        when (name) {
            "playback_tool" -> {
                val operations = properties.getJSONObject("operation").getJSONArray("enum")
                val writes = (0 until operations.length()).map(operations::getString).filter { it != "state" }
                requireFor(input, "operation", writes, OPERATION_ID)
            }
            "taste_memory" -> requireFor(input, "operation", memoryWrites, USER_REQUEST, "evidence", OPERATION_ID)
            "studio_tool" -> requireFor(input, "tool", studioWrites, OPERATION_ID)
            else -> input.getJSONArray("required").put(OPERATION_ID)
        }
    }

    private fun requireFor(input: JSONObject, field: String, values: Collection<String>, vararg required: String) {
        input.put("if", JSONObject().put("properties", JSONObject().put(field,
            JSONObject().put("enum", JSONArray(values)))))
        input.put("then", JSONObject().put("required", JSONArray(required.toList())))
    }

    private fun prefixToolReferences(schema: JSONObject) {
        (schema.opt("description") as? String)?.let { description ->
            schema.put("description", toolReferences.replace(description) { PREFIX + it.value })
        }
        schema.optJSONObject("properties")?.let { fields ->
            for (key in fields.keys()) prefixToolReferences(fields.getJSONObject(key))
        }
        schema.optJSONObject("items")?.let(::prefixToolReferences)
    }

    private fun validate(value: Any?, schema: JSONObject, path: String): String? {
        val type = schema.optString("type")
        val matchesType = when (type) {
            "object" -> value is JSONObject
            "array" -> value is JSONArray
            "string" -> value is String
            "boolean" -> value is Boolean
            "integer" -> value is Number && isInteger(value)
            "number" -> value is Number && value.toDouble().isFinite()
            else -> true
        }
        if (!matchesType) return "$path 必须为 $type。"
        schema.optJSONArray("enum")?.let { choices ->
            if ((0 until choices.length()).none { enumMatches(value, choices.opt(it)) }) return "$path 的值不在允许范围内。"
        }
        return when (value) {
            is JSONObject -> validateObject(value, schema, path)
            is JSONArray -> {
                validateSize(value.length(), schema, "Items", path)?.let { return it }
                schema.optJSONObject("items")?.let { items ->
                    for (index in 0 until value.length()) {
                        validate(value.opt(index), items, "$path[$index]")?.let { return it }
                    }
                }
                null
            }
            is String -> validateSize(value.codePointCount(0, value.length), schema, "Length", path)
            is Number -> {
                val number = value.toDouble()
                if (number < schema.optDouble("minimum", Double.NEGATIVE_INFINITY) ||
                    number > schema.optDouble("maximum", Double.POSITIVE_INFINITY)) "$path 超出允许范围。" else null
            }
            else -> null
        }
    }

    private fun validateObject(value: JSONObject, schema: JSONObject, path: String): String? {
        schema.optJSONArray("required")?.let { required ->
            for (index in 0 until required.length()) {
                val field = required.getString(index)
                if (!value.has(field)) return "$path 缺少 $field。"
            }
        }
        val properties = schema.optJSONObject("properties")
        for (key in value.keys()) {
            val field = properties?.optJSONObject(key)
            if (field != null) {
                validate(value.opt(key), field, "$path.$key")?.let { return it }
            } else if (!schema.optBoolean("additionalProperties", true)) {
                return "$path 包含未知参数。"
            }
        }
        return null
    }

    private fun validateSize(size: Int, schema: JSONObject, suffix: String, path: String): String? =
        if (size < schema.optInt("min$suffix", 0) || size > schema.optInt("max$suffix", Int.MAX_VALUE)) {
            "$path 的长度超出允许范围。"
        } else null

    private fun isInteger(value: Number): Boolean {
        if (value is Int || value is Long) return true
        val number = value.toDouble()
        return number >= Long.MIN_VALUE.toDouble() && number < Long.MAX_VALUE.toDouble() && number % 1.0 == 0.0
    }

    private fun enumMatches(value: Any?, choice: Any?): Boolean =
        if (value is Number && choice is Number) value.toDouble() == choice.toDouble() else value == choice

    fun validateJsonObject(raw: String, label: String, needsCreationId: Boolean = false): String? {
        val invalidJson = "$label 必须是完整的 JSON 对象。"
        try {
            JsonReader(StringReader(raw)).use { reader ->
                if (reader.peek() != JsonToken.BEGIN_OBJECT) return invalidJson
                reader.beginObject()
                var depth = 1
                var createsProject = false
                // Traverse the encoded arguments without recursing through untrusted nesting.
                while (depth > 0) {
                    when (reader.peek()) {
                        JsonToken.BEGIN_OBJECT, JsonToken.BEGIN_ARRAY -> {
                            if (depth == MAX_ARGUMENTS_JSON_DEPTH) return "$label 嵌套过深。"
                            if (reader.peek() == JsonToken.BEGIN_OBJECT) reader.beginObject() else reader.beginArray()
                            depth++
                        }
                        JsonToken.END_OBJECT, JsonToken.END_ARRAY -> {
                            if (reader.peek() == JsonToken.END_OBJECT) reader.endObject() else reader.endArray()
                            depth--
                        }
                        JsonToken.NAME -> {
                            val key = reader.nextName()
                            if (needsCreationId && depth == 1 && key == "project_id") createsProject = true
                        }
                        JsonToken.END_DOCUMENT -> return invalidJson
                        else -> reader.skipValue()
                    }
                }
                if (reader.peek() != JsonToken.END_DOCUMENT) return invalidJson
                return if (createsProject) "新建制作工程缺少 operation_id。" else null
            }
        } catch (_: IOException) {
            return invalidJson
        } catch (_: IllegalStateException) {
            return invalidJson
        }
    }
}
