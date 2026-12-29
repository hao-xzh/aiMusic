package app.pipo.nativeapp.data

import app.pipo.nativeapp.data.agent.resolve.ArtistResolver

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * 多路候选召回 —— 镜像 src/lib/candidate-recall.ts。
 *
 * 召回路径：
 *   - text：用户句子里直接点名的歌名/艺人/专辑
 *   - tag：TrackSemanticProfile 硬标签
 *   - semantic / semantic_broad：embeddingText/summary 文本匹配 + 广域兜底
 *   - profile：TasteProfile 的 topArtists / genres / moods
 *   - audio：musicHints.energy / transitionStyle 推 BPM/能量过滤
 *   - behavior：近期 PlayStarted/Completed 多的（无 liked/disliked，跟 React 字段对齐）
 *   - transition：当前播放接得上的
 *   - explore：很久没听但 profile 匹配的
 */
object CandidateRecall {

    private const val PROFILE_BATCH_SIZE = 256

    enum class Source {
        Text,
        Tag,
        Semantic,
        SemanticBroad,
        Profile,
        ProfileTags,
        Acoustic,
        Audio,
        Behavior,
        PreferenceDelta,
        Transition,
        Explore,
    }

    data class Candidate(
        val track: NativeTrack,
        val features: AudioFeatures?,
        val semanticProfile: TrackSemanticProfile?,
        val sources: MutableList<Source> = mutableListOf(),
        val sourceScores: MutableMap<Source, Double> = mutableMapOf(),
    )

