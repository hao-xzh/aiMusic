package app.pipo.nativeapp.data.agent.lifecycle

import java.io.File

/** Created only from an owning store's metadata; filenames alone never establish ownership. */
data class AgentCleanupCandidate(
    val file: File,
    val allowedRoot: File,
    val kind: String,
    val createdAtMs: Long,
    val generatedAudio: Boolean,
    val resultId: String? = null,
    val jobId: String? = null,
)

data class AgentCleanupPlan(
    val candidates: List<AgentCleanupCandidate>,
    val blockedReason: String? = null,
    val retiredRecords: Int = 0,
)
