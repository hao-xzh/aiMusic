package app.pipo.nativeapp.data.agent.runtime

import app.pipo.nativeapp.data.MusicSearchException
import org.json.JSONArray
import org.json.JSONObject

internal object ToolObservation {
    fun complete(
        result: JSONObject,
        tool: String,
        objects: JSONObject = JSONObject(),
        reasonOverride: String? = null,
        exception: Throwable? = null,
    ): JSONObject {
        // Mixtape receipts already use status for the state of the saved workbench.
        val suppliedStatus = result.text("status")
        if (suppliedStatus != null && suppliedStatus !in OBSERVATION_STATUSES) {
            result.put("workbenchStatus", safeText(suppliedStatus, 72))
        }
        if (result.optBoolean("ok")) return result.put("status", suppliedStatus?.takeIf { it in OBSERVATION_STATUSES } ?: "success")
            .put("error_code", JSONObject.NULL)

        val suppliedFailure = result.optJSONObject("failure")
        val error = result.text("error")
        val code = sequenceOf(suppliedFailure?.text("code"), result.text("error_code"), result.text("reason"), error)
            .filterNotNull().firstOrNull(::isSafeCode)
            ?: if (error?.startsWith("unknown_tool:") == true) "unknown_tool"
            else if (result.has("type")) "action_execution_failed" else "tool_failure_unclassified"
        val guidance = if (code == "stem-edit-failed" && result.optString("editIssue") != "edited-stem-window") {
            guidance("audio-tool-failed")
        } else guidance(code)
        val details = ExternalFields().read(suppliedFailure?.optJSONObject("details")) as? JSONObject ?: JSONObject()
        if (!details.has("tool")) details.put("tool", tool)
        if (!details.has("objects")) details.put("objects", objects)
        if (exception != null) {
            details.put("exception_type", exceptionType(exception))
            details.put("diagnostic", exceptionDiagnostic(exception))
            val causes = generateSequence(exception.cause) { it.cause }
                .takeWhile { it !== exception }.take(2).map {
                    JSONObject().put("exception_type", exceptionType(it)).put("diagnostic", exceptionDiagnostic(it))
                }.toList()
            if (causes.isNotEmpty()) details.put("causes", JSONArray(causes))
        }
        for (key in listOf("provider", "editIssue", "method", "takeId", "trackTotal", "trackCount", "queueTotal", "acceptedByPlayer", "actuallyStarted")) {
            val value = result.opt(key)
            if (value is String && CODE.matches(value) || value is Boolean || value is Number) details.put(key, value)
        }
        for (key in listOf("validation", "warnings", "rejected_tracks", "pending_actions", "pendingTrackKeys")) {
            result.optJSONArray(key)?.let { values ->
                details.put(key, JSONArray((0 until minOf(values.length(), 8)).map { safeText(values.optString(it), 120) }))
            }
        }
        result.optJSONObject("validationDetails")?.let { details.put("queue", it) }
        for (key in listOf("recovery", "bridgeStartOffsetRangeMs", "actualWindow")) {
            result.optJSONObject(key)?.let { details.put(key, it) }
        }
        val stage = suppliedFailure?.text("stage")?.takeIf(::isSafeCode) ?: result.text("stage")?.takeIf(::isSafeCode)
            ?: if (code == "queue_validation_failed" && result.has("type")) "player_validation" else guidance.stage
        result.optJSONArray("affectedTracks")?.let { details.put("affectedTracks", it) }
        val executorReason = result.text("message").takeIf { result.has("type") && code != "playback_selection_changed" }
        val reason = safeText(suppliedFailure?.text("reason") ?: reasonOverride ?: executorReason ?: guidance.reason, 200)
            .ifBlank { guidance.reason }
        val instruction = when {
            code == "action_execution_failed" -> actionRepair(tool)
            code == "queue_validation_failed" && result.has("type") ->
                "读取 warnings 中的播放器校验项，按原约束修正被拒绝的曲序后再提交。无法核实缺项时说明具体原因。"
            else -> guidance.repair
        }
        val suppliedRepair = result.text("repairHint")
            ?: result.text("message").takeUnless { result.has("type") || code == "tool_failure_unclassified" }
        val repair = buildList {
            add(instruction)
            suppliedRepair?.let { add(safeText(it, 600)) }
            val missing = details.optJSONObject("queue")?.optJSONArray("missingRequirements")
            val stages = missing?.let { rows -> (0 until rows.length()).map { rows.optJSONObject(it)?.optString("matchStage") } }.orEmpty()
            if (stages.any { it in setOf("title_not_found", "artist_mismatch", "version_mismatch") }) {
                add("按缺项 title 和 artist 精确检索，仅替换不匹配的候选；指定版本时保留完整版本标签。")
            }
            if ("position_mismatch" in stages) add("对应歌曲已在候选中，只调整该曲目到用户指定位置。")
        }.filter(String::isNotBlank).distinct()
        val suppliedRepairActions = ExternalFields().read(suppliedFailure?.optJSONArray("repair_actions")) as? JSONArray
        val retryable = suppliedFailure?.opt("retryable") as? Boolean ?: guidance.retryable
        val status = suppliedStatus?.takeIf { it in OBSERVATION_STATUSES && it != "success" } ?: guidance.status
        return result.put("ok", false).put("status", status).put("error_code", code)
            .put("failure", JSONObject()
                .put("code", code).put("stage", stage).put("reason", reason)
                .put("details", details).put("retryable", retryable)
                .put("unchanged_retry_allowed", false)
                .put("repair_actions", suppliedRepairActions ?: JSONArray(repair)))
    }

