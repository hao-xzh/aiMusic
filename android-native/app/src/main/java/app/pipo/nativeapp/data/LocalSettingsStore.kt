package app.pipo.nativeapp.data

import android.content.Context
import app.pipo.nativeapp.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

suspend fun PipoRepository.updateSettings(transform: (NativeSettings) -> NativeSettings) {
    if (this is RustBridgeRepository) {
        updateSettings(transform)
    } else {
        withContext(Dispatchers.IO) { updateSettings(transform(settings.value)) }
    }
}

class LocalSettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("pipo-native-settings", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(read())

    val settings: StateFlow<NativeSettings> = state.asStateFlow()

    @android.annotation.SuppressLint("ApplySharedPref")
    fun update(transform: (NativeSettings) -> NativeSettings) {
        val requested = transform(state.value)
        require(requested.searchProviderIds.isNotEmpty() && MusicProviders.searchOptions.containsAll(requested.searchProviderIds))
        val next = if (BuildConfig.THREE_CHANNELS && requested.preferredSearchProviderId !in requested.searchProviderIds) {
            requested.copy(preferredSearchProviderId = MusicProviders.searchOptions.first { it in requested.searchProviderIds })
        } else requested
        if (next == state.value) return
        // 调用方在后台串行提交，写盘成功后才发布设置。
        val persisted = prefs.edit()
            .putBoolean(KEY_HIDE_AI_PET_ORB, next.hideAiPetOrb)
            .putBoolean(KEY_LYRIC_TRANSLATION, next.lyricTranslation)
            .putBoolean(KEY_AI_NARRATION, next.aiNarration)
            .putString(KEY_PLAYBACK_MODE, next.playbackMode)
            .putString(KEY_PERSONA_ID, next.personaId)
            .putString(KEY_SEARCH_PROVIDER, next.preferredSearchProviderId)
            .apply { if (BuildConfig.THREE_CHANNELS) putStringSet(KEY_CHANNELS, next.searchProviderIds.toSet()) }
            .putBoolean(KEY_ALLOW_CONCURRENT_PLAYBACK, next.allowConcurrentPlayback)
            .putBoolean(KEY_DOLBY_ATMOS, next.dolbyAtmos)
            .putBoolean(KEY_SMART_SEAMLESS_PLAYBACK, next.smartSeamlessPlayback)
            .commit()
        userCheck(persisted) { "保存设置失败，请重试" }
        state.value = next
    }

    private fun read(): NativeSettings {
        val enabled = if (BuildConfig.THREE_CHANNELS) {
            prefs.getStringSet(KEY_CHANNELS, null)?.intersect(MusicProviders.searchOptions)
                ?.takeIf { it.isNotEmpty() } ?: MusicProviders.nativeSearch
        } else MusicProviders.nativeSearch
        return NativeSettings(
            searchProviderIds = enabled,
            hideAiPetOrb = prefs.getBoolean(KEY_HIDE_AI_PET_ORB, true),
            lyricTranslation = prefs.getBoolean(KEY_LYRIC_TRANSLATION, false),
            aiNarration = prefs.getBoolean(KEY_AI_NARRATION, false),
            playbackMode = prefs.getString(KEY_PLAYBACK_MODE, "PlaylistLoop").orEmpty()
                .ifBlank { "PlaylistLoop" },
            personaId = prefs.getString(KEY_PERSONA_ID, PetPersona.DEFAULT.id).orEmpty()
                .ifBlank { PetPersona.DEFAULT.id },
            preferredSearchProviderId = prefs.getString(KEY_SEARCH_PROVIDER, MusicProviders.NETEASE)
                ?.takeIf { it in enabled } ?: MusicProviders.searchOptions.first { it in enabled },
            allowConcurrentPlayback = prefs.getBoolean(KEY_ALLOW_CONCURRENT_PLAYBACK, false),
            dolbyAtmos = prefs.getBoolean(KEY_DOLBY_ATMOS, false),
            smartSeamlessPlayback = prefs.getBoolean(KEY_SMART_SEAMLESS_PLAYBACK, BuildConfig.THREE_CHANNELS),
        )
    }

    companion object {
        internal fun legacyUserFacts(context: Context): String? =
            context.getSharedPreferences("pipo-native-settings", Context.MODE_PRIVATE).getString("user-facts", null)

        private const val KEY_HIDE_AI_PET_ORB = "hide-ai-pet-orb"
        private const val KEY_LYRIC_TRANSLATION = "lyric-translation"
        private const val KEY_AI_NARRATION = "ai-narration"
        private const val KEY_PLAYBACK_MODE = "playback-mode"
        private const val KEY_PERSONA_ID = "persona-id"
        private const val KEY_SEARCH_PROVIDER = "preferred-search-provider"
        private const val KEY_CHANNELS = "search-providers"
        private const val KEY_ALLOW_CONCURRENT_PLAYBACK = "allow-concurrent-playback"
        private const val KEY_DOLBY_ATMOS = "dolby-atmos"
        private const val KEY_SMART_SEAMLESS_PLAYBACK = "smart-seamless-playback"
    }
}
