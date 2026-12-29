package app.pipo.nativeapp.ui

import android.app.Activity
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewConfiguration
import android.view.Window
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.splineBasedDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Canvas as GraphicsCanvas
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.pipo.nativeapp.R
import app.pipo.nativeapp.data.LyricTiming
import app.pipo.nativeapp.data.PipoLyricAlignment
import app.pipo.nativeapp.data.PipoLyricChar
import app.pipo.nativeapp.data.PipoLyricLine
import app.pipo.nativeapp.data.PipoLyricRole
import app.pipo.nativeapp.data.PipoLyricTimingPart
import app.pipo.nativeapp.data.effectiveDurationMs
import app.pipo.nativeapp.data.effectiveEndMs
import app.pipo.nativeapp.data.timingPartsForProgress
import app.pipo.nativeapp.playback.LyricPlaybackPositionProvider
import java.util.WeakHashMap
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * 原生 AMLL 风歌词渲染器。
 *
 * 关键取舍：
 * - 不再用 LazyColumn 滚动歌词；所有行以绝对位移排布。自动切句使用快速临界阻尼跟随，
 *   各行延迟读取同一条运动轨迹，快句重定向时延续速度和未结束的位移。
 * - 每个系统显示帧采样媒体时钟，进度条的位置仅在歌词停更时用于恢复。
 * - 单词颜色、上浮、慢词发光都在 draw 阶段读取同一时钟，不触发整列逐帧重组。
 */
