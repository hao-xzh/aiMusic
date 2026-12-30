import 'dart:async';
import 'dart:math' as math;
import 'dart:ui' as ui;

import 'package:flutter/foundation.dart'
    show ValueListenable, defaultTargetPlatform;
import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart'
    show MissingPluginException, PlatformException;

import 'core.dart';
import 'desktop_disc_catalog.dart';
import 'desktop_film.dart';

const desktopRailWidth = 62.0;
const desktopTitleInset = 30.0;

// Window-space inset for phone tabs only. Artwork can extend under the glass,
// while the sidebar buttons stay clear of a landscape camera cutout.
double phoneRailInset(BuildContext context) => phoneLandscape(context)
    ? MediaQuery.viewPaddingOf(context).left + desktopRailWidth
    : 0;

// The home actions sit immediately above this floating surface.
bool stackedDesktopDock(double width) => width < 700;
double desktopDockExtent(double width) => stackedDesktopDock(width) ? 122 : 84;

/// The dock, extracted print and player observe the same rotation. A tick
/// affects only RotationTransition, never the surrounding page.
class DiscRotation extends InheritedWidget {
  const DiscRotation({super.key, required this.turns, required super.child});
  final Animation<double> turns;

  static Animation<double> of(BuildContext context) =>
      context.dependOnInheritedWidgetOfExactType<DiscRotation>()!.turns;

  // The shared controller lives above the Navigator. Disconnect only the
  // covered route's print, keeping the live angle for Hero flights.
  static Animation<double> visibleTurns(BuildContext context) {
    final spin = of(context);
    return TickerMode.valuesOf(context).enabled
        ? spin
        : AlwaysStoppedAnimation(spin.value);
  }

  @override
  bool updateShouldNotify(DiscRotation oldWidget) => turns != oldWidget.turns;
}

// Camera-space pose. Normalising the lens and vanishing point to the
// projected disc keeps the image continuous when it changes parents.
class _View {
  const _View({
    this.yaw = 0,
    this.bank = 0,
    this.pitch = -math.pi / 6,
    this.tilt = -math.pi / 6,
    this.centerCap = 0,
    this.x = 0,
    this.y = 0,
    this.lens = .4873,
  });
  final double yaw, bank, pitch, tilt, x, y, lens, centerCap;
  // The player shows only the upper arc. Use a longer lens and a shallower
  // angle than the gallery, keeping the left edge farther from the eye.
  static const player = _View(
    pitch: -math.pi / 15,
    tilt: -math.pi / 11,
    lens: .46,
    centerCap: 1,
  );
  static const flat = _View(lens: 0, pitch: 0, tilt: 0);
  static const focused = _View(y: .01266);
  static _View mix(_View a, _View b, double t) => _View(
    yaw: ui.lerpDouble(a.yaw, b.yaw, t)!,
    pitch: ui.lerpDouble(a.pitch, b.pitch, t)!,
    tilt: ui.lerpDouble(a.tilt, b.tilt, t)!,
    centerCap: ui.lerpDouble(a.centerCap, b.centerCap, t)!,
    bank: ui.lerpDouble(a.bank, b.bank, t)!,
    x: ui.lerpDouble(a.x, b.x, t)!,
    y: ui.lerpDouble(a.y, b.y, t)!,
    lens: ui.lerpDouble(a.lens, b.lens, t)!,
  );

  Matrix4 project(double diameter, {double dx = 0, double dy = 0}) {
    // Convert the two in-plane axes from a y-up perspective camera to a
    // Flutter homography. The bottom row retains the actual perspective divide.
    final axes = Matrix4.identity();
    if (pitch != 0) axes.rotateX(pitch);
    if (tilt != 0) axes.rotateY(tilt);
    if (dx != 0) axes.rotateX(dx);
    if (yaw + dy != 0) axes.rotateY(yaw + dy);
    if (bank != 0) axes.rotateZ(bank);
    final m = Matrix4.identity();
    final focal = lens / math.max(1.0, diameter);
    for (int j = 0; j < 2; j++) {
      final sign = j == 0 ? 1.0 : -1.0;
      final z = axes.entry(2, j);
      m
        ..setEntry(0, j, sign * (axes.entry(0, j) + x * z))
        ..setEntry(1, j, -sign * (axes.entry(1, j) + y * z))
        ..setEntry(3, j, -sign * z * focal);
    }
    if (centerCap > 0) {
      // A projected circle is an ellipse whose centre differs from its hub.
      // The midpoints of parallel ellipse chords lie along one diameter.
      // Align the chord across the upper half with the lyric centreline.
      final wx = m.entry(3, 0) * diameter;
      final wy = m.entry(3, 1) * diameter;
      final r2 = 1 / (4 - wx * wx - wy * wy);
      double center(int axis) =>
          -r2 * (m.entry(axis, 0) * wx + m.entry(axis, 1) * wy);
      final cx = center(0), cy = center(1);
      final a = m.entry(1, 0), b = m.entry(1, 1);
      final yy = r2 * (a * a + b * b) + cy * cy;
      final xy = r2 * (m.entry(0, 0) * a + m.entry(0, 1) * b) + cx * cy;
      final offset = (cx - .55 * xy / math.sqrt(yy)) * diameter * centerCap;
      return Matrix4.translationValues(-offset, 0, 0)..multiply(m);
    }
    return m;
  }
}

typedef _DiscPose = ({Offset center, double zoom, _View view, double z});

class _DiscCamera {
  // Only the available viewport sets the scale. A playlist and an expanded
  // transport use the same projection, perspective, spacing and depth order.
  _DiscCamera(this.size, {this.phone = false})
    : focal =
          (phone
              ? math.min(size.height * 1.14, size.width / .87)
              : math.min(size.height, size.width / 1.36)) /
          (2 * math.tan(math.pi / 9));
  final Size size;
  final double focal;
  final bool phone;
  static const distance = 4.4;
  static const cos30 = .8660254037844386;
  static const scale = 1.08;
  late final double diameter = 2 * focal * scale / (distance + scale * .03);

  // Only the fixed slots are reused. Fractional drag positions must never
  // grow a cache or snap the finger to a neighbouring slot.
  final _slots = <int, _DiscPose>{};
  _DiscPose pose(double r, double flow) {
    if (flow == 0 && r.abs() <= 5 && r == r.truncate()) {
      return _slots.putIfAbsent(r.toInt(), () => _project(r, 0));
    }
    return _project(r, flow);
  }

  bool visible(_DiscPose pose, Rect bounds) =>
      pose.z < distance - .1 &&
      Rect.fromCircle(
        center: pose.center,
        radius: diameter * pose.zoom * .62,
      ).overlaps(bounds);

  _DiscPose _project(double r, double flow) {
    final absolute = r.abs();
    final away = Curves.easeInOut.transform(absolute.clamp(0.0, 1.0));
    final lead = 1 - away;
    final dip = math.min(.09, flow.abs() * .014);
    final lean = (flow.sign * math.sqrt(flow.abs()) * .055).clamp(-.30, .30);
    final arc = .35 * r;
    final rise = .06 * lead - dip * (1 - .3 * lead);
    final x = 5.52 * math.sin(arc);
    final z = 2.4 * (1 - math.cos(arc));
    final wx = scale * (cos30 * x - .5 * z);
    final wy = scale * (.25 * x + cos30 * rise + .5 * cos30 * z);
    final wz = scale * (.5 * cos30 * x - .5 * rise + .75 * z);
    final depth = math.max(.1, distance - wz);
    final printScale = 1 - math.min(.2, absolute * .12);
    final lens = 2 * scale * printScale / depth;
    final yaw = -arc;
    return (
      center: size.center(Offset(focal * wx / depth, -focal * wy / depth)),
      zoom: focal * lens / diameter,
      z: wz,
      view: _View(
        x: wx / depth,
        y: wy / depth,
        lens: lens,
        yaw: yaw + lean * (1 + .12 * away),
        bank: -lean * .32 * (1 - .3 * lead),
      ),
    );
  }
}

/// The printed face spins underneath stationary highlights. The same matrix
/// drives the CD, the flight, pointer hit testing and the native EDR layer.
class DiscPlane extends StatelessWidget {
  const DiscPlane.playing({super.key, required this.child})
    : _view = _View.player,
      _movingRim = false,
      diameter = null;
  const DiscPlane._(
    this._view, {
    required this.child,
    this.diameter,
    bool movingRim = false,
  }) : _movingRim = movingRim;
  factory DiscPlane.flight({
    required Widget child,
    required double progress,
    required bool fromDisc,
    bool movingRim = false,
  }) => DiscPlane._(
    _View.mix(fromDisc ? _View.focused : _View.flat, _View.player, progress),
    movingRim: movingRim,
    child: child,
  );
  final bool _movingRim;
  final Widget child;
  final _View _view;
  final double? diameter;

  static Matrix4 playingProjection(double d) => _View.player.project(d);
  // The innermost band is centered at .066d with a stroke width of .002d.
  static const _hubRadius = .065;

  /// Map the unit circle to the projected rim and clear hub in lyric space.
  /// Both native overlays use this affine form, independent of print rotation.
  static List<List<double>> playingRings(Rect frame) {
    final m = playingProjection(frame.width);
    final tx = m.entry(0, 3), ty = m.entry(1, 3);
    final p = m.entry(3, 0), q = m.entry(3, 1);
    // Separate the post-projection translation from the perspective divide.
    final a = m.entry(0, 0) - tx * p, b = m.entry(0, 1) - tx * q;
    final c = m.entry(1, 0) - ty * p, d = m.entry(1, 1) - ty * q;
    List<double> ring(double radius) {
      // Completing the square gives the ellipse center and shape matrix.
      // Its triangular factor maps a unit circle onto that exact ellipse.
      final r2 = radius * radius;
      final k = r2 / (1 - r2 * (p * p + q * q));
      final x = -k * (a * p + b * q);
      final y = -k * (c * p + d * q);
      final sx = math.sqrt(k * (a * a + b * b) + x * x);
      final shear = (k * (a * c + b * d) + x * y) / sx;
      final sy = math.sqrt(k * (c * c + d * d) + y * y - shear * shear);
      return [
        sx,
        shear,
        0,
        sy,
        frame.center.dx + tx + x,
        frame.center.dy + ty + y,
      ];
    }

    return [ring(frame.width / 2), ring(frame.width * _hubRadius)];
  }

  Widget _plane(double d, {bool hitMetal = false, bool fitRim = false}) =>
      _project(
        _view.project(d),
        _surface(child, hitDiameter: hitMetal ? d : null, fitRim: fitRim),
      );

  static Widget _project(
    Matrix4 projection,
    Widget surface, {
    LayerLink? lift,
  }) => Transform(
    alignment: Alignment.center,
    transform: projection,
    child: lift == null
        ? surface
        : CompositedTransformTarget(link: lift, child: const SizedBox.expand()),
  );

