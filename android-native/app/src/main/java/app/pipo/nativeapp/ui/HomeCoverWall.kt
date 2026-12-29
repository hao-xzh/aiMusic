package app.pipo.nativeapp.ui

import android.graphics.Matrix
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.coverImageRequest
import app.pipo.nativeapp.runtime.Amp
import coil.compose.AsyncImagePainter
import coil.compose.rememberAsyncImagePainter
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

internal class HomeWallTile(
    val track: NativeTrack, val painter: Painter, val corners: FloatArray,
    val row: Int, val column: Int,
) {
    fun sameCell(other: HomeWallTile) = row == other.row && column == other.column && track.id == other.track.id

    fun raisedBy(pixels: Float): HomeWallTile {
        val raised = corners.copyOf()
        for (i in 1 until raised.size step 2) raised[i] -= pixels
        return HomeWallTile(track, painter, raised, row, column)
    }
}

internal class RaisedSleeve(val tile: HomeWallTile) {
    val lift = Animatable(0f)
}

private val Offset.cellStep get() = IntOffset(x.toInt(), y.toInt())

internal class HomeWallState {
    var entry by mutableStateOf<HomeWallEntry?>(HomeWallEntry(launch = true))
    fun finishEntry(current: HomeWallEntry) {
        if (entry === current) entry = null
    }

    var position by mutableStateOf(Offset.Zero)
    var pressed by mutableStateOf(false)
    var raised by mutableStateOf<RaisedSleeve?>(null)
    var pending by mutableStateOf<HomeWallTile?>(null)
    var departing by mutableStateOf<HomeWallTile?>(null)
    var flight by mutableStateOf<HomeCoverFlight?>(null)
    // Bounds belong to the viewport and survive both palette and recommendation changes.
    var headerBounds by mutableStateOf(Rect.Zero)
    var actionBounds by mutableStateOf(Rect.Zero)
    var miniBounds by mutableStateOf(Rect.Zero)
    var miniAnchor: QueueCoverDepartureAnchor? = null

    fun clearSelection() {
        raised = null
        pending = null
        departing = null
        flight = null
    }
}

internal class HomeWall(
    val state: HomeWallState, val tracks: List<NativeTrack>, val tint: Color, val playerMotion: PlayerExpansionMotion,
) {
    val entry get() = state.entry?.takeIf { tracks.isNotEmpty() }
    var dragging by mutableStateOf(false)
    var preview by mutableStateOf<HomeWallTile?>(null)
    var selected by mutableStateOf<HomeWallTile?>(null)
    var hit: ((Offset) -> HomeWallTile?)? = null
    var displacement: ((Offset, Offset) -> Offset)? = null
    var takeOver: ((Offset) -> Unit)? = null
    private var velocity = Offset.Zero
    private var idleSeconds = 1f
    fun stopGlide() {
        velocity = Offset.Zero
        idleSeconds = 0f
    }
    fun release(point: Offset, speed: Offset) {
        // Convert a short screen-space velocity sample into the tilted wall's own axes.
        val v = (displacement?.invoke(point, point + speed / 60f) ?: Offset.Zero) * 60f
        val magnitude = v.getDistance()
        velocity = if (magnitude.isFinite() && magnitude > .35f) v * .9f else Offset.Zero
    }
    fun tick(seconds: Float) {
        if (velocity != Offset.Zero) {
            // Decay the full release speed along one vector. A small constant friction
            // brings the tail to rest without limiting travel to a number of sleeves.
            val speed = velocity.getDistance()
            val next = ((speed + .4f) * exp(-3.25f * seconds) - .4f).coerceAtLeast(0f)
            val direction = velocity / speed
            advance(direction * ((speed + next) * .5f * seconds))
            if (next == 0f) stopGlide() else velocity = direction * next
        } else {
            idleSeconds = (idleSeconds + seconds).coerceAtMost(1f)
            val ramp = ((idleSeconds - .25f) / .35f).coerceIn(0f, 1f)
            val weight = entry?.scrollWeight ?: (1f - playerMotion.returnAmount)
            if (ramp > 0f && weight > 0f) advance(Offset(seconds * ramp * weight / 9.5f, 0f))
        }
    }
    fun advance(delta: Offset) {
        val count = tracks.size
        if (count == 0) return
        fun wrap(value: Float): Float {
            val next = value % count
            return if (next < 0f) next + count else next
        }
        val next = state.position + delta
        state.position = Offset(wrap(next.x), wrap(next.y))
    }
}

