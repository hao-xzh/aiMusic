package app.pipo.nativeapp.data.studio.local

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.roundToLong

internal object LocalStudioMedia {
    val tools = setOf("import_audio", "get_waveform", "search_assets", "tag_assets", "preview_asset", "remove_assets")

    suspend fun execute(tool: String, ctx: LocalStudioJobContext, args: JSONObject): JSONObject? = when (tool) {
        "import_audio" -> importAudio(ctx, args)
        "get_waveform" -> waveform(ctx, args)
        "search_assets" -> search(ctx, args)
        "tag_assets" -> tag(ctx, args)
        "preview_asset" -> preview(ctx, args)
        "remove_assets" -> remove(ctx, args)
        else -> null
    }

    private fun importAudio(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val relative = args.optString("path")
        if (!UPLOAD_PATH.matches(relative)) {
            throw LocalStudioException("invalid_upload_path", "请选择已传入手机制作目录的音频。")
        }
        val source = ctx.file(relative)
        val name = args.studioText("name", "导入音频", 200)
        val createTrack = args.studioBoolean("create_track", false)
        val target = args.optString("track_id").takeIf { it.isNotBlank() }
        if (createTrack && target != null || !createTrack && target == null &&
            (args.has("start_tick") || args.has("track_name"))) {
            throw LocalStudioException("invalid_import_track", "请选择一个现有音轨或创建新音轨。")
        }
        val start = args.studioLong("start_tick", 0, 0, MAX_STUDIO_TICK)
        val track = if (createTrack) {
            JSONObject().put("id", newStudioId()).put("kind", "audio")
                .put("name", args.studioText("track_name", "导入音频", 200))
        } else null
        if (target != null) ctx.editableAudioTrack(target)
        val rate = ctx.project.getInt("sample_rate")
        val channels = ctx.project.getInt("channels")
        if (args.studioBoolean("reuse_existing", true)) {
            val cached = ctx.project.getJSONArray("assets").objects().firstOrNull { prior ->
                val original = prior.metadata().optJSONObject("original")
                original?.optString("path") == relative && original.optLong("bytes") == source.length() &&
                    original.optLong("mtime_ms", -1) == source.lastModified() &&
                    prior.optInt("sample_rate") == rate && prior.optInt("channels") == channels &&
                    runCatching { assetFile(ctx, prior); true }.getOrDefault(false)
            }
            if (cached != null) {
                ctx.progress(1.0, "复用工程中已有的同版原曲音频")
                val operations = JSONArray()
                if (track != null) operations.put(JSONObject().put("type", "add_track").put("track", track))
                val placement = track?.optString("id") ?: target
                if (placement != null) operations.put(JSONObject().put("type", "add_clip").put("track_id", placement)
                    .put("clip", studioClip(ctx.project, cached.getString("id"), start, 0, cached.getLong("frames"), rate)))
                return ctx.result(operations).put("asset", cached).put("reused", true)
            }
        }
        val info = LocalStudioAudio.audioInfo(source)
        if (info.channels !in 1..2) {
            throw LocalStudioException("unsupported_channel_downmix", "多声道素材请先转为单声道或双声道。")
        }
        val original = JSONObject().put("path", relative)
            .put("bytes", source.length()).put("mtime_ms", source.lastModified()).put("format", source.extension)
            .put("sample_rate", info.sampleRate).put("channels", info.channels)
        if (source.extension == "wav") original.put("frames", info.frames)
        app.pipo.nativeapp.data.studio.StudioChatSources.sourceForPath(ctx.context, "android-local-v1", relative, source.length())?.let {
            original.put("source_track", app.pipo.nativeapp.data.NativeTrackJson.encode(it))
        }
        val metadata = JSONObject().put("original", original)
        val placement = track?.optString("id") ?: target
        val assetId = newStudioId()
        val work = ctx.file("media/.studio-$assetId/source.wav", false)
        work.parentFile?.mkdirs()
        val asset = try {
            ctx.progress(.05, "解码手机音频")
            val needsIntermediate = info.sampleRate != rate && source.extension != "wav"
            val pcmFile = if (needsIntermediate) {
                LocalStudioAudio.writeStream(work, info.sampleRate, info.channels, check = ctx::checkCancelled) { append ->
                    LocalStudioAudio.stream(source, check = ctx::checkCancelled) { block ->
                        if (block.sampleRate != info.sampleRate || block.channels != info.channels) invalidImportFormat()
                        append(block.samples)
                    }
                }
                work
            } else source
            val read: ((LocalStudioPcm) -> Unit) -> Unit = { consume ->
                if (info.sampleRate == rate) LocalStudioAudio.stream(pcmFile, check = ctx::checkCancelled, consume = consume)
                else LocalStudioAudio.streamWaveResampled(pcmFile, rate, check = ctx::checkCancelled, consume = consume)
            }
            publishStream(ctx, rate, channels, name, metadata, folder = "media", id = assetId) { append ->
                var frames = 0L
                read { pcm ->
                    if (pcm.sampleRate != rate || pcm.channels != info.channels) invalidImportFormat()
                    frames += pcm.frames
                    append(studioChannels(pcm, channels).samples)
                    if (info.frames > 0) {
                        val estimatedOutputFrames = info.frames * rate.toDouble() / info.sampleRate
                        ctx.progress(.12 + .83 * (frames / estimatedOutputFrames).coerceAtMost(1.0), "转换为工程音频格式")
                    }
                }
            }
        } finally {
            work.delete()
            work.parentFile?.delete()
        }
        val ordered = JSONArray().put(register(asset))
        if (track != null) ordered.put(JSONObject().put("type", "add_track").put("track", track))
        if (placement != null) {
            ordered.put(JSONObject().put("type", "add_clip").put("track_id", placement)
                .put("clip", studioClip(ctx.project, assetId, start, 0, asset.getLong("frames"), rate)))
        }
        return ctx.result(ordered, JSONArray().put(asset.getString("path"))).put("asset", asset).put("reused", false)
    }

