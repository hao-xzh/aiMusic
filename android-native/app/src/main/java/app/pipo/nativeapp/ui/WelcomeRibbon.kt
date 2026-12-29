package app.pipo.nativeapp.ui

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas as NativeCanvas
import android.graphics.Color as NativeColor
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.isActive
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** A lit, deforming strip; the host owns its layout and background. */
@Composable
internal fun WelcomeRibbon(modifier: Modifier = Modifier) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resumed by remember(lifecycle) {
        mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    val phase = remember { mutableFloatStateOf(0f) }
    val ribbon = remember { WelcomeRibbonMesh() }
    var visible by remember { mutableStateOf(false) }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(resumed, visible) {
        if (!resumed || !visible || !ValueAnimator.areAnimatorsEnabled()) return@LaunchedEffect
        var lastFrame = 0L
        while (isActive && ValueAnimator.areAnimatorsEnabled()) {
            withFrameNanos { time ->
                if (lastFrame != 0L) {
                    val seconds = ((time - lastFrame) / 1_000_000_000f).coerceAtMost(0.05f)
                    phase.floatValue = (phase.floatValue + seconds * (2f * PI.toFloat() / 10f)) %
                        (2f * PI.toFloat())
                }
                lastFrame = time
            }
        }
    }
    Canvas(modifier = modifier.onGloballyPositioned { coordinates ->
        visible = coordinates.isAttached && !coordinates.boundsInWindow().isEmpty
    }) {
        // Reading the clock here invalidates only this draw node, never the host screen.
        val currentPhase = phase.floatValue
        if (size.width > 0f && size.height > 0f) {
            drawIntoCanvas { canvas ->
                ribbon.draw(canvas.nativeCanvas, size.width, size.height, currentPhase)
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose { ribbon.release() }
    }
}

/** Reuses all mesh, sorting and paint storage across frames. API 26 Canvas only. */
private class WelcomeRibbonMesh {
    private val columns = 144
    private val rows = 18
    private val count = (columns + 1) * (rows + 1)
    // Denser samples near both rims keep their pearl highlights fine and continuous.
    private val across = FloatArray(rows + 1) { -cos(it.toFloat() / rows * PI.toFloat()) }
    private val rimLight = FloatArray(rows + 1) { abs(across[it]).pow(70) * 0.32f }
    private val x = FloatArray(count)
    private val y = FloatArray(count)
    private val z = FloatArray(count)
    private val projected = FloatArray(count * 2)
    private val colors = IntArray(count)
    private val faces = columns * rows * 2
    private val indices = IntArray(faces * 3)
    private val order = IntArray(faces) { it }
    private val depths = FloatArray(faces)
    private val sortedIndices = ShortArray(faces * 3)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var softwareBitmap: Bitmap? = null
    private var softwareCanvas: NativeCanvas? = null
    private val greenGlow = RadialGradient(
        0f, 0f, 1f,
        intArrayOf(0x427ACB9F, 0x1E8AD7AD, 0x008AD7AD),
        floatArrayOf(0f, 0.44f, 1f), Shader.TileMode.CLAMP,
    )
    private val contactShadow = RadialGradient(
        0f, 0f, 1f,
        intArrayOf(0x25718A7A, 0x10718A7A, 0x00718A7A),
        floatArrayOf(0f, 0.36f, 1f), Shader.TileMode.CLAMP,
    )

    init {
        var face = 0
        for (u in 0 until columns) {
            for (v in 0 until rows) {
                val a = u * (rows + 1) + v
                val b = a + rows + 1
                indices[face++] = a
                indices[face++] = b
                indices[face++] = a + 1
                indices[face++] = a + 1
                indices[face++] = b
                indices[face++] = b + 1
            }
        }
    }

    fun draw(canvas: NativeCanvas, width: Float, height: Float, phase: Float) {
        // Hardware drawVertices support starts at API 29. Earlier devices reuse one
        // software surface; neither a bitmap nor a shader is allocated per frame.
        val target = if (Build.VERSION.SDK_INT < 29 && canvas.isHardwareAccelerated) {
            val bitmapWidth = ceil(width).toInt().coerceAtLeast(1)
            val bitmapHeight = ceil(height).toInt().coerceAtLeast(1)
            if (softwareBitmap?.width != bitmapWidth || softwareBitmap?.height != bitmapHeight) {
                release()
                val bitmap = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)
                softwareBitmap = bitmap
                softwareCanvas = NativeCanvas(bitmap)
            }
            checkNotNull(softwareCanvas).also { it.drawColor(0, PorterDuff.Mode.CLEAR) }
        } else canvas
        drawShadow(target, width, height)
        updateSurface(width, height, phase)
        lightSurface()
        for (face in 0 until faces) {
            val first = face * 3
            depths[face] = (z[indices[first]] + z[indices[first + 1]] + z[indices[first + 2]]) / 3f
            order[face] = face
        }
        sortFaces(0, faces - 1)
        paint.shader = null
        paint.style = Paint.Style.FILL
        // Back-to-front ordering preserves the turns where the projected strip overlaps itself.
        for (position in order.indices) {
            val first = order[position] * 3
            for (corner in 0..2) {
                sortedIndices[position * 3 + corner] = indices[first + corner].toShort()
            }
        }
        target.drawVertices(
            NativeCanvas.VertexMode.TRIANGLES, projected.size, projected, 0, null, 0,
            colors, 0, sortedIndices, 0, sortedIndices.size, paint,
        )
        if (target !== canvas) canvas.drawBitmap(checkNotNull(softwareBitmap), 0f, 0f, null)
    }

    fun release() {
        softwareCanvas = null
        softwareBitmap?.recycle()
        softwareBitmap = null
    }

    private fun updateSurface(width: Float, height: Float, phase: Float) {
        val breath = sin(phase) * 0.075f
        val lift = cos(phase) * 0.013f
        for (column in 0..columns) {
            val u = column.toFloat() / columns
            val wave = u * 4f * PI.toFloat() + 0.48f
            val twist = wave + 0.38f + breath
            val centerX = -0.08f + 1.16f * u
            val centerY = 0.70f - 0.43f * u + 0.085f * sin(wave + breath)
            val centerZ = 0.055f * sin(wave - 0.7f + breath)
            // A perpendicular frame follows the diagonal centreline, then rolls around it.
            val slope = (-0.43f * height + 0.085f * height * 4f * PI.toFloat() *
                cos(wave + breath)) / (1.16f * width)
            val inverseLength = 1f / sqrt(1f + slope * slope)
            val sideX = -slope * inverseLength * cos(twist)
            val sideY = inverseLength * cos(twist)
            val sideZ = sin(twist)
            val halfWidth = width * (0.125f + 0.012f * sin(u * PI.toFloat()))
            for (row in 0..rows) {
                val v = across[row]
                val vertex = column * (rows + 1) + row
                val cupping = (1f - v * v) * 0.017f * width
                x[vertex] = centerX * width + v * halfWidth * sideX
                y[vertex] = (centerY + lift * sin(wave)) * height + v * halfWidth * sideY
                z[vertex] = centerZ * width + v * halfWidth * sideZ + cupping
                val perspective = 1f + z[vertex] / (width * 3.8f)
                projected[vertex * 2] = width * 0.5f + (x[vertex] - width * 0.5f) * perspective
                projected[vertex * 2 + 1] = height * 0.48f +
                    (y[vertex] - height * 0.48f) * perspective - z[vertex] * 0.24f
            }
        }
    }

    private fun lightSurface() {
        for (column in 0..columns) {
            for (row in 0..rows) {
                val vertex = column * (rows + 1) + row
                val beforeU = max(0, column - 1) * (rows + 1) + row
                val afterU = min(columns, column + 1) * (rows + 1) + row
                val beforeV = column * (rows + 1) + max(0, row - 1)
                val afterV = column * (rows + 1) + min(rows, row + 1)
                val ax = x[afterU] - x[beforeU]
                val ay = y[afterU] - y[beforeU]
                val az = z[afterU] - z[beforeU]
                val bx = x[afterV] - x[beforeV]
                val by = y[afterV] - y[beforeV]
                val bz = z[afterV] - z[beforeV]
                var nx = ay * bz - az * by
                var ny = az * bx - ax * bz
                var nz = ax * by - ay * bx
                val inverseLength = 1f / sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(0.0001f)
                nx *= inverseLength
                ny *= inverseLength
                nz *= inverseLength
                val mint = nz >= 0f
                if (!mint) {
                    nx = -nx
                    ny = -ny
                    nz = -nz
                }
                // Fixed upper-left area light; no moving/baked environment texture.
                val diffuse = max(0f, nx * -0.42f + ny * -0.61f + nz * 0.67f)
                val highlight = max(0f, nx * -0.23f + ny * -0.33f + nz * 0.915f)
                val broadSpecular = highlight.pow(18) * 0.35f
                val pearl = highlight.pow(72) * 0.35f
                val grazing = (1f - abs(nz)).pow(3) * 0.16f
                val illumination = 0.73f + diffuse * 0.24f
                val shimmer = broadSpecular + pearl + grazing
                val edgeLight = rimLight[row]
                val red = if (mint) 166f else 218f
                val green = 231f
                val blue = if (mint) 199f else 230f
                val white = (shimmer + edgeLight).coerceAtMost(0.9f)
                colors[vertex] = NativeColor.argb(
                    if (mint) 244 else 252,
                    (red * illumination + (255f - red * illumination) * white).toInt().coerceIn(0, 255),
                    (green * illumination + (255f - green * illumination) * white).toInt().coerceIn(0, 255),
                    (blue * illumination + (255f - blue * illumination) * white).toInt().coerceIn(0, 255),
                )
            }
        }
    }

    private fun drawShadow(canvas: NativeCanvas, width: Float, height: Float) {
        canvas.save()
        canvas.translate(width * 0.48f, height * 0.84f)
        canvas.rotate(-12f)
        canvas.scale(width * 0.55f, height * 0.16f)
        shadowPaint.shader = greenGlow
        canvas.drawCircle(0f, 0f, 1f, shadowPaint)
        canvas.restore()
        canvas.save()
        canvas.translate(width * 0.43f, height * 0.79f)
        canvas.rotate(-15f)
        canvas.scale(width * 0.39f, height * 0.055f)
        shadowPaint.shader = contactShadow
        canvas.drawCircle(0f, 0f, 1f, shadowPaint)
        canvas.restore()
    }

    private fun sortFaces(left: Int, right: Int) {
        var low = left
        var high = right
        val pivot = depths[order[(left + right) ushr 1]]
        while (low <= high) {
            while (depths[order[low]] < pivot) low++
            while (depths[order[high]] > pivot) high--
            if (low <= high) {
                val swap = order[low]
                order[low] = order[high]
                order[high] = swap
                low++
                high--
            }
        }
        if (left < high) sortFaces(left, high)
        if (low < right) sortFaces(low, right)
    }
}
