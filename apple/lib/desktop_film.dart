import 'dart:math' as math;
import 'dart:typed_data';
import 'dart:ui' as ui;
import 'package:flutter/material.dart';

// Timing for the desktop handoff from a print to a new scene.
const filmEase = Cubic(.625, .05, 0, 1);

/// One small seamless monochrome grain tile for the stock and printed faces.
/// Kept off the animation clock and independent of album resolution.
class FilmGrain extends CustomPainter {
  const FilmGrain();
  static final ui.Shader _texture = _makeTexture();

  static ui.Shader _makeTexture() {
    const side = 128;
    final random = math.Random(405);
    final recording = ui.PictureRecorder();
    final canvas = Canvas(recording);
    final points = Float32List(side * side);
    final brush = Paint()
      ..isAntiAlias = false
      ..strokeWidth = 1;
    for (final value in const [0x0a000000, 0x06ffffff]) {
      for (var i = 0; i < points.length; i++) {
        points[i] = random.nextDouble() * side;
      }
      canvas.drawRawPoints(
        ui.PointMode.points,
        points,
        brush..color = Color(value),
      );
    }
    final picture = recording.endRecording();
    final tile = picture.toImageSync(side, side);
    picture.dispose();
    final shader = ui.ImageShader(
      tile,
      TileMode.repeated,
      TileMode.repeated,
      Matrix4.diagonal3Values(.72, .72, 1).storage,
      filterQuality: FilterQuality.low,
    );
    tile.dispose();
    return shader;
  }

  @override
  void paint(Canvas canvas, Size size) =>
      canvas.drawRect(Offset.zero & size, Paint()..shader = _texture);
  @override
  bool shouldRepaint(FilmGrain oldDelegate) => false;
}

/// Static catalogue light and a fallback for the player's Metal surface.
class FilmLight extends CustomPainter {
  const FilmLight(
    this.first,
    this.middle,
    this.last,
    this.accent, {
    this.catalogue = false,
  });
  final Color first, middle, last, accent;
  final bool catalogue;

  @override
  void paint(Canvas canvas, Size size) {
    // A soft wash needs no fine detail. Composite its gradients on a tiny
    // GPU surface, then sample that result once at display resolution. The
    // independent grain and text layers remain at the device pixel ratio.
    const w = 320, h = 200;
    final recorder = ui.PictureRecorder();
    final plane = Canvas(recorder)..scale(w.toDouble(), h.toDouble());
    if (catalogue) {
      _washLight(plane);
    } else {
      _albumGradient(plane);
    }
    final picture = recorder.endRecording();
    final texture = picture.toImageSync(w, h);
    picture.dispose();
    canvas.drawImageRect(
      texture,
      const Rect.fromLTWH(0, 0, 320, 200),
      Offset.zero & size,
      Paint()..filterQuality = FilterQuality.low,
    );
    texture.dispose();
  }

  void _albumGradient(Canvas canvas) {
    const rect = Rect.fromLTWH(0, 0, 1, 1);
    final paint = Paint()
      ..shader = ui.Gradient.linear(
        const Offset(.09, .35),
        const Offset(.88, .45),
        [first, middle],
      );
    canvas.drawRect(rect, paint);
    void bloom(Offset center, double radius, Color color) {
      paint.shader = ui.Gradient.radial(
        center,
        radius,
        [color, color.withAlpha(210), color.withAlpha(72), color.withAlpha(0)],
        const [0, .31, .68, 1],
      );
      canvas.drawRect(rect, paint);
    }

    bloom(const Offset(.82, .92), .88, last);
    bloom(const Offset(.16, .87), .71, accent);
    bloom(const Offset(.94, .04), .68, middle);
  }

  void _washLight(Canvas canvas) {
    // Colour comes from the already sampled sleeve. Normalise brightness so
    // a white sleeve never floods the centre or changes the lyric contrast.
    Color light(Color sample) {
      final hsv = HSVColor.fromColor(sample);
      return hsv
          .withSaturation((hsv.saturation * 1.24).clamp(0, .90))
          .withValue((.55 + hsv.value * .43).clamp(.55, .98))
          .toColor();
    }

    final edge = light(first);
    final opposite = light(last);
    final body = light(middle);
    final glint = accent.a == 0 ? edge : light(accent);
    final paint = Paint();
    void wash(
      Color tone,
      double opacity,
      double x,
      double y,
      double rx,
      double ry,
      double roll,
    ) {
      canvas.save();
      canvas.translate(x, y);
      canvas.rotate(roll);
      canvas.scale(rx, ry);
      paint.shader = ui.Gradient.radial(
        Offset.zero,
        1,
        [
          tone.withValues(alpha: opacity),
          tone.withValues(alpha: opacity * .62),
          tone.withValues(alpha: opacity * .15),
          tone.withValues(alpha: 0),
        ],
        const [0, .33, .7, 1],
      );
      canvas.drawRect(const Rect.fromLTRB(-1, -1, 1, 1), paint);
      canvas.restore();
    }

    wash(body, .42, .51, .51, .53, .67, -.18);
    wash(glint, .27, .35, .66, .57, .21, -.39);
    wash(edge, .17, .01, .64, .48, .75, .41);
    wash(opposite, .15, .98, .30, .31, .68, .56);
    wash(glint, .11, .71, .92, .62, .40, -.48);
    wash(body, .08, .18, .92, .54, .16, -.34);
    wash(glint, .07, .86, .33, .69, .105, -.80);
    wash(edge, .06, .34, .82, .35, .048, -.37);
  }

  @override
  bool shouldRepaint(FilmLight p) =>
      p.first != first ||
      p.middle != middle ||
      p.last != last ||
      p.accent != accent ||
      p.catalogue != catalogue;
}
