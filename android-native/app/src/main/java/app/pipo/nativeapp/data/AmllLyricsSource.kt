package app.pipo.nativeapp.data

import android.content.Context
import app.pipo.nativeapp.DiagnosticsLogStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.io.File

/**
 * 从 AMLL 社区逐词库按网易云或 Apple Music 的曲目 ID 查找，分平台缓存。
 *
 * 成功缓存七天，未收录记录一天；网络失败尝试作者镜像并保留已验证缓存。
 * 旧版无期限的空 .404 哨兵会失效，避免数据库补录后仍永久使用回退歌词。
 */
class AmllLyricsSource(private val context: Context) {

    private val cacheDir: File by lazy {
        File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
    }

    /**
     * 尝试拿到 trackId 对应的 AMLL 歌词。
     *   · 返回非空 list = 命中并解析成功
     *   · 返回 null = 没命中（404 / 非数字 ID / 网络失败 / 解析失败），调用方应回落到原源
     */
    suspend fun lyricsForTrack(trackId: String, preferChinese: Boolean = false): List<PipoLyricLine>? =
        load(trackId, null, preferChinese)

    internal suspend fun lyricsForApple(track: NativeTrack): List<PipoLyricLine>? {
        val source = track.musicSource?.takeIf { it.providerId == MusicProviders.APPLE } ?: return null
        if (track.durationMs <= 0L) return null
        return load(source.mediaId, track, preferChinese = true)
    }

    private suspend fun load(trackId: String, apple: NativeTrack?, preferChinese: Boolean): List<PipoLyricLine>? {
        if (trackId.length !in 1..24 || trackId.any { !it.isDigit() }) {
            log(trackId, "skip_non_numeric", lineCount = null)
            return null
        }
        return withContext(Dispatchers.IO) {
            val key = if (apple == null) trackId else "apple-$trackId"
            val diagnosticId = apple?.sourceKey ?: trackId
            val cacheFile = File(cacheDir, "$key$TTML_SUFFIX")
            val missFile = File(cacheDir, "$key$MISS_SUFFIX")
            fun parse(body: String) = AmllTtmlParser.parse(body, apple?.musicSource?.mediaId, preferChinese)
                .takeIf { OnlineLyricSupport.validTimings(it, apple?.durationMs ?: 0L) }

            val now = System.currentTimeMillis()
            val cached = if (cacheFile.length() in 1..MAX_CACHE_FILE_BYTES) {
                runCatching { parse(cacheFile.readText(Charsets.UTF_8)) }.getOrNull()
            } else null
            if (cached != null && now - cacheFile.lastModified() in 0 until CACHE_TTL_MS) {
                log(diagnosticId, "hit_cache", cached.size)
                return@withContext cached
            }
            val missUntil = runCatching { missFile.readText().toLongOrNull() }.getOrNull()
            if ((cached == null || apple != null) && missUntil != null && missUntil > now && missUntil - now <= MISS_TTL_MS) {
                log(diagnosticId, if (cached == null) "miss_cached_404" else "hit_stale_cache", cached?.size)
                return@withContext cached
            }
            missFile.delete()
            val result = if (apple == null) fetchOnce(trackId) else fetchByAppleId(trackId)
            if (result == null) {
                log(diagnosticId, if (cached != null) "hit_stale_cache" else "miss_network_error", cached?.size)
                return@withContext cached
            }
            when (result) {
                FetchResult.WrongId -> {
                    log(diagnosticId, "id_mismatch", cached?.size)
                    cached
                }
                FetchResult.NotFound -> {
                    if (apple == null) cacheFile.delete()
                    val ttl = if (apple != null) APPLE_MISS_TTL_MS else MISS_TTL_MS
                    runCatching { missFile.writeText((now + ttl).toString()) }
                    trimCache()
                    val retained = cached.takeIf { apple != null }
                    log(diagnosticId, if (retained == null) "miss_404" else "hit_stale_cache", retained?.size)
                    retained
                }
                is FetchResult.Ok -> {
                    val parsed = runCatching { parse(result.body) }.getOrNull()
                    if (parsed.isNullOrEmpty()) {
                        log(diagnosticId, "parse_failed", lineCount = null)
                        cached
                    } else {
                        writeCache(cacheFile, result.body)
                        log(diagnosticId, "hit_${result.origin}", lineCount = parsed.size)
                        parsed
                    }
                }
            }
        }
    }

