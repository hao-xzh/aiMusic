package app.pipo.nativeapp.data

import android.content.Context
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.apple.withQqLyricReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder

/** 先给出一份可读的完整歌词，再按粒度、对齐、声部和翻译选出最终文档。 */
internal class ReliableLyricsSource(context: Context) {
    private val amll = AmllLyricsSource(context)
    private val kugou = KugouLyricsSource()
    private val qq = QqLyricsSource()
    private val cacheDirectory = File(context.cacheDir, "word-lyrics-v1")
    // Repository 合并同一录音的请求。这里仅互斥候选写入与按音频重选。
    private val requestLocks = Array(16) { Mutex() }
    // 最近几首的完整候选集：结构分析（人声起音）晚于歌词就绪时据此重新择优，不必再联网。
    private val recentSets = object : LinkedHashMap<String, ResolvedSet>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ResolvedSet>): Boolean =
            size > MAX_RECENT_SETS
    }

    private fun lockFor(trackId: String) = requestLocks[(trackId.hashCode() and Int.MAX_VALUE) % requestLocks.size]

    suspend fun lyricsForTrack(
        trackId: String,
        track: NativeTrack?,
        additionalCandidates: List<OnlineLyrics> = emptyList(),
        onPreview: (List<PipoLyricLine>) -> Unit = {},
        matchedNeteaseId: Deferred<String?>? = null,
        loadNative: suspend () -> List<OnlineLyrics> = { additionalCandidates },
    ): OnlineLyrics? =
        withContext(Dispatchers.IO) {
            val valid = track?.takeIf { it.title.isNotBlank() && it.artist.isNotBlank() && it.durationMs > 0L }
            val cached = valid?.let(::readCache)?.takeIf {
                System.currentTimeMillis() - it.savedAt in 0 until STALE_CACHE_TTL_MS
            }?.candidates.orEmpty()
            cached.firstOrNull()?.let { onPreview(it.lines) }
            val artists = OnlineLyricSupport.artistNames(track?.artist.orEmpty())
            fun labeled(lyrics: OnlineLyrics): OnlineLyrics {
                val lines = LyricSingerLabels.apply(lyrics.lines, artists)
                return lyrics.copy(lines = if (lyrics.source == "amll") lines else organizeTimedVocals(lines))
            }
            fun accepted(lyrics: OnlineLyrics?): OnlineLyrics? = lyrics?.takeIf {
                OnlineLyricSupport.usableLyricsDocument(it.lines, track?.durationMs ?: 0L)
            }?.let(::labeled)?.also { onPreview(it.lines) }

            // 网络等待不持有分段锁，避免其它曲目的缓存和音频重选排队。
            val native = async { loadNative().mapNotNull(::accepted) }
            val ttml = async {
                val id = track?.neteaseId?.toString()
                    ?: track?.alternateSources?.firstNotNullOfOrNull { it.neteaseId }?.toString()
                    ?: trackId.takeIf { track?.musicSource == null && it.toLongOrNull() != null }
                    ?: matchedNeteaseId?.await()
                id?.let { amll.lyricsForTrack(it, preferChinese = track?.musicSource?.providerId == MusicProviders.APPLE) }
                    ?.let(LyricCredits::stripLeading)
                    ?.let { accepted(OnlineLyrics("amll", requireNotNull(id), it)) }
            }
            // A direct Apple selection has no NetEase ID. Keep the community document
            // distinct from the NetEase index even when both IDs have the same digits.
            val appleTtml = track?.takeIf { it.musicSource?.providerId == MusicProviders.APPLE }?.let { apple ->
                async {
                    amll.lyricsForApple(apple)?.let(LyricCredits::stripLeading)
                        ?.let { accepted(OnlineLyrics("amll", apple.sourceKey, it)) }
                }
            }
            val qqRequest = async { valid?.let {
                accepted(attempt(it, "qq", 8_000L) { qq.lyricsForTrack(it.withQqLyricReference()) }.lyrics)
            } }
            val kugouRequest = async { valid?.let {
                accepted(attempt(it, "kugou", 6_000L) { kugou.lyricsForTrack(it) }.lyrics)
            } }
            val amllCandidates = listOfNotNull(appleTtml?.await(), ttml.await()).distinctBy { it.lines }
            val sources = native.await() + amllCandidates.drop(1)
            val external = listOfNotNull(kugouRequest.await(), qqRequest.await())
            lockFor(trackId).withLock {
                resolve(trackId, valid, sources, amllCandidates.firstOrNull(), external, cached)
            }
        }

    /**
     * 歌词先按时间粒度选出；这首歌的结构分析稍后才就绪时，用人声起音在同档候选里重新挑对得最准的。
     * 选择没变返回 null。
     */
    suspend fun refineWithAudio(trackId: String): OnlineLyrics? =
        withContext(Dispatchers.IO) {
            lockFor(trackId).withLock {
                val set = synchronized(recentSets) { recentSets[trackId] } ?: return@withLock null
                if (set.alignmentMeasured) return@withLock null
                val alignment = alignmentFor(trackId) ?: return@withLock null
                val selection = selectLyrics(set.candidates, alignment) ?: return@withLock null
                synchronized(recentSets) {
                    recentSets[trackId] = set.copy(selected = selection.lyrics, alignmentMeasured = true)
                }
                if (selection.lyrics === set.selected) {
                    recordAlignment(trackId, "alignment_confirmed", selection)
                    return@withLock null
                }
                val completed = completeLyrics(selection.lyrics, set.amllCandidate, set.candidates)
                set.track?.let { writeCache(it, completed.lyrics, set.candidates) }
                record(
                    trackId, completed.lyrics.source, "selected_by_alignment", completed.lyrics.lines,
                    completed.lyrics.sourceTrackId, completed.alignmentAddedLineCount,
                )
                recordAlignment(trackId, "alignment_reselected", selection)
                completed.lyrics
            }
        }

    private fun resolve(
        trackId: String,
        track: NativeTrack?,
        sourceCandidates: List<OnlineLyrics>,
        amllCandidate: OnlineLyrics?,
        external: List<OnlineLyrics>,
        cachedCandidates: List<OnlineLyrics>,
    ): OnlineLyrics? {
        // Missing recording metadata is a reason to keep the ID-based fallback, never to guess.
        if (track == null) {
            record(trackId, "external", "skip_missing_metadata")
            val candidates = sourceCandidates + listOfNotNull(amllCandidate)
            val alignment = alignmentFor(trackId)
            return selectLyrics(candidates, alignment)?.let { selection ->
                remember(trackId, null, candidates, amllCandidate, selection.lyrics, alignment != null)
                val completed = completeLyrics(selection.lyrics, amllCandidate, candidates)
                record(
                    trackId, completed.lyrics.source, "selected", completed.lyrics.lines,
                    completed.lyrics.sourceTrackId, completed.alignmentAddedLineCount,
                )
                if (alignment != null) recordAlignment(trackId, "alignment_measured", selection)
                completed.lyrics
            }
        }
        val fetched = listOfNotNull(amllCandidate) + sourceCandidates + external
        // 同平台刷新时偶尔只返回部分译文。旧文档只用于补齐能重新匹配的缺句，不参与重复择优。
        val fresh = fetched.map { document ->
            val previous = cachedCandidates.firstOrNull { documentKey(it) == documentKey(document) }
                ?: return@map document
            // 同源临时退回逐行版时保留已验证的逐字时间轴，仍吸收本次返回的新译文和声部。
            val best = selectLyrics(listOf(document, previous), null)?.lyrics ?: document
            val other = if (best === previous) document else previous
            completeLyrics(best, amllCandidate, listOf(other)).lyrics
        }
        // A cache is a reusable candidate, never an early platform-priority decision. It keeps the
        // word-level documents a platform served earlier, even when that platform refuses today.
        val freshKeys = fresh.map(::documentKey).toSet()
        val cached = cachedCandidates.filter { documentKey(it) !in freshKeys }
        val candidates = fresh + cached
        val alignment = alignmentFor(trackId)
        val selection = selectLyrics(candidates, alignment)
        if (selection != null) {
            val selected = selection.lyrics
            remember(trackId, track, candidates, amllCandidate, selected, alignment != null)
            val completed = completeLyrics(selected, amllCandidate, candidates)
            val fromCache = cached.any { it === selected }
            val cacheChanged = !fromCache || completed.lyrics.lines != selected.lines ||
                storedCandidates(completed.lyrics, candidates).map(::documentKey) !=
                cachedCandidates.map(::documentKey)
            if (cacheChanged) writeCache(track, completed.lyrics, candidates)
            val outcome = if (fromCache && completed.alignmentAddedLineCount == 0) {
                "selected_cached_candidate"
            } else "selected"
            record(
                trackId, completed.lyrics.source, outcome, completed.lyrics.lines,
                completed.lyrics.sourceTrackId, completed.alignmentAddedLineCount,
            )
            if (alignment != null) recordAlignment(trackId, "alignment_measured", selection)
            return completed.lyrics
        }
        return null
    }

    private fun alignmentFor(trackId: String): LyricAudioAlignment? =
        LyricAudioAlignment.from(PipoGraph.trackStructureStore.structure(trackId))

    private fun remember(
        trackId: String,
        track: NativeTrack?,
        candidates: List<OnlineLyrics>,
        amllCandidate: OnlineLyrics?,
        selected: OnlineLyrics,
        alignmentMeasured: Boolean,
    ) = synchronized(recentSets) {
        recentSets[trackId] = ResolvedSet(track, candidates, amllCandidate, selected, alignmentMeasured)
    }

    /**
     * 选择顺序：
     * 1. 完整度门槛：比最全的文档少一成以上字的不参选（不能靠删字换“更细”）。
     * 2. 时间粒度：逐音节 > 逐字/逐词 > 逐行；差异在容差内视为同一档。
     * 3. 同档里和录音人声起音对得越准越好（有结构分析时）；明显整体偏移的文档先出局。
     *    对齐度只在同一粒度档内比较：逐字文档不会因为对齐分让位给逐行文档。
     * 4. 其余按更细的时间戳 → 更全 → 对唱/译文语义。
     */
    private fun selectLyrics(candidates: List<OnlineLyrics>, alignment: LyricAudioAlignment?): Selection? {
        val measured = candidates.map { candidate ->
            CandidateQuality(
                candidate,
                OnlineLyricSupport.wordQuality(candidate.lines),
                OnlineLyricSupport.documentSemantics(candidate.lines),
                alignment?.measure(candidate.lines),
            )
        }
        val mostTextUnits = measured.maxOfOrNull { it.wordQuality.textUnits } ?: return null
        var pool = measured.filter { it.wordQuality.textUnits >= mostTextUnits * 0.9 }
        val finest = pool.maxOf { it.wordQuality.fineTimingRatio }
        pool = pool.filter { it.wordQuality.fineTimingRatio >= finest - FINE_RATIO_TOLERANCE }
        val mostSegments = pool.maxOf { it.wordQuality.timedSegmentRatio }
        pool = pool.filter { it.wordQuality.timedSegmentRatio >= mostSegments - SEGMENT_RATIO_TOLERANCE }
        // 同档里有对准的文档时，整体偏移明显的（平移几百毫秒才贴合）出局；粒度优先不因此让位给更粗的文档。
        if (pool.any { it.alignment?.centered == true }) {
            pool = pool.filter { it.alignment?.clearlyShifted != true }
        }
        val bestGain = pool.mapNotNull { it.alignment?.gain }.maxOrNull()
        if (bestGain != null) {
            pool = pool.filter { candidate ->
                candidate.alignment?.let { it.gain >= bestGain - ALIGNMENT_GAIN_TOLERANCE } ?: true
            }
        }
        val chosen = pool.fold<CandidateQuality, CandidateQuality?>(null) { selected, candidate ->
            if (selected == null || compareCandidateQuality(candidate, selected) > 0) candidate else selected
        } ?: return null
        return Selection(chosen.lyrics, measured)
    }

    /** 同一平台同一首的文档合并为一个候选。 */
    private fun documentKey(lyrics: OnlineLyrics): String = "${lyrics.source}:${lyrics.sourceTrackId}"

    /** 缓存选中的那份，再加最多两份其它平台的逐字文档（平台以后拒绝请求时仍有得选）。 */
    private fun storedCandidates(selected: OnlineLyrics, candidates: List<OnlineLyrics>): List<OnlineLyrics> {
        val selectedKey = documentKey(selected)
        val others = candidates.filter { candidate ->
            documentKey(candidate) != selectedKey &&
                OnlineLyricSupport.wordQuality(candidate.lines).fineTimingRatio >= MIN_STORED_FINE_RATIO
        }.distinctBy(::documentKey).take(MAX_STORED_ALTERNATIVES)
        return listOf(selected) + others
    }

    private fun compareCandidateQuality(left: CandidateQuality, right: CandidateQuality): Int =
        compareTimingGranularity(left.wordQuality, right.wordQuality).takeIf { it != 0 }
            ?: left.wordQuality.textUnits.compareTo(right.wordQuality.textUnits).takeIf { it != 0 }
            ?: compareSemantics(left.semantics, right.semantics)

    private fun compareTimingGranularity(left: LyricWordQuality, right: LyricWordQuality): Int = when {
        left.fineTimingRatio != right.fineTimingRatio -> left.fineTimingRatio.compareTo(right.fineTimingRatio)
        left.timedSegmentRatio != right.timedSegmentRatio -> left.timedSegmentRatio.compareTo(right.timedSegmentRatio)
        left.timedSegments != right.timedSegments -> left.timedSegments.compareTo(right.timedSegments)
        else -> 0
    }

    private fun compareSemantics(left: LyricDocumentSemantics, right: LyricDocumentSemantics): Int = when {
        left.endAlignedPrimaryLines != right.endAlignedPrimaryLines ->
            left.endAlignedPrimaryLines.compareTo(right.endAlignedPrimaryLines)
        left.companionLines != right.companionLines -> left.companionLines.compareTo(right.companionLines)
        else -> left.translationLines.compareTo(right.translationLines)
    }

    /** 选择一个方向一致的声部来源，译文则可以逐句从其余同录音候选补齐。首次加载和音频重选共用。 */
    private fun completeLyrics(
        selected: OnlineLyrics,
        amllCandidate: OnlineLyrics?,
        candidates: List<OnlineLyrics>,
    ): CompletedLyrics {
        val donors = candidates.filter { it !== selected }
        val before = selected.lines.count { it.alignment == PipoLyricAlignment.End }
        val sideDonors = donors.filter { donor ->
            hasEndAlignedPrimary(donor.lines) &&
                (before == 0 || donor.lines.any { it.hasExplicitSinger && it.alignment == PipoLyricAlignment.End })
        }.sortedWith(
            compareByDescending<OnlineLyrics> { it.source == "amll" && it.sourceTrackId == amllCandidate?.sourceTrackId }
                .thenByDescending { doc -> doc.lines.count { it.hasExplicitSinger } },
        )
        var lines = selected.lines
        for (donor in sideDonors) {
            val aligned = OnlineLyricSupport.withMissingAlignments(lines, donor.lines)
            if (aligned.count { it.alignment == PipoLyricAlignment.End } > before) {
                lines = aligned
                break
            }
        }
        val added = lines.count { it.alignment == PipoLyricAlignment.End } - before
        val completed = OnlineLyricSupport.withMissingTranslations(lines, donors)
        val translationCount = completed.count(OnlineLyricSupport::hasTranslation)
        DiagnosticsLogStore.record(
            area = "lyrics", event = "translation_resolve",
            fields = mapOf("source" to selected.source, "sourceTrackId" to selected.sourceTrackId,
                "beforeCount" to lines.count(OnlineLyricSupport::hasTranslation), "afterCount" to translationCount),
        )
        return CompletedLyrics(selected.copy(lines = completed), added)
    }

    private fun hasEndAlignedPrimary(lines: List<PipoLyricLine>): Boolean =
        lines.any { it.role == PipoLyricRole.Primary && it.alignment == PipoLyricAlignment.End }

    private suspend fun attempt(
        track: NativeTrack,
        source: String,
        timeoutMs: Long,
        fetch: suspend () -> OnlineLyrics?,
    ): Attempt {
        return try {
            val result = withTimeoutOrNull(timeoutMs) {
                val fetched = fetch()
                val stripped = fetched?.copy(lines = LyricCredits.stripLeading(fetched.lines))
                val accepted = stripped?.takeIf {
                    OnlineLyricSupport.usableLyricsDocument(it.lines, track.durationMs)
                }
                record(track.id, source, if (accepted != null) "matched" else "no_valid_lyrics",
                    accepted?.lines.orEmpty(), accepted?.sourceTrackId)
                Attempt(accepted)
            }
            result ?: Attempt(null).also { record(track.id, source, "timeout") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Release builds obfuscate the class name (failed_x4); the message keeps the platform's reason.
            record(track.id, source, "failed_${e::class.java.simpleName}", detail = e.message?.take(160))
            Attempt(null)
        }
    }

    private fun cacheFile(track: NativeTrack): File? {
        if (track.id.length !in 1..128) return null
        return File(cacheDirectory, URLEncoder.encode(track.id, "UTF-8") + ".json")
    }

    private fun readCache(track: NativeTrack): CachedLyrics? = runCatching {
        val file = cacheFile(track) ?: return@runCatching null
        if (file.length() !in 1..MAX_CACHE_BYTES) return@runCatching null
        val data = JSONObject(file.readText(Charsets.UTF_8))
        // 缓存按平台曲目 id 存：同一首歌从不同入口进来时专辑/歌手写法常不同（AI 点歌、云盘、歌单），
        // 只要求同 id、同标题、时长相近，否则逐字文档会被逐行文档覆盖。
        val version = data.optInt("version")
        if (version !in LEGACY_SINGLE_DOCUMENT_CACHE_VERSION..CACHE_VERSION ||
            data.optString("trackId") != track.id ||
            !OnlineLyricSupport.sameCoreTitle(data.optString("title"), track.title) ||
            kotlin.math.abs(data.optLong("durationMs") - track.durationMs) > CACHE_DURATION_TOLERANCE_MS
        ) return@runCatching null
        val savedAt = data.getLong("savedAt")
        // v5 只存选中的一份：照样读出来，里面常是平台现在拒绝再给的逐字文档。
        val documents = data.optJSONArray("candidates") ?: JSONArray().put(data)
        val candidates = (0 until documents.length().coerceAtMost(MAX_STORED_ALTERNATIVES + 1)).mapNotNull { index ->
            val document = documents.getJSONObject(index)
            val source = document.getString("source")
            if (source !in setOf("amll", "kugou", "netease", "netease_cloud", "qq")) return@mapNotNull null
            val lines = decodeLines(document.getJSONArray("lines"))
            if (!OnlineLyricSupport.usableLyricsDocument(lines, track.durationMs)) return@mapNotNull null
            val original = if (version < CACHE_VERSION) {
                LyricSingerLabels.apply(lines, OnlineLyricSupport.artistNames(track.artist))
            } else lines
            OnlineLyrics(source, document.getString("sourceTrackId"), original)
        }
        CachedLyrics(candidates, savedAt).takeIf { candidates.isNotEmpty() }
    }.getOrNull()

    private fun writeCache(track: NativeTrack, selected: OnlineLyrics, candidates: List<OnlineLyrics>) {
        runCatching {
            val target = cacheFile(track) ?: return
            cacheDirectory.mkdirs()
            val data = JSONObject().apply {
                put("version", CACHE_VERSION)
                put("trackId", track.id)
                put("title", track.title)
                put("artist", track.artist)
                put("album", track.album)
                put("durationMs", track.durationMs)
                put("savedAt", System.currentTimeMillis())
                put("candidates", JSONArray().apply {
                    storedCandidates(selected, candidates).forEach { document ->
                        put(JSONObject().apply {
                            put("source", document.source)
                            put("sourceTrackId", document.sourceTrackId)
                            put("lines", encodeLines(document.lines))
                        })
                    }
                })
            }
            val temporary = File.createTempFile("lyrics-", ".tmp", cacheDirectory)
            try {
                temporary.writeText(data.toString(), Charsets.UTF_8)
                temporary.renameTo(target)
            } finally {
                temporary.delete()
            }
            cacheDirectory.listFiles()?.filter { it.extension == "json" }
                ?.sortedByDescending { it.lastModified() }?.drop(MAX_CACHE_FILES)?.forEach { it.delete() }
        }
    }

    private fun encodeLines(lines: List<PipoLyricLine>): JSONArray = JSONArray().apply {
        lines.forEach { line ->
            put(JSONObject().apply {
                put("start", line.startMs)
                put("duration", line.durationMs)
                put("text", line.text)
                put("timing", line.timing.name)
                put("role", line.role.name)
                put("alignment", line.alignment.name)
                if (line.hasExplicitSinger) put("explicitSinger", true)
                put("companions", encodeLines(line.companionLines))
                put("chars", JSONArray().apply {
                    line.chars.forEach { char ->
                        put(JSONObject().apply {
                            put("start", char.startMs)
                            put("duration", char.durationMs)
                            put("text", char.text)
                            put("parts", JSONArray().apply {
                                char.timingParts.forEach { part ->
                                    put(JSONObject().put("start", part.startMs)
                                        .put("duration", part.durationMs).put("text", part.text))
                                }
                            })
                        })
                    }
                })
            })
        }
    }

    private fun decodeLines(array: JSONArray, depth: Int = 0): List<PipoLyricLine> {
        require(depth <= 4 && array.length() <= 2_000)
        return (0 until array.length()).map { index ->
            val line = array.getJSONObject(index)
            val chars = line.getJSONArray("chars")
            require(chars.length() <= 4_000)
            PipoLyricLine(
                startMs = line.getLong("start"),
                durationMs = line.getLong("duration"),
                text = line.getString("text"),
                timing = PipoLyricTiming.valueOf(line.getString("timing")),
                role = PipoLyricRole.valueOf(line.getString("role")),
                alignment = PipoLyricAlignment.valueOf(line.getString("alignment")),
                hasExplicitSinger = line.optBoolean("explicitSinger", false),
                companionLines = decodeLines(line.getJSONArray("companions"), depth + 1),
                chars = (0 until chars.length()).map { charIndex ->
                    val char = chars.getJSONObject(charIndex)
                    val parts = char.getJSONArray("parts")
                    require(parts.length() <= 4_000)
                    PipoLyricChar(
                        startMs = char.getLong("start"),
                        durationMs = char.getLong("duration"),
                        text = char.getString("text"),
                        timingParts = (0 until parts.length()).map { partIndex ->
                            val part = parts.getJSONObject(partIndex)
                            PipoLyricTimingPart(part.getLong("start"), part.getLong("duration"), part.getString("text"))
                        },
                    )
                },
            )
        }
    }

    private fun record(
        trackId: String,
        source: String,
        outcome: String,
        lines: List<PipoLyricLine> = emptyList(),
        sourceTrackId: String? = null,
        alignmentAddedLineCount: Int = 0,
        detail: String? = null,
    ) {
        val quality = OnlineLyricSupport.wordQuality(lines)
        DiagnosticsLogStore.record(
            area = "lyrics",
            event = "source_resolve",
            fields = mapOf(
                "trackId" to trackId, "source" to source, "outcome" to outcome,
                "sourceTrackId" to sourceTrackId, "lineCount" to lines.size,
                "wordCount" to lines.sumOf { it.chars.size },
                "textUnits" to quality.textUnits, "timedSegments" to quality.timedSegments,
                "coarseUnits" to quality.coarseUnits, "untimedUnits" to quality.untimedUnits,
                "fineTimingPermille" to (quality.fineTimingRatio * 1_000).toInt(),
                "timedSegmentPermille" to (quality.timedSegmentRatio * 1_000).toInt(),
                "alignmentAddedLineCount" to alignmentAddedLineCount,
            ) + listOfNotNull(detail?.let { "detail" to it }),
        )
    }

    /** 每份候选的对齐分，用来在真机上核对“选中的是不是对得最准的”。 */
    private fun recordAlignment(trackId: String, event: String, selection: Selection) {
        DiagnosticsLogStore.record(
            area = "lyrics",
            event = event,
            fields = mapOf(
                "trackId" to trackId,
                "selected" to documentKey(selection.lyrics),
                "candidates" to selection.measured.joinToString(";") { candidate ->
                    val quality = candidate.wordQuality
                    val alignment = candidate.alignment
                    "${documentKey(candidate.lyrics)} fine=${(quality.fineTimingRatio * 1_000).toInt()}" +
                        " seg=${(quality.timedSegmentRatio * 1_000).toInt()} units=${quality.textUnits}" +
                        (alignment?.let {
                            " gain=${"%.3f".format(it.gain)} shift=${it.bestShiftMs}" +
                                " best=${"%.3f".format(it.bestGain)} onsets=${it.onsets}"
                        } ?: " gain=n/a")
                },
            ),
        )
    }

    private data class CandidateQuality(
        val lyrics: OnlineLyrics,
        val wordQuality: LyricWordQuality,
        val semantics: LyricDocumentSemantics,
        val alignment: LyricAlignment?,
    )
    private class Selection(val lyrics: OnlineLyrics, val measured: List<CandidateQuality>)
    private data class ResolvedSet(
        val track: NativeTrack?,
        val candidates: List<OnlineLyrics>,
        val amllCandidate: OnlineLyrics?,
        val selected: OnlineLyrics,
        val alignmentMeasured: Boolean,
    )

    private data class CompletedLyrics(val lyrics: OnlineLyrics, val alignmentAddedLineCount: Int = 0)
    private data class Attempt(val lyrics: OnlineLyrics?)
    private data class CachedLyrics(val candidates: List<OnlineLyrics>, val savedAt: Long)

    private companion object {
        // v7：保留来源明确指定的歌手，兼容 v5 / v6 的离线逐字文档。
        const val CACHE_VERSION = 7
        const val LEGACY_SINGLE_DOCUMENT_CACHE_VERSION = 5
        const val CACHE_DURATION_TOLERANCE_MS = 3_000L
        const val MAX_STORED_ALTERNATIVES = 2
        const val MIN_STORED_FINE_RATIO = 0.5
        const val MAX_RECENT_SETS = 8
        // 粒度比例差在这以内视为同一档，交给对齐度决定。
        const val FINE_RATIO_TOLERANCE = 0.05
        const val SEGMENT_RATIO_TOLERANCE = 0.05
        // 对齐分（σ）差在这以内视为一样准。
        const val ALIGNMENT_GAIN_TOLERANCE = 0.15
        const val STALE_CACHE_TTL_MS = 30 * 24 * 60 * 60 * 1000L
        const val MAX_CACHE_BYTES = 2 * 1024 * 1024L
        const val MAX_CACHE_FILES = 128
    }
}
