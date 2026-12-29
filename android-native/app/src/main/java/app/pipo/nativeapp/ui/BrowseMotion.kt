package app.pipo.nativeapp.ui

import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs

internal val PageEase = CubicBezierEasing(0.2f, 0.76f, 0.22f, 1f)
internal const val BrowseTabMotionMs = 240
internal const val BrowseTabExitMs = 150
internal const val BrowseSearchMotionMs = 260
internal const val BrowseDetailEnterMs = 500
internal const val BrowseDetailExitMs = 440
internal val BrowseDetailCoverHeight = 420.dp

internal class BrowseOverlayMotion(initiallyOpen: Boolean) {
    var progress by mutableFloatStateOf(if (initiallyOpen) 1f else 0f)
    var dragging by mutableStateOf(false)
    var swipeDirection by mutableFloatStateOf(0f)
    val swipe get() = swipeDirection != 0f
}

// 先过渡到应用底色，再让新页面的文字出现。底色固定在窗口上，不跟随页面上浮。
internal fun Modifier.pageUnderlay(motion: BrowseOverlayMotion): Modifier = drawBehind {
    val p = motion.progress
    if (!motion.swipe && p > 0f && p < 1f) {
        drawRect(BrowseBackground, alpha = (p / 0.62f).coerceAtMost(1f))
    }
}

// 点击进入和返回共用同一条纵向路径。手势松开后沿手指的方向完成或回弹。
internal fun GraphicsLayerScope.pageTravel(motion: BrowseOverlayMotion, rise: Dp) {
    val p = motion.progress
    translationX = size.width * motion.swipeDirection * (1f - p)
    translationY = if (motion.swipe) 0f else (1f - p) * rise.toPx()
    alpha = if (motion.swipe) 1f else ((p - 0.22f) / 0.75f).coerceIn(0f, 1f)
}

@Composable
internal fun rememberBrowseOverlayMotion(open: Boolean, enterMs: Int, exitMs: Int): BrowseOverlayMotion {
    val motion = remember { BrowseOverlayMotion(open) }
    LaunchedEffect(open, motion.dragging, enterMs, exitMs) {
        if (motion.dragging) return@LaunchedEffect
        val target = if (open) 1f else 0f
        if (motion.progress != target) {
            val duration = ((if (open) enterMs else exitMs) * abs(target - motion.progress)).toInt()
            animate(motion.progress, target, animationSpec = tween(duration, easing = PageEase)) { value, _ ->
                motion.progress = value
            }
        }
        motion.swipeDirection = 0f
    }
    return motion
}

@Composable
internal fun <T : Any> retainBrowsePage(current: T?, motion: BrowseOverlayMotion): T? {
    var previous by remember { mutableStateOf(current) }
    val onscreen by remember(motion) { derivedStateOf { motion.dragging || motion.progress > 0f } }
    val keepPrevious = current == null && onscreen
    SideEffect { if (!keepPrevious) previous = current }
    return current ?: previous.takeIf { keepPrevious }
}

internal fun Modifier.browsePageInput(active: Boolean): Modifier = if (active) this else
    clearAndSetSemantics { invisibleToUser() }.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }

