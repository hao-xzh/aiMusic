package app.pipo.nativeapp.data.agent.task

/** Yields a durable task for a job poll or a delayed model-request retry. */
class AgentTaskDeferredException(
    val delayMs: Long = 15_000L,
    val progressMessage: String,
    val progressTool: String = "studio_job",
    val progressMessageId: String? = null,
) : RuntimeException(progressMessage)

internal class AgentTaskPersistenceException : IllegalStateException("agent_task_persistence_failed")