    suspend fun recall(
        intent: PetIntent,
        library: List<NativeTrack>,
        featuresStore: AudioFeaturesStore,
        semanticStore: TrackSemanticStore,
        indexer: SemanticIndexer,
        tasteProfile: TasteProfile?,
        behaviorEvents: List<BehaviorEvent>,
        behaviorPreference: BehaviorPreferenceSnapshot = BehaviorPreferenceSnapshot.Empty,
        currentTrack: NativeTrack? = null,
        limit: Int = 200,
        queryVector: FloatArray? = null,
        embeddingStore: EmbeddingStore? = null,
        userTaste: UserTasteSnapshot? = null,
    ): List<Candidate> {
        if (library.isEmpty()) return emptyList()
        semanticStore.awaitLoaded()
        embeddingStore?.awaitLoaded()

        val featuresMap = library.associate { it.id to featuresStore.get(it.id) }
        // 同 ID 曲目共用最后一条元数据生成的档案，保留各路原始遍历顺序。
        val tracksById = library.associateBy { it.id }
        val cachedProfiles = semanticStore.getMany(tracksById.keys)
        fun profileFor(id: String): TrackSemanticProfile = cachedProfiles[id]
            ?: indexer.buildRuleBasedProfile(tracksById.getValue(id), featuresMap[id])
        fun batchProfiles(batch: List<NativeTrack>): Map<String, TrackSemanticProfile> = buildMap {
            for (track in batch) {
                if (track.id !in this) put(track.id, profileFor(track.id))
            }
        }

        val tagHits = ArrayList<TagRecall.Hit>()
        val semanticHits = ArrayList<TagRecall.Hit>()
        val broadHits = ArrayList<TagRecall.Hit>()
        val profileTagHits = ArrayList<Hit>()
        val preferenceDeltaHits = ArrayList<Hit>()
        val broadRandom = java.util.Random()
        val lexicalTerms by lazy { SemanticRecall.buildQueryTerms(intent, intent.queryText) }
        for (batch in library.asSequence().chunked(PROFILE_BATCH_SIZE)) {
            val profiles = batchProfiles(batch)
            tagHits.addTopHits(TagRecall.recall(intent, batch, profiles), 220) { it.score }
            val batchSemanticHits = if (queryVector != null && embeddingStore != null) {
                SemanticRecall.recallByVector(intent, batch, profiles, queryVector, embeddingStore)
            } else {
                SemanticRecall.recallLexical(intent, batch, profiles, lexicalTerms)
            }
            semanticHits.addTopHits(batchSemanticHits, SemanticRecall.HIT_LIMIT) { it.score }
            broadHits.addTopHits(
                SemanticRecall.recallBroad(intent, batch, profiles, broadRandom),
                SemanticRecall.BROAD_HIT_LIMIT,
            ) { it.score }
            profileTagHits.addTopHits(recallByProfileTags(tasteProfile, batch, profiles), 180) { it.score }
            preferenceDeltaHits.addTopHits(
                recallByPreferenceDelta(batch, profiles, featuresMap, behaviorPreference),
                120,
            ) { it.score }
        }
        // 只有全库没有任何向量命中时才补词法召回。
        if (queryVector != null && embeddingStore != null && semanticHits.isEmpty() && lexicalTerms.isNotEmpty()) {
            for (batch in library.asSequence().chunked(PROFILE_BATCH_SIZE)) {
                semanticHits.addTopHits(
                    SemanticRecall.recallLexical(intent, batch, batchProfiles(batch), lexicalTerms),
                    SemanticRecall.HIT_LIMIT,
                ) { it.score }
            }
        }

        val buckets = HashMap<String, Candidate>()
        fun ensure(track: NativeTrack): Candidate = buckets.getOrPut(track.id) {
            Candidate(track = track, features = featuresMap[track.id], semanticProfile = null)
        }
        fun hit(track: NativeTrack, source: Source, score: Double) {
            val c = ensure(track)
            if (source !in c.sources) c.sources.add(source)
            val prev = c.sourceScores[source] ?: 0.0
            if (score > prev) c.sourceScores[source] = score
        }

        // 1) text
        for (h in recallByText(intent, library)) hit(h.track, Source.Text, h.score)
        // 2) tag
        for (h in tagHits) hit(h.track, Source.Tag, h.score)
        // 3) semantic（向量优先，没有就 lexical）
        for (h in semanticHits) hit(h.track, Source.Semantic, h.score)
        // 4) semantic_broad
        for (h in broadHits) hit(h.track, Source.SemanticBroad, h.score)
        // 5) profile —— 艺人偏好只是软信号，不能改变本轮风格/语言等条件。
        for (h in recallByProfile(library, tasteProfile, userTaste)) hit(h.track, Source.Profile, h.score)
        // 5.1) profile_tags —— 画像派生的风格维度(主信号)
        for (h in profileTagHits) hit(h.track, Source.ProfileTags, h.score)
        // 5.2) acoustic —— 声学指纹距离匹配
        //      Android 端 TasteProfile.acoustics 还没接 Symphonia 聚合,这一路改成
        //      "即时聚合库内 features 当画像中心" 兜底,效果稍差但能让 Acoustic 路
        //      在 ranker 起作用,不至于权重浪费。后续 distill 写入 acoustics 后可改回
        //      读 profile.acoustics(跟 Web 一致)。
        for (h in recallByAcousticLibraryCenter(library, featuresMap)) hit(h.track, Source.Acoustic, h.score)
        // 6) audio
        for (h in recallByAudio(intent, library, featuresMap)) hit(h.track, Source.Audio, h.score)
        // 7) behavior
        for (h in recallByBehavior(library, behaviorEvents)) hit(h.track, Source.Behavior, h.score)
        // 7.1) preference_delta —— 最近完成/跳过推导出的风格偏好，不等同于单曲重复播放
        for (h in preferenceDeltaHits) hit(h.track, Source.PreferenceDelta, h.score)
        // 8) transition
        if (currentTrack != null) {
            for (h in recallByTransition(currentTrack, featuresMap[currentTrack.id], library, featuresMap)) {
                hit(h.track, Source.Transition, h.score)
            }
        }
        // 9) explore
        for (h in recallByExplore(library, tasteProfile, behaviorEvents)) hit(h.track, Source.Explore, h.score)

        return buckets.values
            .sortedByDescending { candidate -> candidate.sourceScores.values.sum() }
            .take(limit)
            .map { it.copy(semanticProfile = profileFor(it.track.id)) }
    }

