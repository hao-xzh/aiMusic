package app.pipo.flutter.preview

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.Process
import android.os.SystemClock
import com.ryanheise.audioservice.AudioServicePlugin
import io.flutter.embedding.engine.FlutterEngineCache
import java.util.UUID
import java.util.concurrent.TimeUnit

class AgentRecoveryJob : JobService() {
    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable { close(expiring = true, reportFinished = true) }
    private var parameters: JobParameters? = null
    internal var taskId: String? = null
        private set

    override fun onStartJob(params: JobParameters): Boolean {
        val extras = params.extras
        val ticket = extras.getString(TICKET) ?: return false
        val task = extras.getString(TASK) ?: return false
        if (SystemClock.elapsedRealtime() >= extras.getLong(EXPIRES_AT)) return false
        if (extras.getString(OWNER) == processIdentity) {
            // Keep the ticket pending while its original foreground lease still owns it.
            if (!AgentBackground.hasTicket(ticket)) return false
            jobFinished(params, true)
            return true
        }
        if (hasSharedEngine() || wasStoppedByUser(extras) || !consume(ticket)) return false
        if (!AgentBackground.attachRecovery(this)) return false
        taskId = task
        parameters = params
        handler.postDelayed(timeout, STARTUP_WINDOW_MS)
        handler.post {
            if (parameters == null) return@post
            if (hasSharedEngine()) {
                finish()
                return@post
            }
            try {
                AgentBackgroundPlugin.install(AudioServicePlugin.getFlutterEngine(applicationContext), recoveryLaunchTask = task)
            } catch (_: RuntimeException) {
                finish()
            }
        }
        return true
    }

    internal fun taskStarted() {
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, RECOVERY_WINDOW_MS)
    }

    internal fun finish() = close(expiring = false, reportFinished = true)

    override fun onStopJob(params: JobParameters): Boolean {
        close(expiring = true, reportFinished = false)
        return false
    }

    override fun onDestroy() {
        close(expiring = true, reportFinished = false)
        super.onDestroy()
    }

    private fun close(expiring: Boolean, reportFinished: Boolean) {
        val params = parameters ?: return
        parameters = null
        taskId = null
        handler.removeCallbacks(timeout)
        AgentBackground.detachRecovery(this, expiring)
        if (reportFinished) jobFinished(params, false)
    }

    private fun hasSharedEngine(): Boolean =
        FlutterEngineCache.getInstance().contains(AudioServicePlugin.getFlutterEngineId())

    private fun consume(ticket: String): Boolean {
        val preferences = getSharedPreferences("pipo-agent-recovery", MODE_PRIVATE)
        if (preferences.getString(TICKET, null) == ticket) return false
        // A process death during recovery must not restart the same ticket again.
        return preferences.edit().putString(TICKET, ticket).commit()
    }

    private fun wasStoppedByUser(extras: PersistableBundle): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val exit = runCatching {
            getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(packageName, extras.getInt(OWNER_PID), 1)
                .firstOrNull { it.timestamp >= extras.getLong(SCHEDULED_AT) }
        }.getOrNull()
        // The Android 13 Task Manager can leave ordinary scheduled jobs queued.
        // Start Dart only when the previous exit can be distinguished from that stop.
        return exit?.reason == ApplicationExitInfo.REASON_USER_REQUESTED ||
            exit?.reason == ApplicationExitInfo.REASON_USER_STOPPED ||
            (Build.VERSION.SDK_INT >= 33 && exit == null)
    }

    internal companion object {
        private const val JOB_ID = 43_402
        private const val TICKET = "ticket"
        private const val TASK = "task"
        private const val OWNER = "owner"
        private const val OWNER_PID = "ownerPid"
        private const val SCHEDULED_AT = "scheduledAt"
        private const val EXPIRES_AT = "expiresAt"
        private val processIdentity = UUID.randomUUID().toString()
        private val STARTUP_WINDOW_MS = TimeUnit.SECONDS.toMillis(40)
        private val RECOVERY_WINDOW_MS = TimeUnit.MINUTES.toMillis(3)

        fun schedule(context: Context, task: String): String? {
            val ticket = UUID.randomUUID().toString()
            val extras = PersistableBundle().apply {
                putString(TICKET, ticket)
                putString(TASK, task)
                putString(OWNER, processIdentity)
                putInt(OWNER_PID, Process.myPid())
                putLong(SCHEDULED_AT, System.currentTimeMillis())
                putLong(EXPIRES_AT, SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(30))
            }
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, AgentRecoveryJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(TimeUnit.SECONDS.toMillis(30))
                .setBackoffCriteria(TimeUnit.MINUTES.toMillis(1), JobInfo.BACKOFF_POLICY_LINEAR)
                .setExtras(extras)
                .build()
            return runCatching {
                val scheduler = context.getSystemService(JobScheduler::class.java)
                if (scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS) ticket else null
            }.getOrNull()
        }

        fun cancel(context: Context) {
            context.getSystemService(JobScheduler::class.java).cancel(JOB_ID)
        }
    }
}