  static Widget _surface(
    Widget child, {
    bool raised = false,
    double? hitDiameter,
    bool fitRim = false,
  }) => Stack(
    fit: StackFit.expand,
    clipBehavior: Clip.none,
    children: [
      const IgnorePointer(
        child: RepaintBoundary(child: CustomPaint(painter: _DiscShadow())),
      ),
      child,
      IgnorePointer(
        ignoring: hitDiameter == null,
        child: fitRim
            ? const _FlightLayer(
                CustomPaint(painter: _DiscFinish(raised: false)),
              )
            : RepaintBoundary(
                child: CustomPaint(
                  painter: _DiscFinish(
                    raised: raised,
                    hitDiameter: hitDiameter,
                  ),
                ),
              ),
      ),
    ],
  );
  @override
  Widget build(BuildContext context) {
    final size = diameter;
    if (size != null) return _plane(size);
    final hitMetal = identical(_view, _View.player) && phoneLayout(context);
    return LayoutBuilder(
      builder: (_, box) => _plane(
        box.maxWidth,
        hitMetal: hitMetal,
        fitRim: _movingRim && _squareFlight(box),
      ),
    );
  }
}

// Hero interpolates window-space edges independently. Keep the original
// BoxFit.cover and circle geometry for a genuinely non-square source.
bool _squareFlight(BoxConstraints box) =>
    box.isTight && (box.maxWidth - box.maxHeight).abs() < 1e-7;

// Reuse a display list at the print's existing design size. No bitmap is
// captured, so the current transform and device scale still drive sampling.
class _FlightLayer extends StatelessWidget {
  const _FlightLayer(this.child);
  final Widget child;

  @override
  Widget build(BuildContext context) => FittedBox(
    fit: BoxFit.fill,
    child: SizedBox.square(
      dimension: 400,
      child: RepaintBoundary(child: child),
    ),
  );
}

// A live player and its shuttles share a window. Only notify the host when
// the first request starts or the last one ends, never on individual frames.
class PlayerHighRefresh extends StatefulWidget {
  const PlayerHighRefresh._(this.child, this.enabled, this.motion);
  final Widget child;
  final bool enabled;
  final Animation<double>? motion;

  static Widget wrap(
    Widget child, {
    bool enabled = true,
    Animation<double>? motion,
  }) => defaultTargetPlatform == TargetPlatform.android && isPhoneDevice
      ? PlayerHighRefresh._(child, enabled, motion)
      : child;

  @override
  State<PlayerHighRefresh> createState() => _PlayerHighRefreshState();
}

class _PlayerHighRefreshState extends State<PlayerHighRefresh> {
  static int _requests = 0;
  static Timer? _release;
  bool _active = false;

  @override
  void initState() {
    super.initState();
    widget.motion?.addStatusListener(_sync);
    _sync(widget.motion?.status);
  }

  @override
  void didUpdateWidget(PlayerHighRefresh oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.motion != widget.motion) {
      oldWidget.motion?.removeStatusListener(_sync);
      widget.motion?.addStatusListener(_sync);
    }
    _sync(widget.motion?.status);
  }

  void _sync(AnimationStatus? status) {
    final active = widget.enabled && (status == null || status.isAnimating);
    if (_active == active) return;
    _active = active;
    _requests += active ? 1 : -1;
    if (active && _requests == 1) {
      if (_release == null) {
        unawaited(_setRate(true));
      } else {
        _release!.cancel();
        _release = null;
      }
    } else if (_requests == 0) {
      // A sleeve can finish in the same frame that its Hero or player mounts.
      // Avoid two window changes between consecutive owners, even when the
      // final release happens while no new frame is being scheduled.
      _release = Timer(Duration.zero, () {
        _release = null;
        if (_requests == 0) unawaited(_setRate(false));
      });
    }
  }

  static Future<void> _setRate(bool active) async {
    try {
      await phoneSystemUi.invokeMethod<void>('setPlayerHighRefresh', active);
    } on MissingPluginException {
      // An audio engine can outlive its host window.
    } on PlatformException {
      // The OS can deny a refresh-rate preference.
    }
  }

  @override
  void dispose() {
    widget.motion?.removeStatusListener(_sync);
    _sync(AnimationStatus.dismissed);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => widget.child;
}

class DiscFace extends StatelessWidget {
  const DiscFace(
    this.track, {
    super.key,
    this.artwork,
    this.resolution = gallerySize,
    this.flight,
    this.borrowPrint = false,
    this.observeFrame,
    this.observeError,
  });
  // Keep the shuttle on the same image-cache key as the departing face.
  static const gallerySize = 896;
  static const rackSize = 640;
  final Track track;
  final Widget? artwork;
  final int resolution;
  final Animation<double>? flight;
  final bool borrowPrint;
  final ImageFrameBuilder? observeFrame;
  final ImageErrorListener? observeError;

  Widget _print({required List<Widget> layers}) {
    const grain = IgnorePointer(child: CustomPaint(painter: FilmGrain()));
    final motion = flight;
    if (motion == null) {
      return Stack(fit: StackFit.expand, children: layers..add(grain));
    }
    // Grain has a fixed logical pitch. Keep it and the shadow in the real
    // frame while the image, ink and lettering move as one retained layer.
    final content = Stack(fit: StackFit.expand, children: layers);
    final scaled = _FlightLayer(content);
    return PlayerHighRefresh.wrap(
      LayoutBuilder(
        builder: (_, box) => Stack(
          fit: StackFit.expand,
          children: [_squareFlight(box) ? scaled : content, grain],
        ),
      ),
      motion: motion,
    );
  }

  // The dock, shuttle and player decode different sizes. Borrow the same
  // cover only until this image paints its first frame.
  static ImageFrameBuilder pendingPrint(String cover, {int? decodingWidth}) =>
      (_, child, frame, _) => frame != null || cover.isEmpty
      ? child
      : _PendingDiscPrint(cover, decodingWidth);

  static Widget _art(
    ImageProvider image,
    int width, {
    VoidCallback? onReady,
    ImageFrameBuilder? pending,
    ImageFrameBuilder? observeFrame,
    ImageErrorListener? observeError,
  }) => Image(
    image: image,
    fit: BoxFit.cover,
    // A diverted flight may now belong to a different record.
    gaplessPlayback: pending == null,
    frameBuilder: onReady == null
        ? observeFrame == null
              ? pending
              : (context, child, frame, sync) {
                  observeFrame(context, child, frame, sync);
                  return pending?.call(context, child, frame, sync) ?? child;
                }
        : (_, child, frame, _) {
            if (frame == 0) onReady();
            return child;
          },
    errorBuilder: (_, error, stack) {
      observeError?.call(error, stack);
      return Image.asset(defaultCover, cacheWidth: width, fit: BoxFit.cover);
    },
  );

  @override
  Widget build(BuildContext context) => RepaintBoundary(
    child: ExcludeSemantics(
      child: ClipPath(
        clipper: const _DiscPrint(),
        child: _print(
          layers: [
            artwork ??
                _art(
                  ResizeImage(coverProvider(track.cover), width: resolution),
                  resolution,
                  pending:
                      (flight != null || borrowPrint) && phoneLayout(context)
                      ? pendingPrint(track.cover, decodingWidth: resolution)
                      : null,
                  observeFrame: observeFrame,
                  observeError: observeError,
                ),
            const DecoratedBox(
              decoration: BoxDecoration(
                gradient: LinearGradient(
                  begin: Alignment.topCenter,
                  end: Alignment.bottomCenter,
                  colors: [
                    Color(0x52000000),
                    Color(0x05000000),
                    Color(0x00000000),
                    Color(0x70000000),
                  ],
                  stops: [0, .29, .64, 1],
                ),
              ),
            ),
            // Keep artist and album anchored to the lower rim at every size.
            FittedBox(
              fit: BoxFit.fill,
              child: SizedBox.square(
                dimension: 400,
                child: DefaultTextStyle(
                  style: const TextStyle(
                    color: Color(0xfff7f6f2),
                    fontFamily: 'InterDisplay',
                    height: 1.1,
                    fontWeight: FontWeight.w700,
                    shadows: [Shadow(color: Color(0x90000000), blurRadius: 5)],
                  ),
                  textAlign: TextAlign.center,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  child: MediaQuery.withNoTextScaling(
                    child: Column(
                      mainAxisAlignment: MainAxisAlignment.end,
                      children: [
                        SizedBox(
                          width: 218,
                          child: Text(
                            track.artist.toUpperCase(),
                            style: const TextStyle(
                              fontSize: 13,
                              letterSpacing: 1.5,
                            ),
                          ),
                        ),
                        const SizedBox(height: 9),
                        if (track.album.isNotEmpty &&
                            track.album.trim().toLowerCase() !=
                                track.title.trim().toLowerCase())
                          SizedBox(
                            width: 175,
                            child: Text(
                              track.album,
                              style: const TextStyle(
                                fontSize: 9.5,
                                letterSpacing: .5,
                              ),
                            ),
                          ),
                        const SizedBox(height: 39),
                      ],
                    ),
                  ),
                ),
              ),
            ),
          ],
        ),
      ),
    ),
  );
}

class _DiscPrint extends CustomClipper<Path> {
  const _DiscPrint();
  @override
  Path getClip(Size size) {
    final center = size.center(Offset.zero);
    return Path()
      ..fillType = PathFillType.evenOdd
      ..addOval(Rect.fromCircle(center: center, radius: size.width * .491))
      ..addOval(Rect.fromCircle(center: center, radius: size.width * .117));
  }

  @override
  bool shouldReclip(_DiscPrint oldClipper) => false;
}

class _DiscShadow extends CustomPainter {
  const _DiscShadow();
  @override
  void paint(Canvas canvas, Size size) {
    final circle = size.center(Offset.zero);
    final ring = Path()
      ..fillType = PathFillType.evenOdd
      ..addOval(Rect.fromCircle(center: circle, radius: size.width * .498))
      ..addOval(Rect.fromCircle(center: circle, radius: size.width * .102));
    canvas.drawShadow(ring, const Color(0x4904070d), 2.2, true);
    canvas.drawCircle(
      circle + Offset(size.width * .0032, size.width * .004),
      size.width * .496,
      Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = size.width * .008
        ..color = const Color(0xff55545c),
    );
  }

  @override
  bool shouldRepaint(_DiscShadow oldDelegate) => false;
}

class _DiscFinish extends CustomPainter {
  const _DiscFinish({required this.raised, this.hitDiameter});
  final bool raised;
  final double? hitDiameter;

  @override
  bool hitTest(Offset position) {
    final d = hitDiameter;
    if (d == null) return false;
    // The parent Transform has already inverted the camera projection.
    // Metal catches a tap, the clear hub and exposed lyrics still pass it on.
    final radius = (position - Offset(d / 2, d / 2)).distance;
    return radius <= d / 2 && radius >= d * DiscPlane._hubRadius;
  }

