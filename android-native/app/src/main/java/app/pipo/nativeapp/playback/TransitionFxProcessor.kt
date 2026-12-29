package app.pipo.nativeapp.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin

/**
 * 过渡效果目标值：主线程按过渡进度写入，音频线程读取并逐块平滑逼近。
 * 链路：input 增益 → 低通 → 高通 → dry 干声 + 拍同步回声发送（风格目录里的 input/lowpass/highpass/dry/echo）。
 * 全部处于中性值时等同直通。
 */
class TransitionFxState {
    @Volatile
    var lowpassHz: Float = BYPASS_LOWPASS_HZ
        private set

    @Volatile
    var highpassHz: Float = BYPASS_HIGHPASS_HZ
        private set

    @Volatile
    var input: Float = 1f
        private set

    @Volatile
    var dry: Float = 1f
        private set

    @Volatile
    var echoSend: Float = 0f
        private set

    @Volatile
    var echoDelayMs: Float = DEFAULT_ECHO_DELAY_MS
        private set

    @Volatile
    var echoFeedback: Float = 0.5f
        private set

    @Volatile
    var echoLowpassHz: Float = 3_500f
        private set

    fun set(
        lowpassHz: Float,
        highpassHz: Float,
        input: Float = 1f,
        dry: Float = 1f,
        echoSend: Float = 0f,
    ) {
        this.lowpassHz = lowpassHz.coerceIn(MIN_CUTOFF_HZ, BYPASS_LOWPASS_HZ)
        this.highpassHz = highpassHz.coerceIn(BYPASS_HIGHPASS_HZ, MAX_HIGHPASS_HZ)
        this.input = input.coerceIn(0f, 1f)
        this.dry = dry.coerceIn(0f, 1f)
        this.echoSend = echoSend.coerceIn(0f, 1f)
    }

    /** 回声参数在过渡开始时按上一首拍长设定（风格的 echoBeats × 拍长）。 */
    fun configureEcho(delayMs: Float, feedback: Float, lowpassHz: Float) {
        echoDelayMs = delayMs.coerceIn(MIN_ECHO_DELAY_MS, MAX_ECHO_DELAY_MS)
        echoFeedback = feedback.coerceIn(0f, MAX_ECHO_FEEDBACK)
        echoLowpassHz = lowpassHz.coerceIn(MIN_CUTOFF_HZ, BYPASS_LOWPASS_HZ)
    }

    fun reset() = set(BYPASS_LOWPASS_HZ, BYPASS_HIGHPASS_HZ)

    val isBypass: Boolean
        get() = lowpassHz >= BYPASS_LOWPASS_HZ - 1f && highpassHz <= BYPASS_HIGHPASS_HZ + 1f &&
            input >= 0.999f && dry >= 0.999f && echoSend <= 0.001f

    companion object {
        const val BYPASS_LOWPASS_HZ = 20_000f
        const val BYPASS_HIGHPASS_HZ = 20f
        const val MAX_ECHO_DELAY_MS = 2_000f
        private const val MIN_ECHO_DELAY_MS = 60f
        private const val DEFAULT_ECHO_DELAY_MS = 375f
        private const val MAX_ECHO_FEEDBACK = 0.85f
        private const val MIN_CUTOFF_HZ = 60f
        private const val MAX_HIGHPASS_HZ = 8_000f
    }
}

/**
 * 过渡效果处理器（二阶 Butterworth 低通/高通 + 输入/干声增益 + 拍同步回声）。挂在主/辅播放器
 * 音频链末端，由 [TransitionFxState] 驱动做 DJ 式扫频、低频交换与回声送出。
 *
 * - 参数每 [CHUNK_FRAMES] 帧平滑一次（频率在对数域），避免主线程 33ms 的阶梯造成拉链噪声。
 * - 直通 ↔ 处理之间用干湿比淡变切换；完全中性且干湿比归零后整块透传，零额外成本。
 * - flush（seek/换曲）清空滤波与回声状态，上一首的回声不会漏进下一首。
 */
