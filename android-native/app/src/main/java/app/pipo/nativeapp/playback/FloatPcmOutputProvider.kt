package app.pipo.nativeapp.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.ForwardingAudioOutput
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import java.nio.ByteBuffer
import kotlin.math.abs

/** Media3 的浮点链跳过自定义 AudioProcessor。在最终浮点输出上保留避让、转场和表头。 */
@UnstableApi
internal class FloatPcmOutputProvider(
    delegate: AudioOutputProvider,
    private val gain: PlaybackGain,
    private val transition: TransitionFxState,
    private val meterEnabled: Boolean,
) : ForwardingAudioOutputProvider(delegate) {
    override fun getOutputConfig(formatConfig: AudioOutputProvider.FormatConfig): AudioOutputProvider.OutputConfig {
        // Media3 的 Sonic 只接收 16 位样本；浮点流的主动变速交给 AudioTrack。
        val config = if (formatConfig.format.pcmEncoding == C.ENCODING_PCM_FLOAT) {
            formatConfig.buildUpon().setEnablePlaybackParameters(true).build()
        } else formatConfig
        return super.getOutputConfig(config)
    }

    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        val output = super.getAudioOutput(config)
        if (config.encoding != C.ENCODING_PCM_FLOAT) return output
        val format = AudioProcessor.AudioFormat(config.sampleRate, Integer.bitCount(config.channelMask), config.encoding)
        return FloatPcmOutput(output, format, gain, transition, meterEnabled)
    }
}

@UnstableApi
private class FloatPcmOutput(
    output: AudioOutput,
    format: AudioProcessor.AudioFormat,
    private val gain: PlaybackGain,
    transition: TransitionFxState,
    meterEnabled: Boolean,
) : ForwardingAudioOutput(output) {
    private val meter = if (meterEnabled) AmpAudioProcessor() else null
    private val gainProcessor = LoudnessGainProcessor(gain)
    private val effects = TransitionFxProcessor(transition)
    private var pending: ByteBuffer? = null

    init {
        listOfNotNull(meter, gainProcessor, effects).forEach {
            it.configure(format)
            it.flush(AudioProcessor.StreamMetadata.DEFAULT)
        }
    }

    override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
        // AudioTrack 可能只接收一部分；重试同一块时复用处理结果，不再次应用增益或回声。
        val samples = pending ?: process(buffer).also { pending = it }
        val start = samples.position()
        val complete = super.write(samples, encodedAccessUnitCount, presentationTimeUs)
        if (samples !== buffer) buffer.position(buffer.position() + samples.position() - start)
        if (complete) pending = null
        return complete
    }

    private fun process(buffer: ByteBuffer): ByteBuffer {
        meter?.publishAmplitude(buffer)
        val changeGain = abs(gain.gainLinear - 1f) >= 0.001f
        if (!changeGain && !effects.needsProcessing) return buffer
        var samples = buffer.duplicate().order(buffer.order())
        if (changeGain) {
            gainProcessor.queueInput(samples)
            samples = gainProcessor.output
        }
        if (effects.needsProcessing) {
            effects.queueInput(samples)
            samples = effects.output
        }
        return samples
    }

    override fun flush() {
        pending = null
        effects.flush(AudioProcessor.StreamMetadata.DEFAULT)
        super.flush()
    }
}