    private fun invalidImportFormat(): Nothing =
        throw LocalStudioException("audio_conversion_mismatch", "解码音频的采样率或声道与素材格式不一致。")

    private fun waveform(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val asset = ctx.asset(args.optString("asset_id"))
        val path = assetFile(ctx, asset)
        val range = studioRange(asset, args)
        val rate = asset.getInt("sample_rate")
        val channels = asset.getInt("channels")
        val bins = minOf(args.studioLong("bins", 512, 1, 4096), range.count).toInt()
        if (bins * channels > 8192) {
            throw LocalStudioException("waveform_response_budget", "多声道波形桶数量过多，请减少 bins。")
        }
        val low = Array(bins) { FloatArray(channels) { Float.POSITIVE_INFINITY } }
        val high = Array(bins) { FloatArray(channels) { Float.NEGATIVE_INFINITY } }
        var offset = 0L
        var bin = 0
        while (offset < range.count) {
            val count = minOf(262_144L, range.count - offset)
            val pcm = readRegistered(asset, path, range.start + offset, count)
            for (frame in 0 until count.toInt()) {
                while (bin + 1 < bins && offset + frame >= (bin + 1) * range.count / bins) bin++
                for (channel in 0 until channels) {
                    val sample = pcm.samples[frame * channels + channel]
                    low[bin][channel] = minOf(low[bin][channel], sample)
                    high[bin][channel] = maxOf(high[bin][channel], sample)
                }
            }
            offset += count
            ctx.progress(offset.toDouble() / range.count, "读取波形")
        }
        fun points(values: Array<FloatArray>) = JSONArray(values.map { row -> JSONArray(row.map { it.toDouble() }) })
        return ctx.result().put("asset_id", asset.getString("id")).put("sample_rate", rate)
            .put("channels", channels).put("start_frame", range.start).put("frame_count", range.count)
            .put("bins", bins).put("min", points(low)).put("max", points(high))
    }