@Composable
internal fun AppleMusicLyricColumn(
    lines: List<PipoLyricLine>,
    isLyricsLoading: Boolean = false,
    sessionId: String? = null,
    activeLyricIndex: Int = 0,
    positionMs: Long = 0L,
    isPlaying: Boolean,
    positionProvider: (() -> Long)? = null,
    fg: Color,
    fgDim: Color,
    fgUnsung: Color,
    showTranslation: Boolean = false,
    onSeekToMs: (Long) -> Unit,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 24.dp,
    rowMinHeight: Dp = 60.dp,
    rowVerticalPadding: Dp = 8.dp,
    lyricFontSize: TextUnit = 28.sp,
    lyricLineHeight: TextUnit = 33.sp,
    lyricFontWeight: FontWeight = FontWeight.Bold,
    bottomFadeStart: Float = 0.80f,
    bottomFadeSoftEnd: Float = 0.94f,
    topFadeTransparentEnd: Float = 0.08f,
    topFadePartialEnd: Float = 0.14f,
    topFadeSolidEnd: Float? = null,
    lineWidthAspect: Float = NATIVE_LINE_WIDTH_ASPECT,
    enterProgress: Float = 1f,
    // 固定歌词锚点的纵向偏移：正值=整体下移。横屏传 60dp 下移，竖屏默认 0 不变。
    anchorBiasDp: Dp = 0.dp,
    // 可选的当前行顶部上限：竖屏歌词页用它把上一行刚好推出顶部裁剪区，
    // 比固定负偏移更能适配不同屏幕高度。
    anchorTopCapDp: Dp? = null,
    // 顶部硬裁剪安全区：防止上一句是两行/有发光边缘时，在顶部残留一两像素。
    topHardClipDp: Dp = 0.dp,
    // 竖屏歌词页专用：active 上方的旧行直接不渲染，避免多行旧歌词残留。
    hideRowsAboveAnchor: Boolean = false,
    // 移动端保留独立的字号、滚动锚点和明暗参数；横竖屏共用连续的行焦点缩放。
    useMobileAppleProfile: Boolean = false,
    // 按真实可用宽度排满后再换行；横屏显式开启，避免平衡排版为了两行等长
    // 而在第一行仍有空间时提前折行。移动端 Apple profile 始终自然换行。
    naturalSyllableWrap: Boolean = false,
) {
    // 手动翻词或等待二次点击时固定当前文档，回到自动跟随后再接入补齐的译文和时间轴。
    var browsingDocument by remember(sessionId) { mutableStateOf<List<PipoLyricLine>?>(null) }
    @Suppress("NAME_SHADOWING")
    val lines = browsingDocument ?: lines
    val sessionKey = remember(sessionId, lines) { nativeLyricSessionKey(sessionId, lines) }
    // 歌词异步补齐后从当前媒体位置起步，避免第一帧从 0ms 跳到正在演唱的行。
    val initialPositionMs = remember(sessionKey, lines) {
        val localMs = (positionProvider as? LyricPlaybackPositionProvider)?.localPositionMs ?: -1L
        if (localMs >= 0L) localMs else (positionProvider?.invoke() ?: positionMs).coerceAtLeast(0L)
    }
    // PlayerScreen 在不可见或尚未 ready 时通过现有 CompositionLocal 关掉画面运动；
    // 这只门禁歌词的逐帧视觉时钟，不改变播放器本身的播放状态或位置采样。
    val motionPlaying = isPlaying && LocalCoverTransitionVisible.current && LocalPlayerMotionEnabled.current
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val gestureScope = rememberCoroutineScope()
    val durationScale = gestureScope.coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    val animationsEnabled = durationScale > 0f
    val lyricPlanCache = remember(sessionKey) {
        NativeLyricPlanCache(maxEntries = NATIVE_PREPARED_LINE_CACHE_LIMIT)
    }
    val prewarmTextMeasurer = rememberTextMeasurer()
    val prewarmGlyphMeasurer = rememberTextMeasurer(cacheSize = 128)

    if (lines.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(top = 40.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            Text(
                text = if (isLyricsLoading) "歌词加载中…" else "暂无歌词",
                color = fgDim,
                style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium),
            )
        }
        return
    }

    // onSizeChanged 在容器尺寸不变时不会因换歌词而重发，尺寸随布局而非文档保存。
    var containerWidthPx by remember { mutableStateOf(0) }
    var containerHeightPx by remember { mutableStateOf(0) }
    // 主体行高（不含译文，稳定）与译文完整高度（稳定）分开测量，
    // 让「切行滚动」与「译文展开」彻底解耦——译文展开不再经由整行 onSizeChanged
    // 反馈回 rowTop，从根上消除测量回路的一帧延迟造成的列表抽动。
    val mainRowHeights = remember(sessionKey) { mutableStateMapOf<Int, Int>() }
    // 副词是运行时才展开的“渲染附加高度”，不能混入 mainRowHeights。
    // main prefix 保持稳定，切句滚动 始终只追主词行顶。
    val companionRowHeights = remember(sessionKey) { mutableStateMapOf<Int, Int>() }
    val transFullHeights = remember(sessionKey) { mutableStateMapOf<Int, Int>() }
    val transMaxHeights = remember(sessionKey) { mutableStateMapOf<Int, Int>() }
    val estimatedRowHeightPx = with(density) { rowMinHeight.toPx().toInt().coerceAtLeast(1) }
    val horizontalPaddingPx = with(density) { horizontalPadding.toPx() }
    val compactWidthPx = with(density) { NATIVE_COMPACT_WIDTH_DP.dp.toPx() }
    val timelineCache = remember(lines) { NativeTimelineCache(lines) }
    val nativeSlots = timelineCache.slots
    val lineToSlot = timelineCache.lineToSlot
    val slotCount = nativeSlots.size
    val currentLineScale = if (useMobileAppleProfile) {
        NATIVE_MOBILE_CURRENT_LINE_SCALE
    } else {
        NATIVE_DESKTOP_CURRENT_LINE_SCALE
    }
    val useNaturalSyllableWrap = useMobileAppleProfile || naturalSyllableWrap

    fun slotForLine(index: Int): Int {
        if (nativeSlots.isEmpty()) return 0
        val safeLine = index.coerceIn(lines.indices)
        val slot = if (safeLine in lineToSlot.indices) lineToSlot[safeLine] else 0
        return slot.coerceIn(nativeSlots.indices)
    }

    // 全列共享单一译文展开进度：切换译文时整列同相，避免逐行各自 spring 的相位差与取整漂移。
    val transAnim = remember(sessionKey) { Animatable(if (showTranslation) 1f else 0f) }
    LaunchedEffect(showTranslation) {
        transAnim.animateTo(
            targetValue = if (showTranslation) 1f else 0f,
            animationSpec = tween(
                durationMillis = NATIVE_SUBLINE_ANIMATION_MS,
                // Apple Web revealTranslations/revealPronunciations omit easing and fall back to
                // AnimSystem's linear default for y/opacity/max-height.
                easing = LinearEasing,
            ),
        )
    }
    val transProgress = transAnim.value.coerceAtLeast(0f)
    val transProgressState = rememberUpdatedState(transProgress)
    // 主唱锚点只依赖主词测量。和声展开时仅刷新绘制坐标，不触发整列重新组合。
    val mainPrefix by remember(sessionKey, timelineCache, estimatedRowHeightPx) {
        derivedStateOf {
            val prefix = FloatArray(nativeSlots.size + 1)
            nativeSlots.forEachIndexed { index, slot ->
                val estimate = if (slot is NativeLyricSlot.Line) estimatedRowHeightPx else 1
                prefix[index + 1] = prefix[index] + (mainRowHeights[index] ?: estimate).coerceAtLeast(1)
            }
            prefix
        }
    }
    val calculatedMetrics = remember(mainPrefix, sessionKey) {
        derivedStateOf {
            nativeRowMetrics(
                mainPrefix, transProgressState.value, companionRowHeights, transFullHeights, transMaxHeights,
            )
        }
    }
    // 长寿命手势和回位协程始终读取最新计算器，避免在组合层订阅每一帧的副词高度。
    val latestMetrics = rememberUpdatedState(calculatedMetrics)
    val rowMetricsState = remember { derivedStateOf { latestMetrics.value.value } }
    val rowMetrics by rowMetricsState
    fun rowTopBase(index: Int): Float = mainPrefix[index.coerceIn(0, mainPrefix.lastIndex)]
    fun rowAnchor(index: Int): Float {
        val safeIndex = index.coerceIn(nativeSlots.indices)
        return rowTopBase(safeIndex)
    }
    // 基准坐标位置 → 需叠加的渲染附加量（已出现副词 + 译文）：跨越某行时
    // 按主词行内进度连续计入。这样附加高度只改变真实 render 位置，
    // 不会重定向切句滚动 的主词基准目标。
    fun transOffsetForBase(basePos: Float): Float = rowMetrics.transOffsetForBase(basePos)
    // 渲染坐标 → 基准坐标：手动拖动以 1:1 手感工作在渲染坐标，松手时换算回基准交给滚动动画。
    fun baseForRenderCenter(renderPos: Float): Float = rowMetrics.baseForRenderCenter(renderPos)

    val initialTimelineSnapshot = remember(sessionKey, lines) {
        nativeTimelineSnapshot(
            lines = lines,
            cache = timelineCache,
            playbackPositionMs = initialPositionMs,
        )
    }
    val initialScrollSlotIdx = if (positionProvider != null || initialTimelineSnapshot.currentLineIndex < 0) {
        // 前奏和间奏自占一行。用下一句的歌词行号反查会直接跳过三个点。
        initialTimelineSnapshot.targetSlotIndex
    } else {
        slotForLine(activeLyricIndex)
    }
    val initialScrollCenter = rowAnchor(initialScrollSlotIdx)
    val scrollPosition = remember(sessionKey) {
        Animatable(initialScrollCenter)
    }
    val timelineSnapshotState = remember(sessionKey, lines) { mutableStateOf(initialTimelineSnapshot) }
    val previousTimelinePositionMs = remember(sessionKey, lines) { longArrayOf(initialPositionMs) }
    val follow = remember(sessionKey) { NativeScrollState(initialScrollSlotIdx, initialScrollCenter) }
    var playbackDiscontinuity by remember(sessionKey) {
        mutableStateOf((positionProvider as? LyricPlaybackPositionProvider)?.discontinuitySequence)
    }
    var alignRevision by remember(sessionKey) { mutableLongStateOf(0L) }
    val cascade = remember(sessionKey) { NativeScrollCascade() }
    var lyricSeek by remember(sessionKey) { mutableStateOf<NativeLyricSeek?>(null) }
    var manualScrollCenterPx by remember(sessionKey) { mutableFloatStateOf(Float.NaN) }
    var manualVisualSlotIdx by remember(sessionKey) { mutableIntStateOf(-1) }
    var manualHoldUntilMs by remember(sessionKey) { mutableLongStateOf(0L) }
    var isUserDragging by remember(sessionKey) { mutableStateOf(false) }
    var manualFlingVelocity by remember(sessionKey) { mutableFloatStateOf(0f) }
    val isManualFlinging = manualFlingVelocity != 0f
    var pendingSeekIdx by remember(sessionKey) { mutableIntStateOf(-1) }
    var pendingSeekUntilMs by remember(sessionKey) { mutableLongStateOf(0L) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, sessionKey) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                // 系统打断手势时未必会送达松手回调。回前台后直接跟随当前句。
                isUserDragging = false
                manualFlingVelocity = 0f
                manualHoldUntilMs = 0L
                manualScrollCenterPx = Float.NaN
                manualVisualSlotIdx = -1
                pendingSeekIdx = -1
                pendingSeekUntilMs = 0L
                lyricSeek = null
                cascade.clear()
                follow.velocity = 0f
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    NativeLyricHighFrameRateRequest(active = motionPlaying)
    val timelineSnapshot by timelineSnapshotState
    val playbackActiveSlotIdx = timelineSnapshot.targetSlotIndex.coerceIn(nativeSlots.indices)
    val playbackActiveIdx = timelineSnapshot.targetIndex.coerceIn(lines.indices)
    val currentLineIdx = timelineSnapshot.currentLineIndex
    val singingAnchorIdx = (timelineSnapshot.activeIndices.minOrNull() ?: playbackActiveIdx)
        .coerceIn(lines.indices)
    val layoutAnchorSlotIdx = if (currentLineIdx < 0) {
        playbackActiveSlotIdx
    } else {
        minOf(playbackActiveSlotIdx, slotForLine(singingAnchorIdx))
    }
    val anchorBiasPx = with(density) { anchorBiasDp.toPx() }
    val baseAnchorYPx = if (useMobileAppleProfile) {
        // Apple Web: topSpacer = hostHeight * .25，current 行再落在 scrollTopMargin(55px) 之后。
        containerHeightPx * NATIVE_MOBILE_OFFSET_RATIO +
            with(density) { NATIVE_MOBILE_SCROLL_TOP_MARGIN_DP.dp.toPx() } +
            anchorBiasPx
    } else {
        val activeLineTopLiftPx = estimatedRowHeightPx.toFloat() * NATIVE_ACTIVE_LINE_TOP_UPSHIFT_ROWS
        val activeLineExtraLiftPx = with(density) { NATIVE_ACTIVE_LINE_EXTRA_UPSHIFT_DP.dp.toPx() }
        containerHeightPx * NATIVE_ALIGN_POSITION -
            activeLineTopLiftPx -
            activeLineExtraLiftPx +
            anchorBiasPx
    }
    val anchorTopCapPx = anchorTopCapDp?.let { with(density) { it.toPx() } }
    val anchorYPx = if (anchorTopCapPx != null) {
        minOf(baseAnchorYPx, anchorTopCapPx)
    } else {
        baseAnchorYPx
    }

    var initialLayoutSettled by remember(sessionKey) { mutableStateOf(false) }
    val scrollTargetCenter = rowAnchor(playbackActiveSlotIdx)
    val measuredRowCount = if (initialLayoutSettled) 0 else mainRowHeights.size
    // manualScrollActive 用 derivedStateOf 包裹：拖动中 manualScrollCenterPx 每帧变，但 isFinite()
    // 结果稳定，derivedState 只在「是否手动」真正切换时通知下游，避免每帧重组。
    val manualScrollActive by remember(sessionKey) {
        derivedStateOf { manualScrollCenterPx.isFinite() }
    }
    val holdDocument = manualScrollActive || isUserDragging || pendingSeekIdx >= 0
    LaunchedEffect(sessionId, holdDocument) {
        browsingDocument = if (holdDocument) lines else null
    }
    // 渲染中心（含译文偏移）：scrollPosition 工作在基准坐标、手动拖动用 1:1 渲染坐标。
    // 关键性能约束：只在 layout(offset) / draw(graphicsLayer) / 事件回调里调用本函数，
    // 绝不要在 composition 顶层读 —— 否则 滚动/拖动每帧都会触发整列重组（不流畅根源）。
    fun renderCenterNow(): Float = manualScrollCenterPx.let { m ->
        if (m.isFinite()) m else scrollPosition.value + transOffsetForBase(scrollPosition.value)
    }
    fun placeManualScrollAt(centerPx: Float) {
        manualScrollCenterPx = centerPx
        manualVisualSlotIdx = rowMetricsState.value.nearestRenderIndex(centerPx)
    }
    fun rowBaseScrollCenterNow(slotIndex: Int): Float {
        val center = scrollPosition.value
        return cascade.centerFor(slotIndex, center)
    }

    fun rowRenderCenterNow(slotIndex: Int): Float {
        val manual = manualScrollCenterPx
        if (manual.isFinite()) return cascade.centerFor(slotIndex, manual)
        val base = rowBaseScrollCenterNow(slotIndex)
        if (slotIndex == playbackActiveSlotIdx) follow.placedCenter = base
        return base + transOffsetForBase(base)
    }

    // 在放置阶段读取动画值。行顶只来自排版，切句不再把整列坐标系切换到另一行。
    fun rowOffset(slotIndex: Int): IntOffset {
        val metrics = rowMetricsState.value
        val center = rowRenderCenterNow(slotIndex)
        return IntOffset(0, (metrics.renderTop(slotIndex) + anchorYPx - center).roundToInt())
    }

    val lastSlotIndex = nativeSlots.lastIndex.coerceAtLeast(0)
    // derivedStateOf：拖动中每帧重算就近行，但只在「行号真正变化」时才通知下游（渲染窗口/焦点），
    // 把手动滚动的重组从「每帧」降到「每越过一行」；自动播放时它等于 targetIndex（切句才变）。
    val visualActiveIdx by remember(sessionKey, timelineCache) {
        derivedStateOf {
            val pa = timelineSnapshot.targetSlotIndex.coerceIn(nativeSlots.indices)
            val m = manualScrollCenterPx
            if (!m.isFinite()) {
                pa
            } else {
                manualVisualSlotIdx
                    .takeIf { it in 0..lastSlotIndex }
                    ?: rowMetrics.nearestRenderIndex(m)
            }
        }
    }

    // 固定“总行数”而不是固定上下半径：旧实现开头只挂载 current..+radius，越往后逐渐
    // 变成 -radius..+radius，Compose 行数和模糊图层接近翻倍，正好表现为前几句顺、后面差。
    // current 上方只保留少量离场行，其余预算留给下方待唱行；临近尾部再把空余预算回填到上方。
    val baseRenderWindowRows = (if (containerHeightPx > 0) {
        containerHeightPx / estimatedRowHeightPx.coerceAtLeast(1) + NATIVE_RENDER_WINDOW_BUFFER_ROWS
    } else {
        NATIVE_INITIAL_RENDER_RADIUS_LINES
    } + 1).coerceAtMost(nativeSlots.size)
    val earliestActiveSlot = if (manualScrollActive || isUserDragging) {
        visualActiveIdx
    } else {
        timelineSnapshot.activeIndices.minOfOrNull(::slotForLine) ?: visualActiveIdx
    }
    // 只为当前 viewport 附近的并唱行扩容；异常超长 duration 可能让一个很早的行长期留在
    // activeIndices，若不设上限会把连续窗口一路拉成整首歌。超出上限的行本来已远离屏幕，
    // 这些旧句仍按演唱区间高亮，但不再把滚动窗口拉回已经经过的行。
    val activeBehindRows = (visualActiveIdx - earliestActiveSlot)
        .coerceIn(0, NATIVE_RENDER_WINDOW_MAX_ACTIVE_BEHIND_ROWS)
    val renderBehindRows = maxOf(NATIVE_RENDER_WINDOW_BEHIND_ROWS, activeBehindRows)
    // 正常顺播总数保持 base 不变；只有真实的多句重叠跨度更大时才按需扩一小段，
    // 同时至少留下几行待唱预算，不能为了优化把仍在唱的旧句从 composition 裁掉。
    val renderWindowRows = maxOf(
        baseRenderWindowRows,
        renderBehindRows + NATIVE_RENDER_WINDOW_MIN_AHEAD_ROWS + 1,
    ).coerceAtMost(nativeSlots.size)
    val preferredWindowStart = (visualActiveIdx - renderBehindRows).coerceAtLeast(0)
    val visibleEndIndex = (preferredWindowStart + renderWindowRows - 1).coerceAtMost(lastSlotIndex)
    val visibleStartIndex = (visibleEndIndex - renderWindowRows + 1).coerceAtLeast(0)
    // 手势监听器可能跨越多个渲染窗口。保留触点和周围各行当前的实际位置。
    val holdAtRow = rememberUpdatedState<(Int) -> Unit> { slotIndex ->
        val center = rowRenderCenterNow(slotIndex)
        cascade.hold(visibleStartIndex, visibleEndIndex, center, ::rowRenderCenterNow)
        lyricSeek = null
        placeManualScrollAt(center)
    }
    val playbackRate = (positionProvider as? LyricPlaybackPositionProvider)?.playbackSpeed
        ?.takeIf { it.isFinite() && it > 0f } ?: 1f
    val connected = remember(timelineCache, playbackRate) { timelineCache.connectedPhrases(playbackRate) }
    val inRun = connected[playbackActiveSlotIdx] ||
        (playbackActiveSlotIdx > 0 && connected[playbackActiveSlotIdx - 1])
    val tempo = if (inRun) maxOf(1.3f, playbackRate) else timelineCache.motionTempo(playbackActiveSlotIdx, playbackRate)
    LaunchedEffect(sessionKey, containerHeightPx, measuredRowCount) {
        if (initialLayoutSettled || containerHeightPx <= 0 || measuredRowCount <= 0) return@LaunchedEffect
        scrollPosition.snapTo(scrollTargetCenter)
        initialLayoutSettled = true
    }
    // 沿用旧版的单个 Animatable。媒体时钟只选句，滚动由 Compose 帧时钟独立跑到目标。
    LaunchedEffect(
        sessionKey, initialLayoutSettled, playbackActiveSlotIdx, scrollTargetCenter,
        timelineSnapshot.staggerAnchorSlotIndex, playbackDiscontinuity, alignRevision,
        motionPlaying, animationsEnabled, tempo, manualScrollActive, isUserDragging,
    ) {
        if (!initialLayoutSettled) return@LaunchedEffect
        val previous = follow.slot
        val previousTop = follow.top
        val jumped = playbackDiscontinuity != follow.sequence
        val align = alignRevision != follow.alignedRevision
        follow.sequence = playbackDiscontinuity
        follow.alignedRevision = alignRevision
        follow.slot = playbackActiveSlotIdx
        follow.top = scrollTargetCenter
        if (manualScrollActive || isUserDragging) {
            follow.velocity = 0f
            return@LaunchedEffect
        }
        val distance = playbackActiveSlotIdx - previous
        if (align || !motionPlaying || !animationsEnabled || kotlin.math.abs(distance) > baseRenderWindowRows) {
            follow.velocity = 0f
            cascade.clear()
            scrollPosition.snapTo(scrollTargetCenter)
            return@LaunchedEffect
        }
        if (distance == 0 && !jumped) {
            // 同一句上方的测量变化只平移基准，不让当前句先掉下去再滚回来。
            val delta = scrollTargetCenter - previousTop
            if (kotlin.math.abs(delta) > 0.5f) scrollPosition.snapTo(scrollPosition.value + delta)
        }
        val from = scrollPosition.value
        if (distance > 0 && !jumped && follow.openingReports < 6) {
            follow.openingReports++
            app.pipo.nativeapp.DiagnosticsLogStore.record(
                area = "lyrics", event = "scroll_follow",
                fields = mapOf(
                    "session" to sessionKey, "mediaMs" to previousTimelinePositionMs[0],
                    "fromSlot" to previous, "toSlot" to playbackActiveSlotIdx,
                    "previousTargetPx" to previousTop.roundToInt(), "centerPx" to from.roundToInt(),
                    "layerCenterPx" to follow.placedCenter.roundToInt(), "targetPx" to scrollTargetCenter.roundToInt(),
                ),
            )
        }
        if (jumped || distance < 0) {
            follow.velocity = 0f
            cascade.clear()
        }
        // 普通切句从离场行起算。对唱的两行保持同相，后续歌词依次跟进。
        val lastSinging = timelineSnapshot.staggerAnchorSlotIndex
        val anchor = if (lastSinging > playbackActiveSlotIdx) lastSinging else playbackActiveSlotIdx - 1
        val stagger = !jumped && distance >= 0 && scrollTargetCenter > from + 0.5f
        var lastCenter = from
        var lastFrameMs = SystemClock.uptimeMillis()
        scrollPosition.animateTo(
            targetValue = scrollTargetCenter,
            animationSpec = spring(
                dampingRatio = 1f,
                stiffness = NATIVE_AUTO_SCROLL_STIFFNESS * tempo * tempo,
                visibilityThreshold = 0.2f,
            ),
            initialVelocity = follow.velocity,
        ) {
            // 快速改目标时 Animatable 会取消前一次请求，保留取消前最后一帧的速度。
            follow.velocity = velocity
            val now = SystemClock.uptimeMillis()
            cascade.record(lastFrameMs, now, value - lastCenter, anchor, if (stagger) tempo else 0f)
            lastCenter = value
            lastFrameMs = now
        }
        follow.velocity = 0f
        cascade.finish()
    }

    val clockState = rememberNativeLyricClockMs(
        fallbackPositionMs = positionMs,
        positionProvider = positionProvider,
        isPlaying = motionPlaying,
        sessionKey = sessionKey,
        initialRawPositionMs = initialPositionMs,
    ) { clockMs, sequence, realign ->
        if (clockMs < previousTimelinePositionMs[0]) {
            // 回听时释放尚未开始的和声占位。顺播不触碰已有测量结果。
            companionRowHeights.keys.filter { slotIndex ->
                val slot = nativeSlots.getOrNull(slotIndex) as? NativeLyricSlot.Line
                slot != null && lines[slot.lineIndex].companionLines.any {
                    it.role == PipoLyricRole.Companion && clockMs < nativeLineMainStartMs(it)
                }
            }.forEach { companionRowHeights.remove(it) }
        }
        previousTimelinePositionMs[0] = clockMs
        if (sequence != playbackDiscontinuity) playbackDiscontinuity = sequence
        if (realign) alignRevision++
        val next = nativeTimelineSnapshot(lines, timelineCache, clockMs)
        if (timelineSnapshotState.value !== next) timelineSnapshotState.value = next
    }
    val rawPositionState = remember(clockState) { derivedStateOf { clockState.value.toLong() } }

    LaunchedEffect(sessionKey, manualHoldUntilMs, isUserDragging, isManualFlinging, manualScrollActive, lyricSeek) {
        if (!manualScrollActive || isUserDragging || isManualFlinging) return@LaunchedEffect
        val holdDeadline = manualHoldUntilMs
        val request = lyricSeek
        val waitMs = holdDeadline - SystemClock.elapsedRealtime()
        if (waitMs > 0L) delay(waitMs)
        fun browsingResumed(): Boolean =
            isUserDragging || manualFlingVelocity != 0f || manualHoldUntilMs != holdDeadline || lyricSeek !== request
        if (!browsingResumed() && manualScrollCenterPx.isFinite()) {
            // 选句和回位只由浏览层定位，渲染窗口沿着屏幕位置移动，避免先跳回原播放行。
            // 一次只追一个落点。定位中又切句时，交接后由自动跟随器从实际落点继续。
            val startCenter = manualScrollCenterPx
            val targetSlot = request?.slot ?: timelineSnapshotState.value.targetSlotIndex
            val startSlot = rowMetricsState.value.nearestRenderIndex(startCenter)
            // 跨多行时压缩延迟，防止行距被大幅拉开。向下回听时保持原有行距。
            val speed = if (animationsEnabled) maxOf(2.5f, (targetSlot - startSlot).toFloat()) else 0f
            var lastCenter = startCenter
            var lastFrameMs = SystemClock.uptimeMillis()
            if (cascade.hasHeldRows || kotlin.math.abs(rowMetricsState.value.renderTop(targetSlot) - startCenter) > 0.5f) {
                AnimationState(initialValue = 0f).animateTo(
                    targetValue = 1f,
                    animationSpec = nativeScrollFollowAnimationSpec(),
                ) {
                    if (browsingResumed()) {
                        cancelAnimation()
                    } else {
                        val target = rowMetricsState.value.renderTop(targetSlot)
                        val center = startCenter + (target - startCenter) * value
                        val now = SystemClock.uptimeMillis()
                        cascade.releaseHold(value)
                        cascade.record(lastFrameMs, now, center - lastCenter, startSlot, speed)
                        placeManualScrollAt(center)
                        lastCenter = center
                        lastFrameMs = now
                    }
                }
                if (browsingResumed()) return@LaunchedEffect
                cascade.finish()
            }
            if (request != null && !browsingResumed()) {
                // 播放端可能晚于手势确认。等到本次落点可见再交接，失败时也不会永久锁住列表。
                withTimeoutOrNull(NATIVE_SEEK_HANDOFF_TIMEOUT_MS) {
                    snapshotFlow {
                        playbackDiscontinuity != request.sequence ||
                            timelineSnapshotState.value.targetSlotIndex == request.slot ||
                            kotlin.math.abs(rawPositionState.value - request.targetMs) <= NATIVE_CLOCK_BACKSTEP_MS
                    }.first { it }
                }
            }
            if (browsingResumed()) return@LaunchedEffect
            val destination = timelineSnapshotState.value.targetSlotIndex
            val handoff = if (kotlin.math.abs(destination - targetSlot) > baseRenderWindowRows) {
                // 定位失败或期间发生了其它远跳，不能在已卸载的区间播放空白动画。
                rowMetricsState.value.renderTop(destination)
            } else manualScrollCenterPx
            scrollPosition.snapTo(baseForRenderCenter(handoff))
            if (browsingResumed()) return@LaunchedEffect
            lyricSeek = null
            manualHoldUntilMs = 0L
            manualScrollCenterPx = Float.NaN
            manualVisualSlotIdx = -1
        }
    }

    val previousLyricSlotIdx = if (hideRowsAboveAnchor && currentLineIdx > 0) {
        slotForLine(currentLineIdx - 1)
    } else {
        -1
    }
    fun isHiddenAboveAnchorSlot(slotIndex: Int): Boolean {
        if (slotIndex == previousLyricSlotIdx) return false
        return hideRowsAboveAnchor &&
            !manualScrollActive &&
            !isUserDragging &&
            slotIndex < layoutAnchorSlotIdx
    }
    var initialRevealReady by remember(sessionId) { mutableStateOf(false) }
    val initialWindowMeasured = if (initialRevealReady) true else if (containerHeightPx > 0 && nativeSlots.isNotEmpty()) {
        var ready = true
        for (slotIndex in visibleStartIndex..visibleEndIndex) {
            if (isHiddenAboveAnchorSlot(slotIndex)) continue
            if (!mainRowHeights.containsKey(slotIndex)) ready = false
            val slot = nativeSlots[slotIndex]
            if (slot is NativeLyricSlot.Line) {
                val line = lines[slot.lineIndex]
                if (
                    showTranslation &&
                    nativeHasStaticSubline(line) &&
                    (!transFullHeights.containsKey(slotIndex) || !transMaxHeights.containsKey(slotIndex))
                ) {
                    ready = false
                }
            }
        }
        ready
    } else {
        false
    }
    LaunchedEffect(
        sessionKey,
        initialLayoutSettled,
        initialWindowMeasured,
        showTranslation,
        animationsEnabled,
    ) {
        if (initialRevealReady) return@LaunchedEffect
        if (!initialLayoutSettled || !initialWindowMeasured) return@LaunchedEffect
        // Let the measure callbacks and the initial scroll snap land before the first visible frame.
        if (animationsEnabled) {
            withFrameNanos { }
            withFrameNanos { }
        }
        initialRevealReady = true
    }
    val initialRevealAlpha by animateFloatAsState(
        targetValue = if (initialRevealReady) 1f else 0f,
        animationSpec = tween(durationMillis = NATIVE_INITIAL_REVEAL_MS, easing = NATIVE_LINE_SWITCH_EASE),
        label = "nativeLyricInitialReveal",
    )
    val calibratedEnterProgress = when {
        animationsEnabled -> enterProgress * initialRevealAlpha
        initialRevealReady -> 1f
        else -> 0f
    }
    val effectsSettled = calibratedEnterProgress >= NATIVE_EFFECTS_ENABLE_ENTER_PROGRESS
    val interactionReady = initialRevealReady &&
        calibratedEnterProgress >= NATIVE_ROW_CLICK_ENTER_PROGRESS

    val manualAnchorState = rememberUpdatedState(anchorYPx)
    fun moveManualScrollBy(deltaPx: Float): Boolean {
        val requestedCenter = renderCenterNow() + deltaPx
        val metrics = rowMetricsState.value
        val nextCenter = nativeClampScrollCenter(
            current = requestedCenter,
            anchorY = manualAnchorState.value,
            totalHeight = metrics.totalRenderHeight,
            viewportHeight = containerHeightPx.toFloat(),
        )
        placeManualScrollAt(nextCenter)
        return nextCenter == requestedCenter
    }
    val lyricDragState = key(sessionKey) {
        rememberDraggableState { deltaPx -> moveManualScrollBy(-deltaPx) }
    }
    val flingDecay = remember(density) { splineBasedDecay<Float>(density) }
    val context = LocalView.current.context
    val minFlingVelocity = remember(context) { ViewConfiguration.get(context).scaledMinimumFlingVelocity }
    LaunchedEffect(sessionKey, manualFlingVelocity, interactionReady) {
        val velocity = manualFlingVelocity
        if (!interactionReady) {
            if (isUserDragging || velocity != 0f) {
                manualHoldUntilMs = SystemClock.elapsedRealtime() + NATIVE_MANUAL_HOLD_MS
                manualFlingVelocity = 0f
                isUserDragging = false
            }
            return@LaunchedEffect
        }
        if (velocity == 0f) return@LaunchedEffect
        var previousDistance = 0f
        AnimationState(initialValue = 0f, initialVelocity = velocity).animateDecay(flingDecay) {
            val delta = value - previousDistance
            previousDistance = value
            if (manualFlingVelocity != velocity || !moveManualScrollBy(delta)) cancelAnimation()
        }
        if (manualFlingVelocity == velocity) {
            // 停稳后才开始计时，避免自动跟随在惯性滚动中间接管。
            manualHoldUntilMs = SystemClock.elapsedRealtime() + NATIVE_MANUAL_HOLD_MS
            manualFlingVelocity = 0f
        }
    }

    val lineWidthAspectState = rememberUpdatedState(lineWidthAspect.coerceIn(0.2f, 1f))
    val sharedLineWidthPx = nativeLineWidthPx(
        containerWidthPx = containerWidthPx,
        horizontalPaddingPx = horizontalPaddingPx,
        compactWidthPx = compactWidthPx,
        aspect = lineWidthAspectState.value,
        currentLineScale = currentLineScale,
    )
    fun vocalLineWidthPx(line: PipoLyricLine): Float =
        if (line.role == PipoLyricRole.Primary && (timelineCache.hasOpposingSingers || line.hasOpposingCompanion())) {
            sharedLineWidthPx * NATIVE_DUET_LINE_WIDTH_FRACTION
        } else {
            sharedLineWidthPx
        }

    suspend fun warmPreparedLyricLine(
        line: PipoLyricLine,
        warmGlyphs: Boolean,
        budget: NativeLyricPrewarmBudget,
    ): Boolean {
        val widthPx = vocalLineWidthPx(line)
        val lineTextAlign = if (line.alignment == PipoLyricAlignment.End) TextAlign.End else TextAlign.Start
        val lineStyle = nativeLyricTextStyle(
            fontSize = lyricFontSize,
            lineHeight = lyricLineHeight,
            fontWeight = nativeAppleLyricFontWeight(line.text, lyricFontWeight),
            textAlign = lineTextAlign,
        )
        var didWork = nativePrewarmLyricLine(
            sourceLine = line,
            lineWidthPx = widthPx,
            style = lineStyle,
            textAlign = lineTextAlign,
            textMeasurer = prewarmTextMeasurer,
            glyphMeasurer = prewarmGlyphMeasurer,
            density = density,
            cache = lyricPlanCache,
            warmGlyphs = warmGlyphs,
            useNaturalSyllableWrap = useNaturalSyllableWrap,
            budget = budget,
        )
        line.companionLines
            .filter { it.role == PipoLyricRole.Companion }
            .forEach { companion ->
                val companionTextAlign = if (nativeCompanionAlignment(line, companion) == PipoLyricAlignment.End) {
                    TextAlign.End
                } else {
                    TextAlign.Start
                }
                val companionFontSize = lyricFontSize * if (useMobileAppleProfile) {
                    NATIVE_MOBILE_BG_FONT_SCALE
                } else {
                    NATIVE_BG_FONT_SCALE
                }
                val companionLineHeight = lyricLineHeight * if (useMobileAppleProfile) {
                    NATIVE_MOBILE_BG_LINE_HEIGHT_SCALE
                } else {
                    NATIVE_BG_LINE_HEIGHT_SCALE
                }
                val companionStyle = nativeLyricTextStyle(
                    fontSize = companionFontSize,
                    lineHeight = companionLineHeight,
                    fontWeight = nativeAppleLyricFontWeight(companion.text, FontWeight.Bold),
                    textAlign = companionTextAlign,
                )
                didWork = nativePrewarmLyricLine(
                    sourceLine = companion,
                    lineWidthPx = widthPx,
                    style = companionStyle,
                    textAlign = companionTextAlign,
                    textMeasurer = prewarmTextMeasurer,
                    glyphMeasurer = prewarmGlyphMeasurer,
                    density = density,
                    cache = lyricPlanCache,
                    warmGlyphs = warmGlyphs,
                    useNaturalSyllableWrap = useNaturalSyllableWrap,
                    budget = budget,
                ) || didWork
            }
        return didWork
    }

    suspend fun warmPreparedSlotRange(
        start: Int,
        endInclusive: Int,
        step: Int,
        linesPerFrame: Int,
        warmGlyphs: Boolean,
        budget: NativeLyricPrewarmBudget,
        shouldContinue: () -> Boolean = { true },
    ): Boolean {
        if (step == 0 || nativeSlots.isEmpty()) return true
        val safeLinesPerFrame = linesPerFrame.coerceAtLeast(1)
        var warmedThisFrame = 0
        var slotIndex = start
        while (
            slotIndex in 0..lastSlotIndex &&
            if (step > 0) slotIndex <= endInclusive else slotIndex >= endInclusive
        ) {
            if (!shouldContinue()) return false
            val slot = nativeSlots[slotIndex]
            if (slot is NativeLyricSlot.Line) {
                val line = lines[slot.lineIndex]
                if (warmPreparedLyricLine(line, warmGlyphs = warmGlyphs, budget = budget)) {
                    warmedThisFrame += 1
                    if (warmedThisFrame >= safeLinesPerFrame) {
                        warmedThisFrame = 0
                        budget.nextFrame()
                    }
                }
            }
            slotIndex += step
        }
        return true
    }

    val prewarmCenterState = rememberUpdatedState(visualActiveIdx)
    LaunchedEffect(
        sessionKey,
        sharedLineWidthPx.roundToInt(),
        lyricFontSize,
        lyricLineHeight,
        lyricFontWeight,
        initialRevealReady,
        motionPlaying,
        manualScrollActive,
        isUserDragging,
    ) {
        if (
            containerWidthPx <= 0 ||
            nativeSlots.isEmpty() ||
            !initialRevealReady ||
            !motionPlaying ||
            manualScrollActive ||
            isUserDragging
        ) {
            return@LaunchedEffect
        }
        // 只创建一个本曲 prewarm worker。旧 effect 把 visualActiveIdx 放在 key 里，
        // 每次切句都会取消正在预热的 20 帧工作；快句下永远做不完，新行只能
        // 在切句动画首帧同步 TextMeasurer。现在完成当前批次后立即追最新中心，
        // 不因句子变化取消已做的工作。
        var warmedCenter = -1
        snapshotFlow { prewarmCenterState.value.coerceIn(0, lastSlotIndex) }
            .distinctUntilChanged()
            .collect { emittedCenter ->
                var center = emittedCenter
                while (isActive) {
                    if (center == warmedCenter) return@collect
                    withFrameNanos { }
                    val budget = NativeLyricPrewarmBudget()
                    val forwardEnd = (center + NATIVE_PREWARM_AHEAD_ROWS).coerceAtMost(lastSlotIndex)
                    val backwardStart = (center - NATIVE_PREWARM_BEHIND_ROWS).coerceAtLeast(0)
                    // 先准备即将切入的几句及其字形，再处理远处排版；不让远端预取
                    // 抢占下一句首个动画帧所需的工作。
                    val glyphForwardEnd = (center + NATIVE_GLYPH_PREWARM_AHEAD_ROWS).coerceAtMost(lastSlotIndex)
                    val stillCurrentAfterGlyphs = warmPreparedSlotRange(
                        // 首次打开或跨窗口跳转时，当前句可能从未预热。缓存命中时直接跳过。
                        start = center,
                        endInclusive = glyphForwardEnd,
                        step = 1,
                        linesPerFrame = NATIVE_GLYPH_PREWARM_LINES_PER_FRAME,
                        warmGlyphs = true,
                        budget = budget,
                        shouldContinue = { prewarmCenterState.value == center },
                    )
                    val stillCurrentAfterForward = stillCurrentAfterGlyphs && warmPreparedSlotRange(
                        start = glyphForwardEnd + 1,
                        endInclusive = forwardEnd,
                        step = 1,
                        linesPerFrame = NATIVE_LIGHT_PREWARM_LINES_PER_FRAME,
                        warmGlyphs = false,
                        budget = budget,
                        shouldContinue = { prewarmCenterState.value == center },
                    )
                    val stillCurrentAfterBackward = stillCurrentAfterForward && warmPreparedSlotRange(
                        start = center - 1,
                        endInclusive = backwardStart,
                        step = -1,
                        linesPerFrame = NATIVE_LIGHT_PREWARM_LINES_PER_FRAME,
                        warmGlyphs = false,
                        budget = budget,
                        shouldContinue = { prewarmCenterState.value == center },
                    )
                    if (stillCurrentAfterBackward) {
                        warmedCenter = center
                        return@collect
                    }
                    // range 内短暂跳到别的中心再返回时，snapshotFlow 可能不会重新 emit 原值；
                    // 在同一批次追当前值，直到完成后才回到 flow 等待下一次边界变化。
                    center = prewarmCenterState.value.coerceIn(0, lastSlotIndex)
                }
            }
    }
    val topFadeSolidStop = (topFadeSolidEnd ?: if (showTranslation) 0.22f else 0.20f)
        .coerceIn(0f, 0.36f)
    val topFadePartialStop = topFadePartialEnd.coerceIn(0f, topFadeSolidStop)
    val topFadeTransparentStop = topFadeTransparentEnd.coerceIn(0f, topFadePartialStop)
    val topHardClipPx = if (useMobileAppleProfile) 0f else with(density) { topHardClipDp.toPx() }
    val bottomSolidStop = bottomFadeStart.coerceIn(0.60f, 0.96f)
    val bottomSoftStop = bottomFadeSoftEnd.coerceIn(bottomSolidStop, 0.99f)
    val mobileTopMaskStop = if (containerHeightPx > 0) {
        (with(density) { NATIVE_MOBILE_TOP_MASK_DP.dp.toPx() } / containerHeightPx.toFloat())
            .coerceIn(0.001f, 0.48f)
    } else {
        NATIVE_MOBILE_TOP_MASK_FALLBACK_RATIO
    }
    // 渐隐遮罩 Brush 只建一次（之前每帧 draw 都重新分配 colorStops 数组 + Brush）。
    val fadeMaskBrush = remember(
        useMobileAppleProfile,
        mobileTopMaskStop,
        topFadeTransparentStop,
        topFadePartialStop,
        topFadeSolidStop,
        bottomSolidStop,
        bottomSoftStop,
    ) {
        if (useMobileAppleProfile) {
            // Apple mobile: linear-gradient(180deg, transparent, #000 40px,
            // #000 50%, transparent)。旧版 8dp 硬裁会让上一句突然断掉。
            return@remember Brush.verticalGradient(
                colorStops = arrayOf(
                    0f to Color.Transparent,
                    mobileTopMaskStop to Color.Black,
                    0.5f to Color.Black,
                    1f to Color.Transparent,
                ),
            )
        }
        val topStops = if (topFadeSolidStop <= 0.001f) {
            arrayOf(0f to Color.Black)
        } else if (topFadeTransparentStop <= 0.001f) {
            arrayOf(
                0f to Color.Transparent,
                topFadePartialStop to Color.Black.copy(alpha = 0.38f),
                topFadeSolidStop to Color.Black,
            )
        } else {
            arrayOf(
                0f to Color.Transparent,
                topFadeTransparentStop to Color.Transparent,
                topFadePartialStop to Color.Black.copy(alpha = 0.38f),
                topFadeSolidStop to Color.Black,
            )
        }
        Brush.verticalGradient(
            colorStops = topStops + arrayOf(
                bottomSolidStop to Color.Black,
                bottomSoftStop to Color.Black.copy(alpha = 0.45f),
                1f to Color.Transparent,
            ),
        )
    }

    Box(
        modifier = modifier
            .onSizeChanged {
                containerWidthPx = it.width
                containerHeightPx = it.height
            }
            // 同时裁剪绘制与命中测试：锚点上方的行 offset 为负、布局上会伸出容器顶部，
            // 不裁剪的话这些（视觉上已被遮罩渐隐的）行会拦截容器外的点击 ——
            // 横屏里标题/翻译按钮点不动、反而触发歌词 seek 就是这个原因。
            .clipToBounds()
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                if (topHardClipPx > 0.5f) {
                    drawRect(
                        color = Color.Transparent,
                        size = androidx.compose.ui.geometry.Size(size.width, topHardClipPx),
                        blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
                    )
                }
                drawRect(
                    brush = fadeMaskBrush,
                    blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
                )
            }
            .then(
                if (interactionReady) {
                    Modifier.draggable(
                        state = lyricDragState,
                        orientation = Orientation.Vertical,
                        startDragImmediately = isManualFlinging,
                        onDragStarted = {
                            isUserDragging = true
                            manualFlingVelocity = 0f
                            pendingSeekIdx = -1
                            lyricSeek = null
                            cascade.clear()
                            // 用屏幕当前的位置接住拖动，包含正在进行的惯性位移。
                            placeManualScrollAt(renderCenterNow())
                        },
                        onDragStopped = stopped@ { velocity ->
                            // 切到后台已经取消了这次拖动，迟到的结束事件不能重新进入浏览。
                            if (!isUserDragging) return@stopped
                            manualHoldUntilMs = SystemClock.elapsedRealtime() + NATIVE_MANUAL_HOLD_MS
                            val maxFlingVelocity = containerHeightPx * NATIVE_MANUAL_FLING_MAX_VIEWPORTS_PER_SECOND
                            manualFlingVelocity = if (velocity.isFinite() && kotlin.math.abs(velocity) >= minFlingVelocity) {
                                (-velocity * NATIVE_MANUAL_FLING_VELOCITY_SCALE)
                                    .coerceIn(-maxFlingVelocity, maxFlingVelocity)
                            } else {
                                0f
                            }
                            isUserDragging = false
                        },
                    )
                } else {
                    Modifier
                },
            ),
    ) {
        // 渲染窗口按「虚拟行」裁剪（基于 visualActiveIdx），不再依赖每帧 rowY：
        // 用最小行高估算半径（高估行数→多渲染几行，保证滚动时不漏、不空白）。
        for (slotIndex in visibleStartIndex..visibleEndIndex) {
            if (isHiddenAboveAnchorSlot(slotIndex)) continue
            val slot = nativeSlots[slotIndex]
            when (slot) {
                is NativeLyricSlot.Line -> {
                    val idx = slot.lineIndex
                    val line = lines[idx]
                    key("line", slotIndex, line.startMs, line.text) {
                        val distance = kotlin.math.abs(slotIndex - visualActiveIdx)
                        val isManualInteraction = isUserDragging || manualScrollActive
                        val rowEnter = nativeRowEnterProgress(
                            calibratedEnterProgress,
                            if (isManualInteraction) 0 else distance,
                        )
                        val hasOpposingCompanion = remember(line) { line.hasOpposingCompanion() }
                        val hasIndependentVocalFocus = timelineCache.isDuetLine(idx) || hasOpposingCompanion
                        // 焦点可以先移动，重叠歌词仍保留自己的真实演唱区间。
                        val isCurrentLine = idx == currentLineIdx
                        val isSingingLine = idx in timelineSnapshot.activeIndices
                        val isActive = isSingingLine || (isCurrentLine && !isManualInteraction && !hasIndependentVocalFocus)
                        // 浏览中心只决定挂载哪些行。唱行的明暗和缩放由播放状态决定。
                        val isSelected = (manualScrollActive && idx == pendingSeekIdx) || slotIndex == lyricSeek?.slot
                        val isFocused = isSelected || when {
                            isManualInteraction || hasIndependentVocalFocus -> isSingingLine
                            else -> isCurrentLine
                        }
                        val hasAppleLineFocus = isActive || isSelected
                        val isPast = !isActive &&
                            timelineCache.isPast(idx, timelineSnapshot.pastCount)
                        // 移动端 Apple token 的 inactive blur 默认就是 0；关闭每个旧行的实时
                        // RenderEffect，避免切句同时创建/销毁多层 blur 造成闪帧和后半首掉帧。
                        val blurTarget = if (useMobileAppleProfile) {
                            0f
                        } else {
                            nativeLineBlur(
                                hasLineFocus = hasAppleLineFocus,
                                isFirstLine = idx == 0,
                                isUserInteracting = isManualInteraction,
                            )
                        }
                        val itemAlignment = if (line.alignment == PipoLyricAlignment.End) {
                            Alignment.TopEnd
                        } else {
                            Alignment.TopStart
                        }
                        val lineWidthPx = vocalLineWidthPx(line)
                        val lineWidthDp = with(density) { lineWidthPx.toDp() }
                        val rowWidthModifier = if (hasOpposingCompanion) {
                            Modifier.fillMaxWidth()
                        } else {
                            Modifier.width(lineWidthDp)
                        }
                        val focusAnchor = rowAnchor(slotIndex)
                        // 用相邻行的真实间距归一化，长句/多行歌词也能连续交接焦点。
                        val previousFocusAnchor = rowAnchor((slotIndex - 1).coerceAtLeast(0))
                        val nextFocusAnchor = rowAnchor((slotIndex + 1).coerceAtMost(lastSlotIndex))
                        // 点按与重叠演唱按各行状态渐亮，普通切句仍使用下方的滚动进度。
                        val selectedFocusProgress = animateFloatAsState(
                            targetValue = if (isFocused) 1f else 0f,
                            animationSpec = tween(NATIVE_LINE_COLOR_FADE_MS, easing = NATIVE_LINE_SWITCH_EASE),
                            label = "nativeLyricSelectedFocus",
                        )
                        // 左右主句对唱时各自点亮/缩放；同侧连续主句仍跟随滚动焦点。
                        // 普通行的大小和颜色仍共用滚动焦点进度。
                        // 只在 layer/draw 阶段读取，保持固定字形与逐行错峰，不逐帧重排。
                        val rowFocusProvider: () -> Float = {
                            if (isManualInteraction || isSelected || hasIndependentVocalFocus) {
                                selectedFocusProgress.value
                            } else {
                                val center = rowBaseScrollCenterNow(slotIndex)
                                val span = if (center < focusAnchor) {
                                    focusAnchor - previousFocusAnchor
                                } else {
                                    nextFocusAnchor - focusAnchor
                                }
                                val t = (1f - kotlin.math.abs(focusAnchor - center) / span.coerceAtLeast(1f))
                                    .coerceIn(0f, 1f)
                                t * t * (3f - 2f * t)
                            }
                        }
                        val rowVisibleForClick = interactionReady &&
                            rowEnter > NATIVE_ROW_CLICK_MIN_ALPHA
                        val seekToLine = rememberUpdatedState<() -> Unit> {
                            val seekTargetMs = LyricTiming.audioStartMs(line).coerceAtLeast(0L)
                            // 回调不随 pointerInput 的 key 重建，执行时读取最新的行与播放位置。
                            val snapshot = timelineSnapshotState.value
                            val now = rawPositionState.value
                            // 焦点可能已提前移到下一行，此时仍在唱的上一句也不应被误回播。
                            // 更早的重叠尾音不影响主动回听。
                            val previewingNext = snapshot.currentLineIndex == idx + 1 &&
                                idx in snapshot.activeIndices && now < nativeLineMainStartMs(lines[idx + 1])
                            val shouldSeekPlayer = seekTargetMs > now ||
                                (idx != snapshot.currentLineIndex && !previewingNext)
                            pendingSeekIdx = -1
                            pendingSeekUntilMs = 0L
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            manualHoldUntilMs = 0L
                            isUserDragging = false
                            manualFlingVelocity = 0f
                            holdAtRow.value(slotIndex)
                            lyricSeek = if (shouldSeekPlayer) {
                                NativeLyricSeek(slotIndex, seekTargetMs, playbackDiscontinuity)
                            } else null
                            if (shouldSeekPlayer) onSeekToMs(seekTargetMs)
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = horizontalPadding)
                                .offset { rowOffset(slotIndex) },
                            contentAlignment = itemAlignment,
                        ) {
                            Box(
                                modifier = rowWidthModifier
                                    .then(
                                        if (rowVisibleForClick) {
                                            Modifier.semantics(mergeDescendants = true) {
                                                contentDescription = line.text
                                                onClick(label = "跳到此句") {
                                                    seekToLine.value()
                                                    true
                                                }
                                            }.pointerInput(line.startMs, line.text) {
                                                detectTapGestures(
                                                    onTap = {
                                                        val nowMs = SystemClock.elapsedRealtime()
                                                        if (pendingSeekIdx == idx && nowMs <= pendingSeekUntilMs) {
                                                            // 两段确认窗口内，原本的“未来行”可能已经变成当前行。
                                                            // 此时再跳到行首会让播放器和歌词一起倒退；当前行只恢复
                                                            // 自动跟随，不再向后 seek。未来行跳过前奏、旧行回听不受影响。
                                                            seekToLine.value()
                                                        } else {
                                                            pendingSeekIdx = idx
                                                            pendingSeekUntilMs = nowMs + NATIVE_TAP_CONFIRM_WINDOW_MS
                                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                            // 保留二次确认窗口。顺播只短暂停住命中区，手动翻词时仍留足选句时间。
                                                            val holdUntil = if (manualScrollCenterPx.isFinite() && manualHoldUntilMs > nowMs) {
                                                                pendingSeekUntilMs
                                                            } else {
                                                                nowMs + ViewConfiguration.getDoubleTapTimeout()
                                                            }
                                                            holdAtRow.value(slotIndex)
                                                            manualHoldUntilMs = maxOf(manualHoldUntilMs, holdUntil)
                                                            gestureScope.launch {
                                                                delay(NATIVE_TAP_CONFIRM_WINDOW_MS)
                                                                if (
                                                                    pendingSeekIdx == idx &&
                                                                    SystemClock.elapsedRealtime() >= pendingSeekUntilMs
                                                                ) {
                                                                    pendingSeekIdx = -1
                                                                }
                                                            }
                                                        }
                                                    },
                                                )
                                            }
                                        } else {
                                            Modifier
                                        },
                                    ),
                                contentAlignment = itemAlignment,
                            ) {
                                NativeAmllLyricRow(
                                    line = line,
                                    isActive = isActive,
                                    isFocused = isFocused,
                                    isPast = isPast,
                                    timeState = rawPositionState,
                                    clockState = clockState,
                                    fg = fg,
                                    fgUnsung = fgUnsung,
                                    transProgress = transProgress,
                                    enterAlpha = rowEnter,
                                    onMainHeight = { h -> if (mainRowHeights[slotIndex] != h) mainRowHeights[slotIndex] = h },
                                    onCompanionHeight = { h ->
                                        if ((companionRowHeights[slotIndex] ?: 0) != h) {
                                            if (h == 0) companionRowHeights.remove(slotIndex)
                                            else companionRowHeights[slotIndex] = h
                                        }
                                    },
                                    onTransFullHeight = { h -> if (transFullHeights[slotIndex] != h) transFullHeights[slotIndex] = h },
                                    onTransMaxHeight = { h -> if (transMaxHeights[slotIndex] != h) transMaxHeights[slotIndex] = h },
                                    rowMinHeight = rowMinHeight,
                                    targetBlur = blurTarget,
                                    isUserInteracting = isManualInteraction,
                                    fontSize = lyricFontSize,
                                    lineHeight = lyricLineHeight,
                                    fontWeight = lyricFontWeight,
                                    verticalPadding = rowVerticalPadding,
                                    lineWidthPx = lineWidthPx,
                                    hasOpposingCompanion = hasOpposingCompanion,
                                    effectsEnabled = effectsSettled,
                                    currentLineScale = currentLineScale,
                                    rowScaleProvider = rowFocusProvider,
                                    // 切句近邻与重叠人声跟随同一焦点渐变，远处静态行不逐帧重绘。
                                    lineColorFocusProvider = rowFocusProvider.takeIf {
                                        !isManualInteraction &&
                                            (distance <= NATIVE_LINE_COLOR_RENDER_RADIUS_SLOTS || isActive)
                                    },
                                    useMobileAppleProfile = useMobileAppleProfile,
                                    useNaturalSyllableWrap = useNaturalSyllableWrap,
                                    planCache = lyricPlanCache,
                                )
                            }
                        }
                    }
                }

                is NativeLyricSlot.Interlude -> {
                    key("interlude", slotIndex, slot.startMs, slot.endMs) {
                        val distance = kotlin.math.abs(slotIndex - visualActiveIdx)
                        val rowEnter = nativeRowEnterProgress(
                            calibratedEnterProgress,
                            if (isUserDragging || manualScrollActive) 0 else distance,
                        )
                        val nextLine = lines[slot.nextLineIndex.coerceIn(lines.indices)]
                        val alignEnd = nextLine.alignment == PipoLyricAlignment.End
                        val itemAlignment = if (alignEnd) Alignment.TopEnd else Alignment.TopStart
                        val lineWidthPx = sharedLineWidthPx
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = horizontalPadding)
                                .offset { rowOffset(slotIndex) },
                            contentAlignment = itemAlignment,
                        ) {
                            Box(
                                modifier = Modifier.width(with(density) { lineWidthPx.toDp() }),
                                contentAlignment = if (alignEnd) Alignment.TopEnd else Alignment.TopStart,
                            ) {
                                NativeInterludeRow(
                                    interlude = slot,
                                    isCurrent = slotIndex == playbackActiveSlotIdx && currentLineIdx < 0,
                                    isPast = slotIndex < playbackActiveSlotIdx,
                                    clockState = clockState,
                                    color = fg,
                                    enterAlpha = rowEnter,
                                    onMainHeight = { h -> if (mainRowHeights[slotIndex] != h) mainRowHeights[slotIndex] = h },
                                    fontSize = lyricFontSize,
                                    alignEnd = alignEnd,
                                    currentLinePaddingEm = if (useMobileAppleProfile) {
                                        0f
                                    } else {
                                        NATIVE_DESKTOP_CURRENT_LINE_PADDING_EM
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NativeInterludeRow(
    interlude: NativeLyricSlot.Interlude,
    isCurrent: Boolean,
    isPast: Boolean,
    clockState: State<Float>,
    color: Color,
    enterAlpha: Float,
    onMainHeight: (Int) -> Unit,
    fontSize: TextUnit,
    alignEnd: Boolean,
    currentLinePaddingEm: Float,
) {
    val density = LocalDensity.current
    val currentLineLayoutProgress by animateFloatAsState(
        targetValue = if (isCurrent || isPast) 1f else 0f,
        animationSpec = tween(
            durationMillis = NATIVE_LINE_GEOMETRY_SWITCH_MS,
            easing = NATIVE_CSS_DEFAULT_EASE,
        ),
        label = "nativeInterludeCurrentPadding",
    )
    val fontPx = with(density) { fontSize.toPx() }
    val dotSizePx = nativeInterludeDotSizePx(fontPx)
    val dotGapPx = dotSizePx * NATIVE_INTERLUDE_DOT_GAP_RATIO
    val dotsGroupWidthPx = dotSizePx * NATIVE_INTERLUDE_DOT_COUNT +
        dotGapPx * (NATIVE_INTERLUDE_DOT_COUNT - 1f)
    val dotCanvasSizePx = dotSizePx * NATIVE_INTERLUDE_MAX_SCALE
    val dotsCanvasWidthPx = dotsGroupWidthPx * NATIVE_INTERLUDE_MAX_SCALE
    val topMarginPx = fontPx * NATIVE_INTERLUDE_TOP_MARGIN_EM
    val currentPaddingPx = fontPx * currentLinePaddingEm * currentLineLayoutProgress
    val expandedHeightPx = (topMarginPx + dotCanvasSizePx + currentPaddingPx * 2f)
        .roundToInt()
        .coerceAtLeast(1)
    val dotSizeDp = with(density) { dotSizePx.toDp() }
    val dotCanvasSizeDp = with(density) { dotCanvasSizePx.toDp() }
    val dotGapDp = with(density) { dotGapPx.toDp() }
    val dotsWidthDp = with(density) { dotsCanvasWidthPx.toDp() }

    Layout(
        modifier = Modifier
            .fillMaxWidth()
            .clipToBounds()
            .graphicsLayer {
                alpha = enterAlpha
            },
        content = {
            NativeInterludeDots(
                interlude = interlude,
                clockState = clockState,
                offsetMs = 0L,
                color = color,
                dotSize = dotSizeDp,
                dotGap = dotGapDp,
                width = dotsWidthDp,
                height = dotCanvasSizeDp,
                alignEnd = alignEnd,
            )
        },
    ) { measurables, constraints ->
        val dotPlaceable = measurables[0].measure(constraints.copy(minWidth = 0, minHeight = 0))
        val rowHeight = expandedHeightPx
        onMainHeight(rowHeight)
        val width = constraints.maxWidth
        layout(width, rowHeight) {
            val x = if (alignEnd) {
                width - dotPlaceable.width
            } else {
                0
            }.coerceAtLeast(0)
            val y = (topMarginPx + currentPaddingPx).roundToInt().coerceAtLeast(0)
            dotPlaceable.place(x, y)
        }
    }
}

@Composable
private fun NativeAmllLyricRow(
    line: PipoLyricLine,
    isActive: Boolean,
    isFocused: Boolean,
    isPast: Boolean,
    timeState: State<Long>,
    clockState: State<Float>,
    fg: Color,
    fgUnsung: Color,
    transProgress: Float,
    enterAlpha: Float,
    onMainHeight: (Int) -> Unit,
    onCompanionHeight: (Int) -> Unit,
    onTransFullHeight: (Int) -> Unit,
    onTransMaxHeight: (Int) -> Unit,
    rowMinHeight: Dp,
    targetBlur: Float,
    isUserInteracting: Boolean,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    fontWeight: FontWeight,
    verticalPadding: Dp,
    lineWidthPx: Float,
    hasOpposingCompanion: Boolean,
    effectsEnabled: Boolean,
    currentLineScale: Float,
    rowScaleProvider: () -> Float,
    lineColorFocusProvider: (() -> Float)?,
    useMobileAppleProfile: Boolean,
    useNaturalSyllableWrap: Boolean,
    planCache: NativeLyricPlanCache,
) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    // Companion 是按独立时间轴唱亮的和声；罗马音和翻译仍使用各自的展开动画。
    val backgroundVocals = remember(line) { line.companionLines.filter { it.role == PipoLyricRole.Companion } }
    // 罗马音排在翻译之前：主词 → 罗马音 → 翻译，对齐 AMLL / Apple 的子行顺序。
    val translations = remember(line) {
        line.companionLines
            .filter { it.role == PipoLyricRole.Translation || it.role == PipoLyricRole.Romaji }
            .sortedBy { if (it.role == PipoLyricRole.Romaji) 0 else 1 }
    }
    // Apple Web: componentDidLoad() 会在当前行上直接 manageAnimations(true)，不会因为
    // 容器刚入场就把这一整行的扫色/慢词锁死。这里仅阻止 true->false 在激活期回落；
    // false->true 仍允许补上，避免开屏或 seek 后当前行完全看不到慢词。
    var rowEffectsEnabled by remember(line) { mutableStateOf(effectsEnabled || isActive) }
    LaunchedEffect(line, effectsEnabled, isActive) {
        if ((effectsEnabled || isActive) && !rowEffectsEnabled) {
            rowEffectsEnabled = true
        } else if (!isActive && rowEffectsEnabled != effectsEnabled) {
            rowEffectsEnabled = effectsEnabled
        }
    }
    val rowBlur = animateFloatAsState(
        targetValue = if (!effectsEnabled) 0f else targetBlur,
        animationSpec = tween(durationMillis = NATIVE_BLUR_TRANSITION_MS, easing = LinearEasing),
        label = "nativeLyricRowBlur",
    )
    val itemAlignment = if (line.alignment == PipoLyricAlignment.End) Alignment.End else Alignment.Start
    val pivotX = itemAlignment.align(0, 1, LocalLayoutDirection.current).toFloat()
    val textAlign = if (line.alignment == PipoLyricAlignment.End) TextAlign.End else TextAlign.Start
    val effectiveMainFontWeight = nativeAppleLyricFontWeight(line.text, fontWeight)
    val mainTextStyle = nativeLyricTextStyle(fontSize, lineHeight, effectiveMainFontWeight, textAlign)
    val mainPreparedKey = remember(line, lineWidthPx, mainTextStyle, textAlign, useNaturalSyllableWrap) {
        nativePreparedLyricKey(line, lineWidthPx, mainTextStyle, textAlign, useNaturalSyllableWrap)
    }
    val mainPrepared = planCache.get(mainPreparedKey)
    val displayLine = remember(
        line,
        lineWidthPx,
        mainTextStyle,
        textMeasurer,
        mainPrepared,
        useNaturalSyllableWrap,
    ) {
        mainPrepared?.displayLine ?: nativeDisplayLyricLine(
            line = nativeAppleDisplayTimedLine(line),
            containerWidthPx = lineWidthPx,
            style = mainTextStyle,
            textMeasurer = textMeasurer,
            useNaturalSyllableWrap = useNaturalSyllableWrap,
        ).also { planCache.putDisplay(mainPreparedKey, it) }
    }
    val preparedTimedPlan = mainPrepared?.timedPlan
    // 行距全部放在顶部（=4×verticalPadding；移动端 7.75×4=31dp），底部不留白：
    // 译文紧贴主歌词，且收起时尾部无空白会被 clip 透出。
    val rowTopPadPx = with(LocalDensity.current) { (verticalPadding * 4).roundToPx() }
    val rowMinHeightPx = with(LocalDensity.current) { rowMinHeight.roundToPx() }
    val backgroundVocalTopMargin = if (useMobileAppleProfile) {
        NATIVE_MOBILE_BG_MARGIN_TOP_DP.dp
    } else with(density) {
        (fontSize.toPx() * NATIVE_BG_MARGIN_TOP_EM).toDp()
    }
    val translationMaxHeightPx = with(density) {
        (if (useMobileAppleProfile) {
            NATIVE_SUBLINE_MAX_HEIGHT_WEB_PX.dp.toPx()
        } else {
            fontSize.toPx() * (NATIVE_SUBLINE_MAX_HEIGHT_WEB_PX / NATIVE_APPLE_WEB_LINE_FONT_PX)
        })
            .roundToInt()
            .coerceAtLeast(1)
    }
    val translationBottomGapPx = with(density) {
        (fontSize.toPx() * NATIVE_SUBLINE_BOTTOM_GAP_EM)
            .roundToInt()
            .coerceAtLeast(0)
    }
    val transMaxHeightPx = translationMaxHeightPx * translations.size
    val rowScale = {
        nativeRowScale(
            rowScaleProvider().coerceIn(0f, NATIVE_LINE_TRANSFORM_PROGRESS_MAX),
            currentLineScale,
        )
    }
    val mainSideModifier = if (hasOpposingCompanion) {
        Modifier.graphicsLayer {
            scaleX = rowScale()
            transformOrigin = TransformOrigin(pivotX, 0.5f)
        }
    } else {
        Modifier
    }
    // 主词、译文、和声按显示顺序测量；主词的高度独立更新滚动锚点。
    Layout(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                val scale = rowScale()
                alpha = enterAlpha
                scaleX = if (hasOpposingCompanion) 1f else scale
                scaleY = scale
                transformOrigin = TransformOrigin(pivotX, 0.5f)
                clip = false
                val blurPx = with(density) { rowBlur.value.dp.toPx() }
                renderEffect = if (blurPx > 0.05f) {
                    BlurEffect(blurPx, blurPx, TileMode.Decal)
                } else {
                    null
                }
            },
        content = {
            Box(
                modifier = mainSideModifier.fillMaxWidth(),
                contentAlignment = if (itemAlignment == Alignment.End) Alignment.TopEnd else Alignment.TopStart,
            ) {
                NativeAmllLyricText(
                    line = displayLine,
                    sourceLine = line,
                    // 所有时间区间仍 active 的句子都保留各自 TimeGroup；重叠主唱/对唱不会因
                    // 另一句成为滚动 current 而提前停止扫色、上浮或慢词光晕。
                    isActive = isActive,
                    isFocused = isFocused,
                    isPast = isPast,
                    timeState = timeState,
                    clockState = if (line.chars.isNotEmpty() || isActive) clockState else null,
                    fg = fg,
                    fgUnsung = fgUnsung,
                    lineColorFocusProvider = lineColorFocusProvider,
                    isBrowsing = isUserInteracting,
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    fontWeight = effectiveMainFontWeight,
                    textAlign = textAlign,
                    effectsEnabled = rowEffectsEnabled,
                    // 列表可预滚，逐词扫色只读媒体时间。
                    wordTimelineOffsetMs = 0L,
                    useMobileAppleProfile = useMobileAppleProfile,
                    preparedPlan = preparedTimedPlan,
                    preparedKey = mainPreparedKey,
                    planCache = planCache,
                )
            }

            // 主唱译文按真实换行高度展开。Apple Web 的 50px 只适合单行副文本；
            // Android 窄屏上的长译文会换成多行，因此展开上限至少要覆盖完整测量高度，
            // 否则超出的文字仍会绘制到下一句区域，而 rowMetrics 却没有为它预留空间。
            if (translations.isNotEmpty()) {
                Layout(
                    modifier = mainSideModifier
                        .fillMaxWidth()
                        .clipToBounds(),
                    content = {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(0.dp),
                        ) {
                            translations.forEach { translation ->
                                key("sub", translation.role, translation.startMs, translation.text) {
                                    NativeAmllTranslationLine(
                                        translation = translation,
                                        hostLine = line,
                                        timeState = timeState,
                                        clockState = clockState,
                                        progress = transProgress,
                                        itemAlignment = itemAlignment,
                                        textAlign = textAlign,
                                        fg = fg,
                                        fgUnsung = fgUnsung,
                                        fontSize = fontSize,
                                        lineHeight = lineHeight,
                                        isBrowsing = isUserInteracting,
                                        useMobileAppleProfile = useMobileAppleProfile,
                                    )
                                }
                            }
                        }
                    },
                ) { translationMeasurables, translationConstraints ->
                    val translationPlaceable = translationMeasurables.single().measure(
                        translationConstraints.copy(minHeight = 0),
                    )
                    val fullContentHeight = translationPlaceable.height
                    val fullHeight = if (fullContentHeight > 0) {
                        fullContentHeight + translationBottomGapPx
                    } else {
                        0
                    }
                    val revealMaxHeight = if (fullHeight > 0) {
                        maxOf(transMaxHeightPx + translationBottomGapPx, fullHeight)
                    } else {
                        0
                    }
                    onTransFullHeight(fullHeight)
                    onTransMaxHeight(revealMaxHeight)
                    val visibleHeight = nativeAppleSublineCollapsedHeight(
                        fullHeightPx = fullHeight,
                        maxHeightPx = revealMaxHeight,
                        progress = transProgress,
                    )
                    layout(translationPlaceable.width, visibleHeight) {
                        translationPlaceable.place(0, 0)
                    }
                }
            }

            Column(modifier = Modifier.fillMaxWidth()) {
                val lineWidthDp = with(density) { lineWidthPx.toDp() }
                backgroundVocals.forEachIndexed { bgIndex, companion ->
                    key("bg", bgIndex, companion.startMs, companion.text) {
                        val side = nativeCompanionAlignment(line, companion)
                        val companionAlignment = if (side == PipoLyricAlignment.End) Alignment.End else Alignment.Start
                        NativeAmllCompanionLine(
                            companion = companion,
                            companionAlignment = companionAlignment,
                            modifier = Modifier.align(companionAlignment).width(lineWidthDp),
                            timeState = timeState,
                            clockState = clockState,
                            fg = fg,
                            fgUnsung = fgUnsung,
                            fontSize = fontSize,
                            lineHeight = lineHeight,
                            lineWidthPx = lineWidthPx,
                            topMargin = if (bgIndex == 0) backgroundVocalTopMargin else 0.dp,
                            lineColorFocusProvider = if (side == line.alignment) lineColorFocusProvider else null,
                            horizontalScaleProvider = if (hasOpposingCompanion) rowScale else null,
                            effectsEnabled = rowEffectsEnabled,
                            supplementaryProgress = transProgress,
                            isBrowsing = isUserInteracting,
                            useMobileAppleProfile = useMobileAppleProfile,
                            useNaturalSyllableWrap = useNaturalSyllableWrap,
                            planCache = planCache,
                        )
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val mainWidth = lineWidthPx.roundToInt().coerceIn(0, constraints.maxWidth)
        val mainMaxHeight = (constraints.maxHeight - rowTopPadPx).coerceAtLeast(0)
        val mainMinHeight = (rowMinHeightPx - rowTopPadPx).coerceIn(0, mainMaxHeight)
        val mainConstraints = constraints.copy(minWidth = mainWidth, maxWidth = mainWidth)
        val mainPlaceable = measurables[0].measure(
            mainConstraints.copy(minHeight = mainMinHeight, maxHeight = mainMaxHeight),
        )
        val baseMainHeight = rowTopPadPx + mainPlaceable.height
        val transPlaceable = if (translations.isNotEmpty()) {
            measurables[1].measure(mainConstraints.copy(minHeight = 0))
        } else {
            onTransFullHeight(0)
            onTransMaxHeight(0)
            null
        }
        val companionY = baseMainHeight + (transPlaceable?.height ?: 0)
        val companionPlaceable = measurables.last().measure(
            constraints.copy(minHeight = 0, maxHeight = mainMaxHeight - mainPlaceable.height),
        )
        onMainHeight(baseMainHeight)
        onCompanionHeight(companionPlaceable.height)
        val width = constraints.maxWidth
        val mainX = itemAlignment.align(mainPlaceable.width, width, layoutDirection)
        layout(width, companionY + companionPlaceable.height) {
            mainPlaceable.place(mainX, rowTopPadPx)
            transPlaceable?.place(mainX, baseMainHeight)
            companionPlaceable.place(0, companionY)
        }
    }
}

@Composable
private fun NativeAmllCompanionLine(
    companion: PipoLyricLine,
    companionAlignment: Alignment.Horizontal,
    modifier: Modifier,
    timeState: State<Long>,
    clockState: State<Float>,
    fg: Color,
    fgUnsung: Color,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    lineWidthPx: Float,
    topMargin: Dp,
    lineColorFocusProvider: (() -> Float)?,
    horizontalScaleProvider: (() -> Float)?,
    effectsEnabled: Boolean,
    supplementaryProgress: Float,
    isBrowsing: Boolean,
    useMobileAppleProfile: Boolean,
    useNaturalSyllableWrap: Boolean,
    planCache: NativeLyricPlanCache,
) {
    val textMeasurer = rememberTextMeasurer()
    val vocalStartMs = remember(companion) { nativeLineMainStartMs(companion) }
    val vocalEndMs = remember(companion) { nativeLineMainEndMs(companion) }
    val vocalActive by remember(vocalStartMs, vocalEndMs, clockState) {
        derivedStateOf { clockState.value.toLong() in vocalStartMs..vocalEndMs }
    }
    val vocalPast by remember(vocalEndMs, clockState) {
        derivedStateOf { clockState.value.toLong() > vocalEndMs }
    }
    // 副词在自己的首词前展开，唱完保留高度。拖进度或重新挂载时直接用当前时间还原。
    val expandProgress = remember(vocalStartMs, clockState) {
        derivedStateOf {
            val progress = ((clockState.value - vocalStartMs + NATIVE_BG_EXPAND_MS) / NATIVE_BG_EXPAND_MS)
                .coerceIn(0f, 1f)
            NATIVE_LINE_SWITCH_EASE.transform(progress)
        }
    }
    // 提前展开仅影响占位，扫色仍读真实播放时间。
    val wordTimelineOffsetMs = 0L
    val companionTextAlign = if (companionAlignment == Alignment.End) TextAlign.End else TextAlign.Start
    val boxAlignment = if (companionAlignment == Alignment.End) Alignment.CenterEnd else Alignment.CenterStart
    val pivotX = companionAlignment.align(0, 1, LocalLayoutDirection.current).toFloat()
    val companionSupplementaries = remember(companion) {
        companion.companionLines
            .filter { it.role == PipoLyricRole.Translation || it.role == PipoLyricRole.Romaji }
            .sortedBy { if (it.role == PipoLyricRole.Romaji) 0 else 1 }
    }
    val companionFontSize = fontSize * if (useMobileAppleProfile) {
        NATIVE_MOBILE_BG_FONT_SCALE
    } else {
        NATIVE_BG_FONT_SCALE
    }
    val companionLineHeight = lineHeight * if (useMobileAppleProfile) {
        NATIVE_MOBILE_BG_LINE_HEIGHT_SCALE
    } else {
        NATIVE_BG_LINE_HEIGHT_SCALE
    }
    val companionFontWeight = nativeAppleLyricFontWeight(companion.text, FontWeight.Bold)
    val companionStyle = nativeLyricTextStyle(
        fontSize = companionFontSize,
        lineHeight = companionLineHeight,
        fontWeight = companionFontWeight,
        textAlign = companionTextAlign,
    )
    val companionPreparedKey = remember(
        companion,
        lineWidthPx,
        companionStyle,
        companionTextAlign,
        useNaturalSyllableWrap,
    ) {
        nativePreparedLyricKey(companion, lineWidthPx, companionStyle, companionTextAlign, useNaturalSyllableWrap)
    }
    val companionPrepared = planCache.get(companionPreparedKey)
    val displayCompanion = remember(
        companion,
        lineWidthPx,
        companionStyle,
        textMeasurer,
        companionPrepared,
        useNaturalSyllableWrap,
    ) {
        companionPrepared?.displayLine ?: nativeDisplayLyricLine(
            line = nativeAppleDisplayTimedLine(companion),
            containerWidthPx = lineWidthPx,
            style = companionStyle,
            textMeasurer = textMeasurer,
            useNaturalSyllableWrap = useNaturalSyllableWrap,
        ).also { planCache.putDisplay(companionPreparedKey, it) }
    }
    val preparedTimedPlan = companionPrepared?.timedPlan
    Box(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                clip = true
                alpha = expandProgress.value
                scaleX = horizontalScaleProvider?.invoke() ?: 1f
                transformOrigin = TransformOrigin(pivotX, 0.5f)
            }
            .nativeBackgroundVocalReveal(progress = expandProgress)
            .padding(top = topMargin),
        contentAlignment = boxAlignment,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = companionAlignment,
        ) {
            NativeAmllLyricText(
                line = displayCompanion,
                sourceLine = companion,
                // 已显示的和声按自身 timing 逐字唱亮，唱完后仍保留文字和占位。
                isActive = vocalActive,
                isPast = vocalPast,
                timeState = timeState,
                clockState = if (companion.chars.isNotEmpty()) clockState else null,
                fg = fg,
                fgUnsung = fgUnsung,
                lineColorFocusProvider = lineColorFocusProvider,
                fontSize = companionFontSize,
                lineHeight = companionLineHeight,
                fontWeight = companionFontWeight,
                textAlign = companionTextAlign,
                isBackgroundVocal = true,
                effectsEnabled = effectsEnabled,
                isBrowsing = isBrowsing,
                wordTimelineOffsetMs = wordTimelineOffsetMs,
                useMobileAppleProfile = useMobileAppleProfile,
                preparedPlan = preparedTimedPlan,
                preparedKey = companionPreparedKey,
                planCache = planCache,
            )
            // AMLL 允许 x-bg 自身带翻译 / 音译；它们跟副词一起显示，
            // 而不是误挂到主唱的小字行或在解析层被丢掉。
            if (companionSupplementaries.isNotEmpty()) {
                val progress = supplementaryProgress.coerceIn(0f, 1f)
                Layout(
                    // 这里的 clip 只服务于“翻译开关的高度展开”，不参与逐词位移；
                    // 否则 Layout 虽然报告 0 高，子节点仍可以绘制到父边界外，关闭翻译时会漏出。
                    modifier = Modifier
                        .fillMaxWidth()
                        .clipToBounds(),
                    content = {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            companionSupplementaries.forEach { supplementary ->
                                NativeAmllTranslationLine(
                                    translation = supplementary,
                                    hostLine = companion,
                                    timeState = timeState,
                                    clockState = clockState,
                                    progress = progress,
                                    itemAlignment = companionAlignment,
                                    textAlign = companionTextAlign,
                                    fg = fg,
                                    fgUnsung = fgUnsung,
                                    fontSize = companionFontSize,
                                    lineHeight = companionLineHeight,
                                    isBrowsing = isBrowsing,
                                    useMobileAppleProfile = useMobileAppleProfile,
                                )
                            }
                        }
                    },
                ) { measurables, constraints ->
                    val placeable = measurables.single().measure(constraints)
                    val visibleHeight = (placeable.height * progress).roundToInt()
                    layout(placeable.width, visibleHeight) {
                        placeable.place(0, 0)
                    }
                }
            }
        }
    }
}

private fun Modifier.nativeBackgroundVocalReveal(
    progress: State<Float>,
): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val fraction = progress.value.coerceIn(0f, 1f)
    val visibleHeight = (placeable.height * fraction).roundToInt()
    val risePx = ((1f - fraction) * 4.dp.toPx()).roundToInt()
    layout(placeable.width, visibleHeight) {
        if (visibleHeight > 0) placeable.placeRelative(0, -risePx)
    }
}

@Composable
private fun NativeAmllTranslationLine(
    translation: PipoLyricLine,
    hostLine: PipoLyricLine,
    timeState: State<Long>,
    clockState: State<Float>,
    progress: Float,
    itemAlignment: Alignment.Horizontal,
    textAlign: TextAlign,
    fg: Color,
    fgUnsung: Color,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    isBrowsing: Boolean,
    useMobileAppleProfile: Boolean,
) {
    val density = LocalDensity.current
    val isSupplementary = translation.role == PipoLyricRole.Romaji
    val sublineFontScale = if (isSupplementary) {
        if (useMobileAppleProfile) NATIVE_MOBILE_SUPPLEMENTARY_FONT_SCALE else NATIVE_SUPPLEMENTARY_FONT_SCALE
    } else {
        if (useMobileAppleProfile) NATIVE_MOBILE_SUBLINE_FONT_SCALE else NATIVE_SUBLINE_FONT_SCALE
    }
    val sublineLineHeightScale = if (isSupplementary) {
        if (useMobileAppleProfile) {
            NATIVE_MOBILE_SUPPLEMENTARY_LINE_HEIGHT_SCALE
        } else {
            NATIVE_SUPPLEMENTARY_LINE_HEIGHT_SCALE
        }
    } else {
        if (useMobileAppleProfile) NATIVE_MOBILE_SUBLINE_LINE_HEIGHT_SCALE else NATIVE_SUBLINE_LINE_HEIGHT_SCALE
    }
    val sublineFontSize = fontSize * sublineFontScale
    val sublineLineHeight = lineHeight * sublineLineHeightScale
    val hiddenSlidePx = with(density) {
        if (useMobileAppleProfile) {
            NATIVE_SUBLINE_HIDDEN_SLIDE_WEB_PX.dp.toPx()
        } else {
            fontSize.toPx() * (NATIVE_SUBLINE_HIDDEN_SLIDE_WEB_PX / NATIVE_APPLE_WEB_LINE_FONT_PX)
        }
    }
    val visibleTopMargin = with(density) {
        (sublineFontSize.toPx() * NATIVE_SUBLINE_VISIBLE_MARGIN_TOP_EM).toDp()
    }
    // Apple Web:
    // - secondary: opacity 0 -> .45, y -10 -> 0, font 13px, margin-top .2em.
    // - static-supplementary/pronunciation: y -10 -> 0, font 15px, margin-top .2em.
    // Apple 的 inline ruby `.supplementary` 才是 y -20；当前数据里的 Romaji 是整行 x-roman。
    // - .line:lang(zh) drops to 600; Latin stays 700.
    // 高度折叠由外层容器统一处理，这里只做内容层位移与淡入。
    val appear = progress.coerceIn(0f, 1f)
    val sublineFontWeight = nativeAppleLyricFontWeight(translation.text, FontWeight.Bold)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = visibleTopMargin * appear)
            .graphicsLayer {
                alpha = appear
                translationY = -(1f - appear) * hiddenSlidePx
                transformOrigin = TransformOrigin(
                    pivotFractionX = if (itemAlignment == Alignment.End) 1f else 0f,
                    pivotFractionY = 0f,
                )
            },
        contentAlignment = if (itemAlignment == Alignment.End) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        if (isSupplementary) {
            // 音译不使用滚动焦点的提前量。无逐词数据时只借主唱本身的演唱区间，
            // 不让伴唱尾音延长高亮，也不按字数推造逐词时间。
            val timingSource = if (translation.chars.isNotEmpty()) translation else hostLine
            val startMs = remember(timingSource) { nativeLineMainStartMs(timingSource) }
            val endMs = remember(timingSource) { nativeLineMainEndMs(timingSource) }
            val singing by remember(startMs, endMs, clockState) {
                derivedStateOf { clockState.value >= startMs && clockState.value < endMs }
            }
            val past by remember(endMs, clockState) {
                derivedStateOf { clockState.value >= endMs }
            }
            if (translation.chars.isNotEmpty()) {
                NativeAmllLyricText(
                    line = translation,
                    isActive = singing,
                    isPast = past,
                    timeState = timeState,
                    clockState = clockState,
                    fg = fg,
                    fgUnsung = fgUnsung,
                    fontSize = sublineFontSize,
                    lineHeight = sublineLineHeight,
                    fontWeight = sublineFontWeight,
                    textAlign = textAlign,
                    effectsEnabled = false,
                    isBrowsing = isBrowsing,
                    useMobileAppleProfile = useMobileAppleProfile,
                    softWrap = true,
                )
            } else {
                val focus = animateFloatAsState(
                    targetValue = if (singing) 1f else 0f,
                    animationSpec = tween(NATIVE_LINE_COLOR_FADE_MS, easing = NATIVE_CSS_DEFAULT_EASE),
                    label = "nativePronunciationFocus",
                )
                Text(
                    text = translation.text,
                    color = lerp(
                        nativeInactiveLineColor(fg, fgUnsung, useMobileAppleProfile),
                        nativeCurrentLineColor(fg),
                        focus.value,
                    ),
                    style = nativeLyricTextStyle(sublineFontSize, sublineLineHeight, sublineFontWeight, textAlign),
                )
            }
        } else {
            Text(
                text = translation.text,
                color = fg.copy(alpha = NATIVE_SUBLINE_OPACITY),
                style = nativeLyricTextStyle(sublineFontSize, sublineLineHeight, sublineFontWeight, textAlign),
            )
        }
    }
}

@Composable
private fun NativeAmllLyricText(
    line: PipoLyricLine,
    sourceLine: PipoLyricLine = line,
    isActive: Boolean,
    isFocused: Boolean = isActive,
    isPast: Boolean,
    timeState: State<Long>,
    clockState: State<Float>? = null,
    fg: Color,
    fgUnsung: Color,
    lineColorFocusProvider: (() -> Float)? = null,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    fontWeight: FontWeight,
    textAlign: TextAlign,
    isBackgroundVocal: Boolean = false,
    effectsEnabled: Boolean = true,
    isBrowsing: Boolean = false,
    wordTimelineOffsetMs: Long = 0L,
    useMobileAppleProfile: Boolean = false,
    preparedPlan: NativeTimedLyricPlan? = null,
    preparedKey: NativePreparedLyricKey? = null,
    planCache: NativeLyricPlanCache? = null,
    softWrap: Boolean = false,
) {
    var layout by remember(line.startMs, line.text, preparedPlan) {
        mutableStateOf<TextLayoutResult?>(preparedPlan?.layout)
    }
    var timedPlan by remember(line.startMs, line.text, line.chars, sourceLine.chars, preparedPlan) {
        mutableStateOf(preparedPlan)
    }
    // 正文/光效显式设置 paint 状态后，相同字形可以安全复用同一份测量和栅格。
    val glowMeasurer = rememberTextMeasurer(cacheSize = 128)
    val rasterCache = remember(planCache) { planCache?.rasters ?: NativeLyricRasterCache() }
    val hdrLyrics = LocalPlayerHdr.current && fg == Color.White
    val hdrTrace = LocalPlayerHdrTrace.current
    val hdrPalette = if (hdrLyrics) LocalPlayerCoverPalette.current else null
    val density = LocalDensity.current
    val lyricAccentState = LocalLyricAccent.current
    val style = nativeLyricTextStyle(fontSize, lineHeight, fontWeight, textAlign)
    val lineStartMs = remember(sourceLine) { nativeLineMainStartMs(sourceLine) }
    val lineEndMs = remember(sourceLine) { nativeLineMainEndMs(sourceLine) }
    // 浏览只改变跟随位置。静止的行保留普通排版，等到播放需要时才准备逐词几何。
    val needsTimedPlan = line.chars.isNotEmpty() && (!isBrowsing || isActive)
    fun prepareTimedPlan(result: TextLayoutResult) {
        if (!needsTimedPlan || nativePreparedPlanMatches(timedPlan, result)) return
        val nextPlan = nativeTimedLyricPlan(
            layout = result,
            chars = line.chars,
            sourceChars = sourceLine.chars,
            density = density,
            rasterCache = rasterCache,
        )
        timedPlan = nextPlan
        if (preparedKey != null) planCache?.putPlan(preparedKey, line, nextPlan)
    }
    LaunchedEffect(needsTimedPlan, line.chars, sourceLine.chars, density) {
        // 浏览中的行开始唱时，原排版可能已经完成，无需等下一次测量回调。
        layout?.let(::prepareTimedPlan)
    }
    // 重叠人声保留各自的播放焦点。
    val lineSungOut by remember(lineEndMs, timeState) {
        derivedStateOf { timeState.value >= lineEndMs }
    }
    val keepVocalColor = line.chars.isNotEmpty() && lineColorFocusProvider != null && !isBrowsing
    val colorFocused = if (keepVocalColor) {
        // 滚动可以先走，仍在演唱的主词和伴唱各自保留扫色对比度。
        isActive && remember(sourceLine, clockState, timeState) {
            derivedStateOf { (clockState?.value?.toLong() ?: timeState.value) in lineStartMs..lineEndMs }
        }.value
    } else {
        isFocused
    }
    val focusColorAnim = animateFloatAsState(
        targetValue = if (colorFocused) 1f else 0f,
        animationSpec = tween(
            // Apple line/token color transition 双向都是 0.1s。
            durationMillis = NATIVE_LINE_COLOR_FADE_MS,
            easing = NATIVE_CSS_DEFAULT_EASE,
        ),
        label = "nativeLyricFocusColor",
    )
    val slowMotionEnabled = effectsEnabled && !isBackgroundVocal
    val hasUnfinishedTimedMotion by remember(
        timedPlan, clockState, timeState, wordTimelineOffsetMs, slowMotionEnabled,
    ) {
        derivedStateOf {
            val plan = timedPlan ?: return@derivedStateOf false
            val position = nativeRenderPositionMs(
                (clockState?.value ?: timeState.value.toFloat()) + wordTimelineOffsetMs,
            )
            val endMs = if (slowMotionEnabled) plan.animationEndMs else plan.ordinaryAnimationEndMs
            position >= plan.animationStartMs && position < endMs
        }
    }
    // 演唱中的行和未结束的尾音继续按媒体时刻绘制。
    val usePlaybackFocus = isBrowsing && (isActive || hasUnfinishedTimedMotion)
    val manualStaticFocus = !isActive && !usePlaybackFocus && isFocused
    // 静态文本色不再离散跳变（旧的 when 分支在 fgUnsung→fg→已唱色之间瞬切，就是
    // “切句时颜色跳一下/闪一下”的来源之一）。past 仍是独立的时间事实；
    // LRC 与 timed 行使用同一行色过渡，切句时旧行亮→暗、新行暗→亮。
    val linePast = isPast || (!isActive && !isBackgroundVocal && lineSungOut)
    val pastTargetActive = linePast
    val pastColorAnim = animateFloatAsState(
        // “已唱”是时间事实而非焦点状态：被上一句压住焦点的短插句（isPast=false 但
        // 音频已结束）也按已唱色渐暗，否则它会以未唱色示人，与静态已唱终态相接时跳色。
        // 背景人声例外：它自己的 timing 可以早于 host 主句结束；扫完后保持 sung 色，
        // 直到 host current 真正切换（isPast=true）才随整行淡出，不能自身结束就熄灭。
        targetValue = if (pastTargetActive) 1f else 0f,
        animationSpec = tween(
            durationMillis = NATIVE_LINE_COLOR_FADE_MS,
            easing = NATIVE_CSS_DEFAULT_EASE,
        ),
        label = "nativeLyricPastColor",
    )
    val timedPlanReady = timedPlan?.segments?.isNotEmpty() == true
    // 自动跟随时，进入过 timed Canvas 的行在留在 composition 期间保持同一绘制路径。
    // 旧实现会在 focus 动画归零的那一帧把 Canvas 切回 Text；两条抗锯齿/裁切路径的
    // 栅格结果略有差异，肉眼就是切句后偶发“闪一下”。这里不改变颜色/缩放曲线，
    // 只避免退场末帧替换 renderer；静止旧行也不会继续读取共享帧时钟。
    var timedRendererMounted by remember(sourceLine.startMs, sourceLine.text) {
        mutableStateOf(isActive || isPast)
    }
    LaunchedEffect(sourceLine.startMs, sourceLine.text, isActive) {
        if (isActive) timedRendererMounted = true
    }
    val animatedLineColorProvider = lineColorFocusProvider?.takeUnless { manualStaticFocus || usePlaybackFocus }
    fun drawColorFocus(): Float {
        val scrollFocus = animatedLineColorProvider?.invoke() ?: return focusColorAnim.value
        val focus = if (keepVocalColor) maxOf(scrollFocus, focusColorAnim.value) else scrollFocus
        return focus.coerceIn(0f, NATIVE_LINE_TRANSFORM_PROGRESS_MAX)
    }
    val useTimedRenderer = line.chars.isNotEmpty() &&
        timedPlanReady &&
        // 待唱行进入切句邻域后就预先使用同一 timed Canvas。否则
        // current 翻转的那一帧会从整行 drawText 换成 segment/glyph 自绘，
        // 两种抗锯齿栅格的细微差异会被看成颜色闪一下。
        (timedRendererMounted || isActive || animatedLineColorProvider != null || usePlaybackFocus) &&
        !manualStaticFocus &&
        (!isBrowsing || usePlaybackFocus)
    val needsTimedFallback = line.chars.isNotEmpty() && !timedPlanReady && isActive
    // 自动播放的行色 provider 只在 draw 阶段读取滚动焦点，不会逐帧重组 Text。
    // 点按确认态使用 focusColorAnim，避免被远处的空间位置压暗。
    // provider 存在时从首帧就锁定在 spatial draw 路径，不等 layout 回调后
    // 再从布尔颜色 Text 切换过来。极端的新挂载帧若 layout 尚未可用，
    // 宁可保持透明到同帧测量完成，也不先用错误的亮/暗端点闪一帧。
    val useAnimatedStaticRenderer = !useTimedRenderer && (animatedLineColorProvider != null || needsTimedFallback)
    val fallbackFocusProgress = if (useTimedRenderer || useAnimatedStaticRenderer) 0f else focusColorAnim.value
    val fallbackPastProgress = if (useTimedRenderer || useAnimatedStaticRenderer) 0f else pastColorAnim.value
    val inactiveLineColor = nativeInactiveLineColor(
        fg = fg,
        legacyUnsung = fgUnsung,
        useMobileAppleProfile = useMobileAppleProfile,
    )
    val pastLineColor = nativePastLineColor(
        fg = fg,
        useMobileAppleProfile = useMobileAppleProfile,
    )
    val currentLineColor = nativeCurrentLineColor(fg)
    // 横竖屏共用 plain current=.92、timed sung=1 的点亮端点；
    // 未唱、非当前行的明暗仍由各自 profile 决定。
    val staticFallbackColor = lerp(
        lerp(inactiveLineColor, pastLineColor, fallbackPastProgress),
        currentLineColor,
        fallbackFocusProgress,
    )
    val baseColor = if (useTimedRenderer || useAnimatedStaticRenderer) Color.Transparent else staticFallbackColor

    Text(
        text = line.text,
        color = baseColor,
        style = style,
        // Apple Web renders every timed word as `.syllable { display:inline-block;
        // white-space:pre }`: wrapping only happens between syllable groups. We
        // already insert explicit token-boundary line breaks (mobile=natural greedy,
        // desktop=balanced), so
        // disable Compose soft wrapping by default. Pronunciation sublines retain
        // their existing natural wrapping and use the same per-line segment clips.
        softWrap = softWrap,
        onTextLayout = { result ->
            if (layout !== result) layout = result
            prepareTimedPlan(result)
        },
        modifier = when {
            useTimedRenderer -> Modifier.fillMaxWidth().drawWithContent {
                val result = layout
                val plan = timedPlan
                if (result == null || plan == null || plan.segments.isEmpty()) {
                    drawContent()
                } else {
                    // 行色在 draw 阶段读取；扫色与逐字位移只使用共享媒体时刻。
                    val focusProgress = drawColorFocus()
                    val pastProgress = pastColorAnim.value
                    if (!isActive &&
                        focusProgress <= NATIVE_SWEEP_PROGRESS_EPS &&
                        !hasUnfinishedTimedMotion
                    ) {
                        // 保持同一 Canvas 节点避免抗锯齿闪换，但退场完成后降级为单次
                        // 静态 drawText。旧路径会让窗口内所有 past timed 行继续遍历 segment/慢词
                        // glyph，在滚动图层刷新时白白叠加 CPU/GPU 工作。
                        drawText(
                            plan.layout,
                            color = lerp(
                                inactiveLineColor,
                                pastLineColor,
                                pastProgress.coerceIn(0f, 1f),
                            ),
                            topLeft = Offset(0f, if (linePast) -plan.cssPx * NATIVE_WORD_LIFT_DP else 0f),
                        )
                    } else {
                        val clockMs = clockState?.value ?: timeState.value.toFloat()
                        val drawPositionMs = nativeRenderPositionMs(clockMs + wordTimelineOffsetMs)
                        drawNativeTimedLyric(
                            plan = plan,
                            glyphMeasurer = glowMeasurer,
                            positionMs = drawPositionMs,
                            fg = fg,
                            fgUnsung = fgUnsung,
                            lyricAccent = lyricAccentState.value,
                            hdr = if (hdrLyrics) plan.rasters.hdrFor(lyricAccent(hdrPalette?.current?.accent)) else null,
                            hdrMix = if (hdrPalette?.previous != null) hdrPalette.progress() else 1f,
                            hdrTrace = hdrTrace,
                            isBackgroundVocal = isBackgroundVocal,
                            lineFocusProgress = focusProgress,
                            // 保持同一 Canvas 节点时也复用静态路径的 past tween。
                            linePastProgress = pastProgress,
                            useMobileAppleProfile = useMobileAppleProfile,
                            slowMotionEnabled = slowMotionEnabled,
                        )
                    }
                }
            }
            useAnimatedStaticRenderer -> Modifier.fillMaxWidth().drawWithContent {
                val result = layout
                if (result == null) {
                    drawContent()
                } else {
                    val focusProgress = drawColorFocus()
                    val restingColor = lerp(
                        inactiveLineColor,
                        pastLineColor,
                        pastColorAnim.value.coerceIn(0f, 1f),
                    )
                    // timed plan 尚未 ready 的首帧仍用实时播放位置求扫色端点；
                    // 普通 LRC 直接以 currentLineColor 为亮色端点。两者都在同一
                    // draw 节点内插值，不会在切句过程替换 Text/Canvas 导致闪一帧。
                    val focusTargetColor = if (line.chars.isNotEmpty() && lineEndMs > lineStartMs) {
                        val timedProgress = if (isBrowsing && !isActive) {
                            if (linePast) 1f else 0f
                        } else {
                            val clockMs = clockState?.value ?: timeState.value.toFloat()
                            val positionMs = clockMs + wordTimelineOffsetMs
                            ((positionMs - lineStartMs) / (lineEndMs - lineStartMs)).coerceIn(0f, 1f)
                        }
                        lerp(
                            nativeTimedGradientUnsungColor(
                                fg = fg,
                                isBackgroundVocal = isBackgroundVocal,
                                useMobileAppleProfile = useMobileAppleProfile,
                            ),
                            fg,
                            timedProgress,
                        )
                    } else {
                        currentLineColor
                    }
                    drawText(
                        result,
                        color = lerp(restingColor, focusTargetColor, focusProgress),
                    )
                }
            }
            else -> Modifier.fillMaxWidth()
        },
    )
}

internal data class NativeLyricTypography(
    val fontSize: TextUnit,
    val lineHeight: TextUnit,
)

internal fun nativeLyricTypography(contentWidth: Dp, viewportHeight: Dp): NativeLyricTypography {
    // 34 是已核实的 Apple Web 移动歌词基准；28–34 的范围是本项目的窗口适配，
    // 并非 Apple 原生 App 公布的尺寸。按歌词栏而非整屏定字号，横竖屏共用。
    // 宽度留约十个全角字、高度留六个 em；sp 继续响应系统字体大小设置。
    val fontSize = minOf(contentWidth.value / 10f, viewportHeight.value / 6f)
        .coerceIn(28f, 34f).sp
    return NativeLyricTypography(fontSize, fontSize * NATIVE_MOBILE_LINE_HEIGHT_RATIO)
}

// Inter 4.1 Display 与已确认的字体样张一致；中文等缺失字形由 Android 系统回退。
// 同一字体族供预排版、逐字测量和最终绘制使用，避免换字体后扫色与字形错位。
private val nativeLyricFontFamily = FontFamily(
    Font(R.font.inter_display_semibold, FontWeight.SemiBold),
    Font(R.font.inter_display_bold, FontWeight.Bold),
)

private fun nativeLyricTextStyle(
    fontSize: TextUnit,
    lineHeight: TextUnit,
    fontWeight: FontWeight,
    textAlign: TextAlign,
): TextStyle {
    return TextStyle(
        fontSize = fontSize,
        fontFamily = nativeLyricFontFamily,
        fontWeight = fontWeight,
        // Compose 1.7 的 AndroidTextPaint.setShadow(null) 不会清除上一笔阴影。
        // 光晕与正文复用 TextLayoutResult 时必须显式 None，否则正文再次带上光晕，
        // 且停止绘制光晕后仍会残留上一帧的 shadow，形成第二层颜色。
        shadow = Shadow.None,
        lineHeight = nativeDescenderSafeLineHeight(fontSize, lineHeight),
        textAlign = textAlign,
        lineBreak = LineBreak.Simple,
        hyphens = Hyphens.None,
        lineHeightStyle = LineHeightStyle(
            alignment = LineHeightStyle.Alignment.Center,
            trim = LineHeightStyle.Trim.None,
        ),
        // Android font metrics without font padding are too tight for descenders in
        // multi-line timed lyrics. The custom syllable renderer clips by TextLayout
        // line boxes; with includeFontPadding=false, g/y/j/p/q can cross that box
        // and get cut horizontally. Keep padding in the actual layout metrics so
        // descenders have legal space without overlapping adjacent line clip bands.
        platformStyle = PlatformTextStyle(includeFontPadding = true),
    )
}

private fun nativeDescenderSafeLineHeight(
    fontSize: TextUnit,
    lineHeight: TextUnit,
): TextUnit {
    val minLineHeight = fontSize * NATIVE_DESCENDER_SAFE_LINE_HEIGHT_EM
    return if (
        lineHeight.value.isFinite() &&
        minLineHeight.value.isFinite() &&
        lineHeight.value >= minLineHeight.value
    ) {
        lineHeight
    } else {
        minLineHeight
    }
}

private fun nativeAppleLyricFontWeight(text: String, fallback: FontWeight): FontWeight {
    // Apple Web 仅 .line:lang(zh) 为 600，默认 700，并非所有 CJK 都降重。
    // 歌词模型没有语言标签：含汉字且没有假名/谚文时采用中文回退。
    val defaultWeight = if (fallback.weight <= FontWeight.Bold.weight) fallback else FontWeight.Bold
    var hasHan = false
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        when (Character.UnicodeScript.of(codePoint)) {
            Character.UnicodeScript.HAN -> hasHan = true
            Character.UnicodeScript.HIRAGANA,
            Character.UnicodeScript.KATAKANA,
            Character.UnicodeScript.HANGUL -> return defaultWeight
            else -> Unit
        }
        index += Character.charCount(codePoint)
    }
    return if (hasHan && defaultWeight.weight > FontWeight.SemiBold.weight) {
        FontWeight.SemiBold
    } else {
        defaultWeight
    }
}

