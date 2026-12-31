part of '../player.dart';

// A queue is an overlay, so matching Heroes on push/pop would also take the
// playing cover out of its page on an ordinary open or close. Only a committed
// change of song creates a one-way flight, above both navigator routes.
class DesktopQueueTransition extends StatefulWidget {
  const DesktopQueueTransition({
    super.key,
    required this.app,
    required this.child,
    this.onQueueDrag,
  });
  final Pipo app;
  final Widget child;
  final VoidCallback Function()? onQueueDrag;

  @override
  State<DesktopQueueTransition> createState() => _DesktopQueueTransitionState();
}

class _DesktopQueueTransitionState extends State<DesktopQueueTransition>
    with TickerProviderStateMixin {
  late final _spin = AnimationController(vsync: this, duration: _spinPeriod);
  final _cover = ValueNotifier<String>('');
  final _miniPrint = _UpcomingPrint(fullSize: false);
  bool _motion = false;
  bool _currentRoute = true;
  PhoneViewport? _viewport;

  @override
  void initState() {
    super.initState();
    widget.app.addListener(_updateSpin);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _currentRoute = _macPlayer || (ModalRoute.isCurrentOf(context) ?? true);
    _motion =
        !MediaQuery.disableAnimationsOf(context) &&
        TickerMode.valuesOf(context).enabled;
    if (isMobilePlatform) {
      final viewport = phoneViewportOf(context);
      if ((_viewport != null && _viewport != viewport) || !_motion) {
        _progress.stop();
      }
      if (isPadDevice && _viewport != viewport && _dockView != null) {
        _measureAfterLayout();
      }
      _viewport = viewport;
    }
    _updateSpin();
  }

  @override
  void didUpdateWidget(DesktopQueueTransition oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.app == widget.app) return;
    oldWidget.app.removeListener(_updateSpin);
    widget.app.addListener(_updateSpin);
    _updateSpin();
  }

  void _updateSpin() {
    final app = widget.app;
    if (isPadDevice && _dockPage != app.page) {
      _dockPage = app.page;
      // A tab may have been sliding into place at first layout. Capture the
      // final resting bounds on navigation, never on every flight frame.
      if (_dockView != null &&
          (app.page == PageId.player || app.page == PageId.queue)) {
        if (SchedulerBinding.instance.schedulerPhase ==
            SchedulerPhase.persistentCallbacks) {
          _measureAfterLayout();
        } else {
          measureDock();
        }
      }
    }
    if (_awaitingJump && app.page != PageId.queue) {
      _awaitingJump = false;
      _operation++;
      _waitingCover = null;
    }
    final key = app.current?.key;
    if (previewing.value != null && previewing.value != key) {
      // A track can end while the pointer still holds the catalogue open.
      // Retire only the old print. The overlay still owns the lift.
      previewStart = null;
      previewing.value = null;
    }
    _cover.value = app.artworkTrack?.cover ?? '';
    // A new print dissolves on the same rotating disc. Reset only when
    // playback has no current item, never halfway through a handoff.
    if (key == null && !_spin.isDismissed) _spin.reset();
    final visible = switch (app.page) {
      PageId.home ||
      PageId.library ||
      PageId.search ||
      PageId.taste ||
      PageId.chat ||
      PageId.queue ||
      PageId.settings ||
      PageId.player => true,
      _ => false,
    };
    final rotate = _motion && visible && key != null && app.playing;
    final dock =
        visible && app.page != PageId.player && app.page != PageId.queue;
    _miniPrint.schedule(
      context,
      dock && key != null ? app.nextArtworkTrack?.cover : null,
      current: _cover.value,
      stillNext: (source) =>
          mounted &&
          widget.app.page != PageId.player &&
          widget.app.page != PageId.queue &&
          widget.app.nextArtworkTrack?.cover == source,
    );
    if (rotate && !_spin.isAnimating) {
      _spin.repeat();
    } else if (!rotate && _spin.isAnimating) {
      _spin.stop();
    }
  }

  GlobalKey? liftedQueue;
  // The player is laid out before its transparent catalogue. Share the live
  // panel's laid-out extent, including its safe inset and compact wrapping.
  late final transportLink = LayerLink();
  final phoneControls = GlobalKey<_AutoHideTransportState>();
  _QueuePageState? playerCatalogue;
  final previewing = ValueNotifier<String?>(null);
  Rect? previewStart;
  final previewMotion = ValueNotifier<Animation<double>?>(null);
  late _FlightTurns previewTurns;

  void beginPreview(Animation<double> motion) {
    previewMotion.value = motion;
    final view = target.currentContext;
    final artwork = view?.widget;
    if (artwork is! _PlayingDisc) return;
    previewStart = _queueOrigin(view);
    if (previewStart == null) return;
    previewTurns = _FlightTurns(_spin.value, 1);
    previewing.value = artwork.track.key;
  }

  WeakReference<BuildContext>? _dockView;
  PageId? _dockPage;
  Rect? _dockBounds;
  PhoneViewport? _dockViewport;
  bool _dockMeasureScheduled = false;

  Rect? get dockBounds => _dockViewport == _viewport ? _dockBounds : null;

  // A tablet can show a tab bar or a rail. Remember the real glass rather
  // than assuming that either shell has the Mac dock's horizontal origin.
  void registerTabletDock(BuildContext view) {
    final old = _dockView?.target;
    final current = ModalRoute.isCurrentOf(view) ?? true;
    if (identical(old, view) || (!current && old?.mounted == true)) return;
    _dockView = WeakReference(view);
    _measureAfterLayout();
  }

  void _measureAfterLayout() {
    if (_dockMeasureScheduled) return;
    _dockMeasureScheduled = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _dockMeasureScheduled = false;
      if (mounted) measureDock();
    });
  }

  void captureDock(BuildContext view) {
    _dockView = WeakReference(view);
    measureDock();
  }

  void measureDock() {
    final view = _dockView?.target;
    final frame = view != null && view.mounted ? _queueOrigin(view) : null;
    _dockBounds = frame == null || isPadDevice
        ? frame
        : _phoneGlassInset.deflateRect(frame);
    _dockViewport = _viewport;
  }

  final target = GlobalKey(debugLabel: 'player artwork');
  final _moving = ValueNotifier<String?>(null);
  late final _progress = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 770),
  );
  Rect _start = Rect.zero;
  Rect? _end;
  bool _fromDisc = false;
  late _FlightTurns _flightTurns;
  Track? _incoming;
  int _operation = 0;
  bool _awaitingJump = false;
  Track? _waitingCover;
  Track? _previousCover;
  double _previousAngle = 0;

  Track? displayedTrack(Pipo app) =>
      app.page == PageId.queue && _waitingCover != null
      ? _waitingCover
      : app.artworkTrack;

  Future<void> play(
    Pipo app,
    int index,
    Rect? origin, {
    bool fromDisc = false,
  }) async {
    final next = app.queue.elementAtOrNull(index);
    final identity = app.queueItemIdentity(index);
    if (next == null || identity == null || app.page != PageId.queue) return;
    bool isCurrentItem() =>
        app.current?.key == next.key &&
        app.queueItemIdentity(app.index) == identity;
    final changed = next.key != app.current?.key;
    final animate =
        changed &&
        origin != null &&
        !origin.isEmpty &&
        !MediaQuery.disableAnimationsOf(context);
    final operation = ++_operation;
    if (isMobilePlatform && _moving.value != null) {
      _progress.stop();
      _clearFlight();
    }
    final viewport = _viewport;
    final previous = target.currentContext != null ? app.artworkTrack : null;
    final angle = _spin.value * 2 * math.pi;
    _waitingCover = animate ? app.artworkTrack : null;
    _awaitingJump = true;
    try {
      if (index == app.index) {
        if (!app.playing) await app.setPlaying(true);
      } else {
        await app.jump(index);
      }
    } finally {
      if (operation == _operation) {
        _waitingCover = null;
        _awaitingJump = false;
      }
    }
    if (!mounted ||
        _operation != operation ||
        app.page != PageId.queue ||
        app.index != index ||
        !isCurrentItem() ||
        (changed && !app.externalPlayback && !app.playing && !app.loading)) {
      return;
    }
    final startFlight = animate && _viewport == viewport;
    if (startFlight) {
      _progress.reset();
      _start = origin;
      _end = null;
      _previousCover = previous;
      _previousAngle = angle;
      _incoming = next;
      _fromDisc = fromDisc;
      _flightTurns = _FlightTurns(_spin.value, 0);
      _moving.value = next.key;
    }
    if (_macPlayer) {
      app.openQueuePlayer();
    } else {
      _openQueuePlayer(app);
    }
    if (!startFlight) return;
    void stopIfStale() {
      if (app.page != PageId.player || !isCurrentItem()) {
        _progress.stop();
      }
    }

    app.addListener(stopIfStale);
    try {
      // The player may already be underneath the queue, or may be inserted
      // here when the user entered from the dock. Read its actual layout.
      await WidgetsBinding.instance.endOfFrame;
      if (!mounted ||
          _operation != operation ||
          _viewport != viewport ||
          (isMobilePlatform && !_motion)) {
        return;
      }
      final view = target.currentContext;
      if (view == null || !view.mounted) return;
      final art = view.widget;
      if (art is! _PlayingDisc ||
          app.page != PageId.player ||
          !isCurrentItem()) {
        return;
      }
      _end = _queueOrigin(view);
      if (_end == null) return;
      await _progress.forward().orCancel;
    } on TickerCanceled {
      // A newer selection or disposal took over the animation.
    } finally {
      app.removeListener(stopIfStale);
      if (mounted && _operation == operation) _clearFlight();
    }
  }

  void _clearFlight() {
    _moving.value = null;
    _previousCover = null;
    _incoming = null;
    _end = null;
  }

  void _openQueuePlayer(Pipo app, {bool lyrics = false}) {
    final player = target.currentContext
        ?.findAncestorStateOfType<_PlayerPageState>();
    if (player != null && player.mounted) {
      // The drawer covers the player. Resolve the new landing geometry before
      // measuring, even if focus was still animating as the queue opened.
      player._lyricEntrance?.cancel();
      player._immersive = lyrics;
      player._content.value = lyrics ? 1 : 0;
    }
    app.openQueuePlayer(showLyrics: lyrics);
  }

  Widget landing(Widget artwork, Track track) => ValueListenableBuilder(
    valueListenable: _moving,
    child: artwork,
    builder: (context, moving, child) {
      if (moving != track.key) return child!;
      final old = _previousCover;
      if (old == null) return const SizedBox.expand();
      return FadeTransition(
        opacity: _progress
            .drive(
              CurveTween(
                curve: const Interval(.22, .88, curve: Curves.easeInOut),
              ),
            )
            .drive(Tween(begin: 1.0, end: 0.0)),
        child: DiscPlane.playing(
          child: Transform.rotate(
            angle: _previousAngle,
            child: DiscFace(
              old,
              artwork: _PlayerPicture(
                track: old,
                horizontal: true,
                playing: false,
                motion: false,
              ),
            ),
          ),
        ),
      );
    },
  );

  @override
  void dispose() {
    widget.app.removeListener(_updateSpin);
    _miniPrint.clear();
    _cover.dispose();
    _spin.dispose();
    _progress.dispose();
    previewMotion.dispose();
    previewing.dispose();
    _moving.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Stack(
    fit: StackFit.expand,
    children: [
      ValueListenableBuilder(
        valueListenable: _cover,
        child: DiscRotation(
          turns: _spin,
          child: _macPlayer
              ? widget.child
              : PhoneRouteFocus(current: _currentRoute, child: widget.child),
        ),
        builder: (_, cover, navigator) => _ArtworkTone(
          cover: cover,
          glass: true,
          builder: (_, tone) => _AlbumGlassTone(tone, child: navigator!),
        ),
      ),
      ValueListenableBuilder(
        valueListenable: _moving,
        builder: (context, source, _) {
          final incoming = _incoming;
          if (source == null || incoming == null) {
            return const SizedBox.shrink();
          }
          return IgnorePointer(
            child: ExcludeSemantics(
              child: AnimatedBuilder(
                animation: _progress,
                child: DiscFace(
                  incoming,
                  flight: _macPlayer ? null : _progress,
                  artwork: _fromDisc || _macPlayer
                      ? null
                      : _PlayerPicture.flightCover(
                          context,
                          incoming.cover,
                          coverProvider(incoming.cover),
                        ),
                  resolution: _fromDisc
                      ? DiscFace.rackSize
                      : DiscFace.gallerySize,
                ),
                builder: (context, disc) {
                  final t = _shelfEase(_progress.value);
                  final frame = Rect.lerp(_start, _end ?? _start, t)!;
                  return Stack(
                    children: [
                      Positioned.fromRect(
                        rect: frame,
                        child: _DiscFlight(
                          progress: t,
                          startAsDisc: _fromDisc,
                          spin:
                              _flightTurns.sample(_spin.value, t) * 2 * math.pi,
                          child: disc!,
                        ),
                      ),
                    ],
                  );
                },
              ),
            ),
          );
        },
      ),
    ],
  );
}

