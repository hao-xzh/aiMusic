part of '../hdr.dart';

bool get _backdropForeground =>
    playerWindowVisible(WidgetsBinding.instance.lifecycleState);

// Keep the two programs shared, but never mutate another player's uniforms.
final _backdropPrograms = (
  ui.FragmentProgram.fromAsset('shaders/player_sleeves.frag'),
  ui.FragmentProgram.fromAsset('shaders/player_colour.frag'),
).wait;

class _AlbumBackdrop extends StatefulWidget {
  const _AlbumBackdrop({
    required this.source,
    required this.active,
    required this.reduce,
  });

  final PipoHdrBackdrop source;
  final bool active, reduce;

  @override
  State<_AlbumBackdrop> createState() => _AlbumBackdropState();
}

class _AlbumBackdropState extends State<_AlbumBackdrop>
    with WidgetsBindingObserver {
  static const _period = Duration(microseconds: 66667);
  static const _fadeSeconds = 1.66;
  final _clock = Stopwatch();
  final _frames = ValueNotifier<ui.Image?>(null);
  Timer? _timer;
  ui.FragmentShader? _sleeves, _colour;
  ui.Image? _current, _previous;
  bool _previousRendered = false;
  ByteData? _uploaded;
  Size? _viewport;
  late ui.ImageFilter _blur;
  late Rect _bounds;
  double _elapsed = 0, _last = 0, _shownProgress = 0, _shownMix = 0;
  double? _fadeStart;
  Color? _fromTone, _shownTone;
  bool _busy = false, _dirty = false, _failed = false;

  bool get _active => widget.active && _backdropForeground;
  bool get _moving => widget.source.playing && !widget.reduce;
  double get _now =>
      _clock.elapsedMicroseconds / Duration.microsecondsPerSecond;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _sync();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    // Hidden apps may not get another frame to propagate a widget rebuild.
    _sync();
  }

  @override
  void didUpdateWidget(_AlbumBackdrop oldWidget) {
    super.didUpdateWidget(oldWidget);
    final a = oldWidget.source, b = widget.source;
    if (oldWidget.active != widget.active ||
        oldWidget.reduce != widget.reduce ||
        a.playing != b.playing ||
        !identical(a.pixels, b.pixels) ||
        a.viewport != b.viewport ||
        a.clearance != b.clearance ||
        a.shadowTone != b.shadowTone) {
      _sync();
    }
  }

  void _sync() {
    if (!_active || _failed) {
      _stop();
      return;
    }
    _clock.start();
    _last = _now;
    _dirty = true;
    _request();
  }

  void _stop() {
    _timer?.cancel();
    _timer = null;
    _clock.stop();
    _fadeStart = null;
  }

  // One render in flight. Timer ticks can be dropped, while a change of
  // artwork or viewport always gets a fresh frame when the GPU is ready.
  void _request() {
    if (_busy || !_active || _failed) return;
    _busy = true;
    _dirty = false;
    unawaited(_render());
  }

  Future<void> _render() async {
    final source = widget.source;
    try {
      if (_sleeves == null) {
        final (sleeves, colour) = await _backdropPrograms;
        if (!mounted || !_active || _dirty) return;
        _sleeves = sleeves.fragmentShader();
        _colour = colour.fragmentShader();
      }
      if (!identical(source.pixels, _uploaded)) {
        final next = await _upload(source);
        if (!mounted ||
            !_active ||
            !identical(source.pixels, widget.source.pixels)) {
          next.dispose();
          return;
        }
        final (ui.Image?, bool) start;
        try {
          start = _transitionStart();
        } catch (_) {
          next.dispose();
          rethrow;
        }
        _previous?.dispose();
        _current?.dispose();
        _previous = start.$1;
        _previousRendered = start.$2;
        _current = next;
        // Only a sleeve change or the end of its fade replaces these inputs.
        // The colour pass still receives a fresh blur on every frame.
        _sleeves!
          ..setFloat(2, _previousRendered ? 1 : 0)
          ..setImageSampler(0, next, filterQuality: FilterQuality.low)
          ..setImageSampler(
            1,
            _previous ?? next,
            filterQuality: FilterQuality.low,
          );
        _fromTone = _shownTone;
        _shownProgress = _shownMix = 0;
        _uploaded = source.pixels;
        _fadeStart = null;
      }
      if (_dirty) return;
      final size = source.viewport;
      if (size != _viewport) {
        // Match PlayerBackdrop.swift. Work is independent of device pixel
        // ratio and never applies a full-screen Gaussian blur.
        final scale = 192 / size.longestSide;
        final sigma = (size.width * .078).clamp(68.0, 116.0) * scale;
        _blur = ui.ImageFilter.blur(
          sigmaX: sigma,
          sigmaY: sigma,
          tileMode: TileMode.clamp,
        );
        _bounds = Rect.fromLTWH(
          0,
          0,
          math.max(1.0, (size.width * scale).roundToDouble()),
          math.max(1.0, (size.height * scale).roundToDouble()),
        );
        _sleeves!
          ..setFloat(0, size.width)
          ..setFloat(1, size.height)
          ..setFloat(12, _bounds.width)
          ..setFloat(13, _bounds.height);
        _colour!
          ..setFloat(4, _bounds.width)
          ..setFloat(5, _bounds.height);
        _viewport = size;
      }
      final now = _now;
      if (_moving) _elapsed += math.min(.15, now - _last);
      _last = now;
      final start = _fadeStart;
      final t = _previous == null || widget.reduce
          ? 1.0
          : start == null
          ? _shownProgress
          : ((now - start) / _fadeSeconds).clamp(0.0, 1.0);
      final mix = t * t * (3 - 2 * t);
      final sleeve = _sleeves!..setFloat(3, mix);
      // Uniform rotations are identical across the entire render target.
      // Keep the same rates as the Metal renderer. The final sleeve uses
      // the opposite angle of the first orbit, so it can reuse that pair.
      _direction(sleeve, 4, .09 * _elapsed);
      _direction(sleeve, 6, -.135 * _elapsed);
      _direction(sleeve, 8, .12 * _elapsed);
      _direction(sleeve, 10, -.18 * _elapsed);
      _direction(sleeve, 14, .24 * _elapsed);
      // Keep the intermediate on the raster thread. Await only the final
      // colour pass, so a slow device cannot queue up a series of frames.
      final w = _bounds.width.toInt(), h = _bounds.height.toInt();
      final blurred = _texture(_pass(sleeve, filter: _blur), w, h);
      try {
        final tone = t == 1 || _fromTone == null
            ? source.shadowTone
            : Color.lerp(_fromTone, source.shadowTone, mix)!;
        final grade = _colour!
          ..setFloat(0, tone.r)
          ..setFloat(1, tone.g)
          ..setFloat(2, tone.b)
          ..setFloat(3, source.clearance.dx)
          ..setImageSampler(0, blurred);
        final picture = _pass(grade);
        final ui.Image frame;
        try {
          frame = await picture.toImage(w, h);
        } finally {
          picture.dispose();
        }
        if (!mounted || !_active || _dirty) {
          frame.dispose();
          return;
        }
        _shownTone = tone;
        _shownProgress = t;
        _shownMix = mix;
        final last = _frames.value;
        _frames.value = frame;
        // Only the first frame changes the tree. Later arrivals invalidate
        // paint directly, without rebuilding or laying out the viewport.
        if (last == null) setState(() {});
        last?.dispose();
        if (t < 1 && start == null) {
          // Upload and GPU work do not consume the fade. After a hidden
          // interval resume at the last published weight, even while paused.
          final sleeveImage = _current;
          WidgetsBinding.instance.addPostFrameCallback((_) {
            if (mounted &&
                _active &&
                identical(_current, sleeveImage) &&
                _previous != null) {
              _fadeStart ??= _now - _shownProgress * _fadeSeconds;
            }
          });
        }
        if (t == 1 && _previous != null) {
          sleeve.setImageSampler(
            1,
            _current!,
            filterQuality: FilterQuality.low,
          );
          _previous!.dispose();
          _previous = null;
          _fromTone = null;
          _fadeStart = null;
        }
      } finally {
        blurred.dispose();
      }
      if (_moving || _previous != null) {
        _timer ??= Timer.periodic(_period, (_) => _request());
      } else {
        _stop();
      }
    } catch (error) {
      if (!mounted || _dirty || !_active) return;
      // A backend without runtime effects can still display the album wash.
      _stop();
      // The switcher's outgoing painter can still need the last low-res
      // frame. Retire the GPU passes now, and the frozen frame with the view.
      _releasePasses();
      setState(() => _failed = true);
      debugPrint('Player backdrop unavailable: $error');
    } finally {
      _busy = false;
      if (mounted && _dirty) _request();
    }
  }

  static void _direction(ui.FragmentShader shader, int offset, double angle) {
    shader
      ..setFloat(offset, math.cos(angle))
      ..setFloat(offset + 1, math.sin(angle));
  }

  ui.Picture _pass(ui.FragmentShader shader, {ui.ImageFilter? filter}) {
    final recorder = ui.PictureRecorder();
    Canvas(recorder, _bounds).drawRect(
      _bounds,
      Paint()
        ..shader = shader
        ..imageFilter = filter,
    );
    return recorder.endRecording();
  }

  static ui.Image _texture(ui.Picture picture, int width, int height) {
    try {
      return picture.toImageSync(width, height);
    } finally {
      picture.dispose();
    }
  }

  // On an interrupted crossfade, start at the last visible blend, never the
  // intermediate target. Only this case needs an extra thumbnail-sized draw.
  (ui.Image?, bool) _transitionStart() {
    final a = _previous, b = _current;
    if (_frames.value == null || widget.reduce || b == null) {
      return (null, false);
    }
    if (a == null || _shownMix == 1) return (b.clone(), false);
    if (_shownMix == 0) return (a.clone(), _previousRendered);
    final w = math.max(a.width, b.width), h = math.max(a.height, b.height);
    final bounds = Rect.fromLTWH(0, 0, w.toDouble(), h.toDouble());
    final recorder = ui.PictureRecorder();
    final canvas = Canvas(recorder, bounds);
    void add(ui.Image image, double weight) => canvas.drawImageRect(
      image,
      Rect.fromLTWH(0, 0, image.width.toDouble(), image.height.toDouble()),
      bounds,
      Paint()
        ..color = Colors.white.withValues(alpha: weight)
        ..filterQuality = FilterQuality.low
        ..blendMode = BlendMode.plus,
    );
    add(a, 1 - _shownMix);
    add(b, _shownMix);
    return (_texture(recorder.endRecording(), w, h), true);
  }

  // The shared sample is straight RGBA. Flutter's raw texture input expects
  // premultiplication. This conversion runs once per sleeve, at most 48x48.
  static Future<ui.Image> _upload(PipoHdrBackdrop source) async {
    final rgba = Uint8List.fromList(Uint8List.sublistView(source.pixels));
    for (var i = 0; i < rgba.length; i += 4) {
      final alpha = rgba[i + 3];
      if (alpha == 255) continue;
      for (var j = i; j < i + 3; j++) {
        rgba[j] = (rgba[j] * alpha + 127) ~/ 255;
      }
    }
    final buffer = await ui.ImmutableBuffer.fromUint8List(rgba);
    ui.ImageDescriptor? descriptor;
    ui.Codec? codec;
    try {
      descriptor = ui.ImageDescriptor.raw(
        buffer,
        width: source.width,
        height: source.height,
        pixelFormat: ui.PixelFormat.rgba8888,
      );
      codec = await descriptor.instantiateCodec();
      return (await codec.getNextFrame()).image;
    } finally {
      codec?.dispose();
      descriptor?.dispose();
      buffer.dispose();
    }
  }

  void _releasePasses() {
    _sleeves?.dispose();
    _colour?.dispose();
    _current?.dispose();
    _previous?.dispose();
    _sleeves = _colour = null;
    _current = _previous = null;
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _stop();
    _releasePasses();
    _frames.value?.dispose();
    _frames.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => RepaintBoundary(
    child: AnimatedSwitcher(
      duration: widget.reduce
          ? Duration.zero
          : const Duration(milliseconds: 320),
      layoutBuilder: (current, outgoing) =>
          Stack(fit: StackFit.expand, children: [...outgoing, ?current]),
      child: _failed || _frames.value == null
          ? widget.source.fallback
          : CustomPaint(painter: _BackdropFramePainter(_frames)),
    ),
  );
}

class _BackdropFramePainter extends CustomPainter {
  _BackdropFramePainter(this.frames) : super(repaint: frames);

  final ValueListenable<ui.Image?> frames;

  @override
  void paint(Canvas canvas, Size size) {
    final frame = frames.value;
    if (frame == null || size.isEmpty) return;
    paintImage(
      canvas: canvas,
      rect: Offset.zero & size,
      image: frame,
      fit: BoxFit.fill,
      filterQuality: FilterQuality.low,
    );
  }

  @override
  bool shouldRepaint(_BackdropFramePainter oldDelegate) =>
      frames != oldDelegate.frames;
}
