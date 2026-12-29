package app.pipo.nativeapp.ui

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlin.math.roundToInt

private val toolbarHeight = 48.dp
internal fun portraitPlayerCoverHeight(width: Dp, height: Dp) = minOf(width * 1.20f, height * 0.64f)
private val controlInset = 12.dp
private val controlSize = 44.dp

private class HomeCoverFlightPlayback(val flight: HomeCoverFlight) {
    var finished by mutableStateOf(false)
        private set

    fun finish(onFinished: () -> Unit) {
        if (finished) return
        finished = true
        onFinished()
    }
}

private class HomeCoverLanding(val trackId: String?, val url: String?, flight: HomeCoverFlight) {
    val sourceUrl = flight.track.artworkUrl
    val transition = CoverTransition().apply {
        frames = CoverFrames(null, LoadedCover(url, flight.painter))
        showCurrent = true
    }
}

@Composable
private fun coverControlTint(
    edges: EdgeColors, width: Dp, height: Dp, zoom: Float, atEnd: Boolean,
): Color {
    val density = LocalDensity.current
    val insetTop = WindowInsets.statusBars.getTop(density)
    val fromRight = atEnd != (LocalLayoutDirection.current == LayoutDirection.Rtl)
    val x = (controlInset + controlSize / 2f) / width.coerceAtLeast(1.dp)
    val y = (with(density) { insetTop.toDp() } + toolbarHeight / 2f) / height.coerceAtLeast(1.dp)
    val surface = queueAwareCoverColor(edges, if (atEnd) "settingsTint" else "backTint") { palette ->
        val rgb = if (width > 0.dp && height > 0.dp) palette.coverSample?.controlRgb(
            ratio = width / height, zoom = zoom,
            centerX = if (fromRight) 1f - x else x, centerY = y,
            radiusX = 12.dp / width, radiusY = 12.dp / height,
        ) else null
        rgbToColor(rgb ?: palette.top)
    }
    val tone by remember(surface) {
        derivedStateOf(structuralEqualityPolicy()) { toneForColor(surface.value) }
    }
    return pickFg(tone)
}

internal class PlayerExpansionMotion {
    val expansion = mutableFloatStateOf(0f)
    var returning by mutableStateOf(false)
    val returnAmount get() = if (returning) expansion.floatValue.coerceIn(0f, 1f) else 0f
}

