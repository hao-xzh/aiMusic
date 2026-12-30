part of '../player.dart';

class MiniPlayerSurface extends StatelessWidget {
  const MiniPlayerSurface({
    super.key,
    required this.cover,
    required this.overHomeWall,
    required this.builder,
  });

  final String cover;
  final bool overHomeWall;
  final Widget Function(BuildContext, Color) builder;

  @override
  Widget build(BuildContext context) => _ArtworkTone(
    cover: cover,
    builder: (context, tone) {
      if (isPadDevice) _queueTransition(context)?.registerTabletDock(context);
      final fill = overHomeWall
          ? tone.surface.withValues(alpha: .82)
          : tone.surface;
      final ink = tone.ink;
      return Container(
        clipBehavior: Clip.antiAlias,
        decoration: BoxDecoration(
          color: fill,
          borderRadius: BorderRadius.circular(14),
          border: Border.all(width: .5, color: ink.withValues(alpha: .30)),
        ),
        child: builder(context, ink),
      );
    },
  );
}

/// Share the small cached palette with the rack without giving it dock chrome.
class _ArtworkTone extends StatefulWidget {
  const _ArtworkTone({
    required this.cover,
    required this.builder,
    this.glass = false,
  });
  final bool glass;
  final String cover;
  final Widget Function(BuildContext, _MiniCoverTone) builder;

  @override
  State<_ArtworkTone> createState() => _ArtworkToneState();
}

class _ArtworkToneState extends State<_ArtworkTone> {
  _MiniCoverTone _tone = _MiniCoverTone.fallback;
  ImageStream? _stream;
  ImageStreamListener? _listener;
  String? _cover;
  int _revision = 0;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _update();
  }

  @override
  void didUpdateWidget(covariant _ArtworkTone oldWidget) {
    super.didUpdateWidget(oldWidget);
    _update();
  }

  void _detachImage() {
    if (_listener case final listener?) _stream?.removeListener(listener);
    _stream = null;
    _listener = null;
  }

  _MiniCoverTone _sampleTone(_ArtworkPixels sample) {
    if (!widget.glass) return sample.squareTone;
    final palette = sample.roomPalette;
    return _MiniCoverTone(palette.first, palette.accent);
  }

  void _update() {
    final source = widget.cover;
    if (_cover == source) return;
    _cover = source;
    final revision = ++_revision;
    _detachImage();
    if (source.isEmpty) {
      _tone = _MiniCoverTone.fallback;
      return;
    }
    final cached = _artworkSamples[source];
    if (cached != null) {
      if (cached.pixels case final pixels?) {
        _tone = _sampleTone(pixels);
      } else {
        unawaited(_setSample(cached.pending, revision));
      }
      return;
    }

    _stream = ResizeImage.resizeIfNeeded(
      128,
      null,
      coverProvider(source),
    ).resolve(createLocalImageConfiguration(context));
    _listener = ImageStreamListener(
      (info, _) {
        if (!mounted || revision != _revision) {
          info.dispose();
          return;
        }
        final sample = _samplePlayerArtwork(source, info.image);
        info.dispose();
        _detachImage();
        unawaited(_setSample(sample, revision));
      },
      onError: (_, _) {
        if (!mounted || revision != _revision) return;
        _detachImage();
        unawaited(_setSample(Future<_ArtworkPixels?>.value(), revision));
      },
    );
    _stream!.addListener(_listener!);
  }

  Future<void> _setSample(Future<_ArtworkPixels?> future, int revision) async {
    final sample = await future;
    if (!mounted || revision != _revision) return;
    final target = sample == null
        ? _MiniCoverTone.fallback
        : _sampleTone(sample);
    if (_tone != target) setState(() => _tone = target);
  }

  @override
  void dispose() {
    _detachImage();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => TweenAnimationBuilder<_MiniCoverTone>(
    tween: _MiniToneTween(end: _tone),
    duration: MediaQuery.disableAnimationsOf(context)
        ? Duration.zero
        : _coverFade,
    curve: Curves.fastOutSlowIn,
    builder: (context, tone, _) => widget.builder(context, tone),
  );
}

class _MiniCoverTone {
  const _MiniCoverTone(this.surface, this.accent);

