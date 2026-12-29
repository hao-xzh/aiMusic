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
import 'desktop_disc.dart' show desktopRailWidth, desktopTitleInset;
import 'desktop_film.dart';
import 'listening.dart';
import 'player.dart';
import 'room.dart';

part 'navigation.dart';
part 'desktop_bar.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  final app = AppState();
  await app.initialize();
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
    _shortcuts.setMethodCallHandler((call) async {
      if (call.method == 'search') _search();
    });
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    app.setForeground(state == AppLifecycleState.resumed);
  }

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
      dragDevices: {
        PointerDeviceKind.mouse,
        PointerDeviceKind.touch,
        PointerDeviceKind.trackpad,
        PointerDeviceKind.stylus,
      },
    ),
    theme: ThemeData(
      brightness: Brightness.dark,
      scaffoldBackgroundColor: appBackground,
      canvasColor: appBackground,
      colorScheme: ColorScheme.dark(
        primary: Platform.isMacOS ? DesktopPalette.gold : mint,
        onPrimary: Platform.isMacOS
            ? DesktopPalette.background
            : const Color(0xff062014),
        secondary: Platform.isMacOS ? DesktopPalette.orange : mint,
        surface: appBackground,
        onSurface: Platform.isMacOS ? DesktopPalette.paper : ink,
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
        const SingleActivator(LogicalKeyboardKey.keyF, meta: true): _search,
        const SingleActivator(LogicalKeyboardKey.arrowRight, meta: true):
            app.next,
        const SingleActivator(LogicalKeyboardKey.arrowLeft, meta: true):
            app.previous,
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

  Widget _withQueueTransition(Widget navigator) => Platform.isMacOS
      ? DesktopQueueTransition(app: app, child: navigator)
      : navigator;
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
    return IgnorePointer(
      child: SafeArea(
        bottom: false,
        child: Padding(
          padding: EdgeInsets.fromLTRB(16, Platform.isMacOS ? 5 : 14, 16, 12),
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
                      color: const Color(0xd11a1d2b),
                      borderRadius: BorderRadius.circular(18),
                      border: Border.all(color: const Color(0x33ffffff)),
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
                        style: const TextStyle(
                          inherit: false,
                          fontSize: 14,
                          height: 1.4,
                          fontWeight: FontWeight.w500,
                          color: Colors.white,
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
  PageId.chat => Platform.isMacOS,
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
    final previous = Platform.isMacOS && player && app.stack.length > 1
        ? app.stack[app.stack.length - 2]
        : null;
    final entryHero =
        hero ??
        switch (previous) {
          PageId.home => 'case:${app.current?.key}',
          PageId.chat ||
          PageId.taste ||
          PageId.search ||
          PageId.settings => 'mini:${app.current?.key}',
          _ => null,
        };
    final queue = id == PageId.queue;
    final desktopTab = Platform.isMacOS && _hasNavigation(id);
    final room = id == PageId.together;
    final chatOverlay = id == PageId.chat && !desktopTab;
    final disabled = MediaQuery.disableAnimationsOf(context);
    double? closingFrom;
    return _PipoRoute(
      settings: this,
      opaque: !(chatOverlay || room || queue),
      barrierDismissible: room,
      barrierLabel: room ? '关闭' : null,
      barrierColor: room ? Colors.black54 : null,
      transitionDuration: Duration(
        milliseconds: disabled
            ? 0
            : player
            ? (Platform.isMacOS ? 700 : 460)
            : queue && Platform.isMacOS
            ? 420
            : desktopTab || entering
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
            ? (Platform.isMacOS ? 550 : 360)
            : queue && Platform.isMacOS
            ? 325
            : desktopTab || id == PageId.welcome
            ? 400
            : 280,
      ),
      pageBuilder: (context, animation, secondary) {
        if (!desktopTab) {
          return ListenableBuilder(
            listenable: TickerMode.valuesOf(context).enabled
                ? app
                : app.routeChanges,
            builder: (context, _) => _Scene(app, id, entryHero),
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
        final progress = animation.drive(
          CurveTween(
            curve: player
                ? (animation.status == AnimationStatus.reverse
                      ? closeCurve
                      : flipCurve)
                : _pageCurve,
          ),
        );
        if (chatOverlay || room) {
          return FadeTransition(opacity: progress, child: child);
        }
        if (player || queue) {
          // Expose the destination only after Hero has returned its child.
          final content = ExcludeSemantics(
            excluding: !animation.isCompleted,
            child: child,
          );
          // The queue expands above the existing controls, within its route.
          if (queue && Platform.isMacOS) return content;
          if (player && Platform.isMacOS) {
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
              MediaQuery.sizeOf(context),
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
  const _Scene(this.app, this.page, this.hero, {this.tabBody});
  final AppState app;
  final PageId page;
  final String? hero;
  final Widget? tabBody;
  @override
  Widget build(BuildContext context) {
    if (page == PageId.together) return RoomDialog(app.room);
    if (page == PageId.chat && !Platform.isMacOS) return AssistantPage(app);
    if (page == PageId.queue) {
      return QueuePage(
        app,
        heroTag: hero,
        roomPlayback: app.room.active,
        overPlayer:
            app.stack.length > 1 &&
            app.stack[app.stack.length - 2] == PageId.player,
      );
    }
    final keyboard = MediaQuery.viewInsetsOf(context).bottom > 0;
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
          PageId.chat => AssistantPage(app),
          PageId.player => PlayerPage(
            app,
            heroTag: hero,
            initialLyrics: app.playerStartsWithLyrics,
            onListeningVisible: app.setPlayerVisible,
          ),
          _ => BrowsePage(app, page: page),
        };
    if (Platform.isMacOS && page != PageId.home && page != PageId.player) {
      content = Padding(
        padding: EdgeInsets.only(
          top: desktopTitleInset,
          left: page == PageId.library ? desktopRailWidth : 0,
        ),
        child: content,
      );
    }
    if (tabs && Platform.isMacOS) {
      final library = page == PageId.library;
      final home = page == PageId.home;
      if (!library && !home) {
        content = HeroMode(enabled: false, child: content);
      }
      final bar = !keyboard && app.current != null ? _MiniDock(app) : null;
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
            Expanded(child: scene),
            if (!home && bar != null)
              Padding(
                padding: EdgeInsets.only(left: library ? desktopRailWidth : 0),
                child: bar,
              ),
          ],
        ),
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
    if (!Platform.isMacOS &&
        !keyboard &&
        app.stack.length > 1 &&
        page == app.page &&
        page != PageId.player) {
      content = _BackEdge(child: content);
    }
    return AnnotatedRegion<SystemUiOverlayStyle>(
      value: page == PageId.welcome
          ? SystemUiOverlayStyle.dark
          : SystemUiOverlayStyle.light,
      child: Scaffold(
        resizeToAvoidBottomInset: true,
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
class _PipoRoute extends PageRouteBuilder<void> {
  _PipoRoute({
    required super.settings,
    required super.opaque,
    required super.barrierDismissible,
    required super.barrierLabel,
    required super.barrierColor,
    required super.transitionDuration,
    required super.reverseTransitionDuration,
    required super.pageBuilder,
    required super.transitionsBuilder,
  });

  @override
  Widget buildModalBarrier() {
    // The expanded queue supplies its own outside-tap region. The original
    // transport below it must keep receiving pointer and accessibility input.
    if (Platform.isMacOS && settings.name == PageId.queue.name) {
      return const SizedBox.shrink();
    }
    return super.buildModalBarrier();
  }

  bool _tracking = false;
  void startDrag() {
    if (!isCurrent || isFirst || !controller!.isCompleted || _tracking) return;
    _tracking = true;
    navigator!.didStartUserGesture();
  }

  void drag(double fraction) {
    if (_tracking && transitionDuration != Duration.zero) {
      controller!.value = (1 - fraction).clamp(.001, 1.0);
    }
  }

  void release(bool back) {
    if (!_tracking) return;
    _tracking = false;
    final nav = navigator!;
    final animation = controller!;
    if (back && isCurrent) nav.pop();
    final closing = !isCurrent;
    final progress = closing ? animation.value : 1 - animation.value;
    final duration = transitionDuration == Duration.zero
        ? Duration.zero
        : Duration(milliseconds: ((closing ? 280 : 240) * progress).round());
    final finish = closing
        ? animation.animateBack(0, duration: duration, curve: _pageCurve)
        : animation.animateTo(1, duration: duration, curve: _pageCurve);
    finish.whenCompleteOrCancel(() {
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
  const _BackEdge({required this.child});
  final Widget child;
  @override
  State<_BackEdge> createState() => _BackEdgeState();
}

class _BackEdgeState extends State<_BackEdge> {
  double distance = 0;
  @override
  Widget build(BuildContext context) {
    final route = ModalRoute.of(context)! as _PipoRoute;
    final width = MediaQuery.sizeOf(context).width;
    return RawGestureDetector(
      behavior: HitTestBehavior.translucent,
      gestures: {
        _EdgeDrag: GestureRecognizerFactoryWithHandlers<_EdgeDrag>(
          _EdgeDrag.new,
          (recognizer) {
            recognizer
              ..dragStartBehavior = DragStartBehavior.down
              ..onStart = (_) {
                distance = 0;
                route.startDrag();
              }
              ..onUpdate = (details) {
                distance = (distance + details.delta.dx).clamp(0.0, width);
                route.drag(distance / width);
              }
              ..onEnd = (details) {
                final speed = details.primaryVelocity ?? 0;
                route.release(
                  speed >= -850 &&
                      (distance >= width * .33 ||
                          distance >= 24 && speed > 850),
                );
              }
              ..onCancel = () => route.release(false);
          },
        ),
      },
      child: widget.child,
    );
  }
}
