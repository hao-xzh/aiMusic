package app.pipo.nativeapp.playback

import android.content.Context
import android.os.StatFs
import android.os.SystemClock
import android.os.storage.StorageManager
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.SimpleCache
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.agent.lifecycle.AgentStorageLifecycle
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 播放分片与本地 AI 成品共享一份容量、统计和淘汰顺序。
 * 本地文件保留可随机读取的格式，由制作端在确认工程引用和播放占用后回收。
 *
 * 容量两种档：固定上限，或“自动”（见 [computeAutoMaxBytes]），剩余空间变少时自动收缩。
 * 淘汰见 [ValueAwareCacheEvictor]。
 *
 * 锁顺序：本对象的锁 → SimpleCache 的锁。淘汰回调在 SimpleCache 锁内执行，
 * 所以它调用的 [effectiveMaxBytes] / [currentSignals] 绝不能拿本对象的锁。
 */
@UnstableApi
object PipoMediaCache {
    private const val PREFS = "pipo-media-cache"
    /** 旧版：用户容量对半分给 Media3 与 Rust 后，这里存的是一半。 */
    private const val KEY_LEGACY_MAX_BYTES = "max-bytes"
    private const val KEY_LIMIT_MODE = "limit-mode"
    private const val KEY_LIMIT_BYTES = "limit-bytes"
    private const val MODE_AUTO = "auto"
    private const val MODE_FIXED = "fixed"
    private const val MIN_MAX_BYTES = 64L * 1024L * 1024L
    private const val DEFAULT_FIXED_BYTES = 2L * 1024L * 1024L * 1024L
    private const val AUTO_CEILING_BYTES = 8L * 1024L * 1024L * 1024L
    private const val AUTO_FLOOR_BYTES = 256L * 1024L * 1024L
    private const val AUTO_RESERVE_MIN_BYTES = 2L * 1024L * 1024L * 1024L
    private const val AUTO_RESERVE_MAX_BYTES = 8L * 1024L * 1024L * 1024L
    private const val AUTO_RECOMPUTE_MS = 60_000L
    private const val SIGNALS_TTL_MS = 10L * 60L * 1000L
    private const val SIGNALS_INCOMPLETE_RETRY_MS = 30_000L

    @Volatile
    private var cache: SimpleCache? = null
    @Volatile
    private var evictor: ValueAwareCacheEvictor? = null
    @Volatile
    private var autoMaxBytes = 0L
    @Volatile
    private var autoComputedAtMs = 0L
    @Volatile
    private var valueSignals: CacheValueSignals? = null
    @Volatile
    private var signalsRefreshAfterMs = 0L
    private val signalsRefreshing = AtomicBoolean(false)
    private val combinedTrimScheduled = AtomicBoolean(false)
    @Volatile private var generatedSize = 0L
    @Volatile private var generatedCount = 0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun get(context: Context): SimpleCache {
        return cache ?: synchronized(this) {
            cache ?: run {
                val app = context.applicationContext
                migrateLegacyLimit(app)
                val evictor = ValueAwareCacheEvictor(
                    maxBytes = { used -> effectiveMaxBytes(app, used) },
                    signals = ::currentSignals,
                    generatedBytes = { generatedSize },
                    scheduleCombinedTrim = { requestGeneratedTrim(app) },
                )
                this.evictor = evictor
                SimpleCache(cacheDir(app), evictor, StandaloneDatabaseProvider(app))
                    .also { cache = it }
            }
        }
    }

    @Synchronized
    fun stats(context: Context): MediaCacheStats {
        // synchronized 跟 clear() 互斥:之前 stats 与 clear 并发时,countFiles 走 dir
        // 树枚举,期间 clear 把 SimpleCache 内部文件正在删 → 读到不一致计数。
        // SimpleCache 内部本身线程安全,但跨"cacheSpace + 文件 walk"两个独立调用
        // 不是原子,这里加锁是把"快照取一份"语义统一。
        val active = cache
        val totalBytes = (active?.cacheSpace ?: sumFiles(cacheDir(context))) + generatedSize
        return MediaCacheStats(
            totalBytes = totalBytes,
            // 已缓存的曲目数（一个 cache key 一首），不是分片文件数。
            count = (active?.keys?.size ?: 0) + generatedCount,
            maxBytes = effectiveMaxBytes(context, totalBytes),
            auto = isAuto(context),
        )
    }