internal val LocalHomeWall = compositionLocalOf<HomeWall?> { null }

private object VinylPlaceholder : Painter() {
    override val intrinsicSize = Size.Unspecified
    override fun DrawScope.onDraw() {
        val side = size.minDimension
        drawRect(Color(0xFF29313A))
        drawCircle(Color(0xFF101319), side * .43f)
        drawCircle(Color(0xFFB9C5CD), side * .12f)
        drawCircle(Color.Black, side * .024f)
    }
}

@Composable
internal fun rememberHomeWall(
    state: HomeWallState, tracks: List<NativeTrack>, cover: String?, playerMotion: PlayerExpansionMotion,
): HomeWall {
    val base = appleMusicPortraitSurfaceColor(useCoverEdgeColors(cover), BrowseBackground)
    return remember(state, tracks, base, playerMotion) {
        HomeWall(state, tracks, Color(0xFF080C14).copy(alpha = .84f).compositeOver(base), playerMotion)
    }
}

// The wall spans the page, mini player and navigation bar.
@Composable
internal fun BrowsePageColumn(
    wall: HomeWall?, visible: Boolean, currentId: String?, playing: Boolean, content: @Composable ColumnScope.() -> Unit,
) {
    val flight = wall?.state?.flight
    // Move one retained display list without changing the measured header and dock bounds.
    val exit = if (flight == null) Modifier else Modifier.drawWithContent {
        translate(top = size.height * flight.progress) { this@drawWithContent.drawContent() }
    }.graphicsLayer()
    Box(Modifier.fillMaxSize().imePadding().then(exit)) {
        if (wall != null) RunHomeWallEntry(wall, visible)
        if (wall != null) key(wall.tracks.isEmpty()) {
            HomeCoverWall(wall, visible, currentId, playing)
        }
        Column(Modifier.fillMaxSize(), content = content)
    }
}

