package app.pipo.nativeapp.playback

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.RenderedTransition
import app.pipo.nativeapp.playback.orchestrator.TransitionMode
import app.pipo.nativeapp.playback.orchestrator.TransitionResult
import app.pipo.nativeapp.playback.transition.FxParam
import app.pipo.nativeapp.playback.transition.TransitionStyle
import java.io.File
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * 实时双 player crossfade(阶段2,**seek 接管版**)。对标 Apple Music:对该叠加的歌对做真·叠加,
 * 而不是顺序淡变(响度凹陷)。
 *
 * - [mainPlayer](A):MediaSession 播放权威,持完整队列与 AudioFocus,复用现有全部 listener。
 *   crossfade 期间播当前曲尾(等功率淡出)。
 * - [auxPlayer](B):临时淡入出声器(handleAudioFocus=false),播下一首头段。
 *
 * **接管用 `seekTo`,不用 gapless**:crossfade 结束时 A 主动 `seekTo` 到接续点(B 播到的位置)、停 B。
 * 这是现有 main-only 验证过、不会重播的方式 —— 旧的"`replaceMediaItem(裁剪版)` + 等 A gapless 自然
 * 进入"在真机上会因 gapless 预加载残留让下一首开头被多播 ~160ms(用户报告的"同一句听到两遍")。
 * seek 强制定位,无残留,代价是接管处可能有极短 buffer(下一首深位置)——用 prewarm 缓解。
 */