private data class NativeLineBalanceChild(
    val text: String,
    val widthPx: Float,
    val isSpace: Boolean,
)

private fun nativeDisplayLyricLine(
    line: PipoLyricLine,
    containerWidthPx: Float,
    style: TextStyle,
    textMeasurer: TextMeasurer,
    useNaturalSyllableWrap: Boolean,
): PipoLyricLine {
    return if (useNaturalSyllableWrap) {
        nativeGreedyLyricLine(line, containerWidthPx, style, textMeasurer)
    } else {
        nativeBalancedLyricLine(line, containerWidthPx, style, textMeasurer)
    }
}

// Apple mobile 把每个 syllable 作为 inline-block，浏览器按可用宽度自然贪心换行；
// 不会为了让两行等长而回头重排。显式插入 token 边界换行可保持 Compose 的 timed
// segment 不被软换行拆开，同时让行高与 Apple 的 scrollTop 距离一致。
private fun nativeGreedyLyricLine(
    line: PipoLyricLine,
    containerWidthPx: Float,
    style: TextStyle,
    textMeasurer: TextMeasurer,
): PipoLyricLine {
    val safeWidth = containerWidthPx.coerceAtLeast(1f)
    if (line.text.isBlank() || line.text.contains('\n')) return line
    val children = if (line.chars.isNotEmpty()) {
        line.chars.mapNotNull { char ->
            char.text.takeIf { it.isNotEmpty() }?.let { nativeBalanceChild(it, style, textMeasurer) }
        }
    } else {
        nativePlainBalanceChildren(line.text, style, textMeasurer)
    }
    if (children.size <= 1 || children.sumOf { it.widthPx.toDouble() } <= safeWidth) return line

    val breaks = ArrayList<Int>()
    var rowWidth = 0f
    children.forEachIndexed { index, child ->
        if (index > 0 && rowWidth > 0f && rowWidth + child.widthPx > safeWidth) {
            breaks.add(index)
            rowWidth = child.widthPx
        } else {
            rowWidth += child.widthPx
        }
    }
    if (breaks.isEmpty()) return line
    return if (line.chars.isNotEmpty()) {
        nativeApplyDynamicLineBreaks(line, breaks)
    } else {
        line.copy(text = nativeTextWithBalancedBreaks(children, breaks))
    }
}

