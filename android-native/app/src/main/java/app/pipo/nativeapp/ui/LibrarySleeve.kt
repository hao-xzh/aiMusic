package app.pipo.nativeapp.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pipo.nativeapp.data.coverImageRequest
import app.pipo.nativeapp.data.library.UnifiedPlaylist
import coil.compose.AsyncImagePainter
import coil.compose.rememberAsyncImagePainter
import kotlinx.coroutines.flow.first
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt

internal const val SleeveExpansionMs = 340
private val SleeveEase = CubicBezierEasing(.26f, .73f, .16f, 1f)
private val SleeveBase = Color(0xFF070B12)
private val SleevePaper = Color(0xFF293A4D)

internal fun librarySleeveSurface(edges: EdgeColors): Color =
    lerp(SleeveBase, appleMusicPortraitSurfaceColor(edges, SleeveBase), .38f)

@Composable
internal fun LibrarySleeve(
    playlist: UnifiedPlaylist,
    needsRetry: Boolean,
    localCover: String?,
    shelfWidth: Dp,
    expanded: Boolean,
    playing: Boolean,
    onExpand: () -> Unit,
    onCollapse: () -> Unit,
    onOpen: (BrowseCoverSource) -> Unit,
    onPlay: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val url = localCover ?: remember(playlist) { unifiedPlaylistCoverUrl(playlist) }
    val source = remember(playlist.id, url) { BrowseCoverSource(url.orEmpty()) }
    val progress = animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = tween(SleeveExpansionMs, easing = SleeveEase),
        label = "sleeve expansion",
    )
    // 先用现有封面响应点击，展开过半才升级清晰度。快速换选会取消升级，收起不重复解码。
    var decodeSize by remember(url) { mutableIntStateOf(if (expanded) 960 else 384) }
    if (expanded && decodeSize < 960 && url != null) {
        LaunchedEffect(url) {
            snapshotFlow { progress.value }.first { it >= .5f }
            decodeSize = 960
        }
    }
    val image = libraryCoverState(url, decodeSize)
    val decoded = image as? AsyncImagePainter.State.Success
    val artwork = rememberSleeveArtwork(decoded?.painter, image.isWaitingForCover())
    var edges by remember(playlist.id) { mutableStateOf(cachedCoverEdgeColors(url) ?: EmptyCoverColors) }
    LaunchedEffect(url, image) {
        if (decoded != null && url != null) {
            edges = sampleDecodedCover(url, decoded.result.drawable) ?: EmptyCoverColors
        } else if (!image.isWaitingForCover()) {
            edges = EmptyCoverColors
        }
    }
    DisposableEffect(source) {
        onDispose {
            source.coordinates = null
            source.painter = null
        }
    }

    val paper by animateColorAsState(librarySleevePaper(edges), tween(260), label = "sleeve paper")
    val surface by animateColorAsState(librarySleeveSurface(edges), tween(260), label = "sleeve surface")
    SideEffect { source.painter = artwork.current ?: decoded?.painter }
    val providers = remember(playlist.bindings) { playlist.bindings.map { it.providerId }.distinct() }
    val count = when {
        playlist.tracks.isNotEmpty() -> playlist.tracks.size
        playlist.bindings.size == 1 -> playlist.bindings.single().trackCount
        playlist.bindings.any { it.trackCount > 0 } -> null
        else -> 0
    }
    val layerPaint = remember { Paint() }

    SleeveFrame(shelfWidth, progress) { cardWidth, cardHeight, p ->
        val titleEnd = cardWidth * .29f
        val titleWidth = (cardWidth - 17.dp - titleEnd - (70.dp - titleEnd) * p).coerceAtLeast(0.dp)
        val compactMeta = 1f - p.segment(.06f, .56f)
        val detailMeta = p.segment(.18f, .72f)
        val ink = lerp(pickFg(toneForColor(paper)), BrowseInk, p.segment(.10f, .56f))

        Box(
            modifier
                .width(cardWidth)
                .height(cardHeight)
                .onGloballyPositioned { source.coordinates = it }
                .clip(RoundedCornerShape(mix(8f, 16f, p).dp))
                .clickable(role = Role.Button, onClickLabel = if (expanded) "进入歌单" else "展开歌单") {
                    if (expanded) {
                        source.surface = surface
                        onOpen(source)
                    } else {
                        onExpand()
                    }
                },
        ) {
            Canvas(Modifier.matchParentSize()) {
                val open = progress.value
                if (open < 1f) {
                    drawRect(
                        Brush.horizontalGradient(
                            0f to paper,
                            .48f to paper,
                            1f to lerp(paper, surface, .41f),
                        ),
                    )
                }
                if (open > 0f) drawRect(surface, alpha = open)
                val coverWidth = size.width * mix(.33f, 1f, open.segment(0f, .88f))
                val frame = Rect(size.width - coverWidth, 0f, size.width, size.height)
                val rim = open.segment(.88f, 1f)
                if (artwork.current != null || artwork.previous != null) {
                    if (rim < 1f) drawContext.canvas.saveLayer(frame, layerPaint)
                    drawSleeveCover(artwork, frame, surface, open, 0f)
                    if (rim < 1f) {
                        val featherEnd = frame.left + size.width * .21f
                        drawRect(
                            Brush.horizontalGradient(
                                0f to Color.Black.copy(alpha = rim),
                                .20f to Color.Black.copy(alpha = mix(.09f, 1f, rim)),
                                .52f to Color.Black.copy(alpha = mix(.55f, 1f, rim)),
                                1f to Color.Black,
                                startX = frame.left,
                                endX = featherEnd,
                            ),
                            topLeft = frame.topLeft,
                            size = frame.size,
                            blendMode = BlendMode.DstIn,
                        )
                        drawContext.canvas.restore()
                    }
                }
            }
            if (url == null || image is AsyncImagePainter.State.Error) {
                val coverWidth = cardWidth * mix(.33f, 1f, p.segment(0f, .88f))
                Icon(
                    Icons.Rounded.MusicNote,
                    contentDescription = null,
                    tint = ink.copy(alpha = .54f),
                    modifier = Modifier.align(AbsoluteAlignment.CenterRight)
                        .absoluteOffset(x = 12.dp - coverWidth * .5f, y = (p * -19f).dp)
                        .size(24.dp),
                )
            }
            Row(
                Modifier.align(AbsoluteAlignment.BottomLeft)
                    .absoluteOffset(x = 17.dp, y = (-26f * p).dp)
                    .width(titleWidth).height(mix(48f, 46f, p).dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        playlist.name,
                        modifier = Modifier.weight(1f, fill = false),
                        color = ink,
                        fontSize = mix(16f, 23f, p).sp,
                        lineHeight = mix(20f, 29f, p).sp,
                        fontWeight = if (expanded) FontWeight(720) else FontWeight(680),
                        letterSpacing = mix(-.22f, -.60f, p).sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (detailMeta > 0f) {
                        Icon(
                            Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = BrowseInk.copy(alpha = .74f * detailMeta),
                            modifier = Modifier.sleeveSlot(detailMeta).size(22.dp),
                        )
                    }
                    if (compactMeta > 0f) {
                        Row(
                            Modifier.sleeveSlot(compactMeta).graphicsLayer { alpha = compactMeta },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Spacer(Modifier.width(1.dp))
                            if (playing) LibraryNowPlaying(ink)
                            PlaylistSourceIcons(providers, ink.copy(alpha = .72f), 14.dp)
                            if (needsRetry) Icon(Icons.Rounded.ErrorOutline, "同步失败", Modifier.size(14.dp), tint = ink)
                        }
                    }
                }
                if (compactMeta > 0f && count != null) {
                    Text(
                        "$count 首",
                        modifier = Modifier.sleeveSlot(compactMeta).absolutePadding(left = 8.dp),
                        color = ink.copy(alpha = .80f * compactMeta),
                        fontSize = 12.sp,
                        maxLines = 1,
                    )
                }
            }
            if (detailMeta > 0f) {
                Row(
                    Modifier.align(AbsoluteAlignment.BottomLeft)
                        .absoluteOffset(x = 17.dp, y = mix(-9f, -14f, detailMeta).dp)
                        .width((cardWidth - 81.dp).coerceAtLeast(0.dp))
                        .height(19.dp)
                        .graphicsLayer { alpha = detailMeta },
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val metadataInk = BrowseInk.copy(alpha = .88f)
                    PlaylistSourceIcons(providers, metadataInk, 16.dp)
                    if (providers.isNotEmpty() && (count != null || needsRetry)) {
                        Spacer(Modifier.width(1.dp).height(11.dp).background(metadataInk.copy(alpha = .36f)))
                    }
                    if (count != null) Text("$count 首歌曲", color = metadataInk, fontSize = 13.sp, maxLines = 1)
                    if (needsRetry) {
                        Icon(Icons.Rounded.ErrorOutline, "同步失败", Modifier.size(14.dp), tint = metadataInk)
                    }
                }
            }
            val controlAlpha = p.segment(.22f, .74f)
            if (controlAlpha > 0f) {
                val playLabel = if (playing) "暂停${playlist.name}" else "播放${playlist.name}"
                Box(
                    Modifier.align(AbsoluteAlignment.BottomRight)
                        .absoluteOffset(x = (-15).dp, y = (-16).dp)
                        .size(44.dp).graphicsLayer { alpha = controlAlpha }
                        .clip(CircleShape).background(Color(0xFFF7F9FB))
                        .semantics { contentDescription = playLabel }
                        .then(if (expanded) Modifier.clickable(role = Role.Button, onClick = onPlay) else Modifier),
                    contentAlignment = Alignment.Center,
                ) {
                    if (playing) PauseGlyph(surface, Modifier.size(22.dp)) else PlayGlyph(surface, Modifier.size(22.dp))
                }
                Box(
                    Modifier.align(AbsoluteAlignment.TopRight)
                        .absoluteOffset(x = (-10).dp, y = 10.dp)
                        .size(44.dp).graphicsLayer { alpha = controlAlpha }.clip(CircleShape)
                        .then(if (expanded) Modifier.clickable(role = Role.Button, onClick = onCollapse) else Modifier),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.size(29.dp).background(Color(0x5E0C1526), CircleShape), contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.KeyboardArrowUp, "收起${playlist.name}", Modifier.size(21.dp), tint = Color.White)
                    }
                }
            }
        }
    }
}

