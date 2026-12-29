package app.pipo.nativeapp.data.studio.local

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import app.pipo.nativeapp.data.studio.MusicStudioClient
import app.pipo.nativeapp.data.studio.StudioToolScope
import app.pipo.nativeapp.data.dj.station.VocalSeparator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.coroutineContext

/** Runs the same versioned project/tool protocol in the application's private storage. */
class LocalStudioEngine(private val context: Context) {
    val root = File(context.filesDir, "music-studio-local").apply { mkdirs() }
    val store = LocalStudioStore(root)
    private val uploadLock = Mutex()
    private val jobs by lazy { LocalStudioJobs(context, root, store, ::runTool) }
    private val contract by lazy { context.assets.open("studio_tool_contract.json").bufferedReader().use { JSONObject(it.readText()) } }

    internal fun presentationSnapshot(jobId: String, projectId: String, revision: Long, assetId: String): JSONObject? =
        jobs.presentationSnapshot(jobId, projectId, revision, assetId)

    val jobTools: Set<String> get() = (LocalStudioAudio.tools + LocalStudioMedia.tools +
        LocalStudioAnalysis.tools + LocalStudioAudioEdit.tools + LocalStudioHandoff.tools + LocalStudioSeparation.tools +
        LocalStudioMetering.tools + LocalStudioDelivery.tools).intersect(StudioToolScope.tools)

    fun capabilities(query: JSONObject? = null): JSONObject {
        val requested = query?.optJSONArray("tool_names")?.let { names ->
            (0 until names.length()).map { names.optString(it) }.toSet()
        }.orEmpty()
        val allArguments = contract.getJSONObject("arguments")
        val args = if (query == null) allArguments.copyJson() else JSONObject().apply {
            requested.forEach { name -> allArguments.optJSONObject(name)?.let { put(name, it.copyJson()) } }
        }
        args.optJSONObject("separate_stems")?.put("model_id", "android-umxhq-int8; bundled on-device Open-Unmix")
        args.optJSONObject("normalize_master")?.put("sample_rate", "Output: 8000..192000; defaults to input rate capped at 192000. Input WAV may be up to 384000.")
        args.optJSONObject("set_fx_chain")?.put("effects", LocalStudioEffects.capabilities())
        val rows = JSONArray()
        jobTools.sorted().forEach { name ->
            val row = JSONObject().put("name", name).put("available", true)
                .put("arguments", args.optJSONObject(name) ?: JSONObject()).put("missing_backends", JSONArray())
                .put("requires_project", true).put("requires_revision", true)
                .put("requires_operation_id", true)
                .put("execution", "job")
            when (name) {
                "separate_stems" -> if (!VocalSeparator.layersAvailable(context)) row.put("available", false)
                    .put("missing_backends", JSONArray().put("bundled_open_unmix_models"))
                "set_fx_chain" -> row.put("limitations", "Built-in Android effects are available. Desktop VST/AU binary hosting is unavailable.")
                "analyze_render_audio" -> row.put("limitations", "Local measurements only; no configured audio-listening model.")
            }
            rows.put(row)
        }
        val result = JSONObject().put("schema_version", 1).put("project_schema_version", 1)
            .put("execution", "android_local").put("requires_pairing", false)
            .put("limits", JSONObject().put("project_sample_rate_min", 8000).put("project_sample_rate_max", 384000)
                .put("master_output_sample_rate_max", 192000).put("max_artifact_bytes", LocalStudioJobs.MAX_ARTIFACT_BYTES)
                .put("reserved_storage_bytes", LocalStudioJobs.MIN_FREE_BYTES).put("max_tracks", 64))
            .put("direct_tools", JSONArray(DIRECT.sorted())).put("tools", rows).put("job_tools", JSONArray(jobTools.sorted()))
            .put("arguments", args).put("project_edit_operations", contract.getJSONObject("project_edit_operations"))
            .put("time_units", contract.getJSONObject("time_units"))
            .put("backends", JSONObject().put("android_pcm", JSONObject().put("available", true))
                .put("signalsmith_stretch", JSONObject().put("available", true))
                .put("desktop_plugin_host", JSONObject().put("available", false)))
            .put("plugins", JSONArray()).put("audio_review", JSONObject().put("available", false)
                .put("reason", "仅提供本地音频测量；尚未配置可听音频的模型。"))
            .put("listening_verified", false)
        val receipt = StudioToolScope.capabilities(success("get_studio_capabilities", result))
        return if (query == null) receipt else StudioToolScope.queryCapabilities(receipt, query)
    }

