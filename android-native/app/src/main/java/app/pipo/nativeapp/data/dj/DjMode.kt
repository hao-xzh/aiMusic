package app.pipo.nativeapp.data.dj

import android.content.Context
import android.content.SharedPreferences
import app.pipo.nativeapp.DiagnosticsLogStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * AI DJ 模式的会话状态：进程单例 + SharedPreferences 持久化。
 *
 * 只由 agent 工具 `set_dj_mode` 开关（手动切换歌单时退出）。Service 侧的 SmartAutoMixer、
 * DJ 续播源、补歌阈值都读这里，所以前台退出、Service 重建后 DJ 仍然生效。
 * DJ 是播放方式，不是曲风：这里的参数只描述语种配比、能量走向和可选的风格方向。
 */
object DjMode {
    /** 中文（国语+粤语）在整场里的目标占比；null = 不设配比，按口味来，中英文都可以。 */
    enum class LanguageMix(val key: String, val chineseShare: Float?) {
        Free("free", null),
        MostlyChinese("mostly_chinese", 0.7f),
        Balanced("balanced", 0.5f),
        MostlyEnglish("mostly_english", 0.3f),
        ChineseOnly("chinese_only", 1f),
        EnglishOnly("english_only", 0f);

        companion object {
            fun from(raw: String?): LanguageMix? = entries.firstOrNull { it.key == raw?.trim()?.lowercase() }
        }
    }

    enum class Energy(val key: String) {
        Chill("chill"),
        Steady("steady"),
        Build("build"),
        Peak("peak");

        companion object {
            fun from(raw: String?): Energy? = entries.firstOrNull { it.key == raw?.trim()?.lowercase() }
        }
    }

    data class Params(
        val languageMix: LanguageMix = LanguageMix.Free,
        val energy: Energy = Energy.Steady,
        /** 可选的风格/情绪方向（R&B、慵懒…）；永远不含 DJ、串烧、remix 这类播放方式词。 */
        val styleHints: List<String> = emptyList(),
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("languageMix", languageMix.key)
            .put("energy", energy.key)
            .put("styleHints", JSONArray(styleHints))

        companion object {
            fun fromJson(obj: JSONObject?): Params {
                if (obj == null) return Params()
                val hints = obj.optJSONArray("styleHints")
                return Params(
                    languageMix = LanguageMix.from(obj.optString("languageMix")) ?: LanguageMix.Free,
                    energy = Energy.from(obj.optString("energy")) ?: Energy.Steady,
                    styleHints = buildList {
                        for (i in 0 until (hints?.length() ?: 0)) {
                            hints?.optString(i)?.takeIf { it.isNotBlank() }?.let(::add)
                        }
                    },
                )
            }
        }
    }

    data class Session(
        val id: String,
        val startedAtMs: Long,
        val params: Params,
        /** 正在播的 DJ 电台（串烧）；有值时接缝优先采用电台里冻结的计划。null = 对话里开的 DJ。 */
        val stationId: String? = null,
    )

    private val sessionState = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = sessionState.asStateFlow()

    /** 每次开、关、调参都 +1：规划器缓存和续播源据此作废旧计划。 */
    @Volatile
    private var revision = 0L
    private var prefs: SharedPreferences? = null

    @Synchronized
    fun installContext(context: Context) {
        if (prefs != null) return
        val store = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = store
        val restored = runCatching {
            store.getString(KEY_SESSION, null)?.let { raw ->
                val obj = JSONObject(raw)
                Session(
                    id = obj.getString("id"),
                    startedAtMs = obj.getLong("startedAtMs"),
                    params = Params.fromJson(obj.optJSONObject("params")),
                    stationId = obj.optString("stationId").takeIf { it.isNotBlank() && it != "null" },
                )
            }
        }.getOrNull()
        if (restored != null) {
            sessionState.value = restored
            revision += 1
            DiagnosticsLogStore.record(
                area = "dj",
                event = "dj_session_restored",
                fields = mapOf("djSession" to restored.id) + paramFields(restored.params),
            )
        }
    }

    fun current(): Session? = sessionState.value

    fun isActive(): Boolean = sessionState.value != null

    fun revision(): Long = revision

    /** 开启或调整：已在 DJ 中时沿用会话 id，只替换参数；[stationId] 有值时切到那个电台的冻结计划。 */
    @Synchronized
    fun start(params: Params, reason: String, stationId: String? = null): Session {
        val previous = sessionState.value
        val next = previous?.copy(params = params, stationId = stationId ?: previous.stationId) ?: Session(
            id = UUID.randomUUID().toString().take(8),
            startedAtMs = System.currentTimeMillis(),
            params = params,
            stationId = stationId,
        )
        sessionState.value = next
        revision += 1
        persist(next)
        DiagnosticsLogStore.record(
            area = "dj",
            event = if (previous == null) "dj_session_started" else "dj_session_updated",
            fields = mapOf("djSession" to next.id, "reason" to reason) + paramFields(params),
        )
        return next
    }

    /** 退出 DJ：保留当前曲和已排好的歌，之后的续播与过渡回到普通方式。 */
    @Synchronized
    fun stop(reason: String): Boolean {
        val previous = sessionState.value ?: return false
        sessionState.value = null
        revision += 1
        persist(null)
        DiagnosticsLogStore.record(
            area = "dj",
            event = "dj_session_stopped",
            fields = mapOf(
                "djSession" to previous.id,
                "reason" to reason,
                "durationMs" to (System.currentTimeMillis() - previous.startedAtMs).coerceAtLeast(0L),
            ),
        )
        return true
    }

    fun paramFields(params: Params): Map<String, Any?> = mapOf(
        "languageMix" to params.languageMix.key,
        "energy" to params.energy.key,
        "styleHints" to params.styleHints.joinToString("|"),
    )

    private fun persist(session: Session?) {
        val store = prefs ?: return
        if (session == null) {
            store.edit().remove(KEY_SESSION).apply()
            return
        }
        store.edit().putString(
            KEY_SESSION,
            JSONObject()
                .put("id", session.id)
                .put("startedAtMs", session.startedAtMs)
                .put("params", session.params.toJson())
                .put("stationId", session.stationId ?: JSONObject.NULL)
                .toString(),
        ).apply()
    }

    private const val PREFS = "pipo_dj_mode"
    private const val KEY_SESSION = "session"
}
