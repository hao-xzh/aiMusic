package app.pipo.nativeapp.data.studio.local

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.random.Random

internal object LocalStudioMetering {
    val tools = setOf("measure_audio", "normalize_master", "analyze_render_audio")

    private const val absoluteGate = -70.0
    private const val offset = -0.691

    data class Wav(val rate: Int, val channels: Int, val frames: Long, val subtype: String)

    data class Source(val path: String, val file: File, val asset: JSONObject?, val wav: Wav, val start: Long, val count: Long) {
        val size = file.length()
        val modified = file.lastModified()
        fun identity() = JSONObject().put("size", size).put("mtime_ns", modified * 1_000_000L)
        fun verify() {
            if (file.length() != size || file.lastModified() != modified) {
                throw LocalStudioException("asset_file_changed", "计量期间素材发生变化，请重新导入。", repair = "reimport_asset")
            }
        }
    }

    suspend fun execute(tool: String, ctx: LocalStudioJobContext, args: JSONObject): JSONObject? = when (tool) {
        "measure_audio" -> ctx.result().put("measurement", measure(ctx, args)).also { ctx.progress(1.0, "音频计量完成") }
        "normalize_master" -> normalize(ctx, args)
        "analyze_render_audio" -> ctx.result()
            .put("measurement", measure(ctx, args))
            .put("model_review", JSONObject.NULL)
            .put("unavailable_capabilities", JSONArray().put("audio_model_review"))
            .put("next_action", "inspect_transition_measurements_and_listen")
            .put("warnings", JSONArray().put("手机端未配置音频听评模型；仅返回本地客观计量。"))
            .also { ctx.progress(1.0, "本地计量完成") }
        else -> null
    }

    fun number(args: JSONObject, key: String, low: Double, high: Double, default: Double? = null): Double {
        val raw = args.opt(key)
        val value = (raw as? Number)?.toDouble() ?: (if (raw == null) default else null)
        if (value == null || !value.isFinite() || value !in low..high) {
            throw LocalStudioException("invalid_argument", "参数 $key 必须在 $low 至 $high 之间。", JSONObject().put("field", key))
        }
        return value
    }

    fun integer(args: JSONObject, key: String, low: Long, high: Long, default: Long? = null): Long {
        val value = number(args, key, low.toDouble(), high.toDouble(), default?.toDouble())
        if (value != value.toLong().toDouble()) {
            throw LocalStudioException("invalid_argument", "参数 $key 必须是整数。", JSONObject().put("field", key))
        }
        return value.toLong()
    }

    fun requireSpace(ctx: LocalStudioJobContext, bytes: Long) {
        if (bytes > ctx.root.usableSpace) throw LocalStudioException("insufficient_storage", "制作目录可用空间不足。")
    }

    fun wavInfo(file: File): Wav {
        fun invalid(): Nothing = throw LocalStudioException("invalid_wav", "请选择包含完整 PCM 数据的单声道或双声道 WAV。")
        try {
            RandomAccessFile(file, "r").use { input ->
                fun four() = ByteArray(4).also(input::readFully).decodeToString()
                fun u16() = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
                fun u32() = Integer.reverseBytes(input.readInt()).toLong() and 0xffffffffL
                if (input.length() < 44 || four() != "RIFF") invalid()
                val end = u32() + 8
                if (end > input.length() || four() != "WAVE") invalid()
                var info: Wav? = null
                var alignment = 0
                var data = -1L
                var chunks = 0
                while (input.filePointer + 8 <= end && chunks++ < 1024) {
                    val kind = four()
                    val size = u32()
                    val payload = input.filePointer
                    if (size > end - payload) invalid()
                    if (kind == "fmt " && size >= 16) {
                        if (info != null) invalid()
                        var format = u16()
                        val channels = u16()
                        val rate = u32()
                        u32()
                        alignment = u16()
                        val depth = u16()
                        if (format == 0xfffe && size >= 40) {
                            input.seek(payload + 24)
                            format = u16()
                            val remainder = ByteArray(14).also(input::readFully)
                            if (!remainder.contentEquals(byteArrayOf(0, 0, 0, 0, 16, 0, -128, 0, 0, -86, 0, 56, -101, 113))) invalid()
                        }
                        val subtype = when {
                            format == 1 && depth == 8 -> "PCM_U8"
                            format == 1 && depth in setOf(16, 24, 32) -> "PCM_$depth"
                            format == 3 && depth == 32 -> "FLOAT"
                            format == 3 && depth == 64 -> "DOUBLE"
                            else -> invalid()
                        }
                        if (channels !in 1..2 || rate !in 8000L..384000L || alignment != channels * (depth / 8)) invalid()
                        info = Wav(rate.toInt(), channels, 0, subtype)
                    } else if (kind == "data") {
                        if (data >= 0) invalid()
                        data = size
                    }
                    if (info != null && data >= 0) break
                    input.seek(payload + size + (size and 1L))
                }
                val format = info ?: invalid()
                if (data <= 0 || data % alignment != 0L) invalid()
                return format.copy(frames = data / alignment)
            }
        } catch (_: java.io.EOFException) {
            invalid()
        }
    }

