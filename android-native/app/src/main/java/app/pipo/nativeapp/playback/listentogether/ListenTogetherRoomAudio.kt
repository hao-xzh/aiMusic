package app.pipo.nativeapp.playback.listentogether

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoLyricChar
import app.pipo.nativeapp.data.PipoLyricLine
import app.pipo.nativeapp.data.PipoLyricRole
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlin.math.abs

internal data class ListenTogetherRoomState(
    val revision: Long?,
    val track: NativeTrack?,
    val queue: List<NativeTrack>,
    val lyrics: List<PipoLyricLine>,
    val playing: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val mediaPositionMs: Long,
    val mediaAbsolutePositionMs: Long,
    val mediaOriginAtMs: Long,
    val mediaPath: String,
    val mediaEpoch: String,
    val status: String,
    val guestJoined: Boolean,
    val hostNeeds: List<String>,
    val receivedAt: Long,
    val transportMs: Long,
) {
    val shouldAdvance: Boolean get() = playing && status == "ready" && mediaPath.isNotEmpty()
    private fun elapsedMs(now: Long): Long = if (shouldAdvance) (now - receivedAt).coerceAtLeast(0) + transportMs else 0L
    fun songPosition(now: Long = SystemClock.elapsedRealtime()): Long =
        (positionMs + elapsedMs(now)).let { if (durationMs > 0L) it.coerceAtMost(durationMs) else it }
    fun mediaPosition(now: Long = SystemClock.elapsedRealtime()): Long = mediaPositionMs + elapsedMs(now)

    companion object {
        fun parse(value: JSONObject, at: Long, transportMs: Long, previous: ListenTogetherRoomState? = null): ListenTogetherRoomState {
            val queue = if (value.has("queue")) value.optJSONArray("queue").mapObjects { it.toNativeRoomTrack() }
                else previous?.queue.orEmpty()
            val track = if (value.has("track")) value.optJSONObject("track")?.toNativeRoomTrack() else previous?.track
            val lyrics = if (value.has("lyrics")) parseLyrics(value.optJSONArray("lyrics")) else previous?.lyrics.orEmpty()
            val needs = value.optJSONArray("hostNeeds")
            return ListenTogetherRoomState(
                revision = value.optLong("revision", -1).takeIf { it >= 0 },
                track = track, queue = queue, lyrics = lyrics, playing = value.optBoolean("playing"),
                positionMs = value.optLong("positionMs").coerceAtLeast(0),
                durationMs = value.optLong("durationMs", track?.durationMs ?: 0L).coerceAtLeast(0),
                mediaPositionMs = value.optLong("mediaPositionMs").coerceAtLeast(0),
                mediaAbsolutePositionMs = value.optLong("mediaAbsolutePositionMs", C.TIME_UNSET),
                mediaOriginAtMs = value.optLong("mediaOriginAtMs", C.TIME_UNSET),
                mediaPath = value.optString("mediaPath").takeUnless { it == "null" }.orEmpty(),
                mediaEpoch = value.optString("mediaEpoch"), status = value.optString("status", "idle"),
                guestJoined = value.optBoolean("guestJoined"),
                hostNeeds = if (needs == null) emptyList() else (0 until needs.length())
                    .mapNotNull { needs.optString(it).takeIf { id -> id.isNotBlank() && id.length <= 180 } },
                receivedAt = at, transportMs = transportMs.coerceIn(0L, 1_000L),
            )
        }

        private fun parseLyrics(raw: JSONArray?): List<PipoLyricLine> {
            val sourceLyrics = raw.mapObjects { it }.sortedBy { it.optLong("ms") }
            return sourceLyrics.mapIndexedNotNull { index, row ->
                val start = row.optLong("ms", -1L).takeIf { it >= 0 } ?: return@mapIndexedNotNull null
                val text = row.optString("text").takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
                val words = row.optJSONArray("words").mapObjects { word ->
                    val ms = word.optLong("ms", -1L)
                    val end = word.optLong("endMs", -1L)
                    val token = word.optString("text")
                    if (ms < 0 || end <= ms || token.isEmpty()) null else PipoLyricChar(ms, end - ms, token)
                }
                val next = row.optLong("endMs").takeIf { it > start }
                    ?: sourceLyrics.getOrNull(index + 1)?.optLong("ms") ?: start + 4_000L
                val duration = (maxOf(next, words.maxOfOrNull { it.startMs + it.durationMs } ?: start) - start).coerceAtLeast(1L)
                val translation = row.optString("translation").takeIf { it.isNotBlank() }?.let {
                    PipoLyricLine(start, duration, it, role = PipoLyricRole.Translation)
                }
                PipoLyricLine(start, duration, text, words, companionLines = listOfNotNull(translation))
            }
        }

        private fun <T> JSONArray?.mapObjects(map: (JSONObject) -> T?): List<T> =
            if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it)?.let(map) }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class ListenTogetherRoomAudio(
    context: Context,
    private val api: ListenTogetherApi,
    private val roomId: String,
    token: String,
    private val command: (String, Long?) -> Unit,
) {
    private val dataSource = ResolvingDataSource.Factory(OkHttpDataSource.Factory(ListenTogetherApi.mediaClient)) { spec ->
        val url = spec.uri.toString().toHttpUrlOrNull()
        if (url == null || !api.isRoomMedia(roomId, url)) throw IOException("Invalid room media origin")
        spec.withAdditionalHeaders(mapOf("Authorization" to "Bearer $token"))
    }
    private val audio = ExoPlayer.Builder(context)
        .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource))
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .build()
    private var snapshot: ListenTogetherRoomState? = null
    private var loadedPath: String? = null
    private var loadedEpoch: String? = null
    private val playbackWindow = Timeline.Window()
    private var awaitingPlaylist = false
    private var loadedTrack: NativeTrack? = null
    private var reloadAt: Long? = null

    val player: Player = object : ForwardingPlayer(audio) {
        override fun play() = command("play", null)
        override fun pause() = command("pause", null)
        override fun setPlayWhenReady(playWhenReady: Boolean) = command(if (playWhenReady) "play" else "pause", null)
        override fun stop() = command("pause", null)
        override fun seekTo(positionMs: Long) = command("seek", positionMs)
        override fun seekTo(mediaItemIndex: Int, positionMs: Long) = command("seek", positionMs)
        override fun seekToDefaultPosition() = command("seek", 0L)
        override fun seekToDefaultPosition(mediaItemIndex: Int) = command("seek", 0L)
        override fun seekToNext() = command("next", null)
        override fun seekToNextMediaItem() = command("next", null)
        override fun seekToPrevious() = command("previous", null)
        override fun seekToPreviousMediaItem() = command("previous", null)
        override fun seekBack() = command("seek", (currentPosition - seekBackIncrement).coerceAtLeast(0))
        override fun seekForward() = command("seek", currentPosition + seekForwardIncrement)
        override fun getCurrentPosition(): Long = snapshot?.songPosition() ?: 0L
        override fun getContentPosition(): Long = currentPosition
        override fun getDuration(): Long = snapshot?.durationMs?.takeIf { it > 0L } ?: C.TIME_UNSET
        override fun getContentDuration(): Long = duration
        override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)
        override fun getAvailableCommands(): Player.Commands = Player.Commands.Builder()
            .addAll(super.getAvailableCommands())
            .remove(Player.COMMAND_CHANGE_MEDIA_ITEMS)
            .remove(Player.COMMAND_SET_MEDIA_ITEM)
            .remove(Player.COMMAND_SET_REPEAT_MODE)
            .remove(Player.COMMAND_SET_SHUFFLE_MODE)
            .remove(Player.COMMAND_SET_SPEED_AND_PITCH)
            .add(Player.COMMAND_SEEK_TO_NEXT).add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS).add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
            .build()
    }

    init {
        audio.addListener(object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (!awaitingPlaylist || reason != Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE) return
                val state = snapshot ?: return
                val index = audio.currentMediaItemIndex
                if (state.mediaEpoch != loadedEpoch || index !in 0 until timeline.windowCount) return
                if (timeline.getWindow(index, playbackWindow).isPlaceholder) return
                awaitingPlaylist = false
                val target = positionInLoadedWindow(state, SystemClock.elapsedRealtime())
                if (abs(audio.currentPosition - target) > 200L) audio.seekTo(target)
                audio.playWhenReady = state.shouldAdvance
            }

            override fun onPlayerError(error: PlaybackException) {
                reloadAt = SystemClock.elapsedRealtime() + 1_500
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY) {
                    command("pause", null)
                }
            }
        })
    }

    fun sync(state: ListenTogetherRoomState, forceSeek: Boolean) {
        snapshot = state
        val url = api.roomMediaUrl(roomId, state.mediaPath)
        if (url == null || state.track == null) {
            awaitingPlaylist = false
            audio.pause()
            if (audio.mediaItemCount != 0 && state.track == null) {
                audio.clearMediaItems()
                loadedPath = null
                loadedEpoch = null
                loadedTrack = null
                reloadAt = null
            }
            return
        }
        val now = SystemClock.elapsedRealtime()
        val newMedia = loadedPath != state.mediaPath || loadedEpoch != state.mediaEpoch
        val retry = reloadAt?.let { now >= it } == true
        val target = if (newMedia || retry) state.mediaPosition(now) else positionInLoadedWindow(state, now)
        if (newMedia || retry) {
            audio.pause()
            loadedPath = state.mediaPath
            loadedEpoch = state.mediaEpoch
            loadedTrack = state.track
            reloadAt = null
            awaitingPlaylist = state.mediaOriginAtMs > 0 && state.mediaPath.endsWith(".m3u8")
            val media = item(url.toString(), state.track)
            if (awaitingPlaylist) audio.setMediaItem(media) else audio.setMediaItem(media, target)
            audio.prepare()
        } else if (state.track != loadedTrack && audio.mediaItemCount > 0) {
            audio.replaceMediaItem(0, item(url.toString(), state.track))
            loadedTrack = state.track
        }
        if (!newMedia && !retry && state.status == "ready" && audio.playbackState == Player.STATE_READY && audio.isCurrentMediaItemSeekable &&
            (forceSeek || abs(audio.currentPosition - target) > if (state.playing) 850L else 180L)
        ) {
            audio.seekTo(target)
        }
        audio.playWhenReady = state.shouldAdvance && !awaitingPlaylist
    }

    private fun positionInLoadedWindow(state: ListenTogetherRoomState, now: Long): Long {
        val position = state.mediaPosition(now)
        val timeline = audio.currentTimeline
        val index = audio.currentMediaItemIndex
        if (state.mediaAbsolutePositionMs == C.TIME_UNSET || state.mediaOriginAtMs <= 0 ||
            index !in 0 until timeline.windowCount) return position
        val window = timeline.getWindow(index, playbackWindow)
        if (window.isPlaceholder || window.windowStartTimeMs == C.TIME_UNSET) return position
        // Room polling and HLS refresh can see different starts of the same sliding window.
        val loadedWindowStart = window.windowStartTimeMs - state.mediaOriginAtMs
        val elapsed = position - state.mediaPositionMs
        return (state.mediaAbsolutePositionMs + elapsed - loadedWindowStart).coerceAtLeast(0L)
    }

    private fun item(url: String, track: NativeTrack): MediaItem = MediaItem.Builder()
        .setMediaId("together-v2:$roomId")
        .setUri(url)
        .apply { if (Uri.parse(url).lastPathSegment?.endsWith(".m3u8", true) == true) setMimeType(MimeTypes.APPLICATION_M3U8) }
        .setMediaMetadata(MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist)
            .setAlbumTitle(track.album).setArtworkUri(track.artworkUrl?.let(Uri::parse)).build())
        .build()

    fun suspendPlayback() {
        awaitingPlaylist = false
        audio.pause()
    }

    fun release() {
        audio.pause()
        audio.release()
    }
}
