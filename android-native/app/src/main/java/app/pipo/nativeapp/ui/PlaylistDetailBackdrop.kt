package app.pipo.nativeapp.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.pipo.nativeapp.data.coverImageRequest
import coil.compose.AsyncImage
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal const val DetailCoverZoom = 1.025f
private const val DetailCoverBottomSeam = 0.86f
private const val BrowseTextContrast = 4.5f
private const val CoverEllipseWidth = 1.16f
private const val CoverBlurTop = 0.38f

internal data class BrowseCoverContentColors(
    val ink: Color = BrowseInk,
    val muted: Color = BrowseMuted,
    val onInk: Color = Color.Black,
    val accent: Color = PipoColors.Accent,
    val lightSurface: Boolean = false,
    val toolbarInk: Color = ink,
    val toolbarButton: Color = Color.Transparent,
    val toolbarShadow: Shadow? = null,
    val titleInk: Color = ink,
    val titleShadow: Shadow? = null,
    val captionShadow: Shadow? = null,
) {
    val disabledContainer: Color
        get() = if (lightSurface) ink.copy(alpha = 0.12f) else Color.Unspecified
    val disabledInk: Color
        get() = if (lightSurface) muted else Color.Unspecified
}

internal val LocalBrowseCoverColors = staticCompositionLocalOf { BrowseCoverContentColors() }

internal fun Modifier.browseToolbarButton(colors: BrowseCoverContentColors): Modifier =
    if (colors.toolbarButton == Color.Transparent) this else drawBehind {
        drawCircle(colors.toolbarButton, radius = minOf(19.dp.toPx(), size.minDimension / 2f))
    }

private fun LazyListState.coverScrollPx(height: Float): Float =
    if (firstVisibleItemIndex == 0) firstVisibleItemScrollOffset.toFloat().coerceAtMost(height) else height

