package app.pipo.nativeapp.data.studio.local

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

internal object LocalStudioAudioEdit {
    val tools = setOf("edit_stems", "detect_slices", "edit_audio_clips", "repair_audio", "stretch_pitch")

    suspend fun execute(tool: String, ctx: LocalStudioJobContext, args: JSONObject): JSONObject? = when (tool) {
        "edit_stems" -> editStems(ctx, args)
        "detect_slices" -> slices(ctx, args)
        "edit_audio_clips" -> editClips(ctx, args)
        "repair_audio" -> repair(ctx, args)
        "stretch_pitch" -> stretch(ctx, args)
        else -> null
    }

    private fun editStems(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val operations = JSONArray()
        when (args.optString("mode", "place")) {
            "place" -> {
                val ids = args.studioStrings("asset_ids")
                if (ids.size !in 1..16 || ids.distinct().size != ids.size) {
                    throw LocalStudioException("invalid_stems", "请选择 1–16 条不同分轨。")
                }
                val assets = ids.map(ctx::asset)
                val first = assets.first()
                val group = first.metadata().optString("stem_group")
                val frames = first.getLong("frames")
                val rate = first.getInt("sample_rate")
                if (group.isBlank() || assets.any {
                        it.metadata().optString("stem_group") != group || it.metadata().optString("stem").isBlank() ||
                            it.getLong("frames") != frames || it.getInt("sample_rate") != rate
                    }) {
                    throw LocalStudioException("stem_group_mismatch", "请选择来自同一对齐结果的分轨。")
                }
                val start = args.studioLong("start_tick", 0, 0, MAX_STUDIO_TICK)
                for (asset in assets) {
                    LocalStudioMedia.assetFile(ctx, asset)
                    val clip = studioClip(ctx.project, asset.getString("id"), start, 0, frames, rate)
                    val metadata = JSONObject().put("stem_group", group).put("stem", asset.metadata().getString("stem"))
                    val track = JSONObject().put("id", newStudioId()).put("kind", "audio")
                        .put("name", asset.optString("name", "分轨")).put("clips", JSONArray().put(clip)).put("metadata", metadata)
                    operations.put(JSONObject().put("type", "add_track").put("track", track))
                }
            }
            "mix" -> {
                val track = ctx.editableAudioTrack(args.optString("track_id"))
                val changes = JSONObject()
                for (field in listOf("mute", "solo")) if (args.has(field)) changes.put(field, args.studioBoolean(field, false))
                if (args.has("gain_db")) changes.put("gain_db", args.studioNumber("gain_db", 0.0, -Double.MAX_VALUE, Double.MAX_VALUE))
                if (args.has("pan")) changes.put("pan", args.studioNumber("pan", 0.0, -1.0, 1.0))
                if (changes.length() == 0) throw LocalStudioException("empty_edit", "请指定 mute、solo、gain_db 或 pan。")
                operations.put(JSONObject().put("type", "update_track").put("track_id", track.getString("id")).put("changes", changes))
            }
            "replace" -> {
                val track = ctx.editableAudioTrack(args.optString("track_id"))
                val clip = findClip(track, args.optString("clip_id"))
                val asset = ctx.asset(args.optString("asset_id"))
                val old = ctx.asset(clip.getString("asset_id"))
                LocalStudioMedia.assetFile(ctx, asset)
                if (asset.getLong("frames") != clip.getLong("source_frame_count") || old.getInt("sample_rate") != asset.getInt("sample_rate")) {
                    throw LocalStudioException("replacement_alignment_mismatch", "替换素材须具有相同的帧数和采样率。")
                }
                operations.put(JSONObject().put("type", "update_clip").put("track_id", track.getString("id"))
                    .put("clip_id", clip.getString("id")).put("changes", JSONObject()
                        .put("asset_id", asset.getString("id")).put("source_start_frame", 0)))
            }
            else -> throw LocalStudioException("invalid_stem_edit", "分轨编辑支持 place、mix、replace。")
        }
        return ctx.result(operations)
    }

