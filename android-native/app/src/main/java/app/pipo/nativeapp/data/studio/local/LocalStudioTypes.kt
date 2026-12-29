package app.pipo.nativeapp.data.studio.local

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.Collections
import java.util.concurrent.CancellationException

class LocalStudioException(
    val code: String,
    message: String,
    val details: JSONObject = JSONObject(),
    val repair: String = "correct_tool_arguments",
) : Exception(message)

data class LocalStudioPcm(
    val sampleRate: Int, val channels: Int, val samples: FloatArray, val channelMask: Int? = null,
) {
    val frames: Long get() = samples.size.toLong() / channels
}

class LocalStudioJobContext(
    val context: Context,
    val root: File,
    val project: JSONObject,
    val jobId: String,
    val attempt: Int,
    private val cancelled: () -> Boolean,
    private val report: (Double, String) -> Unit,
    private val outputs: MutableSet<File> = Collections.synchronizedSet(linkedSetOf()),
) {
    fun checkCancelled() {
        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("制作作业已取消")
    }

    fun progress(value: Double, message: String) { checkCancelled(); report(value.coerceIn(0.0, 1.0), message) }

    fun withProject(value: JSONObject, progressOffset: Double = 0.0, progressScale: Double = 1.0,
                    progressPrefix: String = ""): LocalStudioJobContext =
        LocalStudioJobContext(context, root, value, jobId, attempt, cancelled, { fraction, message ->
            progress(progressOffset + progressScale * fraction, progressPrefix + message)
        }, outputs)

    /** Call before creating a derived file. Existing inputs and reusable cache entries are never owned. */
    fun trackOutput(file: File) {
        val target = file.canonicalFile
        if (!target.toPath().startsWith(root.canonicalFile.toPath()))
            throw LocalStudioException("invalid_artifact_path", "制作输出必须位于手机制作目录。")
        if (!target.exists()) outputs.add(target)
    }

    /** Used only after a failed/cancelled attempt has a durable terminal receipt. */
    fun cleanupOutputs() {
        val created = synchronized(outputs) { outputs.toList() }
        created.forEach { if (it.isFile) it.delete() }
    }

    fun file(relative: String, mustExist: Boolean = true): File {
        if (mustExist && app.pipo.nativeapp.data.agent.lifecycle.AgentStudioCleanup.artifactExpired(context, relative))
            throw LocalStudioException("artifacts_expired", "引用的成品音频缓存已清理，请重新渲染。", repair = "render_audio_again")
        val path = File(root, relative).canonicalFile
        val base = root.canonicalFile
        if (File(relative).isAbsolute || relative.split('/').any { it == ".." } ||
            !path.toPath().startsWith(base.toPath()) || relative.substringBefore('/') !in setOf("media", "renders")) {
            throw LocalStudioException("invalid_artifact_path", "素材路径必须位于手机制作目录的 media 或 renders 内。")
        }
        if (mustExist && !path.isFile) throw LocalStudioException("artifact_not_found", "引用的音频或工程文件不存在。")
        if (!mustExist) trackOutput(path)
        return path
    }

    fun asset(id: String): JSONObject = project.optJSONArray("assets").objects().firstOrNull { it.optString("id") == id }
        ?: throw LocalStudioException("asset_not_found", "工程中未找到指定素材。", JSONObject().put("asset_id", id))

    fun track(id: String): JSONObject = project.optJSONArray("tracks").objects().firstOrNull { it.optString("id") == id }
        ?: throw LocalStudioException("track_not_found", "工程中未找到指定音轨。", JSONObject().put("track_id", id))

    fun result(operations: JSONArray = JSONArray(), artifacts: JSONArray = JSONArray()): JSONObject = JSONObject()
        .put("source_revision", project.getLong("revision")).put("proposed_operations", operations)
        .put("artifacts", artifacts).put("requires_apply", operations.length() > 0).put("listening_verified", false)
}

fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else
    (0 until length()).map { getJSONObject(it) }

fun JSONObject.copyJson(): JSONObject = JSONObject(toString())
fun newStudioId(): String = UUID.randomUUID().toString()
