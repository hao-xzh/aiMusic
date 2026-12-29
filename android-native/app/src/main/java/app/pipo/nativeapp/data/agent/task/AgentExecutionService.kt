package app.pipo.nativeapp.data.agent.task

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
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.MainActivity
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.runtime.AppForeground
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/** Hosts user-requested agent work independently of the Activity and JobScheduler quota. */
class AgentExecutionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var runner: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var latestStartId = 0
    private var normalStop = false
    private var ready = false
    private var notificationTasks = emptyMap<String, AgentTask>()
    private val observedTaskIds = mutableSetOf<String>()
    private var notificationTaskId: String? = null
    private var notificationProgress: AgentTaskProgress? = null

    private data class NotificationSnapshot(
        val task: AgentTask?,
        val pendingCount: Int,
        val progress: AgentTaskProgress?,
    )

    override fun onCreate() {
        super.onCreate()
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "AI 任务", NotificationManager.IMPORTANCE_LOW))
            val initial = notificationSnapshot(PipoGraph.agentTasks.store.tasks.value)
            ServiceCompat.startForeground(this, NOTIFICATION,
                notification(agentTaskNotificationContent(initial.task, initial.pendingCount, initial.progress), ongoing = true),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
            ready = true
            running = true
            wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Pipo:AgentExecution")
                .apply { setReferenceCounted(false); acquire(WAKE_TIMEOUT_MS) }
            scope.launch {
                while (isActive) {
                    delay(WAKE_TIMEOUT_MS / 2)
                    wakeLock?.acquire(WAKE_TIMEOUT_MS)
                }
            }
            scope.launch {
                PipoGraph.agentTasks.store.tasks.map(::notificationSnapshot)
                    .distinctUntilChanged { before, after ->
                        before.task?.id == after.task?.id && before.task?.status == after.task?.status &&
                            before.task?.resultReply == after.task?.resultReply && before.task?.error == after.task?.error &&
                            before.pendingCount == after.pendingCount && before.progress == after.progress
                    }.conflate().collect { snapshot ->
                        if (ready && snapshot.task?.status?.isPending == true) {
                            postNotification(agentTaskNotificationContent(snapshot.task, snapshot.pendingCount, snapshot.progress))
                            // Show the newest stream/progress without posting a notification for every token.
                            delay(NOTIFICATION_UPDATE_INTERVAL_MS)
                        }
                    }
            }
            DiagnosticsLogStore.record("ai_agent_background", "foreground_started", mapOf(
                "sdk" to Build.VERSION.SDK_INT,
                "batteryUnrestricted" to getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)))
        } catch (error: Exception) {
            DiagnosticsLogStore.record("ai_agent_background", "foreground_unavailable", mapOf("errorType" to error.javaClass.simpleName))
            ready = false
            normalStop = true
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (!ready) { stopSelf(startId); return START_NOT_STICKY }
        intent?.getStringExtra(TASK_ID)?.let(observedTaskIds::add)
        if (intent?.action == ACTION_STOP) intent.getStringExtra(TASK_ID)?.let(PipoGraph.agentTasks::cancel)
        if (runner?.isActive != true) runner = scope.launch(Dispatchers.IO) { driveTasks() }
        return START_STICKY
    }

    private suspend fun driveTasks() {
        val coordinator = PipoGraph.agentTasks
        try {
            while (scope.isActive) {
                val pending = coordinator.store.pending()
                if (pending.isEmpty()) {
                    val stopped = withContext(Dispatchers.Main.immediate) {
                        if (coordinator.store.pending().isEmpty()) {
                            normalStop = true
                            stopSelfResult(latestStartId).also { if (!it) normalStop = false }
                        } else false
                    }
                    if (stopped) return
                    continue
                }
                val now = System.currentTimeMillis()
                val due = pending.firstOrNull { it.status != AgentTaskStatus.WAITING_STUDIO || it.nextRunAtMs <= now }
                if (due != null) {
                    val completed = coordinator.executePersisted(due.id, executionSource = "foreground_service")
                    if (!completed && coordinator.store.task(due.id)?.status in setOf(AgentTaskStatus.QUEUED, AgentTaskStatus.RUNNING)) {
                        delay(AgentTaskStore.MIN_STUDIO_DELAY_MS)
                    }
                } else {
                    val next = pending.minOf { it.nextRunAtMs }
                    withTimeoutOrNull((next - now).coerceAtLeast(1L)) {
                        coordinator.store.tasks.first { tasks ->
                            val waiting = tasks.filter { it.status.isPending }
                            waiting.isEmpty() || waiting.any { it.status != AgentTaskStatus.WAITING_STUDIO || it.nextRunAtMs < next }
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            DiagnosticsLogStore.record("ai_agent_background", "runner_interrupted", mapOf("errorType" to error.javaClass.simpleName))
            try { coordinator.scheduleRecovery() }
            finally { withContext(Dispatchers.Main.immediate) { stopSelf() } }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        DiagnosticsLogStore.record("ai_agent_background", "system_time_limit", mapOf("serviceType" to fgsType))
        PipoGraph.agentTasks.interruptActiveExecutions("system_background_time_limit")
        stopSelf()
    }

    override fun onDestroy() {
        val finished = if (normalStop) {
            notificationSnapshot(PipoGraph.agentTasks.store.tasks.value).takeIf {
                it.pendingCount == 0 && it.task != null && !it.task.status.isPending
            }?.let { agentTaskNotificationContent(it.task, 0, it.progress) }
        } else null
        running = false
        ready = false
        if (!normalStop) PipoGraph.agentTasks.interruptActiveExecutions("background_service_stopped")
        scope.cancel()
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
        stopForeground(if (finished != null) STOP_FOREGROUND_DETACH else STOP_FOREGROUND_REMOVE)
        // Replace the foreground work indicator with the actual final reply/result.
        // Keep it readable after the service ends; opening or dismissing it clears it.
        finished?.let(::postNotification)
        DiagnosticsLogStore.record("ai_agent_background", "foreground_stopped", mapOf("normal" to normalStop))
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notificationSnapshot(tasks: List<AgentTask>): NotificationSnapshot {
        val pending = tasks.filter { it.status.isPending }
        observedTaskIds.retainAll(tasks.map { it.id }.toSet())
        observedTaskIds.addAll(pending.map { it.id })
        val current = pending.firstOrNull { it.status == AgentTaskStatus.RUNNING } ?: pending.firstOrNull()
            ?: tasks.filter { it.id in observedTaskIds && !it.status.isPending }.maxByOrNull { it.updatedAt }
        val previous = current?.let { notificationTasks[it.id] }
        val oldProgress = previous?.progressMessages?.mapIndexed { index, progress ->
            progressKey(progress, index) to progress
        }?.toMap().orEmpty()
        val changed = current?.progressMessages?.withIndex()?.lastOrNull { (index, progress) ->
            oldProgress[progressKey(progress, index)] != progress
        }?.value
        val latest = changed ?: notificationProgress?.takeIf { progress ->
            notificationTaskId == current?.id && current?.progressMessages?.contains(progress) == true
        } ?: current?.progressMessages?.lastOrNull()
        notificationTaskId = current?.id
        notificationProgress = latest
        notificationTasks = tasks.associateBy { it.id }
        return NotificationSnapshot(current, pending.size, latest)
    }

    private fun progressKey(progress: AgentTaskProgress, index: Int): String =
        if (progress.timelineOrder > 0L) "event:${progress.timelineOrder}" else "legacy:$index"

    private fun postNotification(content: AgentTaskNotificationContent) {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(content))
        } catch (error: Exception) {
            DiagnosticsLogStore.record("ai_agent_background", "notification_update_failed",
                mapOf("errorType" to error.javaClass.simpleName))
        }
    }

    private fun notification(content: AgentTaskNotificationContent, ongoing: Boolean = content.ongoing): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setStyle(Notification.BigTextStyle().bigText(content.expandedText))
            .setContentIntent(open).setOngoing(ongoing).setAutoCancel(!ongoing).setOnlyAlertOnce(true)
            .setCategory(if (ongoing) Notification.CATEGORY_PROGRESS else Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .apply {
                if (ongoing && content.taskId != null) {
                    val stop = PendingIntent.getService(this@AgentExecutionService, 0,
                        Intent(this@AgentExecutionService, AgentExecutionService::class.java).setAction(ACTION_STOP)
                            .setData(Uri.parse("pipo-agent://task/${content.taskId}")).putExtra(TASK_ID, content.taskId),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                    addAction(Notification.Action.Builder(null, "停止任务", stop).build())
                }
                if (!ongoing) setTimeoutAfter(TimeUnit.HOURS.toMillis(24))
                if (ongoing && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }.build()
    }

    companion object {
        private const val CHANNEL = "claudio-agent-work"
        private const val NOTIFICATION = 43_401
        private const val ACTION_STOP = "app.pipo.nativeapp.agent.STOP"
        private const val TASK_ID = "task_id"
        private val WAKE_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(10)
        private const val NOTIFICATION_UPDATE_INTERVAL_MS = 500L
        @Volatile var running: Boolean = false
            private set

        /** Start while the user is interacting, not for the first time after going offscreen. */
        fun ensureStarted(context: Context) {
            val task = PipoGraph.agentTasks.store.pending().firstOrNull() ?: return
            if (!running && !AppForeground.isForeground.value) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, AgentExecutionService::class.java).putExtra(TASK_ID, task.id))
            } catch (error: Exception) {
                DiagnosticsLogStore.record("ai_agent_background", "start_deferred", mapOf("errorType" to error.javaClass.simpleName))
            }
        }
    }
}
