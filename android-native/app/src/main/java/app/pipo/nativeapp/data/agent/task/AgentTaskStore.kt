package app.pipo.nativeapp.data.agent.task

import android.content.Context
import app.pipo.nativeapp.data.agent.domain.AgentUiCard
import app.pipo.nativeapp.data.agent.lifecycle.AgentRetentionPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** SharedPreferences backed queue. A task is durable before any LLM/tool work starts. */
class AgentTaskStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs by lazy { appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val _tasks = MutableStateFlow<List<AgentTask>>(emptyList())
    val tasks: StateFlow<List<AgentTask>> = _tasks
    @Volatile private var loaded = false

    suspend fun awaitLoaded() {
        if (!loaded) withContext(Dispatchers.IO) { loadIfNeeded() }
    }

    private fun loadIfNeeded() {
        if (loaded) return
        synchronized(this) {
            if (!loaded) {
                _tasks.value = readAll()
                loaded = true
            }
        }
    }

    @Synchronized
    fun enqueue(userText: String, contextJson: String = "", conversationEpoch: Long = 0L): AgentTask {
        loadIfNeeded()
        val now = System.currentTimeMillis()
        // Never cut a serialized JSON snapshot in the middle: an invalid snapshot makes
        // process-death recovery fail before the agent can even inspect the request.
        val tasks = _tasks.value
        val sequence = maxOf(
            now,
            prefs.getLong(KEY_LAST_CONVERSATION_SEQUENCE, 0L),
            tasks.maxOfOrNull { it.conversationSequence.takeIf { sequence -> sequence > 0L } ?: it.createdAt } ?: 0L,
        ) + 1L
        val task = AgentTask(UUID.randomUUID().toString(), userText, contextJson, AgentTaskStatus.QUEUED, 0, "", "", now, now,
            conversationEpoch, sequence, preparationRestartable = true)
        write(tasks + task, sequence)
        return task
    }

    @Synchronized
    fun claim(id: String): AgentTask? {
        loadIfNeeded()
        val current = task(id) ?: return null
        if (!current.status.isPending) return current
        val now = System.currentTimeMillis()
        if (current.status == AgentTaskStatus.WAITING_STUDIO && current.nextRunAtMs > now) return null
        if (current.status != AgentTaskStatus.QUEUED && !current.hasRecoverableCheckpoint && !current.preparationRestartable) {
            // A new coordinator can only observe RUNNING after the prior process stopped
            // between a side effect and its terminal receipt. The completed subset is
            // unknowable, so replaying this task could repeat playback or mutations.
            val interrupted = current.copy(
                status = AgentTaskStatus.FAILED,
                error = INTERRUPTED_EXECUTION_RESULT_UNKNOWN,
                resultReply = INTERRUPTED_EXECUTION_REPLY,
                checkpointJson = "",
                nextRunAtMs = 0L,
                updatedAt = now,
            )
            update(id) { interrupted }
            return interrupted
        }
        val claimed = current.copy(
            status = AgentTaskStatus.RUNNING,
            attempts = if (current.status == AgentTaskStatus.QUEUED) current.attempts + 1 else current.attempts,
            nextRunAtMs = 0L,
            updatedAt = now,
        )
        update(id) { claimed }
        return claimed
    }

    fun task(taskId: String): AgentTask? = _tasks.value.firstOrNull { it.id == taskId }

    fun userInputs(taskId: String, afterSequence: Int): List<AgentTaskInput> =
        task(taskId)?.userInputs.orEmpty().filter { it.sequence > afterSequence }

