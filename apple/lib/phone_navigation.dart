part of 'main.dart';

const _phoneOverlayStyle = SystemUiOverlayStyle(
  statusBarColor: Colors.transparent,
  statusBarIconBrightness: Brightness.light,
  statusBarBrightness: Brightness.dark,
  systemStatusBarContrastEnforced: false,
  systemNavigationBarColor: Colors.transparent,
  systemNavigationBarIconBrightness: Brightness.light,
);

const _phoneSystemUi = MethodChannel('app.pipo.flutter/system_ui');

// The previous player route can finish disposing after its replacement.
// Only the page currently showing landscape lyrics may release the screen.
Object? _landscapeLyricsOwner;

void _showLandscapeLyrics(Object owner, bool visible) {
  if (visible) {
    if (identical(_landscapeLyricsOwner, owner)) return;
    _landscapeLyricsOwner = owner;
  } else {
    if (!identical(_landscapeLyricsOwner, owner)) return;
    _landscapeLyricsOwner = null;
  }
  unawaited(_syncLyricsScreen());
}

Future<void> _syncLyricsScreen() async {
  final awake =
      _landscapeLyricsOwner != null &&
      WidgetsBinding.instance.lifecycleState == AppLifecycleState.resumed;
  try {
    await _phoneSystemUi.invokeMethod<void>('setKeepScreenOn', awake);
  } on MissingPluginException {
    // The audio engine may outlive the Activity. Reapply on resume.
  } on PlatformException catch (error) {
    debugPrint('Pipo lyrics screen: ${error.code}');
  }
}

Future<void> _setPhoneStatusBar(bool hidden) async {
  try {
    if (Platform.isAndroid) {
      // Keep edge-to-edge and the navigation bar. Only change status insets.
      await _phoneSystemUi.invokeMethod<void>('setStatusBarHidden', hidden);
    } else if (Platform.isIOS) {
      await SystemChrome.setEnabledSystemUIMode(
        SystemUiMode.manual,
        overlays: hidden
            ? const [SystemUiOverlay.bottom]
            : SystemUiOverlay.values,
      );
    }
  } on MissingPluginException {
    // A retained audio engine may briefly have no attached activity.
  } on PlatformException catch (error) {
    debugPrint('Pipo status bar: ${error.code}');
  }
}

bool _phoneTab(PageId page) =>
    page == PageId.chat || (_hasNavigation(page) && page != PageId.settings);

class _PhoneFooter extends StatelessWidget {
  const _PhoneFooter(this.app, this.page, {this.motion, this.edge});
  final AppState app;
  final PageId page;
  final Animation<double>? motion, edge;

  @override
  Widget build(BuildContext context) {
    final landscape = phoneLandscape(context);
    final dock = app.current == null ? null : _MiniDock(app, phone: true);
    final duration = MediaQuery.disableAnimationsOf(context)
        ? Duration.zero
        : const Duration(milliseconds: 235);
    Widget tab(PageId id, String label, IconData icon) {
      final selected = page == id;
      return Expanded(
        child: Semantics(
          button: true,
          selected: selected,
          label: label,
          excludeSemantics: true,
          onTap: () => app.go(id),
          child: _Press(
            action: () => app.go(id),
            child: TweenAnimationBuilder<double>(
              tween: Tween(end: selected ? 1 : 0),
              duration: duration,
              curve: _pageCurve,
              builder: (_, value, _) {
                final color = Color.lerp(
                  DesktopPalette.muted,
                  DesktopPalette.gold,
                  value,
                )!;
                return Column(
                  mainAxisAlignment: MainAxisAlignment.center,
                  children: [
                    Transform.translate(
                      offset: Offset(0, -2 * value),
                      child: id == PageId.home
                          ? SvgPicture.asset(
                              'assets/pipo_vinyl_icon.svg',
                              width: 23,
                              height: 23,
                              colorFilter: ColorFilter.mode(
                                color,
                                BlendMode.srcIn,
                              ),
                            )
                          : Icon(icon, size: 23, color: color),
                    ),
                    const SizedBox(height: 3),
                    Text(
                      label,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(
                        color: color,
                        fontSize: 11,
                        fontWeight: FontWeight.w500,
                      ),
                    ),
                  ],
                );
              },
            ),
          ),
        ),
      );
    }

    final tabs = landscape
        ? null
        : SizedBox(
            height: 58,
            child: Row(
              children: [
                for (final (id, label, icon) in _destinations.take(4))
                  tab(id, label, icon),
                tab(PageId.chat, '助手', Icons.auto_awesome_rounded),
              ],
            ),
          );
    // Keep the dock in the same slot on rotation, including while a queue
    // popup is measuring it. Landscape navigation lives entirely on the rail.
    final reveal = motion;
    final swipe = edge;
    return SafeArea(
      top: false,
      minimum: EdgeInsets.only(
        left: page == PageId.home ? phoneRailInset(context) : 0,
      ),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          ?dock,
          if (tabs != null)
            if (reveal == null || swipe == null)
              tabs
            else
              AnimatedBuilder(
                animation: Listenable.merge([reveal, swipe]),
                child: tabs,
                builder: (_, menu) {
                  final progress =
                      _pageCurve.transform(reveal.value) * (1 - swipe.value);
                  return ClipRect(
                    child: Align(
                      alignment: Alignment.topCenter,
                      heightFactor: 1 - progress,
                      child: IgnorePointer(
                        ignoring: progress > 0,
                        child: Opacity(opacity: 1 - progress, child: menu),
                      ),
                    ),
                  );
                },
              ),
        ],
      ),
    );
  }
}

