part of '../player.dart';

const _elasticProgressHeight = 44.0;
const _elasticProgressThickness = 2.0;

// The grip follows the finger exactly. The rest of the cord takes a moment
// to catch up. Both keep their displacement and velocity across release.
class _ProgressCord extends ChangeNotifier {
  _ProgressCord(TickerProvider provider) {
    _ticker = provider.createTicker(_step);
  }

  static const _return = SpringDescription(
    mass: 1,
    stiffness: 510,
    damping: 29,
  );
  static const _tension = SpringDescription(
    mass: 1,
    stiffness: 1750,
    damping: 72,
  );
  late final Ticker _ticker;
  Duration _last = Duration.zero;
  double grip = 0, body = 0;
  double _speed = 0, _bodySpeed = 0;
  bool _held = false;

  void move(double displacement, {bool released = false}) {
    // Transfer the moving strand's momentum on release. A slow hold settles
    // to zero, while a quick flick continues briefly before turning back.
    if (released && _held) _speed = _bodySpeed * .38;
    _held = !released;
    grip = displacement;
    if (!_ticker.isActive && (body != grip || (released && grip != 0))) {
      _last = Duration.zero;
      _ticker.start();
    }
  }

  void _step(Duration elapsed) {
    final dt =
        (elapsed - _last).inMicroseconds / Duration.microsecondsPerSecond;
    _last = elapsed;
    if (dt <= 0) return;
    if (!_held) {
      final spring = SpringSimulation(_return, grip, 0, _speed);
      grip = spring.x(dt);
      _speed = spring.dx(dt);
      if (grip.abs() < .045 && _speed.abs() < 1) grip = _speed = 0;
    }
    final follow = SpringSimulation(_tension, body, grip, _bodySpeed);
    body = follow.x(dt);
    _bodySpeed = follow.dx(dt);
    if ((_held || grip == 0) &&
        (body - grip).abs() < .045 &&
        _bodySpeed.abs() < 1) {
      body = grip;
      _bodySpeed = 0;
      _ticker.stop();
    }
    notifyListeners();
  }

  void reset() {
    _ticker.stop();
    grip = body = _speed = _bodySpeed = 0;
    _held = false;
  }

  @override
  void dispose() {
    _ticker.dispose();
    super.dispose();
  }
}

// A soft attachment past either edge lets the short end lift too. The two
// spans share a smooth crest, with a tighter bend at greater extension.
class _CordShape {
  _CordShape(this.width, this.peak, this.grip, this.body)
    : bend = .06 + .19 / (1 + grip.abs() / (width * .28 + 1));

  final double width, peak, grip, body, bend;

  double heightAt(double x) {
    if (width <= 0 || (grip == 0 && body == 0)) return 0;
    final span = x < peak ? peak : width - peak;
    final support = width * .115;
    final d = (x - peak) / math.sqrt(span * span + support * support);
    final u =
        (math.sqrt(d * d + bend * bend) - bend) /
        (math.sqrt(1 + bend * bend) - bend);
    final weight = (1 - u) * (1 - .25 * u);
    return weight * (grip + (body - grip) * (1 - weight));
  }
}

class _ElasticProgress extends StatefulWidget {
  const _ElasticProgress({
    super.key,
    required this.app,
    required this.lyricAt,
    required this.color,
    this.showTimes = true,
    this.aboveQueue = false,
  });

  final Pipo app;
  final String Function(int) lyricAt;
  final Color color;
  final bool showTimes;
  final bool aboveQueue;

  @override
  State<_ElasticProgress> createState() => _ElasticProgressState();
}