_DesktopQueueTransitionState? _queueTransition(BuildContext context) =>
    _macPlayer || phoneLayout(context)
    ? context.findAncestorStateOfType<_DesktopQueueTransitionState>()
    : null;

Rect? _queueOrigin(BuildContext? context, [Rect? rect]) {
  final box = context?.findRenderObject();
  if (box is! RenderBox || !box.attached || !box.hasSize) return null;
  final bounds = MatrixUtils.transformRect(
    box.getTransformTo(null),
    rect ?? Offset.zero & box.size,
  );
  return bounds.isFinite && !bounds.isEmpty ? bounds : null;
}

bool _sharedTransportVisible(BuildContext context) =>
    context.findAncestorStateOfType<_TransportPlaneState>() != null &&
    _queueTransition(context)?.playerCatalogue?._inFront == true;

const playerPanelExit = Duration(milliseconds: 240);

// Hero, the stage and the panel must share the route clock. The player can
// be either side of the transition: popped to the dock, or covered by a new
// page with its own dock. Transparent routes (including the queue) opt out.
mixin PlayerTransportRoute on PageRoute<void> {
  bool get playerMotion;
  bool get coversPlayer;

  CurvedAnimation? _flight;
  Curve _forwardCurve = Curves.linear;
  Curve _reverseCurve = Curves.linear;
  Animation<double>? _exit;
  Animation<double>? _coverExit;

  bool get _panelHidden =>
      navigator?.context
          .findAncestorStateOfType<_DesktopQueueTransitionState>()
          ?.phoneControls
          .currentState
          ?.fullyHidden ??
      false;

  @override
  Animation<double> createAnimation() {
    final clock = super.createAnimation();
    final duration = playerMotion
        ? reverseTransitionDuration
        : transitionDuration;
    if ((!playerMotion && !coversPlayer) || duration <= playerPanelExit) {
      return clock;
    }
    if (coversPlayer && _panelHidden) {
      controller!.duration = duration - playerPanelExit;
      _exit = kAlwaysCompleteAnimation;
      return clock;
    }
    final lead = playerPanelExit.inMicroseconds / duration.inMicroseconds;
    final slide = CurveTween(curve: Interval(0, lead, curve: filmEase));
    _exit = (playerMotion ? ReverseAnimation(clock) : clock).drive(slide);
    if (coversPlayer) _forwardCurve = Interval(lead, 1);
    if (playerMotion) _reverseCurve = Interval(0, 1 - lead);
    // Keep the original flight duration and curve after the panel clears.
    return _flight = CurvedAnimation(
      parent: clock,
      curve: _forwardCurve,
      reverseCurve: _reverseCurve,
    );
  }

  @override
  void didChangeNext(Route<dynamic>? nextRoute) {
    if (playerMotion && nextRoute != null) {
      _coverExit = null;
      if (nextRoute is PlayerTransportRoute && nextRoute.coversPlayer) {
        final exit = _coverExit = nextRoute._exit;
        // didChangeNext(null) can precede the last frame of a pop.
        nextRoute.completed.then((_) {
          if (identical(_coverExit, exit)) _coverExit = null;
        });
      }
    }
    super.didChangeNext(nextRoute);
  }

  Animation<double>? get _coveringPanel =>
      secondaryAnimation?.isDismissed == false ? _coverExit : null;

  // If landscape auto-hide already finished, there is no panel to wait for.
  // Sample once at departure; releasing a drag must not change its timeline.
  void _preparePlayerExit() {
    final flight = _flight;
    if (!playerMotion || flight == null || !controller!.isCompleted) return;
    final hidden = _panelHidden;
    controller!.reverseDuration = hidden
        ? reverseTransitionDuration - playerPanelExit
        : reverseTransitionDuration;
    flight.reverseCurve = hidden ? Curves.linear : _reverseCurve;
  }

  @override
  bool didPop(void result) {
    _preparePlayerExit();
    return super.didPop(result);
  }

  // Writing AnimationController.value during a drag reports "forward" even
  // though the route is being popped. Keep the reverse timeline on cancel.
  void beginPlayerDrag() {
    _preparePlayerExit();
    final flight = _flight;
    if (flight != null) flight.curve = flight.reverseCurve!;
  }

  void endPlayerDrag() {
    final flight = _flight;
    if (flight == null || flight.isDisposed) return;
    flight.curve = _forwardCurve;
  }

  @override
  void dispose() {
    _flight?.dispose();
    super.dispose();
  }
}

