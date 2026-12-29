package app.pipo.nativeapp.apple

import app.pipo.nativeapp.BuildConfig
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.AppleMusicCatalog
import app.pipo.nativeapp.data.CLOUD_DISK_PLAYLIST_ID
import app.pipo.nativeapp.data.CLOUD_SEARCH_SOURCE
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.SearchVersionPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

private suspend fun NativeTrack.forPlaybackLookup(): NativeTrack {
    if (durationMs > 0L || !isAppleCatalogTrack()) return this
    return try {
        withTimeoutOrNull(3_000L) { AppleMusicCatalog.completeSong(this@forPlaybackLookup) } ?: this
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        this
    }
}

/** Resolve a QQ ID for the lyric reader only. Do not select or request a QQ audio stream. */
internal suspend fun NativeTrack.withQqLyricReference(): NativeTrack {
    if (!BuildConfig.THREE_CHANNELS || musicSource?.providerId != MusicProviders.APPLE ||
        alternateSources.any { it.providerId == MusicProviders.QQ && (it.numericId ?: 0L) > 0L }) return this
    val artist = playbackLookupArtist(this) ?: return this
    if (MusicProviders.QQ !in PipoGraph.music.browseSearchSources()) return this
    val matched = withTimeoutOrNull(2_500L) {
        findPlaybackCatalogCandidate(this@withQqLyricReference, artist, MusicProviders.QQ)
    }?.musicSource?.takeIf { it.providerId == MusicProviders.QQ && (it.numericId ?: 0L) > 0L }
    DiagnosticsLogStore.record("lyrics", "apple_qq_lyric_reference",
        mapOf("trackId" to id, "matched" to (matched != null)))
    if (matched == null) return this
    return copy(alternateSources = alternateSources.filterNot { it.providerId == MusicProviders.QQ } + matched)
}

/** Prioritize a confirmed catalog candidate for automatic playback and keep the original as a fallback. */
internal suspend fun playbackSourceCandidates(original: NativeTrack, preferSettings: Boolean): List<NativeTrack> {
    if (!BuildConfig.THREE_CHANNELS || !preferSettings) return listOf(original)
    val settings = PipoGraph.repository.settings.value
    val preferred = settings.preferredSearchProviderId
    if (preferred == original.musicSource?.providerId || preferred !in settings.searchProviderIds) {
        return listOf(original)
    }
    if (original.switchableCatalogProvider() == null) return listOf(original)
    val reference = original.forPlaybackLookup()
    val artist = playbackLookupArtist(reference) ?: return listOf(original)
    val available = PipoGraph.music.browseSearchSources()
    if (preferred !in available) return listOf(original)

    val match = findPlaybackCatalogCandidate(reference, artist, preferred)
    val current = PipoGraph.repository.settings.value
    return if (match == null || current.preferredSearchProviderId != preferred) listOf(original)
    else listOf(match, original)
}

/** The signed-in cloud is a separate fallback even if the public NetEase catalog failed. */
internal suspend fun playbackFallbackSourceCandidates(
    original: NativeTrack,
    excludedProviderIds: Set<String> = emptySet(),
): List<NativeTrack> {
    if (!BuildConfig.THREE_CHANNELS) return emptyList()
    val origin = original.switchableCatalogProvider() ?: return emptyList()
    val reference = original.forPlaybackLookup()
    val artist = playbackLookupArtist(reference) ?: return emptyList()
    val sources = PipoGraph.music.browseSearchSources().filter {
        it != origin && it !in excludedProviderIds && (it in MusicProviders.searchOptions || it == CLOUD_SEARCH_SOURCE)
    }
    return coroutineScope {
        sources.map { source -> async {
            if (source != CLOUD_SEARCH_SOURCE) findPlaybackCatalogCandidate(reference, artist, source)
            else try {
                val owner = PipoGraph.repository.account.value?.userId ?: return@async null
                val cloud = PipoGraph.music.cloudPlaybackCandidates(reference)
                cloud.singleOrNull()?.takeIf {
                    PipoGraph.repository.account.value?.userId == owner &&
                        MusicProviders.NETEASE in PipoGraph.repository.settings.value.searchProviderIds
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                null
            }
        } }
            .awaitAll().filterNotNull()
    }
}

private fun NativeTrack.switchableCatalogProvider(): String? {
    if (studioPlayback != null || id.startsWith("studio-mixtape:") ||
        (streamUrl.isNotBlank() && !streamUrl.startsWith("https://") && !streamUrl.startsWith("http://"))
    ) return null
    val source = musicSource ?: return null
    return when (source.providerId) {
        MusicProviders.APPLE -> source.providerId.takeIf { isAppleCatalogTrack() }
        MusicProviders.QQ -> source.providerId
        MusicProviders.NETEASE -> source.providerId.takeIf {
            source.neteaseId != null && PipoGraph.repository.cachedTracksFor(CLOUD_DISK_PLAYLIST_ID)
                .orEmpty().none { cloudTrack -> cloudTrack.sourceKey == source.key }
        }
        else -> null
    }
}

private suspend fun findPlaybackCatalogCandidate(
    original: NativeTrack,
    artist: String,
    providerId: String,
): NativeTrack? {
    val repository = PipoGraph.repository
    if (providerId !in repository.settings.value.searchProviderIds) return null

    val candidates = try {
        if (providerId == MusicProviders.APPLE) return matchAppleTrack(repository, original)
        // Carry album-only version tags through the native catalog's version filter.
        val query = "${original.title} $artist".let {
            if (SearchVersionPolicy.accepts(original, it)) it else "$it (${original.album})"
        }
        PipoGraph.music.browseSearchPage(providerId, query, limit = 30, offset = 0).items
    } catch (_: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        return null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return null
    }
    currentCoroutineContext().ensureActive()
    if (providerId !in repository.settings.value.searchProviderIds) return null
    return selectPlaybackCatalogMatch(original, candidates.filter { it.musicSource?.providerId == providerId })
}
