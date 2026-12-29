part of '../entry.dart';

const _entryCoverHeight = 400.0;
const _entryCoverZoom = 1.025;
const _entryCoverSeam = .86;

class _EntryCover extends StatefulWidget {
  const _EntryCover(this.source, this.builder);

  final String? source;
  final Widget Function(_EntryCoverSample?) builder;

  @override
  State<_EntryCover> createState() => _EntryCoverState();
}

class _EntryCoverState extends State<_EntryCover> {
  _EntryCoverSample? _sample;
  ImageStream? _stream;
  late final _listener = ImageStreamListener(
    _read,
    onError: (_, _) => _clearSample(),
  );
  int _generation = 0;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _resolve();
  }

  @override
  void didUpdateWidget(_EntryCover oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.source != widget.source) _resolve();
  }

  void _resolve() {
    final source = _entryString(widget.source);
    final image = source == null ? null : coverProvider(source);
    final stream = image == null
        ? null
        : ResizeImage(
            image,
            width: 48,
            height: 48,
            policy: ResizeImagePolicy.fit,
          ).resolve(createLocalImageConfiguration(context));
    if (_stream?.key == stream?.key) return;
    _generation++;
    _stream?.removeListener(_listener);
    _sample = null;
    _stream = stream;
    _stream?.addListener(_listener);
  }

  Future<void> _read(ImageInfo info, bool synchronous) async {
    final generation = _generation;
    try {
      final pixels = await info.image.toByteData(
        format: ui.ImageByteFormat.rawStraightRgba,
      );
      if (pixels != null && mounted && generation == _generation) {
        setState(
          () => _sample = _EntryCoverSample(
            pixels,
            info.image.width,
            info.image.height,
          ),
        );
      }
    } on Exception {
      if (mounted && generation == _generation) {
        _clearSample();
      }
    } finally {
      info.dispose();
    }
  }

  void _clearSample() {
    if (_sample != null) setState(() => _sample = null);
  }

  @override
  void dispose() {
    _stream?.removeListener(_listener);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => widget.builder(_sample);
}

typedef _CoverTone = ({
  Color surface,
  Color first,
  Color middle,
  Color last,
  double shade,
});

/// The artwork uses the same dominant-color and seam continuity rules as Android.
class _EntryCoverSample {
  _EntryCoverSample(ByteData pixels, this.width, this.height)
    : rgb = Uint32List(width * height),
      lab = Uint32List(width * height) {
    for (var i = 0; i < rgb.length; i++) {
      final red = pixels.getUint8(i * 4);
      final green = pixels.getUint8(i * 4 + 1);
      final blue = pixels.getUint8(i * 4 + 2);
      final alpha = pixels.getUint8(i * 4 + 3);
      rgb[i] = (alpha << 24) | (red << 16) | (green << 8) | blue;
      lab[i] = _toLab(red, green, blue);
    }
  }

  static const _grid = 24;
  static const _lines = 30;
  static const _near = 20 * 20;
  static const _offsets = [0.0, -.035, .035, -.075, .075, -.13];
  static const _weights = [1.30, 1.15, 1.0, .80, .60, .55];

  final int width, height;
  final Uint32List rgb, lab;
  double? _lastAspect;
  _CoverTone? _lastTone;

