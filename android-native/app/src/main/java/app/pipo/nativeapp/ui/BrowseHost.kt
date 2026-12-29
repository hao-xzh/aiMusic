package app.pipo.nativeapp.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import app.pipo.nativeapp.apple.MixedPlayback
import app.pipo.nativeapp.data.*
import app.pipo.nativeapp.data.library.LocalPlaylistCovers
import app.pipo.nativeapp.data.library.UnifiedLibraryState
import app.pipo.nativeapp.data.library.UnifiedPlaylist
import app.pipo.nativeapp.playback.PlayerViewModel
import app.pipo.nativeapp.playback.orchestrator.*
import kotlinx.coroutines.launch

internal class BrowseDetailList {
    val scroll = LazyListState()
    var query by mutableStateOf("")
}

internal class BrowseDetailRequest(
    val playlist: PipoPlaylist? = null,
    val unifiedId: String? = null,
    val cloud: Boolean = false,
    val cover: BrowseCoverSource? = null,
) {
    val list = BrowseDetailList()
}

private data class BrowseDetailPage(
    val request: BrowseDetailRequest,
    val playlist: PipoPlaylist?,
    val unified: UnifiedPlaylist?,
    val unifiedLibrary: UnifiedLibraryState,
    val revision: Int,
)

internal class BrowseSession(context: android.content.Context) {
    private val preferences = context.applicationContext.getSharedPreferences("pipo-native-browse", android.content.Context.MODE_PRIVATE)
    private var libraryGridState by mutableStateOf(preferences.getBoolean("library-grid", false))
    var accountId: Long? = null
    val homeScroll = LazyListState()
    val homeWall = HomeWallState()
    var librarySearchScroll = LazyListState()
    var searchOpen by mutableStateOf(false)
    var searchFocusPending by mutableStateOf(false)
    var libraryEntry by mutableIntStateOf(0)
    var playingPlaylistId by mutableStateOf<String?>(null)
    var libraryFilter by mutableStateOf("全部")
    var libraryGrid: Boolean
        get() = libraryGridState
        @android.annotation.SuppressLint("ApplySharedPref")
        set(value) {
            if (value == libraryGridState) return
            // Match local settings: persist before publishing, including an immediate app exit.
            preferences.edit().putBoolean("library-grid", value).commit()
            libraryGridState = value
        }
    var librarySort by mutableStateOf("最近更新")
    var tab by mutableStateOf(BrowseTab.Home)
    var detail by mutableStateOf<BrowseDetailRequest?>(null)
        private set
    var detailExitToHome by mutableStateOf(false)
        private set
    val playlist get() = detail?.playlist
    val unifiedPlaylistId get() = detail?.unifiedId
    val cloud get() = detail?.cloud == true
    var detailRevision by mutableStateOf(0)
    private var searchOrigin = BrowseTab.Library
    val baseTab get() = if (searchOpen) searchOrigin else tab

    fun select(value: BrowseTab) {
        if (value == BrowseTab.Home && baseTab == BrowseTab.Library) {
            homeWall.entry = HomeWallEntry(launch = false)
        }
        if (searchOpen && value != BrowseTab.Library) closeSearch()
        if (value == BrowseTab.Library && detail == null && !searchOpen) libraryEntry++
        // 退场期间再切换标签，也不要把已淡出的详情重新拉回歌单卡片。
        if (value == BrowseTab.Home) detailExitToHome = true
        tab = value
        closeDetail()
    }

    fun openSearch() {
        if (!searchOpen) {
            searchOrigin = tab
            tab = BrowseTab.Library
            closeDetail()
            librarySearchScroll = LazyListState()
            searchOpen = true
        }
        searchFocusPending = true
    }

    fun closeSearch() {
        if (searchOpen) tab = searchOrigin
        searchOpen = false
        searchFocusPending = false
    }
    fun openDetail(request: BrowseDetailRequest, showLibraryTab: Boolean = false) {
        detailExitToHome = false
        detail = request
        if (showLibraryTab) tab = BrowseTab.Library
    }

    fun closeDetail() { detail = null }
}

