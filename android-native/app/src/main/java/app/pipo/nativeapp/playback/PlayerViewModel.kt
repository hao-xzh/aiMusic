package app.pipo.nativeapp.playback

import app.pipo.nativeapp.data.agent.lifecycle.launchWithAgentStorageLease
import android.app.Application
import android.content.ComponentName
import android.net.ConnectivityManager
import android.os.SystemClock
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.runtime.AppForeground
import app.pipo.nativeapp.data.AudioAnalysisIds
import app.pipo.nativeapp.data.BehaviorType
import app.pipo.nativeapp.data.ContinuousQueueSource
import app.pipo.nativeapp.data.Discovery
import app.pipo.nativeapp.data.LastPlaybackStore
import app.pipo.nativeapp.data.LyricTiming
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.updateSettings
import app.pipo.nativeapp.data.PipoRepository
import app.pipo.nativeapp.data.PipoLyricLine
import app.pipo.nativeapp.data.PipoLyricAlignment
import app.pipo.nativeapp.data.QueueContinuationExclusions
import app.pipo.nativeapp.data.RecommendationLog
import app.pipo.nativeapp.data.SmoothQueue
import app.pipo.nativeapp.data.TrackDedupe
import app.pipo.nativeapp.data.TransitionScore
import app.pipo.nativeapp.data.coverImageRequest
import app.pipo.nativeapp.data.dj.DjContinuousSource
import app.pipo.nativeapp.data.dj.DjLyricRepeats
import app.pipo.nativeapp.data.dj.DjMode
import app.pipo.nativeapp.data.agent.memory.AgentLedgerStore
import app.pipo.nativeapp.data.studio.StudioMixtapeRecord
import app.pipo.nativeapp.playback.orchestrator.AgentQueueRequest
import app.pipo.nativeapp.playback.splice.SpliceItems
import app.pipo.nativeapp.playback.splice.SpliceRuntime
import app.pipo.nativeapp.playback.orchestrator.CommittedQueuePlan
import app.pipo.nativeapp.playback.orchestrator.CommittedQueuePlanStore
import app.pipo.nativeapp.playback.orchestrator.MixMode
import app.pipo.nativeapp.playback.orchestrator.MixPolicy
import app.pipo.nativeapp.playback.orchestrator.PlaybackOrchestrator
import app.pipo.nativeapp.playback.orchestrator.PlaybackQueueWriter
import app.pipo.nativeapp.playback.orchestrator.PlaybackSessionManager
import app.pipo.nativeapp.playback.orchestrator.QueueCommitResult
import app.pipo.nativeapp.playback.orchestrator.QueueOperation
import app.pipo.nativeapp.playback.orchestrator.TransitionPreparer
import coil.Coil
import coil.request.SuccessResult
import app.pipo.nativeapp.BuildConfig
import app.pipo.nativeapp.apple.MixedPlayback
import app.pipo.nativeapp.apple.ApplePlaybackPresentation
import app.pipo.nativeapp.data.MusicProviders
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import app.pipo.nativeapp.playback.listentogether.ListenTogetherHost
import app.pipo.nativeapp.playback.listentogether.ListenTogetherRoomState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

/**
 * 播放状态 —— 镜像 src/lib/player-state.tsx 的 PlayerState。
 *
 * 跟 React 端一致的初始 state：current 为 null，queue 空，positionMs 0。
 * 没有任何虚构数据；只在拿到真账号 + 真歌单后才进入正常播放。
 */
data class PlayerUiState(
    val queue: List<NativeTrack> = emptyList(),
    val currentIndex: Int = 0,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val currentTrackId: String? = null,
    val artworkUrl: String? = null,
    /** 当前流是杜比全景声版本：播放页在标题后显示杜比图标。 */
    val isDolbyStream: Boolean = false,
    val isPlaying: Boolean = false,
    val durationMs: Long = 0L,
    val lyrics: List<PipoLyricLine> = emptyList(),
    val isLyricsLoading: Boolean = false,
    val isReady: Boolean = false,
    val isLoading: Boolean = false,
    val playbackMode: PlaybackQueueMode = PlaybackQueueMode.ShufflePlay,
    val isRoomPlayback: Boolean = false,
    val isAppleMusic: Boolean = false,
    val roomMediaEpoch: String? = null,
    val sourceProviderId: String? = queue.getOrNull(currentIndex)?.musicSource?.providerId,
)

