package app.pipo.nativeapp.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first

@Composable
internal fun ChatToolViewport(
    expanded: Boolean,
    active: Boolean,
    maxHeight: Dp,
    scrollbarColor: Color,
    onUserBrowse: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    // Keep these outside AnimatedVisibility: folding a group must not reset browsing.
    val scrollState = rememberScrollState()
    var followLatest by remember { mutableStateOf(true) }
    var dragging by remember { mutableStateOf(false) }
    var ownsGesture by remember { mutableStateOf(false) }
    val notifyUserBrowse by rememberUpdatedState(onUserBrowse)
    val connection = remember(scrollState) {
        object : NestedScrollConnection {
            private fun overflows(): Boolean = scrollState.maxValue in 1 until Int.MAX_VALUE

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (!ownsGesture && !overflows()) return Offset.Zero
                ownsGesture = true
                if (consumed.y > 0f) followLatest = false
                else if (consumed.y < 0f && scrollState.value >= scrollState.maxValue) followLatest = true
                // Let the inner scrollable keep its movement; intercept only its remainder.
                return Offset(0f, available.y)
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                val isolate = ownsGesture || overflows()
                ownsGesture = false
                return if (isolate) Velocity(0f, available.y) else Velocity.Zero
            }
        }
    }

    LaunchedEffect(scrollState) {
        scrollState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    dragging = true
                    ownsGesture = scrollState.maxValue in 1 until Int.MAX_VALUE
                    followLatest = false
                    notifyUserBrowse()
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> dragging = false
            }
        }
    }

    LaunchedEffect(scrollState) {
        snapshotFlow { !dragging && !scrollState.isScrollInProgress }.collectLatest { idle ->
            if (idle) {
                // A drag's fling starts before the next frame. Keep ownership across that handoff,
                // including a layout change that temporarily makes the content fit.
                withFrameNanos { }
                if (!dragging && !scrollState.isScrollInProgress) {
                    ownsGesture = false
                    if (scrollState.maxValue != Int.MAX_VALUE && scrollState.value >= scrollState.maxValue) {
                        followLatest = true
                    }
                }
            }
        }
    }

    LaunchedEffect(scrollState, expanded, active) {
        snapshotFlow { if (expanded && active && followLatest) scrollState.maxValue else -1 }
            .collectLatest { maximum ->
                if (maximum < 0 || maximum == Int.MAX_VALUE) return@collectLatest
                snapshotFlow { !dragging && !scrollState.isScrollInProgress }.first { it }
                withFrameNanos { }
                val latestMaximum = scrollState.maxValue
                if (followLatest && !dragging && !scrollState.isScrollInProgress &&
                    latestMaximum != Int.MAX_VALUE && scrollState.value < latestMaximum
                ) {
                    scrollState.scrollTo(latestMaximum)
                }
            }
    }

    AnimatedVisibility(
        visible = expanded,
        enter = expandVertically(tween(220, easing = FastOutSlowInEasing), expandFrom = Alignment.Top) + fadeIn(tween(160)),
        exit = shrinkVertically(tween(180, easing = FastOutSlowInEasing), shrinkTowards = Alignment.Top) + fadeOut(tween(120)),
    ) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = maxHeight)
                .nestedScroll(connection).clipToBounds()
                .drawWithContent {
                    drawContent()
                    val maximum = scrollState.maxValue
                    if (maximum in 1 until Int.MAX_VALUE && size.height > 0f) {
                        val totalHeight = size.height + maximum.toFloat()
                        val thumbHeight = (size.height * size.height / totalHeight)
                            .coerceAtLeast(16.dp.toPx()).coerceAtMost(size.height)
                        val thumbTop = (size.height - thumbHeight) * scrollState.value.toFloat() / maximum
                        val width = 2.dp.toPx()
                        drawRoundRect(
                            color = scrollbarColor.copy(alpha = scrollbarColor.alpha * 0.4f),
                            topLeft = Offset(size.width - width, thumbTop),
                            size = Size(width, thumbHeight),
                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(width / 2f),
                        )
                    }
                }
                .verticalScroll(scrollState).padding(end = 8.dp, bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            content = content,
        )
    }
}