@UnstableApi
class TransitionFxProcessor(
    private val state: TransitionFxState,
) : BaseAudioProcessor() {
    private var encoding: Int = C.ENCODING_INVALID
    private var channels: Int = 0
    private var sampleRate: Int = 0
    private var lpLogHz = ln(TransitionFxState.BYPASS_LOWPASS_HZ.toDouble())
    private var hpLogHz = ln(TransitionFxState.BYPASS_HIGHPASS_HZ.toDouble())
    private var inputGain = 1.0
    private var dryGain = 1.0
    private var echoSend = 0.0
    private var wet = 0.0
    internal val needsProcessing: Boolean get() = !state.isBypass || wet > 0.0
    private var smoothing = 0.0
    private val lp = Biquad()
    private val hp = Biquad()
    private var lpState = DoubleArray(0)
    private var hpState = DoubleArray(0)
    private var frame = DoubleArray(0)
    private var echoBuffer = DoubleArray(0)
    private var echoWrite = 0
    private var echoDelayFrames = 0
    private var echoDamp = DoubleArray(0)
    private var echoDampCoef = 0.0

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        return when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_24BIT,
            C.ENCODING_PCM_FLOAT -> {
                encoding = inputAudioFormat.encoding
                channels = inputAudioFormat.channelCount
                sampleRate = inputAudioFormat.sampleRate
                lpState = DoubleArray(channels * 2)
                hpState = DoubleArray(channels * 2)
                frame = DoubleArray(channels)
                echoDamp = DoubleArray(channels)
                echoBuffer = DoubleArray(0)
                smoothing = exp(-CHUNK_FRAMES / (sampleRate * SMOOTHING_SECONDS))
                inputAudioFormat
            }
            else -> AudioProcessor.AudioFormat.NOT_SET
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val pos = inputBuffer.position()
        val limit = inputBuffer.limit()
        val size = limit - pos
        if (size <= 0) return
        val out = replaceOutputBuffer(size)
        out.order(inputBuffer.order())
        val active = !state.isBypass
        if (!active && wet <= SILENT_WET) {
            resetToNeutral()
            out.put(inputBuffer)
            out.flip()
            return
        }
        val bytesPerSample = when (encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            else -> 4
        }
        val frameBytes = bytesPerSample * channels
        var frameInChunk = CHUNK_FRAMES
        while (limit - inputBuffer.position() >= frameBytes) {
            if (frameInChunk >= CHUNK_FRAMES) {
                frameInChunk = 0
                updateParameters(active)
            }
            for (ch in 0 until channels) frame[ch] = readSample(inputBuffer)
            val echoOn = echoDelayFrames > 0 && echoBuffer.isNotEmpty()
            for (ch in 0 until channels) {
                val dry = frame[ch]
                val filtered = hp.process(lp.process(dry * inputGain, lpState, ch * 2), hpState, ch * 2)
                var processed = filtered * dryGain
                if (echoOn) {
                    val length = echoBuffer.size / channels
                    val read = ((echoWrite - echoDelayFrames + length) % length) * channels + ch
                    val delayed = echoBuffer[read]
                    // 回声反馈路径一阶低通：每次重复更暗，像磁带回声而不是金属振铃。
                    echoDamp[ch] += (delayed - echoDamp[ch]) * echoDampCoef
                    echoBuffer[echoWrite * channels + ch] = filtered * echoSend + echoDamp[ch] * state.echoFeedback
                    processed += delayed
                }
                writeSample(out, dry + (processed - dry) * wet)
            }
            if (echoOn) echoWrite = (echoWrite + 1) % (echoBuffer.size / channels)
            frameInChunk += 1
        }
        inputBuffer.position(limit)
        out.flip()
    }

    override fun onFlush() {
        lpState.fill(0.0)
        hpState.fill(0.0)
        echoBuffer.fill(0.0)
        echoDamp.fill(0.0)
        echoWrite = 0
    }

    override fun onReset() {
        encoding = C.ENCODING_INVALID
        channels = 0
        sampleRate = 0
        echoBuffer = DoubleArray(0)
        resetToNeutral()
    }

    private fun resetToNeutral() {
        wet = 0.0
        inputGain = 1.0
        dryGain = 1.0
        echoSend = 0.0
        lpLogHz = ln(TransitionFxState.BYPASS_LOWPASS_HZ.toDouble())
        hpLogHz = ln(TransitionFxState.BYPASS_HIGHPASS_HZ.toDouble())
        lpState.fill(0.0)
        hpState.fill(0.0)
        echoBuffer.fill(0.0)
        echoDamp.fill(0.0)
        echoWrite = 0
        echoDelayFrames = 0
    }

    private fun updateParameters(active: Boolean) {
        val targetLp = ln(state.lowpassHz.toDouble())
        val targetHp = ln(state.highpassHz.toDouble())
        lpLogHz = targetLp + (lpLogHz - targetLp) * smoothing
        hpLogHz = targetHp + (hpLogHz - targetHp) * smoothing
        inputGain = state.input + (inputGain - state.input) * smoothing
        dryGain = state.dry + (dryGain - state.dry) * smoothing
        echoSend = state.echoSend + (echoSend - state.echoSend) * smoothing
        val targetWet = if (active) 1.0 else 0.0
        wet = targetWet + (wet - targetWet) * smoothing
        val nyquistGuard = sampleRate * NYQUIST_GUARD
        lp.setLowpass(exp(lpLogHz).coerceAtMost(nyquistGuard), sampleRate)
        hp.setHighpass(exp(hpLogHz).coerceAtMost(nyquistGuard), sampleRate)
        if (state.echoSend > 0f || echoSend > SILENT_WET) ensureEcho()
    }

    /** 首次需要回声时才分配延迟线；延迟时长按当前拍长更新（只在发送开始前生效最稳）。 */
    private fun ensureEcho() {
        val frames = (TransitionFxState.MAX_ECHO_DELAY_MS / 1000.0 * sampleRate).toInt() + 1
        if (echoBuffer.size != frames * channels) {
            echoBuffer = DoubleArray(frames * channels)
            echoWrite = 0
        }
        val wanted = (state.echoDelayMs / 1000.0 * sampleRate).toInt().coerceIn(1, frames - 1)
        // 回声已在发送时不改延迟，避免读指针跳变出咔哒声。
        if (echoDelayFrames == 0 || echoSend <= SILENT_WET) echoDelayFrames = wanted
        echoDampCoef = 1.0 - exp(-2.0 * PI * state.echoLowpassHz / sampleRate)
    }

    private fun readSample(input: ByteBuffer): Double = when (encoding) {
        C.ENCODING_PCM_16BIT -> input.short / 32768.0
        C.ENCODING_PCM_24BIT -> {
            val b0 = input.get().toInt() and 0xFF
            val b1 = input.get().toInt() and 0xFF
            val b2 = input.get().toInt()
            var s = (b2 shl 16) or (b1 shl 8) or b0
            if ((s and 0x800000) != 0) s = s or -0x1000000
            s / 8_388_608.0
        }
        else -> input.float.toDouble()
    }

    private fun writeSample(out: ByteBuffer, value: Double) {
        when (encoding) {
            C.ENCODING_PCM_16BIT ->
                out.putShort((value * 32768.0).coerceIn(-32768.0, 32767.0).toInt().toShort())
            C.ENCODING_PCM_24BIT -> {
                val s = (value * 8_388_608.0).coerceIn(-8_388_608.0, 8_388_607.0).toInt()
                out.put((s and 0xFF).toByte())
                out.put(((s ushr 8) and 0xFF).toByte())
                out.put(((s ushr 16) and 0xFF).toByte())
            }
            else -> out.putFloat(value.coerceIn(-1.0, 1.0).toFloat())
        }
    }

    /** RBJ biquad，Direct Form II transposed；每声道两格状态存在调用方数组里。 */
    private class Biquad {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0

        fun setLowpass(hz: Double, sampleRate: Int) {
            val w0 = 2.0 * PI * hz / sampleRate
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * BUTTERWORTH_Q)
            val a0 = 1.0 + alpha
            b0 = (1.0 - cosW) / 2.0 / a0
            b1 = (1.0 - cosW) / a0
            b2 = b0
            a1 = -2.0 * cosW / a0
            a2 = (1.0 - alpha) / a0
        }

        fun setHighpass(hz: Double, sampleRate: Int) {
            val w0 = 2.0 * PI * hz / sampleRate
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * BUTTERWORTH_Q)
            val a0 = 1.0 + alpha
            b0 = (1.0 + cosW) / 2.0 / a0
            b1 = -(1.0 + cosW) / a0
            b2 = b0
            a1 = -2.0 * cosW / a0
            a2 = (1.0 - alpha) / a0
        }

        fun process(x: Double, z: DoubleArray, offset: Int): Double {
            val y = b0 * x + z[offset]
            z[offset] = b1 * x - a1 * y + z[offset + 1]
            z[offset + 1] = b2 * x - a2 * y
            return y
        }
    }

    private companion object {
        private const val CHUNK_FRAMES = 32
        private const val SMOOTHING_SECONDS = 0.03
        private const val SILENT_WET = 1e-4
        private const val NYQUIST_GUARD = 0.45
        private const val BUTTERWORTH_Q = 0.7071
    }
}
