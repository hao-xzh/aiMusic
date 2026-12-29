package app.pipo.nativeapp.apple

import android.app.Notification
import android.media.session.MediaSession
import android.os.Process
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import app.pipo.nativeapp.DiagnosticsLogStore

/** The listener only suppresses duplicate notifications. Playback owns the media card. */
class AppleSessionAccess : NotificationListenerService() {
    private val snoozeAttempts = mutableMapOf<String, Long>()
    private var lastRequestedTrack: String? = null

    override fun onListenerConnected() {
        super.onListenerConnected()
        snoozeDuplicateCard()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.user != Process.myUserHandle()) return
        val active = ApplePlaybackNotification.card.value ?: return
        val queue = active.owner
        val card = active.session
        if (sbn.isAppleCard(queue.remote.sessionToken) || card.ownsNotification(sbn)) snoozeDuplicateCard()
    }

    private fun snoozeDuplicateCard() {
        val active = ApplePlaybackNotification.card.value ?: return
        val queue = active.owner
        val card = active.session
        if (AppleNowPlaying.active.value !== queue) return
        val snapshot = queue.snapshot.value
        val remote = queue.remote.state
        if (!remote.access || remote.track?.id != snapshot.id || card.publishedTrackId != snapshot.id) return
        val token = queue.remote.sessionToken ?: return

        try {
            val user = Process.myUserHandle()
            val posted = activeNotifications.orEmpty()
            if (posted.none { it.user == user && card.ownsNotification(it) }) return
            val duplicate = posted.singleOrNull { it.user == user && it.isAppleCard(token) } ?: return
            val now = SystemClock.elapsedRealtime()
            snoozeAttempts.entries.removeAll { now - it.value >= SNOOZE_DURATION_MS }
            if (snoozeAttempts.putIfAbsent(duplicate.key, now) == null) {
                snoozeNotification(duplicate.key, SNOOZE_DURATION_MS)
                if (lastRequestedTrack != snapshot.id) {
                    lastRequestedTrack = snapshot.id
                    DiagnosticsLogStore.record("apple", "media_snooze_requested", mapOf("windowMs" to SNOOZE_DURATION_MS))
                }
            }
        } catch (_: RuntimeException) {
            // The listener may have been disconnected or denied access by the system.
        }
    }

    private fun StatusBarNotification.isAppleCard(token: MediaSession.Token?): Boolean =
        // Snoozing any member of a group can also affect its summary or other children.
        token != null && packageName == APPLE_PACKAGE && isOngoing && !isGroup &&
            notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 &&
            notification.mediaSessionToken() == token

    override fun onListenerDisconnected() {
        snoozeAttempts.clear()
        lastRequestedTrack = null
        super.onListenerDisconnected()
    }

    private companion object {
        const val APPLE_PACKAGE = "com.apple.android.music"
        const val SNOOZE_DURATION_MS = 30_000L
    }
}
