package app.pipo.nativeapp.playback

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioOutputProvider
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Converts only the sample representation, leaving Media3's frame count and timing intact. */
@UnstableApi
internal class OriginalAudioOutputPcmConversion(
    config: AudioOutputProvider.OutputConfig,
    targetEncoding: Int,
) {
    private val isFloat = config.encoding == C.ENCODING_PCM_FLOAT
    private val isPacked24 = targetEncoding == C.ENCODING_PCM_24BIT
    private val channels = Integer.bitCount(config.channelMask)
    private val inputFrameSize = Util.getPcmFrameSize(config.encoding, channels)
    private val outputFrameSize = Util.getPcmFrameSize(targetEncoding, channels)
    private var inputStart = 0
    private var converted = ByteBuffer.allocateDirect(0)

    fun convert(input: ByteBuffer): ByteBuffer {
        if (converted.hasRemaining()) return converted

        inputStart = input.position()
        val size = input.remaining() / inputFrameSize * outputFrameSize
        if (converted.capacity() < size) {
            converted = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
        }
        converted.clear()
        val samples = input.duplicate().order(ByteOrder.nativeOrder())
        while (samples.hasRemaining()) {
            val sample = if (isFloat) floatToInt32(samples.float) else samples.short.toInt() shl 16
            if (isPacked24) {
                converted.put((sample shr 8).toByte())
                converted.put((sample shr 16).toByte())
                converted.put((sample shr 24).toByte())
            } else {
                converted.putInt(sample)
            }
        }
        converted.flip()
        return converted
    }

    fun advanceInput(input: ByteBuffer) {
        val writtenFrames = converted.position() / outputFrameSize
        input.position(inputStart + writtenFrames * inputFrameSize)
    }

    fun flush() {
        converted.limit(0)
    }

    private fun floatToInt32(sample: Float): Int = (sample.toDouble() * 2_147_483_648.0).toInt()
}
