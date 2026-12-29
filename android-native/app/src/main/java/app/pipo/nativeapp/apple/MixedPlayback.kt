package app.pipo.nativeapp.apple

import android.content.Context
import android.media.session.MediaSession
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.Player
import app.pipo.nativeapp.BuildConfig
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.AudioAnalysisIds
import app.pipo.nativeapp.data.CLOUD_SEARCH_SOURCE
import app.pipo.nativeapp.data.ContinuousQueueSource
import app.pipo.nativeapp.data.LastPlaybackStore
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.NativeTrackJson
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.QueueContinuationExclusions
import app.pipo.nativeapp.data.TrackDedupe
import app.pipo.nativeapp.data.dj.DjMode
import app.pipo.nativeapp.playback.BackgroundAgentContinuation
import app.pipo.nativeapp.playback.ManualTrackChanges
import app.pipo.nativeapp.playback.NextTrackPrewarmer
import app.pipo.nativeapp.playback.NextTrackPrewarmOutcome
import app.pipo.nativeapp.playback.NextTrackPrewarmPriority
import app.pipo.nativeapp.playback.PlaybackPreparationGate
import app.pipo.nativeapp.playback.PlaybackQueueMode
import app.pipo.nativeapp.playback.PlaybackSessionClock
import app.pipo.nativeapp.playback.PlaybackStreamLevels
import app.pipo.nativeapp.playback.PlaybackUrlResolver
import app.pipo.nativeapp.playback.PlayerPresentationState
import app.pipo.nativeapp.playback.RestoredPlaybackQueue
import app.pipo.nativeapp.playback.listentogether.ListenTogetherHost
import app.pipo.nativeapp.playback.orchestrator.CommittedQueuePlanStore
import app.pipo.nativeapp.runtime.AppForeground
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject

private val NativeTrack.apple get() = musicSource?.providerId == MusicProviders.APPLE
private const val NATIVE_STAGE_WINDOW_MS = 10_000L
private const val NATIVE_WINDOW_SIZE = 4

private fun initialMode(source: ContinuousQueueSource?): PlaybackQueueMode = when {
    source?.repeatsCurrentTrack() == true -> PlaybackQueueMode.SingleLoop
    source?.startsAutomatically() == false -> PlaybackQueueMode.OrderOnce
    source != null -> PlaybackQueueMode.AiRadio
    else -> PlaybackQueueMode.entries.firstOrNull { it.name == PipoGraph.repository.settings.value.playbackMode }
        ?: PlaybackQueueMode.ShufflePlay
}

private fun parseMode(name: String) = when (name) {
    "sequential" -> PlaybackQueueMode.OrderOnce
    "repeat_one" -> PlaybackQueueMode.SingleLoop
    "repeat_all" -> PlaybackQueueMode.PlaylistLoop
    "shuffle" -> PlaybackQueueMode.ShufflePlay
    "ai_radio" -> PlaybackQueueMode.AiRadio
    else -> PlaybackQueueMode.entries.firstOrNull { it.name == name }
}

/** One ordered list for both engines. Only a confirmed selection replaces the previous owner. */
internal object MixedPlayback {
    private var owner: MixedQueue? = null
    private var request = 0L
    private var slotNumber = 0L
    var timeline by mutableStateOf<MixedTimeline?>(null)
        private set
    val active get() = owner != null
    val nativeActive get() = active && timeline?.current?.apple == false
    val switching get() = owner?.switching == true
    fun expectsApple(id: String): Boolean = expectedAppleId() == id
    fun expectedAppleId(): String? = owner?.expectedAppleId()
    fun needsTailAnalysis(id: String): Boolean = nativeActive && timeline?.current?.id == id &&
        owner?.nextIsApple == true
    fun resumeParked() { owner?.resumeParked() }

    /** Restore Pipo's actual order, not the small window left in either playback engine. */
    suspend fun restore(
        context: Context, snapshot: LastPlaybackStore.Snapshot, selection: Long,
        nativeInstalled: Boolean = false, playRequested: () -> Boolean = { false },
        valid: () -> Boolean = { true },
    ): Boolean {
        val saved = snapshot.mixed ?: return false
        if (active || !eligible(snapshot.queue) || !valid() || ListenTogetherHost.isActive ||
            !PlaybackSessionClock.isSelectionCurrent(selection)) return false
        val track = snapshot.queue.getOrNull(snapshot.currentIndex) ?: return false
        val ticket = ++request
        fun allowed() = request == ticket && !active && valid() && !ListenTogetherHost.isActive &&
            PlaybackSessionClock.isSelectionCurrent(selection)
        val store = PipoGraph.lastPlayback
        val mode = store.savedPlaybackMode()?.let(::parseMode) ?: PlaybackQueueMode.OrderOnce
        val source = store.restoreContinuation(PipoGraph.repository, track, snapshot.queue)
        val queue = MixedQueue(context.applicationContext, snapshot.queue, snapshot.currentIndex, source, false, mode, saved)
        val position = snapshot.positionMs.takeIf { track.durationMs <= 0L || it < track.durationMs - 1_500L } ?: 0L
        try {
            if (track.apple) {
                if (!allowed()) return false
                // Opening Pipo must never start audio in a different process.
                queue.restoreParked(position)
                if (playRequested()) queue.resumeParked()
            } else {
                val local = queue.native.connect() ?: return false
                if (!allowed()) return false
                if (nativeInstalled) {
                    if (local.currentMediaItem?.mediaId != track.id) return false
                    queue.commit(snapshot.currentIndex, track.copy(streamUrl = ""), null)
                } else {
                    if (local.mediaItemCount != 0) return false
                    val playable = queue.resolve(track) ?: return false
                    if (!allowed() || local.mediaItemCount != 0) return false
                    queue.commit(snapshot.currentIndex, playable, null, playRequested(), resumeMs = position)
                }
            }
            DiagnosticsLogStore.record("queue", "mixed_restored", mapOf("count" to snapshot.queue.size,
                "index" to snapshot.currentIndex, "provider" to track.musicSource?.providerId, "positionMs" to position))
            return true
        } finally {
            if (owner !== queue) queue.close()
        }
    }

    fun parkApple(projection: AppleQueue, reason: String) {
        if (AppleNowPlaying.active.value !== projection) return
        projection.park()
        owner?.parkApple(reason)
    }

    fun eligible(tracks: List<NativeTrack>) = BuildConfig.THREE_CHANNELS &&
        MusicProviders.APPLE in PipoGraph.repository.settings.value.searchProviderIds &&
        tracks.isNotEmpty() && tracks.all { it.studioPlayback == null &&
            it.musicSource?.providerId in MusicProviders.searchOptions }

    /** Only seed a new owner from the current Pipo player. Never use Apple's remote playlist. */
    fun nativeTimeline(tracks: List<NativeTrack>, index: Int, mode: String): MixedTimeline? {
        if (active || index !in tracks.indices || !eligible(tracks) || tracks.any { it.apple }) return null
        val reported = parseMode(mode) ?: PlaybackQueueMode.OrderOnce
        val saved = PipoGraph.lastPlayback.savedPlaybackMode()?.let(::parseMode)
        val restored = if (reported == PlaybackQueueMode.PlaylistLoop && saved == PlaybackQueueMode.AiRadio &&
            PipoGraph.lastPlayback.hasContinuation()) saved else reported
        return MixedTimeline(tracks, index, restored)
    }

    private fun MixedTimeline.continuation() = BackgroundAgentContinuation.currentSource()
        ?: if (mode == PlaybackQueueMode.AiRadio)
            PipoGraph.lastPlayback.restoreContinuation(PipoGraph.repository, current, tracks) else null

    suspend fun start(
        context: Context, tracks: List<NativeTrack>, index: Int, source: ContinuousQueueSource?,
        preferSettings: Boolean, selection: Long, orderedRequest: Boolean = true, playWhenReady: Boolean = true,
        keepQueueForSingle: Boolean = false, nativeTimeline: MixedTimeline? = null, userInitiated: Boolean = false,
    ): Boolean {
        if (!eligible(tracks) || index !in tracks.indices || ListenTogetherHost.isActive ||
            !PlaybackSessionClock.isSelectionCurrent(selection)) return false
        val ticket = ++request
        val single = tracks.singleOrNull()?.takeIf { keepQueueForSingle && playWhenReady }
        if (single != null) {
            val previous = owner
            if (previous != null) return previous.playSingle(single, selection, preferSettings, userInitiated) {
                request == ticket && owner === previous
            }
            if (nativeTimeline != null) {
                val queue = MixedQueue(context.applicationContext, nativeTimeline.tracks, nativeTimeline.index,
                    nativeTimeline.continuation() ?: source, false, nativeTimeline.mode)
                try {
                    return queue.playSingle(single, selection, preferSettings, userInitiated) { request == ticket && owner == null }
                } finally {
                    if (owner !== queue) queue.close()
                }
            }
        }
        val mode = initialMode(source)
        val ordered = if (!orderedRequest && mode == PlaybackQueueMode.ShufflePlay)
            tracks.take(index + 1) + tracks.drop(index + 1).shuffled() else tracks
        val queue = MixedQueue(context.applicationContext, ordered, index, source, preferSettings, mode)
        try {
            return queue.play(index, selection, playWhenReady, starting = true, userInitiated = userInitiated) { request == ticket }
        } finally {
            if (owner !== queue) queue.close()
        }
    }

