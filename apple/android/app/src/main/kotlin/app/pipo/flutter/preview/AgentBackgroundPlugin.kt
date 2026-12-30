package app.pipo.flutter.preview

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import com.ryanheise.audioservice.AudioService
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodChannel

internal class AgentBackgroundPlugin(private val recoveryLaunchTask: String?) : FlutterPlugin, ActivityAware {
    private lateinit var channel: MethodChannel
    private var activity: MainActivity? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        val context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, "pipo/assistant_lifecycle")
        channel.setMethodCallHandler { call, result ->
            val arguments = call.arguments as? Map<*, *>
            val taskId = arguments?.get("taskId") as? String
            val recoverable = arguments?.get("recoverable") == true
            when (call.method) {
                "begin" -> result.success(
                    AgentBackground.begin(context, channel, activity?.canStartAgentService == true, taskId, recoverable)
                )
                "end" -> {
                    (call.arguments as? Int)?.let(AgentBackground::end)
                    result.success(null)
                }
                "checkpoint" -> {
                    (arguments?.get("token") as? Int)?.let { token ->
                        AgentBackground.checkpoint(token, taskId, recoverable)
                    }
                    result.success(null)
                }
                "recoveryTask" -> result.success(
                    AgentBackground.recovery?.taskId ?: recoveryLaunchTask.takeIf { activity == null }
                )
                "recoveryReady" -> {
                    AgentBackground.recovery?.finish()
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
        AgentBackground.engineDetached(channel)
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activity = binding.activity as? MainActivity
    }

    override fun onDetachedFromActivity() {
        activity = null
    }

    override fun onDetachedFromActivityForConfigChanges() = onDetachedFromActivity()

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = onAttachedToActivity(binding)

    companion object {
        fun install(engine: FlutterEngine, recoveryLaunchTask: String? = null) {
            if (!engine.plugins.has(AgentBackgroundPlugin::class.java)) {
                engine.plugins.add(AgentBackgroundPlugin(recoveryLaunchTask))
            }
        }
    }
}

// Flutter channel, Activity, and service callbacks are all serialized on the main thread.
internal object AgentBackground {
    private class Lease(
        val context: Context,
        val channel: MethodChannel,
        val token: Int,
        val job: AgentRecoveryJob?,
        val holdsAudio: Boolean,
    ) {
        var checkpoint: String? = null
        var ticket: String? = null
    }

    private var active: Lease? = null
    private var nextToken = 0
    private var foregroundRequested = false
    private var foreground: AgentForegroundService? = null
    var recovery: AgentRecoveryJob? = null
        private set

    // audio_service disconnects its browser when the last Activity detaches. Keep its
    // existing service bound for the lease so it cannot destroy the shared Dart engine.
    private val audioConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) = Unit
        override fun onServiceDisconnected(name: ComponentName) = Unit
    }

    fun begin(
        context: Context,
        channel: MethodChannel,
        canStartForeground: Boolean,
        taskId: String?,
        recoverable: Boolean,
    ): Int {
        if (active != null) return -1
        val job = recovery
        if (job != null) {
            if (!recoverable || taskId != job.taskId) return -1
        } else if (!canStartForeground || !requestForeground(context)) {
            return -1
        }

        val holdsAudio = runCatching {
            val intent = Intent(context, AudioService::class.java).setAction("android.media.browse.MediaBrowserService")
            context.bindService(intent, audioConnection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        val lease = Lease(context, channel, ++nextToken, job, holdsAudio)
        active = lease
        checkpoint(lease.token, taskId, recoverable)
        job?.taskStarted()
        return lease.token
    }

    fun checkpoint(token: Int, taskId: String?, recoverable: Boolean) {
        val lease = active ?: return
        if (lease.token != token || lease.job != null) return
        val checkpoint = taskId?.takeIf { recoverable && it.isNotBlank() }
        if (lease.checkpoint == checkpoint) return
        lease.checkpoint = checkpoint
        if (checkpoint == null) {
            AgentRecoveryJob.cancel(lease.context)
            lease.ticket = null
        } else {
            lease.ticket = AgentRecoveryJob.schedule(lease.context, checkpoint)
            if (lease.ticket == null) AgentRecoveryJob.cancel(lease.context)
        }
    }

    fun hasTicket(ticket: String): Boolean = active?.ticket == ticket

    fun end(token: Int) {
        val lease = active ?: return
        if (lease.token != token) return
        release(lease, expiring = false)
        lease.job?.finish()
    }

    fun engineDetached(channel: MethodChannel) {
        active?.takeIf { it.channel === channel }?.let { end(it.token) }
    }

    fun attachRecovery(job: AgentRecoveryJob): Boolean {
        if (active != null || recovery != null) return false
        recovery = job
        return true
    }

    fun detachRecovery(job: AgentRecoveryJob, expiring: Boolean) {
        if (recovery !== job) return
        recovery = null
        active?.takeIf { it.job === job }?.let { release(it, expiring) }
    }

    private fun requestForeground(context: Context): Boolean {
        if (foregroundRequested || foreground != null) return true
        return try {
            foregroundRequested = context.startForegroundService(Intent(context, AgentForegroundService::class.java)) != null
            foregroundRequested
        } catch (_: IllegalStateException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    fun foregroundStarted(service: AgentForegroundService) {
        foregroundRequested = false
        if (active?.let { it.job == null } == true) {
            foreground = service
        } else {
            service.stopWork()
        }
    }

    fun foregroundRejected() {
        foregroundRequested = false
        active?.takeIf { it.job == null }?.let { release(it, expiring = false) }
    }

    fun foregroundStopped(service: AgentForegroundService) {
        if (foreground !== service) return
        foreground = null
        active?.takeIf { it.job == null }?.let { release(it, expiring = true) }
    }

    private fun release(lease: Lease, expiring: Boolean) {
        active = null
        if (expiring) lease.channel.invokeMethod("expiring", lease.token)
        if (lease.job == null) {
            AgentRecoveryJob.cancel(lease.context)
            val service = foreground
            foreground = null
            service?.stopWork()
        }
        if (lease.holdsAudio) lease.context.unbindService(audioConnection)
    }
}
