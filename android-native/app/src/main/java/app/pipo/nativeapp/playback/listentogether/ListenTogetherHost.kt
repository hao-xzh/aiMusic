package app.pipo.nativeapp.playback.listentogether

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.session.MediaLibraryService
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.playback.PipoPlaybackService
import java.io.IOException
import java.util.UUID
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

internal object ListenTogetherHost {
    data class State(
        val inviteUrl: String? = null,
        val roomActive: Boolean = false,
        val guestJoined: Boolean = false,
        val busy: Boolean = false,
        val reconnecting: Boolean = false,
        val localPlaybackNoticeUntilMs: Long = 0L,
        val mediaStatus: String? = null,
        val error: String? = null,
        val notice: String? = null,
        val librarySharing: Boolean = false,
        val libraryBusy: Boolean = false,
        val libraryNotice: String? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()
    private val mutableRoomPlayback = MutableStateFlow<ListenTogetherRoomState?>(null)
    val roomPlayback = mutableRoomPlayback.asStateFlow()
    val isActive: Boolean get() = activeRoom != null

    private var playback: ListenTogetherPlayback? = null
    private var binding: PlaybackConnection? = null
    private var activeRoom: Room? = null
    private var syncJob: Job? = null

    fun attach(playback: ListenTogetherPlayback) {
        this.playback = playback
    }

    fun detach(player: Player?) {
        if (player == null || playback?.player !== player) return
        playback = null
        activeRoom?.let { room ->
            finish(room, "本机播放服务已断开，可重新打开一起听继续原房间。", restore = false)
        }
    }

    suspend fun settings(context: Context): ListenTogetherSettings = withContext(Dispatchers.IO) {
        ListenTogetherCredentials(context.applicationContext).settings()
    }

    fun open(context: Context, address: String, enteredCode: String) {
        if (mutableState.value.busy || isActive) return
        val origin = listenTogetherOrigin(address) ?: run {
            mutableState.value = State(error = "请输入完整的 HTTPS 服务地址。")
            return
        }
        mutableState.value = State(busy = true)
        val app = context.applicationContext
        scope.launch {
            val api = ListenTogetherApi(origin)
            val credentials = ListenTogetherCredentials(app)
            try {
                val localPlayer = retainPlayback(app)
                val cloud = cloudTracks()
                val local = localPlayer.snapshot()
                val initial = (local.queue + listOfNotNull(local.track)).associateBy { it.id }
                val ordered = if (local.track != null && local.queue.none { it.id == local.track.id }) {
                    listOf(local.track) + local.queue
                } else local.queue.map { initial[it.id] ?: it }
                var stored = withContext(Dispatchers.IO) { credentials.room(origin) }
                    ?.takeIf { ROOM_ID.matches(it.id) && it.token.isBearerValue() }
                var resumedState: JSONObject? = null
                var usedCode: String? = null
                if (stored != null) {
                    val savedRoom = stored
                    try {
                        resumedState = api.send("GET", savedRoom.token, savedRoom.id, "state").also {
                            if (it.optString("mode") != "server") throw UserError("原房间状态无效。")
                        }
                    } catch (error: ListenTogetherHttpException) {
                        if (error.status == 410) {
                            withContext(Dispatchers.IO) { credentials.forgetRoom(origin, savedRoom.id) }
                            throw UserError("原房间已结束，可以重新开房。")
                        }
                        if (error.status !in setOf(401, 403)) throw error
                        stored = null
                    }
                }
                if (stored == null) {
                    val code = enteredCode.trim().ifEmpty { withContext(Dispatchers.IO) { credentials.code(origin) }.orEmpty() }
                    if (!code.isBearerValue()) throw UserError("请输入当前服务的开房码。")
                    usedCode = code
                    val body = JSONObject()
                        .put("queue", roomArray(ordered.take(180).asSequence(), 100_000) { it.roomTrack(cloud.keys) })
                        .put("trackId", local.track?.id ?: JSONObject.NULL)
                        .put("positionMs", local.positionMs)
                        .put("playing", local.playing)
                    val response = try {
                        api.open(code, body)
                    } catch (error: ListenTogetherHttpException) {
                        if (error.status != 409) throw error
                        api.send("POST", code, "resume", body = JSONObject())
                    }
                    val issued = ListenTogetherResume(response.optString("id"), response.optString("hostToken"), response.optString("inviteUrl"))
                    if (!ROOM_ID.matches(issued.id) || !issued.token.isBearerValue()) throw UserError("服务返回的房间信息无效。")
                    stored = issued
                    // Record the new host ticket before touching the playback service.
                    withContext(Dispatchers.IO) {
                        runCatching { credentials.saveRoom(origin, issued) }
                        runCatching { credentials.save(origin, code) }
                    }
                    resumedState = api.send("GET", issued.token, issued.id, "state").also {
                        if (it.optString("mode") != "server") throw UserError("房间状态无效。")
                    }
                }
                val roomInfo = checkNotNull(stored)
                val initialRemote = checkNotNull(resumedState)
                val invite = roomInfo.invite.takeIf { it.isNotBlank() }?.toHttpUrlOrNull()?.takeIf { link ->
                    link.newBuilder().fragment(null).build() == origin &&
                        link.fragment?.let { it.startsWith("join2=${roomInfo.id}.") && it.length > roomInfo.id.length + 7 } == true &&
                        link.toString().length <= 512
                }?.toString()
                val joined = initialRemote.optBoolean("guestJoined")
                if (invite == null && !joined) throw UserError("服务返回的邀请地址无效。")
                val saved = withContext(Dispatchers.IO) {
                    credentials.room(origin)?.id == roomInfo.id && (usedCode == null || credentials.code(origin) == usedCode)
                }
                if (playback !== localPlayer) throw UserError("播放服务已断开，请重新开房。")
                val room = Room(app, roomInfo.id, roomInfo.token, api, localPlayer, initial, cloud,
                    initialRemote.optBoolean("playRequested", initialRemote.optBoolean("playing")))
                activeRoom = room
                mutableState.value = State(inviteUrl = invite, roomActive = true, guestJoined = joined,
                    librarySharing = initialRemote.optBoolean("librarySharing"),
                    notice = if (saved) null else "房间凭据未能保存，下次可能需要重新输入开房码。")
                room.start(initialRemote)
                syncJob = scope.launch { room.sync() }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                activeRoom?.let { finish(it, message(error)) } ?: run {
                    releasePlayback()
                    mutableState.value = State(error = message(error))
                }
            }
        }
    }

    private suspend fun cloudTracks(timeoutMs: Long = 2_500L): Map<String, NativeTrack> = withContext(Dispatchers.IO) {
        val current = PipoGraph.repository.cloudTracks.first()
        val loaded = if (current.isEmpty() && PipoGraph.repository.account.first() != null) {
            withTimeoutOrNull(timeoutMs) {
                try {
                    PipoGraph.repository.cloudDiskTracks()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    emptyList()
                }
            }.orEmpty()
        } else current
        loaded.associateBy(NativeTrack::id)
    }

    fun close() {
        val room = activeRoom ?: return
        if (mutableState.value.busy) return
        mutableState.value = mutableState.value.copy(busy = true, reconnecting = false, error = null)
        syncJob?.cancel()
        room.suspendPlayback()
        scope.launch {
            val error = try {
                room.send("DELETE")
                null
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (error.roomEnded()) null else "本机已退出，服务暂未确认结束房间。"
            }
            if (error == null) room.forgetSavedRoom()
            finish(room, error)
        }
    }

    fun command(
        type: String,
        id: String? = null,
        positionMs: Long? = null,
        beforeId: String? = null,
        track: NativeTrack? = null,
        expectedTrackId: String? = null,
        expectedEpoch: String? = null,
    ): Boolean {
        val room = activeRoom ?: return false
        if (!mutableState.value.busy) room.enqueue(type, positionMs, id ?: track?.id, beforeId, track, expectedTrackId, expectedEpoch)
        return true
    }

    fun toggle(): Boolean {
        val room = activeRoom ?: return false
        return command(if (room.requestedPlay) "pause" else "play")
    }

    fun setLibrarySharing(enabled: Boolean) {
        val room = activeRoom ?: return
        if (mutableState.value.busy || mutableState.value.librarySharing == enabled) return
        room.shareLibrary(enabled)
    }

    private fun finish(room: Room, error: String? = null, restore: Boolean = true) {
        if (activeRoom !== room) return
        syncJob?.cancel()
        syncJob = null
        val returnedToLocal = room.stop(restore)
        activeRoom = null
        mutableRoomPlayback.value = null
        releasePlayback()
        val noticeUntil = if (returnedToLocal && error != null) SystemClock.elapsedRealtime() + 8_000L else 0L
        mutableState.value = State(error = error, localPlaybackNoticeUntilMs = noticeUntil)
        if (noticeUntil > 0L) scope.launch {
            delay((noticeUntil - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            val current = mutableState.value
            if (current.localPlaybackNoticeUntilMs == noticeUntil) {
                mutableState.value = current.copy(localPlaybackNoticeUntilMs = 0L)
            }
        }
    }

    private suspend fun retainPlayback(context: Context): ListenTogetherPlayback {
        val connection = PlaybackConnection(context)
        val intent = Intent(context, PipoPlaybackService::class.java).setAction(MediaLibraryService.SERVICE_INTERFACE)
        if (!context.bindService(intent, connection, Context.BIND_AUTO_CREATE)) throw UserError("无法连接播放服务。")
        binding = connection
        return withTimeoutOrNull(4_000L) { connection.connected.await() } ?: throw UserError("无法连接播放服务。")
    }

    private fun releasePlayback() {
        val connection = binding ?: return
        binding = null
        connection.context.unbindService(connection)
    }

    private class PlaybackConnection(val context: Context) : ServiceConnection {
        val connected = CompletableDeferred<ListenTogetherPlayback?>()
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            connected.complete(playback)
        }

        override fun onServiceDisconnected(name: ComponentName) = lost()
        override fun onBindingDied(name: ComponentName) = lost()
        override fun onNullBinding(name: ComponentName) = lost()

        private fun lost() {
            connected.complete(null)
            if (binding === this) activeRoom?.let { finish(it, "播放服务已断开，房间已停止同步。", restore = false) }
        }
    }

    private class Room(
        private val context: Context,
        private val id: String,
        private val token: String,
        private val api: ListenTogetherApi,
        private val local: ListenTogetherPlayback,
        known: Map<String, NativeTrack>,
        cloud: Map<String, NativeTrack>,
        initialPlayRequested: Boolean,
    ) {
        private data class Command(val body: JSONObject, val track: NativeTrack?, val onRemoved: (() -> Unit)?)
        private val commands = Channel<Command>(32)
        private val refresh = Channel<Unit>(Channel.CONFLATED)
        private val sourceQueue = Channel<List<NativeTrack>>(Channel.CONFLATED)
        private val knownTracks = known.toMutableMap()
        private val cloud = cloud.toMutableMap()
        private val roomCloudIds = cloud.keys.toMutableSet()
        private val registeredTracks = known.keys.toMutableSet()
        private val published = mutableSetOf<String>()
        private val attemptedAt = mutableMapOf<String, Long>()
        private var audio: ListenTogetherRoomAudio? = null
        private var libraryJob: Job? = null
        private var libraryGeneration = 0L
        private var localWasPlaying = false
        private var activated = false
        private var forceSeek = false
        private var lastContact = SystemClock.elapsedRealtime()
        private var lastState: ListenTogetherRoomState? = null
        private var playRequested = initialPlayRequested
        private var pendingPlay: Pair<String, Boolean>? = null
        val requestedPlay: Boolean get() = pendingPlay?.second ?: playRequested

        fun start(initialState: JSONObject) {
            val roomAudio = ListenTogetherRoomAudio(context, api, id, token) { type, position -> enqueue(type, position) }
            audio = roomAudio
            localWasPlaying = local.player.playWhenReady
            local.player.pause()
            activated = true
            libraryGeneration = initialState.optLong("libraryGeneration")
            readCloudIds(initialState)
            val state = ListenTogetherRoomState.parse(initialState, SystemClock.elapsedRealtime(), 0L)
            lastState = state
            mutableRoomPlayback.value = state
            local.switchSession(roomAudio.player)
            roomAudio.sync(state, false)
            scheduleSources(state)
        }

        suspend fun forgetSavedRoom() = withContext(Dispatchers.IO) {
            runCatching { ListenTogetherCredentials(context).forgetRoom(api.origin, id) }
        }

        fun stop(restore: Boolean): Boolean {
            libraryJob?.cancel()
            commands.cancel()
            sourceQueue.cancel()
            refresh.cancel()
            audio?.suspendPlayback()
            if (activated) local.switchSession(local.player)
            audio?.release()
            audio = null
            if (activated && restore && localWasPlaying) {
                if (local.player.mediaItemCount > 0 && local.player.playbackState == Player.STATE_IDLE) local.player.prepare()
                local.player.play()
            }
            return activated && restore
        }

        fun suspendPlayback() {
            libraryJob?.cancel()
            audio?.suspendPlayback()
        }

        fun shareLibrary(enabled: Boolean) {
            libraryJob?.cancel()
            mutableState.value = mutableState.value.copy(librarySharing = enabled, libraryBusy = true, libraryNotice = null)
            libraryJob = scope.launch {
                val generation = nextLibraryGeneration()
                var startedSharing = false
                try {
                    val tracks = if (enabled) {
                        if (cloud.isEmpty()) cloud.putAll(cloudTracks(8_000L))
                        roomCloudIds += cloud.keys
                        cloud.values.filter { it.id.length in 1..180 }.take(3_000)
                    } else emptyList()
                    val first = tracks.chunked(75).ifEmpty { listOf(emptyList()) }
                    for ((index, batch) in first.withIndex()) {
                        val payload = JSONArray()
                        batch.forEach { payload.put(it.toRoomTrack().put("provider", "netease_cloud")) }
                        if (enabled) startedSharing = true
                        send("PUT", "library", JSONObject().put("generation", generation)
                            .put("reset", index == 0).put("tracks", payload))
                    }
                    if (activeRoom === this@Room) mutableState.value = mutableState.value.copy(
                        librarySharing = enabled, libraryBusy = false,
                        libraryNotice = if (enabled && tracks.isEmpty()) "当前账号没有可分享的网盘歌曲。" else null,
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (error.roomEnded()) { finish(this@Room, message(error)); return@launch }
                    val revoked = if (startedSharing) try {
                        send("PUT", "library", JSONObject().put("generation", nextLibraryGeneration())
                            .put("reset", true).put("tracks", JSONArray()))
                        true
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        false
                    } else false
                    if (activeRoom === this@Room) mutableState.value = mutableState.value.copy(
                        libraryBusy = false, librarySharing = if (enabled) startedSharing && !revoked else true,
                        libraryNotice = if (!enabled || (startedSharing && !revoked)) "服务尚未确认关闭网盘搜索，请重试。"
                        else "网盘搜索暂时未能开启。",
                    )
                }
            }
        }

        private fun nextLibraryGeneration(): Long {
            libraryGeneration = maxOf(libraryGeneration + 1L, System.currentTimeMillis())
            return libraryGeneration
        }

        fun enqueue(
            type: String, position: Long? = null, trackId: String? = null, beforeId: String? = null,
            track: NativeTrack? = null, expectedTrackId: String? = null, expectedEpoch: String? = null,
        ) {
            if (activeRoom !== this || mutableState.value.busy) return
            val request = JSONObject().put("type", type).put("requestId", UUID.randomUUID().toString())
            position?.let { request.put("positionMs", it.coerceAtLeast(0L)) }
            trackId?.let { request.put("id", it) }
            beforeId?.let { request.put("beforeId", it) }
            if (type == "seek") {
                (expectedTrackId ?: lastState?.track?.id)?.let { request.put("expectedTrackId", it) }
                (expectedEpoch ?: lastState?.mediaEpoch)?.takeIf(String::isNotBlank)?.let { request.put("expectedEpoch", it) }
            }
            // 只记本机发起且服务端接受的移除，其他成员编辑房间队列不影响个人口味。
            val onRemoved: (() -> Unit)? = if (type == "remove") {
                lastState?.queue?.firstOrNull { it.id == trackId }?.let { removed ->
                    val log = PipoGraph.recommendationFeedbackLog
                    val owner = log.currentAccountKey()
                    return@let { log.recordRemoval(removed, expectedAccountKey = owner) }
                }
            } else null
            if (commands.trySend(Command(request, track, onRemoved)).isFailure) {
                mutableState.value = mutableState.value.copy(notice = "正在处理房间操作，请稍后重试。")
            } else if (type == "play" || type == "pause") {
                pendingPlay = request.optString("requestId") to (type == "play")
            }
        }

        suspend fun sync() = coroutineScope {
            launch { processCommands() }
            launch {
                for (tracks in sourceQueue) {
                    for (track in tracks) publishSource(track)
                }
            }
            poll()
        }

        private suspend fun poll() {
            while (true) {
                val startedAt = SystemClock.elapsedRealtime()
                try {
                    val raw = api.send("GET", token, id, "state", knownRevision = lastState?.revision)
                    if (activeRoom !== this || mutableState.value.busy) return
                    if (raw.optString("mode") != "server") throw UserError("房间状态无效，请重新开房。")
                    val now = SystemClock.elapsedRealtime()
                    lastContact = now
                    playRequested = raw.optBoolean("playRequested", raw.optBoolean("playing"))
                    libraryGeneration = maxOf(libraryGeneration, raw.optLong("libraryGeneration"))
                    readCloudIds(raw)
                    val state = ListenTogetherRoomState.parse(raw, now, (now - startedAt) / 2, lastState)
                    lastState = state
                    state.queue.forEach { registeredTracks += it.id }
                    audio?.sync(state, forceSeek)
                    forceSeek = false
                    mutableRoomPlayback.value = state
                    mutableState.value = mutableState.value.copy(
                        guestJoined = state.guestJoined, reconnecting = false,
                        librarySharing = if (mutableState.value.libraryBusy) mutableState.value.librarySharing
                            else raw.optBoolean("librarySharing", mutableState.value.librarySharing),
                        mediaStatus = if (state.status == "buffering" && state.track != null) {
                            raw.optString("mediaError").takeIf { it.isNotBlank() && it != "null" } ?: "正在准备房间音频…"
                        } else null,
                    )
                    scheduleSources(state)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (activeRoom !== this || mutableState.value.busy) return
                    if (error.roomEnded() || error is UserError ||
                        SystemClock.elapsedRealtime() - lastContact > 30_000L
                    ) {
                        finish(this, message(error))
                        return
                    }
                    audio?.suspendPlayback()
                    mutableState.value = mutableState.value.copy(reconnecting = true, mediaStatus = null)
                }
                withTimeoutOrNull(700L) { refresh.receive() }
            }
        }

        private fun scheduleSources(state: ListenTogetherRoomState) {
            val current = state.track
            val index = state.queue.indexOfFirst { it.id == current?.id }
            val upcoming = state.queue.drop((index + 1).coerceAtLeast(0)).take(2)
            val fallback = (listOfNotNull(current) + state.queue).associateBy { it.id }
            val needs = state.hostNeeds
            val ids = needs + listOfNotNull(current?.id?.takeIf { state.status != "ready" }) +
                upcoming.map { it.id }.filter { it in cloud || knownTracks[it]?.musicSource?.providerId == MusicProviders.QQ }
            val now = SystemClock.elapsedRealtime()
            val tracks = ids.distinct().mapNotNull { id ->
                val time = attemptedAt[id]
                val retry = if (id in needs) 20_000L else 60_000L
                if (time != null && (now - time < retry || (id in published && id !in needs))) return@mapNotNull null
                cloud[id] ?: knownTracks[id] ?: fallback[id]
            }
            if (tracks.isNotEmpty()) sourceQueue.trySend(tracks)
        }

        private fun readCloudIds(raw: JSONObject) {
            fun read(track: JSONObject?) {
                if (track?.optString("provider") == "netease_cloud") roomCloudIds += track.optString("id")
            }
            read(raw.optJSONObject("track"))
            raw.optJSONArray("queue")?.let { queue ->
                for (index in 0 until queue.length()) read(queue.optJSONObject(index))
            }
        }

        private suspend fun publishSource(track: NativeTrack) {
            val now = SystemClock.elapsedRealtime()
            if (attemptedAt[track.id]?.let { now - it < 20_000L } == true) return
            attemptedAt[track.id] = now
            try {
                val media = local.resolveRoomSource(track) ?: return
                val source = track.roomTrack(roomCloudIds).put("mediaUrl", media)
                sendSources(source)
                published += track.id
                refresh.trySend(Unit)
                val lyrics = local.lyrics(track)
                val visual = listenTogetherVisual(context, track, lyrics)
                visual.optJSONArray("lyrics")?.let { source.put("lyrics", it) }
                visual.optJSONObject("colors")?.let { source.put("colors", it) }
                if (source.has("lyrics") || source.has("colors")) {
                    sendSources(source)
                    refresh.trySend(Unit)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (error.roomEnded()) finish(this, message(error))
            }
        }

        private suspend fun processCommands() {
            for ((body, track, onRemoved) in commands) {
                try {
                    if (track != null) {
                        knownTracks[track.id] = track
                        if (track.id !in registeredTracks) {
                            sendSources(track.roomTrack(roomCloudIds))
                            registeredTracks += track.id
                        }
                    }
                    try {
                        send("POST", "commands", body)
                    } catch (error: IOException) {
                        if (error is ListenTogetherHttpException && error.status < 500) throw error
                        delay(350L)
                        send("POST", "commands", body)
                    }
                    if (onRemoved != null) runCatching { onRemoved() }
                    forceSeek = body.optString("type") == "seek"
                    if (body.optString("type") in setOf("play", "pause")) playRequested = body.optString("type") == "play"
                    mutableState.value = mutableState.value.copy(notice = null)
                    refresh.trySend(Unit)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (error.roomEnded()) { finish(this, message(error)); return }
                    val staleSeek = body.optString("type") == "seek" && error is ListenTogetherHttpException && error.status == 409
                    mutableState.value = mutableState.value.copy(notice = if (staleSeek) "歌曲已切换，正在更新房间进度。"
                        else "房间操作未确认，请稍后重试。")
                    refresh.trySend(Unit)
                } finally {
                    if (pendingPlay?.first == body.optString("requestId")) pendingPlay = null
                }
            }
        }

        private suspend fun sendSources(track: JSONObject): JSONObject =
            send("PUT", "sources", JSONObject().put("tracks", JSONArray().put(track)))

        suspend fun send(method: String, action: String? = null, body: JSONObject? = null): JSONObject =
            api.send(method, token, id, action, body)
    }

    private class UserError(message: String) : IllegalStateException(message)
    private fun Exception.roomEnded(): Boolean = this is ListenTogetherHttpException && status in setOf(401, 403, 410)
    private fun message(error: Exception): String = when (error) {
        is UserError -> error.message.orEmpty()
        is SSLException -> "服务的 HTTPS 证书无法验证。"
        is ListenTogetherHttpException -> when (error.status) {
            401 -> "开房码不正确或房间已失效。"
            403, 410 -> "房间已结束，请重新开房。"
            404 -> "此地址没有新版一起听服务。"
            409 -> "房间暂不可用，请稍后再试。"
            429 -> "请求过于频繁，请稍后重试。"
            else -> "服务暂时不可用，请稍后重试。"
        }
        else -> "无法连接一起听服务。"
    }

    private fun NativeTrack.roomTrack(cloudIds: Set<String>): JSONObject = toRoomTrack()
        .put("album", album.take(300))
        .put("provider", when {
            id in cloudIds -> "netease_cloud"
            musicSource?.providerId == MusicProviders.NETEASE -> MusicProviders.NETEASE
            musicSource?.providerId == MusicProviders.QQ -> MusicProviders.QQ
            else -> ""
        })

    private fun String.isBearerValue(): Boolean = length in 1..512 && all { it in '!'..'~' }
    private val ROOM_ID = Regex("[A-Za-z0-9_-]{1,64}")
}
