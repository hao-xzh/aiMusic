package app.pipo.nativeapp.ui

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.pipo.nativeapp.data.coverImageRequest
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val SoftEase = CubicBezierEasing(0.4f, 0f, 0.2f, 1f)

internal data class LoadedCover(
    val url: String?,
    val painter: Painter?,
    val colors: EdgeColors = EmptyCoverColors,
    val playerBitmap: Bitmap? = null,
) {
    // 增强结果随这一帧一起淡出，不写回 Coil，也不参与取色、唱片架或队列飞行动画。
    var hdrArtwork by mutableStateOf<HdrCoverArtwork?>(null)
}

internal data class HdrCoverArtwork(val painter: Painter, val mode: String)

internal data class CoverFrames(val previous: LoadedCover?, val current: LoadedCover)

internal class CoverTransition {
    var frames by mutableStateOf(CoverFrames(null, LoadedCover(null, null)))
    var progress by mutableFloatStateOf(1f)
    var showCurrent by mutableStateOf(false)
}

private data class DecodedCover(val url: String?, val painter: Painter?, val drawable: android.graphics.drawable.Drawable?)

internal val LocalPlayerCoverTransition = staticCompositionLocalOf<CoverTransition?> { null }

internal val LocalCoverTransitionVisible = staticCompositionLocalOf { true }
internal val LocalPlayerArtworkMediaId = staticCompositionLocalOf<String?> { null }

/** 可见时在新图解码后过渡；不可见期间直接同步，恢复页面不补播旧封面动画。 */
@Composable
fun CrossfadeCoverImage(
    url: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    durationMs: Int = 720,
    maxDecodeSizePx: Int? = 960,
    reportPlayerArtwork: Boolean = false,
) {
    Box(modifier = modifier) {
        val transition = rememberCoverTransition(
            url, LocalCoverTransitionVisible.current, durationMs, maxDecodeSizePx,
            LocalPlayerArtworkMediaId.current.takeIf { reportPlayerArtwork },
            contentScale = contentScale,
        )
        CoverTransitionImage(transition, contentScale)
    }
}

@Composable
internal fun MiniPlayerCoverImage(url: String?, mediaId: String?, modifier: Modifier) {
    val artworkUrl = url?.takeIf { it.isNotBlank() }
    Box(modifier = modifier) {
        // URI 缺失时重置淡变帧，后续有图也不会带回上一首封面。
        key(artworkUrl != null) {
            val transition = rememberCoverTransition(
                artworkUrl, LocalCoverTransitionVisible.current, 720, 160, mediaId,
                observationSurfacePrefix = "player_cover:mini",
            )
            CoverTransitionImage(transition, ContentScale.Crop)
        }
    }
}