    // ----- recall paths -----

    data class Hit(val track: NativeTrack, val score: Double)

    private fun <T> MutableList<T>.addTopHits(hits: List<T>, limit: Int, score: (T) -> Double) {
        if (hits.isEmpty()) return
        addAll(hits)
        // 稳定排序让旧批次的同分结果排在新批次前面。
        sortByDescending(score)
        if (size > limit) subList(limit, size).clear()
    }

    private val matchPunctuation = Regex("[\\s'\"·・\\-－—]+")
    private fun normalize(s: String): String = s.lowercase().replace(matchPunctuation, "")

    private fun recallByText(intent: PetIntent, library: List<NativeTrack>): List<Hit> {
        if (intent.textArtists.isEmpty() && intent.textTracks.isEmpty() && intent.textAlbums.isEmpty()) return emptyList()
        val artistKeys = intent.textArtists.map(::normalize).filter { it.isNotBlank() }
        val trackKeys = intent.textTracks.map(::normalize).filter { it.isNotBlank() }
        val albumKeys = intent.textAlbums.map(::normalize).filter { it.isNotBlank() }
        val out = ArrayList<Hit>()
        for (t in library) {
            val titleN = normalize(t.title)
            val artistN = t.artist.split("/", "&", ",").map { normalize(it) }.joinToString("/")
            val albumN = normalize(t.album)
            var score = 0.0
            for (k in trackKeys) {
                if (titleN == k) score += 1.0
                else if (k in titleN || titleN in k) score += 0.6
            }
            for (k in artistKeys) {
                val parts = artistN.split("/")
                if (parts.any { it == k }) score += 0.9
                else if (k in artistN) score += 0.5
            }
            for (k in albumKeys) {
                if (albumN == k) score += 0.7
                else if (k in albumN || albumN in k) score += 0.4
            }
            if (score > 0) out.add(Hit(t, score))
        }
        out.sortByDescending { it.score }
        return out.take(80)
    }

    private fun recallByProfile(
        library: List<NativeTrack>,
        profile: TasteProfile?,
        userTaste: UserTasteSnapshot?,
    ): List<Hit> {
        if (profile == null && userTaste == null) return emptyList()
        val topArtistKeys = HashMap<String, Double>()
        profile?.topArtists?.take(40)?.forEach {
            val key = ArtistResolver.identityKey(it.name)
            if (key.isNotBlank()) {
                topArtistKeys[key] = maxOf(topArtistKeys[key] ?: 0.0, it.affinity.toDouble().coerceIn(0.0, 1.0))
            }
        }
        val out = ArrayList<Hit>()
        for (t in library) {
            val score = userTaste?.artistAffinity(t) ?: t.artist.split("/", "&", ",", "、")
                .maxOfOrNull { topArtistKeys[ArtistResolver.identityKey(it)] ?: 0.0 }
                ?: 0.0
            if (score > 0) out.add(Hit(t, score))
        }
        out.sortByDescending { it.score }
        return out.take(120)
    }

