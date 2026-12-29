package app.pipo.nativeapp.playback

import app.pipo.nativeapp.data.agent.lifecycle.launchWithAgentStorageLease
import app.pipo.nativeapp.playback.listentogether.ListenTogetherHost
import app.pipo.nativeapp.playback.listentogether.ListenTogetherPlayback
import android.app.PendingIntent
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.LibraryResult
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import app.pipo.nativeapp.BuildConfig
import app.pipo.nativeapp.apple.AppleNowPlaying
import app.pipo.nativeapp.apple.ApplePlaybackNotification
import app.pipo.nativeapp.apple.AppleQueue
import app.pipo.nativeapp.apple.MixedPlayback
import app.pipo.nativeapp.apple.MixedNativePlayer
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.LastPlaybackStore
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.MusicSourceRef
import app.pipo.nativeapp.R
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.voice.LiveAudioFocus
import app.pipo.nativeapp.data.dj.DjLyricRepeats
import app.pipo.nativeapp.data.dj.DjMode
import app.pipo.nativeapp.playback.splice.SpliceCoordinator
import app.pipo.nativeapp.playback.splice.SpliceItems
import app.pipo.nativeapp.playback.splice.SpliceMediaSourceFactory
import app.pipo.nativeapp.playback.splice.SpliceRuntime
import app.pipo.nativeapp.playback.splice.StreamTagAudioSink
import app.pipo.nativeapp.playback.transition.StyleFeedbackStore
import app.pipo.nativeapp.playback.transition.TransitionRenderer
import app.pipo.nativeapp.playback.transition.TransitionStyleCatalog
import app.pipo.nativeapp.runtime.AppForeground
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * 镜像 src/lib/player-state.tsx 里的播放器配置：
 *   - 走 cache 优先的 HTTP DataSource（claudio-audio:// scheme 的 Android 等价物）
 *   - 系统级音频焦点 + 拔耳机自动暂停
 *   - 紧凑 buffer（gapless 接歌不延迟）
 *   - 队列循环 + Media3 自带的"曲尾无缝过渡"
 */
@UnstableApi
class PipoPlaybackService : MediaLibraryService() {
    private var mediaSession: MediaLibrarySession? = null
    private var notificationPlayer: RecoveringNotificationPlayer? = null
    private var manuallyPausedMediaId: String? = null
    private var parkedNativeMediaId: String? = null
    private var appleForegroundOwner: AppleQueue? = null
    private val appleForeground get() = appleForegroundOwner != null
    private var appleForegroundAttempted = false
    private var appleForegroundExit: Job? = null
    private var appleForegroundExitForNative = false
    private var appleServiceStartId: Int? = null
    private var appleForegroundStartRequest: AppleForegroundStart? = null
    private var lastAppleForegroundWait: Pair<AppleQueue, String>? = null
    private var nativeForegroundHandoff: Job? = null
    private var nativeForegroundHandoffOwner: AppleQueue? = null
    private var smartAutoMixer: SmartAutoMixer? = null
    @Volatile private var mainPcmEncoding = C.ENCODING_INVALID
    // 主 player 的响度对齐增益(衰减式 loudness normalization),挂在其 audio 链的 LoudnessGainProcessor 上
    private val playbackGain = PlaybackGain()
    // 辅助 player(实时 crossfade 的下一首淡入出声器)的独立响度增益
    private val auxPlaybackGain = PlaybackGain()
    // 过渡扫频/低频交换的目标值，分别驱动主、辅 player 音频链末端的 TransitionFxProcessor
    private val mainTransitionFx = TransitionFxState()
    private val auxTransitionFx = TransitionFxState()
    private var crossfadeController: CrossfadeController? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val planningLyricsAttempts = HashMap<String, Long>()
    private var lastKeepAlivePrepareAtMs: Long = 0L
    private var foregroundStartDeniedUntilMs: Long = 0L
    private var badSourceSkipToken: Long = 0L
    private var badSourceRecoveryMediaId: String? = null
    private var badSourceRecoveryUntilMs: Long = 0L
    // —— 静默缓冲卡顿兜底（后台 doze / 弱网下 BUFFERING 卡死又不报错时主动重踢）的状态 ——
    private var bufferStallToken: Long = 0L
    private var bufferStallScheduledForMediaId: String? = null
    private var bufferStallAttemptMediaId: String? = null
    private var bufferStallAttempts: Int = 0
    // —— 播放进度看门狗:不看 state(buffering/ready 抖动会骗过 buffer_stall),只看 position 是否"真前进" ——
    private var progressWatchdogToken: Long = 0L
    // 历史最大已播位置:只有超过它才算真前进。buffering 抖动里的倒退后小幅涨回**不算**,否则会反复
    // 清零重试计数 → 永不升级、无限重踢(Good Days 日志里 attempt 一直=1 的根因)。
    private var maxReachedPositionMs: Long = -1L
    private var lastProgressAtMs: Long = 0L
    private var maxBufferedPositionMs: Long = -1L
    private var lastBufferProgressAtMs: Long = 0L
    private var progressStallAttemptMediaId: String? = null
    private var progressStallAttempts: Int = 0
    private var progressWatchdogInternalSeekUntilMs: Long = 0L
    private var progressWatchdogInternalSeekPositionMs: Long = -1L
    private val bufferExhaustion = PlaybackBufferExhaustion()
    private var lowerQualityRecoveryAttempts = 0
    private var lastLowerQualityRecoveryKey: String? = null
    private var lowerQualityRecoveryToken: Long? = null
    private var singleItemStallRetryAfterMs: Long = 0L
    private var lastTransientNetworkErrorAtMs: Long = 0L
    private var badSourceRefreshJob: Job? = null
    private var audioFocusForegroundExpiryJob: Job? = null
    private var autoResumeForegroundUntilMs = 0L
    private var playbackResumptionJob: Job? = null
    private var playbackResumptionEpoch = 0L
    private var pendingQueueRestore: PendingQueueRestore? = null
    private var restoredQueue: RestoredPlaybackQueue? = null
    private var restoredQueueJob: Job? = null
    private var resumptionForegroundStarted = false
    private var resumptionForegroundTimeoutJob: Job? = null

