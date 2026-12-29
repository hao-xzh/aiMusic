part of '../player.dart';

// A queue is an overlay, so matching Heroes on push/pop would also take the
// playing cover out of its page on an ordinary open or close. Only a committed
// change of song creates a one-way flight, above both navigator routes.
class DesktopQueueTransition extends StatefulWidget {
  const DesktopQueueTransition({
    super.key,
    required this.app,
    required this.child,
  });
  final Pipo app;
  final Widget child;

  @override
  State<DesktopQueueTransition> createState() => _DesktopQueueTransitionState();
}

class _DesktopQueueTransitionState extends State<DesktopQueueTransition>
    with TickerProviderStateMixin {
  late final _spin = AnimationController(vsync: this, duration: _spinPeriod);
  final _cover = ValueNotifier<String>('');
  String? _printKey;
  bool _motion = false;

  @override
  void initState() {
    super.initState();
    widget.app.addListener(_updateSpin);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _motion =
        !MediaQuery.disableAnimationsOf(context) &&
        TickerMode.valuesOf(context).enabled;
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
    final key = app.current?.key;
    _cover.value = app.current?.cover ?? '';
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

  final target = GlobalKey(debugLabel: 'player artwork');
  final _moving = ValueNotifier<String?>(null);
  late final _progress = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 770),
  );
  Rect _start = Rect.zero;
  Rect? _end;
  bool _fromDisc = false;
  double _visible = _visibleDisc;
  Track? _incoming;
  int _operation = 0;
  Track? _waitingCover;
  Track? _previousCover;
  double _previousAngle = 0;

  Track? displayedTrack(Pipo app) =>
      app.page == PageId.queue && _waitingCover != null
      ? _waitingCover
      : app.current;

  Future<void> play(
    Pipo app,
    int index,
    Rect? origin, {
    bool fromDisc = false,
  }) async {
    final next = app.queue.elementAtOrNull(index);
    if (next == null || app.page != PageId.queue) return;
    final changed = next.key != app.current?.key;
    final animate =
        changed &&
        origin != null &&
        !origin.isEmpty &&
        !MediaQuery.disableAnimationsOf(context);
    final operation = ++_operation;
    final previous = target.currentContext != null ? app.current : null;
    final angle = _spin.value * 2 * math.pi;
    _waitingCover = animate ? app.current : null;
    try {
      if (index == app.index) {
        if (!app.playing) await app.toggle();
      } else {
        await app.jump(index);
      }
    } finally {
      if (operation == _operation) _waitingCover = null;
    }
    if (!mounted ||
        _operation != operation ||
        app.page != PageId.queue ||
        app.index != index ||
        app.current?.key != next.key ||
        (changed && !app.externalPlayback && !app.playing && !app.loading)) {
      return;
    }
    if (animate) {
      _progress.reset();
      _start = origin;
      _end = null;
      _previousCover = previous;
      _previousAngle = angle;
      _incoming = next;
      _fromDisc = fromDisc;
      _moving.value = next.key;
    }
    app.go(PageId.player);
    if (!animate) return;
    void stopIfStale() {
      if (app.page != PageId.player || app.current?.key != next.key) {
        _progress.stop();
      }
    }

    app.addListener(stopIfStale);
    try {
      // The player may already be underneath the queue, or may be inserted
      // here when the user entered from the dock. Read its actual layout.
      await WidgetsBinding.instance.endOfFrame;
      if (!mounted || _operation != operation) return;
      final view = target.currentContext;
      if (view == null || !view.mounted) return;
      final art = view.widget;
      if (art is! _PlayingDisc ||
          app.page != PageId.player ||
          app.current?.key != next.key) {
        return;
      }
      _end = _queueOrigin(view);
      if (_end == null) return;
      _visible = art.visible;
      await _progress.forward().orCancel;
    } on TickerCanceled {
      // A newer selection or disposal took over the animation.
    } finally {
      app.removeListener(stopIfStale);
      if (mounted && _operation == operation) {
        _moving.value = null;
        _previousCover = null;
        _incoming = null;
      }
    }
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
    _moving.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Stack(
    fit: StackFit.expand,
    children: [
      ValueListenableBuilder(
        valueListenable: _cover,
        child: DiscRotation(turns: _spin, child: widget.child),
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
                          visible: _visible,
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
    _macPlayer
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
