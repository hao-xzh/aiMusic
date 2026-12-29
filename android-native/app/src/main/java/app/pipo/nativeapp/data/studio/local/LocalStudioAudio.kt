package app.pipo.nativeapp.data.studio.local

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.system.Os
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

object LocalStudioAudio {
    private val maxSamples = (Runtime.getRuntime().maxMemory() / 12).coerceIn(4L shl 20, 32L shl 20).toInt()
    val tools = setOf("render_song", "render_preview",
        "set_fx_chain", "write_automation", "set_routing", "freeze_track")
    private const val BLOCK_FRAMES = 4096

    fun read(file: File, startFrame: Long = 0, frameCount: Long? = null, targetRate: Int? = null): LocalStudioPcm =
        readPcm(file, startFrame, frameCount, targetRate) {}

    private fun readPcm(
        file: File, start: Long, count: Long?, targetRate: Int?, check: () -> Unit,
    ): LocalStudioPcm {
        if (start < 0 || count != null && (count < 1 || count > Long.MAX_VALUE - start)) {
            audioError("invalid_audio_range", "音频读取范围无效。")
        }
        val pcm = readWave(file, start, count, check) ?: decode(file, start, count, check)
        if (pcm.frames == 0L || count != null && pcm.frames != count) {
            audioError("invalid_audio_range", "素材的实际采样帧少于请求范围。")
        }
        if (targetRate == null || targetRate == pcm.sampleRate) return pcm
        if (targetRate !in 8000..384000) audioError("invalid_sample_rate", "目标采样率超出支持范围。")
        val outputFrames = max(1L, (pcm.frames * targetRate.toDouble() / pcm.sampleRate).roundToLong())
        return LocalStudioPcm(targetRate, pcm.channels, resample(pcm.samples, pcm.channels,
            pcm.sampleRate.toDouble() / targetRate, outputFrames, check), pcm.channelMask)
    }

    data class AudioInfo(val sampleRate: Int, val channels: Int, val frames: Long)

    private data class Wave(val format: Int, val info: AudioInfo, val bits: Int, val stride: Int, val dataOffset: Long)

    fun audioInfo(file: File): AudioInfo {
        RandomAccessFile(file, "r").use { wave(it)?.let { wav -> return wav.info } }
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            val format = (0 until extractor.trackCount).map(extractor::getTrackFormat).firstOrNull {
                it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: audioError("audio_stream_missing", "素材没有可解码的音频流。")
            val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            return AudioInfo(rate, channels, if (format.containsKey(MediaFormat.KEY_DURATION)) {
                (format.getLong(MediaFormat.KEY_DURATION) / 1_000_000.0 * rate).roundToLong()
            } else -1)
        } finally {
            extractor.release()
        }
    }

    private fun wave(input: RandomAccessFile): Wave? {
        input.seek(0)
        if (input.length() < 12 || input.readInt() != 0x52494646) return null
        val riffSize = Integer.reverseBytes(input.readInt()).toLong() and 0xffffffffL
        if (input.readInt() != 0x57415645) return null
        val limit = min(input.length(), riffSize + 8)
        var format = 0
        var channels = 0
        var rate = 0
        var bits = 0
        var stride = 0
        var dataOffset = -1L
        var dataSize = 0L
        while (input.filePointer + 8 <= limit) {
            val chunk = input.readInt()
            val length = Integer.reverseBytes(input.readInt()).toLong() and 0xffffffffL
            val begin = input.filePointer
            if (begin + length > limit) audioError("invalid_wav", "WAV 数据块超出文件范围。")
            when (chunk) {
                0x666d7420 -> {
                    if (length < 16) audioError("invalid_wav", "WAV 格式块无效。")
                    format = input.readLeShort()
                    channels = input.readLeShort()
                    rate = Integer.reverseBytes(input.readInt())
                    input.skipBytes(4)
                    stride = input.readLeShort()
                    bits = input.readLeShort()
                    if (format == 0xfffe && length >= 40) {
                        input.skipBytes(8)
                        format = input.readLeShort()
                        val guidRemainder = ByteArray(14).also(input::readFully)
                        val expected = byteArrayOf(0, 0, 0, 0, 0x10, 0, 0x80.toByte(), 0, 0, 0xaa.toByte(), 0, 0x38, 0x9b.toByte(), 0x71)
                        if (!guidRemainder.contentEquals(expected)) format = 0
                    }
                }
                0x64617461 -> { dataOffset = begin; dataSize = length }
            }
            if (format != 0 && dataOffset >= 0) break
            input.seek(min(limit, begin + length + (length and 1)))
        }
        val pcm = format == 1 && bits in setOf(8, 16, 24, 32)
        if ((!pcm && !(format == 3 && bits in setOf(32, 64))) || channels !in 1..32 ||
            rate !in 8000..384000 || stride != channels * (bits / 8) || dataOffset < 0 ||
            dataSize % stride != 0L) {
            audioError("unsupported_wav", "手机支持标准 PCM 或浮点 WAV，当前文件格式无效或不受支持。")
        }
        return Wave(format, AudioInfo(rate, channels, dataSize / stride), bits, stride, dataOffset)
    }

    private fun waveRange(input: RandomAccessFile, wav: Wave, start: Long, frames: Long, check: () -> Unit): LocalStudioPcm {
        val (format, info, bits, stride, dataOffset) = wav
        val (rate, channels, total) = info
        if (start < 0 || frames < 1 || frames > total - start) {
            audioError("invalid_audio_range", "WAV 采样范围超出文件长度。")
        }
        val samples = allocate(frames, channels)
        val buffer = ByteBuffer.allocate(min(BLOCK_FRAMES.toLong(), frames).toInt() * stride).order(ByteOrder.LITTLE_ENDIAN)
        input.seek(dataOffset + start * stride)
        var offset = 0
        while (offset < samples.size) {
            check()
            val n = min(BLOCK_FRAMES * channels, samples.size - offset)
            input.readFully(buffer.array(), 0, n * (bits / 8))
            buffer.position(0)
            repeat(n) {
                samples[offset++] = waveSample(buffer, format, bits)
            }
        }
        return LocalStudioPcm(rate, channels, samples)
    }

    private fun waveSample(buffer: ByteBuffer, format: Int, bits: Int): Float = when {
        format == 3 && bits == 32 -> buffer.float
        format == 3 -> buffer.double.toFloat()
        bits == 8 -> ((buffer.get().toInt() and 255) - 128) / 128f
        bits == 16 -> buffer.short / 32768f
        bits == 24 -> buffer.pcm24()
        else -> (buffer.int / 2147483648.0).toFloat()
    }.finiteSample()

    private class RenderWaveReader(val input: RandomAccessFile, val wav: Wave) : Closeable {
        val buffer: ByteBuffer by lazy {
            ByteBuffer.allocate(BLOCK_FRAMES * wav.stride).order(ByteOrder.LITTLE_ENDIAN)
        }
        override fun close() = input.close()
    }

    private class RenderWaveReaders : Closeable {
        private val readers = LinkedHashMap<File, RenderWaveReader>(64, .75f, true)
        val activeRanges = mutableMapOf<File, List<Pair<Long, Long>>>()

        fun open(file: File): RenderWaveReader {
            readers[file]?.let { return it }
            if (readers.size == 64) {
                val oldest = readers.entries.iterator()
                oldest.next().value.close()
                oldest.remove()
            }
            val input = RandomAccessFile(file, "r")
            try {
                val wav = wave(input) ?: audioError("wave_required", "渲染素材须为 WAV。")
                return RenderWaveReader(input, wav).also { readers[file] = it }
            } catch (error: Exception) {
                input.close()
                throw error
            }
        }

        fun close(file: File) { readers.remove(file)?.close() }

        override fun close() {
            var failure: Exception? = null
            for (reader in readers.values) {
                try {
                    reader.close()
                } catch (error: Exception) {
                    if (failure == null) failure = error else failure.addSuppressed(error)
                }
            }
            readers.clear()
            failure?.let { throw it }
        }
    }

