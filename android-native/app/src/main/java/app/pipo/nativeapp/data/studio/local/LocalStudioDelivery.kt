package app.pipo.nativeapp.data.studio.local

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.CheckedOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong

internal object LocalStudioDelivery {
    val tools = setOf("compare_versions", "archive_project", "restore_project", "export_deliverables")
    private const val archiveBytes = 4L * 1024 * 1024 * 1024
    private const val entryLimit = 10_000
    private const val projectBytes = 32L * 1024 * 1024
    private const val manifestBytes = 4L * 1024 * 1024

    suspend fun execute(tool: String, ctx: LocalStudioJobContext, args: JSONObject): JSONObject? = when (tool) {
        "compare_versions" -> compare(ctx, args)
        "archive_project" -> archive(ctx)
        "restore_project" -> restore(ctx, args)
        "export_deliverables" -> deliver(ctx, args)
        else -> null
    }

    private fun compare(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val ids = args.optJSONArray("asset_ids")?.strings().orEmpty()
        if (ids.size !in 2..4 || ids.distinct().size != ids.size) {
            throw LocalStudioException("invalid_comparison", "请选择 2–4 个不同音频版本。")
        }
        val assets = ids.map(ctx::asset)
        if (assets.map { it.getInt("sample_rate") to it.getInt("channels") }.distinct().size != 1) {
            throw LocalStudioException("comparison_format_mismatch", "比较版本须具有一致采样率和声道。")
        }
        val common = assets.minOf { it.getLong("frames") }
        val start = LocalStudioMetering.integer(args, "start_frame", 0, common - 1, 0)
        val count = LocalStudioMetering.integer(args, "frame_count", 1, common - start, common - start)
        val queries = ids.map { JSONObject().put("asset_id", it).put("start_frame", start).put("frame_count", count) }
        val metering = queries.mapIndexed { index, query ->
            ctx.progress(index / (2.0 * ids.size), "正在测量 A/B 比较版本")
            LocalStudioMetering.measure(ctx, query)
        }
        val loudness = metering.map { it.optDouble("integrated_lufs") }
        if (loudness.any { !it.isFinite() }) {
            throw LocalStudioException("comparison_loudness_unmeasurable", "至少一个版本没有可比的门控响度，请选择可听的共同区间。")
        }
        val target = loudness.minOrNull()!!
        val outputs = JSONArray()
        val operations = JSONArray()
        val artifacts = JSONArray()
        try {
            for (i in ids.indices) {
                val input = LocalStudioMetering.source(ctx, queries[i])
                val gain = target - loudness[i]
                val multiplier = 10.0.pow(gain / 20).toFloat()
                val label = ('A' + i).toString()
                val id = newStudioId()
                val relative = "renders/$id.wav"
                val file = ctx.file(relative, false)
                artifacts.put(relative)
                LocalStudioMetering.requireSpace(ctx, count * input.wav.channels * 4 + 4096)
                LocalStudioAudio.writeStream(file, input.wav.rate, input.wav.channels, check = ctx::checkCancelled) { append ->
                    LocalStudioAudio.stream(input.file, start, count, check = ctx::checkCancelled) { pcm ->
                        for (j in pcm.samples.indices) pcm.samples[j] *= multiplier
                        append(pcm.samples)
                    }
                }
                input.verify()
                val asset = LocalStudioMetering.asset(id, relative, LocalStudioMetering.wavInfo(file), "A/B $label",
                    JSONObject().put("comparison_source", ids[i]).put("source_start_frame", start)
                        .put("frame_count", count).put("gain_db", gain).put("matched_target_lufs", target))
                operations.put(LocalStudioMetering.registration(asset))
                val matched = LocalStudioMetering.measure(ctx, JSONObject().put("path", asset.getString("path")))
                val measuredLufs = matched.optDouble("integrated_lufs")
                outputs.put(JSONObject().put("label", label).put("source_asset_id", ids[i]).put("asset_id", asset.getString("id"))
                    .put("path", asset.getString("path")).put("gain_db", gain).put("measurement", metering[i])
                    .put("matched_measurement", matched)
                    .put("loudness_matched", measuredLufs.isFinite() && kotlin.math.abs(measuredLufs - target) <= 0.5))
                ctx.progress(0.5 + (i + 1) / (2.0 * ids.size), "已生成并复测 A/B 版本")
            }
            return ctx.result(operations, artifacts).put("versions", outputs).put("comparison_id", newStudioId())
                .put("target_lufs", target).put("preferred_version", JSONObject.NULL)
        } catch (e: Exception) {
            deleteArtifacts(ctx, artifacts)
            throw e
        }
    }

