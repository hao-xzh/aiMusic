package app.pipo.nativeapp.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import org.json.JSONObject

data class PipoAccount(
    val userId: Long,
    val nickname: String,
    val avatarUrl: String? = null,
    val hasMusicSubscription: Boolean? = null,
)

data class FavoriteSongsState(
    val userId: Long? = null,
    val songIds: Set<Long>? = null,
    val changedSongs: Map<Long, Boolean> = emptyMap(),
    val isRefreshing: Boolean = false,
    val errorMessage: String? = null,
    val pendingSongs: Map<Long, Boolean> = emptyMap(),
) {
    fun isLiked(songId: Long): Boolean? = pendingSongs[songId] ?: changedSongs[songId] ?: songIds?.contains(songId)
    fun isPending(songId: Long): Boolean = pendingSongs.containsKey(songId)
}

data class PipoPlaylist(
    val id: Long,
    val name: String,
    val trackCount: Int,
    val coverUrl: String? = null,
    val userId: Long? = null,
    val updateTime: Long? = null,
    val specialType: Int = 0,
)

data class QrLoginStart(
    val key: String,
    val qrContent: String,
)

data class QrLoginStatus(
    val code: Int,
    val message: String? = null,
    val nickname: String? = null,
)

data class CaptchaSentStatus(
    val code: Int,
    val message: String? = null,
)

data class PhoneLoginStatus(
    val code: Int,
    val message: String? = null,
    val nickname: String? = null,
)

data class NativeSongUrl(
    val id: Long,
    val url: String?,
    val bitrate: Int,
    val sizeBytes: Long,
    val isTrial: Boolean = false,
    /** 服务端实际给出的档位；请求超出权限或歌曲没有该版本时会自动降档，空表示旧桥接未返回。 */
    val level: String? = null,
    /** 容器类型，例如 mp3 / flac / mp4（杜比全景声 E-AC-3 JOC）。 */
    val fileType: String? = null,
    val encodeType: String? = null,
)

data class AudioCacheStats(
    val totalBytes: Long,
    val count: Int,
    val maxBytes: Long,
    /** 容量上限为“自动”档：maxBytes 是按剩余空间算出的当前值。 */
    val auto: Boolean = false,
) {
    val totalMb: Long get() = totalBytes / 1024L / 1024L
    val maxMb: Long get() = maxBytes / 1024L / 1024L

    companion object {
        /** [PipoRepository.setCacheMaxMb] 传这个值 = 自动档。 */
        const val AUTO_MAX_MB = 0L
    }
}

data class AiProviderView(
    val id: String,
    val label: String,
    val hasKey: Boolean,
    val keyPreview: String?,
    val model: String,
    val baseUrl: String,
    val reasoningEffort: String? = null,
    val reasoningOptions: List<String> = emptyList(),
    val reasoningSource: String? = null,
    val reasoningFetchedAtMs: Long? = null,
)

data class AiConfigView(
    val activeProvider: String,
    val providers: List<AiProviderView>,
    /** Actual native chat route; absent when using a bridge without capability metadata. */
    val activeChatProtocol: String? = null,
)

class AiLiveCredentials(val apiKey: String)

data class ModelOption(
    val id: String,
    val label: String,
)

/** Rust 解码出的一段音频窗口：[path] 是 f32 LE 交错立体声裸文件，[startMs] 是第 0 帧的源时间。 */
data class AudioWindow(
    val path: String,
    val sampleRate: Int,
    val frames: Int,
    val startMs: Long,
)

/** 从服务商拉到的最新模型列表（OpenAI 兼容 GET /models）；[baseUrl] 用来判断缓存是否还对应当前接口地址。 */
data class AiModelCatalog(
    val models: List<ModelOption>,
    val fetchedAtMs: Long,
    val baseUrl: String,
    val capabilityRefreshIncomplete: Boolean = false,
)

data class AudioFeatures(
    val trackId: Long,
    val durationS: Double,
    val bpm: Double?,
    val bpmConfidence: Double,
    val firstBeatS: Double? = null,
    val rmsDb: Double,
    val peakDb: Double,
    val dynamicRangeDb: Double,
    val introEnergy: Double,
    val outroEnergy: Double,
    val introLowEnergy: Double = 0.0,
    val outroLowEnergy: Double = 0.0,
    val introVocalDensity: Double = 0.0,
    val outroVocalDensity: Double = 0.0,
    val drumEntryS: Double? = null,
    val vocalEntryS: Double? = null,
    val outroStartS: Double? = null,
    val spectralCentroidHz: Double,
    val tonalKey: Int? = null,
    val tonalConfidence: Double = 0.0,
    val headSilenceS: Double,
    val tailSilenceS: Double,
)