enum class PlaybackQueueMode {
    ShufflePlay,
    OrderOnce,
    PlaylistLoop,
    SingleLoop,
    AiRadio,
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlayerViewModel(
    application: Application,
) : AndroidViewModel(application) {
    private val appContext = application.applicationContext
    private val repository = PipoGraph.repository
    private val controllerFuture = MediaController.Builder(
        appContext,
        SessionToken(appContext, ComponentName(appContext, PipoPlaybackService::class.java)),
    ).buildAsync()

    private var controller: MediaController? = null
    private var localPresentation: Pair<PlayerUiState, Long>? = null
    private var presentedRoomEpoch: String? = null
    private var loadedLyricsFor: String? = null
    /** 每发一次 lyrics 拉取递增；fetch 完成时跟该值对比，过期 fetch 丢弃。
     *  比对 trackId 的方案在 A→B→A 的快速切歌下会误把 B 的延迟响应判成 "目标还是 A" 写入。 */
    private var lyricsRequestSeq: Long = 0L
    /** 上一次歌词拉取协程 —— 启新的之前 cancel,避免快速切歌时一堆协程攒着等
     *  callRaw 的 30s timeout 槽位。lyricsRequestSeq 已经保证写不进 stale 数据,
     *  这里 cancel 是早释放资源 + 避免 IO 线程堆积。 */
    private var lyricsJob: Job? = null
    private var currentLyricsRequest: LyricsRequest? = null
    private var nextLyricsRequest: LyricsRequest? = null

    /** 只保留当前曲和实际下一首；切歌时接管同一请求，不再重复走多来源查询。 */
    private class LyricsRequest(
        val trackId: String,
        val track: NativeTrack?,
        scope: CoroutineScope,
        repository: PipoRepository,
    ) {
        var result: Result<List<PipoLyricLine>>? = null
            private set
        var studioRecord: StudioMixtapeRecord? = null
            private set

        /** 结构分析就绪后按对齐度重选的结果；优先于首次结果。 */
        @Volatile
        var refined: List<PipoLyricLine>? = null

        private var preview: List<PipoLyricLine>? = null
        var onPreview: ((List<PipoLyricLine>) -> Unit)? = null
        val lines: List<PipoLyricLine>? get() = refined ?: result?.getOrNull()?.takeIf { it.isNotEmpty() } ?: preview

        val deferred = scope.async {
            val loaded = try {
                Result.success(
                    if (trackId.startsWith("studio-mixtape:")) {
                        studioRecord = withContext(Dispatchers.IO) {
                            app.pipo.nativeapp.data.studio.StudioPlaybackSlice.resultId(trackId)?.let { PipoGraph.studioMixtapes.hydrateResult(it) }
                        }
                        val presentation = studioRecord?.presentation?.let { base ->
                            track?.studioPlayback?.let { base.slice(it.startMs,it.endMs) } ?: base
                        }
                        presentation?.lyrics(repository).orEmpty().also { lines ->
                            DiagnosticsLogStore.record("lyrics", "studio_mapping_loaded", mapOf(
                                "trackId" to trackId,
                                "sourceCount" to (presentation?.sources?.size ?: 0),
                                "mappingStatus" to (presentation?.status ?: "delivery_record_unavailable"),
                                "lyricsStatus" to (presentation?.lyricsStatus ?: "not_requested"),
                                "lineCount" to lines.size,
                            ))
                        }
                    } else if (track != null) repository.lyricsForPlayback(track) { lines ->
                        preview = lines
                        onPreview?.invoke(lines)
                    }
                    else repository.lyricsForTrack(trackId),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Result.failure(error)
            }
            result = loaded
            onPreview = null
            if (!loaded.getOrNull().isNullOrEmpty()) preview = null
            // 歌词时间轴就是最准的人声区间：给智能切歌判断“最后一句何时唱完/第一句何时开口”。
            loaded.getOrNull()?.takeIf { it.isNotEmpty() }?.let { lines ->
                // 重复歌词行先写：结构缓存一更新就会触发重新规划，规划时要能看到副歌线索。
                DjLyricRepeats.put(trackId, lines)
                PipoGraph.trackStructureStore.putLyrics(trackId, lines)
            }
            loaded
        }

        fun matches(id: String, metadata: NativeTrack?): Boolean {
            if (trackId != id) return false
            if (track == null || metadata == null) return true
            return track.neteaseId == metadata.neteaseId &&
                track.title == metadata.title && track.artist == metadata.artist && track.album == metadata.album &&
                (track.durationMs <= 0L || metadata.durationMs <= 0L ||
                    kotlin.math.abs(track.durationMs - metadata.durationMs) <= 1_000L)
        }
    }
    /** playFromAgent / playTrack 的 phase generation —— phase-2 完成时跟当前值
     *  对比,不一致说明用户已经启了新的播放,phase-2 的 addMediaItems 不能往
     *  新队列尾部追(否则会污染新歌单)。 */
    private var playGen: Int = 0
    private data class SearchSelection(
        val requestId: String, val track: NativeTrack, val owner: String, val selectedAtMs: Long,
        val resolvedId: String? = null, val generation: Int = -1,
    )
    private var searchSelection: SearchSelection? = null
    private var queueSelectionJob: Job? = null
    private var queueSelectionGeneration: Long = 0L
    private var startupPlaybackJob: Job? = null
    private var startupPlaybackSequence = 0L
    private var startupPlaybackPending = false
    private var startupPlayRequested = false
    private var pendingControllerAction: (() -> Unit)? = null

    private sealed interface PendingAgentPlayback {
        data class Replace(
            val initialBatch: List<NativeTrack>,
            val source: ContinuousQueueSource?,
            val queueVersion: Long,
            val requestId: String,
        ) : PendingAgentPlayback


    }

    private val pendingAgentPlayback = ArrayDeque<PendingAgentPlayback>()
    private val agentInsertMutex = Mutex()

    private val queueRecommendationAvoidIds = LinkedHashSet<Long>()
    private val queueRecommendationAvoidSongKeys = LinkedHashSet<String>()
    private var activeRecommendationContextText: String? = null

    // 真正的播放权威仍是 MediaSessionService 里的主 ExoPlayer。Service 侧的 SmartAutoMixer
    // 只在 TransitionScore 高置信度时做单播放器智能切换；这里负责把队列排到更容易接。

    /**
     * 续杯式队列扩展。镜像 src/lib/player-state.tsx 的 `continuousSourceRef`：
     *   - 默认走 Discovery（同 artist + 当前 taste tags）
     *   - PipoNativeApp 在用户走 AI 选歌路径时可以替换为 pet-agent 的 source
     */
    /** 默认续杯源 —— RecommendEngine 多路召回 + 多因子打分 + 多样性 rerank。
     *  本地库 + 听歌行为 + 口味画像越丰富，结果越准；冷启动也能给"音色 + 标签"召回。
     *  在 RecommendEngine 之上再加一层"排除当前队列已有 songKey"做最终安全网。 */
    private val defaultContinuousSource = object : ContinuousQueueSource {
        override suspend fun fetchMore(excludeIds: Set<Long>) = fetchDefaultRecommendations(excludeIds)
        override suspend fun fetchMore(exclusions: QueueContinuationExclusions) =
            fetchDefaultRecommendations(exclusions.neteaseIds, exclusions.songKeys)
        override fun acceptsResolved(track: NativeTrack) = !PipoGraph.userTaste.dislikesArtist(track.artist)
    }

    private suspend fun fetchDefaultRecommendations(
        excludeIds: Set<Long>, excludeSongKeys: Set<String> = emptySet(),
    ): List<NativeTrack> {
        val current = state.queue.getOrNull(state.currentIndex)
        val raw = PipoGraph.recommendEngine.fetchMore(
            anchor = current,
            excludeIds = excludeIds,
            wantCount = QUEUE_EXTEND_FETCH_CANDIDATE_COUNT,
            excludeSongKeys = excludeSongKeys,
        )
        val existingSongKeys = state.queue.mapTo(HashSet()) { TrackDedupe.songKey(it) }
        val unique = raw.filter { TrackDedupe.songKey(it) !in existingSongKeys }
        return if (current != null && unique.size > 1) {
            SmoothQueue.smooth(
                tracks = listOf(current) + unique,
                featuresStore = featuresStore,
                startTrackId = current.id,
                mode = SmoothQueue.Mode.Discovery,
            ).filter { it.id != current.id }
        } else {
            unique
        }
    }
    private var continuousSource: ContinuousQueueSource? = null
    /** 最近一次 Agent 主队列的续播源。
     * active source 受播放模式控制：OrderOnce/Shuffle 不续，AiRadio 才启用；
     * InsertNext 不会写这个字段，所以“下一首插歌”不会污染当前主指令的自动续播。 */
    private var lastAgentContinuousSource: ContinuousQueueSource? = null
    /** 续杯调用是否在飞行中 —— 防短时间内重复触发 */
    private var fetchingMore = false
    /** current 后剩 < N 首时触发续杯。3 = 至少留 2 首缓冲；DJ set 要提前分析和编排，剩 6 首就补。 */
    private val extendThreshold: Int
        get() = if (DjMode.isActive()) DJ_EXTEND_THRESHOLD else 3
    private val urlResolver by lazy {
        PlaybackUrlResolver(
            repository, PipoGraph.music, PlaybackStreamLevels::playback, STREAM_URL_TIMEOUT_MS,
            verifiedTrack = ::verifiedMixtapeAudioTrack,
            allowVerifiedTrackFallback = ::isPlayingChatWorkbench,
        )
    }
    private val mediaFactory by lazy { PlayerMediaFactory(featuresStore) }
    private val behaviorTracker by lazy {
        PlaybackBehaviorTracker(PipoGraph.behaviorLog, viewModelScope, PipoGraph.recommendationFeedbackLog)
    }

    // gapless 模式不需要 currentPlan / overlapStartedFor / fadeOutScheduledFor / fadeJob
    // 所有跨曲过渡交给 ExoPlayer 自己处理（ConcatenatingMediaSource 内部已经做缓冲预拉）

    private val lastPlaybackStore by lazy { PipoGraph.lastPlayback }

    /** init 时加载的上次播放快照 —— controller ready 时复原到 ExoPlayer */
    private val savedSnapshot: LastPlaybackStore.Snapshot? = runCatching { PipoGraph.lastPlayback.load() }.getOrNull()

    var state by mutableStateOf(
        savedSnapshot?.let { snap ->
            val cur = snap.queue.getOrNull(snap.currentIndex)
            PlayerUiState(
                queue = snap.queue,
                currentIndex = snap.currentIndex,
                currentTrackId = cur?.id,
                title = cur?.title.orEmpty(),
                artist = cur?.artist.orEmpty(),
                album = cur?.album.orEmpty(),
                artworkUrl = cur?.artworkUrl,
                isDolbyStream = PlaybackStreamLevels.isDolby(cur?.streamCacheKey),
                isPlaying = false,
                durationMs = cur?.durationMs ?: 0L,
                isReady = false,
                playbackMode = if (snap.mixed != null || lastPlaybackStore.hasContinuation()) {
                    PlaybackQueueMode.entries.firstOrNull { it.name == lastPlaybackStore.savedPlaybackMode() }
                        ?: PlaybackQueueMode.AiRadio
                } else PlaybackQueueMode.ShufflePlay,
            )
        } ?: PlayerUiState(),
    )
        private set

    /**
     * 播放进度(毫秒)—— 从 [state] 拆出来的高频状态。
     *
     * 30Hz 的 refreshPosition 只更新这一个 Long,不再每帧重建整个 PlayerUiState。这样只有真正
     * 用到进度的叶子(进度条 / 时间标签 / 歌词时钟)才随之重组;顶层 shell 与播放页其余部分
     * 只在元数据(标题、封面、播放态…)真正变化时才重组,告别 30Hz 全树 churn。
     */
    var positionMs by mutableLongStateOf(
        savedSnapshot?.let { snap ->
            val cur = snap.queue.getOrNull(snap.currentIndex)
            safeResumePosition(snap.positionMs, cur?.durationMs ?: 0L)
        } ?: 0L,
    )
        private set

    var lyricPlaybackSpeed by mutableStateOf(1f)
        private set

    private var lyricSeekUntilMs = 0L
    var lyricPlaybackDiscontinuitySequence by mutableLongStateOf(0L)
        private set

    /** 已经在本曲尝试过 URL 重签的 trackId —— 重签后再失败就别回头了，跳下一首 */
    private val urlRefreshTried = HashSet<String>()
    /** 当前正在刷新 URL 的 trackId —— 错误风暴里只让一个刷新协程在飞 */
    private var refreshingUrlForTrack: String? = null
    /** 这次 PLAYLIST_CHANGED 是否只是我们用新 URL 替换了同一首，而不是用户换队列 */
    private var urlRefreshReplacementTrackId: String? = null
    /** 防止一串坏 URL 把整张歌单瞬间跳空。真正出声后清零。 */
    private var recoverySkipCount = 0
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private val nextTrackPrewarmer by lazy { NextTrackPrewarmer(appContext) }
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private val transitionPreparer by lazy {
        TransitionPreparer(
            urlResolver = urlResolver,
            prewarmer = nextTrackPrewarmer,
            featuresStore = featuresStore,
            repository = repository,
        )
    }
    private val playbackSessionManager by lazy {
        PlaybackSessionManager(
            writer = object : PlaybackQueueWriter {
                override fun replaceQueue(plan: CommittedQueuePlan): Boolean {
                    originalQueueOrder = plan.tracks.map { it.id }
                    val accepted = if (plan.preserveCurrent) {
                        replaceFutureFromAgent(
                            plan.tracks,
                            continuousSourceForPlan(plan),
                            queueVersion = plan.queueVersion,
                            requestId = plan.requestId,
                        )
                    } else {
                        playFromAgent(
                            plan.tracks,
                            continuousSourceForPlan(plan),
                            queueVersion = plan.queueVersion,
                            requestId = plan.requestId,
                        )
                    }
                    // AI 出过的整组都进推荐日志（Source.Pet）：短时间内再要同风格时，
                    // ranker/在线回填把这批沉底，不再出一模一样的歌单。
                    if (accepted) {
                        rememberQueueRecommendations(plan.tracks, RecommendationLog.Source.Pet)
                    }
                    return accepted
                }

                override fun insertNext(plan: CommittedQueuePlan): Boolean {
                    if (plan.tracks.isEmpty()) return false
                    val accepted = queueNextBatch(
                        tracks = plan.tracks,
                        jumpToInserted = plan.jumpToInserted,
                        queueVersion = plan.queueVersion,
                        requestId = plan.requestId,
                    )
                    if (accepted) {
                        rememberQueueRecommendations(plan.tracks, RecommendationLog.Source.Pet)
                    }
                    return accepted
                }
            },
        )
    }

    private fun continuousSourceForPlan(plan: CommittedQueuePlan): ContinuousQueueSource? {
        plan.continuous?.let { return it }
        val manualOrigin = plan.sourceUserText.startsWith("manual_") || plan.sourceUserText == "taste_screen_play"
        return defaultContinuousSource.takeIf {
            manualOrigin && preferredPlaybackMode == PlaybackQueueMode.AiRadio
        }
    }

    private fun rememberContinuationSource(source: ContinuousQueueSource?, mode: PlaybackQueueMode) {
        val snapshot = source?.snapshot()
        lastPlaybackStore.setContinuation(snapshot)
        lastPlaybackStore.setPlaybackMode(mode.name)
        activeRecommendationContextText = snapshot?.userText
        if (snapshot == null) AgentLedgerStore(appContext).clearListeningRequest()
    }

    private fun rememberActiveRecommendationContext(request: AgentQueueRequest) {
        if (request.operation == QueueOperation.InsertNext) return
        val text = request.sourceUserText.trim()
        if (text.isBlank() || isSystemRecommendationContext(text)) return
        activeRecommendationContextText = text.take(240)
    }

    private fun recommendationFeedbackContext(): String? {
        if (BackgroundAgentContinuation.isActive()) {
            return BackgroundAgentContinuation.currentSource()?.snapshot()?.userText
        }
        activeRecommendationContextText?.let { return it }
        val planText = CommittedQueuePlanStore.current()?.sourceUserText?.trim().orEmpty()
        return planText.takeIf { it.isNotBlank() && !isSystemRecommendationContext(it) }
    }

    private fun isSystemRecommendationContext(text: String): Boolean {
        return text.startsWith("manual_") ||
            text == "taste_screen_play" ||
            text == "queue_extend_append" ||
            text == "force_extend_and_play_next" ||
            text == "recover_from_state_queue"
    }

    private val playbackOrchestrator by lazy {
        PlaybackOrchestrator(
            featuresStore = featuresStore,
            sessionManager = playbackSessionManager,
        )
    }
    private var transitionPrepareJob: Job? = null
    private var nextPrewarmJob: Job? = null
    private var nextArtworkPrefetchJob: Job? = null
    private var nextArtworkPrefetchKey: Pair<String, String>? = null
    private var nextArtworkPrefetched = false
    private var nextArtworkRetryAtMs = 0L
    private var prewarmingNextKey: String? = null
    private var prewarmingResolvedKey: String? = null
    /**
     * 整曲完成时同时记住队列侧请求 key 与实际预热 key：交接/拼接保护下一首时重签地址
     * 不回写队列，两者不同；只记实际 key 会让每个位置 tick 都把同一首重新排队。
     */
    private var prewarmedNextKeys: Set<String> = emptySet()
    /** 让路后复用同一首已解析 URL，恢复水位时不反复触发重签。 */
    private var resolvedPrewarmTrackId: String? = null
    private var resolvedPrewarmTrack: NativeTrack? = null
    private val prewarmFailureBackoffUntilMs = HashMap<String, Long>()
    private var nextEarlyPrewarmNetworkCheckAtMs = 0L
    private var autoMixFeatureJob: Job? = null
    private var autoMixFeatureKey: String? = null
    private val autoMixFeatureBackoffUntilMs = HashMap<String, Long>()
    private var queueExtendBackoffUntilMs = 0L
    private var lastQueueExtendHadPending = false
    private var queueExtendFailureCount = 0
    private var queueExtendSkipDiagKey: String? = null
    private var queueExtendSkipDiagAtMs = 0L
    private var nextTickMaintenanceAtMs = 0L
    private var stablePlaybackResetJob: Job? = null
    private var userPausedPlayback = false
    private var resolvingPlayback = false
    private var preferredPlaybackMode: PlaybackQueueMode = PlaybackQueueMode.ShufflePlay
    /**
     * Queue 内容只在 Media3 事件或显式队列操作时变化；位置 tick 只会推进 position。
     * 缓存当前项和下一项，避免每 33ms 对 queue 做 id 扫描。
     */
    private data class QueueLookup(
        val queue: List<NativeTrack>,
        val mediaId: String?,
        val mediaItemIndex: Int,
        val playbackMode: PlaybackQueueMode,
        val stateCurrentIndex: Int,
        val currentIndex: Int,
        val navigationIndex: Int,
        val currentTrack: NativeTrack?,
        val nextTrack: NativeTrack?,
    )

    private var queueLookup: QueueLookup? = null

    private data class LyricQueueRemoval(
        val generation: Int,
        val fromId: String, val fromIndex: Int, val fromMs: Long,
        val toId: String, val toIndex: Int, val toMs: Long,
    )

    private data class ManualTrackSelection(val fromId: String, val targetId: String)

    private var manualTrackSelection: ManualTrackSelection? = null

    private val listener = object : Player.Listener {
        private var pendingAppleHandoffId: String? = null
        private var lastLyricRemoval: LyricQueueRemoval? = null

        override fun onEvents(player: Player, events: Player.Events) {
            if (ListenTogetherHost.isActive) return
            if (events.contains(Player.EVENT_TIMELINE_CHANGED) && PlaybackSessionClock.ownsExternalTimeline) {
                // External tools replace the complete timeline; obsolete foreground phases
                // must not append their old planned remainder into that timeline.
                playGen += 1
                cancelStartupPlayback()
                queueSelectionJob?.cancel()
            }
            // The playback service distinguishes a genuine takeover from a parked player's focus callback.
            syncFrom(player, timelineChanged = events.contains(Player.EVENT_TIMELINE_CHANGED))
            val manual = manualTrackSelection
            // MediaController can mask a seek before the service plays the selected item.
            if (manual != null && player.currentMediaItem?.mediaId == manual.targetId &&
                LocalLyricClock.read(player) >= 0L
            ) {
                manualTrackSelection = null
                ManualTrackChanges.report(manual.fromId, manual.targetId)
            }
            behaviorTracker.onIsPlayingChanged(player, state, player.isPlaying)
            // 搜索、提交队列或解析失败都不算听歌。只消费这一轮点选真正开始播放的首曲。
            val selected = searchSelection
            if (selected?.resolvedId != null && player.isPlaying) {
                searchSelection = null
                if (selected.generation == playGen && player.currentMediaItem?.mediaId == selected.resolvedId) {
                    PipoGraph.recommendationFeedbackLog.onSearchPlayback(selected.track, selected.owner, selected.selectedAtMs)
                }
            }
        }

        override fun onMediaItemTransition(
            mediaItem: androidx.media3.common.MediaItem?,
            reason: Int,
        ) {
            lyricPlaybackDiscontinuitySequence += 1L
            val manual = manualTrackSelection
            if (manual != null && (mediaItem?.mediaId != manual.targetId || reason != Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)) {
                manualTrackSelection = null
            }
            if (ListenTogetherHost.isActive) return
            controller?.let { behaviorTracker.onMediaItemTransition(it, state) }
            DiagnosticsLogStore.record(
                area = "playback",
                event = "media_transition",
                fields = mapOf(
                    "reason" to mediaTransitionReason(reason),
                    "mediaId" to mediaItem?.mediaId,
                    "title" to mediaItem?.mediaMetadata?.title?.toString(),
                ),
            )
            updateUrlRefreshTriedOnTransition(mediaItem?.mediaId, reason)
            // Preparing a paused native item under Apple must not count as a listen.
            pendingAppleHandoffId = mediaItem?.mediaId?.takeIf {
                MixedPlayback.timeline?.current?.musicSource?.providerId == MusicProviders.APPLE &&
                    controller?.playWhenReady == false
            }
            if (pendingAppleHandoffId != null) return
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                if (behaviorTracker.previousReachedCompletionThreshold()) {
                    logEventForPrev(BehaviorType.Completed, completionPctOverride = 1f)
                }
                logEventForCurrent(BehaviorType.PlayStarted)
                maybeExtendQueue(trigger = "media_transition_auto", logSkips = true)
                // 自动 wrap 时新曲已经开始播放；这里只做无打断扩队，不能再走
                // force-next/fallback seek，否则会把同一首已经播出的开头归零重放。
                recordAutoWrapPlaybackPreserved(mediaItem)
            } else {
                // 用户主动切：next/previous 里已经 log 过 Skipped/ManualCut
                logEventForCurrent(BehaviorType.PlayStarted)
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (ListenTogetherHost.isActive) return
            val sameItem = oldPosition.mediaItem?.mediaId == newPosition.mediaItem?.mediaId &&
                oldPosition.mediaItemIndex == newPosition.mediaItemIndex
            val sourceAdjustment = sameItem && (
                reason == Player.DISCONTINUITY_REASON_INTERNAL ||
                    reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
                )
            // 后台补齐队列可能重发上次换曲的 REMOVE。当前曲已经向前播过落点时，
            // 同一批播放里完全相同的旧事件不应再次打断歌词的跟随动画。
            val fromId = oldPosition.mediaItem?.mediaId
            val toId = newPosition.mediaItem?.mediaId
            val removal = if (reason == Player.DISCONTINUITY_REASON_REMOVE &&
                !fromId.isNullOrEmpty() && !toId.isNullOrEmpty() && fromId != toId
            ) {
                LyricQueueRemoval(
                    playGen,
                    fromId, oldPosition.mediaItemIndex, oldPosition.positionMs,
                    toId, newPosition.mediaItemIndex, newPosition.positionMs,
                )
            } else null
            val repeatedRemoval = removal != null && removal == lastLyricRemoval &&
                controller?.let { player ->
                    player.isConnected && player.currentMediaItem?.mediaId == removal.toId &&
                        player.currentMediaItemIndex == removal.toIndex &&
                        player.currentPosition - removal.toMs > 500L
                } == true
            // 真正的 seek、切歌和单曲循环仍立即重锚。数据源的微调由逐帧时钟处理。
            val resetClock = !sourceAdjustment && !repeatedRemoval
            if (resetClock) {
                lastLyricRemoval = removal
                // 控制器先响应拖动，服务稍后执行。交接期间只跟随用户指定的落点。
                lyricSeekUntilMs = if (sameItem && reason == Player.DISCONTINUITY_REASON_SEEK) {
                    SystemClock.elapsedRealtime() + 160L
                } else 0L
                lyricPlaybackDiscontinuitySequence += 1L
            }
            DiagnosticsLogStore.record(
                area = "lyrics",
                event = "position_discontinuity",
                fields = mapOf(
                    "trackId" to newPosition.mediaItem?.mediaId,
                    "reason" to reason, "clockReset" to resetClock, "repeatedRemoval" to repeatedRemoval,
                    "fromMs" to oldPosition.positionMs, "toMs" to newPosition.positionMs,
                ),
            )
        }

        override fun onPlayerError(error: PlaybackException) {
            manualTrackSelection = null
            if (ListenTogetherHost.isActive) return
            handlePlaybackError(error)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST &&
                !ListenTogetherHost.isActive && !startupPlaybackPending
            ) {
                cancelPendingQueueSelection()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (ListenTogetherHost.isActive) return
            if (playbackState == Player.STATE_ENDED) {
                recoverEndedPlaybackState()
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (ListenTogetherHost.isActive) return
            controller?.let { behaviorTracker.onIsPlayingChanged(it, state, isPlaying) }
            if (isPlaying) {
                if (pendingAppleHandoffId != null && pendingAppleHandoffId == controller?.currentMediaItem?.mediaId) {
                    pendingAppleHandoffId = null
                    logEventForCurrent(BehaviorType.PlayStarted)
                }
                userPausedPlayback = false
                recoverySkipCount = 0
                scheduleStablePlaybackReset()
            }
        }
    }

    private fun handlePlaybackError(error: PlaybackException) {
        DiagnosticsLogStore.record(
            area = "playback",
            event = "player_error",
            fields = currentTrackFields() + mapOf(
                "code" to error.errorCodeName,
                "positionMs" to positionMs,
                "durationMs" to state.durationMs,
                "message" to error.message,
            ),
        )
        // 错误恢复的唯一权威是 PipoPlaybackService(后台也活着):URL 重签、瞬时网络
        // 重试、跳坏源、网络恢复续播全在服务端。这里只记日志、不再插手 —— 之前两层
        // 对同一错误各自"重签→replace→seek→prepare→play",一次故障被打断两次,
        // 正是"播放中突然停顿又继续"的放大器;后台时这层又不在,行为还不一致。
    }

    private fun markUrlRefreshReplacement(trackId: String) {
        urlRefreshReplacementTrackId = trackId
    }

    private fun updateUrlRefreshTriedOnTransition(mediaId: String?, reason: Int) {
        val isRefreshReplacement = mediaId != null && mediaId == urlRefreshReplacementTrackId
        if (isRefreshReplacement) {
            urlRefreshReplacementTrackId = null
        }
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
            if (!isRefreshReplacement) {
                urlRefreshTried.clear()
            }
        } else {
            mediaId?.let { urlRefreshTried.remove(it) }
        }
    }

    private fun refreshTrackUrlAndResume(
        initialPlayer: Player,
        track: NativeTrack,
        reason: String,
        force: Boolean = false,
        resumePositionMs: Long? = null,
        resumeAsCurrent: Boolean = false,
    ) {
        val player = controller ?: initialPlayer
        if (refreshingUrlForTrack == track.id) return
        if (protectsForUrlRefresh(track.id)) return
        val endedRecovery = reason == "ended-recovery"
        val recoveryMediaId = player.currentMediaItem?.mediaId
        val recoveryQueueVersion = PlaybackSessionClock.currentQueueVersion()

        // 已经在这首上重签过一次还失败 —— 这首确实坏了（区域受限 / 真下架 / 重签 URL 也是死的）。
        // 死链一次就能确认，不需要"先重试 N 次再放弃"。
        if (!force && track.id in urlRefreshTried) {
            DiagnosticsLogStore.record(
                area = "playback",
                event = "url_refresh_failed_skip",
                fields = trackFields(track) + mapOf("reason" to reason),
            )
            skipToNextOrStop(player)
            return
        }
        if (!track.canResolveAudio) {
            skipToNextOrStop(player)
            return
        }

        if (force) {
            urlRefreshTried.remove(track.id)
        }
        urlRefreshTried.add(track.id)
        refreshingUrlForTrack = track.id
        DiagnosticsLogStore.record(
            area = "playback",
            event = "url_refresh_start",
            fields = trackFields(track) + mapOf(
                "reason" to reason,
                "force" to force,
            ),
        )
        // 错误时 player 在 IDLE，currentPosition 可能已重置。positionMs 由 syncFrom
        // 持续更新，是更可靠的"上一刻播到哪儿"。
        val resumePosMs = resumePositionMs
            ?: maxOf(player.currentPosition, positionMs).coerceAtLeast(0L)
        val targetTrackId = track.id
        setResolvingPlayback(true)
        viewModelScope.launchWithAgentStorageLease {
            try {
                val fresh = fetchPlayable(track)
                val livePlayer = controller ?: run {
                    urlRefreshTried.remove(targetTrackId)
                    return@launchWithAgentStorageLease
                }
                if (protectsForUrlRefresh(targetTrackId) ||
                    (endedRecovery &&
                        (CrossfadeController.ownsTransition ||
                            !livePlayer.playWhenReady || livePlayer.playbackState != Player.STATE_ENDED ||
                            livePlayer.currentMediaItem?.mediaId != recoveryMediaId ||
                            !PlaybackSessionClock.isCurrent(recoveryQueueVersion) || userPausedPlayback))
                ) return@launchWithAgentStorageLease
                if (fresh == null) {
                    DiagnosticsLogStore.record(
                        area = "playback",
                        event = "url_refresh_empty",
                        fields = trackFields(track) + mapOf("reason" to reason),
                    )
                    controller?.let(::skipToNextOrStop)
                    return@launchWithAgentStorageLease
                }
                DiagnosticsLogStore.record(
                    area = "playback",
                    event = "url_refresh_success",
                    fields = trackFields(track) + mapOf("reason" to reason),
                )
                val updated = track.withPlayable(fresh)
                val newQueue = state.queue.toMutableList().apply {
                    val stateIdx = indexOfFirst { it.id == targetTrackId }
                    if (stateIdx >= 0) set(stateIdx, updated)
                }
                state = state.copy(queue = newQueue)
                // 重签期间用户可能切歌或换歌单。用 mediaId 找位置，而不是相信旧 index。
                val updatedIdx = livePlayer.indexOfMediaId(targetTrackId)
                if (updatedIdx == null) {
                    // 手动恢复 / service 重建时，player 里可能已经没有 media items，
                    // 但 ViewModel 还保留着最后队列。此时直接重建播放器，避免 play 按钮 no-op。
                    if (force) {
                        val liveCurrentPosMs = if (livePlayer.currentMediaItem?.mediaId == targetTrackId) {
                            livePlayer.currentPosition.coerceAtLeast(0L)
                        } else {
                            0L
                        }
                        val startPosition = maxOf(resumePosMs, liveCurrentPosMs)
                        markUrlRefreshReplacement(targetTrackId)
                        livePlayer.setMediaItems(listOf(toMediaItem(updated)), 0, startPosition)
                        applyPlaybackMode(livePlayer)
                        livePlayer.prepare()
                        userPausedPlayback = false
                        livePlayer.play()
                    }
                    return@launchWithAgentStorageLease
                }
                val updatedQueueIndex = state.queue.indexOfFirst { it.id == targetTrackId }
                // replace 可能暂时把播放器的位置归零；必须在改音源之前保存当前听到的位置。
                val replacingCurrent = livePlayer.currentMediaItemIndex == updatedIdx
                // 拼接条目：控制器报告的是源时间，换回原始条目后要按原条目坐标续播。
                val itemBeforeReplacement = livePlayer.getMediaItemAt(updatedIdx)
                val splice = SpliceRuntime.coordinator
                fun toReplacementPosition(positionMs: Long): Long =
                    splice?.originalItemPositionFromSource(itemBeforeReplacement, positionMs) ?: positionMs
                val positionBeforeReplacement = if (replacingCurrent) {
                    toReplacementPosition(livePlayer.currentPosition.coerceAtLeast(0L))
                } else {
                    0L
                }
                val convertedResumePosMs = toReplacementPosition(resumePosMs)
                val replacement = if (replacingCurrent) {
                    (splice?.replacementBase(itemBeforeReplacement) ?: itemBeforeReplacement).buildUpon()
                        .setUri(fresh.url)
                        .setCustomCacheKey(fresh.cacheKey)
                        .build()
                } else if (updatedQueueIndex >= 0) {
                    toMediaItem(updated, state.queue, updatedQueueIndex)
                } else {
                    toMediaItem(updated)
                }
                markUrlRefreshReplacement(targetTrackId)
                livePlayer.replaceMediaItem(
                    updatedIdx,
                    replacement,
                )
                // 只有 player 还停在被重签的这首上(没自动跳走)才接续播放;
                // 已经在播下一首时不去打断 —— replaceMediaItem 已把 URL 更新,
                // 下次 wraparound / 用户手动回来时直接是新 URL。
                if (resumeAsCurrent || livePlayer.currentMediaItemIndex == updatedIdx) {
                    val liveCurrentPosMs = if (livePlayer.currentMediaItemIndex == updatedIdx) {
                        livePlayer.currentPosition.coerceAtLeast(0L)
                    } else {
                        0L
                    }
                    val latestResumePosMs = maxOf(convertedResumePosMs, positionBeforeReplacement, liveCurrentPosMs)
                    livePlayer.seekTo(updatedIdx, latestResumePosMs)
                    livePlayer.prepare()
                    userPausedPlayback = false
                    livePlayer.play()
                }
            } finally {
                refreshingUrlForTrack = null
                setResolvingPlayback(false)
            }
        }
    }

    /**
     * 换签/恢复前的保护判断：实时交接期间不动；拼接提交只是“下一首被换成本地条目、当前曲结束点缩短”，
     * 恢复当前曲时先撤销提交再继续（以前直接放弃，播放键成了空操作）。
     */
    private fun protectsForUrlRefresh(mediaId: String): Boolean {
        if (CrossfadeController.protectsRealtimeTransition(mediaId)) return true
        return SpliceRuntime.coordinator?.releaseForRecovery(mediaId) == true
    }

    private fun recoverEndedPlaybackState() {
        // The physical queue may end just before Apple. Only the mixed owner may advance it.
        if (MixedPlayback.active) return
        val player = controller ?: return
        if (BackgroundAgentContinuation.isActive()) return
        // 下一首可能已由辅助播放器播出了头段，ENDED 的唯一接管者此时是 Service。
        if (CrossfadeController.ownsTransition || player.playbackState != Player.STATE_ENDED) return
        if (state.queue.isEmpty() || userPausedPlayback || !player.playWhenReady) return
        if (state.playbackMode == PlaybackQueueMode.OrderOnce) return
        DiagnosticsLogStore.record(
            area = "playback",
            event = "ended_recovery",
            fields = currentTrackFields(),
        )
        applyPlaybackMode(player)
        if (player.mediaItemCount <= 1 && recoverFromStateQueue(player, offset = 1)) return
        if (player.mediaItemCount == 0) {
            recoverForManualPlay(player)
            return
        }
        val targetIdx = if (player.mediaItemCount > 1) {
            val currentIdx = player.currentMediaItemIndex.coerceIn(0, player.mediaItemCount - 1)
            if (currentIdx + 1 < player.mediaItemCount) currentIdx + 1 else 0
        } else 0
        val track = state.queue.firstOrNull { it.id == player.getMediaItemAt(targetIdx).mediaId }
            ?: state.queue.getOrNull(targetIdx)
        if (track?.canResolveAudio == true) {
            refreshTrackUrlAndResume(
                initialPlayer = player,
                track = track,
                reason = "ended-recovery",
                force = true,
                resumePositionMs = 0L,
            )
        } else {
            player.seekTo(targetIdx, 0L)
            player.prepare()
            userPausedPlayback = false
            player.play()
        }
    }

    private fun currentTrackFor(player: Player): NativeTrack? {
        val item = player.currentMediaItem
            ?: return state.queue.getOrNull(state.currentIndex)
        return state.queue.getOrNull(player.currentMediaItemIndex)?.takeIf { it.id == item.mediaId }
            ?: state.queue.firstOrNull { it.id == item.mediaId }
            ?: trackFromMediaItem(item)
    }

    private fun manualResumeTrackFor(player: Player): NativeTrack? {
        val stateTrack = state.currentTrackId
            ?.let { id -> state.queue.firstOrNull { it.id == id } }
            ?: state.queue.getOrNull(state.currentIndex)
        val playerTrack = currentTrackFor(player)
        val playerMediaId = player.currentMediaItem?.mediaId
        return if (stateTrack != null && stateTrack.id != playerMediaId) {
            stateTrack
        } else {
            playerTrack ?: stateTrack
        }
    }

    private fun currentQueueIndexFor(player: Player, queue: List<NativeTrack> = state.queue): Int {
        return queueLookupFor(player, queue).currentIndex
    }

    private fun queueLookupFor(player: Player, queue: List<NativeTrack> = state.queue): QueueLookup {
        val mediaId = player.currentMediaItem?.mediaId
        val mediaItemIndex = player.currentMediaItemIndex
        val playbackMode = state.playbackMode
        val stateCurrentIndex = state.currentIndex
        queueLookup?.takeIf { cached ->
            cached.queue === queue &&
                cached.mediaId == mediaId &&
                cached.mediaItemIndex == mediaItemIndex &&
                cached.playbackMode == playbackMode &&
                cached.stateCurrentIndex == stateCurrentIndex
        }?.let { return it }

        val mappedIndex = when {
            mediaId == null -> -1
            queue.getOrNull(mediaItemIndex)?.id == mediaId -> mediaItemIndex
            else -> queue.indexOfFirst { it.id == mediaId }
        }
        val currentIndex = when {
            mappedIndex >= 0 -> mappedIndex
            mediaId != null -> -1
            queue.isEmpty() -> 0
            else -> stateCurrentIndex.coerceIn(0, queue.lastIndex)
        }
        val currentTrack = queue.getOrNull(currentIndex)
        val nextBaseIndex = if (queue.isEmpty()) {
            0
        } else if (mappedIndex >= 0) {
            mappedIndex
        } else {
            stateCurrentIndex.coerceIn(0, queue.lastIndex)
        }
        val nextIndex = if (currentIndex >= 0) offsetTargetIndex(nextBaseIndex, queue.size, offset = 1) else null
        val resolved = QueueLookup(
            queue = queue,
            mediaId = mediaId,
            mediaItemIndex = mediaItemIndex,
            playbackMode = playbackMode,
            stateCurrentIndex = stateCurrentIndex,
            currentIndex = currentIndex,
            navigationIndex = nextBaseIndex,
            currentTrack = currentTrack,
            nextTrack = nextIndex?.takeIf { it != nextBaseIndex }?.let(queue::getOrNull),
        )
        queueLookup = resolved
        return resolved
    }

    private fun Player.indexOfMediaId(mediaId: String): Int? {
        return (0 until mediaItemCount).firstOrNull { i -> getMediaItemAt(i).mediaId == mediaId }
    }

    private fun skipToNextOrStop(p: Player) {
        if (DjMode.current()?.stationId != null) {
            p.pause()
            return
        }
        if (recoverySkipCount >= MAX_RECOVERY_SKIPS) {
            DiagnosticsLogStore.record(
                area = "playback",
                event = "recovery_skips_exhausted",
                fields = currentTrackFields() + mapOf("count" to recoverySkipCount),
            )
            p.pause()
            return
        }
        if (p.mediaItemCount <= 1 && recoverFromStateQueue(p, offset = 1)) {
            recoverySkipCount += 1
            return
        }
        if (p.mediaItemCount > 1) {
            val currentIdx = p.currentMediaItemIndex.coerceIn(0, p.mediaItemCount - 1)
            val nextIdx = offsetTargetIndex(currentIdx, p.mediaItemCount, offset = 1) ?: run {
                p.pause()
                syncFrom(p)
                return
            }
            recoverySkipCount += 1
            applyPlaybackMode(p)
            p.seekTo(nextIdx, 0L)
            p.prepare()
            p.play()
            return
        }
        // 队列只剩这一首时不能 seek 到下一首。停下来等用户按播放；manualPlayRecovery
        // 会清掉本曲的自动恢复标记并重新签 URL，避免只能重启 app 才能再播。
        p.pause()
    }

    private fun scheduleStablePlaybackReset() {
        val player = controller ?: return
        val trackId = currentTrackFor(player)?.id ?: return
        stablePlaybackResetJob?.cancel()
        stablePlaybackResetJob = viewModelScope.launch {
            delay(STABLE_PLAYBACK_RESET_MS)
            val live = controller ?: return@launch
            if (live.isPlaying && currentTrackFor(live)?.id == trackId) {
                urlRefreshTried.remove(trackId)
            }
        }
    }

    private fun safeResumePosition(positionMs: Long, durationMs: Long): Long {
        if (durationMs <= 0L) return positionMs.coerceAtLeast(0L)
        val safe = positionMs.coerceIn(0L, durationMs)
        return if (safe >= durationMs - END_POSITION_TOLERANCE_MS) 0L else safe
    }

    private fun currentCompletionPct(): Float =
        controller?.let(behaviorTracker::currentCompletionPct) ?: 0f

    private fun logEventForCurrent(type: BehaviorType, completionPctOverride: Float? = null) {
        val player = controller ?: return
        behaviorTracker.logCurrent(player, state, type, completionPctOverride)
    }

    private fun logEventForPrev(type: BehaviorType, completionPctOverride: Float? = null) {
        behaviorTracker.logPrevious(type, completionPctOverride)
    }

    private fun deferAgentPlayback(request: PendingAgentPlayback, reason: String) {
        pendingAgentPlayback.addLast(request)
        DiagnosticsLogStore.record(
            area = "queue",
            event = "agent_play_deferred",
            fields = mapOf(
                "reason" to reason,
                "type" to when (request) {
                    is PendingAgentPlayback.Replace -> "replace"
                },
                "count" to when (request) {
                    is PendingAgentPlayback.Replace -> request.initialBatch.size
                },
            ),
        )
    }

    private fun markAgentPlaybackStartFailed(requestId: String, queueVersion: Long, error: String) {
        if (requestId.isBlank()) return
        AgentLedgerStore.markPlaybackStart(
            context = appContext,
            requestId = requestId,
            queueVersion = queueVersion,
            actuallyStarted = false,
            error = error,
        )
        DiagnosticsLogStore.record(
            area = "ai_agent",
            event = "playback_start_proof",
            fields = mapOf(
                "requestId" to requestId,
                "queueVersion" to queueVersion,
                "actuallyStarted" to false,
                "error" to error,
            ),
        )
    }

    private fun drainPendingAgentPlayback(reason: String) {
        if (controller == null) return
        val request = pendingAgentPlayback.removeFirstOrNull() ?: return
        DiagnosticsLogStore.record(
            area = "queue",
            event = "agent_play_deferred_flush",
            fields = mapOf(
                "reason" to reason,
                "type" to when (request) {
                    is PendingAgentPlayback.Replace -> "replace"
                },
            ),
        )
        when (request) {
            is PendingAgentPlayback.Replace -> playFromAgent(request.initialBatch, request.source, request.queueVersion, request.requestId)
        }
        if (pendingAgentPlayback.isNotEmpty()) drainPendingAgentPlayback(reason)
    }

    // Both engines share MixedPlayback. Only the currently playing Apple item uses this projection.
    private val apple = if (BuildConfig.THREE_CHANNELS) ApplePlaybackPresentation(appContext, viewModelScope, repository) {
        playGen++
        cancelStartupPlayback()
        cancelPendingQueueSelection()
        pendingControllerAction = null
        pendingAgentPlayback.clear()
        searchSelection = null
        if (controller?.playWhenReady == true) controller?.pause()
    } else null

    private val activeApple get() = apple?.takeIf { projection ->
        val frame = MixedPlayback.timeline
        frame != null && frame.current.musicSource?.providerId == MusicProviders.APPLE &&
            projection.state?.currentTrackId == frame.current.id && !ListenTogetherHost.isActive
    }
    val displayedState: PlayerUiState
        get() {
            val frame = MixedPlayback.timeline
            val visible = activeApple?.state ?: state
            if (frame == null || ListenTogetherHost.isActive) return visible
            // The previous player's last item can outlive its transport. Never splice it into the live shelf.
            val current = frame.current
            if (current.id != visible.currentTrackId || frame.appleUnavailable && activeApple == null) {
                return PlayerUiState(
                    queue = frame.tracks, currentIndex = frame.index, playbackMode = frame.mode,
                    currentTrackId = current.id, title = current.title, artist = current.artist, album = current.album,
                    artworkUrl = current.artworkUrl, durationMs = current.durationMs, isReady = true,
                    isAppleMusic = current.musicSource?.providerId == MusicProviders.APPLE,
                    isLoading = !frame.appleUnavailable || MixedPlayback.switching,
                )
            }
            return visible.copy(queue = frame.tracks, currentIndex = frame.index, playbackMode = frame.mode,
                isLoading = visible.isLoading || MixedPlayback.switching,
                sourceProviderId = visible.sourceProviderId ?: current.musicSource?.providerId)
        }
    private val awaitingMixedTrack get() = !ListenTogetherHost.isActive && MixedPlayback.timeline?.let {
        it.current.id != (activeApple?.state ?: state).currentTrackId
    } == true
    private val parkedPosition get() = MixedPlayback.timeline?.takeIf {
        it.appleUnavailable && !ListenTogetherHost.isActive
    }?.parkedPositionMs
    val displayedPositionMs: Long get() = parkedPosition ?: if (awaitingMixedTrack) 0L else activeApple?.positionMs ?: positionMs
    internal val displayedSpeed: Float get() = activeApple?.speed ?: lyricPlaybackSpeed
    internal val displayedDiscontinuity: Long get() = activeApple?.discontinuity ?: lyricPlaybackDiscontinuitySequence
    internal fun displayedTime(): Long = parkedPosition ?: if (awaitingMixedTrack) 0L else activeApple?.currentPosition() ?: currentPlaybackPositionMs()

    fun playMixedQueue(
        tracks: List<NativeTrack>, source: ContinuousQueueSource?, fromSearch: Boolean,
        onReady: () -> Unit, onFailure: (String) -> Unit, onSettled: () -> Unit,
    ) {
        val bridge = apple ?: return onFailure("无法播放，请稍后重试")
        val search = if (fromSearch && tracks.size == 1) SearchSelection(
            manualRequestId("mixed-search"), tracks.first(), PipoGraph.recommendationFeedbackLog.currentAccountKey(),
            System.currentTimeMillis(),
        ) else null
        val seed = if (search != null) MixedPlayback.nativeTimeline(state.queue, state.currentIndex, state.playbackMode.name)
            else null
        bridge.play(tracks, source, preferSettings = search == null, nativeTimeline = seed, onReady = {
            val selected = MixedPlayback.timeline?.current
            if (search != null && selected != null) {
                if (selected.musicSource?.providerId == MusicProviders.APPLE ||
                    (controller?.isPlaying == true && controller?.currentMediaItem?.mediaId == selected.id)) {
                    PipoGraph.recommendationFeedbackLog.onSearchPlayback(search.track, search.owner, search.selectedAtMs)
                } else searchSelection = search.copy(resolvedId = selected.id, generation = playGen)
            }
            onReady()
        }, onFailure = onFailure, onSettled = onSettled)
    }

    suspend fun queueNextSelection(track: NativeTrack): Boolean {
        if (ListenTogetherHost.isActive) return track.musicSource?.providerId != MusicProviders.APPLE && queueNext(track)
        if (!MixedPlayback.active && track.musicSource?.providerId != MusicProviders.APPLE &&
            (!MixedPlayback.eligible(state.queue) || !MixedPlayback.eligible(listOf(track)))) return queueNext(track)
        val selection = PlaybackSessionClock.currentSelectionRevision()
        return try {
            if (!MixedPlayback.active && !MixedPlayback.adoptNative(
                    appContext, state.queue, state.currentIndex, state.playbackMode.name, selection,
                )) return false
            MixedPlayback.command("insert", org.json.JSONObject(), listOf(track), selection)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    init {
        viewModelScope.launch {
            ListenTogetherHost.roomPlayback.collect { room ->
                if (room != null) {
                    if (MixedPlayback.active) apple?.releaseToLocal()
                    syncRoomPresentation(room)
                } else {
                    localPresentation?.let { (previous, previousPosition) ->
                        localPresentation = null
                        presentedRoomEpoch = null
                        loadedLyricsFor = null
                        state = previous
                        positionMs = previousPosition
                        controller?.let { syncFrom(it) }
                    }
                }
            }
        }
        PlayerPresentationState.attach(this) {
            val shown = displayedState
            val request = currentLyricsRequest?.takeIf { it.trackId == shown.currentTrackId }
            val observedPositionMs = displayedTime()
            org.json.JSONObject().put("media_id", shown.currentTrackId)
                .put("title", shown.title).put("artist", shown.artist).put("album", shown.album)
                .put("has_artwork_uri", !shown.artworkUrl.isNullOrBlank())
                .put("lyrics_status", when {
                    shown.isLyricsLoading -> "loading"
                    shown.lyrics.isNotEmpty() -> "loaded"
                    request?.result?.isFailure == true -> "load_failed"
                    request?.result != null || shown.isAppleMusic -> "no_lyrics_returned"
                    else -> "not_requested"
                })
                .put("lyrics_line_count", shown.lyrics.size)
                .put("current_lyric", shown.lyrics.lastOrNull {
                    observedPositionMs >= it.startMs && observedPositionMs - it.startMs < it.durationMs
                }?.text?.take(160) ?: org.json.JSONObject.NULL)
                .put("mixtape_mapping_status", request?.studioRecord?.presentation?.status ?: org.json.JSONObject.NULL)
        }
        viewModelScope.launch {
            PipoGraph.studioMixtapes.metadataUpdates.collect { resultId ->
                if (app.pipo.nativeapp.data.studio.StudioPlaybackSlice.resultId(nextLyricsRequest?.trackId) == resultId) {
                    nextLyricsRequest?.deferred?.cancel()
                    nextLyricsRequest = null
                }
                val player = controller
                if (player != null && app.pipo.nativeapp.data.studio.StudioPlaybackSlice.resultId(player.currentMediaItem?.mediaId) == resultId) {
                    loadedLyricsFor = null
                    syncFrom(player) // Reload display data only; keep the audio, position and queue.
                }
            }
        }
        lastAgentContinuousSource = BackgroundAgentContinuation.currentSource()
            ?: lastPlaybackStore.restoreContinuation(repository, state.queue.getOrNull(state.currentIndex), state.queue)
        if (lastAgentContinuousSource != null) {
            val restoredMode = BackgroundAgentContinuation.playbackMode() ?: state.playbackMode
            state = state.copy(playbackMode = restoredMode)
            continuousSource = continuousSourceForMode(restoredMode, lastAgentContinuousSource)
            activeRecommendationContextText = lastPlaybackStore.continuationSnapshot()?.userText
        }
        viewModelScope.launch {
            AppForeground.isForeground.collect { foreground ->
                if (!foreground) handoffHomeContinuationIfNeeded()
            }
        }
        viewModelScope.launch {
            // AI 队列临时启用的续播模式不能被音质、画像等其它设置更新覆盖。
            var firstSettings = true
            repository.settings
                .map { playbackModeFromSettings(it.playbackMode) }
                .distinctUntilChanged()
                .collect { mode ->
                    preferredPlaybackMode = mode
                    val preserveRestoredMode = firstSettings &&
                        (savedSnapshot?.mixed != null || lastAgentContinuousSource != null || BackgroundAgentContinuation.isActive() ||
                            RestoredPlaybackQueue.savedMode() != null)
                    firstSettings = false
                    if (!MixedPlayback.active && !preserveRestoredMode && state.playbackMode != mode) {
                        applyPlaybackModePreference(mode, persist = false)
                    }
                }
        }
        controllerFuture.addListener(
            {
                runCatching {
                    val player = controllerFuture.get()
                    controller = player
                    lyricPlaybackDiscontinuitySequence += 1L
                    player.addListener(listener)
                    if (ListenTogetherHost.isActive) {
                        ListenTogetherHost.roomPlayback.value?.let(::syncRoomPresentation)
                        return@runCatching
                    }
                    if (MixedPlayback.active) {
                        if (activeApple != null && player.playWhenReady) player.pause()
                        syncFrom(player)
                        return@runCatching
                    }
                    val pendingAction = pendingControllerAction
                    pendingControllerAction = null
                    if (pendingAction != null) {
                        pendingAgentPlayback.clear()
                        if (player.mediaItemCount > 0) {
                            state = state.copy(queue = queueMatchingPlayerTimeline(player, state.queue))
                            syncFrom(player)
                        }
                        pendingAction()
                    } else if (pendingAgentPlayback.isNotEmpty()) {
                        drainPendingAgentPlayback("controller_ready")
                    } else if (player.mediaItemCount == 0) {
                        startStartupPlayback(player, savedSnapshot)
                    } else {
                        // Service 可在界面离开期间换队列或续歌，重连必须先读取实际时间线。
                        state = state.copy(queue = queueMatchingPlayerTimeline(player, state.queue))
                        syncFrom(player)
                    }
                    behaviorTracker.onIsPlayingChanged(player, state, player.isPlaying)
                }.onFailure { error ->
                    DiagnosticsLogStore.record(
                        area = "playback",
                        event = "controller_connect_failed",
                        fields = mapOf(
                            "error" to (error.message ?: error::class.java.simpleName),
                        ),
                    )
                }
            },
            ContextCompat.getMainExecutor(appContext),
        )
    }

    private fun cancelStartupPlayback() {
        startupPlaybackSequence += 1L
        startupPlaybackJob?.cancel()
        startupPlaybackJob = null
        startupPlaybackPending = false
        startupPlayRequested = false
    }

    /** 先恢复持久曲目身份；后续分批插入其前后歌曲，不移动当前曲或沿用失效曲的进度。 */
    private fun startStartupPlayback(
        player: Player,
        snapshot: LastPlaybackStore.Snapshot?,
        playRequested: Boolean = false,
        allowNextFallback: Boolean = true,
    ) {
        cancelStartupPlayback()
        val sequence = startupPlaybackSequence
        val generation = playGen
        val replacingTimeline = playRequested && player.mediaItemCount > 0
        startupPlaybackPending = true
        startupPlayRequested = playRequested
        fun isCurrent() = sequence == startupPlaybackSequence && generation == playGen && controller === player
        startupPlaybackJob = viewModelScope.launchWithAgentStorageLease {
            try {
                val snap = snapshot ?: run {
                    repository.refreshAccount()
                    repository.refreshPlaylists()
                    val playlistId = repository.playlists.first().firstOrNull()?.id
                        ?: return@launchWithAgentStorageLease
                    val tracks = repository.tracksForPlaylist(playlistId)
                    LastPlaybackStore.Snapshot(tracks, 0, 0L)
                }
                if (!isCurrent() || (!replacingTimeline && player.mediaItemCount > 0) || snap.queue.isEmpty()) return@launchWithAgentStorageLease
                if (snap.mixed != null && MixedPlayback.eligible(snap.queue) && !replacingTimeline) {
                    val restored = MixedPlayback.restore(appContext, snap, PlaybackSessionClock.currentSelectionRevision(),
                        playRequested = { startupPlayRequested }, valid = ::isCurrent)
                    if (!restored && isCurrent() && !MixedPlayback.active) {
                        // Never discard Apple rows just because the current URL could not be resolved.
                        state = state.copy(isReady = true, isLoading = false)
                    }
                    return@launchWithAgentStorageLease
                }
                val targetIndex = snap.queue.indexOfFirst { it.id == snap.currentTrackId }
                    .takeIf { it >= 0 } ?: snap.currentIndex.coerceIn(0, snap.queue.lastIndex)
                val failedIds = HashSet<String>()
                var resolvedTarget: NativeTrack? = null
                for (index in targetIndex..snap.queue.lastIndex) {
                    val track = snap.queue[index]
                    if (snapshot != null && state.queue.none { it.id == track.id }) continue
                    val resolved = resolveSinglePlayable(track)?.takeIf { it.streamUrl.isNotBlank() }
                    if (!isCurrent() || (!replacingTimeline && player.mediaItemCount > 0)) return@launchWithAgentStorageLease
                    if (snapshot != null && state.queue.none { it.id == track.id }) continue
                    if (resolved != null) {
                        resolvedTarget = resolved
                        break
                    }
                    failedIds.add(track.id)
                    if (!allowNextFallback) break
                }
                // 队尾已无可播项时保持暂停，不能绕回前面的歌并套上旧进度。
                val target = resolvedTarget ?: run {
                    if (startupPlayRequested) {
                        android.widget.Toast.makeText(appContext, "这首歌暂时无法播放，请稍后重试", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    return@launchWithAgentStorageLease
                }
                val plannedQueue = (if (snapshot != null) state.queue else snap.queue).mapNotNull { track ->
                    if (track.id in failedIds) null else if (track.id == target.id) target else track
                }
                val currentIndex = plannedQueue.indexOfFirst { it.id == target.id }
                val resumePosition = if (target.id == snap.currentTrackId) {
                    safeResumePosition(snap.positionMs, target.durationMs)
                } else 0L
                state = state.copy(
                    queue = plannedQueue,
                    currentIndex = currentIndex,
                    currentTrackId = target.id,
                    sourceProviderId = target.musicSource?.providerId,
                    playbackMode = if (lastAgentContinuousSource != null) state.playbackMode else preferredPlaybackMode,
                )
                positionMs = resumePosition
                userPausedPlayback = !startupPlayRequested
                player.pause()
                player.setMediaItems(listOf(toMediaItem(target, plannedQueue, currentIndex)), 0, resumePosition)
                applyPlaybackMode(player)
                player.prepare()
                if (startupPlayRequested) {
                    userPausedPlayback = false
                    player.play()
                }
                syncFrom(player)
                // 先补接下来要听的，再补前面的；插入按完整计划定位，顺序始终不变。
                val remaining = plannedQueue.drop(currentIndex + 1) + plannedQueue.take(currentIndex)
                for (chunk in appendResolveChunks(remaining)) {
                    if (!isCurrent()) return@launchWithAgentStorageLease
                    val resolved = resolvePlayableQueue(chunk).filter { it.streamUrl.isNotBlank() }
                    if (!isCurrent()) return@launchWithAgentStorageLease
                    appendResolvedQueueTracks(player, resolved)
                }
                if (!isCurrent()) return@launchWithAgentStorageLease
                val loadedQueue = queueMatchingPlayerTimeline(player, state.queue)
                state = state.copy(queue = loadedQueue, currentIndex = currentQueueIndexFor(player, loadedQueue))
                syncFrom(player)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isCurrent()) {
                    DiagnosticsLogStore.record("playback", "startup_restore_failed", mapOf("error" to error.message))
                    if (startupPlayRequested) {
                        android.widget.Toast.makeText(appContext, "这首歌暂时无法播放，请稍后重试", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                if (sequence == startupPlaybackSequence) {
                    startupPlaybackPending = false
                    startupPlayRequested = false
                }
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun toggle() {
        if (ListenTogetherHost.toggle()) return
        if (MixedPlayback.timeline?.appleUnavailable == true) return MixedPlayback.resumeParked()
        activeApple?.let { it.toggle(); return }
        val player = controller ?: run {
            if (pendingControllerAction == null && pendingAgentPlayback.isEmpty()) {
                pendingControllerAction = { toggle() }
            }
            return
        }
        if (startupPlaybackPending) {
            if (player.mediaItemCount == 0) {
                startupPlayRequested = !startupPlayRequested
            } else {
                startupPlayRequested = !player.playWhenReady
                userPausedPlayback = !startupPlayRequested
                if (startupPlayRequested) {
                    ensurePlayerLive(player)
                    player.play()
                } else player.pause()
                syncFrom(player)
            }
            if (!startupPlayRequested) {
                queueSelectionGeneration += 1L
                queueSelectionJob?.cancel()
                queueSelectionJob = null
                setResolvingPlayback(false)
            }
            return
        }
        if (player.mediaItemCount == 0) {
            if (resolvingPlayback) return
            val snapshot = state.queue.takeIf { it.isNotEmpty() }?.let {
                savedSnapshot?.takeIf { snap -> snap.mixed != null && snap.queue === it &&
                    snap.currentIndex == state.currentIndex }?.copy(positionMs = positionMs)
                    ?: LastPlaybackStore.Snapshot(it, state.currentIndex, positionMs)
            }
            if (snapshot != null || !state.isReady) {
                startStartupPlayback(player, snapshot, playRequested = true)
            }
            return
        }
        val shouldPause = player.isPlaying || (player.playWhenReady &&
            player.playbackState == Player.STATE_BUFFERING && player.playerError == null)
        DiagnosticsLogStore.record(
            area = "playback",
            event = if (shouldPause) "pause_tap" else "play_tap",
            fields = currentTrackFields() + mapOf("positionMs" to positionMs),
        )
        if (shouldPause) {
            userPausedPlayback = true
            cancelPendingQueueSelection()
            player.pause()
        } else {
            // STATE_IDLE/ENDED/error 时直接 play() 经常只会拿同一条死 URL 再失败。
            // 手动按播放代表用户明确想恢复：清掉本曲自动恢复标记并重新签 URL。
            if (!recoverForManualPlay(player)) {
                ensurePlayerLive(player)
                player.play()
            }
        }
        syncFrom(player)
    }

    private fun recoverForManualPlay(player: Player): Boolean {
        val track = manualResumeTrackFor(player) ?: return false
        val playerMediaId = player.currentMediaItem?.mediaId
        val targetMismatch = playerMediaId != null && playerMediaId != track.id
        val needsFreshUrl = targetMismatch ||
            player.playbackState == Player.STATE_IDLE ||
            player.playbackState == Player.STATE_ENDED ||
            player.playerError != null ||
            track.streamUrl.isBlank()
        if (!needsFreshUrl) return false
        val ne = track.neteaseId ?: return false
        if (targetMismatch) {
            DiagnosticsLogStore.record(
                area = "playback",
                event = "manual_resume_realign",
                fields = trackFields(track) + mapOf(
                    "playerMediaId" to playerMediaId,
                    "stateTrackId" to state.currentTrackId,
                    "queueIndex" to state.currentIndex,
                ),
            )
        }
        recoverySkipCount = 0
        urlRefreshTried.remove(track.id)
        val resumeTrack = track.copy(neteaseId = ne)
        val durationMs = if (targetMismatch) {
            track.durationMs.takeIf { it > 0 } ?: state.durationMs
        } else {
            player.duration.takeIf { it > 0 } ?: state.durationMs
        }
        val positionMs = if (targetMismatch) {
            positionMs.coerceAtLeast(0L)
        } else {
            maxOf(player.currentPosition, positionMs)
        }
        val atEnd = durationMs > 0L && positionMs >= durationMs - END_POSITION_TOLERANCE_MS
        refreshTrackUrlAndResume(
            initialPlayer = player,
            track = resumeTrack,
            reason = "manual-play",
            force = true,
            resumePositionMs = when {
                atEnd || player.playbackState == Player.STATE_ENDED -> 0L
                targetMismatch -> positionMs
                else -> null
            },
            resumeAsCurrent = targetMismatch,
        )
        return true
    }

    /**
     * 装入 AI 选好的播放队列。镜像 src/lib/player-state.tsx playNetease(t, queue, { continuous }) 的语义。
     *   - 整 batch 装为新队列，从第 0 首播
     *   - 把 AI 给的续杯 source 装上，队尾接近时自动从 reservoir / refill 取下一批
     */
    /**
     * 插一首到当前队列下一首位置 + 立刻跳过去播。
     * 当前歌的进度被丢掉（用户的"插队"心智 = 立刻听 X，听完回到原本的下一首）。
     * 不切歌单、不替换队列；REPEAT_MODE_ALL 保留。
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun applyAgentQueueRequest(request: AgentQueueRequest): QueueCommitResult {
        if (ListenTogetherHost.isActive) return QueueCommitResult.Rejected(
            request, "room_uses_server_queue", listOf("请在一起听的房间队列中操作。"),
        )
        if (request.tracks.any { it.musicSource?.providerId == MusicProviders.APPLE }) {
            // This synchronous path commits Media3-only DJ/room plans. Mixed queues require engine confirmation.
            return QueueCommitResult.Rejected(request, "mixed_queue_required", listOf("当前播放方式不支持 Apple Music。"))
        }
        val result = playbackOrchestrator.applyAgentRequest(request)
        when (result) {
            is QueueCommitResult.Success -> {
                // 前台已接管新的主队列（包括 continuous=null 的普通替换），后台 service
                // 持有的旧 source 不能在稍后完成 fetch 后再向这个队列追加。
                if (request.operation != QueueOperation.InsertNext) {
                    apple?.releaseToLocal()
                    BackgroundAgentContinuation.clear()
                }
                rememberActiveRecommendationContext(request)
                scheduleTransitionPrepare(result.plan)
            }
            is QueueCommitResult.Rejected -> {
                DiagnosticsLogStore.record(
                    area = "playback_orchestrator",
                    event = "queue_commit_rejected",
                    fields = mapOf(
                        "requestId" to request.requestId,
                        "operation" to request.operation.name,
                        "reason" to result.reason,
                        "messages" to result.messages.joinToString("|"),
                    ),
                )
            }
        }
        return result
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun scheduleTransitionPrepare(plan: CommittedQueuePlan) {
        transitionPrepareJob?.cancel()
        if (!SeamlessRuntimeFlags.current.transitionPreparerEnabled || plan.tracks.any { it.id.startsWith("studio-mixtape:") }) return
        transitionPrepareJob = viewModelScope.launch {
            val report = transitionPreparer.prepareAhead(plan)
            applyPreparedTracks(report.resolvedTracks, plan.queueVersion)
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun applyPreparedTracks(
        resolvedTracks: List<NativeTrack>,
        queueVersion: Long,
    ) {
        if (resolvedTracks.isEmpty() || !PlaybackSessionClock.isCurrent(queueVersion)) return
        val live = controller ?: return
        val byId = resolvedTracks.filterNot { CrossfadeController.protectsMediaItem(it.id) }.associateBy { it.id }
        val nextQueue = state.queue.map { track ->
            byId[track.id]?.takeIf { it.streamUrl.isNotBlank() } ?: track
        }
        if (sameQueueOrder(nextQueue, state.queue) &&
            nextQueue.zip(state.queue).all { (left, right) ->
                left.streamUrl == right.streamUrl && left.streamCacheKey == right.streamCacheKey
            }
        ) return
        state = state.copy(queue = nextQueue)
        var replaced = 0
        byId.values.forEach { track ->
            val itemIndex = live.indexOfMediaId(track.id) ?: return@forEach
            if (itemIndex == live.currentMediaItemIndex) return@forEach
            val queueIndex = nextQueue.indexOfFirst { it.id == track.id }.takeIf { it >= 0 } ?: return@forEach
            runCatching {
                live.replaceMediaItem(itemIndex, toMediaItem(track, nextQueue, queueIndex))
                replaced += 1
            }
        }
        DiagnosticsLogStore.record(
            area = "transition",
            event = "prepare_tracks_applied",
            fields = mapOf(
                "queueVersion" to queueVersion,
                "resolvedCount" to resolvedTracks.size,
                "replacedMediaItems" to replaced,
            ),
        )
    }

    private fun manualRequestId(prefix: String): String =
        "$prefix-${SystemClock.elapsedRealtime()}"

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun insertNext(
        track: NativeTrack,
        queueVersion: Long? = null,
        requestId: String = "",
    ): Boolean {
        if (ListenTogetherHost.command("select", track = track)) return true
        if (queueVersion == null) {
            return applyAgentQueueRequest(
                AgentQueueRequest(
                    requestId = manualRequestId("manual-insert-next"),
                    sourceUserText = "manual_insert_next",
                    operation = QueueOperation.InsertNext,
                    tracks = listOf(track),
                    jumpToInserted = true,
                    desiredCount = 1,
                ),
            ) is QueueCommitResult.Success
        }
        return queueNextBatch(listOf(track), true, queueVersion, requestId)
    }

    /**
     * 只把歌排到当前歌的下一首，不立刻切过去。
     * 用于用户明确说"下一首插 X / 不要打断现在这首"的语义。
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun queueNext(
        track: NativeTrack,
        queueVersion: Long? = null,
        requestId: String = "",
    ): Boolean {
        if (ListenTogetherHost.command("playNext", track = track)) return true
        if (queueVersion == null) {
            return applyAgentQueueRequest(
                AgentQueueRequest(
                    requestId = manualRequestId("manual-queue-next"),
                    sourceUserText = "manual_queue_next",
                    operation = QueueOperation.InsertNext,
                    tracks = listOf(track),
                    jumpToInserted = false,
                    desiredCount = 1,
                ),
            ) is QueueCommitResult.Success
        }
        return queueNextBatch(listOf(track), false, queueVersion, requestId)
    }

    /**
     * 把一批歌按顺序插到当前歌后面（“这首听完放 X 的歌 / 下一首开始听 Y”）。
     * jumpToInserted=false 完全不打扰当前播放；true 时插完立刻切到批内第一首。
     * 不写 continuousSource：批量插播是当前主指令之上的“加塞”，不接管自动续杯。
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun queueNextBatch(
        tracks: List<NativeTrack>,
        jumpToInserted: Boolean,
        queueVersion: Long,
        requestId: String = "",
    ): Boolean {
        if (ListenTogetherHost.isActive) {
            if (tracks.isEmpty()) return false
            tracks.asReversed().forEach { ListenTogetherHost.command("playNext", track = it) }
            if (jumpToInserted) ListenTogetherHost.command("select", track = tracks.first())
            return true
        }
        if (tracks.isEmpty() || tracks.any { !it.canResolveAudio }) return false
        val selectionRevision = PlaybackSessionClock.currentSelectionRevision()
        // Serialized batches do not invalidate each other through playGen. Only manual
        // selection supersedes a queued insert, and every track must resolve before writing.
        viewModelScope.launchWithAgentStorageLease {
            agentInsertMutex.withLock {
                setResolvingPlayback(true)
                try {
                    val resolved = ArrayList<NativeTrack>(tracks.size)
                    for (track in tracks) {
                        val item = resolveSinglePlayable(track)
                        if (item == null || item.streamUrl.isBlank()) {
                            markAgentPlaybackStartFailed(requestId, queueVersion, "insert_batch_track_unplayable")
                            return@withLock
                        }
                        resolved.add(item)
                    }
                    val ready = withTimeoutOrNull(8_000L) {
                        while (controller == null) delay(40L)
                        controller
                    } ?: run {
                        markAgentPlaybackStartFailed(requestId, queueVersion, "controller_not_ready")
                        return@withLock
                    }
                    if (!PlaybackSessionClock.isSelectionCurrent(selectionRevision)) {
                        markAgentPlaybackStartFailed(requestId, queueVersion, "playback_selection_changed")
                        return@withLock
                    }
                    val base = queueMatchingPlayerTimeline(ready, state.queue)
                    val index = (ready.currentMediaItemIndex + 1).coerceIn(0, ready.mediaItemCount)
                    val queue = base.take(index) + resolved + base.drop(index)
                    ready.addMediaItems(index, resolved.mapIndexed { offset, track -> toMediaItem(track, queue, index + offset) })
                    if (jumpToInserted) {
                        ready.seekTo(index, 0L)
                        ready.prepare()
                        userPausedPlayback = false
                        ready.play()
                    }
                    state = state.copy(queue = queueMatchingPlayerTimeline(ready, queue), currentIndex = currentQueueIndexFor(ready, queue))
                    syncFrom(ready)
                } finally {
                    setResolvingPlayback(false)
                }
            }
        }
        // This legacy UI API only acknowledges scheduling. Agent tools await Media3 readback.
        return true
    }

    fun removeTrack(trackId: String) {
        if (MixedPlayback.active && !ListenTogetherHost.isActive) return MixedPlayback.remove(trackId)
        if (ListenTogetherHost.command("remove", id = trackId)) return
        val player = controller ?: return
        val stateIdx = state.queue.indexOfFirst { it.id == trackId }
        if (stateIdx < 0) return
        val removedTrack = state.queue[stateIdx]
        val feedbackContext = recommendationFeedbackContext()?.trim()?.takeUnless(::isSystemRecommendationContext)
        val queueVersion = PlaybackSessionClock.bump("remove_track")
        CommittedQueuePlanStore.clear()
        rememberQueueRecommendationAvoidance(listOf(removedTrack))
        BackgroundAgentContinuation.onManualRemoval(removedTrack)
        runCatching { PipoGraph.recommendationFeedbackLog.recordRemoval(removedTrack, feedbackContext) }
        
        val playerIdx = player.indexOfMediaId(trackId)
        if (playerIdx != null) {
            player.removeMediaItem(playerIdx)
        }
        
        val newQueue = state.queue.filter { it.id != trackId }
        val newCurrentIndex = if (newQueue.isEmpty()) {
            0
        } else {
            currentQueueIndexFor(player, newQueue)
        }
        
        state = state.copy(
            queue = newQueue,
            currentIndex = newCurrentIndex
        )
        DiagnosticsLogStore.record(
            area = "queue",
            event = "remove_track",
            fields = mapOf(
                "trackId" to trackId,
                "neteaseId" to removedTrack.neteaseId,
                "title" to removedTrack.title,
                "artist" to removedTrack.artist,
                "contextualSkip" to !feedbackContext.isNullOrBlank(),
                "queueVersion" to queueVersion,
                "queueSize" to newQueue.size,
            ),
        )
        syncFrom(player)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun playCurrentQueueTrack(trackId: String, skipDirection: Int = 0) {
        if (ListenTogetherHost.command("select", id = trackId)) return
        if (MixedPlayback.active) return MixedPlayback.select(trackId)
        val player = controller ?: run {
            val queue = state.queue
            val selected = queue.firstOrNull { it.id == trackId } ?: return
            pendingControllerAction = {
                if (state.queue.any { it.id == trackId }) playCurrentQueueTrack(trackId, skipDirection)
                else playTrack(selected, queue)
            }
            return
        }
        val queueSnapshot = state.queue
        val stateIdx = queueSnapshot.indexOfFirst { it.id == trackId }
        if (stateIdx < 0) return
        val selectionGeneration = ++queueSelectionGeneration
        queueSelectionJob?.cancel()
        queueSelectionJob = null
        PlaybackSessionClock.noteManualSelection()
        val queueVersion = PlaybackSessionClock.bump("play_current_queue_track")
        CommittedQueuePlanStore.clear()
        DiagnosticsLogStore.record(
            area = "queue",
            event = "play_current_queue_track",
            fields = trackFields(queueSnapshot[stateIdx]) + mapOf(
                "queueIndex" to stateIdx,
                "queueSize" to queueSnapshot.size,
                "queueVersion" to queueVersion,
            ),
        )

        val playerIdx = player.indexOfMediaId(trackId)
        if (playerIdx != null) {
            setResolvingPlayback(false)
            applyPlaybackMode(player)
            seekToManuallySelectedTrack(player, playerIdx)
            ensurePlayerLive(player)
            player.prepare()
            userPausedPlayback = false
            player.play()
            state = state.copy(currentIndex = stateIdx)
            syncFrom(player)
            return
        }

        // 计划队列已显示，但初始批次可能只装入首曲。优先解析点击的单曲，
        // 保留原批次补齐其余歌曲；不能等待整队解析，也不能废弃原加载任务。
        val gen = playGen
        val startupSelection = startupPlaybackPending || player.mediaItemCount == 0
        fun isSelectionCurrent() = gen == playGen && selectionGeneration == queueSelectionGeneration &&
            (startupSelection || PlaybackSessionClock.isCurrent(queueVersion))
        setResolvingPlayback(true)
        queueSelectionJob = viewModelScope.launchWithAgentStorageLease {
            try {
                // 点名选歌只播该曲。上一首/下一首允许沿同一方向跳过不可播条目，
                // 不跨越顺序播放的首尾，也不把原曲当成成功切歌。
                val resolved = if (skipDirection == 0 || queueSnapshot.size == 1) {
                    resolveSinglePlayable(queueSnapshot[stateIdx])
                } else {
                    val currentId = player.currentMediaItem?.mediaId ?: state.currentTrackId
                    val candidates = generateSequence(stateIdx) { index ->
                        offsetTargetIndex(index, queueSnapshot.size, skipDirection)
                    }.take(minOf(queueSnapshot.size, RECOVERY_SCAN_LIMIT))
                        .map { queueSnapshot[it] }.takeWhile { it.id != currentId }.toList()
                    resolveFirstPlayable(candidates)
                }?.takeIf { it.streamUrl.isNotBlank() } ?: error("selected_track_unplayable")
                if (!isSelectionCurrent()) return@launchWithAgentStorageLease
                val live = controller ?: return@launchWithAgentStorageLease
                if (startupSelection) {
                    val queue = mergeResolvedTracks(state.queue, listOf(resolved))
                    val targetIndex = queue.indexOfFirst { it.id == resolved.id }
                    if (targetIndex < 0) return@launchWithAgentStorageLease
                    startStartupPlayback(live, LastPlaybackStore.Snapshot(queue, targetIndex, 0L),
                        playRequested = true, allowNextFallback = false)
                    return@launchWithAgentStorageLease
                }
                // 初始批次可能已抢先装入同一首，统一按 live timeline 去重。
                appendResolvedQueueTracks(live, listOf(resolved))
                val selectedIndex = live.indexOfMediaId(resolved.id) ?: error("selected_track_no_longer_in_queue")
                applyPlaybackMode(live)
                seekToManuallySelectedTrack(live, selectedIndex)
                ensurePlayerLive(live)
                userPausedPlayback = false
                live.play()
                syncFrom(live)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isSelectionCurrent()) {
                    DiagnosticsLogStore.record(
                        area = "queue",
                        event = "queue_selection_failed",
                        fields = trackFields(queueSnapshot[stateIdx]) + mapOf(
                            "error" to error::class.java.simpleName,
                            "message" to error.message,
                        ),
                    )
                    android.widget.Toast.makeText(appContext, "这首歌暂时无法播放，请稍后重试", android.widget.Toast.LENGTH_SHORT).show()
                }
            } finally {
                if (gen == playGen && selectionGeneration == queueSelectionGeneration) {
                    setResolvingPlayback(false)
                }
            }
        }
    }

    /**
     * 保留正在播放的 MediaItem，只替换它后面的待播队列。
     * 新计划中的 tracks 始终只是 future tracks；当前歌既不进入 Agent 计划，也不参与其约束校验。
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun replaceFutureFromAgent(
        initialBatch: List<NativeTrack>,
        source: ContinuousQueueSource?,
        queueVersion: Long,
        requestId: String,
    ): Boolean {
        if (initialBatch.isEmpty()) return false
        val first = initialBatch.first()
        if (!first.canResolveAudio) return false
        if (controller == null) {
            return playFromAgent(initialBatch, source, queueVersion, requestId)
        }
        cancelStartupPlayback()
        val gen = ++playGen
        setResolvingPlayback(true)
        viewModelScope.launchWithAgentStorageLease {
            try {
                val initialPlayer = controller ?: run {
                    playFromAgent(initialBatch, source, queueVersion, requestId)
                    return@launchWithAgentStorageLease
                }
                val preservedMediaId = initialPlayer.currentMediaItem?.mediaId
                val preservedTrack = currentTrackFor(initialPlayer)
                if (preservedMediaId == null || preservedTrack == null) {
                    playFromAgent(initialBatch, source, queueVersion, requestId)
                    return@launchWithAgentStorageLease
                }
                val preservedPositionMs = initialPlayer.currentPosition.coerceAtLeast(0L)
                val preservedIsPlaying = initialPlayer.isPlaying
                val firstResolved = resolveSinglePlayable(first) ?: run {
                    markAgentPlaybackStartFailed(requestId, queueVersion, "preserve_current_first_resolve_failed")
                    return@launchWithAgentStorageLease
                }
                if (gen != playGen) return@launchWithAgentStorageLease
                val live = controller ?: run {
                    playFromAgent(initialBatch, source, queueVersion, requestId)
                    return@launchWithAgentStorageLease
                }
                if (live.currentMediaItem?.mediaId != preservedMediaId) return@launchWithAgentStorageLease

                val baseQueue = queueMatchingPlayerTimeline(live, state.queue)
                val currentIndex = currentQueueIndexFor(live, baseQueue)
                val preservedPrefix = baseQueue.take(currentIndex + 1)
                if (preservedPrefix.lastOrNull()?.id != preservedMediaId) return@launchWithAgentStorageLease
                val futureQueue = buildCommittedOrder(
                    firstResolved = firstResolved,
                    initialBatch = initialBatch,
                )
                val nextQueue = preservedPrefix + futureQueue
                val currentMediaIndex = live.currentMediaItemIndex.coerceAtLeast(0)

                // 接管后才能发送播放器事件，避免同步状态时读到旧后台队列的模式。
                BackgroundAgentContinuation.clear()
                lastAgentContinuousSource = source
                val queueMode = modeForNewQueue(source, initialBatch)
                continuousSource = continuousSourceForMode(queueMode, explicitSource = source)
                rememberContinuationSource(source, queueMode)
                app.pipo.nativeapp.ui.PetBubbleStateAccessor.resetForNewQueue()
                state = state.copy(
                    queue = nextQueue,
                    currentIndex = currentIndex,
                    playbackMode = queueMode,
                )
                lastPlaybackStore.save(nextQueue, currentIndex, live.currentPosition)
                if (currentMediaIndex + 1 < live.mediaItemCount) {
                    live.removeMediaItems(currentMediaIndex + 1, live.mediaItemCount)
                }
                live.addMediaItem(
                    toMediaItem(firstResolved, nextQueue, (currentIndex + 1).coerceIn(0, nextQueue.lastIndex)),
                )
                applyPlaybackMode(live)
                DiagnosticsLogStore.record(
                    area = "queue",
                    event = "preserve_current_replace_future",
                    fields = mapOf(
                        "queueVersion" to queueVersion,
                        "requestId" to requestId,
                        "preservedMediaId" to preservedMediaId,
                        "preservedPositionMs" to preservedPositionMs,
                        "preservedIsPlaying" to preservedIsPlaying,
                        "futureCount" to futureQueue.size,
                    ),
                )
                maybePrepareAutoMix(live)

                for (chunk in appendResolveChunks(futureQueue.drop(1))) {
                    if (gen != playGen) return@launchWithAgentStorageLease
                    val resolvedChunk = resolvePlayableQueue(chunk).filter { it.streamUrl.isNotBlank() }
                    if (gen != playGen) return@launchWithAgentStorageLease
                    if (resolvedChunk.isEmpty()) continue
                    val livePlayer = controller ?: return@launchWithAgentStorageLease
                    appendResolvedQueueTracks(livePlayer, resolvedChunk)
                    val mergedQueue = mergeResolvedTracks(state.queue, resolvedChunk)
                    state = state.copy(
                        queue = mergedQueue,
                        currentIndex = currentQueueIndexFor(livePlayer, mergedQueue),
                        playbackMode = queueMode,
                    )
                    maybePrepareAutoMix(livePlayer)
                }
            } finally {
                setResolvingPlayback(false)
            }
        }
        return true
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun playFromAgent(
        initialBatch: List<NativeTrack>,
        source: ContinuousQueueSource?,
        queueVersion: Long? = null,
        requestId: String = "",
    ): Boolean {
        if (ListenTogetherHost.isActive) {
            val first = initialBatch.firstOrNull() ?: return false
            ListenTogetherHost.command("select", track = first)
            initialBatch.drop(1).forEach { ListenTogetherHost.command("enqueue", track = it) }
            return true
        }
        if (queueVersion == null) {
            return applyAgentQueueRequest(
                AgentQueueRequest(
                    requestId = manualRequestId("manual-replace-queue"),
                    sourceUserText = "manual_replace_queue",
                    operation = QueueOperation.ReplaceQueue,
                    tracks = initialBatch,
                    continuous = source,
                    desiredCount = initialBatch.size,
                ),
            ) is QueueCommitResult.Success
        }
        val committedQueueVersion = queueVersion
        if (initialBatch.isEmpty()) return false
        val first = initialBatch.first()
        if (!first.canResolveAudio) return false
        val player = controller ?: run {
            pendingControllerAction = null
            deferAgentPlayback(PendingAgentPlayback.Replace(initialBatch, source, committedQueueVersion, requestId), "controller_not_ready")
            return true
        }
        cancelStartupPlayback()
        DiagnosticsLogStore.record(
            area = "queue",
            event = "play_from_agent",
            fields = mapOf(
                "count" to initialBatch.size,
                "hasContinuousSource" to (source != null),
                "queueMode" to modeForNewQueue(source, initialBatch).name,
                "preferredPlaybackMode" to preferredPlaybackMode.name,
                "queueVersion" to committedQueueVersion,
            ) + trackFields(initialBatch.first()),
        )
        // phase-1 开始前 ++ —— phase-2 在 await resolvePlayableQueue 期间用户可能再次
        // 启播(playFromAgent / playTrack / insertNext),那时 playGen 已被新一次 ++,
        // 我们这次的 phase-2 拿到 gen != playGen 就放弃 addMediaItems,避免把
        // "上一次歌单的剩余歌" 追到 "这一次新歌单" 的尾部 → 队列脏掉。
        val gen = ++playGen
        setResolvingPlayback(true)
        viewModelScope.launchWithAgentStorageLease {
            var firstResolvedForAppend: NativeTrack? = null
            try {
                // -------- 阶段 1：解析第 1 首立刻播 --------
                val firstResolved: NativeTrack = resolveSinglePlayable(first) ?: run {
                    markAgentPlaybackStartFailed(requestId, committedQueueVersion, "first_resolve_failed")
                    return@launchWithAgentStorageLease
                }
                if (gen != playGen) return@launchWithAgentStorageLease
                firstResolvedForAppend = firstResolved
                BackgroundAgentContinuation.clear()
                lastAgentContinuousSource = source
                val queueMode = modeForNewQueue(source, initialBatch)
                continuousSource = continuousSourceForMode(queueMode, explicitSource = source)
                rememberContinuationSource(source, queueMode)
                app.pipo.nativeapp.ui.PetBubbleStateAccessor.resetForNewQueue()
                val pendingQueue = buildCommittedOrder(
                    firstResolved = firstResolved,
                    initialBatch = initialBatch,
                )
                DiagnosticsLogStore.record(
                    area = "queue",
                    event = "committed_order_preserved",
                    fields = mapOf(
                        "queueVersion" to committedQueueVersion,
                        "inputCount" to initialBatch.size,
                        "stateCount" to pendingQueue.size,
                        "reorderedAfterCommit" to false,
                    ),
                )
                state = state.copy(
                    queue = pendingQueue,
                    currentIndex = 0,
                    playbackMode = queueMode,
                )
                lastPlaybackStore.save(pendingQueue, 0, 0L)
                searchSelection = searchSelection?.takeIf { it.requestId == requestId }
                    ?.copy(resolvedId = firstResolved.id, generation = gen)
                player.setMediaItems(listOf(toMediaItem(firstResolved, pendingQueue, 0)), 0, 0L)
                applyPlaybackMode(player)
                if (isPlayingChatWorkbench()) player.shuffleModeEnabled = false
                player.volume = 1f
                player.prepare()
                userPausedPlayback = false
                player.play()
            } finally {
                setResolvingPlayback(false)
            }

            // -------- 阶段 2：后台补 batch 剩下歌 --------
            firstResolvedForAppend ?: return@launchWithAgentStorageLease
            if (gen != playGen) return@launchWithAgentStorageLease
            val plannedQueue = state.queue
            val rest = plannedQueue.drop(1)
            if (rest.isEmpty()) return@launchWithAgentStorageLease
            for (chunk in appendResolveChunks(rest)) {
                if (gen != playGen) return@launchWithAgentStorageLease
                val resolvedChunk = resolvePlayableQueue(chunk).filter { it.streamUrl.isNotBlank() }
                if (gen != playGen) return@launchWithAgentStorageLease
                if (resolvedChunk.isEmpty()) continue
                val livePlayer = controller ?: return@launchWithAgentStorageLease
                appendResolvedQueueTracks(livePlayer, resolvedChunk)
                val mergedQueue = mergeResolvedTracks(state.queue, resolvedChunk)
                state = state.copy(
                    queue = mergedQueue,
                    currentIndex = currentQueueIndexFor(livePlayer, mergedQueue),
                )
                alignLoadedQueueOrder(livePlayer)
                maybePrepareAutoMix(livePlayer)
            }
            if (gen != playGen) return@launchWithAgentStorageLease
            val livePlayer = controller ?: return@launchWithAgentStorageLease
            // 解析失败的歌未装入播放器，批次结束后按实际时间线收口，避免续播
            // 永远卡在 mediaItemCount < queue.size 的 timeline_not_ready 门禁。
            val loadedQueue = queueMatchingPlayerTimeline(livePlayer, state.queue)
            state = state.copy(
                queue = loadedQueue,
                currentIndex = currentQueueIndexFor(livePlayer, loadedQueue),
            )
            maybeExtendQueue(trigger = "initial_queue_resolved", logSkips = true)
        }
        return true
    }

    private fun buildCommittedOrder(
        firstResolved: NativeTrack,
        initialBatch: List<NativeTrack>,
    ): List<NativeTrack> {
        if (isPlayingChatWorkbench()) {
            return listOf(firstResolved) + initialBatch.filterNot { it.id == firstResolved.id }
        }
        val out = ArrayList<NativeTrack>()
        val seen = HashSet<String>()
        out.add(firstResolved)
        seen.add(TrackDedupe.songKey(firstResolved))
        for (track in initialBatch) {
            if (seen.add(TrackDedupe.songKey(track))) {
                out.add(track)
            }
        }
        return out
    }

    private fun manualQueueFromSelection(
        selected: NativeTrack,
        contextQueue: List<NativeTrack>,
    ): List<NativeTrack> {
        val tail = contextQueue.filter { it.id != selected.id }
        val orderedTail = if (preferredPlaybackMode == PlaybackQueueMode.ShufflePlay) {
            tail.shuffledAvoidingSameOrder()
        } else {
            tail
        }
        return listOf(selected) + orderedTail
    }

    private fun List<NativeTrack>.shuffledAvoidingSameOrder(): List<NativeTrack> {
        if (size < 2) return this
        val originalIds = map { it.id }
        var shuffled = shuffled()
        if (shuffled.map { it.id } == originalIds) {
            shuffled = shuffled()
        }
        return if (shuffled.map { it.id } == originalIds) drop(1) + first() else shuffled
    }

    /**
     * 用户从歌单点了一首具体的歌：两阶段播 —— 先把"那一首"的 URL 单独解析后立刻开播
     * （200ms 内出声），然后后台去解析整个队列剩下歌的 URL + smooth-queue 排序，
     * 解析完用 addMediaItems append 到播放器尾部。
     *
     * 之前是"等整张歌单（最多 200 首，4 次串行 HTTP）的 URL 全解析完才开播"，
     * 表现为点歌后画面切到播放页、要等 2-5s 才出声 —— 这个 fix 把 perceived
     * latency 砍掉 ~90%。镜像 src/lib/player-state.tsx playNetease 的语义。
     *
     * 随机模式只打乱用户点中歌曲之后的队列；顺序模式保留列表顺序。
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun playTrack(
        track: NativeTrack,
        contextQueue: List<NativeTrack>,
        smooth: Boolean = true,
        queueVersion: Long? = null,
    ) {
        if (ListenTogetherHost.command("select", track = track)) return
        if (MixedPlayback.active && MixedPlayback.timeline?.tracks?.any { it.id == track.id } == true)
            return MixedPlayback.select(track.id)
        if (track.musicSource?.providerId == MusicProviders.APPLE) return
        if (queueVersion == null) {
            if (MixedPlayback.active) apple?.releaseToLocal()
            val tracks = manualQueueFromSelection(track, contextQueue)
            PlaybackSessionClock.noteManualSelection()
            // 手动换歌单/点歌单里的歌 = 结束这场 DJ；队列内点歌（playCurrentQueueTrack）仍在 set 里。
            DjMode.stop("manual_play_track")
            val manualQueueVersion = PlaybackSessionClock.bump("manual_play_track")
            CommittedQueuePlanStore.clear()
            playTrack(track, tracks, smooth, queueVersion = manualQueueVersion)
            return
        }
        val committedQueueVersion = queueVersion
        val player = controller ?: run {
            pendingAgentPlayback.clear()
            pendingControllerAction = { playTrack(track, contextQueue, smooth, committedQueueVersion) }
            return
        }
        val playable = contextQueue.filter(NativeTrack::canResolveAudio)
        if (playable.isEmpty()) return
        cancelStartupPlayback()
        DiagnosticsLogStore.record(
            area = "queue",
            event = "play_track",
            fields = trackFields(track) + mapOf(
                "contextCount" to contextQueue.size,
                "playableCount" to playable.size,
                "smooth" to smooth,
                "queueVersion" to committedQueueVersion,
            ),
        )
        // 同 playFromAgent 注释:phase-2 过程中用户可能再启播,gen 不一致就放弃。
        val gen = ++playGen
        setResolvingPlayback(true)
        viewModelScope.launchWithAgentStorageLease {
            var pickedResolvedForAppend: NativeTrack? = null
            try {
                // -------- 阶段 1：立刻开播"那一首" --------
                // 优先用已有 streamUrl；没有就只为这 1 个 id 发 1 次 songUrls 请求
                val pickedResolved: NativeTrack = resolveSinglePlayable(track) ?: return@launchWithAgentStorageLease
                if (gen != playGen) return@launchWithAgentStorageLease
                pickedResolvedForAppend = pickedResolved
                BackgroundAgentContinuation.clear()
                // phase-1 期间显式 null —— 此时 queue 只有 1 首，开 continuous 会立刻触发
                // maybeExtendQueue（remaining=0 ≤ 阈值 3），跟 phase-2 的 addMediaItems 抢插。
                // phase-2 完成后再切回 RecommendEngine，让 "歌单播完接续相似歌" 这条 UX 也能用上。
                lastAgentContinuousSource = null
                val queueMode = preferredPlaybackMode
                continuousSource = continuousSourceForMode(queueMode, explicitSource = null)
                rememberContinuationSource(null, queueMode)
                app.pipo.nativeapp.ui.PetBubbleStateAccessor.resetForNewQueue()
                
                val plannedQueue = buildCommittedOrder(
                    firstResolved = pickedResolved,
                    initialBatch = playable,
                )
                DiagnosticsLogStore.record(
                    area = "queue",
                    event = "committed_order_preserved",
                    fields = mapOf(
                        "queueVersion" to committedQueueVersion,
                        "inputCount" to playable.size,
                        "stateCount" to plannedQueue.size,
                        "reorderedAfterCommit" to false,
                    ),
                )

                state = state.copy(
                    queue = plannedQueue,
                    currentIndex = 0,
                    playbackMode = queueMode,
                )
                lastPlaybackStore.save(plannedQueue, 0, 0L)
                player.setMediaItems(listOf(toMediaItem(pickedResolved, plannedQueue, 0)), 0, 0L)
                applyPlaybackMode(player)
                player.volume = 1f
                player.prepare()
                userPausedPlayback = false
                player.play()
            } finally {
                setResolvingPlayback(false)
            }

            // -------- 阶段 2：后台分批补完整队列 --------
            val pickedResolved = pickedResolvedForAppend ?: return@launchWithAgentStorageLease
            val plannedQueue = state.queue
            if (plannedQueue.size <= 1) return@launchWithAgentStorageLease
            val tailCandidates = plannedQueue.drop(1)
            for (chunk in appendResolveChunks(tailCandidates)) {
                // 同 playFromAgent:resolvePlayableQueue 期间用户可能切到别的歌单
                if (gen != playGen) return@launchWithAgentStorageLease
                val resolvedChunk = resolvePlayableQueue(chunk).filter { it.streamUrl.isNotBlank() }
                if (resolvedChunk.isEmpty()) continue
                if (gen != playGen) return@launchWithAgentStorageLease
                val livePlayer = controller ?: return@launchWithAgentStorageLease
                appendResolvedQueueTracks(livePlayer, resolvedChunk)
                // state.queue 保留完整计划队列，只把已解析到 URL 的条目替换进去。
                val mergedQueue = mergeResolvedTracks(state.queue, resolvedChunk)
                state = state.copy(queue = mergedQueue, currentIndex = currentQueueIndexFor(livePlayer, mergedQueue))
                maybePrepareAutoMix(livePlayer)
            }
            // continuousSource 由用户持久化的播放模式决定：AI 电台续杯，其它模式只播当前歌单。
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun next() {
        if (ListenTogetherHost.command("next")) return
        if (MixedPlayback.active) return MixedPlayback.skip(1)
        if (controller == null) {
            pendingControllerAction = { next() }
            return
        }
        controller?.let { p ->
            val pct = currentCompletionPct()
            val queueVersion = PlaybackSessionClock.bump("manual_next")
            CommittedQueuePlanStore.clear()
            DiagnosticsLogStore.record(
                area = "playback",
                event = "next_tap",
                fields = currentTrackFields() + mapOf(
                    "completionPct" to "%.3f".format(pct),
                    "queueVersion" to queueVersion,
                ),
            )
            logEventForCurrent(
                if (pct < 0.5f) BehaviorType.Skipped else BehaviorType.ManualCut,
                completionPctOverride = pct,
            )
            userPausedPlayback = false
            seekByOffsetOrReplay(p, offset = 1)
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun previous() {
        if (ListenTogetherHost.command("previous")) return
        if (MixedPlayback.active) return MixedPlayback.skip(-1)
        if (controller == null) {
            pendingControllerAction = { previous() }
            return
        }
        controller?.let { p ->
            val queueVersion = PlaybackSessionClock.bump("manual_previous")
            CommittedQueuePlanStore.clear()
            DiagnosticsLogStore.record(
                area = "playback",
                event = "previous_tap",
                fields = currentTrackFields() + mapOf(
                    "completionPct" to "%.3f".format(currentCompletionPct()),
                    "queueVersion" to queueVersion,
                ),
            )
            logEventForCurrent(BehaviorType.ManualCut, completionPctOverride = currentCompletionPct())
            userPausedPlayback = false
            seekByOffsetOrReplay(p, offset = -1)
        }
    }

    private fun cancelPendingQueueSelection() {
        if (queueSelectionJob?.isActive != true) return
        queueSelectionGeneration++
        queueSelectionJob?.cancel()
        queueSelectionJob = null
        setResolvingPlayback(false)
    }

    private fun seekToManuallySelectedTrack(player: Player, targetIndex: Int) {
        val fromId = player.currentMediaItem?.mediaId
        val targetId = targetIndex.takeIf { it in 0 until player.mediaItemCount }
            ?.let { player.getMediaItemAt(it).mediaId }
        if (fromId == null || targetId == null || fromId == targetId) {
            player.seekTo(targetIndex, 0L)
            return
        }
        manualTrackSelection = ManualTrackSelection(fromId, targetId)
        try {
            player.seekTo(targetIndex, 0L)
        } finally {
            if (player.currentMediaItem?.mediaId != targetId) manualTrackSelection = null
        }
    }

    private fun seekByOffsetOrReplay(p: Player, offset: Int) {
        // 分批解析时 Media3 只有已就绪的子集。按界面顺序定位，缺项优先解析，
        // 避免在临时队尾提前暂停、回绕或触发 AI 续歌。外部时间线仍由其 owner 决定。
        val partialQueue = state.queue.size > p.mediaItemCount &&
            !BackgroundAgentContinuation.isActive() && !PlaybackSessionClock.ownsExternalTimeline
        if (startupPlaybackPending || partialQueue || (p.mediaItemCount == 0 && state.queue.isNotEmpty())) {
            val queue = state.queue
            val currentIndex = queue.indexOfFirst { it.id == p.currentMediaItem?.mediaId }
                .takeIf { it >= 0 } ?: state.currentIndex
            val targetIndex = offsetTargetIndex(currentIndex, queue.size, offset)
            if (targetIndex != null) {
                playCurrentQueueTrack(queue[targetIndex].id, skipDirection = offset)
            } else if (offset < 0 && p.mediaItemCount > 0) {
                p.seekTo(0L)
            } else {
                startupPlayRequested = false
                p.pause()
            }
            return
        }
        if (p.mediaItemCount <= 1 && recoverFromStateQueue(p, offset)) {
            return
        }
        if (p.mediaItemCount == 0) {
            recoverForManualPlay(p)
            return
        }
        val count = p.mediaItemCount
        val currentIdx = p.currentMediaItemIndex.coerceIn(0, count - 1)
        val targetIdx = offsetTargetIndex(currentIdx, count, offset) ?: run {
            if (offset < 0) {
                p.seekTo(0L)
            } else {
                p.pause()
            }
            syncFrom(p)
            return
        }
        
        // 后台接管的 AI 队列只在播放时补歌。暂停后点队尾下一首，应先切到可播曲目，
        // 让后台继续补歌，不能进入不再拥有该队列的前台续歌流程。
        if (offset > 0 && targetIdx < currentIdx && state.playbackMode == PlaybackQueueMode.AiRadio &&
            !BackgroundAgentContinuation.isActive()
        ) {
            triggerForceExtendAndPlayNext(p)
            return
        }
        
        applyPlaybackMode(p)
        seekToManuallySelectedTrack(p, targetIdx)
        p.prepare()
        p.play()
        syncFrom(p)
    }

    private fun triggerForceExtendAndPlayNext(player: Player) {
        val anchorMediaId = player.currentMediaItem?.mediaId
        val anchorIndex = player.currentMediaItemIndex
        val sourceSnapshot = continuousSource ?: run {
            fallbackWrapAround(player, anchorMediaId, anchorIndex)
            return
        }
        val queueVersion = PlaybackSessionClock.bump("force_extend_and_play_next")
        val gen = ++playGen
        setResolvingPlayback(true)
        viewModelScope.launchWithAgentStorageLease {
            try {
                val queueSnapshot = queueMatchingPlayerTimeline(player, state.queue)
                if (!sameQueueOrder(queueSnapshot, state.queue)) {
                    DiagnosticsLogStore.record(
                        area = "queue",
                        event = "state_queue_reconciled",
                        fields = mapOf(
                            "reason" to "force_extend",
                            "stateQueueSize" to state.queue.size,
                            "mediaItemCount" to player.mediaItemCount,
                            "alignedQueueSize" to queueSnapshot.size,
                        ),
                    )
                    state = state.copy(
                        queue = queueSnapshot,
                        currentIndex = currentQueueIndexFor(player, queueSnapshot),
                    )
                }
                val remaining = queueSnapshot.size - state.currentIndex - 1
                val exclusions = queueRecommendationExclusions(queueSnapshot)
                val more = try {
                    sourceSnapshot.fetchMore(exclusions)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    emptyList()
                }
                if (gen != playGen || continuousSource !== sourceSnapshot) return@launchWithAgentStorageLease
                if (more.isEmpty()) {
                    recordQueueExtendFailure(
                        trigger = "force_extend",
                        stage = "fetch_more_empty",
                        queueSnapshot = queueSnapshot,
                        remaining = remaining,
                        extra = mapOf("source" to continuousSourceKind(sourceSnapshot)),
                    )
                    fallbackWrapAround(player, anchorMediaId, anchorIndex)
                    return@launchWithAgentStorageLease
                }
                val stillAtTail = isPlaybackAnchorCurrent(player, anchorMediaId, anchorIndex)
                if (adoptRadioCandidates(player, queueSnapshot, sourceSnapshot, more, exclusions, gen)) {
                    // The mixed controller may already have trimmed native history and changed the index.
                    if (stillAtTail && MixedPlayback.timeline?.current?.id == anchorMediaId) MixedPlayback.skip(1)
                    return@launchWithAgentStorageLease
                }
                if (MixedPlayback.active || gen != playGen || continuousSource !== sourceSnapshot) return@launchWithAgentStorageLease
                val resolved = try {
                    resolvePlayableQueue(more).filter { it.streamUrl.isNotBlank() && sourceSnapshot.acceptsResolved(it) }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    emptyList()
                }
                if (gen != playGen || continuousSource !== sourceSnapshot) return@launchWithAgentStorageLease
                if (resolved.isEmpty()) {
                    recordQueueExtendFailure(
                        trigger = "force_extend",
                        stage = "resolved_empty",
                        queueSnapshot = queueSnapshot,
                        remaining = remaining,
                        extra = mapOf(
                            "candidateCount" to more.size,
                            "source" to continuousSourceKind(sourceSnapshot),
                        ),
                    )
                    fallbackWrapAround(player, anchorMediaId, anchorIndex)
                    return@launchWithAgentStorageLease
                }
                val append = selectQueueRecommendationAppend(
                    candidates = resolved,
                    currentQueue = queueSnapshot,
                    excludedIdsBeforeFetch = exclusions.neteaseIds,
                    trigger = "force_extend",
                    queueSnapshot = queueSnapshot,
                    remaining = remaining,
                )
                if (gen != playGen || continuousSource !== sourceSnapshot) return@launchWithAgentStorageLease
                if (append.isEmpty()) {
                    recordQueueExtendFailure(
                        trigger = "force_extend",
                        stage = "append_empty_after_filter",
                        queueSnapshot = queueSnapshot,
                        remaining = remaining,
                        extra = mapOf(
                            "candidateCount" to more.size,
                            "resolvedCount" to resolved.size,
                            "source" to continuousSourceKind(sourceSnapshot),
                        ),
                    )
                    fallbackWrapAround(player, anchorMediaId, anchorIndex)
                    return@launchWithAgentStorageLease
                }
                if (BackgroundAgentContinuation.isActive()) return@launchWithAgentStorageLease
                val live = controller ?: return@launchWithAgentStorageLease
                val insertIdx = live.mediaItemCount
                val smartAppend = planAgentAppendForSmartMix(queueSnapshot, append)
                val plannedQueue = queueSnapshot + smartAppend
                state = state.copy(queue = plannedQueue)
                live.addMediaItems(toMediaItems(smartAppend, plannedQueue))
                rememberQueueRecommendations(smartAppend)

                if (isPlaybackAnchorCurrent(live, anchorMediaId, anchorIndex)) {
                    seekToManuallySelectedTrack(live, insertIdx)
                    ensurePlayerLive(live)
                    live.prepare()
                    userPausedPlayback = false
                    live.play()
                } else {
                    DiagnosticsLogStore.record(
                        area = "queue",
                        event = "force_extend_handoff_preserved",
                        fields = mapOf(
                            "reason" to "playback_already_advanced",
                            "anchorMediaId" to anchorMediaId,
                            "anchorIndex" to anchorIndex,
                            "currentMediaId" to live.currentMediaItem?.mediaId,
                            "currentIndex" to live.currentMediaItemIndex,
                            "positionMs" to live.currentPosition.coerceAtLeast(0L),
                            "appendCount" to smartAppend.size,
                        ),
                    )
                }
                DiagnosticsLogStore.record(
                    area = "playback_orchestrator",
                    event = "queue_commit",
                    fields = mapOf(
                        "requestId" to "force_extend",
                        "queueVersion" to queueVersion,
                        "operation" to QueueOperation.AppendQueue.name,
                        "slotCount" to plannedQueue.size,
                        "lockedCount" to 1,
                        "mixMode" to "Smart",
                        "transitionFeel" to "Natural",
                        "smoothnessAvg" to "1.000",
                        "hardPassed" to true,
                        "accepted" to true,
                        "reordered" to (smartAppend.map { it.id } != append.map { it.id }),
                        "appendCount" to smartAppend.size,
                    ) + appendedTrackFields(smartAppend),
                )
                scheduleTransitionPrepare(
                    CommittedQueuePlan.snapshot(
                        sessionId = PlaybackSessionClock.sessionId,
                        queueVersion = queueVersion,
                        requestId = "force_extend",
                        operation = QueueOperation.AppendQueue,
                        sourceUserText = "force_extend_and_play_next",
                        tracks = plannedQueue,
                        continuous = sourceSnapshot,
                    ),
                )
                resetQueueExtendBackoff()
            } finally {
                setResolvingPlayback(false)
                syncFrom(player)
            }
        }
    }

    private fun fallbackWrapAround(
        player: Player,
        anchorMediaId: String?,
        anchorIndex: Int,
    ) {
        if (!isPlaybackAnchorCurrent(player, anchorMediaId, anchorIndex)) {
            DiagnosticsLogStore.record(
                area = "queue",
                event = "fallback_wrap_suppressed",
                fields = mapOf(
                    "reason" to "playback_already_advanced",
                    "anchorMediaId" to anchorMediaId,
                    "anchorIndex" to anchorIndex,
                    "currentMediaId" to player.currentMediaItem?.mediaId,
                    "currentIndex" to player.currentMediaItemIndex,
                    "positionMs" to player.currentPosition.coerceAtLeast(0L),
                ),
            )
            return
        }
        val count = player.mediaItemCount
        if (count > 0) {
            val queueVersion = PlaybackSessionClock.bump("fallback_wrap_around")
            seekToManuallySelectedTrack(player, 0)
            player.prepare()
            userPausedPlayback = false
            player.play()
            DiagnosticsLogStore.record(
                area = "queue",
                event = "fallback_wrap_around",
                fields = currentTrackFields() + mapOf("queueVersion" to queueVersion),
            )
        }
    }

    private fun isPlaybackAnchorCurrent(
        player: Player,
        anchorMediaId: String?,
        anchorIndex: Int,
    ): Boolean =
        player.currentMediaItemIndex == anchorIndex &&
            player.currentMediaItem?.mediaId == anchorMediaId

    private fun recoverFromStateQueue(player: Player, offset: Int): Boolean {
        if (BackgroundAgentContinuation.isActive()) return false
        val queue = state.queue
        if (queue.size <= 1) return false
        val currentId = player.currentMediaItem?.mediaId
        val currentIdx = currentId
            ?.let { id -> queue.indexOfFirst { it.id == id } }
            ?.takeIf { it >= 0 }
            ?: state.currentIndex.coerceIn(0, queue.lastIndex)
        val targetIdx = offsetTargetIndex(currentIdx, queue.size, offset) ?: return false
        val rotated = queue.drop(targetIdx) + queue.take(targetIdx)
        val queueVersion = PlaybackSessionClock.bump("recover_from_state_queue")
        val gen = ++playGen
        viewModelScope.launch {
            val firstResolved = resolveFirstPlayable(rotated) ?: return@launch
            if (gen != playGen) return@launch
            if (BackgroundAgentContinuation.isActive()) return@launch
            val live = controller ?: return@launch
            val resolvedIdx = rotated.indexOfFirst { it.id == firstResolved.id }.coerceAtLeast(0)
            val pendingQueue = listOf(firstResolved) +
                rotated.drop(resolvedIdx + 1) +
                rotated.take(resolvedIdx)
            state = state.copy(queue = pendingQueue, currentIndex = 0)
            live.setMediaItems(listOf(toMediaItem(firstResolved)), 0, 0L)
            applyPlaybackMode(live)
            live.volume = 1f
            live.prepare()
            userPausedPlayback = false
            live.play()
            DiagnosticsLogStore.record(
                area = "playback_orchestrator",
                event = "queue_commit",
                fields = mapOf(
                    "requestId" to "recover_from_state_queue",
                    "queueVersion" to queueVersion,
                    "operation" to QueueOperation.ReplaceQueue.name,
                    "slotCount" to pendingQueue.size,
                    "lockedCount" to 1,
                    "mixMode" to "Smart",
                    "transitionFeel" to "Natural",
                    "smoothnessAvg" to "1.000",
                    "hardPassed" to true,
                    "accepted" to true,
                    "reordered" to true,
                ),
            )
            scheduleTransitionPrepare(
                CommittedQueuePlan.snapshot(
                    sessionId = PlaybackSessionClock.sessionId,
                    queueVersion = queueVersion,
                    requestId = "recover_from_state_queue",
                    operation = QueueOperation.ReplaceQueue,
                    sourceUserText = "recover_from_state_queue",
                    tracks = pendingQueue,
                    continuous = continuousSource,
                ),
            )

            val rest = pendingQueue.drop(1)
            for (chunk in appendResolveChunks(rest)) {
                if (gen != playGen) return@launch
                val resolvedChunk = resolvePlayableQueue(chunk).filter { it.streamUrl.isNotBlank() }
                if (gen != playGen) return@launch
                if (resolvedChunk.isEmpty()) continue
                if (BackgroundAgentContinuation.isActive()) return@launch
                val liveAfterResolve = controller ?: return@launch
                appendResolvedQueueTracks(liveAfterResolve, resolvedChunk)
                val mergedQueue = mergeResolvedTracks(state.queue, resolvedChunk)
                state = state.copy(
                    queue = mergedQueue,
                    currentIndex = currentQueueIndexFor(liveAfterResolve, mergedQueue),
                )
                maybePrepareAutoMix(liveAfterResolve)
            }
        }
        return true
    }

    /**
     * Player 在 IDLE / ENDED 状态下，seek/next/prev 都是 no-op。
     * 调用 prepare 把 player 拉回可用态（IDLE 时） 或 seek 到 default position（ENDED 时）。
     * 没有副作用 —— 已经在 READY/BUFFERING 的 player 调 prepare 也安全。
     */
    private fun ensurePlayerLive(p: Player) {
        when (p.playbackState) {
            Player.STATE_IDLE -> p.prepare()
            Player.STATE_ENDED -> {
                applyPlaybackMode(p)
                p.seekToDefaultPosition(p.currentMediaItemIndex.coerceAtLeast(0))
                p.prepare()
            }
            else -> { /* READY / BUFFERING — 啥都不用做 */ }
        }
    }

    fun seekTo(fraction: Float) {
        if (awaitingMixedTrack) return
        activeApple?.let { it.seek((displayedState.durationMs * fraction.coerceIn(0f, 1f)).toLong()); return }
        if (ListenTogetherHost.isActive) {
            seekToMs((state.durationMs * fraction.coerceIn(0f, 1f)).toLong())
            return
        }
        val player = controller ?: return
        val duration = player.duration.takeIf { it > 0 } ?: return
        player.seekTo((duration * fraction.coerceIn(0f, 1f)).toLong())
        syncFrom(player)
    }

    fun seekToMs(positionMs: Long) {
        if (awaitingMixedTrack) return
        if (ListenTogetherHost.command("seek", positionMs = positionMs)) return
        activeApple?.let { it.seek(positionMs); return }
        val player = controller ?: return
        val duration = player.duration.takeIf { it > 0 } ?: state.durationMs
        val targetMs = if (duration > 0L) {
            positionMs.coerceIn(0L, duration)
        } else {
            positionMs.coerceAtLeast(0L)
        }
        DiagnosticsLogStore.record(
            area = "lyrics",
            event = "line_seek",
            fields = currentTrackFields() + mapOf(
                "fromMs" to positionMs,
                "toMs" to targetMs,
            ),
        )
        player.seekTo(targetMs)
        syncFrom(player)
    }

    fun seekRoomAt(fraction: Float, durationMs: Long, trackId: String, epoch: String) {
        ListenTogetherHost.command("seek", positionMs = (durationMs * fraction.coerceIn(0f, 1f)).toLong(),
            expectedTrackId = trackId, expectedEpoch = epoch)
    }

    private fun setResolvingPlayback(value: Boolean) {
        if (ListenTogetherHost.isActive) return
        resolvingPlayback = value
        val player = controller
        state = state.copy(
            isLoading = value || (
                player != null &&
                    player.playbackState == Player.STATE_BUFFERING &&
                    player.playWhenReady &&
                    player.mediaItemCount > 0
            ),
        )
    }

    private var originalQueueOrder: List<String> = emptyList()

    fun playBrowseQueue(
        tracks: List<NativeTrack>, source: ContinuousQueueSource?, fromSearch: Boolean = false,
    ): QueueCommitResult {
        val studio = tracks.isNotEmpty() && tracks.all { it.studioPlayback != null }
        val ordered = if (!studio && preferredPlaybackMode == PlaybackQueueMode.ShufflePlay && source == null) tracks.take(1) + tracks.drop(1).shuffledAvoidingSameOrder() else tracks
        val requestId = "browse_${System.nanoTime()}"
        searchSelection = if (fromSearch && tracks.size == 1) SearchSelection(
            requestId, tracks.first(), PipoGraph.recommendationFeedbackLog.currentAccountKey(), System.currentTimeMillis(),
        ) else null
        val result = applyAgentQueueRequest(AgentQueueRequest(
            requestId = requestId, sourceUserText = "browse_play 按顺序",
            operation = QueueOperation.ReplaceQueue, tracks = ordered, continuous = source,
        ))
        if (result is QueueCommitResult.Success) {
            PlaybackSessionClock.noteManualSelection()
            DjMode.stop("manual_playlist")
            originalQueueOrder = tracks.map { it.id }
        } else searchSelection = null
        return result
    }

    /**
     * 播放一个 DJ 电台（串烧）：按冻结顺序整组替换队列，并以电台参数开 DJ 会话（带 stationId，
     * 只播放这组已验证的接缝；聊天工作台的其余相邻歌曲自然顺播。
     */
    fun playDjStation(station: app.pipo.nativeapp.data.dj.station.DjStation): QueueCommitResult {
        val tracks = station.tracks
        val sourceUserText = "dj_station 按顺序"
        val request = AgentQueueRequest(
            requestId = "dj_station_${System.nanoTime()}", sourceUserText = sourceUserText,
            operation = QueueOperation.ReplaceQueue, tracks = tracks,
            mixPolicy = if (station.chatWorkbench) MixPolicy(enabled = false, mode = MixMode.Off)
                else MixPolicy.forUserText(sourceUserText),
        )
        if (!station.hasPlayableMix || (!station.chatWorkbench && !SeamlessRuntimeFlags.current.singlePlayerSpliceEnabled)) {
            return QueueCommitResult.Rejected(request, "mixtape_not_verified")
        }
        val previous = DjMode.current()
        DjMode.start(station.params, "station", stationId = station.id)
        val result = applyAgentQueueRequest(request)
        if (result is QueueCommitResult.Success) {
            PlaybackSessionClock.noteManualSelection()
            originalQueueOrder = tracks.map { it.id }
            DiagnosticsLogStore.record(
                area = "dj",
                event = "dj_station_play",
                fields = mapOf("station" to station.id, "name" to station.name, "tracks" to tracks.size, "boundaries" to station.boundaries.size),
            )
        } else {
            if (previous == null) DjMode.stop("station_commit_failed") else DjMode.start(previous.params, "station_commit_failed", previous.stationId)
        }
        return result
    }

    fun setPlaybackMode(mode: PlaybackQueueMode) {
        if (MixedPlayback.active && !ListenTogetherHost.isActive) {
            MixedPlayback.setMode(mode)
            viewModelScope.launch {
                try {
                    repository.updateSettings { it.copy(playbackMode = mode.name) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    android.widget.Toast.makeText(appContext, "播放模式保存失败", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        if (ListenTogetherHost.isActive) return
        applyPlaybackModePreference(mode, persist = true)
    }

    private fun applyPlaybackModePreference(mode: PlaybackQueueMode, persist: Boolean) {
        if (ListenTogetherHost.isActive) return
        val previousMode = state.playbackMode
        preferredPlaybackMode = mode
        if (persist && BackgroundAgentContinuation.isActive() &&
            !BackgroundAgentContinuation.setEnabled(mode == PlaybackQueueMode.AiRadio)
        ) {
            // 后台普通歌单没有专属来源，用户开启续播时按当前歌曲接通用推荐。
            BackgroundAgentContinuation.clear()
            lastAgentContinuousSource = null
        }
        continuousSource = continuousSourceForMode(mode, explicitSource = lastAgentContinuousSource)
        state = state.copy(playbackMode = mode)
        lastPlaybackStore.setPlaybackMode(mode.name)
        controller?.let(::applyPlaybackMode)
        // 用户在播放中切到随机播放,把当前曲后面的队列实际打乱 ——
        // applyPlaybackMode 只改 repeatMode,不改顺序,光靠它"下一首"还是原顺序的下一首。
        if (persist && mode == PlaybackQueueMode.ShufflePlay && previousMode != PlaybackQueueMode.ShufflePlay) {
            reshuffleUpcomingQueue()
        } else if (persist && previousMode == PlaybackQueueMode.ShufflePlay && mode != PlaybackQueueMode.ShufflePlay) {
            reshuffleUpcomingQueue(restoreOrder = true)
        }
        DiagnosticsLogStore.record(
            area = "settings",
            event = if (persist) "playback_mode_selected" else "playback_mode_loaded",
            fields = mapOf("mode" to mode.name),
        )
        if (persist) {
            val player = controller
            val queue = if (player != null) queueMatchingPlayerTimeline(player, state.queue) else state.queue
            if (queue.isNotEmpty() && !RestoredPlaybackQueue.saveIfCurrent(force = true)) {
                val index = if (player != null) currentQueueIndexFor(player, queue) else state.currentIndex
                lastPlaybackStore.save(queue, index, currentPlaybackPositionMs())
            }
            viewModelScope.launch {
                try {
                    repository.updateSettings { it.copy(playbackMode = mode.name) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    android.widget.Toast.makeText(appContext, "播放模式保存失败", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun reshuffleUpcomingQueue(restoreOrder: Boolean = false) {
        val player = controller ?: return
        val queue = state.queue
        val count = player.mediaItemCount
        if (queue.size < 2 || count < 1) return
        val currentIdx = player.currentMediaItemIndex.coerceIn(0, count - 1)
        val firstUpcoming = currentIdx + 1
        if (firstUpcoming >= queue.size) return
        val upcomingOriginal = queue.subList(firstUpcoming, queue.size).toList()
        if (upcomingOriginal.size < 2) return
        if (originalQueueOrder.isEmpty()) originalQueueOrder = queue.map { it.id }
        val rank = originalQueueOrder.withIndex().associate { it.value to it.index }
        val upcomingShuffled = if (restoreOrder) upcomingOriginal.sortedBy { rank[it.id] ?: Int.MAX_VALUE }
            else upcomingOriginal.shuffledAvoidingSameOrder()
        val newQueue = queue.subList(0, firstUpcoming).toList() + upcomingShuffled
        state = state.copy(queue = newQueue)
        alignLoadedQueueOrder(player)
        DiagnosticsLogStore.record(
            area = "playback",
            event = "shuffle_upcoming_reshuffled",
            fields = mapOf(
                "queueSize" to queue.size,
                "reshuffledFrom" to firstUpcoming,
            ),
        )
    }

    private fun alignLoadedQueueOrder(player: Player) {
        val rank = state.queue.withIndex().associate { it.value.id to it.index }
        val firstUpcoming = player.currentMediaItemIndex + 1
        if (firstUpcoming < 0 || firstUpcoming >= player.mediaItemCount) return
        val orderedIds = (firstUpcoming until player.mediaItemCount)
            .map { player.getMediaItemAt(it).mediaId }
            .sortedBy { rank[it] ?: Int.MAX_VALUE }
        orderedIds.forEachIndexed { offset, id ->
            val target = firstUpcoming + offset
            val current = (target until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == id }
            if (current != null && current != target) player.moveMediaItem(current, target)
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun modeForNewQueue(explicitSource: ContinuousQueueSource?, tracks: List<NativeTrack>): PlaybackQueueMode {
        // 本轮单曲循环、播完停止和 AI 续播由 source 决定，不覆盖用户的默认播放偏好。
        // 手动歌单/插下一首仍走原偏好。
        return when {
            tracks.isNotEmpty() && tracks.all { it.studioPlayback != null } -> PlaybackQueueMode.OrderOnce
            DjMode.current()?.stationId != null -> PlaybackQueueMode.OrderOnce
            explicitSource?.repeatsCurrentTrack() == true -> PlaybackQueueMode.SingleLoop
            explicitSource?.startsAutomatically() == false -> PlaybackQueueMode.OrderOnce
            explicitSource != null -> PlaybackQueueMode.AiRadio
            else -> preferredPlaybackMode
        }
    }

    private fun continuousSourceForMode(
        mode: PlaybackQueueMode,
        explicitSource: ContinuousQueueSource?,
    ): ContinuousQueueSource? {
        if (DjMode.current()?.stationId != null) return null
        return if (mode == PlaybackQueueMode.AiRadio) {
            explicitSource ?: lastAgentContinuousSource ?: defaultContinuousSource
        } else {
            null
        }
    }

    internal fun localLyricPositionMs(): Long {
        if (activeApple != null) return -1L
        if (ListenTogetherHost.isActive || SystemClock.elapsedRealtime() < lyricSeekUntilMs) return -1L
        val player = controller ?: return -1L
        if (!player.isConnected) return -1L
        return LocalLyricClock.read(player)
    }

    fun currentPlaybackPositionMs(): Long {
        ListenTogetherHost.roomPlayback.value?.let { return it.songPosition() }
        // 保留可观察状态读取，暂停时的 seek/切歌仍能通知叶子 UI；播放帧直接读取
        // MediaController 的媒体时间，其内部会使用实际 playbackSpeed 推进。
        val publishedPositionMs = positionMs
        val player = controller
        return if (player != null && player.isConnected && player.currentMediaItem != null) {
            player.currentPosition.coerceAtLeast(0L)
        } else {
            publishedPositionMs
        }
    }

    private fun studioDisplayTrack(mediaId: String?, mixPositionMs: Long): NativeTrack? {
        if (mediaId == null || !mediaId.startsWith("studio-mixtape:")) return null
        val request = currentLyricsRequest?.takeIf { it.trackId == mediaId } ?: return null
        val record = request.studioRecord ?: return null
        return record.presentation.sourceAt(mixPositionMs + (request.track?.studioPlayback?.startMs ?: 0L)) ?: record.track
    }

    /** 仅切换展示信息；队列身份、整轨时钟和歌词 seek 始终属于混剪成品。 */
    private fun updateStudioDisplay(mediaId: String?, mixPositionMs: Long) {
        if (state.currentTrackId != mediaId) return
        val display = studioDisplayTrack(mediaId, mixPositionMs) ?: return
        if (state.title != display.title || state.artist != display.artist ||
            state.album != display.album || state.artworkUrl != display.artworkUrl) {
            state = state.copy(title = display.title, artist = display.artist,
                album = display.album, artworkUrl = display.artworkUrl)
        }
    }

    fun refreshPosition() {
        activeApple?.let { it.refresh(); return }
        ListenTogetherHost.roomPlayback.value?.let {
            positionMs = it.songPosition()
            return
        }
        // UI 位置 tick 不能走 syncFrom：后者会解析队列、歌词、续杯和多路预取。
        // Media3 事件负责立即全量同步；这里保留真实位置、续播快照、到点预热和限频重试维护。
        controller?.let { player ->
            val queue = state.queue
            val queueLookup = queueLookupFor(player, queue)
            val playerMediaId = player.currentMediaItem?.mediaId
            if (playerMediaId != null || queue.isEmpty()) {
                positionMs = player.currentPosition.coerceAtLeast(0L)
            }
            val speed = player.playbackParameters.speed
            if (lyricPlaybackSpeed != speed) lyricPlaybackSpeed = speed
            // 续杯和预取在事件时立即执行；失败重试仍需随播放推进。保留原有可用性，
            // 只将不依赖逐帧位置的维护从 30Hz 降为 4Hz。
            val now = SystemClock.elapsedRealtime()
            if (now >= nextTickMaintenanceAtMs) {
                nextTickMaintenanceAtMs = now + 250L
                maybePrewarmNextTrack(player)
                updateStudioDisplay(playerMediaId, positionMs)
                maybeExtendQueue()
                maybePrefetchNextLyrics(player)
                maybePrefetchNextArtwork(player)
                maybePrefetchAutoMixFeatures(player)
            }
            if (!MixedPlayback.active && queue.isNotEmpty() && playerMediaId != null && !RestoredPlaybackQueue.saveIfCurrent() &&
                !BackgroundAgentContinuation.isActive()) {
                // 缓存命中后不扫描队列，且在回调先后边界仍按 player 的当前项续播。
                lastPlaybackStore.saveThrottled(queue, queueLookup.currentIndex, positionMs)
            }
        }
    }

    private fun handoffHomeContinuationIfNeeded() {
        if (MixedPlayback.active) return
        if (ListenTogetherHost.isActive) return
        if (AppForeground.isForeground.value || BackgroundAgentContinuation.isActive() ||
            fetchingMore || resolvingPlayback) return
        val source = continuousSource ?: return
        val snapshot = source.snapshot()?.takeIf { it.homeAccountKey != null } ?: return
        val player = controller ?: return
        val queue = state.queue
        // Let the current queue/append finish before transferring its single owner.
        if (queue.isEmpty() || player.mediaItemCount < queue.size) return
        if (!RestoredPlaybackQueue.saveIfCurrent(force = true)) {
            lastPlaybackStore.save(queue, currentQueueIndexFor(player, queue), currentPlaybackPositionMs())
        }
        BackgroundAgentContinuation.install(source, snapshot.goal, queueRecommendationAvoidSongKeys)
        BackgroundAgentContinuation.setEnabled(state.playbackMode == PlaybackQueueMode.AiRadio)
        DiagnosticsLogStore.record("queue", "home_continuation_handoff", mapOf(
            "reason" to "background", "queueCount" to queue.size,
            "enabled" to (state.playbackMode == PlaybackQueueMode.AiRadio)))
    }

    override fun onCleared() {
        if (BuildConfig.THREE_CHANNELS) MixedPlayback.detachHomeScreen()
        cancelStartupPlayback()
        pendingControllerAction = null
        controller?.let { p ->
            val q = state.queue
            if (!MixedPlayback.active && !ListenTogetherHost.isActive && q.isNotEmpty() && p.currentMediaItem != null && !BackgroundAgentContinuation.isActive()) {
                runCatching {
                    if (!RestoredPlaybackQueue.saveIfCurrent(force = true)) {
                        lastPlaybackStore.save(q, currentQueueIndexFor(p, q), currentPlaybackPositionMs())
                    }
                }
            }
        }
        val localUi = localPresentation?.first ?: state
        val activeSource = if (MixedPlayback.active) null else if (BackgroundAgentContinuation.isActive())
            BackgroundAgentContinuation.currentSource() else lastAgentContinuousSource
        val homeSnapshot = activeSource?.snapshot()?.takeIf { it.homeAccountKey != null }
        if (homeSnapshot != null) {
            val mode = BackgroundAgentContinuation.playbackMode() ?: localUi.playbackMode
            // The Service must not retain the disposed BrowseViewModel's callback closure.
            val restored = homeSnapshot.restoreSource(repository, localUi.queue.getOrNull(localUi.currentIndex), localUi.queue)
            BackgroundAgentContinuation.install(restored, homeSnapshot.goal, queueRecommendationAvoidSongKeys)
            BackgroundAgentContinuation.setEnabled(mode == PlaybackQueueMode.AiRadio)
        } else if (!MixedPlayback.active && !BackgroundAgentContinuation.isActive() && lastPlaybackStore.hasContinuation()) {
            lastAgentContinuousSource?.let { source ->
                BackgroundAgentContinuation.install(source, lastPlaybackStore.continuationSnapshot()?.goal
                    ?: app.pipo.nativeapp.data.agent.domain.MusicGoal(), queueRecommendationAvoidSongKeys)
                BackgroundAgentContinuation.setEnabled(localUi.playbackMode == PlaybackQueueMode.AiRadio)
            }
        }
        PlayerPresentationState.detach(this)
        controller?.removeListener(listener)
        lyricsJob?.cancel()
        currentLyricsRequest?.deferred?.cancel()
        nextLyricsRequest?.deferred?.cancel()
        nextPrewarmJob?.cancel()
        nextArtworkPrefetchJob?.cancel()
        nextTrackPrewarmer.cancelAll()
        autoMixFeatureJob?.cancel()
        stablePlaybackResetJob?.cancel()
        pendingAgentPlayback.clear()
        MediaController.releaseFuture(controllerFuture)
        controller = null
        super.onCleared()
    }

    fun enqueueRoomTrack(track: NativeTrack): Boolean = ListenTogetherHost.command("enqueue", track = track)

    fun moveRoomTrack(trackId: String, beforeId: String?): Boolean =
        ListenTogetherHost.command("move", id = trackId, beforeId = beforeId)

    private fun syncRoomPresentation(room: ListenTogetherRoomState) {
        if (localPresentation == null) {
            localPresentation = state to positionMs
            playGen++
            queueSelectionGeneration += 1L
            cancelStartupPlayback()
            queueSelectionJob?.cancel()
            pendingControllerAction = null
            pendingAgentPlayback.clear()
            lyricsRequestSeq += 1L
            lyricsJob?.cancel()
            currentLyricsRequest?.deferred?.cancel()
            nextLyricsRequest?.deferred?.cancel()
            nextTrackPrewarmer.cancelAll()
            resolvingPlayback = false
        }
        val track = room.track
        if (state.currentTrackId != track?.id || presentedRoomEpoch != room.mediaEpoch) {
            lyricPlaybackDiscontinuitySequence += 1L
        }
        presentedRoomEpoch = room.mediaEpoch
        positionMs = room.songPosition()
        lyricPlaybackSpeed = 1f
        state = state.copy(
            queue = room.queue,
            currentIndex = room.queue.indexOfFirst { it.id == track?.id },
            title = track?.title.orEmpty(), artist = track?.artist.orEmpty(), album = track?.album.orEmpty(),
            currentTrackId = track?.id, artworkUrl = track?.artworkUrl, isDolbyStream = false,
            sourceProviderId = track?.musicSource?.providerId,
            isPlaying = room.playing, durationMs = room.durationMs, lyrics = room.lyrics,
            isLyricsLoading = false, isReady = true, isLoading = room.status == "buffering",
            isRoomPlayback = true,
            roomMediaEpoch = room.mediaEpoch,
        )
    }

    private fun syncFrom(player: Player, timelineChanged: Boolean = false) {
        ListenTogetherHost.roomPlayback.value?.let { syncRoomPresentation(it); return }
        if (ListenTogetherHost.isActive || player.currentMediaItem?.mediaId?.startsWith("together-v2:") == true) return
        val playerMediaId = player.currentMediaItem?.mediaId
        if (PlaybackSessionClock.ownsExternalTimeline) userPausedPlayback = !player.playWhenReady
        val previousQueue = state.queue
        val backgroundOwnsQueue = MixedPlayback.active || BackgroundAgentContinuation.isActive() ||
            PlaybackSessionClock.ownsExternalTimeline
        // 后台插入下一首不一定启用连续来源，也要在时间线变化时接收新增项。
        val hasNewTimelineItems = if (timelineChanged && !backgroundOwnsQueue) {
            val knownIds = previousQueue.mapTo(HashSet()) { it.id }
            player.mediaItemCount > previousQueue.size ||
                (0 until player.mediaItemCount).any { player.getMediaItemAt(it).mediaId !in knownIds }
        } else {
            false
        }
        // 后台 owner 直接修改 Media3，事件回传时同步完整队列；前台分批解析期间
        // 仍保留计划中的未加载歌曲，不能用临时只有首曲的时间线截断整个计划。
        val queue = if (backgroundOwnsQueue || hasNewTimelineItems ||
            (playerMediaId != null && previousQueue.none { it.id == playerMediaId })
        ) {
            queueMatchingPlayerTimeline(player, previousQueue)
        } else {
            previousQueue
        }
        if (queue !== previousQueue) state = state.copy(queue = queue)
        // 关键：trackId 以 player.currentMediaItem.mediaId 为权威源，不再相信 state.queue[index]。
        // 之前 phase-1/phase-2 期间（state.queue 还没追上 player 实际队列）会出现
        // "用 queue 里的旧 track.id 拉歌词、配上 player 实际在播的另一首" → 歌词不对。
        val queueLookup = queueLookupFor(player, queue)
        val index = queueLookup.currentIndex
        val track = queueLookup.currentTrack
        val authoritativeTrackId = playerMediaId ?: track?.id
        if (authoritativeTrackId != null && loadedLyricsFor != authoritativeTrackId) {
            loadedLyricsFor = authoritativeTrackId
            val targetTrackId = authoritativeTrackId
            val lyricTrack = track?.takeIf { it.id == targetTrackId }?.let {
                it.copy(durationMs = player.duration.takeIf { duration -> duration > 0L } ?: it.durationMs)
            } ?: player.currentMediaItem?.takeIf { it.mediaId == targetTrackId }?.let { item ->
                val restored = trackFromMediaItem(item)
                restored.copy(durationMs = player.duration.takeIf { it > 0L } ?: restored.durationMs)
            }
            // 用单调递增 token 而不是 trackId 做竞态保护 ——
            // A→B→A 切歌时 trackId 会回到 A，老的 A 拉取已经被新 B 覆盖（loadedLyricsFor=B），
            // 然后又被新 A 覆盖（loadedLyricsFor=A），此时如果用 trackId 比对，老的 A
            // 拉取（可能比新 A 拉取先到）会通过校验，把过期的（甚至来源不对的）lines 写入。
            // counter 唯一递增，每次发起 +1，回来时只有"当前最新"的 token 能写
            lyricsRequestSeq += 1
            val mySeq = lyricsRequestSeq
            lyricsJob?.cancel()
            currentLyricsRequest?.deferred?.cancel()
            val prefetched = nextLyricsRequest?.takeIf { it.matches(targetTrackId, lyricTrack) }
            if (prefetched != null) nextLyricsRequest = null
            // 预取已失败或没有结果时允许前台重新查询；正处于查询中的预取直接接管。
            val request = prefetched?.takeIf { pending ->
                pending.result == null || pending.result?.getOrNull()?.isNotEmpty() == true
            } ?: LyricsRequest(targetTrackId, lyricTrack, viewModelScope, repository)
            currentLyricsRequest = request
            val readyLines = request.lines
            state = state.copy(
                lyrics = readyLines.orEmpty(),
                isLyricsLoading = readyLines.isNullOrEmpty() && request.result == null,
            )
            if (request.result == null && readyLines.isNullOrEmpty()) {
                request.onPreview = { lines ->
                    if (lyricsRequestSeq == mySeq && currentLyricsRequest === request && loadedLyricsFor == targetTrackId) {
                        state = state.copy(lyrics = lines, isLyricsLoading = false)
                    }
                }
            }
            lyricsJob = viewModelScope.launch {
                val lyricResult = request.deferred.await()
                lyricResult.exceptionOrNull()?.let { err ->
                    DiagnosticsLogStore.record(
                        area = "lyrics",
                        event = "load_failed",
                        fields = mapOf(
                            "trackId" to targetTrackId,
                            "error" to err::class.java.simpleName,
                            "message" to err.message,
                        ),
                    )
                }
                val lines = request.lines.orEmpty()
                if (lyricsRequestSeq == mySeq && currentLyricsRequest === request && loadedLyricsFor == targetTrackId) {
                    DiagnosticsLogStore.record(
                        area = "lyrics",
                        event = "loaded",
                        fields = mapOf(
                            "trackId" to targetTrackId,
                            "lineCount" to lines.size,
                            "wordLineCount" to lines.count { it.chars.isNotEmpty() },
                            "rightAlignedLineCount" to lines.count { it.alignment == PipoLyricAlignment.End },
                            "tokenCount" to lines.sumOf { it.chars.size + it.companionLines.sumOf { companion -> companion.chars.size } },
                            "timingPartCount" to lines.sumOf {
                                it.chars.sumOf { char -> char.timingParts.size.coerceAtLeast(1) } +
                                    it.companionLines.sumOf { companion ->
                                        companion.chars.sumOf { char -> char.timingParts.size.coerceAtLeast(1) }
                                    }
                            },
                            "firstLineStartMs" to lines.firstOrNull()?.startMs,
                            "firstAudioStartMs" to lines.firstOrNull()?.let { LyricTiming.audioStartMs(it) },
                            "lastLineStartMs" to lines.lastOrNull()?.startMs,
                            "lastLineDurationMs" to lines.lastOrNull()?.durationMs,
                            "focusLeadMs" to LyricTiming.focusLeadMs(lines),
                            "companionLineCount" to lines.sumOf { it.companionLines.size },
                            // 慢词诊断：有多少主词 ≥1s（可能触发 emphasis 辉光）+ 最长词时长。
                            // 若 maxTokenDurationMs 远低于 1000，则这首歌本就没有慢词、看不到辉光属正常。
                            "longTokenCountGte1000" to lines.sumOf { line -> line.chars.count { it.durationMs >= 1000L } },
                            "maxTokenDurationMs" to (lines.flatMap { it.chars }.maxOfOrNull { it.durationMs } ?: 0L),
                        ),
                    )
                    state = state.copy(lyrics = lines, isLyricsLoading = false)
                }
            }
        }
        // 进度是高频字段 —— 每帧只写独立的 positionMs holder,不进 state。
        // A connected controller can still have an empty timeline during deferred cold
        // restore. Its default zero is not the saved song's actual playback position.
        if (playerMediaId != null || queue.isEmpty()) {
            positionMs = player.currentPosition.coerceAtLeast(0L)
        }
        lyricPlaybackSpeed = player.playbackParameters.speed

        val studioDisplay = studioDisplayTrack(authoritativeTrackId, positionMs)
        val newTitle = studioDisplay?.title ?: player.mediaMetadata.title?.toString() ?: track?.title.orEmpty()
        val newArtist = studioDisplay?.artist ?: player.mediaMetadata.artist?.toString() ?: track?.artist.orEmpty()
        val newAlbum = studioDisplay?.album ?: player.mediaMetadata.albumTitle?.toString() ?: track?.album.orEmpty()
        val newArtworkUrl = studioDisplay?.artworkUrl?.takeIf(String::isNotBlank)
            ?: player.mediaMetadata.artworkUri?.toString()?.takeIf(String::isNotBlank)
            ?: track?.artworkUrl?.takeIf(String::isNotBlank)
            ?: embeddedArtworkDataUri(authoritativeTrackId, player.mediaMetadata.artworkData)
        val newIsDolbyStream = PlaybackStreamLevels.isDolby(track?.streamCacheKey)
        // A fallback recording can retain the queue ID while the actual audio provider changes.
        val newProviderId = if (authoritativeTrackId == null || authoritativeTrackId.startsWith("studio-mixtape:")) null
            else player.currentMediaItem?.mediaMetadata?.let { PlayerMediaFactory.providerIdFrom(it) }
                ?: track?.takeIf { it.id == authoritativeTrackId }?.musicSource?.providerId
        val newIsPlaying = player.isPlaying
        val newDurationMs = player.duration.takeIf { it > 0 } ?: track?.durationMs ?: 0L
        val newIsLoading = resolvingPlayback || (
            player.playbackState == Player.STATE_BUFFERING &&
                player.playWhenReady &&
                player.mediaItemCount > 0
        )
        val newPlaybackMode = if (PlaybackSessionClock.ownsExternalTimeline) {
            when {
                player.shuffleModeEnabled -> PlaybackQueueMode.ShufflePlay
                player.repeatMode == Player.REPEAT_MODE_ONE -> PlaybackQueueMode.SingleLoop
                player.repeatMode == Player.REPEAT_MODE_ALL -> BackgroundAgentContinuation.playbackMode()
                    ?: RestoredPlaybackQueue.savedMode()
                    ?: PlaybackQueueMode.PlaylistLoop
                else -> PlaybackQueueMode.OrderOnce
            }
        } else BackgroundAgentContinuation.playbackMode() ?: state.playbackMode
        // 仅当元数据真正变化时才替换 state —— 避免 30Hz 进度推进每帧重建 PlayerUiState、
        // 触发顶层 shell 与播放页全树重组。这里只比标量 / 字符串(不碰 queue / lyrics 大列表)。
        if (
            state.currentIndex != index ||
            state.title != newTitle ||
            state.artist != newArtist ||
            state.album != newAlbum ||
            state.currentTrackId != authoritativeTrackId ||
            state.artworkUrl != newArtworkUrl ||
            state.isDolbyStream != newIsDolbyStream ||
            state.sourceProviderId != newProviderId ||
            state.isPlaying != newIsPlaying ||
            state.durationMs != newDurationMs ||
            !state.isReady ||
            state.isLoading != newIsLoading ||
            state.playbackMode != newPlaybackMode
        ) {
            state = state.copy(
                currentIndex = index,
                title = newTitle,
                artist = newArtist,
                album = newAlbum,
                currentTrackId = authoritativeTrackId,
                artworkUrl = newArtworkUrl,
                isDolbyStream = newIsDolbyStream,
                sourceProviderId = newProviderId,
                isPlaying = newIsPlaying,
                durationMs = newDurationMs,
                isReady = true,
                isLoading = newIsLoading,
                playbackMode = newPlaybackMode,
            )
        }
        // 续杯：current 后剩 < 阈值时调一次 fetchMore
        maybeExtendQueue()
        maybePrepareAutoMix(player)
        // 节流持久化：杀掉冷启动黑屏 + 跳到 playlist[0] 的尴尬
        if (!MixedPlayback.active && queue.isNotEmpty() && playerMediaId != null && !RestoredPlaybackQueue.saveIfCurrent() &&
            !BackgroundAgentContinuation.isActive()) {
            lastPlaybackStore.saveThrottled(queue, index, positionMs)
        }
    }

    private fun maybePrepareAutoMix(player: Player) {
        maybePrefetchNextLyrics(player)
        maybePrefetchNextArtwork(player)
        if (player.currentMediaItem?.mediaId?.startsWith("studio-mixtape:") == true) return
        maybePrewarmNextTrack(player)
        maybePrefetchAutoMixFeatures(player)
    }

    /** 歌词先于结构分析就绪时，用人声起音在各平台候选里重选对得最准的一份。 */
    private fun refineLyricsAlignment(trackId: String) {
        // 成品歌词已经按各原曲映射到混剪时钟，不能再用单曲校准覆盖。
        if (trackId.startsWith("studio-mixtape:")) return
        val request = listOfNotNull(currentLyricsRequest, nextLyricsRequest)
            .firstOrNull { it.trackId == trackId } ?: return
        viewModelScope.launch {
            if (request.deferred.await().getOrNull().isNullOrEmpty()) return@launch
            val refined = runCatching { repository.refineLyricsAlignment(trackId) }.getOrNull()
                ?.takeIf { it.isNotEmpty() } ?: return@launch
            request.refined = refined
            DjLyricRepeats.put(trackId, refined)
            PipoGraph.trackStructureStore.putLyrics(trackId, refined)
            if (currentLyricsRequest === request && loadedLyricsFor == trackId && !state.isLyricsLoading) {
                state = state.copy(lyrics = refined)
            }
        }
    }

    private fun maybePrefetchNextLyrics(player: Player) {
        val nextTrack = nextTrackFor(player)
        val pending = nextLyricsRequest
        if (pending != null && (nextTrack == null || !pending.matches(nextTrack.id, nextTrack))) {
            pending.deferred.cancel()
            nextLyricsRequest = null
        }
        if (!player.isPlaying || nextTrack == null || nextLyricsRequest != null ||
            currentLyricsRequest?.matches(nextTrack.id, nextTrack) == true
        ) return

        // 与封面一样在开始播放后预取，不等待音频预热的播放进度门槛。
        nextLyricsRequest = LyricsRequest(nextTrack.id, nextTrack, viewModelScope, repository)
    }

    private fun maybePrefetchNextArtwork(player: Player) {
        val nextTrack = nextTrackFor(player)
        // 与 PlayerMediaFactory 的 artworkUri 一致，避免 http/https 分占缓存。
        val url = nextTrack?.artworkUrl?.takeIf { it.isNotBlank() }?.let {
            if (it.startsWith("http://")) it.replaceFirst("http://", "https://") else it
        }
        val key = if (nextTrack != null && url != null) nextTrack.id to url else null
        if (key != nextArtworkPrefetchKey) {
            nextArtworkPrefetchJob?.cancel()
            nextArtworkPrefetchJob = null
            nextArtworkPrefetchKey = key
            nextArtworkPrefetched = false
            nextArtworkRetryAtMs = 0L
        }
        if (!player.isPlaying || key == null || nextArtworkPrefetched ||
            nextArtworkPrefetchJob?.isActive == true || SystemClock.elapsedRealtime() < nextArtworkRetryAtMs
        ) return

        // 开始播放就准备下一张图，独立于音频的 55% / 90 秒门槛；不等待图片再播放。
        nextArtworkPrefetchJob = viewModelScope.launch {
            val completed = try {
                withTimeoutOrNull(15_000L) {
                    val loader = Coil.imageLoader(appContext)
                    // 先缓存大封面，再从同一磁盘条目解码玻璃背景和迷你播放器缩略图。
                    for (sizePx in listOf(960, 448, 160)) {
                        val result = loader.execute(coverImageRequest(appContext, key.second, sizePx))
                        if (result !is SuccessResult) return@withTimeoutOrNull false
                    }
                    true
                } == true
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                false
            }
            if (nextArtworkPrefetchKey == key) {
                nextArtworkPrefetched = completed
                if (!completed) nextArtworkRetryAtMs = SystemClock.elapsedRealtime() + 30_000L
            }
        }
    }

    private fun maybePrewarmNextTrack(player: Player) {
        if (!player.isPlaying) return
        // Service 持有唯一可信的主 Player 快照；UI 只用 gate 决定是否允许发起网络工作。
        if (!PlaybackPreparationGate.canSeedNextTrack()) return
        val durationMs = player.duration.takeIf { it > 0 } ?: state.durationMs
        if (durationMs <= 0L) return
        val currentPositionMs = player.currentPosition.coerceAtLeast(0L)
        val remainingMs = (durationMs - currentPositionMs).coerceAtLeast(0L)
        val regularWindow = currentPositionMs >= (durationMs * PREWARM_AFTER_PROGRESS).toLong() ||
            remainingMs <= PREWARM_WHEN_REMAINING_MS
        if (!regularWindow && (currentPositionMs < EARLY_PREWARM_AFTER_MS || DjMode.current()?.stationId != null ||
                player.currentMediaItem?.mediaId?.startsWith("studio-mixtape:") == true)
        ) return
        val nextTrack = nextTrackFor(player) ?: return
        val now = SystemClock.elapsedRealtime()
        prewarmFailureBackoffUntilMs[nextTrack.id]?.let { until ->
            if (now < until) return
            prewarmFailureBackoffUntilMs.remove(nextTrack.id)
        }
        val nextKey = prewarmKey(nextTrack)
        if (nextKey in prewarmedNextKeys || nextKey == prewarmingNextKey || nextKey == prewarmingResolvedKey) return
        if (!regularWindow) {
            // 提前预热仅用不计费网络，且缓冲必须已达到整曲下载的水位。
            if (!PlaybackPreparationGate.canFillNextTrack() || now < nextEarlyPrewarmNetworkCheckAtMs) return
            val network = appContext.getSystemService(ConnectivityManager::class.java)
            if (network?.isActiveNetworkMetered != false) {
                nextEarlyPrewarmNetworkCheckAtMs = now + EARLY_PREWARM_NETWORK_RECHECK_MS
                return
            }
        }

        nextPrewarmJob?.cancel()
        nextTrackPrewarmer.cancel(NextTrackPrewarmPriority.NEAR)
        prewarmingNextKey = nextKey
        prewarmingResolvedKey = null
        val queueVersion = PlaybackSessionClock.currentQueueVersion()
        nextPrewarmJob = viewModelScope.launch {
            val verifiedKey = verifiedMixtapeAudioTrack(nextTrack.id)?.streamCacheKey
            val playable = resolvedPrewarmTrack
                ?.takeIf {
                    resolvedPrewarmTrackId == nextTrack.id && it.streamUrl.isNotBlank() &&
                        (verifiedKey == null || it.streamCacheKey == verifiedKey)
                }
                ?: refreshTrackForPrewarm(nextTrack, queueVersion)?.also { refreshed ->
                    resolvedPrewarmTrackId = nextTrack.id
                    resolvedPrewarmTrack = refreshed
                }
                ?: run {
                if (isPrewarmRequestCurrent(queueVersion, nextKey, nextKey)) {
                    deferNextPrewarm(nextTrack.id)
                }
                if (prewarmingNextKey == nextKey) prewarmingNextKey = null
                return@launch
            }
            val playableKey = prewarmKey(playable)
            prewarmingResolvedKey = playableKey
            when (nextTrackPrewarmer.prewarm(playable, NextTrackPrewarmPriority.NEAR)) {
                NextTrackPrewarmOutcome.FULL -> {
                    if (isPrewarmRequestCurrent(queueVersion, nextKey, playableKey)) {
                        prewarmedNextKeys = setOf(nextKey, playableKey)
                        prewarmFailureBackoffUntilMs.remove(playable.id)
                    }
                }
                // 远曲头段已就绪或等待整曲水位超时，后续仍可在水位充足时补齐。
                NextTrackPrewarmOutcome.SEEDED -> Unit
                NextTrackPrewarmOutcome.FAILED -> {
                    if (isPrewarmRequestCurrent(queueVersion, nextKey, playableKey)) {
                        resolvedPrewarmTrackId = null
                        resolvedPrewarmTrack = null
                        deferNextPrewarm(playable.id)
                    }
                }
                NextTrackPrewarmOutcome.YIELDED,
                NextTrackPrewarmOutcome.DEFERRED -> Unit
            }
            if (prewarmingNextKey == nextKey) {
                prewarmingNextKey = null
                prewarmingResolvedKey = null
            }
        }
    }

    private fun deferNextPrewarm(trackId: String) {
        // 曲尾固定退避 20 秒可能错过最后一次预热。仅当前曲缓冲充足时把重试提前到剩约 13 秒，
        // 再失败就正常退避。真正发起时仍会重查队列、播放状态和带宽水位。
        val playback = PlaybackPreparationGate.snapshots.value
        val delayMs = if (!DjMode.isActive() && playback.canSeedNextTrack &&
            playback.remainingMs >= PREWARM_RETRY_LEAD_MS + PREWARM_MIN_BACKOFF_MS
        ) minOf(PREWARM_FAILURE_BACKOFF_MS, playback.remainingMs - PREWARM_RETRY_LEAD_MS)
        else PREWARM_FAILURE_BACKOFF_MS
        prewarmFailureBackoffUntilMs[trackId] = SystemClock.elapsedRealtime() + delayMs
    }

    private fun isPrewarmRequestCurrent(
        queueVersion: Long,
        requestedKey: String,
        playableKey: String,
    ): Boolean {
        if (!PlaybackSessionClock.isCurrent(queueVersion)) return false
        val live = controller ?: return false
        val currentNext = nextTrackFor(live) ?: return false
        val currentKey = prewarmKey(currentNext)
        return currentKey == requestedKey || currentKey == playableKey
    }

    private suspend fun refreshTrackForPrewarm(track: NativeTrack, queueVersion: Long): NativeTrack? {
        val verifiedKey = verifiedMixtapeAudioTrack(track.id)?.streamCacheKey
        if (verifiedKey != null && track.streamCacheKey == verifiedKey && track.streamUrl.isNotBlank()) return track
        val refreshed = track.takeIf(NativeTrack::canResolveAudio)
            ?.let { playableTrack -> fetchPlayable(playableTrack)?.let { resolved -> track.withPlayable(resolved) } }
            ?: track.takeIf { verifiedKey == null && it.streamUrl.isNotBlank() }
            ?: return null
        if (!PlaybackSessionClock.isCurrent(queueVersion)) return null
        val player = controller ?: return refreshed
        if (nextTrackFor(player)?.id != track.id) return null
        if (CrossfadeController.protectsMediaItem(track.id)) return refreshed
        val itemIndex = player.indexOfMediaId(refreshed.id) ?: return refreshed
        val queueIndex = state.queue.indexOfFirst { it.id == refreshed.id }
        if (queueIndex >= 0 && state.queue[queueIndex].streamUrl != refreshed.streamUrl) {
            val nextQueue = state.queue.toMutableList().apply { set(queueIndex, refreshed) }
            state = state.copy(queue = nextQueue)
        }
        if (itemIndex != player.currentMediaItemIndex) {
            val replacement = if (queueIndex >= 0) {
                toMediaItem(refreshed, state.queue, queueIndex)
            } else {
                toMediaItem(refreshed)
            }
            runCatching { player.replaceMediaItem(itemIndex, replacement) }
        }
        return refreshed
    }

    private fun maybePrefetchAutoMixFeatures(player: Player) {
        if (!player.isPlaying) return
        // There is no Apple URI in ExoPlayer. We still need the native song's safe tail.
        val appleNext = player.currentMediaItem?.mediaId?.let(MixedPlayback::needsTailAnalysis) == true &&
            repository.settings.value.smartSeamlessPlayback
        if (!appleNext && player.mediaItemCount <= 1) return
        if (!PlaybackPreparationGate.canSeedNextTrack()) return
        val queueVersion = PlaybackSessionClock.currentQueueVersion()
        val lookahead = if (appleNext) listOfNotNull(player.currentMediaItem?.let(::trackFromMediaItem))
            else autoMixLookaheadTracks(player)
        val targets = lookahead.filter { track ->
            val now = SystemClock.elapsedRealtime()
            // 全平台都分析：已有播放地址的直接用；没有地址时只有网易曲能就地取址。
            // 结构分析也走这条链：特征已在持久缓存但本进程还没加载结构时同样要补。
            (featuresStore.get(track.id) == null || structureStore.structure(track.id) == null) &&
                (track.streamUrl.isNotBlank() || track.neteaseId != null) &&
                autoMixFeatureBackoffUntilMs[track.id]?.let { now < it } != true
        }
        if (targets.isEmpty()) return

        val key = targets.joinToString("|") { "${it.id}:${it.streamUrl}" }
        if (autoMixFeatureJob?.isActive == true || key == autoMixFeatureKey) return
        autoMixFeatureKey = key
        autoMixFeatureJob = viewModelScope.launch {
            try {
                for (target in targets) {
                    if (!isAutoMixFeatureRequestCurrent(queueVersion, target.id) ||
                        !PlaybackPreparationGate.canSeedNextTrack()
                    ) break
                    if (featuresStore.get(target.id) != null && structureStore.structure(target.id) != null) continue
                    val analysisId = AudioAnalysisIds.forTrack(target)
                    var resolved = target.streamUrl.takeIf { it.isNotBlank() }
                        ?.let { url ->
                            PlaybackUrlResolver.ResolvedPlaybackUrl(
                                url = url,
                                cacheKey = PlaybackCacheKeys.forTrack(target) ?: url,
                            )
                    }
                    if (resolved == null) {
                        val neteaseId = target.neteaseId ?: continue
                        if (!PlaybackPreparationGate.canSeedNextTrack()) break
                        val fetched = if (verifiedMixtapeAudioTrack(target.id) != null) {
                            fetchPlayable(target)
                        } else {
                            fetchPlayable(neteaseId)
                        }
                        if (fetched == null) {
                            if (isAutoMixFeatureRequestCurrent(queueVersion, target.id) &&
                                PlaybackPreparationGate.canSeedNextTrack()
                            ) {
                                armAutoMixFeatureBackoff(target.id)
                            }
                            continue
                        }
                        resolved = fetched
                    }
                    val playable = resolved ?: continue
                    if (!PlaybackPreparationGate.canSeedNextTrack()) break
                    val cachedFeatures = featuresStore.get(target.id)
                    val features = cachedFeatures ?: withTimeoutOrNull(AUTO_MIX_FEATURE_TIMEOUT_MS) {
                        runCatching { repository.audioFeatures(analysisId, playable.url, playable.cacheKey) }.getOrNull()
                    }
                    // 结构分析复用刚从播放缓存读出的同一份音频，只多一次解码；失败不影响特征链，
                    // 但要退避，避免每次进度刷新都重新整曲解码。
                    if (features != null &&
                        structureStore.structure(target.id) == null &&
                        PlaybackPreparationGate.canSeedNextTrack()
                    ) {
                        val structure = withTimeoutOrNull(AUTO_MIX_FEATURE_TIMEOUT_MS) {
                            runCatching { repository.audioStructure(analysisId, playable.url, playable.cacheKey) }.getOrNull()
                        }
                        if (structure == null && isAutoMixFeatureRequestCurrent(queueVersion, target.id)) {
                            armAutoMixFeatureBackoff(target.id)
                        }
                        structure?.takeIf { isAutoMixFeatureRequestCurrent(queueVersion, target.id) }?.let { structure ->
                            structureStore.putStructure(target.id, structure)
                            refineLyricsAlignment(target.id)
                            DiagnosticsLogStore.record(
                                area = "automix",
                                event = "structure_ready",
                                fields = trackFields(target) + mapOf(
                                    "bpm" to structure.bpm,
                                    "beats" to structure.beats.size,
                                    "bars" to structure.barCount,
                                    "sections" to structure.sections.size,
                                    "key" to structure.key,
                                    "minor" to structure.minor,
                                    "downbeatConfidence" to "%.2f".format(structure.downbeatConfidence),
                                ),
                            )
                        }
                    }
                    if (cachedFeatures != null) continue
                    if (features != null &&
                        PlaybackPreparationGate.canSeedNextTrack() &&
                        isAutoMixFeatureRequestCurrent(queueVersion, target.id)
                    ) {
                        featuresStore.put(target.id, features)
                        autoMixFeatureBackoffUntilMs.remove(target.id)
                        if (target.streamUrl != playable.url || target.streamCacheKey != playable.cacheKey) {
                            updateResolvedAutoMixTrack(target, playable)
                        }
                        DiagnosticsLogStore.record(
                            area = "automix",
                            event = "features_ready",
                            fields = trackFields(target) + mapOf(
                                "bpm" to features.bpm,
                                "bpmConfidence" to "%.2f".format(features.bpmConfidence),
                                "headSilenceS" to "%.2f".format(features.headSilenceS),
                                "tailSilenceS" to "%.2f".format(features.tailSilenceS),
                                "featureDurationMs" to (features.durationS * 1000).toLong(),
                                "metadataDurationMs" to target.durationMs,
                            ),
                        )
                    } else if (PlaybackPreparationGate.canSeedNextTrack() &&
                        isAutoMixFeatureRequestCurrent(queueVersion, target.id)
                    ) {
                        armAutoMixFeatureBackoff(target.id)
                    }
                }
            } finally {
                if (autoMixFeatureKey == key) autoMixFeatureKey = null
            }
        }
    }

    private fun isAutoMixFeatureRequestCurrent(queueVersion: Long, trackId: String): Boolean =
        PlaybackSessionClock.isCurrent(queueVersion) && state.queue.any { it.id == trackId }

    private fun autoMixLookaheadTracks(player: Player): List<NativeTrack> {
        val queue = state.queue
        if (queue.isEmpty()) return emptyList()
        val currentIndex = queueLookupFor(player, queue).navigationIndex
        // 不计费网络下把整条队列（有上限）都提前分析好，切歌时节拍/乐句数据已就绪；
        // 计费网络只看近处几首，避免为可能被跳过的歌下载整曲。
        val unmetered = appContext.getSystemService(ConnectivityManager::class.java)
            ?.isActiveNetworkMetered == false
        val lookahead = if (unmetered) AUTO_MIX_UNMETERED_LOOKAHEAD else AUTO_MIX_FEATURE_LOOKAHEAD
        return (0..lookahead).mapNotNull { offset ->
            val idx = offsetTargetIndex(currentIndex, queue.size, offset) ?: return@mapNotNull null
            queue.getOrNull(idx)
        }.distinctBy { it.id }
    }

    private fun updateResolvedAutoMixTrack(
        track: NativeTrack,
        resolved: PlaybackUrlResolver.ResolvedPlaybackUrl,
    ) {
        if (CrossfadeController.protectsMediaItem(track.id)) return
        val live = controller ?: return
        val queueIndex = state.queue.indexOfFirst { it.id == track.id }
        if (
            queueIndex < 0 ||
            (state.queue[queueIndex].streamUrl == resolved.url &&
                state.queue[queueIndex].streamCacheKey == resolved.cacheKey)
        ) return
        val updated = state.queue[queueIndex].withPlayable(resolved)
        val nextQueue = state.queue.toMutableList().apply { set(queueIndex, updated) }
        state = state.copy(queue = nextQueue)
        val itemIndex = live.indexOfMediaId(track.id) ?: return
        if (itemIndex != live.currentMediaItemIndex) {
            runCatching {
                live.replaceMediaItem(itemIndex, toMediaItem(updated, nextQueue, queueIndex))
            }
        }
    }

    private fun armAutoMixFeatureBackoff(trackId: String) {
        autoMixFeatureBackoffUntilMs[trackId] =
            SystemClock.elapsedRealtime() + AUTO_MIX_FEATURE_FAILURE_BACKOFF_MS
    }

    private fun nextTrackFor(player: Player): NativeTrack? {
        val queue = state.queue
        if (queue.size < 2) return null
        return queueLookupFor(player, queue).nextTrack
    }

    private fun prewarmKey(track: NativeTrack): String =
        "${track.id}:${track.streamUrl}:${track.streamCacheKey.orEmpty()}"

    private fun applyPlaybackMode(player: Player) {
        if (MixedPlayback.active) return
        player.repeatMode = when (state.playbackMode) {
            PlaybackQueueMode.OrderOnce -> Player.REPEAT_MODE_OFF
            PlaybackQueueMode.SingleLoop -> Player.REPEAT_MODE_ONE
            PlaybackQueueMode.PlaylistLoop,
            PlaybackQueueMode.ShufflePlay,
            PlaybackQueueMode.AiRadio -> Player.REPEAT_MODE_ALL
        }
    }

    private fun offsetTargetIndex(currentIdx: Int, count: Int, offset: Int): Int? {
        if (count <= 0) return null
        val raw = currentIdx + offset
        if (state.playbackMode != PlaybackQueueMode.OrderOnce) {
            return Math.floorMod(raw, count)
        }
        return raw.takeIf { it in 0 until count }
    }

    private fun recordAutoWrapPlaybackPreserved(mediaItem: androidx.media3.common.MediaItem?) {
        val player = controller ?: return
        val queue = state.queue
        if (state.playbackMode != PlaybackQueueMode.AiRadio) return
        if (!player.playWhenReady || queue.size <= 1) return
        val previousIndex = state.currentIndex
        val newIndex = queue.indexOfFirst { it.id == mediaItem?.mediaId }
        if (newIndex != 0) return
        val tailWindowStart = (queue.lastIndex - extendThreshold).coerceAtLeast(0)
        if (previousIndex < tailWindowStart) return
        DiagnosticsLogStore.record(
            area = "queue",
            event = "ai_radio_auto_wrap_playback_preserved",
            fields = mapOf(
                "queueSize" to state.queue.size,
                "previousIndex" to previousIndex,
                "currentIndex" to newIndex,
                "mediaItemCount" to player.mediaItemCount,
                "playbackMode" to state.playbackMode.name,
                "mediaId" to mediaItem?.mediaId,
                "title" to mediaItem?.mediaMetadata?.title?.toString(),
            ),
        )
    }

    private fun queueExtendDiagFields(
        trigger: String,
        queueSnapshot: List<NativeTrack>,
        remaining: Int,
    ): Map<String, Any?> =
        mapOf(
            "trigger" to trigger,
            "queueSize" to queueSnapshot.size,
            "currentIndex" to state.currentIndex,
            "remaining" to remaining,
            "threshold" to extendThreshold,
            "playbackMode" to state.playbackMode.name,
        )

    private fun continuousSourceKind(source: ContinuousQueueSource): String =
        when {
            source === defaultContinuousSource -> "default"
            !source.permitsDefaultFallback() -> "agent_strict"
            else -> "agent"
        }

    private fun recordQueueExtendSkip(
        trigger: String,
        reason: String,
        queueSnapshot: List<NativeTrack>,
        remaining: Int,
        extra: Map<String, Any?> = emptyMap(),
    ) {
        val now = SystemClock.elapsedRealtime()
        val key = "$trigger:$reason:${state.currentIndex}:${queueSnapshot.size}"
        if (queueExtendSkipDiagKey == key && now - queueExtendSkipDiagAtMs < QUEUE_EXTEND_SKIP_LOG_THROTTLE_MS) {
            return
        }
        queueExtendSkipDiagKey = key
        queueExtendSkipDiagAtMs = now
        DiagnosticsLogStore.record(
            area = "queue",
            event = "queue_extend_skip",
            fields = queueExtendDiagFields(trigger, queueSnapshot, remaining) + mapOf("reason" to reason) + extra,
        )
    }

    private fun recordQueueExtendFailure(
        trigger: String,
        stage: String,
        queueSnapshot: List<NativeTrack>,
        remaining: Int,
        error: Exception? = null,
        extra: Map<String, Any?> = emptyMap(),
    ) {
        DiagnosticsLogStore.record(
            area = "queue",
            event = "queue_extend_failed",
            fields = queueExtendDiagFields(trigger, queueSnapshot, remaining) + mapOf(
                "stage" to stage,
                "error" to error?.javaClass?.simpleName,
                "message" to error?.message?.take(160),
            ) + extra,
        )
    }

    private fun recordQueueExtendAbort(
        trigger: String,
        reason: String,
        queueSnapshot: List<NativeTrack>,
        remaining: Int,
    ) {
        DiagnosticsLogStore.record(
            area = "queue",
            event = "queue_extend_aborted",
            fields = queueExtendDiagFields(trigger, queueSnapshot, remaining) + mapOf("reason" to reason),
        )
    }

    private suspend fun adoptRadioCandidates(
        player: Player, queue: List<NativeTrack>, source: ContinuousQueueSource,
        candidates: List<NativeTrack>, exclusions: QueueContinuationExclusions, generation: Int,
    ): Boolean {
        if (!MixedPlayback.eligible(queue)) return false
        val index = currentQueueIndexFor(player, queue)
        return MixedPlayback.adoptRadio(appContext, queue, index,
            source.takeUnless { it === defaultContinuousSource }, candidates, exclusions) {
            controller === player && !BackgroundAgentContinuation.isActive() &&
                state.playbackMode == PlaybackQueueMode.AiRadio && isQueueExtendStillCurrent(generation, source, queue)
        }
    }

    private fun maybeExtendQueue(trigger: String = "sync", logSkips: Boolean = false) {
        if (MixedPlayback.active) return
        handoffHomeContinuationIfNeeded()
        val queueSnapshot = state.queue
        if (queueSnapshot.isEmpty()) return
        val remaining = queueSnapshot.size - state.currentIndex - 1
        if (BackgroundAgentContinuation.isActive()) {
            if (logSkips) {
                recordQueueExtendSkip(
                    trigger = trigger,
                    reason = "background_agent_continuation_active",
                    queueSnapshot = queueSnapshot,
                    remaining = remaining,
                )
            }
            return
        }
        val sourceSnapshot = continuousSource
        // A progressive home batch is already recommended/logged. Only queue contents
        // and explicit removals exclude it; recommendation history must not discard it.
        val available = sourceSnapshot?.pendingTracks().orEmpty()
        val pending = if (available.isEmpty()) emptyList() else filterQueueRecommendationCandidates(
            available, queueRecommendationExclusions(queueSnapshot, recentTrackIds = emptySet()),
        )
        if (remaining > extendThreshold && pending.isEmpty()) return
        if (fetchingMore) {
            if (logSkips) {
                recordQueueExtendSkip(
                    trigger = trigger,
                    reason = "fetching_more",
                    queueSnapshot = queueSnapshot,
                    remaining = remaining,
                )
            }
            return
        }
        if (sourceSnapshot == null) {
            if (logSkips) {
                recordQueueExtendSkip(
                    trigger = trigger,
                    reason = "no_continuous_source",
                    queueSnapshot = queueSnapshot,
                    remaining = remaining,
                )
            }
            return
        }
        // 手动跳到队尾时先让主曲完成缓冲。补歌会召回曲库并解析一批 URL，
        // 不能在 seek 的同步回调里与主曲抢资源；后续播放事件/进度同步会重试。
        val player = controller ?: return
        if (resolvingPlayback || !player.isPlaying || player.playbackState != Player.STATE_READY ||
            !PlaybackPreparationGate.canSeedNextTrack()
        ) return
        val now = SystemClock.elapsedRealtime()
        if (now < queueExtendBackoffUntilMs && (pending.isEmpty() || lastQueueExtendHadPending)) {
            if (logSkips) {
                recordQueueExtendSkip(
                    trigger = trigger,
                    reason = "backoff",
                    queueSnapshot = queueSnapshot,
                    remaining = remaining,
                    extra = mapOf("backoffRemainingMs" to (queueExtendBackoffUntilMs - now)),
                )
            }
            return
        }
        val mediaCountSnapshot = controller?.mediaItemCount ?: run {
            if (logSkips) {
                recordQueueExtendSkip(
                    trigger = trigger,
                    reason = "controller_missing",
                    queueSnapshot = queueSnapshot,
                    remaining = remaining,
                )
            }
            return
        }
        if (mediaCountSnapshot < queueSnapshot.size) {
            if (logSkips) {
                recordQueueExtendSkip(
                    trigger = trigger,
                    reason = "timeline_not_ready",
                    queueSnapshot = queueSnapshot,
                    remaining = remaining,
                    extra = mapOf("mediaItemCount" to mediaCountSnapshot),
                )
            }
            return
        }
        val gen = playGen
        fetchingMore = true
        lastQueueExtendHadPending = pending.isNotEmpty()
        DiagnosticsLogStore.record(
            area = "queue",
            event = "queue_extend_start",
            fields = queueExtendDiagFields(trigger, queueSnapshot, remaining) + mapOf(
                "source" to continuousSourceKind(sourceSnapshot),
                "mediaItemCount" to mediaCountSnapshot,
                "pendingBatch" to pending.isNotEmpty(),
            ),
        )
        viewModelScope.launch {
            try {
                val timelineQueue = queueMatchingPlayerTimeline(player, queueSnapshot)
                val initialExclusions = if (pending.isNotEmpty())
                    queueRecommendationExclusions(timelineQueue, recentTrackIds = emptySet())
                else queueRecommendationExclusions(timelineQueue)
                val more = try {
                    pending.ifEmpty { sourceSnapshot.fetchMore(initialExclusions) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    recordQueueExtendFailure(trigger, "fetch_more_exception", queueSnapshot, remaining, e)
                    armQueueExtendBackoff()
                    return@launch
                }
                if (!isQueueExtendStillCurrent(gen, sourceSnapshot, queueSnapshot)) {
                    recordQueueExtendAbort(trigger, "stale_after_fetch", queueSnapshot, remaining)
                    return@launch
                }
                if (more.isEmpty()) {
                    // 对话/首页的受约束来源暂时耗尽时保留原意图，稍后在同一范围重试。
                    // 清掉来源会让再次开启 AI 续播时退回通用推荐，丢失本轮对话条件。
                    if (!sourceSnapshot.permitsDefaultFallback()) {
                        recordQueueExtendFailure(trigger, "scoped_source_empty", queueSnapshot, remaining)
                        armQueueExtendBackoff()
                        return@launch
                    }
                    // source 跑空：开放推荐可回退到 RecommendEngine 保持电台在线；精确目录 source
                    // 明确禁止降级，宁可停止补歌并循环已核验队列，也不能混入作品外曲目。
                    val fallback = defaultContinuousSource.takeIf {
                        sourceSnapshot.permitsDefaultFallback() &&
                        state.playbackMode == PlaybackQueueMode.AiRadio && sourceSnapshot !== defaultContinuousSource
                    }
                    if (continuousSource === sourceSnapshot) {
                        continuousSource = fallback
                    }
                    if (lastAgentContinuousSource === sourceSnapshot) {
                        lastAgentContinuousSource = null
                    }
                    DiagnosticsLogStore.record(
                        area = "queue",
                        event = if (fallback != null) "continuous_source_fallback_default" else "continuous_source_exhausted",
                        fields = queueExtendDiagFields(trigger, queueSnapshot, remaining) + mapOf(
                            "mode" to state.playbackMode.name,
                            "source" to continuousSourceKind(sourceSnapshot),
                        ),
                    )
                    resetQueueExtendBackoff()
                    return@launch
                }
                if (adoptRadioCandidates(player, timelineQueue, sourceSnapshot, more, initialExclusions, gen)) return@launch
                if (MixedPlayback.active || !isQueueExtendStillCurrent(gen, sourceSnapshot, queueSnapshot)) return@launch
                val playable = try {
                    resolvePlayableQueue(more).filter { it.streamUrl.isNotBlank() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    recordQueueExtendFailure(trigger, "resolve_exception", queueSnapshot, remaining, e)
                    armQueueExtendBackoff()
                    return@launch
                }
                val resolved = playable.filter(sourceSnapshot::acceptsResolved)
                if (!isQueueExtendStillCurrent(gen, sourceSnapshot, queueSnapshot)) {
                    recordQueueExtendAbort(trigger, "stale_after_resolve", queueSnapshot, remaining)
                    return@launch
                }
                if (resolved.isEmpty()) {
                    if (playable.isNotEmpty() && !sourceSnapshot.permitsDefaultFallback()) {
                        DiagnosticsLogStore.record(
                            area = "queue",
                            event = "continuous_source_guard_exhausted",
                            fields = queueExtendDiagFields(trigger, queueSnapshot, remaining) + mapOf(
                                "source" to continuousSourceKind(sourceSnapshot),
                                "candidateCount" to more.size,
                                "playableCount" to playable.size,
                            ),
                        )
                        armQueueExtendBackoff()
                        return@launch
                    }
                    recordQueueExtendFailure(trigger, "resolved_empty", queueSnapshot, remaining)
                    armQueueExtendBackoff()
                    return@launch
                }
                val currentQueue = state.queue
                val append = selectQueueRecommendationAppend(
                    candidates = resolved,
                    currentQueue = currentQueue,
                    excludedIdsBeforeFetch = initialExclusions.neteaseIds,
                    trigger = trigger,
                    queueSnapshot = queueSnapshot,
                    remaining = remaining,
                )
                if (append.isEmpty()) {
                    recordQueueExtendFailure(
                        trigger = trigger,
                        stage = "append_empty_after_filter",
                        queueSnapshot = queueSnapshot,
                        remaining = remaining,
                        extra = mapOf(
                            "candidateCount" to more.size,
                            "resolvedCount" to resolved.size,
                            "source" to continuousSourceKind(sourceSnapshot),
                        ),
                    )
                    armQueueExtendBackoff()
                    return@launch
                }
                if (BackgroundAgentContinuation.isActive()) return@launch
                val live = controller ?: return@launch
                if (live.mediaItemCount < currentQueue.size) {
                    recordQueueExtendAbort(
                        trigger = trigger,
                        reason = "timeline_shrank_before_append",
                        queueSnapshot = queueSnapshot,
                        remaining = remaining,
                    )
                    return@launch
                }
                // DJ 续播源已按调性/速度/能量/语种块排好 set，不再按单一特征重排。
                val djOrdered = sourceSnapshot is DjContinuousSource && DjMode.isActive()
                val smartAppend = if (pending.isNotEmpty() || djOrdered) append else planAgentAppendForSmartMix(currentQueue, append)
                val plannedQueue = currentQueue + smartAppend
                val queueVersion = PlaybackSessionClock.bump("queue_extend_append")
                state = state.copy(queue = plannedQueue)
                live.addMediaItems(toMediaItems(smartAppend, plannedQueue))
                rememberQueueRecommendations(smartAppend)
                DiagnosticsLogStore.record(
                    area = "playback_orchestrator",
                    event = "queue_commit",
                    fields = mapOf(
                        "requestId" to "queue_extend",
                        "queueVersion" to queueVersion,
                        "operation" to QueueOperation.AppendQueue.name,
                        "slotCount" to plannedQueue.size,
                        "lockedCount" to 1,
                        "mixMode" to "Smart",
                        "transitionFeel" to "Natural",
                        "smoothnessAvg" to "1.000",
                        "hardPassed" to true,
                        "accepted" to true,
                        "reordered" to (smartAppend.map { it.id } != append.map { it.id }),
                        "appendCount" to smartAppend.size,
                    ) + appendedTrackFields(smartAppend),
                )
                scheduleTransitionPrepare(
                    CommittedQueuePlan.snapshot(
                        sessionId = PlaybackSessionClock.sessionId,
                        queueVersion = queueVersion,
                        requestId = "queue_extend",
                        operation = QueueOperation.AppendQueue,
                        sourceUserText = "queue_extend_append",
                        tracks = plannedQueue,
                        continuous = sourceSnapshot,
                    ),
                )
                maybePrepareAutoMix(live)
                resetQueueExtendBackoff()
            } finally {
                fetchingMore = false
                handoffHomeContinuationIfNeeded()
            }
        }
    }

    private fun planAgentAppendForSmartMix(
        currentQueue: List<NativeTrack>,
        append: List<NativeTrack>,
    ): List<NativeTrack> {
        if (append.size <= 1) return append
        val anchor = currentQueue.lastOrNull() ?: return append
        val window = (listOf(anchor) + append.take(AGENT_SMART_ORDER_WINDOW))
        if (window.size <= 2) return append

        val smoothedWindow = SmoothQueue.smooth(
            tracks = window,
            featuresStore = featuresStore,
            startTrackId = anchor.id,
            mode = SmoothQueue.Mode.Discovery,
            force = true,
        )
        val continuousRun = continuousAudioTail(smoothedWindow, 0).drop(1)
        if (continuousRun.isEmpty()) return append

        val runIds = continuousRun.mapTo(HashSet()) { it.id }
        val planned = continuousRun + append.filter { it.id !in runIds }
        DiagnosticsLogStore.record(
            area = "queue",
            event = "agent_append_smart_order",
            fields = mapOf(
                "appendCount" to append.size,
                "continuousRunCount" to continuousRun.size,
                "windowCount" to window.size,
            ),
        )
        return planned
    }

    private fun selectQueueRecommendationAppend(
        candidates: List<NativeTrack>,
        currentQueue: List<NativeTrack>,
        excludedIdsBeforeFetch: Set<Long>,
        trigger: String,
        queueSnapshot: List<NativeTrack>,
        remaining: Int,
    ): List<NativeTrack> {
        // 推荐源会在返回前记录本批候选。历史排除沿用请求前快照，防止候选
        // 因刚写入日志而被全部误删；当前队列及主动移除记录仍按最新状态去重。
        val append = filterQueueRecommendationCandidates(
            candidates = candidates,
            exclusions = queueRecommendationExclusions(currentQueue, recentTrackIds = excludedIdsBeforeFetch),
        ).take(QUEUE_EXTEND_APPEND_TARGET)
        if (append.isNotEmpty()) {
            DiagnosticsLogStore.record(
                area = "queue",
                event = "queue_extend_candidate_selected",
                fields = queueExtendDiagFields(trigger, queueSnapshot, remaining) + mapOf(
                    "candidateCount" to candidates.size,
                    "appendCount" to append.size,
                ) + appendedTrackFields(append),
            )
        }
        return append
    }

    private fun isQueueExtendStillCurrent(
        gen: Int,
        sourceSnapshot: ContinuousQueueSource,
        queueSnapshot: List<NativeTrack>,
    ): Boolean {
        return gen == playGen &&
            continuousSource === sourceSnapshot &&
            sameQueueOrder(queueSnapshot, state.queue)
    }

    private fun sameQueueOrder(left: List<NativeTrack>, right: List<NativeTrack>): Boolean {
        if (left.size != right.size) return false
        return left.indices.all { idx -> left[idx].id == right[idx].id }
    }

    private fun queueRecommendationExclusions(
        queue: List<NativeTrack>,
        recentTrackIds: Set<Long> = runCatching {
            PipoGraph.recommendationLog.recentContext().last24hTrackIds
        }.getOrDefault(emptySet()),
    ): QueueContinuationExclusions {
        val trackIds = LinkedHashSet<Long>()
        queue.mapNotNullTo(trackIds) { it.neteaseId }
        trackIds.addAll(queueRecommendationAvoidIds)
        trackIds.addAll(recentTrackIds)

        val songKeys = LinkedHashSet<String>()
        queue.mapTo(songKeys) { TrackDedupe.songKey(it) }
        songKeys.addAll(queueRecommendationAvoidSongKeys)
        return QueueContinuationExclusions(
            neteaseIds = trackIds,
            mediaIds = queue.mapTo(HashSet()) { it.id },
            songKeys = songKeys,
        )
    }

    private fun filterQueueRecommendationCandidates(
        candidates: List<NativeTrack>,
        exclusions: QueueContinuationExclusions,
    ): List<NativeTrack> {
        val seenSongKeys = HashSet<String>()
        return candidates.filter { track ->
            !exclusions.excludes(track) && seenSongKeys.add(TrackDedupe.songKey(track))
        }
    }

    private fun rememberQueueRecommendations(
        tracks: List<NativeTrack>,
        source: RecommendationLog.Source = RecommendationLog.Source.Radio,
    ) {
        rememberQueueRecommendationAvoidance(tracks)
        runCatching { PipoGraph.recommendationLog.logTracks(tracks, source) }
    }

    private fun rememberQueueRecommendationAvoidance(tracks: List<NativeTrack>) {
        if (tracks.isEmpty()) return
        tracks.forEach { track ->
            track.neteaseId?.let(queueRecommendationAvoidIds::add)
            queueRecommendationAvoidSongKeys.add(TrackDedupe.songKey(track))
        }
        trimQueueRecommendationAvoidSets()
    }

    private fun trimQueueRecommendationAvoidSets() {
        while (queueRecommendationAvoidIds.size > QUEUE_RECOMMENDATION_AVOID_MAX) {
            val iterator = queueRecommendationAvoidIds.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
        while (queueRecommendationAvoidSongKeys.size > QUEUE_RECOMMENDATION_AVOID_MAX) {
            val iterator = queueRecommendationAvoidSongKeys.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    private fun appendedTrackFields(tracks: List<NativeTrack>): Map<String, Any?> {
        if (tracks.isEmpty()) return emptyMap()
        return mapOf(
            "appendIds" to tracks.take(12).joinToString(",") { it.neteaseId?.toString() ?: it.id },
            "appendTitles" to tracks.take(8).joinToString(" | ") { track ->
                listOf(track.title, track.artist)
                    .filter { it.isNotBlank() }
                    .joinToString(" - ")
                    .take(96)
            },
        )
    }

    private fun queueMatchingPlayerTimeline(
        player: Player,
        plannedQueue: List<NativeTrack>,
    ): List<NativeTrack> {
        if (player.mediaItemCount <= 0) return plannedQueue
        val timelineIds = (0 until player.mediaItemCount).map { idx ->
            player.getMediaItemAt(idx).mediaId
        }
        if (timelineIds.size == plannedQueue.size &&
            timelineIds.indices.all { idx -> plannedQueue.getOrNull(idx)?.id == timelineIds[idx] }
        ) {
            return plannedQueue
        }
        val byId = plannedQueue.associateBy { it.id }
        return timelineIds.mapIndexed { index, id ->
            byId[id] ?: trackFromMediaItem(player.getMediaItemAt(index))
        }
    }

    private fun trackFromMediaItem(item: androidx.media3.common.MediaItem): NativeTrack {
        val metadata = item.mediaMetadata
        val source = PlayerMediaFactory.sourceRefFrom(metadata)
        return NativeTrack(
            id = item.mediaId,
            neteaseId = if (source != null) source.neteaseId else item.mediaId.toLongOrNull(),
            title = metadata.title?.toString().orEmpty(),
            artist = metadata.artist?.toString().orEmpty(),
            album = metadata.albumTitle?.toString().orEmpty(),
            artworkUrl = metadata.artworkUri?.toString(),
            // 单播放器拼接条目是本地 WAV：对外仍是原始地址与缓存键。
            streamUrl = SpliceItems.originalUri(item) ?: item.localConfiguration?.uri?.toString()
                ?: PlayerMediaFactory.studioFileUriFrom(metadata).orEmpty(),
            streamCacheKey = SpliceItems.originalCacheKey(item) ?: item.localConfiguration?.customCacheKey,
            durationMs = metadata.extras?.getLong(PlayerMediaFactory.SOURCE_DURATION_MS_EXTRA, 0L) ?: 0L,
            sourceRef = source,
            studioPlayback = PlayerMediaFactory.studioSliceFrom(metadata),
        )
    }

    private fun mergeResolvedTracks(queue: List<NativeTrack>, resolved: List<NativeTrack>): List<NativeTrack> {
        if (queue.isEmpty() || resolved.isEmpty()) return queue
        val byId = resolved.associateBy { it.id }
        return queue.map { track -> byId[track.id] ?: track }
    }

    /** 按计划位置批量补齐缺项，保留当前曲进度；优先点播与初始批次不会重复插歌。 */
    private fun appendResolvedQueueTracks(player: Player, resolved: List<NativeTrack>) {
        val loadedIds = (0 until player.mediaItemCount).mapTo(HashSet()) {
            player.getMediaItemAt(it).mediaId
        }
        val resolvedIds = resolved.mapTo(HashSet()) { it.id }
        val queue = mergeResolvedTracks(state.queue, resolved)
        state = state.copy(queue = queue)
        var insertIndex = 0
        val batch = ArrayList<androidx.media3.common.MediaItem>()
        fun flush() {
            if (batch.isEmpty()) return
            player.addMediaItems(insertIndex, batch.toList())
            insertIndex += batch.size
            batch.clear()
        }
        queue.forEachIndexed { index, track ->
            if (track.id in loadedIds) {
                flush()
                insertIndex += 1
            } else if (track.id in resolvedIds && track.streamUrl.isNotBlank()) {
                batch.add(toMediaItem(track, queue, index))
            }
        }
        flush()
    }

    private fun appendResolveChunks(tracks: List<NativeTrack>): List<List<NativeTrack>> {
        if (tracks.isEmpty()) return emptyList()
        val firstSize = minOf(INITIAL_APPEND_RESOLVE_CHUNK_SIZE, tracks.size)
        return buildList {
            add(tracks.take(firstSize))
            tracks.drop(firstSize).chunked(PLAYLIST_APPEND_RESOLVE_CHUNK_SIZE).forEach(::add)
        }
    }

    private fun armQueueExtendBackoff() {
        val nextCount = (queueExtendFailureCount + 1).coerceAtMost(6)
        queueExtendFailureCount = nextCount
        val factor = 1L shl (nextCount - 1)
        val delayMs = minOf(QUEUE_EXTEND_BACKOFF_MAX_MS, QUEUE_EXTEND_BACKOFF_BASE_MS * factor)
        queueExtendBackoffUntilMs = SystemClock.elapsedRealtime() + delayMs
    }

    private fun resetQueueExtendBackoff() {
        queueExtendFailureCount = 0
        queueExtendBackoffUntilMs = 0L
        lastQueueExtendHadPending = false
    }

    private fun toMediaItem(track: NativeTrack) = mediaFactory.toMediaItem(track)

    private fun toMediaItem(track: NativeTrack, queueContext: List<NativeTrack>, index: Int): androidx.media3.common.MediaItem {
        val prev = queueContext.getOrNull(index - 1)
        val next = queueContext.getOrNull(index + 1)
        val preserveMixtape = DjMode.current()?.stationId != null
        return mediaFactory.toMediaItem(
            track = track,
            preserveHeadBoundary = preserveMixtape || (prev != null && strongAudioContinuity(prev, track)),
            preserveTailBoundary = preserveMixtape || (next != null && strongAudioContinuity(track, next)),
        )
    }

    private fun toMediaItems(
        tracks: List<NativeTrack>,
        queueContext: List<NativeTrack> = tracks,
    ): List<androidx.media3.common.MediaItem> {
        return tracks.mapIndexed { fallbackIndex, track ->
            val contextIndex = queueContext.indexOfFirst { it.id == track.id }
                .takeIf { it >= 0 }
                ?: fallbackIndex.coerceIn(0, queueContext.lastIndex.coerceAtLeast(0))
            toMediaItem(track, queueContext, contextIndex)
        }
    }

    private fun continuousAudioTail(queue: List<NativeTrack>, startIndex: Int): List<NativeTrack> {
        if (startIndex !in queue.indices) return emptyList()
        val out = ArrayList<NativeTrack>()
        out.add(queue[startIndex])
        var idx = startIndex + 1
        while (idx in queue.indices && strongAudioContinuity(queue[idx - 1], queue[idx])) {
            out.add(queue[idx])
            idx += 1
        }
        return out
    }

    private fun hasContinuousAudioNeighbor(queue: List<NativeTrack>, index: Int): Boolean {
        if (index !in queue.indices) return false
        val prev = queue.getOrNull(index - 1)
        val next = queue.getOrNull(index + 1)
        val cur = queue[index]
        return (prev != null && strongAudioContinuity(prev, cur)) ||
            (next != null && strongAudioContinuity(cur, next))
    }

    private fun strongAudioContinuity(a: NativeTrack, b: NativeTrack): Boolean {
        val af = featuresStore.get(a.id) ?: return false
        val bf = featuresStore.get(b.id) ?: return false
        if (af.durationS < 20.0 || bf.durationS < 20.0) return false

        val bpmReliable = af.bpm != null && bf.bpm != null &&
            af.bpmConfidence > 0.25 && bf.bpmConfidence > 0.25
        val bpmClose = !bpmReliable || kotlin.math.abs(af.bpm!! - bf.bpm!!) <= 6.0
        val energyDelta = kotlin.math.abs(af.outroEnergy - bf.introEnergy)
        val boundaryIsTight = af.tailSilenceS <= 0.45 && bf.headSilenceS <= 0.45
        val fit = TransitionScore.fitScore(
            TransitionScore.Scored(a, af),
            TransitionScore.Scored(b, bf),
        )
        return boundaryIsTight &&
            bpmClose &&
            energyDelta <= 0.18 &&
            fit.style != TransitionScore.TransitionStyle.SilenceBreath &&
            fit.score >= 0.68
    }

    private fun currentTrackFields(): Map<String, Any?> {
        val track = state.queue.getOrNull(state.currentIndex)
        return trackFields(track) + mapOf(
            "queueIndex" to state.currentIndex,
            "queueSize" to state.queue.size,
            "mode" to state.playbackMode.name,
        )
    }

    private fun trackFields(track: NativeTrack?): Map<String, Any?> {
        return mapOf(
            "trackId" to track?.id,
            "neteaseId" to track?.neteaseId,
            "title" to track?.title,
            "artist" to track?.artist,
        )
    }

    private fun mediaTransitionReason(reason: Int): String = when (reason) {
        Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> "auto"
        Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED -> "playlist_changed"
        Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> "repeat"
        Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> "seek"
        else -> reason.toString()
    }

    private fun playbackModeFromSettings(raw: String): PlaybackQueueMode {
        return when (raw) {
            PlaybackQueueMode.OrderOnce.name -> PlaybackQueueMode.OrderOnce
            PlaybackQueueMode.AiRadio.name -> PlaybackQueueMode.AiRadio
            PlaybackQueueMode.PlaylistLoop.name -> PlaybackQueueMode.PlaylistLoop
            PlaybackQueueMode.SingleLoop.name -> PlaybackQueueMode.SingleLoop
            else -> PlaybackQueueMode.ShufflePlay
        }
    }

    /** 已经分析过的 Symphonia 特征—— 全局 AudioFeaturesStore（跨 session 持久 + 蒸馏复用） */
    private val featuresStore by lazy { PipoGraph.audioFeaturesStore }
    private val structureStore get() = PipoGraph.trackStructureStore

    private suspend fun fetchPlayable(track: NativeTrack): PlaybackUrlResolver.ResolvedPlaybackUrl? =
        urlResolver.fetchPlayable(track)

    private suspend fun fetchPlayable(id: Long): PlaybackUrlResolver.ResolvedPlaybackUrl? =
        urlResolver.fetchPlayable(id)

    private suspend fun fetchPlayableUrl(id: Long): String? = fetchPlayable(id)?.url

    private fun NativeTrack.withPlayable(resolved: PlaybackUrlResolver.ResolvedPlaybackUrl): NativeTrack =
        resolved.applyTo(this)

    private suspend fun resolveSinglePlayable(track: NativeTrack): NativeTrack? =
        urlResolver.resolveSinglePlayable(track)

    private suspend fun resolveFirstPlayable(candidates: List<NativeTrack>): NativeTrack? {
        return urlResolver.resolveFirstPlayable(candidates, RECOVERY_SCAN_LIMIT)
    }

    private suspend fun resolvePlayableQueue(queue: List<NativeTrack>): List<NativeTrack> =
        urlResolver.resolvePlayableQueue(queue)

    // 云盘上传 / 没对上库的歌没有 NetEase 封面 URL，但 ExoPlayer 会从 MP3 ID3 / FLAC
    // metadata 把内嵌封面解出来塞进 mediaMetadata.artworkData —— 系统状态栏播放器就靠
    // 这条线显示封面。in-app UI 走 String? URL pipeline，所以把字节流转成 data: URI 喂
    // 给同一个管道。按 trackId 缓存避免每次 syncFrom 重新 base64。
    private var cachedArtworkTrackId: String? = null
    private var cachedArtworkUri: String? = null

    private fun embeddedArtworkDataUri(trackId: String?, data: ByteArray?): String? {
        if (trackId == null || data == null || data.isEmpty()) return null
        if (cachedArtworkTrackId == trackId) {
            cachedArtworkUri?.let { return it }
        }
        val mime = sniffImageMime(data)
        val base64 = Base64.encodeToString(data, Base64.NO_WRAP)
        val uri = "data:$mime;base64,$base64"
        cachedArtworkTrackId = trackId
        cachedArtworkUri = uri
        return uri
    }

    private fun sniffImageMime(data: ByteArray): String {
        // 仅看魔术字节：PNG=89 50 4E 47，JPEG=FF D8 FF，WEBP=RIFF....WEBP
        return when {
            data.size >= 4 &&
                data[0] == 0x89.toByte() && data[1] == 0x50.toByte() &&
                data[2] == 0x4E.toByte() && data[3] == 0x47.toByte() -> "image/png"
            data.size >= 3 &&
                data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte() && data[2] == 0xFF.toByte() -> "image/jpeg"
            data.size >= 12 &&
                data[0] == 0x52.toByte() && data[1] == 0x49.toByte() &&
                data[2] == 0x46.toByte() && data[3] == 0x46.toByte() &&
                data[8] == 0x57.toByte() && data[9] == 0x45.toByte() &&
                data[10] == 0x42.toByte() && data[11] == 0x50.toByte() -> "image/webp"
            else -> "image/jpeg" // ID3 嵌入封面绝大多数是 JPEG；猜错最坏 Coil 解码失败
        }
    }

    companion object {
        private const val STREAM_URL_TIMEOUT_MS = 15_000L
        private const val MAX_RECOVERY_SKIPS = 2
        private const val PREWARM_AFTER_PROGRESS = 0.55f
        private const val PREWARM_WHEN_REMAINING_MS = 90_000L
        private const val EARLY_PREWARM_AFTER_MS = 15_000L
        private const val EARLY_PREWARM_NETWORK_RECHECK_MS = 5_000L
        private const val PREWARM_FAILURE_BACKOFF_MS = 20_000L
        private const val PREWARM_RETRY_LEAD_MS = 13_000L
        private const val PREWARM_MIN_BACKOFF_MS = 3_000L
        private const val AUTO_MIX_FEATURE_LOOKAHEAD = 4
        private const val AUTO_MIX_UNMETERED_LOOKAHEAD = 30
        private const val AUTO_MIX_FEATURE_TIMEOUT_MS = 25_000L
        private const val AUTO_MIX_FEATURE_FAILURE_BACKOFF_MS = 5 * 60_000L
        private const val QUEUE_EXTEND_BACKOFF_BASE_MS = 30_000L
        private const val QUEUE_EXTEND_BACKOFF_MAX_MS = 5 * 60_000L
        private const val QUEUE_EXTEND_SKIP_LOG_THROTTLE_MS = 15_000L
        private const val QUEUE_EXTEND_FETCH_CANDIDATE_COUNT = 24
        private const val QUEUE_EXTEND_APPEND_TARGET = 8
        private const val DJ_EXTEND_THRESHOLD = 6
        private const val QUEUE_RECOMMENDATION_AVOID_MAX = 512
        private const val PLAYLIST_APPEND_RESOLVE_CHUNK_SIZE = 40
        private const val INITIAL_APPEND_RESOLVE_CHUNK_SIZE = 8
        private const val AGENT_SMART_ORDER_WINDOW = 10
        private const val STABLE_PLAYBACK_RESET_MS = 12_000L
        private const val END_POSITION_TOLERANCE_MS = 1_500L
        private const val RECOVERY_SCAN_LIMIT = 8
    }
}
