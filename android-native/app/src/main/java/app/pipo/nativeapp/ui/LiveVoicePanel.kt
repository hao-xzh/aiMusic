package app.pipo.nativeapp.ui

import android.animation.ValueAnimator
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pipo.nativeapp.data.voice.LiveVoicePhase
import app.pipo.nativeapp.data.voice.LiveVoiceAudioRoute
import app.pipo.nativeapp.data.voice.LiveVoiceState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

private val CallInk = Color(0xFFF8F3E9)
private val CallBackground = Color(0xFF0B1018)
private val CallHangup = Color(0xFFCE695D)

/** The full call and its minimized orb share subtitles and controls, never a transcript feed. */
@Composable
internal fun LiveVoicePanel(
    call: AssistantLiveVoice,
    palette: PetPalette,
    onMinimize: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by rememberCallStatus(call)
    val presentation by call.bridge.presentation.collectAsState()
    val context = LocalContext.current
    LaunchedEffect(state.routeMessage) {
        if (state.routeMessage.isNotBlank()) Toast.makeText(context, state.routeMessage, Toast.LENGTH_LONG).show()
    }
    var seconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(state.phase, state.startedAtMs) {
        seconds = 0
        if (state.phase == LiveVoicePhase.Connected) {
            while (isActive) {
                seconds = ((SystemClock.elapsedRealtime() - state.startedAtMs) / 1000).toInt().coerceAtLeast(0)
                delay(1000)
            }
        }
    }
    Box(modifier.background(CallBackground), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.safeDrawingPadding().widthIn(max = 840.dp).fillMaxSize()) {
            Box(Modifier.fillMaxWidth().heightIn(min = 66.dp).padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center) {
                IconButton(onClick = onMinimize, modifier = Modifier.align(Alignment.CenterStart).size(48.dp)) {
                    Icon(Icons.Rounded.KeyboardArrowDown, "收起通话", tint = CallInk, modifier = Modifier.size(30.dp))
                }
                Column(Modifier.padding(horizontal = 52.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text("语音通话", color = CallInk, fontSize = 19.sp, fontWeight = FontWeight.Medium)
                    Text(when (state.phase) {
                        LiveVoicePhase.Connected -> "通话中 · %02d:%02d".format(seconds / 60, seconds % 60)
                        LiveVoicePhase.Closing -> "正在结束通话"
                        else -> "正在连接"
                    }, color = CallInk.copy(alpha = 0.58f), fontSize = 12.sp)
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val wide = maxWidth > maxHeight * 1.35f
                val orbSize = minOf(if (wide) maxHeight * 0.9f else maxHeight * 0.56f,
                    maxWidth * (if (wide) 0.40f else 0.78f), 280.dp).coerceAtLeast(48.dp)
                if (wide) {
                    Row(Modifier.fillMaxSize().padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(0.44f), contentAlignment = Alignment.Center) {
                            CallLiquidOrb(call, palette.accent, Modifier.size(orbSize))
                        }
                        CallCaption(presentation.captionId, presentation.caption,
                            visible = call.captionsEnabled,
                            waiting = presentation.waiting || presentation.caption.isBlank(),
                            modifier = Modifier.weight(0.56f).fillMaxHeight().padding(vertical = 12.dp))
                    }
                } else {
                    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                        CallLiquidOrb(call, palette.accent, Modifier.padding(top = 6.dp).size(orbSize))
                        CallCaption(presentation.captionId, presentation.caption,
                            visible = call.captionsEnabled,
                            waiting = presentation.waiting || presentation.caption.isBlank(),
                            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 28.dp, vertical = 12.dp))
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                CallControl(Icons.Rounded.VolumeUp, when {
                    state.routeSwitching -> "切换中"
                    state.audioRoute == LiveVoiceAudioRoute.Speaker -> "免提已开"
                    state.audioRoute == LiveVoiceAudioRoute.Unknown -> "免提"
                    else -> "免提已关"
                }, 56.dp,
                    if (state.audioRoute == LiveVoiceAudioRoute.Speaker) CallInk
                    else Color.White.copy(alpha = 0.10f),
                    active = state.audioRoute == LiveVoiceAudioRoute.Speaker,
                    enabled = state.phase == LiveVoicePhase.Connected,
                    description = if (state.routeSwitching) "正在切换通话设备，点按可重试免提"
                        else if (state.audioRoute == LiveVoiceAudioRoute.Speaker) "关闭免提" else "开启免提") {
                    call.session.setSpeakerphone(state.audioRoute != LiveVoiceAudioRoute.Speaker)
                }
                CallControl(Icons.Rounded.CallEnd, "挂断", 72.dp, CallHangup) { call.end() }
                CallControl(Icons.Rounded.ClosedCaption, "字幕", 56.dp,
                    if (call.captionsEnabled) palette.accent.copy(alpha = 0.25f) else Color.White.copy(alpha = 0.08f),
                    description = if (call.captionsEnabled) "关闭字幕" else "开启字幕") {
                    call.captionsEnabled = !call.captionsEnabled
                }
            }
        }
    }
}

