part of '../entry.dart';

class _Ribbon extends StatefulWidget {
  const _Ribbon();

  @override
  State<_Ribbon> createState() => _RibbonState();
}

class _RibbonState extends State<_Ribbon> with SingleTickerProviderStateMixin {
  late final ValueNotifier<double> _phase = ValueNotifier(0);
  late final _RibbonPainter _painter = _RibbonPainter(_phase);
  late final Ticker _ticker = createTicker(_tick);
  Duration _lastFrame = Duration.zero;

  void _tick(Duration elapsed) {
    if (_lastFrame != Duration.zero) {
      final seconds = math.min(
        (elapsed - _lastFrame).inMicroseconds / 1e6,
        .05,
      );
      _phase.value = (_phase.value + seconds * math.pi * .2) % (math.pi * 2);
    }
    _lastFrame = elapsed;
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (MediaQuery.disableAnimationsOf(context)) {
      _ticker.stop();
      _lastFrame = Duration.zero;
    } else if (!_ticker.isActive) {
      _ticker.start();
    }
  }

  @override
  void dispose() {
    _ticker.dispose();
    _phase.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => RepaintBoundary(
    child: ClipRect(
      child: CustomPaint(painter: _painter, child: const SizedBox.expand()),
    ),
  );
}

class _RibbonPainter extends CustomPainter {
  _RibbonPainter(this.phase) : super(repaint: phase) {
    var i = 0;
    for (var u = 0; u < _columns; u++) {
      for (var v = 0; v < _rows; v++) {
        final a = u * _stride + v;
        final b = a + _stride;
        _indices[i++] = a;
        _indices[i++] = b;
        _indices[i++] = a + 1;
        _indices[i++] = a + 1;
        _indices[i++] = b;
        _indices[i++] = b + 1;
      }
    }
  }

  static const _columns = 144;
  static const _rows = 18;
  static const _stride = _rows + 1;
  static const _count = (_columns + 1) * _stride;
  static const _faces = _columns * _rows * 2;
  static final _across = List.generate(
    _stride,
    (i) => -math.cos(i / _rows * math.pi),
  );
  static final _rim = _across.map((v) => math.pow(v.abs(), 70) * .32).toList();
  static final _glow = Paint()
    ..shader = ui.Gradient.radial(
      Offset.zero,
      1,
      const [Color(0x427acb9f), Color(0x1e8ad7ad), Color(0x008ad7ad)],
      const [0, .44, 1],
    );
  static final _contact = Paint()
    ..shader = ui.Gradient.radial(
      Offset.zero,
      1,
      const [Color(0x25718a7a), Color(0x10718a7a), Color(0x00718a7a)],
      const [0, .36, 1],
    );

  final ValueNotifier<double> phase;
  final _x = Float32List(_count);
  final _y = Float32List(_count);
  final _z = Float32List(_count);
  final _projected = Float32List(_count * 2);
  final _colors = Int32List(_count);
  final _indices = Uint16List(_faces * 3);
  final _sorted = Uint16List(_faces * 3);
  final _order = Uint16List(_faces);
  final _scratch = Uint16List(_faces);
  final _counts = Uint16List(256);
  final _depth = Float32List(_faces);
  late final _bits = Uint32List.view(_depth.buffer);
  final _paint = Paint();

  // Keep the exact depth order of the original Float32 mesh. Four stable
  // byte passes replace comparator sorting and reuse the same small buffers.
  void _sortFaces() {
    for (var face = 0; face < _faces; face++) {
      final i = face * 3;
      _order[face] = face;
      _depth[face] =
          (_z[_indices[i]] + _z[_indices[i + 1]] + _z[_indices[i + 2]]) / 3;
      final value = _bits[face];
      _bits[face] = value ^ (value >= 0x80000000 ? 0xffffffff : 0x80000000);
    }
    for (var shift = 0; shift < 32; shift += 8) {
      final first = (shift & 8) == 0;
      final input = first ? _order : _scratch;
      final output = first ? _scratch : _order;
      _counts.fillRange(0, 256, 0);
      for (var j = 0; j < _faces; j++) {
        _counts[(_bits[j] >> shift) & 255]++;
      }
      var sum = 0;
      for (var j = 0; j < 256; j++) {
        final count = _counts[j];
        _counts[j] = sum;
        sum += count;
      }
      for (var j = 0; j < _faces; j++) {
        final face = input[j];
        output[_counts[(_bits[face] >> shift) & 255]++] = face;
      }
    }
  }

  @override
  void paint(Canvas canvas, Size size) {
    if (size.isEmpty) return;
    _shadow(canvas, size, .48, .84, -12, .55, .16, _glow);
    _shadow(canvas, size, .43, .79, -15, .39, .055, _contact);
    _surface(size.width, size.height, phase.value);
    _light();
    _sortFaces();
    for (var i = 0; i < _faces; i++) {
      final face = _order[i] * 3;
      _sorted[i * 3] = _indices[face];
      _sorted[i * 3 + 1] = _indices[face + 1];
      _sorted[i * 3 + 2] = _indices[face + 2];
    }
    final mesh = ui.Vertices.raw(
      VertexMode.triangles,
      _projected,
      colors: _colors,
      indices: _sorted,
    );
    canvas.drawVertices(mesh, BlendMode.dst, _paint);
    mesh.dispose();
  }

