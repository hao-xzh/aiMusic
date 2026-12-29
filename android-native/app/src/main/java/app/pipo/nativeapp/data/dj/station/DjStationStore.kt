package app.pipo.nativeapp.data.dj.station

import android.content.Context
import android.util.AtomicFile
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.dj.DjMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * DJ 电台的唯一持久 owner：`filesDir/dj/stations.json`，进程内 StateFlow 供 UI 和播放服务读。
 * 写入很小（十几个电台的曲目与接缝计划），直接同步落盘；文件损坏时从空列表开始。
 */
class DjStationStore(context: Context) {
    private val audioRoot = File(context.applicationContext.filesDir, "dj/stems").canonicalFile
    private val file = AtomicFile(File(File(context.applicationContext.filesDir, "dj"), "stations.json"))
    private val lock = Any()
    private val state = MutableStateFlow(load())
    val stations: StateFlow<List<DjStation>> = state.asStateFlow()

    fun all(): List<DjStation> = state.value

    fun byId(id: String): DjStation? = state.value.firstOrNull { it.id == id }

    /** 冻结的接缝计划：播放服务按电台 + 歌对查。 */
    fun boundary(stationId: String, pairKey: String): DjBoundaryPlan? = byId(stationId)?.boundary(pairKey)

    fun upsert(station: DjStation) = synchronized(lock) {
        val list = state.value.toMutableList()
        val index = list.indexOfFirst { it.id == station.id }
        val durable = audioTimestamp(list.getOrNull(index), station)
        if (index >= 0) list[index] = durable else list.add(0, durable)
        commit(list)
    }

    fun update(id: String, transform: (DjStation) -> DjStation): DjStation? = synchronized(lock) {
        val list = state.value.toMutableList()
        val index = list.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized null
        val next = audioTimestamp(list[index], transform(list[index]))
        list[index] = next
        commit(list)
        next
    }

    internal fun openChatWorkbench(station: DjStation): Boolean = synchronized(lock) {
        if (!station.isChatMix || !station.chatWorkbench || station.status != DjStationStatus.Planned ||
            station.chatRequest == null || byId(station.id) != null
        ) return false
        val list = retained(listOf(station) + state.value)
        if (station !in list || !persist(list, confirm = true)) return false
        state.value = list
        true
    }

    internal fun updateChatWorkbenchRequest(id: String, request: DjChatMixRequest): DjStation? = synchronized(lock) {
        val list = state.value.toMutableList()
        val index = list.indexOfFirst { it.id == id }
        val station = list.getOrNull(index) ?: return null
        if (!station.isChatMix || !station.chatWorkbench || station.status == DjStationStatus.Ready) return null
        val updated = station.copy(chatRequest = request)
        list[index] = updated
        if (!persist(list, confirm = true)) return null
        state.value = list
        updated
    }

    internal fun publishChatWorkbench(expected: DjStation, ready: DjStation): Boolean = synchronized(lock) {
        val list = state.value.toMutableList()
        val index = list.indexOfFirst { it === expected }
        if (index < 0 || !expected.isChatMix || !expected.chatWorkbench || expected.status == DjStationStatus.Ready ||
            ready.id != expected.id || ready.sceneKey != expected.sceneKey || !ready.chatWorkbench ||
            ready.status != DjStationStatus.Ready || !ready.hasPlayablePlan
        ) return false
        list[index] = ready
        if (!persist(list, confirm = true)) return false
        state.value = list
        true
    }

    /** Called after coordinator quarantine; idempotent across retention-journal recovery. */
    internal fun expireGeneratedAudio(id: String, builtAtMs: Long): Boolean = synchronized(lock) {
        val station = byId(id) ?: return@synchronized true
        if (station.status != DjStationStatus.Ready || station.chatWorkbench || station.builtAtMs != builtAtMs) return@synchronized false
        val remaining = state.value.filterNot { it.id == id }
        if (!persist(remaining, confirm = true)) return@synchronized false
        state.value = remaining
        true
    }

    fun remove(id: String) = synchronized(lock) {
        val list = state.value.filterNot { it.id == id }
        if (list.size != state.value.size) commit(list)
    }

    fun removeWhere(predicate: (DjStation) -> Boolean) = synchronized(lock) {
        val list = state.value.filterNot(predicate)
        if (list.size != state.value.size) commit(list)
    }

    private fun commit(list: List<DjStation>) {
        val unrecorded = state.value.filter { !preserveAudioOwner(it) }
        val trimmed = retained(list + unrecorded.filter { old -> list.none { it.id == old.id } })
        state.value = trimmed
        persist(trimmed)
    }

