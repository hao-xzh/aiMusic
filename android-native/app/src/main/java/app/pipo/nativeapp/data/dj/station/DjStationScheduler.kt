package app.pipo.nativeapp.data.dj.station

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.pipo.nativeapp.data.PipoGraph
import java.util.Calendar
import java.util.UUID

/** AI 混音工具共享的草稿入口与限制；不再调度每日生成或播放中的固定续排。 */
object DjStationScheduler {
    private const val PREFS = "pipo_dj_stations"
    private const val KEY_ALLOW_METERED = "allow_metered"
    internal const val MAX_CHAT_MIX_TRACKS = 200

    /** 清除升级前已经登记的自动生成、夜间生成和补齐任务，保留历史工程与成品。 */
    fun cancelLegacyAutomaticWork(context: Context) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        listOf("dj-station-build", "dj-station-nightly", "dj-station-repair").forEach {
            workManager.cancelUniqueWork(it)
        }
    }

    fun today(): String {
        val now = Calendar.getInstance()
        return "%04d-%02d-%02d".format(now.get(Calendar.YEAR), now.get(Calendar.MONTH) + 1, now.get(Calendar.DAY_OF_MONTH))
    }

    fun allowsMetered(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ALLOW_METERED, false)

    @Synchronized
    internal fun openChatWorkbench(requestId: String, request: DjChatMixRequest): DjStation? {
        val seed = DjSceneSeed("chat_mix_workbench_${UUID.nameUUIDFromBytes(requestId.toByteArray(Charsets.UTF_8))}")
        val store = PipoGraph.djStations
        store.all().firstOrNull { it.sceneKey == seed.key }?.let { return it }
        val station = PipoGraph.djStationBuilder.placeholder(seed, today(), batch = 0).copy(
            name = request.scene, chatRequest = request, chatWorkbench = true, stage = "草稿已保存，可继续试混",
        )
        return station.takeIf(store::openChatWorkbench)
    }
}

/** 兼容 WorkManager 已持久化的旧类名；升级后的旧任务直接结束，不再启动或接力生成。 */
class DjStationNightlyWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = Result.success()
}

class DjStationWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = Result.success()
}