    private fun log(trackId: String, result: String, lineCount: Int?) {
        // 走 area="lyrics" / event="amll_resolve" —— 用户从设置里分享诊断日志时，
        // 一眼能看出每首歌走的是 AMLL（字级）还是 yrc/lrc（回落）。
        val fields = mutableMapOf<String, Any?>(
            "trackId" to trackId,
            "result" to result,
        )
        if (lineCount != null) fields["lineCount"] = lineCount
        DiagnosticsLogStore.record(
            area = "lyrics",
            event = "amll_resolve",
            fields = fields,
        )
    }

    // This is AMLL's community index. Only send the public ID, never Apple credentials.
    private suspend fun fetchByAppleId(id: String): FetchResult? {
        return try {
            val response = withTimeoutOrNull(3_000L) {
                OnlineLyricSupport.requestJson(Request.Builder()
                    .url("https://api.amll.dev/v1/lyrics/get?appleMusicId=$id")
                    .header("User-Agent", USER_AGENT).header("Accept", "application/json").build())
            } ?: return null
            if (response.optInt("status") != 200) return null
            val data = response.optJSONObject("data") ?: return null
            val ids = data.optJSONArray("appleMusicIds") ?: return FetchResult.WrongId
            if ((0 until ids.length()).none { ids.optString(it) == id }) return FetchResult.WrongId
            val body = data.optString("lyrics").takeIf { it.isNotBlank() } ?: return null
            FetchResult.Ok(body, "apple_id")
        } catch (e: CancellationException) {
            throw e
        } catch (e: LyricHttpException) {
            if (e.statusCode == 404) FetchResult.NotFound else null
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchOnce(trackId: String): FetchResult? {
        val urls = listOf("$BASE_URL$trackId$TTML_SUFFIX", "$MIRROR_URL$trackId")
        for ((index, url) in urls.withIndex()) {
            try {
                val body = withTimeoutOrNull(4_000L) {
                    OnlineLyricSupport.requestText(
                        Request.Builder().url(url).header("User-Agent", USER_AGENT)
                            .header("Accept", "application/ttml+xml,application/xml,text/xml,*/*").build(),
                    )
                }
                if (!body.isNullOrBlank()) return FetchResult.Ok(body, if (index == 0) "network" else "mirror")
            } catch (e: CancellationException) {
                throw e
            } catch (e: LyricHttpException) {
                // Only the canonical repository can establish that the song is not indexed.
                if (index == 0 && e.statusCode == 404) return FetchResult.NotFound
            } catch (_: Exception) {
                // The mirror is a fallback for transport failure, never a reason to cache a miss.
            }
        }
        return null
    }

    private fun writeCache(target: File, body: String) {
        runCatching {
            val temporary = File.createTempFile("amll-", ".tmp", cacheDir)
            try {
                temporary.writeText(body, Charsets.UTF_8)
                temporary.renameTo(target)
            } finally {
                temporary.delete()
            }
            trimCache()
        }
    }

    private fun trimCache() {
        cacheDir.listFiles()?.filter { it.extension == "ttml" || it.extension == "404" }
            ?.sortedByDescending { it.lastModified() }?.drop(MAX_CACHE_FILES)?.forEach { it.delete() }
    }

    private sealed class FetchResult {
        object WrongId : FetchResult()
        object NotFound : FetchResult()
        data class Ok(val body: String, val origin: String) : FetchResult()
    }

    companion object {
        private const val BASE_URL = "https://raw.githubusercontent.com/amll-dev/amll-ttml-db/main/ncm-lyrics/"
        private const val MIRROR_URL = "https://amll-ttml-db.stevexmh.net/ncm/"
        private const val TTML_SUFFIX = ".ttml"
        private const val MISS_SUFFIX = ".404"
        private const val CACHE_SUBDIR = "amll-lyrics"
        private const val CACHE_TTL_MS = 7 * 24 * 60 * 60 * 1000L
        private const val MISS_TTL_MS = 24 * 60 * 60 * 1000L
        private const val APPLE_MISS_TTL_MS = 60 * 60 * 1000L
        private const val MAX_CACHE_FILE_BYTES = 2 * 1024 * 1024L
        private const val MAX_CACHE_FILES = 256
        private const val USER_AGENT = "Pipo-Android/AMLL-fetch"
    }
}
