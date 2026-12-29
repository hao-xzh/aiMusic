package app.pipo.nativeapp.data.studio.local

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln1p
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

internal object LocalStudioAnalysis {
    val tools = setOf("analyze_audio", "correct_analysis")

    suspend fun execute(tool: String, ctx: LocalStudioJobContext, args: JSONObject): JSONObject? = when (tool) {
        "analyze_audio" -> analyze(ctx, args)
        "correct_analysis" -> correct(ctx, args)
        else -> null
    }

    private const val SILENCE_DB = -55.0
    private val quietPower = 10.0.pow(SILENCE_DB / 10)
    private val pitchNames = listOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
    private val corrections = setOf("bpm", "key", "sections", "beats")

    private fun analyze(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val asset = ctx.asset(args.optString("asset_id"))
        val file = LocalStudioMedia.assetFile(ctx, asset)
        val range = studioRange(asset, args)
        val rate = asset.getInt("sample_rate")
        val channels = asset.getInt("channels")
        val source = source(asset, range)
        val previousAnalysis = asset.metadata().optJSONObject("analysis")
        val identity = JSONObject().put("size", file.length()).put("mtime_ms", file.lastModified())
        if (args.studioBoolean("reuse_existing", true) && previousAnalysis != null &&
            previousAnalysis.optInt("cache_version") == 1 &&
            previousAnalysis.optJSONObject("source")?.let { matchesSource(it, source) } == true &&
            previousAnalysis.optJSONObject("file_identity")?.optLong("size") == file.length() &&
            previousAnalysis.optJSONObject("file_identity")?.optLong("mtime_ms") == file.lastModified()) {
            ctx.progress(1.0, "复用同一音源和选区的分析")
            return ctx.result().put("analysis", previousAnalysis).put("source", source)
                .put("units", previousAnalysis.getJSONObject("units")).put("reused", true)
        }
        val analysis = measure(rate, channels, range, source,
            read = { start, count -> LocalStudioMedia.readRegistered(asset, file, start, count) },
            check = ctx::checkCancelled, progress = ctx::progress,
            validateSource = { LocalStudioMedia.assetFile(ctx, asset) })
            .put("cache_version", 1).put("file_identity", identity)
        if (previousAnalysis != null && previousAnalysis.optJSONObject("source")?.let { matchesSource(it, source) } == true) {
            for (field in corrections) {
                val value = previousAnalysis.optJSONObject(field)
                if (value?.optString("method") == "user_corrected") analysis.put(field, value)
            }
        }
        ctx.progress(1.0, "分析完成，候选待人工确认")
        return result(ctx, asset, analysis).put("reused", false)
    }

