package app.pipo.nativeapp.data.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.pipo.nativeapp.MainActivity
import app.pipo.nativeapp.ui.AssistantLiveVoiceOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/** Keeps only an already requested call alive; never restores or creates a call. */
class LiveVoiceCallService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var boundCallToken: String? = null
    private var latestStartId = 0
    private var observer: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var foregroundStarted = false
    private var ready = false
    private val call get() = AssistantLiveVoiceOwner.current

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        val current = call
        if (current == null || !current.hasCall) {
            stopSelf()
            return
        }
        val startupToken = current.callToken
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "实时语音通话", NotificationManager.IMPORTANCE_LOW))
            ServiceCompat.startForeground(this, NOTIFICATION, notification(startupToken),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
            foregroundStarted = true
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Pipo:LiveVoiceCall")
                .apply { setReferenceCounted(false); acquire(WAKE_TIMEOUT_MS) }
            scope.launch {
                try {
                    while (isActive) {
                        delay(WAKE_TIMEOUT_MS / 2)
                        wakeLock?.acquire(WAKE_TIMEOUT_MS)
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { unavailable(boundCallToken ?: startupToken) }
            }
        } catch (_: Exception) {
            unavailable(startupToken)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val current = call
        val intentToken = intent?.getStringExtra(EXTRA_CALL_TOKEN)
        try {
            when (intent?.action) {
                ACTION_START -> {
                    if (intentToken == null || current == null || !current.hasCall || intentToken != current.callToken) {
                        if (current == null || !current.hasCall || boundCallToken != current.callToken) stopSelfResult(startId)
                        return START_NOT_STICKY
                    }
                    if (!foregroundStarted) {
                        unavailable(intentToken)
                        return START_NOT_STICKY
                    }
                    boundCallToken = intentToken
                    ready = true
                    observer?.cancel()
                    observer = scope.launch {
                        try {
                            current.session.state.map { it.phase to it.muted }.distinctUntilChanged().collect {
                                if (boundCallToken != intentToken || current.callToken != intentToken || call !== current) return@collect
                                if (!current.hasCall) stop(intentToken)
                                else if (ready) getSystemService(NotificationManager::class.java)
                                    .notify(NOTIFICATION, notification(intentToken))
                            }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { unavailable(intentToken) }
                    }
                    current.onServiceReady(intentToken)
                }
                ACTION_HANGUP -> if (ready && current != null && intentToken != null && intentToken == boundCallToken &&
                    intentToken == current.callToken && current.hasCall) current.end()
                ACTION_MUTE -> if (ready && current != null && intentToken != null && intentToken == boundCallToken &&
                    intentToken == current.callToken && current.hasCall) {
                    val state = current.session.state.value
                    if (state.phase == LiveVoicePhase.Connected) current.session.setMuted(!state.muted)
                }
            }
        } catch (_: Exception) {
            boundCallToken?.let(::unavailable)
        }
        if (boundCallToken == null) stopSelfResult(startId)
        return START_NOT_STICKY
    }

    private fun unavailable(token: String) {
        if (boundCallToken != null && (boundCallToken != token || call?.callToken != token)) return
        ready = false
        call?.takeIf { it.callToken == token && it.hasCall }
            ?.onServiceUnavailable(token, "无法维持后台语音服务，请返回应用重新拨打")
        if (latestStartId == 0) stopSelf() else stopSelfResult(latestStartId)
    }

    override fun onDestroy() {
        ready = false
        foregroundStarted = false
        if (activeInstance === this) activeInstance = null
        scope.cancel()
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
        boundCallToken?.let { token ->
            call?.takeIf { it.callToken == token && it.hasCall }
                ?.onServiceUnavailable(token, "后台语音服务已停止，请重新拨打")
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(token: String): Notification {
        val current = call?.takeIf { it.callToken == token }
        val state = current?.session?.state?.value ?: LiveVoiceState()
        val text = when {
            current?.loading == true || state.phase == LiveVoicePhase.Connecting -> "正在连接实时通话…"
            state.phase == LiveVoicePhase.Closing -> "正在结束通话…"
            state.muted -> "麦克风已静音，仍可听到回复"
            else -> "通话中，点击返回聊天"
        }
        val open = PendingIntent.getActivity(this, NOTIFICATION,
            Intent(this, MainActivity::class.java).setAction(ACTION_OPEN_CALL)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun actionIntent(action: String) = PendingIntent.getService(this, NOTIFICATION,
            Intent(this, LiveVoiceCallService::class.java).setAction(action)
                .setData(Uri.parse("pipo-live://call/$token")).putExtra(EXTRA_CALL_TOKEN, token),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Pipo 实时语音")
            .setContentText(text).setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_CALL).setVisibility(Notification.VISIBILITY_PRIVATE)
            .apply {
                if (state.phase == LiveVoicePhase.Connected) {
                    addAction(Notification.Action.Builder(null, if (state.muted) "取消静音" else "静音", actionIntent(ACTION_MUTE)).build())
                }
                addAction(Notification.Action.Builder(null, "挂断", actionIntent(ACTION_HANGUP)).build())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }.build()
    }

    companion object {
        private const val CHANNEL = "pipo-live-voice"
        private const val NOTIFICATION = 43_402
        private const val ACTION_START = "app.pipo.nativeapp.live.START"
        private const val ACTION_HANGUP = "app.pipo.nativeapp.live.HANGUP"
        private const val ACTION_MUTE = "app.pipo.nativeapp.live.MUTE"
        private const val EXTRA_CALL_TOKEN = "call_token"
        const val ACTION_OPEN_CALL = "app.pipo.nativeapp.live.OPEN_CALL"
        private val WAKE_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(10)
        private var activeInstance: LiveVoiceCallService? = null

        /** Must be requested while visible and with microphone permission already granted. */
        fun start(context: Context, token: String) {
            ContextCompat.startForegroundService(context,
                Intent(context, LiveVoiceCallService::class.java).setAction(ACTION_START).putExtra(EXTRA_CALL_TOKEN, token))
        }

        fun stop(token: String) {
            val service = activeInstance ?: return
            if (service.boundCallToken == token) service.stopSelfResult(service.latestStartId)
        }
    }
}