    fun adoptApple(context: Context, track: NativeTrack, actual: AppleTrack) {
        if (ListenTogetherHost.isActive) return
        ++request
        val queue = owner ?: MixedQueue(context.applicationContext, listOf(track), 0, null, false, initialMode(null))
        queue.adoptApple(track, actual)
    }

    suspend fun adoptNative(context: Context, tracks: List<NativeTrack>, index: Int, mode: String, selection: Long): Boolean {
        if (ListenTogetherHost.isActive) return false
        val seed = nativeTimeline(tracks, index, mode) ?: return false
        val queue = MixedQueue(context.applicationContext, tracks, index, seed.continuation(), false, seed.mode)
        return adopt(queue, seed, selection) { true }
    }

    /** Keep the current native item playing while a previously native radio gains mixed rows. */
    suspend fun adoptRadio(
        context: Context, tracks: List<NativeTrack>, index: Int, source: ContinuousQueueSource?,
        candidates: List<NativeTrack>, exclusions: QueueContinuationExclusions, valid: () -> Boolean,
    ): Boolean {
        if (!eligible(tracks) || active || DjMode.isActive() || ListenTogetherHost.isActive || !valid()) return false
        val restored = RestoredPlaybackQueue.currentForHandoff()
        val seed = nativeTimeline(restored?.first ?: tracks, restored?.second ?: index,
            PlaybackQueueMode.AiRadio.name) ?: return false
        val queue = MixedQueue(context.applicationContext, seed.tracks, seed.index, source, false, seed.mode)
        if (!queue.addRecommendations(candidates.filterNot(exclusions::excludes), exclusions.songKeys)) {
            queue.close()
            return false
        }
        return adopt(queue, seed, PlaybackSessionClock.currentSelectionRevision()) {
            !DjMode.isActive() && eligible(seed.tracks) && valid()
        }
    }

    private suspend fun adopt(
        queue: MixedQueue, seed: MixedTimeline, selection: Long, valid: () -> Boolean,
    ): Boolean {
        val ticket = ++request
        try {
            val local = queue.native.connect() ?: return false
            if (request != ticket || active || !PlaybackSessionClock.isSelectionCurrent(selection) ||
                local.currentMediaItem?.mediaId != seed.current.id || ListenTogetherHost.isActive || !valid()) return false
            local.repeatMode = Player.REPEAT_MODE_OFF
            local.shuffleModeEnabled = false
            queue.retainNativePrefix(local)
            queue.commit(seed.index, seed.current.copy(streamUrl = ""), null)
            return true
        } finally {
            if (owner !== queue) queue.close()
        }
    }

    fun detach(pause: Boolean = true) {
        ++request
        val previous = owner
        owner = null
        timeline = null
        AppleNowPlaying.leave(pause)
        previous?.close()
    }

    fun detachHomeScreen() { owner?.detachHomeScreen() }
    fun snapshot(): JSONObject? = owner?.snapshot()
    fun refill() { owner?.refill() }
    fun ended() { owner?.ended() }
    fun advanceAfterFailure(mediaId: String?): Boolean {
        val frame = timeline ?: return false
        if (!nativeActive || frame.current.id != mediaId || frame.tracks.size < 2 || !frame.canNext) return false
        owner?.ended(afterFailure = true)
        return true
    }
    fun appleTransition(track: AppleTrack): Boolean = owner?.appleTransition(track) == true
    fun hasNativeHandoff(apple: AppleQueue): Boolean = owner?.hasNativeHandoff(apple) == true
    fun observeApplePosition(apple: AppleQueue, sample: AppleTrack) { owner?.observeApplePosition(apple, sample) }
    fun restoreAppleLookahead(projection: AppleQueue) { owner?.restoreAppleLookahead(projection) }
    fun appleLyricReference(track: NativeTrack): NativeTrack = owner?.appleLyricReference(track) ?: track
    fun setMode(mode: PlaybackQueueMode) { owner?.setMode(mode) }
    fun remove(id: String) { owner?.remove(setOf(id)) }
    fun select(id: String) { owner?.select(id) }
    fun selectSlot(key: String) { owner?.selectSlot(key) }
    fun skip(step: Int) { owner?.skip(step) }
    suspend fun skipAndConfirm(step: Int, selection: Long) = owner?.skipAndConfirm(step, selection) == true

    suspend fun command(
        operation: String, arguments: JSONObject, tracks: List<NativeTrack>, selection: Long,
        source: ContinuousQueueSource? = null, preferSettings: Boolean = false,
        onApplied: (List<NativeTrack>) -> Unit = {},
    ): Boolean {
        val queue = owner ?: return false
        if (ListenTogetherHost.isActive || !PlaybackSessionClock.isSelectionCurrent(selection)) return false
        return queue.command(operation, arguments, tracks, selection, source, preferSettings, onApplied)
    }

    private class Slot(val original: NativeTrack, val auto: Boolean) {
        val shelfKey = "mixed:${++slotNumber}"
        var selected: NativeTrack? = null
        var matchedApple: NativeTrack? = null
        var requestedNext = false
        val shown get() = selected ?: original
    }

    private class NativeHandoff(
        val selection: Long, val token: MediaSession.Token, val expectedEndMs: Long,
    )

    private class AppleReserve(val slot: Slot, val primary: NativeTrack, val lookup: Deferred<NativeTrack?>) {
        var track: NativeTrack? = null
        var cached = false
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private class MixedQueue(
        private val context: Context, initial: List<NativeTrack>, private var cursor: Int,
        private var source: ContinuousQueueSource?, prefer: Boolean, private var mode: PlaybackQueueMode,
        saved: LastPlaybackStore.MixedState? = null,
    ) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val slots = initial.mapIndexedTo(mutableListOf()) { index, track ->
            Slot(saved?.originals?.get(index) ?: track, saved?.automatic?.contains(index) ?: prefer).also {
                if (saved != null) {
                    it.selected = track
                    it.requestedNext = index in saved.requested
                }
            }
        }
        private val removed = saved?.removed?.toMutableSet() ?: mutableSetOf<String>()
        private var parkedMs = 0L
        private val resolver = PlaybackUrlResolver(PipoGraph.repository, PipoGraph.music,
            PlaybackStreamLevels::playback, streamUrlTimeoutMs = 15_000)
        val native = MixedNativePlayer(context, ::nativeTransition) {
            if (live && !current.apple) ended()
        }
        private val live get() = owner === this && !ListenTogetherHost.isActive
        private val current get() = slots[cursor].shown
        private var selectingRevision by mutableStateOf<Long?>(null)
        private val changing get() = selectingRevision != null
        private var movement: Job? = null
        private var pendingMove: Pair<Long, Slot>? = null
        private val matches = mutableMapOf<Slot, Deferred<List<NativeTrack>>>()
        val switching get() = changing || movement?.isActive == true
        private var preparing: Job? = null
        private var extension: Job? = null
        private var prepared: Pair<Slot, NativeTrack>? = null
        private val nativeWindow = mutableMapOf<Slot, NativeTrack>()
        private var windowPolicy = PipoGraph.repository.settings.value.let { it.preferredSearchProviderId to it.searchProviderIds }
        val nextIsApple get() = prepared?.second?.apple == true
        private var appleLeadWindowMs = 9_000L
        private var nativeLeadWindowMs = NATIVE_STAGE_WINDOW_MS
        private var nativeHandoff: NativeHandoff? = null
        private var warmApple: Pair<NativeTrack, AppleMusicRemote>? = null
        private var reserve: AppleReserve? = null
        private val reserveWarmer = NextTrackPrewarmer(context)
        private var revision = 0L
        private var lastTransport: Pair<Boolean, Boolean>? = null

        fun close() {
            scope.cancel()
            releaseReserve()
            releaseWarmApple()
            native.close()
        }

        private fun releaseReserve() {
            reserve?.lookup?.cancel()
            reserve = null
            reserveWarmer.cancelAll()
        }

        private fun releaseWarmApple() {
            warmApple?.second?.stop()
            warmApple = null
        }

        fun expectedAppleId(): String? {
            val target = timeline?.target(1, automatic = true) ?: return null
            val track = prepared?.takeIf { it.first === slots.getOrNull(target) }?.second ?: return null
            return track.takeIf { live && it.apple }?.musicSource?.mediaId
        }

        /** Only the lyric request gets the verified native ID. The queue and the Apple track stay unchanged. */
        fun appleLyricReference(track: NativeTrack): NativeTrack {
            if (!live || !current.apple || current.sourceKey != track.sourceKey) return track
            val original = slots[cursor].original
            val ref = original.musicSource ?: return track
            if (ref.providerId !in MusicProviders.nativeSearch ||
                ref.providerId !in PipoGraph.repository.settings.value.searchProviderIds ||
                selectPlaybackCatalogMatch(track, listOf(original)) == null) return track
            return track.copy(alternateSources = listOf(ref))
        }

