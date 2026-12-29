package app.pipo.nativeapp.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * 智能切歌用的音乐结构（Rust `audio_get_structure`）。所有时间都是源音频坐标（秒），
 * 与 [AudioFeatures] 一致；队列条目若做了头裁剪，使用方负责换算。
 */
class TrackStructure(
    val trackId: Long,
    val durationS: Float,
    val bpm: Float?,
    val bpmConfidence: Float,
    /** 0..1，拍间隔稳定度。 */
    val tempoStability: Float,
    val beats: FloatArray,
    val beatsPerBar: Int,
    val downbeatPhase: Int,
    val downbeatConfidence: Float,
    /** 小节起点（秒），从第一个强拍开始。 */
    val bars: FloatArray,
    val barLoudnessDb: FloatArray,
    val barLowEnergy: FloatArray,
    val barVocal: FloatArray,
    /** 每小节 12 维音级分布（L2 归一化）。 */
    val barChroma: Array<FloatArray>,
    val sections: List<Section>,
    val phraseStartBars: IntArray,
    /** 主音 0=C … 11=B。 */
    val key: Int?,
    val minor: Boolean?,
    val keyConfidence: Float,
    val firstSoundS: Float,
    val lastSoundS: Float,
    val fadeInEndS: Float,
    val fadeOutStartS: Float?,
    /** 人声频段起音强度（每帧 u8 = z 分数 × 32），帧率 [vocalOnsetFps]；旧版本结构为空。歌词对齐打分用。 */
    val vocalOnset: ByteArray = ByteArray(0),
    val vocalOnsetFps: Float = 0f,
    /** 每小节打击感 0..1（接缝处有没有鼓）；旧缓存为空 = 未知。DJ 规划用。 */
    val barPercussive: FloatArray = FloatArray(0),
    /** 拍号判定：3 = 三拍/复合拍，4 = 四拍（附加字段，小节网格仍按 4 拍）。 */
    val meter: Int = 4,
    val meterConfidence: Float = 0f,
) {
    class Section(
        val startBar: Int,
        val endBar: Int,
        val startS: Float,
        val endS: Float,
        val loudnessDb: Float,
        val vocal: Float,
    )

    val barCount: Int get() = bars.size

    fun barEndS(index: Int): Float = bars.getOrNull(index + 1) ?: lastSoundS

    /** 时间所在小节；在第一个强拍之前返回 -1。 */
    fun barIndexAt(timeS: Float): Int {
        if (bars.isEmpty() || timeS < bars[0]) return -1
        var lo = 0
        var hi = bars.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (bars[mid] <= timeS) lo = mid else hi = mid - 1
        }
        return lo
    }

    companion object {
        fun fromJson(raw: String): TrackStructure {
            val o = JSONObject(raw)
            val chroma = o.optJSONArray("barChroma") ?: JSONArray()
            val sections = o.optJSONArray("sections") ?: JSONArray()
            return TrackStructure(
                trackId = o.getLong("trackId"),
                durationS = o.getDouble("durationS").toFloat(),
                bpm = o.optNullableFloat("bpm"),
                bpmConfidence = o.optDouble("bpmConfidence", 0.0).toFloat(),
                tempoStability = o.optDouble("tempoStability", 0.0).toFloat(),
                beats = o.optJSONArray("beats").toFloatArray(),
                beatsPerBar = o.optInt("beatsPerBar", 4),
                downbeatPhase = o.optInt("downbeatPhase", 0),
                downbeatConfidence = o.optDouble("downbeatConfidence", 0.0).toFloat(),
                bars = o.optJSONArray("bars").toFloatArray(),
                barLoudnessDb = o.optJSONArray("barLoudnessDb").toFloatArray(),
                barLowEnergy = o.optJSONArray("barLowEnergy").toFloatArray(),
                barVocal = o.optJSONArray("barVocal").toFloatArray(),
                barChroma = Array(chroma.length()) { chroma.getJSONArray(it).toFloatArray() },
                sections = (0 until sections.length()).map { index ->
                    val s = sections.getJSONObject(index)
                    Section(
                        startBar = s.getInt("startBar"),
                        endBar = s.getInt("endBar"),
                        startS = s.getDouble("startS").toFloat(),
                        endS = s.getDouble("endS").toFloat(),
                        loudnessDb = s.optDouble("loudnessDb", -60.0).toFloat(),
                        vocal = s.optDouble("vocal", 0.0).toFloat(),
                    )
                },
                phraseStartBars = o.optJSONArray("phraseStartBars").let { array ->
                    IntArray(array?.length() ?: 0) { array!!.getInt(it) }
                },
                key = if (o.isNull("key")) null else o.optInt("key"),
                minor = o.optString("keyMode").takeIf { it.isNotBlank() && it != "null" }?.let { it == "minor" },
                keyConfidence = o.optDouble("keyConfidence", 0.0).toFloat(),
                firstSoundS = o.optDouble("firstSoundS", 0.0).toFloat(),
                lastSoundS = o.optDouble("lastSoundS", o.getDouble("durationS")).toFloat(),
                fadeInEndS = o.optDouble("fadeInEndS", 0.0).toFloat(),
                fadeOutStartS = o.optNullableFloat("fadeOutStartS"),
                vocalOnset = o.optString("vocalOnset").takeIf { it.isNotEmpty() }
                    ?.let { runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull() }
                    ?: ByteArray(0),
                vocalOnsetFps = o.optDouble("vocalOnsetFps", 0.0).toFloat(),
                barPercussive = o.optJSONArray("barPercussive").toFloatArray(),
                meter = o.optInt("meter", 4),
                meterConfidence = o.optDouble("meterConfidence", 0.0).toFloat(),
            )
        }

        private fun JSONArray?.toFloatArray(): FloatArray {
            if (this == null) return FloatArray(0)
            return FloatArray(length()) { getDouble(it).toFloat() }
        }

        private fun JSONObject.optNullableFloat(name: String): Float? =
            if (!has(name) || isNull(name)) null else getDouble(name).toFloat()
    }
}

