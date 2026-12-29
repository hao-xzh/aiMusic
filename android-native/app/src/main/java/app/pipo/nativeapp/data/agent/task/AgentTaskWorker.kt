package app.pipo.nativeapp.data.agent.task

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import app.pipo.nativeapp.data.PipoGraph

/** Runs durable tasks and schedules the next workstation poll when nothing is due yet. */
class AgentTaskWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val coordinator = runCatching { PipoGraph.agentTasks }.getOrNull() ?: return Result.retry()
        if (AgentExecutionService.running && coordinator.store.pending().isNotEmpty()) return Result.retry()
        for (task in coordinator.store.pending()) {
            if (coordinator.isExecuting(task.id)) continue
            if (task.status == AgentTaskStatus.WAITING_STUDIO && task.nextRunAtMs > System.currentTimeMillis()) continue
            try {
                coordinator.executePersisted(task.id)
            } catch (_: AgentTaskPersistenceException) {
                // The acknowledged state remains pending and will use WorkManager backoff below.
            }
        }
        val remaining = coordinator.store.pending()
        if (remaining.any { it.status != AgentTaskStatus.WAITING_STUDIO }) return Result.retry()
        if (remaining.isNotEmpty()) coordinator.scheduleRecovery()
        return Result.success()
    }
}