    fun safeText(value: String, maxChars: Int): String =
        AgentContextBuilder.sanitizeData(value, maxOf(maxChars, 1200))
            .replace(SENSITIVE_LOCATOR, "[redacted]")
            .replace(SENSITIVE_HEADER, "[redacted]")
            .replace(SENSITIVE_VALUE, "[redacted]")
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .take(maxChars)

    private fun isSafeCode(code: String): Boolean =
        CODE.matches(code) && safeText(code, 72) == code

    private fun exceptionType(error: Throwable): String =
        error::class.java.simpleName.take(80).ifBlank { "Exception" }

    private fun exceptionDiagnostic(error: Throwable): String {
        val firstLine = error.message.orEmpty().lineSequence().firstOrNull(String::isNotBlank).orEmpty()
        if (error is MusicSearchException && firstLine == "music_search_unavailable") {
            return "在线音乐搜索失败，详见可用的底层原因。"
                .takeIf { error.cause != null } ?: "在线音乐搜索失败，底层原因未知。"
        }
        val payload = RESPONSE_PAYLOAD.find(firstLine)
        val diagnostic = safeText(if (payload == null) firstLine else firstLine.substring(0, payload.range.first), 180)
        return diagnostic.takeIf { it.isNotBlank() && it != "[redacted]" } ?: "异常未提供可用说明，具体原因未知。"
    }

    private class ExternalFields {
        private var remaining = 64

        fun read(value: Any?, depth: Int = 0): Any? {
            if (remaining-- <= 0 || depth > 4 || value == null) return null
            return when (value) {
                JSONObject.NULL -> JSONObject.NULL
                is JSONObject -> JSONObject().apply {
                    for (key in value.keys().asSequence().take(12)) {
                        val safeKey = safeText(key, 72)
                        if (safeKey.isBlank() || safeKey != key || has(safeKey)) continue
                        val normalized = safeKey.lowercase().filter(Char::isLetterOrDigit)
                        if (normalized in SECRET_KEYS || SECRET_SUFFIXES.any(normalized::endsWith)) continue
                        read(value.opt(key), depth + 1)?.let { put(safeKey, it) }
                    }
                }
                is JSONArray -> JSONArray().apply {
                    for (index in 0 until minOf(value.length(), 10)) read(value.opt(index), depth + 1)?.let { put(it) }
                }
                is String -> safeText(value, 220)
                is Boolean, is Number -> value
                else -> null
            }
        }
    }

    private fun JSONObject.text(key: String): String? =
        optString(key).takeIf { it.isNotBlank() && it != "null" }

    private data class Guidance(
        val stage: String,
        val reason: String,
        val repair: String,
        val status: String = "failed",
        val retryable: Boolean = false,
    )

    private fun adjust(stage: String, reason: String, repair: String) =
        Guidance(stage, reason, repair, status = "needs_adjustment", retryable = true)

    private fun noResult(stage: String, reason: String, repair: String) =
        Guidance(stage, reason, repair, status = "no_result", retryable = true)