    private fun slices(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val asset = ctx.asset(args.optString("asset_id"))
        val range = studioRange(asset, args)
        val rate = asset.getInt("sample_rate")
        val mode = args.optString("mode", "transient")
        val markers = when (mode) {
            "equal" -> {
                val parts = args.studioLong("parts", minOf(16L, range.count), 1, minOf(4096L, range.count)).toInt()
                (1 until parts).map { range.start + (it.toDouble() * range.count / parts).roundToLong() }
            }
            "manual", "lyrics" -> {
                val array = if (args.has("markers")) args.optJSONArray("markers") else JSONArray()
                if (array == null || array.length() > 4095) {
                    throw LocalStudioException("invalid_slice_markers", "最多提供 4095 项绝对源帧标记。")
                }
                (0 until array.length()).map {
                    val value = array.opt(it) as? Number
                        ?: throw LocalStudioException("invalid_slice_markers", "切片标记须使用整数源帧。")
                    val frame = value.toLong()
                    if (value.toDouble() != frame.toDouble() || frame <= range.start || frame >= range.end) {
                        throw LocalStudioException("invalid_slice_markers", "切片标记须使用所选范围内的绝对源帧。")
                    }
                    frame
                }
            }
            "beat", "transient" -> {
                val field = if (mode == "beat") "beats" else "onsets"
                val points = asset.metadata().optJSONObject("analysis")?.optJSONObject(field)?.optJSONArray("items").objects()
                    .map { it.getLong("source_frame") }.filter { it > range.start && it < range.end }
                if (points.isEmpty()) {
                    throw LocalStudioException("slice_analysis_missing", "此范围没有可用拍点或起音候选。",
                        repair = "analyze_audio_then_apply_job_result")
                }
                points
            }
            else -> throw LocalStudioException("invalid_slice_mode", "切片模式为 transient、beat、equal、manual 或 lyrics。")
        }.distinct().sorted()
        val points = mutableListOf(range.start)
        if (markers.isNotEmpty() && args.studioBoolean("snap_zero", true)) {
            val path = LocalStudioMedia.assetFile(ctx, asset)
            val radius = maxOf(1L, (rate * .002).roundToLong())
            markers.forEachIndexed { index, marker ->
                ctx.checkCancelled()
                val first = maxOf(points.last() + 1, marker - radius)
                val last = minOf(range.end - 1, marker + radius, markers.getOrNull(index + 1)?.minus(1) ?: Long.MAX_VALUE)
                val pcm = LocalStudioMedia.readRegistered(asset, path, first, last - first + 1)
                var closest = marker
                var crossingDistance = Long.MAX_VALUE
                var quietest = marker
                var quietestAmplitude = Double.POSITIVE_INFINITY
                var previous = 0.0
                for (frame in 0 until pcm.frames.toInt()) {
                    var sample = 0.0
                    for (channel in 0 until pcm.channels) sample += pcm.samples[frame * pcm.channels + channel]
                    sample /= pcm.channels
                    val source = first + frame
                    val distance = abs(source - marker)
                    if (frame > 0 && (sample >= 0) != (previous >= 0) && distance < crossingDistance) {
                        closest = source
                        crossingDistance = distance
                    }
                    if (abs(sample) < quietestAmplitude) {
                        quietest = source
                        quietestAmplitude = abs(sample)
                    }
                    previous = sample
                }
                points.add(if (crossingDistance != Long.MAX_VALUE) closest else quietest)
            }
        } else points.addAll(markers)
        points.add(range.end)
        val items = JSONArray(points.zipWithNext().map { (first, last) ->
            val fade = minOf(5.0, (last - first).toDouble() / rate * 250)
            JSONObject().put("id", newStudioId()).put("source_start_frame", first).put("source_frame_count", last - first)
                .put("fade_in_ms", fade).put("fade_out_ms", fade)
        })
        val metadata = asset.metadata().copyJson().put("slices", JSONObject().put("mode", mode)
            .put("start_frame", range.start).put("frame_count", range.count).put("items", items)
            .put("requires_review", mode in setOf("beat", "transient", "lyrics")))
        return ctx.result(JSONArray().put(LocalStudioMedia.updateMetadata(asset, metadata))).put("slices", items)
    }

