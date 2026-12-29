package app.pipo.nativeapp.data.studio

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import app.pipo.nativeapp.data.studio.local.LocalStudioEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Phone execution is the default. Optional workstation credentials stay in AndroidKeyStore. */
class MusicStudioClient(context: Context) {
    private val context = context.applicationContext
    private val prefs = this.context.getSharedPreferences("pipo-music-studio", Context.MODE_PRIVATE)
    private val local by lazy { LocalStudioEngine(this.context) }
    internal fun presentationSnapshot(workspace: String, jobId: String, projectId: String, revision: Long, assetId: String): JSONObject? =
        if (usingLocal && workspace == "android-local-v1" && workspaceKey == workspace)
            local.presentationSnapshot(jobId, projectId, revision, assetId) else null

    val usingLocal: Boolean get() = prefs.getString("execution_mode", "local") != "remote"
    val endpoint: String get() = if (usingLocal) "local://android" else prefs.getString("endpoint", "").orEmpty()
    val paired: Boolean get() = usingLocal || endpoint.isNotBlank() && prefs.contains("credential")
    private val projectPreference: String get() = if (usingLocal) "active_project_id:local" else "active_project_id"
    val activeProjectId: String? get() = prefs.getString(projectPreference, null)
    /** Stable local identity; never put the bearer credential in chat checkpoints. */
    val workspaceKey: String get() = if (usingLocal) "android-local-v1" else prefs.getString("cache_namespace", "offline").orEmpty()

    fun selectProject(id: String) {
        require(validProjectId(id))
        prefs.edit().putString(projectPreference, id).apply()
    }

    suspend fun pair(baseUrl: String, token: String): JSONObject = withContext(Dispatchers.IO) {
        val url = normalizeEndpoint(baseUrl) ?: return@withContext failure("invalid_studio_address",
            "请输入工作站 HTTPS 地址，或局域网/本机 HTTP 地址。", "correct_workstation_address")
        if (token.length < 24) return@withContext failure("invalid_pairing_token", "配对令牌至少需要 24 个字符。", "copy_pairing_token")
        val result = request("GET", "/v1/capabilities", baseUrl = url, credential = token)
        if (result.optBoolean("ok")) {
            if (result.optJSONObject("result")?.optInt("project_schema_version") != 1) {
                return@withContext failure("incompatible_studio", "目标服务不是受支持的制作工作站。", "check_workstation_address_and_version")
            }
            try {
                val edit = prefs.edit().putString("endpoint", url).putString("credential", encrypt(token)).putString("execution_mode", "remote")
                if (url != prefs.getString("endpoint", "") || !prefs.contains("cache_namespace")) {
                    edit.putString("cache_namespace", UUID.randomUUID().toString()).remove("active_project_id")
                }
                if (!edit.commit()) return@withContext failure("pairing_save_failed", "工作站连接成功，但配对信息未保存。", "retry_pairing")
            } catch (_: Exception) {
                return@withContext failure("credential_storage_failed", "无法安全保存工作站令牌，请重新配对。", "retry_pairing")
            }
        }
        result
    }

    fun useLocal() { prefs.edit().putString("execution_mode", "local").commit() }

    fun disconnect() { prefs.edit().remove("endpoint").remove("credential").putString("execution_mode", "local").commit() }

    suspend fun capabilities(query: JSONObject? = null): JSONObject = withContext(Dispatchers.IO) {
        if (usingLocal) return@withContext runCatching { local.capabilities(query) }.getOrElse { error ->
            if (error is CancellationException) throw error
            LocalStudioEngine.failure(error as? Exception ?: IOException("local_capabilities_failed"))
        }.put("active_project_id", activeProjectId ?: JSONObject.NULL)
        val receipt = StudioToolScope.capabilities(request("GET", "/v1/capabilities"))
        (if (query == null) receipt else StudioToolScope.queryCapabilities(receipt, query))
            .put("active_project_id", activeProjectId ?: JSONObject.NULL)
    }

