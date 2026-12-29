package app.pipo.nativeapp.data.dj.station

import android.content.Context
import android.net.Uri
import android.system.Os
import android.util.AtomicFile
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.NativeTrackJson
import app.pipo.nativeapp.playback.transition.StemRef
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

/** 保存对话试混及其分轨。电台存储仍是已发布曲序的唯一来源。 */
internal class DjChatMixWorkbench(context: Context, private val store: DjStationStore) {
    private val root = File(context.applicationContext.filesDir, "dj/chat-workbench")
    private val initialized = HashSet<String>()
    private val inFlight = HashSet<Pair<String, String>>()

    private data class Draft(val records: List<JSONObject> = emptyList(), val protectedTakes: Set<String> = emptySet())
    private data class PublishTake(val a: NativeTrack, val b: NativeTrack, val boundary: DjBoundaryPlan)
    private data class SelectedTake(val id: String, val boundary: DjBoundaryPlan, val warnings: List<String>)
    private data class Evaluation(val tracks: List<NativeTrack>, val selected: Map<Int, SelectedTake>, val skipped: Map<Int, JSONObject>)
    internal data class ReclaimableTake(val directory: File, val stationId: String, val builtAtMs: Long)

    @Synchronized
    fun directory(stationId: String, takeId: String): File {
        require(stationId.matches(SAFE_ID) && takeId.matches(SAFE_ID))
        check(station(stationId)?.let { it.status != DjStationStatus.Ready } == true)
        val draft = checkNotNull(read(stationId))
        if (initialized.add(stationId)) {
            pruneRetired()
            pruneTakes(stationId, draft.records.mapTo(HashSet()) { it.takeId } + draft.protectedTakes)
        }
        val directory = takeDirectory(stationId, takeId)
        check(!directory.exists() && draft.records.none { it.takeId == takeId } && inFlight.add(stationId to takeId))
        return directory
    }

    @Synchronized
    internal fun abandon(stationId: String, takeId: String) {
        if (inFlight.remove(stationId to takeId)) deleteTake(stationId, takeId)
    }

    @Synchronized
    fun record(
        stationId: String,
        takeId: String,
        report: JSONObject,
        a: NativeTrack?,
        b: NativeTrack?,
        boundary: DjBoundaryPlan?,
    ): Boolean {
        val started = inFlight.remove(stationId to takeId)
        if (!stationId.matches(SAFE_ID) || !takeId.matches(SAFE_ID)) return false
        val station = station(stationId)
        val draft = read(stationId) ?: run {
            if (started) deleteTake(stationId, takeId)
            return false
        }
        if (draft.records.any { it.takeId == takeId } || takeId in draft.protectedTakes) return false
        if (station == null || station.status == DjStationStatus.Ready) {
            if (started) deleteTake(stationId, takeId)
            return false
        }

        val passed = boundary?.check?.passed == true
        if (passed && (a == null || b == null ||
                boundary.fromTrackId != a.id || boundary.toTrackId != b.id ||
                a.mixtapeAudioKey() == null || b.mixtapeAudioKey() == null || !ownsStems(stationId, takeId, boundary))
        ) {
            if (started) deleteTake(stationId, takeId)
            return false
        }
        val safeReport = publicReport(report)
        val record = JSONObject().put("takeId", takeId).put("passed", passed)
            .put("report", safeReport.takeIf { it.toString().length <= MAX_REPORT_LENGTH } ?: JSONObject().put("omitted", true))
            .put("a", a?.let(::encodeTrack)).put("b", b?.let(::encodeTrack))
            .put("boundary", boundary?.takeIf { passed }?.toJson())
        val records = (draft.records + record).toMutableList()
        val stemBytes = records.associate { entry ->
            entry.takeId to if (entry.optBoolean("passed")) takeSize(stationId, entry.takeId) else 0L
        }
        if (stemBytes.getValue(takeId) > MAX_DRAFT_BYTES) {
            if (started) deleteTake(stationId, takeId)
            return false
        }
        var totalBytes = stemBytes.values.sum()
        while (records.size > MAX_RECORDS || totalBytes > MAX_DRAFT_BYTES) {
            val oldest = records.indexOfFirst { it.takeId != takeId && it.takeId !in draft.protectedTakes }
            if (oldest < 0) {
                if (started) deleteTake(stationId, takeId)
                return false
            }
            totalBytes -= stemBytes.getValue(records.removeAt(oldest).takeId)
        }
        if (!write(stationId, draft.copy(records = records))) {
            if (started && !passed) deleteTake(stationId, takeId)
            return false
        }
        pruneTakes(stationId, records.asSequence().filter { it.optBoolean("passed") }.map { it.takeId }.toSet() + draft.protectedTakes)
        return true
    }

