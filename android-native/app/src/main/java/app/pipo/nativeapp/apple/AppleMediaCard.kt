package app.pipo.nativeapp.apple

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.service.notification.StatusBarNotification
import androidx.core.content.ContextCompat
import androidx.core.os.BundleCompat
import androidx.media3.session.R as MediaR
import app.pipo.nativeapp.MainActivity
import app.pipo.nativeapp.R
import kotlin.math.abs

internal class AppleMediaCard(
    private val context: Context,
    actions: MediaSession.Callback,
) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val session = MediaSession(context, "PipoAppleMusic")
    private val openPlayer = PendingIntent.getActivity(
        context,
        ApplePlaybackNotification.ID,
        Intent(context, MainActivity::class.java).apply {
            action = "app.pipo.nativeapp.action.OPEN_PLAYER"
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_IMMUTABLE,
    )
    private var publishedMetadata: TrackMetadata? = null
    private var publishedPlayback: PlaybackState? = null
    private var notification: Notification? = null
    private var released = false
    val publishedTrackId get() = publishedMetadata?.id

    fun ownsNotification(sbn: StatusBarNotification): Boolean =
        !released && session.isActive && sbn.packageName == context.packageName &&
            sbn.id == ApplePlaybackNotification.ID && sbn.notification.channelId == CHANNEL_ID &&
            sbn.notification.mediaSessionToken() == session.sessionToken

    private val controlsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = Control.entries.firstOrNull { it.intentAction == intent.action } ?: return
            val available = publishedPlayback?.actions ?: return
            if (available and action.playbackAction == 0L) return
            val controls = session.controller.transportControls
            when (action) {
                Control.Previous -> controls.skipToPrevious()
                Control.Play -> controls.play()
                Control.Pause -> controls.pause()
                Control.Next -> controls.skipToNext()
            }
        }
    }

    init {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW),
        )
        ContextCompat.registerReceiver(
            context,
            controlsReceiver,
            IntentFilter().apply { Control.entries.forEach { addAction(it.intentAction) } },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        session.setCallback(actions)
        session.setSessionActivity(openPlayer)
    }

    fun update(track: AppleTrack, artwork: Bitmap?, canPrevious: Boolean, canNext: Boolean): Notification? {
        if (released) return null
        val metadata = TrackMetadata(track.id, track.title, track.artist, track.album, track.durationMs, artwork)
        val trackChanged = publishedMetadata?.id != metadata.id || publishedMetadata?.title != metadata.title
        val metadataChanged = metadata != publishedMetadata
        if (metadataChanged) {
            session.setMetadata(metadata.toMediaMetadata())
            publishedMetadata = metadata
        }

        val buttons = buildList {
            if (canPrevious) add(Control.Previous)
            if (track.canToggle) add(if (track.playing) Control.Pause else Control.Play)
            if (canNext) add(Control.Next)
        }
        var available = buttons.fold(0L) { mask, button -> mask or button.playbackAction }
        if (track.canToggle) available = available or PlaybackState.ACTION_PLAY_PAUSE
        if (track.canSeek) available = available or PlaybackState.ACTION_SEEK_TO

        val previous = publishedPlayback
        val controlsChanged = previous == null || previous.state != track.playbackState || previous.actions != available
        if (trackChanged || controlsChanged || previous?.matchesPosition(track) != true) {
            val state = PlaybackState.Builder()
                .setActions(available)
                .setState(track.playbackState, track.positionMs, track.speed, track.sampledAt)
                .build()
            session.setPlaybackState(state)
            publishedPlayback = state
        }

        if (!session.isActive) session.isActive = true
        if (metadataChanged || controlsChanged) {
            val style = Notification.MediaStyle().setMediaSession(session.sessionToken)
            if (buttons.isNotEmpty()) style.setShowActionsInCompactView(*IntArray(buttons.size) { it })
            val notification = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(MediaR.drawable.media3_notification_small_icon)
                .setContentTitle(track.title)
                .setContentText(track.artist)
                .setContentIntent(openPlayer)
                .setLargeIcon(artwork)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setOngoing(track.playing)
                .setStyle(style)
            buttons.forEach { notification.addAction(it.toNotificationAction(context)) }
            val card = notification.build()
            manager.notify(ApplePlaybackNotification.ID, card)
            this.notification = card
        }
        return notification
    }

    fun release() {
        if (released) return
        released = true
        context.unregisterReceiver(controlsReceiver)
        manager.cancel(ApplePlaybackNotification.ID)
        session.release()
        publishedMetadata = null
        publishedPlayback = null
        notification = null
    }

    private fun PlaybackState.matchesPosition(track: AppleTrack): Boolean {
        if (playbackSpeed != track.speed) return false
        if (!track.playing || position < 0L || track.positionMs < 0L) return position == track.positionMs
        val elapsed = (track.sampledAt - lastPositionUpdateTime).coerceAtLeast(0L)
        val predicted = (position + (elapsed * playbackSpeed).toLong())
            .coerceIn(0L, track.durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE)
        return abs(predicted - track.positionMs) <= POSITION_TOLERANCE_MS
    }

    private data class TrackMetadata(
        val id: String,
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long,
        val artwork: Bitmap?,
    ) {
        fun toMediaMetadata(): MediaMetadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, id)
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
            .apply {
                if (artwork != null) putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artwork)
            }
            .build()
    }

    private enum class Control(val playbackAction: Long, val icon: Int, val label: Int) {
        Previous(
            PlaybackState.ACTION_SKIP_TO_PREVIOUS,
            MediaR.drawable.media3_icon_previous,
            MediaR.string.media3_controls_seek_to_previous_description,
        ),
        Play(
            PlaybackState.ACTION_PLAY,
            MediaR.drawable.media3_icon_play,
            MediaR.string.media3_controls_play_description,
        ),
        Pause(
            PlaybackState.ACTION_PAUSE,
            MediaR.drawable.media3_icon_pause,
            MediaR.string.media3_controls_pause_description,
        ),
        Next(
            PlaybackState.ACTION_SKIP_TO_NEXT,
            MediaR.drawable.media3_icon_next,
            MediaR.string.media3_controls_seek_to_next_description,
        );

        val intentAction: String get() = "app.pipo.nativeapp.action.APPLE_MEDIA_$name"

        fun toNotificationAction(context: Context): Notification.Action {
            val intent = Intent(intentAction).setPackage(context.packageName)
            val pending = PendingIntent.getBroadcast(context, ordinal, intent, PendingIntent.FLAG_IMMUTABLE)
            return Notification.Action.Builder(Icon.createWithResource(context, icon), context.getText(label), pending)
                .build()
        }
    }

    private companion object {
        const val CHANNEL_ID = "pipo_apple_music"
        const val POSITION_TOLERANCE_MS = 1_000L
    }
}

internal fun Notification.mediaSessionToken(): MediaSession.Token? = try {
    extras?.let { BundleCompat.getParcelable(it, Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java) }
} catch (_: RuntimeException) {
    null
}
