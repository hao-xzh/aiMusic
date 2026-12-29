package app.pipo.nativeapp.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewModelScope
import app.pipo.nativeapp.data.*
import app.pipo.nativeapp.data.library.PlaylistWriteStatus
import app.pipo.nativeapp.playback.PlayerViewModel
import app.pipo.nativeapp.playback.PlaybackQueueMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun PlaylistBrowseDetail(
    list: BrowseDetailList,
    playlist: PipoPlaylist?,
    cloud: Boolean,
    revision: Int,
    currentId: String?,
    onBack: () -> Unit,
    onPlay: (List<NativeTrack>) -> Unit,
    onMore: (NativeTrack) -> Unit,
    active: Boolean,
    motion: BrowseOverlayMotion,
    onLightSurfaceChanged: (Boolean) -> Unit,
) {
    val repository = PipoGraph.repository
    val libraryRevision by repository.libraryRevision.collectAsState(initial = 0L)
    var tracks by remember(playlist?.id, cloud) {
        val cachedId = if (cloud) CLOUD_DISK_PLAYLIST_ID else playlist?.id
        mutableStateOf(cachedId?.let(repository::cachedTracksFor).orEmpty())
    }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableStateOf(0) }
    var requestedRefreshKey by remember(playlist?.id, cloud) { mutableStateOf<Pair<Int, Int>?>(null) }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    var fieldFocused by remember { mutableStateOf(false) }
    LaunchedEffect(active) {
        if (!active && fieldFocused) {
            keyboard?.hide()
            focusManager.clearFocus()
        }
    }
    val query = list.query
    LaunchedEffect(active, playlist?.id, cloud, revision, retry, libraryRevision) {
        if (!active) return@LaunchedEffect
        loading = true
        error = null
        val refreshKey = revision to retry
        val forceRefresh = (revision > 0 || retry > 0) && requestedRefreshKey != refreshKey
        requestedRefreshKey = refreshKey
        try { tracks = if (cloud) repository.cloudDiskTracksForBrowse(forceRefresh = forceRefresh) else repository.tracksForPlaylist(requireNotNull(playlist).id, forceRefresh = forceRefresh) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.userMessage("歌曲加载失败") }
        finally { loading = false }
    }
    val cover = playlist?.coverUrl ?: tracks.firstOrNull()?.artworkUrl
    val visible = remember(tracks, query) { tracks.filter { query.isBlank() || it.title.contains(query, true) || it.artist.contains(query, true) } }
    PlaylistDetailBackdrop(
        cover, cover != null, BrowseDetailCoverHeight, 0f, darkSurface = cloud,
        coverScrimAlpha = 0.25f,
        coverScale = { motion.detailCoverScale() },
        adaptiveScroll = list.scroll.takeUnless { cloud },
        onLightSurfaceChanged = onLightSurfaceChanged,
    ) {
        val colors = LocalBrowseCoverColors.current
        LazyColumn(Modifier.fillMaxSize().statusBarsPadding().browseDetailReveal(motion), state = list.scroll, contentPadding = PaddingValues(start = 22.dp, end = 22.dp, bottom = 22.dp + LocalBrowseBottomInset.current)) {
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    PipoIconButton(onClick = onBack, modifier = Modifier.browseToolbarButton(colors)) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回", tint = colors.toolbarInk)
                    }
                    PipoIconButton(onClick = { retry++ }, modifier = Modifier.browseToolbarButton(colors)) {
                        Icon(Icons.Rounded.Refresh, if (cloud) "刷新云盘" else "刷新歌单", tint = colors.toolbarInk)
                    }
                }
                Box(Modifier.fillMaxWidth().height(200.dp), contentAlignment = Alignment.Center) {
                    if (tracks.isEmpty() && !loading && error == null && cover.isNullOrBlank()) {
                        PipoEmptyArtwork(EmptyArtworkKind.Playlist)
                    }
                }
                PlaylistHeading(
                    name = playlist?.name ?: "我的云盘",
                    providers = listOf(MusicProviders.NETEASE),
                    count = if (loading && tracks.isEmpty()) "正在加载…" else "${tracks.size} 首歌曲",
                    enabled = tracks.isNotEmpty(), onPlay = { onPlay(tracks) }, cloud = cloud,
                    modifier = Modifier.padding(top = 10.dp, bottom = 24.dp),
                )
                BrowseSearchField(query, { if (active) list.query = it }, if (cloud) "在云盘中搜索" else "在歌单中搜索",
                    modifier = Modifier.onFocusChanged { fieldFocused = it.isFocused })
                error?.let { BrowseNotice(it, "重试", { retry++ }) }
                if (!loading && error == null && tracks.isEmpty()) {
                    BrowseNotice(if (cloud) "云盘暂无歌曲" else "暂无歌曲。可在歌曲的「更多」菜单中选择「添加到歌单」。")
                } else if (query.isNotBlank() && visible.isEmpty()) BrowseNotice("没有匹配的歌曲")
            }
            items(visible, key = { it.id }) { track ->
                BrowseTrackRow(track, { onPlay(listOf(track) + tracks.filterNot { it.id == track.id }) }, { onMore(track) }, currentId == track.id,
                    sourceIcon = track.musicSource?.providerId ?: MusicProviders.NETEASE)
            }
        }
    }
    // The app owns Back routing: this detail remains mounted beneath player/AI overlays.
}

