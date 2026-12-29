package app.pipo.nativeapp.data.studio

import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.NativeTrackJson
import app.pipo.nativeapp.data.PipoLyricLine
import app.pipo.nativeapp.data.PipoRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToLong

/** All exposed times are mix times; source tracks never replace the delivered track identity. */
class StudioMixPresentation internal constructor(
    val sources: List<NativeTrack>, internal val segments: List<Segment>, val status: String,
    private val schemaVersion: Int = SCHEMA_VERSION,
) {
    internal data class Segment(val source: Int, val start: Double, val end: Double, val from: Double, val to: Double, val lyrics: Boolean = true)
    @Volatile var lyricsStatus: String = "not_requested"
        private set
    internal val needsHydration: Boolean
        get() = schemaVersion < SCHEMA_VERSION || status == "source_snapshot_unavailable"
    internal val hasVerifiedLyricsTimeline: Boolean get() = segments.any { it.lyrics }
    fun sourceAt(positionMs: Long): NativeTrack? = segments.firstOrNull { positionMs >= it.start && positionMs < it.end }
        ?.let { sources.getOrNull(it.source) } ?: sources.singleOrNull()

    internal data class Chapter(val source: NativeTrack, val startMs: Long, val endMs: Long)
    internal fun chapters(durationMs: Long): List<Chapter> {
        val cues = mutableListOf<Pair<Int, Long>>()
        for (segment in segments) {
            val start = segment.start.roundToLong().coerceIn(0L, durationMs)
            if (start >= durationMs || cues.lastOrNull()?.first == segment.source) continue
            if (cues.lastOrNull()?.second == start) cues[cues.lastIndex] = segment.source to start
            else cues.add(segment.source to start)
        }
        if (cues.isEmpty()) return emptyList()
        cues[0] = cues[0].first to 0L
        return cues.mapIndexedNotNull { index, (source, start) ->
            val end = cues.getOrNull(index+1)?.second ?: durationMs
            sources.getOrNull(source)?.takeIf { end > start }?.let { Chapter(it,start,end) }
        }
    }

    internal fun slice(startMs: Long, endMs: Long): StudioMixPresentation = StudioMixPresentation(sources,
        segments.mapNotNull { segment ->
            val start = maxOf(startMs.toDouble(), segment.start); val end = minOf(endMs.toDouble(), segment.end)
            if (end <= start) null else {
                fun source(at: Double) = segment.from + (at-segment.start)*(segment.to-segment.from)/(segment.end-segment.start)
                Segment(segment.source,start-startMs,end-startMs,source(start),source(end),segment.lyrics)
            }
        }, status)

    suspend fun lyrics(repository: PipoRepository): List<PipoLyricLine> {
        val vocalSegments = segments.filter { it.lyrics }
        if (vocalSegments.isEmpty()) { lyricsStatus = "no_verified_mapping"; return emptyList() }
        val loaded = coroutineScope {
            val permits = Semaphore(4)
            vocalSegments.map { it.source }.distinct().map { index -> async {
                index to permits.withPermit {
                    try { Result.success(repository.lyricsForTrack(sources[index])) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) { Result.failure(error) }
                }
            } }.awaitAll()
        }
        val failed = loaded.any { it.second.isFailure }
        val fetched = loaded.associate { it.first to it.second.getOrDefault(emptyList()) }
        if (fetched.values.sumOf { it.size } > 10_000) { lyricsStatus = "lyrics_resource_limit_no_result"; return emptyList() }
        var nodes = 0
        var textChars = 0L
        val groups = mutableListOf<MutableList<Segment>>()
        for (segment in vocalSegments) {
            val previous = groups.lastOrNull()?.lastOrNull()
            if (previous != null && previous.source == segment.source && kotlin.math.abs(previous.end-segment.start) < .01 &&
                kotlin.math.abs(previous.to-segment.from) < .01) groups.last().add(segment)
            else groups.add(mutableListOf(segment))
        }
        fun mapped(line: PipoLyricLine, group: List<Segment>, depth: Int): PipoLyricLine? {
            textChars += line.text.length
            if (textChars > 1_000_000 || ++nodes > 50_000 || depth > 8) throw IllegalStateException("lyrics_budget")
            fun interval(start: Long, duration: Long, whole: Boolean): Pair<Long,Long>? {
                if (duration <= 0 || start > Long.MAX_VALUE-duration) return null
                val stop = start+duration
                if (whole && (start < group.first().from || stop > group.last().to)) return null
                val pieces = group.mapNotNull { segment ->
                    val a=maxOf(start.toDouble(),segment.from); val b=minOf(stop.toDouble(),segment.to)
                    if (b <= a) null else {
                        fun mix(v:Double)=(segment.start+(v-segment.from)*(segment.end-segment.start)/(segment.to-segment.from)).roundToLong()
                        mix(a) to mix(b)
                    }
                }
                if (pieces.isEmpty()) return null
                return pieces.first().first to maxOf(1,pieces.last().second-pieces.first().first)
            }
            val time = interval(line.startMs,line.durationMs,line.chars.isEmpty()) ?: return null
            val chars = line.chars.mapNotNull { char ->
                textChars += char.text.length
                if (textChars > 1_000_000 || ++nodes > 50_000) throw IllegalStateException("lyrics_budget")
                // A boundary through an untimed word cannot prove which letters were sung: omit that word.
                val stamp=interval(char.startMs,char.durationMs,true) ?: return@mapNotNull null
                char.copy(startMs=stamp.first,durationMs=stamp.second,timingParts=char.timingParts.mapNotNull { part ->
                    textChars += part.text.length
                    if (textChars > 1_000_000 || ++nodes > 50_000) throw IllegalStateException("lyrics_budget")
                    interval(part.startMs,part.durationMs,true)?.let { part.copy(startMs=it.first,durationMs=it.second) }
                })
            }
            if (line.chars.isNotEmpty() && chars.isEmpty()) return null
            val first=chars.firstOrNull()?.startMs ?: time.first
            val last=chars.lastOrNull()?.let { it.startMs+it.durationMs } ?: (time.first+time.second)
            return line.copy(startMs=first,durationMs=maxOf(1,last-first),chars=chars,
                text=if (line.chars.isEmpty()) line.text else chars.joinToString("") { it.text },
                companionLines=line.companionLines.mapNotNull { mapped(it,group,depth+1) })
        }
        return try {
            val output=groups.flatMap { group -> fetched[group.first().source].orEmpty().mapNotNull { mapped(it,group,0) } }.sortedBy { it.startMs }
            if (output.size > 10_000) throw IllegalStateException("lyrics_budget")
            lyricsStatus=if (failed) "partial_source_fetch_failed" else if (output.isEmpty()) "source_lyrics_unavailable" else "verified_segments_only"
            output
        } catch (_: IllegalStateException) { lyricsStatus="lyrics_resource_limit_no_result"; emptyList() }
    }

    internal fun json() = JSONObject().put("version", schemaVersion).put("status", status)
        .put("overlap_policy", "dominant_vocal_by_authored_gain_envelope; instrumental_segments_have_artwork_only")
        .put("sources", JSONArray(sources.map { NativeTrackJson.encode(it) }))
        .put("segments", JSONArray(segments.map { JSONObject().put("source", it.source).put("start_ms", it.start)
            .put("end_ms", it.end).put("source_start_ms", it.from).put("source_end_ms", it.to).put("lyrics", it.lyrics) }))

    companion object {
        private const val SCHEMA_VERSION = 3
        internal const val MAX_SOURCES = 64
        internal const val MAX_SEGMENTS = 8192
        val EMPTY = StudioMixPresentation(emptyList(), emptyList(), "source_snapshot_unavailable")
        internal fun decode(json: JSONObject?): StudioMixPresentation {
            if (json == null || json.optInt("version") !in 1..SCHEMA_VERSION) return EMPTY
            return try {
                val rows = json.getJSONArray("sources"); val map = json.getJSONArray("segments")
                if (rows.length() > MAX_SOURCES || map.length() > MAX_SEGMENTS) return EMPTY
                val sources = (0 until rows.length()).map { NativeTrackJson.decode(rows.getJSONObject(it)) ?: return EMPTY }
                val segments = (0 until map.length()).map { index -> map.getJSONObject(index).let {
                    Segment(it.getInt("source"), it.getDouble("start_ms"), it.getDouble("end_ms"),
                        it.getDouble("source_start_ms"), it.getDouble("source_end_ms"), it.optBoolean("lyrics", true))
                } }
                if (segments.any { it.source !in sources.indices || !listOf(it.start,it.end,it.from,it.to).all(Double::isFinite) ||
                        it.start < 0 || it.end <= it.start || it.from < 0 || it.to <= it.from } ||
                    segments.zipWithNext().any { it.first.end > it.second.start }) return EMPTY
                StudioMixPresentation(sources, segments, json.optString("status", "verified_segments_only"), json.getInt("version"))
            } catch (_: Exception) { EMPTY }
        }
    }
}