@Composable
internal fun Modifier.browseSwipeBack(
    enabled: Boolean,
    animationsEnabled: Boolean,
    motion: BrowseOverlayMotion,
    onBack: () -> Unit,
): Modifier {
    val back by rememberUpdatedState(onBack)
    if (!enabled) return this
    // 系统导航边缘由 Android 接管，应用内边缘手势覆盖三键导航等没有进度回调的场景。
    PredictiveBackHandler { events ->
        val initial = motion.progress
        try {
            events.collect { event ->
                if (animationsEnabled) {
                    motion.swipeDirection = if (event.swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
                    motion.dragging = true
                    motion.progress = (initial * (1f - event.progress)).coerceIn(0.001f, 1f)
                }
            }
            back()
        } finally {
            motion.dragging = false
        }
    }
    return pointerInput(motion, animationsEnabled) {
        val edgeWidth = 56.dp.toPx()
        val flingSpeed = 850.dp.toPx()
        val minimumFlingDistance = 24.dp.toPx()
        val touchSlop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.position.x > edgeWidth || motion.progress < 0.98f || size.width == 0) return@awaitEachGesture
            val velocity = VelocityTracker()
            velocity.addPosition(down.uptimeMillis, down.position)
            var claimed = false
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (event.changes.any { it.id != down.id && it.pressed } || change.isConsumed) break
                    val distance = (change.position.x - down.position.x).coerceAtLeast(0f)
                    velocity.addPosition(change.uptimeMillis, change.position)
                    if (!change.pressed) {
                        if (claimed) {
                            change.consume()
                            val speed = velocity.calculateVelocity().x
                            if (speed >= -flingSpeed && (distance >= size.width * 0.33f || (distance >= minimumFlingDistance && speed > flingSpeed))) back()
                        }
                        break
                    }
                    if (!claimed) {
                        val dy = abs(change.position.y - down.position.y)
                        if ((dy > touchSlop && dy >= distance) || change.position.x < down.position.x - touchSlop) break
                        if (distance <= touchSlop || distance < dy * 1.2f) continue
                        claimed = true
                        if (animationsEnabled) {
                            motion.swipeDirection = 1f
                            motion.dragging = true
                        }
                    }
                    change.consume()
                    if (animationsEnabled) motion.progress = (1f - (distance - touchSlop) / size.width).coerceIn(0.001f, 1f)
                }
            } finally {
                if (claimed) motion.dragging = false
            }
        }
    }
}

internal fun Modifier.browseContentReveal(progress: () -> Float): Modifier = graphicsLayer {
    val amount = progress().coerceIn(0f, 1f)
    translationY = (1f - amount) * 8.dp.toPx()
    alpha = 0.72f + 0.28f * amount
}

internal fun Modifier.browseDetailReveal(motion: BrowseOverlayMotion): Modifier = graphicsLayer {
    val p = if (motion.swipe) 1f else ((motion.progress - 0.16f) / 0.84f).coerceIn(0f, 1f)
    translationY = (1f - p) * 20.dp.toPx()
    alpha = p
}

internal fun BrowseOverlayMotion.detailCoverScale(): Float =
    if (swipe) 1f else 0.94f + 0.06f * progress

// 保存点击时的卡片位置。同步引起的重排、空封面或列表回收不能中断返回动画。
internal class BrowseCoverSource(val url: String) {
    var painter by mutableStateOf<Painter?>(null)
    var coordinates: LayoutCoordinates? = null
    var surface: androidx.compose.ui.graphics.Color? = null
    var origin: Rect? = null

    fun boundsIn(plane: LayoutCoordinates?): Rect? {
        val source = coordinates?.takeIf { it.isAttached } ?: return null
        val base = plane?.takeIf { it.isAttached } ?: return null
        val rect = base.localBoundingBoxOf(source, clipBounds = false)
        return rect.takeIf { !it.isEmpty && it.bottom > 0 && it.top < base.size.height }
    }
}

private data class LibraryPanelShape(val bounds: Rect, val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density) =
        Outline.Rounded(RoundRect(bounds, CornerRadius(radius)))
}

// 用同一个圆角边界裁切画面和触控区域，返回时已露出的卡片可以立即点击。
internal fun Modifier.libraryPanel(from: Rect, motion: BrowseOverlayMotion): Modifier = graphicsLayer {
    val p = motion.progress
    clip = p < 1f
    if (clip) {
        val bounds = androidx.compose.ui.geometry.lerp(from, Rect(Offset.Zero, size), p)
        shape = LibraryPanelShape(bounds, 16.dp.toPx() * (1f - p))
    }
    alpha = if (p > 0f) 1f else 0f
}