/** The shelf and list show the resolved source for the current item and the queued source for the rest. */
@Composable
internal fun QueueArtistLine(
    track: NativeTrack?,
    color: Color,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 13.sp,
    playingProviderId: String? = null,
) {
    val providerId = if (track == null || track.studioPlayback != null || track.id.startsWith("studio-mixtape:")) null
        else playingProviderId ?: track.musicSource?.providerId
    val artist = track?.artist.orEmpty()
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = artist,
            color = color,
            fontSize = fontSize,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (providerId != null && playlistSourceIcon(providerId) != null) {
            if (artist.isNotBlank()) Spacer(Modifier.width(5.dp))
            PlaylistSourceIcons(listOf(providerId), color, 12.dp)
        }
    }
}

@Composable
internal fun BrowseQueueListContent(player: PlayerViewModel, onShowShelf: () -> Unit) {
    val library = PipoGraph.music.library
    val unifiedState by library.state.collectAsState()
    val playback = player.displayedState
    val queue = playback.queue
    val upcomingStart = (playback.currentIndex + 1).coerceIn(0, queue.size)
    // 序号只区分同一来源歌曲的重复项；播放推进或删掉前面的歌，不重建后面所有行。
    val queueKeys = remember(queue) {
        val occurrences = mutableMapOf<String, Int>()
        queue.map { track ->
            val sourceKey = track.sourceKey
            val occurrence = occurrences.getOrDefault(sourceKey, 0)
            occurrences[sourceKey] = occurrence + 1
            "queue:$sourceKey:$occurrence"
        }
    }
    val snackbar = remember { SnackbarHostState() }
    var favoriteRequests by remember { mutableStateOf(emptySet<String>()) }
    val feedbackScope = rememberCoroutineScope()
    fun showMessage(message: String) {
        feedbackScope.launch { snackbar.showSnackbar(message) }
    }
    fun isLiked(track: NativeTrack): Boolean? = library.isLiked(track)
    fun toggleLike(track: NativeTrack) {
        if (track.sourceKey in favoriteRequests) return
        val previous = isLiked(track)
        if (previous == null) {
            showMessage("请先登录音乐账号")
            return
        }
        // 写入由播放器生命周期承接，关闭弹窗或移除这一行不会取消收藏请求。
        favoriteRequests = favoriteRequests + track.sourceKey
        player.viewModelScope.launch {
            try {
                val result = library.like(track, !previous)
                if (result.pendingProviderIds.isNotEmpty()) {
                    showMessage(favoriteWriteMessage(result.confirmedProviderIds, result.pendingProviderIds, !previous))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                showMessage(if (previous) "无法取消喜欢《${track.title}》，请重试" else "无法喜欢《${track.title}》，请重试")
            } finally {
                favoriteRequests = favoriteRequests - track.sourceKey
            }
        }
    }
    Box(Modifier.fillMaxWidth()) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 620.dp).padding(horizontal = 22.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
            item(key = "queue-header", contentType = "queue-header") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (playback.isRoomPlayback) "房间队列" else "播放队列", color = BrowseInk, fontSize = 24.sp, modifier = Modifier.weight(1f))
                    val shelfPress = remember { MutableInteractionSource() }
                    IconButton(onClick = onShowShelf, interactionSource = shelfPress) {
                        Icon(Icons.Rounded.ViewCarousel, "切换到唱片架", tint = BrowseInk, modifier = Modifier.pipoPressMotion(shelfPress))
                    }
                    val mode = playback.playbackMode
                    val modes = listOf(PlaybackQueueMode.OrderOnce, PlaybackQueueMode.PlaylistLoop, PlaybackQueueMode.SingleLoop, PlaybackQueueMode.ShufflePlay, PlaybackQueueMode.AiRadio)
                    val label = when (mode) {
                        PlaybackQueueMode.OrderOnce -> "顺序播放"
                        PlaybackQueueMode.PlaylistLoop -> "列表循环"
                        PlaybackQueueMode.SingleLoop -> "单曲循环"
                        PlaybackQueueMode.ShufflePlay -> "随机播放"
                        PlaybackQueueMode.AiRadio -> "AI 续播"
                    }
                    val icon = when (mode) {
                        PlaybackQueueMode.OrderOnce -> Icons.AutoMirrored.Rounded.PlaylistPlay
                        PlaybackQueueMode.PlaylistLoop -> Icons.Rounded.Repeat
                        PlaybackQueueMode.SingleLoop -> Icons.Rounded.RepeatOne
                        PlaybackQueueMode.ShufflePlay -> Icons.Rounded.Shuffle
                        PlaybackQueueMode.AiRadio -> Icons.Rounded.AutoAwesome
                    }
                    if (!playback.isRoomPlayback) {
                        val modePress = remember { MutableInteractionSource() }
                        TextButton(
                            onClick = { player.setPlaybackMode(modes[(modes.indexOf(mode) + 1) % modes.size]) },
                            interactionSource = modePress,
                        ) {
                            Row(Modifier.pipoPressMotion(modePress), verticalAlignment = Alignment.CenterVertically) {
                                Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(label)
                            }
                        }
                    }
                }
                Text("正在播放", color = BrowseMuted, modifier = Modifier.padding(vertical = 14.dp))
                queue.getOrNull(playback.currentIndex)?.let { track ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        BrowseArtwork(track.artworkUrl, Modifier.size(48.dp))
                        Column(Modifier.weight(1f).padding(12.dp)) {
                            Text(track.title, color = BrowseInk)
                            QueueArtistLine(track, BrowseMuted, playingProviderId = playback.sourceProviderId)
                        }
                        if (track.musicSource?.providerId != MusicProviders.APPLE) {
                            QueueFavoriteButton(track, remember(unifiedState, track) { isLiked(track) }, track.sourceKey in favoriteRequests) { toggleLike(track) }
                        }
                        val playbackPress = remember { MutableInteractionSource() }
                        IconButton(onClick = player::toggle, modifier = Modifier.size(48.dp), interactionSource = playbackPress) {
                            Icon(if (playback.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                if (playback.isPlaying) "暂停" else "播放", tint = PipoColors.Accent,
                                modifier = Modifier.size(24.dp).pipoPressMotion(playbackPress))
                        }
                    }
                } ?: BrowseNotice("暂无正在播放的歌曲")
                Text("接下来", color = BrowseMuted, modifier = Modifier.padding(vertical = 18.dp))
            }
            items(
                count = queue.size - upcomingStart,
                key = { queueKeys[upcomingStart + it] },
                contentType = { "queue-track" },
            ) { index ->
                val track = queue[upcomingStart + index]
                Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
                    BrowseArtwork(track.artworkUrl, Modifier.size(44.dp))
                    Column(Modifier.weight(1f).clickable { player.playCurrentQueueTrack(track.id) }.padding(horizontal = 12.dp)) {
                        Text(track.title, color = BrowseInk, maxLines = 1)
                        QueueArtistLine(track, BrowseMuted)
                    }
                    if (track.musicSource?.providerId != MusicProviders.APPLE) {
                        QueueFavoriteButton(track, remember(unifiedState, track) { isLiked(track) }, track.sourceKey in favoriteRequests) { toggleLike(track) }
                    }
                    if (playback.isRoomPlayback && !playback.isAppleMusic) {
                        var moveMenu by remember(track.id) { mutableStateOf(false) }
                        val indexInQueue = upcomingStart + index
                        Box {
                            IconButton(onClick = { moveMenu = true }, modifier = Modifier.size(40.dp),
                                enabled = queue.size - upcomingStart > 1) {
                                Icon(Icons.Rounded.MoreVert, "移动房间队列顺序", tint = BrowseMuted)
                            }
                            DropdownMenu(expanded = moveMenu, onDismissRequest = { moveMenu = false }) {
                                DropdownMenuItem(text = { Text("上移") }, enabled = indexInQueue > upcomingStart, onClick = {
                                    moveMenu = false
                                    player.moveRoomTrack(track.id, queue.getOrNull(indexInQueue - 1)?.id)
                                })
                                DropdownMenuItem(text = { Text("下移") }, enabled = indexInQueue < queue.lastIndex, onClick = {
                                    moveMenu = false
                                    player.moveRoomTrack(track.id, queue.getOrNull(indexInQueue + 2)?.id)
                                })
                            }
                        }
                    }
                    IconButton(onClick = { player.removeTrack(track.id) }, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Rounded.RemoveCircleOutline, "从播放队列移除${track.title}", tint = BrowseMuted, modifier = Modifier.size(24.dp))
                    }
                }
            }
            if (upcomingStart == queue.size) item(key = "queue-empty", contentType = "queue-empty") {
                Column {
                    BrowseNotice("队列中没有更多歌曲")
                    if (queue.isEmpty()) {
                        Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                            PipoEmptyArtwork(EmptyArtworkKind.Queue)
                        }
                    }
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun QueueFavoriteButton(track: NativeTrack, liked: Boolean?, pending: Boolean, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        enabled = track.musicSource != null && liked != null && !pending,
        modifier = Modifier.size(48.dp).semantics {
            contentDescription = "${if (liked == true) "取消喜欢" else "喜欢"}${track.title}"
            stateDescription = when (liked) {
                true -> "已喜欢"
                false -> "未喜欢"
                null -> "喜欢状态加载中"
            }
        },
    ) {
        HeartGlyph(
            filled = liked == true,
            color = if (liked == true) Color(0xFFFF4D67) else BrowseMuted,
            modifier = Modifier.size(24.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TrackActionsSheet(track: NativeTrack, unifiedPlaylistId: String?, player: PlayerViewModel, onDismiss: () -> Unit, onChanged: () -> Unit, onNotInterested: (() -> Unit)? = null) {
    val library = PipoGraph.music.library
    val unifiedState by library.state.collectAsState()
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()
    val liked = library.isLiked(track)
    val favoriteSources = favoriteSourceLabels(track, unifiedState)
    val trackProviderId = track.musicSource?.providerId
    val sourceLabel = trackProviderId?.let(MusicProviders::label) ?: "当前平台"
    val writable = unifiedState.playlists.filter { it.editableProviderIds.isNotEmpty() }
    val canRemove = trackProviderId != null && writable.any { it.id == unifiedPlaylistId && trackProviderId in it.editableProviderIds }
    var choosing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember(track.sourceKey) { mutableStateOf<String?>(null) }
    var retryWrite by remember(track.sourceKey) { mutableStateOf<Pair<String, Boolean>?>(null) }
    fun changePlaylist(playlistId: String, add: Boolean) {
        if (busy) return
        busy = true
        message = null
        retryWrite = null
        scope.launch {
            try {
                val statuses = if (add) library.add(playlistId, track) else library.remove(playlistId, track)
                message = statuses.entries.joinToString("\n") { (provider, status) ->
                    val text = when (status) {
                        PlaylistWriteStatus.CONFIRMED -> if (add) "已加入歌单" else "已从歌单移除"
                        PlaylistWriteStatus.PENDING_WRITE -> "待同步"
                        PlaylistWriteStatus.NEEDS_MATCH -> "请在歌单的同步详情确认歌曲版本"
                        PlaylistWriteStatus.NO_MATCH -> "未找到可同步的歌曲版本"
                        PlaylistWriteStatus.FAILED -> "同步失败"
                    }
                    "${MusicProviders.label(provider)}：$text"
                }
                if (statuses.values.any { it == PlaylistWriteStatus.FAILED || it == PlaylistWriteStatus.PENDING_WRITE }) {
                    retryWrite = playlistId to add
                }
                if (PlaylistWriteStatus.CONFIRMED in statuses.values) onChanged()
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.userMessage("操作失败，请重试") }
            finally { busy = false }
            scrollState.scrollTo(0)
        }
    }
    fun changeLike() {
        if (busy || liked == null) return
        busy = true
        message = null
        retryWrite = null
        scope.launch {
            try {
                val result = library.like(track, !liked)
                // The library publishes this song's confirmed membership. A full catalog refresh
                // here would restart unrelated background synchronization after every heart tap.
                if (result.pendingProviderIds.isEmpty()) onDismiss()
                else message = favoriteWriteMessage(result.confirmedProviderIds, result.pendingProviderIds, !liked)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.userMessage("操作失败，请稍后重试") }
            finally { busy = false }
        }
    }
    ModalBottomSheet(onDismissRequest = { if (!busy) onDismiss() }, containerColor = Color(0xFF191F26), sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), dragHandle = { BottomSheetDefaults.DragHandle(color = BrowseMuted) }) {
        BrowseSheetSystemBars()
        Column(Modifier.fillMaxWidth().heightIn(max = 660.dp).verticalScroll(scrollState).padding(horizontal = 24.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BrowseArtwork(track.artworkUrl, Modifier.size(64.dp))
                Column(Modifier.weight(1f).padding(14.dp)) { Text(track.title, color = BrowseInk, fontSize = 24.sp); Text(listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · "), color = BrowseMuted, fontSize = 13.sp) }
                IconButton(onClick = onDismiss, enabled = !busy) { CloseIcon(BrowseMuted, Modifier.size(22.dp)) }
            }
            message?.let { text ->
                val retry = retryWrite
                if (retry != null && !busy) BrowseNotice(text, "重试", { changePlaylist(retry.first, retry.second) })
                else BrowseNotice(text)
            }
            if (trackProviderId != MusicProviders.APPLE && favoriteSources.isNotEmpty()) BrowseNotice(joinCjk("已在", favoriteSources.joinToString("、")) + "中喜欢")
            if (busy) BrowseNotice("正在处理…")
            if (choosing) {
                TextButton(onClick = { choosing = false }, enabled = !busy) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("返回") }
                Text("添加到歌单", color = BrowseInk, fontSize = 22.sp)
                if (writable.isEmpty()) BrowseNotice("暂无可编辑的歌单，可在资料库中新建")
                writable.forEach { target -> TextButton(onClick = { changePlaylist(target.id, add = true) }, enabled = !busy) { Text(target.name, color = BrowseInk) } }
            } else {
                val playback = player.displayedState
                if (!playback.isRoomPlayback || trackProviderId != MusicProviders.APPLE) {
                    if (playback.isRoomPlayback) {
                        TextButton(onClick = { if (player.enqueueRoomTrack(track)) onDismiss() else message = "无法加入房间队列" },
                            enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            contentPadding = PaddingValues(vertical = 8.dp)) {
                            Icon(Icons.Rounded.Add, null, tint = BrowseInk, modifier = Modifier.size(24.dp))
                            Spacer(Modifier.width(18.dp))
                            Text("加入房间队列", color = BrowseInk, modifier = Modifier.weight(1f))
                        }
                    }
                    TextButton(onClick = {
                        busy = true
                        scope.launch {
                            try {
                                if (player.queueNextSelection(track)) onDismiss() else message = "无法添加到播放队列"
                            } finally { busy = false }
                        }
                    }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp), contentPadding = PaddingValues(vertical = 8.dp)) { Icon(Icons.AutoMirrored.Rounded.PlaylistPlay, null, tint = BrowseInk, modifier = Modifier.size(24.dp)); Spacer(Modifier.width(18.dp)); Text("下一首播放", color = BrowseInk, fontSize = 18.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Normal, modifier = Modifier.weight(1f)) }
                }
                if (trackProviderId != MusicProviders.APPLE) {
                    TextButton(onClick = { choosing = true }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp), contentPadding = PaddingValues(vertical = 8.dp)) { PlaylistAddGlyph(BrowseInk, Modifier.size(24.dp)); Spacer(Modifier.width(18.dp)); Text("添加到歌单", color = BrowseInk, fontSize = 18.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Normal, modifier = Modifier.weight(1f)) }
                    TextButton(onClick = {
                        if (liked == null) message = "请先登录音乐账号"
                        else changeLike()
                    }, enabled = !busy && liked != null, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
                        HeartGlyph(filled = liked == true, color = when (liked) {
                            true -> Color(0xFFFF4D67)
                            false -> BrowseInk
                            null -> BrowseMuted
                        }, modifier = Modifier.size(24.dp))
                        Spacer(Modifier.width(18.dp))
                        Text(
                            when (liked) {
                                true -> "取消喜欢（$sourceLabel）"
                                false -> "喜欢"
                                null -> "加载中…"
                            },
                            color = if (liked == null) BrowseMuted else BrowseInk,
                            fontSize = 18.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Normal,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (liked == true) Text(joinCjk("仅在", sourceLabel) + "中取消，不影响其他平台", color = BrowseMuted, fontSize = 12.sp, modifier = Modifier.padding(start = 42.dp, bottom = 6.dp))
                }
                if (onNotInterested != null) {
                    TextButton(onClick = { onNotInterested(); onDismiss() }, enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
                        Icon(Icons.Rounded.RemoveCircleOutline, null, tint = BrowseInk, modifier = Modifier.size(24.dp))
                        Spacer(Modifier.width(18.dp))
                        Text("不感兴趣", color = BrowseInk, fontSize = 18.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Normal, modifier = Modifier.weight(1f))
                    }
                }
                if (unifiedPlaylistId != null && canRemove) {
                    HorizontalDivider(color = BrowseMuted.copy(alpha = 0.15f))
                    TextButton(onClick = { changePlaylist(unifiedPlaylistId, add = false) }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp), contentPadding = PaddingValues(vertical = 8.dp)) { Icon(Icons.Rounded.RemoveCircleOutline, null, tint = Color(0xFFFF7668)); Spacer(Modifier.width(18.dp)); Text("从歌单移除", color = Color(0xFFFF7668), fontSize = 18.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Normal, modifier = Modifier.weight(1f)) }
                }
            }
            FilledTonalButton(onClick = onDismiss, enabled = !busy, colors = ButtonDefaults.filledTonalButtonColors(containerColor = Color.White.copy(alpha = 0.06f), contentColor = BrowseInk), modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp).heightIn(min = 50.dp)) { Text("关闭", color = BrowseInk) }
        }
    }
}

/** Material 3 1.3 uses the device theme for its separate dialog window. */
@Composable
internal fun BrowseSheetSystemBars() {
    val view = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(view) {
        val window = (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
        window?.let {
            androidx.core.view.WindowCompat.getInsetsController(it, view).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }
        onDispose { }
    }
}