// A drag measured against the previous window must not dismiss the
// reflowed page when the original pointer is released after rotation.
mixin _RouteDragViewport<T extends StatefulWidget> on State<T> {
  PhoneViewport? _viewport;
  _PipoRoute? _dragRoute;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (!phoneLayout(context)) return;
    final viewport = phoneViewportOf(context);
    final route = _dragRoute;
    if (route != null && _viewport != viewport) {
      _dragRoute = null;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted && _dragRoute == null && route.navigator != null) {
          route.release(false);
        }
      });
    }
    _viewport = viewport;
  }

  void _cancelDrag() {
    _dragRoute?.release(false);
    _dragRoute = null;
  }
}

// Drive the actual route, including its Hero, so reversing a drag never
// rebuilds the underlying page or requires an extra snapshot of the screen.
class _PhoneSheet extends StatefulWidget {
  const _PhoneSheet({
    required this.route,
    required this.animation,
    required this.queue,
    required this.dockQueue,
    required this.child,
  });
  final _PipoRoute route;
  final Animation<double> animation;
  final bool queue;
  final bool dockQueue;
  final Widget child;

  @override
  State<_PhoneSheet> createState() => _PhoneSheetState();
}

class _PhoneSheetState extends State<_PhoneSheet>
    with _RouteDragViewport, WidgetsBindingObserver {
  double _distance = 0;
  late double _travel;
  bool _blocked = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void didChangeMetrics() {
    final before = _viewport?.$1;
    final after =
        WidgetsBinding.instance.platformDispatcher.implicitView?.physicalSize;
    if (before == null ||
        after == null ||
        after.isEmpty ||
        (before.width > before.height) == (after.width > after.height)) {
      return;
    }
    _dragRoute = null;
    widget.route.finishForRotation();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final route = widget.route;
    return AnimatedBuilder(
      animation: widget.animation,
      child: GestureDetector(
        behavior: widget.queue && !widget.dockQueue
            ? HitTestBehavior.deferToChild
            : HitTestBehavior.translucent,
        onVerticalDragStart: (_) {
          _dragRoute = route;
          _distance = 0;
          // The queue measures the rotated dock after layout. Read the latest
          // travel at touch-down and keep it fixed through this gesture.
          _travel = widget.dockQueue
              ? QueuePage.popupTravel(context)
              : MediaQuery.sizeOf(context).height;
          _blocked = route.popDisposition == RoutePopDisposition.doNotPop;
          if (!_blocked) route.startDrag();
        },
        onVerticalDragUpdate: (event) {
          if (_dragRoute != route) return;
          _distance = (_distance + event.delta.dy).clamp(0.0, _travel);
          if (!_blocked) route.drag(_distance / _travel);
        },
        onVerticalDragEnd: (event) {
          if (_dragRoute != route) return;
          _dragRoute = null;
          final speed = event.primaryVelocity ?? 0;
          final back =
              speed > -650 &&
              (_distance > _travel * .23 || (_distance > 12 && speed > 620));
          if (_blocked) {
            if (back && route.isCurrent) route.navigator?.maybePop();
          } else {
            route.release(back);
          }
        },
        onVerticalDragCancel: _cancelDrag,
        child: widget.child,
      ),
      builder: (_, sheet) {
        // The catalogue owns its reveal. Moving the whole route would also
        // slide the dock anchor and displace the destination of its Hero.
        if (widget.queue) return sheet!;
        final value = widget.animation.value;
        final drag = route.popGestureInProgress;
        final exposure = const Interval(
          0,
          .79,
          curve: filmEase,
        ).transform(value);
        return FractionalTranslation(
          translation: Offset(0, drag ? 1 - value : 0),
          child: Opacity(opacity: drag ? 1 : exposure, child: sheet),
        );
      },
    );
  }
}
