package app.pipo.nativeapp.playback

import java.util.concurrent.ConcurrentHashMap

/**
 * “这首歌没有某档位”的记忆：请求 dolby 被降档说明没有杜比版，请求 jymaster 被降档说明没有母带，
 * 一段时间内不再为它发这档请求，省掉每首歌一到两次直链请求（直链会过期，同一首歌会反复解析）。
 * 只在进程内有效，重启后重新学习；网络错误、超时不算“没有”。
 */
internal object StreamLevelMemory {
    private const val TTL_MS = 7L * 24L * 60L * 60L * 1000L
    private const val MAX_ENTRIES = 20_000

    private class Missing(val levels: MutableSet<String>, val updatedAtMs: Long)

    private val missing = ConcurrentHashMap<Long, Missing>()

    fun mayHave(neteaseId: Long, level: String): Boolean {
        val entry = missing[neteaseId] ?: return true
        if (System.currentTimeMillis() - entry.updatedAtMs > TTL_MS) {
            missing.remove(neteaseId, entry)
            return true
        }
        return level !in entry.levels
    }

    fun filter(neteaseId: Long?, levels: List<String>): List<String> =
        if (neteaseId == null) levels else levels.filter { mayHave(neteaseId, it) }

    /** 服务端有响应但给的不是这档（无此版本或无权限）时调用；只记 dolby / jymaster。 */
    fun recordMissing(neteaseId: Long, level: String) {
        if (level != PlaybackStreamLevels.DOLBY && level != PlaybackStreamLevels.MASTER) return
        if (missing.size >= MAX_ENTRIES) missing.clear()
        val now = System.currentTimeMillis()
        missing.compute(neteaseId) { _, old ->
            val levels = old?.levels ?: ConcurrentHashMap.newKeySet()
            levels.add(level)
            Missing(levels, now)
        }
    }
}
