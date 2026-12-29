package app.pipo.nativeapp.data.dj.station

import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoLyricLine
import app.pipo.nativeapp.data.PipoLyricRole
import app.pipo.nativeapp.data.PipoRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Normalizer
import kotlin.math.abs

/**
 * AI 读歌：从歌词提取主题、情绪和能量。Mixtape 用它判断两首能否相邻，再用主题和代表句编排故事。
 */
data class DjSongReading(
    val trackId: String,
    val theme: String,
    val mood: String,
    /** 1–5。 */
    val energy: Int,
    /** 1 最伤 … 5 最喜。 */
    val valence: Int,
    val summary: String,
    /** 唱完这些句子之后可以送出（句子结束时刻，源坐标毫秒），按优先级。 */
    val exitAfterMs: List<Long>,
    /** 从这些句子（或其前奏）进入合适（句子起始时刻，源坐标毫秒），按优先级。 */
    val entryAtMs: List<Long>,
    /** 最有辨识度的那句歌词原文（通常是副歌第一句）；给选歌/排歌的 AI 看，没读出来为空。 */
    val hook: String = "",
    val soundFamilies: Set<String> = emptySet(),
) {
    /** 给选歌 AI 数据行末尾的摘要：主题·情绪·能量/悲喜·hook 句。 */
    fun note(): String = listOf(
        theme.takeIf { it.isNotBlank() },
        mood.takeIf { it.isNotBlank() },
        "燃$energy/喜$valence",
        hook.takeIf { it.isNotBlank() }?.let { "「$it」" },
    ).filterNotNull().joinToString("·")

    fun toJson(): JSONObject = JSONObject()
        .put("trackId", trackId)
        .put("theme", theme)
        .put("mood", mood)
        .put("energy", energy)
        .put("valence", valence)
        .put("summary", summary)
        .put("exitAfterMs", JSONArray(exitAfterMs))
        .put("entryAtMs", JSONArray(entryAtMs))
        .put("hook", hook)
        .apply { if (soundFamilies.isNotEmpty()) put("soundFamilies", JSONArray(soundFamilies)) }

    companion object {
        private val familyTags = mapOf(
            "soul-groove" to listOf(
                "soul", "soul music", "neo soul", "philly soul", "motown", "funk", "disco",
                "traditional r&b", "classic r&b", "old school r&b",
                "灵魂乐", "新灵魂乐", "放克", "放克音乐", "迪斯科", "传统r&b", "经典r&b", "传统节奏布鲁斯", "经典节奏布鲁斯",
            ),
            "guitar-rock" to listOf(
                "rock", "rock and roll", "classic rock", "hard rock", "alternative rock", "indie rock",
                "pop rock", "folk rock", "garage rock", "grunge", "punk rock", "guitar rock",
                "摇滚", "摇滚乐", "吉他摇滚", "经典摇滚", "硬摇滚", "另类摇滚", "独立摇滚", "流行摇滚", "朋克摇滚",
            ),
            "club-electronic" to listOf(
                "house", "deep house", "tech house", "progressive house", "electro house", "techno",
                "trance", "drum and bass", "drum & bass", "dubstep", "uk garage", "edm", "electronic dance music",
                "电子舞曲", "电子跳舞音乐", "浩室音乐",
            ),
            "acoustic-soft" to listOf(
                "acoustic pop", "acoustic folk", "acoustic ballad", "piano ballad", "acoustic singer songwriter",
                "原声流行", "原声民谣", "原声抒情", "钢琴抒情", "木吉他抒情",
            ),
            "jazz" to listOf(
                "jazz fusion", "smooth jazz", "bebop", "swing jazz", "vocal jazz",
                "爵士", "爵士乐", "融合爵士", "流畅爵士", "比博普爵士", "人声爵士",
            ),
            "hiphop" to listOf(
                "hip hop", "boom bap", "old school hip hop", "gangsta rap", "trap rap", "trap hip hop", "drill rap",
                "嘻哈", "嘻哈音乐", "老派嘻哈", "华语嘻哈",
            ),
            "orchestral" to listOf(
                "orchestral music", "orchestral score", "symphonic orchestra", "symphonic music",
                "管弦乐", "交响乐", "管弦配乐", "交响配乐",
            ),
        )
        private val tagSeparators = Regex("[\\s\\p{Pd}_]+")
        private fun normalizeTag(tag: String): String =
            Normalizer.normalize(tag, Normalizer.Form.NFKC).lowercase().replace(tagSeparators, " ").trim()

        private val familyByTag = buildMap {
            familyTags.forEach { (family, tags) ->
                put(normalizeTag(family), family)
                tags.forEach { tag -> put(normalizeTag(tag), family) }
            }
        }

        /** 只映射语义缓存中明确的风格名。泛流行与宽泛 R&B 标签留空。 */
        fun soundFamiliesFromTags(tags: List<String>): Set<String> =
            tags.asSequence().mapNotNull { familyByTag[normalizeTag(it)] }.distinct().take(2).toSet()

        internal fun parseSoundFamilies(array: JSONArray?): Set<String> {
            array ?: return emptySet()
            return (0 until array.length()).asSequence()
                .map { array.optString(it).trim() }
                .filter { it in familyTags }
                .distinct()
                .take(2)
                .toSet()
        }

        fun fromJson(o: JSONObject): DjSongReading? = runCatching {
            fun longs(key: String): List<Long> = (o.optJSONArray(key) ?: JSONArray()).let { arr -> (0 until arr.length()).map { arr.getLong(it) } }
            DjSongReading(
                trackId = o.getString("trackId"),
                theme = o.optString("theme"),
                mood = o.optString("mood"),
                energy = o.optInt("energy", 3).coerceIn(1, 5),
                valence = o.optInt("valence", 3).coerceIn(1, 5),
                summary = o.optString("summary"),
                exitAfterMs = longs("exitAfterMs"),
                entryAtMs = longs("entryAtMs"),
                hook = o.optString("hook").take(24),
                soundFamilies = parseSoundFamilies(o.optJSONArray("soundFamilies")),
            )
        }.getOrNull()

        /** 悲喜与编曲强度分别把关。缺读歌时，用实测声学能量换算为同一尺度。 */
        fun moodCompatible(a: DjSongReading?, b: DjSongReading?, acousticA: Double?, acousticB: Double?): Boolean {
            if (a != null && b != null && abs(a.valence - b.valence) > 1) return false
            val energyA = a?.energy?.toDouble() ?: acousticA?.let { 1.0 + 4.0 * it } ?: return false
            val energyB = b?.energy?.toDouble() ?: acousticB?.let { 1.0 + 4.0 * it } ?: return false
            if (abs(energyA - energyB) > 1.5 || !energyA.isFinite() || !energyB.isFinite()) return false
            return acousticA == null || acousticB == null || abs(acousticA - acousticB) <= 0.35
        }

        /** 相邻两首的内容连贯度 0..0.5：能量和情绪越接近越高（主题相同再加一点）。 */
        fun adjacency(a: DjSongReading?, b: DjSongReading?): Double {
            if (a == null || b == null) return 0.0
            val energy = (2 - abs(a.energy - b.energy)).coerceAtLeast(0) / 2.0
            val valence = (2 - abs(a.valence - b.valence)).coerceAtLeast(0) / 2.0
            val theme = if (a.theme.isNotBlank() && a.theme == b.theme) 0.1 else 0.0
            return 0.2 * energy + 0.2 * valence + theme
        }
    }
}

