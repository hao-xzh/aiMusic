part of '../player.dart';

const _coverBase = Color(0xff142130);
const _coverFade = Duration(milliseconds: 1100);

class _ArtworkPixels {
  _ArtworkPixels(this.bytes, this.width, this.height, this.aspect);

  final ByteData bytes;
  final int width, height;
  final double aspect;
  late final _MiniCoverTone squareTone = _sampleCoverTone(this, 1);
  late final _CoverPalette roomPalette = _sampleRoom(this);
  late final Color shelfTint = _CoverPalette.fromSample(this, 1, false).surface;
}

// The desktop room spans the whole sleeve. Preserve the location and hue
// of coloured regions instead of extending one narrow edge of the artwork.
const _emptyRoom = _CoverPalette(
  Color(0xff425b7f),
  Color(0xff71516d),
  Color(0xff3e5774),
  Color(0xff384d60),
  Color(0xff5e4582),
);

_CoverPalette _sampleRoom(_ArtworkPixels art) {
  final tone = art.squareTone;
  Color readable(Color raw, double hue) {
    final hsl = HSLColor.fromColor(raw);
    final neutral = hsl.saturation < .075 || hsl.lightness < .035;
    final light = .305 + hsl.lightness * .135;
    final color = HSLColor.fromAHSL(
      1,
      neutral ? hue : hsl.hue,
      neutral ? .17 : (hsl.saturation * 1.28 + .08).clamp(.20, .79),
      light,
    ).toColor();
    // A mix of these stops stays legible behind white lyrics, including
    // bright yellow/green covers, without putting a black veil over the room.
    final luminance = color.computeLuminance();
    if (luminance <= .168) return color;
    return Color.lerp(Colors.black, color, math.sqrt(.168 / luminance))!;
  }

  Color region(double x, double y, double hue) {
    double r = 0, g = 0, b = 0, sum = 0;
    for (var row = 0; row < art.height; row++) {
      final dy = (row + .5) / art.height - y;
      for (var col = 0; col < art.width; col++) {
        final dx = (col + .5) / art.width - x;
        final reach = 1 - 4 * (dx * dx + dy * dy);
        if (reach <= 0) continue;
        final i = (row * art.width + col) * 4;
        final red = art.bytes.getUint8(i);
        final green = art.bytes.getUint8(i + 1);
        final blue = art.bytes.getUint8(i + 2);
        final chroma =
            math.max(red, math.max(green, blue)) -
            math.min(red, math.min(green, blue));
        final weight =
            reach * reach * (24 + chroma) * art.bytes.getUint8(i + 3);
        r += red * weight;
        g += green * weight;
        b += blue * weight;
        sum += weight;
      }
    }
    final sample = sum == 0
        ? tone.surface
        : Color.fromARGB(
            255,
            (r / sum).round(),
            (g / sum).round(),
            (b / sum).round(),
          );
    return readable(sample, hue);
  }

  return _CoverPalette(
    region(.2, .24, 220),
    region(.8, .20, 252),
    region(.79, .79, 215),
    readable(tone.surface, 228),
    tone.accent.a > 0 ? readable(tone.accent, 250) : region(.18, .78, 250),
  );
}

class _ArtworkSampleEntry {
  _ArtworkSampleEntry(Future<_ArtworkPixels?> read) {
    pending = read.then((sample) => pixels = sample);
  }

  late final Future<_ArtworkPixels?> pending;
  _ArtworkPixels? pixels;
}

final _artworkSamples = <String, _ArtworkSampleEntry>{};

Future<_ArtworkPixels?> _samplePlayerArtwork(String url, ui.Image source) {
  final cached = _artworkSamples.remove(url);
  if (cached != null) {
    _artworkSamples[url] = cached;
    return cached.pending;
  }
  if (_artworkSamples.length >= 40) {
    _artworkSamples.remove(_artworkSamples.keys.first);
  }
  final scale = math.min(1.0, 48 / math.max(source.width, source.height));
  final width = math.max(1, (source.width * scale).round());
  final height = math.max(1, (source.height * scale).round());
  final recorder = ui.PictureRecorder();
  Canvas(recorder).drawImageRect(
    source,
    Rect.fromLTWH(0, 0, source.width.toDouble(), source.height.toDouble()),
    Rect.fromLTWH(0, 0, width.toDouble(), height.toDouble()),
    Paint()..filterQuality = FilterQuality.medium,
  );
  final picture = recorder.endRecording();
  final sample = _ArtworkSampleEntry(
    _readArtworkSample(picture, width, height, source.width / source.height),
  );
  _artworkSamples[url] = sample;
  return sample.pending;
}

