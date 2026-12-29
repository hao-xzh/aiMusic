package app.pipo.nativeapp.ui

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pipo.nativeapp.apple.MixedPlayback
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.playback.PlaybackQueueMode
import app.pipo.nativeapp.playback.PlayerViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlin.math.abs
import kotlin.math.expm1
import kotlin.math.ln
import kotlin.math.roundToInt

private val ShelfSettleEase = CubicBezierEasing(0.18f, 0.82f, 0.22f, 1f)
private val ShelfCenterEase = CubicBezierEasing(0.42f, 0f, 0.58f, 1f)
private val ShelfFlightEase = Easing { queueCoverPlaybackProgress(it) }
private val LandscapeShelfFade = tween<Float>(520, easing = ShelfFlightEase)
private val QueueSheetEnter = spring<Float>(dampingRatio = 1f, stiffness = 520f, visibilityThreshold = 0.004f)
private val QueueSheetExit = tween<Float>(350, easing = FastOutLinearInEasing)
private const val ShelfSelectionMs = 480
private const val ShelfEdgeResistance = 0.22f
private const val ShelfOpenDragWeight = 0.18f

/** Shelf and flying cover share the player's window: no popup/window coordinate discontinuity. */
@Composable
internal fun BrowseQueueSheet(
    player: PlayerViewModel,
    openedFromPlayer: Boolean,
    homeDeparture: QueueCoverDeparture?,
    onVisibleBackgroundChange: (Float) -> Unit,
    onPrepareLanding: () -> Unit,
    onCollapseAfterSelection: () -> Unit,
    onDismiss: () -> Unit,
) {
    val configuration = LocalConfiguration.current
    val landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
        configuration.screenWidthDp > configuration.screenHeightDp
    val landingState = LocalQueueCoverLanding.current
    val scope = rememberCoroutineScope()
    val reveal = remember { Animatable(0f) }
    val flightProgress = remember { Animatable(0f) }
    val placeholderOpacity = remember { Animatable(1f) }
    val returnBackdropCovered by remember { derivedStateOf { flightProgress.value >= 1f } }
    val capture = remember { RecordShelfCapture() }
    val startedOnPlayer = remember { openedFromPlayer }
    val returnFromPlayer = remember { startedOnPlayer && landscape }
    val entryIndex = remember { player.displayedState.currentIndex }
    val entryTrack = remember { player.displayedState.queue.getOrNull(entryIndex) }
    val entryPlaybackId = remember { player.displayedState.currentTrackId }
    val returnFromHome = !startedOnPlayer && !landscape && homeDeparture != null &&
        entryPlaybackId != null && entryTrack?.id == entryPlaybackId
    var opening by remember { mutableStateOf(true) }
    var listVisible by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    var cancellingLandscapeFlight by remember { mutableStateOf(false) }
    var flight by remember { mutableStateOf<QueueCoverFlight?>(null) }
    var returnFlight by remember { mutableStateOf<QueueCoverReturnFlight?>(null) }
    var returnAttempted by remember { mutableStateOf(false) }
    var actionJob by remember { mutableStateOf<Job?>(null) }
    var playbackSubmitted by remember { mutableStateOf(false) }
    var rootOrigin by remember { mutableStateOf(Offset.Zero) }
    var returnViewport by remember { mutableStateOf(IntSize.Zero) }
    val canReturnCover = opening && ((returnFromPlayer && landscape) || returnFromHome) && entryTrack != null &&
        player.displayedState.currentIndex == entryIndex && player.displayedState.currentTrackId == entryPlaybackId &&
        player.displayedState.queue.getOrNull(entryIndex)?.id == entryTrack.id
    LaunchedEffect(closing, canReturnCover, configuration.screenWidthDp, configuration.screenHeightDp, returnViewport) {
        if (closing || !opening || (canReturnCover && returnViewport == IntSize.Zero)) return@LaunchedEffect
        try {
            if (canReturnCover && !returnAttempted) {
                // Give the footer's measured height time to settle the transparent stage.
                repeat(2) { withFrameNanos { } }
                // Only layout is needed. A slow or uncached artwork request never gates this flight.
                val returning = withTimeoutOrNull(500L) {
                    snapshotFlow {
                        val stage = capture.coordinates?.takeIf { it.isAttached } ?: return@snapshotFlow null
                        val source = (if (returnFromHome) homeDeparture else landingState.captureDeparture())
                            ?: return@snapshotFlow null
                        val case = capture.expandedSnapshot?.invoke(entryIndex)?.case ?: return@snapshotFlow null
                        case.fallbackTint = source.background.toArgb()
                        QueueCoverReturnFlight(source, stage.localToWindow(Offset.Zero), case)
                    }.first { it != null }
                }
                if (returning != null) {
                    flightProgress.snapTo(0f)
                    returnAttempted = true
                    returnFlight = returning
                    landingState.departingCoverOwner = returning.source.owner
                    coroutineScope {
                        if (returnFromHome) {
                            launch { reveal.animateTo(1f, tween(QueueCoverFlightDurationMs, easing = ShelfFlightEase)) }
                        }
                        flightProgress.animateTo(1f, tween(QueueCoverFlightDurationMs, easing = LinearEasing))
                    }
                }
            }
            if (reveal.value < 1f) {
                reveal.animateTo(1f, if (returnFromPlayer && landscape) LandscapeShelfFade else QueueSheetEnter)
            }
            opening = false
        } finally {
            returnFlight = null
            landingState.departingCoverOwner = null
        }
    }
    DisposableEffect(landingState) {
        onDispose {
            landingState.shelfReveal = null
            landingState.hidden = false
            landingState.departingCoverOwner = null
            landingState.seed = null
            landingState.preview = null
        }
    }
    fun dismiss() {
        if (closing) return
        val restoreReturnBackdrop = landscape && opening && returnAttempted
        cancellingLandscapeFlight = landscape && flight != null
        val dismissingCoverTransition = landscape && ((returnFromPlayer && opening) || cancellingLandscapeFlight)
        closing = true
        actionJob?.cancel()
        landingState.shelfReveal = null
        landingState.hidden = false
        landingState.departingCoverOwner = null
        landingState.seed = null
        landingState.preview = null
        flight = null
        returnFlight = null
        scope.launch {
            coroutineScope {
                if (restoreReturnBackdrop) {
                    launch { flightProgress.animateTo(0f, tween(300, easing = ShelfSettleEase)) }
                } else if (cancellingLandscapeFlight) {
                    launch { flightProgress.animateTo(1f, tween(300, easing = ShelfSettleEase)) }
                }
                reveal.animateTo(0f, if (dismissingCoverTransition) tween(300, easing = ShelfSettleEase) else QueueSheetExit)
            }
            onDismiss()
        }
    }
    BackHandler {
        // The rack is already offscreen during the playback acknowledgement. One Back
        // should collapse the player, without cancelling the selected track or replaying exit.
        if (playbackSubmitted && !startedOnPlayer && !landscape) {
            landingState.commitPreview(player.displayedState.currentTrackId)
            landingState.hidden = false
            onCollapseAfterSelection()
        } else dismiss()
    }
    LaunchedEffect(landscape, configuration.screenWidthDp, configuration.screenHeightDp) { if (busy) dismiss() }
    fun land(track: NativeTrack, snapshot: RecordShelfCoverSnapshot?, origin: Offset, albumIndex: Int,
        portraitTarget: QueueCoverLanding?) {
        if (closing) return
        val slot = MixedPlayback.timeline?.takeIf { it.tracks === player.displayedState.queue }
            ?.shelfKeys?.getOrNull(albumIndex)
        actionJob = scope.launch {
            try {
                fun measuredLanding() = landingState.landing?.takeIf { it.rect.width > 1f && it.rect.height > 1f }
                if (!startedOnPlayer && landscape) onPrepareLanding()
                val target = portraitTarget ?: measuredLanding() ?: if (snapshot != null && !startedOnPlayer) {
                    withTimeoutOrNull(500L) { snapshotFlow { measuredLanding() }.first { it != null } }
                } else null
                if (snapshot != null && target != null) {
                    val bitmap = snapshot.artwork
                    val artworkUrl = track.artworkUrl
                    val colors = snapshot.artworkColors
                    val palette = if (colors != null && !artworkUrl.isNullOrBlank()) {
                        val previousUrl = player.displayedState.artworkUrl.takeIf { player.displayedState.currentTrackId != track.id }
                        QueueCoverPalette(track.id, artworkUrl, colors, previousUrl)
                    } else null
                    flightProgress.snapTo(0f)
                    if (bitmap == null) placeholderOpacity.snapTo(1f)
                    flight = QueueCoverFlight(snapshot, origin, target, albumIndex)
                    landingState.hidden = true
                    if (bitmap != null && palette != null) {
                        landingState.seed = QueueCoverSeed(palette.artworkUrl, bitmap)
                        landingState.preview = QueueCoverPreview(palette, track) { queueCoverPlaybackProgress(flightProgress.value) }
                    }
                    if (portraitTarget != null) {
                        landingState.shelfReveal = { queueCoverPlaybackProgress(flightProgress.value) }
                        onPrepareLanding()
                    }
                    coroutineScope {
                        if (landscape) {
                            // Reverse the return sequence: clear the rack first, then fly into the player.
                            reveal.animateTo(0f, LandscapeShelfFade)
                        } else {
                            launch { reveal.animateTo(0f, tween(QueueCoverFlightDurationMs, easing = ShelfFlightEase)) }
                        }
                        flightProgress.animateTo(1f, tween(QueueCoverFlightDurationMs, easing = LinearEasing))
                    }
                    // The portrait player already has the rack bitmap and palette. Hand it
                    // the visible pixels now, independently of the transport acknowledgement.
                    if (portraitTarget != null && landingState.preview != null && landingState.seed != null) {
                        landingState.hidden = false
                        flight = null
                    }
                } else {
                    // A detached or unmeasured viewport can still close before requesting playback.
                    if (portraitTarget != null) onPrepareLanding()
                    reveal.animateTo(0f, QueueSheetExit)
                }
                val live = player.displayedState
                val liveIndex = if (slot == null) live.queue.indexOfFirst { it.id == track.id }
                    else MixedPlayback.timeline?.takeIf { it.tracks === live.queue }?.shelfKeys?.indexOf(slot) ?: -1
                if (liveIndex >= 0) {
                    // This is the only selection-playback commit; every visual animation has finished.
                    if (live.currentIndex == liveIndex && live.currentTrackId == live.queue[liveIndex].id) {
                        if (!live.isPlaying) player.toggle()
                    } else if (slot != null) MixedPlayback.selectSlot(slot)
                    else player.playCurrentQueueTrack(track.id)
                    playbackSubmitted = true
                    var sawLoading = player.displayedState.isLoading
                    withTimeoutOrNull(10_000L) {
                        snapshotFlow {
                            val shown = player.displayedState
                            val selected = if (slot == null) shown.currentTrackId == track.id
                                else MixedPlayback.timeline?.shelfKeys?.getOrNull(shown.currentIndex) == slot
                            selected to shown.isLoading
                        }.first { (selected, loading) ->
                            sawLoading = sawLoading || loading
                            selected || (sawLoading && !loading)
                        }
                    }
                    landingState.commitPreview(player.displayedState.currentTrackId)
                }
                landingState.hidden = false
                if (flight != null && snapshot?.artwork == null) {
                    placeholderOpacity.animateTo(0f, tween(140))
                }
                landingState.seed = null
                landingState.preview = null
                flight = null
                onDismiss()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                flight = null
                onDismiss()
            } finally {
                landingState.shelfReveal = null
                landingState.hidden = false
                landingState.seed = null
                landingState.preview = null
                busy = false
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().zIndex(10f).onGloballyPositioned {
        rootOrigin = it.localToWindow(Offset.Zero)
        if (returnFromPlayer || returnFromHome) returnViewport = it.size
    }) {
        val stageHeight = minOf(maxWidth * 0.56f, (maxHeight - 220.dp).coerceAtLeast(60.dp))
        // The sheet and the portrait player share this window. Do not wait for a hidden,
        // unplaced artwork node or let the mini player's expansion move the destination.
        val portraitTarget = if (!startedOnPlayer && !landscape) {
            val height = with(LocalDensity.current) { portraitPlayerCoverHeight(maxWidth, maxHeight).roundToPx() }
            QueueCoverLanding(capture, Rect(rootOrigin, Size(constraints.maxWidth.toFloat(), height.toFloat())),
                QueueCoverMask.Vertical, PortraitPlayerCoverZoom)
        } else null
        val safeInsets = WindowInsets.safeDrawing.only(if (landscape) WindowInsetsSides.Horizontal + WindowInsetsSides.Vertical
            else WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
        val controlsLocked = busy || closing || (opening && (landscape || returnFromHome))
        val fadeReturningPlayer = landscape && opening && returnAttempted
        val flyingToLandscapePlayer = landscape && (flight != null || cancellingLandscapeFlight)
        val dissolveShelf = (returnFromPlayer && landscape && opening) || flyingToLandscapePlayer
        val enteringFromHome = returnFromHome && opening && !closing && canReturnCover
        var sheetHeight by remember { mutableIntStateOf(0) }
        val rootHeight = constraints.maxHeight
        val visibleBackground = when {
            fadeReturningPlayer && returnBackdropCovered -> 0f
            controlsLocked || opening || rootHeight <= 0 || sheetHeight <= 0 -> 1f
            landscape -> 0f
            else -> {
                val roundedTop = with(LocalDensity.current) { 24.dp.roundToPx() }
                ((rootHeight - sheetHeight + roundedTop).toFloat() / rootHeight).coerceIn(0f, 1f)
            }
        }
        SideEffect { onVisibleBackgroundChange(visibleBackground) }
        // Cover the full outgoing player, including its base surface, below the flying cover.
        Box(Modifier.fillMaxSize().graphicsLayer {
            alpha = when {
                fadeReturningPlayer -> queueCoverPlaybackProgress(flightProgress.value)
                flyingToLandscapePlayer -> 1f - queueCoverPlaybackProgress(flightProgress.value)
                else -> reveal.value.coerceIn(0f, 1f) * QueueShelfScrimAlpha
            }
        }.background(Color.Black)
            .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { if (!controlsLocked) dismiss() })
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .onSizeChanged { sheetHeight = it.height }
                .zIndex(if (dissolveShelf) 1f else 0f)
                .then(if (landscape) Modifier.fillMaxHeight() else Modifier)
                .graphicsLayer {
                    // Measure the arriving case at its final position before the mini cover lifts off.
                    if (dissolveShelf || enteringFromHome) alpha = reveal.value.coerceIn(0f, 1f)
                    else translationY = (1f - reveal.value.coerceIn(0f, 1f)) * size.height
                }
                .clip(if (landscape) RectangleShape else RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .background(Color(0xFF0B1018))
                .pointerInput(Unit) { detectTapGestures(onTap = { }) },
        ) {
            if (listVisible) {
                if (!landscape) RecordShelfHandle { if (!busy) dismiss() }
                Box(Modifier.fillMaxWidth().windowInsetsPadding(safeInsets)) {
                    BrowseQueueListContent(player) { listVisible = false }
                }
            } else RecordShelfContent(player, landscape, stageHeight, safeInsets, capture,
                returnCoverIndex = entryIndex.takeIf { canReturnCover },
                onDismiss = { dismiss() }, onShowList = { if (!controlsLocked) listVisible = true },
                busy = controlsLocked, hiddenAlbumIndex = when {
                    enteringFromHome && returnFlight != null -> entryIndex
                    opening || flyingToLandscapePlayer -> null
                    else -> flight?.albumIndex
                },
                onSelectionStarted = { busy = true }, onSelectionCancelled = { busy = false },
                awaitEntryFinished = { snapshotFlow { !opening }.first { it } },
                onLand = { track, snapshot, origin, index -> land(track, snapshot, origin, index, portraitTarget) })
        }
        flight?.let {
            val overlay = if (it.snapshot.artwork == null) Modifier.graphicsLayer { alpha = placeholderOpacity.value } else Modifier
            QueueCoverFlightOverlay(it, { flightProgress.value }, !startedOnPlayer && landscape, rootOrigin,
                Modifier.fillMaxSize().zIndex(0.5f).then(overlay))
        }
        returnFlight?.let {
            // The arriving rack fades over the opaque case; the album itself never dips in brightness.
            QueueCoverReturnOverlay(it, { flightProgress.value }, rootOrigin, Modifier.fillMaxSize().zIndex(0.5f))
        }
    }
}

@Composable
private fun RecordShelfContent(
    player: PlayerViewModel,
    landscape: Boolean,
    stageHeight: Dp,
    safeInsets: WindowInsets,
    capture: RecordShelfCapture,
    returnCoverIndex: Int?,
    onDismiss: () -> Unit,
    onShowList: () -> Unit,
    busy: Boolean,
    hiddenAlbumIndex: Int?,
    onSelectionStarted: () -> Unit,
    onSelectionCancelled: () -> Unit,
    awaitEntryFinished: suspend () -> Unit,
    onLand: (NativeTrack, RecordShelfCoverSnapshot?, Offset, Int) -> Unit,
) {
    val queue = player.displayedState.queue
    val currentIndex = player.displayedState.currentIndex.coerceIn(0, queue.lastIndex.coerceAtLeast(0))
    val keys = MixedPlayback.timeline?.takeIf { it.tracks === queue }?.shelfKeys
        ?: remember(queue) { recordShelfKeys(queue) }
    fun playingQueueIndex(): Int? {
        val id = player.displayedState.currentTrackId ?: return null
        if (queue.getOrNull(currentIndex)?.id == id) return currentIndex
        return queue.indexOfFirst { it.id == id }.takeIf { it >= 0 }
    }
    val initialExpandedIndex = remember { if (landscape) returnCoverIndex else playingQueueIndex() }
    var awaitingInitialTrack by remember { mutableStateOf(!landscape && initialExpandedIndex == null) }
    val position = remember { Animatable((initialExpandedIndex ?: currentIndex).toFloat()) }
    var dragging by remember { mutableStateOf(false) }
    var dragPosition by remember { mutableFloatStateOf(0f) }
    var motionJob by remember { mutableStateOf<Job?>(null) }
    var centeringAlbumKey by remember { mutableStateOf<String?>(null) }
    var expandedAlbumKey by remember { mutableStateOf(initialExpandedIndex?.let(keys::getOrNull)) }
    var preparingPlayback by remember { mutableStateOf(false) }
    val expansion = updateTransition(expandedAlbumKey, label = "recordShelfExpansion")
    val latestKeys by rememberUpdatedState(keys)
    val scope = rememberCoroutineScope()
    val readPosition = remember(position) { { if (dragging) dragPosition else position.value } }
    val focusIndex by remember(queue.size) {
        derivedStateOf { readPosition().roundToInt().coerceIn(0, queue.lastIndex.coerceAtLeast(0)) }
    }
    val focus = queue.getOrNull(focusIndex)
    var knownKeys by remember { mutableStateOf(keys) }
    var previousPlayingKey by remember { mutableStateOf(keys.getOrNull(currentIndex)) }

    fun stillQueued(index: Int, albumKey: String): Boolean {
        val liveQueue = player.displayedState.queue
        val mixed = MixedPlayback.timeline?.takeIf { it.tracks === liveQueue }
        return liveQueue === queue || (mixed?.shelfKeys ?: recordShelfKeys(liveQueue)).getOrNull(index) == albumKey
    }

    fun settle(target: Int, fromDrag: Boolean = false, releaseSpeed: Float = 0f, expandOnArrival: String? = null): Job? {
        val lastIndex = player.displayedState.queue.lastIndex
        if (lastIndex < 0) return null
        awaitingInitialTrack = false
        val start = readPosition()
        val destination = target.coerceIn(0, lastIndex).toFloat()
        val distance = destination - start
        motionJob?.cancel()
        centeringAlbumKey = expandOnArrival
        if (expandOnArrival != null && distance != 0f) expandedAlbumKey = null
        motionJob = scope.launch {
            position.snapTo(start)
            dragging = false
            if (distance != 0f) {
                val speedLimit = abs(distance) * 12f
                val velocity = if (releaseSpeed * distance > 0f) releaseSpeed.coerceIn(-speedLimit, speedLimit) else 0f
                position.animateTo(destination, when {
                    fromDrag -> spring(dampingRatio = 1f, stiffness = 260f, visibilityThreshold = 0.005f)
                    expandOnArrival != null -> tween((320f + 55f * abs(distance).coerceAtMost(6f)).roundToInt(), easing = ShelfCenterEase)
                    else -> tween(ShelfSelectionMs, easing = ShelfSettleEase)
                }, initialVelocity = velocity)
            }
            if (expandOnArrival != null && centeringAlbumKey == expandOnArrival) {
                if (stillQueued(target, expandOnArrival)) expandedAlbumKey = expandOnArrival
                centeringAlbumKey = null
            }
        }
        return motionJob
    }

    fun playFocused(index: Int) {
        if (busy || preparingPlayback || keys != knownKeys) return
        val track = queue.getOrNull(index) ?: return
        awaitingInitialTrack = false
        val albumKey = keys[index]
        val centering = (if (centeringAlbumKey == albumKey) motionJob else settle(index, expandOnArrival = albumKey)) ?: return
        preparingPlayback = true
        onSelectionStarted()
        scope.launch {
            var handedOff = false
            try {
                centering.join()
                if (centering.isCancelled || expandedAlbumKey != albumKey || !stillQueued(index, albumKey)) return@launch
                awaitEntryFinished()
                snapshotFlow {
                    !stillQueued(index, albumKey) || expansion.currentState == albumKey &&
                        expansion.targetState == albumKey && !expansion.isRunning
                }.first { it }
                val snapshot = capture.expandedSnapshot?.invoke(index) ?: withTimeoutOrNull(150L) {
                    snapshotFlow { capture.expandedSnapshot?.invoke(index) }.first { it != null }
                }
                if (!stillQueued(index, albumKey)) return@launch
                val origin = capture.coordinates?.takeIf { it.isAttached }?.localToWindow(Offset.Zero) ?: return@launch
                onLand(track, snapshot, origin, index)
                handedOff = true
            } finally {
                preparingPlayback = false
                if (!handedOff) onSelectionCancelled()
            }
        }
    }

    fun tapAlbum(index: Int) {
        if (busy || preparingPlayback || dragging || keys != knownKeys) return
        val albumKey = keys.getOrNull(index) ?: return
        if (expandedAlbumKey == albumKey || centeringAlbumKey == albumKey) {
            playFocused(index)
        } else {
            settle(index, expandOnArrival = albumKey)
        }
    }

    fun browseTo(index: Int) {
        expandedAlbumKey = null
        settle(index)
    }

    // Metadata refreshes and appended songs keep focus; deleting the focused item picks the live song.
    LaunchedEffect(keys, busy) {
        if (!busy && keys != knownKeys) {
            if (knownKeys.isNotEmpty() && keys.size > knownKeys.size && keys.subList(0, knownKeys.size) == knownKeys) {
                // Appending tracks preserves the in-progress gesture and its fractional position.
                knownKeys = keys
                return@LaunchedEffect
            }
            val oldFocusKey = knownKeys.getOrNull(readPosition().roundToInt().coerceIn(0, knownKeys.lastIndex.coerceAtLeast(0)))
            val selectedIndex = keys.indexOf(expandedAlbumKey)
            if (selectedIndex < 0) expandedAlbumKey = null
            val nextIndex = selectedIndex.takeIf { it >= 0 }
                ?: keys.indexOf(oldFocusKey).takeIf { it >= 0 } ?: currentIndex
            motionJob?.cancel()
            centeringAlbumKey = null
            position.snapTo(nextIndex.toFloat())
            dragging = false
            knownKeys = keys
        }
    }
    // Natural playback follows the live song only while the user is still browsing that song.
    LaunchedEffect(currentIndex, player.displayedState.currentTrackId, knownKeys, busy, landscape) {
        val currentKey = keys.getOrNull(currentIndex)
        if (awaitingInitialTrack && !landscape) {
            // The restored queue and the playing item can arrive separately after the sheet opens.
            if (!busy && keys == knownKeys) {
                val index = playingQueueIndex() ?: return@LaunchedEffect
                awaitingInitialTrack = false
                expandedAlbumKey = keys[index]
                previousPlayingKey = currentKey
                position.snapTo(index.toFloat())
            }
            return@LaunchedEffect
        }
        if (!busy && currentKey != previousPlayingKey) {
            if (!dragging && !position.isRunning && centeringAlbumKey == null && keys == knownKeys && expandedAlbumKey == null && keys.getOrNull(focusIndex) == previousPlayingKey) {
                settle(currentIndex)
            }
            previousPlayingKey = currentKey
        }
    }

    var shelfTint by remember { mutableStateOf(Color(0xFF243958)) }
    LaunchedEffect(capture) {
        snapshotFlow {
            if (dragging || position.isRunning) null else capture.artworkTint?.invoke(readPosition().roundToInt())
        }.collect { tint -> if (tint != null) shelfTint = Color(tint) }
    }
    val ambient = animateColorAsState(
        lerp(Color(0xFF142138), shelfTint, 0.45f),
        tween(600), label = "recordShelfAmbient",
    )
    val density = LocalDensity.current
    val baseConfiguration = LocalViewConfiguration.current
    val gestureConfiguration = remember(baseConfiguration, density) {
        object : ViewConfiguration by baseConfiguration {
            override val touchSlop = with(density) { 10.dp.toPx() }
        }
    }
    val velocity = remember { VelocityTracker() }
    // A local function reference compares equal across recompositions even when
    // it captured a different busy flag or queue. Keep the current closure.
    val latestTap by rememberUpdatedState { index: Int -> tapAlbum(index) }
    val shelfGestures = if (busy) Modifier else Modifier.pointerInput(capture, landscape) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            val slop = viewConfiguration.touchSlop
            val touched = capture.albumAt?.invoke(down.position, 10.dp.toPx())
            val touchedKey = touched?.let { latestKeys.getOrNull(it) }
            val caughtCoast = position.isRunning && expandedAlbumKey == null && centeringAlbumKey == null
            if (caughtCoast) motionJob?.cancel()
            val pixelsPerAlbum = recordShelfDragDistance(size.width.toFloat(), size.height.toFloat())
            var unbounded = 0f
            var lastDragWeight = 1f
            var panning = false
            var released = false
            velocity.resetTracking()
            velocity.addPosition(down.uptimeMillis, down.position)
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed || event.changes.any { it.id != down.id && it.pressed }) break
                    val travel = change.position - down.position
                    if (!panning && abs(travel.y) > slop && abs(travel.y) > abs(travel.x)) break
                    velocity.addPosition(change.uptimeMillis, change.position)
                    if (!change.pressed) {
                        change.consume()
                        if (panning && dragging) {
                            val speed = -velocity.calculateVelocity().x * lastDragWeight / pixelsPerAlbum
                            val target = (dragPosition + (speed * 0.12f).coerceIn(-3f, 3f)).roundToInt()
                            settle(target, fromDrag = true, releaseSpeed = speed)
                        } else if (!panning && touched != null && touchedKey != null &&
                            latestKeys.getOrNull(touched) == touchedKey && abs(travel.x) <= slop && abs(travel.y) <= slop) {
                            latestTap(touched)
                        } else if (caughtCoast) settle(readPosition().roundToInt(), fromDrag = true)
                        released = true
                        break
                    }
                    if (!panning && abs(travel.x) <= slop) continue
                    val last = player.displayedState.queue.lastIndex.coerceAtLeast(0).toFloat()
                    val delta = if (panning) {
                        if (!dragging) break
                        change.position.x - change.previousPosition.x
                    } else {
                        motionJob?.cancel()
                        centeringAlbumKey = null
                        val start = readPosition()
                        // A new grab keeps any visible edge displacement without applying resistance twice.
                        unbounded = when {
                            start < 0f -> -expm1(-start / ShelfEdgeResistance)
                            start > last -> last + expm1((start - last) / ShelfEdgeResistance)
                            else -> start
                        }
                        dragPosition = start
                        awaitingInitialTrack = false
                        expandedAlbumKey = null
                        dragging = true
                        panning = true
                        travel.x - if (travel.x > 0f) slop else -slop
                    }
                    change.consume()
                    if (delta == 0f) continue
                    // Weight only new movement so the list never catches up on motion the fold absorbed.
                    lastDragWeight = 1f - (1f - ShelfOpenDragWeight) * capture.visibleOpening.coerceIn(0f, 1f)
                    unbounded -= delta * lastDragWeight / pixelsPerAlbum
                    dragPosition = when {
                        unbounded < 0f -> -ln(1f - unbounded) * ShelfEdgeResistance
                        unbounded > last -> last + ln(1f + unbounded - last) * ShelfEdgeResistance
                        else -> unbounded
                    }
                }
            } finally {
                if (!released && (dragging || caughtCoast) && !preparingPlayback && knownKeys == latestKeys) {
                    settle(readPosition().roundToInt(), fromDrag = true)
                }
            }
        }
    }
    val inlineLandscapeInfo = landscape && LocalConfiguration.current.screenHeightDp < 480
    var footerHeightPx by remember(landscape, inlineLandscapeInfo) { mutableIntStateOf(0) }
    val layoutDirection = LocalLayoutDirection.current
    val controlInsets = safeInsets.asPaddingValues()
    val footerGutter = if (landscape) maxOf(
        controlInsets.calculateLeftPadding(layoutDirection), controlInsets.calculateRightPadding(layoutDirection),
    ) else 0.dp
    val chromeBand = if (landscape) maxOf(44.dp + controlInsets.calculateTopPadding(),
        if (footerHeightPx > 0) with(density) { footerHeightPx.toDp() } + 8.dp
        else if (inlineLandscapeInfo) 84.dp else 104.dp) else 0.dp
    val queueLanding = LocalQueueCoverLanding.current
    val isRtl = layoutDirection == LayoutDirection.Rtl
    var headerFrame by remember(landscape) { mutableStateOf<Pair<Offset, IntSize>?>(null) }
    Column(
        Modifier.fillMaxWidth().then(if (landscape) Modifier.fillMaxHeight() else Modifier)
            .drawWithCache {
                val brush = Brush.verticalGradient(listOf(ambient.value, Color(0xFF0B111C), Color(0xFF06080D)))
                onDrawBehind { drawRect(brush) }
            }
            .then(if (landscape) Modifier else Modifier.windowInsetsPadding(safeInsets)),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (!landscape) RecordShelfHandle { if (!busy) onDismiss() }
        // In landscape the canvas uses the full window. Only controls need safe insets.
        Box(Modifier.fillMaxWidth().then(
            if (landscape) Modifier.height(chromeBand).windowInsetsPadding(safeInsets.only(WindowInsetsSides.Top)).onGloballyPositioned {
                headerFrame = it.localToWindow(Offset.Zero) to it.size
            } else Modifier,
        )) {
            val switchOffset = if (landscape) with(density) {
                val endPadding = maxOf(26.dp, controlInsets.calculateEndPadding(layoutDirection) + 8.dp).roundToPx()
                val topPadding = 10.dp.roundToPx()
                val (origin, size) = headerFrame
                    ?: return@with IntOffset(if (isRtl) endPadding else -endPadding, topPadding)
                val buttonSize = 44.dp.roundToPx()
                val maxX = (size.width - buttonSize).coerceAtLeast(0)
                val maxY = (size.height - buttonSize).coerceAtLeast(0)
                val leadingWidth = (8.dp.roundToPx() + buttonSize).coerceAtMost(maxX)
                val baseX = if (isRtl) 0 else maxX
                val center = queueLanding.landscapeQueueButtonCenter
                val left = center?.let { (it.x - origin.x - buttonSize / 2f).roundToInt() }
                    ?: (if (isRtl) endPadding else maxX - endPadding)
                val top = center?.let { (it.y - origin.y - buttonSize / 2f).roundToInt() } ?: topPadding
                val safeLeft = if (isRtl) left.coerceIn(0, maxX - leadingWidth) else left.coerceIn(leadingWidth, maxX)
                IntOffset(safeLeft - baseX, top.coerceIn(0, maxY))
            } else IntOffset.Zero
            val switchPosition = if (landscape) Modifier.absoluteOffset { switchOffset } else Modifier.padding(end = 8.dp)
            val switchSpace = 44.dp + (with(density) { abs(switchOffset.x).toDp() } - 8.dp).coerceAtLeast(0.dp)
            Row(Modifier.fillMaxWidth().height(44.dp)
                .then(if (landscape) Modifier.windowInsetsPadding(safeInsets.only(WindowInsetsSides.Start)) else Modifier)
                .padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                val dismissPress = remember { MutableInteractionSource() }
                IconButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.size(44.dp), interactionSource = dismissPress) {
                    Icon(Icons.Rounded.KeyboardArrowDown, "收起播放队列", tint = Color.White.copy(alpha = 0.82f),
                        modifier = Modifier.size(PipoDimens.NavIconSize).pipoPressMotion(dismissPress))
                }
                Text("播放队列", color = Color.White.copy(alpha = 0.70f), fontSize = 14.sp, modifier = Modifier.weight(1f),
                    maxLines = if (landscape) 1 else Int.MAX_VALUE,
                    overflow = if (landscape) TextOverflow.Ellipsis else TextOverflow.Clip)
                Spacer(Modifier.width(switchSpace))
            }
            val listPress = remember { MutableInteractionSource() }
            IconButton(
                onClick = onShowList,
                enabled = !busy,
                modifier = Modifier.align(Alignment.TopEnd).then(switchPosition).size(44.dp)
                    .semantics { contentDescription = "切换到列表" },
                interactionSource = listPress,
            ) {
                ListIcon(Color.White.copy(alpha = 0.82f), Modifier.size(PipoDimens.NavIconSize).pipoPressMotion(listPress))
            }
        }
        val stageModifier = Modifier.fillMaxWidth().then(
            if (landscape) Modifier.weight(1f) else Modifier.height(stageHeight),
        )
        if (queue.isEmpty()) {
            Box(stageModifier, contentAlignment = Alignment.Center) { Text("播放队列为空", color = BrowseMuted) }
        } else {
            CompositionLocalProvider(LocalViewConfiguration provides gestureConfiguration) {
                RecordShelfCanvas(
                    tracks = queue,
                    albumKeys = keys,
                    expansion = expansion,
                    position = readPosition,
                    capture = capture, hiddenAlbumIndex = hiddenAlbumIndex,
                    landscape = landscape,
                    modifier = stageModifier.onGloballyPositioned { capture.coordinates = it }.then(shelfGestures).semantics {
                        contentDescription = "3D唱片架"
                        stateDescription = "第${focusIndex + 1}张，共${queue.size}张，${focus?.title.orEmpty()}"
                        customActions = if (busy) emptyList() else listOfNotNull(
                            CustomAccessibilityAction("上一张") { browseTo(focusIndex - 1); true },
                            CustomAccessibilityAction("下一张") { browseTo(focusIndex + 1); true },
                            if (expandedAlbumKey == keys[focusIndex] || centeringAlbumKey == keys[focusIndex]) null else CustomAccessibilityAction("展开这张唱片") {
                                tapAlbum(focusIndex); true
                            },
                            CustomAccessibilityAction("播放这首歌") { playFocused(focusIndex); true },
                        )
                    },
                )
            }
        }
        val focusedIsPlaying = focusIndex == player.displayedState.currentIndex && focus?.id == player.displayedState.currentTrackId
        val playingProviderId = if (focusedIsPlaying) player.displayedState.sourceProviderId else null
        Box(Modifier.fillMaxWidth().then(if (landscape) Modifier.height(chromeBand) else Modifier)) {
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .then(if (landscape) Modifier.wrapContentHeight(unbounded = true).onSizeChanged { footerHeightPx = it.height }
                    .windowInsetsPadding(safeInsets.only(WindowInsetsSides.Bottom)) else Modifier)
                .padding(horizontal = 22.dp + footerGutter, vertical = if (landscape) 4.dp else 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (inlineLandscapeInfo && !focus?.artist.isNullOrBlank()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(focus?.title ?: "暂无歌曲", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Medium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).wrapContentWidth(Alignment.End))
                        Text("  ·  ", color = BrowseMuted, fontSize = 12.sp)
                        QueueArtistLine(focus, color = Color.White.copy(alpha = 0.57f), fontSize = 12.sp,
                            playingProviderId = playingProviderId,
                            modifier = Modifier.weight(1f).wrapContentWidth(Alignment.Start))
                    }
                } else {
                    Text(focus?.title ?: "暂无歌曲", color = Color.White, fontSize = if (landscape) 18.sp else 19.sp,
                        fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    QueueArtistLine(focus, color = Color.White.copy(alpha = 0.57f), fontSize = if (landscape) 12.sp else 13.sp,
                        playingProviderId = playingProviderId, modifier = Modifier.padding(top = if (landscape) 2.dp else 3.dp))
                }
                Row(Modifier.fillMaxWidth().then(if (landscape) Modifier.height(44.dp) else Modifier.padding(top = 4.dp)), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { RecordShelfPlaybackMode(player, enabled = !busy) }
                    val playbackPress = remember { MutableInteractionSource() }
                    IconButton(
                        onClick = {
                            if (focusedIsPlaying && player.displayedState.isPlaying) player.toggle() else playFocused(focusIndex)
                        },
                        enabled = focus != null && !busy,
                        modifier = Modifier.size(if (landscape) 44.dp else 52.dp),
                        interactionSource = playbackPress,
                    ) {
                        val motion = Modifier.pipoPressMotion(playbackPress)
                        val glyphSize = if (landscape) 26.dp else 28.dp
                        if (player.displayedState.isLoading && focusedIsPlaying) LoadingRing(Modifier.size(24.dp).then(motion))
                        else if (focusedIsPlaying && player.displayedState.isPlaying) PauseGlyph(Color.White, Modifier.size(glyphSize).then(motion))
                        else PlayGlyph(Color.White, Modifier.size(glyphSize).then(motion))
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        Text(if (queue.isEmpty()) "0 / 0" else "${focusIndex + 1} / ${queue.size}",
                            color = Color.White.copy(alpha = 0.45f), fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordShelfHandle(onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(24.dp).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.size(36.dp, 4.dp).background(Color(0xFF626A77), RoundedCornerShape(2.dp)))
    }
}

@Composable
private fun RecordShelfPlaybackMode(player: PlayerViewModel, enabled: Boolean) {
    val mode = player.displayedState.playbackMode
    val modes = listOf(PlaybackQueueMode.OrderOnce, PlaybackQueueMode.PlaylistLoop, PlaybackQueueMode.SingleLoop,
        PlaybackQueueMode.ShufflePlay, PlaybackQueueMode.AiRadio)
    val label = when (mode) {
        PlaybackQueueMode.OrderOnce -> "顺序播放"
        PlaybackQueueMode.PlaylistLoop -> "列表循环"
        PlaybackQueueMode.SingleLoop -> "单曲循环"
        PlaybackQueueMode.ShufflePlay -> "随机播放"
        PlaybackQueueMode.AiRadio -> "AI 续播"
    }
    val icon = when (mode) {
        PlaybackQueueMode.OrderOnce -> Icons.AutoMirrored.Rounded.PlaylistPlay
        PlaybackQueueMode.PlaylistLoop -> Icons.Rounded.Repeat
        PlaybackQueueMode.SingleLoop -> Icons.Rounded.RepeatOne
        PlaybackQueueMode.ShufflePlay -> Icons.Rounded.Shuffle
        PlaybackQueueMode.AiRadio -> Icons.Rounded.AutoAwesome
    }
    val modePress = remember { MutableInteractionSource() }
    IconButton(onClick = { player.setPlaybackMode(modes[(modes.indexOf(mode) + 1) % modes.size]) }, enabled = enabled,
        modifier = Modifier.semantics { stateDescription = label }, interactionSource = modePress) {
        Icon(icon, label, tint = Color.White.copy(alpha = 0.72f), modifier = Modifier.size(23.dp).pipoPressMotion(modePress))
    }
}

private fun recordShelfKeys(queue: List<NativeTrack>): List<String> {
    val counts = mutableMapOf<String, Int>()
    return queue.map { track ->
        val occurrence = counts.getOrDefault(track.id, 0)
        counts[track.id] = occurrence + 1
        "${track.id}:$occurrence"
    }
}
