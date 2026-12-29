package app.pipo.nativeapp.data.agent.execute

import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.ContinuousQueueSource
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.PipoRepository
import app.pipo.nativeapp.data.userMessage
import app.pipo.nativeapp.data.library.UnifiedPlaylist
import app.pipo.nativeapp.data.agent.domain.ActionExecutionResult
import app.pipo.nativeapp.data.agent.domain.MusicGoal
import app.pipo.nativeapp.data.agent.domain.PlayMode
import app.pipo.nativeapp.data.agent.domain.TrackRequirement
import app.pipo.nativeapp.data.agent.resolve.TrackResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

class PlayerAgentExecutor(
    private val repository: PipoRepository,
    private val sourceUserText: String,
    /** Durable task id; makes playback request ids stable across Worker retries. */
    private val taskId: String = "",
    private var expectedSelectionRevision: Long? = null,
    playbackContext: android.content.Context,
) : AgentActionExecutor {
    private val playbackTools = MediaControllerPlaybackTools(playbackContext, repository, expectedSelectionRevision)
    private val playlistImportService = PlaylistImportService()
    private var committedCurrentTrack: NativeTrack? = null
    private var committedQueue: List<NativeTrack>? = null
    private var currentCursorUnconfirmed = false

    override fun acceptUserInput(selectionRevision: Long) {
        expectedSelectionRevision = selectionRevision
        playbackTools.acceptUserInput(selectionRevision)
    }

    override suspend fun playbackTool(
        actionId: String,
        operation: String,
        arguments: org.json.JSONObject,
        tracks: List<NativeTrack>,
        continuous: ContinuousQueueSource?,
    ): org.json.JSONObject = playbackTools.execute(actionId, operation, arguments, tracks, continuous).also(::rememberActualState)

    override suspend fun playQueue(
        actionId: String,
        mode: PlayMode,
        tracks: List<NativeTrack>,
        continuous: ContinuousQueueSource?,
        primaryGoal: MusicGoal,
        target: TrackRequirement?,
        similar: Boolean,
        preserveCurrent: Boolean,
    ): ActionExecutionResult {
        val receipt = playbackTools.replace(actionId, tracks, preserveCurrent, continuous, primaryGoal)
        rememberActualState(receipt)
        return MediaControllerPlaybackTools.legacyResult(actionId, "play_queue", receipt).copy(similar = similar)
    }

    override suspend fun insertNext(
        actionId: String,
        tracks: List<NativeTrack>,
        jumpToInserted: Boolean,
    ): ActionExecutionResult {
        val receipt = playbackTools.insertLegacy(actionId, tracks, jumpToInserted)
        rememberActualState(receipt)
        return MediaControllerPlaybackTools.legacyResult(actionId, "insert_next", receipt, inserted = true)
    }

    override suspend fun skip(actionId: String): ActionExecutionResult {
        val snapshot = playbackTool("", "state", org.json.JSONObject()).optJSONObject("state")
            ?: return ActionExecutionResult(actionId, "skip", false, "无法读取当前播放器状态", acceptedByPlayer = false)
        val receipt = playbackTool(actionId, "next", org.json.JSONObject().put("expected_revision", snapshot.getLong("revision")))
        return app.pipo.nativeapp.data.agent.execute.MediaControllerPlaybackTools.legacyResult(actionId, "skip", receipt)
    }

    private fun rememberActualState(receipt: org.json.JSONObject) {
        val state = receipt.optJSONObject("state") ?: return
        if (state.optString("platform") == app.pipo.nativeapp.data.MusicProviders.APPLE) return
        committedCurrentTrack = state.optJSONObject("current_track")?.let { app.pipo.nativeapp.data.NativeTrackJson.decode(it) }
        committedQueue = state.optJSONArray("queue")?.let { arr ->
            List(arr.length()) { app.pipo.nativeapp.data.NativeTrackJson.decode(arr.getJSONObject(it)) }.filterNotNull()
        }
        currentCursorUnconfirmed = false
    }

    override suspend fun likeCurrent(actionId: String, like: Boolean, routing: FavoriteRouting): ActionExecutionResult {
        val stableActionId = stableId("like_current", like.toString())
        val currentTrack = actionCurrentTrack()
        if (currentTrack?.musicSource?.providerId == MusicProviders.APPLE)
            return ActionExecutionResult(stableActionId, "like", false, "Apple Music 曲目不支持此操作", acceptedByPlayer = false)
        if (currentTrack == null) {
            return ActionExecutionResult(stableActionId, "like", success = false, message = "当前没有正在播放的歌曲，无法${if (like) "喜欢" else "取消喜欢"}")
        }
        DiagnosticsLogStore.record(
            area = "ai_agent",
            event = "like_intent_invoke",
            fields = mapOf(
                "trackId" to currentTrack.id,
                "providerId" to currentTrack.musicSource?.providerId,
                "neteaseId" to currentTrack.neteaseId,
                "like" to like,
                "title" to currentTrack.title,
            ),
        )
        return applyRoutedLike(stableActionId, currentTrack, like, routing, currentTrack)
    }

    override suspend fun likeTrack(
        actionId: String,
        like: Boolean,
        target: TrackRequirement,
        routing: FavoriteRouting,
    ): ActionExecutionResult {
        val stableActionId = stableId("like_track", like.toString(), target.artist.orEmpty(), target.title)
        val track = try {
            TrackResolver.resolveFavorite(target, actionCurrentTrack())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return ActionExecutionResult(
                stableActionId,
                "like",
                false,
                error.userMessage("搜索歌曲失败，请稍后重试"),
                acceptedByPlayer = false,
            )
        }
        if (track == null) {
            val label = listOfNotNull(target.artist, target.title).joinToString(" - ")
            return ActionExecutionResult(
                actionId = stableActionId,
                type = "like",
                success = false,
                message = "没有找到「$label」",
            )
        }
        DiagnosticsLogStore.record(
            area = "ai_agent",
            event = "like_track_invoke",
            fields = mapOf(
                "trackId" to track.id,
                "providerId" to track.musicSource?.providerId,
                "neteaseId" to track.neteaseId,
                "like" to like,
                "title" to track.title,
                "artist" to track.artist,
                "targetTitle" to target.title,
                "targetArtist" to target.artist,
            ),
        )
        return applyRoutedLike(stableActionId, track, like, routing, track)
    }

    private suspend fun applyRoutedLike(
        actionId: String,
        track: NativeTrack,
        like: Boolean,
        routing: FavoriteRouting,
        currentTrack: NativeTrack?,
    ): ActionExecutionResult {
        if (!FavoriteLanguageRouter.routesToMandarinPlaylists(track, like, routing)) {
            return applyLibraryLike(actionId, track, like, currentTrack, executionQueue())
        }
        return FavoriteLanguageRouter.addToMandarinPlaylists(actionId, track) { playlist ->
            applyLibraryPlaylist(actionId, playlist, track, add = true, queue = executionQueue())
        } ?: FavoriteLanguageRouter.favoritesFallbackNote(
            applyLibraryLike(actionId, track, like, currentTrack, executionQueue()),
        )
    }

    override suspend fun retryFavorite(
        actionId: String, track: NativeTrack, like: Boolean, accountKey: String,
    ): ActionExecutionResult {
        if (PipoGraph.music.accountKeyFor(track.musicSource?.providerId ?: MusicProviders.NETEASE) != accountKey) {
            return ActionExecutionResult(actionId, "like", false, "账号或歌曲已变化，请明确要收藏的歌曲。", acceptedByPlayer = false)
        }
        return applyLibraryLike(actionId, track, like, actionCurrentTrack(), executionQueue())
    }

    override suspend fun modifyPlaylist(
        actionId: String,
        add: Boolean,
        playlistName: String,
        platform: String?,
        replaceOtherVersions: Boolean,
    ): ActionExecutionResult {
        val stableActionId = stableId("playlist", add.toString(), playlistName, platform.orEmpty(), replaceOtherVersions.toString())
        val currentTrack = actionCurrentTrack()
        if (currentTrack?.musicSource?.providerId == MusicProviders.APPLE)
            return ActionExecutionResult(stableActionId, "playlist", false, "Apple Music 曲目不支持此操作", acceptedByPlayer = false)
        if (currentTrack == null) {
            return ActionExecutionResult(stableActionId, "playlist", success = false, message = "当前没有正在播放的歌曲")
        }
        val matches = try {
            LibraryPlaylistLookup.candidates(playlistName, platform)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return ActionExecutionResult(
                stableActionId,
                "playlist",
                false,
                "读取资料库失败：${error.message ?: error::class.java.simpleName}",
                acceptedByPlayer = false,
            )
        }
        val target = matches.singleOrNull() ?: return playlistBindingRequired(stableActionId, playlistName, matches)
        val result = applyLibraryPlaylist(stableActionId, target, currentTrack, add, executionQueue())
        return if (add && replaceOtherVersions) LibraryPlaylistLookup.replaceAfterAdd(result, target, currentTrack) else result
    }

    override suspend fun createPlaylist(
        actionId: String,
        playlistName: String,
        tracks: List<TrackRequirement>,
        platform: String?,
    ): ActionExecutionResult {
        val stableActionId = stableId(
            "playlist_create",
            playlistName,
            tracks.joinToString("|") { "${it.title}:${it.artist.orEmpty()}" },
            platform.orEmpty(),
        )
        return playlistImportService.create(stableActionId, playlistName, tracks, platform)
    }

    private suspend fun applyLibraryLike(
        actionId: String,
        track: NativeTrack,
        like: Boolean,
        currentTrack: NativeTrack?,
        queue: List<NativeTrack>,
    ): ActionExecutionResult {
        val library = PipoGraph.music.library
        return try {
            val result = library.like(track, like, resolveNow = true)
            val confirmed = result.confirmedProviderIds.map(MusicProviders::label)
            val pending = result.pendingProviderIds.map(MusicProviders::label)
            val complete = confirmed.isNotEmpty() && pending.isEmpty()
            val receipt = listOfNotNull(
                confirmed.takeIf { it.isNotEmpty() }?.joinToString("、")?.let {
                    if (like) "已加入${it}的我喜欢" else "已取消${it}的收藏"
                },
                pending.takeIf { it.isNotEmpty() }?.joinToString("、")?.let { "${it}尚未完成，可在对应歌单的同步详情查看" },
            ).joinToString("；")
            ActionExecutionResult(
                actionId, "like", complete, "$receipt：${trackLabel(track)}",
                tracks = listOf(track), currentTrack = currentTrack, queueSnapshot = queue,
                likedTrack = track.takeIf { confirmed.isNotEmpty() }, acceptedByPlayer = complete,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ActionExecutionResult(
                actionId, "like", false,
                "${if (like) "收藏" else "取消收藏"}失败：${error.message ?: error::class.java.simpleName}",
                tracks = listOf(track), currentTrack = currentTrack, queueSnapshot = queue, acceptedByPlayer = false,
            )
        }
    }

    private suspend fun applyLibraryPlaylist(
        actionId: String,
        playlist: UnifiedPlaylist,
        track: NativeTrack,
        add: Boolean,
        queue: List<NativeTrack>,
    ): ActionExecutionResult {
        return try {
            val receipt = LibraryPlaylistLookup.write(playlist, track, add)
            ActionExecutionResult(
                actionId, "playlist", receipt.confirmed, receipt.message,
                tracks = listOf(track), currentTrack = track, queueSnapshot = queue, playlistName = playlist.name,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ActionExecutionResult(
                actionId, "playlist", false,
                "操作歌单失败：${error.message ?: error::class.java.simpleName}",
                tracks = listOf(track), currentTrack = track, queueSnapshot = queue,
                playlistName = playlist.name, acceptedByPlayer = false,
            )
        }
    }

    private fun playlistBindingRequired(actionId: String, name: String, matches: List<UnifiedPlaylist>): ActionExecutionResult =
        ActionExecutionResult(actionId, "playlist", false, LibraryPlaylistLookup.ambiguityMessage(name, matches), acceptedByPlayer = false)

    private fun trackLabel(track: NativeTrack): String =
        listOf(track.artist, track.title).filter { it.isNotBlank() }.joinToString(" - ").ifBlank { track.title }

    private suspend fun actionCurrentTrack(): NativeTrack? {
        val receipt = playbackTool("", "state", org.json.JSONObject())
        if (!receipt.optBoolean("ok")) {
            currentCursorUnconfirmed = true
            return null
        }
        return committedCurrentTrack
    }

    private fun executionCurrentTrack(): NativeTrack? =
        if (currentCursorUnconfirmed) null else committedCurrentTrack

    private fun executionQueue(): List<NativeTrack> =
        committedQueue ?: listOfNotNull(executionCurrentTrack())

    private fun stableId(operation: String, vararg parts: String): String {
        val seed = listOf(taskId, sourceUserText, operation, *parts).joinToString("|")
        return "agent-${seed.hashCode().toUInt().toString(16)}-$operation"
    }

}