@Composable
private fun HomeCoverWall(scene: HomeWall, visible: Boolean, currentId: String?, playing: Boolean) {
    val state = scene.state
    val owner = LocalLifecycleOwner.current
    val scale = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    var displayed by remember { mutableStateOf(scene.tracks) }
    var flip by remember(scene.tracks) {
        mutableStateOf(if (displayed == scene.tracks) null else SleeveFlip(displayed, scene.tracks))
    }
    val canAnimate = visible && LocalPlayerMotionEnabled.current && scale > 0f
    val running = canAnimate && flip == null && !state.pressed && !scene.dragging && state.raised == null && state.pending == null &&
        state.flight == null && scene.tracks.size > 1
    val rhythm = remember(currentId) { WallRhythm() }
    val hasCurrent = remember(scene.tracks, currentId) { scene.tracks.any { it.id == currentId } }
    val pulsing = canAnimate && playing && hasCurrent
    LaunchedEffect(owner, running, pulsing, rhythm, scene, scale) {
        if (!running && !pulsing) return@LaunchedEffect
        owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var last = withFrameNanos { it }
            while (isActive) {
                val now = withFrameNanos { it }
                val seconds = (now - last).coerceAtMost(64_000_000L) / 1_000_000_000f / scale
                if (running && !state.pressed && !scene.dragging && state.raised == null && state.pending == null) scene.tick(seconds)
                if (pulsing) rhythm.advance(seconds)
                last = now
            }
        }
    }
    val context = LocalContext.current
    val statusBar = WindowInsets.statusBars.getTop(LocalDensity.current)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val layout = remember(constraints, density, scene.tracks.size) {
            with(density) { WallGrid(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat(),
                142.dp.toPx(), 5.dp.toPx(), scene.tracks.size) }
        }
        // Fetch only the projected rows plus the entering sleeves, even for a long continuous queue.
        val step by remember(state) { derivedStateOf { state.position.cellStep } }
        val turn = flip
        val urls = remember(scene, step, layout, turn) {
            listOfNotNull(scene.tracks, turn?.previous).filter { it.isNotEmpty() }.flatMap { tracks ->
                layout.cells.mapNotNull { cell ->
                    tracks[layout.index(cell.row, cell.col, step, tracks.size)].artworkUrl?.takeIf(String::isNotBlank)
                }
            }.distinct()
        }
        val art = urls.associateWith { url ->
            key(url) {
                val request = remember(context, url) { coverImageRequest(context, url, 384) }
                val image = rememberAsyncImagePainter(request, contentScale = ContentScale.Crop)
                (image.state as? AsyncImagePainter.State.Success)?.painter
            }
        }
        val loaded by rememberUpdatedState(art.values.none { it == null })
        val entering = scene.entry != null
        LaunchedEffect(turn, visible, scale, entering) {
            if (turn == null || !visible || entering) return@LaunchedEffect
            if (scale > 0f) {
                withTimeoutOrNull(800L) { snapshotFlow { loaded }.first { it } }
                turn.progress.animateTo(1f, tween(if (turn.cascade) 860 else 540, easing = LinearEasing))
            }
            displayed = scene.tracks
            flip = null
        }
        DisposableEffect(scene, layout, art, turn) {
            scene.displacement = layout::displacement
            scene.takeOver = { point ->
                state.entry?.let { entry ->
                    // Keep the record under the finger fixed as the camera hands off to drag.
                    scene.advance(layout.takeOverDelta(point, entry, state.position))
                    state.finishEntry(entry)
                }
            }
            scene.hit = { point ->
                val raised = state.raised
                val liftedHit = raised?.let {
                    layout.hit(point + Offset(0f, it.lift.value), scene, art, turn)?.takeIf(it.tile::sameCell)
                }
                liftedHit ?: layout.hit(point, scene, art, turn)
            }
            onDispose { scene.hit = null; scene.displacement = null; scene.takeOver = null }
        }
        // Reuse an already recorded sleeve when an adjacent image finishes decoding.
        val direction = LocalLayoutDirection.current
        val sleeves = (art.values.filterNotNull() + VinylPlaceholder).distinct().associateWith { painter ->
            key(painter, layout.side, density, direction) {
                val layer = rememberGraphicsLayer()
                remember(layer) {
                    layer.apply { recordSleeve(painter, layout.side, density, direction) }
                }
            }
        }
        val surface = remember(scene, layout, art, sleeves, step, statusBar, currentId, playing, rhythm, turn) {
            Modifier.fillMaxSize().graphicsLayer()
                .albumSleeves(scene, layout, art, sleeves, step, statusBar, currentId, playing, rhythm, turn)
        }
        Spacer(surface)
    }
}

private class SleeveFlip(val previous: List<NativeTrack>, next: List<NativeTrack>) {
    val progress = Animatable(0f)
    val cascade = previous.size != next.size || previous.indices.count { previous[it].id != next[it].id } > 1

