package app.pipo.nativeapp.playback.splice

import android.content.Context
import android.net.Uri
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MaskingMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.wav.WavExtractor
import java.lang.ref.WeakReference

/**
 * 主播放器的媒体源工厂。本地 WAV 直接读文件，原声沿用播放缓存。
 * 普通拼接在一个队列窗口内依次播放 WAV 和可动态裁剪的原声尾段。
 */
@UnstableApi
internal class SpliceMediaSourceFactory(
    context: Context,
    private val cacheDataSourceFactory: DataSource.Factory,
    private val committedEndUs: (MediaItem) -> Long?,
) : MediaSource.Factory {
    private val streamingFactory = DefaultMediaSourceFactory(cacheDataSourceFactory)
    private val localFactory = DefaultMediaSourceFactory(DefaultDataSource.Factory(context))
    private val sourcesByMediaId = HashMap<String, MutableList<RegisteredSource>>()
    private var drmSessionManagerProvider: DrmSessionManagerProvider? = null
    private var loadErrorHandlingPolicy: LoadErrorHandlingPolicy? = null

    private data class RegisteredSource(
        val renderId: String?,
        val source: WeakReference<DynamicClippingMediaSource>,
    )

    override fun setDrmSessionManagerProvider(drmSessionManagerProvider: DrmSessionManagerProvider): MediaSource.Factory {
        this.drmSessionManagerProvider = drmSessionManagerProvider
        streamingFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
        localFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
        return this
    }

    override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: LoadErrorHandlingPolicy): MediaSource.Factory {
        this.loadErrorHandlingPolicy = loadErrorHandlingPolicy
        streamingFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        localFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        return this
    }

    override fun getSupportedTypes(): IntArray = streamingFactory.supportedTypes

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        SpliceItems.originalTail(mediaItem)?.let { return createOriginalTailSource(mediaItem, it) }
        val splice = SpliceItems.isSplice(mediaItem)
        val studio = mediaItem.mediaId.startsWith("studio-mixtape:")
        val child = (if (splice || studio) localFactory else streamingFactory).createMediaSource(unclipped(mediaItem))
        val source = DynamicClippingMediaSource(
            child = child,
            originalItem = mediaItem,
            tag = if (splice || studio) StreamTag(gainLinear = 1f) else null,
            initialDynamicEndUs = if (splice || studio) null else committedEndUs(mediaItem),
            clipPcmSamples = studio && app.pipo.nativeapp.playback.PlayerMediaFactory.studioSliceFrom(mediaItem.mediaMetadata) != null,
        )
        register(mediaItem, source)
        return source
    }

    private fun createOriginalTailSource(item: MediaItem, splice: SpliceItems.OriginalTail): MediaSource {
        val bridgeChild = MaskingMediaSource(localFactory.createMediaSource(unclipped(item)), false)
        val bridge = DynamicClippingMediaSource(
            child = bridgeChild,
            originalItem = item,
            tag = StreamTag(gainLinear = 1f),
            initialDynamicEndUs = null,
            initialChildTimeline = bridgeChild.timeline,
            staticStartUs = 0L,
            staticEndUs = splice.bridgeDurationUs,
        )
        val original = splice.original
        val tailFactory = DefaultMediaSourceFactory(cacheDataSourceFactory, OriginalTailExtractorsFactory(splice.resumeSourceUs))
        drmSessionManagerProvider?.let(tailFactory::setDrmSessionManagerProvider)
        loadErrorHandlingPolicy?.let(tailFactory::setLoadErrorHandlingPolicy)
        val originalChild = MaskingMediaSource(tailFactory.createMediaSource(unclipped(original)), false)
        val tail = DynamicClippingMediaSource(
            child = originalChild,
            originalItem = original,
            tag = null,
            initialDynamicEndUs = committedEndUs(item),
            clipPcmSamples = true,
            // 拼接源在 period 活动期间要求偏移固定。占位时间线也要从原声的续播点起算。
            initialChildTimeline = originalChild.timeline,
            staticStartUs = splice.resumeSourceUs,
        )
        val originalEndUs = requireNotNull(SpliceItems.originalEndUs(original))
        val placeholderTailDurationMs = Util.usToMs(originalEndUs - splice.resumeSourceUs).coerceAtLeast(1L)
        val source = ConcatenatingMediaSource2.Builder()
            .setMediaItem(item)
            .add(bridge)
            .add(tail, placeholderTailDurationMs)
            .build()
        register(item, tail)
        return OriginalTailMediaSource(source)
    }

    private fun unclipped(item: MediaItem): MediaItem =
        item.buildUpon().setClippingConfiguration(MediaItem.ClippingConfiguration.UNSET).build()

    private fun register(item: MediaItem, source: DynamicClippingMediaSource) {
        synchronized(sourcesByMediaId) {
            sourcesByMediaId.getOrPut(item.mediaId) { ArrayList() }
                .add(RegisteredSource(SpliceItems.renderId(item), WeakReference(source)))
            sourcesByMediaId.values.forEach { refs -> refs.removeAll { it.source.get() == null } }
            sourcesByMediaId.entries.removeAll { it.value.isEmpty() }
        }
    }

    /**
     * 同一首歌在队列里可能出现多份。给出队列条目时先按拼接标识筛选，再按活动 period 区分。
     * 普通拼接条目返回原声尾段的裁剪源，其结束点使用绝对原声坐标。
     */
    fun playingSource(mediaId: String, item: MediaItem? = null): DynamicClippingMediaSource? = synchronized(sourcesByMediaId) {
        val renderId = SpliceItems.renderId(item)
        val alive = sourcesByMediaId[mediaId]?.mapNotNull { entry ->
            entry.source.get()?.takeIf { item == null || entry.renderId == renderId }
        }.orEmpty()
        alive.singleOrNull() ?: alive.filter { it.hasActivePeriod }.singleOrNull()
    }
}

