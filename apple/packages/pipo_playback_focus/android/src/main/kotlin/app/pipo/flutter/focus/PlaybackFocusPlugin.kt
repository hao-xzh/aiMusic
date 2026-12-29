package app.pipo.flutter.focus

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

class PlaybackFocusPlugin : FlutterPlugin, MethodChannel.MethodCallHandler {
    private lateinit var context: Context
    private lateinit var audioManager: AudioManager
    private lateinit var channel: MethodChannel
    private val main = Handler(Looper.getMainLooper())
    private val probe = Runnable { refresh() }

    private var latestId: Long? = null
    private var sequence = 0L
    private var lastTerminal = LOST
    private var state = LOST
    private var observers: Observers? = null
    private var concurrent = false
    private var live = false
    private var playing = false
    private var foregroundDeadline = 0L
    private var request: AudioFocusRequest? = null
    private var focusState = READY
    private var recording = false
    private var callOrAlarm = false
    private var quietUntil = 0L

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        channel = MethodChannel(binding.binaryMessenger, "app.pipo.flutter/playbackFocus")
        channel.setMethodCallHandler(this)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
        finish(LOST, notify = false)
        latestId = null
        sequence = 0L
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        if (call.method != "activate" && call.method != "release") {
            result.notImplemented()
            return
        }
        val args = call.arguments as? Map<*, *>
        val id = (args?.get("id") as? Number)?.toLong()
        if (args == null || id == null) {
            result.error("bad_arguments", null, null)
            return
        }
        if (call.method == "release") {
            if (id == latestId && observers != null) finish(LOST, notify = false)
            result.success(null)
            return
        }
        val concurrent = args["concurrent"] as? Boolean
        val live = args["live"] as? Boolean
        val playing = args["playing"] as? Boolean
        if (concurrent == null || live == null || playing == null) {
            result.error("bad_arguments", null, null)
            return
        }
        result.success(snapshot(id, activate(id, concurrent, live, playing)))
    }

    private fun activate(id: Long, concurrent: Boolean, live: Boolean, playing: Boolean): String {
        val previous = latestId
        // 终止回调和 Dart 设置更新可交错，已关闭的播放只能由更新的 id 重启。
        if (previous != null && (id < previous || (id == previous && observers == null))) {
            return lastTerminal
        }
        if (id != previous) {
            observers?.close()
            if (focusState == TRANSIENT) abandonFocus()
            foregroundDeadline = 0L
            latestId = id
            state = READY
            observers = Observers().also { it.start() }
        }
        this.concurrent = concurrent
        this.live = live
        this.playing = playing
        if (concurrent || live) abandonFocus()
        return refresh(notify = false)
    }

    private fun acquireWhenEligible(now: Long): String {
        // Android 15 起，后台播放必须等到媒体前台服务实际启动。只复核资格，不重试焦点。
        if (Build.VERSION.SDK_INT >= 35) {
            if (foregroundDeadline != 0L && now >= foregroundDeadline) return DENIED
            val process = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(process)
            if (process.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE) {
                if (foregroundDeadline == 0L) foregroundDeadline = now + FOREGROUND_TIMEOUT_MS
                main.postDelayed(probe, minOf(FOREGROUND_CHECK_MS, foregroundDeadline - now))
                return PENDING
            }
        }
        return if (requestFocus()) READY else DENIED
    }

    private fun requestFocus(): Boolean {
        lateinit var current: AudioFocusRequest
        current = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener({ change ->
                if (request === current) onFocusChange(change)
            }, main)
            .build()
        val granted = runCatching { audioManager.requestAudioFocus(current) }
            .getOrNull() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (granted) request = current
        return granted
    }

    private fun abandonFocus() {
        val previous = request ?: return
        request = null
        focusState = READY
        runCatching { audioManager.abandonAudioFocusRequest(previous) }
    }

    private fun onFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                finish(LOST, notify = true)
                return
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> focusState = TRANSIENT
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> focusState = DUCK
            AudioManager.AUDIOFOCUS_GAIN -> focusState = READY
            else -> return
        }
        refresh()
    }

    private fun refresh(voiceInput: Boolean? = null, notify: Boolean = true): String {
        val active = observers ?: return lastTerminal
        main.removeCallbacks(probe)
        val wasBlocked = recording || callOrAlarm
        recording = !live && (voiceInput ?: runCatching {
            audioManager.activeRecordingConfigurations.any(::isVoiceInput)
        }.getOrDefault(recording))
        // 不持有音乐焦点时单独识别来电和闹钟。切换开关不能截断已有中断。
        val watchCalls = concurrent || live || callOrAlarm ||
            (request == null && (recording || wasBlocked || quietUntil > 0L))
        callOrAlarm = watchCalls && runCatching { hasCallOrAlarm() }.getOrDefault(callOrAlarm)
        val blocked = recording || callOrAlarm
        val now = SystemClock.elapsedRealtime()
        if (blocked) {
            quietUntil = 0L
        } else if (wasBlocked) {
            quietUntil = now + QUIET_MS
        } else if (quietUntil <= now) {
            quietUntil = 0L
        }
        active.watchPlayback(concurrent || live || callOrAlarm ||
            (request == null && (blocked || quietUntil > now)))
        if (quietUntil > now) {
            main.postDelayed(probe, quietUntil - now)
        } else if (blocked || concurrent) {
            main.postDelayed(probe, RECHECK_MS)
        }

        // 暂失焦点和本地中断可按任意顺序结束，两者都解除才可恢复。
        val next = when {
            focusState == TRANSIENT -> TRANSIENT
            blocked || quietUntil > now -> LOCAL
            live -> DUCK
            concurrent -> READY
            // CAN_DUCK 只给正在播放的音乐降音量，已自动暂停的仍等 GAIN。
            focusState == DUCK && (state == LOCAL || state == TRANSIENT) -> state
            // 自动暂停时媒体服务可能已退出前台，先让 Dart 为同一 id 发布续播意图。
            request == null && !playing -> RESUME
            request == null -> acquireWhenEligible(now)
            else -> focusState
        }
        if (next == DENIED) return finish(DENIED, notify)
        if (next == LOCAL || next == TRANSIENT) playing = false
        if (next != PENDING) foregroundDeadline = 0L
        val changed = next != state
        state = next
        if (notify && changed) sendChange()
        return next
    }

    private fun isVoiceInput(config: AudioRecordingConfiguration): Boolean {
        if (Build.VERSION.SDK_INT >= 29 && config.isClientSilenced) return false
        return when (config.clientAudioSource) {
            MediaRecorder.AudioSource.DEFAULT,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION -> true
            else -> false
        }
    }

    private fun hasCallOrAlarm(): Boolean {
        val mode = audioManager.mode
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE ||
            (mode == AudioManager.MODE_IN_COMMUNICATION && !live) ||
            audioManager.activePlaybackConfigurations.any {
                it.audioAttributes.usage == AudioAttributes.USAGE_ALARM ||
                    it.audioAttributes.usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE
            }
    }

    // 方法返回与 change 共用序号，Dart 可丢弃晚到的旧快照。
    private fun snapshot(id: Long, value: String): Map<String, Any> =
        mapOf("id" to id, "state" to value, "sequence" to ++sequence)

    private fun sendChange() {
        val id = latestId ?: return
        channel.invokeMethod("change", snapshot(id, state))
    }

    private fun finish(reason: String, notify: Boolean): String {
        val previous = observers
        observers = null
        main.removeCallbacks(probe)
        previous?.close()
        abandonFocus()
        concurrent = false
        live = false
        playing = false
        foregroundDeadline = 0L
        recording = false
        callOrAlarm = false
        quietUntil = 0L
        lastTerminal = reason
        state = reason
        if (notify && previous != null) sendChange()
        return reason
    }

    // 自动暂停时仍保留断开耳机广播。旧一代排队的回调不能作用到新播放。
    private inner class Observers : BroadcastReceiver() {
        private var routeRegistered = false
        private var recordingRegistered = false
        private var playbackRegistered = false
        private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                if (observers === this@Observers && recordingRegistered) refresh(configs.any(::isVoiceInput))
            }
        }
        private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
                if (observers === this@Observers && playbackRegistered) refresh()
            }
        }

        override fun onReceive(context: Context, intent: Intent) {
            if (observers === this && intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                finish(NOISY, notify = true)
            }
        }

        fun start() {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            routeRegistered = runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    context.registerReceiver(this, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    context.registerReceiver(this, filter)
                }
            }.isSuccess
            recordingRegistered = runCatching {
                audioManager.registerAudioRecordingCallback(recordingCallback, main)
            }.isSuccess
        }

        fun watchPlayback(enabled: Boolean) {
            if (enabled == playbackRegistered) return
            if (enabled) {
                playbackRegistered = runCatching {
                    audioManager.registerAudioPlaybackCallback(playbackCallback, main)
                }.isSuccess
            } else {
                playbackRegistered = false
                runCatching { audioManager.unregisterAudioPlaybackCallback(playbackCallback) }
            }
        }

        fun close() {
            watchPlayback(false)
            if (recordingRegistered) runCatching { audioManager.unregisterAudioRecordingCallback(recordingCallback) }
            if (routeRegistered) runCatching { context.unregisterReceiver(this) }
        }
    }

    private companion object {
        const val READY = "ready"
        const val DUCK = "duck"
        const val LOCAL = "local"
        const val TRANSIENT = "transient"
        const val RESUME = "resume"
        const val PENDING = "pending"
        const val LOST = "lost"
        const val DENIED = "denied"
        const val NOISY = "noisy"
        const val QUIET_MS = 450L
        const val RECHECK_MS = 1_000L
        const val FOREGROUND_CHECK_MS = 50L
        const val FOREGROUND_TIMEOUT_MS = 1_500L
    }
}
