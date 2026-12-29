package app.pipo.nativeapp.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage

private const val ChatMediaCoverFraction = 0.35f
private const val ChatMediaRightSeam = 0.89f
private val ChatMediaTextInset = 10.dp

@Composable
internal fun ChatMediaResultSurface(
    coverUrl: String?,
    modifier: Modifier = Modifier,
    onPlay: (() -> Unit)? = null,
    playActionLabel: String = "播放音频",
    showingStop: Boolean = false,
    onCoverState: ((String) -> Unit)? = null,
    content: @Composable ColumnScope.(foreground: Color, secondary: Color) -> Unit,
) {
    val context = LocalContext.current
    val model = remember(context, coverUrl) { app.pipo.nativeapp.data.coverImageRequest(context, coverUrl, 640) }
    var coverStatus by remember(coverUrl) { mutableStateOf(if (coverUrl.isNullOrBlank()) "missing_uri" else "loading") }
    val latestCoverUrl by rememberUpdatedState(coverUrl)
    val latestCoverState by rememberUpdatedState(onCoverState)
    LaunchedEffect(coverUrl, coverStatus) { latestCoverState?.invoke(coverStatus) }
    val fullEdges = key(coverUrl) { useCoverEdgeColors(coverUrl) }
    var coverSize by remember { mutableStateOf(IntSize.Zero) }
    val missingEdges = remember { EdgeColors(null, null, null) }
    val edges = remember(fullEdges, coverSize, coverStatus) {
        if (coverStatus == "loaded" && coverSize.height > 0) {
            fullEdges.forCoverCrop(
                aspectRatio = coverSize.width.toFloat() / coverSize.height,
                rightSeam = ChatMediaRightSeam,
            )
        } else {
            missingEdges
        }
    }
    val surfaceColor = remember(edges) { appleMusicLandscapeSurfaceColor(edges) }
    val coverEdge = rgbToColor(edges.right, fallback = surfaceColor)
    val surface = animateColorAsState(
        targetValue = surfaceColor,
        animationSpec = tween(PipoMotion.CoverFadeMs, easing = PipoMotion.FlipEase),
        label = "chatMediaSurface",
    )
    val upper = animateColorAsState(
        targetValue = rgbToColor(edges.rightUpper, fallback = coverEdge),
        animationSpec = tween(PipoMotion.CoverFadeMs, easing = PipoMotion.FlipEase),
        label = "chatMediaUpper",
    )
    val middle = animateColorAsState(
        targetValue = rgbToColor(edges.rightMiddle, fallback = coverEdge),
        animationSpec = tween(PipoMotion.CoverFadeMs, easing = PipoMotion.FlipEase),
        label = "chatMediaMiddle",
    )
    val lower = animateColorAsState(
        targetValue = rgbToColor(edges.rightLower, fallback = coverEdge),
        animationSpec = tween(PipoMotion.CoverFadeMs, easing = PipoMotion.FlipEase),
        label = "chatMediaLower",
    )
    val tone by remember(surface) { derivedStateOf { toneForColor(surface.value) } }
    val foreground = pickFg(tone)
    val secondary = pickFgDim(tone)
    val textInsetPx = with(LocalDensity.current) { ChatMediaTextInset.toPx() }
    val coverWidth: (Size) -> Float = { size ->
        coverSize.width.takeIf { it > 0 }?.toFloat() ?: size.width * ChatMediaCoverFraction
    }

    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .coverBlendBackground(
                horizontal = true,
                coverExtent = coverWidth,
                nearStart = { upper.value },
                nearMiddle = { middle.value },
                nearEnd = { lower.value },
                surface = { surface.value },
                seamPosition = ChatMediaRightSeam,
                surfaceEnd = { coverWidth(it) + textInsetPx },
            )
            .heightIn(min = 120.dp).height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.Absolute.Left,
    ) {
        Box(
            Modifier.weight(ChatMediaCoverFraction).fillMaxHeight().onSizeChanged { coverSize = it },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.matchParentSize()
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        drawContent()
                        drawRect(
                            brush = Brush.horizontalGradient(
                                colorStops = arrayOf(
                                    0.0f to Color.Black,
                                    0.68f to Color.Black,
                                    0.82f to Color.Black.copy(alpha = 0.88f),
                                    0.94f to Color.Black.copy(alpha = 0.28f),
                                    1.0f to Color.Transparent,
                                ),
                            ),
                            blendMode = BlendMode.DstIn,
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (!coverUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = model,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                        onSuccess = { if (it.result.request.data == latestCoverUrl) coverStatus = "loaded" },
                        onError = { if (it.result.request.data == latestCoverUrl) coverStatus = "load_failed" },
                    )
                } else {
                    Icon(
                        Icons.Rounded.MusicNote,
                        contentDescription = null,
                        modifier = Modifier.size(36.dp),
                        tint = foreground,
                    )
                }
            }
            if (onPlay != null) {
                IconButton(
                    onClick = onPlay,
                    modifier = Modifier.size(48.dp).background(Color.Black.copy(alpha = 0.58f), CircleShape),
                ) {
                    Icon(
                        if (showingStop) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                        contentDescription = playActionLabel,
                        modifier = Modifier.size(28.dp),
                        tint = Color.White,
                    )
                }
            }
        }
        Column(
            Modifier.weight(1f - ChatMediaCoverFraction).fillMaxHeight()
                .padding(start = ChatMediaTextInset, top = 14.dp, end = 16.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
        ) {
            content(foreground, secondary)
        }
    }
}
