package app.pipo.nativeapp.data.studio.local

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.*

internal fun audioError(code: String, message: String): Nothing = throw LocalStudioException(code, message)

internal fun JSONObject.audioNumber(key: String, fallback: Double, low: Double, high: Double): Double {
    val raw = if (has(key)) opt(key) else fallback
    val value = (raw as? Number)?.toDouble()
    if (value == null || !value.isFinite() || value !in low..high) {
        audioError("invalid_audio_argument", "$key 必须是 $low 至 $high 的有限数值。")
    }
    return value
}

internal fun JSONObject.audioInteger(key: String, fallback: Long, low: Long, high: Long): Long {
    val raw = if (has(key)) opt(key) else fallback
    val number = raw as? Number
    val value = number?.toLong()
    if (number == null || value == null || number.toDouble() != value.toDouble() || value !in low..high) {
        audioError("invalid_audio_argument", "$key 必须是 $low 至 $high 的整数。")
    }
    return value
}

internal fun JSONObject.audioBool(key: String, fallback: Boolean): Boolean =
    if (!has(key)) fallback else opt(key) as? Boolean
        ?: audioError("invalid_audio_argument", "$key 必须是布尔值。")

internal fun dbAmplitude(db: Double): Double = 10.0.pow(db / 20)

internal object LocalStudioEffects {
    private data class Parameter(val initial: Double, val low: Double, val high: Double)
    private fun p(initial: Number, low: Number, high: Number) = Parameter(initial.toDouble(), low.toDouble(), high.toDouble())

    private val equalizer = mapOf("cutoff_frequency_hz" to p(1000, 20, 20000), "gain_db" to p(0, -24, 24), "q" to p(.707, .1, 12))
    private val dynamics = mapOf("threshold_db" to p(-18, -100, 0), "ratio" to p(4, 1, 40),
        "attack_ms" to p(10, .1, 1000), "release_ms" to p(100, 1, 5000))
    private val schemas = mapOf(
        "highpass" to mapOf("cutoff_frequency_hz" to p(80, 20, 20000)),
        "lowpass" to mapOf("cutoff_frequency_hz" to p(8000, 20, 20000)),
        "high_shelf" to equalizer, "low_shelf" to equalizer, "peak_eq" to equalizer,
        "compressor" to dynamics, "sidechain_compressor" to dynamics,
        "gate" to (dynamics + ("threshold_db" to p(-50, -100, 0))),
        "reverb" to mapOf("room_size" to p(.5, 0, 1), "damping" to p(.5, 0, 1), "width" to p(1, 0, 1)),
        "delay" to mapOf("delay_seconds" to p(.25, .005, 2), "feedback" to p(.25, 0, .95)),
        "saturation" to mapOf("drive_db" to p(6, 0, 36)),
        "limiter" to mapOf("ceiling_db" to p(-1, -24, 0), "release_ms" to p(100, 1, 5000), "lookahead_ms" to p(5, 0, 20)),
        "stereo" to mapOf("width" to p(1, 0, 2)),
        "deess" to (dynamics + mapOf("frequency_hz" to p(6000, 1000, 12000), "max_reduction_db" to p(8, 0, 24))),
    )
    private val idPattern = Regex("[A-Za-z0-9_-]{1,96}")
    private const val BLOCK = 128
    private const val WET_DRY = "wet_dry_mix"

    fun capabilities(): JSONObject = JSONObject().apply {
        for ((kind, parameters) in schemas) put(kind, JSONObject().apply {
            for ((name, parameter) in parameters) put(name, JSONObject()
                .put("default", parameter.initial).put("min", parameter.low).put("max", parameter.high).apply {
                    if (name in setOf("frequency_hz", "cutoff_frequency_hz")) put("sample_rate_ceiling", 0.45)
                })
        })
    }

    private fun spec(kind: String, name: String, rate: Int): Parameter {
        if (name == WET_DRY) return p(1, 0, 1)
        val parameter = schemas[kind]?.get(name) ?: audioError("invalid_effect_parameter", "$kind 不支持参数 $name。")
        if (name != "cutoff_frequency_hz" && name != "frequency_hz") return parameter
        val high = min(parameter.high, rate * .45)
        return parameter.copy(initial = min(parameter.initial, high), high = high)
    }

