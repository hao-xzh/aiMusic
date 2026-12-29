package app.pipo.flutter.preview

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Streams only the assistant's mono PCM. Music remains on the Flutter player. */
internal class VoiceOutput(messenger: BinaryMessenger) {
    private val channel = MethodChannel(messenger, "pipo/voice")
    private val worker = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger()
    private var track: AudioTrack? = null

    init {
        channel.setMethodCallHandler { call, result ->
            when (call.method) {
                "stop" -> {
                    generation.incrementAndGet()
                    worker.execute {
                        release()
                        result.success(null)
                    }
                }
                "write" -> {
                    val bytes = call.argument<ByteArray>("pcm")
                    val rate = call.argument<Int>("sampleRate") ?: 0
                    if (bytes == null || bytes.isEmpty() || bytes.size % 2 != 0 || rate !in 8000..96000) {
                        result.error("invalid_audio", null, null)
                    } else {
                        val session = generation.get()
                        worker.execute {
                            try {
                                write(bytes, rate, session)
                                result.success(null)
                            } catch (_: RuntimeException) {
                                release()
                                result.error("audio", null, null)
                            }
                        }
                    }
                }
                else -> result.notImplemented()
            }
        }
    }

    private fun write(bytes: ByteArray, rate: Int, session: Int) {
        if (generation.get() != session) return
        if (track?.sampleRate != rate) {
            release()
            val channelMask = AudioFormat.CHANNEL_OUT_MONO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minBytes = AudioTrack.getMinBufferSize(rate, channelMask, encoding)
            require(minBytes > 0)
            track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder()
                    .setSampleRate(rate).setChannelMask(channelMask).setEncoding(encoding).build())
                .setBufferSizeInBytes(maxOf(minBytes, rate / 5))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track!!.play()
        }
        val output = checkNotNull(track)
        var offset = 0
        while (offset < bytes.size && session == generation.get()) {
            // Bound the duration of a blocking write so stop can discard queued audio.
            val count = output.write(bytes, offset, minOf(2048, bytes.size - offset), AudioTrack.WRITE_BLOCKING)
            check(count > 0)
            offset += count
        }
    }

    private fun release() {
        val output = track ?: return
        track = null
        try {
            if (output.playState == AudioTrack.PLAYSTATE_PLAYING) output.pause()
            output.flush()
        } finally {
            output.release()
        }
    }

    fun close() {
        channel.setMethodCallHandler(null)
        generation.incrementAndGet()
        worker.execute { release() }
        worker.shutdown()
    }
}