    /** Pure acoustic measurement; callers own source identity, decoding and persistence. */
    internal fun measure(
        rate: Int, channels: Int, range: StudioSourceRange, source: JSONObject,
        read: (Long, Long) -> LocalStudioPcm, check: () -> Unit,
        progress: (Double, String) -> Unit, validateSource: () -> Unit = {},
    ): JSONObject {
        if (rate !in 8000..192_000 || channels !in 1..8) {
            throw LocalStudioException("analysis_format_unsupported", "分析支持 8–192 kHz、1–8 声道。")
        }
        val hop = maxOf(1, (rate * .02).roundToInt())
        val width = hop * 4
        val stepCount = 1 + (range.count - 1) / hop
        val heap = Runtime.getRuntime()
        val workingBytes = minOf(heap.maxMemory() / 4, heap.maxMemory() - (heap.totalMemory() - heap.freeMemory()))
        // Cover feature arrays, spectral windows and the boxed candidates built from them.
        val windowBytes = (47L * hop + width) * channels * Float.SIZE_BYTES
        if (stepCount > Int.MAX_VALUE / 512 || stepCount > (workingBytes - windowBytes) / 512) {
            throw LocalStudioException("analysis_memory_budget", "分析特征超出手机当前内存，请缩短选区。")
        }
        val steps = stepCount.toInt()
        val fftSize = Integer.highestOneBit(width * 2 - 1) * 2
        val fft = StudioFft(fftSize)
        val window = DoubleArray(width) { .5 - .5 * cos(2 * PI * it / width) }
        val normalizer = channels * window.sum()
        val energy = DoubleArray(steps)
        val flux = DoubleArray(steps)
        val chroma = Array(steps) { DoubleArray(12) }
        val peak = DoubleArray(channels)
        val sum = DoubleArray(channels)
        val square = DoubleArray(channels)
        val spectrum = DoubleArray(fftSize / 2 + 1)
        val previous = DoubleArray(spectrum.size)
        val binHz = rate.toDouble() / fftSize
        val fluxBins = maxOf(1, ceil(35 / binHz).toInt())..minOf(spectrum.lastIndex, (10_000 / binHz).toInt())
        val toneBins = maxOf(1, ceil(65 / binHz).toInt())..minOf(spectrum.lastIndex - 1, (3_500 / binHz).toInt())
        var step = 0
        while (step < steps) {
            val first = step
            val end = minOf(steps, first + 48)
            val offset = first.toLong() * hop
            val count = minOf(range.count - offset, (end - first - 1L) * hop + width)
            val pcm = read(range.start + offset, count)
            while (step < end) {
                check()
                val local = (step - first) * hop
                val frames = minOf(hop, pcm.frames.toInt() - local)
                var power = 0.0
                for (frame in local until local + frames) {
                    for (channel in 0 until channels) {
                        val value = pcm.samples[frame * channels + channel].toDouble()
                        peak[channel] = maxOf(peak[channel], abs(value))
                        sum[channel] += value
                        square[channel] += value * value
                        power += value * value
                    }
                }
                energy[step] = power / (frames * channels)
                spectrum.fill(0.0)
                for (channel in 0 until channels) {
                    fft.real.fill(0.0)
                    fft.imaginary.fill(0.0)
                    for (frame in 0 until minOf(width, pcm.frames.toInt() - local)) {
                        fft.real[frame] = pcm.samples[(local + frame) * channels + channel] * window[frame]
                    }
                    fft.transform()
                    for (bin in spectrum.indices) {
                        val real = fft.real[bin]
                        val imaginary = fft.imaginary[bin]
                        spectrum[bin] += sqrt(real * real + imaginary * imaginary) / normalizer
                    }
                }
                for (bin in fluxBins) {
                    val logged = ln1p(40 * spectrum[bin])
                    if (step > 0) flux[step] += maxOf(0.0, logged - previous[bin])
                    previous[bin] = logged
                }
                for (bin in toneBins) {
                    val value = spectrum[bin]
                    if (value > spectrum[bin - 1] && value >= spectrum[bin + 1]) {
                        val frequency = bin * binHz
                        val pitchClass = (69 + 12 * log2(frequency / 440.0)).roundToInt().mod(12)
                        chroma[step][pitchClass] += value / sqrt(frequency)
                    }
                }
                step++
            }
            progress(.05 + .75 * step / steps, "读取源帧并分析频谱")
        }
        validateSource()
        val measurements = JSONObject()
            .put("sample_peak_linear", JSONArray(peak.toList()))
            .put("sample_peak_dbfs", JSONArray(peak.map { db(it * it) }))
            .put("rms_dbfs", db(square.sum() / range.count / channels))
            .put("channel_rms_dbfs", JSONArray(square.map { db(it / range.count) }))
            .put("dc_offset_linear", JSONArray(sum.map { it / range.count }))
        fun frame(index: Int) = range.start + minOf(index.toLong() * hop, range.count)
        val energyBins = minOf(steps, 512)
        val curve = JSONArray()
        for (bin in 0 until energyBins) {
            val first = bin * steps / energyBins
            val last = (bin + 1) * steps / energyBins
            var power = 0.0
            for (index in first until last) power += energy[index] * (frame(index + 1) - frame(index))
            curve.put(interval(frame(first), frame(last), rate).put("rms_dbfs", db(power / (frame(last) - frame(first)))))
        }
        val silence = mutableListOf<JSONObject>()
        var quietFrom = -1
        for (index in 0..steps) {
            if (index < steps && energy[index] <= quietPower) {
                if (quietFrom < 0) quietFrom = index
            } else if (quietFrom >= 0) {
                if (frame(index) - frame(quietFrom) >= rate * .2) silence.add(interval(frame(quietFrom), frame(index), rate))
                quietFrom = -1
            }
        }
        val (onsets, bpm, beats) = rhythm(flux, hop, width, range, rate, check)
        fun chromaBetween(first: Int, last: Int): DoubleArray {
            val total = DoubleArray(12)
            for (i in first until last) if (energy[i] > quietPower) {
                for (pitch in total.indices) total[pitch] += chroma[i][pitch]
            }
            return total
        }
        val chords = mutableListOf<JSONObject>()
        val chordStep = maxOf(1, (2.0 * rate / hop).roundToInt())
        for (first in 0 until steps step chordStep) {
            check()
            val last = minOf(steps, first + chordStep)
            val label = harmony(chromaBetween(first, last), chord = true)
            if (!label.isNull("value")) {
                label.put("source_frame", frame(first)).put("seconds", frame(first).toDouble() / rate)
                    .put("end_source_frame", frame(last)).put("end_seconds", frame(last).toDouble() / rate)
                chords.add(label)
            }
        }
        val analysis = JSONObject().put("schema_version", 1).put("source", source)
            .put("units", JSONObject().put("level", "dBFS_sample_amplitude").put("dc_offset", "linear_full_scale")
                .put("frame", "absolute_source_pcm_frame").put("interval_end", "exclusive").put("seconds", "absolute_source_seconds"))
            .put("estimate_resolution", JSONObject().put("hop_frames", hop).put("spectral_window_frames", width)
                .put("confidence", "heuristic"))
            .put("measurements", measurements).put("energy", curve)
            .put("silence", JSONObject().put("method", "threshold_on_short_time_rms").put("threshold_dbfs", SILENCE_DB)
                .put("minimum_seconds", .2).put("intervals", sample(silence, 256))
                .put("total_intervals", silence.size).put("sampled", silence.size > 256))
            .put("onsets", onsets).put("bpm", bpm).put("beats", beats)
            .put("key", harmony(chromaBetween(0, steps), chord = false)).put("chords", candidates(chords, 512))
            .put("sections", sections(energy, hop, range.start, rate))
            .put("vocals", JSONObject().put("available", false)
                .put("reason", "此分析未执行人声检测。能量和段落候选仅反映声学变化。"))
        return analysis
    }