@Composable
private fun rememberCallStatus(call: AssistantLiveVoice): State<LiveVoiceState> = remember(call) {
    call.session.state.map {
        it.copy(level = 0f, outputLevel = 0f, inputWaveform = emptyList(), outputWaveform = emptyList(), lastInputVoiceAtMs = 0L)
    }.distinctUntilChanged()
}.collectAsState(initial = call.session.state.value.copy(
    level = 0f, outputLevel = 0f, inputWaveform = emptyList(), outputWaveform = emptyList(), lastInputVoiceAtMs = 0L))

@Composable
private fun CallLiquidOrb(call: AssistantLiveVoice, pigment: Color, modifier: Modifier) {
    val state by call.session.state.collectAsState()
    val inputLevel = if (state.muted) 0f else state.level
    val waveform = if (inputLevel > state.outputLevel) state.inputWaveform else state.outputWaveform
    LiquidVoiceOrb(pigment, maxOf(inputLevel, state.outputLevel), waveform, modifier)
}

@Composable
private fun CallControl(
    icon: ImageVector, label: String, size: Dp, background: Color,
    enabled: Boolean = true, active: Boolean = false, description: String = label, onClick: () -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        IconButton(onClick = onClick, enabled = enabled,
            modifier = Modifier.size(size).clip(CircleShape).background(background)) {
            Icon(icon, description, tint = (if (active) CallBackground else CallInk)
                .copy(alpha = if (enabled) 1f else 0.35f),
                modifier = Modifier.size(if (size > 60.dp) 30.dp else 25.dp))
        }
        Text(label, color = CallInk.copy(alpha = if (!enabled) 0.35f else if (active) 1f else 0.82f),
            fontSize = 12.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
    }
}

@Composable
private fun CallCaption(id: String, text: String, visible: Boolean, waiting: Boolean, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        if (waiting) {
            WaitingVoiceDots(Modifier.padding(top = 26.dp))
        } else if (visible && text.isNotBlank()) {
            key(id) {
                val scroll = rememberScrollState()
                LaunchedEffect(text, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
                Text(text, color = CallInk, fontSize = 22.sp, lineHeight = 34.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().verticalScroll(scroll).padding(vertical = 6.dp))
            }
        }
    }
}