    private fun readWave(file: File, start: Long, count: Long?, check: () -> Unit): LocalStudioPcm? =
        RandomAccessFile(file, "r").use { input ->
            val wav = wave(input) ?: return null
            waveRange(input, wav, start, count ?: (wav.info.frames - start), check)
        }

    fun stream(file: File, startFrame: Long = 0, frameCount: Long? = null, blockFrames: Int = 16384,
               check: () -> Unit = {}, consume: (LocalStudioPcm) -> Unit) {
        if (startFrame < 0 || blockFrames !in 1..65536 || frameCount != null &&
            (frameCount < 1 || frameCount > Long.MAX_VALUE - startFrame)) {
            audioError("invalid_audio_range", "流式读取参数无效。")
        }
        RandomAccessFile(file, "r").use { input ->
            val wav = wave(input)
            if (wav != null) {
                val frames = frameCount ?: (wav.info.frames - startFrame)
                if (frames < 1 || frames > wav.info.frames - startFrame) {
                    audioError("invalid_audio_range", "WAV 采样范围超出文件长度。")
                }
                var read = 0L
                while (read < frames) {
                    check()
                    val n = min(blockFrames.toLong(), frames - read)
                    consume(waveRange(input, wav, startFrame + read, n, check))
                    read += n
                }
                return
            }
        }
        decodeBlocks(file, startFrame, frameCount, blockFrames, check, consume)
    }

    internal fun readCancellable(file: File, start: Long, count: Long, check: () -> Unit): LocalStudioPcm =
        readPcm(file, start, count, null, check)

    fun streamWaveResampled(file: File, targetRate: Int, startFrame: Long = 0, frameCount: Long? = null,
                            check: () -> Unit = {}, consume: (LocalStudioPcm) -> Unit) {
        if (targetRate !in 8000..384000) audioError("invalid_sample_rate", "目标采样率超出支持范围。")
        RandomAccessFile(file, "r").use { input ->
            val wav = wave(input) ?: audioError("wave_required", "流式重采样输入必须是 WAV。")
            val frames = frameCount ?: wav.info.frames - startFrame
            if (startFrame < 0 || frames < 1 || frames > wav.info.frames - startFrame) {
                audioError("invalid_audio_range", "WAV 采样范围超出文件长度。")
            }
            val total = resampledFrames(frames, wav.info.sampleRate, targetRate)
            val kernel = if (wav.info.sampleRate == targetRate) null else Sinc(wav.info.sampleRate.toDouble() / targetRate)
            var frame = 0L
            while (frame < total) {
                check()
                val count = min(BLOCK_FRAMES.toLong(), total - frame).toInt()
                consume(waveSlice(input, wav, startFrame, frames, frame, count, targetRate, false, kernel, check))
                frame += count
            }
        }
    }

    private fun resampledFrames(frames: Long, rate: Int, targetRate: Int): Long =
        max(1L, (frames * targetRate.toDouble() / rate).roundToLong())

    private class Sinc(val ratio: Double) {
        val radius = 12
        private val phases = 1024
        private val cutoff = min(1.0, 1.0 / ratio)
        private val weights = Array(phases) { phase ->
            val taps = DoubleArray(2 * radius) { tap ->
                val distance = tap - radius + 1 - phase.toDouble() / phases
                val x = PI * cutoff * distance
                val sinc = if (abs(x) < 1e-9) 1.0 else sin(x) / x
                if (abs(distance) < radius) sinc * (.5 + .5 * cos(PI * distance / radius)) else 0.0
            }
            val total = taps.sum()
            for (i in taps.indices) taps[i] /= total
            taps
        }

        fun at(input: FloatArray, channels: Int, position: Double, channel: Int): Float {
            val index = floor(position).toInt()
            val fraction = ((position - index) * phases).toInt().coerceIn(0, phases - 1)
            val kernel = weights[fraction]
            val last = input.size / channels - 1
            var value = 0.0
            for (i in kernel.indices) {
                val source = (index - radius + 1 + i).coerceIn(0, last)
                value += input[source * channels + channel] * kernel[i]
            }
            return value.toFloat()
        }
    }

    private fun waveSlice(
        input: RandomAccessFile, wav: Wave, sourceStart: Long, sourceFrames: Long, outputStart: Long,
        count: Int, targetRate: Int, reverse: Boolean, kernel: Sinc?, check: () -> Unit,
    ): LocalStudioPcm {
        val channels = wav.info.channels
        if (kernel == null) {
            val start = if (reverse) sourceStart + sourceFrames - outputStart - count else sourceStart + outputStart
            val pcm = waveRange(input, wav, start, count.toLong(), check)
            if (reverse) {
                for (i in 0 until count / 2) {
                    for (c in 0 until channels) {
                        val first = i * channels + c
                        val second = (count - 1 - i) * channels + c
                        val value = pcm.samples[first]
                        pcm.samples[first] = pcm.samples[second]
                        pcm.samples[second] = value
                    }
                }
            }
            return pcm
        }
        val origin = if (reverse) sourceFrames - 1 - outputStart * kernel.ratio else outputStart * kernel.ratio
        val step = if (reverse) -kernel.ratio else kernel.ratio
        val last = origin + step * (count - 1)
        val begin = (floor(min(origin, last)).toLong() - kernel.radius).coerceAtLeast(0)
        val end = (ceil(max(origin, last)).toLong() + kernel.radius + 1).coerceAtMost(sourceFrames)
        val source = waveRange(input, wav, sourceStart + begin, end - begin, check)
        val output = allocate(count.toLong(), channels)
        for (i in 0 until count) {
            val position = origin - begin + i * step
            for (c in 0 until channels) output[i * channels + c] = kernel.at(source.samples, channels, position, c)
        }
        return LocalStudioPcm(targetRate, channels, output)
    }

    private fun decode(file: File, start: Long, count: Long?, check: () -> Unit): LocalStudioPcm {
        var rate = 0
        var channels = 0
        var channelMask: Int? = null
        var size = 0
        var samples = FloatArray(0)
        decodeBlocks(file, start, count, 16384, check) { block ->
            rate = block.sampleRate
            channels = block.channels
            channelMask = block.channelMask
            if (size + block.samples.size > maxSamples) memoryError()
            if (size + block.samples.size > samples.size) {
                val capacity = if (count != null) {
                    if (count > maxSamples / channels) memoryError()
                    (count * channels).toInt()
                } else min(maxSamples, max(size + block.samples.size, max(8192, samples.size * 2)))
                samples = samples.copyOf(capacity)
            }
            block.samples.copyInto(samples, size)
            size += block.samples.size
        }
        return LocalStudioPcm(rate, channels, if (size == samples.size) samples else samples.copyOf(size), channelMask)
    }