    private fun findClip(track: JSONObject, id: String): JSONObject = track.optJSONArray("clips").objects()
        .firstOrNull { it.optString("id") == id } ?: throw LocalStudioException("clip_not_found", "所选片段不存在。")

    private fun editClips(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val track = ctx.editableAudioTrack(args.optString("track_id"))
        val trackId = track.getString("id")
        val edits = args.optJSONArray("edits").objects()
        if (edits.size !in 1..4096) throw LocalStudioException("invalid_clip_edits", "一次提供 1–4096 条片段编辑。")
        val operations = JSONArray()
        val tempo = LocalStudioProject.tempoMap(ctx.project)
        val projectRate = ctx.project.getInt("sample_rate")
        for (edit in edits) {
            ctx.checkCancelled()
            val mode = edit.optString("mode", "add")
            when (mode) {
                "update", "remove" -> {
                    val clip = findClip(track, edit.optString("clip_id"))
                    val operation = JSONObject().put("type", "${mode}_clip").put("track_id", trackId)
                        .put("clip_id", clip.getString("id"))
                    if (mode == "update") {
                        val changes = edit.optJSONObject("changes")
                        if (changes == null || changes.length() == 0 || changes.keys().asSequence().any { it !in CLIP_CHANGES }) {
                            throw LocalStudioException("invalid_clip_changes", "片段属性不合法。")
                        }
                        operation.put("changes", changes)
                    }
                    operations.put(operation)
                }
                "add" -> {
                    val asset = ctx.asset(edit.optString("asset_id"))
                    val assetId = asset.getString("id")
                    val sliceId = edit.optString("slice_id")
                    val clip = if (sliceId.isNotBlank()) {
                        asset.metadata().optJSONObject("slices")?.optJSONArray("items").objects()
                            .firstOrNull { it.optString("id") == sliceId }?.copyJson()
                            ?: throw LocalStudioException("slice_not_found", "切片标记不存在。")
                    } else JSONObject()
                    val override = edit.optJSONObject("clip")
                    if (override != null) override.keys().forEach { clip.put(it, override.get(it)) }
                    val frames = asset.getLong("frames")
                    val first = clip.studioLong("source_start_frame", 0, 0, frames - 1)
                    val count = clip.studioLong("source_frame_count", frames - first, 1, frames - first)
                    val speed = clip.studioNumber("playback_rate", 1.0, .25, 4.0)
                    val span = (count.toDouble() * projectRate / asset.getInt("sample_rate") / speed).roundToLong()
                    val copies = edit.studioLong("repeat", 1, 1, 512).toInt()
                    val gap = edit.studioLong("gap_ticks", 0, 0, 1_000_000)
                    var tick = clip.studioLong("start_tick", 0, 0, MAX_STUDIO_TICK)
                    val lengthOverride = if (clip.has("length_ticks")) clip.studioLong("length_ticks", 0, 1, MAX_STUDIO_TICK) else null
                    if (operations.length() + copies > 10_000) throw LocalStudioException("clip_edit_budget", "片段数量超出预算，请分批编辑。")
                    repeat(copies) {
                        val length = lengthOverride ?: (tempo.frameToTick(tempo.tickToFrame(tick) + span) - tick).coerceAtLeast(1)
                        val item = clip.copyJson().put("id", newStudioId()).put("asset_id", assetId)
                            .put("start_tick", tick).put("length_ticks", length)
                            .put("source_start_frame", first).put("source_frame_count", count)
                        operations.put(JSONObject().put("type", "add_clip").put("track_id", trackId).put("clip", item))
                        tick += length + gap
                    }
                }
                else -> throw LocalStudioException("invalid_clip_edit_mode", "片段编辑模式为 add、update、remove。")
            }
        }
        return ctx.result(operations)
    }

