package app.pipo.nativeapp.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.ForwardingAudioOutput
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import app.pipo.nativeapp.DiagnosticsLogStore
import java.nio.ByteBuffer

@UnstableApi
internal class OriginalAudioOutputProvider private constructor(
    private val outputProvider: AudioOutputProvider,
) : ForwardingAudioOutputProvider(outputProvider) {
    constructor(context: Context, isOriginalMode: () -> Boolean) :
        this(createOutputProvider(context, isOriginalMode))

    fun onPlaybackModeChanged() {
        if (Build.VERSION.SDK_INT >= 34) {
            (outputProvider as? UsbMixerOutputProvider)?.onPlaybackModeChanged()
        }
    }
}

@UnstableApi
private fun createOutputProvider(
    context: Context,
    isOriginalMode: () -> Boolean,
): AudioOutputProvider {
    val delegate = AudioTrackAudioOutputProvider.Builder(context).build()
    if (Build.VERSION.SDK_INT < 34) return delegate
    val audioManager = context.getSystemService(AudioManager::class.java) ?: return delegate
    return UsbMixerOutputProvider(delegate, audioManager, isOriginalMode)
}

@RequiresApi(34)
@UnstableApi
private class UsbMixerOutputProvider(
    private val delegate: AudioTrackAudioOutputProvider,
    private val audioManager: AudioManager,
    private val isOriginalMode: () -> Boolean,
) : ForwardingAudioOutputProvider(delegate) {
    private var explicitDevice: AudioDeviceInfo? = null
    @Volatile private var currentOutput: UsbMixerOutput? = null

    fun onPlaybackModeChanged() {
        currentOutput?.onPlaybackModeChanged()
    }

    override fun getOutputConfig(
        formatConfig: AudioOutputProvider.FormatConfig,
    ): AudioOutputProvider.OutputConfig {
        explicitDevice = formatConfig.preferredDevice
        return super.getOutputConfig(formatConfig)
    }

    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        val recreationDevice = currentOutput?.requestedRecreationDevice
        currentOutput?.detach()
        currentOutput = null
        val attributes = config.audioAttributes.getPlatformAudioAttributes()
        if (config.isOffload || config.isTunneling || config.virtualDeviceId != C.INDEX_UNSET ||
            attributes.usage != AudioAttributes.USAGE_MEDIA || !Util.isEncodingLinearPcm(config.encoding)
        ) {
            return delegate.getAudioOutput(config)
        }

        val mixer = UsbMixerPreference(audioManager, attributes)
        val originalMode = isOriginalMode()
        val routedDevice = if (originalMode) {
            val explicitDeviceId = explicitDevice?.id
            val expectedDevices = mixer.expectedDevices()
            val candidate = if (expectedDevices.isEmpty()) {
                recreationDevice?.takeIf { mixer.isConnected(it) == true }
            } else expectedDevices.singleOrNull()
            candidate?.takeIf { device ->
                device.isUsbOutput() && (explicitDeviceId == null || explicitDeviceId == device.id)
            }
        } else {
            null
        }

        var physicalConfig = config
        var result = "fallback_no_matching_profile"
        if (routedDevice != null) {
            val candidates = mixer.candidates(routedDevice, config)
            for (encoding in preferredEncodings(config.encoding)) {
                val candidate = candidates.firstOrNull { it.format.encoding == encoding } ?: continue
                val matchingOutput = config.withEncoding(encoding) ?: continue
                if (mixer.apply(routedDevice, candidate)) {
                    physicalConfig = matchingOutput
                    result = "preferred"
                    break
                }
                result = "fallback_request_rejected"
            }
        }

        val output = try {
            delegate.getAudioOutput(physicalConfig)
        } catch (failure: AudioOutputProvider.InitializationException) {
            if (!mixer.isApplied) throw failure
            mixer.clear()
            physicalConfig = config
            result = "fallback_audio_track_initialization"
            delegate.getAudioOutput(config)
        }

        val conversion = if (physicalConfig.encoding != config.encoding) {
            OriginalAudioOutputPcmConversion(config, physicalConfig.encoding)
        } else {
            null
        }
        return UsbMixerOutput(
            output,
            physicalConfig,
            config.encoding,
            mixer,
            routedDevice,
            result,
            originalMode,
            isOriginalMode,
            conversion,
        ).also { currentOutput = it }
    }

    override fun release() {
        currentOutput?.detach()
        currentOutput = null
        super.release()
    }
}

