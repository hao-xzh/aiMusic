part of '../player.dart';

enum _Glyph {
  play,
  pause,
  previous,
  next,
  lyrics,
  queue,
  taste,
  together,
  down,
  portrait,
  landscape,
  gear,
  heart,
  dolby,
}

class _PlayerGlyph extends CustomPainter {
  const _PlayerGlyph(this.glyph, this.color, {this.filled = false});

  final _Glyph glyph;
  final Color color;
  final bool filled;

  static final _dolbyPath = Path()
    ..fillType = PathFillType.evenOdd
    ..addRect(const Rect.fromLTWH(0, 0, 108.95, 76.599))
    ..moveTo(12.882, 9.987)
    ..lineTo(25.264, 9.987)
    ..cubicTo(38.156, 9.987, 48.932, 22.857, 48.932, 38.151)
    ..cubicTo(48.935, 53.883, 38.156, 66.612, 25.264, 66.612)
    ..lineTo(12.882, 66.612)
    ..close()
    ..moveTo(83.688, 9.987)
    ..lineTo(96.17, 9.987)
    ..lineTo(96.17, 66.612)
    ..lineTo(83.688, 66.612)
    ..cubicTo(70.79, 66.612, 60.017, 53.883, 60.017, 38.151)
    ..cubicTo(60.017, 22.857, 70.79, 9.987, 83.688, 9.987)
    ..close();

