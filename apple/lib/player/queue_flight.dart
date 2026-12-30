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
  String? _printKey;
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
    if (!_macPlayer) {
      final viewport = phoneViewportOf(context);
      if ((_viewport != null && _viewport != viewport) || !_motion) {
        _progress.stop();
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
    if (key != _printKey) {
      _printKey = key;
      _spin.reset();
    }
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
    if (rotate && !_spin.isAnimating) {
      _spin.repeat();
    } else if (!rotate && _spin.isAnimating) {
      _spin.stop();
    }
  }

  GlobalKey? liftedQueue;
  // The player is laid out before its transparent catalogue. Share the live
  // panel's laid-out extent, including its safe inset and compact wrapping.
  late final phoneTransport = LayerLink();
  _QueuePageState? phoneCatalogue;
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
  Rect? _phoneDock;
  PhoneViewport? _dockViewport;

  Rect? get phoneDock => _dockViewport == _viewport ? _phoneDock : null;

  void captureDock(BuildContext view) {
    _dockView = WeakReference(view);
    measureDock();
  }

  void measureDock() {
    final view = _dockView?.target;
    final frame = view != null && view.mounted ? _queueOrigin(view) : null;
    _phoneDock = frame == null ? null : _phoneGlassInset.deflateRect(frame);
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
    if (!_macPlayer && _moving.value != null) {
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
      app.go(PageId.player);
    } else {
      _openPhonePlayer(app);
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
          (!_macPlayer && !_motion)) {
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

  void _openPhonePlayer(Pipo app, {bool lyrics = false}) {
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