  @override
  void paint(Canvas canvas, Size size) {
    final center = size.center(Offset.zero);
    final d = size.width;
    // The light stays on the plane while the artwork turns underneath it.
    canvas.drawPath(
      const _DiscPrint().getClip(size),
      Paint()
        ..shader = ui.Gradient.linear(
          Offset(.08 * d, .19 * d),
          Offset(.93 * d, .78 * d),
          const [
            Color(0x39070c19),
            Color(0x00070c19),
            Color(0x00ffffff),
            Color(0x18edf4ff),
          ],
          const [0, .37, .74, 1],
        ),
    );
    final shine = ui.Gradient.sweep(
      center,
      const [
        Color(0xff78797a),
        Color(0xffeff3ff),
        Color(0xffaeaaad),
        Color(0xffebe9e1),
        Color(0xff989baf),
        Color(0xffefeff2),
        Color(0xff78797a),
      ],
      const [0, .14, .32, .49, .67, .84, 1],
    );
    final p = Paint()
      ..style = PaintingStyle.stroke
      ..shader = shine;
    canvas.drawCircle(center, d * .495, p..strokeWidth = d * .009);
    canvas.drawCircle(center, d * .112, p..strokeWidth = d * .012);
    p.shader = null;
    void band(double r, double width, Color color) {
      p
        ..color = color
        ..strokeWidth = d * width;
      canvas.drawCircle(center, d * r, p);
    }

    band(.490, .002, const Color(0x78242834));
    band(
      .499,
      raised ? .0032 : .0017,
      raised ? const Color(0xfff9efdc) : const Color(0x9c54565c),
    );
    band(.102, .013, const Color(0xe190939b));
    band(.093, .009, const Color(0xe56d717c));
    band(.079, .021, const Color(0x94c3c7cd));
    band(.087, .003, const Color(0x99797d86));
    band(.068, .003, const Color(0x93656871));
    band(.066, .002, const Color(0xaaffffff));
    band(.117, .0019, const Color(0xafffffff));
  }

  @override
  bool shouldRepaint(_DiscFinish oldDelegate) => raised != oldDelegate.raised;
}

/// During a menu the moving plane stays on the shelf as a compositing
/// anchor. The print, metallic rim and completed lines move above the scrim.
class DiscMenuLayer extends ValueNotifier<String?> {
  DiscMenuLayer(this.context, {this.queue = false}) : super(null);
  final BuildContext context;
  final bool queue;
  final _link = LayerLink();
  late final _phoneFan = GlobalKey();

  bool get presenting => value != null;
  void lower() {
    if (context.mounted && presenting) value = null;
  }

  ({Path edge, double diameter})? measure() => DiscFan._menuRim(context);

  static Widget _raised(Widget print) => RepaintBoundary(
    child: CustomPaint(
      foregroundPainter: const _PencilRing(1, highlighted: true),
      child: DiscPlane._surface(print, raised: true),
    ),
  );

  Widget foreground(Track track, double diameter, Animation<double> animation) {
    final print = DiscFace(
      track,
      resolution: queue ? DiscFace.rackSize : DiscFace.gallerySize,
    );
    return Positioned(
      left: 0,
      top: 0,
      width: diameter,
      height: diameter,
      child: IgnorePointer(
        child: CompositedTransformFollower(
          link: _link,
          showWhenUnlinked: false,
          targetAnchor: Alignment.center,
          followerAnchor: Alignment.center,
          child: AnimatedBuilder(
            animation: animation,
            // The hover has traced the outline already. Keep both paths
            // complete, even for keyboard access or an immediate right click.
            child: _raised(print),
            builder: (_, surface) {
              final t = animation.value;
              return Transform.scale(
                scale: 1 + .032 * Curves.easeOutCubic.transform(t),
                child: surface,
              );
            },
          ),
        ),
      ),
    );
  }
}

/// Mobile sources can be a cropped player, a small sleeve or an inset fan.
/// Lift the same print and finish into the room available for touch targets.
class DiscMenuOrigin {
  DiscMenuOrigin.cover(this._anchor, {this.turns})
    : _view = _View.flat,
      _resolution = DiscFace.gallerySize;
  DiscMenuOrigin.player(this._anchor, this.turns)
    : _view = _View.player,
      _resolution = DiscFace.gallerySize;
  DiscMenuOrigin.fan(DiscMenuLayer layer)
    : _anchor = (() => layer._phoneFan.currentContext),
      turns = null,
      _view = _View.focused,
      _resolution = layer.queue ? DiscFace.rackSize : DiscFace.gallerySize;

  final ValueGetter<BuildContext?> _anchor;
  final Animation<double>? turns;
  final _View _view;
  final int _resolution;
  Rect? _frame;
  Rect? get frame => _frame;

  // Measure only at departure and return. A rotation can move the source
  // between the two, and the rack camera excludes the header and controls.
  void measure() {
    _frame = null;
    final context = _anchor();
    if (context == null || !context.mounted) return;
    final box = context.findRenderObject();
    if (box is! RenderBox ||
        !box.attached ||
        !box.hasSize ||
        box.size.isEmpty) {
      return;
    }
    final local = identical(_view, _View.focused)
        ? DiscFan.focusBounds(box.size, phone: true)
        : Offset.zero & box.size;
    final frame = MatrixUtils.transformRect(box.getTransformTo(null), local);
    if (frame.isFinite && !frame.isEmpty) _frame = frame;
  }

  static Path edge(Rect target) => DiscFan._projectRim(
    Matrix4.translationValues(target.center.dx, target.center.dy, 0)
      ..multiply(_View.focused.project(target.width)),
    target.width,
  );

  double _lift(double progress) =>
      Curves.easeOutCubic.transform((progress / .78).clamp(0.0, 1.0));

  // Buttons leave the print itself, including during a lift from the dock.
  Offset movingEdge(Offset edge, Rect target, double progress) {
    final from = frame;
    if (from == null || progress >= .78) return edge;
    final start =
        from.center +
        (edge - target.center) * (from.shortestSide / target.width);
    return Offset.lerp(start, edge, _lift(progress))!;
  }

  Widget? _playingArtwork(Track track) {
    if (turns == null || track.cover.isEmpty) return null;
    // The player already loads the network original. Keep local decodes
    // bounded and borrow the dock's resident print while the menu loads.
    final cover = coverProvider(track.cover);
    final original =
        identical(_view, _View.player) &&
        cover is! FileImage &&
        cover is! AssetImage;
    return DiscFace._art(
      original ? cover : ResizeImage(cover, width: _resolution),
      _resolution,
      pending: DiscFace.pendingPrint(
        track.cover,
        decodingWidth: original ? null : _resolution,
      ),
    );
  }

  Widget foreground(Track track, Rect target, Animation<double> animation) {
    final print = PlayerHighRefresh.wrap(
      DiscFace(
        track,
        resolution: _resolution,
        artwork: _playingArtwork(track),
        borrowPrint: true,
      ),
      motion: animation,
    );
    return Positioned.fromRect(
      rect: target,
      child: IgnorePointer(
        child: AnimatedBuilder(
          animation: animation,
          child: DiscMenuLayer._raised(
            turns == null
                ? print
                // Isolate the spinning print from the stationary pencil ring.
                : RepaintBoundary(
                    child: RotationTransition(turns: turns!, child: print),
                  ),
          ),
          builder: (_, surface) {
            final t = _lift(animation.value);
            final from = frame ?? target;
            final delta = (from.center - target.center) * (1 - t);
            final scale = ui.lerpDouble(
              from.shortestSide / target.width,
              1,
              t,
            )!;
            final view = _View.mix(_view, _View.focused, t);
            final plane = Transform(
              alignment: Alignment.center,
              transform: view.project(target.width),
              child: surface,
            );
            return Transform(
              alignment: Alignment.center,
              transform: Matrix4.translationValues(delta.dx, delta.dy, 0)
                ..multiply(Matrix4.diagonal3Values(scale, scale, 1)),
              child: plane,
            );
          },
        ),
      ),
    );
  }
}

// Sample the device stream before moving the rack. An animation tick can
// arrive much later than a wheel event and must never start a new blur.
class DiscScrollMotion extends ValueNotifier<bool> {
  DiscScrollMotion() : super(false);

  final strength = ValueNotifier<double>(0);
  final _inputClock = Stopwatch()..start();
  Timer? _idle;
  int? _lastTime;
  double _distance = 0, _interval = 0;
  double _velocity = 0;
  double get velocity => _velocity;

  void input(double delta, Duration? timestamp) {
    if (delta == 0) {
      stop();
      return;
    }
    final now = timestamp == null || timestamp == Duration.zero
        ? _inputClock.elapsedMicroseconds
        : timestamp.inMicroseconds;
    final dt = now - (_lastTime ?? now);
    final first =
        _lastTime == null || dt < 0 || dt > 70000 || delta * velocity < 0;
    _lastTime = now;
    // Weight distance and time equally. Closely spaced events (even several
    // with one timestamp) accumulate instead of competing for a frame.
    final weight = first ? 0.0 : math.exp(-dt / 22000);
    _distance = _distance * weight + delta;
    _interval = _interval * weight + (first ? 16000 : dt);
    _velocity = _distance * 1000000 / math.max(8000, _interval);
    // A single ordinary detent has no measured speed yet. A large first
    // jump can already cross the selected centre and needs an instant trail.
    if (first && !value && delta.abs() < .55) return;
    final speed = velocity.abs();
    if (speed < (value ? 9 : 16)) {
      if (value) {
        _idle?.cancel();
        value = false;
      }
      return;
    }
    strength.value = (1 - math.exp(-(speed - 9) / 44)).clamp(0.0, 1.0);
    value = true;
    _idle?.cancel();
    _idle = Timer(const Duration(milliseconds: 55), stop);
  }

  void stop() {
    _idle?.cancel();
    _lastTime = null;
    _velocity = 0;
    value = false;
  }

  @override
  void dispose() {
    _idle?.cancel();
    strength.dispose();
    super.dispose();
  }
}

/// One cursor for the playlist and both queue presentations. Actions and the
/// ruler follow [position] directly. Only text and artwork may skip records.
class DiscCatalogMotion extends DiscScrollMotion {
  DiscCatalogMotion(this.position, this._last)
    : selection = ValueNotifier(position.value.round()),
      artwork = ValueNotifier(position.value.round()) {
    position.addListener(_sample);
    addListener(_syncSelection);
  }

  final AnimationController position;
  final ValueGetter<int> _last;
  final ValueNotifier<int> selection, artwork;
  final _clock = Stopwatch()..start();
  int _lastLabel = 0, _lastCrossing = 0;
  late int _previous = selection.value;
  int? _landing;
  double _peak = 0;
  int? _candidate;
  bool _anticipated = false;
  Timer? _preview;
  int _previewDue = 0;
  bool rapid = false;
  int get index => position.value.round().clamp(0, _last());
  bool get coasting => _landing != null;

  void _syncSelection() {
    if (!value) {
      selection.value = index;
      _peak = 0;
      _anticipated = false;
      _candidate = null;
    }
  }

  @override
  void input(double delta, Duration? timestamp) {
    if (delta * velocity < 0) {
      _peak = 0;
      _candidate = null;
      _anticipated = false;
    }
    super.input(delta, timestamp);
    if (value) _peak = math.max(_peak, velocity.abs());
  }

  void scrub(double next, {required bool reduced}) {
    _landing = null;
    final at = next.clamp(0.0, _last().toDouble());
    if (!reduced) input(at - position.value, null);
    position.value = at;
  }

  void _showArtwork(int target) {
    _preview?.cancel();
    _preview = null;
    artwork.value = target.clamp(0, _last());
  }

  void _previewIfQuiet() {
    final remaining = _previewDue - _clock.elapsedMicroseconds;
    if (remaining > 0) {
      _preview = Timer(Duration(microseconds: remaining), _previewIfQuiet);
    } else {
      _showArtwork(index);
    }
  }