// 整列只测量一次可用宽度。动画帧在这里读取，避免每行单独做约束子组合。
@Composable
private fun SleeveFrame(width: Dp, progress: State<Float>, content: @Composable (Dp, Dp, Float) -> Unit) {
    val openHeight = minOf((width + 22.dp) * .56f, 245.dp) + 87.dp
    val p = progress.value
    content(width * mix(.95f, 1f, p), 48.dp + (openHeight - 48.dp) * p, p)
}

@Composable
internal fun LibraryCoverArt(
    url: String?,
    surface: State<Color>,
    modifier: Modifier = Modifier,
    preview: Painter? = null,
    detailProgress: () -> Float = { 1f },
) {
    val image = libraryCoverState(url, 960)
    val decoded = image as? AsyncImagePainter.State.Success
    val artwork = rememberSleeveArtwork(decoded?.painter ?: preview, preview == null && image.isWaitingForCover())
    Canvas(modifier.fillMaxSize()) {
        val color = surface.value
        drawRect(color)
        drawSleeveCover(artwork, Rect(Offset.Zero, size), color, 1f, detailProgress().coerceIn(0f, 1f))
    }
}

private fun librarySleevePaper(edges: EdgeColors): Color {
    val ambient = appleMusicPureSurfaceColor(edges, SleevePaper)
    val color = lerp(ambient, rgbToColor(edges.left, ambient), .42f)
    if (edges === EmptyCoverColors) return SleevePaper
    return if (color.luminance() < .12f) {
        lerp(color, Color(0xFF657591), .22f)
    } else {
        lerp(color, Color.White, .16f)
    }
}

