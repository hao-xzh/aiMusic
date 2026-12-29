package app.pipo.nativeapp.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 服务商模型列表的本地缓存：设置页先显示上次拉到的列表，再在后台刷新。
 * 按服务商存一份；接口地址变了（自定义服务商换了中转）就视为失效。
 */
object AiModelCache {
    private const val PREFS = "pipo_ai_models"
    private const val CATALOG_VERSION = 2

    fun get(context: Context, providerId: String, baseUrl: String): AiModelCatalog? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(providerId, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            if (o.optInt("catalogVersion") != CATALOG_VERSION) return null
            val cachedBase = o.optString("baseUrl", "")
            if (cachedBase.isNotBlank() && baseUrl.isNotBlank() && cachedBase.trimEnd('/') != baseUrl.trimEnd('/')) return null
            val arr = o.getJSONArray("models")
            AiModelCatalog(
                models = List(arr.length()) { i ->
                    val m = arr.getJSONObject(i)
                    ModelOption(id = m.getString("id"), label = m.optString("label", m.getString("id")))
                },
                fetchedAtMs = o.optLong("fetchedAtMs", 0L),
                baseUrl = cachedBase,
                capabilityRefreshIncomplete = o.optBoolean("capabilityRefreshIncomplete"),
            )
        }.getOrNull()
    }

    fun put(context: Context, providerId: String, catalog: AiModelCatalog) {
        val o = JSONObject()
            .put("catalogVersion", CATALOG_VERSION)
            .put("baseUrl", catalog.baseUrl)
            .put("fetchedAtMs", catalog.fetchedAtMs)
            .put("capabilityRefreshIncomplete", catalog.capabilityRefreshIncomplete)
            .put("models", JSONArray().also { arr -> catalog.models.forEach { arr.put(JSONObject().put("id", it.id).put("label", it.label)) } })
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(providerId, o.toString()).apply()
    }

    fun invalidate(context: Context, providerId: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(providerId).apply()
    }

    fun isStale(catalog: AiModelCatalog?, nowMs: Long = System.currentTimeMillis()): Boolean =
        catalog == null || nowMs - catalog.fetchedAtMs !in 0..(
            if (catalog.capabilityRefreshIncomplete) 5 * 60_000L else STALE_AFTER_MS
        )

    private const val STALE_AFTER_MS = 24 * 60 * 60 * 1000L
}
