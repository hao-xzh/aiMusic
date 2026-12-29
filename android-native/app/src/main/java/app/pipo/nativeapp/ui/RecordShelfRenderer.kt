package app.pipo.nativeapp.ui

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.LightingColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.core.graphics.drawable.toBitmap
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.coverImageRequest
import coil.Coil
import coil.request.SuccessResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

private const val ShelfRadius = 5
private const val ShelfWindowShift = 2
// Distance between the vertical spines, measured in cover heights.
internal const val ShelfSlotSpacing = 0.28f
internal const val ShelfPortraitOpenGap = 1.09f
private const val ShelfStandingTurnReach = 3f
internal const val ShelfStandingTurn = 8f
private const val ShelfCoverWidthFraction = 0.38f
private fun shelfCoverSize(width: Float, height: Float) = min(width * ShelfCoverWidthFraction, height * 0.82f)
internal fun recordShelfDragDistance(width: Float, height: Float) =
    (shelfCoverSize(width, height) * ShelfSlotSpacing).coerceAtLeast(1f)
private const val ShelfMaxWindowRadius = 24
private const val ShelfTextureSize = 512
internal const val ShelfCameraDistance = 2.9856406f
private const val ShelfShadowReach = 1.2f
private val ShelfHalfFovTangent = tan(PI.toFloat() / 12f)
private val ShelfRadiansPerDegree = PI.toFloat() / 180f

// The source declares this value without a confirmed unit. Here it is explicitly
// a reconstruction parameter expressed as a fraction of this implementation's cover edge.
internal const val ShelfThicknessRatio = 0.045454545f
private const val ShelfOpenThicknessRatio = 0.078f
private val ShelfNeutralColor = AndroidColor.rgb(40, 49, 61)

internal class RecordShelfCapture {
    // Touch events sample the last painted frame, including interrupted selections.
    var visibleOpening = 0f
    var albumAt: ((Offset, Float) -> Int?)? = null
    var expandedSnapshot: ((Int) -> RecordShelfCoverSnapshot?)? by mutableStateOf(null)
    var artworkTint: ((Int) -> Int?)? by mutableStateOf(null)
    var coordinates: LayoutCoordinates? by mutableStateOf(null)
}

/** Artwork is borrowed from the shelf/Coil cache. */
internal data class RecordShelfCoverSnapshot(
    val case: RecordShelfFlightCase,
    val artwork: Bitmap?,
    val artworkUv: FloatArray?,
    val artworkColors: EdgeColors?,
    val wallPainter: Painter? = null,
)

/** Open the same case as the shelf, starting exactly on the wall's projected sleeve. */
internal fun homeShelfSnapshot(tile: HomeWallTile): RecordShelfCoverSnapshot {
    val corners = tile.corners
    val edge = kotlin.math.hypot(corners[2] - corners[0], corners[3] - corners[1]).coerceAtLeast(1f)
    val width = edge / ShelfCoverWidthFraction
    val case = ShelfScene().expandedCase(
        ShelfAlbum(0, tile.track.id, tile.track), 0f, 1f, 1f, width, width * .56f,
        landscape = false, wallCorners = corners,
    ) { null }
    return RecordShelfCoverSnapshot(case, null, null, null, wallPainter = tile.painter)
}

internal interface RecordShelfFlightCase {
    /** Clockwise from the top left, in the overlay Canvas's local pixels. */
    val frontQuad: FloatArray
    val tint: Int
    /** Used until the shelf has decoded the selected artwork. */
    var fallbackTint: Int?

    /** The flat rect and both origins are in window pixels. */
    fun project(flat: ComposeRect, stageOrigin: Offset, rootOrigin: Offset, rack: Float)
    fun drawSides(canvas: AndroidCanvas)
    fun drawPlaceholderFront(canvas: AndroidCanvas)
}

