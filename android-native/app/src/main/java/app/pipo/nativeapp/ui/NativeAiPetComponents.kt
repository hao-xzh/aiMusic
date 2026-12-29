package app.pipo.nativeapp.ui

import android.widget.Toast
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Subject
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.IconButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.dj.station.DjStationStatus
import app.pipo.nativeapp.data.studio.StudioMixtapeRecord
import app.pipo.nativeapp.playback.SeamlessRuntimeFlags
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext

internal data class PetPalette(
    val accent: Color,
    val accentTop: Color,
    val face: Color,
    val faceInk: Color,
    val halo: Color,
    val rope: Color,
    val panel: Color,
    val panelText: Color,
    val actionText: Color,
)

@Composable
internal fun rememberPetPalette(edges: EdgeColors): PetPalette {
    val raw = remember(edges) { buildPetPalette(edges) }
    val accent by animateColorAsState(raw.accent, tween(520), label = "petAccent")
    val accentTop by animateColorAsState(raw.accentTop, tween(520), label = "petAccentTop")
    val face by animateColorAsState(raw.face, tween(520), label = "petFace")
    val halo by animateColorAsState(raw.halo, tween(520), label = "petHalo")
    val rope by animateColorAsState(raw.rope, tween(520), label = "petRope")
    val panel by animateColorAsState(raw.panel, tween(520), label = "petPanel")
    val panelText = pickFg(toneForColor(panel))
    val actionText = pickFg(toneForColor(accent))
    return PetPalette(
        accent = accent,
        accentTop = accentTop,
        face = face,
        faceInk = if (relativeLuma(face) > 0.52f) Color(0xFF1B1815) else Color(0xFFF5F7FF),
        halo = halo,
        rope = rope,
        panel = panel,
        panelText = panelText,
        actionText = actionText,
    )
}

private fun buildPetPalette(edges: EdgeColors): PetPalette {
    val panel = appleMusicPureSurfaceColor(edges).copy(alpha = 0.92f)
    val accent = rgbToColor(edges.accent ?: edges.ambient, fallback = Color(0xFFC8C3BA))
    val top = rgbToColor(edges.ambient, fallback = accent)
    val faceBase = mixColors(top, Color.White, 0.76f)
    val liftedAccent = when {
        relativeLuma(accent) < 0.28f -> mixColors(accent, Color.White, 0.58f)
        relativeLuma(accent) > 0.78f -> mixColors(accent, Color.Black, 0.24f)
        else -> accent
    }
    val face = mixColors(faceBase, liftedAccent, 0.76f)
    val panelText = pickFg(toneForColor(panel))
    return PetPalette(
        accent = accent,
        accentTop = top,
        face = face,
        faceInk = if (relativeLuma(face) > 0.52f) Color(0xFF1B1815) else Color(0xFFF5F7FF),
        halo = mixColors(accent, face, 0.34f),
        rope = mixColors(top, Color.White, 0.45f),
        panel = panel,
        panelText = panelText,
        actionText = pickFg(toneForColor(accent)),
    )
}

private fun mixColors(a: Color, b: Color, amount: Float): Color {
    val t = amount.coerceIn(0f, 1f)
    val inv = 1f - t
    return Color(
        red = a.red * inv + b.red * t,
        green = a.green * inv + b.green * t,
        blue = a.blue * inv + b.blue * t,
        alpha = a.alpha * inv + b.alpha * t,
    )
}

private fun relativeLuma(color: Color): Float {
    return (0.299f * color.red + 0.587f * color.green + 0.114f * color.blue).coerceIn(0f, 1f)
}

@Composable
internal fun HintBubble(text: String, palette: PetPalette) {
    if (text.isBlank()) return
    Box(
        modifier = Modifier
            .padding(bottom = 8.dp, end = 4.dp)
            .widthIn(max = 240.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(palette.panel)
            .drawBehind {
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(palette.accent.copy(alpha = 0.24f), Color.Transparent),
                        startY = 0f,
                        endY = 18f,
                    ),
                )
            }
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(
            text = text,
            color = palette.panelText,
            style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium, lineHeight = 18.sp),
        )
    }
}

@Composable
internal fun CoverAiCaption(text: String, palette: PetPalette, isPlaying: Boolean) {
    if (text.isBlank()) return
    Row(
        modifier = Modifier
            .widthIn(max = 360.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(palette.panel.copy(alpha = 0.78f))
            .padding(start = 8.dp, end = 14.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        PipoVinylLogo(
            isPlaying = isPlaying,
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape),
        )
        Text(
            text = text,
            color = palette.panelText,
            modifier = Modifier.weight(1f),
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.Medium,
            ),
        )
    }
}

@Composable
internal fun ReplyBubble(text: String?, palette: PetPalette) {
    if (text != null && text.isBlank()) return
    Box(
        modifier = Modifier
            .widthIn(max = 320.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(palette.panel)
            .drawBehind {
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(palette.accent.copy(alpha = 0.24f), Color.Transparent),
                        startY = 0f,
                        endY = 24f,
                    ),
                )
            }
            .padding(horizontal = 14.dp, vertical = 11.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (text == null) {
            ThinkingDots(tint = palette.accent)
        } else {
            Text(
                text = text,
                color = palette.panelText,
                style = TextStyle(
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    letterSpacing = 0.15.sp,
                ),
            )
        }
    }
}

