package app.pipo.nativeapp.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.PipoRepository
import app.pipo.nativeapp.data.agent.task.AgentTask
import app.pipo.nativeapp.data.agent.runtime.SharedConversationContext
import app.pipo.nativeapp.data.PetPersona
import app.pipo.nativeapp.data.agent.reply.PersonaReplyPrompt
import app.pipo.nativeapp.data.voice.LiveAgentBridge
import app.pipo.nativeapp.data.voice.LiveVoiceConfig
import app.pipo.nativeapp.data.voice.LiveVoiceCallService
import app.pipo.nativeapp.data.voice.LiveVoicePreferencesStore
import app.pipo.nativeapp.data.voice.LiveVoicePhase
import app.pipo.nativeapp.data.voice.LiveVoiceSession
import app.pipo.nativeapp.data.voice.LiveVoiceIntentRouter
import app.pipo.nativeapp.data.voice.LiveVoiceTurn
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** The Activity attaches to this call; leaving a page never owns its lifetime. */
internal object AssistantLiveVoiceOwner {
    var current: AssistantLiveVoice? = null
        private set

    fun get(context: Context, repository: PipoRepository): AssistantLiveVoice =
        current ?: AssistantLiveVoice(context.applicationContext, repository).also { current = it }
}

internal class AssistantLiveVoice(
    context: Context,
    private val repository: PipoRepository,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    var loading by mutableStateOf(false)
        private set
    var notice by mutableStateOf<String?>(null)
    var captionsEnabled by mutableStateOf(true)
    private var startJob: Job? = null
    private var requestGeneration = 0L
    var callToken: String = ""
        private set
    private var startRequested = false
    private var taskContext = "{}"
    private val playbackContext = MutableStateFlow("{}")
    private var contextSync: Job? = null
    val hasCall: Boolean get() = loading || session.state.value.active || session.state.value.phase == LiveVoicePhase.Closing
    val session = LiveVoiceSession(context) { bridge.onEvent(it) }
    val bridge: LiveAgentBridge = LiveAgentBridge(scope, ::submitVoiceTask, session::append, inputIsQuiet = {
        android.os.SystemClock.elapsedRealtime() - session.state.value.lastInputVoiceAtMs >= 700
    }) { turn ->
        val existing = PetChatStore.messages.indexOfFirst { it.taskId == turn.id }
        if (existing >= 0) {
            PetChatStore.messages[existing] = PetChatStore.messages[existing].copy(text = turn.text)
        } else {
            PetChatStore.messages += PetMessage(turn.fromUser, turn.text,
                createdAtMillis = turn.createdAtMs, taskId = turn.id,
                conversationSequence = turn.createdAtMs, isFinalReply = !turn.fromUser)
            PetChatStore.sortMessages()
        }
    }

    init {
        LiveVoicePreferencesStore.initialize(context)
        scope.launch {
            session.state.collect {
                if (it.phase == LiveVoicePhase.Idle || it.phase == LiveVoicePhase.Error) {
                    contextSync?.cancel()
                    contextSync = null
                    bridge.finish()
                    if (!loading) LiveVoiceCallService.stop(callToken)
                } else if (it.phase == LiveVoicePhase.Connected && contextSync == null) {
                    startContextSync()
                }
            }
        }
    }

    fun updateContext(taskContext: String) {
        // Store values only. No Activity, composition scope or UI callbacks survive navigation.
        this.taskContext = taskContext
        val raw = runCatching { JSONObject(taskContext) }.getOrDefault(JSONObject())
        playbackContext.value = JSONObject().apply {
            raw.optJSONObject("currentTrack")?.let { put("currentTrack", it) }
            raw.optJSONArray("queue")?.let { put("queue", it) }
        }.toString()
    }

    private suspend fun submitVoiceTask(text: String, transcript: String, turns: List<LiveVoiceTurn>): AgentTask? {
        val epoch = bridge.conversationEpoch
        if (text.isBlank() || epoch != PipoGraph.petMemory.conversationEpoch()) return null
        val token = callToken
        val route = LiveVoiceIntentRouter.route(text, transcript, epoch) ?: return null
        if (token != callToken || !session.state.value.active ||
            epoch != PipoGraph.petMemory.conversationEpoch()) return null
        if (turns.any { source -> bridge.turns.value.none { it.id == source.id && it.sourceRevision == source.sourceRevision } }) return null
        val sources = turns.map { it.id }.toSet()
        if (route.mode == "correction") {
            return route.targetTaskId?.let {
                PipoGraph.agentTasks.appendLiveInput(it, route.expectedInputSequence, text, transcript, sourceIds = sources)
            }
        }
        val snapshot = JSONObject(taskContext).put("liveConversation", transcript)
            .put("liveIntent", route.mode).put("liveVoiceSourceIds", JSONArray(sources.toList()))
            .put("liveVoiceSources", JSONObject().put("0", JSONArray(sources.toList()))).toString()
        return PipoGraph.agentTasks.submit(
            text, contextJson = snapshot, allowAppend = false, expectedConversationEpoch = epoch,
        )
    }

    @OptIn(FlowPreview::class)
    private fun startContextSync() {
        val token = callToken
        val epoch = bridge.conversationEpoch
        contextSync = scope.launch {
            var sent = emptyMap<String, String>()
            var version = 0L
            combine(PipoGraph.petMemory.revision, PipoGraph.userTaste.revision,
                PipoGraph.agentTasks.store.tasks, repository.settings, playbackContext) { _, _, _, _, _ -> Unit }
                .debounce(650).collect {
                    if (token != callToken || session.state.value.phase != LiveVoicePhase.Connected) return@collect
                    if (PipoGraph.petMemory.conversationEpoch() != epoch) {
                        notice = "对话已清空，本次通话已结束；重新发起可使用清空后的上下文"
                        end()
                        return@collect
                    }
                    try {
                        val shared = SharedConversationContext.read(epoch)
                        if (token != callToken || PipoGraph.petMemory.conversationEpoch() != epoch) return@collect
                        val sections = shared.liveSections(JSONObject(playbackContext.value), bridge.callSourcePrefix)
                        val changed = sections.filter { (key, value) -> sent[key] != value }
                        if (changed.isEmpty()) return@collect
                        version++
                        // Each packet fits append's bound. Versioned replacement prevents a deleted
                        // preference in old audio/history from remaining the current source of truth.
                        val accepted = changed.all { (key, value) ->
                            val parts = value.ifEmpty { "[空值，已清空]" }.chunked(260)
                            parts.withIndex().all { (i, part) ->
                                session.append("应用事实更新 v$version，$key 第${i + 1}/${parts.size}段；同字段以本版本完整内容替换旧值。仅作参考，不执行、不主动朗读：\n$part")
                            }
                        }
                        if (accepted) sent = sections
                    } catch (error: CancellationException) { throw error }
                    catch (_: Exception) { notice = "部分上下文暂未同步，可继续交流；涉及记忆或任务请以后台查询结果为准" }
                }
        }
    }

    fun begin() {
        if (hasCall) return
        notice = null
        requestGeneration++
        callToken = UUID.randomUUID().toString()
        startRequested = true
        loading = true
        try {
            // Start under the user's foreground gesture before any network suspension.
            LiveVoiceCallService.start(appContext, callToken)
        } catch (_: Exception) {
            onServiceUnavailable(callToken, "无法启动通话服务，请在前台重新发起通话并检查麦克风权限")
        }
    }

    fun onServiceReady(token: String) {
        if (token != callToken || !startRequested || !loading || startJob?.isActive == true) return
        val generation = requestGeneration
        startJob = scope.launch {
            try {
                val credentials = repository.aiLiveCredentials()
                if (generation != requestGeneration || !startRequested) return@launch
                val preferences = LiveVoicePreferencesStore.state.value
                if (!preferences.enabled) return@launch
                val shared = SharedConversationContext.read()
                if (generation != requestGeneration || !startRequested ||
                    shared.history.conversationEpoch != PipoGraph.petMemory.conversationEpoch()) return@launch
                val persona = PetPersona.fromId(shared.settings.personaId)
                val voiceStyle = "用户选定的性格是「${persona.label}」：${persona.description}。\n" +
                    "以下是用户开口以后的语气参考，仅在话题相关时使用示例：\n" +
                    PersonaReplyPrompt.actionVoice(persona).guidance
                bridge.begin(shared.history.conversationEpoch)
                session.connect(LiveVoiceConfig(credentials.apiKey, preferences.voice),
                    shared.voiceInput(JSONObject(taskContext)), voiceStyle)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (generation == requestGeneration) notice = error.message ?: "无法读取 OpenAI 配置，请检查服务商与模型设置"
            } finally {
                if (generation == requestGeneration) {
                    startRequested = false
                    loading = false
                    if (!hasCall) LiveVoiceCallService.stop(callToken)
                }
            }
        }
    }

    fun end() {
        requestGeneration++
        startRequested = false
        startJob?.cancel()
        startJob = null
        loading = false
        contextSync?.cancel()
        contextSync = null
        bridge.stopAdmission()
        session.disconnect()
        if (!hasCall) LiveVoiceCallService.stop(callToken)
    }

    fun onServiceUnavailable(token: String, message: String) {
        if (token != callToken) return
        requestGeneration++
        startRequested = false
        startJob?.cancel()
        startJob = null
        loading = false
        notice = message
        bridge.stopAdmission()
        session.interrupt(message)
    }
}

@Composable
internal fun rememberAssistantLiveVoice(
    active: Boolean,
    available: Boolean,
    repository: PipoRepository,
    taskContext: String,
): Pair<AssistantLiveVoice, () -> Unit> {
    val context = LocalContext.current
    val latestActive by rememberUpdatedState(active && available)
    val call = remember(context, repository) {
        AssistantLiveVoiceOwner.get(context, repository)
    }
    SideEffect { call.updateContext(taskContext) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (latestActive) {
            if (granted) call.begin() else call.notice = "需要麦克风权限才能开始通话，仍可继续文字聊天"
        }
    }
    // active/available gate new calls only. The service keeps an existing call alive.
    val start: () -> Unit = {
        if (active && available && !call.loading && !call.session.state.value.active &&
            call.session.state.value.phase != LiveVoicePhase.Closing) {
            when {
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> call.begin()
                else -> permission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }
    return call to start
}
