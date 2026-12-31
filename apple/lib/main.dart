import 'dart:async';
import 'dart:io' show Platform;
import 'dart:ui' as ui;
import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_localizations/flutter_localizations.dart';
import 'package:flutter_svg/flutter_svg.dart';

import 'app_state.dart';
import 'assistant.dart';
import 'browse.dart';
import 'core.dart';
import 'desktop_hint.dart';
import 'entry.dart';
import 'desktop_disc.dart'
    show desktopRailWidth, desktopTitleInset, phoneRailInset;
import 'desktop_film.dart';
import 'listening.dart';
import 'player.dart';
import 'room.dart';

part 'navigation.dart';
part 'phone_navigation.dart';
part 'desktop_bar.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  if (Platform.isAndroid && isPhoneDevice) {
    try {
      await SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge);
    } on MissingPluginException {
      // Android can start the shared engine for a saved task before the Activity.
    }
  }
  final app = AppState();
  await app.initialize();
  if (isPhoneDevice) await _setPhoneStatusBar(app.pref('hideStatusBar', true));
  runApp(PipoApp(app));
}

class PipoApp extends StatefulWidget {
  const PipoApp(this.app, {super.key});
  final AppState app;
  @override
  State<PipoApp> createState() => _PipoAppState();
}

class _PipoAppState extends State<PipoApp> with WidgetsBindingObserver {
  final _navigator = GlobalKey<NavigatorState>();
  static const _shortcuts = MethodChannel('app.pipo.flutter/shortcuts');

