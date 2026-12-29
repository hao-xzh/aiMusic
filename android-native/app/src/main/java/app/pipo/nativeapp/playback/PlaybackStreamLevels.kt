package app.pipo.nativeapp.playback

import app.pipo.nativeapp.BuildConfig
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.QqStreamQuality

/**
 * 网易云直链档位的唯一来源。
 *
 * - 普通播放：开启杜比全景声且设备能解码时先要 `dolby`；没有杜比版的歌要 `jymaster`（超清母带），
 *   三平台版本普通播放还会在母带和无损之间探测 Hi-Res。
 * - 服务端重混的处理版（jyeffect 高清环绕声、sky 沉浸环绕声）没有明确请求时一律不要。
 * - 过渡分析、DJ 电台等离线解码路径固定立体声：本地渲染器解不了 E-AC-3 JOC。
 */
internal object PlaybackStreamLevels {
    const val DOLBY = "dolby"
    const val MASTER = "jymaster"
    const val HI_RES = "hires"

    /** 服务端重混的处理版：请求 dolby / jymaster 被降到这些档位时丢弃，继续要普通无损。 */
    private val PROCESSED = setOf("jyeffect", "sky")

    /** 超清母带优先；拿不到自动降级，保证长时间播放不断。 */
    val STEREO: List<String> = listOf(MASTER, "lossless", "exhigh", "higher", "standard")
    private val HIGH_RES_STEREO = listOf(MASTER, HI_RES) + STEREO.drop(1)

    fun playback(): List<String> {
        val stereo = if (BuildConfig.THREE_CHANNELS) HIGH_RES_STEREO else STEREO
        return if (DolbyAtmosPlayback.isPreferred()) listOf(DOLBY) + stereo else stereo
    }

    /**
     * 杜比档位只有网易云认识，其它平台先剔掉；QQ 把 jymaster/hires/lossless 都翻译成 flac、higher/standard
     * 都翻译成 128k，按翻译结果去重，免得同一文件在回退链里请求两次。
     */
    fun forProvider(providerId: String?, levels: List<String>): List<String> = when (providerId) {
        MusicProviders.NETEASE -> levels
        MusicProviders.QQ -> levels.filter { it != DOLBY }.distinctBy(QqStreamQuality::forLevel)
        else -> levels.filter { it != DOLBY }
    }

    /** 从 `netease:<id>:<level>:<br>:<size>[:trial]` 形式的缓存键取实际档位；其它平台返回 null。 */
    fun levelFromCacheKey(cacheKey: String?): String? {
        val parts = cacheKey?.split(':') ?: return null
        if (parts.size < 3 || parts[0] != "netease") return null
        return parts[2].takeIf { it.isNotBlank() }
    }

    fun isDolby(cacheKey: String?): Boolean = levelFromCacheKey(cacheKey) == DOLBY

    /**
     * 请求杜比档只接受真正的杜比版，否则继续要超清母带；其它档位接受服务端的自动降档，
     * 但不接受处理版（高清环绕声、沉浸环绕声）。
     */
    fun accepts(requestedLevel: String, actualLevel: String?): Boolean = when {
        requestedLevel == DOLBY -> actualLevel == DOLBY
        actualLevel == null -> true
        else -> actualLevel !in PROCESSED
    }

    fun isLowerNeteaseLevel(actual: String?, requested: String?): Boolean {
        val actualRank = neteaseRank(actual) ?: return false
        val requestedRank = neteaseRank(requested) ?: return false
        return actualRank < requestedRank
    }

    fun recoveryLevels(providerId: String, cacheKey: String, lower: Boolean): List<String> {
        val parts = cacheKey.split(':', limit = 4)
        if (parts.firstOrNull() != providerId) return emptyList()
        val level = parts.getOrNull(2) ?: return emptyList()
        return when (providerId) {
            MusicProviders.NETEASE -> when {
                neteaseRank(level) == null -> emptyList()
                lower -> HIGH_RES_STEREO.filter { isLowerNeteaseLevel(it, level) }
                else -> listOf(level)
            }
            MusicProviders.QQ -> when (level) {
                "F000" -> if (lower) listOf("exhigh", "standard") else listOf(MASTER)
                "M800" -> if (lower) listOf("standard") else listOf("exhigh")
                "M500" -> if (lower) emptyList() else listOf("standard")
                else -> emptyList()
            }
            else -> emptyList()
        }
    }

    private fun neteaseRank(level: String?): Int? = when (level) {
        DOLBY -> 6
        MASTER -> 5
        HI_RES -> 4
        "lossless" -> 3
        "exhigh" -> 2
        "higher" -> 1
        "standard" -> 0
        else -> null
    }

    /**
     * 同一首歌不同档位副本的高低，两个平台的缓存键都认（QQ 第三段是文件前缀）。
     * 淘汰缓存时被更高档副本取代的旧副本最先删。
     */
    fun rank(cacheKey: String?): Int {
        val parts = cacheKey?.split(':') ?: return 0
        if (parts.size < 3) return 0
        return when (parts[0]) {
            "netease" -> neteaseRank(parts[2]) ?: 0
            "qq" -> when (parts[2]) {
                "F000", "A000" -> 3
                "M800" -> 2
                else -> 0
            }
            else -> 0
        }
    }
}