  void _sample() {
    final now = _clock.elapsedMicroseconds;
    final current = index;
    final speed = position.isAnimating
        ? position.velocity.abs()
        : velocity.abs();
    final changed = current != _previous;
    if (changed) {
      rapid =
          value ||
          speed > 8 ||
          (current - _previous).abs() > 1 ||
          (_lastCrossing != 0 && now - _lastCrossing < 110000);
      _previous = current;
      _lastCrossing = now;
    }
    if ((!value && (!position.isAnimating || speed < 16)) ||
        now - _lastLabel >= 56000) {
      if (selection.value != current) {
        selection.value = current;
        _lastLabel = now;
      }
    }
    // The landing is known during a fling. Start the real cover and tint
    // together while the last few discs are still under the moving print.
    final landing = _landing;
    if (landing != null) {
      if ((landing - position.value).abs() <= 1.6 || speed < 11) {
        _showArtwork(landing);
      }
      return;
    }
    // During native momentum the OS owns the destination. Require two
    // consecutive samples pointing to the same slot after a clear slowdown.
    if (value && speed < 19 && speed < _peak * .72 && !_anticipated) {
      final next = (position.value + velocity * .048).round().clamp(0, _last());
      if (_candidate == next) {
        _anticipated = true;
        _showArtwork(next);
      }
      _candidate = next;
    } else {
      _candidate = null;
    }
    if (!value && (!rapid || speed < 8)) {
      _showArtwork(current);
      return;
    }
    if ((!changed && !value) || (value && _anticipated)) return;
    // A wheel stream may stop abruptly or keep delivering native momentum.
    // Start warming before the blur clears, never once per passing record.
    _previewDue = now + 28000;
    _preview ??= Timer(const Duration(milliseconds: 28), _previewIfQuiet);
  }

  void _beginLanding(int target) {
    _idle?.cancel();
    _preview?.cancel();
    _preview = null;
    _landing = target;
    if ((target - position.value).abs() <= 1.6) _showArtwork(target);
  }

  void _endLanding() {
    _landing = null;
    _showArtwork(index);
    stop();
  }

  void reset() {
    _landing = null;
    stop();
    _lastLabel = _lastCrossing = 0;
    rapid = false;
    _previous = index;
    selection.value = index;
    _showArtwork(index);
  }

  @override
  void dispose() {
    _preview?.cancel();
    position.removeListener(_sample);
    selection.dispose();
    artwork.dispose();
    super.dispose();
  }
}

// Evaluate the Hermite segment directly so the camera also gets a smooth
// velocity when the animation controller samples two very close positions.
class _DiscLandingCurve extends Curve {
  const _DiscLandingCurve(this.slope);
  final double slope;

  @override
  double transformInternal(double t) =>
      t * (slope + t * (3 - 2 * slope + t * (slope - 2)));
}

/// The same finite fan is used in a playlist and the expanded transport.
/// [DiscCatalogMotion.position] is measured in tracks, independent of viewport size.
class DiscFan extends StatefulWidget {
  // Project the edge through the same camera as the focused record. Only a
  // menu opening or a resize needs this path. Pointer sway remains independent.
  static ({Path edge, double diameter})? _menuRim(BuildContext context) {
    if (!context.mounted) return null;
    final box = context.findRenderObject();
    if (box is! RenderBox ||
        !box.attached ||
        !box.hasSize ||
        box.size.isEmpty) {
      return null;
    }
    final camera = _DiscCamera(box.size, phone: phoneLayout(context));
    final pose = camera.pose(0, 0);
    final transform = box.getTransformTo(null)
      ..multiply(Matrix4.translationValues(pose.center.dx, pose.center.dy, 0))
      ..multiply(Matrix4.diagonal3Values(pose.zoom, pose.zoom, 1))
      ..multiply(pose.view.project(camera.diameter));
    return (
      edge: _projectRim(transform, camera.diameter),
      diameter: camera.diameter,
    );
  }

  static Path _projectRim(Matrix4 transform, double diameter) =>
      Path()..addPolygon([
        for (var i = 0; i < 120; i++)
          MatrixUtils.transformPoint(
            transform,
            Offset.fromDirection(-1.45 + i * math.pi / 60, diameter * .516),
          ),
      ], true);

  // An interactive pull starts before Navigator can take over the pointer.
  // The preview and the eventual Hero must agree on the same camera bounds.
  static Rect focusBounds(Size size, {required bool phone}) {
    final camera = _DiscCamera(size, phone: phone);
    final pose = camera.pose(0, 0);
    return Rect.fromCircle(
      center: pose.center,
      radius: camera.diameter * pose.zoom / 2,
    );
  }

  static TickerFuture centerOn(AnimationController position, int index) {
    final distance = (index - position.value).abs();
    return position.animateTo(
      index.toDouble(),
      duration: Duration(
        milliseconds: (190 + math.min(5, distance) * 58).round(),
      ),
      curve: const Cubic(.2, .76, .22, 1),
    );
  }

  const DiscFan({
    super.key,
    required this.tracks,
    required this.rushing,
    required this.menu,
    required this.onTap,
    required this.onSettle,
    this.onMore,
    this.busy = false,
    this.focusKey,
    this.focusHeroTag,
    this.departure,
    this.paletteMotion,
    this.arrival,
    this.extraction,
    this.caseRect,
    this.pendingCount = 0,
    this.surface = discStock,
    this.loading,
  });
  final List<Track> tracks;
  final DiscMenuLayer menu;
  final ValueChanged<int> onTap, onSettle;
  final ValueChanged<int>? onMore;
  final bool busy;
  final GlobalKey? focusKey;
  final String Function(Track)? focusHeroTag;
  final ValueListenable<String?>? departure;
  final Animation<double>? paletteMotion;
  final Animation<double>? arrival, loading, extraction;
  final Rect? caseRect;
  final int pendingCount;
  final DiscCatalogMotion rushing;
  final Color surface;

  @override
  State<DiscFan> createState() => _DiscFanState();
}

class _DiscFanState extends State<DiscFan> {
  static const _orbitEnd = .56;
  static const _backLayers = 4;
  static const _rimStep = Offset(.024, -.020);
  Timer? _wheelEnd;
  int _gesture = 0;
  int? _primaryPointer;
  ({
    int pointer,
    int index,
    String key,
    List<Track> tracks,
    int gesture,
  })? _pressedDisc,
      _heldDisc;
  double? _lastPaintedPosition;
  final _textures = _RushPrints();
  Timer? _paletteDelay;
  double _blurAmount = 0;
  String? _warming;

  @override
  void initState() {
    super.initState();
    widget.rushing.artwork.addListener(_warmLanding);
    widget.paletteMotion?.addStatusListener(_paletteStatus);
    _queuePalette();
  }

  int get _printWidth =>
      widget.focusKey == null ? DiscFace.gallerySize : DiscFace.rackSize;

  void _warmLanding() {
    _queuePalette();
    final motion = widget.rushing;
    if (_locked ||
        (!motion.rapid && !motion.value && motion._landing == null)) {
      return;
    }
    final cover = widget.tracks.elementAtOrNull(motion.artwork.value)?.cover;
    if (cover == null || cover.isEmpty || _warming == cover) return;
    // Decode just the likely centre using exactly the cache key of _RackDisc.
    // Tint sampling uses the same cover download with a smaller decode.
    _warming = cover;
    unawaited(
      precacheImage(
        ResizeImage(coverProvider(cover), width: _printWidth),
        context,
        onError: (_, _) {},
      ).whenComplete(() {
        if (_warming == cover) _warming = null;
      }),
    );
  }

  void _paletteStatus(AnimationStatus status) {
    if (status == AnimationStatus.completed) {
      _queuePalette();
    } else {
      _paletteDelay?.cancel();
    }
  }

  // Collect the actual prints after the visible covers arrive. Never
  // replace a palette in the middle of a gesture or its fading tail.
  void _queuePalette() {
    if (!mounted ||
        widget.rushing.value ||
        widget.paletteMotion?.isCompleted == false) {
      return;
    }
    _paletteDelay?.cancel();
    _paletteDelay = Timer(
      Duration(milliseconds: _textures.needsNeighbours ? 36 : 155),
      () {
        if (mounted &&
            !_locked &&
            _last >= 0 &&
            _blurAmount == 0 &&
            !widget.rushing.value &&
            !_dragging &&
            !_position.isAnimating &&
            !(_wheelEnd?.isActive ?? false)) {
          _preparePrints();
        }
      },
    );
  }

  void _preparePrints() {
    final index = (_lastPaintedPosition ?? _position.value).round().clamp(
      0,
      _last,
    );
    _textures.prepare(widget.tracks, index, _printWidth, widget.surface);
  }

  bool _dragging = false, _trackpad = false;
  bool get _locked =>
      widget.busy ||
      widget.extraction?.isCompleted == false ||
      widget.arrival?.isCompleted == false;
  double get _flow => _position.isAnimating ? _position.velocity : 0;
  AnimationController get _position => widget.rushing.position;
  int get _last => widget.tracks.length - 1;

  void _options(int index) {
    if (_locked || _dragging) return;
    _wheelEnd?.cancel();
    widget.onMore?.call(index);
  }

  void _pressDisc(PointerDownEvent event, int index) {
    if (event.buttons != kPrimaryButton ||
        _locked ||
        _dragging ||
        _primaryPointer != null) {
      return;
    }
    _pressedDisc = (
      pointer: event.pointer,
      index: index,
      key: widget.tracks[index].key,
      tracks: widget.tracks,
      gesture: _gesture,
    );
  }

  void _clearPress() {
    _pressedDisc = _heldDisc = null;
  }

  void _activatePress({required bool more}) {
    final press = more ? _heldDisc : _pressedDisc;
    _clearPress();
    if (press == null ||
        _locked ||
        _dragging ||
        press.gesture != _gesture ||
        !identical(press.tracks, widget.tracks) ||
        widget.tracks.elementAtOrNull(press.index)?.key != press.key) {
      return;
    }
    _wheelEnd?.cancel();
    if (more) {
      widget.onMore?.call(press.index);
    } else {
      widget.onTap(press.index);
    }
  }

