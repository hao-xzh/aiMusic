package app.pipo.nativeapp.data.agent.task

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.pipo.nativeapp.data.ContinuousQueueSource
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.apple.MixedPlayback
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.joinCjk
import app.pipo.nativeapp.data.userMessage
import app.pipo.nativeapp.data.library.UnifiedPlaylist
import app.pipo.nativeapp.data.agent.domain.*
import app.pipo.nativeapp.data.agent.execute.AgentActionExecutor
import app.pipo.nativeapp.data.agent.execute.FavoriteLanguageRouter
import app.pipo.nativeapp.data.agent.execute.FavoriteRouting
import app.pipo.nativeapp.data.agent.execute.LibraryPlaylistLookup
import app.pipo.nativeapp.data.agent.execute.PlaylistImportService
import app.pipo.nativeapp.data.agent.resolve.TrackResolver
import app.pipo.nativeapp.data.agent.runtime.AgentTurnExecutionException
import app.pipo.nativeapp.data.agent.runtime.AgentRuntime
import app.pipo.nativeapp.data.agent.runtime.SharedConversationContext
import app.pipo.nativeapp.data.agent.memory.AgentLedgerStore
import app.pipo.nativeapp.playback.PipoPlaybackService
import app.pipo.nativeapp.playback.PlayerMediaFactory
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** UI-independent gateway used by WorkManager after process recreation. */
class BackgroundAgentTaskGateway(private val context: Context) : AgentTaskGateway {
    override suspend fun execute(task: AgentTask): TurnOutcome = withController { controllerProvider ->
        val snapshot = JSONObject(task.contextJson.ifBlank { "{}" })
        val current = snapshot.optJSONObject("currentTrack")?.toTrack()
        val queue = snapshot.optJSONArray("queue")?.let { arr ->
            List(arr.length()) { arr.optJSONObject(it)?.toTrack() }.filterNotNull()
        } ?: emptyList()
        val executor = BackgroundPlayerAgentExecutor(
            context, controllerProvider, PipoGraph.repository,
            snapshot.takeIf { it.has("manualSelectionRevision") }?.optLong("manualSelectionRevision"),
        )
        val shared = SharedConversationContext.read(task.conversationEpoch, includeTaste = false)
        val input = shared.agentInput(task, current, queue)
        AgentRuntime(PipoGraph.repository, AgentLedgerStore(context)).handle(input, executor)
    }