    private fun rhythm(
        flux: DoubleArray, hop: Int, width: Int, range: StudioSourceRange, rate: Int, check: () -> Unit,
    ): Triple<JSONObject, JSONObject, JSONObject> {
        val method = "spectral_flux_autocorrelation"
        val none = estimate(null, 0.0, method).put("reason", "insufficient_periodic_onsets")
        val empty = candidates(emptyList(), 1)
        if (flux.size < 3) return Triple(empty, none, empty)
        val stepRate = rate.toDouble() / hop
        val prefix = DoubleArray(flux.size + 1)
        for (index in flux.indices) prefix[index + 1] = prefix[index] + flux[index]
        val radius = maxOf(1, (.1 * stepRate).roundToInt())
        val activation = DoubleArray(flux.size) { index ->
            val first = maxOf(0, index - radius)
            val last = minOf(flux.size, index + radius + 1)
            maxOf(0.0, flux[index] - (prefix[last] - prefix[first]) / (last - first))
        }
        val strongest = activation.maxOrNull() ?: 0.0
        val threshold = maxOf(strongest * .075, activation.sortedArray()[(activation.size * .9).toInt()] * .8, 1e-8)
        val peaks = peakIndices(activation, threshold, maxOf(1, (.065 * stepRate).roundToInt()))
        fun position(step: Double) = range.start + minOf(range.count - 1, (step * hop + width / 2).roundToLong())
        val onsets = candidates(peaks.map { index ->
            point(position(index.toDouble()), rate).put("value", "onset")
                .put("method", "adaptive_positive_spectral_flux").put("needs_review", true)
                .put("confidence", .2 + .6 * activation[index] / strongest)
        }, 512)
        val shortest = ceil(stepRate * 60 / 200).toInt()
        val longest = floor(stepRate * 60 / 55).toInt()
        if (peaks.size < 4 || activation.size <= longest * 2) return Triple(onsets, none, empty)
        val mean = activation.average()
        val centered = DoubleArray(activation.size) { activation[it] - mean }
        val power = centered.sumOf { it * it }
        if (power <= 1e-12) return Triple(onsets, none, empty)
        val correlation = DoubleArray(longest + 2)
        for (lag in shortest - 1..longest + 1) {
            check()
            var sum = 0.0
            for (index in lag until centered.size) sum += centered[index] * centered[index - lag]
            correlation[lag] = sum / power
        }
        val lag = (shortest..longest).maxByOrNull { correlation[it] } ?: return Triple(onsets, none, empty)
        val score = correlation[lag]
        if (score < .12) return Triple(onsets, none, empty)
        val curvature = correlation[lag - 1] - 2 * score + correlation[lag + 1]
        val adjustment = if (curvature < 0) {
            (.5 * (correlation[lag - 1] - correlation[lag + 1]) / curvature).coerceIn(-.5, .5)
        } else 0.0
        val period = (lag + adjustment).coerceIn(shortest.toDouble(), longest.toDouble())
        val alternative = (shortest..longest).filter { abs(it - lag) > maxOf(2, (lag * .08).roundToInt()) }
            .maxOfOrNull { correlation[it] } ?: 0.0
        val confidence = minOf(.85, .72 * score + .24 * maxOf(0.0, score - alternative))
        val bpm = estimate(60 * stepRate / period, confidence, method).put("search_range_bpm", JSONArray(listOf(55, 200)))
        var phaseX = 0.0
        var phaseY = 0.0
        var weight = 0.0
        for (index in peaks) {
            val angle = 2 * PI * index / period
            phaseX += activation[index] * cos(angle)
            phaseY += activation[index] * sin(angle)
            weight += activation[index]
        }
        val phaseSupport = sqrt(phaseX * phaseX + phaseY * phaseY) / weight
        if (phaseSupport < .1) return Triple(onsets, bpm, empty)
        var phase = atan2(phaseY, phaseX) * period / (2 * PI)
        if (phase < 0) phase += period
        val beats = mutableListOf<JSONObject>()
        while (phase * hop + width / 2 < range.count) {
            if (beats.size % 512 == 0) check()
            beats.add(point(position(phase), rate).put("value", "beat").put("method", "periodic_grid_aligned_to_onsets")
                .put("confidence", confidence * phaseSupport.coerceAtMost(1.0)).put("needs_review", true))
            phase += period
        }
        return Triple(onsets, bpm, candidates(beats, 2048))
    }

