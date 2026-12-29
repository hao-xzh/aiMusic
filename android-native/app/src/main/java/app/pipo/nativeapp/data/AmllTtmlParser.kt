package app.pipo.nativeapp.data

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

/**
 * AMLL TTML 歌词解析器。
 *
 * 输入来自 amll-dev/amll-ttml-db 的网易云索引或 Apple Music ID 索引，
 * 关键结构（命名空间略）：
 * ```xml
 *   <tt>
 *     <body>
 *       <div>
 *         <p begin end ttm:agent="v1">
 *           <span begin end>あ</span>     ← 字级时间戳
 *           <span begin end>の</span>
 *           ...
 *           <span ttm:role="x-translation" xml:lang="zh-CN">翻译文本</span>
 *           <span ttm:role="x-roman">罗马音</span>
 *         </p>
 *         <p ... ttm:agent="v2">          ← 第二位演唱者（对唱 / 合唱）
 *           ...
 *         </p>
 *       </div>
 *     </body>
 *   </tt>
 * ```
 *
 * 输出按既有 [PipoLyricLine] 模型组装：
 *   · `<p>` → 一行 Primary；单人声部按首次出现交替分侧，同一声部保持同侧，组合靠左。
 *   · `<span begin end>` → [PipoLyricChar]（字级 timing）
 *   · `<span ttm:role="x-translation">` → 一条 `role = Translation` 的 companion
 *   · `<span ttm:role="x-bg">` → 一条 `role = Companion` 的副词（"和声 / backing vocal"），
 *     附在所在 `<p>` 的 companionLines 上，由渲染层走小字浮入通道。
 *   · `<span ttm:role="x-roman">` → 一条 `role = Romaji`（音译）的小字行，显示在主词与翻译之间
 *
 * 时间格式支持 `HH:MM:SS.fff`、`MM:SS.fff`、`SS.fff`、纯数字秒数，以及容错的 `s` / `ms` 后缀。
 */
object AmllTtmlParser {

