package app.pipo.nativeapp.data.agent.queue

import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.agent.domain.ArtistScope
import app.pipo.nativeapp.data.agent.domain.MusicGoal
import app.pipo.nativeapp.data.agent.domain.MusicSelectionMode
import app.pipo.nativeapp.data.agent.domain.PlannedAction
import app.pipo.nativeapp.data.agent.domain.PlayMode
import app.pipo.nativeapp.data.agent.domain.QueueValidation
import app.pipo.nativeapp.data.agent.domain.QueueRequirementIssue
import app.pipo.nativeapp.data.agent.domain.TrackRequirement
import app.pipo.nativeapp.data.agent.normalize.CatalogConstraintMatcher
import app.pipo.nativeapp.data.agent.normalize.CommandTextSignals
import app.pipo.nativeapp.data.agent.resolve.ArtistResolver
import app.pipo.nativeapp.data.agent.resolve.TrackResolver

class QueueValidator(
    private val metadataForTrack: (NativeTrack) -> TrackConstraintMetadata = ConstraintScorer::pipoMetadata,
    private val constraintScorer: ConstraintScorer = ConstraintScorer(metadataForTrack),
) {
    @Suppress("UNUSED_PARAMETER")
    fun validateStructured(actions: List<PlannedAction>, userText: String = ""): QueueValidation {
        val validations = actions.filterIsInstance<PlannedAction.PlayTracks>().map(::validateStructuredPlay)
        return QueueValidation(
            passed = validations.all { it.passed },
            messages = validations.flatMap { it.messages }.distinct(),
            primarySatisfied = validations.all { it.primarySatisfied },
            mustIncludeSatisfied = validations.all { it.mustIncludeSatisfied },
            closerSatisfied = validations.all { it.closerSatisfied },
            missingRequirements = validations.flatMap { it.missingRequirements },
            matchedAcceptedIds = validations.flatMap { it.matchedAcceptedIds }.distinct(),
        )
    }

    private fun validateStructuredPlay(play: PlannedAction.PlayTracks): QueueValidation {
        val tracks = play.tracks
        val goal = play.primaryGoal
        val includeRequirements = goal.mustInclude
        val closer = goal.closer
        val requiredArtists = goal.primaryArtists
        val artistScope = goal.artistScope
        val excludeTerms = goal.excludeTerms + goal.styleProfile.avoidTags + goal.aiAvoidStyles
        val messages = mutableListOf<String>()
        if (play.resolutionIssues.isNotEmpty()) {
            messages.add("track_resolution_failed:" + play.resolutionIssues.joinToString("|") { "${it.requirement.title}:${it.stage}" })
        }
        play.desiredCount?.let { desired ->
            if (desired <= 0 || tracks.size != desired) messages.add("track_count_mismatch:${tracks.size}/$desired")
        }
        var primarySatisfied = true
        var mustIncludeSatisfied = true
        var closerSatisfied = true
        val catalogSatisfied = validateCatalogScope(play, messages)
        val hardSemanticsSatisfied = validateHardSemanticConstraints(tracks, goal, messages)

        validateStructuredTarget(play, messages)

        val primaryTracks = goal.primaryTracks
        if (goal.selectionMode == MusicSelectionMode.ExactTrack) {
            val expectedCount = primaryTracks.size.takeIf { it > 0 } ?: if (play.target != null) 1 else 0
            if (expectedCount == 0) messages.add("exact_track_target_missing")
            if (tracks.size != expectedCount) messages.add("exact_track_count_mismatch:${tracks.size}/$expectedCount")
        }
        if (primaryTracks.isNotEmpty()) {
            val missing = primaryTracks.filterIndexed { index, requirement ->
                tracks.getOrNull(index)?.let { requirementMatches(it, requirement) } != true
            }
            if (missing.isNotEmpty()) {
                messages.add("primary_tracks_missing_or_out_of_order:" + missing.joinToString("|") { it.title })
                primarySatisfied = false
            }
        }

        if (requiredArtists.isNotEmpty()) {
            val exceptions = includeRequirements + listOfNotNull(closer)
            primarySatisfied = primarySatisfied && validateArtistScope(
                tracks = tracks,
                requiredArtists = requiredArtists,
                artistScope = artistScope,
                exceptions = exceptions,
                messages = messages,
            )
        }
        includeRequirements.forEach { requirement ->
            val hit = tracks.any { requirementMatches(it, requirement) }
            if (!hit) {
                messages.add("must_include_missed")
                mustIncludeSatisfied = false
            }
        }
        if (closer != null && play.mode != PlayMode.InsertNext) {
            closerSatisfied = tracks.lastOrNull()?.let { requirementMatches(it, closer) } == true
            if (!closerSatisfied) messages.add("closer_missed")
        }
        if (excludeTerms.isNotEmpty() && tracks.any { constraintScorer.hitsAvoidTerm(it, excludeTerms) }) {
            messages.add("exclude_term_hit")
        }
        if (goal.styleProfile.energy == "low" && openingTooHighEnergy(tracks.firstOrNull())) {
            messages.add("opening_energy_too_high")
        }
        return QueueValidation(
            passed = primarySatisfied && mustIncludeSatisfied && closerSatisfied && catalogSatisfied && hardSemanticsSatisfied &&
                messages.none(::isBlockingMessage),
            messages = messages.distinct(),
            primarySatisfied = primarySatisfied,
            mustIncludeSatisfied = mustIncludeSatisfied,
            closerSatisfied = closerSatisfied,
        ).withRequirementEvidence(
            tracks, play.target, primaryTracks, includeRequirements,
            closer.takeUnless { play.mode == PlayMode.InsertNext },
            orderedPrimary = true,
        ).let { validation ->
            validation.copy(missingRequirements = (play.resolutionIssues + validation.missingRequirements)
                .distinctBy { it.requirement to it.placement })
        }
    }

    fun validate(userText: String, actions: List<PlannedAction>): QueueValidation {
        val play = actions.filterIsInstance<PlannedAction.PlayTracks>().firstOrNull()
        val tracks = play?.tracks.orEmpty()
        val includeTitle = CommandTextSignals.includedTrackTitle(userText)
        val closerTitle = CommandTextSignals.closerTrackTitle(userText)
        val requiredArtists = play?.primaryGoal?.primaryArtists
            ?.takeIf { it.isNotEmpty() }
            ?: CommandTextSignals.primaryArtistHints(userText)
        val artistScope = play?.primaryGoal?.artistScope ?: CommandTextSignals.artistScope(userText)
        val excludeTerms = CommandTextSignals.excludeTerms(userText)
        val excludedLanguages = CommandTextSignals.languageExcludes(userText)
        val includedLanguages = CommandTextSignals.languageIncludes(userText, excludeTerms)
        val energyHint = CommandTextSignals.energyHint(userText)
        val messages = mutableListOf<String>()
        if (tracks.any { !app.pipo.nativeapp.data.FunctionalMusicFilter.acceptsCategory(it, userText) }) messages.add("religious_category_not_requested")
        var primarySatisfied = true
        var mustIncludeSatisfied = true
        var closerSatisfied = true
        val catalogSatisfied = validateCatalogScope(play, messages)
        val hardSemanticsSatisfied = validateHardSemanticConstraints(tracks, play?.primaryGoal, messages)

        validateDirectTarget(userText, play, messages)

        val primaryTracks = play?.primaryGoal?.primaryTracks.orEmpty()
        if (primaryTracks.isNotEmpty() && play != null) {
            val missing = primaryTracks.filter { requirement ->
                tracks.none { requirementMatches(it, requirement) }
            }
            if (missing.isNotEmpty()) {
                messages.add("primary_tracks_missed:" + missing.take(3).joinToString("|") { it.title })
                primarySatisfied = false
            }
        }

        if (requiredArtists.isNotEmpty() && play != null) {
            val exceptions = play.primaryGoal.mustInclude + listOfNotNull(play.primaryGoal.closer)
            primarySatisfied = primarySatisfied && validateArtistScope(
                tracks = tracks,
                requiredArtists = requiredArtists,
                artistScope = artistScope,
                exceptions = exceptions,
                messages = messages,
            )
        }
        if (!includeTitle.isNullOrBlank() && play != null) {
            mustIncludeSatisfied = tracks.any { titleMatches(it, includeTitle) }
            if (!mustIncludeSatisfied) messages.add("must_include_missed")
            if (mustIncludeSatisfied && play.mode == PlayMode.ReplaceQueue && tracks.firstOrNull()?.let { titleMatches(it, includeTitle) } == true) {
                messages.add("must_include_at_head")
            }
        }
        if (!closerTitle.isNullOrBlank() && play?.mode != PlayMode.InsertNext && tracks.isNotEmpty()) {
            closerSatisfied = titleMatches(tracks.last(), closerTitle)
            if (!closerSatisfied) messages.add("closer_missed")
        }
        if (excludeTerms.isNotEmpty() && tracks.any { constraintScorer.hitsAvoidTerm(it, excludeTerms) }) {
            messages.add("exclude_term_hit")
        }
        if (excludedLanguages.isNotEmpty() && tracks.any { trackLanguage(it) in excludedLanguages }) {
            messages.add("exclude_language_hit")
        }
        if (energyHint == "low" && openingTooHighEnergy(tracks.firstOrNull())) {
            messages.add("opening_energy_too_high")
        }
        if (includedLanguages.size >= 2 && CommandTextSignals.normalizeCommandText(userText).contains("穿插") &&
            languageAlternationBroken(tracks, includedLanguages)
        ) {
            messages.add("language_interleave_weak")
        }
        return QueueValidation(
            passed = primarySatisfied && mustIncludeSatisfied && closerSatisfied && catalogSatisfied && hardSemanticsSatisfied &&
                messages.none(::isBlockingMessage),
            messages = messages,
            primarySatisfied = primarySatisfied,
            mustIncludeSatisfied = mustIncludeSatisfied,
            closerSatisfied = closerSatisfied,
        ).withRequirementEvidence(
            tracks, directTarget(userText, play), primaryTracks,
            listOfNotNull(includeTitle?.let { TrackRequirement(it) }),
            closerTitle?.takeUnless { play?.mode == PlayMode.InsertNext || tracks.isEmpty() }?.let { TrackRequirement(it) },
        )
    }

    private fun QueueValidation.withRequirementEvidence(
        tracks: List<NativeTrack>,
        target: TrackRequirement?,
        primary: List<TrackRequirement>,
        included: List<TrackRequirement>,
        closer: TrackRequirement?,
        orderedPrimary: Boolean = false,
    ): QueueValidation {
        if (passed) return this
        val missing = mutableListOf<QueueRequirementIssue>()
        val matched = linkedSetOf<String>()
        fun check(requirement: TrackRequirement, placement: String, eligible: List<NativeTrack>) {
            val matches = eligible.filter { requirementMatches(it, requirement) }
            if (matches.isNotEmpty()) {
                matched.addAll(matches.map { it.id })
                return
            }
            val wrongPosition = tracks.filter { requirementMatches(it, requirement) }
            val sameTitle = tracks.filter { titleMatches(it, requirement.title) }
            val relatedVersions = tracks.filter { track ->
                val actual = versionBaseKey(track.title)
                actual.isNotBlank() && actual == versionBaseKey(requirement.title)
            }
            val (stage, candidates) = when {
                wrongPosition.isNotEmpty() -> "position_mismatch" to (wrongPosition + eligible)
                sameTitle.isNotEmpty() -> "artist_mismatch" to sameTitle
                relatedVersions.isNotEmpty() -> "version_mismatch" to relatedVersions
                else -> "title_not_found" to (eligible.ifEmpty { tracks })
            }
            missing.add(QueueRequirementIssue(requirement, placement, stage, candidates.distinctBy { it.id }.take(3)))
        }
        target?.let { check(it, "target", tracks.take(1)) }
        primary.forEachIndexed { index, requirement ->
            check(requirement, if (orderedPrimary) "primary[$index]" else "primary", if (orderedPrimary) tracks.drop(index).take(1) else tracks)
        }
        included.forEach { check(it, "must_include", tracks) }
        closer?.let { check(it, "closer", tracks.takeLast(1)) }
        return copy(missingRequirements = missing, matchedAcceptedIds = matched.take(32))
    }

    // Used for evidence only. Removing a version suffix here never accepts a track.
    private fun versionBaseKey(title: String): String =
        CommandTextSignals.normalizeForMatch(title.replace(VERSION_SUFFIX, ""))

    private fun directTarget(userText: String, play: PlannedAction.PlayTracks?): TrackRequirement? {
        if (play == null) return null
        return when (play.mode) {
            PlayMode.PlayNow -> CommandTextSignals.artistTrackTarget(userText) ?: CommandTextSignals.connectiveLeadTrack(userText)
            // Only parse a direct title for a single-track insertion.
            PlayMode.InsertNext -> if (play.tracks.size > 1) null else CommandTextSignals.insertNextTrack(userText)
            PlayMode.ReplaceQueue -> null
        }
    }

    private fun validateDirectTarget(
        userText: String,
        play: PlannedAction.PlayTracks?,
        messages: MutableList<String>,
    ) {
        if (play == null) return
        val target = directTarget(userText, play)
        val first = play.tracks.firstOrNull()
        if (target != null && first?.let { requirementMatches(it, target) } != true) {
            messages.add(if (play.mode == PlayMode.InsertNext) "insert_target_missed" else "direct_target_missed")
        }
    }

    private fun validateStructuredTarget(
        play: PlannedAction.PlayTracks?,
        messages: MutableList<String>,
    ) {
        if (play == null) return
        val target = play.target
        val first = play.tracks.firstOrNull()
        if (target != null && first?.let { requirementMatches(it, target) } != true) {
            messages.add(if (play.mode == PlayMode.InsertNext) "insert_target_missed" else "direct_target_missed")
        }
    }

    private fun validateCatalogScope(
        play: PlannedAction.PlayTracks?,
        messages: MutableList<String>,
    ): Boolean {
        if (play == null) return true
        val constraint = play.primaryGoal.catalogConstraint
        if (!constraint.isActive) return true

        // catalog 约束描述主集合；用户明确额外要求“带上/收尾”的曲目可以越出该集合。
        // target / primaryTracks 仍属于主请求，必须接受同一作品归属校验，不能借点名绕过版本。
        val exceptionRequirements = play.primaryGoal.mustInclude + listOfNotNull(play.primaryGoal.closer)
        val catalogTracks = play.tracks.filterNot { track ->
            exceptionRequirements.any { requirement -> requirementMatches(track, requirement) }
        }
        if (catalogTracks.isEmpty()) {
            messages.add("catalog_scope_empty:${constraint.name.take(48)}")
            return false
        }
        val (matched, total) = CatalogConstraintMatcher.coverage(catalogTracks, constraint)
        if (matched != total) {
            val mismatched = catalogTracks
                .filterNot { CatalogConstraintMatcher.matches(it, constraint) }
                .take(3)
                .joinToString("|") { "${it.title}-${it.artist}" }
            messages.add("catalog_scope_mismatch:$matched/$total:$mismatched")
            return false
        }
        return true
    }

    private fun validateHardSemanticConstraints(
        tracks: List<NativeTrack>,
        goal: MusicGoal?,
        messages: MutableList<String>,
    ): Boolean {
        if (goal == null) return true
        val languageSatisfied = validateHardEvidence(
            tracks = tracks,
            required = goal.hardLanguages,
            label = "hard_language",
            evidenceFor = constraintScorer::hardLanguageEvidence,
            messages = messages,
        )
        val genreSatisfied = validateHardEvidence(
            tracks = tracks,
            required = goal.hardGenres,
            label = "hard_genre",
            evidenceFor = constraintScorer::hardGenreEvidence,
            messages = messages,
        )
        return languageSatisfied && genreSatisfied
    }

    private fun validateHardEvidence(
        tracks: List<NativeTrack>,
        required: List<String>,
        label: String,
        evidenceFor: (NativeTrack, List<String>) -> ConstraintEvidence,
        messages: MutableList<String>,
    ): Boolean {
        if (required.isEmpty()) return true
        val evidence = tracks.map { evidenceFor(it, required) }
        if (evidence.isNotEmpty() && evidence.all { it == ConstraintEvidence.Match }) return true
        val unknown = evidence.count { it == ConstraintEvidence.Unknown }
        if (unknown > 0 || evidence.isEmpty()) {
            messages.add("${label}_unknown:$unknown/${tracks.size}")
        }
        val mismatched = evidence.count { it == ConstraintEvidence.Mismatch }
        if (mismatched > 0) messages.add("${label}_mismatch:$mismatched/${tracks.size}")
        return false
    }

    private fun titleMatches(track: NativeTrack, title: String): Boolean {
        return CommandTextSignals.trackTitleMatches(track.title, title)
    }

    private fun requirementMatches(track: NativeTrack, requirement: TrackRequirement): Boolean =
        TrackResolver.matchesRequirement(track, requirement)

    private fun validateArtistScope(
        tracks: List<NativeTrack>,
        requiredArtists: List<String>,
        artistScope: ArtistScope,
        exceptions: List<TrackRequirement>,
        messages: MutableList<String>,
    ): Boolean {
        if (requiredArtists.isEmpty()) return true
        val artistKeys = requiredArtists
            .map(CommandTextSignals::normalizeForMatch)
            .filter { it.isNotBlank() }
        val scopedTracks = tracks.filterNot { track -> exceptions.any { requirementMatches(track, it) } }
        return when (artistScope) {
            ArtistScope.Strict -> {
                val illegal = scopedTracks.filterNot { artistMatchesAny(it.artist, artistKeys) }
                val missing = artistKeys.filterNot { expected ->
                    tracks.any { track -> artistMatchesAny(track.artist, listOf(expected)) }
                }
                if (illegal.isNotEmpty()) {
                    messages.add(
                        "strict_artist_scope_violated:" +
                            illegal.take(3).joinToString("|") { "${it.title}-${it.artist}" },
                    )
                }
                if (missing.isNotEmpty()) {
                    messages.add("strict_artist_coverage_missing:" + missing.take(3).joinToString("|"))
                }
                illegal.isEmpty() && missing.isEmpty()
            }
            ArtistScope.Focus -> {
                val hit = scopedTracks.count { artistMatchesAny(it.artist, artistKeys) }
                val ratio = hit.toDouble() / scopedTracks.size.coerceAtLeast(1).toDouble()
                if (ratio < 0.7) {
                    messages.add("focus_artist_ratio_low:$hit/${scopedTracks.size}")
                }
                ratio >= 0.7
            }
            ArtistScope.Similar -> true
        }
    }

    private fun isBlockingMessage(message: String): Boolean =
        when {
            message == "must_include_at_head" -> false
            message == "opening_energy_too_high" -> false
            message == "language_interleave_weak" -> false
            else -> true
        }

    private fun artistMatchesAny(actualRaw: String, artistKeys: List<String>): Boolean =
        ArtistResolver.matchesAnyCredit(actualRaw, artistKeys)

    private fun trackLanguage(track: NativeTrack): String? {
        return constraintScorer.verifiedLanguage(track)
    }

    private fun openingTooHighEnergy(track: NativeTrack?): Boolean {
        if (track == null) return false
        val features = runCatching { PipoGraph.audioFeaturesStore.get(track.id) }.getOrNull() ?: return false
        val eMid = (features.introEnergy + features.outroEnergy) / 2.0
        return eMid > 0.62
    }

    private fun languageAlternationBroken(tracks: List<NativeTrack>, requiredLanguages: List<String>): Boolean {
        val known = tracks.take(8).mapNotNull(::trackLanguage).filter { it in requiredLanguages }
        if (known.size < 4) return false
        var run = 1
        for (i in 1 until known.size) {
            run = if (known[i] == known[i - 1]) run + 1 else 1
            if (run >= 3) return true
        }
        return false
    }

    private companion object {
        private const val VERSION_LABEL =
            """(?:\blive\b|现场|現場|演唱会|演唱會|remaster|重制|\bcover\b|翻唱|伴奏|karaoke|instrumental|remix|混音|acoustic|unplugged|不插电|demo)"""
        val VERSION_SUFFIX = Regex("""(?:\s*[（(\[【][^()（）\[\]【】]*$VERSION_LABEL[^()（）\[\]【】]*[）)\]】]|\s+[-–—]\s+[^-–—]*$VERSION_LABEL[^-–—]*)\s*$""", RegexOption.IGNORE_CASE)
    }
}