    private fun harmony(chroma: DoubleArray, chord: Boolean): JSONObject {
        val method = if (chord) "two_second_major_minor_triad_chroma" else "weighted_diatonic_chroma_template"
        val power = chroma.sumOf { it * it }
        if (power <= 1e-12) return estimate(null, 0.0, method).put("reason", "insufficient_tonal_energy")
        val scores = mutableListOf<Pair<String, Double>>()
        for (root in pitchNames.indices) for (minor in listOf(false, true)) {
            val third = if (minor) 3 else 4
            val scale = if (chord) intArrayOf(0, third, 7)
            else if (minor) intArrayOf(0, 2, 3, 5, 7, 8, 10) else intArrayOf(0, 2, 4, 5, 7, 9, 11)
            var numerator = 0.0
            var templatePower = 0.0
            for (interval in scale) {
                val weight = when (interval) {
                    0 -> if (chord) 1.0 else 2.0
                    7 -> if (chord) .9 else 1.6
                    else -> if (chord) .85 else 1.0
                }
                numerator += chroma[(root + interval) % 12] * weight
                templatePower += weight * weight
            }
            val name = pitchNames[root] + if (minor) " minor" else " major"
            scores.add(name to numerator / sqrt(power * templatePower))
        }
        val ranking = scores.sortedByDescending { it.second }
        val margin = ranking[0].second - ranking[1].second
        val strongest = chroma.maxOrNull() ?: 0.0
        val concentration = (strongest - chroma.average()) / strongest
        if (margin < .006 || concentration < .18) return estimate(null, 0.0, method).put("reason", "ambiguous_chroma")
        return estimate(ranking[0].first, minOf(.82, margin * 3.8 + .18 * concentration), method)
            .put("alternative", ranking[1].first)
    }