  void _search() {
    if (app.stack.first != PageId.welcome &&
        _navigator.currentState?.mounted == true) {
      app.go(PageId.search);
    }
  }

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    if (isPhoneDevice) {
      _statusBarHidden = app.pref('hideStatusBar', true);
      app.addListener(_syncStatusBar);
      _syncStatusBar();
    }
    _shortcuts.setMethodCallHandler((call) async {
      if (call.method == 'search') _search();
    });
  }

  bool? _statusBarHidden;
  bool _landscapePlayer = false;
  bool _keyboardVisible = false;
  Timer? _restoreStatusBar;

  void _syncStatusBar({bool force = false}) {
    if (_statusBarHidden == null) return;
    final size =
        WidgetsBinding.instance.platformDispatcher.implicitView?.physicalSize;
    // The queue borrows the player's controls. Keep the window in the same
    // mode while it is moving above the player, including a cancelled drag.
    final player =
        app.page == PageId.player ||
        (app.page == PageId.queue &&
            app.stack.length > 1 &&
            app.stack[app.stack.length - 2] == PageId.player);
    final landscape =
        player && size != null && !size.isEmpty && size.width > size.height;
    final entering = landscape && !_landscapePlayer;
    _landscapePlayer = landscape;
    final hidden = landscape || app.pref('hideStatusBar', true);
    if (!force && !entering && hidden == _statusBarHidden) return;
    _statusBarHidden = hidden;
    if (!hidden) _restoreStatusBar?.cancel();
    unawaited(_setPhoneStatusBar(hidden));
  }

  @override
  void didChangeMetrics() {
    if (_statusBarHidden == null) return;
    _syncStatusBar();
    if (!Platform.isAndroid) return;
    final view = WidgetsBinding.instance.platformDispatcher.implicitView;
    final visible = (view?.viewInsets.bottom ?? 0) > 0;
    if (visible == _keyboardVisible) return;
    _keyboardVisible = visible;
    _restoreStatusBar?.cancel();
    if (visible || _statusBarHidden != true) return;
    // Android temporarily restores the bars for text input and ignores
    // visibility changes for one second after the keyboard closes.
    _restoreStatusBar = Timer(const Duration(milliseconds: 1100), () {
      if (_active && _statusBarHidden == true) _syncStatusBar(force: true);
    });
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    app.setForeground(state == AppLifecycleState.resumed);
    final active = state == AppLifecycleState.resumed;
    if (active) resumeAssistantIfSuspended(app);
    if (!mounted || !phoneLayout(context)) return;
    final visible = playerWindowVisible(state);
    if (_playerScreenOwner != null && (_windowVisible != visible || active)) {
      unawaited(_syncPlayerScreen());
    }
    if (_windowVisible != visible) setState(() => _windowVisible = visible);
    if (_active != active) {
      _active = active;
      if (_active) _syncStatusBar(force: true);
    }
  }

  bool _active = true;
  bool _windowVisible = playerWindowVisible(
    WidgetsBinding.instance.lifecycleState,
  );
  late final _hero = MaterialApp.createMaterialHeroController();
  final _retained = <PageId, _PipoRoutePage>{};

  List<Page<void>> _pages() {
    // A Page owns its entry Hero. Replacing its settings on every push also
    // invalidates the trees of all the routes beneath the new one.
    _retained.removeWhere((id, _) => !app.stack.contains(id));
    return [
      for (final id in app.stack)
        _retained.putIfAbsent(id, () => _PipoRoutePage(id, app, app.heroTag)),
    ];
  }

  AppState get app => widget.app;
  @override
  void dispose() {
    _restoreStatusBar?.cancel();
    if (_statusBarHidden != null) app.removeListener(_syncStatusBar);
    WidgetsBinding.instance.removeObserver(this);
    _shortcuts.setMethodCallHandler(null);
    app.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => MaterialApp(
    debugShowCheckedModeBanner: false,
    title: 'Pipo',
    builder: (context, child) =>
        Stack(fit: StackFit.expand, children: [child!, _TopToast(app.notices)]),
    locale: const Locale('zh', 'CN'),
    supportedLocales: const [Locale('zh', 'CN')],
    localizationsDelegates: GlobalMaterialLocalizations.delegates,
    scrollBehavior: const MaterialScrollBehavior().copyWith(
      // Use one fling and edge response for the phone lists. The CD wall,
      // player and lyric canvas own their direct-manipulation gestures.
      physics: phoneLayout(context)
          ? const ClampingScrollPhysics(parent: RangeMaintainingScrollPhysics())
          : null,
      overscroll: phoneLayout(context) ? false : null,
      dragDevices: {
        PointerDeviceKind.mouse,
        PointerDeviceKind.touch,
        PointerDeviceKind.trackpad,
        PointerDeviceKind.stylus,
      },
    ),
    theme: ThemeData(
      brightness: Brightness.dark,
      dialogTheme: (Platform.isWindows || phoneLayout(context))
          ? DesktopPalette.dialog
          : null,
      tooltipTheme: isPadDevice || phoneLayout(context)
          ? const TooltipThemeData(
              decoration: BoxDecoration(
                color: DesktopPalette.panel,
                borderRadius: BorderRadius.all(Radius.circular(12)),
                border: Border.fromBorderSide(
                  BorderSide(color: DesktopPalette.line),
                ),
              ),
              textStyle: TextStyle(color: DesktopPalette.paper, fontSize: 13),
            )
          : null,
      popupMenuTheme: (Platform.isWindows || phoneLayout(context))
          ? DesktopPalette.menu
          : null,
      bottomSheetTheme: (Platform.isWindows || phoneLayout(context))
          ? DesktopPalette.sheet
          : null,
      scaffoldBackgroundColor: appBackground,
      canvasColor: appBackground,
      colorScheme: ColorScheme.dark(
        primary: sharedDesktopStyle ? DesktopPalette.gold : mint,
        onPrimary: sharedDesktopStyle
            ? DesktopPalette.background
            : const Color(0xff062014),
        secondary: sharedDesktopStyle ? DesktopPalette.orange : mint,
        surface: appBackground,
        onSurface: sharedDesktopStyle ? DesktopPalette.paper : ink,
      ),
      appBarTheme: AppBarTheme(
        backgroundColor: appBackground,
        surfaceTintColor: Colors.transparent,
        foregroundColor: ink,
      ),
      iconTheme: const IconThemeData(color: ink),
      textTheme: ThemeData.dark().textTheme.apply(
        bodyColor: ink,
        displayColor: ink,
      ),
      splashFactory: NoSplash.splashFactory,
    ),
    home: CallbackShortcuts(
      bindings: {
        const SingleActivator(LogicalKeyboardKey.escape): () {
          _navigator.currentState?.maybePop();
        },
        for (final shortcut in <LogicalKeyboardKey, VoidCallback>{
          LogicalKeyboardKey.keyF: _search,
          LogicalKeyboardKey.arrowRight: app.next,
          LogicalKeyboardKey.arrowLeft: app.previous,
        }.entries)
          SingleActivator(
            shortcut.key,
            meta: !Platform.isWindows,
            control: Platform.isWindows,
          ): shortcut.value,
      },
      child: Focus(
        autofocus: true,
        onKeyEvent: (_, event) {
          if (event is! KeyDownEvent ||
              event.logicalKey != LogicalKeyboardKey.space ||
              app.current == null ||
              FocusManager.instance.primaryFocus?.context
                      ?.findAncestorWidgetOfExactType<EditableText>() !=
                  null) {
            return KeyEventResult.ignored;
          }
          app.toggle();
          return KeyEventResult.handled;
        },
        child: _withQueueTransition(
          ListenableBuilder(
            listenable: app.routeChanges,
            builder: (context, _) => HeroControllerScope(
              controller: _hero,
              child: Navigator(
                key: _navigator,
                pages: _pages(),
                onDidRemovePage: (p) {
                  if (p is _PipoRoutePage && p.id == app.page) app.back();
                },
              ),
            ),
          ),
        ),
      ),
    ),
  );

  Widget _withQueueTransition(Widget navigator) {
    if (usesDesktopLayout) {
      final desktop = DesktopQueueTransition(app: app, child: navigator);
      if (!isPadDevice) return desktop;
      // Keep Navigator, Hero and the album backdrop in full window space.
      // Inset the controls inside each surface, never the iPad window.
      return AnnotatedRegion<SystemUiOverlayStyle>(
        value: SystemUiOverlayStyle.light,
        child: desktop,
      );
    }
    // Android system Back must reach the inner navigator first, including
    // an open playlist on the root tab.
    if (Platform.isAndroid) {
      navigator = NavigatorPopHandler<void>(
        onPopWithResult: (_) => _navigator.currentState?.maybePop(),
        child: navigator,
      );
    }
    if (!phoneLayout(context)) return navigator;
    return TickerMode(
      enabled: _windowVisible,
      child: DesktopQueueTransition(
        app: app,
        onQueueDrag: Platform.isAndroid
            ? () => app.samplePlayerEntry(
                'player.queue.drag',
                const Duration(seconds: 3),
              )
            : null,
        child: navigator,
      ),
    );
  }
}

