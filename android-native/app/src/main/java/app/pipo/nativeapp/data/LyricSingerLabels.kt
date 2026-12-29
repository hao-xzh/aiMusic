package app.pipo.nativeapp.data

import java.util.Locale

/**
 * QQ QRC / 酷狗 KRC / 部分网易 LRC 没有 TTML agent，而是在行首写「男：」「女：」「合：」
 * 或「歌手名：」，且通常只在换人时标一次。这里把能确认的演唱者标签从正文剥掉，
 * 首次出场时分配固定侧别，合唱留在主侧，没标签的行沿用上一个标签。
 * 至少确认两位演唱者才剥标签；已有结构化声部优先于行首文字。
 */
internal object LyricSingerLabels {
    fun apply(lines: List<PipoLyricLine>, artists: List<String> = emptyList()): List<PipoLyricLine> {
        val labels = lines.map { line ->
            if (line.role == PipoLyricRole.Primary) detect(line.labelSourceText(), artists) else null
        }
        val singers = labels.mapNotNull { it?.singer }.distinct()
        if (singers.size < 2) return lines
        val sides = singers.mapIndexed { index, singer ->
            singer to if (index % 2 == 0) PipoLyricAlignment.Start else PipoLyricAlignment.End
        }.toMap()

        var currentSide: PipoLyricAlignment? = null
        val result = ArrayList<PipoLyricLine>(lines.size)
        lines.forEachIndexed { index, line ->
            if (line.role != PipoLyricRole.Primary) {
                result += line
                return@forEachIndexed
            }
            val label = labels[index]
            if (label != null) currentSide = label.singer?.let(sides::get) ?: PipoLyricAlignment.Start
            val simultaneous = label == null && line.chars.isNotEmpty() && result.lastOrNull()?.let {
                it.role == PipoLyricRole.Primary && it.chars.isNotEmpty() &&
                    kotlin.math.abs(it.startMs - line.startMs) < NEAR_SIMULTANEOUS_LINE_MS
            } == true
            val alignment = when {
                line.hasExplicitSinger -> line.alignment
                simultaneous -> line.alignment
                label == null && line.alignment == PipoLyricAlignment.End -> line.alignment
                else -> currentSide ?: line.alignment
            }
            val stripped = if (label != null) line.withoutLeadingText(label.length) else line
            // 单独一行的「女：」只负责切换演唱者，本身不是歌词。
            if (stripped == null) {
                if (line.companionLines.any { it.role == PipoLyricRole.Companion }) result += line.withAlignment(alignment)
                return@forEachIndexed
            }
            result += stripped.copy(
                hasExplicitSinger = line.hasExplicitSinger || (currentSide != null && !simultaneous),
                companionLines = stripped.companionLines.mapNotNull { companion ->
                    val childLabel = detect(companion.labelSourceText(), artists)
                    val cleaned = if (childLabel == null) companion else {
                        companion.withoutLeadingText(childLabel.length) ?: return@mapNotNull null
                    }
                    if (cleaned.role == PipoLyricRole.Companion) {
                        val side = childLabel?.singer?.let(sides::get)
                        return@mapNotNull if (side == null || cleaned.hasExplicitSinger) cleaned
                        else cleaned.withAlignment(side).copy(hasExplicitSinger = true)
                    }
                    // 行级翻译与主行同起止，主行起点跳过标签后一起跟上。
                    if (cleaned.chars.isEmpty() && cleaned.startMs == line.startMs && cleaned.durationMs == line.durationMs) {
                        cleaned.copy(startMs = stripped.startMs, durationMs = stripped.durationMs)
                    } else {
                        cleaned
                    }
                },
            ).withAlignment(alignment)
        }
        return result.ifEmpty { lines }
    }

    private fun detect(text: String, artists: List<String>): Label? {
        COLON_LABEL.find(text)?.let { match ->
            val key = match.groupValues[1]
            val length = match.range.last + 1
            // 整行只有「名字：」一定是演唱者抬头而不是歌词，名字不必与登记歌手一致（艺名 / feat 常不同）。
            val speaker = classify(key, artists) ?: if (text.substring(length).isBlank()) {
                namedSpeaker(key)
            } else {
                null
            }
            if (speaker != null) return Label(speaker.singer, length)
        }
        // 「(男)」可省略冒号；整行「(oh)」是和声，不在此列，因为括号里必须是可确认的演唱者。
        val match = BRACKET_LABEL.find(text) ?: return null
        val speaker = classify(match.groupValues[1], artists) ?: return null
        return Label(speaker.singer, match.range.last + 1)
    }

    fun isSingerHeading(text: String): Boolean = detect(text, emptyList()) != null

    private fun namedSpeaker(key: String): Speaker? {
        val compact = key.lowercase(Locale.ROOT).filterNot(Char::isWhitespace)
        if (compact.isEmpty() || compact.all(Char::isDigit) || SECTION_KEY.matches(compact) || QUOTE_KEY.matches(compact)) {
            return null
        }
        return Speaker(singer = "name:$compact")
    }

