package app.pipo.nativeapp.playback.splice

import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.ClippingMediaPeriod
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.dj.DjMode
import app.pipo.nativeapp.playback.SeamlessRuntimeFlags
import kotlin.math.max
import kotlin.math.min

/**
 * 可在播放中设定结束点的裁剪源（Media3 的 ClippingMediaSource 是 final、起止点不可变）。
 *
 * - 静态起止点来自条目的 ClippingConfiguration（去头尾静音），动态结束点由拼接提交时设定：
 *   当前曲在切点 E 结束，gapless 前进到渲染好的拼接条目。
 * - ClippingSampleStream 每次读样本都读最新的 endUs，所以在读取期越过 E 之前缩短结束点
 *   不会触发 seek；更新必须在播放线程上做（[setDynamicEndUs] 自动投递）。
 * - 时间线窗口的 MediaItem 必须是原条目（带头尾裁剪配置）：播放器 getMediaItemAt 读的是它，
 *   歌词/切歌规划都靠它换算源坐标。
 * - 开启单播放器拼接时补偿 MP3 解码器的尾部填充，渲染端据此对齐切点。拼接 WAV 额外带 [StreamTag]。
 */
@UnstableApi
internal class DynamicClippingMediaSource(
    child: MediaSource,
    private var originalItem: MediaItem,
    private val tag: StreamTag?,
    initialDynamicEndUs: Long?,
    private val clipPcmSamples: Boolean = false,
    private val initialChildTimeline: Timeline? = null,
    private val staticStartUs: Long = Util.msToUs(originalItem.clippingConfiguration.startPositionMs.coerceAtLeast(0L)),
    private val staticEndUs: Long = Util.msToUs(originalItem.clippingConfiguration.endPositionMs),
) : WrappingMediaSource(child) {
    @Volatile
    var dynamicEndUs: Long? = initialDynamicEndUs
        private set
    private val periods = ArrayList<ClippingMediaPeriod>()
    private var childTimeline: Timeline? = null

    /** 有活动 period（正在播或已预加载）：同一首歌在队列里出现多份时据此找出正在播的那份。 */
    @Volatile
    var hasActivePeriod: Boolean = false
        private set

    @Volatile
    private var playbackHandler: Handler? = null

    override fun getMediaItem(): MediaItem = originalItem

    override fun getInitialTimeline(): Timeline? =
        (mediaSource.initialTimeline ?: initialChildTimeline)
            ?.let { ClippedTimeline(it, staticStartUs, effectiveEndUs(), originalItem) }

    override fun canUpdateMediaItem(mediaItem: MediaItem): Boolean =
        mediaItem.clippingConfiguration == originalItem.clippingConfiguration &&
            mediaItem.localConfiguration == originalItem.localConfiguration &&
            SpliceItems.renderId(mediaItem) == SpliceItems.renderId(originalItem)

    override fun updateMediaItem(mediaItem: MediaItem) {
        originalItem = mediaItem
        mediaSource.updateMediaItem(
            mediaItem.buildUpon().setClippingConfiguration(MediaItem.ClippingConfiguration.UNSET).build(),
        )
    }

    override fun prepareSourceInternal() {
        playbackHandler = Handler(Looper.myLooper() ?: Looper.getMainLooper())
        super.prepareSourceInternal()
    }

    override fun releaseSourceInternal() {
        super.releaseSourceInternal()
        childTimeline = null
        playbackHandler = null
    }

    override fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
        childTimeline = newTimeline
        refreshClipped()
    }

    /** 设定/撤销动态结束点（源坐标微秒，null = 恢复静态结束点）。线程安全，实际在播放线程生效。 */
    fun setDynamicEndUs(endUs: Long?) {
        val handler = playbackHandler
        if (handler == null) {
            dynamicEndUs = endUs
            return
        }
        handler.post {
            dynamicEndUs = endUs
            refreshClipped()
        }
    }

    private fun effectiveEndUs(): Long {
        val dynamic = dynamicEndUs ?: return staticEndUs
        return if (staticEndUs == C.TIME_END_OF_SOURCE) dynamic else min(dynamic, staticEndUs)
    }

    private fun refreshClipped() {
        val timeline = childTimeline ?: return
        val endUs = effectiveEndUs()
        periods.forEach { it.updateClipping(staticStartUs, endUs) }
        refreshSourceInfo(ClippedTimeline(timeline, staticStartUs, endUs, originalItem))
    }

    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod {
        val clipping = ClippingMediaPeriod(mediaSource.createPeriod(id, allocator, startPositionUs), true, staticStartUs, effectiveEndUs())
        periods += clipping
        hasActivePeriod = true
        // 标记层必须在裁剪层外面：ClippingSampleStream 读格式时会按结束点改 padding，最终值以外层为准。
        val pcmClip = PcmClip(startUs = if (clipPcmSamples) staticStartUs else 0L) {
            if (clipPcmSamples || (dynamicEndUs != null && !DjMode.isActive())) effectiveEndUs()
            else C.TIME_END_OF_SOURCE
        }
        return TaggingMediaPeriod(clipping, tag, pcmClip)
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        val clipping = (mediaPeriod as TaggingMediaPeriod).inner as ClippingMediaPeriod
        periods.remove(clipping)
        hasActivePeriod = periods.isNotEmpty()
        mediaSource.releasePeriod(clipping.mediaPeriod)
    }
}