@Composable
private fun libraryCoverState(url: String?, decodeSize: Int): AsyncImagePainter.State? {
    if (url.isNullOrBlank()) return null
    val context = LocalContext.current
    val request = remember(context, url, decodeSize) { coverImageRequest(context, url, decodeSize) }
    return key(url) { rememberAsyncImagePainter(request, contentScale = ContentScale.Crop).state }
}

private fun AsyncImagePainter.State?.isWaitingForCover(): Boolean =
    this is AsyncImagePainter.State.Loading || this is AsyncImagePainter.State.Empty

private class SleeveArtwork(initial: Painter?) {
    var current by mutableStateOf(initial)
    var previous by mutableStateOf<Painter?>(null)
    val fade = Animatable(1f)
}

@Composable
private fun rememberSleeveArtwork(target: Painter?, waiting: Boolean): SleeveArtwork {
    val artwork = remember { SleeveArtwork(target) }
    LaunchedEffect(target, waiting) {
        if (waiting || target === artwork.current) return@LaunchedEffect
        artwork.fade.snapTo(0f)
        artwork.previous = artwork.current
        artwork.current = target
        artwork.fade.animateTo(1f, tween(240))
        artwork.previous = null
    }
    return artwork
}

private fun DrawScope.drawSleeveCover(artwork: SleeveArtwork, frame: Rect, surface: Color, open: Float, detail: Float) {
    val current = artwork.current
    val previous = artwork.previous
    if (frame.isEmpty || (current == null && previous == null)) return
    clipRect(frame.left, frame.top, frame.right, frame.bottom) {
        val fade = artwork.fade.value
        val yOffset = frame.height * mix(-.07f * open, 0f, detail)
        if (previous != null) drawSleevePainter(previous, frame, yOffset, if (current == null) 1f - fade else 1f)
        if (current != null) drawSleevePainter(current, frame, yOffset, fade)
        if (open > 0f) {
            val shade = Color(0xFF07122B).copy(alpha = mix(.15f, .24f, detail))
            drawRect(
                Brush.verticalGradient(
                    0f to shade,
                    .22f to Color.Transparent,
                    .39f to Color.Transparent,
                    .50f to surface.copy(alpha = .10f),
                    .63f to surface.copy(alpha = .42f),
                    .78f to surface.copy(alpha = .80f),
                    .94f to surface.copy(alpha = .97f),
                    1f to surface,
                    startY = frame.top,
                    endY = frame.bottom,
                ),
                topLeft = frame.topLeft,
                size = frame.size,
                alpha = open,
            )
        }
    }
}