        fun detachHomeScreen() {
            val saved = source?.snapshot()?.takeIf { it.homeAccountKey != null } ?: return
            source = saved.restoreSource(PipoGraph.repository, current, slots.map { it.original })
        }

        fun parkApple(reason: String) {
            if (!live || !current.apple) return
            preparing?.cancel()
            releaseReserve()
            nativeHandoff = null
            parkedMs = lastPosition
            publish()
            DiagnosticsLogStore.record("queue", "mixed_apple_parked", mapOf(
                "reason" to reason, "index" to cursor, "size" to slots.size))
        }

        private fun publish(actual: AppleTrack? = null) {
            if (!live) return
            val frame = MixedTimeline(slots.map { it.shown }, cursor, mode,
                nextRequested = slots.getOrNull(cursor + 1)?.requestedNext == true,
                appleUnavailable = current.apple && actual == null && AppleNowPlaying.active.value == null,
                shelfKeys = slots.map { it.shelfKey }, parkedPositionMs = parkedMs)
            timeline = frame
            revision = PlaybackSessionClock.bump("mixed_queue")
            if (current.apple) {
                val projection = AppleNowPlaying.active.value
                if (projection != null) projection.update(frame, actual)
                else if (actual != null) {
                    val queue = AppleQueue(context, AppleQueueState(frame, actual))
                    AppleNowPlaying.active.value = queue
                    queue.start()
                }
            }
            val originals = mutableMapOf<Int, NativeTrack>()
            val automatic = mutableSetOf<Int>()
            val requested = mutableSetOf<Int>()
            slots.forEachIndexed { index, slot ->
                if (slot.shown.sourceKey != slot.original.sourceKey) originals[index] = slot.original
                if (slot.auto) automatic.add(index)
                if (slot.requestedNext) requested.add(index)
            }
            lastPosition = playbackPosition()
            PipoGraph.lastPlayback.saveMixed(frame.tracks, cursor, lastPosition,
                LastPlaybackStore.MixedState(originals, automatic, requested, removed.toSet()), mode.name, source?.snapshot())
        }

        private var lastPosition = 0L

        private fun playbackPosition(): Long {
            if (current.apple) return AppleNowPlaying.active.value?.snapshot?.value?.actual
                ?.takeIf { it.id == current.musicSource?.mediaId }?.positionNow() ?: parkedMs
            return native.player?.takeIf { it.isConnected && it.currentMediaItem?.mediaId == current.id }
                ?.currentPosition?.coerceAtLeast(0L) ?: lastPosition
        }

        fun restoreParked(position: Long) {
            parkedMs = position
            takeOwnership(current)
            publish()
        }

        fun resumeParked() { if (live && timeline?.appleUnavailable == true) move(cursor) }

        fun retainNativePrefix(player: Player) {
            if (mode == PlaybackQueueMode.SingleLoop) return
            for (offset in 1..NATIVE_WINDOW_SIZE) {
                val slot = slots.getOrNull(cursor + offset) ?: break
                val track = slot.shown
                val index = player.currentMediaItemIndex + offset
                if (track.apple || slot.auto || track.streamUrl.isBlank() || index >= player.mediaItemCount ||
                    player.getMediaItemAt(index).mediaId != track.id) break
                nativeWindow[slot] = track
            }
        }

        private fun takeOwnership(chosen: NativeTrack) {
            val previous = owner
            if (previous !== this) {
                if (chosen.apple) previous?.native?.player?.pause()
                previous?.close()
                RestoredPlaybackQueue.finishHandoff()
                BackgroundAgentContinuation.clear()
                CommittedQueuePlanStore.clear()
                DjMode.stop("mixed_queue")
                owner = this
                scope.launch {
                    while (live) {
                        delay(3_000L)
                        if (!live || changing) continue
                        val position = playbackPosition()
                        if (position != lastPosition) {
                            PipoGraph.lastPlayback.updateMixedPosition(position)
                            lastPosition = position
                        }
                    }
                }
                scope.launch {
                    PipoGraph.repository.settings.map { it.preferredSearchProviderId to it.searchProviderIds }
                        .distinctUntilChanged().drop(1).collect {
                            if (live && timeline != null && !changing) prepareNext()
                        }
                }
            }
            PlaybackSessionClock.noteExternalPlayerMutation()
        }

        fun commit(index: Int, chosen: NativeTrack, actual: AppleTrack?, playWhenReady: Boolean = true,
                   staged: Boolean = false, resumeMs: Long = 0L) {
            val previous = owner
            val previousProvider = timeline?.current?.musicSource?.providerId
            takeOwnership(chosen)
            parkedMs = 0L
            lastPosition = resumeMs
            cursor = index
            slots[index].requestedNext = false
            slots[index].selected = chosen.copy(streamUrl = "", streamCacheKey = null)
            if (!chosen.apple) {
                AppleNowPlaying.leave(pause = true)
                if (staged) {
                    if (playWhenReady) native.player?.play()
                } else if (chosen.streamUrl.isNotBlank()) {
                    val queued = previous === this && prepared?.first === slots[index] && prepared?.second === chosen
                    native.set(chosen, playWhenReady, useQueued = queued, startMs = resumeMs)
                }
            } else {
                native.player?.pause()
            }
            publish(actual)
            DiagnosticsLogStore.record("queue", "mixed_selected", mapOf(
                "selection" to PlaybackSessionClock.currentSelectionRevision(),
                "fromProvider" to previousProvider, "nativeReady" to staged,
                "index" to cursor, "size" to slots.size, "provider" to chosen.musicSource?.providerId,
                "originalProvider" to slots[index].original.musicSource?.providerId,
                "preferredProvider" to PipoGraph.repository.settings.value.preferredSearchProviderId,
                "mode" to mode.name, "nextProvider" to slots.getOrNull(cursor + 1)?.shown?.musicSource?.providerId))
            prepareNext()
            refill()
        }

        suspend fun resolve(track: NativeTrack): NativeTrack? {
            if (track.musicSource?.providerId !in PipoGraph.repository.settings.value.searchProviderIds) return null
            if (track.apple) return track
            return withContext(Dispatchers.IO) { resolver.resolveSelectedSource(track) }
        }

        // Seed only an adjacent, resolved Apple item. A native item, a loop or
        // an unresolved catalog match is a hard boundary for the remote queue.
        private fun knownApple(slot: Slot?): String? {
            slot ?: return null
            val settings = PipoGraph.repository.settings.value
            if (MusicProviders.APPLE !in settings.searchProviderIds) return null
            val track = when {
                !slot.auto -> slot.original
                settings.preferredSearchProviderId != MusicProviders.APPLE -> return null
                slot.original.apple -> slot.original
                else -> slot.matchedApple ?: return null
            }
            return track.takeIf { it.apple }?.musicSource?.mediaId
        }

        private suspend fun playApple(track: NativeTrack, selection: Long, userInitiated: Boolean, resumeMs: Long,
                                      followingId: String?): AppleTrack? {
            val id = track.musicSource!!.mediaId
            val active = AppleNowPlaying.active.value
            val warm = warmApple?.takeIf { active == null && it.first === track }?.second
            if (warm != null) warmApple = null
            val started = SystemClock.elapsedRealtime()
            val remote = active?.remote ?: warm ?: AppleMusicRemote(context, scope)
            try {
                if (warm != null) remote.recheckTrack()
                else if (active == null) remote.start(watch = false)
                if (!remote.state.access || !remote.state.installed) return null
                val before = remote.state.track
                val beforeToken = remote.sessionToken
                val ok = AppleNowPlaying.selectingSong {
                    if (!userInitiated && before?.id == id && active?.confirmedSuccessor(id) != null)
                        return@selectingSong true
                    if (remote.state.track?.id == id && active?.snapshot?.value?.id == id && remote.state.track?.canSeek == true)
                        remote.restart(selection)
                    else {
                        val backup = reserve?.takeIf { it.primary === track }
                        remote.controlAndConfirm("play", listOfNotNull(id, followingId?.takeUnless { it == id }), null,
                            selection, userInitiated = userInitiated,
                            nativeStandby = backup?.cached == true || backup?.track?.let(native::hasStaged) == true)
                    }
                }
                // A failed handoff must not leave a newly started Apple playlist playing behind Pipo.
                if (!ok && beforeToken != null && beforeToken == remote.sessionToken &&
                    AppForeground.isForeground.value && PlaybackSessionClock.isSelectionCurrent(selection)) {
                    val unexpected = remote.state.track
                    if (unexpected?.playing == true && unexpected.id != id &&
                        (before?.playing != true || before.id != unexpected.id))
                        remote.pauseAndConfirmUnexpected(unexpected.id, beforeToken)
                }
                val elapsedMs = SystemClock.elapsedRealtime() - started
                val confirmed = remote.state.track?.takeIf { ok && it.id == id && it.playing }
                if (confirmed != null && resumeMs > 0L && confirmed.canSeek &&
                    PlaybackSessionClock.isSelectionCurrent(selection)) {
                    val restored = remote.controlAndConfirm("seek", listOf(id), resumeMs, selection)
                    DiagnosticsLogStore.record("queue", "mixed_apple_resume", mapOf(
                        "selection" to selection, "positionMs" to resumeMs, "confirmed" to restored))
                }
                if (active == null) {
                    appleLeadWindowMs = ((appleLeadWindowMs + elapsedMs * 2 + 6_000L) / 2)
                        .coerceIn(9_000L, 20_000L)
                }
                DiagnosticsLogStore.record("queue", "mixed_apple_start", mapOf(
                    "selection" to selection, "preconnected" to (warm != null), "confirmed" to ok,
                    "elapsedMs" to elapsedMs, "nextWindowMs" to appleLeadWindowMs))
                return remote.state.track?.takeIf { confirmed != null && it.id == id &&
                    (it.playing || resumeMs > 0L && it.loading) }
            } finally {
                if (active == null) remote.stop()
            }
        }

