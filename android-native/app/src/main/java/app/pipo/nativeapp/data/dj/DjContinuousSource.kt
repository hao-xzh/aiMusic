package app.pipo.nativeapp.data.dj

import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.AiQueueContinuationSnapshot
import app.pipo.nativeapp.data.ContinuousQueueSource
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.PipoRepository
import app.pipo.nativeapp.data.TrackDedupe
import app.pipo.nativeapp.data.agent.domain.AgentTurnInput
import app.pipo.nativeapp.data.agent.domain.ContinuationMode
import app.pipo.nativeapp.data.agent.domain.ContinuationPolicy
import app.pipo.nativeapp.data.agent.domain.MusicGoal
import app.pipo.nativeapp.data.agent.domain.MusicSelectionMode
import app.pipo.nativeapp.data.agent.domain.MusicStyleProfile
import app.pipo.nativeapp.data.agent.domain.MusicTurnPlan
import app.pipo.nativeapp.data.agent.domain.PlannedAction
import app.pipo.nativeapp.data.agent.domain.PlayMode
import app.pipo.nativeapp.data.agent.resolve.MusicResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * DJ 模式的续播源：整场 set 不断流地按口味选歌，并排成好接的顺序。
 *
 * 召回只走自有口味路线：LLM 给的风格方向（MusicResolver 续播源，本地库优先）→
 * RecommendEngine 口味推荐（与默认 AI 续播同一条兜底）→ 配比缺语种时按语种补召回。
 * 过量召回约 30 首后过滤衍生版本，再由 [DjSetPlanner] 排出一批。DJ 被退出后它退化成普通续播，
 * 不再过滤和编排，所以“退出 DJ”不需要改队列。
 */