/** A perspective-projected shelf; its parent owns browsing and playback state. */
@Composable
internal fun RecordShelfCanvas(
    tracks: List<NativeTrack>,
    albumKeys: List<String>,
    expansion: Transition<String?>,
    position: () -> Float,
    capture: RecordShelfCapture,
    hiddenAlbumIndex: Int? = null,
    landscape: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val currentPosition by rememberUpdatedState(position)
    val currentAlbumKeys by rememberUpdatedState(albumKeys)
    val lastIndex = tracks.lastIndex.coerceAtLeast(0)
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val windowRadius = remember(viewport) {
        if (viewport.height <= 0) ShelfRadius else {
            val slotWidth = recordShelfDragDistance(viewport.width.toFloat(), viewport.height.toFloat())
            // Keep room for projected edges and let the viewport move inside the window.
            (ceil(viewport.width * 0.5f / slotWidth).toInt() + ShelfWindowShift + 2)
                .coerceIn(ShelfRadius, ShelfMaxWindowRadius)
        }
    }
    var windowCenter by remember(tracks.size) {
        mutableIntStateOf(shelfPosition(position(), lastIndex).roundToInt())
    }
    LaunchedEffect(tracks.size) {
        snapshotFlow { shelfPosition(currentPosition(), lastIndex).roundToInt() }
            .collect { if (abs(windowCenter - it) >= ShelfWindowShift) windowCenter = it }
    }
    val first = (windowCenter - windowRadius).coerceAtLeast(0)
    val last = (windowCenter + windowRadius).coerceAtMost(tracks.lastIndex)
    val albums = (first..last).map { index ->
        val track = tracks[index]
        val queueKey = albumKeys[index]
        key(queueKey) { remember(index, track) { ShelfAlbum(index, queueKey, track) } }
    }
    val openings = albums.map { album ->
        key(album.queueKey) {
            expansion.animateFloat(transitionSpec = { tween(360) }, label = "recordShelfAlbumOpening") {
                if (it == album.queueKey) 1f else 0f
            }
        }
    }
    val textures = remember { mutableStateMapOf<String, ShelfTexture?>() }
    val decodeSlots = remember { Semaphore(2) }
    val retainedArtworkUrls = remember(albums) { albums.mapNotNullTo(mutableSetOf()) { it.artworkUrl } }
    val artworkUrls = remember(albums, windowCenter, windowRadius) {
        val artworkRadius = (windowRadius - 2).coerceAtLeast(ShelfRadius)
        albums.filter { abs(it.index - windowCenter) <= artworkRadius }
            .sortedBy { abs(it.index - windowCenter) }
            .mapNotNull { it.artworkUrl }
            .distinct()
    }
    LaunchedEffect(retainedArtworkUrls) {
        textures.keys.toList().forEach { if (it !in retainedArtworkUrls) textures.remove(it) }
    }
    artworkUrls.forEachIndexed { index, url ->
        key(url) {
            LaunchedEffect(context, url) {
                if (textures.containsKey(url)) return@LaunchedEffect
                // Fast swipes cancel peripheral jobs before starting their request.
                if (index >= 3) delay(120L)
                val texture = decodeSlots.withPermit {
                    try {
                        val request = coverImageRequest(context, url, ShelfTextureSize)
                            .newBuilder().allowHardware(false).build()
                        val result = Coil.imageLoader(context).execute(request) as? SuccessResult
                        result?.drawable?.let { withContext(Dispatchers.Default) { shelfTexture(it) } }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        null
                    }
                }
                textures[url] = texture
            }
        }
    }

    val scene = remember { ShelfScene() }
    val albumAt = remember(scene) {
        { point: Offset, tolerance: Float ->
            scene.hitTest(point.x, point.y, tolerance)?.takeIf { currentAlbumKeys.getOrNull(it.index) == it.queueKey }?.index
        }
    }
    DisposableEffect(capture, albumAt) {
        capture.albumAt = albumAt
        onDispose { if (capture.albumAt === albumAt) capture.albumAt = null }
    }
    val currentAlbums by rememberUpdatedState(albums)
    val currentOpenings by rememberUpdatedState(openings)
    val currentLandscape by rememberUpdatedState(landscape)
    // Build from the settled pose, even if the last display list still contains the edge-on case.
    val captureExpanded = remember(scene) {
        fun(index: Int): RecordShelfCoverSnapshot? {
            val size = viewport
            val current = currentPosition()
            if (size.width <= 0 || size.height <= 0 || !current.isFinite() || abs(current - index) > 0.001f) return null
            val albums = currentAlbums
            val slot = index - (albums.firstOrNull()?.index ?: return null)
            val album = albums.getOrNull(slot)?.takeIf { it.index == index } ?: return null
            val openings = currentOpenings
            val opening = openings.getOrNull(slot)?.value ?: return null
            if (opening < 1f) return null
            val artworkUrl = album.artworkUrl
            val rackOpening = shelfRackOpening(albums, openings, current)
            val texture = artworkUrl?.let { textures[it] }
            val case = scene.expandedCase(
                album, album.index - current, opening, rackOpening,
                size.width.toFloat(), size.height.toFloat(), currentLandscape,
            ) {
                if (artworkUrl == null) null else textures[artworkUrl]
            }
            return RecordShelfCoverSnapshot(case, texture?.front, texture?.frontUv, texture?.colors)
        }
    }
    val captureArtworkTint = remember {
        fun(index: Int): Int? {
            val albums = currentAlbums
            val album = albums.getOrNull(index - (albums.firstOrNull()?.index ?: return null))
            return album?.artworkUrl?.let { textures[it]?.tint }
        }
    }
    DisposableEffect(capture, captureExpanded, captureArtworkTint) {
        capture.expandedSnapshot = captureExpanded
        capture.artworkTint = captureArtworkTint
        onDispose {
            if (capture.expandedSnapshot === captureExpanded) capture.expandedSnapshot = null
            if (capture.artworkTint === captureArtworkTint) capture.artworkTint = null
        }
    }
    Canvas(
        modifier = modifier.onSizeChanged { viewport = it }.clipToBounds(),
    ) {
        capture.visibleOpening = scene.draw(
            canvas = drawContext.canvas.nativeCanvas,
            width = size.width,
            height = size.height,
            albums = albums,
            textures = textures,
            position = currentPosition().takeIf { it.isFinite() }
                ?.coerceIn(-0.45f, lastIndex + 0.45f) ?: 0f,
            hiddenAlbumIndex = hiddenAlbumIndex,
            landscape = landscape,
            openings = openings,
        )
    }
}