    /** Appending and terminal completion share this lock, so a late message cannot disappear. */
    @Synchronized
    fun appendUserInput(
        conversationEpoch: Long, text: String, selectionRevision: Long? = null, liveConversation: String? = null,
        targetTaskId: String? = null, expectedInputSequence: Int? = null, liveVoiceSourceIds: Set<String>? = null,
    ): AgentTask? {
        loadIfNeeded()
        val current = if (targetTaskId != null) {
            task(targetTaskId)?.takeIf { it.conversationEpoch == conversationEpoch && it.status.isPending }
        } else _tasks.value.firstOrNull {
            it.conversationEpoch == conversationEpoch && it.status == AgentTaskStatus.RUNNING
        } ?: _tasks.value.lastOrNull { it.conversationEpoch == conversationEpoch && it.status.isPending }
        if (current == null || (expectedInputSequence != null &&
                (current.userInputs.lastOrNull()?.sequence ?: 0) != expectedInputSequence)) return null
        val input = AgentTaskInput((current.userInputs.lastOrNull()?.sequence ?: 0) + 1, text, selectionRevision,
            timelineOrder = nextTimelineOrder(current), createdAtMs = System.currentTimeMillis())
        val updated = current.copy(
            userInputs = current.userInputs + input,
            contextJson = if (liveConversation != null || liveVoiceSourceIds != null) {
                JSONObject(current.contextJson.ifBlank { "{}" }).apply {
                    liveConversation?.let { put("liveConversation", it) }
                    liveVoiceSourceIds?.let { sources ->
                        val mapping = optJSONObject("liveVoiceSources") ?: JSONObject()
                        mapping.put(input.sequence.toString(), JSONArray(sources.sorted()))
                        put("liveVoiceSources", mapping)
                    }
                }.toString()
            } else current.contextJson,
            nextRunAtMs = 0L,
            updatedAt = System.currentTimeMillis(),
        )
        update(current.id) { updated }
        return updated
    }

    @Synchronized
    fun cancel(taskId: String): AgentTask? {
        loadIfNeeded()
        val current = task(taskId)?.takeIf { it.status.isPending } ?: return null
        update(taskId) {
            current.copy(status = AgentTaskStatus.CANCELLED, error = "user_cancelled",
                resultReply = "已停止本次任务。已完成的操作会保留。", checkpointJson = "",
                nextRunAtMs = 0L, updatedAt = System.currentTimeMillis())
        }
        return current
    }

    /** A positive acknowledgement means the checkpoint reached the durable store. */
    @Synchronized
    fun saveCheckpoint(taskId: String, checkpoint: JSONObject): Boolean =
        setCheckpoint(taskId, checkpoint.toString())

    @Synchronized
    fun clearCheckpoint(taskId: String): Boolean = setCheckpoint(taskId, "")

    private fun setCheckpoint(taskId: String, value: String): Boolean {
        val current = task(taskId) ?: return false
        if (current.status != AgentTaskStatus.RUNNING) return false
        // This initial marker authorizes only preparation. Once any checkpoint exists,
        // recovery must follow its explicit safe/unsafe receipt boundary forever.
        update(taskId) { it.copy(checkpointJson = value, preparationRestartable = false, updatedAt = System.currentTimeMillis()) }
        return true
    }

    @Synchronized
    fun defer(taskId: String, delayMs: Long, message: String, progressTool: String = STUDIO_PROGRESS_TOOL,
              progressMessageId: String? = null): Boolean {
        val current = task(taskId) ?: return false
        if (current.status != AgentTaskStatus.RUNNING || !current.hasRecoverableCheckpoint) return false
        val now = System.currentTimeMillis()
        val consumedSequence = JSONObject(current.checkpointJson).optJSONObject("state")
            ?.optInt("lastConsumedInputSequence", 0) ?: 0
        val hasNewInput = (current.userInputs.lastOrNull()?.sequence ?: 0) > consumedSequence
        val minimumDelay = if (progressTool in setOf("model_request", "context_compaction")) 1_000L else MIN_STUDIO_DELAY_MS
        val due = if (hasNewInput) now else now + delayMs.coerceIn(minimumDelay, Long.MAX_VALUE / 2)
        val previous = current.progressMessages.indexOfLast {
            if (progressMessageId != null) it.messageId == progressMessageId else it.toolName == progressTool
        }
        val existing = current.progressMessages.getOrNull(previous)
        val progress = AgentTaskProgress(
            message.trim().take(MAX_PROGRESS_MESSAGE_LENGTH).ifBlank { "正在等待工作站作业结果" },
            toolName = progressTool,
            toolState = "accepted",
            timelineOrder = existing?.timelineOrder?.takeIf { it > 0L } ?: nextTimelineOrder(current),
            createdAtMs = existing?.createdAtMs?.takeIf { it > 0L } ?: now,
            messageId = progressMessageId ?: existing?.messageId,
        )
        val messages = if (previous >= 0) current.progressMessages.mapIndexed { index, item ->
            if (index == previous) progress else item
        } else current.progressMessages.takeLast(MAX_PROGRESS_MESSAGES - 1) + progress
        update(taskId) {
            it.copy(
                status = AgentTaskStatus.WAITING_STUDIO,
                nextRunAtMs = due,
                error = "",
                progressMessages = messages,
                updatedAt = now,
            )
        }
        return true
    }

