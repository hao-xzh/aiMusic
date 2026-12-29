package app.pipo.nativeapp.apple

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.ContinuousQueueSource
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.OnlineLyricSupport
import app.pipo.nativeapp.data.PipoRepository
import app.pipo.nativeapp.playback.PlaybackSessionClock
import app.pipo.nativeapp.playback.PlayerUiState
import app.pipo.nativeapp.playback.listentogether.ListenTogetherHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Separate presentation keeps external tracks out of Media3 resolution, local history and DJ mixing. */
internal class ApplePlaybackPresentation(
    private val context: Context,
    private val scope: CoroutineScope,
    private val repository: PipoRepository,
    private val onActivate: () -> Unit,
) {
    var state by mutableStateOf<PlayerUiState?>(null)
        private set
    var positionMs by mutableLongStateOf(0L)
        private set
    var discontinuity by mutableLongStateOf(0L)
        private set
    private var sample: AppleTrack? = null
    private var clockStart: AppleTrack? = null
    val speed: Float get() = sample?.speed?.takeIf { it > 0f } ?: 1f
    private val remote get() = AppleNowPlaying.active.value?.remote
    private var manual: Job? = null
    private var lyrics: Job? = null
    private var lyricsFor: NativeTrack? = null

    init {
        scope.launch {
            AppleNowPlaying.active.collectLatest { queue ->
                if (queue == null) return@collectLatest
                try {
                    onActivate()
                    queue.snapshot.collect { present(it) }
                } finally {
                    lyrics?.cancel()
                    lyricsFor = null
                    // A disconnected session does not invalidate the last confirmed song or its lyrics.
                    positionMs = currentPosition()
                    sample = null
                    clockStart = null
                    state = if (queue.parked) state?.copy(
                        queue = emptyList(), isPlaying = false, isLoading = false, isLyricsLoading = false,
                    ) else null
                }
            }
        }
    }

    fun play(
        tracks: List<NativeTrack>, source: ContinuousQueueSource?, preferSettings: Boolean,
        nativeTimeline: MixedTimeline?,
        onReady: () -> Unit, onFailure: (String) -> Unit, onSettled: () -> Unit,
    ) {
        if (ListenTogetherHost.isActive) return onFailure("请先退出一起听，再切换播放队列")
        manual?.cancel()
        PlaybackSessionClock.noteManualSelection()
        val selection = PlaybackSessionClock.currentSelectionRevision()
        manual = scope.launch {
            try {
                if (!preferSettings && tracks.firstOrNull()?.musicSource?.providerId == MusicProviders.APPLE) {
                    val access = AppleMusicRemote(context, this)
                    try {
                        access.start(watch = false)
                        if (!access.state.installed) return@launch onFailure("请先安装并登录 Apple Music")
                        if (!access.state.access) {
                            access.requestAccess()
                            return@launch onFailure("开启 ${context.getString(app.pipo.nativeapp.R.string.app_name)} 的通知使用权后，请重新点歌")
                        }
                    } finally {
                        access.stop()
                    }
                }
                val ok = MixedPlayback.start(context, tracks, 0, source, preferSettings, selection, orderedRequest = false,
                    keepQueueForSingle = !preferSettings, nativeTimeline = nativeTimeline, userInitiated = true)
                if (!PlaybackSessionClock.isSelectionCurrent(selection) || ListenTogetherHost.isActive) return@launch
                if (ok) onReady() else onFailure("无法播放，请稍后重试")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (PlaybackSessionClock.isSelectionCurrent(selection)) onFailure("无法播放，请稍后重试")
            } finally {
                onSettled()
            }
        }
    }

    fun releaseToLocal() {
        manual?.cancel()
        MixedPlayback.detach()
    }

    fun currentPosition(): Long {
        // Both time labels must observe the same ticks as the progress bar. The session
        // sample itself is not Compose state; it supplies the precise time for lyric frames.
        val published = positionMs
        return sample?.positionNow() ?: published
    }

    fun refresh() {
        sample?.let { positionMs = it.positionNow() }
    }
    fun toggle() { remote?.toggle() }
    fun seek(target: Long) {
        if (sample?.canSeek != true) return
        discontinuity++
        remote?.seek(target)
    }

    private fun present(frame: AppleQueueState) {
        val track = frame.actual
        val previous = sample
        if (previous?.id != track.id || previous.title != track.title ||
            kotlin.math.abs(previous.positionNow() - track.positionMs) > 750L
        ) discontinuity++
        sample = track
        refresh()
        if (previous?.id != track.id) clockStart = track
        val start = clockStart
        if (start != null && track.playing && track.sampledAt - start.sampledAt >= 3_000L) {
            clockStart = null
            DiagnosticsLogStore.record("playback", "apple_progress", mapOf(
                "index" to frame.index, "elapsedMs" to (track.sampledAt - start.sampledAt),
                "initialMs" to start.positionMs, "reportedMs" to track.reportedPositionMs,
                "positionMs" to positionMs, "speed" to track.speed, "durationMs" to track.durationMs))
        }
        val known = frame.current
        val current = known.copy(
            title = track.title.ifBlank { known.title },
            artist = track.artist.ifBlank { known.artist },
            album = track.album.ifBlank { known.album },
            durationMs = track.durationMs.takeIf { it > 0L } ?: known.durationMs,
        )
        // Artwork callbacks do not invalidate a lyric request. Late album metadata does.
        val reference = current.copy(artworkUrl = null)
        val changed = reference != lyricsFor
        val prior = state
        val sameSong = prior?.currentTrackId == current.id
        val canMatch = current.musicSource?.let {
            it.providerId == MusicProviders.APPLE && it.mediaId == track.id && it.mediaId.isNotBlank()
        } == true
        state = PlayerUiState(
            queue = frame.tracks, currentIndex = frame.index,
            title = current.title, artist = current.artist, album = current.album,
            artworkUrl = frame.artworkUrl ?: known.artworkUrl?.takeIf(String::isNotBlank) ?: track.artwork,
            currentTrackId = current.id, durationMs = current.durationMs, isPlaying = track.playing,
            isReady = true, isLoading = track.status == "缓冲中", isAppleMusic = true,
            playbackMode = frame.mode,
            isLyricsLoading = if (changed) canMatch else prior?.isLyricsLoading == true,
            lyrics = if (sameSong) prior?.lyrics.orEmpty() else emptyList(),
        )
        if (!changed) return
        lyricsFor = reference
        lyrics?.cancel()
        if (!canMatch) return
        lyrics = scope.launch {
            var outcome = "empty"
            try {
                val lines = repository.lyricsForPlayback(MixedPlayback.appleLyricReference(reference)) { preview ->
                    if (lyricsFor === reference && preview.isNotEmpty() && state?.lyrics.isNullOrEmpty()) {
                        state = state?.copy(lyrics = preview)
                        outcome = "preview"
                    }
                }
                if (lyricsFor === reference && lines.isNotEmpty()) {
                    state = state?.copy(lyrics = lines)
                    outcome = "loaded"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                outcome = "failed"
            } finally {
                if (lyricsFor === reference) {
                    state = state?.copy(isLyricsLoading = false)
                    val displayed = state?.lyrics.orEmpty()
                    DiagnosticsLogStore.record("lyrics", "apple_lyrics_ready", mapOf(
                        "trackId" to current.id, "outcome" to outcome, "lineCount" to displayed.size,
                        "wordLineCount" to displayed.count { it.chars.isNotEmpty() },
                        "translatedLines" to displayed.count(OnlineLyricSupport::hasTranslation)))
                }
            }
        }
    }
}