@Composable
private fun WaitingVoiceDots(modifier: Modifier = Modifier) {
    val phase = remember { mutableFloatStateOf(0f) }
    val animate = remember { ValueAnimator.areAnimatorsEnabled() }
    LaunchedEffect(animate) {
        if (!animate) return@LaunchedEffect
        val start = withFrameNanos { it }
        while (isActive) withFrameNanos { phase.floatValue = ((it - start) / 1_000_000_000.0 % 1.2).toFloat() }
    }
    Canvas(modifier.size(48.dp, 22.dp).semantics { contentDescription = "等待回复" }) {
        repeat(3) { index ->
            val wave = if (animate) (0.5f + 0.5f * sin(phase.floatValue / 1.2f * 2f * PI.toFloat() - index * 0.8f)) else 0.7f
            drawCircle(CallInk.copy(alpha = 0.35f + wave * 0.60f), radius = 3.2.dp.toPx(),
                center = Offset(size.width / 2f + (index - 1) * 14.dp.toPx(), size.height / 2f - wave * 2.dp.toPx()))
        }
    }
}

/** A bounded app overlay. Only the orb and bubble take input; the rest of the page stays usable. */
@Composable
internal fun FloatingLiveVoiceOrb(
    call: AssistantLiveVoice,
    palette: PetPalette,
    dockRight: Boolean,
    heightFraction: Float,
    onDock: (Boolean, Float) -> Unit,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val presentation by call.bridge.presentation.collectAsState()
    val state by rememberCallStatus(call)
    BoxWithConstraints(modifier.safeDrawingPadding().imePadding().padding(horizontal = 8.dp).padding(bottom = 80.dp)) {
        val density = LocalDensity.current
        val orbPx = with(density) { 76.dp.roundToPx() }.coerceAtMost(constraints.maxWidth).coerceAtMost(constraints.maxHeight)
        val maxX = (constraints.maxWidth - orbPx).coerceAtLeast(0).toFloat()
        val maxY = (constraints.maxHeight - orbPx).coerceAtLeast(0).toFloat()
        var dragged by remember { mutableStateOf<Offset?>(null) }
        fun bounded(value: Offset) = Offset(value.x.coerceIn(0f, maxX), value.y.coerceIn(0f, maxY))
        val position by animateOffsetAsState(
            targetValue = dragged?.let(::bounded) ?: Offset(if (dockRight) maxX else 0f, maxY * heightFraction.coerceIn(0f, 1f)),
            animationSpec = if (dragged != null) snap() else spring(dampingRatio = 0.85f, stiffness = 520f),
            label = "liveVoiceDock")
        val currentPosition by rememberUpdatedState(position)
        val currentDock by rememberUpdatedState(onDock)
        val towardLeft = position.x + orbPx / 2f >= constraints.maxWidth / 2f
        val hasBubble = presentation.waiting || call.loading || state.phase == LiveVoicePhase.Connecting ||
            (call.captionsEnabled && presentation.caption.isNotBlank())
        val gap = with(density) { 6.dp.roundToPx() }
        val bubbleMax = with(density) { 280.dp.roundToPx() }
        val sideMinimum = with(density) { 150.dp.roundToPx() }
        val bubbleHeight = with(density) { 180.dp.roundToPx() }
        Layout(modifier = Modifier.fillMaxSize(), content = {
            Box(Modifier.size(with(density) { orbPx.toDp() })
                .pointerInput(maxX, maxY) {
                    fun dock() {
                        val at = bounded(dragged ?: currentPosition)
                        currentDock(at.x >= maxX / 2f, if (maxY > 0f) at.y / maxY else 0f)
                        dragged = null
                    }
                    detectDragGestures(
                        onDragStart = { dragged = bounded(currentPosition) },
                        onDragEnd = { dock() }, onDragCancel = { dock() },
                        onDrag = { change, amount -> change.consume(); dragged = bounded((dragged ?: currentPosition) + amount) },
                    )
                }
                .clip(CircleShape).clickable(onClickLabel = "返回语音通话", onClick = onOpen)
                .semantics {
                    contentDescription = if (state.muted) "语音通话，麦克风已静音" else "语音通话"
                    customActions = listOf(
                        CustomAccessibilityAction("移到左侧") { onDock(false, heightFraction); true },
                        CustomAccessibilityAction("移到右侧") { onDock(true, heightFraction); true },
                        CustomAccessibilityAction("挂断通话") { call.end(); true },
                    )
                }, contentAlignment = Alignment.Center) {
                CallLiquidOrb(call, palette.accent, Modifier.fillMaxSize())
                if (state.muted) Icon(Icons.Rounded.MicOff, null, tint = CallInk,
                    modifier = Modifier.align(Alignment.BottomCenter).size(20.dp).background(CallBackground, CircleShape).padding(3.dp))
            }
            if (hasBubble) {
                VoiceReplyBubble(presentation.captionId, presentation.caption,
                    waiting = presentation.waiting || call.loading || state.phase == LiveVoicePhase.Connecting,
                    towardLeft = towardLeft, onOpen = onOpen)
            }
        }) { measurables, bounds ->
            val orb = measurables[0].measure(Constraints.fixed(orbPx, orbPx))
            val x = position.x.roundToInt().coerceIn(0, maxX.roundToInt())
            val y = position.y.roundToInt().coerceIn(0, maxY.roundToInt())
            val sideSpace = if (towardLeft) x - gap else bounds.maxWidth - x - orbPx - gap
            val beside = sideSpace >= sideMinimum
            val availableWidth = if (beside) sideSpace else bounds.maxWidth
            val bubble = measurables.getOrNull(1)?.measure(Constraints(
                maxWidth = minOf(bubbleMax, availableWidth).coerceAtLeast(0),
                maxHeight = minOf(bubbleHeight, if (beside) bounds.maxHeight else maxOf(y, bounds.maxHeight - y - orbPx) - gap).coerceAtLeast(0),
            ))
            layout(bounds.maxWidth, bounds.maxHeight) {
                orb.place(x, y)
                if (bubble != null) {
                    val bx = (if (beside) {
                        if (towardLeft) x - gap - bubble.width else x + orbPx + gap
                    } else if (towardLeft) x + orbPx - bubble.width else x)
                        .coerceIn(0, (bounds.maxWidth - bubble.width).coerceAtLeast(0))
                    val by = (if (beside) y + (orbPx - bubble.height) / 2
                        else if (y >= bounds.maxHeight - y - orbPx) y - gap - bubble.height
                        else y + orbPx + gap)
                        .coerceIn(0, (bounds.maxHeight - bubble.height).coerceAtLeast(0))
                    bubble.place(bx, by)
                }
            }
        }
    }
}