Future<_ArtworkPixels?> _readArtworkSample(
  ui.Picture picture,
  int width,
  int height,
  double aspect,
) async {
  ui.Image? thumbnail;
  try {
    thumbnail = await picture.toImage(width, height);
    final data = await thumbnail.toByteData(
      format: ui.ImageByteFormat.rawStraightRgba,
    );
    return data == null ? null : _ArtworkPixels(data, width, height, aspect);
  } on Exception {
    return null;
  } finally {
    thumbnail?.dispose();
    picture.dispose();
  }
}

class _CoverPalette {
  const _CoverPalette(
    this.first,
    this.middle,
    this.last,
    this.surface, [
    this.accent = Colors.transparent,
  ]);

  static const empty = _CoverPalette(
    _coverBase,
    _coverBase,
    _coverBase,
    _coverBase,
  );

  final Color first, middle, last, surface, accent;

  @override
  bool operator ==(Object other) =>
      identical(this, other) ||
      other is _CoverPalette &&
          first == other.first &&
          middle == other.middle &&
          last == other.last &&
          surface == other.surface &&
          accent == other.accent;
  @override
  int get hashCode => Object.hash(first, middle, last, surface, accent);

  Color get foreground =>
      surface.computeLuminance() >= .179 ? Colors.black : Colors.white;

  Color get dim =>
      foreground.withValues(alpha: foreground == Colors.black ? .55 : .62);

  Color get unsung =>
      foreground.withValues(alpha: foreground == Colors.black ? .40 : .44);

  static _CoverPalette lerp(_CoverPalette a, _CoverPalette b, double t) {
    if (t <= 0) return a;
    if (t >= 1 || identical(a, b)) return b;
    Color mix(Color start, Color end) =>
        _macPlayer ? _mixCoverColor(start, end, t) : Color.lerp(start, end, t)!;
    return _CoverPalette(
      mix(a.first, b.first),
      mix(a.middle, b.middle),
      mix(a.last, b.last),
      mix(a.surface, b.surface),
      mix(a.accent, b.accent),
    );
  }

  static _CoverPalette fromSample(
    _ArtworkPixels artwork,
    double aspect,
    bool horizontal, {
    bool lyricAccent = false,
  }) {
    final pixels = artwork.bytes;
    final width = artwork.width, height = artwork.height;
    final mac = !kIsWeb && defaultTargetPlatform == TargetPlatform.macOS;
    final sourceAspect = width / height;
    final cropWidth = math.min(1.0, aspect / sourceAspect);
    final cropHeight = math.min(1.0, sourceAspect / aspect);
    final x0 = (1 - cropWidth) / 2;
    final y0 = (1 - cropHeight) / 2;

    Color? sample(
      double across,
      double down,
      double crossRadius,
      double depthRadius,
      double coverage,
    ) {
      final left = (x0 + (across - crossRadius) * cropWidth) * width;
      final right = (x0 + (across + crossRadius) * cropWidth) * width;
      final top = (y0 + (down - depthRadius) * cropHeight) * height;
      final bottom = (y0 + (down + depthRadius) * cropHeight) * height;
      var r = 0;
      var g = 0;
      var b = 0;
      var total = 0, count = 0;
      for (
        var y = top.floor().clamp(0, height - 1);
        y <= bottom.floor().clamp(0, height - 1);
        y++
      ) {
        for (
          var x = left.floor().clamp(0, width - 1);
          x <= right.floor().clamp(0, width - 1);
          x++
        ) {
          final i = (y * width + x) * 4;
          // Transparent pixels contain no edge color. Match CoverColorSample's
          // opacity cutoff and fall back to the cached body tone on sparse edges.
          final alpha = mac ? pixels.getUint8(i + 3) : 255;
          count++;
          if (alpha < 32) continue;
          r += pixels.getUint8(i) * alpha;
          g += pixels.getUint8(i + 1) * alpha;
          b += pixels.getUint8(i + 2) * alpha;
          total += alpha;
        }
      }
      if (total < count * 255 * coverage || total == 0) return null;
      return Color.fromARGB(255, r ~/ total, g ~/ total, b ~/ total);
    }

    final rawSurface =
        (horizontal
            ? sample(.935, .5, .065, .4, 1 / 3)
            : sample(.5, .93, .4, .065, 1 / 3)) ??
        artwork.squareTone.surface;
    final chroma =
        math.max(rawSurface.r, math.max(rawSurface.g, rawSurface.b)) -
        math.min(rawSurface.r, math.min(rawSurface.g, rawSurface.b));
    final neutral =
        rawSurface.r * .213 + rawSurface.g * .715 + rawSurface.b * .072;
    final gray = Color.from(
      alpha: 1,
      red: neutral,
      green: neutral,
      blue: neutral,
    );
    final surface = Color.lerp(
      rawSurface,
      gray,
      ((chroma - .32) / .68).clamp(0.0, 1.0) * .2,
    )!;
    Color seam(double across) =>
        (horizontal
            ? sample(.896, across, .044, .13, .5)
            : sample(across, .85, .13, .044, .5)) ??
        surface;
    final tone = lyricAccent && mac
        ? (aspect == 1 ? artwork.squareTone : _sampleCoverTone(artwork, aspect))
        : null;
    return _CoverPalette(
      seam(.16),
      seam(.50),
      seam(.84),
      surface,
      tone?.accent ?? Colors.transparent,
    );
  }
}