  @override
  void paint(Canvas canvas, Size size) {
    canvas.save();
    canvas.scale(size.width / 24, size.height / 24);
    final fill = Paint()..color = color;
    final stroke = Paint()
      ..color = color
      ..style = PaintingStyle.stroke
      ..strokeWidth = 2.2
      ..strokeCap = StrokeCap.round
      ..strokeJoin = StrokeJoin.round;

    switch (glyph) {
      case _Glyph.dolby:
        canvas.scale(24 / 128, 24 / 128);
        canvas.translate((128 - 108.95) / 2, (128 - 76.599) / 2);
        canvas.drawPath(_dolbyPath, fill);
      case _Glyph.play:
        final triangle = Path()
          ..moveTo(8, 5.5)
          ..lineTo(8, 18.5)
          ..lineTo(19, 12)
          ..close();
        canvas.drawPath(triangle, fill);
        canvas.drawPath(triangle, stroke..strokeWidth = 2.4);
      case _Glyph.pause:
        for (final left in [6.0, 13.8]) {
          canvas.drawRRect(
            RRect.fromRectAndRadius(
              Rect.fromLTWH(left, 4.5, 4.2, 15),
              const Radius.circular(1.6),
            ),
            fill,
          );
        }
      case _Glyph.previous:
      case _Glyph.next:
        if (glyph == _Glyph.previous) {
          canvas.translate(24, 0);
          canvas.scale(-1, 1);
        }
        for (final x in [3.0, 11.0]) {
          final arrow = Path()
            ..moveTo(x, 7.2)
            ..lineTo(x + 6, 11.5)
            ..lineTo(x + 6, 12.5)
            ..lineTo(x, 16.8)
            ..close();
          canvas.drawPath(arrow, fill);
          canvas.drawPath(arrow, stroke);
        }
      case _Glyph.lyrics:
        canvas.drawRRect(
          RRect.fromRectAndRadius(
            const Rect.fromLTWH(3, 5, 18, 14),
            const Radius.circular(2.5),
          ),
          stroke,
        );
        canvas.drawLine(
          const Offset(7, 10.5),
          const Offset(13.5, 10.5),
          stroke,
        );
        canvas.drawLine(const Offset(7, 14.5), const Offset(16, 14.5), stroke);
      case _Glyph.queue:
        canvas.drawLine(const Offset(3.5, 6), const Offset(14.5, 6), stroke);
        canvas.drawLine(const Offset(3.5, 12), const Offset(14.5, 12), stroke);
        canvas.drawLine(const Offset(3.5, 18), const Offset(10.5, 18), stroke);
        canvas.drawLine(const Offset(19.5, 4), const Offset(19.5, 13), stroke);
        canvas.drawOval(
          Rect.fromCenter(
            center: const Offset(17.7, 14),
            width: 4.4,
            height: 3.2,
          ),
          fill,
        );
      case _Glyph.taste:
        canvas.drawCircle(const Offset(12, 8), 4, stroke..strokeWidth = 2);
        canvas.drawArc(
          const Rect.fromLTWH(4, 13, 16, 16),
          math.pi,
          math.pi,
          false,
          stroke,
        );
      case _Glyph.together:
        canvas.drawCircle(const Offset(10, 8), 5, stroke);
        canvas.drawArc(
          const Rect.fromLTWH(2, 13, 16, 16),
          math.pi,
          math.pi,
          false,
          stroke,
        );
        final profile = Path()
          ..moveTo(22, 20)
          ..relativeCubicTo(0, -3.37, -2, -6.5, -4, -8)
          ..relativeArcToPoint(
            const Offset(-.45, -8.3),
            radius: const Radius.circular(5),
            clockwise: false,
          );
        canvas.drawPath(profile, stroke);
      case _Glyph.down:
        final chevron = Path()
          ..moveTo(4.32, 8.64)
          ..lineTo(12, 15.84)
          ..lineTo(19.68, 8.64);
        canvas.drawPath(chevron, stroke..strokeWidth = 1.46);
      case _Glyph.portrait:
      case _Glyph.landscape:
        if (glyph == _Glyph.landscape) {
          canvas.translate(24, 0);
          canvas.rotate(math.pi / 2);
        }
        stroke.strokeWidth = 1.8;
        canvas.drawRRect(
          RRect.fromRectAndRadius(
            const Rect.fromLTWH(10, 3, 11, 18),
            const Radius.circular(2.4),
          ),
          stroke,
        );
        canvas.drawLine(const Offset(14, 18), const Offset(17, 18), stroke);
        canvas.drawPath(
          Path()
            ..moveTo(6.7, 17.6)
            ..cubicTo(2, 15.7, 1.6, 9.2, 6.7, 6.4)
            ..moveTo(3, 5.9)
            ..lineTo(6.7, 6.4)
            ..lineTo(6.2, 10.1),
          stroke,
        );
      case _Glyph.gear:
        final gear = Path()
          ..moveTo(19.4, 15)
          ..relativeArcToPoint(
            const Offset(.33, 1.82),
            radius: const Radius.circular(1.65),
            clockwise: false,
          )
          ..relativeLineTo(.06, .06)
          ..relativeArcToPoint(
            const Offset(-2.83, 2.83),
            radius: const Radius.circular(2),
          )
          ..relativeLineTo(-.06, -.06)
          ..relativeArcToPoint(
            const Offset(-1.82, -.33),
            radius: const Radius.circular(1.65),
            clockwise: false,
          )
          ..relativeArcToPoint(
            const Offset(-1, 1.51),
            radius: const Radius.circular(1.65),
            clockwise: false,
          )
          ..lineTo(15, 21)
          ..relativeArcToPoint(
            const Offset(-4, 0),
            radius: const Radius.circular(2),
          )
          ..relativeLineTo(0, -.09)
          ..relativeArcToPoint(
            const Offset(-1.09, -1.51),
            radius: const Radius.circular(1.65),
            clockwise: false,
          )
          ..relativeArcToPoint(
            const Offset(-1.82, .33),
            radius: const Radius.circular(1.65),
            clockwise: false,
          )
          ..relativeLineTo(-.06, .06)
          ..relativeArcToPoint(
            const Offset(-2.83, -2.83),
            radius: const Radius.circular(2),
          )
          ..relativeLineTo(.06, -.06)
          ..relativeArcToPoint(
            const Offset(.33, -1.82),
            radius: const Radius.circular(1.65),
            clockwise: false,
          )
          ..relativeArcToPoint(
            const Offset(-1.51, -1),
            radius: const Radius.circular(1.65),
            clockwise: false,
          )
          ..lineTo(3, 13)
          ..relativeArcToPoint(
            const Offset(0, -4),
            radius: const Radius.circular(2),
          )
          ..relativeLineTo(.09, 0)
          ..relativeArcToPoint(
            const Offset(1.51, -1.09),
            radius: const Radius.circular(1.65),
            clockwise: false,
          )
          ..relativeArcToPoint(
            const Offset(-.33, -1.82),
            radius: const Radius.circular(1.65),
            clockwise: false,
          )
          ..relativeLineTo(-.06, -.06)
          ..relativeArcToPoint(
            const Offset(2.83, -2.83),
            radius: const Radius.circular(2),
          )
          ..relativeLineTo(.06, .06)
          ..relativeArcToPoint(
            const Offset(1.82, .33),
            radius: const Radius.circular(1.65),
            clockwise: false,
          )
          ..relativeArcToPoint(
            const Offset(1, -1.51),
            radius: const Radius.circular(1.65),
            clockwise: false,
          )
          ..lineTo(9, 3)
          ..relativeArcToPoint(
            const Offset(4, 0),
            radius: const Radius.circular(2),
          )
          ..relativeLineTo(0, .09)
          ..relativeArcToPoint(
            const Offset(1, 1.51),
            radius: const Radius.circular(1.65),
            clockwise: false,
          )
          ..relativeArcToPoint(
            const Offset(1.82, -.33),
            radius: const Radius.circular(1.65),
            clockwise: false,
          )
          ..relativeLineTo(.06, -.06)
          ..relativeArcToPoint(
            const Offset(2.83, 2.83),
            radius: const Radius.circular(2),
          )
          ..relativeLineTo(-.06, .06)
          ..relativeArcToPoint(
            const Offset(-.33, 1.82),
            radius: const Radius.circular(1.65),
            clockwise: false,
          )
          ..relativeArcToPoint(
            const Offset(1.51, 1),
            radius: const Radius.circular(1.65),
            clockwise: false,
          )
          ..lineTo(21, 9)
          ..relativeArcToPoint(
            const Offset(0, 4),
            radius: const Radius.circular(2),
          )
          ..relativeLineTo(-.09, 0)
          ..relativeArcToPoint(
            const Offset(-1.51, 1),
            radius: const Radius.circular(1.65),
            clockwise: false,
          )
          ..close();
        canvas.drawPath(gear, stroke..strokeWidth = 1.6);
        canvas.drawCircle(const Offset(12, 12), 3, stroke);
      case _Glyph.heart:
        final heart = Path()
          ..moveTo(12, 20.3)
          ..cubicTo(12, 20.3, 3.5, 13.4, 3.5, 8.3)
          ..cubicTo(3.5, 5.7, 5.6, 4, 7.9, 4)
          ..cubicTo(9.6, 4, 11.2, 5.1, 12, 6.5)
          ..cubicTo(12.8, 5.1, 14.4, 4, 16.1, 4)
          ..cubicTo(18.4, 4, 20.5, 5.7, 20.5, 8.3)
          ..cubicTo(20.5, 13.4, 12, 20.3, 12, 20.3)
          ..close();
        if (filled) canvas.drawPath(heart, fill);
        canvas.drawPath(heart, stroke..strokeWidth = filled ? 1.6 : 2);
    }
    canvas.restore();
  }

