package app.pipo.nativeapp.ui

import android.graphics.Matrix
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.abs
import kotlin.math.sin

/** One clock for the wall and chrome. Only drawing and layer properties read the time. */
internal class HomeWallEntry(val launch: Boolean) {
    val duration = if (launch) 680 else 320
    var elapsed by mutableFloatStateOf(0f)
    var started = false
    var loadingTime by mutableFloatStateOf(0f)

    fun phase(start: Int, end: Int, time: Float = elapsed): Float {
        val t = ((time - start) / (end - start)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    fun chrome(start: Int) = if (launch) phase(start, start + 150, loadingTime + elapsed) else 1f

    val remaining get() = 1f - if (launch) phase(120, 520) else PageEase.transform(elapsed / duration)
    val scrollWeight get() = if (launch) phase(470, 680) else phase(160, 320)

    fun transform(matrix: Matrix, width: Float, height: Float, pitch: Float) {
        val amount = remaining
        val scale = 1f + (if (launch) .35f else .10f) * amount
        matrix.setScale(scale, scale, width / 2f, height / 2f)
        if (launch) matrix.postRotate(-7f * amount, width / 2f, height / 2f)
        else matrix.postTranslate(-pitch * .13f * amount, pitch * .09f * amount)
    }

    fun lift(row: Int, middle: Int, height: Float): Float {
        val start = 260 + abs(row - middle).coerceAtMost(6) * 26
        val t = ((elapsed - start) / 164f).coerceIn(0f, 1f)
        if (t <= 0f || t >= 1f) return 0f
        val wave = sin(t * Math.PI).toFloat()
        return height * wave * wave
    }
}

@Composable
internal fun RunHomeWallEntry(wall: HomeWall, visible: Boolean) {
    val state = wall.state
    val entry = state.entry ?: return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val enabled = (rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) > 0f
    val ready = wall.tracks.isNotEmpty()
    val interrupted = state.flight != null || wall.playerMotion.returning
    DisposableEffect(state, entry, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE && entry.started) state.finishEntry(entry)
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (entry.started) state.finishEntry(entry)
        }
    }
    LaunchedEffect(entry, enabled, visible, ready, interrupted) {
        if (!enabled || interrupted || (!visible && entry.started)) {
            state.finishEntry(entry)
            return@LaunchedEffect
        }
        if (!visible) return@LaunchedEffect
        entry.started = true
        if (!ready) {
            // Never keep controls hidden while the network is slow. Continue their
            // clock from this point when the first non-empty batch starts the camera.
            if (!entry.launch || entry.elapsed > 0f) state.finishEntry(entry)
            else animate(0f, entry.duration.toFloat(), animationSpec = tween(entry.duration, easing = LinearEasing)) { time, _ ->
                entry.loadingTime = time
            }
            return@LaunchedEffect
        }
        animate(0f, entry.duration.toFloat(), animationSpec = tween(entry.duration, easing = LinearEasing)) { time, _ ->
            entry.elapsed = time
        }
        state.finishEntry(entry)
    }
}

internal fun Modifier.homeIntro(entry: HomeWallEntry?, start: Int, rise: Int = 0): Modifier {
    if (entry == null || !entry.launch) return this
    return graphicsLayer {
        val amount = entry.chrome(start)
        alpha = amount
        translationY = rise.dp.toPx() * (1f - amount)
    }
}