        suspend fun playSingle(track: NativeTrack, selection: Long, prefer: Boolean, userInitiated: Boolean,
                               valid: () -> Boolean): Boolean {
            val existing = slots.indexOfFirst { it.shown.id == track.id }
            val insert = if (existing < 0) Slot(track, prefer) else null
            return play(if (existing >= 0) existing else cursor + 1, selection, starting = !live,
                insert = insert, requested = track, preferOverride = prefer, userInitiated = userInitiated, valid = valid)
        }

        fun adoptApple(track: NativeTrack, actual: AppleTrack) {
            val index = slots.indexOfFirst { it.shown.id == track.id }.takeIf { it >= 0 } ?: (cursor + 1).also {
                slots.add(it, Slot(track, auto = false))
            }
            commit(index, track, actual)
        }

        // A tap can overtake lookahead. Share its in-flight catalog lookup, never a playback command.
        private suspend fun candidatesFor(slot: Slot): List<NativeTrack> {
            val settings = PipoGraph.repository.settings.value
            if (!slot.auto || slot.original.apple || settings.preferredSearchProviderId != MusicProviders.APPLE ||
                MusicProviders.APPLE !in settings.searchProviderIds) return playbackSourceCandidates(slot.original, slot.auto)
            slot.matchedApple?.let { return listOf(it, slot.original) }
            val lookup = matches[slot]?.takeUnless { it.isCancelled } ?: scope.async(start = CoroutineStart.LAZY) {
                try {
                    playbackSourceCandidates(slot.original, true).also { result ->
                        result.firstOrNull { it.apple }?.let { slot.matchedApple = it }
                    }
                } finally {
                    if (matches[slot] === coroutineContext[Job]) matches.remove(slot)
                }
            }.also { matches[slot] = it }
            val result = lookup.await()
            val latest = PipoGraph.repository.settings.value
            return if (latest.preferredSearchProviderId == MusicProviders.APPLE &&
                MusicProviders.APPLE in latest.searchProviderIds) result else playbackSourceCandidates(slot.original, slot.auto)
        }

        private fun retainLookups(vararg keep: Slot?) {
            matches.keys.filterNot { it in keep }.forEach { matches.remove(it)?.cancel() }
        }

        suspend fun play(
            index: Int, selection: Long, playWhenReady: Boolean = true, starting: Boolean = false,
            insert: Slot? = null, requested: NativeTrack? = null, preferOverride: Boolean? = null,
            userInitiated: Boolean = false,
            valid: () -> Boolean = { live },
        ): Boolean {
            val slot = insert ?: slots.getOrNull(index) ?: return false
            val anchor = slots[cursor]
            fun allowed() = !ListenTogetherHost.isActive && valid() && PlaybackSessionClock.isSelectionCurrent(selection) &&
                (if (insert != null) slots.getOrNull(index - 1) === anchor && slots[cursor] === anchor
                else slots.getOrNull(index) === slot)
            if (selectingRevision == selection || !allowed()) return false
            selectingRevision = selection
            val started = SystemClock.elapsedRealtime()
            var committed = false
            var immediateReserve: Deferred<NativeTrack?>? = null
            try {
                preparing?.cancel()
                val following = if (insert == null) slots.getOrNull(index + 1)?.takeUnless {
                    mode == PlaybackQueueMode.SingleLoop && !it.requestedNext
                } else null
                retainLookups(slot, following)
                if (native.awaitingHandoff) preparing?.join()
                if (!allowed()) return false
                val resuming = slot === anchor && live && timeline?.appleUnavailable == true && requested == null
                val original = requested ?: if (resuming) slot.shown else slot.original
                val auto = if (resuming) false else preferOverride ?: slot.auto
                val preloaded = if (auto == slot.auto && original.sourceKey == slot.original.sourceKey &&
                    windowPolicy == PipoGraph.repository.settings.value.let { it.preferredSearchProviderId to it.searchProviderIds })
                    prepared?.takeIf { it.first === slot }?.second ?: nativeWindow[slot] else null
                // Match the adjacent song in parallel with a cold catalog lookup.
                // Do not delay this selection if only its own result is ready.
                if (auto && preloaded == null && !original.apple) matchFollowingApple(following)
                val initial = when {
                    preloaded != null -> listOf(preloaded, original).distinctBy { it.sourceKey }
                    original === slot.original && auto == slot.auto -> candidatesFor(slot)
                    else -> playbackSourceCandidates(original, auto)
                }
                val standby = reserve?.takeIf { it.slot === slot && it.primary === preloaded }
                if (standby == null) releaseReserve()
                val tryApple = playWhenReady && initial.firstOrNull()?.apple == true && reserveEnabled()
                if (tryApple && standby == null) {
                    // A direct tap can overtake lookahead. Start matching in parallel with Apple.
                    immediateReserve = scope.async { resolveReserve(original) }
                }
                DiagnosticsLogStore.record("queue", "mixed_candidates_ready", mapOf(
                    "selection" to selection, "index" to index, "preloaded" to (preloaded != null),
                    "provider" to initial.firstOrNull()?.musicSource?.providerId,
                    "elapsedMs" to (SystemClock.elapsedRealtime() - started)))
                val attemptedProviders = mutableSetOf<String>()
                val attemptedSources = mutableSetOf<String>()
                var backup: NativeTrack? = null
                for (phase in 0..2) {
                    if (!allowed()) return false
                    val candidates = when (phase) {
                        0 -> if (tryApple) initial.take(1) else initial
                        1 -> {
                            if (!tryApple) continue
                            backup = standby?.track ?: (standby?.lookup ?: immediateReserve)?.await()
                            listOfNotNull(backup) + initial.drop(1)
                        }
                        else -> playbackFallbackSourceCandidates(original, attemptedProviders)
                    }
                    for (candidate in candidates) {
                        if (!allowed()) return false
                        val provider = candidate.musicSource?.providerId ?: continue
                        if (!attemptedSources.add(candidate.sourceKey) || provider !in PipoGraph.repository.settings.value.searchProviderIds) continue
                        attemptedProviders.add(provider)
                        if (candidate.apple && !playWhenReady) {
                            if (original.apple) return false
                            continue
                        }
                        try {
                            val chosen = if (candidate === preloaded || candidate === backup) candidate
                                else resolve(candidate) ?: continue
                            if (!allowed()) return false
                            val staged = !chosen.apple && timeline?.current?.apple == true
                            val actual = if (chosen.apple) {
                                val adjacent = following?.takeIf { slots.getOrNull(index + 1) === it &&
                                    (mode != PlaybackQueueMode.SingleLoop || it.requestedNext) }
                                playApple(chosen, selection, userInitiated,
                                    if (resuming && chosen.id == original.id) parkedMs else 0L,
                                    knownApple(adjacent)) ?: continue
                            } else {
                                if (native.connect() == null) continue
                                if (!allowed()) return false
                                if (staged && !native.prepareFromApple(chosen)) {
                                    DiagnosticsLogStore.record("queue", "mixed_handoff_unconfirmed",
                                        mapOf("index" to index, "provider" to provider))
                                    continue
                                }
                                null
                            }
                            currentCoroutineContext().ensureActive()
                            if (!allowed()) return false
                            if (staged) {
                                val apple = AppleNowPlaying.active.value
                                if (apple != null && !apple.stopForNativeHandoff()) return false
                                if (!allowed()) return false
                            }
                            // A failed single-song request must leave the original order and cursor untouched.
                            if (chosen === backup) {
                                DiagnosticsLogStore.record("queue", "apple_reserve_used", mapOf(
                                    "selection" to selection, "index" to index, "provider" to provider,
                                    "cached" to (standby?.cached == true), "ready" to staged,
                                    "lookahead" to (standby != null), "elapsedMs" to (SystemClock.elapsedRealtime() - started)))
                            }
                            if (insert != null) slots.add(index, insert)
                            commit(index, chosen, actual, playWhenReady, staged)
                            committed = true
                            return true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            DiagnosticsLogStore.record("queue", "mixed_candidate_failed",
                                mapOf("provider" to provider, "type" to e.javaClass.simpleName))
                        }
                    }
                }
                return false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DiagnosticsLogStore.record("queue", "mixed_lookup_failed", mapOf("type" to e.javaClass.simpleName))
                return false
            } finally {
                immediateReserve?.cancel()
                if (selectingRevision == selection) {
                    selectingRevision = null
                    if (!committed) {
                        releaseWarmApple()
                        if (!starting && live && PlaybackSessionClock.isSelectionCurrent(selection)) prepareNext()
                    }
                }
                DiagnosticsLogStore.record("queue", "mixed_selection_finished", mapOf(
                    "selection" to selection, "index" to index, "committed" to committed,
                    "superseded" to !PlaybackSessionClock.isSelectionCurrent(selection),
                    "elapsedMs" to (SystemClock.elapsedRealtime() - started)))
            }
        }