/** 歌词时间轴推出的人声区间（毫秒，源音频坐标）；逐字歌词最准，逐行按字数估计唱完时刻。 */
class LyricVocalMap(
    val spans: List<Span>,
    val wordTimed: Boolean,
    val instrumental: Boolean,
) {
    class Span(val startMs: Long, val endMs: Long)

    /** [startMs, endMs) 内被人声覆盖的毫秒数。 */
    fun vocalOverlapMs(startMs: Long, endMs: Long): Long =
        spans.sumOf { span -> (minOf(span.endMs, endMs) - maxOf(span.startMs, startMs)).coerceAtLeast(0L) }

    fun lastVocalEndMs(): Long? = spans.lastOrNull()?.endMs

    fun firstVocalStartMs(): Long? = spans.firstOrNull()?.startMs

    companion object {
        private val INSTRUMENTAL = Regex("纯音乐|此歌曲为没有填词的纯音乐|instrumental", RegexOption.IGNORE_CASE)
        private val CJK = Regex("[\\u3040-\\u30ff\\u3400-\\u9fff\\uac00-\\ud7af]")
        private val LATIN_WORD = Regex("[A-Za-z0-9']+")
        private const val MERGE_GAP_MS = 600L
        private const val MS_PER_UNIT = 320L
        private const val MAX_MS_PER_UNIT = 700L
        private const val LINE_TAIL_MS = 600L
        private const val BREATH_MS = 500L
        private const val MIN_PACE_LINE_MS = 1_000L
        private const val MAX_PACE_LINE_MS = 15_000L
        private const val MIN_PACE_UNITS = 3

        fun from(lines: List<PipoLyricLine>): LyricVocalMap? {
            val sung = LyricCredits.stripLeading(lines)
                .filter { it.role == PipoLyricRole.Primary || it.role == PipoLyricRole.Companion }
                .filter { it.text.isNotBlank() }
            if (sung.isEmpty()) return null
            if (sung.size <= 2 && sung.any { INSTRUMENTAL.containsMatchIn(it.text) }) {
                return LyricVocalMap(emptyList(), wordTimed = false, instrumental = true)
            }
            val msPerUnit = sungPace(sung)
            val lastStartMs = sung.maxOf { it.startMs }
            // 译文/罗马音不是演唱内容：它们的字数和时长不能算进人声区间。
            val raw = sung.flatMap { line ->
                listOf(line) + line.companionLines.filter {
                    it.text.isNotBlank() && it.role != PipoLyricRole.Translation && it.role != PipoLyricRole.Romaji
                }
            }
                .mapNotNull { spanOf(it, msPerUnit, isLastLine = it.startMs >= lastStartMs) }
                .sortedBy { it.startMs }
            if (raw.isEmpty()) return null
            val merged = mutableListOf<Span>()
            for (span in raw) {
                val last = merged.lastOrNull()
                if (last != null && span.startMs - last.endMs <= MERGE_GAP_MS) {
                    merged[merged.lastIndex] = Span(last.startMs, maxOf(last.endMs, span.endMs))
                } else {
                    merged += span
                }
            }
            val wordTimed = sung.count { it.chars.isNotEmpty() } * 2 >= sung.size
            return LyricVocalMap(merged, wordTimed, instrumental = false)
        }

        /**
         * 逐行歌词这首歌的唱速（每个可唱单位多少毫秒）：句间隔扣掉换气后取中位数。
         * 慢歌一个字常到 500ms 以上，用固定值会把还在唱的句尾算成已经唱完。
         */
        private fun sungPace(lines: List<PipoLyricLine>): Long {
            val samples = lines.filter { it.chars.isEmpty() && it.durationMs in MIN_PACE_LINE_MS..MAX_PACE_LINE_MS }
                .mapNotNull { line ->
                    unitsOf(line.text).takeIf { it >= MIN_PACE_UNITS }?.let { (line.durationMs - BREATH_MS).toDouble() / it }
                }
                .sorted()
            if (samples.isEmpty()) return MS_PER_UNIT
            return samples[samples.size / 2].toLong().coerceIn(MS_PER_UNIT, MAX_MS_PER_UNIT)
        }

        private fun unitsOf(text: String): Int = CJK.findAll(text).count() + LATIN_WORD.findAll(text).count()

        private fun spanOf(line: PipoLyricLine, msPerUnit: Long, isLastLine: Boolean): Span? {
            if (line.chars.isNotEmpty()) {
                val start = line.chars.minOf { it.startMs }
                val end = line.chars.maxOf { it.startMs + it.durationMs }
                return Span(start, end).takeIf { end > start }
            }
            // 逐行歌词的时长常含到下一行的间奏，按可唱单位数估计唱完时刻。
            val estimated = unitsOf(line.text) * msPerUnit + LINE_TAIL_MS
            // 最后一句没有下一行，LRC 解析给的是固定占位时长，不能当上限。
            val duration = if (line.durationMs > 0L && !isLastLine) minOf(line.durationMs, estimated) else estimated
            return Span(line.startMs, line.startMs + duration)
        }
    }
}

