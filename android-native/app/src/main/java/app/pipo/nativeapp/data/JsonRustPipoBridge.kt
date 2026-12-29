package app.pipo.nativeapp.data

import app.pipo.nativeapp.DiagnosticsLogStore
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Predicate
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class JsonRustPipoBridge(appDataDir: String? = null) : RustPipoBridge {
    init {
        appDataDir?.let {
            callInit(it)
        }
    }

    override suspend fun neteaseAccount(): PipoAccount? {
        val raw = callRaw("netease_account")
        if (raw == "null") return null
        val o = JSONObject(raw)
        return PipoAccount(
            userId = o.getLong("userId"),
            nickname = o.getString("nickname"),
            avatarUrl = o.optStringOrNull("avatarUrl"),
            hasMusicSubscription = o.opt("hasMusicSubscription") as? Boolean,
        )
    }

    override suspend fun neteaseLogout() {
        callRaw("netease_logout")
    }

    override suspend fun neteaseUserPlaylists(userId: Long): List<PipoPlaylist> {
        val arr = callArray("netease_user_playlists", jsonObject("uid" to userId, "limit" to 1000))
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            PipoPlaylist(
                id = o.getLong("id"),
                name = o.getString("name"),
                trackCount = o.optInt("trackCount", 0),
                coverUrl = o.optStringOrNull("coverImgUrl"),
                userId = o.optLongOrNull("userId"),
                updateTime = o.optLongOrNull("updateTime"),
                specialType = o.optInt("specialType", 0),
            )
        }
    }

    override suspend fun neteasePlaylistSongIds(playlistId: Long): Set<Long> {
        val ids = callArray("netease_playlist_track_ids", jsonObject("id" to playlistId))
        return (0 until ids.length()).mapTo(HashSet()) { ids.getLong(it) }
    }

    override suspend fun neteasePlaylistTracks(playlistId: Long): List<NativeTrack> {
        val o = callObject("netease_playlist_detail", jsonObject("id" to playlistId))
        val tracks = o.optJSONArray("tracks") ?: return emptyList()
        val diagnostics = o.optJSONObject("hydrationDiagnostics")
        DiagnosticsLogStore.record(
            area = "library",
            event = "playlist_detail_hydration",
            fields = mapOf(
                "playlistId" to playlistId,
                "playlistName" to o.optString("name"),
                "trackCount" to o.optInt("trackCount", 0),
                "trackIdsCount" to (o.optJSONArray("trackIds")?.length() ?: 0),
                "tracksCount" to tracks.length(),
                "playlistDetailSource" to diagnostics?.optString("playlistDetailSource"),
                "playlistDetailFallbackError" to diagnostics?.optString("playlistDetailFallbackError"),
                "originalTracksCount" to diagnostics?.optInt("originalTracksCount", -1),
                "songDetailRequested" to diagnostics?.optInt("songDetailRequested", -1),
                "songDetailResolved" to diagnostics?.optInt("songDetailResolved", -1),
                "cloudByIdsRequested" to diagnostics?.optInt("cloudByIdsRequested", -1),
                "cloudByIdsReturned" to diagnostics?.optInt("cloudByIdsReturned", -1),
                "cloudByIdsResolved" to diagnostics?.optInt("cloudByIdsResolved", -1),
                "cloudByIdsError" to diagnostics?.optString("cloudByIdsError"),
                "cloudScanRequested" to diagnostics?.optInt("cloudScanRequested", -1),
                "cloudScanPages" to diagnostics?.optInt("cloudScanPages", -1),
                "cloudScanReturned" to diagnostics?.optInt("cloudScanReturned", -1),
                "cloudScanResolved" to diagnostics?.optInt("cloudScanResolved", -1),
                "cloudScanError" to diagnostics?.optString("cloudScanError"),
                "finalTracksCount" to diagnostics?.optInt("finalTracksCount", -1),
                "missingAfterHydration" to diagnostics?.optInt("missingAfterHydration", -1),
                "missingIdSample" to diagnostics?.optJSONArray("missingIdSample")?.toCompactList(),
            ),
        )
        val parsed = parseTracks(tracks)
        val expected = maxOf(o.optInt("trackCount", 0), o.optJSONArray("trackIds")?.length() ?: 0)
        check(parsed.size >= expected) { "网易云歌单曲目未完整读取（${parsed.size}/$expected），请稍后重试" }
        return parsed
    }

    override suspend fun neteaseSearch(query: String, limit: Int): List<NativeTrack> {
        val tracks = callArray("netease_search", jsonObject("query" to query, "limit" to limit))
        return parseTracks(tracks)
    }

    override suspend fun neteaseSearchPage(query: String, limit: Int, offset: Int): List<NativeTrack> {
        val tracks = callArray(
            "netease_search",
            jsonObject("query" to query, "limit" to limit, "offset" to offset),
        )
        return parseTracks(tracks)
    }

    override suspend fun neteaseDailyRecommendedTracks(): List<NativeTrack> {
        return parseTracks(callArray("netease_daily_recommended_tracks"))
    }

    override suspend fun neteasePersonalFmTracks(): List<NativeTrack> {
        return parseTracks(callArray("netease_personal_fm_tracks"))
    }

    override suspend fun neteaseSimilarTracks(trackId: Long): List<NativeTrack> {
        return parseTracks(callArray("netease_similar_tracks", jsonObject("trackId" to trackId)))
    }

    override suspend fun neteaseUserCloudTracks(): List<NativeTrack> {
        val tracks = callArray("netease_user_cloud_tracks")
        return parseTracks(tracks)
    }

    private fun parseTracks(tracks: JSONArray): List<NativeTrack> {
        return List(tracks.length()) { i ->
            val t = tracks.getJSONObject(i)
            val album = t.optJSONObject("album")
            val artists = t.optJSONArray("artists")
            NativeTrack(
                id = t.getLong("id").toString(),
                neteaseId = t.getLong("id"),
                title = t.optString("name", "Unknown track"),
                artist = artists?.let { arr ->
                    List(arr.length()) { idx -> arr.getJSONObject(idx).optString("name") }
                        .filter { it.isNotBlank() }
                        .joinToString(", ")
                }.orEmpty().ifBlank { "Unknown artist" },
                album = album?.optString("name").orEmpty().ifBlank { "Unknown album" },
                artworkUrl = album?.optStringOrNull("picUrl"),
                durationMs = t.optLong("durationMs", 0L),
                streamUrl = "",
            )
        }
    }

    private fun JSONArray.toCompactList(limit: Int = 16): List<Any> {
        return List(kotlin.math.min(length(), limit)) { i -> opt(i) }
    }

    override suspend fun neteaseQrStart(): QrLoginStart {
        val o = callObject("netease_qr_start")
        return QrLoginStart(
            key = o.getString("key"),
            qrContent = o.getString("qrContent"),
        )
    }

    override suspend fun neteaseQrCheck(key: String): QrLoginStatus {
        val o = callObject("netease_qr_check", jsonObject("key" to key))
        return QrLoginStatus(
            code = o.getInt("code"),
            message = o.optStringOrNull("message"),
            nickname = o.optStringOrNull("nickname"),
        )
    }

    override suspend fun neteaseCaptchaSent(phone: String, countryCode: Int): CaptchaSentStatus {
        val o = callObject(
            "netease_captcha_sent",
            jsonObject("phone" to phone, "ctcode" to countryCode),
        )
        return CaptchaSentStatus(
            code = o.getInt("code"),
            message = o.optStringOrNull("message"),
        )
    }

    override suspend fun neteaseCaptchaVerify(
        phone: String,
        captcha: String,
        countryCode: Int,
    ): CaptchaSentStatus {
        val o = callObject(
            "netease_captcha_verify",
            jsonObject("phone" to phone, "captcha" to captcha, "ctcode" to countryCode),
        )
        return CaptchaSentStatus(
            code = o.getInt("code"),
            message = o.optStringOrNull("message"),
        )
    }

    override suspend fun neteasePhoneLogin(
        phone: String,
        captcha: String,
        countryCode: Int,
    ): PhoneLoginStatus {
        val o = callObject(
            "netease_phone_login",
            jsonObject("phone" to phone, "captcha" to captcha, "ctcode" to countryCode),
        )
        return PhoneLoginStatus(
            code = o.getInt("code"),
            message = o.optStringOrNull("message"),
            nickname = o.optStringOrNull("nickname"),
        )
    }

    override suspend fun neteaseSongUrls(ids: List<Long>, level: String): List<NativeSongUrl> {
        val arr = callArray(
            "netease_song_urls",
            jsonObject("ids" to JSONArray(ids), "level" to level),
        )
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            NativeSongUrl(
                id = o.getLong("id"),
                url = o.optStringOrNull("url"),
                bitrate = o.optInt("br", o.optInt("bitrate", 0)),
                sizeBytes = o.optLong("size", o.optLong("sizeBytes", 0L)),
                isTrial = o.optJSONObject("freeTrialInfo") != null,
                level = o.optStringOrNull("level"),
                fileType = o.optStringOrNull("type"),
                encodeType = o.optStringOrNull("encodeType"),
            )
        }
    }

    override suspend fun neteaseSongLyric(trackId: String): List<PipoLyricLine> {
        val raw = callObject("netease_song_lyric", jsonObject("id" to trackId.toLongOrNull()))
        return parseLyricObject(raw)
    }

    override suspend fun neteaseCloudLyric(songId: Long, userId: Long): List<PipoLyricLine> {
        val raw = callObject(
            "netease_cloud_lyric",
            jsonObject("songId" to songId, "userId" to userId),
        )
        return parseLyricObject(raw)
    }

    private fun parseLyricObject(raw: JSONObject): List<PipoLyricLine> {
        val translations = raw.optStringOrNull("translation")
            ?.let { LrcParser.parse(it) }
            .orEmpty()
        val wordLines = raw.optStringOrNull("yrc")?.let(YrcParser::parse).orEmpty()
        val lrc = raw.optStringOrNull("lyric")?.let(LrcParser::parse).orEmpty()
        val split = splitEmbeddedTranslationLines(lrc, translations)
        // 独立译文和内嵌译文都可能只覆盖一部分，不能因其中一份非空就整份舍弃另一份。
        val primary = wordLines.ifEmpty { split.primaryLines }
        val withEmbedded = attachTranslationLines(primary, split.embeddedTranslationLines)
        return attachTranslationLines(withEmbedded, translations)
    }

    override suspend fun neteaseLikeSong(id: Long, like: Boolean) {
        callRaw("netease_like_song", jsonObject("id" to id, "like" to like))
    }

    override suspend fun neteasePlaylistCreate(name: String): Long {
        val result = callObject("netease_playlist_create", jsonObject("name" to name))
        return result.getLong("id")
    }

    override suspend fun neteasePlaylistModifyTracks(
        playlistId: Long,
        op: String,
        trackIds: List<Long>,
    ) {
        callRaw(
            "netease_playlist_modify_tracks",
            jsonObject(
                "playlistId" to playlistId,
                "op" to op,
                "trackIds" to JSONArray(trackIds),
            ),
        )
    }

    override suspend fun audioCacheClear() {
        callRaw("audio_cache_clear")
    }

    override suspend fun audioCacheStats(): AudioCacheStats {
        val o = callObject("audio_cache_stats")
        return AudioCacheStats(
            totalBytes = o.optLong("totalBytes", 0L),
            count = o.optInt("count", 0),
            maxBytes = 0L,
        )
    }

    override suspend fun audioGetFeatures(trackId: Long, source: AudioAnalysisSource): AudioFeatures? {
        val raw = audioAnalysis("audio_get_features", trackId, source) ?: return null
        val o = JSONObject(raw)
        return AudioFeatures(
            trackId = o.getLong("trackId"),
            durationS = o.getDouble("durationS"),
            bpm = o.optDoubleOrNull("bpm"),
            bpmConfidence = o.getDouble("bpmConfidence"),
            firstBeatS = o.optDoubleOrNull("firstBeatS"),
            rmsDb = o.getDouble("rmsDb"),
            peakDb = o.getDouble("peakDb"),
            dynamicRangeDb = o.getDouble("dynamicRangeDb"),
            introEnergy = o.getDouble("introEnergy"),
            outroEnergy = o.getDouble("outroEnergy"),
            introLowEnergy = o.optDouble("introLowEnergy", 0.0),
            outroLowEnergy = o.optDouble("outroLowEnergy", 0.0),
            introVocalDensity = o.optDouble("introVocalDensity", 0.0),
            outroVocalDensity = o.optDouble("outroVocalDensity", 0.0),
            drumEntryS = o.optDoubleOrNull("drumEntryS"),
            vocalEntryS = o.optDoubleOrNull("vocalEntryS"),
            outroStartS = o.optDoubleOrNull("outroStartS"),
            spectralCentroidHz = o.getDouble("spectralCentroidHz"),
            tonalKey = if (o.has("tonalKey") && !o.isNull("tonalKey")) o.optInt("tonalKey") else null,
            tonalConfidence = o.optDouble("tonalConfidence", 0.0),
            headSilenceS = o.optDouble("headSilenceS", 0.0),
            tailSilenceS = o.optDouble("tailSilenceS", 0.0),
        )
    }

    override suspend fun aiSetProvider(providerId: String) {
        callRaw("ai_set_provider", jsonObject("provider" to providerId))
    }

    override suspend fun aiGetConfig(): AiConfigView {
        val o = callObject("ai_get_config")
        val providers = o.optJSONArray("providers") ?: JSONArray()
        return AiConfigView(
            activeProvider = o.optString("activeProvider", o.optString("active_provider", "")),
            activeChatProtocol = o.optStringOrNull("activeChatProtocol"),
            providers = List(providers.length()) { i ->
                val p = providers.getJSONObject(i)
                val reasoningOptions = p.optJSONArray("reasoningOptions") ?: JSONArray()
                AiProviderView(
                    id = p.getString("id"),
                    label = p.getString("label"),
                    hasKey = p.optBoolean("hasKey", p.optBoolean("has_key", false)),
                    keyPreview = p.optStringOrNull("keyPreview") ?: p.optStringOrNull("key_preview"),
                    model = p.getString("model"),
                    baseUrl = p.optString("baseUrl", p.optString("base_url", "")),
                    reasoningEffort = p.optStringOrNull("reasoningEffort"),
                    reasoningOptions = List(reasoningOptions.length()) { reasoningOptions.getString(it) },
                    reasoningSource = p.optStringOrNull("reasoningSource"),
                    reasoningFetchedAtMs = p.optLong("reasoningFetchedAtMs").takeIf { it > 0L },
                )
            },
        )
    }

    override suspend fun aiLiveCredentials(): AiLiveCredentials =
        AiLiveCredentials(callObject("ai_live_credentials").getString("apiKey"))

    override suspend fun aiListModels(providerId: String): List<ModelOption> {
        val arr = callArray("ai_list_models", jsonObject("provider" to providerId))
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            ModelOption(
                id = o.getString("id"),
                label = o.getString("label"),
            )
        }
    }

    override suspend fun aiFetchModels(providerId: String): AiModelCatalog {
        val o = callObject("ai_fetch_models", jsonObject("provider" to providerId))
        val arr = o.optJSONArray("models") ?: JSONArray()
        return AiModelCatalog(
            models = List(arr.length()) { i ->
                val m = arr.getJSONObject(i)
                ModelOption(id = m.getString("id"), label = m.optString("label", m.getString("id")))
            },
            fetchedAtMs = o.optLong("fetchedAtMs", System.currentTimeMillis()),
            baseUrl = o.optString("baseUrl", ""),
            capabilityRefreshIncomplete = o.optBoolean("capabilityRefreshIncomplete", false),
        )
    }

    override suspend fun aiSetBaseUrl(providerId: String, baseUrl: String) {
        callRaw("ai_set_base_url", jsonObject("provider" to providerId, "baseUrl" to baseUrl))
    }

    override suspend fun aiSetApiKey(providerId: String, key: String) {
        callRaw("ai_set_api_key", jsonObject("provider" to providerId, "key" to key))
    }

    override suspend fun aiClearApiKey(providerId: String) {
        callRaw("ai_clear_api_key", jsonObject("provider" to providerId))
    }

    override suspend fun aiSetModel(providerId: String, model: String) {
        callRaw("ai_set_model", jsonObject("provider" to providerId, "model" to model))
    }

    override suspend fun aiSetReasoningEffort(providerId: String, effort: String) {
        callRaw("ai_set_reasoning_effort", jsonObject("provider" to providerId, "effort" to effort))
    }

    override suspend fun aiPing(): String {
        return parseJsonString(callAiRaw("ai_ping", JSONObject(), chatReadExecutor))
    }

    override suspend fun aiChat(
        system: String?,
        user: String,
        temperature: Float?,
        maxTokens: Int?,
    ): String {
        val args = JSONObject()
            .put("user", user)
            .put("system", system)
            .put("temperature", temperature)
            .put("maxTokens", maxTokens)
        return parseJsonString(callAiRaw("ai_chat", args, chatReadExecutor))
    }

    override suspend fun aiChatTools(
        messagesJson: String,
        toolsJson: String,
        temperature: Float?,
        maxTokens: Int?,
    ): String = callAiRaw(
        "ai_chat_tools",
        toolChatArgs(messagesJson, toolsJson, temperature, maxTokens),
        toolChatReadExecutor,
    )

    override suspend fun aiChatToolsStreaming(
        messagesJson: String,
        toolsJson: String,
        temperature: Float?,
        maxTokens: Int?,
        onText: (String) -> Unit,
    ): String = callAiRaw(
        "ai_chat_tools",
        toolChatArgs(messagesJson, toolsJson, temperature, maxTokens),
        toolChatReadExecutor,
        onText,
    )

    private fun toolChatArgs(messagesJson: String, toolsJson: String, temperature: Float?, maxTokens: Int?): JSONObject =
        JSONObject()
            .put("messages", JSONArray(messagesJson))
            .put("tools", JSONArray(toolsJson))
            .put("temperature", temperature)
            .put("maxTokens", maxTokens)

    override suspend fun aiEmbed(inputs: List<String>): List<FloatArray> {
        if (inputs.isEmpty()) return emptyList()
        val args = JSONObject().put("inputs", JSONArray(inputs))
        val arr = callArray("ai_embed", args, timeoutMs = AI_EMBED_CALL_TIMEOUT_MS)
        val out = ArrayList<FloatArray>(arr.length())
        for (i in 0 until arr.length()) {
            val vec = arr.optJSONArray(i) ?: continue
            val f = FloatArray(vec.length())
            for (j in 0 until vec.length()) f[j] = vec.optDouble(j).toFloat()
            out.add(f)
        }
        return out
    }

    private suspend fun callObject(command: String, args: JSONObject = JSONObject(), timeoutMs: Long = DEFAULT_CALL_TIMEOUT_MS): JSONObject {
        return JSONObject(callRaw(command, args, timeoutMs))
    }

    private suspend fun callArray(
        command: String,
        args: JSONObject = JSONObject(),
        timeoutMs: Long = DEFAULT_CALL_TIMEOUT_MS,
    ): JSONArray {
        return JSONArray(callRaw(command, args, timeoutMs))
    }

    /**
     * 同一首歌的特征只保留一条 JNI 分析；多个调用方共享其成功或失败结果。
     * 单个调用方取消时仍让其他等待者继续，最后一个等待者离开才通知 Rust 停止。
     */
    override suspend fun audioGetStructure(trackId: Long, source: AudioAnalysisSource): TrackStructure? {
        val raw = audioAnalysis("audio_get_structure", trackId, source) ?: return null
        return TrackStructure.fromJson(raw)
    }

    override suspend fun audioRenderTransition(pairKey: Long, args: JSONObject): RenderedTransition? {
        val command = "audio_render_transition"
        val raw = if (args.optBoolean("cacheOnly")) {
            audioCachedResult(command, args)
        } else {
            try {
                withTimeout(DEFAULT_CALL_TIMEOUT_MS) {
                    awaitAudioAnalysis(
                        command = command,
                        trackId = pairKey,
                        args = args,
                        audioKey = listOf("outgoing", "incoming").joinToString("|") {
                            args.optJSONObject(it)?.optString("path").orEmpty()
                        },
                    )
                }
            } catch (e: TimeoutCancellationException) {
                throw RustBridgeException(command, "timeout after ${DEFAULT_CALL_TIMEOUT_MS / 1000}s")
            }
        } ?: return null
        return RenderedTransition.fromJson(raw)
    }

    override suspend fun audioDecodeWindow(
        trackId: Long, url: String, cacheKey: String?, startMs: Long, endMs: Long, outputPath: String, path: String,
        targetSampleRate: Int?,
    ): AudioWindow {
        val args = JSONObject()
            .put(
                "deck",
                JSONObject()
                    .put("trackId", trackId)
                    .put("url", url)
                    .put("cacheKey", cacheKey ?: url)
                    .put("path", path)
                    .put("startMs", startMs)
                    .put("gapless", false)
                    .put("gain", 1.0),
            )
            .put("endMs", endMs)
            .put("outputPath", outputPath)
            .apply { targetSampleRate?.let { put("targetSampleRate", it) } }
        val o = callObject("audio_decode_window", args, timeoutMs = DECODE_WINDOW_TIMEOUT_MS)
        return AudioWindow(
            path = o.optString("path", outputPath),
            sampleRate = o.optInt("sampleRate", 44_100),
            frames = o.optInt("frames", 0),
            startMs = o.optDouble("startMs", startMs.toDouble()).toLong(),
        )
    }

    override suspend fun audioEditStem(args: JSONObject): JSONObject? {
        val outputPath = args.getString("outputPath")
        val raw = withTimeoutOrNull(STEM_EDIT_TIMEOUT_MS) {
            awaitAudioAnalysis("audio_edit_stem", 0L, args, outputPath, STEM_EDIT_TIMEOUT_MS)
        } ?: return null
        return JSONObject(raw)
    }

    override suspend fun audioRenderSplice(pairKey: Long, args: JSONObject): SplicedTransition? {
        val command = "audio_render_splice"
        val raw = try {
            withTimeout(SPLICE_CALL_TIMEOUT_MS) {
                awaitAudioAnalysis(
                    command = command,
                    trackId = pairKey,
                    args = args,
                    audioKey = args.optString("outputPath"),
                    maxWorkMs = SPLICE_CALL_TIMEOUT_MS,
                )
            }
        } catch (e: TimeoutCancellationException) {
            throw RustBridgeException(command, "timeout after ${SPLICE_CALL_TIMEOUT_MS / 1000}s", retryable = true)
        }
        return SplicedTransition.fromJson(raw)
    }

    private suspend fun audioAnalysis(command: String, trackId: Long, source: AudioAnalysisSource): String? {
        val args = jsonObject("trackId" to trackId, "url" to source.url)
        source.path?.let { args.put("path", it) }
        if (source.cacheOnly) return audioCachedResult(command, args.put("cacheOnly", true))
        return try {
            withTimeout(DEFAULT_CALL_TIMEOUT_MS) {
                awaitAudioAnalysis(command = command, trackId = trackId, args = args, audioKey = source.path.orEmpty())
            }
        } catch (e: TimeoutCancellationException) {
            throw RustBridgeException(command, "timeout after ${DEFAULT_CALL_TIMEOUT_MS / 1000}s")
        }
    }

    /**
     * 只查 Rust 已缓存的分析/渲染结果（读一个 JSON 文件）：不进串行分析队列排在整曲解码后面，
     * 也不与真正的分析请求合并。未命中返回 null。
     */
    private suspend fun audioCachedResult(command: String, args: JSONObject): String? {
        val requestId = "cached-${nextAudioRequestId.incrementAndGet()}"
        return callRaw(command, JSONObject(args.toString()).put("requestId", requestId))
            .takeUnless { it.trim() == "null" }
    }

    /**
     * 特征与结构分析共用一个串行执行器；同一命令 + 曲目 + 音频文件的并发请求合并为一次 native 调用。
     * [audioKey] 是本次的临时音频路径：合并只发生在共用同一文件（同一份租约）的调用方之间，
     * 否则先到者的租约释放、文件删除后，合并请求会退回按 url 重下。不同文件的请求串行执行，
     * 后一个直接命中 Rust 已写下的结果缓存。
     */
    private suspend fun awaitAudioAnalysis(
        command: String,
        trackId: Long,
        args: JSONObject,
        audioKey: String,
        maxWorkMs: Long = DEFAULT_CALL_TIMEOUT_MS,
    ): String =
        suspendCancellableCoroutine { continuation ->
            val key = "$command:$trackId:$audioKey"
            val (request, created) = synchronized(audioFeatureRequests) {
                val existing = audioFeatureRequests[key]
                val request = if (existing != null && !existing.finished.get() && !existing.cancelled.get()) {
                    existing
                } else {
                    AudioFeatureRequest(
                        key = key,
                        command = command,
                        requestId = "audio-$trackId-${nextAudioRequestId.incrementAndGet()}",
                        args = JSONObject(args.toString()).put("maxWorkMs", maxWorkMs),
                    ).also { created ->
                        audioFeatureRequests[key] = created
                    }
                }
                request.waiters.incrementAndGet()
                request to (request !== existing)
            }
            if (created) {
                val executor = if (command == "audio_render_splice" && args.optBoolean("bridgeOnly"))
                    playbackSpliceExecutor else audioFeatureExecutor
                executor.execute { runAudioFeatureRequest(request) }
            }

            continuation.invokeOnCancellation { releaseAudioFeatureWaiter(request) }
            request.result.whenComplete { raw, error ->
                if (!continuation.isActive) return@whenComplete
                if (error != null) {
                    continuation.resumeWithException(error)
                } else {
                    continuation.resume(raw)
                }
            }
        }

    private fun runAudioFeatureRequest(request: AudioFeatureRequest) {
        // Register the transition to JNI under the same lock as the last waiter.
        // A queued cancellation must not create a Rust flag for work that never starts.
        val shouldRun = synchronized(audioFeatureRequests) {
            if (request.cancelled.get() || request.waiters.get() == 0) false
            else {
                request.started.set(true)
                true
            }
        }
        if (!shouldRun) {
            request.result.completeExceptionally(RustBridgeException(request.command, "cancelled"))
            request.finished.set(true)
            return
        }
        val outcome = runCatching {
            validateRawResponse(
                request.command,
                invokeNative(
                    request.command,
                    request.args.put("requestId", request.requestId).toString(),
                ),
            )
        }
        request.finished.set(true)
        synchronized(audioFeatureRequests) {
            if (audioFeatureRequests[request.key] === request) {
                audioFeatureRequests.remove(request.key)
            }
        }
        outcome.fold(request.result::complete, request.result::completeExceptionally)
    }

    private fun releaseAudioFeatureWaiter(request: AudioFeatureRequest) {
        val shouldCancel = synchronized(audioFeatureRequests) {
            val remaining = request.waiters.decrementAndGet()
            if (remaining != 0 || request.finished.get() || !request.cancelled.compareAndSet(false, true)) {
                false
            } else {
                if (audioFeatureRequests[request.key] === request) {
                    audioFeatureRequests.remove(request.key)
                }
                request.started.get()
            }
        }
        if (shouldCancel) {
            // This command only flips an atomic flag under a short registry lock;
            // it performs no I/O. Never queue cancellation behind slow search/AI calls.
            cancelAudioRequest(request.requestId)
        }
    }

    private fun cancelAudioRequest(requestId: String) {
        runCatching {
            invokeNative("audio_cancel_features", jsonObject("requestId" to requestId).toString())
        }
    }

    // Tool calls get their own slots. Cancelling an AI waiter never holds the chat queue
    // until native returns, and running requests still have the Rust HTTP deadline.
    private suspend fun callAiRaw(
        command: String,
        args: JSONObject,
        executor: ThreadPoolExecutor,
        onText: ((String) -> Unit)? = null,
    ): String {
        val requestId = nextAiRequestId.incrementAndGet()
        args.put("_pipoRequestId", requestId)
        val tools = args.optJSONArray("tools")
        val webSearch = tools != null && (0 until tools.length()).any {
            tools.optJSONObject(it)?.optString("type") == "web_search"
        }
        val compaction = args.optJSONArray("messages")?.optJSONObject(0)?.let {
            it.optString("role") == "system" && it.optBoolean("_pipo_context_compaction")
        } == true && args.optJSONArray("tools")?.length() == 0
        val timeoutMs = when {
            compaction || webSearch -> AiRequestPolicy.LONG_BRIDGE_TIMEOUT_MS
            else -> AiRequestPolicy.CHAT_BRIDGE_TIMEOUT_MS
        }
        // Interactive tool calls and their compaction must not queue behind DJ batch analysis.
        val requestExecutor = if (command == "ai_chat_tools" && (onText != null || compaction))
            interactiveToolChatReadExecutor else executor
        return withTimeoutOrNull(timeoutMs) {
            awaitCancellableRead(command, args.toString(), requestExecutor, onText)
        } ?: run {
            // A waiter deadline can expire before native returns its snapshot.
            // Do not attribute this request to a cached or subsequently selected model.
            DiagnosticsLogStore.record(
                "ai_agent", "bridge_ai_wait_timeout",
                mapOf("stage" to command, "requestId" to requestId, "bridgeTimeoutMs" to timeoutMs),
            )
            throw RustBridgeException(command, "timeout after ${timeoutMs / 1000}s")
        }
    }

    private suspend fun callRaw(
        command: String,
        args: JSONObject = JSONObject(),
        timeoutMs: Long = DEFAULT_CALL_TIMEOUT_MS,
    ): String {
        // 普通 invokeNative 是同步调用，withContext 仍须等 native 返回。
        // 搜索、资料库水合与单曲成员确认分别限制并发/排队；只读取消不占住播放与账号的 bridge 池。
        // 音频分析改由 awaitAudioFeatures 单独调度，并通过专用原子标记传播取消。
        //
        // 默认 30s 是按网易 API 估的(正常 RTT < 2s)。Embedding 的 Rust 超时为 60s，
        // Kotlin 多留 5s，让 Rust 先收口。
        return try {
            withTimeout(timeoutMs) {
                if (command in CANCELLABLE_CATALOG_READS) awaitCancellableRead(command, args.toString(), catalogReadExecutor)
                else if (command == "netease_playlist_track_ids") awaitCancellableRead(command, args.toString(), membershipReadExecutor)
                else if (command in CANCELLABLE_LIBRARY_READS) awaitCancellableRead(command, args.toString(), libraryReadExecutor)
                else withContext(bridgeDispatcher) {
                    validateRawResponse(command, invokeNative(command, args.toString()))
                }
            }
        } catch (e: TimeoutCancellationException) {
            // 转成 RustBridgeException,跟其它 bridge 错误统一被上层 runCatching 捕获,
            // 不会冒泡成未捕获异常崩 app
            throw RustBridgeException(command, "timeout after ${timeoutMs / 1000}s")
        }
    }

    /** Cancel the waiter/queued read immediately; running JNI reads retain their native
     * HTTP deadlines on bounded executors. Multi-request hydration may finish later,
     * but cannot keep a foreground coroutine (and its library/UI lock) waiting.
     * Account mutations, playback resolution and audio analysis retain their own owners. */
    private suspend fun awaitCancellableRead(
        command: String,
        args: String,
        executor: ThreadPoolExecutor,
        onText: ((String) -> Unit)? = null,
    ): String =
        suspendCancellableCoroutine { continuation ->
            val task = FutureTask<Unit> {
                if (continuation.isActive) {
                    try {
                        val raw = if (onText == null) {
                            invokeNative(command, args)
                        } else {
                            invokeToolChatNative(args, Predicate { text ->
                                if (continuation.isActive) onText(text)
                                continuation.isActive
                            })
                        }
                        continuation.resume(validateRawResponse(command, raw))
                    } catch (error: Exception) {
                        continuation.resumeWithException(error)
                    }
                }
            }
            continuation.invokeOnCancellation {
                task.cancel(false)
                executor.remove(task)
            }
            try { executor.execute(task) }
            catch (error: RejectedExecutionException) { continuation.resumeWithException(error) }
        }

    private fun validateRawResponse(command: String, raw: String): String {
        val trimmed = raw.trimStart()
        if (trimmed.isBlank()) {
            throw RustBridgeException(command, "empty response")
        }
        if (trimmed.startsWith("{")) {
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            val aiRequest = obj?.optJSONObject("_pipoAiRequest")
            if (obj != null && aiRequest != null) {
                val message = obj.optStringOrNull("error")
                // Native labels come from the exact snapshot used for this request.
                // Only copy explicit safe fields; never dump the envelope or args.
                DiagnosticsLogStore.record(
                    "ai_agent", "bridge_ai_request",
                    mapOf(
                        "stage" to command,
                        "requestId" to aiRequest.optLongOrNull("requestId"),
                        "metadataSource" to "native_request_snapshot",
                        "provider" to aiRequest.optStringOrNull("provider"),
                        "model" to aiRequest.optStringOrNull("model"),
                        "protocol" to aiRequest.optStringOrNull("protocol"),
                        "reasoningEffort" to aiRequest.optStringOrNull("reasoningEffort"),
                        "nativeElapsedMs" to aiRequest.optLongOrNull("nativeElapsedMs"),
                        "success" to message.isNullOrBlank(),
                        "providerError" to message?.let { AiRequestPolicy.diagnostic(it, null) },
                    ),
                )
                if (!message.isNullOrBlank()) throw RustBridgeException(command, message)
                // JSONObject.get returns an unquoted String for ordinary chat.
                val result = obj.get("result")
                return if (result is String) JSONObject.quote(result) else result.toString()
            }
            // 显式 error 字段 → bridge 层传上来的错误(不是网易业务码)
            val message = obj?.optStringOrNull("error")
            if (!message.isNullOrBlank()) {
                throw RustBridgeException(command, message)
            }
        }
        return raw
    }

    private external fun invokeNative(command: String, argsJson: String): String
    private external fun invokeToolChatNative(argsJson: String, onText: Predicate<String>): String

    private fun callInit(appDataDir: String) {
        invokeNative("bridge_init", jsonObject("appDataDir" to appDataDir).toString())
    }

    companion object {
        private val CANCELLABLE_CATALOG_READS = setOf(
            "netease_search", "netease_daily_recommended_tracks",
            "netease_personal_fm_tracks", "netease_similar_tracks",
        )
        // Library hydration must release the synchronizer's lock when foreground work arrives.
        // Keep running JNI reads bounded and separate from search, playback and account writes.
        private val CANCELLABLE_LIBRARY_READS = setOf(
            "netease_user_playlists", "netease_playlist_detail",
        )
        private val membershipReadExecutor = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(4),
            { task -> Thread(task, "pipo-membership-read").apply { isDaemon = true } },
        )
        private val libraryReadExecutor = ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(4),
            { task -> Thread(task, "pipo-library-read").apply { isDaemon = true } },
        )
        private val catalogReadExecutor = ThreadPoolExecutor(
            3, 3, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(12),
            { task -> Thread(task, "pipo-catalog-read").apply { isDaemon = true } },
        )
        private val toolChatReadExecutor = ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(2),
            { task -> Thread(task, "pipo-ai-tools").apply { isDaemon = true } },
        )
        private val interactiveToolChatReadExecutor = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1),
            { task -> Thread(task, "pipo-ai-interactive").apply { isDaemon = true } },
        )
        private val chatReadExecutor = ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(2),
            { task -> Thread(task, "pipo-ai-chat").apply { isDaemon = true } },
        )
        private val nextAiRequestId = AtomicLong(0)
        private const val DEFAULT_CALL_TIMEOUT_MS = 30_000L
        /** 拼接渲染要解码并写完整首下一首。 */
        private const val SPLICE_CALL_TIMEOUT_MS = 90_000L
        /** 窗口解码可能要先把整首歌下载进缓存。 */
        private const val DECODE_WINDOW_TIMEOUT_MS = 75_000L
        private const val STEM_EDIT_TIMEOUT_MS = 20_000L

        /** Embedding 可批处理较大输入；Rust 60s，Kotlin 留 65s。 */
        private const val AI_EMBED_CALL_TIMEOUT_MS = 65_000L

        private val audioFeatureExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "pipo-audio-analysis").apply { isDaemon = true }
        }
        private val playbackSpliceExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "pipo-playback-splice").apply { isDaemon = true }
        }

        private val audioFeatureRequests = HashMap<String, AudioFeatureRequest>()
        private val nextAudioRequestId = AtomicLong(0)

        private const val BRIDGE_PARALLELISM = 6
        private val bridgeExecutor = Executors.newFixedThreadPool(BRIDGE_PARALLELISM) { task ->
            Thread(task, "pipo-rust-bridge").apply { isDaemon = true }
        }
        private val bridgeDispatcher = bridgeExecutor.asCoroutineDispatcher()

        init {
            System.loadLibrary("pipo_native_bridge")
        }
    }

    private class AudioFeatureRequest(
        val key: String,
        val command: String,
        val requestId: String,
        val args: JSONObject,
        val result: CompletableFuture<String> = CompletableFuture(),
        val waiters: AtomicInteger = AtomicInteger(),
        val started: AtomicBoolean = AtomicBoolean(),
        val cancelled: AtomicBoolean = AtomicBoolean(),
        val finished: AtomicBoolean = AtomicBoolean(),
    )
}