@Composable
private fun ThinkingDots(tint: Color) {
    val transition = rememberInfiniteTransition(label = "thinkingDots")

    @Composable
    fun dotPhase(delayMs: Int): Float {
        val v by transition.animateFloat(
            initialValue = 0.3f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(540, delayMillis = delayMs, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "dot$delayMs",
        )
        return v
    }

    val a = dotPhase(0)
    val b = dotPhase(180)
    val c = dotPhase(360)

    Row(
        modifier = Modifier.padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        listOf(a, b, c).forEach { phase ->
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .graphicsLayer {
                        alpha = phase
                        val s = 0.75f + phase * 0.25f
                        scaleX = s
                        scaleY = s
                    }
                    .clip(CircleShape)
                    .background(tint.copy(alpha = 0.85f)),
            )
        }
    }
}

@Composable
internal fun PetCommandBar(
    palette: PetPalette,
    input: String,
    pending: Boolean,
    hintText: String,
    onInputChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit = {},
    actionsEnabled: Boolean = true,
    requestKeyboard: Boolean = true,
    voiceBusy: Boolean = false,
    voiceEnabled: Boolean = true,
    voiceStatus: String? = null,
    onVoice: () -> Unit = {},
    onLiveVoice: (() -> Unit)? = null,
    onTextMode: () -> Unit = {},
    voiceActionLabel: String = "语音输入",
) {
    val canSend = actionsEnabled && input.isNotBlank() && !voiceBusy
    val showStop = pending && input.isBlank()
    val actionEnabled = actionsEnabled && (showStop || canSend)
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val composerShape = RoundedCornerShape(26.dp)
    val composerSurface = Color(0xFF171A21)
    val composerText = Color(0xFFF2F3F6)
    val inputStyle = TextStyle(color = composerText, fontSize = 15.sp, lineHeight = 20.sp)
    var voiceOptionsOpen by remember(voiceEnabled, voiceBusy, onLiveVoice != null) { mutableStateOf(false) }

    LaunchedEffect(requestKeyboard) {
        if (requestKeyboard) {
            focusRequester.requestFocus()
            keyboard?.show()
        }
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp)) {
        voiceStatus?.let {
            Text(it, color = composerText.copy(alpha = 0.62f), fontSize = 12.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .clip(composerShape)
                .background(composerSurface)
                .border(1.dp, palette.accent.copy(alpha = 0.42f), composerShape)
                .padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box {
                IconButton(
                    onClick = { if (voiceBusy || onLiveVoice == null) onVoice() else voiceOptionsOpen = true },
                    enabled = voiceEnabled,
                    modifier = Modifier.size(44.dp),
                ) {
                    Icon(if (voiceBusy) Icons.Rounded.Stop else Icons.Rounded.Mic,
                        contentDescription = if (voiceBusy) "结束语音输入" else voiceActionLabel,
                        tint = if (voiceBusy) palette.accent else composerText.copy(alpha = if (voiceEnabled) 0.76f else 0.25f),
                        modifier = Modifier.size(21.dp))
                }
                if (onLiveVoice != null && voiceEnabled && !voiceBusy) {
                    DropdownMenu(expanded = voiceOptionsOpen, onDismissRequest = { voiceOptionsOpen = false }) {
                        DropdownMenuItem(text = { Text("语音转文字") }, onClick = {
                            voiceOptionsOpen = false
                            onVoice()
                        })
                        DropdownMenuItem(text = { Text("实时通话") }, onClick = {
                            voiceOptionsOpen = false
                            onLiveVoice()
                        })
                    }
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                BasicTextField(
                    value = input,
                    onValueChange = onInputChange,
                    singleLine = true,
                    textStyle = inputStyle,
                    cursorBrush = SolidColor(palette.accent.copy(alpha = 0.85f)),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = { if (canSend) onSend() },
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { if (it.isFocused) onTextMode() }
                        .focusRequester(focusRequester),
                    decorationBox = { innerTextField ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (input.isEmpty()) {
                                Text(
                                    text = hintText,
                                    color = composerText.copy(alpha = 0.54f),
                                    style = inputStyle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            innerTextField()
                        }
                    },
                )
            }

            IconButton(
                onClick = { if (showStop) onStop() else if (canSend) onSend() },
                enabled = actionEnabled,
                modifier = Modifier.size(44.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(if (actionEnabled) palette.accent else Color(0x0FFFFFFF)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (showStop) Icons.Rounded.Stop else Icons.Rounded.ArrowUpward,
                        contentDescription = if (showStop) "停止当前任务" else "发送",
                        tint = if (actionEnabled) palette.actionText else composerText.copy(alpha = 0.38f),
                        modifier = Modifier.size(if (showStop) 21.dp else 18.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun PetOrb(
    haloPulse: Float,
    sway: Float,
    pulseScale: Float,
    attached: Boolean,
    palette: PetPalette,
    pending: Boolean = false,
    onClick: () -> Unit,
) {
    val haloScale = 1f + haloPulse * 0.3f
    val haloAlpha = 0.4f + (1f - haloPulse) * 0.6f
    val orbSize = 36.dp
    val ropeHeight = 14.dp

    Column(
        modifier = Modifier.graphicsLayer {
            rotationZ = sway
            transformOrigin = TransformOrigin(0.5f, 0f)
        },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Canvas(
            modifier = Modifier
                .width(6.dp)
                .height(ropeHeight)
                .graphicsLayer { alpha = if (attached) 0.55f else 0f },
        ) {
            val cx = size.width / 2f
            val strokePx = 1.6.dp.toPx()
            drawLine(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        palette.rope.copy(alpha = 0f),
                        palette.rope.copy(alpha = 0.82f),
                        palette.rope.copy(alpha = 0.82f),
                        palette.rope.copy(alpha = 0f),
                    ),
                    startY = 0f,
                    endY = size.height,
                ),
                start = Offset(cx, 0f),
                end = Offset(cx, size.height),
                strokeWidth = strokePx,
                cap = StrokeCap.Round,
            )
        }

        Box(
            modifier = Modifier
                .size(orbSize)
                .graphicsLayer {
                    scaleX = pulseScale
                    scaleY = pulseScale
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(orbSize + 22.dp)
                    .graphicsLayer {
                        scaleX = haloScale
                        scaleY = haloScale
                        alpha = haloAlpha * 0.45f
                    }
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                palette.halo.copy(alpha = 0.72f),
                                Color.Transparent,
                            ),
                        ),
                    ),
            )
            Box(
                modifier = Modifier
                    .size(orbSize)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                mixColors(palette.face, Color.White, 0.18f),
                                mixColors(palette.face, palette.accent, 0.26f),
                                palette.accent,
                            ),
                        ),
                    )
                    .clickable(onClick = onClick),
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val w = size.width
                    val h = size.height
                    val s = size.minDimension

                    val eyeW = s * 0.09f
                    val eyeH = if (pending) s * 0.04f else s * 0.16f
                    val eyeY = h * 0.36f
                    val leftEyeCx = w * 0.34f
                    val rightEyeCx = w * 0.66f
                    drawOval(
                        color = palette.faceInk,
                        topLeft = Offset(leftEyeCx - eyeW / 2, eyeY - eyeH / 2),
                        size = Size(eyeW, eyeH),
                    )
                    drawOval(
                        color = palette.faceInk,
                        topLeft = Offset(rightEyeCx - eyeW / 2, eyeY - eyeH / 2),
                        size = Size(eyeW, eyeH),
                    )

                    val mouthY = h * 0.62f
                    val xL = w * 0.20f
                    val xR = w * 0.80f
                    val smilePath = Path().apply {
                        moveTo(xL, mouthY + s * 0.02f)
                        cubicTo(
                            w * 0.30f, mouthY + s * 0.13f,
                            w * 0.42f, mouthY + s * 0.16f,
                            w * 0.54f, mouthY + s * 0.07f,
                        )
                        cubicTo(
                            w * 0.62f, mouthY - s * 0.01f,
                            w * 0.72f, mouthY - s * 0.04f,
                            xR, mouthY + s * 0.01f,
                        )
                    }
                    drawPath(
                        path = smilePath,
                        color = palette.faceInk,
                        style = Stroke(
                            width = s * 0.075f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun ChatHistoryPanel(
    messages: List<PetMessage>,
    showThinking: Boolean,
    palette: PetPalette,
    onPlayMixtape: (String) -> Unit,
    studioPreviewEnabled: Boolean,
    studioPreviewEpoch: Long,
    onPlayStudioMixtape: (List<NativeTrack>) -> Unit,
    modifier: Modifier = Modifier,
    chatOpenEpoch: Long = 0,
) {
    val listState = rememberLazyListState()
    val context = LocalContext.current
    var studioPreviewId by remember { mutableStateOf<String?>(null) }
    var studioPreviewPlayer by remember { mutableStateOf<ExoPlayer?>(null) }
    var studioPreviewFile by remember { mutableStateOf<java.io.File?>(null) }
    val liveVoiceActive by app.pipo.nativeapp.data.voice.LiveAudioFocus.active.collectAsState()

    fun stopStudioPreview() {
        val player = studioPreviewPlayer
        studioPreviewPlayer = null
        studioPreviewId = null
        try { player?.release() } finally {
            studioPreviewFile?.let(app.pipo.nativeapp.data.agent.lifecycle.AgentAudioPins::unpin)
            studioPreviewFile = null
            if (player != null) app.pipo.nativeapp.playback.PipoMediaCache.requestGeneratedTrim(context)
        }
    }

    fun toggleStudioPreview(record: StudioMixtapeRecord) {
        if (!studioPreviewEnabled) return
        val wasPlaying = studioPreviewId == record.id
        stopStudioPreview()
        if (wasPlaying) return
        try {
            val uri = android.net.Uri.parse(record.track.streamUrl)
            val file = java.io.File(requireNotNull(uri.path)).also { require(uri.scheme == "file" && it.isFile) }
            app.pipo.nativeapp.data.agent.lifecycle.AgentAudioPins.pin(file)
            studioPreviewFile = file
            val player = ExoPlayer.Builder(context.applicationContext).build()
            studioPreviewPlayer = player
            studioPreviewId = record.id
            player.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), !liveVoiceActive)
            player.volume = if (liveVoiceActive) 0.20f else 1f
            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED && studioPreviewPlayer === player) stopStudioPreview()
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (studioPreviewPlayer !== player) return
                    stopStudioPreview()
                    Toast.makeText(context, "这段 Mixtape 暂时无法试听", Toast.LENGTH_SHORT).show()
                }
            })
            player.setMediaItem(MediaItem.fromUri(record.track.streamUrl))
            player.prepare()
            player.play()
        } catch (_: Exception) {
            stopStudioPreview()
            Toast.makeText(context, "这段 Mixtape 暂时无法试听", Toast.LENGTH_SHORT).show()
        }
    }

    DisposableEffect(Unit) { onDispose { stopStudioPreview() } }
    LaunchedEffect(studioPreviewEnabled, studioPreviewEpoch) { stopStudioPreview() }
    LaunchedEffect(liveVoiceActive) {
        studioPreviewPlayer?.let { player ->
            player.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), !liveVoiceActive)
            player.volume = if (liveVoiceActive) 0.20f else 1f
        }
    }

    // SnapshotStateList itself keeps the same identity across edits; effect keys must
    // capture immutable content, otherwise a receipt update cannot restart following.
    val transcript = messages.toList()
    val taskSnapshots by PipoGraph.agentTasks.store.tasks.collectAsState()
    val taskDurations = remember(taskSnapshots) {
        taskSnapshots.filter { !it.status.isPending && it.createdAt > 0 && it.updatedAt >= it.createdAt }
            .associate { it.id to (it.updatedAt - it.createdAt) }
    }
    val finalReplies = transcript.filter { it.isFinalReply && it.taskId != null }
        .groupBy { requireNotNull(it.taskId) }
        .mapValues { (_, replies) -> replies.first().let { it.createdAtMillis to it.text } }
    var expandedWorkLogReplies by remember { mutableStateOf(emptyMap<String, Pair<Long, String>>()) }
    val expandedWorkLogs = expandedWorkLogReplies.filter { (taskId, reply) -> finalReplies[taskId] == reply }.keys
    val rows = chatTranscriptRows(transcript, expandedWorkLogs, taskDurations)
    var followLatest by remember { mutableStateOf(true) }
    var draggingHistory by remember { mutableStateOf(false) }
    val lastContentIndex = if (showThinking) rows.size else rows.indexOfLast { it.visible }
    val bottomTolerancePx = with(LocalDensity.current) { 12.dp.roundToPx() }
    val isAtLatest by remember(listState, lastContentIndex, bottomTolerancePx) {
        derivedStateOf {
            val layout = listState.layoutInfo
            // Pausing follow (for example, browsing a tool group) does not mean the
            // conversation has moved away from its bottom. Ignore tiny layout gaps.
            if (lastContentIndex < 0 || layout.visibleItemsInfo.isEmpty() || !listState.canScrollForward) true
            else layout.visibleItemsInfo.lastOrNull { it.index == lastContentIndex }?.let { last ->
                last.offset + last.size + layout.afterContentPadding - layout.viewportEndOffset <= bottomTolerancePx
            } ?: false
        }
    }
    val latestUser = transcript.lastOrNull { it.fromUser }
    // User browsing wins over automatic following, including the frame before a drag
    // has moved the list. Programmatic movement must not be mistaken for that gesture.
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> { draggingHistory = true; followLatest = false }
                is DragInteraction.Stop, is DragInteraction.Cancel -> draggingHistory = false
                else -> Unit
            }
        }
    }
    LaunchedEffect(latestUser?.taskId, latestUser?.inputSequence, latestUser?.timelineOrder,
        latestUser?.createdAtMillis, chatOpenEpoch) {
        followLatest = true
    }
    LaunchedEffect(listState) {
        snapshotFlow { !draggingHistory && !listState.isScrollInProgress &&
            !listState.canScrollForward
        }.distinctUntilChanged().collect { atLatest ->
            if (atLatest) followLatest = true
        }
    }
    // Normal conversation order keeps a disclosure anchored above its contents.
    // Only this owner follows new output; explicit expansion keeps its reading spot.
    LaunchedEffect(listState, followLatest, rows.lastOrNull()?.key, showThinking,
        latestUser?.createdAtMillis, chatOpenEpoch) {
        if (!followLatest) return@LaunchedEffect
        snapshotFlow {
            if (!draggingHistory && !listState.isScrollInProgress && listState.canScrollForward) {
                val layout = listState.layoutInfo
                Triple(layout.totalItemsCount, layout.visibleItemsInfo.lastOrNull()?.index,
                    layout.visibleItemsInfo.lastOrNull()?.let {
                        it.offset + it.size + layout.afterContentPadding - layout.viewportEndOffset
                    })
            } else null
        }.distinctUntilChanged().collect { position ->
            val count = position?.first ?: return@collect
            if (count == 0) return@collect
            val lastIndex = count - 1
            if (listState.layoutInfo.visibleItemsInfo.none { it.index == lastIndex }) {
                listState.scrollToItem(lastIndex)
            }
            // A long final message can be taller than the viewport. Follow its
            // measured bottom, without starting another animation on every token.
            val layout = listState.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull { it.index == lastIndex }
            val overflow = last?.let { it.offset + it.size + layout.afterContentPadding - layout.viewportEndOffset } ?: 0
            if (overflow > 0) listState.scrollBy(overflow.toFloat())
        }
    }

    BoxWithConstraints(modifier.fillMaxWidth()) {
        val toolDetailsMaxHeight = (maxHeight * 0.42f).coerceIn(56.dp, 300.dp)
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        ) {
            items(count = rows.size, key = { index ->
                rows[index].key
            }) { index ->
                val row = rows[index]
                Box(Modifier.fillMaxWidth().animateItem(
                    fadeInSpec = tween(120), placementSpec = null, fadeOutSpec = null,
                )) {
                    AnimatedVisibility(
                        visible = row.visible,
                        enter = expandVertically(tween(200, easing = FastOutSlowInEasing), expandFrom = Alignment.Top) + fadeIn(tween(120)),
                        exit = shrinkVertically(tween(180, easing = FastOutSlowInEasing), shrinkTowards = Alignment.Top) + fadeOut(tween(100)),
                    ) {
                        Box(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            when (row) {
                                is ChatTranscriptRow.Operation -> ChatOperationGroup(row, toolDetailsMaxHeight) { followLatest = false }
                                is ChatTranscriptRow.WorkLog -> ChatWorkLogHeader(row) {
                                    followLatest = false
                                    expandedWorkLogReplies = if (row.expanded) expandedWorkLogReplies - row.taskId
                                    else expandedWorkLogReplies + (row.taskId to requireNotNull(finalReplies[row.taskId]))
                                }
                                is ChatTranscriptRow.Message -> ChatTranscriptItem(
                                    msg = row.message, palette = palette,
                                    onPlayMixtape = { stationId ->
                                        stopStudioPreview()
                                        onPlayMixtape(stationId)
                                    },
                                    studioPreviewId = studioPreviewId, onPreviewStudio = ::toggleStudioPreview,
                                    onPlayStudio = { track ->
                                        stopStudioPreview()
                                        onPlayStudioMixtape(track)
                                    },
                                )
                            }
                        }
                    }
                }
            }
            if (showThinking) {
                item(key = "thinking") {
                    Box(Modifier.padding(vertical = 4.dp)) { ThinkingDots(tint = palette.accent) }
                }
            }
        }
        if (!followLatest && !isAtLatest) {
            IconButton(
                onClick = { followLatest = true },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)
                    .size(48.dp).background(palette.panel, CircleShape),
            ) {
                Icon(Icons.Rounded.ArrowDownward, contentDescription = "回到最新消息",
                    tint = palette.panelText, modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun ChatWorkLogHeader(
    workLog: ChatTranscriptRow.WorkLog, onToggle: () -> Unit,
) {
    val arrowRotation by animateFloatAsState(if (workLog.expanded) 90f else 0f,
        tween(180, easing = FastOutSlowInEasing), label = "worklog-arrow")
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp)
            .semantics { stateDescription = if (workLog.expanded) "执行详情已展开" else "执行详情已收起" }
            .clickable(role = Role.Button,
                onClickLabel = if (workLog.expanded) "收起执行详情" else "展开执行详情",
                onClick = onToggle),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Rounded.Subject, contentDescription = null,
            tint = PipoColors.InkDim, modifier = Modifier.size(15.dp))
        Text(
            chatWorkDurationLabel(workLog.elapsedMillis),
            color = PipoColors.InkDim, fontSize = 13.sp,
        )
        Icon(Icons.Rounded.ChevronRight,
            contentDescription = null, tint = PipoColors.InkDim,
            modifier = Modifier.size(16.dp).graphicsLayer { rotationZ = arrowRotation })
    }
}

