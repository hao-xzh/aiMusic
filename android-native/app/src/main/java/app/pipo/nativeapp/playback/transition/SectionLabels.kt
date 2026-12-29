package app.pipo.nativeapp.playback.transition

import app.pipo.nativeapp.data.LyricVocalMap
import app.pipo.nativeapp.data.TrackStructure
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * 段落标签（DJ 片段编排用）：找出“像副歌”的段落。
 *
 * 只用稳的信号：有歌词文本时以“歌词行在全曲重复出现”为主（副歌歌词会重复）；
 * 没有歌词时退回结构信号——段落和其它段落逐小节 chroma 高度相似、不比全曲段落中位响度轻、且有人声。
 * 识别不出就返回空，规划器照常只按乐句/段落边界选出入点。纯函数。
 */
object SectionLabels {
    class Chorus(val startMs: Long, val endMs: Long)

    fun choruses(
        structure: TrackStructure,
        vocals: LyricVocalMap?,
        /** 全曲重复出现的歌词行区间（源坐标毫秒）；null = 没有歌词文本。 */
        repeatedLyrics: List<Pair<Long, Long>>?,
    ): List<Chorus> {
        if (vocals?.instrumental == true) return emptyList()
        val sections = structure.sections.filter { it.endBar - it.startBar >= MIN_SECTION_BARS }
        if (sections.size < 2) return emptyList()
        val loudness = sections.map { it.loudnessDb }.sorted()
        val medianLoudness = loudness[loudness.size / 2]
        return sections.indices.mapNotNull { i ->
            val section = sections[i]
            val startMs = (section.startS * 1000).roundToLong()
            val endMs = (section.endS * 1000).roundToLong()
            val spanMs = (endMs - startMs).coerceAtLeast(1L)
            val sungMs = vocals?.vocalOverlapMs(startMs, endMs)
            val vocal = sungMs?.let { it.toDouble() / spanMs } ?: section.vocal.toDouble()
            val isChorus = if (!repeatedLyrics.isNullOrEmpty() && sungMs != null) {
                val repeatedMs = repeatedLyrics.sumOf { (from, to) -> (min(to, endMs) - max(from, startMs)).coerceAtLeast(0L) }
                sungMs >= MIN_SUNG_MS && repeatedMs.toDouble() / sungMs >= LYRIC_REPEAT_SHARE && vocal >= MIN_LYRIC_VOCAL
            } else {
                val repetition = sections.indices.filter { it != i }.maxOfOrNull { j -> similarity(structure, section, sections[j]) } ?: 0.0
                repetition >= MIN_REPETITION && section.loudnessDb >= medianLoudness - LOUDNESS_SLACK_DB && vocal >= MIN_AUDIO_VOCAL
            }
            if (isChorus) Chorus(startMs, endMs) else null
        }
    }

    /** 两段从各自起点逐小节对齐的平均 chroma 余弦（只比两段都覆盖的小节数）。 */
    private fun similarity(s: TrackStructure, a: TrackStructure.Section, b: TrackStructure.Section): Double {
        val length = min(a.endBar - a.startBar, b.endBar - b.startBar)
        if (length < MIN_SECTION_BARS) return 0.0
        var total = 0.0
        var counted = 0
        for (k in 0 until length) {
            val ca = s.barChroma.getOrNull(a.startBar + k) ?: continue
            val cb = s.barChroma.getOrNull(b.startBar + k) ?: continue
            total += cosine(ca, cb)
            counted += 1
        }
        return if (counted >= MIN_SECTION_BARS) total / counted else 0.0
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in 0 until min(a.size, b.size)) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        return if (na <= 1e-12 || nb <= 1e-12) 0.0 else dot / (sqrt(na) * sqrt(nb))
    }

    private const val MIN_SECTION_BARS = 4
    private const val MIN_SUNG_MS = 4_000L
    private const val LYRIC_REPEAT_SHARE = 0.5
    private const val MIN_LYRIC_VOCAL = 0.25
    private const val MIN_REPETITION = 0.88
    private const val LOUDNESS_SLACK_DB = 0.5f
    private const val MIN_AUDIO_VOCAL = 0.35
}
