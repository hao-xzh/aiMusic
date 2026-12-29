package app.pipo.nativeapp.playback

import android.os.SystemClock
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import app.pipo.nativeapp.DiagnosticsLogStore
import java.io.IOException

/**
 * 主播放器底层诊断：可恢复的 sink/解码错误（ExoPlayer 内部重试、不会变成 player_error）、欠载、
 * AudioTrack 重建、加载错误、渲染器就绪变化、所有原因的位置跳变。
 * “位置冻结 + READY/BUFFERING 反复横跳”与“接歌后重放一段”都要靠这些区分是源/加载卡住、
 * 渲染/输出卡住，还是被跳回了。高频事件按事件名节流，避免挤掉日志环形缓冲。
 */
@UnstableApi
internal class PlayerAudioDiagnostics : AnalyticsListener {
    private val lastLoggedAt = HashMap<String, Long>()
    private val suppressed = HashMap<String, Int>()
    private val window = Timeline.Window()

    override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
        val recoverable = when (audioSinkError) {
            is AudioSink.WriteException -> audioSinkError.isRecoverable
            is AudioSink.InitializationException -> audioSinkError.isRecoverable
            else -> null
        }
        val code = when (audioSinkError) {
            is AudioSink.WriteException -> audioSinkError.errorCode
            is AudioSink.InitializationException -> audioSinkError.audioTrackState
            else -> null
        }
        log("audio_sink_error", eventTime, minIntervalMs = 500L, fields = mapOf(
            "errorType" to audioSinkError::class.java.simpleName,
            "message" to audioSinkError.message?.take(200),
            "recoverable" to recoverable,
            "code" to code,
        ))
    }

    override fun onAudioCodecError(eventTime: AnalyticsListener.EventTime, audioCodecError: Exception) {
        log("audio_codec_error", eventTime, minIntervalMs = 500L, fields = mapOf(
            "errorType" to audioCodecError::class.java.simpleName,
            "message" to audioCodecError.message?.take(200),
        ))
    }

    override fun onAudioUnderrun(
        eventTime: AnalyticsListener.EventTime,
        bufferSize: Int,
        bufferSizeMs: Long,
        elapsedSinceLastFeedMs: Long,
    ) {
        log("audio_underrun", eventTime, minIntervalMs = 2_000L, fields = mapOf(
            "bufferSizeMs" to bufferSizeMs,
            "elapsedSinceLastFeedMs" to elapsedSinceLastFeedMs,
        ))
    }

    override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
        log("audio_track_init", eventTime, minIntervalMs = 1_000L, fields = trackFields(audioTrackConfig))
    }

    override fun onAudioTrackReleased(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
        log("audio_track_released", eventTime, minIntervalMs = 1_000L, fields = trackFields(audioTrackConfig))
    }

    override fun onAudioDecoderInitialized(
        eventTime: AnalyticsListener.EventTime,
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) {
        // 杜比全景声真机核验要看这里：E-AC-3 JOC 是否落到了设备的杜比解码器。
        log("audio_decoder_init", eventTime, minIntervalMs = 500L, fields = mapOf(
            "decoderName" to decoderName,
            "initializationDurationMs" to initializationDurationMs,
        ))
    }

    override fun onAudioInputFormatChanged(
        eventTime: AnalyticsListener.EventTime,
        format: Format,
        decoderReuseEvaluation: DecoderReuseEvaluation?,
    ) {
        log("audio_input_format", eventTime, minIntervalMs = 500L, fields = mapOf(
            "mime" to format.sampleMimeType,
            "sampleRate" to format.sampleRate,
            "channels" to format.channelCount,
            "pcmEncoding" to format.pcmEncoding,
            "encoderDelay" to format.encoderDelay,
            "encoderPadding" to format.encoderPadding,
            "decoderReuse" to decoderReuseEvaluation?.result,
        ))
    }

    override fun onLoadError(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
        error: IOException,
        wasCanceled: Boolean,
    ) {
        log("load_error", eventTime, minIntervalMs = 1_000L, fields = mapOf(
            "errorType" to error::class.java.simpleName,
            "message" to error.message?.take(200),
            "wasCanceled" to wasCanceled,
            "bytesLoaded" to loadEventInfo.bytesLoaded,
        ))
    }

    override fun onRendererReadyChanged(
        eventTime: AnalyticsListener.EventTime,
        rendererIndex: Int,
        rendererTrackType: Int,
        isRendererReady: Boolean,
    ) {
        log("renderer_ready_changed", eventTime, minIntervalMs = 1_000L, fields = mapOf(
            "rendererIndex" to rendererIndex,
            "trackType" to rendererTrackType,
            "ready" to isRendererReady,
        ))
    }

    override fun onPositionDiscontinuity(
        eventTime: AnalyticsListener.EventTime,
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        log("position_jump", eventTime, minIntervalMs = 0L, fields = mapOf(
            "reason" to reason,
            "fromIndex" to oldPosition.mediaItemIndex,
            "fromMs" to oldPosition.positionMs,
            "toIndex" to newPosition.mediaItemIndex,
            "toMs" to newPosition.positionMs,
            "fromMediaId" to oldPosition.mediaItem?.mediaId,
            "toMediaId" to newPosition.mediaItem?.mediaId,
        ))
    }

    override fun onTimelineChanged(eventTime: AnalyticsListener.EventTime, reason: Int) {
        log("timeline_changed", eventTime, minIntervalMs = 300L, fields = mapOf("reason" to reason))
    }

    private fun trackFields(config: AudioSink.AudioTrackConfig): Map<String, Any?> = mapOf(
        "encoding" to config.encoding,
        "sampleRate" to config.sampleRate,
        "channelConfig" to config.channelConfig,
        "bufferSize" to config.bufferSize,
        "offload" to config.offload,
    )

    private fun log(
        event: String,
        eventTime: AnalyticsListener.EventTime,
        minIntervalMs: Long,
        fields: Map<String, Any?>,
    ) {
        val now = SystemClock.elapsedRealtime()
        val last = lastLoggedAt[event]
        if (minIntervalMs > 0L && last != null && now - last < minIntervalMs) {
            suppressed[event] = (suppressed[event] ?: 0) + 1
            return
        }
        lastLoggedAt[event] = now
        val skipped = suppressed.remove(event) ?: 0
        DiagnosticsLogStore.record(
            area = "playback_diag",
            event = event,
            fields = fields + mapOf(
                "mediaId" to mediaIdOf(eventTime),
                "positionMs" to eventTime.currentPlaybackPositionMs,
                "totalBufferedMs" to eventTime.totalBufferedDurationMs,
                "suppressedSinceLast" to skipped.takeIf { it > 0 },
            ),
        )
    }

    private fun mediaIdOf(eventTime: AnalyticsListener.EventTime): String? = runCatching {
        val timeline = eventTime.currentTimeline
        val index = eventTime.currentWindowIndex
        if (timeline.isEmpty || index !in 0 until timeline.windowCount) null
        else timeline.getWindow(index, window).mediaItem.mediaId
    }.getOrNull()
}
