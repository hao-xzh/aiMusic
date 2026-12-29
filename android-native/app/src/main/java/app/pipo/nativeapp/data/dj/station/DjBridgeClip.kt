package app.pipo.nativeapp.data.dj.station

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

internal data class DjBridgeClip(
    val bpm: Double,
    val startOffsetMs: Double,
    val gainDb: Double,
    val sound: Sound,
    val notes: List<Note>,
) {
    enum class Sound(val key: String) {
        SoftKeys("soft_keys"),
        WarmPad("warm_pad"),
    }

    data class Note(val pitch: Int, val startBeat: Double, val lengthBeats: Double, val velocity: Double)

    fun noteWindowMs(): ClosedFloatingPointRange<Double> {
        val beatMs = 60_000.0 / bpm
        return (startOffsetMs + notes.minOf { it.startBeat } * beatMs)..
            (startOffsetMs + notes.maxOf { it.startBeat + it.lengthBeats } * beatMs)
    }

    fun toTool(): JSONObject = JSONObject()
        .put("bpm", bpm).put("start_offset_ms", startOffsetMs).put("gain_db", gainDb)
        .put("sound", sound.key).put("notes", JSONArray(notes.map { note ->
            JSONObject().put("pitch", note.pitch).put("start_beat", note.startBeat)
                .put("length_beats", note.lengthBeats).put("velocity", note.velocity)
        }))

    /**
     * [offsetMs] is the outgoing overlap start measured from frame zero of [source].
     * [availableMs] is the duration from that point that the outgoing melody will actually use.
     * The caller supplies both coordinates in the source stem's timebase and ensures the bridge
     * begins within the active melody slice. A note that exceeds the supplied range is rejected.
     * The input is interleaved stereo little-endian PCM, and [output] is the entire float stem.
     */
    fun blendInto(source: File, output: File, sampleRate: Int, offsetMs: Double, availableMs: Double): JSONObject? {
        val sampleBytes = when (source.extension) {
            "pcm16" -> 2
            "f32" -> 4
            else -> return null
        }
        if (output.extension != "f32" || sampleRate !in 8_000..192_000 || !source.isFile ||
            !offsetMs.isFinite() || !availableMs.isFinite() || availableMs <= 0
        ) return null
        val bytesPerFrame = sampleBytes * CHANNELS
        val byteCount = source.length()
        if (byteCount == 0L || byteCount % bytesPerFrame != 0L) return null
        val frames = byteCount / bytesPerFrame
        val beatMs = 60_000.0 / bpm
        fun relativeNoteMs(beat: Double) = startOffsetMs + beat * beatMs
        val noteWindow = noteWindowMs()
        val clipStartMs = offsetMs + noteWindow.start
        val clipEndMs = offsetMs + noteWindow.endInclusive
        if (clipStartMs < 0 || noteWindow.endInclusive > availableMs || clipEndMs > frames * 1_000.0 / sampleRate) return null

        // Include exactly the frames whose timestamps fall within each note's half-open interval.
        fun frameAt(ms: Double) = ceil(ms * sampleRate / 1_000.0).toLong()
        val startFrame = frameAt(clipStartMs)
        val endFrame = frameAt(clipEndMs)
        val generatedFrames = (endFrame - startFrame).toInt()
        val generated = FloatArray(generatedFrames * CHANNELS)
        for (note in notes) {
            val noteStartMs = offsetMs + relativeNoteMs(note.startBeat)
            val noteEndMs = offsetMs + relativeNoteMs(note.startBeat + note.lengthBeats)
            val noteStartFrame = frameAt(noteStartMs)
            renderNote(note, sampleRate, (noteStartFrame - startFrame).toInt(),
                (frameAt(noteEndMs) - noteStartFrame).toInt(), generated)
        }
        // 复音超过峰值上限时，只对整个旋律施加同一个增益，保留各音符的力度与音色。
        val unscaledPeak = generated.maxOf { abs(it) }
        val gain = (10.0.pow(gainDb / 20.0) / unscaledPeak.coerceAtLeast(1.0f)).toFloat()
        for (index in generated.indices) {
            generated[index] *= gain
        }

        val metrics = toTool().put("actual_start_ms", startFrame * 1_000.0 / sampleRate)
            .put("actual_end_ms", endFrame * 1_000.0 / sampleRate)
            .put("generated_peak", (unscaledPeak * gain).toDouble()).put("frames", frames).put("generated_frames", generatedFrames)
        return try {
            if (source.canonicalFile == output.canonicalFile) return null
            val target = output.absoluteFile
            val temporary = File.createTempFile(".dj-bridge-", ".f32", target.parentFile)
            try {
                writeStem(source, temporary, sampleBytes, frames, startFrame, endFrame, generated)
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING)
                metrics
            } finally {
                temporary.delete()
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun renderNote(note: Note, sampleRate: Int, start: Int, frames: Int, generated: FloatArray) {
        val keys = sound == Sound.SoftKeys
        val attack = minOf(sampleRate * if (keys) 0.015 else 0.09, frames * 0.20)
        val decay = minOf(sampleRate * if (keys) 0.14 else 0.20, frames * 0.30)
        val release = minOf(sampleRate * if (keys) 0.10 else 0.24, frames * 0.30)
        val sustain = if (keys) 0.48 else 0.76
        val frequency = 440.0 * 2.0.pow((note.pitch - 69) / 12.0)
        val phaseStep = 2.0 * PI * frequency / sampleRate
        val stepSin = sin(phaseStep)
        val stepCos = cos(phaseStep)
        val pan = ((note.pitch % 7) - 3) * 0.045
        var phaseSin = 0.0
        var phaseCos = 1.0
        for (frame in 0 until frames) {
            val level = when {
                frame < attack -> frame / attack
                frame < attack + decay -> 1.0 - (1.0 - sustain) * (frame - attack) / decay
                frame >= frames - release -> sustain * (frames - 1 - frame).coerceAtLeast(0) / release
                else -> sustain
            } * note.velocity
            val second = 2.0 * phaseSin * phaseCos
            val third = phaseSin * (3.0 - 4.0 * phaseSin * phaseSin)
            val fundamental = phaseSin * 0.76 + third * if (keys) 0.08 else 0.03
            val stereoHarmonic = if (keys) 0.10 else 0.07
            val index = (start + frame) * CHANNELS
            generated[index] += ((fundamental + second * (stereoHarmonic - 0.025)) * level * (0.9 - pan)).toFloat()
            generated[index + 1] += ((fundamental + second * (stereoHarmonic + 0.025)) * level * (0.9 + pan)).toFloat()
            val nextSin = phaseSin * stepCos + phaseCos * stepSin
            phaseCos = phaseCos * stepCos - phaseSin * stepSin
            phaseSin = nextSin
        }
    }

    private fun writeStem(
        source: File,
        target: File,
        sampleBytes: Int,
        frames: Long,
        startFrame: Long,
        endFrame: Long,
        generated: FloatArray,
    ) {
        val sourceFrameBytes = sampleBytes * CHANNELS
        val outputFrameBytes = Float.SIZE_BYTES * CHANNELS
        val inputBytes = ByteArray(BLOCK_FRAMES * sourceFrameBytes)
        val outputBytes = if (sampleBytes == Float.SIZE_BYTES) inputBytes else ByteArray(BLOCK_FRAMES * outputFrameBytes)
        val inputPcm = ByteBuffer.wrap(inputBytes).order(ByteOrder.LITTLE_ENDIAN)
        val outputPcm = ByteBuffer.wrap(outputBytes).order(ByteOrder.LITTLE_ENDIAN)
        DataInputStream(source.inputStream()).use { input ->
            target.outputStream().use { destination ->
                var blockStart = 0L
                while (blockStart < frames) {
                    val count = minOf(BLOCK_FRAMES.toLong(), frames - blockStart).toInt()
                    input.readFully(inputBytes, 0, count * sourceFrameBytes)
                    if (sampleBytes == Short.SIZE_BYTES) {
                        for (index in 0 until count * CHANNELS) {
                            val sample = inputPcm.getShort(index * Short.SIZE_BYTES) / 32768.0f
                            outputPcm.putFloat(index * Float.SIZE_BYTES, sample)
                        }
                    }
                    val mixStart = maxOf(startFrame, blockStart)
                    val mixEnd = minOf(endFrame, blockStart + count)
                    for (frame in mixStart until mixEnd) {
                        for (channel in 0 until CHANNELS) {
                            val bridge = generated[(frame - startFrame).toInt() * CHANNELS + channel]
                            if (bridge == 0.0f) continue
                            val sampleIndex = (frame - blockStart).toInt() * outputFrameBytes + channel * Float.SIZE_BYTES
                            val original = outputPcm.getFloat(sampleIndex)
                            if (!original.isFinite()) throw IOException("non-finite stem sample")
                            // 分轨保持浮点线性叠加，峰值由完整过渡的原生限幅器处理。
                            outputPcm.putFloat(sampleIndex, original + bridge)
                        }
                    }
                    destination.write(outputBytes, 0, count * outputFrameBytes)
                    blockStart += count
                }
                if (input.read() != -1) throw IOException("stem length changed during read")
            }
        }
    }

    companion object {
        const val MAX_START_OFFSET_MS = 7_000.0
        private const val CHANNELS = 2
        private const val BLOCK_FRAMES = 4_096
        private const val MAX_NOTES = 24
        private const val MAX_CLIP_MS = 8_000.0
        private val clipKeys = listOf("bpm", "start_offset_ms", "gain_db", "sound", "notes")
        private val noteKeys = listOf("pitch", "start_beat", "length_beats", "velocity")

        fun fromTool(json: JSONObject): DjBridgeClip? {
            if (json.keys().asSequence().any { it !in clipKeys }) return null
            val bpm = json.number("bpm", 55.0, 180.0) ?: return null
            val startOffsetMs = json.number("start_offset_ms", 0.0, MAX_START_OFFSET_MS) ?: return null
            val gainDb = json.number("gain_db", -30.0, -12.0) ?: return null
            val sound = Sound.entries.firstOrNull { it.key == json.opt("sound") } ?: return null
            val rawNotes = json.optJSONArray("notes") ?: return null
            if (rawNotes.length() !in 1..MAX_NOTES) return null
            val notes = ArrayList<Note>(rawNotes.length())
            for (index in 0 until rawNotes.length()) {
                val raw = rawNotes.optJSONObject(index) ?: return null
                if (raw.keys().asSequence().any { it !in noteKeys }) return null
                val pitch = raw.number("pitch", 40.0, 84.0) ?: return null
                if (pitch != pitch.toInt().toDouble()) return null
                val startBeat = raw.number("start_beat", 0.0, 24.0) ?: return null
                val lengthBeats = raw.number("length_beats", 0.125, 24.0) ?: return null
                val velocity = raw.number("velocity", 0.05, 1.0) ?: return null
                if ((startBeat + lengthBeats) * (60_000.0 / bpm) > MAX_CLIP_MS) return null
                notes += Note(pitch.toInt(), startBeat, lengthBeats, velocity)
            }
            return DjBridgeClip(bpm, startOffsetMs, gainDb, sound, notes)
        }

        fun schema(): JSONObject {
            fun range(type: String, minimum: Number, maximum: Number, description: String) = JSONObject()
                .put("type", type).put("minimum", minimum).put("maximum", maximum).put("description", description)
            val note = JSONObject().put("type", "object").put("additionalProperties", false)
                .put("required", JSONArray(noteKeys)).put("properties", JSONObject()
                    .put("pitch", range("integer", 40, 84, "MIDI 音高"))
                    .put("start_beat", range("number", 0, 24, "音符起拍，相对旋律片段起点"))
                    .put("length_beats", range("number", 0.125, 24, "音符总拍数，包含自然收尾"))
                    .put("velocity", range("number", 0.05, 1, "归一化力度")))
            return JSONObject().put("type", "object").put("additionalProperties", false)
                .put("description", "在出场旋律分轨的重叠区叠加原创旋律。所有音符必须落在实际可用的重叠区，旋律片段最多 8 秒。")
                .put("required", JSONArray(clipKeys)).put("properties", JSONObject()
                    .put("bpm", range("number", 55, 180, "旋律拍速"))
                    .put("start_offset_ms", range("number", 0, MAX_START_OFFSET_MS, "相对出场重叠起点的毫秒偏移"))
                    .put("gain_db", range("number", -30, -12, "过渡旋律的峰值增益上限，单位 dB"))
                    .put("sound", JSONObject().put("type", "string").put("enum", JSONArray(Sound.entries.map { it.key })))
                    .put("notes", JSONObject().put("type", "array").put("minItems", 1)
                        .put("maxItems", MAX_NOTES).put("items", note)))
        }

        private fun JSONObject.number(key: String, minimum: Double, maximum: Double): Double? =
            (opt(key) as? Number)?.toDouble()?.takeIf { it.isFinite() && it in minimum..maximum }
    }
}