    private fun repair(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val asset = ctx.asset(args.optString("asset_id"))
        val range = studioRange(asset, args)
        val file = LocalStudioMedia.assetFile(ctx, asset)
        val modes = if (args.has("operations")) args.studioStrings("operations").toSet() else setOf("remove_dc")
        if (modes.isEmpty() || modes.any { it !in REPAIR_MODES }) {
            throw LocalStudioException("invalid_repair_operations", "支持 remove_dc、dehum、declick、denoise、deess、silence_gate。")
        }
        val selection = LocalStudioMedia.readRegistered(asset, file, range.start, range.count)
        val channels = selection.channels
        val rate = selection.sampleRate
        val fixed = selection.samples
        for ((step, mode) in REPAIR_MODES.filter { it in modes }.withIndex()) {
            ctx.progress(.1 + .75 * step / modes.size, "处理音频修复范围")
            when (mode) {
                "remove_dc" -> {
                    val dc = DoubleArray(channels)
                    for (i in fixed.indices) {
                        if (i % 65536 == 0) ctx.checkCancelled()
                        dc[i % channels] += fixed[i]
                    }
                    for (i in fixed.indices) {
                        if (i % 65536 == 0) ctx.checkCancelled()
                        fixed[i] -= (dc[i % channels] / range.count).toFloat()
                    }
                }
                "dehum" -> notch(ctx, fixed, channels, rate, args.studioNumber("hum_hz", 50.0, 40.0, 70.0))
                "declick" -> declick(ctx, fixed, channels)
                "denoise" -> denoise(ctx, fixed, channels, args.studioNumber("noise_reduction", .5, 0.0, 1.0))
                "deess" -> deess(ctx, fixed, channels, rate, args.studioNumber("deess_threshold_db", -24.0, -60.0, 0.0))
                "silence_gate" -> gate(ctx, fixed, channels, rate, args.studioNumber("gate_threshold_db", -55.0, -90.0, -10.0))
            }
        }
        val metadata = JSONObject().put("source_asset_id", asset.getString("id"))
            .put("repair", JSONObject().put("operations", JSONArray(modes.toList())).put("start_frame", range.start)
                .put("frame_count", range.count))
        ctx.progress(.9, "写入可对比的修复音频")
        val total = asset.getLong("frames")
        val result = LocalStudioMedia.publishStream(ctx, rate, channels, "${asset.optString("name", "素材")} · 修复", metadata) { append ->
            var offset = 0L
            val edge = minOf(range.count / 2, (rate * .01).roundToLong())
            LocalStudioAudio.stream(file, frameCount = total, check = ctx::checkCancelled) { block ->
                val count = block.frames.toInt()
                for (frame in maxOf(0, range.start - offset).coerceAtMost(count.toLong()).toInt() until
                    minOf(count.toLong(), range.end - offset).toInt()) {
                    val relative = offset + frame - range.start
                    val distance = minOf(relative, range.count - relative - 1)
                    val blend = if (edge <= 1) 1f else (distance.toFloat() / (edge - 1)).coerceAtMost(1f)
                    for (channel in 0 until channels) {
                        val i = frame * channels + channel
                        block.samples[i] = block.samples[i] * (1f - blend) + fixed[relative.toInt() * channels + channel] * blend
                    }
                }
                offset += count
                append(block.samples)
            }
        }
        return output(ctx, result, "修复使用保守的数字信号处理，可能改变音色。请回听前后差异。")
    }

