package app.pipo.nativeapp.playback

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.AudioFeatures
import app.pipo.nativeapp.data.AudioAnalysisIds
import app.pipo.nativeapp.data.AudioFeaturesStore
import app.pipo.nativeapp.data.LyricVocalMap
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.RenderedTransition
import app.pipo.nativeapp.data.TrackStructure
import app.pipo.nativeapp.data.TrackStructureStore
import app.pipo.nativeapp.data.dj.DjLyricRepeats
import app.pipo.nativeapp.data.dj.DjMode
import app.pipo.nativeapp.data.dj.station.DjBoundaryPlan
import app.pipo.nativeapp.data.dj.station.DjStation
import app.pipo.nativeapp.playback.orchestrator.CommittedQueuePlan
import app.pipo.nativeapp.playback.orchestrator.CommittedQueuePlanStore
import app.pipo.nativeapp.playback.orchestrator.MixMode
import app.pipo.nativeapp.playback.orchestrator.TransitionMode
import app.pipo.nativeapp.playback.orchestrator.TransitionResult
import app.pipo.nativeapp.playback.orchestrator.TransitionRisk
import app.pipo.nativeapp.playback.splice.SpliceCoordinator
import app.pipo.nativeapp.playback.splice.SpliceItems
import app.pipo.nativeapp.playback.transition.StyleEngine
import app.pipo.nativeapp.data.dj.station.DjSeamMoves
import app.pipo.nativeapp.data.dj.station.DjSeamOutcome
import app.pipo.nativeapp.playback.transition.StyleFeedbackStore
import app.pipo.nativeapp.playback.transition.TrackEnergy
import app.pipo.nativeapp.playback.transition.TransitionMetrics
import app.pipo.nativeapp.playback.transition.TransitionPlanner
import app.pipo.nativeapp.playback.transition.TransitionRenderer
import app.pipo.nativeapp.playback.transition.TransitionStyle
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Service-side smart AutoMix controller.
 *
 * The MediaSession player remains the playback authority. Normal single-player transitions
 * prepare an original-source overlap and let the queue advance naturally into it.
 */
