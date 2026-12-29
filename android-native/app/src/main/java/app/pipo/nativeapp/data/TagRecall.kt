package app.pipo.nativeapp.data

/**
 * 标签召回 —— 镜像 src/lib/tag-recall.ts。
 *
 * 输入：用户意图（已经在 AgentRuntime 归一化为 PetIntent）+ 用户库 + 已有的 TrackSemanticProfile
 * 输出：按 tag 命中分排序的 (track, score) 候选
 *
 * 不主动叫 AI —— LLM 索引由 SemanticIndexer 后台跑。这里只拿现有 profile。
 */
object TagRecall {
    private val whitespace = Regex("\\s+")

    data class Hit(val track: NativeTrack, val score: Double)

    fun recall(
        intent: PetIntent,
        library: List<NativeTrack>,
        profiles: Map<String, TrackSemanticProfile>,
    ): List<Hit> {
        val out = ArrayList<Hit>()
        for (track in library) {
            val profile = profiles[track.id] ?: continue
            if (!passesHardConstraints(profile, intent)) continue

            var score = 0.0
            score += matchLanguages(intent.hardLanguages, profile.language.key) * 0.8
            score += matchArray(intent.hardRegions, listOf(profile.region.key)) * 0.7
            score += matchArray(intent.hardGenres, profile.genres + profile.subGenres) * 0.7
            score += matchArray(intent.hardSubGenres, profile.subGenres) * 0.55
            score += matchArray(intent.hardVocalTypes, listOf(profile.vocalType.key)) * 0.5
            score += matchArray(intent.softMoods, profile.moods) * 0.28
            score += matchArray(intent.softScenes, profile.scenes) * 0.28
            score += matchArray(intent.softTextures, profile.textures) * 0.2
            score += energyFit(intent.softEnergy, profile.energyWords) * 0.28
            score += tempoFit(intent.softTempoFeel, profile.tempoFeel) * 0.18
            val styleBag = profile.genres + profile.subGenres + profile.styleAnchors +
                profile.moods + profile.scenes + profile.textures + profile.energyWords +
                profile.tempoFeel + profile.vocalDelivery
            score += matchArray(intent.aiMainStyles, styleBag) * 0.42
            score += matchArray(intent.aiAdjacentStyles, styleBag) * 0.26
            score += matchArray(intent.aiSurpriseStyles, styleBag) * 0.12

            val hasExplicit = intent.hardLanguages.isNotEmpty() ||
                intent.hardRegions.isNotEmpty() ||
                intent.hardGenres.isNotEmpty() ||
                intent.hardSubGenres.isNotEmpty() ||
                intent.hardVocalTypes.isNotEmpty() ||
                intent.softMoods.isNotEmpty() ||
                intent.softScenes.isNotEmpty() ||
                intent.softTextures.isNotEmpty() ||
                intent.softEnergy != "any" ||
                intent.softTempoFeel != "any" ||
                intent.aiMainStyles.isNotEmpty() ||
                intent.aiAdjacentStyles.isNotEmpty() ||
                intent.aiSurpriseStyles.isNotEmpty()
            if (hasExplicit && score > 0) {
                out.add(Hit(track, kotlin.math.min(1.8, score)))
            }
        }
        out.sortByDescending { it.score }
        return out.take(220)
    }

    fun passesHardConstraints(profile: TrackSemanticProfile, intent: PetIntent): Boolean {
        if (intent.hardLanguages.isNotEmpty() && !matchesAnyLanguage(intent.hardLanguages, profile.language.key)) return false
        if (intent.hardRegions.isNotEmpty() && !includesAny(intent.hardRegions, listOf(profile.region.key))) return false
        if (intent.hardGenres.isNotEmpty() && !includesAny(intent.hardGenres, profile.genres + profile.subGenres)) return false
        if (intent.hardSubGenres.isNotEmpty() && !includesAny(intent.hardSubGenres, profile.subGenres)) return false
        if (intent.hardVocalTypes.isNotEmpty() &&
            profile.vocalType != VocalType.Unknown &&
            !includesAny(intent.hardVocalTypes, listOf(profile.vocalType.key))
        ) return false

        if (intent.excludeLanguages.isNotEmpty() && includesAny(intent.excludeLanguages, listOf(profile.language.key))) return false
        if (intent.excludeRegions.isNotEmpty() && includesAny(intent.excludeRegions, listOf(profile.region.key))) return false
        if (intent.excludeGenres.isNotEmpty() && includesAny(intent.excludeGenres, profile.genres + profile.subGenres)) return false
        if (intent.excludeVocalTypes.isNotEmpty() && profile.vocalType != VocalType.Unknown &&
            includesAny(intent.excludeVocalTypes, listOf(profile.vocalType.key))
        ) return false
        if (intent.excludeArtists.isNotEmpty() && includesAny(intent.excludeArtists, profile.artists)) return false
        if (intent.excludeTags.isNotEmpty() && includesAny(
                intent.excludeTags,
                profile.negativeTags + profile.moods + profile.scenes + profile.textures + profile.genres + profile.subGenres,
            )
        ) return false
        return true
    }