private fun shelfPosition(value: Float, lastIndex: Int): Float =
    if (value.isFinite()) value.coerceIn(0f, lastIndex.toFloat()) else 0f

private fun shelfRackOpening(albums: List<ShelfAlbum>, openings: List<State<Float>>, position: Float): Float {
    var rackOpening = 0f
    openings.forEachIndexed { slot, opening ->
        rackOpening += opening.value * (1f - shelfDistanceEase(albums[slot].index - position))
    }
    return rackOpening.coerceIn(0f, 1f)
}

private class ShelfAlbum(val index: Int, val queueKey: String, track: NativeTrack) {
    val artworkUrl = track.artworkUrl?.takeUnless { it.isBlank() }
    val title by lazy { shelfLabel(track.title, 19f, 216f) }
    val artist by lazy { shelfLabel(track.artist, 11f, 216f) }
    val spineLabel by lazy {
        val label = when {
            track.title.isBlank() -> track.artist.takeIf { it.isNotBlank() }.orEmpty()
            track.artist.isBlank() -> track.title
            else -> "${track.title}  ·  ${track.artist}"
        }
        shelfLabel(label, 16f, 460f)
    }
}

private val ShelfTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

private fun shelfLabel(label: String, size: Float, width: Float): String {
    val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = ShelfTypeface
        textSize = size
    }
    return TextUtils.ellipsize(label, paint, width, TextUtils.TruncateAt.END).toString()
}

private class ShelfTexture(val front: Bitmap, val colors: EdgeColors, val tint: Int) {
    val edge = min(front.width, front.height)
    private val left = (front.width - edge) / 2
    private val top = (front.height - edge) / 2
    val crop = Rect(left, top, left + edge, top + edge)
    val destination = RectF(crop)
    val frontUv = shelfRectangle(crop.left.toFloat(), crop.top.toFloat(), crop.right.toFloat(), crop.bottom.toFloat())
}