/**
 * 读歌结果的持久缓存（`filesDir/dj/readings.json`）：同一首歌只读一次；解析失败的歌记负缓存（时间戳），
 * [FAILURE_WINDOW_MS] 内由调用方决定最多再试几次，不再反复为同一首歌花 AI 调用。
 */
class DjSongReadingStore(private val dir: File) {
    private val lock = Any()
    private var loaded = false
    private val readings = LinkedHashMap<String, DjSongReading>()
    /** trackId → 近期解析失败的时间戳（毫秒）。 */
    private val failures = LinkedHashMap<String, MutableList<Long>>()
    private val file get() = File(dir, "readings.json")

    fun get(trackId: String): DjSongReading? = synchronized(lock) {
        ensureLoaded()
        readings[trackId]
    }

    fun put(reading: DjSongReading) = putAll(listOf(reading))

    fun putAll(batch: Collection<DjSongReading>) = synchronized(lock) {
        if (batch.isEmpty()) return@synchronized
        ensureLoaded()
        for (reading in batch) {
            readings[reading.trackId] = reading
            failures.remove(reading.trackId)
            while (readings.size > MAX_ENTRIES) readings.keys.firstOrNull()?.let { readings.remove(it) }
        }
        save()
    }

    /** 这首歌在 [FAILURE_WINDOW_MS] 内解析失败过几次。 */
    fun recentFailures(trackId: String): Int = synchronized(lock) {
        ensureLoaded()
        val cutoff = System.currentTimeMillis() - FAILURE_WINDOW_MS
        failures[trackId]?.count { it >= cutoff } ?: 0
    }