    suspend fun execute(tool: String, projectId: String? = null, expectedRevision: Long? = null, operationId: String? = null, arguments: JSONObject = JSONObject()): JSONObject = app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate.withUse {
        executeWithLease(tool, projectId, expectedRevision, operationId, arguments)
    }

    private suspend fun executeWithLease(tool: String, projectId: String? = null, expectedRevision: Long? = null,
                        operationId: String? = null, arguments: JSONObject = JSONObject()): JSONObject = withContext(Dispatchers.IO) {
        if (tool !in StudioToolScope.tools) return@withContext failure("tool_retired", "当前只提供原曲衔接与音频编辑工具，原创制作已移除。", "get_studio_capabilities")
        if (usingLocal) return@withContext local.execute(tool, projectId, expectedRevision, operationId, arguments)
        if (tool == "apply_project_ops" && arguments.optJSONArray("operations")?.let(StudioToolScope::containsOriginalProduction) == true) {
            return@withContext failure("original_production_removed", "当前仅支持原曲衔接与音频编辑。", "get_studio_capabilities")
        }
        val body = JSONObject().put("tool", tool).put("arguments", arguments)
        projectId?.let { body.put("project_id", it) }
        expectedRevision?.let { body.put("expected_revision", it) }
        operationId?.let { body.put("operation_id", it) }
        val result = request("POST", "/v1/tools", body)
        if (result.optBoolean("ok")) {
            result.optJSONObject("result")?.optJSONObject("project")?.let { project ->
                if (runCatching { cacheProject(project) }.isFailure) {
                    result.put("cache_warning", "操作回执已收到，但离线工程缓存未保存。")
                }
            }
        } else if (tool == "read_project" && projectId != null) {
            cachedProject(projectId)?.let { result.put("cached_project", it).put("cached_project_is_current", false) }
        }
        result
    }

    suspend fun upload(uri: Uri, filename: String, uploadId: String? = null): JSONObject = app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate.withUse {
        uploadWithLease(uri, filename, uploadId)
    }

    private suspend fun uploadWithLease(uri: Uri, filename: String, uploadId: String? = null): JSONObject = withContext(Dispatchers.IO) {
        if (usingLocal) return@withContext local.importFile(uri, filename, uploadId)
        if (uploadId != null && !validProjectId(uploadId)) return@withContext failure(
            "invalid_upload_id", "素材传递操作 ID 无效。", "create_upload_id")
        val uploadQuery = uploadId?.let { "&upload_id=$it" }.orEmpty()
        connection("POST", "/v1/uploads?filename=${URLEncoder.encode(filename, "UTF-8")}$uploadQuery") { connection ->
            connection.doOutput = true
            connection.setChunkedStreamingMode(64 * 1024)
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            context.contentResolver.openInputStream(uri)?.use { source ->
                connection.outputStream.use { destination ->
                    val block = ByteArray(64 * 1024)
                    var size = 0L
                    while (true) {
                        val count = source.read(block)
                        if (count < 0) break
                        size += count
                        if (size > MAX_FILE_BYTES) throw IOException("upload_size_limit")
                        destination.write(block, 0, count)
                    }
                }
            } ?: throw IOException("source_not_readable")
            readResponse(connection)
        }
    }

    /** A leased, exact-version song file; the caller keeps its lease until upload completes. */
    suspend fun uploadAudio(file: File, filename: String, uploadId: String): JSONObject = app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate.withUse {
        uploadAudioWithLease(file, filename, uploadId)
    }

    private suspend fun uploadAudioWithLease(file: File, filename: String, uploadId: String): JSONObject = withContext(Dispatchers.IO) {
        if (!file.isFile || file.length() <= 0L || file.length() > MAX_FILE_BYTES) {
            return@withContext failure("studio_source_unreadable", "选中的歌曲音频不可读取或超过工作站限制。", "resolve_full_audio_again")
        }
        if (!validProjectId(uploadId)) return@withContext failure("invalid_upload_id", "素材传递操作 ID 无效。", "create_upload_id")
        if (usingLocal) return@withContext local.importFile(Uri.fromFile(file), filename, uploadId)
        val prior = request("GET", "/v1/uploads/$uploadId")
        if (!prior.optBoolean("ok")) return@withContext prior
        if (prior.optBoolean("found")) {
            return@withContext if (prior.optString("name") == filename && prior.optLong("bytes") == file.length()) prior
            else failure("source_upload_identity_conflict", "已上传素材与本次确定的音源不一致。", "inspect_audio_version")
        }
        upload(Uri.fromFile(file), filename, uploadId)
    }