private fun shelfTexture(drawable: Drawable): ShelfTexture {
    val front = (drawable as? BitmapDrawable)?.bitmap ?: run {
        val width = drawable.intrinsicWidth.coerceAtLeast(1)
        val height = drawable.intrinsicHeight.coerceAtLeast(1)
        val scale = min(1f, ShelfTextureSize.toFloat() / maxOf(width, height))
        drawable.toBitmap(
            (width * scale).roundToInt().coerceAtLeast(1),
            (height * scale).roundToInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
    }
    val colors = sampleCoverColors(front)
    val squareColors = colors.forCoverCrop(aspectRatio = 1f)
    val tint = rgbToColor(squareColors.ambient, fallback = Color(ShelfNeutralColor)).toArgb()
    return ShelfTexture(front, colors, tint)
}

private fun shelfRectangle(left: Float, top: Float, right: Float, bottom: Float) =
    floatArrayOf(left, top, right, top, right, bottom, left, bottom)

private enum class ShelfSurface { Front, Spine, Edge, Back }

private class ShelfFace(val geometry: ShelfGeometry, val surface: ShelfSurface, val vertices: IntArray) {
    val quad = FloatArray(8)
    var depth = 0f
    // Across either narrow face, U always runs from the back of the case to the cover.
    val rimUv = if (surface == ShelfSurface.Spine || surface == ShelfSurface.Edge) FloatArray(8).also { uv ->
        vertices.forEachIndexed { index, vertex ->
            val corner = vertex % 4
            val farEnd = if (surface == ShelfSurface.Spine) corner >= 2 else corner == 1 || corner == 2
            uv[index * 2] = if (vertex < 4) 1f else 0f
            uv[index * 2 + 1] = if (farEnd) 1f else 0f
        }
    } else null

    fun readProjection(): Float {
        var depthSum = 0f
        for (corner in 0..3) {
            val vertex = vertices[corner]
            quad[corner * 2] = geometry.projected[vertex * 2]
            quad[corner * 2 + 1] = geometry.projected[vertex * 2 + 1]
            depthSum += geometry.depth[vertex]
        }
        depth = depthSum / 4f
        return (quad[2] - quad[0]) * (quad[5] - quad[1]) - (quad[3] - quad[1]) * (quad[4] - quad[0]) +
            (quad[4] - quad[0]) * (quad[7] - quad[1]) - (quad[5] - quad[1]) * (quad[6] - quad[0])
    }
}

private class ShelfGeometry(val pose: ShelfPose = ShelfPose()) {
    val projected = FloatArray(16)
    val depth = FloatArray(8)
    lateinit var album: ShelfAlbum
    var texture: ShelfTexture? = null
    var fallbackTint: Int? = null
    val tint: Int get() = texture?.tint ?: fallbackTint ?: ShelfNeutralColor
    var distance = 0f
    var openingWeight = 0f
    val faces = arrayOf(
        ShelfFace(this, ShelfSurface.Front, intArrayOf(0, 1, 2, 3)),
        ShelfFace(this, ShelfSurface.Spine, intArrayOf(4, 0, 3, 7)),
        ShelfFace(this, ShelfSurface.Spine, intArrayOf(1, 5, 6, 2)),
        ShelfFace(this, ShelfSurface.Edge, intArrayOf(4, 5, 1, 0)),
        ShelfFace(this, ShelfSurface.Edge, intArrayOf(3, 2, 6, 7)),
        ShelfFace(this, ShelfSurface.Back, intArrayOf(5, 4, 7, 6)),
    )
}

private data class ShelfPose(
    var yaw: Float = 0f,
    var yawCos: Float = 1f,
    var yawSin: Float = 0f,
    var pitch: Float = 0f,
    var roll: Float = 0f,
    var half: Float = 0f,
    var thickness: Float = 0f,
    var centerX: Float = 0f,
    var centerY: Float = 0f,
    var centerZ: Float = 0f,
) {
    fun project(
        geometry: ShelfGeometry,
        focal: Float,
        width: Float,
        height: Float,
        tilt: Float = 1f,
    ): Boolean {
        val cy = if (tilt == 1f) yawCos else cos(yaw * tilt)
        val sy = if (tilt == 1f) yawSin else sin(yaw * tilt)
        val cx = if (pitch > 0f) cos(pitch * tilt) else 1f
        val sx = if (pitch > 0f) sin(pitch * tilt) else 0f
        val cz = if (pitch > 0f) cos(roll * tilt) else 1f
        val sz = if (pitch > 0f) sin(roll * tilt) else 0f
        var left = Float.POSITIVE_INFINITY
        var right = Float.NEGATIVE_INFINITY
        for (vertex in 0..7) {
            val corner = vertex % 4
            val x = if (corner == 0 || corner == 3) -half else half
            val y = if (corner < 2) -half else half
            val z = if (vertex < 4) thickness else -thickness
            val pitchedY = y * cx - z * sx
            val pitchedZ = y * sx + z * cx
            val yawedX = x * cy + pitchedZ * sy
            val worldX = yawedX * cz - pitchedY * sz + centerX
            val worldY = yawedX * sz + pitchedY * cz + centerY
            val rotatedZ = -x * sy + pitchedZ * cy
            // Recede toward an orthographic view as the case turns flat so the
            // spine can still be seen at a shallow yaw.
            val perspective = focal / (ShelfCameraDistance - (rotatedZ * tilt + centerZ))
            val screenX = width / 2f + worldX * perspective
            geometry.projected[vertex * 2] = screenX
            geometry.projected[vertex * 2 + 1] = height / 2f + worldY * perspective
            geometry.depth[vertex] = rotatedZ + centerZ
            left = minOf(left, screenX)
            right = maxOf(right, screenX)
        }
        return left < width && right > 0f
    }
}

/** Reuses geometry, matrices and paints across frames. */
private class ShelfScene {
    private val objects = ArrayList<ShelfGeometry>(ShelfRadius * 2 + 1)
    private val faces = ArrayList<ShelfFace>((ShelfRadius * 2 + 1) * 3)
    private val faceDepthOrder = Comparator<ShelfFace> { a, b ->
        val slotOrder = b.geometry.distance.compareTo(a.geometry.distance)
        if (slotOrder == 0) a.depth.compareTo(b.depth) else slotOrder
    }
    private val path = Path()
    private val matrix = Matrix()
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, 1f, 0f,
            intArrayOf(0x77000000, 0x35000000, 0x09000000, 0x18FFFFFF, 0x54000000, 0x8CFFFFFF.toInt()),
            floatArrayOf(0f, 0.12f, 0.32f, 0.78f, 0.90f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x30000000 }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = ShelfTypeface }
    private val frontFilters = Array<LightingColorFilter?>(28) { shade ->
        if (shade == 0) null else LightingColorFilter(shadeColor(AndroidColor.WHITE, shade), 0)
    }
    private val placeholderUv = shelfRectangle(0f, 0f, 256f, 256f)
    private val spineUv = shelfRectangle(0f, 0f, 32f, ShelfTextureSize.toFloat())
    private var stageWidth = 0f
    private var stageHeight = 0f
    private var coverPixels = 0f
    private var hiddenAlbumIndex: Int? = null

    fun draw(
        canvas: AndroidCanvas,
        width: Float,
        height: Float,
        albums: List<ShelfAlbum>,
        textures: Map<String, ShelfTexture?>,
        position: Float,
        hiddenAlbumIndex: Int?,
        landscape: Boolean,
        openings: List<State<Float>>,
    ): Float {
        this.hiddenAlbumIndex = hiddenAlbumIndex
        stageWidth = width
        stageHeight = height
        coverPixels = shelfCoverSize(width, height)
        faces.clear()
        for (slot in albums.size until objects.size) objects[slot].texture = null
        if (width <= 0f || height <= 0f || albums.isEmpty()) return 0f

        val focal = shelfFocalLength(height)
        val edge = coverPixels * ShelfCameraDistance / focal
        val rackOpening = shelfRackOpening(albums, openings, position)
        while (objects.size < albums.size) objects.add(ShelfGeometry())
        albums.forEachIndexed { slot, album ->
            val geometry = objects[slot]
            val relative = album.index - position
            geometry.album = album
            geometry.distance = abs(relative)
            val inViewport = project(
                geometry, relative, openings[slot].value, rackOpening, edge, focal, width, height, landscape,
            )
            geometry.texture = if (inViewport) album.artworkUrl?.let { textures[it] } else null
            if (inViewport) {
                geometry.faces.forEach { face -> if (face.readProjection() > 0.5f) faces.add(face) }
            }
        }
        faces.sortWith(faceDepthOrder)

        for (face in faces) {
            if (face.geometry.album.index != hiddenAlbumIndex && face.hasShadow()) {
                drawShadow(canvas, face, coverPixels * 0.028f)
            }
        }
        for (face in faces) {
            if (face.geometry.album.index != hiddenAlbumIndex) drawFace(canvas, face)
        }
        return rackOpening
    }

    fun expandedCase(
        album: ShelfAlbum,
        relative: Float,
        opening: Float,
        rackOpening: Float,
        width: Float,
        height: Float,
        landscape: Boolean,
        wallCorners: FloatArray? = null,
        readTexture: () -> ShelfTexture?,
    ): RecordShelfFlightCase {
        val focal = shelfFocalLength(height)
        val edge = shelfCoverSize(width, height) * ShelfCameraDistance / focal
        val geometry = ShelfGeometry().apply {
            this.album = album
            texture = readTexture()
            distance = abs(relative)
        }
        project(geometry, relative, opening, rackOpening, edge, focal, width, height, landscape)
        return ShelfFlightCase(this, geometry, width, height, readTexture, wallCorners)
    }

    private fun project(
        geometry: ShelfGeometry,
        relative: Float,
        opening: Float,
        rackOpening: Float,
        edge: Float,
        focal: Float,
        width: Float,
        height: Float,
        landscape: Boolean,
    ): Boolean {
        val eased = shelfDistanceEase(relative)
        val side = if (relative < 0f) -1f else 1f
        val openGap = if (landscape) 1.14f else ShelfPortraitOpenGap
        val slotX = edge * (ShelfSlotSpacing * relative + side * eased * (openGap - ShelfSlotSpacing) * rackOpening)
        // The printed spine faces the camera at centre. On either side we see
        // the sleeve recede towards the vanishing point behind the row of spines.
        val standingYaw = 90f + side * ShelfStandingTurn * shelfDistanceEase(relative / ShelfStandingTurnReach)
        val selectedWeight = opening * (1f - eased)
        geometry.openingWeight = selectedWeight
        val pose = geometry.pose
        pose.yaw = (standingYaw + (38f - standingYaw) * selectedWeight) * ShelfRadiansPerDegree
        pose.yawCos = cos(pose.yaw)
        pose.yawSin = sin(pose.yaw)
        pose.pitch = 19f * selectedWeight * ShelfRadiansPerDegree
        pose.roll = -3.5f * selectedWeight * ShelfRadiansPerDegree
        val half = edge / 2f
        pose.half = half
        pose.thickness = half * (ShelfThicknessRatio + (ShelfOpenThicknessRatio - ShelfThicknessRatio) * selectedWeight)
        // Anchor the left side of each case (local x = -half) to the same front
        // plane. Opening transfers the pivot from that spine to the cover centre.
        val spineToCenter = half * (1f - selectedWeight)
        pose.centerX = slotX + spineToCenter * pose.yawCos
        pose.centerY = -edge * 0.05f * selectedWeight
        pose.centerZ = -spineToCenter * pose.yawSin
        return pose.project(geometry, focal, width, height)
    }

    private fun ShelfFace.hasShadow() =
        (surface == ShelfSurface.Front || surface == ShelfSurface.Back) && geometry.distance < ShelfShadowReach

    private fun drawShadow(canvas: AndroidCanvas, face: ShelfFace, offset: Float, weight: Float = 1f) {
        shadow.alpha = (0x30 * (1f - face.geometry.distance / ShelfShadowReach) * weight).roundToInt()
        polygon(face.quad, offset)
        canvas.drawPath(path, shadow)
    }

    private fun drawFace(canvas: AndroidCanvas, face: ShelfFace) {
        if (face.surface == ShelfSurface.Spine || face.surface == ShelfSurface.Edge) {
            val shade = if (face.surface == ShelfSurface.Spine) 31 else 59
            fillFace(canvas, face, shade)
            val rimUv = face.rimUv
            if (face.geometry.openingWeight > 0f && rimUv != null && matrix.setPolyToPoly(rimUv, 0, face.quad, 0, 4)) {
                rim.alpha = (255f * face.geometry.openingWeight).roundToInt()
                canvas.save()
                canvas.concat(matrix)
                canvas.drawRect(0f, 0f, 1f, 1f, rim)
                canvas.restore()
            }
            if (face.surface == ShelfSurface.Spine) {
                drawSpineLabel(canvas, face, fill.color)
            }
            return
        }

        val texture = face.geometry.texture
        if (texture == null) {
            drawPlaceholderFace(canvas, face)
            return
        }
        val shade = artworkShade(face)
        if (texture.front.hasAlpha()) fillFace(canvas, face, shade)
        if (matrix.setPolyToPoly(texture.frontUv, 0, face.quad, 0, 4)) {
            bitmapPaint.colorFilter = frontFilters[shade]
            if (texture.edge == texture.front.width && texture.edge == texture.front.height) {
                canvas.drawBitmap(texture.front, matrix, bitmapPaint)
            } else {
                canvas.save()
                canvas.concat(matrix)
                canvas.drawBitmap(texture.front, texture.crop, texture.destination, bitmapPaint)
                canvas.restore()
            }
        }
    }

    private fun artworkShade(face: ShelfFace) = (face.geometry.distance.coerceAtMost(3f) * 8.925f).roundToInt()

    private fun fillFace(canvas: AndroidCanvas, face: ShelfFace, shade: Int) {
        polygon(face.quad)
        fill.color = shadeColor(face.geometry.tint, shade)
        canvas.drawPath(path, fill)
    }

    fun drawPlaceholderFace(canvas: AndroidCanvas, face: ShelfFace) {
        val shade = artworkShade(face)
        fillFace(canvas, face, shade)
        if (!matrix.setPolyToPoly(placeholderUv, 0, face.quad, 0, 4)) return
        val album = face.geometry.album
        canvas.save()
        canvas.concat(matrix)
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = shadeColor(AndroidColor.WHITE, shade)
        textPaint.textSize = 19f
        canvas.drawText(album.title, 128f, 124f, textPaint)
        textPaint.color = shadeColor(AndroidColor.rgb(185, 194, 204), shade)
        textPaint.textSize = 11f
        canvas.drawText(album.artist, 128f, 146f, textPaint)
        canvas.restore()
    }

    private fun spineTextColor(tint: Int): Int {
        val luma = AndroidColor.red(tint) * 0.299f + AndroidColor.green(tint) * 0.587f + AndroidColor.blue(tint) * 0.114f
        return if (luma > 155f) 0xEE111111.toInt() else 0xF2FFFFFF.toInt()
    }

    private fun drawSpineLabel(canvas: AndroidCanvas, face: ShelfFace, tint: Int) {
        val quad = face.quad
        val width = maxOf(abs(quad[2] - quad[0]), abs(quad[4] - quad[6]))
        if (width < 10f || !matrix.setPolyToPoly(spineUv, 0, quad, 0, 4)) return
        textPaint.color = spineTextColor(tint)
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = 16f
        canvas.save()
        canvas.concat(matrix)
        canvas.translate(16f, 24f)
        canvas.rotate(90f)
        canvas.drawText(face.geometry.album.spineLabel, 0f, 5f, textPaint)
        canvas.restore()
    }

    private fun polygon(quad: FloatArray, offsetY: Float = 0f) {
        path.rewind()
        path.moveTo(quad[0], quad[1] + offsetY)
        for (corner in 1..3) path.lineTo(quad[corner * 2], quad[corner * 2 + 1] + offsetY)
        path.close()
    }

    fun drawFlightSides(canvas: AndroidCanvas, visibleFaces: List<ShelfFace>, shadowOffset: Float, shadowWeight: Float) {
        for (index in visibleFaces.indices) {
            val face = visibleFaces[index]
            if (face.hasShadow()) drawShadow(canvas, face, shadowOffset, shadowWeight)
        }
        for (index in visibleFaces.indices) {
            val face = visibleFaces[index]
            if (face.surface != ShelfSurface.Front) drawFace(canvas, face)
        }
    }

    fun hitTest(x: Float, y: Float, tolerance: Float): ShelfAlbum? {
        if (x < 0f || y < 0f || x > stageWidth || y > stageHeight) return null
        // Hit testing traverses the same projected surfaces in reverse paint order.
        var nearest: ShelfAlbum? = null
        var nearestSquared = Float.POSITIVE_INFINITY
        val edgePaddingSquared = tolerance * tolerance
        val spinePadding = maxOf(tolerance, coverPixels * ShelfSlotSpacing * 0.5f)
        for (index in faces.lastIndex downTo 0) {
            val face = faces[index]
            val album = face.geometry.album
            if (album.index == hiddenAlbumIndex) continue
            val quad = face.quad
            val besideSpine = face.surface == ShelfSurface.Spine &&
                y >= minOf(quad[1], quad[3], quad[5], quad[7]) - tolerance &&
                y <= maxOf(quad[1], quad[3], quad[5], quad[7]) + tolerance
            val paddingSquared = if (besideSpine) spinePadding * spinePadding else edgePaddingSquared
            var inside = true
            for (corner in 0..3) {
                val next = (corner + 1) % 4
                val ax = face.quad[corner * 2]
                val ay = face.quad[corner * 2 + 1]
                val bx = face.quad[next * 2]
                val by = face.quad[next * 2 + 1]
                val dx = bx - ax
                val dy = by - ay
                val px = x - ax
                val py = y - ay
                if (dx * py - dy * px < 0f) inside = false
                val lengthSquared = dx * dx + dy * dy
                if (lengthSquared > 0f) {
                    val t = ((px * dx + py * dy) / lengthSquared).coerceIn(0f, 1f)
                    val gapX = px - t * dx
                    val gapY = py - t * dy
                    val gapSquared = gapX * gapX + gapY * gapY
                    if (gapSquared <= paddingSquared && gapSquared < nearestSquared) {
                        nearestSquared = gapSquared
                        nearest = album
                    }
                }
            }
            if (inside) return album
        }
        return nearest
    }
}

