package app.pipo.nativeapp.apple

import app.pipo.nativeapp.BuildConfig
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.AppleMusicCatalog
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.OnlineLyricSupport
import app.pipo.nativeapp.data.PipoRepository
import app.pipo.nativeapp.data.RecordingMatcher
import app.pipo.nativeapp.data.SearchVersionPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections

/** Find a conservatively matched mainland China catalog song for external playback. */
internal suspend fun matchAppleTrack(repository: PipoRepository, original: NativeTrack): NativeTrack? {
    currentCoroutineContext().ensureActive()
    if (!BuildConfig.THREE_CHANNELS || MusicProviders.APPLE !in repository.settings.value.searchProviderIds) return null
    if (original.isAppleCatalogTrack()) return original

    val artist = playbackLookupArtist(original) ?: return null
    val started = System.nanoTime()
    val attempted = mutableSetOf<String>()
    val verified = Collections.synchronizedList(mutableListOf<NativeTrack>())
    var searchFailed = false
    var timedOut = false
    suspend fun verify(candidates: List<NativeTrack>) = coroutineScope {
        // Do not fetch every album on a search page. Only plausible artist/title pairs need details.
        val possible = candidates.asSequence().filter { candidate ->
            candidate.isAppleCatalogTrack() && candidate.sourceKey !in attempted &&
                OnlineLyricSupport.sameCoreTitle(original.title, candidate.title) &&
                OnlineLyricSupport.artistNames(candidate.artist).any { OnlineLyricSupport.sameArtist(artist, it) }
        }.distinctBy { it.sourceKey }.sortedByDescending {
            original.album.isNotBlank() && RecordingMatcher.normalize(original.album) == RecordingMatcher.normalize(it.album)
        }.take(3).toList()
        attempted.addAll(possible.map { it.sourceKey })
        val (cached, missing) = possible.partition { it.durationMs > 0L && it.album.isNotBlank() }
        verified.addAll(cached)
        val known = selectPlaybackCatalogMatch(original, verified)
        if (known != null && original.album.isNotBlank() &&
            RecordingMatcher.normalize(known.album) == RecordingMatcher.normalize(original.album)) return@coroutineScope
        missing.forEach { candidate ->
            launch {
                val complete = try {
                    AppleMusicCatalog.completeSong(candidate) ?: candidate
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    candidate
                }
                if (complete.durationMs > 0L) verified.add(complete)
            }
        }
    }
    val match = withContext(Dispatchers.Default) {
        timedOut = withTimeoutOrNull(5_000L) {
            verify(AppleMusicCatalog.recentCandidates())
            if (selectPlaybackCatalogMatch(original, verified) != null) return@withTimeoutOrNull true
            val hits = try {
                AppleMusicCatalog.search("${original.title} $artist", limit = 30, offset = 0).items
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                searchFailed = true
                emptyList()
            }
            verify(hits)
            true
        } == null
        // All children have stopped. A slow second album must not discard a verified match.
        selectPlaybackCatalogMatch(original, verified)
    }
    DiagnosticsLogStore.record("queue", "apple_catalog_match", mapOf(
        "matched" to (match != null), "candidates" to attempted.size, "searchFailed" to searchFailed,
        "verifiedCandidates" to verified.size, "timedOut" to timedOut,
        "elapsedMs" to (System.nanoTime() - started) / 1_000_000L))
    currentCoroutineContext().ensureActive()
    if (MusicProviders.APPLE !in repository.settings.value.searchProviderIds) return null
    return match
}

internal fun playbackLookupArtist(track: NativeTrack): String? {
    if (track.title.isBlank() || track.title.equals("Unknown track", ignoreCase = true) || track.durationMs <= 0L) return null
    return OnlineLyricSupport.artistNames(track.artist).firstOrNull()
        ?.takeUnless { it.equals("Unknown artist", ignoreCase = true) }
}

internal fun selectPlaybackCatalogMatch(original: NativeTrack, candidates: List<NativeTrack>): NativeTrack? {
    val versions = SearchVersionPolicy.versionTags(original)
    val matches = RecordingMatcher.uniqueSources(candidates).filter { candidate ->
        SearchVersionPolicy.versionTags(candidate) == versions &&
            OnlineLyricSupport.matchScore(
                original, candidate.title, listOf(candidate.artist), candidate.album, candidate.durationMs,
            ) != null
    }
    val linked = matches.filter { RecordingMatcher.compare(original, it) == RecordingMatcher.Match.CONFIRMED }
    val eligible = linked.ifEmpty { matches }
    // Several releases can contain a song with identical credits and duration. Require an album match to disambiguate.
    eligible.singleOrNull()?.let { return it }
    val album = RecordingMatcher.normalize(original.album)
    if (album.isBlank() || album == "unknown album") return null
    val sameAlbum = eligible.filter { RecordingMatcher.normalize(it.album) == album }
    sameAlbum.singleOrNull()?.let { return it }
    // Duplicate Apple releases can have different IDs but exactly the same edition and runtime.
    return sameAlbum.takeIf { tracks ->
        tracks.isNotEmpty() && tracks.all { it.isAppleCatalogTrack() } &&
            tracks.distinctBy { RecordingMatcher.candidateKey(it) to it.durationMs }.size == 1
    }?.minByOrNull { it.sourceKey }
}

internal fun NativeTrack.isAppleCatalogTrack(): Boolean {
    val source = musicSource ?: return false
    if (source.providerId != MusicProviders.APPLE) return false
    val target = parseAppleTarget(source.mediaId) ?: return false
    if (!target.byId || target.value != source.mediaId) return false
    return streamUrl.isEmpty() && streamCacheKey == null && neteaseId == null &&
        alternateSources.isEmpty() && studioPlayback == null
}