  static const fallback = _MiniCoverTone(Color(0xff10151b), Colors.transparent);

  final Color surface, accent;

  Color get ink {
    final base = surface.computeLuminance();
    final solid = (base + .05) / .05 >= 1.05 / (base + .05)
        ? Colors.black
        : Colors.white;
    var candidate = _mixCoverColor(
      solid,
      accent.withValues(alpha: 1),
      accent.a,
    );
    for (var attempt = 0; attempt < 16; attempt++) {
      final luminance = candidate.computeLuminance();
      if ((math.max(base, luminance) + .05) /
              (math.min(base, luminance) + .05) >=
          4.5) {
        return candidate;
      }
      candidate = _mixCoverColor(candidate, solid, .18);
    }
    return solid;
  }
}

class _MiniToneTween extends Tween<_MiniCoverTone> {
  _MiniToneTween({super.end});

  @override
  _MiniCoverTone lerp(double t) => _MiniCoverTone(
    _mixCoverColor(begin!.surface, end!.surface, t),
    _mixCoverColor(begin!.accent, end!.accent, t),
  );
}

double _linearComponent(double encoded) => encoded <= .04045
    ? encoded / 12.92
    : math.pow((encoded + .055) / 1.055, 2.4).toDouble();

double _encodedComponent(double linear) =>
    (linear <= .0031308
            ? linear * 12.92
            : 1.055 * math.pow(linear, 1 / 2.4) - .055)
        .clamp(0.0, 1.0);

(double, double, double) _coverLab(double red, double green, double blue) {
  final r = _linearComponent(red),
      g = _linearComponent(green),
      b = _linearComponent(blue);
  final l = math
      .pow(.41222147 * r + .53633255 * g + .05144599 * b, 1 / 3)
      .toDouble();
  final m = math
      .pow(.21190350 * r + .68069955 * g + .10739696 * b, 1 / 3)
      .toDouble();
  final s = math
      .pow(.08830246 * r + .28171884 * g + .62997870 * b, 1 / 3)
      .toDouble();
  return (
    .21045426 * l + .79361779 * m - .00407205 * s,
    1.97799850 * l - 2.42859221 * m + .45059371 * s,
    .02590404 * l + .78277177 * m - .80867577 * s,
  );
}

Color _mixCoverColor(Color a, Color b, double t) {
  if (t <= 0 || a == b) return a;
  if (t >= 1) return b;
  final start = _coverLab(a.r, a.g, a.b);
  final end = _coverLab(b.r, b.g, b.b);
  final l = ui.lerpDouble(start.$1, end.$1, t)!;
  final u = ui.lerpDouble(start.$2, end.$2, t)!;
  final v = ui.lerpDouble(start.$3, end.$3, t)!;
  final lr = l + .3963377774 * u + .2158037573 * v;
  final mr = l - .1055613458 * u - .0638541728 * v;
  final sr = l - .0894841775 * u - 1.2914855480 * v;
  final lc = lr * lr * lr, mc = mr * mr * mr, sc = sr * sr * sr;
  return Color.from(
    alpha: ui.lerpDouble(a.a, b.a, t)!,
    red: _encodedComponent(
      4.0767416621 * lc - 3.3077115913 * mc + .2309699292 * sc,
    ),
    green: _encodedComponent(
      -1.2684380046 * lc + 2.6097574011 * mc - .3413193965 * sc,
    ),
    blue: _encodedComponent(
      -.0041960863 * lc - .7034186147 * mc + 1.7076147010 * sc,
    ),
  );
}

int _coverDistance(int a, int b) {
  final dl = (a >> 16 & 255) - (b >> 16 & 255);
  final da = (a >> 8 & 255) - (b >> 8 & 255);
  final db = (a & 255) - (b & 255);
  return dl * dl + da * da + db * db;
}

class _CoverBodyGroup {
  _CoverBodyGroup(this.seed);

  final int seed;
  double weight = 0, neighbors = 0;
  double _lightness = 0, _a = 0, _b = 0;
  double get score => weight + neighbors * .28;
  double get lightness => _lightness / weight;

  double get chroma {
    final a = _a / weight - 128, b = _b / weight - 128;
    return math.sqrt(a * a + b * b);
  }