private fun nativeBalancedLyricLine(
    line: PipoLyricLine,
    containerWidthPx: Float,
    style: TextStyle,
    textMeasurer: TextMeasurer,
): PipoLyricLine {
    val safeWidth = containerWidthPx.coerceAtLeast(1f)
    if (line.text.isBlank() || line.text.contains('\n')) return line
    val children = if (line.chars.isNotEmpty()) {
        line.chars.mapNotNull { char ->
            if (char.text.isEmpty()) {
                null
            } else {
                nativeBalanceChild(char.text, style, textMeasurer)
            }
        }
    } else {
        nativePlainBalanceChildren(line.text, style, textMeasurer)
    }
    if (children.size <= 1) return line
    val layoutWidth = children.sumOf { it.widthPx.toDouble() }.toFloat()
    if (layoutWidth <= safeWidth) return line

    val breaks = nativeCalcBalancedBreaks(
        children = children,
        containerWidthPx = safeWidth,
        fullText = children.joinToString(separator = "") { it.text },
    )
    if (breaks.isEmpty()) return line

    return if (line.chars.isNotEmpty()) {
        nativeApplyDynamicLineBreaks(line, breaks)
    } else {
        line.copy(text = nativeTextWithBalancedBreaks(children, breaks))
    }
}

private fun nativeBalanceChild(
    text: String,
    style: TextStyle,
    textMeasurer: TextMeasurer,
): NativeLineBalanceChild {
    val measured = runCatching {
        textMeasurer.measure(
            text = AnnotatedString(text),
            style = style.copy(textAlign = TextAlign.Start),
            softWrap = false,
            maxLines = 1,
        ).size.width.toFloat()
    }.getOrDefault(0f)
    val fallback = nativeEstimatedBalanceWidth(text, style)
    return NativeLineBalanceChild(
        text = text,
        widthPx = measured.takeIf { it.isFinite() && it > 0f } ?: fallback,
        isSpace = text.isBlank(),
    )
}

private fun nativePlainBalanceChildren(
    text: String,
    style: TextStyle,
    textMeasurer: TextMeasurer,
): List<NativeLineBalanceChild> {
    val children = ArrayList<NativeLineBalanceChild>()
    var index = 0
    while (index < text.length) {
        val start = index
        if (text[index].isWhitespace()) {
            while (index < text.length && text[index].isWhitespace()) index++
        } else if (nativeIsCjkChar(text[index])) {
            index++
            while (index < text.length && text[index].isWhitespace()) index++
        } else {
            while (index < text.length && !text[index].isWhitespace() && !nativeIsCjkChar(text[index])) {
                index++
            }
            while (index < text.length && text[index].isWhitespace()) index++
        }
        if (index > start) {
            children.add(nativeBalanceChild(text.substring(start, index), style, textMeasurer))
        }
    }
    return children
}

private fun nativeCalcBalancedBreaks(
    children: List<NativeLineBalanceChild>,
    containerWidthPx: Float,
    fullText: String,
): List<Int> {
    val n = children.size
    if (n == 0 || containerWidthPx <= 0f) return emptyList()
    val charOffsets = IntArray(n + 1)
    val prefixWidth = DoubleArray(n + 1)
    for (i in 0 until n) {
        charOffsets[i + 1] = charOffsets[i] + children[i].text.length
        prefixWidth[i + 1] = prefixWidth[i] + children[i].widthPx.toDouble()
    }
    if (prefixWidth[n] <= containerWidthPx) return emptyList()

    val cjkBoundaries = nativeCjkBoundaryOffsets(fullText)
    val dp = DoubleArray(n + 1) { Double.POSITIVE_INFINITY }
    val nextBreak = IntArray(n + 1) { -1 }
    dp[n] = 0.0
    val width = containerWidthPx.toDouble()
    val cjkPenalty = (width * NATIVE_CJK_BREAK_PENALTY_RATIO).let { it * it }
    val normalPenalty = (width * NATIVE_NORMAL_BREAK_PENALTY_RATIO).let { it * it }

    for (i in n - 1 downTo 0) {
        for (j in i + 1..n) {
            val lineWidth = prefixWidth[j] - prefixWidth[i]
            val lineCost = if (lineWidth > width) {
                if (j == i + 1) {
                    val overflow = lineWidth - width
                    overflow * overflow * NATIVE_OVERFLOW_PENALTY_MULTIPLIER
                } else {
                    break
                }
            } else {
                val slack = width - lineWidth
                slack * slack
            }
            val breakPenalty = if (j < n) {
                val previous = children[j - 1]
                when {
                    nativeEndsWithBreakPunctuation(previous.text) ->
                        -((width * NATIVE_PUNCTUATION_BREAK_REWARD_RATIO).let { it * it })
                    nativeEndsWithBreakableSpace(previous.text) || previous.isSpace ->
                        -((width * NATIVE_SPACE_BREAK_REWARD_RATIO).let { it * it })
                    charOffsets[j] in cjkBoundaries -> cjkPenalty
                    else -> normalPenalty
                }
            } else {
                0.0
            }
            val total = lineCost + breakPenalty + dp[j]
            if (total < dp[i]) {
                dp[i] = total
                nextBreak[i] = j
            }
        }
    }

    val breaks = ArrayList<Int>()
    var current = 0
    var guard = 0
    while (current < n && guard <= n) {
        val next = nextBreak[current]
        if (next <= current || next > n) return emptyList()
        if (next in 1 until n) breaks.add(next)
        current = next
        guard++
    }
    return breaks
}

private fun nativeApplyDynamicLineBreaks(
    line: PipoLyricLine,
    breaks: List<Int>,
): PipoLyricLine {
    val breakAfter = breaks.map { it - 1 }.filter { it in line.chars.indices }.toSet()
    if (breakAfter.isEmpty()) return line
    val adjustedChars = line.chars.mapIndexed { index, char ->
        if (index in breakAfter) {
            char.copy(text = nativeTextWithTrailingLineBreak(char.text))
        } else {
            char
        }
    }
    return line.copy(
        text = adjustedChars.joinToString(separator = "") { it.text },
        chars = adjustedChars,
    )
}

private fun nativeTextWithBalancedBreaks(
    children: List<NativeLineBalanceChild>,
    breaks: List<Int>,
): String {
    val breakAfter = breaks.map { it - 1 }.filter { it in children.indices }.toSet()
    val out = StringBuilder()
    children.forEachIndexed { index, child ->
        if (index in breakAfter) {
            out.append(nativeTextWithTrailingLineBreak(child.text))
        } else {
            out.append(child.text)
        }
    }
    return out.toString()
}

private fun nativeTextWithTrailingLineBreak(text: String): String {
    val trimmed = text.dropLastWhile { it.isWhitespace() && it != '\n' }
    return if (trimmed.endsWith('\n')) trimmed else "$trimmed\n"
}

private fun nativeEstimatedBalanceWidth(text: String, style: TextStyle): Float {
    val em = style.fontSize.value.takeIf { it.isFinite() && it > 0f } ?: 16f
    return text.sumOf { char ->
        when {
            char.isWhitespace() -> 0.33
            nativeIsCjkChar(char) -> 1.0
            char in "mwMW" -> 0.86
            char in "ilI.,'’!|:;`" -> 0.30
            char.isDigit() -> 0.56
            char.isLetter() && char.isUpperCase() -> 0.66
            char.isLetter() -> 0.56
            else -> 0.42
        }
    }.toFloat() * em
}

private fun nativeCjkBoundaryOffsets(text: String): Set<Int> {
    if (text.length <= 1) return emptySet()
    val out = LinkedHashSet<Int>()
    for (index in 1 until text.length) {
        if (nativeIsCjkChar(text[index - 1]) || nativeIsCjkChar(text[index])) {
            out.add(index)
        }
    }
    return out
}

private fun nativeEndsWithBreakableSpace(text: String): Boolean {
    return text.lastOrNull()?.isWhitespace() == true
}

private fun nativeEndsWithBreakPunctuation(text: String): Boolean {
    val char = text.dropLastWhile { it.isWhitespace() }.lastOrNull() ?: return false
    return char in NATIVE_BREAK_PUNCTUATION
}

private fun nativeAppleDisplayTimedLine(line: PipoLyricLine): PipoLyricLine {
    if (line.chars.isEmpty()) return line
    var changed = false
    val displayChars = line.chars.map { token ->
        val displayText = nativeAppleSyllableDisplayText(token.text)
        if (displayText == token.text) {
            token
        } else {
            changed = true
            token.copy(text = displayText)
        }
    }
    if (!changed) return line
    return line.copy(
        text = displayChars.joinToString(separator = "") { it.text },
        chars = displayChars,
    )
}

private fun nativeAppleSyllableDisplayText(text: String): String {
    val contentEnd = text.indexOfLast { !it.isWhitespace() && !it.isISOControl() } + 1
    if (contentEnd <= 0) return text
    val hasTrailingWhitespace = contentEnd < text.length
    val rawContent = text.substring(0, contentEnd)
    val hasParentheses = rawContent.indexOf('(') >= 0 || rawContent.indexOf(')') >= 0
    if (!hasParentheses && !hasTrailingWhitespace) return text
    return buildString(text.length) {
        rawContent.forEach { ch ->
            if (!nativeAppleStripsSyllableChar(ch)) append(ch)
        }
        // Apple Music Web stores inter-word spacing as `hasTrailingWhitespace` on the
        // outer group and renders it with `::after { margin-right: 0.3ch }`; it is not
        // part of the `.syllable` data-content or letter timeline. A thin space gives
        // Android Text a close layout gap without letting the timing segment include
        // a full normal-space advance.
        if (hasTrailingWhitespace && isNotEmpty()) append(NATIVE_APPLE_TRAILING_WORD_SPACE)
    }
}

private data class NativePreparedLyricKey(
    val startMs: Long,
    val durationMs: Long,
    val textHash: Int,
    val charCount: Int,
    val timedCharsHash: Int,
    val firstCharStartMs: Long,
    val lastCharStartMs: Long,
    val lastCharDurationMs: Long,
    val widthPx: Int,
    val fontSizeBits: Int,
    val lineHeightBits: Int,
    val fontWeight: Int,
    val textAlign: String,
    val naturalSyllableWrap: Boolean,
)

private data class NativePreparedLyricLine(
    val displayLine: PipoLyricLine,
    val timedPlan: NativeTimedLyricPlan?,
    val glyphsWarmed: Boolean,
)

private data class NativeLyricRaster(val image: ImageBitmap, val padding: Float)

// 缓存的是固定字形的白色 alpha 载体，颜色、位移、缩放都不进入 key。
// 与歌词 session 同寿命，8 MiB 总上限；不会逐帧栅格化，也不保存整首歌的动画帧。
private class NativeLyricRasterCache {
    val layerPaint = Paint()
    private var hdrAccent: Color? = null
    private var hdr: LyricHdr? = null

    fun hdrFor(accent: Color): LyricHdr? {
        // 只按封面目标色建图。切歌过程逐帧变化的中间色仍由原 Brush 负责。
        if (hdrAccent != accent) {
            hdr = LyricHdr.create(accent)
            hdrAccent = accent
        }
        return hdr
    }

    private val entries = object : android.util.LruCache<TextLayoutResult, NativeLyricRaster>(8 * 1024 * 1024) {
        override fun sizeOf(key: TextLayoutResult, value: NativeLyricRaster): Int =
            value.image.width * value.image.height * 4
    }

    fun get(layout: TextLayoutResult): NativeLyricRaster? {
        entries.get(layout)?.let { return it }
        val padding = kotlin.math.ceil(layout.multiParagraph.height * 0.12f).toInt().coerceAtLeast(2)
        val width = layout.size.width + padding * 2
        val height = layout.size.height + padding * 2
        // 异常超长 token 继续使用正文绘制，不分配超大纹理。
        if (width <= 0 || height <= 0 || width.toLong() * height > 1_048_576L) return null
        val image = ImageBitmap(width, height)
        val canvas = GraphicsCanvas(image)
        canvas.translate(padding.toFloat(), padding.toFloat())
        layout.multiParagraph.paint(canvas, color = Color.White, shadow = Shadow.None)
        val raster = NativeLyricRaster(image, padding.toFloat())
        entries.put(layout, raster)
        return raster
    }
}

private fun DrawScope.drawNativeStableText(
    rasters: NativeLyricRasterCache,
    layout: TextLayoutResult,
    color: Color = Color.Unspecified,
    brush: Brush? = null,
    topLeft: Offset,
    alpha: Float = 1f,
    sweep: NativeSweepStyle? = null,
    emphasis: Float = 0f,
    sweepStart: Float = Float.POSITIVE_INFINITY,
    sweepEnd: Float = Float.POSITIVE_INFINITY,
) {
    val raster = rasters.get(layout)
    if (raster == null) {
        if (brush == null) drawText(layout, color = color, topLeft = topLeft, alpha = alpha, shadow = Shadow.None)
        else drawText(layout, brush = brush, topLeft = topLeft, alpha = alpha, shadow = Shadow.None)
        return
    }
    // 浮点位移放在 canvas transform，不能转成 IntOffset；双线性采样固定字形，
    // 避免 1.00→1.05 缩放时 Android 每帧重做 font hinting 造成笔画/字距抖动。
    val hdrFocus = sweep?.hdrFocus ?: 0f
    val hdr = if (hdrFocus > 0f) sweep?.hdr else null
    val isolate = brush != null || hdr != null
    translate(topLeft.x, topLeft.y) {
        val origin = Offset(-raster.padding, -raster.padding)
        val size = IntSize(raster.image.width, raster.image.height)
        if (isolate) drawContext.canvas.saveLayer(Rect(origin, Size(size.width.toFloat(), size.height.toFloat())), rasters.layerPaint)
        try {
            translate(origin.x, origin.y) {
                drawImage(
                    image = raster.image,
                    srcSize = size,
                    dstSize = size,
                    alpha = alpha,
                    colorFilter = if (brush == null) ColorFilter.tint(color) else null,
                    filterQuality = FilterQuality.Low,
                )
            }
            if (brush != null) {
                drawRect(
                    brush = brush,
                    topLeft = origin,
                    size = Size(size.width.toFloat(), size.height.toFloat()),
                    blendMode = BlendMode.SrcIn,
                )
            }
            // 在 tint / SrcIn 完成后合成 HDR，避免后续着色覆盖高光。
            val drewHdr = hdr?.draw(
                drawContext.canvas.nativeCanvas, origin.x, origin.y, size.width.toFloat(), size.height.toFloat(),
                sweepStart, sweepEnd, hdrFocus, emphasis,
            ) == true
            if (brush != null && sweep != null && sweep.focus > 0f && sweep.hdrFocus > 0f) {
                sweep.trace?.lyrics(
                    when {
                        drewHdr -> "sweep_gainmap"
                        sweep.darkText -> "dark_text"
                        sweep.hdr == null -> "sdr"
                        else -> "sweep_fallback"
                    },
                    drawContext.canvas.nativeCanvas.isHardwareAccelerated,
                )
            }
        } finally {
            if (isolate) drawContext.canvas.restore()
        }
    }
}

private class NativeLyricPlanCache(
    private val maxEntries: Int,
) {
    val rasters = NativeLyricRasterCache()
    private val lines = object : java.util.LinkedHashMap<NativePreparedLyricKey, NativePreparedLyricLine>(
        maxEntries,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<NativePreparedLyricKey, NativePreparedLyricLine>?,
        ): Boolean = size > maxEntries
    }

    fun get(key: NativePreparedLyricKey): NativePreparedLyricLine? = lines[key]

    fun putDisplay(key: NativePreparedLyricKey, displayLine: PipoLyricLine) {
        if (!lines.containsKey(key)) {
            lines[key] = NativePreparedLyricLine(
                displayLine = displayLine,
                timedPlan = null,
                glyphsWarmed = false,
            )
        }
    }

    fun putPlan(
        key: NativePreparedLyricKey,
        displayLine: PipoLyricLine,
        timedPlan: NativeTimedLyricPlan?,
        glyphsWarmed: Boolean = false,
    ) {
        lines[key] = NativePreparedLyricLine(
            displayLine = displayLine,
            timedPlan = timedPlan,
            glyphsWarmed = glyphsWarmed,
        )
    }

    fun isReady(
        key: NativePreparedLyricKey,
        needsTimedPlan: Boolean,
        needsGlyphWarm: Boolean,
    ): Boolean {
        val prepared = lines[key] ?: return false
        if (needsTimedPlan && prepared.timedPlan == null) return false
        if (needsGlyphWarm && !prepared.glyphsWarmed) return false
        return true
    }
}

