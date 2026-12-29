package app.pipo.nativeapp.ui

import android.graphics.Bitmap
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import androidx.compose.foundation.Canvas
import androidx.compose.animation.VectorConverter
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.LayoutCoordinates
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.studio.StudioPlaybackSlice
import kotlin.math.max
import kotlin.math.roundToInt

internal enum class QueueCoverMask { Vertical, Horizontal }
internal data class QueueCoverLanding(val owner: Any, val rect: Rect, val mask: QueueCoverMask, val imageScale: Float)
internal data class QueueCoverSeed(val url: String, val bitmap: Bitmap)
internal const val QueueCoverFlightDurationMs = 770
internal const val QueueShelfScrimAlpha = .55f
// One path parameter: zero is flat on the player and one is tilted on the shelf.
private fun rackFraction(rackTime: Float): Float {
    val t = rackTime.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

internal fun queueCoverPlaybackProgress(elapsed: Float) = 1f - rackFraction(1f - elapsed)

private fun coverMaskAmount(rack: Float) = (1f - rack / 0.62f).coerceIn(0f, 1f)

private fun cropFrame(flat: Rect, rack: Float): Size {
    val edge = minOf(flat.width, flat.height)
    return Size(mix(flat.width, edge, rack), mix(flat.height, edge, rack))
}
internal data class QueueCoverPalette(
    val trackId: String,
    val artworkUrl: String,
    val colors: EdgeColors,
    val previousArtworkUrl: String?,
)
internal data class QueueCoverPreview(val palette: QueueCoverPalette, val track: NativeTrack, val progress: () -> Float)

private val LandscapeCoverMaskPositions = floatArrayOf(0f, 0.68f, 0.82f, 0.94f, 1f)
private val LandscapeCoverMaskAlphas = floatArrayOf(1f, 1f, 0.88f, 0.28f, 0f)
internal fun landscapeCoverMask(inverted: Boolean = false): Brush = Brush.horizontalGradient(
    colorStops = Array(LandscapeCoverMaskPositions.size) { i ->
        val alpha = LandscapeCoverMaskAlphas[i]
        LandscapeCoverMaskPositions[i] to Color.Black.copy(alpha = if (inverted) 1f - alpha else alpha)
    },
)

internal data class QueueCoverVisibleArtwork(val previous: Painter?, val current: Painter?, val progress: Float)

internal class QueueCoverSource {
    var background: () -> Color = { Color.Transparent }
    var artwork: (() -> QueueCoverVisibleArtwork?)? = null
}

internal val LocalQueueCoverSource = staticCompositionLocalOf<QueueCoverSource?> { null }

internal data class QueueCoverDeparture(
    val owner: Any,
    val rect: Rect,
    val background: Color,
    val artwork: QueueCoverVisibleArtwork?,
    val thumbnail: Boolean = false,
)

internal class QueueCoverDepartureAnchor(val owner: Any, val layout: LayoutCoordinates, val source: QueueCoverSource) {
    fun capture(thumbnail: Boolean = false): QueueCoverDeparture? {
        if (!layout.isAttached) return null
        val rect = layout.boundsInWindow()
        if (rect.width <= 1f || rect.height <= 1f) return null
        val artwork = source.artwork?.invoke()
        if (thumbnail && artwork?.current == null && artwork?.previous == null) return null
        return QueueCoverDeparture(owner, rect, source.background(), artwork, thumbnail)
    }
}
private data class LandscapeQueueButtonAnchor(val owner: Any, val center: Offset)

internal class QueueCoverLandingState {
    private var anchor by mutableStateOf<QueueCoverLanding?>(null)
    private var coordinates: LayoutCoordinates? = null
    private var departureAnchor by mutableStateOf<QueueCoverDepartureAnchor?>(null)
    private var landscapeQueueButton by mutableStateOf<LandscapeQueueButtonAnchor?>(null)
    val landscapeQueueButtonCenter: Offset?
        get() = landscapeQueueButton?.center
    val landing: QueueCoverLanding?
        get() {
            // Observe the anchor even before the collapsed player is placed. Otherwise the
            // shelf's snapshotFlow cannot wake up when the first layout arrives.
            val target = anchor ?: return null
            val layout = coordinates?.takeIf { it.isAttached } ?: return null
            return target.copy(rect = layout.boundsInWindow())
        }
    fun currentRectFor(target: QueueCoverLanding): Rect {
        if (anchor?.owner !== target.owner) return target.rect
        val live = coordinates?.takeIf { it.isAttached }?.boundsInWindow()
        return live?.takeIf { it.width > 1f && it.height > 1f } ?: target.rect
    }
    var hidden by mutableStateOf(false)
    // When the rack was opened above a collapsed player, the case and page share one clock.
    var shelfReveal by mutableStateOf<(() -> Float)?>(null)
    var departingCoverOwner by mutableStateOf<Any?>(null)
    var seed by mutableStateOf<QueueCoverSeed?>(null)
    var preview by mutableStateOf<QueueCoverPreview?>(null)
    private var landedPalette by mutableStateOf<QueueCoverPalette?>(null)
    private var landedSeed by mutableStateOf<QueueCoverSeed?>(null)

    fun commitPreview(trackId: String?) {
        val palette = preview?.palette?.takeIf { it.trackId == trackId } ?: return
        landedPalette = palette
        landedSeed = seed?.takeIf { it.url == palette.artworkUrl }
    }

    fun keepPaletteForTrack(trackId: String?) {
        if (landedPalette?.trackId != trackId) {
            landedPalette = null
            landedSeed = null
        }
    }

    fun playerSeed(url: String?): QueueCoverSeed? = (seed ?: landedSeed)?.takeIf { it.url == url }

    fun releasePlayerSeed(seed: QueueCoverSeed) {
        if (landedSeed === seed) landedSeed = null
    }

    fun playerPalette(trackId: String?, artworkUrl: String?): QueueCoverPalette? = landedPalette?.takeIf {
        // A studio mix can display genuinely different cover art per segment while keeping one track ID.
        it.trackId == trackId && (artworkUrl.isNullOrBlank() || artworkUrl == it.artworkUrl ||
            (artworkUrl == it.previousArtworkUrl && StudioPlaybackSlice.resultId(trackId) == null))
    }

    fun visualArtworkUrl(trackId: String?, artworkUrl: String?): String? {
        preview?.let { return it.palette.artworkUrl }
        val landed = playerPalette(trackId, artworkUrl) ?: return artworkUrl
        return if (artworkUrl.isNullOrBlank() || artworkUrl == landed.previousArtworkUrl) landed.artworkUrl else artworkUrl
    }

    fun report(owner: Any, layout: LayoutCoordinates, mask: QueueCoverMask, imageScale: Float) {
        coordinates = layout
        anchor = QueueCoverLanding(owner, layout.boundsInWindow(), mask, imageScale)
    }
    fun reportDeparture(owner: Any, layout: LayoutCoordinates, source: QueueCoverSource) {
        departureAnchor = QueueCoverDepartureAnchor(owner, layout, source)
    }
    fun reportLandscapeQueueButton(owner: Any, layout: LayoutCoordinates) {
        val center = layout.localToWindow(Offset(layout.size.width / 2f, layout.size.height / 2f))
        if (center.x.isFinite() && center.y.isFinite()) landscapeQueueButton = LandscapeQueueButtonAnchor(owner, center)
    }
    fun releaseLandscapeQueueButton(owner: Any) {
        if (landscapeQueueButton?.owner === owner) landscapeQueueButton = null
    }
    fun captureDeparture(): QueueCoverDeparture? = departureAnchor?.capture()
    fun releaseLanding(owner: Any) {
        if (anchor?.owner === owner) { anchor = null; coordinates = null }
    }
    fun release(owner: Any) {
        releaseLanding(owner)
        if (departureAnchor?.owner === owner) departureAnchor = null
    }
}
internal val LocalQueueCoverLanding = staticCompositionLocalOf { QueueCoverLandingState() }

internal class PlayerCoverPalette(
    val previous: EdgeColors?,
    val current: EdgeColors,
    val progress: () -> Float,
)

internal val LocalPlayerCoverPalette = staticCompositionLocalOf<PlayerCoverPalette?> { null }

/** Colors read the same frame clock as the visible artwork or queue flight. */
@Composable
internal fun queueAwareCoverColor(edges: EdgeColors, label: String, select: (EdgeColors) -> Color): State<Color> {
    val targetValue = select(edges)
    val player = LocalPlayerCoverPalette.current
    val preview = LocalQueueCoverLanding.current.preview
    val lastDisplayed = remember { object { var color: State<Color>? = null } }
    val displayed = if (preview != null) {
        val start = remember(preview) { lastDisplayed.color?.value ?: targetValue }
        remember(preview, targetValue) {
            derivedStateOf {
                val progress = preview.progress().coerceIn(0f, 1f)
                when (progress) {
                    0f -> start
                    1f -> targetValue
                    else -> lerp(start, targetValue, progress)
                }
            }
        }
    } else if (player != null) {
        val from = player.previous?.let(select)
        val to = select(player.current)
        remember(player, from, to) {
            derivedStateOf { if (from == null || from == to) to else lerp(from, to, player.progress()) }
        }
    } else {
        val normal = remember {
            val initialColor = lastDisplayed.color?.value ?: targetValue
            Animatable(initialColor, Color.VectorConverter(initialColor.colorSpace), label = label)
        }
        LaunchedEffect(normal, targetValue) {
            if (normal.value != targetValue) {
                normal.animateTo(targetValue, tween(PipoMotion.CoverFadeMs, easing = PipoMotion.FlipEase))
            }
        }
        normal.asState()
    }
    SideEffect { lastDisplayed.color = displayed }
    return displayed
}

/** The real cover viewport supplies the landing point, including its final dissolve mask. */
@Composable
internal fun Modifier.reportQueueCoverLanding(
    mask: QueueCoverMask,
    imageScale: Float = 1f,
    source: QueueCoverSource? = null,
): Modifier {
    val state = LocalQueueCoverLanding.current
    val visible = LocalCoverTransitionVisible.current
    val owner = remember { Any() }
    DisposableEffect(state, owner) {
        onDispose { state.release(owner) }
    }
    SideEffect { if (!visible) state.releaseLanding(owner) }
    return onGloballyPositioned {
        if (visible) state.report(owner, it, mask, imageScale)
        if (source != null) state.reportDeparture(owner, it, source)
    }.graphicsLayer { alpha = if (state.hidden || state.departingCoverOwner === owner) 0f else 1f }
}

internal data class QueueCoverReturnFlight(
    val source: QueueCoverDeparture,
    val stageOrigin: Offset,
    val case: RecordShelfFlightCase,
)

/** Draws the painters already on screen into the selected rack slot, including an in-progress cover crossfade. */
@Composable
internal fun QueueCoverReturnOverlay(
    flight: QueueCoverReturnFlight,
    progress: () -> Float,
    rootOrigin: Offset,
    modifier: Modifier = Modifier,
) {
    val matrix = remember(flight) { Matrix() }
    val frameQuad = remember(flight) { FloatArray(8) }
    val edgeMask = remember { landscapeCoverMask(inverted = true) }
    val thumbnailClip = remember { Path() }
    Canvas(modifier.graphicsLayer()) {
        val source = flight.source.rect
        val rack = rackFraction(progress())
        flight.case.project(source, flight.stageOrigin, rootOrigin, rack)
        val projected = flight.case.frontQuad
        val frame = cropFrame(source, rack)
        frameQuad[2] = frame.width
        frameQuad[4] = frame.width
        frameQuad[5] = frame.height
        frameQuad[7] = frame.height
        if (!matrix.setPolyToPoly(frameQuad, 0, projected, 0, 4)) return@Canvas
        val native = drawContext.canvas.nativeCanvas
        val left = minOf(projected[0], projected[2], projected[4], projected[6])
        val top = minOf(projected[1], projected[3], projected[5], projected[7])
        val right = maxOf(projected[0], projected[2], projected[4], projected[6])
        val bottom = maxOf(projected[1], projected[3], projected[5], projected[7])
        flight.case.drawSides(native)
        val mask = if (flight.source.thumbnail) 0f else coverMaskAmount(rack)
        val restore = if (mask > 0f) native.saveLayer(left, top, right, bottom, null) else native.save()
        native.concat(matrix)
        if (flight.source.thumbnail) {
            val radius = PipoDimens.ThumbnailCornerDp.toPx() * (1f - rack)
            thumbnailClip.rewind()
            thumbnailClip.addRoundRect(0f, 0f, frame.width, frame.height, radius, radius, Path.Direction.CW)
            native.clipPath(thumbnailClip)
        } else native.clipRect(0f, 0f, frame.width, frame.height)
        drawRect(flight.source.background, size = frame)
        flight.source.artwork?.let { artwork ->
            drawCroppedCover(artwork.previous, frame, if (artwork.current == null) 1f - artwork.progress else 1f)
            drawCroppedCover(artwork.current, frame, artwork.progress)
        }
        if (mask > 0f) drawRect(edgeMask, size = frame, alpha = mask, blendMode = BlendMode.DstOut)
        native.restoreToCount(restore)
    }
}

private fun mix(start: Float, end: Float, progress: Float): Float = start + (end - start) * progress

private fun DrawScope.drawCroppedCover(painter: Painter?, frame: Size, alpha: Float, zoom: Float = 1f) {
    if (painter == null || alpha <= 0f) return
    val intrinsic = painter.intrinsicSize.takeIf { it.isSpecified && !it.isEmpty() } ?: frame
    val scale = ContentScale.Crop.computeScaleFactor(intrinsic, frame)
    val cover = Size(intrinsic.width * scale.scaleX * zoom, intrinsic.height * scale.scaleY * zoom)
    translate((frame.width - cover.width) / 2f, (frame.height - cover.height) / 2f) {
        with(painter) { draw(size = cover, alpha = alpha) }
    }
}

internal data class QueueCoverFlight(
    val snapshot: RecordShelfCoverSnapshot,
    val stageOrigin: Offset,
    val landing: QueueCoverLanding,
    val albumIndex: Int,
)

/** Same-window shared cover: preserves the source's pixels/outline and ends with the target crop/mask. */
@Composable
internal fun QueueCoverFlightOverlay(
    flight: QueueCoverFlight,
    progress: () -> Float,
    followPlayerLayout: Boolean,
    rootOrigin: Offset,
    modifier: Modifier = Modifier,
) {
    val renderer = remember(flight) { QueueCoverFlightRenderer(flight) }
    val landingState = LocalQueueCoverLanding.current
    Canvas(modifier.graphicsLayer()) {
        val target = if (followPlayerLayout) landingState.currentRectFor(flight.landing) else flight.landing.rect
        renderer.draw(this, progress().coerceIn(0f, 1f), rootOrigin, target)
    }
}

private class QueueCoverFlightRenderer(private val flight: QueueCoverFlight) {
    private val matrix = Matrix()
    private val path = Path()
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val artworkUv = FloatArray(8)
    private val unitQuad = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        val horizontal = flight.landing.mask == QueueCoverMask.Horizontal
        val positions = if (horizontal) LandscapeCoverMaskPositions else floatArrayOf(0f, 0.60f, 0.76f, 0.90f, 1f)
        val colors = IntArray(positions.size) { i ->
            ((255f * (1f - LandscapeCoverMaskAlphas[i])).roundToInt() shl 24) or 0xFFFFFF
        }
        shader = LinearGradient(0f, 0f, if (horizontal) 1f else 0f, if (horizontal) 0f else 1f,
            colors, positions, Shader.TileMode.CLAMP)
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
    }
    fun draw(scope: DrawScope, p: Float, rootOrigin: Offset, target: Rect) {
        val canvas = scope.drawContext.canvas.nativeCanvas
        val snapshot = flight.snapshot
        val case = snapshot.case
        val rack = rackFraction(1f - p)
        val landing = flight.landing
        case.project(target, flight.stageOrigin, rootOrigin, rack)
        case.drawSides(canvas)
        val quad = case.frontQuad
        val mask = coverMaskAmount(rack)
        // Only the face dissolves into the player's artwork mask. The rim narrows in projection.
        val layer = if (mask > 0f) canvas.saveLayer(
            minOf(quad[0], quad[2], quad[4], quad[6]), minOf(quad[1], quad[3], quad[5], quad[7]),
            maxOf(quad[0], quad[2], quad[4], quad[6]), maxOf(quad[1], quad[3], quad[5], quad[7]), null,
        ) else canvas.save()
        val bitmap = snapshot.artwork
        val rackUv = snapshot.artworkUv
        if (snapshot.wallPainter != null) {
            val frame = cropFrame(target, rack)
            artworkUv[2] = frame.width
            artworkUv[4] = frame.width
            artworkUv[5] = frame.height
            artworkUv[7] = frame.height
            if (matrix.setPolyToPoly(artworkUv, 0, quad, 0, 4)) {
                canvas.save()
                canvas.concat(matrix)
                canvas.clipRect(0f, 0f, frame.width, frame.height)
                scope.drawCroppedCover(snapshot.wallPainter, frame, 1f, mix(landing.imageScale, 1f, rack))
                canvas.restore()
            }
        } else if (bitmap == null || rackUv == null) {
            case.drawPlaceholderFront(canvas)
        } else {
            val frame = cropFrame(target, rack)
            val scale = max(frame.width / bitmap.width, frame.height / bitmap.height) * mix(landing.imageScale, 1f, rack)
            val halfWidth = frame.width / (2f * scale)
            val halfHeight = frame.height / (2f * scale)
            val cx = mix(bitmap.width / 2f, (rackUv[0] + rackUv[4]) / 2f, rack)
            val cy = mix(bitmap.height / 2f, (rackUv[1] + rackUv[5]) / 2f, rack)
            for (corner in 0..3) {
                artworkUv[corner * 2] = cx + if (corner == 0 || corner == 3) -halfWidth else halfWidth
                artworkUv[corner * 2 + 1] = cy + if (corner < 2) -halfHeight else halfHeight
            }
            if (matrix.setPolyToPoly(artworkUv, 0, quad, 0, 4)) {
                path.rewind()
                path.moveTo(quad[0], quad[1])
                for (corner in 1..3) path.lineTo(quad[corner * 2], quad[corner * 2 + 1])
                path.close()
                canvas.save()
                canvas.clipPath(path)
                if (bitmap.hasAlpha()) {
                    basePaint.color = case.tint
                    canvas.drawPath(path, basePaint)
                }
                canvas.drawBitmap(bitmap, matrix, bitmapPaint)
                canvas.restore()
            }
        }
        if (mask > 0f && matrix.setPolyToPoly(unitQuad, 0, quad, 0, 4)) {
            maskPaint.alpha = (mask * 255f).roundToInt()
            canvas.concat(matrix)
            canvas.drawRect(0f, 0f, 1f, 1f, maskPaint)
        }
        canvas.restoreToCount(layer)
    }
}