    /** Persists sanitized user-facing output from the executing agent. */
    @Synchronized
    fun reportProgress(
        id: String,
        message: String,
        toolName: String? = null,
        toolState: String? = null,
        replaceLast: Boolean = false,
        messageId: String? = null,
    ) {
        val text = message.trim().take(MAX_PROGRESS_MESSAGE_LENGTH)
        if (text.isBlank()) return
        val tasks = _tasks.value
        val task = tasks.firstOrNull { it.id == id && it.status == AgentTaskStatus.RUNNING } ?: return
        val previous = task.progressMessages.lastOrNull()
        if (previous != null && previous.text == text && previous.toolName == toolName &&
            previous.toolState == toolState && previous.messageId == messageId) return
        // Hosted search events and assistant prose may interleave. Update the real
        // search row even when a text chunk arrived after it, so it cannot stay running.
        val replaceIndex = if (messageId != null) {
            task.progressMessages.indexOfLast { it.messageId == messageId }
        } else if (replaceLast && toolName in setOf("web_search", "model_request", "context_compaction")) {
            task.progressMessages.indexOfLast { it.toolName == toolName }
        } else if (replaceLast && toolName != null) {
            // Nested checks may have appended their own rows after the parent started.
            task.progressMessages.indexOfLast { it.toolName == toolName && it.toolState == "running" }
        } else -1
        val existing = if (replaceIndex >= 0) task.progressMessages[replaceIndex]
            else previous?.takeIf { messageId == null && replaceLast && it.toolName == toolName }
        if (existing?.text == text && existing.toolState == toolState && existing.toolName == toolName) return
        val progress = AgentTaskProgress(text, toolName, toolState,
            timelineOrder = existing?.timelineOrder?.takeIf { it > 0L } ?: nextTimelineOrder(task),
            createdAtMs = existing?.createdAtMs?.takeIf { it > 0L } ?: System.currentTimeMillis(),
            messageId = messageId ?: existing?.messageId)
        val messages = if (replaceIndex >= 0) {
            task.progressMessages.mapIndexed { index, old -> if (index == replaceIndex) progress else old }
        } else if (messageId == null && replaceLast && previous != null && previous.toolName == toolName) {
            task.progressMessages.dropLast(1) + progress
        } else {
            // Keep receiving current work after the display window fills. Do not evict
            // an unfinished parent operation while its nested checks are reporting.
            val evict = if (task.progressMessages.size >= MAX_PROGRESS_MESSAGES)
                task.progressMessages.indexOfFirst { it.toolState !in setOf("running", "accepted", "retrying") } else -1
            val retained = when {
                evict >= 0 -> task.progressMessages.filterIndexed { index, _ -> index != evict }
                task.progressMessages.size >= MAX_PROGRESS_MESSAGES -> task.progressMessages.drop(1)
                else -> task.progressMessages
            }
            retained + progress
        }
        val updated = task.copy(progressMessages = messages, updatedAt = System.currentTimeMillis())
        write(tasks.map { if (it.id == id) updated else it })
    }

    private fun nextTimelineOrder(task: AgentTask): Long = maxOf(
        task.progressMessages.maxOfOrNull { it.timelineOrder } ?: 0L,
        task.userInputs.maxOfOrNull { it.timelineOrder } ?: 0L,
        // Legacy rows have no interleaving metadata. New events must follow all of them.
        (task.progressMessages.size + task.userInputs.size).toLong(),
    ) + 1L

    @Synchronized
    fun complete(id: String, reply: String, cards: List<AgentUiCard>, lastConsumedInputSequence: Int): Boolean {
        val current = task(id) ?: return false
        if (current.status != AgentTaskStatus.RUNNING ||
            (current.userInputs.lastOrNull()?.sequence ?: 0) > lastConsumedInputSequence) return false
        update(id) {
            it.copy(
                contextJson = "",
                status = AgentTaskStatus.COMPLETED,
                resultReply = reply.take(2000),
                resultCards = cards,
                error = "",
                checkpointJson = "",
                nextRunAtMs = 0L,
                updatedAt = System.currentTimeMillis(),
            )
        }
        return true
    }