  @override
  bool shouldRepaint(_PlayerGlyph oldDelegate) =>
      oldDelegate.glyph != glyph ||
      oldDelegate.color != color ||
      oldDelegate.filled != filled;
}

Widget _lyricModeButton(
  bool focused,
  VoidCallback? onPressed, {
  Color activeColor = mint,
}) => _PlayerButton(
  focused ? '退出歌词聚焦' : '聚焦歌词',
  onPressed,
  glyph: _Glyph.lyrics,
  selected: focused,
  colorOnly: true,
  color: focused ? activeColor : ink,
);

Widget _translationToggle(
  Pipo app, {
  Color activeColor = mint,
  Color inactiveColor = ink,
}) {
  final translated = app.pref('lyricTranslation', false);
  return _PlayerButton(
    translated ? '隐藏翻译' : '显示翻译',
    () => unawaited(app.setPref('lyricTranslation', !translated)),
    icon: Icons.translate_rounded,
    color: translated ? activeColor : inactiveColor,
    glyphSize: 20,
    selected: translated,
    colorOnly: true,
  );
}

class _PlayerButton extends StatefulWidget {
  const _PlayerButton(
    this.label,
    this.onPressed, {
    required this.color,
    this.glyph,
    this.icon,
    this.size = 44,
    this.glyphSize = 24,
    this.selected = false,
    this.colorOnly = false,
    this.filled = false,
    this.loading = false,
    this.animateGlyph = false,
  });

