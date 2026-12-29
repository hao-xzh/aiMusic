package app.pipo.nativeapp.data.studio.local

import app.pipo.nativeapp.data.dj.station.VocalSeparator
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.roundToLong

internal object LocalStudioSeparation {
    val tools = setOf("list_models", "separate_stems")
    private val stemNames = listOf("vocals", "drums", "bass", "other")
    private const val UMX_ID = "android-umxhq-int8"

    suspend fun execute(tool: String, ctx: LocalStudioJobContext, args: JSONObject): JSONObject? = when (tool) {
        "list_models" -> models(ctx)
        "separate_stems" -> separate(ctx, args)
        else -> null
    }

    private fun models(ctx: LocalStudioJobContext): JSONObject {
        val separation = JSONObject().put("id", UMX_ID).put("backend", "open_unmix_onnx")
            .put("version", "umxhq-int8").put("source", "Open-Unmix UMX-HQ")
            .put("license", "MIT").put("installed", VocalSeparator.layersAvailable(ctx.context))
            .put("load_verified", false).put("stems", JSONArray(stemNames))
        return ctx.result().put("models", JSONArray().put(separation))
    }

    private fun separate(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        if (args.optString("model_id", UMX_ID) != UMX_ID || !VocalSeparator.layersAvailable(ctx.context)) {
            throw LocalStudioException("unavailable_backend", "请选择手机已安装的 Open-Unmix 四声部分轨模型。", repair = "list_models")
        }
        val asset = ctx.asset(args.optString("asset_id"))
        val file = LocalStudioMedia.assetFile(ctx, asset)
        val range = studioRange(asset, args)
        val rate = asset.getInt("sample_rate")
        val channels = asset.getInt("channels")
        val modelRate = VocalSeparator.SAMPLE_RATE
        if (channels !in 1..2) {
            throw LocalStudioException("separation_channels_unsupported", "请选择单声道或双声道音频。")
        }
        if (range.count > LocalStudioAudio.maxWaveFrames(channels)) {
            throw LocalStudioException("wav_size_limit", "分轨结果超过 RIFF/WAV 容量。")
        }
        val outputBytes = (56 + range.count * channels * 4) * stemNames.size
        if (outputBytes > LocalStudioJobs.MAX_ARTIFACT_BYTES) {
            throw LocalStudioException("job_artifact_budget", "分轨文件总体积超过作业产物容量。")
        }
        if ((range.count.toDouble() * modelRate / rate).roundToLong() < VocalSeparator.N_FFT * 2) {
            throw LocalStudioException("separation_range_too_short", "分轨至少需要 0.19 秒音频。")
        }
        val sourceIdentity = JSONObject().put("size", file.length()).put("mtime_ms", file.lastModified())
        if (args.studioBoolean("reuse_existing", true)) {
            val candidates = ctx.project.getJSONArray("assets").objects().filter { prior ->
                val meta = prior.metadata()
                meta.optString("source_asset_id") == asset.getString("id") &&
                    meta.optLong("source_start_frame", -1) == range.start && meta.optLong("source_frame_count", -1) == range.count &&
                    meta.optInt("separation_cache_version") == 1 && meta.optString("model_id") == UMX_ID &&
                    meta.optJSONObject("source_file_identity")?.optLong("size") == file.length() &&
                    meta.optJSONObject("source_file_identity")?.optLong("mtime_ms") == file.lastModified()
            }.groupBy { it.metadata().optString("stem_group") }
            for ((group, stems) in candidates) {
                if (group.isBlank() || stems.size != 4 || stems.map { it.metadata().optString("stem") }.toSet() != stemNames.toSet()) continue
                val valid = stems.all { prior ->
                    prior.getLong("frames") == range.count && prior.getInt("sample_rate") == rate && prior.getInt("channels") == channels &&
                        runCatching { LocalStudioMedia.assetFile(ctx, prior); true }.getOrDefault(false)
                }
                if (!valid) continue
                ctx.progress(1.0, "复用同一音源、同一范围的四声部分轨")
                return ctx.result().put("reused", true).put("stem_group", group).put("stems", JSONArray(stems.map { prior ->
                    JSONObject().put("stem", prior.metadata().getString("stem")).put("asset_id", prior.getString("id"))
                        .put("levels", prior.metadata().optJSONObject("separation_levels") ?: JSONObject.NULL)
                })).put("requires_apply", false)
            }
        }
        ctx.progress(.03, "加载手机分轨模型")
        val model = VocalSeparator.get(ctx.context)?.takeIf { it.layered }
            ?: throw LocalStudioException("model_load_failed", "手机分轨模型加载失败。")
        val group = newStudioId()
        val work = ctx.file("renders/.studio-$group/source.f32", false).parentFile!!
        work.mkdirs()
        val inputRaw = File(work, "source.f32")
        val outputRaw = stemNames.associateWith { File(work, "$it.f32") }
        val temporaryWave = File(work, "model.wav")
        val assembled = stemNames.associateWith { File(work, "$it-assembled.f32") }
        val published = mutableListOf<File>()
        val outputs = mutableMapOf<String, DataOutputStream>()
        try {
            if (work.usableSpace < outputBytes * 2 + LocalStudioJobs.MIN_FREE_BYTES) {
                throw LocalStudioException("insufficient_disk_space", "可用空间不足以保存分轨和处理中间数据。")
            }
            for ((stem, raw) in assembled) outputs[stem] = DataOutputStream(raw.outputStream().buffered(64 * 1024))
            val chunks = ceil(range.count / (8.0 * rate)).toInt()
            val overlap = minOf((rate * .25).roundToLong(), range.count / chunks / 4)
            val tails = mutableMapOf<String, FloatArray>()
            for (index in 0 until chunks) {
                ctx.checkCancelled()
                val coreStart = range.count * index / chunks
                val coreEnd = range.count * (index + 1) / chunks
                val begin = if (index == 0) coreStart else coreStart - overlap
                val end = if (index + 1 == chunks) coreEnd else coreEnd + overlap
                val stereo = studioChannels(LocalStudioAudio.read(file, range.start + begin, end - begin, modelRate), 2)
                writeRaw(inputRaw, stereo.samples, ctx)
                val separated = model.separateLayers(inputRaw.absolutePath, modelRate,
                    instPath = null, otherPath = outputRaw.getValue("other").absolutePath,
                    vocalPath = outputRaw.getValue("vocals").absolutePath, drumsPath = outputRaw.getValue("drums").absolutePath,
                    bassPath = outputRaw.getValue("bass").absolutePath)
                ctx.checkCancelled()
                if (separated == null || separated.frames.toLong() != stereo.frames) {
                    throw LocalStudioException("separation_failed", "分轨模型未能处理当前音频范围。")
                }
                for (stem in stemNames) {
                    val raw = outputRaw.getValue(stem)
                    if (raw.length() != stereo.frames * 8) {
                        throw LocalStudioException("stem_alignment_mismatch", "分轨模型输出长度与窗口不一致。")
                    }
                    LocalStudioAudio.writeStream(temporaryWave, modelRate, 2, check = ctx::checkCancelled) { append ->
                        readRaw(raw, stereo.frames * 2, ctx, append)
                    }
                    val restored = studioChannels(LocalStudioAudio.read(temporaryWave, targetRate = rate), channels)
                    val frames = (end - begin).toInt()
                    if (abs(restored.frames - frames) > maxOf(1L, ceil(rate.toDouble() / modelRate).toLong())) {
                        throw LocalStudioException("stem_alignment_mismatch", "转换后分轨与源素材未对齐。")
                    }
                    val flushFrames = (if (index + 1 == chunks) end - begin else coreEnd - overlap - begin).toInt()
                    val previous = tails.remove(stem)
                    val stream = outputs.getValue(stem)
                    fun sample(frame: Int, channel: Int) =
                        restored.samples[minOf(frame, restored.frames.toInt() - 1) * channels + channel]
                    for (frame in 0 until flushFrames) {
                        if (frame % 8192 == 0) ctx.checkCancelled()
                        val blend = if (previous != null && frame < previous.size / channels) {
                            (.5 - .5 * cos(PI * frame / maxOf(1, previous.size / channels - 1))).toFloat()
                        } else 1f
                        for (channel in 0 until channels) {
                            var value = sample(frame, channel)
                            if (blend < 1f && previous != null) value = previous[frame * channels + channel] * (1f - blend) + value * blend
                            stream.writeInt(Integer.reverseBytes(value.toRawBits()))
                        }
                    }
                    if (flushFrames < frames) tails[stem] = FloatArray((frames - flushFrames) * channels) {
                        sample(flushFrames + it / channels, it % channels)
                    }
                }
                ctx.progress(.08 + .78 * (index + 1) / chunks, "分窗推理并对齐四个声部")
            }
            outputs.values.forEach { it.close() }
            outputs.clear()
            val operations = JSONArray()
            val artifacts = JSONArray()
            val records = JSONArray()
            for ((stem, raw) in assembled) {
                ctx.checkCancelled()
                if (raw.length() != range.count * channels * 4) {
                    throw LocalStudioException("stem_alignment_mismatch", "分轨音频长度与所选源帧范围不一致。")
                }
                val id = newStudioId()
                val path = "renders/$id.wav"
                val wav = ctx.file(path, false)
                published.add(wav)
                val levels = StemLevels(rate, channels, range.count)
                val written = LocalStudioAudio.writeStream(wav, rate, channels, check = ctx::checkCancelled) { append ->
                    readRaw(raw, range.count * channels, ctx) { samples -> levels.consume(samples); append(samples) }
                }
                val measurements = levels.result()
                if (written != range.count) throw LocalStudioException("stem_alignment_mismatch", "分轨文件未完整写入。")
                val metadata = JSONObject().put("stem", stem).put("stem_group", group).put("source_asset_id", asset.getString("id"))
                    .put("source_start_frame", range.start).put("source_frame_count", range.count)
                    .put("model_id", UMX_ID).put("model_version", "umxhq-int8")
                    .put("separation_cache_version", 1).put("source_file_identity", sourceIdentity)
                    .put("separation_levels", measurements)
                val output = LocalStudioMedia.audioAsset(id, wav, path, rate, channels, written, stem, metadata)
                operations.put(LocalStudioMedia.register(output))
                artifacts.put(path)
                records.put(JSONObject().put("stem", stem).put("asset_id", id).put("levels", measurements))
            }
            ctx.progress(1.0, "分轨文件已写入，等待应用到工程")
            return ctx.result(operations, artifacts).put("reused", false).put("stems", records).put("stem_group", group)
                .put("warnings", JSONArray().put("四个声部由 Open-Unmix 模型估计，分窗边界和串音情况需要回听。"))
        } catch (error: Exception) {
            published.forEach { it.delete() }
            throw error
        } finally {
            outputs.values.forEach { runCatching { it.close() } }
            work.deleteRecursively()
        }
    }

