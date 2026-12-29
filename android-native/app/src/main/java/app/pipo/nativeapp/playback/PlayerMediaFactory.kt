package app.pipo.nativeapp.playback

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.AudioFeaturesStore
import app.pipo.nativeapp.data.MusicSourceRef
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.dj.DjMode
import kotlin.math.min

@androidx.annotation.OptIn(UnstableApi::class)
internal class PlayerMediaFactory(
    private val featuresStore: AudioFeaturesStore,
) {
    fun toMediaItem(
        track: NativeTrack,
        preserveHeadBoundary: Boolean = false,
        preserveTailBoundary: Boolean = false,
    ): MediaItem {
        val artworkUri = track.artworkUrl?.let { url ->
            val secureUrl = if (url.startsWith("http://")) {
                url.replaceFirst("http://", "https://")
            } else {
                url
            }
            Uri.parse(secureUrl)
        }

        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
            .setArtworkUri(artworkUri)
        val extras = Bundle().apply {
            if (track.id.startsWith("studio-mixtape:") && track.streamUrl.startsWith("file:")) {
                putString(STUDIO_FILE_URI_EXTRA, track.streamUrl)
            }
            track.durationMs.takeIf { it > 0L }?.let { durationMs ->
                putLong(SOURCE_DURATION_MS_EXTRA, durationMs)
            }
            track.musicSource?.let { source ->
                putString(SOURCE_PROVIDER_EXTRA, source.providerId)
                putString(SOURCE_MEDIA_ID_EXTRA, source.mediaId)
                source.mediaFileId?.let { putString(SOURCE_MEDIA_FILE_ID_EXTRA, it) }
                source.numericId?.let { putLong(SOURCE_NUMERIC_ID_EXTRA, it) }
                putInt(SOURCE_SONG_TYPE_EXTRA, source.songType)
            }
            track.studioPlayback?.let { slice ->
                putString(STUDIO_RESULT_EXTRA, slice.resultId)
                putLong(STUDIO_START_EXTRA, slice.startMs); putLong(STUDIO_END_EXTRA, slice.endMs)
            }
        }
        if (!extras.isEmpty) {
            metadataBuilder.setExtras(
                extras,
            )
        }
        val metadata = metadataBuilder.build()


        val builder = MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(track.streamUrl)
            .setMediaMetadata(metadata)
        PlaybackCacheKeys.forTrack(track)?.let { builder.setCustomCacheKey(it) }

        track.studioPlayback?.let { slice ->
            return builder.setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(slice.startMs).setEndPositionMs(slice.endMs).build()).build()
        }

        // 原曲的前奏、静音和淡出属于录音本身。普通接歌只在实时交接窗口操作。
        if (!DjMode.isActive()) return builder.build()

        val features = featuresStore.get(track.id)
        if (features != null) {
            val headMs = (features.headSilenceS * 1000).toLong().coerceAtLeast(0L)
            val tailMs = (features.tailSilenceS * 1000).toLong().coerceAtLeast(0L)
            val durMs = (features.durationS * 1000).toLong()
            val metadataDurMs = track.durationMs.takeIf { it > 0L }
            val featureDurationReliable = metadataDurMs == null ||
                durMs >= (metadataDurMs * FEATURE_DURATION_MIN_RATIO).toLong() ||
                metadataDurMs - durMs <= FEATURE_DURATION_MAX_SHORTFALL_MS
            // 尾部裁剪终点 = 特征时长 − 尾静音：特征可能来自被截断/不同版本的音频
            //（分析下载有 45s 总超时，弱网必截断），时长不与元数据严格一致就裁尾，
            // 会把真实歌曲的结尾连人声一起剪掉（“人声没唱完就切歌”）。
            // 头部修剪从文件起点量起，不依赖时长一致性，维持宽松判据即可。
            val tailDurationTrusted = metadataDurMs == null ||
                kotlin.math.abs(metadataDurMs - durMs) <= TAIL_TRIM_MAX_DURATION_DRIFT_MS
            if (!featureDurationReliable || !tailDurationTrusted) {
                DiagnosticsLogStore.record(
                    area = "playback",
                    event = "media_clipping_suppressed",
                    fields = mapOf(
                        "trackId" to track.id,
                        "neteaseId" to track.neteaseId,
                        "title" to track.title,
                        "artist" to track.artist,
                        "featureDurationMs" to durMs,
                        "metadataDurationMs" to metadataDurMs,
                        "scope" to if (featureDurationReliable) "tail_only" else "all",
                    ),
                )
            }
            val headSafe = featureDurationReliable &&
                !preserveHeadBoundary && headMs in 1L..min(5000L, (durMs * 0.10).toLong())
            val tailSafe = tailDurationTrusted && featureDurationReliable &&
                !preserveTailBoundary && tailMs in MIN_TAIL_TRIM_MS..min(8000L, (durMs * 0.15).toLong())
            val canTrim = durMs >= 30_000L && (headSafe || tailSafe) &&
                (durMs - (if (headSafe) headMs else 0L) - (if (tailSafe) tailMs else 0L)) >= 20_000L
            if (canTrim) {
                builder.setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(if (headSafe) headMs else 0L)
                        .setEndPositionMs(if (tailSafe) durMs - tailMs else C.TIME_END_OF_SOURCE)
                        .build(),
                )
            }
        }
        return builder.build()
    }

    companion object {
        internal const val SOURCE_DURATION_MS_EXTRA = "app.pipo.nativeapp.source_duration_ms"
        private const val STUDIO_RESULT_EXTRA = "app.pipo.nativeapp.studio_result"
        private const val STUDIO_START_EXTRA = "app.pipo.nativeapp.studio_start_ms"
        private const val STUDIO_END_EXTRA = "app.pipo.nativeapp.studio_end_ms"
        private const val STUDIO_FILE_URI_EXTRA = "app.pipo.nativeapp.studio_file_uri"
        // Session transport may omit localConfiguration; keep the owned audio address for restore.
        internal fun studioFileUriFrom(metadata: MediaMetadata): String? =
            metadata.extras?.getString(STUDIO_FILE_URI_EXTRA)?.takeIf { it.startsWith("file:") }
        internal fun studioSliceFrom(metadata: MediaMetadata): app.pipo.nativeapp.data.studio.StudioPlaybackSlice? {
            val extras = metadata.extras ?: return null
            val id = extras.getString(STUDIO_RESULT_EXTRA) ?: return null
            return runCatching { app.pipo.nativeapp.data.studio.StudioPlaybackSlice(id, extras.getLong(STUDIO_START_EXTRA), extras.getLong(STUDIO_END_EXTRA)) }.getOrNull()
        }
        private const val SOURCE_PROVIDER_EXTRA = "app.pipo.nativeapp.source_provider"
        private const val SOURCE_MEDIA_ID_EXTRA = "app.pipo.nativeapp.source_media_id"
        private const val SOURCE_MEDIA_FILE_ID_EXTRA = "app.pipo.nativeapp.source_media_file_id"
        private const val SOURCE_NUMERIC_ID_EXTRA = "app.pipo.nativeapp.source_numeric_id"
        private const val SOURCE_SONG_TYPE_EXTRA = "app.pipo.nativeapp.source_song_type"

        internal fun providerIdFrom(metadata: MediaMetadata): String? =
            metadata.extras?.getString(SOURCE_PROVIDER_EXTRA)?.takeIf { it.isNotBlank() }

        internal fun sourceRefFrom(metadata: MediaMetadata): MusicSourceRef? {
            val extras = metadata.extras ?: return null
            val providerId = providerIdFrom(metadata) ?: return null
            val mediaId = extras.getString(SOURCE_MEDIA_ID_EXTRA)?.takeIf { it.isNotBlank() } ?: return null
            return try {
                MusicSourceRef(
                    providerId = providerId,
                    mediaId = mediaId,
                    mediaFileId = extras.getString(SOURCE_MEDIA_FILE_ID_EXTRA)?.takeIf { it.isNotBlank() },
                    numericId = extras.takeIf { it.containsKey(SOURCE_NUMERIC_ID_EXTRA) }
                        ?.getLong(SOURCE_NUMERIC_ID_EXTRA),
                    songType = extras.getInt(SOURCE_SONG_TYPE_EXTRA, 0),
                )
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private const val FEATURE_DURATION_MIN_RATIO = 0.88
        private const val FEATURE_DURATION_MAX_SHORTFALL_MS = 20_000L

        /** 尾裁剪要求特征时长与元数据时长的最大偏差：超出即视为“特征不是这条音频”。 */
        private const val TAIL_TRIM_MAX_DURATION_DRIFT_MS = 1_500L

        /** 低于该值的“尾静音”不值得裁（多半是淡出被误判为静音，裁了反而切掉自然衰减）。 */
        private const val MIN_TAIL_TRIM_MS = 400L
    }
}