    @Synchronized
    internal fun reusePublishedTakes(sourceId: String, stationId: String): JSONObject {
        val source = station(sourceId)?.takeIf { it.status == DjStationStatus.Ready }
            ?: return failure(stationId, "reuse-source-not-published")
        val target = station(stationId)?.takeIf { it.status != DjStationStatus.Ready && it.id != sourceId }
            ?: return failure(stationId, "reuse-target-not-draft")
        val request = target.chatRequest ?: return failure(stationId, "workbench-not-found")
        val sourceDraft = read(sourceId) ?: return failure(stationId, "reuse-source-read-failed")
        var draft = read(stationId) ?: return failure(stationId, "workbench-read-failed")
        val selected = source.boundaries.associateBy { it.pairKey }
        val reused = JSONArray()
        val skipped = JSONArray()
        val takeIds = MutableList((source.tracks.size - 1).coerceAtLeast(0)) { "" }
        var previous: DjBoundaryPlan? = null
        for (index in takeIds.indices) {
            val a = source.tracks[index]
            val b = source.tracks[index + 1]
            val published = selected["${a.id}->${b.id}"]
            val takeId = published?.sourceTakeId.orEmpty()
            val row = pairResult(source.tracks, index, takeId)
            if (!takeId.matches(SAFE_ID)) {
                skipped.put(row.put("reason", if (takeId.isBlank()) "take-not-selected" else "invalid-take-id"))
                previous = null
                continue
            }
            val record = sourceDraft.records.firstOrNull { it.takeId == takeId }
            val (take, rejection) = selectTake(sourceId, takeId, request, a.id, b.id, record, previous, a.mixtapeAudioKey())
            val reason = when {
                published == null || takeId.isBlank() -> "take-not-selected"
                take == null -> rejection
                take.a.mixtapeAudioKey() != a.mixtapeAudioKey() || take.b.mixtapeAudioKey() != b.mixtapeAudioKey() -> "audio-version-mismatch"
                take.boundary != published -> "reuse-published-take-mismatch"
                else -> null
            }
            previous = take?.boundary.takeIf { reason == null }
            if (reason != null || take == null) {
                skipped.put(row.put("reason", reason ?: "take-not-verified"))
                continue
            }
            val existing = draft.records.firstOrNull { it.takeId == takeId }
            if (existing != null) {
                val (_, existingRejection) = selectTake(stationId, takeId, request, a.id, b.id, existing, null, a.mixtapeAudioKey())
                if (existing.optString("reusedFromStationId") == sourceId && existingRejection == null) {
                    takeIds[index] = takeId
                    reused.put(row)
                } else skipped.put(row.put("reason", "reuse-take-id-conflict"))
                continue
            }
            if (draft.records.size >= MAX_RECORDS ||
                draft.records.sumOf { takeSize(stationId, it.takeId) } + takeSize(sourceId, takeId) > MAX_DRAFT_BYTES
            ) {
                skipped.put(row.put("reason", "reuse-workbench-capacity"))
                continue
            }
            val directory = takeDirectory(stationId, takeId)
            if (directory.exists() || (stationId to takeId) in inFlight) {
                skipped.put(row.put("reason", "reuse-take-directory-conflict"))
                continue
            }
            var saved = false
            var stage = "reuse-hardlink-unavailable"
            try {
                check(directory.mkdirs())
                val paths = (checkNotNull(take.boundary.outgoingStem).paths() + checkNotNull(take.boundary.incomingStem).paths())
                    .distinct().associateWith { path -> File(directory, File(path).name).absolutePath }
                for ((from, to) in paths) Os.link(from, to)
                fun remap(stem: StemRef): StemRef = stem.copy(path = paths.getValue(stem.path), next = stem.next?.let(::remap))
                val boundary = take.boundary.copy(
                    outgoingStem = remap(checkNotNull(take.boundary.outgoingStem)),
                    incomingStem = remap(checkNotNull(take.boundary.incomingStem)),
                )
                stage = "reuse-take-not-verified"
                check(ownsStems(stationId, takeId, boundary) && boundary.hasVerifiedRender)
                val copy = JSONObject(checkNotNull(record).toString()).put("boundary", boundary.toJson())
                    .put("reusedFromStationId", sourceId)
                val next = draft.copy(records = draft.records + copy)
                stage = "workbench-write-failed"
                check(write(stationId, next))
                draft = next
                saved = true
                takeIds[index] = takeId
                reused.put(row)
            } catch (_: Exception) {
                skipped.put(row.put("reason", stage))
            } finally {
                if (!saved) deleteTake(stationId, takeId)
            }
        }
        return JSONObject().put("ok", true).put("sourceStationId", sourceId).put("stationId", stationId)
            .put("orderTrackIds", JSONArray(source.tracks.map { it.id })).put("takeIds", JSONArray(takeIds))
            .put("reusedTakes", reused).put("skipped", skipped)
            .put("instruction", "Reuse these exact takeIds for unchanged adjacent pairs. Render only user-affected pairs or rejected pairs; check the final order and audio versions before publishing. The previous published mix is preserved.")
    }