@Composable
internal fun PlaylistDetailBackdrop(
    coverUrl: String?,
    showTopCover: Boolean,
    topCoverHeight: Dp,
    topCoverOffsetPx: Float,
    darkSurface: Boolean = false,
    fallbackCoverUrl: String? = null,
    coverScrimAlpha: Float = 0f,
    coverOpacity: () -> Float = { 1f },
    coverScale: () -> Float = { 1f },
    coverPreview: Painter? = null,
    adaptiveScroll: LazyListState? = null,
    onLightSurfaceChanged: ((Boolean) -> Unit)? = null,
    content: @Composable () -> Unit = {},
) {
    val primaryUrl = coverUrl?.takeIf(String::isNotBlank)
    val fallbackUrl = fallbackCoverUrl?.takeIf { it.isNotBlank() && it != primaryUrl }
    var primaryLoaded by remember(primaryUrl) { mutableStateOf(false) }
    var coverSize by remember { mutableStateOf(IntSize.Zero) }
    val primaryColors = key(primaryUrl) { useCoverEdgeColors(primaryUrl) }
    val fallbackColors = key(fallbackUrl) { useCoverEdgeColors(fallbackUrl) }
    val visibleColors = if (primaryLoaded || !showTopCover || (coverPreview != null && adaptiveScroll != null)) {
        primaryColors
    } else {
        fallbackColors
    }
    val edges = remember(visibleColors, coverSize, showTopCover) {
        if (showTopCover && coverSize.height > 0) {
            visibleColors.forCoverCrop(
                aspectRatio = coverSize.width.toFloat() / coverSize.height,
                zoom = DetailCoverZoom,
                bottomSeam = DetailCoverBottomSeam,
            )
        } else {
            visibleColors
        }
    }
    val adaptive = adaptiveScroll != null
    val base = remember(edges, darkSurface, adaptive) {
        // 直接延续当前裁切下缘的连续色块。文字对比度由前景处理，保留封面自身的明度和色相。
        val surface = appleMusicPortraitSurfaceColor(edges, fallback = if (darkSurface || adaptive) BrowseBackground else PipoColors.Bg1)
        if (darkSurface && !adaptive) Color.Black.copy(alpha = readableBrowseShade(surface)).compositeOver(surface) else surface
    }
    // 底栏延续列表底色，与滚动中的状态栏取色分开。
    val tabSurface = LocalBrowseTabSurface.current
    if (tabSurface != null) SideEffect { tabSurface.value = base }
    val shadowRadius = with(LocalDensity.current) { 2.dp.toPx() }
    val adaptiveColors = remember(edges, base, adaptive, shadowRadius, showTopCover, coverSize) {
        if (!adaptive) return@remember null
        val lightSurface = toneForColor(base) == Tone.Dark
        val strongest = if (lightSurface) Color.Black else Color.White
        val onInk = if (lightSurface) Color.White else Color.Black
        fun readable(color: Color): Color =
            strongest.copy(alpha = contrastTintAlpha(color, strongest, base)).compositeOver(color)
        val ink = readable(if (lightSurface) BrowseBackground else BrowseInk)
        val ratio = coverSize.width.toFloat() / coverSize.height.coerceAtLeast(1)
        fun patch(x: Float, y: Float, radiusX: Float, fallback: Color): Color {
            if (!showTopCover || ratio <= 0f) return fallback
            val rgb = edges.coverSample?.controlRgb(ratio, DetailCoverZoom, x, y, radiusX, 0.05f)
            return rgbToColor(rgb, fallback)
        }
        val toolbarLight = toneForColor(patch(0.25f, 0.14f, 0.15f, rgbToColor(edges.top, base))) == Tone.Dark
        val button = if (toolbarLight) Color.White else Color.Black
        // 标题落在原图上，可能与下方曲目列表的明暗相反。
        val titleLight = toneForColor(patch(0.28f, 0.68f, 0.22f, base)) == Tone.Dark
        val titleInk = if (titleLight == lightSurface) ink else onInk
        fun shadow(color: Color) =
            if (showTopCover) Shadow(color.copy(alpha = 0.86f), blurRadius = shadowRadius) else null
        BrowseCoverContentColors(
            ink = ink,
            muted = readable(if (lightSurface) Color(0xFF49515B) else BrowseMuted),
            onInk = onInk,
            accent = readable(PipoColors.Accent),
            lightSurface = lightSurface,
            toolbarInk = if (toolbarLight) BrowseBackground else BrowseInk,
            toolbarButton = if (showTopCover) button.copy(alpha = 0.62f) else Color.Transparent,
            toolbarShadow = shadow(button),
            titleInk = titleInk,
            titleShadow = shadow(if (titleLight) Color.White else Color.Black),
            captionShadow = shadow(onInk),
        )
    }
    val middle = rgbToColor(edges.bottomMiddle ?: edges.seam, fallback = base)
    val left = rgbToColor(edges.bottomLeft, fallback = middle)
    val right = rgbToColor(edges.bottomRight, fallback = middle)
    val seamShade = remember(edges, left, middle, right, coverScrimAlpha, darkSurface, adaptive) {
        if (adaptive) return@remember 0f
        if (darkSurface) {
            val representative = rgbToColor(edges.ambient, fallback = middle)
            val brightest = listOf(left, middle, right, representative).maxBy { it.luminance() }
            maxOf(coverScrimAlpha, readableBrowseShade(brightest))
        } else {
            coverScrimAlpha
        }
    }
    val seamScrim = Color.Black.copy(alpha = seamShade)
    val staticCoverScrim = remember(darkSurface, coverScrimAlpha, seamScrim, adaptive) {
        if (adaptive) return@remember null
        val toolbarShade = if (darkSurface) {
            maxOf(coverScrimAlpha, readableBrowseShade(Color.White, BrowseInk))
        } else {
            coverScrimAlpha
        }
        val toolbar = Color.Black.copy(alpha = toolbarShade)
        val hero = Color.Black.copy(alpha = coverScrimAlpha)
        Brush.verticalGradient(
            colorStops = arrayOf(
                0f to toolbar,
                0.16f to toolbar,
                0.28f to hero,
                0.35f to hero,
                0.49f to seamScrim,
                1f to seamScrim,
            ),
        )
    }
    val backdrop = if (!adaptive && showTopCover && (primaryLoaded || fallbackUrl != null)) {
        Modifier.coverBlendBackground(
            horizontal = false,
            coverExtent = { coverSize.height.toFloat() },
            nearStart = { seamScrim.compositeOver(left) },
            nearMiddle = { seamScrim.compositeOver(middle) },
            nearEnd = { seamScrim.compositeOver(right) },
            surface = { base },
            seamPosition = DetailCoverBottomSeam,
            coverOffsetPx = topCoverOffsetPx,
            surfaceEnd = { topCoverOffsetPx + coverSize.height * 1.20f },
        )
    } else {
        Modifier.background(base)
    }

    if (onLightSurfaceChanged != null) {
        val lightStatus = remember(adaptiveScroll, edges, coverSize, adaptiveColors, showTopCover) {
            val lightBase = adaptiveColors?.lightSurface == true
            val sample = edges.coverSample
            val height = coverSize.height.toFloat()
            if (adaptiveScroll == null || !showTopCover || sample == null || height <= 0f || coverSize.width <= 0) {
                return@remember derivedStateOf { lightBase }
            }
            // 状态栏跟随滚过顶部的封面区域，只有深浅模式变化才触发重组。
            val ratio = coverSize.width / height
            val tones = BooleanArray(17) { step ->
                val y = step / 16f + 0.04f
                if (y >= DetailCoverBottomSeam) lightBase else {
                    val rgb = sample.controlRgb(ratio, DetailCoverZoom, 0.5f, y, 0.48f, 0.04f)
                    toneForColor(rgbToColor(rgb, base)) == Tone.Dark
                }
            }
            derivedStateOf { tones[(adaptiveScroll.coverScrollPx(height) / height * tones.lastIndex).roundToInt()] }
        }.value
        SideEffect { onLightSurfaceChanged(lightStatus) }
    }
    Box(Modifier.fillMaxSize().then(backdrop)) {
        PlaylistDetailTopCover(
            coverUrl = primaryUrl ?: fallbackUrl,
            height = topCoverHeight,
            offsetPx = topCoverOffsetPx,
            visible = showTopCover,
            fallbackCoverUrl = fallbackUrl?.takeIf { primaryUrl != null },
            coverBackground = if (adaptive) base else Color(0xFF11151D),
            scrim = staticCoverScrim,
            adaptiveScroll = adaptiveScroll,
            sample = edges.coverSample,
            opacity = coverOpacity,
            scale = coverScale,
            preview = coverPreview,
            onSizeChanged = { coverSize = it },
            onLoaded = { primaryLoaded = primaryUrl != null },
        )
        if (adaptiveColors != null) {
            CompositionLocalProvider(LocalBrowseCoverColors provides adaptiveColors, content = content)
        } else {
            content()
        }
    }
}

