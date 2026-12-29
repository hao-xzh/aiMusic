package app.pipo.nativeapp.data.dj.station

/** 冻结接缝的“手法”标签（从规划器的加分项推）：反馈统计和提示词都按它说话。 */
object DjSeamMoves {
    fun of(reasons: List<String>): String = when {
        "主歌接副歌" in reasons -> "主歌接副歌"
        "接唱" in reasons -> "接唱"
        "换声接唱" in reasons -> "换声接唱"
        "分层交接" in reasons -> "分层交接"
        reasons.any { it == "无人声长融合" || it == "鼓点融合" } -> "长融合"
        else -> "融合"
    }
}
