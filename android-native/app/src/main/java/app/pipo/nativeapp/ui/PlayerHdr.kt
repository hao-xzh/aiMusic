package app.pipo.nativeapp.ui

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Gainmap
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.View
import android.view.Window
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import app.pipo.nativeapp.DiagnosticsLogStore
import java.util.function.Consumer

internal val LocalPlayerHdr = compositionLocalOf { false }
internal val LocalPlayerHdrTrace = compositionLocalOf<PlayerHdrTrace?> { null }

@Composable
internal fun rememberPlayerHdrTrace(
    window: Window?,
    visible: Boolean,
    trackId: String?,
    hdr: Boolean,
    lyricsVisible: Boolean,
    landscape: Boolean,
): PlayerHdrTrace? {
    if (!visible || !LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.RESUMED)) {
        return null
    }
    val view = LocalView.current
    return remember(window, view, trackId, hdr, lyricsVisible, landscape) {
        PlayerHdrTrace(window, view, hdr, lyricsVisible)
    }
}

/** 记录实际提交到 Canvas 的路径。只在状态改变时查询显示器，不采集歌词、图片或曲目地址。 */
internal class PlayerHdrTrace(
    private val window: Window?,
    private val view: View,
    private val enabled: Boolean,
    private val lyricsVisible: Boolean,
) {
    private val session = SystemClock.elapsedRealtime()
    private var lastCover: String? = null
    private var lastLyrics: String? = null
    private var coverHardware = false
    private var lyricsHardware = false

    fun cover(mode: String, hardware: Boolean) {
        if (lastCover == mode && coverHardware == hardware) return
        lastCover = mode
        coverHardware = hardware
        report("cover_hdr", mode, hardware)
    }

    fun lyrics(mode: String, hardware: Boolean) {
        if (!lyricsVisible || lastLyrics == mode && lyricsHardware == hardware) return
        lastLyrics = mode
        lyricsHardware = hardware
        report("lyrics_hdr", mode, hardware)
    }

    private fun report(event: String, mode: String, hardware: Boolean) {
        val display = view.display
        val ratio = if (Build.VERSION.SDK_INT >= 34 && display?.isHdrSdrRatioAvailable == true) {
            display.hdrSdrRatio.takeIf { it.isFinite() }
        } else null
        val windowHdr = window?.colorMode == ActivityInfo.COLOR_MODE_HDR
        val gainmap = mode == "sweep_gainmap" || mode == "generated_gainmap" || mode == "native_gainmap"
        val reason = when {
            Build.VERSION.SDK_INT < 34 -> "android_below_14"
            !hardware -> "software_canvas"
            display?.isHdr != true -> "display_not_hdr"
            !view.resources.configuration.isScreenWideColorGamut -> "no_wide_color"
            ratio == null -> "ratio_unavailable"
            !windowHdr -> "window_sdr"
            ratio <= 1f -> "no_headroom"
            !enabled -> "hdr_inactive"
            !gainmap -> mode
            else -> "gainmap_drawn"
        }
        DiagnosticsLogStore.record(
            area = "player_hdr",
            event = event,
            fields = mapOf(
                "session" to session, "mode" to mode, "hardware" to hardware,
                "windowHdr" to windowHdr, "hdrSdrRatio" to ratio,
                "hdrDrawn" to (reason == "gainmap_drawn"), "reason" to reason,
            ),
        )
    }
}

@RequiresApi(34)
internal fun playerGainmap(map: Bitmap, peak: Float) = Gainmap(map).apply {
    setRatioMin(1f, 1f, 1f)
    setRatioMax(peak, peak, peak)
    setGamma(1f, 1f, 1f)
    setEpsilonSdr(0f, 0f, 0f)
    setEpsilonHdr(0f, 0f, 0f)
    setMinDisplayRatioForHdrTransition(1f)
    setDisplayRatioForFullHdr(peak)
}

/** 播放器收起后仍留在 composition，窗口模式必须跟随实际路由和前台生命周期。 */
@Composable
internal fun rememberPlayerHdr(window: Window?, visible: Boolean): Boolean {
    if (Build.VERSION.SDK_INT < 34 || !visible || window == null ||
        !LocalConfiguration.current.isScreenWideColorGamut
    ) return false
    val view = LocalView.current
    var active by remember(window, view) { mutableStateOf(false) }
    LifecycleResumeEffect(window, view) {
        val displays = view.context.getSystemService(DisplayManager::class.java)
        val previousMode = window.colorMode
        val previousHeadroom = if (Build.VERSION.SDK_INT >= 35) window.desiredHdrHeadroom else 0f
        var requestedDisplay: Display? = null
        val ratioListener = Consumer<Display> { display ->
            if (display === requestedDisplay) active = display.hdrSdrRatio > 1f
        }
        fun restore() {
            val display = requestedDisplay ?: return
            requestedDisplay = null
            display.unregisterHdrSdrRatioChangedListener(ratioListener)
            active = false
            window.colorMode = previousMode
            if (Build.VERSION.SDK_INT >= 35) window.desiredHdrHeadroom = previousHeadroom
        }
        fun refresh() {
            val display = view.display?.takeIf {
                view.isHardwareAccelerated && it.isHdr && it.isHdrSdrRatioAvailable
            }
            if (display == requestedDisplay) return
            restore()
            if (display == null) return
            try {
                display.registerHdrSdrRatioChangedListener(view.context.mainExecutor, ratioListener)
            } catch (_: IllegalStateException) {
                return // 外接屏在查询和注册之间断开。
            }
            requestedDisplay = display
            // SDR 窗口在切换前可能只报告 1。先请求 HDR，只有实际存在亮度余量时才替换绘制。
            window.colorMode = ActivityInfo.COLOR_MODE_HDR
            if (Build.VERSION.SDK_INT >= 35) window.desiredHdrHeadroom = 2f
            active = display.hdrSdrRatio > 1f
        }
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = refresh()
            override fun onDisplayChanged(displayId: Int) = refresh()
            override fun onDisplayRemoved(displayId: Int) = refresh()
        }
        displays?.registerDisplayListener(listener, null)
        refresh()
        onPauseOrDispose {
            displays?.unregisterDisplayListener(listener)
            restore()
        }
    }
    return active
}
