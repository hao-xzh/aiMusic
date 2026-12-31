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
  late final Color shelfTint = _sampleShelfTint(this);
}

// The player room spans the whole sleeve. Preserve the location and hue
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
  _ArtworkSampleEntry(String url, Future<_ArtworkPixels?> read) {
    pending = read.then((sample) {
      // All consumers share this entry, including the dock and the shelf.
      // A failed thumbnail must not block a later frame or a new request.
      if (sample == null && identical(_artworkSamples[url], this)) {
        _artworkSamples.remove(url);
      }
      return pixels = sample;
    });
  }

  late final Future<_ArtworkPixels?> pending;
  _ArtworkPixels? pixels;
}

final _artworkSamples = <String, _ArtworkSampleEntry>{};

// Warm only the actual successor, using the player's original and the dock's
// thumbnail keys. Do not create another video decoder or keep frames ticking.
class _UpcomingPrint {
  _UpcomingPrint({this.fullSize = true});

  final bool fullSize;
  Timer? _delay;
  String? _source;
  ImageStream? _stream;
  ImageStreamListener? _listener;

  void schedule(
    BuildContext context,
    String? source, {
    required String? current,
    required bool Function(String) stillNext,
  }) {
    if (source == null || source.isEmpty || source == current) {
      clear();
      return;
    }
    if (source == _source) return;
    clear();
    _source = source;
    _delay = Timer(const Duration(milliseconds: 350), () {
      _delay = null;
      if (!context.mounted || !stillNext(source)) {
        clear();
        return;
      }
      final image = coverProvider(source);
      final configuration = createLocalImageConfiguration(context);
      if (fullSize) {
        unawaited(
          precacheImage(
            image,
            context,
            onError: (_, _) {
              // Failed original streams can otherwise be replayed as a cache hit
              // when the track becomes current. Leave all thumbnail keys alone.
              unawaited(image.evict(configuration: configuration));
            },
          ),
        );
        if (_artworkSamples.containsKey(source)) return;
      }
      final thumbnail = ResizeImage.resizeIfNeeded(128, null, image);
      final stream = _stream = thumbnail.resolve(configuration);
      late final ImageStreamListener listener;
      listener = ImageStreamListener(
        (frame, _) {
          try {
            if (!identical(listener, _listener)) return;
            _detach();
            if (stillNext(source)) {
              unawaited(
                _samplePlayerArtwork(source, frame.image).then((pixels) {
                  if (pixels != null && stillNext(source)) pixels.roomPalette;
                }),
              );
            }
          } finally {
            frame.dispose();
          }
        },
        onError: (_, _) {
          if (identical(listener, _listener)) _detach();
        },
      );
      _listener = listener;
      stream.addListener(listener);
    });
  }

  void _detach() {
    if (_listener != null) _stream?.removeListener(_listener!);
    _stream = null;
    _listener = null;
  }

  void clear() {
    _delay?.cancel();
    _delay = null;
    _detach();
    _source = null;
  }
}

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
    url,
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
}