    fun source(ctx: LocalStudioJobContext, args: JSONObject): Source {
        val id = args.opt("asset_id")?.takeUnless { it == JSONObject.NULL }
        val render = args.opt("path")?.takeUnless { it == JSONObject.NULL }
        if ((id == null) == (render == null) || (id != null && id !is String) ||
            (render != null && (render !is String || !render.startsWith("renders/") || !safeEntry(render)))) {
            throw LocalStudioException("invalid_metering_source", "请选择一个工程素材或渲染目录中的 WAV 路径。")
        }
        val asset = (id as? String)?.let(ctx::asset)
        val path = asset?.getString("path") ?: render as String
        val file = ctx.file(path)
        if (file != File(ctx.root.canonicalFile, path).absoluteFile) {
            throw LocalStudioException("invalid_metering_source", "计量路径不能通过符号链接重定向。")
        }
        val wav = wavInfo(file)
        if (asset != null && (asset.getLong("frames") != wav.frames || asset.getInt("channels") != wav.channels || asset.getInt("sample_rate") != wav.rate)) {
            throw LocalStudioException("asset_file_changed", "WAV 格式或帧数与登记素材不一致。", repair = "reimport_asset")
        }
        val start = integer(args, "start_frame", 0, wav.frames - 1, 0)
        val count = integer(args, "frame_count", 1, wav.frames - start, wav.frames - start)
        return Source(path, file, asset, wav, start, count).also { source ->
            val recorded = asset?.optJSONObject("metadata")?.optJSONObject("file_identity")
            if (recorded != null && (recorded.optLong("size", source.size) != source.size ||
                    recorded.optLong("mtime_ns", source.modified * 1_000_000L) / 1_000_000L != source.modified)) {
                throw LocalStudioException("asset_file_changed", "WAV 文件身份与登记素材不一致。", repair = "reimport_asset")
            }
        }
    }

    fun safeEntry(name: String): Boolean =
        name.length in 1..4096 && '\\' !in name && '\u0000' !in name && ':' !in name &&
            name.split('/').none { it.isEmpty() || it == "." || it == ".." }

    fun asset(id: String, relative: String, wav: Wav, name: String, metadata: JSONObject): JSONObject =
        JSONObject().put("id", id).put("path", relative).put("sample_rate", wav.rate).put("channels", wav.channels)
            .put("frames", wav.frames).put("name", name).put("metadata", metadata)

    fun registration(asset: JSONObject) = JSONObject().put("type", "register_asset").put("asset", asset)

    fun measure(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val input = source(ctx, args)
        val threshold = number(args, "silence_threshold_dbfs", -120.0, -20.0, -60.0)
        val minQuiet = number(args, "silence_min_seconds", 0.01, 30.0, 0.2)
        return meter(ctx, input, threshold, minQuiet)
    }

    private data class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
        fun state() = State(this)