// The player owns one live transport throughout a catalogue round trip.
// Only route boundaries and gesture start/stop change its paint order.
extension _PlayerTransportLayout on _PlayerPageState {
  Widget _layeredTransport(
    _DesktopQueueTransitionState? host, {
    required Widget child,
    Widget Function(Widget panel, double reveal)? wrapPanel,
  }) {
    final route = _routeAnimation ?? kAlwaysCompleteAnimation;
    final page = ModalRoute.of(context);
    final motion = page is PlayerTransportRoute ? page : null;
    final cover = motion?._coveringPanel;
    final leaving = _enteredPlayer && !route.isCompleted;
    final entrance = _TransportEntrance(
      route: route,
      moving: host?._moving ?? const AlwaysStoppedAnimation<String?>(null),
      wrapPanel: wrapPanel,
      covered: cover != null,
      exit: cover ?? (leaving ? motion?._exit : null),
      child: child,
    );
    // The tablet cover layout has no shared catalogue overlay.
    if (host == null) return ClipRect(child: entrance);
    final gesture = Navigator.of(context).userGestureInProgressNotifier;
    return CompositedTransformTarget(
      link: host.transportLink,
      child: ListenableBuilder(
        listenable: Listenable.merge([host.previewMotion, gesture]),
        child: entrance,
        builder: (_, panel) {
          // app.page changes before a pop finishes. A drag can also return
          // to 1 while Hero still holds its shuttle until the pointer lifts.
          final opening =
              defaultTargetPlatform != TargetPlatform.windows &&
              _app.page == PageId.queue &&
              _coveringRoute?.isCompleted != true;
          final catalogue = host.playerCatalogue;
          final returning =
              catalogue != null &&
              ((_coveringRoute?.isAnimating ?? false) ||
                  (gesture.value && catalogue._inFront));
          return _TransportPlane(
            aboveFlight:
                host.previewMotion.value != null ||
                opening ||
                returning ||
                leaving ||
                (cover != null && cover.isAnimating) ||
                (gesture.value && page?.isCurrent == true),
            child: panel!,
          );
        },
      ),
    );
  }
}

