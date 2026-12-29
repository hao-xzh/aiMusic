package app.pipo.nativeapp.data

import android.os.SystemClock
import app.pipo.nativeapp.BuildConfig
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import org.json.JSONException

/** Resolves the optional, silent artwork attached to a public Apple Music album. */
internal object AppleMotionArtwork {
    private const val LOOKUP_TIMEOUT_MS = 8_000L
    private const val FOUND_TTL_MS = 600_000L
    private const val MISSING_TTL_MS = 120_000L
    private const val MAX_CACHE_ENTRIES = 64
    private val catalogId = Regex("[1-9][0-9]{0,18}")
    private val assetDirectory = Regex("HLS(?:Music|Video)[0-9]+")
    private val cache = LinkedHashMap<String, CachedCover>(MAX_CACHE_ENTRIES, 0.75f, true)

    private data class CachedCover(val url: String?, val expiresAt: Long)

    suspend fun resolve(track: NativeTrack): String? {
        if (!isEnabled() || track.studioPlayback != null) return null
        val source = track.musicSource ?: return null
        val fromApple = source.providerId == MusicProviders.APPLE
        val albumId = track.appleAlbumId?.takeIf { fromApple && catalogId.matches(it) }
        if (fromApple && !catalogId.matches(source.mediaId)) return null
        if (!fromApple && !isPublicSource(track, source)) return null

        val cacheKey = albumId?.let { "album:$it" } ?: source.key
        currentCoroutineContext().ensureActive()
        synchronized(cache) {
            cache[cacheKey]?.let { if (SystemClock.elapsedRealtime() < it.expiresAt) return it.url }
        }

        return try {
            withTimeoutOrNull(LOOKUP_TIMEOUT_MS) {
                val url = if (albumId != null) {
                    AppleMusicCatalog.albumMotionArtwork(albumId, match = null)
                } else {
                    lookupAlbumArtwork(track, source)
                }
                currentCoroutineContext().ensureActive()
                if (!isEnabled()) return@withTimeoutOrNull null
                val ttl = if (url == null) MISSING_TTL_MS else FOUND_TTL_MS
                synchronized(cache) {
                    cache[cacheKey] = CachedCover(url, SystemClock.elapsedRealtime() + ttl)
                    if (cache.size > MAX_CACHE_ENTRIES) cache.remove(cache.keys.first())
                }
                url
            }
        } catch (_: MusicProviderException) {
            null
        } catch (_: JSONException) {
            null
        }
    }

    fun isVideoUrlAllowed(url: HttpUrl): Boolean = url.isHttps && url.port == 443 &&
        url.host == "mvod.itunes.apple.com" && url.username.isEmpty() && url.password.isEmpty() &&
        url.fragment == null && url.pathSegments.firstOrNull() == "itunes-assets" &&
        url.pathSegments.getOrNull(1)?.let(assetDirectory::matches) == true && url.pathSegments.size > 2

    fun invalidate(url: String) {
        synchronized(cache) { cache.entries.removeAll { it.value.url == url } }
    }

    private fun isEnabled(): Boolean = BuildConfig.THREE_CHANNELS &&
        MusicProviders.APPLE in PipoGraph.repository.settings.value.searchProviderIds

    private fun isPublicSource(track: NativeTrack, source: MusicSourceRef): Boolean {
        // Unmatched NetEase cloud uploads carry private metadata and no catalog duration.
        if (track.durationMs <= 0L) return false
        return when (source.providerId) {
            MusicProviders.QQ -> source.numericId?.let { it > 0 } == true && source.songType == 0
            MusicProviders.NETEASE -> source.neteaseId != null &&
                PipoGraph.repository.cachedTracksFor(CLOUD_DISK_PLAYLIST_ID).orEmpty()
                    .none { it.musicSource?.neteaseId == source.neteaseId }
            else -> false
        }
    }

    private suspend fun lookupAlbumArtwork(track: NativeTrack, source: MusicSourceRef): String? {
        val title = track.title.trim().takeIf { it.length in 1..256 && !it.equals("Unknown track", true) }
            ?: return null
        val artist = OnlineLyricSupport.artistNames(track.artist).firstOrNull()
            ?.takeIf { it.length in 1..256 && !it.equals("Unknown artist", true) } ?: return null
        val fromApple = source.providerId == MusicProviders.APPLE
        val album = track.album.trim()
        if (!fromApple && (album.length !in 1..256 || album.equals("Unknown album", true))) return null

        val query = if (fromApple) "$title $artist" else "$title $artist $album"
        val hits = AppleMusicCatalog.search(query, limit = 30, offset = 0).items
        if (!isEnabled()) return null
        if (fromApple) {
            val id = hits.singleOrNull { it.sourceKey == source.key }?.appleAlbumId ?: return null
            return AppleMusicCatalog.albumMotionArtwork(id, match = null)
        }

        val normalizedTitle = RecordingMatcher.normalize(title)
        val normalizedAlbum = RecordingMatcher.normalize(album)
        val artists = normalizedArtists(track.artist)
        val versions = SearchVersionPolicy.versionTags(track)
        // The search page can return a song without a matching album card. In that case
        // the album detail page must still confirm the exact album, version and duration.
        val matches = hits.filter {
            it.appleAlbumId != null && RecordingMatcher.normalize(it.title) == normalizedTitle &&
                normalizedArtists(it.artist) == artists &&
                (it.album.isBlank() || (RecordingMatcher.normalize(it.album) == normalizedAlbum &&
                    SearchVersionPolicy.versionTags(it) == versions))
        }
        val candidate = matches.filter { it.album.isNotBlank() }.ifEmpty { matches }.singleOrNull() ?: return null
        val candidateId = candidate.musicSource?.mediaId ?: return null
        val albumId = candidate.appleAlbumId ?: return null
        return AppleMusicCatalog.albumMotionArtwork(
            albumId,
            AppleMusicCatalog.AlbumTrackMatch(candidateId, track),
        )
    }

    private fun normalizedArtists(artists: String): Set<String> =
        OnlineLyricSupport.artistNames(artists).map(RecordingMatcher::normalize).toSet()
}