private fun nativePreparedLyricKey(
    line: PipoLyricLine,
    lineWidthPx: Float,
    style: TextStyle,
    textAlign: TextAlign,
    naturalSyllableWrap: Boolean,
): NativePreparedLyricKey {
    val firstChar = line.chars.firstOrNull()
    val lastChar = line.chars.lastOrNull()
    return NativePreparedLyricKey(
        startMs = line.startMs,
        durationMs = line.durationMs,
        textHash = line.text.hashCode(),
        charCount = line.chars.size,
        timedCharsHash = line.chars.hashCode(),
        firstCharStartMs = firstChar?.startMs ?: Long.MIN_VALUE,
        lastCharStartMs = lastChar?.startMs ?: Long.MIN_VALUE,
        lastCharDurationMs = lastChar?.durationMs ?: Long.MIN_VALUE,
        widthPx = lineWidthPx.roundToInt().coerceAtLeast(1),
        fontSizeBits = style.fontSize.value.toBits(),
        lineHeightBits = style.lineHeight.value.toBits(),
        fontWeight = style.fontWeight?.weight ?: 0,
        textAlign = textAlign.toString(),
        naturalSyllableWrap = naturalSyllableWrap,
    )
}

private fun nativeMeasurePreparedLayout(
    line: PipoLyricLine,
    style: TextStyle,
    textMeasurer: TextMeasurer,
    widthPx: Int,
): TextLayoutResult {
    val safeWidth = widthPx.coerceAtLeast(1)
    return textMeasurer.measure(
        text = AnnotatedString(line.text),
        style = style,
        softWrap = false,
        constraints = Constraints(minWidth = safeWidth, maxWidth = safeWidth),
    )
}

private fun nativePreparedPlanMatches(
    plan: NativeTimedLyricPlan?,
    result: TextLayoutResult,
): Boolean {
    if (plan == null) return false
    return plan.layout.layoutInput.text.text == result.layoutInput.text.text &&
        plan.layout.size == result.size &&
        plan.layout.lineCount == result.lineCount
}

// 预热只占用一小段主线程时间；长句按字形让出帧，动画曲线和绘制精度保持原样。
private class NativeLyricPrewarmBudget {
    private var sliceStartedNanos = System.nanoTime()

    suspend fun afterWork() {
        if (System.nanoTime() - sliceStartedNanos >= 2_000_000L) nextFrame()
    }

    suspend fun nextFrame() {
        withFrameNanos { }
        sliceStartedNanos = System.nanoTime()
    }
}

private suspend fun nativeWarmTimedPlan(
    plan: NativeTimedLyricPlan,
    glyphMeasurer: TextMeasurer,
    budget: NativeLyricPrewarmBudget,
) {
    val text = plan.layout.layoutInput.text.text
    plan.segments.forEachIndexed { segmentIndex, segment ->
        // 普通词在进入扫色/上浮前就准备好独立 layout，避免首个运动帧临时测量造成顿挫。
        // 每帧仍只预热一行，且结果跟随既有 prepared-plan LRU 生命周期。
        val segmentLayout = nativeSegmentTextLayout(plan, glyphMeasurer, segmentIndex)
        budget.afterWork()
        val slowAmount = plan.segSlow.getOrElse(segmentIndex) { 0f }
        if (slowAmount <= 0f) {
            segmentLayout?.let(plan.rasters::get)
            budget.afterWork()
            return@forEachIndexed
        }
        for (index in segment.startChar until segment.endChar) {
            if (plan.glyphBoxLeft[index].isNaN()) continue
            nativeSlowGlyphLayout(
                plan = plan,
                glyphMeasurer = glyphMeasurer,
                text = text,
                index = index,
            )?.let(plan.rasters::get)
            budget.afterWork()
        }
    }
}

private suspend fun nativePrewarmLyricLine(
    sourceLine: PipoLyricLine,
    lineWidthPx: Float,
    style: TextStyle,
    textAlign: TextAlign,
    textMeasurer: TextMeasurer,
    glyphMeasurer: TextMeasurer,
    density: Density,
    cache: NativeLyricPlanCache,
    warmGlyphs: Boolean,
    useNaturalSyllableWrap: Boolean,
    budget: NativeLyricPrewarmBudget,
): Boolean {
    val key = nativePreparedLyricKey(
        sourceLine,
        lineWidthPx,
        style,
        textAlign,
        useNaturalSyllableWrap,
    )
    val needsTimedPlan = sourceLine.chars.isNotEmpty()
    val needsGlyphWarm = warmGlyphs && needsTimedPlan
    if (cache.isReady(key, needsTimedPlan = needsTimedPlan, needsGlyphWarm = needsGlyphWarm)) return false
    val prepared = cache.get(key)
    val displayLine = prepared?.displayLine ?: nativeDisplayLyricLine(
        line = nativeAppleDisplayTimedLine(sourceLine),
        containerWidthPx = lineWidthPx,
        style = style,
        textMeasurer = textMeasurer,
        useNaturalSyllableWrap = useNaturalSyllableWrap,
    )
    val timedPlan = if (displayLine.chars.isNotEmpty()) {
        prepared?.timedPlan ?: run {
            val layout = nativeMeasurePreparedLayout(
                line = displayLine,
                style = style,
                textMeasurer = textMeasurer,
                widthPx = lineWidthPx.roundToInt(),
            )
            nativeTimedLyricPlan(
                layout = layout,
                chars = displayLine.chars,
                sourceChars = sourceLine.chars,
                density = density,
                rasterCache = cache.rasters,
            )
        }
    } else {
        null
    }
    cache.putPlan(
        key = key,
        displayLine = displayLine,
        timedPlan = timedPlan,
        glyphsWarmed = prepared?.glyphsWarmed == true,
    )
    // 在第一次让出帧前发布 layout/plan；待唱行此时进入窗口也可直接复用，
    // 不会因 glyph 仍在分批预热而同步重建同一份排版。
    budget.afterWork()
    if (needsGlyphWarm && timedPlan != null && prepared?.glyphsWarmed != true) {
        nativeWarmTimedPlan(timedPlan, glyphMeasurer, budget)
        cache.putPlan(key, displayLine, timedPlan, glyphsWarmed = true)
    }
    return true
}

private class NativeTimedLyricPlan(
    val rasters: NativeLyricRasterCache,
    val layout: TextLayoutResult,
    val segments: List<NativeLyricSegment>,
    val cssPx: Float,
    val rowTop: FloatArray,
    val rowBottom: FloatArray,
    val rowGlowClipTop: FloatArray,
    val rowGlowClipBottom: FloatArray,
    val segGlowClipLeft: FloatArray,
    val segGlowClipRight: FloatArray,
    val segSlow: FloatArray,
    val segLetterUnits: IntArray,
    val segLetterOrdinalStart: IntArray,
    val glyphEndOffsets: IntArray,
    val glyphBoxLeft: FloatArray,
    val glyphBoxRight: FloatArray,
    val glyphSharedInkLeft: FloatArray,
    val glyphStyle: TextStyle,
    val glyphLayouts: Array<TextLayoutResult?>,
    val segmentLayouts: Array<TextLayoutResult?>,
    val segmentInkLeft: FloatArray,
    val sweepFeatherPx: Float,
) {
    val glyphInkLeft = FloatArray(glyphLayouts.size)
    val glyphBaseline = FloatArray(glyphLayouts.size)
    val sweepBands = nativeRowSweepBands(
        segments = segments,
        rowCount = layout.lineCount,
        featherPx = sweepFeatherPx,
    )
    val animationStartMs: Long = segments.minOfOrNull { it.maskStartMs } ?: 0L
    val ordinaryAnimationEndMs: Long = segments.maxOfOrNull { segment ->
        maxOf(
            segment.maskEndMs,
            segment.wordStartMs + nativeOrdinaryMotionDurationMs(segment),
        )
    } ?: 0L
    val animationEndMs: Long = segments.indices.maxOfOrNull { index ->
        val segment = segments[index]
        if (segSlow[index] > 0f) {
            val units = segLetterUnits[index]
            val duration = nativeSlowMotionDurationMs(segment).toDouble()
            val lastLetterDelay = duration *
                (units - 1) / units * NATIVE_SLOW_LETTER_STAGGER_RATIO
            maxOf(
                segment.maskEndMs,
                segment.slowStartMs +
                    (lastLetterDelay + duration * NATIVE_SLOW_FLOAT_DURATION_RATIO).toLong(),
            )
        } else {
            maxOf(
                segment.maskEndMs,
                segment.wordStartMs + nativeOrdinaryMotionDurationMs(segment),
            )
        }
    } ?: 0L
}

// 整行共享一条扫色带，结构对齐 Apple Music（macOS Music.app 内置的 LyricsX）：每个视觉行
// 一张渐变遮罩，带宽固定（LyricsSpecs.lineProgressionGradientFeather = 30pt，全屏 38pt 字号
// 约 0.8em），不再按每个字自身宽度缩放，也不裁在单字内。每个音节开始时，前沿从上一音节
// 此刻所在的位置出发，在本音节时长内线性推到「音节右缘 + 带宽 × 超前系数」；快唱的短字
// 因此始终有大半条带罩在身后，字与字之间只变速、不跳位。音节间停顿时前沿停在上一个
// 目标；最后一个音节在自身时长内把渐变带推过行尾。前沿全部由媒体时刻解析求值，
// seek 与逐帧播放落在同一条轨迹上。
private class NativeRowSweepBand(
    private val starts: LongArray,
    private val durations: FloatArray,
    private val fromX: FloatArray,
    private val toX: FloatArray,
    private val restX: Float,
) {
    // 遮罩右缘：右缘往左一条带宽内是 sung→unsung 过渡，再往左全亮。
    fun frontAt(positionMs: Long): Float {
        if (starts.isEmpty() || positionMs < starts[0]) return restX
        var low = 0
        var high = starts.lastIndex
        while (low < high) {
            val middle = (low + high + 1) ushr 1
            if (starts[middle] <= positionMs) low = middle else high = middle - 1
        }
        return valueAt(low, positionMs)
    }

    fun valueAt(index: Int, positionMs: Long): Float {
        val t = ((positionMs - starts[index]).toFloat() / durations[index]).coerceIn(0f, 1f)
        return fromX[index] + (toX[index] - fromX[index]) * t
    }
}

private fun nativeRowSweepBands(
    segments: List<NativeLyricSegment>,
    rowCount: Int,
    featherPx: Float,
): Array<NativeRowSweepBand> = Array(rowCount) { row ->
    val rowSegments = segments.filter { it.line == row }
    // 同起点的中英文片段是同一条视觉行上的一个事件；不能让二分搜索只留下最后一段。
    val events = rowSegments.groupBy { it.maskStartMs }.entries.sortedBy { it.key }
    val count = events.size
    val starts = LongArray(count)
    val durations = FloatArray(count)
    val fromX = FloatArray(count)
    val toX = FloatArray(count)
    val restX = rowSegments.minOfOrNull { it.left } ?: 0f
    val band = NativeRowSweepBand(starts, durations, fromX, toX, restX)
    events.forEachIndexed { index, (startMs, simultaneous) ->
        val rightmost = simultaneous.maxBy { it.right }
        val endMs = simultaneous.maxOf { it.maskEndMs }
        val from = if (index == 0) restX else band.valueAt(index - 1, startMs)
        val targetX = if (index == events.lastIndex) {
            // 全亮边界在前沿左侧一条带宽，尾音结束时它应恰好到达本视觉行的右缘。
            rowSegments.maxOf { it.right } + featherPx
        } else {
            rightmost.right + featherPx * nativeSweepOvershoot(rightmost)
        }
        starts[index] = startMs
        durations[index] = (endMs - startMs).coerceAtLeast(1L).toFloat()
        fromX[index] = from
        // 超前系数随词长变化，相邻目标可能略向左回退；前沿只进不退。
        toX[index] = maxOf(from, targetX)
    }
    band
}

// 行内非末音节按词长给超前量：短词 0.5 条带，短音节 0.25，其余 0.12。
private fun nativeSweepOvershoot(segment: NativeLyricSegment): Float = when {
    segment.wordLength in 1..2 -> NATIVE_SWEEP_OVERSHOOT_SHORT_WORD
    nativeSweepCharCount(segment.timing.text) < 3 -> NATIVE_SWEEP_OVERSHOOT_SHORT_SYLLABLE
    else -> NATIVE_SWEEP_OVERSHOOT
}

private fun nativeSweepCharCount(text: String): Int {
    var count = 0
    var cursor = 0
    while (cursor < text.length) {
        val codePoint = text.codePointAt(cursor)
        if (!Character.isWhitespace(codePoint)) count++
        cursor += Character.charCount(codePoint)
    }
    return count
}

// 逐帧绘制要用的所有静态几何（段裁切边界、慢词字形盒、行上下沿、宽度参数）在排版
// 完成时一次算好：draw 每帧跑在 UI 线程，旧实现 per-frame 的布局查询与小对象分配
//（每段 new Bounds/SlowShape、每字 getBoundingBox + 字符串拼 key、filter 列表）
// 是稳定的 GC 压力与 CPU 热源——这正是“歌词页发热/掉帧”的组成部分。
private fun nativeTimedLyricPlan(
    layout: TextLayoutResult,
    chars: List<PipoLyricChar>,
    sourceChars: List<PipoLyricChar>,
    density: Density,
    rasterCache: NativeLyricRasterCache,
): NativeTimedLyricPlan {
    val segments = nativeLyricSegments(layout, chars, sourceChars)
    val style = layout.layoutInput.style
    val fontPx = with(density) { style.fontSize.toPx() }
    val cssPx = with(density) { 1.dp.toPx() }
    val segGlowClipLeft = FloatArray(segments.size)
    val segGlowClipRight = FloatArray(segments.size)
    // 只有光晕需要外围余量；正文由自身固定字形载体约束。
    val glyphClipPad = fontPx * NATIVE_GLYPH_HORIZONTAL_CLIP_PAD_EM
    val slowGlowClipPad = nativeSlowGlowClipPad(density)
    val slowGlowClipPadX = slowGlowClipPad + glyphClipPad
    segments.forEachIndexed { idx, segment ->
        segGlowClipLeft[idx] = segment.left - slowGlowClipPadX
        segGlowClipRight[idx] = segment.right + slowGlowClipPadX
    }
    val segSlow = FloatArray(segments.size) { idx ->
        nativeSlowWordAmount(
            displayToken = segments[idx].timing,
            sourceToken = segments[idx].sourceTiming,
        )
    }
    val text = layout.layoutInput.text.text
    val glyphEndOffsets = IntArray(text.length)
    val letterTimeline = IntArray(text.length + 1)
    if (segSlow.any { it > 0f }) {
        nativeForEachGrapheme(text) { start, end ->
            val ch = text[start]
            val visible = !nativeAppleStripsSyllableChar(ch) && !ch.isWhitespace() && !ch.isISOControl()
            glyphEndOffsets[start] = end
            val units = letterTimeline[start] + (if (visible) 1 else 0)
            for (offset in start + 1..end) letterTimeline[offset] = units
        }
    }
    val segLetterUnits = IntArray(segments.size)
    val segLetterOrdinalStart = IntArray(segments.size)
    val glyphBoxLeft = FloatArray(text.length) { Float.NaN }
    val glyphBoxRight = FloatArray(text.length) { Float.NaN }
    val glyphSharedInkLeft = FloatArray(text.length) { Float.NaN }
    segments.forEachIndexed { index, segment ->
        if (segSlow[index] <= 0f) return@forEachIndexed
        // 不拆开字形簇；遇到发音片段边界切进字形簇时保持普通词载体。
        if (glyphEndOffsets[segment.startChar] == 0 ||
            (segment.endChar < text.length && glyphEndOffsets[segment.endChar] == 0)
        ) {
            segSlow[index] = 0f
            return@forEachIndexed
        }
        val firstOrdinal = letterTimeline[segment.tokenStartChar]
        segLetterUnits[index] = (letterTimeline[segment.tokenEndChar] - firstOrdinal).coerceAtLeast(1)
        segLetterOrdinalStart[index] = letterTimeline[segment.startChar] - firstOrdinal
        for (i in segment.startChar until segment.endChar) {
            val end = glyphEndOffsets[i]
            if (end == 0) continue
            val ch = text[i]
            if (nativeAppleStripsSyllableChar(ch) || ch.isWhitespace() || ch.isISOControl()) continue
            var rawLeft = Float.POSITIVE_INFINITY
            var rawRight = Float.NEGATIVE_INFINITY
            for (offset in i until end) {
                val rawBox = layout.getBoundingBox(offset)
                if (rawBox.right <= rawBox.left) continue
                rawLeft = minOf(rawLeft, rawBox.left)
                rawRight = maxOf(rawRight, rawBox.right)
            }
            if (rawRight <= rawLeft) continue
            val box = nativeSlowGlyphVisualBox(
                layout = layout,
                segment = segment,
                index = i,
                endIndex = end,
                fallbackLeft = rawLeft,
                fallbackRight = rawRight,
            ) ?: continue
            glyphBoxLeft[i] = box.left
            glyphBoxRight[i] = box.right
            glyphSharedInkLeft[i] = rawLeft
        }
    }
    val rowTopArr = FloatArray(layout.lineCount) { layout.getLineTop(it) }
    val rowBottomArr = FloatArray(layout.lineCount) { layout.getLineBottom(it) }
    // 慢词光晕只绘制当前字形，不会把相邻行的整段 paragraph 染进来，因此它的纵向 clip
    // 不需要像普通 sweep slice 那样夹在相邻 line box 中间。给 blur 自然衰减的空间，
    // 否则第二行及之后的 glow 会被行边界切出水平硬线。
    val rowGlowClipTopArr = FloatArray(layout.lineCount) { line ->
        rowTopArr[line] - slowGlowClipPad
    }
    val rowGlowClipBottomArr = FloatArray(layout.lineCount) { line ->
        rowBottomArr[line] + slowGlowClipPad
    }
    return NativeTimedLyricPlan(
        rasters = rasterCache,
        layout = layout,
        segments = segments,
        cssPx = cssPx,
        rowTop = rowTopArr,
        rowBottom = rowBottomArr,
        rowGlowClipTop = rowGlowClipTopArr,
        rowGlowClipBottom = rowGlowClipBottomArr,
        segGlowClipLeft = segGlowClipLeft,
        segGlowClipRight = segGlowClipRight,
        segSlow = segSlow,
        segLetterUnits = segLetterUnits,
        segLetterOrdinalStart = segLetterOrdinalStart,
        glyphEndOffsets = glyphEndOffsets,
        glyphBoxLeft = glyphBoxLeft,
        glyphBoxRight = glyphBoxRight,
        glyphSharedInkLeft = glyphSharedInkLeft,
        glyphStyle = nativeTimedGlyphTextStyle(style),
        glyphLayouts = arrayOfNulls(text.length),
        segmentLayouts = arrayOfNulls(segments.size),
        segmentInkLeft = FloatArray(segments.size) { Float.NaN },
        sweepFeatherPx = fontPx * NATIVE_SWEEP_FEATHER_EM,
    )
}

private fun nativeTimedGlyphTextStyle(style: TextStyle): TextStyle {
    return style.copy(
        textAlign = TextAlign.Start,
        // Segment/glyph layouts are only used as offscreen paint carriers and
        // are baseline-aligned back to the real paragraph. Give those carriers
        // a taller internal line box so descenders survive Paragraph's own
        // bounds before any outer clip is involved.
        lineHeight = style.fontSize * NATIVE_TIMED_GLYPH_LINE_HEIGHT_EM,
        lineHeightStyle = LineHeightStyle(
            alignment = LineHeightStyle.Alignment.Center,
            trim = LineHeightStyle.Trim.None,
        ),
        platformStyle = PlatformTextStyle(includeFontPadding = true),
    )
}

private fun nativeSlowGlowClipPad(density: Density): Float {
    return with(density) {
        (NATIVE_SLOW_SHADOW_RADIUS_DP * NATIVE_SLOW_SHADOW_CLIP_RADIUS_MULTIPLIER).dp.toPx()
    }
}

private class NativeSweepStyle(
    val fg: Color,
    val unsung: Color,
    val accent: Color,
    val focus: Float,
    val hdr: LyricHdr?,
    val hdrFocus: Float,
    val darkText: Boolean,
    val trace: PlayerHdrTrace?,
)

private fun DrawScope.drawNativeTimedLyric(
    plan: NativeTimedLyricPlan,
    glyphMeasurer: TextMeasurer,
    positionMs: Long,
    fg: Color,
    fgUnsung: Color,
    lyricAccent: Color,
    hdr: LyricHdr?,
    hdrMix: Float,
    hdrTrace: PlayerHdrTrace?,
    isBackgroundVocal: Boolean,
    lineFocusProgress: Float,
    linePastProgress: Float,
    useMobileAppleProfile: Boolean,
    slowMotionEnabled: Boolean,
) {
    val layout = plan.layout
    val segments = plan.segments
    val inactiveLineColor = nativeInactiveLineColor(fg, fgUnsung, useMobileAppleProfile)
    val restingLineColor = lerp(
        inactiveLineColor,
        nativePastLineColor(fg, useMobileAppleProfile),
        linePastProgress.coerceIn(0f, 1f),
    )
    if (segments.isEmpty()) {
        val target = nativeCurrentLineColor(fg)
        drawText(layout, color = lerp(restingLineColor, target, lineFocusProgress.coerceIn(0f, 1f)))
        return
    }
    // 主词与副词在横竖屏都使用完整的已唱字色，未唱端点仍保留各自 profile。
    val focusProgress = lineFocusProgress.coerceIn(0f, 1f)
    // isPast 翻转不能直接替换 endpoint；否则最后一个尚未唱完的 token 会从
    // unsung 色瞬间跳到 past 色。整行只通过 focus/past 两条 100ms 进度连续过渡。
    val activeUnsungTarget = nativeTimedGradientUnsungColor(
        fg,
        isBackgroundVocal,
        useMobileAppleProfile,
    )
    val activeUnsung = lerp(restingLineColor, activeUnsungTarget, focusProgress)
    val activeSung = lerp(
        restingLineColor,
        fg,
        focusProgress,
    )
    val accentTint = if (lyricAccent != Color.Unspecified && lyricAccent.alpha > 0f && focusProgress > 0f) {
        // 与原黑/白字色混合并保留原来的 alpha 渐变，避免亮底的浅色或暗底的深色盖住笔画。
        lerp(
            activeSung.copy(alpha = 1f),
            lyricAccent.copy(alpha = 1f),
            0.40f * lyricAccent.alpha * focusProgress,
        )
    } else {
        Color.Unspecified
    }
    drawNativeSegmentSweepText(
        plan = plan,
        glyphMeasurer = glyphMeasurer,
        sweep = NativeSweepStyle(
            activeSung, activeUnsung, accentTint, focusProgress, hdr,
            focusProgress * hdrMix.coerceIn(0f, 1f), fg == Color.Black, hdrTrace,
        ),
        positionMs = positionMs,
        slowMotionEnabled = slowMotionEnabled,
    )
}

private fun DrawScope.drawNativeSegmentSweepText(
    plan: NativeTimedLyricPlan,
    glyphMeasurer: TextMeasurer,
    sweep: NativeSweepStyle,
    positionMs: Long,
    slowMotionEnabled: Boolean,
) {
    val segments = plan.segments
    val wordLiftPx = plan.cssPx * NATIVE_WORD_LIFT_DP
    var bandRow = -1
    var bandFront = 0f

    // 每个 timing segment 的未唱、扫色、唱完都使用同一字形载体，
    // 不再在整句裁片与独立字形之间切换，避免上浮前后基线/字距跳动。
    segments.forEachIndexed { index, segment ->
        // 同一视觉行的普通词与慢词共用一条色带，每行每帧只求一次前沿。
        if (segment.line != bandRow) {
            bandRow = segment.line
            bandFront = plan.sweepBands[bandRow].frontAt(positionMs)
        }
        val solidX = bandFront - plan.sweepFeatherPx
        val rampEndX = bandFront
        if (slowMotionEnabled && plan.segSlow[index] > 0f) {
            drawNativeSlowSegmentText(
                plan = plan,
                glyphMeasurer = glyphMeasurer,
                segmentIndex = index,
                slowAmount = plan.segSlow[index],
                motionPositionMs = positionMs,
                solidX = solidX,
                rampEndX = rampEndX,
                sweep = sweep,
            )
        } else {
            val liftProgress = nativeOrdinarySegmentLiftProgress(segment, positionMs)
            drawNativeIsolatedSegmentText(
                plan = plan,
                glyphMeasurer = glyphMeasurer,
                segmentIndex = index,
                contentLeft = segment.left,
                contentRight = segment.right,
                solidX = solidX,
                rampEndX = rampEndX,
                sweep = sweep,
                topLeft = Offset(0f, -wordLiftPx * liftProgress),
            )
        }
    }
}

// 未唱/扫色/唱完复用同一独立排版和固定栅格，并按原句 baseline 对齐。
// 渐变坐标换算为排版本地 X；只有 transform 改变屏幕位置。
private fun DrawScope.drawNativeIsolatedSegmentText(
    plan: NativeTimedLyricPlan,
    glyphMeasurer: TextMeasurer,
    segmentIndex: Int,
    contentLeft: Float,
    contentRight: Float,
    solidX: Float,
    rampEndX: Float,
    sweep: NativeSweepStyle,
    topLeft: Offset,
) {
    if (contentRight <= contentLeft) return
    val segment = plan.segments.getOrNull(segmentIndex) ?: return
    val segmentLayout = nativeSegmentTextLayout(plan, glyphMeasurer, segmentIndex) ?: return
    val inkLeft = plan.segmentInkLeft.getOrNull(segmentIndex)?.takeIf { it.isFinite() } ?: 0f
    // 位置仍由整句 Paragraph 度量；各状态都复用同一独立 TextLayout 的固定载体。
    // Latin glyph 常有正/负 side bearing，segment.left 是 advance + ink 的外包框，
    // 不能作为两套排版的共同原点；否则切入/退出动画时会水平跳 1px 左右。
    // 用原 Paragraph 的真实 ink left 对齐独立 layout 的 ink left，混排字体也保持原位。
    val originX = segment.sharedInkLeft - inkLeft + topLeft.x
    val y = plan.layout.getLineBaseline(segment.line) -
        segmentLayout.getLineBaseline(0) +
        topLeft.y
    drawNativeSweptText(
        rasters = plan.rasters,
        layout = segmentLayout,
        contentLeft = contentLeft,
        contentRight = contentRight,
        topLeft = Offset(originX, y),
        solidX = solidX,
        rampEndX = rampEndX,
        sweep = sweep,
    )
}

private fun nativeSegmentTextLayout(
    plan: NativeTimedLyricPlan,
    glyphMeasurer: TextMeasurer,
    segmentIndex: Int,
): TextLayoutResult? {
    if (segmentIndex !in plan.segmentLayouts.indices) return null
    plan.segmentLayouts[segmentIndex]?.let { return it }
    val segment = plan.segments.getOrNull(segmentIndex) ?: return null
    val text = plan.layout.layoutInput.text.text
    if (segment.startChar !in 0..text.length || segment.endChar !in 0..text.length || segment.startChar >= segment.endChar) {
        return null
    }
    val spanText = text.substring(segment.startChar, segment.endChar)
    if (spanText.isEmpty()) return null
    return runCatching {
        glyphMeasurer.measure(
            text = AnnotatedString(spanText),
            style = plan.glyphStyle,
            softWrap = false,
            overflow = TextOverflow.Visible,
            maxLines = 1,
        )
    }.getOrNull()?.also { spanLayout ->
        plan.segmentLayouts[segmentIndex] = spanLayout
        plan.segmentInkLeft[segmentIndex] = nativeLayoutInkLeft(spanLayout, spanText)
    }
}

private fun nativeLayoutInkLeft(
    layout: TextLayoutResult,
    text: String,
): Float {
    var left = Float.POSITIVE_INFINITY
    for (index in text.indices) {
        if (text[index].isWhitespace() || text[index].isISOControl()) continue
        val box = layout.getBoundingBox(index)
        if (box.right > box.left) {
            left = minOf(left, box.left)
        }
    }
    return if (left.isFinite()) left else 0f
}

// 封面色只出现在共享扫色带内。两端保持原色，扫过后不留下染色。
internal fun nativeSweepTransitionBrush(
    fg: Color,
    activeUnsung: Color,
    accentTint: Color,
    startX: Float,
    endX: Float,
): Brush {
    fun tintAt(position: Float, strength: Float): Color {
        val base = lerp(fg, activeUnsung, position)
        return lerp(base, accentTint.copy(alpha = base.alpha), strength)
    }
    val stops = if (accentTint == Color.Unspecified) {
        arrayOf(0f to fg, 1f to activeUnsung)
    } else {
        arrayOf(
            0f to fg,
            0.24f to tintAt(0.24f, 0.42f),
            0.48f to tintAt(0.48f, 1f),
            0.76f to tintAt(0.76f, 0.42f),
            1f to activeUnsung,
        )
    }
    return Brush.horizontalGradient(
        colorStops = stops,
        startX = startX,
        endX = endX.coerceAtLeast(startX + 1f),
        tileMode = TileMode.Clamp,
    )
}

@Composable
private fun NativeInterludeDots(
    interlude: NativeLyricSlot.Interlude,
    clockState: State<Float>,
    offsetMs: Long,
    color: Color,
    dotSize: Dp,
    dotGap: Dp,
    width: Dp,
    height: Dp,
    alignEnd: Boolean,
) {
    Canvas(modifier = Modifier.size(width = width, height = height)) {
        val progress = nativeInterludeProgress(
            interlude = interlude,
            positionMs = nativeRenderPositionMs(clockState.value) + offsetMs,
        )
        if (progress.alpha <= 0.001f) return@Canvas
        val dot = dotSize.toPx()
        val gap = dotGap.toPx()
        val radius = dot / 2f
        val groupWidth = dot * NATIVE_INTERLUDE_DOT_COUNT + gap * (NATIVE_INTERLUDE_DOT_COUNT - 1f)
        val startX = if (alignEnd) {
            size.width - groupWidth + radius
        } else {
            radius
        }
        val centerY = size.height / 2f
        val centers = floatArrayOf(
            startX,
            startX + dot + gap,
            startX + (dot + gap) * 2f,
        )
        val pivot = if (alignEnd) Offset(size.width, centerY) else Offset(0f, centerY)
        scale(progress.scale, pivot = pivot) {
            centers.forEachIndexed { idx, centerX ->
                drawCircle(
                    color = color.copy(alpha = progress.dotAlphas[idx] * progress.alpha),
                    radius = radius,
                    center = Offset(centerX, centerY),
                )
            }
        }
    }
}

private data class NativeInterludeProgress(
    val alpha: Float,
    val scale: Float,
    val dotAlphas: FloatArray,
)

private fun nativeInterludeProgress(
    interlude: NativeLyricSlot.Interlude,
    positionMs: Long,
): NativeInterludeProgress {
    val duration = (interlude.endMs - interlude.startMs).coerceAtLeast(1L).toFloat()
    val rawCurrent = (positionMs - interlude.startMs).toFloat()
    val current = rawCurrent.coerceIn(0f, duration)
    val alpha = if (rawCurrent >= duration) {
        0f
    } else {
        1f - nativeAppleInterludeEndCollapse01(current, duration)
    }
    val dotStepMs = (duration / NATIVE_INTERLUDE_DOT_COUNT).coerceAtLeast(1f)
    val dot0 = nativeAppleInterludeDotAlpha(current, dotStepMs, 0)
    val dot1 = nativeAppleInterludeDotAlpha(current, dotStepMs, 1)
    val dot2 = nativeAppleInterludeDotAlpha(current, dotStepMs, 2)
    return NativeInterludeProgress(
        alpha = alpha,
        scale = nativeAppleInterludeScale(
            current = current,
            duration = duration,
            isCurrent = rawCurrent >= 0f && rawCurrent < duration,
        ),
        dotAlphas = floatArrayOf(dot0.coerceIn(0f, 1f), dot1.coerceIn(0f, 1f), dot2.coerceIn(0f, 1f)),
    )
}

