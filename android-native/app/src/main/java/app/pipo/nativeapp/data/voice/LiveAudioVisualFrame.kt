package app.pipo.nativeapp.data.voice

internal data class LiveAudioVisualFrame(val level: Float, val waveform: List<Float>) {
    companion object {
        const val POINT_COUNT = 64
        val Silence = LiveAudioVisualFrame(0f, List(POINT_COUNT) { 0f })
    }
}

/** 仅保留最近 40ms 的 PCM16；不足一窗时，时间轴左侧自然补零。 */
internal class LiveWaveformSampler {
    private val samples = ShortArray(WINDOW_SAMPLES)
    private var writeIndex = 0

    fun append(pcm: ByteArray) {
        for (index in 0 until pcm.size - 1 step 2) {
            append(((pcm[index].toInt() and 0xff) or (pcm[index + 1].toInt() shl 8)).toShort())
        }
    }

    fun append(sample: Short) {
        samples[writeIndex] = sample
        writeIndex = (writeIndex + 1) % WINDOW_SAMPLES
    }

    fun clear() {
        samples.fill(0)
        writeIndex = 0
    }

    fun snapshot(level: Float): LiveAudioVisualFrame = LiveAudioVisualFrame(
        level = level,
        waveform = List(LiveAudioVisualFrame.POINT_COUNT) { point ->
            var sum = 0
            val start = writeIndex + point * SAMPLES_PER_POINT
            repeat(SAMPLES_PER_POINT) { offset ->
                sum += samples[(start + offset) % WINDOW_SAMPLES].toInt()
            }
            sum.toFloat() / (SAMPLES_PER_POINT * 32768f)
        },
    )

    private companion object {
        const val WINDOW_SAMPLES = 960 // 24kHz 的 40ms，固定占用 1920 字节 PCM。
        const val SAMPLES_PER_POINT = WINDOW_SAMPLES / LiveAudioVisualFrame.POINT_COUNT
    }
}
