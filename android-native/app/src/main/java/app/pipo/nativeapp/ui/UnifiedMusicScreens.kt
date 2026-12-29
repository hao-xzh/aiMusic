package app.pipo.nativeapp.ui

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pipo.nativeapp.data.*
import app.pipo.nativeapp.data.library.PendingLibraryMatch
import app.pipo.nativeapp.data.library.UnifiedLibraryState
import app.pipo.nativeapp.data.library.UnifiedPlaylist
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

internal fun unifiedPlaylistCoverUrl(playlist: UnifiedPlaylist?): String? =
    playlist?.bindings?.firstNotNullOfOrNull { it.coverUrl?.takeIf(String::isNotBlank) }
        ?: playlist?.tracks?.firstNotNullOfOrNull { it.artworkUrl?.takeIf(String::isNotBlank) }

@Composable
internal fun UnifiedPlaylistDetail(
    playlist: UnifiedPlaylist?,
    state: UnifiedLibraryState,
    currentId: String?,
    onBack: () -> Unit,
    onPlay: (List<NativeTrack>) -> Unit,
    onMore: (NativeTrack) -> Unit,
    active: Boolean,
    motion: BrowseOverlayMotion,
    sharedCover: BrowseCoverSource?,
    origin: androidx.compose.ui.geometry.Rect?,
    localCover: String?,
    coverBusy: Boolean,
    onCoverError: (String) -> Unit,
    onCoverChange: (String, Uri?) -> Unit,
    onBind: (() -> Unit)?,
    onLightSurfaceChanged: (Boolean) -> Unit,
) {
    val library = PipoGraph.music.library
    val scope = rememberCoroutineScope()
    var busy by remember(state.accountKey, playlist?.id) { mutableStateOf(false) }
    var message by remember(state.accountKey, playlist?.id) { mutableStateOf<String?>(null) }
    var menuOpen by remember(playlist?.id) { mutableStateOf(false) }
    var syncDetailsOpen by remember(playlist?.id) { mutableStateOf(false) }
    val pickCover = key(state.accountKey, playlist?.id) {
        rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null && active && playlist != null) onCoverChange(playlist.id, uri)
        }
    }
    fun perform(block: suspend () -> Unit) {
        if (!active || busy || playlist == null) return
        busy = true
        message = null
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.userMessage("操作失败，请稍后重试") }
            finally { busy = false }
        }
    }
    fun syncDetail() {
        perform {
            val current = requireNotNull(playlist)
            if (current.hasUnavailableBinding) library.refresh(force = true)
            val id = current.id
            library.sync(id, force = true)
            PipoGraph.distillCoordinator.ensureMixed(force = true)
        }
    }
    LaunchedEffect(active, state.accountKey, playlist?.id) {
        if (!active) return@LaunchedEffect
        val id = playlist?.id ?: return@LaunchedEffect
        // Keep the existing list visible while refreshing its remote contents in the background.
        busy = true
        message = null
        try {
            library.sync(id)
            PipoGraph.distillCoordinator.ensureMixed()
        }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { message = e.userMessage("歌曲加载失败，请稍后重试") }
        finally { busy = false }
    }
    val tracks = playlist?.tracks.orEmpty()
    val coverUrl = localCover ?: remember(playlist) { unifiedPlaylistCoverUrl(playlist) }
    val pending = remember(state.pendingMatches, playlist?.id) {
        state.pendingMatches.filter { it.playlistId == playlist?.id }
    }
    val syncErrors = state.playlistErrors[playlist?.id].orEmpty()
    val pendingWrites = playlist?.pendingWriteCount ?: 0
    val providers = remember(playlist?.bindings) { playlist?.bindings?.map { it.providerId }?.distinct().orEmpty() }
    LibraryPlaylistPage(
        coverUrl, sharedCover, origin, motion, onLightSurfaceChanged,
        name = playlist?.name ?: "歌单",
        providers = providers,
        count = if (tracks.isEmpty() && busy) "正在加载…" else "${tracks.size} 首歌曲",
        canPlay = tracks.isNotEmpty(),
        play = { onPlay(tracks) },
        showEmpty = tracks.isEmpty() && !busy && message == null && syncErrors.isEmpty() && coverUrl.isNullOrBlank(),
        toolbar = {
            PipoIconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回", tint = Color.White)
            }
            Box {
                PipoIconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Rounded.MoreVert, "歌单操作", tint = Color.White)
                }
                DropdownMenu(expanded = active && menuOpen, onDismissRequest = { menuOpen = false }) {
                    if (playlist != null) {
                        DropdownMenuItem(text = { Text("自定义封面") }, enabled = !coverBusy, onClick = {
                            menuOpen = false
                            try {
                                pickCover.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            } catch (_: ActivityNotFoundException) {
                                onCoverError("无法打开系统图片选择器")
                            }
                        })
                        if (localCover != null) {
                            DropdownMenuItem(text = { Text("恢复原封面") }, enabled = !coverBusy, onClick = {
                                menuOpen = false
                                onCoverChange(playlist.id, null)
                            })
                        }
                    }
                    DropdownMenuItem(text = { Text("刷新歌曲") }, enabled = !busy, onClick = { menuOpen = false; syncDetail() })
                    DropdownMenuItem(text = { Text("同步详情") }, onClick = { menuOpen = false; syncDetailsOpen = true })
                    if (onBind != null) DropdownMenuItem(text = { Text("绑定歌单") }, onClick = { menuOpen = false; onBind() })
                }
            }
        },
    ) {
        if (!busy && (playlist == null || message != null || syncErrors.isNotEmpty() ||
                pending.isNotEmpty() || pendingWrites > 0 || tracks.isEmpty())) {
            item {
                when {
                    playlist == null -> BrowseNotice("歌单当前不可用")
                    message != null -> BrowseNotice(requireNotNull(message), "重试", ::syncDetail)
                    syncErrors.isNotEmpty() -> BrowseNotice(syncErrors.first(), "查看详情", { syncDetailsOpen = true })
                    pending.isNotEmpty() || pendingWrites > 0 -> BrowseNotice("有歌曲待同步", "查看详情", { syncDetailsOpen = true })
                    tracks.isEmpty() -> BrowseNotice("暂无歌曲")
                }
            }
        }
        itemsIndexed(tracks, key = { _, track -> track.sourceKey },
            contentType = { _, _ -> "playlist-track" }) { index, track ->
            BrowseTrackRow(track, {
                // 列表的 sourceKey 唯一，按已有下标提前选中的一首，保留其余歌曲顺序。
                if (index == 0) onPlay(tracks)
                else onPlay(buildList(tracks.size) {
                    add(track)
                    tracks.forEachIndexed { i, item -> if (i != index) add(item) }
                })
            }, { onMore(track) }, current = currentId == track.id,
                sourceIcon = track.musicSource?.providerId ?: providers.singleOrNull())
        }
    }
    if (active && syncDetailsOpen) {
        PlaylistSyncSheet(
            pending = pending, errors = (listOfNotNull(message) + syncErrors).distinct(), pendingWrites = pendingWrites, busy = busy,
            onDismiss = { syncDetailsOpen = false }, onRetry = ::syncDetail,
            onConfirm = { match, candidate -> perform { library.confirmMatch(match.id, candidate) } },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlaylistSyncSheet(
    pending: List<PendingLibraryMatch>, errors: List<String>, pendingWrites: Int, busy: Boolean,
    onDismiss: () -> Unit, onRetry: () -> Unit,
    onConfirm: (PendingLibraryMatch, NativeTrack) -> Unit,
) {
    val actionable = pending.filter { it.candidates.isNotEmpty() }
    val unmatchedCount = pending.size - actionable.size
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = BrowseBackground,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = { BottomSheetDefaults.DragHandle(color = BrowseMuted) }) {
        BrowseSheetSystemBars()
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 680.dp),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Text("同步详情", color = BrowseInk, fontSize = 26.sp)
                if (busy) Text("正在处理…", color = BrowseMuted, modifier = Modifier.padding(top = 12.dp))
                errors.forEach { BrowseNotice(it) }
                if (pendingWrites > 0) BrowseNotice("$pendingWrites 项歌单变更待同步")
                if (errors.isNotEmpty() || pendingWrites > 0) TextButton(onClick = onRetry, enabled = !busy) { Text("重试") }
                if (unmatchedCount > 0) Text("$unmatchedCount 首歌曲在另一平台未找到，不影响在原平台播放", color = BrowseMuted, fontSize = 14.sp, modifier = Modifier.padding(top = 12.dp))
                if (actionable.isNotEmpty()) Text("需要你确认（${actionable.size}）", color = BrowseInk, fontSize = 18.sp, modifier = Modifier.padding(top = 16.dp))
                if (pending.isEmpty() && errors.isEmpty() && pendingWrites == 0 && !busy) Text("所有歌曲已同步", color = BrowseMuted, modifier = Modifier.padding(top = 12.dp))
            }
            items(actionable, key = { it.id }) { match ->
                PendingMatchRow(match, busy) { candidate -> onConfirm(match, candidate) }
            }
        }
    }
}