@Composable
internal fun rememberCoverTransition(
    url: String?,
    isVisible: Boolean,
    durationMs: Int,
    maxDecodeSizePx: Int?,
    observedMediaId: String?,
    contentScale: ContentScale = ContentScale.Crop,
    sampleColors: Boolean = false,
    seedColors: EdgeColors? = null,
    observationSurfacePrefix: String = "player_cover",
): CoverTransition {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val queueLanding = LocalQueueCoverLanding.current
    val previewSeed = queueLanding.seed?.takeIf { it.url == url }
    val landingSeed = if (sampleColors) queueLanding.playerSeed(url) else previewSeed
    val landingPainter = remember(landingSeed?.bitmap) { landingSeed?.let { BitmapPainter(it.bitmap.asImageBitmap()) } }
    var installedLandingSeed by remember { mutableStateOf<QueueCoverSeed?>(null) }
    val latestVisible by rememberUpdatedState(isVisible)
    val latestUrl by rememberUpdatedState(url)
    val observationSurface = remember(observationSurfacePrefix) { "$observationSurfacePrefix:${java.util.UUID.randomUUID()}" }
    DisposableEffect(observedMediaId, url) {
        if (observedMediaId != null) app.pipo.nativeapp.playback.PlayerPresentationState.imageState(
            observationSurface, observedMediaId, url, if (url.isNullOrBlank()) "missing_uri" else "loading")
        onDispose { app.pipo.nativeapp.playback.PlayerPresentationState.removeSurface(observationSurface) }
    }
    val latestDuration by rememberUpdatedState(durationMs)
    val scope = rememberCoroutineScope()
    val transition = remember { CoverTransition() }
    var decoded by remember(url) { mutableStateOf<DecodedCover?>(null) }
    var animationJob by remember { mutableStateOf<Job?>(null) }
    var needsSync by remember { mutableStateOf(true) }
    var wasActive by remember { mutableStateOf(false) }
    var immediateUrl by remember { mutableStateOf(url) }
    val isActive = isVisible && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    val model = remember(context, url, maxDecodeSizePx) {
        coverImageRequest(context, url, maxDecodeSizePx)
    }

    fun finishTransition() {
        animationJob?.cancel()
        animationJob = null
        transition.frames = transition.frames.copy(previous = null)
        transition.progress = 1f
    }

    fun showCover(next: LoadedCover) {
        val (previous, current) = transition.frames
        if (next.url != latestUrl || next == current) return
        val animateChange = latestVisible && wasActive && !needsSync && immediateUrl != next.url && current.url != next.url &&
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        // 连续切歌沿用当前占主导的封面及其整套取色。
        val outgoing = if (previous != null && transition.progress < 0.5f) previous else current
        finishTransition()
        if (animateChange && (outgoing.painter != null || outgoing.colors !== EmptyCoverColors) && latestDuration > 0) {
            transition.frames = CoverFrames(outgoing, next)
            transition.progress = 0f
            animationJob = scope.launch {
                animate(0f, 1f, animationSpec = tween(latestDuration, easing = SoftEase)) { value, _ ->
                    transition.progress = value
                }
                transition.frames = CoverFrames(null, next)
            }
        } else {
            transition.frames = CoverFrames(null, next)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_RESUME) {
                // 生命周期回调直接结束动画，不依赖后台已经暂停的 Compose 帧时钟。
                needsSync = true
                finishTransition()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            animationJob?.cancel()
        }
    }
    SideEffect {
        if (!isActive || !wasActive || needsSync) {
            // 即使这首歌的图到恢复后才解码成功，也只直接显示这一次同步的目标。
            immediateUrl = url
            needsSync = false
            finishTransition()
        } else if (immediateUrl != url) {
            immediateUrl = null
        }
        wasActive = isActive
        if (url == null) showCover(LoadedCover(null, null))
        if (landingSeed == null) installedLandingSeed = null
        if (landingPainter != null && installedLandingSeed !== landingSeed) {
            finishTransition()
            val landed = LoadedCover(
                url, landingPainter, seedColors ?: EmptyCoverColors,
                playerBitmap = if (sampleColors) landingSeed?.bitmap else null,
            )
            transition.frames = CoverFrames(null, landed)
            immediateUrl = url
            installedLandingSeed = landingSeed
        }
        val current = transition.frames.current
        // 恢复后若目标仍未就绪，封面和颜色一起清除旧曲的可见状态。
        transition.showCurrent = current.url == url || (isActive && immediateUrl != url)
        if (current.url == url && current.painter != null) observedMediaId?.let {
            app.pipo.nativeapp.playback.PlayerPresentationState.imageState(observationSurface, it, url, "loaded")
        }
    }
    LaunchedEffect(decoded, landingSeed, previewSeed) {
        val result = decoded ?: return@LaunchedEffect
        if (result.url != latestUrl || previewSeed != null) return@LaunchedEffect
        // 保留已经飞入的封面，直到可见载入可接手；网络失败时也继续显示落位图。
        if (landingSeed != null && result.painter == null) return@LaunchedEffect
        val colors = if (sampleColors && result.url != null && result.drawable != null) {
            sampleDecodedCover(result.url, result.drawable) ?: EmptyCoverColors
        } else EmptyCoverColors
        val bitmap = if (sampleColors) (result.drawable as? BitmapDrawable)?.bitmap else null
        showCover(LoadedCover(result.url, result.painter, colors, bitmap))
        if (landingSeed != null) queueLanding.releasePlayerSeed(landingSeed)
        if (result.url == latestUrl && result.painter == null && observedMediaId != null) {
            app.pipo.nativeapp.playback.PlayerPresentationState.imageState(observationSurface, observedMediaId, url, "load_failed")
        }
    }
    if (sampleColors && Build.VERSION.SDK_INT >= 34 && LocalPlayerHdr.current && transition.showCurrent) {
        val frame = transition.frames.current
        LaunchedEffect(frame) {
            val original = frame.playerBitmap ?: return@LaunchedEffect
            if (frame.hdrArtwork != null) return@LaunchedEffect
            val enhanced = withContext(Dispatchers.Default) { playerCoverWithGainmap(original) }
            // 新封面先按原节奏显示。切歌取消后，旧图的结果不能覆盖新帧。
            if (frame === transition.frames.current) {
                frame.hdrArtwork = when {
                    enhanced == null -> frame.painter?.let { HdrCoverArtwork(it, "original_fallback") }
                    enhanced === original -> frame.painter?.let { HdrCoverArtwork(it, "native_gainmap") }
                    else -> HdrCoverArtwork(BitmapPainter(enhanced.asImageBitmap()), "generated_gainmap")
                }
            }
        }
    }
    AsyncImage(
        model = model,
        contentDescription = null,
        contentScale = contentScale,
        modifier = Modifier.fillMaxSize().graphicsLayer { alpha = 0f },
        onSuccess = { state ->
            if (state.result.request.data == latestUrl) {
                decoded = DecodedCover(latestUrl, state.painter, state.result.drawable)
            }
        },
        onError = { state ->
            val current = transition.frames.current
            if (state.result.request.data == latestUrl && (current.url != latestUrl || current.painter == null)) {
                decoded = DecodedCover(latestUrl, null, null)
            }
        },
    )
    return transition
}

