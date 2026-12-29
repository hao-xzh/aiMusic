package app.pipo.nativeapp.ui

import android.animation.ValueAnimator
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.R
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay

/** 白底黑胶标志：圆盘转动，负形唱针固定；暂停或页面不可见时停止帧更新。 */
@Composable
internal fun PipoVinylLogo(
    modifier: Modifier = Modifier.size(48.dp),
    isPlaying: Boolean = false,
    animateOnAppear: Boolean = false,
) {
    val angle = remember { mutableFloatStateOf(0f) }
    val introActive = remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val visible = LocalCoverTransitionVisible.current && LocalPlayerMotionEnabled.current
    // 系统启动窗口可能在首帧前结束；在可见的品牌标识上接续短转动，不阻塞首页。
    LaunchedEffect(animateOnAppear, visible, lifecycleOwner) {
        if (!animateOnAppear || !visible) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val enabled = ValueAnimator.areAnimatorsEnabled()
            DiagnosticsLogStore.record(
                area = "ui",
                event = "vinyl_motion_gate",
                fields = mapOf("animationsEnabled" to enabled, "isPlaying" to isPlaying),
            )
            if (!enabled) return@repeatOnLifecycle
            try {
                introActive.value = true
                withFrameNanos { }
                delay(1_800)
            } finally {
                introActive.value = false
            }
        }
    }
    LaunchedEffect(isPlaying, introActive.value, visible, lifecycleOwner) {
        if ((!isPlaying && !introActive.value) || !visible) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (!ValueAnimator.areAnimatorsEnabled()) return@repeatOnLifecycle
            var previous = withFrameNanos { it }
            while (isActive) {
                val now = withFrameNanos { it }
                if (!ValueAnimator.areAnimatorsEnabled()) break
                val elapsed = (now - previous).coerceIn(0L, 100_000_000L)
                angle.floatValue = (angle.floatValue + elapsed / 5_000_000_000f * 360f) % 360f
                previous = now
            }
        }
    }
    BoxWithConstraints(modifier = modifier, contentAlignment = Alignment.Center) {
        val side = minOf(maxWidth, maxHeight)
        Box(
            modifier = Modifier
                .size(side)
                .clip(RoundedCornerShape(22))
                .background(Color(0xFFFAF9F7)),
        ) {
            Image(
                painter = painterResource(R.drawable.pipo_vinyl_disc),
                contentDescription = null,
                modifier = Modifier.fillMaxSize().graphicsLayer { rotationZ = angle.floatValue },
            )
            Image(
                painter = painterResource(R.drawable.pipo_vinyl_needle),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