class RustBridgeException(val command: String, message: String, val retryable: Boolean = false) :
    RuntimeException("$command: $message")

internal object LrcParser {
    private val stamp = Regex("""\[(\d{1,2}):(\d{2})(?:\.(\d{1,3}))?]""")
    private val offsetTag = Regex("""\[(?:offset|offsetMs)\s*:\s*([+-]?\d+)]""", RegexOption.IGNORE_CASE)

    fun parse(lrc: String): List<PipoLyricLine> {
        val offsetMs = offsetTag.find(lrc)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val points = lrc.lineSequence().flatMap { line ->
            val text = offsetTag.replace(stamp.replace(line, ""), "").trim()
            stamp.findAll(line).mapNotNull { match ->
                if (!isRenderableLrcText(text)) return@mapNotNull null
                val min = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
                val sec = match.groupValues[2].toLongOrNull() ?: return@mapNotNull null
                val frac = match.groupValues[3].padEnd(3, '0').take(3).toLongOrNull() ?: 0L
                PipoLyricLine(
                    startMs = (min * 60_000L + sec * 1000L + frac + offsetMs).coerceAtLeast(0L),
                    durationMs = 0L,
                    text = text,
                    timing = PipoLyricTiming.Line,
                )
            }
        }.sortedBy { it.startMs }.toList()

        // 同一拍的两行应一起持续到下一个不同的时间戳。
        var nextIndex = 0
        return points.mapIndexed { index, line ->
            if (nextIndex <= index) {
                nextIndex = index + 1
                while (nextIndex < points.size && points[nextIndex].startMs == line.startMs) nextIndex++
            }
            val next = points.getOrNull(nextIndex)?.startMs
            line.copy(durationMs = ((next ?: (line.startMs + 3200L)) - line.startMs).coerceAtLeast(500L))
        }
    }

