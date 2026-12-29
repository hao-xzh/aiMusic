package app.pipo.nativeapp.data.studio

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Metadata extraction only. Downloads and audio decoding remain in OnlineMediaAnalyzer. */
internal class WebMediaResolver(context: Context) {
    private val context = context.applicationContext

    data class Candidate(val url: String, val headers: Map<String, String>)
    data class Resolution(val candidates: List<Candidate>, val evidence: JSONObject)
    class Failure(val code: String, message: String, val retryable: Boolean = false) : Exception(message)

    suspend fun resolve(
        pageUrl: String, timeoutMillis: Long, validatePublicUrl: (String) -> String,
        reportProgress: (String) -> Unit,
    ): Resolution = suspendCancellableCoroutine { continuation ->
        val processId = "online-reference-${UUID.randomUUID()}"
        val stopped = AtomicBoolean(false)
        val completed = AtomicBoolean(false)
        val sdk = AtomicReference<YoutubeDL?>()
        val thread = AtomicReference<Thread?>()
        val timeout = AtomicReference<ScheduledFuture<*>?>()
        fun terminate() {
            stopped.set(true)
            thread.get()?.interrupt()
            // The SDK may register its process just after cancellation; retry that narrow race a bounded number of times.
            fun destroy() { try { sdk.get()?.destroyProcessById(processId) } catch (_: Exception) { /* Best effort SDK cleanup. */ } }
            cleanup.execute { destroy() }
            for (delay in listOf(100L, 500L, 1_000L)) timer.schedule({
                if (thread.get()?.isAlive == true) { thread.get()?.interrupt(); cleanup.execute { destroy() } }
            }, delay, TimeUnit.MILLISECONDS)
        }
        fun checkRunning() {
            if (stopped.get() || completed.get() || !continuation.isActive || Thread.currentThread().isInterrupted)
                throw CancellationException("网页音轨解析已停止")
        }
        fun validate(raw: String): String {
            checkRunning()
            return validatePublicUrl(raw).also { checkRunning() }
        }
        val worker = Thread({
            try {
                checkRunning()
                val source = validate(pageUrl)
                val runtime = WebMediaRuntime.ensure(context)
                sdk.set(runtime)
                if (stopped.get() || !continuation.isActive) return@Thread
                val request = YoutubeDLRequest(source)
                    .addOption("--dump-single-json").addOption("--skip-download").addOption("--no-playlist")
                    .addOption("--ignore-config").addOption("--no-cache-dir").addOption("--no-progress")
                    .addOption("--socket-timeout", 10).addOption("--retries", 1).addOption("--extractor-retries", 1)
                    .addOption("--format", "bestaudio[ext=m4a][protocol=https]/bestaudio[protocol=https]/best[ext=mp4][protocol=https]")
                reportProgress("正在解析公开网页的可下载音轨（仅媒体元数据）")
                checkRunning()
                val response = runtime.execute(request, processId, false, null)
                if (stopped.get() || !continuation.isActive) return@Thread
                if (response.exitCode != 0) throw classify(response.err)
                val info = parseInfo(response.out)
                val candidates = candidates(info, ::validate)
                val extractor = info.optString("extractor_key", info.optString("extractor", "yt_dlp"))
                    .takeIf { SAFE_EXTRACTOR.matches(it) } ?: "yt_dlp"
                val evidence = JSONObject().put("ok", true).put("engine", "yt_dlp").put("version", WebMediaRuntime.VERSION)
                    .put("extractor", extractor).put("source_page_url", source).put("metadata_only", true)
                    .put("candidate_count", candidates.size).put("elapsed_ms", response.elapsedTime)
                    .put("subrequests_use_download_dns_guard", false)
                    .put("network_boundary", "初始页面及返回的直链已校验公开地址；解析器内部子请求不受下载层 OkHttp DNS 策略控制。")
                    .put("process_cleanup", "best_effort_process_id_destroy_and_thread_interrupt")
                if (completed.compareAndSet(false, true)) continuation.resume(Resolution(candidates, evidence))
            } catch (cancelled: CancellationException) {
                if (completed.compareAndSet(false, true)) continuation.cancel(cancelled)
            } catch (failure: Exception) {
                if (completed.compareAndSet(false, true)) continuation.resumeWithException(
                    if (failure is Failure) failure else classify(failure.message.orEmpty()))
            } catch (_: LinkageError) {
                if (completed.compareAndSet(false, true)) continuation.resumeWithException(Failure("web_media_runtime_unavailable",
                    "本机网页音轨解析运行库无法加载，请更新完整安装包或提供音频直链。"))
            } finally {
                timeout.get()?.cancel(false)
                try { sdk.get()?.destroyProcessById(processId) } catch (_: Exception) { /* The SDK does not guarantee descendant cleanup. */ }
            }
        }, "web-media-extractor-${processId.takeLast(8)}").apply { isDaemon = true }
        thread.set(worker)
        continuation.invokeOnCancellation { completed.set(true); timeout.get()?.cancel(false); terminate() }
        timeout.set(timer.schedule({
            if (completed.compareAndSet(false, true)) {
                terminate()
                continuation.resumeWithException(Failure("web_media_extraction_timeout",
                    "网页音轨解析超过时限，已尝试终止解析进程和线程；SDK 不保证所有派生进程均已结束。请换用更短的直链片段。", true))
            }
        }, timeoutMillis.coerceIn(1, 60_000), TimeUnit.MILLISECONDS))
        if (continuation.isActive) worker.start() else timeout.get()?.cancel(false)
    }

