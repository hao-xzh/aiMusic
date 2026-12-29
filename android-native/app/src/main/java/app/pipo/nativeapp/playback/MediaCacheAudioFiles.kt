package app.pipo.nativeapp.playback

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata
import app.pipo.nativeapp.DiagnosticsLogStore
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 特征/结构分析与切歌渲染要的整曲音频，从 Media3 播放缓存读出成临时文件交给 Rust。
 *
 * - 只读已提交的分片文件，不走 CacheDataSource、不碰缓存锁（startReadWrite）：既不会等播放器/预热
 *   正在写的区段，也不会自己占着锁让它们绕开缓存去网络重下。整曲已缓存时是纯本地拷贝，零流量。
 * - 缺的区段用 HTTP Range 直接下到临时文件，不写播放缓存（播放器与预热按自己的节奏缓存，
 *   前瞻分析的几十首也不会挤掉播放缓存里的歌）。
 * - 同一 cache key 并发获取共用一份文件，引用计数归零后再保留 [LINGER_MS]（特征→结构分析紧挨着
 *   各取一次），之后删除；进程重启后的残留在首次读取或“清除缓存”时扫掉。
 */
@UnstableApi
internal object MediaCacheAudioFiles {
    const val LEASE_SCHEME = "pipo-audio-lease"
    private const val DIR = "audio-analysis"
    private const val LINGER_MS = 20_000L
    private const val BUFFER_BYTES = 128 * 1024
    private val KNOWN_EXTENSIONS = setOf("mp3", "flac", "m4a", "mp4", "aac", "ogg", "opus", "wav")

    class Lease internal constructor(val file: File, private val onClose: () -> Unit) : Closeable {
        val analysisUri: String get() = Uri.Builder().scheme(LEASE_SCHEME).path(file.absolutePath).build().toString()
        private val closed = AtomicBoolean(false)
        override fun close() {
            if (closed.compareAndSet(false, true)) onClose()
        }
    }

    /** 临时文件名以 [id] 开头，清扫时据此判断文件是否还有人在用。 */
    private class Entry(val key: String) {
        val id: String = UUID.randomUUID().toString()
        var refs = 0
        var job: Deferred<File>? = null
        var linger: Job? = null
    }

    private val entries = HashMap<String, Entry>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var dirReady = false

    /**
     * [cacheKey] 须与播放该曲时的 key 一致（null = 播放也是按 url 缓存的）。
     * [timeoutMs] 内没读完返回 null（读取在没有其他等待者时随之取消）。
     */
    suspend fun acquire(context: Context, url: String, cacheKey: String?, timeoutMs: Long, cacheOnly: Boolean = false): Lease? {
        val app = context.applicationContext
        val key = cacheKey?.takeIf { it.isNotBlank() } ?: url
        val requestKey = if (cacheOnly) "cache-only:$key" else key
        val (entry, job) = synchronized(entries) {
            val entry = entries.getOrPut(requestKey) { Entry(requestKey) }
            entry.refs += 1
            entry.linger?.cancel()
            entry.linger = null
            val job = entry.job?.takeUnless { it.isCancelled }
                ?: scope.async { materialize(app, url, key, entry.id, cacheOnly) }.also { entry.job = it }
            entry to job
        }
        // 超时只包住等待本身：拿到文件之后才建租约，租约不会因超时竞态而丢失。
        val file = try {
            withTimeoutOrNull(timeoutMs) { job.await() }
        } catch (t: Throwable) {
            synchronized(entries) {
                // 读取失败的结果不复用，下一次获取重新读（调用方自己被取消时结果仍归共享者）。
                if (t !is CancellationException && entry.job === job) entry.job = null
            }
            release(entry)
            throw t
        }
        if (file == null) {
            release(entry)
            return null
        }
        return Lease(file) { release(entry) }
    }

