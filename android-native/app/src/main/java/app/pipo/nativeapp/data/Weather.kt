package app.pipo.nativeapp.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 轻量天气 —— wttr.in 免 key、根据 IP 自动定位。镜像 src/lib/weather.ts。
 *
 * 1 小时内存缓存。失败返回 null，AI prompt 那边 fallback 不提天气。
 */
object Weather {
    data class Snapshot(val summary: String, val tempC: Int)

    @Volatile private var cached: Pair<Long, Snapshot?>? = null
    private const val MEMO_TTL_MS = 60L * 60 * 1000
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshing = AtomicBoolean(false)

    // 复用全 app 共享连接池,超时与旧值一致(连接 3s / 读 3s)。
    private val http by lazy {
        PipoHttp.client.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    suspend fun get(): Snapshot? {
        val now = System.currentTimeMillis()
        cached?.let { (at, data) ->
            if (now - at < MEMO_TTL_MS) return data
        }
        // OkHttp execute 是阻塞调用：放到 IO，避免主线程调用直接抛 NetworkOnMainThread 而永远拿不到天气。
        val data = withTimeoutOrNull(4000L) {
            withContext(Dispatchers.IO) { runCatching { fetchOnce() }.getOrNull() }
        }
        cached = now to data
        return data
    }

    /** 不等网络：返回缓存内的天气；缓存过期或为空时在后台刷新，供下一次使用。 */
    fun peekOrRefresh(): Snapshot? {
        val snapshot = cached
        val ageMs = snapshot?.let { System.currentTimeMillis() - it.first } ?: Long.MAX_VALUE
        if (ageMs < MEMO_TTL_MS) return snapshot?.second
        if (refreshing.compareAndSet(false, true)) {
            refreshScope.launch {
                try {
                    get()
                } finally {
                    refreshing.set(false)
                }
            }
        }
        // 刷新期间最多沿用 3 小时内的旧值，更旧的天气宁可不提。
        return snapshot?.second?.takeIf { ageMs < 3 * MEMO_TTL_MS }
    }

    private fun fetchOnce(): Snapshot? {
        val request = Request.Builder()
            .url("https://wttr.in/?format=j1&lang=zh-cn")
            .get()
            .build()
        http.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string() ?: return null
            val json = JSONObject(body)
            val arr = json.optJSONArray("current_condition") ?: return null
            val cur = arr.optJSONObject(0) ?: return null
            val summary = cur.optJSONArray("lang_zh_cn")?.optJSONObject(0)?.optString("value")?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: cur.optJSONArray("weatherDesc")?.optJSONObject(0)?.optString("value")?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: "未知"
            val tempC = cur.optString("temp_C").toIntOrNull() ?: return null
            return Snapshot(summary, tempC)
        }
    }
}
