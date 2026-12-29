package app.pipo.nativeapp.data.voice

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Ephemeral credentials are read from the existing OpenAI provider for each call. */
internal class LiveVoiceConfig(val apiKey: String, val voice: String = "marin") {
    val endpoint: String get() = "wss://api.openai.com/v1/live/sessions"

    fun validated(): LiveVoiceConfig {
        require(apiKey.isNotBlank()) { "请先在设置中填写 OpenAI API Key" }
        require(apiKey.all { it.code in 33..126 }) { "OpenAI API Key 格式不正确" }
        require(voice in LiveVoicePreferencesStore.voices) { "请选择支持的通话音色" }
        return this
    }
}

internal data class LiveVoicePreferences(val enabled: Boolean = true, val voice: String = "marin")

/** Stores non-secret voice preferences. The OpenAI key keeps its existing single owner. */
internal object LiveVoicePreferencesStore {
    // Official Live audio.output.voice values. Voice is fixed for the lifetime of a call.
    val voices = listOf("marin", "cedar", "alloy", "ash", "ballad", "beacon", "bossa", "brise",
        "calandria", "cinder", "compas", "coral", "delta", "destello", "echo", "flitz", "gleam",
        "halo", "harema", "hornero", "juni", "luciernaga", "meridian", "nira", "noeul", "nuri",
        "pearl", "quartz", "ripple", "sage", "shida", "shimmer", "sillage", "stone", "tempo",
        "verse", "vesper", "willow")
    private var storage: SharedPreferences? = null
    private val mutableState = MutableStateFlow(LiveVoicePreferences())
    val state = mutableState.asStateFlow()

    @Synchronized
    fun initialize(context: Context) {
        if (storage != null) return
        val prefs = context.applicationContext.getSharedPreferences("live-voice-preferences", Context.MODE_PRIVATE)
        storage = prefs
        mutableState.value = LiveVoicePreferences(prefs.getBoolean("enabled", true),
            prefs.getString("voice", "marin")?.takeIf { it in voices } ?: "marin")
    }

    @Synchronized
    fun update(value: LiveVoicePreferences) {
        require(value.voice in voices)
        checkNotNull(storage).edit().putBoolean("enabled", value.enabled).putString("voice", value.voice).apply()
        mutableState.value = value
    }
}