// Reserve the final panel height immediately. Hero therefore measures its
// real landing slot before the slide starts, even when the lyric loads late.
class _TransportEntrance extends StatusTransitionWidget {
  const _TransportEntrance({
    required Animation<double> route,
    required this.moving,
    required this.covered,
    required this.exit,
    required this.wrapPanel,
    required this.child,
  }) : super(animation: route);
  final ValueListenable<String?> moving;
  final bool covered;
  final Animation<double>? exit;
  final Widget Function(Widget panel, double reveal)? wrapPanel;
  final Widget child;

  @override
  Widget build(BuildContext context) {
    if (MediaQuery.disableAnimationsOf(context)) {
      return wrapPanel?.call(child, 1) ?? child;
    }
    // Navigator measures the destination offstage with a completed animation.
    // That measurement is not the end of the incoming flight.
    final measuring = ModalRoute.of(context)?.offstage ?? false;
    // The panel needs the landing status, not every step of the CD flight.
    // Its own tween still runs at the display's full refresh rate.
    return ValueListenableBuilder(
      valueListenable: moving,
      child: child,
      builder: (_, source, content) {
        final landed =
            !measuring && source == null && animation.isCompleted && !covered;
        return TweenAnimationBuilder<double>(
          tween: Tween(begin: 0, end: landed ? 1 : 0),
          duration: landed
              ? const Duration(milliseconds: 400)
              : playerPanelExit,
          curve: filmEase,
          child: content,
          builder: (_, reveal, panel) => AnimatedBuilder(
            animation: reveal > 0 && exit != null
                ? exit!
                : kAlwaysDismissedAnimation,
            child: panel,
            builder: (_, panel) {
              // A quick drag may run ahead of the implicit slide.
              final value = math.min(reveal, 1.0 - (exit?.value ?? 0.0));
              return IgnorePointer(
                ignoring: !landed || value < .96,
                child: ExcludeSemantics(
                  excluding: !landed || value < .96,
                  child: FractionalTranslation(
                    translation: Offset(0, 1 - value),
                    // Keep the landing geometry while the panel is fully below
                    // the window. Resume the glass and clock on its first pixel.
                    child: Visibility.maintain(
                      visible: value > 0,
                      child: TickerMode(
                        enabled: value > 0,
                        child: wrapPanel?.call(panel!, value) ?? panel!,
                      ),
                    ),
                  ),
                ),
              );
            },
          ),
        );
      },
    );
  }
}

