package app.pipo.nativeapp.playback

data class SeamlessFeatureFlags(
    val seamlessOptimizerEnabled: Boolean = true,
    val transitionPreparerEnabled: Boolean = true,
    val realtimeCrossfadeV2Enabled: Boolean = true,
    val preserveOrderStrictEnabled: Boolean = true,
    /** 主播放器支持普通智能接歌、DJ 和 Mixtape 的预渲染拼接。 */
    val singlePlayerSpliceEnabled: Boolean = true,
)

object SeamlessRuntimeFlags {
    val current: SeamlessFeatureFlags = SeamlessFeatureFlags()
}
