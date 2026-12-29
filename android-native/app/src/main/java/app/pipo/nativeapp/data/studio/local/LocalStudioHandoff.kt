package app.pipo.nativeapp.data.studio.local

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.pow
import kotlin.math.roundToLong

/** Applies the agent's explicit musical decisions to aligned stems. Never searches for cut points. */
internal object LocalStudioHandoff {
    val tools = setOf("arrange_stem_handoff")
    private val layers = listOf("vocals", "drums", "bass", "other")

    private data class Source(val stems: Map<String, JSONObject>, val first: Long, val gain: Double)

    private fun source(ctx: LocalStudioJobContext, args: JSONObject, count: Long): Source {
        if (args.keys().asSequence().any { it !in setOf("stem_group", "source_start_frame", "gain_db") }) {
            throw LocalStudioException("invalid_handoff_source", "源声部参数只支持 stem_group、source_start_frame、gain_db。")
        }
        val group = args.getString("stem_group")
        val stems = ctx.project.getJSONArray("assets").objects()
            .filter { it.metadata().optString("stem_group") == group }
        if (group.isBlank() || stems.size != layers.size || stems.map { it.metadata().optString("stem") }.toSet() != layers.toSet()) {
            throw LocalStudioException("incomplete_stem_group", "需要同次分离并已应用到工程的 vocals、drums、bass、other 四个声部。")
        }
        val first = args.studioLong("source_start_frame", 0, 0, Long.MAX_VALUE)
        val frames = stems.first().getLong("frames")
        val identity = stems.first().metadata()
        if (first > frames || count > frames - first || stems.any {
                it.getLong("frames") != frames || it.getInt("sample_rate") != ctx.project.getInt("sample_rate") ||
                    it.getInt("channels") != ctx.project.getInt("channels") ||
                    it.metadata().optString("source_asset_id") != identity.optString("source_asset_id") ||
                    it.metadata().optLong("source_start_frame") != identity.optLong("source_start_frame")
            }) {
            throw LocalStudioException("stem_alignment_mismatch", "分轨须与工程采样率、声道一致，且完整覆盖指定接缝；source_start_frame 是分轨文件内坐标。")
        }
        stems.forEach { LocalStudioMedia.assetFile(ctx, it) }
        return Source(stems.associateBy { it.metadata().getString("stem") }, first,
            args.studioNumber("gain_db", 0.0, -24.0, 12.0))
    }

