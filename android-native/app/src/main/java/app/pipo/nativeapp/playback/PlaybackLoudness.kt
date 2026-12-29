package app.pipo.nativeapp.playback

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.ContentMetadata
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.playback.splice.SpliceItems
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import kotlin.math.min
import kotlin.math.pow

/** 实际音源的整曲响度缓存。测量不改变正在播放的增益；主辅播放器及拼接共用一次选定的值。 */
@UnstableApi
internal object PlaybackLoudness {
    data class Gain(
        val linear: Float,
        val mode: String,
        val lufs: Double? = null,
        val referenceLufs: Double? = null,
    )

    private const val TARGET_LUFS = -18.0
    private const val PEAK_CEILING_DB = -1.5
    private const val MAX_PROFILES = 512
    private const val MIN_REFERENCE_TRACKS = 5
    private const val STEREO_REFERENCE_LUFS = -10.0
    private const val DOLBY_REFERENCE_LUFS = -16.5
    private const val LEGACY_REFERENCE_RMS_DB = -15.0
    private const val RETRY_DELAY_MS = 2_000L
    private const val ANALYSIS_BACKOFF_MS = 2 * 60_000L
    private const val UNMEASURABLE_BACKOFF_MS = 15 * 60_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val analysisLock = Mutex()
    private val profiles = LinkedHashMap<String, PlaybackLoudnessMeasurement>()
    private val selections = LinkedHashMap<String, Gain>()
    private val pending = HashSet<String>()
    private val retryAfter = LinkedHashMap<String, Long>()
    private var stereoReference = STEREO_REFERENCE_LUFS
    private var dolbyReference = DOLBY_REFERENCE_LUFS
    private var app: Context? = null

    @Synchronized
    fun initialize(context: Context) {
        if (app != null) return
        app = context.applicationContext
        val saved = runCatching {
            JSONObject(context.getSharedPreferences("playback_loudness_v1", Context.MODE_PRIVATE).getString("profiles", "{}")!!)
        }.getOrElse { JSONObject() }
        saved.keys().asSequence().take(MAX_PROFILES).forEach { key ->
            val row = saved.optJSONObject(key) ?: return@forEach
            val measurement = PlaybackLoudnessMeasurement(row.optDouble("lufs"), row.optDouble("peak"),
                row.optDouble("seconds"), row.optInt("channels"))
            if (valid(measurement)) profiles[key] = measurement
        }
        updateReferences()
    }

    /** 丢弃已经离开当前接缝的选择；重播时可用新测量值，同曲 seek / 辅主交权保持原值。 */
    @Synchronized
    fun retain(current: MediaItem?, next: MediaItem?) {
        val retained = listOfNotNull(current?.let(::keyFor), next?.let(::keyFor)).toSet()
        selections.keys.retainAll(retained)
    }

    @Synchronized
    fun clearSelections() { selections.clear() }

    @Synchronized
    fun gainFor(item: MediaItem, legacyRmsDb: Double?): Gain {
        val key = keyFor(item) ?: return referenceGain(dolby = false, rmsDb = legacyRmsDb)
        selections[key]?.let { return it }
        val gain = select(key, PlaybackStreamLevels.isDolby(sourceCacheKey(item)), legacyRmsDb)
        selections[key] = gain
        return gain
    }

    @Synchronized
    fun previewGain(url: String, cacheKey: String?, legacyRmsDb: Double?): Float =
        select(identity(url, cacheKey), PlaybackStreamLevels.isDolby(cacheKey), legacyRmsDb).linear

    private fun select(key: String, dolby: Boolean, rmsDb: Double?): Gain {
        val measured = profiles[key]
        if (measured != null) {
            // 不靠动态压缩强行抬响；峰值余量不足时保留差异，避免破音。
            val db = min(TARGET_LUFS - measured.integratedLufs, PEAK_CEILING_DB - measured.truePeakDb)
                .coerceIn(-24.0, PlaybackGain.MAX_BOOST_DB.toDouble())
            return Gain(10.0.pow(db / 20.0).toFloat(), "integrated", measured.integratedLufs)
        }
        return referenceGain(dolby, rmsDb)
    }

