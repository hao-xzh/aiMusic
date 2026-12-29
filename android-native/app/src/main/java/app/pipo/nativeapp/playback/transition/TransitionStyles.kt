package app.pipo.nativeapp.playback.transition

import android.content.Context
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin

/** 每轨效果链上的可自动化参数：input→lowpass→highpass→(dry|echo|reverb)→gain；tempo 0=原速 1=对齐对方。 */
enum class FxParam(val key: String, val neutral: Float) {
    Input("input", 1f),
    Lowpass("lowpass", 20_000f),
    Highpass("highpass", 20f),
    Dry("dry", 1f),
    Echo("echo", 0f),
    Reverb("reverb", 0f),
    Gain("gain", 1f),
    Tempo("tempo", 0f),
}

private const val CLEAN_INCOMING_GAIN = 0.15f
private const val CLEAN_OUTGOING_LEVEL = 0.9f
private const val CLEAN_LOWPASS_HZ = 8_000f
private const val CLEAN_HIGHPASS_HZ = 200f
private const val CLEAN_SEND = 0.1f

enum class StyleEngine { Realtime, Render }

enum class BeatmatchRule { Required, Optional, Never }

/** 分段自动化曲线：每段用到达点声明的曲线插值；频率可在对数域插值。 */
class Automation(
    private val times: FloatArray,
    private val values: FloatArray,
    private val curves: Array<Curve>,
    private val logScale: Boolean,
) {
    fun valueAt(t: Float): Float {
        if (times.isEmpty()) return 0f
        if (t <= times[0]) return values[0]
        for (i in 1 until times.size) {
            if (t <= times[i]) {
                val span = times[i] - times[i - 1]
                val u = if (span <= 0f) 1f else ((t - times[i - 1]) / span).coerceIn(0f, 1f)
                val shaped = curves[i].shape(u)
                val from = values[i - 1]
                val to = values[i]
                return if (logScale && from > 0f && to > 0f) {
                    exp(ln(from) + (ln(to) - ln(from)) * shaped)
                } else {
                    from + (to - from) * shaped
                }
            }
        }
        return values.last()
    }

    sealed class Curve {
        abstract fun shape(u: Float): Float

        object Linear : Curve() {
            override fun shape(u: Float) = u
        }

        object Smooth : Curve() {
            override fun shape(u: Float) = u * u * (3f - 2f * u)
        }

        object EqualPowerIn : Curve() {
            override fun shape(u: Float) = sin(u * PI.toFloat() / 2f)
        }

        object EqualPowerOut : Curve() {
            override fun shape(u: Float) = 1f - cos(u * PI.toFloat() / 2f)
        }

        class EaseIn(private val power: Float) : Curve() {
            override fun shape(u: Float) = u.pow(power)
        }

        class EaseOut(private val power: Float) : Curve() {
            override fun shape(u: Float) = 1f - (1f - u).pow(power)
        }

        /** 保持上一个值，到达点才跳到新值。 */
        object Step : Curve() {
            override fun shape(u: Float) = if (u >= 1f) 1f else 0f
        }

        companion object {
            fun parse(name: String?): Curve = when {
                name.isNullOrBlank() || name == "linear" -> Linear
                name == "smooth" -> Smooth
                name == "equal-power-in" -> EqualPowerIn
                name == "equal-power-out" -> EqualPowerOut
                name == "step" -> Step
                name.startsWith("ease-in-") -> EaseIn(name.removePrefix("ease-in-").toFloatOrNull() ?: 2f)
                name.startsWith("ease-out-") -> EaseOut(name.removePrefix("ease-out-").toFloatOrNull() ?: 2f)
                else -> Linear
            }
        }
    }
}

class StyleFx(
    val echoBeats: Float,
    val echoFeedback: Float,
    val echoLowpassHz: Float,
    val reverbSeconds: Float,
)

