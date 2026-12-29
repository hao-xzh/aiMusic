package app.pipo.nativeapp.data.studio

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import app.pipo.nativeapp.data.NativeTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import kotlin.coroutines.coroutineContext

/** Immutable local render, with an identity independent of the source tracks. */
data class StudioMixtapeRecord(
    val id: String,
    val workspaceKey: String,
    val conversationEpoch: Long,
    val projectId: String,
    val revision: Long,
    val assetId: String,
    val jobId: String,
    val title: String,
    val preview: Boolean,
    val durationMs: Long,
    val createdAtMs: Long,
    internal val audio: File,
    val presentation: StudioMixPresentation = StudioMixPresentation.EMPTY,
) {
    val sourceTracks: List<NativeTrack> get() = presentation.sources
    val track: NativeTrack
        get() = NativeTrack(id = "studio-mixtape:$id", title = title, artist = sourceTracks.map { it.artist }.filter { it.isNotBlank() }.distinct().joinToString(" / ").ifBlank { "来源未确认" }, album = "Mixtape",
            streamUrl = Uri.fromFile(audio).toString(), durationMs = durationMs, artworkUrl = sourceTracks.firstNotNullOfOrNull { it.artworkUrl })

    val playbackTracks: List<NativeTrack>
        get() = presentation.chapters(durationMs).mapIndexed { index, chapter ->
            NativeTrack(id = "studio-mixtape:$id:chapter:$index", title = chapter.source.title,
                artist = chapter.source.artist, album = title, streamUrl = Uri.fromFile(audio).toString(),
                artworkUrl = chapter.source.artworkUrl, durationMs = chapter.endMs-chapter.startMs,
                studioPlayback = StudioPlaybackSlice(id,chapter.startMs,chapter.endMs))
        }.ifEmpty { listOf(track) }

    internal fun observation(): JSONObject = JSONObject().put("ok", true).put("status", "delivered")
        .put("result_id", id).put("project_id", projectId).put("revision", revision).put("asset_id", assetId)
        .put("title", title).put("preview", preview).put("duration_ms", durationMs)
        .put("source_track_count", sourceTracks.size).put("mapping_status", presentation.status)
        .put("playback_chapter_count", playbackTracks.size).put("playback_mode", if (playbackTracks.size > 1) "mixtape_chapter_queue" else "single_render")
        .put("has_verified_lyrics_timeline", presentation.hasVerifiedLyricsTimeline)
        .put("source_artwork_count", sourceTracks.count { !it.artworkUrl.isNullOrBlank() })
        .put("lyrics_status", "read_live_player_state").put("metadata_refresh_pending", presentation.needsHydration)
        .put("presentation_note", "Metadata mapping only. Read playback_tool(operation=state) for actual loaded lyrics and image-loader results; do not infer display success from mapping or cover URLs.")
}

class StudioMixtapeDelivery(context: Context, private val client: MusicStudioClient) {
    private val context = context.applicationContext
    private val root = File(context.applicationContext.cacheDir, "studio-mixtape-deliveries")
    private val legacyRoot = File(context.applicationContext.filesDir, "studio-mixtape-deliveries")
    private val writeLock = Mutex()
    private val metadataChanges = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val metadataUpdates = metadataChanges.asSharedFlow()
    private val coverLookups = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String?>>()
    private val coverPermits = Semaphore(3)

    suspend fun deliver(
        projectId: String, expectedRevision: Long, assetId: String, title: String, conversationEpoch: Long,
        jobId: String, preview: Boolean = false,
    ): JSONObject = app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate.withUse {
        deliverWithLease(projectId, expectedRevision, assetId, title, conversationEpoch, jobId, preview)
    }

