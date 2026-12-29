package app.pipo.nativeapp.data.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import app.pipo.nativeapp.DiagnosticsLogStore
import java.util.ArrayDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * 前台通话用的 24 kHz、单声道 PCM16LE 录放音。调用方负责录音权限和前台生命周期。
 * 所有公开方法均可在任意线程调用且不等待硬件初始化或释放；生命周期操作串行执行。
 * 回调可能来自后台线程，须快速返回；UI 调度由调用方负责。不会操作应用的音乐播放器。
 */
internal class LivePcmAudio(
    context: Context,
    private val onInput: (ByteArray) -> Unit,
    private val onInputVisual: (LiveAudioVisualFrame) -> Unit,
    private val onFailure: (String) -> Unit,
    private val onOutputVisual: (LiveAudioVisualFrame) -> Unit = {},
    private val onRouteChanged: (LiveVoiceAudioRoute, Boolean, String) -> Unit = { _, _, _ -> },
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = requireNotNull(
        context.applicationContext.getSystemService(AudioManager::class.java),
    )
    // 无任务时工作线程会退出；stop 后不会留下常驻控制线程。
    private val control = ThreadPoolExecutor(
        0, 1, 1, TimeUnit.SECONDS, LinkedBlockingQueue(),
        { task -> Thread(task, "LivePcmControl") },
    )
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val lifecycleLock = Any()
    @Volatile private var session: Session? = null
    @Volatile private var muted = false

    /** 任意线程调用；异步启动，已启动时重复调用无效。失败通过 onFailure 返回。 */
    fun start() {
        synchronized(lifecycleLock) {
            if (session != null) return
            val current = Session()
            session = current
            control.execute {
                if (current.cancelled) return@execute
                try {
                    check(LiveAudioFocus.acquire(current)) { "another voice call is active" }
                    current.previousMode = audioManager.mode
                    check(current.previousMode == AudioManager.MODE_NORMAL ||
                        current.previousMode == AudioManager.MODE_IN_COMMUNICATION) {
                        "audio mode unavailable"
                    }
                    val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                        .setAudioAttributes(attributes)
                        .setOnAudioFocusChangeListener({ change ->
                            control.execute focusChanged@{
                                if (session !== current || !current.running) return@focusChanged
                                when (change) {
                                    AudioManager.AUDIOFOCUS_LOSS,
                                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ->
                                        fail(current, "通话音频已被其他应用占用，请重新开始通话")
                                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                                        synchronized(current.outputLock) { current.track?.setVolume(0.25f) }
                                    AudioManager.AUDIOFOCUS_GAIN ->
                                        synchronized(current.outputLock) { current.track?.setVolume(1f) }
                                }
                            }
                        }, Handler(Looper.getMainLooper()))
                        .build()
                    current.focus = focus
                    check(audioManager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                        "audio focus unavailable"
                    }
                    if (current.previousMode != AudioManager.MODE_IN_COMMUNICATION) {
                        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                        current.changedMode = true
                    }
                    observeRoute(current)
                    try {
                        updateRoute(current)
                    } catch (_: Exception) {
                        routeFailed(current, "无法切换通话音频设备，请检查耳机连接后重试")
                    }
                    val deviceCallback = object : AudioDeviceCallback() {
                        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = routeChanged()
                        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = routeChanged()
                        private fun routeChanged() {
                            control.execute {
                                if (session === current && !current.cancelled) {
                                    try {
                                        updateRoute(current)
                                    } catch (_: Exception) {
                                        routeFailed(current, "无法切换通话音频设备，请检查耳机连接后重试")
                                    }
                                }
                            }
                        }
                    }
                    audioManager.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
                    current.deviceCallback = deviceCallback

                    val inputMin = AudioRecord.getMinBufferSize(
                        SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    )
                    val outputMin = AudioTrack.getMinBufferSize(
                        SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    )
                    check(inputMin > 0 && outputMin > 0) { "unsupported PCM format" }
                    val record = AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                        .setAudioFormat(format(AudioFormat.CHANNEL_IN_MONO))
                        .setBufferSizeInBytes(maxOf(inputMin, FRAME_BYTES * 4))
                        .build()
                    current.record = record
                    check(record.state == AudioRecord.STATE_INITIALIZED) { "recorder initialization failed" }
                    if (AcousticEchoCanceler.isAvailable()) {
                        current.echoCanceler = runCatching {
                            AcousticEchoCanceler.create(record.audioSessionId)
                        }.getOrNull()
                        runCatching { current.echoCanceler?.enabled = true }
                    }
                    if (NoiseSuppressor.isAvailable()) {
                        current.noiseSuppressor = runCatching {
                            NoiseSuppressor.create(record.audioSessionId)
                        }.getOrNull()
                        runCatching { current.noiseSuppressor?.enabled = true }
                    }
                    val track = AudioTrack.Builder()
                        .setAudioAttributes(attributes)
                        .setAudioFormat(format(AudioFormat.CHANNEL_OUT_MONO))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setBufferSizeInBytes(maxOf(outputMin, FRAME_BYTES * 4))
                        .build()
                    current.track = track
                    check(track.state == AudioTrack.STATE_INITIALIZED) { "player initialization failed" }
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                        val listener = AudioRouting.OnRoutingChangedListener {
                            control.execute {
                                if (session === current && !current.cancelled) reportRoute(current)
                            }
                        }
                        current.trackRouteListener = listener
                        track.addOnRoutingChangedListener(listener, mainHandler)
                    }
                    // stop 与硬件启动互斥；已取消的启动请求绝不重新打开麦克风。
                    val started = synchronized(lifecycleLock) {
                        if (current.cancelled || session !== current) {
                            false
                        } else {
                            track.play()
                            record.startRecording()
                            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "recording failed" }
                            current.running = true
                            true
                        }
                    }
                    if (!started) {
                        // 取消方已排入本会话的清理；由其保留失败通知与停止的先后语义。
                        return@execute
                    }
                    reportRoute(current)
                    Thread({ capture(current) }, "LivePcmInput").start()
                    Thread({ render(current) }, "LivePcmOutput").start()
                } catch (_: SecurityException) {
                    fail(current, "无法使用通话音频，请检查麦克风和音频设置权限")
                } catch (_: Exception) {
                    fail(current, "无法启动通话录音或播放，请检查音频设备后重试")
                }
            }
        }
    }

    /** 任意线程调用；复制 PCM 后入队，启动中的音频同样受队列上限约束。只接受完整样本。 */
    fun play(pcm: ByteArray) {
        val current = session ?: return
        if (current.cancelled || pcm.isEmpty()) return
        if (pcm.size % 2 != 0) {
            fail(current, "收到的通话音频格式不正确，请重新开始通话")
            return
        }
        val accepted = synchronized(current.queueLock) {
            if (current.cancelled) return
            current.receivedChunks++
            current.receivedBytes += pcm.size
            current.maxChunkBytes = maxOf(current.maxChunkBytes, pcm.size)
            if (pcm.size > MAX_PENDING_BYTES - current.pendingBytes) {
                audioDiagnostic(current, "buffer_limit", pcm.size)
                false
            } else {
                val first = minOf(pcm.size, MAX_PENDING_BYTES - current.queueWrite)
                pcm.copyInto(current.queue, current.queueWrite, 0, first)
                pcm.copyInto(current.queue, 0, first, pcm.size)
                current.queueWrite = (current.queueWrite + pcm.size) % MAX_PENDING_BYTES
                current.pendingBytes += pcm.size
                val now = SystemClock.elapsedRealtime()
                if (!current.bufferPressure && current.pendingBytes >= PRESSURE_BYTES) {
                    current.bufferPressure = true
                    audioDiagnostic(current, "buffer_pressure", pcm.size)
                } else if (current.receivedChunks == 1L || now - current.lastBufferDiagnosticMs >= 5_000L) {
                    audioDiagnostic(current, "output_chunk", pcm.size)
                }
                true
            }
        }
        if (!accepted) fail(current, "通话待播放音频已超过30秒安全上限，请检查网络和音频设备后重新拨打")
    }

    /** 任意线程调用；静音仍按真实采集节奏发送等长零 PCM，且音量回调为零。 */
    fun setMuted(muted: Boolean) {
        this.muted = muted
    }

    /** 路由请求串行执行；按钮状态只由系统报告的实际输出决定。 */
    fun setSpeakerphone(enabled: Boolean) {
        val current = session ?: return
        control.execute {
            if (session !== current || current.cancelled) return@execute
            try {
                DiagnosticsLogStore.record("live_audio", "route_user_request", mapOf(
                    "speaker" to enabled, "overridesPending" to (current.pendingDeviceId != null),
                ))
                current.speakerPreference = enabled
                // 用户选择覆盖尚未完成的自动选择；同一目标也允许重新请求。
                cancelRouteTimeout(current)
                current.pendingDeviceId = null
                updateRoute(current)
            } catch (_: Exception) {
                routeFailed(current, "无法切换通话音频设备，请检查耳机连接后重试")
            }
        }
    }

    /** 任意线程调用；异步且可重复停止。会丢弃待播放音频并恢复本对象修改的音频设置。 */
    fun stop() {
        synchronized(lifecycleLock) {
            val current = session ?: return
            current.cancelled = true
            current.running = false
            session = null
            control.execute { close(current) }
        }
    }

    private fun capture(current: Session) {
        val frame = ByteArray(FRAME_BYTES)
        val waveform = LiveWaveformSampler()
        var offset = 0
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            while (current.running) {
                val count = synchronized(current.inputLock) {
                    if (!current.running) return
                    current.record!!.read(frame, offset, frame.size - offset, AudioRecord.READ_NON_BLOCKING)
                }
                if (count < 0) {
                    fail(current, "通话录音中断，请检查麦克风后重新开始通话")
                    return
                }
                if (count == 0) {
                    Thread.sleep(2)
                    continue
                }
                offset += count
                if (offset == frame.size) {
                    val input = if (muted) ByteArray(frame.size) else frame.copyOf()
                    if (!current.running || session !== current) return
                    waveform.append(input)
                    onInputVisual(waveform.snapshot(level(input)))
                    if (!current.running) return
                    onInput(input)
                    offset = 0
                }
            }
        } catch (_: Exception) {
            if (current.running) fail(current, "通话录音处理失败，请重新开始通话")
        }
    }

    private fun render(current: Session) {
        val levels = PlaybackLevels()
        val frame = ByteArray(FRAME_BYTES)
        var lastWriteProgressMs = SystemClock.elapsedRealtime()
        var lastHeadProgressMs = lastWriteProgressMs
        var previousHead = 0
        var writtenFrames = 0L
        var playedFrames = 0L
        var stalled = false
        fun checkProgress(waitingForWrite: Boolean): Boolean {
            val now = SystemClock.elapsedRealtime()
            val head = synchronized(current.outputLock) {
                if (!current.running) return false
                current.track!!.playbackHeadPosition
            }
            if (head != previousHead) {
                playedFrames += (head.toLong() - previousHead.toLong()) and 0xffffffffL
                previousHead = head
                lastHeadProgressMs = now
            }
            if (writtenFrames <= playedFrames) lastHeadProgressMs = now
            val stalledMs = maxOf(if (waitingForWrite) now - lastWriteProgressMs else 0L,
                if (writtenFrames > playedFrames) now - lastHeadProgressMs else 0L)
            if (stalledMs >= STALL_NOTICE_MS && !stalled) {
                stalled = true
                synchronized(current.queueLock) { audioDiagnostic(current, "playback_stalled", stalledMs = stalledMs) }
            } else if (stalledMs < STALL_NOTICE_MS && stalled) {
                stalled = false
                synchronized(current.queueLock) { audioDiagnostic(current, "playback_recovered") }
            }
            if (stalledMs < STALL_FAILURE_MS) return true
            synchronized(current.queueLock) { audioDiagnostic(current, "playback_stall_limit", stalledMs = stalledMs) }
            fail(current, "通话播放设备已持续8秒无进展，请检查音频设备后重新拨打")
            return false
        }
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            while (current.running) {
                val size = synchronized(current.queueLock) {
                    val count = minOf(frame.size, current.pendingBytes)
                    val first = minOf(count, MAX_PENDING_BYTES - current.queueRead)
                    current.queue.copyInto(frame, 0, current.queueRead, current.queueRead + first)
                    current.queue.copyInto(frame, first, 0, count - first)
                    count
                }
                if (size == 0) {
                    levels.finishWindow()
                    updateOutputVisual(current, levels)
                    lastWriteProgressMs = SystemClock.elapsedRealtime()
                    if (!checkProgress(waitingForWrite = false)) return
                    Thread.sleep(4)
                    continue
                }
                var offset = 0
                while (current.running && offset < size) {
                    val count = synchronized(current.outputLock) {
                        if (!current.running) return
                        current.track!!.write(frame, offset, size - offset, AudioTrack.WRITE_NON_BLOCKING)
                    }
                    if (count < 0) {
                        fail(current, "通话播放中断，请检查音频设备后重新开始通话")
                        return
                    }
                    if (count == 0) {
                        updateOutputVisual(current, levels)
                        if (!checkProgress(waitingForWrite = true)) return
                        Thread.sleep(4)
                    } else {
                        lastWriteProgressMs = SystemClock.elapsedRealtime()
                        writtenFrames += count / 2
                        levels.append(frame, offset, count)
                        updateOutputVisual(current, levels)
                        offset += count
                        synchronized(current.queueLock) {
                            if (current.running) {
                                current.queueRead = (current.queueRead + count) % MAX_PENDING_BYTES
                                current.pendingBytes -= count
                                if (current.bufferPressure && current.pendingBytes <= RECOVERED_BYTES) {
                                    current.bufferPressure = false
                                    audioDiagnostic(current, "buffer_recovered")
                                }
                            }
                        }
                        if (!checkProgress(waitingForWrite = false)) return
                    }
                }
            }
        } catch (_: Exception) {
            if (current.running) fail(current, "通话播放处理失败，请重新开始通话")
        }
    }

    /** 调用方持有 queueLock；只记录大小与时长，不记录音频或会话内容。 */
    private fun audioDiagnostic(current: Session, event: String, chunkBytes: Int = 0, stalledMs: Long = 0L) {
        current.lastBufferDiagnosticMs = SystemClock.elapsedRealtime()
        DiagnosticsLogStore.record("live_audio", event, mapOf(
            "chunkBytes" to chunkBytes, "maxChunkBytes" to current.maxChunkBytes,
            "chunks" to current.receivedChunks, "receivedBytes" to current.receivedBytes,
            "queuedMs" to current.pendingBytes * 1000L / BYTES_PER_SECOND,
            "queuedBytes" to current.pendingBytes, "stalledMs" to stalledMs,
        ))
    }

    // 只读播放进度；20ms 视觉窗随硬件播放头推进，不随网络大包提前合并或同时闪现。
    private fun updateOutputVisual(current: Session, levels: PlaybackLevels) {
        val head = synchronized(current.outputLock) {
            if (!current.running) return
            current.track!!.playbackHeadPosition
        }
        levels.atPlaybackHead(head)?.let { reportOutputVisual(current, it) }
    }

    /** 仅由播放线程访问；40ms PCM 环形窗和有界视觉帧不影响音频队列。 */
    private inner class PlaybackLevels {
        private val windows = ArrayDeque<OutputWindow>()
        private val waveform = LiveWaveformSampler()
        private var submittedFrames = 0L
        private var windowSamples = 0
        private var windowSquares = 0.0
        private var pendingLowByte = -1
        private var previousHead = 0L
        private var headWrap = 0L
        private var reportedVisual = LiveAudioVisualFrame.Silence

        fun append(pcm: ByteArray, offset: Int, count: Int) {
            var cursor = offset
            val end = offset + count
            while (cursor < end) {
                val byte = pcm[cursor++].toInt() and 0xff
                if (pendingLowByte < 0) {
                    pendingLowByte = byte
                    continue
                }
                val sample = (pendingLowByte or (byte shl 8)).toShort()
                pendingLowByte = -1
                waveform.append(sample)
                val normalized = sample.toDouble() / 32768.0
                windowSquares += normalized * normalized
                windowSamples++
                submittedFrames++
                if (windowSamples == SAMPLE_RATE / 50) finishWindow()
            }
        }

        fun finishWindow() {
            if (windowSamples == 0) return
            if (windows.size == MAX_OUTPUT_WINDOWS) windows.removeFirst()
            windows.addLast(OutputWindow(
                submittedFrames,
                waveform.snapshot(sqrt(windowSquares / windowSamples).toFloat()),
            ))
            windowSamples = 0
            windowSquares = 0.0
        }

        fun atPlaybackHead(rawHead: Int): LiveAudioVisualFrame? {
            val head = rawHead.toLong() and 0xffffffffL
            if (head < previousHead) headWrap += 1L shl 32
            previousHead = head
            val playedFrames = headWrap + head
            var next: LiveAudioVisualFrame? = null
            while (windows.isNotEmpty() && windows.first.frames <= playedFrames) {
                next = windows.removeFirst().visual
            }
            if (next == null && submittedFrames > 0 && playedFrames >= submittedFrames && windowSamples == 0) {
                // An underrun is silence in real time, not adjacent audio. Do not
                // carry the previous utterance into the next 40ms visual window.
                if (reportedVisual != LiveAudioVisualFrame.Silence) waveform.clear()
                next = LiveAudioVisualFrame.Silence
            }
            if (next == null || next == reportedVisual) return null
            reportedVisual = next
            return next
        }
    }

    private data class OutputWindow(val frames: Long, val visual: LiveAudioVisualFrame)

    // 任意音频线程调用；串行转发，停止后排队中的旧视觉帧不再覆盖归零结果。
    private fun reportOutputVisual(current: Session, value: LiveAudioVisualFrame) {
        control.execute {
            if (session === current && current.running) onOutputVisual(value)
        }
    }

    private fun fail(current: Session, message: String) {
        synchronized(lifecycleLock) {
            if (session !== current || current.cancelled || !current.failed.compareAndSet(false, true)) return
            current.cancelled = true
            current.running = false
            control.execute {
                val notify = synchronized(lifecycleLock) {
                    if (session === current) {
                        session = null
                        true
                    } else {
                        false
                    }
                }
                close(current)
                if (notify) onFailure(message)
            }
        }
    }

    private fun close(current: Session) {
        if (current.closed) return
        current.closed = true
        current.cancelled = true
        current.running = false
        cancelRouteTimeout(current)
        current.removeCommunicationListener?.let { runCatching(it) }
        current.scoReceiver?.let { runCatching { appContext.unregisterReceiver(it) } }
        synchronized(current.queueLock) {
            current.pendingBytes = 0
            current.queueRead = 0
            current.queueWrite = 0
        }
        // 非阻塞读写和各自的锁保证 release 不会与任何 native read/write 并发。
        synchronized(current.inputLock) {
            runCatching { current.record?.stop() }
            runCatching { current.echoCanceler?.release() }
            runCatching { current.noiseSuppressor?.release() }
            runCatching { current.record?.release() }
            current.record = null
        }
        synchronized(current.outputLock) {
            current.trackRouteListener?.let { listener ->
                runCatching { current.track?.removeOnRoutingChangedListener(listener) }
            }
            runCatching { current.track?.pause() }
            runCatching { current.track?.flush() }
            runCatching { current.track?.release() }
            current.track = null
        }
        current.deviceCallback?.let { runCatching { audioManager.unregisterAudioDeviceCallback(it) } }
        runCatching { restoreRoute(current) }
        if (current.changedMode) {
            runCatching {
                if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                    audioManager.mode = current.previousMode
                }
            }
        }
        current.focus?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        LiveAudioFocus.release(current)
        synchronized(lifecycleLock) {
            if (session === current) session = null
        }
        runCatching { onOutputVisual(LiveAudioVisualFrame.Silence) }
    }

    private fun observeRoute(current: Session) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = AudioManager.OnCommunicationDeviceChangedListener {
                if (session === current && !current.cancelled) reportRoute(current)
            }
            audioManager.addOnCommunicationDeviceChangedListener(control, listener)
            // 不在旧系统会话字段中持有 API 31 的 listener 类型。
            current.removeCommunicationListener = { audioManager.removeOnCommunicationDeviceChangedListener(listener) }
        } else {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    control.execute {
                        if (session === current && !current.cancelled) reportRoute(current)
                    }
                }
            }
            appContext.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
            current.scoReceiver = receiver
        }
    }

    @Suppress("DEPRECATION")
    private fun updateRoute(current: Session) {
        val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        // A2DP 只支持媒体，不能据此认定蓝牙通话已经接通。
        val devices = if (modern) audioManager.availableCommunicationDevices
            else audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        val selected = actualDevice(current)
        val external = selected?.takeIf { device ->
            device.type in EXTERNAL_DEVICE_TYPES && devices.any { it.id == device.id }
        } ?: devices.firstOrNull { it.type in EXTERNAL_DEVICE_TYPES }
        val target = when (current.speakerPreference) {
            true -> devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            false -> external ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            null -> external ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        }
        if (target == null) {
            current.routeRequests++
            routeFailed(current, if (current.speakerPreference == false)
                "没有可用的通话耳机或听筒，无法关闭免提" else "没有可用的扬声器，无法开启免提")
            return
        }
        if (selected?.id == target.id && current.pendingDeviceId == null) {
            current.routeMessage = ""
            reportRoute(current)
            return
        }
        if (current.pendingDeviceId == target.id) {
            reportRoute(current)
            return
        }
        cancelRouteTimeout(current)
        current.routeRequests++
        current.pendingDeviceId = target.id
        current.routeMessage = ""
        routeDiagnostic(current, "route_request", selected?.type, target.type)
        if (modern) {
            if (!audioManager.setCommunicationDevice(target)) {
                routeFailed(current, "系统未能切换通话设备，请重试")
                return
            }
            current.ownedCommunicationDeviceId = target.id
        } else {
            val speaker = target.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            if (speaker && current.startedBluetoothSco) {
                audioManager.stopBluetoothSco()
                current.startedBluetoothSco = false
            }
            if (audioManager.isSpeakerphoneOn != speaker) {
                if (current.ownedSpeakerphone == null) current.previousSpeakerphone = audioManager.isSpeakerphoneOn
                audioManager.isSpeakerphoneOn = speaker
                current.ownedSpeakerphone = speaker
            }
            if (target.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO &&
                !audioManager.isBluetoothScoOn && !current.startedBluetoothSco) {
                if (!audioManager.isBluetoothScoAvailableOffCall) {
                    routeFailed(current, "此设备不支持蓝牙通话，请使用听筒或免提")
                    return
                }
                audioManager.startBluetoothSco()
                current.startedBluetoothSco = true
            }
        }
        val timeout = object : Runnable {
            override fun run() {
                control.execute {
                    if (session === current && !current.cancelled && current.routeTimeout === this &&
                        current.pendingDeviceId != null) {
                        try {
                            reportRoute(current)
                            if (current.pendingDeviceId != null)
                                routeFailed(current, "通话设备切换未生效，请检查耳机连接后重试")
                        } catch (_: Exception) {
                            routeFailed(current, "无法确认通话设备，点按免提可重试")
                        }
                    }
                }
            }
        }
        current.routeTimeout = timeout
        mainHandler.postDelayed(timeout, if (modern) 3_000L else 6_000L)
        reportRoute(current)
    }

    private fun actualDevice(current: Session): AudioDeviceInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) audioManager.communicationDevice
        else synchronized(current.outputLock) { current.track?.routedDevice }
    }.getOrNull()

    private fun reportRoute(current: Session) {
        val device = actualDevice(current)
        if (device != null && device.id == current.pendingDeviceId) {
            current.routeConfirmed++
            cancelRouteTimeout(current)
            current.pendingDeviceId = null
            current.routeMessage = ""
        }
        val route = when (device?.type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> LiveVoiceAudioRoute.Speaker
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> LiveVoiceAudioRoute.Earpiece
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID -> LiveVoiceAudioRoute.Bluetooth
            in EXTERNAL_DEVICE_TYPES -> LiveVoiceAudioRoute.Headset
            else -> LiveVoiceAudioRoute.Unknown
        }
        val switching = current.pendingDeviceId != null
        if (current.lastReportedDeviceId != device?.id || current.lastReportedSwitching != switching) {
            routeDiagnostic(current, "route_result", device?.type)
            current.lastReportedDeviceId = device?.id
            current.lastReportedSwitching = switching
        }
        onRouteChanged(route, switching, current.routeMessage)
    }

    private fun routeFailed(current: Session, message: String) {
        cancelRouteTimeout(current)
        current.pendingDeviceId = null
        current.routeMessage = message
        current.routeRejected++
        routeDiagnostic(current, "route_rejected")
        // 未生效的旧系统 SCO 请求也必须配对释放。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && current.startedBluetoothSco &&
            actualDevice(current)?.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
            @Suppress("DEPRECATION")
            runCatching { audioManager.stopBluetoothSco() }
            current.startedBluetoothSco = false
        }
        reportRoute(current)
    }

    private fun routeDiagnostic(current: Session, event: String, actualType: Int? = null, targetType: Int? = null) {
        DiagnosticsLogStore.record("live_audio", event, mapOf(
            "actualType" to actualType, "targetType" to targetType,
            "speakerPreference" to current.speakerPreference,
            "pending" to (current.pendingDeviceId != null),
            "requests" to current.routeRequests, "confirmed" to current.routeConfirmed,
            "rejected" to current.routeRejected,
        ))
    }

    private fun cancelRouteTimeout(current: Session) {
        current.routeTimeout?.let(mainHandler::removeCallbacks)
        current.routeTimeout = null
    }

    @Suppress("DEPRECATION")
    private fun restoreRoute(current: Session) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // clear 取消的是本应用的选择请求；尚未生效的请求也要释放，不能只比对当前设备。
            if (current.ownedCommunicationDeviceId != null)
                audioManager.clearCommunicationDevice()
            current.ownedCommunicationDeviceId = null
        } else {
            if (current.startedBluetoothSco) audioManager.stopBluetoothSco()
            current.startedBluetoothSco = false
            current.ownedSpeakerphone?.let { owned ->
                if (audioManager.isSpeakerphoneOn == owned) audioManager.isSpeakerphoneOn = current.previousSpeakerphone
            }
            current.ownedSpeakerphone = null
        }
    }

    private fun format(channelMask: Int): AudioFormat = AudioFormat.Builder()
        .setSampleRate(SAMPLE_RATE)
        .setChannelMask(channelMask)
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .build()

    private fun level(pcm: ByteArray, offset: Int = 0, count: Int = pcm.size): Float =
        sqrt(squareSum(pcm, offset, count) / (count / 2)).toFloat().coerceIn(0f, 1f)

    private fun squareSum(pcm: ByteArray, offset: Int, count: Int): Double {
        var sum = 0.0
        for (index in offset until offset + count step 2) {
            val sample = ((pcm[index].toInt() and 0xff) or (pcm[index + 1].toInt() shl 8)).toShort()
            val normalized = sample.toDouble() / 32768.0
            sum += normalized * normalized
        }
        return sum
    }

    private class Session {
        @Volatile var cancelled = false
        @Volatile var running = false
        var closed = false // 只由串行 control 线程访问。
        val failed = AtomicBoolean(false)
        val inputLock = Any()
        val outputLock = Any()
        val queueLock = Any()
        val queue = ByteArray(MAX_PENDING_BYTES)
        var queueRead = 0
        var queueWrite = 0
        var pendingBytes = 0
        var bufferPressure = false
        var receivedChunks = 0L
        var receivedBytes = 0L
        var maxChunkBytes = 0
        var lastBufferDiagnosticMs = 0L
        var record: AudioRecord? = null
        var track: AudioTrack? = null
        var echoCanceler: AcousticEchoCanceler? = null
        var noiseSuppressor: NoiseSuppressor? = null
        var focus: AudioFocusRequest? = null
        var deviceCallback: AudioDeviceCallback? = null
        var previousMode = AudioManager.MODE_NORMAL
        var changedMode = false
        var removeCommunicationListener: (() -> Unit)? = null
        var trackRouteListener: AudioRouting.OnRoutingChangedListener? = null
        var scoReceiver: BroadcastReceiver? = null
        var speakerPreference: Boolean? = null
        var pendingDeviceId: Int? = null
        var ownedCommunicationDeviceId: Int? = null
        var routeTimeout: Runnable? = null
        var routeMessage = ""
        var routeRequests = 0
        var routeConfirmed = 0
        var routeRejected = 0
        var lastReportedDeviceId: Int? = null
        var lastReportedSwitching: Boolean? = null
        var previousSpeakerphone = false
        var ownedSpeakerphone: Boolean? = null
        var startedBluetoothSco = false
    }

    private companion object {
        const val SAMPLE_RATE = 24_000
        const val FRAME_BYTES = SAMPLE_RATE / 50 * 2 // 20 ms，PCM16 mono。
        const val BYTES_PER_SECOND = SAMPLE_RATE * 2
        // 网络包不等于播放帧；固定容量字节 FIFO 容纳突发分包，绝不按包数截断或静默丢词。
        const val MAX_PENDING_BYTES = BYTES_PER_SECOND * 30
        const val PRESSURE_BYTES = BYTES_PER_SECOND * 3
        const val RECOVERED_BYTES = BYTES_PER_SECOND
        const val STALL_NOTICE_MS = 2_000L
        const val STALL_FAILURE_MS = 8_000L
        const val MAX_OUTPUT_WINDOWS = 128 // 最多保留 2.56 秒的视觉量测，不扩展 PCM 队列。
        val EXTERNAL_DEVICE_TYPES = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
        )
    }
}
