package app.pipo.nativeapp.data.studio

import android.content.Context
import android.util.AtomicFile
import androidx.media3.common.util.UnstableApi
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.NativeTrackJson
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.dj.station.DjStationResolver
import app.pipo.nativeapp.data.dj.station.mixtapeAudioKey
import app.pipo.nativeapp.playback.MediaCacheAudioFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Transfers chosen audio only. The model decides whether/how to import, edit or render it. */
@UnstableApi
class StudioChatSources(context: Context, private val client: MusicStudioClient) {
    private val context = context.applicationContext

    fun projectId(conversationEpoch: Long): String? = synchronized(this) {
        read(File(root(), "conversation-$conversationEpoch.json"))?.optString("project_id")
            ?.takeIf(::validId)
    }

    fun bindProject(conversationEpoch: Long, projectId: String) = synchronized(this) {
        require(validId(projectId))
        write(File(root(), "conversation-$conversationEpoch.json"), JSONObject()
            .put("project_id", projectId).put("workspace_key", client.workspaceKey)
            .put("conversation_epoch", conversationEpoch).put("updated_at_ms", System.currentTimeMillis()))
    }

    suspend fun prepare(track: NativeTrack, transferId: String, externalEpoch: Long? = null): JSONObject = app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate.withUse {
        prepareWithLease(track, transferId, externalEpoch)
    }

    private suspend fun prepareWithLease(track: NativeTrack, transferId: String, externalEpoch: Long?): JSONObject = withContext(Dispatchers.IO) {
        if (!client.paired) return@withContext failure("studio_not_paired", "制作工作站未连接。")
        if (!validId(transferId)) return@withContext failure("invalid_transfer_id", "素材传递缺少稳定的操作 ID。")
        val workspaceKey = client.workspaceKey
        val conversationEpoch = externalEpoch ?: PipoGraph.petMemory.conversationEpoch()
        if (app.pipo.nativeapp.data.agent.lifecycle.AgentStudioCleanup.chatUploadRetired(context, workspaceKey, transferId))
            return@withContext failure("source_transfer_record_expired", "这次素材传递记录已按 24 小时规则回收；原始素材仍在，请使用新的传递操作 ID。")
        val receiptFile = File(root(), "uploads/$transferId.json")
        val prior = read(receiptFile)
        if (prior != null && (prior.optString("track_id") != track.id || prior.optString("workspace_key") != workspaceKey)) {
            return@withContext failure("source_identity_conflict", "同一传递操作不能更换歌曲。")
        }
        prior?.optJSONObject("receipt")?.let {
            prior.put("conversation_epoch", conversationEpoch).put("updated_at_ms", System.currentTimeMillis()).put("transfer_id", transferId)
            write(receiptFile, prior)
            return@withContext JSONObject(it.toString()).put("reused", true)
        }
        val resolver = DjStationResolver(PipoGraph.repository, PipoGraph.music)
        val pinned = prior?.optJSONObject("source")?.let { row ->
            NativeTrackJson.decode(row)?.copy(streamCacheKey = row.optString("streamCacheKey").takeIf(String::isNotBlank))
        }
        val resolved = when {
            pinned != null -> resolver.refreshExactTrack(pinned)
            track.mixtapeAudioKey() != null -> resolver.refreshExactTrack(track)
            else -> resolver.playableTrack(track)
        } ?: return@withContext failure("full_audio_unavailable", "未取得这首歌确定版本的完整音频，不能用试听片段代替。")
        val audioKey = resolved.mixtapeAudioKey()
            ?: return@withContext failure("source_version_missing", "音源缺少可核对的版本身份。")
        if (pinned != null && pinned.mixtapeAudioKey() != audioKey) {
            return@withContext failure("source_version_changed", "歌曲音源版本已变化，请重新选择素材。")
        }
        val record = JSONObject().put("track_id", track.id).put("workspace_key", workspaceKey)
            .put("conversation_epoch", conversationEpoch).put("updated_at_ms", System.currentTimeMillis()).put("transfer_id", transferId)
            .put("source", NativeTrackJson.encode(resolved).put("streamCacheKey", resolved.streamCacheKey))
        write(receiptFile, record)
        val lease = MediaCacheAudioFiles.acquire(context, resolved.streamUrl, resolved.streamCacheKey, 90_000L)
            ?: return@withContext failure("source_download_timeout", "完整音频尚未准备好，请稍后重新取得同一版本。")
        lease.use {
            if (workspaceKey != client.workspaceKey) return@withContext failure("studio_connection_changed", "制作工作站已切换，请重新核对素材。")
            val extension = lease.file.extension.lowercase().takeIf { it in AUDIO_EXTENSIONS }
                ?: return@withContext failure("unsupported_audio_container", "当前素材格式无法由工作站导入。")
            val uploaded = client.uploadAudio(lease.file, "$transferId.$extension", transferId)
            if (!uploaded.optBoolean("ok")) return@withContext uploaded
            if (workspaceKey != client.workspaceKey) return@withContext failure("studio_connection_changed", "上传期间切换了制作工作站，未把结果绑定到新工作站。")
            val artifact = uploaded.optString("artifact")
            if (!artifact.startsWith("media/") || uploaded.optLong("bytes") != lease.file.length()) {
                return@withContext failure("source_upload_unconfirmed", "工作站未确认收到完整素材。")
            }
            val result = JSONObject().put("ok", true).put("path", artifact)
                .put("name", "${resolved.title} · ${resolved.artist}")
                .put("bytes", uploaded.optLong("bytes")).put("track_id", track.id)
                .put("audio_version", audioKey).put("duration_ms", resolved.durationMs)
                .put("registered_in_project", false)
                .put("message", if (client.usingLocal) "完整音频已准备到手机制作空间；可按需要导入工程，尚未剪辑或修改歌曲。" else "完整音频已传到当前工作站；可按需要导入工程，尚未剪辑或修改歌曲。")
            record.put("receipt", result).put("updated_at_ms", System.currentTimeMillis())
            write(receiptFile, record)
            result
        }
    }

