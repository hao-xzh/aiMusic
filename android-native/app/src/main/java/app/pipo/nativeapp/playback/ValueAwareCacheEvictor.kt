package app.pipo.nativeapp.playback

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import app.pipo.nativeapp.data.BehaviorEvent
import app.pipo.nativeapp.data.BehaviorType
import java.io.File

/** A seekable local delivery or a set of mix stems. Ownership stays with the producing store. */
internal data class GeneratedAudioEntry(
    val file: File, val key: String, val bytes: Long, val lastTouchMs: Long,
)

/**
 * 按价值淘汰的播放缓存（参考 Apple Music PlayCache：高/低水位 + 访问时间）。
 *
 * - 滞回：总量超过高水位（= 容量上限）才淘汰，一次删到低水位（上限的 [LOW_WATERMARK_PERCENT]%），
 *   不会每写一个分片就删一次。
 * - 整首删除：同一 cache key 的分片一起删，不在歌曲中间留洞。
 * - 顺序：价值低的先删（反复跳过 < 只播过一次/未知 < 听过两次 < 常听 < 喜欢），同档按最近访问从旧到新。
 *   同一首歌已有更高档位副本（升到超清母带 / 杜比后留下的无损）的旧副本比所有价值档都先删。
 * - 保护：正在写入的 key 与 [RECENT_PROTECT_MS] 内访问过的 key（当前曲、预热的下一首）先不动；
 *   删完其它仍超上限时才按访问时间删它们，且只删回上限。
 *
 * 所有回调都在 SimpleCache 的锁内执行（SimpleCache 的方法都 synchronized 在实例上），内部状态不另加锁；
 * 外部触发淘汰须先 `synchronized(cache)` 再调 [enforce]。[maxBytes] / [signals] 在锁内被调用，
 * 不能阻塞，也不能去拿别的锁。
 */
@UnstableApi
internal class ValueAwareCacheEvictor(
    private val maxBytes: (usedBytes: Long) -> Long,
    private val signals: () -> CacheValueSignals?,
    private val generatedBytes: () -> Long = { 0L },
    private val scheduleCombinedTrim: () -> Unit = {},
) : CacheEvictor {
    private val spansByKey = HashMap<String, MutableSet<CacheSpan>>()
    private var currentSize = 0L
    private var initialized = false
    private var cacheRef: Cache? = null

    override fun requiresCacheSpanTouches(): Boolean = true

    override fun onCacheInitialized() {
        // 启动加载已有分片期间不淘汰：只看到一部分 key 时会删错（低价值的还没加载进来）。
        initialized = true
        cacheRef?.let { evict(it, requiredSpace = 0L, writingKey = null) }
    }

    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
        cacheRef = cache
        if (initialized && length != C.LENGTH_UNSET.toLong()) evict(cache, length, key)
    }

    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        cacheRef = cache
        spansByKey.getOrPut(span.key) { HashSet() }.add(span)
        currentSize += span.length
        if (initialized) evict(cache, requiredSpace = 0L, writingKey = span.key)
    }

    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        val spans = spansByKey[span.key] ?: return
        if (spans.remove(span)) {
            currentSize -= span.length
            if (spans.isEmpty()) spansByKey.remove(span.key)
        }
    }

    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        onSpanRemoved(cache, oldSpan)
        spansByKey.getOrPut(newSpan.key) { HashSet() }.add(newSpan)
        currentSize += newSpan.length
    }

    /** 上限变小、剩余空间变少或价值数据刚加载完时调用；调用方须持有 `synchronized(cache)`。 */
    fun enforce(cache: Cache) {
        if (initialized) evict(cache, requiredSpace = 0L, writingKey = null)
    }

    /** Called with a verified inventory. The owner retires selected files after releasing the cache lock. */
    fun enforceCombined(cache: Cache, files: List<GeneratedAudioEntry>): Set<File> =
        evict(cache, requiredSpace = 0L, writingKey = null, files = files)

    private fun evict(cache: Cache, requiredSpace: Long, writingKey: String?,
                      files: List<GeneratedAudioEntry>? = null): Set<File> {
        val localBytes = files?.sumOf { it.bytes } ?: generatedBytes()
        val used = currentSize + localBytes
        val high = maxBytes(used)
        if (used + requiredSpace <= high) return emptySet()
        if (files == null && localBytes > 0L) {
            // No filesystem traversal, controller access or workbench locks inside SimpleCache callbacks.
            scheduleCombinedTrim()
            return emptySet()
        }
        val signals = signals()
        // 价值数据还没就绪（进程刚启动、喜欢列表未加载）：先容许略超上限，就绪后会立刻 enforce；
        // 超太多才退化为按访问时间删回上限，不按价值删，免得误删喜欢的歌。
        if (signals == null && used + requiredSpace <= high + high / 10) return emptySet()

        val now = System.currentTimeMillis()
        // 同一首歌各档位副本里最高的那档：比它低的副本已被取代，不看价值直接排最前。
        val bestRankBySource = HashMap<String, Int>()
        for (key in spansByKey.keys) {
            val source = CacheValueSignals.sourceKeyOf(key) ?: continue
            val rank = PlaybackStreamLevels.rank(key)
            if (rank > (bestRankBySource[source] ?: Int.MIN_VALUE)) bestRankBySource[source] = rank
        }
        val candidates = spansByKey.mapNotNull { (key, spans) ->
            if (key == writingKey || spans.isEmpty()) return@mapNotNull null
            val source = CacheValueSignals.sourceKeyOf(key)
            val superseded = source != null && PlaybackStreamLevels.rank(key) < (bestRankBySource[source] ?: 0)
            Candidate(
                spans = spans.toList(),
                lastTouchMs = spans.maxOf { it.lastTouchTimestamp },
                tier = if (superseded) TIER_SUPERSEDED else signals?.tierOf(key) ?: CacheValueSignals.TIER_ONCE,
            )
        } + files.orEmpty().map { entry ->
            Candidate(emptyList(), maxOf(entry.lastTouchMs, signals?.lastPlay(entry.key) ?: 0L),
                signals?.tierOf(entry.key) ?: CacheValueSignals.TIER_ONCE, entry)
        }
        val (recent, settled) = candidates.partition { now - it.lastTouchMs < RECENT_PROTECT_MS }
        val low = if (signals == null) high else high / 100L * LOW_WATERMARK_PERCENT
        val selected = linkedSetOf<File>()
        var remaining = localBytes
        fun removeUntil(ordered: List<Candidate>, targetBytes: Long) {
            for (candidate in ordered) {
                if (currentSize + remaining <= targetBytes) return
                val entry = candidate.generated
                if (entry != null) {
                    selected.add(entry.file)
                    remaining -= entry.bytes
                } else candidate.spans.forEach { cache.removeSpan(it) }
            }
        }
        removeUntil(settled.sortedWith(compareBy<Candidate>({ it.tier }, { it.lastTouchMs })), low - requiredSpace)
        if (currentSize + remaining + requiredSpace > high)
            removeUntil(recent.sortedBy { it.lastTouchMs }, high - requiredSpace)
        return selected
    }

    private class Candidate(val spans: List<CacheSpan>, val lastTouchMs: Long, val tier: Int,
                            val generated: GeneratedAudioEntry? = null)

    private companion object {
        /** 被同一首歌更高档位副本取代的旧副本：排在所有价值档之前。 */
        const val TIER_SUPERSEDED = -2
        const val LOW_WATERMARK_PERCENT = 85L
        /** 当前曲、刚预热的下一首都在这个窗口内，先不按价值淘汰（分析读分片不更新访问时间）。 */
        const val RECENT_PROTECT_MS = 30L * 60L * 1000L
    }
}