  final String label;
  final VoidCallback? onPressed;
  final Color color;
  final _Glyph? glyph;
  final IconData? icon;
  final double size, glyphSize;
  final bool selected, colorOnly, filled, loading, animateGlyph;

  @override
  State<_PlayerButton> createState() => _PlayerButtonState();
}

class _PlayerButtonState extends State<_PlayerButton> {
  bool _pressed = false;

  static Widget _playTransition(Widget child, Animation<double> animation) =>
      FadeTransition(
        opacity: animation,
        child: ScaleTransition(
          scale: Tween(begin: .72, end: 1.0).animate(animation),
          child: child,
        ),
      );

  @override
  Widget build(BuildContext context) {
    final color = widget.onPressed == null
        ? widget.color.withValues(alpha: .32)
        : widget.color;
    final glyph = widget.glyph;
    Widget symbol = widget.loading
        ? SizedBox.square(
            dimension: widget.glyphSize * .68,
            child: CircularProgressIndicator(strokeWidth: 2, color: color),
          )
        : glyph != null
        ? CustomPaint(
            key: widget.animateGlyph ? ValueKey(glyph) : null,
            size: Size.square(widget.glyphSize),
            painter: _PlayerGlyph(glyph, color, filled: widget.filled),
          )
        : Icon(widget.icon, color: color, size: widget.glyphSize);
    if (widget.animateGlyph && !MediaQuery.disableAnimationsOf(context)) {
      symbol = AnimatedSwitcher(
        duration: const Duration(milliseconds: 180),
        reverseDuration: const Duration(milliseconds: 100),
        switchInCurve: Curves.easeOutCubic,
        transitionBuilder: _playTransition,
        child: symbol,
      );
    }
    return DesktopHint(
      message: widget.label,
      excludeFromSemantics: true,
      visibleUnderRoute: _sharedTransportVisible,
      child: Semantics(
        label: widget.label,
        button: true,
        enabled: widget.onPressed != null,
        selected: widget.colorOnly ? widget.selected : null,
        child: Material(
          type: MaterialType.transparency,
          child: InkWell(
            onTap: widget.onPressed,
            onHighlightChanged: (value) => setState(() => _pressed = value),
            customBorder: const CircleBorder(),
            splashFactory: NoSplash.splashFactory,
            highlightColor: Colors.transparent,
            hoverColor: widget.colorOnly ? Colors.transparent : null,
            child: AnimatedScale(
              scale: _pressed ? .91 : 1,
              duration: const Duration(milliseconds: 140),
              curve: flipCurve,
              child: Container(
                width: widget.size,
                height: widget.size,
                alignment: Alignment.center,
                decoration: BoxDecoration(
                  shape: BoxShape.circle,
                  color: widget.selected && !widget.colorOnly
                      ? color.withValues(alpha: .13)
                      : Colors.transparent,
                ),
                child: symbol,
              ),
            ),
          ),
        ),
      ),
    );
  }
}

String _playTime(int milliseconds, {bool remaining = false}) {
  final seconds = math.max(0, milliseconds) ~/ 1000;
  final minutes = seconds ~/ 60;
  final fraction = (seconds % 60).toString().padLeft(2, '0');
  final prefix = remaining ? '-' : '';
  return '$prefix$minutes:$fraction';
}

class PlaybackProgress extends StatefulWidget {
  const PlaybackProgress(
    this.app,
    this.color, {
    super.key,
    required this.inline,
  });
  final Pipo app;
  final Color color;
  final bool inline;

  ({double hitHeight, double thickness, double font}) get _metrics {
    if (inline) return (hitHeight: 36, thickness: 4, font: 12);
    return (hitHeight: 20, thickness: 6, font: 12);
  }

  @override
  State<PlaybackProgress> createState() => _ProgressControlState();
}

class _ProgressControlState extends State<PlaybackProgress> {
  double? _drag;

