package app.pipo.nativeapp.data.agent.execute

import app.pipo.nativeapp.data.ContinuousQueueSource
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.agent.domain.ActionExecutionResult
import app.pipo.nativeapp.data.agent.domain.MusicGoal
import app.pipo.nativeapp.data.agent.domain.PlayMode
import app.pipo.nativeapp.data.agent.domain.TrackRequirement

/**
 * 收藏去向。[byLanguage]=true 时按语种分流（国语进国语歌单，其它进「我喜欢」，见 [FavoriteLanguageRouter]）；
 * 用户点名我喜欢/红心时为 false。[languageHint] 是 AI 按这首歌本身判断的语种。
 */
data class FavoriteRouting(
    val byLanguage: Boolean = false,
    val languageHint: String? = null,
)

interface AgentActionExecutor {
    /** A new trusted instruction authorizes work after this specific manual-selection boundary. */
    fun acceptUserInput(selectionRevision: Long) {}

    suspend fun playbackTool(
        actionId: String,
        operation: String,
        arguments: org.json.JSONObject,
        tracks: List<NativeTrack> = emptyList(),
        continuous: ContinuousQueueSource? = null,
    ): org.json.JSONObject

    suspend fun playQueue(
        actionId: String,
        mode: PlayMode,
        tracks: List<NativeTrack>,
        continuous: ContinuousQueueSource?,
        primaryGoal: MusicGoal,
        target: TrackRequirement?,
        similar: Boolean,
        preserveCurrent: Boolean = false,
    ): ActionExecutionResult

    /** 插到当前歌后面；tracks 支持整批（“这首听完放 X 的歌/下一首开始听 Y”），保持批内顺序。 */
    suspend fun insertNext(
        actionId: String,
        tracks: List<NativeTrack>,
        jumpToInserted: Boolean,
    ): ActionExecutionResult

    suspend fun skip(actionId: String): ActionExecutionResult

    suspend fun likeCurrent(
        actionId: String,
        like: Boolean,
        routing: FavoriteRouting = FavoriteRouting(),
    ): ActionExecutionResult

    suspend fun likeTrack(
        actionId: String,
        like: Boolean,
        target: TrackRequirement,
        routing: FavoriteRouting = FavoriteRouting(),
    ): ActionExecutionResult

    /** Uses the already resolved song and the original account; never resolves the current song again. */
    suspend fun retryFavorite(
        actionId: String, track: NativeTrack, like: Boolean, accountKey: String,
    ): ActionExecutionResult = ActionExecutionResult(
        actionId, "like", false, "当前执行器不支持重试收藏。", acceptedByPlayer = false,
    )

    /** [platform] is a provider id when the user named one (e.g. QQ 音乐); null searches every provider. */
    suspend fun modifyPlaylist(
        actionId: String,
        add: Boolean,
        playlistName: String,
        platform: String? = null,
        /** Remove other versions of the same song from that playlist before adding the current one. */
        replaceOtherVersions: Boolean = false,
    ): ActionExecutionResult

    suspend fun createPlaylist(
        actionId: String,
        playlistName: String,
        tracks: List<TrackRequirement>,
        platform: String? = null,
    ): ActionExecutionResult
}