  _CoverTone tone({double? cropAspect}) {
    if (_lastTone != null && _lastAspect == cropAspect) return _lastTone!;
    final aspect = width / height;
    final cropWidth = cropAspect == null
        ? 1.0
        : math.min(1.0, cropAspect / aspect) / _entryCoverZoom;
    final cropHeight = cropAspect == null
        ? 1.0
        : math.min(1.0, aspect / cropAspect) / _entryCoverZoom;
    int index(double x, double y) {
      final column = (((x - .5) * cropWidth + .5) * width).floor().clamp(
        0,
        width - 1,
      );
      final row = (((y - .5) * cropHeight + .5) * height).floor().clamp(
        0,
        height - 1,
      );
      return row * width + column;
    }

    final body = List.generate(
      _grid * _grid,
      (i) => index((i % _grid + .5) / _grid, (i ~/ _grid + .5) / _grid),
    );
    _CoverGroup? major;
    for (final group in _groups(body, grid: true)) {
      if (major == null || group.bodyScore > major.bodyScore) major = group;
    }
    final ambient = major?.representative(body, 0, body.length) ?? bg;
    final position = cropAspect == null ? .85 : _entryCoverSeam;
    final bands = _offsets.length;
    final boundary = List.generate(
      _lines * bands,
      (i) => index(
        (i ~/ bands + .5) / _lines,
        (position + _offsets[i % bands]).clamp(.02, .98),
      ),
    );
    final groups = _groups(boundary);
    Color? pick(int start, int end, {required bool local}) {
      final span = end - start;
      var bestScore = 0.0;
      _CoverGroup? best;
      for (final group in groups) {
        var covered = 0;
        var exact = 0.0;
        var deep = 0;
        var across = 0;
        var run = 0;
        var longest = 0;
        for (var line = start; line < end; line++) {
          final offset = line * bands;
          final near = List.generate(
            3,
            (band) => group.follows(boundary[offset + band]),
          ).where((value) => value).length;
          final inward =
              group.follows(boundary[offset + 3]) ||
              group.follows(boundary[offset + 5]);
          final outward =
              group.follows(boundary[offset + 2]) &&
              group.follows(boundary[offset + 4]);
          if (near < 2 || (!inward && !outward)) {
            run = 0;
            continue;
          }
          covered++;
          if (inward) deep++;
          if (outward) across++;
          longest = math.max(longest, ++run);
          for (var band = 0; band < bands; band++) {
            if (group.matches(boundary[offset + band])) exact += _weights[band];
          }
        }
        final supported = local
            ? covered >= span * .50 &&
                  longest >= span * .40 &&
                  deep >= span * .30
            : covered >= span / 3 &&
                  longest >= span * .23 &&
                  deep >= span * .23;
        final continuity = covered * 2 + longest + deep * 1.4 + across * .6;
        final saturation =
            (group.chroma / 60).clamp(0.0, 1.0) * (span - covered) * .35;
        final score = continuity + exact * .12 - saturation;
        if (supported && score > bestScore) {
          best = group;
          bestScore = score;
        }
      }
      return best?.representative(boundary, start * bands, end * bands);
    }

    final rawSurface = pick(0, _lines, local: false) ?? ambient;
    final rawFirst = pick(0, 12, local: true) ?? rawSurface;
    final rawMiddle = pick(9, 21, local: true) ?? rawSurface;
    final rawLast = pick(18, _lines, local: true) ?? rawSurface;
    final shade = [
      rawFirst,
      rawMiddle,
      rawLast,
      ambient,
    ].fold(.42, (value, color) => math.max(value, _readableShade(color)));
    Color tint(Color color, double opacity) =>
        Color.alphaBlend(Colors.black.withValues(alpha: opacity), color);
    _lastAspect = cropAspect;
    return _lastTone = (
      surface: tint(rawSurface, _readableShade(rawSurface)),
      first: tint(rawFirst, shade),
      middle: tint(rawMiddle, shade),
      last: tint(rawLast, shade),
      shade: shade,
    );
  }

  List<_CoverGroup> _groups(List<int> samples, {bool grid = false}) {
    final result = <_CoverGroup>[];
    for (var i = 0; i < samples.length; i++) {
      final pixel = samples[i];
      if (!_opaque(pixel)) continue;
      final color = lab[pixel];
      var distanceLimit = _near + 1;
      _CoverGroup? closest;
      for (final group in result) {
        final distance = _labDistance(color, group.seed);
        if (distance >= distanceLimit) continue;
        closest = group;
        distanceLimit = distance;
        if (distance == 0) break;
      }
      final group = closest ?? _CoverGroup(this, color);
      if (closest == null) result.add(group);
      final coverage = (rgb[pixel] >> 24) / 255;
      group.add(color, coverage * (grid ? 1 : _weights[i % _weights.length]));
      if (grid && i % _grid != 0 && group.similar(samples[i - 1], color)) {
        group.neighborWeight += coverage;
      }
      if (grid && i >= _grid && group.similar(samples[i - _grid], color)) {
        group.neighborWeight += coverage;
      }
    }
    return result;
  }

  bool _opaque(int pixel) => rgb[pixel] >> 24 >= 32;
}

class _CoverGroup {
  _CoverGroup(this.sample, this.seed);

  final _EntryCoverSample sample;
  final int seed;
  double weight = 0;
  double neighborWeight = 0;
  double _l = 0, _a = 0, _b = 0;

  double get bodyScore => weight + neighborWeight * .28;

  double get chroma {
    final a = _a / weight - 128;
    final b = _b / weight - 128;
    return math.sqrt(a * a + b * b);
  }

  void add(int color, double amount) {
    weight += amount;
    _l += _labL(color) * amount;
    _a += _labA(color) * amount;
    _b += _labB(color) * amount;
  }

  bool similar(int pixel, int color) =>
      sample._opaque(pixel) &&
      _labDistance(color, sample.lab[pixel]) <= _EntryCoverSample._near;

  bool matches(int pixel) => similar(pixel, seed);

