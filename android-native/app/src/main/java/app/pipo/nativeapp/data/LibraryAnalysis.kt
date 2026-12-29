package app.pipo.nativeapp.data

import app.pipo.nativeapp.playback.PlaybackCacheKeys
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/**
 * 资料库后台补算：给智能切歌准备特征 + 结构分析（全平台）。
 *
 * - Rust 分析由 bridge 单线程执行器串行执行，这里也逐首串行，不抢播放的解码/网络。
 * - 命中 Rust 磁盘缓存的曲目几乎零成本，只计入 skipped；每轮最多真正新分析 [maxNewAnalyses] 首，
 *   让每天的补算能沿着资料库往后推进。
 */
class LibraryAnalysis(
    private val repository: PipoRepository,
    private val featuresStore: AudioFeaturesStore,
    private val structureStore: TrackStructureStore,
) {
    data class Progress(val total: Int, val analyzed: Int, val skipped: Int, val failed: Int)

    @Volatile
    private var inflight: kotlinx.coroutines.Deferred<Progress>? = null

    suspend fun analyze(
        library: List<NativeTrack>,
        resolveUrl: suspend (NativeTrack) -> String?,
        maxNewAnalyses: Int,
    ): Progress {
        inflight?.let { return it.await() }
        return coroutineScope {
            val deferred = async { runAnalysis(library, resolveUrl, maxNewAnalyses) }
            inflight = deferred
            try {
                deferred.await()
            } finally {
                inflight = null
            }
        }
    }

    private suspend fun runAnalysis(
        library: List<NativeTrack>,
        resolveUrl: suspend (NativeTrack) -> String?,
        maxNewAnalyses: Int,
    ): Progress {
        var analyzed = 0
        var skipped = 0
        var failed = 0
        for (track in library) {
            coroutineContext.ensureActive()
            if (analyzed >= maxNewAnalyses) break
            val needsFeatures = featuresStore.get(track.id) == null
            val needsStructure = structureStore.structure(track.id) == null
            if (!needsFeatures && !needsStructure) {
                skipped++
                continue
            }
            val ownUrl = track.streamUrl.takeIf { it.isNotBlank() }
            val url = ownUrl ?: runCatching { resolveUrl(track) }.getOrNull()
            if (url.isNullOrBlank()) {
                failed++
                continue
            }
            val analysisId = AudioAnalysisIds.forTrack(track)
            // 曲目自带播放地址时按播放 key 读播放缓存；自行解析的是分析用音质，key 不同，直接下载。
            val cacheKey = if (ownUrl != null) PlaybackCacheKeys.forTrack(track) else null
            val ok = runCatching {
                if (needsFeatures) featuresStore.put(track.id, repository.audioFeatures(analysisId, url, cacheKey))
                if (needsStructure) {
                    repository.audioStructure(analysisId, url, cacheKey)?.let { structureStore.putStructure(track.id, it) }
                }
            }.isSuccess
            if (ok) analyzed++ else failed++
        }
        return Progress(library.size, analyzed, skipped, failed)
    }
}
