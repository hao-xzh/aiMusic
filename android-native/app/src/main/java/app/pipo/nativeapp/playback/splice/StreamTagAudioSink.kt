package app.pipo.nativeapp.playback.splice

import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.common.MimeTypes
import androidx.media3.common.C
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import app.pipo.nativeapp.playback.PlaybackGain
import app.pipo.nativeapp.DiagnosticsLogStore
import java.nio.ByteBuffer

/**
 * 在流边界精确切换响度增益：每个新流的格式到达 sink 时（configure）先把它的 [StreamTag]
 * 暂存到 [PlaybackGain]；DefaultAudioSink 把上一条流全部排空、换成新配置时会 flush 整条处理链，
 * LoudnessGainProcessor 在 flush 时生效暂存值——新增益正好从新流第一个样本开始。
 */
@UnstableApi
internal class StreamTagAudioSink(
    sink: AudioSink,
    private val gain: PlaybackGain,
    private val onPcmEncoding: (Int) -> Unit,
) : ForwardingAudioSink(sink) {
    private var latchOnFirstFloatBuffer = false

    // Media3 1.11：三参 configure 已是 final 并转调这个重载，流边界只在这里拦。
    override fun configure(config: AudioSink.AudioSinkConfig) {
        gain.setPendingStreamGain((config.format.customData as? StreamTag)?.gainLinear)
        super.configure(config)
        val format = config.format
        latchOnFirstFloatBuffer = format.sampleMimeType == MimeTypes.AUDIO_RAW &&
            Util.isEncodingHighResolutionPcm(format.pcmEncoding)
        onPcmEncoding(when {
            format.sampleMimeType != MimeTypes.AUDIO_RAW -> C.ENCODING_INVALID
            latchOnFirstFloatBuffer -> C.ENCODING_PCM_FLOAT
            else -> C.ENCODING_PCM_16BIT
        })
        DiagnosticsLogStore.record(area = "playback_diag", event = "audio_sink_input", fields = mapOf(
            "mime" to format.sampleMimeType, "sampleRate" to format.sampleRate,
            "pcmEncoding" to format.pcmEncoding, "channels" to format.channelCount,
        ))
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        // 高位深流绕过了 Media3 的整数处理链，其流标记需要在第一个解码缓冲区上生效。
        if (latchOnFirstFloatBuffer) {
            gain.latchPendingStreamGain()
            latchOnFirstFloatBuffer = false
        }
        return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }
}
