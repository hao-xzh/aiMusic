package app.pipo.nativeapp.data

import android.content.Context
import app.pipo.nativeapp.data.agent.task.AgentTaskCoordinator
import app.pipo.nativeapp.data.agent.resolve.ArtistResolver
import app.pipo.nativeapp.data.dj.DjMode
import app.pipo.nativeapp.data.dj.station.DjChatMixRequest
import app.pipo.nativeapp.data.dj.station.DjChatMixWorkbench
import app.pipo.nativeapp.data.dj.station.DjStation
import app.pipo.nativeapp.data.dj.station.DjStationBuilder
import app.pipo.nativeapp.data.dj.station.DjStationScheduler
import app.pipo.nativeapp.data.dj.station.DjSeamFeedbackStore
import app.pipo.nativeapp.data.dj.station.DjStationStore
import app.pipo.nativeapp.playback.PlaybackSessionClock

/**
 * 全局 DI 容器。RustBridgeRepository 在 PipoApplication.onCreate 装配；
 * TasteProfileStore / DistillEngine 在 installContext 时装配（需要 Application Context）。
 */
object PipoGraph {
    private var applicationContext: Context? = null
    @Volatile private var musicCatalog: MusicCatalog? = null
    val music: MusicCatalog
        get() = musicCatalog ?: synchronized(this) {
            musicCatalog ?: MusicCatalog(checkNotNull(applicationContext), repository).also { musicCatalog = it }
        }
    lateinit var homeRecommendationStore: HomeRecommendationStore
        private set

    @Volatile
    private var overrideRepository: PipoRepository? = null

    @Volatile
    private var profileStore: TasteProfileStore? = null

    @Volatile
    private var featuresStore: AudioFeaturesStore? = null

    @Volatile
    private var behaviorLogger: BehaviorLog? = null

    @Volatile
    private var lastPlaybackStore: LastPlaybackStore? = null

    @Volatile
    private var semanticStore: TrackSemanticStore? = null

    @Volatile
    private var indexer: SemanticIndexer? = null

    @Volatile
    private var memory: PetMemory? = null

    @Volatile
    private var recLog: RecommendationLog? = null

    @Volatile
    private var recFeedbackLog: RecommendationFeedbackLog? = null

    @Volatile
    private var libraryAnalysis: LibraryAnalysis? = null

    @Volatile
    private var libraryLoader: LibraryLoader? = null

    @Volatile
    private var embedStore: EmbeddingStore? = null

    @Volatile
    private var embedIndexer: EmbeddingIndexer? = null

    @Volatile
    private var engine: DistillEngine? = null

    @Volatile
    private var distillCoord: DistillCoordinator? = null

    @Volatile
    private var recEngine: RecommendEngine? = null

    @Volatile
    private var behaviorPref: BehaviorPreferenceEngine? = null

    @Volatile
    private var agentTaskCoordinator: AgentTaskCoordinator? = null

    private var unifiedTaste: UserTasteStore? = null
    val userTaste: UserTasteStore
        get() = unifiedTaste ?: error("PipoGraph.installContext() must be called before userTaste")

    val agentTasks: AgentTaskCoordinator
        get() = agentTaskCoordinator ?: error("PipoGraph.installContext() must be called before agentTasks")

    val repository: PipoRepository
        get() = overrideRepository ?: emptyRepository

    val tasteProfileStore: TasteProfileStore
        get() = profileStore ?: error("PipoGraph.installContext() must be called before tasteProfileStore")

    val audioFeaturesStore: AudioFeaturesStore
        get() = featuresStore ?: error("PipoGraph.installContext() must be called before audioFeaturesStore")

    /** 智能切歌的结构/人声缓存（纯内存，Rust 侧另有磁盘缓存）。 */
    val trackStructureStore: TrackStructureStore = TrackStructureStore()

    val behaviorLog: BehaviorLog
        get() = behaviorLogger ?: error("PipoGraph.installContext() must be called before behaviorLog")

    val lastPlayback: LastPlaybackStore
        get() = lastPlaybackStore ?: error("PipoGraph.installContext() must be called before lastPlayback")