@Composable
private fun PendingMatchRow(match: PendingLibraryMatch, busy: Boolean, onConfirm: (NativeTrack) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp).background(Color.White.copy(alpha = 0.045f), RoundedCornerShape(PipoDimens.SurfaceCornerDp)).padding(14.dp)) {
        Text("${match.track.title} · ${match.track.artist}", color = BrowseInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(joinCjk("请在", MusicProviders.fullLabel(match.targetProviderId)) + "中选出同一首歌", color = BrowseMuted, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
        if (match.candidates.isEmpty()) Text("未找到可选歌曲，下次同步时会重新查找", color = BrowseMuted, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
        match.candidates.forEach { candidate ->
            TextButton(onClick = { onConfirm(candidate) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text(candidate.title, color = BrowseInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(listOf(candidate.artist, candidate.album).filter { it.isNotBlank() }.joinToString(" · "), color = BrowseMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text("确认", color = PipoColors.Mint)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BindUnifiedPlaylistSheet(onDismiss: () -> Unit, onBound: () -> Unit) {
    val catalog = PipoGraph.music
    val library = catalog.library
    val scope = rememberCoroutineScope()
    var playlists by remember { mutableStateOf<List<MusicPlaylist>>(emptyList()) }
    var selected by remember { mutableStateOf<Map<String, MusicPlaylist>>(emptyMap()) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var providerErrors by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        loading = true
        val connected = catalog.providers.filter { it.connection.value.account != null }
        providerErrors = library.state.value.errors.filterKeys { key -> connected.any { it.id == key } }
        val cached = library.state.value.playlists.flatMap { it.bindings }.distinctBy { it.key }
        playlists = cached
        try {
            connected.forEach { provider ->
                if (cached.any { it.providerId == provider.id }) return@forEach
                try {
                    val result = withTimeout(BIND_CATALOG_TIMEOUT_MS) { provider.playlistCatalog() }
                    val loaded = result.playlists.filter { it.providerId == provider.id }
                    playlists = (playlists.filterNot { it.providerId == provider.id } + loaded).distinctBy { it.key }
                    if (!result.complete || result.warning != null) {
                        providerErrors = providerErrors + (provider.id to (result.warning ?: "歌单目录未完整读取"))
                    }
                } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                    providerErrors = providerErrors + (provider.id to "读取歌单超时")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    providerErrors = providerErrors + (provider.id to (e.message ?: "读取歌单失败"))
                }
            }
        } finally { loading = false }
    }
    ModalBottomSheet(onDismissRequest = { if (!busy) onDismiss() }, containerColor = BrowseBackground, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), dragHandle = { BottomSheetDefaults.DragHandle(color = BrowseMuted) }) {
        BrowseSheetSystemBars()
        Column(Modifier.fillMaxWidth().heightIn(max = 680.dp).verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("绑定歌单", color = BrowseInk, fontSize = 28.sp)
            Text("在网易云音乐和 QQ 音乐中各选一个歌单，绑定后两边保持同步", color = BrowseMuted, fontSize = 14.sp)
            if (loading) BrowseNotice("正在加载歌单…")
            listOf(MusicProviders.NETEASE, MusicProviders.QQ).forEach { provider ->
                Text(MusicProviders.fullLabel(provider), color = BrowseInk, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp))
                val choices = playlists.filter { it.providerId == provider && !it.isFavorites }
                if (provider in providerErrors) BrowseNotice("部分歌单加载失败，列表可能不完整")
                if (!loading && choices.isEmpty() && provider !in providerErrors) Text("暂无可绑定的歌单", color = BrowseMuted, fontSize = 13.sp)
                choices.forEach { playlist ->
                    val checked = selected[provider]?.key == playlist.key
                    Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { selected = selected + (provider to playlist) }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = checked, onClick = { selected = selected + (provider to playlist) })
                        Column(Modifier.padding(start = 8.dp)) {
                            Text(playlist.name, color = BrowseInk)
                            Text("${playlist.trackCount} 首", color = BrowseMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            error?.let { BrowseNotice(it) }
            Button(onClick = {
                val first = selected[MusicProviders.NETEASE] ?: return@Button
                val second = selected[MusicProviders.QQ] ?: return@Button
                busy = true
                error = null
                scope.launch {
                    try { library.bind(first.key, second.key); onBound(); onDismiss() }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = e.userMessage("绑定失败，请重试") }
                    finally { busy = false }
                }
            }, enabled = !loading && selected.size == 2 && !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), colors = ButtonDefaults.buttonColors(containerColor = BrowseInk, contentColor = Color.Black), shape = RoundedCornerShape(PipoDimens.SurfaceCornerDp)) { Text(if (busy) "正在绑定…" else "绑定歌单") }
        }
    }
}

private const val BIND_CATALOG_TIMEOUT_MS = 20_000L

internal fun favoriteWriteMessage(confirmed: List<String>, pending: List<String>, liked: Boolean): String = listOfNotNull(
    confirmed.takeIf { it.isNotEmpty() }?.joinToString("、", transform = MusicProviders::label)?.let {
        joinCjk("已在", it) + if (liked) "中喜欢" else "中取消喜欢"
    },
    pending.takeIf { it.isNotEmpty() }?.joinToString("、", transform = MusicProviders::label)?.let { "${it}正在同步" },
).joinToString("，")

internal fun favoriteSourceLabels(track: NativeTrack, state: UnifiedLibraryState): List<String> {
    val favorites = state.playlists.filter { it.bindings.any { binding -> binding.isFavorites } }
    val recordingId = PipoGraph.music.library.annotate(track).recordingId
    return favorites.filter { playlist -> playlist.tracks.any { candidate ->
        candidate.sourceKey == track.sourceKey ||
            (!recordingId.isNullOrBlank() && recordingId == candidate.recordingId)
    } }.flatMap { it.bindings }
        .map { MusicProviders.label(it.providerId) }.distinct()
}
