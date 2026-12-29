package app.pipo.nativeapp.playback

import android.content.Context
import android.content.SharedPreferences
import app.pipo.nativeapp.DiagnosticsLogStore
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

object PlaybackSessionClock {
    val sessionId: String = UUID.randomUUID().toString()
    private val queueVersion = AtomicLong(0L)
    private val manualSelectionRevision = AtomicLong(0L)
    private var selectionPreferences: SharedPreferences? = null
    private var observedPlayerState: String? = null
    @Volatile var ownsExternalTimeline: Boolean = false
        private set

    fun noteExternalPlayerMutation() { ownsExternalTimeline = true }

    @Synchronized
    fun installContext(context: Context) {
        if (selectionPreferences != null) return
        selectionPreferences = context.getSharedPreferences("playback_selection", Context.MODE_PRIVATE)
        manualSelectionRevision.set(selectionPreferences!!.getLong("revision", 0L))
        queueVersion.set(selectionPreferences!!.getLong("queue_revision", 0L))
    }

    /** Only explicit song/playlist selection advances this; natural continuation does not. */
    @Synchronized
    fun noteManualSelection() {
        ownsExternalTimeline = false
        val revision = manualSelectionRevision.incrementAndGet()
        selectionPreferences?.edit()?.putLong("revision", revision)?.apply()
    }

    fun currentSelectionRevision(): Long = manualSelectionRevision.get()

    fun isSelectionCurrent(revision: Long?): Boolean =
        revision == null || revision == currentSelectionRevision()

    @Synchronized
    fun bump(reason: String): Long {
        val next = queueVersion.incrementAndGet()
        selectionPreferences?.edit()?.putLong("queue_revision", next)?.commit()
        DiagnosticsLogStore.record(
            area = "playback_session",
            event = "queue_version_bumped",
            fields = mapOf(
                "sessionId" to sessionId,
                "queueVersion" to next,
                "reason" to reason,
            ),
        )
        return next
    }

    /** Observe the actual Media3 timeline/cursor/mode; never advance from a planned queue. */
    @Synchronized
    fun observePlayerState(signature: String): Long {
        if (observedPlayerState != signature) {
            observedPlayerState = signature
            bump("media3_state_changed")
        }
        return queueVersion.get()
    }

    fun currentQueueVersion(): Long = queueVersion.get()

    fun isCurrent(version: Long): Boolean = currentQueueVersion() == version
}
