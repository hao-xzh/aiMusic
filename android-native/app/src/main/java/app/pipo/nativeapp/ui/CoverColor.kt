package app.pipo.nativeapp.ui

import android.graphics.Bitmap.Config
import android.graphics.drawable.Drawable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.drawable.toBitmap
import app.pipo.nativeapp.data.coverImageRequest
import coil.Coil
import coil.request.SuccessResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

data class EdgeColors(
    val top: IntArray?,
    val bottom: IntArray?,
    val right: IntArray?,
    val left: IntArray? = null,
    val lower: IntArray? = null,
    // 底部半透明交界处的代表色。
    val seam: IntArray? = null,
    // 有足够覆盖面积的彩色簇。灰度封面保持 null。
    val accent: IntArray? = null,
    // 当前可见裁切内的代表色。
    val ambient: IntArray? = null,
    val rightUpper: IntArray? = null,
    val rightMiddle: IntArray? = null,
    val rightLower: IntArray? = null,
    val bottomLeft: IntArray? = null,
    val bottomMiddle: IntArray? = null,
    val bottomRight: IntArray? = null,
    // 沿相应方向有连续覆盖时延续接缝色，否则使用画面代表色。
    val bottomSurface: IntArray? = null,
    val rightSurface: IntArray? = null,
) {
    internal var coverSample: CoverColorSample? = null
    internal var titleLightness: IntRange? = null

    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
}

enum class Tone { Light, Dark }

internal val EmptyCoverColors = EdgeColors(null, null, null)

private const val COVER_EDGE_COLORS_CACHE_SIZE = 128
private const val COVER_EDGE_COLORS_TIMEOUT_MS = 10_000L
private val coverEdgeColorsCache = Collections.synchronizedMap(
    object : LinkedHashMap<String, EdgeColors>(COVER_EDGE_COLORS_CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, EdgeColors>?): Boolean =
            size > COVER_EDGE_COLORS_CACHE_SIZE
    },
)
private val coverEdgeColorsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private val coverEdgeColorsInFlight = ConcurrentHashMap<String, Deferred<EdgeColors?>>()

internal fun cachedCoverEdgeColors(url: String?): EdgeColors? =
    url?.takeIf { it.isNotBlank() }?.let { coverEdgeColorsCache[it] }

@Composable
internal fun usePlayerCoverEdgeColors(trackId: String?, artworkUrl: String?): EdgeColors {
    val landing = LocalQueueCoverLanding.current
    val active = useCoverEdgeColors(artworkUrl, landing.playerPalette(trackId, artworkUrl)?.colors)
    return landing.preview?.palette?.colors ?: active
}

@Composable
fun useCoverEdgeColors(url: String?): EdgeColors = useCoverEdgeColors(url, landedColors = null)

@Composable
private fun useCoverEdgeColors(url: String?, landedColors: EdgeColors?): EdgeColors {
    val context = LocalContext.current
    // URL 切换时保留上一首的 palette，直到新封面采样完成。旧的 remember(url)
    // 会先把背景打回空色，再突然跳到新色；封面虽在 cross-fade，过渡色层却会闪一下。
    var colors by remember {
        mutableStateOf(
            cachedCoverEdgeColors(url) ?: EdgeColors(null, null, null),
        )
    }
    LaunchedEffect(url, landedColors) {
        if (landedColors != null) {
            if (!url.isNullOrBlank()) coverEdgeColorsCache[url] = landedColors
            colors = landedColors
            return@LaunchedEffect
        }
        if (url.isNullOrBlank()) {
            colors = EdgeColors(null, null, null)
            return@LaunchedEffect
        }
        coverEdgeColorsCache[url]?.let { cached ->
            colors = cached
            return@LaunchedEffect
        }
        val sampled = loadCoverEdgeColors(context, url)
        if (sampled == null) {
            // 新封面获取失败时不能整首沿用上一首的颜色；回到中性 palette 也通过
            // backdrop 的 1100ms 色彩动画过渡，不会出现一帧硬闪。
            colors = EdgeColors(null, null, null)
            return@LaunchedEffect
        }
        colors = sampled
    }
    return landedColors ?: colors
}