    private suspend fun deliverWithLease(
        projectId: String, expectedRevision: Long, assetId: String, title: String, conversationEpoch: Long,
        jobId: String, preview: Boolean = false,
    ): JSONObject = withContext(Dispatchers.IO) {
        if (!validId(projectId) || !validId(assetId) || !validId(jobId) || expectedRevision < 1L || conversationEpoch < 0L) {
            return@withContext failure("invalid_studio_delivery", "交付需要工程修订、渲染作业和素材 ID。", "read_render_job")
        }
        if (!client.paired) {
            return@withContext failure("studio_unpaired", "制作工作站未连接。", "check_studio_connection")
        }
        val workspace = client.workspaceKey
        val id = deliveryId(workspace, conversationEpoch, projectId, expectedRevision, assetId, jobId, preview)
        if (app.pipo.nativeapp.data.agent.lifecycle.AgentStudioCleanup.deliveryExpired(context, id))
            return@withContext failure("artifacts_expired", "音频缓存已清理，请重新渲染。", "render_audio_again")
        result(id)?.let { return@withContext (hydrateResult(id) ?: it).observation() }
        val jobResponse = client.execute("get_job", projectId = projectId, arguments = JSONObject().put("job_id", jobId))
        if (!jobResponse.optBoolean("ok")) {
            return@withContext failure("studio_render_job_unavailable", "无法读取已完成的渲染作业。", "read_render_job")
        }
        val job = jobResponse.optJSONObject("result") ?: return@withContext renderMismatch()
        if (job.optBoolean("record_expired")) return@withContext failure("job_record_expired",
            "作业工作记录已按 24 小时规则回收，请从保留工程重新渲染。", "read_project_and_start_new_job")
        if (job.optBoolean("artifacts_expired")) return@withContext failure("artifacts_expired",
            "成品音频缓存已清理，请重新渲染。", "render_audio_again")
        if (job.optString("job_id") != jobId || job.optString("project_id") != projectId ||
            job.optString("state") != "completed"
        ) return@withContext renderMismatch()
        val sourceRevision = job.optLong("expected_revision", -1L)
        val jobResult = job.optJSONObject("result") ?: return@withContext renderMismatch()
        if (sourceRevision !in 0L until expectedRevision || jobResult.optLong("source_revision", -1L) != sourceRevision) {
            return@withContext renderMismatch()
        }
        val tool = job.optString("tool")
        val produced = when (tool) {
            "render_preview" -> jobResult.optJSONObject("asset")?.takeIf { preview && jobResult.optBoolean("preview") }
            "render_song", "normalize_master" -> jobResult.optJSONObject("asset")?.takeUnless { preview }
            "export_deliverables" -> exportAsset(jobResult, projectId, sourceRevision, assetId)?.takeUnless { preview }
            else -> null
        } ?: return@withContext renderMismatch()
        val path = produced.optString("path")
        val mastered = path == "renders/master-$assetId/master.wav"
        if (produced.optString("id") != assetId || !hasArtifact(jobResult.optJSONArray("artifacts"), path) ||
            (if (mastered) tool !in setOf("normalize_master", "export_deliverables")
                else tool == "normalize_master" || path != "renders/$assetId.wav")
        ) return@withContext renderMismatch()
        val declaredBytes = produced.optJSONObject("metadata")?.optJSONObject("file_identity")?.optLong("size", -1L)
        if (declaredBytes != null && declaredBytes > MAX_AUDIO_BYTES) return@withContext audioTooLarge()
        val format = assetFormat(produced) ?: return@withContext renderMismatch()
        val descriptor = renderDescriptor(produced)
        val mastering = masteringDescriptor(produced)
        val identity = fileIdentity(produced) ?: return@withContext renderMismatch()
        if (mastered) {
            if (mastering == null || identity.bytes == null || identity.mtimeNs == null) {
                return@withContext renderMismatch()
            }
        } else if (descriptor == null || descriptor.projectId != projectId || descriptor.revision != sourceRevision) {
            return@withContext renderMismatch()
        }
        if (!isCurrentWorkspace(workspace)) return@withContext workspaceChanged()

        suspend fun appliedAssetFailure(): JSONObject? {
            if (!isCurrentWorkspace(workspace)) return workspaceChanged()
            val response = client.execute("read_project", projectId = projectId)
            if (!isCurrentWorkspace(workspace)) return workspaceChanged()
            if (!response.optBoolean("ok")) {
                return failure("studio_delivery_project_unavailable", "暂时无法读取工作站工程。", "read_project")
            }
            val project = response.optJSONObject("result")?.optJSONObject("project")
            if (project == null || project.optString("id") != projectId || project.optLong("revision", -1L) != expectedRevision) {
                return failure("studio_delivery_revision_conflict", "工程修订已变化，请重新读取后交付。", "read_project_and_rebase")
            }
            val assets = project.optJSONArray("assets")
            val applied = assets != null && (0 until assets.length()).asSequence().mapNotNull(assets::optJSONObject).any { asset ->
                asset.optString("id") == assetId && asset.optString("path") == path &&
                    assetFormat(asset) == format && renderDescriptor(asset) == descriptor &&
                    masteringDescriptor(asset) == mastering && fileIdentity(asset) == identity
            }
            return if (applied) null else failure("studio_render_asset_not_applied",
                "当前工程中没有已应用的同一渲染素材。", "apply_render_job_result")
        }

        appliedAssetFailure()?.let { return@withContext it }
        val downloaded = client.downloadArtifact(path).getOrElse { error ->
            if (error is CancellationException) throw error
            return@withContext failure("studio_render_download_failed", "下载渲染音频失败。", "retry_artifact_download")
        }
        if (!isCurrentWorkspace(workspace)) return@withContext workspaceChanged()

        writeLock.withLock {
            result(id)?.let { return@withLock it.observation() }
            if (!isCurrentWorkspace(workspace)) return@withLock workspaceChanged()
            root.mkdirs()
            val bytes = downloaded.length()
            if (bytes > MAX_AUDIO_BYTES) return@withLock audioTooLarge()
            if (bytes !in 44..MAX_AUDIO_BYTES || (identity.bytes != null && identity.bytes != bytes)) {
                return@withLock invalidAudio()
            }
            if (root.usableSpace < bytes + RESERVED_BYTES) {
                return@withLock failure("studio_delivery_storage_full", "手机空间不足，未缓存 Mixtape。", "free_device_storage")
            }
            val staging = File(root, "." + id + "-" + UUID.randomUUID())
            val target = File(root, id)
            val audio = File(staging, "mix.wav")
            val resolvedTitle = title.trim().take(120).ifBlank { "Mixtape" }
            val duration = (format.frames * 1000L / format.rate).coerceAtLeast(1L)
            try {
                if (!staging.mkdir()) throw IOException("delivery_staging")
                app.pipo.nativeapp.data.agent.lifecycle.AgentStudioCleanup.noteTemporary(context, staging, "studio_delivery_staging")
                copyAudio(downloaded, audio, bytes)
                if (readWave(audio) != format) return@withLock invalidAudio()
                val metadata = JSONObject().put("id", id).put("workspace_key", workspace)
                    .put("conversation_epoch", conversationEpoch).put("project_id", projectId)
                    .put("revision", expectedRevision).put("asset_id", assetId).put("job_id", jobId)
                    .put("title", resolvedTitle).put("preview", preview).put("duration_ms", duration)
                    .put("created_at_ms", System.currentTimeMillis()).put("bytes", bytes)
                    .put("presentation", buildPresentation(workspace, jobId, projectId, sourceRevision, produced).json())
                File(staging, "record.json").outputStream().use { stream ->
                    stream.write(metadata.toString().toByteArray(Charsets.UTF_8))
                    stream.fd.sync()
                }
                coroutineContext.ensureActive()
                appliedAssetFailure()?.let { return@withLock it }
                if (!staging.renameTo(target)) throw IOException("delivery_commit")
                result(id)?.observation()
                    ?: failure("studio_delivery_readback_failed", "未能读回 Mixtape 缓存。", "retry_mixtape_delivery")
            } catch (error: CancellationException) {
                throw error
            } catch (_: IOException) {
                failure("studio_delivery_save_failed", "未能缓存 Mixtape。", "retry_mixtape_delivery")
            } finally {
                if (staging.exists()) staging.deleteRecursively()
            }
        }
    }

