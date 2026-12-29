package app.pipo.nativeapp.playback

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.NativeTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Mixtape 需要分析或校验音频时，把整曲存进 Media3 播放缓存，并发几首一起下。
 *
 * 之后的结构分析、干跑自检、人声分离解码窗口都按同一个 cache key 读本地，不再各自重新下载——
 * 2026-10-28 日志：QQ CDN 单连接约 200 KB/s，一首 3 MB 要 15 s，分离阶段每个窗口都重下一遍，
 * 13 个接缝的分离用了 4 分多钟（推理本身每个窗口不到 1 s）。歌最终会被播放，缓存也就是播放时的那份。
 * CacheWriter 自动跳过已缓存区段，重复调用只补洞。
 */
@UnstableApi
internal class StationAudioPrefetcher(private val context: Context) {

    class Result(
        val cached: Int,
        val failed: Int,
        val skipped: Int,
        val bytes: Long,
        val elapsedMs: Long,
        val failedKeys: Set<String>,
    )

    suspend fun incompleteTracks(tracks: List<NativeTrack>): List<NativeTrack> = withContext(Dispatchers.IO) {
        val cache = PipoMediaCache.get(context)
        tracks.filter { track ->
            val key = PlaybackCacheKeys.forTrack(track) ?: return@filter true
            val length = ContentMetadata.getContentLength(cache.getContentMetadata(key))
            length <= 0L || !cache.isCached(key, 0L, length)
        }
    }

    /** 核验已提交的整曲分片，不拷贝音频、不创建数据源，也不补缓存缺口。 */
    suspend fun hasReadableCompleteAudio(track: NativeTrack): Boolean = withContext(Dispatchers.IO) {
        val key = PlaybackCacheKeys.forTrack(track) ?: return@withContext false
        val cache = PipoMediaCache.get(context)
        val length = ContentMetadata.getContentLength(cache.getContentMetadata(key))
        if (length <= 0L || !cache.isCached(key, 0L, length)) return@withContext false
        var covered = 0L
        for (span in cache.getCachedSpans(key)) {
            if (covered >= length) break
            if (!span.isCached || span.position > covered || span.length <= 0L ||
                span.position > Long.MAX_VALUE - span.length) return@withContext false
            val end = span.position + span.length
            if (end <= covered) continue
            val file = span.file ?: return@withContext false
            val readable = try {
                RandomAccessFile(file, "r").use {
                    if (it.length() < span.length) false else {
                        it.seek(0L)
                        if (it.read() < 0) false else {
                            it.seek(span.length - 1L)
                            it.read() >= 0
                        }
                    }
                }
            } catch (_: java.io.IOException) { false }
            if (!readable) return@withContext false
            covered = end
        }
        covered >= length
    }

    suspend fun prefetch(
        tracks: List<NativeTrack>,
        purpose: String,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Result = coroutineScope {
        val startedAt = System.currentTimeMillis()
        val semaphore = Semaphore(PARALLELISM)
        val done = AtomicInteger(0)
        val cached = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val timedOut = AtomicInteger(0)
        val skipped = AtomicInteger(0)
        val bytes = AtomicLong(0L)
        val failedKeys = ConcurrentHashMap.newKeySet<String>()
        val factory = PipoMediaDataSources.cacheFactory(context.applicationContext)
        tracks.map { track ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val url = track.streamUrl.takeIf { it.isNotBlank() }
                    if (url == null) {
                        skipped.incrementAndGet()
                    } else {
                        val cacheKey = PlaybackCacheKeys.forTrack(track)
                        val dataSpec = DataSpec.Builder()
                            .setUri(url)
                            .setKey(cacheKey ?: url)
                            .setPosition(0L)
                            .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                            .build()
                        val writer = CacheWriter(factory.createDataSourceForDownloading(), dataSpec, null) { _, _, newBytes ->
                            bytes.addAndGet(newBytes)
                        }
                        // 取消后保留并发名额，直到该下载退出并释放缓存区段。
                        val outcome = coroutineScope {
                            val download = async {
                                try {
                                    runInterruptible { writer.cache() }
                                    true
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (_: Exception) {
                                    false
                                }
                            }
                            try {
                                withTimeoutOrNull(TRACK_TIMEOUT_MS) { download.await() }.also { result ->
                                    if (result == null) {
                                        writer.cancel()
                                        download.cancel()
                                    }
                                }
                            } catch (error: CancellationException) {
                                writer.cancel()
                                download.cancel()
                                throw error
                            }
                        }
                        if (outcome == true) {
                            cached.incrementAndGet()
                        } else {
                            failed.incrementAndGet()
                            if (outcome == null) timedOut.incrementAndGet()
                            cacheKey?.let(failedKeys::add)
                        }
                    }
                    onProgress(done.incrementAndGet(), tracks.size)
                }
            }
        }.awaitAll()
        val result = Result(
            cached.get(), failed.get(), skipped.get(), bytes.get(), System.currentTimeMillis() - startedAt,
            failedKeys.toSet(),
        )
        DiagnosticsLogStore.record(
            area = "dj",
            event = "dj_station_prefetch",
            fields = mapOf(
                "purpose" to purpose,
                "tracks" to tracks.size,
                "cached" to result.cached,
                "failed" to result.failed,
                "timedOut" to timedOut.get(),
                "skipped" to result.skipped,
                "downloadedBytes" to result.bytes,
                "elapsedMs" to result.elapsedMs,
            ),
        )
        result
    }

    private companion object {
        /** QQ CDN 单连接慢，多开几路；网易云单首 1 s 内就能下完。 */
        const val PARALLELISM = 4
        const val TRACK_TIMEOUT_MS = 65_000L
    }
}