    /**
     * 用画像的"风格维度"(genres / moods / eras / culturalContext) 对 semanticProfile
     * 做匹配。镜像 Web 端 recallByProfileTags —— 让"风格"接管"艺人"成为主信号。
     */
    private fun recallByProfileTags(
        profile: TasteProfile?,
        library: List<NativeTrack>,
        semanticMap: Map<String, TrackSemanticProfile>,
    ): List<Hit> {
        if (profile == null) return emptyList()
        val genreKeys = HashMap<String, Double>()
        profile.genres.take(12).forEach { genreKeys[normalize(it.tag)] = it.weight.toDouble() }
        val moodKeys = profile.moods.map(::normalize).filter { it.isNotBlank() }.toSet()
        val eraKeys = profile.eras.map { normalize(it.label) }.filter { it.isNotBlank() }.toSet()
        val culturalKeys = profile.culturalContext.map(::normalize).filter { it.isNotBlank() }.toSet()

        if (genreKeys.isEmpty() && moodKeys.isEmpty() && eraKeys.isEmpty() && culturalKeys.isEmpty()) return emptyList()

        val out = ArrayList<Hit>()
        for (t in library) {
            val sp = semanticMap[t.id] ?: continue
            var score = 0.0

            val trackGenres = (sp.genres + sp.subGenres + sp.styleAnchors).map(::normalize)
            for (g in trackGenres) {
                var matched = false
                for ((key, weight) in genreKeys) {
                    if (g == key || key in g || g in key) {
                        score += 0.45 * weight
                        matched = true
                        break
                    }
                }
                if (matched) break // 一次命中即可,不要把同一首歌的多个 tag 累加得太重
            }

            val trackVibes = (sp.moods + sp.scenes + sp.textures).map(::normalize)
            for (v in trackVibes) {
                if (v in moodKeys) { score += 0.30; break }
            }

            val decade = sp.decade
            if (!decade.isNullOrBlank() && normalize(decade) in eraKeys) {
                score += 0.25
            }

            if (culturalKeys.isNotEmpty()) {
                val ch = listOf(normalize(sp.region.key), normalize(sp.language.key))
                outer@ for (c in ch) {
                    for (ck in culturalKeys) {
                        if (c == ck || ck in c || c in ck) {
                            score += 0.30
                            break@outer
                        }
                    }
                }
            }

            if (score > 0) out.add(Hit(t, min(1.5, score)))
        }
        return out
    }

    /**
     * Android 兜底版:用库内所有 features 的 AcousticSummarizer 中位数当画像中心,
     * 算每首歌到中心的欧氏距离。等价于"library 自己平均水准之外不予推荐",
     * 比完全不参与好,但比 Web 端走 profile.acoustics 准确度差一些。
     */
    private fun recallByAcousticLibraryCenter(
        library: List<NativeTrack>,
        features: Map<String, AudioFeatures?>,
    ): List<Hit> {
        val featList = library.map { features[it.id] }
        val summary = AcousticSummarizer.summarize(featList)
        if (summary.analyzed < 20) return emptyList()
        val m = summary.metrics
        val targetBpm = m.bpmMedian ?: m.bpmMean ?: 100.0
        val targetRmsNorm = clamp01((m.rmsDbMean + 60.0) / 60.0)
        val targetCentroidKHz = m.centroidMean / 1000.0

        val out = ArrayList<Hit>()
        for (t in library) {
            val f = features[t.id] ?: continue
            val bpm = f.bpm ?: targetBpm
            val dBpm = min(1.0, kotlin.math.abs(bpm - targetBpm) / 60.0)
            val rmsNorm = clamp01((f.rmsDb + 60.0) / 60.0)
            val dRms = kotlin.math.abs(rmsNorm - targetRmsNorm)
            val centroidKHz = f.spectralCentroidHz / 1000.0
            val dCentroid = min(1.0, kotlin.math.abs(centroidKHz - targetCentroidKHz) / 3.0)
            val distance = kotlin.math.sqrt(dBpm * dBpm + dRms * dRms + dCentroid * dCentroid) / kotlin.math.sqrt(3.0)
            val score = 1.0 - distance
            if (score > 0.4) out.add(Hit(t, score))
        }
        out.sortByDescending { it.score }
        return out.take(140)
    }

    private fun clamp01(x: Double): Double = if (x < 0) 0.0 else if (x > 1) 1.0 else x

