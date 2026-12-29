package app.pipo.nativeapp.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.remember
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.graphicsLayer

private val PressIn = tween<Float>(durationMillis = 90)
private val PressRelease = spring<Float>(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium)

/** Apply to the visual content of a control that owns [interactionSource]. */
@Composable
internal fun Modifier.pipoPressMotion(interactionSource: InteractionSource): Modifier {
    val isPressed by interactionSource.collectIsPressedAsState()
    val motionScale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val motionEnabled = (motionScale?.scaleFactor ?: 1f) > 0f
    val scale by animateFloatAsState(
        targetValue = if (isPressed && motionEnabled) 0.96f else 1f,
        animationSpec = if (isPressed) PressIn else PressRelease,
        label = "pipoPressScale",
    )
    return graphicsLayer {
        val currentScale = if ((motionScale?.scaleFactor ?: 1f) > 0f) scale else 1f
        scaleX = currentScale
        scaleY = currentScale
    }
}

/** 保留 Material 的可点击区域和无障碍语义，只缩放图标。 */
@Composable
internal fun PipoIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val press = remember { MutableInteractionSource() }
    IconButton(onClick = onClick, modifier = modifier, interactionSource = press) {
        Box(Modifier.pipoPressMotion(press)) { content() }
    }
}
