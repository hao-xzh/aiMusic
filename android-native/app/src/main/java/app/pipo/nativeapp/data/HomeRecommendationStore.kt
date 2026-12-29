package app.pipo.nativeapp.data

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Account-scoped home feed. Signed playback URLs are always resolved again. */
class HomeRecommendationStore(context: Context) {
    companion object {
        const val RANKING_POLICY_VERSION = 4

        fun accountKey(userId: Long?, qqId: String?): String =
            (userId?.toString() ?: "guest") + (qqId?.let { "-qq-$it" } ?: "")

        // QQ 资料刷新失败时，已验证的本地账号仍然有效，不能把曝光和缓存写到访客名下。
        fun qqAccountId(connection: MusicProviderConnection): String? =
            connection.account?.id ?: if (connection.error != null || !PipoGraph.music.accountsReady.value)
                PipoGraph.music.qqTransport.accountId else null
    }

    data class Snapshot(
        val tracks: List<NativeTrack> = emptyList(), val message: String = "", val refreshDay: String = "",
        val caption: String = "",
        val tasteRevision: Long = -1L,
        val catalogIds: Set<String> = emptySet(),
    )
    private val directory = context.applicationContext.filesDir
    private val mutex = Mutex()
    private fun file(accountKey: String) = AtomicFile(File(directory, "home-recommendations-${java.net.URLEncoder.encode(accountKey, "UTF-8")}.json"))

    suspend fun load(accountKey: String): Snapshot = mutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                val json = JSONObject(file(accountKey).openRead().bufferedReader().use { it.readText() })
                if (json.optInt("discoveryPolicyVersion") != 4) return@runCatching Snapshot()
                if (json.optInt("rankingPolicyVersion") != RANKING_POLICY_VERSION) return@runCatching Snapshot()
                val array = json.optJSONArray("tracks") ?: JSONArray()
                val tracks = (0 until array.length()).mapNotNull { index ->
                    val item = array.optJSONObject(index) ?: return@mapNotNull null
                    NativeTrackJson.decode(item)
                }
                val eligible = tracks.filterNot { FunctionalMusicFilter.isReligious(it) }
                val unchanged = eligible.size == array.length()
                Snapshot(
                    tracks = eligible,
                    message = if (unchanged) json.optString("message") else "",
                    refreshDay = json.optString("refreshDay"),
                    caption = if (unchanged) json.optString("caption") else "",
                    tasteRevision = json.optLong("tasteRevision", -1L),
                    catalogIds = json.optString("catalogIds").split(',').filter(String::isNotBlank).toSet(),
                )
            }.getOrDefault(Snapshot())
        }
    }

    suspend fun save(accountKey: String, snapshot: Snapshot) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val tracks = JSONArray()
            snapshot.tracks.takeLast(200).forEach { track ->
                tracks.put(NativeTrackJson.encode(track))
            }
            val bytes = JSONObject().put("discoveryPolicyVersion", 4).put("tracks", tracks).put("message", snapshot.message)
                .put("rankingPolicyVersion", RANKING_POLICY_VERSION)
                .put("catalogIds", snapshot.catalogIds.sorted().joinToString(","))
                .put("tasteRevision", snapshot.tasteRevision)
                .put("refreshDay", snapshot.refreshDay).put("caption", snapshot.caption).toString().toByteArray()
            val target = file(accountKey)
            val stream = target.startWrite()
            try { stream.write(bytes); target.finishWrite(stream) }
            catch (error: Exception) { target.failWrite(stream); throw error }
        }
    }
}
