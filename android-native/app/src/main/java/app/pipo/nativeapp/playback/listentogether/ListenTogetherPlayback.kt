package app.pipo.nativeapp.playback.listentogether

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import app.pipo.nativeapp.apple.MixedPlayback
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.MusicSourceRef
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.PipoLyricLine
import app.pipo.nativeapp.data.PipoLyricRole
import app.pipo.nativeapp.playback.PlaybackStreamLevels
import app.pipo.nativeapp.playback.splice.SpliceRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

@androidx.annotation.OptIn(UnstableApi::class)
internal class ListenTogetherPlayback(
    val player: Player,
    private val trackForItem: (MediaItem) -> NativeTrack,
    val switchSession: (Player) -> Unit,
) {
    data class Snapshot(val track: NativeTrack?, val queue: List<NativeTrack>, val playing: Boolean, val positionMs: Long)

    fun snapshot(): Snapshot {
        // During Apple playback Media3 can still hold the previous song or a paused lookahead.
        // Neither is the user's current selection for a new room.
        if (MixedPlayback.timeline?.current?.musicSource?.providerId == MusicProviders.APPLE) {
            return Snapshot(null, emptyList(), false, 0L)
        }
        val item = player.currentMediaItem
        val offset = if (item == null || SpliceRuntime.coordinator?.isSpliceItem(item) == true) 0L
            else item.clippingConfiguration.startPositionMs.coerceAtLeast(0L)
        val track = item?.let(trackForItem)?.takeIf { it.id.isNotBlank() && it.id.length <= 180 }?.let {
            if (it.durationMs <= 0L && player.duration > 0L) it.copy(durationMs = player.duration + offset) else it
        }
        val size = player.mediaItemCount
        val start = player.currentMediaItemIndex.coerceIn(0, (size - 180).coerceAtLeast(0))
        val queue = (start until minOf(start + 180, size)).map { trackForItem(player.getMediaItemAt(it)) }
            .filter { it.id.isNotBlank() && it.id.length <= 180 }.distinctBy(NativeTrack::id)
        return Snapshot(track, queue, player.playWhenReady, if (track != null) player.currentPosition.coerceAtLeast(0L) + offset else 0L)
    }

    suspend fun resolveRoomSource(track: NativeTrack): String? = withContext(Dispatchers.IO) {
        val standard = withTimeoutOrNull(8_000) {
            providerResult {
                PipoGraph.music.resolveAudio(track, "standard")?.takeIf { !it.isTrial &&
                    it.quality !in setOf("dolby", "jyeffect", "sky") }
            }
        }
        val current = track.streamUrl.takeIf {
            track.streamCacheKey?.endsWith(":trial") != true && !PlaybackStreamLevels.isDolby(track.streamCacheKey)
        }
        shareableMediaUrl(standard?.url) ?: shareableMediaUrl(current)
    }

    suspend fun lyrics(track: NativeTrack): List<PipoLyricLine> = withContext(Dispatchers.IO) {
        withTimeoutOrNull(4_000) { providerResult { PipoGraph.repository.lyricsForTrack(track) } }.orEmpty()
            .filter { it.startMs >= 0 && it.role == PipoLyricRole.Primary && it.text.isNotBlank() }
            .sortedBy { it.startMs }.take(1200)
    }

    private suspend fun <T> providerResult(block: suspend () -> T): T? = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }
}

internal fun JSONObject.toNativeRoomTrack(): NativeTrack? {
    val trackId = optString("id").takeIf { it.isNotBlank() && it.length <= 180 } ?: return null
    val qqId = trackId.takeIf { it.startsWith("qq:") }?.substringAfter(':')?.takeIf { it.isNotBlank() }
    val neteaseId = trackId.removePrefix("netease:").toLongOrNull()?.takeIf { it > 0 }
    val source = when {
        qqId != null -> MusicSourceRef(MusicProviders.QQ, qqId)
        neteaseId != null -> MusicSourceRef(MusicProviders.NETEASE, neteaseId.toString())
        else -> null
    }
    return NativeTrack(
        id = trackId, neteaseId = neteaseId, title = optString("title"), artist = optString("artist"),
        album = optString("album"), artworkUrl = optString("cover").takeIf { it.isNotBlank() }, streamUrl = "",
        durationMs = optLong("durationMs").coerceAtLeast(0), sourceRef = source,
    )
}