    suspend fun execute(tool: String, ctx: LocalStudioJobContext, args: JSONObject): JSONObject? {
        if (tool != "arrange_stem_handoff") return null
        if (args.keys().asSequence().any { it !in setOf("handoff_id", "start_tick", "duration_ms", "outgoing", "incoming", "handoffs") }) {
            throw LocalStudioException("invalid_handoff_argument", "交接参数含不支持的字段；请依据工具能力表修正，不会自动忽略变速或其它处理。")
        }
        val rate = ctx.project.getInt("sample_rate")
        val startTick = args.studioLong("start_tick", 0, 0, MAX_STUDIO_TICK)
        val startFrame = LocalStudioProject.tickToFrame(ctx.project, startTick)
        val duration = args.studioNumber("duration_ms", Double.NaN, 100.0, 300_000.0)
        val endTick = studioOffsetTick(ctx.project, startTick, duration / 1000)
        if (endTick <= startTick || endTick > MAX_STUDIO_TICK) {
            throw LocalStudioException("invalid_handoff_range", "交接范围超出工程时间轴。")
        }
        val endFrame = LocalStudioProject.tickToFrame(ctx.project, endTick)
        val count = endFrame - startFrame
        val outgoing = source(ctx, args.getJSONObject("outgoing"), count)
        val incoming = source(ctx, args.getJSONObject("incoming"), count)
        val id = if (args.has("handoff_id")) args.getString("handoff_id").also {
            if (runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false).not()) {
                throw LocalStudioException("invalid_handoff_id", "修改时须使用上次返回的 handoff_id。")
            }
        } else newStudioId()
        val existing = ctx.project.getJSONArray("tracks").objects().filter { it.metadata().optString("handoff_id") == id }
        if (args.has("handoff_id") && (existing.size != 8 || existing.map {
                it.metadata().optString("handoff_side") to it.metadata().optString("stem")
            }.toSet() != listOf("outgoing", "incoming").flatMap { side -> layers.map { side to it } }.toSet())) {
            throw LocalStudioException("handoff_tracks_changed", "原交接音轨组已变化，请检查工程后重新编排。")
        }
        existing.forEach { ctx.editableAudioTrack(it.getString("id")) }
        val handoffs = args.getJSONObject("handoffs")
        if (handoffs.keys().asSequence().toSet() != layers.toSet()) {
            throw LocalStudioException("missing_layer_handoff", "请分别指定 vocals、drums、bass、other 的交接区间，可为多个声部指定相同区间。")
        }
        val operations = JSONArray()
        val tracks = JSONArray()
        val stages = JSONArray()
        for (layer in layers) {
            ctx.checkCancelled()
            val window = handoffs.getJSONObject(layer)
            if (window.keys().asSequence().any { it !in setOf("start_ms", "end_ms", "curve", "outgoing_trim_db", "incoming_trim_db", "settle_end_ms") }) {
                throw LocalStudioException("invalid_layer_handoff", "声部交接包含不支持的参数。")
            }
            val fromMs = window.studioNumber("start_ms", Double.NaN, 0.0, duration)
            val toMs = window.studioNumber("end_ms", Double.NaN, 0.0, duration)
            if (toMs - fromMs < 20.0) throw LocalStudioException("handoff_too_short", "每个声部的交接至少为 20ms；请依据乐句设置自然的过渡长度。")
            val from = startFrame + (fromMs * rate / 1000).roundToLong()
            val to = (startFrame + (toMs * rate / 1000).roundToLong()).coerceAtMost(endFrame)
            val settleMs = window.studioNumber("settle_end_ms", toMs, toMs, duration)
            val settle = (startFrame + (settleMs * rate / 1000).roundToLong()).coerceAtMost(endFrame)
            if (to > endFrame || settle > endFrame || to <= from) {
                throw LocalStudioException("handoff_out_of_range", "声部交接和音量恢复必须在实际渲染范围内完成。")
            }
            val curve = window.optString("curve", "equal_power")
            if (curve !in setOf("equal_power", "smooth", "linear")) {
                throw LocalStudioException("invalid_handoff_curve", "交接曲线支持 equal_power、smooth、linear。")
            }
            val incomingTrim = window.studioNumber("incoming_trim_db", 0.0, -6.0, 6.0)
            val outgoingTrim = window.studioNumber("outgoing_trim_db", 0.0, -6.0, 6.0)
            if (incomingTrim != 0.0 && settle <= to) {
                throw LocalStudioException("missing_gain_settle", "incoming_trim_db 非零时须提供晚于交接结束的 settle_end_ms，让声部平滑恢复原曲内部比例。")
            }
            for ((side, source) in listOf("outgoing" to outgoing, "incoming" to incoming)) {
                val old = existing.singleOrNull { it.metadata().optString("handoff_side") == side && it.metadata().optString("stem") == layer }
                val trackId = old?.getString("id") ?: newStudioId()
                val points = sortedMapOf<Long, Pair<Double, String>>()
                val trim = 10.0.pow((if (side == "outgoing") outgoingTrim else incomingTrim) / 20)
                points[startFrame] = (if (side == "outgoing") trim else 0.0) to "linear"
                points[from] = (if (side == "outgoing") trim else 0.0) to curve
                points[to] = (if (side == "outgoing") 0.0 else trim) to "smooth"
                if (side == "incoming" && settle > to) points[settle] = 1.0 to "linear"
                val gain = JSONObject().put("target", "gain_linear").put("points", JSONArray(points.map { (frame, value) ->
                    JSONObject().put("frame", frame).put("value", value.first).put("curve", value.second)
                }))
                val automation = JSONArray(old?.optJSONArray("automation").objects().filter {
                    it.optString("target") !in setOf("gain_db", "gain_linear")
                }).put(gain)
                val clip = studioClip(ctx.project, source.stems.getValue(layer).getString("id"), startTick, source.first, count, rate)
                    .put("length_ticks", endTick - startTick)
                val changes = JSONObject().put("clips", JSONArray().put(clip)).put("gain_db", source.gain)
                    .put("automation", LocalStudioEffects.automation(automation, old?.optJSONArray("fx") ?: JSONArray(), rate))
                if (old == null) {
                    val track = changes.put("id", trackId).put("kind", "audio").put("name", "$side · $layer")
                        .put("metadata", JSONObject().put("handoff_id", id).put("handoff_side", side).put("stem", layer))
                    operations.put(JSONObject().put("type", "add_track").put("track", track))
                } else operations.put(JSONObject().put("type", "update_track").put("track_id", trackId).put("changes", changes))
                tracks.put(JSONObject().put("track_id", trackId).put("side", side).put("stem", layer))
            }
            stages.put(JSONObject().put("stem", layer).put("start_frame", from).put("end_frame", to)
                .put("settle_end_frame", settle).put("curve", curve))
        }
        LocalStudioProject.applyOperations(ctx.project, operations)
        ctx.progress(1.0, "已编排八条声部音轨，等待应用到工程")
        return ctx.result(operations).put("handoff_id", id).put("tracks", tracks).put("stages", stages)
            .put("plan", args.copyJson().put("handoff_id", id))
            .put("render_range", JSONObject().put("start_tick", startTick).put("end_tick", endTick)
                .put("start_frame", startFrame).put("frame_count", count).put("duration_ms", count * 1000.0 / rate)
                .put("track_ids", JSONArray(tracks.objects().map { it.getString("track_id") })))
            .put("source_playback_rates", JSONArray(listOf(1.0, 1.0))).put("window_selection", "agent_explicit")
            .put("warnings", JSONArray().put("工具不选择乐句或判断听感；请依据原曲与分轨分析指定声部交接，渲染后检查局部音量和实际试听。"))
    }
}