        class State(private val c: Biquad) {
            private var z1 = 0.0
            private var z2 = 0.0
            fun apply(x: Double): Double {
                val y = x * c.b0 + z1
                z1 = x * c.b1 - y * c.a1 + z2
                z2 = x * c.b2 - y * c.a2
                return y
            }
        }
    }

    // BS.1770 K weighting: the head shelf and RLB high pass, recalculated at the PCM rate.
    private fun shelf(rate: Int): Biquad {
        val k = tan(PI * 1681.974450955533 / rate)
        val q = 0.7071752369554196
        val vh = 10.0.pow(3.999843853973347 / 20)
        val vb = vh.pow(0.4996667741545416)
        val a0 = 1 + k / q + k * k
        return Biquad((vh + vb * k / q + k * k) / a0, 2 * (k * k - vh) / a0,
            (vh - vb * k / q + k * k) / a0, 2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
    }

    private fun rlb(rate: Int): Biquad {
        val k = tan(PI * 38.13547087602444 / rate)
        val q = 0.5003270373238773
        val a0 = 1 + k / q + k * k
        return Biquad(1.0, -2.0, 1.0, 2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
    }

    private const val radius = 12
    private val phases = Array(3) { phase ->
        DoubleArray(radius * 2) { tap ->
            val x = tap - (radius - 1) - (phase + 1) / 4.0
            sin(PI * x) / (PI * x) * (0.42 + 0.5 * cos(PI * x / radius) + 0.08 * cos(2 * PI * x / radius))
        }.let { kernel -> val sum = kernel.sum(); DoubleArray(kernel.size) { kernel[it] / sum } }
    }

    private fun lufs(energy: Double) = offset + 10 * log10(energy)
    private fun db(amplitude: Double): Any = if (amplitude > 0) 20 * log10(amplitude) else JSONObject.NULL

    private fun percentile(sorted: List<Double>, p: Double): Double {
        val index = p * (sorted.size - 1)
        val lower = index.toInt()
        return sorted[lower] + (sorted[min(lower + 1, sorted.lastIndex)] - sorted[lower]) * (index - lower)
    }

    // Shared streaming BS.1770/true-peak accumulator. Only window statistics and a FIR ring are retained.
    internal class PcmMeter(
        val rate: Int,
        val channels: Int,
        private val channelWeights: DoubleArray = DoubleArray(channels) { 1.0 },
        private val expectedFrames: Long? = null,
        private val startFrame: Long = 0,
        threshold: Double = -60.0,
        minQuiet: Double = 0.2,
        private val collectTimeline: Boolean = false,
    ) {
        val energy = DoubleArray(channels)
        val sum = DoubleArray(channels)
        val samplePeak = DoubleArray(channels)
        private val shelf = Array(channels) { shelf(rate).state() }
        private val rlb = Array(channels) { rlb(rate).state() }
        private val absoluteEnergy = 10.0.pow((absoluteGate - offset) / 10.0)
        private val hop = (rate / 10.0).roundToInt()
        // Gating and percentile calculations retain window statistics, not PCM.
        private val windowCount = expectedFrames?.div(hop) ?: 0L
        private val heap = Runtime.getRuntime()
        private val workingBytes = minOf(heap.maxMemory() / 4, heap.maxMemory() - (heap.totalMemory() - heap.freeMemory()))
        init {
            require(rate in 8000..384000 && channels in 1..32)
            require(channelWeights.size == channels && channelWeights.all { it.isFinite() && it >= 0 })
            requireWindowBudget(windowCount)
        }
        private fun requireWindowBudget(count: Long) {
            if (count > workingBytes / 96) {
                throw LocalStudioException("metering_memory_budget", "响度统计超出手机当前内存，请缩短选区。",
                    repair = "reduce_frame_range")
            }
        }
        private val levelFrames = JSONArray()
        private val momentaryLevels = JSONArray()
        private val shortLevels = JSONArray()
        val levelTimeline = JSONObject().put("end_frames", levelFrames)
            .put("momentary_lufs", momentaryLevels).put("short_term_lufs", shortLevels)
        private val timelineEvery = maxOf(5, kotlin.math.ceil(windowCount / 240.0).toInt())
        private fun reportTimeline(momentary: Double, short: Double?) {
            if (!collectTimeline || chunk % timelineEvery != 0) return
            fun rounded(power: Double?): Any = power?.takeIf { it > 0 }?.let { kotlin.math.round(lufs(it) * 100) / 100 } ?: JSONObject.NULL
            levelFrames.put(startFrame + frame + 1)
            momentaryLevels.put(rounded(momentary))
            shortLevels.put(rounded(short))
        }
        private val chunks = DoubleArray(30)
        private val blocks = ArrayList<Double>()
        val shorts = ArrayList<Double>()
        private var weighted = 0.0
        private var chunk = 0
        private var cross = 0.0
        private val quietLimit = 10.0.pow(threshold / 20)
        private val quietFrames = max(1, (minQuiet * rate).roundToInt())
        private var quietStart = -1L
        var silenceTotal = 0L
        var silenceRuns = 0
        val examples = JSONArray()
        private fun finishQuiet(frame: Long) {
            if (quietStart >= 0 && frame - quietStart >= quietFrames) {
                val count = frame - quietStart
                silenceTotal += count
                silenceRuns++
                if (examples.length() < 16) examples.put(JSONObject().put("start_frame", startFrame + quietStart).put("frame_count", count))
            }
            quietStart = -1L
        }

        var truePeak = 0.0
        private val ringMask = 31
        private val ring = FloatArray((ringMask + 1) * channels)
        private fun fractionalPeak(frame: Long, totalFrames: Long) {
            val first = frame - (radius - 1)
            val lastTap = min(radius * 2L, totalFrames - first).toInt()
            val firstTap = max(0L, -first).toInt()
            for (ch in 0 until channels) for (kernel in phases) {
                var value = 0.0
                for (tap in firstTap until lastTap) {
                    val at = ((first + tap).toInt() and ringMask) * channels + ch
                    value += kernel[tap] * ring[at]
                }
                truePeak = max(truePeak, abs(value))
            }
        }

        var frame = 0L
            private set
        var integrated: Double? = null
            private set
        var gateEnergy = 0.0
            private set
        var lra: Double? = null
            private set
        var correlation: Double? = null
            private set

        fun consume(block: LocalStudioPcm, check: () -> Unit) {
            if (block.sampleRate != rate || block.channels != channels || block.samples.size % channels != 0) {
                throw LocalStudioException("metering_format_mismatch", "计量期间 PCM 格式发生变化。")
            }
            val samples = block.samples
            for (local in 0 until block.frames.toInt()) {
                if (local % 4096 == 0) check()
                val base = local * channels
                val slot = (frame.toInt() and ringMask) * channels
                var framePeak = 0.0
                for (ch in 0 until channels) {
                    val x = samples[base + ch].toDouble()
                    if (!x.isFinite()) throw LocalStudioException("invalid_pcm", "音频含非有限 PCM 采样。")
                    ring[slot + ch] = samples[base + ch]
                    val amp = abs(x)
                    framePeak = max(framePeak, amp)
                    samplePeak[ch] = max(samplePeak[ch], amp)
                    sum[ch] += x
                    energy[ch] += x * x
                    val y = rlb[ch].apply(shelf[ch].apply(x))
                    weighted += y * y * channelWeights[ch]
                }
                truePeak = max(truePeak, framePeak)
                if (frame >= radius) fractionalPeak(frame - radius, frame + 1)
                if (channels == 2) cross += samples[base].toDouble() * samples[base + 1]
                if (framePeak <= quietLimit) {
                    if (quietStart < 0) quietStart = frame
                } else if (quietStart >= 0) finishQuiet(frame)

                if ((frame + 1) % hop == 0L) {
                    chunks[chunk % chunks.size] = weighted
                    weighted = 0.0
                    chunk++
                    requireWindowBudget(chunk.toLong())
                    if (chunk >= 4) {
                        val e = (1..4).sumOf { chunks[(chunk - it) % chunks.size] } / (4 * hop)
                        if (e >= absoluteEnergy) blocks += e
                        reportTimeline(e, if (chunk >= 30) chunks.sum() / (30 * hop) else null)
                    }
                    if (chunk >= 30 && chunk % 10 == 0) shorts += chunks.sum() / (30 * hop)
                }
                frame++
            }
        }

        fun finish(check: () -> Unit) {
            val frames = frame
            if (frames == 0L || expectedFrames != null && frames != expectedFrames) {
                throw LocalStudioException("metering_format_mismatch", "解码帧数与计量范围不一致。")
            }
            for (last in max(0L, frames - radius) until frames) fractionalPeak(last, frames)
            finishQuiet(frames)

            check()
            val relativeEnergy = if (blocks.isEmpty()) absoluteEnergy else blocks.average() * 0.1
            gateEnergy = max(absoluteEnergy, relativeEnergy)
            val gated = blocks.filter { it >= gateEnergy }
            integrated = if (gated.isEmpty()) null else lufs(gated.average())
            val shortAbsolute = shorts.filter { it >= absoluteEnergy }
            lra = if (shortAbsolute.isEmpty()) null else {
                val gate = max(absoluteEnergy, shortAbsolute.average() * 0.01)
                val values = shortAbsolute.filter { it >= gate }.map(::lufs).sorted()
                percentile(values, 0.95) - percentile(values, 0.10)
            }

            val centered = DoubleArray(channels) { energy[it] - sum[it] * sum[it] / frames }
            correlation = if (channels == 2 && centered.all { it > 0 }) {
                ((cross - sum[0] * sum[1] / frames) / sqrt(centered[0] * centered[1])).coerceIn(-1.0, 1.0)
            } else null
            check()
        }
    }

    private fun meter(ctx: LocalStudioJobContext, src: Source, threshold: Double, minQuiet: Double,
                      shortTerm: ((List<Double>) -> Unit)? = null): JSONObject {
        val rate = src.wav.rate
        val channels = src.wav.channels
        val frames = src.count
        val measurement = PcmMeter(rate, channels, expectedFrames = frames, startFrame = src.start,
            threshold = threshold, minQuiet = minQuiet, collectTimeline = true)
        LocalStudioAudio.stream(src.file, src.start, src.count, check = ctx::checkCancelled) { block ->
            measurement.consume(block, ctx::checkCancelled)
        }
        measurement.finish(ctx::checkCancelled)
        return with(measurement) {
            val warnings = JSONArray().put("真峰值为 4 倍窗化 sinc FIR 估计；高频与区间边界可与校准仪表读数不同。")
            if (integrated == null) warnings.put("区间不足 400 毫秒或没有通过绝对门限的响度窗口。")
            if (lra == null) warnings.put("区间不足 3 秒或没有通过门限的短时响度窗口，无法计算响度范围。")

            src.verify()
            shortTerm?.invoke(shorts)
            JSONObject()
                .put("source", JSONObject().put("path", src.path).put("asset_id", src.asset?.optString("id") ?: JSONObject.NULL)
                    .put("file_identity", src.identity()))
                .put("format", JSONObject().put("sample_rate", rate).put("channels", channels).put("frames", src.wav.frames)
                    .put("container", "WAV").put("subtype", src.wav.subtype))
                .put("range", JSONObject().put("start_frame", src.start).put("end_frame_exclusive", src.start + frames)
                    .put("frame_count", frames).put("start_seconds", src.start.toDouble() / rate).put("duration_seconds", frames.toDouble() / rate))
                .put("backend", JSONObject().put("name", "android_local_pcm")
                    .put("integrated_method", "BS.1770 K weighting; 400 ms / 100 ms; absolute -70 LUFS and relative -10 LU")
                    .put("lra_method", "EBU R128; 3 s / 1 s; absolute -70 LUFS and relative -20 LU; percentiles 10/95")
                    .put("true_peak_method", "4x Blackman-windowed sinc, 24 taps per fractional phase, zero padded"))
                .put("level_timeline", levelTimeline)
                .put("level_timeline_note", "400ms momentary / 3s short-term windows ending at absolute source coordinates; at most 240 sampled points. Natural level changes are observations, not automatic quality failures. For detailed seams, measure a short start_frame/frame_count range.")
                .put("integrated_lufs", integrated ?: JSONObject.NULL)
                .put("loudness_gate_lufs", if (integrated != null) lufs(gateEnergy) else JSONObject.NULL)
                .put("loudness_range_lu", lra ?: JSONObject.NULL)
                .put("true_peak_dbtp", db(truePeak))
                .put("rms_dbfs", db(sqrt(energy.sum() / (channels.toDouble() * frames))))
                .put("rms_per_channel_dbfs", JSONArray(energy.map { db(sqrt(it / frames)) }))
                .put("sample_peak_per_channel_dbfs", JSONArray(samplePeak.map(::db)))
                .put("dc_offset_per_channel_full_scale", JSONArray(sum.map { it / frames }))
                .put("stereo_correlation", correlation ?: JSONObject.NULL)
                .put("silence", JSONObject().put("threshold_dbfs", threshold).put("minimum_run_seconds", minQuiet)
                    .put("frames", silenceTotal).put("seconds", silenceTotal.toDouble() / rate)
                    .put("fraction", silenceTotal.toDouble() / frames).put("run_count", silenceRuns).put("first_runs", examples)
                    .put("method", "all_channels_peak_below_or_equal_threshold"))
                .put("warnings", warnings)
        }
    }

    fun normalize(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val targetLufs = number(args, "target_lufs", -70.0, -5.0)
        val targetPeak = number(args, "target_true_peak_dbtp", -9.0, 0.0)
        val targetLra = number(args, "target_lra_lu", 1.0, 50.0)
        val depth = integer(args, "bit_depth", 16, 24, 24).toInt()
        if (depth !in setOf(16, 24)) throw LocalStudioException("invalid_master_bit_depth", "母带 WAV 位深必须为 16 或 24。")
        val dither = args.optString("dither", "triangular")
        val preferLinear = args.opt("prefer_linear") ?: true
        if (dither !in setOf("none", "rectangular", "triangular", "triangular_hp") || preferLinear !is Boolean) {
            throw LocalStudioException("invalid_master_mode", "抖动方法或线性归一化选项无效。")
        }
        val threshold = number(args, "silence_threshold_dbfs", -120.0, -20.0, -60.0)
        val minQuiet = number(args, "silence_min_seconds", 0.01, 30.0, 0.2)
        val input = source(ctx, args)
        val rate = integer(args, "sample_rate", 8000, 192000, input.wav.rate.coerceAtMost(192000).toLong()).toInt()
        val expectedFrames = (input.count * rate.toDouble() / input.wav.rate).roundToLong().coerceAtLeast(1)
        val channels = input.wav.channels
        requireSpace(ctx, expectedFrames * channels * ((depth / 8) + if (rate == input.wav.rate) 0 else 4) + 8192)

        ctx.progress(0.08, "测量源音频")
        var shortTerm = emptyList<Double>()
        val before = meter(ctx, input, threshold, minQuiet) { shortTerm = it }
        val sourceLufs = before.optDouble("integrated_lufs")
        val sourcePeak = before.optDouble("true_peak_dbtp")
        if (!sourceLufs.isFinite() || !sourcePeak.isFinite()) {
            throw LocalStudioException("unmeasurable_master_source", "源音频未获得有效的响度和真峰值读数。", repair = "select_audible_range_or_adjust_source_gain")
        }
        val gain = targetLufs - sourceLufs
        val ceiling = targetPeak - 0.30
        val sourceRange = before.optDouble("loudness_range_lu")
        if (!sourceRange.isFinite()) {
            throw LocalStudioException("master_target_unverifiable", "源选区没有可复测的 3 秒短时响度窗口。",
                repair = "select_longer_audible_range")
        }
        val knee = sourceLufs - 12.0
        var compression = if (sourceRange > targetLra + 0.5) (1 - targetLra / sourceRange).coerceIn(0.0, 0.95) else 0.0
        var limited = !preferLinear || sourcePeak + gain > ceiling || compression > 0.0
        val id = newStudioId()
        val relative = "renders/master-$id/master.wav"
        val file = ctx.file(relative, false)
        val resampled = File(file.parentFile, ".resampled.wav")
        var published = false
        try {
            if (file.parentFile?.mkdirs() != true) throw LocalStudioException("master_output_directory_failed", "无法创建新的母带输出目录。")
            val processFile = if (rate == input.wav.rate) input.file else {
                ctx.progress(0.25, "按目标采样率转换母带选区")
                resample(ctx, input, resampled, rate, expectedFrames)
                input.verify()
                resampled
            }
            val processStart = if (processFile == input.file) input.start else 0L
            var gainDb = gain + 12 * compression
            var limiterCeiling = ceiling
            var verification = JSONObject()
            repeat(4) { attempt ->
                ctx.progress(0.36 + attempt * 0.14, if (attempt == 0) "归一化并编码 PCM" else "根据编码复测调整增益")
                val multiplier = 10.0.pow(gainDb / 20)
                val limit = 10.0.pow(limiterCeiling / 20)
                val release = exp(-1.0 / (rate * 0.08))
                val step = 2.0.pow(1 - depth)
                val random = Random(0)
                val lastNoise = DoubleArray(channels)
                var envelope = 1.0
                val compressor = shortTerm.map { power ->
                    val reduction = if (power > 0 && compression > 0) (lufs(power) - knee).coerceIn(0.0, 36.0) * compression else 0.0
                    10.0.pow(-reduction / 20)
                }
                var position = 0L
                if (file.exists() && !file.delete()) throw LocalStudioException("master_publish_failed", "无法替换本次母带候选文件。")
                LocalStudioAudio.writeStream(file, rate, channels, depth, check = ctx::checkCancelled) { append ->
                    LocalStudioAudio.stream(processFile, processStart, expectedFrames, check = ctx::checkCancelled) { pcm ->
                        for (frame in 0 until pcm.frames.toInt()) {
                            val i = frame * channels
                            val compressionGain = if (compression > 0.0 && compressor.isNotEmpty()) {
                                val t = (position.toDouble() / rate - 1.5).coerceIn(0.0, compressor.lastIndex.toDouble())
                                val left = t.toInt()
                                compressor[left] + (compressor[min(left + 1, compressor.lastIndex)] - compressor[left]) * (t - left)
                            } else 1.0
                            position++
                            val frameGain = multiplier * compressionGain
                            if (limited) {
                                var peak = 0.0
                                for (ch in 0 until channels) peak = max(peak, abs(pcm.samples[i + ch].toDouble()) * frameGain)
                                val wanted = if (peak > limit) limit / peak else 1.0
                                envelope = min(wanted, 1 - (1 - envelope) * release)
                            }
                            for (ch in 0 until channels) {
                                val noise = when (dither) {
                                    "rectangular" -> random.nextDouble() - 0.5
                                    "triangular" -> random.nextDouble() - random.nextDouble()
                                    "triangular_hp" -> {
                                        val next = random.nextDouble() - 0.5
                                        (next - lastNoise[ch]).also { lastNoise[ch] = next }
                                    }
                                    else -> 0.0
                                }
                                pcm.samples[i + ch] = (pcm.samples[i + ch] * frameGain * envelope + noise * step).toFloat()
                            }
                        }
                        append(pcm.samples)
                    }
                }
                val actual = wavInfo(file)
                if (actual.rate != rate || actual.channels != channels || actual.subtype != "PCM_$depth" ||
                    abs(actual.frames - expectedFrames) > 1) {
                    throw LocalStudioException("master_format_mismatch", "编码后 WAV 的采样率、位深、声道或帧数不符合请求。")
                }
                val actualSource = Source(relative, file, JSONObject().put("id", id), actual, 0, actual.frames)
                val after = meter(ctx, actualSource, threshold, minQuiet)
                val loudnessDelta = after.optDouble("integrated_lufs") - targetLufs
                val peakOver = after.optDouble("true_peak_dbtp") - targetPeak
                val range = after.optDouble("loudness_range_lu")
                val rangeOver = range - targetLra
                verification = JSONObject().put("loudness_delta_lu", finiteOrNull(loudnessDelta))
                    .put("true_peak_over_ceiling_db", finiteOrNull(peakOver)).put("lra_over_ceiling_lu", finiteOrNull(rangeOver))
                    .put("loudness_tolerance_lu", 0.5).put("true_peak_readout_tolerance_db", 0.0).put("lra_tolerance_lu", 0.5)
                    .put("lra_verified", range.isFinite()).put("remeasured_quantized_wav", true)
                if (abs(loudnessDelta) <= 0.5 && peakOver <= 0.0 && rangeOver <= 0.5) {
                    val processing = JSONObject().put("target_lufs", targetLufs).put("target_true_peak_dbtp", targetPeak)
                        .put("target_lra_lu", targetLra).put("limiter_ceiling_dbtp", limiterCeiling)
                        .put("sample_rate", rate).put("bit_depth", depth).put("dither", dither).put("prefer_linear", preferLinear)
                        .put("normalization_mode", if (limited) "dynamic" else "linear")
                        .put("passes", 2).put("encoding_attempts", attempt + 1)
                        .put("resampling_headroom_db", targetPeak - limiterCeiling)
                        .put("short_term_compression", compression)
                        .put("loudness_change_lu", after.getDouble("integrated_lufs") - sourceLufs)
                        .put("true_peak_change_db", after.getDouble("true_peak_dbtp") - sourcePeak)
                        .put("lra_change_lu", finiteOrNull(range - before.optDouble("loudness_range_lu")))
                    val mastering = JSONObject().put("source", before.getJSONObject("source")).put("range", before.getJSONObject("range"))
                        .put("processing", processing).put("verification", verification).put("before", before).put("after", after)
                    input.verify()
                    val derived = asset(id, relative, actual, "母带", JSONObject().put("mastering", mastering)
                        .put("file_identity", actualSource.identity()))
                    ctx.progress(1.0, "量化后的母带已复测，等待应用工程变更")
                    published = true
                    return ctx.result(JSONArray().put(registration(derived)), JSONArray().put(relative)).put("asset", derived)
                        .put("before", before).put("after", after).put("processing", processing).put("verification", verification)
                }
                if (!loudnessDelta.isFinite() || !peakOver.isFinite() || !rangeOver.isFinite()) {
                    throw LocalStudioException("master_target_unverifiable", "编码后的响度、真峰值或动态范围无法完整复测。", verification,
                        "select_longer_audible_range")
                }
                if (peakOver > 0.0) {
                    limited = true
                    limiterCeiling -= peakOver + 0.15
                }
                val extraCompression = if (rangeOver > 0.5) {
                    min(0.95 - compression, (rangeOver / max(1.0, sourceRange)).coerceIn(0.10, 0.35))
                } else 0.0
                compression += extraCompression
                if (extraCompression > 0.0) limited = true
                gainDb = (gainDb - loudnessDelta.coerceIn(-6.0, 6.0) + 12 * extraCompression).coerceIn(-80.0, 48.0)
            }
            throw LocalStudioException("master_target_missed", "量化后未达到响度、真峰值或动态范围目标，母带候选未发布。", verification,
                "adjust_master_targets_or_source_dynamics")
        } finally {
            resampled.delete()
            if (!published) {
                file.delete()
                file.parentFile?.delete()
            }
        }
    }

    private fun finiteOrNull(value: Double): Any = if (value.isFinite()) value else JSONObject.NULL
    private fun resample(ctx: LocalStudioJobContext, input: Source, output: File, rate: Int, frames: Long) {
        val actual = LocalStudioAudio.writeStream(output, rate, input.wav.channels, check = ctx::checkCancelled) { append ->
            LocalStudioAudio.streamWaveResampled(input.file, rate, input.start, input.count, check = ctx::checkCancelled) { pcm ->
                append(pcm.samples)
            }
        }
        if (actual != frames) throw LocalStudioException("master_format_mismatch", "采样率转换后的帧数与选区不一致。")
    }
}
