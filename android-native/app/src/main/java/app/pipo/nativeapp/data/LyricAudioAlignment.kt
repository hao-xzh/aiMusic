package app.pipo.nativeapp.data

import kotlin.math.roundToInt

/** 一份歌词的时间戳与录音人声起音的贴合度；只在同一份音频上比较不同平台的文档才有意义。 */
internal data class LyricAlignment(
    /** 参与打分的起音数：逐字文档是每个字/音节，逐行文档是每行开头。 */
    val onsets: Int,
    /** 时间戳处的人声起音强度减去同一区间的平均强度（σ）；越大越贴合。 */
    val gain: Double,
    /** 整体平移多少毫秒最贴合（负数 = 歌词时间戳偏晚）。 */
    val bestShiftMs: Int,
    val bestGain: Double,
) {
    /** 有明确证据表明整份文档整体偏移：平移后显著更贴合。 */
    val clearlyShifted: Boolean
        get() = kotlin.math.abs(bestShiftMs) >= SHIFTED_MIN_MS && bestGain - gain >= SHIFTED_MIN_GAIN

    /** 平移曲线峰值就在原位附近：时间戳本身已对准。 */
    val centered: Boolean get() = kotlin.math.abs(bestShiftMs) <= CENTERED_MAX_MS

    private companion object {
        const val SHIFTED_MIN_MS = 150
        const val SHIFTED_MIN_GAIN = 0.25
        const val CENTERED_MAX_MS = 60
    }
}

/**
 * 用结构分析里的人声频段起音强度（Rust `vocalOnset`）给歌词打对齐分：
 * 唱出每个字/音节时人声频段会出现新的谐波峰，对得准的时间戳落在这些起音上。
 */
internal class LyricAudioAlignment private constructor(
    private val local: FloatArray,
    private val fps: Float,
    private val firstSoundMs: Long,
    private val lastSoundMs: Long,
) {
    fun measure(lines: List<PipoLyricLine>): LyricAlignment? {
        val onsets = onsetTimesMs(lines)
        if (onsets.size < MIN_ONSETS) return null
        val n = local.size
        val firstFrame = frameOf(onsets.first()).coerceIn(0, n - 1)
        val lastFrame = frameOf(onsets.last()).coerceIn(firstFrame, n - 1)
        var baselineSum = 0.0
        for (frame in firstFrame..lastFrame) baselineSum += local[frame]
        val baseline = baselineSum / (lastFrame - firstFrame + 1)

        fun score(shiftMs: Int): Double {
            var sum = 0.0
            var count = 0
            for (time in onsets) {
                val frame = frameOf(time + shiftMs)
                if (frame in 0 until n) {
                    sum += local[frame]
                    count++
                }
            }
            return if (count == 0) 0.0 else sum / count
        }

        val atZero = score(0)
        var bestShift = 0
        var best = atZero
        var shift = -MAX_SHIFT_MS
        while (shift <= MAX_SHIFT_MS) {
            val value = score(shift)
            if (value > best + 1e-9) {
                best = value
                bestShift = shift
            }
            shift += SHIFT_STEP_MS
        }
        return LyricAlignment(onsets.size, atZero - baseline, bestShift, best - baseline)
    }

    private fun frameOf(ms: Long): Int = (ms * fps / 1000f).roundToInt()

    /** 有字的每个字/音节起点（逐行文档用行起点），只取首声到末声之间。 */
    private fun onsetTimesMs(lines: List<PipoLyricLine>): LongArray {
        val times = sortedSetOf<Long>()
        for (line in lines) {
            if (line.role != PipoLyricRole.Primary || line.text.isBlank()) continue
            if (line.chars.isEmpty()) {
                times += line.startMs
                continue
            }
            for (char in line.chars) {
                for (part in char.timingPartsOrSelf()) {
                    if (part.text.any(Char::isLetterOrDigit)) times += part.startMs
                }
            }
        }
        return times.filter { it in (firstSoundMs - ONSET_EDGE_SLACK_MS)..lastSoundMs }.toLongArray()
    }

    companion object {
        private const val SCALE = 32f
        // ±2 帧（86fps 下约 ±23ms）取局部最大，容忍字级时间戳的小抖动。
        private const val TOLERANCE_FRAMES = 2
        private const val MAX_SHIFT_MS = 600
        private const val SHIFT_STEP_MS = 10
        private const val MIN_ONSETS = 12
        private const val ONSET_EDGE_SLACK_MS = 200L

        fun from(structure: TrackStructure?): LyricAudioAlignment? {
            val raw = structure?.vocalOnset?.takeIf { it.isNotEmpty() } ?: return null
            val fps = structure.vocalOnsetFps.takeIf { it > 0f } ?: return null
            val n = raw.size
            val strength = FloatArray(n) { (raw[it].toInt() and 0xFF) / SCALE }
            val local = FloatArray(n) { index ->
                var max = 0f
                for (j in (index - TOLERANCE_FRAMES).coerceAtLeast(0)..(index + TOLERANCE_FRAMES).coerceAtMost(n - 1)) {
                    if (strength[j] > max) max = strength[j]
                }
                max
            }
            return LyricAudioAlignment(
                local,
                fps,
                (structure.firstSoundS * 1000).toLong(),
                (structure.lastSoundS * 1000).toLong(),
            )
        }
    }
}
