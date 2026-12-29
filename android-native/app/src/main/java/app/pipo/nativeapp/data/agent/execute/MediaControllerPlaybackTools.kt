package app.pipo.nativeapp.data.agent.execute

import android.content.ComponentName
import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.pipo.nativeapp.BuildConfig
import app.pipo.nativeapp.apple.AppleMusicRemote
import app.pipo.nativeapp.apple.AppleNowPlaying
import app.pipo.nativeapp.apple.MixedPlayback
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.ContinuousQueueSource
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.NativeTrackJson
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.PipoRepository
import app.pipo.nativeapp.data.agent.domain.ActionExecutionResult
import app.pipo.nativeapp.data.agent.domain.MusicGoal
import app.pipo.nativeapp.data.agent.lifecycle.AgentRetentionPolicy
import app.pipo.nativeapp.playback.BackgroundAgentContinuation
import app.pipo.nativeapp.playback.PlaybackSessionClock
import app.pipo.nativeapp.playback.PlaybackQueueMode
import app.pipo.nativeapp.playback.PlaybackStreamLevels
import app.pipo.nativeapp.playback.PlaybackUrlResolver
import app.pipo.nativeapp.playback.PipoPlaybackService
import app.pipo.nativeapp.playback.PlayerMediaFactory
import app.pipo.nativeapp.playback.PlayerPresentationState
import app.pipo.nativeapp.playback.listentogether.ListenTogetherHost
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One player contract for foreground and durable background turns. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MediaControllerPlaybackTools(
    context: Context,
    repository: PipoRepository,
    @Volatile private var expectedSelectionRevision: Long?,
    private val localPlaybackOnly: Boolean = false,
) {
    private val context = context.applicationContext
    private val receipts = this.context.getSharedPreferences(RECEIPTS_PREFS, Context.MODE_PRIVATE)
    private val factory = PlayerMediaFactory(PipoGraph.audioFeaturesStore)
    private val resolver = PlaybackUrlResolver(
        repository, PipoGraph.music, PlaybackStreamLevels::playback, streamUrlTimeoutMs = 15_000L,
    )

    init { PlaybackSessionClock.installContext(this.context) }

    fun acceptUserInput(selectionRevision: Long) { expectedSelectionRevision = selectionRevision }

    suspend fun execute(
        actionId: String, operation: String, arguments: JSONObject, tracks: List<NativeTrack>,
        continuous: ContinuousQueueSource? = null,
    ): JSONObject = executeInternal(actionId, operation, arguments, tracks, continuous = continuous,
        goal = continuous?.snapshot()?.goal)

    suspend fun replace(
        actionId: String,
        tracks: List<NativeTrack>,
        preserveCurrent: Boolean,
        continuous: ContinuousQueueSource?,
        goal: MusicGoal,
    ): JSONObject = executeInternal(
        actionId, "replace", JSONObject().put("preserve_current", preserveCurrent), tracks,
        legacy = true, continuous = continuous, goal = goal,
    )

    suspend fun insertLegacy(actionId: String, tracks: List<NativeTrack>, jump: Boolean): JSONObject =
        executeInternal(actionId, "insert", JSONObject().put("jump", jump), tracks, legacy = true)

    private suspend fun executeInternal(
        actionId: String,
        operation: String,
        arguments: JSONObject,
        tracks: List<NativeTrack>,
        legacy: Boolean = false,
        continuous: ContinuousQueueSource? = null,
        goal: MusicGoal? = null,
    ): JSONObject = operationMutex.withLock {
        var controller: MediaController? = null
        var apple: AppleMusicRemote? = null
        var started = false
        var before: JSONObject? = null
        val key = "operation:$actionId"
        val requestIdentity = canonical(JSONObject().put("operation", operation).put("arguments", arguments)
            .put("tracks", JSONArray().also { arr -> tracks.forEach { arr.put(NativeTrackJson.encode(it, includeStreamUrl = false)) } })
            .put("continuation", if (continuous == null) JSONObject.NULL else JSONObject()
                .put("repeat_one", continuous.repeatsCurrentTrack()).put("automatic", continuous.startsAutomatically())
                .put("snapshot", continuous.snapshot()?.toJson() ?: JSONObject.NULL)))
        fun result(status: String, code: String, message: String, state: JSONObject?) = JSONObject().apply {
            put("operation_id", actionId)
            put("ok", status == "applied" || status == "observed")
            put("status", status)
            put("error_code", code)
            put("message", message)
            put("state", state ?: JSONObject.NULL)
            put("actually_started", status == "applied" && state?.optBoolean("isPlaying") == true &&
                (operation in setOf("play", "replace", "next", "previous") || (operation in setOf("insert", "append") && arguments.optBoolean("jump", false))))
        }
        var createdAtMs = 0L
        fun markStarted(live: JSONObject) {
            createdAtMs = System.currentTimeMillis()
            val pending = JSONObject().put("phase", "started").put("request_identity", requestIdentity)
                .put("operation", operation).put("before", live)
                .put("created_at_ms", createdAtMs).put("updated_at_ms", createdAtMs)
            if (!receipts.edit().putString(key, pending.toString()).commit()) {
                throw InvalidOperation("receipt_persist_failed", "无法保存操作记录，未修改播放器")
            }
            started = true
        }
        fun complete(receipt: JSONObject, actual: JSONObject): JSONObject {
            val entry = JSONObject().put("phase", "completed").put("request_identity", requestIdentity)
                .put("receipt", receipt).put("created_at_ms", createdAtMs).put("updated_at_ms", System.currentTimeMillis())
            return if (receipts.edit().putString(key, entry.toString()).commit()) receipt
            else result("unknown", "receipt_persist_failed", "播放器已返回结果，但完成回执未能持久保存，请先核对状态", actual)
        }
        fun liveState(): JSONObject? =
            MixedPlayback.snapshot() ?: apple?.agentState() ?: controller?.let(::snapshot)

        try {
            var mixed = false
            val platform = arguments.optString("platform")
            val appleEnabled = BuildConfig.THREE_CHANNELS &&
                MusicProviders.APPLE in PipoGraph.repository.settings.value.searchProviderIds
            before = withContext(Dispatchers.Main.immediate) {
                val managed = MixedPlayback.snapshot()
                if (managed != null) {
                    mixed = true
                    managed
                } else {
                    val observeApple = platform == MusicProviders.APPLE ||
                        (appleEnabled && !legacy && platform.isBlank() && AppleNowPlaying.active.value != null)
                    if (observeApple) {
                        if (!appleEnabled) throw InvalidOperation("platform_disabled", "请先在设置中启用 Apple Music")
                        val remote = AppleMusicRemote(context, this)
                        apple = remote
                        remote.start(watch = false)
                        remote.agentState()
                    } else null
                }
            }
            if (before == null) {
                controller = connect()
                before = withContext(Dispatchers.Main.immediate) {
                    MixedPlayback.snapshot()?.also { mixed = true } ?: snapshot(controller!!)
                }
            }
            if (operation == "state") return@withLock result("observed", "", "已读取实际播放器状态", before)
            if (actionId.isBlank()) return@withLock result("failed", "missing_operation_id", "缺少操作标识", before)
            // The saved receipt wins over a retried action, even after a process restart.
            receipts.getString(key, null)?.let { encoded ->
                val saved = JSONObject(encoded)
                if (saved.optString("request_identity") != requestIdentity) {
                    return@withLock result("failed", "operation_id_conflict", "操作标识已用于不同参数，请使用新的 operation_id", before)
                }
                if (saved.optString("phase") == "completed") {
                    val receipt = saved.getJSONObject("receipt")
                    // Older durable successes included a routine audibility disclaimer.
                    // Refresh only that display copy; never replay the operation or alter its outcome.
                    if (receipt.optString("status") == "applied" &&
                        receipt.optString("message") == "播放器已应用操作；入队不代表已经出声") {
                        receipt.put("message", "播放器操作已完成")
                    }
                    return@withLock receipt.put("state", before).put("duplicate", true)
                }
                return@withLock result("unknown", "operation_outcome_unknown", "上次操作的完成结果不确定；已读回实际状态，请核对后使用新的操作标识", before)
            }
            if (operation !in setOf("insert", "append", "remove", "move", "play", "pause", "seek", "set_mode", "replace", "next", "previous")) {
                return@withLock result("failed", "unsupported_operation", "不支持的播放操作", before)
            }
            val observed = requireNotNull(before)
            val expected = if (legacy) observed.getLong("revision") else {
                val value = arguments.opt("expected_revision")
                if (value !is Number) return@withLock result("failed", "expected_revision_required", "修改播放器前必须提供 expected_revision", before)
                val revision = value.toLong()
                if (revision < 0L || revision.toDouble() != value.toDouble()) return@withLock result("failed", "invalid_revision", "expected_revision 必须是非负整数", before)
                revision
            }
            if (expected != observed.getLong("revision")) return@withLock result("failed", "revision_conflict", "播放器状态已变化，请重新读取后再操作", before)
            if (!PlaybackSessionClock.isSelectionCurrent(expectedSelectionRevision)) {
                return@withLock result("cancelled", "playback_selection_changed", "已保留你手动选择的播放内容", before)
            }
            val hasApple = tracks.any { it.musicSource?.providerId == MusicProviders.APPLE }
            if (hasApple && !appleEnabled) {
                return@withLock result("failed", "platform_disabled", "请先在设置中启用 Apple Music", before)
            }
            val supportsNewTracks = operation in setOf("play", "replace", "insert", "append")
            val eligible = supportsNewTracks && tracks.isNotEmpty() && withContext(Dispatchers.Main.immediate) {
                MixedPlayback.eligible(tracks)
            }
            val preserveRequested = operation == "replace" && arguments.optBoolean("preserve_current")
            val hasCurrent = observed.optJSONObject("current_track") != null
            val preserve = preserveRequested && hasCurrent
            val targetId = arguments.optString("track_id").takeIf(String::isNotBlank)
            val observedIds = queueIds(observed)
            val queuedTarget = apple == null && targetId != null && targetId in observedIds
            val selectingNewQueue = operation == "play" && tracks.isNotEmpty() && !queuedTarget
            if (selectingNewQueue && !eligible && (mixed || BuildConfig.THREE_CHANNELS && arguments.has("track_keys"))) {
                return@withLock result("failed", "track_unsupported", "所选曲目无法在当前播放器开始播放", before)
            }
            val addTracks = operation in setOf("insert", "append")
            val nativeController = controller
            val playNewQueue = operation == "play" || arguments.optBoolean("jump", !addTracks)
            // Naming a recording does not pin its catalog. Only an explicit source request does.
            val preferSettings = platform !in MusicProviders.searchOptions && !arguments.optBoolean("keep_track_sources")
            val adoptNative = !mixed && nativeController != null && hasCurrent && eligible &&
                (preserve || operation == "insert" || addTracks && (hasApple || preferSettings)) && withContext(Dispatchers.Main.immediate) {
                    MixedPlayback.eligible(readQueue(nativeController))
                }
            val startMixed = eligible && when (operation) {
                "play" -> selectingNewQueue
                "replace" -> !preserve && !(preserveRequested && observed.optBoolean("session_active"))
                "insert", "append" -> !mixed && hasApple && observedIds.isEmpty() && apple == null
                else -> false
            }
            val handoffNative = mixed && operation == "replace" && !preserve && !eligible && !hasApple && tracks.isNotEmpty()
            if ((mixed && !handoffNative) || startMixed || adoptNative) {
                if ((operation == "replace" || addTracks) && tracks.isEmpty()) {
                    return@withLock result("failed", "empty_tracks", "没有提供歌曲", before)
                }
                if ((operation == "replace" || addTracks) && !eligible) {
                    return@withLock result("failed", "track_unsupported", "所选曲目无法加入混合播放队列", before)
                }
                var appliedRows = emptyList<NativeTrack>()
                val (applied, actual) = withContext(Dispatchers.Main.immediate) {
                    val selection = PlaybackSessionClock.currentSelectionRevision()
                    if (!PlaybackSessionClock.isSelectionCurrent(expectedSelectionRevision)) throw SelectionChanged()
                    if (ListenTogetherHost.isActive) throw InvalidOperation("shared_playback", "一起听期间无法控制本机播放")
                    val managed = MixedPlayback.snapshot()
                    if ((managed != null) != mixed) {
                        throw InvalidOperation("revision_conflict", "播放器状态已变化，请重新读取后再操作")
                    }
                    val live = managed ?: apple?.agentState() ?: snapshot(requireNotNull(nativeController))
                    if (expected != live.getLong("revision")) {
                        throw InvalidOperation("revision_conflict", "播放器状态已变化，请重新读取后再操作")
                    }
                    if (startMixed) {
                        if (tracks.first().musicSource?.providerId == MusicProviders.APPLE && !playNewQueue) {
                            throw InvalidOperation("apple_silent_start_unavailable", "无法暂停准备 Apple Music 首曲，现有播放保持不变")
                        }
                        if (apple != null && tracks.first().musicSource?.providerId == MusicProviders.APPLE) {
                            requireAppleAccess(live)
                        }
                    } else {
                        validateMixedCommand(operation, arguments, live)
                    }
                    val keepSingle = startMixed && operation == "play" && tracks.size == 1
                    val nativeQueue = if (adoptNative || keepSingle && !mixed && nativeController != null)
                        readQueue(requireNotNull(nativeController)) else emptyList()
                    val seed = if (keepSingle && nativeController != null)
                        MixedPlayback.nativeTimeline(nativeQueue, nativeController.currentMediaItemIndex, live.optString("mode"))
                    else null
                    if (adoptNative && !MixedPlayback.eligible(nativeQueue)) {
                        throw InvalidOperation("queue_unsupported", "当前播放队列无法接管为混合队列")
                    }
                    markStarted(live)
                    val confirmed = withTimeoutOrNull(35_000L) {
                        if (adoptNative) {
                            val c = requireNotNull(nativeController)
                            if (!MixedPlayback.adoptNative(context, nativeQueue, c.currentMediaItemIndex, live.optString("mode"), selection)) {
                                return@withTimeoutOrNull false
                            }
                        }
                        if (startMixed) {
                            MixedPlayback.start(
                                context, tracks, 0, continuous, preferSettings = preferSettings,
                                selection = selection, playWhenReady = playNewQueue,
                                keepQueueForSingle = keepSingle, nativeTimeline = seed,
                            )
                        } else {
                            val commandArgs = if (preserve && arguments.optBoolean("jump")) {
                                JSONObject(arguments.toString()).put("jump", false)
                            } else arguments
                            MixedPlayback.command(operation, commandArgs, tracks, selection, source = continuous,
                                preferSettings = preferSettings, onApplied = { appliedRows = it })
                        }
                    } == true
                    if (!PlaybackSessionClock.isSelectionCurrent(selection)) throw SelectionChanged()
                    val current = liveState()
                    (confirmed && current != null) to (current ?: live)
                }
                val receipt = if (applied) {
                    val affectsQueue = startMixed || operation in setOf("replace", "insert", "append")
                    result("applied", "", mixedSuccessMessage(operation, arguments, actual, startMixed), actual)
                        .put("started_queue", startMixed && !addTracks &&
                            !(operation == "play" && tracks.size == 1 && actual.optJSONArray("queue")?.length() != 1 && hasCurrent))
                        .put("applied_tracks", JSONArray().also { rows ->
                            if (affectsQueue) {
                                val queue = actual.getJSONArray("queue")
                                if (startMixed && operation == "play" && tracks.size == 1) {
                                    rows.put(actual.getJSONObject("current_track"))
                                } else if (startMixed) {
                                    for (index in 0 until minOf(tracks.size, queue.length())) rows.put(queue.getJSONObject(index))
                                } else {
                                    // Auto-selection may already have replaced the incoming catalog ID.
                                    appliedRows.forEach { rows.put(NativeTrackJson.encode(it, includeStreamUrl = false)) }
                                }
                            }
                        })
                } else result("unknown", "player_state_mismatch", "播放器未确认完成操作，请核对实际播放状态", actual)
                return@withLock complete(receipt, actual)
            }
            if (hasApple) {
                return@withLock result("failed", "track_unsupported", "当前队列无法接受所选 Apple Music 曲目", before)
            }
            apple?.let { remote ->
                val (confirmed, actual) = withContext(Dispatchers.Main.immediate) {
                    val selection = PlaybackSessionClock.currentSelectionRevision()
                    if (!PlaybackSessionClock.isSelectionCurrent(expectedSelectionRevision)) throw SelectionChanged()
                    if (ListenTogetherHost.isActive) throw InvalidOperation("shared_playback", "一起听期间无法控制本机播放")
                    if (MixedPlayback.snapshot() != null) throw InvalidOperation("revision_conflict", "播放器状态已变化，请重新读取后再操作")
                    val live = remote.agentState()
                    if (expected != live.getLong("revision")) throw InvalidOperation("revision_conflict", "Apple Music 状态已变化，请重新读取")
                    requireAppleAccess(live)
                    if (operation !in setOf("play", "pause", "next", "previous", "seek") || tracks.isNotEmpty()) {
                        throw InvalidOperation("unsupported_operation", "请先从 Pipo 开始播放，再操作待播队列或模式")
                    }
                    if (!live.optBoolean("session_active")) throw InvalidOperation("no_apple_session", "请在 Apple Music 中先播放一首歌")
                    val position = (arguments.opt("position_ms") as? Number)?.toLong()
                    if (operation == "seek" && (position == null || !live.optBoolean("can_seek") ||
                            position !in 0L..live.optLong("duration_ms"))) throw InvalidOperation("invalid_position", "目标进度不可用")
                    if ((operation == "next" && !live.optBoolean("can_next")) ||
                        (operation == "previous" && !live.optBoolean("can_previous"))) {
                        throw InvalidOperation("unsupported_operation", "Apple Music 当前无法切歌")
                    }
                    markStarted(live)
                    val applied = remote.controlAndConfirm(operation, emptyList(), position, selection)
                    applied to remote.agentState()
                }
                val receipt = if (confirmed) result("applied", "", "Apple Music 已确认操作", actual)
                else result("unknown", "apple_unconfirmed", "未能确认 Apple Music 已执行操作，请核对实际播放状态", actual)
                return@withLock complete(receipt, actual)
            }
            if (controller == null) controller = connect()
            val playable = if (operation in setOf("insert", "append", "replace")) {
                if (tracks.isEmpty()) return@withLock result("failed", "empty_tracks", "没有提供歌曲", before)
                val resolved = ArrayList<NativeTrack>(tracks.size)
                for (track in tracks) {
                    val playableTrack = resolver.resolveSinglePlayable(track)
                    if (playableTrack == null || playableTrack.streamUrl.isBlank()) {
                        return@withLock result("failed", "track_unplayable", "歌曲无法解析，未修改队列：${track.title}", before).put("failed_track_id", track.id)
                    }
                    resolved.add(playableTrack)
                }
                resolved
            } else emptyList()
            // URL lookup may take time. Re-read and compare immediately before the write.
            val liveBefore = withContext(Dispatchers.Main.immediate) { requireNotNull(liveState()) }
            before = liveBefore
            if (expected != liveBefore.getLong("revision")) return@withLock result("failed", "revision_conflict", "解析期间播放器状态已变化，请重新读取", liveBefore)
            fun comparable(state: JSONObject) = JSONObject().put("queue", state.optJSONArray("queue"))
                .put("current_track", state.opt("current_track")).put("mode", state.optString("mode"))
                .put("play_when_ready", state.optBoolean("play_when_ready")).toString()
            val baseline = comparable(liveBefore)
            var desiredQueue: List<String>? = null
            var desiredCurrent: String? = null
            var desiredIndex: Int? = null
            var desiredPlay: Boolean? = null
            var desiredPosition: Long? = null
            var desiredMode: String? = null
            val removalOwner = if (operation == "remove") PipoGraph.recommendationFeedbackLog.currentAccountKey() else null
            var removedTracks = emptyList<NativeTrack>()
            withContext(Dispatchers.Main.immediate) {
                val c = controller!!
                // Main-thread selection checks and writes are atomic relative to manual UI selection.
                if (!PlaybackSessionClock.isSelectionCurrent(expectedSelectionRevision)) throw SelectionChanged()
                if ((localPlaybackOnly || handoffNative) && ListenTogetherHost.isActive) {
                    throw InvalidOperation("shared_playback", "一起听期间无法控制本机播放")
                }
                if (expected != liveState()?.getLong("revision")) {
                    throw InvalidOperation("revision_conflict", "解析期间播放器状态已变化，请重新读取")
                }
                val ids = (0 until c.mediaItemCount).map { c.getMediaItemAt(it).mediaId }
                val requestedIds = arguments.optJSONArray("track_ids")?.let { arr -> List(arr.length()) { arr.optString(it) } }.orEmpty()
                val anchor = arguments.optString("anchor_id").takeIf { it.isNotBlank() }
                val anchorIndex = if (anchor != null) ids.indexOf(anchor) else c.currentMediaItemIndex
                if (operation in setOf("insert", "move") && anchor != null && ids.count { it == anchor } > 1) throw InvalidOperation("ambiguous_anchor", "锚点歌曲在队列中出现多次")
                if (operation == "move" && ids.distinct().size != ids.size) throw InvalidOperation("ambiguous_track_id", "队列包含重复标识，无法唯一移动歌曲")
                if (operation in setOf("insert", "move") && anchor != null && anchorIndex < 0) throw InvalidOperation("anchor_not_found", "指定锚点不在当前队列")
                if (operation in setOf("remove", "move") && (requestedIds.isEmpty() || requestedIds.distinct().size != requestedIds.size || requestedIds.any { id -> id !in ids })) {
                    throw InvalidOperation("track_not_found", "track_ids 必须是当前队列中存在且不重复的歌曲")
                }
                if (operation in setOf("move", "remove", "play") && requestedIds.any { id -> ids.count { it == id } > 1 }) throw InvalidOperation("ambiguous_track_id", "队列中歌曲标识重复，无法唯一定位")
                if (operation == "move" && (anchor ?: c.currentMediaItem?.mediaId) in requestedIds) throw InvalidOperation("invalid_anchor", "锚点不能包含在移动歌曲中")
                val targetId = arguments.optString("track_id").takeIf { it.isNotBlank() }
                if (operation == "play" && targetId != null && ids.count { it == targetId } > 1) throw InvalidOperation("ambiguous_track_id", "指定歌曲在队列中出现多次")
                if (operation == "play" && targetId != null && targetId !in ids) throw InvalidOperation("track_not_found", "指定歌曲不在队列")
                if (operation == "play" && ids.isEmpty()) throw InvalidOperation("empty_queue", "当前队列为空")
                if (operation == "seek" && (arguments.opt("position_ms") !is Number || arguments.getLong("position_ms") < 0L || ids.isEmpty())) throw InvalidOperation("invalid_position", "请提供非负 position_ms 且确保队列非空")
                if (operation == "seek" && c.duration > 0 && arguments.getLong("position_ms") > c.duration) throw InvalidOperation("invalid_position", "目标位置超过歌曲时长")
                val mode = arguments.optString("mode")
                if (operation == "set_mode" && mode !in setOf("sequential", "repeat_one", "repeat_all", "shuffle")) throw InvalidOperation("invalid_mode", "不支持的播放模式")
                val navigationIndex = when (operation) {
                    "next" -> c.nextMediaItemIndex
                    "previous" -> c.previousMediaItemIndex
                    else -> null
                }
                if (navigationIndex != null && navigationIndex !in ids.indices) throw InvalidOperation("queue_boundary", "没有可切换的曲目")
                markStarted(liveBefore)
                if (handoffNative) MixedPlayback.detach()
                PlaybackSessionClock.noteExternalPlayerMutation()
                when (operation) {
                    "insert", "append" -> {
                        val index = if (operation == "append") ids.size else (anchorIndex + 1).coerceIn(0, ids.size)
                        desiredQueue = ids.take(index) + playable.map { it.id } + ids.drop(index)
                        c.addMediaItems(index, playable.map { factory.toMediaItem(it) })
                        if (arguments.optBoolean("jump", false)) {
                            c.seekTo(index, 0L); c.prepare(); c.play()
                            desiredCurrent = playable.first().id; desiredPlay = true
                        }
                    }
                    "replace" -> {
                        val preserve = arguments.optBoolean("preserve_current") && c.currentMediaItem != null
                        val start = if (preserve) (c.currentMediaItemIndex + 1).coerceIn(0, ids.size) else 0
                        desiredQueue = ids.take(start) + playable.map { it.id }
                        if (preserve) c.replaceMediaItems(start, ids.size, playable.map { factory.toMediaItem(it) })
                        else {
                            c.setMediaItems(playable.map { factory.toMediaItem(it) }); c.prepare()
                            if (arguments.optBoolean("jump", true)) c.play() else c.pause()
                            desiredCurrent = playable.first().id; desiredPlay = arguments.optBoolean("jump", true)
                        }
                        BackgroundAgentContinuation.install(continuous, goal ?: MusicGoal())
                        if (continuous != null) {
                            c.shuffleModeEnabled = false
                            c.repeatMode = when {
                                continuous.repeatsCurrentTrack() -> Player.REPEAT_MODE_ONE
                                continuous.startsAutomatically() -> Player.REPEAT_MODE_ALL
                                else -> Player.REPEAT_MODE_OFF
                            }
                            desiredMode = when (c.repeatMode) { Player.REPEAT_MODE_ONE -> "repeat_one"; Player.REPEAT_MODE_ALL -> "ai_radio"; else -> "sequential" }
                        } else if (!legacy || playable.all { it.studioPlayback != null }) {
                            c.shuffleModeEnabled = false
                            c.repeatMode = Player.REPEAT_MODE_OFF
                            desiredMode = "sequential"
                        }
                        PipoGraph.lastPlayback.setContinuation(continuous?.snapshot())
                    }
                    "remove" -> {
                        desiredQueue = ids.filterNot { it in requestedIds }
                        val indices = ids.indices.reversed().filter { ids[it] in requestedIds }
                        removedTracks = indices.map { c.getMediaItemAt(it).nativeTrack() }
                        removedTracks.forEach(BackgroundAgentContinuation::onManualRemoval)
                        indices.forEach(c::removeMediaItem)
                    }
                    "move" -> {
                        desiredCurrent = c.currentMediaItem?.mediaId
                        desiredPosition = c.currentPosition
                        val remaining = ids.filterNot { it in requestedIds }
                        val effectiveAnchor = anchor ?: c.currentMediaItem?.mediaId
                        val index = (remaining.indexOf(effectiveAnchor) + 1).coerceIn(0, remaining.size)
                        desiredQueue = remaining.take(index) + requestedIds + remaining.drop(index)
                        desiredQueue!!.forEachIndexed { target, id ->
                            val from = (0 until c.mediaItemCount).first { c.getMediaItemAt(it).mediaId == id }
                            if (from != target) c.moveMediaItem(from, target)
                        }
                    }
                    "play" -> {
                        if (targetId != null) { c.seekTo(ids.indexOf(targetId), 0L); desiredCurrent = targetId }
                        c.prepare(); c.play(); desiredPlay = true
                    }
                    "next", "previous" -> {
                        desiredIndex = navigationIndex
                        c.seekTo(navigationIndex!!, 0L); c.prepare()
                        desiredPlay = arguments.optBoolean("jump", true)
                        if (desiredPlay == true) c.play() else c.pause()
                    }
                    "pause" -> { c.pause(); desiredPlay = false }
                    "seek" -> { desiredPosition = arguments.getLong("position_ms"); c.seekTo(desiredPosition!!) }
                    "set_mode" -> {
                        BackgroundAgentContinuation.install(null, MusicGoal())
                        PipoGraph.lastPlayback.setContinuation(null)
                        c.shuffleModeEnabled = mode == "shuffle"
                        c.repeatMode = when (mode) { "repeat_one" -> Player.REPEAT_MODE_ONE; "repeat_all", "shuffle" -> Player.REPEAT_MODE_ALL; else -> Player.REPEAT_MODE_OFF }
                        desiredMode = mode
                    }
                }
                PlaybackSessionClock.bump("agent_tool_$operation")
            }
            // A fresh connection reads the service timeline rather than the issuing controller's
            // optimistic masking state. Commands and connection are processed on the service looper.
            withContext(Dispatchers.Main.immediate) { controller!!.release() }
            controller = null
            controller = connect()
            var actual = withContext(Dispatchers.Main.immediate) { snapshot(controller!!) }
            fun matches(state: JSONObject): Boolean {
                val actualIds = state.getJSONArray("queue").let { arr -> List(arr.length()) { arr.getJSONObject(it).getString("id") } }
                // 短队列可能在读回前已自动补歌，只允许目标队列完整、有序地出现在开头。
                val queueMatches = desiredQueue?.let { expected ->
                    if (desiredMode == "ai_radio" && BackgroundAgentContinuation.currentSource() === continuous) {
                        actualIds.take(expected.size) == expected
                    } else actualIds == expected
                } ?: true
                return queueMatches &&
                    (desiredCurrent == null || state.optJSONObject("current_track")?.optString("id") == desiredCurrent) &&
                    (desiredIndex == null || state.optInt("current_index") == desiredIndex) &&
                    (desiredPlay == null || state.optBoolean("play_when_ready") == desiredPlay) &&
                    (desiredMode == null || state.optString("mode") == desiredMode) &&
                    (desiredPosition == null || kotlin.math.abs(state.optLong("position_ms") - desiredPosition!!) <= 1_500L)
            }
            val confirmed = withContext(Dispatchers.Main.immediate) {
                withTimeoutOrNull(3_000L) {
                    while (!matches(actual)) { delay(40L); actual = snapshot(controller!!) }
                    true
                } == true
            }
            if (removalOwner != null) {
                // 续播可能已追加歌曲，逐首按读回结果确认移除，移动或整批换歌不算。
                val queue = actual.getJSONArray("queue")
                val remaining = (0 until queue.length()).mapTo(HashSet()) { queue.getJSONObject(it).getString("id") }
                runCatching {
                    PipoGraph.recommendationFeedbackLog.recordRemovals(removedTracks.filterNot { it.id in remaining }, removalOwner)
                }
            }
            val status = if (confirmed) "applied" else if (comparable(actual) != baseline) "partial" else "failed"
            val currentTitle = actual.optJSONObject("current_track")?.optString("title")?.takeIf { it.isNotBlank() && it != "null" }
            val successMessage = when {
                desiredPlay == true && operation in setOf("play", "next", "previous", "insert", "append", "replace") ->
                    currentTitle?.let { "已开始播放《$it》" } ?: "已开始播放"
                operation == "pause" -> "已暂停播放"
                operation == "seek" -> "已调整播放进度"
                operation == "set_mode" -> "已切换为" + when (actual.optString("mode")) {
                    "repeat_one" -> "单曲循环"
                    "repeat_all" -> "列表循环"
                    "shuffle" -> "随机播放"
                    else -> "顺序播放"
                }
                operation == "next" -> "已切到下一首并暂停"
                operation == "previous" -> "已切到上一首并暂停"
                operation == "replace" && desiredPlay == false -> "播放队列已更新，当前已暂停"
                operation == "insert" -> "歌曲已加入播放队列"
                operation == "append" -> "歌曲已加入队尾"
                operation == "remove" -> "指定歌曲已从播放队列移除"
                operation == "move" -> "歌曲在播放队列中的位置已调整"
                else -> "播放队列已更新"
            }
            val receipt = result(status, if (confirmed) "" else "player_state_mismatch", if (confirmed) successMessage else "播放器读回结果未完全符合操作要求", actual)
                .put("applied_tracks", JSONArray().also { arr ->
                    if (confirmed) {
                        val actualQueue = actual.getJSONArray("queue")
                        playable.forEach { track ->
                            (0 until actualQueue.length()).map { actualQueue.getJSONObject(it) }
                                .firstOrNull { it.optString("id") == track.id }?.let { arr.put(it) }
                        }
                    }
                })
            withContext(Dispatchers.Main.immediate) {
                val c = controller!!
                // save 会立刻捕获元数据。先写本次真实模式，避免重启后套用上个队列的模式。
                if (desiredMode != null) {
                    val mode = when (actual.optString("mode")) {
                        "ai_radio" -> PlaybackQueueMode.AiRadio
                        "repeat_one" -> PlaybackQueueMode.SingleLoop
                        "shuffle" -> PlaybackQueueMode.ShufflePlay
                        "repeat_all" -> PlaybackQueueMode.PlaylistLoop
                        else -> PlaybackQueueMode.OrderOnce
                    }
                    PipoGraph.lastPlayback.setPlaybackMode(mode.name)
                }
                PipoGraph.lastPlayback.save(readQueue(c), c.currentMediaItemIndex, c.currentPosition)
            }
            complete(receipt, actual)
        } catch (cancelled: CancellationException) {
            // Preserve started as uncertain; a resumed task must read back rather than replay.
            throw cancelled
        } catch (error: Exception) {
            val actual = withContext(NonCancellable + Dispatchers.Main.immediate) {
                runCatching { liveState() }.getOrNull()
            } ?: before
            when (error) {
                is SelectionChanged -> result("cancelled", "playback_selection_changed", "已保留你手动选择的播放内容", actual)
                is InvalidOperation -> result(if (started) "unknown" else "failed", error.code, error.message.orEmpty(), actual)
                else -> result(if (started) "unknown" else "failed", if (started) "operation_outcome_unknown" else "player_unavailable", "播放器操作未确认完成，请读取状态后核对", actual)
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                apple?.stop()
                controller?.release()
            }
        }
    }

    private fun queueIds(state: JSONObject): List<String> {
        val rows = state.getJSONArray("queue")
        return List(rows.length()) { rows.getJSONObject(it).getString("id") }
    }

    private fun requireAppleAccess(state: JSONObject) {
        if (!state.optBoolean("installed")) throw InvalidOperation("apple_not_installed", "请安装并登录 Apple Music")
        if (!state.optBoolean("notification_access")) {
            throw InvalidOperation("notification_access_required", "请在 Pipo 设置的 Apple Music 页面开启通知使用权")
        }
    }

    private fun validateMixedCommand(operation: String, arguments: JSONObject, state: JSONObject) {
        val ids = queueIds(state)
        val current = state.optJSONObject("current_track")?.optString("id")
        val anchor = arguments.optString("anchor_id").takeIf(String::isNotBlank)
        if (operation in setOf("insert", "move") && anchor != null) {
            if (anchor !in ids) throw InvalidOperation("anchor_not_found", "指定锚点不在当前队列")
            if (ids.count { it == anchor } > 1) throw InvalidOperation("ambiguous_anchor", "锚点歌曲在队列中出现多次")
        }
        if (operation in setOf("remove", "move")) {
            val targets = arguments.optJSONArray("track_ids")
            val requested = targets?.let { rows -> List(rows.length()) { rows.optString(it) } }.orEmpty()
            if (requested.isEmpty() || requested.distinct().size != requested.size || requested.any { it !in ids }) {
                throw InvalidOperation("track_not_found", "track_ids 必须是当前队列中存在且不重复的歌曲")
            }
            if (requested.any { id -> ids.count { it == id } > 1 }) {
                throw InvalidOperation("ambiguous_track_id", "队列中歌曲标识重复，无法唯一定位")
            }
            if (current in requested) {
                throw InvalidOperation("current_track_required", "混合队列中无法移动或移除当前歌曲")
            }
            if (operation == "move" && (anchor ?: current) in requested) {
                throw InvalidOperation("invalid_anchor", "锚点不能包含在移动歌曲中")
            }
        }
        if (operation == "play") {
            if (ids.isEmpty()) throw InvalidOperation("empty_queue", "当前队列为空")
            val target = arguments.optString("track_id").takeIf(String::isNotBlank)
            if (target != null && target !in ids) throw InvalidOperation("track_not_found", "指定歌曲不在队列")
            if (target != null && ids.count { it == target } > 1) throw InvalidOperation("ambiguous_track_id", "指定歌曲在队列中出现多次")
        }
        if (operation == "seek") {
            val position = (arguments.opt("position_ms") as? Number)?.toLong()
            val duration = state.optLong("duration_ms")
            if (position == null || position < 0L || ids.isEmpty() || duration > 0L && position > duration) {
                throw InvalidOperation("invalid_position", "请提供曲目时长内的非负 position_ms")
            }
        }
        if ((operation == "next" && !state.optBoolean("can_next")) ||
            (operation == "previous" && !state.optBoolean("can_previous"))) {
            throw InvalidOperation("queue_boundary", "没有可切换的曲目")
        }
        if (operation == "set_mode" &&
            arguments.optString("mode") !in setOf("sequential", "repeat_one", "repeat_all", "shuffle", "ai_radio")) {
            throw InvalidOperation("invalid_mode", "不支持的播放模式")
        }
    }

    private fun mixedSuccessMessage(operation: String, arguments: JSONObject, state: JSONObject, startedQueue: Boolean): String {
        val title = state.optJSONObject("current_track")?.optString("title")?.takeIf(String::isNotBlank)
        val startsPlayback = when (operation) {
            "play" -> true
            "next", "previous" -> arguments.optBoolean("jump", true)
            "replace" -> startedQueue && arguments.optBoolean("jump", true)
            "insert", "append" -> arguments.optBoolean("jump", false)
            else -> false
        }
        if (startsPlayback) return title?.let { "已开始播放《$it》" } ?: "已开始播放"
        return when (operation) {
            "pause" -> "已暂停播放"
            "seek" -> "已调整播放进度"
            "set_mode" -> "已更新播放模式"
            "next" -> "已切到下一首并暂停"
            "previous" -> "已切到上一首并暂停"
            "insert" -> "歌曲已加入播放队列"
            "append" -> "歌曲已加入队尾"
            "remove" -> "指定歌曲已从播放队列移除"
            "move" -> "歌曲在播放队列中的位置已调整"
            else -> "播放队列已更新"
        }
    }

    private suspend fun connect(): MediaController = withContext(Dispatchers.Main.immediate) {
        withTimeoutOrNull(8_000L) {
            suspendCancellableCoroutine { continuation ->
                val future = MediaController.Builder(context, SessionToken(context, ComponentName(context, PipoPlaybackService::class.java))).buildAsync()
                future.addListener({
                    if (continuation.isActive) {
                        try { continuation.resume(future.get()) { _, value, _ ->
                            android.os.Handler(android.os.Looper.getMainLooper()).post { value.release() }
                        } }
                        catch (error: Exception) { if (continuation.isActive) continuation.resumeWithException(error) }
                    } else android.os.Handler(android.os.Looper.getMainLooper()).post { MediaController.releaseFuture(future) }
                }, MoreExecutors.directExecutor())
                continuation.invokeOnCancellation {
                    android.os.Handler(android.os.Looper.getMainLooper()).post { MediaController.releaseFuture(future) }
                }
            }
        } ?: throw IllegalStateException("media_controller_connect_timeout")
    }

    private fun readQueue(player: Player): List<NativeTrack> = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).nativeTrack() }

    private fun snapshot(player: Player): JSONObject {
        val queue = readQueue(player)
        val mode = when {
            player.shuffleModeEnabled -> "shuffle"
            player.repeatMode == Player.REPEAT_MODE_ONE -> "repeat_one"
            player.repeatMode != Player.REPEAT_MODE_ALL -> "sequential"
            BackgroundAgentContinuation.playbackMode() == PlaybackQueueMode.AiRadio -> "ai_radio"
            else -> "repeat_all"
        }
        val current = player.currentMediaItem?.nativeTrack()
        val signature = JSONObject().put("ids", JSONArray(queue.map { it.id })).put("current", current?.id)
            .put("mode", mode).put("play", player.playWhenReady).toString()
        return JSONObject().put("queue", JSONArray().also { arr -> queue.forEach { arr.put(NativeTrackJson.encode(it, includeStreamUrl = false)) } })
            .put("current_track", current?.let { NativeTrackJson.encode(it, includeStreamUrl = false) } ?: JSONObject.NULL)
            .put("position_ms", player.currentPosition.coerceAtLeast(0L)).put("duration_ms", player.duration.coerceAtLeast(0L))
            .put("current_index", player.currentMediaItemIndex).put("session_id", PlaybackSessionClock.sessionId).put("isPlaying", player.isPlaying)
            .put("play_when_ready", player.playWhenReady).put("mode", mode)
            .put("observed_at_ms", System.currentTimeMillis()).put("observation_source", "live_media_controller")
            .put("media_id", current?.id ?: JSONObject.NULL)
            .put("mixtape", app.pipo.nativeapp.data.studio.StudioPlaybackSlice.resultId(current?.id)?.let { id ->
                JSONObject().put("result_id", id).put("chapter", current?.studioPlayback?.json() ?: JSONObject.NULL)
                    .put("mix_position_ms", player.currentPosition.coerceAtLeast(0L) + (current?.studioPlayback?.startMs ?: 0L))
            } ?: JSONObject.NULL)
            .put("playback_state", when (player.playbackState) {
                Player.STATE_BUFFERING -> "buffering"; Player.STATE_READY -> "ready"
                Player.STATE_ENDED -> "ended"; else -> "idle"
            })
            .put("is_loading", player.isLoading).put("buffered_position_ms", player.bufferedPosition.coerceAtLeast(0L))
            .put("playback_speed", player.playbackParameters.speed).put("volume", player.volume)
            .put("playback_error", player.playerError?.let { JSONObject().put("code", it.errorCode).put("name", it.errorCodeName) } ?: JSONObject.NULL)
            .put("presentation", PlayerPresentationState.snapshot(current?.id))
            .put("revision", PlaybackSessionClock.observePlayerState(signature))
    }

    private fun MediaItem.nativeTrack(): NativeTrack {
        val source = PlayerMediaFactory.sourceRefFrom(mediaMetadata)
        return NativeTrack(
            id = mediaId, neteaseId = source?.neteaseId ?: mediaId.toLongOrNull(),
            title = mediaMetadata.title?.toString().orEmpty(), artist = mediaMetadata.artist?.toString().orEmpty(),
            album = mediaMetadata.albumTitle?.toString().orEmpty(),
            streamUrl = localConfiguration?.uri?.toString() ?: PlayerMediaFactory.studioFileUriFrom(mediaMetadata).orEmpty(),
            artworkUrl = mediaMetadata.artworkUri?.toString(),
            durationMs = mediaMetadata.extras?.getLong(PlayerMediaFactory.SOURCE_DURATION_MS_EXTRA, 0L) ?: 0L,
            sourceRef = source,
            studioPlayback = PlayerMediaFactory.studioSliceFrom(mediaMetadata),
        )
    }

    private fun canonical(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(prefix = "{", postfix = "}") { key ->
            JSONObject.quote(key) + ":" + canonical(value.opt(key))
        }
        is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]") { canonical(value.opt(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }

    private class InvalidOperation(val code: String, message: String) : IllegalArgumentException(message)
    private class SelectionChanged : IllegalStateException()

    companion object {
        private val operationMutex = Mutex()
        private const val RECEIPTS_PREFS = "agent_playback_operations"
        private val taskOperationKey = Regex("^operation:([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}):.+$")

        /** Recover legacy card identity only from a uniquely confirmed, task-owned replacement. */
        suspend fun confirmedReplacementTrackIds(context: Context, taskId: String): List<String>? = operationMutex.withLock {
            val prefs = context.applicationContext.getSharedPreferences(RECEIPTS_PREFS, Context.MODE_PRIVATE)
            fun ids(rows: JSONArray?): List<String> = rows?.let { array ->
                (0 until array.length()).map { array.optJSONObject(it)?.optString("id").orEmpty() }
                    .takeIf { it.isNotEmpty() && it.all(String::isNotBlank) }
            }.orEmpty()
            prefs.all.mapNotNull { (key, encoded) ->
                if (taskOperationKey.matchEntire(key)?.groupValues?.get(1)?.equals(taskId, ignoreCase = true) != true ||
                    encoded !is String) return@mapNotNull null
                runCatching {
                    val row = JSONObject(encoded)
                    val request = JSONObject(row.getString("request_identity"))
                    val receipt = row.getJSONObject("receipt")
                    val requested = ids(request.optJSONArray("tracks"))
                    requested.takeIf { row.optString("phase") == "completed" && request.optString("operation") == "replace" &&
                        receipt.optString("status") == "applied" && requested.isNotEmpty() &&
                        requested == ids(receipt.optJSONObject("state")?.optJSONArray("queue")) }
                }.getOrNull()
            }.distinct().singleOrNull()
        }

        suspend fun pruneExpiredReceipts(context: Context, protectedTaskIds: Set<String>, nowMs: Long): Int = operationMutex.withLock {
            val prefs = context.applicationContext.getSharedPreferences(RECEIPTS_PREFS, Context.MODE_PRIVATE)
            val protectedOwners = protectedTaskIds.mapTo(HashSet()) { it.lowercase() }
            val editor = prefs.edit()
            var changed = false
            var removed = 0
            prefs.all.forEach { (key, encoded) ->
                if (!key.startsWith("operation:") || encoded !is String) return@forEach
                val row = runCatching { JSONObject(encoded) }.getOrNull() ?: return@forEach
                val updatedAtMs = row.optLong("updated_at_ms")
                if (row.optLong("created_at_ms") <= 0L || updatedAtMs <= 0L) {
                    if (row.optLong("created_at_ms") <= 0L) row.put("created_at_ms", nowMs)
                    if (updatedAtMs <= 0L) row.put("updated_at_ms", nowMs)
                    editor.putString(key, row.toString())
                    changed = true
                    return@forEach
                }
                val owner = taskOperationKey.matchEntire(key)?.groupValues?.get(1) ?: return@forEach
                // The operation namespace belongs to a task that no longer exists. It cannot
                // be replayed by a new task; uncertain receipts only protect live recovery.
                if (owner.lowercase() in protectedOwners || row.optString("phase") !in setOf("started", "completed")) return@forEach
                if (AgentRetentionPolicy.expired(maxOf(row.optLong("created_at_ms"), updatedAtMs), nowMs, AgentRetentionPolicy.terminalRecordAgeMs)) {
                    editor.remove(key)
                    changed = true
                    removed++
                }
            }
            if (changed) check(editor.commit()) { "playback_receipt_maintenance_persist_failed" }
            removed
        }

        fun legacyResult(actionId: String, type: String, receipt: JSONObject, inserted: Boolean = false): ActionExecutionResult {
            val state = receipt.optJSONObject("state")
            val queue = state?.optJSONArray("queue")?.let { arr -> List(arr.length()) { NativeTrackJson.decode(arr.getJSONObject(it)) }.filterNotNull() }.orEmpty()
            val current = state?.optJSONObject("current_track")?.let { NativeTrackJson.decode(it) }
            val affected = receipt.optJSONArray("applied_tracks")?.let { arr ->
                List(arr.length()) { NativeTrackJson.decode(arr.getJSONObject(it)) }.filterNotNull()
            }.orEmpty()
            return ActionExecutionResult(
                actionId, type, receipt.optBoolean("ok"), receipt.optString("message"),
                tracks = if (type == "skip" && receipt.optBoolean("ok")) listOfNotNull(current) else affected, acceptedByPlayer = receipt.optBoolean("ok"), actuallyStarted = receipt.optBoolean("actually_started"),
                currentTrack = current, queueSnapshot = queue, insert = inserted, insertedTrack = affected.firstOrNull().takeIf { inserted && receipt.optBoolean("ok") },
                errorMessage = receipt.optString("error_code").takeIf { it.isNotBlank() },
            )
        }
    }
}
