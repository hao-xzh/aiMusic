package app.pipo.nativeapp.mcp

import android.content.Context
import android.os.SystemClock
import app.pipo.nativeapp.data.HomeRecommendationStore
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate
import app.pipo.nativeapp.data.agent.memory.AgentLedgerStore
import app.pipo.nativeapp.data.agent.queue.AgentQueuePlanner
import app.pipo.nativeapp.data.agent.resolve.MusicResolver
import app.pipo.nativeapp.data.agent.runtime.AgentToolLoop
import app.pipo.nativeapp.data.agent.runtime.AgentToolOutputBudget
import app.pipo.nativeapp.data.agent.task.BackgroundAgentTaskGateway
import app.pipo.nativeapp.playback.PlaybackSessionClock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** One authenticated local connector. A fresh HTTP connection must not discard selected tracks. */
internal class McpAgentBridge(
    private val app: Context,
    private val scope: CoroutineScope,
    private val playerWrite: Mutex,
) {
    private val gateway = BackgroundAgentTaskGateway(app)
    private val serial = Mutex()
    private val slots = Semaphore(4)
    private val snapshotTools = setOf(
        "select_tracks", "commit_queue", "like_current", "like_track", "retry_favorite",
        "modify_playlist_current", "create_playlist_from_tracks", "get_mixtape_quality",
    )
    private val pending = ConcurrentHashMap<String, String>()
    private val completed = LinkedHashMap<String, String>()
    private var owner: String? = null
    private var session: AgentToolLoop.McpSession? = null
    private var lastUsed = 0L

    private fun currentOwner(): String {
        val qq = HomeRecommendationStore.qqAccountId(PipoGraph.music.qqTransport.connection.value)
        return HomeRecommendationStore.accountKey(PipoGraph.repository.account.value?.userId, qq) +
            ":" + PipoGraph.musicStudio.workspaceKey
    }

    private fun sessionFor(key: String): AgentToolLoop.McpSession {
        val now = SystemClock.elapsedRealtime()
        if (owner != key || now - lastUsed > 60 * 60_000L) {
            session = null
            completed.clear()
        }
        owner = key
        lastUsed = now
        return session ?: run {
            // Keep delivered Studio assets and failed favorites in a namespace separate from chat epochs.
            val epoch = (UUID.nameUUIDFromBytes("pipo-mcp:$key".toByteArray()).mostSignificantBits and Long.MAX_VALUE) or (1L shl 61)
            val repository = PipoGraph.repository
            val loop = AgentToolLoop(repository, AgentLedgerStore(app, forMcp = true),
                MusicResolver(repository), AgentQueuePlanner())
            loop.McpSession(epoch).also { session = it }
        }
    }

    suspend fun call(name: String, args: JSONObject): JSONObject {
        val key = currentOwner()
        val readId = if (name == "get_tool_result") args.optString("tool_call_id") else ""
        if (readId.isNotBlank() && pending[readId] == key) return running(readId)
        if (!slots.tryAcquire()) return failure("busy", "有任务正在处理，请稍后再试。")
        val callId = UUID.randomUUID().toString()
        val selection = PlaybackSessionClock.currentSelectionRevision()
        pending[callId] = key
        // The service owns a slow request after the HTTP reply. Disabling MCP cancels it.
        val task = scope.async {
            serial.withLock {
                if (currentOwner() != key) return@withLock changedOwner()
                val active = sessionFor(key)
                if (readId.isNotBlank() && !args.has("json_pointer") && !args.has("json_pointers") &&
                    !args.has("offset") && !args.has("limit") && !args.has("max_chars")) {
                    completed[readId]?.let { return@withLock JSONObject(it) }
                }
                val result = try {
                    val write = name in setOf("skip_current", "commit_queue", "play_studio_mixtape") ||
                        name == "playback_tool" && args.optString("operation") != "state"
                    suspend fun invoke(): JSONObject = AgentStorageGate.withUse {
                        gateway.withMcpExecutor(selection, name in snapshotTools) { executor, current, queue ->
                            if (currentOwner() != key) changedOwner()
                            else if (name in setOf("like_current", "modify_playlist_current") &&
                                !PlaybackSessionClock.isSelectionCurrent(selection)) {
                                failure("selection_changed", "当前歌曲已变化，请确认歌曲后再操作。")
                            }
                            else active.execute(callId, name, args, executor, current, queue, McpReceipt::external)
                        }
                    }
                    withTimeoutOrNull(15 * 60_000L) {
                        if (write) playerWrite.withLock { invoke() } else invoke()
                    } ?: failure("timeout", "处理超时，先检查当前状态，不要重复提交写操作。")
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    failure("cancelled", "本次操作已取消。")
                } catch (_: Exception) {
                    failure("tool_failed", "无法确认执行结果，请先检查当前状态。")
                }
                if (currentOwner() != key) return@withLock changedOwner()
                lastUsed = SystemClock.elapsedRealtime()
                if (readId.isBlank()) result.put("tool_call_id", callId)
                val json = result.toString()
                if (readId.isNotBlank() && json.toByteArray().size > AgentToolOutputBudget.MAX_RESULT_BYTES) {
                    return@withLock failure("result_page_too_large",
                        "请用 pipo_get_tool_result 和原 tool_call_id 分开读取各路径，或减小 limit。")
                        .put("tool_call_id", readId)
                }
                val response = if (readId.isBlank()) JSONObject(AgentToolOutputBudget.project(json, callId)) else result
                response.optJSONObject("_context_projection")?.put("read_tool", "pipo_get_tool_result")
                if (readId.isNotBlank()) response.optJSONArray("results")?.let { pages ->
                    for (i in 0 until pages.length()) {
                        pages.optJSONObject(i)?.optJSONObject("_context_projection")?.put("read_tool", "pipo_get_tool_result")
                    }
                }
                if (readId.isBlank()) {
                    completed[callId] = response.toString()
                    while (completed.size > 48) completed.remove(completed.keys.first())
                }
                response
            }
        }
        task.invokeOnCompletion {
            pending.remove(callId)
            slots.release()
        }
        return withTimeoutOrNull(6_000L) { task.await() } ?: running(readId.ifBlank { callId })
    }

    private fun running(id: String) = JSONObject().put("ok", true).put("status", "running")
        .put("tool_call_id", id).put("message", "仍在处理，请用 pipo_get_tool_result 查询此 tool_call_id，不要重复提交。")

    private fun changedOwner() = failure("account_changed", "音乐账号或制作工作区已切换，请重新查询。")

    private fun failure(code: String, message: String) = JSONObject().put("ok", false)
        .put("error", code).put("message", message)
}