  @override
  void didUpdateWidget(DiscFan oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.rushing != oldWidget.rushing) {
      oldWidget.rushing.artwork.removeListener(_warmLanding);
      widget.rushing.artwork.addListener(_warmLanding);
    }
    if (widget.paletteMotion != oldWidget.paletteMotion) {
      oldWidget.paletteMotion?.removeStatusListener(_paletteStatus);
      widget.paletteMotion?.addStatusListener(_paletteStatus);
      _paletteDelay?.cancel();
    }
    if (widget.busy || !identical(oldWidget.tracks, widget.tracks)) {
      _clearPress();
    }
    if (oldWidget.tracks != widget.tracks ||
        oldWidget.busy != widget.busy ||
        oldWidget.paletteMotion != widget.paletteMotion ||
        oldWidget.surface != widget.surface) {
      _queuePalette();
    }
    if (widget.busy || widget.tracks.length != oldWidget.tracks.length) {
      _wheelEnd?.cancel();
      _dragging = false;
    }
  }

  @override
  void dispose() {
    _wheelEnd?.cancel();
    widget.rushing.artwork.removeListener(_warmLanding);
    widget.paletteMotion?.removeStatusListener(_paletteStatus);
    _paletteDelay?.cancel();
    _textures.dispose();
    super.dispose();
  }

  // Trackpads already supply momentum. Add only the last fraction of a
  // record to a wheel stream. A released drag owns its whole glide.
  Future<void> _coast(double speed, {bool wheel = false}) async {
    final gesture = ++_gesture;
    final controller = _position;
    final motion = widget.rushing;
    final reduced = MediaQuery.disableAnimationsOf(context);
    final travel = reduced || speed.abs() < 1.6
        ? 0.0
        : wheel
        ? (speed * .018).clamp(-.36, .36)
        : speed * (.105 + .055 / (1 + speed.abs() / 28));
    final glide = phoneLayout(context) && !wheel
        ? travel.clamp(-4.0, 4.0)
        : travel;
    final target = (controller.value + glide).round().clamp(0, _last);
    final delta = target - controller.value;
    final distance = delta.abs();
    if (reduced || distance < .001) {
      controller.value = target.toDouble();
      motion._endLanding();
      widget.onSettle(target);
      _queuePalette();
      return;
    }
    // A cubic Hermite segment matches release velocity, then reaches the
    // exact slot at zero speed. Limit the initial tangent to avoid overshoot
    // at either boundary or when the closest slot lies behind the finger.
    final incoming = delta * speed > 0 ? speed.abs() : 0.0;
    final duration = incoming < 1.6
        ? .125 + .115 * math.sqrt(distance)
        : (2.5 * distance / incoming).clamp(.085, wheel ? .22 : .46);
    final slope = (incoming * duration / distance).clamp(0.0, 3.0);
    motion._beginLanding(target);
    var previous = controller.value;
    void sample() {
      if (!mounted || _gesture != gesture) return;
      if (controller.value == previous) return;
      motion.input(controller.value - previous, controller.lastElapsedDuration);
      previous = controller.value;
    }

    controller.addListener(sample);
    try {
      await controller
          .animateTo(
            target.toDouble(),
            curve: _DiscLandingCurve(slope),
            duration: Duration(microseconds: (duration * 1000000).round()),
          )
          .orCancel;
      if (mounted && _gesture == gesture && !_locked && !_dragging) {
        widget.onSettle(target);
      }
    } on TickerCanceled {
      // A new gesture, queue update or navigation owns the coordinate now.
    } finally {
      controller.removeListener(sample);
      if (mounted && _gesture == gesture) {
        motion._endLanding();
        _queuePalette();
      }
    }
  }

  void _turn(double delta, double step, Duration timestamp) {
    if (_locked || _dragging || delta == 0 || _last <= 0) return;
    ++_gesture;
    _wheelEnd?.cancel();
    final before = _position.value;
    final next = (before + delta / step).clamp(0.0, _last.toDouble());
    final reduce = MediaQuery.disableAnimationsOf(context);
    final motion = widget.rushing;
    motion._landing = null;
    if (!reduce) motion.input(next - before, timestamp);
    _position.value = next;
    final velocity = motion.velocity;
    _wheelEnd = Timer(Duration(milliseconds: motion.value ? 36 : 66), () {
      if (mounted &&
          !_locked &&
          !_position.isAnimating &&
          _position.value == next) {
        unawaited(_coast(velocity * .48, wheel: true));
      }
    });
  }

  @override
  Widget build(BuildContext context) => LayoutBuilder(
    key: phoneLayout(context) ? widget.menu._phoneFan : null,
    builder: (context, box) {
      if (_last < 0 || box.biggest.isEmpty) return const SizedBox.shrink();
      final size = box.biggest;
      final phone = phoneLayout(context);
      final mobile = isMobilePlatform;
      final phoneLongPress = mobile && widget.onMore != null;
      final camera = _DiscCamera(size, phone: phone);
      // During the numeric orbit only the counter moves. This cache lives
      // for a single layout, so a resize or newly loaded track replaces it.
      Widget? stillStack;
      final rimPrints = <Track, DiscFace>{};
      final step = math.max(
        1.0,
        phone
            ? camera.diameter * .66
            : math.min(size.width / 5.7, camera.diameter * .6),
      );
      double wheelAxis(Offset delta) =>
          delta.dy.abs() > delta.dx.abs() ? delta.dy : delta.dx;
      double dragAxis(Offset delta) => delta.dx - .31 * delta.dy;
      void begin(DragStartDetails event) {
        if (_locked) return;
        _clearPress();
        ++_gesture;
        _wheelEnd?.cancel();
        widget.rushing._landing = null;
        widget.rushing.stop();
        _position.stop();
        _trackpad = event.kind == PointerDeviceKind.trackpad;
        _dragging = true;
      }

      void move(DragUpdateDetails event) {
        if (!_dragging) return;
        final delta = dragAxis(event.delta);
        final next = (_position.value - delta / step).clamp(
          0.0,
          _last.toDouble(),
        );
        if (!MediaQuery.disableAnimationsOf(context)) {
          widget.rushing.input(next - _position.value, event.sourceTimeStamp);
        }
        _position.value = next;
      }

      void end(DragEndDetails event) {
        if (!_dragging) return;
        _dragging = false;
        final speed = dragAxis(event.velocity.pixelsPerSecond);
        unawaited(_coast(-speed / step, wheel: _trackpad));
      }

      void cancel() {
        if (_dragging) {
          widget.rushing.stop();
          widget.onSettle(_position.value.round().clamp(0, _last));
        }
        _dragging = false;
      }

      return Listener(
        onPointerDown: mobile
            ? (event) {
                if (_primaryPointer != null ||
                    _pressedDisc?.pointer != event.pointer) {
                  _clearPress();
                }
                _primaryPointer ??= event.pointer;
              }
            : null,
        onPointerUp: mobile
            ? (event) {
                if (_primaryPointer == event.pointer) _primaryPointer = null;
              }
            : null,
        onPointerCancel: mobile
            ? (event) {
                if (_primaryPointer == event.pointer) _primaryPointer = null;
                _clearPress();
              }
            : null,
        onPointerSignal: (event) {
          if (event is PointerScrollEvent && !_locked) {
            final d = wheelAxis(event.scrollDelta);
            if (d != 0) {
              GestureBinding.instance.pointerSignalResolver.register(
                event,
                (_) => _turn(d, step, event.timeStamp),
              );
            }
          }
        },
        child: GestureDetector(
          behavior: HitTestBehavior.opaque,
          dragStartBehavior: DragStartBehavior.down,
          onPanStart: phone ? null : begin,
          onPanUpdate: phone ? null : move,
          onPanEnd: phone ? null : end,
          onPanCancel: phone ? null : cancel,
          onHorizontalDragStart: phone ? begin : null,
          onHorizontalDragUpdate: phone ? move : null,
          onHorizontalDragEnd: phone ? end : null,
          onHorizontalDragCancel: phone ? cancel : null,
          // Both renderers capture the painted disc on pointer down. A fling
          // can move another record under the finger before the tap wins.
          excludeFromSemantics: mobile,
          onTap: mobile ? () => _activatePress(more: false) : null,
          onTapCancel: mobile ? () => _pressedDisc = null : null,
          onLongPressDown: phoneLongPress
              ? (_) => _heldDisc = _pressedDisc
              : null,
          onLongPressCancel: phoneLongPress ? () => _heldDisc = null : null,
          onLongPressStart: phoneLongPress
              ? (_) => _activatePress(more: true)
              : null,
          child: ClipRect(
            // The catalogue shares its edges with the window. Its outer
            // discs continue under the glass and title bar just like the
            // cover. Only the embedded queue has a separate viewport.
            clipBehavior: widget.focusKey != null ? Clip.hardEdge : Clip.none,
            child: Stack(
              fit: StackFit.expand,
              clipBehavior: Clip.none,
              children: [
                ExcludeSemantics(
                  child: RepaintBoundary(
                    child: ValueListenableBuilder<bool>(
                      valueListenable: widget.rushing,
                      child: AnimatedBuilder(
                        animation: Listenable.merge([
                          _position,
                          widget.arrival,
                          widget.extraction,
                          widget.departure,
                        ]),
                        builder: (context, _) {
                          if (widget.extraction?.isCompleted == true &&
                              (widget.arrival?.value ?? 1) <= _orbitEnd) {
                            return stillStack ??= _frame(camera, rimPrints);
                          }
                          return _frame(camera, rimPrints);
                        },
                      ),
                      builder: (context, rushing, rack) {
                        final enabled =
                            !_locked &&
                            !MediaQuery.disableAnimationsOf(context);
                        final fast = enabled && rushing;
                        if (fast && _textures.isEmpty) _preparePrints();
                        // Crossfade the two renderers on the very same planes.
                        // Keep the expensive rack unmounted during a long fling.
                        return TweenAnimationBuilder<double>(
                          tween: Tween(begin: 0, end: fast ? 1 : 0),
                          duration: !enabled
                              ? Duration.zero
                              : Duration(milliseconds: fast ? 64 : 122),
                          curve: Curves.easeInOut,
                          child: rack,
                          onEnd: () {
                            if (!fast) _queuePalette();
                          },
                          builder: (_, amount, clear) {
                            _blurAmount = amount;
                            if (amount == 1) _lastPaintedPosition = null;
                            return Stack(
                              fit: StackFit.expand,
                              clipBehavior: Clip.none,
                              children: [
                                if (amount < 1)
                                  IgnorePointer(
                                    ignoring: amount >= .5,
                                    child: Opacity(
                                      opacity: ((1 - amount) * 1.65).clamp(
                                        0.0,
                                        1.0,
                                      ),
                                      child: clear!,
                                    ),
                                  ),
                                if (amount > 0)
                                  IgnorePointer(
                                    key: const ValueKey('rush'),
                                    ignoring: amount < .5,
                                    child: _DiscRush(
                                      position: _position,
                                      strength: widget.rushing.strength,
                                      amount: amount,
                                      camera: camera,
                                      tracks: widget.tracks,
                                      textures: _textures,
                                      onTap: (index) {
                                        _wheelEnd?.cancel();
                                        widget.onTap(index);
                                      },
                                      onMore: widget.onMore == null
                                          ? null
                                          : _options,
                                      onHoldDown: mobile ? _pressDisc : null,
                                    ),
                                  ),
                              ],
                            );
                          },
                        );
                      },
                    ),
                  ),
                ),
                if (widget.arrival != null || widget.loading != null)
                  IgnorePointer(
                    child: RepaintBoundary(
                      child: CustomPaint(
                        painter: _OrbitDigits(
                          camera.diameter,
                          widget.arrival,
                          widget.extraction,
                          widget.loading,
                        ),
                      ),
                    ),
                  ),
                if (!_locked)
                  ValueListenableBuilder<int>(
                    valueListenable: widget.rushing.selection,
                    builder: (_, focus, _) => Stack(
                      fit: StackFit.expand,
                      children: _accessibleDiscs(camera, focus).toList(),
                    ),
                  ),
              ],
            ),
          ),
        ),
      );
    },
  );

  // The moving prints exchange depth during a fling. Give VoiceOver stable
  // slots in reading order instead of reparenting nodes on every z-sort.
  Iterable<Widget> _accessibleDiscs(_DiscCamera camera, int index) sync* {
    final focus = index.clamp(0, _last);
    final bounds = Offset.zero & camera.size;
    for (var delta = -5; delta <= 5; delta++) {
      final index = focus + delta;
      if (index < 0 || index > _last) continue;
      final pose = camera.pose(delta.toDouble(), 0);
      final rect = Rect.fromCircle(
        center: pose.center,
        radius: camera.diameter * pose.zoom * .49,
      ).intersect(bounds);
      if (rect.isEmpty) continue;
      final track = widget.tracks[index];
      yield Positioned.fromRect(
        key: ValueKey(delta),
        rect: rect,
        child: Semantics(
          container: true,
          button: true,
          selected: delta == 0,
          label: [
            track.title,
            track.artist,
          ].where((s) => s.isNotEmpty).join('，'),
          onTap: () {
            _wheelEnd?.cancel();
            widget.onTap(index);
          },
          onLongPress: widget.onMore == null ? null : () => _options(index),
          child: const SizedBox.expand(),
        ),
      );
    }
  }

  Widget _frame(_DiscCamera camera, Map<Track, DiscFace> rimPrints) {
    final size = camera.size;
    final diameter = camera.diameter;
    final position = _position.value.clamp(0.0, _last.toDouble());
    final focus = position.round();
    final travel = (position - (_lastPaintedPosition ?? position)).abs();
    _lastPaintedPosition = position;
    final arrive = widget.arrival?.value ?? 1;
    final extraction = widget.extraction?.value ?? 1;
    final returning =
        widget.extraction?.status == AnimationStatus.reverse ||
        (camera.phone && extraction < 1 && arrive > 0);
    // The numeric orbit owns the first part of the timeline. Nothing in
    // the stack fans out until the final number has left the screen.
    final spread =
        ((arrive - _orbitEnd) / (1 - _orbitEnd)).clamp(0.0, 1.0) *
        (returning ? const Interval(.60, 1).transform(extraction) : 1.0);
    final stacked = spread < 1;
    final box = widget.caseRect;
    final lead = stacked ? camera.pose(0, 0) : null;
    final hub = lead?.center ?? size.center(Offset.zero);
    final from = box?.center ?? hub;
    final d = math.min(diameter, (box?.height ?? diameter) * .92);
    final slide = stacked
        ? const Interval(0, .56, curve: Curves.easeInOut).transform(extraction)
        : 1.0;
    final settle = stacked
        ? const Interval(.56, 1, curve: Curves.easeInOut).transform(extraction)
        : 1.0;
    final stackCenter = Offset.lerp(
      from + Offset(slide * (box?.width ?? 0) * .32, 0),
      hub,
      settle,
    )!;
    final stackSize = ui.lerpDouble(d, diameter, settle)!;
    final frames = <({double z, Widget disc})>[];
    final origin = size.center(Offset.zero);
    final inMotion =
        _locked ||
        _position.isAnimating ||
        _dragging ||
        (_wheelEnd?.isActive ?? false);
    final bounds = widget.focusKey != null || camera.phone
        ? Offset.zero & size
        : -const Offset(desktopRailWidth, desktopTitleInset) &
              MediaQuery.sizeOf(context);
    final flow = _flow;
    final rapid =
        !stacked &&
        (widget.rushing.value ||
            (inMotion && (travel > .16 || flow.abs() > 10)));
    // A bounded arc prevents the far side of the ring from wrapping back
    // into view, and keeps the decoded set independent of playlist length.
    final start = math.max(0, focus - 5);
    var end = math.min(_last, focus + 5);
    // A short stack leaves the case as one object. The remaining prints
    // travel behind the moving disc instead of flying to offscreen slots.
    final ordered = stacked && position == 0;
    var settled = 0;
    var lastVisible = end;
    var peel = 0.0;
    _DiscPose? carrier;
    if (ordered) {
      lastVisible = 0;
      while (lastVisible < end &&
          camera.visible(camera.pose(lastVisible + 1.0, 0), bounds)) {
        lastVisible++;
      }
      final frontier = spread * lastVisible;
      settled = frontier.floor();
      peel = Curves.easeInOut.transform(
        lastVisible == 0 ? spread : frontier - settled,
      );
      carrier = lastVisible == 0 ? lead : camera.pose(settled + peel, 0);
      final stackLast = math.min(
        _backLayers,
        math.max(_last, widget.pendingCount - 1),
      );
      end = math.max(stackLast, math.min(lastVisible, settled + 1));
    }
    for (var i = start; i <= end; i++) {
      final active = i == focus;
      if (active && widget.departure?.value != null) continue;
      final r = i - position;
      final riding = ordered && i > settled;
      final pose = riding ? carrier! : camera.pose(r, flow);
      if (pose.z >= _DiscCamera.distance - .1) continue;
      var scale = pose.zoom;
      var center = pose.center;
      var view = pose.view;
      var z = pose.z;
      if (ordered) {
        if (active) {
          center = stackCenter;
          scale = stackSize / diameter;
          view = lead!.view;
        } else if (riding) {
          final depth = i - settled;
          // At each handoff the next rim takes over the previous rim's
          // offset. Tuck surplus layers under the last visible print.
          final spacing = settled + 1 >= lastVisible
              ? depth * (1 - peel)
              : depth - peel;
          if (settled == 0) {
            center += (stackCenter - hub) * (1 - peel);
            scale *= stackSize / diameter;
          }
          center +=
              (camera.phone ? const Offset(.046, -.042) : _rimStep) *
              (stackSize * spacing * (.35 + .65 * slide));
          z = camera.pose(settled.toDouble(), 0).z - .001 * depth;
        }
      } else if (stacked) {
        // Closing from a browsed position also gathers the discs on the left.
        if (!active && !camera.visible(pose, bounds)) continue;
        final depth = r.abs().clamp(0.0, 4.0);
        final lag = (depth - 1).clamp(0.0, 3.0) * .155;
        final t = active
            ? 0.0
            : Curves.easeInOut.transform(
                ((spread - lag) / .535).clamp(0.0, 1.0),
              );
        final layer = stackCenter + Offset(.028, -.023) * (depth * stackSize);
        center = Offset.lerp(layer, center, t)!;
        scale = ui.lerpDouble(stackSize / diameter, scale, t)!;
        view = t == 0 ? lead!.view : _View.mix(lead!.view, view, t);
        // Keep the top print in front until the other discs clear its edge.
        if (t < .8) z = -depth - 6;
        if (active) z = 0;
      }
      final frame = Rect.fromCircle(
        center: center,
        radius: diameter * scale * .62,
      );
      if (!frame.overlaps(bounds)) continue;
      final pendingEdge = i > _last;
      final track = widget.tracks[pendingEdge ? 0 : i];
      // While loading, use the playlist artwork for the exposed rims only.
      // Decorative layers never become selectable songs or Hero sources.
      final face = pendingEdge || (ordered && i > lastVisible)
          ? IgnorePointer(
              child: DiscPlane._(
                view,
                diameter: diameter,
                child: rimPrints.putIfAbsent(track, () => DiscFace(track)),
              ),
            )
          : _RackDisc(
              menu: active ? widget.menu : null,
              diameter: diameter,
              view: view,
              track: track,
              active: active,
              queue: widget.focusKey != null,
              heroTag: active ? widget.focusHeroTag?.call(track) : null,
              rapid: rapid,
              onReady: _queuePalette,
              onActivate: () {
                _wheelEnd?.cancel();
                widget.onTap(i);
              },
              onMore: widget.onMore == null ? null : () => _options(i),
              onHoldDown: isMobilePlatform
                  ? (event) => _pressDisc(event, i)
                  : null,
              busy: inMotion,
            );
      // All visible prints have invariant layout bounds. Translation and
      // projection are composited so a scroll never lays out the stack just
      // to move a record or swap its selected state.
      frames.add((
        z: z,
        disc: Positioned(
          key: ValueKey((i, track.key)),
          left: origin.dx - diameter / 2,
          top: origin.dy - diameter / 2,
          width: diameter,
          height: diameter,
          child: Transform(
            alignment: Alignment.center,
            transform: Matrix4.diagonal3Values(scale, scale, 1)
              ..setTranslationRaw(
                center.dx - origin.dx,
                center.dy - origin.dy,
                0,
              ),
            child: widget.focusKey == null
                ? face
                : Stack(
                    fit: StackFit.expand,
                    clipBehavior: Clip.none,
                    children: [
                      face,
                      if (active)
                        IgnorePointer(
                          child: SizedBox.expand(key: widget.focusKey),
                        ),
                    ],
                  ),
          ),
        ),
      ));
    }
    frames.sort((a, b) => a.z.compareTo(b.z));
    return IgnorePointer(
      ignoring: stacked,
      child: Stack(
        fit: StackFit.expand,
        clipBehavior: Clip.none,
        children: [for (final frame in frames) frame.disc],
      ),
    );
  }
}