    suspend fun downloadArtifact(path: String): Result<File> = app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate.withUse {
        downloadArtifactWithLease(path)
    }

    private suspend fun downloadArtifactWithLease(path: String): Result<File> = withContext(Dispatchers.IO) {
        if (usingLocal) return@withContext runCatching { local.artifact(path) }
        if (!validArtifact(path)) return@withContext Result.failure(IOException("invalid_artifact_path"))
        val file = File(previewRoot(), path)
        if (file.isFile && file.length() > 0) return@withContext Result.success(file)
        val result = connection("GET", "/v1/artifacts/${path.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }}") { connection ->
            if (connection.responseCode !in 200..299) return@connection readResponse(connection)
            file.parentFile?.mkdirs()
            val atomic = AtomicFile(file)
            val destination = atomic.startWrite()
            try {
                connection.inputStream.use { source ->
                    val block = ByteArray(64 * 1024)
                    var size = 0L
                    while (true) {
                        val count = source.read(block)
                        if (count < 0) break
                        size += count
                        if (size > StudioArtifactLimits.MAX_BYTES) throw IOException("download_size_limit")
                        destination.write(block, 0, count)
                    }
                    if (size == 0L) throw IOException("empty_artifact")
                }
                atomic.finishWrite(destination)
            } catch (error: Exception) {
                atomic.failWrite(destination)
                throw error
            }
            JSONObject().put("ok", true)
        }
        if (result.optBoolean("ok")) {
            app.pipo.nativeapp.data.agent.lifecycle.AgentStudioCleanup.noteDownloadedArtifact(context, file, path, workspaceKey)
            Result.success(file)
        } else Result.failure(IOException(result.optJSONObject("failure")?.optString("reason")))
    }

    suspend fun runLocalJobs(beforeExecute: suspend (String) -> Unit = {}): Boolean = app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate.withUse {
        runLocalJobsWithLease(beforeExecute)
    }

    private suspend fun runLocalJobsWithLease(beforeExecute: suspend (String) -> Unit = {}): Boolean = local.runPending(beforeExecute)

    fun cachedProjects(): List<JSONObject> = if (usingLocal) runCatching {
        val rows = local.store.listProjects()
        (0 until rows.length()).map { local.store.get(rows.getJSONObject(it).getString("id")) }
    }.getOrDefault(emptyList()) else cacheRoot().listFiles().orEmpty()
        .filter { it.extension == "json" }.mapNotNull { runCatching { JSONObject(it.readText()) }.getOrNull() }
        .sortedByDescending { it.optString("updated_at") }

    fun cachedProject(id: String): JSONObject? {
        if (!validProjectId(id)) return null
        if (usingLocal) return runCatching { local.store.get(id) }.getOrNull()
        return runCatching { JSONObject(File(cacheRoot(), "$id.json").readText()) }.getOrNull()
    }

    private fun cacheProject(project: JSONObject) {
        val id = project.optString("id")
        if (!validProjectId(id)) return
        val atomic = AtomicFile(File(cacheRoot(), "$id.json"))
        val stream = atomic.startWrite()
        try {
            stream.write(project.toString().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(stream)
        } catch (error: Exception) {
            atomic.failWrite(stream)
            throw error
        }
    }

    private fun cacheRoot(): File = File(context.filesDir, "music-studio/${prefs.getString("cache_namespace", "offline")}").apply { mkdirs() }
    private fun previewRoot(): File = File(context.cacheDir, "music-studio/${prefs.getString("cache_namespace", "offline")}").apply { mkdirs() }

    private fun request(method: String, path: String, body: JSONObject? = null,
                        baseUrl: String = endpoint, credential: String? = null): JSONObject =
        connection(method, path, baseUrl, credential) { connection ->
            if (body != null) {
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(bytes) }
            }
            readResponse(connection)
        }