/** 与 Media3 ClippingTimeline 同语义（它是私有类）：窗口起点偏移 startUs、时长 = end − start。 */
private class ClippedTimeline(
    timeline: Timeline,
    private val startUs: Long,
    endUs: Long,
    private val mediaItem: MediaItem,
) : ForwardingTimeline(timeline) {
    private val endUs: Long
    private val durationUs: Long
    private val isDynamic: Boolean

    init {
        val window = timeline.getWindow(0, Window())
        var resolvedEndUs = if (endUs == C.TIME_END_OF_SOURCE) window.durationUs else max(0L, endUs)
        if (window.durationUs != C.TIME_UNSET && resolvedEndUs != C.TIME_UNSET && resolvedEndUs > window.durationUs) {
            resolvedEndUs = window.durationUs
        }
        this.endUs = resolvedEndUs
        durationUs = if (resolvedEndUs == C.TIME_UNSET) C.TIME_UNSET else max(0L, resolvedEndUs - startUs)
        isDynamic = window.isDynamic &&
            (resolvedEndUs == C.TIME_UNSET || (window.durationUs != C.TIME_UNSET && resolvedEndUs == window.durationUs))
    }

    override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
        timeline.getWindow(0, window, 0)
        // 子源发布的是去掉裁剪配置的条目；对外必须是原条目（含 ClippingConfiguration 与 extras）。
        window.mediaItem = mediaItem
        window.positionInFirstPeriodUs += startUs
        window.durationUs = durationUs
        window.isDynamic = isDynamic
        if (window.defaultPositionUs != C.TIME_UNSET) {
            var position = max(window.defaultPositionUs, startUs)
            if (endUs != C.TIME_UNSET) position = min(position, endUs)
            window.defaultPositionUs = position - startUs
        }
        val startMs = Util.usToMs(startUs)
        if (window.presentationStartTimeMs != C.TIME_UNSET) window.presentationStartTimeMs += startMs
        if (window.windowStartTimeMs != C.TIME_UNSET) window.windowStartTimeMs += startMs
        return window
    }

    override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
        timeline.getPeriod(0, period, setIds)
        val positionInClippedWindowUs = period.positionInWindowUs - startUs
        val periodDurationUs = if (durationUs == C.TIME_UNSET) C.TIME_UNSET else durationUs - positionInClippedWindowUs
        return period.set(period.id, period.uid, 0, periodDurationUs, positionInClippedWindowUs)
    }
}

/**
 * 给每个 SampleStream 套一层：
 * - 拼接条目读到格式时附上 [StreamTag]；
 * - MP3 的 encoderPadding 至少 529：Android MP3 解码器开头吞掉 529 个样本、EOS 时补 529 个零，
 *   无 LAME 标签或被裁剪清零 padding 的流会在结尾多出约 12ms 静音（拼接接缝处就是断口）。
 */
@UnstableApi
private class TaggingMediaPeriod(
    val inner: MediaPeriod,
    private val tag: StreamTag?,
    private val pcmClip: PcmClip,
) : MediaPeriod, MediaPeriod.Callback {
    private var callback: MediaPeriod.Callback? = null

    override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
        this.callback = callback
        inner.prepare(this, positionUs)
    }

    override fun maybeThrowPrepareError() = inner.maybeThrowPrepareError()
    override fun getTrackGroups(): TrackGroupArray = inner.trackGroups

    override fun selectTracks(
        selections: Array<out ExoTrackSelection?>,
        mayRetainStreamFlags: BooleanArray,
        streams: Array<SampleStream?>,
        streamResetFlags: BooleanArray,
        positionUs: Long,
    ): Long {
        val innerStreams = arrayOfNulls<SampleStream>(streams.size)
        for (i in streams.indices) innerStreams[i] = (streams[i] as? TaggingSampleStream)?.inner ?: streams[i]
        val result = inner.selectTracks(selections, mayRetainStreamFlags, innerStreams, streamResetFlags, positionUs)
        for (i in streams.indices) {
            val stream = innerStreams[i]
            val existing = streams[i] as? TaggingSampleStream
            streams[i] = when {
                stream == null -> null
                existing != null && existing.inner === stream -> existing
                else -> TaggingSampleStream(stream, tag, pcmClip)
            }
        }
        return result
    }

    override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) = inner.discardBuffer(positionUs, toKeyframe)
    override fun readDiscontinuity(): Long = inner.readDiscontinuity()
    override fun seekToUs(positionUs: Long): Long = inner.seekToUs(positionUs)
    override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long =
        inner.getAdjustedSeekPositionUs(positionUs, seekParameters)
    override fun getBufferedPositionUs(): Long = inner.bufferedPositionUs
    override fun getNextLoadPositionUs(): Long = inner.nextLoadPositionUs
    override fun continueLoading(loadingInfo: LoadingInfo): Boolean = inner.continueLoading(loadingInfo)
    override fun isLoading(): Boolean = inner.isLoading
    override fun reevaluateBuffer(positionUs: Long) = inner.reevaluateBuffer(positionUs)

    override fun onPrepared(mediaPeriod: MediaPeriod) {
        callback?.onPrepared(this)
    }

    override fun onContinueLoadingRequested(source: MediaPeriod) {
        callback?.onContinueLoadingRequested(this)
    }
}