private fun nativeAppleInterludeScale(
    current: Float,
    duration: Float,
    isCurrent: Boolean,
): Float {
    if (!isCurrent) return 1f
    val remaining = duration - current
    // Apple Music interlude preview: current runs a slow heartbeat; the ending
    // swells from the heartbeat's exact boundary scale, then collapses right as
    // Apple's +250ms current-line lookahead hands focus to the next lyric.
    return if (remaining < NATIVE_INTERLUDE_ENDING_MS) {
        val endingElapsed = (NATIVE_INTERLUDE_ENDING_MS - remaining).coerceAtLeast(0f)
        if (endingElapsed <= NATIVE_INTERLUDE_END_GROW_MS) {
            val t = NATIVE_CSS_EASE_IN.transform((endingElapsed / NATIVE_INTERLUDE_END_GROW_MS).coerceIn(0f, 1f))
            val startScale = nativeAppleInterludeHeartbeatScale(
                (duration - NATIVE_INTERLUDE_ENDING_MS).coerceAtLeast(0f),
            )
            startScale + (NATIVE_INTERLUDE_END_SCALE_PEAK - startScale) * t
        } else {
            val collapseRaw = ((endingElapsed - NATIVE_INTERLUDE_END_GROW_MS) / NATIVE_INTERLUDE_END_COLLAPSE_MS)
                .coerceIn(0f, 1f)
            val t = 1f - (1f - collapseRaw) * (1f - collapseRaw)
            NATIVE_INTERLUDE_END_SCALE_PEAK * (1f - t)
        }
    } else {
        nativeAppleInterludeHeartbeatScale(current)
    }.coerceIn(0f, NATIVE_INTERLUDE_MAX_SCALE)
}

private fun nativeAppleInterludeHeartbeatScale(current: Float): Float {
    val phase = nativeCyclicPhase(current, NATIVE_INTERLUDE_HEARTBEAT_MS)
    return if (phase <= 0.5f) {
        val t = NATIVE_CSS_EASE_IN.transform((phase / 0.5f).coerceIn(0f, 1f))
        1f + (NATIVE_INTERLUDE_HEARTBEAT_PEAK_SCALE - 1f) * t
    } else {
        val t = NATIVE_CSS_EASE_IN.transform(((phase - 0.5f) / 0.5f).coerceIn(0f, 1f))
        NATIVE_INTERLUDE_HEARTBEAT_PEAK_SCALE -
            (NATIVE_INTERLUDE_HEARTBEAT_PEAK_SCALE - 1f) * t
    }
}

private fun nativeCyclicPhase(elapsedMs: Float, periodMs: Float): Float {
    if (periodMs <= 0f) return 1f
    return ((elapsedMs % periodMs) / periodMs).coerceIn(0f, 1f)
}

private fun nativeAppleInterludeEndCollapse01(current: Float, duration: Float): Float {
    val endingElapsed = (current - (duration - NATIVE_INTERLUDE_ENDING_MS)).coerceAtLeast(0f)
    val collapseRaw = ((endingElapsed - NATIVE_INTERLUDE_END_GROW_MS) / NATIVE_INTERLUDE_END_COLLAPSE_MS)
        .coerceIn(0f, 1f)
    return 1f - (1f - collapseRaw) * (1f - collapseRaw)
}

private fun nativeAppleInterludeDotAlpha(
    current: Float,
    dotStepMs: Float,
    dotIndex: Int,
): Float {
    val threshold = dotStepMs * dotIndex
    // Apple Web toggles `.dot--current`, sets an inline
    // `transition-duration:${(end-begin)/3}ms`, and only declares
    // `transition-property:opacity`, so the opacity ramp uses CSS's default
    // `ease` timing-function.
    val t = NATIVE_CSS_DEFAULT_EASE.transform(((current - threshold) / dotStepMs).coerceIn(0f, 1f))
    return NATIVE_INTERLUDE_DOT_INACTIVE_ALPHA +
        (1f - NATIVE_INTERLUDE_DOT_INACTIVE_ALPHA) * t
}

private fun DrawScope.drawNativeSlowSegmentText(
    plan: NativeTimedLyricPlan,
    glyphMeasurer: TextMeasurer,
    segmentIndex: Int,
    slowAmount: Float,
    motionPositionMs: Long,
    solidX: Float,
    rampEndX: Float,
    sweep: NativeSweepStyle,
) {
    val glowVisibility = sweep.focus
    // Apple Web 使用固定 1s 的逐字强调；这里参考 AMLL 的长音包络与 additive float，
    // 让长词持续运动、相邻字母充分重叠。两条运动均由同一个媒体位置解析求值，
    // 直接合成矩阵，不启动独立时钟，也不改变歌词源的发音/扫色时序。
    val layout = plan.layout
    val segment = plan.segments[segmentIndex]
    val lineTop = plan.rowTop[segment.line]
    val lineBottom = plan.rowBottom[segment.line]

    val text = layout.layoutInput.text.text
    val clipTop = plan.rowGlowClipTop[segment.line]
    val clipBottom = plan.rowGlowClipBottom[segment.line]
    val glyphCenterY = (lineTop + lineBottom) * 0.5f
    val glowClipLeft = plan.segGlowClipLeft[segmentIndex]
    val glowClipRight = plan.segGlowClipRight[segmentIndex]
    val lineBaseline = layout.getLineBaseline(segment.line)

    val segStartMs = segment.slowStartMs
    val motionDurationMs = nativeSlowMotionDurationMs(segment)
    val empGain = slowAmount.coerceIn(0f, 1f)
    // 这些是 CSS 固定 px keyframe，不应随移动端字号从 22 放到 34 后再同比放大。
    val cssPxToLocal = plan.cssPx
    val letterUnits = plan.segLetterUnits[segmentIndex]
    val letterStepMs = motionDurationMs / letterUnits.toFloat() * NATIVE_SLOW_LETTER_STAGGER_RATIO
    val baseLift = nativeSegmentLiftProgress(segment, motionPositionMs)
    // 颜色读取整行共享色带（solidX/rampEndX），形变错峰不改扫色速度。
    var glyphOrdinal = plan.segLetterOrdinalStart[segmentIndex]
    for (i in segment.startChar until segment.endChar) {
        val boxLeft = plan.glyphBoxLeft[i]
        if (boxLeft.isNaN()) continue
        val boxRight = plan.glyphBoxRight[i]
        val sharedInkLeft = plan.glyphSharedInkLeft.getOrNull(i)
            ?.takeIf { it.isFinite() }
            ?: boxLeft
        val currentGlyphOrdinal = glyphOrdinal
        glyphOrdinal++
        val motionLetterStartMs = segStartMs.toFloat() + letterStepMs * currentGlyphOrdinal
        // 光效和形变保留平滑尾程，扫色独立读取同一媒体时刻的真实发音进度。
        val elapsedMs = motionPositionMs.toFloat() - motionLetterStartMs
        val phase = (elapsedMs / motionDurationMs).coerceIn(0f, 1f)
        val floatPhase = (elapsedMs / (motionDurationMs * NATIVE_SLOW_FLOAT_DURATION_RATIO))
            .coerceIn(0f, 1f)
        val glyphLayout = nativeSlowGlyphLayout(
            plan = plan,
            glyphMeasurer = glyphMeasurer,
            text = text,
            index = i,
        ) ?: continue
        val glyphOrigin = Offset(
            x = sharedInkLeft - plan.glyphInkLeft[i],
            y = lineBaseline - plan.glyphBaseline[i],
        )
        // 未开始/已收尾的字复用原字形栅格，跳过逐字矩阵、渐变和光晕计算。
        // 保留同一个字形载体和原始 baseline，切入动态分支时不会换排版或跳位置。
        if (phase <= 0f && rampEndX <= boxLeft) {
            drawNativeStableText(
                plan.rasters,
                glyphLayout,
                color = sweep.unsung,
                topLeft = glyphOrigin + Offset(0f, -cssPxToLocal * NATIVE_SLOW_LIFT_SETTLE_WEB_PX * baseLift),
            )
            continue
        }
        if (floatPhase >= 1f && solidX >= boxRight) {
            drawNativeStableText(
                plan.rasters,
                glyphLayout,
                color = sweep.fg,
                sweep = sweep,
                topLeft = glyphOrigin + Offset(0f, -cssPxToLocal * empGain * NATIVE_SLOW_LIFT_SETTLE_WEB_PX),
            )
            continue
        }
        val emphasis = (if (phase < 0.5f) {
            NATIVE_SLOW_ATTACK_EASE.transform(phase * 2f)
        } else {
            1f - NATIVE_SLOW_RELEASE_EASE.transform((phase - 0.5f) * 2f)
        }) * empGain
        val floatLift = kotlin.math.sin(floatPhase * kotlin.math.PI).toFloat()
        val motionEmPx = cssPxToLocal * NATIVE_APPLE_WEB_LINE_FONT_PX
        val letterScaleValue = 1f + (NATIVE_SLOW_SCALE_PEAK - 1f) * emphasis
        val letterTranslateXPx = motionEmPx * NATIVE_SLOW_SPREAD_EM * emphasis *
            (currentGlyphOrdinal - (letterUnits - 1) * 0.5f)
        val letterTranslateYPx = -cssPxToLocal * NATIVE_SLOW_LIFT_SETTLE_WEB_PX * baseLift -
            motionEmPx * (NATIVE_SLOW_FLOAT_EM * floatLift * empGain + NATIVE_SLOW_SHAPE_LIFT_EM * emphasis)
        // 固定 blur 半径，只连续改变光晕透明度，避免每帧以新半径重建阴影。
        val shadowBlurPx = cssPxToLocal * NATIVE_SLOW_SHADOW_RADIUS_DP
        val shadowOpacity = NATIVE_SLOW_SHADOW_PEAK_ALPHA * emphasis
        val glyphCenter = (boxLeft + boxRight) * 0.5f
        // 反算到字形变换前的坐标，字形放大/移位时扫色带仍留在原视觉行坐标。
        fun inverseGlyphX(x: Float): Float = glyphCenter +
            (x - letterTranslateXPx - glyphCenter) / letterScaleValue
        fun DrawScope.drawGlyph(lineTopLeft: Offset) {
            val glyphTopLeft = Offset(
                // 与普通 segment 一样，逐字母排版也锚定回原 Paragraph 的 ink left。
                // 尤其是中英文混排时，不能用包含 advance side bearing 的 boxLeft；
                // 否则 1.05 scale 进入/退出前后会看成字母左右抖动。
                x = glyphOrigin.x + lineTopLeft.x,
                // 用 baseline 对齐而非 line-top 对齐：慢词逐字母走“单字符独立布局”，它永远按
                // 首行度量（首行通常 trim 掉顶部 leading）；而整段布局第 2、3 行的 line box 含
                // 完整顶部 leading。按 getLineTop 对齐时首行恰好对得上，但从第二行起单字符字形
                // 贴 line box 顶绘制、比同行快词整体偏上（“一行没事、两三行从第二行起错位”的根因）。
                // baseline 不受 leading/trim 影响，对齐到整段对应行 baseline 即与快词同底；
                // 这里只改 y 参考点，不动单字符布局本身。
                y = glyphOrigin.y + lineTopLeft.y,
            )
            if (shadowOpacity * glowVisibility > 0.004f && shadowBlurPx > 0.2f) {
                drawNativeSlowGlyphGlow(
                    glyphLayout = glyphLayout,
                    topLeft = glyphTopLeft,
                    blurPx = shadowBlurPx,
                    opacity = shadowOpacity * glowVisibility,
                    clipTop = clipTop,
                    clipBottom = clipBottom,
                    glowLeft = glowClipLeft,
                    glowRight = glowClipRight,
                )
            }
            drawNativeSweptText(
                rasters = plan.rasters,
                layout = glyphLayout,
                contentLeft = boxLeft,
                contentRight = boxRight,
                topLeft = glyphTopLeft,
                sweep = sweep,
                emphasis = emphasis,
                solidX = inverseGlyphX(solidX),
                rampEndX = inverseGlyphX(rampEndX),
            )
        }

        translate(left = letterTranslateXPx, top = letterTranslateYPx) {
            scale(
                scaleX = letterScaleValue,
                scaleY = letterScaleValue,
                pivot = Offset(glyphCenter, glyphCenterY),
            ) {
                drawGlyph(lineTopLeft = Offset.Zero)
            }
        }
    }

}

// 普通词与慢词字形共用同一条横向扫色，按各自排版锚点把行坐标转为字形本地坐标。
private fun DrawScope.drawNativeSweptText(
    rasters: NativeLyricRasterCache,
    layout: TextLayoutResult,
    contentLeft: Float,
    contentRight: Float,
    topLeft: Offset,
    solidX: Float,
    rampEndX: Float,
    sweep: NativeSweepStyle,
    emphasis: Float = 0f,
) {
    if (contentRight <= contentLeft) return
    when {
        solidX >= contentRight -> drawNativeStableText(
            rasters, layout, color = sweep.fg, topLeft = topLeft, sweep = sweep, emphasis = emphasis,
        )
        rampEndX <= contentLeft -> drawNativeStableText(rasters, layout, color = sweep.unsung, topLeft = topLeft)
        else -> {
            val brush = nativeSweepTransitionBrush(
                fg = sweep.fg,
                activeUnsung = sweep.unsung,
                accentTint = sweep.accent,
                startX = solidX - topLeft.x,
                endX = rampEndX - topLeft.x,
            )
            drawNativeStableText(
                rasters, layout, brush = brush, topLeft = topLeft,
                sweep = sweep, emphasis = emphasis,
                sweepStart = solidX - topLeft.x, sweepEnd = rampEndX - topLeft.x,
            )
        }
    }
}

// Apple 的单层白色 text-shadow。这里只画光晕，正文使用不带阴影的固定字形栅格，
// 不会把本次 shadow 状态带进正文。安全范围按行坐标计算，不再叠加字母 baseline。
private fun DrawScope.drawNativeSlowGlyphGlow(
    glyphLayout: TextLayoutResult,
    topLeft: Offset,
    blurPx: Float,
    opacity: Float,
    clipTop: Float,
    clipBottom: Float,
    glowLeft: Float,
    glowRight: Float,
) {
    if (opacity <= 0.004f || blurPx <= 0.2f) return
    if (glowRight <= glowLeft || clipBottom <= clipTop) return
    val carrier = Color.White.copy(alpha = NATIVE_SLOW_GLOW_FILL_ALPHA)
    nativeClipTextRect(glowLeft, clipTop, glowRight, clipBottom) {
        drawText(
            glyphLayout,
            color = carrier,
            topLeft = topLeft,
            shadow = Shadow(
                color = Color.White.copy(alpha = opacity.coerceIn(0f, 1f)),
                offset = Offset.Zero,
                blurRadius = blurPx,
            ),
        )
    }
}

private fun nativeSlowGlyphLayout(
    plan: NativeTimedLyricPlan,
    glyphMeasurer: TextMeasurer,
    text: String,
    index: Int,
): TextLayoutResult? {
    plan.glyphLayouts[index]?.let { return it }
    return runCatching {
        glyphMeasurer.measure(
            text = AnnotatedString(text.substring(index, plan.glyphEndOffsets[index])),
            style = plan.glyphStyle,
            softWrap = false,
            overflow = TextOverflow.Visible,
            maxLines = 1,
        )
    }.getOrNull()?.also {
        plan.glyphLayouts[index] = it
        plan.glyphInkLeft[index] = it.getBoundingBox(0).left
        plan.glyphBaseline[index] = it.getLineBaseline(0)
    }
}

private inline fun DrawScope.nativeClipTextRect(
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    block: DrawScope.() -> Unit,
) {
    val safeLeft = kotlin.math.floor(left.toDouble()).toFloat()
    val safeTop = kotlin.math.floor(top.toDouble()).toFloat()
    val safeRight = kotlin.math.ceil(right.toDouble()).toFloat()
    val safeBottom = kotlin.math.ceil(bottom.toDouble()).toFloat()
    if (safeRight <= safeLeft || safeBottom <= safeTop) return
    clipRect(safeLeft, safeTop, safeRight, safeBottom, block = block)
}

private fun nativeRowScale(positionFocus: Float, currentLineScale: Float): Float {
    return 1f + (currentLineScale - 1f) *
        positionFocus.coerceIn(0f, NATIVE_LINE_TRANSFORM_PROGRESS_MAX)
}

private data class NativeSlowGlyphVisualBox(
    val left: Float,
    val right: Float,
) {
    val center: Float
        get() = (left + right) * 0.5f
}

private fun nativeSlowGlyphVisualBox(
    layout: TextLayoutResult,
    segment: NativeLyricSegment,
    index: Int,
    endIndex: Int,
    fallbackLeft: Float,
    fallbackRight: Float,
): NativeSlowGlyphVisualBox? {
    val startX = layout.getHorizontalPosition(index, usePrimaryDirection = true)
    val endX = if (layout.getLineForOffset(endIndex) == segment.line) {
        layout.getHorizontalPosition(endIndex, usePrimaryDirection = true)
    } else {
        if (startX <= fallbackLeft) fallbackRight else fallbackLeft
    }
    val advanceLeft = minOf(startX, endX).coerceIn(segment.left, segment.right)
    val advanceRight = maxOf(startX, endX).coerceIn(segment.left, segment.right)
    val fallbackClampedLeft = fallbackLeft.coerceIn(segment.left, segment.right)
    val fallbackClampedRight = fallbackRight.coerceIn(segment.left, segment.right)
    val inkLeft = minOf(advanceLeft, fallbackClampedLeft)
    val inkRight = maxOf(advanceRight, fallbackClampedRight)
    if (inkRight - inkLeft >= NATIVE_SLOW_GLYPH_MIN_ADVANCE_PX) {
        return NativeSlowGlyphVisualBox(inkLeft, inkRight)
    }
    return null
}


private data class NativeLyricSegment(
    val timing: PipoLyricChar,
    val sourceTiming: PipoLyricChar,
    val line: Int,
    val left: Float,
    val right: Float,
    val sharedInkLeft: Float,
    val maskStartMs: Long,
    val maskEndMs: Long,
    val wordStartMs: Long,
    val wordEndMs: Long,
    val slowStartMs: Long,
    val slowEndMs: Long,
    // 所属整词的可见字符数（Apple Syllable.wordLength），决定色带超前量。
    val wordLength: Int,
    val tokenStartChar: Int,
    val tokenEndChar: Int,
    val startChar: Int,
    val endChar: Int,
)

private data class NativePronunciationSlice(
    val timing: PipoLyricChar,
    val sourceTiming: PipoLyricChar,
    val startOffset: Int,
    val endOffset: Int,
)

private fun nativeLyricSegments(
    layout: TextLayoutResult,
    chars: List<PipoLyricChar>,
    sourceChars: List<PipoLyricChar>,
): List<NativeLyricSegment> {
    val text = layout.layoutInput.text.text
    if (text.isEmpty() || chars.isEmpty()) return emptyList()
    val segments = ArrayList<NativeLyricSegment>(chars.size)
    var cursor = 0
    chars.forEachIndexed { index, timing ->
        val sourceTiming = sourceChars.getOrNull(index) ?: timing
        val start = cursor.coerceAtMost(text.length)
        val end = (cursor + timing.text.length).coerceAtMost(text.length)
        cursor = end
        if (start >= end) return@forEachIndexed
        val pronunciationSlices = nativePronunciationSlices(
            timing = timing,
            sourceTiming = sourceTiming,
        )
        pronunciationSlices.forEach { slice ->
            val sliceStart = (start + slice.startOffset).coerceIn(start, end)
            val sliceEnd = (start + slice.endOffset).coerceIn(sliceStart, end)
            var segStart = sliceStart
            while (segStart < sliceEnd) {
                val line = layout.getLineForOffset(segStart)
                val lineEnd = minOf(
                    sliceEnd,
                    layout.getLineEnd(line, visibleEnd = true).coerceAtLeast(segStart + 1),
                )
                nativeAddSegment(
                    out = segments,
                    layout = layout,
                    timing = slice.timing,
                    sourceTiming = slice.sourceTiming,
                    wordStartMs = sourceTiming.startMs,
                    wordEndMs = sourceTiming.effectiveEndMs(),
                    wordLength = nativeSweepCharCount(timing.text),
                    start = segStart,
                    end = lineEnd,
                    tokenStart = sliceStart,
                    tokenEnd = sliceEnd,
                    line = line,
                )
                segStart = lineEnd
            }
        }
    }
    return segments
}

/**
 * Parser 为了排版会把无空格的英文 span 合回一个单词，但原 span 的发音起止仍保存在
 * timingParts。这里把可靠且能与显示文本精确对齐的 parts 恢复成动画片段；显示字符串
 * 不拆，因此单词宽度、换行和字距完全不变。无法精确映射时保守回退到原 token。
 */
private fun nativePronunciationSlices(
    timing: PipoLyricChar,
    sourceTiming: PipoLyricChar,
): List<NativePronunciationSlice> {
    fun fallback(): List<NativePronunciationSlice> {
        return listOf(
            NativePronunciationSlice(
                timing = timing,
                sourceTiming = sourceTiming,
                startOffset = 0,
                endOffset = timing.text.length,
            ),
        )
    }

    val parts = sourceTiming.timingPartsForProgress()
    if (parts.size <= 1) return fallback()
    var previousStartMs = Long.MIN_VALUE
    val displayParts = ArrayList<String>(parts.size)
    for (part in parts) {
        if (part.text.isEmpty() || part.durationMs <= 0L || part.startMs < previousStartMs) {
            return fallback()
        }
        previousStartMs = part.startMs
        displayParts.add(nativeAppleSyllableDisplayText(part.text))
    }
    if (displayParts.joinToString(separator = "") != timing.text) return fallback()

    val slices = ArrayList<NativePronunciationSlice>(parts.size)
    var offset = 0
    var pendingStartOffset: Int? = null
    val pendingParts = ArrayList<PipoLyricTimingPart>()

    fun appendSlice(
        startOffset: Int,
        endOffset: Int,
        includedParts: List<PipoLyricTimingPart>,
    ) {
        if (endOffset <= startOffset || includedParts.isEmpty()) return
        val sliceDisplayText = timing.text.substring(startOffset, endOffset)
        val sliceSourceText = includedParts.joinToString(separator = "") { it.text }
        val sliceStartMs = includedParts.minOf { it.startMs }
        val sliceEndMs = includedParts.maxOf { part ->
            part.startMs + part.durationMs.coerceAtLeast(1L)
        }.coerceAtLeast(sliceStartMs + 1L)
        slices.add(
            NativePronunciationSlice(
                timing = PipoLyricChar(
                    startMs = sliceStartMs,
                    durationMs = sliceEndMs - sliceStartMs,
                    text = sliceDisplayText,
                    timingParts = includedParts,
                ),
                sourceTiming = PipoLyricChar(
                    startMs = sliceStartMs,
                    durationMs = sliceEndMs - sliceStartMs,
                    text = sliceSourceText,
                    timingParts = includedParts,
                ),
                startOffset = startOffset,
                endOffset = endOffset,
            ),
        )
    }

    parts.forEachIndexed { index, part ->
        val displayPart = displayParts[index]
        val partStartOffset = offset
        val partEndOffset = offset + displayPart.length
        offset = partEndOffset
        val hasPronunciation = displayPart.any(::nativeIsPronunciationChar)
        when {
            hasPronunciation -> {
                val startOffset = pendingStartOffset ?: partStartOffset
                val included = if (pendingParts.isEmpty()) {
                    listOf(part)
                } else {
                    pendingParts.toList() + part
                }
                appendSlice(startOffset, partEndOffset, included)
                pendingStartOffset = null
                pendingParts.clear()
            }
            slices.isNotEmpty() -> {
                val previous = slices.removeAt(slices.lastIndex)
                val included = previous.sourceTiming.timingPartsForProgress() + part
                appendSlice(previous.startOffset, partEndOffset, included)
            }
            else -> {
                if (pendingStartOffset == null) pendingStartOffset = partStartOffset
                pendingParts.add(part)
            }
        }
    }
    if (pendingParts.isNotEmpty() && slices.isNotEmpty()) {
        val previous = slices.removeAt(slices.lastIndex)
        val included = previous.sourceTiming.timingPartsForProgress() + pendingParts
        appendSlice(previous.startOffset, timing.text.length, included)
    }
    return slices.takeIf {
        it.isNotEmpty() &&
            it.first().startOffset == 0 &&
            it.last().endOffset == timing.text.length
    } ?: fallback()
}

private fun nativeAddSegment(
    out: MutableList<NativeLyricSegment>,
    layout: TextLayoutResult,
    timing: PipoLyricChar,
    sourceTiming: PipoLyricChar,
    wordStartMs: Long,
    wordEndMs: Long,
    wordLength: Int,
    start: Int,
    end: Int,
    tokenStart: Int,
    tokenEnd: Int,
    line: Int,
) {
    val text = layout.layoutInput.text.text
    var left = Float.POSITIVE_INFINITY
    var right = Float.NEGATIVE_INFINITY
    var sharedInkLeft = Float.POSITIVE_INFINITY
    for (i in start until end) {
        // Apple 的 gradient 宽度来自整个 `.syllable` inline box，不是 glyph ink bounds。
        // 只合并 getBoundingBox() 墨迹会让窄字/标点的右缘偏左，色带目标随之提前。
        // 这里使用每个字符的 advance 区间，并把负悬伸墨迹并入安全边界；尾随空白仍
        // 不属于 syllable（Apple 把词间距放在 outer group 的 ::after）。
        if (i in text.indices && (text[i].isWhitespace() || text[i].isISOControl())) continue
        val advanceStart = layout.getHorizontalPosition(i, usePrimaryDirection = true)
        val advanceEnd = layout.getHorizontalPosition((i + 1).coerceAtMost(text.length), usePrimaryDirection = true)
        val box = layout.getBoundingBox(i)
        if (box.right > box.left) {
            sharedInkLeft = minOf(sharedInkLeft, box.left)
        }
        val glyphLeft = minOf(advanceStart, advanceEnd, box.left)
        val glyphRight = maxOf(advanceStart, advanceEnd, box.right)
        if (glyphRight <= glyphLeft) continue
        left = minOf(left, glyphLeft)
        right = maxOf(right, glyphRight)
    }
    if (left.isFinite() && right.isFinite() && right > left) {
        // Apple puts timing on the whole `.syllable` span (`data-delay` + `data-duration`).
        // We may split the same token only for Android line geometry, but every piece must keep
        // the token's full animation clock; otherwise a wrapped/trimmed word gets compressed and
        // looks like it sweeps in a single frame.
        val slowDuration = nativeSlowSyllableDurationMs(sourceTiming).toFloat()
        val slowStartMs = sourceTiming.startMs
        val slowEndMs = (sourceTiming.startMs + slowDuration)
            .toLong()
            .coerceAtMost(sourceTiming.effectiveEndMs())
            .coerceAtLeast(sourceTiming.startMs + 1L)
        out.add(
            NativeLyricSegment(
                timing = timing,
                sourceTiming = sourceTiming,
                line = line,
                left = left,
                right = right,
                sharedInkLeft = if (sharedInkLeft.isFinite()) sharedInkLeft else left,
                maskStartMs = timing.startMs,
                maskEndMs = nativeAppleSyllableEndMs(timing),
                wordStartMs = wordStartMs,
                wordEndMs = wordEndMs,
                slowStartMs = slowStartMs,
                slowEndMs = slowEndMs,
                wordLength = wordLength,
                tokenStartChar = tokenStart,
                tokenEndChar = tokenEnd,
                startChar = start,
                endChar = end,
            ),
        )
    }
}

private fun nativeIsPronunciationChar(ch: Char): Boolean {
    return ch.isLetterOrDigit() || nativeIsCjkChar(ch)
}

// 普通词参考 AMLL float：至少 1s 的 ease-out 上浮，快速短词在停顿期间仍有运动
// 尾程，后续词接力时不会整句反复起停。拆开的 timing parts 共享完整词的运动窗口，
// 颜色依旧由各片段真实起止求值；不增加播放延迟或提前高亮。
private fun nativeOrdinaryMotionDurationMs(segment: NativeLyricSegment): Long =
    (segment.wordEndMs - segment.wordStartMs).coerceAtLeast(NATIVE_ORDINARY_LIFT_MIN_DURATION_MS)

private fun nativeOrdinarySegmentLiftProgress(segment: NativeLyricSegment, positionMs: Long): Float =
    NATIVE_ORDINARY_LIFT_EASE.transform(
        ((positionMs - segment.wordStartMs).toFloat() / nativeOrdinaryMotionDurationMs(segment).toFloat())
            .coerceIn(0f, 1f),
    )

// 慢词的基础落点沿用已有 600ms 包络，额外形变和浮动由慢词自身时长决定。
private fun nativeSegmentLiftProgress(
    segment: NativeLyricSegment,
    positionMs: Long,
): Float {
    return nativeSmoothLiftProgress(
        (positionMs - segment.wordStartMs).toFloat() /
            NATIVE_WORD_LIFT_DURATION_MS.toFloat(),
    )
}