@Composable
private fun ChatOperationGroup(
    operation: ChatTranscriptRow.Operation, maxDetailsHeight: Dp, onBrowseDetails: () -> Unit,
) {
    if (operation.steps.size == 1 && chatToolDetail(operation.steps.single()).isBlank()) {
        val step = operation.steps.single()
        ChatToolCall(chatToolDisplayName(step.toolName.orEmpty(), step.text), step.toolState,
            chatToolDetail(step), emphasized = operation.active)
        return
    }
    var expanded by rememberSaveable(operation.key) { mutableStateOf(operation.active) }
    var wasActive by rememberSaveable(operation.key) { mutableStateOf(operation.active) }
    LaunchedEffect(operation.active) {
        if (wasActive != operation.active) {
            // The outer work-log transition already shrinks this row at delivery.
            // Avoid a second height animation inside it during that same transition.
            if (operation.visible) expanded = operation.active
            wasActive = operation.active
        }
    }
    val status = chatOperationStatus(operation)
    val arrowRotation by animateFloatAsState(if (expanded) 90f else 0f,
        tween(180, easing = FastOutSlowInEasing), label = "operation-arrow")
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp)
                .semantics { stateDescription = if (expanded) "已展开，$status" else "已收起，$status" }
                .clickable(
                    role = Role.Button,
                    onClickLabel = if (expanded) "收起执行步骤" else "展开执行步骤",
                ) { onBrowseDetails(); expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (operation.active) {
                CircularProgressIndicator(Modifier.size(12.dp), color = PipoColors.InkDim, strokeWidth = 1.5.dp)
            } else {
                Icon(Icons.Rounded.Subject, contentDescription = null,
                    tint = PipoColors.InkDim, modifier = Modifier.size(14.dp))
            }
            Text(
                chatOperationTitle(operation),
                modifier = Modifier.weight(1f, fill = false), color = PipoColors.InkDim,
                fontSize = 13.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Icon(
                Icons.Rounded.ChevronRight,
                contentDescription = null, tint = PipoColors.InkDim,
                modifier = Modifier.size(16.dp).graphicsLayer { rotationZ = arrowRotation },
            )
        }
        ChatToolViewport(
            expanded = expanded,
            active = operation.active,
            maxHeight = maxDetailsHeight,
            scrollbarColor = PipoColors.Ink.copy(alpha = 0.45f),
            onUserBrowse = onBrowseDetails,
        ) {
            val groups = chatToolDisplayGroups(operation.steps)
            groups.forEachIndexed { index, (step, count) ->
                ChatToolCall(
                    chatToolDisplayName(step.toolName.orEmpty(), step.text) + if (count > 1) "（${count} 条记录）" else "",
                    step.toolState, chatToolDetail(step),
                    emphasized = operation.active && index == groups.lastIndex,
                )
            }
        }
    }
}

