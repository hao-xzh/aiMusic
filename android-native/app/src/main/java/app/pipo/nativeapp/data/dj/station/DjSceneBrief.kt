package app.pipo.nativeapp.data.dj.station

import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.NativeTrackJson
import org.json.JSONArray
import org.json.JSONObject

/** AI 工作台与历史混音工程的稳定身份。 */
data class DjSceneSeed(val key: String) {
    internal val isChatMix: Boolean get() = key.startsWith("chat_mix_")
}

data class DjChatMixRequest(
    val scene: String,
    val artist: String?,
    val queries: List<String>,
    val tracks: List<NativeTrack>,
    val mixBrief: String = "",
    val allowTrimIntro: Boolean = true,
    val allowTrimOutro: Boolean = true,
    val goals: List<DjMixGoal> = emptyList(),
    val allowUnmixed: Boolean = true,
    val requestedTrackCount: Int? = null,
    val requiredTrackIds: List<String> = emptyList(),
) {
    internal fun toJson(): JSONObject = JSONObject()
        .put("scene", scene)
        .put("artist", artist ?: JSONObject.NULL)
        .put("queries", JSONArray(queries))
        .put("tracks", JSONArray().also { array ->
            tracks.forEach { array.put(NativeTrackJson.encode(it, includeStreamUrl = false)) }
        })
        .put("mixBrief", mixBrief)
        .put("allowTrimIntro", allowTrimIntro)
        .put("allowTrimOutro", allowTrimOutro)
        .put("goals", JSONArray(goals.map(DjMixGoal::toJson)))
        .put("allowUnmixed", allowUnmixed)
        .put("requestedTrackCount", requestedTrackCount)
        .put("requiredTrackIds", JSONArray(requiredTrackIds))

    companion object {
        internal fun fromJson(json: JSONObject): DjChatMixRequest? {
            val scene = json.optString("scene").takeIf { it.isNotBlank() } ?: return null
            val queries = json.optJSONArray("queries") ?: JSONArray()
            val tracks = json.optJSONArray("tracks") ?: JSONArray()
            return DjChatMixRequest(
                scene = scene,
                artist = json.optString("artist").takeIf { !json.isNull("artist") && it.isNotBlank() },
                queries = (0 until queries.length()).mapNotNull { queries.optString(it).takeIf(String::isNotBlank) },
                tracks = (0 until tracks.length()).mapNotNull { tracks.optJSONObject(it)?.let { track ->
                    NativeTrackJson.decode(track, includeStreamUrl = false)
                } },
                mixBrief = json.optString("mixBrief"),
                allowTrimIntro = json.optBoolean("allowTrimIntro", true),
                allowTrimOutro = json.optBoolean("allowTrimOutro", true),
                goals = DjMixGoal.read(json.optJSONArray("goals")),
                // Old workbenches allowed a sequence with unedited transitions.
                allowUnmixed = json.optBoolean("allowUnmixed", true),
                requestedTrackCount = json.optInt("requestedTrackCount").takeIf { it > 0 },
                requiredTrackIds = json.optJSONArray("requiredTrackIds")?.let { ids ->
                    (0 until ids.length()).map { ids.getString(it) }
                }.orEmpty(),
            )
        }
    }
}

/** 制作要求与可核对的证据类型；听感要求不由技术指标自动判为通过。 */
data class DjMixGoal(val description: String, val evidence: String, val transitionIndex: Int? = null) {
    internal fun toJson(): JSONObject = JSONObject().put("description", description).put("evidence", evidence)
        .also { json -> transitionIndex?.let { json.put("transition_index", it) } }

    companion object {
        internal val evidenceTypes = listOf("generated_bridge", "preserve_intro", "preserve_outro", "all_transitions", "track_order", "qualitative")

        internal fun read(rows: JSONArray?): List<DjMixGoal> = (0 until (rows?.length() ?: 0).coerceAtMost(12))
            .mapNotNull { index ->
                val row = rows?.optJSONObject(index) ?: return@mapNotNull null
                val text = row.optString("description").trim().take(180)
                val evidence = row.optString("evidence")
                val target = row.opt("transition_index")
                if (target != null && (target !is Number || target.toDouble() % 1.0 != 0.0 || target.toInt() !in 0..78)) return@mapNotNull null
                if (text.isBlank() || evidence !in evidenceTypes) null else DjMixGoal(text, evidence, (target as? Number)?.toInt())
            }.distinct()
    }
}