    @Synchronized
    fun retry(id: String, error: String) {
        if (task(id)?.status?.isPending != true) return
        update(id) {
            it.copy(status = AgentTaskStatus.QUEUED, error = error.take(500), nextRunAtMs = 0L,
                updatedAt = System.currentTimeMillis())
        }
    }

    @Synchronized
    fun fail(id: String, error: String, reply: String = "这次请求没能完成，请重试。",
             preserveCheckpoint: Boolean = false) {
        if (task(id)?.status?.isPending != true) return
        update(id) {
            it.copy(
                status = AgentTaskStatus.FAILED,
                error = error.take(500),
                resultReply = reply.take(2000),
                checkpointJson = if (preserveCheckpoint && it.hasRecoverableCheckpoint) it.checkpointJson else "",
                nextRunAtMs = 0L,
                updatedAt = System.currentTimeMillis(),
            )
        }
    }

    fun pending(): List<AgentTask> {
        loadIfNeeded()
        return _tasks.value.filter { it.status.isPending }
    }

    /** Retire old snapshots before expiring terminal records; never invalidate live recovery. */
    @Synchronized
    fun pruneExpiredRecords(nowMs: Long, currentEpoch: Long): Int {
        loadIfNeeded()
        val before = _tasks.value
        val retained = before.mapNotNull { task ->
            if (task.status.isPending ||
                (task.conversationEpoch == currentEpoch && task.status == AgentTaskStatus.FAILED && task.hasRecoverableCheckpoint)) {
                return@mapNotNull task
            }
            if (AgentRetentionPolicy.expired(task.updatedAt, nowMs, AgentRetentionPolicy.terminalRecordAgeMs)) {
                return@mapNotNull null
            }
            task.copy(
                contextJson = if (task.conversationEpoch != currentEpoch) "" else task.contextJson,
                checkpointJson = if (task.conversationEpoch != currentEpoch) "" else task.checkpointJson,
                updatedAt = task.updatedAt.takeIf { it > 0L } ?: nowMs,
            )
        }
        if (retained != before) write(retained)
        return before.size - _tasks.value.size
    }

    private fun update(id: String, transform: (AgentTask) -> AgentTask) =
        write(_tasks.value.map { if (it.id == id) transform(it) else it })