    @Synchronized
    internal fun reclaimableAudio(): List<ReclaimableTake> = runCatching {
        if (root.canonicalFile != root.absoluteFile) return emptyList()
        val stations = store.all()
        val workbenches = stations.filter { it.isChatMix && it.chatWorkbench }
        if (workbenches.none { it.status == DjStationStatus.Ready && it.boundaries.isNotEmpty() }) return emptyList()

        val stemOwners = mutableMapOf<File, MutableSet<Pair<String, String?>>>()
        val sourceFiles = mutableSetOf<File>()
        fun rememberStems(stationId: String, takeId: String?, boundary: DjBoundaryPlan) {
            for (path in boundary.stemPaths()) {
                stemOwners.getOrPut(File(path).canonicalFile) { mutableSetOf() }.add(stationId to takeId)
            }
        }
        fun rememberSource(track: NativeTrack) {
            val url = track.streamUrl
            val path = if (url.startsWith('/')) url else Uri.parse(url).takeIf { it.scheme == "file" }?.path
            if (path != null) sourceFiles.add(File(path).canonicalFile)
        }
        for (station in stations) {
            station.boundaries.forEach { rememberStems(station.id, it.sourceTakeId, it) }
            station.tracks.forEach(::rememberSource)
            station.chatRequest?.tracks?.forEach(::rememberSource)
        }

        val drafts = workbenches.associate { station ->
            if (!station.id.matches(SAFE_ID)) return emptyList()
            val metadata = file(station.id).baseFile
            // AtomicFile can recover a pending write on read. Scanning only uses settled records.
            if (metadata.canonicalFile != metadata.absoluteFile || File(metadata.path + ".bak").exists() ||
                File(metadata.path + ".new").exists()) return emptyList()
            val draft = read(station.id) ?: return emptyList()
            for (record in draft.records) {
                decodeTrack(record, "a")?.let(::rememberSource)
                decodeTrack(record, "b")?.let(::rememberSource)
                if (!record.optBoolean("passed")) continue
                val boundary = record.optJSONObject("boundary")?.let(DjBoundaryPlan::fromJson) ?: return emptyList()
                rememberStems(station.id, record.takeId, boundary)
            }
            station.id to draft
        }

        buildList {
            for (station in workbenches) {
                val builtAtMs = station.builtAtMs?.takeIf { it > 0L } ?: continue
                if (station.status != DjStationStatus.Ready) continue
                val draft = drafts.getValue(station.id)
                for (boundary in station.boundaries) {
                    val takeId = boundary.sourceTakeId?.takeIf { it in draft.protectedTakes } ?: continue
                    val owner = station.id to takeId
                    if (owner in inFlight || !boundary.hasVerifiedRender || !boundary.hasValidWindow) continue
                    val record = draft.records.singleOrNull { it.takeId == takeId && it.optBoolean("passed") } ?: continue
                    val recorded = record.optJSONObject("boundary")?.let(DjBoundaryPlan::fromJson) ?: continue
                    if (recorded.copy(sourceTakeId = takeId) != boundary) continue
                    val directory = takeDirectory(station.id, takeId).absoluteFile
                    if (!directory.isDirectory || directory.canonicalFile != directory) continue
                    val files = boundary.stemPaths().map(::File).toSet()
                    if (files.any { it.parentFile != directory || it.canonicalFile != it || !it.isFile ||
                            it in sourceFiles || stemOwners[it]?.any { reference -> reference != owner } == true }) continue
                    // A take directory is eligible only when every entry is a verified playback layer.
                    if (directory.listFiles()?.toSet() != files) continue
                    add(ReclaimableTake(directory, station.id, builtAtMs))
                }
            }
        }
    }.getOrDefault(emptyList())

