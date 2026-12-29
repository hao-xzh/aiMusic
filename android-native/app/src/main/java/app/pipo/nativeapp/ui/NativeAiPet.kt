package app.pipo.nativeapp.ui

import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateIntOffsetAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pipo.nativeapp.data.AiCaptionBus
import app.pipo.nativeapp.data.AiPetCommandBus
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.NativeSettings
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.agent.domain.AgentUiCard
import app.pipo.nativeapp.data.agent.memory.AgentLedgerStore
import app.pipo.nativeapp.data.agent.execute.PlayerAgentExecutor
import app.pipo.nativeapp.data.agent.runtime.AgentRuntime
import app.pipo.nativeapp.data.agent.runtime.SharedConversationContext
import app.pipo.nativeapp.data.agent.task.AgentTask
import app.pipo.nativeapp.data.agent.task.AgentTaskGateway
import app.pipo.nativeapp.data.agent.task.AgentTaskStatus
import app.pipo.nativeapp.data.voice.LiveVoicePhase
import app.pipo.nativeapp.data.voice.LiveVoicePreferencesStore
import app.pipo.nativeapp.playback.orchestrator.AgentQueueRequest
import app.pipo.nativeapp.playback.orchestrator.QueueCommitResult
import app.pipo.nativeapp.runtime.Amp
import app.pipo.nativeapp.runtime.AppForeground
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.sin
import org.json.JSONArray
import org.json.JSONObject

private fun AgentUiCard.toPetResultCard(): PetResultCard =
    when (kind) {
        AgentUiCard.Kind.Play -> PetResultCard.Play(
            count = count,
            artists = artists,
            covers = covers,
            insert = insert,
            similar = similar,
        )
        AgentUiCard.Kind.Mixtape -> stationId?.takeIf { it.isNotBlank() }
            ?.let { PetResultCard.Mixtape(stationId = it, label = label) }
            ?: PetResultCard.Action(icon = PetActionIcon.Error, label = "这段 Mixtape 的记录已失效", ok = false)
        AgentUiCard.Kind.StudioMixtape -> studioResultId?.takeIf { ok && it.isNotBlank() }
            ?.let { PetResultCard.StudioMixtape(it, label) }
            ?: PetResultCard.Action(icon = PetActionIcon.Error, label = "这段 Mixtape 的记录已失效", ok = false)
        AgentUiCard.Kind.Skip -> PetResultCard.Action(icon = PetActionIcon.Skip, label = label, ok = ok)
        AgentUiCard.Kind.Like -> PetResultCard.Action(icon = PetActionIcon.Like, label = label, ok = ok)
        AgentUiCard.Kind.Unlike -> PetResultCard.Action(icon = PetActionIcon.Unlike, label = label, ok = ok)
        AgentUiCard.Kind.PlaylistAdd -> PetResultCard.Action(icon = PetActionIcon.PlaylistAdd, label = label, ok = ok)
        AgentUiCard.Kind.PlaylistRemove -> PetResultCard.Action(icon = PetActionIcon.PlaylistRemove, label = label, ok = ok)
        AgentUiCard.Kind.Error -> PetResultCard.Action(icon = PetActionIcon.Error, label = label, ok = false)
    }

private suspend fun cardsForTask(context: android.content.Context, taskId: String, cards: List<AgentUiCard>): List<AgentUiCard> {
    val legacyPlayback = cards.filter { it.kind == AgentUiCard.Kind.Play && it.ok && !it.insert && it.trackIds.isEmpty() }
    if (legacyPlayback.size != 1 || cards.count { it.kind == AgentUiCard.Kind.Play && it.ok && !it.insert } != 1 ||
        cards.none { it.kind in setOf(AgentUiCard.Kind.Mixtape, AgentUiCard.Kind.StudioMixtape) && it.ok }) {
        return app.pipo.nativeapp.data.agent.domain.AgentResultCards.canonical(cards)
    }
    val enriched = withContext(Dispatchers.IO) {
        val confirmed = app.pipo.nativeapp.data.agent.execute.MediaControllerPlaybackTools.confirmedReplacementTrackIds(context, taskId)
        cards.map { card ->
            if (card.trackIds.isNotEmpty()) card else when (card.kind) {
                AgentUiCard.Kind.Mixtape -> card.copy(trackIds = card.stationId?.let(PipoGraph.djStations::byId)?.tracks.orEmpty().map { it.id })
                AgentUiCard.Kind.StudioMixtape -> card.copy(trackIds = card.studioResultId?.let { listOf("studio-mixtape:$it") }.orEmpty())
                AgentUiCard.Kind.Play -> if (card == legacyPlayback.single() && confirmed != null && confirmed.size == card.count)
                    card.copy(trackIds = confirmed) else card
                else -> card
            }
        }
    }
    return app.pipo.nativeapp.data.agent.domain.AgentResultCards.canonical(enriched)
}

private fun MutableList<PetMessage>.syncTaskCards(
    taskId: String, conversationSequence: Long?, createdAtMillis: Long, cards: List<AgentUiCard>,
) {
    removeAll { it.taskId == taskId && it.card != null && it.resultCardIndex !in cards.indices }
    cards.forEachIndexed { index, card -> upsertTaskCard(taskId, conversationSequence, createdAtMillis, index, card) }
}

private fun MutableList<PetMessage>.upsertTaskCard(
    taskId: String,
    conversationSequence: Long?,
    createdAtMillis: Long,
    cardIndex: Int,
    card: AgentUiCard,
) {
    val index = indexOfFirst { it.taskId == taskId && it.resultCardIndex == cardIndex && it.card != null }
    val message = PetMessage(
        fromUser = false,
        text = "",
        card = card.toPetResultCard(),
        createdAtMillis = createdAtMillis,
        taskId = taskId,
        conversationSequence = conversationSequence,
        resultCardIndex = cardIndex,
        isFinalReply = true,
    )
    if (index < 0) add(message) else if (this[index] != message) this[index] = message
}