// Use the lower edge of the square sleeve for the shelf, independent of the
// animated player's full-cover palette.
Color _sampleShelfTint(_ArtworkPixels artwork) {
  final pixels = artwork.bytes;
  final width = artwork.width, height = artwork.height;
  final side = math.min(width, height);
  final left = (width - side) / 2;
  final top = (height - side) / 2;
  final x0 = (left + side * .10).floor().clamp(0, width - 1);
  final x1 = (left + side * .90).floor().clamp(0, width - 1);
  final y0 = (top + side * .865).floor().clamp(0, height - 1);
  final y1 = (top + side * .995).floor().clamp(0, height - 1);
  var r = 0, g = 0, b = 0, total = 0;
  for (var y = y0; y <= y1; y++) {
    for (var x = x0; x <= x1; x++) {
      final i = (y * width + x) * 4;
      final alpha = _macPlayer ? pixels.getUint8(i + 3) : 255;
      if (alpha < 32) continue;
      r += pixels.getUint8(i) * alpha;
      g += pixels.getUint8(i + 1) * alpha;
      b += pixels.getUint8(i + 2) * alpha;
      total += alpha;
    }
  }
  final count = (x1 - x0 + 1) * (y1 - y0 + 1);
  final rawSurface = total < count * 255 / 3
      ? artwork.squareTone.surface
      : Color.fromARGB(255, r ~/ total, g ~/ total, b ~/ total);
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
  return Color.lerp(
    rawSurface,
    gray,
    ((chroma - .32) / .68).clamp(0.0, 1.0) * .2,
  )!;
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
    final enhanced = PipoHdrCover(
      image: coverProvider(source),
      horizontal: horizontal,
      zoom: zoom,
      exclude: hdrExclusions,
      active: hdrActive && source.isNotEmpty && !showMotion,
      child: art,
    );
    return ClipRect(
      child: RepaintBoundary(
        child: HeroMode(
          enabled: heroTag != null && track != null && source.isNotEmpty,
          child: Hero(
            tag: heroTag ?? this,
            flightShuttleBuilder: (context, animation, direction, from, to) {
              final fromPlayer =
                  from.findAncestorWidgetOfExactType<_PlayerArtwork>() != null;
              final playerOnTop =
                  fromPlayer == (direction == HeroFlightDirection.pop);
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
                  final mix = playerOnTop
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
      ),
    );
  }
}

class _PlayerPicture extends StatefulWidget {
  const _PlayerPicture({
    required this.track,
    required this.horizontal,
    required this.playing,
    required this.motion,
    this.disc = false,
    this.mini = false,
    this.onSettled,
  });
  final Track? track;
  final bool horizontal, playing, motion, disc, mini;
  final ValueChanged<String>? onSettled;

  // Small dock and list thumbnails can hand off directly to the player's
  // network image. Preserve bounded shuttle decodes for local originals.
  static Widget? flightCover(
    BuildContext context,
    String source,
    ImageProvider provider,
  ) {
    if (source.isEmpty ||
        provider is FileImage ||
        provider is AssetImage ||
        !phoneLayout(context)) {
      return null;
    }
    return cover(context, source, provider);
  }

  static Widget cover(
    BuildContext context,
    String source,
    ImageProvider image, {
    ImageFrameBuilder? observeFrame,
    ImageErrorListener? observeError,
    VoidCallback? onReady,
    int? width,
  }) {
    final pending = phoneLayout(context)
        ? DiscFace.pendingPrint(source, decodingWidth: width)
        : null;
    return Image(
      key: ValueKey(source),
      excludeFromSemantics: true,
      image: ResizeImage.resizeIfNeeded(width, null, image),
      fit: BoxFit.cover,
      frameBuilder: observeFrame == null && onReady == null
          ? pending
          : (context, child, frame, sync) {
              if (frame != null) onReady?.call();
              observeFrame?.call(context, child, frame, sync);
              return pending?.call(context, child, frame, sync) ?? child;
            },
      errorBuilder: (_, error, stack) {
        observeError?.call(error, stack);
        return Image.asset(
          defaultCover,
          cacheWidth: width,
          fit: BoxFit.cover,
          frameBuilder: (_, child, frame, _) {
            if (frame != null) onReady?.call();
            return child;
          },
        );
      },
    );
  }

  @override
  State<_PlayerPicture> createState() => _PlayerPictureState();
}

// A Hero mutes or detaches its original child before it builds the shuttle.
// Keep the last visible mix immediately above that Hero, local to its route.
class _DiscHeroOrigin extends StatefulWidget {
  const _DiscHeroOrigin(this.child);
  final Widget child;

  @override
  State<_DiscHeroOrigin> createState() => _DiscHeroOriginState();
}

class _DiscHeroOriginState extends State<_DiscHeroOrigin> {
  _DiscBlend? blend;

  @override
  Widget build(BuildContext context) => widget.child;
}

class _DiscBlend {
  _DiscBlend(this.previous, this.target, this.opacity);
  final Track previous;
  final String target;
  double opacity;
}

// Keep the previous print opaque and rotating until the first usable frame
// of its replacement. The two layers share one disc plane and one spin clock.
class _PlayerPictureState extends State<_PlayerPicture>
    with SingleTickerProviderStateMixin {
  late final AnimationController _fade;
  late final _opacity = _fade.drive(CurveTween(curve: Curves.easeOut));
  late Track? _base = widget.track;
  Track? _incoming;
  _DiscBlend? _flightBlend;
  bool _swapping = false, _readyQueued = false, _visible = true;
  int _revision = 0;

  String get _source => widget.track?.cover ?? '';

  @override
  void initState() {
    super.initState();
    _fade = AnimationController(vsync: this, duration: _coverFade)
      ..addListener(() => _flightBlend?.opacity = _opacity.value)
      ..addStatusListener(_status);
    _settled();
  }

  @override
  void didUpdateWidget(_PlayerPicture oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (identical(widget.track, oldWidget.track)) return;
    _select();
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _visible = TickerMode.valuesOf(context).enabled;
    if (!_visible && _swapping) _select();
  }

  void _select() {
    // A fully covered route can receive a new song too. Its first visible
    // frame must match the returning Hero, without replaying a stale fade.
    if (!_visible) {
      _revision++;
      _swapping = _readyQueued = false;
      _flightBlend = null;
      _fade.reset();
      _base = widget.track;
      _incoming = null;
      _settled();
      return;
    }
    if (_fade.isAnimating) {
      if (_incoming?.cover == widget.track?.cover) {
        _incoming = widget.track;
      } else {
        // Bound the number of retained prints on rapid Next taps. Finish
        // the visible blend, then take only the latest requested artwork.
        _fade.animateTo(1, duration: const Duration(milliseconds: 100));
      }
      return;
    }
    _revision++;
    _readyQueued = false;
    _swapping = (_base?.cover ?? '') != _source;
    _incoming = _swapping ? widget.track : null;
    if (!_swapping) {
      _base = widget.track;
      _settled();
    } else if (_source.isEmpty && !widget.mini) {
      _ready(_revision);
    }
  }

  void _ready(int revision) {
    if (revision != _revision || !_swapping || _readyQueued) return;
    _readyQueued = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || revision != _revision || !_swapping) return;
      if (MediaQuery.disableAnimationsOf(context)) {
        _status(AnimationStatus.completed);
      } else {
        _fade.forward(from: 0);
      }
    });
  }

  void _status(AnimationStatus status) {
    if (status != AnimationStatus.completed || !_swapping) return;
    setState(() {
      _base = _incoming;
      _incoming = null;
      _swapping = false;
      _flightBlend = null;
      _fade.reset();
      _select();
    });
  }

  void _settled() {
    if (widget.onSettled == null) return;
    final revision = _revision;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted && revision == _revision && !_swapping) {
        widget.onSettled?.call(_source);
      }
    });
  }

  @override
  void dispose() {
    _fade.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    if (widget.disc && _visible) {
      final origin = context.findAncestorStateOfType<_DiscHeroOriginState>();
      final previous = _base;
      if (origin != null) {
        _flightBlend = _swapping && previous != null
            ? _DiscBlend(previous, _incoming?.cover ?? '', _opacity.value)
            : null;
        origin.blend = _flightBlend;
      }
    }
    return ObservedPlaybackArtwork(
      surface: widget.mini ? 'player_cover:mini' : 'player_cover:full',
      trackKey: widget.track?.key,
      source: _source,
      builder: (context, onFrame, onError) => Stack(
        fit: StackFit.expand,
        children: [
          _layer(_base, false, onFrame, onError),
          if (_swapping) _layer(_incoming, true, onFrame, onError),
        ],
      ),
    );
  }

  Widget _layer(
    Track? track,
    bool incoming,
    ImageFrameBuilder onFrame,
    ImageErrorListener onError,
  ) {
    final source = track?.cover ?? '';
    final revision = _revision;
    final zoom = widget.horizontal ? 1.0 : 1.025;
    final selected = source == _source;
    final playing = selected && widget.playing;
    final motionUrl = widget.motion ? track?.extra['motionArtworkUrl'] : null;
    final picture = Stack(
      fit: StackFit.expand,
      children: [
        if (source.isEmpty && !widget.mini)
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
            child: _PlayerPicture.cover(
              context,
              source,
              coverProvider(source),
              width: widget.mini ? 128 : null,
              observeFrame: selected ? onFrame : null,
              observeError: selected ? onError : null,
              onReady: incoming ? () => _ready(revision) : null,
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
    return FadeTransition(
      key: ValueKey(source),
      opacity: incoming ? _opacity : kAlwaysCompleteAnimation,
      child: widget.disc && track != null
          ? DiscFace(track, artwork: picture)
          : picture,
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

class _MotionArtworkState extends State<_MotionArtwork>
    with WidgetsBindingObserver {
  final _androidPhone =
      defaultTargetPlatform == TargetPlatform.android && isPhoneDevice;
  VideoPlayerController? _video;
  bool _ready = false, _visible = true, _syncing = false;
  bool _requestedPlay = false;

  bool get _shouldPlay =>
      widget.playing &&
      _visible &&
      playerWindowVisible(WidgetsBinding.instance.lifecycleState);

  @override
  void initState() {
    super.initState();
    if (_androidPhone) {
      WidgetsBinding.instance.addObserver(this);
    } else if (widget.playing) {
      unawaited(_prepare());
    }
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (!_androidPhone) return;
    _visible = TickerMode.valuesOf(context).enabled;
    _updatePlayback();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    // The plugin restores its own pre-pause state on resume. Reconcile the
    // current track's intent after all lifecycle observers have run.
    if (state == AppLifecycleState.resumed) {
      scheduleMicrotask(() {
        if (mounted) _updatePlayback();
      });
    } else {
      _updatePlayback();
    }
  }

  Future<void> _prepare() async {
    final video = VideoPlayerController.networkUrl(
      widget.uri,
      // An explicit value on iPhone overrides the music session's global mix
      // setting. Mixing on Android keeps the muted video from taking focus.
      videoPlayerOptions:
          defaultTargetPlatform == TargetPlatform.iOS && isPhoneDevice
          ? null
          : VideoPlayerOptions(mixWithOthers: true),
    );
    _video = video;
    try {
      await video.initialize();
      if (!mounted || _video != video) return;
      await video.setVolume(0);
      if (!mounted || _video != video) return;
      await video.setLooping(true);
      if (!mounted || _video != video) return;
      if (_androidPhone) {
        await _syncPhoneVideo(video);
        return;
      }
      var playing = widget.playing;
      if (playing) await video.play();
      // A desktop transport update can arrive before the video is ready.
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
      if (_androidPhone && _video == video) {
        _video = null;
        unawaited(video.dispose());
      }
    }
  }

  // A pause can arrive while play() is still installing the plugin's
  // position timer. Finish one command before applying the latest intent.
  Future<void> _syncPhoneVideo(VideoPlayerController video) async {
    if (_syncing) return;
    _syncing = true;
    try {
      // A buffering event may report a stopped video before the pending
      // play request finishes. A later pause must still reach the platform.
      var playing = _requestedPlay || video.value.isPlaying;
      while (mounted && _video == video && playing != _shouldPlay) {
        _requestedPlay = playing = _shouldPlay;
        await (playing ? video.play() : video.pause());
      }
      if (!_ready && mounted && _video == video) {
        setState(() => _ready = true);
      }
    } on Exception {
      // Keep the static cover if the platform rejects playback.
      if (_video == video) {
        _video = null;
        _requestedPlay = false;
        if (_ready) setState(() => _ready = false);
      }
    } finally {
      _syncing = false;
      if (_video != video) unawaited(video.dispose());
    }
  }

  @override
  void didUpdateWidget(covariant _MotionArtwork oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.playing == widget.playing) return;
    _updatePlayback();
  }

  void _updatePlayback() {
    final video = _video;
    if (video == null && (_androidPhone ? _shouldPlay : widget.playing)) {
      unawaited(_prepare());
    } else if (video != null && _ready) {
      if (_androidPhone) {
        unawaited(_syncPhoneVideo(video));
      } else {
        unawaited(widget.playing ? video.play() : video.pause());
      }
    }
  }

  @override
  void dispose() {
    if (_androidPhone) WidgetsBinding.instance.removeObserver(this);
    final video = _video;
    _video = null;
    // An in-flight command releases its own controller in finally.
    if (video != null && !_syncing) unawaited(video.dispose());
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final video = _video;
    if (video == null || !_ready || video.value.size.isEmpty) {
      return const SizedBox.shrink();
    }
    return TweenAnimationBuilder<double>(
      tween: Tween(begin: 0, end: 1),
      duration: MediaQuery.disableAnimationsOf(context)
          ? Duration.zero
          : _coverFade,
      curve: Curves.easeOut,
      builder: (_, opacity, child) => Opacity(opacity: opacity, child: child),
      child: Transform.scale(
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