class _CoverBackdrop extends CustomPainter {
  const _CoverBackdrop(this.palette, this.horizontal, this.extent);

  final _CoverPalette palette;
  final bool horizontal;
  final double extent;

  @override
  void paint(Canvas canvas, Size size) {
    if (extent <= 0 || size.isEmpty) return;
    final rect = Offset.zero & size;
    final edge = LinearGradient(
      begin: horizontal ? Alignment.topCenter : Alignment.centerLeft,
      end: horizontal ? Alignment.bottomCenter : Alignment.centerRight,
      colors: [
        palette.first,
        palette.first,
        palette.middle,
        palette.last,
        palette.last,
      ],
      stops: const [0, .16, .5, .84, 1],
    );
    canvas.drawRect(rect, Paint()..shader = edge.createShader(rect));

    final seam = extent * (horizontal ? .896 : .85);
    final end = extent + math.min(extent * .42, 180.0);
    final join = ((extent - seam) / (end - seam)).clamp(.05, .92);
    final surface = palette.surface;
    final backdrop = ui.Gradient.linear(
      horizontal ? Offset(seam, 0) : Offset(0, seam),
      horizontal ? Offset(end, 0) : Offset(0, end),
      [
        surface.withValues(alpha: 0),
        surface.withValues(alpha: .3),
        surface.withValues(alpha: horizontal ? .92 : .84),
        surface,
      ],
      [0, join * .5, join, 1],
    );
    canvas.drawRect(rect, Paint()..shader = backdrop);
  }

  @override
  bool shouldRepaint(_CoverBackdrop oldDelegate) =>
      oldDelegate.palette != palette ||
      oldDelegate.horizontal != horizontal ||
      oldDelegate.extent != extent;
}

LinearGradient _coverGradient(bool horizontal) => LinearGradient(
  begin: horizontal ? Alignment.centerLeft : Alignment.topCenter,
  end: horizontal ? Alignment.centerRight : Alignment.bottomCenter,
  colors: const [
    Colors.black,
    Colors.black,
    Color(0xe0000000),
    Color(0x47000000),
    Colors.transparent,
  ],
  stops: horizontal ? const [0, .68, .82, .94, 1] : const [0, .60, .76, .90, 1],
);

class _PlayerArtwork extends StatelessWidget {
  const _PlayerArtwork({
    required this.track,
    required this.horizontal,
    required this.playing,
    required this.motion,
    required this.hdrActive,
    required this.hdrExclusions,
    this.heroTag,
  });

  final Track? track;
  final bool horizontal, playing, motion, hdrActive;
  final List<Rect> hdrExclusions;
  final String? heroTag;