    private fun DjBoundaryPlan.stemPaths(): List<String> = outgoingStem?.paths().orEmpty() + incomingStem?.paths().orEmpty()

    @Synchronized
    fun snapshot(stationId: String): JSONObject {
        val station = station(stationId) ?: return failure(stationId, "workbench-not-found")
        val request = station.chatRequest ?: return failure(stationId, "workbench-not-found")
        val draft = read(stationId) ?: return failure(stationId, "workbench-read-failed")
        val selectedIds = station.boundaries.mapNotNull { it.sourceTakeId }.toSet()
        val records = if (station.status == DjStationStatus.Ready) {
            draft.records.filter { it.takeId in selectedIds }
        } else draft.records.takeLast(SNAPSHOT_RECORDS)
        val result = JSONObject().put("ok", true).put("stationId", station.id).put("status", station.status.name)
            .put("request", request.toJson().put("tracks", JSONArray(request.tracks.map(::trackMetadata))))
            .put("tracks", JSONArray(tracks(station, draft).map(::trackMetadata)))
            .put("records", JSONArray(records.map { entry ->
                JSONObject().put("takeId", entry.takeId).put("passed", entry.optBoolean("passed"))
                    .put("fromTrackId", entry.optJSONObject("a")?.optString("id") ?: JSONObject.NULL)
                    .put("toTrackId", entry.optJSONObject("b")?.optString("id") ?: JSONObject.NULL)
                    .put("report", entry.optJSONObject("report") ?: JSONObject())
            }))
        if (station.status == DjStationStatus.Ready) {
            val published = station.boundaries.associateBy { it.pairKey }
            val selected = station.tracks.zipWithNext().mapIndexedNotNull { index, (a, b) ->
                published["${a.id}->${b.id}"]?.let { describeSelectedTake(station.tracks, index, it) }
            }
            result.put("mixStatus", mixStatus(selected.size, station.tracks.size - 1))
                .put("selectedTakes", JSONArray(selected))
        }
        return result
    }

    @Synchronized
    internal fun tracks(stationId: String): List<NativeTrack> {
        val station = station(stationId) ?: return emptyList()
        return tracks(station, read(stationId) ?: Draft())
    }

    private fun tracks(station: DjStation, draft: Draft): List<NativeTrack> = buildList {
        addAll(station.tracks)
        for (record in draft.records.asReversed()) {
            decodeTrack(record, "a")?.let(::add)
            decodeTrack(record, "b")?.let(::add)
        }
        addAll(station.chatRequest?.tracks.orEmpty())
    }.sortedByDescending { it.mixtapeAudioKey() != null }.distinctBy { it.id }

    @Synchronized
    fun check(stationId: String, order: List<NativeTrack>, takeIds: List<String> = emptyList()): JSONObject {
        val station = station(stationId) ?: return failure(stationId, "workbench-not-found")
        val request = station.chatRequest ?: return failure(stationId, "workbench-not-found")
        if (station.status == DjStationStatus.Ready) return failure(stationId, "already-published")
        if (!validOrder(order)) return failure(stationId, "invalid-mix-order")
        return assessOrder(station, request, evaluate(stationId, request, order, takeIds, read(stationId)))
    }