    fun chain(raw: JSONArray, rate: Int, trackId: String, project: JSONObject): JSONArray {
        if (raw.length() > 32) audioError("invalid_effect_chain", "每条音轨最多包含 32 个效果。")
        val ids = mutableSetOf<String>()
        return JSONArray().apply {
            for (effect in raw.objects()) {
                val id = effect.getString("id")
                val kind = effect.getString("kind")
                if (!idPattern.matches(id) || !ids.add(id)) {
                    audioError("invalid_effect_id", "效果 ID 必须合法并且在音轨内唯一。")
                }
                if (kind == "external") audioError("unsupported_plugin_host", "手机制作引擎暂不支持 VST/AU 外部效果器。")
                val schema = schemas[kind] ?: audioError("unsupported_effect", "手机制作引擎不支持效果 $kind。")
                val fields = setOf("id", "kind", "params", "mix", "bypass") +
                    if (kind == "sidechain_compressor") setOf("sidechain_track_id") else emptySet()
                if (effect.keys().asSequence().any { it !in fields }) audioError("invalid_effect_field", "效果 $id 包含不适用的字段。")
                val params = if (effect.has("params")) effect.getJSONObject("params") else JSONObject()
                if (params.keys().asSequence().any { it !in schema && !(kind == "limiter" && it == "true_peak") }) {
                    audioError("invalid_effect_parameter", "效果 $id 包含不受支持的参数。")
                }
                if (kind == "limiter" && params.audioBool("true_peak", false)) {
                    audioError("unsupported_true_peak_limiter", "轨道效果器提供采样峰值限制，true_peak 请使用母带工具。")
                }
                val checked = JSONObject()
                for (name in schema.keys) {
                    val value = spec(kind, name, rate)
                    checked.put(name, params.audioNumber(name, value.initial, value.low, value.high))
                }
                if (kind == "limiter") checked.put("true_peak", false)
                val defaultMix = when (kind) { "reverb" -> .25; "delay" -> .35; else -> 1.0 }
                val item = JSONObject().put("id", id).put("kind", kind).put("params", checked)
                    .put("mix", effect.audioNumber("mix", defaultMix, 0.0, 1.0))
                    .put("bypass", effect.audioBool("bypass", false))
                if (kind == "sidechain_compressor") {
                    val source = effect.getString("sidechain_track_id")
                    if (source == trackId || project.getJSONArray("tracks").objects().none { it.optString("id") == source }) {
                        audioError("invalid_sidechain_source", "侧链压缩必须引用另一条现有音轨。")
                    }
                    item.put("sidechain_track_id", source)
                }
                put(item)
            }
        }
    }

    fun automation(raw: JSONArray, chain: JSONArray, rate: Int): JSONArray {
        if (raw.length() > 128) audioError("automation_budget_exceeded", "每条音轨最多包含 128 条自动化包络。")
        val effects = chain.objects().associateBy { it.getString("id") }
        val used = mutableSetOf<String>()
        var total = 0
        return JSONArray().apply {
            for (lane in raw.objects()) {
                val name = lane.getString("target")
                val parts = name.split('.')
                val target = if (parts.size == 3 && parts[0] == "fx" && parts[2] == "mix") "fx.${parts[1]}.$WET_DRY" else name
                val bounds = when (target) {
                    "gain_db" -> p(0, -100, 36)
                    "gain_linear" -> p(1, 0, 4)
                    "pan" -> p(0, -1, 1)
                    else -> {
                        val id = parts.getOrNull(1)
                        val kind = effects[id]?.getString("kind")
                        if (parts.size != 3 || parts[0] != "fx" || kind == null) {
                            audioError("invalid_automation_target", "自动化目标必须是音量、声像或已存在的效果参数。")
                        }
                        spec(kind, target.substringAfterLast('.'), rate)
                    }
                }
                if (target == "gain_db" && "gain_linear" in used || target == "gain_linear" && "gain_db" in used) {
                    audioError("conflicting_gain_automation", "同一音轨只能选择 gain_db 或 gain_linear 音量包络。")
                }
                if (!used.add(target) || lane.keys().asSequence().any { it !in setOf("target", "points") }) {
                    audioError("invalid_automation_target", "自动化包络重复或含未知字段。")
                }
                val nodes = lane.getJSONArray("points")
                total += nodes.length()
                if (nodes.length() == 0 || total > 10_000) audioError("automation_budget_exceeded", "自动化须包含 1–10000 个节点。")
                val points = JSONArray()
                var prior = -1L
                val coordinate = if (nodes.getJSONObject(0).has("frame")) "frame" else "tick"
                for (node in nodes.objects()) {
                    val position = node.audioInteger(coordinate, -1, 0, (1L shl 52) - 1)
                    val curve = node.optString("curve", "linear")
                    if (position <= prior || curve !in setOf("linear", "step", "smooth", "equal_power") ||
                        curve == "equal_power" && target != "gain_linear" ||
                        node.keys().asSequence().any { it !in setOf(coordinate, "value", "curve") }) {
                        audioError("invalid_automation_points", "包络须使用同一种 tick/frame 坐标并严格递增；equal_power 仅用于 gain_linear。")
                    }
                    prior = position
                    points.put(JSONObject().put(coordinate, position).put("curve", curve)
                        .put("value", node.audioNumber("value", Double.NaN, bounds.low, bounds.high)))
                }
                put(JSONObject().put("target", target).put("points", points))
            }
        }
    }