    private fun search(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val query = args.optString("query").trim().lowercase(Locale.ROOT)
        val tags = if (args.has("tags")) args.studioStrings("tags").map { it.lowercase(Locale.ROOT) }.toSet() else emptySet()
        val limit = args.studioLong("limit", 20, 1, 200).toInt()
        val offset = args.studioLong("offset", 0, 0, Int.MAX_VALUE.toLong()).toInt()
        val details = args.studioBoolean("include_details", false)
        val key = args.optString("key")
        val favorite = args.studioBoolean("favorite_only", false)
        val filterBpm = !args.isNull("bpm_min") || !args.isNull("bpm_max")
        val bpmMin = args.studioNumber("bpm_min", 0.0, 0.0, Double.MAX_VALUE)
        val bpmMax = args.studioNumber("bpm_max", 1000.0, bpmMin, Double.MAX_VALUE)
        val rows = JSONArray()
        var total = 0
        for (asset in ctx.project.optJSONArray("assets").objects()) {
            ctx.checkCancelled()
            val metadata = asset.metadata()
            val assetTags = metadata.optJSONArray("tags")?.let { array ->
                (0 until array.length()).map { array.optString(it).lowercase(Locale.ROOT) }
            }.orEmpty()
            val fields = listOf(asset.optString("name"), metadata.optString("name"), metadata.optString("timbre")) + assetTags
            if (fields.none { it.contains(query, ignoreCase = true) } || !assetTags.containsAll(tags) ||
                favorite && !metadata.optBoolean("favorite")) continue
            val analysis = metadata.optJSONObject("analysis") ?: JSONObject()
            val bpm = (analysis.optJSONObject("bpm")?.opt("value") ?: analysis.opt("bpm")) as? Number
            val actualKey = analysis.optJSONObject("key")?.optString("value") ?: analysis.optString("key")
            if (filterBpm && (bpm == null || bpm.toDouble() !in bpmMin..bpmMax) ||
                key.isNotBlank() && !actualKey.equals(key, ignoreCase = true)) continue
            total++
            if (total <= offset) continue
            if (rows.length() >= limit) continue
            val failure = try {
                assetFile(ctx, asset)
                null
            } catch (error: LocalStudioException) {
                JSONObject().put("code", error.code).put("message", error.message)
            }
            rows.put((if (details) asset.copyJson() else LocalStudioQuery.index(asset)).put("available", failure == null).put("failure", failure ?: JSONObject.NULL)
                .put("duration_seconds", asset.getLong("frames").toDouble() / asset.getInt("sample_rate")))
        }
        return ctx.result().put("assets", rows).put("total_matches", total).put("offset", offset).put("limit", limit)
            .put("next_offset", if (offset.toLong() + rows.length() < total) offset + rows.length() else JSONObject.NULL)
            .put("include_details", details).put("truncated", total > rows.length())
            .put("scope", "current_project").put("status", if (total == 0) "no_result" else "success")
    }

    private fun selected(ctx: LocalStudioJobContext, args: JSONObject): List<JSONObject> {
        val ids = args.studioStrings("asset_ids").distinct()
        if (ids.isEmpty()) throw LocalStudioException("invalid_asset_selection", "请选择至少一个素材。")
        return ids.map(ctx::asset)
    }

    private fun tag(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val assets = selected(ctx, args)
        val changes = args.optJSONObject("metadata")
            ?: throw LocalStudioException("invalid_asset_metadata", "请选择要修改的素材属性。")
        val keys = changes.keys().asSequence().toList()
        for (key in keys) {
            when (key) {
                "tags" -> if (changes.studioStrings(key).let { it.size > 40 || it.any { tag -> tag.length !in 1..60 } }) {
                    throw LocalStudioException("invalid_tags", "每个标签应为 1 到 60 个字符，最多 40 个标签。")
                }
                "favorite" -> changes.studioBoolean(key, false)
                "name", "timbre", "notes" -> if (changes.opt(key).let { it !is String || it.length > 2000 }) {
                    throw LocalStudioException("invalid_asset_metadata", "素材文本属性最多 2000 个字符。")
                }
                else -> throw LocalStudioException("invalid_asset_metadata", "素材元数据支持 tags、favorite、name、timbre、notes。")
            }
        }
        val operations = JSONArray(assets.map { asset ->
            val metadata = asset.metadata().copyJson()
            keys.forEach { metadata.put(it, changes.get(it)) }
            updateMetadata(asset, metadata)
        })
        return ctx.result(operations).put("asset_ids", JSONArray(assets.map { it.getString("id") }))
    }

    private fun preview(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val asset = ctx.asset(args.optString("asset_id"))
        assetFile(ctx, asset)
        val path = asset.getString("path")
        return ctx.result(artifacts = JSONArray().put(path)).put("path", path).put("asset_id", asset.getString("id"))
    }