    suspend fun execute(tool: String, projectId: String?, expectedRevision: Long?, operationId: String?, args: JSONObject): JSONObject = app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate.withUse {
        executeWithLease(tool, projectId, expectedRevision, operationId, args)
    }

    private suspend fun executeWithLease(tool: String, projectId: String?, expectedRevision: Long?, operationId: String?, args: JSONObject): JSONObject =
        withContext(Dispatchers.IO) {
            try {
                if (tool !in StudioToolScope.tools) throw LocalStudioException("tool_retired", "当前只提供原曲衔接与音频编辑工具，原创制作已移除。", repair = "get_studio_capabilities")
                if (tool == "get_studio_capabilities") return@withContext capabilities()
                val result = when (tool) {
                    "list_projects" -> if (args.has("limit")) store.queryProjects(args) else JSONObject().put("projects", store.listProjects())
                    "open_project" -> JSONObject().put("project", if (!projectId.isNullOrBlank()) store.get(projectId) else {
                        val id = args.optString("project_id")
                        if (!validId(id)) throw LocalStudioException("missing_project_id", "新工程需要固定 UUID，重试才能复用同一工程。")
                        val name = args.optString("name", "新歌曲"); val rate = args.optInt("sample_rate", 48000); val channels = args.optInt("channels", 2)
                        try { store.create(name, rate, channels, id) } catch (error: LocalStudioException) {
                            if (error.code != "project_exists") throw error
                            store.get(id).also { p ->
                                if (p.getString("name") != name || p.getInt("sample_rate") != rate || p.getInt("channels") != channels)
                                    throw LocalStudioException("project_identity_conflict", "工程 ID 已用于不同创建参数。", repair = "read_project")
                            }
                        }
                    })
                    "get_job" -> jobs.get(args.getString("job_id"))
                    "list_jobs" -> if (args.has("limit")) jobs.queryJobs(projectId, args) else JSONObject().put("jobs", jobs.list(projectId))
                    "cancel_job" -> jobs.cancel(args.getString("job_id"))
                    "retry_job" -> jobs.retry(args.getString("job_id"), if (args.has("expected_attempt")) {
                        val attempt = args.opt("expected_attempt")
                        if (attempt !is Number || attempt.toDouble() != attempt.toInt().toDouble() || attempt.toInt() < 1)
                            throw LocalStudioException("invalid_job_attempt", "expected_attempt 必须为正整数。")
                        attempt.toInt()
                    } else null)
                    "read_project" -> {
                        val project = store.get(requireProject(projectId))
                        if (args.has("section")) return@withContext success(tool, LocalStudioQuery.project(project, args))
                        val expired = JSONArray()
                        val assets = project.optJSONArray("assets")
                        if (assets != null) for (index in 0 until assets.length()) {
                            val asset = assets.getJSONObject(index)
                            if (app.pipo.nativeapp.data.agent.lifecycle.AgentStudioCleanup.artifactExpired(context, asset.optString("path")))
                                expired.put(JSONObject().put("asset_id", asset.optString("id")).put("path", asset.optString("path")))
                        }
                        JSONObject().put("project", project).put("expired_artifacts", expired)
                            .put("artifacts_message", if (expired.length() == 0) "" else "部分成品音频缓存已清理，工程结构和原始素材已保留。")
                    }
                    else -> {
                        val id = requireProject(projectId)
                        if (expectedRevision == null || expectedRevision < 0 || operationId.isNullOrBlank())
                            throw LocalStudioException("missing_revision_or_operation", "编辑或制作需要当前修订及稳定操作 ID。", repair = "read_project")
                        when (tool) {
                            "apply_project_ops", "apply_job_result" -> {
                                val ops = if (tool == "apply_project_ops") args.getJSONArray("operations") else {
                                    val job = jobs.get(args.getString("job_id"))
                                    if (job.optBoolean("record_expired")) throw LocalStudioException("job_record_expired",
                                        "作业工作记录已按 24 小时规则回收，请从保留工程用新的操作 ID 重新发起作业。", repair = "read_project_and_start_new_job")
                                    if (job.optBoolean("artifacts_expired")) throw LocalStudioException("artifacts_expired",
                                        "成品音频缓存已清理，请用新的操作 ID 重新渲染。", repair = "render_audio_again")
                                    if (job.optString("project_id") != id || job.optString("state") != "completed")
                                        throw LocalStudioException("invalid_job_result", "只能应用当前工程已完成作业的结果。")
                                    if (job.getLong("expected_revision") != expectedRevision)
                                        throw LocalStudioException("revision_conflict", "作业来源修订不同，请重新读取工程。", repair = "read_project_and_rebase")
                                    if (job.optString("tool") !in StudioToolScope.tools) throw LocalStudioException("tool_retired", "此作业来自已移除的原创制作工具，不能继续应用。")
                                    val payload = job.getJSONObject("result")
                                    payload.optJSONArray("proposed_operations") ?: artifact(payload.getString("proposed_operations_artifact")).let { file ->
                                        if (file.length() > 32L * 1024 * 1024) throw LocalStudioException("operations_too_large", "工程修改结果超过当前容量。")
                                        JSONArray(file.readText())
                                    }
                                }
                                if (StudioToolScope.containsOriginalProduction(ops)) throw LocalStudioException("original_production_removed", "当前仅支持已有音频的衔接编辑，不能创建乐器或 MIDI 制作内容。")
                                if (ops.length() > 10000) throw LocalStudioException("invalid_operations", "一次最多应用10000项编辑。")
                                ops.objects().filter { it.optString("type") == "register_asset" }
                                    .forEach { artifact(it.getJSONObject("asset").getString("path")) }
                                store.apply(id, expectedRevision, operationId, ops)
                            }
                            "undo_project_ops" -> store.undo(id, expectedRevision, operationId)
                            "redo_project_ops" -> store.redo(id, expectedRevision, operationId)
                            else -> {
                                if (tool !in jobTools) throw LocalStudioException("unknown_tool", "手机未注册此制作工具。", repair = "get_studio_capabilities")
                                jobs.submit(tool, id, expectedRevision, operationId, args)
                            }
                        }
                    }
                }
                success(tool, result, when {
                    result.optBoolean("record_expired") -> "record_expired"
                    tool in jobTools -> "accepted"
                    else -> "succeeded"
                }).also { if (result.optBoolean("record_expired")) it.put("record_expired", true) }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { failure(error) }
        }

    suspend fun runPending(beforeExecute: suspend (String) -> Unit = {}): Boolean = jobs.runPending(beforeExecute)

    private suspend fun runTool(tool: String, ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        ctx.checkCancelled()
        if (tool !in jobTools) throw LocalStudioException("tool_retired", "此作业属于已移除的原创制作能力。")
        return LocalStudioAudio.execute(tool, ctx, args)
            ?: LocalStudioMedia.execute(tool, ctx, args) ?: LocalStudioAnalysis.execute(tool, ctx, args)
            ?: LocalStudioAudioEdit.execute(tool, ctx, args) ?: LocalStudioHandoff.execute(tool, ctx, args)
            ?: LocalStudioSeparation.execute(tool, ctx, args)
            ?: LocalStudioMetering.execute(tool, ctx, args) ?: LocalStudioDelivery.execute(tool, ctx, args)
            ?: throw LocalStudioException("unknown_tool", "没有可执行此工具的手机后端。")
    }

    suspend fun importFile(uri: Uri, filename: String, uploadId: String?): JSONObject = app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate.withUse {
        importFileWithLease(uri, filename, uploadId)
    }

    private suspend fun importFileWithLease(uri: Uri, filename: String, uploadId: String?): JSONObject = withContext(Dispatchers.IO) {
        try {
            val id = uploadId ?: newStudioId()
            if (!validId(id) || filename.isBlank() || filename.any { it.isISOControl() || it == '/' || it == '\\' })
                throw LocalStudioException("invalid_upload_filename", "素材名称或传递操作 ID 无效。")
            val ext = filename.substringAfterLast('.', "").lowercase()
            if (ext !in setOf("wav", "flac", "mp3", "aac", "m4a", "ogg", "opus", "mp4", "aif", "aiff", "zip"))
                throw LocalStudioException("unsupported_audio_container", "无法导入此文件类型。")
            uploadLock.withLock {
                val receipts = File(root, "uploads").apply { mkdirs() }
                val receipt = AtomicFile(File(receipts, "$id.json"))
                val prior = if (receipt.baseFile.isFile) receipt.openRead().bufferedReader().use { JSONObject(it.readText()) } else null
                if (prior != null && prior.optString("name") != filename) throw LocalStudioException("upload_id_conflict", "同一传递 ID 不能用于不同素材。")
                val relative = "media/$id.$ext"
                val destination = artifact(relative, false)
                destination.parentFile?.mkdirs()
                val part = File(destination.parentFile, ".$id.part")
                try {
                    val source = context.contentResolver.openInputStream(uri) ?: throw IOException("source_unavailable")
                    var count = 0L
                    source.use { input ->
                        val block = ByteArray(65536)
                        if (prior != null || destination.isFile) {
                            // Publication can precede the receipt if the process dies. Recover only
                            // after comparing the entire pinned source, never from size alone.
                            if (!destination.isFile || prior != null && destination.length() != prior.getLong("bytes")) throw LocalStudioException("upload_receipt_unavailable", "手机素材回执与文件不一致。")
                            destination.inputStream().buffered().use { previous ->
                                val comparison = ByteArray(block.size)
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val n = input.read(block); if (n < 0) break
                                    var offset = 0
                                    while (offset < n) { val got = previous.read(comparison, offset, n-offset); if (got < 0) break; offset += got }
                                    if (offset != n || (0 until n).any { block[it] != comparison[it] }) throw LocalStudioException("upload_id_conflict", "原传递 ID 已对应不同文件内容。")
                                    count += n
                                }
                                if (previous.read() != -1) throw LocalStudioException("upload_id_conflict", "文件长度与原素材不同。")
                            }
                        } else {
                            if (destination.exists()) throw LocalStudioException("upload_receipt_unavailable", "素材文件存在但缺少完整回执。")
                            app.pipo.nativeapp.data.agent.lifecycle.AgentStudioCleanup.noteTemporary(context, part, "studio_upload_part")
                            part.outputStream().use { output ->
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val n = input.read(block); if (n < 0) break
                                    count += n
                                    if (count > MAX_IMPORT_BYTES || root.usableSpace < 64L * 1024 * 1024)
                                        throw LocalStudioException("mobile_storage_limit", "素材过大或手机空间不足。", repair = "free_local_storage_or_shorten_source")
                                    output.write(block,0,n)
                                }
                                if (count == 0L) throw LocalStudioException("empty_audio", "素材文件为空。")
                                output.fd.sync()
                            }
                            if (!part.renameTo(destination)) throw IOException("media_commit_failed")
                        }
                    }
                    val result = JSONObject().put("ok", true).put("status", "uploaded").put("artifact", relative)
                        .put("name", filename).put("bytes", count).put("registered_in_project", false)
                    if (prior == null) {
                        val output = receipt.startWrite()
                        try { output.write(result.toString().toByteArray()); receipt.finishWrite(output) }
                        catch (error: Exception) { receipt.failWrite(output); throw error }
                    }
                    result
                } finally { part.delete() }
            }
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { failure(error) }
    }

