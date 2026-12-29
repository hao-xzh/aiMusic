package app.pipo.nativeapp.data.studio.local

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.runtime.AppForeground
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Independent of the chat task worker and any workstation or network configuration. */
class LocalStudioWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val result = app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate.withUse { runWithLease() }
        app.pipo.nativeapp.playback.PipoMediaCache.requestGeneratedTrim(applicationContext)
        return result
    }

    private suspend fun runWithLease(): Result = withContext(Dispatchers.IO) {
        try {
            if (PipoGraph.musicStudio.runLocalJobs(::beforeExecute)) enqueue(applicationContext)
            Result.success()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            Result.retry()
        }
    }

    private suspend fun beforeExecute(tool: String) {
        val recording = tool == "record_take"
        if (recording) {
            if (ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                throw LocalStudioException("recording_permission_required", "请在 App 中授予麦克风权限后重新开始录音。",
                    repair = "grant_microphone_permission_in_app")
            }
            if (!AppForeground.isForeground.value) recordingForegroundRequired()
        }
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        val channel = if (recording) RECORD_CHANNEL else PROCESSING_CHANNEL
        manager.createNotificationChannel(NotificationChannel(channel, if (recording) "制作录音" else "音频制作", NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(applicationContext, channel)
            .setSmallIcon(if (recording) android.R.drawable.ic_btn_speak_now else android.R.drawable.stat_notify_sync)
            .setContentTitle(if (recording) "正在进行制作录音" else "正在处理音频")
            .setContentText(if (recording) "正在使用麦克风" else "音频处理正在后台进行")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        val serviceType = when {
            recording && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            recording -> 0
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else -> 0
        }
        try {
            setForeground(ForegroundInfo(RECORD_NOTIFICATION, notification, serviceType))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (error !is SecurityException && error !is IllegalStateException) throw error
            if (recording) recordingForegroundRequired()
            throw LocalStudioException("processing_foreground_unavailable", "系统暂时无法启动持续音频处理，请返回 App 后重试。",
                repair = "open_app_and_retry_processing")
        }
    }

    private fun recordingForegroundRequired(): Nothing = throw LocalStudioException(
        "recording_foreground_required", "请将 App 保持在前台后重新开始录音。", repair = "open_app_and_retry_recording",
    )

    companion object {
        private const val UNIQUE_WORK = "claudio-local-studio-jobs"
        private const val RECORD_CHANNEL = "claudio-studio-recording"
        private const val PROCESSING_CHANNEL = "claudio-studio-processing"
        private const val RECORD_NOTIFICATION = 43_402

        internal fun enqueue(context: Context) {
            try {
                WorkManager.getInstance(context).enqueueUniqueWork(
                    UNIQUE_WORK,
                    ExistingWorkPolicy.APPEND_OR_REPLACE,
                    OneTimeWorkRequestBuilder<LocalStudioWorker>().build(),
                ).result.get(10, TimeUnit.SECONDS)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("手机制作调度已中断").apply { initCause(error) }
            } catch (_: Exception) {
                throw LocalStudioException("studio_job_schedule_failed", "无法持久调度手机制作作业。",
                    repair = "retry_local_job_submission")
            }
        }
    }
}