    private fun parseInfo(raw: String): JSONObject {
        if (raw.toByteArray(Charsets.UTF_8).size > 4 * 1024 * 1024)
            throw Failure("web_media_metadata_too_large", "平台返回的媒体元数据超过 4 MB，请提供单个视频页面或音频直链。")
        var depth = 0
        var quoted = false
        var escaped = false
        for (character in raw) {
            if (quoted) {
                if (escaped) escaped = false
                else if (character == '\\') escaped = true
                else if (character == '"') quoted = false
            } else when (character) {
                '"' -> quoted = true
                '[', '{' -> if (++depth > 64) throw Failure("web_media_metadata_invalid", "平台元数据嵌套过深，请提供单个视频或音频直链。")
                ']', '}' -> depth--
            }
        }
        val info = try { JSONObject(raw) } catch (_: Exception) {
            throw Failure("web_media_metadata_invalid", "解析器没有返回单个媒体的有效 JSON 元数据。请提供具体视频页面。")
        }
        if (info.optString("_type") in setOf("playlist", "multi_video") || info.has("entries"))
            throw Failure("web_media_playlist_rejected", "当前只读取单个媒体，不能展开播放列表。请提供具体视频地址。")
        if (info.optBoolean("has_drm")) throw Failure("web_media_drm_restricted", "平台媒体受 DRM 保护，请提供有权读取的非加密源文件。")
        return info
    }