enum class PipoLyricTiming {
    Line,
    Word,
}

enum class PipoLyricRole {
    Primary,
    Companion,
    Translation,
    Romaji,
}

/**
 * 行级横向对齐 —— 用于对唱：AMLL ttm:agent、YRC 同时行、QQ / 酷狗 / LRC 的「男：女：」等
 * 演唱者标签（[LyricSingerLabels]）决定侧别，换人时整行靠右（End），呈现 Apple Music 的对唱排版。
 * 默认 Start，没有演唱者信息的歌词按原来左对齐展示。
 */
enum class PipoLyricAlignment {
    Start,
    End,
}

data class PipoLyricLine(
    val startMs: Long,
    val durationMs: Long,
    val text: String,
    val chars: List<PipoLyricChar> = emptyList(),
    val timing: PipoLyricTiming = if (chars.isEmpty()) PipoLyricTiming.Line else PipoLyricTiming.Word,
    val companionLines: List<PipoLyricLine> = emptyList(),
    val role: PipoLyricRole = PipoLyricRole.Primary,
    val alignment: PipoLyricAlignment = PipoLyricAlignment.Start,
    // 区分来源明确指定的左侧与缺省左侧，避免补全对唱时覆盖原有声部。
    val hasExplicitSinger: Boolean = false,
)

data class PipoLyricChar(
    val startMs: Long,
    val durationMs: Long,
    val text: String,
    val timingParts: List<PipoLyricTimingPart> = emptyList(),
)

data class PipoLyricTimingPart(
    val startMs: Long,
    val durationMs: Long,
    val text: String,
)

data class DistillState(
    val sourceCount: Int,
    val candidateCount: Int,
    val smoothness: Float,
    val aiJudgedCount: Int,
)

data class NativeSettings(
    val hideAiPetOrb: Boolean = true,
    val lyricTranslation: Boolean = false,
    val aiNarration: Boolean = false,
    val playbackMode: String = "PlaylistLoop",
    val personaId: String = PetPersona.DEFAULT.id,
    val preferredSearchProviderId: String = MusicProviders.NETEASE,
    val allowConcurrentPlayback: Boolean = false,
    /** 有杜比全景声版本的歌曲优先播放杜比版（需要账号权限和设备杜比解码器）。 */
    val dolbyAtmos: Boolean = false,
    /** 普通播放默认自然换曲；打开后在原始音源之间淡变。 */
    val smartSeamlessPlayback: Boolean = app.pipo.nativeapp.BuildConfig.THREE_CHANNELS,
    val searchProviderIds: Set<String> = MusicProviders.nativeSearch,
)

interface PipoRepository {
    val account: StateFlow<PipoAccount?>
    val playlists: Flow<List<PipoPlaylist>>
    /**
     * "我的网盘"曲目 Flow。冷启动时从磁盘 cache 同步恢复；[cloudDiskTracks] 加载完会 emit
     * 新值。让 UI 把 cover / count 派生过来，跨 DistillLibrary 重挂载不丢，对齐正常
     * 歌单的体验（其 cover 也是从 [playlists] Flow 拿到）。
     */
    val cloudTracks: Flow<List<NativeTrack>>
    val distillState: Flow<DistillState>
    val settings: StateFlow<NativeSettings>
    val audioCacheStats: Flow<AudioCacheStats>
    val aiConfig: Flow<AiConfigView>