/** 一种过渡风格（借鉴 Apple TransitionStyles）：两轨各自的参数自动化 + 适用条件。 */
class TransitionStyle(
    val id: String,
    val name: String,
    val engines: Set<StyleEngine>,
    val beatmatch: BeatmatchRule,
    /** 上一首唱到出点也能接（回声/混响把人声送走）。 */
    val handlesOutroVocal: Boolean,
    /** 调性不合时仍可用（重叠段几乎没有两首同时的和声）。 */
    val toleratesKeyClash: Boolean,
    val ambientOnly: Boolean,
    val energetic: Boolean,
    val minBars: Int,
    val maxBars: Int,
    val preferredBars: Int,
    val weight: Float,
    /** 以“上一首输入被切断”的时刻为锚点时，该时刻在过渡中的进度位置。 */
    val outgoingCutAnchorT: Float?,
    val fx: StyleFx,
    private val outgoing: Map<FxParam, Automation>,
    private val incoming: Map<FxParam, Automation>,
    /** 原始 JSON，原样交给 Rust 渲染器。 */
    val json: String,
    /** 只在 DJ 模式里用的风格（只有拼接渲染能执行它们的效果与变速回归）。 */
    val djOnly: Boolean = false,
    /** false = 下一首的变速用唱机式（音高跟着速度走）。 */
    val incomingKeyLock: Boolean = true,
    /** 风格允许的最大对拍变速（唱机式不锁调时变速会带出音高偏移，必须很小）；null = 按规划器默认。 */
    val maxTempoDelta: Double? = null,
    /**
     * DJ 事件锚点（`anchor: "incoming-section"`）：风格里低频交换/落拍等事件写在这个名义进度上，
     * 规划器把它对到下一首的段落/乐句起点，渲染按实际位置重映射进度。null = 没有事件锚点。
     */
    val eventAnchorT: Float? = null,
    /** 循环床：上一首重叠起点的两小节循环当节拍床，只在上一首有鼓、下一首前奏没鼓时用。 */
    val loopBed: Boolean = false,
    /** 上一首带 roll 自动化（循环滚动/循环床）：滚的是上一首的素材，没鼓或正在唱时不能滚。 */
    val rollsOutgoing: Boolean = false,
    /**
     * 一听就知道“被处理过”的接法（回声冻结、循环滚动、刹车、倒带、一拍硬切、循环床）：
     * 2026-10-28 用户裁决要自然的切歌，默认不用；只有调用方明确允许时才参与规划。
     */
    val obviousFx: Boolean = false,
    /**
     * 4 轨分层交接（Mixtape）：靠分离出的伴奏层完成交接——下一首换段前只放它的和声/旋律层，换段那一拍鼓、贝斯、人声
     * 整组换成下一首，上一首只剩和声层淡出。没有分离结果时这种风格不成立。
     */
    val stemLayers: Boolean = false,
) {
    fun outgoing(param: FxParam, t: Float): Float = outgoing[param]?.valueAt(t) ?: param.neutral

    fun incoming(param: FxParam, t: Float): Float = incoming[param]?.valueAt(t) ?: param.neutral

    fun supports(engine: StyleEngine): Boolean = engine in engines

    /**
     * 上一首还保持原样的最晚进度：再往后下一首已经听得见，或上一首开始被压低、滤波、送效果。
     * 默认无缝要求上一首的人声在这之前唱完。
     */
    val outgoingCleanUntilT: Float by lazy {
        var t = 0f
        while (t < 1f) {
            val touched = incoming(FxParam.Gain, t) > CLEAN_INCOMING_GAIN ||
                outgoing(FxParam.Gain, t) < CLEAN_OUTGOING_LEVEL ||
                outgoing(FxParam.Dry, t) < CLEAN_OUTGOING_LEVEL ||
                outgoing(FxParam.Input, t) < CLEAN_OUTGOING_LEVEL ||
                outgoing(FxParam.Lowpass, t) < CLEAN_LOWPASS_HZ ||
                outgoing(FxParam.Highpass, t) > CLEAN_HIGHPASS_HZ ||
                outgoing(FxParam.Echo, t) > CLEAN_SEND ||
                outgoing(FxParam.Reverb, t) > CLEAN_SEND
            if (touched) return@lazy t
            t += 0.01f
        }
        1f
    }

    /** 实时引擎没有混响；用到混响的风格只能走渲染。 */
    val usesReverb: Boolean get() = FxParam.Reverb in outgoing || FxParam.Reverb in incoming

    /** 用到回声或混响（听得出“处理过”的时间类效果）。 */
    val usesTimeFx: Boolean get() = usesReverb || FxParam.Echo in outgoing || FxParam.Echo in incoming

    /**
     * Mixtape 只用自然的接法（2026-10-28 用户裁决：零效果器）：不是显性效果，不用回声/混响，不靠效果送走人声，
     * 也不是专门的滤波扫频。构建时的接缝、播放时冻结计划的执行与兜底规划都用这一个判断。
     */
    val naturalForMixtape: Boolean get() = !obviousFx && !usesTimeFx && !handlesOutroVocal && id != SWEEP_STYLE_ID

    private companion object {
        /** 普通风格里专门做滤波扫频的那一个（与已标为显性效果的 dj-filter-sweep 同一类听感）。 */
        const val SWEEP_STYLE_ID = "filter-high-to-low"
    }
}