    private fun notch(ctx: LocalStudioJobContext, samples: FloatArray, channels: Int, rate: Int, hz: Double) {
        for (harmonic in 1..4) {
            if (hz * harmonic >= rate / 2.0) break
            val omega = 2 * PI * hz * harmonic / rate
            val alpha = sin(omega) / 60
            val b0 = 1 / (1 + alpha)
            val b1 = -2 * cos(omega) * b0
            val a2 = (1 - alpha) * b0
            val z1 = DoubleArray(channels)
            val z2 = DoubleArray(channels)
            for (i in samples.indices) {
                if (i % 65536 == 0) ctx.checkCancelled()
                val channel = i % channels
                val dry = samples[i]
                val wet = b0 * dry + z1[channel]
                z1[channel] = b1 * (dry - wet) + z2[channel]
                z2[channel] = b0 * dry - a2 * wet
                samples[i] = wet.toFloat()
            }
        }
    }

    private fun declick(ctx: LocalStudioJobContext, samples: FloatArray, channels: Int) {
        val frames = samples.size / channels
        if (frames < 5) return
        val window = FloatArray(5)
        val sorted = FloatArray(5)
        for (channel in 0 until channels) {
            for (i in window.indices) window[i] = samples[i * channels + channel]
            for (frame in 2 until frames - 2) {
                if (frame % 32768 == 0) ctx.checkCancelled()
                window.copyInto(sorted)
                sorted.sort()
                val median = sorted[2]
                val dry = samples[frame * channels + channel]
                val neighborhood = sorted[3] - sorted[1]
                if (abs(dry - median) > maxOf(.1f, neighborhood * 4)) samples[frame * channels + channel] = median
                if (frame + 3 < frames) window[(frame + 3) % 5] = samples[(frame + 3) * channels + channel]
            }
        }
    }

    private fun denoise(ctx: LocalStudioJobContext, samples: FloatArray, channels: Int, strength: Double) {
        val frames = samples.size / channels
        if (frames < 64) throw LocalStudioException("repair_range_too_short", "频谱降噪范围至少 64 帧。")
        val size = minOf(2048, Integer.highestOneBit(frames))
        val hop = size / 2
        val fft = StudioFft(size)
        val window = DoubleArray(size) { sqrt(.5 - .5 * cos(2 * PI * it / size)) }
        val bins = size / 2 + 1
        val examples = minOf(64, 1 + frames / hop)
        fun spectrum(channel: Int, first: Int) {
            fft.imaginary.fill(0.0)
            for (i in 0 until size) {
                val frame = first + i
                fft.real[i] = if (frame in 0 until frames) samples[frame * channels + channel] * window[i] else 0.0
            }
            fft.transform()
        }
        for (channel in 0 until channels) {
            val profile = Array(bins) { DoubleArray(examples) }
            for (example in 0 until examples) {
                ctx.checkCancelled()
                spectrum(channel, (example.toLong() * (frames - size) / (examples - 1)).toInt())
                for (bin in 0 until bins) {
                    val real = fft.real[bin]
                    val imaginary = fft.imaginary[bin]
                    profile[bin][example] = sqrt(real * real + imaginary * imaginary)
                }
            }
            val noise = DoubleArray(bins) { bin -> profile[bin].apply { sort() }[((examples - 1) * .15).roundToInt()] }
            val previousHalf = FloatArray(hop)
            for (first in -hop until frames step hop) {
                ctx.checkCancelled()
                spectrum(channel, first)
                for (bin in 0 until bins) {
                    val real = fft.real[bin]
                    val imaginary = fft.imaginary[bin]
                    val magnitude = sqrt(real * real + imaginary * imaginary)
                    val gain = (1 - strength * noise[bin] / maxOf(magnitude, 1e-9)).coerceIn(.1, 1.0)
                    fft.real[bin] *= gain
                    fft.imaginary[bin] *= gain
                    if (bin > 0 && bin < size / 2) {
                        fft.real[size - bin] *= gain
                        fft.imaginary[size - bin] *= gain
                    }
                }
                fft.transform(inverse = true)
                for (i in 0 until hop) {
                    val frame = first + i
                    if (frame in 0 until frames) {
                        samples[frame * channels + channel] = previousHalf[i] + (fft.real[i] * window[i]).toFloat()
                    }
                    previousHalf[i] = (fft.real[i + hop] * window[i + hop]).toFloat()
                }
            }
        }
    }

