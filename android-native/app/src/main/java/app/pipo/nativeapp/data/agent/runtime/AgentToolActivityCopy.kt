package app.pipo.nativeapp.data.agent.runtime

import org.json.JSONObject

/** Display copy only. Tool arguments, execution decisions and receipts remain unchanged. */
internal object AgentToolActivityCopy {
    private val titles = mapOf(
        "taste_memory" to "了解你的音乐品味",
        "playback_tool" to "看看播放器现在的状态",
        "search_tracks" to "为你找歌",
        "select_tracks" to "挑选合适的歌曲",
        "draft_queue" to "挑选合适的歌曲",
        "commit_queue" to "安排接下来播放的歌",
        "list_playlists" to "看看你的歌单",
        "get_playlist_tracks" to "看看歌单里的歌",
        "skip_current" to "切到下一首",
        "like_current" to "收藏这首歌",
        "like_track" to "收藏歌曲",
        "retry_favorite" to "重新尝试上次的收藏",
        "modify_playlist_current" to "整理歌单里的这首歌",
        "create_playlist_from_tracks" to "把选好的歌整理成歌单",
        "open_mixtape_workbench" to "准备这次的混音",
        "get_mixtape_workbench" to "看看之前的混音版本",
        "check_mixtape_order" to "检查歌曲顺序和衔接",
        "publish_mixtape_workbench" to "整理可播放的混音歌单",
        "inspect_mixtape_audio" to "分析歌曲的节奏和结构",
        "analyze_mixtape_pair" to "看看这两首歌怎么接起来",
        "try_mixtape_transition" to "试做这两首歌的衔接",
        "get_mixtape_quality" to "看看混音的制作记录和测量结果",
        "get_studio_capabilities" to "看看现在有哪些制作工具可用",
        "get_execution_context" to "接着查看这次任务的记录",
        "get_tool_result" to "补看本次工具结果的指定部分",
        "plan_actions" to "理清这次要做的事",
        "prepare_mixtape_audio" to "准备歌曲的完整音频",
        "deliver_studio_mixtape" to "把这版音频准备好",
        "play_studio_mixtape" to "播放这版音频",
        "refresh_studio_mixtape_metadata" to "补齐这版音频的封面和歌词",
        "analyze_online_media" to "读取并分析这段网络音轨",
        "studio_tool" to "处理这版音频",
        "web_search" to "查找相关资料",
        "model_request" to "等待模型回复",
        "context_compaction" to "整理对话，保留这次的进度",
        "check_duplicate_tracks" to "检查有没有重复的歌曲",
        "final_response" to "整理回复",
    )

    private val memoryTitles = mapOf(
        "search" to "了解你的音乐品味",
        "remember" to "记下你的音乐偏好",
        "forget" to "移除你指定的音乐偏好",
    )

    private val playbackTitles = mapOf(
        "state" to "看看播放器现在的状态",
        "insert" to "把选好的歌排到指定位置",
        "append" to "把选好的歌加到队尾",
        "replace" to "调整接下来播放的歌",
        "remove" to "移除队列中指定的歌",
        "move" to "调整歌曲在队列里的位置",
        "play" to "开始播放",
        "pause" to "暂停播放",
        "seek" to "调整播放进度",
        "set_mode" to "调整播放模式",
        "next" to "切到下一首",
        "previous" to "切到上一首",
    )

    private val queueTitles = mapOf(
        "replace_queue" to "调整接下来播放的歌",
        "play_now" to "准备播放选好的歌",
        "insert_next" to "把选好的歌安排在下一首",
    )

    private val selectionTitles = mapOf(
        "replace_queue" to "挑选接下来要播的歌",
        "play_now" to "挑选现在要播的歌",
        "insert_next" to "挑选下一首要播的歌",
    )