    private fun connection(method: String, path: String, baseUrl: String = endpoint, credential: String? = null,
                           action: (HttpURLConnection) -> JSONObject): JSONObject {
        if (baseUrl.isBlank()) return failure("studio_not_paired", "尚未连接制作工作站。", "check_studio_connection")
        val token = credential ?: runCatching { decrypt(prefs.getString("credential", "").orEmpty()) }.getOrNull()
            ?: return failure("studio_credential_unavailable", "工作站连接凭据不可用。", "check_studio_connection")
        var connection: HttpURLConnection? = null
        return try {
            connection = URI(baseUrl + path).toURL().openConnection() as HttpURLConnection
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Accept", "application/json")
            action(connection)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            failure(if (error is SocketTimeoutException) "studio_timeout" else "studio_connection_failed",
                "工作站连接未取得完整结果；已提交作业可能仍在执行，请重连后查询原作业。", "reconnect_and_query_existing_job")
                .also { it.getJSONObject("failure").getJSONObject("details").put("exception_type", error.javaClass.simpleName)
                    .put("diagnostic", error.message.orEmpty().replace(Regex("https?://\\S+"), "[url]").replace(token, "[redacted]").take(200)) }
        } finally { connection?.disconnect() }
    }

    private fun readResponse(connection: HttpURLConnection): JSONObject {
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val bytes = stream?.use { it.readBytesBounded(4 * 1024 * 1024) } ?: ByteArray(0)
        val response = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull()
            ?: return failure("invalid_studio_response", "工作站返回了无法读取的响应。", "check_workstation_version")
                .also { it.getJSONObject("failure").getJSONObject("details").put("http_status", code) }
        if (code !in 200..299) {
            if (response.has("failure")) return response.put("ok", false)
            return failure("studio_http_error", "工作站拒绝请求（HTTP $code）。", "check_workstation_and_pairing")
        }
        return if (response.has("ok")) response else JSONObject().put("ok", true).put("result", response)
    }

    private fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            if (output.size() + count > limit) throw IOException("response_size_limit")
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun encrypt(token: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(token.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        require(bytes.size > 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
    }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }

    companion object {
        private const val KEY_ALIAS = "pipo_music_studio_v1"
        private const val MAX_FILE_BYTES = 2L * 1024 * 1024 * 1024
        private fun validProjectId(value: String): Boolean = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
        private fun validArtifact(path: String): Boolean = path.split('/').let { parts ->
            parts.size >= 2 && parts[0] in setOf("media", "renders") && parts.none { it.isBlank() || it in setOf(".", "..") || '\\' in it || '\u0000' in it }
        }
        private fun normalizeEndpoint(value: String): String? = runCatching {
            val uri = URI(value.trim().trimEnd('/'))
            val host = uri.host?.lowercase() ?: return null
            if (uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null || uri.path.orEmpty().isNotEmpty()) return null
            val octets = host.split('.').mapNotNull(String::toIntOrNull)
            val local = host in setOf("localhost", "127.0.0.1", "[::1]", "::1") || host.endsWith(".local") ||
                (octets.size == 4 && octets.all { it in 0..255 } &&
                    (octets[0] == 10 || octets[0] == 192 && octets[1] == 168 || octets[0] == 172 && octets[1] in 16..31))
            if (uri.scheme != "https" && !(uri.scheme == "http" && local)) return null
            uri.toString()
        }.getOrNull()
        fun failure(code: String, reason: String, action: String): JSONObject = JSONObject()
            .put("ok", false).put("status", "failed").put("error_code", code)
            .put("failure", JSONObject().put("code", code).put("stage", "workstation").put("reason", reason)
                .put("details", JSONObject()).put("retryable", false).put("unchanged_retry_allowed", false)
                .put("repair_actions", JSONArray(listOf(action))))
    }
}