    private fun remove(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val ids = selected(ctx, args).map { it.getString("id") }.toSet()
        val references = JSONArray()
        fun scan(value: Any?, path: String) {
            if (references.length() >= 40) return
            when (value) {
                is JSONObject -> value.keys().forEach { key ->
                    val item = value.opt(key)
                    val entry = "$path.$key"
                    if (key == "asset_id" && item is String && item in ids) {
                        if (references.length() < 40) references.put(JSONObject().put("asset_id", item).put("reference", entry))
                    } else scan(item, entry)
                }
                is JSONArray -> for (index in 0 until value.length()) scan(value.opt(index), "$path[$index]")
            }
        }
        scan(ctx.project.optJSONArray("tracks"), "tracks")
        scan(ctx.project.optJSONObject("metadata"), "metadata")
        if (references.length() > 0) {
            throw LocalStudioException("asset_in_use", "素材仍被工程数据引用，请先移除相关引用。",
                JSONObject().put("references", references), repair = "edit_referencing_objects")
        }
        return ctx.result(JSONArray(ids.map { JSONObject().put("type", "remove_asset").put("asset_id", it) }))
            .put("warnings", JSONArray().put("音频文件保留以支持撤销和历史工程恢复。")).put("deleted_files", JSONArray())
    }

    fun assetFile(ctx: LocalStudioJobContext, asset: JSONObject): File {
        val relative = asset.getString("path")
        val file = ctx.file(relative)
        if (!file.toPath().startsWith(File(ctx.root.canonicalFile, relative.substringBefore('/')).toPath())) {
            throw LocalStudioException("invalid_asset_path", "素材文件的实际位置与登记目录不一致。", repair = "reimport_asset")
        }
        val identity = asset.metadata().optJSONObject("file_identity")
        if (identity != null && (file.length() != identity.optLong("size") ||
            file.lastModified() != identity.optLong("mtime_ns") / 1_000_000)) {
            throw LocalStudioException("asset_file_changed", "素材文件已变更，请重新导入。", repair = "reimport_asset")
        }
        return file
    }

    fun readRegistered(asset: JSONObject, file: File, start: Long, count: Long): LocalStudioPcm {
        if (count > MAX_WORKING_SAMPLES / asset.getInt("channels")) {
            throw LocalStudioException("audio_memory_budget", "选中的音频超出手机处理预算，请缩短源帧范围。")
        }
        val pcm = LocalStudioAudio.read(file, start, count)
        if (pcm.frames != count || pcm.sampleRate != asset.getInt("sample_rate") || pcm.channels != asset.getInt("channels")) {
            throw LocalStudioException("asset_format_changed", "读取的音频与素材登记的帧数、采样率或声道不一致。")
        }
        return pcm
    }

    fun publishStream(
        ctx: LocalStudioJobContext, rate: Int, channels: Int, name: String, metadata: JSONObject,
        folder: String = "renders", id: String = newStudioId(), produce: ((FloatArray) -> Unit) -> Unit,
    ): JSONObject {
        val relative = "$folder/$id.wav"
        val file = ctx.file(relative, false)
        val frames = LocalStudioAudio.writeStream(file, rate, channels, check = ctx::checkCancelled, produce = produce)
        return audioAsset(id, file, relative, rate, channels, frames, name, metadata)
    }

    fun audioAsset(
        id: String, file: File, relative: String, rate: Int, channels: Int, frames: Long, name: String, metadata: JSONObject,
    ): JSONObject {
        metadata.put("file_identity", JSONObject().put("size", file.length()).put("mtime_ns", file.lastModified() * 1_000_000L))
        return JSONObject().put("id", id).put("path", relative).put("name", name)
            .put("sample_rate", rate).put("channels", channels).put("frames", frames).put("metadata", metadata)
    }

    fun register(asset: JSONObject) = JSONObject().put("type", "register_asset").put("asset", asset)

    fun updateMetadata(asset: JSONObject, metadata: JSONObject) = JSONObject().put("type", "update_asset")
        .put("asset_id", asset.getString("id")).put("changes", JSONObject().put("metadata", metadata))

    private val UPLOAD_PATH = Regex("media/[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.(wav|flac|mp3|m4a|aac|ogg|opus|mp4|aif|aiff)")
}

internal const val MAX_STUDIO_TICK = 100_000_000L
internal val MAX_WORKING_SAMPLES = (Runtime.getRuntime().maxMemory() / 12).coerceIn(4L shl 20, 32L shl 20)

internal data class StudioSourceRange(val start: Long, val count: Long) {
    val end: Long get() = start + count
}