    @Synchronized
    fun publish(
        stationId: String,
        name: String,
        tagline: String,
        order: List<NativeTrack>,
        takeIds: List<String> = emptyList(),
    ): JSONObject {
        val station = station(stationId) ?: return failure(stationId, "workbench-not-found")
        val request = station.chatRequest ?: return failure(stationId, "workbench-not-found")
        if (station.status == DjStationStatus.Ready) return failure(stationId, "already-published")
        if (!validOrder(order)) return failure(stationId, "invalid-mix-order")
        val cleanName = name.trim().ifBlank { request.scene.trim().ifBlank { station.name } }.take(12)
        val cleanTagline = tagline.trim().ifBlank { request.mixBrief.trim().ifBlank { request.scene.trim() } }.take(40)
        val draft = read(stationId)
        val evaluation = evaluate(stationId, request, order, takeIds, draft)
        val assessment = assessOrder(station, request, evaluation)
        if (!assessment.optBoolean("ok")) return assessment
        val retained = evaluation.selected.values.mapTo(HashSet()) { it.id }
        if (draft != null && retained.isNotEmpty() && !write(stationId, draft.copy(protectedTakes = draft.protectedTakes + retained))) {
            return failure(stationId, "workbench-write-failed")
        }
        val ready = station.copy(
            name = cleanName, tagline = cleanTagline, tracks = evaluation.tracks, boundaries = evaluation.selected.values.map { it.boundary },
            status = DjStationStatus.Ready, builtAtMs = System.currentTimeMillis(), progress = 1f, stage = "", error = null,
            planVersion = DjStationBuilder.PLAN_VERSION,
        )
        if (!store.publishChatWorkbench(station, ready)) return failure(stationId, "mix-publish-conflict")
        val mixStatus = mixStatus(evaluation.selected.size, ready.tracks.size - 1)
        DiagnosticsLogStore.record(
            area = "dj", event = "chat_mix_publish",
            fields = mapOf("stationId" to stationId, "mixStatus" to mixStatus,
                "mixedTransitions" to evaluation.selected.size, "totalTransitions" to ready.tracks.size - 1),
        )
        for ((index, take) in evaluation.selected) {
            DiagnosticsLogStore.record(
                area = "dj", event = "chat_mix_take_selected",
                fields = mapOf("stationId" to stationId, "index" to index, "takeId" to take.id,
                    "pairKey" to take.boundary.pairKey, "generatedBridgeNoteCount" to take.boundary.generatedBridgeNoteCount,
                    "generatedBridgeDurationMs" to take.boundary.generatedBridgeDurationMs),
            )
        }
        if (draft != null) {
            if (draft.protectedTakes.any { it !in retained }) write(stationId, draft.copy(protectedTakes = retained))
            pruneTakes(stationId, retained)
        }
        return describeEvaluation(ready, evaluation).put("name", ready.name).put("tagline", ready.tagline)
    }

    private fun validOrder(order: List<NativeTrack>): Boolean =
        order.size in 1..DjStationScheduler.MAX_CHAT_MIX_TRACKS && order.distinctBy { it.id }.size == order.size &&
            order.all { it.id.isNotBlank() && it.musicSource != null }

    private fun assessOrder(station: DjStation, request: DjChatMixRequest, evaluation: Evaluation): JSONObject {
        val report = describeEvaluation(station, evaluation)
        val ids = evaluation.tracks.map { it.id }
        val missing = request.requiredTrackIds - ids.toSet()
        val issue = when {
            request.requestedTrackCount != null && request.requestedTrackCount != ids.size -> "mix-track-count-mismatch"
            missing.isNotEmpty() -> "mix-required-tracks-missing"
            request.goals.any { it.evidence == "track_order" } &&
                request.tracks.isNotEmpty() && ids != request.tracks.map { it.id } -> "mix-required-order-mismatch"
            evaluation.skipped.values.any { it.optString("reason") != "take-not-selected" } -> "mix_order_takes_rejected"
            (!request.allowUnmixed || request.goals.any { it.evidence == "all_transitions" }) &&
                (ids.size < 2 || evaluation.selected.size != ids.size - 1) -> "mix-transitions-incomplete"
            else -> return report
        }
        return report.put("ok", false).put("error", issue).put("published", false)
            .put("requestedTrackCount", request.requestedTrackCount).put("missingRequiredTrackIds", JSONArray(missing))
    }