// Keep the pending image tree stable across flight and player rebuilds.
// Image owns its listener and releases it when the larger frame takes over.
class _PendingDiscPrint extends StatefulWidget {
  _PendingDiscPrint(this.cover, this.decodingWidth)
    : super(key: ValueKey((cover, decodingWidth)));
  final String cover;
  final int? decodingWidth;

  @override
  State<_PendingDiscPrint> createState() => _PendingDiscPrintState();
}

class _PendingDiscPrintState extends State<_PendingDiscPrint> {
  late final Widget _print = _resolve();

  Widget _resolve() {
    final provider = coverProvider(widget.cover);
    Widget cached(int? width, Widget smaller) {
      if (width == widget.decodingWidth) return smaller;
      final image = _ResidentPrint(provider, width: width);
      // File and network cover keys resolve synchronously. Don't mount an
      // Image, listener and observer for each missing size. Asset bundles
      // can resolve asynchronously and still need the normal widget path.
      if (provider is! AssetImage &&
          image.resolve(ImageConfiguration.empty).completer == null) {
        return smaller;
      }
      return Image(
        image: image,
        excludeFromSemantics: true,
        fit: BoxFit.cover,
        frameBuilder: (_, print, frame, _) => frame == null ? smaller : print,
        errorBuilder: (_, _, _) => smaller,
      );
    }

    // The sleeve and list use Cover's buckets. The player can also have a
    // full-size image alive after its smaller version has been evicted.
    Widget print = const SizedBox.shrink();
    for (final width in const <int?>[
      128,
      256,
      512,
      DiscFace.rackSize,
      DiscFace.gallerySize,
      null,
    ]) {
      print = cached(width, print);
    }
    return print;
  }

  @override
  Widget build(BuildContext context) => _print;
}

// Never initiate a download or decode. A rush uses only synchronous frames,
// while a landing can also follow a print already being decoded.
class _ResidentPrint extends ImageProvider<Object> {
  _ResidentPrint(ImageProvider provider, {required int? width, int? height})
    : _provider = ResizeImage.resizeIfNeeded(width, height, provider);

  final ImageProvider _provider;

  @override
  Future<Object> obtainKey(ImageConfiguration configuration) =>
      _provider.obtainKey(configuration);