  @override
  Widget build(BuildContext context) {
    final source = track?.cover ?? '';
    final zoom = horizontal ? 1.0 : 1.025;
    final motionUrl = motion ? track?.extra['motionArtworkUrl'] : null;
    final showMotion =
        motionUrl is String && Uri.tryParse(motionUrl)?.scheme == 'https';
    final cover = _PlayerPicture(
      track: track,
      horizontal: horizontal,
      playing: playing,
      motion: motion,
    );
    final art = ShaderMask(
      blendMode: BlendMode.dstIn,
      shaderCallback: _coverGradient(horizontal).createShader,
      child: cover,
    );
    final bytes = track?.extra['originalCoverBytes'];
    final enhanced = source.isEmpty
        ? art
        : PipoHdrCover(
            image: coverProvider(source),
            originalBytes: bytes is Uint8List ? bytes : null,
            horizontal: horizontal,
            zoom: zoom,
            exclude: hdrExclusions,
            active: hdrActive && !showMotion,
            child: art,
          );
    return ClipRect(
      child: RepaintBoundary(
        child: heroTag == null || track == null || source.isEmpty
            ? enhanced
            : Hero(
                tag: heroTag!,
                flightShuttleBuilder:
                    (context, animation, direction, from, to) {
                      final entering = direction == HeroFlightDirection.push;
                      final image = Image(
                        excludeFromSemantics: true,
                        image: coverProvider(source),
                        fit: BoxFit.cover,
                        errorBuilder: (_, _, _) =>
                            Image.asset(defaultCover, fit: BoxFit.cover),
                      );
                      return AnimatedBuilder(
                        animation: animation,
                        child: image,
                        builder: (_, child) {
                          final mix = entering
                              ? animation.value
                              : 1 - animation.value;
                          return ShaderMask(
                            blendMode: BlendMode.dstIn,
                            shaderCallback: (bounds) => LinearGradient(
                              begin: horizontal
                                  ? Alignment.centerLeft
                                  : Alignment.topCenter,
                              end: horizontal
                                  ? Alignment.centerRight
                                  : Alignment.bottomCenter,
                              colors: [
                                Colors.black,
                                Colors.black,
                                Colors.black.withValues(alpha: 1 - .72 * mix),
                                Colors.black.withValues(alpha: 1 - mix),
                              ],
                              stops: const [0, .65, .91, 1],
                            ).createShader(bounds),
                            child: child,
                          );
                        },
                      );
                    },
                child: enhanced,
              ),
      ),
    );
  }
}

class _PlayerPicture extends StatelessWidget {
  const _PlayerPicture({
    required this.track,
    required this.horizontal,
    required this.playing,
    required this.motion,
  });
  final Track? track;
  final bool horizontal, playing, motion;
  @override
  Widget build(BuildContext context) {
    final source = track?.cover ?? '';
    final zoom = horizontal ? 1.0 : 1.025;
    final motionUrl = motion ? track?.extra['motionArtworkUrl'] : null;
    return Stack(
      fit: StackFit.expand,
      children: [
        if (source.isEmpty)
          DecoratedBox(
            decoration: BoxDecoration(
              gradient: LinearGradient(
                colors: [
                  Color.alphaBlend(mint.withValues(alpha: .18), _coverBase),
                  _coverBase,
                ],
              ),
            ),
            child: LayoutBuilder(
              builder: (context, box) => Center(
                child: SizedBox.square(
                  dimension: math.min(box.maxWidth, box.maxHeight) * .22,
                  child: _Vinyl(playing: playing),
                ),
              ),
            ),
          )
        else
          Transform.scale(
            scale: zoom,
            child: AnimatedSwitcher(
              duration:
                  !kIsWeb &&
                      defaultTargetPlatform == TargetPlatform.macOS &&
                      MediaQuery.disableAnimationsOf(context)
                  ? Duration.zero
                  : _coverFade,
              switchInCurve: Curves.easeOut,
              switchOutCurve: Curves.easeIn,
              layoutBuilder: (current, previous) => Stack(
                fit: StackFit.expand,
                children: [...previous, ?current],
              ),
              child: Image(
                key: ValueKey(source),
                excludeFromSemantics: true,
                image: coverProvider(source),
                fit: BoxFit.cover,
                errorBuilder: (_, _, _) =>
                    Image.asset(defaultCover, fit: BoxFit.cover),
              ),
            ),
          ),
        if (motionUrl is String && Uri.tryParse(motionUrl)?.scheme == 'https')
          _MotionArtwork(
            key: ValueKey(motionUrl),
            uri: Uri.parse(motionUrl),
            playing: playing,
            zoom: zoom,
          ),
      ],
    );
  }
}

