package app.pipo.nativeapp.apple

import android.app.Notification
import android.content.Context
import android.media.session.MediaSession
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.playback.PipoPlaybackService
import app.pipo.nativeapp.runtime.AppForeground
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** The confirmed queue owns the card even when Android rebinds the notification listener. */
internal object ApplePlaybackNotification {
    const val ID = 1003

    data class Card(
        val owner: AppleQueue, val notification: Notification, val playing: Boolean, val session: AppleMediaCard,
    )

    private val current = MutableStateFlow<Card?>(null)
    val card = current.asStateFlow()

    fun attach(context: Context, queue: AppleQueue, scope: CoroutineScope) {
        scope.launch {
            combine(card, AppForeground.isForeground) { active, foreground ->
                foreground && active?.owner === queue && active.playing
            }.distinctUntilChanged().collect { canStartService ->
                if (canStartService) PipoPlaybackService.startForAppleCard(context)
            }
        }
        scope.launch {
            var mediaCard: AppleMediaCard? = null
            try {
                val session = AppleMediaCard(context, object : MediaSession.Callback() {
                    private val live get() = AppleNowPlaying.active.value?.takeIf { it === queue }
                    override fun onPlay() { live?.remote?.setPlaying(true) }
                    override fun onPause() { live?.remote?.setPlaying(false) }
                    override fun onSkipToNext() { live?.skip(1) }
                    override fun onSkipToPrevious() { live?.skip(-1) }
                    override fun onSeekTo(pos: Long) { live?.remote?.seek(pos) }
                })
                mediaCard = session
                queue.snapshot.collect { state ->
                    if (AppleNowPlaying.active.value !== queue) return@collect
                    val song = state.current
                    val actual = state.actual
                    val notification = session.update(actual.copy(
                        title = actual.title.ifBlank { song.title },
                        artist = actual.artist.ifBlank { song.artist },
                        album = actual.album.ifBlank { song.album },
                        durationMs = actual.durationMs.takeIf { it > 0L } ?: song.durationMs,
                    ), state.artwork, state.canPrevious, state.canNext)
                    if (notification != null) current.value = Card(queue, notification, actual.playing, session)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                DiagnosticsLogStore.record("apple", "media_card_failed", mapOf("type" to e.javaClass.simpleName))
            } finally {
                if (current.value?.owner === queue) current.value = null
                mediaCard?.release()
            }
        }
    }
}