@Composable
private fun VoiceReplyBubble(id: String, text: String, waiting: Boolean, towardLeft: Boolean, onOpen: () -> Unit) {
    // The tail points inward at the orb; placement is measured against the actual safe viewport.
    val background = Color(0xFF202A38)
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (!towardLeft) BubbleTail(background, pointsRight = false)
        Box(Modifier.weight(1f, fill = false).clip(RoundedCornerShape(18.dp)).background(background)
            .clickable(onClick = onOpen).padding(horizontal = 16.dp, vertical = 12.dp)) {
            if (waiting) WaitingVoiceDots()
            else key(id) {
                val scroll = rememberScrollState()
                LaunchedEffect(text, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
                Text(text, color = CallInk, fontSize = 15.sp, lineHeight = 23.sp,
                    modifier = Modifier.verticalScroll(scroll))
            }
        }
        if (towardLeft) BubbleTail(background, pointsRight = true)
    }
}

@Composable
private fun BubbleTail(color: Color, pointsRight: Boolean) {
    Canvas(Modifier.size(6.dp, 12.dp)) {
        val path = Path().apply {
            if (pointsRight) { moveTo(0f, 0f); lineTo(size.width, size.height / 2f); lineTo(0f, size.height) }
            else { moveTo(size.width, 0f); lineTo(0f, size.height / 2f); lineTo(size.width, size.height) }
            close()
        }
        drawPath(path, color)
    }
}