@Composable
internal fun PlayerCoverImage(url: String?, modifier: Modifier = Modifier) {
    val transition = LocalPlayerCoverTransition.current
    if (transition == null) {
        if (url != null) CrossfadeCoverImage(url, modifier, durationMs = PipoMotion.CoverFadeMs, reportPlayerArtwork = true)
    } else {
        val trace = LocalPlayerHdrTrace.current
        Box(modifier) { CoverTransitionImage(transition, ContentScale.Crop, trace, url) }
    }
}

@Composable
private fun CoverTransitionImage(
    transition: CoverTransition,
    contentScale: ContentScale,
    trace: PlayerHdrTrace? = null,
    targetUrl: String? = null,
) {
    val source = LocalQueueCoverSource.current
    if (source != null) {
        DisposableEffect(source, transition) {
            val readArtwork = {
                if (transition.showCurrent) {
                    val (previous, current) = transition.frames
                    QueueCoverVisibleArtwork(previous?.painter, current.painter, transition.progress)
                } else null
            }
            source.artwork = readArtwork
            onDispose { if (source.artwork === readArtwork) source.artwork = null }
        }
    }
    if (transition.showCurrent) {
        val (previous, current) = transition.frames
        val hdr = transition === LocalPlayerCoverTransition.current && LocalPlayerHdr.current
        fun LoadedCover.visiblePainter() = if (hdr) hdrArtwork?.painter ?: painter else painter
        previous?.visiblePainter()?.let { painter ->
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = contentScale,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    // 保留底层画面，避免两层同时降 opacity 露出底色。
                    alpha = if (current.painter == null) 1f - transition.progress else 1f
                },
            )
        }
        current.visiblePainter()?.let { painter ->
            val traceModifier = if (trace != null && targetUrl != null && current.url == targetUrl && previous == null) {
                val mode = when {
                    !hdr -> "sdr"
                    current.playerBitmap == null -> "original_fallback"
                    else -> current.hdrArtwork?.mode
                }
                if (mode != null) {
                    remember(trace, transition, current, mode) {
                        var recorded = false
                        Modifier.drawWithContent {
                            drawContent()
                            if (!recorded && size.width > 0f && size.height > 0f && transition.showCurrent &&
                                transition.frames.current === current && transition.progress >= 1f
                            ) {
                                recorded = true
                                val hardware = drawContext.canvas.nativeCanvas.isHardwareAccelerated
                                trace.cover(if (hardware) mode else "sdr", hardware)
                            }
                        }
                    }
                } else Modifier
            } else Modifier
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = contentScale,
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = transition.progress }.then(traceModifier),
            )
        }
    }
}