private class PcmClip(val startUs: Long, val endUs: () -> Long)

@UnstableApi
private class TaggingSampleStream(
    val inner: SampleStream,
    private val tag: StreamTag?,
    private val pcmClip: PcmClip,
) : SampleStream {
    private var sampleRate = 0
    private var bytesPerFrame = 0
    override fun isReady(): Boolean = inner.isReady
    override fun maybeThrowError() = inner.maybeThrowError()
    override fun skipData(positionUs: Long): Int = inner.skipData(positionUs)
    override fun getFlags(): Int = inner.flags

    override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
        val result = inner.readData(formatHolder, buffer, readFlags)
        if (result == C.RESULT_FORMAT_READ) {
            val format = formatHolder.format
            if (format != null) {
                sampleRate = format.sampleRate
                bytesPerFrame = if (format.sampleMimeType == MimeTypes.AUDIO_RAW &&
                    format.channelCount > 0 && Util.isEncodingLinearPcm(format.pcmEncoding))
                    Util.getPcmFrameSize(format.pcmEncoding, format.channelCount) else 0
                val mp3PaddingFloor = format.sampleMimeType == MimeTypes.AUDIO_MPEG &&
                    format.encoderPadding < MP3_DECODER_DELAY_FRAMES &&
                    (DjMode.isActive() || (SeamlessRuntimeFlags.current.singlePlayerSpliceEnabled &&
                        PipoGraph.repository.settings.value.smartSeamlessPlayback))
                if (tag != null || mp3PaddingFloor) {
                    formatHolder.format = format.buildUpon()
                        .apply { if (mp3PaddingFloor) setEncoderPadding(MP3_DECODER_DELAY_FRAMES) }
                        .apply { if (tag != null) setCustomData(tag) }
                        .build()
                }
            }
        }
        if (result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream &&
            bytesPerFrame > 0 && sampleRate > 0 &&
            readFlags and (SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA) == 0) {
            val endUs = pcmClip.endUs()
            if (pcmClip.startUs == 0L && endUs == C.TIME_END_OF_SOURCE) return result
            val data = buffer.data ?: return result
            // WavExtractor groups PCM into ~100 ms buffers. ClippingMediaPeriod only rejects
            // buffers whose timestamp is past the end; trim the intersecting buffer itself.
            // Round absolute frame indices consistently so adjacent chapters partition the PCM.
            val firstFrame = pcmFrameAt(buffer.timeUs, sampleRate)
            val frames = data.position() / bytesPerFrame
            val first = (pcmFrameAt(pcmClip.startUs, sampleRate) - firstFrame).coerceIn(0L, frames.toLong()).toInt()
            val last = if (endUs == C.TIME_END_OF_SOURCE) frames else
                (pcmFrameAt(endUs, sampleRate) - firstFrame).coerceIn(0L, frames.toLong()).toInt()
            if (last <= first) {
                buffer.clear()
                return C.RESULT_NOTHING_READ
            }
            if (first > 0 || last < frames) {
                data.flip()
                data.limit(last * bytesPerFrame)
                data.position(first * bytesPerFrame)
                data.compact() // Keep DecoderInputBuffer's write-mode convention until the renderer flips it.
            }
            if (first > 0) buffer.timeUs = (firstFrame + first) * 1_000_000L / sampleRate
            buffer.timeUs = max(pcmClip.startUs, buffer.timeUs)
        }
        return result
    }
}

internal fun pcmFrameAt(timeUs: Long, sampleRate: Int): Long =
    (timeUs * sampleRate + 500_000L) / 1_000_000L

/** Android 平台 MP3 解码器（c2.android.mp3.decoder）固定的输出延迟。 */
internal const val MP3_DECODER_DELAY_FRAMES = 529
