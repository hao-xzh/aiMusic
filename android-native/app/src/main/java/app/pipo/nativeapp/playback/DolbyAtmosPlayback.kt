package app.pipo.nativeapp.playback

import android.media.MediaCodecList
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.PipoGraph

/**
 * 杜比全景声播放门禁。
 *
 * 和 Apple Music 安卓版的分工一致：App 只决定“要不要杜比版内容”，E-AC-3 JOC 解码和空间渲染
 * 由手机自带的杜比解码器完成，不依赖系统“空间音频”设置。没有杜比解码器的设备（模拟器、
 * 无杜比授权的手机）请求了也放不出来，所以档位选择前先看解码器。
 */
internal object DolbyAtmosPlayback {
    private const val MIME_EAC3_JOC = "audio/eac3-joc"
    private const val MIME_EAC3 = "audio/eac3"

    @Volatile
    private var decoderSupport: Boolean? = null

    /** 设备是否带 E-AC-3 解码器。Media3 会把 eac3-joc 回退到 eac3 解码器，二者任一即可。 */
    fun deviceCanDecode(): Boolean {
        decoderSupport?.let { return it }
        val decoders = runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                .filter { info ->
                    !info.isEncoder && info.supportedTypes.any { type ->
                        type.equals(MIME_EAC3_JOC, ignoreCase = true) || type.equals(MIME_EAC3, ignoreCase = true)
                    }
                }
                .map { it.name }
        }.getOrDefault(emptyList())
        val supported = decoders.isNotEmpty()
        decoderSupport = supported
        // 真机核验第一步：这台手机到底有没有杜比解码器。每个进程只探测一次。
        DiagnosticsLogStore.record(
            area = "playback",
            event = "dolby_decoder_probe",
            fields = mapOf("supported" to supported, "decoders" to decoders.joinToString(",")),
        )
        return supported
    }

    /** 用户开着杜比全景声且设备能解码时，普通播放先要杜比版。 */
    fun isPreferred(): Boolean = PipoGraph.repository.settings.value.dolbyAtmos && deviceCanDecode()
}