private fun preferredEncodings(encoding: Int): IntArray = when (encoding) {
    C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_16BIT ->
        intArrayOf(encoding, C.ENCODING_PCM_32BIT, C.ENCODING_PCM_24BIT)
    else -> intArrayOf(encoding)
}

@UnstableApi
private fun AudioOutputProvider.OutputConfig.withEncoding(encoding: Int): AudioOutputProvider.OutputConfig? {
    if (encoding == this.encoding) return this
    val channels = Integer.bitCount(channelMask)
    val oldFrameSize = Util.getPcmFrameSize(this.encoding, channels)
    val newFrameSize = Util.getPcmFrameSize(encoding, channels)
    val minimumBytes = platformAudioOrNull { AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding) }
        ?.takeIf { it > 0 } ?: return null
    val minimumFrames = (minimumBytes + newFrameSize - 1) / newFrameSize
    return buildUpon()
        .setEncoding(encoding)
        .setBufferSize(maxOf(bufferSize / oldFrameSize, minimumFrames) * newFrameSize)
        .build()
}

@RequiresApi(34)
@UnstableApi
private class UsbMixerOutput(
    output: AudioTrackAudioOutput,
    private val config: AudioOutputProvider.OutputConfig,
    private val inputEncoding: Int,
    private val mixer: UsbMixerPreference,
    private var lastDevice: AudioDeviceInfo?,
    private var result: String,
    private var originalMode: Boolean,
    private val isOriginalMode: () -> Boolean,
    private val conversion: OriginalAudioOutputPcmConversion?,
) : ForwardingAudioOutput(output) {
    private val track = output.audioTrack
    private val playbackHandler = Handler(checkNotNull(Looper.myLooper()))
    private var detached = false
    private var routeConfirmed = false
    private var routeNeedsRecreation = false
    var requestedRecreationDevice: AudioDeviceInfo? = null
        private set
    private val routingListener = AudioRouting.OnRoutingChangedListener { updateRoute() }

    init {
        lastDevice?.let { record(it, "route_expected", result) }
        track.addOnRoutingChangedListener(routingListener, playbackHandler)
    }

    fun onPlaybackModeChanged() {
        playbackHandler.post { updateRoute() }
    }

    override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
        if (originalMode != isOriginalMode()) updateRoute()
        val converter = conversion ?: return super.write(buffer, encodedAccessUnitCount, presentationTimeUs)
        val converted = converter.convert(buffer)
        val completed = super.write(converted, encodedAccessUnitCount, presentationTimeUs)
        converter.advanceInput(buffer)
        return completed
    }

    override fun flush() {
        conversion?.flush()
        super.flush()
    }

    override fun canReuseAudioOutput(
        currentConfig: AudioOutputProvider.OutputConfig,
        newFormat: AudioOutputProvider.FormatConfig,
        newConfig: AudioOutputProvider.OutputConfig,
    ): Boolean {
        val reusable = super.canReuseAudioOutput(currentConfig, newFormat, newConfig)
        if (originalMode != isOriginalMode()) updateRoute()
        val device = lastDevice ?: return reusable
        if (!routeNeedsRecreation || !originalMode) return reusable
        // Let Media3 drain and reopen at its natural configuration boundary.
        val explicitDeviceId = newFormat.preferredDevice?.id
        if (explicitDeviceId != null && explicitDeviceId != device.id) return reusable
        if (requestedRecreationDevice != null) return false
        val expectedDevices = mixer.expectedDevices()
        val deviceIsExpected = if (expectedDevices.isEmpty()) {
            mixer.isConnected(device) == true
        } else expectedDevices.singleOrNull()?.id == device.id
        if (!deviceIsExpected) return reusable
        requestedRecreationDevice = device
        return false
    }

    override fun release() {
        detach()
        super.release()
    }

    fun detach() {
        if (detached) return
        detached = true
        track.removeOnRoutingChangedListener(routingListener)
        clearPreference("output_released")
    }

    private fun updateRoute() {
        if (detached) return
        val mode = isOriginalMode()
        if (originalMode != mode) {
            originalMode = mode
            clearPreference("mode_changed")
            lastDevice = null
            routeConfirmed = false
            routeNeedsRecreation = false
            requestedRecreationDevice = null
        }
        if (!mode) return

        val devices = if (Build.VERSION.SDK_INT >= 36) track.routedDevices else listOfNotNull(track.routedDevice)
        // A stopped track may report no route while its USB device is still connected.
        if (devices.isEmpty() && lastDevice?.let(mixer::isConnected) != false) return
        val device = devices.singleOrNull()?.takeIf { it.isUsbOutput() }
        if (device?.id == lastDevice?.id) {
            if (device != null && !routeConfirmed) {
                routeConfirmed = true
                record(device, "audio_track_routed", result)
            }
            return
        }

        clearPreference("route_changed")
        lastDevice = device
        routeConfirmed = device != null
        routeNeedsRecreation = false
        requestedRecreationDevice = null
        if (device == null) return

        val candidates = mixer.candidates(device, config)
        val candidate = candidates.firstOrNull { it.format.encoding == config.encoding }
        if (candidate == null) {
            routeNeedsRecreation = preferredEncodings(inputEncoding).any { encoding ->
                candidates.any { it.format.encoding == encoding } && config.withEncoding(encoding) != null
            }
        }
        result = when {
            routeNeedsRecreation -> "fallback_reconfiguration_pending"
            candidate == null -> "fallback_no_matching_profile"
            mixer.apply(device, candidate) -> "preferred"
            else -> "fallback_request_rejected"
        }
        record(device, "audio_track_routed", result)
    }

    private fun clearPreference(stage: String) {
        val cleared = mixer.clear() ?: return
        lastDevice?.let { record(it, stage, if (cleared) "preference_cleared" else "preference_clear_unconfirmed") }
    }

    private fun record(device: AudioDeviceInfo, stage: String, result: String) {
        DiagnosticsLogStore.record(
            area = "playback_output",
            event = "android_usb_mixer_preference",
            fields = mapOf(
                "stage" to stage,
                "platform_mixer_result" to result,
                "usb_device_type" to device.type,
                "usb_port_id" to device.id,
                "input_pcm_encoding" to inputEncoding,
                "audio_track_pcm_encoding" to track.audioFormat,
                "audio_track_sample_rate_hz" to track.sampleRate,
                "audio_track_channel_mask" to track.channelConfiguration,
            ),
        )
    }
}

