package app.pipo.nativeapp.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect

internal val LocalHomeCoverFlight = compositionLocalOf<HomeCoverFlight?> { null }

/** The wall and player are full-screen siblings in the same root. */
internal class HomeCoverFlight(tile: HomeWallTile) {
    val track = tile.track
    val painter = tile.painter
    val snapshot = homeShelfSnapshot(tile)
    var elapsed by mutableFloatStateOf(0f)
    val arrived by derivedStateOf { elapsed >= 1f }
    val progress: Float get() = queueCoverPlaybackProgress(elapsed)
}

@Composable
internal fun HomeCoverFlightOverlay(
    flight: HomeCoverFlight,
    coverWidthPx: Float,
    coverHeightPx: Float,
    modifier: Modifier,
) {
    if (coverWidthPx <= 0f || coverHeightPx <= 0f) return
    val shared = remember(flight, coverWidthPx, coverHeightPx) {
        val target = QueueCoverLanding(flight, Rect(0f, 0f, coverWidthPx, coverHeightPx),
            QueueCoverMask.Vertical, PortraitPlayerCoverZoom)
        QueueCoverFlight(flight.snapshot, Offset.Zero, target, albumIndex = 0)
    }
    QueueCoverFlightOverlay(shared, { flight.elapsed }, followPlayerLayout = false,
        rootOrigin = Offset.Zero, modifier = modifier)
}