    val trackSemanticStore: TrackSemanticStore
        get() = semanticStore ?: error("PipoGraph.installContext() must be called before trackSemanticStore")

    val semanticIndexer: SemanticIndexer
        get() = indexer ?: SemanticIndexer(repository, trackSemanticStore, audioFeaturesStore)
            .also { indexer = it }

    val petMemory: PetMemory
        get() = memory ?: error("PipoGraph.installContext() must be called before petMemory")

    val recommendationLog: RecommendationLog
        get() = recLog ?: error("PipoGraph.installContext() must be called before recommendationLog")

    val recommendationFeedbackLog: RecommendationFeedbackLog
        get() = recFeedbackLog ?: error("PipoGraph.installContext() must be called before recommendationFeedbackLog")

    val libraryAnalyzer: LibraryAnalysis
        get() = libraryAnalysis ?: LibraryAnalysis(repository, audioFeaturesStore, trackStructureStore)
            .also { libraryAnalysis = it }

    val library: LibraryLoader
        get() = libraryLoader ?: LibraryLoader(repository).also { libraryLoader = it }

    val embeddingStore: EmbeddingStore
        get() = embedStore ?: error("PipoGraph.installContext() must be called before embeddingStore")

    val embeddingIndexer: EmbeddingIndexer
        get() = embedIndexer ?: EmbeddingIndexer(repository, embeddingStore, trackSemanticStore)
            .also { embedIndexer = it }

    val distillEngine: DistillEngine
        get() = engine ?: DistillEngine(repository, tasteProfileStore, audioFeaturesStore, behaviorLog)
            .also { engine = it }

    val distillCoordinator: DistillCoordinator
        get() = distillCoord ?: synchronized(this) {
            distillCoord ?: DistillCoordinator(distillEngine).also { distillCoord = it }
        }

    @Volatile
    private var djStationStore: DjStationStore? = null

    /** DJ 电台（串烧）的持久 owner：UI 读卡片，播放服务读冻结的接缝计划。 */
    val djStations: DjStationStore
        get() = djStationStore ?: error("PipoGraph.installContext() must be called before djStations")

    val djStationBuilder: DjStationBuilder
        get() = DjStationBuilder(checkNotNull(applicationContext), repository)

    internal val djChatMixWorkbench: DjChatMixWorkbench by lazy {
        DjChatMixWorkbench(checkNotNull(applicationContext), djStations)
    }

    val musicStudio: app.pipo.nativeapp.data.studio.MusicStudioClient by lazy {
        app.pipo.nativeapp.data.studio.MusicStudioClient(checkNotNull(applicationContext))
    }

    val studioChatSources: app.pipo.nativeapp.data.studio.StudioChatSources by lazy {
        app.pipo.nativeapp.data.studio.StudioChatSources(checkNotNull(applicationContext), musicStudio)
    }

    internal val onlineMediaAnalyzer: app.pipo.nativeapp.data.studio.OnlineMediaAnalyzer by lazy {
        app.pipo.nativeapp.data.studio.OnlineMediaAnalyzer(checkNotNull(applicationContext))
    }

    val studioMixtapes: app.pipo.nativeapp.data.studio.StudioMixtapeDelivery by lazy {
        app.pipo.nativeapp.data.studio.StudioMixtapeDelivery(checkNotNull(applicationContext), musicStudio)
    }

    internal fun openMixtapeWorkbench(
        requestId: String,
        scene: String,
        artist: String?,
        queries: List<String>,
        tracks: List<NativeTrack> = emptyList(),
        mixBrief: String = "",
        allowTrimIntro: Boolean = true,
        allowTrimOutro: Boolean = true,
        goals: List<app.pipo.nativeapp.data.dj.station.DjMixGoal> = emptyList(),
        allowUnmixed: Boolean = true,
        requestedTrackCount: Int? = null,
        requiredTrackIds: List<String> = emptyList(),
    ): DjStation? {
        val canonicalArtist = artist?.trim()?.take(80)?.takeIf { it.isNotEmpty() }?.let {
            ArtistResolver(emptyList()).resolve(it).canonical
        }
        val request = DjChatMixRequest(
            scene = scene.trim().take(80).ifBlank { "按我的口味" },
            artist = canonicalArtist,
            queries = queries.map { it.trim().take(100) }.filter { it.isNotEmpty() }.distinct().take(8),
            tracks = tracks.distinctBy { it.id }.take(DjStationScheduler.MAX_CHAT_MIX_TRACKS),
            mixBrief = mixBrief.trim().take(1_000),
            allowTrimIntro = allowTrimIntro,
            allowTrimOutro = allowTrimOutro,
            goals = goals,
            allowUnmixed = allowUnmixed,
            requestedTrackCount = requestedTrackCount,
            requiredTrackIds = requiredTrackIds,
        )
        return DjStationScheduler.openChatWorkbench(requestId, request)
    }

