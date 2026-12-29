package app.pipo.nativeapp.playback

import android.os.SystemClock
import app.pipo.nativeapp.apple.MixedPlayback
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import app.pipo.nativeapp.playback.splice.SpliceSessionMapping

/**
 * Media3 默认通知策略会在 Player.STATE_IDLE 时直接取消媒体通知。
 *
 * 网络抖动 / URL 过期是可恢复错误，但 ExoPlayer 会短暂进入 IDLE。这个 wrapper 只面向
 * MediaSession 对外状态：恢复窗口内把 "playWhenReady + 有队列 + IDLE" 暂时呈现为
 * BUFFERING，让系统媒体通知保持为活跃会话。真实播放控制仍全部转发给 ExoPlayer。
 */
@UnstableApi
internal class RecoveringNotificationPlayer(
    val playerForRecovery: Player,
    private val onPlayWhenReadyCommand: (Boolean) -> Unit = {},
    private val onStopCommand: () -> Unit = {},
    private val canResumeAtCurrentPosition: () -> Boolean = { true },
    private val shouldPlayOnSkip: () -> Boolean = { false },
) : ForwardingPlayer(playerForRecovery) {
    private var recoveryUntilMs: Long = 0L
    private var playWhenReadyCommandDepth = 0

    /**
     * 单播放器拼接的坐标映射：拼接条目对外报告下一首的源时间与时长，拖动进度按源时间换算回条目；
     * 通知、锁屏、蓝牙、车机和 App 内控制器因此看到同一套时间。
     */
    var splice: SpliceSessionMapping? = null

    override fun getCurrentPosition(): Long =
        splice?.mapPositionMs(super.getCurrentMediaItem(), super.getCurrentPosition()) ?: super.getCurrentPosition()

    override fun getContentPosition(): Long =
        splice?.mapPositionMs(super.getCurrentMediaItem(), super.getContentPosition()) ?: super.getContentPosition()

    override fun getBufferedPosition(): Long =
        splice?.mapPositionMs(super.getCurrentMediaItem(), super.getBufferedPosition()) ?: super.getBufferedPosition()

    override fun getContentBufferedPosition(): Long =
        splice?.mapPositionMs(super.getCurrentMediaItem(), super.getContentBufferedPosition())
            ?: super.getContentBufferedPosition()

    override fun getDuration(): Long =
        splice?.mapDurationMs(super.getCurrentMediaItem(), super.getDuration()) ?: super.getDuration()

    override fun getContentDuration(): Long =
        splice?.mapDurationMs(super.getCurrentMediaItem(), super.getContentDuration()) ?: super.getContentDuration()

    override fun seekTo(positionMs: Long) {
        if (splice?.interceptSeek(super.getCurrentMediaItemIndex(), positionMs) == true) return
        super.seekTo(positionMs)
    }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        if (splice?.interceptSeek(mediaItemIndex, positionMs) == true) return
        super.seekTo(mediaItemIndex, positionMs)
    }

    // 以下几个导航命令在 ForwardingPlayer 里直接交给底层播放器（不经过上面的 seekTo），
    // 底层按拼接条目自己的坐标执行，会重放上一首的尾巴：当前是拼接条目时按源坐标处理。
    // Media3 may have just one local item while Pipo has pending tracks on another engine.
    override fun getAvailableCommands(): Player.Commands {
        val commands = super.getAvailableCommands()
        val frame = MixedPlayback.timeline?.takeIf { MixedPlayback.nativeActive } ?: return commands
        return commands.buildUpon().apply {
            if (frame.canNext) addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            if (frame.canPrevious) addAll(Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        }.build()
    }

    override fun isCommandAvailable(command: Int): Boolean =
        if (MixedPlayback.nativeActive) availableCommands.contains(command) else super.isCommandAvailable(command)

    override fun seekToNext() {
        if (MixedPlayback.active) return MixedPlayback.skip(1)
        navigate { super.seekToNext() }
    }

    override fun seekToNextMediaItem() {
        if (MixedPlayback.active) return MixedPlayback.skip(1)
        navigate { super.seekToNextMediaItem() }
    }

    override fun seekToPreviousMediaItem() {
        if (MixedPlayback.active) return MixedPlayback.skip(-1)
        navigate { super.seekToPreviousMediaItem() }
    }

    override fun seekToPrevious() {
        if (MixedPlayback.active) return MixedPlayback.skip(-1)
        if (!super.getPlayWhenReady() && super.hasPreviousMediaItem() && shouldPlayOnSkip()) {
            seekToPreviousMediaItem()
            return
        }
        val mapping = splice
        if (mapping != null && mapping.isSpliceItem(super.getCurrentMediaItem())) {
            val replay = !super.hasPreviousMediaItem() || getCurrentPosition() > super.getMaxSeekToPreviousPosition()
            if (replay && mapping.replayCurrentFromStart()) return
        }
        navigate { super.seekToPrevious() }
    }

    // 只处理系统媒体面板、耳机等发出的明确切歌命令。拖进度、点歌词和队列维护不走这里。
    private fun navigate(command: () -> Unit) {
        val before = super.getCurrentMediaItemIndex()
        val resume = before >= 0 && !super.getPlayWhenReady() && shouldPlayOnSkip()
        val fromId = super.getCurrentMediaItem()?.mediaId
        command()
        ManualTrackChanges.report(fromId, super.getCurrentMediaItem()?.mediaId)
        if (!resume || super.getCurrentMediaItemIndex() == before || super.getCurrentMediaItem() == null) return
        if (super.getPlaybackState() == Player.STATE_IDLE) super.prepare()
        play()
    }

    override fun seekBack() {
        if (splice?.isSpliceItem(super.getCurrentMediaItem()) == true) {
            seekTo((getCurrentPosition() - super.getSeekBackIncrement()).coerceAtLeast(0L))
            return
        }
        super.seekBack()
    }

    override fun seekForward() {
        if (splice?.isSpliceItem(super.getCurrentMediaItem()) == true) {
            seekTo(getCurrentPosition() + super.getSeekForwardIncrement())
            return
        }
        super.seekForward()
    }

    override fun seekToDefaultPosition() {
        if (splice?.isSpliceItem(super.getCurrentMediaItem()) == true && splice?.replayCurrentFromStart() == true) return
        super.seekToDefaultPosition()
    }

    override fun seekToDefaultPosition(mediaItemIndex: Int) {
        if (mediaItemIndex == super.getCurrentMediaItemIndex() &&
            splice?.isSpliceItem(super.getCurrentMediaItem()) == true &&
            splice?.replayCurrentFromStart() == true
        ) return
        super.seekToDefaultPosition(mediaItemIndex)
    }

    fun armRecoveryWindow() {
        recoveryUntilMs = SystemClock.elapsedRealtime() + RECOVERY_WINDOW_MS
    }

    fun clearRecoveryWindow() {
        recoveryUntilMs = 0L
    }

    fun isRecovering(): Boolean = SystemClock.elapsedRealtime() <= recoveryUntilMs

    /**
     * MediaSession 的控制命令会先经过这个 wrapper，而服务内部直接监听的仍是底层
     * ExoPlayer。把显式 play/pause 命令单独上报，服务才能区分“用户真的暂停”与
     * “避让算法内部暂停”，避免内部暂停后的自动恢复覆盖用户意图。
     */
    override fun play() {
        dispatchPlayWhenReadyCommand(true) { super.play() }
    }

    override fun pause() {
        dispatchPlayWhenReadyCommand(false) { super.pause() }
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        dispatchPlayWhenReadyCommand(playWhenReady) { super.setPlayWhenReady(playWhenReady) }
    }

    override fun stop() {
        val shouldNotify = playWhenReadyCommandDepth == 0
        playWhenReadyCommandDepth += 1
        try {
            if (shouldNotify) onStopCommand()
            // Player.stop() 默认会保留 playWhenReady；对显式控制器 Stop 来说这会留下
            // 隐形续播意图。先清掉它，避免后续 prepare/quiet probe 又自动响起来。
            super.setPlayWhenReady(false)
            super.stop()
        } finally {
            playWhenReadyCommandDepth -= 1
        }
    }

    private fun dispatchPlayWhenReadyCommand(playWhenReady: Boolean, command: () -> Unit) {
        val shouldNotify = playWhenReadyCommandDepth == 0
        if (shouldNotify && playWhenReady && !canResumeAtCurrentPosition()) return
        playWhenReadyCommandDepth += 1
        try {
            if (shouldNotify) onPlayWhenReadyCommand(playWhenReady)
            command()
        } finally {
            playWhenReadyCommandDepth -= 1
        }
    }

    override fun getPlaybackState(): Int {
        val state = super.getPlaybackState()
        return if (shouldMaskIdle(state)) Player.STATE_BUFFERING else state
    }

    override fun isLoading(): Boolean {
        return shouldMaskIdle(super.getPlaybackState()) || super.isLoading()
    }

    override fun getPlayerError(): PlaybackException? {
        return if (shouldMaskIdle(super.getPlaybackState())) null else super.getPlayerError()
    }

    private fun shouldMaskIdle(state: Int): Boolean {
        return state == Player.STATE_IDLE &&
            isRecovering() &&
            super.getPlayWhenReady() &&
            super.getMediaItemCount() > 0
    }

    private companion object {
        private const val RECOVERY_WINDOW_MS = 25_000L
    }
}
