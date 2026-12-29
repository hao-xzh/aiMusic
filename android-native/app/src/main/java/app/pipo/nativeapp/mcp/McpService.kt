package app.pipo.nativeapp.mcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.ServiceCompat
import app.pipo.nativeapp.MainActivity

/** The opt-in listener must be reachable even when the player has no ongoing media session. */
class McpService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val channel = "pipo_local_mcp"
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, "MCP 服务", NotificationManager.IMPORTANCE_LOW)
            )
            val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notification = Notification.Builder(this, channel)
                .setSmallIcon(androidx.media3.session.R.drawable.media3_notification_small_icon)
                .setContentTitle("Pipo MCP 服务")
                .setContentText("已启用本机音乐控制，可在 Pipo 设置中关闭")
                .setContentIntent(open)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .build()
            ServiceCompat.startForeground(this, 18960, notification,
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        } catch (failure: RuntimeException) {
            LocalMcp.onServiceFailed(failure)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        LocalMcp.onServiceReady()
        return START_STICKY
    }

    override fun onDestroy() {
        LocalMcp.onServiceStopped()
        super.onDestroy()
    }
}