    private val studioTitles = mapOf(
        "get_studio_capabilities" to "看看现在有哪些制作工具可用",
        "list_projects" to "看看已有的歌曲工程",
        "open_project" to "打开歌曲工程",
        "read_project" to "看看歌曲工程的当前版本",
        "apply_project_ops" to "保存这次的工程调整",
        "undo_project_ops" to "撤回上一次的工程调整",
        "redo_project_ops" to "恢复上一次撤回的工程调整",
        "get_job" to "看看这一步制作的进度",
        "list_jobs" to "看看各项制作的进度",
        "cancel_job" to "停止指定的制作任务",
        "retry_job" to "重新尝试这一步制作",
        "apply_job_result" to "把这一步的制作结果放回工程",
        "analyze_audio" to "测量音频的节奏和结构",
        "correct_analysis" to "修正音频分析中的标记",
        "render_song" to "生成这一版完整音频",
        "render_preview" to "生成这一版试听片段",
        "set_fx_chain" to "调整音轨效果",
        "write_automation" to "调整随时间变化的音轨参数",
        "set_routing" to "调整音轨之间的连接",
        "freeze_track" to "把音轨生成可复用的音频",
        "arrange_stem_handoff" to "编排各声部的交接与音量曲线",
        "edit_stems" to "调整分离出的音轨",
        "detect_slices" to "寻找音频里的切分位置",
        "edit_audio_clips" to "调整音频片段",
        "repair_audio" to "处理音频中的信号问题",
        "stretch_pitch" to "调整音频的速度和音高",
        "compare_versions" to "比较这几版音频的测量结果",
        "archive_project" to "归档这版歌曲工程",
        "restore_project" to "恢复指定的歌曲工程",
        "export_deliverables" to "导出这版音频文件",
        "import_audio" to "把音频素材放进工程",
        "get_waveform" to "读取音频波形",
        "search_assets" to "查找工程里的素材",
        "tag_assets" to "整理素材的标签",
        "preview_asset" to "准备素材的试听片段",
        "remove_assets" to "移除指定的素材",
        "measure_audio" to "测量音频的响度和峰值",
        "normalize_master" to "调整成品音频的响度",
        "analyze_render_audio" to "检查成品音频的测量结果",
        "list_models" to "看看有哪些音频处理模型可用",
        "separate_stems" to "分离歌曲的人声和伴奏",
    )

