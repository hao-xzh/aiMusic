package app.pipo.nativeapp.ui

import android.content.Context
import android.graphics.Matrix
import android.view.TextureView
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.ParsingLoadable
import app.pipo.nativeapp.data.AppleMotionArtwork
import app.pipo.nativeapp.data.NativeTrack
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

@Composable
internal fun rememberPlayerMotionArtwork(
    track: NativeTrack?,
    enabled: Boolean,
    isPlaying: Boolean,
): PlayerMotionArtwork? {
    if (!enabled || track == null) return null
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val playing = rememberUpdatedState(isPlaying)
    val artwork = remember(
        track.id, track.musicSource, track.appleAlbumId, track.title, track.artist,
        track.album, track.durationMs, track.studioPlayback != null,
    ) { PlayerMotionArtwork() }

    LaunchedEffect(artwork, lifecycle, context) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                snapshotFlow { playing.value }.first { it }
                val url = try {
                    AppleMotionArtwork.resolve(track)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    null
                } ?: return@repeatOnLifecycle
                snapshotFlow { playing.value }.first { it }
                currentCoroutineContext().ensureActive()
                artwork.start(context, url)
                snapshotFlow { playing.value }.collect { artwork.setPlaying(it) }
            } finally {
                artwork.release()
            }
        }
    }
    return artwork
}

@Composable
internal fun PlayerMotionArtworkLayer(
    artwork: PlayerMotionArtwork?,
    staticUrl: String?,
    modifier: Modifier = Modifier,
    imageScale: Float = 1f,
    staticContent: @Composable () -> Unit,
) {
    val transition = LocalPlayerCoverTransition.current
    val staticSettled by remember(transition, staticUrl) {
        derivedStateOf {
            transition == null || (transition.progress >= 1f &&
                (staticUrl.isNullOrBlank() || transition.frames.current.url == staticUrl))
        }
    }
    var output by remember(artwork) { mutableStateOf<TextureView?>(null) }
    Box(modifier) {
        // Keep the static painter and its transition mounted. An empty texture also reveals it.
        val showVideo = staticSettled && artwork?.hasFrame(output) == true
        Box(Modifier.matchParentSize().zIndex(if (showVideo) 0f else 2f)) { staticContent() }
        if (artwork?.active == true) {
            key(artwork) {
                AndroidView(
                    factory = { context ->
                        ArtworkTextureView(context).also {
                            output = it
                            artwork.attach(it)
                        }
                    },
                    modifier = Modifier.matchParentSize().zIndex(1f).graphicsLayer {
                        scaleX = imageScale
                        scaleY = imageScale
                    },
                    onRelease = {
                        artwork.detach(it)
                        if (output === it) output = null
                    },
                )
            }
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class PlayerMotionArtwork {
    var active by mutableStateOf(false)
        private set
    private var player: ExoPlayer? = null
    private var output: ArtworkTextureView? = null
    private var renderedOutput by mutableStateOf<TextureView?>(null)
    private var playing = false

    fun start(context: Context, url: String) {
        val mediaUrl = url.toHttpUrlOrNull()?.takeIf(AppleMotionArtwork::isVideoUrlAllowed) ?: return
        try {
            val media = HlsMediaSource.Factory(OkHttpDataSource.Factory(artworkVideoClient))
                .setPlaylistParserFactory(ArtworkPlaylistParserFactory())
                .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0))
                .createMediaSource(MediaItem.fromUri(mediaUrl.toString()))
            val instance = ExoPlayer.Builder(context).build()
            player = instance
            instance.setAudioAttributes(AudioAttributes.DEFAULT, false)
            instance.volume = 0f
            instance.trackSelectionParameters = instance.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .setMaxVideoSize(1080, 1920)
                .build()
            instance.repeatMode = Player.REPEAT_MODE_ONE
            instance.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (player === instance) output?.updateVideoSize(videoSize)
                }

                override fun onRenderedFirstFrame() {
                    if (player === instance) renderedOutput = output
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (player !== instance) return
                    AppleMotionArtwork.invalidate(url)
                    release()
                }
            })
            instance.setMediaSource(media)
            instance.prepare()
            active = player === instance
        } catch (error: RuntimeException) {
            release()
            if (error is CancellationException) throw error
        }
    }

    fun setPlaying(value: Boolean) {
        playing = value
        player?.playWhenReady = value && output != null
    }

    fun hasFrame(view: TextureView?): Boolean = view != null && renderedOutput === view

    fun attach(view: ArtworkTextureView) {
        val instance = player ?: return
        renderedOutput = null
        output = view
        view.updateVideoSize(instance.videoSize)
        instance.setVideoTextureView(view)
        instance.playWhenReady = playing
    }

    fun detach(view: TextureView) {
        if (output !== view) return
        renderedOutput = null
        output = null
        player?.apply {
            playWhenReady = false
            clearVideoTextureView(view)
        }
    }

    fun release() {
        output?.let(::detach)
        val instance = player
        player = null
        instance?.release()
        playing = false
        active = false
    }
}

internal class ArtworkTextureView(context: Context) : TextureView(context) {
    private var videoSize = VideoSize.UNKNOWN
    private val crop = Matrix()

    init {
        isOpaque = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun updateVideoSize(size: VideoSize) {
        videoSize = size
        updateCrop()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateCrop()
    }

    private fun updateCrop() {
        if (width == 0 || height == 0 || videoSize.width == 0 || videoSize.height == 0) return
        val videoAspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
        val viewAspect = width.toFloat() / height
        crop.setScale(maxOf(1f, videoAspect / viewAspect), maxOf(1f, viewAspect / videoAspect), width / 2f, height / 2f)
        setTransform(crop)
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private class ArtworkPlaylistParserFactory(
    private val delegate: HlsPlaylistParserFactory = DefaultHlsPlaylistParserFactory(),
) : HlsPlaylistParserFactory by delegate {
    override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> = ParsingLoadable.Parser { uri, input ->
        val playlist = delegate.createPlaylistParser().parse(uri, input)
        // Require a silent video master before Media3 can request any segments.
        if (playlist !is HlsMultivariantPlaylist || playlist.audios.isNotEmpty() || playlist.muxedAudioFormat != null ||
            playlist.variants.isEmpty() || playlist.variants.any {
                MimeTypes.getVideoMediaMimeType(it.format.codecs) == null ||
                    MimeTypes.getAudioMediaMimeType(it.format.codecs) != null
            }
        ) throw IOException("Invalid silent artwork playlist")
        playlist
    }
}

private val artworkVideoClient by lazy {
    OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(15, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            var request = chain.request()
            repeat(5) {
                if (!AppleMotionArtwork.isVideoUrlAllowed(request.url)) throw IOException("Invalid artwork video URL")
                val response = chain.proceed(request)
                if (!response.isRedirect) return@addInterceptor response
                val location = response.header("Location")?.let(request.url::resolve)
                response.close()
                if (location == null) throw IOException("Invalid artwork video redirect")
                request = request.newBuilder().url(location).build()
            }
            throw IOException("Too many artwork video redirects")
        }
        .build()
}
