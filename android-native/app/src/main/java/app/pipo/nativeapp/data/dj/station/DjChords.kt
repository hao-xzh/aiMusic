package app.pipo.nativeapp.data.dj.station

import app.pipo.nativeapp.data.TrackStructure
import kotlin.math.max
import kotlin.math.min

/**
 * 和弦进行（给选歌的 AI 看、排歌时做“同一套和弦”加分）：每小节的 chroma 匹配 24 个三和弦模板，
 * 再换成相对调的级数（1–7；小调按关系大调记，A 小调的 Am–F–C–G 记成 6415），不同调的歌就能直接比
 * “是不是同一套进行”（4536、1645、6415、15634145 卡农这些流行歌常用套路）。
 * 2026-10-28：之前提示词让 AI 判断“同一套和弦”，但数据行里只有 Camelot，它只能凭记忆猜；
 * 逐小节 chroma 其实早已算出来了。这里的结果只用于选歌/排歌，不是渲染依据。
 */
object DjChords {
    /** 关系大调里的七个调内三和弦：I ii iii IV V vi vii°（级数、三个音相对调主音的半音数）。 */
    private val DIATONIC: List<Pair<Char, IntArray>> = listOf(
        '1' to intArrayOf(0, 4, 7),
        '2' to intArrayOf(2, 5, 9),
        '3' to intArrayOf(4, 7, 11),
        '4' to intArrayOf(5, 9, 0),
        '5' to intArrayOf(7, 11, 2),
        '6' to intArrayOf(9, 0, 4),
        '7' to intArrayOf(11, 2, 5),
    )
    private val TEMPLATE_WEIGHTS = floatArrayOf(1.0f, 0.75f, 0.75f)

    /**
     * [fromBar, untilBar) 这段（调用方按前奏/尾奏/副歌给，最多 [maxBars] 小节）的级数串，如 "4536"；
     * 调性不可信、小节太少或多数小节认不出和弦时 null。
     */
    fun progression(s: TrackStructure, fromBar: Int, untilBar: Int, minKeyConfidence: Float, maxBars: Int = 8): String? {
        val tonic = s.key ?: return null
        if (s.keyConfidence < minKeyConfidence) return null
        val relativeMajor = if (s.minor == true) (tonic + 3).mod(12) else tonic.mod(12)
        val from = fromBar.coerceAtLeast(0)
        val until = min(untilBar, min(s.barChroma.size, from + maxBars))
        if (until - from < MIN_BARS) return null
        val degrees = StringBuilder()
        var unknown = 0
        for (bar in from until until) {
            val degree = s.barChroma.getOrNull(bar)?.let { chordDegree(it, relativeMajor) }
            if (degree == null) unknown += 1
            degrees.append(degree ?: '?')
        }
        // 2026-10-28 真机：27 首歌副歌和弦全空、前奏只出 2 首——24 模板 + 50% 能量门槛在带人声和鼓的混音上几乎认不出。
        // 改成只在调内七和弦里挑（流行歌极少出调），能量门槛放到 30%，最多一半小节认不出。
        if (unknown * 2 > degrees.length) return null
        return compress(degrees.toString())
    }

    /**
     * 两段进行像不像（0..1）：完全相同 1.0；同一循环的不同起点 0.85；否则逐小节相同的比例。
     * 任一侧缺数据为 0。
     */
    fun match(a: String?, b: String?): Double {
        if (a.isNullOrBlank() || b.isNullOrBlank() || a.length < 2 || b.length < 2) return 0.0
        if (a == b) return 1.0
        if (a.length == b.length && (a + a).contains(b)) return 0.85
        val n = min(a.length, b.length)
        var same = 0
        for (i in 0 until n) if (a[i] == b[i] && a[i] != '?') same += 1
        return same.toDouble() / max(a.length, b.length)
    }

    /** 一小节最像的调内和弦级数；chroma 太平、三个和弦音能量不够、或前两名分不开时 null。 */
    private fun chordDegree(chroma: FloatArray, relativeMajor: Int): Char? {
        if (chroma.size < 12) return null
        var total = 0f
        var peak = 0f
        for (pc in 0 until 12) {
            total += chroma[pc]
            peak = max(peak, chroma[pc])
        }
        if (total <= 1e-6f || peak < FLAT_RATIO * (total / 12f)) return null
        var best: Char? = null
        var bestScore = 0f
        var second = 0f
        for ((degree, offsets) in DIATONIC) {
            var score = 0f
            for (i in offsets.indices) score += chroma[(relativeMajor + offsets[i]).mod(12)] * TEMPLATE_WEIGHTS[i]
            if (score > bestScore) {
                second = bestScore
                bestScore = score
                best = degree
            } else if (score > second) {
                second = score
            }
        }
        // 三个和弦音（按权重折算）至少占总能量的 MIN_TRIAD_SHARE，且比第二名高出 MARGIN，否则这小节和声不明确。
        val share = bestScore / (TEMPLATE_WEIGHTS.sum() / 3f) / total
        if (share < MIN_TRIAD_SHARE || bestScore < second * MARGIN) return null
        return best
    }

    /** 每个和弦占两小节的写成一小节（"44553366" → "4536"），8 小节重复两遍 4 小节的只留一遍。 */
    private fun compress(raw: String): String {
        var s = raw
        if (s.length % 2 == 0 && s.length >= 4) {
            var paired = true
            for (i in s.indices step 2) if (s[i] != s[i + 1]) { paired = false; break }
            if (paired) s = buildString { for (i in s.indices step 2) append(s[i]) }
        }
        if (s.length % 2 == 0 && s.length >= 4) {
            val half = s.length / 2
            if (s.substring(0, half) == s.substring(half)) s = s.substring(0, half)
        }
        return s
    }

    private const val MIN_BARS = 2
    private const val FLAT_RATIO = 1.3f
    private const val MIN_TRIAD_SHARE = 0.3f
    private const val MARGIN = 1.06f
}
