package app.pipo.nativeapp.data.studio

import android.content.Context
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.NativeTrackJson
import app.pipo.nativeapp.data.studio.local.LocalStudioProject
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

internal object StudioMixPresentationBuilder {
    private data class Link(val a: Double, val b: Double, val source: Int, val from: Double, val to: Double, val vocal: Boolean)
    private data class Point(val frame: Double, val value: Double, val curve: String)
    private class Gain(private val base: Double, private val points: List<Point>, private val linear: Boolean) {
        val boundaries get() = points.map { it.frame }
        fun at(frame: Double): Double {
            val index = points.binarySearchBy(frame) { it.frame }.let { if (it >= 0) it else -it - 2 }
            if (index < 0) return base
            val first = points[index]
            val last = points.getOrNull(index + 1)
            val value = if (last == null || first.curve == "step") first.value else {
                val fraction = ((frame - first.frame) / (last.frame - first.frame)).coerceIn(0.0, 1.0)
                val smooth = fraction * fraction * (3 - 2 * fraction)
                when (first.curve) {
                    "equal_power" -> {
                        val weight = sin(smooth * PI / 2).let { it * it }
                        sqrt(first.value * first.value * (1 - weight) + last.value * last.value * weight)
                    }
                    "smooth" -> first.value + (last.value - first.value) * smooth
                    else -> first.value + (last.value - first.value) * fraction
                }
            }
            return if (linear) base * value else 10.0.pow(value / 20)
        }
    }
    private data class Clip(val a: Double, val b: Double, val gain: Double, val envelope: Gain,
        val fadeIn: Long, val fadeOut: Long, val links: List<Link>) {
        fun amplitude(at: Double): Double {
            val t = at - a; val length = b - a
            val up = if (t < fadeIn) t / maxOf(1L, fadeIn - 1) else 1.0
            val down = if (t >= length - fadeOut && fadeOut > 1) (length - 1 - t) / (fadeOut - 1) else 1.0
            return gain * envelope.at(at) * up.coerceIn(0.0, 1.0) * down.coerceIn(0.0, 1.0)
        }
    }
    fun build(context: Context, workspace: String, project: JSONObject, render: JSONObject): StudioMixPresentation {
        val sources = mutableListOf<NativeTrack>()
        return try {
            val assetsArray = project.getJSONArray("assets")
            val tracksArray = project.getJSONArray("tracks")
            if (assetsArray.length() > 8192 || tracksArray.length() > 64)
                return StudioMixPresentation(sources, emptyList(), "presentation_resource_limit_metadata_only")
            val assets = (0 until assetsArray.length()).map { assetsArray.getJSONObject(it) }.associateBy { it.getString("id") }
            fun links(id: String, depth: Int, seen: Set<String>): List<Link> {
                if (depth > 8 || id in seen) return emptyList()
                val asset = assets[id] ?: return emptyList()
                val frames = asset.getLong("frames").toDouble(); val rate = asset.getInt("sample_rate")
                if (frames <= 0 || rate !in 8000..384000) return emptyList()
                val meta = asset.optJSONObject("metadata") ?: return emptyList()
                val original = meta.optJSONObject("original")
                if (original != null) {
                    val source = original.optJSONObject("source_track")?.let { NativeTrackJson.decode(it) }
                        ?: StudioChatSources.sourceForPath(context, workspace, original.optString("path"), original.optLong("bytes",-1)) ?: return emptyList()
                    var index = sources.indexOfFirst { it.id == source.id && it.sourceKey == source.sourceKey }
                    if (index < 0) { if (sources.size >= StudioMixPresentation.MAX_SOURCES) return emptyList(); sources.add(source); index = sources.lastIndex }
                    return listOf(Link(0.0, frames, index, 0.0, frames * 1000 / rate, true))
                }
                val parentId = meta.optString("source_asset_id")
                val parent = links(parentId, depth + 1, seen + id)
                if (assets[parentId]?.optInt("sample_rate") != rate) return emptyList()
                if (parent.isEmpty()) return emptyList()
                val offset = meta.optLong("source_start_frame", 0).toDouble()
                val warp = meta.optJSONObject("warp")?.optJSONArray("mapping")
                val vocal = !meta.has("stem") || meta.optString("stem") == "vocals"
                val pairs = if (warp != null && warp.length() in 2..64) (0 until warp.length()-1).map { i ->
                    val first = warp.getJSONObject(i); val last = warp.getJSONObject(i+1)
                    doubleArrayOf(first.getDouble("target_frame"), last.getDouble("target_frame"),
                        offset + first.getDouble("source_frame"), offset + last.getDouble("source_frame"))
                } else if (meta.has("stem") || meta.has("repair") && frames == assets[parentId]?.optLong("frames")?.toDouble())
                    listOf(doubleArrayOf(0.0, frames, offset, offset + frames))
                else return emptyList() // Unknown repairs, reversals and render-derived assets are not assumed linear.
                if (pairs.any { it[0] < 0 || it[1] <= it[0] || it[3] <= it[2] || it[1] > frames }) return emptyList()
                return pairs.flatMap { pair -> parent.mapNotNull { p ->
                    val a = maxOf(pair[2], p.a); val b = minOf(pair[3], p.b)
                    if (b <= a) null else {
                        fun child(v: Double) = pair[0] + (v-pair[2])*(pair[1]-pair[0])/(pair[3]-pair[2])
                        fun originalTime(v: Double) = p.from + (v-p.a)*(p.to-p.from)/(p.b-p.a)
                        val blend = meta.optJSONObject("warp")?.optDouble("boundary_blend_ms",0.0)?.times(rate)?.div(1000) ?: 0.0
                        val first = maxOf(child(a),pair[0] + if (pair[0] > 0) blend else 0.0)
                        val last = minOf(child(b),pair[1] - if (pair[1] < frames) blend else 0.0)
                        if (last <= first) null else {
                            fun parentFrame(v: Double) = pair[2] + (v-pair[0])*(pair[3]-pair[2])/(pair[1]-pair[0])
                            Link(first,last,p.source,originalTime(parentFrame(first)),originalTime(parentFrame(last)),vocal && p.vocal)
                        }
                    }
                } }.takeIf { it.size <= 256 } ?: emptyList()
            }
            val rate = project.getInt("sample_rate")
            val tempo = LocalStudioProject.tempoMap(project, rate)
            val start = tempo.tickToFrame(render.getLong("start_tick")).toDouble()
            val end = tempo.tickToFrame(render.getLong("end_tick")).toDouble()
            val selected = render.optJSONArray("track_ids")?.let { array -> (0 until array.length()).map { array.getString(it) }.toSet() }
            val tracks = (0 until tracksArray.length()).map { tracksArray.getJSONObject(it) }
            val solo = selected ?: tracks.filter { it.optBoolean("solo") }.map { it.getString("id") }.toSet()
            val clips = mutableListOf<Clip>()
            var partial = false
            for (track in tracks) {
                val active = !track.optBoolean("mute") && (solo.isEmpty() || track.getString("id") in solo)
                if (!active) continue
                val rows = track.optJSONArray("clips") ?: continue
                if (rows.length() > 4096) return StudioMixPresentation(sources, emptyList(), "clip_budget_no_mapping")
                val fx = track.optJSONArray("fx")
                // Faders, panning, EQ and dynamics preserve the source clock. Only the affected
                // routed/wet-only track loses its mapping; it must not erase the rest of the mix.
                val complex = track.optString("output", "master") != "master" || fx != null && (0 until fx.length()).any {
                    val effect = fx.getJSONObject(it)
                    !effect.optBoolean("bypass") && effect.optString("kind") in setOf("delay", "reverb") && effect.optDouble("mix", .25) >= 1.0
                }
                val lanes = track.optJSONArray("automation")
                val lane = lanes?.let { (0 until it.length()).map(it::getJSONObject) }
                    ?.firstOrNull { it.optString("target") in setOf("gain_linear", "gain_db") }
                val points = lane?.optJSONArray("points")?.let { array -> (0 until array.length()).map {
                    val point = array.getJSONObject(it)
                    Point(if (point.has("frame")) point.getDouble("frame") else tempo.tickToFrame(point.getLong("tick")).toDouble(),
                        point.getDouble("value"), point.optString("curve", "linear"))
                } }.orEmpty()
                val envelope = Gain(10.0.pow(track.optDouble("gain_db", 0.0) / 20), points, lane?.optString("target") == "gain_linear")
                if (complex) partial = true
                for (i in 0 until rows.length()) {
                    val clip = rows.getJSONObject(i); val asset = assets[clip.getString("asset_id")] ?: continue
                    val sourceStart = clip.optLong("source_start_frame",0).toDouble()
                    val count = clip.optLong("source_frame_count",asset.getLong("frames")-sourceStart.toLong()).toDouble()
                    val speed = clip.optDouble("playback_rate",1.0)
                    if (!speed.isFinite() || speed !in .25..4.0 || asset.getInt("sample_rate") != rate) { partial = true; continue }
                    val a = tempo.tickToFrame(clip.getLong("start_tick")).toDouble()
                    val b = minOf(tempo.tickToFrame(clip.getLong("start_tick")+clip.getLong("length_ticks")).toDouble(), a+(count/speed).roundToLong())
                    if (b <= a || b <= start || a >= end) continue
                    val sourceLinks = links(asset.getString("id"), 0, emptySet())
                    val fadeIn = minOf((b-a).toLong(), (clip.optDouble("fade_in_ms",0.0)*rate/1000).roundToLong())
                    val fadeOut = minOf((b-a).toLong(), (clip.optDouble("fade_out_ms",0.0)*rate/1000).roundToLong())
                    val verified = !complex && !clip.optBoolean("reverse")
                    val mapped = if (!verified) emptyList() else sourceLinks.mapNotNull { p ->
                        val first = maxOf(p.a,sourceStart); val last = minOf(p.b,sourceStart+(b-a)*speed)
                        if (last <= first) null else Link(a+(first-sourceStart)/speed,a+(last-sourceStart)/speed,p.source,
                            p.from+(first-p.a)*(p.to-p.from)/(p.b-p.a),p.from+(last-p.a)*(p.to-p.from)/(p.b-p.a),p.vocal)
                    }
                    if (mapped.isEmpty()) partial = true
                    clips.add(Clip(a,b,10.0.pow(clip.optDouble("gain_db",0.0)/20),envelope,fadeIn,fadeOut,mapped))
                }
            }
            if (clips.size > 4096) return StudioMixPresentation(sources,emptyList(),"clip_budget_no_mapping")
            val boundaries = sortedSetOf(start,end)
            for (c in clips) {
                listOf(c.a,c.b,c.a+maxOf(0L,c.fadeIn-1),c.b-c.fadeOut,c.b-1).forEach { boundaries.add(it.coerceIn(start,end)) }
                c.envelope.boundaries.forEach { boundaries.add(it.coerceIn(start,end)) }
                c.links.forEach { boundaries.add(it.a.coerceIn(start,end)); boundaries.add(it.b.coerceIn(start,end)) }
            }
            val segments = mutableListOf<StudioMixPresentation.Segment>()
            fun append(a: Double, b: Double, link: Link?) {
                if (link == null || b <= a) return
                fun original(v: Double) = link.from+(v-link.a)*(link.to-link.from)/(link.b-link.a)
                val segment = StudioMixPresentation.Segment(link.source,(a-start)*1000/rate,(b-start)*1000/rate,original(a),original(b),link.vocal)
                val previous = segments.lastOrNull()
                if (previous != null && previous.source == segment.source && previous.lyrics == segment.lyrics &&
                    abs(previous.end-segment.start) < .01 && abs(previous.to-segment.from) < .01 &&
                    abs((previous.to-previous.from)/(previous.end-previous.start)-(segment.to-segment.from)/(segment.end-segment.start)) < 1e-8)
                    segments[segments.lastIndex] = previous.copy(end=segment.end,to=segment.to)
                else segments.add(segment)
            }
            for ((a,b) in boundaries.toList().zipWithNext()) {
                if (b <= a) continue
                val mid = (a+b)/2
                val active = clips.mapNotNull { clip ->
                    clip.links.firstOrNull { mid >= it.a && mid < it.b }?.let { clip to it }
                }
                if (active.isEmpty()) continue
                fun winner(frame: Double): Link? {
                    val audible = active.filter { it.first.amplitude(frame) > 1e-6 }
                    val vocal = audible.filter { it.second.vocal }.ifEmpty { audible }
                    return vocal.maxByOrNull { it.first.amplitude(frame) }?.second
                }
                // Only competing sources need sampling. Locate envelope crossings to one PCM
                // frame; coalesce unchanged source clocks instead of storing per-sample rows.
                if (active.size == 1) { append(a,b,winner(mid)); continue }
                var first = a
                var probe = a + minOf(1.0,(b-a)/4)
                var selectedLink = winner(probe)
                while (probe < b) {
                    val next = minOf(b-.0001,probe+rate*.05)
                    if (next <= probe) break
                    val choice = winner(next)
                    if (choice != selectedLink) {
                        var low = probe; var high = next
                        while (high-low > 1) {
                            val center = (low+high)/2
                            if (winner(center) == selectedLink) low = center else high = center
                        }
                        val crossing = (low+high)/2
                        append(first,crossing,selectedLink)
                        first = crossing; selectedLink = choice
                    }
                    probe = next
                }
                append(first,b,selectedLink)
            }
            if (segments.size > StudioMixPresentation.MAX_SEGMENTS) StudioMixPresentation(sources,emptyList(),"mapping_budget_metadata_only")
            else StudioMixPresentation(sources,segments,if (sources.isEmpty()) "source_metadata_unavailable" else if (partial) "partial_source_timeline" else "source_timeline_mapped")
        } catch (_: Exception) { StudioMixPresentation(sources,emptyList(),"mapping_unverifiable_metadata_only") }
    }
}