    private fun classify(key: String, artists: List<String>): Speaker? {
        val compact = key.lowercase(Locale.ROOT).filterNot(Char::isWhitespace)
        if (compact.isEmpty()) return null
        when (compact) {
            in GROUP_KEYS -> return Speaker(singer = null)
            in MALE_KEYS -> return Speaker(singer = "male")
            in FEMALE_KEYS -> return Speaker(singer = "female")
            "a", "b", "v1", "v2", "singer1", "singer2", "歌手1", "歌手2" -> return Speaker("part:$compact")
        }
        artists.indexOfFirst { OnlineLyricSupport.sameArtist(key.trim(), it) }
            .takeIf { it >= 0 }
            ?.let { return Speaker(singer = "artist:$it") }
        // 「梁静茹&曹格：」这类多人标签等同合唱。
        val parts = OnlineLyricSupport.artistNames(key)
        return if (parts.size >= 2 && parts.all { classify(it, artists)?.singer != null }) Speaker(singer = null) else null
    }

    private fun PipoLyricLine.labelSourceText(): String =
        if (chars.isEmpty()) text else chars.joinToString("") { it.text }

    /** 只删标签字符；被标签整片占用的时间片不属于演唱，行首改到第一段真实歌词的源时间。 */
    private fun PipoLyricLine.withoutLeadingText(length: Int): PipoLyricLine? {
        if (chars.isEmpty()) {
            val rest = text.drop(length).trim()
            return if (rest.isEmpty()) null else copy(text = rest)
        }
        var remaining = length
        val kept = chars.mapNotNull { char ->
            when {
                remaining <= 0 -> char
                char.text.length <= remaining -> {
                    remaining -= char.text.length
                    null
                }
                else -> char.withoutLeadingText(remaining).also { remaining = 0 }
            }
        }
        val rest = kept.joinToString("") { it.text }.trim()
        if (rest.isEmpty()) return null
        val endMs = startMs + durationMs
        val newStartMs = maxOf(startMs, kept.first().startMs)
        return copy(
            startMs = newStartMs,
            durationMs = (endMs - newStartMs).coerceAtLeast(1L),
            text = rest,
            chars = kept,
        )
    }

    private fun PipoLyricChar.withoutLeadingText(length: Int): PipoLyricChar {
        val rest = text.drop(length)
        if (timingParts.joinToString("") { it.text } != text) return copy(text = rest, timingParts = emptyList())
        var remaining = length
        val parts = timingParts.mapNotNull { part ->
            when {
                remaining <= 0 -> part
                part.text.length <= remaining -> {
                    remaining -= part.text.length
                    null
                }
                else -> part.copy(text = part.text.drop(remaining)).also { remaining = 0 }
            }
        }
        val endMs = startMs + durationMs
        val newStartMs = parts.firstOrNull()?.startMs?.coerceAtLeast(startMs) ?: startMs
        return copy(
            startMs = newStartMs,
            durationMs = (endMs - newStartMs).coerceAtLeast(0L),
            text = rest,
            timingParts = parts,
        )
    }

    private data class Label(val singer: String?, val length: Int)

    /** singer == null 表示合唱。 */
    private data class Speaker(val singer: String?)

    private val COLON_LABEL = Regex("""^\s*[（(\[【]?\s*([^:：（()）\[\]【】]{1,24}?)\s*[）)\]】]?\s*[:：]\s*""")
    private val BRACKET_LABEL = Regex("""^\s*[（(\[【]\s*([^:：（()）\[\]【】]{1,24}?)\s*[）)\]】]\s*""")
    private val GROUP_KEYS = setOf(
        "合", "合唱", "齐", "齐唱", "齊", "齊唱", "男女", "女男", "男女合", "男女合唱", "全体", "全體",
        "all", "both", "together", "duet", "合唱部分", "全員", "다같이",
    )
    private val MALE_KEYS = setOf("男", "男声", "男聲", "男生", "男唱", "男方", "男性", "♂", "m", "male", "男声部", "남자")
    private val FEMALE_KEYS = setOf("女", "女声", "女聲", "女生", "女唱", "女方", "女性", "♀", "f", "female", "女声部", "여자")
    /** 段落抬头不是演唱者，不能参与左右交替。 */
    private val SECTION_KEY = Regex(
        "^(?:pre-?chorus|chorus|verse|hook|intro|outro|bridge|rap|interlude|refrain|" +
            "副歌|主歌|前奏|间奏|間奏|尾奏|桥段|橋段|说唱|說唱|念白|独白|獨白)\\d*$",
    )
    /** 「他说：」后面接的是歌词里的引语，不是演唱者抬头。 */
    private val QUOTE_KEY = Regex("^.*(?:说|說|道|问|問|讲|講|曰|喊|says|said|asks|asked)$")
}

/** 翻译、音译和未单独指定歌手的和声跟随所属原文。 */
internal fun PipoLyricLine.withAlignment(alignment: PipoLyricAlignment): PipoLyricLine = copy(
    alignment = alignment,
    companionLines = companionLines.map {
        if (it.role == PipoLyricRole.Companion && it.hasExplicitSinger) it else it.withAlignment(alignment)
    },
)