    private fun referenceGain(dolby: Boolean, rmsDb: Double?): Gain {
        // 旧单声道 RMS 可能来自其它档位，只在立体声参考附近提供有限修正。
        val legacyCorrection = rmsDb?.takeIf { !dolby && it.isFinite() && it < 0.0 }
            ?.let { ((it - LEGACY_REFERENCE_RMS_DB) / 4.0).coerceIn(-1.5, 1.5) } ?: 0.0
        val reference = if (dolby) dolbyReference else stereoReference + legacyCorrection
        val db = min(TARGET_LUFS - reference, 0.0)
        return Gain(
            linear = 10.0.pow(db / 20.0).toFloat(),
            mode = if (dolby) "reference-dolby" else "reference-stereo",
            referenceLufs = reference,
        )
    }

    private fun updateReferences() {
        // 初始参考来自实际播放诊断。积累足够实测曲目后，按实际源类别使用中位数。
        // 同曲多个档位只计一份，试听片段与本地成品不参与在线歌曲参考。
        val recent = profiles.entries.toList().asReversed().mapNotNull { (key, value) ->
            val parts = key.split(':', limit = 5)
            if (parts.size < 4 || (parts[0] != "netease" && parts[0] != "qq") || key.endsWith(":trial")) null
            else Triple("${parts[0]}:${parts[1]}", PlaybackStreamLevels.isDolby(key), value.integratedLufs)
        }
        val stereo = recent.filter { !it.second }.distinctBy { it.first }.map { it.third }
        val dolby = recent.filter { it.second }.distinctBy { it.first }.map { it.third }
        stereoReference = median(stereo)?.coerceIn(-14.0, -8.0) ?: STEREO_REFERENCE_LUFS
        dolbyReference = median(dolby)?.coerceIn(-18.0, -15.0) ?: DOLBY_REFERENCE_LUFS
    }