    suspend fun refreshAccount()
    suspend fun refreshAccountForBrowse() = refreshAccount()
    suspend fun logout()
    suspend fun startQrLogin(): QrLoginStart
    suspend fun checkQrLogin(key: String): QrLoginStatus
    suspend fun sendPhoneCaptcha(phone: String, countryCode: Int = 86): CaptchaSentStatus
    suspend fun verifyPhoneCaptcha(phone: String, captcha: String, countryCode: Int = 86): CaptchaSentStatus
    suspend fun loginWithPhone(phone: String, captcha: String, countryCode: Int = 86): PhoneLoginStatus
    suspend fun refreshPlaylists()
    /** Confirmed account-library mutations invalidate mounted views and aggregate snapshots. */
    val libraryRevision: Flow<Long> get() = flowOf(0L)
    /** Account-scoped heart state, independent of the full playlist LRU cache. */
    val favoriteSongs: StateFlow<FavoriteSongsState>
    /** App entry or an explicit retry; opening a song menu must only observe [favoriteSongs]. */
    fun requestFavoriteSongsRefresh() = Unit
    /** Browsing must distinguish an empty library from a failed refresh. */
    suspend fun refreshPlaylistsForBrowse() = refreshPlaylists()
    suspend fun tracksForPlaylist(playlistId: Long, forceRefresh: Boolean = false): List<NativeTrack>
    suspend fun playlistContainsTrack(playlistId: Long, trackId: Long): Boolean =
        tracksForPlaylist(playlistId, forceRefresh = true).any { it.neteaseId == trackId }
    /**
     * 加载"我的网盘"全部上传歌曲。和 [tracksForPlaylist] 行为对齐：
     * 第一次命中网，后续走内存 / 磁盘缓存；forceRefresh=true 触发重抓。
     * 加载完会 emit 到 [cloudTracks] Flow 让 cover-flow tile 跨 UI 重挂载持久。
     */
    suspend fun cloudDiskTracks(forceRefresh: Boolean = false): List<NativeTrack>
    suspend fun cloudDiskTracksForBrowse(forceRefresh: Boolean = false): List<NativeTrack> = cloudDiskTracks(forceRefresh)
    /**
     * 同步读已加载到内存的歌单 / 网盘曲目（命中时返回，否则 null），用于 DistillLibrary
     * 重新挂载时把 tracks 初始值从 cache 直接灌进去，避免 `loading=true && tracks.isEmpty()`
     * 触发"加载中…"那一帧 strobe。对齐"正常歌单也不要闪"。
     */
    fun cachedTracksFor(playlistId: Long): List<NativeTrack>?
    suspend fun searchTracks(query: String, limit: Int = 30): List<NativeTrack>
    suspend fun searchTracksPage(query: String, limit: Int, offset: Int): List<NativeTrack> =
        if (offset == 0) searchTracks(query, limit) else emptyList()
    suspend fun dailyRecommendedTracks(): List<NativeTrack> = emptyList()
    suspend fun personalFmTracks(): List<NativeTrack> = emptyList()
    suspend fun similarTracks(trackId: Long): List<NativeTrack> = emptyList()
    suspend fun songUrls(ids: List<Long>, level: String = "lossless"): List<NativeSongUrl>
    suspend fun lyricsForTrack(trackId: String): List<PipoLyricLine>
    /** Recording metadata is required when matching lyrics across music catalogs. */
    suspend fun lyricsForTrack(track: NativeTrack): List<PipoLyricLine> = lyricsForTrack(track.id)
    /** 可先交付已核对曲目的本地歌词，最终返回多来源比对、补译后的文档。 */
    suspend fun lyricsForPlayback(
        track: NativeTrack,
        onPreview: (List<PipoLyricLine>) -> Unit,
    ): List<PipoLyricLine> = lyricsForTrack(track)
    /** 结构分析（人声起音）晚于歌词就绪时，在已拉到的各平台候选里重选对得最准的一份；选择没变返回 null。 */
    suspend fun refineLyricsAlignment(trackId: String): List<PipoLyricLine>? = null
    /** 收藏 / 取消收藏单曲（写到网易云"我喜欢的音乐"红心歌单） */
    suspend fun likeSong(id: Long, like: Boolean)
    /** 创建普通网易云歌单，返回服务端生成的歌单 id。 */
    suspend fun createPlaylist(name: String): Long
    /** 歌单加 / 删歌；op = "add" | "del" */
    suspend fun playlistModifyTracks(playlistId: Long, op: String, trackIds: List<Long>)
    suspend fun updateSettings(settings: NativeSettings)
    suspend fun refreshAudioCacheStats()
    /** [mb] = [AudioCacheStats.AUTO_MAX_MB] 时为自动档（按剩余空间）。 */
    suspend fun setCacheMaxMb(mb: Long)
    suspend fun clearAudioCache()

