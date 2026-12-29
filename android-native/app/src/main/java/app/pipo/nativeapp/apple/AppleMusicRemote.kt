package app.pipo.nativeapp.apple

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController as Media3Controller
import androidx.media3.session.SessionToken
import app.pipo.nativeapp.BuildConfig
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.playback.PlaybackSessionClock
import app.pipo.nativeapp.playback.PlayerPresentationState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal data class AppleTarget(val value: String, val byId: Boolean)

private val songNumber = Regex("[1-9][0-9]{0,18}")
private val appleLink = Regex("""(?i)https?://(?:music|itunes)\.apple\.com/[^\s<>"，。]+""")

internal fun parseAppleTarget(raw: String): AppleTarget? {
    val text = raw.trim()
    if (text.isEmpty() || text.length > 4096) return null
    if (text.matches(songNumber)) return AppleTarget(text, true)
    val link = appleLink.find(text)?.value
    if (link == null) {
        // Never submit a broken share URL, album ID or pasted multi-line text as a song search.
        if (text.length > 160 || text.all(Char::isDigit) || text.contains("://") ||
            text.contains("apple.com", ignoreCase = true) || text.any(Char::isISOControl)) return null
        return AppleTarget(text, false)
    }
    val uri = Uri.parse(link)
    val path = uri.pathSegments
    val id = when {
        "song" in path -> path.lastOrNull()
        "album" in path -> uri.getQueryParameter("i")
        else -> null
    }
    return id?.takeIf { it.matches(songNumber) }?.let { AppleTarget(it, true) }
}

internal data class AppleRemoteState(
    val installed: Boolean = false,
    val access: Boolean = false,
    val track: AppleTrack? = null,
    val busy: Boolean = false,
    val message: String = "",
)

internal data class AppleTrack(
    val title: String, val artist: String, val id: String, val album: String, val artwork: String?,
    val sampledAt: Long, val speed: Float, val playbackState: Int,
    val positionMs: Long, val reportedPositionMs: Long, val durationMs: Long, val playing: Boolean, val status: String,
    val canToggle: Boolean, val canSeek: Boolean,
    val playbackUpdatedAt: Long = 0L,
) {
    val loading get() = playbackState == PlaybackState.STATE_BUFFERING || playbackState == PlaybackState.STATE_CONNECTING

    fun positionNow(): Long {
        if (!playing || positionMs < 0) return positionMs.coerceAtLeast(0L)
        val advanced = ((SystemClock.elapsedRealtime() - sampledAt).coerceAtLeast(0L) * speed).toLong()
        return (positionMs + advanced).coerceAtMost(durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE)
    }
}

private const val APPLE = "com.apple.android.music"
private val applePlaybackService = ComponentName(APPLE, "$APPLE.player.MediaPlaybackService")

private fun MediaController.snapshot(
    previous: AppleTrack? = null,
    observedPlayback: PlaybackState? = playbackState,
): AppleTrack? {
    val playback = observedPlayback ?: return null
    val data = metadata
    fun field(key: String) = data?.getText(key)?.toString().orEmpty()
    fun supports(action: Long) = playback.actions and action != 0L
    val playing = playback.state == PlaybackState.STATE_PLAYING
    val status = when (playback.state) {
        PlaybackState.STATE_PLAYING -> "正在播放"
        PlaybackState.STATE_PAUSED -> "已暂停"
        PlaybackState.STATE_STOPPED -> "已停止"
        PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> "缓冲中"
        PlaybackState.STATE_ERROR -> "播放出错"
        else -> "等待播放"
    }
    val duration = (data?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L).coerceAtLeast(0L)
    val id = field(MediaMetadata.METADATA_KEY_MEDIA_ID)
    val now = SystemClock.elapsedRealtime()
    val speed = playback.playbackSpeed.takeIf { it.isFinite() && it > 0f } ?: if (playing) 1f else 0f
    // Some sessions omit the anchor timestamp. Re-reading the same sample must not
    // reset the clock every second. A real seek, song change or pause always wins.
    val position = when {
        !playing || playback.position < 0 -> playback.position
        playback.lastPositionUpdateTime in 1L..now ->
            playback.position + ((now - playback.lastPositionUpdateTime) * speed).toLong()
        previous?.playing == true && id.isNotBlank() && id == previous.id &&
            previous.reportedPositionMs == playback.position -> previous.positionNow()
        else -> playback.position
    }
    return AppleTrack(
        title = field(MediaMetadata.METADATA_KEY_TITLE).ifBlank { field(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) },
        artist = field(MediaMetadata.METADATA_KEY_ARTIST).ifBlank { field(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) },
        id = id,
        album = field(MediaMetadata.METADATA_KEY_ALBUM),
        artwork = sequenceOf(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, MediaMetadata.METADATA_KEY_ART_URI,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI).map(::field).firstOrNull { it.startsWith("https://") || it.startsWith("content://") },
        sampledAt = now, speed = speed, playbackState = playback.state, reportedPositionMs = playback.position,
        positionMs = when {
            playback.position < 0 -> -1L
            duration > 0 -> position.coerceAtMost(duration)
            else -> position
        },
        durationMs = duration, playing = playing, status = status,
        canToggle = supports(PlaybackState.ACTION_PLAY_PAUSE) ||
            supports(if (playing) PlaybackState.ACTION_PAUSE else PlaybackState.ACTION_PLAY),
        canSeek = duration > 0 && supports(PlaybackState.ACTION_SEEK_TO),
        playbackUpdatedAt = playback.lastPositionUpdateTime,
    )
}

internal class AppleMusicRemote(private val context: Context, private val scope: CoroutineScope) {
    constructor(activity: ComponentActivity) : this(activity, activity.lifecycleScope)

    private val listener = ComponentName(context, "app.pipo.nativeapp.apple.AppleSessionAccess")
    private val sessions = context.getSystemService(MediaSessionManager::class.java)
    private var active: MediaController? = null
    private var warmController: Media3Controller? = null
    private var warmControllerToken: MediaSession.Token? = null
    private var verifiedItem: VerifiedItem? = null
    private data class VerifiedItem(val token: MediaSession.Token, val id: String, val queueId: Long, val until: Long)
    private var lastManualControlMs = -1L
    fun recentlyControlled(): Boolean = lastManualControlMs >= 0L &&
        SystemClock.elapsedRealtime() - lastManualControlMs < 2_000L
    private var releaseWarmController: (() -> Unit)? = null
    val sessionToken get() = active?.sessionToken
    private var ticker: Job? = null
    private var command: Job? = null
    private var observing = false
    val events = MutableStateFlow(AppleRemoteState())
    var state: AppleRemoteState
        get() = events.value
        private set(value) { events.value = value }

