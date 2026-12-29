package app.pipo.nativeapp.apple

import android.content.Context
import android.graphics.Bitmap
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.PowerManager
import android.os.SystemClock
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.MusicSourceRef
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.playback.PlaybackQueueMode
import app.pipo.nativeapp.playback.PlaybackSessionClock
import app.pipo.nativeapp.playback.listentogether.ListenTogetherHost
import app.pipo.nativeapp.runtime.AppForeground
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One Pipo queue per confirmed selection. All mutations run on the main thread. */
internal object AppleNowPlaying {
    val active = MutableStateFlow<AppleQueue?>(null)
    private var requests = 0
    val selecting get() = requests > 0

    suspend fun <T> selectingSong(block: suspend () -> T): T {
        requests++
        try { return block() } finally { requests-- }
    }

    fun adopt(context: Context, actual: AppleTrack) {
        if (actual.id.isBlank() || active.value?.snapshot?.value?.id == actual.id) return
        val ref = MusicSourceRef(MusicProviders.APPLE, actual.id)
        val track = NativeTrack(id = ref.key, sourceRef = ref, title = actual.title, artist = actual.artist,
            album = actual.album, durationMs = actual.durationMs, artworkUrl = actual.artwork, streamUrl = "")
        MixedPlayback.adoptApple(context, track, actual)
    }

    fun clear(queue: AppleQueue? = active.value, pause: Boolean = false) {
        if (queue != null && queue === active.value) MixedPlayback.detach(pause)
    }

    fun leave(pause: Boolean) {
        val queue = active.value ?: return
        if (pause) queue.remote.pauseForHandoff()
        active.value = null
        queue.close()
    }
}

internal data class MixedTimeline(
    val tracks: List<NativeTrack>, val index: Int, val mode: PlaybackQueueMode,
    val nextRequested: Boolean = false,
    val appleUnavailable: Boolean = false,
    val shelfKeys: List<String> = emptyList(),
    val parkedPositionMs: Long = 0L,
) {
    val current get() = tracks[index]
    val agentMode get() = when (mode) {
        PlaybackQueueMode.SingleLoop -> "repeat_one"
        PlaybackQueueMode.OrderOnce -> "sequential"
        PlaybackQueueMode.PlaylistLoop -> "repeat_all"
        PlaybackQueueMode.ShufflePlay -> "shuffle"
        PlaybackQueueMode.AiRadio -> "ai_radio"
    }
    val canNext get() = target(1) != null
    val canPrevious get() = target(-1) != null
    fun target(step: Int, automatic: Boolean = false, from: Int = index): Int? = when {
        automatic && mode == PlaybackQueueMode.SingleLoop && !nextRequested -> index
        from + step in tracks.indices -> from + step
        mode == PlaybackQueueMode.OrderOnce -> null
        else -> if (step == 1) 0 else tracks.lastIndex
    }
}

internal data class AppleQueueState(
    val timeline: MixedTimeline, val actual: AppleTrack, val artwork: Bitmap? = null, val artworkUrl: String? = null,
) {
    val current get() = timeline.current
    val tracks get() = timeline.tracks
    val index get() = timeline.index
    val mode get() = timeline.mode
    val id get() = actual.id
    val agentMode get() = timeline.agentMode
    val canNext get() = timeline.canNext
    val canPrevious get() = timeline.canPrevious
}