    private fun decodeBlocks(
        file: File, start: Long, count: Long?, blockFrames: Int, check: () -> Unit, consume: (LocalStudioPcm) -> Unit,
    ) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.path)
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: audioError("audio_stream_missing", "素材没有可解码的音频流。")
            extractor.selectTrack(index)
            val inputFormat = extractor.getTrackFormat(index)
            val decoder = MediaCodec.createDecoderByType(inputFormat.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()
            val info = MediaCodec.BufferInfo()
            var rate = 0
            var channels = 0
            var channelMask: Int? = null
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            var inputFinished = false
            var outputFinished = false
            var decodedFrames = 0L
            var delivered = 0L
            var lastOutput = System.nanoTime()
            while (!outputFinished && (count == null || decodedFrames < start + count)) {
                check()
                if (!inputFinished) {
                    val inputIndex = decoder.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val input = decoder.getInputBuffer(inputIndex)!!
                        val bytes = extractor.readSampleData(input, 0)
                        if (bytes < 0) {
                            decoder.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputFinished = true
                        } else {
                            decoder.queueInputBuffer(inputIndex, 0, bytes, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                when (val out = decoder.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val format = decoder.outputFormat
                        val newRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        val newChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        val newMask = if (format.containsKey(MediaFormat.KEY_CHANNEL_MASK)) {
                            format.getInteger(MediaFormat.KEY_CHANNEL_MASK)
                        } else null
                        val newEncoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else AudioFormat.ENCODING_PCM_16BIT
                        if (newRate !in 8000..384000 || newChannels !in 1..32 ||
                            decodedFrames > 0 && (newRate != rate || newChannels != channels ||
                                newMask != channelMask || newEncoding != encoding)) {
                            audioError("unsupported_pcm_format", "音频解码格式无效，或文件中途改变采样率、声道布局或 PCM 编码。")
                        }
                        rate = newRate
                        channels = newChannels
                        channelMask = newMask
                        encoding = newEncoding
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (System.nanoTime() - lastOutput > 15_000_000_000L) {
                            audioError("audio_decode_timeout", "等待系统音频解码超时。")
                        }
                    }
                    else -> if (out >= 0) {
                        lastOutput = System.nanoTime()
                        outputFinished = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val width = when (encoding) {
                                AudioFormat.ENCODING_PCM_8BIT -> 1
                                AudioFormat.ENCODING_PCM_16BIT -> 2
                                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                                AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
                                else -> audioError("unsupported_pcm_encoding", "系统解码器返回了不支持的 PCM 编码。")
                            }
                            if (channels == 0 || info.size % (channels * width) != 0) {
                                audioError("invalid_decoded_audio", "系统解码器返回了不完整的采样帧。")
                            }
                            val n = info.size / (channels * width)
                            val begin = max(0L, start - decodedFrames).coerceAtMost(n.toLong()).toInt()
                            val end = (count?.let { start + it - decodedFrames } ?: n.toLong())
                                .coerceIn(begin.toLong(), n.toLong()).toInt()
                            val pcm = decoder.getOutputBuffer(out)!!.order(ByteOrder.LITTLE_ENDIAN)
                            pcm.position(info.offset + begin * channels * width)
                            var remaining = end - begin
                            while (remaining > 0) {
                                check()
                                val take = min(blockFrames, remaining)
                                val samples = FloatArray(take * channels)
                                for (sample in samples.indices) {
                                    samples[sample] = when (encoding) {
                                        AudioFormat.ENCODING_PCM_8BIT -> ((pcm.get().toInt() and 255) - 128) / 128f
                                        AudioFormat.ENCODING_PCM_16BIT -> pcm.short / 32768f
                                        AudioFormat.ENCODING_PCM_24BIT_PACKED -> pcm.pcm24()
                                        AudioFormat.ENCODING_PCM_32BIT -> (pcm.int / 2147483648.0).toFloat()
                                        else -> pcm.float
                                    }.finiteSample()
                                }
                                consume(LocalStudioPcm(rate, channels, samples, channelMask))
                                delivered += take
                                remaining -= take
                            }
                            decodedFrames += n
                        }
                        decoder.releaseOutputBuffer(out, false)
                    }
                }
            }
            if (delivered == 0L || count != null && delivered != count) {
                audioError("invalid_audio_range", "素材的实际采样帧少于请求范围。")
            }
        } finally {
            try { codec?.release() } finally { extractor.release() }
        }
    }

    fun write(file: File, pcm: LocalStudioPcm, bitDepth: Int = 32) =
        writeWave(file, pcm, bitDepth, 0, pcm.frames.toInt()) {}

    private fun writeWave(file: File, pcm: LocalStudioPcm, bitDepth: Int, first: Int, last: Int, check: () -> Unit) {
        if (first !in 0 until last || last > pcm.frames) audioError("invalid_wav_output", "WAV 输出区间无效。")
        writeStream(file, pcm.sampleRate, pcm.channels, bitDepth, check) { append ->
            var index = first * pcm.channels
            val limit = last * pcm.channels
            while (index < limit) {
                val end = min(limit, index + BLOCK_FRAMES * pcm.channels)
                append(pcm.samples.copyOfRange(index, end))
                index = end
            }
        }
    }

    internal fun maxWaveFrames(channels: Int, bitDepth: Int = 32): Long {
        val headerSize = if (bitDepth == 32) 56 else 44
        return ((0xffffffffL - (headerSize - 8)) and -2L) / (channels * (bitDepth / 8))
    }

    fun writeStream(file: File, sampleRate: Int, channels: Int, bitDepth: Int = 32, check: () -> Unit = {},
                    produce: (append: (FloatArray) -> Unit) -> Unit): Long =
        writeStreamInternal(file, sampleRate, channels, bitDepth, check, produce)

    suspend fun writeStreamSuspend(file: File, sampleRate: Int, channels: Int, bitDepth: Int = 32,
                                   check: () -> Unit = {}, produce: suspend (append: (FloatArray) -> Unit) -> Unit): Long =
        writeStreamInternal(file, sampleRate, channels, bitDepth, check) { append -> produce(append) }

    private inline fun writeStreamInternal(file: File, rate: Int, channels: Int, depth: Int, crossinline check: () -> Unit,
                                           produce: (append: (FloatArray) -> Unit) -> Unit): Long {
        if (depth !in setOf(16, 24, 32) || channels !in 1..32 || rate !in 8000..384000) {
            audioError("invalid_wav_output", "无法写入指定声道、采样率或位深。")
        }
        val bytes = depth / 8
        val float = depth == 32
        val stride = channels * bytes
        val headerSize = if (float) 56 else 44
        val parent = file.absoluteFile.parentFile
        parent?.mkdirs()
        val temporary = File.createTempFile(".studio-", ".wav", parent)
        try {
            var dataBytes = 0L
            temporary.outputStream().buffered().use { output ->
                output.write(ByteArray(headerSize))
                val block = ByteBuffer.allocate(BLOCK_FRAMES * stride).order(ByteOrder.LITTLE_ENDIAN)
                produce { samples ->
                    if (samples.size % channels != 0) audioError("invalid_wav_output", "WAV 数据块没有完整声道帧。")
                    dataBytes += samples.size.toLong() * bytes
                    if (dataBytes + headerSize + (dataBytes and 1) - 8 > 0xffffffffL) {
                        audioError("wav_size_limit", "音频超过 RIFF/WAV 容量。")
                    }
                    var index = 0
                    while (index < samples.size) {
                        check()
                        block.clear()
                        repeat(min(BLOCK_FRAMES * channels, samples.size - index)) {
                            val sample = samples[index++].finiteSample()
                            when (depth) {
                                32 -> block.putFloat(sample)
                                24 -> {
                                    val n = (sample.coerceIn(-1f, 1f) * 8388608).roundToInt().coerceAtMost(8388607)
                                    block.put(n.toByte()).put((n shr 8).toByte()).put((n shr 16).toByte())
                                }
                                else -> block.putShort((sample.coerceIn(-1f, 1f) * 32768).roundToInt().coerceAtMost(32767).toShort())
                            }
                        }
                        output.write(block.array(), 0, block.position())
                    }
                }
                if (dataBytes and 1 != 0L) output.write(0)
            }
            if (dataBytes == 0L) audioError("invalid_wav_output", "WAV 输出区间为空。")
            RandomAccessFile(temporary, "rw").use { it.write(waveHeader(rate, channels, depth, dataBytes)) }
            check()
            if (!temporary.renameTo(file)) audioError("audio_write_failed", "无法提交已写入的 WAV 文件。")
            return dataBytes / stride
        } finally {
            temporary.delete()
        }
    }

    private fun waveHeader(rate: Int, channels: Int, depth: Int, dataBytes: Long): ByteArray {
        val float = depth == 32
        val stride = channels * (depth / 8)
        val headerSize = if (float) 56 else 44
        val header = ByteBuffer.allocate(headerSize).order(ByteOrder.LITTLE_ENDIAN)
        header.putAscii("RIFF").putInt((dataBytes + headerSize - 8 + (dataBytes and 1)).toInt()).putAscii("WAVE")
        header.putAscii("fmt ").putInt(16).putShort(if (float) 3 else 1)
            .putShort(channels.toShort()).putInt(rate).putInt(rate * stride)
            .putShort(stride.toShort()).putShort(depth.toShort())
        if (float) header.putAscii("fact").putInt(4).putInt((dataBytes / stride).toInt())
        header.putAscii("data").putInt(dataBytes.toInt())
        return header.array()
    }

    private fun supportsSparseWave(folder: File, bytes: Long): Boolean {
        val probe = File.createTempFile(".sparse-probe-", ".wav", folder)
        return try {
            RandomAccessFile(probe, "rw").use { it.setLength(bytes) }
            Os.stat(probe.path).st_blocks * 512L < bytes
        } catch (_: Exception) {
            false
        } finally {
            probe.delete()
        }
    }

    internal fun writeSparseWave(file: File, rate: Int, channels: Int, frames: Long, ctx: LocalStudioJobContext,
                                 produce: (write: (Long, FloatArray) -> Unit) -> Unit) {
        if (channels !in 1..32 || rate !in 8000..384000 || frames < 1 || frames > maxWaveFrames(channels)) {
            audioError("invalid_wav_output", "无法写入指定声道、采样率或长度的 WAV。")
        }
        val temporary = File.createTempFile(".studio-", ".wav", file.absoluteFile.parentFile)
        try {
            RandomAccessFile(temporary, "rw").use { output ->
                output.write(waveHeader(rate, channels, 32, frames * channels * 4L))
                // Unwritten blocks remain zero at their original absolute frame positions.
                output.setLength(56L + frames * channels * 4L)
                val block = ByteBuffer.allocate(BLOCK_FRAMES * channels * 4).order(ByteOrder.LITTLE_ENDIAN)
                produce { at, samples ->
                    if (samples.size % channels != 0 || at < 0 || samples.size.toLong() / channels > frames - at) {
                        audioError("invalid_wav_output", "WAV 数据块超出输出范围。")
                    }
                    output.seek(56L + at * channels * 4L)
                    var index = 0
                    while (index < samples.size) {
                        ctx.checkCancelled()
                        block.clear()
                        repeat(min(BLOCK_FRAMES * channels, samples.size - index)) {
                            block.putFloat(samples[index++].finiteSample())
                        }
                        output.write(block.array(), 0, block.position())
                    }
                }
            }
            ctx.checkCancelled()
            if (!temporary.renameTo(file)) audioError("audio_write_failed", "无法提交已写入的 WAV 文件。")
        } finally {
            temporary.delete()
        }
    }

    private fun RandomAccessFile.readLeShort() = java.lang.Short.reverseBytes(readShort()).toInt() and 0xffff
    private fun ByteBuffer.putAscii(text: String): ByteBuffer = put(text.toByteArray(Charsets.US_ASCII))
    private fun ByteBuffer.pcm24(): Float =
        ((get().toInt() and 255) or ((get().toInt() and 255) shl 8) or (get().toInt() shl 16)) / 8388608f

    private fun Float.finiteSample(): Float {
        if (!isFinite()) audioError("invalid_audio_sample", "音频包含无效采样值。")
        return this
    }

    private fun allocate(frames: Long, channels: Int): FloatArray {
        if (frames < 0 || frames > maxSamples / channels) memoryError()
        return FloatArray(frames.toInt() * channels)
    }

    private fun memoryError(): Nothing =
        audioError("render_budget_exceeded", "单个手机 PCM 缓冲区最多 ${maxSamples / (256 * 1024)} MiB，请缩短选段、素材切片或降低工程采样率。")

    private fun resample(
        input: FloatArray, channels: Int, ratio: Double, outputFrames: Long, check: () -> Unit,
    ): FloatArray {
        val output = allocate(outputFrames, channels)
        val kernel = Sinc(ratio)
        for (frame in 0 until outputFrames.toInt()) {
            if (frame % BLOCK_FRAMES == 0) check()
            for (channel in 0 until channels) {
                output[frame * channels + channel] = kernel.at(input, channels, frame * ratio, channel)
            }
        }
        return output
    }

    suspend fun stretch(
        pcm: LocalStudioPcm, speed: Double, pitchSemitones: Double, preserveFormants: Boolean, ctx: LocalStudioJobContext,
    ): LocalStudioPcm {
        if (speed !in .25..4.0 || pitchSemitones !in -24.0..24.0) {
            audioError("invalid_warp_parameter", "速度须在 0.25–4 倍，移调须在 ±24 半音。")
        }
        if (speed == 1.0 && pitchSemitones == 0.0) return pcm
        val expected = max(1L, (pcm.frames / speed).roundToLong())
        if (expected > maxSamples / pcm.channels) memoryError()
        val key = newStudioId()
        val input = ctx.file("renders/.studio-$key/input.wav", false)
        val output = ctx.file("renders/.studio-$key/output.wav", false)
        try {
            writeWave(input, pcm, 32, 0, pcm.frames.toInt(), ctx::checkCancelled)
            LocalStudioNative.transform(input, output, speed, pitchSemitones, preserveFormants, ctx)
            val result = readPcm(output, 0, null, null, ctx::checkCancelled)
            if (result.sampleRate != pcm.sampleRate || result.channels != pcm.channels ||
                abs(result.frames - expected) > max(4, pcm.sampleRate / 500)) {
                audioError("warp_output_mismatch", "变速输出的采样率、声道数或时间映射不匹配。")
            }
            return result
        } finally {
            input.delete()
            output.delete()
            input.parentFile?.delete()
        }
    }

    private fun convertChannels(input: LocalStudioPcm, channels: Int, check: () -> Unit): LocalStudioPcm {
        if (input.channels == channels) return input
        if (input.channels > 2 || channels > 2) {
            audioError("unsupported_channel_downmix", "多声道素材请先明确下混为单/双声道。")
        }
        val output = allocate(input.frames, channels)
        for (frame in 0 until input.frames.toInt()) {
            if (frame % BLOCK_FRAMES == 0) check()
            if (channels == 1) output[frame] = (input.samples[frame * 2] + input.samples[frame * 2 + 1]) * .5f
            else {
                output[frame * 2] = input.samples[frame]
                output[frame * 2 + 1] = input.samples[frame]
            }
        }
        return LocalStudioPcm(input.sampleRate, channels, output)
    }

    suspend fun execute(tool: String, ctx: LocalStudioJobContext, args: JSONObject): JSONObject? = when (tool) {
        "render_song" -> render(ctx, args)
        "render_preview" -> render(ctx, args).put("preview", true)
        // Old queued scans can still finish; new queries bypass projects and jobs.
            .put("source_revision", ctx.project.getLong("revision"))
            .put("proposed_operations", JSONArray()).put("artifacts", JSONArray())
        "set_fx_chain", "write_automation", "set_routing" -> updateMix(ctx, tool, args)
        "freeze_track" -> freeze(ctx, args)
        else -> null
    }

    private fun projectRate(project: JSONObject): Int {
        val rate = project.getInt("sample_rate")
        if (rate !in 8000..384000) audioError("invalid_sample_rate", "手机制作工程支持 8–384 kHz 采样率。")
        return rate
    }

    private fun updateMix(ctx: LocalStudioJobContext, tool: String, args: JSONObject): JSONObject {
        val id = args.getString("track_id")
        val track = ctx.track(id)
        val rate = projectRate(ctx.project)
        val op = JSONObject().put("track_id", id)
        when (tool) {
            "set_fx_chain" -> {
                val chain = LocalStudioEffects.chain(args.getJSONArray("fx"), rate, id, ctx.project)
                LocalStudioEffects.automation(track.optJSONArray("automation") ?: JSONArray(), chain, rate)
                op.put("type", "set_track_fx").put("fx", chain)
            }
            "write_automation" -> {
                val chain = LocalStudioEffects.chain(track.optJSONArray("fx") ?: JSONArray(), rate, id, ctx.project)
                val lanes = LocalStudioEffects.automation(args.getJSONArray("automation"), chain, rate)
                op.put("type", "set_track_automation").put("automation", lanes)
            }
            else -> {
                op.put("type", "set_track_routing")
                for (field in listOf("output", "sends")) if (args.has(field)) op.put(field, args.get(field))
            }
        }
        val operations = JSONArray().put(op)
        val changed = LocalStudioProject.applyOperations(ctx.project, operations)
        val order = routingOrder(changed.getJSONArray("tracks").objects().associateBy { it.getString("id") })
        return ctx.result(operations).put("track_id", id).apply {
            if (tool == "set_routing") put("routing_order", JSONArray(order))
            if (tool == "write_automation") put("fx_parameter_block_frames", 128)
        }
    }

    private fun routes(track: JSONObject): List<Pair<String, Double>> =
        listOf(track.optString("output", "master") to 1.0) +
            track.optJSONArray("sends").objects().map {
                it.getString("target_track_id") to dbAmplitude(it.audioNumber("gain_db", 0.0, -120.0, 24.0))
            }

    private fun routingOrder(tracks: Map<String, JSONObject>): List<String> {
        val edges = tracks.keys.associateWith { linkedSetOf<String>() }
        val indegree = tracks.keys.associateWith { 0 }.toMutableMap()
        fun edge(source: String, target: String) {
            if (source !in tracks || target !in tracks) audioError("routing_target_missing", "路由或侧链引用了不存在的音轨。")
            if (edges.getValue(source).add(target)) indegree[target] = indegree.getValue(target) + 1
        }
        for ((id, track) in tracks) {
            for ((target, _) in routes(track)) if (target != "master") edge(id, target)
            for (effect in track.optJSONArray("fx").objects()) {
                val source = effect.optString("sidechain_track_id")
                if (source.isNotEmpty()) edge(source, id)
            }
        }
        val queue = ArrayDeque(indegree.filterValues { it == 0 }.keys)
        val result = mutableListOf<String>()
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            result += id
            for (target in edges.getValue(id)) {
                val remaining = indegree.getValue(target) - 1
                indegree[target] = remaining
                if (remaining == 0) queue.addLast(target)
            }
        }
        if (result.size != tracks.size) audioError("routing_cycle", "音频路由或侧链形成反馈环。")
        return result
    }

    private fun audibleTracks(tracks: Map<String, JSONObject>, requested: Set<String>?): Set<String> {
        val solo = (requested ?: tracks.filterValues { it.optBoolean("solo") }.keys).toMutableSet()
        if (solo.isEmpty()) return tracks.keys
        val active = solo.toMutableSet()
        do {
            val oldActive = active.size
            val oldSolo = solo.size
            for ((id, track) in tracks) {
                val targets = routes(track).map { it.first }.filter { it != "master" }
                if (id in active) active.addAll(targets)
                if (targets.any { it in solo }) { solo.add(id); active.add(id) }
            }
        } while (oldActive != active.size || oldSolo != solo.size)
        return active
    }

    private data class RenderRange(val startTick: Long, val endTick: Long, val first: Int, val end: Int, val frames: Int, val tail: Double)
    private data class Graph(val tracks: Map<String, JSONObject>, val order: List<String>, val active: Set<String>) {
        val detectorTracks: Set<String> by lazy {
            val detectors = tracks.values.flatMap { track ->
                track.optJSONArray("fx").objects().mapNotNull {
                    it.optString("sidechain_track_id").takeIf(String::isNotEmpty)
                }
            }.toMutableSet()
            for (id in order.asReversed()) {
                if (routes(tracks.getValue(id)).any { it.first in detectors }) detectors += id
            }
            detectors
        }
    }

    private fun sparseLeaf(id: String, graph: Graph, freezeId: String?): Boolean {
        val track = graph.tracks.getValue(id)
        return freezeId == null && id !in graph.detectorTracks && track.getString("kind") != "midi" && track.optJSONObject("freeze") == null &&
            track.optJSONArray("fx").objects().all { it.optBoolean("bypass") } &&
            graph.tracks.values.none { source -> routes(source).any { it.first == id } }
    }

    internal fun waveBlockRanges(ranges: List<Pair<Long, Long>>, frames: Long,
                                 blockFrames: Int = BLOCK_FRAMES): List<Pair<Long, Long>> {
        val merged = mutableListOf<Pair<Long, Long>>()
        for ((first, last) in ranges.sortedBy { it.first }) {
            val start = first.coerceIn(0, frames) / blockFrames * blockFrames
            val end = min(frames, ((last.coerceIn(0, frames) + blockFrames - 1) / blockFrames) * blockFrames)
            if (end <= start) continue
            if (merged.isNotEmpty() && start <= merged.last().second) {
                merged[merged.lastIndex] = merged.last().first to max(end, merged.last().second)
            } else merged += start to end
        }
        return merged
    }

    private fun sparseScratchBytes(layout: RenderLayout, freezeId: String?): Long {
        val fullBytes = 56L + layout.range.frames.toLong() * layout.channels * 4L
        var bytes = fullBytes * (4 + if (layout.stems && freezeId == null) layout.stemTracks.size else 0)
        for ((id, track) in layout.graph.tracks) {
            if (!sparseLeaf(id, layout.graph, freezeId)) {
                bytes += fullBytes * 2
                continue
            }
            val ranges = track.optJSONArray("clips").objects().map { clip ->
                val tick = clip.getLong("start_tick")
                layout.tempo.tickToFrame(tick) to min(layout.range.end.toLong(),
                    layout.tempo.tickToFrame(tick + clip.getLong("length_ticks")))
            }.filter { it.second > it.first }
            // Include allocation rounding and the largest (8192-frame fader) block grid.
            val blocks = waveBlockRanges(ranges, layout.range.frames.toLong(), 8192)
            val allocated = 4096L + blocks.sumOf { (first, last) ->
                (last - first) * layout.channels * 4L + 4096L
            }
            bytes += min(fullBytes + 4096, allocated) * 2
        }
        return bytes
    }

    private data class RenderLayout(
        val rate: Int, val channels: Int, val tempo: LocalStudioProject.TempoMap, val range: RenderRange,
        val selected: JSONArray?, val requested: Set<String>?, val graph: Graph, val stems: Boolean,
    ) {
        val stemTracks: List<String> get() = graph.order.filter {
            (requested == null || it in requested) && it in graph.active && !graph.tracks.getValue(it).optBoolean("mute")
        }

        fun outputBytes(includeStems: Boolean): Long =
            (56L + (range.frames.toLong() - range.first) * channels * 4L) *
                (1 + if (includeStems) stemTracks.size else 0)
    }

    internal fun estimatedRenderBytes(project: JSONObject, args: JSONObject): Long =
        renderLayout(project, args).let { it.outputBytes(it.stems) }

    suspend fun render(ctx: LocalStudioJobContext, args: JSONObject): JSONObject = renderMix(ctx, args, null)

    private suspend fun freeze(ctx: LocalStudioJobContext, args: JSONObject): JSONObject {
        val id = args.getString("track_id")
        val track = ctx.track(id)
        if (track.optBoolean("locked")) audioError("track_locked", "所选音轨已锁定。")
        if (args.audioBool("unfreeze", false)) return ctx.result(JSONArray().put(freezeOp(id, JSONObject.NULL)))
        if (track.optBoolean("mute")) audioError("freeze_track_inaudible", "所选音轨已静音。")
        val request = args.copyJson().put("track_ids", JSONArray().put(id)).put("start_tick", 0)
        return renderMix(ctx, request, id)
    }

    private fun freezeOp(id: String, freeze: Any) = JSONObject().put("type", "update_track").put("track_id", id)
        .put("changes", JSONObject().put("freeze", freeze))

    private fun freezeSignature(track: JSONObject, project: JSONObject): JSONObject {
        val target = track.copyJson().apply { remove("freeze") }
        val dependencies = project.getJSONArray("tracks").objects().filter { it.getString("id") != track.getString("id") }
            .map { it.copyJson().apply { remove("freeze") } }
        val referenced = mutableSetOf<String>()
        fun references(value: Any?) {
            when (value) {
                is JSONObject -> {
                    (value.opt("asset_id") as? String)?.let(referenced::add)
                    for (key in value.keys()) references(value.opt(key))
                }
                is JSONArray -> for (index in 0 until value.length()) references(value.opt(index))
            }
        }
        references(target)
        dependencies.forEach(::references)
        return JSONObject().put("track", target).put("dependency_tracks", JSONArray(dependencies))
            .put("tempo_map", project.getJSONArray("tempo_map")).put("sample_rate", project.getInt("sample_rate"))
            .put("channels", project.getInt("channels"))
            .put("assets", JSONArray(project.getJSONArray("assets").objects().filter { it.getString("id") in referenced }))
    }

    private fun sameJson(a: Any?, b: Any?): Boolean = when {
        a is JSONObject && b is JSONObject -> a.length() == b.length() &&
            a.keys().asSequence().all { b.has(it) && sameJson(a.opt(it), b.opt(it)) }
        a is JSONArray && b is JSONArray -> a.length() == b.length() &&
            (0 until a.length()).all { sameJson(a.opt(it), b.opt(it)) }
        a is Number && b is Number -> a.toString().toBigDecimal().compareTo(b.toString().toBigDecimal()) == 0
        else -> a == b
    }

    private fun renderContext(id: String, graph: Graph, range: RenderRange, active: Set<String>): JSONObject {
        val ancestors = mutableSetOf(id)
        for (source in graph.order.asReversed()) {
            if (routes(graph.tracks.getValue(source)).any { it.first in ancestors }) ancestors.add(source)
        }
        return JSONObject().put("frames", range.frames).put("content_end", range.end)
            .put("active_inputs", JSONArray((ancestors intersect active).sorted()))
    }

    private fun renderLayout(project: JSONObject, args: JSONObject): RenderLayout {
        val tracks = project.getJSONArray("tracks").objects().associateBy { it.getString("id") }
        if (tracks.isEmpty()) audioError("empty_project", "工程没有可渲染音轨。")
        if (tracks.size > 64) audioError("track_budget_exceeded", "单次渲染最多支持 64 轨。")
        val rate = projectRate(project)
        val channels = project.getInt("channels")
        val tempo = LocalStudioProject.tempoMap(project, rate)
        val startTick = args.audioInteger("start_tick", 0, 0, Long.MAX_VALUE - 1)
        val endTick = args.audioInteger("end_tick", LocalStudioProject.endTick(project), startTick + 1, Long.MAX_VALUE)
        val tail = args.audioNumber("tail_seconds", 2.0, 0.0, 30.0)
        val end = tempo.tickToFrame(endTick)
        val first = tempo.tickToFrame(startTick)
        if (first >= end) audioError("invalid_render_range", "开始和结束标记必须跨越至少一个采样帧。")
        val tailFrames = (tail * rate).roundToLong()
        if (end > maxWaveFrames(channels) - tailFrames) {
            audioError("wav_size_limit", "单轨混音缓存超过 RIFF/WAV 容量，请缩短时间范围或降低采样率。")
        }
        val frames = end + tailFrames
        val range = RenderRange(startTick, endTick, first.toInt(), end.toInt(), frames.toInt(), tail)
        val selected = if (args.isNull("track_ids")) null else args.getJSONArray("track_ids")
        val requested = selected?.let { (0 until it.length()).map(it::getString).toSet() }
        if (requested != null && (requested.isEmpty() || !tracks.keys.containsAll(requested))) {
            audioError("invalid_track_selection", "选定音轨为空或包含不存在的音轨。")
        }
        val graph = Graph(tracks, routingOrder(tracks), audibleTracks(tracks, requested))
        val stems = args.audioBool("include_stems", false)
        return RenderLayout(rate, channels, tempo, range, selected, requested, graph, stems)
    }

    private suspend fun renderMix(ctx: LocalStudioJobContext, args: JSONObject, freezeId: String?): JSONObject {
        val project = ctx.project
        val layout = renderLayout(project, args)
        val (rate, channels, tempo, range, selected, requested, graph, stems) = layout
        val tracks = graph.tracks
        val first = range.first.toLong()
        val frames = range.frames.toLong()
        val outputBytes = layout.outputBytes(stems && freezeId == null)
        if (outputBytes > LocalStudioJobs.MAX_ARTIFACT_BYTES) {
            throw LocalStudioException("job_artifact_budget", "混音和选定分轨超过单次作业 4 GiB 产物上限，请关闭分轨或缩短渲染范围。",
                JSONObject().put("estimated_output_bytes", outputBytes).put("maximum_bytes", LocalStudioJobs.MAX_ARTIFACT_BYTES),
                repair = "disable_stems_or_select_smaller_render_range")
        }
        val folder = ctx.file("renders/.studio-${newStudioId()}", false)
        val cacheCopies = tracks.size * 2 + if (stems) (requested?.size ?: tracks.size) else 0
        folder.mkdirs()
        if (!folder.isDirectory) {
            folder.delete()
            audioError("insufficient_render_storage", "手机可用空间不足，无法缓存多轨渲染。")
        }
        val warnings = JSONArray()
        val files = mutableListOf<File>()
        val readers = RenderWaveReaders()
        try {
            ctx.checkCancelled()
            val sparse = supportsSparseWave(folder, frames * channels * 4L + 56)
            ctx.checkCancelled()
            val scratchBytes = if (sparse) sparseScratchBytes(layout, freezeId)
                else (frames * channels * 4L + 56) * (cacheCopies + 4)
            if (folder.usableSpace < scratchBytes) {
                audioError("insufficient_render_storage", "手机可用空间不足，无法缓存多轨渲染。")
            }
            val mixer = Mixer(ctx, graph, range, rate, channels, tempo, folder, warnings, freezeId, readers, sparse)
            var lastRenderProgress = .75
            var lastRenderPercent = 74
            fun reportRenderProgress(value: Double, message: String, force: Boolean = false) {
                val progress = max(lastRenderProgress, value)
                val percent = (progress * 100).toInt()
                if (force || percent > lastRenderPercent) {
                    ctx.progress(progress, message)
                    lastRenderProgress = progress
                    lastRenderPercent = percent
                }
            }
            val output = if (freezeId != null) mixer.track(freezeId, true)
                ?: audioError("freeze_track_inaudible", "所选音轨不可冻结。")
                else {
                    val masterInputs = mutableListOf<File>()
                    for ((i, id) in graph.order.withIndex()) {
                        if (routes(tracks.getValue(id)).first().first == "master") {
                            mixer.track(id, true)?.let(masterInputs::add)
                        }
                        ctx.progress(.1 + .65 * (i + 1) / tracks.size, "混合音轨 ${i + 1}/${tracks.size}")
                    }
                    val file = File(folder, "master.wav")
                    reportRenderProgress(.75, "汇总主音轨 0%", true)
                    writeStream(file, rate, channels, 32, ctx::checkCancelled) { append ->
                        blocks(0, frames, ctx) { at, count ->
                            val samples = FloatArray(count * channels)
                            for (source in masterInputs) mixWave(samples, source, at, count, 1.0, ctx, readers)
                            append(samples)
                            val processed = at + count
                            reportRenderProgress(.75 + .1 * processed / frames,
                                "汇总主音轨 ${processed * 100 / frames}%")
                        }
                    }
                    file
                }
            val name = if (freezeId == null) "${project.getString("name")} r${project.getLong("revision")}"
                else tracks.getValue(freezeId).getString("name") + " · 冻结"
            val renderMetadata = JSONObject().put("project_id", project.getString("id"))
                .put("revision", project.getLong("revision")).put("start_tick", range.startTick).put("end_tick", range.endTick)
                .put("tail_seconds", range.tail).put("track_ids", selected ?: JSONObject.NULL)
            val assetId = newStudioId()
            val outputPath = "renders/$assetId.wav"
            val outputFile = ctx.file(outputPath, false)
            val exportEnd = if (stems && freezeId == null) .92 else .99
            val exportFrames = frames - first
            reportRenderProgress(.85, "写入成品 WAV 0%", true)
            val peak = exportRange(ctx, output, outputFile, rate, channels, first, exportFrames) { processed ->
                reportRenderProgress(.85 + (exportEnd - .85) * processed / exportFrames,
                    "写入成品 WAV ${processed * 100 / exportFrames}%")
            }
            files.add(outputFile)
            val asset = JSONObject().put("id", assetId).put("path", outputPath).put("name", name)
                .put("sample_rate", rate).put("channels", channels).put("frames", frames - first)
                .put("metadata", JSONObject().put("render", renderMetadata))
            val operations = JSONArray().put(register(asset))
            if (freezeId != null) {
                operations.put(freezeOp(freezeId, JSONObject().put("asset_id", asset.getString("id"))
                    .put("signature", freezeSignature(tracks.getValue(freezeId), project))
                    .put("render_context", renderContext(freezeId, graph, range, graph.active))))
            }
            if (peak > 1.0) warnings.put(JSONObject().put("code", "floating_master_above_full_scale")
                .put("sample_peak", peak).put("reason", "浮点音频保留超过满刻度的峰值。"))
            val stemList = JSONArray()
            if (stems && freezeId == null) {
                val stemTracks = layout.stemTracks
                reportRenderProgress(.92, "写入分轨 WAV 0%", true)
                for ((i, id) in stemTracks.withIndex()) {
                    val path = mixer.track(id, true) ?: continue
                    val stemId = newStudioId()
                    val out = ctx.file("renders/$stemId.wav", false)
                    exportRange(ctx, path, out, rate, channels, first, exportFrames) { processed ->
                        reportRenderProgress(.92 + .07 * (i + processed.toDouble() / exportFrames) / stemTracks.size,
                            "写入分轨 WAV ${i + 1}/${stemTracks.size} · ${processed * 100 / exportFrames}%")
                    }
                    files.add(out)
                    stemList.put(JSONObject().put("track_id", id).put("name", tracks.getValue(id).getString("name"))
                        .put("path", "renders/$stemId.wav").put("start_frame", first).put("frames", frames - first))
                }
            }
            ctx.progress(1.0, "手机音频已渲染")
            return ctx.result(operations, artifacts(files)).put("asset", asset).put("stems", stemList)
                .put("warnings", warnings).put("sample_peak", peak).put("render_contexts", mixer.contexts)
                .put("effect_diagnostics", mixer.diagnostics)
        } catch (error: Exception) {
            files.forEach(File::delete)
            throw error
        } finally {
            try {
                readers.close()
            } finally {
                folder.deleteRecursively()
            }
        }
    }

    private class Mixer(
        val ctx: LocalStudioJobContext, val graph: Graph, val range: RenderRange, val rate: Int, val channels: Int,
        val tempo: LocalStudioProject.TempoMap, val folder: File, val warnings: JSONArray, val freezeId: String?,
        val readers: RenderWaveReaders,
        val sparse: Boolean,
    ) {
        private val rendered = mutableMapOf<Pair<String, Boolean>, File>()
        private val indexById = graph.order.withIndex().associate { (index, id) -> id to index }
        private val outputs = graph.tracks.mapValues { routes(it.value) }
        val contexts = JSONObject()
        val diagnostics = JSONObject()
        private val media = mutableMapOf<String, File>()
        private val kernels = linkedMapOf<Int, Sinc>()

        suspend fun track(id: String, useSolo: Boolean): File? {
            ctx.checkCancelled()
            val config = graph.tracks.getValue(id)
            val active = if (useSolo) graph.active else graph.tracks.keys
            if (config.optBoolean("mute") || id !in active) return null
            val key = id to useSolo
            rendered[key]?.let { return it }
            val context = renderContext(id, graph, range, active)
            if (useSolo) contexts.put(id, context)
            val frozen = config.optJSONObject("freeze")
            if (id != freezeId && frozen != null) {
                if (sameJson(frozen.optJSONObject("render_context"), context) &&
                    sameJson(frozen.optJSONObject("signature"), freezeSignature(config, ctx.project))) {
                    val asset = ctx.asset(frozen.getString("asset_id"))
                    if (asset.getInt("sample_rate") == rate && asset.getInt("channels") == channels &&
                        asset.getLong("frames") == range.frames.toLong()) {
                        for (source in frozen.getJSONObject("signature").getJSONArray("assets").objects()) {
                            ctx.file(source.getString("path"))
                        }
                        val path = ctx.file(asset.getString("path"))
                        rendered[key] = path
                        return path
                    }
                }
                warnings.put(JSONObject().put("code", "freeze_invalidated").put("track_id", id)
                    .put("reason", "工程依赖或渲染范围变化，已重新渲染。"))
            }
            val inputs = mutableListOf<Pair<File, Double>>()
            for ((source, links) in outputs) {
                val gain = links.filter { it.first == id }.sumOf { it.second }
                if (gain > 0.0) track(source, useSolo)?.let { inputs.add(it to gain) }
            }
            val detectors = config.optJSONArray("fx").objects().filterNot { it.optBoolean("bypass") }
                .mapNotNull { it.optString("sidechain_track_id").takeIf(String::isNotEmpty) }.distinct()
            val sidechains = mutableMapOf<String, File?>()
            for (source in detectors) sidechains[source] = track(source, false)
            val clipPlans = config.optJSONArray("clips").objects().mapNotNull { prepareClip(it) }.sortedBy { it.start }
            val sparseRanges = if (sparse && useSolo && sparseLeaf(id, graph, freezeId)) {
                clipPlans.map { it.start to it.end }
            } else null
            val activeClips = mutableListOf<ClipPlan>()
            var nextClip = 0
            val path = File(folder, "${indexById.getValue(id)}-${if (useSolo) "mix" else "detector"}.wav")
            if (config.getString("kind") == "midi") {
                audioError("original_production_removed", "此旧工程含未冻结的 MIDI 音轨，请静音该轨或使用已导出的音频。")
            }
            try {
                fun renderBlocks(write: (Long, FloatArray) -> Unit) {
                    val spans = sparseRanges?.let { waveBlockRanges(it, range.frames.toLong()) }
                        ?: listOf(0L to range.frames.toLong())
                    for ((start, end) in spans) blocks(start, end, ctx) { at, count ->
                        val pcm = LocalStudioPcm(rate, channels, FloatArray(count * channels))
                        val stop = at + count
                        activeClips.removeAll { it.end <= at }
                        while (nextClip < clipPlans.size && clipPlans[nextClip].start < stop) {
                            activeClips += clipPlans[nextClip++]
                        }
                        for (clip in activeClips) mixClip(clip, pcm, at)
                        for ((source, gain) in inputs) mixWave(pcm.samples, source, at, count, gain, ctx, readers)
                        write(at, pcm.samples)
                    }
                }
                if (sparseRanges != null) {
                    writeSparseWave(path, rate, channels, range.frames.toLong(), ctx, ::renderBlocks)
                } else {
                    writeStream(path, rate, channels, 32, ctx::checkCancelled) { append ->
                        renderBlocks { _, samples -> append(samples) }
                    }
                }
            } finally {
                for (clip in clipPlans) if (clip.temporary) {
                    readers.close(clip.file)
                    clip.file.delete()
                }
            }
            readers.close(path)
            val (processed, detail) = LocalStudioEffects.applyWave(ctx, config, path, folder, rate, channels,
                range.frames.toLong(), sparseRanges) { sidechains[it] }
            diagnostics.put(if (useSolo) id else "$id:sidechain", detail)
            if (useSolo && sparseLeaf(id, graph, freezeId)) {
                readers.activeRanges[processed] = clipPlans.map { it.start to it.end }
            }
            rendered[key] = processed
            return processed
        }

        private fun kernel(sourceRate: Int): Sinc? {
            if (sourceRate == rate) return null
            return kernels[sourceRate] ?: Sinc(sourceRate.toDouble() / rate).also {
                if (kernels.size >= 8) kernels.remove(kernels.keys.first())
                kernels[sourceRate] = it
            }
        }

        private fun sourceFile(asset: JSONObject): File = media.getOrPut(asset.getString("id")) {
            val original = ctx.file(asset.getString("path"))
            if (RandomAccessFile(original, "r").use { wave(it) != null }) return@getOrPut original
            val normalized = File(folder, "media-${newStudioId()}.wav")
            val info = audioInfo(original)
            writeStream(normalized, info.sampleRate, info.channels, 32, ctx::checkCancelled) { append ->
                stream(original, check = ctx::checkCancelled) { pcm ->
                    if (pcm.sampleRate != info.sampleRate || pcm.channels != info.channels) {
                        audioError("audio_format_mismatch", "系统解码与源素材的采样格式不一致。")
                    }
                    append(pcm.samples)
                }
            }
            normalized
        }

        private suspend fun prepareClip(clip: JSONObject): ClipPlan? {
            val tick = clip.getLong("start_tick")
            val start = tempo.tickToFrame(tick)
            val end = min(range.end.toLong(), tempo.tickToFrame(tick + clip.getLong("length_ticks")))
            if (end <= start) return null
            val asset = ctx.asset(clip.getString("asset_id"))
            var file = sourceFile(asset)
            var sourceStart = clip.optLong("source_start_frame", 0)
            var sourceCount = clip.optLong("source_frame_count", asset.getLong("frames") - sourceStart)
            val speed = clip.audioNumber("playback_rate", 1.0, .25, 4.0)
            val pitch = clip.audioNumber("pitch_semitones", 0.0, -24.0, 24.0)
            var reverse = clip.audioBool("reverse", false)
            val preserve = clip.audioBool("preserve_formants", true)
            val gain = dbAmplitude(clip.audioNumber("gain_db", 0.0, -120.0, 24.0))
            val pan = clip.audioNumber("pan", 0.0, -1.0, 1.0)
            if (pan != 0.0 && channels != 2) audioError("pan_requires_stereo", "片段声像需要双声道工程。")
            val fadeInMs = clip.audioNumber("fade_in_ms", 0.0, 0.0, 600000.0)
            val fadeOutMs = clip.audioNumber("fade_out_ms", 0.0, 0.0, 600000.0)
            var info = audioInfo(file)
            if (sourceStart < 0 || sourceCount < 1 || sourceCount > info.frames - sourceStart) {
                audioError("invalid_audio_range", "片段超出素材实际采样范围。")
            }
            var transformed = false
            if (speed != 1.0 || pitch != 0.0) {
                val source = File(folder, "stretch-in-${newStudioId()}.wav")
                val output = File(folder, "stretch-out-${newStudioId()}.wav")
                val outFrames = resampledFrames(sourceCount, info.sampleRate, rate)
                try {
                    RandomAccessFile(file, "r").use { input ->
                        val wav = wave(input) ?: audioError("wave_required", "变速前素材须为 WAV。")
                        val kernel = kernel(info.sampleRate)
                        writeStream(source, rate, channels, 32, ctx::checkCancelled) { append ->
                            blocks(0, outFrames, ctx) { at, count ->
                                val block = waveSlice(input, wav, sourceStart, sourceCount, at, count, rate, reverse, kernel, ctx::checkCancelled)
                                append(convertChannels(block, channels, ctx::checkCancelled).samples)
                            }
                        }
                    }
                    LocalStudioNative.transform(source, output, speed, pitch, preserve, ctx)
                    info = audioInfo(output)
                    val expected = max(1L, (outFrames / speed).roundToLong())
                    if (info.sampleRate != rate || info.channels != channels ||
                        abs(info.frames - expected) > max(4, rate / 500)) {
                        audioError("warp_output_mismatch", "变速输出的格式或时间映射不匹配。")
                    }
                } finally {
                    source.delete()
                }
                file = output
                sourceStart = 0
                sourceCount = info.frames
                reverse = false
                transformed = true
            }
            val duration = min(end - start, resampledFrames(sourceCount, info.sampleRate, rate))
            val fadeIn = min(duration, (fadeInMs * rate / 1000).roundToLong())
            val fadeOut = min(duration, (fadeOutMs * rate / 1000).roundToLong())
            return ClipPlan(file, transformed, info.sampleRate, sourceStart, sourceCount, reverse,
                start, start + duration, gain, pan, fadeIn, fadeOut)
        }

        private fun mixClip(clip: ClipPlan, dest: LocalStudioPcm, at: Long) {
            val first = max(at, clip.start)
            val last = min(at + dest.frames, clip.end)
            if (last <= first) return
            val local = first - clip.start
            val count = (last - first).toInt()
            val source = readers.open(clip.file).let { reader ->
                waveSlice(reader.input, reader.wav, clip.sourceStart, clip.sourceCount, local, count, rate,
                    clip.reverse, kernel(clip.sourceRate), ctx::checkCancelled)
            }
            val pcm = convertChannels(source, channels, ctx::checkCancelled)
            val length = clip.end - clip.start
            val destination = (first - at).toInt()
            for (frame in 0 until count) {
                val index = local + frame
                val up = if (index < clip.fadeIn) index.toDouble() / max(1L, clip.fadeIn - 1) else 1.0
                val down = if (index >= length - clip.fadeOut && clip.fadeOut > 1) {
                    (length - 1 - index).toDouble() / (clip.fadeOut - 1)
                } else 1.0
                for (channel in 0 until channels) {
                    dest.samples[(destination + frame) * channels + channel] +=
                        (pcm.samples[frame * channels + channel] * clip.gain * up * down * balance(clip.pan, channel)).toFloat()
                }
            }
        }
    }

    private data class ClipPlan(val file: File, val temporary: Boolean, val sourceRate: Int, val sourceStart: Long,
                                val sourceCount: Long, val reverse: Boolean, val start: Long, val end: Long,
                                val gain: Double, val pan: Double, val fadeIn: Long, val fadeOut: Long)

    private inline fun blocks(start: Long, end: Long, ctx: LocalStudioJobContext, consume: (Long, Int) -> Unit) {
        var at = start
        while (at < end) {
            ctx.checkCancelled()
            val count = min(BLOCK_FRAMES.toLong(), end - at).toInt()
            consume(at, count)
            at += count
        }
    }

    private fun mixWave(destination: FloatArray, input: File, start: Long, count: Int, gain: Double,
                        ctx: LocalStudioJobContext, readers: RenderWaveReaders) {
        ctx.checkCancelled()
        val reader = readers.open(input)
        val wav = reader.wav
        if (start < 0 || count < 1 || count.toLong() > wav.info.frames - start) {
            audioError("invalid_audio_range", "WAV 采样范围超出文件长度。")
        }
        if (count * wav.info.channels != destination.size) {
            audioError("invalid_track_render", "中间轨道采样帧数不匹配。")
        }
        if (readers.activeRanges[input]?.none { it.first < start + count && it.second > start } == true) return
        val buffer = reader.buffer
        reader.input.seek(wav.dataOffset + start * wav.stride)
        var offset = 0
        while (offset < destination.size) {
            ctx.checkCancelled()
            val n = min(BLOCK_FRAMES * wav.info.channels, destination.size - offset)
            reader.input.readFully(buffer.array(), 0, n * (wav.bits / 8))
            buffer.position(0)
            repeat(n) {
                destination[offset] += (waveSample(buffer, wav.format, wav.bits) * gain).toFloat()
                offset++
            }
        }
    }

    private fun exportRange(ctx: LocalStudioJobContext, input: File, output: File, rate: Int, channels: Int,
                            start: Long, frames: Long, progress: (Long) -> Unit): Double {
        var peak = 0.0
        var processed = 0L
        writeStream(output, rate, channels, 32, ctx::checkCancelled) { append ->
            stream(input, start, frames, check = ctx::checkCancelled) { pcm ->
                if (pcm.sampleRate != rate || pcm.channels != channels) audioError("invalid_track_render", "导出音频格式与工程不匹配。")
                peak = max(peak, samplePeak(pcm, ctx))
                append(pcm.samples)
                processed += pcm.frames
                progress(processed)
            }
        }
        return peak
    }

    private fun register(asset: JSONObject) = JSONObject().put("type", "register_asset").put("asset", asset)

    private fun artifacts(files: List<File>): JSONArray = JSONArray(files.map { "renders/${it.name}" })

    private fun balance(pan: Double, channel: Int): Double =
        if (channel == 0 && pan > 0 || channel == 1 && pan < 0) cos(pan * PI / 2) else 1.0

    private fun samplePeak(pcm: LocalStudioPcm, ctx: LocalStudioJobContext, first: Int = 0): Double {
        var peak = 0.0
        for (i in first * pcm.channels until pcm.samples.size) {
            if (i % BLOCK_FRAMES == 0) ctx.checkCancelled()
            peak = max(peak, abs(pcm.samples[i].finiteSample().toDouble()))
        }
        return peak
    }

}