    private fun actionRepair(tool: String): String = when (tool) {
        "skip_current" -> "先确认当前歌曲是否已经变化，避免重复切歌。若状态仍无法确认，说明结果未确认。"
        "like_current", "like_track" -> "核对目标曲目、当前账号和收藏回执。已经写入的目的地不要重复修改，无法确认时说明具体失败项。"
        "modify_playlist_current", "create_playlist_from_tracks" ->
            "用 list_playlists 核对平台、歌单及写入回执。若存在部分结果，保留已经写入的部分，仅处理未完成项。"
        else -> "核对实际播放回执和当前队列，确认具体阻塞前不要再次执行；无法确认时用 final_response 说明。"
    }

    private fun guidance(code: String): Guidance = when (code) {
        "arguments_json_malformed" -> adjust("arguments", "工具参数不是完整的 JSON。", "保留全部约束，用完整的 JSON 对象重新提交，缩短说明文字。")
        "unknown_tool" -> adjust("dispatch", "工具名称未注册。", "只从本轮提供的工具定义中选择。")
        "transport_control_not_available" -> Guidance("authorization", "AI 工具没有暂停或继续当前歌曲的控制能力。", "提示使用播放器控件，保留当前队列。")
        "action_id_tool_mismatch" -> adjust("arguments", "动作编号与计划中的工具不一致。", "使用 plan_actions 中相同工具的 action_id。")
        "missing_actions", "invalid_action_count", "invalid_action" ->
            adjust("planning", "动作计划缺失或含无效动作。", "提交 1–12 项已授权动作，确保每项有唯一 id、对应工具及简要说明。")
        "cannot_drop_or_replace_planned_actions" -> adjust("planning", "新计划改写或遗漏了已登记动作。", "保留原动作编号和工具，只补充遗漏项。")
        "blank_query" -> adjust("arguments", "歌曲搜索词为空。", "使用具体歌名和艺人名，有指定版本时保留版本标签。")
        "no_search_results" -> noResult("search", "这次搜索没有返回候选。", "调整搜索词或使用其他已授权曲库，保持歌手、作品和版本约束。")
        "music_search_unavailable" -> Guidance("search", "这次音乐搜索未完成。", "依据具体失败原因选择可用来源或保留已有候选；前提变化后可再尝试，不能把一次失败当作曲库为空。")
        "music_provider_auth_required", "music_provider_stale_session" -> Guidance("provider", "目标音乐平台需要有效的登录状态。", "提示用户登录或刷新对应平台的账号状态，保留已确认的操作。")
        "music_provider_network", "music_provider_rate_limited" -> Guidance("provider", "目标音乐平台连接中断或限制了请求。", "保留已取得的结果；等网络或平台恢复后再尝试未完成的部分。")
        "music_provider_unsupported", "music_provider_unconfigured" -> Guidance("provider", "目标音乐平台不可用或不支持当前操作。", "说明平台限制；仅在用户已授权其他平台时使用对应来源。")
        "music_provider_remote" -> Guidance("provider", "音乐平台没有返回可用结果，具体原因未确认。", "核对目标和已有回执，无法确认时说明该平台的结果未返回。")
        "web_search_provider_unavailable" -> Guidance("provider", "当前模型服务未开放联网搜索。", "使用曲库或已有来源；明确说明无法联网验证的内容。")
        "web_search_model_request_failed" -> Guidance("provider", "启用联网的模型请求未能完成，未取得具体搜索调用结果。", "使用曲库或已有来源，并说明哪些内容仍未联网核实。")
        "web_search_call_failed" -> Guidance("provider", "本轮部分或全部联网请求失败，服务未提供更细的原因。", "保留已取得的来源，仅引用已核实内容；对需要联网的缺项明确说明。")
        "no_visible_playlists" -> noResult("lookup", "目前没有读到可用的歌单。", "核对已登录的平台和歌单是否可见，再使用该平台的歌单 ID。")
        "playlist_empty_or_not_found" -> noResult("lookup", "此歌单没有返回曲目，当前无法区分歌单为空或不可读取。", "用 list_playlists 核对平台和准确歌单 ID，再读取；仍不可用时说明。")
        "empty_draft_queue" -> noResult("selection", "草稿没有选出可提交的歌曲。", "查看 validationDetails，仅检索缺少的曲目，保留原有约束；没有新证据时说明缺口。")
        "queue_validation_failed", "recommendation_selection_mismatch" -> adjust("validation", "队列未满足本轮约束。", "按 validationDetails 或 rejected_tracks 修正具体缺项。保留已匹配且仍符合其他硬约束的曲目，修正后再校验。")
        "duplicate_tracks" -> adjust("validation", "曲序存在重复或尚未辨明的版本。", "核对重复项的录音和版本，保留符合约束的曲目，替换重复候选后重新校验。")
        "empty_track_keys", "empty_tracks", "unknown_track_key" ->
            adjust("arguments", "没有有效的曲目引用。", "从本轮搜索、歌单或工作台结果取真实 key，再提交完整的所需曲序。")
        "unknown_draft_id" -> adjust("arguments", "草稿编号在本轮不存在。", "使用本轮 draft_queue 返回的 draftId 或有效曲目 key。")
        "commit_not_allowed" -> adjust("authorization", "当前操作与本轮已完成的队列动作冲突。", "按回执核对已执行的操作，保留当前队列和已插播的歌曲。")
        "exact_track_requires_single_track" -> adjust("validation", "单曲点播只允许提交一个目标。", "核对歌手和指定版本，只提交一个匹配的 key。")
        "insufficient_group_tracks" -> noResult("validation", "当前候选数量不足以完成整组请求。", "只补找仍缺少的曲目，保留原有曲目与硬约束。")
        "closer_requires_ordered_queue" -> adjust("validation", "插播保留旧队列，无法保证指定歌曲排在最后。", "提交完整的后续曲序，设置 closer 并关闭续播，保留当前正在播放的歌曲。")
        "missing_intent_mode", "missing_music_selection_signal", "invalid_catalog_constraint", "weak_catalog_alias",
        "missing_catalog_constraint", "missing_exact_track", "missing_artist_focus", "conflicting_catalog_mode",
        "missing_playlist", "missing_open_recommendation_signal", "missing_context_reference" ->
            adjust("arguments", "选歌意图或其必要的结构化条件不完整。", "按本次工具说明补齐该意图对应字段，保留用户明确的目标与约束。")
        "playback_selection_changed" -> Guidance("player", "用户已手动换歌，原播放请求已失效。", "保留当前播放，等用户再次明确要求。")
        "player_rejected" -> Guidance("player", "播放器拒绝了队列，回执没有确认已播放。", "先确认播放器与队列状态，检查 warnings 中的校验信息，再决定是否能继续。")
        "dj_set_empty" -> noResult("selection", "DJ 没有选到可播放的歌曲。", "保留原有设置，使用仍符合本轮条件的新候选，或向用户说明候选不足。")
        "no_pending_favorite", "favorite_retry_superseded" ->
            Guidance("authorization", "上次收藏的重试记录不存在或已变化。", "请用户明确歌曲、账号和收藏方向。")
        "playlist_create_missing_name", "playlist_create_missing_tracks" ->
            adjust("arguments", "创建歌单缺少名称或真实曲目。", "按完整对话补齐名称，并从当前曲、搜索结果或既有选择补齐曲目；无需额外授权。")
        "no_previous_workbench", "no_conversation_workbench", "workbench-not-found", "open_workbench_first", "wrong_workbench" ->
            adjust("workbench", "当前操作没有匹配的 Mixtape 工作台。", "使用本对话对应的工作台；当前任务需要且尚无工作台时可直接新建，无需额外授权。")
        "workbench_not_saved", "workbench-read-failed", "take-not-saved" ->
            Guidance("workbench", "没有确认工作台或试混记录已保存并可读取。", "读取工作台实际记录，只使用已保存的 take；无可用记录时说明保存失败。")
        "already-published", "mix-publish-conflict" ->
            Guidance("workbench", "工作台状态已变化，不能确认这次发布。", "读取工作台确认现有成品和曲序，避免重复发布。")
        "invalid_mix_goals", "invalid-mix-order", "same-track" ->
            adjust("validation", "混音目标或曲序不符合工作台约束。", "确认目标、各首曲目及相邻关系，使用本轮真实 key 和对应的 take。")
        "mix_order_takes_rejected" ->
            adjust("validation", "指定的融合版本中有未通过曲序校验的段落。", "查看 skipped 的曲对和原因，保留已通过的 take，仅修正对应位置。")
        "mixtape_not_found" -> noResult("lookup", "没有找到对应的 Mixtape 质量记录。", "读取当前对话的工作台或已保存的成品，只有实际记录支持的指标才可引用。")
        "bridge-too-long", "bridge-starts-too-early", "bridge-ends-too-late" ->
            adjust("bridge-preflight", "旋律桥段超出可用时间窗。", "按 recovery 和 bridgeStartOffsetRangeMs 修改音符长度、起点或合法重叠范围，再试新的方案。")
        "edited-stem-window", "stem-window", "stem-layers-unavailable", "stem-edit-failed" ->
            adjust("render", "这次所选分轨或编辑效果未覆盖可用混合区间。", "依据 editIssue 和音频窗口调整范围，或切换有可用分轨的处理手法。")
        "trim_not_allowed", "cut-outside-source-or-trim-policy", "invalid-render-window", "invalid_mix_edit" ->
            adjust("validation", "出入点或处理参数超出音源和裁剪约束。", "用 analyze_mixtape_pair 核对窗口并修改坐标，保持禁止裁剪的要求。")
        "mix-track-count-mismatch", "mix-required-tracks-missing", "mix-required-order-mismatch" ->
            adjust("validation", "曲数、指定曲目或指定顺序与制作要求不符，草稿仍保留。", "按原要求修正曲序，只替换允许自由选择的曲目，并复用仍相邻的成功接缝。")
        "mix-transitions-incomplete" ->
            adjust("render", "仍有必需的接缝没有通过试混，草稿尚未发布。", "保留 selectedTakes，按 skipped 找出缺口。自由选歌时筛选备选并只重做受影响的段；指定曲目则换窗口或手法。")
        "mix-window-rejected" -> adjust("analysis", "指定窗口未通过当前手法的制作条件。", "读取 windowPreflight.rejections，按节拍、人声或裁剪限制调整该窗口、手法或可自由选择的曲对。")
        "no-window-suggestion", "rhythm-window-unavailable", "vocal-window-unavailable", "rendered-vocal-window" ->
            noResult("analysis", "当前曲对的窗口未通过此手法的检查。", "依据 recovery 的实测原因换窗口或手法；自由选歌时可换相邻顺序或换入已筛的备选，保留用户指定的歌。")
        "tempo-ratio" -> adjust("render", "试听渲染使用了此手法不允许的变速。", "使用无需全曲变速的窗口或手法，保留原曲约束。")
        "beat-phase-unconfirmed" -> adjust("render", "实际试听的拍点对齐未通过检查。", "使用可靠拍点重新选择窗口，或选择不要求节奏锁定的手法。")
        "limiter" -> adjust("render", "混合音量触发了过量限幅。", "修改重叠窗口或层级，重新核对输出响度。")
        "quiet-cut", "audible-overlap", "dense-harmony" ->
            adjust("render", "试听的切点音量、实际重叠或声部叠加未通过检查。", "按 reason 和实际渲染窗口调整切点、重叠或分轨，重新核对这段融合。")
        "unresolved-outgoing-version", "unresolved-incoming-version", "audio-version-changed" ->
            adjust("audio_source", "未确认指定曲对的录音版本，或加载后版本已变化。", "重新解析原歌手和录音版本，用已确认的曲目 key 再分析。")
        "network-unavailable" -> noResult("network", "本次未取得所需网络连接。", "保留已有结果，检查网络或使用本地已完整缓存的音源。")
        "full-source-not-resolved", "full_audio_unavailable" -> noResult("audio_source", "当前未解析到确定版本的完整音源。", "按 sourceSide 和 trackId 定位曲目；自由选歌时换入已筛出的备选，点名曲目保留原录音要求。")
        "audio-prefetch-failed" -> noResult("audio_source", "确定版本的音频未能完整下载。", "已有的其它曲目可以保留。核对网络；自由选歌可优先换入本地完整缓存的备选。")
        "local-source-unreadable", "local-source-read-timeout" -> noResult("audio_source", "已选缓存的音频未能完整读出。", "保留工程并核对当前版本的缓存；自由选歌时可选择其它已验证完整的音源。")
        "audio-structure-unavailable" -> noResult("analysis", "没有取得该曲可用于定位接缝的结构分析。", "核对具体版本的分析结果，或换入条件相符、可分析的备选；不凭曲名推测切点。")
        "outgoing-audio-unavailable", "incoming-audio-unavailable" -> noResult("audio_source", "该侧的音源或结构数据未就绪。", "先用候选检查区分来源是否已确定；自由选歌时可换入其它符合要求的曲目。")
        "batch-inspection-timeout", "batch-inspection-failed" -> noResult("analysis", "音频批次中仍有曲目未完成分析。", "保留成功的 results；只处理 pendingTrackKeys 或有新音源证据的失败项。")
        "audio-tool-timeout" -> noResult("audio", "音频处理超时。", "保留已有结果，缩小单次分析范围，或说明未完成的曲目。")
        "stem-model-unavailable", "stem-directory-unavailable", "stem-separation-failed", "dry-run-unavailable",
        "bridge-render-failed", "mixtape_audio_failed", "audio-tool-failed" ->
            Guidance("audio", "本次音频步骤没有生成所需的可用产物。", "读取 stage 和已有试混结果，使用已验证的窗口或成品；缺失分轨或渲染时说明影响。")
        "mixtape_receipt_not_acknowledged", "unverified_mixtape_claim", "unverified_success_claim",
        "incomplete_plan", "missing_response_text" ->
            adjust("response", "最终答复缺少必要说明，或与真实执行回执不一致。", "依据回执写明完成项、未完成项和具体原因，列出未完成动作编号。")
        "turn_execution_stopped" -> Guidance("execution", "本轮执行已停止。", "保留真实结果与失败原因，按当前状态收尾。")
        "operation_rejected" -> Guidance("execution", "目标操作被拒绝。", "根据原因确认目标、前提与现有回执；确认条件变化前保持当前状态。")
        "tool_exception" -> Guidance("execution", "工具执行中发生异常，未取得可核实的结果。", "核对已有回执及对象状态；无法确认时说明工具未完成，避免重复执行。")
        else -> Guidance("execution", "工具没有确认操作成功，未提供可归类的失败原因。", "核对回执及对象状态。没有新证据时用 final_response 说明未完成。")
    }

