package app.pipo.flutter.preview

import android.annotation.TargetApi
import android.app.Activity
import android.app.KeyguardManager
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Gainmap
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.view.Display
import android.view.View
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.android.FlutterView
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.function.Consumer
import kotlin.math.ln
import kotlin.math.roundToInt

private typealias Fields = Map<*, *>
private const val MAX_LYRIC_MASKS = 48 // PipoHdrLyricsController._maxMasks

private fun Fields.number(key: String, default: Float = 0f) =
    (this[key] as? Number)?.toFloat()?.takeIf { it.isFinite() } ?: default

private fun Fields.list(key: String) = this[key] as? List<*> ?: emptyList<Any>()

private fun rect(value: Any?): RectF? {
    val box = value as? List<*> ?: return null
    if (box.size != 4) return null
    fun at(i: Int) = (box[i] as Number).toFloat()
    val x = at(0)
    val y = at(1)
    return RectF(x, y, x + at(2), y + at(3)).takeUnless { it.isEmpty }
}

private fun discRings(values: List<*>): List<List<Float>> {
    if (values.size != 2) return emptyList()
    return values.map { value ->
        val ring = value as? List<*> ?: return emptyList()
        if (ring.size != 6) return emptyList()
        ring.map { coefficient ->
            (coefficient as? Number)?.toFloat()?.takeIf { it.isFinite() } ?: return emptyList()
        }
    }
}

