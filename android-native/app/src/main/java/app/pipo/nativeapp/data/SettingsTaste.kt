package app.pipo.nativeapp.data

import app.pipo.nativeapp.data.agent.normalize.CommandTextSignals

/** “关于你”的原文只保留一份。只有明确的音乐偏好进入共用索引，编辑后从新原文重新生成。 */
internal class SettingsTaste(val text: String, val updatedAt: Long) {
    val byKey: Map<String, ExplicitTaste> = buildMap {
        fun add(dimension: String, value: String, liked: Boolean, evidence: String) {
            val fact = ExplicitTaste(dimension, value, liked, evidence, SOURCE, updatedAt, source = SOURCE)
            if (fact.key.substringAfter(':').isNotBlank()) put(fact.key, fact)
        }

        for (sentence in text.split(sentences)) {
            if (sentence.isBlank()) continue
            // 例外可能在前后任一分句中，不能单独把其中的艺人列为全局排除。
            if (exception.containsMatchIn(sentence) && preference.containsMatchIn(sentence)) {
                add("listening_style", sentence.trim(), true, sentence.trim())
                continue
            }
            var condition = ""
            for (part in sentence.split(clauses)) {
                val evidence = (condition + part).trim()
                condition = ""
                if (conditionPrefix.matches(evidence) && !preference.containsMatchIn(evidence)) {
                    condition = "$evidence，"
                    continue
                }
                if (conditional.containsMatchIn(evidence) && preference.containsMatchIn(evidence)) {
                    add("listening_style", evidence, true, evidence)
                    continue
                }
                val match = statement.matchEntire(evidence) ?: continue
                val liked = match.groupValues[1] in positive
                val objects = match.groupValues[2].trim().removePrefix("听").trim().trimEnd('.')
                for (raw in objects.split(listSeparator)) {
                    val name = raw.trim().replace(musicSuffix, "").trim(' ', '“', '”', '"', '「', '」')
                    if (name.isBlank()) continue
                    val value = name.removeSuffix("歌")
                    val dimension = when {
                        TasteMemoryIdentity.value("language", value) in languages -> "language"
                        TasteMemoryIdentity.value("genre", name) in genres -> "genre"
                        TasteMemoryIdentity.value("vocal", name) in vocals -> "vocal"
                        name == "宗教音乐" || name == "佛教音乐" -> "category"
                        name.length > 80 || descriptive.containsMatchIn(name) ||
                            CommandTextSignals.isCatalogDescriptor(name) -> "listening_style"
                        else -> "artist"
                    }
                    when (dimension) {
                        "listening_style" -> add(dimension, evidence, true, evidence)
                        "language" -> add(dimension, value, liked, evidence)
                        else -> add(dimension, name, liked, evidence)
                    }
                }
            }
        }
    }

    companion object {
        const val SOURCE = "settings"
        private val positive = setOf("喜欢", "偏爱", "爱听", "偏好", "常听")
        private val preference = Regex("不喜欢|不爱听|不听|讨厌|不想听|不要推荐|别推荐|避开|喜欢|偏爱|爱听|偏好|常听")
        private val statement = Regex(
            """(?:但(?:是)?|不过)?\s*(?:我|本人)?(?:也|很|最|特别|一直|都|平时|非常|从来|比较|更|明确)*\s*(""" +
                preference.pattern + """)\s*(?:的(?:歌手|艺人|乐队|音乐人)(?:是|有)?)?\s*[:：]?\s*(.+)""",
        )
        private val sentences = Regex("""[。！？!?\n；;]+""")
        private val clauses = Regex("""[，,]|(?=但(?:是)?(?:我)?(?:不喜欢|喜欢|讨厌|不听))""")
        private val listSeparator = Regex("""、|以及|(?<=.{2})[和与](?=.{2,})|[/／]""")
        private val musicSuffix = Regex("""(?:(?:演唱|唱)?的(?:歌(?:曲)?|音乐|作品|曲子)|这个(?:歌手|乐队|组合))$""")
        private val exception = Regex("除非|除了|除外|例外|除去|但不包括")
        private val conditionPrefix = Regex(".*(?:的时候|时|期间|通勤|睡前|开车|运动|工作|学习|今天|最近)")
        private val conditional = Regex("(?<!平)时[候，,不更喜爱听]|如果|只有|仅限|偶尔|有时|不是不|不太|今天|最近|通勤|睡前|开车|工作|运动|学习")
        private val descriptive = Regex("""[的《》]|编曲|旋律|节奏|风格|高频|低音|现场版|翻唱|慢歌|快歌|纯音乐|类似|为主|推荐|喜欢|讨厌""")
        private val languages = setOf("zh", "en", "cantonese", "japanese", "korean")
        private val genres = setOf("jazz", "rock", "folk", "pop", "hiphop", "electronic", "rnb", "soul", "blues", "classical", "metal", "citypop")
        private val vocals = setOf("male", "female", "duet", "instrumental")
    }
}