    private fun isRenderableLrcText(text: String): Boolean {
        val compact = text.trim()
        if (compact.isEmpty()) return false
        return compact.any { ch ->
            ch.isLetterOrDigit() || ch in '\u4e00'..'\u9fff' || ch in '\u3040'..'\u30ff' || ch in '\uac00'..'\ud7af'
        }
    }
}

private data class EmbeddedTranslationSplit(
    val primaryLines: List<PipoLyricLine>,
    val embeddedTranslationLines: List<PipoLyricLine> = emptyList(),
)

private fun splitEmbeddedTranslationLines(
    lines: List<PipoLyricLine>,
    translationLines: List<PipoLyricLine>,
): EmbeddedTranslationSplit {
    if (lines.size < 2) return EmbeddedTranslationSplit(lines)
    // 只拆实际成对的双语行。整首混唱两种语言，不能仅凭行数相近删掉其中一种语言。
    val pairs = lines.groupBy { it.startMs }.values.filter { group ->
        group.size == 2 && group.none { LyricSingerLabels.isSingerHeading(it.text) }
    }
    if (pairs.isEmpty()) return EmbeddedTranslationSplit(lines)
    val known = translationLines.groupBy { it.text.trim() }
    val embedded = mutableSetOf<PipoLyricLine>()
    val bilingual = mutableListOf<PipoLyricLine>()
    for (pair in pairs) {
        val confirmed = pair.singleOrNull { line ->
            known[line.text.trim()].orEmpty().any { kotlin.math.abs(it.startMs - line.startMs) <= 200L }
        }
        if (confirmed != null) {
            embedded += confirmed
            continue
        }
        val first = languageBucketForText(pair[0].text) ?: continue
        val second = languageBucketForText(pair[1].text) ?: continue
        if (first != LyricLanguageBucket.Cjk && second == LyricLanguageBucket.Cjk) bilingual += pair[1]
    }
    // 无独立译文时，只接收反复出现的“外文原文 + 同拍中文译文”结构。
    if (bilingual.size >= MIN_EMBEDDED_TRANSLATION_LINES && bilingual.size * 4 >= lines.size) {
        embedded.addAll(bilingual)
    }
    if (embedded.isEmpty()) return EmbeddedTranslationSplit(lines)
    return EmbeddedTranslationSplit(lines.filterNot { it in embedded }, lines.filter { it in embedded })
}