  static ImageInfo? nearby(String cover, int width) {
    final provider = coverProvider(cover);
    // The player, dock and smaller queue can already have the same artwork
    // at different resolutions. Reuse it without allocating a new decode.
    final other = width == DiscFace.gallerySize
        ? DiscFace.rackSize
        : DiscFace.gallerySize;
    return _ResidentPrint(provider, width: width).current() ??
        _ResidentPrint(provider, width: other).current() ??
        _ResidentPrint(provider, width: 128).current() ??
        _ResidentPrint(provider, width: 32, height: 32).current();
  }

  @override
  void resolveStreamForKey(
    ImageConfiguration configuration,
    ImageStream stream,
    Object key,
    ImageErrorListener handleError,
  ) {
    if (PaintingBinding.instance.imageCache.statusForKey(key).tracked) {
      super.resolveStreamForKey(configuration, stream, key, handleError);
    }
  }

  ImageInfo? current() {
    ImageInfo? result;
    final stream = resolve(ImageConfiguration.empty);
    final listener = ImageStreamListener(
      (info, _) => result = info,
      onError: (_, _) {},
    );
    stream.addListener(listener);
    stream.removeListener(listener);
    return result;
  }
}

class _RushPrints {
  // One strip per blur level, one row per distinct cover. The painter still
  // needs at most two draws per CD, independent of the number of colours.
  static const _diameter = 96.0;
  static const _width = 192, _height = 120;
  static const _stride = _height + 12;
  static const _limit = 5;
  final _rows = <String, int>{};
  final images = <ui.Image>[];
  Color? _surface;
  int _first = 0;
  bool get isEmpty => images.isEmpty;
  bool get needsNeighbours => _rows.length < 2;

  void prepare(List<Track> tracks, int focus, int width, Color surface) {
    final samples = <int, ImageInfo>{};
    final seen = <String>{};
    try {
      // Only probe the same bounded arc as the normal rack. The small
      // thumbnail used for tint is useful when the full face isn't ready.
      for (final offset in const [0, -1, 1, -2, 2, -3, 3, -4, 4, -5, 5]) {
        final i = focus + offset;
        if (i < 0 || i >= tracks.length) continue;
        final cover = tracks[i].cover;
        if (cover.isEmpty || !seen.add(cover)) continue;
        final info = _ResidentPrint.nearby(cover, width);
        if (info != null) samples[i] = info;
        if (samples.length == _limit) break;
      }
      final indices = samples.keys.toList()..sort();
      final rows = <String, int>{
        for (final (row, i) in indices.indexed) tracks[i].cover: row,
      };
      _first = indices.firstOrNull ?? focus;
      if (_surface == surface &&
          rows.length == _rows.length &&
          rows.entries.every((e) => _rows[e.key] == e.value)) {
        return;
      }
      final prints = [for (final i in indices) samples[i]!.image];
      final next = <ui.Image>[];
      try {
        for (var level = 0; level < 3; level++) {
          next.add(_bake(prints, surface, level));
        }
      } catch (_) {
        for (final image in next) {
          image.dispose();
        }
        rethrow;
      }
      _clear();
      _surface = surface;
      _rows.addAll(rows);
      images.addAll(next);
    } finally {
      for (final info in samples.values) {
        info.dispose();
      }
    }
  }

  Rect source(int index, String cover) {
    // A touch can select a moving record. Never show another song's print
    // for a missing cover on mobile. The last row is the bare disc.
    final row =
        _rows[cover] ??
        (isMobilePlatform
            ? _rows.length
            : (index - _first) % math.max(1, _rows.length));
    return Rect.fromLTWH(
      0,
      row * _stride.toDouble(),
      _width.toDouble(),
      _height.toDouble(),
    );
  }

  ui.Image _bake(List<ui.Image> prints, Color surface, int variant) {
    const size = Size.square(_diameter);
    final rect = Offset.zero & size;
    final rows = isMobilePlatform
        ? prints.length + 1
        : math.max(1, prints.length);
    final height = rows * _stride;
    final recorder = ui.PictureRecorder();
    final canvas = Canvas(recorder);
    const pad = (_width - _diameter) / 2;
    canvas.saveLayer(
      Rect.fromLTWH(0, 0, _width.toDouble(), height.toDouble()),
      Paint()
        ..imageFilter = ui.ImageFilter.blur(
          sigmaX: 2.6 + 6.7 * variant,
          sigmaY: 1.1 + 1.05 * variant,
          tileMode: TileMode.decal,
        ),
    );
    for (var i = 0; i < rows; i++) {
      canvas.save();
      canvas.translate(pad, (_height - _diameter) / 2 + i * _stride);
      const _DiscShadow().paint(canvas, size);
      canvas.save();
      canvas.clipPath(const _DiscPrint().getClip(size));
      canvas.drawRect(
        rect.inflate(24),
        Paint()
          ..shader = ui.Gradient.linear(
            Offset.zero,
            rect.bottomRight,
            [discStock, surface, discInk, surface, discStock],
            const [0, .32, .49, .58, 1],
          ),
      );
      if (i < prints.length) {
        // Keep the centre dominated by its own artwork. At higher speeds
        // adjacent colours bleed in from opposite edges, not a flat average.
        void layer(int row, double shift, double opacity) {
          paintImage(
            canvas: canvas,
            rect: rect.shift(Offset(shift, 0)),
            image: prints[row],
            fit: BoxFit.cover,
            opacity: opacity,
            filterQuality: FilterQuality.low,
          );
        }

        layer(i, 0, .92);
        if (prints.length > 1 && variant > 0) {
          final offset = _diameter * (.53 - variant * .085);
          final bleed = .12 * variant;
          layer((i - 1) % prints.length, -offset, bleed);
          layer((i + 1) % prints.length, offset, bleed);
        }
      }
      canvas.restore();
      const _DiscFinish(raised: false).paint(canvas, size);
      canvas.restore();
    }
    canvas.restore();
    final picture = recorder.endRecording();
    try {
      return picture.toImageSync(_width, height);
    } finally {
      picture.dispose();
    }
  }

  void _clear() {
    for (final image in images) {
      image.dispose();
    }
    images.clear();
    _rows.clear();
    _surface = null;
  }

  void dispose() => _clear();
}

class _DiscRush extends StatelessWidget {
  const _DiscRush({
    required this.position,
    required this.strength,
    required this.amount,
    required this.camera,
    required this.tracks,
    required this.textures,
    required this.onTap,
    required this.onMore,
    required this.onHoldDown,
  });
  final AnimationController position;
  final ValueListenable<double> strength;
  final double amount;
  final _DiscCamera camera;
  final List<Track> tracks;
  int get last => tracks.length - 1;
  final _RushPrints textures;
  final ValueChanged<int> onTap;
  final ValueChanged<int>? onMore;
  final void Function(PointerDownEvent, int)? onHoldDown;

  @override
  Widget build(BuildContext context) {
    final painter = _RushPainter(this);
    void select(Offset point, ValueChanged<int>? action) {
      final index = painter.pick(point);
      if (index != null) action?.call(index);
    }

    final hold = onHoldDown;
    final gestures = GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTapUp: hold == null
          ? (event) => select(event.localPosition, onTap)
          : null,
      onSecondaryTapUp: (event) => select(event.localPosition, onMore),
      onLongPressStart: hold == null
          ? (event) => select(event.localPosition, onMore)
          : null,
      child: CustomPaint(painter: painter, willChange: true),
    );
    if (hold == null) return gestures;
    return Listener(
      onPointerDown: (event) {
        final index = painter.pick(event.localPosition);
        if (index != null) hold(event, index);
      },
      child: gestures,
    );
  }
}

class _RushPainter extends CustomPainter {
  _RushPainter(this.rack)
    : super(repaint: Listenable.merge([rack.position, rack.strength]));
  final _DiscRush rack;
  final _frames = <({int index, _DiscPose pose})>[];

  @override
  void paint(Canvas canvas, Size size) {
    final camera = rack.camera;
    final position = rack.position.value.clamp(0.0, rack.last.toDouble());
    final focus = position.round();
    final flow = rack.position.isAnimating ? rack.position.velocity : 0.0;
    final bounds = (Offset.zero & size).inflate(camera.diameter * .25);
    _frames.clear();
    for (
      var i = math.max(0, focus - 5);
      i <= math.min(rack.last, focus + 5);
      i++
    ) {
      final pose = camera.pose(i - position, flow);
      if (camera.visible(pose, bounds)) _frames.add((index: i, pose: pose));
    }
    _frames.sort((a, b) => a.pose.z.compareTo(b.pose.z));
    final d = camera.diameter;
    // Interpolate prefiltered prints, without a full-size blur pass per
    // event. Only this painter observes the continuously changing strength.
    final prints = rack.textures.images;
    final opacity = (rack.amount * 1.4).clamp(0.0, 1.0);
    final level = rack.strength.value * rack.amount * (prints.length - 1);
    final lower = level.floor();
    final mix = level - lower;
    // Taper the underlying pass near the next level so translucent rims
    // are continuous as the two prefiltered images exchange roles.
    final brush = Paint()
      ..filterQuality = FilterQuality.low
      ..color = Colors.white.withValues(
        alpha: opacity * (1 - mix * mix * mix * mix),
      );
    final blend = Paint()
      ..filterQuality = FilterQuality.low
      ..color = Colors.white.withValues(alpha: opacity * mix);
    const dest = Rect.fromLTWH(
      -_RushPrints._width / 2,
      -_RushPrints._height / 2,
      _RushPrints._width * 1.0,
      _RushPrints._height * 1.0,
    );
    for (final frame in _frames) {
      final pose = frame.pose;
      canvas.save();
      canvas.translate(pose.center.dx, pose.center.dy);
      canvas.scale(pose.zoom);
      canvas.transform(pose.view.project(d).storage);
      canvas.scale(d / _RushPrints._diameter);
      final src = rack.textures.source(
        frame.index,
        rack.tracks[frame.index].cover,
      );
      canvas.drawImageRect(prints[lower], src, dest, brush);
      if (mix > 0) {
        canvas.drawImageRect(prints[lower + 1], src, dest, blend);
      }
      canvas.restore();
    }
  }

  // Resolve a click against the last painted planes, even between wheel ticks.
  int? pick(Offset point) {
    final d = rack.camera.diameter;
    for (final frame in _frames.reversed) {
      final pose = frame.pose;
      final inverse = Matrix4.tryInvert(pose.view.project(d));
      if (inverse == null) continue;
      final local = MatrixUtils.transformPoint(
        inverse,
        (point - pose.center) / pose.zoom,
      );
      if (local.distance <= d / 2) return frame.index;
    }
    return null;
  }

  @override
  bool shouldRepaint(_RushPainter oldDelegate) => true;
}

// Use the same resize key as DiscFace and its Hero. Cached and in-flight
// images are immediate. A rapidly passing uncached print must remain on the
// rack for a few frames before starting new network or decode work.
class _PassingCover extends ResizeImage {
  const _PassingCover(
    super.imageProvider,
    this.visible, {
    required super.width,
  });
  final bool Function() visible;