    fun title(name: String, text: String = ""): String {
        val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() }?.let(::normalized)
        val concreteTitles = (studioTitles.values + listOfNotNull(titles[name])).distinct()
        concreteTitles.firstOrNull { firstLine?.startsWith(normalized("正在$it：")) == true }?.let {
            return firstLine.orEmpty().removePrefix("正在")
        }
        // These are exact copies generated from actual tool operations, never an intent guess.
        val alternatives = when (name) {
            "taste_memory" -> memoryTitles.values
            "playback_tool" -> playbackTitles.values
            "commit_queue" -> queueTitles.values
            "select_tracks", "draft_queue" -> selectionTitles.values
            "studio_tool" -> studioTitles.values
            "like_current", "like_track" -> listOf("取消收藏这首歌")
            "modify_playlist_current" -> listOf("把这首歌加入歌单", "把这首歌移出歌单")
            "open_mixtape_workbench" -> listOf("接着查看上次的混音记录")
            else -> emptyList()
        }
        alternatives.firstOrNull { firstLine == normalized("正在$it") }?.let { return it }
        return titles[name] ?: studioTitles[name]
            ?: name.takeIf { it.any { char -> char in '\u4e00'..'\u9fff' } }
            ?: "处理你的请求"
    }

    fun activity(name: String, arguments: JSONObject): String {
        val action = when (name) {
            "taste_memory" -> memoryTitles[arguments.optString("operation")] ?: titles.getValue(name)
            "playback_tool" -> playbackTitles[arguments.optString("operation")] ?: titles.getValue(name)
            "commit_queue" -> queueTitles[arguments.optString("operation")] ?: titles.getValue(name)
            "select_tracks", "draft_queue" -> selectionTitles[arguments.optString("operation")] ?: titles.getValue(name)
            "studio_tool" -> studioTitles[arguments.optString("tool")] ?: titles.getValue(name)
            "like_current", "like_track" -> if (arguments.optBoolean("like", true)) titles.getValue(name) else "取消收藏这首歌"
            "modify_playlist_current" -> if (arguments.optBoolean("add", true)) "把这首歌加入歌单" else "把这首歌移出歌单"
            "open_mixtape_workbench" -> if (arguments.optBoolean("resume_previous")) "接着查看上次的混音记录" else titles.getValue(name)
            else -> titles[name] ?: studioTitles[name] ?: "处理你的请求"
        }
        val query = if (name == "search_tracks") ToolObservation.safeText(arguments.optString("query"), 96) else ""
        return "正在$action" + if (query.isNotBlank()) "：$query" else ""
    }

    fun detail(name: String, text: String, state: String?): String {
        val duplicateTitle = title(name, text)
        val generatedActivities = when (name) {
            "taste_memory" -> memoryTitles.values
            "playback_tool" -> playbackTitles.values
            "commit_queue" -> queueTitles.values
            "select_tracks", "draft_queue" -> selectionTitles.values
            "studio_tool" -> studioTitles.values
            else -> listOfNotNull(titles[name], studioTitles[name], duplicateTitle)
        }.plus(duplicateTitle).map { normalized("正在$it") }.toSet()
        val emptyCopies = setOf("调用音乐工具", "执行操作") + oldActivities[name].orEmpty()
        return text.lineSequence().map(::withoutContinuationCopy).filterNot { line ->
            val value = normalized(line)
            value in generatedActivities || value in emptyCopies ||
                (state !in setOf("failed", "needs_adjustment", "no_result", "not_used") && value == normalized(duplicateTitle))
        }.joinToString("\n")
    }

    // Clean exact generated suffixes in previously saved tool rows without rewriting receipts.
    private fun withoutContinuationCopy(line: String): String {
        val text = line.trimEnd()
        val suffix = listOf(
            "，完成后 AI 会自动继续。", "，完成后AI会自动继续。",
            "，AI 将继续处理这次请求。", "，保留进度后会自动继续。",
            "，继续执行原任务。", "，正在接着完成原任务。", "，继续处理其余工作。",
        ).firstOrNull { text.endsWith(it) }
        return if (suffix != null) text.removeSuffix(suffix) + "。"
        else text.removeSuffix("继续处理任务。")
    }

    // Exact historical placeholders only. Results, errors, arguments and measured data pass through.
    private val oldActivities = mapOf(
        "taste_memory" to setOf("处理音乐偏好"),
        "draft_queue" to setOf("起草队列"),
        "commit_queue" to setOf("提交播放队列"),
        "list_playlists" to setOf("读取歌单列表"),
        "get_playlist_tracks" to setOf("读取歌单曲目"),
        "get_studio_capabilities" to setOf("检查当前制作工具的可用能力"),
        "get_tool_result" to setOf("按需读取已保存的工具结果"),
        "analyze_online_media" to setOf("读取网络音视频并分析实际音轨"),
        "prepare_mixtape_audio" to setOf("准备歌曲音频素材"),
        "deliver_studio_mixtape" to setOf("把音频版本交付到聊天"),
        "play_studio_mixtape" to setOf("播放这版 Mixtape"),
        "studio_tool" to setOf("查看制作作业进度", "读取歌曲工程", "保存工程修改", "处理歌曲制作请求"),
        "open_mixtape_workbench" to setOf("读取上一次的编辑记录", "打开 Mixtape 工作台"),
        "get_mixtape_workbench" to setOf("查看已试过的融合版本"),
        "inspect_mixtape_audio" to setOf("分析音频"),
        "analyze_mixtape_pair" to setOf("比较两首歌的可用片段"),
        "try_mixtape_transition" to setOf("分轨试混"),
        "check_mixtape_order" to setOf("检查曲序和所选融合版本"),
        "publish_mixtape_workbench" to setOf("生成可播放歌单"),
    )

    private fun normalized(text: String): String = text.trim().trimEnd('。', '.', '…')
}