  bool follows(int pixel) {
    if (!sample._opaque(pixel)) return false;
    if (matches(pixel)) return true;
    final other = sample.lab[pixel];
    int chromaSquared(int value) {
      final a = _labA(value) - 128;
      final b = _labB(value) - 128;
      return a * a + b * b;
    }

    final da = _labA(seed) - _labA(other);
    final db = _labB(seed) - _labB(other);
    final dl = _labL(seed) - _labL(other);
    return chromaSquared(seed) >= 16 * 16 &&
        chromaSquared(other) >= 16 * 16 &&
        dl * dl ~/ 3 + da * da + db * db <= 26 * 26;
  }

  Color? representative(List<int> pixels, int start, int end) {
    final center = _packLab(
      (_l / weight).round(),
      (_a / weight).round(),
      (_b / weight).round(),
    );
    var best = -1;
    var lowest = 0x7fffffff;
    for (var i = start; i < end; i++) {
      final pixel = pixels[i];
      if (!matches(pixel)) continue;
      final distance = _labDistance(center, sample.lab[pixel]);
      if (distance < lowest) {
        best = pixel;
        lowest = distance;
        if (distance == 0) break;
      }
    }
    if (best < 0) return null;
    final color = sample.rgb[best];
    if (chroma >= 7) return Color(color | 0xff000000);
    final gray =
        (.2126 * (color >> 16 & 255) +
                .7152 * (color >> 8 & 255) +
                .0722 * (color & 255))
            .round();
    return Color.fromARGB(255, gray, gray, gray);
  }
}

final _srgbLinear = List<double>.generate(256, (byte) {
  final value = byte / 255;
  return value <= .04045
      ? value / 12.92
      : math.pow((value + .055) / 1.055, 2.4).toDouble();
});

int _toLab(int red, int green, int blue) {
  final r = _srgbLinear[red];
  final g = _srgbLinear[green];
  final b = _srgbLinear[blue];
  final l = math.pow(.41222147 * r + .53633255 * g + .05144599 * b, 1 / 3);
  final m = math.pow(.21190350 * r + .68069955 * g + .10739696 * b, 1 / 3);
  final s = math.pow(.08830246 * r + .28171884 * g + .62997870 * b, 1 / 3);
  return _packLab(
    ((.21045426 * l + .79361779 * m - .00407205 * s) * 255).round().clamp(
      0,
      255,
    ),
    ((1.97799850 * l - 2.42859221 * m + .45059371 * s) * 255 + 128).round(),
    ((.02590404 * l + .78277177 * m - .80867577 * s) * 255 + 128).round(),
  );
}

int _packLab(int l, int a, int b) => (l << 16) | (a << 8) | b;
int _labL(int value) => value >> 16 & 255;
int _labA(int value) => value >> 8 & 255;
int _labB(int value) => value & 255;

int _labDistance(int first, int second) {
  final l = _labL(first) - _labL(second);
  final a = _labA(first) - _labA(second);
  final b = _labB(first) - _labB(second);
  return l * l + a * a + b * b;
}

double _readableShade(Color color, [Color foreground = muted]) {
  final maximum = (foreground.computeLuminance() + .05) / 4.5 - .05;
  if (color.computeLuminance() <= maximum) return 0;
  var low = 0.0;
  var high = 1.0;
  for (var i = 0; i < 12; i++) {
    final alpha = (low + high) / 2;
    final sample = Color.alphaBlend(
      Colors.black.withValues(alpha: alpha),
      color,
    );
    if (sample.computeLuminance() > maximum) {
      low = alpha;
    } else {
      high = alpha;
    }
  }
  return high;
}

class _EntryCoverBlend extends CustomPainter {
  const _EntryCoverBlend(this.tone);

  final _CoverTone tone;

  @override
  void paint(Canvas canvas, Size size) {
    final rect = Offset.zero & size;
    final edge = ui.Gradient.linear(
      Offset.zero,
      Offset(size.width, 0),
      [tone.first, tone.first, tone.middle, tone.last, tone.last],
      const [0, .16, .50, .84, 1],
    );
    final base = ui.Gradient.linear(
      const Offset(0, _entryCoverHeight * _entryCoverSeam),
      const Offset(0, _entryCoverHeight * 1.2),
      [
        tone.surface.withValues(alpha: 0),
        tone.surface.withValues(alpha: .18),
        tone.surface.withValues(alpha: .84),
        tone.surface,
      ],
      const [0, .30, .72, 1],
    );
    canvas.drawRect(rect, Paint()..shader = edge);
    canvas.drawRect(rect, Paint()..shader = base);
  }

  @override
  bool shouldRepaint(_EntryCoverBlend oldDelegate) => oldDelegate.tone != tone;
}
