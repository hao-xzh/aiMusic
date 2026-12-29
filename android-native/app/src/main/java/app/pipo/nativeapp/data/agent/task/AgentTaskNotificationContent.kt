package app.pipo.nativeapp.data.agent.task

import app.pipo.nativeapp.data.agent.runtime.AgentToolActivityCopy
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.Parser
import org.json.JSONArray
import org.json.JSONObject

internal data class AgentTaskNotificationContent(
    val taskId: String?,
    val title: String,
    val text: String,
    val expandedText: String,
    val ongoing: Boolean,
)

internal fun agentTaskNotificationContent(
    task: AgentTask?,
    pendingCount: Int,
    latestProgress: AgentTaskProgress? = null,
): AgentTaskNotificationContent {
    if (task == null) {
        val text = if (pendingCount > 0) "正在准备处理你的请求" else "准备处理你的请求"
        return AgentTaskNotificationContent(null, "AI 音乐助手", text, text, pendingCount > 0)
    }
    val progress = latestProgress ?: task.progressMessages.lastOrNull()
    val fallback = when (task.status) {
        AgentTaskStatus.QUEUED -> "请求已排队，等待处理"
        AgentTaskStatus.RUNNING -> "正在处理你的请求"
        AgentTaskStatus.WAITING_STUDIO -> "正在制作音频"
        AgentTaskStatus.SUCCEEDED, AgentTaskStatus.COMPLETED -> "这次请求已处理完成"
        AgentTaskStatus.FAILED -> "这次请求未完成"
        AgentTaskStatus.CANCELLED -> "这次请求已取消"
    }
    val progressText = progress?.text?.let { notificationLimit(it, 4_000) }.orEmpty()
    val toolTitle = progress?.toolName?.let { AgentToolActivityCopy.title(it, progressText) }
    val title = when {
        task.status == AgentTaskStatus.FAILED -> "这次请求未完成"
        task.status == AgentTaskStatus.CANCELLED -> "这次请求已取消"
        task.status.hasResult -> "已完成这次请求"
        toolTitle != null && progressText.isNotBlank() -> when (progress?.toolState) {
            "failed", "needs_adjustment" -> "这一步遇到问题：$toolTitle"
            "succeeded", "completed", "accepted", "no_result", "not_used" -> toolTitle
            else -> "正在$toolTitle"
        }
        else -> fallback
    }
    val displayProgress = if (progress?.toolName != null) {
        AgentToolActivityCopy.detail(progress.toolName, progressText, progress.toolState)
            .ifBlank { toolTitle.orEmpty() }
    } else progressText
    val source = when {
        task.status.isPending -> displayProgress
        task.status.hasResult -> task.resultReply.takeIf(String::isNotBlank) ?: displayProgress
        task.status == AgentTaskStatus.FAILED -> task.resultReply.takeIf(String::isNotBlank)
            ?: task.error
        else -> task.resultReply
    }
    val plain = notificationPlainText(source, progress?.toolName).ifBlank { title }
    return AgentTaskNotificationContent(
        taskId = task.id,
        title = notificationLimit(title, 140),
        text = notificationLimit(plain.lineSequence().map(String::trim).filter(String::isNotBlank).joinToString(" "), 140),
        expandedText = notificationLimit(plain, 1_200),
        ongoing = task.status.isPending,
    )
}

private val notificationMarkdownParser: Parser by lazy {
    Parser.builder().extensions(listOf(TablesExtension.create(), StrikethroughExtension.create())).build()
}