/** 进程内结构与人声缓存：服务端切歌规划同步读取，ViewModel/补算写入。 */
class TrackStructureStore {
    private val lock = Any()
    private val structures = LinkedHashMap<String, TrackStructure>(64, 0.75f, true)
    private val vocals = LinkedHashMap<String, LyricVocalMap>(64, 0.75f, true)

    fun structure(trackId: String): TrackStructure? = synchronized(lock) { structures[trackId] }

    fun vocals(trackId: String): LyricVocalMap? = synchronized(lock) { vocals[trackId] }

    fun putStructure(trackId: String, structure: TrackStructure) = synchronized(lock) {
        structures[trackId] = structure
        trim(structures)
    }

    fun putLyrics(trackId: String, lines: List<PipoLyricLine>) {
        val map = LyricVocalMap.from(lines) ?: return
        synchronized(lock) {
            vocals[trackId] = map
            trim(vocals)
        }
    }

    private fun <V> trim(map: LinkedHashMap<String, V>) {
        while (map.size > MAX_ENTRIES) {
            val eldest = map.keys.firstOrNull() ?: return
            map.remove(eldest)
        }
    }

    private companion object {
        private const val MAX_ENTRIES = 200
    }
}

/**
 * 单播放器拼接渲染产物 R_B（Rust `audio_render_splice`）：[重叠段 + B 余下原声] 一个本地 WAV。
 * 主播放器让上一首在 [outgoingClipEndUs] 结束、gapless 进入这个条目，全程不换播放器。
 */