  @override
  Widget build(BuildContext context) {
    final color = widget.color;
    final app = widget.app;
    final metrics = widget._metrics;
    final timeline = ValueListenableBuilder(
      valueListenable: app.clock,
      builder: (context, position, _) {
        final duration = math.max(0, app.durationMs);
        final progress =
            _drag ??
            (duration == 0 ? 0.0 : (position / duration).clamp(0.0, 1.0));
        final preview = _drag == null
            ? position
            : (progress * duration).round();
        // A stable semantic node owns the clock. The track has no value
        // popup, thumb, or per-frame overlay to reparent during a route flight.
        final bar = Semantics(
          container: true,
          slider: true,
          label: '播放进度',
          value: _playTime(preview),
          increasedValue: _playTime(math.min(duration, preview + 5000)),
          decreasedValue: _playTime(math.max(0, preview - 5000)),
          onIncrease: duration > 0 ? () => app.seek(preview + 5000) : null,
          onDecrease: duration > 0 ? () => app.seek(preview - 5000) : null,
          child: SizedBox(
            height: metrics.hitHeight,
            child: LayoutBuilder(
              builder: (context, bounds) {
                double valueAt(Offset local) =>
                    (local.dx / math.max(1, bounds.maxWidth)).clamp(0.0, 1.0);
                void finish(double value) {
                  if (_drag != null) setState(() => _drag = null);
                  unawaited(app.seek((duration * value).round()));
                }

                return GestureDetector(
                  behavior: HitTestBehavior.opaque,
                  excludeFromSemantics: true,
                  onTapUp: duration > 0
                      ? (e) => finish(valueAt(e.localPosition))
                      : null,
                  onHorizontalDragStart: duration > 0
                      ? (e) => setState(() => _drag = valueAt(e.localPosition))
                      : null,
                  onHorizontalDragUpdate: duration > 0
                      ? (e) => setState(() => _drag = valueAt(e.localPosition))
                      : null,
                  onHorizontalDragCancel: () => setState(() => _drag = null),
                  onHorizontalDragEnd: duration > 0
                      ? (_) => finish(_drag ?? progress)
                      : null,
                  child: Center(
                    child: ClipRRect(
                      borderRadius: BorderRadius.circular(5),
                      child: SizedBox(
                        width: double.infinity,
                        height: _drag != null ? 8 : metrics.thickness,
                        child: ColoredBox(
                          color: color.withValues(alpha: .15),
                          child: FractionallySizedBox(
                            alignment: Alignment.centerLeft,
                            widthFactor: progress,
                            child: DecoratedBox(
                              decoration: BoxDecoration(
                                color: color,
                                borderRadius: BorderRadius.circular(5),
                              ),
                            ),
                          ),
                        ),
                      ),
                    ),
                  ),
                );
              },
            ),
          ),
        );
        final elapsed = _time(preview, metrics.font);
        final remaining = _time(
          duration - preview,
          metrics.font,
          remaining: true,
        );
        if (widget.inline) {
          return Row(
            children: [
              elapsed,
              const SizedBox(width: 12),
              Expanded(child: bar),
              const SizedBox(width: 12),
              remaining,
            ],
          );
        }
        return Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          mainAxisSize: MainAxisSize.min,
          children: [
            bar,
            const SizedBox(height: 3),
            Row(
              mainAxisAlignment: MainAxisAlignment.spaceBetween,
              children: [elapsed, remaining],
            ),
          ],
        );
      },
    );
    return timeline;
  }

  Widget _time(int ms, double fontSize, {bool remaining = false}) => Text(
    _playTime(ms, remaining: remaining),
    style: TextStyle(
      color: widget.color.withValues(alpha: remaining ? .42 : .65),
      fontSize: fontSize,
      fontWeight: FontWeight.w600,
      fontFeatures: const [ui.FontFeature.tabularFigures()],
    ),
  );
}

Widget _playButton(
  Pipo app,
  Color color, {
  double size = 44,
  double glyphSize = 23,
  bool animateGlyph = false,
}) => _PlayerButton(
  app.playing ? '暂停' : '播放',
  app.current == null ? null : app.toggle,
  glyph: app.playing ? _Glyph.pause : _Glyph.play,
  size: size,
  glyphSize: glyphSize,
  color: color,
  loading: app.loading,
  animateGlyph: animateGlyph,
);

Widget _nextButton(
  Pipo app,
  Color color, {
  double size = 44,
  double glyphSize = 22,
}) => _PlayerButton(
  '下一首',
  app.current == null ? null : app.next,
  glyph: _Glyph.next,
  size: size,
  glyphSize: glyphSize,
  color: color,
);
