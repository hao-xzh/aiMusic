package app.pipo.nativeapp.ui

import android.os.SystemClock
import android.view.ViewConfiguration
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import app.pipo.nativeapp.data.NativeTrack

@Composable
internal fun HomeWallControls(
    wall: HomeWall, model: BrowseViewModel, isPlaying: Boolean, signedIn: Boolean,
    onAccount: () -> Unit, onSearch: () -> Unit, onLogin: () -> Unit,
    onPlay: (List<NativeTrack>) -> Unit, onTilePlay: (List<NativeTrack>, HomeWallTile) -> Unit,
    onMore: (NativeTrack) -> Unit, onLightSurfaceChanged: (Boolean) -> Unit,
) {
    val tabSurface = LocalBrowseTabSurface.current
    val resumed = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
    val visible = resumed && LocalCoverTransitionVisible.current
    val entry = wall.state.entry
    val busy = wall.entry != null || wall.playerMotion.returning ||
        wall.dragging || wall.state.pressed || wall.state.raised != null ||
        wall.state.pending != null || wall.state.flight != null
    val refreshing = model.homeLoading || model.homeAppending
    val hasTracks = wall.tracks.isNotEmpty()
    BackHandler(enabled = visible && (wall.state.raised != null || wall.state.pending != null)) {
        wall.state.clearSelection()
    }
    LaunchedEffect(visible, wall.tracks, refreshing) {
        if (!visible || refreshing) wall.stopGlide()
        if (!visible || refreshing || wall.tracks.none { it.id == wall.state.raised?.tile?.track?.id }) {
            wall.state.raised = null
        }
    }
    DisposableEffect(model) {
        onDispose { model.wallRotation.setAvailability(visible = false, loading = true) }
    }
    LaunchedEffect(model, wall, visible, busy, refreshing) {
        model.wallRotation.setAvailability(visible, refreshing, busy)
    }
    SideEffect {
        tabSurface?.value = wall.tint
        onLightSurfaceChanged(false)
    }
    val density = LocalDensity.current
    val colors = remember(density) {
        BrowseCoverContentColors(ink = Color.White, muted = Color.White.copy(alpha = .84f),
            toolbarButton = Color.Black.copy(alpha = .44f),
            toolbarShadow = Shadow(Color.Black.copy(alpha = .68f), blurRadius = with(density) { 4.dp.toPx() }))
    }
    CompositionLocalProvider(LocalBrowseCoverColors provides colors) {
        Box(Modifier.fillMaxSize()) {
            if (hasTracks) WallGestures(wall, onPlay, onTilePlay)
            Column(Modifier.fillMaxSize().statusBarsPadding()
                .padding(horizontal = 22.dp).padding(bottom = LocalBrowseBottomInset.current + 8.dp)) {
                Column(Modifier.fillMaxWidth().onGloballyPositioned { wall.state.headerBounds = it.boundsInRoot() }) {
                    Box(Modifier.homeIntro(entry, 400, -6)) { BrowseBrand(onAccount, onSearch, isPlaying) }
                    Spacer(Modifier.height(6.dp))
                    val preview = wall.preview?.track
                    val heading = LocalTextStyle.current.copy(lineBreak = LineBreak.Heading, shadow = colors.toolbarShadow)
                    if (preview != null) {
                        Text(preview.title, fontSize = 20.sp, lineHeight = 26.sp, style = heading,
                            fontWeight = FontWeight.SemiBold, color = colors.ink, maxLines = 2,
                            overflow = TextOverflow.Ellipsis)
                        Text(preview.artist, fontSize = 14.sp, color = colors.muted, style = heading,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    } else {
                        val caption = when {
                            hasTracks -> model.homeCaption.ifBlank { "根据你的口味挑选" }
                            refreshing -> "正在探索你会喜欢的歌…"
                            else -> "暂无推荐"
                        }
                        val compact = caption.length > 24
                        Text(caption, modifier = Modifier.homeIntro(entry, 460, 8),
                            color = colors.ink, fontSize = if (compact) 19.sp else 22.sp,
                            lineHeight = if (compact) 25.sp else 29.sp, fontWeight = FontWeight.SemiBold,
                            style = heading)
                    }
                }
                Spacer(Modifier.weight(1f))
                Column(Modifier.fillMaxWidth().onGloballyPositioned { wall.state.actionBounds = it.boundsInRoot() }
                    .homeIntro(entry, 490, 8)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        if (refreshing) {
                            CircularProgressIndicator(Modifier.size(14.dp), color = colors.muted, strokeWidth = 1.5.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("探索中…", color = colors.muted, fontSize = 14.sp)
                        } else if (model.homeError == null) {
                            TextButton(onClick = model::refreshHome, contentPadding = PaddingValues(0.dp)) {
                                Icon(Icons.Rounded.Refresh, null, Modifier.size(17.dp), tint = colors.muted)
                                Spacer(Modifier.width(5.dp))
                                Text(if (hasTracks) "换一批" else "获取推荐", color = colors.ink, fontSize = 14.sp,
                                    style = LocalTextStyle.current.copy(shadow = colors.toolbarShadow))
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        wall.selected?.track?.let { track ->
                            IconButton(onClick = { onMore(track) }) {
                                Icon(Icons.Rounded.MoreHoriz, "${track.title}的歌曲操作", tint = colors.ink)
                            }
                        }
                        FilledIconButton(
                            onClick = { onPlay(wall.tracks) }, enabled = hasTracks, modifier = Modifier.size(52.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = Color.White, contentColor = Color.Black),
                        ) { Icon(Icons.Rounded.PlayArrow, "播放本批推荐", Modifier.size(32.dp)) }
                    }
                    if (!model.homeLoading) model.homeError?.let { BrowseNotice(it, "重试", model::refreshHome) }
                    if (!hasTracks && !refreshing && model.homeError == null && model.homeMessage.isNotBlank()) {
                        BrowseNotice(model.homeMessage)
                    }
                    model.dismissedTrack?.let { BrowseNotice("已将《${it.title}》标记为不感兴趣", "撤销", model::undoDismissal) }
                    if (!signedIn) BrowseNotice("登录音乐账号后，推荐会参考你的歌单和喜欢的歌曲", "登录", onLogin)
                }
            }
        }
    }
}

@Composable
private fun WallGestures(
    wall: HomeWall, onPlay: (List<NativeTrack>) -> Unit, onTilePlay: (List<NativeTrack>, HomeWallTile) -> Unit,
) {
    val state = wall.state
    val playTile by rememberUpdatedState(onTilePlay)
    val origin = remember { mutableStateOf(Offset.Zero) }
    val liftPx = with(LocalDensity.current) { 10.dp.toPx() }
    val context = LocalContext.current
    val maxFlingSpeed = remember(context) { ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat() }
    val raised = state.raised
    LaunchedEffect(raised, liftPx) { raised?.lift?.animateTo(liftPx, tween(165)) }
    LaunchedEffect(raised, context) {
        // Warm the same 960px Coil entry and palette the player will use, off the tap path.
        val url = raised?.tile?.track?.artworkUrl?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        loadCoverEdgeColors(context, url)
    }
    fun queue(index: Int) = wall.tracks.drop(index) + wall.tracks.take(index)
    DisposableEffect(state) {
        onDispose {
            state.pressed = false
            if (state.pending != null) state.clearSelection()
            state.raised = null
        }
    }
    Column(Modifier.fillMaxSize()
        .onGloballyPositioned { origin.value = it.positionInRoot() }
        .pointerInput(wall, maxFlingSpeed) {
            val velocity = VelocityTracker()
            var lastTime = 0L
            var lastPoint = Offset.Zero
            var firstSample = Offset.Zero
            try {
                detectDragGestures(
                    onDragStart = {
                        if (state.pending == null && state.flight == null) {
                            wall.dragging = true
                            state.raised = null
                            wall.selected = null
                            velocity.resetTracking()
                            lastTime = 0L
                        }
                    },
                    onDragEnd = {
                        if (wall.dragging && lastTime > 0L && SystemClock.uptimeMillis() - lastTime < 90L) {
                            val tracked = velocity.calculateVelocity()
                            val speed = if (firstSample != Offset.Zero) firstSample else Offset(tracked.x, tracked.y)
                            val length = speed.getDistance()
                            if (length.isFinite() && length > 0f) {
                                wall.release(lastPoint, speed * minOf(1f, maxFlingSpeed / length))
                            }
                        }
                        wall.dragging = false
                    },
                    onDragCancel = { wall.dragging = false },
                ) { change, amount ->
                    if (wall.dragging) {
                        change.consume()
                        lastPoint = change.position + origin.value
                        if (lastTime == 0L) {
                            velocity.addPosition(change.previousUptimeMillis, change.previousPosition + origin.value)
                            // A very quick flick sometimes has only one move after touch slop.
                            val millis = change.uptimeMillis - change.previousUptimeMillis
                            firstSample = if (millis in 1L..50L) {
                                (change.position - change.previousPosition) * (1000f / millis)
                            } else Offset.Zero
                        } else firstSample = Offset.Zero
                        lastTime = change.uptimeMillis
                        velocity.addPosition(lastTime, lastPoint)
                        wall.displacement?.invoke(lastPoint - amount, lastPoint)?.let(wall::advance)
                    }
                }
            } finally {
                wall.dragging = false
            }
        }
        .pointerInput(wall) {
            var tile: HomeWallTile? = null
            detectTapGestures(
                onPress = { point ->
                    wall.stopGlide()
                    val source = point + origin.value
                    if (state.entry != null) wall.takeOver?.invoke(source)
                    tile = if (state.pending == null && state.flight == null && !state.headerBounds.contains(source) &&
                        !state.actionBounds.contains(source)) wall.hit?.invoke(source) else null
                    state.pressed = true
                    try {
                        tryAwaitRelease()
                    } finally {
                        state.pressed = false
                        wall.preview = null
                    }
                },
                onLongPress = {
                    wall.preview = tile
                    wall.selected = tile
                },
                onTap = {
                    val pressed = tile ?: run { state.raised = null; return@detectTapGestures }
                    val index = wall.tracks.indexOfFirst { it.id == pressed.track.id }
                    if (index >= 0 && state.pending == null && state.flight == null) {
                        wall.selected = null
                        val lifted = state.raised
                        if (lifted != null && lifted.tile.sameCell(pressed)) {
                            playTile(queue(index), pressed.raisedBy(lifted.lift.value))
                        } else {
                            state.raised = RaisedSleeve(pressed)
                        }
                    }
                },
            )
        }) {
        // Compose's Android accessibility delegate has a per-node limit of 32 custom actions.
        // Keep every track addressable when the continuous queue grows beyond the first batch.
        val groups = remember(wall.tracks) { wall.tracks.withIndex().toList().chunked(24) }
        groups.forEachIndexed { group, items ->
            Spacer(Modifier.fillMaxWidth().weight(1f).semantics {
                contentDescription = if (groups.size == 1) "推荐唱片墙" else "推荐唱片墙 第${group + 1}组"
                customActions = items.map { (index, track) ->
                    CustomAccessibilityAction("播放${track.title}，${track.artist}") { onPlay(queue(index)); true }
                }
            })
        }
    }
}
