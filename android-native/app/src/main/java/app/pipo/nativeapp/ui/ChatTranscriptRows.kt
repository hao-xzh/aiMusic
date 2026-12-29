package app.pipo.nativeapp.ui

import app.pipo.nativeapp.data.agent.runtime.AgentToolActivityCopy

internal sealed interface ChatTranscriptRow {
    val key: String
    val visible: Boolean get() = true

    data class Message(
        override val key: String, val message: PetMessage,
        override val visible: Boolean = true,
    ) : ChatTranscriptRow

    data class WorkLog(
        override val key: String,
        val taskId: String,
        val elapsedMillis: Long?,
        val expanded: Boolean,
    ) : ChatTranscriptRow

    data class Operation(
        override val key: String,
        val steps: List<PetMessage>,
        val active: Boolean,
        override val visible: Boolean = true,
    ) : ChatTranscriptRow
}

/** Keep user turns in place; completed work can be revealed in its original chronology. */
internal fun chatTranscriptRows(
    messages: List<PetMessage>,
    expandedWorkLogs: Set<String> = emptySet(),
    taskDurations: Map<String, Long> = emptyMap(),
): List<ChatTranscriptRow> {
    val finalPositions = messages.withIndex().filter { it.value.isFinalReply && it.value.taskId != null }
        .groupBy { requireNotNull(it.value.taskId) }.mapValues { (_, entries) -> entries.first().index }
    val workMessages = messages.withIndex().filter { (index, message) ->
        val finalPosition = message.taskId?.let(finalPositions::get)
        finalPosition != null && index < finalPosition && !message.fromUser && !message.isLegacyReplyPlaceholder &&
            message.card == null && !message.isFinalReply && (message.text.isNotBlank() || message.toolName != null)
    }.groupBy { requireNotNull(it.value.taskId) }
    val workPositions = workMessages.values.flatten().mapTo(mutableSetOf()) { it.index }
    val rows = mutableListOf<ChatTranscriptRow>()
    var index = 0
    while (index < messages.size) {
        val first = messages[index]
        if (first.isLegacyReplyPlaceholder) {
            index++
            continue
        }
        val taskId = first.taskId
        val work = taskId?.let(workMessages::get).orEmpty()
        if (work.isNotEmpty() && work.first().index == index) {
            rows += ChatTranscriptRow.WorkLog(
                key = "worklog:$taskId:${chatMessageKey(work.first().value, work.first().index)}",
                taskId = requireNotNull(taskId),
                elapsedMillis = taskDurations[taskId] ?: chatTaskElapsedMillis(messages, taskId),
                expanded = taskId in expandedWorkLogs,
            )
        }
        val key = chatMessageKey(first, index)
        // Keep the original keys and rows through delivery. The UI can shrink their
        // existing content once instead of removing and animating every neighbour.
        val visible = index !in workPositions || taskId in expandedWorkLogs
        if (!first.isOperationStep) {
            rows += ChatTranscriptRow.Message(key, first, visible)
            index++
            continue
        }
        val steps = mutableListOf(first)
        index++
        while (index < messages.size && taskId != null &&
            messages[index].taskId == taskId && messages[index].isOperationStep
        ) {
            steps += messages[index++]
        }
        rows += ChatTranscriptRow.Operation(
            key = "operation:$key", steps = steps,
            active = taskId !in finalPositions && steps.last().taskPending &&
                messages.subList(index, messages.size).none {
                    it.taskId == taskId && !it.fromUser && it.card == null
                },
            visible = visible,
        )
    }
    return rows
}

private val PetMessage.isLegacyReplyPlaceholder: Boolean
    get() = !fromUser && !isFinalReply && card == null && toolName == null && progressIndex != null &&
        text.trim().removeSuffix("…").removeSuffix("...") == "正在思考并整理回复"

private val PetMessage.isOperationStep: Boolean
    get() = !fromUser && card == null && toolName != null && !isFinalReply

private fun chatMessageKey(message: PetMessage, index: Int): String {
    val part = when {
        message.fromUser -> "user:${message.inputSequence ?: 0}"
        message.progressIndex != null -> if (message.timelineOrder > 0) "progress-event:${message.timelineOrder}"
            else "progress:${message.progressIndex}"
        message.card != null -> "card:${message.resultCardIndex}"
        else -> "reply:${message.timelineOrder}:${message.inputSequence ?: 0}:${message.isFinalReply}"
    }
    return message.taskId?.let { "task:$it:$part" } ?: "message:$index"
}

internal fun chatOperationSummary(message: PetMessage): String =
    chatToolDetail(message).lineSequence().map { it.trim() }.firstOrNull { line ->
        line.any { it in '\u4e00'..'\u9fff' }
    }?.take(64)
        ?: "正在${chatToolDisplayName(message.toolName.orEmpty(), message.text)}"

internal fun chatToolDisplayName(name: String, text: String): String = AgentToolActivityCopy.title(name, text)

internal fun chatToolDetail(message: PetMessage): String =
    AgentToolActivityCopy.detail(message.toolName.orEmpty(), message.text, message.toolState)

/** Group identical completed rows only; preserve each failure and every active operation. */
internal fun chatToolDisplayGroups(steps: List<PetMessage>): List<Pair<PetMessage, Int>> {
    val groups = mutableListOf<Pair<PetMessage, Int>>()
    for (step in steps) {
        val previous = groups.lastOrNull()
        if (previous != null && step.toolState == "succeeded" && previous.first.toolState == "succeeded" &&
            step.toolName == previous.first.toolName && step.text == previous.first.text) {
            groups[groups.lastIndex] = step to previous.second + 1
        } else groups += step to 1
    }
    return groups
}

private fun chatTaskElapsedMillis(messages: List<PetMessage>, taskId: String): Long? {
    // Legacy records may lack a task snapshot. Use a real initial user timestamp,
    // never the first retained tool (whose earlier work may have been evicted).
    val start = messages.firstOrNull {
        it.taskId == taskId && it.fromUser && (it.inputSequence == null || it.inputSequence == 0)
    }?.createdAtMillis ?: return null
    val end = messages.firstOrNull { it.taskId == taskId && it.isFinalReply }?.createdAtMillis ?: return null
    return (end - start).takeIf { start > 0 && end >= start }
}

internal fun chatWorkDurationLabel(elapsedMillis: Long?): String {
    if (elapsedMillis == null || elapsedMillis < 0) return "执行详情"
    if (elapsedMillis < 1_000) return "用时不足 1 秒"
    val seconds = elapsedMillis / 1_000
    return when {
        seconds >= 3_600 -> "用时 ${seconds / 3_600} 小时 ${seconds / 60 % 60} 分 ${seconds % 60} 秒"
        seconds >= 60 -> "用时 ${seconds / 60} 分 ${seconds % 60} 秒"
        else -> "用时 $seconds 秒"
    }
}

internal fun chatOperationTitle(operation: ChatTranscriptRow.Operation): String =
    if (operation.active) chatOperationSummary(operation.steps.last())
    else operation.steps.map { chatToolDisplayName(it.toolName.orEmpty(), it.text) }
        .distinct().take(3).joinToString("、")

internal fun chatOperationStatus(operation: ChatTranscriptRow.Operation): String {
    if (operation.active) return "进行中"
    return when (operation.steps.last().toolState) {
        "failed" -> "失败"
        "interrupted", "running" -> "未返回"
        "cancelled", "canceled" -> "已取消"
        "needs_adjustment" -> "需调整"
        "no_result" -> "无结果"
        "not_used" -> "未采用"
        "accepted" -> "已受理"
        else -> "已结束"
    }
}
