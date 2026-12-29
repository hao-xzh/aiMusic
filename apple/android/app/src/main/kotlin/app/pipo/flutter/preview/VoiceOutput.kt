package app.pipo.flutter.preview

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Streams only the assistant's mono PCM. Music remains on the Flutter player. */
internal class VoiceOutput(messenger: BinaryMessenger, context: Context) {
    private val channel = MethodChannel(messenger, "pipo/voice")
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var route: VoiceRoute? = null
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger()
    private var track: AudioTrack? = null

    init {
        channel.setMethodCallHandler { call, result ->
            when (call.method) {
                "route", "speaker" -> {
                    try {
                        if (call.method == "route") {
                            route?.close()
                            val session = generation.get()
                            route = VoiceRoute(audio) {
                                if (generation.get() == session) channel.invokeMethod("route", it)
                            }
                            result.success(route?.start())
                        } else {
                            result.success(route?.select(call.argument<Boolean>("enabled") == true))
                        }
                    } catch (_: RuntimeException) {
                        result.error("route", null, null)
                    }
                }
                "stop" -> stop(result)
                "write" -> {
                    val bytes = call.argument<ByteArray>("pcm")
                    val rate = call.argument<Int>("sampleRate") ?: 0
                    if (bytes == null || bytes.isEmpty() || bytes.size % 2 != 0 || rate !in 8000..96000) {
                        result.error("invalid_audio", null, null)
                    } else {
                        val session = generation.get()
                        val usage = if (route != null) {
                            AudioAttributes.USAGE_VOICE_COMMUNICATION
                        } else {
                            AudioAttributes.USAGE_MEDIA
                        }
                        worker.execute {
                            try {
                                write(bytes, rate, session, usage)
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

    private fun write(bytes: ByteArray, rate: Int, session: Int, usage: Int) {
        if (generation.get() != session) return
        if (track?.sampleRate != rate) {
            release()
            val channelMask = AudioFormat.CHANNEL_OUT_MONO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minBytes = AudioTrack.getMinBufferSize(rate, channelMask, encoding)
            require(minBytes > 0)
            track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(usage)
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

    private fun release(): Boolean {
        val output = track ?: return true
        track = null
        return try {
            try {
                if (output.playState == AudioTrack.PLAYSTATE_PLAYING) output.pause()
                output.flush()
            } finally {
                output.release()
            }
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    // Silence the old output before restoring the system route. A disconnected
    // device must not prevent the Dart caller from reclaiming music focus.
    private fun stop(result: MethodChannel.Result?) {
        generation.incrementAndGet()
        val ending = route
        route = null
        worker.execute {
            val released = release()
            main.post {
                val restored = try {
                    ending?.close()
                    true
                } catch (_: RuntimeException) {
                    false
                }
                if (released && restored) result?.success(null)
                else result?.error("audio", null, null)
            }
        }
    }

    fun close() {
        channel.setMethodCallHandler(null)
        stop(null)
        worker.shutdown()
    }
}
