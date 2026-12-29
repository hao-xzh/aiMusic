package app.pipo.nativeapp.ui

import android.os.SystemClock
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.TrackDedupe
import app.pipo.nativeapp.playback.ManualTrackChanges
import app.pipo.nativeapp.playback.PlayerUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Observe the transport that is actually presenting audio, including Apple and mixed queues. */
internal data class WallPlayback(val id: String?, val playing: Boolean, val duration: Long) {
    constructor(state: PlayerUiState) : this(
        state.currentTrackId, state.isPlaying && !state.isRoomPlayback,
        state.durationMs.takeIf { it > 0 } ?: state.queue.getOrNull(state.currentIndex)?.durationMs ?: 0L,
    )
}

/** Presentation-only rotation. The player's committed queue and taste feedback are independent. */
internal class HomeWallRotation(
    private val scope: CoroutineScope,
    private val tracks: () -> List<NativeTrack>,
    private val eligible: () -> (NativeTrack) -> Boolean,
    private val replace: (String, NativeTrack) -> Unit,
) {
    private val recent = linkedSetOf<String>()
    private val manual = linkedSetOf<String>()
    private val older = linkedSetOf<String>()
    private val removed = mutableSetOf<String>()
    private val reserve = ArrayDeque<NativeTrack>()
    private var active = WallPlayback(null, false, 0L)
    private var started = 0L
    private var heard = 0L
    private var counted = false
    private var threshold: Job? = null
    private var fetch: Job? = null
    private var drain: Job? = null
    private var nextFetchAt = 0L
    private var nextFlipAt = 0L
    private var shown = false
    private var interacting = false
    private var refreshing = true
    private var batch = 0L
    private var requestedChange: Pair<String, String>? = null

    init {
        scope.launch { ManualTrackChanges.events.collect { skip(it) } }
    }

    fun reset() {
        batch++
        threshold?.cancel()
        fetch?.cancel()
        drain?.cancel()
        recent.clear()
        manual.clear()
        older.clear()
        removed.clear()
        reserve.clear()
        nextFetchAt = 0L
        nextFlipAt = 0L
        requestedChange = null
        refreshing = true
        heard = 0L
        counted = false
        started = SystemClock.elapsedRealtime()
        scheduleThreshold()
    }

    fun setAvailability(visible: Boolean, loading: Boolean, busy: Boolean = false) {
        shown = visible
        interacting = busy
        refreshing = loading
        if (!shown || loading || busy) drain?.cancel()
        if (!loading) pump()
    }

    fun selectionAccepted(old: String?, target: String) {
        if (old == null || old == target || tracks().none { it.id == old }) return
        requestedChange = old to target
        confirmSelection()
    }

    private fun confirmSelection() {
        val (old, target) = requestedChange ?: return
        if (!active.playing || active.id == old) return
        requestedChange = null
        if (active.id == target) skip(old)
    }

    fun playback(next: WallPlayback) {
        if (next == active) return
        val now = SystemClock.elapsedRealtime()
        if (active.playing) heard += (now - started).coerceAtLeast(0L)
        if (active.id != next.id) {
            if (active.duration > 0 && heard >= thresholdMs()) countListen()
            heard = 0L
            counted = false
        }
        active = next
        started = now
        confirmSelection()
        if (next.playing) {
            // Going back to a queued song before its replacement is available keeps it visible.
            manual.remove(next.id)
            older.remove(next.id)
        }
        scheduleThreshold()
        pump()
    }

    private fun thresholdMs() = (active.duration * 4L + 4L) / 5L

    private fun scheduleThreshold() {
        threshold?.cancel()
        if (counted || !active.playing || active.duration <= 0L) return
        threshold = scope.launch {
            delay((thresholdMs() - heard).coerceAtLeast(0L))
            countListen()
            pump()
        }
    }

    private fun countListen() {
        val id = active.id ?: return
        if (counted || id in manual || tracks().none { it.id == id }) return
        counted = true
        recent.remove(id)
        recent.add(id)
        if (recent.size > 3) {
            val earliest = recent.first()
            recent.remove(earliest)
            older.add(earliest)
        }
    }

    private fun skip(id: String) {
        if (tracks().none { it.id == id }) return
        recent.remove(id)
        older.remove(id)
        manual.add(id)
        nextFlipAt = minOf(nextFlipAt, SystemClock.elapsedRealtime() + 620L)
        drain?.cancel()
        pump()
    }

    private fun pump() {
        val wall = tracks()
        if (refreshing || wall.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        val work = manual.isNotEmpty() || older.isNotEmpty()
        if (reserve.isEmpty() && fetch?.isActive != true &&
            (work || active.playing && wall.any { it.id == active.id }) && now >= nextFetchAt) {
            val revision = batch
            val keys = wall.mapTo(removed.toMutableSet()) { TrackDedupe.songKey(it) }
            nextFetchAt = now + 30_000L
            fetch = scope.launch {
                val more = try {
                    PipoGraph.recommendEngine.continueHome(
                        excludeIds = wall.mapNotNullTo(hashSetOf()) { it.neteaseId },
                        anchor = wall.lastOrNull(), wantCount = 8, useAi = false, excludeSongKeys = keys,
                    )
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { emptyList() }
                if (revision != batch) return@launch
                reserve.addAll(more.filter { keys.add(TrackDedupe.songKey(it)) })
                if (reserve.isNotEmpty()) {
                    nextFetchAt = 0L
                    pump()
                }
            }
        }
        if (interacting || (!shown && manual.isEmpty()) || !work || drain?.isActive == true) return
        drain = scope.launch {
            // Manual skips retire now, even behind the player. Older listens wait for a visible wall.
            while (!interacting && !refreshing && (manual.isNotEmpty() || (shown && older.isNotEmpty()))) {
                val id = manual.firstOrNull() ?: older.first()
                if (id == active.id) break
                val old = tracks().firstOrNull { it.id == id }
                if (old == null) { manual.remove(id); older.remove(id); continue }
                if (reserve.isEmpty()) {
                    // Retry a missed supply once while visible. Later signals can request more.
                    if (fetch?.isActive == true) break
                    delay((nextFetchAt - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
                    pump()
                    break
                }
                val wait = nextFlipAt - SystemClock.elapsedRealtime()
                if (wait > 0) { delay(wait); continue }
                val next = reserve.removeFirst()
                val nextKey = TrackDedupe.songKey(next)
                if (next.id == active.id || !eligible()(next) || nextKey in removed ||
                    tracks().any { it.id == next.id || TrackDedupe.songKey(it) == nextKey }) continue
                removed.add(TrackDedupe.songKey(old))
                manual.remove(id)
                older.remove(id)
                replace(id, next)
                nextFlipAt = SystemClock.elapsedRealtime() + if (manual.isEmpty()) 3_000L else 650L
            }
        }
    }
}
