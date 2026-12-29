package app.pipo.nativeapp.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.os.Build
import android.view.OrientationEventListener
import android.content.res.Configuration
import androidx.compose.foundation.layout.size
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.zIndex
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pipo.nativeapp.BuildConfig
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.AiCaptionBus
import app.pipo.nativeapp.data.AiPetCommandBus
import app.pipo.nativeapp.data.BehaviorType
import app.pipo.nativeapp.data.ContinuousQueueSource
import app.pipo.nativeapp.data.LyricTiming
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.NativeSettings
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoLyricRole
import app.pipo.nativeapp.data.PetPersona
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.updateSettings
import app.pipo.nativeapp.data.agent.domain.ActionExecutionResult
import app.pipo.nativeapp.data.agent.domain.AgentTurnInput
import app.pipo.nativeapp.data.agent.domain.AgentUiCard
import app.pipo.nativeapp.data.agent.domain.MusicGoal
import app.pipo.nativeapp.data.agent.domain.PlayMode
import app.pipo.nativeapp.data.agent.domain.TrackRequirement
import app.pipo.nativeapp.data.agent.execute.AgentActionExecutor
import app.pipo.nativeapp.data.agent.execute.FavoriteRouting
import app.pipo.nativeapp.data.agent.memory.AgentLedgerStore
import app.pipo.nativeapp.data.agent.runtime.AgentRuntime
import app.pipo.nativeapp.playback.PlayerUiState
import app.pipo.nativeapp.playback.PlayerViewModel
import app.pipo.nativeapp.playback.PlayerLyricPlaybackPositionProvider
import app.pipo.nativeapp.playback.orchestrator.AgentQueueRequest
import app.pipo.nativeapp.playback.orchestrator.QueueCommitResult
import app.pipo.nativeapp.playback.orchestrator.QueueOperation
import app.pipo.nativeapp.runtime.AppForeground
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 应用根 —— 镜像 src/app/layout.tsx + page.tsx 的根组合。
 *
 * 关键：immersive 进出动画用 coverProgress (0=compact, 1=immersive) 同时驱动：
 *   - ImmersiveLyrics 的标题 / 歌词 fade
 *   - PlayerScreen 的 compact 封面 / nav 图标 hide
 */