    private fun deess(ctx: LocalStudioJobContext, samples: FloatArray, channels: Int, rate: Int, db: Double) {
        if (rate <= 14_000) throw LocalStudioException("deess_sample_rate_too_low", "去齿音要求采样率高于 14 kHz。")
        val cutoff = minOf(5_000.0, rate * .3)
        val lowCoefficient = 1 - exp(-2 * PI * cutoff / rate)
        val envelopeCoefficient = 1 - exp(-1 / (rate * .005))
        val threshold = 10.0.pow(db / 20)
        val low = DoubleArray(channels)
        val envelope = DoubleArray(channels)
        for (i in samples.indices) {
            if (i % 65536 == 0) ctx.checkCancelled()
            val ch = i % channels
            val dry = samples[i]
            low[ch] += lowCoefficient * (dry - low[ch])
            val high = dry - low[ch]
            envelope[ch] += envelopeCoefficient * (abs(high) - envelope[ch])
            val reduction = (1 - threshold / maxOf(envelope[ch], 1e-9)).coerceIn(0.0, .8)
            samples[i] = (dry - high * reduction).toFloat()
        }
    }

    private fun gate(ctx: LocalStudioJobContext, samples: FloatArray, channels: Int, rate: Int, db: Double) {
        val threshold = 10.0.pow(db / 20)
        val coefficient = 1 - exp(-1 / (rate * .01))
        var gain = 1.0
        for (frame in 0 until samples.size / channels) {
            if (frame % 32768 == 0) ctx.checkCancelled()
            var amplitude = 0f
            for (ch in 0 until channels) amplitude = maxOf(amplitude, abs(samples[frame * channels + ch]))
            gain += coefficient * ((amplitude / threshold).coerceAtMost(1.0) - gain)
            for (ch in 0 until channels) samples[frame * channels + ch] *= gain.toFloat()
        }
    }

    private data class Marker(val source: Int, val target: Int) {
        fun json(): JSONObject = JSONObject().put("source_frame", source).put("target_frame", target)
    }

    private data class WarpSpan(
        val file: File, val first: Int, val last: Int, val fadeInCenter: Int?, val fadeOutCenter: Int?, val ramp: Int,
    )