  @override
  void resolveStreamForKey(
    ImageConfiguration configuration,
    ImageStream stream,
    ResizeImageKey key,
    ImageErrorListener handleError,
  ) {
    if (stream.completer != null ||
        PaintingBinding.instance.imageCache.containsKey(key)) {
      super.resolveStreamForKey(configuration, stream, key, handleError);
      return;
    }
    // Let the short entry blend finish before an uncached passing face
    // can start a request. The predicted landing is warmed independently.
    Timer(const Duration(milliseconds: 82), () {
      if (!visible()) return;
      try {
        super.resolveStreamForKey(configuration, stream, key, handleError);
      } catch (error, stack) {
        handleError(error, stack);
      }
    });
  }
}

class _RackDisc extends StatefulWidget {
  const _RackDisc({
    required this.menu,
    required this.diameter,
    required this.view,
    required this.track,
    required this.active,
    required this.queue,
    required this.heroTag,
    required this.rapid,
    required this.onReady,
    required this.busy,
    required this.onActivate,
    required this.onMore,
    required this.onHoldDown,
  });
  final Track track;
  final DiscMenuLayer? menu;
  final String? heroTag;
  final bool active, queue, busy, rapid;
  final double diameter;
  final _View view;
  final VoidCallback onActivate, onReady;
  final VoidCallback? onMore;
  final PointerDownEventListener? onHoldDown;

  @override
  State<_RackDisc> createState() => _RackDiscState();
}

class _RackDiscState extends State<_RackDisc>
    with SingleTickerProviderStateMixin {
  late DiscFace _face = _print();
  DiscFace _print() {
    final track = widget.track;
    final size = widget.queue ? DiscFace.rackSize : DiscFace.gallerySize;
    final url = track.cover;
    final remote = url.startsWith('http') || url.startsWith('//');
    return DiscFace(
      track,
      resolution: size,
      artwork: DiscFace._art(
        widget.rapid && remote
            ? _PassingCover(
                coverProvider(url),
                () => mounted && widget.track.cover == url,
                width: size,
              )
            : ResizeImage(coverProvider(url), width: size),
        size,
        onReady: widget.onReady,
      ),
    );
  }

  late final _sway = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 3650),
  );
  bool _hover = false;
  Offset _pointer = Offset.zero;
  bool _reduce = false;

  void _sync() {
    if (widget.active && !_reduce && !widget.busy) {
      if (!_sway.isAnimating) _sway.repeat();
    } else if (_sway.isAnimating) {
      _sway.stop();
    }
    if (widget.busy) {
      _hover = false;
      _pointer = Offset.zero;
    }
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _reduce = MediaQuery.disableAnimationsOf(context);
    _sync();
  }

  @override
  void didUpdateWidget(_RackDisc oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.track != widget.track || oldWidget.queue != widget.queue) {
      _face = _print();
    }
    _sync();
  }

  @override
  void dispose() {
    _sway.dispose();
    super.dispose();
  }

  void _mark(PointerEvent event) {
    if (widget.busy || event.buttons != 0) return;
    final pointer = _reduce
        ? Offset.zero
        : (event.localPosition / widget.diameter - const Offset(.5, .5)) * .21;
    if (!_hover || (pointer - _pointer).distanceSquared > .000004) {
      setState(() {
        _hover = true;
        _pointer = pointer;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final track = widget.track;
    final diameter = widget.diameter;
    final menu = widget.menu;
    final phoneLift = menu != null && phoneLayout(context);
    // During motion the print and hit surface use the very same matrix.
    final projection = widget.view.project(diameter);
    final visual = AnimatedBuilder(
      animation: menu == null || phoneLift
          ? _sway
          : Listenable.merge([_sway, menu]),
      // The whole surface sways together, including both fixed light layers.
      child: DiscPlane._surface(
        TweenAnimationBuilder<double>(
          tween: Tween(end: _hover ? 1 : 0),
          curve: Curves.easeOut,
          duration: _reduce ? Duration.zero : const Duration(milliseconds: 330),
          child: _face,
          builder: (_, amount, disc) => CustomPaint(
            foregroundPainter: amount > 0 ? _PencilRing(amount) : null,
            child: disc,
          ),
        ),
      ),
      builder: (_, surface) {
        final phase = widget.active && !_reduce && !widget.busy
            ? _sway.value * math.pi * 2
            : 0;
        return DiscPlane._project(
          phase == 0 && _pointer == Offset.zero
              ? projection
              : widget.view.project(
                  diameter,
                  dx: math.sin(phase) * .022 + _pointer.dy,
                  dy: math.sin(phase * 2) * .014 + _pointer.dx,
                ),
          surface!,
          lift: !phoneLift && menu?.value == track.key ? menu!._link : null,
        );
      },
    );
    final hold = widget.onHoldDown;
    final gestures = GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: hold == null ? widget.onActivate : null,
      onSecondaryTap: widget.onMore,
      onLongPress: hold == null ? widget.onMore : null,
    );
    final face = Stack(
      fit: StackFit.expand,
      clipBehavior: Clip.none,
      children: [
        IgnorePointer(
          // The phone menu measures the rack, not a moving follower. Let
          // the hidden source keep its phase without projecting empty frames.
          child: phoneLift
              ? ValueListenableBuilder(
                  valueListenable: menu,
                  child: visual,
                  builder: (_, lifted, disc) =>
                      lifted == track.key ? const SizedBox.expand() : disc!,
                )
              : visual,
        ),
        // Hover and taps share the disc's base projection so the rim stays
        // stable as the artwork tilts under the pointer.
        Transform(
          alignment: Alignment.center,
          transform: projection,
          child: ClipOval(
            clipBehavior: Clip.none,
            child: MouseRegion(
              cursor: SystemMouseCursors.click,
              onEnter: _mark,
              onHover: _mark,
              onExit: (_) {
                if (_hover) {
                  setState(() {
                    _hover = false;
                    _pointer = Offset.zero;
                  });
                }
              },
              child: hold == null
                  ? gestures
                  : Listener(onPointerDown: hold, child: gestures),
            ),
          ),
        ),
      ],
    );
    if (widget.queue) return face;
    return HeroMode(
      enabled: widget.active,
      child: Hero(
        tag: widget.heroTag ?? 'cover:${track.key}',
        transitionOnUserGestures: phoneLayout(context),
        createRectTween: (a, b) => RectTween(begin: a, end: b),
        child: face,
      ),
    );
  }
}

class _PencilRing extends CustomPainter {
  const _PencilRing(this.progress, {this.highlighted = false});
  final double progress;
  final bool highlighted;

  @override
  void paint(Canvas canvas, Size size) {
    final d = size.width;
    final paint = Paint()
      ..style = PaintingStyle.stroke
      ..strokeCap = StrokeCap.round;
    canvas.translate(d / 2, d / 2);
    if (highlighted) {
      final radius = Offset(d / 2, d / 2);
      paint.shader = ui.Gradient.linear(
        -radius,
        radius,
        const [
          Color(0xffffd48b),
          Color(0xfffcf7dd),
          Color(0xffb9e5ff),
          Color(0xffffe0b6),
        ],
        const [0.0, .33, .68, 1.0],
      );
    }
    for (var stroke = 0; stroke < 2; stroke++) {
      final path = Path();
      final span = math.pi * (stroke == 0 ? 2.03 : 1.68) * progress;
      final steps = (116 * progress).ceil().clamp(1, 116);
      for (var i = 0; i <= steps; i++) {
        final a = span * i / steps + (stroke == 0 ? -1.8 : -.68);
        final r =
            d *
            (.522 +
                stroke * .012 +
                .006 * math.sin(4 * a + stroke) +
                .003 * math.sin(9 * a - stroke));
        final x = math.cos(a) * r, y = math.sin(a) * r;
        if (i == 0) {
          path.moveTo(x, y);
        } else {
          path.lineTo(x, y);
        }
      }
      paint
        ..color = highlighted
            ? Colors.white.withValues(alpha: stroke == 0 ? 1 : .84)
            : discInk.withValues(alpha: (stroke == 0 ? .86 : .55) * progress)
        ..strokeWidth = (d * (stroke == 0 ? .004 : .0026)).clamp(.9, 2.4);
      if (highlighted) paint.strokeWidth *= stroke == 0 ? 1.25 : 1.12;
      canvas.drawPath(path, paint);
    }
  }

  @override
  bool shouldRepaint(_PencilRing oldDelegate) =>
      oldDelegate.progress != progress ||
      oldDelegate.highlighted != highlighted;
}

/// The number is the progress of the transition. Only its final segment is
/// released when the corresponding catalogue / playback request completes.
class _OrbitDigits extends CustomPainter {
  _OrbitDigits(this.diameter, this.reveal, this.extraction, this.loading)
    : super(repaint: Listenable.merge([reveal, extraction, loading]));
  final double diameter;
  final Animation<double>? reveal, extraction, loading;
  @override
  void paint(Canvas canvas, Size size) {
    final orbit = (reveal?.value ?? 1) / _DiscFanState._orbitEnd;
    final arrival =
        orbit < 1 &&
        (extraction?.value ?? 1) == 1 &&
        extraction?.status != AnimationStatus.reverse;
    final progress = arrival ? orbit : loading?.value ?? 1;
    if (progress >= 1) return;
    final t = (progress / (arrival ? .84 : .92)).clamp(0.0, 1.0);
    final number = t * 100;
    // Leave each count legible for most of its travel. Only the tail of
    // each interval rolls into the next number.
    final v = number.floor() + ((number % 1 - .76) / .24).clamp(0.0, 1.0);
    final angle = (.5 + t) * math.pi;
    final em = (diameter * .144).clamp(22.0, 76.0);
    final radius = diameter * (arrival ? .575 : .60);
    final point = size.center(
      Offset(
        math.cos(angle) * math.min(radius, size.width * .5 - em),
        math.sin(angle) * math.min(radius, size.height * .5 - em * .57),
      ),
    );
    final alpha = ((1 - progress) / (arrival ? .09 : .045)).clamp(0.0, 1.0);
    final style = TextStyle(
      fontFamily: 'Baskerville',
      fontSize: em,
      height: 1.04,
      letterSpacing: -em * .048,
      color: discInk.withValues(alpha: alpha),
      fontFeatures: const [ui.FontFeature.tabularFigures()],
    );
    canvas.save();
    canvas.translate(point.dx, point.dy);
    canvas.clipRect(
      Rect.fromCenter(center: Offset.zero, width: em * 2.3, height: em * 1.04),
    );
    for (int n = v.floor(); n <= math.min(100, v.ceil()); n++) {
      final distance = n - v;
      final text = TextPainter(
        text: TextSpan(
          text: n.toString().padLeft(2, '0'),
          style: style.copyWith(
            color: discInk.withValues(alpha: alpha * (1 - distance.abs())),
          ),
        ),
        textDirection: TextDirection.ltr,
      )..layout();
      text.paint(
        canvas,
        Offset(-text.width * .5, -text.height * .5 + distance * em * .73),
      );
      text.dispose();
    }
    canvas.restore();
  }

  @override
  bool shouldRepaint(_OrbitDigits oldDelegate) =>
      reveal != oldDelegate.reveal ||
      extraction != oldDelegate.extraction ||
      diameter != oldDelegate.diameter ||
      loading != oldDelegate.loading;
}
