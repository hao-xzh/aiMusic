package app.pipo.nativeapp.apple

import android.content.ComponentName
import android.content.Context
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.playback.PipoPlaybackService
import app.pipo.nativeapp.playback.PlaybackPreparationGate
import app.pipo.nativeapp.playback.PlayerMediaFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Media3 only sees the native part of the timeline, never Apple IDs as playable URLs. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class MixedNativePlayer(
    private val context: Context,
    private val onTransition: (String) -> Unit,
    private val onEnd: () -> Unit,
) : Player.Listener {
    private data class ServiceTransition(val id: String?, val revision: Long)

    private class Handoff(val track: NativeTrack, val controller: MediaController, val afterRevision: Long) {
        fun matches(track: NativeTrack, controller: MediaController): Boolean =
            this.controller === controller && this.track.id == track.id && this.track.sourceKey == track.sourceKey

        fun acknowledged(transition: ServiceTransition): Boolean =
            transition.revision > afterRevision && transition.id == track.id
    }

    companion object {
        private val serviceTransition = MutableStateFlow(ServiceTransition(null, 0L))

        fun onServiceTransition(id: String?) {
            serviceTransition.value = ServiceTransition(id, serviceTransition.value.revision + 1L)
        }
    }

    private val media = PlayerMediaFactory(PipoGraph.audioFeaturesStore)
    var player: MediaController? = null
        private set
    private var editing = false
    private val handoff = MutableStateFlow<Handoff?>(null)
    private var handoffWaiters = 0
    val awaitingHandoff get() = handoffWaiters != 0

    suspend fun connect(): MediaController? {
        player?.let {
            if (it.isConnected) return it
            close()
        }
        val token = SessionToken(context, ComponentName(context, PipoPlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        try {
            val result = CompletableDeferred<MediaController?>()
            future.addListener({ result.complete(runCatching { future.get() }.getOrNull()) },
                ContextCompat.getMainExecutor(context))
            val controller = withTimeoutOrNull(8_000) { result.await() } ?: return null
            controller.addListener(this)
            player = controller
            return controller
        } finally {
            if (player == null) MediaController.releaseFuture(future)
        }
    }

    fun set(track: NativeTrack, play: Boolean, useQueued: Boolean = false, startMs: Long = 0L) {
        handoff.value = null
        val local = checkNotNull(player)
        editing = true
        try {
            local.shuffleModeEnabled = false
            local.repeatMode = Player.REPEAT_MODE_OFF
            val next = local.currentMediaItemIndex + 1
            if (useQueued && play && local.playerError == null && local.playbackState != Player.STATE_IDLE &&
                local.isCommandAvailable(Player.COMMAND_SEEK_TO_MEDIA_ITEM) &&
                next in 1 until local.mediaItemCount && local.getMediaItemAt(next).mediaId == track.id) {
                local.seekTo(next, 0L)
                if (!local.playWhenReady) local.play()
                return
            }
            local.playWhenReady = false
            local.setMediaItem(media.toMediaItem(track), startMs.coerceAtLeast(0L))
            local.prepare()
            if (play) local.play()
        } finally {
            editing = false
        }
    }

    fun hasStaged(track: NativeTrack): Boolean {
        val local = player ?: return false
        val staged = handoff.value ?: return false
        val service = PlaybackPreparationGate.snapshots.value
        return staged.matches(track, local) && staged.acknowledged(serviceTransition.value) &&
            service.playbackState == Player.STATE_READY && !service.playWhenReady &&
            local.isConnected && local.currentMediaItem?.mediaId == track.id && !local.playWhenReady &&
            local.currentPosition in 0L..250L && local.playerError == null && local.playbackState == Player.STATE_READY
    }

    suspend fun prepareFromApple(track: NativeTrack): Boolean {
        if (hasStaged(track)) return true
        val local = player?.takeIf { it.isConnected } ?: return false
        val staged = handoff.value?.takeIf {
            it.matches(track, local) && !local.playWhenReady && local.playerError == null &&
                local.playbackState != Player.STATE_ENDED && local.currentPosition in 0L..250L
        } ?: Handoff(track, local, serviceTransition.value.revision).also {
            set(track, play = false)
            handoff.value = it
        }

        // The controller can mask setMediaItem before the service applies it. Observe both
        // the service acknowledgement and the actual playback state as the item buffers.
        val controllerEvents = MutableStateFlow(0L)
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                controllerEvents.value += 1L
            }
        }
        local.addListener(listener)
        handoffWaiters += 1
        return try {
            val ready = withTimeoutOrNull(6_000L) {
                combine(handoff, serviceTransition, PlaybackPreparationGate.snapshots, controllerEvents) { _, _, _, _ ->
                    when {
                        handoff.value !== staged || !local.isConnected -> false
                        local.playerError != null || local.playbackState == Player.STATE_ENDED -> false
                        hasStaged(track) -> true
                        else -> null
                    }
                }.filterNotNull().first()
            }
            val retryNeeded = ready == null &&
                (!staged.acknowledged(serviceTransition.value) || local.playbackState == Player.STATE_IDLE)
            if (handoff.value === staged && (ready == false || retryNeeded)) {
                handoff.value = null
            }
            ready == true && hasStaged(track)
        } finally {
            handoffWaiters -= 1
            if (player === local) local.removeListener(listener)
        }
    }

    fun prepareWindow(id: String, tracks: List<NativeTrack>) {
        val local = player?.takeIf { it.isConnected } ?: return
        if (local.currentMediaItem?.mediaId != id ||
            !local.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS)) return
        // Pipo keeps the history. Avoid growing a second playlist each time the logical queue wraps.
        if (local.currentMediaItemIndex > 1) local.removeMediaItems(0, local.currentMediaItemIndex - 1)
        val from = local.currentMediaItemIndex + 1
        val end = local.mediaItemCount
        if (from !in 1..end) return
        // Media IDs survive both URL renewal and replacement with a rendered splice.
        var prefix = 0
        while (prefix < minOf(tracks.size, end - from) &&
            local.getMediaItemAt(from + prefix).mediaId == tracks[prefix].id) {
            prefix += 1
        }
        val start = from + prefix
        if (start == end && prefix == tracks.size) return
        val suffix = tracks.drop(prefix).map { media.toMediaItem(it) }
        when {
            suffix.isEmpty() -> local.removeMediaItems(start, end)
            start == end -> local.addMediaItems(suffix)
            else -> local.replaceMediaItems(start, end, suffix)
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (editing || mediaItem == null) return
        onTransition(mediaItem.mediaId)
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (!editing && playbackState == Player.STATE_ENDED && player?.playWhenReady == true) onEnd()
    }

    fun close() {
        handoff.value = null
        player?.removeListener(this)
        player?.release()
        player = null
    }
}