    private class Envelope(points: JSONArray, project: JSONObject, rate: Int) {
        private val frames = LongArray(points.length())
        private val values = DoubleArray(points.length())
        private val curves = Array(points.length()) { "linear" }
        private var index = -1

        init {
            points.objects().forEachIndexed { i, point ->
                frames[i] = if (point.has("frame")) point.getLong("frame")
                    else LocalStudioProject.tickToFrame(project, point.getLong("tick"), rate)
                values[i] = point.getDouble("value")
                curves[i] = point.getString("curve")
            }
        }

        fun at(frame: Int, default: Double): Double {
            while (index + 1 < frames.size && frames[index + 1] <= frame) index++
            if (index < 0) return default
            val next = index + 1
            if (next >= frames.size || curves[index] == "step" || values[index] == values[next]) return values[index]
            val fraction = ((frame - frames[index]).toDouble() / (frames[next] - frames[index])).coerceIn(0.0, 1.0)
            val smooth = fraction * fraction * (3.0 - 2.0 * fraction)
            return when (curves[index]) {
                "equal_power" -> {
                    val weight = sin(smooth * PI / 2).let { it * it }
                    sqrt(values[index] * values[index] * (1 - weight) + values[next] * values[next] * weight)
                }
                "smooth" -> values[index] + (values[next] - values[index]) * smooth
                else -> values[index] + (values[next] - values[index]) * fraction
            }
        }
    }

