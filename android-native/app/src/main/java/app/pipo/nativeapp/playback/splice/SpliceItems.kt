package app.pipo.nativeapp.playback.splice

import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import app.pipo.nativeapp.playback.PlayerMediaFactory

/**
 * 随媒体流一路传到 AudioSink 的标记（Format.customData）：在流边界精确切换响度增益。
 * 拼接条目已在 Rust 里烘焙了两首的响度增益，播放时增益必须是 1.0，且要在第一个样本就生效，
 * 不能等 onMediaItemTransition（那时处理链已经领先播放 0.25–0.75s）。
 */
internal data class StreamTag(val gainLinear: Float)

/** 拼接条目 R_B 的标识与原始条目信息（放在 MediaMetadata.extras，控制器侧也能读到）。 */
internal object SpliceItems {
    const val EXTRA_RENDER_ID = "pipo.splice.renderId"
    const val EXTRA_ORIGINAL_URI = "pipo.splice.originalUri"
    const val EXTRA_ORIGINAL_CACHE_KEY = "pipo.splice.originalCacheKey"

    fun renderId(item: MediaItem?): String? =
        originalTail(item)?.renderId ?: item?.mediaMetadata?.extras
            ?.getString(EXTRA_RENDER_ID)?.takeIf { it.isNotBlank() }

    fun isSplice(item: MediaItem?): Boolean = renderId(item) != null

    /** 拼接条目对应的原始播放地址（持久化、换签、预热都要用它，而不是本地 WAV）。 */
    fun originalUri(item: MediaItem): String? =
        originalTail(item)?.original?.localConfiguration?.uri?.toString()
            ?: item.mediaMetadata.extras?.getString(EXTRA_ORIGINAL_URI)?.takeIf { it.isNotBlank() }

    fun originalCacheKey(item: MediaItem): String? =
        originalTail(item)?.original?.localConfiguration?.customCacheKey
            ?: item.mediaMetadata.extras?.getString(EXTRA_ORIGINAL_CACHE_KEY)?.takeIf { it.isNotBlank() }

    /** 原声及微秒映射只供进程内播放器使用。IPC 和持久化沿用 extras 中的原声 URI、缓存键。 */
    @UnstableApi
    fun withOriginalTail(
        splice: MediaItem,
        original: MediaItem,
        bridgeDurationUs: Long,
        resumeSourceUs: Long,
    ): MediaItem {
        val renderId = requireNotNull(renderId(splice))
        val local = requireNotNull(original.localConfiguration)
        val extras = Bundle(splice.mediaMetadata.extras ?: Bundle()).apply {
            putString(EXTRA_ORIGINAL_URI, local.uri.toString())
            putString(EXTRA_ORIGINAL_CACHE_KEY, local.customCacheKey)
        }
        return splice.buildUpon()
            .setMediaMetadata(splice.mediaMetadata.buildUpon().setExtras(extras).build())
            .setTag(OriginalTail(renderId, original, bridgeDurationUs, resumeSourceUs))
            .build()
    }

    fun isOriginalTailSplice(item: MediaItem?): Boolean = originalTail(item) != null

    fun resumeSourceUs(item: MediaItem): Long = requireNotNull(originalTail(item)).resumeSourceUs

    fun bridgeDurationUs(item: MediaItem): Long = requireNotNull(originalTail(item)).bridgeDurationUs

    /** 原声裁剪终点或源时长都以完整源的零点为基准，仅用于原声尾段的时长预估。 */
    @UnstableApi
    fun originalEndUs(original: MediaItem): Long? {
        val clipEndMs = original.clippingConfiguration.endPositionMs
        val endMs = clipEndMs.takeIf { it != C.TIME_END_OF_SOURCE }
            ?: original.mediaMetadata.extras?.getLong(PlayerMediaFactory.SOURCE_DURATION_MS_EXTRA)
                ?.takeIf { it > 0L }
            ?: original.mediaMetadata.durationMs?.takeIf { it > 0L }
        return endMs?.let(Util::msToUs)
    }

    internal fun originalTail(item: MediaItem?): OriginalTail? =
        item?.localConfiguration?.tag as? OriginalTail

    internal data class OriginalTail(
        val renderId: String,
        val original: MediaItem,
        val bridgeDurationUs: Long,
        val resumeSourceUs: Long,
    )
}
