package app.pipo.nativeapp.playback

/**
 * Per-player 响度对齐增益(loudness normalization)。
 *
 * Service 在换曲时写入 [PlaybackLoudness] 选定的固定增益，[LoudnessGainProcessor] 在音频
 * 渲染线程读取并缩放 PCM。有整曲 LUFS 与峰值时可在峰值余量内补偿较轻歌曲，最大 +6 dB。
 *
 * 与 SmartAutoMixer 的 `player.volume` 淡变**正交**:一个在 PCM 链、一个在 player 标量,
 * 互不干扰 —— 因此双 player crossfade 时各自的响度归一不会被等功率淡变曲线破坏。
 *
 * 每个 ExoPlayer 实例配一个独立 PlaybackGain(阶段2 双 player 各持各的)。
 */
class PlaybackGain {
    @Volatile
    private var trackGainLinear: Float = 1f

    @Volatile
    private var duckingGainLinear: Float = 1f

    /**
     * 流标记带来的增益（拼接条目已烘焙响度 → 1.0）。非空时优先于按 mediaId 设的整曲增益；
     * 只在处理链 flush（= 新流第一个样本）时由暂存值生效，保证切在流边界上。
     */
    @Volatile
    private var streamGainOverride: Float? = null

    @Volatile
    private var pendingStreamGain: Float? = null

    @Volatile
    private var hasPendingStreamGain: Boolean = false

    val gainLinear: Float
        get() = ((streamGainOverride ?: trackGainLinear) * duckingGainLinear).coerceIn(0f, MAX_LINEAR)

    /** 新流格式到达 sink 时暂存它的流增益（null = 该流无标记，回到整曲增益）。 */
    fun setPendingStreamGain(linear: Float?) {
        pendingStreamGain = linear?.coerceIn(MIN_LINEAR, MAX_LINEAR)
        hasPendingStreamGain = true
    }

    /** 处理链 flush 时调用：暂存的流增益从此刻（新流第一个样本）开始生效。 */
    fun latchPendingStreamGain() {
        if (!hasPendingStreamGain) return
        streamGainOverride = pendingStreamGain
        hasPendingStreamGain = false
    }

    /** 设定已按峰值余量校验的固定增益；主辅播放器及渲染共用相同数值。 */
    fun setLinear(linear: Float) {
        trackGainLinear = if (linear.isFinite()) linear.coerceIn(MIN_LINEAR, MAX_LINEAR) else 1f
    }

    /** 系统级声音避让增益;与曲目响度归一独立相乘,避免干扰 crossfade 的 player.volume。 */
    fun setDuckingLinear(linear: Float) {
        duckingGainLinear = linear.coerceIn(MIN_LINEAR, 1f)
    }

    fun reset() {
        trackGainLinear = 1f
        duckingGainLinear = 1f
        streamGainOverride = null
        pendingStreamGain = null
        hasPendingStreamGain = false
    }

    companion object {
        const val MAX_BOOST_DB = 6f
        private const val MAX_LINEAR = 1.9952623f

        private const val MIN_LINEAR = 0.05f

    }
}
