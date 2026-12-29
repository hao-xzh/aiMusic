package app.pipo.flutter.preview

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.ryanheise.audioservice.AudioServiceActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : AudioServiceActivity() {
    private var picker: MethodChannel? = null
    private val qqQrOwner = Any()
    private var qqQr: QqQrPlugin? = null
    private var voice: VoiceOutput? = null
    private var lyricHdr: LyricHdrSurface? = null
    private var pending: MethodChannel.Result? = null
    private val images = Executors.newSingleThreadExecutor()

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger
        val plugins = flutterEngine.plugins
        qqQr = plugins.get(QqQrPlugin::class.java) as? QqQrPlugin
            ?: QqQrPlugin().also { plugins.add(it) }
        voice = VoiceOutput(messenger)
        if (Build.VERSION.SDK_INT >= 34) {
            lyricHdr = LyricHdrSurface(this, messenger, images)
        }
        picker = MethodChannel(messenger, "app.pipo.flutter/cover").also { channel ->
            channel.setMethodCallHandler { call, result ->
                when {
                    call.method != "pick" -> result.notImplemented()
                    pending != null -> result.error("busy", null, null)
                    else -> pickCover(result)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        qqQr?.setResumed(qqQrOwner, true)
        lyricHdr?.setResumed(true)
    }

    override fun onPause() {
        qqQr?.setResumed(qqQrOwner, false)
        lyricHdr?.setResumed(false)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        lyricHdr?.refreshWindow()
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
        qqQr?.setResumed(qqQrOwner, false)
        qqQr = null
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
        images.shutdown()
        super.onDestroy()
    }

    private companion object {
        const val PICK_COVER = 0x5049
    }
}
