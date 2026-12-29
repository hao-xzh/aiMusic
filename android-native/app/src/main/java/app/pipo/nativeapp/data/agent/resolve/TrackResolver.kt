package app.pipo.nativeapp.data.agent.resolve

import app.pipo.nativeapp.data.CLOUD_SEARCH_SOURCE
import app.pipo.nativeapp.data.MusicSearchException
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.SearchVersionPolicy
import app.pipo.nativeapp.data.forCloudComparison
import app.pipo.nativeapp.data.agent.domain.TrackRequirement
import app.pipo.nativeapp.data.agent.normalize.CommandTextSignals

internal suspend fun searchPlaybackCatalogs(query: String, limit: Int) =
    PipoGraph.music.searchEnabledCatalogs(query, limit).also {
        if (it.tracks.isEmpty() && it.unavailable.isNotEmpty()) throw MusicSearchException()
    }

class TrackResolver(private val multiProviderPlayback: Boolean = false) {
    /** Keep only locally matching titles from this request, in their original library order. */
    fun indexRequestedTitles(library: List<NativeTrack>, requirements: List<TrackRequirement>): Map<String, List<NativeTrack>> {
        val requested = requirements.mapTo(HashSet()) { CommandTextSignals.normalizeForMatch(it.title) }
        requested.remove("")
        if (requested.isEmpty()) return emptyMap()
        val matches = HashMap<String, MutableList<NativeTrack>>()
        for (track in library) {
            val exact = CommandTextSignals.normalizeForMatch(track.title)
            if (exact in requested) matches.getOrPut(exact) { mutableListOf() }.add(track)
            val base = CommandTextSignals.versionBaseTitleKey(track.title)
            if (base != null && base != exact && base in requested) matches.getOrPut(base) { mutableListOf() }.add(track)
        }
        return matches
    }

    suspend fun resolve(
        requirement: TrackRequirement,
        library: List<NativeTrack>,
        allowOnline: Boolean = true,
        acceptsTrack: (NativeTrack) -> Boolean = { true },
    ): ResolvedTrack {
        val preferred = if (multiProviderPlayback) PipoGraph.repository.settings.value.preferredSearchProviderId
            else PipoGraph.music.preferredProviderId()
        val local = resolveLocal(requirement, library).filter {
            acceptsTrack(it) && SearchVersionPolicy.accepts(it, requirement.title) &&
                (!allowOnline || (it.musicSource?.providerId ?: MusicProviders.NETEASE) == preferred)
        }
        val localPick = pickMatchingVersion(local, requirement)
        if (localPick != null) {
            val track = localPick
            return ResolvedTrack(
                requirement = requirement,
                track = track,
                candidates = local,
                confidence = if (requirement.artist.isNullOrBlank()) 0.9 else 0.98,
                source = ResolveSource.Local,
            )
        }
        if (local.size > 1) {
            return ResolvedTrack(
                requirement = requirement,
                track = null,
                candidates = local,
                confidence = 0.0,
                source = ResolveSource.None,
                error = ResolveError.Ambiguous,
            )
        }
        if (!allowOnline) {
            return ResolvedTrack(
                requirement = requirement,
                track = null,
                candidates = emptyList(),
                confidence = 0.0,
                source = ResolveSource.None,
                error = ResolveError.NotFound,
            )
        }
        val query = listOfNotNull(requirement.artist, requirement.title).joinToString(" ")
        val catalog = if (multiProviderPlayback) searchPlaybackCatalogs(query, 30) else null
        fun matchesVersion(track: NativeTrack): Boolean {
            val comparison = if (catalog?.matchesByTrackId?.get(track.id)?.firstOrNull() == CLOUD_SEARCH_SOURCE)
                track.forCloudComparison() else track
            return matchesRequirement(comparison, requirement) && acceptsTrack(track) &&
                SearchVersionPolicy.accepts(comparison, requirement.title)
        }
        val online = catalog?.tracks ?: PipoGraph.music.searchCandidates(query, limit = 30, acceptCandidate = ::matchesVersion)
        val matches = online.filter(::matchesVersion)
        if (matches.isEmpty() && !catalog?.unavailable.isNullOrEmpty()) throw MusicSearchException()
        val distinctMatches = matches.distinctBy { it.id }
        val picked = pickMatchingVersion(distinctMatches, requirement)
        return ResolvedTrack(
            requirement = requirement,
            track = picked,
            candidates = matches,
            confidence = if (picked == null) 0.0 else if (requirement.artist.isNullOrBlank()) 0.72 else 0.82,
            source = if (picked == null) ResolveSource.None else ResolveSource.Online,
            error = when {
                distinctMatches.isEmpty() -> ResolveError.NotFound
                picked == null -> ResolveError.Ambiguous
                else -> null
            },
        )
    }

    private fun resolveLocal(requirement: TrackRequirement, library: List<NativeTrack>): List<NativeTrack> {
        val titleKey = CommandTextSignals.normalizeForMatch(requirement.title)
        if (titleKey.isBlank()) return emptyList()
        return library.filter { matchesRequirement(it, requirement) }.distinctBy { it.id }
    }

    private fun pickMatchingVersion(matches: List<NativeTrack>, requirement: TrackRequirement): NativeTrack? {
        if (matches.size <= 1) return matches.singleOrNull()
        val exact = matches.filter {
            CommandTextSignals.normalizeForMatch(it.title) == CommandTextSignals.normalizeForMatch(requirement.title)
        }
        val preferred = exact.ifEmpty { matches }
        if (preferred.size == 1) return preferred.single()
        // Do not resolve a genuinely ambiguous performer by arbitrary search order.
        return preferred.firstOrNull().takeIf {
            !requirement.artist.isNullOrBlank() || preferred.map { CommandTextSignals.normalizeForMatch(it.artist) }.distinct().size == 1
        }
    }

    companion object {
        /** 具名收藏和取消收藏共用点歌的曲名、歌手与版本规则，避免仅按歌名写入同名作品。 */
        suspend fun resolveFavorite(target: TrackRequirement, current: NativeTrack?): NativeTrack? {
            if (target.title.isBlank()) return null
            if (current != null && matchesRequirement(current, target)) return current
            return TrackResolver().resolve(target, emptyList()).track
        }

        fun matchesRequirement(track: NativeTrack, requirement: TrackRequirement): Boolean =
            CommandTextSignals.trackTitleMatches(track.title, requirement.title) &&
                (requirement.artist.isNullOrBlank() || ArtistResolver.matchesCredit(track.artist, requirement.artist))
    }

}

data class ResolvedTrack(
    val requirement: TrackRequirement,
    val track: NativeTrack?,
    val candidates: List<NativeTrack>,
    val confidence: Double,
    val source: ResolveSource,
    val error: ResolveError? = null,
)

enum class ResolveSource { Local, Online, None }

enum class ResolveError { NotFound, Ambiguous }
