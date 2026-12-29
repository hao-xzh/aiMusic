part of '../player.dart';

// Dimensions and pose are shared with RecordShelfRenderer.kt. The slot unit is
// a cover edge so that the same rack fits both phone and full-height windows.
const _shelfSpacing = .28;
const _shelfCamera = 2.9856406;
const _standingThickness = .045454545;
const _openThickness = .078;
const _shelfNeutral = Color(0xff28313d);

double _shelfEdge(Size stage) =>
    math.min(stage.width * .38, stage.height * .82);

double _shelfEase(double distance) {
  final d = distance.abs().clamp(0.0, 1.0);
  return d * d * (3 - 2 * d);
}

enum _ShelfSurface { front, spine, edge, back }

const _shelfFaces = [
  (_ShelfSurface.front, [0, 1, 2, 3]),
  (_ShelfSurface.spine, [4, 0, 3, 7]),
  (_ShelfSurface.spine, [1, 5, 6, 2]),
  (_ShelfSurface.edge, [4, 5, 1, 0]),
  (_ShelfSurface.edge, [3, 2, 6, 7]),
  (_ShelfSurface.back, [5, 4, 7, 6]),
];

class _ShelfFace {
  _ShelfFace(this.surface, this.vertices);

  final _ShelfSurface surface;
  final List<int> vertices;
  final corners = List<Offset>.filled(4, Offset.zero);
  final path = Path();
  Rect bounds = Rect.zero;
  int index = 0;
  double depth = 0, distance = 0, opening = 0;

  bool get broad =>
      surface == _ShelfSurface.front || surface == _ShelfSurface.back;

  bool project(_ShelfCase sleeve, int index, double distance, double opening) {
    var z = 0.0;
    for (var i = 0; i < vertices.length; i++) {
      final vertex = vertices[i];
      corners[i] = Offset(sleeve.x[vertex], sleeve.y[vertex]);
      z += sleeve.z[vertex];
    }
    var area = 0.0;
    for (var i = 0; i < corners.length; i++) {
      final a = corners[i];
      final b = corners[(i + 1) % corners.length];
      area += a.dx * b.dy - a.dy * b.dx;
    }
    if (area <= .5) return false;
    this.index = index;
    this.distance = distance;
    this.opening = opening;
    depth = z / 4;
    path.reset();
    path.addPolygon(corners, true);
    bounds = path.getBounds();
    return true;
  }

  bool near(Offset position, double tolerance) {
    if (!bounds.inflate(tolerance).contains(position)) return false;
    for (var i = 0; i < corners.length; i++) {
      final start = corners[i];
      final edge = corners[(i + 1) % corners.length] - start;
      final gap = position - start;
      final length = edge.distanceSquared;
      if (length == 0) continue;
      final t = ((gap.dx * edge.dx + gap.dy * edge.dy) / length).clamp(
        0.0,
        1.0,
      );
      if ((gap - edge * t).distanceSquared < tolerance * tolerance) return true;
    }
    return false;
  }
}

class _ShelfCase {
  final x = Float64List(8), y = Float64List(8), z = Float64List(8);
  final faces = [
    for (final (surface, vertices) in _shelfFaces)
      _ShelfFace(surface, vertices),
  ];
}

class _ShelfScene {
  final _cases = <_ShelfCase>[];
  final faces = <_ShelfFace>[];