private class ShelfFlightCase(
    private val scene: ShelfScene,
    source: ShelfGeometry,
    private val width: Float,
    private val height: Float,
    private val texture: (() -> ShelfTexture?)? = null,
    wallCorners: FloatArray? = null,
) : RecordShelfFlightCase {
    private val geometry = ShelfGeometry(source.pose.copy()).apply {
        album = source.album
        this.texture = source.texture
        distance = source.distance
        openingWeight = source.openingWeight
    }
    private val pose = geometry.pose
    private val focal = shelfFocalLength(height)
    private val centerPerspective = focal / (ShelfCameraDistance - pose.centerZ)
    private val rackCenterX = width / 2f + pose.centerX * centerPerspective
    private val rackCenterY = height / 2f + pose.centerY * centerPerspective
    // At takeoff align both faces to the measured tile. Release that correction as the
    // case turns so the shelf's perspective, spine, shadow and final crop take over.
    private val wallOffset = wallCorners?.let { corners ->
        Offset((corners[0] + corners[2] + corners[4] + corners[6]) / 4f - rackCenterX,
            (corners[1] + corners[3] + corners[5] + corners[7]) / 4f - rackCenterY)
    } ?: Offset.Zero
    private val wallCorrection = wallCorners?.let { corners ->
        FloatArray(16) { i ->
            corners[i % 8] - source.projected[i] - (if (i % 2 == 0) wallOffset.x else wallOffset.y)
        }
    }
    private val unturnedSize = 2f * pose.half * centerPerspective
    private val rackShadowOffset = shelfCoverSize(width, height) * 0.028f
    private val visibleFaces = ArrayList<ShelfFace>(geometry.faces.size)
    private var shadowOffset = 0f
    private var shadowWeight = 0f

    override val frontQuad = geometry.faces[0].quad
    override val tint: Int get() = geometry.tint
    override var fallbackTint: Int?
        get() = geometry.fallbackTint
        set(value) { geometry.fallbackTint = value }

    override fun project(flat: ComposeRect, stageOrigin: Offset, rootOrigin: Offset, rack: Float) {
        visibleFaces.clear()
        if (rack == 0f) {
            for (vertex in 0..7) {
                val corner = vertex % 4
                val x = if (corner == 0 || corner == 3) flat.left else flat.right
                val y = if (corner < 2) flat.top else flat.bottom
                geometry.projected[vertex * 2] = x - rootOrigin.x
                geometry.projected[vertex * 2 + 1] = y - rootOrigin.y
                geometry.depth[vertex] = 0f
            }
            geometry.faces[0].readProjection()
            return
        }

        pose.project(geometry, focal, width, height, rack)
        val scaleX = shelfLerp(flat.width / unturnedSize, 1f, rack)
        val scaleY = shelfLerp(flat.height / unturnedSize, 1f, rack)
        val origin = stageOrigin + wallOffset
        val centerX = shelfLerp(flat.center.x, rackCenterX + origin.x, rack) - rootOrigin.x
        val centerY = shelfLerp(flat.center.y, rackCenterY + origin.y, rack) - rootOrigin.y
        for (vertex in 0..7) {
            val x = vertex * 2
            val y = x + 1
            val projectedX = geometry.projected[x]
            val projectedY = geometry.projected[y]
            if (rack == 1f) {
                geometry.projected[x] = projectedX + origin.x - rootOrigin.x
                geometry.projected[y] = projectedY + origin.y - rootOrigin.y
            } else {
                geometry.projected[x] = centerX + (projectedX - rackCenterX) * scaleX
                geometry.projected[y] = centerY + (projectedY - rackCenterY) * scaleY
            }
            if (wallCorrection != null) {
                geometry.projected[x] += wallCorrection[x] * rack * rack
                geometry.projected[y] += wallCorrection[y] * rack * rack
            }
        }

        shadowOffset = rackShadowOffset * scaleY * rack
        shadowWeight = rack
        for (face in geometry.faces) {
            if (face.readProjection() <= 0.5f) continue
            var index = visibleFaces.size
            while (index > 0 && visibleFaces[index - 1].depth > face.depth) index--
            visibleFaces.add(index, face)
        }
    }

    override fun drawSides(canvas: AndroidCanvas) {
        texture?.invoke()?.let { geometry.texture = it }
        scene.drawFlightSides(canvas, visibleFaces, shadowOffset, shadowWeight)
    }

    override fun drawPlaceholderFront(canvas: AndroidCanvas) {
        scene.drawPlaceholderFace(canvas, geometry.faces[0])
    }
}

private fun shelfLerp(start: Float, end: Float, fraction: Float) = start + (end - start) * fraction

private fun shelfFocalLength(height: Float) = height / (2f * ShelfHalfFovTangent)

private fun shadeColor(color: Int, shade: Int): Int {
    val light = 255 - shade
    return AndroidColor.rgb(
        AndroidColor.red(color) * light / 255,
        AndroidColor.green(color) * light / 255,
        AndroidColor.blue(color) * light / 255,
    )
}

private fun shelfDistanceEase(relative: Float): Float {
    val distance = abs(relative).coerceAtMost(1f)
    return distance * distance * (3f - 2f * distance)
}