    private fun candidates(info: JSONObject, validate: (String) -> String): List<Candidate> {
        val formats = mutableListOf<JSONObject>()
        formats.add(info)
        for (key in listOf("requested_downloads", "requested_formats", "formats")) {
            val values = info.optJSONArray(key) ?: continue
            for (index in 0 until minOf(values.length(), 512)) values.optJSONObject(index)?.let(formats::add)
        }
        var manifestFound = false
        val direct = formats.filter { format ->
            val protocol = format.optString("protocol").lowercase()
            val url = format.optString("url").toHttpUrlOrNull()
            val audio = format.optString("acodec").let { it.isNotBlank() && it != "none" }
            val manifest = protocol.contains("m3u8") || protocol.contains("dash") ||
                url?.encodedPath?.lowercase()?.let { it.endsWith(".m3u8") || it.endsWith(".mpd") } == true
            if (audio && manifest) manifestFound = true
            audio && !format.optBoolean("has_drm") && !manifest && protocol in setOf("http", "https") && url != null
        }.sortedWith(compareBy<JSONObject> {
            when {
                it.optString("vcodec") == "none" && it.optString("ext") == "m4a" -> 0
                it.optString("vcodec") == "none" -> 1
                it.optString("ext") == "mp4" -> 2
                else -> 3
            }
        }.thenByDescending { it.optDouble("abr", 0.0) })
        val result = linkedMapOf<String, Candidate>()
        for (format in direct.distinctBy { it.optString("url") }.take(6)) {
            val url = try { validate(format.optString("url")) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { continue }
            val headers = safeHeaders(info.optJSONObject("http_headers")) + safeHeaders(format.optJSONObject("http_headers"))
            result.putIfAbsent(url, Candidate(url, headers))
            if (result.size == 3) break
        }
        if (result.isEmpty() && direct.isNotEmpty()) throw Failure("web_media_candidate_not_public",
            "解析出的媒体地址未通过公开 HTTP(S) 地址校验，已停止下载。请提供有效的公开音轨直链。")
        if (result.isEmpty()) throw Failure(if (manifestFound) "web_media_manifest_only" else "web_media_no_direct_audio",
            if (manifestFound) "平台只提供 HLS/DASH 或分片音轨；当前未接分片合并，请提供可直接下载的 MP4/M4A/MP3。"
            else "平台没有返回可直接下载且包含音轨的公开 HTTP(S) 格式；可能受登录、地区或格式限制。请提供音频源文件。")
        return result.values.toList()
    }

    private fun safeHeaders(headers: JSONObject?): Map<String, String> {
        if (headers == null) return emptyMap()
        val result = linkedMapOf<String, String>()
        for (key in headers.keys().asSequence().toList().sorted()) {
            val normalized = HEADER_NAMES[key.lowercase()] ?: continue
            val value = headers.opt(key) as? String ?: continue
            if (value.isBlank() || value.length > 2_048 || value.any { it < ' ' || it > '~' }) continue
            if (normalized in setOf("Referer", "Origin")) {
                val url = value.toHttpUrlOrNull() ?: continue
                if (url.username.isNotEmpty() || url.password.isNotEmpty()) continue
                val publicReference = url.newBuilder().query(null).fragment(null)
                if (normalized == "Origin") publicReference.encodedPath("/")
                result[normalized] = publicReference.build().toString().let {
                    if (normalized == "Origin") it.removeSuffix("/") else it
                }
                continue
            }
            result[normalized] = value
        }
        return result
    }

    private fun classify(raw: String): Failure {
        // Inspect diagnostics locally; never return SDK commands, stderr, signed URLs or request headers.
        val text = raw.take(65_536).lowercase()
        return when {
            "media_extractor_runtime_missing" in text -> Failure("web_media_runtime_missing",
                "安装包中的音轨解析执行程序未就绪，这是 App 运行库问题，不是用户存储授权。请更新完整修复包后重试。")
            "media_extractor_private_storage_" in text -> Failure("web_media_runtime_storage_failed",
                "App 私有解析目录未就绪，这是应用内部目录问题，不需要授予用户存储或媒体权限。")
            listOf("permission denied", "operation not permitted", "eacces").any(text::contains) ->
                Failure("web_media_local_access_failed", "音轨解析程序出现本地访问错误；用户媒体或所有文件访问授权不能修复此内部错误，请更新修复包。")
            listOf("drm", "encrypted").any(text::contains) -> Failure("web_media_drm_restricted", "平台媒体受加密或 DRM 限制，请提供有权读取的非加密音轨。")
            listOf("not a bot", "bot detection", "captcha", "po token", "potoken", "http error 403", "forbidden").any(text::contains) ->
                Failure("web_media_platform_restricted", "平台要求访问令牌、反自动化验证或拒绝公开读取，当前不绕过这些限制。请提供公开音频直链或源文件。")
            listOf("sign in", "login", "log in", "cookies", "private video", "age-restricted").any(text::contains) ->
                Failure("web_media_login_required", "该媒体需要登录、年龄验证或私有访问权限；本工具不导入账号或 Cookie，请提供可公开读取的音轨。")
            listOf("geo-restricted", "georestricted", "geographic restriction", "not available in your country", "not available in your region").any(text::contains) ->
                Failure("web_media_region_restricted", "该媒体存在地区访问限制，请提供当前网络可访问的公开音轨。")
            listOf("requested format", "no video formats", "no formats found").any(text::contains) ->
                Failure("web_media_no_direct_audio", "平台没有返回所需的可直接下载音轨，可能仅提供分片流。请提供 MP4/M4A/MP3 直链。")
            listOf("unsupported url", "no suitable extractor").any(text::contains) ->
                Failure("web_media_unsupported_page", "成熟解析器未支持该页面类型，请提供具体视频页面或实际音频直链。")
            listOf("timed out", "timeout", "connection", "network", "http error 429", "http error 5").any(text::contains) ->
                Failure("web_media_network_error", "平台元数据读取超时、网络失败或被限流；请稍后重试或提供音频直链。", true)
            listOf("unavailable", "removed", "not found", "http error 404").any(text::contains) ->
                Failure("web_media_unavailable", "平台媒体不存在、已删除或不可公开访问，请核对单个视频地址。")
            else -> Failure("web_media_extraction_failed", "平台音轨解析失败，可能是平台规则变化或本机解析环境不可用；请提供音频直链或源文件。")
        }
    }

    companion object {
        private val cleanup = Executors.newFixedThreadPool(2) { task -> Thread(task, "web-media-process-cleanup").apply { isDaemon = true } }
        private val timer = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "web-media-timeouts").apply { isDaemon = true } }
        private val SAFE_EXTRACTOR = Regex("[A-Za-z0-9_.:-]{1,80}")
        private val HEADER_NAMES = mapOf("user-agent" to "User-Agent", "referer" to "Referer", "origin" to "Origin",
            "accept" to "Accept", "accept-language" to "Accept-Language")
    }
}