    private suspend fun stretch(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val asset = ctx.asset(args.optString("asset_id"))
        val range = studioRange(asset, args)
        val speed = args.studioNumber("speed", 1.0, .25, 4.0)
        val pitch = args.studioNumber("pitch_semitones", 0.0, -24.0, 24.0)
        val preserve = args.studioBoolean("preserve_formants", true)
        if (args.optString("backend", "signalsmith") != "signalsmith") {
            throw LocalStudioException("unavailable_backend", "手机端变速使用 Signalsmith Stretch。", repair = "select_available_warp_backend")
        }
        val file = LocalStudioMedia.assetFile(ctx, asset)
        val channels = asset.getInt("channels")
        val rate = asset.getInt("sample_rate")
        val maximum = LocalStudioAudio.maxWaveFrames(channels)
        if (range.count > maximum) {
            throw LocalStudioException("wav_size_limit", "变速源区间转换为浮点 WAV 后将超过 RIFF 容量。")
        }
        val markers = if (args.isNull("warp_markers")) null else {
            val array = args.optJSONArray("warp_markers") ?: badMarkers()
            if (array.length() !in 2..64) badMarkers()
            val result = array.objects().map {
                Marker(it.studioLong("source_frame", -1, 0, range.count).toInt(),
                    it.studioLong("target_frame", -1, 0, maximum).toInt())
            }
            if (result.first() != Marker(0, 0) || result.last().source.toLong() != range.count ||
                result.zipWithNext().any { (first, last) ->
                    val ratio = (last.source - first.source).toDouble() / (last.target - first.target)
                    first.source >= last.source || first.target >= last.target || ratio !in .25..4.0
                }) badMarkers()
            result
        }
        val expected = markers?.last()?.target?.toLong() ?: (range.count / speed).roundToLong()
        if (expected !in 1..maximum) {
            throw LocalStudioException("wav_size_limit", "变速结果无法写入 RIFF/WAV，请调整源范围或变速比。")
        }
        val mapping = markers ?: listOf(Marker(0, 0), Marker(range.count.toInt(), expected.toInt()))
        val metadata = JSONObject().put("source_asset_id", asset.getString("id")).put("source_start_frame", range.start)
            .put("warp", JSONObject().put("backend", "signalsmith").put("pitch_semitones", pitch)
                .put("speed", if (markers == null) speed else JSONObject.NULL).put("preserve_formants", preserve)
                .put("mapping", JSONArray(mapping.map { it.json() })).put("boundary_blend_ms", if (markers == null) 0 else 10))
        val id = newStudioId()
        val name = "${asset.optString("name", "素材")} · 变速移调"
        val path = "media/$id.wav"
        val work = ctx.file("media/.studio-$id/source.wav", false).parentFile!!
        work.mkdirs()
        val input = File(work, "source.wav")
        val result = try {
            if (work.usableSpace < (range.count + expected * 2) * channels * 4 + 16L * 1024 * 1024) {
                throw LocalStudioException("insufficient_disk_space", "可用空间不足以保存变速结果。")
            }
            ctx.progress(.05, "处理音频速度和音高")
            if (markers == null) {
                copySelection(ctx, file, input, range.start, range.count, rate, channels)
                val converted = File(work, "result.wav")
                val native = LocalStudioNative.transform(input, converted, speed, pitch, preserve, ctx)
                if (native.optLong("frames") != expected || native.optInt("sample_rate") != rate ||
                    native.optInt("channels") != channels) invalidWarpOutput()
                ctx.checkCancelled()
                val destination = ctx.file(path, false)
                if (!converted.renameTo(destination)) throw LocalStudioException("artifact_write_failed", "无法发布变速音频。")
                LocalStudioMedia.audioAsset(id, destination, path, rate, channels, expected, name, metadata)
            } else {
                val spans = stretchSegments(ctx, file, input, range, markers, rate, channels, pitch, preserve)
                ctx.progress(.9, "拼接局部时间映射")
                LocalStudioMedia.publishStream(ctx, rate, channels, name, metadata, folder = "media", id = id) { append ->
                    mixWarpSpans(ctx, spans, expected.toInt(), channels, append)
                }
            }
        } finally {
            work.deleteRecursively()
        }
        return output(ctx, result, "极端变速、移调和局部映射边缘需要回听。")
    }

    private fun copySelection(ctx: LocalStudioJobContext, source: File, output: File, start: Long, count: Long, rate: Int, channels: Int) {
        val written = LocalStudioAudio.writeStream(output, rate, channels, check = ctx::checkCancelled) { append ->
            LocalStudioAudio.stream(source, start, count, check = ctx::checkCancelled) { block ->
                if (block.sampleRate != rate || block.channels != channels) invalidWarpOutput()
                append(block.samples)
            }
        }
        if (written != count) invalidWarpOutput()
    }

