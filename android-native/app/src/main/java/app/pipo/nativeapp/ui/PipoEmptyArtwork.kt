package app.pipo.nativeapp.ui

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pipo.nativeapp.R
import coil.compose.AsyncImage
import coil.request.ImageRequest

internal enum class EmptyArtworkKind { Home, Library, Playlist, Queue, Search, Taste, Chat }

/** Decorative illustrations accompany the existing empty-state copy and actions. */
@Composable
internal fun PipoEmptyArtwork(
    kind: EmptyArtworkKind,
    modifier: Modifier = Modifier,
    size: Dp = 140.dp,
) {
    val resource = when (kind) {
        EmptyArtworkKind.Home -> R.drawable.pipo_empty_home
        EmptyArtworkKind.Library -> R.drawable.pipo_empty_library
        EmptyArtworkKind.Playlist -> R.drawable.pipo_empty_playlist
        EmptyArtworkKind.Queue -> R.drawable.pipo_empty_queue
        EmptyArtworkKind.Search -> R.drawable.pipo_empty_search
        EmptyArtworkKind.Taste -> R.drawable.pipo_empty_taste
        EmptyArtworkKind.Chat -> R.drawable.pipo_empty_chat
    }
    val context = LocalContext.current
    val pixels = with(LocalDensity.current) { size.roundToPx().coerceAtLeast(1) }
    val request = remember(context, resource, pixels) {
        ImageRequest.Builder(context)
            .data(resource)
            .size(pixels, pixels)
            .crossfade(false)
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = null,
        modifier = modifier.size(size),
        contentScale = ContentScale.Fit,
    )
}