    private fun sections(energy: DoubleArray, hop: Int, start: Long, rate: Int): JSONObject {
        val half = maxOf(1, (4.0 * rate / hop).roundToInt())
        if (energy.size <= half * 2 + 2) return candidates(emptyList(), 1)
        val prefix = DoubleArray(energy.size + 1)
        for (i in energy.indices) prefix[i + 1] = prefix[i] + energy[i]
        val delta = DoubleArray(energy.size - 2 * half) { index ->
            val center = index + half
            val before = (prefix[center] - prefix[index]) / half
            val after = (prefix[center + half] - prefix[center]) / half
            10 * log10(maxOf(after, 1e-8) / maxOf(before, 1e-8))
        }
        val peaks = peakIndices(DoubleArray(delta.size) { abs(delta[it]) }, 4.0, half)
        return candidates(peaks.map { index ->
            point(start + (index + half).toLong() * hop, rate).put("value", if (delta[index] > 0) "energy_rise" else "energy_drop")
                .put("delta_db", delta[index]).put("confidence", minOf(.8, abs(delta[index]) / 20))
                .put("method", "adjacent_four_second_rms_change").put("needs_review", true)
        }, 256)
    }

    private fun peakIndices(values: DoubleArray, threshold: Double, distance: Int): List<Int> {
        val peaks = mutableListOf<Int>()
        for (index in 1 until values.lastIndex) {
            if (values[index] < threshold || values[index] <= values[index - 1] || values[index] < values[index + 1]) continue
            val previous = peaks.lastOrNull()
            if (previous == null || index - previous >= distance) {
                peaks.add(index)
            } else if (values[index] > values[previous]) {
                peaks[peaks.lastIndex] = index
            }
        }
        return peaks
    }

    private fun correct(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val asset = ctx.asset(args.optString("asset_id"))
        LocalStudioMedia.assetFile(ctx, asset)
        val analysis = asset.metadata().optJSONObject("analysis")?.copyJson()
            ?.takeIf { it.optInt("schema_version") == 1 && it.optJSONObject("units") != null }
            ?: throw LocalStudioException("analysis_not_found", "请先分析音频并应用分析结果。")
        val record = analysis.optJSONObject("source") ?: badCorrection("source", "分析记录缺少源帧范围。")
        if (record.isNull("start_frame") || record.isNull("frame_count")) {
            badCorrection("source", "分析记录缺少源帧范围。")
        }
        val range = studioRange(asset, record)
        if (!matchesSource(record, source(asset, range))) badCorrection("source", "分析记录与当前素材不匹配。")
        val changes = args.optJSONObject("corrections")
            ?: badCorrection("corrections", "请选择需要修正的分析项。")
        val fields = changes.keys().asSequence().toList()
        if (fields.isEmpty() || fields.any { it !in corrections }) {
            badCorrection("corrections", "支持修正 bpm、key、sections 和 beats。")
        }
        for (field in fields) {
            val value = when (field) {
                "bpm" -> changes.studioNumber(field, 0.0, 20.0, 400.0)
                "key" -> correctedKey(changes.opt(field))
                else -> correctedPoints(changes.optJSONArray(field), field, range, asset.getInt("sample_rate"))
            }
            val prior = analysis.optJSONObject(field)
            val original = if (prior?.optString("method") == "user_corrected") prior.opt("original_estimate") else analysis.opt(field)
            val correction = JSONObject().put("value", value).put("confidence", JSONObject.NULL).put("needs_review", false)
                .put("method", "user_corrected").put("original_estimate", original ?: JSONObject.NULL)
            if (value is JSONArray) correction.put("items", value).put("total_candidates", value.length()).put("sampled", false)
            analysis.put(field, correction)
        }
        return result(ctx, asset, analysis)
    }

    private fun correctedKey(value: Any?): String {
        val pattern = Regex("([A-G])([#b]?) +(major|minor)", RegexOption.IGNORE_CASE)
        val match = pattern.matchEntire((value as? String)?.trim().orEmpty())
            ?: badCorrection("key", "调性格式示例为 C major 或 F# minor。")
        val root = (match.groupValues[1] + match.groupValues[2]).uppercase()
        val aliases = mapOf("DB" to "C#", "EB" to "D#", "GB" to "F#", "AB" to "G#", "BB" to "A#",
            "CB" to "B", "FB" to "E", "B#" to "C", "E#" to "F")
        return "${aliases[root] ?: root} ${match.groupValues[3].lowercase()}"
    }