    internal suspend fun <T> withMcpExecutor(
        selectionRevision: Long,
        readPlayer: Boolean,
        block: suspend (AgentActionExecutor, NativeTrack?, List<NativeTrack>) -> T,
    ): T = withController { controllerProvider ->
        val controller = if (!readPlayer) null else try {
            controllerProvider()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val executor = BackgroundPlayerAgentExecutor(
            context, { controller }, PipoGraph.repository, selectionRevision, localPlaybackOnly = true,
        )
        val snapshot = executor.playbackSnapshot()
        block(executor, snapshot.current, snapshot.queue)
    }

    private suspend fun <T> withController(block: suspend (suspend () -> MediaController) -> T): T {
        var connectedController: MediaController? = null
        val controllerProvider: suspend () -> MediaController = {
            withContext(Dispatchers.Main.immediate) {
                connectedController ?: withTimeoutOrNull(MEDIA_CONTROLLER_CONNECT_TIMEOUT_MS) {
                    connect().also { connectedController = it }
                } ?: throw AgentTurnExecutionException(true, "media_controller_connect_timeout")
            }
        }
        return try {
            block(controllerProvider)
        } finally {
            connectedController?.let { controller ->
                try {
                    withContext(NonCancellable + Dispatchers.Main.immediate) { controller.release() }
                } catch (_: Throwable) {
                    // Cleanup must not turn an already completed durable task into a retry.
                }
            }
        }
    }

    private suspend fun connect(): MediaController = suspendCancellableCoroutine { cont ->
        val future = MediaController.Builder(context, SessionToken(context, ComponentName(context, PipoPlaybackService::class.java))).buildAsync()
        val mainHandler = Handler(Looper.getMainLooper())
        cont.invokeOnCancellation {
            mainHandler.post { MediaController.releaseFuture(future) }
        }
        future.addListener({
            if (!cont.isActive) return@addListener
            try {
                cont.resume(future.get())
            } catch (error: Exception) {
                if (cont.isActive) cont.resumeWithException(error)
            }
        }, MoreExecutors.directExecutor())
    }

    private companion object {
        const val MEDIA_CONTROLLER_CONNECT_TIMEOUT_MS = 8_000L
    }
}

private fun JSONObject.toTrack() = app.pipo.nativeapp.data.NativeTrackJson.decode(this, includeStreamUrl = true)

private class BackgroundPlayerAgentExecutor(
    context: Context,
    private val controllerProvider: suspend () -> MediaController?,
    private val repository: app.pipo.nativeapp.data.PipoRepository,
    private var expectedSelectionRevision: Long?,
    localPlaybackOnly: Boolean = false,
) : AgentActionExecutor {
    private val playbackTools = app.pipo.nativeapp.data.agent.execute.MediaControllerPlaybackTools(
        context, repository, expectedSelectionRevision, localPlaybackOnly,
    )

    override fun acceptUserInput(selectionRevision: Long) {
        expectedSelectionRevision = selectionRevision
        playbackTools.acceptUserInput(selectionRevision)
    }

    override suspend fun playbackTool(
        actionId: String, operation: String, arguments: JSONObject, tracks: List<NativeTrack>,
        continuous: ContinuousQueueSource?,
    ): JSONObject = playbackTools.execute(actionId, operation, arguments, tracks, continuous)

    data class PlaybackSnapshot(
        val current: NativeTrack?,
        val queue: List<NativeTrack>,
    )

    private val playlistImportService = PlaylistImportService()
    private fun ok(
        id: String,
        type: String,
        message: String,
        tracks: List<NativeTrack> = emptyList(),
        started: Boolean = false,
        inserted: NativeTrack? = null,
        snapshot: PlaybackSnapshot,
    ) = ActionExecutionResult(
        actionId = id,
        type = type,
        success = true,
        message = message,
        tracks = tracks,
        acceptedByPlayer = true,
        actuallyStarted = started,
        currentTrack = snapshot.current,
        queueSnapshot = snapshot.queue,
        insertedTrack = inserted,
        insert = inserted != null,
    )

    suspend fun playbackSnapshot(): PlaybackSnapshot {
        val mixed = withContext(Dispatchers.Main.immediate) { MixedPlayback.timeline }
        if (mixed != null) return PlaybackSnapshot(mixed.current, mixed.tracks)
        val controller = controllerProvider() ?: return PlaybackSnapshot(null, emptyList())
        return withContext(Dispatchers.Main.immediate) {
            MixedPlayback.timeline?.let { PlaybackSnapshot(it.current, it.tracks) } ?: controller.snapshot()
        }
    }

    private fun MediaController.snapshot(): PlaybackSnapshot {
        val queue = (0 until mediaItemCount).mapNotNull { index ->
            getMediaItemAt(index).toNativeTrack()
        }
        val current = currentMediaItem?.toNativeTrack()
            ?: queue.getOrNull(currentMediaItemIndex)
        return PlaybackSnapshot(current = current, queue = queue)
    }

    private fun MediaItem.toNativeTrack(): NativeTrack? {
        val id = mediaId.takeIf { it.isNotBlank() } ?: return null
        val source = PlayerMediaFactory.sourceRefFrom(mediaMetadata)
        return NativeTrack(
            id = id,
            neteaseId = if (source != null) source.neteaseId else id.toLongOrNull(),
            title = mediaMetadata.title?.toString().orEmpty(),
            artist = mediaMetadata.artist?.toString().orEmpty(),
            album = mediaMetadata.albumTitle?.toString().orEmpty(),
            streamUrl = localConfiguration?.uri?.toString().orEmpty(),
            artworkUrl = mediaMetadata.artworkUri?.toString(),
            durationMs = mediaMetadata.extras
                ?.takeIf { it.containsKey(PlayerMediaFactory.SOURCE_DURATION_MS_EXTRA) }
                ?.getLong(PlayerMediaFactory.SOURCE_DURATION_MS_EXTRA)
                ?: 0L,
            sourceRef = source,
        )
    }

    private suspend fun ActionExecutionResult.withPlaybackSnapshot(): ActionExecutionResult {
        val snapshot = playbackSnapshot()
        return copy(currentTrack = snapshot.current, queueSnapshot = snapshot.queue)
    }

    override suspend fun playQueue(actionId: String, mode: PlayMode, tracks: List<NativeTrack>, continuous: ContinuousQueueSource?, primaryGoal: MusicGoal, target: TrackRequirement?, similar: Boolean, preserveCurrent: Boolean): ActionExecutionResult =
        app.pipo.nativeapp.data.agent.execute.MediaControllerPlaybackTools.legacyResult(
            actionId, "play_queue", playbackTools.replace(actionId, tracks, preserveCurrent, continuous, primaryGoal),
        ).copy(similar = similar)

    override suspend fun insertNext(actionId: String, tracks: List<NativeTrack>, jumpToInserted: Boolean): ActionExecutionResult =
        app.pipo.nativeapp.data.agent.execute.MediaControllerPlaybackTools.legacyResult(
            actionId, "insert_next", playbackTools.insertLegacy(actionId, tracks, jumpToInserted), inserted = true,
        )

    override suspend fun skip(actionId: String): ActionExecutionResult {
        val snapshot = playbackTool("", "state", org.json.JSONObject()).optJSONObject("state")
            ?: return ActionExecutionResult(actionId, "skip", false, "无法读取当前播放器状态", acceptedByPlayer = false)
        val receipt = playbackTool(actionId, "next", org.json.JSONObject().put("expected_revision", snapshot.getLong("revision")))
        return app.pipo.nativeapp.data.agent.execute.MediaControllerPlaybackTools.legacyResult(actionId, "skip", receipt)
    }

    override suspend fun likeCurrent(actionId: String, like: Boolean, routing: FavoriteRouting): ActionExecutionResult {
        val current = playbackSnapshot().current
            ?: return ActionExecutionResult(actionId, "like", false, "当前没有正在播放的歌曲，无法${if (like) "喜欢" else "取消喜欢"}", acceptedByPlayer = false)
                .withPlaybackSnapshot()
        if (current.musicSource?.providerId == MusicProviders.APPLE)
            return ActionExecutionResult(actionId, "like", false, "Apple Music 曲目不支持此操作", acceptedByPlayer = false)
                .withPlaybackSnapshot()
        return applyRoutedLike(actionId, current, like, routing)
    }

    override suspend fun likeTrack(actionId: String, like: Boolean, target: TrackRequirement, routing: FavoriteRouting): ActionExecutionResult {
        val track = try {
            TrackResolver.resolveFavorite(target, playbackSnapshot().current)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return ActionExecutionResult(
                actionId, "like", false,
                error.userMessage("搜索歌曲失败，请稍后重试"),
                acceptedByPlayer = false,
            ).withPlaybackSnapshot()
        }
            ?: return ActionExecutionResult(actionId, "like", false, "找不到歌曲", acceptedByPlayer = false)
                .withPlaybackSnapshot()
        return applyRoutedLike(actionId, track, like, routing)
    }

    private suspend fun applyRoutedLike(
        actionId: String,
        track: NativeTrack,
        like: Boolean,
        routing: FavoriteRouting,
    ): ActionExecutionResult {
        if (!FavoriteLanguageRouter.routesToMandarinPlaylists(track, like, routing)) {
            return applyLibraryLike(actionId, track, like)
        }
        return FavoriteLanguageRouter.addToMandarinPlaylists(actionId, track) { playlist ->
            applyLibraryPlaylist(actionId, playlist, track, add = true)
        } ?: FavoriteLanguageRouter.favoritesFallbackNote(applyLibraryLike(actionId, track, like))
    }

    override suspend fun retryFavorite(
        actionId: String, track: NativeTrack, like: Boolean, accountKey: String,
    ): ActionExecutionResult {
        if (PipoGraph.music.accountKeyFor(track.musicSource?.providerId ?: MusicProviders.NETEASE) != accountKey) {
            return ActionExecutionResult(actionId, "like", false, "账号已变化，请明确要收藏的歌曲。", acceptedByPlayer = false)
        }
        return applyLibraryLike(actionId, track, like)
    }

    override suspend fun modifyPlaylist(
        actionId: String, add: Boolean, playlistName: String, platform: String?, replaceOtherVersions: Boolean,
    ): ActionExecutionResult {
        val current = playbackSnapshot().current
        if (current == null) return ActionExecutionResult(actionId, "playlist", false, "找不到歌曲", acceptedByPlayer = false)
            .withPlaybackSnapshot()
        if (current.musicSource?.providerId == MusicProviders.APPLE)
            return ActionExecutionResult(actionId, "playlist", false, "Apple Music 曲目不支持此操作", acceptedByPlayer = false)
                .withPlaybackSnapshot()
        val matches = try {
            LibraryPlaylistLookup.candidates(playlistName, platform)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return ActionExecutionResult(
                actionId, "playlist", false,
                error.userMessage("资料库加载失败，请稍后重试"),
                acceptedByPlayer = false,
            ).withPlaybackSnapshot()
        }
        val playlist = matches.singleOrNull()
            ?: return ActionExecutionResult(
                actionId, "playlist", false, LibraryPlaylistLookup.ambiguityMessage(playlistName, matches), acceptedByPlayer = false,
            )
                .withPlaybackSnapshot()
        val result = applyLibraryPlaylist(actionId, playlist, current, add)
        return if (add && replaceOtherVersions) LibraryPlaylistLookup.replaceAfterAdd(result, playlist, current) else result
    }

    private suspend fun applyLibraryLike(actionId: String, track: NativeTrack, like: Boolean): ActionExecutionResult {
        return try {
            val result = PipoGraph.music.library.like(track, like, resolveNow = true)
            val confirmed = result.confirmedProviderIds.map(MusicProviders::label)
            val pending = result.pendingProviderIds.map(MusicProviders::label)
            val complete = confirmed.isNotEmpty() && pending.isEmpty()
            val receipt = listOfNotNull(
                confirmed.takeIf { it.isNotEmpty() }?.joinToString("、")?.let {
                    joinCjk("已在", it) + if (like) "中喜欢" else "中取消喜欢"
                },
                pending.takeIf { it.isNotEmpty() }?.joinToString("、")?.let { "${it}正在同步，可在歌单的同步详情中查看" },
            ).joinToString("，")
            ActionExecutionResult(
                actionId, "like", complete, "$receipt：${trackLabel(track)}",
                tracks = listOf(track), likedTrack = track.takeIf { confirmed.isNotEmpty() }, acceptedByPlayer = complete,
            ).withPlaybackSnapshot()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ActionExecutionResult(
                actionId, "like", false,
                error.userMessage(if (like) "无法喜欢这首歌，请稍后重试" else "无法取消喜欢，请稍后重试"),
                tracks = listOf(track), acceptedByPlayer = false,
            ).withPlaybackSnapshot()
        }
    }

    private suspend fun applyLibraryPlaylist(
        actionId: String,
        playlist: UnifiedPlaylist,
        track: NativeTrack,
        add: Boolean,
    ): ActionExecutionResult {
        return try {
            val receipt = LibraryPlaylistLookup.write(playlist, track, add)
            ActionExecutionResult(
                actionId, "playlist", receipt.confirmed, receipt.message,
                tracks = listOf(track), playlistName = playlist.name,
            ).withPlaybackSnapshot()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ActionExecutionResult(
                actionId, "playlist", false,
                error.userMessage("歌单操作失败，请稍后重试"),
                tracks = listOf(track), playlistName = playlist.name, acceptedByPlayer = false,
            ).withPlaybackSnapshot()
        }
    }

    private fun trackLabel(track: NativeTrack): String =
        listOf(track.artist, track.title).filter { it.isNotBlank() }.joinToString(" - ").ifBlank { track.title }

    override suspend fun createPlaylist(
        actionId: String,
        playlistName: String,
        tracks: List<TrackRequirement>,
        platform: String?,
    ): ActionExecutionResult = playlistImportService.create(actionId, playlistName, tracks, platform).withPlaybackSnapshot()

}
