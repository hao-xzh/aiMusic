package app.pipo.nativeapp.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

@Composable
internal fun PlaylistHeading(
    name: String,
    providers: List<String>,
    count: String,
    enabled: Boolean,
    onPlay: () -> Unit,
    modifier: Modifier = Modifier,
    cloud: Boolean = false,
    titleMotion: Modifier = Modifier,
    infoMotion: Modifier = Modifier,
    playMotion: Modifier = Modifier,
    playTint: State<Color>? = null,
) {
    val colors = LocalBrowseCoverColors.current
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(name, modifier = titleMotion, color = colors.titleInk, fontSize = 34.sp, fontWeight = FontWeight.SemiBold,
                lineHeight = 42.sp, letterSpacing = (-.9).sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(9.dp))
            Row(infoMotion, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                if (cloud) Icon(Icons.Rounded.Cloud, "云盘", Modifier.size(20.dp), tint = colors.muted)
                else PlaylistSourceIcons(providers, colors.muted, 18.dp)
                if (cloud || providers.isNotEmpty()) Spacer(Modifier.width(1.dp).height(13.dp).background(colors.muted.copy(alpha = .36f)))
                Text(count, color = colors.muted, fontSize = 14.sp, lineHeight = 20.sp, maxLines = 1)
            }
        }
        Box(
            playMotion.size(54.dp).clip(CircleShape)
                .background(colors.ink.copy(alpha = if (enabled) 1f else .42f))
                .semantics { contentDescription = "播放歌单" }
                .clickable(enabled = enabled, role = Role.Button, onClick = onPlay),
            contentAlignment = Alignment.Center,
        ) { PlayGlyph(playTint?.value ?: colors.onInk, Modifier.size(26.dp)) }
    }
}

