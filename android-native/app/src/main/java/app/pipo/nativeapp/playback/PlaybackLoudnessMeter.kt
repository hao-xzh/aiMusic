package app.pipo.nativeapp.playback

import android.media.AudioFormat
import app.pipo.nativeapp.data.studio.local.LocalStudioAudio
import app.pipo.nativeapp.data.studio.local.LocalStudioException
import app.pipo.nativeapp.data.studio.local.LocalStudioMetering
import java.io.File
import kotlin.math.log10

internal data class PlaybackLoudnessMeasurement(
    val integratedLufs: Double,
    val truePeakDb: Double,
    val durationSeconds: Double,
    val channels: Int,
)

internal object PlaybackLoudnessMeter {
    private class UnknownChannelLayout : Exception()

    fun measure(file: File, check: () -> Unit): PlaybackLoudnessMeasurement? {
        check()
        var meter: LocalStudioMetering.PcmMeter? = null
        var channelMask: Int? = null
        try {
            LocalStudioAudio.stream(file, check = check) { block ->
                val current = meter ?: run {
                    val weights = channelWeights(block.channels, block.channelMask) ?: throw UnknownChannelLayout()
                    channelMask = block.channelMask
                    LocalStudioMetering.PcmMeter(block.sampleRate, block.channels, weights).also { meter = it }
                }
                if (block.channelMask != channelMask) {
                    throw LocalStudioException("metering_format_mismatch", "计量期间声道布局发生变化。")
                }
                current.consume(block, check)
            }
        } catch (_: UnknownChannelLayout) {
            check()
            return null
        }
        check()
        val result = meter ?: return null
        result.finish(check)
        val integrated = result.integrated ?: return null
        val peak = 20 * log10(result.truePeak)
        val duration = result.frame.toDouble() / result.rate
        if (!integrated.isFinite() || !peak.isFinite() || !duration.isFinite() || duration <= 0) return null
        return PlaybackLoudnessMeasurement(integrated, peak, duration, result.channels)
    }

    private fun channelWeights(channels: Int, mask: Int?): DoubleArray? {
        if (mask == null || mask == AudioFormat.CHANNEL_INVALID || mask == AudioFormat.CHANNEL_OUT_DEFAULT) {
            return if (channels in 1..2) DoubleArray(channels) { 1.0 } else null
        }
        // Android position-mask bits, low to high, specify interleaved PCM order.
        // Only these unambiguous horizontal positions are supported; do not infer a layout by channel count.
        val positions = intArrayOf(
            AudioFormat.CHANNEL_OUT_FRONT_LEFT,
            AudioFormat.CHANNEL_OUT_FRONT_RIGHT,
            AudioFormat.CHANNEL_OUT_FRONT_CENTER,
            AudioFormat.CHANNEL_OUT_LOW_FREQUENCY,
            AudioFormat.CHANNEL_OUT_BACK_LEFT,
            AudioFormat.CHANNEL_OUT_BACK_RIGHT,
            AudioFormat.CHANNEL_OUT_SIDE_LEFT,
            AudioFormat.CHANNEL_OUT_SIDE_RIGHT,
        )
        val supported = positions.fold(0) { bits, position -> bits or position }
        if (mask and supported.inv() != 0 || Integer.bitCount(mask) != channels) return null
        val present = positions.filter { mask and it != 0 }
        return DoubleArray(channels) { index ->
            when (present[index]) {
                AudioFormat.CHANNEL_OUT_LOW_FREQUENCY -> 0.0
                AudioFormat.CHANNEL_OUT_BACK_LEFT, AudioFormat.CHANNEL_OUT_BACK_RIGHT,
                AudioFormat.CHANNEL_OUT_SIDE_LEFT, AudioFormat.CHANNEL_OUT_SIDE_RIGHT -> 1.41
                else -> 1.0
            }
        }
    }
}