class DjContinuousSource private constructor(
    private val repository: PipoRepository,
    private val styleHints: List<String>,
    seed: NativeTrack?,
    private val goal: MusicGoal,
) : ContinuousQueueSource {
    private val mutex = Mutex()
    private var anchor: DjSetPlanner.Candidate? = seed?.let { DjSetPlanner.Candidate(it, 0, DjTrackTraits.language(it)) }
    private val history = ArrayDeque<DjSetPlanner.Candidate>()
    private var styleSourceCreated = false
    private var styleSourceInstance: ContinuousQueueSource? = null
    private val languageSources = HashMap<DjLanguage, ContinuousQueueSource?>()

    override suspend fun fetchMore(excludeIds: Set<Long>): List<NativeTrack> = mutex.withLock {
        val session = DjMode.current() ?: return@withLock plainFetch(excludeIds)
        val startedAt = System.currentTimeMillis()
        val params = session.params
        val anchorTitle = anchor?.track?.title
        val pool = LinkedHashMap<String, NativeTrack>()
        val recentKeys = (history.map { it.track } + listOfNotNull(anchor?.track)).mapTo(HashSet()) { TrackDedupe.songKey(it) }
        fun addAll(tracks: List<NativeTrack>): Int {
            var added = 0
            for (track in tracks) {
                val key = TrackDedupe.songKey(track)
                if (key in recentKeys || key in pool || PipoGraph.userTaste.dislikesArtist(track.artist)) continue
                if (track.neteaseId != null && track.neteaseId in excludeIds) continue
                pool[key] = track
                added += 1
            }
            return added
        }

        val styleCount = styleSource()?.let { addAll(safeFetch(it, excludeIds, "style")) } ?: 0
        val tasteCount = addAll(
            runCatching {
                PipoGraph.recommendEngine.fetchMore(anchor = anchor?.track, excludeIds = excludeIds,
                    wantCount = TASTE_RECALL, multiProviderPlayback = false)
            }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList()),
        )
        var languageTopUp = 0
        for (language in languagesShort(pool.values, params)) {
            val source = if (language in languageSources) languageSources[language] else {
                resolverSource(styleGoal(styleHints, listOf(languageTag(language))), languageQuery(language))
                    .also { languageSources[language] = it }
            } ?: continue
            languageTopUp += addAll(safeFetch(source, excludeIds, "language_${language.name.lowercase()}"))
        }

        val markers = HashMap<String, Int>()
        val clean = pool.values.filter { track ->
            val marker = DjVersionFilter.derivativeMarker(track, styleHints)
            if (marker != null) markers[marker] = (markers[marker] ?: 0) + 1
            marker == null
        }
        val candidates = clean.mapIndexed { index, track -> DjSetPlanner.Candidate(track, index, DjTrackTraits.language(track)) }
        val result = DjSetPlanner.order(anchor, history.toList(), candidates, params, BATCH_SIZE)
        result.ordered.forEach { history.addLast(it) }
        while (history.size > HISTORY_SIZE) history.removeFirst()
        result.ordered.lastOrNull()?.let { anchor = it }

        DiagnosticsLogStore.record(
            area = "dj",
            event = "dj_selection",
            fields = mapOf(
                "djSession" to session.id,
                "anchorTitle" to anchorTitle,
                "styleRecalled" to styleCount,
                "tasteRecalled" to tasteCount,
                "languageTopUp" to languageTopUp,
                "poolCount" to pool.size,
                "derivativeFiltered" to (pool.size - clean.size),
                "derivativeMarkers" to markers.entries.sortedByDescending { it.value }.take(6)
                    .joinToString(",") { "${it.key}:${it.value}" },
                "admittedCount" to result.admittedCount,
                "selectedCount" to result.ordered.size,
                "languages" to result.ordered.joinToString("") { languageCode(it.language) },
                "meanMixability" to "%.2f".format(result.meanMix),
                "elapsedMs" to (System.currentTimeMillis() - startedAt),
            ) + DjMode.paramFields(params),
        )
        result.ordered.map { it.track }
    }

    override fun snapshot(): AiQueueContinuationSnapshot =
        AiQueueContinuationSnapshot(goal = goal, userText = SNAPSHOT_USER_TEXT, plannerRaw = PLANNER_RAW)

    /** 衍生版本只在 DJ 期间拦；URL 解析可能换成别的版本，入队前再核一次。 */
    override fun acceptsResolved(track: NativeTrack): Boolean =
        !PipoGraph.userTaste.dislikesArtist(track.artist) &&
            (!DjMode.isActive() || !DjVersionFilter.isDerivative(track, styleHints))

    /**
     * 内部已含 RecommendEngine 口味兜底；这里返回空说明默认推荐也空了。不交给播放器换成默认源
     * （那会丢掉 DJ 过滤和编排），而是保留本源、退避后重试——AI 电台不会因此被拆掉。
     */
    override fun permitsDefaultFallback(): Boolean = false

    private suspend fun plainFetch(excludeIds: Set<Long>): List<NativeTrack> {
        styleSource()?.let { source -> safeFetch(source, excludeIds, "style").takeIf { it.isNotEmpty() }?.let { return it } }
        return runCatching {
            PipoGraph.recommendEngine.fetchMore(anchor = anchor?.track, excludeIds = excludeIds,
                wantCount = BATCH_SIZE, multiProviderPlayback = false)
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
    }

    private suspend fun safeFetch(source: ContinuousQueueSource, excludeIds: Set<Long>, route: String): List<NativeTrack> =
        try {
            source.fetchMore(excludeIds)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            DiagnosticsLogStore.record(
                area = "dj",
                event = "dj_recall_failed",
                fields = mapOf("route" to route, "errorType" to error::class.java.simpleName),
            )
            emptyList()
        }

    /** 设了配比时，池里明显不够的那个语种需要补召回。 */
    private fun languagesShort(pool: Collection<NativeTrack>, params: DjMode.Params): List<DjLanguage> {
        val share = params.languageMix.chineseShare ?: return emptyList()
        val counts = pool.groupingBy { DjTrackTraits.language(it) }.eachCount()
        return buildList {
            if (share > 0f && (counts[DjLanguage.Chinese] ?: 0) < MIN_LANGUAGE_POOL) add(DjLanguage.Chinese)
            if (share < 1f && (counts[DjLanguage.English] ?: 0) < MIN_LANGUAGE_POOL) add(DjLanguage.English)
        }
    }

    private suspend fun resolverSource(goal: MusicGoal, query: String): ContinuousQueueSource? = try {
        // 续播源的 userText 会成为兜底搜索词：只放风格/语种描述，绝不能是“你当dj”这类原话。
        MusicResolver(repository, multiProviderPlayback = false).continuousSourceFor(
            action = PlannedAction.PlayRequest(actionId = "dj_recall", mode = PlayMode.ReplaceQueue, primaryGoal = goal),
            plan = MusicTurnPlan(turnId = "dj_recall", userText = query, actions = emptyList(), plannerRaw = PLANNER_RAW),
            input = AgentTurnInput(userText = query, history = emptyList(), currentTrack = anchor?.track, userFacts = ""),
        )
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        DiagnosticsLogStore.record(
            area = "dj",
            event = "dj_recall_failed",
            fields = mapOf("route" to "resolver_source", "errorType" to error::class.java.simpleName),
        )
        null
    }

    private suspend fun styleSource(): ContinuousQueueSource? {
        if (styleHints.isEmpty()) return null
        if (!styleSourceCreated) {
            styleSourceCreated = true
            styleSourceInstance = resolverSource(styleGoal(styleHints, emptyList()), styleHints.joinToString(" "))
        }
        return styleSourceInstance
    }

    companion object {
        const val PLANNER_RAW = "dj_mode_set"
        private const val SNAPSHOT_USER_TEXT = "dj_set"
        private const val BATCH_SIZE = 8
        private const val TASTE_RECALL = 30
        private const val HISTORY_SIZE = 10
        private const val MIN_LANGUAGE_POOL = 4

        /** 新开（或调整）DJ：从当前曲接着排 set。 */
        fun create(repository: PipoRepository, params: DjMode.Params, seed: NativeTrack?): DjContinuousSource =
            DjContinuousSource(repository, params.styleHints, seed, goalFor(params))

        /** 播放器进程重建后从持久的续播快照恢复：从队尾接着排。 */
        fun restore(snapshot: AiQueueContinuationSnapshot, repository: PipoRepository, seed: NativeTrack?): DjContinuousSource {
            val hints = DjMode.current()?.params?.styleHints ?: snapshot.goal.styleProfile.genres
            return DjContinuousSource(repository, hints, seed, snapshot.goal)
        }

        fun goalFor(params: DjMode.Params): MusicGoal = styleGoal(params.styleHints, emptyList())

        private fun styleGoal(hints: List<String>, languages: List<String>): MusicGoal = MusicGoal(
            // 语种补召回只拦有证据的不符语种，资料不全的歌仍可入池。
            hardLanguages = languages,
            selectionMode = MusicSelectionMode.OpenRecommendation,
            styleProfile = MusicStyleProfile(
                semanticQuery = hints.joinToString(" "),
                genres = hints,
                languages = languages,
            ),
            continuationPolicy = ContinuationPolicy(mode = ContinuationMode.SameIntent),
        )

        private fun languageTag(language: DjLanguage): String = if (language == DjLanguage.Chinese) "zh" else "en"

        private fun languageQuery(language: DjLanguage): String = if (language == DjLanguage.Chinese) "中文歌" else "英文歌"

        private fun languageCode(language: DjLanguage): String = when (language) {
            DjLanguage.Chinese -> "Z"
            DjLanguage.English -> "E"
            DjLanguage.Other -> "O"
            DjLanguage.Unknown -> "?"
        }
    }
}