  void project(
    Size size,
    int length,
    double position,
    int? open,
    double opening,
    bool horizontal,
  ) {
    faces.clear();
    final cover = _shelfEdge(size);
    if (cover <= 0 || length == 0) return;
    final focal = size.height / (2 * math.tan(math.pi / 12));
    final edge = cover * _shelfCamera / focal;
    final half = edge / 2;
    final center = size.center(Offset.zero);
    final openGap = horizontal ? 1.14 : 1.09;
    final relativeOpen = open == null
        ? 0.0
        : opening * (1 - _shelfEase(open - position));
    final radius =
        (size.width / 2 / (cover * _shelfSpacing)).ceil().clamp(5, 20) + 4;
    final first = math.max(0, position.round() - radius);
    final last = math.min(length - 1, position.round() + radius);
    while (_cases.length < last - first + 1) {
      _cases.add(_ShelfCase());
    }
    final viewport = Offset.zero & size;
    for (var index = first; index <= last; index++) {
      final sleeve = _cases[index - first];
      final relative = index - position;
      final side = relative < 0 ? -1 : 1;
      final distance = relative.abs();
      final ease = _shelfEase(relative);
      final slotX =
          edge *
          (_shelfSpacing * relative +
              side * ease * (openGap - _shelfSpacing) * relativeOpen);
      final standingYaw = 90 + side * 8 * _shelfEase(relative / 3);
      final selected = index == open ? opening * (1 - ease) : 0.0;
      final yaw = ui.lerpDouble(standingYaw, 38, selected)! * math.pi / 180;
      final pitch = 19 * selected * math.pi / 180;
      final roll = -3.5 * selected * math.pi / 180;
      final thickness =
          half * ui.lerpDouble(_standingThickness, _openThickness, selected)!;
      final yawCos = math.cos(yaw), yawSin = math.sin(yaw);
      final pitchCos = math.cos(pitch), pitchSin = math.sin(pitch);
      final rollCos = math.cos(roll), rollSin = math.sin(roll);
      final pivot = half * (1 - selected);
      final centerX = slotX + pivot * yawCos;
      final centerY = -edge * .05 * selected;
      final centerZ = -pivot * yawSin;

      for (var vertex = 0; vertex < 8; vertex++) {
        final corner = vertex % 4;
        final x = corner == 0 || corner == 3 ? -half : half;
        final y = corner < 2 ? -half : half;
        final z = vertex < 4 ? thickness : -thickness;
        final pitchedY = y * pitchCos - z * pitchSin;
        final pitchedZ = y * pitchSin + z * pitchCos;
        final yawedX = x * yawCos + pitchedZ * yawSin;
        final worldX = yawedX * rollCos - pitchedY * rollSin + centerX;
        final worldY = yawedX * rollSin + pitchedY * rollCos + centerY;
        final depth = -x * yawSin + pitchedZ * yawCos + centerZ;
        final perspective = focal / (_shelfCamera - depth);
        sleeve.x[vertex] = center.dx + worldX * perspective;
        sleeve.y[vertex] = center.dy + worldY * perspective;
        sleeve.z[vertex] = depth;
      }
      _append(sleeve, index, distance, selected, viewport);
    }
    _sortFaces();
  }

  void _append(
    _ShelfCase sleeve,
    int index,
    double distance,
    double opening,
    Rect viewport,
  ) {
    for (final face in sleeve.faces) {
      if (face.project(sleeve, index, distance, opening) &&
          face.bounds.overlaps(viewport)) {
        faces.add(face);
      }
    }
  }

  void _sortFaces() {
    faces.sort((a, b) {
      final slot = b.distance.compareTo(a.distance);
      return slot == 0 ? a.depth.compareTo(b.depth) : slot;
    });
  }

  int? hit(Offset point) {
    for (final face in faces.reversed) {
      if (face.path.contains(point)) return face.index;
    }
    for (final face in faces.reversed) {
      if (face.near(point, face.surface == _ShelfSurface.spine ? 10 : 5)) {
        return face.index;
      }
    }
    return null;
  }
}

// Map a rectangle to a convex projected quad with a single projective transform,
// so album artwork stays continuous across the face without a triangle seam.
Matrix4 _shelfTransform(
  List<Offset> corners,
  double width,
  double height, {
  Offset origin = Offset.zero,
}) {
  final a = corners[0] - origin;
  final b = corners[1] - origin;
  final c = corners[2] - origin;
  final d = corners[3] - origin;
  final p = b - c;
  final q = d - c;
  final r = a - b + c - d;
  final determinant = p.dx * q.dy - q.dx * p.dy;
  final g = determinant.abs() < 1e-6
      ? 0.0
      : (r.dx * q.dy - q.dx * r.dy) / determinant;
  final h = determinant.abs() < 1e-6
      ? 0.0
      : (p.dx * r.dy - r.dx * p.dy) / determinant;
  return Matrix4.identity()
    ..setEntry(0, 0, (b.dx - a.dx + g * b.dx) / width)
    ..setEntry(0, 1, (d.dx - a.dx + h * d.dx) / height)
    ..setEntry(0, 3, a.dx)
    ..setEntry(1, 0, (b.dy - a.dy + g * b.dy) / width)
    ..setEntry(1, 1, (d.dy - a.dy + h * d.dy) / height)
    ..setEntry(1, 3, a.dy)
    ..setEntry(3, 0, g / width)
    ..setEntry(3, 1, h / height);
}

class _ShelfTexture {
  _ShelfTexture(this.image);
  final ImageInfo image;
  Color tint = _shelfNeutral;
}

class _ShelfLabels {
  final _cache = <(String, double, double, Color), TextPainter>{};

  TextPainter obtain(String text, double width, double fontSize, Color color) {
    final key = (text, width, fontSize, color);
    final cached = _cache.remove(key);
    if (cached != null) {
      _cache[key] = cached;
      return cached;
    }
    if (_cache.length >= 96) {
      _cache.remove(_cache.keys.first)?.dispose();
    }
    final layout = TextPainter(
      text: TextSpan(
        text: text,
        style: TextStyle(
          fontSize: fontSize,
          color: color,
          fontWeight: FontWeight.w500,
        ),
      ),
      textDirection: TextDirection.ltr,
      maxLines: 1,
      ellipsis: '…',
    )..layout(maxWidth: width);
    _cache[key] = layout;
    return layout;
  }