private fun DrawScope.drawSleevePainter(painter: Painter, frame: Rect, offsetY: Float, alpha: Float) {
    val intrinsic = painter.intrinsicSize.takeIf { it.isSpecified && it.width > 0f && it.height > 0f } ?: frame.size
    val scale = maxOf(frame.width / intrinsic.width, (frame.height - 2f * offsetY) / intrinsic.height)
    val painted = Size(intrinsic.width * scale, intrinsic.height * scale)
    translate(frame.center.x - painted.width / 2f, frame.center.y - painted.height / 2f + offsetY) {
        with(painter) { draw(painted, alpha = alpha) }
    }
}

private fun Modifier.sleeveSlot(fraction: Float): Modifier = clipToBounds().layout { measurable, constraints ->
    val item = measurable.measure(constraints.copy(minWidth = 0))
    layout((item.width * fraction).roundToInt(), item.height) { item.place(0, 0) }
}

@Composable
private fun LibraryNowPlaying(color: Color) {
    val phase = if (LocalPlayerMotionEnabled.current) {
        rememberInfiniteTransition(label = "sleeve playing").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1660, easing = LinearEasing)),
            label = "sleeve equalizer",
        )
    } else null
    Canvas(Modifier.size(16.dp, 17.dp)) {
        val width = 2.4.dp.toPx()
        for (bar in 0..3) {
            val value = phase?.value
            val phaseOffset = when (bar) {
                0 -> 0f
                1 -> .45f
                2 -> .25f
                else -> .07f
            }
            val height = if (value == null) {
                when (bar) {
                    0 -> 6f
                    1 -> 14f
                    2 -> 10f
                    else -> 5f
                }
            } else {
                mix(4f, 14f, ((1.0 - cos((value + phaseOffset) * 2 * PI)) * .5).toFloat())
            }.dp.toPx()
            drawRoundRect(color, Offset(bar * 4.4.dp.toPx(), (size.height - height) / 2), Size(width, height), CornerRadius(width / 2))
        }
    }
}

private fun Float.segment(start: Float, end: Float): Float = ((this - start) / (end - start)).coerceIn(0f, 1f)

private fun mix(start: Float, end: Float, progress: Float): Float = start + (end - start) * progress