    private suspend fun stretchSegments(
        ctx: LocalStudioJobContext, file: File, input: File, range: StudioSourceRange,
        markers: List<Marker>, rate: Int, channels: Int, pitch: Double, preserve: Boolean,
    ): List<WarpSpan> {
        val spans = mutableListOf<WarpSpan>()
        val guard = maxOf(32, (rate * .01).roundToInt())
        for ((index, pair) in markers.zipWithNext().withIndex()) {
            val (left, right) = pair
            val speed = (right.source - left.source).toDouble() / (right.target - left.target)
            val first = maxOf(0, left.source - guard)
            val last = minOf(range.count.toInt(), right.source + guard)
            copySelection(ctx, file, input, range.start + first, (last - first).toLong(), rate, channels)
            val converted = File(input.parentFile, "segment-$index.wav")
            val native = LocalStudioNative.transform(input, converted, speed, pitch, preserve, ctx)
            val frames = native.optInt("frames")
            if (frames <= 0 || native.optInt("sample_rate") != rate || native.optInt("channels") != channels) invalidWarpOutput()
            val pad = if (index == markers.size - 2) frames - (right.target - left.target)
                else ((left.source - first) / speed).roundToInt()
            val desired = left.target - pad
            spans.add(WarpSpan(converted, desired, desired + frames, left.target.takeIf { index > 0 },
                right.target.takeIf { index < markers.size - 2 }, maxOf(1, (guard / speed).roundToInt())))
            ctx.progress(.05 + .8 * (index + 1) / (markers.size - 1), "处理局部时间映射")
        }
        return spans
    }

    private fun mixWarpSpans(ctx: LocalStudioJobContext, spans: List<WarpSpan>, length: Int, channels: Int, append: (FloatArray) -> Unit) {
        for (first in 0 until length step 16384) {
            ctx.checkCancelled()
            val last = minOf(length, first + 16384)
            val mixed = FloatArray((last - first) * channels)
            val weights = FloatArray(last - first)
            for (span in spans) {
                val begin = maxOf(first, span.first)
                val end = minOf(last, span.last)
                if (begin >= end) continue
                val pcm = LocalStudioAudio.read(span.file, (begin - span.first).toLong(), (end - begin).toLong())
                for (frame in begin until end) {
                    var weight = 1f
                    span.fadeInCenter?.let { weight *= ((frame - it + span.ramp).toFloat() / (2 * span.ramp)).coerceIn(0f, 1f) }
                    span.fadeOutCenter?.let { weight *= ((it + span.ramp - frame).toFloat() / (2 * span.ramp)).coerceIn(0f, 1f) }
                    for (channel in 0 until channels) {
                        mixed[(frame - first) * channels + channel] += pcm.samples[(frame - begin) * channels + channel] * weight
                    }
                    weights[frame - first] += weight
                }
            }
            for (frame in weights.indices) {
                if (weights[frame] <= 0f) throw LocalStudioException("warp_uncovered_frames", "变速输出未覆盖完整目标时间范围。")
                for (ch in 0 until channels) mixed[frame * channels + ch] /= weights[frame]
            }
            append(mixed)
        }
    }

    private fun invalidWarpOutput(): Nothing =
        throw LocalStudioException("warp_output_mismatch", "变速输出与目标帧数或音频格式不一致。")

    private fun badMarkers(): Nothing = throw LocalStudioException("invalid_warp_markers",
        "请提供 2 到 64 个递增的局部映射点，从 (0,0) 覆盖到选区末端，各段速度在 0.25 到 4 倍之间。")

    private fun output(ctx: LocalStudioJobContext, asset: JSONObject, warning: String) =
        ctx.result(JSONArray().put(LocalStudioMedia.register(asset)), JSONArray().put(asset.getString("path")))
            .put("asset", asset).put("warnings", JSONArray().put(warning))

    private val CLIP_CHANGES = setOf("start_tick", "length_ticks", "source_start_frame", "source_frame_count", "playback_rate",
        "pitch_semitones", "gain_db", "reverse", "fade_in_ms", "fade_out_ms")
    private val REPAIR_MODES = listOf("remove_dc", "dehum", "declick", "denoise", "deess", "silence_gate")
}