    private fun correctedPoints(array: JSONArray?, field: String, range: StudioSourceRange, rate: Int): JSONArray {
        val limit = if (field == "beats") 2048 else 256
        if (array == null || array.length() > limit) badCorrection(field, "$field 最多包含 $limit 项。")
        var previous = range.start - 1
        val output = JSONArray()
        for (index in 0 until array.length()) {
            val value = array.opt(index)
            val raw = if (field == "sections") (value as? JSONObject)?.opt("source_frame") else value
            val number = raw as? Number ?: badCorrection(field, "请提供绝对源帧位置。")
            val frame = number.toLong()
            if (number.toDouble() != frame.toDouble() || frame !in range.start until range.end || frame <= previous) {
                badCorrection(field, "绝对源帧须在分析范围内严格递增。")
            }
            val item = point(frame, rate)
            if (field == "sections") {
                val label = (value as JSONObject).opt("label") as? String
                if (label.isNullOrBlank() || label.length > 100) badCorrection(field, "段落名称须为 1 到 100 个字符。")
                item.put("label", label)
            }
            output.put(item)
            previous = frame
        }
        return output
    }

    private fun badCorrection(field: String, message: String): Nothing =
        throw LocalStudioException("invalid_analysis_correction", message, JSONObject().put("field", field))

    private fun source(asset: JSONObject, range: StudioSourceRange) = JSONObject()
        .put("asset_id", asset.getString("id")).put("sample_rate", asset.getInt("sample_rate")).put("channels", asset.getInt("channels"))
        .put("start_frame", range.start).put("frame_count", range.count)
        .put("whole_asset", range.start == 0L && range.count == asset.getLong("frames"))

    private fun matchesSource(record: JSONObject, source: JSONObject): Boolean =
        source.keys().asSequence().all { record.opt(it)?.toString() == source.opt(it)?.toString() }

    private fun result(ctx: LocalStudioJobContext, asset: JSONObject, analysis: JSONObject): JSONObject {
        val metadata = asset.metadata().copyJson().put("analysis", analysis)
        return ctx.result(JSONArray().put(LocalStudioMedia.updateMetadata(asset, metadata)))
            .put("analysis", analysis).put("source", analysis.getJSONObject("source")).put("units", analysis.getJSONObject("units"))
    }

    private fun db(power: Double): Any = if (power > 0) 10 * log10(power) else JSONObject.NULL
    private fun point(frame: Long, rate: Int) = JSONObject().put("source_frame", frame).put("seconds", frame.toDouble() / rate)
    private fun interval(start: Long, end: Long, rate: Int) =
        point(start, rate).put("end_source_frame", end).put("end_seconds", end.toDouble() / rate)
    private fun estimate(value: Any?, confidence: Double, method: String) = JSONObject()
        .put("value", value ?: JSONObject.NULL).put("confidence", confidence).put("method", method).put("needs_review", true)
    private fun sample(items: List<JSONObject>, limit: Int) =
        JSONArray(if (items.size <= limit) items else List(limit) { items[it * (items.size - 1) / (limit - 1)] })
    private fun candidates(items: List<JSONObject>, limit: Int) = JSONObject().put("items", sample(items, limit))
        .put("total_candidates", items.size).put("sampled", items.size > limit)
}

internal class StudioFft(private val size: Int) {
    val real = DoubleArray(size)
    val imaginary = DoubleArray(size)
    private val bits = Integer.numberOfTrailingZeros(size)
    private val reversed = IntArray(size) { Integer.reverse(it) ushr (32 - bits) }
    private val cosine = DoubleArray(size / 2) { cos(-2 * PI * it / size) }
    private val sine = DoubleArray(size / 2) { sin(-2 * PI * it / size) }

    fun transform(inverse: Boolean = false) {
        for (index in 0 until size) {
            val other = reversed[index]
            if (other > index) {
                val oldReal = real[index]
                val oldImaginary = imaginary[index]
                real[index] = real[other]
                imaginary[index] = imaginary[other]
                real[other] = oldReal
                imaginary[other] = oldImaginary
            }
        }
        var length = 2
        while (length <= size) {
            val half = length / 2
            val stride = size / length
            for (start in 0 until size step length) for (offset in 0 until half) {
                val first = start + offset
                val second = first + half
                val index = offset * stride
                val cos = cosine[index]
                val sin = if (inverse) -sine[index] else sine[index]
                val x = cos * real[second] - sin * imaginary[second]
                val y = sin * real[second] + cos * imaginary[second]
                real[second] = real[first] - x
                imaginary[second] = imaginary[first] - y
                real[first] += x
                imaginary[first] += y
            }
            length *= 2
        }
        if (inverse) for (index in 0 until size) {
            real[index] = real[index] / size
            imaginary[index] = imaginary[index] / size
        }
    }
}
