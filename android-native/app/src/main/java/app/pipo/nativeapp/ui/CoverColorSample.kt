package app.pipo.nativeapp.ui

import android.graphics.Bitmap
import kotlin.math.cbrt
import kotlin.math.pow
import kotlin.math.roundToInt

private const val THUMBNAIL_EDGE = 48
private const val BODY_GRID = 24
private const val CLUSTER_DISTANCE_SQUARED = 20 * 20
private val seamOffsets = floatArrayOf(0f, -0.035f, 0.035f, -0.075f, 0.075f, -0.13f)
private val seamWeights = floatArrayOf(1.30f, 1.15f, 1f, 0.80f, 0.60f, 0.55f)

internal fun sampleCoverColors(bitmap: Bitmap): EdgeColors =
    sampleCoverColors(bitmap, bitmap.width, bitmap.height)

internal fun sampleCoverColors(bitmap: Bitmap, sourceWidth: Int, sourceHeight: Int): EdgeColors =
    CoverColorSample.fromBitmap(
        bitmap,
        sourceWidth.coerceAtLeast(1).toFloat() / sourceHeight.coerceAtLeast(1),
    ).full

internal fun EdgeColors.forCoverCrop(
    aspectRatio: Float,
    zoom: Float = 1f,
    bottomSeam: Float = BottomCoverSeam,
    rightSeam: Float = RightCoverSeam,
): EdgeColors = coverSample?.project(aspectRatio, zoom, bottomSeam, rightSeam) ?: this

internal fun coverSampleSize(width: Int, height: Int): Pair<Int, Int> {
    val scale = (THUMBNAIL_EDGE.toFloat() / maxOf(width, height, 1)).coerceAtMost(1f)
    return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
}

