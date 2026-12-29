package app.pipo.nativeapp.data

import app.pipo.nativeapp.DiagnosticsLogStore
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.InflaterInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

internal data class OnlineLyrics(
    val source: String,
    val sourceTrackId: String,
    val lines: List<PipoLyricLine>,
)

internal class LyricHttpException(val statusCode: Int) : IOException("Lyrics HTTP $statusCode")

internal data class LyricWordQuality(
    val textUnits: Int,
    val timedSegments: Int,
    val coarseUnits: Int,
    val untimedUnits: Int,
) {
    // Measures timestamp granularity only. Audio alignment cannot be inferred from token counts.
    val fineTimingRatio: Double
        get() = if (textUnits == 0) 0.0 else
            (textUnits - coarseUnits - untimedUnits).coerceAtLeast(0).toDouble() / textUnits

    // Counts distinct source timestamp spans after repeated character timestamps are grouped.
    val timedSegmentRatio: Double
        get() = if (textUnits == 0) 0.0 else timedSegments.toDouble() / textUnits
}

internal data class LyricDocumentSemantics(
    val endAlignedPrimaryLines: Int,
    val companionLines: Int,
    val translationLines: Int,
)

/** Shared transport and conservative recording matching for the external lyric sources. */
internal object OnlineLyricSupport {
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
    private const val MAX_DURATION_DIFFERENCE_MS = 2_000L
    private const val EVEN_SPLIT_MIN_SEGMENTS = 4
    private const val EVEN_SPLIT_TOLERANCE_MS = 2L
    private val client by lazy {
        PipoHttp.client.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    suspend fun requestJson(request: Request): JSONObject = JSONObject(requestText(request))

    suspend fun requestText(request: Request): String = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use {
                        if (!it.isSuccessful) throw LyricHttpException(it.code)
                        val body = it.body ?: throw IOException("Empty lyrics response")
                        body.byteStream().use(::readBounded).toString(Charsets.UTF_8)
                    }
                }
                if (continuation.isActive) {
                    result.fold({ continuation.resume(it) }, { continuation.resumeWithException(it) })
                }
            }
        })
    }

    fun inflate(bytes: ByteArray): String =
        InflaterInputStream(ByteArrayInputStream(bytes)).use(::readBounded).toString(Charsets.UTF_8)

    private fun readBounded(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val size = input.read(buffer)
            if (size < 0) break
            if (output.size() + size > MAX_RESPONSE_BYTES) throw IOException("Lyrics response too large")
            output.write(buffer, 0, size)
        }
        return output.toByteArray()
    }

    /** A title match alone is insufficient: duration, vocalist and version must agree. */
    fun matchScore(
        track: NativeTrack,
        title: String,
        artists: List<String>,
        album: String,
        durationMs: Long,
    ): Int? {
        if (track.durationMs <= 0L || durationMs <= 0L) return null
        val durationDifference = abs(track.durationMs - durationMs)
        if (durationDifference > MAX_DURATION_DIFFERENCE_MS) return null
        val requestedTitle = normalize(coreTitle(track.title))
        if (requestedTitle.isBlank() || requestedTitle != normalize(coreTitle(title))) return null
        val versions = versionTags(track.title, track.album)
        if (versions != versionTags(title, album)) return null
        if (versions.isNotEmpty() &&
            (track.album.isBlank() || album.isBlank() || normalize(track.album) != normalize(album))
        ) return null
        val requestedArtists = artistNames(track.artist)
        val candidateArtists = artists.flatMap(::artistNames)
        if (requestedArtists.isEmpty() || candidateArtists.isEmpty()) return null
        if (requestedArtists.any { requested -> candidateArtists.none { sameArtist(requested, it) } }) return null
        if (candidateArtists.any { candidate -> requestedArtists.none { sameArtist(it, candidate) } }) return null
        val albumBonus = if (track.album.isNotBlank() && normalize(track.album) == normalize(album)) 20 else 0
        return 100 + albumBonus - (durationDifference / 100L).toInt()
    }

    /** Same recording title after bracketed version/credit annotations are normalized away. */
    fun sameCoreTitle(left: String, right: String): Boolean {
        val normalized = normalize(coreTitle(left))
        return normalized.isNotBlank() && normalized == normalize(coreTitle(right))
    }

    /** Validate source timestamps; never manufacture syllable timing from a line duration. */
    fun usableWordLyrics(lines: List<PipoLyricLine>, durationMs: Long): Boolean {
        val primary = lines.filter { it.role == PipoLyricRole.Primary && it.text.isNotBlank() }
        if (primary.isEmpty()) return false
        if (primary.count { it.chars.isNotEmpty() } * 5 < primary.size * 4) return false
        if (primary.sumOf { it.chars.count { char -> char.text.isNotBlank() } } < 2) return false
        return validTimings(lines, durationMs)
    }

    /** Accept complete line or word lyrics as a source candidate without inventing word timing. */
    fun usableLyricsDocument(lines: List<PipoLyricLine>, durationMs: Long): Boolean {
        if (lines.none { it.role == PipoLyricRole.Primary && it.text.isNotBlank() }) return false
        return validTimings(lines, durationMs)
    }

    fun wordQuality(lines: List<PipoLyricLine>): LyricWordQuality {
        var textUnits = 0
        var timedSegments = 0
        var coarseUnits = 0
        var untimedUnits = 0
        for (line in lines) {
            if (line.role != PipoLyricRole.Primary) continue
            val units = pronunciationUnits(line.text)
            textUnits += units
            if (line.chars.isEmpty()) {
                untimedUnits += units
                continue
            }
            // Repeated timestamps do not become finer data just because text was split into chars.
            val segments = line.chars.flatMap { it.timingPartsOrSelf() }
                .groupBy { it.startMs to it.durationMs }
            // A line duration divided evenly across its words is line timing in word clothing:
            // it carries no information about when each word is actually sung.
            if (isEvenlySplit(segments.keys)) {
                timedSegments++
                coarseUnits += (units - 1).coerceAtLeast(0)
                continue
            }
            var lineCoarseUnits = 0
            for (parts in segments.values) {
                val segmentUnits = pronunciationUnits(parts.joinToString("") { it.text })
                if (segmentUnits > 0) timedSegments++
                lineCoarseUnits += (segmentUnits - 1).coerceAtLeast(0)
            }
            coarseUnits += lineCoarseUnits.coerceAtMost(units)
        }
        return LyricWordQuality(textUnits, timedSegments, coarseUnits, untimedUnits)
    }

    private fun isEvenlySplit(spans: Collection<Pair<Long, Long>>): Boolean {
        if (spans.size < EVEN_SPLIT_MIN_SEGMENTS) return false
        val ordered = spans.sortedBy { it.first }
        val durations = ordered.map { it.second }
        if (durations.max() - durations.min() > EVEN_SPLIT_TOLERANCE_MS) return false
        return ordered.zipWithNext().all { (a, b) -> abs(b.first - (a.first + a.second)) <= EVEN_SPLIT_TOLERANCE_MS }
    }

    fun documentSemantics(lines: List<PipoLyricLine>): LyricDocumentSemantics {
        var endAlignedPrimaryLines = 0
        var companionLines = 0
        var translationLines = 0
        fun count(line: PipoLyricLine, isPrimary: Boolean) {
            if (isPrimary && line.alignment == PipoLyricAlignment.End) endAlignedPrimaryLines++
            line.companionLines.forEach { companion ->
                if (companion.text.isNotBlank()) {
                    companionLines++
                    if (companion.role == PipoLyricRole.Translation) translationLines++
                }
                count(companion, isPrimary = false)
            }
        }
        lines.forEach { line -> if (line.role == PipoLyricRole.Primary) count(line, isPrimary = true) }
        return LyricDocumentSemantics(endAlignedPrimaryLines, companionLines, translationLines)
    }

    fun hasTranslation(line: PipoLyricLine): Boolean =
        line.companionLines.any { it.role == PipoLyricRole.Translation && it.text.isNotBlank() }

    /** 两个方向都只有一个最近邻时才允许绑定。相同时间的双主唱不能按数组下标硬配。 */
    fun nearestLine(lines: List<PipoLyricLine>, startMs: Long, toleranceMs: Long): PipoLyricLine? {
        var best: PipoLyricLine? = null
        var distance = toleranceMs + 1L
        for (candidate in lines) {
            val delta = abs(candidate.startMs - startMs)
            if (delta < distance) {
                distance = delta
                best = candidate
            } else if (delta == distance) {
                best = null
            }
        }
        return best
    }

    /** 只在同一录音的候选内补译。原文、演唱角色和时间均匹配，已有译文优先。 */
    fun withMissingTranslations(
        primary: List<PipoLyricLine>,
        donors: List<OnlineLyrics>,
    ): List<PipoLyricLine> {
        fun vocals(lines: List<PipoLyricLine>) = lines.flatMap { line ->
            listOf(line) + line.companionLines.filter { it.role == PipoLyricRole.Companion }
        }
        fun PipoLyricLine.translation() = companionLines.firstOrNull {
            it.role == PipoLyricRole.Translation && it.text.isNotBlank()
        }?.text?.trim()
        fun key(line: PipoLyricLine) = line.role to normalize(line.text)
        val targets = vocals(primary)
        if (targets.all(::hasTranslation)) return primary
        val byText = targets.groupBy(::key)
        // 同一份歌词里出现重复副歌，只有完整长句的各次译文一致时才复用。
        val repeated = byText.mapNotNull { (key, occurrences) ->
            if (key.second.length < 6 || occurrences.size < 2) return@mapNotNull null
            occurrences.mapNotNull { it.translation() }.distinct().singleOrNull()?.let { key to it }
        }.toMap()
        val sources = donors.mapNotNull { donor ->
            val lines = vocals(donor.lines)
            val count = lines.count(::hasTranslation)
            if (count == 0) null else count to lines.groupBy(::key)
        }.sortedByDescending { it.first }
        if (repeated.isEmpty() && sources.isEmpty()) return primary
        fun complete(line: PipoLyricLine): PipoLyricLine {
            if (hasTranslation(line)) return line
            val key = key(line)
            if (key.second.isEmpty()) return line
            val text = repeated[key] ?: sources.firstNotNullOfOrNull { (_, source) ->
                val match = nearestLine(source[key] ?: return@firstNotNullOfOrNull null, line.startMs,
                    MAX_DURATION_DIFFERENCE_MS) ?: return@firstNotNullOfOrNull null
                if (nearestLine(byText[key].orEmpty(), match.startMs, MAX_DURATION_DIFFERENCE_MS) !== line) {
                    return@firstNotNullOfOrNull null
                }
                match.translation()?.takeIf { normalize(it) != key.second }
            } ?: return line
            val translation = PipoLyricLine(
                line.startMs, line.durationMs, text, role = PipoLyricRole.Translation, alignment = line.alignment,
            )
            return line.copy(companionLines = line.companionLines + translation)
        }
        return primary.map { line ->
            val filled = complete(line)
            if (line.companionLines.none { it.role == PipoLyricRole.Companion }) return@map filled
            filled.copy(companionLines = filled.companionLines.map {
                if (it.role == PipoLyricRole.Companion) complete(it) else it
            })
        }
    }

    /** Copy only unambiguous, source-provided duet side information; lyric timing and text stay intact. */
    fun withMissingAlignments(
        primary: List<PipoLyricLine>,
        donor: List<PipoLyricLine>,
    ): List<PipoLyricLine> {
        if (donor.none { it.role == PipoLyricRole.Primary && it.alignment == PipoLyricAlignment.End }) return primary
        val donorByText = donor.filter {
            it.role == PipoLyricRole.Primary && it.text.isNotBlank()
        }.groupBy { normalize(it.text) }
        val primaryByText = primary.filter {
            it.role == PipoLyricRole.Primary && it.text.isNotBlank()
        }.groupBy { normalize(it.text) }
        // 两份文档可能把首唱排在相反侧。已有声部出现确定冲突时，不把两种方向混在一起。
        for (line in primary) {
            if (!line.hasExplicitSinger && line.alignment != PipoLyricAlignment.End) continue
            val matched = nearestLine(donorByText[normalize(line.text)].orEmpty(), line.startMs, MAX_DURATION_DIFFERENCE_MS)
            if (matched != null && matched.hasExplicitSinger && matched.alignment != line.alignment) return primary
        }
        val donorPrimary = donor.filter { it.role == PipoLyricRole.Primary }.mapNotNull { line ->
            normalize(line.text).takeIf { it.isNotEmpty() }?.let { line to it }
        }.sortedBy { it.first.startMs }
        return primary.mapIndexed { index, line ->
            if (line.role != PipoLyricRole.Primary || line.hasExplicitSinger ||
                line.alignment == PipoLyricAlignment.End
            ) return@mapIndexed line
            // 不能只搬一侧，把同刻原本分开的两条主唱都挪到右边。
            fun paired(other: PipoLyricLine?) = other != null && other.alignment == PipoLyricAlignment.End &&
                abs(other.startMs - line.startMs) < NEAR_SIMULTANEOUS_LINE_MS
            if (paired(primary.getOrNull(index - 1)) || paired(primary.getOrNull(index + 1))) return@mapIndexed line
            val textKey = normalize(line.text)
            if (textKey.isEmpty()) return@mapIndexed line
            // 同句可能被左右歌手轮流唱，必须把两侧都纳入消歧，不能只找右侧行。
            val candidates = donorByText[textKey].orEmpty()
                .filter { abs(it.startMs - line.startMs) <= MAX_DURATION_DIFFERENCE_MS }
            val sameTextLines = primaryByText[textKey].orEmpty()
            val alignment = if (candidates.isEmpty()) {
                splitLineAlignment(line, textKey, donorPrimary, sameTextLines)
            } else {
                val matched = candidates.singleOrNull() ?: return@mapIndexed line
                val reverseMatches = sameTextLines
                    .count { abs(it.startMs - matched.startMs) <= MAX_DURATION_DIFFERENCE_MS }
                matched.alignment.takeIf { reverseMatches == 1 }
            }
            if (alignment != PipoLyricAlignment.End) return@mapIndexed line
            line.withAlignment(PipoLyricAlignment.End)
        }
    }

    /**
     * 平台断句不同（QQ 把网易的一句拆成两行）时，整句必须恰好由时间窗内几条源行按顺序拼成，
     * 且这些行同侧才搬侧别；拼不齐或两侧混唱就保持原样。
     */
    private fun splitLineAlignment(
        line: PipoLyricLine,
        textKey: String,
        donorPrimary: List<Pair<PipoLyricLine, String>>,
        sameTextLines: List<PipoLyricLine>,
    ): PipoLyricAlignment? {
        if (sameTextLines.count { abs(it.startMs - line.startMs) <= MAX_DURATION_DIFFERENCE_MS } != 1) return null
        val windowStart = line.startMs - MAX_DURATION_DIFFERENCE_MS
        val windowEnd = line.startMs + line.durationMs + MAX_DURATION_DIFFERENCE_MS
        val pieces = donorPrimary.filter { (piece, pieceKey) ->
            piece.startMs in windowStart..windowEnd && pieceKey.length < textKey.length && textKey.contains(pieceKey)
        }
        if (pieces.size < 2 || pieces.joinToString("") { it.second } != textKey) return null
        return pieces.map { it.first.alignment }.distinct().singleOrNull()
    }

    /**
     * 平台返回空时分清是没匹配到录音、平台没有歌词，还是歌词时间不合格；
     * 否则诊断里只剩一个 no_valid_lyrics，看不出该查匹配还是数据。
     */
    fun recordMiss(track: NativeTrack, source: String, searchedSongs: Int, matchedSongs: Int, rejectedDocuments: Int) {
        DiagnosticsLogStore.record(
            area = "lyrics",
            event = "source_miss",
            fields = mapOf(
                "trackId" to track.id, "source" to source,
                "searchedSongs" to searchedSongs, "matchedSongs" to matchedSongs,
                "rejectedDocuments" to rejectedDocuments,
            ),
        )
    }

    fun artistNames(value: String): List<String> =
        value.split(ARTIST_SEPARATOR).map { it.trim() }.filter { it.isNotEmpty() }

    private fun pronunciationUnits(text: String): Int {
        var units = 0
        var inWord = false
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            index += Character.charCount(codePoint)
            when {
                Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN -> {
                    units++
                    inWord = false
                }
                Character.isLetterOrDigit(codePoint) -> {
                    if (!inWord) units++
                    inWord = true
                }
                codePoint == '\''.code || codePoint == '’'.code -> Unit
                else -> inWord = false
            }
        }
        return units
    }

    fun validTimings(lines: List<PipoLyricLine>, durationMs: Long): Boolean {
        if (lines.isEmpty() || lines.size > 2_000) return false
        fun valid(line: PipoLyricLine): Boolean {
            if (line.startMs !in 0..MAX_TRACK_TIME_MS || line.durationMs !in 1..MAX_TRACK_TIME_MS) return false
            if (durationMs > 0 && line.startMs + line.durationMs > durationMs + MAX_DURATION_DIFFERENCE_MS) return false
            if (line.chars.zipWithNext().any { (a, b) -> a.startMs > b.startMs }) return false
            if (line.chars.any {
                    it.startMs < line.startMs || it.durationMs < 0 ||
                        (it.durationMs == 0L && it.text.any(Char::isLetterOrDigit)) ||
                        it.startMs + it.durationMs > line.startMs + line.durationMs + 100L
                }) return false
            if (line.chars.isNotEmpty() &&
                line.chars.joinToString("") { it.text }.filterNot(Char::isWhitespace) != line.text.filterNot(Char::isWhitespace)
            ) return false
            if (line.chars.any { char ->
                    val parts = char.timingParts
                    parts.isNotEmpty() && (
                        parts.joinToString("") { it.text } != char.text ||
                            parts.zipWithNext().any { (a, b) -> a.startMs > b.startMs } ||
                            parts.any { part ->
                                part.startMs < char.startMs || part.durationMs < 0L ||
                                    (part.durationMs == 0L && part.text.any(Char::isLetterOrDigit)) ||
                                    part.startMs + part.durationMs > char.startMs + char.durationMs + 100L
                            }
                        )
                }) return false
            return line.companionLines.all(::valid)
        }
        return lines.all(::valid)
    }

    fun sameArtist(left: String, right: String): Boolean {
        if (normalize(left) == normalize(right)) return true
        // Chinese artist names sometimes carry a Latin alias, e.g. G.E.M.邓紫棋.
        val leftHan = left.filter { it in '\u3400'..'\u9fff' }
        val rightHan = right.filter { it in '\u3400'..'\u9fff' }
        return leftHan.length >= 2 && leftHan == rightHan
    }

    private fun normalize(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            .filter { it.isLetterOrDigit() }

    private fun coreTitle(value: String): String = BRACKETS.replace(value) { match ->
        val annotation = match.value
        if (VERSION_PATTERNS.any { it.second.containsMatchIn(annotation) } ||
            CREDIT_ANNOTATION.containsMatchIn(annotation)
        ) "" else annotation
    }

    private fun versionTags(title: String, album: String): Set<String> {
        val description = "$title $album"
        return VERSION_PATTERNS.filter { it.second.containsMatchIn(description) }.map { it.first }.toSet()
    }

    private val ARTIST_SEPARATOR = Regex("(?:\\s*[/、&,，;；]\\s*|\\s+(?i:feat\\.?|ft\\.?)\\s+)")
    private const val MAX_TRACK_TIME_MS = 24 * 60 * 60 * 1000L
    private val BRACKETS = Regex("[（(\\[][^）)\\]]*[）)\\]]")
    private val CREDIT_ANNOTATION = Regex("主题曲|主題曲|片尾曲|片头曲|片頭曲|插曲|电影|電影|电视剧|電視劇", RegexOption.IGNORE_CASE)
    private val VERSION_PATTERNS = listOf(
        "live" to Regex("\\blive\\b|\\bconcert\\b|现场|現場|演唱会|演唱會", RegexOption.IGNORE_CASE),
        "remix" to Regex("\\bremix\\b|混音|\\bDJ\\b", RegexOption.IGNORE_CASE),
        "instrumental" to Regex("\\binstrumental\\b|\\bkaraoke\\b|伴奏|纯音乐|純音樂", RegexOption.IGNORE_CASE),
        "acoustic" to Regex("\\bacoustic\\b|不插电|不插電", RegexOption.IGNORE_CASE),
        "demo" to Regex("\\bdemo\\b", RegexOption.IGNORE_CASE),
        "remaster" to Regex("\\bremaster(?:ed)?\\b|重制|重製", RegexOption.IGNORE_CASE),
        "rerecording" to Regex("重录|重錄|重生版|重新演绎|重新演繹|Taylor.s Version", RegexOption.IGNORE_CASE),
        "spedup" to Regex("sped.?up|加速版|nightcore", RegexOption.IGNORE_CASE),
        "slowed" to Regex("\\bslowed\\b|慢速版|降速版", RegexOption.IGNORE_CASE),
    )
}