/**
 * 淘汰用的价值快照：喜欢的歌 + 听歌行为日志按“平台:曲目 id”汇总。
 * cache key 形如 `netease:<id>:<音质>:...`、`qq:<mid>:<前缀>:...`，前两段即曲目身份；
 * 无版本化 key（直接用 URL）的条目识别不了，按只播过一次处理。
 */
internal class CacheValueSignals(
    private val likedSources: Set<String>,
    private val listens: Map<String, Listens>,
) {
    class Listens(val starts: Int, val fullListens: Int, val skips: Int, val lastPlayMs: Long = 0L)

    fun lastPlay(key: String): Long = sourceKeyOf(key)?.let { listens[it]?.lastPlayMs } ?: 0L

    fun tierOf(cacheKey: String): Int {
        val source = sourceKeyOf(cacheKey) ?: return TIER_ONCE
        if (source in likedSources) return TIER_LIKED
        val stats = listens[source] ?: return TIER_ONCE
        return when {
            stats.fullListens >= 3 -> TIER_FREQUENT
            stats.fullListens >= 2 || stats.starts >= 3 -> TIER_REPEAT
            stats.skips >= 2 && stats.fullListens == 0 -> TIER_SKIPPED
            else -> TIER_ONCE
        }
    }

    companion object {
        const val TIER_SKIPPED = -1
        const val TIER_ONCE = 0
        const val TIER_REPEAT = 1
        const val TIER_FREQUENT = 2
        const val TIER_LIKED = 3

        private val SOURCE_KEY = Regex("^([a-z][a-z0-9_-]*):([^:/]+):")

        fun sourceKeyOf(cacheKey: String): String? =
            SOURCE_KEY.find(cacheKey)?.let { "${it.groupValues[1]}:${it.groupValues[2]}" }

        /** [likedSources] 形如 `netease:<id>` / `qq:<mid>`。 */
        fun from(likedSources: Set<String>, events: List<BehaviorEvent>): CacheValueSignals {
            val starts = HashMap<String, Int>()
            val full = HashMap<String, Int>()
            val skips = HashMap<String, Int>()
            val lastPlay = HashMap<String, Long>()
            for (event in events) {
                // 网易云曲目的 cache key 用网易云 id；其它平台的 track.id 本身就是“平台:mid”。
                val source = event.neteaseId?.let { "netease:$it" }
                    ?: event.trackId.takeIf { it.contains(':') }?.substringBefore(":chapter:")
                    ?: continue
                if (source.startsWith("studio-mixtape:")) lastPlay[source] = maxOf(lastPlay[source] ?: 0L, event.tsMs)
                val bucket = when (event.type) {
                    BehaviorType.PlayStarted -> starts
                    BehaviorType.Completed, BehaviorType.ManualCut -> full
                    BehaviorType.Skipped -> skips
                }
                bucket[source] = (bucket[source] ?: 0) + 1
            }
            val listens = (starts.keys + full.keys + skips.keys).associateWith { source ->
                Listens(starts[source] ?: 0, full[source] ?: 0, skips[source] ?: 0, lastPlay[source] ?: 0L)
            }
            return CacheValueSignals(likedSources, listens)
        }
    }
}