    private val changes = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        if (observing) bind(list.orEmpty())
    }

    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = refresh()
        override fun onMetadataChanged(metadata: MediaMetadata?) = refresh()
        // The new item's metadata can arrive while the old queue ID is still visible.
        override fun onQueueChanged(queue: MutableList<MediaSession.QueueItem>?) = refresh()
        override fun onSessionDestroyed() { if (observing) reconnect() }
    }

    private fun bind(list: List<MediaController>) {
        val retained = active?.sessionToken
        val selected = list.firstOrNull { it.packageName == APPLE && it.sessionToken == retained }
            ?: list.firstOrNull { it.packageName == APPLE }
        if (selected?.sessionToken != active?.sessionToken) {
            verifiedItem = null
            active?.unregisterCallback(callback)
            active = selected
            selected?.registerCallback(callback)
            state = state.copy(track = selected?.confirmedSnapshot())
        } else {
            refresh()
        }
    }

    fun embeddedArtwork(id: String): android.graphics.Bitmap? {
        val data = active?.metadata ?: return null
        if (data.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) != id) return null
        return data.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: data.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: data.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
    }

    private fun refresh() {
        val session = active
        val track = session?.confirmedSnapshot(state.track)
        if (track != null || session?.playbackState == null) state = state.copy(track = track)
    }

    private fun hasAccess(): Boolean = if (Build.VERSION.SDK_INT >= 27) {
        context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(listener)
    } else {
        context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
    }

    private fun reconnect() {
        try {
            bind(sessions.getActiveSessions(listener))
        } catch (_: SecurityException) {
            stop()
            state = state.copy(access = false, message = "无法访问媒体会话，请检查通知使用权。")
        }
    }

    fun start(watch: Boolean = true) {
        check(BuildConfig.THREE_CHANNELS)
        val installed = context.packageManager.getLaunchIntentForPackage(APPLE) != null
        val access = hasAccess()
        state = AppleRemoteState(installed, access)
        if (!installed || !access) return
        try {
            sessions.addOnActiveSessionsChangedListener(changes, listener)
            observing = true
        } catch (_: SecurityException) {
            state = state.copy(access = false, message = "通知使用权尚未生效，请重新授权。")
            return
        }
        reconnect()
        if (!observing || !watch) return
        ticker = scope.launch {
            while (true) {
                val sample = state.track
                val remaining = if (sample?.playing == true && sample.durationMs > 0L && sample.positionMs >= 0L)
                    sample.durationMs - sample.positionNow() else Long.MAX_VALUE
                delay(if (remaining in 1L..3_500L) remaining.coerceIn(60L, 120L) else 1_000L)
                if (!hasAccess()) {
                    stop()
                    state = state.copy(access = false)
                    return@launch
                }
                // Session callbacks may arrive out of order or stop after a buffering transition.
                if (active == null) reconnect() else refresh()
            }
        }
    }

    fun stop() {
        ticker?.cancel()
        command?.cancel()
        if (observing) {
            observing = false
            runCatching { sessions.removeOnActiveSessionsChangedListener(changes) }
        }
        runCatching { active?.unregisterCallback(callback) }
        active = null
        releaseWarmController?.invoke()
        releaseWarmController = null
        warmController = null
        warmControllerToken = null
        verifiedItem = null
        state = state.copy(track = null, busy = false)
    }

    fun requestAccess() {
        val detail = if (Build.VERSION.SDK_INT >= 30) {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, listener.flattenToString())
        } else null
        fun launch(intent: Intent) {
            if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
        if (detail != null && runCatching { launch(detail) }.isSuccess) return
        runCatching { launch(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            .onFailure { state = state.copy(message = "请在系统设置中搜索“通知使用权”，选择 ${context.getString(app.pipo.nativeapp.R.string.app_name)}。") }
    }

    fun openMusic() {
        val launch = context.packageManager.getLaunchIntentForPackage(APPLE)
        if (launch == null || runCatching { context.startActivity(launch) }.isFailure)
            state = state.copy(message = "无法打开 Apple Music，请检查应用是否已安装并启用。")
    }

    private fun control(send: MediaController.TransportControls.() -> Unit) {
        val controller = active ?: return
        if (!matchesProjection(controller)) return
        PlaybackSessionClock.noteManualSelection()
        lastManualControlMs = SystemClock.elapsedRealtime()
        latestTrackCommand++
        command?.cancel()
        state = state.copy(busy = false, message = "")
        try {
            controller.transportControls.send()
        } catch (_: RuntimeException) {
            state = state.copy(message = "当前控制指令不可用，请检查 Apple Music 的播放状态。")
        }
    }

    fun toggle() = control {
        if (state.track?.playing == true) pause() else play()
    }

    private fun matchesProjection(controller: MediaController): Boolean {
        val queue = AppleNowPlaying.active.value?.takeIf { it.remote === this } ?: return true
        return controller.snapshot()?.id == queue.snapshot.value.id
    }

    fun pauseForHandoff() {
        val session = active ?: return
        if (!matchesProjection(session)) return
        when (session.playbackState?.state) {
            PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING ->
                runCatching { session.transportControls.pause() }
        }
    }

    fun recheckTrack(): AppleTrack? {
        if (!observing) return null
        reconnect()
        return state.track
    }

    fun pauseUnexpected(id: String, includeLoading: Boolean = false): Boolean {
        val session = active ?: return false
        val now = session.snapshot() ?: return false
        if (id.isBlank() || now.id != id || !(now.playing || includeLoading && now.loading)) return false
        return runCatching { session.transportControls.pause() }.isSuccess
    }

    private fun ownedSession(token: MediaSession.Token): MediaController? =
        active?.takeIf { observing && state.access && it.sessionToken == token }

    private fun MediaController.confirmedSnapshot(
        previous: AppleTrack? = null, serviceId: String? = null, checkQueue: Boolean = false,
    ): AppleTrack? {
        val playback = playbackState ?: return null
        val track = snapshot(previous, playback) ?: return null
        val queueId = playback.activeQueueItemId
        if (queueId != MediaSession.QueueItem.UNKNOWN_ID.toLong() &&
            (checkQueue || previous == null || previous.id != track.id || previous.playbackUpdatedAt != playback.lastPositionUpdateTime)) {
            val queueMediaId = queue?.firstOrNull { it.queueId == queueId }?.description?.mediaId
            if (!queueMediaId.isNullOrBlank() && queueMediaId != track.id && serviceId != track.id &&
                verifiedItem?.let { it.token == sessionToken && it.id == track.id && it.queueId == queueId &&
                    SystemClock.elapsedRealtime() <= it.until } != true) return null
        }
        val latest = playbackState ?: return null
        // Some clients project the position to "now" on each binder read. Require
        // the same player state and a continuous clock, not identical timestamps.
        val delta = latest.lastPositionUpdateTime - playback.lastPositionUpdateTime
        val advancing = track.playing && delta in 1L..300L && playback.position >= 0L &&
            latest.position >= 0L && kotlin.math.abs(latest.position - playback.position -
                (delta * track.speed).toLong()) <= 150L
        return track.takeIf { latest.state == playback.state && latest.activeQueueItemId == queueId &&
            (delta == 0L || advancing) &&
            metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID).orEmpty() == track.id }
    }

    /** Reconcile conflicting queue metadata against a separate, read-only service connection. */
    suspend fun reconcileTrack(token: MediaSession.Token, selection: Long): AppleTrack? {
        fun valid() = PlaybackSessionClock.isSelectionCurrent(selection) && ownedSession(token) != null &&
            !AppleNowPlaying.selecting && !MixedPlayback.switching
        if (!valid()) return null
        reconnect()
        val session = ownedSession(token) ?: return null
        if (!valid()) return null
        val direct = session.confirmedSnapshot(state.track, checkQueue = true)
        val actual = direct ?: withApplePlayer(null, fresh = true) read@{ player ->
            if (!valid() || player == null || player.connectedToken?.packageName != APPLE ||
                !player.isCommandAvailable(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)) return@read null
            val id = player.currentMediaItem?.mediaId?.takeIf { it.matches(songNumber) } ?: return@read null
            val queueId = session.playbackState?.activeQueueItemId ?: return@read null
            val sample = session.confirmedSnapshot(serviceId = id)?.takeIf { it.id == id } ?: return@read null
            if (!valid() || session.playbackState?.activeQueueItemId != queueId) return@read null
            verifiedItem = VerifiedItem(token, id, queueId, SystemClock.elapsedRealtime() + 2_000L)
            sample
        }
        if (actual != null && valid()) {
            state = state.copy(track = actual)
            return actual
        }
        return null
    }

    suspend fun confirmTransition(id: String, token: MediaSession.Token, allowLate: Boolean = false): AppleTrack? {
        if (!id.matches(songNumber) || !observing) return null
        val selection = PlaybackSessionClock.currentSelectionRevision()
        reconnect()
        var previous: AppleTrack? = null
        repeat(5) {
            if (!PlaybackSessionClock.isSelectionCurrent(selection)) return null
            val session = ownedSession(token) ?: return null
            val track = session.confirmedSnapshot()?.takeIf {
                it.id == id && it.playing && it.reportedPositionMs >= 0L &&
                    (allowLate || it.reportedPositionMs <= 5_000L && it.positionNow() <= 5_000L)
            }
            val priorTrack = previous
            if (track != null && priorTrack != null &&
                (track.playbackUpdatedAt > 0L && track.sampledAt - track.playbackUpdatedAt in 0L..5_000L ||
                    track.reportedPositionMs > priorTrack.reportedPositionMs ||
                    allowLate && track.playbackUpdatedAt > 0L && track.positionNow() > priorTrack.positionMs &&
                        (track.durationMs == 0L || track.positionNow() < track.durationMs))) return track
            previous = track
            delay(100L)
        }
        return null
    }

    suspend fun pauseAndConfirmUnexpected(id: String, token: MediaSession.Token): Boolean {
        if (id.isBlank() || !observing) return false
        val selection = PlaybackSessionClock.currentSelectionRevision()
        val commandRevision = latestTrackCommand
        var attempts = 0
        var outcome = "session_changed"
        try {
            reconnect()
            repeat(2) {
                if (!PlaybackSessionClock.isSelectionCurrent(selection) || commandRevision != latestTrackCommand)
                    return false
                val session = ownedSession(token) ?: return false
                val track = session.confirmedSnapshot()
                if (track?.id != id) {
                    outcome = "item_changed"
                    return false
                }
                if (track.isPausedOrStopped) {
                    outcome = "confirmed"
                    return true
                }
                if (!(track.playing || track.loading)) {
                    outcome = "state_unavailable"
                    return false
                }
                val actions = session.playbackState?.actions ?: 0L
                if (actions and (PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE) == 0L) {
                    outcome = "unsupported"
                    return false
                }
                attempts++
                if (runCatching { session.transportControls.pause() }.isFailure) {
                    outcome = "rejected"
                    return false
                }
                repeat(3) {
                    delay(120L)
                    if (!PlaybackSessionClock.isSelectionCurrent(selection) || commandRevision != latestTrackCommand)
                        return false
                    val actual = ownedSession(token)?.confirmedSnapshot()
                    if (actual?.id != id) {
                        outcome = "item_or_session_changed"
                        return false
                    }
                    if (actual.isPausedOrStopped) {
                        outcome = "confirmed"
                        return true
                    }
                    if (actual.playbackUpdatedAt != track.playbackUpdatedAt || actual.playbackState != track.playbackState) {
                        outcome = "state_changed"
                        return false
                    }
                }
                outcome = "unconfirmed"
            }
            return false
        } catch (cancelled: CancellationException) {
            outcome = "cancelled"
            throw cancelled
        } finally {
            DiagnosticsLogStore.record("queue", "apple_unexpected_pause",
                mapOf("selection" to selection, "attempts" to attempts, "outcome" to outcome))
        }
    }

    private val AppleTrack.isPausedOrStopped get() =
        playbackState == PlaybackState.STATE_PAUSED || playbackState == PlaybackState.STATE_STOPPED

    fun setPlaying(playing: Boolean) = control { if (playing) play() else pause() }
    fun previous() { AppleNowPlaying.active.value?.skip(-1) }
    fun next() { AppleNowPlaying.active.value?.skip(1) }
    fun seek(ms: Long) = control { seekTo(ms.coerceIn(0, state.track?.durationMs ?: 0L)) }

    fun request(target: AppleTarget) {
        if (!observing || state.busy) return
        reconnect()
        if (!observing) return
        val before = state.track
        if (target.byId && before?.id == target.value && before.playing) {
            AppleNowPlaying.adopt(context, before)
            state = state.copy(message = "这首歌已在播放。")
            return
        }
        PlaybackSessionClock.noteManualSelection()
        state = state.copy(busy = true, message = "正在等待 Apple Music 确认…")
        val selection = PlaybackSessionClock.currentSelectionRevision()
        command = scope.launch {
            try {
                var confirmedId = false
                val result = AppleNowPlaying.selectingSong {
                    if (target.byId) {
                        confirmedId = playById(target.value, before, selection, userInitiated = true)
                        selectionMessage(target.value, confirmedId, selection)
                    } else playSearch(target.value, before)
                }
                val actual = state.track
                if (actual?.playing == true && PlaybackSessionClock.isSelectionCurrent(selection)) {
                    val matched = if (target.byId) confirmedId && actual.id == target.value
                        else before == null || actual.id != before.id || actual.title != before.title
                    if (matched) AppleNowPlaying.adopt(context, actual)
                }
                state = state.copy(message = result)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                state = state.copy(message = "未能发出点播请求，请在 Apple Music 播放一首歌后重试。")
            } finally {
                state = state.copy(busy = false)
            }
        }
    }

    private suspend fun playSearch(query: String, before: AppleTrack?): String {
        val session = active ?: return NEED_SESSION
        session.transportControls.playFromSearch(query, Bundle())
        val changed = awaitPlayback(8_000, session.sessionToken) {
            it.title.isNotBlank() && (before == null || it.id != before.id || it.title != before.title)
        }
        return if (changed) "Apple Music 已更新播放，请核对歌名和版本。"
        else "未确认关键词点播，请改用 Apple Music 单曲分享链接。"
    }

    // A one-item lookahead lets the decoder prepare Pipo's choice when queue editing is supported.
    // No Apple queue entries are copied into the recommendation or display model.
    suspend fun prepareFollowing(currentId: String, nextId: String?): Boolean {
        if (!currentId.matches(songNumber) || nextId?.matches(songNumber) == false) return false
        val projection = AppleNowPlaying.active.value?.takeIf { it.remote === this } ?: return false
        val token = sessionToken ?: return false
        val selection = PlaybackSessionClock.currentSelectionRevision()
        var attempts = 0
        var connection = "none"
        var edit = "none"
        var result = "cancelled"
        var currentMatches = false
        var nextMatches: Boolean? = null
        var beforeCount: Int? = null
        var afterCount: Int? = null
        fun ownsProjection() = AppleNowPlaying.active.value === projection && !projection.parked &&
            projection.snapshot.value.id == currentId && !AppleNowPlaying.selecting &&
            PlaybackSessionClock.isSelectionCurrent(selection) && sessionToken == token
        fun ownedCurrent(): MediaController? {
            val session = ownedSession(token)?.takeIf { ownsProjection() && it.confirmedSnapshot()?.id == currentId }
            currentMatches = session != null
            return session
        }
        fun readQueue(before: FollowingQueue? = null): FollowingQueue? {
            val actual = ownedCurrent()?.readFollowing(currentId)
            if (actual != null && before != null && actual.currentQueueId != before.currentQueueId) {
                currentMatches = false
                nextMatches = null
                return null
            }
            afterCount = actual?.ids?.size
            nextMatches = actual?.let { if (nextId == null) it.ids.isEmpty() else it.ids.firstOrNull() == nextId }
            return actual
        }
        fun confirmation(actual: FollowingQueue?, unchanged: Boolean = false): String? {
            if (actual == null || nextMatches != true || !ownsProjection() || !hasAccess()) return null
            val outcome = if (unchanged) "already_confirmed" else "confirmed"
            return if (actual.ids.size > 1) "${outcome}_with_tail" else outcome
        }
        suspend fun awaitQueue(before: FollowingQueue): FollowingQueue? {
            var actual: FollowingQueue? = null
            for (wait in listOf(120L, 240L, 480L)) {
                delay(wait)
                actual = readQueue(before)
                if (!currentMatches || nextMatches == true) break
            }
            return actual
        }
        suspend fun applyQueue(before: FollowingQueue, target: MediaSession.Token?, expectedService: SessionToken?): String {
            connection = if (target == null) "playback_service" else "session_controller"
            return withApplePlayer(target, fresh = true) write@{ player ->
                var platform = readQueue(before) ?: return@write "queue_unverifiable"
                confirmation(platform, unchanged = true)?.let { return@write it }
                if (platform != before) return@write "queue_changed"
                if (player == null || player.connectedToken?.packageName != APPLE) return@write "no_controller"
                if (target == null && (expectedService == null || player.connectedToken != expectedService))
                    return@write "session_unverified"
                if (!player.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS)) return@write "unsupported"
                if (!before.sameTail(player.readFollowing(currentId))) return@write "timeline_unverified"
                if (!hasAccess() || readQueue(before) != before) return@write "ownership_lost"
                val existing = nextId?.let(before.ids::indexOf) ?: -1
                val removeCount = if (existing >= 0) existing else before.ids.size
                if (before.ids.take(removeCount).any { it.isBlank() || it in before.protectedIds })
                    return@write "queue_unverifiable"
                val end = before.start + before.ids.size
                attempts++
                when {
                    nextId == null -> {
                        edit = "clear"
                        player.removeMediaItems(before.start, end)
                    }
                    existing > 0 -> {
                        edit = "remove_before_existing"
                        player.removeMediaItems(before.start, before.start + existing)
                    }
                    before.ids.isEmpty() -> {
                        edit = "append"
                        player.addMediaItem(MediaItem.Builder().setMediaId(nextId).build())
                    }
                    else -> {
                        edit = "replace"
                        player.replaceMediaItems(before.start, end, listOf(MediaItem.Builder().setMediaId(nextId).build()))
                    }
                }

                // The writer's Media3 timeline may contain only optimistic changes.
                platform = awaitQueue(before) ?: return@write "queue_unverifiable"
                confirmation(platform)?.let { return@write it }
                // Apple may fill an empty queue with its own recommendations during
                // append. Only retry against a stable, independently verified suffix.
                val retryClear = edit == "clear" && platform == before
                val retryInsert = nextId != null && nextId !in platform.ids &&
                    (edit == "replace" && platform == before ||
                        edit == "append" && platform.start == before.start && platform.ids.isNotEmpty())
                if (!retryClear && !retryInsert) return@write "unconfirmed"
                withApplePlayer(target, fresh = true) retry@{ reader ->
                    val actual = readQueue(before) ?: return@retry "queue_unverifiable"
                    confirmation(actual)?.let { return@retry it }
                    if (reader == null || reader.connectedToken != player.connectedToken ||
                        !reader.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS) ||
                        actual != platform || !actual.sameTail(reader.readFollowing(currentId)) ||
                        !hasAccess() || readQueue(before) != actual) return@retry "unconfirmed"
                    attempts++
                    if (nextId == null) {
                        edit = "clear_then_replace"
                        reader.replaceMediaItems(actual.start, actual.start + actual.ids.size, emptyList())
                    } else {
                        edit += "_then_insert"
                        reader.addMediaItem(actual.start, MediaItem.Builder().setMediaId(nextId).build())
                    }
                    val updated = awaitQueue(before) ?: return@retry "queue_unverifiable"
                    confirmation(updated) ?: "unconfirmed"
                }
            }
        }
        try {
            if (!ownsProjection() || !hasAccess()) {
                result = "ownership_lost"
                return false
            }
            if (ownedCurrent() == null) {
                delay(120L)
                if (ownsProjection()) reconcileTrack(token, selection)
                if (ownedCurrent() == null) {
                    result = "current_unverified"
                    return false
                }
            }
            val before = readQueue()
            if (before == null) {
                result = "queue_unverifiable"
                return false
            }
            beforeCount = before.ids.size
            confirmation(before, unchanged = true)?.let {
                result = it
                return true
            }
            val expectedService = pinnedMedia3Token(token)
            result = if (expectedService == null) "session_unverified" else applyQueue(before, null, expectedService)
            if (attempts == 0 && nextMatches != true && ownedCurrent() != null)
                result = applyQueue(before, token, null)
            return result == "already_confirmed" || result == "already_confirmed_with_tail" ||
                result == "confirmed" || result == "confirmed_with_tail"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            result = "rejected"
            return false
        } finally {
            DiagnosticsLogStore.record("queue", "apple_lookahead", mapOf(
                "selection" to selection, "nextApple" to (nextId != null), "connection" to connection,
                "currentMatches" to currentMatches, "nextMatches" to nextMatches, "edit" to edit,
                "beforeCount" to beforeCount, "afterCount" to afterCount, "attempts" to attempts, "outcome" to result))
        }
    }

    private data class FollowingQueue(
        val start: Int, val ids: List<String>, val currentQueueId: Long? = null, val protectedIds: Set<String> = emptySet(),
    ) {
        fun sameTail(other: FollowingQueue?): Boolean = other != null && start == other.start && ids == other.ids
    }

    fun hasVerifiedNext(currentId: String, nextId: String, token: MediaSession.Token): Boolean = runCatching {
        val projection = AppleNowPlaying.active.value ?: return@runCatching false
        if (projection.remote !== this || projection.parked || projection.snapshot.value.id != currentId ||
            AppleNowPlaying.selecting || !hasAccess() || ownedSession(token) == null) return@runCatching false
        val session = sessions.getActiveSessions(listener).firstOrNull { it.packageName == APPLE && it.sessionToken == token }
            ?: return@runCatching false
        val player = warmController?.takeIf { it.isConnected && warmControllerToken == token }
        if (player?.shuffleModeEnabled == true || player?.repeatMode == Player.REPEAT_MODE_ONE) return@runCatching false
        session.readFollowing(currentId)?.ids?.firstOrNull() == nextId
    }.getOrDefault(false)

    private fun Media3Controller.readFollowing(id: String): FollowingQueue? {
        if (!isConnected || !isCommandAvailable(Player.COMMAND_GET_TIMELINE) ||
            !isCommandAvailable(Player.COMMAND_GET_CURRENT_MEDIA_ITEM) || currentMediaItem?.mediaId != id) return null
        val start = currentMediaItemIndex + 1
        val end = mediaItemCount
        if (start !in 1..end) return null
        return FollowingQueue(start, (start until end).map { getMediaItemAt(it).mediaId })
    }

    private fun MediaController.readFollowing(id: String): FollowingQueue? {
        val queueId = playbackState?.activeQueueItemId ?: return null
        if (queueId == MediaSession.QueueItem.UNKNOWN_ID.toLong() ||
            metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) != id) return null
        val items = queue ?: return null
        val index = items.indexOfFirst { it.queueId == queueId && it.description.mediaId == id }
        if (index < 0 || playbackState?.activeQueueItemId != queueId ||
            metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) != id) return null
        val start = index + 1
        return FollowingQueue(start, items.drop(start).map { it.description.mediaId.orEmpty() }, queueId,
            items.take(start).mapNotNull { it.description.mediaId }.toSet())
    }

    // A paused Apple service may not appear in Android's active sessions until it starts playing.
    // Keep the Media3 connection alive through the independent system playback confirmation.
    private suspend fun pinnedMedia3Token(token: MediaSession.Token): SessionToken? {
        val future = runCatching { SessionToken.createSessionToken(context, token) }
            .onFailure { recordConnectionFailure("session_token", it) }.getOrNull() ?: return null
        val connected = CompletableDeferred<SessionToken?>()
        try {
            future.addListener(
                { connected.complete(runCatching { future.get() }.getOrNull()) },
                ContextCompat.getMainExecutor(context),
            )
            val result = withTimeoutOrNull(1_500L) { connected.await() }
            if (result == null) recordConnectionFailure("session_token_unavailable", null)
            return result
        } finally {
            if (!future.isDone) future.cancel(false)
        }
    }

    private suspend fun <T> withApplePlayer(
        token: MediaSession.Token?,
        fresh: Boolean = false,
        block: suspend (Media3Controller?) -> T,
    ): T {
        fun warm() = warmController?.takeIf { !fresh && it.isConnected && warmControllerToken == token }
        warm()?.let { return block(it) }
        val target = if (token == null) SessionToken(context, applePlaybackService)
            else pinnedMedia3Token(token) ?: return block(null)
        warm()?.let { return block(it) }
        val future = runCatching {
            Media3Controller.Builder(context, target).buildAsync()
        }.onFailure { recordConnectionFailure("create", it) }.getOrNull() ?: return block(null)
        var retained = false
        try {
            val connected = CompletableDeferred<Media3Controller?>()
            future.addListener(
                { connected.complete(runCatching { future.get() }
                    .onFailure { if (!future.isCancelled) recordConnectionFailure("bind", it) }.getOrNull()) },
                ContextCompat.getMainExecutor(context),
            )
            val controller = withTimeoutOrNull(3_000L) { connected.await() }
            if (!connected.isCompleted) recordConnectionFailure("timeout", null)
            warm()?.let { return block(it) }
            if (!fresh && observing && controller?.isConnected == true) {
                releaseWarmController?.invoke()
                warmController = controller
                warmControllerToken = token
                releaseWarmController = { Media3Controller.releaseFuture(future) }
                retained = true
            }
            return block(controller)
        } finally {
            if (!retained) Media3Controller.releaseFuture(future)
        }
    }

    private fun recordConnectionFailure(phase: String, error: Throwable?) {
        DiagnosticsLogStore.record("queue", "apple_connection_failed", mapOf(
            "phase" to phase, "errorType" to (error?.cause ?: error)?.javaClass?.simpleName,
            "session" to (active != null), "selection" to PlaybackSessionClock.currentSelectionRevision()))
    }

    // The Android session can expose a transport-only controller even when Apple's
    // playback service accepts setMediaItem. Keep the session for independent readback.
    private suspend fun <T> withSelectionPlayer(
        token: MediaSession.Token?,
        block: suspend (Media3Controller?, String) -> T,
    ): T = withApplePlayer(null) { service ->
        if (service != null && service.canSelectSong()) {
            block(service, "playback_service")
        } else if (token != null && observing && state.access && (sessionToken == null || sessionToken == token)) {
            withApplePlayer(token) { controller ->
                block(controller, "session_controller")
            }
        } else {
            block(service, "playback_service")
        }
    }

    fun supportsPlaybackById(): Boolean = ((active?.playbackState?.actions ?: 0L) and
        PlaybackState.ACTION_PLAY_FROM_MEDIA_ID) != 0L

    suspend fun connectOnly(): Boolean {
        // Only retain a warm handoff if the connection actually supports selection.
        if (withSelectionPlayer(sessionToken) { player, _ -> player?.canSelectSong() == true }) return true
        if (sessionToken != null || !observing) return false
        return withBrowserSession { session ->
            withSelectionPlayer(session.sessionToken) { player, _ -> player?.canSelectSong() == true }
        }
    }

    // The platform browser can expose a session before it appears in getActiveSessions().
    // Hold the binding through confirmation, without launching an Activity or sending a PLAY key.
    private suspend fun withBrowserSession(play: suspend (MediaController) -> Boolean): Boolean {
        val connected = CompletableDeferred<Boolean>()
        val browser = MediaBrowser(context, applePlaybackService, object : MediaBrowser.ConnectionCallback() {
            override fun onConnected() { connected.complete(true) }
            override fun onConnectionFailed() { connected.complete(false) }
            override fun onConnectionSuspended() { connected.complete(false) }
        }, null)
        try {
            val session = try {
                browser.connect()
                val ready = withTimeoutOrNull(2_000L) { connected.await() }
                if (ready != true || !browser.isConnected) {
                    recordConnectionFailure(if (ready == null) "browser_timeout" else "browser_failed", null)
                    return false
                }
                MediaController(context, browser.sessionToken)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                recordConnectionFailure("browser_bind", e)
                return false
            }
            return session.packageName == APPLE && play(session)
        } finally {
            runCatching { browser.disconnect() }.onFailure { recordConnectionFailure("browser_disconnect", it) }
        }
    }

    private fun Media3Controller.canSelectSong(): Boolean =
        isConnected && connectedToken?.packageName == APPLE &&
            (isCommandAvailable(Player.COMMAND_SET_MEDIA_ITEM) || isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS)) &&
            isCommandAvailable(Player.COMMAND_PLAY_PAUSE)

    private fun AppleTrack?.atStartOf(id: String): Boolean =
        this != null && this.id == id && positionMs in 0L..1_500L && playbackState != PlaybackState.STATE_ERROR

    private fun selectionMessage(id: String, confirmed: Boolean, selection: Long): String {
        if (!PlaybackSessionClock.isSelectionCurrent(selection)) return "已保留新选择的歌曲。"
        if (confirmed) return "已确认播放 · $id"
        val track = state.track ?: return NEED_SESSION
        return when {
            track.id.isEmpty() -> "Apple Music 没有返回歌曲 ID，无法确认点播。"
            track.id == id -> "歌曲 ID 已匹配，尚未确认播放。"
            else -> "目标 ID 为 $id，当前返回 ${track.id}。请核对账号地区和歌曲版本。"
        }
    }

    private suspend fun playById(
        id: String, before: AppleTrack?, selection: Long, userInitiated: Boolean,
        nativeStandby: Boolean = false, nextId: String? = null,
    ): Boolean {
        val started = SystemClock.elapsedRealtime()
        fun elapsed() = SystemClock.elapsedRealtime() - started
        var issuedCommand: Long? = null
        fun current() = observing && state.access && PlaybackSessionClock.isSelectionCurrent(selection) &&
            (issuedCommand == null || issuedCommand == latestTrackCommand)
        val sessionBefore = active != null
        val originalToken = active?.sessionToken
        var commandedSession: MediaController? = null
        val warm = warmController?.isConnected == true
        var route = "unavailable"
        var selectionController = "none"
        var selectionStatus = "not_connected"
        var connectedMs: Long? = null
        var sentMs: Long? = null
        var confirmed = false
        var platformAttempted = false
        var browserSession: MediaController? = null
        var directIgnored = false
        var stoppedPrevious = false
        var serviceAttempted = false
        var serviceRevokeRequested = false
        var selectionItems = "none"

        fun matchesSession(session: MediaController): Boolean {
            val expected = commandedSession?.sessionToken ?: originalToken
            return session.packageName == APPLE &&
                (expected == null || expected == session.sessionToken) &&
                (active == null || active?.sessionToken == session.sessionToken)
        }

        fun markCommand(session: MediaController? = null) {
            if (issuedCommand == null) issuedCommand = ++latestTrackCommand
            commandedSession = session
        }

        fun setRequestedItems(player: Media3Controller) {
            val item = MediaItem.Builder().setMediaId(id).build()
            if (nextId != null && player.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS)) {
                val next = MediaItem.Builder().setMediaId(nextId).build()
                selectionItems = "pair_requested"
                if (runCatching { player.setMediaItems(listOf(item, next), 0, 0L) }.isSuccess) return
                selectionItems = "single_after_pair_rejected"
            } else selectionItems = "single_requested"
            player.setMediaItem(item)
        }

        suspend fun confirm(session: MediaController, timeout: Long): Boolean {
            var previous: AppleTrack? = null
            var idleSince: Long? = null
            return withTimeoutOrNull(timeout) {
                while (current() && matchesSession(session)) {
                    awaitSessionUpdate(100L) { it?.id == id && it.playing }
                    if (!current() || !matchesSession(session)) break
                    val sample = ownedSession(session.sessionToken)?.confirmedSnapshot()
                    // Only shorten a demonstrably idle handoff. Buffering or a real start
                    // gets the normal confirmation window, even with a cached backup.
                    if (nativeStandby && issuedCommand != null && sample != null &&
                        (sample.id == id || sample.id == before?.id)) {
                        if (sample.playbackState == PlaybackState.STATE_ERROR) return@withTimeoutOrNull false
                        if (sample.isPausedOrStopped) {
                            val since = idleSince ?: elapsed().also { idleSince = it }
                            if (elapsed() - since >= 900L) {
                                selectionStatus = "idle_with_reserve"
                                return@withTimeoutOrNull false
                            }
                        } else idleSince = null
                    } else idleSince = null
                    val actual = sample?.takeIf {
                        it.id == id && it.playing && it.reportedPositionMs >= 0L
                    }
                    val prior = previous
                    val commandAt = sentMs?.let { started + it }
                    if (actual != null && prior != null &&
                        (commandAt == null || actual.playbackUpdatedAt >= commandAt ||
                            actual.reportedPositionMs > prior.reportedPositionMs)) {
                        refresh()
                        return@withTimeoutOrNull true
                    }
                    previous = actual
                    delay(80L)
                }
                false
            } == true
        }

        suspend fun waitForTarget(timeout: Long, ready: (AppleTrack?) -> Boolean) {
            fun resumedPrevious(track: AppleTrack?) = !stoppedPrevious && before?.playing == false &&
                before.id.isNotBlank() && before.id != id && track?.id == before.id && track.playing &&
                originalToken != null && active?.sessionToken == originalToken
            withTimeoutOrNull(timeout) {
                while (current() && !ready(state.track)) {
                    awaitSessionUpdate(80L) { ready(it) || resumedPrevious(it) }
                    if (!current() || !resumedPrevious(state.track)) continue
                    // Playback state can precede metadata. Only pause a confirmed resumption
                    // of the same previously idle item on the exact session we commanded.
                    delay(60L)
                    refresh()
                    val actual = originalToken?.let(::ownedSession)?.confirmedSnapshot()
                    if (current() && actual != null && resumedPrevious(actual)) {
                        stoppedPrevious = pauseUnexpected(actual.id)
                    }
                }
            }
        }

        suspend fun sendById(session: MediaController): Boolean {
            if (!current() || !matchesSession(session) || platformAttempted) return false
            platformAttempted = true
            val actions = session.playbackState?.actions ?: 0L
            if (actions and PlaybackState.ACTION_PLAY_FROM_MEDIA_ID == 0L) {
                route = "platform_id_unsupported"
                return false
            }
            markCommand(session)
            route = if (session === browserSession) "browser_by_id" else "platform_by_id"
            sentMs = elapsed()
            if (runCatching { session.transportControls.playFromMediaId(id, Bundle()) }.isFailure) {
                route = "platform_id_rejected"
                return false
            }
            // Some clients accept the command but leave the previous song paused. Avoid
            // waiting the full playback timeout when there is still no sign of selection.
            waitForTarget(900L) { it?.id == id }
            if (!current() || !matchesSession(session)) return false
            val actual = session.confirmedSnapshot()
            if (actual != null && actual.id != id && actual.id == before?.id && actual.isPausedOrStopped) {
                directIgnored = true
                return false
            }
            if (actual.atStartOf(id) && actual?.playbackState == PlaybackState.STATE_PAUSED &&
                runCatching { session.transportControls.play() }.isFailure) return false
            return confirm(session, 4_000L)
        }

        suspend fun playFromSession(session: MediaController): Boolean {
            if (!matchesSession(session)) return false
            val actual = session.confirmedSnapshot()
            return if (actual?.id == id && (actual.playing || actual.loading)) {
                confirm(session, 2_000L)
            } else sendById(session)
        }

        suspend fun startById(): Boolean {
            val session = active ?: browserSession ?: warmControllerToken?.let { token ->
                runCatching { MediaController(context, token) }.getOrNull()
            }
            if (session == null || !matchesSession(session)) {
                route = "media3_session_unverified"
                return false
            }
            if (session.confirmedSnapshot()?.let { it.id == id && it.playing } == true) {
                route = "already_playing_id"
                return confirm(session, 2_000L)
            }
            return withSelectionPlayer(session.sessionToken) { player, connection ->
                selectionController = connection
                if (!current()) return@withSelectionPlayer false
                if (player == null || !player.canSelectSong()) {
                    selectionStatus = if (player == null) "no_controller" else "commands_unavailable"
                    route = selectionStatus
                    return@withSelectionPlayer false
                }
                if (!matchesSession(session)) {
                    route = "media3_session_unverified"
                    return@withSelectionPlayer false
                }
                connectedMs = elapsed()
                selectionStatus = "selectable"
                // Only a Pipo lookahead whose actual slot still matches may be used as a shortcut.
                if (before?.playing == true && AppleNowPlaying.active.value?.remote === this@AppleMusicRemote &&
                    player.isCommandAvailable(Player.COMMAND_GET_TIMELINE) &&
                    player.isCommandAvailable(Player.COMMAND_GET_CURRENT_MEDIA_ITEM) &&
                    player.isCommandAvailable(Player.COMMAND_SEEK_TO_MEDIA_ITEM) &&
                    session.readFollowing(before.id)?.ids == listOf(id) &&
                    player.currentMediaItem?.mediaId == before.id) {
                    val next = player.currentMediaItemIndex + 1
                    if (next in 1 until player.mediaItemCount && player.getMediaItemAt(next).mediaId == id) {
                        markCommand(session)
                        val seekAt = elapsed()
                        if (runCatching { player.seekTo(next, 0L) }.isSuccess) {
                            route = "verified_apple_next"
                            sentMs = seekAt
                            if (confirm(session, 1_000L)) return@withSelectionPlayer true
                            if (!current() || !matchesSession(session)) return@withSelectionPlayer false
                            if (state.track?.id == id) return@withSelectionPlayer confirm(session, 4_000L)
                        }
                    }
                }

                route = "media3_select"
                markCommand(session)
                val stageAt = elapsed()
                val sent = runCatching {
                    if (player.playWhenReady) player.pause()
                    setRequestedItems(player)
                }.isSuccess
                if (!sent) {
                    selectionStatus = "set_item_rejected"
                    return@withSelectionPlayer false
                }
                val canPrepare = player.isCommandAvailable(Player.COMMAND_PREPARE)
                if (canPrepare) runCatching { player.prepare() }
                selectionStatus = if (canPrepare) "prepare_requested" else "item_set"
                waitForTarget(1_500L) { track ->
                    track.atStartOf(id) || (active == null && session.confirmedSnapshot().atStartOf(id))
                }
                if (!current() || !matchesSession(session)) return@withSelectionPlayer false
                val staged = session.confirmedSnapshot()
                if (!staged.atStartOf(id)) {
                    if (staged?.id == id && (staged.playing || staged.loading)) {
                        selectionStatus = "target_pending"
                        sentMs = stageAt
                        return@withSelectionPlayer confirm(session, 4_000L)
                    }
                    selectionStatus = "target_not_staged"
                    return@withSelectionPlayer sendById(session)
                }
                selectionStatus = "target_staged"
                route = "prepared_by_id"
                sentMs = if (staged?.playing == true) stageAt else elapsed()
                if (staged?.playing != true && runCatching { session.transportControls.play() }.isFailure)
                    return@withSelectionPlayer false
                confirm(session, 5_000L)
            }
        }

        suspend fun startCold(): Boolean = withBrowserSession { session ->
            if (!current()) return@withBrowserSession false
            reconnect()
            if (!current() || !matchesSession(session)) return@withBrowserSession false
            browserSession = session
            if (startById()) return@withBrowserSession true
            if (current() && sentMs == null && !platformAttempted) playFromSession(session) else false
        }

        suspend fun startFromService(): Boolean = withApplePlayer(null) service@{ player ->
            if (!current() || active != null || player == null || !player.canSelectSong()) return@service false
            val token = player.connectedToken ?: return@service false
            withApplePlayer(null, fresh = true) reader@{ reader ->
                if (!current() || active != null || reader == null || reader.connectedToken != token ||
                    !reader.isCommandAvailable(Player.COMMAND_GET_CURRENT_MEDIA_ITEM) ||
                    !reader.isCommandAvailable(Player.COMMAND_PLAY_PAUSE)) return@reader false
                connectedMs = elapsed()
                route = "media3_service_select"
                selectionController = "playback_service"
                selectionStatus = "independent_reader"
                serviceAttempted = true
                markCommand()
                try {
                    val stageAt = elapsed()
                    val staged = runCatching {
                        if (player.playWhenReady) player.pause()
                        setRequestedItems(player)
                        if (player.isCommandAvailable(Player.COMMAND_PREPARE)) player.prepare()
                    }.isSuccess
                    if (!staged) return@reader false
                    repeat(5) {
                        if (!current() || reader.connectedToken != token) return@reader false
                        if (sentMs == null && reader.currentMediaItem?.mediaId == id) {
                            route = "media3_service_by_id"
                            selectionStatus = "target_staged"
                            sentMs = if (reader.playWhenReady) stageAt else elapsed()
                            if (!reader.playWhenReady && runCatching { reader.play() }.isFailure) return@reader false
                        }
                        if (sentMs != null) {
                            reconnect()
                            val platform = active
                            if (platform != null) {
                                if (pinnedMedia3Token(platform.sessionToken) != token ||
                                    !current() || !matchesSession(platform)) return@reader false
                                commandedSession = platform
                                return@reader confirm(platform, 4_000L)
                            }
                        }
                        delay(120L)
                    }
                    false
                } finally {
                    if (commandedSession == null && (before?.id != id || !before.playing)) {
                        withContext(NonCancellable) {
                            repeat(4) {
                                if (issuedCommand != latestTrackCommand || reader.connectedToken != token)
                                    return@withContext
                                if (reader.currentMediaItem?.mediaId == id && reader.playWhenReady) {
                                    serviceRevokeRequested = runCatching { reader.pause() }.isSuccess
                                    return@withContext
                                }
                                delay(120L)
                            }
                        }
                    }
                }
            }
        }

        try {
            if (!current()) return false
            confirmed = startById()
            if (current() && !confirmed && sentMs == null && active == null) {
                reconnect()
                if (current() && active == null) {
                    confirmed = startCold()
                    // A bind can fail synchronously while the service is still initializing.
                    if (current() && browserSession == null && active == null && elapsed() < 1_000L) {
                        delay(300L)
                        if (current() && active == null) confirmed = startCold()
                    }
                    DiagnosticsLogStore.record("queue", "apple_cold_start", mapOf(
                        "selection" to selection, "browserConnected" to (browserSession != null), "userInitiated" to userInitiated))
                    if (!confirmed && current() && browserSession == null && active == null)
                        confirmed = startFromService()
                }
            }
            if (!confirmed && current() && !platformAttempted && !serviceAttempted && sentMs == null) {
                reconnect()
                // A session can first appear while the browser or service is binding.
                // Give it the same selection path as a client that was already running.
                if (active != null && current() && selectionController == "none") confirmed = startById()
                if (!confirmed && current() && !platformAttempted && sentMs == null) {
                    active?.let { confirmed = playFromSession(it) }
                }
            }
            return confirmed && current()
        } finally {
            // Cancellation does not retract a command already queued in the other process.
            // Only revoke our exact, uncommitted item, never a newer choice or an independent session.
            val session = commandedSession
            var revoked = false
            if ((!confirmed || !current()) && issuedCommand != null && session != null &&
                (before?.id != id || !before.playing)) {
                withContext(NonCancellable) {
                    repeat(4) {
                        if (issuedCommand != latestTrackCommand || !hasAccess()) return@withContext
                        val projection = AppleNowPlaying.active.value
                        if (projection != null && projection.remote.sessionToken == session.sessionToken &&
                            projection.snapshot.value.id == id)
                            return@withContext
                        val live = runCatching { sessions.getActiveSessions(listener) }.getOrNull()
                            ?.firstOrNull { it.packageName == APPLE && it.sessionToken == session.sessionToken }
                        val actual = live?.confirmedSnapshot()
                        if (live != null && actual?.id == id && (actual.playing || actual.loading ||
                                nativeStandby && sentMs != null && actual.isPausedOrStopped)) {
                            revoked = runCatching { live.transportControls.pause() }.isSuccess
                            return@withContext
                        }
                        if (sentMs == null && actual?.isPausedOrStopped == true) return@withContext
                        delay(120L)
                    }
                }
            }
            val actual = state.track
            DiagnosticsLogStore.record("queue", "apple_target_handoff", mapOf(
                "selection" to selection, "targetId" to id, "actualId" to actual?.id?.takeIf { it.matches(songNumber) },
                "previousId" to before?.id?.takeIf { it.matches(songNumber) }, "previousState" to before?.playbackState,
                "actualState" to actual?.playbackState, "positionMs" to actual?.positionMs,
                "selectionController" to selectionController, "selectionStatus" to selectionStatus, "nativeStandby" to nativeStandby,
                "selectionItems" to selectionItems,
                "warm" to warm, "handoffRoute" to route, "directIgnored" to directIgnored, "sessionBefore" to sessionBefore,
                "stoppedPrevious" to stoppedPrevious, "revokeRequested" to (revoked || serviceRevokeRequested),
                "sessionAfter" to (active != null), "confirmed" to confirmed, "previousDifferent" to (before?.id != id),
                "connectedMs" to connectedMs, "playSentMs" to sentMs, "elapsedMs" to elapsed()))
        }
    }

    // Prefer the system callback, but recover when a client updates its session without notifying listeners.
    private suspend fun awaitSessionUpdate(pollMs: Long = 400L, matches: (AppleTrack?) -> Boolean) {
        if (withTimeoutOrNull(pollMs) { events.first { !it.access || matches(it.track) } } == null) {
            if (active == null && observing) reconnect() else refresh()
        }
    }

    private suspend fun awaitPlayback(
        timeout: Long, token: MediaSession.Token, selection: Long? = null, matches: (AppleTrack) -> Boolean,
    ): Boolean {
        return withTimeoutOrNull(timeout) {
            while (true) {
                awaitSessionUpdate { it?.playing == true && matches(it) }
                if (ownedSession(token) == null || !PlaybackSessionClock.isSelectionCurrent(selection))
                    return@withTimeoutOrNull false
                if (state.track?.let { it.playing && matches(it) } != true) continue
                // Metadata and playback state may arrive separately. Confirm on a fresh system snapshot.
                delay(80L)
                if (!PlaybackSessionClock.isSelectionCurrent(selection)) return@withTimeoutOrNull false
                val track = ownedSession(token)?.confirmedSnapshot()
                if (track?.playing == true && matches(track)) break
            }
            true
        } == true
    }

    // Keep external state separate from Pipo's queue revision and URL resolver.
    fun agentState(): JSONObject {
        if (observing) refresh()
        val track = state.track
        val queue = AppleNowPlaying.active.value?.snapshot?.value?.takeIf { it.id == track?.id }
        val identity = listOf(active?.sessionToken, state.access, state.installed, queue?.tracks, queue?.index, queue?.mode,
            track?.id, track?.title, track?.artist, track?.status)
        if (identity != lastIdentity) {
            lastIdentity = identity
            lastRevision = maxOf(lastRevision + 1L, System.currentTimeMillis())
        }
        return JSONObject().put("platform", "apple").put("revision", lastRevision)
            .put("observation_source", "apple_music_media_session").put("observed_at_ms", System.currentTimeMillis())
            .put("presentation", PlayerPresentationState.snapshot(track?.id?.takeIf { it.isNotBlank() }?.let { "apple:$it" }))
            .put("installed", state.installed).put("notification_access", state.access)
            .put("session_active", track != null).put("isPlaying", track?.playing == true)
            .put("can_next", queue?.canNext == true).put("can_previous", queue?.canPrevious == true)
            .put("queue_owner", "pipo").put("current_index", queue?.index ?: -1)
            .put("queue_size", queue?.tracks?.size ?: 0).put("mode", queue?.agentMode)
            .put("queue", org.json.JSONArray().apply {
                queue?.tracks?.take(100)?.forEach { item ->
                    put(JSONObject().put("id", item.id).put("title", item.title).put("artist", item.artist))
                }
            })
            .put("can_seek", track?.canSeek == true)
            .put("status", track?.status ?: "无播放会话")
            .put("song_id", track?.id).put("title", track?.title).put("artist", track?.artist)
            .put("duration_ms", track?.durationMs).put("position_ms", track?.positionMs)
    }

    suspend fun restart(selection: Long): Boolean {
        val session = active ?: return false
        if (!matchesProjection(session)) return false
        val controls = session.transportControls
        val id = state.track?.id ?: return false
        if (!PlaybackSessionClock.isSelectionCurrent(selection)) return false
        latestTrackCommand++
        controls.seekTo(0L)
        controls.play()
        return awaitPlayback(4_000, session.sessionToken, selection) { it.id == id && it.positionMs in 0L..3_000L }
    }

    suspend fun controlAndConfirm(
        operation: String, ids: List<String>, position: Long?, selection: Long, startIndex: Int = 0,
        userInitiated: Boolean = false, nativeStandby: Boolean = false,
    ): Boolean {
        if (!observing || !PlaybackSessionClock.isSelectionCurrent(selection)) return false
        refresh()
        val before = state.track
        if (operation == "play" && ids.isNotEmpty()) {
            if (ids.any { !it.matches(songNumber) }) return false
            val id = ids.getOrNull(startIndex) ?: return false
            val nextId = ids.takeIf { it.size == 2 }?.getOrNull(startIndex + 1)?.takeIf { it != id }
            if (before?.id != id || !before.playing || AppleNowPlaying.active.value?.snapshot?.value?.id != id) {
                if (!playById(id, before, selection, userInitiated, nativeStandby, nextId)) return false
            }
            refresh()
            return PlaybackSessionClock.isSelectionCurrent(selection) && state.track?.let { it.playing && it.id == id } == true
        }
        val session = active ?: return false
        if (!matchesProjection(session)) return false
        val controls = session.transportControls
        before ?: return false
        if (operation == "pause" || operation == "seek") lastManualControlMs = SystemClock.elapsedRealtime()
        when (operation) {
            "play" -> if (!before.playing) controls.play()
            "pause" -> controls.pause()
            "previous", "next" -> return AppleNowPlaying.active.value?.skipAndConfirm(
                if (operation == "next") 1 else -1, selection,
            ) == true
            "seek" -> if ((ids.isEmpty() || ids.singleOrNull() == before.id) &&
                before.canSeek && position != null && position in 0..before.durationMs)
                controls.seekTo(position) else return false
            else -> return false
        }
        return withTimeoutOrNull(5_000) {
            var confirmed: Boolean
            do {
                delay(200)
                if (!PlaybackSessionClock.isSelectionCurrent(selection)) return@withTimeoutOrNull false
                val current = ownedSession(session.sessionToken)?.confirmedSnapshot()
                    ?.takeIf { it.id == before.id } ?: return@withTimeoutOrNull false
                confirmed = when (operation) {
                    "play" -> current.playing
                    "pause" -> current.isPausedOrStopped
                    "seek" -> current.id == before.id && current.positionMs >= 0 &&
                        kotlin.math.abs(current.positionMs - requireNotNull(position)) <= 1_500
                    else -> current.id.isNotBlank() && current.id != before.id && current.playing
                }
            } while (!confirmed)
            true
        } == true
    }

    private companion object {
        // Accessed only on the main thread. Do not retain a controller or a Context between turns.
        var lastIdentity: List<Any?>? = null
        var lastRevision = 0L
        var latestTrackCommand = 0L
        const val NEED_SESSION = "请先在 Apple Music 中播放一首歌，再回到这里点播。"
    }
}
