package app.pipo.nativeapp.data.dj

import app.pipo.nativeapp.data.PipoLyricLine
import app.pipo.nativeapp.data.PipoLyricRole

/**
 * 每首歌“在全曲重复出现的歌词行”的时间区间（源坐标毫秒），给 DJ 片段编排判断哪段像副歌。
 * 与 TrackStructureStore 的人声区间同时写入（同一份歌词），进程内有界缓存。
 */
object DjLyricRepeats {
    private val lock = Any()
    private val repeats = LinkedHashMap<String, List<Pair<Long, Long>>>(64, 0.75f, true)

    fun get(trackId: String): List<Pair<Long, Long>>? = synchronized(lock) { repeats[trackId] }

    fun put(trackId: String, lines: List<PipoLyricLine>) {
        val sung = lines.filter { it.role == PipoLyricRole.Primary && it.text.isNotBlank() }
        val keyed = sung.map { normalize(it.text) to it }
        val counts = keyed.groupingBy { it.first }.eachCount()
        val spans = keyed
            .filter { (key, _) -> key.length >= MIN_KEY_LENGTH && (counts[key] ?: 0) >= 2 }
            .map { (_, line) -> line.startMs to endOf(line) }
            .filter { it.second > it.first }
        synchronized(lock) {
            repeats[trackId] = spans
            while (repeats.size > MAX_TRACKS) repeats.remove(repeats.keys.first())
        }
    }

    private fun normalize(text: String): String =
        text.lowercase().filter { it.isLetterOrDigit() }

    private fun endOf(line: PipoLyricLine): Long {
        if (line.chars.isNotEmpty()) return line.chars.maxOf { it.startMs + it.durationMs }
        val duration = if (line.durationMs > 0L) line.durationMs.coerceAtMost(MAX_LINE_MS) else DEFAULT_LINE_MS
        return line.startMs + duration
    }

    private const val MIN_KEY_LENGTH = 4
    private const val MAX_LINE_MS = 8_000L
    private const val DEFAULT_LINE_MS = 3_000L
    private const val MAX_TRACKS = 64
}