  void dispose() {
    for (final layout in _cache.values) {
      layout.dispose();
    }
  }
}

class _ShelfPainter extends CustomPainter {
  _ShelfPainter(
    this.faces,
    this.queue,
    this.textures,
    this.labels,
    this.shared,
    this.shelfPixels,
  );
  final List<_ShelfFace> faces;
  final List<Track> queue;
  final Map<String, _ShelfTexture> textures;
  final _ShelfLabels labels;
  final _ShelfFace? shared;
  final double shelfPixels;

  @override
  void paint(Canvas canvas, Size size) {
    canvas.clipRect(Offset.zero & size);
    for (final face in faces) {
      if (face.broad && face.distance < 1.2) {
        canvas.drawShadow(
          face.path.shift(Offset(0, shelfPixels * .028)),
          const Color(0x50000000),
          4.5,
          true,
        );
      }
    }
    for (final face in faces) {
      if (identical(face, shared)) continue;
      final track = queue[face.index];
      final texture = textures[track.cover];
      final base = texture?.tint ?? _shelfNeutral;
      if (!face.broad) {
        _paintShelfSide(
          canvas,
          face.surface,
          face.corners,
          face.path,
          face.opening,
          base,
          track,
          labels,
        );
        continue;
      }
      final shade = math.min(3.0, face.distance) * 8.925;
      final tint = Color.lerp(base, Colors.black, shade / 255)!;
      canvas.drawPath(face.path, Paint()..color = tint);
      canvas.save();
      canvas.transform(_shelfTransform(face.corners, 256, 256).storage);
      if (texture case final loaded?) {
        final image = loaded.image.image;
        final side = math.min(image.width, image.height).toDouble();
        canvas.drawImageRect(
          image,
          Rect.fromCenter(
            center: Offset(image.width / 2, image.height / 2),
            width: side,
            height: side,
          ),
          const Rect.fromLTWH(0, 0, 256, 256),
          Paint()..filterQuality = FilterQuality.medium,
        );
        if (shade > 0) {
          canvas.drawRect(
            const Rect.fromLTWH(0, 0, 256, 256),
            Paint()..color = Colors.black.withValues(alpha: shade / 255),
          );
        }
      } else {
        _drawLabel(
          canvas,
          track.title,
          const Offset(128, 105),
          216,
          19,
          Colors.white,
          centered: true,
        );
        _drawLabel(
          canvas,
          track.artist,
          const Offset(128, 135),
          216,
          11,
          const Color(0xffb9c2cc),
          centered: true,
        );
      }
      canvas.restore();
    }
  }

  void _drawLabel(
    Canvas canvas,
    String text,
    Offset origin,
    double width,
    double fontSize,
    Color color, {
    bool centered = false,
  }) {
    final layout = labels.obtain(text, width, fontSize, color);
    layout.paint(
      canvas,
      centered ? origin - Offset(layout.width / 2, 0) : origin,
    );
  }

  @override
  bool shouldRepaint(_ShelfPainter oldDelegate) => true;
}

void _paintShelfSide(
  Canvas canvas,
  _ShelfSurface surface,
  List<Offset> points,
  Path path,
  double opening,
  Color base,
  Track track,
  _ShelfLabels labels,
) {
  final spine = surface == _ShelfSurface.spine;
  final tint = Color.lerp(base, Colors.black, (spine ? 31 : 59) / 255)!;
  canvas.drawPath(path, Paint()..color = tint);
  if (opening > 0) {
    final rim = ui.Gradient.linear(
      spine ? points.first : points.last,
      spine ? points[1] : points.first,
      [
        Colors.black.withValues(alpha: .47 * opening),
        Colors.transparent,
        Colors.white.withValues(alpha: .55 * opening),
      ],
      const [0, .32, 1],
    );
    canvas.drawPath(path, Paint()..shader = rim);
  }
  if (!spine || path.getBounds().width < 10) return;
  final label = [
    track.title,
    track.artist,
  ].where((s) => s.isNotEmpty).join(' · ');
  final ink = tint.computeLuminance() > .33
      ? const Color(0xee111111)
      : const Color(0xf2ffffff);
  canvas.save();
  canvas.transform(_shelfTransform(points, 32, 512).storage);
  canvas.translate(22, 24);
  canvas.rotate(math.pi / 2);
  labels.obtain(label, 460, 16, ink).paint(canvas, Offset.zero);
  canvas.restore();
}