/** Projection and callbacks only for the Apple portion of the Pipo queue. */
internal class AppleQueue(
    private val context: Context, initial: AppleQueueState,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val remote = AppleMusicRemote(context, scope)
    val snapshot = MutableStateFlow(initial)
    private var current: AppleQueueState
        get() = snapshot.value
        set(value) { snapshot.value = value }
    private var cover: Job? = null
    private var mismatch: Job? = null
    private var recovery: Job? = null
    private var recoveredOnce = false
    var parked = false
        private set
    private var finished = false
    private var finishedAt = 0L
    private var deferredEnd: Job? = null
    private var boundary: Job? = null
    private var dueAt = 0L
    private var sleepAtArm = 0L
    private var boundaryLock: PowerManager.WakeLock? = null
    private var lockUntil = 0L
    private var boundarySelection = -1L
    private var checking = false
    private var confirmedToken: MediaSession.Token? = null
    private var lastPlaying: AppleTrack? = null
    private val ownsQueue get() = AppleNowPlaying.active.value === this && !ListenTogetherHost.isActive
    private val power = context.getSystemService(PowerManager::class.java)
    private val background get() = !AppForeground.isForeground.value || !power.isInteractive

    // The session can publish BUFFERING or a reset position before it publishes the next ID.
    // Do not let that transient state release the service that needs to handle the transition.
    val handoffPending: Boolean get() {
        val track = current.actual
        val last = lastPlaying ?: return false
        if (!ownsQueue || parked || track.playing || !last.playing || last.id != track.id ||
            confirmedToken == null || remote.sessionToken != confirmedToken || remote.recentlyControlled() ||
            !PlaybackSessionClock.isSelectionCurrent(boundarySelection)) return false
        if (track.loading) return true
        val duration = last.durationMs.takeIf { it > 0L } ?: current.current.durationMs
        return duration > 0L && last.positionMs >= 0L && last.positionNow() >= duration - 2_000L &&
            (track.playbackState == PlaybackState.STATE_STOPPED || track.playbackState == PlaybackState.STATE_PAUSED &&
                (track.positionMs >= duration - 250L || duration > 10_000L && track.positionMs in 0L..1_500L))
    }

    fun start() {
        remote.start()
        confirmedToken = remote.sessionToken?.takeIf { remote.state.track?.id == current.id }
        ApplePlaybackNotification.attach(context.applicationContext, this, scope)
        loadCover()
        armBoundary(current.actual)
        scope.launch {
            AppForeground.isForeground.drop(1).collectLatest { visible ->
                updateBoundaryLock()
                val last = lastPlaying ?: current.actual
                if (visible || last.playing) reconcile(if (visible) "foreground" else "background", last)
            }
        }
        scope.launch {
            remote.events.collectLatest { event ->
                if (!ownsQueue) return@collectLatest
                if (!event.access) {
                    MixedPlayback.parkApple(this@AppleQueue, "access_lost")
                    return@collectLatest
                }
                val observed = event.track
                if ((AppleNowPlaying.selecting || recovery?.isActive == true) &&
                    observed?.id != current.id) return@collectLatest
                val last = lastPlaying ?: current.actual
                val duration = last.durationMs.takeIf { it > 0 } ?: current.current.durationMs
                val atEnd = last.playing && duration > 0 && last.positionMs >= 0 &&
                    last.positionNow() >= duration - 1_500L
                if (observed == null || observed.id != current.id) {
                    // Even an exhausted order-once queue can receive a late autoplay callback.
                    if (mismatch?.isActive != true && (!finished || SystemClock.elapsedRealtime() - finishedAt < 4_000L)) {
                        checkUnexpectedTrack(observed, last, duration)
                    }
                    return@collectLatest
                }
                if (observed.playing) confirmedToken = remote.sessionToken
                mismatch?.cancel()
                val changedArt = observed.artwork != current.actual.artwork ||
                    (current.artwork == null && cover?.isActive != true && observed.playing && !current.actual.playing)
                current = current.copy(actual = observed)
                if (changedArt) loadCover()
                if (observed.playing) {
                    // Metadata can lag one callback behind the new track's position.
                    // Preserve the outgoing clock until we can distinguish that from a seek.
                    if (atEnd && observed.positionMs in 0L..1_500L && duration > 10_000L &&
                        !finished && !remote.recentlyControlled() && !MixedPlayback.switching &&
                        !AppleNowPlaying.selecting && boundarySelection == PlaybackSessionClock.currentSelectionRevision()) {
                        if (boundary?.isActive != true) armBoundary(last)
                        return@collectLatest
                    }
                    if (observed.positionMs in 0L until duration - 1_500L) {
                        finished = false
                        deferredEnd?.cancel()
                    }
                    lastPlaying = observed
                    armBoundary(observed)
                    MixedPlayback.observeApplePosition(this@AppleQueue, observed)
                    MixedPlayback.refill()
                }
                if (!finished && atEnd && !remote.recentlyControlled() && (observed.playbackState == PlaybackState.STATE_STOPPED ||
                        observed.playbackState == PlaybackState.STATE_PAUSED &&
                            (observed.positionMs == 0L || observed.positionMs >= duration - 250L) ||
                        observed.playing && observed.positionMs >= duration && boundary?.isActive != true)) {
                    finishTrack()
                } else if (!observed.playing && observed.playbackState == PlaybackState.STATE_PAUSED) {
                    if (last.playing && duration > 10_000L && last.positionMs >= 0L &&
                        last.positionNow() >= duration - 2_000L && observed.positionMs in 0L..1_500L &&
                        !remote.recentlyControlled() && !finished && !MixedPlayback.switching) {
                        // A client may reset to a small nonzero offset before changing metadata.
                        armBoundary(last)
                        return@collectLatest
                    }
                    lastPlaying = null
                    boundary?.cancel()
                    releaseBoundaryLock()
                } else if (!observed.playing && !observed.loading) {
                    releaseBoundaryLock()
                }
            }
        }
    }

    private fun releaseBoundaryLock() {
        val lock = boundaryLock ?: return
        boundaryLock = null
        lockUntil = 0L
        if (lock.isHeld) runCatching { lock.release() }
    }

    // A main-looper delay uses uptime, whereas the remote media clock keeps
    // advancing in suspend. Protect just background playback, never the screen.
    private fun updateBoundaryLock() {
        val now = SystemClock.elapsedRealtime()
        val remaining = dueAt - now
        if (!background || !ownsQueue || confirmedToken == null ||
            remote.sessionToken != confirmedToken || (!current.actual.playing && !handoffPending) ||
            finished || remaining < -5_000L) {
            releaseBoundaryLock()
            return
        }
        val timeout = (remaining + 12_000L).coerceIn(5_000L, 300_000L)
        if (boundaryLock?.isHeld == true && lockUntil > now + 5_000L && lockUntil <= now + timeout + 1_000L) return
        releaseBoundaryLock()
        try {
            val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Pipo:AppleHandoff")
            lock.setReferenceCounted(false)
            lock.acquire(timeout)
            boundaryLock = lock
            lockUntil = now + timeout
            DiagnosticsLogStore.record("queue", "apple_clock_armed", mapOf(
                "selection" to boundarySelection, "index" to current.index, "remainingMs" to remaining,
                "timeoutMs" to timeout, "interactive" to power.isInteractive, "wakeHeld" to lock.isHeld))
        } catch (error: RuntimeException) {
            DiagnosticsLogStore.record("queue", "apple_clock_unavailable", mapOf("type" to error.javaClass.simpleName))
        }
    }

    // A deadline triggers an independent read, never a blind skip. Re-arm after
    // a seek or speed change, and keep a single deadline across ordinary ticks.
    private fun armBoundary(sample: AppleTrack) {
        val duration = sample.durationMs.takeIf { it > 0L } ?: current.current.durationMs
        if (!sample.playing || sample.positionMs < 0L || duration <= 0L || finished || sample.id != current.id) return
        val selection = PlaybackSessionClock.currentSelectionRevision()
        val speed = sample.speed.takeIf { it > 0f } ?: 1f
        val target = sample.sampledAt + ((duration - sample.positionMs).coerceAtLeast(0L) / speed).toLong()
        if (boundary?.isActive == true && selection == boundarySelection && kotlin.math.abs(dueAt - target) < 600L) {
            if (background && (boundaryLock?.isHeld != true || lockUntil <= SystemClock.elapsedRealtime() + 5_000L))
                updateBoundaryLock()
            return
        }
        boundary?.cancel()
        dueAt = target
        sleepAtArm = SystemClock.elapsedRealtime() - SystemClock.uptimeMillis()
        boundarySelection = selection
        updateBoundaryLock()
        boundary = scope.launch {
            delay((target - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
            for (attempt in 0..3) {
                if (!ownsQueue || finished || current.id != sample.id ||
                    !PlaybackSessionClock.isSelectionCurrent(selection)) return@launch
                if (reconcile("deadline", lastPlaying ?: sample)) return@launch
                delay(300L shl attempt)
            }
        }
    }

    private suspend fun reconcile(reason: String, last: AppleTrack): Boolean {
        val token = confirmedToken ?: return false
        val selection = PlaybackSessionClock.currentSelectionRevision()
        fun valid() = ownsQueue && !finished && current.id == last.id && token == confirmedToken &&
            !MixedPlayback.switching && !AppleNowPlaying.selecting && recovery?.isActive != true &&
            !remote.recentlyControlled() && PlaybackSessionClock.isSelectionCurrent(selection)
        if (checking || !valid()) return false
        val duration = last.durationMs.takeIf { it > 0L } ?: current.current.durationMs
        val atEnd = duration > 0L && last.playing && last.positionMs >= 0L && last.positionNow() >= duration - 250L
        checking = true
        try {
            val actual = remote.reconcileTrack(token, selection)
            val next = MixedPlayback.expectedAppleId()
            val verifiedNext = atEnd && next != null && actual?.id == last.id &&
                remote.hasVerifiedNext(last.id, next, token)
            DiagnosticsLogStore.record("queue", "apple_boundary_check", mapOf(
                "reason" to reason, "selection" to selection, "expectedId" to last.id, "observedId" to actual?.id,
                "nextId" to next, "index" to current.index, "verifiedNext" to verifiedNext,
                "state" to actual?.playbackState, "positionMs" to actual?.positionMs,
                "remainingMs" to (duration - last.positionNow()), "lateMs" to (SystemClock.elapsedRealtime() - dueAt),
                "suspendMs" to (SystemClock.elapsedRealtime() - SystemClock.uptimeMillis() - sleepAtArm).coerceAtLeast(0L),
                "wakeHeld" to (boundaryLock?.isHeld == true), "atEnd" to atEnd, "sameSession" to (remote.sessionToken == token)))
            if (!valid() || actual == null || remote.sessionToken != token) return false
            if (actual.id != last.id) {
                if (mismatch?.isActive != true) checkUnexpectedTrack(actual, last, duration)
                return true
            }
            if (!atEnd) return true
            val reset = actual.playing && duration > 10_000L && actual.positionMs in 0L..1_500L &&
                selection == boundarySelection && !remote.recentlyControlled()
            if (reset) {
                delay(240L)
                if (!valid()) return false
                val settled = remote.reconcileTrack(token, selection) ?: return false
                if (!valid() || settled.id != last.id || !settled.playing || settled.positionMs !in 0L..2_000L)
                    return false
                if (current.mode == PlaybackQueueMode.SingleLoop && !current.timeline.nextRequested) {
                    lastPlaying = settled
                    armBoundary(settled)
                    return true
                }
            }
            if (reset || actual.playing && actual.positionNow() >= duration ||
                actual.playbackState == PlaybackState.STATE_STOPPED ||
                actual.playbackState == PlaybackState.STATE_PAUSED && (actual.positionMs >= duration - 250L ||
                    actual.positionMs in 0L..1_500L && duration > 10_000L && selection == boundarySelection)) {
                // Give a verified native transition one short metadata cycle.
                // An unverified queue must not run on into Apple's own list.
                if (verifiedNext && actual.playing && SystemClock.elapsedRealtime() - dueAt < 240L) return false
                if (!verifiedNext && actual.playing && !reset && valid()) remote.pauseForHandoff()
                finishTrack()
                return true
            }
            return false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: RuntimeException) {
            DiagnosticsLogStore.record("queue", "apple_boundary_failed", mapOf("type" to error.javaClass.simpleName))
            return false
        } finally {
            checking = false
        }
    }

    private fun checkUnexpectedTrack(observed: AppleTrack?, last: AppleTrack, duration: Long) {
        val expected = current.id
        val token = confirmedToken
        val selection = PlaybackSessionClock.currentSelectionRevision()
        val wasForeground = AppForeground.isForeground.value
        val position = last.positionNow()
        fun sameSelection() = ownsQueue && current.id == expected && confirmedToken == token &&
            PlaybackSessionClock.isSelectionCurrent(selection)
        fun stillCurrent() = sameSelection() && !MixedPlayback.switching && !AppleNowPlaying.selecting
        mismatch = scope.launch {
            // Metadata and state arrive independently. A buffering event must not impose a
            // two-second delay if the actual playing ID is published immediately afterwards.
            val staged = MixedPlayback.hasNativeHandoff(this@AppleQueue)
            val nearTail = last.playing && last.positionMs >= 0 && duration > 0 && duration - position <= 10_000L
            fun starting(track: AppleTrack?) = track != null && track.id.isNotBlank() &&
                (track.playing || (staged || nearTail) && track.loading)
            if (!starting(observed)) {
                withTimeoutOrNull(if (nearTail) 350L else 2_000L) {
                    remote.events.first { event ->
                        val track = event.track
                        !event.access || track?.id == expected || starting(track)
                    }
                }
            }
            // A fresh read below still checks both session and item. No extra
            // debounce for an already playing successor at a confirmed tail.
            if (!nearTail || observed?.playing != true) delay(if (staged || nearTail) 55L else 180L)
            // A slow native prepare must not give Apple's autoplay several seconds of audio.
            // The existing movement owns advancement, so only silence a verified tail continuation.
            if (MixedPlayback.switching && sameSelection() && !AppleNowPlaying.selecting) {
                if (nearTail && token != null) {
                    val live = remote.recheckTrack()
                    if (live != null && starting(live) && live.id != expected && !MixedPlayback.expectsApple(live.id) &&
                        sameSelection() && remote.sessionToken == token && !AppleNowPlaying.selecting) {
                        remote.pauseAndConfirmUnexpected(live.id, token)
                    }
                }
                return@launch
            }
            if (!stillCurrent()) return@launch
            val actual = remote.recheckTrack()
            if (!stillCurrent() || actual?.id == expected) return@launch
            if (actual != null && (token == null || remote.sessionToken != token)) {
                MixedPlayback.parkApple(this@AppleQueue, "session_replaced")
                return@launch
            }
            if (actual != null && token != null && MixedPlayback.expectsApple(actual.id)) {
                val confirmed = remote.confirmTransition(actual.id, token, allowLate = nearTail)
                if (!stillCurrent()) return@launch
                if (confirmed != null && MixedPlayback.appleTransition(confirmed)) return@launch
                if (remote.sessionToken != token || remote.state.track?.id != actual.id) return@launch
                // A prequeued item may still be loading. Never classify it as a foreign song.
                if (nearTail && !finished && !actual.playing && !actual.loading) finishTrack()
                return@launch
            }
            val atEnd = last.playing && duration > 0 && last.positionMs >= 0 &&
                last.positionNow() >= duration - 1_500L
            val foreground = wasForeground && AppForeground.isForeground.value
            val foreignId = actual?.takeIf { it.playing && it.id.isNotBlank() }?.id
            // Apple may crossfade to its own recommendation several seconds before duration.
            // Protect the confirmed session near the end even if the screen is on in another app.
            val stagedTail = starting(actual) && last.playing && last.id == expected &&
                (nearTail || MixedPlayback.hasNativeHandoff(this@AppleQueue))
            DiagnosticsLogStore.record("queue", "apple_queue_mismatch", mapOf(
                "expectedId" to expected, "actualId" to actual?.id, "nextId" to MixedPlayback.expectedAppleId(),
                "foreignPlaying" to (foreignId != null), "hasSession" to (actual != null), "foreground" to foreground,
                "atEnd" to atEnd, "stagedTail" to stagedTail, "index" to current.index, "wasPlaying" to last.playing,
                "remainingMs" to (duration - position), "observedPositionMs" to actual?.positionMs,
                "selection" to selection))
            if (atEnd || stagedTail || finished) {
                if (actual != null && token != null && (actual.playing || actual.loading)) {
                    val stopped = remote.pauseAndConfirmUnexpected(actual.id, token)
                    if (!stillCurrent()) return@launch
                    if (!stopped && remote.state.track?.let { it.playing || it.loading } == true) {
                        DiagnosticsLogStore.record("queue", "apple_foreign_pause_unconfirmed", mapOf("index" to current.index))
                        // A transport-only session can refuse pause. An exact Apple-to-Apple
                        // selection can still replace the item, without starting a second player.
                        if (nearTail && !finished && remote.sessionToken == token && remote.state.track?.id == actual.id &&
                            MixedPlayback.expectedAppleId() != null && !remote.recentlyControlled()) finishTrack()
                        return@launch
                    }
                }
                if (!finished) finishTrack()
                return@launch
            }
            // Do not fight someone choosing music in the Apple app, or resume after a user pause.
            if (foreignId == null || !foreground || !last.playing) {
                MixedPlayback.parkApple(this@AppleQueue, if (actual == null) "session_missing" else "session_changed")
                return@launch
            }
            if (token == null || !remote.pauseAndConfirmUnexpected(foreignId, token) || !stillCurrent()) return@launch
            if (recoveredOnce) {
                MixedPlayback.parkApple(this@AppleQueue, "recovery_limit")
                return@launch
            }
            recoveredOnce = true
            recovery = scope.launch restore@{
                var resumedPosition = false
                val restored = try {
                    AppleNowPlaying.selectingSong {
                        val ok = remote.controlAndConfirm("play", listOf(expected), null, selection)
                        if (!ok || !sameSelection() || MixedPlayback.switching ||
                            remote.sessionToken != token || remote.state.track?.id != expected) return@selectingSong false
                        if (position > 1_500L && position < duration && remote.state.track?.canSeek == true) {
                            resumedPosition = remote.controlAndConfirm("seek", listOf(expected), position, selection)
                        }
                        remote.state.track?.id == expected
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (!stillCurrent()) return@restore
                DiagnosticsLogStore.record("queue", "apple_queue_restored",
                    mapOf("confirmed" to restored, "positionRestored" to resumedPosition, "index" to current.index))
                if (restored) MixedPlayback.restoreAppleLookahead(this@AppleQueue)
                else {
                    if (AppForeground.isForeground.value && remote.sessionToken == token &&
                        remote.state.track?.id == foreignId) remote.pauseAndConfirmUnexpected(foreignId, token)
                    if (!stillCurrent()) return@restore
                    MixedPlayback.parkApple(this@AppleQueue, "restore_failed")
                }
            }
        }
    }

    fun update(timeline: MixedTimeline, actual: AppleTrack? = null) {
        if (actual == null) {
            current = current.copy(timeline = timeline)
        } else {
            mismatch?.cancel()
            recovery?.cancel()
            deferredEnd?.cancel()
            boundary?.cancel()
            releaseBoundaryLock()
            confirmedToken = remote.sessionToken
            recoveredOnce = false
            lastPlaying = actual
            finished = false
            current = AppleQueueState(timeline, actual)
            armBoundary(actual)
            loadCover()
        }
    }

    suspend fun confirmedSuccessor(id: String): AppleTrack? {
        val token = confirmedToken ?: return null
        if (!ownsQueue || id == current.id || remote.sessionToken != token || !MixedPlayback.expectsApple(id)) return null
        return remote.confirmTransition(id, token)
    }

    suspend fun stopForNativeHandoff(): Boolean {
        val token = confirmedToken
        val live = remote.recheckTrack() ?: return true
        if (!live.playing && !live.loading) return true
        if (!ownsQueue || token == null || token != remote.sessionToken) return false
        // Pause only our own song or a continuation that started at its tail.
        val last = lastPlaying ?: current.actual
        val duration = last.durationMs.takeIf { it > 0L } ?: current.current.durationMs
        if (live.id != current.id && !(last.playing && last.positionMs >= 0L &&
                duration > 0L && duration - last.positionNow() <= 10_000L)) return false
        return remote.pauseAndConfirmUnexpected(live.id, token)
    }

    fun park() {
        parked = true
        AppleNowPlaying.leave(pause = false)
    }

    fun close() {
        releaseBoundaryLock()
        scope.cancel()
        remote.stop()
    }

    private fun finishTrack() {
        if (finished || !ownsQueue) return
        if (MixedPlayback.switching || AppleNowPlaying.selecting) {
            if (deferredEnd?.isActive == true) return
            val selection = PlaybackSessionClock.currentSelectionRevision()
            val expected = current.id
            deferredEnd = scope.launch {
                while (MixedPlayback.switching || AppleNowPlaying.selecting) delay(60L)
                if (ownsQueue && current.id == expected && !finished && PlaybackSessionClock.isSelectionCurrent(selection)) {
                    val live = remote.recheckTrack()
                    if (live?.id == expected && !live.playing && !live.loading) finishTrack()
                }
            }
            return
        }
        mismatch?.cancel()
        boundary?.cancel()
        finished = true
        finishedAt = SystemClock.elapsedRealtime()
        // The lock already has a timeout. Release it promptly if a seek or a
        // shortened track made the old timeout longer than the handoff needs.
        if (lockUntil > finishedAt + 12_000L) releaseBoundaryLock()
        MixedPlayback.ended()
    }

    fun skip(step: Int) { MixedPlayback.skip(step) }

    suspend fun skipAndConfirm(step: Int, selection: Long): Boolean =
        MixedPlayback.skipAndConfirm(step, selection)

    private fun loadCover() {
        cover?.cancel()
        val item = current
        cover = scope.launch {
            val art = try {
                appleArtwork(context, item, remote)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return@launch
            if (ownsQueue && current.id == item.id) current = current.copy(artwork = art.first, artworkUrl = art.second)
        }
    }
}
