package app.pipo.nativeapp.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.playback.PlaybackUrlResolver
import java.util.concurrent.TimeUnit

/**
 * 每天在充电 + 不计费网络下为资料库补算切歌分析（特征 + 结构），
 * 让常听的歌在播放前就有节拍/乐句/调性数据，不必等到排进队列后临时分析。
 */
class TransitionAnalysisWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val library = runCatching { PipoGraph.library.library() }.getOrNull() ?: return Result.retry()
        if (library.isEmpty()) return Result.success()
        // 分析只需要时间结构，不需要无损；与播放同源同版本、体积更小的码率即可。
        val resolver = PlaybackUrlResolver(
            PipoGraph.repository,
            PipoGraph.music,
            { ANALYSIS_STREAM_LEVELS },
            URL_TIMEOUT_MS,
        )
        val progress = PipoGraph.libraryAnalyzer.analyze(
            library = library,
            resolveUrl = { track -> resolver.resolveSinglePlayable(track)?.streamUrl },
            maxNewAnalyses = MAX_NEW_ANALYSES_PER_RUN,
        )
        DiagnosticsLogStore.record(
            area = "automix",
            event = "library_backfill",
            fields = mapOf(
                "total" to progress.total,
                "analyzed" to progress.analyzed,
                "skipped" to progress.skipped,
                "failed" to progress.failed,
            ),
        )
        return Result.success()
    }

    companion object {
        private const val UNIQUE_WORK = "transition-analysis-backfill"
        private const val MAX_NEW_ANALYSES_PER_RUN = 80
        private const val URL_TIMEOUT_MS = 15_000L
        private val ANALYSIS_STREAM_LEVELS = listOf("exhigh", "higher", "standard")

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<TransitionAnalysisWorker>(1, TimeUnit.DAYS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.UNMETERED)
                        .setRequiresCharging(true)
                        .setRequiresBatteryNotLow(true)
                        .build(),
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(UNIQUE_WORK, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
