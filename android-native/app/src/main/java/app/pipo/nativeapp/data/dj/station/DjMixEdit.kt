package app.pipo.nativeapp.data.dj.station

import app.pipo.nativeapp.playback.transition.StemProcessing
import app.pipo.nativeapp.playback.transition.TransitionPlanner
import org.json.JSONArray
import org.json.JSONObject

/** AI 明确指定接缝坐标和处理方式；工具只校验并渲染，不代选或调整窗口。 */
internal data class DjMixEdit(
    val method: Method,
    val trimIntro: Boolean = false,
    val trimOutro: Boolean = false,
    val maxOverlapMs: Long? = null,
    val melodyEdit: StemProcessing? = null,
    val fixedWindow: TransitionPlanner.MixtapeWindow? = null,
    val bridgeClip: DjBridgeClip? = null,
) {
    enum class Method(val key: String, val styleId: String, val label: String) {
        Harmony("harmony", TransitionPlanner.MIXTAPE_HARMONY_STYLE, "和声分轨融合"),
        Rhythm("rhythm", TransitionPlanner.MIXTAPE_RHYTHMIC_STYLE, "对拍换轨"),
        MelodyVocal("melody_vocal", TransitionPlanner.MIXTAPE_VOCAL_STYLE, "旋律采样 × 人声"),
    }

    fun melodyToolArgs(): JSONObject? = melodyEdit?.toJson()?.let { native ->
        JSONObject().apply {
            for ((toolKey, nativeKey) in MELODY_PROPERTIES) {
                if (native.has(nativeKey)) put(toolKey, native.get(nativeKey))
            }
        }
    }

    fun windowToolArgs(): JSONObject? = fixedWindow?.let {
        JSONObject().put("outgoing_start_ms", it.outgoingStartMs).put("incoming_start_ms", it.incomingStartMs)
            .put("overlap_ms", it.durationMs)
    }

    companion object {
        fun fromTool(args: JSONObject, defaultTrimIntro: Boolean = false, defaultTrimOutro: Boolean = false): DjMixEdit? {
            if (args.optBoolean("alternate", false)) return null
            val method = Method.entries.firstOrNull { it.key == args.optString("method") } ?: return null
            val maxOverlap = if (args.has("max_overlap_ms") && !args.isNull("max_overlap_ms")) {
                args.optLong("max_overlap_ms").takeIf { it in TransitionPlanner.MIN_AGENT_OVERLAP_MS..9_000L } ?: return null
            } else null
            val melody = if (!args.isNull("melody_edit")) {
                val edit = args.optJSONObject("melody_edit") ?: return null
                if (edit.keys().asSequence().any {
                        it !in MELODY_PROPERTIES || (edit.opt(it) as? Number)?.toDouble()?.isFinite() != true
                    }) return null
                if (PAIRED_EFFECTS.any { group -> group.any(edit::has) && !group.all(edit::has) }) return null
                val semitones = edit.optDouble("transpose_semitones", 0.0)
                if (semitones != semitones.toInt().toDouble()) return null
                val native = JSONObject().apply {
                    for ((toolKey, nativeKey) in MELODY_PROPERTIES) {
                        if (edit.has(toolKey)) put(nativeKey, edit.get(toolKey))
                    }
                }
                val processing = StemProcessing.fromJson(native) ?: return null
                processing.takeUnless { it.isIdentity }
            } else null
            val window = if (!args.isNull("cut_window")) {
                val o = args.optJSONObject("cut_window") ?: return null
                fun millis(key: String, range: LongRange): Long? {
                    val number = (o.opt(key) as? Number)?.toDouble() ?: return null
                    return number.toLong().takeIf { number == it.toDouble() && it in range }
                }
                TransitionPlanner.MixtapeWindow(
                    millis("outgoing_start_ms", 0L..MAX_SOURCE_MS) ?: return null,
                    millis("incoming_start_ms", 0L..MAX_SOURCE_MS) ?: return null,
                    millis("overlap_ms", TransitionPlanner.MIN_AGENT_OVERLAP_MS..9_000L) ?: return null,
                )
            } else null
            val bridge = if (!args.isNull("bridge_clip")) {
                DjBridgeClip.fromTool(args.optJSONObject("bridge_clip") ?: return null) ?: return null
            } else null
            return DjMixEdit(method, args.optBoolean("trim_intro", defaultTrimIntro), args.optBoolean("trim_outro", defaultTrimOutro),
                maxOverlap, melody, window, bridge)
        }

        private const val MAX_SOURCE_MS = 43_200_000L
        private val MELODY_PROPERTIES = mapOf(
            "transpose_semitones" to "transposeSemitones", "warp_rate" to "warpRate",
            "phase_offset_ms" to "phaseOffsetMs", "gain_db" to "gainDb",
            "high_pass_hz" to "highPassHz", "low_pass_hz" to "lowPassHz", "pan" to "pan",
            "eq_frequency_hz" to "eqFrequencyHz", "eq_gain_db" to "eqGainDb", "eq_q" to "eqQ",
            "compressor_threshold_db" to "compressorThresholdDb", "compressor_ratio" to "compressorRatio",
            "reverb_mix" to "reverbMix", "reverb_decay_seconds" to "reverbDecaySeconds",
        )
        private val PAIRED_EFFECTS = listOf(
            listOf("eq_frequency_hz", "eq_gain_db", "eq_q"),
            listOf("compressor_threshold_db", "compressor_ratio"),
            listOf("reverb_mix", "reverb_decay_seconds"),
        )

        fun melodyEditSchema(): JSONObject {
            fun range(type: String, lo: Number, hi: Number, description: String) = JSONObject()
                .put("type", type).put("minimum", lo).put("maximum", hi).put("description", description)
            return JSONObject().put("type", "object")
                .put("description", "只处理上一首分离出的旋律片段。人声和整曲保持原声。")
                .put("additionalProperties", false).put("required", JSONArray())
                .put("properties", JSONObject()
                    .put("transpose_semitones", range("integer", -3, 3, "移调半音数"))
                    .put("warp_rate", range("number", 0.9, 1.1, "保调变速，1.0 为原速，越大越快"))
                    .put("phase_offset_ms", range("number", -125, 125, "微调进场，正值延后"))
                    .put("gain_db", range("number", -6, 6, "独立声部增益，单位 dB"))
                    .put("high_pass_hz", range("number", 60, 400, "高通截止频率，留出低频"))
                    .put("low_pass_hz", range("number", 1200, 12000, "低通截止频率，收掉高频"))
                    .put("pan", range("number", -0.65, 0.65, "立体声声像，0 为中间，负数偏左"))
                    .put("eq_frequency_hz", range("number", 150, 8000, "参数均衡中心频率，须同时提供 eq_gain_db 和 eq_q"))
                    .put("eq_gain_db", range("number", -6, 6, "参数均衡增减量"))
                    .put("eq_q", range("number", 0.4, 4, "参数均衡带宽，值越大越窄"))
                    .put("compressor_threshold_db", range("number", -30, -8, "动态压缩阈值，须同时提供 compressor_ratio"))
                    .put("compressor_ratio", range("number", 1.2, 4, "动态压缩比"))
                    .put("reverb_mix", range("number", 0, 0.22, "短混响湿声比例，须同时提供 reverb_decay_seconds"))
                    .put("reverb_decay_seconds", range("number", 0.2, 1.2, "混响衰减秒数")))
        }

        fun cutWindowSchema(): JSONObject {
            fun millis(max: Long, min: Long = 0L) = JSONObject().put("type", "integer")
                .put("minimum", min).put("maximum", max)
            return JSONObject().put("type", "object").put("additionalProperties", false)
                .put("description", "AI 必须根据实测音频结构自行选择源音频出点、入点和重叠毫秒数。无效时返回原因，不搜索或修正音乐窗口。和声/节奏层在重叠中点交接；曲序播放仅保留必要编码帧对齐，其实际位置及偏移由回执明确报告。")
                .put("required", JSONArray(listOf("outgoing_start_ms", "incoming_start_ms", "overlap_ms")))
                .put("properties", JSONObject()
                    .put("outgoing_start_ms", millis(MAX_SOURCE_MS)).put("incoming_start_ms", millis(MAX_SOURCE_MS))
                    .put("overlap_ms", millis(9_000, TransitionPlanner.MIN_AGENT_OVERLAP_MS)))
        }
    }
}