class SplicedTransition(
    val path: String,
    val sampleRate: Int,
    val totalMs: Double,
    val overlapMs: Double,
    /** 上一首条目的尾裁剪 endUs（上一首原始时间戳坐标）。 */
    val outgoingClipEndUs: Long,
    val outgoingCutMs: Double,
    val incomingStartSourceMs: Double,
    /** 条目内此位置之后是下一首原声：source = restStartSourceMs + (itemMs − restStartItemMs)。 */
    val restStartItemMs: Double,
    val restStartSourceMs: Double,
    /** [条目毫秒, 下一首源毫秒]，重叠段内按 0.25s 采样。 */
    val timeMap: List<Pair<Double, Double>>,
    val incomingEndSourceMs: Double,
    val tempoRatio: Double?,
    val resampled: Boolean,
    /** 上一首是带 Xing 头的 VBR MP3（seek 后 ExoPlayer 时间戳不精确）。 */
    val outgoingVbr: Boolean,
    val limiterReductionDb: Double,
    val decodeMs: Long,
    val stretchMs: Long,
    val writeMs: Long,
    /** DJ 对拍自检：校正前 B 相对 A 的低频起音滞后（ms，正 = B 晚）；null = 没测。 */
    val beatPhaseLagMs: Double? = null,
    /** 渲染时实际平移 B 源起点的量（ms）。 */
    val beatPhaseShiftMs: Double = 0.0,
    /** 校正后残差（ms）；null = 没测。 */
    val beatPhaseResidualMs: Double? = null,
    /** 低频起音互相关的归一化峰值（0..1）。 */
    val beatPhaseConfidence: Double = 0.0,
    /** DJ 过渡窗口响度匹配给 B 的增益（dB）。 */
    val windowGainDb: Double = 0.0,
    /** 分层交接中两路实际同时可闻的时长估计，普通切歌不测。 */
    val audibleOverlapMs: Double? = null,
    val incomingSampleRate: Int = sampleRate,
    val mixtapeLayersApplied: Boolean = false,
    val outgoingCutLevelDb: Double? = null,
) {
    /** 条目时间 → 下一首源时间。 */
    fun sourceMsAt(itemMs: Long): Long {
        if (itemMs >= restStartItemMs) return (restStartSourceMs + (itemMs - restStartItemMs)).toLong()
        val points = timeMap
        if (points.isEmpty()) return incomingStartSourceMs.toLong()
        var previous = points.first()
        for (point in points) {
            if (point.first >= itemMs) {
                val span = point.first - previous.first
                val t = if (span <= 0.0) 0.0 else (itemMs - previous.first) / span
                return (previous.second + (point.second - previous.second) * t).toLong()
            }
            previous = point
        }
        return previous.second.toLong()
    }

    /** 下一首源时间 → 条目时间；落在重叠段之前返回 null（只能换回原始条目播放）。 */
    fun itemMsForSource(sourceMs: Long): Long? =
        if (sourceMs >= restStartSourceMs) (restStartItemMs + (sourceMs - restStartSourceMs)).toLong() else null

    companion object {
        fun fromJson(raw: String): SplicedTransition {
            val o = JSONObject(raw)
            val map = o.optJSONArray("timeMap") ?: JSONArray()
            return SplicedTransition(
                path = o.getString("path"),
                sampleRate = o.getInt("sampleRate"),
                totalMs = o.getDouble("totalMs"),
                overlapMs = o.getDouble("overlapMs"),
                outgoingClipEndUs = o.getLong("outgoingClipEndUs"),
                outgoingCutMs = o.getDouble("outgoingCutMs"),
                incomingStartSourceMs = o.getDouble("incomingStartSourceMs"),
                restStartItemMs = o.getDouble("restStartItemMs"),
                restStartSourceMs = o.getDouble("restStartSourceMs"),
                timeMap = (0 until map.length()).map { i ->
                    val pair = map.getJSONArray(i)
                    pair.getDouble(0) to pair.getDouble(1)
                },
                incomingEndSourceMs = o.getDouble("incomingEndSourceMs"),
                tempoRatio = if (o.isNull("tempoRatio")) null else o.optDouble("tempoRatio"),
                resampled = o.optBoolean("resampled"),
                outgoingVbr = o.optBoolean("outgoingVbr"),
                limiterReductionDb = o.optDouble("limiterReductionDb", 0.0),
                decodeMs = o.optLong("decodeMs"),
                stretchMs = o.optLong("stretchMs"),
                writeMs = o.optLong("writeMs"),
                beatPhaseLagMs = if (o.isNull("beatPhaseLagMs")) null else o.optDouble("beatPhaseLagMs"),
                beatPhaseShiftMs = o.optDouble("beatPhaseShiftMs", 0.0),
                beatPhaseResidualMs = if (o.isNull("beatPhaseResidualMs")) null else o.optDouble("beatPhaseResidualMs"),
                beatPhaseConfidence = o.optDouble("beatPhaseConfidence", 0.0),
                windowGainDb = o.optDouble("windowGainDb", 0.0),
                audibleOverlapMs = if (o.isNull("audibleOverlapMs")) null else o.optDouble("audibleOverlapMs").takeIf { it.isFinite() },
                incomingSampleRate = o.optInt("incomingSampleRate", o.getInt("sampleRate")),
                mixtapeLayersApplied = o.optBoolean("mixtapeLayersApplied"),
                outgoingCutLevelDb = o.optDouble("outgoingCutLevelDb").takeIf { it.isFinite() },
            )
        }
    }
}