    fun parse(
        ttml: String, expectedAppleId: String? = null, preferChinese: Boolean = expectedAppleId != null,
    ): List<PipoLyricLine> {
        if (ttml.isBlank()) return emptyList()
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(StringReader(ttml))
        }
        val parsedLines = mutableListOf<ParsedP>()
        val agents = mutableMapOf<String, String?>()
        val sidecars = mutableMapOf<String, MutableList<SupplementaryEntry>>()
        var matchedId = expectedAppleId == null
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "meta" -> if (expectedAppleId != null &&
                        parser.getAttributeValue(null, "key") == "appleMusicId" &&
                        parser.getAttributeValue(null, "value") == expectedAppleId
                    ) matchedId = true
                    "agent" -> parseAgent(parser, agents)
                    "translation" -> parseSidecarContainer(
                        parser = parser,
                        role = PipoLyricRole.Translation,
                        sidecars = sidecars,
                    )
                    "transliteration" -> parseSidecarContainer(
                        parser = parser,
                        role = PipoLyricRole.Romaji,
                        sidecars = sidecars,
                    )
                    "p" -> parseP(parser)?.let(parsedLines::add)
                }
            }
            event = parser.next()
        }
        if (!matchedId) return emptyList()
        val singerIds = buildSet {
            for (line in parsedLines) {
                line.agent?.let(::add)
                for (background in line.backgrounds) background.target.agent?.let(::add)
            }
        }
        val singerAlignments = singerIds.filter { agents[it] != AGENT_TYPE_GROUP }
            .mapIndexed { index, id ->
                id to if (index % 2 == 0) PipoLyricAlignment.Start else PipoLyricAlignment.End
            }.toMap()
        return parsedLines.flatMap { line ->
            val primary = line.toPipoLine(
                sidecar = line.key?.let(sidecars::get).orEmpty(),
                singerAlignments = singerAlignments,
                hasMultipleSingers = singerIds.size > 1,
                preferChinese = preferChinese,
            )
            // 只有 x-bg 的段落没有可附着的主句，保留人声和自己的译文，避免整段被空行清洗掉。
            if (primary.text.isNotBlank()) listOf(primary) else primary.companionLines
                .filter { it.role == PipoLyricRole.Companion }
                .map { it.copy(role = PipoLyricRole.Primary) }
        }.sortedBy { it.startMs }
    }

    private fun parseAgent(parser: XmlPullParser, agents: MutableMap<String, String?>) {
        val id = parser.getAttributeValue(XML_NS, "id")
            ?: parser.getAttributeValue(null, "xml:id")
            ?: parser.getAttributeValue(null, "id")
            ?: return
        agents[id] = parser.getAttributeValue(null, "type")
            ?: parser.getAttributeValue(TTM_NS, "type")
            ?: parser.getAttributeValue(null, "ttm:type")
    }

    private fun parseP(parser: XmlPullParser): ParsedP? {
        val begin = parseTimeAttr(parser, "begin") ?: return null
        val end = parseTimeAttr(parser, "end") ?: return null
        val explicitAgent = readAgentId(parser)
        val key = readLineKey(parser)
        val vocals = mutableListOf<VocalSegment>()
        val supplementaries = mutableListOf<SupplementaryEntry>()
        val backgrounds = mutableListOf<ParsedBackground>()
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.name == "p")) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "span") {
                        when (val role = readRole(parser)) {
                            "x-translation", "x-roman" -> {
                                supplementaries.addAll(parseSupplementaryContent(parser, supplementaryRole(role)))
                            }
                            "x-bg" -> parseBackground(parser, begin, end)?.let(backgrounds::add)
                            null -> readVocalSpan(parser, vocals)
                            else -> skipElement(parser)
                        }
                    } else {
                        skipElement(parser)
                    }
                }
                XmlPullParser.TEXT -> vocals.add(VocalSegment(parser.text))
                XmlPullParser.END_DOCUMENT -> return null
            }
            event = parser.next()
        }
        return ParsedP(
            beginMs = begin,
            endMs = end,
            key = key,
            agent = explicitAgent ?: singleSpanSinger(vocals),
            text = vocals.joinToString("") { it.text },
            chars = lyricChars(vocals, begin, end),
            supplementaries = supplementaries,
            backgrounds = backgrounds,
        )
    }

    private fun parseBackground(parser: XmlPullParser, parentBegin: Long, parentEnd: Long): ParsedBackground? {
        val explicitBegin = parseTimeAttr(parser, "begin")
        val explicitEnd = parseTimeAttr(parser, "end")
        val explicitAgent = readAgentId(parser)
        val key = readLineKey(parser)
        val vocals = mutableListOf<VocalSegment>()
        val supplementaries = mutableListOf<SupplementaryEntry>()
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.name == "span")) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "span") {
                        when (val role = readRole(parser)) {
                            "x-translation", "x-roman" -> {
                                supplementaries.addAll(parseSupplementaryContent(parser, supplementaryRole(role)))
                            }
                            null -> readVocalSpan(parser, vocals)
                            else -> skipElement(parser)
                        }
                    } else {
                        skipElement(parser)
                    }
                }
                XmlPullParser.TEXT -> vocals.add(VocalSegment(parser.text))
                XmlPullParser.END_DOCUMENT -> return null
            }
            event = parser.next()
        }
        val text = vocals.joinToString("") { it.text }
        if (text.isBlank()) return null
        val wordTimings = vocals.mapNotNull { vocal -> vocal.interval?.takeIf { vocal.text.isNotBlank() } }
        val sourceBegin = explicitBegin ?: wordTimings.minOfOrNull { it.startMs }
            ?.takeIf { explicitEnd == null || it < explicitEnd }
        val begin = sourceBegin ?: parentBegin
        val sourceEnd = explicitEnd ?: wordTimings.maxOfOrNull { it.endMs }?.takeIf { it > begin }
        val end = sourceEnd ?: parentEnd
        return ParsedBackground(
            target = BackgroundTarget(
                key = key,
                agent = explicitAgent ?: singleSpanSinger(vocals),
                beginMs = sourceBegin,
                endMs = sourceEnd,
            ),
            line = PipoLyricLine(
                startMs = begin,
                durationMs = (end - begin).coerceAtLeast(1L),
                text = text,
                chars = lyricChars(vocals, begin, end),
                role = PipoLyricRole.Companion,
            ),
            supplementaries = supplementaries,
        )
    }

    private fun readVocalSpan(
        parser: XmlPullParser,
        vocals: MutableList<VocalSegment>,
        inheritedAgent: String? = null,
        inheritedInterval: Interval? = null,
    ) {
        val agent = readAgentId(parser) ?: inheritedAgent
        val start = parseTimeAttr(parser, "begin")
        val end = parseTimeAttr(parser, "end")
        val interval = if (start != null && end != null && end > start) Interval(start, end) else inheritedInterval
        if (isRubyContainer(parser)) {
            parseRubyContainer(parser, agent, interval)?.let(vocals::add)
            return
        }
        val text = StringBuilder()
        while (true) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> {
                    if (text.isNotEmpty()) {
                        vocals.add(VocalSegment(text.toString(), agent, interval))
                        text.clear()
                    }
                    if (parser.name == "span" && readRole(parser) == null) {
                        readVocalSpan(parser, vocals, agent, interval)
                    } else {
                        skipElement(parser)
                    }
                }
                XmlPullParser.TEXT -> text.append(parser.text)
                XmlPullParser.END_TAG, XmlPullParser.END_DOCUMENT -> {
                    if (text.isNotEmpty()) vocals.add(VocalSegment(text.toString(), agent, interval))
                    return
                }
            }
        }
    }

    private fun singleSpanSinger(vocals: List<VocalSegment>): String? {
        // 忽略字间空格和标点。所有有词的片段必须指向同一位歌手。
        return vocals.asSequence()
            .filter { segment -> segment.text.any(Char::isLetterOrDigit) }
            .map { it.agent }
            .distinct()
            .toList()
            .singleOrNull()
    }

    private fun lyricChars(vocals: List<VocalSegment>, begin: Long, end: Long): List<PipoLyricChar> {
        val chars = mutableListOf<PipoLyricChar>()
        val prefix = StringBuilder()
        for (vocal in vocals) {
            val interval = vocal.interval ?: if (vocal.isRuby) Interval(begin, end) else null
            if (interval != null) {
                val text = if (prefix.isEmpty()) vocal.text else prefix.append(vocal.text).toString()
                prefix.clear()
                val duration = (interval.endMs - interval.startMs).coerceAtLeast(1L)
                chars.add(
                    PipoLyricChar(
                        startMs = interval.startMs,
                        durationMs = duration,
                        text = text,
                        timingParts = if (vocal.isRuby) {
                            listOf(PipoLyricTimingPart(interval.startMs, duration, text))
                        } else {
                            emptyList()
                        },
                    )
                )
            } else if (vocal.text.any(Char::isLetterOrDigit)) {
                // 部分词缺时间时仅本行降级，不能因文字和时间片不一致丢掉整首逐字文档。
                return emptyList()
            } else if (chars.isEmpty()) {
                prefix.append(vocal.text)
            } else {
                val last = chars.last()
                val text = last.text + vocal.text
                chars[chars.lastIndex] = last.copy(text = text, timingParts = last.timingParts.map { it.copy(text = text) })
            }
        }
        return mergeAdjacentAsciiLyricChars(chars)
    }

    /** 直接文本属于主唱。内嵌 x-bg 保留各自的文本和来源标记。 */
    private fun parseSupplementaryContent(
        parser: XmlPullParser,
        role: PipoLyricRole,
        inheritedLanguage: String? = null,
    ): List<SupplementaryEntry> {
        val language = parser.attributeValueByLocalName("lang") ?: inheritedLanguage
        val main = StringBuilder()
        val backgrounds = mutableListOf<SupplementaryEntry>()
        val rootDepth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == rootDepth)) {
            if (event == XmlPullParser.END_DOCUMENT) break
            when (event) {
                XmlPullParser.START_TAG -> {
                    if (readRole(parser) == "x-bg") {
                        val target = BackgroundTarget(
                            key = parser.attributeValueByLocalName("for"),
                            agent = readAgentId(parser),
                            beginMs = parseTimeAttr(parser, "begin"),
                            endMs = parseTimeAttr(parser, "end"),
                        )
                        val text = readElementText(parser).trim()
                        if (text.isNotBlank()) backgrounds.add(SupplementaryEntry(role, text, target, language))
                    } else {
                        main.append(readElementText(parser))
                    }
                }
                XmlPullParser.TEXT -> main.append(parser.text)
            }
            event = parser.next()
        }
        val mainText = main.toString().trim()
        return if (mainText.isBlank()) backgrounds else
            listOf(SupplementaryEntry(role, mainText, language = language)) + backgrounds
    }

    private fun readElementText(parser: XmlPullParser): String {
        val text = StringBuilder()
        var depth = 1
        while (depth > 0) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.TEXT -> text.append(parser.text)
                XmlPullParser.END_DOCUMENT -> return text.toString()
            }
        }
        return text.toString()
    }

    private fun isRubyContainer(parser: XmlPullParser): Boolean {
        val ruby = parser.getAttributeValue(TTS_NS, "ruby")
            ?: parser.getAttributeValue(null, "tts:ruby")
        return ruby == "container"
    }

    /**
     * Pipo 当前没有 ruby 注音展示模型，但不能因此把主歌词 base 也丢掉。
     * 保留 tts:ruby="base" 文本，并用 ruby text 的最早 begin / 最晚 end 作为该 base 的扫色区间。
     */
    private fun parseRubyContainer(
        parser: XmlPullParser,
        agent: String?,
        interval: Interval?,
    ): VocalSegment? {
        val base = StringBuilder()
        var timedStartMs: Long? = null
        var timedEndMs: Long? = null
        var depth = 1
        while (depth > 0) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> {
                    val ruby = parser.getAttributeValue(TTS_NS, "ruby")
                        ?: parser.getAttributeValue(null, "tts:ruby")
                    when (ruby) {
                        "base" -> base.append(readElementText(parser))
                        "text" -> {
                            val startMs = parseTimeAttr(parser, "begin")
                            val endMs = parseTimeAttr(parser, "end")
                            readElementText(parser)
                            if (startMs != null && endMs != null && endMs > startMs) {
                                timedStartMs = minOf(timedStartMs ?: startMs, startMs)
                                timedEndMs = maxOf(timedEndMs ?: endMs, endMs)
                            }
                        }
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> return null
            }
        }
        val text = base.toString().trim()
        if (text.isEmpty()) return null
        val rubyInterval = if (timedStartMs != null && timedEndMs != null) {
            Interval(timedStartMs, timedEndMs)
        } else {
            interval
        }
        return VocalSegment(text, agent, rubyInterval, isRuby = true)
    }

    private fun parseSidecarContainer(
        parser: XmlPullParser,
        role: PipoLyricRole,
        sidecars: MutableMap<String, MutableList<SupplementaryEntry>>,
    ) {
        val language = parser.attributeValueByLocalName("lang")
        val rootDepth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == rootDepth)) {
            if (event == XmlPullParser.END_DOCUMENT) return
            if (event == XmlPullParser.START_TAG) {
                if (parser.name == "text") {
                    val lineId = parser.attributeValueByLocalName("for")
                    val entries = parseSupplementaryContent(parser, role, language)
                    if (!lineId.isNullOrBlank()) {
                        sidecars.getOrPut(lineId) { mutableListOf() }.addAll(entries)
                    }
                } else {
                    skipElement(parser)
                }
            }
            event = parser.next()
        }
    }

    private fun supplementaryRole(role: String?): PipoLyricRole =
        if (role == "x-translation") PipoLyricRole.Translation else PipoLyricRole.Romaji

    private fun SupplementaryEntry.toPipoLine(
        startMs: Long,
        durationMs: Long,
        alignment: PipoLyricAlignment,
    ): PipoLyricLine = PipoLyricLine(
        startMs = startMs,
        durationMs = durationMs,
        text = text,
        timing = PipoLyricTiming.Line,
        role = role,
        alignment = alignment,
    )

    private fun distinctSupplementaries(
        entries: List<SupplementaryEntry>, preferChinese: Boolean,
    ): List<SupplementaryEntry> {
        // Choose separately for each vocalist. Without a language tag keep the supplied order.
        if (entries.size < 2) return entries
        val first = entries.distinctBy { it.role }
        if (!preferChinese) return first
        val translation = entries.filter { it.role == PipoLyricRole.Translation }.maxByOrNull {
            val lang = it.language.orEmpty().lowercase().replace('_', '-')
            when {
                lang.startsWith("zh-hans") || lang == "zh-cn" || lang == "zh-sg" -> 2
                lang == "zh" || lang.startsWith("zh-") -> 1
                else -> 0
            }
        } ?: return first
        return first.map { if (it.role == PipoLyricRole.Translation) translation else it }
    }

    private fun XmlPullParser.attributeValueByLocalName(localName: String): String? {
        for (index in 0 until attributeCount) {
            if (getAttributeName(index) == localName) return getAttributeValue(index)
        }
        return null
    }

    private fun readAgentId(parser: XmlPullParser): String? =
        (parser.getAttributeValue(TTM_NS, "agent")
            ?: parser.getAttributeValue(null, "ttm:agent"))?.trim()?.takeIf(String::isNotEmpty)

    private fun readRole(parser: XmlPullParser): String? =
        parser.getAttributeValue(TTM_NS, "role")
            ?: parser.getAttributeValue(null, "ttm:role")

    private fun readLineKey(parser: XmlPullParser): String? =
        parser.getAttributeValue(ITUNES_NS, "key")
            ?: parser.getAttributeValue(null, "itunes:key")
            ?: parser.attributeValueByLocalName("key")
            ?: parser.getAttributeValue(XML_NS, "id")

    private fun skipElement(parser: XmlPullParser) {
        var depth = 1
        while (depth > 0) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> return
            }
        }
    }

    /** 优先无命名空间（AMLL 写的就是 `begin="..."`），其次任意命名空间。 */
    private fun parseTimeAttr(parser: XmlPullParser, name: String): Long? {
        val raw = parser.getAttributeValue(null, name)
            ?: parser.getAttributeValue(XmlPullParser.NO_NAMESPACE, name)
            ?: return null
        return parseTtmlTime(raw)
    }

    /**
     * TTML 时间 → ms。支持 `HH:MM:SS.fff` / `MM:SS.fff` / `SS.fff` / `12345ms` / 纯数字毫秒。
     * 容错：失败返回 null（调用方决定怎么处理）。
     */
    internal fun parseTtmlTime(value: String): Long? {
        val v = value.trim()
        if (v.isEmpty()) return null
        // `12345ms` 或 `12.5s` 这类带后缀的形式
        if (v.endsWith("ms", ignoreCase = true)) {
            return v.dropLast(2).trim().toDoubleOrNull()?.toLong()
        }
        if (v.endsWith("s", ignoreCase = true) && !v.contains(':')) {
            return v.dropLast(1).trim().toDoubleOrNull()?.let { (it * 1000.0).toLong() }
        }
        // `HH:MM:SS.fff` / `MM:SS.fff` / `SS.fff`
        val parts = v.split(':')
        return when (parts.size) {
            1 -> parts[0].toDoubleOrNull()?.let { (it * 1000.0).toLong() }
            2 -> {
                val min = parts[0].toLongOrNull() ?: return null
                val sec = parts[1].toDoubleOrNull() ?: return null
                (min * 60_000L + (sec * 1000.0).toLong())
            }
            3 -> {
                val hr = parts[0].toLongOrNull() ?: return null
                val min = parts[1].toLongOrNull() ?: return null
                val sec = parts[2].toDoubleOrNull() ?: return null
                (hr * 3_600_000L + min * 60_000L + (sec * 1000.0).toLong())
            }
            else -> null
        }
    }

    private data class ParsedP(
        val beginMs: Long,
        val endMs: Long,
        val key: String?,
        val agent: String?,
        val text: String,
        val chars: List<PipoLyricChar>,
        val supplementaries: List<SupplementaryEntry>,
        val backgrounds: List<ParsedBackground>,
    ) {
        fun toPipoLine(
            sidecar: List<SupplementaryEntry>,
            singerAlignments: Map<String, PipoLyricAlignment>,
            hasMultipleSingers: Boolean,
            preferChinese: Boolean,
        ): PipoLyricLine {
            val durationMs = (endMs - beginMs).coerceAtLeast(1L)
            val alignment = agent?.let(singerAlignments::get) ?: PipoLyricAlignment.Start
            val mainSupplementaries = mutableListOf<SupplementaryEntry>()
            val backgroundSupplementaries = mutableMapOf<Int, MutableList<SupplementaryEntry>>()
            for (entry in supplementaries + sidecar) {
                val target = entry.target
                if (target == null) {
                    mainSupplementaries.add(entry)
                } else {
                    // 无标记的翻译只在副唱唯一时可以归属。多条副唱要求来源标记能唯一命中。
                    val index = backgrounds.indices.singleOrNull { index ->
                        target.matches(backgrounds[index].target)
                    }
                    if (index != null) {
                        backgroundSupplementaries.getOrPut(index) { mutableListOf() }.add(entry)
                    }
                }
            }
            val companions = backgrounds.mapIndexed { index, background ->
                val backgroundAgent = background.target.agent
                val backgroundAlignment = if (backgroundAgent == null) {
                    alignment
                } else {
                    singerAlignments[backgroundAgent] ?: PipoLyricAlignment.Start
                }
                val line = background.line
                val extras = background.supplementaries + backgroundSupplementaries[index].orEmpty()
                line.copy(
                    companionLines = distinctSupplementaries(extras, preferChinese).map {
                        it.toPipoLine(line.startMs, line.durationMs, backgroundAlignment)
                    },
                    alignment = backgroundAlignment,
                    hasExplicitSinger = backgroundAgent != null,
                )
            }
            return PipoLyricLine(
                startMs = beginMs,
                durationMs = durationMs,
                text = text,
                chars = chars,
                companionLines = distinctSupplementaries(mainSupplementaries, preferChinese).map {
                    it.toPipoLine(beginMs, durationMs, alignment)
                } + companions,
                role = PipoLyricRole.Primary,
                alignment = alignment,
                hasExplicitSinger = hasMultipleSingers && agent != null,
            )
        }
    }

    private const val TTM_NS = "http://www.w3.org/ns/ttml#metadata"
    private const val TTS_NS = "http://www.w3.org/ns/ttml#styling"
    private const val XML_NS = "http://www.w3.org/XML/1998/namespace"
    private const val ITUNES_NS = "http://music.apple.com/lyric-ttml-internal"
    private const val AGENT_TYPE_GROUP = "group"

    private data class VocalSegment(
        val text: String,
        val agent: String? = null,
        val interval: Interval? = null,
        val isRuby: Boolean = false,
    )

    private data class Interval(val startMs: Long, val endMs: Long)

    private data class ParsedBackground(
        val target: BackgroundTarget,
        val line: PipoLyricLine,
        val supplementaries: List<SupplementaryEntry>,
    )

    private data class BackgroundTarget(
        val key: String?,
        val agent: String?,
        val beginMs: Long?,
        val endMs: Long?,
    ) {
        fun matches(candidate: BackgroundTarget): Boolean =
            (key == null || key == candidate.key) &&
                (agent == null || agent == candidate.agent) &&
                (beginMs == null || beginMs == candidate.beginMs) &&
                (endMs == null || endMs == candidate.endMs)
    }

    private data class SupplementaryEntry(
        val role: PipoLyricRole,
        val text: String,
        val target: BackgroundTarget? = null,
        val language: String? = null,
    )
}
