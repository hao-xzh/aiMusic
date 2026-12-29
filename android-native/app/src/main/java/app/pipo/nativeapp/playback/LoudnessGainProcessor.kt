package app.pipo.nativeapp.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * 响度对齐增益处理器 —— 挂在 ExoPlayer 的 audio 渲染链上,按 [PlaybackGain] 的当前增益缩放 PCM。
 *
 * 使用选定的整曲固定增益；较轻音源只有在完整响度及峰值测量通过后才允许补偿。
 * 不按 PCM 块实时追平，避免压低副歌、抬高主歌，以及 seek 后重新调平造成音量起伏。
 * 拼接条目的流标记增益（已烘焙）优先，不重复衰减。
 *
 * 增益在选择时受整曲峰值余量限制，PCM 写出仍保留数值范围保护。gain≈1 时整块透传。
 * 支持 16-bit / 24-bit / 32-bit float；其它格式返回 NOT_SET 让 Media3 跳过本层
 * (绝不因某首歌的输出格式把播放链带崩)。
 *
 * 与 [AmpAudioProcessor] 并列在链上、职责分离:Amp 只旁路读 RMS 驱动视觉,本处理器只缩放输出。
 */
@UnstableApi
class LoudnessGainProcessor(
    private val gain: PlaybackGain,
) : BaseAudioProcessor() {
    private var encoding: Int = 0

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        return when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_24BIT,
            C.ENCODING_PCM_FLOAT -> {
                encoding = inputAudioFormat.encoding
                inputAudioFormat
            }
            else -> AudioProcessor.AudioFormat.NOT_SET
        }
    }

    /** sink 换配置（新流开始）或 seek 时 flush：流标记暂存的增益在这里生效，正好切在流边界。 */
    override fun onFlush() {
        gain.latchPendingStreamGain()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val pos = inputBuffer.position()
        val limit = inputBuffer.limit()
        val size = limit - pos
        if (size <= 0) return
        val g = gain.gainLinear
        val out = replaceOutputBuffer(size)
        out.order(inputBuffer.order())
        if (kotlin.math.abs(g - 1f) < 0.001f) {
            // 无衰减:整块透传
            inputBuffer.position(pos)
            out.put(inputBuffer)
        } else {
            process(inputBuffer, out, limit, g)
        }
        out.flip()
        inputBuffer.position(limit)
    }

    private fun process(input: ByteBuffer, out: ByteBuffer, limit: Int, g: Float) {
        when (encoding) {
            C.ENCODING_PCM_16BIT -> {
                while (limit - input.position() >= 2) {
                    val s = input.short
                    out.putShort((s * g).coerceIn(-32768f, 32767f).toInt().toShort())
                }
            }
            C.ENCODING_PCM_FLOAT -> {
                while (limit - input.position() >= 4) {
                    val f = input.float
                    out.putFloat((f * g).coerceIn(-1f, 1f))
                }
            }
            C.ENCODING_PCM_24BIT -> {
                // 24-bit signed little-endian(与 AmpAudioProcessor.rms24 一致)
                while (limit - input.position() >= 3) {
                    val b0 = input.get().toInt() and 0xFF
                    val b1 = input.get().toInt() and 0xFF
                    val b2 = input.get().toInt()
                    var s = (b2 shl 16) or (b1 shl 8) or b0
                    if ((s and 0x800000) != 0) s = s or -0x1000000
                    val scaled = (s * g).coerceIn(-8388608f, 8388607f).toInt()
                    out.put((scaled and 0xFF).toByte())
                    out.put(((scaled ushr 8) and 0xFF).toByte())
                    out.put(((scaled ushr 16) and 0xFF).toByte())
                }
            }
        }
    }
}