    /** Old cards can still play their local files after switching workstations. */
    fun result(id: String): StudioMixtapeRecord? {
        if (!validId(id) || app.pipo.nativeapp.data.agent.lifecycle.AgentStudioCleanup.deliveryExpired(context, id)) return null
        val directory = File(root, id).takeIf { it.isDirectory } ?: File(legacyRoot, id)
        val metadata = File(directory, "record.json")
        val audio = File(directory, "mix.wav")
        if (!metadata.isFile || metadata.length() !in 1..MAX_METADATA_BYTES || !audio.isFile ||
            !audio.canRead() || audio.length() !in 1..MAX_AUDIO_BYTES
        ) return null
        return runCatching {
            val record = AtomicFile(metadata).openRead().use { JSONObject(it.bufferedReader().readText()) }
            val projectId = record.getString("project_id")
            val assetId = record.getString("asset_id")
            val jobId = record.getString("job_id")
            val workspace = record.getString("workspace_key")
            val epoch = record.getLong("conversation_epoch")
            val revision = record.getLong("revision")
            val preview = record.getBoolean("preview")
            val duration = record.getLong("duration_ms")
            if (record.getString("id") != id || audio.length() != record.getLong("bytes") ||
                !validId(projectId) || !validId(assetId) || !validId(jobId) || epoch < 0L || revision < 1L ||
                duration < 1L || id != deliveryId(workspace, epoch, projectId, revision, assetId, jobId, preview)
            ) return null
            StudioMixtapeRecord(id, workspace, epoch, projectId, revision, assetId, jobId,
                record.getString("title"), preview, duration, record.getLong("created_at_ms"), audio,
                StudioMixPresentation.decode(record.optJSONObject("presentation")))
        }.getOrNull()
    }

