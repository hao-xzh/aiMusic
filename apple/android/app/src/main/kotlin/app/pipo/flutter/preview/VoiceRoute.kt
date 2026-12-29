package app.pipo.flutter.preview

import android.annotation.TargetApi
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/** The recorder owns communication mode and Bluetooth SCO. Only override built-in outputs. */
@Suppress("DEPRECATION")
internal class VoiceRoute(
    private val audio: AudioManager,
    private val changed: (Boolean?) -> Unit,
) : AudioDeviceCallback() {
    private val main = Handler(Looper.getMainLooper())
    private var active = false
    private var removeListener: (() -> Unit)? = null
    private var selected = false
    private var previousSpeaker = false

    fun start(): Boolean? {
        audio.registerAudioDeviceCallback(this, main)
        active = true
        if (Build.VERSION.SDK_INT >= 31) removeListener = observeCommunicationDevice()
        return current()
    }

    @TargetApi(31)
    private fun observeCommunicationDevice(): () -> Unit {
        val listener = AudioManager.OnCommunicationDeviceChangedListener { refresh() }
        audio.addOnCommunicationDeviceChangedListener({ main.post(it) }, listener)
        return { audio.removeOnCommunicationDeviceChangedListener(listener) }
    }

    override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
        refresh(addedDevices.any { it.isHeadset() })
    }
    override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) = refresh()

    private fun refresh(headsetAdded: Boolean = false) {
        if (!active) return
        val speaker = try {
            if (headsetAdded) clearSelection()
            current()
        } catch (_: RuntimeException) {
            null
        }
        changed(speaker)
    }

    private fun outputs(): List<AudioDeviceInfo> =
        if (Build.VERSION.SDK_INT >= 31) audio.availableCommunicationDevices
        else audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).asList()

    private fun current(devices: List<AudioDeviceInfo> = outputs()): Boolean? {
        // A paired headset may be available while audio is still on the
        // receiver. Prefer the actual communication route when Android has one.
        if (devices.none { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE } ||
            devices.none { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }) {
            return null
        }
        if (Build.VERSION.SDK_INT < 31) {
            return if (devices.any { it.isHeadset() }) null else audio.isSpeakerphoneOn
        }
        return when (audio.communicationDevice?.type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> true
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> false
            else -> null
        }
    }

    private fun AudioDeviceInfo.isHeadset() = when (type) {
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_HEARING_AID, AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> true
        else -> false
    }

    fun select(speaker: Boolean): Boolean? {
        val devices = outputs()
        val wasSpeaker = current(devices) ?: return null
        if (wasSpeaker == speaker) return wasSpeaker
        if (Build.VERSION.SDK_INT >= 31) {
            val type = if (speaker) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            } else {
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            }
            check(audio.setCommunicationDevice(devices.first { it.type == type }))
        } else {
            if (!selected) previousSpeaker = wasSpeaker
            audio.isSpeakerphoneOn = speaker
        }
        selected = true
        // Android may confirm a route asynchronously via the listener.
        return current()
    }

    private fun clearSelection() {
        if (!selected) return
        selected = false
        if (Build.VERSION.SDK_INT >= 31) {
            audio.clearCommunicationDevice()
        } else {
            audio.isSpeakerphoneOn = previousSpeaker
        }
    }

    fun close() {
        if (!active) return
        active = false
        val remove = removeListener
        removeListener = null
        try {
            audio.unregisterAudioDeviceCallback(this)
        } finally {
            try {
                remove?.invoke()
            } finally {
                clearSelection()
            }
        }
    }
}