private fun languageBucketForText(text: String): LyricLanguageBucket? {
    var latin = 0
    var cjk = 0
    var kana = 0
    var hangul = 0
    for (ch in text) {
        when {
            ch in 'a'..'z' || ch in 'A'..'Z' || ch.isDigit() -> latin += 1
            ch in '\u3040'..'\u30ff' -> kana += 1
            ch in '\uac00'..'\ud7af' -> hangul += 1
            ch in '\u4e00'..'\u9fff' -> cjk += 1
        }
    }
    val buckets = listOf(
        LyricLanguageBucket.Latin to latin,
        LyricLanguageBucket.Cjk to cjk,
        LyricLanguageBucket.Kana to kana,
        LyricLanguageBucket.Hangul to hangul,
    )
    val (bucket, count) = buckets.maxBy { it.second }
    return if (count >= MIN_LANGUAGE_BUCKET_CHARS) bucket else null
}

private enum class LyricLanguageBucket {
    Latin,
    Cjk,
    Kana,
    Hangul,
}

private fun attachTranslationLines(
    primaryLines: List<PipoLyricLine>,
    translationLines: List<PipoLyricLine>,
): List<PipoLyricLine> {
    if (primaryLines.isEmpty() || translationLines.isEmpty()) return primaryLines
    val translations = translationLines.distinctBy { it.startMs to it.text.trim() }
    return primaryLines.map { line ->
        if (OnlineLyricSupport.hasTranslation(line)) return@map line
        val match = OnlineLyricSupport.nearestLine(translations, line.startMs, TRANSLATION_MAX_START_DISTANCE_MS)
            ?: return@map line
        if (OnlineLyricSupport.nearestLine(primaryLines, match.startMs, TRANSLATION_MAX_START_DISTANCE_MS) !== line ||
            match.text.trim() == line.text.trim()
        ) return@map line
        val translated = PipoLyricLine(
            line.startMs, line.durationMs, match.text.trim(), role = PipoLyricRole.Translation, alignment = line.alignment,
        )
        line.copy(companionLines = line.companionLines + translated)
    }
}

private const val TRANSLATION_MAX_START_DISTANCE_MS = 1_650L
private const val MIN_EMBEDDED_TRANSLATION_LINES = 4
private const val MIN_LANGUAGE_BUCKET_CHARS = 2

private fun jsonObject(vararg pairs: Pair<String, Any?>): JSONObject {
    val o = JSONObject()
    pairs.forEach { (key, value) -> o.put(key, value) }
    return o
}

private fun JSONObject.optStringOrNull(name: String): String? {
    if (isNull(name)) return null
    return optString(name).takeIf { it.isNotBlank() }
}

private fun JSONObject.optDoubleOrNull(name: String): Double? {
    if (isNull(name)) return null
    return optDouble(name)
}

private fun JSONObject.optLongOrNull(name: String): Long? {
    if (isNull(name) || !has(name)) return null
    return optLong(name)
}

private fun parseJsonString(raw: String): String {
    return if (raw.trimStart().startsWith("\"")) {
        JSONArray("[$raw]").getString(0)
    } else {
        raw
    }
}