object TransitionStyleCatalog {
    private const val ASSET = "transition_styles.json"

    @Volatile
    private var cached: List<TransitionStyle>? = null

    fun styles(context: Context): List<TransitionStyle> {
        cached?.let { return it }
        return synchronized(this) {
            cached ?: parse(context.assets.open(ASSET).bufferedReader().use { it.readText() })
                .also { cached = it }
        }
    }

    fun byId(context: Context, id: String): TransitionStyle? = styles(context).firstOrNull { it.id == id }

    private fun parse(raw: String): List<TransitionStyle> {
        val root = JSONObject(raw)
        val styles = root.getJSONArray("styles")
        return (0 until styles.length()).map { index ->
            val s = styles.getJSONObject(index)
            val bars = s.optJSONObject("bars") ?: JSONObject()
            val fx = s.optJSONObject("fx") ?: JSONObject()
            val engines = s.optJSONArray("engines")
            TransitionStyle(
                id = s.getString("id"),
                name = s.optString("name"),
                engines = (0 until (engines?.length() ?: 0)).mapNotNull { i ->
                    when (engines!!.getString(i)) {
                        "realtime" -> StyleEngine.Realtime
                        "render" -> StyleEngine.Render
                        else -> null
                    }
                }.toSet(),
                beatmatch = when (s.optString("beatmatch")) {
                    "required" -> BeatmatchRule.Required
                    "never" -> BeatmatchRule.Never
                    else -> BeatmatchRule.Optional
                },
                handlesOutroVocal = s.optBoolean("outroVocal", false),
                toleratesKeyClash = s.optBoolean("keyClash", false),
                ambientOnly = s.optBoolean("ambientOnly", false),
                energetic = s.optBoolean("energetic", false),
                minBars = bars.optInt("min", 2),
                maxBars = bars.optInt("max", 16),
                preferredBars = bars.optInt("preferred", 8),
                weight = s.optDouble("weight", 1.0).toFloat(),
                outgoingCutAnchorT = if (s.optString("anchor") == "outgoing-cut") {
                    s.optDouble("anchorT", 0.25).toFloat()
                } else {
                    null
                },
                fx = StyleFx(
                    echoBeats = fx.optDouble("echoBeats", 0.75).toFloat(),
                    echoFeedback = fx.optDouble("echoFeedback", 0.5).toFloat(),
                    echoLowpassHz = fx.optDouble("echoLowpassHz", 3_500.0).toFloat(),
                    reverbSeconds = fx.optDouble("reverbSeconds", 3.5).toFloat(),
                ),
                outgoing = parseDeck(s.optJSONObject("outgoing")),
                incoming = parseDeck(s.optJSONObject("incoming")),
                json = s.toString(),
                djOnly = s.optBoolean("djOnly", false),
                incomingKeyLock = s.optBoolean("incomingKeyLock", true),
                maxTempoDelta = s.optDouble("maxTempoDelta").takeIf { it.isFinite() && it > 0.0 },
                eventAnchorT = if (s.optString("anchor") == "incoming-section") {
                    s.optDouble("anchorT", 0.5).toFloat().takeIf { it > 0f && it < 1f }
                } else {
                    null
                },
                loopBed = s.optBoolean("loopBed", false),
                rollsOutgoing = s.optJSONObject("outgoing")?.has("roll") == true,
                obviousFx = s.optBoolean("obvious", false),
                stemLayers = s.optBoolean("stemLayers", false),
            )
        }
    }

    private fun parseDeck(deck: JSONObject?): Map<FxParam, Automation> {
        if (deck == null) return emptyMap()
        return FxParam.entries.mapNotNull { param ->
            val a = deck.optJSONObject(param.key) ?: return@mapNotNull null
            val points = a.getJSONArray("points")
            val times = FloatArray(points.length())
            val values = FloatArray(points.length())
            val curves = Array<Automation.Curve>(points.length()) { Automation.Curve.Linear }
            for (i in 0 until points.length()) {
                val p = points.getJSONObject(i)
                times[i] = p.getDouble("t").toFloat()
                values[i] = p.getDouble("v").toFloat()
                curves[i] = Automation.Curve.parse(p.optString("curve").takeIf { p.has("curve") })
            }
            param to Automation(times, values, curves, a.optBoolean("log", false))
        }.toMap()
    }
}
