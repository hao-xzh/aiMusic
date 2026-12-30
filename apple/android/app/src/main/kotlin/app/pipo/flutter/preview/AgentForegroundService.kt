package app.pipo.flutter.preview

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import java.util.concurrent.TimeUnit

class AgentForegroundService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable(::expire)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "AI 任务", NotificationManager.IMPORTANCE_LOW)
            )
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification(),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
            )
            if (wakeLock == null) {
                wakeLock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:AgentTask")
                    .apply { acquire(MAX_RUN_MS) }
                handler.postDelayed(timeout, MAX_RUN_MS)
            }
            AgentBackground.foregroundStarted(this)
        } catch (_: IllegalStateException) {
            AgentBackground.foregroundRejected()
            stopWork()
        } catch (_: SecurityException) {
            AgentBackground.foregroundRejected()
            stopWork()
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) = expire()

    override fun onDestroy() {
        AgentBackground.foregroundStopped(this)
        clearWork()
        super.onDestroy()
    }

    private fun expire() {
        AgentBackground.foregroundStopped(this)
        stopWork()
    }

    internal fun stopWork() {
        clearWork()
        stopSelf()
    }

    private fun clearWork() {
        handler.removeCallbacks(timeout)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("AI 任务运行中")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
    }

    private companion object {
        const val CHANNEL = "pipo-agent-work"
        const val NOTIFICATION_ID = 43_401
        val MAX_RUN_MS = TimeUnit.MINUTES.toMillis(30)
    }
}
