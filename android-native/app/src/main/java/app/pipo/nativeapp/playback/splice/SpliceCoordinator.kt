package app.pipo.nativeapp.playback.splice

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.ExoPlayer
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.RustBridgeException
import app.pipo.nativeapp.data.dj.station.DjSeamOutcome
import app.pipo.nativeapp.data.dj.DjMode
import app.pipo.nativeapp.data.SplicedTransition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject
import app.pipo.nativeapp.playback.transition.StemRef
import app.pipo.nativeapp.playback.transition.TransitionPlanner
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * 普通智能接歌、DJ 和 Mixtape 的单播放器拼接。
 *
 * 普通模式提前渲染短过渡，B 的剩余部分沿同一时间线读取原音源。DJ 和 Mixtape 渲染整条 B。
 * 规划由 SmartAutoMixer 给出（[offer]）。
 * 渲染完成且距 E 还有 [COMMIT_MIN_LEAD_MS] 以上、实时过渡尚未让 B 出声时提交。
 * 已准备但尚未出声的实时过渡经 [onCommitting] 让位。
 *
 * 线程：除渲染协程外全部在主线程（播放器应用线程）。
 */
@UnstableApi
internal class SpliceCoordinator(
    context: Context,
    private val player: ExoPlayer,
    private val sourceFactory: SpliceMediaSourceFactory,
    private val scope: CoroutineScope,
    private val outputPcmEncoding: () -> Int,
    private val render: suspend (pairKey: Long, args: JSONObject) -> SplicedTransition?,
) : Player.Listener, SpliceSessionMapping {
    /** SmartAutoMixer 的规划一次（同一签名重复调用无副作用）。 */
    class Offer(
        val pairKey: String,
        val currentItem: MediaItem,
        val nextItem: MediaItem,
        /** 过渡起点 = A 的切点（A 源坐标毫秒）。 */
        val outgoingStartSourceMs: Long,
        /** B 的入点（B 源坐标毫秒）。 */
        val incomingStartSourceMs: Long,
        val durationMs: Long,
        val styleId: String,
        val styleJson: String,
        val tempoRatio: Double?,
        val outgoingBeatMs: Double?,
        /** DJ 和声混音：B 在重叠段内移调的半音数（回归段内滑回 0）。 */
        val incomingPitchSemitones: Int = 0,
        /** DJ：重叠后 B 从对齐的速度/移过的调回到原速原调的时长；0 = 不需要。 */
        val incomingRecoveryMs: Long = 0L,
        /** DJ 事件锚点：风格名义锚点实际落在过渡进度的这个位置（B 的段落起点）；null = 不重映射。 */
        val eventAnchorT: Float? = null,
        /** 对拍方案：渲染后要通过低频起音相位自检才能提交。 */
        val beatmatched: Boolean = false,
        val outgoingTrackId: Long,
        val incomingTrackId: Long,
        val outgoingUrl: String,
        val outgoingCacheKey: String?,
        val incomingUrl: String,
        val incomingCacheKey: String?,
        val outgoingGain: Float,
        val incomingGain: Float,
        /** Mixtape：构建时分离好的伴奏轨，渲染时替代原声（见 StemRef）。 */
        val outgoingStem: StemRef? = null,
        val incomingStem: StemRef? = null,
        /** 音色保护：A 的人声最后可闻 / B 的人声最早可闻的源时刻（含余量，见 TransitionPlanner.vocalGuard）；null = 不保护。 */
        val outgoingVocalUntilSourceMs: Long? = null,
        val incomingVocalFromSourceMs: Long? = null,
        val mixtapeStationId: String? = null,
        val mixtapeRevision: Long = DjMode.revision(),
        val chatWorkbench: Boolean = false,
        val mixtapeVocalSafety: ((Long, Long, Long) -> Boolean)? = null,
        val sourceTakeId: String? = null,
        val generatedBridgeNoteCount: Int? = null,
        val generatedBridgeDurationMs: Long? = null,
        val normalPlayback: Boolean = false,
    ) {
        val signature: String = "$normalPlayback|$pairKey|$styleId|$outgoingStartSourceMs|$incomingStartSourceMs|$durationMs|" +
                "${SpliceItems.renderId(currentItem)}|${outgoingCacheKey ?: outgoingUrl}|${incomingCacheKey ?: incomingUrl}|" +
                "$incomingPitchSemitones|$incomingRecoveryMs|${eventAnchorT?.let { "%.3f".format(it) } ?: ""}|" +
                "${outgoingStem?.paths()?.joinToString(",").orEmpty()}|${incomingStem?.paths()?.joinToString(",").orEmpty()}|" +
                "${outgoingVocalUntilSourceMs ?: ""}|${incomingVocalFromSourceMs ?: ""}|" +
                (mixtapeStationId?.let { "$it/$mixtapeRevision" } ?: "")
    }

    private class Entry(
        val renderId: String,
        val pairKey: String,
        val spliced: SplicedTransition,
        val file: File,
        val originalItem: MediaItem,
        val hasOriginalTail: Boolean,
        /** 下一首原声烘焙进 WAV 时使用的整曲增益；后续拼接的原始分轨沿用它。 */
        val incomingGain: Float,
        val outgoingMediaId: String,
        val outgoingOriginalDurationMs: Long,
        /** 被设了结束点的那份上一首源（按实例记，不按 mediaId，避免队列里的同曲副本被误改）。 */
        val outgoingSource: java.lang.ref.WeakReference<DynamicClippingMediaSource>,
        val createdAtMs: Long = SystemClock.elapsedRealtime(),
    ) {
        /** 在这个 WAV 里 seek 到了 0.1s 网格之外：ExoPlayer 的块边界不再是 sr/10 的整数倍，不能再以它为上一首拼接。 */
        var gridBroken: Boolean = false

        /** 条目时间 → B 源时间的线性偏移（余段内有效）：source = item + offset。 */
        val bridgeDurationUs = Util.sampleCountToDurationUs(
            (spliced.totalMs * spliced.sampleRate / 1000.0).roundToLong(), spliced.sampleRate)
        val resumeSourceUs = (spliced.incomingEndSourceMs * 1000.0).roundToLong()
        val sourceOffsetMs: Long
            get() = if (hasOriginalTail) ((resumeSourceUs - bridgeDurationUs) / 1000.0).roundToLong()
                else (spliced.restStartSourceMs - spliced.restStartItemMs).roundToLong()

        fun sourcePositionMs(itemMs: Long): Long =
            if (hasOriginalTail && itemMs * 1000L >= bridgeDurationUs) itemMs + sourceOffsetMs
            else spliced.sourceMsAt(itemMs)
    }

    private class Commit(val entry: Entry, val offer: Offer, val cutSourceMs: Long)

    private val directory = File(context.filesDir, "splice").also { dir ->
        // 注册表不持久化：上一个进程留下的渲染文件全部是孤儿。
        dir.mkdirs()
        dir.listFiles()?.forEach { it.delete() }
    }
    private val entries = LinkedHashMap<String, Entry>()
    private var pending: Offer? = null
    private var renderJob: Job? = null
    private var renderingSignature: String? = null
    private var ready: Pair<Offer, SplicedTransition>? = null
    private var failedSignature: String? = null
    private var normalAttempts = 0
    private var nextAttemptAtMs = 0L
    private var normalSignature: String? = null
    private var playingRenderId: String? = null
    private var committed: Commit? = null
    /** 当前提交中的 A 结束点（按 mediaId）：提交期间同一 mediaId 重建源（换签/恢复）时沿用。 */
    private val committedEndUs = HashMap<String, Long>()
    private var nextRenderSerial = 0L
    private var currentItemSeeked = false

    /** 是否允许现在提交（实时过渡已让 B 出声时不能再提交）。由 SmartAutoMixer 设置。 */
    var canCommit: () -> Boolean = { true }

    /** 即将提交这一对：SmartAutoMixer 据此撤掉还没出声的实时过渡（armed / 辅播放器准备中），由拼接接手。 */
    var onCommitting: ((pairKey: String) -> Unit)? = null

    /** 对拍方案渲染后鼓点仍没对上而被拒绝：SmartAutoMixer 据此对该歌对排除这种风格、重新规划。 */
    var onBeatmatchRejected: ((pairKey: String, styleId: String) -> Unit)? = null

    /**
     * Mixtape 接缝级反馈：拼接条目自然接过来（接缝真的播出）之后，用户在过渡结束后 [SEAM_SKIP_GRACE_MS] 内切走 = skipped，
     * 自然播完或听过这段再切 = kept。参数：pairKey、styleId、outcome、从进入拼接条目起听了多久。
     */
    var onSeamOutcome: ((pairKey: String, styleId: String, outcome: String, listenedMs: Long) -> Unit)? = null
    private var seamPlayed: SeamPlayed? = null

    private class SeamPlayed(val renderId: String, val pairKey: String, val styleId: String, val atMs: Long, val quickSkipMs: Long)

    /** 只在这一对仍处于提交状态时才让新源继承结束点（重播/循环/后来加入的同曲副本不继承）。 */
    fun committedEndUsFor(item: MediaItem): Long? =
        committed?.takeIf { it.offer.currentItem.mediaId == item.mediaId }?.let { committedEndUs[item.mediaId] }

    fun isCommittedFor(pairKey: String): Boolean = committed?.offer?.pairKey == pairKey

    fun hasCommittedMixtapeNext(stationId: String): Boolean {
        val c = committed ?: return false
        val index = player.nextMediaItemIndex
        return c.offer.mixtapeStationId == stationId && c.offer.mixtapeRevision == DjMode.revision() &&
            player.currentMediaItem?.mediaId == c.offer.currentItem.mediaId &&
            index > player.currentMediaItemIndex &&
            SpliceItems.renderId(player.getMediaItemAt(index)) == c.entry.renderId
    }

    fun withdrawMixtape(stationId: String) {
        if (pending?.mixtapeStationId == stationId) dropPending("mixtape-boundary-invalid")
        if (committed?.offer?.mixtapeStationId == stationId) uncommit("mixtape-boundary-invalid")
    }

    /** 提交期间 A、B 两个条目都不许被别处替换（换签/预热/补全会把拼接拆掉）。 */
    fun protects(mediaId: String): Boolean {
        val c = committed ?: return false
        return c.offer.currentItem.mediaId == mediaId || c.offer.nextItem.mediaId == mediaId
    }

    /** 条目坐标 → 源坐标的偏移：拼接条目按余段偏移，普通条目就是头裁剪。 */
    fun sourceOffsetMs(item: MediaItem): Long =
        SpliceItems.renderId(item)?.let { entries[it]?.sourceOffsetMs }
            ?: item.clippingConfiguration.startPositionMs.coerceAtLeast(0L)

    /** 拼接条目的原始条目（持久化、换签、恢复都要用它）。 */
    fun originalItem(item: MediaItem): MediaItem? = SpliceItems.renderId(item)?.let { entries[it]?.originalItem }

    fun localPath(item: MediaItem): String? = SpliceItems.renderId(item)?.let { entries[it] }
        ?.takeUnless { it.hasOriginalTail }?.file?.path

    fun clearNormalOffer() {
        if (pending?.normalPlayback == true) dropPending("normal-plan-changed")
        if (normalSignature != null && failedSignature == normalSignature) failedSignature = null
        normalSignature = null
    }

    fun offer(offer: Offer) {
        if (committed != null) return
        val signature = offer.signature
        if (offer.normalPlayback && normalSignature != signature) {
            normalSignature = signature
            normalAttempts = 0
            nextAttemptAtMs = 0L
        }
        if (pending?.signature == signature) return
        if (failedSignature == signature) return
        if (renderingSignature != null && renderingSignature != signature) {
            renderJob?.cancel()
            renderJob = null
            renderingSignature = null
        }
        if (ready?.first?.signature != signature) discardReady("replaced")
        pending = offer
    }

    /** 由 SmartAutoMixer 的 tick 驱动（主线程）。 */
    fun onTick() {
        committed?.let { verifyCommitted(it); return }
        val offer = pending ?: return
        if (!offerStillLive(offer)) {
            dropPending("pair-changed")
            return
        }
        val leadMs = offer.outgoingStartSourceMs - currentSourcePositionMs()
        ready?.let { (readyOffer, spliced) ->
            if (readyOffer.signature != offer.signature) {
                discardReady("stale")
            } else {
                if (leadMs < COMMIT_MIN_LEAD_MS) {
                    record("st_commit_skipped", offer, mapOf("reason" to "too-late", "leadMs" to leadMs))
                    discardReady("too-late")
                    pending = null
                    failedSignature = offer.signature
                } else if (canCommit() && (!offer.normalPlayback || leadMs <= NORMAL_COMMIT_LEAD_MS)) {
                    commit(offer, spliced)
                }
                return
            }
        }
        val eligible = if (offer.normalPlayback) {
            val entry = SpliceItems.renderId(offer.currentItem)?.let(entries::get)
            val playingOriginal = entry == null || (entry.hasOriginalTail && player.currentPosition * 1000L >= entry.bridgeDurationUs)
            // 首次立即准备。失败后按实际播放位置等预热追上来，避免开播几秒内用完全部机会。
            // 采用距切点的剩余时间，暂停或拖动进度时不会沿用旧的墙钟截止时间。
            val retryWindowMs = when {
                nextAttemptAtMs == 0L -> Long.MAX_VALUE
                normalAttempts == 1 -> RENDER_START_LEAD_MS
                else -> NORMAL_FINAL_RETRY_LEAD_MS
            }
            playingOriginal && player.audioFormat != null && outputPcmEncoding() != C.ENCODING_INVALID &&
                leadMs in COMMIT_MIN_LEAD_MS..retryWindowMs && SystemClock.elapsedRealtime() >= nextAttemptAtMs
        } else leadMs in RENDER_MIN_LEAD_MS..RENDER_START_LEAD_MS
        if (renderingSignature == null && eligible) {
            startRender(offer, leadMs)
        }
    }

    private fun startRender(offer: Offer, leadMs: Long) {
        val renderId = "r${System.currentTimeMillis()}_${nextRenderSerial++}"
        val output = File(directory, "$renderId.wav")
        val outgoingOriginal = originalItem(offer.currentItem) ?: offer.currentItem
        val outgoingLocal = localPath(offer.currentItem) ?: localFilePath(outgoingOriginal)
        val outgoingEntry = SpliceItems.renderId(offer.currentItem)?.let { entries[it] }?.takeUnless { it.hasOriginalTail }
        // 上一首本身是拼接条目时，它的文件就是渲染输入（已烘焙响度 → 增益 1），切点换算到条目坐标。
        val outgoingStartMs = if (outgoingEntry != null) {
            outgoingEntry.spliced.itemMsForSource(offer.outgoingStartSourceMs) ?: run {
                record("st_commit_skipped", offer, mapOf("reason" to "cut-in-overlap"))
                pending = null
                failedSignature = offer.signature
                return
            }
        } else {
            offer.outgoingStartSourceMs
        }
        val incomingEndMs = offer.nextItem.clippingConfiguration.endPositionMs.takeIf { it != C.TIME_END_OF_SOURCE }
        if (outgoingEntry?.gridBroken == true) {
            record("st_commit_skipped", offer, mapOf("reason" to "outgoing-grid-broken"))
            failedSignature = offer.signature
            pending = null
            return
        }
        // 普通模式只为过渡片段留空间，DJ 和 Mixtape 还需要容纳下一首的整段 PCM。
        val neededSpace = if (offer.normalPlayback) {
            ((offer.durationMs + 5000L) * 192L * 2 * 4) + 1024 * 1024
        } else MIN_FREE_SPACE_BYTES
        if (directory.usableSpace < neededSpace) {
            record("st_commit_skipped", offer, mapOf("reason" to "low-storage", "usableBytes" to directory.usableSpace))
            pending = null
            failedSignature = offer.signature
            return
        }
        // 送到 sink 的流格式（标记层已给 MP3 设了 padding 下限）：sink 在早结束的流尾裁掉 padding 个样本，
        // 平台 MP3 解码器输出又相对原始样本延迟 529。渲染据此算出 A 最后可闻的样本。
        val aFormat = player.audioFormat
        val outgoingPaddingFrames = if (outgoingEntry == null) aFormat?.encoderPadding ?: 0 else 0
        val outgoingDecoderDelayFrames = if (outgoingEntry == null && aFormat?.sampleMimeType == MimeTypes.AUDIO_MPEG) {
            MP3_DECODER_DELAY_FRAMES
        } else {
            0
        }
        // 伴奏轨：上一首是拼接条目（R_B）时源坐标已变，但回归段之后 R_B 与原声逐样本一致，伴奏窗口的起点按常数偏移换算；
        // 窗口落在回归段内（极短的歌）就不用。2026-10-28 真机：之前整条 Mixtape 除第一个接缝外上一首全是拼接条目，伴奏从没用上。
        val outgoingStem = offer.outgoingStem?.takeIf { it.exists() }?.let { stem ->
            if (outgoingEntry == null) stem else stem.mapStartMs { outgoingEntry.spliced.itemMsForSource(it) }
        }
        val incomingStem = offer.incomingStem?.takeIf { it.exists() }
        if (offer.mixtapeStationId != null && (outgoingStem?.next == null || incomingStem == null)) {
            record("st_commit_skipped", offer, mapOf("reason" to "mixtape-layers-unavailable"))
            failedSignature = offer.signature
            pending = null
            return
        }
        val args = JSONObject()
            .put(
                "outgoing",
                JSONObject()
                    .put("trackId", if (outgoingEntry != null) 0L else offer.outgoingTrackId)
                    .put("url", offer.outgoingUrl)
                    .put("cacheKey", offer.outgoingCacheKey ?: offer.outgoingUrl)
                    .apply { outgoingLocal?.let { put("path", it) } }
                    .put("startMs", outgoingStartMs)
                    .put("gapless", false)
                    .put("gain", if (outgoingEntry != null) 1.0 else offer.outgoingGain.toDouble())
                    .put("stemGain", outgoingEntry?.incomingGain?.toDouble() ?: 1.0)
                    .apply { outgoingStem?.let { put("stem", it.toJson()) } },
            )
            .put(
                "incoming",
                JSONObject()
                    .put("trackId", offer.incomingTrackId)
                    .put("url", offer.incomingUrl)
                    .put("cacheKey", offer.incomingCacheKey ?: offer.incomingUrl)
                    .apply { localFilePath(offer.nextItem)?.let { put("path", it) } }
                    .put("startMs", offer.incomingStartSourceMs)
                    .put("gapless", true)
                    .put("gain", offer.incomingGain.toDouble())
                    .apply { incomingStem?.let { put("stem", it.toJson()) } },
            )
            .put("incomingEndMs", incomingEndMs ?: JSONObject.NULL)
            .put("bridgeOnly", offer.normalPlayback)
            .put("floatOutput", offer.normalPlayback && outputPcmEncoding() == C.ENCODING_PCM_FLOAT)
            .put("outgoingPaddingFrames", outgoingPaddingFrames)
            .put("outgoingDecoderDelayFrames", outgoingDecoderDelayFrames)
            .put("durationMs", offer.durationMs)
            .put("tempoRatio", offer.tempoRatio ?: JSONObject.NULL)
            .put("outgoingBeatMs", offer.outgoingBeatMs ?: JSONObject.NULL)
            .put("incomingPitchSemitones", offer.incomingPitchSemitones)
            .put("incomingRecoveryMs", offer.incomingRecoveryMs)
            .put("eventAnchorT", offer.eventAnchorT?.toDouble() ?: JSONObject.NULL)
            .put("outgoingVocalUntilMs", offer.outgoingVocalUntilSourceMs ?: JSONObject.NULL)
            .put("incomingVocalFromMs", offer.incomingVocalFromSourceMs ?: JSONObject.NULL)
            .put("style", JSONObject(offer.styleJson))
            .put("outputPath", output.path)
        renderingSignature = offer.signature
        if (offer.normalPlayback) {
            nextAttemptAtMs = 0L
            normalAttempts++
        }
        record(
            "st_render_start", offer,
            mapOf(
                "leadMs" to leadMs,
                "renderId" to renderId,
                "outgoingStem" to (outgoingStem != null),
                "incomingStem" to (incomingStem != null),
                "outgoingStemSkipped" to (offer.outgoingStem != null && outgoingStem == null),
                "vocalGuardUntilMs" to offer.outgoingVocalUntilSourceMs,
                "vocalGuardFromMs" to offer.incomingVocalFromSourceMs,
            ),
        )
        val startedAt = SystemClock.elapsedRealtime()
        renderJob = scope.launch {
            var retryable = true
            val result = try {
                render(offer.signature.hashCode().toLong(), args)
            } catch (e: CancellationException) {
                output.delete()
                throw e
            } catch (e: Exception) {
                retryable = when (e) {
                    is RustBridgeException -> e.command == "media_cache_audio_read" || e.retryable
                    else -> e is java.io.IOException
                }
                record("st_render_failed", offer, mapOf("errorType" to e::class.java.simpleName, "message" to e.message?.take(240)))
                null
            }
            onRenderFinished(offer, renderId, output, result, SystemClock.elapsedRealtime() - startedAt, retryable)
        }
    }

    private fun onRenderFinished(
        offer: Offer, renderId: String, output: File, result: SplicedTransition?, elapsedMs: Long, retryable: Boolean,
    ) {
        if (pending !== offer || renderingSignature != offer.signature) {
            output.delete()
            return
        }
        renderingSignature = null
        renderJob = null
        if (result == null || !File(result.path).isFile) {
            output.delete()
            if (retryable && offer.normalPlayback && normalAttempts < 3 && offerStillLive(offer)) {
                val leadMs = offer.outgoingStartSourceMs - currentSourcePositionMs()
                if (leadMs > RENDER_MIN_LEAD_MS) {
                    val backoffMs = minOf(normalAttempts * 2_000L, leadMs - RENDER_MIN_LEAD_MS)
                    nextAttemptAtMs = SystemClock.elapsedRealtime() + backoffMs
                    return
                }
            }
            pending = null
            failedSignature = offer.signature
            return
        }
        recordRender(
            "st_render_ready",
            offer,
            renderId,
            result,
            mapOf(
                "elapsedMs" to elapsedMs,
                "leadMs" to (offer.outgoingStartSourceMs - currentSourcePositionMs()),
                "totalMs" to result.totalMs.roundToLong(),
                "overlapMs" to result.overlapMs.roundToLong(),
                "bytes" to File(result.path).length(),
                "sampleRate" to result.sampleRate,
                "incomingSampleRate" to result.incomingSampleRate,
                "resampled" to result.resampled,
                "mixtapeLayersApplied" to result.mixtapeLayersApplied,
                "cutMs" to "%.1f".format(result.outgoingCutMs),
                "clipEndUs" to result.outgoingClipEndUs,
                "decodeMs" to result.decodeMs,
                "stretchMs" to result.stretchMs,
                "writeMs" to result.writeMs,
                "tempoRatio" to result.tempoRatio?.let { "%.4f".format(it) },
                "limiterReductionDb" to "%.1f".format(result.limiterReductionDb),
                "beatPhaseLagMs" to result.beatPhaseLagMs?.let { "%.1f".format(it) },
                "beatPhaseShiftMs" to "%.1f".format(result.beatPhaseShiftMs),
                "beatPhaseResidualMs" to result.beatPhaseResidualMs?.let { "%.1f".format(it) },
                "beatPhaseConfidence" to "%.2f".format(result.beatPhaseConfidence),
                "windowGainDb" to "%.1f".format(result.windowGainDb),
                "audibleOverlapMs" to result.audibleOverlapMs?.roundToLong(),
                "outgoingCutLevelDb" to result.outgoingCutLevelDb,
            ),
        )
        // DJ 对拍自检：两边确实有鼓点（置信度够）而校正后仍对不上，就不提交这次对拍，让规划器换不对拍的接法。
        val residual = result.beatPhaseResidualMs
        // 允许不同采样率交接，仍要求原生实际应用两侧分轨，并复查窗口在源时间轴上的覆盖。
        val mixtapeIssue = if (offer.mixtapeStationId != null) {
            val entry = SpliceItems.renderId(offer.currentItem)?.let { entries[it] }
            val aCut = if (entry == null) result.outgoingCutMs else entry.spliced.sourceMsAt(result.outgoingCutMs.roundToLong()).toDouble()
            val bStart = result.timeMap.firstOrNull()?.second ?: result.incomingStartSourceMs
            when {
                !result.mixtapeLayersApplied ||
                    offer.outgoingStem?.coversWindow(aCut, result.overlapMs) != true ||
                    offer.incomingStem?.coversWindow(bStart, result.overlapMs) != true -> "mixtape-layers-unavailable"
                offer.mixtapeVocalSafety?.invoke(aCut.roundToLong(), bStart.roundToLong(), result.overlapMs.roundToLong()) == false ->
                    "mixtape-vocal-window"
                offer.styleId == TransitionPlanner.MIXTAPE_RHYTHMIC_STYLE &&
                    !TransitionPlanner.mixtapeBeatPhaseAcceptable(result.beatPhaseConfidence, residual) -> "beat-phase-unconfirmed"
                else -> null
            }
        } else null
        if (mixtapeIssue != null) {
            record("st_commit_skipped", offer, mapOf("reason" to mixtapeIssue, "resampled" to result.resampled,
                "mixtapeLayersApplied" to result.mixtapeLayersApplied))
            File(result.path).delete()
            failedSignature = offer.signature
            if (pending?.signature == offer.signature) pending = null
            return
        }
        val artRejected = !TransitionPlanner.mixtapeLimiterAcceptable(result.limiterReductionDb) ||
            !TransitionPlanner.mixtapeCutAudible(result.outgoingCutLevelDb) ||
            !TransitionPlanner.mixtapeOverlapAcceptable(offer.styleId, offer.durationMs, result.audibleOverlapMs)
        if (offer.mixtapeStationId != null &&
            (result.tempoRatio != null || artRejected)
        ) {
            record("st_commit_skipped", offer, mapOf("reason" to "mixtape-render-quality",
                "limiterReductionDb" to result.limiterReductionDb, "audibleOverlapMs" to result.audibleOverlapMs))
            File(result.path).delete()
            failedSignature = offer.signature
            if (pending?.signature == offer.signature) pending = null
            return
        }
        if (offer.beatmatched && residual != null && beatPhaseRejected(result.beatPhaseConfidence, residual)) {
            record(
                "st_commit_skipped",
                offer,
                mapOf(
                    "reason" to "beat-phase",
                    "residualMs" to "%.1f".format(residual),
                    "confidence" to "%.2f".format(result.beatPhaseConfidence),
                ),
            )
            File(result.path).delete()
            failedSignature = offer.signature
            if (pending?.signature == offer.signature) pending = null
            onBeatmatchRejected?.invoke(offer.pairKey, offer.styleId)
            return
        }
        if (pending?.signature != offer.signature || committed != null) {
            File(result.path).delete()
            return
        }
        ready = offer to result
        onTick()
    }

    private fun commit(offer: Offer, spliced: SplicedTransition) {
        val aSource = sourceFactory.playingSource(offer.currentItem.mediaId, offer.currentItem)
        ready = null
        pending = null
        if (offer.normalPlayback) failedSignature = offer.signature
        // 已播放过拼接的 A 使用文件内坐标，最终截止时间要按帧对齐后的实际切点核算。
        val cutSourceMs = SpliceItems.renderId(offer.currentItem)?.let { entries[it] }?.takeUnless { it.hasOriginalTail }
            ?.spliced?.sourceMsAt(spliced.outgoingCutMs.roundToLong())
            ?: spliced.outgoingCutMs.roundToLong()
        val leadMs = cutSourceMs - currentSourcePositionMs()
        val aIndex = player.currentMediaItemIndex
        val bIndex = player.nextMediaItemIndex
        // 过渡使用 A 的采样率和立体声。两首采样率不同时走原曲换曲，避免在 B 的曲中重新配置输出。
        val aFormat = player.audioFormat
        val tailRateDiffers = offer.normalPlayback && spliced.incomingSampleRate != spliced.sampleRate
        if (tailRateDiffers || (aFormat != null && (aFormat.channelCount != 2 || aFormat.sampleRate != spliced.sampleRate))) {
            record(
                "st_commit_skipped",
                offer,
                mapOf("reason" to "output-format", "channels" to aFormat?.channelCount, "sampleRate" to aFormat?.sampleRate,
                    "incomingSampleRate" to spliced.incomingSampleRate),
            )
            File(spliced.path).delete()
            return
        }
        // VBR MP3 只要 extractor seek 过（拖动、续播、头裁剪起播），时间戳来自 TOC 插值，按帧号裁剪会错位。
        if (spliced.outgoingVbr &&
            (currentItemSeeked || offer.currentItem.clippingConfiguration.startPositionMs > 0L)
        ) {
            record("st_commit_skipped", offer, mapOf("reason" to "vbr-seeked"))
            File(spliced.path).delete()
            return
        }
        if (aSource == null || leadMs < COMMIT_MIN_LEAD_MS || bIndex == C.INDEX_UNSET || !offerStillLive(offer)) {
            record(
                "st_commit_skipped",
                offer,
                mapOf("reason" to if (aSource == null) "outgoing-source-ambiguous" else "pair-not-live"),
            )
            File(spliced.path).delete()
            return
        }
        val renderId = File(spliced.path).nameWithoutExtension
        val original = player.getMediaItemAt(bIndex)
        if (offer.normalPlayback && (!spliced.incomingEndSourceMs.isFinite() || spliced.totalMs <= 0 ||
                (SpliceItems.originalEndUs(original) ?: 0L) <= spliced.incomingEndSourceMs * 1000.0)) {
            failedSignature = offer.signature
            File(spliced.path).delete()
            return
        }
        val entry = Entry(
            renderId = renderId,
            pairKey = offer.pairKey,
            spliced = spliced,
            file = File(spliced.path),
            originalItem = original,
            hasOriginalTail = offer.normalPlayback,
            incomingGain = offer.incomingGain,
            outgoingMediaId = offer.currentItem.mediaId,
            outgoingOriginalDurationMs = player.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: 0L,
            outgoingSource = java.lang.ref.WeakReference(aSource),
        )
        entries[renderId] = entry
        val extras = Bundle(original.mediaMetadata.extras ?: Bundle()).apply {
            putString(SpliceItems.EXTRA_RENDER_ID, renderId)
            putString(SpliceItems.EXTRA_ORIGINAL_URI, original.localConfiguration?.uri?.toString())
            putString(SpliceItems.EXTRA_ORIGINAL_CACHE_KEY, original.localConfiguration?.customCacheKey)
        }
        val rendered = MediaItem.Builder()
            .setMediaId(original.mediaId)
            .setUri(Uri.fromFile(entry.file))
            .setMediaMetadata(original.mediaMetadata.buildUpon().setExtras(extras).build())
            .setRequestMetadata(original.requestMetadata)
            .build()
        val spliceItem = if (entry.hasOriginalTail) {
            SpliceItems.withOriginalTail(rendered, original, entry.bridgeDurationUs, entry.resumeSourceUs)
        } else rendered
        // 实时过渡若已 arm / 在准备（B 还没出声），先让它退出，这一对由拼接接手。
        onCommitting?.invoke(offer.pairKey)
        // 先登记提交再替换：replaceMediaItem 会同步回调 onTimelineChanged → retireInactive，
        // 那时还没登记的话，新条目“既不在播也未提交”，会被当场换回原曲、删掉文件，随后整对撤销。
        committed = Commit(entry, offer, cutSourceMs)
        committedEndUs[offer.currentItem.mediaId] = spliced.outgoingClipEndUs
        aSource.setDynamicEndUs(spliced.outgoingClipEndUs)
        try {
            player.replaceMediaItem(bIndex, spliceItem)
        } catch (failure: RuntimeException) {
            uncommit("queue-replacement-failed")
            record("st_commit_skipped", offer, mapOf("reason" to failure.javaClass.simpleName))
            return
        }
        recordRender(
            "st_commit",
            offer,
            renderId,
            spliced,
            mapOf("leadMs" to leadMs, "aIndex" to aIndex, "bIndex" to bIndex, "clipEndUs" to spliced.outgoingClipEndUs),
        )
    }

    /** 撤销提交：A 恢复原结束点，R_B 换回原始 B。只在切点前足够早时安全。 */
    fun uncommit(reason: String) {
        val c = committed ?: return
        committed = null
        committedEndUs.remove(c.offer.currentItem.mediaId)
        c.entry.outgoingSource.get()?.setDynamicEndUs(null)
        val index = indexOfRender(c.entry.renderId)
        if (index != C.INDEX_UNSET) runCatching { player.replaceMediaItem(index, c.entry.originalItem) }
        record("st_uncommit", c.offer, mapOf("reason" to reason, "renderId" to c.entry.renderId))
        releaseEntry(c.entry.renderId)
    }

    private fun verifyCommitted(c: Commit) {
        if (!modeMatches(c.offer) &&
            player.currentMediaItem?.mediaId == c.offer.currentItem.mediaId &&
            c.cutSourceMs - currentSourcePositionMs() >= UNCOMMIT_MIN_LEAD_MS
        ) {
            uncommit("playback-mode-changed")
            return
        }
        val stationId = DjMode.current()?.stationId
        if (c.offer.mixtapeStationId != stationId ||
            (stationId != null && c.offer.mixtapeRevision != DjMode.revision())
        ) {
            uncommit("mixtape-session-changed")
            return
        }
        val currentId = player.currentMediaItem?.mediaId
        val onOutgoing = currentId == c.offer.currentItem.mediaId
        val aIndex = player.currentMediaItemIndex
        val nextIsSplice = onOutgoing &&
            player.nextMediaItemIndex != C.INDEX_UNSET &&
            SpliceItems.renderId(player.getMediaItemAt(player.nextMediaItemIndex)) == c.entry.renderId
        if (onOutgoing && nextIsSplice) return
        if (!onOutgoing) return
        // 队列在提交后被改（插歌/删歌/换签替换了 R_B）：切点前足够早就整对撤销。
        val leadMs = c.cutSourceMs - currentSourcePositionMs()
        if (leadMs >= UNCOMMIT_MIN_LEAD_MS) {
            uncommit("queue-changed")
        } else {
            record("st_late_queue_change", c.offer, mapOf("leadMs" to leadMs, "aIndex" to aIndex))
        }
    }

    // ---------- 播放器事件 ----------

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (reason != Player.DISCONTINUITY_REASON_SEEK && reason != Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) return
        if (newPosition.mediaItemIndex != player.currentMediaItemIndex) return
        currentItemSeeked = true
        if (oldPosition.mediaItemIndex == newPosition.mediaItemIndex && newPosition.positionMs < oldPosition.positionMs) {
            failedSignature = null
        }
        SpliceItems.renderId(player.currentMediaItem)?.let { entries[it] }?.let { entry ->
            if (newPosition.positionMs % WAV_GRID_MS != 0L) entry.gridBroken = true
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        val renderId = SpliceItems.renderId(mediaItem)
        if (renderId != null && renderId == playingRenderId &&
            (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED || reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        ) return
        playingRenderId = renderId
        settleSeamOutcome(mediaItem, reason)
        failedSignature = null
        normalSignature = null
        // 自然接续从头开始；其它方式进入（跳歌、续播）可能从中间开始，视同 seek 过。
        currentItemSeeked = reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && player.currentPosition > 1_000L
        val c = committed
        val entry = renderId?.let { entries[it] }
        if (entry != null) {
            val isCommittedTarget = c != null && c.entry.renderId == renderId
            if (isCommittedTarget) {
                committed = null
                // 拼接已发生或被放弃：之后新建的同曲源不再继承这个结束点。
                committedEndUs.remove(c!!.offer.currentItem.mediaId)
            }
            if (isCommittedTarget && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                recordRender("st_auto_advance", c!!.offer, entry.renderId, entry.spliced)
                seamPlayed = SeamPlayed(entry.renderId, c.offer.pairKey, c.offer.styleId, SystemClock.elapsedRealtime(), c.offer.durationMs + SEAM_SKIP_GRACE_MS)
            } else {
                // 不是从上一首自然接过来（跳歌/点队列/回到历史条目）：拼接条目开头是上一首的尾巴 +
                // 下一首中段，换回原始条目从头播。
                swapBack(entry, startSourceMs = null, reason = "manual-entry")
            }
            retireInactive()
            return
        }
        if (c != null && mediaItem?.mediaId != c.offer.currentItem.mediaId) {
            uncommit("left-outgoing")
        }
        retireInactive()
    }

    /** 离开刚播过接缝的拼接条目：很快切走还是听下去了（换队列、重复模式等不算态度）。 */
    private fun settleSeamOutcome(mediaItem: MediaItem?, reason: Int) {
        val played = seamPlayed ?: return
        if (SpliceItems.renderId(mediaItem) == played.renderId) return
        seamPlayed = null
        val listenedMs = SystemClock.elapsedRealtime() - played.atMs
        val outcome = when (reason) {
            Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> DjSeamOutcome.KEPT
            Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> if (listenedMs <= played.quickSkipMs) DjSeamOutcome.SKIPPED else DjSeamOutcome.KEPT
            else -> return
        }
        onSeamOutcome?.invoke(played.pairKey, played.styleId, outcome, listenedMs)
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) retireInactive()
    }

    override fun onRepeatModeChanged(repeatMode: Int) {
        if (repeatMode != Player.REPEAT_MODE_ONE) return
        // 单曲循环：已提交的上一首会在切点被截断后从头重播；拼接条目会重放上一首的尾巴。
        val c = committed
        if (c != null && player.currentMediaItem?.mediaId == c.offer.currentItem.mediaId) uncommit("repeat-one")
        val item = player.currentMediaItem ?: return
        val entry = SpliceItems.renderId(item)?.let { entries[it] } ?: return
        swapBack(entry, startSourceMs = sourcePositionFor(item, player.currentPosition), reason = "repeat-one")
    }

    // ---------- 会话坐标映射（通知/锁屏/蓝牙/App 控制器看到的都是源时间）----------

    override fun isSpliceItem(item: MediaItem?): Boolean = SpliceItems.renderId(item)?.let { it in entries } == true

    override fun mapPositionMs(item: MediaItem?, itemPositionMs: Long): Long {
        val entry = SpliceItems.renderId(item)?.let { entries[it] } ?: return itemPositionMs
        return entry.sourcePositionMs(itemPositionMs.coerceAtLeast(0L))
    }

    override fun mapDurationMs(item: MediaItem?, itemDurationMs: Long): Long {
        if (item == null || itemDurationMs == C.TIME_UNSET) return itemDurationMs
        SpliceItems.renderId(item)?.let { entries[it] }?.let { entry ->
            if (entry.hasOriginalTail) {
                val committedDuration = committed?.takeIf { it.offer.currentItem == item }?.entry?.outgoingOriginalDurationMs
                return (committedDuration ?: itemDurationMs) + entry.sourceOffsetMs
            }
            return entry.spliced.incomingEndSourceMs.roundToLong()
        }
        val c = committed
        if (c != null && item.mediaId == c.offer.currentItem.mediaId && c.entry.outgoingOriginalDurationMs > 0L) {
            // A 已提交时仍报告原时长：曲中途时长突然变短会让进度条跳。到切点直接进入下一首。
            return c.entry.outgoingOriginalDurationMs
        }
        return itemDurationMs
    }

    /** [positionMs]：拼接条目是源坐标（会话层已映射），普通条目是条目坐标。 */
    override fun interceptSeek(mediaItemIndex: Int, positionMs: Long): Boolean {
        if (mediaItemIndex != player.currentMediaItemIndex) return false
        val item = player.currentMediaItem ?: return false
        val entry = SpliceItems.renderId(item)?.let { entries[it] }
        val targetSourceMs = if (entry != null) {
            positionMs
        } else {
            positionMs + item.clippingConfiguration.startPositionMs.coerceAtLeast(0L)
        }
        val c = committed
        if (c != null && item.mediaId == c.offer.currentItem.mediaId &&
            targetSourceMs >= c.cutSourceMs - SEEK_UNCOMMIT_GUARD_MS
        ) {
            uncommit("user-seek-near-cut")
        }
        if (entry == null) return false
        if (entry.hasOriginalTail) {
            if (positionMs * 1000L >= entry.resumeSourceUs) {
                player.seekTo(mediaItemIndex, (positionMs - entry.sourceOffsetMs).coerceAtLeast(0L))
            } else {
                swapBack(entry, startSourceMs = positionMs, reason = "seek-before-original-tail")
            }
            return true
        }
        val itemMs = entry.spliced.itemMsForSource(positionMs)
        if (itemMs != null) {
            // 落在 0.1s 网格上：WavExtractor 从 seek 点重起分块，网格对齐才能继续以它为上一首拼接。
            player.seekTo(mediaItemIndex, itemMs / WAV_GRID_MS * WAV_GRID_MS)
        } else {
            // 拖回重叠段之前：换回原始条目在对应源位置播放（用户操作本来就是一次切断）。
            swapBack(entry, startSourceMs = positionMs, reason = "seek-before-rest")
        }
        return true
    }

    /** “重播本曲”（上一首键超过 3s、seekToDefaultPosition）：拼接条目换回原始条目从头播。 */
    override fun replayCurrentFromStart(): Boolean {
        val item = player.currentMediaItem ?: return false
        val entry = SpliceItems.renderId(item)?.let { entries[it] } ?: return false
        swapBack(entry, startSourceMs = null, reason = "replay")
        return true
    }

    /** 换签/恢复替换当前条目时的基础条目：拼接条目一律换回原始条目。 */
    fun replacementBase(item: MediaItem): MediaItem = originalItem(item) ?: item

    /** 拼接条目的源位置 → 原始条目坐标；普通条目原样返回。 */
    fun originalItemPositionFromSource(item: MediaItem, sourcePositionMs: Long): Long {
        val original = originalItem(item) ?: return sourcePositionMs
        return (sourcePositionMs - original.clippingConfiguration.startPositionMs.coerceAtLeast(0L)).coerceAtLeast(0L)
    }

    /** 拼接条目的条目位置（底层播放器坐标）→ 原始条目坐标；普通条目原样返回。 */
    fun originalItemPositionFromItem(item: MediaItem, itemPositionMs: Long): Long {
        if (originalItem(item) == null) return itemPositionMs
        return originalItemPositionFromSource(item, sourcePositionFor(item, itemPositionMs))
    }

    /**
     * 手动恢复播放/换签当前曲时：拼接提交在这一首上的保护让位（撤销提交），返回之后是否仍受保护。
     * 以前这里直接放弃恢复，结果播放键成了空操作。
     */
    fun releaseForRecovery(mediaId: String): Boolean {
        if (protects(mediaId)) uncommit("manual-recovery")
        return protects(mediaId)
    }

    private fun swapBack(entry: Entry, startSourceMs: Long?, reason: String) {
        // 这个拼接条目若正是已提交的下一次拼接的上一首，先撤销那次提交（它的切点是本文件坐标）。
        val c = committed
        if (c != null && SpliceItems.renderId(c.offer.currentItem) == entry.renderId) uncommit("outgoing-swapped")
        dropPendingFor(entry.renderId)
        val index = indexOfRender(entry.renderId)
        if (index == C.INDEX_UNSET) return
        val clipStartMs = entry.originalItem.clippingConfiguration.startPositionMs.coerceAtLeast(0L)
        val itemPositionMs = ((startSourceMs ?: clipStartMs) - clipStartMs).coerceAtLeast(0L)
        val wasCurrent = index == player.currentMediaItemIndex
        runCatching {
            player.replaceMediaItem(index, entry.originalItem)
            if (wasCurrent) player.seekTo(index, itemPositionMs)
        }
        DiagnosticsLogStore.record(
            area = "automix",
            event = "st_swap_back",
            fields = mapOf("renderId" to entry.renderId, "pairKey" to entry.pairKey, "reason" to reason, "positionMs" to itemPositionMs),
        )
        releaseEntry(entry.renderId)
    }

    /** 拼接条目只在“正在播”或“已提交为下一首”时存在；离开后换回原始条目、恢复上一首结束点、删文件。 */
    private fun retireInactive() {
        if (entries.isEmpty()) return
        val currentId = currentRenderId()
        val committedId = committed?.entry?.renderId
        entries.values.filter { it.renderId != currentId && it.renderId != committedId }.toList().forEach { entry ->
            val index = indexOfRender(entry.renderId)
            if (index != C.INDEX_UNSET) runCatching { player.replaceMediaItem(index, entry.originalItem) }
            DiagnosticsLogStore.record(
                area = "automix",
                event = "st_retired",
                fields = mapOf("renderId" to entry.renderId, "pairKey" to entry.pairKey, "inPlaylist" to (index != C.INDEX_UNSET)),
            )
            releaseEntry(entry.renderId)
        }
    }

    /** 以某个拼接条目为上一首的待渲染/已渲染方案作废（那个条目已经不在了）。 */
    private fun dropPendingFor(renderId: String) {
        if (pending?.let { SpliceItems.renderId(it.currentItem) } == renderId) dropPending("outgoing-retired")
        ready?.let { (offer, _) -> if (SpliceItems.renderId(offer.currentItem) == renderId) discardReady("outgoing-retired") }
    }

    // ---------- 内部 ----------

    private fun currentSourcePositionMs(): Long {
        val item = player.currentMediaItem ?: return 0L
        return sourcePositionFor(item, player.currentPosition)
    }

    private fun sourcePositionFor(item: MediaItem, itemPositionMs: Long): Long {
        val entry = SpliceItems.renderId(item)?.let { entries[it] }
        return entry?.sourcePositionMs(itemPositionMs.coerceAtLeast(0L))
            ?: (item.clippingConfiguration.startPositionMs.coerceAtLeast(0L) + itemPositionMs.coerceAtLeast(0L))
    }

    private fun modeMatches(offer: Offer): Boolean = if (offer.normalPlayback) {
        !DjMode.isActive() && PipoGraph.repository.settings.value.smartSeamlessPlayback &&
            player.playbackParameters == androidx.media3.common.PlaybackParameters.DEFAULT
    } else DjMode.isActive()

    private fun localFilePath(item: MediaItem): String? =
        item.localConfiguration?.uri?.takeIf { it.scheme == "file" }?.path

    private fun offerStillLive(offer: Offer): Boolean {
        if (!modeMatches(offer)) return false
        val stationId = DjMode.current()?.stationId
        if (offer.mixtapeStationId != stationId || (stationId != null &&
                (offer.mixtapeRevision != DjMode.revision() || player.playbackParameters != androidx.media3.common.PlaybackParameters.DEFAULT))
        ) return false
        val currentIndex = player.currentMediaItemIndex
        val nextIndex = player.nextMediaItemIndex
        if (currentIndex == C.INDEX_UNSET || nextIndex == C.INDEX_UNSET) return false
        // 队尾回绕到第一首不拼接（续杯追加后邻接会变）；单曲循环也不拼接。
        if (nextIndex <= currentIndex || player.repeatMode == Player.REPEAT_MODE_ONE) return false
        val current = player.getMediaItemAt(currentIndex)
        val next = player.getMediaItemAt(nextIndex)
        if (offer.chatWorkbench &&
            (nextIndex != currentIndex + 1 || mixtapeSourceKey(current) != mixtapeSourceKey(offer.currentItem) ||
                mixtapeSourceKey(next) != mixtapeSourceKey(offer.nextItem))
        ) return false
        return current.mediaId == offer.currentItem.mediaId &&
            next.mediaId == offer.nextItem.mediaId &&
            !SpliceItems.isSplice(next) &&
            ((stationId == null && !offer.normalPlayback) || current.localConfiguration == offer.currentItem.localConfiguration) &&
            next.localConfiguration?.uri == offer.nextItem.localConfiguration?.uri
    }

    private fun mixtapeSourceKey(item: MediaItem): String? =
        SpliceItems.originalCacheKey(item) ?: item.localConfiguration?.customCacheKey

    private fun indexOfRender(renderId: String): Int {
        for (i in 0 until player.mediaItemCount) {
            if (SpliceItems.renderId(player.getMediaItemAt(i)) == renderId) return i
        }
        return C.INDEX_UNSET
    }

    private fun dropPending(reason: String) {
        val offer = pending ?: return
        pending = null
        if (renderingSignature == offer.signature) {
            renderJob?.cancel()
            renderJob = null
            renderingSignature = null
        }
        discardReady(reason)
    }

    private fun discardReady(reason: String) {
        val (offer, spliced) = ready ?: return
        ready = null
        File(spliced.path).delete()
        DiagnosticsLogStore.record(
            area = "automix",
            event = "st_render_discarded",
            fields = mapOf("pairKey" to offer.pairKey, "reason" to reason),
        )
    }

    private fun currentRenderId(): String? = SpliceItems.renderId(player.currentMediaItem)

    private fun releaseEntry(renderId: String) {
        val entry = entries.remove(renderId) ?: return
        entry.file.delete()
        // 这个拼接不再存在：被截短的那份上一首源（按实例）恢复原结束点；它若正在播放就不动
        // （此时它后面已经不是这个拼接条目，结束点由 verifyCommitted/离开逻辑处理）。
        // 放宽结束点只会让上一首多播，安全；只要它还是为这个拼接设的结束点就恢复。
        val source = entry.outgoingSource.get()
        if (source != null && source.dynamicEndUs == entry.spliced.outgoingClipEndUs) {
            source.setDynamicEndUs(null)
        }
    }

    private fun recordRender(
        event: String,
        offer: Offer,
        renderId: String,
        result: SplicedTransition,
        extra: Map<String, Any?> = emptyMap(),
    ) {
        val evidence = if (offer.sourceTakeId != null) {
            mapOf(
                "takeId" to offer.sourceTakeId,
                "generatedBridgeNoteCount" to offer.generatedBridgeNoteCount,
                "generatedBridgeDurationMs" to offer.generatedBridgeDurationMs,
                // 原生标记要求两侧各层均已应用，包含混入桥段的旋律层。
                "bridgeApplied" to when {
                    offer.generatedBridgeNoteCount == 0 -> false
                    offer.generatedBridgeNoteCount != null && result.mixtapeLayersApplied -> true
                    else -> null
                },
            )
        } else emptyMap()
        record(event, offer, mapOf("renderId" to renderId) + evidence + extra)
    }

    private fun record(event: String, offer: Offer, extra: Map<String, Any?>) {
        DiagnosticsLogStore.record(
            area = "automix",
            event = event,
            fields = mapOf(
                "pairKey" to offer.pairKey,
                "style" to offer.styleId,
                "cutSourceMs" to offer.outgoingStartSourceMs,
                "entrySourceMs" to offer.incomingStartSourceMs,
                "durationMs" to offer.durationMs,
            ) + extra,
        )
    }

    companion object {
        private const val NORMAL_COMMIT_LEAD_MS = 20_000L
        private const val SEAM_SKIP_GRACE_MS = 20_000L
        /** 距切点这么近才开始渲染（渲染要解码并写完整首 B，太早做被跳过就白做）。 */
        const val RENDER_START_LEAD_MS = 60_000L
        /** 渲染实测约 0.5s，低于 [COMMIT_MIN_LEAD_MS] 就来不及提交；试听时拖到切点前几秒也要能用真正的接缝（2026-10-28）。 */
        const val RENDER_MIN_LEAD_MS = 6_000L
        private const val NORMAL_FINAL_RETRY_LEAD_MS = NORMAL_COMMIT_LEAD_MS + RENDER_MIN_LEAD_MS
        /** 提交的最晚时刻：读取期在切点前约 0.25–0.75s 才越过 E，留足余量。 */
        const val COMMIT_MIN_LEAD_MS = 4_000L
        const val UNCOMMIT_MIN_LEAD_MS = 1_500L
        const val SEEK_UNCOMMIT_GUARD_MS = 3_000L
        const val WAV_GRID_MS = 100L
        const val MIN_FREE_SPACE_BYTES = 512L * 1024L * 1024L
        /** 对拍自检门槛：校正后低频起音相位残差超过 15ms、且相关峰值说明两边确实都有鼓点，就不提交。 */
        const val BEAT_PHASE_MAX_RESIDUAL_MS = 15.0
        const val BEAT_PHASE_MIN_CONFIDENCE = 0.25

        /**
         * 置信度够高才按残差否决：置信度低说明接缝里没有稳定鼓点可测，残差只是噪声
         * （2026-10-28 真机：同一对歌三次渲染 81/117/47ms，鼓点弱到听不出对不对拍），据此否决只会把能用的长融合全换成短交叉。
         */
        fun beatPhaseRejected(confidence: Double, residualMs: Double): Boolean =
            confidence >= BEAT_PHASE_MIN_CONFIDENCE && abs(residualMs) > BEAT_PHASE_MAX_RESIDUAL_MS
    }
}

/** 会话层（MediaSession 看到的播放器）坐标映射：拼接条目对外显示 B 的源时间。 */
internal interface SpliceSessionMapping {
    fun isSpliceItem(item: MediaItem?): Boolean
    fun replayCurrentFromStart(): Boolean
    fun mapPositionMs(item: MediaItem?, itemPositionMs: Long): Long
    fun mapDurationMs(item: MediaItem?, itemDurationMs: Long): Long
    /** 返回 true = 已处理（不再转发给底层播放器）。 */
    fun interceptSeek(mediaItemIndex: Int, positionMs: Long): Boolean
}

/** 进程内唯一协调器（ViewModel 的替换保护、服务内各处换算都从这里取）。 */
internal object SpliceRuntime {
    @Volatile
    var coordinator: SpliceCoordinator? = null

    fun protects(mediaId: String): Boolean = coordinator?.protects(mediaId) == true
}
