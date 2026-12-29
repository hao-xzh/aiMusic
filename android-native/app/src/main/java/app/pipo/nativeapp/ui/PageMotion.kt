package app.pipo.nativeapp.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class Route { RestoringAccount, Welcome, Browse, Player, Settings, AiSettings, Taste, Login }

private val Route.withChrome get() = this != Route.Welcome && this != Route.Login && this != Route.AiSettings

private data class PageSlot(val depth: Int, val route: Route, val overPlayer: Boolean)

private class PageLayer(val slot: PageSlot, initiallyOpen: Boolean) {
    val motion = BrowseOverlayMotion(initiallyOpen)
    val enterMs = when (slot.route) {
        Route.AiSettings -> 280
        Route.Browse -> 400
        else -> 300
    }
}

/**
 * 页面身份跟随现有返回栈。被盖住的页面保留滚动和编辑状态，完全盖住后不再绘制或接收触摸。
 * 播放器仍由 PlayerExpansionSurface 单独控制，在它上方打开的设置沿原路退回。
 */
@Composable
internal fun PipoPageStack(
    backStack: List<Route>,
    current: Route,
    allowSwipe: Boolean,
    animationsEnabled: Boolean,
    onBack: () -> Unit,
    background: Modifier,
    content: @Composable (route: Route, pageMotion: Modifier, active: Boolean) -> Unit,
) {
    val requested = remember(backStack, current) {
        val playerDepth = backStack.indexOf(Route.Player)
        (backStack + current).mapIndexedNotNull { depth, route ->
            if (route == Route.Player) null
            else PageSlot(depth, route, playerDepth >= 0 && depth > playerDepth)
        }
    }
    var mounted by remember { mutableStateOf<List<PageLayer>>(emptyList()) }
    val pages = remember(requested, mounted, animationsEnabled) {
        val enteringHome = current == Route.Browse && mounted.any { it.slot.route == Route.Welcome }
        val live = requested.map { slot ->
            mounted.firstOrNull { it.slot == slot } ?: PageLayer(
                slot, initiallyOpen = !animationsEnabled || mounted.isEmpty() || (slot.depth == 0 && !enteringHome),
            )
        }
        // 只保留可见的退场层。退出账号立即清掉旧页面，不能在欢迎页下露出上个账号。
        val leaving = mounted.lastOrNull()?.takeIf {
            animationsEnabled && current != Route.Welcome && it.slot !in requested &&
                (it.slot.depth >= requested.size || enteringHome)
        }
        if (leaving != null) live + leaving else live
    }
    SideEffect { if (mounted != pages) mounted = pages }
    val focus = LocalFocusManager.current
    LaunchedEffect(current) { focus.clearFocus() }
    pages.forEachIndexed { index, page ->
        key(page) {
            val slot = page.slot
            val open = slot in requested
            val active = open && slot.depth == backStack.size && current == slot.route
            val motion = page.motion
            val below = pages.getOrNull(index - 1)
            val above = pages.getOrNull(index + 1)
            val onboarding = !open && slot.route == Route.Welcome && current == Route.Browse
            val samePlaneAbove = above?.takeIf { it.slot.overPlayer == slot.overPlayer }
            val covered by remember(samePlaneAbove) {
                derivedStateOf { samePlaneAbove != null && samePlaneAbove.motion.progress >= 1f }
            }
            val sharedDock = slot.route.withChrome &&
                (samePlaneAbove?.slot?.route?.withChrome == true ||
                    (below?.slot?.overPlayer == slot.overPlayer && below.slot.route.withChrome))
            LaunchedEffect(open, motion.dragging, animationsEnabled) {
                if (motion.dragging) return@LaunchedEffect
                val target = if (open) 1f else 0f
                val duration = when {
                    !animationsEnabled -> 0
                    onboarding -> 400
                    !open -> 280
                    motion.swipe -> 240
                    else -> page.enterMs
                }
                if (duration > 0 && motion.progress != target) {
                    val remaining = (duration * abs(target - motion.progress)).roundToInt()
                    animate(motion.progress, target, animationSpec = tween(remaining, easing = PageEase)) { value, _ ->
                        motion.progress = value
                    }
                }
                motion.progress = target
                motion.swipeDirection = 0f
                if (!open) mounted = mounted - page
            }
            val underlay = when (slot.route) {
                Route.Welcome, Route.Browse -> Modifier
                else -> Modifier.pageUnderlay(motion)
            }
            val travel = underlay.graphicsLayer {
                val p = motion.progress
                when {
                    onboarding -> {
                        alpha = p
                        translationY = -(1f - p) * 10.dp.toPx()
                    }
                    slot.route == Route.Browse && p < 1f -> {
                        translationY = (1f - p) * 14.dp.toPx()
                        // 欢迎页自身淡出，首页在下面保持不透明，避免中间帧透出黑底。
                        alpha = 1f
                    }
                    else -> {
                        pageTravel(motion, 18.dp)
                        // 普通进入时底页保持稳定，只有跟手返回才给底页横向视差。
                        val top = samePlaneAbove?.motion
                        if (top != null && top.swipe) {
                            translationX -= size.width * 0.085f * top.progress * top.swipeDirection
                        }
                    }
                }
            }
            Box(
                Modifier.fillMaxSize()
                    .zIndex(if (slot.overPlayer) 2f else 0f)
                    .layout { measurable, constraints ->
                        val child = measurable.measure(constraints)
                        layout(child.width, child.height) {
                            if (!covered) child.placeRelative(0, 0)
                        }
                    }
                    .browsePageInput(active)
                    .browseSwipeBack(active && allowSwipe && slot.depth > 0, animationsEnabled, motion, onBack)
                    .then(background)
                    .then(if (sharedDock) Modifier else travel),
            ) {
                content(slot.route, if (sharedDock) travel else Modifier, active)
            }
        }
    }
}