@UnstableApi
internal class SmartAutoMixer(
    private val mainPlayer: ExoPlayer,
    private val featuresStore: AudioFeaturesStore,
    private val structureStore: TrackStructureStore,
    private val styles: List<TransitionStyle>,
    private val styleFeedback: StyleFeedbackStore?,
    private val renderer: TransitionRenderer? = null,
    private val crossfadeController: CrossfadeController? = null,
    /** 普通智能接歌、DJ 和 Mixtape 共用的单播放器拼接。 */
    private val spliceCoordinator: SpliceCoordinator? = null,
    /** 规划缺歌词时间轴时调用：取到后写入 [structureStore]，下一次 tick 自动重新规划。 */
    private val lyricsLoader: ((NativeTrack) -> Unit)? = null,
) {
    init {
        // 拼接渲染好就提交：实时过渡只要还没让 B 出声（armed / 辅播放器准备中）就让位，B 已出声才拦住。
        spliceCoordinator?.canCommit = {
            crossfadeController?.isAudible != true && (DjMode.isActive() ||
                normalSplicePlaybackEnabled() && mainPlayer.playbackParameters == PlaybackParameters.DEFAULT &&
                mainPlayer.playWhenReady)
        }
        spliceCoordinator?.onCommitting = { pairKey -> yieldToSplice(pairKey) }
        spliceCoordinator?.onBeatmatchRejected = { pairKey, styleId -> rejectDjStyle(pairKey, styleId) }
        spliceCoordinator?.onSeamOutcome = { pairKey, styleId, outcome, listenedMs -> recordSeamOutcome(pairKey, styleId, outcome, listenedMs) }
    }

    /** DJ 对拍自检拒绝过的（歌对 → 风格）：这对歌不再规划这些对拍风格，改用不对拍的 DJ 切法。 */
    private val rejectedDjStyles = HashMap<String, MutableSet<String>>()

    /**
     * Mixtape 接缝级反馈：电台会话里一个接缝播出之后用户很快切走 / 听下去，按歌对与手法记进 [PipoGraph.djSeamFeedback]，
     * 下次选歌、排歌和接缝评审当口味证据（2026-10-28：之前电台里什么都不记，“用户会不会喜欢”无从迭代）。
     */
    private fun recordSeamOutcome(pairKey: String, styleId: String, outcome: String, listenedMs: Long) {
        val stationId = DjMode.current()?.stationId ?: return
        runCatching {
            val station = app.pipo.nativeapp.data.PipoGraph.djStations.byId(stationId)
            val boundary = station?.boundary(pairKey)
            val fromId = pairKey.substringBefore("->")
            val toId = pairKey.substringAfter("->", "")
            app.pipo.nativeapp.data.PipoGraph.djSeamFeedback.record(
                DjSeamOutcome(
                    stationId = stationId,
                    pairKey = pairKey,
                    fromTitle = station?.tracks?.firstOrNull { it.id == fromId }?.title.orEmpty(),
                    toTitle = station?.tracks?.firstOrNull { it.id == toId }?.title.orEmpty(),
                    styleId = styleId,
                    move = DjSeamMoves.of(boundary?.reasons.orEmpty()),
                    outcome = outcome,
                    listenedMs = listenedMs,
                    atMs = System.currentTimeMillis(),
                    wow = boundary?.wow,
                ),
            )
        }
    }

    private fun rejectDjStyle(pairKey: String, styleId: String) {
        if (rejectedDjStyles.size >= MAX_REJECTED_PAIRS) rejectedDjStyles.clear()
        rejectedDjStyles.getOrPut(pairKey) { mutableSetOf() }.add(styleId)
        // 规划输入没变但候选风格变了：作废缓存，下一个 tick 重新规划。
        cachedPlanInputs = null
        cachedPlan = null
        DiagnosticsLogStore.record(
            area = "dj",
            event = "dj_style_rejected",
            fields = mapOf("pairKey" to pairKey, "style" to styleId, "reason" to "beat-phase"),
        )
    }

    private val handler = Handler(Looper.getMainLooper())
    /** 没有结构分析时的默认接法：等功率 + 低频交换。 */
    private val defaultStyle: TransitionStyle? = styles.firstOrNull { it.id == DEFAULT_STYLE_ID }
        ?: styles.firstOrNull { it.supports(StyleEngine.Realtime) }
    private val realtimeStyles = styles.filter { it.supports(StyleEngine.Realtime) }
    private val recentStyleIds = ArrayDeque<String>()
    private var startedStyle: StartedStyle? = null
    private var pendingFeedback: StyleOutcome? = null
    private var failedPairKey: String? = null
    private var failedAttempts = 0
    /** 渲染桥接片段的请求/结果，按“歌对 + 规划方案”签名去重。 */
    private val renderSlots = LinkedHashMap<String, RenderSlot>()
    private var tickPosted = false
    private var armed: ArmedMix? = null
    private var active: ActiveMix? = null
    private var lastCompletedKey: String? = null
    private var lastCompletedQueueVersion: Long = 0L
    private var lastCompletedAtMs: Long = 0L
    private var lastArmDiagAtMs: Long = 0L
    private var cachedPlanInputs: PlanInputs? = null
    private var cachedPlan: AutoMixPlan? = null
    private var cachedNormalSpliceOffer: SpliceCoordinator.Offer? = null
    /** 当前歌对的结构化渲染失败后，按更新到的人声资料准备原速短淡变。 */
    /** 最近一次 smartMixWindow 没给出智能方案的原因（DJ 复盘用）。 */
    private var smartFallbackReason: String? = null
    private var lastDjBoundarySignature: String? = null
    private var entryTrackedItemKey: String? = null
    private var currentEntrySourceMs: Long? = null

    private val tickRunnable = object : Runnable {
        override fun run() {
            tickPosted = false
            runCatching { tick() }
                .onFailure {
                    DiagnosticsLogStore.record(
                        area = "automix",
                        event = "tick_failed",
                        fields = mapOf(
                            "errorType" to it::class.java.simpleName,
                            "message" to it.message,
                        ),
                    )
                    cancel("tick-error", keepMainVolume = true)
                }
            if (shouldKeepTicking()) scheduleTick()
        }
    }

    fun onMainPlayerEvent() {
        updateMixtapeAdvanceGate()
        if (DjMode.isActive()) {
            stopNormalTransition()
        } else {
            stopDjTransition()
            if (!normalRealtimeCrossfadeEnabled()) stopNormalTransition()
        }
        val running = active
        if (running != null) {
            if (!mainPlayer.playWhenReady) {
                cancel("main-not-playing", keepMainVolume = true)
            } else if (mainPlayer.playbackState == Player.STATE_IDLE) {
                cancel("main-not-playing", keepMainVolume = true)
            } else {
                updateActiveMix(running)
            }
            if (shouldKeepTicking()) scheduleTick(soon = true)
            return
        }
        if (shouldKeepTicking()) scheduleTick(soon = true)
        if (!mainPlayer.playWhenReady || mainPlayer.playbackState == Player.STATE_IDLE) {
            armed?.let { cancel("main-not-playing", keepMainVolume = !it.plan.normalPlayback) }
        }
    }

    fun onMainPlayerError() {
        cancel("main-error", keepMainVolume = true)
    }

    fun onBackwardSeek() {
        if (DjMode.isActive()) return
        if (armed?.plan?.normalPlayback == true) armed = null
        if (SeamlessRuntimeFlags.current.singlePlayerSpliceEnabled) entryTrackedItemKey = null
        cachedPlanInputs = null
        cachedPlan = null
        if (shouldKeepTicking()) scheduleTick(soon = true)
    }

    fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        settleStyleFeedback(mediaItem, reason)
        if (!DjMode.isActive()) {
            stopDjTransition()
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && spliceCoordinator?.isSpliceItem(mediaItem) != true) {
                cachedPlanInputs?.takeIf {
                    it.nextIndex == mainPlayer.currentMediaItemIndex && it.nextItem.mediaId == mediaItem?.mediaId
                }?.let {
                    DiagnosticsLogStore.record(
                        area = "automix",
                        event = "normal_transition_native_advance",
                        fields = mapOf("pairKey" to "${it.currentItem.mediaId}->${it.nextItem.mediaId}"),
                    )
                }
            }
            cachedPlanInputs = null
            cachedPlan = null
            entryTrackedItemKey = null
            armed = null
            failedPairKey = null
            failedAttempts = 0
            return
        }
        val running = active
        if (running != null) {
            if (mediaItem?.mediaId == running.plan.nextId) {
                updateActiveMix(running)
                return
            }
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                cancel("manual-transition", keepMainVolume = true)
            }
            return
        }
        val waiting = armed
        if (waiting != null && reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
            cancel("manual-transition", keepMainVolume = true)
        }
    }

    fun release() {
        handler.removeCallbacks(tickRunnable)
        tickPosted = false
        cachedPlanInputs = null
        cachedPlan = null
        cachedNormalSpliceOffer = null
        cancel("release", keepMainVolume = false)
    }

    private fun shouldKeepTicking(): Boolean {
        return armed != null ||
            active != null ||
            (mainPlayer.playWhenReady && mainPlayer.mediaItemCount > 1)
    }

    private fun scheduleTick(soon: Boolean = false) {
        if (tickPosted && !soon) return
        if (tickPosted) handler.removeCallbacks(tickRunnable)
        tickPosted = true
        handler.postDelayed(tickRunnable, if (soon) TICK_MS else nextTickDelayMs())
    }

    private fun nextTickDelayMs(): Long {
        if (armed != null || active != null) return TICK_MS
        val plan = cachedPlan ?: return IDLE_TICK_MS
        val remaining = remainingMs() ?: return IDLE_TICK_MS
        val untilPrepareMs = remaining - plan.armRemainingMs
        val speed = mainPlayer.playbackParameters.speed.coerceAtLeast(0.1f)
        // 到准备窗口前恢复原有精度；远离曲尾时无需每 80ms 轮询同一对歌曲。
        return if (untilPrepareMs <= IDLE_TICK_MS * speed) TICK_MS else IDLE_TICK_MS
    }

    private fun tick() {
        if (!DjMode.isActive()) {
            stopDjTransition()
            if (SeamlessRuntimeFlags.current.singlePlayerSpliceEnabled) {
                stopNormalTransition()
                tickNormalSplice()
                updateMixtapeAdvanceGate()
                return
            }
            if (!normalRealtimeCrossfadeEnabled()) {
                cachedPlanInputs = null
                cachedPlan = null
                stopNormalTransition()
            }
        } else {
            stopNormalTransition()
        }
        spliceCoordinator?.onTick()
        updateMixtapeAdvanceGate()
        if (DjMode.current()?.stationId != null) {
            // 电台只执行已经验证的拼接，不允许通用 AutoMix 接管。
            if (active != null || armed != null || realtimeCrossfadeOwnsTransition()) {
                crossfadeController?.cancel("mixtape")
                cancel("mixtape", keepMainVolume = true)
            }
            buildPlan()
            return
        }
        // CrossfadeController 从 start() 成功到结果回调期间独占这一对歌曲的交接。
        // 若此时重新 arm，同一对歌曲会在曲尾再次落入 main-only seek：aux 已经播出的
        // 下一曲开头会被 main 从 0 点重播，正是“接上后又重复一段”的来源。
        if (realtimeCrossfadeOwnsTransition()) return
        active?.let {
            updateActiveMix(it)
            return
        }
        armed?.let {
            updateArmedMix(it)
            return
        }
        maybeArmNextMix()
    }

    private fun tickNormalSplice() {
        val coordinator = spliceCoordinator ?: return
        if (!normalSplicePlaybackEnabled()) {
            cachedPlanInputs = null
            cachedPlan = null
            cachedNormalSpliceOffer = null
            coordinator.clearNormalOffer()
        } else if (mainPlayer.playWhenReady && mainPlayer.playbackState != Player.STATE_IDLE) {
            buildPlan()
            val offer = cachedNormalSpliceOffer
            if (offer == null) coordinator.clearNormalOffer() else coordinator.offer(offer)
        }
        coordinator.onTick()
    }

    private fun stopDjTransition() {
        val controller = crossfadeController
        if (controller?.isRunning == true && !controller.isNormalPlayback) controller.cancel("dj-disabled")
        if (active != null || armed?.plan?.normalPlayback == false) cancel("dj-disabled", keepMainVolume = true)
    }

    private fun stopNormalTransition() {
        if (armed?.plan?.normalPlayback == true) armed = null
        crossfadeController?.takeIf { it.isNormalPlayback }?.cancel("normal-disabled")
    }

    private fun normalRealtimeCrossfadeEnabled(): Boolean =
        PipoGraph.repository.settings.value.smartSeamlessPlayback &&
            !SeamlessRuntimeFlags.current.singlePlayerSpliceEnabled &&
            REALTIME_CROSSFADE_ENABLED && SeamlessRuntimeFlags.current.realtimeCrossfadeV2Enabled

    private fun normalSplicePlaybackEnabled(): Boolean =
        SeamlessRuntimeFlags.current.singlePlayerSpliceEnabled && PipoGraph.repository.settings.value.smartSeamlessPlayback

    private fun updateMixtapeAdvanceGate() {
        val pauseAtEnd = isMixtapeWaitingForSplice()
        if (mainPlayer.pauseAtEndOfMediaItems != pauseAtEnd) mainPlayer.setPauseAtEndOfMediaItems(pauseAtEnd)
    }

    fun isMixtapeWaitingForSplice(): Boolean =
        DjMode.current()?.stationId?.let { stationId ->
            PipoGraph.djStations.byId(stationId)?.chatWorkbench != true &&
                spliceCoordinator?.hasCommittedMixtapeNext(stationId) != true
        } == true

    fun canResumeAtCurrentPosition(): Boolean {
        if (!isMixtapeWaitingForSplice() || mainPlayer.nextMediaItemIndex == C.INDEX_UNSET) return true
        val duration = mainPlayer.duration
        return duration <= 0L || duration == C.TIME_UNSET || mainPlayer.currentPosition < duration
    }

    private fun maybeArmNextMix() {
        // 这里保留第二道门禁，避免未来新增的非 tick 调用绕过 transition owner。
        if (realtimeCrossfadeOwnsTransition() || (!DjMode.isActive() && !normalRealtimeCrossfadeEnabled())) return
        if (!mainPlayer.playWhenReady || mainPlayer.playbackState == Player.STATE_IDLE) return
        val plan = buildPlan()
        val remainingMs = remainingMs()
        // 诊断：限频记录 arming 视角，定位"为什么从不 arm"（buildPlan 空 / 时长未知 / 一直太早）。
        maybeLogArmDiag(plan, remainingMs)
        if (plan == null) return
        if (plan.normalPlayback && failedPairKey == plan.key && failedAttempts > 0) return
        // 已提交单播放器拼接：这一对由主播放器自己 gapless 接上，实时过渡不再 arm。
        if (spliceCoordinator?.isCommittedFor(plan.key) == true) return
        if (remainingMs == null) return
        if (remainingMs > plan.armRemainingMs) return
        if (remainingMs < MIN_REMAINING_TO_ARM_MS) return
        if (plan.queueVersion == lastCompletedQueueVersion &&
            plan.key == lastCompletedKey &&
            SystemClock.elapsedRealtime() - lastCompletedAtMs < COMPLETED_PAIR_COOLDOWN_MS
        ) return

        val waiting = ArmedMix(plan = plan)
        armed = waiting
        logMixEvent(
            "armed",
            plan,
            mapOf(
                "mixMs" to plan.mixMs,
                "reason" to plan.reason,
                "remainingMs" to remainingMs,
                "armRemainingMs" to plan.armRemainingMs,
                "transitionMode" to plan.targetTransitionMode.name,
                "transitionModeSource" to plan.transitionModeSource,
                "realtimeCrossfadeEligible" to plan.realtimeCrossfadeEligible,
                "realtimeCrossfadeMs" to plan.realtimeCrossfadeMs,
                "outgoingTailTrimMs" to plan.outgoingTailTrimMs,
                "nextStartPositionMs" to plan.nextStartPositionMs,
                "nextTempoScale" to "%.4f".format(plan.nextTempoScale),
            ),
        )
    }

    /**
     * 准备窗口内每 2s、平稳播放期间每 30s 记录 arming 视角。
     * hasPlan=false → buildPlan 被某条件挡(缺特征/同专辑 gapless/曲太短)；
     * durationKnown=false → player 不知道时长(流没报 duration)，remainingMs 永远算不出；
     * remainingMs 一直 > armThresholdMs → 时长异常(位置/时长错)，永远进不了 arming 窗口。
     * 完全没有 arm_diag → tick 循环根本没在跑。
     */
    private fun maybeLogArmDiag(plan: AutoMixPlan?, remainingMs: Long?) {
        val now = SystemClock.elapsedRealtime()
        val nearPrepare = plan != null && remainingMs != null &&
            remainingMs <= plan.armRemainingMs + IDLE_TICK_MS
        val intervalMs = if (nearPrepare) ARM_DIAG_INTERVAL_MS else IDLE_ARM_DIAG_INTERVAL_MS
        if (now - lastArmDiagAtMs < intervalMs) return
        lastArmDiagAtMs = now
        val durationMs = mainPlayer.duration
        DiagnosticsLogStore.record(
            area = "automix",
            event = "arm_diag",
            fields = mapOf(
                "hasPlan" to (plan != null),
                "remainingMs" to remainingMs,
                "durationMs" to durationMs,
                "durationKnown" to (durationMs > 0 && durationMs != C.TIME_UNSET),
                "positionMs" to mainPlayer.currentPosition.coerceAtLeast(0L),
                "mediaItemCount" to mainPlayer.mediaItemCount,
                "currentIndex" to mainPlayer.currentMediaItemIndex,
                "playWhenReady" to mainPlayer.playWhenReady,
                "state" to playbackStateName(mainPlayer.playbackState),
                "mixMs" to plan?.mixMs,
                "armThresholdMs" to plan?.armRemainingMs,
                "planPolicy" to plan?.policy,
            ),
        )
    }

    private fun updateArmedMix(waiting: ArmedMix) {
        var plan = waiting.plan
        if (realtimeCrossfadeOwnsTransition()) {
            armed = null
            logMixEvent(
                "competing_transition_suppressed",
                plan,
                mapOf(
                    "activeOwner" to "realtime-crossfade",
                    "suppressedMode" to MAIN_ONLY_TRANSITION_MODE,
                    "stage" to "armed",
                ),
            )
            return
        }
        if (!PlaybackSessionClock.isCurrent(plan.queueVersion)) {
            if (isPlanQueuePairLive(plan)) {
                val liveQueueVersion = PlaybackSessionClock.currentQueueVersion()
                DiagnosticsLogStore.record(
                    area = "transition",
                    event = "queue_version_changed_pair_preserved",
                    fields = mapOf(
                        "pairKey" to plan.key,
                        "planQueueVersion" to plan.queueVersion,
                        "currentQueueVersion" to liveQueueVersion,
                        "stage" to "armed",
                    ),
                )
                plan = plan.copy(queueVersion = liveQueueVersion)
                waiting.plan = plan
            } else {
                DiagnosticsLogStore.record(
                    area = "transition",
                    event = "stale_transition_cancel",
                    fields = mapOf(
                        "pairKey" to plan.key,
                        "planQueueVersion" to plan.queueVersion,
                        "currentQueueVersion" to PlaybackSessionClock.currentQueueVersion(),
                        "stage" to "armed",
                    ),
                )
                cancel("stale-transition-plan", keepMainVolume = true)
                return
            }
        }
        val currentId = mainPlayer.currentMediaItem?.mediaId
        if (currentId != plan.currentId) {
            cancel("armed-current-changed", keepMainVolume = true)
            return
        }
        if (!isPlanQueuePairLive(plan)) {
            // Assistant set/add、AI 队列重排或下一首 URL 重签都可能不经过同一套
            // queueVersion；直接核验 live timeline，避免拿旧 nextMediaItem 启动 B。
            cancel("armed-next-changed", keepMainVolume = true)
            return
        }
        if (mainPlayer.playbackState != Player.STATE_READY) return

        val remainingMs = remainingMs() ?: run {
            cancel("armed-no-duration", keepMainVolume = true)
            return
        }
        if (remainingMs < MIN_REMAINING_TO_START_MS) {
            cancel("mix-too-late", keepMainVolume = true)
            return
        }

        // 距重叠起点还有多久：默认接法在末声前 crossfade 处开始；规划器可选更早的乐句出点
        // （剪掉冗长尾奏）。可听剩余 = 实际剩余 − 未裁掉的尾静音。
        val speed = mainPlayer.playbackParameters.speed.coerceAtLeast(0.1f)
        val remainingRealtimeMs = (remainingMs / speed).toLong()
        val audibleRealtimeMs = (remainingRealtimeMs - plan.outgoingTailTrimMs).coerceAtLeast(0L)
        val untilOverlapMs = remainingRealtimeMs - (plan.overlapLeadMs / speed).toLong()
        if (plan.realtimeCrossfadeEligible && untilOverlapMs <= REALTIME_CROSSFADE_PREPARE_HEADROOM_MS) {
            if (startRealtimeCrossfade(waiting, audibleRealtimeMs)) {
                return
            }
        }

        // 只有真重叠起不来、且上一首有明显尾静音时才走单播放器去静音；否则交给自然 gapless。
        if (plan.normalPlayback || plan.mixMs <= 0L) return
        if (remainingMs - plan.outgoingTailTrimMs > plan.mixMs) return
        startMainOnlyNext(waiting, remainingMs)
    }

    /**
     * 用实时双 player crossfade 接歌(真·叠加,等功率)。启动后把控制权交给 CrossfadeController:它自己监听主
     * player 的接管/打断,SmartAutoMixer 不再干预本对(armed=null + 进 cooldown)。
     * @return true 表示已交给实时 crossfade。
     */
    private fun startRealtimeCrossfade(waiting: ArmedMix, remainingMs: Long): Boolean {
        var plan = waiting.plan
        if (plan.normalPlayback) {
            if (DjMode.isActive() || !normalRealtimeCrossfadeEnabled() || !unitPlaybackSpeed()) return false
        } else if (!DjMode.isActive()) {
            return false
        }
        if (plan.targetTransitionMode != TransitionMode.RealtimeCrossfade) return false
        if (!REALTIME_CROSSFADE_ENABLED || !SeamlessRuntimeFlags.current.realtimeCrossfadeV2Enabled) return false
        val style = plan.style ?: return false
        val maxAttempts = if (plan.normalPlayback) 1 else MAX_REALTIME_ATTEMPTS_PER_PAIR
        if (failedPairKey == plan.key && failedAttempts >= maxAttempts) return false
        val controller = crossfadeController ?: return false
        if (controller.isRunning) return false
        if (!PlaybackSessionClock.isCurrent(plan.queueVersion)) {
            if (!isPlanQueuePairLive(plan)) {
                cancel("stale-transition-plan", keepMainVolume = true)
                return false
            }
            plan = plan.copy(queueVersion = PlaybackSessionClock.currentQueueVersion())
            waiting.plan = plan
        }
        if (remainingMs < MIN_REALTIME_CROSSFADE_MS) return false
        // 主控必须正播在当前曲,否则接续点/位置对不上。
        if (mainPlayer.currentMediaItem?.mediaId != plan.currentId) return false
        if (!isPlanQueuePairLive(plan)) return false
        if (!mainPlayer.playWhenReady || mainPlayer.playbackState != Player.STATE_READY) return false
        // 普通播放辅、主都用原增益；DJ 在接缝开始时固定下一首的响度增益。
        val nextGain = if (plan.normalPlayback) 1f else
            PlaybackLoudness.gainFor(plan.nextMediaItem, featuresStore.get(plan.nextId)?.rmsDb).linear
        val started = controller.start(
            nextMediaItem = plan.nextMediaItem,
            nextIndex = plan.nextIndex,
            nextStartMs = plan.nextStartPositionMs,
            crossfadeMs = minOf(remainingMs, plan.realtimeCrossfadeMs),
            nextGainLinear = nextGain,
            queueVersion = plan.queueVersion,
            pairKey = plan.key,
            beatAlignment = plan.beatAlignment,
            outgoingTailTrimMs = plan.outgoingTailTrimMs,
            style = style,
            handoffT = plan.handoffT,
            outgoingStartSourceMs = plan.outgoingStartSourceMs,
            outgoingBeatMs = plan.outgoingBeatMs,
            rendered = plan.rendered,
            outgoingVocalUntilT = plan.outgoingVocalUntilT,
            incomingVocalFromT = plan.incomingVocalFromT,
            normalPlayback = plan.normalPlayback,
        )
        if (!started) return false
        if (!plan.normalPlayback) startedStyle = StartedStyle(plan.key, style.id, plan.nextId)
        armed = null
        logMixEvent(
            "realtime_crossfade_started",
            plan,
            mapOf(
                "transitionOwner" to "realtime-crossfade",
                "remainingMs" to remainingMs,
                "nextStartPositionMs" to plan.nextStartPositionMs,
                "beatmatchSpeed" to "%.4f".format(plan.nextTempoScale),
                "nextGain" to (nextGain?.let { "%.3f".format(it) } ?: "live"),
            ),
        )
        return true
    }

    fun onRealtimeCrossfadeResult(result: TransitionResult) {
        if (!result.success && result.failureReason == SPLICE_YIELD_REASON) {
            // 让位给已提交的拼接：不是接法失败，不计指标也不计重试。
            startedStyle = null
            return
        }
        TransitionMetrics.record(result)
        val started = startedStyle?.takeIf { it.pairKey == result.pairKey }
        startedStyle = null
        if (!result.success) {
            val reason = result.failureReason.orEmpty()
            if (USER_DRIVEN_CANCEL_PREFIXES.any(reason::startsWith)) {
                // 用户拖进度/暂停/切歌/改队列不是接法失败；清零后下一次照常智能过渡。
                if (failedPairKey == result.pairKey) failedAttempts = 0
                return
            }
            // 同一对歌最多重试一次（B 已缓存后通常能成）；再失败就交给自然衔接，避免反复起停。
            failedAttempts = if (failedPairKey == result.pairKey) failedAttempts + 1 else 1
            failedPairKey = result.pairKey
            if (armed?.plan?.let { it.normalPlayback && it.key == result.pairKey } == true) armed = null
            return
        }
        if (started != null) {
            recentStyleIds.remove(started.styleId)
            recentStyleIds.addLast(started.styleId)
            while (recentStyleIds.size > RECENT_STYLE_MEMORY) recentStyleIds.removeFirst()
            pendingFeedback = StyleOutcome(started.pairKey, started.styleId, started.nextId, SystemClock.elapsedRealtime())
        }
        lastCompletedKey = result.pairKey
        lastCompletedQueueVersion = result.queueVersion
        lastCompletedAtMs = SystemClock.elapsedRealtime()
    }

    private fun startMainOnlyNext(waiting: ArmedMix, remainingMs: Long) {
        if (!DjMode.isActive()) return
        val plan = waiting.plan
        if (realtimeCrossfadeOwnsTransition()) {
            armed = null
            logMixEvent(
                "competing_transition_suppressed",
                plan,
                mapOf(
                    "activeOwner" to "realtime-crossfade",
                    "suppressedMode" to MAIN_ONLY_TRANSITION_MODE,
                    "stage" to "main-only-commit",
                    "remainingMs" to remainingMs,
                ),
            )
            return
        }
        val outgoingPositionMs = mainPlayer.currentPosition.coerceAtLeast(0L)
        val startedAtMs = SystemClock.elapsedRealtime()

        active = ActiveMix(
            plan = plan,
            startedAtMs = startedAtMs,
        )
        armed = null

        logMixEvent(
            "started",
            plan,
            mapOf(
                "transitionMode" to MAIN_ONLY_TRANSITION_MODE,
                "remainingMs" to remainingMs,
                "outgoingPositionMs" to outgoingPositionMs,
                "fadeOutMs" to plan.fadeOutMs,
                "fadeInMs" to plan.fadeInMs,
                "mainTargetIndex" to plan.nextIndex,
                "mainTargetPositionMs" to plan.nextStartPositionMs,
                "mainState" to playbackStateName(mainPlayer.playbackState),
                "mainMediaId" to mainPlayer.currentMediaItem?.mediaId,
            ),
        )
        updateActiveMix(active ?: return)
    }

    /**
     * 接歌后的去留就是对风格最直接的反馈：离开下一首时若是自然播完则加权，
     * 若是接上不久就被手动切走则降权（换队列不算）。
     */
    private fun settleStyleFeedback(mediaItem: MediaItem?, reason: Int) {
        val outcome = pendingFeedback ?: return
        if (mediaItem?.mediaId == outcome.nextId) return
        pendingFeedback = null
        val elapsedMs = SystemClock.elapsedRealtime() - outcome.completedAtMs
        // 电台会话里实时接法的去留也记进接缝级反馈（拼接路径由 SpliceCoordinator 回调）。
        when (reason) {
            Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> recordSeamOutcome(outcome.pairKey, outcome.styleId, DjSeamOutcome.KEPT, elapsedMs)
            Player.MEDIA_ITEM_TRANSITION_REASON_SEEK ->
                recordSeamOutcome(outcome.pairKey, outcome.styleId, if (elapsedMs <= QUICK_SKIP_MS) DjSeamOutcome.SKIPPED else DjSeamOutcome.KEPT, elapsedMs)
        }
        val store = styleFeedback ?: return
        when {
            reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> store.reward(outcome.styleId)
            reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK && elapsedMs <= QUICK_SKIP_MS ->
                store.penalize(outcome.styleId)
        }
    }

    private fun realtimeCrossfadeOwnsTransition(): Boolean {
        return crossfadeController?.isRunning == true
    }

    /** 拼接即将提交这一对：撤掉还没出声的实时过渡（armed 或辅播放器准备中）和 main-only 准备。 */
    private fun yieldToSplice(pairKey: String) {
        val controller = crossfadeController
        if (controller?.isRunning == true && !controller.isAudible) controller.cancel(SPLICE_YIELD_REASON)
        if (armed?.plan?.key == pairKey || active?.plan?.key == pairKey) {
            cancel(SPLICE_YIELD_REASON, keepMainVolume = true)
        }
    }

    private fun updateActiveMix(running: ActiveMix) {
        val plan = running.plan
        if (!PlaybackSessionClock.isCurrent(plan.queueVersion)) {
            DiagnosticsLogStore.record(
                area = "transition",
                event = "stale_transition_cancel",
                fields = mapOf(
                    "pairKey" to plan.key,
                    "planQueueVersion" to plan.queueVersion,
                    "currentQueueVersion" to PlaybackSessionClock.currentQueueVersion(),
                    "stage" to "active",
                ),
            )
            cancel("stale-transition-plan", keepMainVolume = true)
            return
        }
        val currentId = mainPlayer.currentMediaItem?.mediaId
        if (running.phase == MixPhase.FadingOut) {
            when (currentId) {
                plan.currentId -> {
                    val fadeStartedAtMs = running.fadeOutStartedAtMs ?: running.startedAtMs
                    val fadeElapsed = SystemClock.elapsedRealtime() - fadeStartedAtMs
                    val p = (fadeElapsed.toFloat() / plan.fadeOutMs.toFloat()).coerceIn(0f, 1f)
                    mainPlayer.volume = 1f - smoothStep(p)
                    if (p >= FADE_OUT_JUMP_THRESHOLD) {
                        jumpToNextForMix(running, fadeElapsed)
                    }
                    return
                }
                plan.nextId -> {
                    running.phase = MixPhase.FadingIn
                    running.fadeStartedAtMs = SystemClock.elapsedRealtime()
                }
                else -> {
                    cancel("active-current-changed", keepMainVolume = true)
                    return
                }
            }
        }
        if (currentId != plan.nextId) {
            mainPlayer.volume = 0f
            if (!running.mainNextWaitLogged &&
                SystemClock.elapsedRealtime() - running.startedAtMs >= MAIN_NEXT_WAIT_LOG_MS
            ) {
                running.mainNextWaitLogged = true
                logMixEvent(
                    "main_next_waiting",
                    plan,
                    mapOf(
                        "transitionMode" to MAIN_ONLY_TRANSITION_MODE,
                        "mainMediaId" to currentId,
                        "mainState" to playbackStateName(mainPlayer.playbackState),
                        "elapsedMs" to (SystemClock.elapsedRealtime() - running.startedAtMs),
                    ),
                )
            }
            return
        }

        val now = SystemClock.elapsedRealtime()
        val mainReady = mainPlayer.playbackState == Player.STATE_READY && mainPlayer.playWhenReady
        if (!mainReady) {
            mainPlayer.volume = 0f
            if (!running.mainNextWaitLogged && now - running.startedAtMs >= MAIN_NEXT_WAIT_LOG_MS) {
                running.mainNextWaitLogged = true
                logMixEvent(
                    "main_next_waiting",
                    plan,
                    mapOf(
                        "transitionMode" to MAIN_ONLY_TRANSITION_MODE,
                        "mainState" to playbackStateName(mainPlayer.playbackState),
                        "mainPositionMs" to mainPlayer.currentPosition.coerceAtLeast(0L),
                        "elapsedMs" to (now - running.startedAtMs),
                    ),
                )
            }
            return
        }

        if (running.fadeStartedAtMs == null) {
            running.fadeStartedAtMs = now
            if (!running.mainNextReadyLogged) {
                running.mainNextReadyLogged = true
                logMixEvent(
                    "main_next_ready",
                    plan,
                    mapOf(
                        "transitionMode" to MAIN_ONLY_TRANSITION_MODE,
                        "elapsedToReadyMs" to (now - running.startedAtMs),
                        "mainPositionMs" to mainPlayer.currentPosition.coerceAtLeast(0L),
                    ),
                )
            }
        }

        val fadeStartedAtMs = running.fadeStartedAtMs ?: now
        val fadeElapsed = now - fadeStartedAtMs
        val p = (fadeElapsed.toFloat() / plan.fadeInMs.toFloat()).coerceIn(0f, 1f)
        mainPlayer.volume = smoothStep(p)

        if (p >= 1f) {
            completeMainNextMix(running, now, fadeElapsed)
        }
    }

    private fun jumpToNextForMix(running: ActiveMix, fadeOutElapsedMs: Long) {
        val plan = running.plan
        mainPlayer.volume = 0f
        running.phase = MixPhase.WaitingForNext
        // 入场点（entryCue）是源音频坐标；队列里的条目已做头静音裁剪（0 点 = 源 headMs）。
        // 直接用源坐标 seek 会把头静音跳两次（最深可达数秒），落点越过节拍/人声入点，
        // 接歌“切太深”。换算到条目坐标后再 seek；预缓冲也从条目 0 点开始，
        // 落点贴近 0 还能命中 gapless 预读，缩短静音洞。
        val seekPositionMs = nextItemClippedPosition(plan, plan.nextStartPositionMs)
        if (mainPlayer.currentMediaItem?.mediaId == plan.nextId) {
            mainPlayer.seekTo(seekPositionMs)
        } else {
            mainPlayer.seekTo(plan.nextIndex, seekPositionMs)
        }
        if (mainPlayer.playbackState == Player.STATE_IDLE || mainPlayer.playbackState == Player.STATE_ENDED) {
            mainPlayer.prepare()
        }
        mainPlayer.play()
        logMixEvent(
            "jumped",
            plan,
            mapOf(
                "transitionMode" to MAIN_ONLY_TRANSITION_MODE,
                "fadeOutElapsedMs" to fadeOutElapsedMs,
                "mainTargetIndex" to plan.nextIndex,
                "mainTargetPositionMs" to plan.nextStartPositionMs,
                "mainState" to playbackStateName(mainPlayer.playbackState),
                "mainMediaId" to mainPlayer.currentMediaItem?.mediaId,
            ),
        )
    }

    private fun completeMainNextMix(running: ActiveMix, now: Long, fadeElapsedMs: Long) {
        val plan = running.plan
        val mainPositionMs = mainPlayer.currentPosition.coerceAtLeast(0L)
        lastCompletedKey = plan.key
        lastCompletedQueueVersion = plan.queueVersion
        lastCompletedAtMs = now
        active = null
        mainPlayer.volume = 1f
        logMixEvent(
            "completed",
            plan,
            mapOf(
                "transitionMode" to MAIN_ONLY_TRANSITION_MODE,
                "mainPositionMs" to mainPositionMs,
                "elapsedToReadyMs" to ((running.fadeStartedAtMs ?: now) - running.startedAtMs),
                "fadeElapsedMs" to fadeElapsedMs,
                "continuityMode" to "main-only-next",
                "offsetOutsideTolerance" to false,
            ),
        )
        logTransitionSummary(
            plan = plan,
            mode = TransitionMode.SafeCut,
            success = true,
            completedReason = "main_only_completed",
            failureReason = null,
        )
    }

    private fun logTransitionSummary(
        plan: AutoMixPlan,
        mode: TransitionMode,
        success: Boolean,
        completedReason: String?,
        failureReason: String?,
    ) {
        TransitionMetrics.record(
            TransitionResult(
                pairKey = plan.key,
                sessionId = PlaybackSessionClock.sessionId,
                queueVersion = plan.queueVersion,
                mode = mode,
                success = success,
                plannedMode = plan.targetTransitionMode,
                modeSource = plan.transitionModeSource,
                plannedRisk = plan.committedTransitionRisk,
                completedReason = completedReason,
                failureReason = failureReason,
            ),
        )
    }

    private fun buildPlan(): AutoMixPlan? {
        val currentIndex = mainPlayer.currentMediaItemIndex
        val nextIndex = currentIndex.takeIf { it >= 0 }?.let(::nextIndex)
        if (nextIndex == null) {
            cachedPlanInputs = null
            cachedPlan = null
            cachedNormalSpliceOffer = null
            return null
        }
        val currentItem = mainPlayer.getMediaItemAt(currentIndex)
        val nextItem = mainPlayer.getMediaItemAt(nextIndex)
        if (currentItem.mediaId.startsWith("studio-mixtape:") || nextItem.mediaId.startsWith("studio-mixtape:")) {
            cachedPlanInputs = null
            cachedPlan = null
            cachedNormalSpliceOffer = null
            return null // These intervals already contain the authored transition.
        }
        val currentFeatures = featuresStore.get(currentItem.mediaId)
        val nextFeatures = featuresStore.get(nextItem.mediaId)
        val currentStructure = structureStore.structure(currentItem.mediaId)
        val nextStructure = structureStore.structure(nextItem.mediaId)
        val currentVocals = structureStore.vocals(currentItem.mediaId)
        val nextVocals = structureStore.vocals(nextItem.mediaId)
        val currentDurationMs = mainPlayer.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0L
        val queueVersion = PlaybackSessionClock.currentQueueVersion()
        val committedPlan = CommittedQueuePlanStore.current()
        val djRevision = DjMode.revision()
        val djActive = DjMode.isActive()
        val normalUnitSpeed = if (djActive) {
            true
        } else if (SeamlessRuntimeFlags.current.singlePlayerSpliceEnabled) {
            mainPlayer.playbackParameters == PlaybackParameters.DEFAULT
        } else {
            unitPlaybackSpeed()
        }
        // DJ 片段编排：这首这次从哪开始播（换条目后第一次规划时的位置）、现在播到哪（源坐标）。
        val positionSourceMs = mainPlayer.currentPosition.coerceAtLeast(0L) + sourceClipStartMs(currentItem)
        val itemKey = "$currentIndex:${currentItem.mediaId}"
        if (entryTrackedItemKey != itemKey) {
            entryTrackedItemKey = itemKey
            currentEntrySourceMs = positionSourceMs
        }
        // DJ 出点可能提前很多；若已播过计划起点却没进入准备（被拖动/中途才拿到结构），按当前位置重新规划。
        val plannedStartPassed = djActive &&
            cachedPlan?.outgoingStartSourceMs?.let { positionSourceMs > it - STALE_EXIT_MARGIN_MS } == true
        val previous = cachedPlanInputs
        if (previous != null &&
            previous.currentIndex == currentIndex && previous.nextIndex == nextIndex &&
            (if (djActive) previous.currentItem === currentItem && previous.nextItem === nextItem
                else previous.currentItem == currentItem && previous.nextItem == nextItem) &&
            previous.currentFeatures === currentFeatures && previous.nextFeatures === nextFeatures &&
            previous.currentStructure === currentStructure && previous.nextStructure === nextStructure &&
            previous.currentVocals === currentVocals && previous.nextVocals === nextVocals &&
            previous.currentDurationMs == currentDurationMs && previous.queueVersion == queueVersion &&
            previous.committedPlan === committedPlan && previous.djRevision == djRevision &&
            previous.normalUnitSpeed == normalUnitSpeed &&
            !plannedStartPassed
        ) return cachedPlan

        val inputs = PlanInputs(
            currentIndex, nextIndex, currentItem, nextItem, currentFeatures, nextFeatures,
            currentStructure, nextStructure, currentVocals, nextVocals,
            currentDurationMs, queueVersion, committedPlan, djRevision,
            outgoingPositionMs = positionSourceMs,
            outgoingPlayedFromMs = currentEntrySourceMs,
            normalUnitSpeed = normalUnitSpeed,
        )
        cachedNormalSpliceOffer = null
        val plan = createPlan(inputs)
        cachedPlanInputs = inputs
        cachedPlan = plan
        return plan
    }

    private fun createPlan(inputs: PlanInputs): AutoMixPlan? {
        val currentIndex = inputs.currentIndex
        val nextIndex = inputs.nextIndex
        val currentItem = inputs.currentItem
        val nextItem = inputs.nextItem
        // 没有裁尾时，已解析的播放时长比目录元数据更接近当前实际音源。
        // 拼接条目的实测时长是“下一首从入点到（裁剪）终点”，不能当整曲时长；用原条目的元数据时长。
        val measuredSourceDurationMs = inputs.currentDurationMs.takeIf { it > 0L }
            ?.takeIf { spliceCoordinator?.isSpliceItem(currentItem) != true }
            ?.takeIf { currentItem.clippingConfiguration.endPositionMs == C.TIME_END_OF_SOURCE }
            ?.let { it + sourceClipStartMs(currentItem) }
        val djSession = DjMode.current()
        val singlePlayerNormal = djSession == null && SeamlessRuntimeFlags.current.singlePlayerSpliceEnabled
        val currentSourceItem = if (singlePlayerNormal && SpliceItems.isOriginalTailSplice(currentItem)) {
            spliceCoordinator?.originalItem(currentItem) ?: return null
        } else {
            currentItem
        }
        val currentTrack = currentSourceItem.toNativeTrack(measuredSourceDurationMs) ?: return null
        val nextTrack = nextItem.toNativeTrack() ?: return null
        if (currentTrack.streamUrl.isBlank() || nextTrack.streamUrl.isBlank()) return null
        val stationId = djSession?.stationId
        val station = stationId?.let(PipoGraph.djStations::byId)
        if (station?.chatWorkbench != true) {
            // 歌词时间轴是判断“唱没唱完”的依据；App 在后台时界面层不取歌词，这里补上，到手后自动重新规划。
            if (inputs.currentVocals == null) lyricsLoader?.invoke(currentTrack)
            if (inputs.nextVocals == null) lyricsLoader?.invoke(nextTrack)
        }
        if (stationId != null) {
            station?.let { offerMixtapeSplice(it, inputs, currentTrack, nextTrack) }
            return null
        }
        // 特征时长与元数据不符时，不用它判断专辑边界或 DJ 的基础淡变。
        val currentFeatures = inputs.currentFeatures
            ?.takeIf { featuresDurationAgrees(it, currentTrack, "current") }
        val nextFeatures = inputs.nextFeatures
            ?.takeIf { featuresDurationAgrees(it, nextTrack, "next") }
        val currentDurationMs = inputs.currentDurationMs
        val currentClipSourceDurationMs = currentDurationMs + sourceClipStartMs(currentItem)
        val queueVersion = inputs.queueVersion
        val committedQueuePlan = inputs.committedPlan
            ?.takeIf { it.queueVersion == queueVersion }
        // DJ 模式下每个边界都做过渡：开 DJ 之前提交的“不混音/同专辑 gapless”不再生效。
        if (djSession == null && committedQueuePlan != null &&
            (!committedQueuePlan.mixPolicy.enabled ||
                committedQueuePlan.mixPolicy.mode == MixMode.Off ||
                committedQueuePlan.mixPolicy.mode == MixMode.NativeGaplessOnly)
        ) {
            return null
        }
        val committedTransitionPlan = committedQueuePlan
            ?.transitionPlans?.firstOrNull {
                it.queueVersion == queueVersion &&
                    (djSession != null || it.fromIndex == currentIndex && it.toIndex == nextIndex) &&
                    it.fromTrackId == currentTrack.id && it.toTrackId == nextTrack.id
            }
        // 编排层只在混音被明确关闭时给出 NoMix/NativeGapless；风险等级只做诊断，不否决真重叠。
        val committedDecision = committedTransitionPlan?.takeUnless { it.analysisPending }
        if (djSession == null && (committedDecision?.mode == TransitionMode.NoMix ||
                committedDecision?.mode == TransitionMode.NativeGapless)
        ) {
            DiagnosticsLogStore.record(
                area = "automix",
                event = "committed_transition_downgraded",
                fields = mapOf(
                    "queueVersion" to queueVersion,
                    "pairKey" to "${currentTrack.id}->${nextTrack.id}",
                    "committedMode" to committedDecision.mode.name,
                    "committedRisk" to committedDecision.risk.name,
                    "reason" to "committed_no_mix",
                ),
            )
            return null
        }
        // 工厂没裁掉上一首的尾静音时，重叠要结束在末声处，尾静音由接管直接跳过。
        val outgoingTailTrimMs = if (sourceClipEndMs(currentItem) == null) {
            outgoingTailTrimMs(currentFeatures)
        } else {
            0L
        }
        // 同专辑同艺人的连续曲保留原本衔接（专辑本身就是设计好的连续体）；DJ set 里照样接。
        val albumContinuation = isAlbumContinuation(
            currentTrack, nextTrack, currentFeatures, nextFeatures, preserveAlbumGaps = singlePlayerNormal,
        )
        val mix = if (djSession == null) {
            if (albumContinuation) return null
            if (!singlePlayerNormal && crossfadeController == null) return null
            val plan = normalTransitionPlan(
                inputs, currentTrack, nextTrack, currentFeatures, nextFeatures, singlePlayerNormal,
            ) ?: return null
            if (singlePlayerNormal) {
                // 普通播放的人声时间只决定交接的重心，不能因为某一边在唱就整段取消。
                val vocals = TransitionPlanner.VocalGuard(
                    outgoingVocalUntilMs = inputs.currentVocals?.lastVocalEndMs()
                        ?.coerceIn(plan.outgoingStartMs, plan.outgoingEndMs) ?: plan.outgoingStartMs,
                    incomingVocalFromMs = inputs.nextVocals?.firstVocalStartMs()
                        ?.takeIf { it < plan.incomingStartMs + plan.durationMs },
                )
                cachedNormalSpliceOffer = createSpliceOffer(
                    plan, inputs, currentTrack, nextTrack, outgoingBpm = null, guard = vocals, normalPlayback = true,
                )
                return null
            }
            normalMixWindow(plan)
        } else {
            smartMixWindow(inputs, currentTrack, nextTrack) ?: chooseMixWindow(
                currentTrack = currentTrack,
                nextTrack = nextTrack,
                currentFeatures = currentFeatures,
                nextFeatures = nextFeatures,
                currentDurationMs = currentDurationMs,
                outgoingTailTrimMs = outgoingTailTrimMs,
            ) ?: run {
                logDjBoundary(djSession.id, "${currentTrack.id}->${nextTrack.id}", currentTrack.title, nextTrack.title, null,
                    smartFallbackReason, "too_short_for_overlap", albumContinuation)
                return null
            }
        }
        // 主播放器剩余多少（条目毫秒）时开始重叠，以及提前多久进入准备状态。
        val overlapLeadMs = mix.outgoingStartSourceMs
            ?.let { (currentClipSourceDurationMs - it).coerceAtLeast(mix.realtimeCrossfadeMs) }
            ?: (mix.realtimeCrossfadeMs + mix.outgoingTailTrimMs)
        val armRemainingMs = maxOf(
            MIN_PREPARE_LEAD_MS,
            if (mix.realtimeCrossfadeEligible) {
                overlapLeadMs + REALTIME_CROSSFADE_PREPARE_HEADROOM_MS + ARM_HEADROOM_MS
            } else {
                0L
            },
            if (mix.mixMs > 0L) mix.outgoingTailTrimMs + SAFE_CUT_PREPARE_LEAD_MS else 0L,
        ).coerceAtMost(MAX_PREPARE_LEAD_MS)
        val targetTransitionMode = if (mix.realtimeCrossfadeEligible) {
            TransitionMode.RealtimeCrossfade
        } else {
            TransitionMode.SafeCut
        }
        val transitionModeSource = when {
            committedTransitionPlan?.analysisPending == true -> "runtime_pending_analysis"
            committedDecision != null -> "committed_plan"
            else -> "runtime"
        }
        val autoMixPlan = AutoMixPlan(
            key = "${currentTrack.id}->${nextTrack.id}",
            queueVersion = queueVersion,
            currentId = currentTrack.id,
            currentIndex = currentIndex,
            currentMediaItem = currentItem,
            nextId = nextTrack.id,
            nextIndex = nextIndex,
            nextStartPositionMs = mix.nextStartPositionMs,
            nextMediaItem = nextItem,
            currentUrl = currentTrack.streamUrl,
            nextUrl = nextTrack.streamUrl,
            currentDurationMs = currentClipSourceDurationMs,
            currentTitle = currentTrack.title,
            nextTitle = nextTrack.title,
            nextArtist = nextTrack.artist,
            nextAlbum = nextTrack.album,
            mixMs = mix.mixMs,
            realtimeCrossfadeMs = mix.realtimeCrossfadeMs,
            realtimeCrossfadeEligible = mix.realtimeCrossfadeEligible,
            realtimeCrossfadeMode = mix.realtimeCrossfadeMode,
            outgoingTailTrimMs = mix.outgoingTailTrimMs,
            overlapLeadMs = overlapLeadMs,
            armRemainingMs = armRemainingMs,
            style = mix.style,
            outgoingStartSourceMs = mix.outgoingStartSourceMs,
            handoffT = mix.handoffT,
            outgoingBeatMs = mix.outgoingBeatMs,
            rendered = mix.rendered,
            fadeOutMs = mix.fadeOutMs,
            fadeInMs = mix.fadeInMs,
            nextTempoScale = mix.nextTempoScale,
            beatAlignment = mix.beatAlignment,
            outgoingVocalUntilT = mix.outgoingVocalUntilT,
            incomingVocalFromT = mix.incomingVocalFromT,
            policy = mix.policy,
            reason = mix.reason,
            targetTransitionMode = targetTransitionMode,
            transitionModeSource = transitionModeSource,
            committedTransitionRisk = committedDecision?.risk,
            normalPlayback = djSession == null,
            diagnostics = mix.diagnostics + mapOf(
                "targetTransitionMode" to targetTransitionMode.name,
                "transitionModeSource" to transitionModeSource,
                "committedTransitionMode" to committedTransitionPlan?.mode?.name,
                "committedTransitionRisk" to committedTransitionPlan?.risk?.name,
                "committedAnalysisPending" to committedTransitionPlan?.analysisPending,
                "djSession" to djSession?.id,
            ),
        )
        if (djSession != null) {
            logDjBoundary(djSession.id, autoMixPlan.key, currentTrack.title, nextTrack.title, autoMixPlan,
                smartFallbackReason, null, albumContinuation)
        }
        return autoMixPlan
    }

    /**
     * DJ 复盘用：每个边界最终用什么接（渲染对拍 / 实时对相位 / 实时融合 / 默认融合 / 不接）以及没走智能规划的原因。
     * 同一边界只在结果变化时记一次（特征、结构、渲染陆续就绪会让计划升级）。
     */
    private fun logDjBoundary(
        djSessionId: String,
        pairKey: String,
        currentTitle: String,
        nextTitle: String,
        plan: AutoMixPlan?,
        smartFallback: String?,
        noMixReason: String?,
        albumContinuation: Boolean,
    ) {
        val transition = when {
            plan == null -> "none"
            plan.rendered != null -> "render"
            plan.policy.startsWith("smart-") -> plan.realtimeCrossfadeMode
            else -> "default-blend"
        }
        val signature = "$pairKey|$transition|${plan?.style?.id}|${plan?.realtimeCrossfadeMs}|$smartFallback|$noMixReason"
        if (signature == lastDjBoundarySignature) return
        lastDjBoundarySignature = signature
        DiagnosticsLogStore.record(
            area = "dj",
            event = "dj_boundary_planned",
            fields = mapOf(
                "djSession" to djSessionId,
                "pairKey" to pairKey,
                "currentTitle" to currentTitle,
                "nextTitle" to nextTitle,
                "transition" to transition,
                "policy" to plan?.policy,
                "style" to plan?.style?.id,
                "overlapMs" to plan?.realtimeCrossfadeMs,
                "outgoingStartSourceMs" to plan?.outgoingStartSourceMs,
                "nextStartPositionMs" to plan?.nextStartPositionMs,
                "smartFallbackReason" to smartFallback,
                "noMixReason" to noMixReason,
                "albumContinuationMixed" to albumContinuation,
                "reason" to plan?.reason,
            ),
        )
    }

    /**
     * 过渡窗口：默认真重叠。分析只决定重叠多长、是否吸附到乐句、从哪里进下一首，
     * 从不否决重叠（人声/能量冲突只缩短时长）。不过渡的只有：太短的歌、同专辑连续曲。
     */
    private fun chooseMixWindow(
        currentTrack: NativeTrack,
        nextTrack: NativeTrack,
        currentFeatures: AudioFeatures?,
        nextFeatures: AudioFeatures?,
        currentDurationMs: Long,
        outgoingTailTrimMs: Long,
    ): MixWindow? {
        if (currentDurationMs in 1L until MIN_CURRENT_DURATION_MS) return null
        val minDurationMs = listOf(currentDurationMs, nextTrack.durationMs)
            .filter { it > 0L }
            .minOrNull()
            ?: return null
        // Spotify 的上限：不超过较短一首的 20%，且两首都至少留 30s 不被过渡覆盖。
        val durationCapMs = minOf(
            (minDurationMs * MAX_OVERLAP_SHARE).roundToLong(),
            (minDurationMs - SHORT_TRACK_RESERVE_MS) / 2,
            MAX_OVERLAP_MS,
        )
        if (durationCapMs < MIN_OVERLAP_MS) return null
        val entryCue = nextEntryCue(nextFeatures)
        val deadAirMixMs = if (outgoingTailTrimMs >= DEAD_AIR_MIN_MS) SAFE_CUT_MIX_MS else 0L

        if (currentFeatures == null || nextFeatures == null) {
            val overlapMs = DEFAULT_OVERLAP_MS.coerceAtMost(durationCapMs)
            return MixWindow(
                mixMs = deadAirMixMs,
                realtimeCrossfadeMs = overlapMs,
                realtimeCrossfadeEligible = defaultStyle != null,
                realtimeCrossfadeMode = "equal-power",
                nextStartPositionMs = entryCue.positionMs,
                outgoingTailTrimMs = outgoingTailTrimMs,
                fadeOutMs = SAFE_CUT_FADE_OUT_MS,
                fadeInMs = SAFE_CUT_FADE_IN_MS,
                nextTempoScale = DEFAULT_PLAYBACK_SPEED,
                style = defaultStyle,
                outgoingStartSourceMs = null,
                handoffT = defaultStyle?.let(TransitionPlanner::handoffT) ?: DEFAULT_HANDOFF_T,
                outgoingBeatMs = currentFeatures?.bpm?.takeIf { it > 0.0 }?.let { 60_000.0 / it },
                policy = "crossfade-default",
                reason = "default overlap=${overlapMs}ms currentFeatures=${currentFeatures != null} " +
                    "nextFeatures=${nextFeatures != null}",
                diagnostics = mapOf(
                    "currentFeaturesReady" to (currentFeatures != null),
                    "nextFeaturesReady" to (nextFeatures != null),
                    "overlapMs" to overlapMs,
                    "durationCapMs" to durationCapMs,
                    "outgoingTailTrimMs" to outgoingTailTrimMs,
                    "nextStartPositionMs" to entryCue.positionMs,
                    "nextStartReason" to entryCue.reason,
                ),
            )
        }
        if (currentFeatures.durationS < MIN_TRACK_DURATION_S || nextFeatures.durationS < MIN_TRACK_DURATION_S) {
            return null
        }

        val outroBudgetMs = outroBudgetMs(currentFeatures)
        val introBudgetMs = introBudgetMs(nextFeatures, entryCue.positionMs)
        val energyDelta = abs(currentFeatures.outroEnergy - nextFeatures.introEnergy)
        val vocalClash = currentFeatures.outroVocalDensity * nextFeatures.introVocalDensity
        val shaping = mutableListOf<String>()
        var overlapMs = min(outroBudgetMs, introBudgetMs).coerceIn(MIN_ANALYZED_OVERLAP_MS, MAX_OVERLAP_MS)
        when {
            vocalClash > HIGH_VOCAL_CLASH -> {
                overlapMs = min(overlapMs, HIGH_VOCAL_CLASH_OVERLAP_MS)
                shaping += "vocal-clash-high"
            }
            vocalClash > MID_VOCAL_CLASH -> {
                overlapMs = min(overlapMs, MID_VOCAL_CLASH_OVERLAP_MS)
                shaping += "vocal-clash-mid"
            }
        }
        if (energyDelta > BIG_ENERGY_DELTA) {
            overlapMs = maxOf(MIN_ANALYZED_OVERLAP_MS, (overlapMs * ENERGY_DELTA_SHRINK).roundToLong())
            shaping += "energy-delta"
        }
        // 速度相近（含半拍/倍拍）时把重叠吸附到整乐句，真实 DJ 过渡集中在 32 拍的整数倍。
        val tempoRatio = tempoRatio(currentFeatures, nextFeatures)
        val outgoingBpm = currentFeatures.bpm
        val phraseBeats = if (tempoRatio != null && outgoingBpm != null &&
            abs(tempoRatio - 1.0) <= MAX_PHRASE_TEMPO_DELTA
        ) {
            val beatMs = 60_000.0 / outgoingBpm
            PHRASE_BEATS.firstOrNull { beats -> beats * beatMs <= overlapMs + PHRASE_FIT_TOLERANCE_MS }
                ?.also { beats -> overlapMs = (beats * beatMs).roundToLong() }
        } else {
            null
        }
        if (phraseBeats != null) shaping += "phrase-$phraseBeats"
        overlapMs = overlapMs.coerceIn(MIN_OVERLAP_MS, durationCapMs)
        val beatAlignment = BeatPhaseAlignment.from(currentFeatures, nextFeatures)
        val nextTempoScale = beatAlignment?.nextTempoRatio ?: DEFAULT_PLAYBACK_SPEED
        val policy = if (phraseBeats != null) "crossfade-phrase" else "crossfade-analyzed"
        val realtimeCrossfadeMode = if (beatAlignment != null) "beat-phase-planned" else "equal-power"
        return MixWindow(
            mixMs = deadAirMixMs,
            realtimeCrossfadeMs = overlapMs,
            realtimeCrossfadeEligible = defaultStyle != null,
            realtimeCrossfadeMode = realtimeCrossfadeMode,
            style = defaultStyle,
            outgoingStartSourceMs = null,
            handoffT = defaultStyle?.let(TransitionPlanner::handoffT) ?: DEFAULT_HANDOFF_T,
            outgoingBeatMs = outgoingBpm?.takeIf { it > 0.0 }?.let { 60_000.0 / it },
            nextStartPositionMs = entryCue.positionMs,
            outgoingTailTrimMs = outgoingTailTrimMs,
            fadeOutMs = SAFE_CUT_FADE_OUT_MS,
            fadeInMs = SAFE_CUT_FADE_IN_MS,
            nextTempoScale = nextTempoScale,
            policy = policy,
            reason = "$policy overlap=${overlapMs}ms outro=${outroBudgetMs}ms intro=${introBudgetMs}ms " +
                "shaping=${shaping.joinToString("+").ifEmpty { "none" }}",
            diagnostics = mapOf(
                "overlapMs" to overlapMs,
                "durationCapMs" to durationCapMs,
                "outroBudgetMs" to outroBudgetMs,
                "introBudgetMs" to introBudgetMs,
                "phraseBeats" to phraseBeats,
                "tempoRatio" to tempoRatio?.let { "%.4f".format(it) },
                "bpmA" to currentFeatures.bpm?.let { "%.1f".format(it) },
                "bpmB" to nextFeatures.bpm?.let { "%.1f".format(it) },
                "energyDelta" to "%.2f".format(energyDelta),
                "vocalClash" to "%.2f".format(vocalClash),
                "tonalDistance" to tonalDistance(currentFeatures, nextFeatures),
                "outgoingTailTrimMs" to outgoingTailTrimMs,
                "realtimeCrossfadeMode" to realtimeCrossfadeMode,
                "nextTempoScale" to "%.4f".format(nextTempoScale),
                "nextStartPositionMs" to entryCue.positionMs,
                "nextStartReason" to entryCue.reason,
                "shaping" to shaping.joinToString("+"),
            ),
            beatAlignment = beatAlignment,
        )
    }

    private fun unitPlaybackSpeed(): Boolean = abs(mainPlayer.playbackParameters.speed - 1f) < 0.001f

    private fun normalMixWindow(plan: TransitionPlanner.Plan): MixWindow {
        return MixWindow(
            mixMs = 0L,
            realtimeCrossfadeMs = plan.durationMs,
            realtimeCrossfadeEligible = true,
            realtimeCrossfadeMode = TransitionPlanner.Mode.BlendRealtime.name,
            nextStartPositionMs = plan.incomingStartMs,
            outgoingTailTrimMs = 0L,
            fadeOutMs = 0L,
            fadeInMs = 0L,
            nextTempoScale = DEFAULT_PLAYBACK_SPEED,
            style = plan.style,
            outgoingStartSourceMs = plan.outgoingStartMs,
            handoffT = plan.handoffT,
            outgoingBeatMs = null,
            policy = "normal-original-source",
            reason = plan.reasons.joinToString("+"),
            diagnostics = plan.diagnostics + mapOf("mode" to TransitionPlanner.Mode.BlendRealtime.name),
        )
    }

    private fun normalTransitionPlan(
        inputs: PlanInputs,
        currentTrack: NativeTrack,
        nextTrack: NativeTrack,
        currentFeatures: AudioFeatures?,
        nextFeatures: AudioFeatures?,
        singlePlayer: Boolean,
    ): TransitionPlanner.Plan? {
        val pairKey = "${currentTrack.id}->${nextTrack.id}"
        fun natural(reason: String): TransitionPlanner.Plan? {
            DiagnosticsLogStore.record(
                area = "automix",
                event = "normal_transition_selected",
                fields = mapOf("pairKey" to pairKey, "path" to "natural", "reason" to reason),
            )
            return null
        }
        if (!inputs.normalUnitSpeed) return natural("playback_speed")
        if (inputs.nextIndex <= inputs.currentIndex) return natural("queue_wrap_or_reverse")
        if (isDolbyBoundary(inputs, currentTrack, nextTrack)) return natural("dolby")
        if (SpliceItems.isSplice(inputs.nextItem) || SpliceItems.isSplice(inputs.currentItem) &&
            !(singlePlayer && SpliceItems.isOriginalTailSplice(inputs.currentItem))
        ) return natural("existing_splice")

        var fallbackReason = "no_safe_overlap"
        fun useFallback(reason: String): TransitionPlanner.Plan? {
            fallbackReason = reason
            return null
        }

        val candidateStyles = if (singlePlayer) styles else realtimeStyles
        val prepareLeadMs = if (singlePlayer) SpliceCoordinator.RENDER_MIN_LEAD_MS else NORMAL_PLANNING_LEAD_MS
        val planned = run {
            val currentStructure = (inputs.currentStructure ?: return@run useFallback("current_structure_missing"))
                .takeIf { structureDurationAgrees(it, currentTrack, "current", NORMAL_SILENCE_DRIFT_MS) }
                ?: return@run useFallback("current_structure_mismatch")
            val nextStructure = (inputs.nextStructure ?: return@run useFallback("next_structure_missing"))
                .takeIf { structureDurationAgrees(it, nextTrack, "next", NORMAL_SILENCE_DRIFT_MS) }
                ?: return@run useFallback("next_structure_mismatch")
            val rejections = mutableMapOf<String, Int>()
            val input = TransitionPlanner.Input(
                outgoing = TransitionPlanner.Track(
                    currentTrack.id, currentStructure, inputs.currentVocals,
                    sourceClipStartMs(inputs.currentItem), sourceClipEndMs(inputs.currentItem),
                ),
                incoming = TransitionPlanner.Track(
                    nextTrack.id, nextStructure, inputs.nextVocals,
                    sourceClipStartMs(inputs.nextItem), sourceClipEndMs(inputs.nextItem),
                ),
                styles = candidateStyles,
                engines = setOf(StyleEngine.Render),
                recentStyleIds = emptyList(),
                styleBias = emptyMap(),
                outgoingPlayedFromMs = inputs.outgoingPlayedFromMs,
                outgoingPositionMs = inputs.outgoingPositionMs + prepareLeadMs,
                rejections = rejections,
                // 普通档只按原速查找首尾安全的重叠窗口。
                allowBeatmatch = false,
                spliceRender = true,
            )
            runCatching { TransitionPlanner.plan(input) }.getOrElse {
                return@run useFallback("planner_failed:${it.javaClass.simpleName}")
            } ?: useFallback(rejections.maxByOrNull { it.value }?.key ?: "no_safe_overlap")
        }
        val plan = planned ?: run {
            val engine = if (singlePlayer) StyleEngine.Render else StyleEngine.Realtime
            val style = candidateStyles.firstOrNull { it.id == NORMAL_PLAIN_STYLE_ID && it.supports(engine) }
                ?: return natural(fallbackReason)
            normalFallbackPlan(inputs, nextTrack, currentFeatures, nextFeatures, style, fallbackReason, prepareLeadMs)
                ?: return natural(fallbackReason)
        }
        if (singlePlayer && plan.outgoingStartMs - inputs.outgoingPositionMs < prepareLeadMs) {
            return natural("insufficient_prepare_lead")
        }
        val path = if (singlePlayer) "single_player_splice" else "realtime"
        val mode = if (singlePlayer) TransitionPlanner.Mode.Render else TransitionPlanner.Mode.BlendRealtime
        DiagnosticsLogStore.record(
            area = "automix",
            event = "normal_transition_selected",
            fields = mapOf(
                "pairKey" to pairKey,
                "path" to if (planned != null) path else "fallback_$path",
                "style" to plan.style.id,
                "exitSourceMs" to plan.outgoingStartMs,
                "entrySourceMs" to plan.incomingStartMs,
                "durationMs" to plan.durationMs,
                "score" to planned?.score,
                "reason" to fallbackReason.takeIf { planned == null },
            ) + plan.diagnostics + mapOf("mode" to mode.name),
        )
        return plan
    }

    /** 结构不齐或对不上拍时仍按原速交叉。人声靠近边界时缩短交接，不跳过开头或末句。 */
    private fun normalFallbackPlan(
        inputs: PlanInputs,
        nextTrack: NativeTrack,
        currentFeatures: AudioFeatures?,
        nextFeatures: AudioFeatures?,
        style: TransitionStyle,
        fallbackReason: String,
        prepareLeadMs: Long,
    ): TransitionPlanner.Plan? {
        val currentDurationMs = inputs.currentDurationMs.takeIf { it > 0L } ?: return null
        val nextClipMs = sourceClipStartMs(inputs.nextItem)
        val lastLine = inputs.currentVocals?.lastVocalEndMs()
        val firstLine = inputs.nextVocals?.firstVocalStartMs()
        val headSkip = if (nextClipMs == 0L && nextFeatures != null && nextFeatures.headSilenceS.isFinite() &&
            nextFeatures.vocalEntryS?.isFinite() != false &&
            abs(nextFeatures.durationS * 1000 - nextTrack.durationMs) <= NORMAL_SILENCE_DRIFT_MS
        ) nextEntryCue(nextFeatures).positionMs else 0L
        val nextStartMs = if (firstLine != null && firstLine < headSkip + VOCAL_PICKUP_GUARD_MS) {
            nextClipMs
        } else {
            maxOf(nextClipMs, headSkip)
        }
        val nextEndMs = minOf(sourceClipEndMs(inputs.nextItem) ?: Long.MAX_VALUE, nextTrack.durationMs)
        val nextDurationMs = (nextEndMs - nextStartMs).coerceAtLeast(0L)
        val minTrackMs = (MIN_TRACK_DURATION_S * 1000).toLong()
        if (currentDurationMs < minTrackMs || nextDurationMs < minTrackMs) return null
        val itemEndMs = minOf(
            sourceClipEndMs(inputs.currentItem) ?: Long.MAX_VALUE,
            sourceClipStartMs(inputs.currentItem) + currentDurationMs,
        )
        // 只跳过可信的静音。时长偏差、已裁剪的条目或歌词冲突都不能用来提前切掉尾音。
        val tailTrim = if (currentFeatures != null && sourceClipEndMs(inputs.currentItem) == null &&
            abs(currentFeatures.durationS * 1000 - itemEndMs) <= NORMAL_SILENCE_DRIFT_MS
        ) outgoingTailTrimMs(currentFeatures) else 0L
        val protectedTail = lastLine?.let { (itemEndMs - it - TAIL_TRIM_PAD_MS).coerceAtLeast(0L) }
        val currentEndMs = itemEndMs - minOf(tailTrim, protectedTail ?: tailTrim)
        val cleanTailMs = lastLine?.let { (currentEndMs - it).coerceAtLeast(0L) }
        val cleanHeadMs = firstLine?.let { (it - nextStartMs).coerceAtLeast(0L) }
        val preferredMs = when {
            fallbackReason in NORMAL_MISMATCH_REASONS -> NORMAL_SHORT_OVERLAP_MS
            inputs.nextVocals == null && nextFeatures?.vocalEntryS?.let { it * 1000 - nextStartMs < NORMAL_UNANALYZED_OVERLAP_MS } == true ->
                NORMAL_SHORT_OVERLAP_MS
            inputs.currentVocals == null && (currentFeatures?.outroVocalDensity ?: 0.0) >= OPEN_TAIL_MAX_VOCAL_DENSITY ->
                NORMAL_SHORT_OVERLAP_MS
            currentFeatures == null || nextFeatures == null -> NORMAL_UNANALYZED_OVERLAP_MS
            abs(currentFeatures.outroEnergy - nextFeatures.introEnergy) > BIG_ENERGY_DELTA ||
                currentFeatures.outroVocalDensity * nextFeatures.introVocalDensity > MID_VOCAL_CLASH ||
                tempoRatio(currentFeatures, nextFeatures)?.let { abs(it - 1.0) > MAX_PHRASE_TEMPO_DELTA } == true ->
                NORMAL_SHORT_OVERLAP_MS
            else -> minOf(outroBudgetMs(currentFeatures), introBudgetMs(nextFeatures, nextStartMs), NORMAL_FALLBACK_MAX_MS)
        }
        // 单侧主唱可搭在另一侧的器乐上。两侧都在唱时只做短交叉，避免两句歌词长时间相撞。
        val vocalWindowMs = when {
            cleanHeadMs != null && cleanTailMs != null ->
                minOf(maxOf(cleanHeadMs, cleanTailMs) + NORMAL_DUET_MS, minOf(cleanHeadMs, cleanTailMs) + NORMAL_VOCAL_MS)
            cleanHeadMs != null -> cleanHeadMs + NORMAL_VOCAL_MS
            cleanTailMs != null -> cleanTailMs + NORMAL_VOCAL_MS
            else -> preferredMs
        }
        val earliestStartMs = maxOf(
            sourceClipStartMs(inputs.currentItem) + SHORT_TRACK_RESERVE_MS,
            inputs.outgoingPositionMs + prepareLeadMs,
        )
        val overlapMs = minOf(preferredMs, vocalWindowMs, currentEndMs - earliestStartMs)
        if (overlapMs < NORMAL_MIN_OVERLAP_MS) return null
        return TransitionPlanner.Plan(
            mode = TransitionPlanner.Mode.Render,
            style = style,
            outgoingStartMs = currentEndMs - overlapMs,
            outgoingEndMs = currentEndMs,
            incomingStartMs = nextStartMs,
            durationMs = overlapMs,
            bars = 0,
            tempoRatio = null,
            handoffT = 1f,
            score = 0.0,
            reasons = listOf(fallbackReason),
            diagnostics = mapOf(
                "cleanTailMs" to cleanTailMs, "cleanHeadMs" to cleanHeadMs, "tailTrimMs" to itemEndMs - currentEndMs,
            ),
        )
    }

    private fun smartMixWindow(inputs: PlanInputs, currentTrack: NativeTrack, nextTrack: NativeTrack): MixWindow? {
        smartFallbackReason = null
        val dj = DjMode.isActive()
        if (crossfadeController == null || realtimeStyles.isEmpty()) return noSmartPlan("smart_unavailable")
        val currentStructure = (inputs.currentStructure ?: return noSmartPlan("current_structure_missing"))
            .takeIf { structureDurationAgrees(it, currentTrack, "current") } ?: return noSmartPlan("current_structure_mismatch")
        val nextStructure = (inputs.nextStructure ?: return noSmartPlan("next_structure_missing"))
            .takeIf { structureDurationAgrees(it, nextTrack, "next") } ?: return noSmartPlan("next_structure_mismatch")
        val currentClip = inputs.currentItem.clippingConfiguration
        val nextClip = inputs.nextItem.clippingConfiguration
        // DJ：这对歌上被对拍自检拒绝过的风格不再参与规划。
        val excludedStyles = if (dj) rejectedDjStyles["${currentTrack.id}->${nextTrack.id}"].orEmpty() else emptySet()
        // DJ 能量衔接要整首歌的能量（响度/亮度/速度）；没特征时规划器只看段落相对强度。
        val currentEnergy = if (dj) TrackEnergy.song(app.pipo.nativeapp.data.PipoGraph.audioFeaturesStore.get(currentTrack.id)) else null
        val nextEnergy = if (dj) TrackEnergy.song(app.pipo.nativeapp.data.PipoGraph.audioFeaturesStore.get(nextTrack.id)) else null
        val outgoingTrack = TransitionPlanner.Track(
            id = currentTrack.id,
            structure = currentStructure,
            vocals = inputs.currentVocals,
            clipStartMs = sourceClipStartMs(inputs.currentItem),
            clipEndMs = sourceClipEndMs(inputs.currentItem),
            repeatedLyrics = if (dj) DjLyricRepeats.get(currentTrack.id) else null,
            energy = currentEnergy,
        )
        val incomingTrack = TransitionPlanner.Track(
            id = nextTrack.id,
            structure = nextStructure,
            vocals = inputs.nextVocals,
            clipStartMs = nextClip.startPositionMs.coerceAtLeast(0L),
            clipEndMs = nextClip.endPositionMs.takeIf { it != C.TIME_END_OF_SOURCE },
            repeatedLyrics = if (dj) DjLyricRepeats.get(nextTrack.id) else null,
            energy = nextEnergy,
        )
        // 音色保护（2026-10-29 用户裁决：旋律可变、音色不变）只作用于 DJ/Mixtape 路径，默认无缝切歌不动。
        fun vocalGuard(plan: TransitionPlanner.Plan): TransitionPlanner.VocalGuard? =
            if (dj) TransitionPlanner.vocalGuard(outgoingTrack, incomingTrack, plan) else null
        fun runPlanner(allStyles: List<TransitionStyle>, engines: Set<StyleEngine>) = runCatching {
            val candidateStyles = if (excludedStyles.isEmpty()) allStyles else allStyles.filterNot { it.id in excludedStyles }
            TransitionPlanner.plan(
                TransitionPlanner.Input(
                    outgoing = outgoingTrack,
                    incoming = incomingTrack,
                    styles = candidateStyles,
                    engines = engines,
                    recentStyleIds = recentStyleIds.toList(),
                    styleBias = styleFeedback?.biases().orEmpty(),
                    profile = TransitionPlanner.Profile.Dj,
                    outgoingPlayedFromMs = inputs.outgoingPlayedFromMs.takeIf { dj },
                    outgoingPositionMs = inputs.outgoingPositionMs.takeIf { dj },
                    // DJ 专用风格、移调、过渡后的速度回归只有单播放器拼接能执行。
                    djRender = dj && spliceCoordinator != null,
                    spliceRender = spliceCoordinator != null && StyleEngine.Render in engines,
                ),
            )
        }.onFailure {
            DiagnosticsLogStore.record(
                area = "automix",
                event = "smart_transition_plan_failed",
                fields = mapOf("errorType" to it::class.java.simpleName, "message" to it.message),
            )
        }.getOrNull()
        val realtimePlan = runPlanner(realtimeStyles, setOf(StyleEngine.Realtime))
        // 渲染方案（变速对拍/混响）需要提前离线渲染；就绪前一律执行实时方案。
        val speedNeutral = abs(mainPlayer.playbackParameters.speed - 1f) < 0.001f
        val fullPlan = if ((renderer != null || spliceCoordinator != null) && speedNeutral) {
            runPlanner(styles, setOf(StyleEngine.Realtime, StyleEngine.Render))
        } else {
            null
        }
        val renderPlan = fullPlan?.takeIf { it.mode == TransitionPlanner.Mode.Render }
        val outgoingBpm = currentStructure.bpm?.toDouble()?.takeIf { it > 0.0 }
        // 单播放器拼接：所有风格都离线渲染进拼接条目；旧的渲染桥接不再请求。
        if (spliceCoordinator != null && fullPlan != null) {
            createSpliceOffer(fullPlan, inputs, currentTrack, nextTrack, outgoingBpm, vocalGuard(fullPlan))
                ?.let(spliceCoordinator::offer)
        }
        val rendered = if (spliceCoordinator == null) {
            renderPlan?.let { readyRender(it, inputs, currentTrack, nextTrack, outgoingBpm) }
        } else {
            null
        }
        // DJ + 单播放器拼接：真正要执行的是拼接方案，实时交叉只是它没提交时的兜底，所以必须沿用同一出点/入点/时长。
        // 否则实时方案会用更早的出点先起来，把已经渲染好的拼接挤掉（2026-10-27 真机：滚滚红尘→恰似你的温柔，
        // 辅播放器在蜂窝网络上等了 8s 还卡了一次）。
        val plan = when {
            dj && spliceCoordinator != null && fullPlan != null -> realtimeFallbackFor(fullPlan)
            rendered != null -> renderPlan
            else -> realtimePlan
        } ?: return noSmartPlan("planner_no_candidate")
        val beatAlignment = plan.tempoRatio?.takeIf { plan.mode == TransitionPlanner.Mode.PhraseRealtime }
            ?.let { ratio ->
                outgoingBpm?.let { bpm ->
                    BeatPhaseAlignment.fromGrid(plan.outgoingStartMs, bpm, plan.incomingStartMs, ratio)
                }
            }
        val reason = "smart ${plan.style.id} ${plan.bars}bars ${plan.durationMs}ms " +
            plan.reasons.joinToString("+").ifEmpty { "-" } + " score=${"%.2f".format(plan.score)}"
        DiagnosticsLogStore.record(
            area = "automix",
            event = "smart_transition_planned",
            fields = mapOf(
                "currentId" to currentTrack.id,
                "nextId" to nextTrack.id,
                "currentTitle" to currentTrack.title,
                "nextTitle" to nextTrack.title,
                "outgoingStartMs" to plan.outgoingStartMs,
                "outgoingEndMs" to plan.outgoingEndMs,
                "incomingStartMs" to plan.incomingStartMs,
                "reasons" to plan.reasons.joinToString("+"),
                "renderCandidate" to renderPlan?.style?.id,
                "renderReady" to (rendered != null),
                "spliceStyle" to fullPlan?.style?.id,
                "spliceMode" to fullPlan?.mode?.name,
                "spliceOutgoingStartMs" to fullPlan?.outgoingStartMs,
                "spliceBars" to fullPlan?.bars,
            ) + plan.diagnostics,
        )
        val guard = vocalGuard(plan)
        return MixWindow(
            // 规划的接法起不来时交给自然 gapless，不再退回单播放器 fade/seek。
            mixMs = 0L,
            realtimeCrossfadeMs = rendered?.totalMs?.roundToLong() ?: plan.durationMs,
            realtimeCrossfadeEligible = true,
            realtimeCrossfadeMode = plan.mode.name,
            nextStartPositionMs = plan.incomingStartMs,
            outgoingTailTrimMs = 0L,
            fadeOutMs = SAFE_CUT_FADE_OUT_MS,
            fadeInMs = SAFE_CUT_FADE_IN_MS,
            nextTempoScale = beatAlignment?.nextTempoRatio ?: DEFAULT_PLAYBACK_SPEED,
            style = plan.style,
            outgoingStartSourceMs = rendered?.outgoingSegmentStartMs?.roundToLong() ?: plan.outgoingStartMs,
            handoffT = plan.handoffT,
            outgoingBeatMs = outgoingBpm?.let { 60_000.0 / it },
            rendered = rendered,
            policy = if (rendered != null) "render-${plan.style.id}" else "smart-${plan.style.id}",
            reason = reason,
            diagnostics = plan.diagnostics + mapOf(
                "smartReasons" to plan.reasons.joinToString("+"),
                "outgoingStartMs" to plan.outgoingStartMs,
                "outgoingEndMs" to plan.outgoingEndMs,
                "nextStartPositionMs" to plan.incomingStartMs,
                "beatPhaseAligned" to (beatAlignment != null),
            ),
            beatAlignment = beatAlignment,
            outgoingVocalUntilT = guard?.let { ((it.outgoingVocalUntilMs - plan.outgoingStartMs).toFloat() / plan.durationMs).coerceIn(0f, 1f) },
            incomingVocalFromT = guard?.incomingVocalFromMs?.let { (it - plan.incomingStartMs).toFloat() / plan.durationMs },
        )
    }

    /**
     * 拼接方案的实时兜底：同一出点/入点/时长，不对拍、不调辅播放器速度（DJ 里不走脆弱的相位追赶），
     * 风格不能实时执行时换成默认等功率融合。拼接按时提交后它不会起来；拼接没提交才由它接。
     */
    private fun realtimeFallbackFor(full: TransitionPlanner.Plan): TransitionPlanner.Plan? {
        val realtimeCapable = full.style.supports(StyleEngine.Realtime)
        val style = if (realtimeCapable) full.style else defaultStyle ?: realtimeStyles.firstOrNull() ?: return null
        return TransitionPlanner.Plan(
            mode = TransitionPlanner.Mode.BlendRealtime,
            style = style,
            outgoingStartMs = full.outgoingStartMs,
            outgoingEndMs = full.outgoingEndMs,
            incomingStartMs = full.incomingStartMs,
            durationMs = full.durationMs,
            bars = full.bars,
            tempoRatio = null,
            handoffT = if (realtimeCapable) full.handoffT else FALLBACK_HANDOFF_T,
            score = full.score,
            reasons = full.reasons + if (realtimeCapable) "拼接兜底" else "拼接兜底(${full.style.id})",
            diagnostics = full.diagnostics + mapOf("spliceStyle" to full.style.id, "spliceMode" to full.mode.name),
        )
    }

    /** 只提交当前曲目和音源仍匹配的冻结接缝。 */
    private fun offerMixtapeSplice(station: DjStation, inputs: PlanInputs, a: NativeTrack, b: NativeTrack) {
        val coordinator = spliceCoordinator ?: return
        if (!station.hasPlayableMix) return
        val stationId = station.id
        val boundary = station.boundary("${a.id}->${b.id}") ?: return
        val expectedA = station.verifiedAudioTrack(a.id)?.streamCacheKey ?: return
        val expectedB = station.verifiedAudioTrack(b.id)?.streamCacheKey ?: return
        // 提交后任一侧都可能是拼接 WAV，校验的是它所替代的已校验音源。
        val sourceA = coordinator.originalItem(inputs.currentItem) ?: inputs.currentItem
        val sourceB = coordinator.originalItem(inputs.nextItem) ?: inputs.nextItem
        if (playbackCacheKey(sourceA) != expectedA || playbackCacheKey(sourceB) != expectedB) {
            coordinator.withdrawMixtape(stationId)
            DiagnosticsLogStore.record(
                area = "dj",
                event = "mixtape_audio_source_mismatch",
                fields = mapOf("station" to stationId, "pairKey" to boundary.pairKey),
            )
            return
        }
        val swap = boundary.eventAnchorT ?: return
        val outgoing = inputs.currentStructure?.takeIf { structureDurationAgrees(it, a, "current") } ?: return
        val incoming = inputs.nextStructure?.takeIf { structureDurationAgrees(it, b, "next") } ?: return
        val aTrack = TransitionPlanner.Track(
            a.id, outgoing, inputs.currentVocals, sourceClipStartMs(inputs.currentItem), sourceClipEndMs(inputs.currentItem),
        )
        val bTrack = TransitionPlanner.Track(
            b.id, incoming, inputs.nextVocals, sourceClipStartMs(sourceB), sourceClipEndMs(sourceB),
        )
        val checkVocals: (Long, Long, Long) -> Boolean = { cut, entry, overlap ->
            if (station.chatWorkbench) TransitionPlanner.mixtapeVocalsSafe(
                aTrack, bTrack, cut, cut + overlap, entry, overlap, boundary.styleId, swap,
                minOverlapMs = TransitionPlanner.MIN_AGENT_OVERLAP_MS,
            ) else TransitionPlanner.mixtapeVocalsSafe(
                aTrack, bTrack, cut, boundary.outgoingEndMs, entry, overlap, boundary.styleId, swap, verifiedVocalIntro = true,
            )
        }
        if (!checkVocals(boundary.outgoingStartMs, boundary.incomingStartMs, boundary.durationMs)) {
            coordinator.withdrawMixtape(stationId)
            return
        }
        if (coordinator.hasCommittedMixtapeNext(stationId)) return
        val style = styles.firstOrNull { it.id == boundary.styleId && it.stemLayers && it.supports(StyleEngine.Render) } ?: return
        val plan = TransitionPlanner.Plan(
            mode = TransitionPlanner.Mode.Render,
            style = style,
            outgoingStartMs = boundary.outgoingStartMs,
            outgoingEndMs = boundary.outgoingEndMs,
            incomingStartMs = boundary.incomingStartMs,
            durationMs = boundary.durationMs,
            bars = boundary.bars,
            tempoRatio = null,
            handoffT = boundary.handoffT,
            score = boundary.score,
            reasons = boundary.reasons,
            diagnostics = emptyMap(),
            eventAnchorT = swap,
            outgoingStem = boundary.outgoingStem,
            incomingStem = boundary.incomingStem,
            needsStems = true,
        )
        createSpliceOffer(
            plan, inputs, a, b, outgoing.bpm?.toDouble(), guard = null,
            mixtapeStationId = stationId, chatWorkbench = station.chatWorkbench,
            mixtapeVocalSafety = checkVocals.takeIf { station.chatWorkbench },
            sourceBoundary = boundary,
        )?.let(coordinator::offer)
    }

    private fun createSpliceOffer(
        plan: TransitionPlanner.Plan,
        inputs: PlanInputs,
        currentTrack: NativeTrack,
        nextTrack: NativeTrack,
        outgoingBpm: Double?,
        guard: TransitionPlanner.VocalGuard?,
        mixtapeStationId: String? = null,
        chatWorkbench: Boolean = false,
        mixtapeVocalSafety: ((Long, Long, Long) -> Boolean)? = null,
        sourceBoundary: DjBoundaryPlan? = null,
        normalPlayback: Boolean = false,
    ): SpliceCoordinator.Offer? {
        if (isDolbyBoundary(inputs, currentTrack, nextTrack)) return null
        return SpliceCoordinator.Offer(
            pairKey = "${currentTrack.id}->${nextTrack.id}",
            currentItem = inputs.currentItem,
            nextItem = inputs.nextItem,
            outgoingStartSourceMs = plan.outgoingStartMs,
            incomingStartSourceMs = plan.incomingStartMs,
            durationMs = plan.durationMs,
            styleId = plan.style.id,
            styleJson = plan.style.json,
            tempoRatio = plan.tempoRatio,
            outgoingBeatMs = outgoingBpm?.let { 60_000.0 / it },
            incomingPitchSemitones = plan.incomingPitchSemitones,
            incomingRecoveryMs = plan.incomingRecoveryMs,
            eventAnchorT = plan.eventAnchorT,
            beatmatched = plan.style.id == TransitionPlanner.MIXTAPE_RHYTHMIC_STYLE ||
                plan.tempoRatio != null && plan.style.beatmatch != app.pipo.nativeapp.playback.transition.BeatmatchRule.Never,
            outgoingTrackId = AudioAnalysisIds.forTrack(currentTrack),
            incomingTrackId = AudioAnalysisIds.forTrack(nextTrack),
            outgoingUrl = currentTrack.streamUrl,
            outgoingCacheKey = if (normalPlayback) currentTrack.streamCacheKey ?: currentTrack.streamUrl
                else playbackCacheKey(inputs.currentItem),
            incomingUrl = nextTrack.streamUrl,
            incomingCacheKey = playbackCacheKey(inputs.nextItem),
            outgoingGain = if (normalPlayback) 1f else
                PlaybackLoudness.gainFor(inputs.currentItem, featuresStore.get(currentTrack.id)?.rmsDb).linear,
            incomingGain = if (normalPlayback) 1f else
                PlaybackLoudness.gainFor(inputs.nextItem, featuresStore.get(nextTrack.id)?.rmsDb).linear,
            outgoingStem = plan.outgoingStem,
            incomingStem = plan.incomingStem,
            outgoingVocalUntilSourceMs = guard?.outgoingVocalUntilMs,
            incomingVocalFromSourceMs = guard?.incomingVocalFromMs,
            mixtapeStationId = mixtapeStationId,
            chatWorkbench = chatWorkbench,
            mixtapeVocalSafety = mixtapeVocalSafety,
            sourceTakeId = sourceBoundary?.sourceTakeId,
            generatedBridgeNoteCount = sourceBoundary?.generatedBridgeNoteCount,
            generatedBridgeDurationMs = sourceBoundary?.generatedBridgeDurationMs,
            normalPlayback = normalPlayback,
        )
    }

    /** 源坐标的结束点：拼接条目取原始条目的尾裁剪（它本身没有裁剪配置）；null = 播到结尾。 */
    private fun sourceClipEndMs(item: MediaItem): Long? =
        (spliceCoordinator?.originalItem(item) ?: item).clippingConfiguration.endPositionMs
            .takeIf { it != C.TIME_END_OF_SOURCE }

    /** 条目坐标 → 源坐标的偏移（拼接条目按余段偏移，普通条目就是头裁剪）。 */
    private fun sourceClipStartMs(item: MediaItem): Long =
        spliceCoordinator?.sourceOffsetMs(item) ?: item.clippingConfiguration.startPositionMs.coerceAtLeast(0L)

    private fun noSmartPlan(reason: String): MixWindow? {
        smartFallbackReason = reason
        return null
    }

    /**
     * 渲染方案的片段：已就绪就返回；否则在离过渡起点还足够远时发起一次后台渲染并返回 null
     * （本次先用实时方案，结果到达后重新规划并切换）。
     */
    private fun readyRender(
        plan: TransitionPlanner.Plan,
        inputs: PlanInputs,
        currentTrack: NativeTrack,
        nextTrack: NativeTrack,
        outgoingBpm: Double?,
    ): RenderedTransition? {
        val renderer = renderer ?: return null
        val signature = "${currentTrack.id}->${nextTrack.id}|${plan.style.id}|" +
            "${plan.outgoingStartMs}|${plan.incomingStartMs}|${plan.durationMs}"
        // 失败的渲染（网络/超时）允许再试一次，仍受下面的提前量下限约束。
        val previous = renderSlots[signature]
        if (previous != null && (!previous.failed || previous.attempts >= MAX_RENDER_ATTEMPTS)) return previous.result
        val currentClip = inputs.currentItem.clippingConfiguration
        val nextClip = inputs.nextItem.clippingConfiguration
        val currentSourceMs = currentClip.startPositionMs.coerceAtLeast(0L) + mainPlayer.currentPosition.coerceAtLeast(0L)
        if (plan.outgoingStartMs - RENDER_LEAD_IN_MS - currentSourceMs < RENDER_MIN_LEAD_MS) return null
        if (isDolbyBoundary(inputs, currentTrack, nextTrack)) return null
        val args = JSONObject()
            .put(
                "outgoing",
                JSONObject()
                    .put("trackId", AudioAnalysisIds.forTrack(currentTrack))
                    .put("url", currentTrack.streamUrl)
                    // 渲染音频从播放缓存取，key 必须与主播放器写缓存时一致。
                    .put("cacheKey", playbackCacheKey(inputs.currentItem) ?: currentTrack.streamUrl)
                    .put("startMs", plan.outgoingStartMs)
                    // 条目有头裁剪时 ExoPlayer 不裁 encoder delay，片段解码必须同样处理。
                    .put("gapless", currentClip.startPositionMs <= 0L)
                    .put("gain", PlaybackLoudness.gainFor(inputs.currentItem, featuresStore.get(currentTrack.id)?.rmsDb).linear.toDouble()),
            )
            .put(
                "incoming",
                JSONObject()
                    .put("trackId", AudioAnalysisIds.forTrack(nextTrack))
                    .put("url", nextTrack.streamUrl)
                    .put("cacheKey", playbackCacheKey(inputs.nextItem) ?: nextTrack.streamUrl)
                    .put("startMs", plan.incomingStartMs)
                    .put("gapless", nextClip.startPositionMs <= 0L)
                    .put("gain", PlaybackLoudness.gainFor(inputs.nextItem, featuresStore.get(nextTrack.id)?.rmsDb).linear.toDouble()),
            )
            .put("durationMs", plan.durationMs)
            .put("leadInMs", RENDER_LEAD_IN_MS)
            .put("tailMs", RENDER_TAIL_MS)
            .put("tempoRatio", plan.tempoRatio ?: JSONObject.NULL)
            .put("outgoingBeatMs", outgoingBpm?.let { 60_000.0 / it } ?: JSONObject.NULL)
            .put("style", JSONObject(plan.style.json))
        val slot = previous?.apply { failed = false; attempts += 1 } ?: RenderSlot()
        renderSlots[signature] = slot
        while (renderSlots.size > MAX_RENDER_SLOTS) renderSlots.remove(renderSlots.keys.first())
        val pairKey = "${currentTrack.id}->${nextTrack.id}"
        DiagnosticsLogStore.record(
            area = "automix",
            event = "smart_transition_render_requested",
            fields = mapOf("pairKey" to pairKey, "style" to plan.style.id, "durationMs" to plan.durationMs),
        )
        renderer.render(signature.hashCode().toLong(), args) { result ->
            slot.result = result
            DiagnosticsLogStore.record(
                area = "automix",
                event = if (result != null) "smart_transition_render_ready" else "smart_transition_render_failed",
                fields = mapOf(
                    "pairKey" to pairKey,
                    "style" to plan.style.id,
                    "totalMs" to result?.totalMs?.roundToLong(),
                    "tempoRatio" to result?.tempoRatio?.let { "%.4f".format(it) },
                    "limiterReductionDb" to result?.limiterReductionDb?.let { "%.1f".format(it) },
                ),
            )
            if (result == null) {
                slot.failed = true
                return@render
            }
            // 让下一次 tick 重新规划；已 arm 但还没开始的实时方案让位给渲染方案。
            cachedPlanInputs = null
            cachedPlan = null
            val waiting = armed
            if (waiting != null && waiting.plan.key == pairKey && active == null && !realtimeCrossfadeOwnsTransition()) {
                armed = null
            }
            if (shouldKeepTicking()) scheduleTick(soon = true)
        }
        return null
    }

    /** 结构时长与条目源时长相差过大 = 分析来自截断/别的版本，不能拿来定出入点。 */
    private fun structureDurationAgrees(
        structure: TrackStructure,
        track: NativeTrack,
        side: String,
        maxDriftMs: Long = FEATURE_DURATION_AGREEMENT_MS,
    ): Boolean {
        val metaMs = track.durationMs
        val structureMs = (structure.durationS * 1000).toLong()
        val agrees = metaMs > 0L && abs(metaMs - structureMs) <= maxDriftMs
        if (!agrees) {
            DiagnosticsLogStore.record(
                area = "automix",
                event = "stale_structure_ignored",
                fields = mapOf(
                    "side" to side,
                    "trackId" to track.id,
                    "structureDurationMs" to structureMs,
                    "metadataDurationMs" to metaMs,
                ),
            )
        }
        return agrees
    }

    /** 上一首可用于重叠的尾段：有干净尾奏就覆盖尾奏；唱到结尾的只给一个乐句短接。 */
    private fun outroBudgetMs(features: AudioFeatures): Long {
        val soundEndS = features.durationS - features.tailSilenceS
        val outroStartS = features.outroStartS?.takeIf { it.isFinite() && it < soundEndS }
        return when {
            outroStartS != null ->
                ((soundEndS - outroStartS) * 1000.0).roundToLong().coerceIn(SHORT_SEAM_OVERLAP_MS, MAX_OVERLAP_MS)
            features.outroVocalDensity < OPEN_TAIL_MAX_VOCAL_DENSITY && features.outroEnergy < OPEN_TAIL_MAX_ENERGY ->
                OPEN_TAIL_OVERLAP_MS
            features.vocalEntryS == null ->
                (features.durationS * INSTRUMENTAL_OUTRO_SHARE * 1000.0).roundToLong()
                    .coerceIn(SHORT_SEAM_OVERLAP_MS, INSTRUMENTAL_OUTRO_MAX_MS)
            else -> SHORT_SEAM_OVERLAP_MS
        }
    }

    /** 下一首可作为过渡“床”的前奏：从入点到鼓/人声进入；一上来就满的歌给固定短窗。 */
    private fun introBudgetMs(features: AudioFeatures, entryMs: Long): Long {
        val introPointMs = listOfNotNull(features.drumEntryS, features.vocalEntryS)
            .filter { it.isFinite() }
            .minOrNull()
            ?.let { (it * 1000.0).roundToLong() - entryMs }
        return if (introPointMs != null && introPointMs > MIN_INTRO_BED_MS) {
            introPointMs.coerceIn(MIN_ANALYZED_OVERLAP_MS, MAX_OVERLAP_MS)
        } else {
            BUSY_INTRO_OVERLAP_MS
        }
    }

    /** 下一首相对上一首的速度比，允许半拍/倍拍（Apple 的 tempoRatio 1:2 / 2:1）。 */
    private fun tempoRatio(a: AudioFeatures, b: AudioFeatures): Double? {
        val bpmA = a.bpm?.takeIf { it.isFinite() && it > 0.0 && a.bpmConfidence >= MIN_BPM_CONFIDENCE } ?: return null
        val bpmB = b.bpm?.takeIf { it.isFinite() && it > 0.0 && b.bpmConfidence >= MIN_BPM_CONFIDENCE } ?: return null
        return listOf(bpmB / bpmA, bpmB / (2.0 * bpmA), 2.0 * bpmB / bpmA).minByOrNull { abs(it - 1.0) }
    }

    /** 单播放器普通模式保留同专辑同艺人的原始歌间；实时路径沿用紧邻边界判断。 */
    private fun isAlbumContinuation(
        currentTrack: NativeTrack,
        nextTrack: NativeTrack,
        currentFeatures: AudioFeatures?,
        nextFeatures: AudioFeatures?,
        preserveAlbumGaps: Boolean,
    ): Boolean {
        val sameAlbum = currentTrack.album.isNotBlank() &&
            currentTrack.album.equals(nextTrack.album, ignoreCase = true) &&
            sameArtist(currentTrack, nextTrack)
        if (!sameAlbum) return false
        if (preserveAlbumGaps || currentFeatures == null || nextFeatures == null) return true
        return currentFeatures.tailSilenceS <= TIGHT_SILENCE_S && nextFeatures.headSilenceS <= TIGHT_SILENCE_S
    }

    private fun sameArtist(a: NativeTrack, b: NativeTrack): Boolean {
        val left = a.artist.split("/", "&", ",", "、").map { it.trim().lowercase() }.filter { it.isNotBlank() }
        val right = b.artist.split("/", "&", ",", "、").map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet()
        return left.any { it in right }
    }

    private fun outgoingTailTrimMs(features: AudioFeatures?): Long {
        val tailMs = features?.tailSilenceS
            ?.takeIf { it.isFinite() }
            ?.let { (it * 1000.0).roundToLong() }
            ?: return 0L
        return (tailMs - TAIL_TRIM_PAD_MS).coerceIn(0L, MAX_TAIL_TRIM_MS)
    }

    /** 下一首从第一声进入：跳过头静音，但不吃掉紧贴静音的人声弱起。 */
    private fun nextEntryCue(features: AudioFeatures?): EntryCue {
        if (features == null) return EntryCue(0L, "no-features")
        val headSilenceMs = (features.headSilenceS * 1000.0).roundToLong()
        val headSkipMs = (headSilenceMs - HEAD_SILENCE_PAD_MS)
            .coerceAtLeast(0L)
            .takeIf { it >= MIN_HEAD_SILENCE_SKIP_MS }
            ?.coerceAtMost(MAX_NEXT_HEAD_SKIP_MS)
            ?: return EntryCue(0L, "from-zero")
        val vocalEntryMs = features.vocalEntryS?.let { (it * 1000.0).roundToLong() }
        if (vocalEntryMs != null && vocalEntryMs < headSkipMs + VOCAL_PICKUP_GUARD_MS) {
            return EntryCue(0L, "protect-vocal-pickup")
        }
        return EntryCue(headSkipMs, "head-silence")
    }

    private fun tonalDistance(a: AudioFeatures, b: AudioFeatures): Int? {
        val ak = a.tonalKey ?: return null
        val bk = b.tonalKey ?: return null
        val raw = abs(ak - bk).mod(12)
        return min(raw, 12 - raw)
    }

    private fun smoothStep(p: Float): Float {
        return p * p * (3f - 2f * p)
    }

    /** 源音频坐标 → 已裁剪媒体条目坐标（条目 0 点 = 源 clipStart）。未裁剪条目恒等。 */
    private fun nextItemClippedPosition(plan: AutoMixPlan, sourcePositionMs: Long): Long {
        val clipStartMs = plan.nextMediaItem.clippingConfiguration.startPositionMs.coerceAtLeast(0L)
        return (sourcePositionMs - clipStartMs).coerceAtLeast(0L)
    }

    private fun featuresDurationAgrees(
        features: AudioFeatures,
        track: NativeTrack,
        side: String,
    ): Boolean {
        val metaMs = track.durationMs
        val featureMs = features.durationS.takeIf { it.isFinite() && it > 0.0 }
            ?.let { (it * 1000).toLong() }
        val agrees = metaMs > 0L && featureMs != null &&
            abs(metaMs - featureMs) <= FEATURE_DURATION_AGREEMENT_MS &&
            (track.neteaseId == null || track.neteaseId == features.trackId)
        if (!agrees) {
            DiagnosticsLogStore.record(
                area = "automix",
                event = "stale_features_ignored",
                fields = mapOf(
                    "side" to side,
                    "trackId" to track.id,
                    "title" to track.title,
                    "featureDurationMs" to featureMs,
                    "metadataDurationMs" to metaMs,
                ),
            )
        }
        return agrees
    }

    private fun nextIndex(currentIndex: Int): Int? {
        // Media3 的 next index 会同时遵循 shuffle order 与 repeat-all；repeat-one 的自动
        // 播放会留在当前曲，因此不能按它的“手动 next 等同 repeat-off”语义规划混音。
        if (mainPlayer.repeatMode == Player.REPEAT_MODE_ONE) return null
        val nextIndex = mainPlayer.nextMediaItemIndex
        return nextIndex.takeIf { it != C.INDEX_UNSET && it != currentIndex }
    }

    private fun isPlanQueuePairLive(plan: AutoMixPlan): Boolean {
        val currentIndex = mainPlayer.currentMediaItemIndex
        if (currentIndex != plan.currentIndex) return false
        if (nextIndex(currentIndex) != plan.nextIndex) return false
        val liveCurrent = mainPlayer.currentMediaItem ?: return false
        if (!samePlaybackItem(liveCurrent, plan.currentMediaItem)) return false
        if (plan.nextIndex !in 0 until mainPlayer.mediaItemCount) return false
        val liveNext = mainPlayer.getMediaItemAt(plan.nextIndex)
        return samePlaybackItem(liveNext, plan.nextMediaItem)
    }

    private fun samePlaybackItem(left: MediaItem, right: MediaItem): Boolean {
        val leftLocal = left.localConfiguration ?: return false
        val rightLocal = right.localConfiguration ?: return false
        if (leftLocal.uri.toString().isBlank() || rightLocal.uri.toString().isBlank()) return false
        val sameSource = if (leftLocal.customCacheKey != null && rightLocal.customCacheKey != null) {
            leftLocal.customCacheKey == rightLocal.customCacheKey
        } else {
            leftLocal.uri == rightLocal.uri
        }
        return left.mediaId == right.mediaId &&
            sameSource &&
            left.clippingConfiguration.startPositionMs == right.clippingConfiguration.startPositionMs &&
            left.clippingConfiguration.endPositionMs == right.clippingConfiguration.endPositionMs
    }

    private fun remainingMs(): Long? {
        val duration = mainPlayer.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: return null
        return (duration - mainPlayer.currentPosition.coerceAtLeast(0L)).coerceAtLeast(0L)
    }

    private fun cancel(reason: String, keepMainVolume: Boolean) {
        val plan = active?.plan ?: armed?.plan
        val phase = when {
            active != null -> "active"
            armed != null -> "armed"
            else -> "idle"
        }
        armed = null
        active = null
        if (keepMainVolume && plan?.normalPlayback != true) mainPlayer.volume = 1f
        if (reason != "main-not-playing" || plan != null) {
            val fields = mapOf(
                "reason" to reason,
                "phase" to phase,
                "mainState" to playbackStateName(mainPlayer.playbackState),
                "playWhenReady" to mainPlayer.playWhenReady,
            )
            if (plan != null) {
                logMixEvent("cancel", plan, fields)
            } else {
                DiagnosticsLogStore.record(
                    area = "automix",
                    event = "cancel",
                    fields = fields,
                )
            }
        }
    }

    private fun logMixEvent(event: String, plan: AutoMixPlan, extra: Map<String, Any?> = emptyMap()) {
        DiagnosticsLogStore.record(
            area = "automix",
            event = event,
            fields = mapOf(
                "currentId" to plan.currentId,
                "nextId" to plan.nextId,
                "currentTitle" to plan.currentTitle,
                "nextTitle" to plan.nextTitle,
                "mixPolicy" to plan.policy,
                "mixReason" to plan.reason,
                "queueVersion" to plan.queueVersion,
                "targetTransitionMode" to plan.targetTransitionMode.name,
                "transitionModeSource" to plan.transitionModeSource,
                "committedTransitionRisk" to plan.committedTransitionRisk?.name,
            ) + plan.diagnostics + extra,
        )
    }

    private fun MediaItem.toNativeTrack(measuredSourceDurationMs: Long? = null): NativeTrack? {
        val mediaId = mediaId.takeIf { it.isNotBlank() } ?: return null
        return NativeTrack(
            id = mediaId,
            neteaseId = mediaId.toLongOrNull(),
            title = mediaMetadata.title?.toString().orEmpty(),
            artist = mediaMetadata.artist?.toString().orEmpty(),
            album = mediaMetadata.albumTitle?.toString().orEmpty(),
            streamUrl = localConfiguration?.uri?.toString().orEmpty(),
            artworkUrl = mediaMetadata.artworkUri?.toString(),
            streamCacheKey = localConfiguration?.customCacheKey,
            durationMs = measuredSourceDurationMs
                ?: mediaMetadata.extras?.getLong(PlayerMediaFactory.SOURCE_DURATION_MS_EXTRA, 0L)
                ?: 0L,
        )
    }

    private fun playbackStateName(state: Int): String = when (state) {
        Player.STATE_IDLE -> "idle"
        Player.STATE_BUFFERING -> "buffering"
        Player.STATE_READY -> "ready"
        Player.STATE_ENDED -> "ended"
        else -> state.toString()
    }

    private data class MixWindow(
        /** 单播放器去静音的提前量；0 = 真重叠起不来时交给自然 gapless。 */
        val mixMs: Long,
        val realtimeCrossfadeMs: Long,
        val realtimeCrossfadeEligible: Boolean,
        val realtimeCrossfadeMode: String,
        val nextStartPositionMs: Long,
        /** 上一首未被裁掉的尾静音：重叠结束在末声处，这段由接管跳过。 */
        val outgoingTailTrimMs: Long,
        val fadeOutMs: Long,
        val fadeInMs: Long,
        val nextTempoScale: Float,
        val style: TransitionStyle?,
        /** 规划器指定的上一首出段起点（源坐标）；null = 末声前 realtimeCrossfadeMs。 */
        val outgoingStartSourceMs: Long?,
        val handoffT: Float,
        val outgoingBeatMs: Double?,
        val rendered: RenderedTransition? = null,
        val policy: String,
        val reason: String,
        val diagnostics: Map<String, Any?>,
        val beatAlignment: BeatPhaseAlignment? = null,
        /** 音色保护：上一首人声可闻到的过渡进度 / 下一首人声从哪个进度起可闻（可超出 0..1）；null = 不保护。 */
        val outgoingVocalUntilT: Float? = null,
        val incomingVocalFromT: Float? = null,
    )

    private data class AutoMixPlan(
        val key: String,
        val queueVersion: Long,
        val currentId: String,
        val currentIndex: Int,
        val currentMediaItem: MediaItem,
        val nextId: String,
        val nextIndex: Int,
        val nextStartPositionMs: Long,
        val nextMediaItem: MediaItem,
        val currentUrl: String,
        val nextUrl: String,
        val currentDurationMs: Long,
        val currentTitle: String,
        val nextTitle: String,
        val nextArtist: String,
        val nextAlbum: String,
        val mixMs: Long,
        val realtimeCrossfadeMs: Long,
        val realtimeCrossfadeEligible: Boolean,
        val realtimeCrossfadeMode: String,
        val outgoingTailTrimMs: Long,
        /** 条目剩余这么多毫秒时重叠开始。 */
        val overlapLeadMs: Long,
        /** 条目剩余这么多毫秒时进入准备（arm）。 */
        val armRemainingMs: Long,
        val style: TransitionStyle?,
        val outgoingStartSourceMs: Long?,
        val handoffT: Float,
        val outgoingBeatMs: Double?,
        val rendered: RenderedTransition?,
        val fadeOutMs: Long,
        val fadeInMs: Long,
        val nextTempoScale: Float,
        val beatAlignment: BeatPhaseAlignment?,
        val outgoingVocalUntilT: Float? = null,
        val incomingVocalFromT: Float? = null,
        val policy: String,
        val reason: String,
        val targetTransitionMode: TransitionMode,
        val transitionModeSource: String,
        val committedTransitionRisk: TransitionRisk?,
        val normalPlayback: Boolean,
        val diagnostics: Map<String, Any?>,
    )

    private fun playbackCacheKey(item: MediaItem): String? =
        item.localConfiguration?.let { it.customCacheKey ?: it.uri.toString() }

    /**
     * 杜比全景声流是 E-AC-3 JOC，本地渲染器（symphonia）解不了：普通模式沿用原曲衔接，
     * DJ 模式可以用系统解码器实时过渡。每对只记一次日志。
     */
    private fun isDolbyBoundary(inputs: PlanInputs, currentTrack: NativeTrack, nextTrack: NativeTrack): Boolean {
        val dolby = PlaybackStreamLevels.isDolby(currentTrack.streamCacheKey ?: playbackCacheKey(inputs.currentItem)) ||
            PlaybackStreamLevels.isDolby(playbackCacheKey(inputs.nextItem))
        if (dolby) {
            val pairKey = "${currentTrack.id}->${nextTrack.id}"
            if (dolbySkipLogged.add(pairKey)) {
                DiagnosticsLogStore.record(
                    area = "automix",
                    event = "smart_transition_skipped_dolby",
                    fields = mapOf("pairKey" to pairKey),
                )
            }
        }
        return dolby
    }

    private val dolbySkipLogged = HashSet<String>()

    private class PlanInputs(
        val currentIndex: Int,
        val nextIndex: Int,
        val currentItem: MediaItem,
        val nextItem: MediaItem,
        val currentFeatures: AudioFeatures?,
        val nextFeatures: AudioFeatures?,
        val currentStructure: TrackStructure?,
        val nextStructure: TrackStructure?,
        val currentVocals: LyricVocalMap?,
        val nextVocals: LyricVocalMap?,
        val currentDurationMs: Long,
        val queueVersion: Long,
        val committedPlan: CommittedQueuePlan?,
        val djRevision: Long,
        /** 位置不参与缓存比较，只在重新规划时用于过滤已经错过的出点。 */
        val outgoingPositionMs: Long,
        val outgoingPlayedFromMs: Long?,
        val normalUnitSpeed: Boolean,
    )

    private class StartedStyle(val pairKey: String, val styleId: String, val nextId: String)

    private class StyleOutcome(val pairKey: String, val styleId: String, val nextId: String, val completedAtMs: Long)

    private class RenderSlot(var result: RenderedTransition? = null) {
        var failed = false
        var attempts = 1
    }

    private data class ArmedMix(
        var plan: AutoMixPlan,
    )

    private data class ActiveMix(
        val plan: AutoMixPlan,
        val startedAtMs: Long,
        var phase: MixPhase = MixPhase.FadingOut,
        var fadeOutStartedAtMs: Long? = startedAtMs,
        var fadeStartedAtMs: Long? = null,
        var mainNextReadyLogged: Boolean = false,
        var mainNextWaitLogged: Boolean = false,
    )

    private data class EntryCue(
        val positionMs: Long,
        val reason: String,
    )

    private enum class MixPhase {
        FadingOut,
        WaitingForNext,
        FadingIn,
    }

    private companion object {
        private const val TICK_MS = 80L
        /** DJ 对拍自检拒绝表最多记这么多对歌，满了整体清空（只影响后续规划，不影响正在播的）。 */
        private const val MAX_REJECTED_PAIRS = 64
        /** 电台冻结计划的起点至少要在当前位置之后这么久，否则来不及渲染，回到实时规划。 */
        /** 拼接方案换成默认融合做实时兜底时的交接进度。 */
        private const val FALLBACK_HANDOFF_T = 0.9f
        private const val STALE_EXIT_MARGIN_MS = 2_000L
        private const val IDLE_TICK_MS = 1_000L
        private const val ARM_DIAG_INTERVAL_MS = 2_000L
        private const val IDLE_ARM_DIAG_INTERVAL_MS = 30_000L
        private const val FADE_OUT_JUMP_THRESHOLD = 0.92f
        private const val MAIN_NEXT_WAIT_LOG_MS = 700L
        private const val MIN_PREPARE_LEAD_MS = 4_000L
        // 规划器可选最后 75s 内的乐句出点，准备窗口要能覆盖到那里。
        private const val MAX_PREPARE_LEAD_MS = 130_000L
        private const val SAFE_CUT_PREPARE_LEAD_MS = 9_500L
        private const val ARM_HEADROOM_MS = 1_000L
        // B 提前 8s 准备：入点常在缓存之外（无损源/跳过前奏），要留足缓冲时间。
        private const val REALTIME_CROSSFADE_PREPARE_HEADROOM_MS = 8_000L
        private const val MAX_REALTIME_ATTEMPTS_PER_PAIR = 2
        /** 实时过渡为已提交的拼接让位时的取消原因。 */
        private const val SPLICE_YIELD_REASON = "splice-committed"
        private val USER_DRIVEN_CANCEL_PREFIXES = listOf(
            "main-seek", "main-paused", "manual-media-transition", "transition-r",
            "timeline-changed", "queue-pair-changed", "stale", "release", "dj-disabled", "normal-disabled",
        )
        private const val MIN_REMAINING_TO_ARM_MS = 1_200L
        private const val MIN_REMAINING_TO_START_MS = 500L
        private const val MAIN_ONLY_TRANSITION_MODE = "main-only-next"
        private const val COMPLETED_PAIR_COOLDOWN_MS = 15_000L
        private const val MIN_CURRENT_DURATION_MS = 35_000L

        /** 特征时长与元数据时长允许的最大偏差：超出说明特征来自截断/不同版本音频。 */
        private const val FEATURE_DURATION_AGREEMENT_MS = 2_500L
        private const val MIN_TRACK_DURATION_S = 35.0
        private const val MIN_BPM_CONFIDENCE = 0.28
        private const val DEFAULT_PLAYBACK_SPEED = 1.0f
        private const val NORMAL_PLAIN_STYLE_ID = "plain-crossfade"
        private const val NORMAL_PLANNING_LEAD_MS = 4_000L
        private const val NORMAL_SILENCE_DRIFT_MS = 150L
        private const val NORMAL_MIN_OVERLAP_MS = 1_200L
        private const val NORMAL_DUET_MS = 1_400L
        private const val NORMAL_VOCAL_MS = 2_400L
        private const val NORMAL_SHORT_OVERLAP_MS = 2_800L
        private const val NORMAL_UNANALYZED_OVERLAP_MS = 4_000L
        private const val NORMAL_FALLBACK_MAX_MS = 4_500L
        private val NORMAL_MISMATCH_REASONS = setOf("normal_pulse", "normal_harmony", "normal_loudness", "normal_score")
        private const val MIN_REALTIME_CROSSFADE_MS = 1_800L
        // 实时双 player crossfade 总开关。改 false 后只剩单播放器去静音与自然 gapless。
        private const val REALTIME_CROSSFADE_ENABLED = true
        private const val DEFAULT_STYLE_ID = "blend-bass-swap"
        private const val DEFAULT_HANDOFF_T = 0.9f
        private const val RECENT_STYLE_MEMORY = 2
        private const val QUICK_SKIP_MS = 20_000L
        // 渲染片段：导入段/尾段时长；离过渡起点不足 RENDER_MIN_LEAD_MS 时不再发起渲染。
        // 导入段要留出“等位置稳定 + 微调速度对齐”的时间。
        private const val RENDER_LEAD_IN_MS = 3_000L
        // 尾段接管同样要等稳定 + 微调。
        private const val RENDER_TAIL_MS = 5_000L
        private const val RENDER_MIN_LEAD_MS = 8_000L
        private const val MAX_RENDER_SLOTS = 6
        private const val MAX_RENDER_ATTEMPTS = 2

        // 重叠时长：无分析用 6s；有分析按尾奏/前奏预算取 2.5–12s，并受曲长上限约束。
        private const val DEFAULT_OVERLAP_MS = 6_000L
        private const val MIN_OVERLAP_MS = 2_000L
        private const val MIN_ANALYZED_OVERLAP_MS = 2_500L
        private const val MAX_OVERLAP_MS = 12_000L
        private const val MAX_OVERLAP_SHARE = 0.2
        private const val SHORT_TRACK_RESERVE_MS = 30_000L
        private const val SHORT_SEAM_OVERLAP_MS = 3_000L
        private const val OPEN_TAIL_OVERLAP_MS = 4_500L
        private const val OPEN_TAIL_MAX_VOCAL_DENSITY = 0.42
        private const val OPEN_TAIL_MAX_ENERGY = 0.55
        private const val INSTRUMENTAL_OUTRO_SHARE = 0.06
        private const val INSTRUMENTAL_OUTRO_MAX_MS = 9_000L
        private const val BUSY_INTRO_OVERLAP_MS = 4_000L
        private const val MIN_INTRO_BED_MS = 500L
        private const val HIGH_VOCAL_CLASH = 0.16
        private const val HIGH_VOCAL_CLASH_OVERLAP_MS = 3_000L
        private const val MID_VOCAL_CLASH = 0.08
        private const val MID_VOCAL_CLASH_OVERLAP_MS = 4_500L
        private const val BIG_ENERGY_DELTA = 0.22
        private const val ENERGY_DELTA_SHRINK = 0.78
        private const val MAX_PHRASE_TEMPO_DELTA = 0.08
        private val PHRASE_BEATS = listOf(32, 16, 8, 4)
        private const val PHRASE_FIT_TOLERANCE_MS = 250L
        private const val TIGHT_SILENCE_S = 0.45

        // 尾静音跳过与单播放器去静音兜底。
        private const val TAIL_TRIM_PAD_MS = 150L
        private const val MAX_TAIL_TRIM_MS = 8_000L
        private const val DEAD_AIR_MIN_MS = 1_200L
        private const val SAFE_CUT_MIX_MS = 1_450L
        private const val SAFE_CUT_FADE_OUT_MS = 170L
        private const val SAFE_CUT_FADE_IN_MS = 430L

        // 下一首入点。
        private const val HEAD_SILENCE_PAD_MS = 80L
        private const val MIN_HEAD_SILENCE_SKIP_MS = 220L
        private const val MAX_NEXT_HEAD_SKIP_MS = 1_800L
        private const val VOCAL_PICKUP_GUARD_MS = 450L
    }
}