private data class Placement(
    val frame: RectF, val dpr: Float, val exclude: List<RectF>, val top: Float, val bottom: Float,
    val discRings: List<List<Float>>,
) {
    // Value equality keeps the same path across repeated placements and spinning artwork.
    val discClip: Path? by lazy(LazyThreadSafetyMode.NONE) {
        if (discRings.isEmpty()) return@lazy null
        val unit = Path().apply { addCircle(0f, 0f, 1f, Path.Direction.CW) }
        val matrix = Matrix()
        Path().apply {
            fillType = Path.FillType.EVEN_ODD
            for (ring in discRings) {
                // CGAffineTransform [a,b,c,d,tx,ty] in the lyric viewport's logical units.
                matrix.setValues(floatArrayOf(
                    ring[0], ring[2], ring[4],
                    ring[1], ring[3], ring[5],
                    0f, 0f, 1f,
                ))
                addPath(unit, matrix)
            }
        }
    }

    val fade by lazy(LazyThreadSafetyMode.NONE) {
        if (top <= 0f && bottom <= 0f) return@lazy null
        val upper = (top / frame.height()).coerceIn(0f, 1f)
        val lower = (bottom / frame.height()).coerceIn(0f, 1f - upper)
        LinearGradient(
            0f, 0f, 0f, frame.height(),
            intArrayOf(0, 97 shl 24, Color.BLACK, Color.BLACK, 115 shl 24, 0),
            floatArrayOf(0f, upper * .4f, upper, 1f - lower, 1f - lower * .2f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
}

private class Layer(var placement: Placement) {
    val masks = mutableMapOf<Int, Bitmap>()
    var rows = DoubleArray(0)
    // Only the platform thread writes. The decoder reads this without
    // touching the live layers, masks or placement.
    @Volatile var generation = 0

    fun retire() {
        generation++
        masks.clear()
        rows = DoubleArray(0)
    }
}

/** Flutter supplies the actual atlas and clock-driven poses. The overlay never lays out text,
 * seeks, or starts a frame timer. Flutter's SDR lyrics remain underneath throughout. */
@TargetApi(34)
internal class LyricHdrSurface(
    private val activity: Activity,
    messenger: BinaryMessenger,
    private val images: Executor,
) : View(activity) {
    private val channel = MethodChannel(messenger, "pipo/hdr")
    private val layers = mutableMapOf<Int, Layer>()
    private var host: FlutterView? = null
    private var panel: Display? = null
    private var previousMode = ActivityInfo.COLOR_MODE_DEFAULT
    private var previousHeadroom = 0f
    private var activityStarted = false
    private var activityResumed = false
    private var ink: SweepInk? = null
    private var overlayAttached = false
    private val ratioListener = Consumer<Display> {
        if (it === panel && updateRatio(it) && overlayAttached) invalidate()
    }

    init {
        channel.setMethodCallHandler(::handle)
    }

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        val args = call.arguments as? Fields ?: return result.notImplemented()
        val id = (args["id"] as? Number)?.toInt() ?: return result.notImplemented()
        when (call.method) {
            "place" -> {
                val frame = rect(args["frame"])
                val dpr = args.number("dpr")
                if (args["mode"] != "lyrics" || frame == null || dpr <= 0f) {
                    remove(id)
                    result.success(mapOf("potential" to false, "enabled" to false))
                    return
                }
                val placement = Placement(
                    frame, dpr, args.list("exclude").mapNotNull(::rect),
                    args.number("fadeTop"), args.number("fadeBottom"),
                    discRings(args.list("discRings")),
                )
                val layer = layers.getOrPut(id) { Layer(placement) }
                if (layer.placement != placement) {
                    layer.placement = placement
                    invalidate()
                }
                val potential = refreshWindow()
                if (!potential) remove(id)
                result.success(mapOf("potential" to potential, "enabled" to overlayAttached))
            }
            "lyrics" -> {
                val layer = layers[id] ?: return result.success(false)
                submit(id, layer, args, result)
            }
            "remove" -> {
                remove(id)
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    private fun remove(id: Int) {
        layers.remove(id)?.retire()
        if (layers.isEmpty()) releaseWindow() else invalidate()
    }

    fun setStarted(value: Boolean) {
        activityStarted = value
        refreshWindow()
    }

    fun setResumed(value: Boolean) {
        activityResumed = value
        refreshWindow()
    }

    private fun visible(view: FlutterView?): Boolean {
        val focused = activityResumed && activity.hasWindowFocus()
        val shown = view != null && view.isShown && view.windowVisibility == View.VISIBLE &&
            view.display?.state == Display.STATE_ON
        // Normal playback needs neither a window metrics query nor a keyguard IPC.
        if (focused && shown) return true
        // Match Flutter's display breakpoint even in a narrow split-screen window.
        val metrics = activity.windowManager.maximumWindowMetrics
        val bounds = metrics.bounds
        if (minOf(bounds.width(), bounds.height()) >= 600f * metrics.density) {
            return focused
        }
        // A system sheet can take focus and pause an otherwise visible phone.
        return shown && activity.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != true
    }

    fun refreshWindow(): Boolean {
        val view = activity.findViewById<FlutterView>(FlutterActivity.FLUTTER_VIEW_ID)
        if (layers.isEmpty() || !activityStarted || !visible(view)) {
            releaseWindow()
            return true
        }
        val target = view?.display
        if (view == null || target == null || !view.isHardwareAccelerated ||
            !target.isHdr || !target.isHdrSdrRatioAvailable ||
            !view.resources.configuration.isScreenWideColorGamut
        ) {
            releaseWindow()
            return false
        }
        if (panel !== target || host !== view) {
            releaseWindow()
            try {
                target.registerHdrSdrRatioChangedListener(activity.mainExecutor, ratioListener)
            } catch (_: IllegalStateException) {
                return false
            }
            panel = target
            host = view
            // A previously SDR window can report exactly 1 until HDR is requested.
            val window = activity.window
            previousMode = window.colorMode
            if (Build.VERSION.SDK_INT >= 35) previousHeadroom = window.desiredHdrHeadroom
            window.colorMode = ActivityInfo.COLOR_MODE_HDR
            if (Build.VERSION.SDK_INT >= 35) window.desiredHdrHeadroom = 2f
        }
        return updateRatio(target)
    }

    private fun updateRatio(target: Display): Boolean {
        val view = host ?: return false
        val ratio = target.hdrSdrRatio
        if (activity.window.colorMode != ActivityInfo.COLOR_MODE_HDR ||
            !ratio.isFinite() || ratio <= 1.001f
        ) {
            detachInk()
            return true
        }
        val attaching = !overlayAttached
        if (attaching) {
            // The gainmaps and two tint strips are independent of the display.
            // Each draw still uses the current placement and its pixel density.
            try {
                if (ink == null) ink = SweepInk()
            } catch (_: RuntimeException) {
                releaseWindow()
                return false
            }
            // ViewGroupOverlay shares Flutter's content origin and never receives touch or focus.
            view.overlay.add(this)
            overlayAttached = true
        }
        if (attaching || isLayoutRequested || left != 0 || top != 0 ||
            right != view.width || bottom != view.height
        ) {
            layout(0, 0, view.width, view.height)
        }
        return true
    }

    private fun detachInk() {
        if (!overlayAttached) return
        host?.overlay?.remove(this)
        overlayAttached = false
        ink?.clearPlacement()
    }

    private fun releaseWindow() {
        val target = panel ?: return
        panel = null
        target.unregisterHdrSdrRatioChangedListener(ratioListener)
        detachInk()
        host = null
        activity.window.colorMode = previousMode
        if (Build.VERSION.SDK_INT >= 35) activity.window.desiredHdrHeadroom = previousHeadroom
    }

    fun close() {
        channel.setMethodCallHandler(null)
        layers.values.forEach { it.retire() }
        layers.clear()
        releaseWindow()
        ink = null
    }

    private fun submit(id: Int, layer: Layer, args: Fields, result: MethodChannel.Result) {
        val generation = ++layer.generation
        fun fail() {
            // A late decoder must never clear a replacement frame or binding.
            if (layers[id] === layer && generation == layer.generation) {
                layer.retire()
                invalidate()
            }
            result.success(false)
        }
        val rows = args["glyphs"] as? DoubleArray ?: return fail()
        if (args["reset"] == true) layer.masks.clear()
        // Existing atlas pieces keep following the current frame while a new band decodes.
        // onDraw skips just the keys that haven't arrived yet.
        layer.rows = rows
        invalidate()
        val uploads = args["masks"] ?: return result.success(true)
        if (uploads !is List<*> || uploads.size > MAX_LYRIC_MASKS) return fail()
        if (uploads.isEmpty()) return result.success(true)

        // One PNG per new atlas, shared by all moving pieces. Decode off the platform thread.
        val decode = Runnable {
            val decoded = mutableMapOf<Int, Bitmap>()
            val rejected = mutableListOf<Int>()
            val complete = try {
                for (entry in uploads) {
                    if (generation != layer.generation) break
                    val upload = requireNotNull(entry as? Fields)
                    val key = requireNotNull(upload["key"] as? Number).toInt()
                    val bytes = upload["bytes"] as? ByteArray
                    if (bytes == null) {
                        rejected.add(key)
                        continue
                    }
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    if (generation != layer.generation) break
                    val image = if (options.outWidth in 1..4096 && options.outHeight in 1..2048) {
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    } else null
                    if (image == null) {
                        rejected.add(key)
                        continue
                    }
                    try {
                        if (generation != layer.generation) break
                        decoded.put(key, image.extractAlpha())?.recycle()
                    } finally {
                        image.recycle()
                    }
                }
                generation == layer.generation
            } catch (_: RuntimeException) {
                false
            }
            activity.runOnUiThread {
                val current = complete && layers[id] === layer && generation == layer.generation
                if (current) {
                    layer.masks.putAll(decoded)
                    invalidate()
                    // StandardMessageCodec delivers an Int32List only on partial failure.
                    result.success(if (rejected.isEmpty()) true else rejected.toIntArray())
                } else {
                    // Only unpublished masks can be recycled immediately.
                    decoded.values.forEach { it.recycle() }
                    fail()
                }
            }
        }
        try {
            images.execute(decode)
        } catch (_: RejectedExecutionException) {
            // The activity shuts its image executor down before engine cleanup.
            fail()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (!canvas.isHardwareAccelerated || !overlayAttached) return
        val brush = ink ?: return
        for (layer in layers.values) {
            val placement = layer.placement
            val frame = placement.frame
            val saved = canvas.save()
            canvas.scale(placement.dpr, placement.dpr)
            canvas.translate(frame.left, frame.top)
            canvas.clipRect(0f, 0f, frame.width(), frame.height())
            for (hole in placement.exclude) canvas.clipOutRect(hole)
            placement.discClip?.let { canvas.clipOutPath(it) }
            brush.drawRows(canvas, layer)
            canvas.restoreToCount(saved)
        }
    }
}

/** Two genuine gainmapped ramps share the same SDR ink. Blend their light before applying
 * the atlas alpha once, so a long note cannot thicken the edges of a glyph. */
@TargetApi(34)
private class SweepInk {
    private val texture = Paint(Paint.FILTER_BITMAP_FLAG)
    private val maskPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { blendMode = BlendMode.DST_IN }
    private val fadePaint = Paint().apply { blendMode = BlendMode.DST_IN }
    private val bounds = RectF()
    private val clip = RectF()
    private val destination = RectF()
    private val solid = Rect(0, 0, 1, 1)
    private val matrix = Matrix()
    private val front = LinearGradient(
        0f, 0f, 1f, 0f,
        IntArray(65) { ((1f - smooth((it / 64f - .22f) / .78f)) * 255f).roundToInt() shl 24 },
        null, Shader.TileMode.CLAMP,
    )
    private val normalGain = gainmap(1.30f)
    private val sustainedGain = gainmap(1.72f)
    private class Strips(val tint: Int, val normal: Bitmap, val sustained: Bitmap)
    private var active = strips(Color.WHITE, normalGain, sustainedGain)
    private var previous: Strips? = null

    fun clearPlacement() {
        fadePaint.shader = null
    }

    private fun DoubleArray.number(index: Int, default: Float = 0f): Float {
        val value = this[index].toFloat()
        return if (value.isFinite()) value else default
    }

    private fun DoubleArray.box(index: Int, out: RectF): Boolean {
        val x = this[index].toFloat()
        val y = this[index + 1].toFloat()
        out.set(x, y, x + this[index + 2].toFloat(), y + this[index + 3].toFloat())
        return !out.isEmpty
    }

    // _AndroidLyricFrame sends key, xywh, opacity, completed count, sweep count,
    // then completed rects and sweeps (xywh, edge, feather, rtl, emphasis, rgb).
    fun drawRows(canvas: Canvas, layer: Layer) {
        val rows = layer.rows
        var next = 0
        while (next <= rows.size - HEADER) {
            val row = next
            val completed = rows[row + 6].toInt()
            val sweeps = rows[row + 7].toInt()
            var index = row + HEADER
            if (completed < 0 || completed > (rows.size - index) / BOX) return
            val firstSweep = index + completed * BOX
            if (sweeps < 0 || sweeps > (rows.size - firstSweep) / SWEEP) return
            next = firstSweep + sweeps * SWEEP
            val mask = layer.masks[rows[row].toInt()] ?: continue
            if (!rows.box(row + 1, bounds)) continue
            val opacity = rows.number(row + 5, 1f).coerceIn(0f, 1f)
            while (index < firstSweep) {
                if (rows.box(index, clip)) draw(canvas, layer.placement, mask, opacity, rows, -1)
                index += BOX
            }
            while (index < next) {
                if (rows.box(index, clip)) draw(canvas, layer.placement, mask, opacity, rows, index + BOX)
                index += SWEEP
            }
        }
    }

    private fun draw(
        canvas: Canvas, placement: Placement, mask: Bitmap, opacity: Float,
        rows: DoubleArray, sweep: Int,
    ) {
        if (!clip.intersect(bounds) || opacity * 255f < .5f) return
        val rtl = sweep >= 0 && rows[sweep + 2] != 0.0
        val x = if (sweep >= 0) rows.number(sweep) else clip.right
        val edge = if (rtl) clip.left + clip.right - x else x
        val feather = if (sweep >= 0) rows.number(sweep + 1) else 0f
        val start = edge - feather
        val end = edge + feather
        if (end <= clip.left) return
        val ramp = start < clip.right && end > start
        val emphasis = if (sweep >= 0) rows.number(sweep + 3).coerceIn(0f, 1f) else 0f
        if (ramp) {
            fun component(i: Int) = rows[sweep + 4 + i].toFloat().coerceIn(0f, 1f)
            val color = Color.rgb(component(0), component(1), component(2))
            if (color != active.tint) {
                // A pair of simultaneous voices can alternate their exact
                // tints every frame. Retain just the two most recent pairs.
                val other = previous
                previous = active
                active = if (other != null && other.tint == color) other
                    else strips(color, normalGain, sustainedGain)
            }
        }

        val saved = canvas.save()
        if (canvas.clipRect(clip)) {
            canvas.saveLayer(clip, null)
            val local = if (rtl) canvas.save() else 0
            if (rtl) canvas.scale(-1f, 1f, clip.centerX(), 0f)
            // Include the already-sung part in the very same sample as the feather.
            // A long word can only cross the texture boundary in solid, identical ink.
            val left = if (ramp) start - (end - start) * LEADING else minOf(end, clip.right)
            if (left > clip.left) {
                destination.set(clip.left, clip.top, left, clip.bottom)
                coat(canvas, solid, emphasis)
            }
            if (ramp) {
                destination.set(left, clip.top, end, clip.bottom)
                coat(canvas, null, emphasis)
                matrix.setScale(end - start, 1f)
                matrix.postTranslate(start, 0f)
                front.setLocalMatrix(matrix)
                fadePaint.shader = front
                canvas.drawRect(clip, fadePaint)
            }
            if (rtl) canvas.restoreToCount(local)
            maskPaint.alpha = (opacity * 255f).roundToInt()
            canvas.drawBitmap(mask, null, bounds, maskPaint)
            if (placement.fade != null &&
                (clip.top < placement.top || clip.bottom > placement.frame.height() - placement.bottom)
            ) {
                fadePaint.shader = placement.fade
                canvas.drawRect(clip, fadePaint)
            }
        }
        canvas.restoreToCount(saved)
    }

    private fun coat(canvas: Canvas, source: Rect?, emphasis: Float) {
        texture.alpha = 255
        canvas.drawBitmap(active.normal, source, destination, texture)
        if (emphasis * 255f >= .5f) {
            texture.alpha = (emphasis * 255f).roundToInt()
            canvas.drawBitmap(active.sustained, source, destination, texture)
        }
    }

    private companion object {
        const val HEADER = 8
        const val BOX = 4
        const val SWEEP = 11
        const val LEADING = 4
        const val SAMPLES = 256
        const val OFFSET = LEADING * SAMPLES
        const val WIDTH = OFFSET + SAMPLES
        const val PEAK = 1.8f

        fun smooth(value: Float): Float {
            val t = value.coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        fun gainmap(sung: Float): Gainmap {
            val peak = sung + .08f
            val scale = 255f / ln(PEAK)
            val samples = IntArray(WIDTH) { i ->
                val x = (i - OFFSET).coerceAtLeast(0).toFloat() / (SAMPLES - 1)
                val gain = if (x < .24f) sung + .08f * smooth(x / .24f)
                    else peak - (peak - 1f) * smooth((x - .24f) / .76f)
                (scale * ln(gain)).roundToInt().coerceIn(0, 255) shl 24
            }
            val map = Bitmap.createBitmap(samples, WIDTH, 1, Bitmap.Config.ALPHA_8)
            return Gainmap(map).apply {
                setRatioMin(1f, 1f, 1f)
                setRatioMax(PEAK, PEAK, PEAK)
                setGamma(1f, 1f, 1f)
                setEpsilonSdr(0f, 0f, 0f)
                setEpsilonHdr(0f, 0f, 0f)
                setMinDisplayRatioForHdrTransition(1f)
                setDisplayRatioForFullHdr(PEAK)
            }
        }

        fun strips(tint: Int, normal: Gainmap, sustained: Gainmap): Strips {
            val pixels = IntArray(WIDTH) { Color.WHITE }
            for (i in OFFSET until WIDTH) {
                val x = (i - OFFSET).toFloat() / (SAMPLES - 1)
                val strength = when {
                    x < .24f -> .42f * x / .24f
                    x < .48f -> .42f + .58f * (x - .24f) / .24f
                    x < .76f -> 1f - .58f * (x - .48f) / .28f
                    else -> .42f * (1f - x) / .24f
                }
                fun mix(channel: Int) = (255f - strength * (255 - channel)).roundToInt()
                pixels[i] = Color.rgb(mix(Color.red(tint)), mix(Color.green(tint)), mix(Color.blue(tint)))
            }
            fun strip(light: Gainmap) =
                Bitmap.createBitmap(pixels, WIDTH, 1, Bitmap.Config.ARGB_8888).apply {
                    gainmap = light
                }
            return Strips(tint, strip(normal), strip(sustained))
        }
    }
}
