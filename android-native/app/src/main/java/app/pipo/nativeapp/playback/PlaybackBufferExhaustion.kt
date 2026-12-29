package app.pipo.nativeapp.playback

/** Tracks empty-buffer episodes after this item has actually started playing. */
internal class PlaybackBufferExhaustion {
    private data class Episode(val endedAtMs: Long, val durationMs: Long)

    private val recent = ArrayDeque<Episode>()
    private var emptySinceMs: Long? = null
    var hasPlayed: Boolean = false
        private set

    fun observe(nowMs: Long, playing: Boolean, buffering: Boolean, bufferExhausted: Boolean) {
        if (playing) hasPlayed = true
        if (buffering) {
            if (bufferExhausted && hasPlayed && emptySinceMs == null) emptySinceMs = nowMs
        } else {
            emptySinceMs?.let { started ->
                val duration = nowMs - started
                if (duration >= MIN_EPISODE_MS) recent.addLast(Episode(nowMs, duration))
            }
            emptySinceMs = null
        }
        val cutoff = nowMs - WINDOW_MS
        while (recent.firstOrNull()?.endedAtMs?.let { it <= cutoff } == true) recent.removeFirst()
    }

    fun isRepeated(nowMs: Long): Boolean {
        val current = emptySinceMs?.let { nowMs - it } ?: return false
        return current >= MIN_EPISODE_MS && recent.size >= MIN_EPISODES - 1 &&
            recent.sumOf(Episode::durationMs) + current >= MIN_TOTAL_MS
    }

    fun reset(keepPlaybackStart: Boolean = false) {
        recent.clear()
        emptySinceMs = null
        if (!keepPlaybackStart) hasPlayed = false
    }

    private companion object {
        const val WINDOW_MS = 60_000L
        const val MIN_EPISODE_MS = 1_500L
        const val MIN_EPISODES = 3
        const val MIN_TOTAL_MS = 10_000L
    }
}