private fun nativeSmoothLiftProgress(progress: Float): Float {
    val t = progress.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

private fun nativeAppleSyllableEndMs(token: PipoLyricChar): Long {
    return (token.startMs + token.durationMs.coerceAtLeast(1L)).coerceAtLeast(token.startMs + 1L)
}

private fun nativeSlowSyllableDurationMs(token: PipoLyricChar): Long {
    // Apple Web uses `word.end - word.begin` for emphasis. Android sometimes
    // merges split YRC fragments into one visual word; the effective duration
    // is the closest local equivalent to Apple's full word begin/end.
    return token.effectiveDurationMs()
}

private fun nativeSlowMotionDurationMs(segment: NativeLyricSegment): Float =
    (segment.slowEndMs - segment.slowStartMs).coerceAtLeast(NATIVE_SLOW_WORD_MIN_DURATION_MS).toFloat()

private fun nativeAppleEmphasisContentUnits(text: String): Int {
    // Apple's word object carries trailing spaces as `hasTrailingWhitespace`; `content.length`
    // does not include that visual gap. YRC keeps spaces attached to the token, so strip only
    // trailing whitespace before applying the >=1s && <=7 emphasis gate.
    val end = text.indexOfLast { !it.isWhitespace() && !it.isISOControl() } + 1
    var count = 0
    nativeForEachGrapheme(text) { start, _ ->
        if (start >= end || count > NATIVE_SLOW_WORD_MAX_UNITS) return count.coerceAtLeast(1)
        count++
    }
    return count.coerceAtLeast(1)
}

private inline fun nativeForEachGrapheme(text: String, block: (start: Int, end: Int) -> Unit) {
    val iterator = android.icu.text.BreakIterator.getCharacterInstance(java.util.Locale.ROOT)
    iterator.setText(text)
    var start = iterator.first()
    var end = iterator.next()
    while (end != android.icu.text.BreakIterator.DONE) {
        block(start, end)
        start = end
        end = iterator.next()
    }
}

private fun nativeAppleStripsSyllableChar(ch: Char): Boolean {
    return ch == '(' || ch == ')'
}

// Apple Web shouldBeEmphasized 用原始 content；但 createSyllable 会把显示文本
// replace(/[()]/g, "") 后再拆 .letter。两条路径分开，避免括号既显示出来，
// 又因为去括号后的长度把慢词阈值算错。
private fun nativeSlowWordAmount(
    displayToken: PipoLyricChar,
    sourceToken: PipoLyricChar,
): Float {
    if (!nativeIsAppleSlowWord(sourceToken)) return 0f
    if (displayToken.text.isEmpty()) return 0f
    return 1f
}

private fun nativeIsAppleSlowWord(token: PipoLyricChar): Boolean {
    return nativeSlowSyllableDurationMs(token) >= NATIVE_SLOW_WORD_MIN_DURATION_MS &&
        nativeAppleEmphasisContentUnits(token.text) <= NATIVE_SLOW_WORD_MAX_UNITS
}

private fun nativeIsCjkChar(ch: Char): Boolean {
    return ch in '\u4E00'..'\u9FFF' ||
        ch in '\u3040'..'\u30FF' ||
        ch in '\uAC00'..'\uD7AF'
}

private fun nativeSolidLineColor(fg: Color): Color {
    return fg.copy(alpha = fg.alpha * NATIVE_SOLID_LINE_ALPHA)
}

private fun nativeInactiveLineColor(
    fg: Color,
    legacyUnsung: Color,
    useMobileAppleProfile: Boolean,
): Color {
    return if (useMobileAppleProfile) {
        fg.copy(alpha = fg.alpha * NATIVE_MOBILE_INACTIVE_ALPHA)
    } else {
        legacyUnsung
    }
}

private fun nativePastLineColor(
    fg: Color,
    useMobileAppleProfile: Boolean,
): Color {
    return if (useMobileAppleProfile) {
        fg.copy(alpha = fg.alpha * NATIVE_MOBILE_INACTIVE_ALPHA)
    } else {
        nativeSolidLineColor(fg)
    }
}

private fun nativeCurrentLineColor(
    fg: Color,
): Color {
    return fg.copy(alpha = fg.alpha * NATIVE_CURRENT_LINE_ALPHA)
}

private fun nativeTimedGradientUnsungColor(
    fg: Color,
    isBackgroundVocal: Boolean,
    useMobileAppleProfile: Boolean,
): Color {
    val alpha = when {
        !useMobileAppleProfile -> NATIVE_GRADIENT_INACTIVE_ALPHA
        isBackgroundVocal -> NATIVE_MOBILE_UNSUNG_ALPHA
        else -> NATIVE_MOBILE_UNSUNG_ALPHA
    }
    return fg.copy(alpha = fg.alpha * alpha)
}

private fun nativeLineBlur(
    hasLineFocus: Boolean,
    isFirstLine: Boolean,
    isUserInteracting: Boolean,
): Float {
    // Apple Web applies `filter: blur(var(--inactive-gaussian-blur, 0))` to
    // non-current synced lines, but its selector excludes the first synced line
    // (`:has(.is-first)`). It also clears blur while the user is manually scrolling.
    return if (hasLineFocus || isFirstLine || isUserInteracting) {
        0f
    } else {
        NATIVE_INACTIVE_GAUSSIAN_BLUR_DP
    }
}

internal fun nativeHasStaticSubline(line: PipoLyricLine): Boolean {
    return line.companionLines.any {
        it.role == PipoLyricRole.Translation || it.role == PipoLyricRole.Romaji
    }
}

private fun PipoLyricLine.hasOpposingCompanion(): Boolean = companionLines.any {
    it.role == PipoLyricRole.Companion && nativeCompanionAlignment(this, it) != alignment
}

private fun nativeCompanionAlignment(
    line: PipoLyricLine,
    companion: PipoLyricLine,
): PipoLyricAlignment {
    return if (companion.hasExplicitSinger || companion.alignment == PipoLyricAlignment.End) {
        companion.alignment
    } else {
        line.alignment
    }
}

private data class NativeTimelineSnapshot(
    val targetIndex: Int,
    val targetSlotIndex: Int,
    val staggerAnchorSlotIndex: Int,
    val currentLineIndex: Int,
    val activeIndices: Set<Int>,
    val pastCount: Int,
    val activeRevision: Long,
)

private sealed class NativeLyricSlot {
    abstract val startMs: Long
    abstract val endMs: Long

    data class Line(
        val lineIndex: Int,
        override val startMs: Long,
        override val endMs: Long,
    ) : NativeLyricSlot()

    data class Interlude(
        override val startMs: Long,
        override val endMs: Long,
        val anchorLineIndex: Int,
        val nextLineIndex: Int,
    ) : NativeLyricSlot()
}

private data class NativeLyricSlotPlan(
    val slots: List<NativeLyricSlot>,
    val lineToSlot: IntArray,
)

// 时间轴快照由帧时钟驱动，但只在 current/target 离散结果变化时写回 Compose state。
// 预计算每句主词的起止时间；伴唱由自己的播放状态驱动。
// 快照在内容不变时复用同一实例，稳态零分配。
private class NativeTimelineCache(lines: List<PipoLyricLine>) {
    private val mainStartMs = LongArray(lines.size) { index -> nativeLineMainStartMs(lines[index]) }
    private val mainEndMs = LongArray(lines.size) { index -> nativeLineMainEndMs(lines[index]) }
    private val mainSide = IntArray(lines.size) { index ->
        if (lines[index].alignment == PipoLyricAlignment.End) 1 else 0
    }
    private val primaryIndices = lines.indices.filter {
        lines[it].role == PipoLyricRole.Primary && mainEndMs[it] > mainStartMs[it]
    }
    private val sortedMainStartOrder = primaryIndices
        .sortedWith(compareBy<Int> { mainStartMs[it] }.thenBy { it })
        .toIntArray()
    private val sortedStartOrder = lines.indices
        .sortedWith(compareBy<Int> { mainStartMs[it] }.thenBy { it })
        .toIntArray()
    private val sortedStartMs = LongArray(lines.size) { rank -> mainStartMs[sortedStartOrder[rank]] }
    private val sortedEndOrder = lines.indices
        .sortedWith(compareBy<Int> { mainEndMs[it] }.thenBy { it })
        .toIntArray()
    private val sortedEndMs = LongArray(lines.size) { rank -> mainEndMs[sortedEndOrder[rank]] }
    private val endRank = IntArray(lines.size).also { ranks ->
        sortedEndOrder.forEachIndexed { rank, lineIndex -> ranks[lineIndex] = rank }
    }
    private val slotPlan = nativeBuildLyricSlots(lines, mainStartMs, mainEndMs)
    val slots: List<NativeLyricSlot> = slotPlan.slots
    val slotCueMs = LongArray(slots.size).also { cues ->
        var previousVocalEndMs: Long? = null
        slots.forEachIndexed { index, slot ->
            val cue = when (slot) {
                is NativeLyricSlot.Interlude -> slot.startMs
                is NativeLyricSlot.Line -> {
                    val line = lines[slot.lineIndex]
                    val leadMs = if (line.chars.isEmpty()) {
                        NATIVE_LINE_ONLY_FOCUS_LEAD_MS
                    } else {
                        previousVocalEndMs?.let { endMs ->
                            val gap = (slot.startMs - endMs).coerceIn(200L, 750L)
                            480L + ((gap - 200L) * 270f / 550f).roundToLong()
                        } ?: 500L
                    }
                    if (line.role == PipoLyricRole.Primary) {
                        previousVocalEndMs = maxOf(previousVocalEndMs ?: 0L, slot.endMs)
                    }
                    // 密集短句最多预滚相邻起唱间隔的 55%，避免上一句还没唱就跳到下一句。
                    // 同刻起唱的双声部共用一个预滚点，实际高亮仍取各自的主唱时间。
                    val previous = slots.getOrNull(index - 1)
                    when {
                        previous !is NativeLyricSlot.Line -> (slot.startMs - leadMs).coerceAtLeast(0L)
                        slot.startMs == previous.startMs -> cues[index - 1]
                        else -> {
                            val interval = (slot.startMs - previous.startMs).coerceAtLeast(0L)
                            slot.startMs - minOf(leadMs, (interval * 0.55f).roundToLong())
                        }
                    }
                }
            }
            // 短句连续切换时保证每句都有焦点时间，同时不把任何切行推迟到实际开唱之后。
            val earliestCue = if (index == 0) {
                0L
            } else {
                val spacing = (slot.startMs - slots[index - 1].startMs).coerceIn(0L, NATIVE_MIN_FOCUS_INTERVAL_MS)
                cues[index - 1] + spacing
            }
            cues[index] = maxOf(cue, earliestCue)
        }
    }
    val lineToSlot: IntArray = slotPlan.lineToSlot
    val hasOpposingSingers = primaryIndices.any { mainSide[it] == 0 } &&
        primaryIndices.any { mainSide[it] == 1 }
    private val mainDuetLines = BooleanArray(lines.size)
    private val duetPreviewAnchor = IntArray(lines.size) { -1 }
    private val latestMainLineBySide = IntArray(2) { -1 }
    private var mainStartedCount = 0
    private var lastMainPositionMs = Long.MIN_VALUE

    init {
        // 只有带左右主唱标记且自身演唱区间相交的主句才独立点亮。
        // 正反各扫一次覆盖交叠双方，同侧连续句的时间交叠不作为对唱证据。
        val duetEndMs = mainEndMs.copyOf()
        val nextStartBySide = LongArray(2) { Long.MAX_VALUE }
        for (rank in sortedMainStartOrder.indices.reversed()) {
            val lineIndex = sortedMainStartOrder[rank]
            val side = mainSide[lineIndex]
            // 同侧新主句接替旧句；只收窄滚动/对唱判定，不截断旧句逐字动画。
            duetEndMs[lineIndex] = minOf(duetEndMs[lineIndex], nextStartBySide[side])
            nextStartBySide[side] = mainStartMs[lineIndex]
        }
        val latestEndBySide = LongArray(2) { Long.MIN_VALUE }
        val latestEndLineBySide = IntArray(2) { -1 }
        for (lineIndex in sortedMainStartOrder) {
            val side = mainSide[lineIndex]
            mainDuetLines[lineIndex] = latestEndBySide[1 - side] > mainStartMs[lineIndex]
            if (mainDuetLines[lineIndex]) {
                duetPreviewAnchor[lineIndex] = minOf(lineIndex, latestEndLineBySide[1 - side])
            }
            if (duetEndMs[lineIndex] >= latestEndBySide[side]) {
                latestEndBySide[side] = duetEndMs[lineIndex]
                latestEndLineBySide[side] = lineIndex
            }
        }
        val earliestStartBySide = LongArray(2) { Long.MAX_VALUE }
        for (rank in sortedMainStartOrder.indices.reversed()) {
            val lineIndex = sortedMainStartOrder[rank]
            val side = mainSide[lineIndex]
            mainDuetLines[lineIndex] = mainDuetLines[lineIndex] ||
                earliestStartBySide[1 - side] < duetEndMs[lineIndex]
            earliestStartBySide[side] = mainStartMs[lineIndex]
        }
    }

    // 至少三句连续短句才连成一次运动。间奏、同刻起唱和独立对唱仍走原有锚点选择。
    fun connectedPhrases(playbackRate: Float): BooleanArray {
        val short = BooleanArray(slots.size)
        for (index in 0 until slots.lastIndex) {
            val first = slots[index] as? NativeLyricSlot.Line ?: continue
            val second = slots[index + 1] as? NativeLyricSlot.Line ?: continue
            if (mainDuetLines[first.lineIndex] || mainDuetLines[second.lineIndex]) continue
            val gap = second.startMs - first.startMs
            short[index] = gap > 0L && gap / playbackRate <= 620f
        }
        return BooleanArray(slots.size) { i ->
            short[i] && ((i > 0 && short[i - 1]) || short[i + 1])
        }
    }

    // 临界阻尼的响应时间与刚度平方根成反比。按真实起唱间隔和倍速缩短响应，
    // 不改变词时间、声部时序或普通速度下长句的缓动。
    fun motionTempo(slotIndex: Int, playbackRate: Float): Float {
        val slot = slots[slotIndex] as? NativeLyricSlot.Line ?: return 1f
        val before = slots.getOrNull(slotIndex - 1) as? NativeLyricSlot.Line
        val after = slots.getOrNull(slotIndex + 1) as? NativeLyricSlot.Line
        val previousGap = before?.let { slot.startMs - it.startMs }?.takeIf { it > 0L } ?: Long.MAX_VALUE
        val nextGap = after?.let { it.startMs - slot.startMs }?.takeIf { it > 0L } ?: Long.MAX_VALUE
        val gap = minOf(previousGap, nextGap) / playbackRate
        return maxOf(playbackRate, 480f / gap).coerceIn(1f, 2.25f)
    }

    fun isDuetLine(lineIndex: Int): Boolean = mainDuetLines[lineIndex]

    var staggerAnchorSlotIndex: Int = 0
        private set

    // 列表可以定位到一组演唱行的第一行，错峰从该组最后一行之后开始。
    private fun selectScrollTarget(targetSlot: Int, lastSingingSlot: Int = targetSlot): Int {
        staggerAnchorSlotIndex = lastSingingSlot
        return targetSlot
    }

    fun scrollTargetSlotIndex(playbackPositionMs: Long): Int {
        if (playbackPositionMs < lastMainPositionMs) {
            // 回听/seek 后重新定位，不能保留前一次播放的停留状态。
            latestMainLineBySide.fill(-1)
            mainStartedCount = 0
        }
        while (mainStartedCount < sortedMainStartOrder.size &&
            mainStartMs[sortedMainStartOrder[mainStartedCount]] <= playbackPositionMs
        ) {
            val lineIndex = sortedMainStartOrder[mainStartedCount++]
            latestMainLineBySide[mainSide[lineIndex]] = lineIndex
        }
        lastMainPositionMs = playbackPositionMs
        // 每一侧都取已开始的最新主句，避免同侧上一句的长尾压住连续新句。
        // 新句结束也不重新激活同侧更早的旧句，避免残留 duration 重新抢回滚动锚点。
        val leftLine = latestMainLineBySide[0].takeIf {
            it >= 0 && playbackPositionMs < mainEndMs[it]
        } ?: -1
        val rightLine = latestMainLineBySide[1].takeIf {
            it >= 0 && playbackPositionMs < mainEndMs[it]
        } ?: -1
        if (leftLine >= 0 && rightLine >= 0) {
            return selectScrollTarget(
                targetSlot = lineToSlot[minOf(leftLine, rightLine)],
                lastSingingSlot = lineToSlot[maxOf(leftLine, rightLine)],
            )
        }
        // 对唱进入和退出都跟随仍在唱的主句，避免切行前瞻先移到另一侧再回弹。
        // 普通连续句保留提前滚动，不等待上一句区间结束，也不改逐字动画时间。
        val singingLine = maxOf(leftLine, rightLine)
        if (singingLine >= 0 && mainDuetLines[singingLine]) {
            return selectScrollTarget(lineToSlot[singingLine])
        }
        val cueSlotIndex = (nativeUpperBound(slotCueMs, playbackPositionMs, slots.size) - 1).coerceIn(slots.indices)
        val cueLineIndex = (slots[cueSlotIndex] as? NativeLyricSlot.Line)?.lineIndex
        if (cueLineIndex != null && playbackPositionMs < mainStartMs[cueLineIndex]) {
            val previewAnchor = duetPreviewAnchor[cueLineIndex]
            // 两边同刻开唱时，预滚与实际双声部都锚在前一行。
            if (previewAnchor >= 0) return selectScrollTarget(lineToSlot[previewAnchor], cueSlotIndex)
        }
        return selectScrollTarget(cueSlotIndex)
    }

    val activeLines = java.util.TreeSet<Int>()
    var activeRevision: Long = 0L
        private set
    var pastCount: Int = 0
        private set
    private var startedCount = 0
    private var lastTargetPositionMs = Long.MIN_VALUE
    var lastSnapshot: NativeTimelineSnapshot? = null

    // 正常播放只跨过极少 start/end 事件，更新成本 O(events * log(active))；
    // seek/回退也反向撤销跨过的事件。不会因为一条超长歌词把每一帧退化为全表扫描。
    fun updateActiveLines(targetPositionMs: Long) {
        if (targetPositionMs >= lastTargetPositionMs) {
            while (startedCount < sortedStartMs.size && sortedStartMs[startedCount] <= targetPositionMs) {
                val lineIndex = sortedStartOrder[startedCount]
                startedCount++
                if (mainEndMs[lineIndex] >= targetPositionMs) {
                    if (activeLines.add(lineIndex)) activeRevision++
                }
            }
            while (pastCount < sortedEndMs.size && sortedEndMs[pastCount] < targetPositionMs) {
                if (activeLines.remove(sortedEndOrder[pastCount])) activeRevision++
                pastCount++
            }
        } else {
            while (startedCount > 0 && sortedStartMs[startedCount - 1] > targetPositionMs) {
                startedCount--
                if (activeLines.remove(sortedStartOrder[startedCount])) activeRevision++
            }
            while (pastCount > 0 && sortedEndMs[pastCount - 1] >= targetPositionMs) {
                pastCount--
                val lineIndex = sortedEndOrder[pastCount]
                if (mainStartMs[lineIndex] <= targetPositionMs && mainEndMs[lineIndex] >= targetPositionMs) {
                    if (activeLines.add(lineIndex)) activeRevision++
                }
            }
        }
        lastTargetPositionMs = targetPositionMs
    }

    fun isPast(lineIndex: Int, pastCount: Int): Boolean {
        return lineIndex in endRank.indices && endRank[lineIndex] < pastCount
    }
}

private fun nativeTimelineSnapshot(
    lines: List<PipoLyricLine>,
    cache: NativeTimelineCache,
    playbackPositionMs: Long,
): NativeTimelineSnapshot {
    if (lines.isEmpty()) return NativeTimelineSnapshot(0, 0, 0, -1, emptySet(), 0, 0L)
    // 滚动提前量只决定焦点，主词和伴唱的活跃区间跟真实播放位置。
    cache.updateActiveLines(playbackPositionMs)
    val targetSlotIndex = cache.scrollTargetSlotIndex(playbackPositionMs)
    val targetSlot = cache.slots[targetSlotIndex]
    val currentLineIndex = if (targetSlot is NativeLyricSlot.Line &&
        playbackPositionMs >= cache.slotCueMs[targetSlotIndex]
    ) targetSlot.lineIndex else -1
    val target = when (targetSlot) {
        is NativeLyricSlot.Line -> targetSlot.lineIndex
        is NativeLyricSlot.Interlude -> targetSlot.nextLineIndex
    }.coerceIn(lines.indices)
    val pastCount = cache.pastCount

    val last = cache.lastSnapshot
    if (last != null &&
        last.targetIndex == target &&
        last.targetSlotIndex == targetSlotIndex &&
        last.staggerAnchorSlotIndex == cache.staggerAnchorSlotIndex &&
        last.currentLineIndex == currentLineIndex &&
        last.pastCount == pastCount &&
        last.activeRevision == cache.activeRevision
    ) {
        return last
    }
    val active = LinkedHashSet<Int>(cache.activeLines)
    val snapshot = NativeTimelineSnapshot(
        targetIndex = target,
        targetSlotIndex = targetSlotIndex,
        staggerAnchorSlotIndex = cache.staggerAnchorSlotIndex,
        currentLineIndex = currentLineIndex,
        activeIndices = active,
        pastCount = pastCount,
        activeRevision = cache.activeRevision,
    )
    cache.lastSnapshot = snapshot
    return snapshot
}

private fun nativeBuildLyricSlots(
    lines: List<PipoLyricLine>,
    starts: LongArray,
    ends: LongArray,
): NativeLyricSlotPlan {
    val lineToSlot = IntArray(lines.size) { 0 }
    if (lines.isEmpty()) {
        return NativeLyricSlotPlan(emptyList(), lineToSlot)
    }
    val slots = ArrayList<NativeLyricSlot>(lines.size * 2)
    fun addInterlude(startMs: Long, endMs: Long, anchorLineIndex: Int, nextLineIndex: Int) {
        if (endMs >= startMs) {
            slots.add(
                NativeLyricSlot.Interlude(
                    startMs = startMs.coerceAtLeast(0L),
                    endMs = endMs.coerceAtLeast(startMs),
                    anchorLineIndex = anchorLineIndex,
                    nextLineIndex = nextLineIndex,
                ),
            )
        }
    }

    fun firstVocal(index: Int) = lines[index].companionLines.fold(starts[index]) { start, child ->
        if (child.role == PipoLyricRole.Companion) minOf(start, nativeLineMainStartMs(child)) else start
    }
    val introEndMs = firstVocal(0)
    if (introEndMs >= NATIVE_INTRO_MIN_GAP_MS) {
        addInterlude(
            startMs = 0L,
            endMs = introEndMs - 1L,
            anchorLineIndex = -1,
            nextLineIndex = 0,
        )
    }
    var sungThroughMs = Long.MIN_VALUE
    for (idx in lines.indices) {
        lineToSlot[idx] = slots.size
        slots.add(
            NativeLyricSlot.Line(
                lineIndex = idx,
                startMs = starts[idx],
                endMs = ends[idx],
            ),
        )
        sungThroughMs = maxOf(sungThroughMs, ends[idx])
        for (child in lines[idx].companionLines) {
            if (child.role == PipoLyricRole.Companion) sungThroughMs = maxOf(sungThroughMs, nativeLineMainEndMs(child))
        }
        if (idx < lines.lastIndex) {
            val nextStart = firstVocal(idx + 1)
            // 主唱独立收尾，间奏指示则等所有声部都唱完再出现。
            val gap = nextStart - sungThroughMs
            if (gap > NATIVE_INTERLUDE_MIN_GAP_MS) {
                addInterlude(
                    startMs = sungThroughMs + 1L,
                    endMs = nextStart - 1L,
                    anchorLineIndex = idx,
                    nextLineIndex = idx + 1,
                )
            }
        }
    }
    return NativeLyricSlotPlan(slots, lineToSlot)
}

private fun nativeLineMainStartMs(line: PipoLyricLine): Long {
    return line.chars.minOfOrNull { it.startMs } ?: line.startMs
}

private fun nativeLineMainEndMs(line: PipoLyricLine): Long {
    return line.chars.maxOfOrNull { it.startMs + it.durationMs.coerceAtLeast(1L) }
        ?: (line.startMs + line.durationMs)
}

private fun interface LyricFrameListener {
    fun tick(mediaMs: Long, sequence: Long?, realign: Boolean)
}

private const val NATIVE_CLOCK_BACKSTEP_MS = 80f
private const val NATIVE_CLOCK_BACKSTEP_CONFIRM_NS = 140_000_000L
private const val NATIVE_CLOCK_CATCH_UP_MS = 1_200f
private const val NATIVE_CLOCK_STALL_NS = 160_000_000L
private const val NATIVE_CLOCK_LONG_GAP_NS = 500_000_000L

@Composable
private fun rememberNativeLyricClockMs(
    fallbackPositionMs: Long,
    positionProvider: (() -> Long)?,
    isPlaying: Boolean,
    sessionKey: String,
    initialRawPositionMs: Long,
    onPosition: LyricFrameListener,
): State<Float> {
    val currentUpdate = rememberUpdatedState(onPosition)
    val fallback = rememberUpdatedState(fallbackPositionMs)
    val out = remember(sessionKey) {
        mutableFloatStateOf(initialRawPositionMs.coerceAtLeast(0L).toFloat())
    }
    val currentProvider = rememberUpdatedState(positionProvider)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val view = LocalView.current
    LaunchedEffect(lifecycle, view, isPlaying, sessionKey) {
        fun readPositionMs(): Float =
            (currentProvider.value?.invoke() ?: fallback.value).coerceAtLeast(0L).toFloat()
        fun source() = currentProvider.value as? LyricPlaybackPositionProvider
        var nextDriftReportNanos = 0L
        var nextBackstepReportNanos = 0L

        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // 每次回到前台都从当下媒体位置接管。后台经过的时间不参与插值或弹簧积分。
            var lastSequence = source()?.discontinuitySequence
            val initialLocalMs = if (isPlaying) source()?.localPositionMs ?: -1L else -1L
            var lastMediaMs = if (initialLocalMs >= 0L) initialLocalMs.toFloat() else readPositionMs()
            var lastLocalMs = initialLocalMs
            var localSampleNanos = 0L
            var lastFrameNanos = 0L
            var lastProgressNanos = System.nanoTime()
            var backstepStartNanos = 0L
            var backstepMs = 0f
            out.floatValue = lastMediaMs
            currentUpdate.value.tick(lastMediaMs.toLong(), lastSequence, realign = true)
            if (!isPlaying) {
                snapshotFlow { readPositionMs() to source()?.discontinuitySequence }.collect { (mediaMs, sequence) ->
                    out.floatValue = mediaMs
                    currentUpdate.value.tick(mediaMs.toLong(), sequence, realign = false)
                }
                return@repeatOnLifecycle
            }

            fun publishFrame(frameNanos: Long, recoveryPositionMs: Long? = null) {
                if (frameNanos <= lastFrameNanos) return
                val recovery = recoveryPositionMs != null
                val playbackSource = source()
                val sequence = playbackSource?.discontinuitySequence
                val discontinuity = sequence != lastSequence
                val previous = out.floatValue
                val firstFrame = lastFrameNanos == 0L
                val elapsed = if (firstFrame) 0L else frameNanos - lastFrameNanos
                val longGap = elapsed >= NATIVE_CLOCK_LONG_GAP_NS
                val dtMs = elapsed / 1_000_000f
                val rate = playbackSource?.playbackSpeed?.takeIf { it.isFinite() && it > 0f } ?: 1f
                // 部分音频输出在两次位置更新之间持续返回相同数值。只在本机播放器仍在播时
                // 从最后一次真实读数按帧推进，超过一个校正周期未更新就交回控制器。
                val localMs = playbackSource?.localPositionMs ?: -1L
                if (firstFrame || longGap || discontinuity || localMs != lastLocalMs) {
                    localSampleNanos = frameNanos
                    lastLocalMs = localMs
                }
                val sampleAgeMs = (frameNanos - localSampleNanos) / 1_000_000f
                val useLocal = localMs >= 0L && sampleAgeMs <= NATIVE_CLOCK_CATCH_UP_MS
                val mediaMs = when {
                    useLocal -> localMs + sampleAgeMs * rate
                    recoveryPositionMs != null && !discontinuity && recoveryPositionMs > previous ->
                        recoveryPositionMs.toFloat()
                    else -> readPositionMs()
                }
                val predicted = previous + dtMs * rate
                val error = mediaMs - predicted
                // 同曲顺播偶尔会读到旧位置。短暂保留已唱进度，持续回退则限时跟回媒体，
                // 避免单帧旧值重置扫色和滚动，也避免一直等音频追上。主动跳转不经过等待。
                val backstep = playbackSource != null && !discontinuity && !longGap &&
                    previous - mediaMs > NATIVE_CLOCK_BACKSTEP_MS
                if (backstep && backstepStartNanos == 0L) {
                    backstepStartNanos = frameNanos
                    backstepMs = previous - mediaMs
                }
                val heldNanos = if (backstepStartNanos == 0L) 0L else frameNanos - backstepStartNanos
                // 播放器有时按约一秒的周期校正。时间还在向前追赶时，不跨过已唱的字倒放。
                // 只有差值确实在缩小才延长保护，超出一个校正周期或停滞时仍会重新对齐。
                val heldMs = heldNanos / 1_000_000f
                val catchingUp = backstep && backstepMs <= NATIVE_CLOCK_CATCH_UP_MS &&
                    heldMs < NATIVE_CLOCK_CATCH_UP_MS &&
                    backstepMs - (previous - mediaMs) >= heldMs * rate * 0.5f
                val holding = backstep && (heldNanos < NATIVE_CLOCK_BACKSTEP_CONFIRM_NS || catchingUp)
                val resolved = backstepStartNanos != 0L && !holding
                val realign = longGap || (backstep && !holding) ||
                    (recovery && mediaMs - previous >= 500f)
                val corrected = when {
                    holding -> previous
                    realign || discontinuity || firstFrame -> mediaMs
                    recovery -> maxOf(previous, mediaMs)
                    playbackSource != null -> when {
                        dtMs > 64f || kotlin.math.abs(error) > 48f || mediaMs <= lastMediaMs ->
                            maxOf(previous, mediaMs)
                        else -> {
                            val filtered = predicted + error * (dtMs / 42f).coerceIn(0.18f, 1f)
                            val limit = minOf(dtMs * rate, 10f)
                            maxOf(previous, filtered.coerceIn(mediaMs - limit, mediaMs + limit))
                        }
                    }
                    kotlin.math.abs(error) > 350f || error > 40f -> mediaMs
                    dtMs > 250f -> maxOf(previous, mediaMs)
                    else -> maxOf(previous, predicted + error * (dtMs / 160f).coerceAtMost(1f))
                }
                // 开头的普通校时不占用首句回退的诊断额度。只在确认窗口结束时记录一次。
                val reportBackstep = resolved && frameNanos >= nextBackstepReportNanos
                val reportDrift = !holding && (recovery || realign || kotlin.math.abs(error) > 80f) &&
                    frameNanos >= nextDriftReportNanos
                if (firstFrame && playbackSource != null) {
                    app.pipo.nativeapp.DiagnosticsLogStore.record(
                        area = "lyrics", event = "clock_started",
                        fields = mapOf(
                            "session" to sessionKey, "localPlayer" to useLocal,
                            "mediaMs" to mediaMs.toLong(),
                        ),
                    )
                }
                if (reportBackstep || reportDrift) {
                    if (reportBackstep) nextBackstepReportNanos = frameNanos + 1_000_000_000L
                    if (reportDrift) nextDriftReportNanos = frameNanos + 5_000_000_000L
                    app.pipo.nativeapp.DiagnosticsLogStore.record(
                        area = "lyrics",
                        event = "clock_correction",
                        fields = mapOf(
                            "session" to sessionKey, "mediaMs" to mediaMs.toLong(),
                            "visualMs" to previous.toLong(), "errorMs" to error.toLong(),
                            "clockSource" to when {
                                useLocal -> "service"
                                recovery -> "progress_recovery"
                                playbackSource != null -> "player"
                                else -> "snapshot"
                            },
                            "sampleAgeMs" to if (useLocal) sampleAgeMs.toLong() else 0L,
                            "correctedVisualMs" to corrected.toLong(),
                            "residualErrorMs" to (mediaMs - corrected).toLong(),
                            "playbackSpeed" to rate, "frameMs" to dtMs,
                            "discontinuity" to discontinuity, "realign" to realign,
                            "backstepMs" to if (resolved) backstepMs.toLong() else 0L,
                            "heldMs" to heldMs.toLong(),
                            "backstepResult" to when {
                                !resolved -> "none"
                                discontinuity || longGap -> "reset"
                                backstep -> "confirmed"
                                else -> "filtered"
                            },
                        ),
                    )
                }
                if (resolved) backstepStartNanos = 0L
                out.floatValue = corrected
                currentUpdate.value.tick(corrected.toLong(), sequence, realign)
                lastMediaMs = mediaMs
                lastFrameNanos = frameNanos
                if (corrected != previous) lastProgressNanos = System.nanoTime()
                lastSequence = sequence
            }

            // 进度条已经发布的可观察位置只负责救援。正常帧不重复采样、不另起轮询。
            // 两条入口都在主线程串行经过 publishFrame，不会给弹簧重复积分。
            if (source() != null) launch {
                snapshotFlow { source()?.publishedPositionMs }.collect { position ->
                    val now = System.nanoTime()
                    if (position != null && now - lastProgressNanos >= NATIVE_CLOCK_STALL_NS &&
                        kotlin.math.abs(position - out.floatValue) > 40f
                    ) {
                        publishFrame(now, recoveryPositionMs = position)
                        view.postInvalidateOnAnimation()
                    }
                }
            }
            // 直接向 Android 请求下一帧，不依赖 Compose 重绘或触摸事件来唤醒时钟。
            while (isActive) {
                publishFrame(awaitFrame())
            }
        }
    }
    return out
}