private fun contrastTintAlpha(from: Color, toward: Color, against: Color, minimumContrast: Float = BrowseTextContrast): Float {
    val againstLuminance = against.luminance()
    val lighter = toward.luminance() > againstLuminance
    fun meetsContrast(color: Color): Boolean {
        val luminance = color.luminance()
        return if (lighter) {
            (luminance + 0.05f) / (againstLuminance + 0.05f) >= minimumContrast
        } else {
            (againstLuminance + 0.05f) / (luminance + 0.05f) >= minimumContrast
        }
    }
    if (meetsContrast(from)) return 0f
    var low = 0f
    var high = 1f
    repeat(8) {
        val mid = (low + high) * 0.5f
        if (meetsContrast(toward.copy(alpha = mid).compositeOver(from))) high = mid else low = mid
    }
    return high
}

private fun readableBrowseShade(color: Color, ink: Color = BrowseMuted): Float {
    val maxLuminance = (ink.luminance() + 0.05f) / 4.5f - 0.05f
    if (color.luminance() <= maxLuminance) return 0f
    var low = 0f
    var high = 1f
    repeat(8) {
        val alpha = (low + high) * 0.5f
        if (Color.Black.copy(alpha = alpha).compositeOver(color).luminance() > maxLuminance) {
            low = alpha
        } else {
            high = alpha
        }
    }
    return high
}

@Composable
private fun DetailCoverImage(
    url: String,
    modifier: Modifier,
    fallbackUrl: String? = null,
    preview: Painter? = null,
    onLoaded: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val model = remember(context, url) { coverImageRequest(context, url, maxDecodeSizePx = 960) }
    Box(modifier) {
        // Keep the local artwork visible until the remote cover has loaded, including on failure.
        if (fallbackUrl != null && fallbackUrl != url) {
            DetailCoverImage(
                url = fallbackUrl,
                modifier = Modifier.fillMaxSize(),
            )
        }
        AsyncImage(
            model = model,
            contentDescription = null,
            placeholder = preview,
            error = preview,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
            onSuccess = { if (it.result.request.data == url) onLoaded?.invoke() },
        )
    }
}