// The route Hero and the drag preview both paint in the inner Navigator's
// overlay. Keep a single live transport in the player's layout and hit tree.
// Only its composited paint moves above the flight, so the glass still samples
// the moving rim and the initiating drag never changes gesture recognizers.
class _TransportPlane extends StatefulWidget {
  const _TransportPlane({required this.aboveFlight, required this.child});
  final bool aboveFlight;
  final Widget child;

  @override
  State<_TransportPlane> createState() => _TransportPlaneState();
}

class _TransportPlaneState extends State<_TransportPlane> {
  final _panel = GlobalKey();

  @override
  Widget build(BuildContext context) => Stack(
    fit: StackFit.passthrough,
    clipBehavior: Clip.none,
    children: [
      Visibility.maintain(
        visible: !widget.aboveFlight,
        child: RepaintBoundary(key: _panel, child: widget.child),
      ),
      if (widget.aboveFlight)
        Positioned.fill(child: _QueuePaint(child: _TransportPaint(_panel))),
    ],
  );
}

class _TransportPaint extends LeafRenderObjectWidget {
  const _TransportPaint(this.panel);
  final GlobalKey panel;

  @override
  RenderBox createRenderObject(BuildContext context) =>
      _RenderTransportPaint(panel);
}

class _RenderTransportPaint extends RenderBox {
  _RenderTransportPaint(this.panel);
  final GlobalKey panel;

