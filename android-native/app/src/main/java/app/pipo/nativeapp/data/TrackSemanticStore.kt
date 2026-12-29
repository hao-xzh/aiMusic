package app.pipo.nativeapp.data

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * 单曲语义档案存储 —— 内存层 ConcurrentHashMap + 持久层 SharedPreferences JSON。
 *
 *   - put / get：跟 AudioFeaturesStore 同模式，每首歌单独成 entry
 *   - 上限 5000 条，FIFO 淘汰最旧的（按 updatedAtMs）
 *   - LLM 调用很贵，所以这层 cache 永远先查内存再查盘
 */
class TrackSemanticStore(context: Context) {
    private val app = context.applicationContext
    private val prefs by lazy { app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    private val memory = ConcurrentHashMap<String, TrackSemanticProfile>()

    private val loaded = CoroutineScope(SupervisorJob() + Dispatchers.IO).async {
        loadAll().forEach { (id, p) -> memory[id] = p }
    }

    /** 决策和写入前等待历史数据；同步读取仅提供已就绪的内存快照。 */
    suspend fun awaitLoaded() { loaded.await() }

    fun get(trackId: String): TrackSemanticProfile? = if (loaded.isCompleted) memory[trackId] else null

    fun getMany(trackIds: Collection<String>): Map<String, TrackSemanticProfile> {
        val out = LinkedHashMap<String, TrackSemanticProfile>(trackIds.size)
        if (!loaded.isCompleted) return out
        for (id in trackIds) memory[id]?.let { out[id] = it }
        return out
    }

    fun has(trackId: String): Boolean = loaded.isCompleted && memory.containsKey(trackId)

    suspend fun put(profile: TrackSemanticProfile) = putAll(listOf(profile))

    suspend fun putAll(profiles: Collection<TrackSemanticProfile>) {
        if (profiles.isEmpty()) return
        awaitLoaded()
        withContext(Dispatchers.IO) {
            synchronized(this@TrackSemanticStore) {
                profiles.forEach { memory[it.trackId] = it }
                val current = readJsonMap()
                profiles.forEach { current.put(it.trackId, encode(it)) }
                capAndWrite(current)
            }
        }
    }

    fun count(): Int = if (loaded.isCompleted) memory.size else 0

    private fun readJsonMap(): JSONObject {
        val raw = prefs.getString(KEY, null) ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject()
    }

    private fun capAndWrite(obj: JSONObject) {
        if (obj.length() > MAX_ENTRIES) {
            // 淘汰最旧的；只在超出时才触发
            val keys = obj.keys().asSequence().toList()
            val byAge = keys.sortedBy { obj.optJSONObject(it)?.optLong("updatedAtMs", 0L) ?: 0L }
            val drop = byAge.take(obj.length() - MAX_ENTRIES)
            drop.forEach { obj.remove(it) }
        }
        prefs.edit().putString(KEY, obj.toString()).apply()
    }

    private fun loadAll(): Map<String, TrackSemanticProfile> {
        val raw = prefs.getString(KEY, null) ?: return emptyMap()
        return try {
            val obj = JSONObject(raw)
            val out = mutableMapOf<String, TrackSemanticProfile>()
            obj.keys().forEach { k ->
                val o = obj.optJSONObject(k) ?: return@forEach
                decode(k, o)?.let { out[k] = it }
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun encode(p: TrackSemanticProfile): JSONObject = JSONObject().apply {
        put("v", p.version)
        put("title", p.title)
        put("artists", JSONArray(p.artists))
        p.album?.let { put("album", it) }
        p.year?.let { put("year", it) }
        put("language", p.language.key)
        put("languageConfidence", p.languageConfidence)
        put("region", p.region.key)
        put("regionConfidence", p.regionConfidence)
        put("genres", JSONArray(p.genres))
        put("subGenres", JSONArray(p.subGenres))
        put("styleAnchors", JSONArray(p.styleAnchors))
        put("moods", JSONArray(p.moods))
        put("scenes", JSONArray(p.scenes))
        put("textures", JSONArray(p.textures))
        put("energyWords", JSONArray(p.energyWords))
        put("tempoFeel", JSONArray(p.tempoFeel))
        put("vocalType", p.vocalType.key)
        put("vocalDelivery", JSONArray(p.vocalDelivery))
        p.decade?.let { put("decade", it) }
        p.bpm?.let { put("bpm", it) }
        p.energy?.let { put("energy", it) }
        put("negativeTags", JSONArray(p.negativeTags))
        put("summary", p.summary)
        put("embeddingText", p.embeddingText)
        put("confidence", p.confidence)
        put("sourceMetadata", p.sourceMetadata)
        put("sourceLyrics", p.sourceLyrics)
        put("sourceAudio", p.sourceAudio)
        put("sourceLlm", p.sourceLlm)
        put("updatedAtMs", p.updatedAtMs)
    }

    private fun decode(key: String, o: JSONObject): TrackSemanticProfile? = try {
        if (o.optInt("v", 0) != TRACK_SEMANTIC_VERSION) null
        else TrackSemanticProfile(
            trackId = key,
            version = o.optInt("v"),
            title = o.optString("title"),
            artists = jsonArrayToStringList(o.optJSONArray("artists")),
            album = o.optString("album").takeIf { it.isNotBlank() },
            year = if (o.has("year")) o.optInt("year") else null,
            language = TrackLanguage.from(o.optString("language")),
            languageConfidence = o.optDouble("languageConfidence", 0.5),
            region = TrackRegion.from(o.optString("region")),
            regionConfidence = o.optDouble("regionConfidence", 0.5),
            genres = jsonArrayToStringList(o.optJSONArray("genres")),
            subGenres = jsonArrayToStringList(o.optJSONArray("subGenres")),
            styleAnchors = jsonArrayToStringList(o.optJSONArray("styleAnchors")),
            moods = jsonArrayToStringList(o.optJSONArray("moods")),
            scenes = jsonArrayToStringList(o.optJSONArray("scenes")),
            textures = jsonArrayToStringList(o.optJSONArray("textures")),
            energyWords = jsonArrayToStringList(o.optJSONArray("energyWords")),
            tempoFeel = jsonArrayToStringList(o.optJSONArray("tempoFeel")),
            vocalType = VocalType.from(o.optString("vocalType")),
            vocalDelivery = jsonArrayToStringList(o.optJSONArray("vocalDelivery")),
            decade = o.optString("decade").takeIf { it.isNotBlank() },
            bpm = if (o.has("bpm")) o.optDouble("bpm") else null,
            energy = if (o.has("energy")) o.optDouble("energy") else null,
            negativeTags = jsonArrayToStringList(o.optJSONArray("negativeTags")),
            summary = o.optString("summary"),
            embeddingText = o.optString("embeddingText"),
            confidence = o.optDouble("confidence", 0.5),
            sourceMetadata = o.optBoolean("sourceMetadata", true),
            sourceLyrics = o.optBoolean("sourceLyrics", false),
            sourceAudio = o.optBoolean("sourceAudio", false),
            sourceLlm = o.optBoolean("sourceLlm", false),
            updatedAtMs = o.optLong("updatedAtMs", 0L),
        )
    } catch (_: Exception) { null }

    private fun jsonArrayToStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i).trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    companion object {
        private const val PREFS_NAME = "claudio_track_semantic"
        private const val KEY = "v1"
        private const val MAX_ENTRIES = 5000
    }
}