    private fun evaluate(
        stationId: String,
        request: DjChatMixRequest,
        order: List<NativeTrack>,
        takeIds: List<String>,
        draft: Draft?,
    ): Evaluation {
        val records = draft?.records.orEmpty().associateBy { it.takeId }
        val tracks = order.mapTo(ArrayList(order.size)) { it.copy(streamCacheKey = null) }
        val selected = LinkedHashMap<Int, SelectedTake>()
        val skipped = LinkedHashMap<Int, JSONObject>()
        fun skip(index: Int, takeId: String, reason: String) {
            skipped[index] = pairResult(order, index, takeId).put("reason", reason)
        }
        val total = order.size - 1
        for (index in 0 until total) {
            val takeId = takeIds.getOrNull(index).orEmpty()
            val reason = when {
                takeId.isBlank() -> "take-not-selected"
                !takeId.matches(SAFE_ID) -> "invalid-take-id"
                draft == null -> "workbench-read-failed"
                else -> null
            }
            if (reason != null) {
                skip(index, takeId, reason)
                continue
            }
            val record = records[takeId]
            val (take, rejection) = selectTake(
                stationId, takeId, request, order[index].id, order[index + 1].id, record,
                selected[index - 1]?.boundary, tracks[index].mixtapeAudioKey(),
            )
            if (take == null) {
                skip(index, takeId, checkNotNull(rejection))
                continue
            }
            tracks[index] = take.a
            tracks[index + 1] = take.b
            val warnings = record?.optJSONObject("report")?.optJSONArray("qualityWarnings")?.let { entries ->
                (0 until entries.length()).mapNotNull { (entries.opt(it) as? String)?.takeIf(String::isNotBlank) }
            }.orEmpty()
            selected[index] = SelectedTake(takeId, take.boundary, warnings)
        }
        for (index in total until minOf(takeIds.size, DjStationScheduler.MAX_CHAT_MIX_TRACKS)) {
            if (takeIds[index].isNotBlank()) skip(index, takeIds[index], "take-no-adjacent-pair")
        }
        return Evaluation(tracks, selected, skipped)
    }

    private fun describeEvaluation(station: DjStation, evaluation: Evaluation): JSONObject {
        val total = evaluation.tracks.size - 1
        val warnings = evaluation.selected.mapNotNull { (index, take) ->
            take.warnings.takeIf { it.isNotEmpty() }?.let {
                pairResult(evaluation.tracks, index, take.id).put("warnings", JSONArray(it))
            }
        }
        return JSONObject().put("ok", true).put("stationId", station.id).put("status", station.status.name)
            .put("allTransitionsRequired", station.chatRequest?.let { request ->
                !request.allowUnmixed || request.goals.any { it.evidence == "all_transitions" }
            } ?: false)
            .put("trackCount", evaluation.tracks.size).put("mixedTransitions", evaluation.selected.size).put("totalTransitions", total)
            .put("trackIds", JSONArray(evaluation.tracks.map { it.id }))
            .put("mixStatus", mixStatus(evaluation.selected.size, total))
            .put("selectedTakes", JSONArray(evaluation.selected.map { (index, take) ->
                describeSelectedTake(evaluation.tracks, index, take.boundary)
            }))
            .put("missingMixCount", total - evaluation.selected.size).put("skipped", JSONArray(evaluation.skipped.toSortedMap().values))
            .put("qualityWarnings", JSONArray(warnings))
            .put("qualityPassed", evaluation.selected.size == total && evaluation.skipped.isEmpty() && warnings.isEmpty())
    }

    private fun mixStatus(mixed: Int, total: Int): String = when {
        mixed == 0 -> "sequential"
        mixed == total -> "full"
        else -> "partial"
    }

    private fun describeSelectedTake(order: List<NativeTrack>, index: Int, boundary: DjBoundaryPlan): JSONObject =
        pairResult(order, index, boundary.sourceTakeId.orEmpty())
            .put("takeId", boundary.sourceTakeId ?: JSONObject.NULL)
            .put("bridgeGenerated", boundary.generatedBridgeNoteCount?.let { it > 0 } ?: JSONObject.NULL)
            .put("generatedBridgeNoteCount", boundary.generatedBridgeNoteCount ?: JSONObject.NULL)
            .put("generatedBridgeDurationMs", boundary.generatedBridgeDurationMs ?: JSONObject.NULL)