internal fun studioRange(asset: JSONObject, args: JSONObject): StudioSourceRange {
    val frames = asset.getLong("frames")
    val start = args.studioLong("start_frame", 0, 0, frames - 1)
    return StudioSourceRange(start, args.studioLong("frame_count", frames - start, 1, frames - start))
}

internal fun JSONObject.metadata(): JSONObject = optJSONObject("metadata") ?: JSONObject()

internal fun JSONObject.studioLong(key: String, default: Long, min: Long, max: Long): Long {
    val raw = opt(key)
    val value = if (raw == null || raw == JSONObject.NULL) default else (raw as? Number)?.let {
        val number = it.toDouble()
        if (number.isFinite() && number == it.toLong().toDouble()) it.toLong() else null
    }
    if (value == null || value !in min..max) {
        throw LocalStudioException("invalid_audio_argument", "$key 必须为 $min 到 $max 之间的整数。")
    }
    return value
}

internal fun JSONObject.studioNumber(key: String, default: Double, min: Double, max: Double): Double {
    val raw = opt(key)
    val value = if (raw == null || raw == JSONObject.NULL) default else (raw as? Number)?.toDouble()
    if (value == null || !value.isFinite() || value !in min..max) {
        throw LocalStudioException("invalid_audio_argument", "$key 必须为 $min 到 $max 之间的数值。")
    }
    return value
}

internal fun JSONObject.studioText(key: String, default: String, max: Int): String {
    val value = (if (has(key)) opt(key) as? String else default)?.trim()
    if (value.isNullOrEmpty() || value.length > max) {
        throw LocalStudioException("invalid_audio_argument", "$key 必须为 1 到 $max 个字符。")
    }
    return value
}

internal fun JSONObject.studioBoolean(key: String, default: Boolean): Boolean {
    if (!has(key)) return default
    return opt(key) as? Boolean ?: throw LocalStudioException("invalid_audio_argument", "$key 必须为布尔值。")
}

internal fun JSONObject.studioStrings(key: String): List<String> {
    val array = optJSONArray(key) ?: throw LocalStudioException("invalid_audio_argument", "$key 必须为字符串数组。")
    return (0 until array.length()).map {
        array.opt(it) as? String ?: throw LocalStudioException("invalid_audio_argument", "$key 必须为字符串数组。")
    }
}

internal fun LocalStudioJobContext.editableAudioTrack(id: String): JSONObject {
    val track = track(id)
    if (track.optString("kind") != "audio") throw LocalStudioException("track_not_found", "请选择音频轨。")
    if (track.optBoolean("locked")) throw LocalStudioException("track_locked", "音轨已锁定。")
    return track
}

internal fun studioChannels(pcm: LocalStudioPcm, channels: Int): LocalStudioPcm {
    if (pcm.channels == channels) return pcm
    if (channels !in 1..2 || pcm.frames > MAX_WORKING_SAMPLES / channels) {
        throw LocalStudioException("audio_channel_budget", "手机制作支持单声道和双声道输出。")
    }
    val output = FloatArray(pcm.frames.toInt() * channels)
    for (frame in 0 until pcm.frames.toInt()) {
        val offset = frame * pcm.channels
        if (channels == 2 && pcm.channels > 1) {
            output[frame * 2] = pcm.samples[offset]
            output[frame * 2 + 1] = pcm.samples[offset + 1]
        } else {
            var mean = 0.0
            for (channel in 0 until pcm.channels) mean += pcm.samples[offset + channel]
            mean /= pcm.channels
            for (channel in 0 until channels) output[frame * channels + channel] = mean.toFloat()
        }
    }
    return LocalStudioPcm(pcm.sampleRate, channels, output)
}

internal fun studioClip(
    project: JSONObject, assetId: String, tick: Long, first: Long, count: Long, rate: Int, speed: Double = 1.0,
): JSONObject = JSONObject().put("id", newStudioId()).put("asset_id", assetId).put("start_tick", tick)
    .put("source_start_frame", first).put("source_frame_count", count)
    .put("length_ticks", (studioOffsetTick(project, tick, count.toDouble() / rate / speed) - tick).coerceAtLeast(1))

internal fun studioOffsetTick(project: JSONObject, tick: Long, seconds: Double): Long {
    val rate = project.getInt("sample_rate")
    return LocalStudioProject.frameToTick(project, LocalStudioProject.tickToFrame(project, tick) + (seconds * rate).roundToLong())
}