@Composable
private fun ChatTranscriptItem(
    msg: PetMessage, palette: PetPalette, onPlayMixtape: (String) -> Unit,
    studioPreviewId: String?, onPreviewStudio: (StudioMixtapeRecord) -> Unit, onPlayStudio: (List<NativeTrack>) -> Unit,
) {
    when (val card = msg.card) {
        is PetResultCard.Play -> PlayResultCard(card)
        is PetResultCard.Mixtape -> ChatMixtapeResultCard(card, onPlayMixtape)
        is PetResultCard.StudioMixtape -> ChatStudioMixtapeResultCard(
            card, studioPreviewId == card.resultId, onPreviewStudio, onPlayStudio,
        )
        is PetResultCard.Action -> ActionChip(card, palette)
        null -> when {
            msg.toolName != null -> ChatToolCall(
                chatToolDisplayName(msg.toolName, msg.text), msg.toolState, chatToolDetail(msg),
            )
            msg.text.isBlank() -> Unit
            msg.fromUser -> ChatUserBubble(msg.text)
            else -> ChatTranscriptText(msg.text)
        }
    }
}

@Composable
private fun ChatStudioMixtapeResultCard(
    card: PetResultCard.StudioMixtape,
    previewing: Boolean,
    onPreview: (StudioMixtapeRecord) -> Unit,
    onPlay: (List<NativeTrack>) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    var loaded by remember(card.resultId) { mutableStateOf(false) }
    var expired by remember(card.resultId) { mutableStateOf(false) }
    val retentionVersion by app.pipo.nativeapp.data.agent.lifecycle.AgentStorageLifecycle.changes.collectAsState()
    val record by produceState<StudioMixtapeRecord?>(null, card.resultId, retentionVersion) {
        val result = withContext(Dispatchers.IO) {
            PipoGraph.studioMixtapes.hydrateResult(card.resultId) to
                app.pipo.nativeapp.data.agent.lifecycle.AgentStudioCleanup.deliveryExpired(context, card.resultId)
        }
        value = result.first
        expired = result.second
        loaded = true
        PipoGraph.studioMixtapes.metadataUpdates.collect { resultId ->
            if (resultId == card.resultId) value = withContext(Dispatchers.IO) { PipoGraph.studioMixtapes.result(resultId) }
        }
    }
    val ready = record?.takeIf { it.id == card.resultId }
    if (ready == null) {
        ChatToolCall(card.label.ifBlank { "Mixtape" }, "failed".takeIf { loaded },
            if (loaded && expired) "音频缓存已清理，可重新制作"
            else if (loaded) "本地音频不可用，请重新制作" else "正在读取本地音频")
        return
    }
    val seconds = ready.durationMs / 1000
    val duration = if (seconds == 0L) "<1 秒" else "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
    val track = ready.track
    val sourceCover = ready.sourceTracks.firstNotNullOfOrNull { it.artworkUrl?.takeIf(String::isNotBlank) }
        ?: track.artworkUrl
    val coverSurface = remember(card.resultId) { "chat_card:${card.resultId}:${java.util.UUID.randomUUID()}" }
    DisposableEffect(coverSurface) {
        onDispose { app.pipo.nativeapp.playback.PlayerPresentationState.removeSurface(coverSurface) }
    }
    ChatMediaResultSurface(
        coverUrl = sourceCover,
        onCoverState = { status -> app.pipo.nativeapp.playback.PlayerPresentationState.imageState(
            coverSurface, "studio-mixtape:${ready.id}", sourceCover, status) },
        onPlay = { if (ready.preview) onPreview(ready) else onPlay(ready.playbackTracks) },
        playActionLabel = if (ready.preview && previewing) "停止试听" else if (ready.preview) "试听音频" else "播放成品",
        showingStop = ready.preview && previewing,
    ) { foreground, secondary ->
        Text(ready.title, color = foreground, fontSize = 14.sp, lineHeight = 19.sp,
            fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val sourceTitles = ready.sourceTracks.map { it.title }.filter(String::isNotBlank).distinct().joinToString(" / ")
        if (sourceTitles.isNotBlank() && sourceTitles != ready.title) {
            Text(sourceTitles, color = secondary, fontSize = 12.sp, lineHeight = 17.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (track.artist.isNotBlank()) Text(track.artist, color = secondary,
            fontSize = 12.sp, lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("${if (ready.preview && previewing) "正在试听" else if (ready.preview) "试听版" else "混剪成品"} · $duration",
            color = secondary, fontSize = 11.sp, lineHeight = 15.sp)
    }
}

@Composable
private fun ChatUserBubble(text: String) {
    Box(Modifier.fillMaxWidth().padding(start = 32.dp), contentAlignment = Alignment.CenterEnd) {
        Text(
            text = text,
            color = Color(0xFFF2F4F8),
            fontSize = 15.sp,
            lineHeight = 23.sp,
            modifier = Modifier.widthIn(max = 440.dp)
                .background(Color(0xFF293244), RoundedCornerShape(16.dp))
                .padding(horizontal = 13.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun ChatTranscriptText(text: String) {
    ChatMarkdownText(text, color = Color(0xFFF2F4F8), fontSize = 15.sp, lineHeight = 23.sp)
}

private val chatCitationPattern = Regex("""\[([^\[\]\r\n]+)]\((https?://(?:[^\s()]++|\([^\s()]*\))+)\)""")

@Composable
private fun ChatCitationText(text: String, color: Color, fontSize: TextUnit, lineHeight: TextUnit) {
    val uriHandler = LocalUriHandler.current
    val annotatedText = remember(text, uriHandler) {
        buildAnnotatedString {
            var position = 0
            val styles = TextLinkStyles(style = SpanStyle(textDecoration = TextDecoration.Underline))
            for (match in chatCitationPattern.findAll(text)) {
                append(text.substring(position, match.range.first))
                val (title, url) = match.destructured
                withLink(LinkAnnotation.Url(url, styles) {
                    try {
                        uriHandler.openUri(url)
                    } catch (_: IllegalArgumentException) {
                        // Android's UriHandler throws when there is no app to open the link.
                    }
                }) {
                    append(title)
                }
                position = match.range.last + 1
            }
            append(text.substring(position))
        }
    }
    Text(annotatedText, color = color, fontSize = fontSize, lineHeight = lineHeight)
}

@Composable
private fun ChatToolCall(
    name: String, state: String?, text: String, emphasized: Boolean = true,
) {
    val inProgress = state == "running" || state == "retrying"
    val title = if (inProgress && !name.startsWith("正在")) "正在$name" else name
    val stateLabel = when (state) {
        "running", "retrying" -> null
        "succeeded" -> "完成"
        "accepted" -> "已受理"
        "needs_adjustment" -> "需调整"
        "no_result" -> "无结果"
        "not_used" -> "未采用"
        "failed" -> "失败"
        "interrupted" -> "未返回"
        "cancelled", "canceled" -> "已取消"
        else -> null
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (inProgress) CircularProgressIndicator(Modifier.padding(top = 3.dp).size(13.dp),
            color = PipoColors.InkDim, strokeWidth = 1.5.dp)
        else Icon(Icons.Rounded.Subject, contentDescription = null, tint = PipoColors.InkDim,
            modifier = Modifier.padding(top = 3.dp).size(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title, modifier = Modifier.weight(1f, fill = false),
                    color = PipoColors.InkDim,
                    fontSize = 13.sp, fontWeight = if (emphasized) FontWeight.Medium else FontWeight.Normal,
                )
                if (stateLabel != null) Text(stateLabel, color = PipoColors.InkDim, fontSize = 11.sp)
            }
            if (text.isNotBlank()) {
                ChatCitationText(text, color = PipoColors.InkDim, fontSize = 13.sp, lineHeight = 19.sp)
            }
        }
    }
}

@Composable
private fun ChatMixtapeResultCard(
    card: PetResultCard.Mixtape,
    onPlay: (String) -> Unit,
) {
    val stations by PipoGraph.djStations.stations.collectAsState()
    val station = stations.firstOrNull { it.id == card.stationId }
    val playable = station?.hasPlayableMix == true
    if (station == null || (station.status == DjStationStatus.Ready && !playable)) {
        ChatToolCall("Mixtape", "failed", "成品不可播放")
        return
    }
    if (playable) {
        val subtitle = (listOf(station.name) + station.tracks.map { it.artist }.distinct().take(3))
            .filter { it.isNotBlank() }.joinToString(" · ")
        val caption = if (station.chatWorkbench) {
            val pairs = station.tracks.zipWithNext { from, to -> "${from.id}->${to.id}" }
            val produced = station.boundaries.filter { it.pairKey in pairs }.distinctBy { it.pairKey }
            val available = produced.count { station.boundary(it.pairKey) != null }
            val spliceEnabled = SeamlessRuntimeFlags.current.singlePlayerSpliceEnabled
            if (pairs.isEmpty()) "单曲结果 · 无需制作衔接"
            else buildList {
                add("分轨融合制作成功 ${produced.size}/${pairs.size} 段")
                if (available < produced.size) add("${produced.size - available} 段产物不可用")
                if (!spliceEnabled) add("融合播放已关闭，当前原曲顺播")
                else if (available == 0) add("当前原曲顺播")
                else if (available < pairs.size) add("当前可播放融合 $available/${pairs.size} 段")
            }.joinToString(" · ")
        } else null
        PlayResultCard(
            card = PetResultCard.Play(
                count = station.tracks.size,
                artists = subtitle,
                covers = station.tracks.mapNotNull { it.artworkUrl }.take(3),
                insert = false,
                similar = false,
            ),
            caption = caption,
            onPlay = { onPlay(card.stationId) },
        )
        return
    }

    val stage = when (station.status) {
        DjStationStatus.Planned -> station.stage.ifBlank { "等待编排" }
        DjStationStatus.Building -> station.stage.ifBlank { "正在编排" }
        DjStationStatus.Verified, DjStationStatus.Named -> station.stage.ifBlank { "正在整理播放结果" }
        DjStationStatus.Failed -> station.stage.ifBlank { "这段 Mixtape 未能生成，请重试。" }
        DjStationStatus.Ready -> ""
    }
    ChatToolCall(card.label.ifBlank { "Mixtape" }, if (station.status == DjStationStatus.Failed) "failed" else null,
        if (station.status == DjStationStatus.Failed) stage else "草稿 · $stage")
}

/** 底部向上展开的一次性彩光；真实页面的水面折射由播放页图层承担。 */
@Composable
internal fun AiChatBackdrop(
    wakeProgress: androidx.compose.runtime.State<Float>,
    wakeStrength: androidx.compose.runtime.State<Float>,
    intensity: Float,
    modifier: Modifier = Modifier,
) {
    val lightVisible by remember(wakeStrength) {
        androidx.compose.runtime.derivedStateOf { wakeStrength.value > 0f }
    }
    if (intensity <= 0.002f && !lightVisible) return
    Box(modifier = modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            drawRect(
                Brush.verticalGradient(
                    listOf(Color.Transparent, Color(0xFF05070B).copy(alpha = 0.38f)),
                    startY = size.height * 0.38f, endY = size.height,
                ),
                alpha = intensity.coerceIn(0f, 1f),
            )
        }
        AssistantWakeLight(wakeProgress, wakeStrength)
    }
}

/**
 * 唤起 AI 时浮在播放界面之上的环境光层:封面色中心柔光 + 四周边缘微光 +
 * 输入区极淡压暗(给文字兜底对比度,不是平涂遮罩)。[intensity] 0→1 驱动入场,
 * [pulse] 接 haloPulse 做呼吸。灰度封面沿用提取的中性色。
 */
@Composable
internal fun GlowBackdrop(
    palette: PetPalette,
    intensity: Float,
    modifier: Modifier = Modifier,
) {
    if (intensity <= 0.002f) return
    // 稳态:alpha 只随唤起强度淡入,绝不随节拍脉动 —— 全屏层一脉动就是"整屏闪"。
    val k = intensity.coerceIn(0f, 1f)
    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        // 底部柔和压暗:只给输入/消息区文字兜底对比度,从中部向下渐深、顶部全透(非平涂遮罩)
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(Color.Transparent, Color(0xFF05070B).copy(alpha = 0.34f * k)),
                startY = h * 0.42f,
                endY = h,
            ),
        )
        // 一束封面色柔光,从底部(orb 升起处)绽放 —— 半径随 intensity 由小变大,形成"绽放"入场
        val bloomR = maxOf(w, h) * (0.42f + 0.34f * k)
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(
                    palette.accent.copy(alpha = 0.20f * k),
                    palette.accent.copy(alpha = 0.06f * k),
                    Color.Transparent,
                ),
                center = Offset(w * 0.5f, h * 0.74f),
                radius = bloomR,
            ),
            size = size,
        )
        // 顶部一抹更淡同色平衡画面(不做四边光,避免廉价/闪烁感)
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(palette.accentTop.copy(alpha = 0.08f * k), Color.Transparent),
                startY = 0f,
                endY = h * 0.3f,
            ),
            size = Size(w, h * 0.3f),
        )
    }
}