    /** 只认本 owner 正在持有的私有租约文件，供离线处理直接传原生路径。 */
    suspend fun activeLeaseFile(context: Context, url: String): File? {
        val uri = Uri.parse(url)
        if (uri.scheme != LEASE_SCHEME) return null
        val file = uri.path?.let(::File)?.canonicalFile ?: return null
        if (file.parentFile != File(context.cacheDir, DIR).canonicalFile ||
            !file.isFile || !file.canRead() || file.length() <= 0L) return null
        val completed = synchronized(entries) {
            entries.values.filter { it.refs > 0 }.mapNotNull { entry ->
                entry.job?.takeIf { it.isCompleted && !it.isCancelled }
            }
        }
        for (job in completed) {
            val leased = try {
                job.await()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                continue
            }
            if (leased.canonicalFile == file) return file
        }
        return null
    }

    /** 设置页“清除缓存”：删掉没人在用的临时文件（含上次进程的残留）。 */
    fun clearIdle(context: Context): Boolean {
        synchronized(entries) {
            entries.values.filter { it.refs == 0 }.forEach {
                it.linger?.cancel()
                entries.remove(it.key)
            }
        }
        return sweep(File(context.cacheDir, DIR))
    }

    /** 进行中/待删除的临时文件总字节，计入设置页的缓存占用。 */
    fun residueBytes(context: Context): Long =
        File(context.cacheDir, DIR).listFiles()?.sumOf { it.length() } ?: 0L

    private fun release(entry: Entry) {
        synchronized(entries) {
            entry.refs -= 1
            if (entry.refs > 0) return
            val job = entry.job
            if (job == null || !job.isCompleted) {
                // 没人等了：中断还在进行的读取（materialize 会删掉半成品）。
                job?.cancel()
                if (entries[entry.key] === entry) entries.remove(entry.key)
                return
            }
            entry.linger = scope.launch {
                delay(LINGER_MS)
                synchronized(entries) {
                    if (entry.refs > 0 || entries[entry.key] !== entry) return@launch
                    entries.remove(entry.key)
                }
                runCatching { job.await() }.getOrNull()?.delete()
            }
        }
    }

    /**
     * 删除不属于在用条目的文件。先列目录再取在用 id：列目录之后才建的条目，它的文件不在这次列表里。
     */
    private fun sweep(dir: File): Boolean {
        val files = dir.listFiles() ?: return !dir.exists()
        val live = synchronized(entries) { entries.values.filter { it.refs > 0 }.mapTo(HashSet()) { it.id } }
        var cleared = true
        for (file in files) {
            if (file.name.substringBefore('.') !in live && !file.delete() && file.exists()) cleared = false
        }
        return cleared
    }

    private suspend fun materialize(context: Context, url: String, key: String, id: String, cacheOnly: Boolean): File {
        val dir = tempDir(context)
        val uri = Uri.parse(url)
        val cache = PipoMediaCache.get(context)
        val contentLength = ContentMetadata.getContentLength(cache.getContentMetadata(key))
        val spans = cache.getCachedSpans(key).filter { it.isCached }
        val upstream = DefaultDataSource.Factory(context, PipoMediaDataSources.httpFactory()).createDataSource()
        val startedAt = SystemClock.elapsedRealtime()
        val part = File(dir, "$id.part")
        var result: File? = null
        try {
            var position = 0L
            var fromCache = 0L
            var downloaded = 0L
            val buffer = ByteArray(BUFFER_BYTES)
            FileOutputStream(part).use { out ->
                while (contentLength < 0L || position < contentLength) {
                    currentCoroutineContext().ensureActive()
                    val span = spans.firstOrNull { position >= it.position && position < it.position + it.length }
                    if (span != null) {
                        val copied = copySpan(span, position, out, buffer)
                        if (copied > 0L) {
                            position += copied
                            fromCache += copied
                            continue
                        }
                    }
                    if (cacheOnly) throw IOException("audio cache is incomplete")
                    // 缺口（或分片文件刚被淘汰）：下到下一个分片起点；后面没有分片就下到结尾。
                    val holeEnd = spans.filter { it.position > position }.minOfOrNull { it.position }
                        ?: contentLength.takeIf { it >= 0L }
                    val length = holeEnd?.let { it - position } ?: C.LENGTH_UNSET.toLong()
                    val read = download(upstream, uri, position, length, out, buffer)
                    position += read
                    downloaded += read
                    if (holeEnd == null) break
                    if (read < length) throw IOException("short read for $key at $position")
                }
            }
            if (position <= 0L) throw IOException("empty audio for $key")
            val named = File(dir, "$id.${extensionOf(uri, part)}")
            if (!part.renameTo(named)) throw IOException("rename ${part.name}")
            result = named
            DiagnosticsLogStore.record(
                area = "playback",
                event = "media_cache_audio_read",
                fields = mapOf(
                    "cacheKey" to key,
                    "bytes" to position,
                    // fromCache == bytes 即整曲命中播放缓存、零流量。
                    "fromCache" to fromCache,
                    "downloaded" to downloaded,
                    "elapsedMs" to SystemClock.elapsedRealtime() - startedAt,
                ),
            )
            return named
        } finally {
            if (result == null) part.delete()
        }
    }