/// A single non-interactive layer above both navigators and their dialogs.
/// Changing the message never rebuilds the player or the current route.
class _TopToast extends StatefulWidget {
  const _TopToast(this.notices);
  final ValueNotifier<String?> notices;

  @override
  State<_TopToast> createState() => _TopToastState();
}

class _TopToastState extends State<_TopToast>
    with SingleTickerProviderStateMixin {
  late final _fade = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 155),
    reverseDuration: const Duration(milliseconds: 200),
  );
  Timer? _hide;
  String? _message;

  @override
  void initState() {
    super.initState();
    widget.notices.addListener(_show);
  }

  @override
  void didUpdateWidget(_TopToast oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.notices != widget.notices) {
      oldWidget.notices.removeListener(_show);
      widget.notices.addListener(_show);
    }
  }

  void _show() {
    final text = widget.notices.value?.trim();
    if (text == null || text.isEmpty) return;
    _hide?.cancel();
    setState(() => _message = text);
    _fade.forward();
    _hide = Timer(const Duration(seconds: 4), () {
      _fade.reverse().then<void>((_) {
        if (mounted && _fade.isDismissed) setState(() => _message = null);
      });
    });
  }

  @override
  void dispose() {
    widget.notices.removeListener(_show);
    _hide?.cancel();
    _fade.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final text = _message;
    if (text == null) return const SizedBox.shrink();
    final themed = Platform.isWindows || phoneLayout(context);
    return IgnorePointer(
      child: SafeArea(
        bottom: false,
        child: Padding(
          padding: EdgeInsets.fromLTRB(16, usesDesktopLayout ? 5 : 14, 16, 12),
          child: Align(
            alignment: Alignment.topCenter,
            child: FadeTransition(
              opacity: _fade,
              child: Semantics(
                liveRegion: true,
                child: ConstrainedBox(
                  constraints: const BoxConstraints(maxWidth: 380),
                  child: DecoratedBox(
                    decoration: BoxDecoration(
                      color: themed
                          ? DesktopPalette.panel.withValues(alpha: .94)
                          : const Color(0xd11a1d2b),
                      borderRadius: BorderRadius.circular(18),
                      border: Border.all(color: DesktopPalette.line),
                      boxShadow: const [
                        BoxShadow(color: Color(0x24000000), blurRadius: 10),
                      ],
                    ),
                    child: Padding(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 14,
                        vertical: 7,
                      ),
                      child: Text(
                        text,
                        textAlign: TextAlign.center,
                        textWidthBasis: TextWidthBasis.longestLine,
                        style: TextStyle(
                          inherit: false,
                          fontSize: 14,
                          height: 1.4,
                          fontWeight: FontWeight.w500,
                          color: themed ? DesktopPalette.paper : Colors.white,
                          decoration: TextDecoration.none,
                        ),
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

bool _hasNavigation(PageId page) => switch (page) {
  PageId.home ||
  PageId.library ||
  PageId.search ||
  PageId.taste ||
  PageId.settings => true,
  PageId.chat => usesDesktopLayout,
  _ => false,
};

const _pageCurve = Cubic(.2, .76, .22, 1);

class _PipoRoutePage extends Page<void> {
  _PipoRoutePage(this.id, this.app, this.hero)
    : super(key: ValueKey(id), name: id.name);
  final PageId id;
  final AppState app;
  final String? hero;
  @override
  Route<void> createRoute(BuildContext context) {
    final entering = app.stack.length == 1;
    final player = id == PageId.player;
    final phone = phoneLayout(context);
    final sharedMotion = usesDesktopLayout || phone;
    final previous = app.stack.length > 1
        ? app.stack[app.stack.length - 2]
        : null;
    final entryHero =
        hero ??
        switch (player && sharedMotion ? previous : null) {
          PageId.home when sharedDesktopStyle => 'case:${app.current?.key}',
          PageId.home => 'cover:${app.current?.key}',
          PageId.chat ||
          PageId.taste ||
          PageId.search ||
          PageId.settings => 'mini:${app.current?.key}',
          _ => null,
        };
    final queue = id == PageId.queue;
    // The full catalogue still uses the player's live transport.
    // Keep the longer disc flight independent of whether the route is opaque.
    final playerQueue =
        queue &&
        (Platform.isMacOS || isPadDevice || phone) &&
        previous == PageId.player;
    final lifted = phone && queue ? QueuePage.takeLiftedKey(context) : null;
    final desktopTab = usesDesktopLayout && _hasNavigation(id);
    final sharedTab = desktopTab || (phone && _phoneTab(id));
    final room = id == PageId.together;
    final chatOverlay = id == PageId.chat && !desktopTab && !phone;
    final disabled = MediaQuery.disableAnimationsOf(context);
    final opaque = !(chatOverlay || room || queue);
    final coversPlayer = opaque && previous == PageId.player;
    final playerDuration = disabled ? 0 : (sharedMotion ? 700 : 460);
    const queueFlight = Duration(milliseconds: 740);
    if (phone && player && Platform.isAndroid && previous != null) {
      final source = switch (entryHero?.split(':').first) {
        'mini' => 'mini',
        'case' => 'case',
        'queue' => 'queue',
        'cover' => 'cover',
        _ => 'other',
      };
      app.samplePlayerEntry(
        '${previous.name}.$source',
        Duration(milliseconds: playerDuration),
      );
    } else if (phone &&
        Platform.isAndroid &&
        playerQueue &&
        lifted == null &&
        !disabled) {
      app.samplePlayerEntry('player.queue.tap', queueFlight);
    }
    double? closingFrom;
    return _PipoRoute(
      settings: this,
      // The full catalogue shares the live player transport below it.
      opaque: opaque,
      playerMotion: player,
      coversPlayer: coversPlayer,
      barrierDismissible: room,
      barrierLabel: room ? '关闭' : null,
      barrierColor: room ? Colors.black54 : null,
      transitionDuration: Duration(
        milliseconds: disabled || lifted != null
            ? 0
            : player
            ? playerDuration
            : playerQueue
            ? queueFlight.inMilliseconds
            : queue && sharedMotion
            ? 420
            : sharedTab || entering
            ? 400
            : id == PageId.aiSettings
            ? 280
            : id == PageId.search
            ? 260
            : 300,
      ),
      reverseTransitionDuration: Duration(
        milliseconds: disabled
            ? 0
            : player
            ? (sharedMotion ? 550 : 360)
            : playerQueue
            ? 560
            : queue && sharedMotion
            ? 325
            : sharedTab || id == PageId.welcome
            ? 400
            : 280,
      ),
      pageBuilder: (context, animation, secondary) {
        if (!desktopTab) {
          return ListenableBuilder(
            listenable: TickerMode.valuesOf(context).enabled
                ? app
                : app.routeChanges,
            builder: (context, _) => _Scene(app, id, entryHero, lifted: lifted),
          );
        }
        // Hero measures from the route subtree. Keep the rail inside that
        // coordinate system, including when the previous route is offstage.
        // The rail remains fixed. Only the incoming scene changes exposure.
        final exposure = animation.drive(CurveTween(curve: filmEase));
        return Stack(
          fit: StackFit.expand,
          children: [
            Positioned.fill(
              // Only the wall and the catalogue have full-window artwork.
              left: id == PageId.home || id == PageId.library
                  ? 0
                  : desktopRailWidth,
              child: FadeTransition(
                opacity: exposure,
                child: ClipRect(
                  child: ScaleTransition(
                    scale: Tween<double>(
                      begin: 1.016,
                      end: 1,
                    ).animate(exposure),
                    child: _DesktopTabScene(app, id),
                  ),
                ),
              ),
            ),
            Positioned(
              left: 0,
              top: 0,
              bottom: 0,
              width: desktopRailWidth,
              child: _DesktopRail(app, id),
            ),
          ],
        );
      },
      transitionsBuilder: (context, animation, secondary, child) {
        if (coversPlayer) {
          // The new page is still transparent while the panel slides out.
          child = Offstage(offstage: animation.value == 0, child: child);
        }
        if (phone && (player || queue)) {
          final route = ModalRoute.of(context)! as _PipoRoute;
          return _PhoneSheet(
            route: route,
            animation: animation,
            queue: queue,
            dockQueue: queue && !playerQueue,
            child: child,
          );
        }
        final progress = animation.drive(
          CurveTween(
            curve: player
                ? (animation.status == AnimationStatus.reverse
                      ? closeCurve
                      : flipCurve)
                : phone && _phoneTab(id)
                ? filmEase
                : _pageCurve,
          ),
        );
        if (phone &&
            _phoneTab(id) &&
            !ModalRoute.of(context)!.popGestureInProgress) {
          // The player is already opaque during the last part of the flight.
          // Keep the source laid out for Hero but stop painting its wall and
          // live glass. Any reverse or interactive drag reveals it immediately.
          final covered =
              id == PageId.home &&
              secondary.status.isForwardOrCompleted &&
              secondary.value >= _PhoneSheet.exposure.end &&
              app.page == PageId.player &&
              app.stack.length > 1 &&
              app.stack[app.stack.length - 2] == id;
          return FadeTransition(
            opacity: covered ? kAlwaysDismissedAnimation : progress,
            child: id == PageId.home
                ? TickerMode(enabled: !covered, child: child)
                : child,
          );
        }
        if (chatOverlay || room) {
          return FadeTransition(opacity: progress, child: child);
        }
        if (player || queue) {
          // Expose the destination only after Hero has returned its child.
          final content = ExcludeSemantics(
            excluding: !animation.isCompleted,
            child: child,
          );
          // The dock panel and the full catalogue each own their reveal.
          if (queue && usesDesktopLayout) return content;
          if (player && usesDesktopLayout) {
            final value = animation.value;
            if (animation.status.isForwardOrCompleted) {
              closingFrom = null;
            } else if (animation.status == AnimationStatus.reverse &&
                previous != null &&
                _hasNavigation(previous) &&
                app.current != null &&
                !disabled) {
              closingFrom ??= value;
            }
            final start = closingFrom;
            return desktopPlayerTransition(
              context,
              content,
              exposure: const Interval(
                0,
                .79,
                curve: filmEase,
              ).transform(start ?? value),
              collapse: start == null || start == 0
                  ? 0
                  : (1 - value / start).clamp(0.0, 1.0),
            );
          }
          return FadeTransition(
            opacity: progress,
            child: SlideTransition(
              position: Tween(
                begin: Offset(0, player ? .12 : .28),
                end: Offset.zero,
              ).animate(progress),
              child: content,
            ),
          );
        }
        if (desktopTab) return child;
        final route = ModalRoute.of(context)!;
        return AnimatedBuilder(
          animation: Listenable.merge([animation, secondary]),
          child: child,
          builder: (context, child) {
            if (route.popGestureInProgress) {
              final offset = 1 - animation.value - .085 * secondary.value;
              return FractionalTranslation(
                translation: Offset(offset, 0),
                child: child,
              );
            }
            final closing = animation.status == AnimationStatus.reverse;
            final p = closing
                ? 1 - _pageCurve.transform(1 - animation.value)
                : progress.value;
            final welcome = id == PageId.welcome;
            final rise = welcome
                ? -10.0
                : entering
                ? 14.0
                : 18.0;
            final alpha = welcome
                ? p
                : entering
                ? 1.0
                : ((p - .22) / .75).clamp(0.0, 1.0);
            return ColoredBox(
              color: welcome || entering
                  ? Colors.transparent
                  : appBackground.withValues(alpha: (p / .62).clamp(0.0, 1.0)),
              child: Transform.translate(
                offset: Offset(0, rise * (1 - p)),
                child: Opacity(opacity: alpha, child: child),
              ),
            );
          },
        );
      },
    );
  }
}

// The rail, dock and foreground overlays respond to navigation. Keep the
// expensive tab body intact when a queue or another page covers it. Real
// changes made offstage are applied before the first frame on return.
class _DesktopTabScene extends StatefulWidget {
  const _DesktopTabScene(this.app, this.page);
  final AppState app;
  final PageId page;
  @override
  State<_DesktopTabScene> createState() => _DesktopTabSceneState();
}

class _DesktopTabSceneState extends State<_DesktopTabScene> {
  late int _route;
  bool _visible = false;
  Widget? _body;
  Widget? _scene;

  @override
  void initState() {
    super.initState();
    _route = widget.app.routeChanges.value;
    widget.app.addListener(_update);
  }

  void _update() {
    final route = widget.app.routeChanges.value;
    if (route == _route) _body = null;
    _route = route;
    if (_visible) setState(() {});
  }

  @override
  void dispose() {
    widget.app.removeListener(_update);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    _visible = TickerMode.valuesOf(context).enabled;
    if (!_visible && _scene != null) return _scene!;
    final app = widget.app;
    final page = widget.page;
    _body ??= switch (page) {
      PageId.settings => EntryPage(app, page: page),
      PageId.chat => AssistantPage(app),
      _ => BrowsePage(app, page: page),
    };
    return _scene = _Scene(app, page, null, tabBody: _body);
  }
}

class _Scene extends StatelessWidget {
  const _Scene(this.app, this.page, this.hero, {this.tabBody, this.lifted});
  final GlobalKey? lifted;
  final AppState app;
  final PageId page;
  final String? hero;
  final Widget? tabBody;
  @override
  Widget build(BuildContext context) {
    if (page == PageId.together) return RoomDialog(app.room);
    final phone = phoneLayout(context);
    if (page == PageId.chat && !usesDesktopLayout && !phone) {
      // The tablet overlay bypasses the phone/desktop Scaffold below.
      return Padding(
        padding: EdgeInsets.only(
          bottom: MediaQuery.viewInsetsOf(context).bottom,
        ),
        child: AssistantPage(app),
      );
    }
    if (page == PageId.queue) {
      final queue = QueuePage(
        app,
        key: lifted,
        heroTag: hero,
        roomPlayback: app.room.active,
        overPlayer:
            app.stack.length > 1 &&
            app.stack[app.stack.length - 2] == PageId.player,
      );
      return phone
          ? AnnotatedRegion<SystemUiOverlayStyle>(
              value: _phoneOverlayStyle,
              child: queue,
            )
          : queue;
    }
    final phoneChat = phone && page == PageId.chat;
    final respectKeyboard =
        !phone ||
        (!phoneChat &&
            page != PageId.library &&
            page != PageId.player &&
            page != PageId.home);
    final keyboard =
        respectKeyboard && MediaQuery.viewInsetsOf(context).bottom > 0;
    final size = MediaQuery.sizeOf(context);
    final wide = size.width >= 760;
    final tabs = _hasNavigation(page);
    final dock =
        app.current != null &&
        [
          PageId.home,
          PageId.library,
          PageId.search,
          PageId.settings,
        ].contains(page);
    final wall = page == PageId.home && !wide && size.height > size.width;
    Widget content =
        tabBody ??
        switch (page) {
          PageId.welcome ||
          PageId.login ||
          PageId.settings ||
          PageId.aiSettings => EntryPage(app, page: page),
          PageId.chat => AssistantPage(app, phone: phone),
          PageId.player => PlayerPage(
            app,
            heroTag: hero,
            initialLyrics: app.playerStartsWithLyrics,
            onListeningVisible: app.setPlayerVisible,
            onKeepScreenOn: phone ? _keepPlayerScreenOn : null,
          ),
          _ => BrowsePage(
            app,
            page: page,
            libraryFooter: phone && page == PageId.library && !keyboard
                ? (motion, edge) =>
                      _PhoneFooter(app, page, motion: motion, edge: edge)
                : null,
          ),
        };
    if (usesDesktopLayout && page != PageId.home && page != PageId.player) {
      content = Padding(
        padding: EdgeInsets.only(
          top: desktopTitleInset,
          left: page == PageId.library ? desktopRailWidth : 0,
        ),
        child: content,
      );
    }
    if (tabs && usesDesktopLayout) {
      final library = page == PageId.library;
      final home = page == PageId.home;
      if (!library && !home) {
        content = HeroMode(enabled: false, child: content);
      }
      final dockBar = !keyboard && app.current != null ? _MiniDock(app) : null;
      final bar = isPadDevice && dockBar != null
          ? SafeArea(top: false, child: dockBar)
          : dockBar;
      final scene = Stack(
        fit: StackFit.expand,
        children: [
          content,
          if (home && app.home.isNotEmpty || page == PageId.chat)
            const IgnorePointer(
              child: RepaintBoundary(child: CustomPaint(painter: FilmGrain())),
            ),
          if (home && bar != null)
            Align(
              alignment: Alignment.bottomCenter,
              child: Padding(
                padding: const EdgeInsets.only(left: desktopRailWidth),
                child: bar,
              ),
            ),
        ],
      );
      content = ColoredBox(
        color: DesktopPalette.background,
        child: Column(
          children: [
            Expanded(
              child: isPadDevice && !home && bar == null
                  ? SafeArea(top: false, child: scene)
                  : scene,
            ),
            if (!home && bar != null)
              Padding(
                padding: EdgeInsets.only(left: library ? desktopRailWidth : 0),
                child: bar,
              ),
          ],
        ),
      );
    } else if (phone && (tabs || page == PageId.chat)) {
      final rail = phoneRailInset(context);
      final footer = _PhoneFooter(app, page);
      if (page == PageId.home) {
        content = Stack(
          fit: StackFit.expand,
          children: [
            content,
            const IgnorePointer(
              child: RepaintBoundary(child: CustomPaint(painter: FilmGrain())),
            ),
            if (!keyboard)
              Align(alignment: Alignment.bottomCenter, child: footer),
          ],
        );
      } else if (phoneChat) {
        content = _PhoneChatViewport(footer: footer, child: content);
      } else if (page != PageId.library) {
        content = ColoredBox(
          color: DesktopPalette.background,
          child: Column(
            children: [
              Expanded(child: content),
              if (!keyboard) footer,
            ],
          ),
        );
      }
      // Keep the same scene, scroll positions, text fields and dock key when
      // rotating. Only the wall paints underneath the translucent side rail.
      if (page != PageId.home) {
        content = SafeArea(
          left: rail > 0,
          top: false,
          right: false,
          bottom: false,
          minimum: EdgeInsets.only(left: rail),
          child: content,
        );
      }
      content = Stack(
        fit: StackFit.expand,
        children: [
          content,
          if (rail > 0)
            Positioned(
              left: 0,
              width: rail,
              top: 0,
              bottom: 0,
              child: _DesktopRail(app, page, phone: true),
            ),
        ],
      );
    } else if (tabs) {
      final bottom = Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          if (dock) SafeArea(top: false, bottom: wide, child: _MiniDock(app)),
          if (!wide) _Tabs(app, wall: wall),
        ],
      );
      content = Row(
        children: [
          if (wide) _Rail(app),
          Expanded(
            child: wall
                ? Stack(
                    fit: StackFit.expand,
                    children: [
                      content,
                      if (!keyboard)
                        Align(alignment: Alignment.bottomCenter, child: bottom),
                    ],
                  )
                : Column(
                    children: [
                      Expanded(child: content),
                      if (!keyboard) bottom,
                    ],
                  ),
          ),
        ],
      );
    }
    // Keep the page mounted when the keyboard or a player covers it.
    // Back gestures also stay disabled while chat handles its own inset.
    if (!isDesktop &&
        !(isPadDevice && tabs) &&
        page != PageId.player &&
        app.stack.indexOf(page) > 0) {
      content = _BackEdge(
        enabled: !keyboard,
        watchKeyboard: phoneChat,
        child: content,
      );
    }
    return AnnotatedRegion<SystemUiOverlayStyle>(
      value: phone
          ? _phoneOverlayStyle
          : page == PageId.welcome
          ? SystemUiOverlayStyle.dark
          : SystemUiOverlayStyle.light,
      child: Scaffold(
        resizeToAvoidBottomInset: respectKeyboard,
        body: Stack(
          fit: StackFit.expand,
          children: [
            content,
            if (page == app.page && page != PageId.welcome)
              Positioned(
                left: 0,
                right: 0,
                top: 0,
                child: DistillStatusChip(app.listening),
              ),
            if (page == app.page && page != PageId.chat)
              ListenableBuilder(
                listenable: assistantActivity(app),
                builder: (context, _) {
                  if (!assistantActive(app)) return const SizedBox.shrink();
                  return AssistantLiveOverlay(app);
                },
              ),
          ],
        ),
      ),
    );
  }
}

// The route owns the controller so a partial drag exposes the live previous
// page without duplicating a widget tree, taking screenshots or redoing layout.
class _PipoRoute extends PageRouteBuilder<void> with PlayerTransportRoute {
  _PipoRoute({
    required super.settings,
    required super.opaque,
    required this.playerMotion,
    required this.coversPlayer,
    required super.barrierDismissible,
    required super.barrierLabel,
    required super.barrierColor,
    required Duration transitionDuration,
    required Duration reverseTransitionDuration,
    required super.pageBuilder,
    required super.transitionsBuilder,
  }) : super(
         transitionDuration: coversPlayer && transitionDuration > Duration.zero
             ? transitionDuration + playerPanelExit
             : transitionDuration,
         reverseTransitionDuration:
             playerMotion && reverseTransitionDuration > Duration.zero
             ? reverseTransitionDuration + playerPanelExit
             : reverseTransitionDuration,
       );

  @override
  final bool playerMotion;
  @override
  final bool coversPlayer;

  @override
  Widget buildModalBarrier() {
    // Both the dock panel and the phone catalogue leave the controls live.
    if (sharedDesktopStyle && !opaque && settings.name == PageId.queue.name) {
      return const SizedBox.shrink();
    }
    return super.buildModalBarrier();
  }

  bool _tracking = false;
  void startDrag() {
    if (!isCurrent || isFirst || !controller!.isCompleted || _tracking) return;
    _tracking = true;
    beginPlayerDrag();
    navigator!.didStartUserGesture();
  }

  void drag(double fraction) {
    if (_tracking && reverseTransitionDuration != Duration.zero) {
      controller!.value = (1 - fraction).clamp(.001, 1.0);
    }
  }

  // Hero records the navigator's original size. Settle in the direction the
  // route already chose before the rotated window lays out a new CD frame.
  void finishForRotation() {
    if (_tracking) release(false);
    final motion = controller;
    if (motion == null || !motion.isAnimating) return;
    motion.value = motion.status == AnimationStatus.reverse ? 0 : 1;
  }

  void release(bool back) {
    if (!_tracking) return;
    _tracking = false;
    final nav = navigator!;
    final animation = controller!;
    if (back && isCurrent) nav.pop();
    final closing = !isCurrent;
    final progress = closing ? animation.value : 1 - animation.value;
    final motion =
        sharedDesktopStyle &&
        (settings.name == PageId.player.name ||
            settings.name == PageId.queue.name);
    final settle = motion
        ? (closing
              ? (animation.reverseDuration ?? reverseTransitionDuration)
                    .inMilliseconds
              : 325)
        : (closing ? 280 : 240);
    final duration = reverseTransitionDuration == Duration.zero
        ? Duration.zero
        : Duration(milliseconds: (settle * progress).round());
    final finish = closing
        ? animation.animateBack(0, duration: duration, curve: _pageCurve)
        : animation.animateTo(1, duration: duration, curve: _pageCurve);
    finish.whenCompleteOrCancel(() {
      endPlayerDrag();
      if (nav.mounted) nav.didStopUserGesture();
    });
  }

  @override
  void dispose() {
    if (_tracking) navigator?.didStopUserGesture();
    super.dispose();
  }
}

class _EdgeDrag extends HorizontalDragGestureRecognizer {
  @override
  bool isPointerAllowed(PointerEvent event) =>
      event.localPosition.dx <= 56 && super.isPointerAllowed(event);
}

class _BackEdge extends StatefulWidget {
  const _BackEdge({
    required this.enabled,
    required this.watchKeyboard,
    required this.child,
  });
  final bool enabled, watchKeyboard;
  final Widget child;
  @override
  State<_BackEdge> createState() => _BackEdgeState();
}

class _BackEdgeState extends State<_BackEdge> with _RouteDragViewport {
  double distance = 0;
  @override
  Widget build(BuildContext context) {
    final route = ModalRoute.of(context)! as _PipoRoute;
    final width = MediaQuery.sizeOf(context).width;
    return RawGestureDetector(
      behavior: HitTestBehavior.translucent,
      gestures: {
        if (widget.enabled &&
            route.isCurrent &&
            (!widget.watchKeyboard ||
                MediaQuery.viewInsetsOf(context).bottom == 0))
          _EdgeDrag: GestureRecognizerFactoryWithHandlers<_EdgeDrag>(
            _EdgeDrag.new,
            (recognizer) {
              recognizer
                ..dragStartBehavior = DragStartBehavior.down
                ..onStart = (_) {
                  _dragRoute = route;
                  distance = 0;
                  route.startDrag();
                }
                ..onUpdate = (details) {
                  if (_dragRoute != route) return;
                  distance = (distance + details.delta.dx).clamp(0.0, width);
                  route.drag(distance / width);
                }
                ..onEnd = (details) {
                  if (_dragRoute != route) return;
                  _dragRoute = null;
                  final speed = details.primaryVelocity ?? 0;
                  route.release(
                    speed >= -850 &&
                        (distance >= width * .33 ||
                            distance >= 24 && speed > 850),
                  );
                }
                ..onCancel = _cancelDrag;
            },
          ),
      },
      child: widget.child,
    );
  }
}
