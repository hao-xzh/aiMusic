package app.pipo.nativeapp.data.agent.task

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.PetMemory
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.agent.domain.AgentUiCard
import app.pipo.nativeapp.data.agent.domain.TurnOutcome
import app.pipo.nativeapp.data.agent.runtime.AgentTurnExecutionException
import app.pipo.nativeapp.playback.PlaybackSessionClock
import org.json.JSONObject
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

interface AgentTaskGateway {
    suspend fun execute(task: AgentTask): TurnOutcome
}

/** Process-level owner: UI composition may disappear, but this scope and durable queue do not. */
class AgentTaskCoordinator(private val context: Context) {
    val store = AgentTaskStore(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val taskChanges = Mutex()
    private val mutex = Mutex()
    private var preferenceLearning: Job? = null
    private val activeJobs = ConcurrentHashMap<String, Job>()
    @Volatile private var gateway: AgentTaskGateway? = null
    private val detachedGateway: AgentTaskGateway by lazy { BackgroundAgentTaskGateway(context) }

    fun registerGateway(value: AgentTaskGateway) { gateway = value; scheduleRecovery() }
    fun unregisterGateway(value: AgentTaskGateway) { if (gateway === value) gateway = null }

    suspend fun submit(
        userText: String,
        contextJson: String = "",
        onFinished: (AgentTask, Result<TurnOutcome>) -> Unit = { _, _ -> },
        allowAppend: Boolean = true,
        expectedConversationEpoch: Long? = null,
    ): AgentTask? {
        val selectionRevision = PlaybackSessionClock.currentSelectionRevision()
        return updateTasks {
            val conversationEpoch = PipoGraph.petMemory.conversationEpoch()
            if (expectedConversationEpoch != null && expectedConversationEpoch != conversationEpoch) return@updateTasks null
            val playbackContext = JSONObject(contextJson.ifBlank { "{}" })
            val liveConversation = playbackContext.opt("liveConversation") as? String
            val appended = if (allowAppend) store.appendUserInput(
                conversationEpoch, userText, selectionRevision, liveConversation,
            ) else null
            if (appended != null) {
                onInputAppended(appended)
                return@updateTasks appended
            }
            val task = store.enqueue(
                userText, playbackContext.put("manualSelectionRevision", selectionRevision).toString(), conversationEpoch,
            )
            AgentExecutionService.ensureStarted(context)
            scope.launch {
                DiagnosticsLogStore.record(
                    "ai_agent_task", "submitted",
                    mapOf(
                        "taskId" to task.id,
                        "conversationEpoch" to task.conversationEpoch,
                        "conversationSequence" to task.conversationSequence,
                        "source" to "ui",
                        "contextBytes" to task.contextJson.length,
                    ),
                )
                PipoGraph.petMemory.recordUtterance(task.userText, task.conversationEpoch)
                // taskId makes this write idempotent with recovery or foreground execution.
                runCatching {
                    PipoGraph.petMemory.recordConversationTurn(
                        PetMemory.ROLE_USER, task.userText, task.id, task.conversationSequence, task.conversationEpoch,
                    )
                }
                execute(task.id, { result -> onFinished(task, result) }, executionSource = "ui")
            }
            enqueueRecovery()
            task
        }
    }

    /** Late voice captions may steer only the exact still-current request, never another task. */
    suspend fun appendLiveInput(taskId: String, expectedInputSequence: Int, text: String, liveConversation: String,
        sourceIds: Set<String> = emptySet()): AgentTask? {
        val selectionRevision = PlaybackSessionClock.currentSelectionRevision()
        return updateTasks {
            store.appendUserInput(
                PipoGraph.petMemory.conversationEpoch(), text, selectionRevision, liveConversation,
                targetTaskId = taskId, expectedInputSequence = expectedInputSequence, liveVoiceSourceIds = sourceIds,
            )?.also(::onInputAppended)
        }
    }

    private suspend fun <T> updateTasks(action: () -> T): T = taskChanges.withLock {
        withContext(Dispatchers.IO) { action() }
    }

    private fun onInputAppended(task: AgentTask) {
        AgentExecutionService.ensureStarted(context)
        scope.launch {
            try {
                persistUserInputs(task)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                DiagnosticsLogStore.record("ai_agent_task", "input_history_persistence_failed", mapOf("taskId" to task.id))
            }
        }
        enqueueRecovery()
    }

    suspend fun executePersisted(taskId: String, executionSource: String = "background"): Boolean = execute(
        taskId,
        onFinished = {},
        executionSource = executionSource,
    )

    internal fun isExecuting(taskId: String): Boolean = activeJobs[taskId]?.isActive == true

    internal fun interruptActiveExecutions(reason: String) {
        activeJobs.values.forEach { it.cancel(CancellationException(reason)) }
    }

    fun cancel(taskId: String) {
        scope.launch {
            try {
                updateTasks { cancelPersisted(taskId) }
            } catch (_: AgentTaskPersistenceException) {
                DiagnosticsLogStore.record("ai_agent_task", "cancel_persistence_failed", mapOf("taskId" to taskId))
            }
        }
    }

    private fun cancelPersisted(taskId: String) {
        store.cancel(taskId)?.let { task ->
            activeJobs[taskId]?.cancel(CancellationException("user_cancelled"))
            // Only cancel jobs recorded by this task, on the same selected backend.
            val saved = task.checkpointJson.takeIf(String::isNotBlank)?.let { runCatching { JSONObject(it) }.getOrNull() }
            val waiting = saved?.optJSONObject("state")?.optJSONObject("studioAwaiting")
            if (saved?.optString("workspace_key") == PipoGraph.musicStudio.workspaceKey && waiting != null) {
                val jobs = waiting.keys().asSequence().mapNotNull { waiting.optJSONObject(it) }
                    .filter { it.optString("job_id").isNotBlank() }.distinctBy { it.optString("job_id") }.toList()
                scope.launch {
                    jobs.forEach { job ->
                        if (saved.optString("workspace_key") != PipoGraph.musicStudio.workspaceKey) return@forEach
                        val id = job.getString("job_id")
                        val result = runCatching { PipoGraph.musicStudio.execute("cancel_job",
                            projectId = job.optString("project_id").takeIf { it.isNotBlank() && it != "null" },
                            operationId = "$taskId:cancel:$id", arguments = JSONObject().put("job_id", id)) }.getOrNull()
                        DiagnosticsLogStore.record("ai_agent_task", "owned_job_cancel_requested",
                            mapOf("taskId" to taskId, "jobId" to id, "acknowledged" to (result?.optBoolean("ok") == true)))
                    }
                }
            }
            enqueueRecovery()
        }
    }

    suspend fun cancelConversation(conversationEpoch: Long) = updateTasks {
        cancelPersistedConversation(conversationEpoch)
    }

    suspend fun switchConversation(change: () -> Long): Long = updateTasks {
        cancelPersistedConversation(PipoGraph.petMemory.conversationEpoch())
        change()
    }

    private fun cancelPersistedConversation(conversationEpoch: Long) {
        store.pending().filter { it.conversationEpoch == conversationEpoch }.forEach { cancelPersisted(it.id) }
    }

    private suspend fun persistUserInputs(task: AgentTask) {
        task.userInputs.forEach { input ->
            PipoGraph.petMemory.recordConversationTurn(
                PetMemory.ROLE_USER, input.text, "${task.id}:input:${input.sequence}",
                task.conversationSequence, task.conversationEpoch,
            )
        }
    }

    private suspend fun execute(
        taskId: String,
        onFinished: (Result<TurnOutcome>) -> Unit,
        executionSource: String,
    ): Boolean = supervisorScope {
        val execution = async { executeLocked(taskId, onFinished, executionSource) }
        try {
            execution.await()
        } catch (error: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (store.task(taskId)?.status == AgentTaskStatus.CANCELLED) false else throw error
        } finally {
            activeJobs.remove(taskId, execution)
        }
    }

    private suspend fun executeLocked(
        taskId: String,
        onFinished: (Result<TurnOutcome>) -> Unit,
        executionSource: String,
    ): Boolean {
        val lockWaitStartedAt = System.currentTimeMillis()
        return mutex.withLock {
            val lockWaitMs = System.currentTimeMillis() - lockWaitStartedAt
            val task = store.claim(taskId) ?: return@withLock false
            if (task.status.hasResult) return@withLock true
            if (!task.status.isPending) return@withLock false
            val startedAt = System.currentTimeMillis()
            return@withLock try {
            activeJobs[taskId] = currentCoroutineContext()[Job]!!
            if (store.task(taskId)?.status == AgentTaskStatus.CANCELLED) return@withLock false
            currentCoroutineContext().ensureActive()
            if (task.conversationEpoch != PipoGraph.petMemory.conversationEpoch()) {
                store.fail(task.id, "studio_conversation_changed", "原对话已切换，未继续执行此前的制作请求。")
                return@withLock false
            }
            val activeGateway = gateway ?: detachedGateway
            DiagnosticsLogStore.record(
                "ai_agent_task",
                "lock_wait",
                mapOf(
                    "taskId" to task.id,
                    "conversationEpoch" to task.conversationEpoch,
                    "conversationSequence" to task.conversationSequence,
                    "source" to executionSource,
                    "elapsedMs" to lockWaitMs,
                ),
            )
            // WorkManager may win the race with submit's IO coroutine, or recreate the
            // process entirely. Ensure the question is durable before doing expensive work.
            runCatching {
                PipoGraph.petMemory.recordConversationTurn(
                    PetMemory.ROLE_USER,
                    task.userText,
                    task.id,
                    task.conversationSequence,
                    task.conversationEpoch,
                )
            }
            DiagnosticsLogStore.record(
                "ai_agent_task",
                "started",
                mapOf(
                    "taskId" to task.id,
                    "conversationEpoch" to task.conversationEpoch,
                    "conversationSequence" to task.conversationSequence,
                    "attempt" to task.attempts,
                    "source" to executionSource,
                    "gateway" to if (gateway == null) "background" else "ui",
                ),
            )
            var executingTask = task
            var outcome: TurnOutcome
            while (true) {
                currentCoroutineContext().ensureActive()
                persistUserInputs(executingTask)
                outcome = activeGateway.execute(executingTask)
                currentCoroutineContext().ensureActive()
                val latest = store.task(task.id) ?: return@withLock false
                if (!latest.status.isPending) return@withLock false
                if (latest.conversationEpoch != PipoGraph.petMemory.conversationEpoch()) {
                    store.cancel(task.id)
                    return@withLock false
                }
                val consumedSequence = latest.checkpointJson.takeIf { it.isNotBlank() }
                    ?.let { JSONObject(it).optJSONObject("state")?.optInt("lastConsumedInputSequence", 0) } ?: 0
                if (store.complete(task.id, outcome.reply, outcome.cards, consumedSequence)) break
                // A message won the terminal transition. Continue from the saved receipts,
                // never by replaying the initial request or an unknown side effect.
                executingTask = store.task(task.id)?.takeIf { it.status.isPending } ?: return@withLock false
                if (!executingTask.hasRecoverableCheckpoint) {
                    throw AgentTurnExecutionException(false, "new_input_checkpoint_unavailable")
                }
            }
            if (outcome.cards.any { it.ok && (it.kind == AgentUiCard.Kind.StudioMixtape || it.kind == AgentUiCard.Kind.Mixtape) }) {
                app.pipo.nativeapp.playback.PipoMediaCache.requestGeneratedTrim(context)
            }
            // Conversation memory belongs to the durable task owner, not the page.
            // This also persists results produced after the UI or process has gone away.
            outcome.reply.takeIf { it.isNotBlank() }?.let { reply ->
                runCatching {
                    PipoGraph.petMemory.recordConversationTurn(
                        PetMemory.ROLE_ASSISTANT,
                        reply,
                        task.id,
                        task.conversationSequence,
                        task.conversationEpoch,
                    )
                }
            }
            runCatching { PipoGraph.petMemory.recordMusicReferences(outcome.musicReferences, task.conversationEpoch) }
            DiagnosticsLogStore.record(
                "ai_agent_task",
                "completed",
                mapOf(
                    "taskId" to task.id,
                    "turnId" to outcome.trace.turnId,
                    "conversationEpoch" to task.conversationEpoch,
                    "conversationSequence" to task.conversationSequence,
                    "attempt" to task.attempts,
                    "source" to executionSource,
                    "elapsedMs" to (System.currentTimeMillis() - startedAt),
                ),
            )
            schedulePreferenceLearning(task)
            onFinished(Result.success(outcome))
            true
            } catch (waiting: AgentTaskDeferredException) {
                if (task.conversationEpoch != PipoGraph.petMemory.conversationEpoch()) {
                    store.fail(task.id, "studio_conversation_changed", "原对话已切换，未继续执行此前的制作请求。")
                } else if (store.defer(task.id, waiting.delayMs, waiting.progressMessage, waiting.progressTool,
                        waiting.progressMessageId)) {
                    val event = if (waiting.progressTool in setOf("model_request", "context_compaction"))
                        "waiting_for_model_retry" else "waiting_for_studio"
                    DiagnosticsLogStore.record("ai_agent_task", event, mapOf(
                        "taskId" to task.id,
                        "attempt" to task.attempts,
                        "stage" to waiting.progressTool,
                        "nextRunAtMs" to store.task(task.id)?.nextRunAtMs,
                    ))
                    // The Worker schedules its own successor after servicing the rest of its snapshot.
                    if (executionSource == "ui") scheduleRecovery()
                } else {
                    // An unacknowledged checkpoint cannot authorize replay after a side effect.
                    store.fail(task.id, AgentTaskStore.INTERRUPTED_EXECUTION_RESULT_UNKNOWN,
                        AgentTaskStore.INTERRUPTED_EXECUTION_REPLY)
                }
                false
            } catch (error: AgentTaskPersistenceException) {
                DiagnosticsLogStore.record("ai_agent_task", "task_persistence_failed", mapOf("taskId" to task.id))
                // Retain the last acknowledged RUNNING state for normal safe/unknown-result recovery.
                if (executionSource == "ui") scheduleRecovery()
                false
            } catch (error: CancellationException) {
                try {
                    recoverCancelledTask(task.id)
                } catch (recoveryError: Exception) {
                    DiagnosticsLogStore.record("ai_agent_task", "cancelled_task_recovery_failed", mapOf(
                        "taskId" to task.id, "errorType" to recoveryError::class.java.simpleName,
                    ))
                }
                throw error
            } catch (error: Throwable) {
            val latest = store.task(task.id)
            val unsafeCheckpoint = latest != null && latest.checkpointJson.isNotBlank() && !latest.hasRecoverableCheckpoint
            val terminal = unsafeCheckpoint || task.attempts >= MAX_ATTEMPTS ||
                (error is AgentTurnExecutionException && !error.retryable)
            if (terminal) {
                val reason = error.message.orEmpty()
                val reply = when {
                    unsafeCheckpoint -> AgentTaskStore.INTERRUPTED_EXECUTION_REPLY
                    reason.startsWith("model_retries_exhausted:") -> when {
                        reason.endsWith(":connection") -> "已自动重试 5 次，仍未能建立到 AI 服务的连接。已完成的操作和任务进度已保留。"
                        reason.endsWith(":response_format") -> "已自动重试 5 次，AI 服务仍未返回可读取的回复格式。已完成的操作和任务进度已保留。"
                        reason.endsWith(":response_incomplete") -> "已自动重试 5 次，AI 服务返回的回复仍不完整。已完成的操作和任务进度已保留。"
                        reason.endsWith(":response_unreadable") -> "已自动重试 5 次，仍未能完整读取或解析 AI 回复。已完成的操作和任务进度已保留。"
                        reason.endsWith(":stream_interrupted") -> "已自动重试 5 次，AI 回复传输仍提前结束。已完成的操作和任务进度已保留。"
                        else -> "AI 请求失败，已自动重试 5 次仍未恢复。已完成的操作和任务进度已保留，可稍后重试。"
                    }
                    reason.startsWith("compaction_retries_exhausted:") ->
                        "上下文整理请求已自动重试 5 次仍未成功。原任务进度已保留，可稍后重试。"
                    error !is AgentTurnExecutionException -> "这次请求没能完成，请重试。"
                    reason.endsWith(":auth") -> "AI 服务鉴权失败，请在「设置 > 服务商与模型」中检查 API Key"
                    reason.startsWith("音乐搜索服务暂时不可用") -> "音乐搜索服务暂时不可用，这次请求尚未完成，请稍后重试。"
                    reason.startsWith("selection_failed:") -> reason.substringAfter("selection_failed:")
                    reason.startsWith("turn_budget_exhausted") -> "这次处理超过了等待时间，尚未完成。可以重试这条请求。"
                    reason.startsWith("max_steps_exhausted") || reason.startsWith("no_progress") ->
                        "多次调整后仍未得到符合要求的结果，已停止重复尝试。可以重试这条请求。"
                    reason.endsWith(":timeout") || reason.endsWith(":network") ->
                        "AI 服务连接超时或中断，这次请求尚未完成，请稍后重试。"
                    reason.endsWith(":connection") -> "暂时未能建立到 AI 服务的连接，已保留任务进度，请稍后重试。"
                    reason.endsWith(":response_format") ->
                        "AI 服务返回了无法解析的响应，已保留任务进度，请稍后重试。"
                    reason.endsWith(":response_incomplete") || reason.endsWith(":stream_interrupted") ->
                        "AI 服务的回复不完整或传输提前结束，已保留任务进度，请稍后重试。"
                    reason.endsWith(":response_unreadable") ->
                        "未能完整读取或解析 AI 回复，已保留任务进度，请稍后重试。"
                    reason.endsWith(":transient_http") || reason.endsWith(":busy") ->
                        "AI 服务暂时繁忙，这次请求尚未完成，请稍后重试。"
                    reason.startsWith("assistant_parse_failed") -> "AI 返回的操作信息不完整，这次请求尚未完成，请重试。"
                    else -> "这次请求没能完成，请重试。"
                }
                store.fail(
                    task.id,
                    if (unsafeCheckpoint) AgentTaskStore.INTERRUPTED_EXECUTION_RESULT_UNKNOWN
                    else error.message ?: error::class.java.simpleName,
                    reply,
                    preserveCheckpoint = latest?.hasRecoverableCheckpoint == true,
                )
                onFinished(Result.failure(error))
            } else {
                // A recoverable failure remains pending. Do not tell the page that the
                // request is terminal while WorkManager is about to retry it.
                store.retry(task.id, error.message ?: error::class.java.simpleName)
            }
            DiagnosticsLogStore.record(
                "ai_agent_task",
                if (terminal) "failed" else "retry_queued",
                mapOf(
                    "taskId" to task.id,
                    "conversationEpoch" to task.conversationEpoch,
                    "conversationSequence" to task.conversationSequence,
                    "attempt" to task.attempts,
                    "source" to executionSource,
                    "elapsedMs" to (System.currentTimeMillis() - startedAt),
                    "errorType" to error::class.java.simpleName,
                ),
            )
                false
            }
        }
    }

    private fun recoverCancelledTask(taskId: String) {
        val latest = store.task(taskId)?.takeIf { it.status == AgentTaskStatus.RUNNING } ?: return
        if (latest.preparationRestartable && latest.checkpointJson.isBlank() &&
            latest.conversationEpoch == PipoGraph.petMemory.conversationEpoch()) {
            store.retry(taskId, "initial_preparation_interrupted")
            scheduleRecovery(independent = true, minimumDelayMs = AgentTaskStore.MIN_STUDIO_DELAY_MS)
            return
        }
        if (latest.conversationEpoch != PipoGraph.petMemory.conversationEpoch() || !latest.hasRecoverableCheckpoint) {
            store.fail(taskId, AgentTaskStore.INTERRUPTED_EXECUTION_RESULT_UNKNOWN,
                AgentTaskStore.INTERRUPTED_EXECUTION_REPLY)
            return
        }
        try {
            if (store.defer(taskId, AgentTaskStore.MIN_STUDIO_DELAY_MS, "执行暂时中断，将从已保存的工作站进度继续。")) {
                DiagnosticsLogStore.record("ai_agent_task", "cancelled_task_deferred", mapOf("taskId" to taskId))
            } else {
                store.fail(taskId, AgentTaskStore.INTERRUPTED_EXECUTION_RESULT_UNKNOWN,
                    AgentTaskStore.INTERRUPTED_EXECUTION_REPLY)
            }
        } finally {
            // A stopped Worker may cancel its dependents. Schedule this wake-up independently;
            // the coordinator mutex and persisted due time still govern every claim.
            scheduleRecovery(independent = true, minimumDelayMs = AgentTaskStore.MIN_STUDIO_DELAY_MS)
        }
    }

    // Called while holding the task mutex so explicit preferences keep conversation order.
    private fun schedulePreferenceLearning(task: AgentTask) {
        val taste = PipoGraph.userTaste
        val latest = store.task(task.id) ?: task
        // Only mapped voice inputs are learned by the bridge; typed additions retain their own sources.
        val voiceSources = runCatching { JSONObject(latest.contextJson.ifBlank { "{}" }).optJSONObject("liveVoiceSources") }.getOrNull()
        val messages = buildList {
            if (voiceSources?.has("0") != true) add(latest.id to latest.userText)
            latest.userInputs.sortedBy { it.sequence }.filter { voiceSources?.has(it.sequence.toString()) != true }.forEach {
                add("${latest.id}:input:${it.sequence}" to it.text)
            }
        }
        if (messages.isEmpty()) return
        messages.forEach { (sourceId, _) -> taste.reserveLearningSource(sourceId) }
        val previous = preferenceLearning
        preferenceLearning = scope.launch {
            previous?.join()
            store.tasks.first { tasks ->
                tasks.none { it.status.isPending }
            }
            messages.forEach { (sourceId, text) -> taste.learnConversation(text, sourceId) }
        }
    }

    fun scheduleRecovery() = scheduleRecovery(independent = false, minimumDelayMs = 0L)

    private fun scheduleRecovery(independent: Boolean, minimumDelayMs: Long) {
        scope.launch { enqueueRecovery(independent, minimumDelayMs) }
    }

    private fun enqueueRecovery(independent: Boolean = false, minimumDelayMs: Long = 0L) {
        val pending = store.pending()
        if (pending.isEmpty()) return
        val nextRunAtMs = pending.minOf { if (it.status == AgentTaskStatus.WAITING_STUDIO) it.nextRunAtMs else 0L }
        val delayMs = (nextRunAtMs - System.currentTimeMillis()).coerceAtLeast(minimumDelayMs)
        val request = OneTimeWorkRequestBuilder<AgentTaskWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.LINEAR, AgentTaskStore.MIN_STUDIO_DELAY_MS, TimeUnit.MILLISECONDS)
            .build()
        try {
            val manager = WorkManager.getInstance(context)
            if (independent) {
                manager.enqueue(request)
            } else {
                // KEEP can lose a just-enqueued turn after the active Worker took its snapshot.
                manager.enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
            }
        } catch (error: IllegalStateException) {
            DiagnosticsLogStore.record("ai_agent_task", "recovery_schedule_failed",
                mapOf("errorType" to error.javaClass.simpleName))
        }
    }

    companion object { private const val UNIQUE_WORK = "claudio-agent-task-recovery"; private const val MAX_ATTEMPTS = 3 }
}
