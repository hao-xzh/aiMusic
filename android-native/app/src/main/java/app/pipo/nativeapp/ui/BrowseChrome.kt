package app.pipo.nativeapp.ui

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import app.pipo.nativeapp.data.LyricTiming
import app.pipo.nativeapp.data.PipoLyricLine
import app.pipo.nativeapp.data.PipoLyricRole
import app.pipo.nativeapp.playback.PlayerViewModel

internal val LocalBrowseBottomInset = staticCompositionLocalOf { 0.dp }
internal val LocalBrowseTabSurface = staticCompositionLocalOf<MutableState<Color>?> { null }

private val LocalMiniPlayerInk = staticCompositionLocalOf { Color(0xFFF3F5F7) }

internal enum class BrowseTab(val label: String) { Home("首页"), Library("资料库") }

/** Browsing has its own bottom inset; the full player keeps its existing layout. */
@Composable
internal fun BrowseChrome(
    selected: BrowseTab,
    surface: Color,
    backdrop: GraphicsLayer?,
    onLightNavigationChanged: (Boolean) -> Unit,
    player: PlayerViewModel,
    onSelect: (BrowseTab) -> Unit,
    onPlayer: () -> Unit,
    onQueue: () -> Unit,
    onMiniBounds: (Rect) -> Unit = {},
    showMiniPlayer: Boolean = true,
) {
    val background by animateColorAsState(
        surface, tween(BrowseTabMotionMs, easing = PageEase), label = "browseBarSurface",
    )
    val tone = toneForColor(background)
    val ink = pickFg(tone)
    // 中等亮度的封面上少降低一些透明度，保留未选中标签的辨识度。
    val luminance = background.luminance() + 0.05f
    val contrast = if (tone == Tone.Dark) luminance / 0.05f else 1.05f / luminance
    val inactiveAlpha = 0.64f + 0.16f * ((7f - contrast) / 2.5f).coerceIn(0f, 1f)
    SideEffect { onLightNavigationChanged(tone == Tone.Dark) }
    val wall = LocalHomeWall.current
    val overWall = wall != null
    Column(Modifier.fillMaxWidth().homeIntro(wall?.state?.entry, 530)
        .background(if (overWall) Color.Transparent else background)) {
        if (showMiniPlayer) BrowseMiniPlayerDock(player, onPlayer, onQueue, onMiniBounds)
        Box(Modifier.fillMaxWidth()) {
            if (backdrop != null) {
                // 列表在栏顶截止。镜像延伸紧邻的底部区域并模糊，文字、按钮和迷你播放器不参与模糊。
                Box(Modifier.matchParentSize().clipToBounds().blur(PipoDimens.GlassBlurDp).drawBehind {
                    scale(1f, -1f, pivot = Offset.Zero) {
                        translate(top = -backdrop.size.height.toFloat()) { drawLayer(backdrop) }
                    }
                })
            }
            val glass = if (overWall) {
                Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .22f)))
            } else {
                Brush.verticalGradient(listOf(background.copy(alpha = .86f), background.copy(alpha = .96f), background))
            }
            Row(Modifier.fillMaxWidth().background(glass).navigationBarsPadding(), horizontalArrangement = Arrangement.SpaceEvenly) {
                BrowseTab.entries.forEach { tab ->
                    val active = selected == tab
                    val emphasis by animateFloatAsState(
                        targetValue = if (active) 1f else 0f,
                        animationSpec = tween(220),
                        label = "browseTabEmphasis",
                    )
                    val tint = ink.copy(alpha = inactiveAlpha + (1f - inactiveAlpha) * emphasis)
                    val press = remember { MutableInteractionSource() }
                    Column(
                        Modifier.weight(1f)
                            .semantics { this.selected = active }
                            .clickable(interactionSource = press, indication = LocalIndication.current) { onSelect(tab) }
                            .pipoPressMotion(press)
                            .padding(top = 10.dp, bottom = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(
                            when (tab) {
                                BrowseTab.Home -> Icons.Rounded.Home
                                BrowseTab.Library -> Icons.Rounded.LibraryMusic
                            },
                            tab.label, tint = tint, modifier = Modifier.size(26.dp),
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(tab.label, color = tint, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
internal fun BrowseMiniPlayerDock(
    player: PlayerViewModel,
    onPlayer: () -> Unit,
    onQueue: () -> Unit,
    onMiniBounds: (Rect) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (player.displayedState.currentTrackId == null) return
    val scene = LocalHomeWall.current
    val wall = scene?.state
    DisposableEffect(wall) {
        onDispose { wall?.miniBounds = Rect.Zero }
    }
    MiniPlayerSurface(
        artworkUrl = player.displayedState.artworkUrl,
        modifier = modifier.padding(horizontal = 16.dp, vertical = 6.dp)
            .onGloballyPositioned {
                val bounds = it.boundsInRoot()
                wall?.miniBounds = bounds
                onMiniBounds(bounds)
            }
            .homeIntro(wall?.entry, 520)
            .clickable(onClick = onPlayer),
    ) { BrowseMiniPlayerContents(player, onQueue) }
}

@Composable
internal fun MiniPlayerSurface(
    artworkUrl: String?,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val fullEdges = useCoverEdgeColors(artworkUrl)
    val edges = remember(fullEdges) { fullEdges.forCoverCrop(aspectRatio = 1f) }
    val surface = remember(edges) { appleMusicPureSurfaceColor(edges, fallback = Color(0xFF10151B)) }
    val accent = remember(edges) { rgbToColor(edges.accent, fallback = Color.Transparent) }
    val animatedSurface by animateColorAsState(surface, tween(PipoMotion.CoverFadeMs), label = "miniSurface")
    val animatedAccent by animateColorAsState(accent, tween(PipoMotion.CoverFadeMs), label = "miniAccent")
    val ink = remember(animatedAccent, animatedSurface) {
        val luminance = animatedSurface.luminance()
        val contrastInk = pickFg(toneForColor(animatedSurface))
        val initial = lerp(contrastInk, animatedAccent.copy(alpha = 1f), animatedAccent.alpha)
        generateSequence(initial) { lerp(it, contrastInk, 0.18f) }.take(16).firstOrNull {
            val candidate = it.luminance()
            (maxOf(candidate, luminance) + 0.05f) / (minOf(candidate, luminance) + 0.05f) >= 4.5f
        } ?: contrastInk
    }
    val shape = RoundedCornerShape(PipoDimens.SurfaceCornerDp)
    val wallState = LocalHomeWall.current?.state
    val fill = if (wallState != null) animatedSurface.copy(alpha = .82f) else animatedSurface
    val source = remember(wallState) { wallState?.let { QueueCoverSource() } }
    SideEffect { source?.background = { animatedSurface } }
    CompositionLocalProvider(LocalMiniPlayerInk provides ink, LocalQueueCoverSource provides source) {
        Box(modifier.fillMaxWidth().clip(shape).background(fill).border(0.5.dp, ink.copy(alpha = 0.30f), shape)) {
            content()
        }
    }
}

@Composable
internal fun BrowseMiniPlayerContents(player: PlayerViewModel, onQueue: () -> Unit) {
    val state = player.displayedState
    val ink = LocalMiniPlayerInk.current
    val wall = LocalHomeWall.current?.state
    val source = LocalQueueCoverSource.current
    val landing = LocalQueueCoverLanding.current
    val departure = if (wall != null && source != null) {
        DisposableEffect(wall, source) {
            onDispose { if (wall.miniAnchor?.owner === source) wall.miniAnchor = null }
        }
        Modifier.onGloballyPositioned {
            wall.miniAnchor = QueueCoverDepartureAnchor(source, it, source)
        }.graphicsLayer { alpha = if (landing.departingCoverOwner === source) 0f else 1f }
    } else Modifier
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            MiniPlayerCoverImage(
                url = state.artworkUrl,
                mediaId = state.currentTrackId,
                modifier = Modifier.size(40.dp).then(departure).clip(RoundedCornerShape(PipoDimens.ThumbnailCornerDp)),
            )
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(state.title, color = ink, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                MiniPlayerSubtitle(player, state.currentTrackId, state.lyrics, state.artist, ink)
            }
            val playbackPress = remember { MutableInteractionSource() }
            IconButton(
                onClick = player::toggle,
                modifier = Modifier.semantics { contentDescription = if (state.isPlaying) "暂停" else "播放" },
                interactionSource = playbackPress,
            ) {
                val glyph = Modifier.size(26.dp).pipoPressMotion(playbackPress)
                if (state.isPlaying) PauseGlyph(ink, glyph) else PlayGlyph(ink, glyph)
            }
            val queuePress = remember { MutableInteractionSource() }
            IconButton(onClick = onQueue, modifier = Modifier.semantics { contentDescription = "播放队列" }, interactionSource = queuePress) {
                ListIcon(ink, Modifier.size(26.dp).pipoPressMotion(queuePress))
            }
        }
        // 进度只由绘制和无障碍节点读取，不让整条 mini player 随进度重新组合、测量。
        val progress = {
            if (state.durationMs > 0) (player.displayedPositionMs.toFloat() / state.durationMs).coerceIn(0f, 1f) else 0f
        }
        Box(
            Modifier.padding(start = 12.dp, end = 12.dp, bottom = 7.dp)
                .fillMaxWidth().height(2.dp)
                .clip(RoundedCornerShape(1.dp))
                .background(ink.copy(alpha = 0.16f))
                .drawBehind {
                    val filledWidth = size.width * progress()
                    drawRoundRect(
                        color = ink,
                        topLeft = Offset(if (layoutDirection == LayoutDirection.Rtl) size.width - filledWidth else 0f, 0f),
                        size = Size(filledWidth, size.height),
                        cornerRadius = CornerRadius(1.dp.toPx()),
                    )
                }
                .semantics(mergeDescendants = true) {
                    progressBarRangeInfo = ProgressBarRangeInfo(progress(), 0f..1f)
                },
        )
    }
}

@Composable
private fun MiniPlayerSubtitle(
    player: PlayerViewModel,
    mediaId: String?,
    lyrics: List<PipoLyricLine>,
    artist: String,
    ink: Color,
) {
    val lines = remember(lyrics) { lyrics.filter { it.role == PipoLyricRole.Primary && it.text.isNotBlank() } }
    val starts = remember(lines) { LongArray(lines.size) { LyricTiming.audioStartMs(lines[it]) } }
    val ends = remember(lines) {
        LongArray(lines.size) { index ->
            val line = lines[index]
            line.chars.maxOfOrNull { it.startMs + it.durationMs.coerceAtLeast(1L) }
                ?: (line.startMs + line.durationMs)
        }
    }
    val subtitle by remember(player, mediaId, lines, artist) {
        derivedStateOf(structuralEqualityPolicy()) {
            if (lines.isEmpty()) return@derivedStateOf artist
            val positionMs = player.displayedPositionMs
            val index = lines.indices.lastOrNull { positionMs >= starts[it] && positionMs < ends[it] }
            index?.let { lines[it].text } ?: artist
        }
    }
    Text(subtitle, color = ink, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
}