    fun recordFailure(trackId: String) = synchronized(lock) {
        ensureLoaded()
        val now = System.currentTimeMillis()
        val list = failures.getOrPut(trackId) { mutableListOf() }
        list.removeAll { it < now - FAILURE_WINDOW_MS }
        list += now
        while (failures.size > MAX_ENTRIES) failures.keys.firstOrNull()?.let { failures.remove(it) }
        save()
    }

    private fun save() {
        runCatching {
            dir.mkdirs()
            val array = JSONArray().also { arr -> readings.values.forEach { arr.put(it.toJson()) } }
            val cutoff = System.currentTimeMillis() - FAILURE_WINDOW_MS
            val failed = JSONObject().also { o ->
                failures.forEach { (trackId, stamps) ->
                    stamps.filter { it >= cutoff }.takeIf { it.isNotEmpty() }?.let { o.put(trackId, JSONArray(it)) }
                }
            }
            file.writeText(JSONObject().put("version", VERSION).put("readings", array).put("failures", failed).toString())
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        runCatching {
            if (!file.exists()) return
            val o = JSONObject(file.readText())
            if (o.optInt("version", 0) != VERSION) return
            val array = o.optJSONArray("readings") ?: return
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let(DjSongReading::fromJson)?.let { readings[it.trackId] = it }
            }
            o.optJSONObject("failures")?.let { failed ->
                failed.keys().forEach { trackId ->
                    val stamps = failed.optJSONArray(trackId) ?: return@forEach
                    failures[trackId] = (0 until stamps.length()).map { stamps.optLong(it) }.toMutableList()
                }
            }
        }
    }

    private companion object {
        const val VERSION = 1
        const val MAX_ENTRIES = 600
        const val FAILURE_WINDOW_MS = 24L * 60 * 60 * 1000
    }
}

class DjSongReader(private val repository: PipoRepository) {

    /**
     * 读歌结果：[reading] 为空时 [failure] 区分请求失败（AI / 网络暂时不可达，换个时间再读）和解析失败（这首歌的歌词让模型
     * 给不出合规 JSON，重试多半还是；调用方记负缓存，别反复为它花调用）。没有可读歌词时两者都为空。
     */
    class ReadOutcome(val reading: DjSongReading?, val failure: String? = null) {
        companion object {
            const val REQUEST_FAILURE = "request_failure"
            const val PARSE_ERROR = "parse_error"
        }
    }