    /** [maxBytes] = null 为自动档。立即生效：超出新上限的部分马上按价值淘汰。 */
    @android.annotation.SuppressLint("ApplySharedPref")
    fun setLimit(context: Context, maxBytes: Long?): Boolean {
        synchronized(this) {
            val persisted = prefs(context).edit().apply {
                if (maxBytes == null) {
                    putString(KEY_LIMIT_MODE, MODE_AUTO)
                } else {
                    putString(KEY_LIMIT_MODE, MODE_FIXED)
                    putLong(KEY_LIMIT_BYTES, maxBytes.coerceAtLeast(MIN_MAX_BYTES))
                }
            }.commit()
            autoComputedAtMs = 0L
            if (!persisted) return false
        }
        trim()
        return true
    }

    /**
     * 按当前上限与价值数据淘汰一次（在调用线程上删文件，别在主线程调）。
     * 自动档靠写入时的检查收缩；设置页打开、改上限、价值数据刷新时也会走这里。
     */
    fun trim() {
        val active = cache ?: return
        val evictor = evictor ?: return
        synchronized(active) { evictor.enforce(active) }
    }

    @Synchronized
    fun clear(context: Context): Boolean {
        val active = cache ?: return cacheDir(context).deleteRecursively()
        var cleared = true
        for (key in active.keys.toList()) {
            synchronized(active) {
                val files = active.getCachedSpans(key).mapNotNull { it.file }
                try {
                    active.removeResource(key)
                    if (files.any { it.exists() }) cleared = false
                } catch (_: Exception) {
                    cleared = false
                }
            }
        }
        return cleared
    }

    /** A producer owns the generated files. Still enforce the normal playback cache's own limit. */
    internal fun trimPlaybackOnly() {
        val active = cache ?: return
        synchronized(active) { evictor?.enforceCombined(active, emptyList()) }
    }

    internal fun requestGeneratedTrim(context: Context) {
        if (!combinedTrimScheduled.compareAndSet(false, true)) return
        scope.launch {
            try {
                AgentStorageLifecycle.manageAudio(context.applicationContext)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                DiagnosticsLogStore.record("audio_cache", "generated_trim_failed", mapOf("type" to error.javaClass.simpleName))
            } finally { combinedTrimScheduled.set(false) }
        }
    }

    @Synchronized
    internal fun updateGenerated(entries: List<GeneratedAudioEntry>) {
        generatedSize = entries.sumOf { it.bytes }
        generatedCount = entries.distinctBy { it.key }.size
    }

    internal fun selectForEviction(context: Context, entries: List<GeneratedAudioEntry>): Set<File> {
        updateGenerated(entries)
        val active = cache ?: if (entries.isEmpty()) return emptySet() else get(context)
        // Ensure SimpleCache initialization and its onCacheInitialized callback have finished.
        active.cacheSpace
        return synchronized(active) { evictor?.enforceCombined(active, entries).orEmpty() }
    }

    private fun isAuto(context: Context): Boolean =
        prefs(context).getString(KEY_LIMIT_MODE, MODE_AUTO) == MODE_AUTO

    /** 在 SimpleCache 锁内被调用：只读 prefs 与 volatile 字段。 */
    private fun effectiveMaxBytes(context: Context, usedBytes: Long): Long {
        val prefs = prefs(context)
        if (prefs.getString(KEY_LIMIT_MODE, MODE_AUTO) != MODE_AUTO) {
            return prefs.getLong(KEY_LIMIT_BYTES, DEFAULT_FIXED_BYTES).coerceAtLeast(MIN_MAX_BYTES)
        }
        val now = SystemClock.elapsedRealtime()
        val cached = autoMaxBytes
        if (cached > 0L && now - autoComputedAtMs < AUTO_RECOMPUTE_MS) return cached
        return computeAutoMaxBytes(context, usedBytes).also {
            autoMaxBytes = it
            autoComputedAtMs = now
        }
    }

    /**
     * 自动档 = 已用 + 剩余空间 − 预留，夹在 [AUTO_FLOOR_BYTES, AUTO_CEILING_BYTES]；预留取总容量 10%（2–8 GB），
     * 不把手机塞到低存储。淘汰只是把字节从“已用”挪到“剩余”，结果不变，所以不会越删上限越小；
     * 剩余空间越多上限越大（单调）。
     * 剩余已低于预留（存储吃紧）时再压到系统给本 App 的缓存配额以内（getCacheQuotaBytes，系统清理时先清
     * 超出配额的缓存；配额按 App 使用情况定，与本缓存大小无关，同样不会循环收缩）。
     * 剩余空间按 StatFs 的实际空闲算；不用 StorageManager.getAllocatableBytes —— 它把别的 App
     * 可被系统清掉的缓存也算成可用，按它扩容等于挤占别人的缓存。
     */
    private fun computeAutoMaxBytes(context: Context, usedBytes: Long): Long {
        val dir = context.cacheDir
        val stat = runCatching { StatFs(dir.path) }.getOrNull() ?: return AUTO_FLOOR_BYTES
        val free = stat.availableBytes
        val reserve = (stat.totalBytes / 10L).coerceIn(AUTO_RESERVE_MIN_BYTES, AUTO_RESERVE_MAX_BYTES)
        val cap = (usedBytes + free - reserve).coerceIn(AUTO_FLOOR_BYTES, AUTO_CEILING_BYTES)
        if (free >= reserve) return cap
        val quota = cacheQuotaBytes(context, dir)
        return if (quota > 0L) minOf(cap, quota.coerceAtLeast(AUTO_FLOOR_BYTES)) else cap
    }

