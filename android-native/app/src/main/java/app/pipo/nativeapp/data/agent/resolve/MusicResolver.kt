package app.pipo.nativeapp.data.agent.resolve

import app.pipo.nativeapp.BuildConfig
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.AiQueueContinuationSnapshot
import app.pipo.nativeapp.data.CandidateRanker
import app.pipo.nativeapp.data.CandidateRecall
import app.pipo.nativeapp.data.ContinuousQueueSource
import app.pipo.nativeapp.data.FunctionalMusicFilter
import app.pipo.nativeapp.data.GuardedContinuousQueueSource
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.MusicSearchException
import app.pipo.nativeapp.data.PetIntent
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.PipoPlaylist
import app.pipo.nativeapp.data.PipoRepository
import app.pipo.nativeapp.data.QueueContinuationExclusions
import app.pipo.nativeapp.data.RecommendationFeedbackLog
import app.pipo.nativeapp.data.TrackDedupe
import app.pipo.nativeapp.data.TagRecall
import app.pipo.nativeapp.data.agent.domain.AgentTurnInput
import app.pipo.nativeapp.data.agent.domain.ArtistScope
import app.pipo.nativeapp.data.agent.domain.MusicGoal
import app.pipo.nativeapp.data.agent.domain.MusicSelectionMode
import app.pipo.nativeapp.data.agent.domain.MusicTurnPlan
import app.pipo.nativeapp.data.agent.domain.PlannedAction
import app.pipo.nativeapp.data.agent.domain.PlayMode
import app.pipo.nativeapp.data.agent.domain.QueueRequirementIssue
import app.pipo.nativeapp.data.agent.domain.ReferenceContext
import app.pipo.nativeapp.data.agent.domain.TrackPlacement
import app.pipo.nativeapp.data.agent.domain.TrackRequirement
import app.pipo.nativeapp.data.agent.normalize.CatalogConstraintMatcher
import app.pipo.nativeapp.data.agent.normalize.CatalogLexicon
import app.pipo.nativeapp.data.agent.normalize.CommandTextSignals
import app.pipo.nativeapp.data.agent.queue.ConstraintEvidence
import app.pipo.nativeapp.data.agent.queue.ConstraintScorer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class MusicResolver(
    private val repository: PipoRepository,
    private val loadLocalTracks: suspend () -> List<NativeTrack> = {
        try { PipoGraph.library.library() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { emptyList() }
    },
    private val recallCandidates: ((PetIntent, List<NativeTrack>, NativeTrack?, Int) -> List<CandidateRecall.Candidate>)? = null,
    private val multiProviderPlayback: Boolean = BuildConfig.THREE_CHANNELS,
) {
    private companion object {
        const val MAX_PARALLEL_TRACK_LOOKUPS = 3
        const val CONTINUATION_WANT_COUNT = 12
        const val CONTINUATION_LOCAL_POOL_COUNT = 96
        const val CONTINUATION_SEARCH_LIMIT = 50
        const val CONTINUATION_MAX_SEARCH_QUERIES = 16
        const val ARTIST_FOCUS_MIN_NUMERATOR = 7
        const val ARTIST_FOCUS_MIN_DENOMINATOR = 10
    }

    private val trackResolver = TrackResolver(multiProviderPlayback)
    private val playlistResolver = PlaylistResolver()
    private val constraintScorer = ConstraintScorer()

    private data class SearchAttempt(
        val tracks: List<NativeTrack>?,
        val failure: MusicSearchException?,
    )

    private suspend fun searchCandidates(query: String, limit: Int): List<NativeTrack> = try {
        if (multiProviderPlayback) searchPlaybackCatalogs(query, limit).tracks.take(limit)
        else PipoGraph.music.searchCandidates(query, limit, acceptCandidate = { it.musicSource != null })
    } catch (error: CancellationException) {
        throw error
    } catch (error: MusicSearchException) {
        throw error
    } catch (error: Exception) {
        throw MusicSearchException(error)
    }

    private suspend fun searchBatch(
        queries: List<String>, limit: Int, forContinuation: Boolean = false,
    ): List<List<NativeTrack>> {
        val attempts = coroutineScope {
            queries.map { query ->
                async {
                    try {
                        val tracks = if (forContinuation && multiProviderPlayback) {
                            PipoGraph.music.recommendationCandidates(query, limit)
                        } else searchCandidates(query, limit)
                        SearchAttempt(tracks, failure = null)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: MusicSearchException) {
                        SearchAttempt(tracks = null, failure = error)
                    }
                }
            }.awaitAll()
        }
        val successes = attempts.mapNotNull { it.tracks }
        if (successes.isEmpty()) {
            throw requireNotNull(attempts.mapNotNull { it.failure }.firstOrNull())
        }
        return successes
    }

    suspend fun resolve(
        plan: MusicTurnPlan,
        input: AgentTurnInput,
        allowOnlineSearch: Boolean = true,
    ): ResolutionResult {
        PipoGraph.trackSemanticStore.awaitLoaded()
        // Only PlayRequest consumes this pool. A like or playlist action must not hydrate
        // every local playlist before its own executor can run.
        val needsLocalTracks = plan.actions.any { it is PlannedAction.PlayRequest }
        val libraryStarted = android.os.SystemClock.elapsedRealtime()
        val localTracks = if (needsLocalTracks) loadLocalTracks() else emptyList()
        DiagnosticsLogStore.record("ai_agent", "local_library_stage", mapOf(
            "turnId" to plan.turnId, "required" to needsLocalTracks,
            "count" to localTracks.size,
            "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - libraryStarted),
        ))
        val resolvedActions = plan.actions.map { action ->
            when (action) {
                is PlannedAction.PlayRequest -> resolvePlayRequest(
                    action,
                    plan,
                    input,
                    localTracks,
                    allowOnlineSearch,
                )
                is PlannedAction.PlayPlaylist -> resolvePlaylist(action)
                else -> action
            }
        }
        val summary = buildSummary(plan, resolvedActions)
        DiagnosticsLogStore.record(
            area = "ai_agent",
            event = "resolution",
            fields = mapOf(
                "turnId" to plan.turnId,
                "libraryCount" to localTracks.size,
                "summary" to summary.take(220),
            ),
        )
        return ResolutionResult(
            plan = plan.copy(actions = resolvedActions),
            summary = summary,
            missingRequirements = missingRequirements(plan, resolvedActions),
        )
    }

    private suspend fun resolvePlaylist(action: PlannedAction.PlayPlaylist): PlannedAction.PlayPlaylist {
        if (CommandTextSignals.isCloudPlaylistName(action.name)) {
            return action.copy(
                name = "我的网盘",
                tracks = runCatching { repository.cloudDiskTracks() }.getOrDefault(emptyList()),
            )
        }
        val playlists = availablePlaylists()
        val resolved = playlistResolver.resolve(action.name, playlists)
        val tracks = resolved?.let {
            runCatching { repository.tracksForPlaylist(it.playlist.id) }.getOrDefault(emptyList())
        }.orEmpty()
        return action.copy(
            name = resolved?.playlist?.name ?: action.name,
            tracks = tracks,
        )
    }

    private suspend fun resolvePlayRequest(
        action: PlannedAction.PlayRequest,
        plan: MusicTurnPlan,
        input: AgentTurnInput,
        localTracks: List<NativeTrack>,
        allowOnlineSearch: Boolean,
    ): PlannedAction.PlayTracks {
        val catalogConstraint = action.primaryGoal.catalogConstraint
        val unfilteredScopedTracks = scopedTracksFor(action.primaryGoal.playlistName, localTracks)
        val scopedTracks = unfilteredScopedTracks
            .let { tracks ->
                if (catalogConstraint.isActive) {
                    tracks.filter { CatalogConstraintMatcher.matches(it, catalogConstraint) }
                } else {
                    tracks
                }
            }
        if (catalogConstraint.isActive) {
            DiagnosticsLogStore.record(
                area = "ai_agent",
                event = "catalog_scope_local",
                fields = mapOf(
                    "catalog" to catalogConstraint.name.take(80),
                    "before" to unfilteredScopedTracks.size,
                    "matched" to scopedTracks.size,
                    "aliases" to catalogConstraint.aliases.joinToString("|").take(160),
                ),
            )
        }
        val allowOnline = action.primaryGoal.playlistName.isBlank() && allowOnlineSearch
        val structured = plan.plannerRaw.startsWith("tool_loop")
        val acceptsArtist = recommendationArtistFilter(action.primaryGoal)
        val structuredResolution = if (structured) resolveStructuredTracks(action, plan, input, scopedTracks, allowOnline) else null
        val tracks = if (structuredResolution != null) structuredResolution.tracks else when (action.mode) {
            PlayMode.PlayNow -> {
                val target = action.target
                val head = target?.let { trackResolver.resolve(it, scopedTracks, allowOnline = allowOnline).track }
                if (head == null) emptyList()
                else if (action.desiredCount <= 1) listOf(head)
                else mergeUnique(
                    listOf(head),
                    rankForIntent(
                        intentFor(action, plan, scopedTracks),
                        input,
                        scopedTracks,
                        action.desiredCount.coerceAtLeast(8),
                        action.primaryGoal.artistScope,
                        allowOnline = allowOnline,
                        acceptsTrack = acceptsArtist,
                    ),
                ).take(action.desiredCount)
            }
            PlayMode.InsertNext -> {
                // desiredCount=1 仍是“下一首插某首”；>1 是批量插播（这首听完放 X 的歌/
                // 某专辑/下一首开始听 Y）：目标歌（若有）打头，其余按意图排序补齐。
                val desired = action.desiredCount.coerceIn(1, 30)
                val head = action.target?.let { trackResolver.resolve(it, scopedTracks, allowOnline = allowOnline).track }
                when {
                    head != null && desired <= 1 -> listOf(head)
                    head != null -> mergeUnique(
                        listOf(head),
                        rankForIntent(
                            intentFor(action, plan, scopedTracks),
                            input,
                            scopedTracks,
                            desired,
                            action.primaryGoal.artistScope,
                            allowOnline = allowOnline,
                            acceptsTrack = acceptsArtist,
                        ),
                    ).take(desired)
                    else -> rankForIntent(
                        intentFor(action, plan, scopedTracks),
                        input,
                        scopedTracks,
                        desired,
                        action.primaryGoal.artistScope,
                        allowOnline = allowOnline,
                        acceptsTrack = acceptsArtist,
                    ).take(desired)
                }
            }
            PlayMode.ReplaceQueue -> {
                val explicitCount = CommandTextSignals.explicitDesiredCount(plan.userText)
                val minDesired = if (action.primaryGoal.primaryTracks.isNotEmpty() || explicitCount != null) 1 else 6
                val desired = action.desiredCount.coerceIn(minDesired, 60)
                val intent = intentFor(action, plan, scopedTracks)
                val artistScope = action.primaryGoal.artistScope
                val removals = PipoGraph.recommendationFeedbackLog.removals()
                val acceptsRecommendation: (NativeTrack) -> Boolean = { track ->
                    acceptsGoalConstraints(track, action, intent, plan.userText, enforceCatalog = true, enforceSelectionProfile = true)
                }
                val (ranked, resolvedHardTracks) = coroutineScope {
                    val ranking = async {
                        rankForIntent(
                            intent,
                            input,
                            scopedTracks,
                            desired,
                            artistScope,
                            allowOnline = allowOnline,
                            acceptsTrack = { acceptsArtist(it) && acceptsRecommendation(it) },
                            removals = removals,
                        )
                    }
                    val primary = async {
                        resolveTrackRequirements(
                            action.primaryGoal.primaryTracks,
                            scopedTracks,
                            allowOnline,
                        ) { _, track ->
                            acceptsGoalConstraints(
                                track,
                                action,
                                intent,
                                plan.userText,
                                enforceCatalog = true,
                            )
                        }
                    }
                    val mustInclude = async {
                        resolveTrackRequirements(
                            action.primaryGoal.mustInclude,
                            scopedTracks,
                            allowOnline,
                        ) { _, track ->
                            acceptsGoalConstraints(track, action, intent, plan.userText, enforceCatalog = false)
                        }
                    }
                    val closer = async {
                        resolveTrackRequirements(
                            listOfNotNull(action.primaryGoal.closer),
                            scopedTracks,
                            allowOnline,
                        ) { _, track ->
                            acceptsGoalConstraints(track, action, intent, plan.userText, enforceCatalog = false)
                        }
                    }
                    ranking.await() to Triple(primary.await(), mustInclude.await(), closer.await())
                }
                val (primaryResolved, mustIncludeResolved, closerResolved) = resolvedHardTracks
                val required = mustIncludeResolved + closerResolved
                val acceptsIncludedArtist = recommendationArtistFilter(action.primaryGoal, includeRequestedArtists = true)
                val includedArtistTracks = resolveIncludedArtistTracks(
                    includeArtists = action.primaryGoal.includeArtists,
                    ranked = ranked,
                    scopedTracks = scopedTracks,
                    allowOnline = allowOnline,
                    reservedTracks = primaryResolved.map(ResolvedRequirement::track) + required.map(ResolvedRequirement::track),
                    acceptsTrack = { acceptsIncludedArtist(it) && acceptsRecommendation(it) },
                    removals = removals,
                )
                // rankForIntent already performs the constrained online backfill.
                // Replaying it here would repeat the same failed searches in one draft.
                assembleReplaceQueue(
                    recommendations = ranked,
                    primary = primaryResolved,
                    required = required,
                    includedArtistTracks = includedArtistTracks,
                    desired = desired,
                )
            }
        }
        return PlannedAction.PlayTracks(
            actionId = action.actionId,
            mode = action.mode,
            tracks = tracks,
            continuous = if (action.mode != PlayMode.InsertNext && tracks.isNotEmpty()) {
                continuousSourceFor(action, plan, input.copy(currentTrack = tracks.first()), scopedTracks, allowOnline)
            } else {
                null
            },
            primaryGoal = action.primaryGoal,
            target = action.target,
            similar = action.similar,
            jumpToInserted = action.jumpToInserted,
            preserveCurrent = action.preserveCurrent,
            desiredCount = action.desiredCount.takeIf { structured },
            resolutionIssues = structuredResolution?.issues.orEmpty(),
        )
    }

    private suspend fun resolveStructuredTracks(
        action: PlannedAction.PlayRequest,
        plan: MusicTurnPlan,
        input: AgentTurnInput,
        scopedTracks: List<NativeTrack>,
        allowOnline: Boolean,
    ): StructuredResolution {
        val goal = action.primaryGoal
        fun recordStage(stage: String) = DiagnosticsLogStore.record("ai_agent", "select_tracks_stage", mapOf(
            "turnId" to plan.turnId, "stage" to stage, "mode" to goal.selectionMode.name,
            "scopedCount" to scopedTracks.size, "desiredCount" to action.desiredCount,
        ))
        recordStage("resolve_requested_tracks")
        // Named opening/middle/closing songs do not redefine the recommendation pool.
        val intent = intentFor(action.copy(mode = PlayMode.ReplaceQueue), plan, scopedTracks)
        val primaryRequirements = goal.primaryTracks.ifEmpty { listOfNotNull(action.target) }
        val localTitles = trackResolver.indexRequestedTitles(
            scopedTracks, primaryRequirements + goal.mustInclude + listOfNotNull(goal.closer),
        )
        val (primary, primaryIssues) = resolveStructuredRequirements(
            primaryRequirements.mapIndexed { index, requirement -> requirement to if (goal.primaryTracks.isEmpty()) "target" else "primary[$index]" },
            localTitles, allowOnline,
        ) { track ->
            acceptsGoalConstraints(track, action, intent, "", enforceCatalog = true, useTextSignals = false)
        }
        val (required, requiredIssues) = resolveStructuredRequirements(
            goal.mustInclude.map { it to "must_include" } + listOfNotNull(goal.closer?.let { it to "closer" }),
            localTitles, allowOnline,
        ) { track ->
            acceptsGoalConstraints(track, action, intent, "", enforceCatalog = false, useTextSignals = false)
        }
        val issues = primaryIssues + requiredIssues
        if (goal.selectionMode == MusicSelectionMode.ExactTrack) {
            // Explicit requests preserve every occurrence and its position, including repeated songs.
            // Missing songs remain missing for validation; a recommendation must never replace them.
            val primaryTracks = primary.map(ResolvedRequirement::track)
            val primaryKeys = primaryTracks.mapTo(HashSet()) { TrackDedupe.songKey(it) }
            return StructuredResolution(
                primaryTracks + required.map(ResolvedRequirement::track).filterNot { TrackDedupe.songKey(it) in primaryKeys },
                issues,
            )
        }
        val acceptsRecommendation: (NativeTrack) -> Boolean = { track ->
            acceptsGoalConstraints(
                track, action, intent, "", enforceCatalog = true,
                enforceSelectionProfile = true, useTextSignals = false,
            )
        }
        recordStage("rank_recommendations")
        val acceptsArtist = recommendationArtistFilter(goal)
        val removals = PipoGraph.recommendationFeedbackLog.removals()
        val ranked = rankForIntent(
            intent, input, scopedTracks, action.desiredCount.coerceAtLeast(1), goal.artistScope,
            allowOnline = allowOnline,
            acceptsTrack = { acceptsArtist(it) && acceptsRecommendation(it) },
            useTextSignals = false,
            removals = removals,
        )
        recordStage("assemble_recommendations")
        val acceptsIncludedArtist = recommendationArtistFilter(goal, includeRequestedArtists = true)
        val includedArtistTracks = resolveIncludedArtistTracks(
            includeArtists = goal.includeArtists,
            ranked = ranked,
            scopedTracks = scopedTracks,
            allowOnline = allowOnline,
            reservedTracks = primary.map(ResolvedRequirement::track) + required.map(ResolvedRequirement::track),
            acceptsTrack = { acceptsIncludedArtist(it) && acceptsRecommendation(it) },
            removals = removals,
        )
        return StructuredResolution(assembleReplaceQueue(
            recommendations = ranked,
            primary = primary,
            required = required,
            includedArtistTracks = includedArtistTracks,
            desired = action.desiredCount,
        ), issues)
    }

    private data class StructuredResolution(
        val tracks: List<NativeTrack>,
        val issues: List<QueueRequirementIssue>,
    )

    private suspend fun resolveStructuredRequirements(
        requirements: List<Pair<TrackRequirement, String>>,
        localTitles: Map<String, List<NativeTrack>>,
        allowOnline: Boolean,
        acceptsTrack: (NativeTrack) -> Boolean,
    ): Pair<List<ResolvedRequirement>, List<QueueRequirementIssue>> {
        suspend fun resolveOne(requirement: TrackRequirement, placement: String): Pair<ResolvedRequirement?, QueueRequirementIssue?> {
            val candidates = localTitles[CommandTextSignals.normalizeForMatch(requirement.title)].orEmpty()
            val resolved = try {
                trackResolver.resolve(requirement, candidates, allowOnline, acceptsTrack)
            } catch (error: MusicSearchException) {
                return null to QueueRequirementIssue(requirement, placement, "search_unavailable", emptyList())
            }
            resolved.track?.let { return ResolvedRequirement(requirement, it) to null }
            val reason = if (resolved.error == ResolveError.Ambiguous) "ambiguous" else "title_not_found"
            return null to QueueRequirementIssue(requirement, placement, reason, resolved.candidates.take(3))
        }
        val results = requirements.chunked(MAX_PARALLEL_TRACK_LOOKUPS).flatMap { batch ->
            coroutineScope { batch.map { (song, placement) -> async { resolveOne(song, placement) } }.awaitAll() }
        }
        return results.mapNotNull { it.first } to results.mapNotNull { it.second }
    }

    private suspend fun scopedTracksFor(playlistName: String, fallbackLocalTracks: List<NativeTrack>): List<NativeTrack> {
        if (playlistName.isBlank()) return fallbackLocalTracks
        if (CommandTextSignals.isCloudPlaylistName(playlistName)) {
            return runCatching { repository.cloudDiskTracks() }.getOrDefault(emptyList())
        }
        val playlists = availablePlaylists()
        val resolved = playlistResolver.resolve(playlistName, playlists) ?: return emptyList()
        return runCatching { repository.tracksForPlaylist(resolved.playlist.id) }.getOrDefault(emptyList())
    }

    private suspend fun availablePlaylists(): List<PipoPlaylist> = AgentPlaylistSource.available(repository)

    private fun intentFor(
        action: PlannedAction.PlayRequest,
        plan: MusicTurnPlan,
        localTracks: List<NativeTrack>,
    ): PetIntent {
        val useTextSignals = !plan.plannerRaw.startsWith("tool_loop")
        val target = action.target
        val primaryTracks = action.primaryGoal.primaryTracks
        val mustInclude = action.primaryGoal.mustInclude
        val closer = action.primaryGoal.closer
        val lexicon = CatalogLexicon(localTracks)
        val trackMentions = if (useTextSignals) lexicon.findTrackMentions(plan.userText).take(4) else emptyList()
        val artistMentions = if (useTextSignals) lexicon.findArtistMentions(plan.userText).take(4) else emptyList()
        // Opening/must-include/closing tracks are resolved and inserted separately.
        // Their singer/title must not become the recommendation pool for the rest.
        val standaloneRequirements = if (action.mode == PlayMode.ReplaceQueue) emptyList()
            else listOfNotNull(target) + primaryTracks + mustInclude + listOfNotNull(closer)
        val trackHints = mergeTextHints(
            standaloneRequirements.map { it.title },
            trackMentions.map { it.title },
        )
        val rawPrimaryArtists = action.primaryGoal.primaryArtists
        val includeArtists = action.primaryGoal.includeArtists
        val rawArtistHints = mergeTextHints(
            rawPrimaryArtists +
                (if (action.mode == PlayMode.ReplaceQueue) emptyList() else includeArtists) +
                standaloneRequirements.mapNotNull { it.artist },
            artistMentions.map { it.name } + trackMentions.map { it.artist },
        )
        val artistResolver = ArtistResolver(localTracks)
        val primaryArtists = canonicalArtists(rawPrimaryArtists, artistResolver)
        val artistHints = canonicalArtists(rawArtistHints, artistResolver)
        val goal = action.primaryGoal
        val style = goal.styleProfile
        val styleAvoid = mergeTextHints(style.avoidTags, goal.aiAvoidStyles)
        val excludeTerms = mergeTextHints(goal.excludeTerms, styleAvoid)
        val genres = mergeTextHints(
            if (useTextSignals) genreHints(plan.userText) else emptyList(),
            style.genres,
            goal.hardGenres,
            goal.aiMainStyles,
        )
        val languages = mergeTextHints(
            if (useTextSignals) CommandTextSignals.languageIncludes(plan.userText, excludeTerms) else emptyList(),
            style.languages,
            goal.hardLanguages,
        )
        val vocalTypes = mergeTextHints(style.vocalTypes, goal.hardVocalTypes)
        val softMoods = mergeTextHints(style.moods, goal.softMoods)
        val softScenes = mergeTextHints(style.scenes, goal.softScenes)
        val softTextures = mergeTextHints(style.textures, goal.softTextures)
        val softQualityWords = mergeTextHints(style.qualityWords, goal.softQualityWords)
        val refStyles = mergeTextHints(style.refStyles, goal.refStyles)
        val energy = when {
            style.energy.isNotBlank() && style.energy != "any" -> style.energy
            goal.softEnergy.isNotBlank() && goal.softEnergy != "any" -> goal.softEnergy
            useTextSignals -> CommandTextSignals.energyHint(plan.userText)
            else -> "any"
        }
        val semanticQuery = goal.catalogConstraint.searchQueries.firstOrNull().orEmpty()
            .ifBlank { style.semanticQuery }
            .ifBlank { goal.searchSeeds.firstOrNull().orEmpty() }
            .ifBlank { if (useTextSignals) plan.userText else structuredSearchQuery(action) }
        val styleTerms = mergeTextHints(softMoods, softScenes, softTextures, softQualityWords, refStyles)
        return PetIntent(
            queryText = semanticQuery,
            hardArtists = if (action.mode == PlayMode.ReplaceQueue) primaryArtists else artistHints,
            hardGenres = genres,
            hardLanguages = languages,
            hardVocalTypes = vocalTypes,
            textArtists = artistHints,
            hardTracks = if (action.mode == PlayMode.PlayNow || action.mode == PlayMode.InsertNext) trackHints else emptyList(),
            textTracks = trackHints,
            textAlbums = goal.catalogConstraint.matchTerms,
            catalogAnchors = goal.catalogConstraint.matchTerms,
            catalogQueries = goal.catalogConstraint.searchQueries,
            excludeArtists = excludeTerms.filterNot(::looksLikeLanguage),
            excludeLanguages = if (useTextSignals) CommandTextSignals.languageExcludes(plan.userText) else emptyList(),
            excludeTags = excludeTerms.filterNot(::looksLikeLanguage),
            avoidWords = excludeTerms,
            softMoods = softMoods,
            softScenes = softScenes,
            softTextures = softTextures,
            softQualityWords = softQualityWords,
            softEnergy = energy,
            softTempoFeel = goal.softTempoFeel,
            musicHintsMoods = softMoods,
            musicHintsScenes = softScenes,
            musicHintsGenres = genres,
            musicHintsEnergy = energy,
            musicHintsTransitionStyle = style.transitionStyle,
            refStyles = refStyles,
            aiMainStyles = mergeTextHints(genres, styleTerms, goal.aiMainStyles),
            aiAdjacentStyles = goal.aiAdjacentStyles,
            aiAvoidStyles = styleAvoid,
            aiExploration = style.exploration,
            emotionalDirection = softMoods.firstOrNull(),
            orderStyle = when (energy) {
                "high", "mid_high" -> "energy_up"
                "low" -> "smooth_down"
                else -> "smooth"
            },
            desiredCount = action.desiredCount,
        )
    }

    private suspend fun rankForIntent(
        intent: PetIntent,
        input: AgentTurnInput,
        localTracks: List<NativeTrack>,
        desired: Int,
        artistScope: ArtistScope,
        allowOnline: Boolean = true,
        acceptsTrack: (NativeTrack) -> Boolean = { true },
        useTextSignals: Boolean = true,
        removals: RecommendationFeedbackLog.RemovalHistory = PipoGraph.recommendationFeedbackLog.removals(),
    ): List<NativeTrack> {
        suspend fun backfill() = onlineBackfill(intent, desired, artistScope, removals, acceptsTrack, useTextSignals)
        if (localTracks.isEmpty()) return if (allowOnline) backfill() else emptyList()
        val behaviorEvents = runCatching { PipoGraph.behaviorLog.readAll() }.getOrDefault(emptyList())
        val unifiedTaste = PipoGraph.userTaste.snapshot(PipoGraph.library.peek())
        val behaviorPreference = unifiedTaste.behavior
        val queryVector = queryVectorFor(intent)
        val embeddingStore = queryVector?.let {
            runCatching { PipoGraph.embeddingStore.takeIf { store -> store.count() > 0 } }.getOrNull()
        }
        val recallLimit = maxOf(220, desired * 8).coerceAtMost(900)
        val candidates = recallCandidates?.invoke(intent, localTracks, input.currentTrack, recallLimit) ?: CandidateRecall.recall(
            intent = intent,
            library = localTracks,
            featuresStore = PipoGraph.audioFeaturesStore,
            semanticStore = PipoGraph.trackSemanticStore,
            indexer = PipoGraph.semanticIndexer,
            tasteProfile = unifiedTaste.profile,
            behaviorEvents = behaviorEvents,
            behaviorPreference = behaviorPreference,
            currentTrack = input.currentTrack,
            limit = recallLimit,
            queryVector = queryVector,
            embeddingStore = embeddingStore,
            userTaste = unifiedTaste,
        )
        val feedback = contextFeedbackFor(intent)
        val hardRejected = runCatching { PipoGraph.recommendationFeedbackLog.globallyRejected() }
            .getOrDefault(RecommendationFeedbackLog.RejectedContext(emptySet(), emptySet()))
        val rankedRaw = CandidateRanker.rank(
            candidates = candidates,
            intent = intent,
            options = CandidateRanker.Options(
                topN = if (intent.hardArtists.size > 1) recallLimit else desired * 3,
                recentPlay = runCatching { PipoGraph.behaviorLog.recentPlay() }.getOrNull(),
                recentRecommendation = runCatching { PipoGraph.recommendationLog.recentContext() }.getOrNull(),
                behaviorPreference = behaviorPreference,
                userTaste = unifiedTaste,
                removals = removals,
            ),
        )
        val ranked = rankedRaw
            .filterNot { feedback.contains(it.candidate.track) || hardRejected.contains(it.candidate.track) }
            .map { it.candidate.track }
            .filter(acceptsTrack)
        val feedbackFiltered = rankedRaw.size - ranked.size
        if (feedbackFiltered > 0) {
            DiagnosticsLogStore.record(
                area = "ai_agent",
                event = "context_feedback_filtered",
                fields = mapOf(
                    "query" to intent.queryText.take(80),
                    "filteredCount" to feedbackFiltered,
                    "rankedBefore" to rankedRaw.size,
                    "rankedAfter" to ranked.size,
                ),
            )
        }
        val artistKeys = intent.hardArtists
            .map(CommandTextSignals::normalizeForMatch)
            .filter { it.isNotBlank() }
        val scoped = applyArtistScope(
            tracks = ranked,
            artistKeys = artistKeys,
            artistScope = artistScope,
        )
        DiagnosticsLogStore.record(
            area = "ai_agent",
            event = "recall_scope_filter",
            fields = mapOf(
                "artistScope" to artistScope.name,
                "requiredArtists" to intent.hardArtists.joinToString(","),
                "rankedBefore" to ranked.size,
                "scopedAfter" to scoped.size,
            ),
        )
        val explicitTrackRequest = intent.hardTracks.isNotEmpty() || intent.textTracks.isNotEmpty()
        fun capTitles(items: List<NativeTrack>): List<NativeTrack> =
            if (explicitTrackRequest) TrackDedupe.capSameTitle(items)
            else TrackDedupe.capRecommendationTitleFamily(items)
        val localResult = if (artistKeys.isEmpty() && !explicitTrackRequest && intent.catalogAnchors.isEmpty()) {
            capTitles(diversifyByArtist(scoped)).take(desired)
        } else when (artistScope) {
            ArtistScope.Strict -> takeWithinArtistScope(capTitles(scoped), artistKeys, artistScope, desired)
            ArtistScope.Focus -> takeWithinArtistScope(
                tracks = capTitles(scoped),
                artistKeys = artistKeys,
                artistScope = artistScope,
                desired = desired,
            )
            ArtistScope.Similar -> capTitles(diversifyByArtist(scoped)).take(desired)
        }
        return when {
            localResult.size >= desired &&
                (artistScope != ArtistScope.Strict || coversArtists(localResult, artistKeys)) -> localResult
            // 本地有少量命中仍需联网补齐；保留相同硬约束和艺人范围。
            localResult.isNotEmpty() && allowOnline ->
                takeWithinArtistScope(
                    tracks = mergeRankedRecommendations(localResult, backfill(), intent, removals),
                    artistKeys = artistKeys,
                    artistScope = artistScope,
                    desired = desired,
                )
            localResult.isNotEmpty() -> localResult
            allowOnline -> backfill()
            else -> emptyList()
        }
    }

    private suspend fun queryVectorFor(intent: PetIntent): FloatArray? {
        val query = intent.queryText.trim()
        if (query.isBlank()) return null
        val hasSemanticNeed = intent.softMoods.isNotEmpty() ||
            intent.softScenes.isNotEmpty() ||
            intent.softTextures.isNotEmpty() ||
            intent.softQualityWords.isNotEmpty() ||
            intent.refStyles.isNotEmpty() ||
            intent.aiMainStyles.isNotEmpty() ||
            intent.softEnergy != "any"
        if (!hasSemanticNeed) return null
        PipoGraph.embeddingStore.awaitLoaded()
        val hasIndexedVectors = runCatching { PipoGraph.embeddingStore.count() > 0 }.getOrDefault(false)
        if (!hasIndexedVectors) return null
        return runCatching { PipoGraph.embeddingIndexer.embedQuery(query) }.getOrNull()
    }

    private suspend fun onlineBackfill(
        intent: PetIntent,
        desired: Int,
        artistScope: ArtistScope,
        removals: RecommendationFeedbackLog.RemovalHistory,
        acceptsTrack: (NativeTrack) -> Boolean = { true },
        useTextSignals: Boolean = true,
    ): List<NativeTrack> {
        val queries = buildSearchQueries(intent)
        val artistKeys = intent.hardArtists
            .map(CommandTextSignals::normalizeForMatch)
            .filter { it.isNotBlank() }
        val out = ArrayList<NativeTrack>()
        val seen = HashSet<String>()
        var catalogRejected = 0
        val genericRecommendation = intent.hardTracks.isEmpty() && intent.textTracks.isEmpty() && intent.catalogAnchors.isEmpty()
        val hardRejected = runCatching { PipoGraph.recommendationFeedbackLog.globallyRejected() }
            .getOrDefault(RecommendationFeedbackLog.RejectedContext(emptySet(), emptySet()))
        // 分批并行搜（批内 3 个并行，凑够目标不开下一批）。query 按「具体歌→歌手→风格」
        // 优先级排序，合并仍按该顺序取，结果语义与串行一致；wall-time 约为串行的 1/3。
        // 多收四倍再重排/去标题族。不能在搜索阶段先留第一个 Pop 标题，否则会把
        // 搜索顺序误当智能排序，并可能被模板标题提前塞满池子。
        val poolTarget = maxOf(desired * 6, artistKeys.size * 8)
        val perQueryLimit = (poolTarget / queries.size.coerceAtLeast(1)).coerceIn(8, 20)
        val allowFunctional = !useTextSignals || FunctionalMusicFilter.mentionsFunctional(
            listOf(intent.queryText) + intent.hardGenres + intent.musicHintsGenres +
                intent.refStyles + intent.aiMainStyles,
        )
        var searchedSuccessfully = false
        for (batch in queries.chunked(3)) {
            if (out.size >= poolTarget &&
                (artistScope != ArtistScope.Strict || coversArtists(out, artistKeys))) break
            val hitsPerQuery = try {
                searchBatch(batch, limit = 20)
            } catch (error: MusicSearchException) {
                if (!searchedSuccessfully) throw error
                break
            }
            searchedSuccessfully = true
            for (hits in hitsPerQuery) {
                val scopedHits = when {
                    artistScope == ArtistScope.Strict && artistKeys.isNotEmpty() ->
                        hits.filter { artistMatchesAny(it.artist, artistKeys) }
                    artistScope == ArtistScope.Focus && artistKeys.isNotEmpty() ->
                        hits.sortedByDescending { if (artistMatchesAny(it.artist, artistKeys)) 1 else 0 }
                    else -> hits
                }
                var acceptedForQuery = 0
                for (track in scopedHits) {
                    if (intent.catalogAnchors.isNotEmpty() &&
                        !CatalogConstraintMatcher.matches(track, intent.catalogAnchors)
                    ) {
                        catalogRejected++
                        continue
                    }
                    if (hardRejected.contains(track)) continue
                    if (useTextSignals && !FunctionalMusicFilter.acceptsCategory(track, intent.queryText)) continue
                    // 情绪词搜索的助眠/养生流水线内容不进候选（明确要纯音乐/点名歌手除外）。
                    if (!allowFunctional &&
                        FunctionalMusicFilter.isFunctional(track.title, track.artist) &&
                        !artistMatchesAny(track.artist, artistKeys)
                    ) {
                        continue
                    }
                    if (seen.add(TrackDedupe.songKey(track))) {
                        out.add(track)
                        acceptedForQuery++
                    }
                    if (acceptedForQuery >= perQueryLimit) break
                }
            }
        }
        if (intent.catalogAnchors.isNotEmpty()) {
            DiagnosticsLogStore.record(
                area = "ai_agent",
                event = "catalog_scope_online",
                fields = mapOf(
                    "anchors" to intent.catalogAnchors.joinToString("|").take(160),
                    "accepted" to out.size,
                    "rejected" to catalogRejected,
                    "queries" to queries.joinToString("|").take(200),
                ),
            )
        }
        val feedbackFiltered = filterContextFeedback(out, intent)
        val tasteReranked = rerankOnlineCandidates(
            interleaveArtists(feedbackFiltered), intent, maxOf(poolTarget, feedbackFiltered.size),
            removals,
            minimumCount = desired,
            requiredArtists = if (artistScope == ArtistScope.Strict) artistKeys else emptyList(),
        ).filter(acceptsTrack)
        val freshFirst = demoteRecentlyRecommended(tasteReranked).let {
            if (genericRecommendation && artistKeys.isEmpty()) diversifyByArtist(it) else it
        }
        val titleCapped = if (genericRecommendation) {
            TrackDedupe.capRecommendationTitleFamily(freshFirst)
        } else {
            freshFirst
        }
        return takeWithinArtistScope(
            tracks = titleCapped,
            artistKeys = artistKeys,
            artistScope = artistScope,
            desired = desired,
        )
    }

    /**
     * 在线搜索只负责召回，不能把搜索服务的标题热度直接当推荐分。
     * 首批补齐与后续续播复用本地同一套 intent / 画像 / 长短期行为筛选与排序。
     * 未通过筛选的结果不能按搜索顺序补回，数量不足时返回实际合格数量。
     */
    private suspend fun rerankOnlineCandidates(
        tracks: List<NativeTrack>,
        intent: PetIntent,
        limit: Int,
        removals: RecommendationFeedbackLog.RemovalHistory,
        minimumCount: Int = limit,
        requiredArtists: List<String> = emptyList(),
    ): List<NativeTrack> {
        if (tracks.isEmpty()) return emptyList()
        val behaviorEvents = runCatching { PipoGraph.behaviorLog.readAll() }.getOrDefault(emptyList())
        val unifiedTaste = PipoGraph.userTaste.snapshot(PipoGraph.library.peek())
        val behaviorPreference = unifiedTaste.behavior
        val recallLimit = maxOf(limit, tracks.size)
        val options = CandidateRanker.Options(
            topN = recallLimit,
            recentPlay = runCatching { PipoGraph.behaviorLog.recentPlay() }.getOrNull(),
            recentRecommendation = runCatching { PipoGraph.recommendationLog.recentContext() }.getOrNull(),
            behaviorPreference = behaviorPreference,
            userTaste = unifiedTaste,
            removals = removals,
        )
        suspend fun rankAvailable(): List<NativeTrack> {
            val candidates = recallCandidates?.invoke(intent, tracks, null, recallLimit) ?: CandidateRecall.recall(
                intent = intent,
                library = tracks,
                featuresStore = PipoGraph.audioFeaturesStore,
                semanticStore = PipoGraph.trackSemanticStore,
                indexer = PipoGraph.semanticIndexer,
                tasteProfile = unifiedTaste.profile,
                behaviorEvents = behaviorEvents,
                behaviorPreference = behaviorPreference,
                currentTrack = null,
                limit = recallLimit,
                userTaste = unifiedTaste,
            )
            return CandidateRanker.rank(candidates, intent, options).map { it.candidate.track }
        }
        var ranked = rankAvailable()
        // 搜索结果逐批补档并重排，前一批不足就检查后面的候选；不只标注搜索顺序前16首。
        // 自定义候选供应方自行负责档案，不触发额外远端调用。
        if (recallCandidates == null && hasSemanticSelection(intent)) {
            val pending = tracks.filter { PipoGraph.trackSemanticStore.get(it.id)?.sourceLlm != true }
            withTimeoutOrNull(60_000L) {
                for (batch in pending.chunked(16)) {
                    if (TrackDedupe.capRecommendationTitleFamily(ranked).size >= minimumCount &&
                        coversArtists(ranked, requiredArtists)) break
                    PipoGraph.semanticIndexer.indexSelectionCandidates(batch)
                    ranked = rankAvailable()
                }
            }
        }
        return ranked.take(limit)
    }

    private fun hasSemanticSelection(intent: PetIntent): Boolean =
        intent.hardGenres.isNotEmpty() || intent.hardLanguages.isNotEmpty() ||
            intent.hardVocalTypes.isNotEmpty() || intent.softMoods.isNotEmpty() ||
            intent.softScenes.isNotEmpty() || intent.softTextures.isNotEmpty() ||
            intent.refStyles.isNotEmpty() || intent.softEnergy != "any" ||
            intent.excludeGenres.isNotEmpty() || intent.excludeTags.isNotEmpty()

    private fun autoSelectedTracks(goal: MusicGoal, tracks: List<NativeTrack>): List<NativeTrack> {
        if (goal.selectionMode !in setOf(MusicSelectionMode.OpenRecommendation,
                MusicSelectionMode.ArtistFocus, MusicSelectionMode.ContextualContinuation)) return emptyList()
        val named = goal.primaryTracks + goal.mustInclude + listOfNotNull(goal.closer)
        return tracks.filterNot { track ->
            named.any { requirement ->
                titleMatches(track.title, requirement.title) &&
                    (requirement.artist.isNullOrBlank() || exactArtistMatchesAny(track.artist, listOf(requirement.artist)))
            }
        }
    }

    /** The user may change a preference between drafting the queue and committing it. */
    fun conflictsWithArtistPreference(goal: MusicGoal, tracks: List<NativeTrack>): Boolean {
        val accepts = recommendationArtistFilter(goal, includeRequestedArtists = true)
        return autoSelectedTracks(goal, tracks).any { !accepts(it) }
    }

    /** AI 直接提交真实搜索 key 时，也必须通过与草稿、续播相同的选歌筛选。 */
    suspend fun rejectedRecommendationTracks(
        request: PlannedAction.PlayRequest,
        userText: String,
        tracks: List<NativeTrack>,
    ): List<NativeTrack> {
        val recommendations = autoSelectedTracks(request.primaryGoal, tracks)
        if (recommendations.isEmpty()) return emptyList()
        val plan = MusicTurnPlan(
            turnId = "direct_selection_check",
            userText = userText,
            actions = listOf(request),
            plannerRaw = "tool_loop_direct_selection_check",
        )
        val intent = intentFor(request, plan, tracks)
        val acceptsArtist = recommendationArtistFilter(request.primaryGoal, includeRequestedArtists = true)
        val eligible = recommendations.filter(acceptsArtist)
        if (eligible.isEmpty() || !hasSemanticSelection(intent)) return recommendations - eligible.toSet()
        PipoGraph.trackSemanticStore.awaitLoaded()
        // 画像分数和近期播放只影响排序，提交校验检查当前条件和明确的艺人排除。
        if (recallCandidates == null) {
            val pending = eligible.filter { PipoGraph.trackSemanticStore.get(it.id)?.sourceLlm != true }
            withTimeoutOrNull(60_000L) {
                for (batch in pending.chunked(16)) PipoGraph.semanticIndexer.indexSelectionCandidates(batch)
            }
        }
        val accepted = eligible
            .filter { acceptsGoalConstraints(it, request, intent, "", enforceCatalog = true, enforceSelectionProfile = true, useTextSignals = false) }
            .mapTo(HashSet()) { TrackDedupe.songKey(it) }
        return recommendations - eligible.filter { TrackDedupe.songKey(it) in accepted }.toSet()
    }

    private fun contextFeedbackFor(intent: PetIntent): RecommendationFeedbackLog.RejectedContext =
        runCatching { PipoGraph.recommendationFeedbackLog.rejectedForIntent(intent) }
            .getOrDefault(RecommendationFeedbackLog.RejectedContext(emptySet(), emptySet()))

    private fun filterContextFeedback(tracks: List<NativeTrack>, intent: PetIntent): List<NativeTrack> {
        if (tracks.isEmpty()) return tracks
        val feedback = contextFeedbackFor(intent)
        return tracks.filterNot { feedback.contains(it) }
    }

    /** 近期（24h/7d）推荐过的沉底：池子够大时等于换一批新歌；池子太小时仍允许重复兜底。 */
    private fun demoteRecentlyRecommended(tracks: List<NativeTrack>): List<NativeTrack> {
        if (tracks.size <= 1) return tracks
        val recent = runCatching { PipoGraph.recommendationLog.recentContext() }.getOrNull() ?: return tracks
        if (recent.last24hTrackIds.isEmpty() && recent.last7dTrackIds.isEmpty() &&
            recent.last24hSourceKeys.isEmpty() && recent.last7dSourceKeys.isEmpty() &&
            recent.last24hRecordingIds.isEmpty() && recent.last7dRecordingIds.isEmpty()) return tracks
        val fresh = ArrayList<NativeTrack>(tracks.size)
        val weekStale = ArrayList<NativeTrack>()
        val dayStale = ArrayList<NativeTrack>()
        for (track in tracks) {
            when {
                wasRecentlyRecommended(track, recent, isDay = true) -> dayStale.add(track)
                wasRecentlyRecommended(track, recent, isDay = false) -> weekStale.add(track)
                else -> fresh.add(track)
            }
        }
        if (dayStale.isEmpty() && weekStale.isEmpty()) return tracks
        return fresh + weekStale + dayStale
    }

    private fun wasRecentlyRecommended(
        track: NativeTrack,
        recent: app.pipo.nativeapp.data.RecommendationLog.RecentContext,
        isDay: Boolean,
    ): Boolean {
        val ids = if (isDay) recent.last24hTrackIds else recent.last7dTrackIds
        val sourceKeys = if (isDay) recent.last24hSourceKeys else recent.last7dSourceKeys
        val recordingIds = if (isDay) recent.last24hRecordingIds else recent.last7dRecordingIds
        return track.neteaseId in ids || TrackDedupe.sourceKeys(track).any { it in sourceKeys } ||
            track.recordingId?.takeIf { it.isNotBlank() }?.let { it in recordingIds } == true
    }

    /** 已选择真实歌曲的直接提交复用同一个来源工厂，无需再次在线解析首批歌曲。 */
    suspend fun continuousSourceFor(
        action: PlannedAction.PlayRequest,
        plan: MusicTurnPlan,
        input: AgentTurnInput,
    ): ContinuousQueueSource? {
        if (action.mode == PlayMode.InsertNext) return null
        PipoGraph.trackSemanticStore.awaitLoaded()
        val localTracks = scopedTracksFor(action.primaryGoal.playlistName, loadLocalTracks())
        return continuousSourceFor(action, plan, input, localTracks, action.primaryGoal.playlistName.isBlank())
    }

    private fun continuousSourceFor(
        action: PlannedAction.PlayRequest,
        plan: MusicTurnPlan,
        input: AgentTurnInput,
        localTracks: List<NativeTrack>,
        allowOnline: Boolean,
    ): ContinuousQueueSource {
        // 首曲/必含/收尾属于首批编排，续播继续音乐范围，不能反复搜索同一首。
        val continuationAction = action.copy(
            mode = PlayMode.ReplaceQueue,
            target = null,
            primaryGoal = action.primaryGoal.copy(primaryTracks = emptyList(), mustInclude = emptyList(), closer = null),
        )
        val baseIntent = intentFor(continuationAction, plan, localTracks)
        val intent = baseIntent.copy(
            hardTracks = emptyList(),
            textTracks = emptyList(),
            textArtists = if (action.mode == PlayMode.PlayNow && baseIntent.hardArtists.isEmpty()) {
                mergeTextHints(baseIntent.textArtists, listOfNotNull(input.currentTrack?.artist))
            } else baseIntent.textArtists,
        )
        val artistKeys = intent.hardArtists
            .map(CommandTextSignals::normalizeForMatch)
            .filter { it.isNotBlank() }
        val artistScope = action.primaryGoal.artistScope
        if (action.primaryGoal.playlistName.isNotBlank()) {
            return guardedContinuousSource(action, intent, artistKeys, plan.userText, plan.plannerRaw) { exclusions, accepts ->
                val hardRejected = runCatching { PipoGraph.recommendationFeedbackLog.globallyRejected() }
                    .getOrDefault(RecommendationFeedbackLog.RejectedContext(emptySet(), emptySet()))
                val scoped = applyArtistScope(
                    tracks = localTracks,
                    artistKeys = artistKeys,
                    artistScope = artistScope,
                )
                val eligible = scoped.filter { track ->
                    !exclusions.excludes(track) && !hardRejected.contains(track) && accepts(track)
                }
                val ordered = PipoGraph.recommendationFeedbackLog.removals().deprioritize(eligible)
                TrackDedupe.capSameTitle(ordered).take(CONTINUATION_WANT_COUNT)
            }
        }
        val useTextSignals = !plan.plannerRaw.startsWith("tool_loop")
        val allowFunctional = !useTextSignals || FunctionalMusicFilter.mentionsFunctional(
            listOf(intent.queryText, plan.userText) + intent.hardGenres + intent.musicHintsGenres +
                intent.refStyles + intent.aiMainStyles,
        )
        val preferLatin = intent.hardLanguages.any { lang ->
            "英" in lang || lang.lowercase().startsWith("eng")
        }
        return guardedContinuousSource(action, intent, artistKeys, plan.userText, plan.plannerRaw) { exclusions, accepts ->
            val enabled = repository.settings.value.searchProviderIds
            val availableLocalTracks = localTracks.filter { track ->
                !exclusions.excludes(track) &&
                    (!multiProviderPlayback || track.musicSource?.providerId?.let { it in enabled } != false)
            }
            val removals = PipoGraph.recommendationFeedbackLog.removals()
            val local = localContinuation(intent, input, availableLocalTracks, artistScope, accepts, removals)
            if (!allowOnline || (!multiProviderPlayback && local.size >= CONTINUATION_WANT_COUNT &&
                    (artistScope != ArtistScope.Strict || coversArtists(local, artistKeys)))) {
                local
            } else {
                val seedQueries = buildContinuationSearchQueries(intent).ifEmpty {
                    // 新用户直接点歌可能既无画像也无风格条件。首曲歌手只作搜索线索，不限定整组。
                    listOfNotNull(input.currentTrack?.artist?.takeIf(String::isNotBlank))
                }
                val ranked = searchContinuation(
                    intent,
                    seedQueries,
                    artistScope,
                    artistKeys,
                    exclusions,
                    allowFunctional,
                    preferLatin,
                    intent.catalogAnchors,
                    accepts,
                    removals,
                    localCandidates = if (multiProviderPlayback) local else emptyList(),
                ).let { filterContextFeedback(it, intent) }
                if (multiProviderPlayback) ranked else takeWithinArtistScope(
                    tracks = mergeRankedRecommendations(local, ranked, intent, removals),
                    artistKeys = artistKeys,
                    artistScope = artistScope,
                    desired = CONTINUATION_WANT_COUNT,
                )
            }
        }
    }

    private fun guardedContinuousSource(
        action: PlannedAction.PlayRequest,
        intent: PetIntent,
        artistKeys: List<String>,
        userRequest: String,
        plannerRaw: String,
        fetcher: suspend (QueueContinuationExclusions, (NativeTrack) -> Boolean) -> List<NativeTrack>,
    ): ContinuousQueueSource {
        val goal = action.primaryGoal
        val strictArtists = goal.artistScope == ArtistScope.Strict && artistKeys.isNotEmpty()
        val acceptsArtist = recommendationArtistFilter(goal)

        fun accepts(track: NativeTrack): Boolean {
            if (!acceptsArtist(track)) return false
            if (!acceptsGoalConstraints(
                    track, action, intent, userRequest, enforceCatalog = true, enforceSelectionProfile = true,
                    useTextSignals = !plannerRaw.startsWith("tool_loop"),
                )) return false
            if (strictArtists && !exactArtistMatchesAny(track.artist, artistKeys)) return false
            return true
        }

        return GuardedContinuousQueueSource(
            allowDefaultFallback = false,
            acceptsTrack = ::accepts,
            // 前后台播放器都从 Main 调用续播；本地全库召回、排序和约束过滤
            // 必须离开播放器/UI 线程，不能让跳到队尾触发同步全库计算。
            fetcher = { exclusions ->
                withContext(Dispatchers.Default) { fetcher(exclusions, ::accepts) }
            },
            startAutomatically = goal.continuationPolicy.startsAutomatically,
            repeatCurrentTrack = goal.continuationPolicy.repeatsCurrentTrack,
            continuationSnapshot = AiQueueContinuationSnapshot(
                goal = goal,
                userText = userRequest,
                plannerRaw = plannerRaw,
            ),
        )
    }

    private fun recommendationArtistFilter(
        goal: MusicGoal,
        includeRequestedArtists: Boolean = false,
    ): (NativeTrack) -> Boolean {
        if (goal.playlistName.isNotBlank() || goal.catalogConstraint.isActive) return { true }
        // 搜索 seed、当前曲风和相似参考均不构成点名艺人。
        val namesPrimaryArtists = when (goal.selectionMode) {
            MusicSelectionMode.ArtistFocus -> true
            MusicSelectionMode.Unknown -> goal.referenceContext == ReferenceContext.None && !goal.useCurrentStyleAnchor
            else -> false
        }
        val primaryArtists = goal.primaryArtists
            .takeIf { namesPrimaryArtists && goal.artistScope != ArtistScope.Similar }.orEmpty()
        val requestedArtists = if (includeRequestedArtists) primaryArtists + goal.includeArtists else primaryArtists
        return { track -> !PipoGraph.userTaste.dislikesArtist(track.artist, requestedArtists) }
    }

    private fun acceptsGoalConstraints(
        track: NativeTrack,
        action: PlannedAction.PlayRequest,
        intent: PetIntent,
        userRequest: String,
        enforceCatalog: Boolean,
        enforceSelectionProfile: Boolean = false,
        useTextSignals: Boolean = true,
    ): Boolean {
        val goal = action.primaryGoal
        val excludedTerms = mergeTextHints(intent.avoidWords, intent.excludeTags, intent.aiAvoidStyles)
        if (useTextSignals && !FunctionalMusicFilter.acceptsCategory(track, userRequest)) return false
        if (goal.hardLanguages.isNotEmpty() &&
            constraintScorer.hardLanguageEvidence(track, goal.hardLanguages) == ConstraintEvidence.Mismatch
        ) return false
        if (goal.hardGenres.isNotEmpty() &&
            constraintScorer.hardGenreEvidence(track, goal.hardGenres) == ConstraintEvidence.Mismatch
        ) return false
        if (intent.excludeLanguages.isNotEmpty() &&
            constraintScorer.excludedLanguageEvidence(track, intent.excludeLanguages) == ConstraintEvidence.Match
        ) return false
        if (excludedTerms.isNotEmpty() &&
            constraintScorer.avoidEvidence(track, excludedTerms) == ConstraintEvidence.Match
        ) return false
        if (enforceCatalog && goal.catalogConstraint.isActive && !CatalogConstraintMatcher.matches(track, goal.catalogConstraint)) {
            return false
        }
        if (enforceSelectionProfile && hasSemanticSelection(intent)) {
            val profile = PipoGraph.trackSemanticStore.get(track.id)
                ?: PipoGraph.semanticIndexer.buildRuleBasedProfile(track, PipoGraph.audioFeaturesStore.get(track.id))
            if (!TagRecall.passesHardConstraints(profile, intent)) return false
        }
        return true
    }

    /** 标题+歌手以拉丁字母为主（粗粒度语言判定，仅用于排序偏好，不做硬过滤）。 */
    private fun titleMostlyLatin(track: NativeTrack): Boolean {
        val text = "${track.title} ${track.artist}"
        var latin = 0
        var cjk = 0
        for (ch in text) {
            when {
                ch in 'a'..'z' || ch in 'A'..'Z' -> latin++
                Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.HAN -> cjk++
            }
        }
        return latin > cjk
    }

    private suspend fun localContinuation(
        intent: PetIntent,
        input: AgentTurnInput,
        localTracks: List<NativeTrack>,
        artistScope: ArtistScope,
        accepts: (NativeTrack) -> Boolean,
        removals: RecommendationFeedbackLog.RemovalHistory,
    ): List<NativeTrack> {
        if (localTracks.isEmpty()) return emptyList()
        val eligible = rankForIntent(
            intent = intent,
            input = input,
            localTracks = localTracks,
            desired = CONTINUATION_LOCAL_POOL_COUNT,
            artistScope = artistScope,
            allowOnline = false,
            acceptsTrack = accepts,
            removals = removals,
        )
        val artistKeys = intent.hardArtists
            .map(CommandTextSignals::normalizeForMatch)
            .filter { it.isNotBlank() }
        val sampled = when {
            artistKeys.isNotEmpty() && artistScope != ArtistScope.Similar -> takeWithinArtistScope(
                tracks = eligible,
                artistKeys = artistKeys,
                artistScope = artistScope,
                desired = CONTINUATION_WANT_COUNT,
            )
            // 有明确风格/情绪/场景时按匹配度和品味继续选，不从低排名尾部随机抽歌。
            hasSemanticSelection(intent) -> diversifyByArtist(eligible, cap = 2).take(CONTINUATION_WANT_COUNT)
            else -> sampleContinuation(eligible, CONTINUATION_WANT_COUNT)
        }
        DiagnosticsLogStore.record(
            area = "ai_agent",
            event = "continuous_source_local_sample",
            fields = mapOf(
                "query" to intent.queryText.take(80),
                "languages" to intent.hardLanguages.joinToString(","),
                "availableCount" to localTracks.size,
                "rankedPoolCount" to eligible.size,
                "selectedCount" to sampled.size,
            ),
        )
        return sampled
    }

    private fun sampleContinuation(pool: List<NativeTrack>, wantCount: Int): List<NativeTrack> {
        if (pool.size <= wantCount) return pool
        val available = TrackDedupe.capSameTitle(pool).toMutableList()
        if (available.size <= wantCount) return available
        val rnd = java.util.Random()
        val out = ArrayList<NativeTrack>(wantCount)
        val artistCounts = HashMap<String, Int>()
        var guard = 0
        while (out.size < wantCount && available.isNotEmpty() && guard < pool.size * 3) {
            guard += 1
            val idx = weightedRankIndex(available.size, rnd)
            val track = available.removeAt(idx)
            val artistKey = firstArtistKey(track)
            val count = artistCounts[artistKey] ?: 0
            if (count >= 2 && available.size >= wantCount - out.size) continue
            out.add(track)
            artistCounts[artistKey] = count + 1
        }
        if (out.size < wantCount) {
            for (track in available.shuffled()) {
                out.add(track)
                if (out.size >= wantCount) break
            }
        }
        return out
    }

    private fun weightedRankIndex(size: Int, rnd: java.util.Random): Int {
        if (size <= 1) return 0
        var total = 0.0
        for (idx in 0 until size) {
            total += 1.0 / (1.0 + idx * 0.08)
        }
        var ticket = rnd.nextDouble() * total
        for (idx in 0 until size) {
            ticket -= 1.0 / (1.0 + idx * 0.08)
            if (ticket <= 0.0) return idx
        }
        return size - 1
    }

    private fun firstArtistKey(track: NativeTrack): String =
        track.artist.split("/", "&", ",", "、")
            .firstOrNull()
            ?.let(CommandTextSignals::normalizeForMatch)
            .orEmpty()

    private suspend fun searchContinuation(
        intent: PetIntent,
        seedQueries: List<String>,
        artistScope: ArtistScope,
        artistKeys: List<String>,
        exclusions: QueueContinuationExclusions,
        allowFunctional: Boolean,
        preferLatin: Boolean,
        catalogAnchors: List<String>,
        accepts: (NativeTrack) -> Boolean,
        removals: RecommendationFeedbackLog.RemovalHistory,
        localCandidates: List<NativeTrack>,
    ): List<NativeTrack> {
        val out = ArrayList<NativeTrack>()
        val seen = HashSet<String>()
        val poolTarget = maxOf(CONTINUATION_WANT_COUNT * 6, artistKeys.size * 8)
        val perQueryLimit = (poolTarget / seedQueries.size.coerceAtLeast(1)).coerceIn(8, CONTINUATION_SEARCH_LIMIT)
        val hardRejected = runCatching { PipoGraph.recommendationFeedbackLog.globallyRejected() }
            .getOrDefault(RecommendationFeedbackLog.RejectedContext(emptySet(), emptySet()))
        var searchedSuccessfully = false
        for (batch in seedQueries.chunked(3)) {
            if (out.size >= poolTarget &&
                (artistScope != ArtistScope.Strict || coversArtists(out, artistKeys))) break
            val hitsPerQuery = try {
                searchBatch(batch, limit = CONTINUATION_SEARCH_LIMIT, forContinuation = true)
            } catch (error: MusicSearchException) {
                if (!searchedSuccessfully && localCandidates.isEmpty()) throw error
                break
            }
            searchedSuccessfully = true
            for (hits in hitsPerQuery) {
                val scopedHits = when {
                    artistScope == ArtistScope.Strict && artistKeys.isNotEmpty() ->
                        hits.filter { artistMatchesAny(it.artist, artistKeys) }
                    artistScope == ArtistScope.Focus && artistKeys.isNotEmpty() ->
                        hits.sortedByDescending { if (artistMatchesAny(it.artist, artistKeys)) 1 else 0 }
                    else -> hits
                }
                var acceptedForQuery = 0
                for (track in scopedHits) {
                    if (exclusions.excludes(track)) continue
                    if (catalogAnchors.isNotEmpty() &&
                        !CatalogConstraintMatcher.matches(track, catalogAnchors)
                    ) {
                        continue
                    }
                    if (hardRejected.contains(track)) continue
                    // 续杯是无人值守的：情绪词搜索返回的助眠/养生流水线内容必须挡掉
                    //（点名歌手的结果放行），否则一次续杯就把电台灌满纯音乐。
                    if (!allowFunctional &&
                        FunctionalMusicFilter.isFunctional(track.title, track.artist) &&
                        !artistMatchesAny(track.artist, artistKeys)
                    ) {
                        continue
                    }
                    if (seen.add(TrackDedupe.songKey(track))) {
                        out.add(track)
                        acceptedForQuery++
                    }
                    if (acceptedForQuery >= perQueryLimit) break
                }
            }
        }
        if (out.isEmpty()) return localCandidates
        // Include saved songs in the same ranking pass instead of filling the queue with them first.
        if (localCandidates.isNotEmpty()) out.addAll(0, localCandidates)
        // 英文意图的电台：拉丁字面的结果优先（中文流行/功能性内容沉底），稳定分区不打乱组内顺序。
        if (preferLatin) {
            val (latin, other) = out.partition { titleMostlyLatin(it) }
            out.clear()
            out.addAll(latin)
            out.addAll(other)
        }
        val deduped = rerankOnlineCandidates(
            interleaveArtists(filterContextFeedback(TrackDedupe.dedupe(out), intent)),
            intent,
            maxOf(poolTarget, out.size),
            removals,
            minimumCount = CONTINUATION_WANT_COUNT,
            requiredArtists = if (artistScope == ArtistScope.Strict) artistKeys else emptyList(),
        )
        val eligible = deduped.filter(accepts)
        val ordered = if (artistScope == ArtistScope.Similar) diversifyByArtist(eligible) else eligible
        return takeWithinArtistScope(
            tracks = TrackDedupe.capRecommendationTitleFamily(demoteRecentlyRecommended(ordered)),
            artistKeys = artistKeys,
            artistScope = artistScope,
            desired = CONTINUATION_WANT_COUNT,
        ).ifEmpty { localCandidates }
    }

    private suspend fun buildContinuationSearchQueries(intent: PetIntent): List<String> {
        val out = buildSearchQueries(intent).toMutableList()
        val artists = (intent.hardArtists + intent.textArtists)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinctBy(CommandTextSignals::normalizeForMatch)
        val styleTerms = mergeTextHints(
            intent.hardGenres,
            intent.musicHintsGenres,
            intent.softMoods,
            intent.softScenes,
            intent.softTextures,
            intent.softQualityWords,
            intent.refStyles,
        )
        for (artist in artists.take(2)) {
            for (style in styleTerms.take(4)) {
                out.add("$artist $style")
            }
            intent.queryText.takeIf { it.isNotBlank() }?.let { out.add("$artist $it") }
        }
        return out
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinctBy(CommandTextSignals::normalizeForMatch)
            .take(maxOf(CONTINUATION_MAX_SEARCH_QUERIES, artists.size + 4))
    }

    private suspend fun buildSearchQueries(intent: PetIntent): List<String> {
        val out = mutableListOf<String>()
        val namedArtists = mergeTextHints(intent.hardArtists, intent.textArtists)
        // 为每位点名歌手保留独立查询，再安排目录、歌曲和风格查询。
        out.addAll(namedArtists)
        out.addAll(intent.catalogQueries)
        out.addAll(intent.catalogAnchors)
        for (track in intent.textTracks + intent.hardTracks) {
            val artist = (intent.textArtists + intent.hardArtists).firstOrNull().orEmpty()
            out.add(listOf(artist, track).filter { it.isNotBlank() }.joinToString(" "))
        }
        if (namedArtists.isEmpty() && intent.hardTracks.isEmpty() && intent.textTracks.isEmpty() &&
            intent.catalogAnchors.isEmpty() && intent.catalogQueries.isEmpty()) {
            val taste = PipoGraph.userTaste.snapshot(PipoGraph.library.peek())
            val preferred = taste.preferredArtists().filterNot { artist ->
                intent.excludeArtists.any { excluded ->
                    CommandTextSignals.normalizeForMatch(artist) == CommandTextSignals.normalizeForMatch(excluded)
                }
            }
            // 画像扩展候选，风格仍由同一个 intent 筛选；这里不增加艺人或语言硬约束。
            out.addAll(preferred)
            DiagnosticsLogStore.record("ai_agent", "taste_search_seeds", mapOf(
                "query" to intent.queryText.take(100), "artists" to preferred.joinToString("|"),
            ))
        }
        out.add(intent.queryText)
        out.addAll(intent.hardGenres)
        out.addAll(intent.musicHintsGenres)
        out.addAll(intent.softMoods)
        out.addAll(intent.softScenes)
        out.addAll(intent.softTextures)
        out.addAll(intent.softQualityWords)
        out.addAll(intent.refStyles)
        val artistPrefix = (intent.hardArtists + intent.textArtists).firstOrNull().orEmpty()
        val styleQuery = (intent.softMoods + intent.softScenes + intent.softTextures + intent.hardGenres)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        if (styleQuery.isNotBlank()) out.add(listOf(artistPrefix, styleQuery).filter { it.isNotBlank() }.joinToString(" "))
        return out.map { it.trim() }.filter { it.isNotBlank() }
            .distinctBy(CommandTextSignals::normalizeForMatch).take(maxOf(16, namedArtists.size + 4))
    }

    private fun mergeUnique(first: List<NativeTrack>, second: List<NativeTrack>): List<NativeTrack> {
        val out = ArrayList<NativeTrack>(first.size + second.size)
        val seen = HashSet<String>()
        for (track in first + second) {
            if (seen.add(TrackDedupe.songKey(track))) out.add(track)
        }
        return out
    }

    // 保留各来源既有排序，只在两个队首之间比较删歌偏好。本地与在线分值不直接混用。
    private fun mergeRankedRecommendations(
        local: List<NativeTrack>,
        online: List<NativeTrack>,
        intent: PetIntent,
        removals: RecommendationFeedbackLog.RemovalHistory,
    ): List<NativeTrack> {
        val seen = HashSet<String>()
        val primary = local.filter { seen.add(TrackDedupe.songKey(it)) }
        val supplemental = online.filter { seen.add(TrackDedupe.songKey(it)) }
        val namedTitles = (intent.hardTracks + intent.textTracks).map(TrackDedupe::normalizeTitle)
            .filterTo(HashSet()) { it.isNotEmpty() }
        fun penalty(track: NativeTrack): Double =
            if (namedTitles.isNotEmpty() && TrackDedupe.normalizeTitle(track.title) in namedTitles) 0.0
            else removals.penalty(track)
        return buildList {
            var nextLocal = 0
            var nextOnline = 0
            while (nextLocal < primary.size && nextOnline < supplemental.size) {
                if (penalty(primary[nextLocal]) <= penalty(supplemental[nextOnline])) add(primary[nextLocal++])
                else add(supplemental[nextOnline++])
            }
            addAll(primary.drop(nextLocal))
            addAll(supplemental.drop(nextOnline))
        }
    }

    private suspend fun resolveIncludedArtistTracks(
        includeArtists: List<String>,
        ranked: List<NativeTrack>,
        scopedTracks: List<NativeTrack>,
        allowOnline: Boolean,
        reservedTracks: List<NativeTrack>,
        acceptsTrack: (NativeTrack) -> Boolean,
        removals: RecommendationFeedbackLog.RemovalHistory,
    ): List<NativeTrack> {
        if (includeArtists.isEmpty()) return emptyList()
        val resolver = ArtistResolver(scopedTracks)
        val canonical = canonicalArtists(includeArtists, resolver).ifEmpty { includeArtists }
        val out = ArrayList<NativeTrack>()
        val seen = HashSet<String>()
        val rankedIds = ranked.mapTo(HashSet(), NativeTrack::id)
        var searchedSuccessfully = false
        var searchUnavailable = false
        for (artist in canonical) {
            val key = CommandTextSignals.normalizeForMatch(artist)
            if (key.isBlank()) continue
            if (reservedTracks.any { artistMatchesAny(it.artist, listOf(key)) }) continue
            fun eligible(track: NativeTrack): Boolean =
                TrackDedupe.songKey(track) !in seen &&
                    artistMatchesAny(track.artist, listOf(key)) &&
                    acceptsTrack(track)
            var local = ranked.firstOrNull(::eligible)
            var bestPenalty = local?.let(removals::penalty) ?: Double.POSITIVE_INFINITY
            if (bestPenalty > 0.0) {
                for (track in scopedTracks) {
                    if (track.id in rankedIds || !eligible(track)) continue
                    val penalty = removals.penalty(track)
                    if (penalty >= bestPenalty) continue
                    local = track
                    bestPenalty = penalty
                    if (penalty == 0.0) break
                }
            }
            val picked = local ?: if (allowOnline && !searchUnavailable) {
                try {
                    searchCandidates(artist, limit = 12).also { searchedSuccessfully = true }
                        .asSequence().filter(::eligible).minByOrNull(removals::penalty)
                } catch (error: MusicSearchException) {
                    if (!searchedSuccessfully && out.isEmpty()) throw error
                    searchUnavailable = true
                    null
                }
            } else {
                null
            }
            if (picked != null && seen.add(TrackDedupe.songKey(picked))) out.add(picked)
        }
        return out
    }

    private suspend fun resolveTrackRequirements(
        requirements: List<TrackRequirement>,
        scopedTracks: List<NativeTrack>,
        allowOnline: Boolean,
        acceptsTrack: (TrackRequirement, NativeTrack) -> Boolean,
    ): List<ResolvedRequirement> = coroutineScope {
        requirements.map { requirement ->
            async {
                trackResolver.resolve(
                    requirement,
                    scopedTracks,
                    allowOnline = allowOnline,
                    acceptsTrack = { track -> acceptsTrack(requirement, track) },
                ).track?.let { ResolvedRequirement(requirement, it) }
            }
        }.awaitAll().filterNotNull()
    }

    /**
     * 先为所有可解析硬项预留槽位，之后才取推荐填充，避免一次次截断把收尾或必含艺人挤出队列。
     * 主曲在开头，收尾曲固定在末尾；其它硬项放在中段附近。
     */
    private fun assembleReplaceQueue(
        recommendations: List<NativeTrack>,
        primary: List<ResolvedRequirement>,
        required: List<ResolvedRequirement>,
        includedArtistTracks: List<NativeTrack>,
        desired: Int,
    ): List<NativeTrack> {
        if (desired <= 0) return emptyList()
        fun unique(tracks: List<NativeTrack>): List<NativeTrack> {
            val seen = HashSet<String>()
            return tracks.filter { seen.add(TrackDedupe.songKey(it)) }
        }

        val closerTracks = unique(
            required.filter { it.requirement.placement == TrackPlacement.Closer }.map(ResolvedRequirement::track),
        )
        val closerKeys = closerTracks.mapTo(HashSet()) { TrackDedupe.songKey(it) }
        val primaryTracks = unique(primary.map(ResolvedRequirement::track))
            .filterNot { TrackDedupe.songKey(it) in closerKeys }
        val primaryKeys = primaryTracks.mapTo(HashSet()) { TrackDedupe.songKey(it) }
        val middleTracks = unique(
            required.filterNot { it.requirement.placement == TrackPlacement.Closer }.map(ResolvedRequirement::track) +
                includedArtistTracks,
        ).filterNot { TrackDedupe.songKey(it) in closerKeys || TrackDedupe.songKey(it) in primaryKeys }
        val hardKeys = closerKeys + primaryKeys + middleTracks.mapTo(HashSet()) { TrackDedupe.songKey(it) }
        val recommendationsWithoutHardItems = unique(recommendations)
            .filterNot { TrackDedupe.songKey(it) in hardKeys }
        val nonCloserCapacity = (desired - closerTracks.size).coerceAtLeast(0)
        val midpoint = nonCloserCapacity / 2
        val fillerCapacity = (desired - hardKeys.size).coerceAtLeast(0)
        val beforeMiddleCapacity = minOf((midpoint - primaryTracks.size).coerceAtLeast(0), fillerCapacity)
        val beforeMiddle = recommendationsWithoutHardItems.take(beforeMiddleCapacity)
        val remainingCapacity = (fillerCapacity - beforeMiddle.size).coerceAtLeast(0)
        val afterMiddle = recommendationsWithoutHardItems.drop(beforeMiddle.size).take(remainingCapacity)
        return (primaryTracks + beforeMiddle + middleTracks + afterMiddle)
            .take(nonCloserCapacity)
            .plus(closerTracks.take(desired))
            .take(desired)
    }

    private fun buildSummary(plan: MusicTurnPlan, actions: List<PlannedAction>): String {
        val play = actions.filterIsInstance<PlannedAction.PlayTracks>()
        return buildString {
            append("actions=").append(actions.size)
            append(";playActions=").append(play.size)
            append(";tracks=").append(play.sumOf { it.tracks.size })
            val structured = plan.plannerRaw.startsWith("tool_loop")
            val firstPlay = play.firstOrNull()
            val includeTitle = if (structured) {
                firstPlay?.primaryGoal?.mustInclude?.firstOrNull()?.title
            } else {
                CommandTextSignals.includedTrackTitle(plan.userText)
            }
            val includeArtists = if (structured) {
                firstPlay?.primaryGoal?.includeArtists.orEmpty()
            } else {
                CommandTextSignals.includedArtistHints(plan.userText)
            }
            val closerTitle = if (structured) {
                firstPlay?.primaryGoal?.closer?.title
            } else {
                CommandTextSignals.closerTrackTitle(plan.userText)
            }
            if (!includeTitle.isNullOrBlank()) append(";mustInclude=").append(includeTitle)
            if (includeArtists.isNotEmpty()) append(";includeArtists=").append(includeArtists.joinToString("/"))
            if (!closerTitle.isNullOrBlank()) append(";closer=").append(closerTitle)
        }
    }

    private fun missingRequirements(plan: MusicTurnPlan, actions: List<PlannedAction>): List<String> {
        val tracks = actions.filterIsInstance<PlannedAction.PlayTracks>().flatMap { it.tracks }
        val play = actions.filterIsInstance<PlannedAction.PlayTracks>().firstOrNull()
        val missing = mutableListOf<String>()
        play?.primaryGoal?.primaryTracks.orEmpty().forEach { requirement ->
            if (tracks.none { CommandTextSignals.normalizeForMatch(it.title) == CommandTextSignals.normalizeForMatch(requirement.title) &&
                    (requirement.artist.isNullOrBlank() || artistMatchesAny(it.artist,
                        listOf(CommandTextSignals.normalizeForMatch(requirement.artist)))) }) {
                missing.add("primaryTrack:" + listOfNotNull(requirement.artist, requirement.title).joinToString(" - "))
            }
        }
        val structured = plan.plannerRaw.startsWith("tool_loop")
        val includeTitle = if (structured) {
            play?.primaryGoal?.mustInclude?.firstOrNull()?.title
        } else {
            CommandTextSignals.includedTrackTitle(plan.userText)
        }
        val includeArtists = if (structured) {
            play?.primaryGoal?.includeArtists.orEmpty()
        } else {
            CommandTextSignals.includedArtistHints(plan.userText)
        }
        val closerTitle = if (structured) {
            play?.primaryGoal?.closer?.title
        } else {
            CommandTextSignals.closerTrackTitle(plan.userText)
        }
        if (!includeTitle.isNullOrBlank() && tracks.none { titleMatches(it.title, includeTitle) }) {
            missing.add("mustInclude:$includeTitle")
        }
        includeArtists.forEach { artist ->
            val key = CommandTextSignals.normalizeForMatch(artist)
            if (key.isNotBlank() && tracks.none { artistMatchesAny(it.artist, listOf(key)) }) {
                missing.add("includeArtist:$artist")
            }
        }
        if (!closerTitle.isNullOrBlank() && tracks.none { titleMatches(it.title, closerTitle) }) {
            missing.add("closer:$closerTitle")
        }
        return missing
    }

    private fun structuredSearchQuery(action: PlannedAction.PlayRequest): String {
        val goal = action.primaryGoal
        return listOf(
            action.target?.let { listOfNotNull(it.artist, it.title).joinToString(" ") },
            goal.primaryTracks.firstOrNull()?.let { listOfNotNull(it.artist, it.title).joinToString(" ") },
            goal.primaryArtists.joinToString(" ").takeIf { it.isNotBlank() },
            goal.hardGenres.joinToString(" ").takeIf { it.isNotBlank() },
            goal.softMoods.joinToString(" ").takeIf { it.isNotBlank() },
            goal.softScenes.joinToString(" ").takeIf { it.isNotBlank() },
        ).firstOrNull { !it.isNullOrBlank() }.orEmpty()
    }

    private fun diversifyByArtist(tracks: List<NativeTrack>, cap: Int = 3): List<NativeTrack> {
        val counts = HashMap<String, Int>()
        val primary = ArrayList<NativeTrack>()
        val overflow = ArrayList<NativeTrack>()
        for (track in tracks) {
            val key = CommandTextSignals.normalizeForMatch(track.artist)
            val count = counts[key] ?: 0
            counts[key] = count + 1
            if (count < cap) primary.add(track) else overflow.add(track)
        }
        return primary + overflow
    }

    private fun applyArtistScope(
        tracks: List<NativeTrack>,
        artistKeys: List<String>,
        artistScope: ArtistScope,
    ): List<NativeTrack> {
        if (artistKeys.isEmpty()) return tracks
        return when (artistScope) {
            ArtistScope.Strict -> tracks.filter { track -> artistMatchesAny(track.artist, artistKeys) }
            ArtistScope.Focus -> {
                val primary = tracks.filter { track -> artistMatchesAny(track.artist, artistKeys) }
                val rest = tracks.filterNot { track -> artistMatchesAny(track.artist, artistKeys) }
                primary + rest
            }
            ArtistScope.Similar -> tracks
        }
    }

    private fun takeWithinArtistScope(
        tracks: List<NativeTrack>,
        artistKeys: List<String>,
        artistScope: ArtistScope,
        desired: Int,
    ): List<NativeTrack> {
        if (desired <= 0) return emptyList()
        if (artistKeys.isEmpty()) return tracks.take(desired)
        return when (artistScope) {
            ArtistScope.Strict -> {
                val scoped = tracks.filter { track -> artistMatchesAny(track.artist, artistKeys) }
                val covered = HashSet<String>()
                val representatives = ArrayList<NativeTrack>()
                for (artist in artistKeys) {
                    if (artist in covered) continue
                    val track = scoped.firstOrNull { artistMatchesAny(it.artist, listOf(artist)) } ?: continue
                    representatives.add(track)
                    covered.addAll(artistKeys.filter { artistMatchesAny(track.artist, listOf(it)) })
                }
                val keys = representatives.mapTo(HashSet()) { TrackDedupe.songKey(it) }
                (representatives + scoped.filterNot { TrackDedupe.songKey(it) in keys }).take(desired)
            }
            ArtistScope.Focus -> takeArtistFocus(tracks, artistKeys, desired)
            ArtistScope.Similar -> tracks.take(desired)
        }
    }

    private fun coversArtists(tracks: List<NativeTrack>, artists: List<String>): Boolean =
        artists.all { artist -> tracks.any { artistMatchesAny(it.artist, listOf(artist)) } }

    private fun interleaveArtists(tracks: List<NativeTrack>): List<NativeTrack> {
        val groups = tracks.groupBy(::firstArtistKey).values.toList()
        return buildList {
            for (index in 0 until (groups.maxOfOrNull { it.size } ?: 0)) {
                groups.forEach { it.getOrNull(index)?.let(::add) }
            }
        }
    }

    /**
     * Focus 允许少量同味艺人，但提交的任意前缀至少保持 70% 目标艺人。
     * 目标艺人不足时宁可返回更短列表触发在线补齐，也不拿无关歌曲凑满。
     */
    private fun takeArtistFocus(
        tracks: List<NativeTrack>,
        artistKeys: List<String>,
        desired: Int,
    ): List<NativeTrack> {
        val primary = tracks.filter { artistMatchesAny(it.artist, artistKeys) }
        if (primary.isEmpty()) return emptyList()
        val rest = tracks.filterNot { artistMatchesAny(it.artist, artistKeys) }
        val requiredPrimary = (
            desired * ARTIST_FOCUS_MIN_NUMERATOR + ARTIST_FOCUS_MIN_DENOMINATOR - 1
            ) / ARTIST_FOCUS_MIN_DENOMINATOR
        val primaryHead = primary.take(requiredPrimary.coerceAtMost(desired))
        val maxRestForRatio = primaryHead.size *
            (ARTIST_FOCUS_MIN_DENOMINATOR - ARTIST_FOCUS_MIN_NUMERATOR) /
            ARTIST_FOCUS_MIN_NUMERATOR
        val restHead = rest.take(minOf(desired - primaryHead.size, maxRestForRatio))
        val extraPrimary = primary
            .drop(primaryHead.size)
            .take(desired - primaryHead.size - restHead.size)
        return primaryHead + restHead + extraPrimary
    }

    private fun artistMatchesAny(actualRaw: String, artistKeys: List<String>): Boolean =
        ArtistResolver.matchesAnyCredit(actualRaw, artistKeys)

    private fun exactArtistMatchesAny(actualRaw: String, artistKeys: List<String>): Boolean =
        artistMatchesAny(actualRaw, artistKeys)

    private fun titleMatches(leftRaw: String, rightRaw: String): Boolean {
        val left = CommandTextSignals.normalizeForMatch(leftRaw)
        val right = CommandTextSignals.normalizeForMatch(rightRaw)
        return right.isNotBlank() && (left == right || left.contains(right) || right.contains(left))
    }

    private fun looksLikeLanguage(value: String): Boolean =
        listOf("韩语", "国语", "粤语", "英文", "日语", "中文", "korean", "mandarin", "cantonese", "english", "japanese")
            .any { it in value.lowercase() }

    private fun canonicalArtists(raw: List<String>, resolver: ArtistResolver): List<String> {
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (artist in raw) {
            val canonical = resolver.resolve(artist).canonical.trim()
            if (canonical.isNotBlank() && seen.add(CommandTextSignals.normalizeForMatch(canonical))) {
                out.add(canonical)
            }
        }
        return out
    }

    private fun mergeTextHints(vararg groups: List<String>): List<String> {
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (group in groups) {
            for (value in group) {
                val trimmed = value.trim()
                if (trimmed.isNotBlank() && seen.add(CommandTextSignals.normalizeForMatch(trimmed))) {
                    out.add(trimmed)
                }
            }
        }
        return out
    }

    private fun genreHints(text: String): List<String> {
        val lower = text.lowercase()
        val out = mutableListOf<String>()
        if ("r&b" in lower || "rnb" in lower || "节奏布鲁斯" in lower) out.add("r&b")
        if ("摇滚" in text || "rock" in lower) out.add("rock")
        if ("民谣" in text || "folk" in lower) out.add("folk")
        if ("爵士" in text || "jazz" in lower) out.add("jazz")
        if ("电子" in text || "电音" in text || "electronic" in lower || "edm" in lower || "dance" in lower) out.add("electronic")
        if ("嘻哈" in text || "说唱" in text || "hiphop" in lower || "hip-hop" in lower || "rap" in lower) out.add("hip-hop")
        if ("流行" in text || "pop" in lower) out.add("pop")
        if ("citypop" in lower || "city pop" in lower || "城市流行" in text) out.add("city pop")
        if ("独立" in text || "indie" in lower) out.add("indie")
        if ("粤语" in text || "cantopop" in lower) out.add("cantopop")
        return out.distinct()
    }

}

data class ResolutionResult(
    val plan: MusicTurnPlan,
    val summary: String,
    val missingRequirements: List<String>,
)

private data class ResolvedRequirement(
    val requirement: TrackRequirement,
    val track: NativeTrack,
)