    /** 读一首歌；没有可用歌词（纯音乐/没找到）返回空结果，由调用方按无读歌处理。 */
    suspend fun read(stationId: String, track: NativeTrack, lines: List<PipoLyricLine>): ReadOutcome {
        val input = prepare(track, lines) ?: return ReadOutcome(null)
        val startedAt = System.currentTimeMillis()
        val response = try {
            repository.djAiChat(
                stage = "song_reading",
                stationId = stationId,
                system = SYSTEM_PROMPT,
                user = JSONObject()
                    .put("title", track.title)
                    .put("artist", track.artist)
                    .put("lines", input.numberedLines())
                    .toString(),
                temperature = 0.3f,
                maxTokens = MAX_TOKENS_PER_SONG,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            record(track, "request_failure", startedAt, "${error::class.java.simpleName}: ${error.message?.take(100)}")
            return ReadOutcome(null, ReadOutcome.REQUEST_FAILURE)
        }
        val obj = extractObject(response) ?: run {
            record(track, "parse_error", startedAt, null)
            return ReadOutcome(null, ReadOutcome.PARSE_ERROR)
        }
        val reading = input.decode(obj)
        record(track, "ready", startedAt, null, reading)
        return ReadOutcome(reading)
    }

    /** 只返回成功配对并验证的结果，缺项由调用方按单首路径处理。 */
    suspend fun inputBudget(): Int {
        val config = repository.aiConfig.first()
        val provider = config.providers.firstOrNull { it.id == config.activeProvider }
        val deepSeekFlash = provider?.baseUrl?.trimEnd('/') == "https://api.deepseek.com" &&
            provider.model.lowercase() in DEEPSEEK_FLASH_IDS
        val contextTokens = if (deepSeekFlash) DEEPSEEK_FLASH_CONTEXT_TOKENS else DEFAULT_CONTEXT_TOKENS
        // 字符数是保守预估；给固定提示与输出留余量，并按实际请求时间限制每批体积。
        return minOf(MAX_BATCH_INPUT_CHARS, contextTokens - SYSTEM_TOKEN_RESERVE - BATCH_REPLY_TOKEN_BUDGET)
    }

    suspend fun readBatch(
        stationId: String,
        songs: List<Pair<NativeTrack, List<PipoLyricLine>>>,
        inputBudget: Int,
    ): Map<String, DjSongReading> {
        val inputs = songs.mapNotNull { (track, lines) -> prepare(track, lines) }.distinctBy { it.track.id }
        val result = LinkedHashMap<String, DjSongReading>()
        val pending = ArrayList<ReadingInput>(READING_WAVE_SIZE)
        var chars = 2
        suspend fun flush() {
            if (pending.size >= 2) result.putAll(readBatchGroup(stationId, pending))
            pending.clear()
            chars = 2
        }
        for (input in inputs) {
            val size = input.batchRow("S1").toString().length + 1
            if (size + 2 > inputBudget) continue // 交回原单首路径，保留原始歌词。
            if (chars + size > inputBudget || BATCH_REPLY_OVERHEAD + (pending.size + 1) * BATCH_TOKENS_PER_SONG > BATCH_REPLY_TOKEN_BUDGET) {
                flush()
            }
            pending += input
            chars += size
        }
        flush()
        return result
    }

    private suspend fun readBatchGroup(stationId: String, inputs: List<ReadingInput>): Map<String, DjSongReading> {
        val byRef = inputs.mapIndexed { index, input -> "S${index + 1}" to input }.toMap()
        val payload = JSONArray().also { rows -> byRef.forEach { (ref, input) -> rows.put(input.batchRow(ref)) } }.toString()
        val startedAt = System.currentTimeMillis()
        fun finish(result: Map<String, DjSongReading>): Map<String, DjSongReading> {
            DiagnosticsLogStore.record(
                area = "dj", event = "dj_song_reading_batch",
                fields = mapOf("station" to stationId, "requestedSongs" to inputs.size, "completedSongs" to result.size,
                    "inputChars" to payload.length, "elapsedMs" to (System.currentTimeMillis() - startedAt)),
            )
            return result
        }
        val response = try {
            repository.djAiChat(
                stage = "song_reading_batch",
                stationId = stationId,
                system = BATCH_SYSTEM_PROMPT,
                user = payload,
                temperature = 0.3f,
                maxTokens = BATCH_REPLY_OVERHEAD + BATCH_TOKENS_PER_SONG * inputs.size,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return finish(emptyMap())
        }
        val rows = extractObject(response)?.optJSONArray("readings") ?: return finish(emptyMap())
        val items = HashMap<String, JSONObject>()
        val duplicates = HashSet<String>()
        for (index in 0 until rows.length()) {
            val item = rows.optJSONObject(index) ?: continue
            val ref = item.opt("ref") as? String ?: continue
            if (ref in byRef && items.put(ref, item) != null) duplicates += ref
        }
        return finish(buildMap {
            for ((ref, input) in byRef) {
                val item = items[ref] ?: continue
                if (ref in duplicates || !input.validBatchItem(item)) continue
                val reading = input.decode(item)
                put(reading.trackId, reading)
                record(input.track, "ready", startedAt, null, reading)
            }
        })
    }

    private fun prepare(track: NativeTrack, lines: List<PipoLyricLine>): ReadingInput? {
        val sung = lines.filter { it.role == PipoLyricRole.Primary && it.text.isNotBlank() }
        return sung.takeIf { it.size >= MIN_LINES }?.let { ReadingInput(track, it) }
    }

    private class ReadingInput(val track: NativeTrack, private val sung: List<PipoLyricLine>) {
        // 长歌保留开头和结尾，模型引用原始行号。时间和重复歌词原样留给本地解释。
        private val selected = if (sung.size <= MAX_LINES) sung.indices.toList()
        else sung.indices.take(MAX_LINES - TAIL_LINES) + ((sung.size - TAIL_LINES) until sung.size)
        private val allowedIndices = selected.toSet()

        fun numberedLines(): JSONArray = JSONArray(selected.map { "${it + 1} ${sung[it].text.trim()}" })

        fun batchRow(ref: String): JSONArray =
            JSONArray().put(ref).put(track.title).put(track.artist).put(numberedLines())

        fun validBatchItem(item: JSONObject): Boolean {
            fun integer(value: Any?): Int? = when (value) {
                is Number -> value.toInt().takeIf { it.toDouble() == value.toDouble() }
                is String -> value.toIntOrNull()
                else -> null
            }
            fun validCues(key: String): Boolean {
                val cues = item.optJSONArray(key) ?: return false
                return cues.length() <= 3 && (0 until cues.length()).all {
                    val line = integer(cues.opt(it)) ?: return@all false
                    line - 1 in allowedIndices
                }
            }
            val hookLine = integer(item.opt("hookLine")) ?: return false
            return listOf("theme", "mood", "summary").all { (item.opt(it) as? String)?.isNotBlank() == true } &&
                (integer(item.opt("energy")) ?: 0) in 1..5 && (integer(item.opt("valence")) ?: 0) in 1..5 &&
                validCues("exitAfter") && validCues("entryAt") &&
                (hookLine == 0 || hookLine - 1 in allowedIndices) && item.optJSONArray("soundFamilies") != null
        }

        fun decode(item: JSONObject): DjSongReading {
            fun endOf(index: Int): Long {
                val line = sung[index]
                val next = sung.getOrNull(index + 1)?.startMs
                val own = if (line.durationMs > 0L) line.startMs + line.durationMs else null
                return listOfNotNull(own, next).minOrNull() ?: (line.startMs + 4_000L)
            }
            fun indices(key: String): List<Int> {
                val values = item.optJSONArray(key) ?: return emptyList()
                return (0 until values.length()).mapNotNull { (values.optInt(it, 0) - 1).takeIf { index -> index in allowedIndices } }
                    .distinct().take(3)
            }
            return DjSongReading(
                trackId = track.id,
                theme = item.optString("theme").trim().take(12),
                mood = item.optString("mood").trim().take(8),
                energy = item.optInt("energy", 3).coerceIn(1, 5),
                valence = item.optInt("valence", 3).coerceIn(1, 5),
                summary = item.optString("summary").trim().take(40),
                exitAfterMs = indices("exitAfter").map { endOf(it) },
                entryAtMs = indices("entryAt").map { sung[it].startMs },
                hook = (item.optInt("hookLine", 0) - 1).takeIf { it in allowedIndices }?.let { sung[it].text.trim().take(24) }.orEmpty(),
                soundFamilies = DjSongReading.parseSoundFamilies(item.optJSONArray("soundFamilies")),
            )
        }
    }

    private fun record(track: NativeTrack, status: String, startedAt: Long, error: String?, reading: DjSongReading? = null) {
        DiagnosticsLogStore.record(
            area = "dj",
            event = "dj_song_reading",
            fields = mapOf(
                "trackId" to track.id,
                "title" to track.title,
                "status" to status,
                "elapsedMs" to (System.currentTimeMillis() - startedAt),
                "error" to error,
                "theme" to reading?.theme,
                "mood" to reading?.mood,
                "energy" to reading?.energy,
                "valence" to reading?.valence,
                "exits" to reading?.exitAfterMs?.joinToString(","),
                "entries" to reading?.entryAtMs?.joinToString(","),
                "hook" to reading?.hook,
                "soundFamilies" to reading?.soundFamilies?.joinToString(","),
            ),
        )
    }

    private fun extractObject(response: String): JSONObject? {
        val start = response.indexOf('{')
        val end = response.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(response.substring(start, end + 1)) }.getOrNull()
    }

    companion object {
        private const val DEEPSEEK_FLASH_CONTEXT_TOKENS = 1_000_000
        private val DEEPSEEK_FLASH_IDS = setOf("deepseek-flash", "deepseek-v4-flash", "deepseek-v4-flash-vision-exp")
        private const val DEFAULT_CONTEXT_TOKENS = 8_192
        private const val SYSTEM_TOKEN_RESERVE = 1_000
        private const val MAX_BATCH_INPUT_CHARS = 12_000
        private const val BATCH_REPLY_OVERHEAD = 120
        private const val BATCH_REPLY_TOKEN_BUDGET = 1_800
        private const val BATCH_TOKENS_PER_SONG = 160
        const val READING_WAVE_SIZE = (BATCH_REPLY_TOKEN_BUDGET - BATCH_REPLY_OVERHEAD) / BATCH_TOKENS_PER_SONG
        private const val MAX_TOKENS_PER_SONG = 500
        private const val MAX_LINES = 90
        private const val TAIL_LINES = 20
        private const val MIN_LINES = 4

        /** 这份歌词够不够读（主唱行不少于 [MIN_LINES]）：不够的歌 [read] 直接返回 null，调用方不算读歌失败。 */
        fun readable(lines: List<PipoLyricLine>): Boolean = lines.count { it.role == PipoLyricRole.Primary && it.text.isNotBlank() } >= MIN_LINES

        private val READING_RULES = """
你是一位音乐编辑，正在为连续播放的 Mixtape 读歌。请理解歌词主题和情绪。每行前面的编号是原始行号，引用时只用给出的编号：
1. exitAfter：唱完哪几句之后把歌交给下一首最自然：最后一次副歌唱完、一句有结束感/点题的话，或者预副歌的最后一句（下一句本该进副歌——在这里交出去，让另一首的副歌接上，最出彩）；不要在故事讲到一半、一句话没说完时交出去。给 1–3 个行号，按优先级。
2. entryAt：如果不从头播，从哪几句（或它前面的前奏）进入最合理：副歌第一句（最有辨识度、一开口就能认出来的那句）或第一段主歌开头；不要从故事中段、不要从一句话的后半句进。给 1–3 个行号，按优先级。
3. theme：2–6 个字的主题（如“失恋释怀”“城市夜归”“青春告别”）；mood：2–4 个字的主导情绪词；energy：情绪张力 1–5（1 宁静、3 平稳、5 强烈）；valence：悲喜方向 1–5（1 哀伤、3 中性或复杂、5 欢欣）。能量与悲喜分开评估，一首歌可以既强烈又悲伤。summary：不超过 20 字的一句话。
4. hookLine：最有辨识度、一开口就能认出这首歌的那句（通常是副歌第一句）的行号。
5. soundFamilies：依据你能确认的这首歌的具体录音与编曲，仅选 0–2 个：soul-groove（灵魂乐、放克、传统 R&B 或迪斯科律动）、guitar-rock（吉他摇滚）、club-electronic（俱乐部电子）、acoustic-soft（轻柔原声编曲）、jazz（爵士）、hiphop（嘻哈）、orchestral（管弦编曲）。只有确知为混合编曲时才选两个。不要根据歌词、主题或歌手的常见风格猜测。普通流行、笼统的 R&B 或不能确认时留空 []。
""".trimIndent()

        private val SYSTEM_PROMPT = """
$READING_RULES
只输出一个 JSON 对象：{"theme":"...","mood":"...","energy":3,"valence":3,"summary":"...","exitAfter":[行号],"entryAt":[行号],"hookLine":行号,"soundFamilies":[]}。不要 Markdown。
""".trimIndent()

        private val BATCH_SYSTEM_PROMPT = """
$READING_RULES
输入每行为 [ref, 歌名, 歌手, 带原始行号的歌词数组]。独立理解每首歌，按原样返回各自的 ref，每个 ref 只返回一次，行号只从对应歌曲的歌词中选。缺乏可靠交接句时对应数组留空，hookLine 可填 0。
只输出 JSON 对象，不要 Markdown：{"readings":[{"ref":"S1","theme":"...","mood":"...","energy":3,"valence":3,"summary":"...","exitAfter":[42],"entryAt":[12],"hookLine":12,"soundFamilies":[]}]}。
""".trimIndent()
    }
}
