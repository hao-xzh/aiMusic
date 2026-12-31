package app.pipo.flutter.preview

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.view.OrientationEventListener
import android.view.WindowManager
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.ryanheise.audioservice.AudioServiceActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : AudioServiceActivity() {
    private var picker: MethodChannel? = null
    private var systemUi: MethodChannel? = null
    private var addedKeepScreenOn = false
    private var playerWindow: PlaybackWindow? = null
    private val recentWindows = ArrayDeque<String>()
    private var detachThermalListener: (() -> Unit)? = null
    private var wantsPlayerHighRefresh = false
    private var playerRefreshRate = 0f
    private var playerPowerReceiver: BroadcastReceiver? = null
    private var statusBarHidden: Boolean? = null
    private var previousBarsBehavior: Int? = null
    private var voice: VoiceOutput? = null
    private var lyricHdr: LyricHdrSurface? = null
    private var portraitObserver: OrientationEventListener? = null
    private var started = false
    private var resumed = false
    private var pending: MethodChannel.Result? = null
    private val images = Executors.newSingleThreadExecutor()
    internal val canStartAgentService: Boolean get() = started

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        AgentBackgroundPlugin.install(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger
        systemUi = MethodChannel(messenger, "app.pipo.flutter/system_ui").also { channel ->
            channel.setMethodCallHandler { call, result ->
                if (call.method == "diagnosticVersion") {
                    @Suppress("DEPRECATION")
                    val info = packageManager.getPackageInfo(packageName, 0)
                    val version = "${info.versionName} (${PackageInfoCompat.getLongVersionCode(info)})"
                    val power = getSystemService(PowerManager::class.java)
                    val thermal = if (Build.VERSION.SDK_INT >= 29) {
                        runCatching { power?.currentThermalStatus }.getOrNull()
                    } else null
                    result.success(
                        buildString {
                            append("$version\nexport thermalStatus=${thermal ?: "unknown"} powerSave=${power?.isPowerSaveMode}")
                            recentWindows.forEach { append("\n$it") }
                            playerWindow?.let { append("\n${it.snapshot()} active") }
                        }
                    )
                    return@setMethodCallHandler
                }
                if (call.method != "setStatusBarHidden" && call.method != "setKeepScreenOn" &&
                    call.method != "setPlayerHighRefresh"
                ) {
                    result.notImplemented()
                    return@setMethodCallHandler
                }
                val enabled = call.arguments as? Boolean
                if (enabled == null) {
                    result.error("invalid_arguments", "Expected a boolean", null)
                    return@setMethodCallHandler
                }
                when (call.method) {
                    "setKeepScreenOn" -> setKeepScreenOn(enabled)
                    "setPlayerHighRefresh" -> setPlayerHighRefresh(enabled)
                    "setStatusBarHidden" -> {
                        statusBarHidden = enabled
                        applyStatusBar(enabled)
                    }
                }
                result.success(null)
            }
        }
        voice = VoiceOutput(messenger, applicationContext)
        if (Build.VERSION.SDK_INT >= 34) {
            lyricHdr = LyricHdrSurface(this, messenger, images)
        }
        picker = MethodChannel(messenger, "app.pipo.flutter/cover").also { channel ->
            channel.setMethodCallHandler { call, result ->
                when {
                    call.method == "portrait" -> {
                        watchPortrait()
                        result.success(null)
                    }
                    call.method == "stopOrientation" -> {
                        stopWatchingPortrait()
                        result.success(null)
                    }
                    call.method != "pick" -> result.notImplemented()
                    pending != null -> result.error("busy", null, null)
                    else -> pickCover(result)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        started = true
        lyricHdr?.setStarted(true)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        syncPlayerRefresh()
        portraitObserver?.enable()
        lyricHdr?.setResumed(true)
    }

    override fun onPause() {
        resumed = false
        syncPlayerRefresh()
        portraitObserver?.disable()
        lyricHdr?.setResumed(false)
        super.onPause()
    }

    override fun onStop() {
        started = false
        // A paused frame scheduler may not send another widget update
        // before resume. Drop the hint now, retaining only the request.
        syncPlayerRefresh(focused = false)
        setKeepScreenOn(false)
        lyricHdr?.setStarted(false)
        super.onStop()
    }

    private fun setPlayerHighRefresh(enabled: Boolean) {
        wantsPlayerHighRefresh = enabled
        syncPlayerRefresh()
    }

    private fun syncPlayerRefresh(focused: Boolean = hasWindowFocus()) {
        // Retain the player's request across a system sheet, but release the
        // window hint and listener until the activity is focused again.
        val active = wantsPlayerHighRefresh && resumed && focused
        val target = if (active) playerRefreshTarget() else 0f
        if (target != 0f && playerPowerReceiver == null) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (playerPowerReceiver === this) syncPlayerRefresh()
                }
            }
            val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            val flags = if (Build.VERSION.SDK_INT >= 33) Context.RECEIVER_NOT_EXPORTED else 0
            registerReceiver(receiver, filter, flags)
            playerPowerReceiver = receiver
        }
        // A power-saving display mode may temporarily hide its 120 Hz option.
        // Keep the existing listener until power saving ends or the player leaves.
        val saving = active && playerPowerReceiver != null &&
            getSystemService(PowerManager::class.java)?.isPowerSaveMode != false
        if (target == 0f && !saving) {
            playerPowerReceiver?.let { unregisterReceiver(it) }
            playerPowerReceiver = null
        }
        val rate = if (saving) 0f else target
        if (playerRefreshRate == rate) return
        val attributes = window.attributes
        // Restore only our hint, keeping any intervening window changes.
        if (attributes.preferredRefreshRate == playerRefreshRate) {
            playerRefreshRate = rate
            attributes.preferredRefreshRate = rate
            window.attributes = attributes
        } else {
            playerRefreshRate = 0f
        }
    }

    private fun playerRefreshTarget(): Float {
        if (Build.VERSION.SDK_INT < 31) return 0f
        val attributes = window.attributes
        if (attributes.preferredDisplayModeId != 0 ||
            attributes.preferredRefreshRate != playerRefreshRate
        ) {
            return 0f
        }
        val bounds = windowManager.maximumWindowMetrics.bounds
        if (minOf(bounds.width(), bounds.height()) >= 600f * resources.displayMetrics.density) return 0f

        val display = window.decorView.display ?: return 0f
        val current = display.mode
        val target = display.supportedModes.firstOrNull {
            it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight &&
                it.refreshRate in 119.5f..120.5f
        }?.refreshRate ?: return 0f
        if (current.refreshRate > target || display.refreshRate > target) return 0f
        // API 34+ treats this hint as seamless-only. Older releases must
        // explicitly list the target as a seamless alternative to this mode.
        if (Build.VERSION.SDK_INT < 34 && current.refreshRate != target &&
            current.alternativeRefreshRates.none { it == target }
        ) return 0f
        return target
    }

    private fun setKeepScreenOn(enabled: Boolean) {
        observePlaybackWindow(enabled && started)
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (enabled && started) {
            if ((window.attributes.flags and flag) == 0) {
                window.addFlags(flag)
                addedKeepScreenOn = true
            }
        } else if (addedKeepScreenOn) {
            window.clearFlags(flag)
            addedKeepScreenOn = false
        }
    }

    // Account only for the visible, playing interval. Two process counters
    // and Android's change callback need no timer, sensor or frame listener.
    private class PlaybackWindow {
        val start = SystemClock.elapsedRealtime()
        private val cpu = Process.getElapsedCpuTime()
        var peak: Int? = null

        fun snapshot(): String {
            val wall = SystemClock.elapsedRealtime() - start
            val used = Process.getElapsedCpuTime() - cpu
            return "player.visible wallMs=$wall processCpuMs=$used thermalPeak=${peak ?: "unknown"}"
        }
    }

    private fun observePlaybackWindow(visible: Boolean) {
        if (visible == (playerWindow != null)) return
        if (!visible) {
            val previous = playerWindow ?: return
            playerWindow = null
            detachThermalListener?.invoke()
            detachThermalListener = null
            if (SystemClock.elapsedRealtime() - previous.start >= 5000) {
                if (recentWindows.size == 5) recentWindows.removeFirst()
                recentWindows.addLast(previous.snapshot())
            }
            return
        }
        val interval = PlaybackWindow()
        playerWindow = interval
        if (Build.VERSION.SDK_INT < 29) return
        val power = getSystemService(PowerManager::class.java) ?: return
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            if (playerWindow === interval) interval.peak = maxOf(interval.peak ?: status, status)
        }
        runCatching {
            power.addThermalStatusListener(listener)
            detachThermalListener = { runCatching { power.removeThermalStatusListener(listener) } }
        }
    }

    // The Flutter window is temporarily locked upright. Wait for the phone
    // itself to return to portrait before restoring automatic rotation.
    private fun watchPortrait() {
        if (portraitObserver != null) return
        val observer = object : OrientationEventListener(this) {
            override fun onOrientationChanged(angle: Int) {
                if (!resumed || portraitObserver !== this) return
                if (angle !in 0..30 && angle !in 330..359) return
                stopWatchingPortrait()
                picker?.invokeMethod("upright", null)
            }
        }
        if (!observer.canDetectOrientation()) return
        portraitObserver = observer
        if (resumed) observer.enable()
    }

    private fun stopWatchingPortrait() {
        portraitObserver?.disable()
        portraitObserver = null
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        syncPlayerRefresh(focused = hasFocus)
        if (hasFocus) statusBarHidden?.let(::applyStatusBar)
        lyricHdr?.refreshWindow()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        syncPlayerRefresh()
        statusBarHidden?.let(::applyStatusBar)
    }

    // Only phones opt in from Dart. Leave navigation, cutout and edge-to-edge
    // policy with the host, including when Flutter restores its system UI.
    private fun applyStatusBar(hidden: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        val statusBars = WindowInsetsCompat.Type.statusBars()
        if (hidden) {
            if (previousBarsBehavior == null) previousBarsBehavior = controller.systemBarsBehavior
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(statusBars)
        } else {
            previousBarsBehavior?.let { controller.systemBarsBehavior = it }
            previousBarsBehavior = null
            controller.show(statusBars)
        }
    }

    private fun pickCover(result: MethodChannel.Result) {
        val pickerIntent = if (Build.VERSION.SDK_INT >= 33) {
            Intent(MediaStore.ACTION_PICK_IMAGES)
        } else {
            Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
        }
        pending = result
        try {
            startActivityForResult(pickerIntent.setType("image/*"), PICK_COVER)
        } catch (_: RuntimeException) {
            pending = null
            result.error("picker", null, null)
        }
    }

    @Deprecated("Used by the FlutterActivity plugin bridge")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != PICK_COVER) {
            super.onActivityResult(requestCode, resultCode, data)
            return
        }
        val reply = pending ?: return
        val uri = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null) {
            pending = null
            reply.success(null)
            return
        }
        images.execute {
            val output = runCatching { saveCover(uri) }.getOrNull()
            runOnUiThread {
                if (reply !== pending) {
                    output?.delete()
                } else {
                    pending = null
                    if (output != null) reply.success(output.path)
                    else reply.error("cover", null, null)
                }
            }
        }
    }

    // Match the existing cover contract: one private JPEG, no library access
    // or original metadata, up to 1280 px on the long edge.
    private fun saveCover(uri: Uri): File {
        require(uri.scheme == "content")
        fun input() = requireNotNull(contentResolver.openInputStream(uri))
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        input().use { BitmapFactory.decodeStream(it, null, options) }
        val edge = maxOf(options.outWidth, options.outHeight)
        require(edge > 0)
        options.inSampleSize = Integer.highestOneBit(maxOf(1, edge / 1280))
        options.inJustDecodeBounds = false
        val orientation = runCatching {
            input().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }
        }.getOrDefault(1)
        val source = requireNotNull(input().use { BitmapFactory.decodeStream(it, null, options) })
        val scale = minOf(1f, 1280f / maxOf(source.width, source.height))
        val transform = Matrix().apply {
            setScale(scale, scale)
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(-90f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(-90f)
            }
        }
        val cover = Bitmap.createBitmap(source, 0, 0, source.width, source.height, transform, true)
        if (cover !== source) source.recycle()
        val directory = File(filesDir, "PipoCovers")
        val output = File(directory, "${UUID.randomUUID()}.jpg")
        try {
            check(directory.isDirectory || directory.mkdirs())
            output.outputStream().use { check(cover.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
            return output
        } catch (failure: Exception) {
            output.delete()
            throw failure
        } finally {
            cover.recycle()
        }
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        systemUi?.setMethodCallHandler(null)
        systemUi = null
        setPlayerHighRefresh(false)
        setKeepScreenOn(false)
        if (statusBarHidden == true && !isFinishing && !isDestroyed) applyStatusBar(false)
        statusBarHidden = null
        previousBarsBehavior = null
        stopWatchingPortrait()
        lyricHdr?.close()
        lyricHdr = null
        picker?.setMethodCallHandler(null)
        picker = null
        pending?.success(null)
        pending = null
        voice?.close()
        voice = null
        super.cleanUpFlutterEngine(flutterEngine)
    }

    override fun onDestroy() {
        stopWatchingPortrait()
        images.shutdown()
        super.onDestroy()
    }

    private companion object {
        const val PICK_COVER = 0x5049
    }
}
