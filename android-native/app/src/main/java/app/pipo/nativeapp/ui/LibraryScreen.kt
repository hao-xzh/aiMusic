package app.pipo.nativeapp.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import app.pipo.nativeapp.R
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.library.UnifiedLibraryState
import app.pipo.nativeapp.data.library.UnifiedPlaylist
import app.pipo.nativeapp.data.userMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal fun playlistSourceIcon(provider: String) = when (provider) {
    MusicProviders.NETEASE -> R.drawable.ic_source_netease
    MusicProviders.QQ -> R.drawable.ic_source_qq_music
    MusicProviders.APPLE -> R.drawable.ic_source_apple_music
    else -> null
}

@Composable
internal fun PlaylistSourceIcon(id: String, tint: Color, size: Dp) {
    playlistSourceIcon(id)?.let { res ->
        Icon(painterResource(res), MusicProviders.fullLabel(id), Modifier.size(size), tint = tint)
    }
}

@Composable
internal fun PlaylistSourceIcons(providers: List<String>, tint: Color, size: Dp) {
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        providers.forEach { id -> PlaylistSourceIcon(id, tint, size) }
    }
}

private enum class LibraryFilter(val label: String, val provider: String? = null) {
    All("全部"), Netease("网易云", MusicProviders.NETEASE), QQ("QQ 音乐", MusicProviders.QQ), Cloud("云盘"),
}

@Composable
private fun LibraryToolbar(session: BrowseSession, onSearch: () -> Unit, onAccount: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 13.dp).height(56.dp)) {
        val spacing = ((maxWidth - 264.dp) / 4).coerceIn(0.dp, 11.dp)
        Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            LibraryFilter.entries.forEach { entry ->
                val selectedTab = session.libraryFilter == entry.label
                val color by animateColorAsState(if (selectedTab) BrowseInk else BrowseMuted, tween(220), label = "sourceTint")
                val selection = animateFloatAsState(if (selectedTab) 1f else 0f, tween(240, easing = PageEase), label = "sourceLine")
                Box(
                    Modifier.fillMaxHeight().semantics {
                        selected = selectedTab
                        contentDescription = entry.label
                    }.clickable { session.libraryFilter = entry.label }
                        .padding(start = if (entry == LibraryFilter.All) 0.dp else spacing / 2,
                            end = if (entry == LibraryFilter.Cloud) 0.dp else spacing / 2)
                        .width(44.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    when (entry) {
                        LibraryFilter.All -> ListIcon(color, Modifier.size(26.dp))
                        LibraryFilter.Cloud -> Icon(Icons.Rounded.Cloud, null, Modifier.size(26.dp), tint = color)
                        else -> Icon(painterResource(requireNotNull(playlistSourceIcon(requireNotNull(entry.provider)))),
                            null, Modifier.size(24.dp), tint = color)
                    }
                    Box(Modifier.align(Alignment.BottomCenter).width(21.dp).height(2.5.dp)
                        .graphicsLayer { scaleX = selection.value }.background(color, RoundedCornerShape(2.dp)))
                }
            }
            Spacer(Modifier.weight(1f))
            PipoIconButton(onSearch, Modifier.width(44.dp).semantics { contentDescription = "搜索" }) {
                SearchIcon(BrowseInk, Modifier.size(25.dp))
            }
            PipoIconButton(onAccount, Modifier.width(44.dp)) {
                Icon(Icons.Rounded.Settings, "设置", tint = BrowseInk, modifier = Modifier.size(23.dp))
            }
        }
    }
}

private val ShelfPadding = 11.dp

@Composable
private fun LibrarySources(filter: LibraryFilter, content: @Composable (LibraryFilter, Dp) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = (maxWidth - ShelfPadding * 2).coerceAtLeast(0.dp)
        // 快速切回尚未退场的平台时，当前列表始终在最上层接收点击。
        LibraryFilter.entries.forEach { source ->
            val selected = source == filter
            AnimatedVisibility(
                visible = selected,
                modifier = Modifier.zIndex(if (selected) 1f else 0f),
                enter = fadeIn(tween(180, easing = PageEase)),
                exit = fadeOut(tween(125, easing = PageEase)),
            ) { content(source, width) }
        }
    }
}

private val EntryEase = CubicBezierEasing(.25f, .67f, .23f, 1f)

// 仅在资料库进入时启动一个时钟。后续滚动、条目回收及从详情返回均不重播。
private fun Modifier.shelfArrival(
    list: LazyListState, key: String, index: Int, clock: Animatable<Float, *>,
): Modifier = graphicsLayer {
    val ms = clock.value
    if (ms < 620f && index < 15) {
        val layout = list.layoutInfo
        val top = layout.visibleItemsInfo.firstOrNull { it.key == key }?.offset ?: 0
        val p = EntryEase.transform(((ms - index.coerceAtMost(8) * 33f) / 350f).coerceIn(0f, 1f))
        translationY = (layout.viewportEndOffset - top).coerceAtLeast(0) * (1f - p)
        alpha = (p * 5).coerceAtMost(1f)
    } else {
        translationY = 0f
        alpha = 1f
    }
}

