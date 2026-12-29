package app.pipo.nativeapp.ui

import androidx.compose.ui.Modifier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// 竖屏与横屏封面遮罩的半透明位置，采样和背景收色使用同一参照。
internal const val BottomCoverSeam = 0.85f
internal const val RightCoverSeam = 0.896f

/** 在接缝保留分区色，向阅读区保留低强度的同源颜色。 */
internal fun Modifier.coverBlendBackground(
    horizontal: Boolean,
    coverExtent: (Size) -> Float,
    nearStart: () -> Color,
    nearMiddle: () -> Color,
    nearEnd: () -> Color,
    surface: () -> Color,
    seamPosition: Float = if (horizontal) RightCoverSeam else BottomCoverSeam,
    coverOffsetPx: Float = 0f,
    surfaceEnd: ((Size) -> Float)? = null,
): Modifier = drawWithCache {
    val extent = coverExtent(size).coerceAtLeast(1f)
    val start = coverOffsetPx + extent * seamPosition
    val coverEnd = coverOffsetPx + extent
    val end = (surfaceEnd?.invoke(size) ?: (coverEnd + minOf(extent * 0.42f, 180.dp.toPx())))
        .coerceAtLeast(start + 1f)
    val base = surface()
    val first = nearStart()
    val middle = nearMiddle()
    val last = nearEnd()
    val edgeStops = arrayOf(0f to first, 0.16f to first, 0.50f to middle, 0.84f to last, 1f to last)
    // 检查全色域的亮暗端点，确保插值后的分区色也不会跨过正文的明暗分界。
    val darkest = Color(minOf(first.red, middle.red, last.red), minOf(first.green, middle.green, last.green),
        minOf(first.blue, middle.blue, last.blue))
    val lightest = Color(maxOf(first.red, middle.red, last.red), maxOf(first.green, middle.green, last.green),
        maxOf(first.blue, middle.blue, last.blue))
    val tone = toneForColor(base)
    val limitingEdge = if (tone == Tone.Dark) darkest else lightest
    fun safeOpacity(initial: Float): Float {
        var opacity = initial
        while (opacity < 1f && toneForColor(base.copy(alpha = opacity).compositeOver(limitingEdge)) != tone) {
            opacity = ((1f + opacity) * 0.5f).let { if (it > 0.995f) 1f else it }
        }
        return opacity
    }
    val join = ((coverEnd - start) / (end - start)).coerceIn(0.05f, 0.92f)
    val surfaceStops = if (surfaceEnd != null) arrayOf(
        0f to base.copy(alpha = 0f), 0.30f to base.copy(alpha = 0.18f),
        0.72f to base.copy(alpha = 0.84f), 1f to base,
    ) else arrayOf(
        0f to base.copy(alpha = 0f),
        join * 0.50f to base.copy(alpha = 0.30f),
        join to base.copy(alpha = safeOpacity(if (horizontal) 0.92f else 0.84f)),
        1f to base.copy(alpha = safeOpacity(0.96f)),
    )
    val edgeBrush = if (horizontal) {
        Brush.verticalGradient(colorStops = edgeStops)
    } else {
        Brush.horizontalGradient(colorStops = edgeStops)
    }
    val surfaceBrush = if (horizontal) {
        Brush.horizontalGradient(colorStops = surfaceStops, startX = start, endX = end)
    } else {
        Brush.verticalGradient(colorStops = surfaceStops, startY = start, endY = end)
    }
    onDrawBehind {
        drawRect(edgeBrush)
        drawRect(surfaceBrush)
    }
}

/** 标题与正文使用同一底色，避免浅封面中间出现一截白色光带。 */
@Composable
internal fun titleShade(edges: EdgeColors): State<Color> =
    queueAwareCoverColor(edges, "playerTitleShade") { palette ->
        val surface = appleMusicPortraitSurfaceColor(palette).readingSurface()
        val range = palette.titleLightness
        val risk = when {
            range == null -> 0f
            toneForColor(surface) == Tone.Dark -> ((164 - range.first) / 120f).coerceIn(0f, 1f)
            else -> ((range.last - 124) / 116f).coerceIn(0f, 1f)
        }
        surface.copy(alpha = risk * 0.78f)
    }

/** 限定在文字覆盖区的柔边衬底，保留其余封面原始明暗。 */
internal fun Modifier.coverTextScrim(
    shadeColor: State<Color>,
    solidStart: Dp,
    solidEnd: Dp,
    strength: Float,
): Modifier = drawWithCache {
    val start = (solidStart - 76.dp).toPx()
    val end = (solidEnd + 96.dp).toPx()
    val anchor = shadeColor.value
    val shade = anchor.copy(alpha = anchor.alpha * strength.coerceIn(0f, 1f))
    val rise = (solidStart.toPx() - start) / (end - start)
    val fall = (solidEnd.toPx() - start) / (end - start)
    val brush = Brush.verticalGradient(
        0f to shade.copy(alpha = 0f),
        rise * 0.25f to shade.copy(alpha = shade.alpha * 0.15f),
        rise * 0.75f to shade.copy(alpha = shade.alpha * 0.85f),
        rise to shade,
        fall to shade,
        fall + (1f - fall) * 0.75f to shade.copy(alpha = shade.alpha * 0.15f),
        1f to shade.copy(alpha = 0f),
        startY = start,
        endY = end,
    )
    onDrawBehind { drawRect(brush) }
}