internal suspend fun loadCoverEdgeColors(context: android.content.Context, url: String): EdgeColors? {
    coverEdgeColorsCache[url]?.let { return it }
    val deferred = coverEdgeColorsInFlight.computeIfAbsent(url) {
        // 外层 cache miss 后前一个任务可能刚好已经完成；这里再查一次，
        // 避免在 map 插入竞态下为同一 URL 重复加载和采样。
        coverEdgeColorsCache[url]?.let { return@computeIfAbsent CompletableDeferred<EdgeColors?>(it) }
        val appContext = context.applicationContext
        coverEdgeColorsScope.async {
            try {
                withTimeoutOrNull(COVER_EDGE_COLORS_TIMEOUT_MS) {
                    // 共用播放封面的 Coil 请求和缓存键，裁切变化只重新取色。
                    val request = coverImageRequest(appContext, url, maxDecodeSizePx = 960)
                    val result = Coil.imageLoader(appContext).execute(request) as? SuccessResult
                    val drawable = result?.drawable ?: return@withTimeoutOrNull null
                    sampleDecodedCover(url, drawable)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
        }
    }
    // 即使任务在 computeIfAbsent 返回前完成，回调注册也会立即移除刚写入的同一实例。
    // 已完成（含失败）的任务不留在 in-flight 表；成功结果由有界 LRU 保留。
    deferred.invokeOnCompletion { coverEdgeColorsInFlight.remove(url, deferred) }
    return deferred.await()
}

/** Sample the same decode that the player is about to display. */
internal suspend fun sampleDecodedCover(url: String, drawable: Drawable): EdgeColors? {
    coverEdgeColorsCache[url]?.let { return it }
    return try {
        withContext(Dispatchers.Default) {
            val bitmap = (drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
            val sampled = if (bitmap != null) {
                sampleCoverColors(bitmap)
            } else {
                val (width, height) = coverSampleSize(drawable.intrinsicWidth, drawable.intrinsicHeight)
                val rendered = drawable.toBitmap(width, height, Config.ARGB_8888)
                try {
                    sampleCoverColors(rendered, drawable.intrinsicWidth, drawable.intrinsicHeight)
                } finally {
                    rendered.recycle()
                }
            }
            coverEdgeColorsCache.putIfAbsent(url, sampled) ?: sampled
        }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }
}

/** 歌词扫描交界处沿用封面强调色，灰度封面保持透明。 */
fun lyricAccent(accent: IntArray?): Color = rgbToColor(accent, Color.Transparent)

fun computeTone(rgb: IntArray?): Tone {
    if (rgb == null || rgb.size < 3) return Tone.Light
    return toneForColor(rgbToColor(rgb))
}

/** 已唱字符色：full opaque，灰底封面下也能拉开对比度。
 *  之前 0xEB / 0xF5（α 0.92 / 0.96）在 luma ≈ 145 的灰封面上对比不够 → 高亮看不清 */
fun pickFg(tone: Tone): Color =
    if (tone == Tone.Dark) Color(0xFF000000) else Color(0xFFFFFFFF)

fun pickFgDim(tone: Tone): Color =
    if (tone == Tone.Dark) Color(0x8C000000) else Color(0x9EFFFFFF)

/** 未唱字符色：YRC/慢词/普通逐字都从这里取底色。
 *  Apple Music 的"灰一档"观感：浅底（白字）压到 ~0.44，深底（黑字）压到 ~0.40，
 *  跟已唱字符（fg=1.0）形成清晰对比；同时守住 distance=1 行 rowAlpha(0.36) < fgUnsung
 *  的红线（未来邻句不会比 active 行未唱字符更亮）。 */
fun pickFgUnsung(tone: Tone): Color =
    if (tone == Tone.Dark) Color(0x66000000) else Color(0x70FFFFFF)

fun appleMusicPureSurfaceColor(edges: EdgeColors, fallback: Color = PipoColors.Bg1): Color =
    rgbToColor(edges.ambient ?: edges.bottom ?: edges.top ?: edges.right ?: edges.left, fallback)

fun appleMusicPortraitSurfaceColor(edges: EdgeColors, fallback: Color = PipoColors.Bg1): Color =
    rgbToColor(edges.bottomSurface ?: edges.ambient ?: edges.seam ?: edges.lower ?: edges.bottom, fallback)

fun appleMusicLandscapeSurfaceColor(edges: EdgeColors, fallback: Color = PipoColors.Bg1): Color =
    rgbToColor(edges.rightSurface ?: edges.ambient ?: edges.right ?: edges.seam ?: edges.lower
        ?: edges.bottom ?: edges.top ?: edges.left, fallback)

fun appleMusicLandscapeCoverColor(edges: EdgeColors, fallback: Color = PipoColors.Bg1): Color =
    rgbToColor(edges.rightMiddle ?: edges.right, appleMusicLandscapeSurfaceColor(edges, fallback))

/** Leave the seam untouched. Only soften vivid colors across the larger reading surface. */
internal fun Color.readingSurface(): Color {
    val chroma = maxOf(red, green, blue) - minOf(red, green, blue)
    val amount = ((chroma - 0.32f) / 0.68f).coerceIn(0f, 1f) * 0.20f
    if (amount == 0f) return this
    val neutral = red * 0.213f + green * 0.715f + blue * 0.072f
    return Color(red + (neutral - red) * amount, green + (neutral - green) * amount, blue + (neutral - blue) * amount)
}

fun toneForColor(color: Color): Tone {
    val luminance = color.luminance()
    val blackContrast = (luminance + 0.05f) / 0.05f
    val whiteContrast = 1.05f / (luminance + 0.05f)
    return if (blackContrast >= whiteContrast) Tone.Dark else Tone.Light
}

fun rgbToColor(rgb: IntArray?, fallback: Color = PipoColors.Bg1): Color {
    if (rgb == null || rgb.size < 3) return fallback
    return Color(red = rgb[0] / 255f, green = rgb[1] / 255f, blue = rgb[2] / 255f)
}
