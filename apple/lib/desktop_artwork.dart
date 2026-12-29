import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:flutter_svg/flutter_svg.dart';

import 'core.dart';

/// Intrinsic view boxes of the desktop posters. The foreground parts share
/// the same coordinates so that the entire scene can be fitted as one unit.
enum DesktopScene {
  welcome(1320, 880),
  empty(500, 356),
  search(1258, 880),
  results(1258, 880),
  taste(1258, 460),
  login(640, 520),
  settings(564, 194);

  const DesktopScene(this.width, this.height);
  final double width, height;
}

class DesktopArtwork extends StatefulWidget {
  const DesktopArtwork(
    this.scene, {
    super.key,
    this.width,
    this.height,
    this.fit = BoxFit.contain,
    this.alignment = Alignment.center,
  });

  final DesktopScene scene;
  final double? width, height;
  final BoxFit fit;
  final Alignment alignment;

  @override
  State<DesktopArtwork> createState() => _DesktopArtworkState();
}

class _DesktopArtworkState extends State<DesktopArtwork>
    with SingleTickerProviderStateMixin {
  late final _clock = AnimationController(
    vsync: this,
    duration: const Duration(seconds: 16),
  );

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final still = MediaQuery.disableAnimationsOf(context);
    if (still || !TickerMode.valuesOf(context).enabled) {
      _clock.stop();
      if (still) _clock.value = 0;
    } else if (!_clock.isAnimating) {
      _clock.repeat();
    }
  }

  @override
  void dispose() {
    _clock.dispose();
    super.dispose();
  }

  Widget _layer(
    String asset,
    Rect frame, {
    Offset travel = Offset.zero,
    double roll = 0,
    Alignment pivot = Alignment.center,
    bool spin = false,
  }) => Positioned.fromRect(
    rect: frame,
    child: AnimatedBuilder(
      animation: _clock,
      child: RepaintBoundary(
        child: SvgPicture.asset('assets/desktop_$asset.svg', fit: BoxFit.fill),
      ),
      builder: (context, child) {
        final phase = _clock.value * math.pi * 2;
        final angle = spin ? phase : math.sin(phase * 2) * roll;
        return Transform.translate(
          offset: Offset(
            travel.dx * math.sin(phase),
            travel.dy * math.sin(phase * 3),
          ),
          child: Transform.rotate(angle: angle, alignment: pivot, child: child),
        );
      },
    ),
  );

  Widget _motion(DesktopScene scene) => switch (scene) {
    DesktopScene.welcome => _layer(
      'sail',
      const Rect.fromLTWH(580.94, 597.54, 66.12, 69.6),
      travel: const Offset(9, 2.5),
      roll: .045,
    ),
    DesktopScene.empty => _layer(
      'sail',
      const Rect.fromLTWH(221.44, 156.25, 110.47, 116.29),
      travel: const Offset(11, 3),
      roll: .06,
    ),
    DesktopScene.search => _layer(
      'beam',
      const Rect.fromLTWH(630, 130, 396, 220),
      roll: .078,
      pivot: Alignment.bottomRight,
    ),
    DesktopScene.results => _layer(
      'ray',
      const Rect.fromLTWH(89, 386, 280, 70),
      roll: .075,
      pivot: Alignment.bottomRight,
    ),
    DesktopScene.taste => _layer(
      'notes',
      const Rect.fromLTWH(700, 66, 540, 320),
      travel: const Offset(6, 7),
      roll: .023,
    ),
    DesktopScene.login => _layer(
      'record',
      const Rect.fromLTWH(241, 146, 332, 332),
      spin: true,
    ),
    DesktopScene.settings => Positioned(
      left: 332,
      top: 73,
      width: 74,
      height: 66,
      child: RepaintBoundary(child: CustomPaint(painter: _SoundBars(_clock))),
    ),
  };

  @override
  Widget build(BuildContext context) {
    final scene = widget.scene;
    return IgnorePointer(
      child: ExcludeSemantics(
        child: SizedBox(
          width: widget.width,
          height: widget.height,
          child: FittedBox(
            fit: widget.fit,
            alignment: widget.alignment,
            clipBehavior: Clip.hardEdge,
            child: SizedBox(
              width: scene.width,
              height: scene.height,
              child: Stack(
                fit: StackFit.expand,
                children: [
                  RepaintBoundary(
                    child: SvgPicture.asset('assets/desktop_${scene.name}.svg'),
                  ),
                  _motion(scene),
                  if (scene == DesktopScene.welcome)
                    Positioned(
                      left: 943,
                      top: 359,
                      width: 36,
                      height: 36,
                      child: Transform.rotate(
                        angle: -19 * math.pi / 180,
                        child: RepaintBoundary(
                          child: CustomPaint(
                            painter: _SoundBars(_clock, headphones: true),
                          ),
                        ),
                      ),
                    ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class _SoundBars extends CustomPainter {
  _SoundBars(this.clock, {this.headphones = false}) : super(repaint: clock);
  final Animation<double> clock;
  final bool headphones;

  @override
  void paint(Canvas canvas, Size size) {
    final ink = Paint()
      ..strokeCap = StrokeCap.round
      ..strokeWidth = headphones ? 2.6 : 5;
    final t = clock.value * 2 * math.pi;
    final middle = headphones ? 2 : 3;
    for (var i = -middle; i <= middle; i++) {
      final x = size.width / 2 + i * (headphones ? 6 : 10);
      final peak = headphones ? 14 - 5.5 * i.abs() : 27 - 6 * i.abs();
      final h = peak * (.78 + .22 * math.cos(t * (10 + i % 3) + i));
      ink.color = headphones
          ? const Color(0xfffff1cc)
          : i == 0
          ? DesktopPalette.orange
          : DesktopPalette.gold;
      canvas.drawLine(
        Offset(x, size.height / 2 - h),
        Offset(x, size.height / 2 + h),
        ink,
      );
    }
  }

  @override
  bool shouldRepaint(_SoundBars oldDelegate) =>
      oldDelegate.clock != clock || oldDelegate.headphones != headphones;
}