/** Expands the player from its mini surface or a sleeve selected on the home wall. */
@Composable
internal fun PlayerExpansionSurface(
    motion: PlayerExpansionMotion,
    expanded: Boolean,
    miniBounds: Rect,
    trackId: String?,
    artworkUrl: String?,
    coverVisible: Boolean,
    canCollapse: Boolean,
    isLandscape: Boolean,
    onReturnPortrait: (() -> Unit)?,
    onCollapse: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAi: (() -> Unit)?,
    homeFlight: HomeCoverFlight?,
    onHomeFlightFinished: () -> Unit,
    compactContent: @Composable () -> Unit,
    content: @Composable (EdgeColors, Dp) -> Unit,
) {
    var progress by motion.expansion
    var dragging by remember { mutableStateOf(false) }
    var dragEndSequence by remember { mutableIntStateOf(0) }
    val latestCollapse by rememberUpdatedState(onCollapse)
    val latestOpenAi by rememberUpdatedState(onOpenAi)
    val latestHomeFlightFinished by rememberUpdatedState(onHomeFlightFinished)
    val request = remember(homeFlight) { homeFlight?.let(::HomeCoverFlightPlayback) }
    val latestRequest by rememberUpdatedState(request)
    val lifecycleOwner = LocalLifecycleOwner.current
    val durationScale = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    val canFly = request != null && !isLandscape && durationScale > 0f &&
        LocalPlayerMotionEnabled.current &&
        lifecycleOwner.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.RESUMED)
    val homeEntry = request != null && !request.finished && !dragging && (expanded || canFly)
    val latestHomeEntry by rememberUpdatedState(homeEntry)
    val activeFlight = if (homeEntry && canFly) request else null
    val latestExpanded by rememberUpdatedState(expanded)
    val landing = LocalQueueCoverLanding.current
    val shelfReveal = landing.shelfReveal?.takeIf { expanded && !isLandscape }
    val sharedEntry = homeEntry || shelfReveal != null
    val pendingTrack = activeFlight?.flight?.track?.takeUnless { expanded }
    val visibleId = pendingTrack?.id ?: trackId
    val visibleUrl = if (pendingTrack != null) pendingTrack.artworkUrl else landing.visualArtworkUrl(trackId, artworkUrl)
    val collapsing by remember(expanded) { derivedStateOf { !expanded && progress > 0f } }
    val showCompact by remember { derivedStateOf { progress < .28f } }
    val incomingCover = remember(activeFlight, visibleId, visibleUrl) {
        activeFlight?.let { HomeCoverLanding(visibleId, visibleUrl, it.flight) }
    }
    val latestIncomingCover by rememberUpdatedState(incomingCover)
    var homeLanding by remember { mutableStateOf<HomeCoverLanding?>(null) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE && latestExpanded) latestRequest?.finish(latestHomeFlightFinished)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            latestRequest?.finish(latestHomeFlightFinished)
        }
    }
    // Queue acknowledgement may arrive mid-flight. Keep one uninterrupted animation clock.
    LaunchedEffect(activeFlight) {
        val flight = activeFlight?.flight ?: return@LaunchedEffect
        val start = flight.elapsed
        if (start < 1f) {
            val remaining = ((1f - start) * QueueCoverFlightDurationMs).roundToInt().coerceAtLeast(1)
            animate(start, 1f, animationSpec = tween(remaining, easing = LinearEasing)) { value, _ ->
                flight.elapsed = value
            }
        }
    }
    val arrived = activeFlight?.flight?.arrived ?: true
    LaunchedEffect(expanded, dragging, dragEndSequence, request, activeFlight, shelfReveal, arrived) {
        if (shelfReveal != null) progress = 1f
        if (expanded && request != null && !request.finished) {
            if (!dragging) progress = 1f
            if (!arrived) return@LaunchedEffect
            if (activeFlight != null) {
                // Present the real player with its static artwork before resuming motion
                // artwork, position ticks and the rest of the normal playback work.
                repeat(2) { withFrameNanos { } }
                homeLanding = latestIncomingCover
            }
            request.finish(latestHomeFlightFinished)
        }
        val target = if (expanded) 1f else 0f
        if (!expanded && progress > 0f) motion.returning = true
        if (expanded && progress == 0f) motion.returning = false
        if (!dragging && progress != target) {
            AnimationState(progress).animateTo(
                target,
                spring(dampingRatio = 0.94f, stiffness = if (expanded) 300f else 380f),
            ) {
                if (!dragging) progress = value
            }
        }
        if (!dragging) motion.returning = false
    }
    BoxWithConstraints(
        Modifier.fillMaxSize().zIndex(1f)
            // Keep playback state composed, but remove collapsed controls from hit testing.
            .layout { measurable, constraints ->
                val child = measurable.measure(constraints)
                layout(child.width, child.height) {
                    if (sharedEntry || progress > 0f) child.placeRelative(0, 0)
                }
            }
            .graphicsLayer {
                clip = !sharedEntry
                if (clip) shape = ExpandingPlayerShape(miniBounds, progress)
            }
            // Parent gestures only receive unconsumed taps; child buttons retain their handlers.
            .pointerInput(onOpenAi != null) {
                detectTapGestures(onTap = {}, onDoubleTap = if (onOpenAi != null) {
                    { latestOpenAi?.invoke() }
                } else null)
            }
            .background(if (activeFlight == null && shelfReveal == null) Color(0xFF142130) else Color.Transparent),
    ) {
        val portraitCoverHeight = portraitPlayerCoverHeight(maxWidth, maxHeight)
        val coverWidth = if (isLandscape) landscapePlayerCoverWidth(maxWidth, maxHeight) else maxWidth
        val coverHeight = if (isLandscape) maxHeight else portraitCoverHeight
        val coverAspect = coverWidth / coverHeight.coerceAtLeast(1.dp)
        val seedColors = landing.preview?.palette?.takeIf { it.artworkUrl == visibleUrl }?.colors
            ?: landing.playerPalette(trackId, visibleUrl)?.colors
        val transition = rememberCoverTransition(
            visibleUrl, coverVisible && activeFlight == null, PipoMotion.CoverFadeMs, 960,
            trackId.takeIf { pendingTrack == null },
            sampleColors = true, seedColors = seedColors,
        )
        val frames = transition.frames
        val landedCover = incomingCover ?: homeLanding
        val playerCoverReady = transition.showCurrent && frames.current.url == visibleUrl &&
            frames.current.painter != null && frames.previous == null
        // Keep the landed sleeve in the real cover viewport while its normal image resolves.
        val waitingCover = landedCover?.takeIf {
            (expanded || activeFlight != null) && !isLandscape &&
                it.trackId == visibleId && it.url == visibleUrl && !playerCoverReady
        }
        LaunchedEffect(homeLanding, waitingCover) {
            if (homeLanding != null && homeLanding !== waitingCover) homeLanding = null
        }
        // Keep the landed frame on screen until the player has actually folded away.
        // Session metadata and the hidden player's next decode may still be catching up.
        val exitCover = remember(collapsing) {
            if (collapsing) {
                val frame = landedCover?.takeIf { it.trackId == trackId && it.url == visibleUrl && !playerCoverReady }
                    ?.transition?.frames?.current ?: frames.current
                if (frame.painter != null) CoverTransition().apply {
                    this.frames = CoverFrames(null, frame)
                    showCurrent = true
                } else null
            } else null
        }
        val playerTransition = exitCover ?: waitingCover?.transition ?: transition
        val visibleColors = exitCover?.frames?.current?.colors?.takeUnless { it === EmptyCoverColors }
            ?: waitingCover?.let {
                cachedCoverEdgeColors(visibleUrl) ?: cachedCoverEdgeColors(it.sourceUrl) ?: EmptyCoverColors
            }
            ?: if (transition.showCurrent) frames.current.colors else EmptyCoverColors
        val previousColors = frames.previous?.colors?.takeIf { transition.showCurrent && playerTransition === transition }
        val previewColors = landing.preview?.palette?.colors
        val zoom = if (isLandscape) 1f else PortraitPlayerCoverZoom
        val currentEdges = remember(visibleColors, coverAspect, zoom) { visibleColors.forCoverCrop(coverAspect, zoom) }
        val previousEdges = remember(previousColors, coverAspect, zoom) { previousColors?.forCoverCrop(coverAspect, zoom) }
        val previewEdges = remember(previewColors, coverAspect, zoom) { previewColors?.forCoverCrop(coverAspect, zoom) }
        val coverEdges = previewEdges ?: currentEdges
        val palette = remember(transition, currentEdges, previousEdges) {
            PlayerCoverPalette(previousEdges, currentEdges) { transition.progress }
        }
        val viewportWidth = constraints.maxWidth.toFloat()
        val viewportHeight = constraints.maxHeight.toFloat()
        val dragModifier = if (canCollapse && expanded) Modifier.pointerInput(viewportHeight) {
            val velocity = VelocityTracker()
            detectVerticalDragGestures(
                onDragStart = {
                    if (latestHomeEntry) progress = 1f
                    motion.returning = true
                    dragging = true
                    velocity.resetTracking()
                },
                onVerticalDrag = { change, amount ->
                    change.consume()
                    velocity.addPosition(change.uptimeMillis, change.position)
                    progress = (progress - amount / viewportHeight.coerceAtLeast(1f)).coerceIn(0f, 1f)
                },
                onDragEnd = {
                    val dismiss = progress < 0.84f ||
                        (progress < 0.97f && velocity.calculateVelocity().y > 1000f)
                    if (dismiss) latestCollapse()
                    dragging = false
                    dragEndSequence += 1
                },
                onDragCancel = { dragging = false; dragEndSequence += 1 },
            )
        } else Modifier
        Box(Modifier.fillMaxSize().then(dragModifier).graphicsLayer {
            val p = if (sharedEntry) 1f else progress.coerceIn(0f, 1f)
            // The surface carries the expansion; content only settles a short distance.
            translationY = 48.dp.toPx() * (1f - p)
            scaleX = 0.96f + 0.04f * p
            scaleY = scaleX
            val reveal = ((p - 0.12f) / 0.78f).coerceIn(0f, 1f)
            alpha = reveal * reveal * (3f - 2f * reveal)
        }) {
            // Show the selected record's actual player layout while its source resolves.
            // The controls must not send commands to the previous playback session.
            val pendingPage = if (pendingTrack != null) Modifier.clearAndSetSemantics { }
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                    }
                } else Modifier
            val pageReveal = if (activeFlight != null || shelfReveal != null) Modifier.drawWithContent {
                val revealed = activeFlight?.flight?.progress ?: shelfReveal?.invoke() ?: 1f
                clipRect(bottom = size.height * revealed) {
                    this@drawWithContent.drawContent()
                    if (activeFlight != null) drawRect(Color.Black, alpha = (1f - revealed) * QueueShelfScrimAlpha)
                }
            }.graphicsLayer() else Modifier
            CompositionLocalProvider(
                LocalHomeCoverFlight provides activeFlight?.flight,
                LocalPlayerCoverTransition provides playerTransition,
                LocalPlayerCoverPalette provides palette,
            ) {
                Box(Modifier.fillMaxSize().then(pageReveal).then(pendingPage)) {
                    val motionEnabled = LocalPlayerMotionEnabled.current && !sharedEntry
                    CompositionLocalProvider(LocalPlayerMotionEnabled provides motionEnabled) {
                        content(coverEdges, portraitCoverHeight)
                    }
                }
                if (activeFlight != null && !arrived) {
                    HomeCoverFlightOverlay(
                        flight = activeFlight.flight,
                        coverWidthPx = viewportWidth,
                        coverHeightPx = with(LocalDensity.current) { portraitCoverHeight.roundToPx().toFloat() },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (onReturnPortrait != null) {
                    val tint = coverControlTint(coverEdges, coverWidth, coverHeight, zoom, atEnd = false)
                    Box(Modifier.fillMaxWidth().statusBarsPadding().height(toolbarHeight)) {
                        PipoIconButton(onClick = onReturnPortrait,
                            modifier = Modifier.align(Alignment.CenterStart).padding(start = controlInset).size(controlSize)) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回竖屏", tint = tint, modifier = Modifier.size(24.dp))
                        }
                    }
                } else if (!isLandscape && (canCollapse || collapsing)) {
                    val collapseTint = coverControlTint(coverEdges, coverWidth, coverHeight, zoom, atEnd = false)
                    val settingsTint = coverControlTint(coverEdges, coverWidth, coverHeight, zoom, atEnd = true)
                    val controlsReveal = if (activeFlight != null) Modifier.graphicsLayer {
                        alpha = activeFlight.flight.progress
                    } else Modifier
                    Box(Modifier.fillMaxWidth().statusBarsPadding().height(toolbarHeight).then(controlsReveal)) {
                        PipoIconButton(
                            onClick = latestCollapse,
                            modifier = Modifier.align(Alignment.CenterStart).padding(start = controlInset)
                                .size(controlSize)
                                .semantics { contentDescription = "收起播放器" },
                        ) {
                            Canvas(Modifier.size(28.dp)) {
                                val chevron = Path().apply {
                                    moveTo(size.width * 0.18f, size.height * 0.36f)
                                    lineTo(size.width * 0.50f, size.height * 0.66f)
                                    lineTo(size.width * 0.82f, size.height * 0.36f)
                                }
                                drawPath(chevron, collapseTint, style = Stroke(width = 1.7.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                            }
                        }
                        PipoIconButton(
                            onClick = onOpenSettings,
                            modifier = Modifier.align(Alignment.CenterEnd).padding(end = controlInset)
                                .size(controlSize)
                                .semantics { contentDescription = "设置" },
                        ) {
                            GearIcon(color = settingsTint, modifier = Modifier.size(22.dp))
                        }
                    }
                }
            }
        }
        if (!sharedEntry && showCompact && miniBounds.width > 0f) {
            val density = LocalDensity.current
            Box(Modifier.offset {
                IntOffset((miniBounds.left * (1f - progress)).roundToInt(),
                    (miniBounds.top * (1f - progress)).roundToInt())
            }.width(with(density) { miniBounds.width.toDp() }).graphicsLayer {
                alpha = (1f - progress / 0.28f).coerceIn(0f, 1f)
            }) { compactContent() }
        }
    }
}

private class ExpandingPlayerShape(private val origin: Rect, private val progress: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val start = if (origin.width > 0f && origin.height > 0f) origin else
            Rect(size.width * 0.04f, size.height * 0.85f, size.width * 0.96f, size.height * 0.93f)
        val p = progress.coerceIn(0f, 1f)
        val radius = with(density) { PipoDimens.SurfaceCornerDp.toPx() } * (1f - p)
        return Outline.Rounded(RoundRect(
            left = start.left * (1f - p), top = start.top * (1f - p),
            right = start.right + (size.width - start.right) * p,
            bottom = start.bottom + (size.height - start.bottom) * p,
            cornerRadius = CornerRadius(radius),
        ))
    }
}
