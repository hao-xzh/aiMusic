package app.pipo.nativeapp.playback.transition

import org.json.JSONObject

/**
 * 接缝窗口的分轨文件为 44.1 kHz 交错立体声 PCM，[startMs] 是第 0 帧的源时间。
 * 渲染时在过渡进度 [fromT, toT] 内用它替代原声（上一首去掉残留人声，下一首换低音前只出伴奏）。
 */
data class StemRef(
    val path: String,
    val startMs: Long,
    val fromT: Float,
    val toT: Float,
    val fadeMs: Long = 250L,
    /**
     * 下一层（4 轨分层交接）：在它自己的 [fromT, toT] 内替代这一层的结果。上一首先换成伴奏（去人声），
     * 换段之后再换成只剩和声/旋律的那层，鼓和贝斯交给下一首。
     */
    val next: StemRef? = null,
    /** 仅记录已实际渲染到本层文件的处理，播放端直接消费该文件。 */
    val processing: StemProcessing? = null,
) {
    /** 这一层和后面各层的文件都还在（缺任何一层都不能按冻结计划渲染）。 */
    fun exists(): Boolean = java.io.File(path).let { it.isFile && it.canRead() && it.length() >= 8L } &&
        (next?.exists() ?: true)

    data class WindowCoverage(
        val availableFromMs: Double?,
        val availableToMs: Double?,
        val neededFromMs: Double?,
        val neededToMs: Double?,
        val headMissingMs: Double?,
        val tailMissingMs: Double?,
        val covered: Boolean,
    )

    /** 原生层会在文件覆盖不到的位置回原声；已冻结的分层接缝不能接受这种隐式回退。 */
    fun coversWindow(overlapStartMs: Double, durationMs: Double): Boolean =
        layerWindowCoverage(overlapStartMs, durationMs).covered &&
            (next?.coversWindow(overlapStartMs, durationMs) ?: true)

    /** 按应用顺序给出每层的可用和所需区间。缺口未超过 1ms 容差记为 0，无法测量时为 null。 */
    fun windowCoverage(overlapStartMs: Double, durationMs: Double): List<WindowCoverage> =
        generateSequence(this) { it.next }.map { it.layerWindowCoverage(overlapStartMs, durationMs) }.toList()

    private fun layerWindowCoverage(overlapStartMs: Double, durationMs: Double): WindowCoverage {
        if (durationMs <= 0.0 || fromT < 0f || toT > 1f || fromT >= toT) {
            return WindowCoverage(null, null, null, null, null, null, covered = false)
        }
        val neededFrom = (overlapStartMs + durationMs * fromT - fadeMs / 2.0).coerceAtLeast(0.0)
        val neededTo = overlapStartMs + durationMs * toT + fadeMs / 2.0
        val file = java.io.File(path)
        val bytesPerFrame = if (path.endsWith(".f32")) 8L else 4L
        val frames = if (file.isFile && file.canRead()) file.length() / bytesPerFrame else 0L
        val availableFrom = startMs.toDouble().takeIf { frames > 0L }
        val availableTo = availableFrom?.plus(frames * 1000.0 / 44_100)
        val headCovered = availableFrom != null && availableFrom <= neededFrom + 1.0
        val tailCovered = availableTo != null && availableTo >= neededTo - 1.0
        return WindowCoverage(
            availableFromMs = availableFrom,
            availableToMs = availableTo,
            neededFromMs = neededFrom.takeIf { it.isFinite() },
            neededToMs = neededTo.takeIf { it.isFinite() },
            headMissingMs = availableFrom?.takeIf { neededFrom.isFinite() }?.let { if (headCovered) 0.0 else it - neededFrom },
            tailMissingMs = availableTo?.takeIf { neededTo.isFinite() }?.let { if (tailCovered) 0.0 else neededTo - it },
            covered = headCovered && tailCovered,
        )
    }

    fun paths(): List<String> = listOf(path) + next?.paths().orEmpty()

    /** 每一层的起点换算到另一个时间坐标（拼接条目）；任何一层换算不了就整体放弃。 */
    fun mapStartMs(transform: (Long) -> Long?): StemRef? {
        val start = transform(startMs) ?: return null
        val mappedNext = next?.let { it.mapStartMs(transform) ?: return null }
        return copy(startMs = start, next = mappedNext)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("path", path)
        .put("startMs", startMs)
        .put("fromT", fromT.toDouble())
        .put("toT", toT.toDouble())
        .put("fadeMs", fadeMs)
        .apply {
            next?.let { put("next", it.toJson()) }
            processing?.let { put("processing", it.toJson()) }
        }

    companion object {
        fun fromJson(o: JSONObject?): StemRef? {
            o ?: return null
            val path = o.optString("path").takeIf { it.isNotBlank() } ?: return null
            return StemRef(
                path = path,
                startMs = o.optLong("startMs", 0L),
                fromT = o.optDouble("fromT", 0.0).toFloat(),
                toT = o.optDouble("toT", 1.0).toFloat(),
                fadeMs = o.optLong("fadeMs", 250L),
                next = fromJson(o.optJSONObject("next")),
                processing = StemProcessing.fromJson(o.optJSONObject("processing")),
            )
        }
    }
}

data class StemProcessing(
    val transposeSemitones: Int = 0,
    val warpRate: Double = 1.0,
    val phaseOffsetMs: Double = 0.0,
    val gainDb: Double = 0.0,
    val highPassHz: Double? = null,
    val lowPassHz: Double? = null,
    val pan: Double = 0.0,
    val eq: Eq? = null,
    val compressor: Compressor? = null,
    val reverb: Reverb? = null,
) {
    data class Eq(val frequencyHz: Double, val gainDb: Double, val q: Double) {
        init { require(frequencyHz in 150.0..8_000.0 && gainDb in -6.0..6.0 && q in 0.4..4.0) }
    }
    data class Compressor(val thresholdDb: Double, val ratio: Double) {
        init { require(thresholdDb in -30.0..-8.0 && ratio in 1.2..4.0) }
    }
    data class Reverb(val mix: Double, val decaySeconds: Double) {
        init { require(mix in 0.0..0.22 && decaySeconds in 0.2..1.2) }
    }

    init {
        require(transposeSemitones in -3..3 && warpRate in 0.9..1.1 &&
            phaseOffsetMs in -125.0..125.0 && gainDb in -6.0..6.0 && pan in -0.65..0.65 &&
            (highPassHz == null || highPassHz in 60.0..400.0) &&
            (lowPassHz == null || lowPassHz in 1_200.0..12_000.0))
    }

    val isIdentity: Boolean get() = transposeSemitones == 0 && warpRate == 1.0 &&
        phaseOffsetMs == 0.0 && gainDb == 0.0 && highPassHz == null && lowPassHz == null &&
        pan == 0.0 && (eq == null || eq.gainDb == 0.0) && compressor == null && (reverb == null || reverb.mix == 0.0)

    fun toJson(): JSONObject = JSONObject()
        .put("transposeSemitones", transposeSemitones).put("warpRate", warpRate)
        .put("phaseOffsetMs", phaseOffsetMs).put("gainDb", gainDb).put("pan", pan)
        .apply {
            highPassHz?.let { put("highPassHz", it) }
            lowPassHz?.let { put("lowPassHz", it) }
            eq?.let { put("eqFrequencyHz", it.frequencyHz).put("eqGainDb", it.gainDb).put("eqQ", it.q) }
            compressor?.let { put("compressorThresholdDb", it.thresholdDb).put("compressorRatio", it.ratio) }
            reverb?.let { put("reverbMix", it.mix).put("reverbDecaySeconds", it.decaySeconds) }
        }

    companion object {
        fun fromJson(o: JSONObject?): StemProcessing? = o?.let {
            runCatching {
                StemProcessing(
                    it.optInt("transposeSemitones"), it.optDouble("warpRate", 1.0),
                    it.optDouble("phaseOffsetMs", 0.0), it.optDouble("gainDb", 0.0),
                    it.optDouble("highPassHz").takeIf(Double::isFinite),
                    it.optDouble("lowPassHz").takeIf(Double::isFinite),
                    it.optDouble("pan", 0.0),
                    if (it.has("eqFrequencyHz")) Eq(it.getDouble("eqFrequencyHz"), it.getDouble("eqGainDb"), it.getDouble("eqQ")) else null,
                    if (it.has("compressorThresholdDb")) Compressor(it.getDouble("compressorThresholdDb"), it.getDouble("compressorRatio")) else null,
                    if (it.has("reverbMix")) Reverb(it.getDouble("reverbMix"), it.getDouble("reverbDecaySeconds")) else null,
                )
            }.getOrNull()
        }
    }
}
