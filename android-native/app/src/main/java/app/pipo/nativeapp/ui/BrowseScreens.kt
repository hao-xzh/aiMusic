package app.pipo.nativeapp.ui

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pipo.nativeapp.BuildConfig
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.PipoPlaylist
import coil.compose.AsyncImage

internal val BrowseBackground = Color(0xFF070B12)
internal val BrowseInk = Color(0xFFF3F5F7)
internal val BrowseMuted = Color(0xFF939DA8)
private const val HomeDefaultArtworkUrl = "file:///android_asset/artwork/login-music-classics-handdrawn.webp"

@Composable
internal fun BrowseBrand(onAccount: () -> Unit, onSearch: (() -> Unit)? = null, isPlaying: Boolean = false) {
    val colors = LocalBrowseCoverColors.current
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        PipoVinylLogo(Modifier.size(32.dp), isPlaying = isPlaying, animateOnAppear = true)
        Spacer(Modifier.width(10.dp))
        Text("PIPO", fontSize = 18.sp, fontWeight = FontWeight.Medium, letterSpacing = 3.sp,
            color = colors.toolbarInk, modifier = Modifier.weight(1f),
            style = LocalTextStyle.current.copy(shadow = colors.toolbarShadow))
        if (onSearch != null) PipoIconButton(
            onClick = onSearch,
            modifier = Modifier.browseToolbarButton(colors).semantics { contentDescription = "搜索" },
        ) { SearchIcon(colors.toolbarInk, Modifier.size(24.dp)) }
        PipoIconButton(
            onClick = onAccount,
            modifier = Modifier.browseToolbarButton(colors).semantics { contentDescription = "设置" },
        ) { Icon(Icons.Rounded.Settings, contentDescription = null, tint = colors.toolbarInk, modifier = Modifier.size(26.dp)) }
    }
}

@Composable
internal fun BrowseNotice(text: String, action: String? = null, onAction: () -> Unit = {}) {
    val colors = LocalBrowseCoverColors.current
    Column(Modifier.fillMaxWidth().padding(vertical = 14.dp)) {
        Text(text, color = colors.muted, fontSize = 14.sp)
        if (action != null) TextButton(onClick = onAction) { Text(action, color = colors.ink) }
    }
}

@Composable
internal fun BrowseArtwork(url: String?, modifier: Modifier = Modifier) {
    Box(modifier.clip(RoundedCornerShape(9.dp)).background(Color(0xFF14202C)), contentAlignment = Alignment.Center) {
        if (url.isNullOrBlank()) Icon(Icons.Rounded.MusicNote, null, tint = BrowseMuted)
        else AsyncImage(url, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

@Composable
internal fun BrowseTrackRow(
    track: NativeTrack,
    onPlay: () -> Unit,
    onMore: (() -> Unit)?,
    current: Boolean = false,
    showSource: Boolean = false,
    sourceFirst: Boolean = false,
    sourceIcon: String? = null,
) {
    val colors = LocalBrowseCoverColors.current
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).clickable(onClick = onPlay), verticalAlignment = Alignment.CenterVertically) {
        BrowseArtwork(track.artworkUrl, Modifier.size(46.dp))
        Column(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 6.dp)) {
            Text(track.title, color = if (current) colors.accent else colors.ink, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sourceIcon != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (track.artist.isNotBlank()) {
                        Text(track.artist, color = colors.muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false))
                        Spacer(Modifier.width(6.dp))
                    }
                    PlaylistSourceIcon(sourceIcon, colors.muted, 13.dp)
                }
            } else {
                val details = remember(track, showSource, sourceFirst) {
                    val source = if (showSource) track.musicSource?.providerId?.let(MusicProviders::label) else null
                    when {
                        source.isNullOrBlank() -> track.artist
                        track.artist.isBlank() -> source
                        sourceFirst -> "$source · ${track.artist}"
                        else -> "${track.artist} · $source"
                    }
                }
                Text(
                    details,
                    color = colors.muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (onMore != null) {
            IconButton(onClick = onMore) { Icon(Icons.Rounded.MoreHoriz, "${track.title}的歌曲操作", tint = colors.muted) }
        }
    }
}

@Composable
internal fun BrowsePlaylistRow(playlist: PipoPlaylist, onOpen: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 62.dp).clickable(onClick = onOpen), verticalAlignment = Alignment.CenterVertically) {
        BrowseArtwork(playlist.coverUrl, Modifier.size(48.dp))
        Column(Modifier.weight(1f).padding(horizontal = 14.dp, vertical = 6.dp)) {
            Text(playlist.name, color = BrowseInk, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${playlist.trackCount} 首", color = BrowseMuted, fontSize = 13.sp)
        }
        Icon(Icons.Rounded.ChevronRight, "打开歌单", tint = BrowseMuted)
    }
}