/** Rust 渲染好的过渡桥接片段：T = 导入段(上一首原声) + 过渡段 + 尾段(下一首原声)。 */
class RenderedTransition(
    val path: String,
    val sampleRate: Int,
    val leadInMs: Double,
    val transitionMs: Double,
    /** 片段内尾段起点；此后片段内容与下一首源音频逐样本一致。 */
    val tailStartMs: Double,
    val totalMs: Double,
    /** 片段 0 点对应的上一首源位置。 */
    val outgoingSegmentStartMs: Double,
    /** 尾段起点对应的下一首源位置。 */
    val incomingTailStartSourceMs: Double,
    val tempoRatio: Double?,
    val limiterReductionDb: Double,
) {
    companion object {
        fun fromJson(raw: String): RenderedTransition {
            val o = JSONObject(raw)
            return RenderedTransition(
                path = o.getString("path"),
                sampleRate = o.getInt("sampleRate"),
                leadInMs = o.getDouble("leadInMs"),
                transitionMs = o.getDouble("transitionMs"),
                tailStartMs = o.getDouble("tailStartMs"),
                totalMs = o.getDouble("totalMs"),
                outgoingSegmentStartMs = o.getDouble("outgoingSegmentStartMs"),
                incomingTailStartSourceMs = o.getDouble("incomingTailStartSourceMs"),
                tempoRatio = if (o.isNull("tempoRatio")) null else o.optDouble("tempoRatio"),
                limiterReductionDb = o.optDouble("limiterReductionDb", 0.0),
            )
        }
    }
}