    private fun cacheQuotaBytes(context: Context, dir: File): Long = runCatching {
        val storage = context.getSystemService(StorageManager::class.java)
        storage.getCacheQuotaBytes(storage.getUuidForPath(dir))
    }.getOrDefault(0L)

    /** 在 SimpleCache 锁内被调用：过期只异步刷新，本次先用旧快照（可能为 null）。 */
    private fun currentSignals(): CacheValueSignals? {
        if (SystemClock.elapsedRealtime() >= signalsRefreshAfterMs) requestSignalsRefresh()
        return valueSignals
    }

    private fun requestSignalsRefresh() {
        if (!signalsRefreshing.compareAndSet(false, true)) return
        scope.launch {
            try {
                val favorites = PipoGraph.repository.favoriteSongs.value
                // 已登录但喜欢列表还没加载：先别按价值淘汰（会误删喜欢的歌），稍后重试。
                val likedKnown = favorites.userId == null || favorites.songIds != null
                val likedSources = HashSet<String>()
                buildSet {
                    favorites.songIds?.let(::addAll)
                    addAll(favorites.changedSongs.keys)
                    addAll(favorites.pendingSongs.keys)
                }.filter { favorites.isLiked(it) == true }.mapTo(likedSources) { "netease:$it" }
                // 其它平台（QQ 音乐“我喜欢的音乐”）的喜欢来自统一资料库里已加载的“喜欢”歌单。
                runCatching {
                    PipoGraph.music.library.state.value.playlists
                        .filter { playlist -> playlist.bindings.any { it.isFavorites } }
                        .flatMap { it.tracks }
                        .forEach { track ->
                            track.neteaseId?.let { likedSources += "netease:$it" }
                            track.musicSource?.key?.let { likedSources += it }
                        }
                }
                val events = runCatching { PipoGraph.behaviorLog.readAll() }.getOrDefault(emptyList())
                valueSignals = if (likedKnown) CacheValueSignals.from(likedSources, events) else null
                signalsRefreshAfterMs = SystemClock.elapsedRealtime() +
                    if (likedKnown) SIGNALS_TTL_MS else SIGNALS_INCOMPLETE_RETRY_MS
                if (likedKnown) trim()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                signalsRefreshAfterMs = SystemClock.elapsedRealtime() + SIGNALS_INCOMPLETE_RETRY_MS
                DiagnosticsLogStore.record(
                    area = "playback",
                    event = "media_cache_signals_failed",
                    fields = mapOf("errorType" to e::class.java.simpleName, "message" to e.message),
                )
            } finally {
                signalsRefreshing.set(false)
            }
        }
    }

    /**
     * 旧版把用户选的容量对半分给两份缓存，这里存的是一半：明确选过的还原成原值、仍按固定档；
     * 从没选过的（旧默认两边各 2 GB）改用自动档。
     */
    private fun migrateLegacyLimit(context: Context) {
        val prefs = prefs(context)
        if (prefs.contains(KEY_LIMIT_MODE)) return
        val editor = prefs.edit()
        if (prefs.contains(KEY_LEGACY_MAX_BYTES)) {
            val half = prefs.getLong(KEY_LEGACY_MAX_BYTES, DEFAULT_FIXED_BYTES / 2L)
            editor.putString(KEY_LIMIT_MODE, MODE_FIXED)
                .putLong(KEY_LIMIT_BYTES, (half * 2L).coerceAtLeast(MIN_MAX_BYTES))
        } else {
            editor.putString(KEY_LIMIT_MODE, MODE_AUTO)
        }
        editor.remove(KEY_LEGACY_MAX_BYTES).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun cacheDir(context: Context): File = File(context.cacheDir, "media3-audio")

    private fun sumFiles(dir: File): Long {
        if (!dir.exists()) return 0L
        return dir.walkTopDown()
            .filter { it.isFile }
            .fold(0L) { acc, file -> acc + file.length() }
    }
}

data class MediaCacheStats(
    val totalBytes: Long,
    val count: Int,
    val maxBytes: Long,
    val auto: Boolean,
)