@Composable
internal fun BrowseHost(session: BrowseSession, model: BrowseViewModel, player: PlayerViewModel, onAccount: () -> Unit, onLogin: () -> Unit, onPlayer: () -> Unit, onAi: () -> Unit, onBindingVisibility: (Boolean) -> Unit, onLightSurfaceChanged: (Boolean) -> Unit) {
    val repository = PipoGraph.repository
    val musicCatalog = PipoGraph.music
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, model) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_START) model.ensureHome()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(session.baseTab) {
        if (session.baseTab == BrowseTab.Home) model.ensureHome()
        if (session.baseTab == BrowseTab.Library && !session.searchOpen) {
            try {
                if (musicCatalog.library.refresh()) PipoGraph.library.invalidate()
                PipoGraph.distillCoordinator.ensureMixed()
            }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { }
        }
    }
    LaunchedEffect(model.accountId) {
        if (session.accountId != model.accountId) {
            session.closeDetail()
            session.playingPlaylistId = null
            session.accountId = model.accountId
        }
    }
    val playlists by repository.playlists.collectAsState(initial = emptyList())
    val account by repository.account.collectAsState(initial = null)
    val cloudTracks by repository.cloudTracks.collectAsState(initial = emptyList())
    val qqConnection by musicCatalog.qqTransport.connection.collectAsState()
    val netEaseConnection by musicCatalog.provider(MusicProviders.NETEASE).connection.collectAsState()
    val accountsReady by musicCatalog.accountsReady.collectAsState()
    LaunchedEffect(accountsReady, netEaseConnection.account?.id, qqConnection.account?.id) {
        PipoGraph.distillCoordinator.ensureMixed()
    }
    val unifiedLibrary by musicCatalog.library.state.collectAsState()
    val app = LocalContext.current.applicationContext
    val covers = remember(unifiedLibrary.accountKey) { LocalPlaylistCovers(app, unifiedLibrary.accountKey) }
    val coverUrls by key(covers) { covers.urls.collectAsState() }
    LaunchedEffect(covers) { covers.load() }
    val detailPlaylist = playlists.firstOrNull { it.id == session.playlist?.id } ?: session.playlist
    val detailUnifiedPlaylistId = session.unifiedPlaylistId ?: detailPlaylist?.let { legacy ->
        unifiedLibrary.playlists.firstOrNull { unified ->
            unified.bindings.any { binding ->
                binding.providerId == MusicProviders.NETEASE && binding.remoteId == legacy.id.toString()
            }
        }?.id
    }
    var bindUnified by remember { mutableStateOf(false) }
    var actionTrack by remember { mutableStateOf<NativeTrack?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val restored by musicCatalog.initialAccountRestoreComplete.collectAsState()
    LaunchedEffect(restored, accountsReady) {
        if (accountsReady) return@LaunchedEffect
        if (!restored) {
            kotlinx.coroutines.delay(600L)
            snackbar.showSnackbar("正在恢复音乐账号，可以先浏览")
            return@LaunchedEffect
        }
        while (!musicCatalog.accountsReady.value) {
            val action = snackbar.showSnackbar(
                "部分音乐账号暂时无法恢复", actionLabel = "重试", duration = SnackbarDuration.Long,
            )
            if (action != SnackbarResult.ActionPerformed) break
            musicCatalog.refreshAccounts(onlyIfNeeded = true)
        }
    }
    val scope = rememberCoroutineScope()
    var savingCover by remember(covers) { mutableStateOf(false) }
    val animationsEnabled = (scope.coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) > 0f
    val wallVisible = LocalHomeWall.current != null
    val firstReveal = remember { Animatable(if (animationsEnabled && !wallVisible) 0f else 1f) }
    LaunchedEffect(Unit) {
        if (firstReveal.value < 1f) firstReveal.animateTo(1f, tween(BrowseTabMotionMs, easing = PageEase))
    }
    val tabRisePx = with(LocalDensity.current) { 12.dp.roundToPx() }
    val visible = LocalCoverTransitionVisible.current
    val searchMotion = rememberBrowseOverlayMotion(session.searchOpen, BrowseSearchMotionMs, BrowseSearchMotionMs)
    val detailMotion = rememberBrowseOverlayMotion(session.detail != null,
        if (session.detail?.cover != null) BrowseDetailEnterMs else 320,
        if (session.detailExitToHome) BrowseTabExitMs else BrowseDetailExitMs)
    val searchPage = retainBrowsePage(if (session.searchOpen) BrowseSearchPage(session.librarySearchScroll,
        model.query, model.results, model.submitted, model.searchLoading, model.searchHasMore, model.searchError) else null, searchMotion)
    val detailPage = retainBrowsePage(session.detail?.let { request ->
        BrowseDetailPage(request, detailPlaylist, unifiedLibrary.playlists.firstOrNull { it.id == request.unifiedId }, unifiedLibrary, session.detailRevision)
    }, detailMotion)
    val fadeDetailToHome = session.detailExitToHome && detailPage != null
    var homeLightSurface by remember { mutableStateOf(false) }
    var detailLightSurface by remember(detailPage?.request) { mutableStateOf(false) }
    // 切页时旧页面可能仍在退场。各自保存底色，只有当前页面能更新底栏。
    val tabSurface = LocalBrowseTabSurface.current
    val homeSurface = remember { mutableStateOf(BrowseBackground) }
    val detailSurface = remember(detailPage?.request) { mutableStateOf(BrowseBackground) }
    val activeSurface = when {
        session.detail != null -> detailSurface.value
        session.searchOpen -> BrowseBackground
        session.baseTab == BrowseTab.Home -> homeSurface.value
        else -> BrowseBackground
    }
    val lightSurface = when {
        detailPage != null -> detailLightSurface
        searchPage != null -> false
        session.baseTab == BrowseTab.Home -> homeLightSurface
        else -> false
    }
    SideEffect {
        onLightSurfaceChanged(lightSurface)
        tabSurface?.value = activeSurface
    }
    var baseCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null, referentialEqualityPolicy()) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val closeSearch = {
        keyboard?.hide()
        focusManager.clearFocus()
        session.closeSearch()
        model.editQuery("")
    }
    val closeDetail = {
        keyboard?.hide()
        focusManager.clearFocus()
        session.closeDetail()
    }
    val openSearch = { session.openSearch() }
    var manualLibraryRefreshing by remember { mutableStateOf(false) }
    val refreshUnified: () -> Unit = {
        if (!manualLibraryRefreshing) {
            manualLibraryRefreshing = true
            scope.launch {
                try {
                    if (musicCatalog.library.refresh(force = true)) PipoGraph.library.invalidate()
                    PipoGraph.distillCoordinator.ensureMixed(force = true)
                }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { snackbar.showSnackbar("刷新失败，请稍后重试") }
                finally { manualLibraryRefreshing = false }
            }
        }
    }
    val showBrowseError: (String) -> Unit = { message ->
        scope.launch { snackbar.showSnackbar(message) }
    }
    fun playTracks(
        tracks: List<NativeTrack>,
        tile: HomeWallTile? = null,
        playlistId: String? = session.unifiedPlaylistId,
        inline: Boolean = false,
    ) {
        if (tracks.isNotEmpty()) {
            val wall = session.homeWall
            val previous = player.displayedState.currentTrackId
            wall.clearSelection()
            if (tile != null) {
                wall.pending = tile
                wall.departing = tile
                wall.flight = HomeCoverFlight(tile)
            }
            fun ready() {
                if (tile != null) {
                    if (wall.pending !== tile) return
                    wall.pending = null
                }
                model.wallRotation.selectionAccepted(previous, tracks.first().id)
                session.playingPlaylistId = playlistId
                if (!inline) onPlayer()
            }
            fun failed(message: String) {
                if (tile != null && wall.pending !== tile) return
                if (tile != null) wall.clearSelection()
                showBrowseError(message)
            }
            val fromSearch = session.searchOpen && session.detail == null
            val home = session.tab == BrowseTab.Home && session.playlist == null && !session.cloud &&
                session.detail == null && !session.searchOpen
            fun submit() {
                val source = if (home) model.homeContinuousSource() else null
                if (!session.cloud && MixedPlayback.eligible(tracks) && !player.displayedState.isRoomPlayback) {
                    player.playMixedQueue(tracks, source, fromSearch, onReady = ::ready, onFailure = ::failed,
                        onSettled = {
                            // A superseding selection may cancel resolution without a success or error.
                            if (tile != null && wall.pending === tile) wall.clearSelection()
                        })
                } else {
                    val result = player.playBrowseQueue(tracks, source, fromSearch = fromSearch && tracks.size == 1)
                    if (result is QueueCommitResult.Success) ready() else failed("无法播放，请稍后重试")
                }
            }
            if (tile == null) {
                submit()
            } else {
                // Let Compose present the departing sleeve before any synchronous queue work.
                scope.launch {
                    repeat(2) { withFrameNanos { } }
                    if (wall.pending === tile) submit()
                }
            }
        }
    }
    val play: (List<NativeTrack>) -> Unit = { playTracks(it) }
    LaunchedEffect(bindUnified) { onBindingVisibility(bindUnified) }
    DisposableEffect(Unit) { onDispose { onBindingVisibility(false) } }
    Box(Modifier.fillMaxSize().clipToBounds()) {
        Box(Modifier.fillMaxSize().graphicsLayer {
            val top = if (detailMotion.progress > 0f) detailMotion else searchMotion
            translationX = if (top === detailMotion && detailPage?.request?.cover?.origin != null) 0f
                else -14.dp.toPx() * top.progress * top.swipeDirection
            alpha = if (detailMotion.progress == 1f || searchMotion.progress == 1f) 0f else 1f
        }.onGloballyPositioned { baseCoordinates = it }.browseContentReveal { firstReveal.value }) {
            AnimatedContent(session.baseTab, transitionSpec = {
                // 此时由上层详情直接淡到首页，底下的资料库无需再淡出一次。
                val exit = if (targetState == BrowseTab.Home && fadeDetailToHome) ExitTransition.None
                    else fadeOut(tween(BrowseTabExitMs, easing = PageEase))
                val enter = if (targetState == BrowseTab.Home && wallVisible) {
                    fadeIn(tween(210, delayMillis = 50, easing = PageEase))
                } else fadeIn(tween(BrowseTabMotionMs - 40, delayMillis = 40, easing = PageEase)) +
                    slideInVertically(tween(BrowseTabMotionMs, easing = PageEase)) { tabRisePx }
                enter togetherWith exit
            }, label = "Browse tabs") { tab ->
                val active = tab == session.baseTab && !session.searchOpen && session.detail == null
                Box(Modifier.fillMaxSize().browsePageInput(active)) {
                    CompositionLocalProvider(
                        LocalCoverTransitionVisible provides (visible && active),
                        LocalBrowseTabSurface provides if (tab == BrowseTab.Home) homeSurface else null,
                    ) {
                        when (tab) {
                            BrowseTab.Home -> HomeBrowseScreen(session, model, playlists, account != null, onAccount, openSearch,
                                { session.select(BrowseTab.Library) },
                                { session.openDetail(BrowseDetailRequest(playlist = it), showLibraryTab = true) },
                                { session.openDetail(BrowseDetailRequest(cloud = true), showLibraryTab = true) },
                                onLogin, play, { actionTrack = it }, isPlaying = player.displayedState.isPlaying,
                                onTilePlay = { tracks, tile -> playTracks(tracks, tile) },
                                onLightSurfaceChanged = { homeLightSurface = it })
                            BrowseTab.Library -> LibraryBrowseScreen(
                                session, model, account != null, qqConnection.account != null, cloudTracks.size,
                                unifiedLibrary, manualLibraryRefreshing, onAccount, openSearch,
                                coverUrls = coverUrls,
                                onCloud = { session.openDetail(BrowseDetailRequest(cloud = true)) },
                                onUnifiedPlaylist = { id, cover ->
                                    cover.origin = cover.boundsIn(baseCoordinates)
                                    session.openDetail(BrowseDetailRequest(unifiedId = id, cover = cover))
                                },
                                onPlay = { id, tracks -> playTracks(tracks, playlistId = id, inline = true) },
                                onToggle = player::toggle, onError = showBrowseError,
                                onRefreshUnified = refreshUnified, onLogin = onLogin,
                                currentTrack = player.displayedState.currentTrackId, isPlaying = player.displayedState.isPlaying,
                                active = active, animationsEnabled = animationsEnabled,
                            )
                        }
                    }
                }
            }
        }
        if (searchPage != null) {
            val active = session.searchOpen && session.detail == null
            Box(Modifier.fillMaxSize().browsePageInput(active)
                .browseSwipeBack(active && visible, animationsEnabled, searchMotion, closeSearch)
                .pageUnderlay(searchMotion)
                .graphicsLayer { pageTravel(searchMotion, 16.dp) }) {
                CompositionLocalProvider(LocalCoverTransitionVisible provides (visible && active)) {
                    SearchBrowseScreen(session, searchPage, model, active, onAccount, openSearch, closeSearch,
                        onAi, play, { actionTrack = it }, player.displayedState.isPlaying)
                }
            }
        }
        if (detailPage != null) {
            val active = session.detail === detailPage.request
            val source = detailPage.request.cover
            // 切首页只改变整页透明度。封面、标题和歌曲保持点击当下的尺寸与位置。
            val contentMotion = if (fadeDetailToHome) remember(detailPage.request) {
                BrowseOverlayMotion(true).apply { progress = detailMotion.progress }
            } else detailMotion
            val origin = when {
                !animationsEnabled -> null
                fadeDetailToHome -> source?.origin?.takeIf { contentMotion.progress < 1f }
                else -> source?.boundsIn(baseCoordinates) ?: source?.origin
            }
            val panel = if (origin != null) Modifier.libraryPanel(origin, contentMotion) else Modifier
            val travel = when {
                fadeDetailToHome -> Modifier.graphicsLayer {
                    alpha = (detailMotion.progress / contentMotion.progress.coerceAtLeast(.001f)).coerceIn(0f, 1f)
                }
                origin == null -> Modifier.pageUnderlay(detailMotion).graphicsLayer { pageTravel(detailMotion, 0.dp) }
                else -> Modifier
            }
            key(detailPage.request) {
                Box(Modifier.fillMaxSize().then(panel).browsePageInput(active)
                    .browseSwipeBack(active && visible, animationsEnabled, detailMotion, closeDetail)
                    .then(travel)) {
                    CompositionLocalProvider(LocalBrowseTabSurface provides detailSurface) {
                        if (detailPage.request.unifiedId != null) {
                            UnifiedPlaylistDetail(detailPage.unified, detailPage.unifiedLibrary, player.displayedState.currentTrackId,
                                closeDetail, play, { actionTrack = it }, active, contentMotion, source, origin,
                                localCover = coverUrls[detailPage.request.unifiedId],
                                coverBusy = savingCover,
                                onCoverError = showBrowseError,
                                onCoverChange = { id, image ->
                                    if (!savingCover && covers.accountKey == detailPage.unifiedLibrary.accountKey) {
                                        savingCover = true
                                        scope.launch {
                                            try {
                                                covers.update(id, image)
                                            } catch (e: kotlinx.coroutines.CancellationException) {
                                                throw e
                                            } catch (_: Exception) {
                                                showBrowseError(if (image == null) "恢复封面失败，请重试" else "无法保存封面，请重新选择图片")
                                            } finally {
                                                savingCover = false
                                            }
                                        }
                                    }
                                },
                                onBind = if (account != null && qqConnection.account != null) ({ bindUnified = true }) else null,
                                onLightSurfaceChanged = { detailLightSurface = it })
                        } else {
                            PlaylistBrowseDetail(detailPage.request.list, detailPage.playlist, detailPage.request.cloud, detailPage.revision,
                                player.displayedState.currentTrackId, closeDetail, play, { actionTrack = it }, active, contentMotion,
                                onLightSurfaceChanged = { detailLightSurface = it })
                        }
                    }
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = LocalBrowseBottomInset.current))
    }
    if (bindUnified) BindUnifiedPlaylistSheet(onDismiss = { bindUnified = false }, onBound = refreshUnified)
    actionTrack?.let { track ->
        TrackActionsSheet(track, detailUnifiedPlaylistId, player, { actionTrack = null }, { session.detailRevision++ },
            onNotInterested = if (session.tab == BrowseTab.Home && session.playlist == null && !session.cloud) {
                { model.dismissRecommendation(track) }
            } else null,
        )
    }
}