  void _surface(double width, double height, double phase) {
    final breath = math.sin(phase) * .075;
    final lift = math.cos(phase) * .013;
    for (var column = 0; column <= _columns; column++) {
      final u = column / _columns;
      final wave = u * 4 * math.pi + .48;
      final twist = wave + .38 + breath;
      final centerX = -.08 + 1.16 * u;
      final centerY = .70 - .43 * u + .085 * math.sin(wave + breath);
      final centerZ = .055 * math.sin(wave - .7 + breath);
      final slope =
          (-.43 * height +
              .085 * height * 4 * math.pi * math.cos(wave + breath)) /
          (1.16 * width);
      final inverseLength = 1 / math.sqrt(1 + slope * slope);
      final sideX = -slope * inverseLength * math.cos(twist);
      final sideY = inverseLength * math.cos(twist);
      final sideZ = math.sin(twist);
      final halfWidth = width * (.125 + .012 * math.sin(u * math.pi));
      final baseY = (centerY + lift * math.sin(wave)) * height;
      for (var row = 0; row <= _rows; row++) {
        final v = _across[row];
        final vertex = column * _stride + row;
        final cupping = (1 - v * v) * .017 * width;
        _x[vertex] = centerX * width + v * halfWidth * sideX;
        _y[vertex] = baseY + v * halfWidth * sideY;
        _z[vertex] = centerZ * width + v * halfWidth * sideZ + cupping;
        final perspective = 1 + _z[vertex] / (width * 3.8);
        _projected[vertex * 2] =
            width * .5 + (_x[vertex] - width * .5) * perspective;
        _projected[vertex * 2 + 1] =
            height * .48 +
            (_y[vertex] - height * .48) * perspective -
            _z[vertex] * .24;
      }
    }
  }

  void _light() {
    for (var column = 0; column <= _columns; column++) {
      for (var row = 0; row <= _rows; row++) {
        final vertex = column * _stride + row;
        final beforeU = math.max(0, column - 1) * _stride + row;
        final afterU = math.min(_columns, column + 1) * _stride + row;
        final beforeV = math.max(0, row - 1) + column * _stride;
        final afterV = math.min(_rows, row + 1) + column * _stride;
        final ax = _x[afterU] - _x[beforeU];
        final ay = _y[afterU] - _y[beforeU];
        final az = _z[afterU] - _z[beforeU];
        final bx = _x[afterV] - _x[beforeV];
        final by = _y[afterV] - _y[beforeV];
        final bz = _z[afterV] - _z[beforeV];
        var nx = ay * bz - az * by;
        var ny = az * bx - ax * bz;
        var nz = ax * by - ay * bx;
        final mintSide = nz >= 0;
        final length = math.max(math.sqrt(nx * nx + ny * ny + nz * nz), .0001);
        final normal = (mintSide ? 1 : -1) / length;
        nx *= normal;
        ny *= normal;
        nz *= normal;
        final diffuse = math.max(0.0, nx * -.42 + ny * -.61 + nz * .67);
        final highlight = math.max(0.0, nx * -.23 + ny * -.33 + nz * .915);
        final h2 = highlight * highlight;
        final h4 = h2 * h2;
        final h8 = h4 * h4;
        final h18 = h8 * h8 * h2;
        final h36 = h18 * h18;
        final broad = h18 * .35;
        final pearl = h36 * h36 * .35;
        final rim = 1 - nz.abs();
        final grazing = rim * rim * rim * .16;
        final illumination = .73 + diffuse * .24;
        final white = math.min(broad + pearl + grazing + _rim[row], .9);
        int channel(int base) =>
            (base * illumination + (255 - base * illumination) * white)
                .toInt()
                .clamp(0, 255);
        _colors[vertex] =
            ((mintSide ? 244 : 252) << 24) |
            (channel(mintSide ? 166 : 218) << 16) |
            (channel(231) << 8) |
            channel(mintSide ? 199 : 230);
      }
    }
  }

  void _shadow(
    Canvas canvas,
    Size size,
    double x,
    double y,
    double rotation,
    double sx,
    double sy,
    Paint paint,
  ) {
    canvas.save();
    canvas.translate(size.width * x, size.height * y);
    canvas.rotate(rotation * math.pi / 180);
    canvas.scale(size.width * sx, size.height * sy);
    canvas.drawCircle(Offset.zero, 1, paint);
    canvas.restore();
  }

  @override
  bool shouldRepaint(_RibbonPainter oldDelegate) => oldDelegate.phase != phase;
}
