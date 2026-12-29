package app.pipo.nativeapp.data.voice

import app.pipo.nativeapp.data.PetMemory
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.agent.task.AgentTask
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class LiveVoiceTurn(
    val id: String,
    val fromUser: Boolean,
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val createdAtMs: Long,
    val submitted: Boolean = false,
    val sourceRevision: Int = 1,
    val submittedLength: Int = 0,
)

internal data class LiveVoicePresentation(
    val captionId: String = "",
    val caption: String = "",
    val waiting: Boolean = false,
)

/** One call's transcript and delegation adapter. All entry points run on the main thread. */
internal class LiveAgentBridge(
    private val scope: CoroutineScope,
    private val submit: suspend (String, String, List<LiveVoiceTurn>) -> AgentTask?,
    private val append: (String, String?, Boolean) -> Boolean,
    private val inputIsQuiet: () -> Boolean,
    private val onHistory: (LiveVoiceTurn) -> Unit,
) {
    private val mutableTurns = MutableStateFlow<List<LiveVoiceTurn>>(emptyList())
    val turns = mutableTurns.asStateFlow()
    private val mutablePresentation = MutableStateFlow(LiveVoicePresentation())
    val presentation: StateFlow<LiveVoicePresentation> = mutablePresentation.asStateFlow()
    private val mutableTaskStatus = MutableStateFlow("")
    val taskStatus = mutableTaskStatus.asStateFlow()
    private var epoch = 0L
    val conversationEpoch: Long get() = epoch
    private var callId = ""
    val callSourcePrefix: String get() = "live:$callId:"
    private var callStartedAt = 0L
    private var active = false
    private var accepting = false
    private var observer: Job? = null
    private var dispatch: Job? = null
    private val seen = mutableSetOf<String>()
    private val waiting = ArrayDeque<Delegation>()
    private val requests = mutableMapOf<String, Request>()
    private var turnSequence = 0
    private var hasCallerInput = false
    private var lastInputTranscriptAt = 0L
    private var lastDelegation: Delegation? = null
    private var archiveTail: Job? = null
    private val archived = mutableMapOf<String, Int>()
    private var archiveDebounce: Job? = null
    private val learningJobs = mutableMapOf<String, Job>()
    private var captionSequence = 0
    private var latestPresentationInputEndMs = -1L
    private var latestOutputStartMs = -1L
    private var latestOutputEndMs = -1L
    private var outputFloorMs = -1L
    private var presentationTaskId: String? = null

    fun begin(conversationEpoch: Long) {
        epoch = conversationEpoch
        callId = UUID.randomUUID().toString()
        callStartedAt = System.currentTimeMillis()
        active = true
        accepting = true
        hasCallerInput = false
        mutableTurns.value = emptyList()
        mutablePresentation.value = LiveVoicePresentation()
        captionSequence = 0
        latestPresentationInputEndMs = -1L
        latestOutputStartMs = -1L
        latestOutputEndMs = -1L
        outputFloorMs = -1L
        presentationTaskId = null
        mutableTaskStatus.value = ""
        seen.clear()
        waiting.clear()
        requests.clear()
        archived.clear()
        PipoGraph.agentTasks.store.tasks.value.filter { it.conversationEpoch == epoch && it.status.isPending }
            .forEach { requests[it.id] = Request(null, it.userInputs.lastOrNull()?.sequence ?: 0) }
        turnSequence = 0
        lastInputTranscriptAt = 0L
        lastDelegation = null
        observer?.cancel()
        observer = scope.launch {
            PipoGraph.agentTasks.store.tasks.collect { tasks ->
                if (!active) return@collect
                tasks.filter { it.conversationEpoch == epoch }.forEach(::updateTask)
            }
        }
    }

    fun onEvent(event: JSONObject) {
        if (!active) return
        when (event.optString("type")) {
            "session.started" -> {
                requests.values.forEach { it.lastProgress = "" }
                PipoGraph.agentTasks.store.tasks.value.filter { it.conversationEpoch == epoch }.forEach(::updateTask)
            }
            "session.input_transcript.delta", "session.output_transcript.delta" -> {
                val text = event.optString("delta")
                if (text.isEmpty()) return
                val user = event.optString("type") == "session.input_transcript.delta"
                if (user) {
                    lastInputTranscriptAt = android.os.SystemClock.elapsedRealtime()
                    if (text.isNotBlank()) hasCallerInput = true
                }
                val start = event.optLong("start_ms", (System.currentTimeMillis() - callStartedAt).coerceAtLeast(0))
                val end = event.optLong("end_ms", start).coerceAtLeast(start)
                if (user) {
                    if (end > latestPresentationInputEndMs) {
                        latestPresentationInputEndMs = end
                        if (end >= latestOutputStartMs) waitForReply(end)
                    }
                } else updateCaption(text, start, end)
                val rows = turns.value.toMutableList()
                val index = rows.indexOfLast { it.fromUser == user }
                val previous = rows.getOrNull(index)
                // Speakers have independent captions: a short assistant interjection does not split the caller.
                if (previous != null && start - previous.endMs < 1400 &&
                    previous.text.length + text.length <= 8000) {
                    rows[index] = previous.copy(text = previous.text + text, endMs = maxOf(previous.endMs, end),
                        sourceRevision = previous.sourceRevision + 1)
                } else {
                    rows += LiveVoiceTurn("live:$callId:${++turnSequence}", user, text, start, end,
                        callStartedAt + start)
                }
                val sorted = rows.sortedBy { it.startMs }
                if (sorted.size > 160) persistTurns(sorted.dropLast(160))
                mutableTurns.value = sorted.takeLast(160)
                if (user) {
                    val updated = rows.lastOrNull { it.fromUser } ?: return
                    PipoGraph.userTaste.reserveVoiceLearningSource(updated.id, updated.sourceRevision)
                    scheduleLearning(updated)
                }
                archiveDebounce?.cancel()
                archiveDebounce = scope.launch {
                    delay(1200)
                    if (active) persistTurns(turns.value)
                }
                // A delegation timestamp is not an end-of-utterance marker. Keep its interval
                // so captions arriving after admission can still steer the same work.
                val previousDelegation = lastDelegation
                if (user && accepting && previousDelegation != null && start <= previousDelegation.offsetMs &&
                    waiting.isEmpty()) {
                    waiting += previousDelegation.copy(receivedAt = System.currentTimeMillis())
                }
                scheduleDispatch()
            }
            "session.delegation.created" -> {
                if (!accepting) return
                val id = event.optJSONObject("delegation")?.optString("id").orEmpty()
                if (id.isNotBlank() && seen.add(id)) {
                    val offset = event.optLong("offset_ms", Long.MAX_VALUE)
                    if (hasCallerInput) waitForReply(boundaryMs = if (offset == Long.MAX_VALUE) -1L else offset)
                    waiting += Delegation(id, offset, System.currentTimeMillis())
                    scheduleDispatch()
                }
            }
        }
    }

    /** Typed messages use the same task; update the voice context without re-submitting them. */
    fun typedTask(task: AgentTask, text: String) {
        if (!active || task.conversationEpoch != epoch) return
        hasCallerInput = true
        requests[task.id] = Request(null, task.userInputs.lastOrNull()?.sequence ?: 0)
        waitForReply(taskId = task.id)
        append("用户在同一聊天页输入了：${text.take(240)}。该要求已经交给后台，请勿重复提交。", null, false)
        updateTask(task)
    }

    fun conversationSnapshot(): String {
        val rows = turns.value.takeLast(24).map {
            JSONObject().put("speaker", if (it.fromUser) "user" else "assistant")
                .put("source_id", it.id).put("text", it.text.take(1500)).put("start_ms", it.startMs).put("end_ms", it.endMs)
        }.toMutableList()
        while (rows.size > 1 && JSONArray(rows).toString().length > 8000) rows.removeAt(0)
        return JSONArray(rows).toString()
    }

    fun stopAdmission() {
        accepting = false
        dispatch?.cancel()
        waiting.clear()
    }

    fun finish(): Job? {
        if (!active) return null
        active = false
        mutablePresentation.value = LiveVoicePresentation()
        presentationTaskId = null
        stopAdmission()
        observer?.cancel()
        archiveDebounce?.cancel()
        waiting.clear()
        // Same source/revision as incremental writes, including delegated turns linked to their task.
        return persistTurns(turns.value)
    }

    private fun persistTurns(source: List<LiveVoiceTurn>): Job? {
        val history = source.filter { it.text.isNotBlank() && (archived[it.id] ?: 0) < it.sourceRevision }
        if (history.isEmpty()) return archiveTail
        val conversationEpoch = epoch
        val previous = archiveTail
        return scope.launch {
            previous?.join()
            history.forEach { turn ->
                try {
                    PipoGraph.petMemory.upsertVoiceTurn(
                        if (turn.fromUser) PetMemory.ROLE_USER else PetMemory.ROLE_ASSISTANT,
                        turn.text, sourceId = turn.id, sourceRevision = turn.sourceRevision, sequence = turn.createdAtMs,
                        conversationEpoch = conversationEpoch,
                    )
                    archived[turn.id] = maxOf(archived[turn.id] ?: 0, turn.sourceRevision)
                    if (PipoGraph.petMemory.conversationEpoch() == conversationEpoch) onHistory(turn)
                } catch (error: kotlinx.coroutines.CancellationException) { throw error }
                catch (_: Exception) { mutableTaskStatus.value = "部分语音记录保存失败，已提交的任务仍保留" }
            }
        }.also { archiveTail = it }
    }

    private fun scheduleLearning(turn: LiveVoiceTurn) {
        learningJobs.remove(turn.id)?.cancel()
        val conversationEpoch = epoch
        learningJobs[turn.id] = scope.launch {
            // Quiet time is a stability heuristic, not a fabricated final-transcript event.
            delay(2500)
            try {
                if (PipoGraph.petMemory.conversationEpoch() == conversationEpoch)
                    PipoGraph.userTaste.learnVoiceConversation(turn.text, turn.id, turn.sourceRevision)
            } finally {
                if (learningJobs[turn.id] === kotlinx.coroutines.currentCoroutineContext()[Job]) learningJobs.remove(turn.id)
            }
        }
    }

    private fun scheduleDispatch() {
        if (!accepting || waiting.isEmpty() || dispatch?.isActive == true) return
        dispatch = scope.launch {
            // Delegation and transcript deltas are separate streams; allow late captions to catch up.
            delay(350)
            while (active && accepting && waiting.isNotEmpty()) {
                val delegation = waiting.first()
                val captionsStable = android.os.SystemClock.elapsedRealtime() - lastInputTranscriptAt >= 900
                if (!captionsStable || !inputIsQuiet()) {
                    if (System.currentTimeMillis() - delegation.receivedAt < 12_000) {
                        delay(150)
                        continue
                    }
                    waiting.removeFirst()
                    append("用户还在表达或转写尚未稳定，没有启动本次操作。先听完并澄清完整要求，再请求后台。", delegation.id, false)
                    continue
                }
                val userTurns = turns.value.filter {
                    it.fromUser && it.text.length > it.submittedLength && it.startMs <= delegation.offsetMs
                }.let { if (delegation.taskId == null) it.takeLast(1) else it }
                if (userTurns.isEmpty()) {
                    if (System.currentTimeMillis() - delegation.receivedAt < 2500) {
                        delay(150)
                        continue
                    }
                    waiting.removeFirst()
                    if (hasCallerInput) {
                        append("尚未收到这次请求的完整用户转写，没有启动新操作。请让用户再说一次具体要求。", delegation.id, true)
                    } else {
                        append("用户尚未开始本次通话的请求，没有启动操作。请保持聆听。", delegation.id, false)
                    }
                    continue
                }
                val text = userTurns.joinToString("\n") { it.text.drop(it.submittedLength) }.trim()
                val snapshot = conversationSnapshot()
                waiting.removeFirst()
                if (text.isBlank()) continue
                val callAtAdmission = callId
                val task = try {
                    if (delegation.taskId == null) submit(text, snapshot, userTurns)
                    else PipoGraph.agentTasks.appendLiveInput(delegation.taskId, delegation.inputSequence, text, snapshot,
                        sourceIds = userTurns.map { it.id }.toSet())
                } catch (error: kotlinx.coroutines.CancellationException) { throw error }
                catch (_: Exception) { null }
                if (!active || !accepting || callId != callAtAdmission) return@launch
                if (task == null) {
                    if (userTurns.any { accepted -> turns.value.any { it.id == accepted.id && it.sourceRevision != accepted.sourceRevision } }) {
                        waiting.addFirst(delegation.copy(receivedAt = System.currentTimeMillis()))
                        continue
                    }
                    if (delegation.taskId != null) {
                        lastDelegation = null
                        append("原委派已结束或被较新的要求更新，这段迟到转写未执行，不能追加到别的任务，也不能重做原操作。请先确认用户最新意图。",
                            delegation.id, false)
                        append("刚收到之前的一段补充：${text.take(220)}。这段补充尚未执行，需要与你确认现在是否按这个继续。", delegation.id, true)
                    } else append("还不能确定这次是讨论、更新口味还是修改任务，尚未执行操作。请用一个简短问题确认用户的具体意图。", delegation.id, true)
                    continue
                }
                val ids = userTurns.map { it.id }.toSet()
                mutableTurns.value = turns.value.map { current ->
                    userTurns.firstOrNull { it.id == current.id }?.let { accepted ->
                        current.copy(submitted = true, submittedLength = accepted.text.length)
                    } ?: current
                }
                persistTurns(userTurns)?.join()
                PipoGraph.petMemory.linkVoiceTurns(ids, task.id, epoch)
                // Latest request owns this task's feedback, so a correction cannot receive stale results.
                requests[task.id] = Request(delegation.id, task.userInputs.lastOrNull()?.sequence ?: 0)
                waitForReply(taskId = task.id)
                lastDelegation = delegation.copy(taskId = task.id, inputSequence = task.userInputs.lastOrNull()?.sequence ?: 0)
                if (turns.value.any { it.id in ids && it.text.length > it.submittedLength } && waiting.isEmpty()) {
                    waiting += requireNotNull(lastDelegation).copy(receivedAt = System.currentTimeMillis())
                }
                append("后台已收到要求，任务正在处理。尚未确认任何操作完成。", delegation.id, false)
                updateTask(task)
            }
        }
    }

    private fun updateTask(task: AgentTask) {
        val request = requests[task.id] ?: return
        if ((task.userInputs.lastOrNull()?.sequence ?: 0) > request.inputSequence) return
        if (task.status.isPending) {
            // Model commentary is a draft, never evidence that an operation has succeeded.
            val receipt = task.progressMessages.lastOrNull { !it.toolName.isNullOrBlank() }
            val progress = when (receipt?.toolState) {
                "accepted", "running", "retrying" -> "工具正在处理，请稍等；你可以继续补充想法"
                "failed" -> "工具遇到问题，正在处理后续步骤"
                "completed", "success", "succeeded" -> "已收到工具结果，正在整理回复"
                else -> "正在思考你的要求，你可以继续交流…"
            }
            mutableTaskStatus.value = progress
            if (request.lastProgress != progress) {
                request.lastProgress = progress
                append("后台仍在处理；本轮尚未结束，不得宣称整个任务完成。$progress", request.delegationId, false)
            }
        } else if (!request.finished) {
            request.finished = true
            if (presentationTaskId == task.id) waitForReply(taskId = task.id)
            val result = task.resultReply.ifBlank {
                "本轮未返回可播报内容，请查看聊天页中的状态。"
            }
            mutableTaskStatus.value = result.take(160)
            val receipts = task.progressMessages.filter {
                !it.toolName.isNullOrBlank() && it.toolName !in setOf("model_request", "context_compaction")
            }.takeLast(3)
                .joinToString("；") { "${it.toolName}:${it.toolState}，${it.text.take(60)}" }
            append("本轮回复已返回，不等于目标完成。工具回执摘要：${receipts.ifBlank { "无可确认的工具操作回执，只能作为讨论或内容回复" }}。只能据真实回执说对应操作完成。",
                request.delegationId, false)
            val parts = result.chunked(300)
            parts.forEachIndexed { index, part ->
                append("聊天 Agent 的完整回复，第 ${index + 1}/${parts.size} 段：$part", request.delegationId, false)
            }
            // A task inherited from chat can finish while the phone is still being answered.
            // Its result is available in chat and in the silent context above.
            if (!hasCallerInput) return
            append(if (parts.size == 1) "聊天 Agent 的本轮回复（保留问题与限制，不额外宣称任务完成）：$result"
                else "聊天 Agent 的完整回复已通过前面 ${parts.size} 段返回。请结合全部内容简短转述，保留问题、失败、未完成项和限制，必要时请用户查看聊天页的完整内容。不要自行增加完成声明。",
                request.delegationId, true)
        }
    }

    private fun waitForReply(boundaryMs: Long = -1L, taskId: String? = null) {
        // Keep a time floor after clearing the caption so late output cannot restore it.
        outputFloorMs = maxOf(outputFloorMs, boundaryMs, latestOutputEndMs)
        presentationTaskId = taskId
        mutablePresentation.value = LiveVoicePresentation(waiting = true)
    }

    private fun updateCaption(text: String, startMs: Long, endMs: Long) {
        if (startMs < outputFloorMs || startMs < latestOutputStartMs || endMs < latestOutputEndMs) return
        val previous = mutablePresentation.value
        if (previous.captionId.isEmpty() && startMs == latestOutputStartMs && endMs == latestOutputEndMs) return
        val continues = previous.captionId.isNotEmpty() && startMs - latestOutputEndMs < 1400
        mutablePresentation.value = LiveVoicePresentation(
            captionId = if (continues) previous.captionId else "live:$callId:caption:${++captionSequence}",
            caption = if (continues) previous.caption + text else text,
        )
        latestOutputStartMs = startMs
        latestOutputEndMs = endMs
    }

    private data class Delegation(val id: String, val offsetMs: Long, val receivedAt: Long,
        val taskId: String? = null, val inputSequence: Int = 0)
    private data class Request(val delegationId: String?, val inputSequence: Int,
        var lastProgress: String = "", var finished: Boolean = false)
}