    private fun pairResult(order: List<NativeTrack>, index: Int, takeId: String): JSONObject =
        JSONObject().put("index", index).put("fromTrackId", order.getOrNull(index)?.id).put("toTrackId", order.getOrNull(index + 1)?.id)
            .put("takeId", takeId.takeIf { it.matches(SAFE_ID) })

    private fun selectTake(
        stationId: String,
        takeId: String,
        request: DjChatMixRequest,
        fromId: String,
        toId: String,
        record: JSONObject?,
        previous: DjBoundaryPlan?,
        currentVersion: String?,
    ): Pair<PublishTake?, String?> {
        if (record?.optBoolean("passed") != true) return null to "take-not-passed"
        val report = record.optJSONObject("report")
        if (report?.optBoolean("vocalTimingSafe", true) == false) return null to "vocal-window-unavailable"
        if ((!request.allowTrimIntro && report?.optBoolean("trim_intro", true) != false) ||
            (!request.allowTrimOutro && report?.optBoolean("trim_outro", true) != false)
        ) return null to "take-trim-policy-mismatch"
        val a = decodeTrack(record, "a") ?: return null to "take-audio-unavailable"
        val b = decodeTrack(record, "b") ?: return null to "take-audio-unavailable"
        val boundary = record.optJSONObject("boundary")?.let(DjBoundaryPlan::fromJson) ?: return null to "take-not-verified"
        if (a.id != fromId || b.id != toId || boundary.fromTrackId != a.id || boundary.toTrackId != b.id) return null to "take-pair-mismatch"
        val aVersion = a.mixtapeAudioKey() ?: return null to "take-audio-unavailable"
        if (b.mixtapeAudioKey() == null) return null to "take-audio-unavailable"
        if (!boundary.hasVerifiedRender || !ownsStems(stationId, takeId, boundary)) return null to "take-not-verified"
        if (!boundary.hasValidWindow) return null to "invalid-take-window"
        if (previous != null) {
            if (currentVersion != aVersion) return null to "audio-version-mismatch"
            if (previous.incomingStartMs + previous.durationMs >= boundary.outgoingStartMs) return null to "middle-track-windows-overlap"
        }
        return PublishTake(a, b, boundary.copy(sourceTakeId = takeId)) to null
    }

    private fun station(id: String): DjStation? = id.takeIf { it.matches(SAFE_ID) }?.let(store::byId)
        ?.takeIf { it.isChatMix && it.chatWorkbench }

    private fun stationDirectory(stationId: String) = File(root, stationId)
    private fun takeRoot(stationId: String) = File(stationDirectory(stationId), "takes")
    private fun takeDirectory(stationId: String, takeId: String) = File(takeRoot(stationId), takeId)
    private fun file(stationId: String) = AtomicFile(File(stationDirectory(stationId), "workbench.json"))
    private val JSONObject.takeId: String get() = getString("takeId")

    private fun read(stationId: String): Draft? = try {
        val payload = JSONObject(file(stationId).openRead().bufferedReader().use { it.readText() })
        val records = payload.getJSONArray("records")
        val protected = payload.getJSONArray("protectedTakes")
        Draft(
            records = List(records.length()) { records.getJSONObject(it).also { record -> require(record.takeId.matches(SAFE_ID)) } },
            protectedTakes = List(protected.length()) { protected.getString(it).also { id -> require(id.matches(SAFE_ID)) } }.toSet(),
        )
    } catch (_: FileNotFoundException) {
        val base = file(stationId).baseFile
        if (base.exists() || File(base.path + ".bak").exists()) null else Draft()
    } catch (_: Exception) {
        null
    }

    private fun write(stationId: String, draft: Draft): Boolean = try {
        val payload = JSONObject().put("records", JSONArray(draft.records)).put("protectedTakes", JSONArray(draft.protectedTakes.toList()))
        val bytes = payload.toString().toByteArray()
        val file = file(stationId)
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
        file.readFully().contentEquals(bytes)
    } catch (_: Exception) {
        false
    }