        // Resolve the original recording first. If Apple was the original source,
        // reuse the same strict catalog matcher as a normal playback fallback.
        private suspend fun resolveReserve(original: NativeTrack): NativeTrack? {
            suspend fun playable(track: NativeTrack): NativeTrack? {
                if (track.musicSource?.providerId !in MusicProviders.nativeSearch) return null
                return try {
                    resolve(track)?.takeIf { it.streamUrl.isNotBlank() && !it.apple }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            }
            if (!original.apple) playable(original)?.let { return it }
            val alternatives = try {
                // An opportunistic preload must not force a full cloud library refresh.
                playbackFallbackSourceCandidates(original, setOf(MusicProviders.APPLE, CLOUD_SEARCH_SOURCE))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { return null }
            for (track in alternatives) playable(track)?.let { return it }
            return null
        }

        private fun reserveEnabled() = PipoGraph.repository.settings.value.searchProviderIds
            .any { it in MusicProviders.nativeSearch }

        private suspend fun prepareReserve(
            apple: AppleQueue?, from: Slot, standby: AppleReserve,
        ) {
            val started = SystemClock.elapsedRealtime()
            val next = standby.slot
            fun valid() = live && reserve === standby && prepared?.first === next &&
                prepared?.second === standby.primary && slots[cursor] === from && AppleNowPlaying.active.value === apple
            val track = standby.lookup.await()
            if (!valid()) return
            DiagnosticsLogStore.record("queue", "apple_reserve_resolved", mapOf(
                "index" to slots.indexOf(next), "provider" to track?.musicSource?.providerId,
                "resolved" to (track != null), "elapsedMs" to (SystemClock.elapsedRealtime() - started)))
            if (track == null) return
            standby.track = track
            if (apple != null) {
                // Apple is audible. ExoPlayer can prepare the actual fallback in paused state.
                prepareNativeHandoff(apple, from, next, track)
                return
            }
            // ExoPlayer is audible. Use its shared byte cache without putting the
            // backup into the live timeline or arming a splice ahead of Apple.
            while (valid()) {
                PlaybackPreparationGate.snapshots.first { it.canSeedNextTrack }
                if (!valid()) return
                val outcome = reserveWarmer.prewarm(track, NextTrackPrewarmPriority.FAR)
                if (!valid()) return
                standby.cached = outcome == NextTrackPrewarmOutcome.FULL || outcome == NextTrackPrewarmOutcome.SEEDED
                if (outcome != NextTrackPrewarmOutcome.YIELDED) {
                    DiagnosticsLogStore.record("queue", "apple_reserve_buffered", mapOf(
                        "index" to slots.indexOf(next), "provider" to track.musicSource?.providerId,
                        "outcome" to outcome.name, "elapsedMs" to (SystemClock.elapsedRealtime() - started)))
                    return
                }
                delay(750L)
            }
        }

        private suspend fun resolveAhead(slot: Slot): NativeTrack? {
            nativeWindow[slot]?.let { return it }
            for (attempt in 0..1) {
                try {
                    for (candidate in candidatesFor(slot)) {
                        resolve(candidate)?.let { return it }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    DiagnosticsLogStore.record("queue", "mixed_prepare_failed", mapOf(
                        "type" to e.javaClass.simpleName, "attempt" to attempt))
                }
                if (attempt == 0) delay(1_000L)
            }
            return null
        }

        private fun matchFollowingApple(slot: Slot?) {
            val settings = PipoGraph.repository.settings.value
            if (slot == null || !slot.auto || slot.original.apple || slot.matchedApple != null ||
                settings.preferredSearchProviderId != MusicProviders.APPLE ||
                MusicProviders.APPLE !in settings.searchProviderIds || matches.containsKey(slot)) return
            scope.launch {
                try { candidatesFor(slot) }
                catch (_: CancellationException) { /* Superseded by another selection. */ }
                catch (_: Exception) { /* Retry in the normal successor lookup. */ }
            }
        }

        private fun prepareNext() {
            if (!live) return
            preparing?.cancel()
            releaseWarmApple()
            releaseReserve()
            prepared = null
            nativeHandoff = null
            if (timeline?.appleUnavailable == true) return
            val frame = timeline ?: return
            val from = slots[cursor]
            val target = frame.target(1, automatic = true)
            val next = target?.let { slots.getOrNull(it) }?.takeUnless { it === from }
            val previous = frame.target(-1)?.let { slots.getOrNull(it) }
            retainLookups(next, previous)
            val apple = AppleNowPlaying.active.value
            val policy = PipoGraph.repository.settings.value.let { it.preferredSearchProviderId to it.searchProviderIds }
            if (policy != windowPolicy) nativeWindow.clear()
            windowPolicy = policy

            // Only expose a contiguous prefix to Media3. Never leave a native successor
            // beyond an Apple boundary, and don't evict a committed splice on an unrelated edit.
            val upcoming = if (target == null || next == null) emptyList() else {
                val count = if (apple != null || mode == PlaybackQueueMode.SingleLoop || target <= cursor) 1
                    else NATIVE_WINDOW_SIZE
                slots.subList(target, minOf(target + count, slots.size)).toList()
            }
            nativeWindow.keys.retainAll(upcoming.toSet())
            val retained = upcoming.takeWhile { nativeWindow.containsKey(it) }
            if (apple == null) native.prepareWindow(current.id, retained.map { nativeWindow.getValue(it) })
            fun valid() = live && slots[cursor] === from && AppleNowPlaying.active.value === apple &&
                next === timeline?.target(1, automatic = true)?.let { slots.getOrNull(it) }?.takeUnless { it === from }
            preparing = scope.launch {
                try {
                    yield() // Let commit finish before arming a transition on a short or resumed track.
                    if (!valid()) return@launch
                    if (previous != null && previous !== next && previous !== from && previous.auto &&
                        !previous.original.apple && previous.matchedApple == null && policy.first == MusicProviders.APPLE) {
                        launch {
                            try { candidatesFor(previous) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { /* Speculative lookup only. */ }
                        }
                    }
                    val clear = if (apple != null && knownApple(next) == null && next?.shown?.apple != true &&
                        (next?.auto != true || policy.first != MusicProviders.APPLE)) launch {
                        apple.remote.prepareFollowing(apple.snapshot.value.id, null)
                    } else null
                    val started = SystemClock.elapsedRealtime()
                    val chosen = next?.let { resolveAhead(it) }
                    currentCoroutineContext().ensureActive()
                    if (!valid()) return@launch
                    if (next != null && chosen != null) {
                        prepared = next to chosen
                        selectAhead(next, chosen)
                        // Resolve C while A plays, so starting B can replace the
                        // Apple queue with [B, C] without waiting at the boundary.
                        if (chosen.apple && mode != PlaybackQueueMode.SingleLoop && target != null) {
                            matchFollowingApple(slots.getOrNull(target + 1))
                        }
                        if (chosen.apple && reserveEnabled()) {
                            val standby = AppleReserve(next, chosen, scope.async { resolveReserve(next.original) })
                            reserve = standby
                            launch {
                                try {
                                    prepareReserve(apple, from, standby)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (e: Exception) {
                                    // A speculative download must not cancel Apple's primary handoff.
                                    DiagnosticsLogStore.record("queue", "apple_reserve_failed",
                                        mapOf("type" to e.javaClass.simpleName))
                                }
                            }
                        }
                    }
                    if (apple != null) {
                        val nextId = chosen?.takeIf { it.apple }?.musicSource?.mediaId
                        launch {
                            clear?.join()
                            if (!valid()) return@launch
                            if (clear == null || nextId != null) {
                                apple.remote.prepareFollowing(apple.snapshot.value.id, nextId)
                            }
                            // Autoplay can repopulate after the original write. Recheck when
                            // leaving the app as well as at the tail, before background delays.
                            var checked = false
                            var checkedInBackground = false
                            while (valid()) {
                                val sample = apple.snapshot.value.actual
                                val left = (sample.durationMs.takeIf { it > 0 } ?: from.shown.durationMs) - sample.positionNow()
                                val foreground = AppForeground.isForeground.value
                                if (foreground) checkedInBackground = false
                                if (left > 15_000L) checked = false
                                val tail = !checked && left in 1L..10_000L
                                if (sample.playing && sample.positionMs >= 0 && left > 0L &&
                                    (tail || !foreground && !checkedInBackground)) {
                                    if (tail) checked = true
                                    if (!foreground) checkedInBackground = true
                                    val verified = apple.remote.prepareFollowing(sample.id, nextId)
                                    if (!verified && nextId != null && valid() && !switching) {
                                        // Keep a selection controller ready, never pause or
                                        // prepare over the song that is still audible.
                                        apple.remote.connectOnly()
                                    }
                                }
                                waitForBackgroundChange(foreground,
                                    if (sample.playing) (left - 10_000L).coerceIn(500L, 3_000L) else 2_000L)
                            }
                        }
                        if (chosen != null && !chosen.apple && next != null) prepareNativeHandoff(apple, from, next, chosen)
                    } else if (chosen?.apple == true && next != null) {
                        nativeWindow.clear()
                        native.prepareWindow(current.id, emptyList())
                        prepareAppleHandoff(from, next, chosen)
                    } else if (chosen != null && next != null) {
                        val window = mutableListOf<NativeTrack>()
                        for (slot in upcoming) {
                            val track = if (slot === next) chosen else resolveAhead(slot) ?: break
                            currentCoroutineContext().ensureActive()
                            if (!valid() || track.apple) break
                            if (window.any { it.id == track.id } || track.id == current.id) break
                            nativeWindow[slot] = track
                            window.add(track)
                            selectAhead(slot, track)
                            if (window.size >= retained.size) native.prepareWindow(current.id, window.toList())
                            if (window.size == 1) {
                                val player = native.player
                                DiagnosticsLogStore.record("queue", "mixed_native_next", mapOf(
                                    "from" to current.musicSource?.providerId, "to" to track.musicSource?.providerId,
                                    "elapsedMs" to (SystemClock.elapsedRealtime() - started), "retained" to retained.isNotEmpty(),
                                    "remainingMs" to player?.let { it.duration - it.currentPosition }))
                            }
                        }
                        if (window.size < retained.size && valid()) native.prepareWindow(current.id, window)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    DiagnosticsLogStore.record("queue", "mixed_prepare_failed", mapOf("type" to e.javaClass.simpleName))
                }
            }
        }

        private fun selectAhead(slot: Slot, track: NativeTrack) {
            if (slot.shown.sourceKey == track.sourceKey) return
            slot.selected = track.copy(streamUrl = "", streamCacheKey = null)
            publish()
        }

        private suspend fun waitForBackgroundChange(foreground: Boolean, timeoutMs: Long) {
            withTimeoutOrNull(timeoutMs) { AppForeground.isForeground.first { it != foreground } }
        }

        private suspend fun prepareNativeHandoff(apple: AppleQueue, from: Slot, next: Slot, chosen: NativeTrack) {
            fun stillNext() = live && slots[cursor] === from && AppleNowPlaying.active.value === apple &&
                prepared?.first === next && (prepared?.second === chosen || reserve?.track === chosen)
            fun remaining(): Long {
                val track = apple.snapshot.value.actual
                if (!track.playing || track.positionMs < 0) return Long.MAX_VALUE
                return (track.durationMs.takeIf { it > 0 } ?: from.shown.durationMs) - track.positionNow()
            }
            var attempts = 0
            var triedEarly = false
            while (stillNext()) {
                val left = remaining()
                val foreground = AppForeground.isForeground.value
                // Stage once as the app leaves the foreground. Do not spend the two
                // normal tail attempts, arm advance, request focus or start playback here.
                val early = !foreground && !triedEarly && left != Long.MAX_VALUE && left > nativeLeadWindowMs
                if (left > nativeLeadWindowMs) attempts = 0
                if ((!early && left !in 1L..nativeLeadWindowMs) || changing || AppleNowPlaying.selecting ||
                    native.hasStaged(chosen) || attempts >= 2) {
                    waitForBackgroundChange(foreground,
                        if (left > nativeLeadWindowMs) (left - nativeLeadWindowMs).coerceIn(250L, 1_000L) else 450L)
                    continue
                }
                val token = apple.remote.sessionToken
                if (token == null) {
                    delay(450L)
                    continue
                }
                val started = SystemClock.elapsedRealtime()
                if (early) triedEarly = true else attempts++
                if (native.connect() == null || !stillNext() || changing || AppleNowPlaying.selecting ||
                    apple.remote.sessionToken != token) continue
                val currentLeft = remaining()
                if (currentLeft <= 0L || currentLeft == Long.MAX_VALUE || (!early && currentLeft > nativeLeadWindowMs)) continue
                val ready = native.prepareFromApple(chosen)
                currentCoroutineContext().ensureActive()
                if (!stillNext() || token != apple.remote.sessionToken) return
                val cost = SystemClock.elapsedRealtime() - started
                nativeLeadWindowMs = ((nativeLeadWindowMs + cost * 2 + 7_000L) / 2)
                    .coerceIn(NATIVE_STAGE_WINDOW_MS, 22_000L)
                if (ready) observeApplePosition(apple, apple.snapshot.value.actual)
                DiagnosticsLogStore.record("queue", "native_handoff_staged", mapOf(
                    "ready" to ready, "provider" to chosen.musicSource?.providerId, "reserve" to (reserve?.track === chosen),
                    "trigger" to if (early) "background" else "tail",
                    "armed" to (nativeHandoff != null), "remainingMs" to remaining(), "elapsedMs" to cost,
                    "selection" to PlaybackSessionClock.currentSelectionRevision(), "attempt" to attempts,
                    "index" to cursor, "nextIndex" to slots.indexOf(next)))
                delay(450L)
            }
        }

        private fun stagedSuccessor(apple: AppleQueue): Boolean {
            if (!live || switching || !current.apple || AppleNowPlaying.active.value !== apple) return false
            val index = timeline?.target(1, automatic = true) ?: return false
            val next = prepared?.takeIf { it.first === slots.getOrNull(index) }?.second ?: return false
            return !next.apple && native.hasStaged(next)
        }

        // A pause or a seek invalidates the old end time. Re-arm only from a fresh playing
        // sample for our current song, without reloading the buffered native item.
        fun observeApplePosition(apple: AppleQueue, sample: AppleTrack) {
            if (!sample.playing || sample.positionMs < 0 || sample.id != current.musicSource?.mediaId) return
            val left = (sample.durationMs.takeIf { it > 0 } ?: current.durationMs) - sample.positionNow()
            if (left !in 1L..NATIVE_STAGE_WINDOW_MS || !stagedSuccessor(apple)) {
                nativeHandoff = null
                return
            }
            val token = apple.remote.sessionToken ?: return
            val speed = sample.speed.takeIf { it > 0f } ?: 1f
            nativeHandoff = NativeHandoff(PlaybackSessionClock.currentSelectionRevision(), token,
                SystemClock.elapsedRealtime() + (left / speed).toLong())
        }

        fun hasNativeHandoff(apple: AppleQueue): Boolean {
            val handoff = nativeHandoff ?: return false
            return apple.remote.sessionToken == handoff.token &&
                PlaybackSessionClock.isSelectionCurrent(handoff.selection) &&
                SystemClock.elapsedRealtime() <= handoff.expectedEndMs + 1_500L && stagedSuccessor(apple)
        }

        /** Only confirmed trailing silence can hide Apple startup. Never budget from duration alone. */
        private fun appleLeadMs(track: NativeTrack, player: Player): Long {
            val durationMs = player.duration
            if (!PipoGraph.repository.settings.value.smartSeamlessPlayback || durationMs <= 0L) return 0L
            val clip = player.currentMediaItem?.clippingConfiguration ?: return 0L
            if (clip.startPositionMs != 0L || clip.endPositionMs != C.TIME_END_OF_SOURCE) return 0L
            val features = PipoGraph.audioFeaturesStore.get(track.id) ?: return 0L
            val drift = kotlin.math.abs(features.durationS * 1_000 - durationMs)
            if (features.trackId != AudioAnalysisIds.forTrack(track) || !drift.isFinite() || drift > 150 ||
                !features.tailSilenceS.isFinite() || features.tailSilenceS !in 0.0..features.durationS) return 0L
            val silence = (features.tailSilenceS * 1_000 - drift).toLong()
            val lastVocal = PipoGraph.trackStructureStore.vocals(track.id)?.lastVocalEndMs()
            val safeTail = minOf(silence, lastVocal?.let { durationMs - it } ?: silence)
            // Keep the same 150ms safety pad as normal Pipo transitions.
            return (safeTail - 150L).coerceIn(0L, 2_000L)
        }

        /** Only a confirmed failure can put the backup into the audible queue before the boundary. */
        private fun promoteReserve(next: Slot, primary: NativeTrack, reason: String, left: Long): Boolean {
            val standby = reserve?.takeIf { it.slot === next && it.primary === primary } ?: return false
            val track = standby.track ?: return false
            if (switching || track.musicSource?.providerId !in PipoGraph.repository.settings.value.searchProviderIds ||
                timeline?.target(1, automatic = true)?.let { slots.getOrNull(it) } !== next) return false
            prepared = next to track
            nativeWindow[next] = track
            selectAhead(next, track)
            if (track.id != current.id) native.prepareWindow(current.id, listOf(track))
            DiagnosticsLogStore.record("queue", "apple_reserve_queued", mapOf(
                "index" to slots.indexOf(next), "provider" to track.musicSource?.providerId,
                "reason" to reason, "cached" to standby.cached, "remainingMs" to left))
            releaseWarmApple()
            releaseReserve()
            return true
        }

        private suspend fun prepareAppleHandoff(from: Slot, next: Slot, chosen: NativeTrack) {
            val player = native.player ?: return
            val id = chosen.musicSource?.mediaId ?: return
            fun stillNext() = live && slots[cursor] === from && player.currentMediaItem?.mediaId == from.shown.id &&
                prepared?.first === next && prepared?.second?.sourceKey == chosen.sourceKey &&
                AppleNowPlaying.active.value == null && !AppleNowPlaying.selecting
            fun remaining() = (player.duration.takeIf { it > 0 } ?: from.shown.durationMs) - player.currentPosition
            var attempts = 0
            var failure: String? = null
            var selection = PlaybackSessionClock.currentSelectionRevision()
            while (stillNext()) {
                if (player.playbackState == Player.STATE_ENDED) return
                val left = remaining()
                if (!player.isPlaying || left !in 1L..appleLeadWindowMs || !PlaybackSessionClock.isSelectionCurrent(selection)) {
                    if (warmApple?.first === chosen) releaseWarmApple()
                    attempts = 0
                    failure = null
                    selection = PlaybackSessionClock.currentSelectionRevision()
                    delay(if (player.isPlaying) (left - appleLeadWindowMs).coerceIn(120L, 1_000L) else 500L)
                    continue
                }
                val failed = failure
                if (failed != null && promoteReserve(next, chosen, failed, left)) return
                if (failure == null && warmApple == null && attempts < 2) {
                    attempts++
                    val remote = AppleMusicRemote(context, scope)
                    try {
                        remote.start(watch = false)
                        if (!remote.state.installed || !remote.state.access) {
                            failure = "apple_unavailable"
                            continue
                        }
                        // Apple can start playback and take audio focus even on a paused prepare.
                        // Keep the controller warm, but select the song only at handoff.
                        val connected = remote.connectOnly()
                        currentCoroutineContext().ensureActive()
                        if (connected && stillNext() && player.isPlaying && remaining() in 1L..appleLeadWindowMs &&
                            PlaybackSessionClock.isSelectionCurrent(selection)) warmApple = chosen to remote
                        DiagnosticsLogStore.record("queue", "apple_handoff_connected", mapOf(
                            "selection" to selection, "targetId" to id, "attempt" to attempts,
                            "connected" to connected, "retained" to (warmApple?.second === remote),
                            "preparation" to "connect_only",
                            "remainingMs" to remaining(), "windowMs" to appleLeadWindowMs, "index" to cursor))
                        if (!connected && attempts >= 2 && !remote.supportsPlaybackById()) failure = "no_selection_control"
                    } finally {
                        if (warmApple?.second !== remote) remote.stop()
                    }
                    if (warmApple == null) delay(450L)
                    continue
                }
                val lead = appleLeadMs(from.shown, player)
                if (left <= lead && !switching && warmApple?.second?.state?.track?.playing != true &&
                    timeline?.target(1, automatic = true)?.let { slots.getOrNull(it) } === next) {
                    DiagnosticsLogStore.record("queue", "apple_silent_tail_advance", mapOf(
                        "selection" to selection, "index" to cursor, "remainingMs" to left, "leadMs" to lead))
                    ended()
                    return
                }
                delay((left - lead).coerceIn(35L, 350L))
            }
        }

        fun appleTransition(actual: AppleTrack): Boolean {
            if (!live || switching || !current.apple || !actual.playing) return false
            val index = timeline?.target(1, automatic = true) ?: return false
            val next = prepared?.takeIf { it.first === slots[index] }?.second ?: return false
            if (!next.apple || next.musicSource?.mediaId != actual.id) return false
            DiagnosticsLogStore.record("queue", "apple_successor_adopted", mapOf(
                "fromIndex" to cursor, "index" to index, "targetId" to actual.id, "positionMs" to actual.positionMs))
            commit(index, next, actual)
            return true
        }

        fun restoreAppleLookahead(projection: AppleQueue) {
            if (live && !switching && AppleNowPlaying.active.value === projection && current.apple) prepareNext()
        }

        private fun nativeTransition(id: String) {
            if (!live || changing || current.apple || current.id == id) return
            val index = timeline?.target(1, automatic = true)
            val next = index?.let { slots[it].shown }
            if (index != null && next != null && !next.apple && next.id == id) {
                commit(index, next.copy(streamUrl = ""), null)
            } else if (native.player?.currentMediaItem?.mediaId == id && native.player?.isPlaying == true) {
                // Another real playback owner took control, e.g. a DJ set or a room.
                detach()
            }
        }

        fun ended(afterFailure: Boolean = false) {
            if (!live || changing || movement?.isActive == true || AppleNowPlaying.selecting) return
            val index = timeline?.target(1, automatic = !afterFailure)
            if (index == null) {
                AppleNowPlaying.active.value?.remote?.pauseForHandoff()
                return
            }
            val selection = PlaybackSessionClock.currentSelectionRevision()
            DiagnosticsLogStore.record("queue", "mixed_advance", mapOf(
                "selection" to selection, "fromIndex" to cursor, "index" to index, "afterFailure" to afterFailure))
            movement = scope.launch {
                // A missing title may be skipped, but never run an unbounded retry loop around a playlist.
                var next: Int = index
                for (attempt in 0 until minOf(3, slots.size)) {
                    if (!live || !PlaybackSessionClock.isSelectionCurrent(selection)) return@launch
                    if (play(next, selection)) return@launch
                    if (mode == PlaybackQueueMode.SingleLoop || next == slots.lastIndex) break
                    next++
                }
                if (live && PlaybackSessionClock.isSelectionCurrent(selection))
                    AppleNowPlaying.active.value?.remote?.pauseForHandoff()
            }
        }

        fun select(id: String) {
            val index = slots.indexOfFirst { it.shown.id == id }
            if (index >= 0) move(index)
        }

        fun selectSlot(key: String) {
            val index = slots.indexOfFirst { it.shelfKey == key }
            if (index >= 0) move(index)
        }

        fun skip(step: Int) {
            val frame = timeline ?: return
            val base = pendingMove?.takeIf { PlaybackSessionClock.isSelectionCurrent(it.first) }
                ?.let { slots.indexOf(it.second) }?.takeIf { it >= 0 } ?: cursor
            val index = frame.target(step, from = base)
            DiagnosticsLogStore.record("queue", "mixed_skip", mapOf(
                "step" to step, "fromIndex" to cursor, "pendingIndex" to base, "index" to index,
                "switching" to switching))
            if (index != null) move(index)
        }

        private fun move(index: Int) {
            val target = slots.getOrNull(index) ?: return
            PlaybackSessionClock.noteManualSelection()
            val selection = PlaybackSessionClock.currentSelectionRevision()
            pendingMove = selection to target
            DiagnosticsLogStore.record("queue", "mixed_move", mapOf(
                "selection" to selection, "fromIndex" to cursor, "index" to index))
            movement?.cancel()
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    if (!live || !PlaybackSessionClock.isSelectionCurrent(selection)) return@launch
                    val fromId = current.id.takeIf { index != cursor }
                    if (play(index, selection, userInitiated = true)) ManualTrackChanges.report(fromId, current.id)
                } finally {
                    if (pendingMove?.first == selection) pendingMove = null
                }
            }
            movement = job
            job.start()
        }

        suspend fun skipAndConfirm(step: Int, selection: Long): Boolean {
            val index = timeline?.target(step) ?: return false
            return play(index, selection)
        }

        private fun edited() {
            publish()
            prepareNext()
            refill()
        }

        fun setMode(value: PlaybackQueueMode) {
            if (!live || mode == value) return
            extension?.cancel()
            mode = value
            if (mode == PlaybackQueueMode.ShufflePlay) slots.subList(cursor + 1, slots.size).shuffle()
            edited()
        }

        fun remove(ids: Set<String>): Boolean {
            if (!live || changing || ids.isEmpty() || current.id in ids ||
                ids.any { id -> slots.count { it.shown.id == id } != 1 }) return false
            val now = slots[cursor]
            val removedSlots = slots.filter { it.shown.id in ids }
            for (slot in removedSlots) {
                removed.add(TrackDedupe.songKey(slot.original))
                removed.add(TrackDedupe.songKey(slot.shown))
                runCatching { PipoGraph.recommendationFeedbackLog.recordRemoval(slot.original, null) }
            }
            slots.removeAll(removedSlots.toSet())
            cursor = slots.indexOf(now)
            edited()
            return true
        }

        private fun exclusions(): QueueContinuationExclusions {
            val tracks = slots.flatMap { listOf(it.original, it.shown) }
            return QueueContinuationExclusions(tracks.mapNotNull { it.neteaseId }.toSet(),
                tracks.mapTo(mutableSetOf()) { it.id }, tracks.mapTo(mutableSetOf()) { TrackDedupe.songKey(it) } + removed)
        }

        fun addRecommendations(candidates: List<NativeTrack>, avoided: Set<String> = emptySet()): Boolean {
            removed.addAll(avoided)
            val existing = exclusions()
            val enabled = PipoGraph.repository.settings.value.searchProviderIds
            val accepted = candidates.asSequence().filterNot(existing::excludes)
                .filter { it.musicSource?.providerId in enabled && it.studioPlayback == null }
                .filter { source?.acceptsResolved(it) != false && !PipoGraph.userTaste.dislikesArtist(it.artist) }
                .distinctBy { TrackDedupe.songKey(it) }.take(8).toList()
            return slots.addAll(accepted.map { Slot(it, auto = true) })
        }

        fun refill() {
            if (!live || extension?.isActive == true || mode != PlaybackQueueMode.AiRadio ||
                slots.lastIndex - cursor >= 5) return
            extension = scope.launch {
                while (live && mode == PlaybackQueueMode.AiRadio && slots.lastIndex - cursor < 5) {
                    val requested = source
                    try {
                        val excluded = exclusions()
                        val pending = requested?.pendingTracks().orEmpty().filterNot(excluded::excludes)
                        val candidates = pending.ifEmpty {
                            requested?.fetchMore(excluded) ?: PipoGraph.recommendEngine.fetchMore(
                                anchor = slots[cursor].original, excludeIds = excluded.neteaseIds, wantCount = 12,
                                excludeSongKeys = excluded.songKeys,
                            )
                        }
                        currentCoroutineContext().ensureActive()
                        if (!live || mode != PlaybackQueueMode.AiRadio) return@launch
                        if (requested !== source) continue
                        val oldTarget = timeline?.target(1, automatic = true)
                        if (addRecommendations(candidates)) {
                            publish()
                            if (oldTarget != timeline?.target(1, automatic = true)) prepareNext()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        DiagnosticsLogStore.record("queue", "mixed_continuation_failed", mapOf("type" to e.javaClass.simpleName))
                    }
                    if (slots.lastIndex - cursor < 5) delay(30_000)
                }
            }
        }

        suspend fun command(
            operation: String, args: JSONObject, tracks: List<NativeTrack>, selection: Long,
            continuation: ContinuousQueueSource?, preferSettings: Boolean, onApplied: (List<NativeTrack>) -> Unit,
        ): Boolean {
            if (!live || changing) return false
            val id = args.optString("track_id").takeIf { it.isNotBlank() }
            val anchor = args.optString("anchor_id").takeIf { it.isNotBlank() }
            val ids = args.optJSONArray("track_ids")?.let { a -> List(a.length()) { a.optString(it) } }.orEmpty()
            val now = slots[cursor]
            val after = if (anchor == null) now else slots.singleOrNull { it.shown.id == anchor } ?: return false
            when (operation) {
                "next", "previous" -> {
                    val target = timeline?.target(if (operation == "next") 1 else -1) ?: return false
                    return play(target, selection, playWhenReady = args.optBoolean("jump", true))
                }
                "set_mode" -> {
                    setMode(parseMode(args.optString("mode")) ?: return false)
                    return true
                }
                "remove" -> return ids.distinct().size == ids.size && remove(ids.toSet())
                "move" -> {
                    if (ids.isEmpty() || ids.distinct().size != ids.size) return false
                    val moving = ids.map { key -> slots.singleOrNull { it.shown.id == key } ?: return false }
                    if (after in moving || now in moving) return false
                    slots.removeAll(moving.toSet())
                    slots.addAll(slots.indexOf(after) + 1, moving)
                    cursor = slots.indexOf(now)
                    edited()
                    return true
                }
                "replace", "insert", "append" -> {
                    if (!eligible(tracks)) return false
                    if (operation == "insert") {
                        val requested = tracks.mapTo(mutableSetOf()) { it.id }
                        if (requested.size != tracks.size || now.shown.id in requested || after.shown.id in requested) return false
                        // Move existing copies instead of duplicating a song in the shelf and the AI queue.
                        slots.removeAll { it.shown.id in requested || it !== now && it !== after && it.original.id in requested }
                        cursor = slots.indexOf(now)
                    }
                    val incoming = tracks.map { track -> Slot(track, auto = preferSettings).also {
                        it.requestedNext = operation == "insert" && after === now
                    } }
                    if (operation == "replace") {
                        if (!args.optBoolean("preserve_current")) return false
                        extension?.cancel()
                        source = continuation
                        mode = initialMode(source)
                        slots.subList(cursor + 1, slots.size).clear()
                    }
                    val index = when (operation) {
                        "replace" -> cursor + 1
                        "append" -> slots.size
                        else -> slots.indexOf(after) + 1
                    }
                    slots.addAll(index, incoming)
                    cursor = slots.indexOf(now)
                    edited()
                    if (operation == "insert") DiagnosticsLogStore.record("queue", "mixed_insert", mapOf(
                        "index" to cursor, "insertIndex" to index, "count" to incoming.size,
                        "size" to slots.size, "jump" to args.optBoolean("jump", false)))
                    val applied = !args.optBoolean("jump", false) || play(index, selection)
                    if (applied) onApplied(incoming.map { it.shown })
                    return applied
                }
                "play", "pause", "seek" -> {
                    if (operation == "play" && id != null) {
                        val target = slots.singleOrNull { it.shown.id == id } ?: return false
                        val request = tracks.singleOrNull { it.id == id }
                        if (target !== now) return play(slots.indexOf(target), selection,
                            requested = request, preferOverride = request?.let { preferSettings })
                    }
                    val pos = args.optLong("position_ms", -1L)
                    if (timeline?.appleUnavailable == true) return when (operation) {
                        "play" -> play(cursor, selection)
                        "pause" -> true
                        else -> false
                    }
                    val remote = AppleNowPlaying.active.value?.remote
                    if (remote != null) return remote.controlAndConfirm(operation, emptyList(), pos, selection)
                    val player = native.player ?: return false
                    when (operation) {
                        "play" -> {
                            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
                            player.play()
                        }
                        "pause" -> player.pause()
                        "seek" -> if (pos in 0L..player.duration) player.seekTo(pos) else return false
                    }
                    return true
                }
                else -> return false
            }
        }

        fun snapshot(): JSONObject? {
            val frame = timeline ?: return null
            val apple = AppleNowPlaying.active.value?.snapshot?.value?.actual
            val player = native.player.takeUnless { frame.current.apple }
            val playing = apple?.playing ?: (player?.isPlaying == true)
            val ready = apple?.playing ?: (player?.playWhenReady == true)
            val transport = playing to ready
            if (lastTransport != null && lastTransport != transport) revision = PlaybackSessionClock.bump("mixed_transport")
            lastTransport = transport
            val status = if (apple != null) when (apple.playbackState) {
                android.media.session.PlaybackState.STATE_BUFFERING -> "buffering"
                android.media.session.PlaybackState.STATE_ERROR -> "error"
                else -> "ready"
            } else when (player?.playbackState) {
                Player.STATE_READY -> "ready"
                Player.STATE_BUFFERING -> "buffering"
                Player.STATE_ENDED -> "ended"
                else -> "idle"
            }
            return JSONObject()
                .put("queue", JSONArray().apply { frame.tracks.forEach { put(NativeTrackJson.encode(it, false)) } })
                .put("current_track", NativeTrackJson.encode(frame.current, false))
                .put("current_index", frame.index).put("media_id", frame.current.id)
                .put("platform", "pipo").put("current_platform", frame.current.musicSource?.providerId).put("queue_owner", "pipo")
                .put("mode", frame.agentMode).put("session_id", PlaybackSessionClock.sessionId)
                .put("can_next", frame.canNext).put("can_previous", frame.canPrevious)
                .put("isPlaying", playing).put("play_when_ready", ready)
                .put("position_ms", apple?.positionNow() ?: player?.currentPosition?.coerceAtLeast(0) ?: 0L)
                .put("duration_ms", apple?.durationMs ?: player?.duration?.takeIf { it > 0L } ?: frame.current.durationMs)
                .put("playback_state", status).put("is_loading", status == "buffering")
                .put("playback_speed", apple?.speed ?: player?.playbackParameters?.speed ?: 1f)
                .put("playback_error", if (apple == null) player?.playerError?.errorCodeName else null)
                .put("observed_at_ms", System.currentTimeMillis())
                .put("observation_source", when {
                    frame.appleUnavailable -> "pipo_queue_paused"
                    apple == null -> "live_media_controller"
                    else -> "apple_music_media_session"
                })
                .put("presentation", PlayerPresentationState.snapshot(frame.current.id)).put("revision", revision)
        }
    }
}