class _MotionArtwork extends StatefulWidget {
  const _MotionArtwork({
    super.key,
    required this.uri,
    required this.playing,
    required this.zoom,
  });

  final Uri uri;
  final bool playing;
  final double zoom;

  @override
  State<_MotionArtwork> createState() => _MotionArtworkState();
}

class _MotionArtworkState extends State<_MotionArtwork> {
  VideoPlayerController? _video;
  bool _ready = false;

  @override
  void initState() {
    super.initState();
    if (widget.playing) unawaited(_prepare());
  }

  Future<void> _prepare() async {
    final video = VideoPlayerController.networkUrl(
      widget.uri,
      videoPlayerOptions: VideoPlayerOptions(mixWithOthers: true),
    );
    _video = video;
    try {
      await video.initialize();
      if (!mounted || _video != video) return;
      await video.setVolume(0);
      await video.setLooping(true);
      if (!mounted || _video != video) return;
      var playing = widget.playing;
      if (playing) await video.play();
      // A Mac transport update can arrive before the video is ready to show.
      while (_macPlayer &&
          mounted &&
          _video == video &&
          playing != widget.playing) {
        playing = widget.playing;
        await (playing ? video.play() : video.pause());
      }
      if (mounted && _video == video) setState(() => _ready = true);
    } on Exception {
      // The existing static cover remains visible while artwork is unavailable.
    }
  }

  @override
  void didUpdateWidget(covariant _MotionArtwork oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.playing == widget.playing) return;
    final video = _video;
    if (video == null && widget.playing) {
      unawaited(_prepare());
    } else if (video != null && _ready) {
      unawaited(widget.playing ? video.play() : video.pause());
    }
  }

  @override
  void dispose() {
    final video = _video;
    if (video != null) unawaited(video.dispose());
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final video = _video;
    if (video == null || !_ready || video.value.size.isEmpty) {
      return const SizedBox.shrink();
    }
    return Transform.scale(
      scale: widget.zoom,
      child: ClipRect(
        child: FittedBox(
          fit: BoxFit.cover,
          child: SizedBox(
            width: video.value.size.width,
            height: video.value.size.height,
            child: VideoPlayer(video),
          ),
        ),
      ),
    );
  }
}

class _Vinyl extends StatefulWidget {
  const _Vinyl({required this.playing});
  final bool playing;

  @override
  State<_Vinyl> createState() => _VinylState();
}

class _VinylState extends State<_Vinyl> with SingleTickerProviderStateMixin {
  late final _spin = AnimationController(
    vsync: this,
    duration: const Duration(seconds: 5),
  );

  @override
  void initState() {
    super.initState();
    if (widget.playing) _spin.repeat();
  }

  @override
  void didUpdateWidget(covariant _Vinyl oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.playing == oldWidget.playing) return;
    if (widget.playing) {
      _spin.repeat();
    } else {
      _spin.stop();
    }
  }

  @override
  void dispose() {
    _spin.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => ClipRRect(
    borderRadius: const BorderRadius.all(Radius.circular(18)),
    child: ColoredBox(
      color: const Color(0xfffaf9f7),
      child: Stack(
        fit: StackFit.expand,
        children: [
          RotationTransition(
            turns: _spin,
            child: SvgPicture.string(_vinylDisc),
          ),
          SvgPicture.string(_vinylNeedle),
        ],
      ),
    ),
  );
}

// The disc and fixed cutout use the original Pipo Android vector paths.
const _vinylDisc =
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 384 384">'
    '<path fill="#111111" fill-rule="evenodd" d="M192,56 A136,136 0,1 1,192,328 '
    'A136,136 0,1 1,192,56 Z M192,169 A23,23 0,1 1,192,215 A23,23 0,1 1,192,169 Z '
    'M192,87 A105,105 0,0 1,296.916,196.199 A5,5 0,0 1,286.924,195.799 '
    'A95,95 0,0 0,192,97 A5,5 0,0 1,192,87 Z"/></svg>';
const _vinylNeedle =
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 384 384">'
    '<clipPath id="disc"><circle cx="192" cy="192" r="136.5"/></clipPath>'
    '<path clip-path="url(#disc)" fill="#faf9f7" d="M84,334 L115,223 L157,226 L116,334 Z"/></svg>';