    private fun encodeTrack(track: NativeTrack): JSONObject = NativeTrackJson.encode(track).put("streamCacheKey", track.mixtapeAudioKey())

    private fun decodeTrack(record: JSONObject, side: String): NativeTrack? {
        val json = record.optJSONObject(side) ?: return null
        return NativeTrackJson.decode(json)?.copy(streamCacheKey = json.optString("streamCacheKey").takeUnless { json.isNull("streamCacheKey") })
    }

    private fun trackMetadata(track: NativeTrack): JSONObject = JSONObject()
        .put("id", track.id).put("title", track.title).put("artist", track.artist).put("album", track.album).put("durationMs", track.durationMs)

    private fun publicReport(report: JSONObject): JSONObject = JSONObject().apply {
        for (key in report.keys()) {
            if (!PRIVATE_KEY.containsMatchIn(key)) put(key, publicValue(report.opt(key)))
        }
    }

    private fun publicValue(value: Any?): Any? = when (value) {
        is JSONObject -> publicReport(value)
        is JSONArray -> JSONArray(List(value.length()) { publicValue(value.opt(it)) })
        is String -> value.takeUnless(PRIVATE_VALUE::containsMatchIn) ?: JSONObject.NULL
        else -> value
    }

    private fun ownsStems(stationId: String, takeId: String, boundary: DjBoundaryPlan): Boolean {
        val outgoing = boundary.outgoingStem ?: return false
        val incoming = boundary.incomingStem ?: return false
        val directory = takeDirectory(stationId, takeId)
        return runCatching {
            val canonical = directory.canonicalFile
            (outgoing.paths() + incoming.paths()).all { File(it).canonicalFile.parentFile == canonical } &&
                outgoing.exists() && incoming.exists()
        }.getOrDefault(false)
    }

    private fun takeSize(stationId: String, takeId: String): Long =
        takeDirectory(stationId, takeId).listFiles().orEmpty().filter { it.isFile }.sumOf { it.length() }

    private fun pruneTakes(stationId: String, keep: Set<String>) {
        for (directory in takeRoot(stationId).listFiles().orEmpty()) {
            if (directory.name.matches(SAFE_ID) && directory.name !in keep && (stationId to directory.name) !in inFlight) {
                deleteTake(stationId, directory.name)
            }
        }
    }

    private fun deleteTake(stationId: String, takeId: String) {
        val directory = takeDirectory(stationId, takeId)
        if (!directory.isDirectory || runCatching {
                directory.canonicalFile != File(takeRoot(stationId).canonicalFile, takeId)
            }.getOrDefault(true)
        ) return
        directory.listFiles().orEmpty().forEach { it.delete() }
        directory.delete()
    }

    private fun pruneRetired() {
        for (directory in root.listFiles().orEmpty()) {
            val id = directory.name
            if (!directory.isDirectory || !id.matches(SAFE_ID) || store.byId(id) != null || inFlight.any { it.first == id }) continue
            val draft = read(id) ?: continue
            pruneTakes(id, draft.protectedTakes)
            if (draft.protectedTakes.isEmpty()) {
                file(id).delete()
                takeRoot(id).delete()
                directory.delete()
            }
        }
    }

    private fun failure(stationId: String, reason: String, takeId: String? = null): JSONObject =
        JSONObject().put("ok", false).put("stationId", stationId.takeIf { it.matches(SAFE_ID) }).put("reason", reason).put("takeId", takeId)

    private companion object {
        val SAFE_ID = Regex("[A-Za-z0-9_-]{1,128}")
        val PRIVATE_KEY = Regex("path|url|token|secret|cookie|authorization|api.?key", RegexOption.IGNORE_CASE)
        val PRIVATE_VALUE = Regex("[a-z][a-z0-9+.-]*://|(?:^|[\\s=])[/\\\\]|bearer\\s", RegexOption.IGNORE_CASE)
        const val MAX_RECORDS = DjStationScheduler.MAX_CHAT_MIX_TRACKS + 24
        const val SNAPSHOT_RECORDS = 24
        const val MAX_REPORT_LENGTH = 16_384
        const val MAX_DRAFT_BYTES = 1024L * 1024 * 1024
    }
}