  @override
  bool get alwaysNeedsCompositing => true;

  @override
  bool get sizedByParent => true;

  @override
  Size computeDryLayout(BoxConstraints constraints) => constraints.biggest;

  @override
  void paint(PaintingContext context, Offset offset) {
    final layer = panel.currentContext?.findRenderObject();
    if (layer is RenderBox && layer.attached && layer.hasSize) {
      context.paintChild(layer, offset);
    }
  }
}

// The same root overlay also keeps the elastic seek preview above the rack.
class _QueuePaint extends StatefulWidget {
  const _QueuePaint({required this.child});
  final Widget child;

  @override
  State<_QueuePaint> createState() => _QueuePaintState();
}

class _QueuePaintState extends State<_QueuePaint> {
  final _portal = OverlayPortalController()..show();

  @override
  Widget build(BuildContext context) => OverlayPortal.overlayChildLayoutBuilder(
    controller: _portal,
    overlayLocation: OverlayChildLocation.rootOverlay,
    overlayChildBuilder: (_, info) => Positioned.fromRect(
      rect: MatrixUtils.transformRect(
        info.childPaintTransform,
        Offset.zero & info.childSize,
      ),
      child: IgnorePointer(child: widget.child),
    ),
    child: const SizedBox.expand(),
  );
}