    private fun median(samples: List<Double>): Double? {
        if (samples.size < MIN_REFERENCE_TRACKS) return null
        val sorted = samples.sorted()
        return (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2.0
    }

    fun requestAnalysis(context: Context, item: MediaItem?) {
        item ?: return
        if (SpliceItems.isSplice(item)) return
        val local = item.localConfiguration ?: return
        requestAnalysis(context, local.uri.toString(), local.customCacheKey, item.mediaId)
    }

    /** 仅分析本地文件或已经完整缓存的实际音源，不为响度测量额外下载歌曲。 */
    fun requestAnalysis(context: Context, url: String, cacheKey: String?, mediaId: String) {
        if (mediaId.startsWith("automix:") || mediaId.startsWith("studio-mixtape:")) return
        val uri = Uri.parse(url)
        if (uri.scheme != "file" && uri.scheme != "http" && uri.scheme != "https") return
        val appContext = context.applicationContext
        scope.launch {
            val key = identity(url, cacheKey)
            initialize(appContext)
            if (!canQueue(key) || !hasCompleteAudio(appContext, uri, cacheKey)) return@launch
            synchronized(this@PlaybackLoudness) {
                if (!canQueue(key)) return@launch
                pending.add(key)
            }
            try {
                analyze(appContext, uri, cacheKey, key, mediaId)
            } finally {
                synchronized(this@PlaybackLoudness) { pending.remove(key) }
            }
        }
    }

    @Synchronized
    private fun canQueue(key: String): Boolean =
        key !in profiles && key !in pending &&
            SystemClock.elapsedRealtime() >= (retryAfter[key] ?: 0L)

    /** 未缓存完整的曲目不排进解码队列，缓存完成的调用可立即重新提交。 */
    private fun hasCompleteAudio(context: Context, uri: Uri, cacheKey: String?): Boolean = runCatching {
        if (uri.scheme == "file") return@runCatching File(uri.path.orEmpty()).isFile
        val cache = PipoMediaCache.get(context)
        val sourceKey = cacheKey?.takeIf { it.isNotBlank() } ?: uri.toString()
        val length = ContentMetadata.getContentLength(cache.getContentMetadata(sourceKey))
        length > 0 && cache.isCached(sourceKey, 0, length)
    }.getOrDefault(false)

    private suspend fun analyze(context: Context, uri: Uri, cacheKey: String?, key: String, mediaId: String) {
        val sourceKeyForLog = cacheKey?.takeIf { it.startsWith("netease:") || it.startsWith("qq:") }
        repeat(2) { attempt ->
            try {
                analysisLock.withLock {
                    if (!hasCompleteAudio(context, uri, cacheKey)) return
                    val coroutine = currentCoroutineContext()
                    val check = { coroutine.ensureActive() }
                    val result = if (uri.scheme == "file") {
                        PlaybackLoudnessMeter.measure(File(requireNotNull(uri.path)), check)
                    } else {
                        val lease = MediaCacheAudioFiles.acquire(context, uri.toString(), cacheKey, 60_000L, cacheOnly = true)
                            ?: throw IOException("Timed out reading cached audio")
                        lease.use { PlaybackLoudnessMeter.measure(it.file, check) }
                    }
                    if (result == null || !valid(result)) {
                        postpone(key, UNMEASURABLE_BACKOFF_MS)
                        return
                    }
                    if (uri.scheme == "file" && identity(uri.toString(), cacheKey) != key) return
                    saveProfile(context, key, result)
                    DiagnosticsLogStore.record("playback", "loudness_measured", mapOf(
                        "mediaId" to mediaId, "cacheKey" to sourceKeyForLog, "lufs" to result.integratedLufs,
                        "truePeakDb" to result.truePeakDb, "channels" to result.channels, "seconds" to result.durationSeconds,
                    ))
                }
                return
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // 缓存拷贝和解码器启动可能暂时失败。等待重试期间释放串行解码锁。
                if (attempt == 0) {
                    delay(RETRY_DELAY_MS)
                } else {
                    postpone(key, ANALYSIS_BACKOFF_MS)
                    DiagnosticsLogStore.record("playback", "loudness_measure_failed", mapOf(
                        "mediaId" to mediaId, "cacheKey" to sourceKeyForLog, "errorType" to error::class.java.simpleName,
                    ))
                }
            }
        }
    }

    @Synchronized
    private fun postpone(key: String, delayMs: Long) {
        retryAfter.remove(key)
        retryAfter[key] = SystemClock.elapsedRealtime() + delayMs
        while (retryAfter.size > MAX_PROFILES) retryAfter.remove(retryAfter.keys.first())
    }

    private fun saveProfile(context: Context, key: String, result: PlaybackLoudnessMeasurement) {
        val snapshot = synchronized(this) {
            profiles[key] = result
            retryAfter.remove(key)
            while (profiles.size > MAX_PROFILES) profiles.remove(profiles.keys.first())
            updateReferences()
            profiles.toMap()
        }
        val json = JSONObject()
        snapshot.forEach { (id, value) ->
            json.put(id, JSONObject().put("lufs", value.integratedLufs).put("peak", value.truePeakDb)
                .put("seconds", value.durationSeconds).put("channels", value.channels))
        }
        context.getSharedPreferences("playback_loudness_v1", Context.MODE_PRIVATE).edit()
            .putString("profiles", json.toString()).apply()
    }

    private fun valid(value: PlaybackLoudnessMeasurement): Boolean =
        value.integratedLufs.isFinite() && value.truePeakDb.isFinite() &&
            value.durationSeconds.isFinite() && value.durationSeconds > 0 && value.channels > 0

    private fun sourceCacheKey(item: MediaItem): String? =
        SpliceItems.originalCacheKey(item) ?: item.localConfiguration?.customCacheKey

    private fun keyFor(item: MediaItem): String? {
        val url = SpliceItems.originalUri(item) ?: item.localConfiguration?.uri?.toString() ?: return null
        return identity(url, sourceCacheKey(item))
    }

    private fun identity(url: String, cacheKey: String?): String {
        val uri = Uri.parse(url)
        return if (uri.scheme == "file") {
            val file = File(uri.path.orEmpty())
            "$url:${file.length()}:${file.lastModified()}"
        } else cacheKey?.takeIf { it.isNotBlank() } ?: url
    }
}
