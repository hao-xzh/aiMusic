package app.pipo.nativeapp.data.dj.station

import app.pipo.nativeapp.data.MusicCatalog
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoRepository
import app.pipo.nativeapp.playback.PlaybackUrlResolver
import kotlinx.coroutines.CancellationException

/** 为已选曲目解析可完整播放的音源和版本化缓存键。 */
class DjStationResolver(
    repository: PipoRepository,
    music: MusicCatalog,
) {
    private val urlResolver = PlaybackUrlResolver(repository, music, { STREAM_LEVELS }, URL_TIMEOUT_MS)

    /**
     * 曲库里选中的歌、续建时落盘的曲目都不带流地址：解析一个能播的完整版（地址 + 版本化缓存 key），
     * 分析、干跑、分离与之后的播放读同一份缓存。试听版不要。
     */
    suspend fun playableTrack(track: NativeTrack): NativeTrack? {
        val resolved = try {
            urlResolver.fetchPlayable(track)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        } ?: return null
        if (resolved.isTrial || resolved.url.isBlank()) return null
        return resolved.applyTo(track).takeIf { it.mixtapeAudioKey() != null }
    }

    /** 重排/续建时曲目没有流地址（持久化不存地址）：解析一个能播的完整版地址给分析用，试听版不要。 */
    suspend fun playableUrl(track: NativeTrack): String? = playableTrack(track)?.streamUrl

    /** 只更新签名地址，保留选曲时确定的音源和档位。 */
    internal suspend fun refreshExactTrack(track: NativeTrack): NativeTrack? =
        urlResolver.refreshVerifiedTrack(track)?.applyTo(track)

    companion object {
        private const val URL_TIMEOUT_MS = 15_000L
        internal val STREAM_LEVELS = listOf("exhigh", "higher", "standard")
    }
}