    fun phase(row: Int, column: Int): Float {
        val delay = if (cascade) ((row * 2 + column + 2) * .014f).coerceIn(0f, .32f) else 0f
        val t = ((progress.value - delay) / if (cascade) .68f else 1f).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}

// Project and hit-test with one transform. A repeated sleeve is identified by its physical cell,
// not the artwork URL: different songs on an album frequently share that URL.
private class WallCell(val row: Int, val col: Int, val origin: Offset)

private class WallGrid(val width: Float, val height: Float, maxPitch: Float, gap: Float, val count: Int) {
    val pitch = minOf(width / 3.35f, maxPitch).coerceAtLeast(1f)
    val side = (pitch - gap).roundToInt().coerceAtLeast(1)
    val plane = Matrix().apply {
        setPolyToPoly(
            floatArrayOf(0f, 0f, width, 0f, width, height, 0f, height), 0,
            floatArrayOf(width * .055f, 0f, width * .945f, 0f, width * 1.035f, height, -width * .035f, height), 0, 4,
        )
        postRotate(13f, width / 2, height / 2)
    }
    private val inverse = Matrix().also { plane.invert(it) }
    val middleRow = floatArrayOf(width / 2f, height / 2f).also { inverse.mapPoints(it) }
        .let { floor(it[1] / pitch + .18f).toInt() }
    val liftHeight = minOf(gap * 1.35f, pitch * .065f)
    fun takeOverDelta(point: Offset, entry: HomeWallEntry, position: Offset): Offset {
        val camera = Matrix()
        entry.transform(camera, width, height, pitch)
        val undo = Matrix()
        if (!camera.invert(undo)) return Offset.Zero
        val xy = floatArrayOf(point.x, point.y, point.x, point.y)
        undo.mapPoints(xy, 0, xy, 0, 1)
        inverse.mapPoints(xy)
        val row = floor(xy[1] / pitch + (position.y - position.y.toInt()) + .18f).toInt()
        val lift = if (entry.launch) entry.lift(row, middleRow, liftHeight) else 0f
        return Offset(xy[0] - xy[2], xy[1] + lift - xy[3]) / pitch
    }
    private val bounds = android.graphics.RectF(0f, 0f, width, height).also { inverse.mapRect(it) }
    // A cell only needs artwork if some part of its sweep can reach the viewport during this step.
    val cells = buildList<WallCell> {
        val sweep = android.graphics.RectF()
        val viewport = android.graphics.RectF(0f, 0f, width, height)
        for (row in floor(bounds.top / pitch).toInt() - 1..ceil(bounds.bottom / pitch).toInt() + 2) {
            val y = top(row)
            for (col in floor(bounds.left / pitch).toInt() - 1..ceil(bounds.right / pitch).toInt() + 1) {
                val x = col * pitch
                sweep.set(x - pitch, y - pitch, x + side, y + pitch)
                plane.mapRect(sweep)
                if (android.graphics.RectF.intersects(sweep, viewport)) add(WallCell(row, col, Offset(x, y)))
            }
        }
    }
    val origin = Offset(cells.minOfOrNull { it.origin.x } ?: 0f, cells.minOfOrNull { it.origin.y } ?: 0f)
    val layerSize = IntSize(
        ceil((cells.maxOfOrNull { it.origin.x } ?: 0f) + pitch - origin.x).toInt(),
        ceil((cells.maxOfOrNull { it.origin.y } ?: 0f) + pitch - origin.y).toInt(),
    )
    private val stride = ceil(width / pitch).toInt()
    fun index(row: Int, col: Int, step: IntOffset, total: Int = count): Int {
        val spacing = if (stride % total == 0) stride + 1 else stride
        return Math.floorMod((row - 1 + step.y) * spacing + col + step.x, total)
    }
    fun top(row: Int) = (row - .18f) * pitch
    private val dragPoints = FloatArray(4)
    fun displacement(from: Offset, to: Offset): Offset {
        dragPoints[0] = from.x
        dragPoints[1] = from.y
        dragPoints[2] = to.x
        dragPoints[3] = to.y
        inverse.mapPoints(dragPoints)
        return Offset(dragPoints[0] - dragPoints[2], dragPoints[1] - dragPoints[3]) / pitch
    }

    fun hit(point: Offset, scene: HomeWall, art: Map<String, Painter?>, turn: SleeveFlip?): HomeWallTile? {
        if (scene.tracks.isEmpty()) return null
        val xy = floatArrayOf(point.x, point.y)
        inverse.mapPoints(xy)
        val offset = scene.state.position
        val step = offset.cellStep
        val dx = (offset.x - step.x) * pitch
        val dy = (offset.y - step.y) * pitch
        val col = floor((xy[0] + dx) / pitch).toInt()
        val row = floor((xy[1] + dy) / pitch + .18f).toInt()
        val x = col * pitch - dx
        val y = top(row) - dy
        if (xy[0] > x + side || xy[1] > y + side) return null
        val corners = floatArrayOf(x, y, x + side, y, x + side, y + side, x, y + side)
        plane.mapPoints(corners)
        val track = scene.tracks[index(row, col, step)]
        if (turn != null && turn.previous[index(row, col, step, turn.previous.size)].id != track.id &&
            turn.phase(row, col) < .95f) return null
        return HomeWallTile(track, art[track.artworkUrl] ?: VinylPlaceholder, corners, row, col)
    }
}

/** Share the wall clock. Streams without a PCM meter still have a moving playback marker. */
private class WallRhythm {
    private var phase by mutableFloatStateOf(0f)
    private var energy by mutableFloatStateOf(0f)
    private val rates = intArrayOf(6, 8, 5, 7, 9)

    fun advance(seconds: Float) {
        phase = (phase + seconds * (PI.toFloat() / 2f)) % (2f * PI.toFloat())
        val target = (Amp.flow.value * 4f).takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val response = if (target > energy) 24f else 7f
        energy += (target - energy) * (seconds * response).coerceAtMost(1f)
    }

