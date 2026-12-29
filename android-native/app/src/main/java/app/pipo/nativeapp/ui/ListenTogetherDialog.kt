package app.pipo.nativeapp.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.Switch
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pipo.nativeapp.playback.listentogether.LISTEN_TOGETHER_DEFAULT_ORIGIN
import app.pipo.nativeapp.playback.listentogether.ListenTogetherHost

@Composable
internal fun ListenTogetherDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val room by ListenTogetherHost.state.collectAsStateWithLifecycle()
    var address by remember { mutableStateOf(LISTEN_TOGETHER_DEFAULT_ORIGIN) }
    var savedAddress by remember { mutableStateOf<String?>(null) }
    var resumeAddress by remember { mutableStateOf<String?>(null) }
    var code by remember { mutableStateOf("") }
    var ready by remember { mutableStateOf(false) }
    val invite = room.inviteUrl

    LaunchedEffect(room.roomActive, room.busy) {
        if (room.roomActive) {
            code = ""
        } else if (!room.busy) {
            val settings = ListenTogetherHost.settings(context)
            if (!ready) address = settings.origin
            savedAddress = settings.origin.takeIf { settings.hasCode }
            resumeAddress = settings.origin.takeIf { settings.hasRoom }
            ready = true
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("一起听") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (!room.roomActive) {
                    Text("房间由服务端播放。重新打开一起听，可以继续原房间。")
                    OutlinedTextField(
                        value = address,
                        onValueChange = { address = it },
                        label = { Text("服务地址") },
                        modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        enabled = ready && !room.busy,
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = code,
                        onValueChange = { code = it },
                        label = { Text("开房码") },
                        placeholder = { if (address.trim().removeSuffix("/") == savedAddress) Text("已保存，可直接开房") },
                        modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = PasswordVisualTransformation(),
                        enabled = ready && !room.busy,
                        singleLine = true,
                    )
                } else if (room.guestJoined) {
                    Text("朋友已加入房间")
                } else if (invite != null) {
                    Text("请朋友用 iPhone 相机扫码，或在 Safari 打开邀请链接。邀请 15 分钟内有效，仅能使用一次。")
                    QrCode(
                        content = invite,
                        modifier = Modifier.size(180.dp).align(Alignment.CenterHorizontally),
                        contentDescription = "一起听邀请二维码",
                    )
                }
                if (room.roomActive) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("允许朋友搜我的网盘歌曲", modifier = Modifier.weight(1f))
                        Switch(checked = room.librarySharing, enabled = !room.busy,
                            onCheckedChange = ListenTogetherHost::setLibrarySharing)
                    }
                    Text("仅本房间，最多分享 3000 首的曲名、歌手、封面和时长。")
                    if (room.libraryBusy) Text(if (room.librarySharing) "正在更新网盘搜索…" else "正在关闭网盘搜索…")
                    room.libraryNotice?.let { Text(it) }
                }
                if (room.reconnecting) Text("正在重新连接房间…")
                if (room.localPlaybackNoticeUntilMs > android.os.SystemClock.elapsedRealtime()) Text("已切回本机播放")
                room.mediaStatus?.let { Text(it) }
                room.notice?.let { Text(it) }
                room.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (room.roomActive) {
                if (invite != null && !room.guestJoined) {
                    TextButton(
                        enabled = !room.busy,
                        onClick = {
                            val share = Intent(Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(Intent.EXTRA_TEXT, invite)
                            context.startActivity(Intent.createChooser(share, "分享一起听邀请"))
                        },
                    ) { Text("分享邀请") }
                } else {
                    TextButton(onClick = onDismiss) { Text("收起") }
                }
            } else {
                TextButton(
                    enabled = ready && !room.busy &&
                        (code.isNotBlank() || address.trim().removeSuffix("/") == savedAddress ||
                            address.trim().removeSuffix("/") == resumeAddress),
                    onClick = { ListenTogetherHost.open(context, address, code) },
                ) { Text(when {
                    room.busy -> "正在连接…"
                    address.trim().removeSuffix("/") == resumeAddress -> "继续原房间"
                    else -> "开房"
                }) }
            }
        },
        dismissButton = {
            if (room.roomActive) {
                TextButton(onClick = ListenTogetherHost::close, enabled = !room.busy) {
                    Text(if (room.busy) "正在结束…" else "结束房间")
                }
            } else {
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        },
    )
}
