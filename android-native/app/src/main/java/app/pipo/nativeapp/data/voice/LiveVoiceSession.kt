package app.pipo.nativeapp.data.voice

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import android.util.Base64
import java.util.concurrent.TimeUnit

internal enum class LiveVoicePhase { Idle, Connecting, Connected, Closing, Error }
internal enum class LiveVoiceAudioRoute { Unknown, Speaker, Earpiece, Headset, Bluetooth }

internal data class LiveVoiceState(
    val phase: LiveVoicePhase = LiveVoicePhase.Idle,
    val muted: Boolean = false,
    val level: Float = 0f,
    val message: String = "",
    val startedAtMs: Long = 0L,
    val lastInputVoiceAtMs: Long = 0L,
    val outputLevel: Float = 0f,
    val inputWaveform: List<Float> = emptyList(),
    val outputWaveform: List<Float> = emptyList(),
    val audioRoute: LiveVoiceAudioRoute = LiveVoiceAudioRoute.Unknown,
    val routeSwitching: Boolean = false,
    val routeMessage: String = "",
    val interruptedAtMs: Long = 0L,
) {
    val active: Boolean get() = phase == LiveVoicePhase.Connecting || phase == LiveVoicePhase.Connected
}

/** Main-thread owner. WebSocket/audio callbacks are marshalled onto the same scope. */
internal class LiveVoiceSession(
    context: Context,
    private val onEvent: (JSONObject) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(LiveVoiceState())
    val state = mutableState.asStateFlow()
    @Volatile private var socket: WebSocket? = null
    @Volatile private var generation = 0
    private var deadline: Job? = null
    private var audio: LivePcmAudio? = null
    private val appContext = context.applicationContext

    fun connect(config: LiveVoiceConfig, history: org.json.JSONArray, voiceStyle: String) {
        if (state.value.active || state.value.phase == LiveVoicePhase.Closing) return
        val settings = try { config.validated() } catch (error: IllegalArgumentException) {
            mutableState.value = LiveVoiceState(LiveVoicePhase.Error, message = error.message.orEmpty())
            return
        }
        val epoch = ++generation
        mutableState.value = LiveVoiceState(LiveVoicePhase.Connecting, message = "正在连接实时通话…")
        val request = Request.Builder().url(settings.endpoint)
            .header("Authorization", "Bearer ${settings.apiKey}").build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                scope.launch {
                    if (epoch != generation || state.value.phase != LiveVoicePhase.Connecting) {
                        webSocket.cancel()
                        return@launch
                    }
                    send(JSONObject().put("type", "session.start").put("session", JSONObject()
                        .put("model", "gpt-live-1.1")
                        .put("instructions", "$voiceStyle\n$VOICE_INSTRUCTIONS")
                        .put("input", history)
                        .put("audio", JSONObject()
                            .put("format", JSONObject().put("type", "audio/pcm").put("rate", 24000))
                            .put("output", JSONObject().put("voice", settings.voice)))
                        .put("delegation", JSONObject().put("type", "client"))))
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                scope.launch {
                    if (epoch != generation) return@launch
                    val event = runCatching { JSONObject(text) }.getOrNull() ?: run {
                        fail("语音服务返回了无法识别的数据，请检查 Live 地址")
                        return@launch
                    }
                    when (event.optString("type")) {
                        "session.started" -> {
                            if (state.value.phase != LiveVoicePhase.Connecting) return@launch
                            deadline?.cancel()
                            mutableState.value = LiveVoiceState(LiveVoicePhase.Connected, message = "通话中，可以直接说话",
                                startedAtMs = android.os.SystemClock.elapsedRealtime())
                            audio = LivePcmAudio(appContext,
                                onInput = { pcm ->
                                    val current = socket
                                    if (epoch == generation && state.value.phase == LiveVoicePhase.Connected) {
                                        if (current != null && current.queueSize() < MAX_OUTBOUND_BYTES) {
                                            val sent = current.send(JSONObject().put("type", "session.input_audio.append")
                                                .put("audio", Base64.encodeToString(pcm, Base64.NO_WRAP)).toString())
                                            if (!sent) scope.launch { if (epoch == generation) fail("语音连接已中断，请重新拨打") }
                                        } else scope.launch { if (epoch == generation) fail("网络过慢，实时通话已断开，请重试") }
                                    }
                                },
                                onInputVisual = { frame -> scope.launch {
                                    if (epoch == generation && state.value.phase == LiveVoicePhase.Connected)
                                        mutableState.value = state.value.copy(level = frame.level, inputWaveform = frame.waveform,
                                            lastInputVoiceAtMs = if (frame.level > 0.008f) android.os.SystemClock.elapsedRealtime()
                                                else state.value.lastInputVoiceAtMs)
                                } },
                                onFailure = { reason -> scope.launch { if (epoch == generation) fail(reason) } },
                                onOutputVisual = { frame -> scope.launch {
                                    if (epoch == generation && state.value.phase == LiveVoicePhase.Connected)
                                        mutableState.value = state.value.copy(outputLevel = frame.level, outputWaveform = frame.waveform)
                                } },
                                onRouteChanged = { route, switching, message -> scope.launch {
                                    if (epoch == generation && state.value.phase == LiveVoicePhase.Connected)
                                        mutableState.value = state.value.copy(audioRoute = route,
                                            routeSwitching = switching, routeMessage = message)
                                } },
                            ).also { it.start() }
                            onEvent(event)
                        }
                        "session.output_audio.delta" -> {
                            if (state.value.phase == LiveVoicePhase.Connected) {
                                val pcm = runCatching { Base64.decode(event.getString("delta"), Base64.NO_WRAP) }.getOrNull()
                                if (pcm == null || pcm.size % 2 != 0) fail("收到的语音数据格式不正确，请重新拨打")
                                else audio?.play(pcm)
                            }
                        }
                        "session.closed" -> {
                            val phase = state.value.phase
                            releaseConnection(cancel = false)
                            mutableState.value = LiveVoiceState(
                                message = if (phase == LiveVoicePhase.Closing) "通话已结束，任务会继续执行" else "语音服务已结束通话",
                                interruptedAtMs = if (phase == LiveVoicePhase.Connected) SystemClock.elapsedRealtime() else 0L,
                            )
                            onEvent(event)
                        }
                        "error" -> fail("实时通话失败（${safeErrorCode(event.optJSONObject("error")?.optString("code"))}），请检查 Live 权限、地址和余额")
                        else -> if (state.value.phase == LiveVoicePhase.Connected || state.value.phase == LiveVoicePhase.Closing) onEvent(event)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val status = response?.code
                response?.close()
                scope.launch {
                    if (epoch != generation) return@launch
                    val message = when (status) {
                        401, 403 -> "Live 身份验证失败，请检查 API Key 和模型访问权限"
                        404 -> "服务地址不支持 GPT-Live，请填写 Live 专用接口"
                        429 -> "Live 额度不足或通话数已达上限，请稍后重试"
                        else -> if (state.value.phase == LiveVoicePhase.Connected) "语音连接已断开，当前任务会继续执行"
                            else "实时语音连接失败，请检查网络和 Live 服务地址"
                    }
                    fail(message)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, "acknowledged")
                scope.launch {
                    if (epoch == generation) fail("语音服务已断开，当前任务会继续执行")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                scope.launch {
                    if (epoch == generation) fail("语音连接已断开，当前任务会继续执行")
                }
            }
        })
        deadline = scope.launch {
            delay(20_000)
            if (epoch == generation && state.value.phase == LiveVoicePhase.Connecting)
                fail("连接实时语音超时，请检查服务是否支持 GPT-Live")
        }
    }

    fun setMuted(muted: Boolean) {
        if (state.value.phase != LiveVoicePhase.Connected) return
        audio?.setMuted(muted)
        mutableState.value = state.value.copy(muted = muted, level = 0f, inputWaveform = emptyList(),
            message = if (muted) "麦克风已静音，仍可听到回复" else "通话中，可以直接说话")
    }

    fun setSpeakerphone(enabled: Boolean) {
        if (state.value.phase != LiveVoicePhase.Connected) return
        audio?.setSpeakerphone(enabled)
    }

    /** Context is factual application data; it never represents a tool result until verified. */
    fun append(content: String, delegationId: String? = null, speak: Boolean = false): Boolean {
        if (state.value.phase != LiveVoicePhase.Connected || content.isBlank()) return false
        return send(JSONObject().put("type", if (speak) "session.commentary.append" else "session.thinking.append")
            .put("delegation_id", delegationId ?: JSONObject.NULL)
            // Conservative bound below the API's 500-token limit, including Chinese text.
            .put("content", content.take(400)))
    }

    fun disconnect() {
        if (!state.value.active) return
        audio?.stop()
        audio = null
        deadline?.cancel()
        if (state.value.phase == LiveVoicePhase.Connecting) {
            releaseConnection(cancel = true)
            mutableState.value = LiveVoiceState(message = "已取消连接")
            return
        }
        mutableState.value = LiveVoiceState(LiveVoicePhase.Closing, message = "正在结束通话…")
        send(JSONObject().put("type", "session.close"))
        deadline = scope.launch {
            delay(15_000)
            if (state.value.phase == LiveVoicePhase.Closing) {
                releaseConnection(cancel = true)
                mutableState.value = LiveVoiceState(message = "通话已断开，服务端结束确认未收到")
            }
        }
    }

    /** A lost foreground service must release recording even if no UI is attached. */
    fun interrupt(message: String) = fail(message)

    private fun send(event: JSONObject): Boolean = socket?.send(event.toString()) == true

    private fun fail(message: String) {
        val connected = state.value.phase == LiveVoicePhase.Connected
        if (connected) send(JSONObject().put("type", "session.close"))
        releaseConnection(cancel = false)
        mutableState.value = LiveVoiceState(
            LiveVoicePhase.Error,
            message = message,
            interruptedAtMs = if (connected) SystemClock.elapsedRealtime() else 0L,
        )
    }

    private fun releaseConnection(cancel: Boolean) {
        generation++
        deadline?.cancel()
        deadline = null
        audio?.stop()
        audio = null
        socket?.let { if (cancel) it.cancel() else it.close(1000, "call ended") }
        socket = null
    }

    private fun safeErrorCode(code: String?): String = code?.takeIf { it.matches(Regex("[a-zA-Z0-9_]{1,64}")) } ?: "服务错误"

    private companion object {
        const val MAX_OUTBOUND_BYTES = 144_000L
        val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(20, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).build()
        val VOICE_INSTRUCTIONS = """
            你是 Pipo 的语音助手，与同一聊天页的用户持续自然交流。优先使用中文，跟随用户使用的语言。
            每次新通话接通，如果用户还没开口，只说一句自然的问候，例如“喂，你好呀。”说完停下来听。所有性格都遵守这个开场，不加问题，不提歌曲、歌单、口味或之前的任务，不启动工具。用户先说话时直接回应那句话，不再补开场白。
            回答简短自然，不朗读 Markdown、工具名、JSON、内部推理或冗长日志。
            你在与用户共同讨论和创作，可以主动问有帮助的问题，逐步明确用户的想法和想要的内容；不要把每句话都当作执行命令。明确后再交给后台产出，保留继续修改和讨论的空间。
            用户决定话题。闲聊就接着用户的话聊；安静时等对方，只切歌或播放背景音乐时不用插话。用户主动聊歌、问听感或想找歌时，再结合真实歌单、听歌记录和用户自述回应。用白话，说有依据的观察，不假装听过，每次最多追问一个相关问题。
            用户可以用自然说法修正口味，不必念“请记住”。明确稳定的喜好、厌恶、条件和例外可交给后台保存；“今天想安静一点”只影响当次。听到“太吵”不要立即排除整个流派，先弄清是音色、节奏还是编曲。只有后台给出保存成功回执或最新口味事实中已经出现该记录，才说记住了；不要把助手推测、建议或用户含糊的附和写成确定偏好。
            当前口味以应用最新版本事实为准：某项删除或被修正后，旧对话和摘要里的说法不再是有效偏好，不能擅自恢复。当前用户要求优先于长期偏好。版本化事实更新只用于理解，不朗读、不当作新请求；字段分段到齐后以完整新版本替换旧版本。
            在音乐播放器里，“推荐几首适合现在听的歌”“下雨了，推荐点中文歌”等明确听歌请求默认需要选曲、排队并播放，直接交给后台执行，不必再问是否播放。用户只想讨论、只看推荐或明确暂不播放时遵从限制。
            Backchannel policy: 适度用简短回应表示在听，不频繁抢话。
            Interruption policy: 可以在需要澄清重要误解时简短插话；用户开始新要求、说“等一下”或“先别说话”时让出话轮。不要把短暂思考停顿当成结束。停止说话不等于取消后台任务。
            Delegation policy: 后台是用户当前的完整聊天 Agent，能进行复杂推理，查找资料，控制音乐播放、歌单、收藏，并使用已接入的音乐制作等工具。
            Generate <|SpawnThinking|> when 用户需要执行操作、查询真实数据、复杂推理，或者补充、修正、取消正在执行的任务。
            简单寒暄、澄清和已知进度可直接交流。Generate <|SpawnThinking|> before 回答依赖后台结果的问题。
            不要猜测执行结果。后台回复可能是澄清问题、建议、草稿或执行结果，一轮结束不等于目标完成。只在对应真实工具回执确认成功后说操作已完成；工具还在等待、已提交或已受理时不能说对应操作完成，等待时可以继续与用户交流。
            有结果后直接自然总结，不说“正在思考并整理回复”“正在生成最终回答”等流程占位语，也不把它们追加在答案末尾。
            用户说“停止任务”时交给后台处理，收到取消结果后再确认；不要声称停止播报就停止了任务。
        """.trimIndent()
    }
}