    private fun archive(ctx: LocalStudioJobContext): JSONObject {
        val snapshot = ctx.project
        if (hasExternalPresetPath(snapshot.getJSONArray("tracks"))) {
            throw LocalStudioException("preset_plugin_unavailable", "手机无法验证外置插件预设；请先在工作站归档预设，或使用已冻结音轨。",
                repair = "archive_external_presets_on_workstation")
        }
        val media = linkedMapOf<String, File>()
        for (asset in snapshot.getJSONArray("assets").objects()) {
            val path = asset.getString("path")
            if (!mediaPath(path)) throw LocalStudioException("invalid_artifact_path", "工程媒体路径无效。")
            media[path] = ctx.file(path)
        }
        val size = media.values.sumOf(File::length)
        if (media.size > entryLimit - 2 || size > archiveBytes) archiveBudget()
        val manifest = JSONObject().put("format", "pipo-studio-project").put("version", 1)
            .put("project_id", snapshot.getString("id")).put("revision", snapshot.getLong("revision"))
            .put("media", JSONArray(media.keys)).put("excluded", JSONArray(listOf("plugin_binaries", "models", "workstation_credentials")))
            .put("restoration", "Install matching plugins or use valid frozen tracks. No model/plugin license is transferred.")
        val projectJson = snapshot.toString().toByteArray()
        val manifestJson = manifest.toString().toByteArray()
        if (projectJson.size > projectBytes || manifestJson.size > manifestBytes ||
            size + projectJson.size + manifestJson.size > archiveBytes) archiveBudget()
        LocalStudioMetering.requireSpace(ctx, size + projectJson.size + manifestJson.size + 4L * 1024 * 1024)
        val relative = "renders/${newStudioId()}-project.zip"
        val file = ctx.file(relative, false)
        file.parentFile?.mkdirs()
        var complete = false
        try {
            ZipOutputStream(file.outputStream().buffered()).use { zip ->
                zip.setLevel(1)
                zip.putNextEntry(ZipEntry("project.json"))
                zip.write(projectJson)
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifestJson)
                zip.closeEntry()
                for ((index, entry) in media.entries.withIndex()) {
                    val (path, source) = entry
                    zip.putNextEntry(ZipEntry("content/$path"))
                    source.inputStream().buffered().use { copy(ctx, it, zip, source.length()) }
                    zip.closeEntry()
                    ctx.progress((index + 1.0) / media.size, "正在归档工程媒体")
                }
            }
            ctx.progress(1.0, "工程归档已写入")
            complete = true
            return ctx.result(artifacts = JSONArray().put(relative)).put("manifest", manifest).put("media_bytes", size)
        } finally {
            if (!complete) file.delete()
        }
    }

    private fun restore(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        if (ctx.project.getJSONArray("tracks").length() != 0 || ctx.project.getJSONArray("assets").length() != 0) {
            throw LocalStudioException("restore_target_not_empty", "请使用空工程恢复归档。")
        }
        val path = args.optString("path")
        if (!mediaPath(path) || !path.endsWith(".zip", ignoreCase = true)) {
            throw LocalStudioException("invalid_archive_path", "请选择已导入的工程 ZIP。")
        }
        val source = ctx.file(path)
        if (source.length() > archiveBytes + 16L * 1024 * 1024) archiveBudget()
        val folder = "renders/${newStudioId()}-restored"
        val destination = ctx.file(folder, false)
        var complete = false
        try {
            ZipFile(source).use { zip ->
                if (zip.size() > entryLimit) archiveBudget()
                val entries = linkedMapOf<String, ZipEntry>()
                var bytes = 0L
                val all = zip.entries()
                while (all.hasMoreElements()) {
                    ctx.checkCancelled()
                    val entry = all.nextElement()
                    val name = if (entry.isDirectory) entry.name.removeSuffix("/") else entry.name
                    if (!LocalStudioMetering.safeEntry(name)) {
                        throw LocalStudioException("unsafe_archive_entry", "归档包含不安全路径。")
                    }
                    if (entries.put(name, entry) != null || entry.size < 0 || entry.size > archiveBytes - bytes) archiveBudget()
                    bytes += entry.size
                }
                fun json(name: String, maximum: Long): JSONObject {
                    val entry = entries[name] ?: invalidArchive()
                    if (entry.isDirectory || entry.size > maximum) invalidArchive()
                    val output = java.io.ByteArrayOutputStream()
                    extract(ctx, zip, entry, output)
                    return try { JSONObject(output.toString(Charsets.UTF_8.name())) } catch (_: org.json.JSONException) { invalidArchive() }
                }
                val manifest = json("manifest.json", manifestBytes)
                if (manifest.optString("format") != "pipo-studio-project" || manifest.opt("version") != 1) {
                    throw LocalStudioException("unsupported_project_archive", "不支持此工程归档版本。")
                }
                val snapshot = LocalStudioProject.validate(json("project.json", projectBytes))
                if (snapshot.getString("id") != manifest.optString("project_id") ||
                    snapshot.getLong("revision") != manifest.optLong("revision", -1L)) invalidArchive()
                if (snapshot.getInt("sample_rate") != ctx.project.getInt("sample_rate") || snapshot.getInt("channels") != ctx.project.getInt("channels")) {
                    throw LocalStudioException("restore_format_mismatch", "空工程的采样率和声道须与归档一致。",
                        JSONObject().put("sample_rate", snapshot.getInt("sample_rate")).put("channels", snapshot.getInt("channels")))
                }
                val names = manifest.optJSONArray("media")?.strings() ?: invalidArchive()
                val required = snapshot.getJSONArray("assets").objects().map { it.getString("path") }.toSet()
                if (names.size != names.toSet().size || names.toSet() != required || names.any { !mediaPath(it) || entries["content/$it"]?.isDirectory != false }) {
                    throw LocalStudioException("archive_media_missing", "归档媒体缺失、重复或与工程不一致。")
                }
                LocalStudioMetering.requireSpace(ctx, names.sumOf { entries.getValue("content/$it").size } + 4096)
                val mapping = linkedMapOf<String, String>()
                val artifacts = JSONArray()
                for ((index, name) in names.withIndex()) {
                    val extension = name.substringAfterLast('/').substringAfterLast('.', "")
                    val suffix = if (extension.matches(Regex("[A-Za-z0-9]{1,15}"))) ".$extension" else ""
                    val relative = "$folder/${newStudioId()}$suffix"
                    val output = ctx.file(relative, false)
                    output.parentFile?.mkdirs()
                    val entry = entries.getValue("content/$name")
                    // Entries are written as fresh regular files; no ZIP permissions or symlink targets are applied.
                    output.outputStream().buffered().use { extract(ctx, zip, entry, it) }
                    mapping[name] = relative
                    artifacts.put(relative)
                    ctx.progress((index + 1.0) / names.size, "正在恢复工程媒体")
                }
                val rewritten = (rewrite(snapshot, mapping) as JSONObject)
                    .put("id", ctx.project.getString("id")).put("revision", ctx.project.getLong("revision"))
                val originalPaths = snapshot.getJSONArray("assets").objects().associate {
                    it.getString("id") to it.getString("path")
                }
                for (asset in rewritten.getJSONArray("assets").objects()) {
                    ctx.checkCancelled()
                    val restored = ctx.file(asset.getString("path"))
                    if (restored.extension.equals("wav", ignoreCase = true)) {
                        val wav = LocalStudioMetering.wavInfo(restored)
                        if (wav.rate != asset.getInt("sample_rate") || wav.channels != asset.getInt("channels") ||
                            wav.frames != asset.getLong("frames")) invalidArchive()
                        asset.put("sample_rate", wav.rate).put("channels", wav.channels).put("frames", wav.frames)
                    }
                    asset.getJSONObject("metadata")
                        .put("archived_asset_path", originalPaths.getValue(asset.getString("id")))
                        .put("file_identity", JSONObject().put("size", restored.length())
                            .put("mtime_ns", restored.lastModified() * 1_000_000L))
                }
                var invalidatedFreezes = 0
                for (track in rewritten.getJSONArray("tracks").objects()) {
                    val freeze = track.remove("freeze") as? JSONObject ?: continue
                    track.put("archived_freeze", JSONObject().put("rendered_asset_id", freeze.opt("asset_id"))
                        .put("render_context", freeze.opt("render_context")))
                    invalidatedFreezes++
                }
                val validated = LocalStudioProject.validate(rewritten)
                val metadata = validated.getJSONObject("metadata").put("restored_from", manifest.getString("project_id"))
                    .put("restored_from_revision", manifest.getLong("revision"))
                val ops = JSONArray()
                    .put(JSONObject().put("type", "set_tempo_map").put("tempo_map", validated.getJSONArray("tempo_map")))
                    .put(JSONObject().put("type", "set_sections").put("sections", validated.getJSONArray("sections")))
                    .put(JSONObject().put("type", "set_project_metadata").put("metadata", metadata))
                validated.getJSONArray("assets").objects().forEach { ops.put(LocalStudioMetering.registration(it)) }
                validated.getJSONArray("tracks").objects().forEach { ops.put(JSONObject().put("type", "add_track").put("track", it)) }
                LocalStudioProject.applyOperations(ctx.project, ops)
                ctx.progress(1.0, "归档已恢复，等待应用工程变更")
                complete = true
                val warnings = JSONArray().put("插件与模型须在目标工作站单独配置；归档没有包含插件二进制。")
                if (invalidatedFreezes > 0) warnings.put("已保留冻结音频素材，恢复后的轨道须重新冻结才能使用缓存。")
                return ctx.result(ops, artifacts).put("restored_media", mapping.size)
                    .put("invalidated_freezes", invalidatedFreezes).put("warnings", warnings)
            }
        } catch (_: ZipException) {
            invalidArchive()
        } finally {
            if (!complete) destination.deleteRecursively()
        }
    }

    private suspend fun deliver(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val variants = args.opt("variant_track_ids")
        if (variants != null && (variants !is JSONObject || variants.length() > 4)) {
            throw LocalStudioException("variant_budget", "最多提供四种轨道组合。")
        }
        val mastering = args.opt("mastering")
        if (mastering != null && mastering !is JSONObject) throw LocalStudioException("invalid_master_mode", "母带参数应是一个对象。")
        val includeStems = args.audioBool("include_stems", false)
        val includeArchive = args.audioBool("include_archive", false)
        if (args.audioBool("include_midi", false)) throw LocalStudioException("tool_retired", "MIDI 导出已移除，请导出混音音频。")
        val renderArgs = args.copyJson().put("include_stems", includeStems)
        preflightDelivery(ctx, renderArgs, mastering as? JSONObject, variants as? JSONObject, includeArchive)
        val artifacts = JSONArray()
        val operations = JSONArray()
        try {
            val render = LocalStudioAudio.render(stage(ctx, 0.0, 0.40), renderArgs)
            artifacts.append(render.getJSONArray("artifacts"))
            operations.append(render.getJSONArray("proposed_operations"))
            val mixPath = render.getJSONObject("asset").getString("path")
            var deliveryAsset = render.getJSONObject("asset")
            val master = if (mastering is JSONObject) {
                val params = mastering.copyJson()
                params.remove("asset_id")
                val result = LocalStudioMetering.normalize(stage(ctx, 0.40, 0.62), params.put("path", mixPath))
                artifacts.append(result.getJSONArray("artifacts"))
                operations.append(result.getJSONArray("proposed_operations"))
                deliveryAsset = result.getJSONObject("asset")
                JSONObject().put("path", result.getJSONObject("asset").getString("path")).put("measurement", result.getJSONObject("after"))
            } else JSONObject().put("path", mixPath).put("floating_mix", true)
                .put("sample_peak", render.getDouble("sample_peak"))

            val variantPaths = JSONObject()
            if (variants is JSONObject) for ((i, name) in variants.keys().asSequence().withIndex()) {
                val trackIds = variants.optJSONArray(name)?.strings().orEmpty()
                if (name.isBlank() || trackIds.isEmpty() || trackIds.toSet().size != trackIds.size) {
                    throw LocalStudioException("invalid_track_selection", "交付变体须命名并指定不重复的音轨。")
                }
                val width = 0.13 / variants.length()
                val variant = LocalStudioAudio.render(stage(ctx, 0.67 + width * i, 0.67 + width * (i + 1)),
                    args.copyJson().put("track_ids", JSONArray(trackIds)).put("include_stems", false))
                artifacts.append(variant.getJSONArray("artifacts"))
                variantPaths.put(name, variant.getJSONObject("asset").getString("path"))
            }

            if (includeArchive) {
                val archiveContext = ctx.withProject(LocalStudioProject.applyOperations(ctx.project, operations),
                    progressOffset = 0.80, progressScale = 0.17)
                val archive = archive(archiveContext)
                artifacts.append(archive.getJSONArray("artifacts"))
            }
            val id = newStudioId()
            val cue = "renders/$id-delivery.cue"
            artifacts.put(cue)
            val descriptor = render.getJSONObject("asset").getJSONObject("metadata").getJSONObject("render")
            writeCue(ctx, cue, master.getString("path"), descriptor.getLong("start_tick"), descriptor.getLong("end_tick"),
                mastering as? JSONObject)
            val description = JSONObject().put("project_id", ctx.project.getString("id")).put("name", ctx.project.getString("name"))
                .put("revision", ctx.project.getLong("revision")).put("master", master)
                .put("asset_id", deliveryAsset.getString("id"))
                .put("stems", render.getJSONArray("stems")).put("variants", variantPaths).put("artifacts", JSONArray(artifacts.toString()))
                .put("cue", cue).put("warnings", render.optJSONArray("warnings") ?: JSONArray()).put("listening_verified", false)
                .put("exchange", JSONObject().put("audio", "WAV").apply {
                    if (includeArchive) put("project", "Pipo ZIP")
                }.put("cue", "WAV cue sheet").put("ableton_als_roundtrip", false))
            val manifest = "renders/$id-delivery.json"
            artifacts.put(manifest)
            ctx.file(manifest, false).writeText(description.toString(2))
            ctx.progress(1.0, "交付文件已生成")
            return ctx.result(operations, artifacts).put("asset", deliveryAsset).put("delivery", description)
        } catch (e: Exception) {
            deleteArtifacts(ctx, artifacts)
            throw e
        }
    }

    /** Reject known oversized output before rendering, without treating an archive as playback. */
    private fun preflightDelivery(ctx: LocalStudioJobContext, args: JSONObject, mastering: JSONObject?,
                                  variants: JSONObject?, includeArchive: Boolean) {
        val mixBytes = LocalStudioAudio.estimatedRenderBytes(ctx.project, args.copyJson().put("include_stems", false))
        var audioBytes = LocalStudioAudio.estimatedRenderBytes(ctx.project, args)
        var registeredAudioBytes = mixBytes
        if (mastering != null) {
            val channels = ctx.project.getInt("channels")
            val sourceRate = ctx.project.getInt("sample_rate")
            val rate = LocalStudioMetering.integer(mastering, "sample_rate", 8000, 192000,
                sourceRate.coerceAtMost(192000).toLong())
            val depth = LocalStudioMetering.integer(mastering, "bit_depth", 16, 24, 24)
            if (depth !in setOf(16L, 24L)) throw LocalStudioException("invalid_master_bit_depth", "母带 WAV 位深必须为 16 或 24。")
            val sourceFrames = (mixBytes - 56L) / (channels * 4L)
            val start = LocalStudioMetering.integer(mastering, "start_frame", 0, sourceFrames - 1, 0)
            val count = LocalStudioMetering.integer(mastering, "frame_count", 1, sourceFrames - start, sourceFrames - start)
            val frames = (count * rate.toDouble() / sourceRate).roundToLong().coerceAtLeast(1L)
            val dataBytes = frames * channels * (depth / 8)
            val masterBytes = 44L + dataBytes + (dataBytes and 1L)
            audioBytes += masterBytes
            registeredAudioBytes += masterBytes
        }
        if (variants != null) for (name in variants.keys()) {
            val ids = variants.optJSONArray(name)?.strings().orEmpty()
            if (name.isBlank() || ids.isEmpty() || ids.toSet().size != ids.size)
                throw LocalStudioException("invalid_track_selection", "交付变体须命名并指定不重复的音轨。")
            audioBytes += LocalStudioAudio.estimatedRenderBytes(ctx.project,
                args.copyJson().put("track_ids", JSONArray(ids)).put("include_stems", false))
        }
        var archiveUpperBound = 0L
        if (includeArchive) {
            val sourceBytes = ctx.project.getJSONArray("assets").objects().map { it.getString("path") }
                .distinct().sumOf { ctx.file(it).length() }
            // ZIP and the standalone audio belong to the same job budget. Do not
            // assume a compression ratio for arbitrary source audio or metadata.
            archiveUpperBound = sourceBytes + registeredAudioBytes + projectBytes + manifestBytes + 4L * 1024 * 1024
            if (archiveUpperBound > archiveBytes) {
                throw LocalStudioException("archive_budget", "预计工程归档超过 4 GiB，请先交付完整混音，再单独整理工程素材。",
                    repair = "export_without_archive")
            }
        }
        val available = (ctx.root.usableSpace - LocalStudioJobs.MIN_FREE_BYTES).coerceAtLeast(0L)
        val budget = min(LocalStudioJobs.MAX_ARTIFACT_BYTES, available)
        val estimatedBytes = audioBytes + archiveUpperBound + 4L * 1024 * 1024
        if (estimatedBytes > budget) {
            throw LocalStudioException("job_artifact_budget", "预计导出文件超过产物预算，尚未开始渲染。可只导出完整混音，分轨和归档另行选择。",
                JSONObject().put("estimated_audio_bytes", audioBytes).put("estimated_output_bytes", estimatedBytes)
                    .put("maximum_bytes", LocalStudioJobs.MAX_ARTIFACT_BYTES).put("available_output_bytes", budget)
                    .put("include_stems", args.getBoolean("include_stems")).put("include_archive", includeArchive),
                repair = "export_mix_only_or_reduce_render_range")
        }
    }

    private fun stage(ctx: LocalStudioJobContext, start: Double, end: Double) =
        ctx.withProject(ctx.project, progressOffset = start, progressScale = end - start)

    private fun writeCue(ctx: LocalStudioJobContext, relative: String, audio: String, start: Long, end: Long, mastering: JSONObject?) {
        val rate = ctx.project.getInt("sample_rate")
        val startFrame = LocalStudioProject.tickToFrame(ctx.project, start) + (mastering?.optLong("start_frame", 0) ?: 0)
        val endFrame = min(LocalStudioProject.tickToFrame(ctx.project, end),
            startFrame + (mastering?.optLong("frame_count", Long.MAX_VALUE - startFrame) ?: (Long.MAX_VALUE - startFrame)))
        val sections = ctx.project.getJSONArray("sections").objects()
            .sortedBy { it.getLong("start_tick") }
            .mapNotNull {
                val frame = LocalStudioProject.tickToFrame(ctx.project, it.getLong("start_tick"))
                if (frame in startFrame until endFrame) (frame - startFrame) * 75 / rate to it.optString("name", "Section") else null
            }.distinctBy { it.first }
        val tracks = if (sections.firstOrNull()?.first == 0L) sections else listOf(0L to ctx.project.getString("name")) + sections
        fun quote(value: String) = "\"" + value.replace(Regex("[\"\\p{Cntrl}]"), " ") + "\""
        val content = buildString {
            appendLine("TITLE " + quote(ctx.project.getString("name")))
            appendLine("FILE " + quote(audio.removePrefix("renders/")) + " WAVE")
            for ((index, track) in tracks.take(99).withIndex()) {
                val (frame, name) = track
                appendLine(String.format(Locale.ROOT, "  TRACK %02d AUDIO", index + 1))
                appendLine("    TITLE " + quote(name))
                appendLine(String.format(Locale.ROOT, "    INDEX 01 %02d:%02d:%02d", frame / 4500, frame / 75 % 60, frame % 75))
            }
        }
        ctx.file(relative, false).writeText(content)
    }

    private fun extract(ctx: LocalStudioJobContext, zip: ZipFile, entry: ZipEntry, output: OutputStream) {
        val checksum = CRC32()
        val checked = CheckedOutputStream(output, checksum)
        zip.getInputStream(entry).use { copy(ctx, it, checked, entry.size) }
        if (checksum.value != entry.crc) invalidArchive()
    }

    private fun copy(ctx: LocalStudioJobContext, input: InputStream, output: OutputStream, size: Long) {
        val buffer = ByteArray(64 * 1024)
        var left = size
        while (left > 0L) {
            ctx.checkCancelled()
            val count = input.read(buffer, 0, min(buffer.size.toLong(), left).toInt())
            if (count <= 0) invalidArchive()
            output.write(buffer, 0, count)
            left -= count
        }
        if (input.read() >= 0) archiveBudget()
    }

    private fun rewrite(value: Any, mapping: Map<String, String>): Any = when (value) {
        is JSONObject -> JSONObject().also { output ->
            for (key in value.keys()) if (key != "file_identity") output.put(key, rewrite(value.get(key), mapping))
            // Measurement and render provenance describes the original file, even when its path was remapped.
            if (!output.has("archived_file_identity") && !value.isNull("file_identity")) {
                output.put("archived_file_identity", value.get("file_identity"))
                val sourcePath = value.opt("path") as? String
                if (sourcePath != null && sourcePath in mapping && !output.has("archived_asset_path")) {
                    output.put("archived_asset_path", sourcePath)
                }
            }
        }
        is JSONArray -> JSONArray().also { output -> for (index in 0 until value.length()) output.put(rewrite(value.get(index), mapping)) }
        is String -> mapping[value] ?: value
        else -> value
    }

    private fun hasExternalPresetPath(value: Any): Boolean = when (value) {
        is JSONObject -> !value.isNull("preset_path") || value.keys().asSequence().any { hasExternalPresetPath(value.get(it)) }
        is JSONArray -> (0 until value.length()).any { hasExternalPresetPath(value.get(it)) }
        else -> false
    }

    private fun mediaPath(path: String) = path.substringBefore('/') in setOf("media", "renders") && '/' in path && LocalStudioMetering.safeEntry(path)
    private fun archiveBudget(): Nothing = throw LocalStudioException("archive_budget_exceeded", "归档存在重复条目或超出文件数/容量预算。")
    private fun invalidArchive(): Nothing = throw LocalStudioException("invalid_project_archive", "归档缺少有效工程清单或实际数据长度不符。")
    private fun JSONArray.strings(): List<String> = (0 until length()).map {
        get(it) as? String ?: throw LocalStudioException("invalid_argument", "数组中须提供有效文本。")
    }
    private fun JSONArray.append(values: JSONArray) { for (index in 0 until values.length()) put(values.get(index)) }
    private fun deleteArtifacts(ctx: LocalStudioJobContext, artifacts: JSONArray) {
        for (path in artifacts.strings().asReversed()) {
            val file = ctx.file(path, false)
            file.delete()
            if (file.parentFile?.name?.startsWith("master-") == true) file.parentFile?.delete()
        }
    }

}