    fun applyWave(
        ctx: LocalStudioJobContext,
        track: JSONObject,
        initial: File,
        folder: File,
        rate: Int,
        channels: Int,
        frames: Long,
        sparseRanges: List<Pair<Long, Long>>? = null,
        sidechain: (String) -> File?,
    ): Pair<File, JSONObject> {
        val id = track.getString("id")
        val effects = chain(track.optJSONArray("fx") ?: JSONArray(), rate, id, ctx.project)
        val lanes = automation(track.optJSONArray("automation") ?: JSONArray(), effects, rate).objects()
            .associate { it.getString("target") to Envelope(it.getJSONArray("points"), ctx.project, rate) }
        val chunk = 8192
        var input = initial
        for (effect in effects.objects()) {
            ctx.checkCancelled()
            if (effect.getBoolean("bypass")) continue
            val effectId = effect.getString("id")
            val kind = effect.getString("kind")
            if (kind == "stereo" && channels != 2) audioError("stereo_effect_requires_stereo", "立体声宽度效果需要双声道工程。")
            val detector = effect.optString("sidechain_track_id").takeIf { it.isNotEmpty() }?.let(sidechain)
            val params = effect.getJSONObject("params")
            val processor = Processor(kind, rate, channels)
            val mixEnvelope = lanes["fx.$effectId.$WET_DRY"]
            val mixDefault = effect.getDouble("mix")
            val output = File(folder, "effect-${newStudioId()}.wav")
            LocalStudioAudio.writeStream(output, rate, channels, 32, ctx::checkCancelled) { append ->
                if (kind == "limiter") {
                    var first = 0L
                    val lookahead = (rate / 50).toLong()
                    while (first < frames) {
                        val count = min(chunk.toLong(), frames - first)
                        val read = min(count + lookahead, frames - first)
                        val pcm = LocalStudioAudio.readCancellable(input, first, read, ctx::checkCancelled)
                        processor.beginBlock()
                        processBlock(ctx, pcm, first, count.toInt(), params, lanes, effectId, processor, mixEnvelope, mixDefault, null)
                        append(if (read == count) pcm.samples else pcm.samples.copyOf(count.toInt() * channels))
                        first += count
                    }
                } else {
                    var first = 0L
                    LocalStudioAudio.stream(input, blockFrames = chunk, check = ctx::checkCancelled) { pcm ->
                        val signal = if (kind != "sidechain_compressor") null else detector?.let {
                            LocalStudioAudio.readCancellable(it, first, pcm.frames, ctx::checkCancelled).samples
                        } ?: FloatArray(pcm.samples.size)
                        processBlock(ctx, pcm, first, pcm.frames.toInt(), params, lanes, effectId, processor, mixEnvelope, mixDefault, signal)
                        append(pcm.samples)
                        first += pcm.frames
                    }
                }
            }
            input.delete()
            input = output
        }

        val gain = track.audioNumber("gain_db", 0.0, -120.0, 24.0)
        val pan = track.audioNumber("pan", 0.0, -1.0, 1.0)
        val gainLane = lanes["gain_db"]
        val amplitudeLane = lanes["gain_linear"]
        val panLane = lanes["pan"]
        if (channels != 2 && (pan != 0.0 || panLane != null)) {
            audioError("pan_requires_stereo", "声像及其自动化需要双声道工程。")
        }
        if (gain != 0.0 || pan != 0.0 || gainLane != null || amplitudeLane != null || panLane != null) {
            val defaultAmp = dbAmplitude(gain)
            val output = File(folder, "fader-${newStudioId()}.wav")
            fun applyFader(pcm: LocalStudioPcm, first: Int) {
                for (local in 0 until pcm.frames.toInt()) {
                    val frame = first + local
                    if (local % 4096 == 0) ctx.checkCancelled()
                    val amp = amplitudeLane?.let { defaultAmp * it.at(frame, 1.0) }
                        ?: gainLane?.let { dbAmplitude(it.at(frame, gain)) } ?: defaultAmp
                    val balance = panLane?.at(frame, pan) ?: pan
                    val index = local * channels
                    for (channel in 0 until channels) {
                        val attenuation = if (channel == 0 && balance > 0 || channel == 1 && balance < 0) cos(balance * PI / 2) else 1.0
                        pcm.samples[index + channel] = (pcm.samples[index + channel] * amp * attenuation).toFloat()
                    }
                }
            }
            if (sparseRanges != null && effects.objects().all { it.getBoolean("bypass") }) {
                LocalStudioAudio.writeSparseWave(output, rate, channels, frames, ctx) { write ->
                    for ((start, end) in LocalStudioAudio.waveBlockRanges(sparseRanges, frames, chunk)) {
                        var first = start
                        LocalStudioAudio.stream(input, start, end - start, chunk, ctx::checkCancelled) { pcm ->
                            applyFader(pcm, first.toInt())
                            write(first, pcm.samples)
                            first += pcm.frames
                        }
                    }
                }
            } else {
                var first = 0
                LocalStudioAudio.writeStream(output, rate, channels, 32, ctx::checkCancelled) { append ->
                    LocalStudioAudio.stream(input, blockFrames = chunk, check = ctx::checkCancelled) { pcm ->
                        applyFader(pcm, first)
                        append(pcm.samples)
                        first += pcm.frames.toInt()
                    }
                }
            }
            input.delete()
            input = output
        }
        return input to JSONObject().put("effect_count", effects.length()).put("automation_block_frames", BLOCK)
    }

    private fun processBlock(ctx: LocalStudioJobContext, pcm: LocalStudioPcm, first: Long, frames: Int,
                             params: JSONObject, lanes: Map<String, Envelope>, effectId: String, processor: Processor,
                             mixEnvelope: Envelope?, mixDefault: Double, detector: FloatArray?) {
        for (local in 0 until frames) {
            val frame = first.toInt() + local
            if (frame % BLOCK == 0) {
                ctx.checkCancelled()
                processor.configure { name ->
                    val fallback = params.getDouble(name)
                    lanes["fx.$effectId.$name"]?.at(frame, fallback) ?: fallback
                }
            }
            val mix = mixEnvelope?.at(frame, mixDefault) ?: mixDefault
            processor.process(pcm.samples, local, frame, mix, detector)
        }
    }

    private class Biquad(channels: Int) {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private val z1 = DoubleArray(channels)
        private val z2 = DoubleArray(channels)