    private fun readAll(): List<AgentTask> {
        val arr = runCatching { JSONArray(prefs.getString(KEY, "[]")) }.getOrDefault(JSONArray())
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    AgentTask(
                        id = o.optString("id"),
                        userText = o.optString("text"),
                        contextJson = o.optString("context"),
                        status = AgentTaskStatus.from(o.optString("status")),
                        attempts = o.optInt("attempts"),
                        error = o.optString("error"),
                        resultReply = o.optString("reply"),
                        createdAt = o.optLong("created"),
                        updatedAt = o.optLong("updated"),
                        conversationEpoch = o.optLong("conversationEpoch"),
                        conversationSequence = o.optLong("conversationSequence"),
                        checkpointJson = o.optString("checkpoint"),
                        nextRunAtMs = o.optLong("nextRunAtMs"),
                        preparationRestartable = o.optBoolean("preparationRestartable", false),
                        resultCards = o.optJSONArray("cards").toAgentUiCards(),
                        userInputs = o.optJSONArray("userInputs")?.let { inputs ->
                            buildList {
                                for (index in 0 until inputs.length()) {
                                    val row = inputs.optJSONObject(index) ?: continue
                                    add(AgentTaskInput(
                                        sequence = row.optInt("sequence"),
                                        text = row.optString("text"),
                                        selectionRevision = if (row.has("selectionRevision") && !row.isNull("selectionRevision"))
                                            row.optLong("selectionRevision") else null,
                                        timelineOrder = row.optLong("timelineOrder"),
                                        createdAtMs = row.optLong("createdAtMs"),
                                    ))
                                }
                            }
                        }.orEmpty(),
                        progressMessages = o.optJSONArray("progress")?.let { progress ->
                            buildList {
                                for (index in 0 until minOf(progress.length(), MAX_PROGRESS_MESSAGES)) {
                                    val row = progress.optJSONObject(index) ?: continue
                                    add(
                                        AgentTaskProgress(
                                            text = row.optString("text"),
                                            messageId = row.optString("messageId").takeIf { it.isNotBlank() },
                                            toolName = row.optString("toolName").takeIf { it.isNotBlank() },
                                            toolState = row.optString("toolState").takeIf { it.isNotBlank() },
                                            timelineOrder = row.optLong("timelineOrder"),
                                            createdAtMs = row.optLong("createdAtMs"),
                                        ),
                                    )
                                }
                            }
                        }.orEmpty(),
                    ),
                )
            }
        }.map { task ->
            // Old versions did not persist interleaving. Preserve their progress order
            // and expose legacy follow-ups after that history rather than above it.
            val progress = task.progressMessages.mapIndexed { index, row ->
                if (row.timelineOrder > 0L) row else row.copy(timelineOrder = index + 1L)
            }
            val base = progress.maxOfOrNull { it.timelineOrder } ?: 0L
            task.copy(progressMessages = progress, userInputs = task.userInputs.mapIndexed { index, input ->
                if (input.timelineOrder > 0L) input else input.copy(timelineOrder = base + index + 1L)
            })
        }.let(::retainedTasks)
    }

    private fun write(tasks: List<AgentTask>, latestConversationSequence: Long = prefs.getLong(KEY_LAST_CONVERSATION_SEQUENCE, 0L)) {
        val retained = retainedTasks(tasks)
        val arr = JSONArray()
        retained.forEach { t ->
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("text", t.userText)
                    .put("context", t.contextJson)
                    .put("status", t.status.name)
                    .put("attempts", t.attempts)
                    .put("error", t.error)
                    .put("reply", t.resultReply)
                    .put("cards", JSONArray().apply { t.resultCards.forEach { put(it.toJson()) } })
                    .put("userInputs", JSONArray().apply {
                        t.userInputs.forEach {
                            put(JSONObject().put("sequence", it.sequence).put("text", it.text)
                                .put("selectionRevision", it.selectionRevision ?: JSONObject.NULL)
                                .put("timelineOrder", it.timelineOrder).put("createdAtMs", it.createdAtMs))
                        }
                    })
                    .put("progress", JSONArray().apply {
                        t.progressMessages.forEach { row ->
                            put(JSONObject().put("text", row.text).put("toolName", row.toolName).put("toolState", row.toolState)
                                .put("messageId", row.messageId)
                                .put("timelineOrder", row.timelineOrder).put("createdAtMs", row.createdAtMs))
                        }
                    })
                    .put("created", t.createdAt)
                    .put("updated", t.updatedAt)
                    .put("conversationEpoch", t.conversationEpoch)
                    .put("conversationSequence", t.conversationSequence)
                    .put("checkpoint", t.checkpointJson)
                    .put("preparationRestartable", t.preparationRestartable)
                    .put("nextRunAtMs", t.nextRunAtMs),
            )
        }
        // commit keeps the enqueue durable before WorkManager is scheduled.
        val committed = prefs.edit()
            .putString(KEY, arr.toString())
            .putLong(
                KEY_LAST_CONVERSATION_SEQUENCE,
                maxOf(
                    latestConversationSequence,
                    tasks.maxOfOrNull { it.conversationSequence.takeIf { sequence -> sequence > 0L } ?: it.createdAt } ?: 0L,
                ),
            )
            .commit()
        if (!committed) throw AgentTaskPersistenceException()
        // SharedPreferences may expose the attempted edit in memory even when commit fails.
        // Subsequent transitions always start from the last acknowledged snapshot.
        _tasks.value = retained
    }

    private fun retainedTasks(tasks: List<AgentTask>): List<AgentTask> {
        val nowMs = System.currentTimeMillis()
        fun isProtected(task: AgentTask) = task.status.isPending || task.hasRecoverableCheckpoint ||
            !AgentRetentionPolicy.expired(task.updatedAt, nowMs, AgentRetentionPolicy.terminalRecordAgeMs)
        val remaining = (MAX_TASKS - tasks.count(::isProtected)).coerceAtLeast(0)
        val retainedTerminalIds = tasks.filterNot(::isProtected).takeLast(remaining).mapTo(HashSet()) { it.id }
        return tasks.filter { isProtected(it) || it.id in retainedTerminalIds }
    }

    companion object {
        const val INTERRUPTED_EXECUTION_RESULT_UNKNOWN = "interrupted_execution_result_unknown"
        const val INTERRUPTED_EXECUTION_REPLY = "上次请求被中断，可能已有部分操作完成。请先查看当前队列，再明确要继续的操作。"
        internal const val MIN_STUDIO_DELAY_MS = 10_000L

        private const val STUDIO_PROGRESS_TOOL = "studio_job"
        private const val PREFS = "claudio_agent_tasks"
        private const val KEY = "queue"
        private const val KEY_LAST_CONVERSATION_SEQUENCE = "last_conversation_sequence"
        private const val MAX_TASKS = 32
        private const val MAX_PROGRESS_MESSAGES = 64
        private const val MAX_PROGRESS_MESSAGE_LENGTH = 2000
    }
}

