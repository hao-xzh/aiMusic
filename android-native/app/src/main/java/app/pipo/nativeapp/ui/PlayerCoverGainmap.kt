package app.pipo.nativeapp.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.Rect
import androidx.annotation.RequiresApi
import kotlin.math.roundToInt

private const val MaxCoverEdge = 2048
private const val MaxGainmapEdge = 256
private const val PeakCoverGain = 1.55f
private const val HighlightStart = 0.40f
private const val HighlightFull = 0.91f

@RequiresApi(34)
internal fun playerCoverWithGainmap(source: Bitmap): Bitmap? {
    if (source.isRecycled) return null

    var baseCopy: Bitmap? = null
    var gainmapContents: Bitmap? = null
    try {
        val nativeGainmap = source.gainmap
        if (nativeGainmap != null) {
            return source.takeUnless { nativeGainmap.gainmapContents.isRecycled }
        }
        val width = source.width
        val height = source.height
        if (width !in 1..MaxCoverEdge || height !in 1..MaxCoverEdge) return null

        val config = source.config
        val colorSpace = source.colorSpace as? ColorSpace.Rgb ?: return null
        if (colorSpace.getMaxValue(0) > 1f ||
            colorSpace == ColorSpace.get(ColorSpace.Named.BT2020_HLG) ||
            colorSpace == ColorSpace.get(ColorSpace.Named.BT2020_PQ)
        ) return null

        val readable = if (config == Bitmap.Config.HARDWARE) {
            val readbackConfig = if (colorSpace.isWideGamut) Bitmap.Config.RGBA_F16 else Bitmap.Config.ARGB_8888
            source.copy(readbackConfig, false)?.also { baseCopy = it } ?: return null
        } else {
            source
        }

        val scale = minOf(0.25f, MaxGainmapEdge.toFloat() / maxOf(width, height))
        val mapWidth = (width * scale).roundToInt().coerceAtLeast(1)
        val mapHeight = (height * scale).roundToInt().coerceAtLeast(1)
        val pixels = sampleCoverHighlights(readable, mapWidth, mapHeight) ?: return null

        val output = baseCopy ?: source.copy(config ?: Bitmap.Config.ARGB_8888, false)
            ?.also { baseCopy = it } ?: return null
        val map = Bitmap.createBitmap(pixels, mapWidth, mapHeight, Bitmap.Config.ALPHA_8)
        gainmapContents = map
        output.gainmap = playerGainmap(map, PeakCoverGain)
        baseCopy = null
        gainmapContents = null
        return output
    } catch (_: RuntimeException) {
        return null
    } catch (_: OutOfMemoryError) {
        return null
    } finally {
        baseCopy?.recycle()
        gainmapContents?.recycle()
    }
}

private fun sampleCoverHighlights(source: Bitmap, width: Int, height: Int): IntArray? {
    val pixels = IntArray(width * height)
    val sample = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
        Canvas(sample).drawBitmap(source, null, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
        sample.getPixels(pixels, 0, width, 0, 0, width, height)
    } finally {
        sample.recycle()
    }

    var hasHighlight = false
    for (index in pixels.indices) {
        val pixel = pixels[index]
        val luminance = coverLinearLuminance(pixel)
        val ramp = ((luminance - HighlightStart) / (HighlightFull - HighlightStart)).coerceIn(0f, 1f)
        val smoothGain = ramp * ramp * (3f - 2f * ramp)
        // Android 在对数空间插值增益。0 对应原始 SDR 亮度。
        val gain = (smoothGain * (pixel ushr 24)).roundToInt()
        if (gain > 0) hasHighlight = true
        pixels[index] = gain shl 24
    }
    return pixels.takeIf { hasHighlight }
}