@Composable
internal fun LibraryPlaylistPage(
    coverUrl: String?,
    source: BrowseCoverSource?,
    origin: Rect?,
    motion: BrowseOverlayMotion,
    onLightSurfaceChanged: (Boolean) -> Unit,
    name: String,
    providers: List<String>,
    count: String,
    canPlay: Boolean,
    play: () -> Unit,
    showEmpty: Boolean,
    toolbar: @Composable RowScope.() -> Unit,
    content: LazyListScope.() -> Unit,
) {
    val scroll = rememberLazyListState()
    val density = LocalDensity.current
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val bottomInset = LocalBrowseBottomInset.current
    val sameCover = source?.takeIf { it.url == coverUrl.orEmpty() }
    val edges = useCoverEdgeColors(coverUrl)
    val target = if (edges.coverSample == null) sameCover?.surface ?: BrowseBackground else librarySleeveSurface(edges)
    val sampled = animateColorAsState(target, tween(260), label = "playlistSurface")
    val startColor = sameCover?.surface
    val surface = remember(sampled, startColor, motion) {
        derivedStateOf {
            val end = sampled.value
            if (startColor == null || startColor == end) end
            else androidx.compose.ui.graphics.lerp(startColor, end, motion.progress)
        }
    }
    val tabSurface = LocalBrowseTabSurface.current
    SideEffect {
        onLightSurfaceChanged(false)
        tabSurface?.value = target
    }
    // 列表的文字颜色固定。仅背景、封面与播放图标读取渐变进度。
    val colors = remember {
        BrowseCoverContentColors(ink = Color(0xFFF7F9FB), muted = Color.White.copy(alpha = .84f),
            toolbarInk = Color.White, accent = Color(0xFFA4E8FF))
    }
    CompositionLocalProvider(LocalBrowseCoverColors provides colors) {
        BoxWithConstraints(Modifier.fillMaxSize().drawBehind { drawRect(surface.value) }) {
            val gap = (maxWidth * .59f).coerceIn(156.dp, 246.dp)
            val top = topInset + 44.dp + gap
            val coverHeight = minOf(460.dp, maxWidth * 1.14f)
            var headingHeight by remember { mutableStateOf(71.dp) }
            val heroHeight = maxOf(top + headingHeight + 26.dp, coverHeight)
            val heightPx = with(density) { heroHeight.roundToPx() }
            val topPx = with(density) { top.toPx() }
            val rowPx = with(density) { headingHeight.toPx() }
            val windowWidth = constraints.maxWidth.toFloat()
            fun progress() = if (origin == null) 1f else motion.progress
            fun shift(): Float = if (scroll.firstVisibleItemIndex == 0)
                scroll.firstVisibleItemScrollOffset.coerceAtMost(heightPx).toFloat() else heightPx.toFloat()

            // 封面、标题和按钮使用同一转场进度。只调整封面的测量框，实际位图始终等比裁切。
            LibraryCoverArt(coverUrl, surface,
                modifier = Modifier.layout { measurable, _ ->
                    val p = progress()
                    val rest = 1f - p
                    val w = (windowWidth * p + (origin?.width ?: 0f) * rest).roundToInt().coerceAtLeast(1)
                    val h = (heightPx * p + (origin?.height ?: 0f) * rest).roundToInt().coerceAtLeast(1)
                    val placeable = measurable.measure(Constraints.fixed(w, h))
                    layout(w, h) {
                        placeable.place(((origin?.left ?: 0f) * rest).roundToInt(),
                            ((origin?.top ?: 0f) * rest - shift() * p).roundToInt())
                    }
                },
                preview = sameCover?.painter, detailProgress = ::progress,
            )
            val reveal = Modifier.graphicsLayer {
                val t = ((progress() - .25f) / .75f).coerceIn(0f, 1f)
                alpha = t
                translationY = 32.dp.toPx() * (1f - t)
            }
            LazyColumn(
                Modifier.fillMaxSize().statusBarsPadding().then(reveal),
                state = scroll,
                contentPadding = PaddingValues(start = 22.dp, end = 22.dp, bottom = 22.dp + bottomInset),
            ) {
                item(key = "playlist-header") { Spacer(Modifier.height(top - topInset + headingHeight + 26.dp)) }
                content()
            }
            val offset = Modifier.offset { IntOffset(0, (-shift() * progress()).roundToInt()) }
            Column(Modifier.fillMaxWidth().then(offset).padding(top = topInset)) {
                Row(Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 16.dp).graphicsLayer {
                    alpha = ((progress() - .26f) / .74f).coerceIn(0f, 1f)
                }, horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically, content = toolbar)
                Box(Modifier.fillMaxWidth().height(gap), contentAlignment = Alignment.Center) {
                    if (showEmpty) PipoEmptyArtwork(EmptyArtworkKind.Playlist)
                }
                val titleMotion = Modifier.graphicsLayer {
                    val rest = 1f - progress()
                    if (origin != null) {
                        transformOrigin = TransformOrigin(0f, 0f)
                        scaleX = 1f - (1f - 23f / 34f) * rest
                        scaleY = scaleX
                        translationX = (origin.left - 5.dp.toPx()) * rest
                        translationY = (origin.bottom - 63.dp.toPx() - topPx) * rest
                    }
                }
                val infoMotion = Modifier.graphicsLayer {
                    val rest = 1f - progress()
                    if (origin != null) {
                        transformOrigin = TransformOrigin(0f, .5f)
                        scaleX = 1f - .075f * rest
                        scaleY = scaleX
                        translationX = (origin.left - 5.dp.toPx()) * rest
                        translationY = (origin.bottom - 23.5.dp.toPx() - topPx - rowPx + size.height / 2f) * rest
                    }
                }
                val playMotion = Modifier.graphicsLayer {
                    val rest = 1f - progress()
                    if (origin != null) {
                        scaleX = 1f - 10f / 54f * rest
                        scaleY = scaleX
                        translationX = (origin.right - windowWidth + 12.dp.toPx()) * rest
                        translationY = (origin.bottom - 38.dp.toPx() - topPx - rowPx / 2f) * rest
                    }
                }
                PlaylistHeading(name, providers, count, canPlay, play,
                    modifier = Modifier.padding(horizontal = 22.dp).onSizeChanged {
                        headingHeight = with(density) { it.height.toDp() }
                    },
                    titleMotion = titleMotion, infoMotion = infoMotion, playMotion = playMotion, playTint = surface)
            }
        }
    }
}