    /** 从已提交分片拷贝 [position] 起到分片末尾；分片文件已被淘汰删除时返回 0。 */
    private suspend fun copySpan(span: CacheSpan, position: Long, out: OutputStream, buffer: ByteArray): Long {
        val file = span.file ?: return 0L
        val raf = try {
            RandomAccessFile(file, "r")
        } catch (_: FileNotFoundException) {
            return 0L
        }
        var copied = 0L
        raf.use {
            it.seek(position - span.position)
            val end = span.length - (position - span.position)
            while (copied < end) {
                currentCoroutineContext().ensureActive()
                val read = it.read(buffer, 0, minOf(buffer.size.toLong(), end - copied).toInt())
                if (read < 0) break
                out.write(buffer, 0, read)
                copied += read
            }
        }
        return copied
    }

    private suspend fun download(
        upstream: DataSource,
        uri: Uri,
        position: Long,
        length: Long,
        out: OutputStream,
        buffer: ByteArray,
    ): Long {
        var total = 0L
        try {
            upstream.open(DataSpec.Builder().setUri(uri).setPosition(position).setLength(length).build())
            while (length == C.LENGTH_UNSET.toLong() || total < length) {
                currentCoroutineContext().ensureActive()
                val want = if (length == C.LENGTH_UNSET.toLong()) buffer.size else minOf(buffer.size.toLong(), length - total).toInt()
                val read = upstream.read(buffer, 0, want)
                if (read == C.RESULT_END_OF_INPUT) break
                out.write(buffer, 0, read)
                total += read
            }
        } finally {
            runCatching { upstream.close() }
        }
        return total
    }

    @Synchronized
    private fun tempDir(context: Context): File {
        val dir = File(context.cacheDir, DIR)
        dir.mkdirs()
        if (!dirReady) {
            // 上个进程的残留。
            sweep(dir)
            dirReady = true
        }
        return dir
    }

    /** Rust 解码按扩展名给探测提示：先看 URL，认不出再嗅文件头。 */
    private fun extensionOf(uri: Uri, file: File): String {
        uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase()
            ?.takeIf { it in KNOWN_EXTENSIONS }
            ?.let { return it }
        val head = ByteArray(12)
        val read = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
        if (read < 4) return "bin"
        fun ascii(from: Int, text: String) = read >= from + text.length &&
            text.indices.all { head[from + it] == text[it].code.toByte() }
        val b0 = head[0].toInt() and 0xFF
        val b1 = head[1].toInt() and 0xFF
        return when {
            ascii(0, "fLaC") -> "flac"
            ascii(4, "ftyp") -> "m4a"
            ascii(0, "OggS") -> "ogg"
            ascii(0, "RIFF") -> "wav"
            ascii(0, "ID3") -> "mp3"
            b0 == 0xFF && (b1 and 0xF6) == 0xF0 -> "aac"
            b0 == 0xFF && (b1 and 0xE0) == 0xE0 -> "mp3"
            else -> "bin"
        }
    }
}
