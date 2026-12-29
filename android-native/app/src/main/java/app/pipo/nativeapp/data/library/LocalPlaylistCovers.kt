package app.pipo.nativeapp.data.library

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.util.AtomicFile
import android.util.Base64
import coil.Coil
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Scale
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 仅给 Pipo 界面提供封面，独立于平台歌单、曲目、同步快照和系统备份。 */
internal class LocalPlaylistCovers(context: Context, val accountKey: String) {
    private val app = context.applicationContext
    private val directory by lazy { File(app.noBackupFilesDir, "playlist-covers/${encode(accountKey)}") }
    private val lock = Mutex()
    private val entries = MutableStateFlow<Map<String, String>>(emptyMap())
    val urls = entries.asStateFlow()
    private var loaded = false

    suspend fun load() = withContext(Dispatchers.IO) {
        lock.withLock {
            if (loaded || accountKey.isBlank()) return@withLock
            entries.value = buildMap {
                directory.listFiles()?.forEach { file ->
                    if (file.extension != "jpg" || file.length() == 0L) return@forEach
                    val id = runCatching {
                        Base64.decode(file.nameWithoutExtension, FLAGS).toString(Charsets.UTF_8)
                    }.getOrNull() ?: return@forEach
                    put(id, displayUrl(file))
                }
            }
            loaded = true
        }
    }

    suspend fun update(id: String, image: Uri?) = withContext(Dispatchers.IO) {
        require(accountKey.isNotBlank() && id.isNotBlank())
        load()
        lock.withLock {
            val file = File(directory, "${encode(id)}.jpg")
            val atomic = AtomicFile(file)
            if (image == null) {
                atomic.delete()
                check(!file.exists())
                entries.value = entries.value - id
                return@withLock
            }
            require(image.scheme == "content")
            val request = ImageRequest.Builder(app)
                .data(image).size(1280, 1280).scale(Scale.FIT).allowHardware(false)
                .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED)
                .networkCachePolicy(CachePolicy.DISABLED).build()
            val result = Coil.imageLoader(app).execute(request) as? SuccessResult
            val bitmap = (result?.drawable as? BitmapDrawable)?.bitmap ?: error("无法读取图片")
            check(directory.isDirectory || directory.mkdirs())
            val output = atomic.startWrite()
            try {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output))
                atomic.finishWrite(output)
            } catch (failure: Throwable) {
                atomic.failWrite(output)
                throw failure
            }
            entries.value = entries.value + (id to displayUrl(file))
        }
    }

    // 文件名稳定，版本用于隔离更换前后的 Coil 图片及封面取色缓存。
    private fun displayUrl(file: File): String = Uri.fromFile(file).buildUpon()
        .appendQueryParameter("v", file.lastModified().toString()).build().toString()

    private fun encode(value: String) = Base64.encodeToString(value.toByteArray(), FLAGS)

    private companion object {
        const val FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
    }
}