data class AgentTask(
    val id: String,
    val userText: String,
    val contextJson: String = "",
    val status: AgentTaskStatus,
    val attempts: Int,
    val error: String,
    val resultReply: String,
    val createdAt: Long,
    val updatedAt: Long,
    val conversationEpoch: Long = 0L,
    val conversationSequence: Long = 0L,
    val resultCards: List<AgentUiCard> = emptyList(),
    val progressMessages: List<AgentTaskProgress> = emptyList(),
    val checkpointJson: String = "",
    val nextRunAtMs: Long = 0L,
    val userInputs: List<AgentTaskInput> = emptyList(),
    /** Only freshly enqueued work, before its first checkpoint and before any tool action. */
    val preparationRestartable: Boolean = false,
) {
    internal val hasRecoverableCheckpoint: Boolean
        get() = checkpointJson.isNotBlank() &&
            runCatching { JSONObject(checkpointJson).opt("recoverable") == true }.getOrDefault(false)
}

data class AgentTaskProgress(val text: String, val toolName: String? = null, val toolState: String? = null,
    val timelineOrder: Long = 0L, val createdAtMs: Long = 0L, val messageId: String? = null)
data class AgentTaskInput(val sequence: Int, val text: String, val selectionRevision: Long? = null,
    val timelineOrder: Long = 0L, val createdAtMs: Long = 0L)

enum class AgentTaskStatus {
    QUEUED, RUNNING, WAITING_STUDIO, SUCCEEDED, COMPLETED, FAILED, CANCELLED;

    val isPending: Boolean get() = this == QUEUED || this == RUNNING || this == WAITING_STUDIO
    val hasResult: Boolean get() = this == SUCCEEDED || this == COMPLETED

    companion object {
        fun from(raw: String) = entries.firstOrNull { it.name == raw } ?: QUEUED
    }
}

private fun AgentUiCard.toJson(): JSONObject = JSONObject()
    .put("kind", kind.name)
    .put("label", label)
    .put("ok", ok)
    .put("count", count)
    .put("artists", artists)
    .put("covers", JSONArray().apply { covers.forEach { put(it) } })
    .put("insert", insert)
    .put("similar", similar)
    .put("stationId", stationId)
    .put("studioResultId", studioResultId)
    .put("trackIds", JSONArray(trackIds))

private fun JSONArray?.toAgentUiCards(): List<AgentUiCard> = buildList {
    val source = this@toAgentUiCards ?: return@buildList
    for (index in 0 until source.length()) {
        val item = source.optJSONObject(index) ?: continue
        val kind = runCatching { AgentUiCard.Kind.valueOf(item.optString("kind")) }.getOrNull() ?: continue
        val covers = item.optJSONArray("covers")?.let { coverArray ->
            buildList {
                for (coverIndex in 0 until coverArray.length()) {
                    add(if (coverArray.isNull(coverIndex)) null else coverArray.optString(coverIndex))
                }
            }
        }.orEmpty()
        add(
            AgentUiCard(
                kind = kind,
                label = item.optString("label"),
                ok = item.optBoolean("ok", true),
                count = item.optInt("count"),
                artists = item.optString("artists"),
                covers = covers,
                insert = item.optBoolean("insert"),
                similar = item.optBoolean("similar"),
                stationId = item.optString("stationId").takeIf { !item.isNull("stationId") && it.isNotBlank() },
                studioResultId = item.optString("studioResultId").takeIf { !item.isNull("studioResultId") && it.isNotBlank() },
                trackIds = item.optJSONArray("trackIds")?.let { ids ->
                    (0 until ids.length()).map { ids.optString(it) }.takeIf { it.all(String::isNotBlank) }
                }.orEmpty(),
            ),
        )
    }
}
