package app.pipo.nativeapp.playback

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** A confirmed manual track change reports the media ID of the track left behind. */
internal object ManualTrackChanges {
    private val changes = MutableSharedFlow<String>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<String> = changes.asSharedFlow()

    fun report(fromId: String?, toId: String?) {
        if (fromId.isNullOrBlank() || toId.isNullOrBlank() || fromId == toId) return
        changes.tryEmit(fromId)
    }
}
