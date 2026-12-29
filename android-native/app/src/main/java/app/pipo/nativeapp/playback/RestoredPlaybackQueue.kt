package app.pipo.nativeapp.playback

import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.playback.listentogether.ListenTogetherHost

/** Keeps unresolved rows in the saved queue while Media3 holds only playable items. */
@UnstableApi
internal class RestoredPlaybackQueue(
    originalQueue: List<NativeTrack>,
    val startIndex: Int,
    firstTrack: NativeTrack,
    val selectionRevision: Long,
    val player: Player,
    private val readTrack: (MediaItem) -> NativeTrack,
) {
    private val token = SystemClock.elapsedRealtimeNanos()
    private val tracks = originalQueue.toMutableList().apply { this[startIndex] = firstTrack }
    private val loadedIndices = mutableListOf(startIndex)
    private var matchedTimeline: Timeline? = null
    private var timelineMatches = false
    private var cachedTimeline: Timeline? = null
    private var cachedSnapshot: List<NativeTrack>? = null

    fun firstItem(item: MediaItem): MediaItem {
        val extras = Bundle(item.mediaMetadata.extras ?: Bundle()).apply { putLong(EXTRA_RESTORE_TOKEN, token) }
        return item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(extras).build()).build()
    }

    fun wasInstalled(): Boolean = player.mediaItemCount == 1 &&
        player.getMediaItemAt(0).mediaMetadata.extras?.getLong(EXTRA_RESTORE_TOKEN) == token

    fun trackAt(index: Int): NativeTrack = tracks[index]

    fun originalTracks(): List<NativeTrack> = tracks.toList()

    fun remainingIndices(): List<Int> =
        (startIndex + 1 until tracks.size).toList() + (0 until startIndex).toList().reversed()

    fun install() {
        active = this
    }

    fun clear() {
        if (active === this) active = null
    }

    fun isCurrent(): Boolean {
        if (active !== this || ListenTogetherHost.isActive ||
            !PlaybackSessionClock.isSelectionCurrent(selectionRevision)) return false
        // Continuation may append its own items to the tail. Preserve them after the restored queue.
        val timeline = player.currentTimeline
        if (matchedTimeline === timeline) return timelineMatches
        timelineMatches = player.mediaItemCount >= loadedIndices.size && loadedIndices.withIndex().all { (index, originalIndex) ->
            player.getMediaItemAt(index).mediaId == tracks[originalIndex].id
        }
        matchedTimeline = timeline
        return timelineMatches
    }

    fun addBatch(batch: List<Pair<Int, NativeTrack>>, toMediaItem: (NativeTrack) -> MediaItem) {
        val additions = batch.sortedBy { it.first }.groupBy { (index, _) ->
            loadedIndices.count { it < index }
        }
        // Insert from the end so the next insertion keeps its original anchor index.
        for ((insertion, entries) in additions.entries.toList().asReversed()) {
            if (!isCurrent()) return
            val items = entries.map { (_, track) -> toMediaItem(track) }
            val indices = entries.map { (index, track) ->
                tracks[index] = track
                index
            }
            loadedIndices.addAll(insertion, indices)
            matchedTimeline = null
            cachedTimeline = null
            cachedSnapshot = null
            player.addMediaItems(insertion, items)
        }
    }

    private fun snapshot(): Pair<List<NativeTrack>, Int>? {
        if (!isCurrent()) return null
        val liveIndex = player.currentMediaItemIndex
        if (liveIndex !in 0 until player.mediaItemCount) return null
        val timeline = player.currentTimeline
        val queue = cachedSnapshot?.takeIf { cachedTimeline === timeline } ?: buildList {
            addAll(tracks)
            for (index in loadedIndices.size until player.mediaItemCount) add(readTrack(player.getMediaItemAt(index)))
        }.also {
            cachedTimeline = timeline
            cachedSnapshot = it
        }
        val index = loadedIndices.getOrNull(liveIndex) ?: (tracks.size + liveIndex - loadedIndices.size)
        return queue to index
    }

    private fun save(force: Boolean): Boolean {
        val (queue, index) = snapshot() ?: return false
        val store = PipoGraph.lastPlayback
        if (force) store.save(queue, index, player.currentPosition)
        else store.saveThrottled(queue, index, player.currentPosition)
        return true
    }

    companion object {
        private const val EXTRA_RESTORE_TOKEN = "app.pipo.nativeapp.restore_token"
        private var active: RestoredPlaybackQueue? = null

        fun savedMode(): PlaybackQueueMode? = active?.takeIf { it.isCurrent() }?.let {
            val name = PipoGraph.lastPlayback.savedPlaybackMode()
            PlaybackQueueMode.entries.firstOrNull { mode -> mode.name == name }
        }

        fun saveIfCurrent(force: Boolean = false): Boolean = active?.save(force) == true

        // A mixed handoff must keep rows that the service has not resolved into Media3 yet.
        fun currentForHandoff(): Pair<List<NativeTrack>, Int>? = active?.snapshot()
        fun finishHandoff() { active?.clear() }
    }
}