// 观察布局时不占用滚动。否则 LazyColumn 会把下一次点击当作停止滚动的手势。
private suspend fun LazyListState.revealSleeve(key: String) {
    withTimeoutOrNull(SleeveExpansionMs + 80L) {
        snapshotFlow {
            if (isScrollInProgress) return@snapshotFlow null
            val layout = layoutInfo
            val row = layout.visibleItemsInfo.firstOrNull { it.key == key } ?: return@snapshotFlow null
            val space = layout.viewportEndOffset - layout.afterContentPadding
            when {
                row.offset < 0 -> row.offset
                row.offset + row.size > space -> minOf(row.offset, row.offset + row.size - space)
                else -> 0
            }
        }.takeWhile { it != null }.collect { delta ->
            if (delta != null && delta != 0) scrollBy(delta.toFloat())
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryBrowseScreen(
    session: BrowseSession,
    model: BrowseViewModel,
    signedIn: Boolean,
    qqSignedIn: Boolean,
    cloudCount: Int,
    unifiedLibrary: UnifiedLibraryState,
    manualLibraryRefreshing: Boolean,
    onAccount: () -> Unit,
    onSearch: () -> Unit,
    coverUrls: Map<String, String>,
    onCloud: () -> Unit,
    onUnifiedPlaylist: (String, BrowseCoverSource) -> Unit,
    onPlay: (String, List<NativeTrack>) -> Unit,
    onToggle: () -> Unit,
    onError: (String) -> Unit,
    onRefreshUnified: () -> Unit,
    onLogin: () -> Unit,
    currentTrack: String?,
    isPlaying: Boolean,
    active: Boolean,
    animationsEnabled: Boolean,
) {
    val filter = LibraryFilter.entries.firstOrNull { it.label == session.libraryFilter } ?: LibraryFilter.All
    val clock = remember(session.libraryEntry) { Animatable(if (animationsEnabled && active) 0f else 620f) }
    val ready = unifiedLibrary.playlists.isNotEmpty() || filter == LibraryFilter.Cloud
    LaunchedEffect(clock, ready) {
        if (ready && clock.value == 0f) clock.animateTo(620f, tween(620, easing = LinearEasing))
        else if (clock.value > 0f) clock.snapTo(620f)
    }
    PullToRefreshBox(
        isRefreshing = if (filter == LibraryFilter.Cloud) model.cloudLoading else manualLibraryRefreshing,
        onRefresh = {
            if (active) {
                if (filter == LibraryFilter.Cloud) model.refreshCloud() else onRefreshUnified()
            }
        },
        modifier = Modifier.fillMaxSize().background(BrowseBackground).statusBarsPadding(),
    ) {
        Column(Modifier.fillMaxSize()) {
            LibraryToolbar(session, onSearch, onAccount)
            key(session.libraryEntry, unifiedLibrary.accountKey) {
                LibrarySources(filter) { source, shelfWidth ->
                    val enabled = active && filter == source
                    val scroll = rememberLazyListState()
                    val scope = rememberCoroutineScope()
                    val playlists = remember(unifiedLibrary.playlists, source) {
                        unifiedLibrary.playlists.filter { playlist ->
                            source.provider == null || playlist.bindings.any { it.providerId == source.provider }
                        }
                    }
                    val firstId = playlists.firstOrNull()?.id
                    var selectedId by remember { mutableStateOf(firstId) }
                    var collapsed by remember { mutableStateOf(false) }
                    var revealKey by remember { mutableStateOf<String?>(null) }
                    LaunchedEffect(enabled, scroll) {
                        if (!enabled) {
                            revealKey = null
                            return@LaunchedEffect
                        }
                        snapshotFlow { revealKey }.collectLatest { key ->
                            if (key != null) scroll.revealSleeve(key)
                        }
                    }
                    // 仅在歌单数据变化时校正选中项，点击时不扫描歌单或重建整列。
                    LaunchedEffect(playlists) {
                        if (playlists.none { it.id == selectedId }) {
                            selectedId = firstId
                            revealKey = null
                        }
                    }
                    val current = remember(session.playingPlaylistId, currentTrack, playlists) {
                        playlists.firstOrNull { it.id == session.playingPlaylistId && it.tracks.any { t -> t.id == currentTrack } }?.id
                    }
                    var pending by remember { mutableStateOf<Job?>(null) }
                    LaunchedEffect(enabled) { if (!enabled) pending?.cancel() }
                    fun playPlaylist(playlist: UnifiedPlaylist) {
                        pending?.cancel()
                        if (current == playlist.id) { onToggle(); return }
                        if (playlist.tracks.isNotEmpty()) { onPlay(playlist.id, playlist.tracks); return }
                        pending = scope.launch {
                            val library = PipoGraph.music.library
                            try {
                                library.sync(playlist.id)
                                val latest = library.state.value
                                if (latest.accountKey != unifiedLibrary.accountKey) return@launch
                                val tracks = latest.playlists.firstOrNull { it.id == playlist.id }?.tracks.orEmpty()
                                if (tracks.isNotEmpty()) onPlay(playlist.id, tracks)
                                else onError(latest.playlistErrors[playlist.id]?.firstOrNull() ?: "暂无歌曲")
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { onError(e.userMessage("歌曲加载失败，请稍后重试")) }
                        }
                    }
                    LazyColumn(
                        Modifier.fillMaxSize().browsePageInput(enabled),
                        state = scroll, horizontalAlignment = Alignment.Start,
                        contentPadding = PaddingValues(start = ShelfPadding, end = ShelfPadding, bottom = 8.dp + LocalBrowseBottomInset.current),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (source == LibraryFilter.Cloud) {
                            item {
                                if (!signedIn) BrowseNotice("登录网易云音乐后查看云盘", "登录", onLogin)
                                else {
                                    model.cloudError?.let { BrowseNotice(it, "重试", model::refreshCloud) }
                                    Row(Modifier.fillMaxWidth(.95f).clickable(onClick = onCloud).padding(vertical = 14.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Rounded.Cloud, null, tint = BrowseMuted, modifier = Modifier.size(46.dp))
                                        Column(Modifier.weight(1f).padding(start = 14.dp)) {
                                            Text("我的云盘", color = BrowseInk)
                                            Text(if (cloudCount > 0) "$cloudCount 首" else "网易云音乐云盘", color = BrowseMuted, fontSize = 13.sp)
                                        }
                                        Icon(Icons.Rounded.ChevronRight, null, tint = BrowseMuted)
                                    }
                                }
                            }
                        } else {
                            libraryNotices(unifiedLibrary, source.provider, playlists.isEmpty(),
                                signedIn, qqSignedIn, onRefreshUnified, onLogin)
                            itemsIndexed(playlists, key = { _, p -> "library-playlist:${p.id}" },
                                contentType = { _, _ -> "library-playlist" }) { index, playlist ->
                                val key = "library-playlist:${playlist.id}"
                                val expanded by remember(playlist.id, firstId) {
                                    derivedStateOf { !collapsed && (selectedId ?: firstId) == playlist.id }
                                }
                                LibrarySleeve(
                                    playlist, !unifiedLibrary.playlistErrors[playlist.id].isNullOrEmpty(),
                                    localCover = coverUrls[playlist.id],
                                    shelfWidth = shelfWidth,
                                    expanded = expanded, playing = isPlaying && current == playlist.id,
                                    onExpand = {
                                        pending?.cancel()
                                        selectedId = playlist.id
                                        collapsed = false
                                        revealKey = key
                                    },
                                    onCollapse = { pending?.cancel(); revealKey = null; collapsed = true },
                                    onOpen = { onUnifiedPlaylist(playlist.id, it) },
                                    onPlay = { playPlaylist(playlist) },
                                    modifier = Modifier.shelfArrival(scroll, key, index, clock),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.libraryNotices(
    state: UnifiedLibraryState,
    sourceFilter: String?,
    empty: Boolean,
    neteaseConnected: Boolean,
    qqConnected: Boolean,
    onRefresh: () -> Unit,
    onLogin: () -> Unit,
) {
    val notices = state.errors.filter { (key, _) ->
        sourceFilter == null || key == sourceFilter || key in setOf("automatic", "library") || state.playlists.any { playlist ->
            playlist.bindings.any { binding -> binding.key == key && binding.providerId == sourceFilter }
        }
    }
    notices.forEach { (key, _) ->
        val provider = state.playlists.asSequence().flatMap { it.bindings.asSequence() }
            .firstOrNull { it.key == key }?.providerId ?: key
        item(key = "library-notice:$key", contentType = "library-notice") {
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (provider in setOf("automatic", "library")) "资料库同步失败" else MusicProviders.fullLabel(provider) + "歌单同步失败", color = BrowseMuted, fontSize = 13.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = onRefresh, enabled = !state.syncing) { Text("重试") }
            }
        }
    }
    if (empty && !state.syncing && notices.isEmpty()) {
        val connected = when (sourceFilter) {
            MusicProviders.NETEASE -> neteaseConnected
            MusicProviders.QQ -> qqConnected
            else -> neteaseConnected || qqConnected
        }
        item(key = "library-empty", contentType = "library-notice") {
            Column {
                if (connected) BrowseNotice("暂无歌单")
                else BrowseNotice("登录音乐账号后查看歌单", "登录", onLogin)
                Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                    PipoEmptyArtwork(EmptyArtworkKind.Library)
                }
            }
        }
    }
}
