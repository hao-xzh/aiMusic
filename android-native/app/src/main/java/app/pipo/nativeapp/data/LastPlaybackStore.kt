package app.pipo.nativeapp.data

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/**
 * 持久化最后一次播放的快照。镜像 src/lib/player-state.tsx 里
 * LAST_TRACK_KEY / LAST_POSITION_KEY / LAST_QUEUE_KEY 的语义。
 *
 *   - 杀掉冷启动黑屏 + 跳到 playlist[0] 的尴尬
 *   - 节流 ~3s 写一次磁盘，避免每个进度 tick 都 sync
 *   - load() 同步返回，PlayerViewModel.init 直接用做初始 state
 */
class LastPlaybackStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    /** 200 首 queue 的 JSON 序列化能到 ~10ms，不能跑在主线程 */
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** AtomicLong + CAS:saveThrottled 在 player tick 上跑,主线程 + IO 完成回调可能并发。
     *  之前裸 `var` 会让两个线程同时通过 `now - lastSavedAtMs < THROTTLE` 判断,都赋值同一个 now,
     *  都 launch 写盘 → 浪费一次 IO。CAS 保证只有"第一个抢到节流窗口的"会写。 */
    private val lastSavedAtMs = AtomicLong(0L)
    // A restored mixed queue can update its position before its next structure change.
    private var activeMixedRevision = prefs.getLong(MIXED_REVISION_KEY, 0L)
    private val writeRevision = AtomicLong(activeMixedRevision)
    private val writeLock = Any()
    private var metadataLoaded = false
    private var continuationJson: String? = null
    private var playbackMode: String? = null
    private var latestSnapshot: Snapshot? = null
    private val retiredTrackIds = mutableSetOf<String>()

    data class MixedState(
        val originals: Map<Int, NativeTrack>,
        val automatic: Set<Int>,
        val requested: Set<Int>,
        val removed: Set<String>,
    )

    data class Snapshot(
        val queue: List<NativeTrack>,
        val currentIndex: Int,
        val positionMs: Long,
        val currentTrackId: String? = queue.getOrNull(currentIndex)?.id,
        val mixed: MixedState? = null,
    )

    @Synchronized
    private fun loadMetadata() {
        if (metadataLoaded) return
        val saved = runCatching { JSONObject(prefs.getString(KEY, "{}").orEmpty()) }.getOrNull()
        continuationJson = saved?.opt("continuation")?.takeUnless { it == JSONObject.NULL }?.toString()
        playbackMode = saved?.optString("playbackMode")?.takeIf { it.isNotBlank() }
        metadataLoaded = true
    }

    @Synchronized
    fun continuationSnapshot(): AiQueueContinuationSnapshot? {
        loadMetadata()
        return continuationJson?.let { raw ->
            runCatching { AiQueueContinuationSnapshot.fromJson(JSONObject(raw)) }.getOrNull()
        }
    }

    /** A damaged scoped request must not silently become unrestricted recommendations. */
    @Synchronized
    fun hasContinuation(): Boolean {
        loadMetadata()
        return continuationJson != null
    }

    fun restoreContinuation(
        repository: PipoRepository, currentTrack: NativeTrack?, queue: List<NativeTrack>,
    ): ContinuousQueueSource? {
        if (!hasContinuation()) return null
        continuationSnapshot()?.let { return it.restoreSource(repository, currentTrack, queue) }
        return object : ContinuousQueueSource {
            override suspend fun fetchMore(excludeIds: Set<Long>): List<NativeTrack> =
                error("原来的选歌条件暂时无法恢复，请重新选择播放列表")
            override fun permitsDefaultFallback() = false
            override fun startsAutomatically() = false
            override fun acceptsResolved(track: NativeTrack) = false
        }
    }

    @Synchronized
    fun savedPlaybackMode(): String? {
        loadMetadata()
        return playbackMode
    }

    /** Called only when a new main queue takes ownership; insertions keep its scope. */
    @Synchronized
    fun setContinuation(snapshot: AiQueueContinuationSnapshot?) {
        loadMetadata()
        continuationJson = snapshot?.toJson()?.toString()
    }

    @Synchronized
    fun setPlaybackMode(mode: String) {
        loadMetadata()
        playbackMode = mode
    }

    @Synchronized
    private fun metadata(): Pair<String?, String?> {
        loadMetadata()
        return continuationJson to playbackMode
    }

    fun load(): Snapshot? {
        return try {
            val (raw, mixedRevision, mixedPosition) = synchronized(writeLock) {
                val raw = prefs.getString(KEY, null) ?: return null
                Triple(raw, prefs.getLong(MIXED_REVISION_KEY, 0L), prefs.getLong(MIXED_POSITION_KEY, -1L))
            }
            val obj = JSONObject(raw)
            val arr = obj.optJSONArray("queue") ?: return null
            val mixed = if (obj.has("mixed")) obj.getJSONObject("mixed") else null
            val queue = mutableListOf<NativeTrack>()
            val originalIndices = mutableListOf<Int>()
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                val track = if (mixed == null) decodeTrack(t) else NativeTrackJson.decode(t)
                queue.add(track ?: continue)
                originalIndices.add(i)
            }
            if (queue.isEmpty()) return null
            val savedPosition = obj.optLong("positionMs", 0L).coerceAtLeast(0L)
            if (mixed != null) {
                // Mixed metadata addresses queue slots, including repeated track IDs.
                val index = obj.opt("currentIndex") as? Int ?: return null
                val trackId = obj.opt("currentTrackId") as? String ?: return null
                if (queue.size != arr.length() || queue.getOrNull(index)?.id != trackId) return null
                val position = mixedPosition.takeIf {
                    it >= 0L && mixedRevision > 0L && mixedRevision == obj.optLong("mixedRevision")
                } ?: savedPosition
                return Snapshot(queue, index, position, mixed = decodeMixed(mixed, queue.size))
            }
            val originalIndex = obj.optInt("currentIndex", 0).coerceIn(0, arr.length() - 1)
            val trackId = obj.optString("currentTrackId").takeIf { it.isNotBlank() }
                ?: arr.optJSONObject(originalIndex)?.optString("id")?.takeIf { it.isNotBlank() }
            val exactIndex = originalIndices.indexOf(originalIndex)
            val matchingIndex = exactIndex.takeIf { it >= 0 && queue[it].id == trackId }
                ?: queue.indexOfFirst { it.id == trackId }
            val idx = matchingIndex.takeIf { it >= 0 }
                ?: originalIndices.indexOfFirst { it >= originalIndex }.takeIf { it >= 0 }
                ?: return null
            val pos = if (matchingIndex >= 0) savedPosition else 0L
            Snapshot(queue = queue, currentIndex = idx, positionMs = pos)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 节流 ≥ THROTTLE_MS 落盘一次，且 JSON 构建 + prefs 写都丢到 IO 调度器。
     * 调用方（syncFrom）在每个 player tick 都可以 fire-and-forget。
     */
    fun saveThrottled(queue: List<NativeTrack>, currentIndex: Int, positionMs: Long) {
        val now = System.currentTimeMillis()
        val prev = lastSavedAtMs.get()
        if (now - prev < THROTTLE_MS) return
        // CAS:只有第一个跨越节流窗口的调用会通过;其它在窗口期内的并发调用全 skip
        if (!lastSavedAtMs.compareAndSet(prev, now)) return
        // 主线程只做一次窗口浅拷贝：长歌单保留当前曲附近，而不是永远截前 200 首。
        val (snap, snapIndex) = snapshotWindow(queue, currentIndex)
        enqueueSnapshot(Snapshot(snap, snapIndex, if (snap.isEmpty()) 0L else positionMs.coerceAtLeast(0L)))
    }

    /** 强制落盘（用户主动切歌 / 应用进入后台时调）—— 同样异步，不阻塞调用方 */
    fun save(queue: List<NativeTrack>, currentIndex: Int, positionMs: Long) {
        if (queue.isEmpty()) return
        val (snap, snapIndex) = snapshotWindow(queue, currentIndex)
        enqueueSnapshot(Snapshot(snap, snapIndex, positionMs.coerceAtLeast(0L)))
    }

    /** The caller supplies a stable, complete logical queue and its current slot. */
    @Synchronized
    fun saveMixed(
        queue: List<NativeTrack>,
        currentIndex: Int,
        positionMs: Long,
        mixed: MixedState,
        mode: String,
        continuation: AiQueueContinuationSnapshot?,
    ) {
        if (currentIndex !in queue.indices) return
        metadataLoaded = true
        continuationJson = continuation?.toJson()?.toString()
        playbackMode = mode
        enqueueSnapshot(Snapshot(queue, currentIndex, positionMs.coerceAtLeast(0L), mixed = mixed))
    }

    @Synchronized
    fun updateMixedPosition(positionMs: Long) {
        val revision = activeMixedRevision
        if (revision == 0L || revision != writeRevision.get()) return
        val position = positionMs.coerceAtLeast(0L)
        latestSnapshot?.let { snapshot ->
            if (snapshot.positionMs == position) return
            latestSnapshot = snapshot.copy(positionMs = position)
        }
        synchronized(writeLock) {
            // A pending structure write will include the latest position when it publishes.
            if (prefs.getLong(MIXED_REVISION_KEY, 0L) != revision) return
            if (prefs.getLong(MIXED_POSITION_KEY, -1L) != position) {
                prefs.edit().putLong(MIXED_POSITION_KEY, position).apply()
            }
        }
    }

    @Synchronized
    private fun enqueueSnapshot(snapshot: Snapshot) {
        val updated = withoutRetiredTracks(snapshot)
        latestSnapshot = updated
        val metadata = metadata()
        val revision = writeRevision.incrementAndGet()
        activeMixedRevision = if (updated.mixed != null && !snapshot.isRetired(snapshot.currentIndex)) revision else 0L
        ioScope.launch { writeSnapshot(updated, metadata, revision) }
    }

    /** Called on IO after the live timeline has retired this owned, expired audio. */
    @Synchronized
    fun pruneExpiredTracks(persistMetadata: Boolean = false, matches: (NativeTrack) -> Boolean): Int = synchronized(writeLock) {
        val snapshot = latestSnapshot ?: load() ?: if (persistMetadata) Snapshot(emptyList(), 0, 0L) else return@synchronized 0
        val removed = snapshot.queue.filter(matches) + snapshot.mixed?.originals?.values.orEmpty().filter(matches)
        if (removed.isEmpty() && !persistMetadata) return@synchronized 0
        retiredTrackIds.addAll(removed.map { it.id })
        val tracksCurrentSlot = activeMixedRevision != 0L && !snapshot.isRetired(snapshot.currentIndex)
        val revision = writeRevision.incrementAndGet() // An older queued IO write cannot resurrect retired entries.
        val updated = withoutRetiredTracks(snapshot)
        latestSnapshot = updated
        activeMixedRevision = if (updated.mixed != null && tracksCurrentSlot) revision else 0L
        val raw = encodeSnapshot(updated, metadata(), revision)
        check(snapshotEditor(raw, updated, revision).commit()) { "Playback retirement could not be persisted" }
        if (snapshot.mixed == null) removed.size else snapshot.queue.size - updated.queue.size
    }

    private fun Snapshot.isRetired(index: Int): Boolean {
        val displayed = queue.getOrNull(index) ?: return false
        val original = mixed?.originals?.get(index)
        return displayed.id in retiredTrackIds || (original != null && original.id in retiredTrackIds)
    }

    private fun withoutRetiredTracks(snapshot: Snapshot): Snapshot {
        if (retiredTrackIds.isEmpty()) return snapshot
        val kept = snapshot.queue.withIndex().filterNot { snapshot.isRetired(it.index) }
        if (kept.size == snapshot.queue.size) return snapshot
        val index = kept.indexOfFirst { it.index >= snapshot.currentIndex }
            .let { if (it < 0) (kept.size - 1).coerceAtLeast(0) else it }
        val position = if (kept.getOrNull(index)?.index == snapshot.currentIndex) snapshot.positionMs else 0L
        val mixed = snapshot.mixed?.takeIf { kept.isNotEmpty() }?.let { previous ->
            val originals = mutableMapOf<Int, NativeTrack>()
            val automatic = mutableSetOf<Int>()
            val requested = mutableSetOf<Int>()
            kept.forEachIndexed { newIndex, (oldIndex, _) ->
                previous.originals[oldIndex]?.let { originals[newIndex] = it }
                if (oldIndex in previous.automatic) automatic.add(newIndex)
                if (oldIndex in previous.requested) requested.add(newIndex)
            }
            MixedState(originals, automatic, requested, previous.removed)
        }
        return Snapshot(kept.map { it.value }, index, position, mixed = mixed)
    }

    private fun writeSnapshot(
        snapshot: Snapshot, metadata: Pair<String?, String?>, revision: Long,
    ) {
        val raw = encodeSnapshot(snapshot, metadata, revision)
        synchronized(this) {
            synchronized(writeLock) {
                if (writeRevision.get() != revision) return
                snapshotEditor(raw, latestSnapshot ?: snapshot, revision).apply()
            }
        }
    }

    private fun encodeSnapshot(snapshot: Snapshot, metadata: Pair<String?, String?>, revision: Long): String {
        val mixed = snapshot.mixed
        val arr = JSONArray()
        snapshot.queue.forEach { arr.put(if (mixed == null) encodeTrack(it) else NativeTrackJson.encode(it)) }
        val obj = JSONObject()
            .put("queue", arr)
            .put("currentIndex", snapshot.currentIndex)
            .put("currentTrackId", snapshot.currentTrackId)
            .put("positionMs", snapshot.positionMs)
            .put("savedAtMs", System.currentTimeMillis())
        mixed?.let { obj.put("mixed", encodeMixed(it)).put("mixedRevision", revision) }
        metadata.first?.let { obj.put("continuation", it) }
        metadata.second?.let { obj.put("playbackMode", it) }
        return obj.toString()
    }

    private fun snapshotEditor(raw: String, snapshot: Snapshot, revision: Long) = prefs.edit().putString(KEY, raw).apply {
        if (snapshot.mixed == null) {
            remove(MIXED_REVISION_KEY).remove(MIXED_POSITION_KEY)
        } else {
            putLong(MIXED_REVISION_KEY, revision).putLong(MIXED_POSITION_KEY, snapshot.positionMs)
        }
    }

    private fun encodeMixed(mixed: MixedState): JSONObject {
        val originals = JSONObject()
        mixed.originals.forEach { (index, track) -> originals.put(index.toString(), NativeTrackJson.encode(track)) }
        return JSONObject()
            .put("originals", originals)
            .put("automatic", JSONArray(mixed.automatic))
            .put("requested", JSONArray(mixed.requested))
            .put("removed", JSONArray(mixed.removed))
    }

    private fun decodeMixed(obj: JSONObject, queueSize: Int): MixedState {
        val originals = obj.getJSONObject("originals")
        val removed = obj.getJSONArray("removed")
        return MixedState(
            originals = buildMap {
                for (key in originals.keys()) {
                    val index = key.toInt()
                    require(index in 0 until queueSize)
                    put(index, requireNotNull(NativeTrackJson.decode(originals.getJSONObject(key))))
                }
            },
            automatic = obj.getJSONArray("automatic").decodeIndices(queueSize),
            requested = obj.getJSONArray("requested").decodeIndices(queueSize),
            removed = buildSet {
                for (i in 0 until removed.length()) add(removed.get(i) as String)
            },
        )
    }

    private fun JSONArray.decodeIndices(queueSize: Int): Set<Int> = buildSet {
        for (i in 0 until length()) {
            val index = get(i) as Int
            require(index in 0 until queueSize)
            add(index)
        }
    }

    private fun snapshotWindow(queue: List<NativeTrack>, currentIndex: Int): Pair<List<NativeTrack>, Int> {
        if (queue.isEmpty()) return emptyList<NativeTrack>() to 0
        val safeIndex = currentIndex.coerceIn(0, queue.size - 1)
        if (queue.size <= MAX_QUEUE) return queue.toList() to safeIndex
        val start = (safeIndex - MAX_QUEUE / 2).coerceIn(0, queue.size - MAX_QUEUE)
        val snap = queue.subList(start, start + MAX_QUEUE).toList()
        return snap to (safeIndex - start)
    }

    @Synchronized
    fun clear() {
        latestSnapshot = null
        activeMixedRevision = 0L
        continuationJson = null
        playbackMode = null
        metadataLoaded = true
        synchronized(writeLock) {
            writeRevision.incrementAndGet()
            prefs.edit().remove(KEY).remove(MIXED_REVISION_KEY).remove(MIXED_POSITION_KEY).apply()
        }
    }

    // Online signatures expire; immutable local Mixtape paths must survive process restart.
    private fun encodeTrack(t: NativeTrack): JSONObject = NativeTrackJson.encode(t,
        includeStreamUrl = t.id.startsWith("studio-mixtape:") && t.streamUrl.startsWith("file:"))

    private fun decodeTrack(o: JSONObject): NativeTrack? = NativeTrackJson.decode(o,
        includeStreamUrl = o.optString("id").startsWith("studio-mixtape:"))

    companion object {
        private const val PREFS_NAME = "claudio_last_playback"
        private const val KEY = "v1"
        private const val MIXED_REVISION_KEY = "mixed_revision"
        private const val MIXED_POSITION_KEY = "mixed_position_ms"
        private const val THROTTLE_MS = 3000L
        private const val MAX_QUEUE = 200
    }
}