@Composable
internal fun HomeBrowseScreen(
    session: BrowseSession, model: BrowseViewModel, playlists: List<PipoPlaylist>, signedIn: Boolean,
    onAccount: () -> Unit, onSearch: () -> Unit, onLibrary: () -> Unit,
    onPlaylist: (PipoPlaylist) -> Unit, onCloud: () -> Unit, onLogin: () -> Unit,
    onPlay: (List<NativeTrack>) -> Unit, onMore: (NativeTrack) -> Unit,
    isPlaying: Boolean = false,
    onTilePlay: (List<NativeTrack>, HomeWallTile) -> Unit,
    onLightSurfaceChanged: (Boolean) -> Unit,
) {
    val tracks = model.recommendations
    val configuration = LocalConfiguration.current
    val portrait = configuration.orientation == Configuration.ORIENTATION_PORTRAIT
    if (portrait) {
        val wall = LocalHomeWall.current ?: return
        HomeWallControls(wall, model, isPlaying, signedIn, onAccount, onSearch, onLogin, onPlay, onTilePlay,
            onMore, onLightSurfaceChanged)
        return
    }
    val cover = tracks.firstOrNull()?.artworkUrl?.takeIf { it.isNotBlank() }
        ?: playlists.firstOrNull { !it.coverUrl.isNullOrBlank() }?.coverUrl
        ?: HomeDefaultArtworkUrl
    PlaylistDetailBackdrop(cover, true, 390.dp, 0f, fallbackCoverUrl = HomeDefaultArtworkUrl,
        adaptiveScroll = session.homeScroll, onLightSurfaceChanged = onLightSurfaceChanged) {
        val colors = LocalBrowseCoverColors.current
        LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), state = session.homeScroll,
            contentPadding = PaddingValues(start = 22.dp, end = 22.dp, bottom = 20.dp + LocalBrowseBottomInset.current)) {
            item {
                BrowseBrand(onAccount, onSearch, isPlaying = isPlaying)
                Spacer(Modifier.height((configuration.screenHeightDp.dp * .17f).coerceIn(84.dp, 148.dp)))
                val caption = model.homeCaption.ifBlank {
                    when {
                        model.homeLoading && tracks.isNotEmpty() -> "正在为你发现新的歌…"
                        tracks.isNotEmpty() -> "根据你的口味挑选"
                        model.homeLoading -> "正在探索你会喜欢的歌…"
                        else -> "暂无推荐"
                    }
                }
                val compact = caption.length > 24 || configuration.screenWidthDp < 360
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(caption, color = colors.titleInk, fontSize = if (compact) 22.sp else 26.sp,
                        lineHeight = if (compact) 30.sp else 34.sp, fontWeight = FontWeight.Bold,
                        style = LocalTextStyle.current.copy(shadow = colors.titleShadow, lineBreak = LineBreak.Heading),
                        modifier = Modifier.weight(1f).padding(end = 14.dp))
                    FilledIconButton(
                        onClick = { onPlay(tracks) },
                        enabled = tracks.isNotEmpty(),
                        modifier = Modifier.size(58.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = colors.ink,
                            contentColor = colors.onInk,
                            disabledContainerColor = colors.disabledContainer,
                            disabledContentColor = colors.disabledInk,
                        ),
                    ) {
                        Icon(Icons.Rounded.PlayArrow, "播放本批推荐", Modifier.size(36.dp))
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp).heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("为你推荐", color = colors.muted, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f))
                    if (model.homeLoading || model.homeAppending) {
                        Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(14.dp), color = colors.muted, strokeWidth = 1.5.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("探索中…", color = colors.muted, fontSize = 14.sp)
                        }
                    } else if (model.homeError == null) {
                        TextButton(onClick = model::refreshHome, contentPadding = PaddingValues(vertical = 8.dp)) {
                            Text(if (model.recommendations.isEmpty()) "获取推荐" else "换一批", color = colors.muted)
                            Spacer(Modifier.width(6.dp))
                            Text("✦", color = colors.muted, fontSize = 14.sp)
                        }
                    }
                }
                if (!model.homeLoading) model.homeError?.let { BrowseNotice(it, "重试", model::refreshHome) }
                if (model.recommendations.isEmpty() && !model.homeLoading && model.homeError == null && model.homeMessage.isNotBlank()) {
                    BrowseNotice(model.homeMessage)
                }
                model.dismissedTrack?.let { BrowseNotice("已将《${it.title}》标记为不感兴趣", "撤销", model::undoDismissal) }
            }
            if (model.recommendations.isEmpty() && !model.homeLoading && model.homeError == null) {
                item {
                    Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                        PipoEmptyArtwork(EmptyArtworkKind.Home)
                    }
                }
            }
            items(tracks, key = { it.id }) { track ->
                Column(Modifier.padding(bottom = 10.dp)) {
                    BrowseTrackRow(track, {
                        val index = tracks.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
                        onPlay(tracks.drop(index) + tracks.take(index))
                    }, { onMore(track) })
                }
            }
            item {
                if (!signedIn) BrowseNotice("登录音乐账号后，推荐会参考你的歌单和喜欢的歌曲", "登录", onLogin)
            }
        }
    }
}

