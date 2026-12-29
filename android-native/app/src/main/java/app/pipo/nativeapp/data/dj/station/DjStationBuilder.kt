package app.pipo.nativeapp.data.dj.station

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.AudioAnalysisIds
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.PipoRepository
import app.pipo.nativeapp.data.dj.DjLyricRepeats
import app.pipo.nativeapp.data.dj.DjMode
import app.pipo.nativeapp.playback.PlaybackLoudness
import app.pipo.nativeapp.playback.MediaCacheAudioFiles
import app.pipo.nativeapp.playback.transition.StemRef
import app.pipo.nativeapp.playback.transition.StemProcessing
import app.pipo.nativeapp.playback.transition.TransitionPlanner
import app.pipo.nativeapp.playback.transition.TransitionStyle
import app.pipo.nativeapp.playback.transition.TransitionStyleCatalog
import app.pipo.nativeapp.playback.transition.TrackEnergy
import app.pipo.nativeapp.playback.StationAudioPrefetcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.roundToLong

/** AI 音频工具：按 Agent 指定的曲目和接缝进行分析、分轨、试听与渲染。 */
class DjStationBuilder(
    private val context: Context,
    private val repository: PipoRepository,
) {
    private val resolver by lazy { DjStationResolver(repository, PipoGraph.music) }
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private val audioPrefetcher by lazy { StationAudioPrefetcher(context) }
    private val readingStore by lazy { DjSongReadingStore(File(context.filesDir, "dj")) }
    private val mixLibrary by lazy { DjMixLibrary.shared(context, repository) }
    @Volatile
    private var allowMetered = false

    /** 分块分析音频，并取歌词写入人声区间和重复行（副歌判断用）。 */
    private suspend fun analyze(
        tracks: List<NativeTrack>,
        resolveUrl: suspend (NativeTrack) -> String? = { it.streamUrl.takeIf(String::isNotBlank) },
    ): List<NativeTrack> {
        val structures = PipoGraph.trackStructureStore
        for (chunk in tracks.chunked(ANALYSIS_CHUNK)) {
            runCatching {
                PipoGraph.libraryAnalyzer.analyze(chunk, resolveUrl = resolveUrl, maxNewAnalyses = chunk.size)
            }.onFailure { if (it is CancellationException) throw it }
            for (track in chunk) {
                if (structures.vocals(track.id) == null && !hasLocalChatAudio(track)) {
                    val lines = withTimeoutOrNull(LYRICS_TIMEOUT_MS) {
                        runCatching { repository.lyricsForTrack(track) }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                    }
                    if (!lines.isNullOrEmpty()) {
                        // 歌词时间轴要对得上这份音频（不同版本/来源会差几百毫秒到几秒）：有音频精修就用精修后的行，
                        // 否则出点/入点的“句尾/句首”判断会跟着偏（2026-10-28 真机：还在唱就切、进来已唱半句）。
                        val refined = withTimeoutOrNull(LYRICS_TIMEOUT_MS) {
                            runCatching { repository.refineLyricsAlignment(track.id) }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                        }
                        val best = refined?.takeIf { it.isNotEmpty() } ?: lines
                        structures.putLyrics(track.id, best)
                        DjLyricRepeats.put(track.id, best)
                    }
                }
            }
        }
        return tracks.filter { structures.structure(it.id) != null }
    }

    private data class PreparedAudio(val tracks: Map<String, NativeTrack>, val failures: Map<String, String>) {
        fun failure(track: NativeTrack, side: String): JSONObject = JSONObject().put("ok", false)
            .put("reason", failures[track.id] ?: "audio-structure-unavailable")
            .put("sourceSide", side).put("trackId", track.id)
            .put("affectedTracks", JSONArray(failures.map { (id, reason) ->
                JSONObject().put("trackId", id).put("reason", reason)
            }))
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun prepareChatAudio(id: String, tracks: List<NativeTrack>): PreparedAudio {
        val semaphore = Semaphore(RESOLVE_PARALLELISM)
        val playable = coroutineScope {
            tracks.map { track ->
                async {
                    semaphore.withPermit {
                        if (track.mixtapeAudioKey() != null) {
                            // 候选筛选后地址可能过期或在恢复时被省略；不能换成另一份录音继续制作。
                            if (hasLocalChatAudio(track) ||
                                (track.streamUrl.isNotBlank() && audioPrefetcher.incompleteTracks(listOf(track)).isEmpty())) track
                            else resolver.refreshExactTrack(track)
                        } else resolver.playableTrack(track)
                    }
                }
            }.awaitAll()
        }
        val failures = mutableMapOf<String, String>()
        tracks.forEachIndexed { index, track ->
            if (playable[index] == null) failures[track.id] = "full-source-not-resolved"
        }
        val resolved = playable.filterNotNull()
        val structures = PipoGraph.trackStructureStore
        val features = PipoGraph.audioFeaturesStore
        val needsAudio = resolved.filter { track ->
            if (structures.structure(track.id) != null) {
                features.get(track.id) == null
            } else {
                // 结构可以从磁盘读回，缺失时仍通过分析补齐歌词人声区间。
                features.get(track.id) == null || repository.audioStructureCached(AudioAnalysisIds.forTrack(track)) == null
            }
        }
        DiagnosticsLogStore.record(
            area = "dj",
            event = "dj_station_analysis_reuse",
            fields = mapOf("station" to id, "tracks" to resolved.size, "reused" to resolved.size - needsAudio.size),
        )
        val needsDownload = needsAudio.filterNot(::hasLocalChatAudio)
        if (needsDownload.isNotEmpty()) {
            val result = audioPrefetcher.prefetch(needsDownload, purpose = "analysis")
            // 预取失败的版本留给下次生成，本轮继续用其他候选，避免接着下载同一缺口。
            needsDownload.filter { it.mixtapeAudioKey() in result.failedKeys }
                .forEach { failures[it.id] = "audio-prefetch-failed" }
        }
        val prepared = analyze(resolved.filterNot { it.id in failures }).associateBy { it.id }
        resolved.filterNot { it.id in prepared || it.id in failures }
            .forEach { failures[it.id] = "audio-structure-unavailable" }
        return PreparedAudio(prepared, failures)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun prepareBoundaryAudio(
        outgoing: NativeTrack,
        incoming: NativeTrack,
        unavailableAudio: MutableSet<String>,
    ): Pair<NativeTrack, NativeTrack>? {
        val missing = audioPrefetcher.incompleteTracks(listOf(outgoing, incoming).filterNot(::hasLocalChatAudio))
        if (missing.isEmpty()) return outgoing to incoming
        if (!awaitAllowedNetwork()) return null
        // 签名可能已过期，下载前只刷新同一个音频版本的地址。
        val refreshed = coroutineScope {
            missing.map { track -> async { resolver.refreshExactTrack(track) ?: track } }.awaitAll()
        }
        if (!awaitAllowedNetwork()) return null
        unavailableAudio += audioPrefetcher.prefetch(refreshed, purpose = "boundary").failedKeys
        val byId = refreshed.associateBy { it.id }
        return (byId[outgoing.id] ?: outgoing) to (byId[incoming.id] ?: incoming)
    }

    /** AI 工作台创建草稿时使用的占位电台。 */
    fun placeholder(seed: DjSceneSeed, day: String, batch: Int, createdAtMs: Long = System.currentTimeMillis()): DjStation = DjStation(
        id = stationId(day, seed, batch),
        sceneKey = seed.key,
        name = placeholderName(),
        tagline = "",
        params = DjMode.Params(),
        tracks = emptyList(),
        boundaries = emptyList(),
        status = DjStationStatus.Planned,
        progress = 0f,
        stage = "等待编排",
        createdAtMs = createdAtMs,
        builtAtMs = null,
        error = null,
        day = day,
        batch = batch,
    )

    private fun mixEntry(track: NativeTrack): DjMixEntry? =
        PipoGraph.trackStructureStore.structure(track.id)?.let { DjMixEntry.from(track, it, System.currentTimeMillis()) }
            ?: mixLibrary.get(track.id)

    private fun mixtapeStyles(): List<TransitionStyle> =
        TransitionStyleCatalog.styles(context).filter { TransitionPlanner.isMixtapeStyle(it.id) }

    private fun boundaryOf(a: NativeTrack, b: NativeTrack, plan: TransitionPlanner.Plan): DjBoundaryPlan = DjBoundaryPlan(
        fromTrackId = a.id,
        toTrackId = b.id,
        styleId = plan.style.id,
        mode = plan.mode.name,
        outgoingStartMs = plan.outgoingStartMs,
        outgoingEndMs = plan.outgoingEndMs,
        incomingStartMs = plan.incomingStartMs,
        durationMs = plan.durationMs,
        bars = plan.bars,
        tempoRatio = plan.tempoRatio,
        handoffT = plan.handoffT,
        pitchSemitones = plan.incomingPitchSemitones,
        recoveryMs = plan.incomingRecoveryMs,
        eventAnchorT = plan.eventAnchorT,
        score = plan.score,
        reasons = plan.reasons,
        check = null,
        needsStems = plan.needsStems,
    )

    private fun planPair(
        a: NativeTrack,
        b: NativeTrack,
        styles: List<TransitionStyle>,
        chatEdit: DjMixEdit,
        searchDiagnostics: TransitionPlanner.MixtapeSearchDiagnostics? = null,
    ): TransitionPlanner.Plan? {
        val window = chatEdit.fixedWindow ?: return null
        val structures = PipoGraph.trackStructureStore
        val sa = structures.structure(a.id) ?: return null
        val sb = structures.structure(b.id) ?: return null
        val features = PipoGraph.audioFeaturesStore
        val ea = TrackEnergy.song(features.get(a.id))
        val eb = TrackEnergy.song(features.get(b.id))
        val aTrack = TransitionPlanner.Track(a.id, sa, structures.vocals(a.id), clipStartMs = 0L, clipEndMs = null, energy = ea)
        val bTrack = TransitionPlanner.Track(b.id, sb, structures.vocals(b.id), clipStartMs = 0L, clipEndMs = null, energy = eb)
        return TransitionPlanner.planMixtape(
            aTrack, bTrack,
            styles,
            maxOverlapMs = chatEdit.maxOverlapMs,
            keepIntro = !chatEdit.trimIntro,
            keepOutro = !chatEdit.trimOutro,
            melodyEdit = chatEdit.melodyEdit,
            fixedWindow = window,
            searchDiagnostics = searchDiagnostics,
        )
    }

    internal data class ChatTake(
        val a: NativeTrack,
        val b: NativeTrack,
        val plan: TransitionPlanner.Plan,
        val boundary: DjBoundaryPlan,
    )

    /** 只分离指定接缝会用到的窗口。生成临时分轨不代表通过了渲染检查。 */
    internal suspend fun prepareChatTake(
        a: NativeTrack,
        b: NativeTrack,
        edit: DjMixEdit,
        dir: File,
    ): Pair<ChatTake?, JSONObject> {
        val report = JSONObject().put("stage", "separate").put("method", edit.method.key).put("technique", edit.method.label)
            .put("trimIntroAllowed", edit.trimIntro).put("trimOutroAllowed", edit.trimOutro)
        fun failure(reason: String): Pair<ChatTake?, JSONObject> = null to report.put("ok", false).put("reason", reason)
        if (a.id == b.id) return failure("same-track")
        if (edit.fixedWindow == null) {
            report.put("recovery", JSONObject().put("action", "agent_select_cut_window_from_audio_facts"))
            return failure("explicit-cut-window-required")
        }
        val aKey = a.mixtapeAudioKey() ?: return failure("unresolved-outgoing-version")
        val bKey = b.mixtapeAudioKey() ?: return failure("unresolved-incoming-version")
        val styles = mixtapeStyles().filter { it.id == edit.method.styleId }
        val searchDiagnostics = TransitionPlanner.MixtapeSearchDiagnostics()
        val plan = planPair(
            a, b, styles, chatEdit = edit, searchDiagnostics = searchDiagnostics,
        ) ?: run {
            val structures = PipoGraph.trackStructureStore
            val outgoingStructure = structures.structure(a.id)
            val incomingStructure = structures.structure(b.id)
            val outgoingVocals = structures.vocals(a.id)
            val incomingVocals = structures.vocals(b.id)
            val missingStructure = outgoingStructure == null || incomingStructure == null
            val missingRequiredVocalTiming = edit.method == DjMixEdit.Method.MelodyVocal && incomingVocals == null
            report.put("stage", "plan")
                .put("recovery", JSONObject()
                    .put("action", when {
                        missingStructure -> "inspect_audio_structure"
                        missingRequiredVocalTiming -> "inspect_incoming_vocal_timing_or_reorder"
                        else -> "agent_reselect_cut_window_from_audio_facts"
                    })
                    .put("diagnosis", when {
                        missingStructure -> "missing-audio-structure"
                        missingRequiredVocalTiming -> "missing-incoming-vocal-timing"
                        searchDiagnostics.candidateCount == 0 -> "requested-window-not-validated"
                        (searchDiagnostics.rejections["incoming-vocal-timing-unavailable"] ?: 0) > 0 -> "missing-incoming-vocal-opening"
                        (searchDiagnostics.rejections["audio-vocal-analysis-unavailable"] ?: 0) > 0 -> "missing-audio-vocal-analysis"
                        (searchDiagnostics.rejections["vocal-protection"] ?: 0) > 0 -> "vocal-protection-rejected"
                        (searchDiagnostics.rejections["rhythm-analysis-unavailable"] ?: 0) > 0 -> "missing-rhythm-analysis"
                        (searchDiagnostics.rejections["rhythm-incompatible"] ?: 0) > 0 -> "rhythm-incompatible"
                        (searchDiagnostics.rejections["rhythm-not-present"] ?: 0) > 0 -> "rhythm-not-present"
                        (searchDiagnostics.rejections["rhythm-overlap-too-short"] ?: 0) > 0 -> "rhythm-overlap-too-short"
                        else -> searchDiagnostics.rejections.keys.firstOrNull() ?: "requested-window-rejected"
                    })
                    .put("candidateCount", searchDiagnostics.candidateCount)
                    .put("rejectionCount", searchDiagnostics.rejections.values.sum())
                    .put("rejections", JSONObject(searchDiagnostics.rejections.toMap()))
                    .put("outgoingStructureAvailable", outgoingStructure != null)
                    .put("incomingStructureAvailable", incomingStructure != null)
                    .put("outgoingVocalTimingAvailable", outgoingVocals != null)
                    .put("incomingVocalTimingAvailable", incomingVocals != null)
                    .put("incomingVocalTimingRequired", edit.method == DjMixEdit.Method.MelodyVocal)
                    .put("incomingInstrumental", incomingVocals?.instrumental ?: JSONObject.NULL)
                    .put("outgoingBpm", outgoingStructure?.bpm ?: JSONObject.NULL)
                    .put("incomingBpm", incomingStructure?.bpm ?: JSONObject.NULL)
                    .put("trim_intro", edit.trimIntro)
                    .put("trim_outro", edit.trimOutro)
                    .put("max_overlap_ms", edit.maxOverlapMs ?: JSONObject.NULL)
                    .put("requestedCutWindow", edit.windowToolArgs())
                    .put("windowSelection", "agent-explicit")
                    .put("windowAdjusted", false))
            return failure(if (edit.method == DjMixEdit.Method.Rhythm && !missingStructure)
                "rhythm-window-unavailable" else "vocal-window-unavailable")
        }
        val structures = PipoGraph.trackStructureStore
        val introSkippedMs = structures.structure(b.id)?.firstSoundS?.takeIf(Float::isFinite)
            ?.let { (plan.incomingStartMs - (it * 1_000.0).roundToLong()).coerceAtLeast(0L) }
        val outroSkippedMs = structures.structure(a.id)?.lastSoundS?.takeIf(Float::isFinite)
            ?.let { ((it * 1_000.0).roundToLong() - plan.outgoingEndMs).coerceAtLeast(0L) }
        report.put("window", chatWindow(plan))
            .put("effectiveIntroSkippedMs", introSkippedMs ?: JSONObject.NULL)
            .put("effectiveOutroSkippedMs", outroSkippedMs ?: JSONObject.NULL)
        edit.bridgeClip?.let { bridge ->
            val available = activeMelodyWindow(plan)
            val notes = bridge.noteWindowMs()
            val minOffset = maxOf(0.0, available.start - (notes.start - bridge.startOffsetMs))
            val maxOffset = minOf(DjBridgeClip.MAX_START_OFFSET_MS, available.endInclusive - (notes.endInclusive - bridge.startOffsetMs))
            report.put("bridgeNoteWindowMs", offsetWindow(notes))
                .put("bridgeStartOffsetRangeMs", if (minOffset <= maxOffset) offsetWindow(minOffset..maxOffset) else JSONObject.NULL)
            if (notes.start < available.start || notes.endInclusive > available.endInclusive) {
                report.put("stage", "bridge-preflight")
                    .put("recovery", if (minOffset <= maxOffset) JSONObject()
                        .put("action", "agent_choose_bridge_start_offset_within_reported_range")
                    else JSONObject().put("action", "shorten_bridge_or_try_another_window")
                        .put("activeMelodyDurationMs", available.endInclusive - available.start))
                return failure(when {
                    minOffset > maxOffset -> "bridge-too-long"
                    notes.start < available.start -> "bridge-starts-too-early"
                    else -> "bridge-ends-too-late"
                })
            }
        }
        val separator = VocalSeparator.get(context)?.takeIf { it.layered } ?: return failure("stem-model-unavailable")
        val unavailable = HashSet<String>()
        val (outgoing, incoming) = prepareBoundaryAudio(a, b, unavailable) ?: return failure("network-unavailable")
        if (aKey in unavailable || bKey in unavailable) return failure("audio-prefetch-failed")
        if (outgoing.mixtapeAudioKey() != aKey || incoming.mixtapeAudioKey() != bKey) return failure("audio-version-changed")
        if (!dir.isDirectory && !dir.mkdirs()) return failure("stem-directory-unavailable")
        val attached = attachStems(separator, dir, outgoing, incoming, boundaryOf(outgoing, incoming, plan))
            ?: return failure("stem-separation-failed")
        report.put("denseHarmony", attached.denseHarmony)
        var boundary = attached.boundary
        edit.melodyEdit?.let { processing ->
            report.put("stage", "melody-edit")
            boundary = editOutgoingMelody(boundary, dir, processing, report)
                ?: return failure("stem-edit-failed")
        }
        edit.bridgeClip?.let { bridge ->
            report.put("stage", "bridge-render")
            boundary = blendOutgoingBridge(boundary, dir, bridge, report)
                ?: return failure("bridge-render-failed")
        }
        val duration = plan.durationMs.toDouble()
        report.put("outgoingLayers", chatLayerReport(
            checkNotNull(boundary.outgoingStem), plan.outgoingStartMs.toDouble(), duration,
            listOf("instrumental", "melody"), attached.outgoingWindow,
        )).put("incomingLayers", chatLayerReport(
            checkNotNull(boundary.incomingStem), plan.incomingStartMs.toDouble(), duration,
            listOf(if (edit.method == DjMixEdit.Method.MelodyVocal) "vocal" else "harmony"), attached.incomingWindow,
        ))
        return ChatTake(outgoing, incoming, plan, boundary) to report.put("ok", true).put("stage", "prepared")
    }


    private suspend fun editOutgoingMelody(
        boundary: DjBoundaryPlan,
        dir: File,
        processing: StemProcessing,
        report: JSONObject,
    ): DjBoundaryPlan? {
        fun rejected(reason: String): DjBoundaryPlan? {
            report.put("editIssue", reason)
            return null
        }
        val instrumental = boundary.outgoingStem ?: return rejected("instrumental-layer-missing")
        val melody = instrumental.next ?: return rejected("melody-layer-missing")
        val source = File(melody.path)
        val size = source.length()
        val bytesPerFrame = when (source.extension) {
            "f32" -> 8L
            "pcm16" -> 4L
            else -> return rejected("invalid-stem-input")
        }
        if (!source.isFile || size == 0L || size % bytesPerFrame != 0L) return rejected("invalid-stem-input")
        val frames = size / bytesPerFrame
        val sampleRate = VocalSeparator.SAMPLE_RATE
        val output = File(dir, "outgoing.melody-edited.f32")
        val startMs = boundary.outgoingStartMs + boundary.durationMs * melody.fromT.toDouble() - melody.startMs
        val endMs = boundary.outgoingStartMs + boundary.durationMs * melody.toT.toDouble() - melody.startMs
        val applied = try {
            repository.audioEditStem(processing.toJson().put("inputPath", source.path).put("outputPath", output.path)
                .put("sampleRate", sampleRate).put("startMs", startMs.coerceAtLeast(0.0)).put("endMs", endMs))
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return rejected("stem-processor-error")
        } ?: return rejected("stem-processor-unavailable")
        if (applied.optLong("frames") != frames || applied.optLong("editedFrames") <= 0L ||
            applied.optInt("sampleRate") != sampleRate || !output.isFile || output.length() != frames * 8L) {
            return rejected("invalid-stem-output")
        }
        report.put("appliedMelodyEdit", applied)
        val edited = melody.copy(path = output.path, processing = processing)
        if (!edited.coversWindow(boundary.outgoingStartMs.toDouble(), boundary.durationMs.toDouble())) {
            return rejected("edited-stem-window")
        }
        source.delete()
        return boundary.copy(outgoingStem = instrumental.copy(next = edited))
    }

    private fun blendOutgoingBridge(
        boundary: DjBoundaryPlan, dir: File, bridge: DjBridgeClip, report: JSONObject,
    ): DjBoundaryPlan? {
        val instrumental = boundary.outgoingStem ?: return null
        val melody = instrumental.next ?: return null
        val source = File(melody.path)
        val output = File(dir, "outgoing.melody-bridge.f32")
        val end = boundary.durationMs * melody.toT.toDouble()
        val measurement = bridge.blendInto(
            source, output, VocalSeparator.SAMPLE_RATE, (boundary.outgoingStartMs - melody.startMs).toDouble(), end,
        ) ?: return null
        val blended = melody.copy(path = output.path)
        if (!blended.coversWindow(boundary.outgoingStartMs.toDouble(), boundary.durationMs.toDouble())) return null
        report.put("generatedBridge", measurement)
        source.delete()
        return boundary.copy(outgoingStem = instrumental.copy(next = blended))
    }

    /** 实际运行原生混合。制作决策留给 Agent，音频指标随版本一起返回。 */
    internal suspend fun previewChatTake(take: ChatTake): Pair<DjBoundaryPlan?, JSONObject> {
        val report = JSONObject().put("stage", "dry-run").put("window", chatWindow(take.plan))
        val result = dryRun(take.a, take.b, take.plan, take.boundary)
            ?: return null to report.put("ok", false).put("reason", "dry-run-unavailable")
        val structures = PipoGraph.trackStructureStore
        val a = structures.structure(take.a.id)?.let {
            TransitionPlanner.Track(take.a.id, it, structures.vocals(take.a.id), clipStartMs = 0L, clipEndMs = null)
        }
        val b = structures.structure(take.b.id)?.let {
            TransitionPlanner.Track(take.b.id, it, structures.vocals(take.b.id), clipStartMs = 0L, clipEndMs = null)
        }
        val swap = take.plan.eventAnchorT
        val vocalSafe = a != null && b != null && swap != null && result.outgoingCutMs.isFinite() &&
            result.incomingStartMs.isFinite() && result.overlapMs.isFinite() && TransitionPlanner.mixtapeVocalsSafe(
                a, b, result.outgoingCutMs.roundToLong(), (result.outgoingCutMs + result.overlapMs).roundToLong(),
                result.incomingStartMs.roundToLong(), result.overlapMs.roundToLong(), take.plan.style.id, swap,
                minOverlapMs = TransitionPlanner.MIN_AGENT_OVERLAP_MS,
            )
        val check = if (result.check.passed && !vocalSafe) {
            result.check.copy(passed = false, reason = "rendered-vocal-window")
        } else result.check
        val warnings = buildList {
            if (!TransitionPlanner.mixtapeLimiterAcceptable(check.limiterReductionDb)) add("limiter")
            if (!TransitionPlanner.mixtapeCutAudible(result.outgoingCutLevelDb)) add("quiet-cut")
            if (!TransitionPlanner.mixtapeOverlapAcceptable(take.plan.style.id, take.plan.durationMs, check.audibleOverlapMs)) {
                add("short-audible-overlap")
            }
        }
        report.put("ok", check.passed)
            .put("vocalTimingSafe", vocalSafe)
            .put("qualityWarnings", JSONArray(warnings))
            .put("reason", check.reason ?: JSONObject.NULL)
            .put("actualWindow", JSONObject()
                .put("outgoingCutMs", result.outgoingCutMs.takeIf(Double::isFinite) ?: JSONObject.NULL)
                .put("incomingStartMs", result.incomingStartMs.takeIf(Double::isFinite) ?: JSONObject.NULL)
                .put("overlapMs", result.overlapMs.takeIf(Double::isFinite) ?: JSONObject.NULL))
            .put("codecFrameAlignment", JSONObject()
                .put("reason", "gapless-player-codec-frame-boundary")
                .put("outgoingOffsetMs", (result.outgoingCutMs - take.plan.outgoingStartMs).takeIf(Double::isFinite) ?: JSONObject.NULL)
                .put("incomingOffsetMs", (result.incomingStartMs - take.plan.incomingStartMs).takeIf(Double::isFinite) ?: JSONObject.NULL)
                .put("overlapRoundingMs", (result.overlapMs - take.plan.durationMs).takeIf(Double::isFinite) ?: JSONObject.NULL)
                .put("musicWindowSearch", false))
            .put("audibleOverlapMs", check.audibleOverlapMs?.takeIf(Double::isFinite) ?: JSONObject.NULL)
            .put("limiterReductionDb", check.limiterReductionDb.takeIf(Double::isFinite) ?: JSONObject.NULL)
            .put("outgoingCutLevelDb", result.outgoingCutLevelDb?.takeIf(Double::isFinite) ?: JSONObject.NULL)
            .put("windowGainDb", check.windowGainDb.takeIf(Double::isFinite) ?: JSONObject.NULL)
            .put("beatPhaseResidualMs", check.beatPhaseResidualMs?.takeIf(Double::isFinite) ?: JSONObject.NULL)
            .put("beatPhaseConfidence", check.beatPhaseConfidence.takeIf(Double::isFinite) ?: JSONObject.NULL)
        return (if (check.passed) take.boundary.copy(check = check) else null) to report
    }

    internal data class ChatCandidateAudio(val track: NativeTrack?, val report: JSONObject)

    /** 只核对完整源和已有事实，不为未选候选下载、分析或分轨。 */
    internal suspend fun inspectChatCandidates(tracks: List<NativeTrack>): List<ChatCandidateAudio> =
        app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate.withUse {
            withContext(Dispatchers.IO) {
                require(tracks.size in 1..8)
                val results = arrayOfNulls<ChatCandidateAudio>(tracks.size)
                val semaphore = Semaphore(RESOLVE_PARALLELISM)
                withTimeoutOrNull(55_000L) {
                    coroutineScope {
                        tracks.mapIndexed { index, track ->
                            async {
                                semaphore.withPermit {
                                    results[index] = withTimeoutOrNull(22_000L) { inspectChatCandidate(track) }
                                        ?: candidateAudioResult(track, null, "unverified", "unknown", "source-resolution-timeout")
                                }
                            }
                        }.awaitAll()
                    }
                }
                tracks.mapIndexed { index, track -> results[index]
                    ?: candidateAudioResult(track, null, "unverified", "unknown", "batch-inspection-timeout") }
            }
        }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun inspectChatCandidate(track: NativeTrack): ChatCandidateAudio {
        return try {
            if (candidateLocalAudioReadable(track)) {
                return candidateAudioResult(track, track, "ready", "local_complete", null)
            }
            if (track.musicSource == null && track.alternateSources.isEmpty()) {
                return candidateAudioResult(track, null, "unavailable", "unknown", "no-resolvable-full-source")
            }
            val resolved = if (track.mixtapeAudioKey() != null) resolver.refreshExactTrack(track)
                else resolver.playableTrack(track)
            if (resolved == null) {
                candidateAudioResult(track, null, "unverified", "unknown", "full-source-not-resolved")
            } else if (candidateLocalAudioReadable(resolved)) {
                candidateAudioResult(track, resolved, "ready", "local_complete", null)
            } else {
                candidateAudioResult(track, resolved, "unverified", "source_resolved", "source-not-yet-read")
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // 缓存、账号或网络故障不能被解释为这首歌不适合融合。
            candidateAudioResult(track, null, "unverified", "unknown", "source-check-failed")
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun candidateLocalAudioReadable(track: NativeTrack): Boolean {
        if (track.mixtapeAudioKey() == null) return false
        return audioPrefetcher.hasReadableCompleteAudio(track)
    }

    private fun hasLocalChatAudio(track: NativeTrack): Boolean {
        if (!track.streamUrl.startsWith("${MediaCacheAudioFiles.LEASE_SCHEME}:")) return false
        val path = android.net.Uri.parse(track.streamUrl).path ?: return false
        return File(path).let { it.isFile && it.canRead() && it.length() > 0L }
    }

    /** 只在已选曲目开始处理时拼本地文件；租约覆盖整个操作，临时地址不进入工作台记录。 */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun withChatAudioSources(
        tracks: List<NativeTrack>, action: suspend (List<NativeTrack>) -> JSONObject,
    ): JSONObject {
        val leases = mutableListOf<MediaCacheAudioFiles.Lease>()
        try {
            val sources = tracks.map { track ->
                if (candidateLocalAudioReadable(track)) {
                    val local = try {
                        MediaCacheAudioFiles.acquire(context, track.streamUrl, track.mixtapeAudioKey(),
                            timeoutMs = 8_000L, cacheOnly = true)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        return JSONObject().put("ok", false).put("reason", "local-source-unreadable")
                    }
                        ?: return JSONObject().put("ok", false).put("reason", "local-source-read-timeout")
                    leases += local
                    val source = track.copy(streamUrl = local.analysisUri)
                    if (!hasLocalChatAudio(source)) return JSONObject().put("ok", false).put("reason", "local-source-unreadable")
                    source
                } else track
            }
            if (sources.any { !hasLocalChatAudio(it) } && !awaitAllowedNetwork()) {
                return JSONObject().put("ok", false).put("reason", "network-unavailable")
            }
            return action(sources).put("sourceAccess", if (sources.all(::hasLocalChatAudio)) "local-only" else "network-required")
        } finally {
            leases.forEach { it.close() }
        }
    }

    private fun candidateAudioResult(
        requested: NativeTrack, resolved: NativeTrack?, status: String, sourceState: String, reason: String?,
    ): ChatCandidateAudio {
        val track = resolved ?: requested
        val cachedFacts = if (resolved != null && requested.sourceKey == resolved.sourceKey) {
            chatAudioFacts(track).takeIf { it.optBoolean("ok") }
        } else null
        val facts = JSONObject()
        for (field in listOf("durationMs", "bpm", "bpmConfidence", "key", "instrumental", "vocalTiming")) {
            facts.put(field, cachedFacts?.opt(field) ?: JSONObject.NULL)
        }
        facts.put("basis", if (cachedFacts == null) "missing" else "cached-track-analysis")
            .put("sourceMatched", false)
            .put("audioVersionMatched", false)
            .put("usableForCutWindow", false)
        return ChatCandidateAudio(resolved, JSONObject().put("ok", resolved != null)
            .put("trackId", track.id).put("title", track.title).put("artist", track.artist)
            .put("status", status).put("sourceState", sourceState).put("selectable", resolved != null)
            .put("sourceKey", track.sourceKey).put("audioVersionKey", resolved?.mixtapeAudioKey() ?: JSONObject.NULL)
            .put("fullSourceResolved", resolved != null).put("localComplete", sourceState == "local_complete")
            .put("decoded", false).put("rendered", false).put("fusionVerified", false)
            .put("facts", facts).put("reason", reason ?: JSONObject.NULL)
            .put("nextAction", if (resolved == null) "retry_source_resolution_or_choose_another_candidate"
                else "choose_candidates_then_request_detailed_audio_analysis"))
    }

    /** 音频结构缺失时分析完整原曲，不启动或更改播放队列。 */
    internal suspend fun inspectChatAudio(
        track: NativeTrack, useSavedNetworkPolicy: Boolean = true, manual: Boolean = false,
    ): JSONObject = chatAudioTool(useSavedNetworkPolicy, manual = manual) {
        val structures = PipoGraph.trackStructureStore
        if (structures.structure(track.id) == null) {
            return@chatAudioTool withChatAudioSources(listOf(track)) { sources ->
                val prepared = prepareChatAudio("chat_audio_inspection", sources)
                prepared.tracks[track.id]?.let(::chatAudioFacts) ?: prepared.failure(track, "track")
            }
        }
        chatAudioFacts(track)
    }

    /** 原始测量事实供 AI 自选接缝；这里不生成候选或推荐坐标。 */
    private fun chatAudioFacts(track: NativeTrack): JSONObject {
        val structures = PipoGraph.trackStructureStore
        val structure = structures.structure(track.id)
            ?: return JSONObject().put("ok", false).put("reason", "audio-structure-unavailable")
        val vocals = structures.vocals(track.id)
        val entry = mixEntry(track)
        val phrases = structure.phraseStartBars.asSequence().mapNotNull { structure.bars.getOrNull(it) }
            .filter(Float::isFinite).map { (it * 1_000.0).roundToLong() }.toList()
        val lines = vocals?.spans.orEmpty()
        return JSONObject().put("ok", true).put("trackId", track.id).put("title", track.title).put("artist", track.artist)
            .put("durationMs", structure.durationS.takeIf(Float::isFinite)?.let { (it * 1_000.0).roundToLong() } ?: JSONObject.NULL)
            .put("firstSoundMs", structure.firstSoundS.takeIf(Float::isFinite)?.let { (it * 1_000.0).roundToLong() } ?: JSONObject.NULL)
            .put("lastSoundMs", structure.lastSoundS.takeIf(Float::isFinite)?.let { (it * 1_000.0).roundToLong() } ?: JSONObject.NULL)
            .put("bpm", structure.bpm?.takeIf(Float::isFinite)?.toDouble() ?: JSONObject.NULL)
            .put("bpmConfidence", structure.bpmConfidence.takeIf(Float::isFinite)?.toDouble() ?: JSONObject.NULL)
            .put("key", entry?.camelot ?: JSONObject.NULL)
            .put("introChords", entry?.introChords ?: JSONObject.NULL).put("outroChords", entry?.outroChords ?: JSONObject.NULL)
            .put("phraseStartsMs", JSONArray(phrases.distinct()))
            .put("openingAndEndingBeatsMs", JSONArray((structure.beats.take(24) + structure.beats.takeLast(24))
                .filter(Float::isFinite).map { (it * 1_000.0).roundToLong() }.distinct()))
            .put("instrumental", vocals?.instrumental ?: JSONObject.NULL)
            .put("vocalTiming", if (vocals == null) "unavailable" else if (vocals.wordTimed) "word-timed" else "line-estimated")
            .put("openingAndEndingVocalSpansMs", JSONArray((lines.take(3) + lines.takeLast(3)).distinct().map {
                JSONObject().put("startMs", it.startMs).put("endMs", it.endMs)
            }))
    }

    /** 只返回两首真实音频的分析事实；接缝与旋律处理参数由 AI 选择。 */
    internal suspend fun analyzeChatPair(a: NativeTrack, b: NativeTrack, edit: DjMixEdit, manual: Boolean = false): JSONObject = chatAudioTool(manual = manual) {
        if (a.id == b.id) return@chatAudioTool JSONObject().put("ok", false).put("reason", "same-track")
        withChatAudioSources(listOf(a, b)) { sources ->
            val prepared = prepareChatAudio("chat_audio_preview", sources)
            val outgoing = prepared.tracks[a.id] ?: return@withChatAudioSources prepared.failure(a, "outgoing")
            val incoming = prepared.tracks[b.id] ?: return@withChatAudioSources prepared.failure(b, "incoming")
            val outgoingFacts = chatAudioFacts(outgoing)
            val incomingFacts = chatAudioFacts(incoming)
            val available = outgoingFacts.optBoolean("ok") && incomingFacts.optBoolean("ok")
            JSONObject().put("ok", available).put("technique", edit.method.label)
                .put("rendered", false).put("windowSelection", "agent-explicit")
                .put("outgoing", outgoingFacts).put("incoming", incomingFacts)
                .put("reason", if (available) JSONObject.NULL else "audio-structure-unavailable")
                .put("nextAction", "AI chooses outgoing_start_ms, incoming_start_ms and overlap_ms from these measured facts, then supplies cut_window to try_mixtape_transition. No window is selected or adjusted by this tool.")
                .apply {
                    if (available && edit.fixedWindow != null) {
                        val diagnostics = TransitionPlanner.MixtapeSearchDiagnostics()
                        val styles = mixtapeStyles().filter { it.id == edit.method.styleId }
                        val plan = planPair(outgoing, incoming, styles, edit, diagnostics)
                        put("windowPreflight", JSONObject().put("passed", plan != null)
                            .put("requestedWindow", edit.windowToolArgs())
                            .put("rejections", JSONObject(diagnostics.rejections)))
                        if (plan == null) put("ok", false).put("reason", "mix-window-rejected")
                        put("nextAction", if (plan != null) "可用同一窗口试混，实际渲染通过后再选用。"
                            else "按 rejections 调整窗口或手法；自由选歌时也可更换曲对。尚未分轨或渲染。")
                    }
                }
        }
    }

    /** 聊天中即时试做一次分轨融合，不写曲序或保留临时音频。 */
    internal suspend fun tryChatAudio(a: NativeTrack, b: NativeTrack, edit: DjMixEdit, render: Boolean): JSONObject = chatAudioTool(
        timeoutMs = TAKE_PREPARATION_TIMEOUT_MS + (if (render) DRY_RUN_TIMEOUT_MS else 0L),
    ) {
        if (a.id == b.id) return@chatAudioTool JSONObject().put("ok", false).put("reason", "same-track")
        withChatAudioSources(listOf(a, b)) { sources ->
            val prepared = prepareChatAudio("chat_audio_preview", sources)
            val outgoing = prepared.tracks[a.id] ?: return@withChatAudioSources prepared.failure(a, "outgoing")
            val incoming = prepared.tracks[b.id] ?: return@withChatAudioSources prepared.failure(b, "incoming")
            val dir = File(context.cacheDir, "chat-mix-take-${UUID.randomUUID()}")
            try {
                val (take, report) = prepareChatTake(outgoing, incoming, edit, dir)
                if (take == null || !render) report else previewChatTake(take).second.put("separation", report)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    internal suspend fun renderChatWorkbenchTake(a: NativeTrack, b: NativeTrack, edit: DjMixEdit,
        workbench: DjChatMixWorkbench, stationId: String): JSONObject = app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate.withUse {
        renderChatWorkbenchTakeWithLease(a, b, edit, workbench, stationId)
    }

    private suspend fun renderChatWorkbenchTakeWithLease(
        a: NativeTrack, b: NativeTrack, edit: DjMixEdit, workbench: DjChatMixWorkbench, stationId: String,
    ): JSONObject {
        val takeId = UUID.randomUUID().toString()
        val dir = workbench.directory(stationId, takeId)
        var rendered: DjBoundaryPlan? = null
        var outgoing = a
        var incoming = b
        var retained = false
        var recorded = false
        try {
            val report = chatAudioTool(manual = true, timeoutMs = TAKE_PREPARATION_TIMEOUT_MS + DRY_RUN_TIMEOUT_MS) {
                if (a.id == b.id) return@chatAudioTool JSONObject().put("ok", false).put("reason", "same-track")
                withChatAudioSources(listOf(a, b)) { sources ->
                    val prepared = prepareChatAudio("chat_audio_preview", sources)
                    val preparedOutgoing = prepared.tracks[a.id] ?: return@withChatAudioSources prepared.failure(a, "outgoing")
                    val preparedIncoming = prepared.tracks[b.id] ?: return@withChatAudioSources prepared.failure(b, "incoming")
                    outgoing = if (hasLocalChatAudio(preparedOutgoing)) a else preparedOutgoing
                    incoming = if (hasLocalChatAudio(preparedIncoming)) b else preparedIncoming
                    val (take, preparation) = prepareChatTake(preparedOutgoing, preparedIncoming, edit, dir)
                    if (take == null) return@withChatAudioSources preparation
                    val (boundary, measurement) = previewChatTake(take)
                    rendered = boundary
                    measurement.put("separation", preparation)
                }
            }.put("method", edit.method.key)
                .put("trim_intro", edit.trimIntro).put("trim_outro", edit.trimOutro)
                .put("cut_window", edit.windowToolArgs()).put("melody_edit", edit.melodyToolArgs())
                .put("bridge_clip", edit.bridgeClip?.toTool())
            val bridge = report.optJSONObject("separation")?.optJSONObject("generatedBridge")
            val boundary = rendered.takeIf { report.optBoolean("ok") }?.withTakeProvenance(takeId, bridge)
            report.put("bridgeRequested", edit.bridgeClip != null)
                .put("bridgeGenerated", bridge != null)
                .put("generatedBridgeNoteCount", boundary?.generatedBridgeNoteCount)
                .put("generatedBridgeDurationMs", boundary?.generatedBridgeDurationMs)
            recorded = workbench.record(stationId, takeId, report, outgoing, incoming, boundary)
            if (!recorded) {
                return JSONObject().put("ok", false).put("reason", "take-not-saved")
            }
            retained = boundary != null
            DiagnosticsLogStore.record(
                area = "dj", event = "chat_mix_take",
                fields = mapOf(
                    "stationId" to stationId, "takeId" to takeId, "pairKey" to "${outgoing.id}->${incoming.id}",
                    "publishable" to retained, "reason" to report.optString("reason").takeUnless { report.isNull("reason") },
                    "bridgeRequested" to (edit.bridgeClip != null), "bridgeGenerated" to (bridge != null),
                    "generatedBridgeNoteCount" to boundary?.generatedBridgeNoteCount,
                    "generatedBridgeDurationMs" to boundary?.generatedBridgeDurationMs,
                ),
            )
            return report.put("takeId", takeId).put("publishable", retained)
        } finally {
            if (!recorded) workbench.abandon(stationId, takeId)
            if (!retained) dir.deleteRecursively()
        }
    }

    private fun DjBoundaryPlan.withTakeProvenance(takeId: String, bridge: JSONObject?): DjBoundaryPlan = copy(
        sourceTakeId = takeId,
        generatedBridgeNoteCount = bridge?.getJSONArray("notes")?.length() ?: 0,
        generatedBridgeDurationMs = bridge?.let {
            (it.getDouble("actual_end_ms") - it.getDouble("actual_start_ms")).roundToLong()
        } ?: 0L,
    )

    private suspend fun chatAudioTool(useSavedNetworkPolicy: Boolean = true, manual: Boolean = false,
        timeoutMs: Long = AUDIO_INSPECTION_TIMEOUT_MS,
        action: suspend () -> JSONObject): JSONObject = app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate.withUse {
        chatAudioToolWithLease(useSavedNetworkPolicy, manual, timeoutMs, action)
    }

    private suspend fun chatAudioToolWithLease(
        useSavedNetworkPolicy: Boolean,
        manual: Boolean,
        timeoutMs: Long,
        action: suspend () -> JSONObject,
    ): JSONObject = withContext(Dispatchers.IO) {
        val previousAllowance = allowMetered
        if (useSavedNetworkPolicy || manual) allowMetered = manual || DjStationScheduler.allowsMetered(context)
        try {
            withTimeoutOrNull(timeoutMs) { action() }
                ?: JSONObject().put("ok", false).put("reason", "audio-tool-timeout").put("budgetMs", timeoutMs)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            JSONObject().put("ok", false).put("reason", "audio-tool-failed")
        } finally {
            allowMetered = previousAllowance
        }
    }

    private fun chatWindow(plan: TransitionPlanner.Plan): JSONObject = JSONObject()
        .put("style", plan.style.id).put("outgoingStartMs", plan.outgoingStartMs).put("outgoingEndMs", plan.outgoingEndMs)
        .put("incomingStartMs", plan.incomingStartMs).put("durationMs", plan.durationMs)
        .put("planningScore", plan.score.takeIf(Double::isFinite) ?: JSONObject.NULL)
        .put("harmony", (plan.diagnostics["harmony"] as? Double)?.takeIf(Double::isFinite) ?: JSONObject.NULL)
        .put("energyStep", (plan.diagnostics["energyStep"] as? Double)?.takeIf(Double::isFinite) ?: JSONObject.NULL)
        .put("tempoGap", (plan.diagnostics["tempoGap"] as? Double)?.takeIf(Double::isFinite) ?: JSONObject.NULL)
        .put("vocalTimingSafe", plan.diagnostics["vocalTimingSafe"])
        .put("vocalWindowAdjusted", plan.diagnostics["vocalWindowAdjusted"])
        .put("activeMelodyWindowMs", offsetWindow(activeMelodyWindow(plan)))

    private fun activeMelodyWindow(plan: TransitionPlanner.Plan): ClosedFloatingPointRange<Double> =
        (plan.durationMs * outgoingMelodyFrom(plan.style.id, plan.eventAnchorT ?: 0.5f).toDouble())..plan.durationMs.toDouble()

    private fun outgoingMelodyFrom(styleId: String, swapT: Float): Float =
        if (styleId == TransitionPlanner.MIXTAPE_VOCAL_STYLE) TransitionPlanner.MIXTAPE_MELODY_FROM_T else swapT

    private fun offsetWindow(window: ClosedFloatingPointRange<Double>): JSONObject =
        JSONObject().put("startOffsetMs", window.start).put("endOffsetMs", window.endInclusive)

    private fun chatLayerReport(
        stem: StemRef,
        startMs: Double,
        durationMs: Double,
        names: List<String>,
        separated: SeparatedWindow,
    ): JSONObject = JSONObject()
        .put("vocalRatio", separated.vocalRatio.toDouble()).put("harmonyRatio", separated.otherRatio.toDouble())
        .put("coverage", JSONArray(stem.windowCoverage(startMs, durationMs).mapIndexed { index, layer ->
            JSONObject().put("layer", names[index]).put("covered", layer.covered)
                .put("headMissingMs", layer.headMissingMs ?: JSONObject.NULL)
                .put("tailMissingMs", layer.tailMissingMs ?: JSONObject.NULL)
        }))

    /** A 从原声过渡到伴奏再到旋律。B 可以先入和声或分离的人声，再回到原声。 */
    private suspend fun attachStems(
        separator: VocalSeparator,
        dir: File,
        a: NativeTrack,
        b: NativeTrack,
        boundary: DjBoundaryPlan,
    ): AttachedStems? {
        if (!boundary.needsStems) return null
        val swapT = boundary.eventAnchorT ?: return null
        val vocalBlend = boundary.styleId == TransitionPlanner.MIXTAPE_VOCAL_STYLE
        val tailT = if (vocalBlend) 0.10f else minOf(STEM_OUTGOING_FROM_T, swapT)
        val melodyT = outgoingMelodyFrom(boundary.styleId, swapT)
        val incomingToT = if (vocalBlend) TransitionPlanner.MIXTAPE_VOCAL_TO_T else swapT
        val outgoingWindow = separateWindow(
            separator, dir, "outgoing", a,
            startMs = boundary.outgoingStartMs + (boundary.durationMs * tailT).toLong() - STEM_CONTEXT_MS,
            endMs = boundary.outgoingEndMs + STEM_TAIL_MS,
            includeInstrumental = true,
        ) ?: return null
        val incomingWindow = separateWindow(
            separator, dir, "incoming", b,
            startMs = boundary.incomingStartMs - STEM_MARGIN_MS,
            endMs = boundary.incomingStartMs + (boundary.durationMs * incomingToT).toLong() + STEM_CONTEXT_MS,
            includeInstrumental = false,
            includeVocal = vocalBlend,
        ) ?: return null
        // 两侧都几乎只剩和声层时，长时间重叠会把两套完整编曲叠在一起。
        val denseHarmony = !vocalBlend && boundary.durationMs > MAX_DENSE_HARMONY_OVERLAP_MS &&
            minOf(outgoingWindow.otherRatio, incomingWindow.otherRatio) >= DENSE_HARMONY_RATIO
        val outgoing = StemRef(
            path = outgoingWindow.instrumental ?: return null,
            startMs = outgoingWindow.startMs,
            fromT = tailT,
            toT = 1f,
            next = StemRef(
                outgoingWindow.other ?: return null, outgoingWindow.startMs, melodyT, 1f, TransitionPlanner.MIXTAPE_MELODY_FADE_MS,
            ),
        )
        val incomingPath = (if (vocalBlend) incomingWindow.vocal else incomingWindow.other) ?: return null
        val incoming = if (vocalBlend) StemRef(
            incomingPath, incomingWindow.startMs, 0f, incomingToT, TransitionPlanner.MIXTAPE_VOCAL_FADE_MS,
        ) else StemRef(incomingPath, incomingWindow.startMs, 0f, incomingToT)
        if (!outgoing.exists() || !incoming.exists()) return null
        return AttachedStems(boundary.copy(outgoingStem = outgoing, incomingStem = incoming), denseHarmony, outgoingWindow, incomingWindow)
    }

    private class DryRunWindow(
        val check: DjBoundaryCheck,
        val outgoingCutLevelDb: Double?,
        val outgoingCutMs: Double,
        val incomingStartMs: Double,
        val overlapMs: Double,
    )

    private class AttachedStems(
        val boundary: DjBoundaryPlan,
        val denseHarmony: Boolean,
        val outgoingWindow: SeparatedWindow,
        val incomingWindow: SeparatedWindow,
    )

    private class SeparatedWindow(
        val startMs: Long,
        val instrumental: String?,
        val other: String?,
        val vocal: String?,
        val otherRatio: Float,
        val vocalRatio: Float,
    )

    private suspend fun separateWindow(
        separator: VocalSeparator,
        dir: File,
        name: String,
        track: NativeTrack,
        startMs: Long,
        endMs: Long,
        includeInstrumental: Boolean,
        includeVocal: Boolean = false,
    ): SeparatedWindow? {
        val url = track.streamUrl.takeIf { it.isNotBlank() } ?: return null
        val cacheKey = track.mixtapeAudioKey() ?: return null
        val raw = File(dir, "$name.raw.f32")
        try {
            val window = withTimeoutOrNull(STEM_DECODE_TIMEOUT_MS) {
                repository.audioDecodeWindow(
                    AudioAnalysisIds.forTrack(track), url, cacheKey, startMs.coerceAtLeast(0L), endMs, raw.path,
                    targetSampleRate = VocalSeparator.SAMPLE_RATE,
                )
            } ?: return null
            val instrumental = if (includeInstrumental) File(dir, "$name.inst.f32").path else null
            val other = if (includeVocal) null else File(dir, "$name.other.f32").path
            val vocal = if (includeVocal) File(dir, "$name.vocal.f32").path else null
            val result = separator.separateLayers(window.path, window.sampleRate, instrumental, other, vocal) ?: return null
            DiagnosticsLogStore.record(
                area = "dj",
                event = "dj_separate",
                fields = mapOf(
                    "trackId" to track.id,
                    "title" to track.title,
                    "cacheKey" to cacheKey,
                    "sampleRate" to window.sampleRate,
                    "frames" to result.frames,
                    "vocalRatio" to "%.2f".format(result.vocalRatio),
                    "otherRatio" to "%.2f".format(result.otherRatio),
                    "elapsedMs" to result.elapsedMs,
                ),
            )
            return SeparatedWindow(window.startMs, instrumental, other, vocal, result.otherRatio, result.vocalRatio)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return null
        } finally {
            raw.delete()
        }
    }

    /** 用实际的四轨窗口干跑拼接；缺音频、分轨或渲染结果时，接缝校验失败。 */
    private suspend fun dryRun(
        a: NativeTrack, b: NativeTrack, plan: TransitionPlanner.Plan, boundary: DjBoundaryPlan,
    ): DryRunWindow? {
        val outgoingKey = a.mixtapeAudioKey() ?: return null
        val incomingKey = b.mixtapeAudioKey() ?: return null
        if (a.streamUrl.isBlank() || b.streamUrl.isBlank()) return null
        val outgoingStem = boundary.outgoingStem ?: return null
        val incomingStem = boundary.incomingStem ?: return null
        val features = PipoGraph.audioFeaturesStore
        val bpm = PipoGraph.trackStructureStore.structure(a.id)?.bpm?.toDouble()?.takeIf { it > 0.0 }
        val args = JSONObject()
            .put(
                "outgoing",
                JSONObject()
                    .put("trackId", AudioAnalysisIds.forTrack(a))
                    .put("url", a.streamUrl)
                    .put("cacheKey", outgoingKey)
                    .put("startMs", plan.outgoingStartMs)
                    .put("gapless", false)
                    .put("gain", PlaybackLoudness.previewGain(a.streamUrl, outgoingKey, features.get(a.id)?.rmsDb).toDouble())
                    .put("stem", outgoingStem.toJson()),
            )
            .put(
                "incoming",
                JSONObject()
                    .put("trackId", AudioAnalysisIds.forTrack(b))
                    .put("url", b.streamUrl)
                    .put("cacheKey", incomingKey)
                    .put("startMs", plan.incomingStartMs)
                    .put("gapless", true)
                    .put("gain", PlaybackLoudness.previewGain(b.streamUrl, incomingKey, features.get(b.id)?.rmsDb).toDouble())
                    .put("stem", incomingStem.toJson()),
            )
            .put("incomingEndMs", JSONObject.NULL)
            .put("outgoingPaddingFrames", 0)
            .put("outgoingDecoderDelayFrames", 0)
            .put("durationMs", plan.durationMs)
            .put("tempoRatio", plan.tempoRatio ?: JSONObject.NULL)
            .put("outgoingBeatMs", bpm?.let { 60_000.0 / it } ?: JSONObject.NULL)
            .put("incomingPitchSemitones", plan.incomingPitchSemitones)
            .put("incomingRecoveryMs", plan.incomingRecoveryMs)
            .put("eventAnchorT", plan.eventAnchorT?.toDouble() ?: JSONObject.NULL)
            .put("style", JSONObject(plan.style.json))
            .put("outputPath", File(context.cacheDir, "dj-dry-run.wav").path)
            .put("dryRun", true)
        val spliced = try {
            withTimeoutOrNull(DRY_RUN_TIMEOUT_MS) { repository.audioRenderSplice("${a.id}->${b.id}".hashCode().toLong(), args) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        if (spliced == null) return null
        // 即使原生没有应用分轨，也独立检查区间并返回真实覆盖结果。
        val outgoingCovered = outgoingStem.coversWindow(spliced.outgoingCutMs, spliced.overlapMs)
        val incomingCovered = incomingStem.coversWindow(spliced.incomingStartSourceMs, spliced.overlapMs)
        val reason = when {
            !spliced.outgoingCutMs.isFinite() || !spliced.incomingStartSourceMs.isFinite() ||
                !spliced.overlapMs.isFinite() || spliced.overlapMs <= 0.0 -> "invalid-render-window"
            !spliced.mixtapeLayersApplied -> "stem-layers-unavailable"
            !outgoingCovered || !incomingCovered -> "stem-window"
            spliced.tempoRatio != null -> "tempo-ratio"
            plan.style.id == TransitionPlanner.MIXTAPE_RHYTHMIC_STYLE &&
                !TransitionPlanner.mixtapeBeatPhaseAcceptable(spliced.beatPhaseConfidence, spliced.beatPhaseResidualMs) -> "beat-phase-unconfirmed"
            !TransitionPlanner.mixtapeLimiterAcceptable(spliced.limiterReductionDb) -> "limiter"
            !TransitionPlanner.mixtapeCutAudible(spliced.outgoingCutLevelDb) -> "quiet-cut"
            !TransitionPlanner.mixtapeOverlapAcceptable(plan.style.id, plan.durationMs, spliced.audibleOverlapMs) -> "audible-overlap"
            else -> null
        }
        if (reason == "stem-window" || reason == "stem-layers-unavailable") {
            val layers = outgoingStem.windowCoverage(spliced.outgoingCutMs, spliced.overlapMs)
            val incomingLayers = incomingStem.windowCoverage(spliced.incomingStartSourceMs, spliced.overlapMs)
            val tailMissingMs = layers.mapNotNull { it.tailMissingMs }.maxOrNull()
            DiagnosticsLogStore.record(
                area = "dj", event = "dj_station_stem_window",
                fields = mapOf(
                    "pairKey" to "${a.id}->${b.id}", "style" to plan.style.id, "reason" to reason,
                    "renderSampleRate" to spliced.sampleRate, "incomingSampleRate" to spliced.incomingSampleRate,
                    "outgoingCovered" to outgoingCovered, "incomingCovered" to incomingCovered,
                    "outgoingStartMs" to plan.outgoingStartMs, "outgoingCutMs" to spliced.outgoingCutMs.roundToLong(),
                    "incomingStartMs" to plan.incomingStartMs, "incomingCutMs" to spliced.incomingStartSourceMs.roundToLong(),
                    "overlapMs" to spliced.overlapMs.roundToLong(), "outgoingTailMissingMs" to tailMissingMs?.roundToLong(),
                    "outgoingLayerGapsMs" to layers.joinToString(",") { "${it.headMissingMs?.roundToLong()}/${it.tailMissingMs?.roundToLong()}" },
                    "incomingLayerGapsMs" to incomingLayers.joinToString(",") { "${it.headMissingMs?.roundToLong()}/${it.tailMissingMs?.roundToLong()}" },
                ),
            )
        }
        val check = DjBoundaryCheck(
            beatPhaseResidualMs = spliced.beatPhaseResidualMs,
            beatPhaseConfidence = spliced.beatPhaseConfidence,
            windowGainDb = spliced.windowGainDb,
            limiterReductionDb = spliced.limiterReductionDb,
            passed = reason == null,
            reason = reason,
            audibleOverlapMs = spliced.audibleOverlapMs,
        )
        return DryRunWindow(check, spliced.outgoingCutLevelDb,
            spliced.outgoingCutMs, spliced.incomingStartSourceMs, spliced.overlapMs)
    }

    /** 现在能不能继续下载/分析：有网，且不计费或用户允许用流量。 */
    private fun unmetered(): Boolean = hasInternet(context) && (allowMetered || isUnmetered(context))

    /** 默认网络切换时可能短暂为空，先给系统一点恢复时间。 */
    private suspend fun awaitAllowedNetwork(): Boolean {
        if (unmetered()) return true
        if (hasInternet(context)) return allowMetered || isUnmetered(context)
        delay(NETWORK_SWITCH_GRACE_MS)
        return unmetered()
    }

    companion object {
        const val MIN_TRACKS = 3
        const val PLAN_VERSION = 15
        private const val NETWORK_SWITCH_GRACE_MS = 3_000L
        private const val RESOLVE_PARALLELISM = 4
        private const val ANALYSIS_CHUNK = 3
        private const val LYRICS_TIMEOUT_MS = 8_000L
        private const val STEM_MARGIN_MS = 1_000L
        private const val STEM_TAIL_MS = 2_500L
        private const val STEM_CONTEXT_MS = 2_000L
        private const val STEM_OUTGOING_FROM_T = 0.6f
        private const val STEM_DECODE_TIMEOUT_MS = 80_000L
        private const val AUDIO_INSPECTION_TIMEOUT_MS = 65_000L
        private const val TAKE_PREPARATION_TIMEOUT_MS = AUDIO_INSPECTION_TIMEOUT_MS + 2 * STEM_DECODE_TIMEOUT_MS
        private const val MAX_DENSE_HARMONY_OVERLAP_MS = 4_500L
        private const val DENSE_HARMONY_RATIO = 0.9f
        private const val DRY_RUN_TIMEOUT_MS = 90_000L

        /** 第 0 批沿用老格式（已建好的电台不变），之后的批次带 b 序号。 */
        fun stationId(day: String, seed: DjSceneSeed, batch: Int = 0): String =
            if (batch == 0) "${day}_${seed.key}" else "${day}_b${batch}_${seed.key}"

        private fun placeholderName(): String = "AI 编排"

        fun hasInternet(context: Context): Boolean {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val network = manager.activeNetwork ?: return false
            val capabilities = manager.getNetworkCapabilities(network) ?: return false
            return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }

        fun isUnmetered(context: Context): Boolean {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val network = manager.activeNetwork ?: return false
            val capabilities = manager.getNetworkCapabilities(network) ?: return false
            if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
            return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
                (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !manager.isActiveNetworkMetered)
        }
    }
}
