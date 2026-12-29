package app.pipo.nativeapp.playback

import android.os.Looper
import androidx.media3.common.Player

/** 服务与界面在同一进程。只在主线程读取会话的映射后时间，不对外暴露播放器。 */
internal object LocalLyricClock {
    private var sessionPlayer: Player? = null

    fun attach(player: Player) {
        sessionPlayer = player
    }

    fun detach(player: Player?) {
        if (sessionPlayer === player) sessionPlayer = null
    }

    fun read(controller: Player): Long {
        val local = sessionPlayer ?: return -1L
        if (Looper.myLooper() !== local.applicationLooper || !local.isPlaying || !controller.isPlaying) return -1L
        val id = local.currentMediaItem?.mediaId ?: return -1L
        if (id.isBlank() || id != controller.currentMediaItem?.mediaId ||
            local.currentMediaItemIndex != controller.currentMediaItemIndex
        ) return -1L
        return local.currentPosition
    }
}

internal interface LyricPlaybackPositionProvider : () -> Long {
    /** 负值表示本帧应使用控制器或房间时钟。 */
    val localPositionMs: Long
    /** 与播放进度条共用的可观察位置。正常逐帧绘制仍直接使用媒体时钟。 */
    val publishedPositionMs: Long
    val playbackSpeed: Float
    val discontinuitySequence: Long
}

internal class PlayerLyricPlaybackPositionProvider(
    private val viewModel: PlayerViewModel,
) : LyricPlaybackPositionProvider {
    override fun invoke(): Long = viewModel.displayedTime()

    override val localPositionMs: Long
        get() = viewModel.localLyricPositionMs()

    override val publishedPositionMs: Long
        get() = viewModel.displayedPositionMs

    override val playbackSpeed: Float
        get() = viewModel.displayedSpeed

    override val discontinuitySequence: Long
        get() = viewModel.displayedDiscontinuity
}