internal class CoverColorSample private constructor(
    private val aspectRatio: Float,
    private val width: Int,
    private val height: Int,
    private val pixels: IntArray,
    private val lab: IntArray,
) {
    val full: EdgeColors by lazy {
        Crop(1f, 1f).palette(BottomCoverSeam, RightCoverSeam)
    }

    fun project(aspectRatio: Float, zoom: Float, bottomSeam: Float, rightSeam: Float): EdgeColors {
        val ratio = aspectRatio.takeIf { it.isFinite() && it > 0f } ?: this.aspectRatio
        val scale = zoom.takeIf { it.isFinite() && it > 0f } ?: 1f
        val bottom = bottomSeam.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: BottomCoverSeam
        val right = rightSeam.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: RightCoverSeam
        if (ratio == this.aspectRatio && scale == 1f && bottom == BottomCoverSeam && right == RightCoverSeam) {
            return full
        }
        return crop(ratio, scale).palette(bottom, right)
    }

    private fun crop(ratio: Float, scale: Float) = Crop(
        width = minOf(1f, ratio / aspectRatio) / scale,
        height = minOf(1f, aspectRatio / ratio) / scale,
    )

    // 复用缩略图和封面的实际裁切，中心附近的像素权重更高，降低云彩等局部高光的影响。
    fun controlRgb(
        ratio: Float, zoom: Float, centerX: Float, centerY: Float, radiusX: Float, radiusY: Float,
    ): IntArray? {
        val crop = crop(ratio, zoom)
        var red = 0
        var green = 0
        var blue = 0
        var total = 0
        for (dy in -2..2) for (dx in -2..2) {
            val index = crop.index(centerX + dx * radiusX / 2f, centerY + dy * radiusY / 2f)
            if (!opaqueEnough(index)) continue
            val pixel = pixels[index]
            val weight = (3 - kotlin.math.abs(dx)) * (3 - kotlin.math.abs(dy)) * (pixel ushr 24)
            red += (pixel ushr 16 and 255) * weight
            green += (pixel ushr 8 and 255) * weight
            blue += (pixel and 255) * weight
            total += weight
        }
        return if (total == 0) null else intArrayOf(red / total, green / total, blue / total)
    }

    private inner class Crop(private val width: Float, private val height: Float) {
        fun palette(bottomSeam: Float, rightSeam: Float): EdgeColors {
            val bodySamples = IntArray(BODY_GRID * BODY_GRID) { cell ->
                index((cell % BODY_GRID + 0.5f) / BODY_GRID, (cell / BODY_GRID + 0.5f) / BODY_GRID)
            }
            val groups = groups(bodySamples, gridWidth = BODY_GRID)
            val ambient = groups.maxByOrNull { it.bodyScore }?.representative(bodySamples)
            val accent = groups
                .filter {
                    it.weight >= bodySamples.size * 0.09f && it.neighborWeight >= it.weight * 1.20f &&
                        it.chroma >= 18f && it.lightness in 45f..247f
                }
                .maxByOrNull { it.bodyScore * (0.9f + (it.chroma / 180f).coerceAtMost(0.25f)) }
                ?.representative(bodySamples)

            val bottom = boundary(Side.Bottom, bottomSeam, ambient)
            val right = boundary(Side.Right, rightSeam, ambient)
            return EdgeColors(
                top = boundary(Side.Bottom, 0.08f, ambient).middle,
                bottom = bottom.surface,
                right = right.surface,
                left = boundary(Side.Right, 0.08f, ambient).middle,
                lower = bottom.surface,
                seam = bottom.middle,
                accent = accent,
                ambient = ambient,
                rightUpper = right.start,
                rightMiddle = right.middle,
                rightLower = right.end,
                bottomLeft = bottom.start,
                bottomMiddle = bottom.middle,
                bottomRight = bottom.end,
                bottomSurface = bottom.surface,
                rightSurface = right.surface,
            ).also { edges ->
                edges.coverSample = this@CoverColorSample
                // Quantiles of the visible lower band ignore isolated highlights and tiny print.
                val band = bodySamples.copyOfRange(17 * BODY_GRID, 23 * BODY_GRID)
                var count = 0
                for (index in band.indices) {
                    val pixel = band[index]
                    if (opaqueEnough(pixel)) band[count++] = labL(lab[pixel])
                }
                if (count > 0) {
                    band.sort(0, count)
                    edges.titleLightness = band[count / 8]..band[count - 1 - count / 8]
                }
            }
        }

        private fun boundary(side: Side, position: Float, ambient: IntArray?): BoundaryColors {
            val lines = 30
            val bands = seamOffsets.size
            val samples = IntArray(lines * bands) { cell ->
                val depth = position + seamOffsets[cell % bands] * (if (position < 0.5f) -1f else 1f)
                seamIndex(side, (cell / bands + 0.5f) / lines, depth.coerceIn(0.02f, 0.98f))
            }
            val candidates = groups(samples, sampleWeights = seamWeights)

            fun pick(start: Int, end: Int, local: Boolean): IntArray? {
                val span = end - start
                var bestScore = 0f
                var best: ColorGroup? = null
                for (group in candidates) {
                    var covered = 0
                    var exact = 0f
                    var deep = 0
                    var across = 0
                    var run = 0
                    var longest = 0
                    for (line in start until end) {
                        val offset = line * bands
                        val meetsSeam = (0..2).count { group.follows(samples[offset + it]) } >= 2
                        val reachesIn = group.follows(samples[offset + 3]) || group.follows(samples[offset + 5])
                        val reachesOut = group.follows(samples[offset + 2]) && group.follows(samples[offset + 4])
                        if (!meetsSeam || (!reachesIn && !reachesOut)) {
                            run = 0
                            continue
                        }
                        covered++
                        if (reachesIn) deep++
                        if (reachesOut) across++
                        longest = maxOf(longest, ++run)
                        for (band in 0 until bands) {
                            if (group.matches(samples[offset + band])) exact += seamWeights[band]
                        }
                    }
                    val supported = if (local) {
                        covered >= span * 0.50f && longest >= span * 0.40f && deep >= span * 0.30f
                    } else {
                        covered >= span / 3f && longest >= span * 0.23f && deep >= span * 0.23f
                    }
                    // 覆盖和连贯长度优先，往封面两侧延伸的同色区域可压过孤立亮斑或窄边框。
                    val continuity = covered * 2f + longest + deep * 1.4f + across * 0.6f
                    val saturationPenalty = (group.chroma / 60f).coerceIn(0f, 1f) * (span - covered) * 0.35f
                    val score = continuity + exact * 0.12f - saturationPenalty
                    if (supported && score > bestScore) {
                        bestScore = score
                        best = group
                    }
                }
                return best?.representative(samples, start * bands, end * bands)
            }

            val surface = pick(0, lines, local = false) ?: ambient
            return BoundaryColors(
                surface,
                pick(0, 12, local = true) ?: surface,
                pick(9, 21, local = true) ?: surface,
                pick(18, lines, local = true) ?: surface,
            )
        }

        private fun seamIndex(side: Side, along: Float, depth: Float): Int = when (side) {
            Side.Bottom -> index(along, depth.coerceIn(0f, 1f))
            Side.Right -> index(depth.coerceIn(0f, 1f), along)
        }

        fun index(x: Float, y: Float): Int {
            // Inverse of centered ContentScale.Crop followed by a centered zoom.
            val sourceX = (x - 0.5f) * width + 0.5f
            val sourceY = (y - 0.5f) * height + 0.5f
            if (sourceX !in 0f..1f || sourceY !in 0f..1f) return -1
            val column = (sourceX * this@CoverColorSample.width).toInt().coerceAtMost(this@CoverColorSample.width - 1)
            val row = (sourceY * this@CoverColorSample.height).toInt().coerceAtMost(this@CoverColorSample.height - 1)
            return row * this@CoverColorSample.width + column
        }
    }

    private fun groups(samples: IntArray, sampleWeights: FloatArray? = null, gridWidth: Int? = null): List<ColorGroup> {
        val groups = ArrayList<ColorGroup>()
        samples.forEachIndexed { index, pixel ->
            if (!opaqueEnough(pixel)) return@forEachIndexed
            val color = lab[pixel]
            var closest: ColorGroup? = null
            var distanceLimit = CLUSTER_DISTANCE_SQUARED + 1
            for (group in groups) {
                val distance = labDistanceSquared(color, group.seed)
                if (distance >= distanceLimit) continue
                closest = group
                distanceLimit = distance
                if (distance == 0) break
            }
            val group = closest ?: ColorGroup(color).also { groups.add(it) }
            val coverage = (pixels[pixel] ushr 24) / 255f
            val sampleWeight = sampleWeights?.let { it[index % it.size] } ?: 1f
            group.add(color, coverage * sampleWeight)
            if (gridWidth != null) {
                val hasLeft = index % gridWidth != 0 && isSimilar(samples[index - 1], color)
                val hasAbove = index >= gridWidth && isSimilar(samples[index - gridWidth], color)
                if (hasLeft) group.neighborWeight += coverage
                if (hasAbove) group.neighborWeight += coverage
            }
        }
        return groups
    }

    private fun opaqueEnough(pixel: Int): Boolean = pixel >= 0 && (pixels[pixel] ushr 24) >= 32
    private fun isSimilar(pixel: Int, color: Int): Boolean =
        opaqueEnough(pixel) && labDistanceSquared(color, lab[pixel]) <= CLUSTER_DISTANCE_SQUARED

    private inner class ColorGroup(val seed: Int) {
        var weight = 0f
            private set
        var neighborWeight = 0f
        val bodyScore: Float get() = weight + neighborWeight * 0.28f
        private var lightnessSum = 0f
        private var aSum = 0f
        private var bSum = 0f
        val lightness: Float get() = lightnessSum / weight
        private val a: Float get() = aSum / weight
        private val b: Float get() = bSum / weight
        val chroma: Float get() = kotlin.math.hypot(a - 128f, b - 128f)

        fun add(color: Int, weight: Float) {
            this.weight += weight
            lightnessSum += labL(color) * weight
            aSum += labA(color) * weight
            bSum += labB(color) * weight
        }

        fun matches(pixel: Int): Boolean = isSimilar(pixel, seed)

        fun follows(pixel: Int): Boolean {
            if (!opaqueEnough(pixel)) return false
            val other = lab[pixel]
            if (labDistanceSquared(seed, other) <= CLUSTER_DISTANCE_SQUARED) return true
            // 同色背景的阴影和高光可共同投票，但中性色不能借用邻近彩色的票。
            val da = labA(seed) - labA(other)
            val db = labB(seed) - labB(other)
            val dl = labL(seed) - labL(other)
            fun chromatic(value: Int): Boolean {
                val a = labA(value) - 128
                val b = labB(value) - 128
                return a * a + b * b >= 16 * 16
            }
            return chromatic(seed) && chromatic(other) && dl * dl / 3 + da * da + db * db <= 26 * 26
        }

        fun representative(samples: IntArray, start: Int = 0, end: Int = samples.size): IntArray? {
            val center = packLab(lightness.roundToInt(), a.roundToInt(), b.roundToInt())
            var best = -1
            var closest = Int.MAX_VALUE
            for (i in start until end) {
                val pixel = samples[i]
                if (!matches(pixel)) continue
                val distance = labDistanceSquared(center, lab[pixel])
                if (distance < closest) {
                    best = pixel
                    closest = distance
                    if (distance == 0) break
                }
            }
            return pixels.getOrNull(best)?.let {
                val rgb = intArrayOf(it ushr 16 and 255, it ushr 8 and 255, it and 255)
                if (chroma < 7f) {
                    val gray = (0.2126f * rgb[0] + 0.7152f * rgb[1] + 0.0722f * rgb[2]).roundToInt()
                    intArrayOf(gray, gray, gray)
                } else rgb
            }
        }
    }

    companion object {
        fun fromBitmap(bitmap: Bitmap, aspectRatio: Float): CoverColorSample {
            val (width, height) = coverSampleSize(bitmap.width, bitmap.height)
            val scaled = Bitmap.createScaledBitmap(bitmap, width, height, true)
            try {
                val readable = if (scaled.config == Bitmap.Config.HARDWARE) {
                    checkNotNull(scaled.copy(Bitmap.Config.ARGB_8888, false))
                } else {
                    scaled
                }
                val pixels = IntArray(width * height)
                try {
                    readable.getPixels(pixels, 0, width, 0, 0, width, height)
                } finally {
                    if (readable !== scaled) readable.recycle()
                }
                return CoverColorSample(aspectRatio, width, height, pixels, IntArray(pixels.size) { toLab(pixels[it]) })
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
        }
    }
}

private enum class Side { Bottom, Right }
private data class BoundaryColors(val surface: IntArray?, val start: IntArray?, val middle: IntArray?, val end: IntArray?)

private val srgbToLinear = FloatArray(256) {
    val value = it / 255f
    if (value <= 0.04045f) value / 12.92f else ((value + 0.055f) / 1.055f).pow(2.4f)
}

internal fun coverLinearLuminance(pixel: Int): Float =
    0.2126f * srgbToLinear[pixel ushr 16 and 255] +
        0.7152f * srgbToLinear[pixel ushr 8 and 255] +
        0.0722f * srgbToLinear[pixel and 255]

private fun toLab(argb: Int): Int {
    val r = srgbToLinear[argb ushr 16 and 255]
    val g = srgbToLinear[argb ushr 8 and 255]
    val b = srgbToLinear[argb and 255]
    val l = cbrt(0.41222147f * r + 0.53633255f * g + 0.05144599f * b)
    val m = cbrt(0.21190350f * r + 0.68069955f * g + 0.10739696f * b)
    val s = cbrt(0.08830246f * r + 0.28171884f * g + 0.62997870f * b)
    return packLab(
        ((0.21045426f * l + 0.79361779f * m - 0.00407205f * s) * 255f).roundToInt().coerceIn(0, 255),
        ((1.97799850f * l - 2.42859221f * m + 0.45059371f * s) * 255f + 128f).roundToInt(),
        ((0.02590404f * l + 0.78277177f * m - 0.80867577f * s) * 255f + 128f).roundToInt(),
    )
}

private fun packLab(l: Int, a: Int, b: Int): Int = (l shl 16) or (a shl 8) or b
private fun labL(color: Int): Int = color ushr 16 and 255
private fun labA(color: Int): Int = color ushr 8 and 255
private fun labB(color: Int): Int = color and 255

private fun labDistanceSquared(first: Int, second: Int): Int {
    val dl = labL(first) - labL(second)
    val da = labA(first) - labA(second)
    val db = labB(first) - labB(second)
    return dl * dl + da * da + db * db
}