    private fun retained(list: List<DjStation>): List<DjStation> {
        // 最新的在前；只保留最近几天的电台，旧的连同占位（Planned/Failed）一起淘汰。
        val sorted = list.sortedByDescending { it.createdAtMs }
        val retainedChatIds = sorted.asSequence().filter { it.isChatMix }.take(MAX_CHAT_MIXES).map { it.id }.toSet()
        val retainedStationIds = sorted.asSequence().filterNot { it.isChatMix }.take(MAX_STATIONS).map { it.id }.toSet()
        val playingId = DjMode.current()?.stationId
        return sorted.filter { station -> station.id in retainedChatIds || station.id in retainedStationIds ||
            station.id == playingId || station.chatWorkbench ||
            station.status in setOf(DjStationStatus.Planned, DjStationStatus.Building, DjStationStatus.Verified, DjStationStatus.Named) ||
            !preserveAudioOwner(station) }
    }

    private fun persist(list: List<DjStation>, confirm: Boolean = false): Boolean {
        return try {
            // A failed sidecar write keeps the station row through retained(); it must not
            // prevent unrelated project/list metadata from remaining durable.
            list.forEach { preserveAudioOwner(it) }
            val bytes = JSONArray().also { array -> list.forEach { array.put(it.toJson()) } }.toString().toByteArray()
            val stream = file.startWrite()
            try {
                stream.write(bytes)
                file.finishWrite(stream)
            } catch (error: Exception) {
                file.failWrite(stream)
                throw error
            }
            !confirm || file.readFully().contentEquals(bytes)
        } catch (error: Exception) {
            DiagnosticsLogStore.record(
                area = "dj",
                event = "dj_station_store_write_failed",
                fields = mapOf("errorType" to error::class.java.simpleName, "message" to error.message?.take(160)),
            )
            false
        }
    }

    private fun audioTimestamp(previous: DjStation?, next: DjStation): DjStation {
        if (next.status != DjStationStatus.Ready) return next
        val changed = previous != null && (previous.status != DjStationStatus.Ready || stemPaths(previous) != stemPaths(next))
        return if (changed) next.copy(builtAtMs = System.currentTimeMillis()) else next
    }

    private fun stemPaths(station: DjStation): List<String> = station.boundaries.flatMap {
        it.outgoingStem?.paths().orEmpty() + it.incomingStem?.paths().orEmpty()
    }.distinct().sorted()

    /** Retain the owner independently of the capped station list; unknown files are never swept. */
    private fun preserveAudioOwner(station: DjStation): Boolean {
        if (station.status != DjStationStatus.Ready || station.chatWorkbench) return true
        val finished = station.builtAtMs?.takeIf { it > 0L } ?: return true
        val directory = File(audioRoot, station.id).absoluteFile
        val paths = stemPaths(station)
        if (paths.isEmpty() || !directory.isDirectory) return true
        if (directory.canonicalFile != directory || !directory.toPath().startsWith(audioRoot.toPath()) || paths.any {
                val path = File(it).absoluteFile
                path.canonicalFile != path || !path.toPath().startsWith(directory.toPath())
            }) return false
        return try {
            val relative = JSONArray(paths.map { File(it).relativeTo(directory).invariantSeparatorsPath })
            val value = JSONObject().put("version", 1).put("station_id", station.id).put("built_at_ms", finished)
                .put("chat_workbench", station.chatWorkbench).put("owned_paths", relative)
            val owner = AtomicFile(File(directory, "retention-owner.json"))
            val old = runCatching { JSONObject(owner.openRead().bufferedReader().use { it.readText() }) }.getOrNull()
            if (old != null && old.optInt("version") == 1 && old.optString("station_id") == station.id && old.optLong("built_at_ms") == finished &&
                old.optBoolean("chat_workbench") == station.chatWorkbench && old.optJSONArray("owned_paths")?.toString() == relative.toString()) return true
            val output = owner.startWrite()
            try { output.write(value.toString().toByteArray(Charsets.UTF_8)); owner.finishWrite(output) }
            catch (error: Exception) { owner.failWrite(output); throw error }
            true
        } catch (_: Exception) { false }
    }

    private fun load(): List<DjStation> = try {
        val array = JSONArray(file.openRead().bufferedReader().use { it.readText() })
        (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let(DjStation::fromJson) }
            // 工作台可继续试混。其他电台由调度器决定是否重建上次中断的任务。
            .map { station ->
                when {
                    station.isChatMix && station.chatWorkbench -> station
                    station.isChatMix && station.status == DjStationStatus.Named && station.hasVerifiedPlan ->
                        station.copy(status = DjStationStatus.Ready, builtAtMs = System.currentTimeMillis(), progress = 1f, stage = "", error = null)
                    station.isChatMix && station.status in setOf(DjStationStatus.Building, DjStationStatus.Planned, DjStationStatus.Verified, DjStationStatus.Named) ->
                        station.copy(status = DjStationStatus.Failed, stage = "混音生成中断，可在对话里再试一次", error = "interrupted")
                    station.status == DjStationStatus.Building || station.status == DjStationStatus.Planned ->
                        station.copy(status = DjStationStatus.Failed, stage = "上次构建被中断", error = station.error ?: "interrupted")
                    else -> station
                }
            }
    } catch (_: Exception) {
        emptyList()
    }

    private companion object {
        const val MAX_STATIONS = 16
        const val MAX_CHAT_MIXES = 12
    }
}