@UnstableApi
private class OriginalTailExtractorsFactory(
    private val resumeSourceUs: Long,
    private val defaultFactory: ExtractorsFactory = DefaultExtractorsFactory(),
) : ExtractorsFactory by defaultFactory {
    override fun createExtractors(): Array<Extractor> = wrapTailExtractors(defaultFactory.createExtractors())

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        wrapTailExtractors(defaultFactory.createExtractors(uri, responseHeaders))

    private fun wrapTailExtractors(extractors: Array<Extractor>): Array<Extractor> {
        for (index in extractors.indices) {
            val extractor = extractors[index]
            if (extractor is Mp3Extractor || extractor is WavExtractor) {
                extractors[index] = OriginalTailExtractor(extractor, resumeSourceUs)
            }
        }
        return extractors
    }
}

@UnstableApi
private class OriginalTailExtractor(
    private val extractor: Extractor,
    private val resumeSourceUs: Long,
) : Extractor by extractor {
    private var pcmSampleRate = 0
    private var pcmFrameSize = 0

    override fun init(output: ExtractorOutput) {
        extractor.init(object : ExtractorOutput by output {
            override fun track(id: Int, type: Int): TrackOutput {
                val track = output.track(id, type)
                if (extractor !is WavExtractor) return track
                return object : TrackOutput by track {
                    override fun format(format: Format) {
                        if (format.sampleMimeType == MimeTypes.AUDIO_RAW && format.sampleRate > 0 &&
                            format.channelCount > 0 && Util.isEncodingLinearPcm(format.pcmEncoding)) {
                            pcmSampleRate = format.sampleRate
                            pcmFrameSize = Util.getPcmFrameSize(format.pcmEncoding, format.channelCount)
                        }
                        track.format(format)
                    }
                }
            }

            override fun seekMap(seekMap: SeekMap) {
                output.seekMap(object : SeekMap by seekMap {
                    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
                        if (timeUs != resumeSourceUs) return seekMap.getSeekPoints(timeUs)
                        // MP3 从首帧起读，保留原请求时间，避免 Xing 等跳转表的估算误差。
                        if (extractor is Mp3Extractor) return seekMap.getSeekPoints(0L)
                        val points = seekMap.getSeekPoints(timeUs)
                        // WavExtractor 用请求时间给首块编号。线性 PCM 的字节位置要与裁剪采用同一帧。
                        if (pcmFrameSize > 0 && points.second.position - points.first.position == pcmFrameSize.toLong() &&
                            pcmFrameAt(points.second.timeUs, pcmSampleRate) == pcmFrameAt(timeUs, pcmSampleRate)) {
                            return SeekMap.SeekPoints(points.second)
                        }
                        return points
                    }
                })
            }
        })
    }
}

/** Media3 的拼接源默认允许任意条目更新。只有配置相同时才能在原子源上应用元数据更新。 */
@UnstableApi
private class OriginalTailMediaSource(source: MediaSource) : WrappingMediaSource(source) {
    override fun canUpdateMediaItem(mediaItem: MediaItem): Boolean {
        val current = getMediaItem()
        return mediaItem.mediaId == current.mediaId &&
            mediaItem.localConfiguration == current.localConfiguration &&
            mediaItem.clippingConfiguration == current.clippingConfiguration
    }
}