    private fun matchArray(needles: List<String>, haystack: List<String>): Double {
        if (needles.isEmpty()) return 0.0
        val wanted = needles.map(::normalize).filter(String::isNotBlank).distinct()
        if (wanted.isEmpty()) return 0.0
        val available = haystack.map(::normalize).filter(String::isNotBlank)
        val hit = wanted.count { needle ->
            available.any { value -> value == needle || value.contains(needle) || needle.contains(value) }
        }
        return hit.toDouble() / wanted.size
    }

    private fun matchLanguages(needles: List<String>, actual: String): Double {
        if (needles.isEmpty()) return 0.0
        return if (matchesAnyLanguage(needles, actual)) 1.0 else 0.0
    }

    fun matchesAnyLanguage(needles: List<String>, actual: String): Boolean {
        val normalizedNeedles = needles.map(::normalize).filter { it.isNotBlank() }
        val normalizedActual = normalize(actual)
        val chineseUmbrella = "chinese" in normalizedNeedles ||
            ("mandarin" in normalizedNeedles && "cantonese" in normalizedNeedles)
        if (chineseUmbrella && normalizedActual in setOf("mandarin", "cantonese", "mixed")) return true
        return normalizedNeedles.any { needle ->
            needle == normalizedActual || needle.contains(normalizedActual) || normalizedActual.contains(needle)
        }
    }

    private fun includesAny(needles: List<String>, haystack: List<String>): Boolean {
        val hs = haystack.map(::normalize)
        return needles.map(::normalize).any { n -> hs.any { h -> h == n || h.contains(n) || n.contains(h) } }
    }

    private fun energyFit(intentEnergy: String, words: List<String>): Double {
        if (intentEnergy == "any") return 0.0
        val normalized = words.map(::normalize)
        return when (intentEnergy) {
            "mid_low" -> if ("mid-low" in normalized || "low" in normalized) 1.0 else 0.0
            "mid_high" -> if ("mid" in normalized || "high" in normalized) 1.0 else 0.0
            else -> if (normalize(intentEnergy) in normalized) 1.0 else 0.0
        }
    }

    private fun tempoFit(intentTempo: String, words: List<String>): Double {
        if (intentTempo == "any") return 0.0
        return if (normalize(intentTempo) in words.map(::normalize)) 1.0 else 0.0
    }

    private fun normalize(value: String): String {
        val compact = value.lowercase().replace(whitespace, "")
            .replace("节奏布鲁斯", "r&b").replace("rnb", "r&b")
        return when (compact) {
            "忧郁", "伤感", "emo", "难过", "失恋", "心碎", "丧",
            "melancholic", "melancholy", "sad", "heartbreak", "heartbroken" -> "melancholic"
            "孤独", "寂寞", "lonely" -> "lonely"
            "深夜", "凌晨", "latenight", "late-night", "night" -> "night"
            else -> compact
        }
    }
}

/**
 * 跨模块共享的"已解析意图"。
 * 把 Agent 归一化后的约束抽成顶层 PetIntent，方便 TagRecall / SemanticRecall / Ranker 复用。
 */
data class PetIntent(
    val queryText: String = "",
    val hardArtists: List<String> = emptyList(),
    val hardTracks: List<String> = emptyList(),
    val hardGenres: List<String> = emptyList(),
    val hardSubGenres: List<String> = emptyList(),
    val hardLanguages: List<String> = emptyList(),
    val hardRegions: List<String> = emptyList(),
    val hardVocalTypes: List<String> = emptyList(),
    val excludeLanguages: List<String> = emptyList(),
    val excludeRegions: List<String> = emptyList(),
    val excludeGenres: List<String> = emptyList(),
    val excludeVocalTypes: List<String> = emptyList(),
    val excludeTags: List<String> = emptyList(),
    val excludeArtists: List<String> = emptyList(),
    val avoidWords: List<String> = emptyList(),
    val textArtists: List<String> = emptyList(),
    val textTracks: List<String> = emptyList(),
    val textAlbums: List<String> = emptyList(),
    /** LLM 识别出的具名目录实体锚点；非具名的开放推荐必须保持为空。 */
    val catalogAnchors: List<String> = emptyList(),
    /** 针对该实体生成的目录搜索词，按精确度排序。 */
    val catalogQueries: List<String> = emptyList(),
    val softMoods: List<String> = emptyList(),
    val softScenes: List<String> = emptyList(),
    val softTextures: List<String> = emptyList(),
    val softQualityWords: List<String> = emptyList(),
    val softEnergy: String = "any",
    val softTempoFeel: String = "any",
    val musicHintsMoods: List<String> = emptyList(),
    val musicHintsScenes: List<String> = emptyList(),
    val musicHintsGenres: List<String> = emptyList(),
    val musicHintsEnergy: String = "any",
    val musicHintsTransitionStyle: String = "soft",
    val refStyles: List<String> = emptyList(),
    val refArtists: List<String> = emptyList(),
    val aiMainStyles: List<String> = emptyList(),
    val aiAdjacentStyles: List<String> = emptyList(),
    val aiSurpriseStyles: List<String> = emptyList(),
    val aiAvoidStyles: List<String> = emptyList(),
    val aiExploration: String = "balanced",
    val emotionalDirection: String? = null,
    val orderStyle: String = "smooth",
    val desiredCount: Int = 30,
)