@UnstableApi
internal class CrossfadeController(
    private val mainPlayer: ExoPlayer,
    private val auxiliary: Lazy<ExoPlayer>,
    private val auxGain: PlaybackGain,
    private val mainFx: TransitionFxState,
    private val auxFx: TransitionFxState,
    private val onResult: (TransitionResult) -> Unit = {},
    /** 跨进程保存本机 seek→出声滞后：每次装包/重启后的第一次接歌也能一次落准。 */
    private val seekLagPrefs: android.content.SharedPreferences? = null,
) {
    private val auxPlayer: ExoPlayer by auxiliary
    private val handler = Handler(Looper.getMainLooper())
    private var active: Active? = null
    private var expectedMainSeek: ExpectedSeek? = null
    /** 兜底音量渐变的代号：新的过渡或新的渐变开始后，旧渐变自动作废。 */
    private var rampGeneration = 0
    /** 兜底渐变进行中时主播放器的目标音量：新一轮过渡打断渐变时以它为基准，不读到一半的音量。 */
    private var rampTargetMainVolume: Float? = null

    private data class ExpectedSeek(
        val mediaId: String,
        val index: Int,
        val positionMs: Long,
        var observed: Boolean = false,
    )

    val isRunning: Boolean get() = active != null
    val isNormalPlayback: Boolean get() = active?.normalPlayback == true
    /** 实时过渡已让下一首出声（淡变开始、辅播放器已起播或已进入接管）：此时拼接不能再接手这一对。 */
    val isAudible: Boolean
        get() = active?.let { it.fadeStartedAtMs != null || it.auxStartedAtMs != null || it.takingOver } == true
    val hasActiveAuxPlayback: Boolean
        get() = auxiliary.isInitialized() && auxPlayer.isPlaying

    private data class PlaybackSignature(
        val mediaId: String,
        val uri: String,
        val cacheKey: String?,
        val clipStartMs: Long,
        val clipEndMs: Long,
    ) {
        fun matches(other: PlaybackSignature?): Boolean = other != null &&
            mediaId == other.mediaId && clipStartMs == other.clipStartMs && clipEndMs == other.clipEndMs &&
            if (cacheKey != null && other.cacheKey != null) cacheKey == other.cacheKey else uri == other.uri
    }

    private class Active(
        val pairKey: String,
        var queueVersion: Long,
        val currentId: String,
        val currentIndex: Int,
        val currentSignature: PlaybackSignature,
        val nextId: String,
        val nextIndex: Int,
        val nextSignature: PlaybackSignature,
        val nextStartMs: Long,
        val resumePositionMs: Long,
        val crossfadeMs: Long,
        val beatmatchSpeed: Float,
        val startedAtMs: Long,
        val basePlaybackParameters: PlaybackParameters,
        val baseVolume: Float,
        val currentItemClipStartMs: Long,
        val nominalStartSourceMs: Long,
        val beatAlignment: BeatPhaseAlignment?,
        /** 主队列里 next 条目的头裁剪量（源坐标）：接管 seek 前必须换算，否则跳位。 */
        val nextItemClipStartMs: Long = 0L,
        /** 上一首未裁掉的尾静音：重叠在末声处结束，接管时直接跳过这段。 */
        val outgoingTailTrimMs: Long = 0L,
        val style: TransitionStyle,
        val handoffT: Float,
        val normalPlayback: Boolean,
        /** 渲染模式：辅播放器播放预渲染桥接片段，两端在相同内容上交接。 */
        val rendered: RenderedTransition? = null,
        /** 音色保护：上一首人声可闻到的进度 / 下一首人声从哪个进度起可闻；null = 不保护。 */
        val outgoingVocalUntilT: Float? = null,
        val incomingVocalFromT: Float? = null,
        var auxReadyDelayMs: Long? = null,
        var fadeStartedAtMs: Long? = null,
        var effectiveCrossfadeMs: Long? = null,
        var handoffWaitExtendedLogged: Boolean = false,
        var alignmentAttempts: Int = 0,
        var queueVersionChangeLogged: Boolean = false,
        var takingOver: Boolean = false,
        var scheduledStartSourceMs: Long? = null,
        var auxStartedAtMs: Long? = null,
        var lastAuxPositionMs: Long = -1L,
        var lastAuxProgressAtMs: Long = startedAtMs,
        var initialBeatPhaseErrorMs: Double? = null,
        var maxBeatPhaseErrorMs: Double? = null,
        var lastPhaseCorrectionAtMs: Long = 0L,
        var handoffSpeed: Float = beatmatchSpeed,
        var beatPhaseTracking: Boolean = beatAlignment != null,
        var lastAudibleNextSourceMs: Long? = null,
        var fadeAuxPositionMs: Long = 0L,
        var fadeRemainingMs: Float = 0f,
        var auxFailure: AuxFailure? = null,
        /** 主播放器 seek 后到真正出声有固定滞后：接管目标按实测偏差自适应提前。 */
        var handoffLeadMs: Long = HANDOFF_SEEK_LEAD_MS,
        /** 接管/导入交接时被对齐的那一侧开始出声的时刻：之后要等位置上报稳定才测偏差。 */
        var alignPlayingSinceMs: Long? = null,
        /** 起播确认：位置真正开始走动才算出声（输出起播期间位置冻结）。 */
        var alignStartPositionMs: Long = -1L,
        var alignWaitingSinceMs: Long? = null,
        /** 本次 seek 后是否已用首个稳定偏差更新过 seek 滞后估计。 */
        var seekLagSampled: Boolean = false,
        /** 起播等待超时才放行（位置其实没走）：这次测量不可信，不学习滞后。 */
        var alignStartedByTimeout: Boolean = false,
        /** 交接中最近一次内部 seek 的时刻：就绪超时从它算起。 */
        var lastInternalSeekAtMs: Long = 0L,
        /** B 卡住/播完后已静音 B、改由主播放器追到冻结点再出声；之后不再回到对齐流程。 */
        var stallFrozenAuxSourceMs: Long? = null,
        /** 进入追冻结点的时刻与当时的落后量：超过应有时间仍没追上就放弃（主播放器自己也卡了）。 */
        var stallSwitchAtMs: Long = 0L,
        var stallSwitchBehindMs: Long = 0L,
        /** 主播放器起播后又缓冲过：这次测量不可信，不学习滞后。 */
        var lagSampleTainted: Boolean = false,
        /** 主播放器连续不就绪的起点：就绪超时从“最近一次 seek / 最近一次变成不就绪”算起。 */
        var mainNotReadySinceMs: Long? = null,
        /** 渲染导入段辅播放器最近一次 seek：起播超时从它重新计时。 */
        var lastAuxSeekAtMs: Long = 0L,
        var stableAlignSamples: Int = 0,
        var alignNudged: Boolean = false,
        var lastFadeProgress: Float = 0f,
        var auxStallLogged: Boolean = false,
        /** 交权后 B 继续升到满音量：起点音量、起始时刻、时长（0 = 已到满或不需要）。 */
        var handoffAuxVolumeFrom: Float = 0f,
        var handoffAuxRampStartMs: Long = 0L,
        var handoffAuxRampMs: Long = 0L,
        /** 最终淡变开始时 B 的实际音量：从它淡出，不跳回满音量。 */
        var handoffFadeAuxFrom: Float? = null,
    )

    private data class AuxFailure(val reason: String, val startedAtMs: Long, val mainVolumeFrom: Float)

    /** 这台设备上 seek 到真正出声的滞后（跨次接歌学习）：接管目标按它提前，尽量一次落准。 */
    private var learnedSeekLagMs: Long =
        seekLagPrefs?.getLong(KEY_SEEK_LAG_MS, -1L)?.takeIf { it >= 0L } ?: HANDOFF_SEEK_LEAD_MS
    private var seekLagLearned: Boolean = (seekLagPrefs?.getLong(KEY_SEEK_LAG_MS, -1L) ?: -1L) >= 0L

    private val mainListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val a = active ?: return
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK &&
                expectedMainSeek?.let { it.mediaId == mediaItem?.mediaId && it.index == mainPlayer.currentMediaItemIndex } != true
            ) {
                cancel("manual-media-transition")
                return
            }
            if (mediaItem?.mediaId == a.nextId && mainPlayer.currentMediaItemIndex == a.nextIndex) {
                if (a.rendered == null) {
                    if (a.takingOver) return
                    val auxAudible = a.fadeStartedAtMs != null && auxPlayer.volume > 0f
                    if (auxAudible && auxIsAdvancing(a, SystemClock.elapsedRealtime())) {
                        // 曲长突然缩短时 A 已经在下一首，不能继续把两边当成不同歌曲混音。
                        takeover(a, "early-transition-r$reason")
                    } else {
                        if (auxAudible) {
                            rememberAudibleNextPosition(a)
                            auxPlayer.volume = 0f
                        }
                        cancel("early-transition-before-aux-ready-r$reason")
                    }
                    return
                }
                if (a.fadeStartedAtMs == null || auxPlayer.playbackState != Player.STATE_READY) {
                    // B 还没形成可听的连续接力时，保留 A 的自然切歌；否则把 A 静音后等 B
                    // 只会人为制造空洞。
                    cancel("early-transition-before-aux-ready-r$reason")
                    return
                }
                // A 比 crossfade 早一步自然(gapless)进了 next(当前曲时长不准时会发生):
                // 立即接管 + seek 修正到接续点,把"从头多播"压到最小。
                takeover(a, "early-transition-r$reason")
            } else {
                cancel("transition-r$reason")
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (active != null && !playWhenReady) cancel("main-paused")
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (active == null) return
            if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
            ) {
                val expected = expectedMainSeek
                if (expected != null &&
                    newPosition.mediaItem?.mediaId == expected.mediaId &&
                    newPosition.mediaItemIndex == expected.index &&
                    kotlin.math.abs(newPosition.positionMs - expected.positionMs) <= INTERNAL_SEEK_TOLERANCE_MS
                ) {
                    expected.observed = true
                    return
                }
                // 只认本控制器刚发出的目标；接管期间的进度条/歌词 seek 同样归用户所有。
                cancel("main-seek-r$reason")
            }
        }

        override fun onEvents(player: Player, events: Player.Events) {
            if (expectedMainSeek?.observed == true) expectedMainSeek = null
        }

        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            val a = active ?: return
            if (!hasExpectedQueuePair(a)) cancel("timeline-changed-r$reason")
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            if (active != null) cancel("main-error-${error.errorCodeName}")
        }
    }

    /**
     * @param nextStartMs 下一首进入点(entryCue,跳过头静音/前奏后)
     * @param crossfadeMs 叠加时长(= 调用时当前曲剩余)
     * @param nextGainLinear 下一首已选定、受峰值余量约束的固定增益；null = 未测量，保持原始增益
     * @param outgoingTailTrimMs 上一首尾静音(实际播放毫秒)：重叠结束在末声而不是条目终点
     * @param style 过渡风格：两轨音量与效果按它的自动化曲线随进度变化
     * @param outgoingStartSourceMs 规划器指定的上一首出段起点（源坐标）；null = 按“末声前 crossfadeMs”推算
     * @param outgoingBeatMs 上一首拍长，回声延迟按风格的 echoBeats 换算
     */
    fun start(
        nextMediaItem: MediaItem,
        nextIndex: Int,
        nextStartMs: Long,
        crossfadeMs: Long,
        nextGainLinear: Float?,
        queueVersion: Long,
        pairKey: String,
        beatAlignment: BeatPhaseAlignment? = null,
        outgoingTailTrimMs: Long = 0L,
        style: TransitionStyle,
        handoffT: Float = DEFAULT_HANDOFF_T,
        outgoingStartSourceMs: Long? = null,
        outgoingBeatMs: Double? = null,
        rendered: RenderedTransition? = null,
        outgoingVocalUntilT: Float? = null,
        incomingVocalFromT: Float? = null,
        normalPlayback: Boolean = false,
    ): Boolean {
        if (active != null || crossfadeMs <= 0L) return false
        if (!PlaybackSessionClock.isCurrent(queueVersion)) {
            DiagnosticsLogStore.record(
                area = "transition",
                event = "stale_transition_cancel",
                fields = mapOf(
                    "pairKey" to pairKey,
                    "planQueueVersion" to queueVersion,
                    "currentQueueVersion" to PlaybackSessionClock.currentQueueVersion(),
                    "stage" to "crossfade_start",
                ),
            )
            return false
        }
        val currentItem = mainPlayer.currentMediaItem ?: return false
        val currentId = currentItem.mediaId
        val currentIndex = mainPlayer.currentMediaItemIndex
        if (currentIndex == androidx.media3.common.C.INDEX_UNSET) return false
        val currentSignature = currentItem.playbackSignature() ?: return false
        val nextSignature = nextMediaItem.playbackSignature() ?: return false
        if (immediateNextIndex(currentIndex) != nextIndex || !matchesExpectedNext(nextIndex, nextSignature)) {
            return false
        }
        val nextItemClipStartMs = nextMediaItem.clippingConfiguration.startPositionMs.coerceAtLeast(0L)
        // B 的入口不能早于主队列 next 条目的裁剪起点，否则 B 播出的那段内容 A 根本
        // 无法 seek 到，交权时只能向后跳。统一到两边都能表示的源坐标。
        val effectiveNextStartMs = maxOf(nextStartMs.coerceAtLeast(0L), nextItemClipStartMs)
        val baseParameters = mainPlayer.playbackParameters
        val nextSpeed = if (beatAlignment != null) {
            baseParameters.speed * beatAlignment.nextTempoRatio
        } else {
            baseParameters.speed
        }
        // 当前曲是拼接条目时，条目坐标 → 源坐标按余段偏移换算。
        val currentClipStartMs = app.pipo.nativeapp.playback.splice.SpliceRuntime.coordinator?.sourceOffsetMs(currentItem)
            ?: currentItem.clippingConfiguration.startPositionMs.coerceAtLeast(0L)
        val currentSourceMs = mainPlayer.currentPosition.coerceAtLeast(0L) + currentClipStartMs
        val remainingMs = mainRemainingRealtimeMs() ?: return false
        val bufferedAheadMs = (mainPlayer.bufferedPosition - mainPlayer.currentPosition).coerceAtLeast(0L)
        if (bufferedAheadMs < (minOf(remainingMs, MIN_OUTGOING_BUFFER_MS) * baseParameters.speed).roundToLong()) {
            return false
        }
        // 渲染片段按 1x 时间轴烘焙，主播放器变速时只能走实时混音。
        if (rendered != null && abs(baseParameters.speed - 1f) > 0.001f) return false
        val tailTrimMs = outgoingTailTrimMs.coerceIn(0L, remainingMs)
        val nominalStartSourceMs = rendered?.outgoingSegmentStartMs?.roundToLong()
            ?: outgoingStartSourceMs?.coerceAtLeast(currentSourceMs)
            ?: (currentSourceMs +
                ((remainingMs - tailTrimMs - crossfadeMs).coerceAtLeast(0L) * baseParameters.speed).roundToLong())
        val resumeMs = effectiveNextStartMs + (crossfadeMs * nextSpeed).roundToLong()
        // B 从 nextStart 开始播，并额外保留足够的尾垫：主播放器深 seek 在弱网/严格 ROM
        // 上可能超过 900ms；B 必须持续出声到 A 真正 READY，不能先自然 ended。
        val auxItem = if (rendered != null) {
            MediaItem.Builder()
                .setUri(Uri.fromFile(File(rendered.path)))
                .setMediaId("$RENDERED_MEDIA_ID_PREFIX${nextMediaItem.mediaId}")
                .build()
        } else nextMediaItem.buildUpon()
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(effectiveNextStartMs)
                    .setEndPositionMs(minOf(
                        resumeMs + (AUX_TAIL_PAD_MS * nextSpeed).roundToLong(),
                        nextMediaItem.clippingConfiguration.endPositionMs.takeIf { it > 0L } ?: Long.MAX_VALUE,
                    ))
                    .build(),
            )
            .build()
        val beatMs = outgoingBeatMs?.takeIf { it.isFinite() && it in 250.0..1_500.0 } ?: DEFAULT_BEAT_MS
        val echoDelayMs = (style.fx.echoBeats * beatMs).toFloat()
        mainFx.configureEcho(echoDelayMs, style.fx.echoFeedback, style.fx.echoLowpassHz)
        auxFx.configureEcho(echoDelayMs, style.fx.echoFeedback, style.fx.echoLowpassHz)
        val auxStartResult = runCatching {
            if (rendered != null) {
                // 两首的响度对齐增益与全部效果已烘焙进片段。
                auxGain.setLinear(1f)
                mainFx.reset()
                auxFx.reset()
            } else {
                auxGain.setLinear(nextGainLinear ?: PlaybackLoudness.gainFor(nextMediaItem, null).linear)
                applyStyleFx(style, 0f, outgoingVocalUntilT, incomingVocalFromT, crossfadeMs)
            }
            auxPlayer.setPlaybackParameters(PlaybackParameters(nextSpeed, baseParameters.pitch))
            auxPlayer.setMediaItem(auxItem)
            auxPlayer.volume = 0f
            auxPlayer.playWhenReady = false
            auxPlayer.prepare()
            true
        }
        if (auxStartResult.isFailure) {
            val error = auxStartResult.exceptionOrNull()
            runCatching { auxPlayer.volume = 0f }
            runCatching { auxPlayer.stop() }
            runCatching { auxPlayer.clearMediaItems() }
            runCatching { auxPlayer.setPlaybackParameters(PlaybackParameters(1f)) }
            runCatching { auxGain.setLinear(1f) }
            mainFx.reset()
            auxFx.reset()
            DiagnosticsLogStore.record(
                area = "automix",
                event = "realtime_crossfade_aux_start_failed",
                fields = mapOf(
                    "nextId" to nextMediaItem.mediaId,
                    "pairKey" to pairKey,
                    "errorType" to error?.javaClass?.simpleName,
                    "message" to error?.message,
                ),
            )
            if (normalPlayback) {
                onResult(
                    TransitionResult(
                        pairKey = pairKey,
                        sessionId = PlaybackSessionClock.sessionId,
                        queueVersion = queueVersion,
                        mode = TransitionMode.RealtimeCrossfade,
                        success = false,
                        failureReason = "aux-start-failed",
                    ),
                )
            }
            return false
        }

        mainPlayer.addListener(mainListener)
        active = Active(
            pairKey = pairKey,
            queueVersion = queueVersion,
            currentId = currentId,
            currentIndex = currentIndex,
            currentSignature = currentSignature,
            nextId = nextMediaItem.mediaId,
            nextIndex = nextIndex,
            nextSignature = nextSignature,
            nextStartMs = effectiveNextStartMs,
            resumePositionMs = resumeMs,
            crossfadeMs = crossfadeMs,
            beatmatchSpeed = nextSpeed,
            startedAtMs = SystemClock.elapsedRealtime(),
            basePlaybackParameters = baseParameters,
            baseVolume = (rampTargetMainVolume ?: mainPlayer.volume).also {
                // 打断还在进行的兜底渐变，并把主播放器直接放回渐变的目标音量。
                ++rampGeneration
                rampTargetMainVolume = null
                mainPlayer.volume = it
            },
            currentItemClipStartMs = currentClipStartMs,
            nominalStartSourceMs = nominalStartSourceMs,
            beatAlignment = beatAlignment,
            // nextMediaItem 是主队列里的原条目（带头裁剪）；aux 用 buildUpon 覆盖了
            // 裁剪所以播的是源坐标，主播放器接管时必须减回这个差值。
            nextItemClipStartMs = nextItemClipStartMs,
            outgoingTailTrimMs = tailTrimMs,
            style = style,
            handoffT = handoffT,
            normalPlayback = normalPlayback,
            rendered = rendered,
            outgoingVocalUntilT = outgoingVocalUntilT,
            incomingVocalFromT = incomingVocalFromT,
        )
        protectedNextMediaId = nextMediaItem.mediaId
        DiagnosticsLogStore.record(
            area = "automix",
            event = "realtime_crossfade_start",
            fields = mapOf(
                "nextId" to nextMediaItem.mediaId,
                "pairKey" to pairKey,
                "queueVersion" to queueVersion,
                "crossfadeMs" to crossfadeMs,
                "requestedNextStartMs" to nextStartMs,
                "nextStartMs" to effectiveNextStartMs,
                "nextItemClipStartMs" to nextItemClipStartMs,
                "resumeMs" to resumeMs,
                "beatmatchSpeed" to nextSpeed,
                "beatPhasePlanned" to (beatAlignment != null),
                "nominalStartSourceMs" to nominalStartSourceMs,
                "outgoingTailTrimMs" to tailTrimMs,
                "style" to style.id,
                "handoffT" to "%.2f".format(handoffT),
                "plannedOutgoingStartMs" to outgoingStartSourceMs,
                "echoDelayMs" to echoDelayMs.toLong(),
                "renderMode" to (rendered != null),
                "renderTotalMs" to rendered?.totalMs?.roundToLong(),
                "renderLeadInMs" to rendered?.leadInMs?.roundToLong(),
                "renderTailStartMs" to rendered?.tailStartMs?.roundToLong(),
                "renderTempoRatio" to rendered?.tempoRatio?.let { "%.4f".format(it) },
                "nextGain" to (nextGainLinear?.let { "%.3f".format(it) } ?: "live"),
            ),
        )
        scheduleTick()
        return true
    }

    private val tickRunnable = Runnable { tick() }
    private fun scheduleTick(delayMs: Long = TICK_MS) {
        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, delayMs.coerceAtLeast(1L))
    }

    private fun tick() {
        val a = active ?: return
        if (a.takingOver) return
        if (!validateActivePair(a, "crossfade_tick")) return
        val now = SystemClock.elapsedRealtime()
        a.auxFailure?.let {
            recoverRealtimeAuxFailure(a, it.reason, now)
            return
        }
        auxPlayer.playerError?.let {
            val reason = "aux-error-${it.errorCodeName}"
            if (a.rendered == null && a.fadeStartedAtMs != null) {
                recoverRealtimeAuxFailure(a, reason, now)
            } else {
                cancel(reason)
            }
            return
        }
        a.rendered?.let {
            tickRendered(a, it, now)
            return
        }
        val fadeStartedAtMs = a.fadeStartedAtMs
        if (fadeStartedAtMs == null) {
            if (!mainPlayer.isPlaying) {
                cancel("main-not-playing-before-fade")
                return
            }
            if (a.auxStartedAtMs == null) {
                val bufferedMs = (auxPlayer.bufferedPosition - auxPlayer.currentPosition).coerceAtLeast(0L)
                if (auxPlayer.playbackState != Player.STATE_READY || bufferedMs < MIN_AUX_BUFFER_MS) {
                    if (now - a.startedAtMs >= AUX_READY_TIMEOUT_MS) {
                        cancel("aux-ready-timeout")
                        return
                    }
                    scheduleTick()
                    return
                }
                val currentSourceMs = outgoingSourcePositionMs(a)
                val startSourceMs = a.scheduledStartSourceMs ?: run {
                    val notBeforeMs = maxOf(
                        a.nominalStartSourceMs,
                        currentSourceMs + (START_SCHEDULING_LEAD_MS * mainPlayer.playbackParameters.speed).roundToLong(),
                    )
                    (a.beatAlignment?.startPositionMs(notBeforeMs, a.nextStartMs) ?: notBeforeMs)
                        .also { a.scheduledStartSourceMs = it }
                }
                val untilStartMs = ((startSourceMs - currentSourceMs) / mainPlayer.playbackParameters.speed).roundToLong()
                val availableMs = (mainAudibleRemainingRealtimeMs(a) ?: 0L) -
                    untilStartMs.coerceAtLeast(0L) - REALTIME_HANDOFF_RESERVE_MS
                if (availableMs < MIN_EFFECTIVE_CROSSFADE_MS) {
                    cancel("aux-ready-too-late")
                    return
                }
                if (untilStartMs > 0L) {
                    scheduleTick(minOf(untilStartMs, if (untilStartMs <= 120L) START_TICK_MS else TICK_MS))
                    return
                }
                // 先 prepare 再按源时间开播，开播延迟不会被算进等功率淡变时长。
                a.auxStartedAtMs = now
                a.lastAuxPositionMs = auxPlayer.currentPosition
                a.lastAuxProgressAtMs = now
                auxPlayer.play()
                scheduleTick(START_TICK_MS)
                return
            }
            if (!auxIsAdvancing(a, now) || auxPlayer.currentPosition <= 0L) {
                if (now - (a.auxStartedAtMs ?: now) >= AUX_START_TIMEOUT_MS) {
                    cancel("aux-not-playing-after-start")
                    return
                }
                scheduleTick(START_TICK_MS)
                return
            }
            val effectiveCrossfadeMs = minOf(
                a.crossfadeMs,
                (mainAudibleRemainingRealtimeMs(a) ?: a.crossfadeMs) - REALTIME_HANDOFF_RESERVE_MS,
            )
            if (effectiveCrossfadeMs < MIN_EFFECTIVE_CROSSFADE_MS) {
                // B 准备得太晚时，不强行在曲尾做一个很短的音量跳变；回退到主播放器
                // 已经预缓冲好的自然 gapless，听感比仓促接管更稳定。
                cancel("aux-ready-too-late-${effectiveCrossfadeMs}ms")
                return
            }
            a.auxReadyDelayMs = now - a.startedAtMs
            a.fadeStartedAtMs = now
            a.fadeAuxPositionMs = auxPlayer.currentPosition.coerceAtLeast(0L)
            a.fadeRemainingMs = effectiveCrossfadeMs.toFloat()
            a.effectiveCrossfadeMs = effectiveCrossfadeMs
            a.beatAlignment?.let { alignment ->
                val phaseErrorMs = alignment.phaseErrorMs(
                    outgoingSourcePositionMs(a), auxSourcePositionMs(a), mainPlayer.playbackParameters.speed,
                )
                a.initialBeatPhaseErrorMs = phaseErrorMs
                a.maxBeatPhaseErrorMs = abs(phaseErrorMs)
                if (abs(phaseErrorMs) > MAX_INITIAL_PHASE_ERROR_MS) {
                    // 启动时钟没能及时跟上时，在尚未淡入前退回普通交叉淡变，不跳音频补拍。
                    a.beatPhaseTracking = false
                    auxPlayer.setPlaybackParameters(a.basePlaybackParameters)
                }
            }
            DiagnosticsLogStore.record(
                area = "automix",
                event = "realtime_crossfade_aux_ready",
                fields = mapOf(
                    "nextId" to a.nextId,
                    "pairKey" to a.pairKey,
                    "queueVersion" to a.queueVersion,
                    "auxReadyDelayMs" to a.auxReadyDelayMs,
                    "effectiveCrossfadeMs" to effectiveCrossfadeMs,
                    "auxTimelinePositionMs" to auxPlayer.currentPosition.coerceAtLeast(0L),
                    "auxSourcePositionMs" to auxSourcePositionMs(a),
                    "scheduledStartSourceMs" to a.scheduledStartSourceMs,
                    "beatPhaseTracking" to a.beatPhaseTracking,
                    "initialBeatPhaseErrorMs" to a.initialBeatPhaseErrorMs,
                    "phaseClock" to "player-media-position",
                ),
            )
            scheduleTick()
            return
        }
        val audibleRemainingMs = mainAudibleRemainingRealtimeMs(a)
        if (!auxIsAdvancing(a, now)) {
            // B 短暂缓冲时保留当前曲线位置。到曲尾仍未恢复，就由主播放器续播已听到的源位置。
            if (auxPlayer.playbackState == Player.STATE_ENDED ||
                now - a.lastAuxProgressAtMs >= AUX_FADE_STALL_TOLERANCE_MS ||
                (audibleRemainingMs != null && audibleRemainingMs <= REALTIME_RECOVERY_FADE_MS)
            ) {
                recoverRealtimeAuxFailure(a, "aux-not-playing-during-fade", now)
                return
            }
            if (!a.auxStallLogged) {
                a.auxStallLogged = true
                DiagnosticsLogStore.record(
                    area = "automix",
                    event = "realtime_crossfade_aux_stall",
                    fields = mapOf(
                        "nextId" to a.nextId,
                        "pairKey" to a.pairKey,
                        "auxPositionMs" to auxPlayer.currentPosition,
                        "progress" to "%.2f".format(a.lastFadeProgress),
                        "elapsedMs" to (now - fadeStartedAtMs),
                    ) + auxDiagnostics(),
                )
            }
            scheduleTick()
            return
        }
        val mainBuffering = mainPlayer.playWhenReady && mainPlayer.playbackState == Player.STATE_BUFFERING
        if (!mainPlayer.isPlaying && !mainBuffering) {
            cancel("main-not-playing-during-fade")
            return
        }
        if (mainPlayer.isPlaying) correctBeatPhase(a, now)
        val auxSpeed = auxPlayer.playbackParameters.speed.coerceAtLeast(0.1f)
        val auxPositionMs = auxPlayer.currentPosition
        val advancedMs = (auxPositionMs - a.fadeAuxPositionMs).coerceAtLeast(0L) / auxSpeed
        a.fadeAuxPositionMs = auxPositionMs
        // 从上个进度继续。缩短剩余曲线以适应 A 的曲尾或缓冲，B 没前进时不推进曲线。
        val safeRemainingMs = when {
            mainBuffering -> REALTIME_RECOVERY_FADE_MS.toFloat()
            audibleRemainingMs != null -> (audibleRemainingMs - REALTIME_HANDOFF_RESERVE_MS).coerceAtLeast(0L).toFloat()
            else -> a.fadeRemainingMs
        }
        val availableMs = minOf(a.fadeRemainingMs, safeRemainingMs + advancedMs)
        val p = when {
            advancedMs <= 0f -> a.lastFadeProgress
            advancedMs >= availableMs -> 1f
            else -> a.lastFadeProgress + (1f - a.lastFadeProgress) * (advancedMs / availableMs)
        }
        a.fadeRemainingMs = (availableMs - advancedMs).coerceAtLeast(0f)
        a.lastFadeProgress = p
        // 两轨音量与效果都按风格曲线走（等功率、低频交换、回声送出……）。
        auxPlayer.volume = a.baseVolume * a.style.incoming(FxParam.Gain, p).coerceIn(0f, 1f)
        mainPlayer.volume = a.baseVolume * a.style.outgoing(FxParam.Gain, p).coerceIn(0f, 1f)
        applyStyleFx(a.style, p, a.outgoingVocalUntilT, a.incomingVocalFromT, a.effectiveCrossfadeMs ?: a.crossfadeMs)
        if (p >= 1f || (p >= a.handoffT && mainPlayer.volume == 0f && auxPlayer.volume == a.baseVolume)) {
            takeover(a, "fade-handoff")
            return
        }
        scheduleTick()
    }

    /**
     * 渲染模式：片段 0 点对齐上一首的导入段起点开播；在导入段（两边是同一段上一首原声）
     * 校准漂移后线性交接给辅播放器，主播放器静音；片段进入尾段（下一首原声）后复用接管。
     */
    private fun tickRendered(a: Active, bridge: RenderedTransition, now: Long) {
        if (a.auxStartedAtMs == null) {
            if (!mainPlayer.isPlaying) {
                cancel("main-not-playing-before-render")
                return
            }
            if (auxPlayer.playbackState != Player.STATE_READY) {
                if (now - a.startedAtMs >= AUX_READY_TIMEOUT_MS) cancel("render-aux-ready-timeout") else scheduleTick()
                return
            }
            val lateMs = outgoingSourcePositionMs(a) - a.nominalStartSourceMs
            if (lateMs < 0L) {
                val untilStartMs = -lateMs
                scheduleTick(minOf(untilStartMs, if (untilStartMs <= 120L) START_TICK_MS else TICK_MS))
                return
            }
            if (lateMs > bridge.leadInMs - RENDER_MIN_HANDOFF_ROOM_MS) {
                cancel("render-too-late-${lateMs}ms")
                return
            }
            if (lateMs > 0L) {
                auxPlayer.seekTo(lateMs)
                a.lastAuxSeekAtMs = now
            }
            a.auxStartedAtMs = now
            a.lastAuxPositionMs = -1L
            a.lastAuxProgressAtMs = now
            auxPlayer.play()
            scheduleTick(START_TICK_MS)
            return
        }
        if (!auxIsAdvancing(a, now) || auxPlayer.currentPosition <= 0L) {
            // 重新 seek 后有缓冲 + 起播冻结：超时从最近一次 seek 重新计时。
            if (now - maxOf(a.auxStartedAtMs ?: now, a.lastAuxSeekAtMs) >= AUX_START_TIMEOUT_MS) {
                cancel("render-aux-not-playing")
            } else {
                scheduleTick(START_TICK_MS)
            }
            return
        }
        val auxPositionMs = auxPlayer.currentPosition
        if (a.fadeStartedAtMs == null) {
            if (!mainPlayer.isPlaying) {
                cancel("main-not-playing-during-render")
                return
            }
            // 导入段两边是同一段上一首：漂移必须先收敛，否则交接处会听到重拍/跳拍。
            // 辅播放器刚出声时位置上报不可信，先等稳定；之后静音中微调它的速度追平，
            // 只有偏得很远才重新 seek。
            if (a.alignPlayingSinceMs == null) {
                // seek 后位置先冻结在落点，真正开始走动才算出声。
                if (a.alignStartPositionMs < 0L) a.alignStartPositionMs = auxPositionMs
                if (auxPositionMs - a.alignStartPositionMs < START_ADVANCE_MIN_MS) {
                    scheduleTick()
                    return
                }
                a.alignPlayingSinceMs = now
            }
            if (now - (a.alignPlayingSinceMs ?: now) < HANDOFF_SETTLE_MS) {
                scheduleTick()
                return
            }
            val driftMs = outgoingSourcePositionMs(a) - (bridge.outgoingSegmentStartMs.roundToLong() + auxPositionMs)
            val roomLeftMs = bridge.leadInMs - RENDER_MIN_HANDOFF_ROOM_MS - auxPositionMs
            // 导入段期间辅播放器静音，重新 seek 听不到；导入段短，偏差稍大就直接 seek。
            if (abs(driftMs) > RENDER_RESEEK_DRIFT_MS) {
                // 辅播放器 seek 后同样要冻结一个起播滞后：落点按学到的滞后提前。
                val corrected = auxPositionMs + driftMs + learnedSeekLagMs
                if (a.alignmentAttempts >= MAX_RENDER_ALIGN_ATTEMPTS ||
                    corrected > bridge.leadInMs - RENDER_MIN_HANDOFF_ROOM_MS
                ) {
                    cancel("render-align-failed-${driftMs}ms")
                    return
                }
                a.alignmentAttempts += 1
                auxPlayer.seekTo(corrected.coerceAtLeast(0L))
                a.lastAuxSeekAtMs = now
                a.alignPlayingSinceMs = null
                a.alignStartPositionMs = -1L
                a.stableAlignSamples = 0
                a.lastAuxPositionMs = -1L
                a.lastAuxProgressAtMs = now
                scheduleTick(START_TICK_MS)
                return
            }
            a.stableAlignSamples = if (abs(driftMs) <= RENDER_ALIGN_TOLERANCE_MS) a.stableAlignSamples + 1 else 0
            if (a.stableAlignSamples < HANDOFF_STABLE_SAMPLES && roomLeftMs > 0L) {
                val correction = (driftMs / HANDOFF_NUDGE_HORIZON_MS).coerceIn(-MAX_HANDOFF_NUDGE, MAX_HANDOFF_NUDGE)
                a.alignNudged = a.alignNudged || abs(correction) > 0.001
                nudgeSpeed(auxPlayer, (a.basePlaybackParameters.speed * (1.0 + correction)).toFloat(), a.basePlaybackParameters.pitch)
                scheduleTick()
                return
            }
            auxPlayer.setPlaybackParameters(a.basePlaybackParameters)
            if (abs(driftMs) > HANDOFF_ACCEPTABLE_DRIFT_MS) {
                cancel("render-align-failed-${driftMs}ms")
                return
            }
            a.fadeStartedAtMs = now
            a.auxReadyDelayMs = now - a.startedAtMs
            a.initialBeatPhaseErrorMs = driftMs.toDouble()
            DiagnosticsLogStore.record(
                area = "automix",
                event = "realtime_crossfade_aux_ready",
                fields = mapOf(
                    "nextId" to a.nextId,
                    "pairKey" to a.pairKey,
                    "queueVersion" to a.queueVersion,
                    "renderMode" to true,
                    "auxReadyDelayMs" to a.auxReadyDelayMs,
                    "renderPositionMs" to auxPositionMs,
                    "handoffInDriftMs" to driftMs,
                    "alignmentAttempts" to a.alignmentAttempts,
                    "alignNudged" to a.alignNudged,
                ),
            )
            // 尾段接管有自己的校准预算，不能被导入段的尝试次数吃掉。
            a.alignmentAttempts = 0
            a.alignPlayingSinceMs = null
            a.alignStartPositionMs = -1L
            a.alignWaitingSinceMs = null
            a.stableAlignSamples = 0
            a.alignNudged = false
        }
        val fadeStartedAtMs = a.fadeStartedAtMs ?: now
        val q = ((now - fadeStartedAtMs).toFloat() / RENDER_HANDOFF_IN_MS).coerceIn(0f, 1f)
        mainPlayer.volume = a.baseVolume * (1f - q)
        auxPlayer.volume = a.baseVolume * q
        if (auxPositionMs >= bridge.tailStartMs + RENDER_TAIL_HANDOFF_DELAY_MS) {
            takeover(a, "render-tail")
            return
        }
        scheduleTick()
    }

    /**
     * 实时引擎能执行的效果：input/低通/高通/干声/回声（混响只在渲染引擎里）。
     * 音色保护（2026-10-29 用户裁决）：人声可闻期间按权重把低通收回直通、高通最多掐到 VOCAL_SAFE_HIGHPASS_HZ、
     * 干声回满、回声不送，边界前后 VOCAL_GUARD_RAMP_MS 内平滑过渡。
     */
    private fun applyStyleFx(style: TransitionStyle, p: Float, outgoingVocalUntilT: Float?, incomingVocalFromT: Float?, crossfadeMs: Long) {
        val rampT = (VOCAL_GUARD_RAMP_MS / crossfadeMs.coerceAtLeast(1L).toFloat()).coerceIn(0.01f, 0.25f)
        val wOut = outgoingVocalUntilT?.takeIf { it > 0f }?.let { until -> if (p < until) 1f else (1f - (p - until) / rampT).coerceIn(0f, 1f) } ?: 0f
        val wIn = incomingVocalFromT?.let { from -> if (p >= from) 1f else (1f - (from - p) / rampT).coerceIn(0f, 1f) } ?: 0f
        mainFx.set(
            lowpassHz = vocalSafeLowpass(style.outgoing(FxParam.Lowpass, p), wOut),
            highpassHz = vocalSafeHighpass(style.outgoing(FxParam.Highpass, p), wOut),
            input = style.outgoing(FxParam.Input, p),
            dry = style.outgoing(FxParam.Dry, p).let { it + (1f - it) * wOut },
            echoSend = style.outgoing(FxParam.Echo, p) * (1f - wOut),
        )
        auxFx.set(
            lowpassHz = vocalSafeLowpass(style.incoming(FxParam.Lowpass, p), wIn),
            highpassHz = vocalSafeHighpass(style.incoming(FxParam.Highpass, p), wIn),
            input = style.incoming(FxParam.Input, p),
            dry = style.incoming(FxParam.Dry, p).let { it + (1f - it) * wIn },
            echoSend = style.incoming(FxParam.Echo, p) * (1f - wIn),
        )
    }

    /** 人声可闻权重 [w] 下的截止频率：低通向直通收、高通向 VOCAL_SAFE_HIGHPASS_HZ 收，按对数刻度插值。 */
    private fun vocalSafeLowpass(hz: Float, w: Float): Float =
        if (w <= 0f) hz else exp(ln(hz) + (ln(max(hz, TransitionFxState.BYPASS_LOWPASS_HZ)) - ln(hz)) * w)

    private fun vocalSafeHighpass(hz: Float, w: Float): Float =
        if (w <= 0f) hz else exp(ln(hz) + (ln(min(hz, VOCAL_SAFE_HIGHPASS_HZ)) - ln(hz)) * w)

    private fun nudgeSpeed(player: ExoPlayer, speed: Float, pitch: Float) {
        if (abs(player.playbackParameters.speed - speed) >= MIN_NUDGE_SPEED_STEP) {
            player.setPlaybackParameters(PlaybackParameters(speed, pitch))
        }
    }

    private fun outgoingSourcePositionMs(a: Active): Long =
        a.currentItemClipStartMs + mainPlayer.currentPosition.coerceAtLeast(0L)

    private fun auxIsAdvancing(a: Active, now: Long, stallToleranceMs: Long = AUX_PROGRESS_STALL_MS): Boolean {
        rememberAudibleNextPosition(a)
        if (!auxPlayer.isPlaying || auxPlayer.playbackState != Player.STATE_READY) return false
        val positionMs = auxPlayer.currentPosition
        if (positionMs > a.lastAuxPositionMs) {
            a.lastAuxPositionMs = positionMs
            a.lastAuxProgressAtMs = now
        }
        return now - a.lastAuxProgressAtMs < stallToleranceMs
    }

    /** 辅播放器卡住时区分“没数据”（BUFFERING/不在加载）和“有数据但输出不走”（READY 且缓冲充足）。 */
    private fun auxDiagnostics(): Map<String, Any?> = mapOf(
        "auxState" to auxPlayer.playbackState,
        "auxIsPlaying" to auxPlayer.isPlaying,
        "auxIsLoading" to auxPlayer.isLoading,
        "auxBufferedAheadMs" to (auxPlayer.bufferedPosition - auxPlayer.currentPosition),
        "auxError" to auxPlayer.playerError?.errorCodeName,
    )

    /** 第一次实测直接采用（不跟默认 40ms 取平均），之后平滑；持久化给下个进程。 */
    private fun learnSeekLag(observedLagMs: Long) {
        val observed = observedLagMs.coerceIn(0L, MAX_HANDOFF_LEAD_MS)
        learnedSeekLagMs = if (seekLagLearned) {
            ((learnedSeekLagMs + observed) / 2).coerceIn(0L, MAX_HANDOFF_LEAD_MS)
        } else {
            observed
        }
        seekLagLearned = true
        seekLagPrefs?.edit()?.putLong(KEY_SEEK_LAG_MS, learnedSeekLagMs)?.apply()
    }

    /** 辅播放器（已裁剪的 B 或渲染片段）还能出声多久（墙钟毫秒）；未知时返回 null。 */
    private fun auxRemainingRealtimeMs(): Long? {
        val duration = auxPlayer.duration.takeIf { it != androidx.media3.common.C.TIME_UNSET && it > 0L } ?: return null
        val speed = auxPlayer.playbackParameters.speed.takeIf { it > 0f } ?: 1f
        return ((duration - auxPlayer.currentPosition).coerceAtLeast(0L) / speed).toLong()
    }

    private fun auxStalledTooLong(a: Active, now: Long): Boolean =
        !auxIsAdvancing(a, now) && now - a.lastAuxProgressAtMs >= AUX_FADE_STALL_TOLERANCE_MS

    /** B 失效后先由 A 播完还能播放的原曲，再接到 B 已听过的位置。 */
    private fun recoverRealtimeAuxFailure(a: Active, reason: String, now: Long) {
        val failure = a.auxFailure ?: run {
            rememberAudibleNextPosition(a)
            AuxFailure(reason, now, mainPlayer.volume).also {
                a.auxFailure = it
                auxPlayer.volume = 0f
                runCatching { auxPlayer.stop() }
                mainFx.reset()
                auxFx.reset()
            }
        }
        val remainingMs = mainAudibleRemainingRealtimeMs(a)
        if (!mainPlayer.isPlaying || remainingMs == 0L || a.lastAudibleNextSourceMs == null) {
            cancel(reason)
            return
        }
        val q = ((now - failure.startedAtMs).toFloat() / REALTIME_RECOVERY_FADE_MS).coerceIn(0f, 1f)
        mainPlayer.volume = failure.mainVolumeFrom + (a.baseVolume - failure.mainVolumeFrom) * q
        scheduleTick()
    }

    /** 兜底接续时 B 仍在出声：等主播放器出声后两边在同一段内容上交叉，结束后再收起辅播放器。 */
    private fun crossfadeAuxIntoMain(a: Active, fadeMs: Float, mainFrom: Float) {
        mainFx.reset()
        auxFx.reset()
        // 两边同一首歌：必须同速叠加，否则交叉期间会听到拍频/相位漂移。
        runCatching { mainPlayer.setPlaybackParameters(a.basePlaybackParameters) }
        runCatching { auxPlayer.setPlaybackParameters(a.basePlaybackParameters) }
        mainPlayer.volume = mainFrom
        val generation = ++rampGeneration
        rampTargetMainVolume = a.baseVolume
        val auxFrom = auxPlayer.volume
        val requestedAt = SystemClock.elapsedRealtime()
        var startedAt = 0L
        var startPositionMs = -1L
        fun finish() {
            rampTargetMainVolume = null
            restorePlayers(a)
            runCatching { auxPlayer.stop() }
            runCatching { auxPlayer.clearMediaItems() }
        }
        fun step() {
            if (generation != rampGeneration || active != null) return
            if (a.normalPlayback && (!mainPlayer.playWhenReady || !hasExpectedQueuePair(a))) {
                finish()
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (startedAt == 0L) {
                // B 要等主播放器真正出声（位置开始走）才开始淡出，否则起播滞后期间会掉成一个空洞。
                if (mainPlayer.isPlaying && startPositionMs < 0L) startPositionMs = mainPlayer.currentPosition
                val audible = startPositionMs >= 0L && mainPlayer.currentPosition - startPositionMs >= START_ADVANCE_MIN_MS
                if (!audible && now - requestedAt < CONTINUATION_WAIT_MS) {
                    handler.postDelayed({ step() }, RAMP_TICK_MS)
                    return
                }
                startedAt = now
            }
            val q = ((now - startedAt).toFloat() / fadeMs).coerceIn(0f, 1f)
            mainPlayer.volume = mainFrom + (a.baseVolume - mainFrom) * q
            auxPlayer.volume = auxFrom * (1f - q)
            if (q < 1f) {
                handler.postDelayed({ step() }, RAMP_TICK_MS)
            } else {
                finish()
            }
        }
        step()
    }

    /** 兜底接续时，等主播放器出声，再从当前音量平滑返回基准音量。 */
    private fun fadeInMainAfterContinuation(targetVolume: Float, mainFrom: Float) {
        val generation = ++rampGeneration
        rampTargetMainVolume = targetVolume
        mainPlayer.volume = mainFrom
        val requestedAt = SystemClock.elapsedRealtime()
        var startedAt = 0L
        fun step() {
            if (generation != rampGeneration || active != null) return
            val now = SystemClock.elapsedRealtime()
            if (startedAt == 0L) {
                if (!mainPlayer.isPlaying && now - requestedAt < CONTINUATION_WAIT_MS) {
                    handler.postDelayed({ step() }, RAMP_TICK_MS)
                    return
                }
                startedAt = now
            }
            val q = ((now - startedAt).toFloat() / CONTINUATION_FADE_IN_MS).coerceIn(0f, 1f)
            mainPlayer.volume = mainFrom + (targetVolume - mainFrom) * q
            if (q < 1f) handler.postDelayed({ step() }, RAMP_TICK_MS) else rampTargetMainVolume = null
        }
        step()
    }

    private fun rememberAudibleNextPosition(a: Active) {
        if (a.fadeStartedAtMs == null) return
        if (auxPlayer.volume > 0f) {
            a.lastAudibleNextSourceMs = maxOf(a.lastAudibleNextSourceMs ?: a.nextStartMs, auxSourcePositionMs(a))
        }
        if (mainPlayer.volume > 0f) {
            mainSourcePositionMs(a)?.let { sourceMs ->
                a.lastAudibleNextSourceMs = maxOf(a.lastAudibleNextSourceMs ?: a.nextStartMs, sourceMs)
            }
        }
    }

    /** 主播放器报错时，Service 也必须接着已混入的片段恢复，而不是读取错误后的零位置。 */
    fun resumePositionMsFor(mediaId: String): Long? {
        val a = active?.takeIf { it.nextId == mediaId } ?: return null
        rememberAudibleNextPosition(a)
        return a.lastAudibleNextSourceMs?.let { (it - a.nextItemClipStartMs).coerceAtLeast(0L) }
    }

    private fun correctBeatPhase(a: Active, now: Long) {
        val alignment = a.beatAlignment?.takeIf { a.beatPhaseTracking } ?: return
        if (now - a.lastPhaseCorrectionAtMs < PHASE_CORRECTION_INTERVAL_MS) return
        a.lastPhaseCorrectionAtMs = now
        val phaseErrorMs = alignment.phaseErrorMs(
            outgoingSourcePositionMs(a), auxSourcePositionMs(a), mainPlayer.playbackParameters.speed,
        )
        a.maxBeatPhaseErrorMs = maxOf(a.maxBeatPhaseErrorMs ?: 0.0, abs(phaseErrorMs))
        if (abs(phaseErrorMs) > MAX_TRACKING_PHASE_ERROR_MS) {
            // 已出声后不 seek/跳拍；保留连续的普通淡变，并如实标记本次没有保持对拍。
            a.beatPhaseTracking = false
            return
        }
        val correction = if (abs(phaseErrorMs) <= PHASE_DEADBAND_MS) 0.0 else
            (phaseErrorMs / PHASE_CORRECTION_HORIZON_MS).coerceIn(-MAX_PHASE_CORRECTION, MAX_PHASE_CORRECTION)
        val baseSpeed = mainPlayer.playbackParameters.speed
        val desiredSpeed = (baseSpeed * alignment.nextTempoRatio * (1.0 - correction)).toFloat()
            .coerceIn(
                (a.basePlaybackParameters.speed * BeatPhaseAlignment.MIN_TEMPO_RATIO).toFloat(),
                (a.basePlaybackParameters.speed * BeatPhaseAlignment.MAX_TEMPO_RATIO).toFloat(),
            )
        if (abs(auxPlayer.playbackParameters.speed - desiredSpeed) > 0.0005f) {
            auxPlayer.setPlaybackParameters(PlaybackParameters(desiredSpeed, a.basePlaybackParameters.pitch))
        }
    }

    /** 接管:先让 A 静音 seek/ready,B 继续出声;A 接上后再断 B。 */
    private fun takeover(a: Active, reason: String) {
        if (a.takingOver) return
        if (!validateActivePair(a, "handoff_start")) return
        a.takingOver = true
        handler.removeCallbacks(tickRunnable)
        val handoffStartedAtMs = SystemClock.elapsedRealtime()
        val actualResumeMs = actualResumePositionMs(a)
        a.handoffLeadMs = learnedSeekLagMs
        val targetSourcePositionMs = actualResumeMs + a.handoffLeadMs
        a.handoffSpeed = auxPlayer.playbackParameters.speed
        // 正常实时过渡到这里时 B 已到目标音量。只有 A 意外自然切歌才需要补完 B 的淡入。
        a.handoffAuxVolumeFrom = auxPlayer.volume
        a.handoffAuxRampStartMs = handoffStartedAtMs
        a.handoffAuxRampMs = when {
            a.rendered != null -> handoffAuxRampMs(a, handoffStartedAtMs)
            a.handoffAuxVolumeFrom < a.baseVolume -> REALTIME_RECOVERY_FADE_MS
            else -> 0L
        }
        DiagnosticsLogStore.record(
            area = "automix",
            event = "realtime_crossfade_handoff_start",
            fields = mapOf(
                "nextId" to a.nextId,
                "pairKey" to a.pairKey,
                "queueVersion" to a.queueVersion,
                "reason" to reason,
                "progress" to "%.2f".format(a.lastFadeProgress),
                "fadeElapsedMs" to a.fadeStartedAtMs?.let { handoffStartedAtMs - it },
                "effectiveCrossfadeMs" to a.effectiveCrossfadeMs,
                "mainRemainingMs" to mainAudibleRemainingRealtimeMs(a),
                "outgoingSourceMs" to outgoingSourcePositionMs(a),
                "auxSourceMs" to auxSourcePositionMs(a),
                "targetSourceMs" to targetSourcePositionMs,
                "learnedSeekLagMs" to learnedSeekLagMs,
                "handoffSpeed" to "%.4f".format(a.handoffSpeed),
                "auxVolume" to "%.2f".format(auxPlayer.volume),
                "auxRampMs" to a.handoffAuxRampMs,
            ) + auxDiagnostics(),
        )
        // 主播放器即将改播下一首：先在静音中撤掉上一首的扫频，交接两侧都是直通。
        mainFx.reset()
        auxFx.reset()
        runCatching {
            mainPlayer.volume = 0f
            // A 与 B 在交接淡变期间保持同速，避免同一段音频以两个速度叠加产生拍频；
            // 完成交接时再在 180ms 内平滑回到 1x。
            mainPlayer.setPlaybackParameters(PlaybackParameters(a.handoffSpeed, a.basePlaybackParameters.pitch))
            seekMainToSourcePosition(a, targetSourcePositionMs)
            if (mainPlayer.playbackState == Player.STATE_IDLE || mainPlayer.playbackState == Player.STATE_ENDED) {
                mainPlayer.prepare()
            }
            mainPlayer.play()
            waitForMainReadyThenFinish(a, reason, actualResumeMs, handoffStartedAtMs)
        }.onFailure { err ->
            cancel("main-seek-failed-${err::class.java.simpleName}")
        }
    }

    private fun waitForMainReadyThenFinish(
        a: Active,
        reason: String,
        actualResumeMs: Long,
        handoffStartedAtMs: Long,
    ) {
        if (active !== a) return
        if (!validateActivePair(a, "handoff_wait")) return
        if (a.stallFrozenAuxSourceMs == null && auxStalledTooLong(a, SystemClock.elapsedRealtime())) {
            cancel("aux-not-playing-during-handoff")
            return
        }
        val now = SystemClock.elapsedRealtime()
        rampAuxAfterTakeover(a, now)
        val elapsedMs = now - handoffStartedAtMs
        // 重新落点后的短暂 BUFFERING 不能算进首次接管的就绪超时。
        val ready = mainPlayer.currentMediaItemIndex == a.nextIndex &&
            mainPlayer.currentMediaItem?.mediaId == a.nextId &&
            mainPlayer.playbackState == Player.STATE_READY && mainPlayer.isPlaying
        if (ready) {
            a.mainNotReadySinceMs = null
        } else if (a.mainNotReadySinceMs == null) {
            a.mainNotReadySinceMs = now
        }
        val sinceSeekMs = now - maxOf(handoffStartedAtMs, a.lastInternalSeekAtMs, a.mainNotReadySinceMs ?: now)
        if (!ready) {
            // 起播后又缓冲：恢复后会再冻结一次，重新检测起播；这次偏差测量不可信，不学习滞后。
            if (a.alignPlayingSinceMs != null && !a.seekLagSampled) a.lagSampleTainted = true
            a.alignPlayingSinceMs = null
            a.alignStartPositionMs = -1L
            a.alignWaitingSinceMs = null
            if (elapsedMs >= HANDOFF_READY_SOFT_TIMEOUT_MS && !a.handoffWaitExtendedLogged) {
                a.handoffWaitExtendedLogged = true
                DiagnosticsLogStore.record(
                    area = "automix",
                    event = "realtime_crossfade_handoff_wait_extended",
                    fields = mapOf(
                        "nextId" to a.nextId,
                        "pairKey" to a.pairKey,
                        "elapsedMs" to elapsedMs,
                        "mainState" to mainPlayer.playbackState,
                        "auxState" to auxPlayer.playbackState,
                        "auxSourcePositionMs" to auxSourcePositionMs(a),
                    ),
                )
            }
            if (sinceSeekMs >= HANDOFF_READY_HARD_TIMEOUT_MS ||
                auxPlayer.playbackState == Player.STATE_ENDED ||
                auxPlayer.playerError != null
            ) {
                // 绝不执行“main 未 READY 也把 aux 淡到 0”的旧逻辑；超时交给主播放器
                // 原有坏源/网络恢复链处理。
                cancel("main-ready-timeout")
                return
            }
            handler.postDelayed(
                { waitForMainReadyThenFinish(a, reason, actualResumeMs, handoffStartedAtMs) },
                TICK_MS,
            )
            return
        }

        // isPlaying 不等于已出声：蓝牙等输出起播时位置会冻结几百毫秒，期间测的偏差全是假的。
        // 位置真正开始走动才算出声（seek 后位置会先跳十几毫秒再冻结，所以门槛要高于这个跳变），
        // 再等位置上报稳定后测偏差。
        if (a.alignPlayingSinceMs == null) {
            val positionMs = mainPlayer.currentPosition
            if (a.alignStartPositionMs < 0L) {
                a.alignStartPositionMs = positionMs
                a.alignWaitingSinceMs = now
            }
            val advanced = positionMs - a.alignStartPositionMs >= START_ADVANCE_MIN_MS
            val waitedMs = now - (a.alignWaitingSinceMs ?: now)
            if (!advanced && waitedMs < MAIN_START_FREEZE_MAX_MS) {
                scheduleHandoffWait(a, reason, actualResumeMs, handoffStartedAtMs)
                return
            }
            a.alignPlayingSinceMs = now
            a.alignStartedByTimeout = !advanced
        }
        val alignElapsedMs = now - (a.alignPlayingSinceMs ?: now)

        // B 卡住/播完时已经切到“主播放器追到冻结点再出声”：既不重放，也不回到对齐流程。
        a.stallFrozenAuxSourceMs?.let { frozenMs ->
            continueAfterAuxStall(a, reason, actualResumeMs, handoffStartedAtMs, frozenMs, now)
            return
        }
        // 正在出声的 B 卡住或播完了，而主播放器已经在静音中播 B：主播放器在前或基本对齐就立刻淡入；
        // 落后就继续静音，等它播到 B 停下的位置再淡入（停顿 = 落后的那一点，不重放已听过的内容）。
        val auxGone = auxPlayer.playbackState == Player.STATE_ENDED || auxPlayer.playerError != null
        val auxAdvancing = auxIsAdvancing(a, now, AUX_HANDOFF_SWITCH_STALL_MS)
        // 短暂缓冲（几十毫秒）不切换：只有 B 播完/出错，或真的停了 350ms 以上才切。
        if (auxGone || (!auxAdvancing && now - a.lastAuxProgressAtMs >= AUX_HANDOFF_SWITCH_STALL_MS)) {
            if (a.alignStartedByTimeout) {
                // 主播放器自己也没真正出声：交给只向前的续接逻辑。
                cancel("aux-not-playing-main-not-started")
                return
            }
            val frozenMs = auxSourcePositionMs(a)
            DiagnosticsLogStore.record(
                area = "automix",
                event = "realtime_crossfade_handoff_aux_stalled_switch",
                fields = mapOf(
                    "nextId" to a.nextId,
                    "pairKey" to a.pairKey,
                    "auxStalledMs" to (now - a.lastAuxProgressAtMs),
                    "alignElapsedMs" to alignElapsedMs,
                    "auxSourcePositionMs" to frozenMs,
                    "mainSourcePositionMs" to mainSourcePositionMs(a),
                    "learnedSeekLagMs" to learnedSeekLagMs,
                ) + auxDiagnostics(),
            )
            a.stallFrozenAuxSourceMs = frozenMs
            a.stallSwitchAtMs = now
            a.stallSwitchBehindMs = (frozenMs - (mainSourcePositionMs(a) ?: frozenMs)).coerceAtLeast(0L)
            // 立即静音 B：它恢复后会从旧位置冒出来叠成重影。
            auxPlayer.volume = 0f
            mainPlayer.setPlaybackParameters(PlaybackParameters(a.handoffSpeed, a.basePlaybackParameters.pitch))
            continueAfterAuxStall(a, reason, actualResumeMs, handoffStartedAtMs, frozenMs, now)
            return
        }
        if (alignElapsedMs < HANDOFF_SETTLE_MS) {
            scheduleHandoffWait(a, reason, actualResumeMs, handoffStartedAtMs)
            return
        }
        val auxSourceMs = auxSourcePositionMs(a)
        val mainSourceMs = mainSourcePositionMs(a) ?: run {
            cancel("main-position-unavailable")
            return
        }
        val signedDriftMs = mainSourceMs - auxSourceMs
        if (!a.seekLagSampled) {
            // 落点 = 目标 + 0、B 走过了滞后 L：偏差 = 提前量 − L。用它更新本机 seek 滞后估计。
            // 起播等待超时放行的那次位置其实没走，测量不可信，不学。
            a.seekLagSampled = true
            if (!a.alignStartedByTimeout && !a.lagSampleTainted) learnSeekLag(a.handoffLeadMs - signedDriftMs)
        }
        val auxRemainingMs = auxRemainingRealtimeMs()
        // 主播放器静音，重新 seek 听不到；但每次 seek 要再花“起播滞后 + 稳定 + 淡变”的时间，
        // 只有 B 剩余够这些时才允许，偏差稍大就按学到的滞后重新落点，比慢慢变速追快得多。
        val reseekRoomMs = learnedSeekLagMs + HANDOFF_SETTLE_MS + HANDOFF_FADE_MS + RESEEK_ROOM_MARGIN_MS
        if (kotlin.math.abs(signedDriftMs) > HANDOFF_RESEEK_DRIFT_MS &&
            a.alignmentAttempts < MAX_HANDOFF_ALIGNMENT_ATTEMPTS &&
            (auxRemainingMs ?: Long.MAX_VALUE) >= reseekRoomMs
        ) {
            a.alignmentAttempts += 1
            a.handoffLeadMs = learnedSeekLagMs
            a.alignPlayingSinceMs = null
            a.alignStartPositionMs = -1L
            a.alignWaitingSinceMs = null
            a.alignStartedByTimeout = false
            a.lagSampleTainted = false
            a.seekLagSampled = false
            a.stableAlignSamples = 0
            a.lastInternalSeekAtMs = now
            DiagnosticsLogStore.record(
                area = "automix",
                event = "realtime_crossfade_handoff_reseek",
                fields = mapOf(
                    "nextId" to a.nextId,
                    "pairKey" to a.pairKey,
                    "signedDriftMs" to signedDriftMs,
                    "handoffLeadMs" to a.handoffLeadMs,
                    "auxRemainingMs" to auxRemainingMs,
                    "attempt" to a.alignmentAttempts,
                ),
            )
            runCatching {
                mainPlayer.setPlaybackParameters(PlaybackParameters(a.handoffSpeed, a.basePlaybackParameters.pitch))
                seekMainToSourcePosition(a, auxSourceMs + a.handoffLeadMs)
                mainPlayer.play()
            }.onFailure {
                cancel("main-realign-failed-${it::class.java.simpleName}")
                return
            }
            scheduleHandoffWait(a, reason, actualResumeMs, handoffStartedAtMs)
            return
        }
        a.stableAlignSamples = if (kotlin.math.abs(signedDriftMs) <= HANDOFF_ALIGNMENT_TOLERANCE_MS) {
            a.stableAlignSamples + 1
        } else {
            0
        }
        // B（裁剪片段或渲染尾段）剩余有限：不够再微调时停止，按偏差方向收尾，
        // 绝不能让 B 在主播放器还静音时播完。
        val auxRoomLeft = (auxRemainingMs ?: Long.MAX_VALUE) > HANDOFF_MIN_AUX_REMAINING_MS
        val withinBudget = alignElapsedMs < HANDOFF_ALIGN_BUDGET_MS
        if (a.stableAlignSamples < HANDOFF_STABLE_SAMPLES && withinBudget && auxRoomLeft) {
            nudgeMainToward(a, signedDriftMs)
            scheduleHandoffWait(a, reason, actualResumeMs, handoffStartedAtMs)
            return
        }
        val aligned = kotlin.math.abs(signedDriftMs) <= HANDOFF_ACCEPTABLE_DRIFT_MS
        // 收尾窗口：主播放器在前最多跳过一点；在后最多 100ms（再多就是听得出的重放）。
        val forcedOk = signedDriftMs in -HANDOFF_FORCED_BEHIND_MS..HANDOFF_FORCED_AHEAD_MS
        if (!aligned && !(forcedOk || (!auxRoomLeft && signedDriftMs > 0L))) {
            if (!auxRoomLeft) {
                // 主播放器还落后、B 快播完：继续变速追，B 停下后走“追到冻结点再出声”，不重放。
                nudgeMainToward(a, signedDriftMs)
                scheduleHandoffWait(a, reason, actualResumeMs, handoffStartedAtMs)
                return
            }
            DiagnosticsLogStore.record(
                area = "automix",
                event = "realtime_crossfade_alignment_failed",
                fields = mapOf(
                    "nextId" to a.nextId,
                    "pairKey" to a.pairKey,
                    "signedDriftMs" to signedDriftMs,
                    "alignmentAttempts" to a.alignmentAttempts,
                    "handoffLeadMs" to a.handoffLeadMs,
                    "learnedSeekLagMs" to learnedSeekLagMs,
                    "alignElapsedMs" to alignElapsedMs,
                    "auxRemainingMs" to auxRemainingMs,
                    "auxSourcePositionMs" to auxSourceMs,
                    "mainSourcePositionMs" to mainSourceMs,
                ),
            )
            // 大偏移时双开 180ms 会把同一鼓点播放两遍；宁可终止本次智能接歌并让
            // 主播放器继续，也不能把不合格交接记录为成功。
            cancel("handoff-drift-${signedDriftMs}ms")
            return
        }
        mainPlayer.setPlaybackParameters(PlaybackParameters(a.handoffSpeed, a.basePlaybackParameters.pitch))
        fadeMainInAuxOut(
            a = a,
            reason = reason,
            actualResumeMs = actualResumeMs,
            handoffStartedAtMs = handoffStartedAtMs,
            fadeStartedAtMs = now,
            initialDriftMs = kotlin.math.abs(signedDriftMs),
        )
    }

    private fun scheduleHandoffWait(a: Active, reason: String, actualResumeMs: Long, handoffStartedAtMs: Long) {
        handler.postDelayed(
            { waitForMainReadyThenFinish(a, reason, actualResumeMs, handoffStartedAtMs) },
            TICK_MS,
        )
    }

    /** 交权后 B 还要升多久到满：淡变剩余时间，限定在 [HANDOFF_AUX_RAMP_MIN_MS, HANDOFF_AUX_RAMP_MAX_MS]。 */
    private fun handoffAuxRampMs(a: Active, now: Long): Long {
        val fadeMs = a.effectiveCrossfadeMs ?: a.crossfadeMs
        val elapsedMs = a.fadeStartedAtMs?.let { now - it } ?: fadeMs
        return (fadeMs - elapsedMs).coerceIn(HANDOFF_AUX_RAMP_MIN_MS, HANDOFF_AUX_RAMP_MAX_MS)
    }

    /** 交权后对齐期间 B 继续升到满音量；B 卡住被静音后不再碰它。 */
    private fun rampAuxAfterTakeover(a: Active, now: Long) {
        if (a.handoffAuxRampMs <= 0L || a.stallFrozenAuxSourceMs != null) return
        val q = ((now - a.handoffAuxRampStartMs).toFloat() / a.handoffAuxRampMs).coerceIn(0f, 1f)
        auxPlayer.volume = a.handoffAuxVolumeFrom + (a.baseVolume - a.handoffAuxVolumeFrom) * q
        if (q >= 1f) a.handoffAuxRampMs = 0L
    }

    /** 主播放器此时静音：微调它的速度追平偏差（听不到），B 照常出声。 */
    private fun nudgeMainToward(a: Active, signedDriftMs: Long) {
        val correction = (signedDriftMs / HANDOFF_NUDGE_HORIZON_MS).coerceIn(-MAX_HANDOFF_NUDGE, MAX_HANDOFF_NUDGE)
        a.alignNudged = a.alignNudged || kotlin.math.abs(correction) > 0.001
        nudgeSpeed(mainPlayer, (a.handoffSpeed * (1.0 - correction)).toFloat(), a.basePlaybackParameters.pitch)
    }

    /**
     * B 已停（卡住或播完）且已静音：主播放器播到 B 停下的位置（容差内）就淡入；
     * 落后太多（主播放器异常）交给只向前的续接。
     */
    private fun continueAfterAuxStall(
        a: Active,
        reason: String,
        actualResumeMs: Long,
        handoffStartedAtMs: Long,
        frozenAuxSourceMs: Long,
        now: Long,
    ) {
        auxPlayer.volume = 0f
        val mainSourceMs = mainSourcePositionMs(a) ?: run {
            cancel("aux-not-playing-main-position-unavailable")
            return
        }
        val driftMs = mainSourceMs - frozenAuxSourceMs
        // 落后超过“一次 seek 起播滞后”时，静音追赶比向前 seek 的空洞更长：交给只向前的续接。
        val maxCatchUpMs = minOf(MAX_STALL_CATCH_UP_MS, learnedSeekLagMs + STALL_CATCH_UP_SEEK_MARGIN_MS)
        if (driftMs < -maxCatchUpMs) {
            cancel("aux-not-playing-main-behind-${driftMs}ms")
            return
        }
        if (driftMs < -STALL_CATCH_UP_TOLERANCE_MS) {
            // 按落后量应在这段时间内追上；超时说明主播放器自己也停了，不能两边静音地一直等。
            val speed = mainPlayer.playbackParameters.speed.takeIf { it > 0f } ?: 1f
            val deadlineMs = (a.stallSwitchBehindMs / speed).toLong() + learnedSeekLagMs + STALL_CATCH_UP_GRACE_MS
            if (now - a.stallSwitchAtMs > deadlineMs) {
                cancel("aux-not-playing-main-stalled")
                return
            }
            scheduleHandoffWait(a, reason, actualResumeMs, handoffStartedAtMs)
            return
        }
        mainPlayer.setPlaybackParameters(PlaybackParameters(a.handoffSpeed, a.basePlaybackParameters.pitch))
        fadeMainInAuxOut(
            a = a,
            reason = "aux-stalled-switch",
            actualResumeMs = actualResumeMs,
            handoffStartedAtMs = handoffStartedAtMs,
            fadeStartedAtMs = now,
            initialDriftMs = kotlin.math.abs(driftMs),
            auxStalledSwitch = true,
        )
    }

    private fun fadeMainInAuxOut(
        a: Active,
        reason: String,
        actualResumeMs: Long,
        handoffStartedAtMs: Long,
        fadeStartedAtMs: Long,
        initialDriftMs: Long,
        auxStalledSwitch: Boolean = false,
    ) {
        if (active !== a) return
        // B 卡住后的切换：主播放器已确认在正常出声，不再因 B 停滞而取消。
        if (!auxStalledSwitch && auxStalledTooLong(a, SystemClock.elapsedRealtime())) {
            cancel("aux-not-playing-during-handoff-fade")
            return
        }
        if (mainPlayer.currentMediaItemIndex != a.nextIndex ||
            mainPlayer.currentMediaItem?.mediaId != a.nextId ||
            mainPlayer.playbackState != Player.STATE_READY || !mainPlayer.isPlaying
        ) {
            mainPlayer.volume = 0f
            // 卡住的 B 不能恢复音量：它恢复后会从旧位置满音量重播。
            if (!auxStalledSwitch) auxPlayer.volume = a.baseVolume
            a.handoffAuxRampMs = 0L
            a.handoffFadeAuxFrom = null
            waitForMainReadyThenFinish(a, reason, actualResumeMs, handoffStartedAtMs)
            return
        }
        val elapsed = SystemClock.elapsedRealtime() - fadeStartedAtMs
        val fadeMs = if (a.rendered == null && !auxStalledSwitch && initialDriftMs > HANDOFF_ALIGNMENT_TOLERANCE_MS) {
            SHORT_CONTINUATION_FADE_MS
        } else {
            HANDOFF_FADE_MS.toFloat()
        }
        val p = (elapsed.toFloat() / fadeMs).coerceIn(0f, 1f)
        // B 从它此刻的实际音量淡出（交权后的续升可能还没到满），不跳回满音量。
        val auxFrom = a.handoffFadeAuxFrom ?: auxPlayer.volume.also { a.handoffFadeAuxFrom = it }
        mainPlayer.volume = a.baseVolume * p
        auxPlayer.volume = if (auxStalledSwitch) 0f else auxFrom * (1f - p)
        val handoffSpeed = a.handoffSpeed + ((a.basePlaybackParameters.speed - a.handoffSpeed) * p)
        // 此时两边是同一首歌，必须一起回到基准速度，不能在重叠出声时仅让 A 变速。
        val parameters = PlaybackParameters(handoffSpeed, a.basePlaybackParameters.pitch)
        mainPlayer.setPlaybackParameters(parameters)
        auxPlayer.setPlaybackParameters(parameters)
        if (p < 1f) {
            handler.postDelayed(
                {
                    fadeMainInAuxOut(
                        a,
                        reason,
                        actualResumeMs,
                        handoffStartedAtMs,
                        fadeStartedAtMs,
                        initialDriftMs,
                        auxStalledSwitch,
                    )
                },
                if (a.rendered == null) RAMP_TICK_MS else TICK_MS,
            )
            return
        }
        // 切换时 B 已冻结，结束时再比对它没有意义：记录切换那一刻的偏差。
        val finalDriftMs = if (auxStalledSwitch) initialDriftMs else mainSourcePositionMs(a)?.let { mainSourceMs ->
            kotlin.math.abs(mainSourceMs - auxSourcePositionMs(a))
        } ?: initialDriftMs
        finishHandoff(
            a = a,
            reason = reason,
            actualResumeMs = actualResumeMs,
            handoffStartedAtMs = handoffStartedAtMs,
            handoffDriftMs = finalDriftMs,
        )
    }

    private fun finishHandoff(
        a: Active,
        reason: String,
        actualResumeMs: Long,
        handoffStartedAtMs: Long,
        handoffDriftMs: Long,
    ) {
        handler.removeCallbacks(tickRunnable)
        runCatching { mainPlayer.removeListener(mainListener) }
        active = null
        expectedMainSeek = null
        restorePlayers(a)
        runCatching { auxPlayer.stop() }
        runCatching { auxPlayer.clearMediaItems() }
        protectedNextMediaId = null
        val fadeStart = a.fadeStartedAtMs ?: a.startedAtMs
        val now = SystemClock.elapsedRealtime()
        DiagnosticsLogStore.record(
            area = "automix",
            event = "realtime_crossfade_takeover",
            fields = mapOf(
                "nextId" to a.nextId,
                "pairKey" to a.pairKey,
                "queueVersion" to a.queueVersion,
                "reason" to reason,
                "resumeMs" to a.resumePositionMs,
                "actualResumeMs" to actualResumeMs,
                "plannedResumeDriftMs" to kotlin.math.abs(actualResumeMs - a.resumePositionMs),
                "handoffDriftMs" to handoffDriftMs,
                "alignmentAttempts" to a.alignmentAttempts,
                "alignNudged" to a.alignNudged,
                "alignElapsedMs" to a.alignPlayingSinceMs?.let { now - it },
                "learnedSeekLagMs" to learnedSeekLagMs,
                "effectiveCrossfadeMs" to a.effectiveCrossfadeMs,
                "handoffDurationMs" to (now - handoffStartedAtMs).coerceAtLeast(0L),
                "beatPhaseTracking" to a.beatPhaseTracking,
                "initialBeatPhaseErrorMs" to a.initialBeatPhaseErrorMs,
                "maxBeatPhaseErrorMs" to a.maxBeatPhaseErrorMs,
                "phaseClock" to "player-media-position",
                "mainMediaId" to mainPlayer.currentMediaItem?.mediaId,
                "success" to true,
            ),
        )
        onResult(
            TransitionResult(
                pairKey = a.pairKey,
                sessionId = PlaybackSessionClock.sessionId,
                queueVersion = a.queueVersion,
                mode = TransitionMode.RealtimeCrossfade,
                success = true,
                completedReason = reason,
                auxReadyDelayMs = a.auxReadyDelayMs,
                actualOverlapMs = (handoffStartedAtMs - fadeStart).coerceAtLeast(0L),
                // Player 状态只用于运行时保护，不能测出扬声器端的真实静音间隙。
                handoffGapMs = null,
                resumeDriftMs = handoffDriftMs,
                actualResumePositionMs = actualResumeMs,
            ),
        )
    }

    private fun actualResumePositionMs(a: Active): Long {
        // ClippingMediaSource 的 player position 以裁剪后的窗口起点为 0。这里必须无条件
        // 加回 nextStartMs；旧的“auxPosition >= nextStartMs 就当源坐标”启发式会在 B
        // 播过 nextStartMs 后突然少加一次入口偏移，主播放器向前回跳并重复一段旋律。
        rememberAudibleNextPosition(a)
        return maxOf(auxSourcePositionMs(a), a.lastAudibleNextSourceMs ?: a.nextStartMs)
    }

    private fun auxSourcePositionMs(a: Active): Long {
        val relativePositionMs = auxPlayer.currentPosition.coerceAtLeast(0L)
        a.rendered?.let { bridge ->
            // 尾段之后片段与下一首逐样本一致；过渡段内按入点→尾段起点线性近似（变速段）。
            if (relativePositionMs >= bridge.tailStartMs) {
                return (bridge.incomingTailStartSourceMs + (relativePositionMs - bridge.tailStartMs)).roundToLong()
            }
            val progress = ((relativePositionMs - bridge.leadInMs) / (bridge.tailStartMs - bridge.leadInMs))
                .coerceIn(0.0, 1.0)
            return (a.nextStartMs + (bridge.incomingTailStartSourceMs - a.nextStartMs) * progress).roundToLong()
        }
        return (a.nextStartMs + relativePositionMs).coerceAtLeast(a.nextStartMs)
    }

    private fun mainSourcePositionMs(a: Active): Long? {
        if (mainPlayer.currentMediaItemIndex != a.nextIndex ||
            mainPlayer.currentMediaItem?.mediaId != a.nextId
        ) return null
        return a.nextItemClipStartMs + mainPlayer.currentPosition.coerceAtLeast(0L)
    }

    private fun seekMainToSourcePosition(a: Active, sourcePositionMs: Long) {
        // 主队列条目可能已经裁掉头静音，其 0 点对应源音频 clipStart。
        val itemPositionMs = (maxOf(sourcePositionMs, a.lastAudibleNextSourceMs ?: a.nextStartMs) -
            a.nextItemClipStartMs).coerceAtLeast(0L)
        expectedMainSeek = ExpectedSeek(a.nextId, a.nextIndex, itemPositionMs)
        if (mainPlayer.currentMediaItemIndex == a.nextIndex &&
            mainPlayer.currentMediaItem?.mediaId == a.nextId
        ) {
            mainPlayer.seekTo(itemPositionMs)
        } else {
            mainPlayer.seekTo(a.nextIndex, itemPositionMs)
        }
    }

    private fun mainRemainingRealtimeMs(): Long? {
        val durationMs = mainPlayer.duration.takeIf { it > 0L && it != androidx.media3.common.C.TIME_UNSET }
            ?: return null
        val mediaRemainingMs = (durationMs - mainPlayer.currentPosition.coerceAtLeast(0L)).coerceAtLeast(0L)
        val speed = mainPlayer.playbackParameters.speed.coerceAtLeast(0.1f)
        return (mediaRemainingMs / speed).toLong().coerceAtLeast(0L)
    }

    private fun mainAudibleRemainingRealtimeMs(a: Active): Long? =
        mainRemainingRealtimeMs()?.let { (it - a.outgoingTailTrimMs).coerceAtLeast(0L) }

    /**
     * 激活后的 transition 只依赖“当前曲 -> 下一曲”这一对。AI Radio 在尾部 append 队列时
     * 会 bump queueVersion，但只要这对曲目、索引和 URL 没变，就应继续交接，不能突然停掉 B。
     */
    private fun validateActivePair(a: Active, stage: String): Boolean {
        if (!hasExpectedQueuePair(a)) {
            DiagnosticsLogStore.record(
                area = "transition",
                event = "stale_transition_cancel",
                fields = mapOf(
                    "pairKey" to a.pairKey,
                    "planQueueVersion" to a.queueVersion,
                    "currentQueueVersion" to PlaybackSessionClock.currentQueueVersion(),
                    "stage" to stage,
                    "reason" to "queue_pair_changed",
                ),
            )
            cancel("queue-pair-changed-$stage")
            return false
        }
        if (!PlaybackSessionClock.isCurrent(a.queueVersion) && !a.queueVersionChangeLogged) {
            a.queueVersionChangeLogged = true
            val currentQueueVersion = PlaybackSessionClock.currentQueueVersion()
            DiagnosticsLogStore.record(
                area = "transition",
                event = "queue_version_changed_pair_preserved",
                fields = mapOf(
                    "pairKey" to a.pairKey,
                    "planQueueVersion" to a.queueVersion,
                    "currentQueueVersion" to currentQueueVersion,
                    "stage" to stage,
                ),
            )
            a.queueVersion = currentQueueVersion
        } else if (!PlaybackSessionClock.isCurrent(a.queueVersion)) {
            a.queueVersion = PlaybackSessionClock.currentQueueVersion()
        }
        return true
    }

    private fun hasExpectedQueuePair(a: Active): Boolean {
        val currentIndex = mainPlayer.currentMediaItemIndex
        val currentId = mainPlayer.currentMediaItem?.mediaId
        val stillOnCurrent = currentIndex == a.currentIndex &&
            currentId == a.currentId &&
            a.currentSignature.matches(mainPlayer.currentMediaItem?.playbackSignature())
        val alreadyOnNext = currentIndex == a.nextIndex &&
            currentId == a.nextId &&
            a.nextSignature.matches(mainPlayer.currentMediaItem?.playbackSignature())
        if (!stillOnCurrent && !alreadyOnNext) return false
        if (stillOnCurrent && immediateNextIndex(currentIndex) != a.nextIndex) return false
        return matchesExpectedNext(a.nextIndex, a.nextSignature)
    }

    private fun matchesExpectedNext(nextIndex: Int, signature: PlaybackSignature): Boolean {
        if (nextIndex !in 0 until mainPlayer.mediaItemCount) return false
        val liveNext = mainPlayer.getMediaItemAt(nextIndex)
        return signature.matches(liveNext.playbackSignature())
    }

    private fun immediateNextIndex(currentIndex: Int): Int? {
        if (mainPlayer.repeatMode == Player.REPEAT_MODE_ONE) return null
        val nextIndex = mainPlayer.nextMediaItemIndex
        return nextIndex.takeIf {
            it != androidx.media3.common.C.INDEX_UNSET && it != currentIndex
        }
    }

    private fun MediaItem.playbackSignature(): PlaybackSignature? {
        val local = localConfiguration ?: return null
        return PlaybackSignature(
            mediaId = mediaId,
            uri = local.uri.toString().takeIf { it.isNotBlank() } ?: return null,
            cacheKey = local.customCacheKey,
            clipStartMs = clippingConfiguration.startPositionMs,
            clipEndMs = clippingConfiguration.endPositionMs,
        )
    }

    /** 被打断(手动切歌/暂停/seek/错误)时:停 B、恢复音量。A 队列未被改动,无需还原。 */
    fun cancel(reason: String) {
        val a = active ?: return
        rememberAudibleNextPosition(a)
        handler.removeCallbacks(tickRunnable)
        runCatching { mainPlayer.removeListener(mainListener) }
        active = null
        expectedMainSeek = null
        val continuationMs = a.lastAudibleNextSourceMs?.takeIf {
            // 用户明确 seek/切队列的落点必须保留；内部交接失败则不能重放已经混入的头段。
            (reason.startsWith("aux-not-playing") || reason.startsWith("aux-error") ||
                reason.startsWith("early-transition-before-aux-ready") || reason.startsWith("main-ready") ||
                reason.startsWith("main-realign") || reason.startsWith("main-alignment") ||
                reason.startsWith("handoff-drift") || reason.startsWith("main-position-unavailable") ||
                reason.startsWith("main-seek-failed") || reason.startsWith("main-error")) &&
                hasExpectedQueuePair(a)
        }
        // 主播放器已经在播下一首、只差几百毫秒：不再 seek（seek 会再停顿一次起播滞后），直接交叉接回。
        // 主播放器在前（跳过一点可接受）或只落后一点：不再 seek；落后更多则向前 seek，避免重放。
        val continuationOffsetMs = continuationMs?.let { cont -> mainSourcePositionMs(a)?.let { it - cont } }
        val minContinuationOffsetMs = if (a.normalPlayback || (a.rendered == null && !a.takingOver)) {
            0L
        } else {
            -HANDOFF_FORCED_BEHIND_MS
        }
        val mainAlreadyContinuing = continuationMs != null && mainPlayer.isPlaying &&
            mainPlayer.currentMediaItemIndex == a.nextIndex && mainPlayer.currentMediaItem?.mediaId == a.nextId &&
            continuationOffsetMs != null && continuationOffsetMs >= minContinuationOffsetMs
        val mainFrom = if (a.rendered == null && mainAlreadyContinuing) mainPlayer.volume else 0f
        if (continuationMs != null && !mainAlreadyContinuing) {
            runCatching {
                if (a.rendered == null) mainPlayer.volume = 0f
                seekMainToSourcePosition(a, maxOf(continuationMs, mainSourcePositionMs(a) ?: 0L))
                if (mainPlayer.playbackState == Player.STATE_IDLE || mainPlayer.playbackState == Player.STATE_ENDED) {
                    mainPlayer.prepare()
                }
            }
            expectedMainSeek = null
        }
        protectedNextMediaId = null
        if (continuationMs != null && auxPlayer.isPlaying && auxPlayer.volume > 0f) {
            // B 正在出声：主播放器接着同一位置淡入、B 同步淡出，不留音量空洞。
            // 两边错位较大时交叉要短，否则同一段内容错开叠在一起很明显。
            val offsetMs = if (mainAlreadyContinuing) kotlin.math.abs(continuationOffsetMs ?: 0L) else 0L
            val fadeMs = if (offsetMs > HANDOFF_ACCEPTABLE_DRIFT_MS) SHORT_CONTINUATION_FADE_MS else CONTINUATION_FADE_IN_MS
            crossfadeAuxIntoMain(a, fadeMs, mainFrom)
        } else {
            val restoredVolume = if (a.rendered == null && continuationMs != null) mainFrom else a.baseVolume
            restorePlayers(a, restoredVolume)
            runCatching { auxPlayer.stop() }
            runCatching { auxPlayer.clearMediaItems() }
            if (continuationMs != null && mainFrom < a.baseVolume) fadeInMainAfterContinuation(a.baseVolume, mainFrom)
        }
        DiagnosticsLogStore.record(
            area = "automix",
            event = "realtime_crossfade_cancel",
            fields = mapOf(
                "nextId" to a.nextId,
                "pairKey" to a.pairKey,
                "queueVersion" to a.queueVersion,
                "reason" to reason,
                "progress" to "%.2f".format(a.lastFadeProgress),
                "preservedNextSourcePositionMs" to continuationMs,
                "mainAlreadyContinuing" to mainAlreadyContinuing,
            ) + auxDiagnostics(),
        )
        onResult(
            TransitionResult(
                pairKey = a.pairKey,
                sessionId = PlaybackSessionClock.sessionId,
                queueVersion = a.queueVersion,
                mode = TransitionMode.RealtimeCrossfade,
                success = false,
                failureReason = reason,
                auxReadyDelayMs = a.auxReadyDelayMs,
            ),
        )
    }

    private fun restorePlayers(a: Active, mainVolume: Float = a.baseVolume) {
        mainFx.reset()
        auxFx.reset()
        mainPlayer.volume = mainVolume
        auxPlayer.volume = 0f
        runCatching { mainPlayer.setPlaybackParameters(a.basePlaybackParameters) }
        runCatching { auxPlayer.setPlaybackParameters(PlaybackParameters(1f)) }
        runCatching { auxGain.setLinear(1f) }
    }

    fun release() {
        cancel("release")
        if (auxiliary.isInitialized()) runCatching { auxPlayer.release() }
    }

    companion object {
        @Volatile
        private var protectedNextMediaId: String? = null

        /** Service 是唯一交接者，ViewModel 的自动恢复和预热不能同时重建下一首。 */
        val ownsTransition: Boolean get() = protectedNextMediaId != null

        /** 只看实时双播放器交接（不含拼接提交）。 */
        fun protectsRealtimeTransition(mediaId: String): Boolean = protectedNextMediaId == mediaId

        fun protectsMediaItem(mediaId: String): Boolean =
            protectedNextMediaId == mediaId || app.pipo.nativeapp.playback.splice.SpliceRuntime.protects(mediaId)

        private const val TICK_MS = 33L
        private const val START_TICK_MS = 8L
        private const val START_SCHEDULING_LEAD_MS = 100L
        private const val INTERNAL_SEEK_TOLERANCE_MS = 2L
        // B 在交接点之后保留的素材：要容得下“起播冻结 + 稳定 + 微调 + 淡变”，否则 B 会在主播放器静音时播完。
        private const val AUX_TAIL_PAD_MS = 12_000L
        private const val AUX_READY_TIMEOUT_MS = 10_000L
        // 蓝牙等输出设备起播时位置上报会冻结几百毫秒，给足起播确认时间。
        private const val AUX_START_TIMEOUT_MS = 2_000L
        private const val AUX_PROGRESS_STALL_MS = 300L
        private const val MIN_AUX_BUFFER_MS = 4_000L
        private const val AUX_FADE_STALL_TOLERANCE_MS = 2_500L
        // 交接对齐阶段 B 停住这么久就直接让主播放器出声（主播放器此时已在正常播 B）。
        private const val AUX_HANDOFF_SWITCH_STALL_MS = 350L
        // 起播后 A 可以在 B 持续出声时 seek，此处仅预留调度余量。
        private const val REALTIME_HANDOFF_RESERVE_MS = 3L * TICK_MS
        private const val REALTIME_RECOVERY_FADE_MS = 300L
        private const val CONTINUATION_FADE_IN_MS = 450f
        private const val CONTINUATION_WAIT_MS = 2_000L
        private const val RAMP_TICK_MS = 16L
        private const val MIN_OUTGOING_BUFFER_MS = 3_500L
        private const val MIN_EFFECTIVE_CROSSFADE_MS = 1_500L
        private const val DEFAULT_HANDOFF_T = 0.90f
        /** 音色保护：人声可闻时高通最多掐到这里（只去低音）；权重过渡时长。 */
        private const val VOCAL_SAFE_HIGHPASS_HZ = 100f
        private const val VOCAL_GUARD_RAMP_MS = 250f
        private const val DEFAULT_BEAT_MS = 500.0
        private const val RENDERED_MEDIA_ID_PREFIX = "automix-render:"
        private const val RENDER_HANDOFF_IN_MS = 150f
        private const val RENDER_ALIGN_TOLERANCE_MS = 10L
        private const val MAX_RENDER_ALIGN_ATTEMPTS = 3
        private const val RENDER_MIN_HANDOFF_ROOM_MS = 400L
        private const val RENDER_TAIL_HANDOFF_DELAY_MS = 150L
        // 实测 seek→出声滞后约 40ms；起始提前量按此设定，之后按偏差自适应。
        private const val HANDOFF_SEEK_LEAD_MS = 40L
        private const val MAX_HANDOFF_LEAD_MS = 800L
        // 校准用尽后偏差仍在此范围内就照常 180ms 交接（轻微重影好过音量空洞）。
        private const val HANDOFF_ACCEPTABLE_DRIFT_MS = 60L
        // 刚出声后等位置上报稳定再测偏差；偏差小就静音微调速度追平，大才重新 seek。
        private const val HANDOFF_SETTLE_MS = 300L
        private const val HANDOFF_RESEEK_DRIFT_MS = 200L
        /** 重新落点除“滞后 + 稳定 + 淡变”外再留的余量。 */
        private const val RESEEK_ROOM_MARGIN_MS = 400L
        /** 收尾窗口：主播放器最多落后 100ms（再多听得出重放）、最多领先 400ms（跳过一点）。 */
        private const val HANDOFF_FORCED_BEHIND_MS = 100L
        private const val HANDOFF_FORCED_AHEAD_MS = 400L
        /** B 停下后主播放器追到冻结点的容差，以及最多等它追多远。 */
        private const val STALL_CATCH_UP_TOLERANCE_MS = 30L
        private const val MAX_STALL_CATCH_UP_MS = 1_500L
        /** 落后超过“seek 滞后 + 这么多”就不静音追赶，改为向前 seek 续接。 */
        private const val STALL_CATCH_UP_SEEK_MARGIN_MS = 200L
        /** 追冻结点的超时余量（主播放器自己也卡住时放弃）。 */
        private const val STALL_CATCH_UP_GRACE_MS = 300L
        /** 续接时两边错位较大，交叉缩短到这么长。 */
        private const val SHORT_CONTINUATION_FADE_MS = 120f
        private const val KEY_SEEK_LAG_MS = "handoff-seek-lag-ms"
        private const val HANDOFF_STABLE_SAMPLES = 3
        // 实时模式下 B 一直在正常出声，主播放器静音追平可以慢慢来；渲染模式受尾段长度限制。
        private const val HANDOFF_ALIGN_BUDGET_MS = 9_000L
        private const val HANDOFF_NUDGE_HORIZON_MS = 700.0
        private const val MAX_HANDOFF_NUDGE = 0.08
        // 位置比起播点多走这么多才算真正出声。
        private const val START_ADVANCE_MIN_MS = 60L
        private const val MAIN_START_FREEZE_MAX_MS = 2_500L
        private const val RENDER_RESEEK_DRIFT_MS = 150L
        // 速度改变会让音频处理链排空一次：变化够大才下发，避免每帧都改。
        private const val MIN_NUDGE_SPEED_STEP = 0.004f
        private const val HANDOFF_MIN_AUX_REMAINING_MS = 900.0
        private const val HANDOFF_ALIGNMENT_TOLERANCE_MS = 10L
        private const val MAX_HANDOFF_ALIGNMENT_ATTEMPTS = 2
        private const val HANDOFF_READY_SOFT_TIMEOUT_MS = 900L
        private const val HANDOFF_READY_HARD_TIMEOUT_MS = 3_500L
        private const val HANDOFF_FADE_MS = 180L
        /** 交权后 B 升到满音量的时长范围：按淡变剩余时间，最短不硬跳，最长别拖到对齐结束之后。 */
        private const val HANDOFF_AUX_RAMP_MIN_MS = 200L
        private const val HANDOFF_AUX_RAMP_MAX_MS = 1_500L
        private const val MAX_INITIAL_PHASE_ERROR_MS = 65.0
        private const val MAX_TRACKING_PHASE_ERROR_MS = 110.0
        private const val PHASE_DEADBAND_MS = 8.0
        private const val PHASE_CORRECTION_INTERVAL_MS = 100L
        private const val PHASE_CORRECTION_HORIZON_MS = 2_500.0
        private const val MAX_PHASE_CORRECTION = 0.0125
    }
}