private fun notificationPlainText(source: String, toolName: String?): String {
    val bounded = notificationLimit(source, 4_000)
    if (bounded.isBlank()) return ""
    return try {
        val root = notificationMarkdownParser.parse(notificationLimit(notificationReadableJson(bounded, toolName), 4_000))
        val output = StringBuilder()
        val orderedIndices = mutableMapOf<Node, Long>()
        var node: Node? = root
        var depth = 0
        var count = 0
        fun newline() {
            if (output.isNotEmpty() && output.last() != '\n') output.append('\n')
        }
        fun exit(current: Node) {
            if (current is Paragraph || current is Heading || current is ListItem || current is BlockQuote ||
                current is FencedCodeBlock || current is IndentedCodeBlock || current is TableRow
            ) newline()
        }
        while (node != null) {
            if (++count > 3_000 || depth > 24) return notificationReadableJson(bounded, toolName).trim()
            val current = node
            when (current) {
                is Text -> output.append(current.literal)
                is Code -> output.append(current.literal)
                is SoftLineBreak, is HardLineBreak -> newline()
                is HtmlInline -> output.append(current.literal) // Plain text only; never executed.
                is HtmlBlock -> { newline(); output.append(current.literal); newline() }
                is FencedCodeBlock -> { newline(); output.append(notificationReadableJson(current.literal, toolName)) }
                is IndentedCodeBlock -> { newline(); output.append(notificationReadableJson(current.literal, toolName)) }
                is ListItem -> {
                    newline()
                    val parent = current.parent
                    if (parent is OrderedList) {
                        val index = orderedIndices[parent] ?: (parent.markerStartNumber ?: 1).toLong()
                        output.append(index).append(". ")
                        orderedIndices[parent] = index + 1
                    } else if (parent is BulletList) output.append("• ")
                }
                is BlockQuote -> { newline(); output.append("> ") }
                is TableCell -> if (current.previous != null) output.append(" · ")
                is ThematicBreak -> newline()
                else -> Unit
            }
            // Reference definitions are metadata, not visible notification text. Link/image
            // children supply their labels without URLs, HTML execution or image loading.
            if (current !is LinkReferenceDefinition && current.firstChild != null) {
                node = current.firstChild
                depth++
            } else {
                exit(current)
                while (node !== root && node != null && node.next == null) {
                    node = node.parent
                    depth--
                    node?.let(::exit)
                }
                if (node == null || node === root) break
                node = node.next
            }
        }
        notificationReadableJson(output.toString(), toolName).trim()
    } catch (_: StackOverflowError) {
        notificationReadableJson(bounded, toolName).trim()
    } catch (_: Exception) {
        notificationReadableJson(bounded, toolName).trim()
    }
}

/** Project structured progress into readable fields rather than showing a JSON receipt. */
private fun notificationReadableJson(source: String, toolName: String?): String {
    val trimmed = source.trim()
    val parsed = try {
        when {
            trimmed.startsWith('{') && trimmed.endsWith('}') -> JSONObject(trimmed)
            trimmed.startsWith('[') && trimmed.endsWith(']') -> JSONArray(trimmed)
            else -> null
        }
    } catch (_: StackOverflowError) { null } catch (_: Exception) { null }
    if (parsed != null) {
        val fields = setOf("message", "summary", "text", "reason", "error", "error_code", "detail", "details", "title", "name", "artist", "description")
        val containers = setOf("result", "failure")
        val pending = java.util.ArrayDeque<Triple<String, Any, Int>>()
        val output = mutableListOf<String>()
        pending.add(Triple("", parsed, 0))
        var visited = 0
        while (pending.isNotEmpty() && visited++ < 256) {
            val (field, value, depth) = pending.removeLast()
            if (depth > 12) continue
            when (value) {
                is JSONObject -> value.keys().asSequence().toList()
                    .filter { it in fields || it in containers }
                    .sortedBy { key -> if (key in setOf("error", "error_code", "reason", "failure")) 0 else 1 }
                    .asReversed().forEach { key ->
                        val child = value.opt(key)
                        if (child != null && child !== JSONObject.NULL &&
                            (key in fields || child is JSONObject || child is JSONArray)
                        ) {
                            pending.add(Triple(key, child, depth + 1))
                        }
                    }
                is JSONArray -> for (index in value.length() - 1 downTo 0) {
                    val child = value.opt(index)
                    if (child != null && child !== JSONObject.NULL) pending.add(Triple(field, child, depth + 1))
                }
                else -> if (field in fields && (value is String || field == "error_code")) {
                    val text = value.toString().trim()
                    if (text.isNotBlank() && text != toolName &&
                        !text.startsWith("https://", ignoreCase = true) && !text.startsWith("http://", ignoreCase = true)
                    ) {
                        val prefix = when (field) {
                            "error" -> "错误："
                            "error_code" -> "错误码："
                            "artist" -> "歌手："
                            else -> ""
                        }
                        output.add(prefix + text)
                    }
                }
            }
        }
        return output.distinct().joinToString("\n")
    }
    // An unknown or incomplete receipt has no safe notification projection.
    if (trimmed.startsWith('{') || (trimmed.startsWith('[') && !trimmed.contains("]("))) {
        return ""
    }
    return source
}

/** Limit by Unicode code points, including the ellipsis, without splitting surrogate pairs. */
private fun notificationLimit(source: String, budget: Int): String {
    var end = 0
    var count = 0
    var beforeLast = 0
    while (end < source.length && count < budget) {
        beforeLast = end
        end += Character.charCount(Character.codePointAt(source, end))
        count++
    }
    return if (end == source.length) source else source.substring(0, beforeLast) + "…"
}
