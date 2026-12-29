package app.pipo.nativeapp.apple

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import androidx.core.graphics.drawable.toBitmap
import coil.imageLoader
import coil.request.ImageRequest
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Resolve once per song for both the system card and the in-app player. */
internal suspend fun appleArtwork(
    context: Context, item: AppleQueueState, remote: AppleMusicRemote,
): Pair<Bitmap, String>? {
    val urls = listOfNotNull(item.current.artworkUrl, item.actual.artwork).filter(String::isNotBlank).distinct()
    for (url in urls) {
        try {
            val request = ImageRequest.Builder(context).data(url).size(640).allowHardware(false).build()
            val drawable = context.imageLoader.execute(request).drawable ?: continue
            return drawable.toBitmap() to url
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Some clients publish a content URI without granting the reader access.
        }
    }
    val bitmap = remote.embeddedArtwork(item.id)?.takeUnless { it.isRecycled } ?: return null
    return withContext(Dispatchers.Default) {
        runCatching {
            val scale = minOf(1f, 640f / maxOf(bitmap.width, bitmap.height))
            val small = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1), true)
            val bytes = ByteArrayOutputStream()
            if (!small.compress(Bitmap.CompressFormat.JPEG, 92, bytes)) return@runCatching null
            small to ("data:image/jpeg;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP))
        }.getOrNull()
    }
}