class _ElasticProgressState extends State<_ElasticProgress>
    with SingleTickerProviderStateMixin, WidgetsBindingObserver {
  late final _cord = _ProgressCord(this);
  late ({String? track, int index, bool room}) _timeline;
  int? _pointer;
  bool _watchingMetrics = false;
  double? _hover, _drag;
  ({int target, Object request})? _seeking;
  double _grabY = 0, _springAnchor = 0;

  ({String? track, int index, bool room}) get _currentTimeline => (
    track: widget.app.current?.key,
    index: widget.app.index,
    room: widget.app.externalPlayback,
  );

  @override
  void initState() {
    super.initState();
    _timeline = _currentTimeline;
    widget.app.addListener(_timelineChanged);
  }

  @override
  void didUpdateWidget(_ElasticProgress oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.app == widget.app) return;
    oldWidget.app.removeListener(_timelineChanged);
    _timeline = _currentTimeline;
    _resetDrag();
    _hover = null;
    widget.app.addListener(_timelineChanged);
  }

  void _timelineChanged() {
    final current = _currentTimeline;
    if (_timeline == current) return;
    setState(() {
      _timeline = current;
      _resetDrag();
      _hover = null;
    });
  }

  @override
  void didChangeMetrics() {
    // A pointer from the old orientation belongs to a different seek rail.
    // Leave committed seeks alone while the audio engine acknowledges them.
    if (_pointer != null && mounted) setState(_resetDrag);
  }

  void _releasePointer() {
    if (_watchingMetrics) {
      WidgetsBinding.instance.removeObserver(this);
      _watchingMetrics = false;
    }
    _pointer = null;
  }

  void _resetDrag() {
    _releasePointer();
    _drag = null;
    _seeking = null;
    _cord.reset();
  }

  double _fractionAt(double x, double width) =>
      width > 0 ? (x / width).clamp(0.0, 1.0) : 0;

  void _finish(PointerUpEvent event, double width, bool reduceMotion) {
    if (_pointer != event.pointer) return;
    if (_timeline != _currentTimeline || widget.app.durationMs <= 0) {
      setState(_resetDrag);
      return;
    }
    final local = event.localPosition;
    final fraction = _fractionAt(local.dx, width);
    final pull = reduceMotion ? 0.0 : local.dy - _grabY;
    setState(() {
      _releasePointer();
      _drag = null;
      _hover =
          event.kind != PointerDeviceKind.touch &&
              Rect.fromLTWH(0, 0, width, _elasticProgressHeight).contains(local)
          ? fraction
          : null;
      _springAnchor = fraction;
      if (reduceMotion) {
        _cord.reset();
      } else {
        _cord.move(pull, released: true);
      }
    });
    _seek((widget.app.durationMs * fraction).round());
  }

  void _seek(int position) {
    final app = widget.app;
    if (_timeline != _currentTimeline || app.durationMs <= 0) return;
    // A platform seek can take several frames. Keep the fill and time at
    // the release point until the player has acknowledged this exact seek.
    final pending = (
      target: position.clamp(0, app.durationMs),
      request: Object(),
    );
    setState(() => _seeking = pending);
    unawaited(_commit(app, pending));
  }

  Future<void> _commit(Pipo app, ({int target, Object request}) pending) async {
    try {
      await app.seek(pending.target);
    } finally {
      if (mounted && _seeking == pending) setState(() => _seeking = null);
    }
  }

  @override
  void dispose() {
    _releasePointer();
    widget.app.removeListener(_timelineChanged);
    _cord.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final reduceMotion = MediaQuery.disableAnimationsOf(context);
    return SizedBox(
      height: _elasticProgressHeight,
      child: ValueListenableBuilder<int>(
        valueListenable: TickerMode.valuesOf(context).enabled
            ? widget.app.clock
            : AlwaysStoppedAnimation(widget.app.clock.value),
        builder: (context, position, _) {
          final duration = math.max(0, widget.app.durationMs);
          final enabled = duration > 0 && _timeline.track != null;
          final shown = _seeking?.target ?? position;
          final progress =
              _drag ?? (enabled ? (shown / duration).clamp(0.0, 1.0) : 0.0);
          final preview = (progress * duration).round();
          return Row(
            children: [
              if (widget.showTimes) ...[
                _time(preview, duration),
                const SizedBox(width: 10),
              ],
              Expanded(
                child: Semantics(
                  container: true,
                  enabled: enabled,
                  slider: true,
                  label: '播放进度',
                  value: _playTime(preview),
                  increasedValue: _playTime(math.min(duration, preview + 5000)),
                  decreasedValue: _playTime(math.max(0, preview - 5000)),
                  onIncrease: enabled && preview < duration
                      ? () => _seek(preview + 5000)
                      : null,
                  onDecrease: enabled && preview > 0
                      ? () => _seek(preview - 5000)
                      : null,
                  child: Focus(
                    canRequestFocus: enabled,
                    onKeyEvent: (_, event) {
                      if (!enabled || event is! KeyDownEvent) {
                        return KeyEventResult.ignored;
                      }
                      if (event.logicalKey == LogicalKeyboardKey.arrowLeft) {
                        _seek(preview - 5000);
                      } else if (event.logicalKey ==
                          LogicalKeyboardKey.arrowRight) {
                        _seek(preview + 5000);
                      } else {
                        return KeyEventResult.ignored;
                      }
                      return KeyEventResult.handled;
                    },
                    child: LayoutBuilder(
                      builder: (context, bounds) => _track(
                        bounds.maxWidth,
                        progress,
                        duration,
                        enabled,
                        reduceMotion,
                      ),
                    ),
                  ),
                ),
              ),
              if (widget.showTimes) ...[
                const SizedBox(width: 10),
                _time(duration - preview, duration, remaining: true),
              ],
            ],
          );
        },
      ),
    );
  }

  Widget _time(int position, int duration, {bool remaining = false}) {
    final style = TextStyle(
      color: widget.color.withValues(alpha: .68),
      fontSize: 12,
      fontWeight: FontWeight.w600,
      fontFeatures: const [ui.FontFeature.tabularFigures()],
    );
    return Stack(
      alignment: remaining ? Alignment.centerLeft : Alignment.centerRight,
      children: [
        Opacity(
          opacity: 0,
          child: Text(_playTime(duration, remaining: remaining), style: style),
        ),
        Text(_playTime(position, remaining: remaining), style: style),
      ],
    );
  }

  Widget _track(
    double width,
    double progress,
    int duration,
    bool enabled,
    bool reduceMotion,
  ) {
    final inspection = _drag ?? _hover;
    return MouseRegion(
      cursor: enabled ? SystemMouseCursors.click : MouseCursor.defer,
      onHover: enabled && width > 0
          ? (event) => setState(() {
              _hover = _fractionAt(event.localPosition.dx, width);
            })
          : null,
      onExit: (_) => setState(() => _hover = null),
      child: Listener(
        behavior: HitTestBehavior.opaque,
        onPointerDown: enabled && width > 0
            ? (event) {
                if (_pointer != null || event.buttons != kPrimaryButton) return;
                setState(() {
                  _resetDrag();
                  _pointer = event.pointer;
                  if (isPhoneDevice) {
                    _watchingMetrics = true;
                    WidgetsBinding.instance.addObserver(this);
                  }
                  _grabY = event.localPosition.dy;
                  _drag = _fractionAt(event.localPosition.dx, width);
                });
              }
            : null,
        onPointerMove: (event) {
          if (event.pointer != _pointer) return;
          setState(() {
            _drag = _fractionAt(event.localPosition.dx, width);
            if (!reduceMotion) _cord.move(event.localPosition.dy - _grabY);
          });
        },
        onPointerUp: (event) => _finish(event, width, reduceMotion),
        onPointerCancel: (event) {
          if (event.pointer == _pointer) setState(_resetDrag);
        },
        child: AnimatedBuilder(
          animation: _cord,
          child: enabled && inspection != null
              ? ListenableBuilder(
                  listenable: DesktopLyricClock.of(widget.app),
                  builder: (_, _) =>
                      _inspection((inspection * duration).round()),
                )
              : null,
          builder: (context, hint) {
            const baseline = _elasticProgressHeight / 2;
            const inset = _elasticProgressThickness / 2;
            final span = math.max(0.0, width - inset * 2);
            final shape = _CordShape(
              span,
              span * (_drag ?? _springAnchor),
              reduceMotion ? 0 : _cord.grip,
              reduceMotion ? 0 : _cord.body,
            );
            final top = math.min(
              0.0,
              baseline + math.min(shape.grip, shape.body) - inset,
            );
            final bottom = math.max(
              _elasticProgressHeight,
              baseline + math.max(shape.grip, shape.body) + inset,
            );
            final hintX = inset + span * (inspection ?? 0);
            final hintY = baseline + shape.heightAt(hintX - inset);
            final strand = Stack(
              fit: StackFit.expand,
              clipBehavior: Clip.none,
              children: [
                Positioned(
                  left: 0,
                  right: 0,
                  top: top,
                  height: bottom - top,
                  child: RepaintBoundary(
                    child: CustomPaint(
                      painter: _ElasticProgressPainter(
                        widget.color,
                        progress,
                        shape,
                        baseline - top,
                      ),
                    ),
                  ),
                ),
                if (hint != null)
                  Positioned.fill(
                    child: CustomSingleChildLayout(
                      delegate: _ElasticProgressHintLayout(hintX, hintY),
                      child: hint,
                    ),
                  ),
              ],
            );
            // The moving transport already carries the entire strand above
            // the shuttle. Only lift it separately over a settled catalogue.
            return widget.aboveQueue &&
                    (hint != null || top < 0) &&
                    Visibility.of(context)
                ? _QueuePaint(child: strand)
                : strand;
          },
        ),
      ),
    );
  }

  Widget _inspection(int position) {
    final lyric = widget.lyricAt(position).replaceAll('\n', ' ').trim();
    return IgnorePointer(
      child: ExcludeSemantics(
        child: DecoratedBox(
          decoration: BoxDecoration(
            color: const Color(0xEE131316),
            borderRadius: BorderRadius.circular(6),
          ),
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 5),
            child: DefaultTextStyle(
              style: const TextStyle(
                color: Colors.white,
                fontSize: 11,
                fontWeight: FontWeight.w500,
              ),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Text(
                    _playTime(position),
                    style: const TextStyle(
                      fontFeatures: [ui.FontFeature.tabularFigures()],
                    ),
                  ),
                  if (lyric.isNotEmpty) ...[
                    const SizedBox(width: 6),
                    Flexible(
                      child: Text(
                        lyric,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                    ),
                  ],
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class _ElasticProgressHintLayout extends SingleChildLayoutDelegate {
  const _ElasticProgressHintLayout(this.x, this.y);

  final double x, y;

  @override
  BoxConstraints getConstraintsForChild(BoxConstraints constraints) =>
      BoxConstraints(maxWidth: math.min(270.0, constraints.maxWidth));

  @override
  Offset getPositionForChild(Size size, Size childSize) => Offset(
    (x - childSize.width / 2).clamp(0.0, size.width - childSize.width),
    y - childSize.height - 9,
  );

  @override
  bool shouldRelayout(_ElasticProgressHintLayout old) =>
      old.x != x || old.y != y;
}

class _ElasticProgressPainter extends CustomPainter {
  const _ElasticProgressPainter(
    this.color,
    this.progress,
    this.shape,
    this.baseline,
  );

  final Color color;
  final double progress, baseline;
  final _CordShape shape;

  @override
  void paint(Canvas canvas, Size size) {
    const thickness = _elasticProgressThickness;
    const start = thickness / 2;
    final end = size.width - start;
    if (end <= start) return;
    final path = Path();
    if (shape.grip == 0 && shape.body == 0) {
      path
        ..moveTo(start, baseline)
        ..lineTo(end, baseline);
    } else {
      // Sample more densely around the finger. Always pass through the
      // actual grip, even on a long drag beside either end of the track.
      const segments = 32;
      path.moveTo(start, baseline + shape.heightAt(0));
      for (var i = -segments + 1; i <= segments; i++) {
        final t = i / segments;
        final side = i < 0 ? -shape.peak : shape.width - shape.peak;
        final x = shape.peak + side * t * t;
        path.lineTo(start + x, baseline + shape.heightAt(x));
      }
    }
    final paint = Paint()
      ..style = PaintingStyle.stroke
      ..strokeCap = StrokeCap.round
      ..strokeWidth = thickness
      ..color = color.withValues(alpha: .24);
    canvas.drawPath(path, paint);
    if (progress <= 0) return;
    paint.color = color;
    canvas.save();
    canvas.clipRect(Rect.fromLTWH(0, 0, size.width * progress, size.height));
    canvas.drawPath(path, paint);
    canvas.restore();
  }

  @override
  bool shouldRepaint(_ElasticProgressPainter old) =>
      old.color != color ||
      old.progress != progress ||
      old.shape.peak != shape.peak ||
      old.shape.grip != shape.grip ||
      old.shape.body != shape.body ||
      old.baseline != baseline;
}
