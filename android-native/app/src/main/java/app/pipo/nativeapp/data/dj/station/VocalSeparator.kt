package app.pipo.nativeapp.data.dj.station

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import app.pipo.nativeapp.DiagnosticsLogStore
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 接缝窗口的人声/伴奏分离：Open-Unmix（umxhq，MIT）ONNX 模型 + onnxruntime CPU 推理。
 * 输入输出都是 f32 LE 交错立体声裸文件（Rust 解码写出、Rust 渲染读入），44.1kHz；STFT 参数与 openunmix 一致：
 * n_fft 4096、hop 1024、周期 Hann 窗、center=True 反射填充、2049 个 bin；伴奏 = 混音谱 × clip((|X| − V)/|X|, 0, 1)。
 *
 * 包里还有 drums / bass / other 三个模型时可做 4 轨分离（[separateLayers]），供 Mixtape 的分层交接用。
 */
class VocalSeparator private constructor(
    private val session: OrtSession,
    /** drums / bass / other；三个都在才能做 4 轨分离。 */
    private val layerSessions: Map<String, OrtSession>,
    private val env: OrtEnvironment,
) {

    class Result(val outputPath: String, val frames: Int, val vocalRatio: Float, val elapsedMs: Long)

    class LayerResult(val frames: Int, val vocalRatio: Float, val otherRatio: Float, val elapsedMs: Long)

    /** 4 轨分离可用（四个模型都加载成功）。 */
    val layered: Boolean get() = layerSessions.size == LAYER_TARGETS.size

    /** 分离一段窗口，把伴奏写到 [outputPath]；返回 null = 这段不适合（采样率不对、太短、推理失败）。 */
    fun separateToFile(inputPath: String, sampleRate: Int, outputPath: String): Result? {
        if (sampleRate != SAMPLE_RATE) return null
        val startedAt = System.currentTimeMillis()
        val interleaved = readF32(File(inputPath)) ?: return null
        val frames = interleaved.size / 2
        if (frames < N_FFT * 2) return null
        val left = FloatArray(frames) { interleaved[it * 2] }
        val right = FloatArray(frames) { interleaved[it * 2 + 1] }
        val stftL = stft(left)
        val stftR = stft(right)
        val nFrames = stftL.frames
        // 模型输入 (nb_frames, nb_samples=1, nb_channels=2, nb_bins)
        val mag = FloatArray(nFrames * 2 * BINS)
        var mixEnergy = 0.0
        for (f in 0 until nFrames) {
            for (bin in 0 until BINS) {
                val ml = stftL.magnitude(f, bin)
                val mr = stftR.magnitude(f, bin)
                mag[(f * 2 + 0) * BINS + bin] = ml
                mag[(f * 2 + 1) * BINS + bin] = mr
                mixEnergy += ml * ml + mr * mr
            }
        }
        val vocals = try {
            runModel(mag, nFrames)
        } catch (error: Exception) {
            DiagnosticsLogStore.record(area = "dj", event = "dj_separate_failed", fields = mapOf("errorType" to error::class.java.simpleName, "message" to error.message?.take(120)))
            return null
        } ?: return null
        var vocalEnergy = 0.0
        for (f in 0 until nFrames) {
            for (bin in 0 until BINS) {
                for (ch in 0 until 2) {
                    val idx = (f * 2 + ch) * BINS + bin
                    val m = mag[idx]
                    val v = vocals[idx].coerceIn(0f, m)
                    vocalEnergy += v * v
                    val keep = if (m > 1e-9f) ((m - v) / m).coerceIn(0f, 1f) else 1f
                    (if (ch == 0) stftL else stftR).scale(f, bin, keep)
                }
            }
        }
        val outL = istft(stftL, frames)
        val outR = istft(stftR, frames)
        val out = FloatArray(frames * 2)
        var outEnergy = 0.0
        var inEnergy = 0.0
        for (i in 0 until frames) {
            out[i * 2] = outL[i]
            out[i * 2 + 1] = outR[i]
            outEnergy += outL[i] * outL[i] + outR[i] * outR[i]
            inEnergy += left[i] * left[i] + right[i] * right[i]
        }
        // 自检：伴奏不可能比混音更响，也不能有 NaN；不对劲就不用这段分离结果（原声渲染）。
        if (!outEnergy.isFinite() || outEnergy > inEnergy * 1.1 + 1e-6) {
            DiagnosticsLogStore.record(area = "dj", event = "dj_separate_rejected", fields = mapOf("outEnergy" to outEnergy, "inEnergy" to inEnergy))
            return null
        }
        writePcm16(File(outputPath), out)
        val ratio = if (mixEnergy > 0.0) sqrt(vocalEnergy / mixEnergy).toFloat() else 0f
        return Result(outputPath, frames, ratio, System.currentTimeMillis() - startedAt)
    }

    fun separateLayers(inputPath: String, sampleRate: Int, instPath: String?, otherPath: String?): LayerResult? =
        separateLayers(inputPath, sampleRate, instPath, otherPath, vocalPath = null)

    /**
     * 4 轨分离：vocals / drums / bass / other 四个模型各估一份幅度，按幅度平方占比做软掩码（四层相加正好是原混音）。
     * 按非空路径写出各层：[instPath] 是伴奏（鼓 + 贝斯 + 其它），其余路径各对应一个模型声部。
     * 返回 null = 这段不适合（模型不全、采样率不对、太短、推理失败或自检不过）。
     */
    fun separateLayers(
        inputPath: String,
        sampleRate: Int,
        instPath: String?,
        otherPath: String?,
        vocalPath: String?,
        drumsPath: String? = null,
        bassPath: String? = null,
    ): LayerResult? {
        if (!layered || sampleRate != SAMPLE_RATE) return null
        if (instPath == null && otherPath == null && vocalPath == null && drumsPath == null && bassPath == null) return null
        val startedAt = System.currentTimeMillis()
        val interleaved = readF32(File(inputPath)) ?: return null
        val frames = interleaved.size / 2
        if (frames < N_FFT * 2) return null
        val left = FloatArray(frames) { interleaved[it * 2] }
        val right = FloatArray(frames) { interleaved[it * 2 + 1] }
        val stftL = stft(left)
        val stftR = stft(right)
        val nFrames = stftL.frames
        val size = nFrames * 2 * BINS
        val mag = FloatArray(size)
        for (f in 0 until nFrames) {
            for (bin in 0 until BINS) {
                mag[(f * 2 + 0) * BINS + bin] = stftL.magnitude(f, bin)
                mag[(f * 2 + 1) * BINS + bin] = stftR.magnitude(f, bin)
            }
        }
        // 只为需要单独输出的鼓和贝斯保留分子，否则沿用原有共享分母。
        val vocalPower = FloatArray(size)
        val otherPower = FloatArray(size)
        val total = FloatArray(size)
        val drumsPower = if (drumsPath != null) FloatArray(size) else total
        val bassPower = if (bassPath != null) FloatArray(size) else total
        val ok = try {
            runPair(
                { runPowerInto(session, mag, nFrames, vocalPower, accumulate = false) },
                { runPowerInto(layerSessions.getValue("other"), mag, nFrames, otherPower, accumulate = false) },
            ) && runPair(
                { runPowerInto(layerSessions.getValue("drums"), mag, nFrames, drumsPower, accumulate = drumsPath == null) },
                { runPowerInto(layerSessions.getValue("bass"), mag, nFrames, bassPower, accumulate = bassPath == null) },
            )
        } catch (error: Exception) {
            DiagnosticsLogStore.record(area = "dj", event = "dj_separate_failed", fields = mapOf("layers" to true, "errorType" to error::class.java.simpleName, "message" to error.message?.take(120)))
            false
        }
        if (!ok) return null
        var mixEnergy = 0.0
        var vocalEnergy = 0.0
        var otherEnergy = 0.0
        for (i in 0 until size) {
            var sum = total[i] + vocalPower[i] + otherPower[i]
            if (drumsPath != null) sum += drumsPower[i]
            if (bassPath != null) sum += bassPower[i]
            val m = mag[i]
            mixEnergy += m * m
            // 四个模型都几乎没估出东西的格子按“全是伴奏/其它”。
            val vocalShare = if (sum > 1e-12f) vocalPower[i] / sum else 0f
            val otherShare = if (sum > 1e-12f) otherPower[i] / sum else 1f
            vocalEnergy += (m * vocalShare).let { it * it }
            otherEnergy += (m * otherShare).let { it * it }
            if (vocalPath != null) {
                vocalPower[i] = vocalShare.coerceIn(0f, 1f)
            } else if (instPath != null) {
                vocalPower[i] = (1f - vocalShare).coerceIn(0f, 1f)
            }
            if (otherPath != null) otherPower[i] = otherShare.coerceIn(0f, 1f)
            if (drumsPath != null) drumsPower[i] = if (sum > 1e-12f) (drumsPower[i] / sum).coerceIn(0f, 1f) else 0f
            if (bassPath != null) bassPower[i] = if (sum > 1e-12f) (bassPower[i] / sum).coerceIn(0f, 1f) else 0f
        }

        // renderMasked 会修改复数谱。只有后面还要写其它层时才复制，最后一层直接复用原谱。
        fun writeLayer(path: String, mask: FloatArray, layer: String, keepSpectrum: Boolean): Boolean {
            val specL = if (keepSpectrum) stftL.copy() else stftL
            val specR = if (keepSpectrum) stftR.copy() else stftR
            val out = renderMasked(specL, specR, mask, nFrames, frames) ?: return false
            if (!selfCheck(out, left, right, layer)) return false
            // Complementary masks can expose peaks that cancelled in the original mix.
            // Preserve them until the final mix limiter instead of clipping each stem.
            if (File(path).extension == "f32") writeF32(File(path), out) else writePcm16(File(path), out)
            DiagnosticsLogStore.record("dj", "dj_stem_precision", mapOf(
                "layer" to layer, "format" to File(path).extension,
                "peak" to out.maxOf { kotlin.math.abs(it) },
                "overFullScaleSamples" to out.count { kotlin.math.abs(it) > 1f },
            ))
            return true
        }
        if (drumsPath != null && !writeLayer(drumsPath, drumsPower, "drums", bassPath != null || vocalPath != null || instPath != null || otherPath != null)) {
            return null
        }
        if (bassPath != null && !writeLayer(bassPath, bassPower, "bass", vocalPath != null || instPath != null || otherPath != null)) {
            return null
        }
        if (vocalPath != null && !writeLayer(vocalPath, vocalPower, "vocals", instPath != null || otherPath != null)) {
            return null
        }
        if (instPath != null) {
            // 已写出人声时，把同一块掩码改成其互补的伴奏掩码。
            if (vocalPath != null) {
                for (i in vocalPower.indices) vocalPower[i] = 1f - vocalPower[i]
            }
            if (!writeLayer(instPath, vocalPower, "inst", otherPath != null)) return null
        }
        if (otherPath != null && !writeLayer(otherPath, otherPower, "other", keepSpectrum = false)) return null
        return LayerResult(
            frames = frames,
            vocalRatio = if (mixEnergy > 0.0) sqrt(vocalEnergy / mixEnergy).toFloat() else 0f,
            otherRatio = if (mixEnergy > 0.0) sqrt(otherEnergy / mixEnergy).toFloat() else 0f,
            elapsedMs = System.currentTimeMillis() - startedAt,
        )
    }

    /** 两个模型并行推理（一个在后台线程，一个在调用线程），各自的输出直接折算进目标数组。 */
    private fun runPair(first: () -> Boolean, second: () -> Boolean): Boolean {
        val future = LAYER_EXECUTOR.submit<Boolean> { second() }
        val a = first()
        val b = future.get()
        return a && b
    }

    /**
     * 跑一个模型，把输出幅度（截到不超过混音幅度）的平方写进 [target]；[accumulate] 时累加（drums 与 bass 并行累加进
     * 同一个从 0 开始的数组，逐格加法在 target 上加锁串行，推理本身仍并行）。
     */
    private fun runPowerInto(
        model: OrtSession,
        mag: FloatArray,
        nFrames: Int,
        target: FloatArray,
        accumulate: Boolean,
    ): Boolean {
        val shape = longArrayOf(nFrames.toLong(), 1L, 2L, BINS.toLong())
        val inputName = model.inputNames.firstOrNull() ?: return false
        OnnxTensor.createTensor(env, FloatBuffer.wrap(mag), shape).use { tensor ->
            model.run(mapOf(inputName to tensor)).use { result ->
                val output = result[0] as? OnnxTensor ?: return false
                val buffer = output.floatBuffer
                if (buffer.remaining() < mag.size) return false
                if (accumulate) {
                    synchronized(target) {
                        for (i in mag.indices) {
                            val v = buffer.get(i).coerceIn(0f, mag[i])
                            target[i] += v * v
                        }
                    }
                } else {
                    for (i in mag.indices) {
                        val v = buffer.get(i).coerceIn(0f, mag[i])
                        target[i] = v * v
                    }
                }
                return true
            }
        }
    }

    /** 掩码乘到两声道复数谱上再 ISTFT，交错成立体声。 */
    private fun renderMasked(specL: Spectrogram, specR: Spectrogram, mask: FloatArray, nFrames: Int, frames: Int): FloatArray? {
        for (f in 0 until nFrames) {
            for (bin in 0 until BINS) {
                specL.scale(f, bin, mask[(f * 2 + 0) * BINS + bin])
                specR.scale(f, bin, mask[(f * 2 + 1) * BINS + bin])
            }
        }
        val outL = istft(specL, frames)
        val outR = istft(specR, frames)
        return FloatArray(frames * 2) { i -> if (i % 2 == 0) outL[i / 2] else outR[i / 2] }
    }

    /** 自检：分离层不可能比混音更响，也不能有 NaN；不对劲就不用（按原声渲染）。 */
    private fun selfCheck(out: FloatArray, left: FloatArray, right: FloatArray, layer: String): Boolean {
        var outEnergy = 0.0
        for (v in out) outEnergy += v * v
        var inEnergy = 0.0
        for (i in left.indices) inEnergy += left[i] * left[i] + right[i] * right[i]
        if (outEnergy.isFinite() && outEnergy <= inEnergy * 1.1 + 1e-6) return true
        DiagnosticsLogStore.record(area = "dj", event = "dj_separate_rejected", fields = mapOf("layer" to layer, "outEnergy" to outEnergy, "inEnergy" to inEnergy))
        return false
    }

    private fun runModel(mag: FloatArray, nFrames: Int): FloatArray? {
        val shape = longArrayOf(nFrames.toLong(), 1L, 2L, BINS.toLong())
        val inputName = session.inputNames.firstOrNull() ?: return null
        OnnxTensor.createTensor(env, FloatBuffer.wrap(mag), shape).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                val value = result[0].value
                @Suppress("UNCHECKED_CAST")
                val nested = value as? Array<Array<Array<FloatArray>>> ?: return null
                val flat = FloatArray(nFrames * 2 * BINS)
                for (f in 0 until nFrames) {
                    val sample = nested[f][0]
                    for (ch in 0 until 2) {
                        System.arraycopy(sample[ch], 0, flat, (f * 2 + ch) * BINS, BINS)
                    }
                }
                return flat
            }
        }
    }

    // ---------- STFT / ISTFT（与 torch.stft(center=True, pad_mode='reflect', hann periodic) 一致） ----------

    private class Spectrogram(val frames: Int, val re: FloatArray, val im: FloatArray) {
        fun magnitude(f: Int, bin: Int): Float {
            val i = f * BINS + bin
            return sqrt(re[i] * re[i] + im[i] * im[i])
        }

        fun scale(f: Int, bin: Int, k: Float) {
            val i = f * BINS + bin
            re[i] *= k
            im[i] *= k
        }

        fun copy(): Spectrogram = Spectrogram(frames, re.copyOf(), im.copyOf())
    }

    private fun stft(signal: FloatArray): Spectrogram {
        val pad = N_FFT / 2
        val padded = FloatArray(signal.size + 2 * pad)
        System.arraycopy(signal, 0, padded, pad, signal.size)
        // 反射填充（不含边界样本），与 torch 的 reflect 一致。
        for (i in 0 until pad) {
            padded[pad - 1 - i] = signal[(i + 1).coerceAtMost(signal.size - 1)]
            padded[pad + signal.size + i] = signal[(signal.size - 2 - i).coerceAtLeast(0)]
        }
        val frames = 1 + (padded.size - N_FFT) / HOP
        val re = FloatArray(frames * BINS)
        val im = FloatArray(frames * BINS)
        val bufRe = DoubleArray(N_FFT)
        val bufIm = DoubleArray(N_FFT)
        for (f in 0 until frames) {
            val offset = f * HOP
            for (n in 0 until N_FFT) {
                bufRe[n] = padded[offset + n] * WINDOW[n]
                bufIm[n] = 0.0
            }
            fft(bufRe, bufIm, inverse = false)
            for (bin in 0 until BINS) {
                re[f * BINS + bin] = bufRe[bin].toFloat()
                im[f * BINS + bin] = bufIm[bin].toFloat()
            }
        }
        return Spectrogram(frames, re, im)
    }

    private fun istft(spec: Spectrogram, length: Int): FloatArray {
        val pad = N_FFT / 2
        val total = (spec.frames - 1) * HOP + N_FFT
        val out = DoubleArray(total)
        val norm = DoubleArray(total)
        val bufRe = DoubleArray(N_FFT)
        val bufIm = DoubleArray(N_FFT)
        for (f in 0 until spec.frames) {
            for (bin in 0 until BINS) {
                bufRe[bin] = spec.re[f * BINS + bin].toDouble()
                bufIm[bin] = spec.im[f * BINS + bin].toDouble()
            }
            // 实信号的共轭对称补全另一半频谱。
            for (bin in 1 until N_FFT / 2) {
                bufRe[N_FFT - bin] = bufRe[bin]
                bufIm[N_FFT - bin] = -bufIm[bin]
            }
            fft(bufRe, bufIm, inverse = true)
            val offset = f * HOP
            for (n in 0 until N_FFT) {
                out[offset + n] += bufRe[n] * WINDOW[n]
                norm[offset + n] += WINDOW[n] * WINDOW[n]
            }
        }
        val result = FloatArray(length)
        for (i in 0 until length) {
            val j = i + pad
            val d = norm[j]
            result[i] = if (d > 1e-8) (out[j] / d).toFloat() else 0f
        }
        return result
    }

    companion object {
        const val SAMPLE_RATE = 44_100
        const val N_FFT = 4096
        const val HOP = 1024
        const val BINS = N_FFT / 2 + 1
        const val MODEL_ASSET = "models/umx_vocals_int8.onnx"
        /** 4 轨分离的另外三个目标（同一套 Open-Unmix UMX-HQ 权重，导出方式与 vocals 相同）。 */
        private val LAYER_TARGETS = listOf("drums", "bass", "other")
        private fun layerAsset(target: String) = "models/umx_${target}_int8.onnx"
        /** 两两并行推理用的后台线程（另一个在调用线程上跑）。 */
        private val LAYER_EXECUTOR = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "dj-stem-separator").apply { isDaemon = true }
        }

        private val WINDOW: DoubleArray = DoubleArray(N_FFT) { n -> 0.5 - 0.5 * cos(2.0 * PI * n / N_FFT) }
        private val BIT_REVERSE: IntArray = IntArray(N_FFT).also { table ->
            val bits = Integer.numberOfTrailingZeros(N_FFT)
            for (i in 0 until N_FFT) table[i] = Integer.reverse(i) ushr (32 - bits)
        }
        private val TWIDDLE_RE = DoubleArray(N_FFT / 2) { k -> cos(-2.0 * PI * k / N_FFT) }
        private val TWIDDLE_IM = DoubleArray(N_FFT / 2) { k -> sin(-2.0 * PI * k / N_FFT) }

        @Volatile
        private var shared: VocalSeparator? = null
        private var unavailable = false

        /** 模型资产在不在包里（没有就整个功能静默关闭）。 */
        fun available(context: Context): Boolean =
            runCatching { context.assets.list("models")?.contains(MODEL_ASSET.substringAfterLast('/')) == true }.getOrDefault(false)

        /** 4 轨分离的模型都在包里（规划时决定分层交接能不能用；真正加载失败时构建器会回退到不分层）。 */
        fun layersAvailable(context: Context): Boolean = runCatching {
            val names = context.assets.list("models")?.toSet().orEmpty()
            (listOf(MODEL_ASSET) + LAYER_TARGETS.map(::layerAsset)).all { it.substringAfterLast('/') in names }
        }.getOrDefault(false)

        /** 懒加载的共享实例（模型约十几 MB，整个进程一份）；加载失败后不再重试。 */
        @Synchronized
        fun get(context: Context): VocalSeparator? {
            shared?.let { return it }
            if (unavailable || !available(context)) return null
            return try {
                val env = OrtEnvironment.getEnvironment()
                fun load(asset: String): OrtSession {
                    val bytes = context.assets.open(asset).use { it.readBytes() }
                    val options = OrtSession.SessionOptions().apply {
                        setIntraOpNumThreads(2)
                        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    }
                    return env.createSession(bytes, options)
                }
                val vocals = load(MODEL_ASSET)
                // 另外三个模型缺任何一个就只做人声/伴奏两轨（分层交接整体关闭），不影响已有功能。
                val names = runCatching { context.assets.list("models")?.toSet() }.getOrNull().orEmpty()
                val layers = if (LAYER_TARGETS.all { layerAsset(it).substringAfterLast('/') in names }) {
                    runCatching { LAYER_TARGETS.associateWith { load(layerAsset(it)) } }
                        .onFailure {
                            DiagnosticsLogStore.record(area = "dj", event = "dj_separator_layers_unavailable", fields = mapOf("errorType" to it::class.java.simpleName, "message" to it.message?.take(120)))
                        }
                        .getOrDefault(emptyMap())
                } else {
                    emptyMap()
                }
                VocalSeparator(vocals, layers, env).also { shared = it }
            } catch (error: Throwable) {
                unavailable = true
                DiagnosticsLogStore.record(area = "dj", event = "dj_separator_unavailable", fields = mapOf("errorType" to error::class.java.simpleName, "message" to error.message?.take(120)))
                null
            }
        }

        /** 就地 FFT（基 2，N_FFT 点）；inverse 时除以 N。 */
        private fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
            val n = N_FFT
            for (i in 0 until n) {
                val j = BIT_REVERSE[i]
                if (j > i) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
            var size = 2
            while (size <= n) {
                val half = size / 2
                val step = n / size
                var start = 0
                while (start < n) {
                    var k = 0
                    for (j in 0 until half) {
                        val wr = TWIDDLE_RE[k]
                        val wi = if (inverse) -TWIDDLE_IM[k] else TWIDDLE_IM[k]
                        val a = start + j
                        val b = a + half
                        val xr = re[b] * wr - im[b] * wi
                        val xi = re[b] * wi + im[b] * wr
                        re[b] = re[a] - xr
                        im[b] = im[a] - xi
                        re[a] += xr
                        im[a] += xi
                        k += step
                    }
                    start += size
                }
                size *= 2
            }
            if (inverse) {
                val inv = 1.0 / n
                for (i in 0 until n) {
                    re[i] *= inv
                    im[i] *= inv
                }
            }
        }

        private fun readF32(file: File): FloatArray? {
            if (!file.exists()) return null
            val bytes = file.readBytes()
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val floats = FloatArray(bytes.size / 4)
            buffer.asFloatBuffer().get(floats)
            return floats
        }

        /** 伴奏按 16 位 PCM 落盘（Rust `apply_stem` 按扩展名区分 .f32 / 其它 = i16），体积是 f32 的一半。 */
        private fun writePcm16(file: File, samples: FloatArray) {
            file.parentFile?.mkdirs()
            val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            val shorts = buffer.asShortBuffer()
            for (sample in samples) {
                shorts.put((sample.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
            }
            file.writeBytes(buffer.array())
        }

        private fun writeF32(file: File, samples: FloatArray) {
            file.parentFile?.mkdirs()
            val buffer = ByteBuffer.allocate(16_384).order(ByteOrder.LITTLE_ENDIAN)
            file.outputStream().buffered().use { output ->
                for (sample in samples) {
                    if (buffer.remaining() < 4) {
                        output.write(buffer.array(), 0, buffer.position())
                        buffer.clear()
                    }
                    buffer.putFloat(sample)
                }
                output.write(buffer.array(), 0, buffer.position())
            }
        }
    }
}