    private fun writeRaw(file: File, samples: FloatArray, ctx: LocalStudioJobContext) {
        DataOutputStream(file.outputStream().buffered(64 * 1024)).use { stream ->
            for (i in samples.indices) {
                if (i % 16384 == 0) ctx.checkCancelled()
                stream.writeInt(Integer.reverseBytes(samples[i].toRawBits()))
            }
        }
    }

    private fun readRaw(file: File, sampleCount: Long, ctx: LocalStudioJobContext, append: (FloatArray) -> Unit) {
        DataInputStream(file.inputStream().buffered(64 * 1024)).use { stream ->
            var remaining = sampleCount
            while (remaining > 0) {
                ctx.checkCancelled()
                val samples = FloatArray(minOf(remaining, 16384L).toInt()) { Float.fromBits(Integer.reverseBytes(stream.readInt())) }
                if (samples.any { !it.isFinite() }) throw LocalStudioException("invalid_stem_audio", "分轨含有无效采样值。")
                append(samples)
                remaining -= samples.size
            }
        }
    }

    /** Lightweight levels collected during WAV output; no second model pass or true-peak scan. */
    private class StemLevels(private val rate: Int, private val channels: Int, frames: Long) {
        private val binFrames = maxOf((rate * .5).roundToLong(), (frames + 119) / 120)
        private var frame = 0L
        private var energy = 0.0
        private var peak = 0.0
        private var binEnergy = 0.0
        private var binPeak = 0.0
        private var binStart = 0L
        private val rmsBins = JSONArray()
        private val peakBins = JSONArray()
        private fun db(power: Double): Any = if (power > 0) kotlin.math.round(1000 * kotlin.math.log10(power)) / 100 else JSONObject.NULL
        private fun finishBin() {
            if (frame <= binStart) return
            rmsBins.put(db(binEnergy / ((frame - binStart) * channels)))
            peakBins.put(db(binPeak * binPeak))
            binStart = frame; binEnergy = 0.0; binPeak = 0.0
        }
        fun consume(samples: FloatArray) {
            for (first in samples.indices step channels) {
                for (channel in 0 until channels) {
                    val value = samples[first + channel].toDouble()
                    energy += value * value; binEnergy += value * value
                    peak = maxOf(peak, abs(value)); binPeak = maxOf(binPeak, abs(value))
                }
                frame++
                if (frame - binStart == binFrames) finishBin()
            }
        }
        fun result(): JSONObject {
            finishBin()
            return JSONObject().put("rms_dbfs", db(energy / (frame * channels)))
                .put("sample_peak_dbfs", db(peak * peak)).put("timeline", JSONObject()
                    .put("start_frame", 0).put("bin_frames", binFrames).put("end_frame", frame)
                    .put("rms_dbfs", rmsBins).put("sample_peak_dbfs", peakBins))
                .put("sample_rate", rate).put("frame_count", frame)
                .put("coordinate_system", "relative_to_separated_asset")
                .put("method", "unweighted PCM RMS and sample peak; not LUFS or perceptual separation confidence")
        }
    }
}
