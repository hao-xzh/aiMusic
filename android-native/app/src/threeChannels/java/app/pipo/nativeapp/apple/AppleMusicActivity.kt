package app.pipo.nativeapp.apple

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import app.pipo.nativeapp.ui.BrowseBackground
import app.pipo.nativeapp.ui.BrowseInk
import app.pipo.nativeapp.ui.BrowseMuted
import java.util.Locale

class AppleMusicActivity : ComponentActivity() {
    private val remote by lazy { AppleMusicRemote(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        val initialQuery = when (intent.action) {
            Intent.ACTION_SEND -> {
                val sharedText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
                parseAppleTarget(sharedText)?.takeIf { it.byId }?.value.orEmpty()
            }
            else -> ""
        }
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = BrowseBackground,
                    surface = BrowseBackground,
                    onBackground = BrowseInk,
                    onSurface = BrowseInk,
                    onSurfaceVariant = BrowseMuted,
                    primary = BrowseInk,
                    onPrimary = BrowseBackground,
                ),
            ) {
                AppleMusicScreen(initialQuery, remote, onBack = ::finish)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        remote.start()
    }

    override fun onStop() {
        remote.stop()
        super.onStop()
    }
}

@Composable
private fun AppleMusicScreen(initialQuery: String, remote: AppleMusicRemote, onBack: () -> Unit) {
    val state by remote.events.collectAsState()
    var query by rememberSaveable { mutableStateOf(initialQuery) }
    val target = remember(query) { parseAppleTarget(query) }
    val focusManager = LocalFocusManager.current
    val invalid = query.isNotBlank() && target == null
    val canRequest = state.installed && state.access && !state.busy &&
        target != null && (target.byId || state.track != null)

    Box(
        modifier = Modifier.fillMaxSize().background(BrowseBackground).safeDrawingPadding().imePadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 560.dp).fillMaxSize().verticalScroll(rememberScrollState()),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回", tint = BrowseInk)
                }
                Text(
                    "Apple Music",
                    color = BrowseInk,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            Column(
                modifier = Modifier.fillMaxWidth().padding(start = 22.dp, end = 22.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("声音由本机 Apple Music 播放。", color = BrowseMuted, style = MaterialTheme.typography.bodyMedium)
                when {
                    !state.installed -> Text("本机未安装 Apple Music。", color = BrowseInk)
                    !state.access -> {
                        Text("尚未授予通知使用权。", color = BrowseInk)
                        Text(
                            "通知使用权可接触其他应用的通知。Pipo 用它控制 Apple Music 播放，并在自己的媒体卡片发布后短暂隐藏对应的 Apple Music 卡片。Pipo 不读取通知标题或正文。",
                            color = BrowseMuted,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        TextButton(onClick = remote::requestAccess) { Text("去系统设置授权") }
                    }
                    state.track == null -> {
                        Text(
                            "当前没有 Apple Music 播放会话。按关键词点播前，请先在 Apple Music 播放一首歌。",
                            color = BrowseMuted,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        TextButton(onClick = remote::openMusic) { Text("打开 Apple Music") }
                    }
                }

                OutlinedTextField(
                    value = query,
                    onValueChange = { if (it.length <= 4096) query = it },
                    readOnly = state.busy,
                    label = { Text("单曲链接、数字 ID 或歌名与歌手") },
                    isError = invalid,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    modifier = Modifier.fillMaxWidth(),
                )
                when {
                    invalid -> Text(
                        "请输入有效的 Apple Music 单曲链接、数字 ID 或歌名与歌手。",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    target?.byId == true -> Text(
                        "目标歌曲 ID ${target.value}",
                        color = BrowseMuted,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    target?.byId == false -> Text(
                        "按关键词点播可能匹配到不同版本。",
                        color = BrowseMuted,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Button(
                    enabled = canRequest,
                    onClick = {
                        if (target != null) {
                            focusManager.clearFocus()
                            remote.request(target)
                        }
                    },
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        when {
                            state.busy -> "正在验证点播…"
                            target?.byId == true -> "按 ID 点播"
                            target != null -> "按关键词点播"
                            else -> "点播"
                        },
                    )
                }
                if (state.message.isNotBlank()) {
                    Text(
                        state.message,
                        color = BrowseInk,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                state.track?.let { track ->
                    HorizontalDivider(color = BrowseMuted.copy(alpha = 0.24f))
                    AppleMusicTrack(track, remote)
                }
            }
        }
    }
}

@Composable
private fun AppleMusicTrack(track: AppleTrack, remote: AppleMusicRemote) {
    val active by AppleNowPlaying.active.collectAsState()
    val queue = active?.snapshot?.collectAsState()?.value?.takeIf { it.id == track.id }
    var seekPosition by remember(track.id, track.title, track.artist, track.durationMs, track.canSeek) {
        mutableStateOf<Long?>(null)
    }
    val knownDuration = track.durationMs > 0L
    val rangeEnd = track.durationMs.coerceAtLeast(1L)
    val position = seekPosition ?: track.positionMs

    Column {
        Text(track.title.ifBlank { "歌名未提供" }, color = BrowseInk, style = MaterialTheme.typography.titleLarge)
        Text(track.artist.ifBlank { "歌手未提供" }, color = BrowseMuted, style = MaterialTheme.typography.bodyMedium)
        Text("ID ${track.id.ifBlank { "未提供" }}", color = BrowseMuted, style = MaterialTheme.typography.bodySmall)
        Text(
            track.status.ifBlank { if (track.playing) "正在播放" else "已暂停" },
            color = BrowseInk,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 8.dp),
        )
        Slider(
            value = position.coerceIn(0L, rangeEnd).toFloat(),
            onValueChange = { seekPosition = it.toLong() },
            onValueChangeFinished = {
                val requestedPosition = seekPosition
                seekPosition = null
                if (requestedPosition != null && track.canSeek && knownDuration) {
                    remote.seek(requestedPosition.coerceIn(0L, rangeEnd))
                }
            },
            valueRange = 0f..rangeEnd.toFloat(),
            enabled = track.canSeek && knownDuration,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "播放进度" },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatAppleTime(position), color = BrowseMuted, style = MaterialTheme.typography.bodySmall)
            Text(
                if (knownDuration) formatAppleTime(track.durationMs) else "—",
                color = BrowseMuted,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            IconButton(onClick = remote::previous, enabled = queue?.canPrevious == true) {
                Icon(Icons.Rounded.SkipPrevious, contentDescription = "上一首")
            }
            IconButton(onClick = remote::toggle, enabled = track.canToggle) {
                Icon(
                    if (track.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = if (track.playing) "暂停" else "播放",
                )
            }
            IconButton(onClick = remote::next, enabled = queue?.canNext == true) {
                Icon(Icons.Rounded.SkipNext, contentDescription = "下一首")
            }
        }
    }
}

private fun formatAppleTime(milliseconds: Long): String {
    if (milliseconds < 0L) return "—"
    val seconds = milliseconds / 1_000L
    return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
}
