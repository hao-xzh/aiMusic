package app.pipo.nativeapp.ui

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas as GraphicsCanvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint as GraphicsPaint
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.lerp
import kotlin.math.ln
import kotlin.math.roundToInt

private const val RampSamples = 256
private const val LeadingBands = 4
private const val LeadingSamples = RampSamples * LeadingBands
private const val StripWidth = LeadingSamples + RampSamples
private const val MaxGain = 1.8f

/** 两条纹理在歌词缓存内复用。只在已隔离的字形层上合成，保持笔画的原始 alpha。 */
internal class LyricHdr private constructor(
    private val ordinary: Bitmap,
    private val sustained: Bitmap,
) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        if (Build.VERSION.SDK_INT >= 29) blendMode = BlendMode.SRC_ATOP
    }
    private val solid = Rect(0, 0, 1, 1)
    private val destination = RectF()

    fun draw(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        sweepStart: Float,
        sweepEnd: Float,
        focus: Float,
        emphasis: Float,
    ): Boolean {
        if (!canvas.isHardwareAccelerated || focus * 255f < 0.5f) return false
        val right = left + width
        val bottom = top + height
        if (sweepEnd <= left) return false
        // 把已唱端也放进同一次采样。普通字形的笔画内部没有两块矩形拼接的边。
        // 超长单词超出纹理左端时，只在相同的纯色区补齐。
        val inSweep = sweepStart < right && sweepEnd > sweepStart
        val stripLeft = if (inSweep) sweepStart - (sweepEnd - sweepStart) * LeadingBands else right
        fun coat(strip: Bitmap, opacity: Float) {
            paint.alpha = (opacity * 255f).roundToInt().coerceIn(0, 255)
            if (paint.alpha == 0) return
            if (stripLeft > left) {
                destination.set(left, top, stripLeft, bottom)
                canvas.drawBitmap(strip, solid, destination, paint)
            }
            if (inSweep) {
                destination.set(stripLeft, top, sweepEnd, bottom)
                canvas.drawBitmap(strip, null, destination, paint)
            }
        }
        coat(ordinary, focus)
        if (emphasis > 0f) coat(sustained, focus * emphasis)
        return true
    }

    companion object {
        fun create(accent: Color): LyricHdr? {
            if (Build.VERSION.SDK_INT < 34) return null
            return try {
                val tint = if (accent == Color.Unspecified || accent.alpha == 0f) {
                    Color.Unspecified
                } else {
                    lerp(Color.White, accent.copy(alpha = 1f), 0.40f * accent.alpha)
                }
                LyricHdr(strip(1.30f, tint), strip(1.72f, tint))
            } catch (_: RuntimeException) {
                null
            }
        }

        @RequiresApi(34)
        private fun strip(sungGain: Float, tint: Color): Bitmap {
            // 色带本身完全不透明。字形和明暗过渡的 alpha 只来自原扫色遮罩一次。
            // 同一组色标保证左右端都是原白色，中段保留封面色，不用白色贴片遮掉它。
            val base = Bitmap.createBitmap(StripWidth, 1, Bitmap.Config.ARGB_8888)
            val brush = nativeSweepTransitionBrush(Color.White, Color.White, tint, LeadingSamples + 0.5f, StripWidth - 0.5f)
            val paint = GraphicsPaint()
            brush.applyTo(Size(StripWidth.toFloat(), 1f), paint, 1f)
            GraphicsCanvas(base.asImageBitmap()).drawRect(0f, 0f, StripWidth.toFloat(), 1f, paint)
            val gain = IntArray(StripWidth)
            val peak = sungGain + 0.08f
            val scale = 255f / ln(MaxGain)
            for (i in gain.indices) {
                val x = (i - LeadingSamples).coerceAtLeast(0).toFloat() / (RampSamples - 1)
                // 前沿只比已唱端略亮，沿整条羽化带连续回到 1 倍，两端斜率为零。
                val ratio = if (x < 0.24f) {
                    sungGain + (peak - sungGain) * smooth(x / 0.24f)
                } else {
                    peak - (peak - 1f) * smooth((x - 0.24f) / 0.76f)
                }
                val value = (scale * ln(ratio)).roundToInt().coerceIn(0, 255)
                gain[i] = value shl 24
            }
            val map = Bitmap.createBitmap(gain, StripWidth, 1, Bitmap.Config.ALPHA_8)
            base.gainmap = playerGainmap(map, MaxGain)
            return base
        }

        private fun smooth(value: Float): Float {
            val t = value.coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
    }
}