    private data class PendingQueueRestore(
        val epoch: Long,
        val queue: RestoredPlaybackQueue,
        val chatMix: Boolean,
        val mixed: LastPlaybackStore.Snapshot? = null,
    )
    private enum class FocusState { None, Held, Ducked, TransientLoss }
    private var focusState = FocusState.None
    private var audioFocusRequest: AudioFocusRequest? = null
    private var autoResumeState: AutoResumeState? = null
    private val resumeAfterAudioFocusLoss get() = autoResumeState != null
    private var noisyReceiverRegistered = false
    private var allowConcurrentPlayback = false
    private var playbackCallbackRegistered = false
    private var recordingCallbackRegistered = false
    private var voiceInputActive = false
    private var localInterruptionActive = false
    private var localQuietUntilMs = 0L
    private var trackCacheWarmer: TrackCacheWarmer? = null
    // —— 网络恢复回调:兜底重试放弃 / 等网络期间注册,网络一回来立刻续播。
    // 没有它,后台弱网卡死只能等用户回前台(前台那套 20s 自愈是 UI 帧驱动的)。 ——
    private var networkRecoveryCallback: ConnectivityManager.NetworkCallback? = null
    private val networkRecoveryArmed get() = networkRecoveryCallback != null
    private var networkRecoveryArmAttempts = 0
    private var networkRecoveryArmRetryJob: Job? = null
    private var networkRecoveryDelayJob: Job? = null
    private var lastRecoveryNetwork: Network? = null
    private var lastNetworkRecoveryAtMs = 0L
    private var waitingReadyPositionMs: Long? = null
    private val audioManager by lazy {
        getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    // 录音开始直接处理。只有用户开启并播、应用不持有焦点时，才额外监听来电和闹钟。
    private val interruptionProbe = Runnable { checkLocalInterruption() }
    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            if (playbackCallbackRegistered) checkLocalInterruption()
        }
    }
    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            if (recordingCallbackRegistered) checkLocalInterruption(voiceInput = configs.any(::isVoiceInput))
        }
    }
    // 自动暂停后播放器已不在播放，拔耳机未必还会产生 playWhenReady 回调。
    private val pausedRouteReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY || !resumeAfterAudioFocusLoss) return
            clearAudioFocusAutoResume("audio-becoming-noisy")
            abandonAudioFocus("audio-becoming-noisy")
        }
    }
    private data class AutoResumeState(val mediaId: String, val cause: String)

    private val serviceUrlRefreshTried = LinkedHashSet<String>()
    private var serviceUrlRefreshReplacementMediaId: String? = null
    private val urlResolver by lazy {
        PlaybackUrlResolver(
            PipoGraph.repository, PipoGraph.music, PlaybackStreamLevels::playback, STREAM_URL_TIMEOUT_MS,
            verifiedTrack = ::verifiedMixtapeAudioTrack,
            allowVerifiedTrackFallback = ::isPlayingChatWorkbench,
        )
    }
    private val mediaFactory by lazy {
        PlayerMediaFactory(PipoGraph.audioFeaturesStore)
    }
    private val libraryCallback = object : MediaLibrarySession.Callback {
        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "library_root_requested",
                fields = mapOf("controller" to browser.packageName),
            )
            return Futures.immediateFuture(LibraryResult.ofItem(libraryRootItem(), params))
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val item = when (mediaId) {
                LIBRARY_ROOT_ID -> libraryRootItem()
                CURRENT_QUEUE_ID -> currentQueueFolder(session.player)
                else -> currentQueueBrowserItems(session.player)
                    .firstOrNull { it.mediaId == mediaId }
            }
            return Futures.immediateFuture(
                item?.let { LibraryResult.ofItem(it, null) }
                    ?: LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE),
            )
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val children = when (parentId) {
                LIBRARY_ROOT_ID -> listOf(currentQueueFolder(session.player))
                CURRENT_QUEUE_ID -> currentQueueBrowserItems(session.player)
                else -> emptyList()
            }
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "library_children_requested",
                fields = mapOf(
                    "controller" to browser.packageName,
                    "parentId" to parentId,
                    "count" to children.size,
                ),
            )
            return Futures.immediateFuture(LibraryResult.ofItemList(pagedItems(children, page, pageSize), params))
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> {
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "library_search_requested",
                fields = mapOf("controller" to browser.packageName, "query" to query),
            )
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val trimmedQuery = query.trim()
            if (trimmedQuery.isBlank()) {
                return Futures.immediateFuture(
                    LibraryResult.ofItemList(pagedItems(currentQueueBrowserItems(session.player), page, pageSize), params),
                )
            }
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            serviceScope.launch {
                val items = withContext(Dispatchers.IO) {
                    runCatching {
                        PipoGraph.music.searchCandidates(trimmedQuery, ASSISTANT_SEARCH_LIMIT)
                    }.getOrDefault(emptyList())
                }.map(::metadataOnlyTrackItem)
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "library_search_result",
                    fields = mapOf(
                        "controller" to browser.packageName,
                        "query" to trimmedQuery,
                        "count" to items.size,
                    ),
                )
                future.set(LibraryResult.ofItemList(pagedItems(items, page, pageSize), params))
            }
            return future
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            if (ListenTogetherHost.isActive || mediaItems.isEmpty()) return Futures.immediateFuture(mutableListOf())
            if (playbackResumptionJob?.isActive == true || pendingQueueRestore != null) {
                playbackResumptionEpoch += 1L
                playbackResumptionJob?.cancel()
                pendingQueueRestore = null
                finishResumptionForeground()
            }
            val future = SettableFuture.create<MutableList<MediaItem>>()
            serviceScope.launch {
                val resolved = runCatching {
                    resolveAssistantMediaItems(mediaItems)
                }.onFailure { err ->
                    DiagnosticsLogStore.record(
                        area = "playback_service",
                        event = "assistant_media_resolve_failed",
                        fields = mapOf(
                            "controller" to controller.packageName,
                            "requestedCount" to mediaItems.size,
                            "errorType" to err::class.java.simpleName,
                            "message" to err.message,
                        ),
                    )
                }.getOrDefault(mutableListOf())
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "assistant_media_resolved",
                    fields = mapOf(
                        "controller" to controller.packageName,
                        "requestedCount" to mediaItems.size,
                        "resolvedCount" to resolved.size,
                        "requestedItems" to mediaItems.mediaItemsSummary(),
                        "resolvedItems" to resolved.mediaItemsSummary(),
                    ),
                )
                future.set(resolved)
            }
            return future
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            if (ListenTogetherHost.isActive) return Futures.immediateFuture(currentPlaybackResumption(mediaSession.player))
            if (playbackResumptionJob?.isActive == true || pendingQueueRestore != null) {
                playbackResumptionEpoch += 1L
                playbackResumptionJob?.cancel()
                pendingQueueRestore = null
                finishResumptionForeground()
            }
            if (mediaItems.isEmpty()) {
                clearRestoredQueue()
                return Futures.immediateFuture(
                    MediaSession.MediaItemsWithStartPosition(emptyList(), startIndex, startPositionMs),
                )
            }
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            serviceScope.launch {
                val resolved = runCatching {
                    resolveAssistantMediaItems(mediaItems)
                }.onFailure { err ->
                    DiagnosticsLogStore.record(
                        area = "playback_service",
                        event = "assistant_media_set_resolve_failed",
                        fields = mapOf(
                            "controller" to controller.packageName,
                            "requestedCount" to mediaItems.size,
                            "startIndex" to startIndex,
                            "startPositionMs" to startPositionMs,
                            "requestedItems" to mediaItems.mediaItemsSummary(),
                            "errorType" to err::class.java.simpleName,
                            "message" to err.message,
                        ),
                    )
                }.getOrDefault(mutableListOf())
                val resolvedStartIndex = when {
                    resolved.isEmpty() -> C.INDEX_UNSET
                    startIndex == C.INDEX_UNSET -> 0
                    else -> startIndex.coerceIn(0, resolved.lastIndex)
                }
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "assistant_media_set_resolved",
                    fields = mapOf(
                        "controller" to controller.packageName,
                        "requestedCount" to mediaItems.size,
                        "resolvedCount" to resolved.size,
                        "startIndex" to startIndex,
                        "resolvedStartIndex" to resolvedStartIndex,
                        "startPositionMs" to startPositionMs,
                        "requestedItems" to mediaItems.mediaItemsSummary(),
                        "resolvedItems" to resolved.mediaItemsSummary(),
                    ),
                )
                if (!future.isCancelled) clearRestoredQueue()
                future.set(MediaSession.MediaItemsWithStartPosition(resolved, resolvedStartIndex, startPositionMs))
            }
            return future
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val player = mediaSession.player
            if (ListenTogetherHost.isActive || player.mediaItemCount > 0) {
                return Futures.immediateFuture(currentPlaybackResumption(player))
            }
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            val resumptionEpoch = ++playbackResumptionEpoch
            val selectionRevision = PlaybackSessionClock.currentSelectionRevision()
            playbackResumptionJob?.cancel()
            pendingQueueRestore = null
            val job = serviceScope.launchWithAgentStorageLease {
                try {
                    val restored = withContext(Dispatchers.IO) {
                        withTimeoutOrNull(PLAYBACK_RESUMPTION_TIMEOUT_MS) {
                            val snapshot = PipoGraph.lastPlayback.load() ?: return@withTimeoutOrNull null
                            val startIndex = snapshot.currentIndex
                            val anchor = if (snapshot.mixed != null && MixedPlayback.eligible(snapshot.queue)) {
                                val track = snapshot.queue[startIndex]
                                if (track.musicSource?.providerId == MusicProviders.APPLE) startIndex to track
                                else startIndex to (urlResolver.resolveSelectedSource(track) ?: return@withTimeoutOrNull null)
                            } else urlResolver.resolveResumptionAnchor(snapshot.queue, startIndex) ?: return@withTimeoutOrNull null
                            snapshot to anchor
                        }
                    }
                    if (resumptionEpoch != playbackResumptionEpoch ||
                        !PlaybackSessionClock.isSelectionCurrent(selectionRevision) ||
                        ListenTogetherHost.isActive || mediaSession.player !== player
                    ) {
                        future.cancel(false)
                        if (resumptionEpoch == playbackResumptionEpoch) finishResumptionForeground()
                        return@launchWithAgentStorageLease
                    }
                    // 网络解析期间 UI/其它控制器可能已经装上新队列，不能覆盖新选择。
                    if (player.mediaItemCount > 0 || restored == null) {
                        future.set(currentPlaybackResumption(player))
                        if (player.mediaItemCount == 0) finishResumptionForeground()
                        return@launchWithAgentStorageLease
                    }
                    val (snapshot, anchor) = restored
                    val (startIndex, track) = anchor
                    val mixed = snapshot.takeIf { it.mixed != null && MixedPlayback.eligible(it.queue) }
                    if (mixed != null && track.musicSource?.providerId == MusicProviders.APPLE) {
                        // A headset resume must not skip the Apple anchor and start a native neighbour.
                        if (MixedPlayback.timeline?.appleUnavailable == true) MixedPlayback.resumeParked()
                        else MixedPlayback.restore(this@PipoPlaybackService, mixed, selectionRevision,
                            playRequested = { true }, valid = { resumptionEpoch == playbackResumptionEpoch })
                        future.set(currentPlaybackResumption(player))
                        finishResumptionForeground()
                        return@launchWithAgentStorageLease
                    }
                    val chatStation = DjMode.current()?.stationId?.let(PipoGraph.djStations::byId)
                    val frozenTail = chatStation?.takeIf { it.isChatMix }?.tracks?.takeLast(snapshot.queue.size)
                    val restoreChatMix = frozenTail?.map { it.id } == snapshot.queue.map { it.id } &&
                        (chatStation?.chatWorkbench == true || frozenTail?.getOrNull(startIndex)?.streamCacheKey?.let {
                            it == track.streamCacheKey
                        } == true)
                    val savedPositionMs = snapshot.positionMs
                    val positionMs = savedPositionMs.takeIf {
                        startIndex == snapshot.currentIndex && (track.durationMs <= 0L || it < track.durationMs - 1_000L)
                    }?.coerceAtLeast(0L) ?: 0L
                    val queue = RestoredPlaybackQueue(snapshot.queue, startIndex, track, selectionRevision, player, ::trackForMediaItem)
                    val item = queue.firstItem(mediaFactory.toMediaItem(track, restoreChatMix, restoreChatMix))
                    pendingQueueRestore = PendingQueueRestore(resumptionEpoch, queue, restoreChatMix, mixed)
                    if (!future.set(MediaSession.MediaItemsWithStartPosition(listOf(item), 0, positionMs))) {
                        pendingQueueRestore = null
                        return@launchWithAgentStorageLease
                    }
                    DiagnosticsLogStore.record(
                        area = "playback_service",
                        event = "playback_snapshot_restored",
                        fields = mapOf("count" to snapshot.queue.size, "startIndex" to startIndex, "positionMs" to positionMs),
                    )
                } catch (error: CancellationException) {
                    future.cancel(false)
                    if (resumptionEpoch == playbackResumptionEpoch) finishResumptionForeground()
                    throw error
                } catch (error: Exception) {
                    future.setException(error)
                    if (resumptionEpoch == playbackResumptionEpoch) finishResumptionForeground()
                }
            }
            playbackResumptionJob = job
            armResumptionForegroundTimeout()
            future.addListener({ if (future.isCancelled) job.cancel() }, MoreExecutors.directExecutor())
            job.invokeOnCompletion { if (it != null) future.cancel(false) }
            return future
        }
    }

    private fun installRestoredQueue() {
        val pending = pendingQueueRestore ?: return
        val queue = pending.queue
        if (queue.player.mediaItemCount == 0) return
        pendingQueueRestore = null
        if (pending.epoch != playbackResumptionEpoch || mediaSession?.player !== queue.player ||
            ListenTogetherHost.isActive || !PlaybackSessionClock.isSelectionCurrent(queue.selectionRevision) ||
            !queue.wasInstalled()) return

        clearRestoredQueue()
        pending.mixed?.let { snapshot ->
            restoredQueueJob = serviceScope.launch {
                MixedPlayback.restore(this@PipoPlaybackService, snapshot, queue.selectionRevision,
                    nativeInstalled = true, valid = { pending.epoch == playbackResumptionEpoch &&
                        mediaSession?.player === queue.player && queue.wasInstalled() })
            }
            return
        }
        restoredQueue = queue
        queue.install()
        PlaybackSessionClock.noteExternalPlayerMutation()
        val saved = PipoGraph.lastPlayback
        val source = if (pending.chatMix) null else saved.restoreContinuation(
            PipoGraph.repository, queue.trackAt(queue.startIndex), queue.originalTracks(),
        )
        val mode = if (pending.chatMix) {
            PlaybackQueueMode.OrderOnce
        } else {
            PlaybackQueueMode.entries.firstOrNull { it.name == saved.savedPlaybackMode() }
                ?: when {
                    source == null -> PlaybackQueueMode.PlaylistLoop
                    source.repeatsCurrentTrack() -> PlaybackQueueMode.SingleLoop
                    source.startsAutomatically() -> PlaybackQueueMode.AiRadio
                    else -> PlaybackQueueMode.OrderOnce
                }
        }
        saved.setPlaybackMode(mode.name)
        // 保存的随机歌单已经按播放顺序排好，沿用 App 的实排顺序。
        queue.player.shuffleModeEnabled = false
        queue.player.repeatMode = when (mode) {
            PlaybackQueueMode.SingleLoop -> Player.REPEAT_MODE_ONE
            PlaybackQueueMode.OrderOnce -> Player.REPEAT_MODE_OFF
            else -> Player.REPEAT_MODE_ALL
        }
        if (source != null) {
            BackgroundAgentContinuation.install(source, saved.continuationSnapshot()?.goal
                ?: app.pipo.nativeapp.data.agent.domain.MusicGoal())
            BackgroundAgentContinuation.setEnabled(mode == PlaybackQueueMode.AiRadio)
        }
        RestoredPlaybackQueue.saveIfCurrent(force = true)
        restoredQueueJob = serviceScope.launchWithAgentStorageLease {
            for (indices in queue.remainingIndices().chunked(RESUMPTION_BATCH_SIZE)) {
                if (!queue.isCurrent() || mediaSession?.player !== queue.player) return@launchWithAgentStorageLease
                val tracks = indices.map(queue::trackAt)
                val batch = withContext(Dispatchers.IO) {
                    try {
                        urlResolver.resolvePlayableQueue(tracks)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        // A failed batch stays in the snapshot. Later batches can still be loaded.
                        emptyList()
                    }
                }
                if (!queue.isCurrent() || mediaSession?.player !== queue.player) return@launchWithAgentStorageLease
                val resolved = indices.zip(batch).filter { (_, track) -> track.streamUrl.isNotBlank() }
                queue.addBatch(resolved) { mediaFactory.toMediaItem(it, pending.chatMix, pending.chatMix) }
            }
            RestoredPlaybackQueue.saveIfCurrent(force = true)
        }
    }

    private fun clearRestoredQueue() {
        restoredQueueJob?.cancel()
        restoredQueueJob = null
        restoredQueue?.clear()
        restoredQueue = null
    }

    override fun onCreate() {
        super.onCreate()
        PlaybackLoudness.initialize(this)
        installMediaNotificationProvider()
        val cacheDataSourceFactory = PipoMediaDataSources.cacheFactory(this)

        val musicAttrs = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()
        // gapless 接歌的 buffer 调小一些（默认 50s 太大，next track 切到时机会拖）。
        // 给 min/max 留更多余量是为了网络抖动时不至于秒空 —— 之前 minBufferMs=15s 在
        // 4G 弱信号下,刚补满就被消耗,反复 rebuffer 触发 ERROR_CODE_IO_NETWORK_*。
        // bufferForPlaybackMs 拉回 ExoPlayer 默认 2500ms:首字节就开播太激进,
        // 切歌瞬间下一首还没攒够 1.5s 就报错,新连接还来不及补就被 onPlayerError 打断。
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 25_000,
                /* maxBufferMs = */ 40_000,
                /* bufferForPlaybackMs = */ 2_500,
                /* bufferForPlaybackAfterRebufferMs = */ 5_000,
            )
            // 对接歌过渡至关重要：当前曲不再向前缓冲、空间留给下一首
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val originalOutput = OriginalAudioOutputProvider(this) {
            !DjMode.isActive() && (SeamlessRuntimeFlags.current.singlePlayerSpliceEnabled ||
                !PipoGraph.repository.settings.value.smartSeamlessPlayback)
        }
        fun audioRenderers(main: Boolean, gain: PlaybackGain, effects: TransitionFxState): DefaultRenderersFactory {
            return object : DefaultRenderersFactory(this) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): androidx.media3.exoplayer.audio.AudioSink {
                    val provider = if (main) {
                        originalOutput
                    } else AudioTrackAudioOutputProvider.Builder(context).build()
                    val processors = buildList<AudioProcessor> {
                        if (main) add(AmpAudioProcessor())
                        add(LoudnessGainProcessor(gain))
                        add(TransitionFxProcessor(effects))
                    }
                    val sink = DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
                        .setAudioProcessors(processors.toTypedArray())
                        .setAudioOutputProvider(FloatPcmOutputProvider(provider, gain, effects, main))
                        .build()
                    return if (main && SeamlessRuntimeFlags.current.singlePlayerSpliceEnabled) {
                        StreamTagAudioSink(sink, gain) { mainPcmEncoding = it }
                    } else sink
                }
            }.setEnableAudioFloatOutput(true)
        }
        val renderersFactory = audioRenderers(true, playbackGain, mainTransitionFx)

        val spliceEnabled = SeamlessRuntimeFlags.current.singlePlayerSpliceEnabled
        val spliceSourceFactory = if (spliceEnabled) {
            SpliceMediaSourceFactory(this, cacheDataSourceFactory) { item ->
                SpliceRuntime.coordinator?.committedEndUsFor(item)
            }
        } else {
            null
        }
        val player = ExoPlayer.Builder(this)
            .setRenderersFactory(renderersFactory)
            .setMediaSourceFactory(spliceSourceFactory ?: DefaultMediaSourceFactory(cacheDataSourceFactory))
            .setAudioAttributes(musicAttrs, /* handleAudioFocus = */ false)
            .setHandleAudioBecomingNoisy(true)
            .setLoadControl(loadControl)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
            .apply {
                repeatMode = Player.REPEAT_MODE_ALL
                // 关键：保持 CPU + WiFi 醒着 —— 默认 ExoPlayer 不持锁
                // 屏幕熄灭 ~30s 后 doze/idle，CPU 睡 → 网络 socket 关 →
                // 当前缓冲耗尽就停（"放着放着自动停止"的根因）
                setWakeMode(C.WAKE_MODE_NETWORK)
                addAnalyticsListener(PlayerAudioDiagnostics())
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "service_player_created",
                    fields = mapOf(
                        "wakeMode" to "network",
                        "repeatMode" to repeatModeName(repeatMode),
                    ),
                )

                addListener(object : Player.Listener {
                    // 关键：SmartAutoMixer 的 tick 循环只有在"队列多于 1 首且在播"时才自持，且只能由
                    // onMainPlayerEvent 启动。两阶段启播下 onIsPlayingChanged/onPlaybackStateChanged
                    // 都发生在 phase-1 只有 1 首的瞬间（shouldKeepTicking=false，不排 tick）；phase-2 用
                    // addMediaItems 把队列补满时不会触发这两个回调，加上预热成功后的无缝换曲也不产生
                    // state 变化 —— 于是 mixer 整场再没机会启动 tick，表现为"每首都放到底再正常接下一首"。
                    // onEvents 在时间线变化/换曲/位置跳变后都会回调，用它兜底踢一次：队列补满那一刻
                    // tick 就起得来，随后靠 80ms 自循环持续到本场结束。幂等，无副作用。
                    override fun onEvents(player: Player, events: Player.Events) {
                        publishPreparationGate(player)
                        smartAutoMixer?.onMainPlayerEvent()
                        if (events.contains(Player.EVENT_TIMELINE_CHANGED)) {
                            if (restoredQueue?.isCurrent() == false) clearRestoredQueue()
                            installRestoredQueue()
                        }
                        BackgroundAgentContinuation.onPlayerEvent()
                        val savedRestoredQueue = MixedPlayback.active || RestoredPlaybackQueue.saveIfCurrent()
                        if (!savedRestoredQueue && BackgroundAgentContinuation.isActive() && player.mediaItemCount > 0) {
                            val queue = List(player.mediaItemCount) { trackForMediaItem(player.getMediaItemAt(it)) }
                            PipoGraph.lastPlayback.saveThrottled(queue, player.currentMediaItemIndex, player.currentPosition)
                        }
                    }

                    override fun onMediaItemTransition(
                        mediaItem: androidx.media3.common.MediaItem?,
                        reason: Int,
                    ) {
                        if (BuildConfig.THREE_CHANNELS) MixedNativePlayer.onServiceTransition(mediaItem?.mediaId)
                        if (BuildConfig.THREE_CHANNELS && !this@apply.playWhenReady && AppleNowPlaying.active.value != null) {
                            parkedNativeMediaId = mediaItem?.mediaId
                        }
                        if (mediaItem?.mediaId != manuallyPausedMediaId) manuallyPausedMediaId = null
                        DiagnosticsLogStore.record(
                            area = "playback_service",
                            event = "media_transition",
                            fields = mapOf(
                                "reason" to mediaTransitionReason(reason),
                                "mediaId" to mediaItem?.mediaId,
                                "title" to mediaItem?.mediaMetadata?.title?.toString(),
                            ),
                        )
                        badSourceSkipToken += 1L
                        val isUrlRefreshReplacement = updateServiceUrlRefreshTriedOnTransition(
                            mediaItem?.mediaId,
                            reason,
                        )
                        if (!isUrlRefreshReplacement) {
                            if (BuildConfig.THREE_CHANNELS) {
                                cancelPendingSourceRefresh(this@apply, "media-transition")
                                bufferExhaustion.reset()
                                lowerQualityRecoveryAttempts = 0
                                lastLowerQualityRecoveryKey = null
                            }
                            disarmNetworkRecovery()
                            lastRecoveryNetwork = null
                            lastTransientNetworkErrorAtMs = 0L
                            clearBadSourceRecovery()
                        }
                        if (autoResumeState?.mediaId != null &&
                            autoResumeState?.mediaId != mediaItem?.mediaId
                        ) {
                            clearAudioFocusAutoResume("media-transition")
                            if (!this@apply.playWhenReady) abandonAudioFocus("media-transition")
                        }
                        // 换曲 = 旧的卡顿观察作废,新曲重置重踢预算
                        cancelBufferStallCheck()
                        resetBufferStallAttempts()
                        // 换曲(含 URL 重签 replace):丢掉旧 URI 的整曲预热。只有仍想播放时
                        // 才起新曲预热，暂停/避让期间不能让后台整曲下载抢播放带宽。
                        trackCacheWarmer?.cancel()
                        if (this@apply.playWhenReady) {
                            trackCacheWarmer?.maybeWarmCurrent(this@apply)
                        }
                        applyTrackLoudness(mediaItem)
                        // 新曲:重置看门狗的进度基线(别拿上一首的 position 误判)
                        if (this@apply.playWhenReady) armProgressWatchdog(this@apply)
                        smartAutoMixer?.onMediaItemTransition(mediaItem, reason)
                    }

                    override fun onPositionDiscontinuity(
                        oldPosition: Player.PositionInfo,
                        newPosition: Player.PositionInfo,
                        reason: Int,
                    ) {
                        // seek（含歌词点跳回放旧段）会把 position 拉回历史最高水位之下。
                        // 进度看门狗的基线"只认创新高"，不随 seek 重置的话，重放旧区间会被
                        // 误判为无前进 → 触发内部恢复 seek：音频打嗝、isPlaying 抖动、
                        // 歌词扫色跳段，直到重新越过旧水位才停。真实卡死不受影响：
                        // 内部恢复 seek 不重置基线，位置仍冻结时下一轮照样继续恢复。
                        if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                            reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
                        ) {
                            if (isProgressWatchdogInternalSeek(newPosition.positionMs)) return
                            if (BuildConfig.THREE_CHANNELS) {
                                cancelPendingSourceRefresh(this@apply, "seek")
                                bufferExhaustion.reset()
                            }
                            if (newPosition.mediaItemIndex == oldPosition.mediaItemIndex &&
                                newPosition.positionMs < oldPosition.positionMs
                            ) smartAutoMixer?.onBackwardSeek()
                            if (this@apply.playWhenReady) armProgressWatchdog(this@apply)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        // 错误恢复唯一权威在服务层(后台也活着)。ViewModel 只记日志不插手,
                        // 否则两层对同一错误各自 replace+seek+prepare,一次故障打断两次。
                        DiagnosticsLogStore.record(
                            area = "playback_service",
                            event = "player_error",
                            fields = playerFields(this@apply) + mapOf(
                                "code" to error.errorCodeName,
                                "message" to error.message,
                                // “Unexpected runtime error”只有看根因和栈顶才知道是哪一层抛的。
                                "cause" to error.cause?.let { "${it::class.java.name}: ${it.message?.take(160)}" },
                                "stack" to (error.cause ?: error).stackTrace.take(6)
                                    .joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" },
                            ),
                        )
                        // A paused preload is disposable. Recovery must not skip or start the live Apple queue.
                        if (BuildConfig.THREE_CHANNELS && !this@apply.playWhenReady &&
                            AppleNowPlaying.active.value != null && !ListenTogetherHost.isActive) return
                        smartAutoMixer?.onMainPlayerError()
                        notificationPlayer?.armRecoveryWindow()
                        if (this@apply.playWhenReady && isLikelyTransientNetworkError(error)) {
                            lastTransientNetworkErrorAtMs = SystemClock.elapsedRealtime()
                            // 网络类错误:挂上网络恢复回调,网络一回来立刻重踢续播
                            armNetworkRecovery("transient-error")
                        }
                        if (isLikelyBadSource(error)) {
                            recoverBadSourceOrSkip(this@apply, error)
                        } else {
                            keepMediaNotificationAlive(this@apply, "error")
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED &&
                            (this@apply.currentMediaItem?.mediaId?.startsWith("studio-mixtape:") == true || DjMode.current()?.stationId != null)
                        ) PipoMediaCache.requestGeneratedTrim(this@PipoPlaybackService)
                        publishPreparationGate(this@apply)
                        if (BuildConfig.THREE_CHANNELS) observeBufferExhaustion(this@apply, SystemClock.elapsedRealtime())
                        DiagnosticsLogStore.record(
                            area = "playback_service",
                            event = "state_changed",
                            fields = mapOf(
                                "state" to playbackStateName(playbackState),
                                "playWhenReady" to this@apply.playWhenReady,
                                "mediaItemCount" to this@apply.mediaItemCount,
                                "mediaId" to this@apply.currentMediaItem?.mediaId,
                                "positionMs" to this@apply.currentPosition.coerceAtLeast(0L),
                                "bufferedPositionMs" to this@apply.bufferedPosition,
                                "totalBufferedMs" to this@apply.totalBufferedDuration,
                                "isLoading" to this@apply.isLoading,
                            ),
                        )
                        smartAutoMixer?.onMainPlayerEvent()
                        when (playbackState) {
                            Player.STATE_IDLE -> {
                                cancelBufferStallCheck()
                                trackCacheWarmer?.cancel()
                                keepMediaNotificationAlive(this@apply, "idle")
                            }
                            Player.STATE_ENDED -> {
                                cancelBufferStallCheck()
                                trackCacheWarmer?.cancel()
                            }
                            Player.STATE_BUFFERING,
                            Player.STATE_READY -> {
                                if (playWhenReady && mediaItemCount > 0) {
                                    notificationPlayer?.armRecoveryWindow()
                                    mediaSession?.let { session ->
                                        updateNotificationSafely(session, true, "state-$playbackState")
                                    }
                                }
                                if (playbackState == Player.STATE_READY) {
                                    if (lowerQualityRecoveryToken == null) {
                                        clearBadSourceRecovery(this@apply.currentMediaItem?.mediaId)
                                    }
                                    // 到 READY = 这一刻加载是通的:撤掉待检查、重置该首的重踢预算。
                                    cancelBufferStallCheck()
                                    resetBufferStallAttempts()
                                    if (playWhenReady) {
                                        // 开始整曲灌缓存(幂等):整曲落盘后当前曲播放彻底脱离网络
                                        trackCacheWarmer?.maybeWarmCurrent(this@apply)
                                    } else {
                                        trackCacheWarmer?.cancel()
                                    }
                                } else if (playWhenReady && mediaItemCount > 0) {
                                    // 播放已重新进入 BUFFERING，先把带宽全部让给播放器。
                                    trackCacheWarmer?.cancel()
                                    // 进入 BUFFERING 且想播 —— 排一个延时检查,后台静默卡死时兜底重踢。
                                    scheduleBufferStallCheck(this@apply)
                                } else {
                                    trackCacheWarmer?.cancel()
                                }
                            }
                        }
                    }

                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        publishPreparationGate(this@apply)
                        if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM &&
                            smartAutoMixer?.isMixtapeWaitingForSplice() == true
                        ) {
                            DiagnosticsLogStore.record(
                                area = "dj",
                                event = "mixtape_stopped_before_unmixed_boundary",
                                fields = playerFields(this@apply),
                            )
                        }
                        DiagnosticsLogStore.record(
                            area = "playback_service",
                            event = "play_when_ready_changed",
                            fields = playerFields(this@apply) + mapOf(
                                "playWhenReady" to playWhenReady,
                                "reason" to playWhenReadyReason(reason),
                            ),
                        )
                        // 进度看门狗随"想播"开关:想播就盯,暂停就歇(playWhenReady 不受 buffering/ready 抖动影响)
                        if (playWhenReady) {
                            manuallyPausedMediaId = null
                            armProgressWatchdog(this@apply)
                        } else {
                            cancelPendingSourceRefresh(this@apply, "play-when-ready-$reason")
                            if (BuildConfig.THREE_CHANNELS) bufferExhaustion.reset()
                            cancelProgressWatchdog()
                            trackCacheWarmer?.cancel()
                            disarmNetworkRecovery()
                        }
                        if (playWhenReady) {
                            // Android 15+ 后台申请焦点之前必须已有前台服务。
                            notificationPlayer?.armRecoveryWindow()
                            mediaSession?.let { session ->
                                updateNotificationSafely(session, true, "play-when-ready")
                            }
                            // 会话命令在转发前申请焦点。内部恢复、切歌等直接操作 ExoPlayer 的路径在此兜底。
                            if (!requestAudioFocusForPlayback("play-when-ready")) {
                                pauseWithoutResume("focus-request-denied")
                                return
                            }
                            clearAudioFocusAutoResume("playing")
                            if (this@apply.playbackState == Player.STATE_READY) {
                                trackCacheWarmer?.maybeWarmCurrent(this@apply)
                            }
                        } else if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ||
                            autoResumeStateFor(this@apply) == null
                        ) {
                            // 内部自动暂停直接操作底层播放器。显式暂停已由会话入口清空续播意图。
                            val cause = "play-when-ready-${playWhenReadyReason(reason)}"
                            clearAudioFocusAutoResume(cause)
                            abandonAudioFocus(cause)
                        }
                        updateInterruptionMonitoring()
                        if (!playWhenReady && BuildConfig.THREE_CHANNELS) {
                            AppleNowPlaying.active.value?.let { owner ->
                                retainNativeForegroundForApple(owner)
                                updateAppleForeground(ApplePlaybackNotification.card.value, AppForeground.isForeground.value)
                            }
                        }
                    }

                    override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                        if (playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE) return
                        DiagnosticsLogStore.record(
                            area = "playback_service",
                            event = "playback_suppressed",
                            fields = playerFields(this@apply) + mapOf(
                                "reason" to playbackSuppressionReasonName(playbackSuppressionReason),
                            ),
                        )
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (isPlaying && BuildConfig.THREE_CHANNELS && AppleNowPlaying.active.value != null) {
                            // A focus callback can resume the native item that was parked for Apple playback.
                            if (!ListenTogetherHost.isActive && parkedNativeMediaId != null &&
                                this@apply.currentMediaItem?.mediaId == parkedNativeMediaId) {
                                pauseWithoutResume("apple_parked_native_item")
                                return
                            }
                            AppleNowPlaying.clear(pause = true)
                        }
                        publishPreparationGate(this@apply)
                        smartAutoMixer?.onMainPlayerEvent()
                        DiagnosticsLogStore.record(
                            area = "playback_service",
                            event = "is_playing_changed",
                            fields = playerFields(this@apply) + mapOf("isPlaying" to isPlaying),
                        )
                        if (isPlaying) {
                            // 重缓冲或交接也会触发 isPlaying，不在此抢回焦点或重置降音。
                            disarmNetworkRecovery()
                            notificationPlayer?.clearRecoveryWindow()
                            mediaSession?.let { session ->
                                updateNotificationSafely(session, true, "playing")
                            }
                        }
                        updateInterruptionMonitoring()
                    }
                })
            }
        // 普通单播放器接歌不分配辅助播放器。双播放器仅按对应过渡策略延迟创建。
        val auxRenderersFactory = audioRenderers(false, auxPlaybackGain, auxTransitionFx)
        val auxiliary = lazy(LazyThreadSafetyMode.NONE) {
            ExoPlayer.Builder(this)
                .setRenderersFactory(auxRenderersFactory)
                .setMediaSourceFactory(DefaultMediaSourceFactory(cacheDataSourceFactory))
                .setAudioAttributes(musicAttrs, /* handleAudioFocus = */ false)
                .setLoadControl(
                    DefaultLoadControl.Builder()
                        .setBufferDurationsMs(12_000, 20_000, 500, 1_000)
                        .setPrioritizeTimeOverSizeThresholds(true)
                        .build(),
                )
                .build()
                .apply { setWakeMode(C.WAKE_MODE_NETWORK) }
        }
        crossfadeController = CrossfadeController(
            mainPlayer = player,
            auxiliary = auxiliary,
            auxGain = auxPlaybackGain,
            mainFx = mainTransitionFx,
            auxFx = auxTransitionFx,
            onResult = { result -> smartAutoMixer?.onRealtimeCrossfadeResult(result) },
            seekLagPrefs = getSharedPreferences("pipo-crossfade", MODE_PRIVATE),
        )

        val spliceCoordinator = spliceSourceFactory?.let { factory ->
            SpliceCoordinator(this, player, factory, serviceScope, { mainPcmEncoding }) { pairKey, args ->
                withContext(Dispatchers.IO) { PipoGraph.repository.audioRenderSplice(pairKey, args) }
            }.also { coordinator ->
                player.addListener(coordinator)
                SpliceRuntime.coordinator = coordinator
            }
        }

        smartAutoMixer = SmartAutoMixer(
            mainPlayer = player,
            featuresStore = PipoGraph.audioFeaturesStore,
            structureStore = PipoGraph.trackStructureStore,
            // 风格目录缺失/损坏时退化为无风格：真重叠不可用，只剩去静音与自然 gapless。
            styles = runCatching { TransitionStyleCatalog.styles(this) }
                .onFailure {
                    DiagnosticsLogStore.record(
                        area = "automix",
                        event = "transition_styles_load_failed",
                        fields = mapOf("errorType" to it::class.java.simpleName, "message" to it.message),
                    )
                }
                .getOrDefault(emptyList()),
            styleFeedback = StyleFeedbackStore(this),
            // 渲染桥接片段是 CPU 密集的整段解码 + 变速 + 效果，放到 IO 线程，结果回主线程。
            renderer = TransitionRenderer { pairKey, args, onResult ->
                serviceScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching { PipoGraph.repository.audioRenderTransition(pairKey, args) }
                            .onFailure {
                                DiagnosticsLogStore.record(
                                    area = "automix",
                                    event = "smart_transition_render_error",
                                    fields = mapOf("errorType" to it::class.java.simpleName, "message" to it.message),
                                )
                            }
                            .getOrNull()
                    }
                    onResult(result)
                }
            },
            crossfadeController = crossfadeController,
            spliceCoordinator = spliceCoordinator,
            lyricsLoader = ::loadLyricsForPlanning,
        )

        trackCacheWarmer = TrackCacheWarmer(this, serviceScope)
        BackgroundAgentContinuation.bind(applicationContext, serviceScope, player, urlResolver, mediaFactory, ::trackForMediaItem)

        // 通知栏 / 锁屏的"点击区"指回主 Activity —— 没有这条，状态栏播放卡片被
        // 点击后系统找不到目标，整个通知体验不通畅。
        val activityClass = Class.forName("app.pipo.nativeapp.MainActivity")
        val sessionActivity = PendingIntent.getActivity(
            this,
            0,
            Intent(this, activityClass).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE,
        )

        val sessionPlayer = RecoveringNotificationPlayer(
            playerForRecovery = player,
            onPlayWhenReadyCommand = ::handleSessionPlayWhenReadyCommand,
            canResumeAtCurrentPosition = {
                smartAutoMixer?.canResumeAtCurrentPosition() != false &&
                    (player.playWhenReady || requestAudioFocusForPlayback("session-play"))
            },
            shouldPlayOnSkip = {
                manuallyPausedMediaId != null && manuallyPausedMediaId == player.currentMediaItem?.mediaId &&
                    autoResumeState == null && !isInCommunicationMode() && !ListenTogetherHost.isActive
            },
            onStopCommand = ::handleSessionStopCommand,
        ).also {
            notificationPlayer = it
            it.splice = spliceCoordinator
        }
        val session = MediaLibrarySession.Builder(this, sessionPlayer, libraryCallback)
            .setSessionActivity(sessionActivity)
            .build()
        mediaSession = session
        if (BuildConfig.THREE_CHANNELS) serviceScope.launch {
            AppleNowPlaying.active.collect { active ->
                parkedNativeMediaId = if (active == null) null else player.currentMediaItem?.mediaId
                if (active == null || ListenTogetherHost.isActive) {
                    val wasHoldingNativeForeground = nativeForegroundHandoffOwner != null
                    clearNativeForegroundHandoff()
                    lastAppleForegroundWait = null
                    if (wasHoldingNativeForeground && !player.playWhenReady && !ListenTogetherHost.isActive) {
                        updateNotificationSafely(session, false, "apple-handoff-cancelled")
                    }
                    return@collect
                }
                retainNativeForegroundForApple(active)
                pauseWithoutResume("apple_music")
                updateAppleForeground(ApplePlaybackNotification.card.value, AppForeground.isForeground.value)
                if (!appleForeground && nativeForegroundHandoffOwner !== active) removeDisplacedNativeNotification()
            }
        }
        if (BuildConfig.THREE_CHANNELS) serviceScope.launch {
            var wasForeground = AppForeground.isForeground.value
            combine(ApplePlaybackNotification.card, AppForeground.isForeground) { card, foreground ->
                card to foreground
            }.collect { (card, foreground) ->
                if (foreground && !wasForeground && !appleForeground) appleForegroundAttempted = false
                wasForeground = foreground
                updateAppleForeground(card, foreground)
            }
        }
        LocalLyricClock.attach(sessionPlayer)
        ListenTogetherHost.attach(ListenTogetherPlayback(sessionPlayer, ::trackForMediaItem) { activePlayer ->
            session.setPlayer(activePlayer)
        })
        serviceScope.launch {
            LiveAudioFocus.active.collect { active ->
                updateDuckingGain()
                if (!active && !ListenTogetherHost.isActive && player.playWhenReady &&
                    focusState == FocusState.None && !requestAudioFocusForPlayback("live-call-ended")
                ) {
                    pauseWithoutResume("live-call-focus-denied")
                }
                updateInterruptionMonitoring()
            }
        }
        serviceScope.launch {
            PipoGraph.repository.settings.collect { settings ->
                updateConcurrentPlayback(settings.allowConcurrentPlayback)
                originalOutput.onPlaybackModeChanged()
            }
        }
        serviceScope.launch {
            DjMode.session.map { it != null }.distinctUntilChanged().drop(1).collect {
                originalOutput.onPlaybackModeChanged()
                applyTrackLoudness(player.currentMediaItem)
            }
        }
        monitorForegroundPromotionRetry()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SHOW_APPLE_CARD && BuildConfig.THREE_CHANNELS) {
            appleServiceStartId = startId
            val request = pendingAppleForegroundStart?.takeIf {
                it.requestedAtMs == intent.getLongExtra(EXTRA_APPLE_FOREGROUND_REQUEST_TIME, -1L)
            }
            if (request != null) pendingAppleForegroundStart = null
            val card = ApplePlaybackNotification.card.value
            if (request != null) appleForegroundStartRequest = request.takeIf {
                card?.playing == true && it.isValidFor(card.owner)
            }
            updateAppleForeground(card, AppForeground.isForeground.value)
            if (!appleForeground && nativeForegroundHandoffOwner == null) stopAppleOnlyService()
            return START_NOT_STICKY
        }
        // 耳机按键可通过 startForegroundService 冷启动。先展示真实的恢复中媒体通知，
        // 再异步解析已保存队列，不能把系统的前台启动时限耗在网络请求上。
        if (intent?.action == Intent.ACTION_MEDIA_BUTTON &&
            !isPlaybackOngoing && mediaSession?.player?.mediaItemCount == 0
        ) {
            val started = runCatching { startResumptionForeground() }.onFailure { error ->
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "resumption_foreground_failed",
                    fields = mapOf("errorType" to error::class.java.simpleName, "message" to error.message),
                )
            }
            if (started.isFailure) {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun updateAppleForeground(card: ApplePlaybackNotification.Card?, appInForeground: Boolean) {
        val active = AppleNowPlaying.active.value
        val player = mediaSession?.player
        val nativeWantsPlayback = player?.let { it.playWhenReady && it.mediaItemCount > 0 } == true
        if (card?.playing == true && card.owner === active && !ListenTogetherHost.isActive &&
            !nativeWantsPlayback) {
            appleForegroundExit?.cancel()
            appleForegroundExit = null
            if (appleForeground) {
                appleForegroundOwner = card.owner
                appleForegroundStartRequest = null
                return
            }
            val requestedInForeground = appleForegroundStartRequest?.isValidFor(card.owner) == true
            appleForegroundStartRequest = null
            if (appleForegroundAttempted) return
            if (!(appInForeground || requestedInForeground || isPlaybackOngoing || resumptionForegroundStarted ||
                    nativeForegroundHandoffOwner === card.owner)) {
                logAppleForegroundWait(card.owner, "background_start_not_eligible")
                return
            }
            appleForegroundAttempted = true
            try {
                startForeground(ApplePlaybackNotification.ID, card.notification)
            } catch (error: RuntimeException) {
                // The ordinary Apple card is already posted. Do not retry on progress or artwork updates.
                DiagnosticsLogStore.record("playback_service", "apple_foreground_failed",
                    mapOf("errorType" to error.javaClass.simpleName, "appForeground" to appInForeground,
                        "foregroundRequest" to requestedInForeground))
                stopAppleOnlyService()
                return
            }
            appleForegroundOwner = card.owner
            lastAppleForegroundWait = null
            clearNativeForegroundHandoff()
            removeDisplacedNativeNotification()
            finishResumptionForeground()
            DiagnosticsLogStore.record("playback_service", "apple_foreground_started",
                mapOf("appForeground" to appInForeground, "foregroundRequest" to requestedInForeground))
            return
        }

        if (!appleForeground && active != null && !ListenTogetherHost.isActive) {
            if (card == null || card.owner !== active) logAppleForegroundWait(active, "waiting_for_card")
            else if (card.playing && nativeWantsPlayback) logAppleForegroundWait(active, "waiting_for_native_pause")
        }

        val owner = appleForegroundOwner
        val nativeHandoff = owner != null && shouldKeepForegroundForNative(owner)
        if (owner != null && (nativeHandoff || shouldKeepAppleHandoff(owner))) {
            if (appleForegroundExit?.isActive != true || nativeHandoff != appleForegroundExitForNative) {
                appleForegroundExit?.cancel()
                appleForegroundExitForNative = nativeHandoff
                val timeout = if (nativeHandoff) APPLE_TO_NATIVE_FOREGROUND_TIMEOUT_MS else APPLE_FOREGROUND_TRANSITION_TIMEOUT_MS
                DiagnosticsLogStore.record("playback_service", "apple_foreground_handoff_held",
                    mapOf("toNative" to nativeHandoff))
                appleForegroundExit = serviceScope.launch {
                    if (nativeHandoff) {
                        delay(timeout)
                    } else {
                        withTimeoutOrNull(timeout) {
                            while (shouldKeepAppleHandoff(owner)) delay(100L)
                        }
                    }
                    appleForegroundExit = null
                    if (appleForegroundOwner === owner) {
                        val latest = ApplePlaybackNotification.card.value
                        if (latest == null || latest.owner !== owner || !latest.playing || AppleNowPlaying.active.value !== owner ||
                            mediaSession?.player?.playWhenReady == true || ListenTogetherHost.isActive) {
                            finishAppleForeground("handoff_ended")
                        }
                    }
                }
            }
            return
        }
        if (card != null && card.owner === active && !card.playing && nativeForegroundHandoffOwner === active &&
            !shouldKeepAppleHandoff(card.owner)) {
            clearNativeForegroundHandoff()
            removeDisplacedNativeNotification()
        }
        val reason = if (card?.owner === owner) "paused_or_native" else "projection_lost"
        finishAppleForeground(reason)
    }

    private fun logAppleForegroundWait(owner: AppleQueue, reason: String) {
        val wait = owner to reason
        if (lastAppleForegroundWait == wait) return
        lastAppleForegroundWait = wait
        DiagnosticsLogStore.record("playback_service", "apple_foreground_wait", mapOf("reason" to reason))
    }

    private fun shouldKeepAppleHandoff(owner: AppleQueue): Boolean {
        if (AppleNowPlaying.active.value !== owner || ListenTogetherHost.isActive || resumptionForegroundStarted ||
            mediaSession?.player?.playWhenReady == true) return false
        val card = ApplePlaybackNotification.card.value
        if (card != null && (card.owner !== owner || card.playing)) return false
        return owner.handoffPending || (!owner.remote.recentlyControlled() &&
            (MixedPlayback.switching || AppleNowPlaying.selecting))
    }

    private fun shouldKeepForegroundForNative(owner: AppleQueue): Boolean {
        val card = ApplePlaybackNotification.card.value
        val alreadyWaiting = appleForegroundExitForNative && appleForegroundExit?.isActive == true
        return AppleNowPlaying.active.value == null && (card == null || card.owner === owner) &&
            !ListenTogetherHost.isActive && !resumptionForegroundStarted &&
            (alreadyWaiting || MixedPlayback.switching || MixedPlayback.nativeActive)
    }

    private fun retainNativeForegroundForApple(owner: AppleQueue) {
        if (appleForeground || !isPlaybackOngoing || resumptionForegroundStarted || ListenTogetherHost.isActive ||
            nativeForegroundHandoffOwner === owner) return
        clearNativeForegroundHandoff()
        nativeForegroundHandoffOwner = owner
        nativeForegroundHandoff = serviceScope.launch {
            delay(NATIVE_TO_APPLE_FOREGROUND_TIMEOUT_MS)
            nativeForegroundHandoff = null
            nativeForegroundHandoffOwner = null
            if (AppleNowPlaying.active.value === owner) {
                removeDisplacedNativeNotification()
                DiagnosticsLogStore.record("playback_service", "native_to_apple_foreground_timeout")
            }
        }
    }

    private fun clearNativeForegroundHandoff() {
        nativeForegroundHandoff?.cancel()
        nativeForegroundHandoff = null
        nativeForegroundHandoffOwner = null
    }

    private fun removeDisplacedNativeNotification() {
        if (mediaSession?.player?.playWhenReady != false || ListenTogetherHost.isActive || resumptionForegroundStarted) return
        if (!appleForeground) stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID)
    }

    private fun suppressIdleNativeNotification(session: MediaSession): Boolean {
        val waitingForApple = nativeForegroundHandoffOwner?.let { it === AppleNowPlaying.active.value } == true
        val player = session.player
        return (appleForeground || waitingForApple) && (!player.playWhenReady || player.mediaItemCount == 0) &&
            !ListenTogetherHost.isActive
    }

    private fun finishAppleForeground(reason: String) {
        appleForegroundExit?.cancel()
        appleForegroundExit = null
        appleForegroundAttempted = false
        if (appleForeground) {
            appleForegroundOwner = null
            // Keep the existing projection notification on pause. A released card must disappear.
            stopForeground(STOP_FOREGROUND_DETACH)
            if (ApplePlaybackNotification.card.value == null) {
                getSystemService(NotificationManager::class.java).cancel(ApplePlaybackNotification.ID)
            }
            DiagnosticsLogStore.record("playback_service", "apple_foreground_stopped", mapOf("reason" to reason))
        }
        stopAppleOnlyService()
    }

    private fun stopAppleOnlyService() {
        if (resumptionForegroundStarted || nativeForegroundHandoffOwner != null ||
            mediaSession?.player?.let { it.playWhenReady || it.mediaItemCount > 0 } == true) return
        val startId = appleServiceStartId ?: return
        appleServiceStartId = null
        stopSelfResult(startId)
    }

    private fun startResumptionForeground() {
        val session = mediaSession ?: return
        if (resumptionForegroundStarted) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(RESUMPTION_CHANNEL_ID, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW),
        )
        val notification = NotificationCompat.Builder(this, RESUMPTION_CHANNEL_ID)
            .setSmallIcon(androidx.media3.session.R.drawable.media3_notification_small_icon)
            .setContentTitle(getString(R.string.app_name))
            .setContentIntent(session.sessionActivity)
            .setStyle(MediaStyleNotificationHelper.MediaStyle(session))
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        startForeground(RESUMPTION_NOTIFICATION_ID, notification)
        resumptionForegroundStarted = true
        armResumptionForegroundTimeout()
    }

    private fun armResumptionForegroundTimeout() {
        if (!resumptionForegroundStarted) return
        resumptionForegroundTimeoutJob?.cancel()
        val resumptionEpoch = playbackResumptionEpoch
        resumptionForegroundTimeoutJob = serviceScope.launch {
            delay(PLAYBACK_RESUMPTION_TIMEOUT_MS)
            if (!resumptionForegroundStarted || resumptionEpoch != playbackResumptionEpoch) return@launch
            playbackResumptionJob?.cancel()
            finishResumptionForeground()
        }
    }

    private fun finishResumptionForeground() {
        if (!resumptionForegroundStarted) return
        resumptionForegroundStarted = false
        resumptionForegroundTimeoutJob?.cancel()
        resumptionForegroundTimeoutJob = null
        // Media3 接管后仅移除启动通知，不能停止它刚刚建立的前台身份。
        if (!isPlaybackOngoing && !appleForeground) stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(RESUMPTION_NOTIFICATION_ID)
        if (!isPlaybackOngoing && !appleForeground && AppleNowPlaying.active.value == null &&
            mediaSession?.player?.mediaItemCount == 0) stopSelf()
    }

    private fun retainForegroundForAutoResume(player: Player): Boolean {
        return isPlaybackOngoing && autoResumeStateFor(player) != null &&
            SystemClock.elapsedRealtime() < autoResumeForegroundUntilMs
    }

    private fun installMediaNotificationProvider() {
        val delegate = DefaultMediaNotificationProvider.Builder(this).build()
        var generation = 0L
        setMediaNotificationProvider(object : MediaNotification.Provider by delegate {
            override fun createNotification(
                session: MediaSession,
                mediaButtonPreferences: ImmutableList<CommandButton>,
                actionFactory: MediaNotification.ActionFactory,
                onNotificationChangedCallback: MediaNotification.Provider.Callback,
            ): MediaNotification {
                val expectedGeneration = ++generation
                return delegate.createNotification(session, mediaButtonPreferences, actionFactory) { notification ->
                    if (generation == expectedGeneration && mediaSession === session &&
                        !suppressIdleNativeNotification(session)) {
                        if (retainForegroundForAutoResume(session.player)) {
                            // Media3 1.5.1 的异步封面回调绕过 service override，会按暂停态降级。
                            // 宽限期间只更新通知内容，不改变已存在的前台服务身份。
                            notification.notification.extras.putParcelable(Notification.EXTRA_MEDIA_SESSION, session.platformToken)
                            getSystemService(NotificationManager::class.java)
                                .notify(notification.notificationId, notification.notification)
                        } else {
                            onNotificationChangedCallback.onNotificationChanged(notification)
                        }
                    }
                }
            }
        })
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaSession
    }

    private fun currentPlaybackResumption(player: Player): MediaSession.MediaItemsWithStartPosition {
        val items = currentQueuePlayableItems(player)
        val startIndex = if (items.isEmpty()) C.INDEX_UNSET else player.currentMediaItemIndex.coerceIn(0, items.lastIndex)
        val positionMs = if (items.isEmpty()) C.TIME_UNSET else player.currentPosition.coerceAtLeast(0L)
        return MediaSession.MediaItemsWithStartPosition(items, startIndex, positionMs)
    }

    private fun libraryRootItem(): MediaItem {
        return browserFolder(
            mediaId = LIBRARY_ROOT_ID,
            title = "Pipo",
            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
        )
    }

    private fun currentQueueFolder(player: Player): MediaItem {
        val count = player.mediaItemCount
        val title = if (count > 0) "播放队列" else "Pipo"
        return browserFolder(
            mediaId = CURRENT_QUEUE_ID,
            title = title,
            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
        )
    }

    private fun browserFolder(mediaId: String, title: String, mediaType: Int): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setMediaType(mediaType)
            .build()
        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(metadata)
            .build()
    }

    private fun currentQueueBrowserItems(player: Player): List<MediaItem> {
        return currentQueuePlayableItems(player).map(::decoratePlayableBrowserItem)
    }

    private fun currentQueuePlayableItems(player: Player): List<MediaItem> {
        return (0 until player.mediaItemCount).map { index -> player.getMediaItemAt(index) }
    }

    private fun decoratePlayableBrowserItem(item: MediaItem): MediaItem {
        return item.buildUpon()
            .setMediaMetadata(playableMetadata(item.mediaMetadata))
            .build()
    }

    private fun metadataOnlyTrackItem(track: NativeTrack): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
            .setArtworkUri(secureArtworkUri(track.artworkUrl))
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .build()
        return MediaItem.Builder()
            .setMediaId(track.id)
            .setMediaMetadata(metadata)
            .build()
    }

    private fun playableMetadata(metadata: MediaMetadata): MediaMetadata {
        return metadata.buildUpon()
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .build()
    }

    private fun secureArtworkUri(url: String?): Uri? {
        val value = url?.takeIf { it.isNotBlank() } ?: return null
        val secureUrl = if (value.startsWith("http://")) {
            value.replaceFirst("http://", "https://")
        } else {
            value
        }
        return runCatching { Uri.parse(secureUrl) }.getOrNull()
    }

    private fun pagedItems(items: List<MediaItem>, page: Int, pageSize: Int): List<MediaItem> {
        if (page < 0 || pageSize <= 0) return emptyList()
        val from = page.toLong() * pageSize.toLong()
        if (from > Int.MAX_VALUE || from >= items.size) return emptyList()
        val start = from.toInt()
        val end = (start + pageSize).coerceAtMost(items.size)
        return items.subList(start, end)
    }

    private suspend fun resolveAssistantMediaItems(mediaItems: List<MediaItem>): MutableList<MediaItem> {
        val resolved = mutableListOf<MediaItem>()
        for (item in mediaItems) {
            resolveAssistantMediaItem(item)?.let { resolved += it }
        }
        return resolved
    }

    private suspend fun resolveAssistantMediaItem(item: MediaItem): MediaItem? {
        if (item.localConfiguration?.uri != null) {
            return decoratePlayableBrowserItem(item)
        }

        findCurrentQueueMediaItem(item.mediaId)?.let { queueItem ->
            if (queueItem.localConfiguration?.uri != null) return decoratePlayableBrowserItem(queueItem)
        }

        item.requestMetadata.mediaUri?.let { mediaUri ->
            return item.buildUpon()
                .setUri(mediaUri)
                .setMediaMetadata(playableMetadata(item.mediaMetadata))
                .build()
        }

        mediaIdTrackId(item.mediaId)?.let { trackId ->
            val fresh = withContext(Dispatchers.IO) {
                urlResolver.fetchPlayable(trackId)
            }
            if (fresh != null) {
                return item.buildUpon()
                    .setMediaId(trackId.toString())
                    .setUri(fresh.url)
                    .setCustomCacheKey(fresh.cacheKey)
                    .setMediaMetadata(playableMetadata(item.mediaMetadata))
                    .build()
            }
        }

        val query = queryFromRequestedItem(item) ?: return null
        val candidates = withContext(Dispatchers.IO) {
            val candidates = runCatching {
                PipoGraph.music.searchCandidates(query, ASSISTANT_SEARCH_LIMIT)
            }.getOrDefault(emptyList())
            assistantSearchCandidates(query, candidates)
        }
        if (candidates.isEmpty()) {
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "assistant_media_search_rejected",
                fields = mapOf(
                    "query" to query,
                    "requestedItem" to item.mediaItemSummary(),
                ),
            )
            return null
        }
        val track = urlResolver.resolveFirstPlayable(candidates, ASSISTANT_PLAY_SCAN_LIMIT) ?: return null
        return mediaFactory.toMediaItem(track)
    }

    private fun assistantSearchCandidates(query: String, candidates: List<NativeTrack>): List<NativeTrack> {
        val normalizedQuery = normalizeAssistantSearchText(query)
        val queryTokens = assistantSearchTokens(normalizedQuery)
        if (normalizedQuery.isBlank() && queryTokens.isEmpty()) return emptyList()
        return candidates.filter { track ->
            assistantQueryMatchesTrack(normalizedQuery, queryTokens, track)
        }
    }

    private fun assistantQueryMatchesTrack(
        normalizedQuery: String,
        queryTokens: List<String>,
        track: NativeTrack,
    ): Boolean {
        val title = normalizeAssistantSearchText(track.title)
        val artist = normalizeAssistantSearchText(track.artist)
        val album = normalizeAssistantSearchText(track.album)
        val combined = listOf(title, artist, album)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        if (combined.isBlank()) return false
        if (normalizedQuery.isNotBlank() && combined.contains(normalizedQuery)) return true
        if (title.isNotBlank() && normalizedQuery.isNotBlank()) {
            if (title == normalizedQuery) return true
            if (title.contains(normalizedQuery) || normalizedQuery.contains(title)) return true
            if (assistantCloseEnough(normalizedQuery, title)) return true
        }
        if (queryTokens.isEmpty()) return false
        val trackTokens = assistantSearchTokens(combined)
        return queryTokens.all { token ->
            combined.contains(token) || trackTokens.any { candidate -> assistantCloseEnough(token, candidate) }
        }
    }

    private fun normalizeAssistantSearchText(value: String?): String {
        if (value.isNullOrBlank()) return ""
        return buildString(value.length) {
            value.lowercase(Locale.ROOT).forEach { ch ->
                append(if (ch.isLetterOrDigit()) ch else ' ')
            }
        }.trim().replace(Regex("\\s+"), " ")
    }

    private fun assistantSearchTokens(value: String): List<String> {
        if (value.isBlank()) return emptyList()
        return value.split(' ')
            .map { it.trim() }
            .filter { it.length >= 2 && it !in ASSISTANT_QUERY_STOP_WORDS }
    }

    private fun assistantCloseEnough(left: String, right: String): Boolean {
        if (left.isBlank() || right.isBlank()) return false
        val maxLen = maxOf(left.length, right.length)
        val allowedDistance = when {
            maxLen <= 5 -> 1
            maxLen <= 12 -> 2
            else -> 3
        }
        if (kotlin.math.abs(left.length - right.length) > allowedDistance) return false
        return boundedEditDistance(left, right, allowedDistance) <= allowedDistance
    }

    private fun boundedEditDistance(left: String, right: String, maxDistance: Int): Int {
        if (left == right) return 0
        var previous = IntArray(right.length + 1) { it }
        var current = IntArray(right.length + 1)
        for (i in 1..left.length) {
            current[0] = i
            var rowMin = current[0]
            for (j in 1..right.length) {
                val cost = if (left[i - 1] == right[j - 1]) 0 else 1
                current[j] = minOf(
                    previous[j] + 1,
                    current[j - 1] + 1,
                    previous[j - 1] + cost,
                )
                rowMin = minOf(rowMin, current[j])
            }
            if (rowMin > maxDistance) return maxDistance + 1
            val swap = previous
            previous = current
            current = swap
        }
        return previous[right.length]
    }

    private fun List<MediaItem>.mediaItemsSummary(): String {
        return take(4).joinToString(" | ") { it.mediaItemSummary() }
    }

    private fun MediaItem.mediaItemSummary(): String {
        val title = mediaMetadata.title?.toString().orEmpty()
        val artist = mediaMetadata.artist?.toString().orEmpty()
        val query = requestMetadata.searchQuery.orEmpty()
        return listOf(
            mediaId.takeIf { it.isNotBlank() }?.let { "id=$it" },
            title.takeIf { it.isNotBlank() }?.let { "title=$it" },
            artist.takeIf { it.isNotBlank() }?.let { "artist=$it" },
            query.takeIf { it.isNotBlank() }?.let { "query=$it" },
        ).filterNotNull().joinToString(",").take(220)
    }

    private fun findCurrentQueueMediaItem(mediaId: String): MediaItem? {
        if (mediaId.isBlank()) return null
        val player = mediaSession?.player ?: return null
        return (0 until player.mediaItemCount)
            .firstNotNullOfOrNull { index ->
                player.getMediaItemAt(index).takeIf { it.mediaId == mediaId }
            }
    }

    private fun mediaIdTrackId(mediaId: String): Long? {
        if (mediaId.isBlank()) return null
        val raw = mediaId.removePrefix(TRACK_MEDIA_ID_PREFIX)
        return raw.toLongOrNull()
    }

    /** MediaItem survives service ownership changes; preserve provider identity for URL refresh. */
    /**
     * 切歌规划要靠歌词判断“唱没唱完 / 第一句在哪”，而界面层只在 App 前台时取歌词；后台听歌时由这里补上。
     * 没有歌词的歌隔一段时间才重试，不随每次重新规划打接口。
     */
    private fun loadLyricsForPlanning(track: NativeTrack) {
        val now = SystemClock.elapsedRealtime()
        val lastAttemptMs = planningLyricsAttempts[track.id]
        if (lastAttemptMs != null && now - lastAttemptMs < PLANNING_LYRICS_RETRY_MS) return
        planningLyricsAttempts[track.id] = now
        serviceScope.launch(Dispatchers.IO) {
            val lines = try {
                PipoGraph.repository.lyricsForTrack(track)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                emptyList()
            }
            if (lines.isNotEmpty()) {
                DjLyricRepeats.put(track.id, lines)
                PipoGraph.trackStructureStore.putLyrics(track.id, lines)
            }
            DiagnosticsLogStore.record(
                area = "automix",
                event = "planning_lyrics_loaded",
                fields = mapOf(
                    "trackId" to track.id,
                    "lineCount" to lines.size,
                    "elapsedMs" to SystemClock.elapsedRealtime() - now,
                ),
            )
        }
    }

    private fun trackForMediaItem(spliceOrOriginal: MediaItem): NativeTrack {
        // 拼接条目是本地 WAV：持久化/续播一律用原始条目（地址、缓存键）。
        val item = SpliceRuntime.coordinator?.originalItem(spliceOrOriginal) ?: spliceOrOriginal
        val source: MusicSourceRef? = PlayerMediaFactory.sourceRefFrom(item.mediaMetadata)
        return NativeTrack(
            id = item.mediaId,
            neteaseId = if (source != null) source.neteaseId else mediaIdTrackId(item.mediaId),
            title = item.mediaMetadata.title?.toString().orEmpty(),
            artist = item.mediaMetadata.artist?.toString().orEmpty(),
            album = item.mediaMetadata.albumTitle?.toString().orEmpty(),
            artworkUrl = item.mediaMetadata.artworkUri?.toString(),
            streamUrl = item.localConfiguration?.uri?.toString() ?: PlayerMediaFactory.studioFileUriFrom(item.mediaMetadata).orEmpty(),
            streamCacheKey = item.localConfiguration?.customCacheKey,
            durationMs = item.mediaMetadata.extras
                ?.getLong(PlayerMediaFactory.SOURCE_DURATION_MS_EXTRA, 0L)
                ?: 0L,
            sourceRef = source,
            studioPlayback = PlayerMediaFactory.studioSliceFrom(item.mediaMetadata),
        )
    }

    private fun queryFromRequestedItem(item: MediaItem): String? {
        item.requestMetadata.searchQuery
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        return listOfNotNull(
            item.mediaMetadata.title?.toString(),
            item.mediaMetadata.artist?.toString(),
            item.mediaMetadata.albumTitle?.toString(),
        )
            .joinToString(" ")
            .trim()
            .takeIf { it.isNotBlank() }
    }

    private fun keepMediaNotificationAlive(player: Player, reason: String) {
        if (!player.playWhenReady || player.mediaItemCount == 0) return
        val now = SystemClock.elapsedRealtime()
        val sessionPlayer = notificationPlayer ?: return
        if (!sessionPlayer.isRecovering()) return
        if (isWaitingForBadSourceController(player, now)) {
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "keep_alive_bad_source_refresh",
                fields = playerFields(player) + mapOf("reason" to reason),
            )
            sessionPlayer.armRecoveryWindow()
            if (now - lastKeepAlivePrepareAtMs >= KEEP_ALIVE_PREPARE_COOLDOWN_MS) {
                lastKeepAlivePrepareAtMs = now
                mainHandler.post {
                    val liveSession = mediaSession ?: return@post
                    if (player.playWhenReady && player.mediaItemCount > 0) {
                        updateNotificationSafely(liveSession, true, "keep-alive-$reason-bad-source")
                    }
                }
            }
            return
        }
        if (now - lastKeepAlivePrepareAtMs < KEEP_ALIVE_PREPARE_COOLDOWN_MS) return
        lastKeepAlivePrepareAtMs = now

        mainHandler.post {
            val session = mediaSession ?: return@post
            if (!player.playWhenReady || player.mediaItemCount == 0) return@post
            if (player.playbackState == Player.STATE_IDLE) {
                // Media3 默认通知在 IDLE 时会被 cancel。恢复期先 prepare 到 BUFFERING,
                // 保住前台媒体会话；真正换 URL / 跳坏歌由服务端坏源恢复链路决定。
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "keep_alive_prepare",
                    fields = playerFields(player) + mapOf("reason" to reason),
                )
                runCatching { player.prepare() }
                    .onFailure { err ->
                        DiagnosticsLogStore.record(
                            area = "playback_service",
                            event = "keep_alive_prepare_failed",
                            fields = playerFields(player) + mapOf(
                                "reason" to reason,
                                "errorType" to err::class.java.simpleName,
                                "message" to err.message,
                            ),
                        )
                    }
            }
            mainHandler.postDelayed({
                val liveSession = mediaSession ?: return@postDelayed
                if (player.playWhenReady &&
                    player.mediaItemCount > 0 &&
                    sessionPlayer.playbackState != Player.STATE_IDLE
                ) {
                    updateNotificationSafely(liveSession, true, "keep-alive-$reason")
                }
            }, KEEP_ALIVE_NOTIFICATION_DELAY_MS)
        }
    }

    private fun armAudioFocusAutoResume(player: Player, reason: String) {
        val mediaId = player.currentMediaItem?.mediaId ?: return
        val state = AutoResumeState(mediaId, reason)
        autoResumeState = state
        if (!noisyReceiverRegistered) {
            runCatching {
                ContextCompat.registerReceiver(
                    this,
                    pausedRouteReceiver,
                    IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                noisyReceiverRegistered = true
            }.onFailure { err ->
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "paused_route_receiver_register_failed",
                    fields = mapOf("errorType" to err::class.java.simpleName),
                )
            }
        }
        autoResumeForegroundUntilMs = SystemClock.elapsedRealtime() + AUDIO_FOCUS_FOREGROUND_GRACE_MS
        audioFocusForegroundExpiryJob?.cancel()
        audioFocusForegroundExpiryJob = serviceScope.launch {
            delay(AUDIO_FOCUS_FOREGROUND_GRACE_MS)
            if (autoResumeState !== state) return@launch
            autoResumeForegroundUntilMs = 0L
            mediaSession?.let { session ->
                updateNotificationSafely(session, session.player.playWhenReady, "focus-grace-expired")
            }
        }
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "audio_focus_auto_resume_armed",
            fields = playerFields(player) + mapOf("reason" to reason),
        )
    }

    private fun autoResumeStateFor(player: Player): AutoResumeState? =
        autoResumeState?.takeIf { it.mediaId == player.currentMediaItem?.mediaId }

    /** MediaSession/锁屏/智能代理发来的显式控制命令优先级高于自动恢复。 */
    private fun handleSessionPlayWhenReadyCommand(playWhenReady: Boolean) {
        val player = mediaSession?.player ?: return
        if (playWhenReady) {
            manuallyPausedMediaId = null
            clearAudioFocusAutoResume("session-play-command")
            return
        }
        manuallyPausedMediaId = player.currentMediaItem?.mediaId
        playbackResumptionEpoch += 1L
        playbackResumptionJob?.cancel()
        finishResumptionForeground()
        disarmNetworkRecovery()
        cancelPendingSourceRefresh(player, "session-pause-command")
        // 即使 player 已处于暂停、不会再产生状态回调，也能在这里识别用户/智能控制器
        // 的明确 pause，保证之后不会被迟到的焦点回调自动拉起。
        clearAudioFocusAutoResume("session-pause-command")
        abandonAudioFocus("session-pause-command")
        trackCacheWarmer?.cancel()
    }

    private fun handleSessionStopCommand() {
        manuallyPausedMediaId = null
        playbackResumptionEpoch += 1L
        playbackResumptionJob?.cancel()
        restoredQueueJob?.cancel()
        finishResumptionForeground()
        mediaSession?.player?.let { cancelPendingSourceRefresh(it, "session-stop-command") }
        clearAudioFocusAutoResume("session-stop-command")
        abandonAudioFocus("session-stop-command")
        trackCacheWarmer?.cancel()
        disarmNetworkRecovery()
        clearBadSourceRecovery()
        cancelBufferStallCheck()
        cancelProgressWatchdog()
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "session_stop_command",
            fields = mediaSession?.player?.let(::playerFields).orEmpty(),
        )
    }

    private fun updateInterruptionMonitoring() {
        val player = notificationPlayer
        if (ListenTogetherHost.isActive || player == null ||
            (!player.playWhenReady && autoResumeStateFor(player) == null)
        ) {
            stopInterruptionMonitoring()
            return
        }
        if (!recordingCallbackRegistered) {
            runCatching {
                audioManager.registerAudioRecordingCallback(recordingCallback, mainHandler)
                recordingCallbackRegistered = true
            }.onFailure { err ->
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "audio_recording_callback_register_failed",
                    fields = mapOf("errorType" to err::class.java.simpleName),
                )
            }
        }
        if (allowConcurrentPlayback && !playbackCallbackRegistered) {
            runCatching {
                audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler)
                playbackCallbackRegistered = true
            }.onFailure { err ->
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "audio_playback_callback_register_failed",
                    fields = mapOf("errorType" to err::class.java.simpleName),
                )
            }
        }
        checkLocalInterruption()
    }

    private fun stopInterruptionMonitoring() {
        mainHandler.removeCallbacks(interruptionProbe)
        voiceInputActive = false
        localInterruptionActive = false
        localQuietUntilMs = 0L
        if (recordingCallbackRegistered) {
            recordingCallbackRegistered = false
            runCatching { audioManager.unregisterAudioRecordingCallback(recordingCallback) }
        }
        if (playbackCallbackRegistered) {
            playbackCallbackRegistered = false
            runCatching { audioManager.unregisterAudioPlaybackCallback(playbackCallback) }
        }
    }

    private fun checkLocalInterruption(
        reason: String = "local-interruption-ended",
        voiceInput: Boolean? = null,
    ) {
        mainHandler.removeCallbacks(interruptionProbe)
        val player = notificationPlayer ?: return
        val pending = autoResumeStateFor(player) != null
        if (ListenTogetherHost.isActive || (!player.playWhenReady && !pending)) {
            stopInterruptionMonitoring()
            return
        }
        val recording = !LiveAudioFocus.active.value && (voiceInput ?: runCatching {
            audioManager.activeRecordingConfigurations.any(::isVoiceInput)
        }.getOrDefault(voiceInputActive))
        if (voiceInputActive != recording) {
            voiceInputActive = recording
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "voice_input_changed",
                fields = mapOf("active" to recording, "focus" to focusState.name, "resumePending" to pending),
            )
        }
        val wasBlocked = localInterruptionActive
        localInterruptionActive = recording || (allowConcurrentPlayback &&
            (isInCommunicationMode() || audioManager.mode == AudioManager.MODE_RINGTONE ||
                audioManager.activePlaybackConfigurations.any {
                    it.audioAttributes.usage == android.media.AudioAttributes.USAGE_ALARM ||
                        it.audioAttributes.usage == android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE
                }))
        if (localInterruptionActive) {
            localQuietUntilMs = 0L
            if (player.playWhenReady && !pending && player.currentMediaItem != null) {
                pauseForInterruption(if (recording) "voice-input" else "concurrent-call-or-alarm")
                return
            }
            // 仅在打断期间复核遗漏的结束回调，不轮询其他应用的媒体播放状态。
            mainHandler.postDelayed(interruptionProbe, INTERRUPTION_RECHECK_MS)
            return
        }
        if (pending) {
            val now = SystemClock.elapsedRealtime()
            if (wasBlocked) localQuietUntilMs = now + LOCAL_QUIET_BEFORE_RESUME_MS
            if (localQuietUntilMs > now) {
                mainHandler.postDelayed(interruptionProbe, localQuietUntilMs - now)
                return
            }
            // 录音和暂时失焦可能以任意顺序结束，不能提前抢回焦点。
            if (allowConcurrentPlayback || focusState == FocusState.Held || focusState == FocusState.None) {
                resumeInterruptedPlayback(reason)
                return
            }
        }
        if (allowConcurrentPlayback) mainHandler.postDelayed(interruptionProbe, INTERRUPTION_RECHECK_MS)
    }

    // 仅观察系统提供的录音配置，不读取音频。普通应用拿不到录音方的包名。
    private fun isVoiceInput(config: AudioRecordingConfiguration): Boolean {
        if (Build.VERSION.SDK_INT >= 29 && config.isClientSilenced) return false
        return when (config.clientAudioSource) {
            MediaRecorder.AudioSource.DEFAULT,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION -> true
            else -> false
        }
    }

    private fun unregisterPausedRouteReceiver() {
        if (!noisyReceiverRegistered) return
        unregisterReceiver(pausedRouteReceiver)
        noisyReceiverRegistered = false
    }

    /**
     * 普通播放保留原始增益。DJ 根据整曲 LUFS 与峰值对齐，已渲染条目使用单位增益。
     * 缓存测量不会改动正在播放的选择，seek、接缝及辅主交权都沿用同一个值。
     */
    private fun applyTrackLoudness(mediaItem: MediaItem?) {
        val mediaId = mediaItem?.mediaId
        val isClip = mediaItem == null || mediaId == null || mediaId.startsWith("automix:") ||
            mediaId.startsWith("studio-mixtape:") || SpliceItems.isSplice(mediaItem)
        val djActive = DjMode.isActive()
        val rmsDb = if (djActive) mediaId?.let { PipoGraph.audioFeaturesStore.get(it)?.rmsDb } else null
        val player = mediaSession?.player
        val next = player?.let { live ->
            live.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET }?.let(live::getMediaItemAt)
        }
        PlaybackLoudness.retain(mediaItem, next)
        val selected = when {
            !djActive -> PlaybackLoudness.Gain(1f, "original")
            isClip -> PlaybackLoudness.Gain(1f, "neutral")
            else -> PlaybackLoudness.gainFor(mediaItem, rmsDb)
        }
        playbackGain.setLinear(selected.linear)
        if (djActive) {
            PlaybackLoudness.requestAnalysis(this, mediaItem)
            PlaybackLoudness.requestAnalysis(this, next)
        }
        DiagnosticsLogStore.record(
            area = "playback",
            event = "loudness_gain_mode",
            fields = mapOf(
                "mediaId" to mediaId, "mode" to selected.mode, "rmsDb" to rmsDb,
                "gainLinear" to selected.linear, "integratedLufs" to selected.lufs,
                "referenceLufs" to selected.referenceLufs,
            ),
        )
    }

    private fun updateConcurrentPlayback(enabled: Boolean) {
        if (allowConcurrentPlayback == enabled) return
        val player = notificationPlayer ?: return
        stopInterruptionMonitoring()
        allowConcurrentPlayback = enabled
        abandonAudioFocus("concurrent-playback-$enabled")
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "concurrent_playback_changed",
            fields = playerFields(player) + mapOf("enabled" to enabled),
        )
        if (!enabled && player.playWhenReady && !requestAudioFocusForPlayback("concurrent-playback-disabled")) {
            pauseWithoutResume("focus-request-denied")
        }
        updateInterruptionMonitoring()
    }

    private fun requestAudioFocusForPlayback(reason: String): Boolean {
        // 并播不抢焦点，本应用语音通话由 LiveAudioFocus 持有焦点。
        if (allowConcurrentPlayback || LiveAudioFocus.active.value) return true
        if (focusState == FocusState.Held || focusState == FocusState.Ducked) return true
        if (Build.VERSION.SDK_INT >= 35 && !AppForeground.isForeground.value &&
            !isPlaybackOngoing && !resumptionForegroundStarted
        ) {
            val session = mediaSession ?: return false
            if (session.player.mediaItemCount == 0) return false
            if (session.player.playbackState == Player.STATE_IDLE) session.player.prepare()
            if (!updateNotificationSafely(session, true, "before-audio-focus-$reason")) return false
        }
        // 主动重播时换用新监听器，避免上一轮排队的 GAIN 恢复已经取消的播放。
        if (audioFocusRequest != null) abandonAudioFocus("new-play-command")
        lateinit var request: AudioFocusRequest
        request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener({ change ->
                if (audioFocusRequest === request) handleAudioFocusChange(change)
            }, mainHandler)
            .build()
        val result = audioManager.requestAudioFocus(request)
        val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (granted) {
            audioFocusRequest = request
            focusState = FocusState.Held
            updateDuckingGain()
        }
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "audio_focus_request",
            fields = mapOf("reason" to reason, "result" to audioFocusRequestResultName(result)),
        )
        return granted
    }

    private fun abandonAudioFocus(reason: String) {
        val request = audioFocusRequest ?: return
        audioFocusRequest = null
        focusState = FocusState.None
        runCatching { audioManager.abandonAudioFocusRequest(request) }
        updateDuckingGain()
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "audio_focus_abandoned",
            fields = mapOf("reason" to reason),
        )
    }

    // 其他应用播放时直接响应系统焦点，不根据匿名音轨数量或页面状态推断播放。
    private fun handleAudioFocusChange(focusChange: Int) {
        if (allowConcurrentPlayback || ListenTogetherHost.isActive) return
        val player = notificationPlayer ?: return
        val wasPlaying = player.isPlaying || crossfadeController?.hasActiveAuxPlayback == true
        val pending = autoResumeStateFor(player) != null
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "audio_focus_changed",
            fields = playerFields(player) + mapOf(
                "focusChange" to audioFocusChangeName(focusChange),
                "resumePending" to pending,
            ),
        )
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                focusState = FocusState.Ducked
                updateDuckingGain()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                focusState = FocusState.TransientLoss
                if (wasPlaying || pending) {
                    pauseForInterruption("transient-focus-loss")
                } else if (player.playWhenReady) {
                    pauseWithoutResume("focus-loss-before-playback")
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> pauseWithoutResume("permanent-focus-loss")
            AudioManager.AUDIOFOCUS_GAIN -> {
                focusState = FocusState.Held
                updateDuckingGain()
                if (pending) checkLocalInterruption("audio-focus-gain")
            }
        }
    }

    private fun updateDuckingGain() {
        // 在主辅两条音频链的末端统一乘增益，避免覆盖交叉淡化或响度归一的音量。
        val gain = if (focusState == FocusState.Ducked || LiveAudioFocus.active.value) DUCK_GAIN else 1f
        playbackGain.setDuckingLinear(gain)
        auxPlaybackGain.setDuckingLinear(gain)
    }

    private fun pauseForInterruption(reason: String) {
        val player = notificationPlayer ?: return
        if (autoResumeStateFor(player) == null) {
            if (!player.playWhenReady || player.currentMediaItem == null) return
            armAudioFocusAutoResume(player, reason)
        }
        // 服务内部暂停不经过 MediaSession 的用户指令入口，避免把自动暂停识别为手动暂停。
        if (player.playWhenReady) player.playerForRecovery.pause()
    }

    private fun pauseWithoutResume(reason: String) {
        val player = notificationPlayer ?: return
        clearAudioFocusAutoResume(reason)
        if (player.playWhenReady) player.playerForRecovery.pause()
        abandonAudioFocus(reason)
    }

    private fun resumeInterruptedPlayback(reason: String) {
        val player = notificationPlayer ?: return
        val state = autoResumeStateFor(player)
        clearAudioFocusAutoResume(reason)
        if (state == null || player.playWhenReady || player.playbackState == Player.STATE_ENDED ||
            ListenTogetherHost.isActive || mediaSession?.player !== player
        ) return
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "audio_focus_auto_resume",
            fields = playerFields(player) + mapOf("reason" to reason, "cause" to state.cause),
        )
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }

    private fun clearAudioFocusAutoResume(reason: String) {
        if (autoResumeState == null) return
        autoResumeState = null
        unregisterPausedRouteReceiver()
        stopInterruptionMonitoring()
        val hadForegroundGrace = autoResumeForegroundUntilMs > 0L
        autoResumeForegroundUntilMs = 0L
        audioFocusForegroundExpiryJob?.cancel()
        audioFocusForegroundExpiryJob = null
        if (hadForegroundGrace) {
            // 已暂停时再点暂停不会产生新的 Player 回调，也需要结束前台宽限。
            mainHandler.post {
                mediaSession?.let { session ->
                    updateNotificationSafely(session, session.player.playWhenReady, "focus-cleared-$reason")
                }
            }
        }
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "audio_focus_auto_resume_cleared",
            fields = mapOf("reason" to reason),
        )
    }

    private fun isInCommunicationMode(): Boolean {
        val mode = audioManager.mode
        return mode == AudioManager.MODE_IN_CALL ||
            (mode == AudioManager.MODE_IN_COMMUNICATION && !LiveAudioFocus.active.value)
    }

    private fun recoverBadSourceOrSkip(player: Player, error: PlaybackException) {
        if (BuildConfig.THREE_CHANNELS) {
            val track = player.currentMediaItem?.let(::trackForMediaItem)
            if (track != null && player.playWhenReady && canRecoverCurrentRendition(track)) {
                if (!isActiveNetworkReady()) {
                    holdStalledTrackForNetwork(player, "bad-source-offline", player.currentPosition.coerceAtLeast(0L))
                    return
                }
                if (track.id in serviceUrlRefreshTried && canTryLowerQuality(track)) {
                    // 已经重签过，让进度看门狗确认持续耗尽，再为同一首尝试更低档。
                    return
                }
            }
        }
        if (startServiceUrlRefresh(player, error)) return
        scheduleBadSourceSkip(player, error)
    }

    private fun canRecoverCurrentRendition(track: NativeTrack): Boolean =
        DjMode.current()?.stationId == null && urlResolver.canResolveRecoveryRendition(track, lower = false)

    private fun canTryLowerQuality(track: NativeTrack): Boolean =
        bufferExhaustion.hasPlayed && lowerQualityRecoveryAttempts < MAX_LOWER_QUALITY_RECOVERIES &&
            track.streamCacheKey != lastLowerQualityRecoveryKey && canRecoverCurrentRendition(track) &&
            urlResolver.canResolveRecoveryRendition(track, lower = true)

    private suspend fun refreshPlaybackSource(track: NativeTrack): PlaybackUrlResolver.ResolvedPlaybackUrl? =
        if (BuildConfig.THREE_CHANNELS && canRecoverCurrentRendition(track)) {
            urlResolver.fetchRecoveryRendition(track, lower = false)
        } else {
            urlResolver.fetchPlayable(track)
        }

    private fun markServiceUrlRefreshReplacement(mediaId: String) {
        serviceUrlRefreshReplacementMediaId = mediaId
    }

    private fun updateServiceUrlRefreshTriedOnTransition(mediaId: String?, reason: Int): Boolean {
        val isRefreshReplacement = mediaId != null && mediaId == serviceUrlRefreshReplacementMediaId
        if (isRefreshReplacement) {
            serviceUrlRefreshReplacementMediaId = null
        }
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
            if (!isRefreshReplacement) {
                serviceUrlRefreshTried.clear()
            }
        } else {
            mediaId?.let { serviceUrlRefreshTried.remove(it) }
        }
        return isRefreshReplacement
    }

    private fun startServiceUrlRefresh(player: Player, error: PlaybackException): Boolean {
        if (!player.playWhenReady || player.mediaItemCount == 0) return false
        val mediaItem = player.currentMediaItem ?: return false
        val mediaId = mediaItem.mediaId.takeIf { it.isNotBlank() } ?: return false
        val track = trackForMediaItem(mediaItem)
        if (!track.canResolveAudio) {
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "bad_source_refresh_unavailable",
                fields = playerFields(player) + mapOf(
                    "code" to error.errorCodeName,
                    "reason" to "source-unavailable",
                ),
            )
            return false
        }
        if (badSourceRecoveryMediaId == mediaId && badSourceRefreshJob?.isActive == true) return true
        if (mediaId in serviceUrlRefreshTried) {
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "bad_source_refresh_unavailable",
                fields = playerFields(player) + mapOf(
                    "code" to error.errorCodeName,
                    "reason" to "already-tried",
                ),
            )
            return false
        }

        val token = ++badSourceSkipToken
        val selectionRevision = PlaybackSessionClock.currentSelectionRevision()
        val startPositionMs = maxOf(
            player.currentPosition.coerceAtLeast(0L),
            crossfadeController?.resumePositionMsFor(mediaId) ?: 0L,
        )
        badSourceRecoveryMediaId = mediaId
        badSourceRecoveryUntilMs = SystemClock.elapsedRealtime() + BAD_SOURCE_SERVICE_REFRESH_GRACE_MS
        notificationPlayer?.armRecoveryWindow()
        mediaSession?.let { session ->
            updateNotificationSafely(session, true, "bad-source-refresh-start")
        }
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "bad_source_refresh_start",
            fields = playerFields(player) + mapOf(
                "code" to error.errorCodeName,
                "sourceKey" to track.sourceKey,
                "resumePositionMs" to startPositionMs,
            ),
        )

        badSourceRefreshJob?.cancel()
        badSourceRefreshJob = serviceScope.launch {
            val fresh = withContext(Dispatchers.IO) {
                refreshPlaybackSource(track)
            }
            if (token != badSourceSkipToken) return@launch
            if (!player.playWhenReady || player.currentMediaItem?.mediaId != mediaId ||
                (BuildConfig.THREE_CHANNELS && (!PlaybackSessionClock.isSelectionCurrent(selectionRevision) ||
                    player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE))
            ) {
                clearBadSourceRecovery(mediaId)
                recordBadSourceSkipAbort(player, error, "changed-or-paused")
                return@launch
            }
            // 只有仍有效且已返回的请求才消耗重试机会；暂停/切歌取消不能算作已恢复。
            serviceUrlRefreshTried.add(mediaId)
            if (fresh == null) {
                clearBadSourceRecovery(mediaId)
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "bad_source_refresh_empty",
                    fields = playerFields(player) + mapOf(
                        "code" to error.errorCodeName,
                        "sourceKey" to track.sourceKey,
                    ),
                )
                if (shouldWaitForNetworkBeforeSkipping()) {
                    // 重签拿不到 URL 多半是没网,这时跳下一首同样是死的 —— 原地等网络回来续播
                    holdStalledTrackForNetwork(player, "bad-source-refresh-empty", startPositionMs)
                } else if (!BuildConfig.THREE_CHANNELS || !canTryLowerQuality(track)) {
                    scheduleBadSourceSkip(player, error)
                }
                return@launch
            }

            runCatching {
                val currentLiveItem = player.currentMediaItem ?: return@runCatching
                val itemIndex = player.currentMediaItemIndex
                if (itemIndex !in 0 until player.mediaItemCount) return@runCatching
                if (player.getMediaItemAt(itemIndex).mediaId != mediaId) return@runCatching
                // 拼接条目换签：换回原始条目，续播位置换算到原条目坐标。
                val splice = SpliceRuntime.coordinator
                val liveItem = splice?.replacementBase(currentLiveItem) ?: currentLiveItem
                val resumePositionMs = maxOf(startPositionMs, player.currentPosition.coerceAtLeast(0L)).let {
                    splice?.originalItemPositionFromItem(currentLiveItem, it) ?: it
                }
                notificationPlayer?.armRecoveryWindow()
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "bad_source_refresh_success",
                    fields = playerFields(player) + mapOf(
                        "code" to error.errorCodeName,
                        "sourceKey" to track.sourceKey,
                        "resumePositionMs" to resumePositionMs,
                    ),
                )
                if (BuildConfig.THREE_CHANNELS) markProgressWatchdogInternalSeek(resumePositionMs)
                markServiceUrlRefreshReplacement(mediaId)
                player.replaceMediaItem(
                    itemIndex,
                    liveItem.buildUpon()
                        .setUri(fresh.url)
                        .setCustomCacheKey(fresh.cacheKey)
                        .setMediaMetadata(mediaFactory.toMediaItem(fresh.applyTo(track)).mediaMetadata)
                        .build(),
                )
                player.seekTo(itemIndex, resumePositionMs)
                player.prepare()
                player.play()
                mediaSession?.let { session ->
                    updateNotificationSafely(session, true, "bad-source-refresh-success")
                }
            }.onFailure { err ->
                if (serviceUrlRefreshReplacementMediaId == mediaId) {
                    serviceUrlRefreshReplacementMediaId = null
                }
                clearBadSourceRecovery(mediaId)
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "bad_source_refresh_failed",
                    fields = playerFields(player) + mapOf(
                        "code" to error.errorCodeName,
                        "sourceKey" to track.sourceKey,
                        "errorType" to err::class.java.simpleName,
                        "message" to err.message,
                    ),
                )
                if (!BuildConfig.THREE_CHANNELS || !canTryLowerQuality(track)) scheduleBadSourceSkip(player, error)
            }
        }
        return true
    }

    private fun scheduleBadSourceSkip(player: Player, error: PlaybackException) {
        if (stopAtUnmixedMixtapeBoundary(player, "source-error")) return
        if (!player.playWhenReady || player.mediaItemCount <= 1) {
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "bad_source_no_skip",
                fields = playerFields(player) + mapOf(
                    "code" to error.errorCodeName,
                    "reason" to if (!player.playWhenReady) "not-playing" else "single-item",
                ),
            )
            return
        }
        val mediaId = player.currentMediaItem?.mediaId
        val token = ++badSourceSkipToken
        badSourceRecoveryMediaId = mediaId
        badSourceRecoveryUntilMs = SystemClock.elapsedRealtime() + BAD_SOURCE_CONTROLLER_GRACE_MS
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "bad_source_wait",
            fields = playerFields(player) + mapOf(
                "code" to error.errorCodeName,
                "graceMs" to BAD_SOURCE_CONTROLLER_GRACE_MS,
            ),
        )
        mainHandler.postDelayed({
            if (token != badSourceSkipToken) return@postDelayed
            if (stopAtUnmixedMixtapeBoundary(player, "source-error")) return@postDelayed
            if (!player.playWhenReady || player.currentMediaItem?.mediaId != mediaId) {
                clearBadSourceRecovery(mediaId)
                recordBadSourceSkipAbort(player, error, "changed-or-paused")
                return@postDelayed
            }
            val stuckState = player.playbackState == Player.STATE_IDLE ||
                player.playbackState == Player.STATE_BUFFERING
            if (!stuckState) {
                clearBadSourceRecovery(mediaId)
                recordBadSourceSkipAbort(player, error, "recovered")
                return@postDelayed
            }
            if (BuildConfig.THREE_CHANNELS && !isActiveNetworkReady() &&
                player.currentMediaItem?.let(::trackForMediaItem)?.let(::canRecoverCurrentRendition) == true
            ) {
                clearBadSourceRecovery(mediaId)
                holdStalledTrackForNetwork(player, "bad-source-offline", player.currentPosition.coerceAtLeast(0L))
                return@postDelayed
            }
            if (MixedPlayback.advanceAfterFailure(mediaId)) {
                clearBadSourceRecovery(mediaId)
                return@postDelayed
            }
            val nextIndex = player.nextMediaItemIndex
            if (nextIndex == C.INDEX_UNSET || nextIndex == player.currentMediaItemIndex) {
                clearBadSourceRecovery(mediaId)
                recordBadSourceSkipAbort(player, error, "no-next")
                return@postDelayed
            }
            runCatching {
                clearBadSourceRecovery(mediaId)
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "bad_source_skip",
                    fields = playerFields(player) + mapOf(
                        "code" to error.errorCodeName,
                        "nextIndex" to nextIndex,
                    ),
                )
                player.seekToNextMediaItem()
                player.prepare()
                player.play()
            }.onFailure { err ->
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "bad_source_skip_failed",
                    fields = playerFields(player) + mapOf(
                        "errorType" to err::class.java.simpleName,
                        "message" to err.message,
                    ),
                )
            }
        }, BAD_SOURCE_CONTROLLER_GRACE_MS)
    }

    private fun isWaitingForBadSourceController(player: Player, now: Long): Boolean {
        val mediaId = player.currentMediaItem?.mediaId ?: return false
        return mediaId == badSourceRecoveryMediaId &&
            (now < badSourceRecoveryUntilMs || badSourceRefreshJob?.isActive == true)
    }

    private fun clearBadSourceRecovery(mediaId: String? = null) {
        if (mediaId != null && mediaId != badSourceRecoveryMediaId) return
        badSourceRecoveryMediaId = null
        badSourceRecoveryUntilMs = 0L
    }

    private fun cancelPendingSourceRefresh(player: Player, reason: String) {
        val pending = badSourceRefreshJob?.isActive == true
        val recoveryMediaId = badSourceRecoveryMediaId
        if (!pending && recoveryMediaId == null) return
        badSourceSkipToken += 1L
        badSourceRefreshJob?.cancel()
        badSourceRefreshJob = null
        clearBadSourceRecovery()
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "bad_source_recovery_cancelled",
            fields = playerFields(player) + mapOf(
                "reason" to reason,
                "recoveryMediaId" to recoveryMediaId,
                "hadPendingRefresh" to pending,
            ),
        )
    }

    private fun recordBadSourceSkipAbort(player: Player, error: PlaybackException, reason: String) {
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "bad_source_skip_aborted",
            fields = playerFields(player) + mapOf(
                "code" to error.errorCodeName,
                "reason" to reason,
            ),
        )
    }

    // —— 静默缓冲卡顿兜底 ——
    // 既有的播放恢复要么靠 onPlayerError（后台有效），要么靠 UI 30Hz 轮询的 monitorPlaybackProgress
    // （只前台、且只救 READY 冻结）。后台一旦发生「BUFFERING 卡死又不报错」（doze / MIUI 掐网、socket
    // 没断但数据不来），没人来救 —— UI 一直显示加载中，直到回前台、设备解除限制那笔挂起缓冲才补上。
    // Service 常驻，这里在它自己的 BUFFERING 事件上挂一个延时检查，后台也能主动重踢把它救活。
    private fun scheduleBufferStallCheck(player: Player) {
        val mediaId = player.currentMediaItem?.mediaId ?: return
        if (bufferStallScheduledForMediaId == mediaId) return // 同一首已排队,别重复堆 postDelayed
        bufferStallScheduledForMediaId = mediaId
        val token = ++bufferStallToken
        val bufferedAtSchedule = player.bufferedPosition
        val positionAtSchedule = player.currentPosition
        mainHandler.postDelayed({
            if (token != bufferStallToken) return@postDelayed
            if (bufferStallScheduledForMediaId == mediaId) bufferStallScheduledForMediaId = null
            evaluateBufferStall(player, mediaId, bufferedAtSchedule, positionAtSchedule)
        }, BUFFER_STALL_CHECK_DELAY_MS)
    }

    private fun cancelBufferStallCheck() {
        bufferStallToken += 1L // 令所有已排队的检查回调失效
        bufferStallScheduledForMediaId = null
    }

    private fun resetBufferStallAttempts() {
        bufferStallAttemptMediaId = null
        bufferStallAttempts = 0
    }

    private fun resetProgressStallAttempts() {
        progressStallAttemptMediaId = null
        progressStallAttempts = 0
        singleItemStallRetryAfterMs = 0L
    }

    private fun evaluateBufferStall(
        player: Player,
        mediaId: String,
        bufferedAtScheduleMs: Long,
        positionAtScheduleMs: Long,
    ) {
        // 任一前提不再成立 = 不是我们要救的场景（已恢复 / 暂停 / 换曲 / 队列空）
        if (player.playbackState != Player.STATE_BUFFERING) return
        if (!player.playWhenReady || player.mediaItemCount == 0) return
        if (player.currentMediaItem?.mediaId != mediaId) return
        val now = SystemClock.elapsedRealtime()
        if (isWaitingForBadSourceController(player, now)) return // 坏源恢复在跑,让它先走

        val bufferedNow = player.bufferedPosition
        val positionNow = player.currentPosition
        val advancing = bufferedNow > bufferedAtScheduleMs + BUFFER_STALL_PROGRESS_TOLERANCE_MS ||
            positionNow > positionAtScheduleMs + BUFFER_STALL_PROGRESS_TOLERANCE_MS
        if (advancing) {
            // 还在补数据 / 还在前进,只是慢 —— 不打断,再观察一轮
            scheduleBufferStallCheck(player)
            return
        }

        if (bufferStallAttemptMediaId != mediaId) {
            bufferStallAttemptMediaId = mediaId
            bufferStallAttempts = 0
        }
        if (bufferStallAttempts >= BUFFER_STALL_MAX_ATTEMPTS) {
            // 连踢几次都没活 —— 八成网络真没了,停手别 prepare 风暴。
            // 挂上网络恢复回调:网络一回来 onNetworkRecovered 立刻重踢续播,不用等回前台。
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "buffer_stall_give_up",
                fields = playerFields(player) + mapOf(
                    "attempts" to bufferStallAttempts,
                    "bufferedMs" to bufferedNow,
                ),
            )
            armNetworkRecovery("buffer-stall-give-up")
            return
        }
        bufferStallAttempts += 1
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "buffer_stall_rekick",
            fields = playerFields(player) + mapOf(
                "attempt" to bufferStallAttempts,
                "positionMs" to positionNow,
                "bufferedMs" to bufferedNow,
            ),
        )
        runCatching {
            // 与 monitorPlaybackProgress 的自愈一致:seek 回原位 + prepare,逼它重新拉流。
            // 若网络真没了,这一步会转成 ERROR_CODE_IO_NETWORK_* → 走既有报错恢复,也强过静默卡死。
            markProgressWatchdogInternalSeek(positionNow.coerceAtLeast(0L))
            player.seekTo(positionNow.coerceAtLeast(0L))
            player.prepare()
        }.onFailure { err ->
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "buffer_stall_rekick_failed",
                fields = playerFields(player) + mapOf(
                    "errorType" to err::class.java.simpleName,
                    "message" to err.message,
                ),
            )
        }
        // 再排一轮,看这次重踢有没有救活(没救活会累加 attempts 直到上限后停手）
        scheduleBufferStallCheck(player)
    }

    private fun publishPreparationGate(player: Player) {
        val positionMs = player.currentPosition.coerceAtLeast(0L)
        val durationMs = player.duration.takeIf { it > 0L && it != C.TIME_UNSET }
        val speed = player.playbackParameters.speed.coerceAtLeast(0.1f)
        PlaybackPreparationGate.update(
            playWhenReady = player.playWhenReady,
            isPlaying = player.isPlaying,
            playbackState = player.playbackState,
            bufferedAheadMs = ((player.bufferedPosition - positionMs).coerceAtLeast(0L) / speed).toLong(),
            remainingMs = durationMs?.let { ((it - positionMs).coerceAtLeast(0L) / speed).toLong() } ?: Long.MAX_VALUE,
        )
    }

    private fun armProgressWatchdog(player: Player) {
        publishPreparationGate(player)
        maxReachedPositionMs = player.currentPosition.coerceAtLeast(0L)
        lastProgressAtMs = SystemClock.elapsedRealtime()
        maxBufferedPositionMs = player.bufferedPosition
        lastBufferProgressAtMs = lastProgressAtMs
        resetProgressStallAttempts()
        scheduleProgressWatchdog(player)
    }

    private fun scheduleProgressWatchdog(player: Player) {
        val token = ++progressWatchdogToken
        mainHandler.postDelayed({
            if (token != progressWatchdogToken) return@postDelayed
            evaluateProgressWatchdog(player)
        }, PROGRESS_WATCHDOG_INTERVAL_MS)
    }

    private fun cancelProgressWatchdog() {
        progressWatchdogToken += 1L
    }

    private fun markProgressWatchdogInternalSeek(positionMs: Long) {
        progressWatchdogInternalSeekPositionMs = positionMs
        progressWatchdogInternalSeekUntilMs =
            SystemClock.elapsedRealtime() + PROGRESS_WATCHDOG_INTERNAL_SEEK_GRACE_MS
    }

    private fun isProgressWatchdogInternalSeek(positionMs: Long): Boolean {
        return SystemClock.elapsedRealtime() <= progressWatchdogInternalSeekUntilMs &&
            (!BuildConfig.THREE_CHANNELS ||
                kotlin.math.abs(positionMs - progressWatchdogInternalSeekPositionMs) <= BUFFER_STALL_PROGRESS_TOLERANCE_MS)
    }

    private fun isPlaybackBufferExhausted(player: Player): Boolean =
        player.playbackState == Player.STATE_BUFFERING &&
            player.totalBufferedDuration <= BUFFER_STALL_PROGRESS_TOLERANCE_MS

    private fun observeBufferExhaustion(player: Player, now: Long) {
        if (!player.playWhenReady || player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
            bufferExhaustion.reset()
            return
        }
        trackCacheWarmer?.yieldForPlayback(player)
        bufferExhaustion.observe(
            now, player.isPlaying, player.playbackState == Player.STATE_BUFFERING, isPlaybackBufferExhausted(player),
        )
    }

    /**
     * READY/BUFFERING 抖动不能重置进度观察。正常补缓冲、系统抑制和短暂弱网不跳片段；
     * 持续无进展才在原位置换源恢复，保留歌曲内容。
     */
    private fun evaluateProgressWatchdog(player: Player) {
        publishPreparationGate(player)
        if (!player.playWhenReady || player.mediaItemCount == 0) return
        if (player.playbackState == Player.STATE_ENDED) return
        val mediaId = player.currentMediaItem?.mediaId ?: return
        val now = SystemClock.elapsedRealtime()
        if (BuildConfig.THREE_CHANNELS && player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
            bufferExhaustion.reset()
        }
        if (isWaitingForBadSourceController(player, now) ||
            player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
        ) {
            lastProgressAtMs = now
            lastBufferProgressAtMs = now
            scheduleProgressWatchdog(player)
            return
        }
        if (BuildConfig.THREE_CHANNELS) {
            observeBufferExhaustion(player, now)
            if (bufferExhaustion.isRepeated(now)) recoverSilentStall(player, repeatedExhaustion = true)
        }
        val positionNow = player.currentPosition.coerceAtLeast(0L)
        if (player.bufferedPosition > maxBufferedPositionMs + BUFFER_STALL_PROGRESS_TOLERANCE_MS) {
            maxBufferedPositionMs = player.bufferedPosition
            lastBufferProgressAtMs = now
        }
        if (positionNow > maxReachedPositionMs + BUFFER_STALL_PROGRESS_TOLERANCE_MS) {
            maxReachedPositionMs = positionNow
            lastProgressAtMs = now
            resetProgressStallAttempts()
        } else if (now - lastProgressAtMs >= PROGRESS_STALL_THRESHOLD_MS &&
            (player.playbackState != Player.STATE_BUFFERING ||
                now - lastBufferProgressAtMs >= PROGRESS_STALL_THRESHOLD_MS)
        ) {
            if (shouldWaitForNetworkBeforeSkipping()) {
                holdStalledTrackForNetwork(player, "progress-watchdog", positionNow)
            } else {
                if (progressStallAttemptMediaId != mediaId) {
                    progressStallAttemptMediaId = mediaId
                    progressStallAttempts = 0
                }
                progressStallAttempts += 1
                lastProgressAtMs = now
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "progress_stall_escalate",
                    fields = playerFields(player) + mapOf(
                        "attempt" to progressStallAttempts,
                        "positionMs" to positionNow,
                        "bufferedPositionMs" to player.bufferedPosition,
                        "totalBufferedDurationMs" to player.totalBufferedDuration,
                        "isPlaying" to player.isPlaying,
                        "suppressionReason" to player.playbackSuppressionReason,
                        "cacheKey" to player.currentMediaItem?.localConfiguration?.customCacheKey,
                    ),
                )
                recoverSilentStall(player)
            }
        }
        scheduleProgressWatchdog(player)
    }

    /**
     * 缓冲耗尽或静默卡死时，在原位尝试同曲低档或刷新地址。复用坏源恢复的取消和并发保护。
     */
    private fun recoverSilentStall(player: Player, repeatedExhaustion: Boolean = false) {
        if (!player.playWhenReady || player.mediaItemCount == 0) return
        val mediaItem = player.currentMediaItem ?: return
        val mediaId = mediaItem.mediaId.takeIf { it.isNotBlank() } ?: return
        val startPositionMs = player.currentPosition.coerceAtLeast(0L)
        val track = trackForMediaItem(mediaItem)
        if (badSourceRecoveryMediaId == mediaId && badSourceRefreshJob?.isActive == true) return
        val activeSourceFailed = player.playbackState == Player.STATE_IDLE && player.playerError != null
        val duration = player.duration
        val awayFromEnd = duration <= 0L || duration - startPositionMs >= QUALITY_RECOVERY_TAIL_GUARD_MS
        // The watchdog already requires a prolonged lack of both playback and buffer progress.
        // A partially refilled buffer can still be below the player's rebuffer threshold.
        val lowerQuality = BuildConfig.THREE_CHANNELS &&
            (player.playbackState == Player.STATE_BUFFERING || activeSourceFailed) &&
            awayFromEnd && canTryLowerQuality(track) && isActiveNetworkReady()
        if (repeatedExhaustion && !lowerQuality) return
        if (!track.canResolveAudio) {
            skipStalledToNext(player, "source-unavailable")
            return
        }
        if (!lowerQuality && mediaId in serviceUrlRefreshTried) {
            // 已重签过但近期是网络错误/网络未验证时,保留当前歌等待恢复；否则才认定这首源坏了。
            if (shouldWaitForNetworkBeforeSkipping()) {
                holdStalledTrackForNetwork(player, "already-refreshed", startPositionMs)
            } else {
                skipStalledToNext(player, "already-refreshed")
            }
            return
        }
        val token = ++badSourceSkipToken
        val selectionRevision = PlaybackSessionClock.currentSelectionRevision()
        val liveCacheKey = mediaItem.localConfiguration?.customCacheKey
        badSourceRecoveryMediaId = mediaId
        badSourceRecoveryUntilMs = SystemClock.elapsedRealtime() + BAD_SOURCE_SERVICE_REFRESH_GRACE_MS
        if (lowerQuality) lowerQualityRecoveryToken = token
        notificationPlayer?.armRecoveryWindow()
        mediaSession?.let { session ->
            updateNotificationSafely(session, true, "silent-stall-url-refresh-start")
        }
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "silent_stall_url_refresh",
            fields = playerFields(player) + mapOf(
                "sourceKey" to track.sourceKey,
                "resumePositionMs" to startPositionMs,
                "lowerQuality" to lowerQuality,
                "repeatedExhaustion" to repeatedExhaustion,
            ),
        )
        badSourceRefreshJob?.cancel()
        badSourceRefreshJob = serviceScope.launch {
            val fresh = try {
                withContext(Dispatchers.IO) {
                    if (lowerQuality) urlResolver.fetchRecoveryRendition(track, lower = true)
                    else refreshPlaybackSource(track)
                }
            } finally {
                if (lowerQualityRecoveryToken == token) lowerQualityRecoveryToken = null
            }
            if (token != badSourceSkipToken) return@launch
            val positionMoved = kotlin.math.abs(player.currentPosition - startPositionMs) > BUFFER_STALL_PROGRESS_TOLERANCE_MS
            val hasSafeBuffer = player.playbackState == Player.STATE_READY &&
                player.totalBufferedDuration >= QUALITY_RECOVERY_SAFE_BUFFER_MS
            if (!player.playWhenReady || player.currentMediaItem?.mediaId != mediaId ||
                player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE ||
                (BuildConfig.THREE_CHANNELS && !PlaybackSessionClock.isSelectionCurrent(selectionRevision)) ||
                (lowerQuality && (player.playbackState == Player.STATE_ENDED ||
                    player.currentMediaItem?.localConfiguration?.customCacheKey != liveCacheKey)) ||
                (!lowerQuality && positionMoved)
            ) {
                // 换源期间已经自行恢复或用户改变了进度，不能再重启音频链或跳过这首。
                clearBadSourceRecovery(mediaId)
                return@launch
            }
            if (lowerQuality) {
                if (!isActiveNetworkReady()) {
                    clearBadSourceRecovery(mediaId)
                    holdStalledTrackForNetwork(player, "quality-recovery-offline", player.currentPosition.coerceAtLeast(0L))
                    return@launch
                }
                lowerQualityRecoveryAttempts += 1
                if (hasSafeBuffer || (!repeatedExhaustion && positionMoved)) {
                    clearBadSourceRecovery(mediaId)
                    return@launch
                }
                lastLowerQualityRecoveryKey = track.streamCacheKey
                bufferExhaustion.reset(keepPlaybackStart = true)
                lastProgressAtMs = SystemClock.elapsedRealtime()
            } else {
                serviceUrlRefreshTried.add(mediaId)
            }
            if (fresh == null) {
                clearBadSourceRecovery(mediaId)
                if (shouldWaitForNetworkBeforeSkipping()) {
                    holdStalledTrackForNetwork(player, "refresh-empty", startPositionMs)
                } else if (!lowerQuality && (!BuildConfig.THREE_CHANNELS || !canTryLowerQuality(track))) {
                    skipStalledToNext(player, "refresh-empty")
                }
                return@launch
            }
            runCatching {
                val idx = player.currentMediaItemIndex
                if (idx !in 0 until player.mediaItemCount) return@runCatching
                if (player.getMediaItemAt(idx).mediaId != mediaId) return@runCatching
                val splice = SpliceRuntime.coordinator
                val stalledItem = player.getMediaItemAt(idx)
                val resumePositionMs = maxOf(startPositionMs, player.currentPosition.coerceAtLeast(0L)).let {
                    splice?.originalItemPositionFromItem(stalledItem, it) ?: it
                }
                notificationPlayer?.armRecoveryWindow()
                // READY 但不出声时 prepare() 不会重建音频链；重签也可能返回相同 URI。
                // 先停止底层播放器，保留队列和位置，再重建 source/renderer 原位续播。
                if (BuildConfig.THREE_CHANNELS) markProgressWatchdogInternalSeek(resumePositionMs)
                player.stop()
                markServiceUrlRefreshReplacement(mediaId)
                player.replaceMediaItem(
                    idx,
                    (splice?.replacementBase(stalledItem) ?: mediaItem).buildUpon()
                        .setUri(fresh.url)
                        .setCustomCacheKey(fresh.cacheKey)
                        .setMediaMetadata(mediaFactory.toMediaItem(fresh.applyTo(track)).mediaMetadata)
                        .build(),
                )
                player.seekTo(idx, resumePositionMs)
                player.prepare()
                player.play()
                mediaSession?.let { session ->
                    updateNotificationSafely(session, true, "silent-stall-url-refresh-success")
                }
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "silent_stall_url_refresh_success",
                    fields = playerFields(player) + mapOf(
                        "sourceKey" to track.sourceKey,
                        "resumePositionMs" to resumePositionMs,
                        "sourceReprepared" to true,
                        "sameUri" to (mediaItem.localConfiguration?.uri?.toString() == fresh.url),
                        "sameCacheKey" to (mediaItem.localConfiguration?.customCacheKey == fresh.cacheKey),
                        "lowerQuality" to lowerQuality,
                        "previousCacheKey" to track.streamCacheKey,
                        "cacheKey" to fresh.cacheKey,
                    ),
                )
            }.onFailure {
                if (serviceUrlRefreshReplacementMediaId == mediaId) {
                    serviceUrlRefreshReplacementMediaId = null
                }
                clearBadSourceRecovery(mediaId)
                if (!lowerQuality) skipStalledToNext(player, "refresh-failed")
            }
        }
    }

    private fun skipStalledToNext(player: Player, reason: String) {
        if (!player.playWhenReady || player.mediaItemCount == 0) return
        if (stopAtUnmixedMixtapeBoundary(player, reason)) return
        if (MixedPlayback.advanceAfterFailure(player.currentMediaItem?.mediaId)) return
        val nextIndex = player.nextMediaItemIndex
        if (player.mediaItemCount <= 1 ||
            nextIndex == C.INDEX_UNSET ||
            nextIndex == player.currentMediaItemIndex
        ) {
            recoverSingleStalledItem(player, reason)
            return
        }
        runCatching {
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "silent_stall_skip",
                fields = playerFields(player) + mapOf("reason" to reason, "nextIndex" to nextIndex),
            )
            player.seekToNextMediaItem()
            player.prepare()
            player.play()
        }
    }

    private fun stopAtUnmixedMixtapeBoundary(player: Player, reason: String): Boolean {
        val stationId = app.pipo.nativeapp.data.dj.DjMode.current()?.stationId ?: return false
        if (PipoGraph.djStations.byId(stationId)?.chatWorkbench == true) return false
        DiagnosticsLogStore.record(
            area = "dj",
            event = "mixtape_playback_stopped",
            fields = playerFields(player) + mapOf("station" to stationId, "reason" to reason),
        )
        player.pause()
        return true
    }

    private fun recoverSingleStalledItem(player: Player, reason: String) {
        val now = SystemClock.elapsedRealtime()
        if (now < singleItemStallRetryAfterMs) return
        singleItemStallRetryAfterMs = now + SINGLE_ITEM_STALL_RETRY_COOLDOWN_MS
        lastProgressAtMs = now
        notificationPlayer?.armRecoveryWindow()
        armNetworkRecovery("single-item-$reason")
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "single_item_stall_rekick",
            fields = playerFields(player) + mapOf(
                "reason" to reason,
                "cooldownMs" to SINGLE_ITEM_STALL_RETRY_COOLDOWN_MS,
            ),
        )
        runCatching {
            val position = player.currentPosition.coerceAtLeast(0L)
            markProgressWatchdogInternalSeek(position)
            player.seekTo(position)
            player.prepare()
        }.onFailure { err ->
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "single_item_stall_rekick_failed",
                fields = playerFields(player) + mapOf(
                    "reason" to reason,
                    "errorType" to err::class.java.simpleName,
                    "message" to err.message,
                ),
            )
        }
    }

    private fun holdStalledTrackForNetwork(player: Player, reason: String, resumePositionMs: Long) {
        val now = SystemClock.elapsedRealtime()
        lastProgressAtMs = now
        bufferStallAttemptMediaId = player.currentMediaItem?.mediaId
        bufferStallAttempts = 0
        waitingReadyPositionMs = resumePositionMs.takeIf { player.playbackState == Player.STATE_READY }
        armNetworkRecovery("hold-$reason")
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "silent_stall_wait_network",
            fields = playerFields(player) + mapOf(
                "reason" to reason,
                "resumePositionMs" to resumePositionMs,
                "recentTransientNetworkError" to hasRecentTransientNetworkError(now),
                "networkReady" to isActiveNetworkReady(),
            ),
        )
    }

    private fun shouldWaitForNetworkBeforeSkipping(): Boolean {
        return hasRecentTransientNetworkError() || !isActiveNetworkReady()
    }

    private fun hasRecentTransientNetworkError(now: Long = SystemClock.elapsedRealtime()): Boolean {
        return lastTransientNetworkErrorAtMs > 0L &&
            now - lastTransientNetworkErrorAtMs <= TRANSIENT_NETWORK_SKIP_DEFER_MS
    }

    private fun isActiveNetworkReady(): Boolean {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return true
        val network = manager.activeNetwork ?: return false
        val caps = manager.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun armNetworkRecovery(reason: String) {
        if (networkRecoveryArmed) return
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        // 每次注册使用独立实例。注销后仍排在主线程的旧回调不能处理新曲或下一次重连。
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                mainHandler.post {
                    if (networkRecoveryCallback !== this) return@post
                    if (validated) onNetworkRecovered(network, "validated")
                    else if (network == lastRecoveryNetwork) lastRecoveryNetwork = null
                }
            }

            override fun onLost(network: Network) {
                mainHandler.post {
                    if (networkRecoveryCallback === this && network == lastRecoveryNetwork) lastRecoveryNetwork = null
                }
            }
        }
        runCatching { manager.registerDefaultNetworkCallback(callback) }
            .onSuccess {
                networkRecoveryCallback = callback
                networkRecoveryArmAttempts = 0
                networkRecoveryArmRetryJob?.cancel()
                networkRecoveryArmRetryJob = null
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "network_recovery_armed",
                    fields = mapOf("reason" to reason),
                )
            }
            .onFailure { err ->
                networkRecoveryArmAttempts += 1
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "network_recovery_arm_failed",
                    fields = mapOf(
                        "reason" to reason,
                        "errorType" to err::class.java.simpleName,
                        "message" to err.message,
                        "attempt" to networkRecoveryArmAttempts,
                    ),
                )
                if (networkRecoveryArmAttempts < NETWORK_RECOVERY_ARM_MAX_ATTEMPTS) {
                    val retryDelayMs = NETWORK_RECOVERY_ARM_RETRY_BASE_MS * networkRecoveryArmAttempts
                    networkRecoveryArmRetryJob?.cancel()
                    networkRecoveryArmRetryJob = serviceScope.launch {
                        delay(retryDelayMs)
                        networkRecoveryArmRetryJob = null
                        armNetworkRecovery("retry-$reason")
                    }
                }
            }
    }

    private fun disarmNetworkRecovery() {
        networkRecoveryArmRetryJob?.cancel()
        networkRecoveryArmRetryJob = null
        networkRecoveryArmAttempts = 0
        networkRecoveryDelayJob?.cancel()
        networkRecoveryDelayJob = null
        waitingReadyPositionMs = null
        val callback = networkRecoveryCallback ?: return
        networkRecoveryCallback = null
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { manager.unregisterNetworkCallback(callback) }
    }

    /** 仅恢复仍在等待的主播放器。内部重试不经控制器，也不写入新的用户播放意图。 */
    private fun onNetworkRecovered(network: Network, trigger: String) {
        val callback = networkRecoveryCallback ?: return
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        if (network != manager.activeNetwork || !isActiveNetworkReady()) return
        val sessionPlayer = notificationPlayer ?: return
        val player = sessionPlayer.playerForRecovery
        if (mediaSession?.player !== sessionPlayer || !player.playWhenReady || player.mediaItemCount == 0 ||
            player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
        ) {
            disarmNetworkRecovery()
            return
        }
        val state = player.playbackState
        val position = player.currentPosition.coerceAtLeast(0L)
        val readyStall = state == Player.STATE_READY && waitingReadyPositionMs?.let {
            kotlin.math.abs(position - it) <= BUFFER_STALL_PROGRESS_TOLERANCE_MS
        } == true
        if (state != Player.STATE_IDLE && state != Player.STATE_BUFFERING && !readyStall) {
            disarmNetworkRecovery()
            return
        }
        val now = SystemClock.elapsedRealtime()
        // 已验证的网络在注册时也会回调。相同网络持续报错时只安排一次延迟重试，换网可立即恢复。
        val sameNetwork = network == lastRecoveryNetwork
        val remaining = NETWORK_RECOVERY_COOLDOWN_MS - (now - lastNetworkRecoveryAtMs)
        if (sameNetwork && remaining > 0L) {
            if (networkRecoveryDelayJob?.isActive != true) {
                networkRecoveryDelayJob = serviceScope.launch {
                    delay(remaining)
                    networkRecoveryDelayJob = null
                    if (networkRecoveryCallback === callback) onNetworkRecovered(network, "cooldown")
                }
            }
            return
        }
        disarmNetworkRecovery()
        if (isWaitingForBadSourceController(player, now)) return
        lastRecoveryNetwork = network
        lastNetworkRecoveryAtMs = now
        if (!sameNetwork) {
            resetBufferStallAttempts()
            player.currentMediaItem?.mediaId?.let { serviceUrlRefreshTried.remove(it) }
        }
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "network_recovered_rekick",
            fields = playerFields(player) + mapOf("trigger" to trigger, "readyStall" to readyStall),
        )
        sessionPlayer.armRecoveryWindow()
        runCatching {
            markProgressWatchdogInternalSeek(position)
            if (readyStall) {
                // 仅对看门狗已确认且位置未动的 READY 卡点重建音频链，保留队列和原位。
                lastProgressAtMs = now
                player.stop()
            }
            player.seekTo(position)
            player.prepare()
        }.onFailure { error ->
            DiagnosticsLogStore.record(
                area = "playback_service", event = "network_recovery_failed",
                fields = playerFields(player) + mapOf("errorType" to error::class.java.simpleName),
            )
        }
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        updateNotificationSafely(session, startInForegroundRequired, "media3")
    }

    private fun updateNotificationSafely(
        session: MediaSession,
        startInForegroundRequired: Boolean,
        reason: String,
    ): Boolean {
        if (suppressIdleNativeNotification(session)) return true
        if (BuildConfig.THREE_CHANNELS && AppleNowPlaying.active.value != null && !ListenTogetherHost.isActive &&
            !startInForegroundRequired && !session.player.playWhenReady && !resumptionForegroundStarted
        ) return true
        // 冷启动恢复期间 Media3 还没有可播队列；它的空闲通知更新不能撤掉启动通知。
        if (resumptionForegroundStarted &&
            (session.player.mediaItemCount == 0 || !startInForegroundRequired)
        ) return true
        val now = SystemClock.elapsedRealtime()
        val appInForeground = AppForeground.isForeground.value
        if (appInForeground && foregroundStartDeniedUntilMs > now) {
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "notification_foreground_backoff_cleared",
                fields = playerFields(session.player) + mapOf("reason" to reason),
            )
            foregroundStartDeniedUntilMs = 0L
        }
        // 自动避让保留已有前台身份；用户暂停/停止会清掉状态。宽限到期后交还 Media3。
        val retainForAutoResume = retainForegroundForAutoResume(session.player)
        val foregroundRequired = startInForegroundRequired || retainForAutoResume
        val deniedBackoff = now < foregroundStartDeniedUntilMs
        val startInForeground = foregroundRequired && !deniedBackoff
        if (foregroundRequired && !appInForeground && !deniedBackoff) {
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "notification_foreground_background_start",
                fields = playerFields(session.player) + mapOf(
                    "reason" to reason,
                    "appForeground" to appInForeground,
                ),
            )
        } else if (foregroundRequired && deniedBackoff) {
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "notification_foreground_deferred",
                fields = playerFields(session.player) + mapOf(
                    "reason" to reason,
                    "appForeground" to appInForeground,
                    "deniedBackoff" to true,
                ),
            )
        }
        val result = runCatching {
            super.onUpdateNotification(session, startInForeground)
        }.onSuccess {
            if (startInForeground) {
                foregroundStartDeniedUntilMs = 0L
                val nativeHasForeground = session.player.playWhenReady && session.player.mediaItemCount > 0 && isPlaybackOngoing
                if (nativeHasForeground) clearNativeForegroundHandoff()
                if (appleForeground && nativeHasForeground) {
                    // Media3 has replaced the foreground notification. Do not demote the service.
                    appleForegroundOwner = null
                    appleForegroundExit?.cancel()
                    appleForegroundExit = null
                    appleForegroundAttempted = false
                    if (ApplePlaybackNotification.card.value == null) {
                        getSystemService(NotificationManager::class.java).cancel(ApplePlaybackNotification.ID)
                    }
                }
            }
            if (isPlaybackOngoing) finishResumptionForeground()
        }.onFailure { err ->
            val foregroundDenied = isForegroundStartDenied(err)
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = if (foregroundDenied) {
                    "notification_foreground_denied"
                } else {
                    "notification_update_failed"
                },
                fields = playerFields(session.player) + mapOf(
                    "reason" to reason,
                    "startForeground" to startInForeground,
                    "errorType" to err::class.java.simpleName,
                    "message" to err.message,
                ),
            )
            if (foregroundDenied && startInForeground) {
                foregroundStartDeniedUntilMs =
                    SystemClock.elapsedRealtime() + FOREGROUND_START_DENIED_BACKOFF_MS
                if (!appleForeground) {
                    runCatching { super.onUpdateNotification(session, false) }
                        .onFailure { fallback ->
                            DiagnosticsLogStore.record(
                                area = "playback_service",
                                event = "notification_fallback_failed",
                                fields = playerFields(session.player) + mapOf(
                                    "reason" to reason,
                                    "errorType" to fallback::class.java.simpleName,
                                    "message" to fallback.message,
                                ),
                            )
                        }
                }
            }
        }
        return result.isSuccess && (!foregroundRequired || isPlaybackOngoing)
    }

    private fun monitorForegroundPromotionRetry() {
        serviceScope.launch {
            AppForeground.isForeground.collect { appInForeground ->
                if (!appInForeground) return@collect
                if (foregroundStartDeniedUntilMs <= 0L) return@collect
                val session = mediaSession ?: return@collect
                val player = session.player
                if (!player.playWhenReady || player.mediaItemCount == 0) return@collect
                foregroundStartDeniedUntilMs = 0L
                DiagnosticsLogStore.record(
                    area = "playback_service",
                    event = "notification_foreground_retry_on_app_resume",
                    fields = playerFields(player),
                )
                updateNotificationSafely(session, true, "app-foreground-retry")
            }
        }
    }

    private fun playerFields(player: Player): Map<String, Any?> {
        return mapOf(
            "mediaId" to player.currentMediaItem?.mediaId,
            "title" to player.currentMediaItem?.mediaMetadata?.title?.toString(),
            "state" to playbackStateName(player.playbackState),
            "playWhenReady" to player.playWhenReady,
            "mediaItemCount" to player.mediaItemCount,
            "positionMs" to player.currentPosition.coerceAtLeast(0L),
        )
    }

    /**
     * 用户从最近任务划掉 app 时调用。
     *
     * "空闲"判定：player == null / 队列空，或处于 STATE_IDLE 且没有播放/恢复意图。
     * **暂停状态（playWhenReady=false 但已加载且 STATE_READY）也保留 service** ——
     * 之前用 playWhenReady 判，暂停一下再划掉就会被杀掉，用户从最近任务再点回来
     * 发现通知没了、状态丢了。网络/坏源恢复也会短暂落入 IDLE，不能在这个瞬间误杀服务。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (ListenTogetherHost.isActive || appleForeground || nativeForegroundHandoffOwner != null) return
        RestoredPlaybackQueue.saveIfCurrent(force = true)
        val player = mediaSession?.player
        val recovering = notificationPlayer?.isRecovering() == true ||
            badSourceRecoveryMediaId != null ||
            networkRecoveryArmed ||
            resumeAfterAudioFocusLoss
        val shouldKeepService = player != null &&
            player.mediaItemCount > 0 &&
            (player.playbackState != Player.STATE_IDLE || player.playWhenReady || recovering)
        DiagnosticsLogStore.record(
            area = "playback_service",
            event = "task_removed",
            fields = player?.let(::playerFields).orEmpty() + mapOf(
                "recovering" to recovering,
                "networkRecoveryArmed" to networkRecoveryArmed,
                "badSourceRecovery" to (badSourceRecoveryMediaId != null),
                "autoResumeArmed" to resumeAfterAudioFocusLoss,
                "keepService" to shouldKeepService,
            ),
        )
        if (!shouldKeepService) {
            stopSelf()
            return
        }
        if (player?.playWhenReady == true) {
            if (player.playbackState == Player.STATE_IDLE) {
                notificationPlayer?.armRecoveryWindow()
                runCatching { player.prepare() }
                    .onFailure { err ->
                        DiagnosticsLogStore.record(
                            area = "playback_service",
                            event = "task_removed_prepare_failed",
                            fields = playerFields(player) + mapOf(
                                "errorType" to err::class.java.simpleName,
                                "message" to err.message,
                            ),
                        )
                    }
            }
            mediaSession?.let { session ->
                updateNotificationSafely(session, true, "task-removed-keep-alive")
            }
        }
        // 在播 / 暂停可恢复 / 弱网恢复中 → 不调 stopSelf，让媒体 service 继续存活。
    }

    override fun onDestroy() {
        clearNativeForegroundHandoff()
        appleForegroundStartRequest = null
        finishAppleForeground("service_destroy")
        LocalLyricClock.detach(notificationPlayer)
        RestoredPlaybackQueue.saveIfCurrent(force = true)
        ListenTogetherHost.detach(notificationPlayer)
        PlaybackLoudness.clearSelections()
        PlaybackPreparationGate.reset()
        playbackResumptionEpoch += 1L
        playbackResumptionJob?.cancel()
        pendingQueueRestore = null
        clearRestoredQueue()
        finishResumptionForeground()
        mediaSession?.player?.let { player ->
            DiagnosticsLogStore.record(
                area = "playback_service",
                event = "service_destroy",
                fields = playerFields(player),
            )
        }
        smartAutoMixer?.release()
        smartAutoMixer = null
        SpliceRuntime.coordinator = null
        crossfadeController?.release()
        crossfadeController = null
        trackCacheWarmer?.cancel()
        trackCacheWarmer = null
        BackgroundAgentContinuation.release()
        disarmNetworkRecovery()
        cancelBufferStallCheck()
        cancelProgressWatchdog()
        badSourceRefreshJob?.cancel()
        audioFocusForegroundExpiryJob?.cancel()
        abandonAudioFocus("service-destroy")
        unregisterPausedRouteReceiver()
        stopInterruptionMonitoring()
        serviceScope.cancel()
        val releasedSession = mediaSession
        mediaSession = null
        releasedSession?.let { session ->
            session.player.release()
            session.release()
        }
        notificationPlayer = null
        super.onDestroy()
    }

    companion object {
        private const val ACTION_SHOW_APPLE_CARD = "app.pipo.nativeapp.action.SHOW_APPLE_CARD"
        private const val EXTRA_APPLE_FOREGROUND_REQUEST_TIME = "apple_foreground_request_time"
        private const val APPLE_FOREGROUND_START_VALID_MS = 2_000L
        private const val APPLE_FOREGROUND_TRANSITION_TIMEOUT_MS = 12_000L
        private const val APPLE_TO_NATIVE_FOREGROUND_TIMEOUT_MS = 750L
        private const val NATIVE_TO_APPLE_FOREGROUND_TIMEOUT_MS = 2_000L

        private data class AppleForegroundStart(val owner: AppleQueue, val requestedAtMs: Long) {
            fun isValidFor(candidate: AppleQueue): Boolean = owner === candidate &&
                owner === AppleNowPlaying.active.value &&
                SystemClock.elapsedRealtime() - requestedAtMs in 0L..APPLE_FOREGROUND_START_VALID_MS
        }

        private var pendingAppleForegroundStart: AppleForegroundStart? = null

        internal fun startForAppleCard(context: Context) {
            val card = ApplePlaybackNotification.card.value ?: return
            if (!AppForeground.isForeground.value || !card.playing || card.owner !== AppleNowPlaying.active.value) return
            if (pendingAppleForegroundStart?.isValidFor(card.owner) == true) return
            val request = AppleForegroundStart(card.owner, SystemClock.elapsedRealtime())
            pendingAppleForegroundStart = request
            try {
                context.startService(Intent(context, PipoPlaybackService::class.java)
                    .setAction(ACTION_SHOW_APPLE_CARD)
                    .putExtra(EXTRA_APPLE_FOREGROUND_REQUEST_TIME, request.requestedAtMs))
            } catch (error: RuntimeException) {
                if (pendingAppleForegroundStart === request) pendingAppleForegroundStart = null
                DiagnosticsLogStore.record("playback_service", "apple_card_service_start_failed",
                    mapOf("errorType" to error.javaClass.simpleName))
            }
        }

        private const val KEEP_ALIVE_PREPARE_COOLDOWN_MS = 1_500L
        private const val KEEP_ALIVE_NOTIFICATION_DELAY_MS = 80L
        private const val FOREGROUND_START_DENIED_BACKOFF_MS = 2 * 60 * 1000L
        private const val STREAM_URL_TIMEOUT_MS = 15_000L
        private const val PLAYBACK_RESUMPTION_TIMEOUT_MS = 30_000L
        private const val RESUMPTION_BATCH_SIZE = 12
        private const val RESUMPTION_CHANNEL_ID = "pipo-playback-resumption"
        private const val RESUMPTION_NOTIFICATION_ID = 1002
        private const val BAD_SOURCE_SERVICE_REFRESH_GRACE_MS = STREAM_URL_TIMEOUT_MS + 2_000L
        private const val BAD_SOURCE_CONTROLLER_GRACE_MS = 5_000L
        // 静默缓冲卡顿:进入 BUFFERING 后等这么久,若缓冲 / 进度都没推进就判定卡死并重踢
        private const val BUFFER_STALL_CHECK_DELAY_MS = 12_000L
        // 缓冲 / 进度推进的容差(ms)—— 超过才算"在前进",避免把慢速加载误判成卡死
        private const val BUFFER_STALL_PROGRESS_TOLERANCE_MS = 250L
        // 同一首最多重踢几次,防止网络真没了时 prepare 风暴
        private const val BUFFER_STALL_MAX_ATTEMPTS = 4
        // 12s 缓冲检查先原位重试；仍持续无进展到 20s 才换源，不自动跳过音频片段。
        private const val PROGRESS_WATCHDOG_INTERVAL_MS = 1_000L
        private const val PLANNING_LYRICS_RETRY_MS = 10L * 60L * 1000L
        private const val PROGRESS_STALL_THRESHOLD_MS = 20_000L
        private const val MAX_LOWER_QUALITY_RECOVERIES = 2
        private const val QUALITY_RECOVERY_SAFE_BUFFER_MS = 2_500L
        private const val QUALITY_RECOVERY_TAIL_GUARD_MS = 8_000L
        private const val PROGRESS_WATCHDOG_INTERNAL_SEEK_GRACE_MS = 1_000L
        private const val SINGLE_ITEM_STALL_RETRY_COOLDOWN_MS = 15_000L
        private const val TRANSIENT_NETWORK_SKIP_DEFER_MS = 60_000L
        private const val NETWORK_RECOVERY_COOLDOWN_MS = 12_000L
        private const val NETWORK_RECOVERY_ARM_RETRY_BASE_MS = 1_500L
        private const val NETWORK_RECOVERY_ARM_MAX_ATTEMPTS = 3
        private const val AUDIO_FOCUS_FOREGROUND_GRACE_MS = 10 * 60 * 1_000L
        private const val INTERRUPTION_RECHECK_MS = 1_000L
        private const val LOCAL_QUIET_BEFORE_RESUME_MS = 450L
        private const val DUCK_GAIN = 0.20f
        private const val LIBRARY_ROOT_ID = "pipo:root"
        private const val CURRENT_QUEUE_ID = "pipo:current-queue"
        private const val TRACK_MEDIA_ID_PREFIX = "pipo:track:"
        private const val ASSISTANT_SEARCH_LIMIT = 20
        private const val ASSISTANT_PLAY_SCAN_LIMIT = 8
        private val ASSISTANT_QUERY_STOP_WORDS = setOf(
            "a",
            "an",
            "the",
            "play",
            "song",
            "music",
            "please",
        )
    }
}

private fun isLikelyBadSource(error: PlaybackException): Boolean = when (error.errorCode) {
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
    PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
    // 内容本身坏(容器解析/解码失败):可能是 CDN 上的坏副本,重签 URL 换源一次,
    // 还坏就跳下一首。以前由 ViewModel 直接跳,恢复权收归服务后并入坏源链路。
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> true
    else -> false
}

private fun isLikelyTransientNetworkError(error: PlaybackException): Boolean = when (error.errorCode) {
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    // Doze/弱网里的 socket reset 经常只被 Media3 包成 IO_UNSPECIFIED；没有明确 4xx、
    // 解析或解码证据时先走网络恢复，不能把它当坏源在后台直接跳歌。
    PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> true
    else -> false
}

private fun isForegroundStartDenied(error: Throwable): Boolean {
    val name = error::class.java.simpleName
    val message = error.message.orEmpty()
    return name == "ForegroundServiceStartNotAllowedException" ||
        message.contains("startForegroundService() not allowed", ignoreCase = true)
}

private fun mediaTransitionReason(reason: Int): String = when (reason) {
    Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> "auto"
    Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED -> "playlist_changed"
    Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> "repeat"
    Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> "seek"
    else -> reason.toString()
}

private fun playbackStateName(state: Int): String = when (state) {
    Player.STATE_IDLE -> "idle"
    Player.STATE_BUFFERING -> "buffering"
    Player.STATE_READY -> "ready"
    Player.STATE_ENDED -> "ended"
    else -> state.toString()
}

private fun repeatModeName(mode: Int): String = when (mode) {
    Player.REPEAT_MODE_OFF -> "off"
    Player.REPEAT_MODE_ONE -> "one"
    Player.REPEAT_MODE_ALL -> "all"
    else -> mode.toString()
}

private fun playWhenReadyReason(reason: Int): String = when (reason) {
    Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "user"
    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "audio_focus_loss"
    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "audio_becoming_noisy"
    Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "remote"
    Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "end_of_media_item"
    else -> reason.toString()
}

private fun playbackSuppressionReasonName(reason: Int): String = when (reason) {
    Player.PLAYBACK_SUPPRESSION_REASON_NONE -> "none"
    Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS -> "transient_audio_focus_loss"
    else -> reason.toString()
}

private fun audioFocusChangeName(focusChange: Int): String = when (focusChange) {
    AudioManager.AUDIOFOCUS_GAIN -> "gain"
    AudioManager.AUDIOFOCUS_LOSS -> "loss"
    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "loss_transient"
    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "loss_transient_can_duck"
    else -> focusChange.toString()
}

private fun audioFocusRequestResultName(result: Int): String = when (result) {
    AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> "granted"
    AudioManager.AUDIOFOCUS_REQUEST_FAILED -> "failed"
    AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> "delayed"
    else -> result.toString()
}