    private val CODE = Regex("[a-z][a-z0-9_-]{0,71}")
    private val OBSERVATION_STATUSES = setOf("success", "observed", "applied", "accepted", "partial", "unknown", "cancelled", "needs_adjustment", "failed", "no_result")
    private val SECRET_KEYS = setOf("authorization", "proxyauthorization", "cookie", "setcookie", "credentials",
        "signature", "requestsignature", "oauthsignature", "xamzsignature")
    private val SECRET_SUFFIXES = listOf("apikey", "token", "password", "secret", "url", "uri")
    private val SENSITIVE_LOCATOR = Regex("""(?i)(?:[a-z][a-z0-9+.-]*://[^\s"'<>]+|\bfile:/[^\s"'<>]+|\bwww\.[^\s"'<>]+|\b[a-z0-9-]+(?:\.[a-z0-9-]+)+\b(?::\d{1,5})?/[^\s"'<>]+|(?:^|(?<=[\s=:"'（(]))(?:[a-z]:[\\/]|/|~/)[^\s,，。'"）)]+)""")
    private val SENSITIVE_HEADER = Regex("""(?i)\b(?:(?:proxy[-_])?authorization|(?:set[-_])?cookie)["']?\s*[:=]\s*(?:"[^"]*"|'[^']*'|[^\r\n}]+)""")
    private val SENSITIVE_VALUE = Regex(
        """(?i)\b(?:bearer|basic)\s+[a-z0-9._~+\/=-]+|\b(?:sk-|gh[pousr]_)[a-z0-9_-]{8,}|\beyJ[a-z0-9_-]+\.[a-z0-9_-]+\.[a-z0-9_-]+|\b(?:[a-z0-9_-]*(?:api[_ -]?key|token|password|secret|signature)|(?:proxy[-_])?authorization|(?:set[-_])?cookie)["']?\s*[:=]\s*(?:"[^"]*"|'[^']*'|[^\s,;}]+)""",
    )
    private val RESPONSE_PAYLOAD = Regex("""(?:^\s*[\[{<]|(?:[:=]\s*|\s+)(?:\{\s*["}]|<\s*(?:!doctype|html|\?xml))|(?:response\s+body|响应体|返回体)\s*[:：=])""", RegexOption.IGNORE_CASE)
}
