package app.pipo.nativeapp.data.agent.lifecycle

import java.util.concurrent.TimeUnit

/** Task and temporary record retention. Playable audio shares the playback cache budget. */
object AgentRetentionPolicy {
    val terminalRecordAgeMs: Long = TimeUnit.HOURS.toMillis(24)
    val abandonedTemporaryAgeMs: Long = TimeUnit.HOURS.toMillis(24)
    val maintenanceIntervalMs: Long = TimeUnit.HOURS.toMillis(1)

    fun expired(timestampMs: Long, nowMs: Long, retentionMs: Long): Boolean =
        timestampMs > 0L && nowMs >= timestampMs && nowMs - timestampMs >= retentionMs
}