    fun height(index: Int): Float {
        val pulse = .5f + .5f * sin(phase * rates[index] + index * 1.7f)
        return .14f + (.58f * pulse + .28f * energy) * (1f - .12f * abs(index - 2))
    }
}

private fun GraphicsLayer.recordSleeve(
    painter: Painter, side: Int, layerDensity: Density, layerDirection: androidx.compose.ui.unit.LayoutDirection,
) = with(layerDensity) {
    val face = Size(side.toFloat(), side.toFloat())
    val depth = 2.dp.toPx()
    val radius = CornerRadius(6.dp.toPx())
    val outline = Path().apply { addRoundRect(RoundRect(Rect(Offset.Zero, face), radius)) }
    val sheen = Brush.linearGradient(
        0f to Color.White.copy(alpha = .20f), .45f to Color.Transparent, 1f to Color.Black.copy(alpha = .15f),
        end = Offset(face.width, face.height),
    )
    val rim = Stroke(.65.dp.toPx())
    record(layerDensity, layerDirection, IntSize(side, side + ceil(depth * 2).toInt())) {
        drawRoundRect(Color.Black.copy(alpha = .50f), Offset(0f, depth * 2), face, radius)
        drawRoundRect(Color(0xFF282528), Offset(0f, depth), face, radius)
        clipPath(outline) {
            val source = painter.intrinsicSize
            val crop = if (source.isSpecified && source.minDimension > 0f) {
                source * (side / source.minDimension)
            } else face
            translate((side - crop.width) / 2, (side - crop.height) / 2) {
                with(painter) { draw(crop) }
            }
            drawRect(sheen, size = face)
            drawRoundRect(Color.White.copy(alpha = .46f), size = face, cornerRadius = radius, style = rim)
        }
    }
}

private fun Modifier.albumSleeves(
    scene: HomeWall, grid: WallGrid, art: Map<String, Painter?>, artwork: Map<Painter, GraphicsLayer>,
    step: IntOffset, statusBar: Int, currentId: String?, playing: Boolean, rhythm: WallRhythm, turn: SleeveFlip?,
) = drawWithCache {
    if (size.isEmpty()) return@drawWithCache onDrawBehind { }
    val height = size.height
    // A nested GraphicsLayer must not use its own mutable CanvasDrawScope as its density.
    val layerDensity = Density(density, fontScale)
    val layerDirection = layoutDirection
    val side = grid.side
    val face = Size(side.toFloat(), side.toFloat())
    val depth = 2.dp.toPx()
    val radius = CornerRadius(6.dp.toPx())
    fun trackAt(cell: WallCell, tracks: List<NativeTrack>): NativeTrack? = if (tracks.isEmpty()) null
        else tracks[grid.index(cell.row, cell.col, step, tracks.size)]
    fun layerFor(track: NativeTrack?) = artwork.getValue(art[track?.artworkUrl] ?: VinylPlaceholder)
    val (changing, steady) = grid.cells.partition { cell ->
        turn != null && trackAt(cell, turn.previous)?.id != trackAt(cell, scene.tracks)?.id
    }
    val current = if (currentId == null) emptyList() else steady.filter { trackAt(it, scene.tracks)?.id == currentId }
    val rows = steady.groupBy { it.row }
    val camera = Matrix()
    val vignette = Brush.radialGradient(
        colors = listOf(Color.Transparent, Color.Black.copy(alpha = .48f)),
        center = size.center, radius = size.maxDimension * .58f,
    )
    // Reuse the stationary faces until either axis crosses a cell boundary.
    val plane = obtainGraphicsLayer().apply {
        record(layerDensity, layerDirection, grid.layerSize) {
            for (cell in steady) {
                val local = cell.origin - grid.origin
                translate(local.x, local.y) { drawLayer(layerFor(trackAt(cell, scene.tracks))) }
            }
        }
    }
    val canBlur = Build.VERSION.SDK_INT >= 31
    val ratio = 1f / (if (canBlur) 2.dp else 10.dp).toPx()
    val glass = obtainGraphicsLayer().apply {
        compositingStrategy = androidx.compose.ui.graphics.layer.CompositingStrategy.Offscreen
        if (canBlur) {
            val blur = 10.dp.toPx() * ratio
            renderEffect = BlurEffect(blur, blur, TileMode.Clamp)
        }
    }
    val headerEnd = maxOf(scene.state.headerBounds.bottom, statusBar + 56.dp.toPx())
    val fadeEnd = headerEnd + 56.dp.toPx()
    val shade = Brush.verticalGradient(
        0f to Color.Black.copy(alpha = .65f), headerEnd / fadeEnd to Color.Black.copy(alpha = .50f),
        1f to Color.Transparent, endY = fadeEnd,
    )
    val controlsTop = scene.state.actionBounds.takeUnless { it.isEmpty }?.top ?: (height - 150.dp.toPx())
    val bottom = Brush.verticalGradient(
        0f to Color.Transparent, .32f to Color.Black.copy(alpha = .54f), 1f to Color.Black.copy(alpha = .78f),
        startY = controlsTop - 76.dp.toPx(), endY = height,
    )
    val badgeSize = Size(28.dp.toPx(), 22.dp.toPx())
    val inset = 6.dp.toPx()
    val badgeOrigin = Offset(inset, face.height - inset - badgeSize.height)
    val badgeCenter = badgeOrigin + badgeSize.center
    val badgeRadius = CornerRadius(7.dp.toPx())
    val barWidth = 2.2.dp.toPx()
    val barReach = 6.5.dp.toPx()
    val barX = FloatArray(5) { badgeCenter.x + (it - 2) * 4.dp.toPx() }
    val resting = floatArrayOf(.18f, .45f, .72f, .38f, .18f)
    val glassRadius = PipoDimens.SurfaceCornerDp.toPx()
    val glassBleed = 20.dp.toPx()
    val selectedRim = Stroke(2.dp.toPx())
    val tilt = Matrix()
    val projection = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    val panel = scene.state.miniBounds
    val sample = panel.inflate(glassBleed)
    val softSize = IntSize(ceil(sample.width * ratio).toInt(), ceil(sample.height * ratio).toInt())
    val sheet = Path().apply {
        if (!panel.isEmpty) addRoundRect(RoundRect(panel, CornerRadius(glassRadius)))
    }
    var lastSample = Offset.Zero
    var lastSampleTurn = -1
    var lastCameraStep = -1
    val sampleStep = 1f / ratio
    fun DrawScope.drawBadge() {
        drawRoundRect(Color.Black.copy(alpha = .62f), badgeOrigin, badgeSize, badgeRadius)
        for (i in barX.indices) {
            val h = barReach * if (playing) rhythm.height(i) else resting[i]
            drawLine(Color.White, Offset(barX[i], badgeCenter.y - h),
                Offset(barX[i], badgeCenter.y + h), barWidth, StrokeCap.Round)
        }
    }

    fun DrawScope.drawPlane(scroll: Offset, details: Boolean) {
        val native = drawContext.canvas.nativeCanvas
        val restore = native.save()
        val entry = scene.entry
        val returning = scene.playerMotion.returnAmount
        if (entry != null) {
            entry.transform(camera, grid.width, grid.height, grid.pitch)
            native.concat(camera)
        } else if (returning > 0f) {
            val zoom = 1f + .06f * returning
            native.scale(zoom, zoom, grid.width / 2f, grid.height / 2f)
        }
        native.concat(grid.plane)
        native.translate(-scroll.x, -scroll.y)
        val wave = entry?.takeIf { it.launch && it.elapsed in 260f..580f && turn == null }
        if (wave == null) {
            translate(grid.origin.x, grid.origin.y) { drawLayer(plane) }
        } else {
            // Only the short wave needs row offsets. Reuse the already recorded sleeve layers.
            for ((row, cells) in rows) {
                val lift = wave.lift(row, grid.middleRow, grid.liftHeight)
                translate(top = grid.top(row) - lift) {
                    for (cell in cells) {
                        translate(left = cell.origin.x) { drawLayer(layerFor(trackAt(cell, scene.tracks))) }
                    }
                }
            }
        }
        val departure = scene.state.departing
        val raised = scene.state.raised?.takeIf { details && departure == null }
        val focus = scene.preview
        if (details) {
            for (cell in current) {
                val lift = wave?.lift(cell.row, grid.middleRow, grid.liftHeight) ?: 0f
                translate(cell.origin.x, cell.origin.y - lift) { drawBadge() }
            }
        }
        if (turn != null) for (cell in changing) {
            val phase = turn.phase(cell.row, cell.col)
            val track = trackAt(cell, if (phase < .5f) turn.previous else scene.tracks)
            translate(cell.origin.x, cell.origin.y) {
                val rotating = phase > 0f && phase < 1f
                if (rotating) {
                    val angle = PI * (if (phase < .5f) phase else phase - 1f)
                    projection[0] = cos(angle).toFloat().coerceAtLeast(.008f)
                    projection[6] = sin(angle).toFloat() / (side * 2.6f)
                    tilt.setValues(projection)
                    tilt.preTranslate(-side / 2f, -side / 2f)
                    tilt.postTranslate(side / 2f, side / 2f)
                    native.save()
                    native.concat(tilt)
                }
                drawLayer(layerFor(track))
                if (rotating) drawRoundRect(Color.Black, size = face, cornerRadius = radius,
                    alpha = (1f - abs(projection[0])) * .48f)
                if (details && currentId != null && track?.id == currentId) drawBadge()
                if (rotating) native.restore()
            }
        }
        if (details && focus != null) {
            drawRoundRect(Color.White, Offset(focus.column * grid.pitch, grid.top(focus.row)), face, radius, style = selectedRim)
        }
        val vacant = departure ?: raised?.tile
        if (vacant != null) {
            drawRect(scene.tint, Offset(vacant.column * grid.pitch, grid.top(vacant.row)),
                Size(face.width, face.height + depth * 2f))
        }
        native.restoreToCount(restore)
        if (raised != null) {
            val tile = raised.tile
            val lift = raised.lift.value
            val saved = native.save()
            // Lift in screen space, then apply the very same perspective as the printed wall.
            native.translate(0f, -lift)
            native.concat(grid.plane)
            native.translate(tile.column * grid.pitch - scroll.x, grid.top(tile.row) - scroll.y)
            drawRoundRect(Color.Black.copy(alpha = .58f), Offset(0f, lift * .72f + depth), face, radius)
            drawLayer(layerFor(tile.track))
            if (tile.track.id == currentId) drawBadge()
            native.restoreToCount(saved)
        }
    }
    onDrawBehind {
        val position = scene.state.position
        // A drag can wrap before the next cell display list is recorded. Keep drawing the
        // adjacent cells of the current list for that frame instead of jumping a full cycle.
        fun relative(value: Float, base: Int): Float {
            val delta = value - base
            return when {
                grid.count > 1 && base == 0 && value > grid.count - .5f -> delta - grid.count
                grid.count > 1 && base == grid.count - 1 && value < .5f -> delta + grid.count
                else -> delta
            }.coerceIn(-.5f, 1.5f)
        }
        val scroll = Offset(relative(position.x, step.x), relative(position.y, step.y)) * grid.pitch
        drawRect(scene.tint)
        drawPlane(scroll, details = true)
        val entry = scene.entry
        val returning = scene.playerMotion.returnAmount
        if (entry?.launch == true && entry.elapsed < 520f) drawRect(vignette, alpha = entry.remaining)
        if (returning > 0f) drawRect(Color.Black, alpha = .18f * returning)
        drawRect(shade)
        drawRect(bottom)
        if (!panel.isEmpty) {
            // Refresh the low-resolution sample only after a texel of motion, not on every
            // display refresh or equalizer tick. The dock's foreground stays at full resolution.
            val turnStep = ((turn?.progress?.value ?: 1f) * 20f).toInt()
            val cameraStep = if (entry != null) 1 + (entry.elapsed / 40f).toInt() else -(returning * 10f).toInt()
            if ((scroll - lastSample).getDistanceSquared() >= sampleStep * sampleStep ||
                turnStep != lastSampleTurn || cameraStep != lastCameraStep) {
                glass.record(layerDensity, layerDirection, softSize) {
                    drawRect(scene.tint)
                    scale(ratio, ratio, pivot = Offset.Zero) {
                        translate(-sample.left, -sample.top) { drawPlane(scroll, details = false) }
                    }
                }
                lastSample = scroll
                lastSampleTurn = turnStep
                lastCameraStep = cameraStep
            }
            glass.alpha = scene.state.entry?.chrome(520) ?: 1f
            clipPath(sheet) {
                translate(sample.left, sample.top) {
                    scale(1f / ratio, 1f / ratio, pivot = Offset.Zero) { drawLayer(glass) }
                }
            }
        }
    }
}