    private fun root(): File = File(context.filesDir, "studio-chat/${client.workspaceKey}").apply { mkdirs() }

    private fun read(file: File): JSONObject? {
        val atomic = AtomicFile(file)
        if (!atomic.baseFile.exists() && !File(file.path + ".bak").exists()) return null
        return atomic.openRead().use { JSONObject(it.bufferedReader().readText()) }
    }

    private fun write(file: File, value: JSONObject) {
        file.parentFile?.mkdirs()
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
            out.write(value.toString().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(out)
        } catch (error: Exception) {
            atomic.failWrite(out)
            throw error
        }
    }

    private fun failure(code: String, reason: String) = MusicStudioClient.failure(code, reason, "inspect_source_or_workstation")
    private fun validId(value: String): Boolean = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

    companion object {
        internal fun sourceForPath(context: Context, workspace: String, path: String, expectedBytes: Long? = null): NativeTrack? {
            if (workspace != "android-local-v1" || !Regex("media/[A-Za-z0-9._/-]{1,240}").matches(path) || path.contains("..")) return null
            val folder = File(context.filesDir, "studio-chat/$workspace/uploads")
            val files = folder.listFiles().orEmpty()
            if (files.size > 2048) return null
            val matches = files.asSequence().filter { it.isFile && it.length() in 1..65_536 }
                .mapNotNull { file ->
                    try {
                        val row = AtomicFile(file).openRead().use { JSONObject(it.bufferedReader().readText()) }
                        val transfer = row.optString("transfer_id")
                        val receipt = row.optJSONObject("receipt")
                        val validTransfer = runCatching { UUID.fromString(transfer).toString() == transfer }.getOrDefault(false)
                        if (!validTransfer || row.optString("workspace_key") != workspace || file.name != "$transfer.json" ||
                            receipt == null || receipt.optString("path") != path || expectedBytes != null && receipt.optLong("bytes",-1) != expectedBytes) null
                        else row.optJSONObject("source")?.let { NativeTrackJson.decode(it) }
                    } catch (_: Exception) { null }
                }.toList()
            return matches.firstOrNull()?.takeIf { first -> matches.all { it.sourceKey == first.sourceKey && it.id == first.id } }
        }


        val AUDIO_EXTENSIONS = setOf("wav", "flac", "mp3", "m4a", "aac", "ogg", "aif", "aiff", "opus", "mp4")
    }
}