        fun configure(kind: String, rate: Int, hz: Double, q: Double, db: Double) {
            val omega = 2 * PI * hz / rate
            val c = cos(omega)
            val alpha = sin(omega) / (2 * q)
            val amp = 10.0.pow(db / 40)
            var a0 = 1 + alpha
            a1 = -2 * c
            a2 = 1 - alpha
            when (kind) {
                "lowpass" -> { b0 = (1 - c) / 2; b1 = 1 - c; b2 = b0 }
                "highpass" -> { b0 = (1 + c) / 2; b1 = -(1 + c); b2 = b0 }
                "peak_eq" -> {
                    b0 = 1 + alpha * amp; b1 = -2 * c; b2 = 1 - alpha * amp
                    a0 = 1 + alpha / amp; a2 = 1 - alpha / amp
                }
                else -> {
                    val plus = amp + 1
                    val minus = amp - 1
                    val beta = 2 * sqrt(amp) * alpha
                    val sign = if (kind == "high_shelf") 1.0 else -1.0
                    b0 = amp * (plus + sign * minus * c + beta)
                    b1 = -sign * 2 * amp * (minus + sign * plus * c)
                    b2 = amp * (plus + sign * minus * c - beta)
                    a0 = plus - sign * minus * c + beta
                    a1 = sign * 2 * (minus - sign * plus * c)
                    a2 = plus - sign * minus * c - beta
                }
            }
            b0 /= a0; b1 /= a0; b2 /= a0; a1 /= a0; a2 /= a0
        }

        fun sample(value: Double, channel: Int): Double {
            val out = b0 * value + z1[channel]
            z1[channel] = b1 * value - a1 * out + z2[channel]
            z2[channel] = b2 * value - a2 * out
            return out
        }
    }

    private class Processor(private val kind: String, private val rate: Int, private val channels: Int) {
        private val filter = Biquad(channels)
        private val wet = DoubleArray(channels)
        private val reverbLength = intArrayOf(29, 37, 43, 53).map { ms ->
            IntArray(channels) { channel -> max(1, rate * (ms + 2 * channel) / 1000) }
        }
        private val lines = when (kind) {
            "reverb" -> Array(reverbLength.size) { FloatArray(reverbLength[it].max() * channels) }
            "delay" -> arrayOf(FloatArray((rate * 2 + 1) * channels))
            else -> emptyArray()
        }
        private val dampState = DoubleArray(reverbLength.size * channels)
        private var level = 1.0
        private var threshold = 1.0
        private var ratio = 1.0
        private var attack = 0.0
        private var release = 0.0
        private var drive = 1.0
        private var width = 1.0
        private var feedback = .5
        private var damping = .5
        private var delay = 1
        private var lookahead = 0
        private var minGain = 0.0
        private val peakFrames = IntArray(if (kind == "limiter") rate / 50 + 2 else 0)
        private val peakValues = DoubleArray(peakFrames.size)
        private var peakStart = 0
        private var peakSize = 0
        private var peakThrough = -1

        fun configure(value: (String) -> Double) {
            when (kind) {
                "highpass", "lowpass" -> filter.configure(kind, rate, value("cutoff_frequency_hz"), .70710678, 0.0)
                "high_shelf", "low_shelf", "peak_eq" ->
                    filter.configure(kind, rate, value("cutoff_frequency_hz"), value("q"), value("gain_db"))
                "compressor", "sidechain_compressor", "gate", "deess" -> {
                    threshold = dbAmplitude(value("threshold_db"))
                    ratio = value("ratio")
                    attack = smoothing(value("attack_ms"))
                    release = smoothing(value("release_ms"))
                    if (kind == "deess") {
                        filter.configure("highpass", rate, value("frequency_hz"), .70710678, 0.0)
                        minGain = dbAmplitude(-value("max_reduction_db"))
                    }
                }
                "limiter" -> {
                    threshold = dbAmplitude(value("ceiling_db"))
                    release = smoothing(value("release_ms"))
                    lookahead = (value("lookahead_ms") * rate / 1000).roundToInt()
                }
                "reverb" -> {
                    feedback = .22 + .72 * value("room_size")
                    damping = value("damping") * .96
                    width = value("width")
                }
                "delay" -> { delay = (value("delay_seconds") * rate).roundToInt(); feedback = value("feedback") }
                "saturation" -> drive = dbAmplitude(value("drive_db"))
                "stereo" -> width = value("width")
            }
        }