    private fun recallByAudio(intent: PetIntent, library: List<NativeTrack>, features: Map<String, AudioFeatures?>): List<Hit> {
        if (intent.musicHintsEnergy == "any") return emptyList()
        val range: Pair<Double, Double> = when (intent.musicHintsEnergy) {
            "low" -> 0.0 to 0.25
            "mid" -> 0.2 to 0.55
            else -> 0.45 to 1.0  // high
        }
        val bpmFloor = when (intent.musicHintsTransitionStyle) {
            "party" -> 110.0
            "tight" -> 100.0
            else -> 0.0
        }
        val out = ArrayList<Hit>()
        for (t in library) {
            val a = features[t.id] ?: continue
            val eMid = (a.introEnergy + a.outroEnergy) / 2.0
            if (eMid < range.first || eMid > range.second) continue
            if (bpmFloor > 0.0 && (a.bpm ?: 0.0) < bpmFloor) continue
            val mid = (range.first + range.second) / 2
            val score = 1 - min(1.0, kotlin.math.abs(eMid - mid) / max(0.01, mid))
            out.add(Hit(t, 0.4 + score * 0.4))
        }
        out.sortByDescending { it.score }
        return out.take(120)
    }

    private fun recallByBehavior(library: List<NativeTrack>, log: List<BehaviorEvent>): List<Hit> {
        if (log.isEmpty()) return emptyList()
        val cutoffMs = System.currentTimeMillis() - 90L * 24 * 3600 * 1000  // 近 90 天
        val nowMs = System.currentTimeMillis()
        val score = HashMap<String, Double>()
        for (ev in log) {
            if (ev.tsMs < cutoffMs) continue
            val ageHours = max(0.0, (nowMs - ev.tsMs) / 3_600_000.0)
            val decay = exp(-ageHours / 72.0)
            val w = when (ev.type) {
                BehaviorType.Completed -> 0.25
                BehaviorType.Skipped -> -0.6
                BehaviorType.ManualCut -> -0.15
                BehaviorType.PlayStarted -> 0.0
            }
            score[ev.trackId] = (score[ev.trackId] ?: 0.0) + w * decay
        }
        val byId = library.associateBy { it.id }
        val out = ArrayList<Hit>()
        for ((id, s) in score) {
            if (s <= 0) continue
            val t = byId[id] ?: continue
            out.add(Hit(t, min(1.5, s)))
        }
        out.sortByDescending { it.score }
        return out.take(80)
    }

    private fun recallByPreferenceDelta(
        library: List<NativeTrack>,
        semanticMap: Map<String, TrackSemanticProfile>,
        features: Map<String, AudioFeatures?>,
        behaviorPreference: BehaviorPreferenceSnapshot,
    ): List<Hit> {
        if (!behaviorPreference.hasSignal) return emptyList()
        val out = ArrayList<Hit>()
        for (t in library) {
            val score = behaviorPreference.scoreTrack(t, semanticMap[t.id], features[t.id])
            if (score > 0.18) out.add(Hit(t, min(1.4, score * 1.4)))
        }
        return out
    }

    private fun recallByTransition(
        current: NativeTrack,
        currentFeat: AudioFeatures?,
        library: List<NativeTrack>,
        features: Map<String, AudioFeatures?>,
    ): List<Hit> {
        if (currentFeat == null) return emptyList()
        val out = ArrayList<Hit>()
        for (t in library) {
            if (t.id == current.id) continue
            val f = features[t.id] ?: continue
            val risk = TransitionScore.risk(
                TransitionScore.Scored(current, currentFeat),
                TransitionScore.Scored(t, f),
                sameArtistPenalty = 0.0,
            )
            if (risk >= 1.0) continue
            out.add(Hit(t, 1.0 - risk))
        }
        out.sortByDescending { it.score }
        return out.take(60)
    }

    private fun recallByExplore(library: List<NativeTrack>, profile: TasteProfile?, log: List<BehaviorEvent>): List<Hit> {
        if (profile == null) return emptyList()
        val recentlyTouched = log.takeLast(30).map { it.trackId }.toSet()
        val topArtistKeys = profile.topArtists.take(30).map { normalize(it.name) }.toSet()
        val out = ArrayList<Hit>()
        for (t in library) {
            if (t.id in recentlyTouched) continue
            val matches = t.artist.split("/", "&", ",").any { normalize(it.trim()) in topArtistKeys }
            if (!matches) continue
            out.add(Hit(t, 0.4))
        }
        out.shuffle()
        return out.take(40)
    }
}
