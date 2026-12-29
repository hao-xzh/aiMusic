package app.pipo.nativeapp.data.studio

import android.content.Context
import android.text.Html
import app.pipo.nativeapp.data.agent.lifecycle.AgentRetentionPolicy
import app.pipo.nativeapp.data.studio.local.LocalStudioAnalysis
import app.pipo.nativeapp.data.studio.local.LocalStudioAudio
import app.pipo.nativeapp.data.studio.local.LocalStudioException
import app.pipo.nativeapp.data.studio.local.StudioSourceRange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToLong

/** A disposable, read-only reference. No library item, project mutation or semantic listening. */
class OnlineMediaAnalyzer(context: Context) {
    private val webResolver = WebMediaResolver(context.applicationContext)
    private val cacheBase = context.applicationContext.cacheDir
    private val root = File(cacheBase, "online-media-reference")
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).proxy(Proxy.NO_PROXY)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        // Validate the exact addresses returned to OkHttp, so a second DNS lookup cannot rebind to LAN.
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = Dns.SYSTEM.lookup(hostname).also { addresses ->
                if (addresses.isEmpty() || addresses.any { !publicAddress(it) })
                    throw UnknownHostException("仅允许公开互联网地址，已拒绝本地、私网或保留地址。")
            }
        }).build()

    suspend fun analyze(args: JSONObject, reportProgress: (String) -> Unit): JSONObject = withContext(Dispatchers.IO) {
        val coroutine = currentCoroutineContext()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(240)
        val check = {
            coroutine.ensureActive()
            if (System.nanoTime() > deadline) fail("reference_timeout", "参考媒体处理超过 240 秒，请提供更短的直链片段。")
        }
        val found = linkedMapOf<String, String>()
        val embeds = linkedSetOf<String>()
        val failures = JSONArray()
        val extractorAttempts = JSONArray()
        val resolvedPages = mutableSetOf<String>()
        var extractionEvidence: JSONObject? = null
        var task: File? = null
        var downloaded = 0L
        var audioRead = false
        var mediaBytes: Long? = null
        var sourcePage: String? = null
        var resolved: String? = null
        var totalRequests = 0
        fun envelope() = JSONObject().put("ok", false).put("audio_read", audioRead)
            .put("analysis_completed", false).put("source_page_url", sourcePage ?: JSONObject.NULL)
            .put("resolved_media_url", resolved ?: JSONObject.NULL).put("downloaded_bytes", downloaded)
            .put("media_bytes", mediaBytes ?: JSONObject.NULL)
            .put("discovered_media", JSONArray(found.map { (url, via) -> JSONObject().put("url", url).put("via", via) }))
            .put("embedded_entries_not_read", JSONArray(embeds.filter { it !in resolvedPages }))
            .put("embedded_entries", JSONArray(embeds.toList()))
            .put("attempts", failures).put("extractor_attempts", extractorAttempts)
            .put("web_media_extraction", extractionEvidence ?: JSONObject.NULL).put("listening_verified", false).put("video_frames_analyzed", false)
            .put("semantic_audio_review_available", false)
            .put("limitations", "只测量实际解码音轨的声学特征；未执行语义听音、人声识别或视频画面分析，不能据网页或启发式结果声称听懂声部、识别歌曲或精确还原变速变调。")
        try {
            val initial = safeUrl(args.optString("url"))
            sourcePage = initial.toString()
            val start = number(args, "start_seconds", 0.0)
            val duration = number(args, "duration_seconds", 600.0)
            if (start < 0 || start > Long.MAX_VALUE / 192_000.0 - 600 || duration !in 1.0..600.0)
                fail("invalid_reference_range", "start_seconds 必须非负；duration_seconds 必须在 1–600 秒内。")
            task = createTask()
            val queue = ArrayDeque<MediaCandidate>()
            val visited = mutableSetOf<String>()
            val parsedPages = mutableSetOf<String>()
            val extractionPages = linkedSetOf<String>()
            val extractedPages = mutableSetOf<String>()
            if (looksLikePage(initial)) extractionPages.add(initial.toString())
            queue.add(MediaCandidate(initial, 0))
            var lastError: ReferenceFailure? = null
            while (visited.size < MAX_DOWNLOAD_CANDIDATES) {
                check()
                if (queue.isEmpty()) {
                    if (extractedPages.size >= 2 || totalRequests >= MAX_HTTP_REQUESTS || downloaded >= MAX_MEDIA_BYTES) break
                    val page = extractionPages.firstOrNull { it !in extractedPages } ?: break
                    extractedPages.add(page)
                    try {
                        val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                        if (remainingMillis < 1_000) fail("reference_timeout", "参考媒体总处理时间不足，请提供音频直链。")
                        val extraction = webResolver.resolve(page, minOf(60_000L, remainingMillis),
                            validatePublicUrl = { raw ->
                                check()
                                val checked = safeUrl(raw)
                                client.dns.lookup(checked.host)
                                check()
                                checked.toString()
                            }, reportProgress = reportProgress)
                        extractorAttempts.put(extraction.evidence)
                        resolvedPages.add(page)
                        for (media in extraction.candidates) {
                            val mediaUrl = safeUrl(media.url)
                            found.putIfAbsent(mediaUrl.toString(), "yt_dlp_direct_audio")
                            if (mediaUrl.toString() !in visited && queue.none { it.url == mediaUrl })
                                queue.add(MediaCandidate(mediaUrl, 0, media.headers, extraction.evidence))
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        val error = failureOf(failure)
                        extractorAttempts.put(JSONObject().put("source_page_url", page).put("engine", "yt_dlp")
                            .put("version", WebMediaRuntime.VERSION).put("ok", false).put("error", error.code).put("message", error.message)
                            .put("process_cleanup", "best_effort_process_id_destroy_and_thread_interrupt"))
                        check()
                        lastError = error
                    }
                    continue
                }
                val queued = queue.removeFirst()
                val candidate = queued.url
                val depth = queued.depth
                extractionEvidence = queued.extraction
                if (!visited.add(candidate.toString())) continue
                audioRead = false
                mediaBytes = null
                resolved = null
                try {
                    var url = candidate
                    var headers = queued.headers
                    var fetched: Download? = null
                    for (redirect in 0..MAX_REDIRECTS) {
                        check()
                        if (++totalRequests > MAX_HTTP_REQUESTS) fail("request_limit", "页面解析和重定向已达到请求上限。")
                        safeUrl(url.toString())
                        val target = File(task, "download-$totalRequests.bin")
                        val result = fetch(url, target, MAX_MEDIA_BYTES - downloaded, headers, check) { downloaded += it }
                        if (result.location != null) {
                            if (redirect == MAX_REDIRECTS) fail("redirect_limit", "媒体重定向超过 4 次。")
                            val redirected = resolve(url, result.location)
                            // Resolver headers exclude credentials and strip reference queries.
                            // Preserve that public origin across CDN redirects for anti-hotlink checks.
                            url = redirected
                        } else {
                            fetched = result
                            break
                        }
                    }
                    val response = fetched ?: fail("media_unavailable", "媒体没有返回可读取内容。")
                    if (response.html) {
                        extractionPages.remove(candidate.toString())
                        extractionPages.add(url.toString())
                        if (!parsedPages.add(url.toString())) continue
                        if (depth >= 2) fail("page_depth_limit", "已达到两层静态页面解析上限，将尝试有界网页音轨解析。")
                        val html = response.file.readText(Charsets.UTF_8)
                        discover(html, url, found, embeds, check)
                        found.keys.forEach { raw ->
                            if (queue.size + visited.size < MAX_CANDIDATES && raw !in visited && queue.none { it.url.toString() == raw })
                                queue.add(MediaCandidate(safeUrl(raw), depth + 1))
                        }
                        embeds.forEach { extractionPages.add(it) }
                        if (queue.isEmpty()) fail("no_static_media", "页面未提供可直接读取的静态音视频，将尝试有界的公开网页音轨解析。")
                        continue
                    }
                    resolved = url.toString()
                    mediaBytes = response.bytes
                    found.putIfAbsent(url.toString(), "media_response")
                    val suffix = url.encodedPath.lowercase()
                    if (suffix.endsWith(".m3u8") || suffix.endsWith(".mpd") || response.manifest)
                        fail("stream_manifest_unsupported", "当前音轨解码不支持 HLS/DASH 清单；请提供可下载的 MP4、M4A、MP3 或 WAV 直链。")
                    reportProgress("已下载参考媒体，正在读取容器音轨")
                    val info = LocalStudioAudio.audioInfo(response.file)
                    if (info.sampleRate !in 8000..192_000 || info.channels !in 1..8)
                        fail("analysis_format_unsupported", "声学分析支持 8–192 kHz、1–8 声道，请转换音轨格式。")
                    val startFrame = (start * info.sampleRate).roundToLong()
                    val count = (duration * info.sampleRate).roundToLong()
                    val wave = File(task, "decoded.wav")
                    var decoded = 0L
                    var reachedEnd = false
                    val frames = LocalStudioAudio.writeStream(wave, info.sampleRate, info.channels, check = check) { append ->
                        try {
                            // EOF may precede metadata duration. Stop at our cap without requiring an exact-length decode.
                            LocalStudioAudio.stream(response.file, startFrame, check = check) { pcm ->
                                if (pcm.sampleRate != info.sampleRate || pcm.channels != info.channels)
                                    fail("changing_audio_format", "容器解码格式与音轨信息不一致，请先转换为 WAV。")
                                val take = minOf(pcm.frames, count - decoded)
                                decoded += take
                                if (decoded * info.channels * 4 > MAX_PCM_BYTES)
                                    fail("decoded_audio_too_large", "解码音轨超过 256 MB，请缩短 duration_seconds。")
                                append(if (take == pcm.frames) pcm.samples else pcm.samples.copyOf((take * info.channels).toInt()))
                                if (decoded == count) throw RangeComplete()
                            }
                            reachedEnd = true
                        } catch (_: RangeComplete) {
                            // Intentional range completion; stream's finally releases the extractor and codec.
                        }
                    }
                    if (frames < 1) fail("audio_stream_empty", "容器音轨未解码出采样帧，请更换有音轨的文件。")
                    audioRead = true
                    val range = StudioSourceRange(startFrame, frames)
                    val source = JSONObject().put("sample_rate", info.sampleRate).put("channels", info.channels)
                        .put("start_frame", startFrame).put("frame_count", frames).put("resolved_media_url", url.toString())
                        .put("whole_asset", startFrame == 0L && reachedEnd)
                    val analysis = LocalStudioAnalysis.measure(info.sampleRate, info.channels, range, source,
                        read = { offset, size -> LocalStudioAudio.readCancellable(wave, offset - startFrame, size, check) },
                        check = check, progress = { _, message -> check(); reportProgress(message) })
                    compact(analysis)
                    check()
                    reportProgress("参考音轨声学测量完成，节拍和调性等候选仍需确认")
                    return@withContext envelope().put("ok", true).put("status", "success").put("audio_read", true).put("analysis_completed", true)
                        .put("media_bytes", response.bytes).put("analysis", analysis)
                        .put("total_duration_seconds", when {
                            reachedEnd -> (startFrame + frames).toDouble() / info.sampleRate
                            info.frames > 0 -> info.frames.toDouble() / info.sampleRate
                            else -> JSONObject.NULL
                        })
                        .put("total_duration_basis", when {
                            reachedEnd -> "decoded_audio_eof"
                            info.frames > 0 -> "container_audio_track_metadata"
                            else -> "unknown"
                        })
                        .put("requested_range", JSONObject().put("start_seconds", start).put("duration_seconds", duration))
                        .put("covered_range", JSONObject().put("start_seconds", startFrame.toDouble() / info.sampleRate)
                            .put("duration_seconds", frames.toDouble() / info.sampleRate)
                            .put("end_seconds", (startFrame + frames).toDouble() / info.sampleRate).put("decoded_frames", frames))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    check()
                    val error = failureOf(failure)
                    failures.put(JSONObject().put("url", candidate.toString()).put("error", error.code).put("message", error.message)
                        .put("audio_read", audioRead).put("resolved_media_url", resolved ?: JSONObject.NULL))
                    if (error.code in setOf("public_host_required", "url_credentials_rejected", "invalid_media_url"))
                        extractionPages.remove(candidate.toString())
                    else if (responseEligibleForExtraction(error.code) && queued.extraction == null) extractionPages.add(candidate.toString())
                    lastError = error
                }
            }
            throw lastError ?: ReferenceFailure("no_readable_media", "没有找到可解码的公开媒体音轨。")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            coroutine.ensureActive()
            val error = failureOf(failure)
            val localFailure = error.code.startsWith("reference_cache_") || error.code.startsWith("web_media_runtime_") ||
                error.code == "web_media_local_access_failed"
            val actions = if (localFailure) JSONArray(listOf(
                "这是 App 私有目录或解析运行库错误，不需要用户授予文件、媒体或所有文件访问权限。",
                "保留原参考和原制作目标，更新修复包后重试这一步；当前未能读取音轨，不能据此声称已完成参考分析。",
            )) else JSONArray(listOf("提供无需登录、无 DRM 的音频或视频文件直链（MP4/M4A/MP3/WAV）。",
                "平台解析受限、仅有分片或需要登录时，请提供有权读取的源媒体文件；也可导入音频后使用工程 analyze_audio。",
                "超限或读取失败时缩短片段；start_seconds 与 duration_seconds 只限制解码片段，源文件仍需在 128 MB 下载上限内。"))
            envelope().put("error", error.code).put("message", error.message).put("status", "no_result")
                .put("user_permission_required", false)
                .put("next_actions", actions).put("failure", JSONObject().put("code", error.code)
                    .put("stage", if (localFailure) "app_private_storage_or_runtime" else "reference_media").put("reason", error.message)
                    .put("details", JSONObject().put("user_permission_required", false)
                        .put("repair_owner", if (localFailure) "app" else "media_source_or_network"))
                    .put("retryable", error.retryable || error.code == "media_network_error" || error.code in setOf("media_http_429", "media_http_502", "media_http_503", "media_http_504"))
                    .put("repair_actions", actions))
        } finally {
            task?.let { directory -> synchronized(taskLock) {
                try { removeOwned(directory) } finally { active.remove(directory.absolutePath) }
            } }
        }
    }

    fun cleanupExpired() {
        synchronized(taskLock) {
            if (!safeRoot()) return@synchronized
            val now = System.currentTimeMillis()
            root.listFiles()?.forEach { directory ->
                if (directory.absolutePath !in active && owned(directory)) {
                    val timestamp = try { File(directory, OWNER_FILE).readLines().getOrNull(1)?.toLongOrNull() }
                        catch (_: IOException) { null } ?: return@forEach
                    if (AgentRetentionPolicy.expired(timestamp, now, AgentRetentionPolicy.abandonedTemporaryAgeMs)) removeOwned(directory)
                }
            }
        }
    }

    private fun createTask(): File = synchronized(taskLock) {
        try {
            if (!root.exists() && !root.mkdirs()) cacheUnavailable("create_root")
            if (!safeRoot()) cacheUnavailable("validate_root")
            val directory = File(root, UUID.randomUUID().toString())
            if (!directory.mkdir()) cacheUnavailable("create_task")
            try {
                File(directory, OWNER_FILE).writeText("$OWNER_TAG\n${System.currentTimeMillis()}\n")
                active.add(directory.absolutePath)
                directory
            } catch (failure: Exception) {
                runCatching { File(directory, OWNER_FILE).delete(); directory.delete() }
                cacheUnavailable("write_owner", failure)
            }
        } catch (failure: IOException) {
            cacheUnavailable("io", failure)
        } catch (failure: SecurityException) {
            cacheUnavailable("access", failure)
        }
    }

    private fun safeRoot(): Boolean = try {
        // Android may expose its trusted cache through /data/user/0 or another
        // system alias. Resolve the parent, while still refusing a redirected root.
        root.isDirectory && !Files.isSymbolicLink(root.toPath()) &&
            root.canonicalFile == File(cacheBase.canonicalFile, root.name)
    } catch (_: IOException) { false } catch (_: SecurityException) { false }

    private fun cacheUnavailable(stage: String, error: Exception? = null): Nothing {
        app.pipo.nativeapp.DiagnosticsLogStore.record("online_media", "private_cache_unavailable", mapOf(
            "stage" to stage, "errorType" to error?.javaClass?.simpleName.orEmpty(),
            "cacheParentAlias" to (runCatching { cacheBase.canonicalFile != cacheBase.absoluteFile }.getOrNull() ?: "unknown"),
            "userPermissionRequired" to false,
        ))
        fail("reference_cache_unavailable", "参考音轨的 App 私有缓存未就绪，这是应用内部问题，不需要授予存储或媒体权限。")
    }

    private fun owned(directory: File): Boolean {
        return try {
            if (!safeRoot() || directory.parentFile != root || !directory.isDirectory || Files.isSymbolicLink(directory.toPath()) ||
                !UUID_PATTERN.matches(directory.name)) return false
            val marker = File(directory, OWNER_FILE)
            marker.isFile && !Files.isSymbolicLink(marker.toPath()) && marker.length() < 128 &&
                marker.readLines().let { it.size == 2 && it[0] == OWNER_TAG && it[1].toLongOrNull() != null }
        } catch (_: IOException) { false } catch (_: SecurityException) { false }
    }

    private fun removeOwned(directory: File) {
        if (!owned(directory)) return
        val files = directory.listFiles() ?: return
        if (files.any { !it.isFile || Files.isSymbolicLink(it.toPath()) ||
                !(it.name == OWNER_FILE || it.name == "decoded.wav" || DOWNLOAD_FILE.matches(it.name) || WAVE_TEMP.matches(it.name)) }) return
        files.filter { it.name != OWNER_FILE }.forEach { if (!it.delete()) return }
        File(directory, OWNER_FILE).delete()
        directory.delete()
    }

    private data class MediaCandidate(val url: HttpUrl, val depth: Int, val headers: Map<String, String> = emptyMap(),
                                      val extraction: JSONObject? = null)

    private fun looksLikePage(url: HttpUrl): Boolean = !MEDIA_EXTENSION.containsMatchIn(url.encodedPath.lowercase())
    private fun responseEligibleForExtraction(code: String) = code in setOf("media_http_401", "media_http_403", "media_http_429")

    private data class Download(val file: File, val bytes: Long, val html: Boolean = false,
                                val manifest: Boolean = false, val location: String? = null)

    private suspend fun fetch(url: HttpUrl, file: File, remaining: Long, headers: Map<String, String>, check: () -> Unit, charge: (Int) -> Unit): Download =
        suspendCancellableCoroutine { continuation ->
            if (remaining <= 0) fail("reference_download_too_large", "本次媒体下载已达到 128 MB 上限。")
            val request = Request.Builder().url(url).header("Accept", "audio/*, video/*, text/html;q=0.8, */*;q=0.5")
            headers.forEach { (name, value) -> request.header(name, value) }
            val call = client.newCall(request.build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use {
                            check()
                            if (it.code in setOf(301, 302, 303, 307, 308)) {
                                val location = it.header("Location") ?: fail("invalid_redirect", "重定向缺少目标地址。")
                                return@use Download(file, 0, location = location)
                            }
                            if (!it.isSuccessful) fail("media_http_${it.code}", "媒体服务器返回 HTTP ${it.code}，可能受限或已过期。")
                            val body = it.body ?: fail("empty_response", "服务器没有返回媒体内容。")
                            val type = body.contentType()?.toString()?.lowercase().orEmpty()
                            var html = type.contains("text/html") || type.contains("application/xhtml")
                            var manifest = type.contains("mpegurl") || type.contains("dash+xml")
                            val declared = body.contentLength()
                            if (declared > remaining || html && declared > MAX_HTML_BYTES)
                                fail("reference_download_too_large", "媒体总下载上限为 128 MB，HTML 上限为 2 MB。")
                            var bytes = 0L
                            body.byteStream().use { input -> file.outputStream().buffered().use { output ->
                                val buffer = ByteArray(32 * 1024)
                                while (true) {
                                    check()
                                    val size = input.read(buffer)
                                    if (size < 0) break
                                    if (bytes == 0L) {
                                        val prefix = String(buffer, 0, minOf(size, 512), Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\r', '\t').lowercase()
                                        html = html || prefix.startsWith("<!doctype html") || prefix.startsWith("<html")
                                        manifest = manifest || prefix.startsWith("#extm3u") || prefix.contains("<mpd")
                                    }
                                    bytes += size
                                    charge(size)
                                    if (bytes > remaining || html && bytes > MAX_HTML_BYTES)
                                        fail("reference_download_too_large", "媒体总下载上限为 128 MB，HTML 上限为 2 MB。")
                                    output.write(buffer, 0, size)
                                }
                            } }
                            Download(file, bytes, html, manifest)
                        }
                        continuation.resume(result)
                    } catch (failure: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(failure)
                    }
                }
            })
        }

    private fun discover(html: String, page: HttpUrl, found: MutableMap<String, String>, embeds: MutableSet<String>, check: () -> Unit) {
        val baseTag = Regex("<base\\b([^>]*)>", RegexOption.IGNORE_CASE).find(html)
        val baseHref = baseTag?.let { tag -> ATTR.findAll(tag.groupValues[1]).firstOrNull { it.groupValues[1].equals("href", true) } }
            ?.groupValues?.drop(2)?.firstOrNull { it.isNotEmpty() }
        val base = if (baseHref == null) page else try { resolve(page, decodeHtml(baseHref)) } catch (_: ReferenceFailure) { page }
        fun add(raw: String?, via: String, embed: Boolean = false) {
            if (raw.isNullOrBlank() || found.size + embeds.size >= MAX_CANDIDATES) return
            val url = try { resolve(base, raw).toString() } catch (_: ReferenceFailure) { return }
            if (embed) embeds.add(url) else found.putIfAbsent(url, via)
        }
        TAG.findAll(html).forEach { match ->
            check()
            val tag = match.groupValues[1].lowercase()
            val attributes = ATTR.findAll(match.groupValues[2]).associate { attribute ->
                attribute.groupValues[1].lowercase() to decodeHtml(attribute.groupValues.drop(2).first { it.isNotEmpty() })
            }
            when (tag) {
                "audio", "video", "source" -> add(attributes["src"], tag)
                "iframe" -> add(attributes["src"], "iframe", true)
                "meta" -> if ((attributes["property"] ?: attributes["name"]).orEmpty().lowercase() in MEDIA_META)
                    add(attributes["content"], "open_graph")
            }
        }
        fun contentUrls(value: Any?, depth: Int) {
            if (depth > 16 || found.size + embeds.size >= MAX_CANDIDATES) return
            when (value) {
                is JSONObject -> value.keys().forEach { key ->
                    val child = value.opt(key)
                    if (key == "contentUrl") {
                        if (child is String) add(child, "json_ld_contentUrl")
                        if (child is JSONArray) for (i in 0 until child.length()) (child.opt(i) as? String)?.let { add(it, "json_ld_contentUrl") }
                    } else contentUrls(child, depth + 1)
                }
                is JSONArray -> for (i in 0 until value.length()) contentUrls(value.opt(i), depth + 1)
            }
        }
        JSON_LD.findAll(html).forEach { script ->
            check()
            val attrs = ATTR.findAll(script.groupValues[1]).associate { a ->
                a.groupValues[1].lowercase() to a.groupValues.drop(2).first { it.isNotEmpty() }
            }
            if (attrs["type"]?.lowercase()?.substringBefore(';') == "application/ld+json") {
                contentUrls(boundedJson(script.groupValues[2]), 0)
            }
        }
    }

    private fun boundedJson(raw: String): Any? {
        // Bound nesting before invoking Android's recursive JSON parser on untrusted page data.
        if (raw.length > 256 * 1024) return null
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
                '{', '[' -> if (++depth > 16) return null
                '}', ']' -> depth--
            }
        }
        return try { JSONTokener(raw).nextValue() } catch (_: Exception) { null }
    }

    private fun compact(analysis: JSONObject) {
        for (key in listOf("onsets", "beats", "chords", "sections")) {
            val group = analysis.optJSONObject(key) ?: continue
            val items = group.optJSONArray("items") ?: continue
            if (items.length() > 48) {
                group.put("items", JSONArray(List(48) { items.get(it * (items.length() - 1) / 47) })).put("sampled", true)
            }
        }
        val energy = analysis.optJSONArray("energy") ?: return
        if (energy.length() > 48) analysis.put("energy", JSONArray(List(48) { energy.get(it * (energy.length() - 1) / 47) }))
        analysis.put("energy_sampling", JSONObject().put("total_intervals", energy.length())
            .put("returned_intervals", minOf(48, energy.length())).put("sampled", energy.length() > 48))
        val silence = analysis.optJSONObject("silence")
        val intervals = silence?.optJSONArray("intervals")
        if (intervals != null && intervals.length() > 48)
            silence.put("intervals", JSONArray(List(48) { intervals.get(it * (intervals.length() - 1) / 47) })).put("sampled", true)
    }

    private class RangeComplete : RuntimeException()
    private class ReferenceFailure(val code: String, message: String, val retryable: Boolean = false) : Exception(message)
    private fun failureOf(failure: Exception): ReferenceFailure = when (failure) {
        is ReferenceFailure -> failure
        is WebMediaResolver.Failure -> ReferenceFailure(failure.code, failure.message ?: "公开网页音轨解析失败。", failure.retryable)
        is LocalStudioException -> ReferenceFailure(failure.code, failure.message ?: "音轨无法读取或测量。")
        is UnknownHostException -> ReferenceFailure("public_host_required", "域名无法解析为允许的公开地址：${failure.message}")
        is IOException -> ReferenceFailure("media_network_error", "媒体网络读取失败或超时，请检查直链有效性及服务器访问限制。")
        else -> ReferenceFailure("media_decode_or_analysis_failed", "媒体格式不受本机解码器支持或音轨测量失败，请转换为 WAV/M4A 后重试。")
    }

    private fun number(args: JSONObject, name: String, default: Double): Double {
        if (!args.has(name) || args.isNull(name)) return default
        val value = (args.opt(name) as? Number)?.toDouble()
        if (value == null || !value.isFinite()) fail("invalid_reference_range", "$name 必须是有限数值。")
        return value
    }

    private fun resolve(base: HttpUrl, raw: String): HttpUrl = safeUrl(
        base.resolve(raw.trim())?.toString() ?: fail("invalid_media_url", "媒体地址无法解析。"))

    private fun safeUrl(raw: String): HttpUrl {
        if (raw.length > 8192) fail("media_url_too_long", "媒体地址超过 8192 字符，请提供较短的有效直链。")
        val url = raw.trim().toHttpUrlOrNull() ?: fail("invalid_media_url", "url 必须是有效的 HTTP(S) 地址。")
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) fail("url_credentials_rejected", "媒体地址不能包含用户名或密码。")
        val host = url.host.lowercase()
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal") ||
            host.endsWith(".home") || host.endsWith(".lan") || !host.contains('.') && !host.contains(':'))
            fail("public_host_required", "只允许公开互联网媒体地址。")
        if ((host.contains(':') || host.all { it.isDigit() || it == '.' }) &&
            !publicAddress(InetAddress.getByName(host))) fail("public_host_required", "已拒绝本地、私网或保留地址。")
        return url.newBuilder().fragment(null).build()
    }

    private fun decodeHtml(value: String) = Html.fromHtml(value, Html.FROM_HTML_MODE_LEGACY).toString()
    private fun fail(code: String, message: String): Nothing = throw ReferenceFailure(code, message)

    companion object {
        private const val MAX_CANDIDATES = 8
        private const val MAX_DOWNLOAD_CANDIDATES = 14
        private const val MAX_HTTP_REQUESTS = 24
        private val MEDIA_EXTENSION = Regex("\\.(mp3|m4a|mp4|wav|aac|flac|ogg|opus|webm|mov|mkv|m3u8|mpd)$")
        private const val MAX_REDIRECTS = 4
        private const val MAX_MEDIA_BYTES = 128L * 1024 * 1024
        private const val MAX_HTML_BYTES = 2L * 1024 * 1024
        private const val MAX_PCM_BYTES = 256L * 1024 * 1024
        private const val OWNER_FILE = ".owner"
        private const val OWNER_TAG = "online-media-reference-v1"
        private val taskLock = Any()
        private val active = mutableSetOf<String>()
        private val UUID_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val DOWNLOAD_FILE = Regex("download-[0-9]+\\.bin")
        private val WAVE_TEMP = Regex("\\.studio-[A-Za-z0-9-]+\\.wav")
        private val TAG = Regex("<(audio|video|source|meta|iframe)\\b([^>]*)>", RegexOption.IGNORE_CASE)
        private val ATTR = Regex("([A-Za-z_:][-A-Za-z0-9_:.]*)\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)'|([^\\s>]+))")
        private val JSON_LD = Regex("<script\\b([^>]*)>(.*?)</script\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val MEDIA_META = setOf("og:audio", "og:audio:url", "og:audio:secure_url", "og:video", "og:video:url", "og:video:secure_url")

        private fun publicAddress(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
                address.isSiteLocalAddress || address.isMulticastAddress) return false
            val bytes = address.address.map { it.toInt() and 255 }
            if (bytes.size == 4) {
                val a = bytes[0]; val b = bytes[1]; val c = bytes[2]
                return !(a in setOf(0, 10, 127) || a >= 224 || a == 100 && b in 64..127 ||
                    a == 169 && b == 254 || a == 172 && b in 16..31 || a == 192 &&
                    (b == 168 || b == 0 || b == 2 || b == 88 && c == 99) ||
                    a == 198 && (b in 18..19 || b == 51 && c == 100) || a == 203 && b == 0 && c == 113)
            }
            // Global unicast only; exclude documentation, transition and embedded IPv4 ranges.
            return bytes.size == 16 && bytes[0] in 0x20..0x3f &&
                !(bytes[0] == 0x20 && bytes[1] == 0x01 && (bytes[2] < 2 || bytes[2] == 0x0d && bytes[3] == 0xb8)) &&
                !(bytes[0] == 0x20 && bytes[1] == 0x02)
        }
    }
}