  void add(int lab, double opacity) {
    weight += opacity;
    _lightness += (lab >> 16 & 255) * opacity;
    _a += (lab >> 8 & 255) * opacity;
    _b += (lab & 255) * opacity;
  }

  Color representative(Uint32List pixels, Int32List labs) {
    final center =
        lightness.round() << 16 |
        (_a / weight).round() << 8 |
        (_b / weight).round();
    var best = 0, distance = 1 << 30;
    for (var i = 0; i < labs.length; i++) {
      final lab = labs[i];
      if (lab < 0 || _coverDistance(lab, seed) > 400) continue;
      final gap = _coverDistance(lab, center);
      if (gap >= distance) continue;
      distance = gap;
      best = pixels[i];
      if (gap == 0) break;
    }
    if (chroma >= 7) return Color(0xff000000 | best & 0xffffff);
    final gray =
        (.2126 * (best >> 16 & 255) +
                .7152 * (best >> 8 & 255) +
                .0722 * (best & 255))
            .round();
    return Color.fromARGB(255, gray, gray, gray);
  }
}

// Apply the Android CoverColorSample body scores to the already cached pixels
// of the actual center crop. The dock uses 1:1, the player supplies its aspect.
_MiniCoverTone _sampleCoverTone(_ArtworkPixels source, double aspect) {
  const grid = 24;
  final pixels = Uint32List(grid * grid);
  final labs = Int32List(grid * grid)..fillRange(0, grid * grid, -1);
  final labByPixel = <int, int>{};
  final groups = <_CoverBodyGroup>[];
  final width = source.width * math.min(1.0, aspect / source.aspect);
  final height = source.height * math.min(1.0, source.aspect / aspect);
  final left = (source.width - width) / 2;
  final top = (source.height - height) / 2;
  for (var i = 0; i < pixels.length; i++) {
    final x = (left + (i % grid + .5) * width / grid).floor();
    final y = (top + (i ~/ grid + .5) * height / grid).floor();
    final rgba = source.bytes.getUint32((y * source.width + x) * 4);
    final alpha = rgba & 255;
    if (alpha < 32) continue;
    final rgb = rgba >> 8;
    final lab = labByPixel.putIfAbsent(rgb, () {
      final (l, a, b) = _coverLab(
        (rgb >> 16 & 255) / 255,
        (rgb >> 8 & 255) / 255,
        (rgb & 255) / 255,
      );
      return (l * 255).round().clamp(0, 255) << 16 |
          (a * 255 + 128).round() << 8 |
          (b * 255 + 128).round();
    });
    pixels[i] = rgb;
    labs[i] = lab;
    _CoverBodyGroup? closest;
    var distance = 401;
    for (final group in groups) {
      final gap = _coverDistance(lab, group.seed);
      if (gap >= distance) continue;
      closest = group;
      distance = gap;
      if (gap == 0) break;
    }
    if (closest == null) {
      closest = _CoverBodyGroup(lab);
      groups.add(closest);
    }
    final weight = alpha / 255;
    closest.add(lab, weight);
    if (i % grid != 0 &&
        labs[i - 1] >= 0 &&
        _coverDistance(labs[i - 1], lab) <= 400) {
      closest.neighbors += weight;
    }
    if (i >= grid &&
        labs[i - grid] >= 0 &&
        _coverDistance(labs[i - grid], lab) <= 400) {
      closest.neighbors += weight;
    }
  }
  _CoverBodyGroup? ambient, accent;
  var accentScore = 0.0;
  for (final group in groups) {
    if (ambient == null || group.score > ambient.score) ambient = group;
    final chroma = group.chroma;
    if (group.weight < pixels.length * .09 ||
        group.neighbors < group.weight * 1.20 ||
        chroma < 18 ||
        group.lightness < 45 ||
        group.lightness > 247) {
      continue;
    }
    final score = group.score * (.9 + math.min(.25, chroma / 180));
    if (score > accentScore) {
      accent = group;
      accentScore = score;
    }
  }
  return _MiniCoverTone(
    ambient?.representative(pixels, labs) ?? _MiniCoverTone.fallback.surface,
    accent?.representative(pixels, labs) ?? Colors.transparent,
  );
}