// 使用已有缩略图按实际裁切生成下缘的柔焦层。只在图片或尺寸改变时计算，
// 让低版本 Android 也能渐进模糊，不需要再解码封面或逐帧处理整张大图。
private fun CoverColorSample.blurredCoverEdge(ratio: Float): Bitmap {
    val width = 48
    val height = (width * (1f - CoverBlurTop) / ratio).roundToInt().coerceIn(12, 64)
    val pixels = IntArray(width * height)
    for (row in 0 until height) {
        val y = CoverBlurTop + (row + 0.5f) / height * (1f - CoverBlurTop)
        for (column in 0 until width) {
            val x = (column + 0.5f) / width
            val dx = (x - 0.5f) / CoverEllipseWidth
            val distance = sqrt(dx * dx + y * y)
            val t = ((distance - 0.60f) / 0.23f).coerceIn(0f, 1f)
            if (t == 0f || distance > 1.04f) continue
            val soften = t * t * (3f - 2f * t)
            val radius = 0.035f + 0.09f * soften
            val rgb = controlRgb(ratio, DetailCoverZoom, x, y, radius / ratio, radius) ?: continue
            pixels[row * width + column] = android.graphics.Color.argb(
                (255f * soften).roundToInt(), rgb[0], rgb[1], rgb[2],
            )
        }
    }
    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
}

private fun Modifier.coverTransition(scrim: Brush?, sample: CoverColorSample?): Modifier = drawWithCache {
    if (scrim != null) {
        // 云盘等固定深色页面保留原有过渡。
        val fade = Brush.verticalGradient(
            0f to Color.Black,
            0.48f to Color.Black,
            0.64f to Color.Black.copy(alpha = 0.92f),
            0.80f to Color.Black.copy(alpha = 0.54f),
            0.94f to Color.Black.copy(alpha = 0.13f),
            1f to Color.Transparent,
        )
        return@drawWithCache onDrawWithContent {
            drawContent()
            drawRect(scrim)
            drawRect(fade, blendMode = BlendMode.DstIn)
        }
    }
    if (size.isEmpty()) return@drawWithCache onDrawWithContent { drawContent() }
    val ratio = size.width / size.height
    val softEdge = sample?.blurredCoverEdge(ratio)?.asImageBitmap()
    val edgeTop = (size.height * CoverBlurTop).roundToInt()
    val edgeSize = IntSize(size.width.roundToInt(), size.height.roundToInt() - edgeTop)
    val center = Offset(size.width / 2f, 0f)
    // 与柔焦层使用同一椭圆。两侧先融入背景，中央主体保留到更靠下的位置。
    val fade = Brush.radialGradient(
        0f to Color.Black,
        0.70f to Color.Black,
        0.77f to Color.Black.copy(alpha = 0.90f),
        DetailCoverBottomSeam to Color.Black.copy(alpha = 0.50f),
        0.95f to Color.Black.copy(alpha = 0.07f),
        1f to Color.Transparent,
        center = center,
        radius = size.height,
    )
    onDrawWithContent {
        drawContent()
        if (softEdge != null) {
            drawImage(softEdge, dstOffset = IntOffset(0, edgeTop), dstSize = edgeSize)
        }
        scale(CoverEllipseWidth * ratio, 1f, pivot = center) {
            drawRect(
                brush = fade,
                topLeft = Offset(center.x - size.height, 0f),
                size = Size(size.height * 2f, size.height),
                blendMode = BlendMode.DstIn,
            )
        }
    }
}

@Composable
private fun PlaylistDetailTopCover(
    coverUrl: String?,
    height: Dp,
    offsetPx: Float,
    visible: Boolean,
    fallbackCoverUrl: String?,
    coverBackground: Color,
    scrim: Brush?,
    adaptiveScroll: LazyListState?,
    sample: CoverColorSample?,
    opacity: () -> Float,
    scale: () -> Float,
    preview: Painter?,
    onSizeChanged: (IntSize) -> Unit,
    onLoaded: () -> Unit,
) {
    val transition = remember(scrim, sample) { Modifier.coverTransition(scrim, sample) }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
            .onSizeChanged(onSizeChanged)
            .offset { IntOffset(0, offsetPx.roundToInt()) }
            .graphicsLayer {
                translationY = -(adaptiveScroll?.coverScrollPx(size.height) ?: 0f)
                alpha = if (visible) opacity() else 0f
                scaleX = scale()
                scaleY = scaleX
                compositingStrategy = CompositingStrategy.Offscreen
            }
            .then(transition),
    ) {
        if (coverUrl != null) {
            DetailCoverImage(
                url = coverUrl,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = DetailCoverZoom
                        scaleY = DetailCoverZoom
                    }
                    .background(coverBackground),
                fallbackUrl = fallbackCoverUrl,
                preview = preview,
                onLoaded = onLoaded,
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.linearGradient(
                            colors = listOf(
                                PipoColors.Accent.copy(alpha = 0.18f),
                                PipoColors.Bg1,
                            ),
                        ),
                    ),
                contentAlignment = androidx.compose.ui.Alignment.Center,
            ) {
                PipoVinylLogo(
                    modifier = Modifier.fillMaxSize(0.22f),
                )
            }
        }
    }
}