/** 排歌结果使用真实封面；只有具备播放 handler 的成品才显示重播按钮。 */
@Composable
internal fun PlayResultCard(
    card: PetResultCard.Play,
    caption: String? = null,
    onPlay: (() -> Unit)? = null,
    titleOverride: String? = null,
    actions: (@Composable () -> Unit)? = null,
) {
    val title = titleOverride ?: when {
        card.insert && card.count > 1 -> "插播 · ${card.count} 首"
        card.insert -> "下一首播放"
        card.similar -> "相似歌曲 · ${card.count} 首"
        else -> "播放 · ${card.count} 首"
    }
    ChatMediaResultSurface(
        coverUrl = card.covers.firstOrNull { !it.isNullOrBlank() },
        modifier = Modifier.widthIn(max = 420.dp),
        onPlay = onPlay,
        playActionLabel = "播放成品",
    ) { foreground, secondary ->
        Text(
            title,
            color = foreground,
            style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, lineHeight = 19.sp),
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        if (card.artists.isNotBlank()) {
            Text(
                card.artists,
                color = secondary,
                style = TextStyle(fontSize = 12.sp, lineHeight = 17.sp),
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        if (caption != null) {
            Text(
                caption,
                color = secondary,
                style = TextStyle(fontSize = 11.sp, lineHeight = 15.sp),
            )
        }
        actions?.invoke()
    }
}

/** 单行动作 chip:收藏 / 进出歌单 / 切歌。映射 AgentUiCard 的动作结果。 */
@Composable
internal fun ActionChip(card: PetResultCard.Action, palette: PetPalette) {
    val ok = card.ok
    val bg = if (ok) palette.accent.copy(alpha = 0.16f) else Color(0x29FF6B6B)
    // 图标 / 文字都用 CenterVertically 的 Row 对齐；图标再套一层定尺寸 Box 居中 ——
    // 这样不管哪个图标，光学中心都落在同一基线上，不会像之前 emoji 那样各自漂移。
    val iconTint = if (ok) palette.panelText else Color(0xFFFF8A8A)
    val labelColor = if (ok) palette.panelText else Color(0xFFFFD9D9)
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .padding(start = 10.dp, end = 14.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(modifier = Modifier.size(18.dp), contentAlignment = Alignment.Center) {
            val iconModifier = Modifier.size(15.dp)
            when (card.icon) {
                PetActionIcon.Skip -> SkipForwardGlyph(color = iconTint, modifier = iconModifier)
                PetActionIcon.Like -> HeartGlyph(filled = true, color = iconTint, modifier = iconModifier)
                PetActionIcon.Unlike -> HeartGlyph(filled = false, color = iconTint, modifier = iconModifier)
                PetActionIcon.PlaylistAdd -> PlaylistAddGlyph(color = iconTint, modifier = iconModifier)
                PetActionIcon.PlaylistRemove -> PlaylistRemoveGlyph(color = iconTint, modifier = iconModifier)
                PetActionIcon.Error -> AlertGlyph(color = iconTint, modifier = iconModifier)
            }
        }
        Text(
            card.label,
            color = labelColor,
            style = TextStyle(fontSize = 12.5.sp, fontWeight = FontWeight.Medium, lineHeight = 16.sp),
        )
    }
}

/** 空态建议提示 chips(可点直接发送)。 */
@Composable
internal fun SuggestedChips(
    hints: List<String>,
    palette: PetPalette,
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        hints.take(3).forEach { h ->
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(palette.panel.copy(alpha = 0.72f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onPick(h) },
                    )
                    .padding(horizontal = 13.dp, vertical = 8.dp),
            ) {
                Text(
                    h,
                    color = palette.panelText,
                    style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                    maxLines = 1,
                )
            }
        }
    }
}