internal data class BrowseSearchPage(
    val scroll: LazyListState,
    val query: String,
    val results: List<NativeTrack>,
    val submitted: Boolean,
    val loading: Boolean,
    val hasMore: Boolean,
    val error: String?,
)

internal fun openAppleMusicTest(context: android.content.Context) {
    context.startActivity(
        android.content.Intent("app.pipo.nativeapp.action.APPLE_MUSIC_TEST")
            .setClassName(context.packageName, "app.pipo.nativeapp.apple.AppleMusicActivity"),
    )
}

@Composable
internal fun SearchBrowseScreen(
    session: BrowseSession,
    page: BrowseSearchPage,
    model: BrowseViewModel,
    active: Boolean,
    onAccount: () -> Unit,
    onSearch: () -> Unit,
    onClose: () -> Unit,
    onAi: () -> Unit,
    onPlay: (List<NativeTrack>) -> Unit,
    onMore: (NativeTrack) -> Unit,
    isPlaying: Boolean,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val requester = remember { androidx.compose.ui.focus.FocusRequester() }
    var fieldFocused by remember { mutableStateOf(false) }
    LaunchedEffect(active) {
        if (!active && fieldFocused) {
            keyboard?.hide()
            focusManager.clearFocus()
        }
    }
    val submit: () -> Unit = {
        if (active) {
            model.search()
            keyboard?.hide()
            focusManager.clearFocus()
        }
    }
    val queueTracks = remember(page.results) { page.results.distinctBy { it.sourceKey } }
    LazyColumn(
        Modifier.fillMaxSize().background(BrowseBackground).statusBarsPadding(),
        state = page.scroll,
        contentPadding = PaddingValues(start = 22.dp, end = 22.dp, bottom = 20.dp + LocalBrowseBottomInset.current),
    ) {
        item {
            BrowseBrand(onAccount, onSearch, isPlaying = isPlaying)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("资料库", color = BrowseInk, fontSize = 36.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onClick = onClose) { Text("取消", color = BrowseMuted) }
            }
            LaunchedEffect(active, session.searchFocusPending) {
                if (active && session.searchFocusPending) {
                    requester.requestFocus()
                    session.searchFocusPending = false
                }
            }
            Spacer(Modifier.height(14.dp))
            BrowseSearchField(page.query, { if (active) model.editQuery(it) }, "搜索歌曲、歌手", submit,
                modifier = Modifier.focusRequester(requester).onFocusChanged { fieldFocused = it.isFocused })
            Column {
                if (page.loading && page.results.isEmpty()) BrowseNotice("正在搜索…")
                if (!page.submitted) {
                    TextButton(onClick = { keyboard?.hide(); focusManager.clearFocus(); onAi() }) {
                        Text("不知道听什么？让 Pipo 帮你选", color = BrowseMuted, fontSize = 13.sp)
                    }
                } else if (!page.loading && !page.hasMore && page.error == null && page.results.isEmpty()) {
                    BrowseNotice("没有找到相关歌曲，换个关键词试试")
                    Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                        PipoEmptyArtwork(EmptyArtworkKind.Search)
                    }
                }
                if (page.results.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("歌曲", color = BrowseMuted, modifier = Modifier.weight(1f))
                        TextButton(onClick = { onPlay(queueTracks) }) { Text("播放全部", color = BrowseInk) }
                    }
                }
            }
        }
        items(page.results, key = { it.sourceKey }) { track ->
            BrowseTrackRow(
                track,
                onPlay = { onPlay(listOf(track)) },
                onMore = { onMore(track) },
                showSource = true,
                sourceFirst = BuildConfig.THREE_CHANNELS,
            )
        }
        item {
            Column {
                if (page.loading && page.results.isNotEmpty()) {
                    BrowseNotice(if (BuildConfig.THREE_CHANNELS) "正在搜索…" else "正在加载更多…")
                }
                if (!page.loading) {
                    page.error?.let { BrowseNotice(it, "重试", model::retrySearch) }
                    if (page.hasMore) TextButton(onClick = model::loadMoreSearch) {
                        Text("加载更多", color = BrowseInk)
                    }
                }
            }
        }
    }
}