@Composable
fun NativeAiPet(
    wakeProgress: androidx.compose.runtime.State<Float>,
    wakeStrength: androidx.compose.runtime.State<Float>,
    wakeConversationReady: androidx.compose.runtime.State<Boolean>,
    isPlaying: Boolean,
    currentTrack: app.pipo.nativeapp.data.NativeTrack?,
    currentQueue: List<app.pipo.nativeapp.data.NativeTrack>,
    currentTrackKey: String?,
    currentTitle: String,
    currentArtist: String,
    coverUrl: String?,
    onApplyAgentQueueRequest: suspend (AgentQueueRequest) -> QueueCommitResult,
    onPlayMixtape: (String) -> Boolean,
    onPlayStudioMixtape: (List<app.pipo.nativeapp.data.NativeTrack>) -> Boolean,
    onSkipFromAgent: () -> Unit,
    onOpenAiSettings: () -> Unit,
    modifier: Modifier = Modifier,
    showPlayerDecorations: Boolean = true,
) {
    val context = LocalContext.current
    val repository = PipoGraph.repository
    val aiConfig by repository.aiConfig.collectAsState(initial = app.pipo.nativeapp.data.AiConfigView("", emptyList()))
    remember(context) { LiveVoicePreferencesStore.initialize(context) }
    val livePreferences by LiveVoicePreferencesStore.state.collectAsState()
    val liveAvailable = aiConfig.activeProvider == "openai" && livePreferences.enabled &&
        aiConfig.providers.any { it.id == "openai" && it.model.isNotBlank() }
    val settings by repository.settings.collectAsState(initial = NativeSettings())
    val userFacts by PipoGraph.userTaste.userFacts.collectAsState()
    val coverCaption by AiCaptionBus.caption.collectAsState()
    val appInForeground by AppForeground.isForeground.collectAsState()
    val scope = rememberCoroutineScope()
    // 进程级保留，聊天覆盖层跨页面共享。
    // 冷启动由下方 LaunchedEffect 从 PetMemory 回填最近对话，不再是一进来就空白。
    val messages = PetChatStore.messages
    var open by remember { mutableStateOf(false) }
    var chatOpenEpoch by remember { mutableStateOf(0L) }
    var pending by remember { mutableStateOf(false) }
    var hasActiveTaskProgress by remember { mutableStateOf(false) }
    var startingConversation by remember { mutableStateOf(false) }
    var sendingMessage by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var hint by remember { mutableStateOf<String?>(null) }
    var showAiSetup by remember { mutableStateOf(false) }
    var focusInputOnOpen by remember { mutableStateOf(true) }
    // 最新一条助手回复（贴在底部输入条上方，6s 后自动消散）
    var latestReply by remember { mutableStateOf<String?>(null) }
    var conversationHydrated by remember { mutableStateOf(false) }

    // 冷启动回填：把 PetMemory 里持久化的最近对话还原成气泡。hydrateOnce 幂等，进程存活期间
    // 反复进出播放页不会重复回填，也不会覆盖本会话已累积的卡片；只有进程被杀后才真正再跑一次。
    LaunchedEffect(Unit) {
        val conversationContext = withContext(Dispatchers.IO) {
            runCatching { PipoGraph.petMemory.recentConversationContext() }
                .getOrDefault(app.pipo.nativeapp.data.PetMemory.ConversationContext())
        }
        PipoGraph.agentTasks.store.awaitLoaded()
        val taskSequenceById = PipoGraph.agentTasks.store.tasks.value.associate { task ->
            task.id to (task.conversationSequence.takeIf { it > 0L } ?: task.createdAt)
        }
        PetChatStore.hydrateOnce(conversationContext, taskSequenceById)
        conversationHydrated = true
    }
    val activeConversationEpoch = PetChatStore.conversationEpoch
    val agentContextJson = remember(currentTrack, currentQueue, userFacts, settings.personaId) {
        JSONObject()
            .put("currentTrack", currentTrack?.let { app.pipo.nativeapp.data.NativeTrackJson.encode(it, includeStreamUrl = it.musicSource == null) })
            .put("queue", JSONArray(currentQueue.take(24).map { app.pipo.nativeapp.data.NativeTrackJson.encode(it, includeStreamUrl = it.musicSource == null) }))
            .put("userFacts", userFacts)
            .put("persona", settings.personaId)
            .toString()
    }

    fun submitMessage(text: String, liveConversation: String? = null, onSubmitted: (AgentTask) -> Unit = {}) {
        if (text.isBlank() || startingConversation || sendingMessage) return
        val draft = input
        val conversationEpoch = PetChatStore.conversationEpoch.takeIf { conversationHydrated }
        val taskContext = JSONObject(agentContextJson)
            .apply { liveConversation?.takeIf { it.isNotBlank() }?.let { put("liveConversation", it) } }
            .toString()
        sendingMessage = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val submittedTask = try {
                ensureActive()
                val task = withContext(NonCancellable) {
                    PipoGraph.agentTasks.submit(
                        text, contextJson = taskContext, expectedConversationEpoch = conversationEpoch,
                        onFinished = { finishedTask, result ->
                            scope.launch reply@ {
                                if (!PetChatStore.isCurrentConversation(finishedTask.conversationEpoch)) return@reply
                                latestReply = result.getOrNull()?.reply?.takeIf { it.isNotBlank() }
                                latestReply?.let { AiCaptionBus.show(it) }
                            }
                        },
                    )
                }
                ensureActive()
                task ?: return@launch
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                ensureActive()
                if (conversationEpoch == null || PetChatStore.isCurrentConversation(conversationEpoch)) {
                    if (input.isBlank() && draft.isBlank()) input = text
                    Toast.makeText(context, "消息保存失败，请重试", Toast.LENGTH_SHORT).show()
                }
                return@launch
            } finally {
                sendingMessage = false
            }
            if (!conversationHydrated || PetChatStore.isCurrentConversation(submittedTask.conversationEpoch)) {
                if (input == draft && draft.trim() == text) input = ""
                PetBubbleState.lastUserContext = text
                val submittedInput = submittedTask.userInputs.lastOrNull()
                if (messages.none { it.taskId == submittedTask.id && it.fromUser && it.inputSequence == submittedInput?.sequence }) {
                    messages += PetMessage(
                        fromUser = true, text = text, taskId = submittedTask.id,
                        createdAtMillis = submittedInput?.createdAtMs?.takeIf { it > 0L } ?: submittedTask.createdAt,
                        inputSequence = submittedInput?.sequence, timelineOrder = submittedInput?.timelineOrder ?: 0L,
                        conversationSequence = submittedTask.conversationSequence.takeIf { it > 0L } ?: submittedTask.createdAt,
                    )
                    PetChatStore.sortMessages()
                }
                onSubmitted(submittedTask)
            }
        }
    }

    var voiceBaseText by remember { mutableStateOf("") }
    val (voice, toggleVoice) = rememberAssistantVoiceInput(open && appInForeground && !startingConversation) { transcript ->
        input = listOf(voiceBaseText, transcript).filter { it.isNotBlank() }.joinToString(" ")
    }
    val voiceKeyboard = LocalSoftwareKeyboardController.current
    val voiceFocus = androidx.compose.ui.platform.LocalFocusManager.current
    val latestSubmitMessage = rememberUpdatedState<(String) -> Unit> { submitMessage(it) }
    val (liveCall, startLiveCall) = rememberAssistantLiveVoice(
        active = open && appInForeground && !startingConversation,
        available = liveAvailable,
        repository = repository,
        taskContext = agentContextJson,
    )
    // PCM level updates redraw the small voice control, not the entire message list.
    val liveState by remember(liveCall) {
        liveCall.session.state.map { it.copy(level = 0f, outputLevel = 0f, lastInputVoiceAtMs = 0L) }
            .distinctUntilChanged()
    }.collectAsState(initial = app.pipo.nativeapp.data.voice.LiveVoiceState())
    val liveVisible = liveCall.loading || liveState.active || liveState.phase == LiveVoicePhase.Closing
    val interruptedAt = liveState.interruptedAtMs
    var announcedInterruption by rememberSaveable { mutableStateOf(0L) }
    var redialedInterruption by rememberSaveable { mutableStateOf(0L) }
    LaunchedEffect(interruptedAt, liveVisible, open, appInForeground) {
        if (!liveVisible && appInForeground && interruptedAt > announcedInterruption &&
            liveCall.session.state.value.interruptedAtMs == interruptedAt) {
            announcedInterruption = interruptedAt
            if (!open) {
                val message = if (liveAvailable) "实时通话已断开。打开聊天可重新拨打。" else "实时通话已断开。"
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun dialLiveCall() {
        redialedInterruption = interruptedAt
        liveCall.notice = null
        focusInputOnOpen = false
        voiceFocus.clearFocus()
        voiceKeyboard?.hide()
        voice.cancel()
        startLiveCall()
    }
    // Voice deltas belong to the call's subtitles. Keep their durable context, but show
    // only normal messages and actual task results in the text conversation.
    val chatMessages = messages.filter { it.taskId?.startsWith("live:") != true }
        .sortedBy { it.conversationSequence ?: it.createdAtMillis }
    var liveDockRight by rememberSaveable(liveCall.callToken) { mutableStateOf(true) }
    var liveDockHeight by rememberSaveable(liveCall.callToken) { mutableFloatStateOf(0.74f) }
    LaunchedEffect(open, repository) {
        if (open) repository.refreshAiConfig()
    }

    fun startNewConversation() {
        if (startingConversation) return
        if (liveCall.hasCall) {
            Toast.makeText(context, "请先挂断当前通话，再新建对话", Toast.LENGTH_SHORT).show()
            return
        }
        startingConversation = true
        voice.cancel()
        scope.launch {
            try {
                val epoch = app.pipo.nativeapp.data.agent.lifecycle.AgentStorageLifecycle.newConversation(context)
                PetChatStore.clear(epoch)
                PetBubbleState.resetForNewQueue()
                input = ""
                latestReply = null
                pending = false
                hasActiveTaskProgress = false
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                Toast.makeText(context, "新建对话失败，请重试", Toast.LENGTH_SHORT).show()
            } finally {
                startingConversation = false
            }
        }
    }

    // latestReply 的自动消散
    LaunchedEffect(latestReply) {
        if (latestReply != null) {
            delay(6000)
            latestReply = null
        }
    }
    LaunchedEffect(Unit) {
        AiPetCommandBus.commands.collect { command ->
            when (command) {
                AiPetCommandBus.Command.OpenChat, AiPetCommandBus.Command.OpenAssistant, AiPetCommandBus.Command.RecommendMusic -> {
                    focusInputOnOpen = command == AiPetCommandBus.Command.OpenChat
                    open = true
                    hint = null
                    if (command == AiPetCommandBus.Command.RecommendMusic) {
                        repository.refreshAiConfig()
                        val config = repository.aiConfig.first()
                        if (config.providers.any { it.id == config.activeProvider && it.hasKey }) {
                            latestSubmitMessage.value("根据我的听歌偏好，为我挑选并播放几首适合现在听的歌；如果偏好信息不足，先推荐一些耐听的歌曲。")
                        } else {
                            showAiSetup = true
                        }
                    }
                    DiagnosticsLogStore.record(
                        area = "ai_pet",
                        event = "open_from_shortcut",
                        fields = mapOf("hideOrb" to settings.hideAiPetOrb),
                    )
                }
            }
        }
    }
    // Observe durable task state so leaving/re-entering the player does not cancel the visual state.
    LaunchedEffect(conversationHydrated, activeConversationEpoch) {
        if (!conversationHydrated) return@LaunchedEffect
        PipoGraph.agentTasks.store.tasks.collect { tasks ->
            val currentConversationTasks = tasks
                .filter { PetChatStore.isCurrentConversation(it.conversationEpoch) }
                .sortedWith(compareBy<AgentTask> { it.conversationSequence }.thenBy { it.createdAt })
            val activeStatuses = setOf(AgentTaskStatus.QUEUED, AgentTaskStatus.RUNNING, AgentTaskStatus.WAITING_STUDIO)
            pending = currentConversationTasks.any { it.status in activeStatuses }
            hasActiveTaskProgress = currentConversationTasks.any {
                it.status in activeStatuses && it.progressMessages.isNotEmpty()
            }
            // 仍只用队列末三组补上进程死亡时尚未来得及写入 PetMemory 的显示；
            // 对话持久历史本身由上面的 hydrateOnce 负责，避免把完整任务队列当作历史来源。
            val recentTasks = currentConversationTasks.takeLast(3)
            currentConversationTasks.filter { task -> task in recentTasks || task.status in activeStatuses ||
                messages.any { it.taskId == task.id && it.fromUser } }
                .forEach { task ->
                    if (!PetChatStore.isCurrentConversation(task.conversationEpoch)) return@forEach
                    val hasUser = messages.any {
                        it.taskId == task.id && it.fromUser && it.inputSequence == null && it.card == null
                    }
                    task.userInputs.forEach { userInput ->
                        val existing = messages.indexOfFirst { it.taskId == task.id && it.fromUser && it.inputSequence == userInput.sequence }
                        val userMessage = PetMessage(
                                fromUser = true, text = userInput.text,
                                createdAtMillis = userInput.createdAtMs.takeIf { it > 0L }
                                    ?: messages.getOrNull(existing)?.createdAtMillis ?: task.createdAt,
                                taskId = task.id, inputSequence = userInput.sequence,
                                conversationSequence = task.conversationSequence.takeIf { it > 0L } ?: task.createdAt,
                                timelineOrder = userInput.timelineOrder,
                            )
                        if (existing < 0) messages += userMessage
                        else if (messages[existing] != userMessage) messages[existing] = userMessage
                    }
                    if (!hasUser && task.userText.isNotBlank()) {
                        messages += PetMessage(
                            fromUser = true,
                            text = task.userText,
                            createdAtMillis = task.createdAt,
                            taskId = task.id,
                            conversationSequence = task.conversationSequence.takeIf { it > 0L } ?: task.createdAt,
                        )
                    }
                    val replyIndex = messages.indexOfFirst {
                        it.taskId == task.id && it.isAssistantReply
                    }
                    if ((task.status.hasResult || task.status == AgentTaskStatus.CANCELLED) && task.resultReply.isNotBlank()) {
                        if (replyIndex < 0) {
                            messages += PetMessage(
                                fromUser = false,
                                text = task.resultReply,
                                createdAtMillis = task.updatedAt,
                                taskId = task.id,
                                conversationSequence = task.conversationSequence.takeIf { it > 0L } ?: task.createdAt,
                                isFinalReply = true,
                            )
                        } else {
                            val reply = messages[replyIndex].copy(text = task.resultReply,
                                createdAtMillis = task.updatedAt, isFinalReply = true)
                            if (messages[replyIndex] != reply) messages[replyIndex] = reply
                        }
                    } else if (replyIndex >= 0) {
                        messages.removeAt(replyIndex)
                    }
                }
            currentConversationTasks.filter { task -> messages.any { it.taskId == task.id && it.fromUser } }.forEach { task ->
                if (!PetChatStore.isCurrentConversation(task.conversationEpoch)) return@forEach
                val sequence = task.conversationSequence.takeIf { it > 0L } ?: task.createdAt
                val completed = !task.status.isPending
                if (!completed) messages.removeAll { it.taskId == task.id && it.card != null }
                task.progressMessages.forEachIndexed { arrayIndex, progress ->
                    val progressIndex = if (progress.timelineOrder > 0L)
                        progress.timelineOrder.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else arrayIndex
                    val existingIndex = messages.indexOfFirst { it.taskId == task.id && it.progressIndex == progressIndex }
                    val repeatedFinalReply = completed && arrayIndex == task.progressMessages.lastIndex &&
                        progress.toolName == null && progress.text == task.resultReply
                    if (repeatedFinalReply) {
                        if (existingIndex >= 0) messages.removeAt(existingIndex)
                    } else {
                        val message = PetMessage(
                            fromUser = false,
                            text = progress.text,
                            createdAtMillis = progress.createdAtMs.takeIf { it > 0L } ?: task.createdAt,
                            taskId = task.id,
                            conversationSequence = sequence,
                            progressIndex = progressIndex,
                            toolName = progress.toolName,
                            toolState = if (completed && progress.toolState == "running") "interrupted" else progress.toolState,
                            taskPending = task.status.isPending,
                            timelineOrder = progress.timelineOrder,
                        )
                        if (existingIndex < 0) {
                            messages += message
                        } else if (messages[existingIndex] != message) {
                            messages[existingIndex] = message
                        }
                    }
                }
                if (task.status.hasResult) {
                    val cards = cardsForTask(context, task.id, task.resultCards)
                    if (!PetChatStore.isCurrentConversation(task.conversationEpoch)) return@forEach
                    messages.syncTaskCards(
                        taskId = task.id,
                        conversationSequence = sequence,
                        createdAtMillis = task.updatedAt,
                        cards = cards,
                    )
                } else if (task.status == AgentTaskStatus.FAILED && task.resultReply.isNotBlank()) {
                    messages.upsertTaskCard(
                        taskId = task.id, conversationSequence = sequence, createdAtMillis = task.updatedAt,
                        cardIndex = 0, card = AgentUiCard(kind = AgentUiCard.Kind.Error, label = task.resultReply, ok = false),
                    )
                }
            }
            PetChatStore.sortMessages()
        }
    }

    // open 镜像到共享状态，驱动播放页折射和彩光共用的入场时钟。
    LaunchedEffect(open) {
        AiPetCommandBus.isOpen.value = open
        if (open) chatOpenEpoch += 1L
    }
    DisposableEffect(Unit) { onDispose { AiPetCommandBus.isOpen.value = false } }

    if (showAiSetup) {
        AlertDialog(
            onDismissRequest = { showAiSetup = false },
            title = { Text("需要先配置 AI 服务") },
            text = { Text("选择 AI 服务商并填写 API Key 后，Pipo 就能根据你的口味选歌并播放。") },
            confirmButton = { TextButton(onClick = { showAiSetup = false; open = false; onOpenAiSettings() }) { Text("去配置") } },
            dismissButton = { TextButton(onClick = { showAiSetup = false }) { Text("稍后") } },
        )
    }

    // 锚点：cover rect 在 → attached 模式（贴封面右下内侧）；不在 → free（屏幕右下）
    val anchor = LocalCoverAnchor.current
    val coverRect = anchor.state.value.rect
    // 封面采样色统一驱动宠物、输入条和回复气泡，避免常驻球体在播放页里突兀。
    val coverEdges = useCoverEdgeColors(coverUrl)
    val petPalette = rememberPetPalette(coverEdges)
    val latestCurrentTrack = rememberUpdatedState(currentTrack)
    val latestCurrentQueue = rememberUpdatedState(currentQueue)
    val agentRuntime = remember(repository, context) {
        AgentRuntime(
            repository = repository,
            ledger = AgentLedgerStore(context),
        )
    }

    // The durable coordinator owns execution; this gateway is only the current UI/player bridge.
    // It is registered process-wide and removed when this composable leaves the tree.
    val taskGateway = remember(repository, context, settings.personaId, userFacts) {
        object : AgentTaskGateway {
            override suspend fun execute(task: AgentTask): app.pipo.nativeapp.data.agent.domain.TurnOutcome {
                val promptContext = SharedConversationContext.read(task.conversationEpoch, includeTaste = false)
                val snapshotTrack = latestCurrentTrack.value
                val snapshotQueue = latestCurrentQueue.value
                val executor = PlayerAgentExecutor(
                    playbackContext = context,
                    repository = repository,
                    sourceUserText = task.userText,
                    taskId = task.id,
                    expectedSelectionRevision = JSONObject(task.contextJson.ifBlank { "{}" })
                        .takeIf { it.has("manualSelectionRevision") }?.optLong("manualSelectionRevision"),
                )
                return agentRuntime.handle(
                    input = promptContext.agentInput(task, snapshotTrack, snapshotQueue),
                    executor = executor,
                )
            }
        }
    }
    DisposableEffect(taskGateway) {
        PipoGraph.agentTasks.registerGateway(taskGateway)
        onDispose { PipoGraph.agentTasks.unregisterGateway(taskGateway) }
    }

    // 风场弹簧物理 + 节拍包络 —— 镜像 src/components/AiPet.tsx 159-289 行
    //   - 三层不同频率正弦叠加形成"自然风"
    //   - amp 瞬时尖峰 (norm > ampSlow + 0.12) → velocity 推一拍 + beatLevel 拉满
    //   - 弹簧-阻尼 K=20 / C=3.6 让摆动自然回弹
    //   - 节拍包络 110ms 半衰期指数衰减
    val sway = remember { mutableFloatStateOf(0f) }
    val pulseScale = remember { mutableFloatStateOf(1f) }
    val haloPulse = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(settings.hideAiPetOrb, isPlaying, showPlayerDecorations) {
        if (settings.hideAiPetOrb || !showPlayerDecorations) {
            sway.floatValue = 0f
            pulseScale.floatValue = 1f
            haloPulse.floatValue = 0f
            return@LaunchedEffect
        }
        // 没在播放 → 缓动落位后停掉这条 60fps 风场循环。之前不管放没放、只要停在播放页就
        // 一直 60fps 写 sway/scale/halo 驱动重绘，待机白烧。isPlaying 变 true 时本 effect
        // 自动重启，重新进入下面的风场循环；播放中的"思考摆动"仍由循环内 pending 分支处理。
        if (!isPlaying) {
            var settleNs = 0L
            while (kotlin.math.abs(sway.floatValue) > 0.05f ||
                kotlin.math.abs(pulseScale.floatValue - 1f) > 0.002f
            ) {
                androidx.compose.runtime.withFrameNanos { ns ->
                    val dt = if (settleNs == 0L) 0.016f else
                        kotlin.math.min(0.05f, (ns - settleNs) / 1_000_000_000f)
                    settleNs = ns
                    val k = 1f - kotlin.math.exp(-dt / 0.18f)
                    sway.floatValue += (0f - sway.floatValue) * k
                    pulseScale.floatValue += (1f - pulseScale.floatValue) * k
                }
            }
            sway.floatValue = 0f
            pulseScale.floatValue = 1f
            return@LaunchedEffect
        }
        val rnd = kotlin.random.Random(System.currentTimeMillis())
        val phaseA = rnd.nextFloat() * 2f * PI.toFloat()
        val phaseB = rnd.nextFloat() * 2f * PI.toFloat()
        val phaseC = rnd.nextFloat() * 2f * PI.toFloat()
        var angle = 0f
        var velocity = 0f
        var ampSmooth = 0f
        var ampSlow = 0f
        var beatLevel = 0f
        var lastBeatAt = 0L
        var nextGustAt = 0L
        var lastNs = 0L
        // 呼吸光晕用单独 phase（独立于风场，1Hz 固定，跟 React `claudioPulse` 类似）
        var haloPhase = 0f

        while (true) {
            androidx.compose.runtime.withFrameNanos { ns ->
                val dt = if (lastNs == 0L) 0.016f else
                    kotlin.math.min(0.05f, kotlin.math.max(0.001f, (ns - lastNs) / 1_000_000_000f))
                lastNs = ns
                val now = ns / 1_000_000L
                val tSec = ns / 1_000_000_000f

                // amp 归一化 + EMA
                val rawAmp = Amp.flow.value
                val norm = ((rawAmp - 0.25f) / 0.7f).coerceIn(0f, 1f)
                val ampLerp = 1f - kotlin.math.exp(-dt / 0.2f)
                ampSmooth += (norm - ampSmooth) * ampLerp
                val slowLerp = 1f - kotlin.math.exp(-dt / 0.8f)
                ampSlow += (norm - ampSlow) * slowLerp

                // 三层风
                val breeze = (
                    sin(tSec * 0.18f + phaseA) * 1.0f +
                    sin(tSec * 0.31f + phaseB) * 0.55f +
                    sin(tSec * 0.49f + phaseC) * 0.3f
                ) * ampSmooth * 3.4f

                // 节拍冲量
                val beatExcess = norm - ampSlow
                if (beatExcess > 0.12f && now - lastBeatAt > 160 && ampSmooth > 0.05f) {
                    val impulse = 5f + beatExcess * 26f
                    val dir = if (kotlin.math.abs(velocity) > 1.5f) {
                        if (velocity >= 0f) 1f else -1f
                    } else if (rnd.nextFloat() > 0.5f) 1f else -1f
                    velocity += impulse * dir
                    beatLevel = kotlin.math.min(1f, beatLevel + 0.6f + beatExcess * 1.4f)
                    lastBeatAt = now
                }
                val beatDecay = 1f - kotlin.math.exp(-dt / 0.16f)
                beatLevel += (0f - beatLevel) * beatDecay

                // 阵风冲量
                if (now >= nextGustAt) {
                    if (ampSmooth > 0.08f) {
                        val musicLift = 0.8f + ampSmooth * 1.9f
                        val mag = (5f + rnd.nextFloat() * 6f) * musicLift
                        val dir = if (rnd.nextFloat() > 0.5f) 1f else -1f
                        velocity += mag * dir
                    }
                    nextGustAt = now + 1500 + (rnd.nextFloat() * 3300).toLong() - (ampSmooth * 1800).toLong()
                }

                // 弹簧-阻尼 K=20 C=3.6
                val target = breeze * 2.8f
                val accel = (target - angle) * 20f - velocity * 3.6f
                velocity += accel * dt
                angle += velocity * dt
                if (angle > 18f) { angle = 18f; if (velocity > 0f) velocity = 0f }
                else if (angle < -18f) { angle = -18f; if (velocity < 0f) velocity = 0f }

                if (pending) {
                    val thinkingSway = sin(tSec * 2f * PI.toFloat() * 1.8f) * 8f
                    angle += (thinkingSway - angle) * (1f - kotlin.math.exp(-dt / 0.15f))
                    sway.floatValue = angle
                    pulseScale.floatValue = 1f + 0.08f * sin(tSec * 2f * PI.toFloat() * 1.5f)
                    haloPhase += dt * 2.0f
                    haloPulse.floatValue = 0.5f + 0.5f * sin(haloPhase * 2f * PI.toFloat())
                } else {
                    sway.floatValue = angle
                    // 节拍 punch：拍中瞬间主球微胀
                    pulseScale.floatValue = 1f + ampSmooth * 0.06f + beatLevel * 0.10f

                    // 呼吸光晕：1.0 Hz
                    haloPhase += dt * (1f + ampSmooth * 0.4f)
                    haloPulse.floatValue = 0.5f + 0.5f * sin(haloPhase * 2f * PI.toFloat())
                }
            }
        }
    }
    // 每日首开招呼
    LaunchedEffect(settings.aiNarration, appInForeground, showPlayerDecorations) {
        if (!settings.aiNarration || !appInForeground || !showPlayerDecorations) return@LaunchedEffect
        if (shouldGreetToday(context)) {
            // USER 部分对齐 React generateDailyGreeting：当下 + 天气 + 口味画像 + 跨 session 记忆
            val weather = runCatching { app.pipo.nativeapp.data.Weather.get() }.getOrNull()
            val ctxLine = app.pipo.nativeapp.data.AppContext.describe(weather)
            val profile = PipoGraph.tasteProfileStore.flow.value
            val profileHint = profile?.summary?.takeIf { it.isNotBlank() }?.let { "(TA 的音乐画像:$it)" } ?: ""
            val digest = app.pipo.nativeapp.data.AppContext.memoryDigest()
            val user = listOf(
                "当下:$ctxLine",
                profileHint,
                digest?.let { "TA 的人:$it" } ?: "",
            ).filter { it.isNotEmpty() }.joinToString("\n")

            if (!AppForeground.isForeground.value) return@LaunchedEffect
            val text = try {
                repository.aiChat(
                    system = app.pipo.nativeapp.data.PetPersona.fromId(settings.personaId).greetingSystemPrompt,
                    user = user.ifBlank { "当下:$ctxLine" },
                    temperature = 0.95f,
                    maxTokens = 80,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }?.takeIf { it.isNotBlank() }
                ?.trim()
                ?.trim('「', '」', '『', '』', '"', '\'', '“', '”')
                ?.take(80)
            if (text != null) {
                markGreeted(context)
                AiCaptionBus.show(text)
                hint = text
                delay(5500)
                hint = null
            }
        }
    }

    val density = androidx.compose.ui.platform.LocalDensity.current
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val petSizePx = with(density) { 36.dp.toPx() }
    val freePadEndPx = with(density) { 18.dp.toPx() }
    val freePadBottomPx = with(density) { 96.dp.toPx() }
    val screenW = with(density) { configuration.screenWidthDp.dp.toPx() }
    val screenH = with(density) { configuration.screenHeightDp.dp.toPx() }

    val targetOffset = if (coverRect != null) {
        // attached：orb 悬挂在封面下方 14dp 的"绳子距离"，水平方向内缩 14dp 让 orb 右边沿
        // 不超出封面右边沿。React 原版让 orb 略微突出 8dp，这里走更安全的"完全在封面之下"。
        val inset = with(density) { 14.dp.toPx() }
        androidx.compose.ui.unit.IntOffset(
            x = (coverRect.right - petSizePx - inset).toInt(),  // orb top-left X
            y = (coverRect.bottom + inset).toInt(),               // orb top-left Y（封面下方）
        )
    } else {
        // free：orb 钉到屏幕右下角内缩 18dp / 96dp（让 nav 图标行的位置）
        androidx.compose.ui.unit.IntOffset(
            x = (screenW - petSizePx - freePadEndPx).toInt(),
            y = (screenH - petSizePx - freePadBottomPx).toInt(),
        )
    }

    val animatedOffset by animateIntOffsetAsState(
        targetValue = targetOffset,
        animationSpec = tween(durationMillis = 600, easing = PipoMotion.FlipEase),
        label = "petAnchor",
    )

    val keyboard = LocalSoftwareKeyboardController.current

    // 面板打开时，系统返回键 / 返回手势 = 关闭面板。这是最稳的关闭途径，跟圆球是否隐藏、
    // 面板撑多高都无关 —— 修「面板全屏后盖住点击关闭层、又没圆球，结果关不掉」的死角。
    // open=false 时本 handler 关闭，返回键交还给 PipoNativeApp 的路由 BackHandler。
    BackHandler(enabled = open) {
        keyboard?.hide()
        open = false
    }

    val conversationVisible = open && wakeConversationReady.value

    // 对话与输入框由共享动效时钟放行，避免键盘在彩光展开前抢先弹出。
    val backdropIntensity by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (open) 1f else 0f,
        animationSpec = tween(if (open) 480 else 900, easing = androidx.compose.animation.core.CubicBezierEasing(0.16f, 1f, 0.3f, 1f)),
        label = "aiBackdrop",
    )

    Box(modifier = modifier) {
        // 底部彩光独立绘制，输入框的 IME padding 不参与光效布局。
        // intensity≤0 时内部直接 return,关闭态零开销。
        AiChatBackdrop(
            wakeProgress = wakeProgress,
            wakeStrength = wakeStrength,
            intensity = backdropIntensity,
        )

        // 对话控件之外仍可点击收起。
        if (open) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {
                            keyboard?.hide()
                            open = false
                        },
                    ),
            )
        }

        // 隐藏圆球时：AI 的话落在播放页底部按钮下方的空白区，logo + 一句话，自动消散。
        val coverCaptionText = if (showPlayerDecorations && settings.hideAiPetOrb && !open && !liveVisible) {
            (coverCaption?.text ?: AiCaptionBus.compact(hint ?: latestReply))
                .takeIf { it.isNotBlank() }
        } else null
        AnimatedVisibility(
            visible = coverCaptionText != null,
            enter = fadeIn(tween(220)) + slideInVertically(
                animationSpec = tween(260, easing = PipoMotion.FlipEase),
                initialOffsetY = { it / 3 },
            ),
            exit = fadeOut(tween(180)) + slideOutVertically(
                animationSpec = tween(180),
                targetOffsetY = { it / 3 },
            ),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
        ) {
            CoverAiCaption(coverCaptionText.orEmpty(), palette = petPalette, isPlaying = isPlaying)
        }

        // 背景覆盖整个视口，安全区和键盘只改变内容的可用空间。
        AnimatedVisibility(
            visible = conversationVisible,
            enter = fadeIn(tween(AssistantConversationFadeMillis, easing = LinearEasing)),
            exit = fadeOut(tween(150)),
            modifier = Modifier.fillMaxSize(),
        ) {
            val conversationEntered = transition.currentState == EnterExitState.Visible &&
                transition.targetState == EnterExitState.Visible
            val composerMotion = Modifier.animateEnterExit(
                enter = EnterTransition.None,
                exit = slideOutVertically(
                    animationSpec = tween(durationMillis = 220, easing = PipoMotion.CloseEase),
                    targetOffsetY = { it },
                ),
            )
            Box(
                modifier = Modifier.fillMaxSize().background(Color(0xFF121720)),
                contentAlignment = Alignment.TopCenter,
            ) {
                if (liveVisible) {
                    LiveVoicePanel(liveCall, petPalette,
                        onMinimize = { keyboard?.hide(); open = false },
                        modifier = Modifier.fillMaxSize())
                } else Column(
                    modifier = Modifier.safeDrawingPadding().widthIn(max = 620.dp).fillMaxSize()
                        .padding(bottom = 8.dp),
                ) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                        horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        enabled = !startingConversation,
                        onClick = { startNewConversation() },
                        modifier = Modifier.padding(end = 10.dp),
                    ) {
                        Text("新建对话", color = petPalette.accent, fontSize = 14.sp)
                    }
                    }
                    if (!liveVisible && interruptedAt > 0L) {
                        val redialNotice = liveCall.notice.takeIf { redialedInterruption == interruptedAt }
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                redialNotice ?: liveState.message.ifBlank { "实时通话已断开" },
                                color = Color(0xFFFF9AA8),
                                fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (liveAvailable) {
                                TextButton(
                                    onClick = ::dialLiveCall,
                                    enabled = appInForeground && !startingConversation && !sendingMessage && !liveCall.loading,
                                ) {
                                    Text("重新拨打", color = petPalette.accent, maxLines = 1)
                                }
                            }
                        }
                    } else if (!liveVisible && liveAvailable) {
                        (liveCall.notice ?: liveState.message.takeIf { it.isNotBlank() })?.let {
                            Text(it, color = if (liveState.phase == LiveVoicePhase.Error) Color(0xFFFF9AA8) else Color.White.copy(alpha = 0.60f),
                                fontSize = 12.sp, modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp))
                        }
                    }
                    if (chatMessages.isNotEmpty() || pending) {
                        ChatHistoryPanel(
                            messages = chatMessages,
                            showThinking = pending && !hasActiveTaskProgress,
                            palette = petPalette,
                            onPlayMixtape = { stationId ->
                                if (!onPlayMixtape(stationId)) {
                                    Toast.makeText(context, "这段 Mixtape 暂时无法播放", Toast.LENGTH_SHORT).show()
                                }
                            },
                            studioPreviewEnabled = open && appInForeground,
                            studioPreviewEpoch = activeConversationEpoch,
                            chatOpenEpoch = chatOpenEpoch,
                            onPlayStudioMixtape = { track ->
                                if (!onPlayStudioMixtape(track)) {
                                    Toast.makeText(context, "这段 Mixtape 暂时无法播放", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                    } else if (conversationHydrated && messages.isEmpty() && !startingConversation && !hasActiveTaskProgress && !liveVisible) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            PipoEmptyArtwork(EmptyArtworkKind.Chat, size = 140.dp)
                        }
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    AnimatedVisibility(
                        visible = messages.isEmpty() && !pending && !liveVisible,
                        enter = fadeIn(tween(AssistantConversationFadeMillis, easing = LinearEasing)),
                        exit = fadeOut(tween(140)),
                    ) {
                        SuggestedChips(
                            hints = SUGGESTED_PROMPTS,
                            palette = petPalette,
                            onPick = { input = it },
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                    }
                    Box(composerMotion) {
                        PetCommandBar(
                            palette = petPalette,
                            input = input,
                            pending = pending,
                            actionsEnabled = !sendingMessage && !startingConversation,
                            hintText = if (liveVisible) "输入消息…" else if (messages.isEmpty()) EMPTY_HINT else "输入消息…",
                            requestKeyboard = focusInputOnOpen && conversationVisible && conversationEntered && !liveVisible,
                            onInputChange = { voice.cancel(); input = it },
                            onSend = {
                                voice.cancel()
                                val text = input.trim()
                                val callToken = liveCall.callToken.takeIf { liveState.active }
                                val snapshot = callToken?.let { liveCall.bridge.conversationSnapshot() }
                                submitMessage(text, snapshot) { task ->
                                    if (callToken != null && callToken == liveCall.callToken) liveCall.bridge.typedTask(task, text)
                                }
                            },
                            onStop = {
                                val epoch = PetChatStore.conversationEpoch
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    try {
                                        PipoGraph.agentTasks.cancelConversation(epoch)
                                    } catch (error: CancellationException) {
                                        throw error
                                    } catch (_: Exception) {
                                        Toast.makeText(context, "任务未能停止，请重试", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            voiceBusy = voice.listening || voice.processing,
                            voiceEnabled = appInForeground && !liveVisible && !startingConversation && !sendingMessage,
                            voiceActionLabel = if (liveAvailable) "选择语音方式" else "语音转文字",
                            voiceStatus = if (liveCall.loading) "正在准备通话…" else voice.status,
                            onVoice = {
                                voiceFocus.clearFocus()
                                voiceKeyboard?.hide()
                                if (!voice.listening && !voice.processing) voiceBaseText = input.trim()
                                toggleVoice()
                            },
                            onLiveVoice = if (liveAvailable) ::dialLiveCall else null,
                            onTextMode = { voice.cancel() },
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = !open && liveVisible,
            enter = fadeIn(tween(180)), exit = fadeOut(tween(120)),
            modifier = Modifier.fillMaxSize(),
        ) {
            FloatingLiveVoiceOrb(liveCall, petPalette,
                dockRight = liveDockRight, heightFraction = liveDockHeight,
                onDock = { right, fraction -> liveDockRight = right; liveDockHeight = fraction },
                onOpen = { focusInputOnOpen = false; hint = null; open = true },
                modifier = Modifier.fillMaxSize())
        }

        // ---- Hint 气泡：仍贴 orb（panel 关闭状态下才显示）----
        AnimatedVisibility(
            visible = showPlayerDecorations && hint != null && !open && !settings.hideAiPetOrb && !liveVisible,
            enter = fadeIn(tween(200)) + scaleIn(tween(220), initialScale = 0.92f),
            exit = fadeOut(tween(180)) + scaleOut(tween(180), targetScale = 0.92f),
            modifier = Modifier.layout { measurable, _ ->
                val placeable = measurable.measure(androidx.compose.ui.unit.Constraints())
                layout(placeable.width, placeable.height) {
                    val gap = with(density) { 8.dp.toPx() }
                    val anchorRight = (animatedOffset.x + petSizePx).toInt()
                    val anchorBottom = (animatedOffset.y - gap).toInt()
                    placeable.placeRelative(
                        x = (anchorRight - placeable.width).coerceAtLeast(0),
                        y = (anchorBottom - placeable.height).coerceAtLeast(0),
                    )
                }
            },
        ) {
            HintBubble(hint.orEmpty(), palette = petPalette)
        }

        // ---- Orb：常驻挂在封面右下，是命令条的开关 ----
        if (showPlayerDecorations && !settings.hideAiPetOrb && !conversationVisible && !liveVisible) {
            Box(
                modifier = Modifier
                    .layout { measurable, _ ->
                        val placeable = measurable.measure(
                            androidx.compose.ui.unit.Constraints(),
                        )
                        layout(placeable.width, placeable.height) {
                            val anchorRight = (animatedOffset.x + petSizePx).toInt()
                            val anchorBottom = (animatedOffset.y + petSizePx).toInt()
                            placeable.placeRelative(
                                x = anchorRight - placeable.width,
                                y = anchorBottom - placeable.height,
                            )
                        }
                    },
            ) {
                AnimatedPetOrb(
                    haloPulse = haloPulse,
                    sway = sway,
                    pulseScale = pulseScale,
                    attached = (coverRect != null),
                    palette = petPalette,
                    pending = pending,
                    onClick = { open = !open; if (open) hint = null },
                )
            }
        }
    }
}

@Composable
private fun AnimatedPetOrb(
    haloPulse: State<Float>,
    sway: State<Float>,
    pulseScale: State<Float>,
    attached: Boolean,
    palette: PetPalette,
    pending: Boolean,
    onClick: () -> Unit,
) {
    PetOrb(
        haloPulse = haloPulse.value,
        sway = sway.value,
        pulseScale = pulseScale.value,
        attached = attached,
        palette = palette,
        pending = pending,
        onClick = onClick,
    )
}