        private fun smoothing(ms: Double) = exp(-1000 / (ms * rate))

        private fun peak(input: FloatArray, frame: Int): Double {
            var result = 0.0
            val index = frame * channels
            for (channel in 0 until channels) result = max(result, abs(input[index + channel].toDouble()))
            return result
        }

        private fun futurePeak(input: FloatArray, frame: Int): Double {
            val last = min(input.size / channels - 1, frame + lookahead)
            val capacity = peakFrames.size
            if (last < peakThrough) { peakStart = 0; peakSize = 0; peakThrough = frame - 1 }
            while (peakSize > 0 && peakFrames[peakStart] < frame) {
                peakStart = (peakStart + 1) % capacity
                peakSize--
            }
            for (f in max(frame, peakThrough + 1)..last) {
                val level = peak(input, f)
                while (peakSize > 0 && peakValues[(peakStart + peakSize - 1) % capacity] <= level) peakSize--
                val index = (peakStart + peakSize++) % capacity
                peakValues[index] = level
                peakFrames[index] = f
            }
            peakThrough = last
            return peakValues[peakStart]
        }

        fun beginBlock() { peakStart = 0; peakSize = 0; peakThrough = -1 }

        fun process(samples: FloatArray, local: Int, frame: Int, mix: Double, detector: FloatArray?) {
            val offset = local * channels
            when (kind) {
                "highpass", "lowpass", "high_shelf", "low_shelf", "peak_eq" -> {
                    for (c in 0 until channels) wet[c] = filter.sample(samples[offset + c].toDouble(), c)
                }
                "compressor", "sidechain_compressor", "gate", "deess", "limiter" -> {
                    val amplitude = when (kind) {
                        "limiter" -> futurePeak(samples, local)
                        "deess" -> {
                            var high = 0.0
                            for (c in 0 until channels) {
                                wet[c] = filter.sample(samples[offset + c].toDouble(), c)
                                high = max(high, abs(wet[c]))
                            }
                            high
                        }
                        else -> peak(detector ?: samples, local)
                    }
                    val desired = when (kind) {
                        "limiter" -> min(1.0, threshold / max(amplitude, 1e-20))
                        "gate" -> min(1.0, amplitude / threshold).pow(ratio - 1)
                        else -> max(minGain, max(1.0, amplitude / threshold).pow(1 / ratio - 1))
                    }
                    val coefficient = if (kind == "gate") {
                        if (desired > level) attack else release
                    } else if (desired < level) attack else release
                    level = desired + (level - desired) * coefficient
                    for (c in 0 until channels) wet[c] = if (kind == "deess") {
                        samples[offset + c] + wet[c] * (level - 1)
                    } else samples[offset + c] * level
                }
                "delay" -> {
                    val line = lines[0]
                    val length = line.size / channels
                    val write = frame % length * channels
                    val read = ((frame - delay) % length + length) % length * channels
                    for (c in 0 until channels) {
                        wet[c] = line[read + c].toDouble()
                        line[write + c] = (samples[offset + c] + wet[c] * feedback).toFloat()
                    }
                }
                "reverb" -> {
                    wet.fill(0.0)
                    for (i in lines.indices) {
                        for (c in 0 until channels) {
                            val line = lines[i]
                            val pos = (frame % reverbLength[i][c]) * channels + c
                            val echo = line[pos].toDouble()
                            val state = i * channels + c
                            dampState[state] = echo * (1 - damping) + dampState[state] * damping
                            line[pos] = (samples[offset + c] + dampState[state] * feedback).toFloat()
                            wet[c] += echo / lines.size
                        }
                    }
                    if (channels == 2) width()
                }
                "saturation" -> for (c in 0 until channels) wet[c] = tanh(samples[offset + c] * drive)
                "stereo" -> {
                    wet[0] = samples[offset].toDouble()
                    wet[1] = samples[offset + 1].toDouble()
                    width()
                }
            }
            for (c in 0 until channels) {
                val dry = samples[offset + c]
                val result = (dry + (wet[c] - dry) * mix).toFloat()
                if (!result.isFinite()) audioError("invalid_effect_output", "效果 $kind 输出了无效的采样。")
                samples[offset + c] = result
            }
        }

        private fun width() {
            val mid = (wet[0] + wet[1]) * .5
            val side = (wet[0] - wet[1]) * .5 * width
            wet[0] = mid + side
            wet[1] = mid - side
        }
    }
}