    private suspend fun buildPresentation(workspace: String, jobId: String, projectId: String, revision: Long, asset: JSONObject): StudioMixPresentation {
        return try {
            val input = client.presentationSnapshot(workspace, jobId, projectId, revision, asset.optString("id"))
                ?: return StudioMixPresentation.EMPTY
            val base = StudioMixPresentationBuilder.build(context, workspace, input.getJSONObject("project"), input.getJSONObject("render"))
            val offsetMs = input.getLong("offset_frames") * 1000.0 / input.getInt("sample_rate")
            val endMs = offsetMs + input.getLong("frame_count") * 1000.0 / input.getInt("sample_rate")
            val sources = hydrateSourceArtwork(base.sources)
            val presentation = StudioMixPresentation(sources, base.segments.mapNotNull { segment ->
                val first = maxOf(segment.start,offsetMs); val last = minOf(segment.end,endMs)
                if (last <= first) null else {
                    fun original(v: Double) = segment.from + (v-segment.start)*(segment.to-segment.from)/(segment.end-segment.start)
                    StudioMixPresentation.Segment(segment.source,first-offsetMs,last-offsetMs,original(first),original(last),segment.lyrics)
                }
            },base.status)
            if (presentation.json().toString().toByteArray(Charsets.UTF_8).size > MAX_METADATA_BYTES - 16 * 1024)
                StudioMixPresentation(emptyList(), emptyList(), "presentation_metadata_budget") else presentation
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { StudioMixPresentation.EMPTY }
    }

    /** Resolve missing artwork only, against the exact already-selected source identity. */
    private suspend fun hydrateSourceArtwork(sources: List<NativeTrack>): List<NativeTrack> = coroutineScope {
        sources.map { track -> async {
            fun secure(url: String) = if (url.startsWith("http://")) "https://" + url.removePrefix("http://") else url
            track.artworkUrl?.takeIf(String::isNotBlank)?.let { return@async track.copy(artworkUrl = secure(it)) }
            val source = track.musicSource ?: return@async track
            val key = source.key + ":" + app.pipo.nativeapp.data.PipoGraph.music.accountKeyFor(source.providerId).orEmpty()
            val now = System.currentTimeMillis()
            val cached = coverLookups[key]?.takeIf { now-it.first < 10 * 60_000L }
            if (cached != null) return@async track.copy(artworkUrl = cached.second)
            val url = coverPermits.withPermit {
                try {
                    withTimeoutOrNull(8_000L) {
                        val provider = app.pipo.nativeapp.data.PipoGraph.music.provider(source.providerId)
                        provider.search("${track.title} ${track.artist}".take(240), 10, 0).items
                            .firstOrNull { candidate -> candidate.musicSource?.key == source.key && !candidate.artworkUrl.isNullOrBlank() }
                            ?.artworkUrl?.let(::secure)
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            }
            if (coverLookups.size >= 256) coverLookups.clear()
            coverLookups[key] = System.currentTimeMillis() to url
            track.copy(artworkUrl = url)
        } }.awaitAll()
    }

    suspend fun hydrateResult(id: String): StudioMixtapeRecord? = try { hydrateStoredResult(id) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { withContext(Dispatchers.IO) { result(id) } }

    suspend fun refreshMetadata(id: String, conversationEpoch: Long): JSONObject = withContext(Dispatchers.IO) {
        val prior = result(id)
        if (prior == null || prior.conversationEpoch != conversationEpoch || !isCurrentWorkspace(prior.workspaceKey))
            return@withContext failure("no_conversation_mixtape", "当前对话和工作站中没有这份 Mixtape。", "inspect_conversation_mixtape")
        val updated = try { hydrateStoredResult(id, force = true) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
        if (updated == null || updated.presentation.needsHydration || updated.presentation.segments.isEmpty())
            return@withContext failure("studio_metadata_mapping_unavailable", "保留的工程快照尚不足以恢复时间映射，原音频仍可播放。", "inspect_render_source_metadata")
                .put("result_id", id).put("mapping_status", updated?.presentation?.status ?: prior.presentation.status)
        metadataChanges.emit(id)
        val observed = withContext(Dispatchers.Main.immediate) {
            app.pipo.nativeapp.playback.PlayerPresentationState.snapshot("studio-mixtape:$id")
        }
        updated.observation().put("status", "metadata_refreshed").put("audio_unchanged", true)
            .put("player_presentation", observed)
    }

    private suspend fun hydrateStoredResult(id: String, force: Boolean = false): StudioMixtapeRecord? =
        app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate.withUse {
            withContext(Dispatchers.IO) {
                val prior = result(id) ?: return@withContext null
                if (!isCurrentWorkspace(prior.workspaceKey)) return@withContext prior
                val refreshMapping = force || prior.presentation.needsHydration
                val presentation = if (refreshMapping) {
                    val response = client.execute("get_job", projectId = prior.projectId, arguments = JSONObject().put("job_id", prior.jobId))
                    val job = response.optJSONObject("result") ?: return@withContext prior
                    if (!response.optBoolean("ok") || job.optString("job_id") != prior.jobId ||
                        job.optString("project_id") != prior.projectId || job.optString("state") != "completed") return@withContext prior
                    val jobResult = job.optJSONObject("result") ?: return@withContext prior
                    val asset = jobResult.optJSONObject("asset") ?: exportAsset(jobResult, prior.projectId, job.optLong("expected_revision",-1), prior.assetId) ?: return@withContext prior
                    if (asset.optString("id") != prior.assetId) return@withContext prior
                    buildPresentation(prior.workspaceKey, prior.jobId, prior.projectId, job.optLong("expected_revision",-1), asset)
                } else {
                    // A valid timeline does not mean its old source snapshots contain cover URLs.
                    if (prior.sourceTracks.none { it.artworkUrl.isNullOrBlank() }) return@withContext prior
                    val sources = hydrateSourceArtwork(prior.sourceTracks)
                    if (sources == prior.sourceTracks) return@withContext prior
                    StudioMixPresentation(sources, prior.presentation.segments, prior.presentation.status)
                }
                if (presentation.needsHydration || presentation.sources.size < prior.presentation.sources.size ||
                    presentation.status == "mapping_unverifiable_metadata_only" && prior.presentation.segments.isNotEmpty()) return@withContext prior
                writeLock.withLock {
                    val latest = result(id) ?: return@withLock null
                    if (!isCurrentWorkspace(prior.workspaceKey) || (refreshMapping && !force && !latest.presentation.needsHydration)) return@withLock latest
                    val updatedPresentation = if (refreshMapping) presentation else {
                        val covers = presentation.sources.associate { it.sourceKey to it.artworkUrl }
                        val sources = latest.sourceTracks.map { track ->
                            if (track.artworkUrl.isNullOrBlank()) track.copy(artworkUrl = covers[track.sourceKey]) else track
                        }
                        if (sources == latest.sourceTracks) return@withLock latest
                        StudioMixPresentation(sources, latest.presentation.segments, latest.presentation.status)
                    }
                    val file = AtomicFile(File(latest.audio.parentFile, "record.json"))
                    val record = file.openRead().use { JSONObject(it.bufferedReader().readText()) }
                    record.put("presentation", updatedPresentation.json())
                    val bytes = record.toString().toByteArray(Charsets.UTF_8)
                    if (bytes.size > MAX_METADATA_BYTES) return@withLock latest
                    val output = file.startWrite()
                    try { output.write(bytes); file.finishWrite(output) }
                    catch (error: Exception) { file.failWrite(output); throw error }
                    result(id)
                }
            }
        }

    /** Editing continuity is scoped to the current conversation and paired workstation. */
    fun latest(conversationEpoch: Long): StudioMixtapeRecord? {
        if (!client.paired) return null
        val workspace = client.workspaceKey
        return sequenceOf(root, legacyRoot).flatMap { it.listFiles().orEmpty().asSequence() }
            .distinctBy { it.name }.mapNotNull { result(it.name) }
            .filter { it.conversationEpoch == conversationEpoch && it.workspaceKey == workspace }
            .maxWithOrNull(compareBy<StudioMixtapeRecord> { it.createdAtMs }.thenBy { it.revision })
            ?.takeIf { isCurrentWorkspace(workspace) }
    }

    private fun isCurrentWorkspace(workspace: String): Boolean = client.paired && client.workspaceKey == workspace

    private fun workspaceChanged() =
        failure("studio_workspace_changed", "配对工作站已变化，本次交付已停止。", "read_project_on_current_workstation")

    private fun renderMismatch() =
        failure("studio_render_job_mismatch", "该素材与完成的工程渲染作业不一致。", "select_completed_render_asset")

    private fun invalidAudio() =
        failure("studio_render_invalid_audio", "下载文件的 WAV 格式、帧数或文件身份与渲染结果不一致。", "render_audio_again")

    private fun audioTooLarge() =
        failure("studio_render_audio_too_large", "成品音频超过 4 GiB 交付上限，请缩短渲染范围或降低采样率。",
            "select_smaller_render_range")

    private data class AudioFormat(val rate: Int, val channels: Int, val frames: Long)
    private data class FileIdentity(val bytes: Long?, val mtimeNs: Long?)
    private data class RenderDescriptor(
        val projectId: String, val revision: Long, val start: Long, val end: Long, val tail: Double, val trackIds: String?,
    )

    private fun renderDescriptor(asset: JSONObject): RenderDescriptor? {
        val render = asset.optJSONObject("metadata")?.optJSONObject("render") ?: return null
        val start = render.optLong("start_tick", -1L)
        val end = render.optLong("end_tick", -1L)
        val tail = render.optDouble("tail_seconds")
        if (start < 0L || end <= start || !tail.isFinite() || tail < 0.0) return null
        return RenderDescriptor(render.optString("project_id"), render.optLong("revision", -1L), start, end, tail,
            render.optJSONArray("track_ids")?.toString())
    }

    private fun masteringDescriptor(asset: JSONObject): String? =
        asset.optJSONObject("metadata")?.optJSONObject("mastering")?.toString()

    private fun exportAsset(result: JSONObject, projectId: String, revision: Long, assetId: String): JSONObject? {
        val delivery = result.optJSONObject("delivery") ?: return null
        if (delivery.optString("project_id") != projectId || delivery.optLong("revision", -1L) != revision) return null
        // New receipts identify the playable master directly, including when large
        // proposed-operation lists were moved to a separate artifact by the job store.
        result.optJSONObject("asset")?.takeIf {
            delivery.optString("asset_id") == assetId && it.optString("id") == assetId
        }?.let { return it }
        val operations = result.optJSONArray("proposed_operations") ?: return null
        return (0 until operations.length()).asSequence().mapNotNull(operations::optJSONObject)
            .filter { it.optString("type") == "register_asset" }.mapNotNull { it.optJSONObject("asset") }
            .singleOrNull { it.optString("id") == assetId }
    }

    private fun fileIdentity(asset: JSONObject): FileIdentity? {
        val identity = asset.optJSONObject("metadata")?.optJSONObject("file_identity")
            ?: return FileIdentity(null, null)
        val bytes = identity.optLong("size", -1L).takeIf { it in 44..MAX_AUDIO_BYTES }
        val mtimeNs = identity.optLong("mtime_ns", -1L).takeIf { it > 0L }
        if (identity.has("size") && bytes == null || identity.has("mtime_ns") && mtimeNs == null) return null
        return FileIdentity(bytes, mtimeNs)
    }

    private fun assetFormat(asset: JSONObject): AudioFormat? {
        val rate = asset.optInt("sample_rate")
        val channels = asset.optInt("channels")
        val frames = asset.optLong("frames")
        if (rate !in 8_000..384_000 || channels !in 1..2 || frames !in 1..MAX_AUDIO_BYTES / (channels * 2)) return null
        return AudioFormat(rate, channels, frames)
    }

    private suspend fun copyAudio(source: File, target: File, bytes: Long) {
        source.inputStream().buffered().use { input ->
            target.outputStream().use { output ->
                val block = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    coroutineContext.ensureActive()
                    val count = input.read(block)
                    if (count == -1) break
                    total += count
                    if (total > bytes) throw IOException("delivery_changed")
                    output.write(block, 0, count)
                }
                if (total != bytes) throw IOException("delivery_short_copy")
                output.fd.sync()
            }
        }
    }

    private fun readWave(file: File): AudioFormat? = RandomAccessFile(file, "r").use { input ->
        if (input.tag() != "RIFF") return null
        val riffEnd = input.uint32() + 8L
        if (riffEnd != input.length() || input.tag() != "WAVE") return null
        var rate = 0
        var channels = 0
        var alignment = 0
        var dataBytes = -1L
        var chunks = 0
        while (input.filePointer + 8L <= riffEnd) {
            if (++chunks > 1024) return null
            val type = input.tag()
            val size = input.uint32()
            val next = input.filePointer + size + (size and 1L)
            if (next > riffEnd) return null
            when (type) {
                "fmt " -> {
                    if (size < 16L || rate != 0) return null
                    var encoding = input.uint16()
                    channels = input.uint16()
                    val sampleRate = input.uint32()
                    val byteRate = input.uint32()
                    alignment = input.uint16()
                    val bits = input.uint16()
                    if (encoding == 0xfffe) {
                        if (size < 40L || input.uint16() < 22 || input.uint16() != bits) return null
                        input.uint32() // Channel mask.
                        encoding = input.uint16()
                        val suffix = ByteArray(14).also { input.readFully(it) }
                        if (!suffix.contentEquals(EXTENSIBLE_GUID_SUFFIX)) return null
                    }
                    if (sampleRate !in 8_000L..384_000L || channels !in 1..2 ||
                        !(encoding == 1 && bits in setOf(16, 24, 32) || encoding == 3 && bits == 32) ||
                        alignment != channels * (bits / 8) || byteRate != sampleRate * alignment
                    ) return null
                    rate = sampleRate.toInt()
                }
                "data" -> {
                    if (dataBytes >= 0L) return null
                    dataBytes = size
                }
            }
            input.seek(next)
        }
        if (rate == 0 || dataBytes <= 0 || dataBytes % alignment != 0L || input.filePointer != riffEnd) return null
        AudioFormat(rate, channels, dataBytes / alignment)
    }

    private fun RandomAccessFile.tag(): String = ByteArray(4).also { readFully(it) }.toString(Charsets.US_ASCII)
    private fun RandomAccessFile.uint16(): Int = readUnsignedByte() or (readUnsignedByte() shl 8)
    private fun RandomAccessFile.uint32(): Long = uint16().toLong() or (uint16().toLong() shl 16)

    private fun hasArtifact(artifacts: JSONArray?, path: String): Boolean =
        artifacts != null && (0 until artifacts.length()).any { artifacts.optString(it) == path }

    private fun validId(id: String): Boolean = UUID_PATTERN.matches(id)

    private fun deliveryId(
        workspace: String, epoch: Long, projectId: String, revision: Long, assetId: String, jobId: String, preview: Boolean,
    ): String = UUID.nameUUIDFromBytes("$workspace:$epoch:$projectId:$revision:$assetId:$jobId:$preview".toByteArray(Charsets.UTF_8)).toString()

    private fun failure(code: String, reason: String, action: String): JSONObject =
        JSONObject().put("ok", false).put("status", "failed").put("error_code", code).put("failure",
            JSONObject().put("code", code).put("stage", "mixtape_delivery").put("reason", reason)
                .put("retryable", false).put("repair_actions", JSONArray().put(JSONObject().put("action", action))))

    private companion object {
        val UUID_PATTERN = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        val EXTENSIBLE_GUID_SUFFIX = byteArrayOf(0, 0, 0, 0, 0x10, 0, 0x80.toByte(), 0, 0, 0xaa.toByte(), 0, 0x38, 0x9b.toByte(), 0x71)
        const val MAX_AUDIO_BYTES = StudioArtifactLimits.MAX_BYTES
        const val MAX_METADATA_BYTES = 2L * 1024L * 1024L
        const val RESERVED_BYTES = 16L * 1024L * 1024L
    }
}