    fun artifact(relative: String, mustExist: Boolean = true): File {
        if (mustExist && app.pipo.nativeapp.data.agent.lifecycle.AgentStudioCleanup.artifactExpired(context, relative))
            throw LocalStudioException("artifacts_expired", "成品音频缓存已清理，工程与原始素材仍在。", repair = "render_audio_again")
        if (File(relative).isAbsolute || relative.split('/').any { it == ".." } ||
            relative.substringBefore('/') !in setOf("media", "renders")) throw LocalStudioException("invalid_artifact_path", "产物路径不属于手机制作目录。")
        val file = File(root, relative).canonicalFile
        if (!file.toPath().startsWith(root.canonicalFile.toPath()) || (mustExist && !file.isFile))
            throw LocalStudioException("artifact_not_found", "手机制作文件不存在。")
        return file
    }

    private fun requireProject(id: String?): String = id?.takeIf(::validId)
        ?: throw LocalStudioException("missing_project_id", "制作工具需要有效工程 ID。")

    companion object {
        private const val MAX_IMPORT_BYTES = 1024L * 1024 * 1024
        private val DIRECT = setOf("get_studio_capabilities", "list_projects", "open_project", "read_project", "apply_project_ops",
            "undo_project_ops", "redo_project_ops", "get_job", "list_jobs", "cancel_job", "retry_job", "apply_job_result")
        private fun validId(id: String): Boolean = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
        private fun success(tool: String, result: JSONObject, status: String = "succeeded") = JSONObject()
            .put("ok", true).put("status", status).put("tool", tool).put("result", result).put("listening_verified", false)
        fun failure(error: Exception): JSONObject {
            val known = error as? LocalStudioException
            return MusicStudioClient.failure(known?.code ?: "local_studio_failed", known?.message ?: "手机制作操作失败，未确认成功，请检查原工程和作业。",
                known?.repair ?: "inspect_job_and_project_before_retry").also { response ->
                    response.getJSONObject("failure").put("stage", "android_local")
                        .put("details", known?.details ?: JSONObject().put("exception_type", error.javaClass.simpleName))
                }
        }
    }
}