    /**
     * 分析用音频取自 Media3 播放缓存（[cacheKey] 须与播放用的 key 一致，null = 按 url）：
     * 已缓存的分片本地读，缺口从 [url] 下载到用完即删的临时文件，不写播放缓存。
     */
    suspend fun audioFeatures(trackId: Long, url: String, cacheKey: String? = null): AudioFeatures

    /** 智能切歌结构分析，音频来源同 [audioFeatures]；不支持的仓库返回 null。 */
    suspend fun audioStructure(trackId: Long, url: String, cacheKey: String? = null): TrackStructure? = null

    /** 只读已算好的结构分析（Rust 磁盘缓存），不下载不分析；没算过返回 null。 */
    suspend fun audioStructureCached(trackId: Long): TrackStructure? = null

    /** 智能切歌渲染桥接片段；不支持的仓库返回 null。 */
    suspend fun audioRenderTransition(pairKey: Long, args: JSONObject): RenderedTransition? = null

    /** 单播放器拼接渲染（重叠段 + 下一首余段写成一个本地 WAV）；不支持的仓库返回 null。 */
    /** 解码一段窗口成 f32 LE 交错立体声裸文件（人声分离用），返回采样率/帧数；失败抛异常。 */
    suspend fun audioDecodeWindow(
        trackId: Long, url: String, cacheKey: String?, startMs: Long, endMs: Long, outputPath: String,
        targetSampleRate: Int? = null,
    ): AudioWindow
    suspend fun audioRenderSplice(pairKey: Long, args: JSONObject): SplicedTransition? = null
    /** 对已经分离的本地旋律声部做等长处理，未支持的仓库返回 null。 */
    suspend fun audioEditStem(args: JSONObject): JSONObject? = null
    suspend fun refreshAiConfig()
    /** Request preparation must use a loaded provider, never the initial empty UI state. */
    suspend fun loadAiConfigForRequest(): AiConfigView {
        refreshAiConfig()
        return aiConfig.first()
    }
    suspend fun aiLiveCredentials(): AiLiveCredentials =
        throw IllegalStateException("当前服务商不支持实时通话")
    suspend fun setAiProvider(providerId: String)
    suspend fun aiListModels(providerId: String): List<ModelOption>
    /** 向服务商请求最新模型列表；没填 Key、网络失败或接口不兼容时抛异常，由调用方退回 [aiListModels] 的内置列表。 */
    suspend fun aiFetchModels(providerId: String): AiModelCatalog
    suspend fun aiSetBaseUrl(providerId: String, baseUrl: String)
    suspend fun aiSetApiKey(providerId: String, key: String)
    suspend fun aiClearApiKey(providerId: String)
    suspend fun aiSetModel(providerId: String, model: String)
    suspend fun aiSetReasoningEffort(providerId: String, effort: String)
    suspend fun aiPing(): String
    suspend fun aiChat(system: String? = null, user: String, temperature: Float? = null, maxTokens: Int? = null): String
    /**
     * 原生 tool-calling 版 chat。Kotlin 侧驱动多轮工具循环，本方法只发一轮。
     * [messagesJson] / [toolsJson] 是 OpenAI 兼容格式的 JSON 数组文本（schema 归调用方所有）。
     * 返回 assistant message 的原始 JSON 文本（含 content + tool_calls，可能 content 为 null）。
     */
    suspend fun aiChatTools(messagesJson: String, toolsJson: String, temperature: Float? = null, maxTokens: Int? = null): String
    /** 桥接线程回调 JSON 事件：kind=text 的累计正文，或 kind=web_search 的真实原生工具状态。返回完整助手消息。 */
    suspend fun aiChatToolsStreaming(
        messagesJson: String,
        toolsJson: String,
        temperature: Float?,
        maxTokens: Int?,
        onText: (String) -> Unit,
    ): String = aiChatTools(messagesJson, toolsJson, temperature, maxTokens)
    /**
     * 拿一组字符串的 embedding 向量。
     * provider 必须支持 embedding（当前 OpenAI text-embedding-3-small 走这条路），
     * 不支持时抛错；调用方应该预先 try/fallback 到 lexical。
     */
    suspend fun aiEmbed(inputs: List<String>): List<FloatArray>
}