@Composable
fun PipoNativeApp(
    lyricSandbox: Boolean = false,
    lyricSandboxPositionMs: Long = 0L,
    lyricSandboxPlaying: Boolean = true,
    lyricSandboxProbe: Boolean = false,
    playerRequest: Int = 0,
) {
    val pipoColors = darkColorScheme(
        background = PipoColors.Bg0,
        surface = PipoColors.Bg1,
        primary = PipoColors.Accent,
        secondary = PipoColors.Blue,
        tertiary = PipoColors.Gold,
        onBackground = PipoColors.Ink,
        onSurface = PipoColors.Ink,
        onPrimary = Color(0xFF062014),
    )
    MaterialTheme(colorScheme = pipoColors) {
        if (lyricSandbox) {
            LyricSandboxScreen(
                initialPositionMs = lyricSandboxPositionMs,
                isPlaying = lyricSandboxPlaying,
                probeEnabled = lyricSandboxProbe,
            )
            return@MaterialTheme
        }
        val musicAccount by PipoGraph.repository.account.collectAsState()
        val qqConnection by PipoGraph.music.qqTransport.connection.collectAsState()
        val accountRestoreComplete by PipoGraph.music.initialAccountRestoreComplete.collectAsState()
        val hasMusicAccount = musicAccount != null || qqConnection.account != null
        var welcomeDismissed by rememberSaveable { mutableStateOf(false) }
        var route by remember {
            mutableStateOf(when {
                hasMusicAccount || welcomeDismissed -> Route.Browse
                !accountRestoreComplete -> Route.RestoringAccount
                PipoGraph.music.accountsReady.value -> Route.Welcome
                else -> Route.Browse
            })
        }
        var immersive by remember { mutableStateOf(false) }
        val viewModel: PlayerViewModel = viewModel()
        val playerState = viewModel.displayedState
        val browseModel: BrowseViewModel = viewModel()
        val browseContext = LocalContext.current.applicationContext
        val browseSession = remember(browseContext) { BrowseSession(browseContext) }
        val playerMotion = remember { PlayerExpansionMotion() }
        LaunchedEffect(viewModel, browseModel) {
            snapshotFlow { WallPlayback(viewModel.displayedState) }.collect { browseModel.wallRotation.playback(it) }
        }
        val homeFlight = browseSession.homeWall.flight
        LaunchedEffect(route) {
            if (route != Route.Player) browseSession.homeWall.clearSelection()
        }
        var browseLightSurface by remember { mutableStateOf(false) }
        var tabBarLight by remember(route) { mutableStateOf(false) }
        var queueOpen by remember { mutableStateOf(false) }
        var visibleBackground by remember(queueOpen, LocalConfiguration.current.orientation) { mutableFloatStateOf(1f) }
        var bindingSheetOpen by remember { mutableStateOf(false) }
        var backStack by remember { mutableStateOf<List<Route>>(emptyList()) }
        var playerOrigin by remember { mutableStateOf(Route.Browse) }
        var miniPlayerBounds by remember { mutableStateOf(Rect.Zero) }
        var miniDockHeight by remember { mutableStateOf(0.dp) }
        val browseDensity = androidx.compose.ui.platform.LocalDensity.current
        val navigate: (Route) -> Unit = { destination ->
            if (destination != route) { backStack = backStack + route; route = destination }
        }
        val openSettings: () -> Unit = { navigate(Route.Settings) }
        val openLogin: () -> Unit = { navigate(Route.Login) }
        val openPlayer: () -> Unit = {
            if (route != Route.Player) {
                val existingPlayer = backStack.indexOfLast { it == Route.Player }
                if (existingPlayer >= 0) {
                    backStack = backStack.take(existingPlayer)
                    route = Route.Player
                } else {
                    playerOrigin = route
                    navigate(Route.Player)
                }
            }
        }
        LaunchedEffect(playerRequest) {
            if (playerRequest > 0 && app.pipo.nativeapp.apple.AppleNowPlaying.active.value != null) {
                queueOpen = false
                openPlayer()
            }
        }
        val goBack: () -> Unit = {
            route = backStack.lastOrNull() ?: Route.Browse
            backStack = backStack.dropLast(1)
        }
        var previouslySignedIn by remember { mutableStateOf(hasMusicAccount) }
        LaunchedEffect(hasMusicAccount, accountRestoreComplete) {
            // Provider flows can reach Compose on different frames. Read the committed
            // account snapshot before routing on restoration completion.
            val signedIn = PipoGraph.repository.account.value != null ||
                PipoGraph.music.qqTransport.connection.value.account != null
            if (signedIn) {
                // Restoration and either provider's successful login use the same account truth.
                if (route == Route.RestoringAccount || route == Route.Welcome ||
                    (route == Route.Login && Route.Welcome in backStack)) {
                    backStack = emptyList()
                    route = Route.Browse
                }
            } else if (previouslySignedIn) {
                welcomeDismissed = false
                queueOpen = false
                bindingSheetOpen = false
                immersive = false
                backStack = emptyList()
                route = Route.Welcome
            } else if (route == Route.RestoringAccount && accountRestoreComplete) {
                // A failed restore does not establish logout. Keep browsing available
                // while the existing account refresh path can retry.
                route = if (PipoGraph.music.accountsReady.value) Route.Welcome else Route.Browse
            }
            previouslySignedIn = signedIn
        }
        if (route == Route.RestoringAccount) {
            // 慢网时先让用户操作上次的队列。仅放开浏览，不提前判定已退出登录。
            LaunchedEffect(Unit) {
                delay(1_200L)
                if (route == Route.RestoringAccount && !PipoGraph.music.initialAccountRestoreComplete.value) {
                    route = Route.Browse
                }
            }
            Box(Modifier.fillMaxSize().background(BrowseBackground), contentAlignment = Alignment.Center) {
                PipoVinylLogo(Modifier.size(96.dp))
            }
            return@MaterialTheme
        }
        val settings by PipoGraph.repository.settings.collectAsState(initial = NativeSettings())
        val scope = rememberCoroutineScope()
        val animationsEnabled = (scope.coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) > 0f
        val showLyricTranslation = settings.lyricTranslation
        val toggleLyricTranslation: () -> Unit = {
            val enabled = !settings.lyricTranslation
            DiagnosticsLogStore.record(
                area = "lyrics",
                event = "translation_toggle",
                fields = mapOf("enabled" to enabled),
            )
            scope.launch {
                try {
                    PipoGraph.repository.updateSettings { it.copy(lyricTranslation = enabled) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    android.widget.Toast.makeText(browseContext, "歌词设置保存失败", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
        val coverAnchor = rememberCoverAnchorState()
        val queueCoverLanding = remember { QueueCoverLandingState() }
        SideEffect { queueCoverLanding.keepPaletteForTrack(viewModel.displayedState.currentTrackId) }
        val configuration = LocalConfiguration.current
        val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
            configuration.screenWidthDp > configuration.screenHeightDp
        val orientationActivity = LocalContext.current as? Activity
        var returnToPortrait by remember { mutableStateOf(false) }
        val exitLandscape: () -> Unit = {
            immersive = false
            returnToPortrait = true
        }
        LaunchedEffect(route) {
            if (route != Route.Player) returnToPortrait = false
        }
        DisposableEffect(orientationActivity, returnToPortrait, route) {
            if (orientationActivity == null || !returnToPortrait || route != Route.Player) {
                onDispose { }
            } else {
                val previousOrientation = orientationActivity.requestedOrientation
                orientationActivity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                // Once held upright again, restore normal rotation instead of locking the app.
                val listener = object : OrientationEventListener(orientationActivity) {
                    override fun onOrientationChanged(orientation: Int) {
                        if (orientation in 0..20 || orientation in 340..359) returnToPortrait = false
                    }
                }
                if (listener.canDetectOrientation()) listener.enable()
                onDispose {
                    listener.disable()
                    orientationActivity.requestedOrientation = previousOrientation
                }
            }
        }
        val hasLyricTranslation = remember(playerState.lyrics) {
            playerState.lyrics.any { line ->
                nativeHasStaticSubline(line) || line.companionLines.any {
                    it.role == PipoLyricRole.Companion && nativeHasStaticSubline(it)
                }
            }
        }

        // 封面 FLIP 形变：spring 物理，~360ms 软着陆 + 半路反向时无跳变。
        // 入场 ζ≈0.86 / k=380 是"沉一点、稳一点"的 iOS 手感；
        // 出场 ζ≈0.95 / k=520 更快收，避免回到 compact 时还有人能感受到的滞留。
        val coverProgress by animateFloatAsState(
            targetValue = if (immersive) 1f else 0f,
            animationSpec = if (immersive) {
                spring(
                    dampingRatio = 0.86f,
                    stiffness = 380f,
                    visibilityThreshold = 0.001f,
                )
            } else {
                spring(
                    dampingRatio = 0.95f,
                    stiffness = 520f,
                    visibilityThreshold = 0.001f,
                )
            },
            label = "coverProgress",
        )

        // 内容时间线（标题 / 控件 / 歌词列）—— 与封面解耦：
        //   入场：延后 120ms 让封面先飞，再 340ms ease-out 软入
        //   出场：无延迟，180ms ease-in，"内容先消失、封面再收回"
        // 这样封面在飞时其它东西不会跟着大幅平移 / 透明度阶跃，"丝滑感"的关键。
        val contentProgressAnim = remember { Animatable(0f) }
        LaunchedEffect(immersive, animationsEnabled) {
            if (!animationsEnabled) {
                contentProgressAnim.snapTo(if (immersive) 1f else 0f)
            } else if (immersive) {
                delay(90)
                contentProgressAnim.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(
                        durationMillis = 620,
                        easing = CubicBezierEasing(0.2f, 0.9f, 0.15f, 1f),
                    ),
                )
            } else {
                contentProgressAnim.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(
                        durationMillis = 220,
                        easing = CubicBezierEasing(0.4f, 0f, 1f, 1f),
                    ),
                )
            }
        }
        val contentProgress = contentProgressAnim.value

        LaunchedEffect(immersive, route, isLandscape) {
            DiagnosticsLogStore.record(
                area = "ui",
                event = "surface_state",
                fields = mapOf(
                    "route" to route.name,
                    "immersive" to immersive,
                    "landscape" to isLandscape,
                    "screenWidthDp" to configuration.screenWidthDp,
                    "screenHeightDp" to configuration.screenHeightDp,
                ),
            )
            if ((immersive && !isLandscape) || route != Route.Player) coverAnchor.releaseCoverRect()
            if (immersive && route == Route.Player && !isLandscape) {
                val lyricClock = LyricTiming.resolve(
                    positionMs = viewModel.displayedPositionMs,
                    lines = playerState.lyrics,
                )
                val activeLine = playerState.lyrics.getOrNull(lyricClock.activeIndex)
                DiagnosticsLogStore.record(
                    area = "lyrics",
                    event = "surface_open",
                    fields = mapOf(
                        "positionMs" to lyricClock.positionMs,
                        "activeIndex" to lyricClock.activeIndex,
                        "lineStartMs" to activeLine?.let { LyricTiming.audioStartMs(it) },
                        "lineElapsedMs" to activeLine?.let { lyricClock.positionMs - LyricTiming.audioStartMs(it) },
                        "lineCount" to playerState.lyrics.size,
                        "wordLineCount" to playerState.lyrics.count { it.chars.isNotEmpty() },
                    ),
                )
            }
        }

        // 仅在实际播放且正在看歌词时常亮。暂停、结束或退回封面后恢复系统休眠。
        val view = LocalView.current
        val keepScreenOn = route == Route.Player && playerState.isPlaying &&
            (immersive || isLandscape) && !queueOpen && playerState.lyrics.isNotEmpty()
        DisposableEffect(keepScreenOn) {
            val window = (view.context as? Activity)?.window
            if (keepScreenOn) {
                window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            onDispose {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        // 横屏 Player 全程隐藏；竖屏只有沉浸式歌词页隐藏（让 cover 真正贴到屏幕顶）。
        val hideSystemBars = (route == Route.Player && (isLandscape || immersive)) || (queueOpen && isLandscape)
        val aiOverlayOpen by AiPetCommandBus.isOpen.collectAsState()
        val lightStatusBars = route == Route.Welcome || (route == Route.Browse && browseLightSurface && !aiOverlayOpen && !queueOpen)
        val keyboardOpen = WindowInsets.ime.getBottom(browseDensity) > 0
        val lightNavigationBars = route == Route.Welcome ||
            (tabBarLight && !aiOverlayOpen && !queueOpen && !bindingSheetOpen && !keyboardOpen)
        DisposableEffect(view, lightStatusBars, lightNavigationBars) {
            val window = (view.context as? Activity)?.window
            window?.let {
                val controller = WindowCompat.getInsetsController(it, view)
                controller.isAppearanceLightStatusBars = lightStatusBars
                controller.isAppearanceLightNavigationBars = lightNavigationBars
            }
            onDispose { }
        }
        DisposableEffect(hideSystemBars, route) {
            val window = (view.context as? Activity)?.window
            val controller = window?.let { WindowCompat.getInsetsController(it, view) }
            if (hideSystemBars) {
                controller?.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller?.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller?.show(WindowInsetsCompat.Type.systemBars())
            }
            onDispose {
                controller?.show(WindowInsetsCompat.Type.systemBars())
            }
        }

        if (!playerState.isAppleMusic) SkipCorrectionEffect(
            settings = settings,
            route = route,
            immersive = immersive,
            isLandscape = isLandscape,
            playerState = playerState,
            onApplyAgentQueueRequest = { request -> viewModel.applyAgentQueueRequest(request) },
        )

        val aiWakeEffect = rememberAssistantWakeEffect(aiOverlayOpen)
        val aiBackgroundBlur by animateDpAsState(
            targetValue = if (aiOverlayOpen) 6.dp else 0.dp,
            animationSpec = tween(if (aiOverlayOpen) 480 else 900, easing = PipoMotion.FlipEase),
            label = "aiBackgroundBlur",
        )

        val backgroundCovered = isLandscape && visibleBackground == 0f
        val hasTimedLyrics = remember(playerState.lyrics) { playerState.lyrics.any { it.chars.isNotEmpty() } }
        val playerVisible = route == Route.Player && playerState.isReady && !queueOpen && !aiOverlayOpen && !backgroundCovered
        val artworkVisible = playerVisible && homeFlight == null
        val playerHdr = rememberPlayerHdr(
            window = orientationActivity?.window,
            visible = artworkVisible && (!playerState.artworkUrl.isNullOrBlank() || ((immersive || isLandscape) && hasTimedLyrics)),
        )
        val hdrTrace = rememberPlayerHdrTrace(
            orientationActivity?.window, playerVisible, playerState.currentTrackId, playerHdr,
            lyricsVisible = immersive || isLandscape, landscape = isLandscape,
        )
        val backgroundDrawing = when {
            backgroundCovered -> Modifier.drawWithContent { }
            visibleBackground > 0f && visibleBackground < 1f -> Modifier.drawWithContent {
                clipRect(bottom = size.height * visibleBackground) { this@drawWithContent.drawContent() }
            }
            else -> Modifier
        }
        CompositionLocalProvider(
            LocalCoverAnchor provides coverAnchor,
            LocalQueueCoverLanding provides queueCoverLanding,
            LocalPlayerMotionEnabled provides !backgroundCovered,
            LocalPlayerHdr provides playerHdr,
            LocalPlayerHdrTrace provides hdrTrace,
        ) {
            // 先注册根返回。子页的系统预测返回、弹层和队列在前台时优先处理手势。
            BackHandler(enabled = route != Route.Welcome && !aiOverlayOpen && !queueOpen && (immersive || route != Route.Browse || browseSession.playlist != null || browseSession.unifiedPlaylistId != null || browseSession.cloud || browseSession.searchOpen)) {
                when {
                    route == Route.Player && isLandscape -> exitLandscape()
                    immersive -> immersive = false
                    route == Route.Browse && (browseSession.playlist != null || browseSession.unifiedPlaylistId != null || browseSession.cloud) -> browseSession.closeDetail()
                    route == Route.Browse && browseSession.searchOpen -> { browseSession.closeSearch(); browseModel.editQuery("") }
                    else -> goBack()
                }
            }
            Box(modifier = Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().background(BrowseBackground))
                // 播放页与沉浸式歌词一起作为 AI 覆盖层的背景。
                PlayerExpansionSurface(
                    motion = playerMotion,
                    expanded = route == Route.Player || backStack.contains(Route.Player),
                    homeFlight = homeFlight.takeIf {
                        route == Route.Player || (route == Route.Browse && browseSession.homeWall.pending != null)
                    },
                    onHomeFlightFinished = {
                        if (browseSession.homeWall.flight === homeFlight) browseSession.homeWall.clearSelection()
                    },
                    miniBounds = miniPlayerBounds,
                    trackId = playerState.currentTrackId,
                    artworkUrl = playerState.artworkUrl,
                    coverVisible = route == Route.Player && playerState.isReady,
                    canCollapse = route == Route.Player && !isLandscape && !immersive && !aiOverlayOpen && !queueOpen,
                    isLandscape = isLandscape,
                    onReturnPortrait = if (route == Route.Player && isLandscape && !aiOverlayOpen && !queueOpen) exitLandscape else null,
                    onCollapse = goBack,
                    onOpenSettings = openSettings,
                    onOpenAi = if (route == Route.Player && !immersive && !isLandscape && !aiOverlayOpen && !queueOpen) {
                        {
                            AiPetCommandBus.openChat()
                            DiagnosticsLogStore.record(area = "ai_pet", event = "open_from_player_double_tap")
                        }
                    } else null,
                    compactContent = { MiniPlayerSurface(viewModel.displayedState.artworkUrl) { BrowseMiniPlayerContents(viewModel) { queueOpen = true } } },
                ) { coverEdges, portraitCoverHeight ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .then(backgroundDrawing)
                            .blur(aiBackgroundBlur)
                            .assistantWaterSurface(aiWakeEffect),
                    ) {
                        val visualCoverUrl = queueCoverLanding.visualArtworkUrl(playerState.currentTrackId, playerState.artworkUrl)
                        val portraitSurfaceColor = rememberAppleMusicPortraitSurfaceColor(coverEdges)
                        PlayerScreen(
                            onOpenLyrics = {
                                viewModel.refreshPosition()
                                immersive = true
                            },
                            onOpenDistill = { queueOpen = true },
                            onOpenTaste = { navigate(Route.Taste) },
                            immersiveProgress = contentProgress,
                            showTranslation = showLyricTranslation && hasLyricTranslation,
                            hasTranslation = hasLyricTranslation,
                            onToggleTranslation = toggleLyricTranslation,
                            isVisible = route == Route.Player,
                            viewModel = viewModel,
                            coverEdges = coverEdges,
                            portraitCoverHeight = portraitCoverHeight,
                            portraitSurfaceColor = portraitSurfaceColor,
                            motionArtworkEnabled = artworkVisible && BuildConfig.THREE_CHANNELS &&
                                MusicProviders.APPLE in settings.searchProviderIds,
                        )
                        AnimatedVisibility(
                            visible = !isLandscape,
                            enter = fadeIn(tween(240, easing = PipoMotion.FlipEase)),
                            exit = fadeOut(tween(180, easing = PipoMotion.CloseEase)),
                        ) {
                            Box(modifier = Modifier.fillMaxSize()) {
                                // 播放页本身已经绘制 Apple Music 式清晰封面 + 同源毛玻璃背景。
                                // 歌词页共享这层底图，只让播放控件淡出、歌词列表淡入，避免两套封面层叠出分界。
                                val lyricPositionProvider = remember(viewModel) {
                                    PlayerLyricPlaybackPositionProvider(viewModel)
                                }
                                ImmersiveLyricsOverlay(
                                    progress = coverProgress,
                                    contentProgress = contentProgress,
                                    coverUrl = visualCoverUrl,
                                    title = viewModel.displayedState.title,
                                    artist = viewModel.displayedState.artist,
                                    trackId = viewModel.displayedState.currentTrackId,
                                    lyrics = viewModel.displayedState.lyrics,
                                    isLyricsLoading = viewModel.displayedState.isLyricsLoading,
                                    positionProvider = lyricPositionProvider,
                                    isPlaying = viewModel.displayedState.isPlaying,
                                    showTranslation = showLyricTranslation && hasLyricTranslation,
                                    hasTranslation = hasLyricTranslation,
                                    onClose = { immersive = false },
                                    onToggle = viewModel::toggle,
                                    onNext = viewModel::next,
                                    onToggleTranslation = toggleLyricTranslation,
                                    onSeekToMs = { targetMs ->
                                        viewModel.seekToMs(targetMs)
                                    },
                                    coverEdges = coverEdges,
                                    surfaceColor = portraitSurfaceColor,
                                    coverHeight = portraitCoverHeight,
                                )
                            }
                        }
                    }
                }

                PipoPageStack(
                    backStack = backStack,
                    current = route,
                    allowSwipe = !aiOverlayOpen && !queueOpen && !bindingSheetOpen && !keyboardOpen,
                    animationsEnabled = animationsEnabled,
                    onBack = goBack,
                    background = backgroundDrawing.blur(aiBackgroundBlur).assistantWaterSurface(aiWakeEffect),
                ) { pageRoute, pageMotion, active ->
                    val browseKeyboardOpen = pageRoute == Route.Browse && active && keyboardOpen
                    val showTabBar = pageRoute != Route.Welcome && pageRoute != Route.Login &&
                        pageRoute != Route.AiSettings && !bindingSheetOpen && !browseKeyboardOpen
                    val tabSurface = remember(pageRoute) {
                        mutableStateOf(if (pageRoute == Route.Taste) PipoColors.TasteBackground else BrowseBackground)
                    }
                    val homeWall = if (pageRoute == Route.Browse && configuration.orientation == Configuration.ORIENTATION_PORTRAIT &&
                        browseSession.baseTab == BrowseTab.Home && !browseSession.searchOpen && browseSession.detail == null
                    ) {
                        rememberHomeWall(browseSession.homeWall, browseModel.recommendations, browseModel.homeBatchCoverUrl, playerMotion)
                    } else null
                    val browseVisible = active && !aiOverlayOpen && !queueOpen && !backgroundCovered
                    val backdrop = if (homeWall == null && showTabBar && pageRoute == Route.Browse && Build.VERSION.SDK_INT >= 31) {
                        rememberGraphicsLayer()
                    } else null
                    val pageDrawing = if (backdrop == null) Modifier else Modifier.drawWithContent {
                        backdrop.record { this@drawWithContent.drawContent() }
                        drawLayer(backdrop)
                    }
                    val pageBack = rememberUpdatedState(if (active) goBack else ({}))
                    val onPageBack = remember { { pageBack.value() } }
                    val recordMiniBounds: (Rect) -> Unit = {
                        if (active || (route == Route.Player && pageRoute == playerOrigin)) miniPlayerBounds = it
                    }
                    CompositionLocalProvider(
                        LocalOnBack provides onPageBack,
                        LocalBrowseTabSurface provides tabSurface,
                        LocalHomeWall provides homeWall,
                        LocalNav provides PipoNav(
                            openTaste = { navigate(Route.Taste) },
                            openSettings = openSettings,
                            openLogin = openLogin,
                            openAiSettings = { navigate(Route.AiSettings) },
                        ),
                    ) {
                        BrowsePageColumn(homeWall, browseVisible, playerState.currentTrackId, playerState.isPlaying) {
                            Box(Modifier.weight(1f)) {
                                Box(Modifier.fillMaxSize().then(pageDrawing).then(pageMotion)
                                    .background(if (homeWall == null) BrowseBackground else Color.Transparent)) {
                                    when (pageRoute) {
                                        Route.Welcome -> WelcomeScreen(
                                            onConnect = openLogin,
                                            onBrowse = {
                                                welcomeDismissed = true
                                                backStack = emptyList()
                                                route = Route.Browse
                                            },
                                        )
                                        Route.Browse -> CompositionLocalProvider(
                                            LocalBrowseBottomInset provides if (playerState.currentTrackId != null && !bindingSheetOpen && !browseKeyboardOpen) miniDockHeight else 0.dp,
                                            LocalCoverTransitionVisible provides browseVisible,
                                        ) {
                                            BrowseHost(
                                                browseSession, browseModel, viewModel, openSettings,
                                                openLogin,
                                                openPlayer,
                                                { openPlayer(); AiPetCommandBus.recommendMusic() },
                                                { bindingSheetOpen = it },
                                                onLightSurfaceChanged = { if (active) browseLightSurface = it },
                                            )
                                        }
                                        Route.AiSettings -> SettingsScreen(aiOnly = true)
                                        Route.Settings -> SettingsScreen()
                                        Route.Taste -> TasteScreen()
                                        Route.Login -> LoginScreen(onBack = onPageBack)
                                        Route.Player, Route.RestoringAccount -> Unit
                                    }
                                }
                                if (pageRoute == Route.Browse && !bindingSheetOpen && !browseKeyboardOpen) {
                                    BrowseMiniPlayerDock(viewModel, openPlayer, { queueOpen = true }, recordMiniBounds,
                                        Modifier.align(Alignment.BottomCenter).onGloballyPositioned {
                                            miniDockHeight = with(browseDensity) { it.size.height.toDp() }
                                        },
                                    )
                                }
                            }
                            if (showTabBar) {
                                BrowseChrome(
                                    selected = browseSession.tab,
                                    surface = tabSurface.value,
                                    backdrop = backdrop,
                                    onLightNavigationChanged = { if (active) tabBarLight = it },
                                    player = viewModel,
                                    onSelect = { browseSession.select(it); backStack = emptyList(); route = Route.Browse },
                                    onPlayer = openPlayer,
                                    onQueue = { queueOpen = true },
                                    onMiniBounds = recordMiniBounds,
                                    showMiniPlayer = pageRoute != Route.Browse && pageRoute != Route.Taste,
                                )
                            }
                        }
                    }
                }
                if (queueOpen) BrowseQueueSheet(viewModel,
                    openedFromPlayer = route == Route.Player,
                    homeDeparture = remember {
                        if (route == Route.Browse) browseSession.homeWall.miniAnchor?.capture(thumbnail = true) else null
                    },
                    onVisibleBackgroundChange = { visibleBackground = it },
                    onPrepareLanding = { if (route != Route.Player) openPlayer() },
                    onCollapseAfterSelection = {
                        queueOpen = false
                        if (route == Route.Player) goBack()
                    },
                    onDismiss = { queueOpen = false })

                // 后台蒸馏的浮条 —— 跨所有 route 都可见，不阻碍交互
                if (route != Route.Welcome) Box(Modifier.fillMaxSize().zIndex(3f).then(backgroundDrawing)) { DistillStatusChip() }

                // One persistent assistant overlay for every app page.
                val currentTrack = playerState.queue.getOrNull(playerState.currentIndex)
                NativeAiPet(
                    wakeProgress = aiWakeEffect.progress,
                    wakeStrength = aiWakeEffect.strength,
                    wakeConversationReady = aiWakeEffect.conversationReady,
                    isPlaying = playerState.isPlaying,
                    currentTrack = currentTrack,
                    currentQueue = playerState.queue,
                    currentTrackKey = currentTrack?.id,
                    currentTitle = playerState.title,
                    currentArtist = playerState.artist,
                    coverUrl = playerState.artworkUrl,
                    onApplyAgentQueueRequest = { request -> viewModel.applyAgentQueueRequest(request) },
                    onPlayMixtape = { stationId ->
                        val station = PipoGraph.djStations.byId(stationId)
                        station != null && viewModel.playDjStation(station) is QueueCommitResult.Success
                    },
                    onPlayStudioMixtape = { tracks ->
                        viewModel.playBrowseQueue(tracks, source = null) is QueueCommitResult.Success
                    },
                    onSkipFromAgent = { viewModel.next() },
                    onOpenAiSettings = { navigate(Route.AiSettings) },
                    modifier = Modifier.fillMaxSize().zIndex(4f).then(backgroundDrawing),
                    showPlayerDecorations = route == Route.Player && !immersive && !isLandscape,
                )
            }
        }
    }
}

/**
 * Skip-Correction —— 用户连跳 3 首 / 15 分钟内 → 主动换队列。
 *
 * 跟被删的 4 个"时段自动播放"完全不同：这是**响应用户行为**（连跳是明确的不爱听信号），
 * 不是 AI 凭时钟决定"现在该放什么"。所以保留 + 增强，不挂任何 settings 开关。
 *
 * - 默认开启（AI 的本职工作）
 * - 30 分钟冷却防循环纠偏
 * - 增强：检测"同艺人连跳" → Planner 上下文里点名让新队列避开
 */
@Composable
private fun SkipCorrectionEffect(
    settings: NativeSettings,
    route: Route,
    immersive: Boolean,
    isLandscape: Boolean,
    playerState: PlayerUiState,
    onApplyAgentQueueRequest: suspend (AgentQueueRequest) -> QueueCommitResult,
) {
    val context = LocalContext.current
    val runtime = remember(context) {
        AgentRuntime(
            repository = PipoGraph.repository,
            ledger = AgentLedgerStore(context),
        )
    }
    val queueSignature = remember(playerState.queue) { skipCorrectionQueueSignature(playerState.queue) }
    var lastTriggerTs by remember { mutableStateOf(0L) }
    var queueStartedAtMs by remember { mutableStateOf(System.currentTimeMillis()) }
    val latestSettings by rememberUpdatedState(settings)
    val latestPlayerState by rememberUpdatedState(playerState)
    val latestQueueStartedAtMs by rememberUpdatedState(queueStartedAtMs)

    LaunchedEffect(queueSignature) {
        queueStartedAtMs = System.currentTimeMillis()
    }

    LaunchedEffect(route, immersive, isLandscape) {
        while (route == Route.Player && !immersive && !isLandscape) {
            delay(20_000)
            if (!AppForeground.isForeground.value) continue
            val activeQueueStartedAtMs = latestQueueStartedAtMs
            val skipped = withContext(Dispatchers.IO) {
                runCatching { PipoGraph.behaviorLog.readAll() }
                    .getOrDefault(emptyList())
                    .filter { it.type == BehaviorType.Skipped && it.tsMs >= activeQueueStartedAtMs }
                    .sortedBy { it.tsMs }
                    .takeLast(3)
            }
            if (!AppForeground.isForeground.value) continue
            if (activeQueueStartedAtMs != latestQueueStartedAtMs) continue
            if (skipped.size < 3) continue
            val newest = skipped.last()
            val oldest = skipped.first()
            // 15 分钟窗口内连跳 3 首
            if (newest.tsMs - oldest.tsMs > SKIP_CORRECTION_WINDOW_MS) continue
            if (System.currentTimeMillis() - activeQueueStartedAtMs < SKIP_CORRECTION_FRESH_QUEUE_GRACE_MS) {
                DiagnosticsLogStore.record(
                    area = "skip_correction",
                    event = "suppressed",
                    fields = mapOf(
                        "reason" to "fresh_queue",
                        "skipCount" to skipped.size,
                    ),
                )
                continue
            }
            // 30 分钟冷却防循环
            if (newest.tsMs - lastTriggerTs < SKIP_CORRECTION_COOLDOWN_MS) continue

            lastTriggerTs = newest.tsMs

            // 增强：识别"同艺人连跳" → Planner 上下文里点名让新队列避开
            val skipArtists = skipped.mapNotNull { it.artist.takeIf { a -> a.isNotBlank() } }
            val artistRepeated = skipArtists.size >= 2 && skipArtists.toSet().size == 1
            val hintLine = if (artistRepeated) {
                "我刚连跳了 3 首 ${skipArtists.first()} 的歌。换个艺人，能量再降一点。"
            } else {
                "我刚连跳了 3 首。这队列不对劲，换一段更稳更不闹的，能量降一点、风格换一下。"
            }

            DiagnosticsLogStore.record(
                area = "skip_correction",
                event = "trigger",
                fields = mapOf(
                    "skipCount" to skipped.size,
                    "windowMs" to (newest.tsMs - oldest.tsMs),
                    "artistRepeated" to artistRepeated,
                ),
            )

            val outcome = try {
                val playbackTools = app.pipo.nativeapp.data.agent.execute.MediaControllerPlaybackTools(
                    context, PipoGraph.repository, app.pipo.nativeapp.playback.PlaybackSessionClock.currentSelectionRevision())
                val correctionId = java.util.UUID.randomUUID().toString()
                val executor = object : AgentActionExecutor {
                    override suspend fun playbackTool(
                        actionId: String, operation: String, arguments: org.json.JSONObject, tracks: List<NativeTrack>,
                        continuous: ContinuousQueueSource?,
                    ): org.json.JSONObject = playbackTools.execute("$correctionId:$actionId", operation, arguments, tracks, continuous)

                    override suspend fun playQueue(actionId: String, mode: PlayMode, tracks: List<NativeTrack>,
                        continuous: ContinuousQueueSource?, primaryGoal: MusicGoal, target: TrackRequirement?,
                        similar: Boolean, preserveCurrent: Boolean): ActionExecutionResult =
                        app.pipo.nativeapp.data.agent.execute.MediaControllerPlaybackTools.legacyResult(actionId, "play_queue",
                            playbackTools.replace("$correctionId:$actionId", tracks, preserveCurrent, continuous, primaryGoal))

                    override suspend fun insertNext(actionId: String, tracks: List<NativeTrack>, jumpToInserted: Boolean): ActionExecutionResult =
                        app.pipo.nativeapp.data.agent.execute.MediaControllerPlaybackTools.legacyResult(actionId, "insert_next",
                            playbackTools.insertLegacy("$correctionId:$actionId", tracks, jumpToInserted), inserted = true)

                    override suspend fun skip(actionId: String): ActionExecutionResult =
                        ActionExecutionResult(actionId, "skip", success = false, message = "后台纠偏不执行跳过。")

                    override suspend fun likeCurrent(
                        actionId: String,
                        like: Boolean,
                        routing: FavoriteRouting,
                    ): ActionExecutionResult =
                        ActionExecutionResult(actionId, "like", success = false, message = "后台纠偏不执行收藏。")

                    override suspend fun likeTrack(
                        actionId: String,
                        like: Boolean,
                        target: TrackRequirement,
                        routing: FavoriteRouting,
                    ): ActionExecutionResult =
                        ActionExecutionResult(actionId, "like", success = false, message = "后台纠偏不执行收藏。")

                    override suspend fun modifyPlaylist(
                        actionId: String,
                        add: Boolean,
                        playlistName: String,
                        platform: String?,
                        replaceOtherVersions: Boolean,
                    ): ActionExecutionResult =
                        ActionExecutionResult(actionId, "playlist", success = false, message = "后台纠偏不操作歌单。")

                    override suspend fun createPlaylist(
                        actionId: String,
                        playlistName: String,
                        tracks: List<TrackRequirement>,
                        platform: String?,
                    ): ActionExecutionResult =
                        ActionExecutionResult(actionId, "playlist_create", success = false, message = "后台纠偏不创建歌单。")
                }
                runtime.handle(
                    input = AgentTurnInput(
                        userText = hintLine,
                        history = emptyList(),
                        historySummary = "",
                        musicReferences = emptyList(),
                        currentTrack = null,
                        currentQueue = latestPlayerState.queue,
                        userFacts = PipoGraph.userTaste.userFacts.value,
                        persona = PetPersona.fromId(latestSettings.personaId),
                    ),
                    executor = executor,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DiagnosticsLogStore.record(
                    area = "skip_correction",
                    event = "failed",
                    fields = mapOf(
                        "errorType" to e::class.java.simpleName,
                        "errorMessage" to e.message.orEmpty().take(180),
                    ),
                )
                null
            } ?: continue

            val applied = outcome.cards.firstOrNull { it.kind == AgentUiCard.Kind.Play && it.ok }
            if (applied != null) {
                DiagnosticsLogStore.record(
                    area = "skip_correction",
                    event = "applied",
                    fields = mapOf("trackCount" to applied.count),
                )
                AiCaptionBus.show(outcome.reply.ifBlank { "你连续跳过了几首，已换一组歌" })
            }
        }
    }
}

private fun skipCorrectionQueueSignature(queue: List<NativeTrack>): String =
    queue.joinToString(separator = "|") { track ->
        track.neteaseId?.toString() ?: track.id
    }

private const val SKIP_CORRECTION_WINDOW_MS = 15L * 60 * 1000
private const val SKIP_CORRECTION_COOLDOWN_MS = 30L * 60 * 1000
private const val SKIP_CORRECTION_FRESH_QUEUE_GRACE_MS = 30_000L