    @Volatile
    private var djSeamFeedbackStore: DjSeamFeedbackStore? = null

    /** Mixtape 接缝级听众反馈（跳过 / 听完）的持久 owner：播放服务写，电台构建器选歌时读。 */
    val djSeamFeedback: DjSeamFeedbackStore
        get() = djSeamFeedbackStore ?: error("PipoGraph.installContext() must be called before djSeamFeedback")

    /** 低成本本地偏好 delta：从 BehaviorLog 推导最近口味，不走 AI / 网络。 */
    val behaviorPreference: BehaviorPreferenceEngine
        get() = behaviorPref ?: BehaviorPreferenceEngine(
            behaviorLog = behaviorLog,
            library = library,
            semanticStore = trackSemanticStore,
            featuresStore = audioFeaturesStore,
            indexer = semanticIndexer,
        ).also { behaviorPref = it }

    /** 业界主流多路召回 + 排序 + 多样性 rerank 的推荐引擎。default 续杯走它。 */
    val recommendEngine: RecommendEngine
        get() = recEngine ?: RecommendEngine(
            library = library,
            featuresStore = audioFeaturesStore,
            behaviorLog = behaviorLog,
            recommendationLog = recommendationLog,
            repository = repository,
            behaviorPreference = behaviorPreference,
            semanticStore = trackSemanticStore,
        ).also { recEngine = it }

    /** Bridge 还没装配前的空仓库——所有页面走 React 端的"空状态"分支。 */
    private val emptyRepository: PipoRepository by lazy { EmptyPipoRepository() }

    fun installRepository(repository: PipoRepository) {
        overrideRepository = repository
        engine = null            // 仓库换了，引擎要跟着换
        indexer = null
        libraryLoader = null
        libraryAnalysis = null
        embedIndexer = null
        recEngine = null
        behaviorPref = null
    }

    fun installContext(context: Context) {
        val app = context.applicationContext
        applicationContext = app
        PlaybackSessionClock.installContext(app)
        DjMode.installContext(app)
        if (!::homeRecommendationStore.isInitialized) homeRecommendationStore = HomeRecommendationStore(app)
        if (agentTaskCoordinator == null) agentTaskCoordinator = AgentTaskCoordinator(app)
        if (profileStore == null) profileStore = TasteProfileStore(app)
        if (featuresStore == null) featuresStore = AudioFeaturesStore(app)
        if (behaviorLogger == null) behaviorLogger = BehaviorLog(app)
        if (lastPlaybackStore == null) lastPlaybackStore = LastPlaybackStore(app)
        if (semanticStore == null) semanticStore = TrackSemanticStore(app)
        if (memory == null) memory = PetMemory(app)
        if (unifiedTaste == null) unifiedTaste = UserTasteStore(app)
        if (recLog == null) recLog = RecommendationLog(app)
        if (recFeedbackLog == null) recFeedbackLog = RecommendationFeedbackLog(app) {
            HomeRecommendationStore.accountKey(
                repository.account.value?.userId,
                HomeRecommendationStore.qqAccountId(music.qqTransport.connection.value),
            )
        }
        if (embedStore == null) embedStore = EmbeddingStore(app)
        if (djStationStore == null) djStationStore = DjStationStore(app)
        if (djSeamFeedbackStore == null) djSeamFeedbackStore = DjSeamFeedbackStore(java.io.File(app.filesDir, "dj"))
    }
}