// Apple LyricsX 给每个歌词动画挂 CAFrameRateRange(80, 120, 120) 的高刷请求。这里在歌词
// 逐帧运动期间向窗口投同样的票：同分辨率下刷新率最高的 display mode，Android 15+ 再把
// 宿主 View 标为 HIGH 帧率类别；暂停或离开歌词即撤票，交还系统的自适应刷新策略。
@Composable
private fun NativeLyricHighFrameRateRequest(active: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, active) {
        val window = (view.context as? Activity)?.window
        if (!active || window == null) return@DisposableEffect onDispose { }
        NativeLyricFrameRateVotes.acquire(window, view)
        onDispose { NativeLyricFrameRateVotes.release(window, view) }
    }
}

// 横竖屏切换时两个歌词列可能短暂同时在场；按窗口计数，最后一个离开时才恢复原值。
private object NativeLyricFrameRateVotes {
    private class Vote(val previousModeId: Int, val previousViewFrameRate: Float) {
        var holders = 1
    }

    private val votes = WeakHashMap<Window, Vote>()

    fun acquire(window: Window, view: View) {
        votes[window]?.let { vote ->
            vote.holders++
            return
        }
        val attrs = window.attributes
        votes[window] = Vote(
            previousModeId = attrs.preferredDisplayModeId,
            previousViewFrameRate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                view.requestedFrameRate
            } else {
                Float.NaN
            },
        )
        val highModeId = nativeHighestRefreshModeId(view)
        if (highModeId != null && attrs.preferredDisplayModeId != highModeId) {
            attrs.preferredDisplayModeId = highModeId
            window.attributes = attrs
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            view.requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
        }
    }

    fun release(window: Window, view: View) {
        val vote = votes[window] ?: return
        if (--vote.holders > 0) return
        votes.remove(window)
        val attrs = window.attributes
        if (attrs.preferredDisplayModeId != vote.previousModeId) {
            attrs.preferredDisplayModeId = vote.previousModeId
            window.attributes = attrs
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            view.requestedFrameRate = vote.previousViewFrameRate
        }
    }
}

private fun nativeHighestRefreshModeId(view: View): Int? {
    val display = view.display ?: return null
    val current = display.mode
    return display.supportedModes
        .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
        .maxByOrNull { it.refreshRate }
        ?.modeId
}

// 手动回位和双击定位共用 350ms easeInOutQuad，自动切句保留弹簧速度。
private fun nativeScrollFollowAnimationSpec(): AnimationSpec<Float> = tween(
    durationMillis = NATIVE_SCROLL_FOLLOW_MS,
    easing = NATIVE_SCROLL_EASE_IN_OUT_QUAD,
)

private class NativeLyricSeek(val slot: Int, val targetMs: Long, val sequence: Long?)

private class NativeScrollState(var slot: Int, var top: Float) {
    var velocity = 0f
    var sequence: Long? = null
    var alignedRevision = -1L
    var placedCenter = top
    var openingReports = 0
}

// 每帧只记一次主轨迹的增量。快句改变锚点时，已经出发的位移仍按原来的延迟到达，
// 不会因为整条历史被重新编号而让下方几行突然前跳。行高修正也不会写入轨迹。
private class NativeScrollCascade {
    private val starts = LongArray(96)
    private val ends = LongArray(starts.size)
    private val deltas = FloatArray(starts.size)
    private val anchors = IntArray(starts.size)
    private val speeds = FloatArray(starts.size)
    private var next = 0
    private var count = 0
    private var tailEndMs = 0L
    private var frameMs by mutableLongStateOf(0L)
    private var heldFirst = 0
    private var heldOffsets by mutableStateOf<FloatArray?>(null)
    private var heldWeight by mutableFloatStateOf(0f)
    val hasHeldRows: Boolean get() = heldOffsets != null

    fun clear() {
        count = 0
        tailEndMs = 0L
        frameMs = 0L
        heldOffsets = null
    }

    fun hold(first: Int, last: Int, center: Float, centerOf: (Int) -> Float) {
        if (!hasHeldRows && frameMs >= tailEndMs) return
        // 仅在运动被点按打断时采样窗口，不能直接抹掉各行尚未走完的距离。
        val offsets = FloatArray(last - first + 1) { centerOf(first + it) - center }
        clear()
        heldFirst = first
        heldOffsets = offsets
        heldWeight = 1f
    }

    fun releaseHold(progress: Float) {
        if (hasHeldRows) heldWeight = 1f - progress
    }

    fun record(start: Long, end: Long, delta: Float, anchor: Int, speed: Float) {
        if (delta > 0f && speed > 0f) {
            starts[next] = minOf(start, end - 1L)
            ends[next] = end
            deltas[next] = delta
            anchors[next] = anchor
            speeds[next] = speed
            next = (next + 1) % starts.size
            count = minOf(count + 1, starts.size)
            tailEndMs = maxOf(tailEndMs, end + (NATIVE_STAGGER_MAX_MS / speed).roundToLong())
        }
        if (count > 0) frameMs = end
    }

    fun centerFor(slot: Int, center: Float): Float {
        val now = frameMs
        val held = heldOffsets?.let { offsets ->
            val i = slot - heldFirst
            if (i in offsets.indices) offsets[i] * heldWeight else 0f
        } ?: 0f
        if (now >= tailEndMs) return center + held
        var remaining = 0f
        var index = next
        repeat(count) {
            index = if (index == 0) starts.lastIndex else index - 1
            val age = now - ends[index]
            if (age >= NATIVE_STAGGER_MAX_MS) return center + held - remaining
            val rank = slot - anchors[index]
            if (rank > 0) {
                val delayMs = NATIVE_STAGGER_DELAYS_MS[minOf(rank, NATIVE_STAGGER_DELAYS_MS.lastIndex)] / speeds[index]
                val fraction = ((delayMs - age) / (ends[index] - starts[index])).coerceIn(0f, 1f)
                remaining += deltas[index] * fraction
            }
        }
        return center + held - remaining
    }

    suspend fun finish() {
        // 主轨迹停下后，继续驱动尚未到位的行。重定向取消协程时保留未播放的历史。
        while (frameMs < tailEndMs) {
            withFrameNanos { frameMs = SystemClock.uptimeMillis() }
        }
        clear()
    }
}

private class NativeRowMetrics(
    private val mainPrefix: FloatArray,
    private val renderPrefix: FloatArray,
) {
    private val lineCount = mainPrefix.lastIndex
    val totalRenderHeight: Float get() = renderPrefix[lineCount]

    fun renderTop(index: Int): Float = renderPrefix[index.coerceIn(0, lineCount)]

    private fun mapPosition(position: Float, from: FloatArray, to: FloatArray): Float {
        if (position <= 0f || lineCount == 0) return 0f
        if (position >= from.last()) return to.last()
        val row = (nativeUpperBound(from, position, from.size) - 1).coerceIn(0, lineCount - 1)
        val fraction = (position - from[row]) / (from[row + 1] - from[row]).coerceAtLeast(1f)
        return to[row] + (to[row + 1] - to[row]) * fraction
    }

    fun transOffsetForBase(basePos: Float): Float {
        if (basePos <= 0f || renderPrefix === mainPrefix) return 0f
        val bounded = basePos.coerceAtMost(mainPrefix.last())
        return mapPosition(bounded, mainPrefix, renderPrefix) - bounded
    }

    fun baseForRenderCenter(renderPos: Float): Float = mapPosition(renderPos, renderPrefix, mainPrefix)

    fun nearestRenderIndex(renderPos: Float): Int {
        if (lineCount <= 1) return 0
        if (renderPos <= renderPrefix[0]) return 0
        if (renderPos >= renderPrefix[lineCount - 1]) return lineCount - 1
        val upper = nativeLowerBound(renderPrefix, renderPos, lineCount)
            .coerceIn(1, lineCount - 1)
        val lower = upper - 1
        val lowerDistance = kotlin.math.abs(renderPos - renderPrefix[lower])
        val upperDistance = kotlin.math.abs(renderPrefix[upper] - renderPos)
        return if (lowerDistance <= upperDistance) lower else upper
    }

}

private fun nativeRowMetrics(
    mainPrefix: FloatArray,
    transProgress: Float,
    companionRowHeights: Map<Int, Int>,
    transFullHeights: Map<Int, Int>,
    transMaxHeights: Map<Int, Int>,
): NativeRowMetrics {
    if (companionRowHeights.isEmpty() && (transProgress <= 0f || transFullHeights.isEmpty())) {
        return NativeRowMetrics(mainPrefix, mainPrefix)
    }
    // 仅遍历有测量结果的附加行。每次展开只生成一份渲染前缀，基础锚点和行高不变。
    val rendered = FloatArray(mainPrefix.size)
    for ((idx, height) in companionRowHeights) {
        if (idx in 0 until mainPrefix.lastIndex) rendered[idx + 1] += height.toFloat()
    }
    if (transProgress > 0f) {
        for ((idx, full) in transFullHeights) {
            if (full <= 0 || idx !in 0 until mainPrefix.lastIndex) continue
            rendered[idx + 1] += nativeAppleSublineCollapsedHeight(
                full, transMaxHeights[idx] ?: full, transProgress,
            ).toFloat()
        }
    }
    var extra = 0f
    for (index in 1..mainPrefix.lastIndex) {
        extra += rendered[index]
        rendered[index] = mainPrefix[index] + extra
    }
    return NativeRowMetrics(mainPrefix, rendered)
}

private fun nativeAppleSublineCollapsedHeight(
    fullHeightPx: Int,
    maxHeightPx: Int,
    progress: Float,
): Int {
    val full = fullHeightPx.coerceAtLeast(0)
    if (full <= 0) return 0
    val maxHeight = maxHeightPx.coerceAtLeast(1)
    val animatedMax = (maxHeight * progress.coerceIn(0f, 1f)).roundToInt()
    return minOf(full, animatedMax).coerceAtLeast(0)
}

private fun nativeUpperBound(values: FloatArray, value: Float, size: Int): Int {
    var low = 0
    var high = size.coerceIn(0, values.size)
    while (low < high) {
        val mid = (low + high) ushr 1
        if (value < values[mid]) {
            high = mid
        } else {
            low = mid + 1
        }
    }
    return low
}

private fun nativeUpperBound(values: LongArray, value: Long, size: Int): Int {
    var low = 0
    var high = size.coerceIn(0, values.size)
    while (low < high) {
        val mid = (low + high) ushr 1
        if (value < values[mid]) {
            high = mid
        } else {
            low = mid + 1
        }
    }
    return low
}

private fun nativeLowerBound(values: FloatArray, value: Float, size: Int): Int {
    var low = 0
    var high = size.coerceIn(0, values.size)
    while (low < high) {
        val mid = (low + high) ushr 1
        if (values[mid] < value) {
            low = mid + 1
        } else {
            high = mid
        }
    }
    return low
}

private fun nativeLowerBound(values: LongArray, value: Long, size: Int): Int {
    var low = 0
    var high = size.coerceIn(0, values.size)
    while (low < high) {
        val mid = (low + high) ushr 1
        if (values[mid] < value) {
            low = mid + 1
        } else {
            high = mid
        }
    }
    return low
}

private fun nativeClampScrollCenter(
    current: Float,
    anchorY: Float,
    totalHeight: Float,
    viewportHeight: Float,
): Float {
    if (totalHeight <= 0f || viewportHeight <= 0f) return current
    val minCenter = viewportHeight * NATIVE_MANUAL_TOP_BOUNCE_FRACTION - anchorY
    val maxCenter = totalHeight + viewportHeight * NATIVE_MANUAL_BOTTOM_BOUNCE_FRACTION - anchorY
    return current.coerceIn(minCenter, maxCenter.coerceAtLeast(minCenter))
}

private fun nativeLineWidthPx(
    containerWidthPx: Int,
    horizontalPaddingPx: Float,
    compactWidthPx: Float,
    aspect: Float,
    currentLineScale: Float,
): Float {
    val available = (containerWidthPx.toFloat() - horizontalPaddingPx * 2f).coerceAtLeast(1f)
    val visualWidth = if (available <= compactWidthPx) {
        available
    } else {
        available * aspect.coerceIn(0.2f, 1f)
    }
    val maxCurrentScale = 1f + (currentLineScale - 1f) *
        NATIVE_LINE_TRANSFORM_PROGRESS_MAX
    // 歌词外层已有 horizontalPadding，行缩放可以向对齐边另一侧的留白自然扩展。
    // 旧算法只用 available/maxScale，等于在已经扣过 48dp 后又预留一遍 5%，
    // 导致换行算法看不到屏幕上真实可用的那块空间。
    val safeScaledWidth = (available + horizontalPaddingPx - NATIVE_LINE_SCALE_EDGE_GUARD_PX)
        .coerceAtLeast(1f) / maxCurrentScale
    return visualWidth.coerceAtMost(safeScaledWidth).coerceAtLeast(1f)
}

private fun nativeInterludeDotSizePx(fontPx: Float): Float {
    return fontPx * NATIVE_INTERLUDE_DOT_SIZE_EM
}

private fun nativeRowEnterProgress(enterProgress: Float, distance: Int): Float {
    if (enterProgress >= 0.999f) return 1f
    val delay = (distance * 0.035f).coerceAtMost(0.32f)
    val raw = ((enterProgress - delay) / (1f - delay)).coerceIn(0f, 1f)
    return 1f - (1f - raw).let { it * it * it }
}

private fun nativeLyricSessionKey(sessionId: String?, lines: List<PipoLyricLine>): String {
    val first = lines.firstOrNull()
    val last = lines.lastOrNull()
    return "${sessionId.orEmpty()}:${lines.size}:${first?.startMs}:${first?.text.hashCode()}:${last?.startMs}:${last?.text.hashCode()}"
}

private fun nativeRenderPositionMs(clockMs: Float): Long {
    return (clockMs + NATIVE_RENDER_PIPELINE_LEAD_MS).toLong().coerceAtLeast(0L)
}

// CSS default timing-function for `transition: color 0.1s`.
private val NATIVE_CSS_DEFAULT_EASE = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1f)
private val NATIVE_CSS_EASE_IN = CubicBezierEasing(0.42f, 0f, 1f, 1f)
private val NATIVE_LINE_SWITCH_EASE = CubicBezierEasing(0.42f, 0f, 0.58f, 1f)
private val NATIVE_SCROLL_EASE_IN_OUT_QUAD = Easing { t ->
    val x = t.coerceIn(0f, 1f)
    if (x < 0.5f) {
        2f * x * x
    } else {
        val y = -2f * x + 2f
        1f - (y * y) / 2f
    }
}
private val NATIVE_BREAK_PUNCTUATION = setOf(
    ',',
    '.',
    ';',
    ':',
    '!',
    '?',
    '，',
    '。',
    '；',
    '：',
    '！',
    '？',
    '、',
    '）',
    '】',
    '》',
    '」',
    '』',
    '’',
    '”',
    ')',
    ']',
    '}',
    '>',
    '~',
    '…',
)

private const val NATIVE_ALIGN_POSITION = 0.35f
private const val NATIVE_ACTIVE_LINE_TOP_UPSHIFT_ROWS = 0.8f
private const val NATIVE_ACTIVE_LINE_EXTRA_UPSHIFT_DP = 80f
private const val NATIVE_MOBILE_OFFSET_RATIO = 0.25f
private const val NATIVE_MOBILE_SCROLL_TOP_MARGIN_DP = 55f
private const val NATIVE_MOBILE_TOP_MASK_DP = 40f
private const val NATIVE_MOBILE_TOP_MASK_FALLBACK_RATIO = 0.05f
private const val NATIVE_MOBILE_LINE_HEIGHT_RATIO = 1.2059624f
private const val NATIVE_EFFECTS_ENABLE_ENTER_PROGRESS = 0.985f
private const val NATIVE_ROW_CLICK_ENTER_PROGRESS = 0.995f
private const val NATIVE_ROW_CLICK_MIN_ALPHA = 0.05f
private const val NATIVE_MOBILE_CURRENT_LINE_SCALE = 1.05f
private const val NATIVE_DESKTOP_CURRENT_LINE_SCALE = 1.05f
private const val NATIVE_DESKTOP_CURRENT_LINE_PADDING_EM = 12f / 22f
private const val NATIVE_LINE_TRANSFORM_PROGRESS_MAX = 1f
// 颜色只有焦点前后两个 slot 可能取得非 0 进度；同时覆盖夹一个 interlude slot 的切句。
private const val NATIVE_LINE_COLOR_RENDER_RADIUS_SLOTS = 2
private const val NATIVE_LINE_GEOMETRY_SWITCH_MS = 100

// Apple `.line`：color 为 100ms CSS ease，transform/padding 为 100ms ease-in-out。
private const val NATIVE_LINE_COLOR_FADE_MS = 100
private const val NATIVE_INITIAL_REVEAL_MS = 90
private const val NATIVE_LINE_WIDTH_ASPECT = 0.8f
private const val NATIVE_LINE_SCALE_EDGE_GUARD_PX = 2f
private const val NATIVE_COMPACT_WIDTH_DP = 768f
// 容器尚未测量时的兜底窗口行数（少量即可，测量出容器高度后立刻切到固定行数窗口）。
private const val NATIVE_INITIAL_RENDER_RADIUS_LINES = 10
// 固定总窗口在“可视行数”之外追加的待唱缓冲；让即将进入可视区的行提前完成 layout，
// 但不再同时给上下两侧各加一份，避免播放到中段后挂载行数翻倍。
private const val NATIVE_RENDER_WINDOW_BUFFER_ROWS = 7
// 当前行上方只保留完整退场所需的少量 slot；总窗口大小固定，其余预算留给待唱行。
private const val NATIVE_RENDER_WINDOW_BEHIND_ROWS = 7
private const val NATIVE_RENDER_WINDOW_MIN_AHEAD_ROWS = 4
private const val NATIVE_RENDER_WINDOW_MAX_ACTIVE_BEHIND_ROWS = 12
// 后续行的离屏计划预热：不把这些行挂进真实渲染树，只提前生成 balanced line / timed plan /
// 慢词 glyph layout。这样后半首新行进入渲染窗口时，尽量拥有和首屏一样的热缓存。
private const val NATIVE_PREWARM_AHEAD_ROWS = 24
private const val NATIVE_PREWARM_BEHIND_ROWS = 6
private const val NATIVE_GLYPH_PREWARM_AHEAD_ROWS = 5
private const val NATIVE_LIGHT_PREWARM_LINES_PER_FRAME = 2
private const val NATIVE_GLYPH_PREWARM_LINES_PER_FRAME = 1
// 覆盖固定渲染窗口与前后预热区即可，避免把整首歌的 Paragraph/glyph layout 常驻内存。
private const val NATIVE_PREPARED_LINE_CACHE_LIMIT = 96
private const val NATIVE_SWEEP_PROGRESS_EPS = 0.001f
// Apple Music（macOS LyricsX）整行色带：LyricsSpecs.lineProgressionGradientFeather = 30pt，
// 全屏中号歌词 38pt ≈ 0.8em。
private const val NATIVE_SWEEP_FEATHER_EM = 0.8f
private const val NATIVE_SWEEP_OVERSHOOT_SHORT_WORD = 0.5f
private const val NATIVE_SWEEP_OVERSHOOT_SHORT_SYLLABLE = 0.25f
private const val NATIVE_SWEEP_OVERSHOOT = 0.12f
// Apple Web constants: 75px is topOffset; currentIndex lookahead is currentPlaybackMillis + 250ms.
private const val NATIVE_LINE_ONLY_FOCUS_LEAD_MS = 250L
private const val NATIVE_MIN_FOCUS_INTERVAL_MS = 180L
private const val NATIVE_DUET_LINE_WIDTH_FRACTION = 0.85f
private const val NATIVE_SLOW_GLYPH_MIN_ADVANCE_PX = 0.5f
// Apple Web current .syllable/.letter adds 0.75px horizontal padding/inset on a 22px line.
// 共享 paragraph 的静态批绘仍需少量横向抗锯齿余量；运动词使用独立 layout，不再靠它保护。
private const val NATIVE_GLYPH_HORIZONTAL_CLIP_PAD_EM = 1.25f / 22f
// 静态批绘在不越过相邻 line box 的前提下留少量纵向抗锯齿余量。
// g/y/j/p/q 和所有运动词都走独立 layout，因此不再依赖扩大 clip 来保住 descender。
private const val NATIVE_TIMED_GLYPH_LINE_HEIGHT_EM = 1.70f
private const val NATIVE_DESCENDER_SAFE_LINE_HEIGHT_EM = NATIVE_MOBILE_LINE_HEIGHT_RATIO
private const val NATIVE_APPLE_TRAILING_WORD_SPACE = "\u2009"
// ===== 慢词：Apple Web 触发范围 + AMLL 长音运动结构 =====
// Apple Web shouldBeEmphasized：词长 >= 1s 且文本单位 <= 7。
private const val NATIVE_SLOW_WORD_MIN_DURATION_MS = 1_000L
private const val NATIVE_SLOW_WORD_MAX_UNITS = 7
private const val NATIVE_APPLE_WEB_LINE_FONT_PX = 22f
// https://github.com/amll-dev/applemusic-like-lyrics/blob/5c0959686d18ca185b81811added3cd31299569f/packages/core/src/lyric-player/dom/animation/emphasize/index.ts
// 保留现有 1.05 峰值与 2px 落点，不采用末词放大或提前 400ms 起动。
private const val NATIVE_SLOW_LETTER_STAGGER_RATIO = 0.4f
private const val NATIVE_SLOW_FLOAT_DURATION_RATIO = 1.4f
private val NATIVE_SLOW_ATTACK_EASE = CubicBezierEasing(0.2f, 0.4f, 0.58f, 1f)
private val NATIVE_SLOW_RELEASE_EASE = CubicBezierEasing(0.3f, 0f, 0.58f, 1f)
private const val NATIVE_SLOW_FLOAT_EM = 0.05f
private const val NATIVE_SLOW_SPREAD_EM = 0.015f
private const val NATIVE_SLOW_SHAPE_LIFT_EM = 0.0125f
private const val NATIVE_SLOW_SCALE_PEAK = 1.05f
private const val NATIVE_SLOW_LIFT_SETTLE_WEB_PX = 2.0f
private const val NATIVE_SLOW_SHADOW_RADIUS_DP = 5f
private const val NATIVE_SLOW_SHADOW_PEAK_ALPHA = 0.40f
private const val NATIVE_SLOW_SHADOW_CLIP_RADIUS_MULTIPLIER = 3f
// Low alpha carrier used only to make Skia emit the Apple-style text-shadow glyph mask.
// It stays visually hidden under the gradient text, but avoids the shadow being optimized away.
private const val NATIVE_SLOW_GLOW_FILL_ALPHA = 0.015f
// Apple Web ordinary syllable y 固定 0 -> -2px，不随 22/34px 字号同比放大。
private const val NATIVE_WORD_LIFT_DP = 2f
private const val NATIVE_WORD_LIFT_DURATION_MS = 600L
// https://github.com/amll-dev/applemusic-like-lyrics/blob/5c0959686d18ca185b81811added3cd31299569f/packages/core/src/lyric-player/dom/animation/float/index.ts
private const val NATIVE_ORDINARY_LIFT_MIN_DURATION_MS = 1_000L
private val NATIVE_ORDINARY_LIFT_EASE = CubicBezierEasing(0f, 0f, 0.58f, 1f)
// Apple Web: `.display-synced-line.is-duet .line { width: 60% }`.
// Android keeps the row container full-width for hit testing/alignment, then
// reserves the opposite 40% as padding so v1/v2 lines land on the same side as
// Apple's left/right duet columns.
private const val NATIVE_SOLID_LINE_ALPHA = 0.40f
private const val NATIVE_GRADIENT_INACTIVE_ALPHA = 0.50f
private const val NATIVE_CURRENT_LINE_ALPHA = 0.92f
private const val NATIVE_MOBILE_UNSUNG_ALPHA = 0.35f
private const val NATIVE_MOBILE_INACTIVE_ALPHA = 0.175f
// 保持现有主词与和声的间距，展开按和声自己的首词时间提前进行。
private const val NATIVE_BG_MARGIN_TOP_EM = 7.5f / 22f
private const val NATIVE_BG_EXPAND_MS = 400
private const val NATIVE_BG_FONT_SCALE = 14f / 22f
private const val NATIVE_BG_LINE_HEIGHT_SCALE = (14f * 1.2f) / (22f * 1.1818182f)
private const val NATIVE_MOBILE_BG_FONT_SCALE = 22f / 34f
private const val NATIVE_MOBILE_BG_LINE_HEIGHT_SCALE = (22f * 1.2f) / (34f * NATIVE_MOBILE_LINE_HEIGHT_RATIO)
private const val NATIVE_MOBILE_BG_MARGIN_TOP_DP = 8f
private const val NATIVE_SUBLINE_OPACITY = 0.45f
private const val NATIVE_SUBLINE_ANIMATION_MS = 600
// Apple Web revealTranslations: secondary y [-10, 0] CSS px on the 22px line font.
// Static-supplementary/pronunciation uses the same y [-10, 0]; inline ruby supplementary uses -20,
// but Android currently maps x-roman to a whole-line static subline, not per-word ruby.
private const val NATIVE_SUBLINE_HIDDEN_SLIDE_WEB_PX = 10f
private const val NATIVE_SUBLINE_MAX_HEIGHT_WEB_PX = 50f
private const val NATIVE_SUBLINE_VISIBLE_MARGIN_TOP_EM = 0.2f
private const val NATIVE_SUBLINE_BOTTOM_GAP_EM = 0.34f
private const val NATIVE_SUBLINE_FONT_SCALE = 13f / 22f
private const val NATIVE_SUBLINE_LINE_HEIGHT_SCALE = (13f * 1.2f) / (22f * 1.1818182f)
private const val NATIVE_SUPPLEMENTARY_FONT_SCALE = 15f / 22f
private const val NATIVE_SUPPLEMENTARY_LINE_HEIGHT_SCALE = (15f * 1.2f) / (22f * 1.1818182f)
private const val NATIVE_MOBILE_SUBLINE_FONT_SCALE = 0.54f
private const val NATIVE_MOBILE_SUBLINE_LINE_HEIGHT_SCALE =
    (34f * NATIVE_MOBILE_SUBLINE_FONT_SCALE * 1.2f) / (34f * NATIVE_MOBILE_LINE_HEIGHT_RATIO)
private const val NATIVE_MOBILE_SUPPLEMENTARY_FONT_SCALE = 0.64f
private const val NATIVE_MOBILE_SUPPLEMENTARY_LINE_HEIGHT_SCALE =
    (34f * NATIVE_MOBILE_SUPPLEMENTARY_FONT_SCALE * 1.2f) / (34f * NATIVE_MOBILE_LINE_HEIGHT_RATIO)
private const val NATIVE_INACTIVE_GAUSSIAN_BLUR_DP = 2f
private const val NATIVE_BLUR_TRANSITION_MS = 250
// Web 的 4.5s 对触屏偏迟；Android 拖动结束 3s 后恢复，既留出选句时间也不让歌词停太久。
private const val NATIVE_MANUAL_HOLD_MS = 3_000L
private const val NATIVE_MANUAL_FLING_VELOCITY_SCALE = 0.60f
private const val NATIVE_MANUAL_FLING_MAX_VIEWPORTS_PER_SECOND = 2.5f
private const val NATIVE_TAP_CONFIRM_WINDOW_MS = 2_800L
private const val NATIVE_SEEK_HANDOFF_TIMEOUT_MS = 500L
// 开头隐藏署名后，按首个实际人声的时间显示等待点。曲中的短停顿不额外插行。
private const val NATIVE_INTRO_MIN_GAP_MS = 4_000L
private const val NATIVE_INTERLUDE_MIN_GAP_MS = 9_000L
private const val NATIVE_INTERLUDE_DOT_COUNT = 3f
private const val NATIVE_INTERLUDE_DOT_SIZE_EM = 8.5f / 22f
private const val NATIVE_INTERLUDE_DOT_GAP_RATIO = 0.5f
private const val NATIVE_INTERLUDE_DOT_INACTIVE_ALPHA = 0.30f
private const val NATIVE_INTERLUDE_HEARTBEAT_MS = 5_000f
private const val NATIVE_INTERLUDE_HEARTBEAT_PEAK_SCALE = 1.20f
private const val NATIVE_INTERLUDE_ENDING_MS = 1_500f
private const val NATIVE_INTERLUDE_NEXT_LINE_LEAD_MS = 250f
private const val NATIVE_INTERLUDE_END_COLLAPSE_MS = 120f
private const val NATIVE_INTERLUDE_END_GROW_MS =
    NATIVE_INTERLUDE_ENDING_MS - NATIVE_INTERLUDE_NEXT_LINE_LEAD_MS - NATIVE_INTERLUDE_END_COLLAPSE_MS
private const val NATIVE_INTERLUDE_END_SCALE_PEAK = 1.40f
private const val NATIVE_INTERLUDE_MAX_SCALE = NATIVE_INTERLUDE_END_SCALE_PEAK
// Apple fullscreen lyrics use about 30px top margin on a 28px line font.
private const val NATIVE_INTERLUDE_TOP_MARGIN_EM = 30f / 28f
private const val NATIVE_MANUAL_TOP_BOUNCE_FRACTION = 0.18f
private const val NATIVE_MANUAL_BOTTOM_BOUNCE_FRACTION = 0.70f
private const val NATIVE_SCROLL_FOLLOW_MS = 350
// 自动切句单独调速：临界阻尼保持无回弹，连续短句仍沿用当前速度。
// 保留可见的逐行错时：整列及时跟上切句，下方行仍有依次跟随的过渡。
private const val NATIVE_AUTO_SCROLL_STIFFNESS = 320f
private const val NATIVE_STAGGER_MAX_MS = 240L
private val NATIVE_STAGGER_DELAYS_MS = FloatArray(9).also { delays ->
    var step = 40f
    for (rank in 1..delays.lastIndex) {
        delays[rank] = (delays[rank - 1] + step).coerceAtMost(NATIVE_STAGGER_MAX_MS.toFloat())
        step /= 1.05f
    }
}
private const val NATIVE_OVERFLOW_PENALTY_MULTIPLIER = 1_000.0
private const val NATIVE_CJK_BREAK_PENALTY_RATIO = 0.15
private const val NATIVE_NORMAL_BREAK_PENALTY_RATIO = 0.50
private const val NATIVE_SPACE_BREAK_REWARD_RATIO = 0.40
private const val NATIVE_PUNCTUATION_BREAK_REWARD_RATIO = 0.60
private const val NATIVE_RENDER_PIPELINE_LEAD_MS = 0f