@RequiresApi(34)
@UnstableApi
private class UsbMixerPreference(
    private val audioManager: AudioManager,
    private val attributes: AudioAttributes,
) {
    private var activeDevice: AudioDeviceInfo? = null
    val isApplied: Boolean get() = activeDevice != null

    fun isConnected(device: AudioDeviceInfo): Boolean? = platformAudioOrNull {
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.id == device.id }
    }

    fun expectedDevices(): List<AudioDeviceInfo> =
        platformAudioOrNull { audioManager.getAudioDevicesForAttributes(attributes) }.orEmpty()

    fun candidates(device: AudioDeviceInfo, config: AudioOutputProvider.OutputConfig): List<AudioMixerAttributes> =
        platformAudioOrNull { audioManager.getSupportedMixerAttributes(device) }.orEmpty().filter { mixer ->
            mixer.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_DEFAULT &&
                mixer.format.sampleRate == config.sampleRate && mixer.format.channelMask == config.channelMask
        }

    fun apply(device: AudioDeviceInfo, mixer: AudioMixerAttributes): Boolean {
        if (platformAudioOrNull { audioManager.setPreferredMixerAttributes(attributes, device, mixer) } != true) {
            return false
        }
        activeDevice = device
        return true
    }

    fun clear(): Boolean? {
        val device = activeDevice ?: return null
        activeDevice = null
        return platformAudioOrNull { audioManager.clearPreferredMixerAttributes(attributes, device) } ?: false
    }
}

private fun AudioDeviceInfo.isUsbOutput(): Boolean =
    isSink && (type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_HEADSET ||
        type == AudioDeviceInfo.TYPE_USB_ACCESSORY)

private inline fun <T> platformAudioOrNull(call: () -> T): T? = try {
    call()
} catch (_: RuntimeException) {
    null
}
