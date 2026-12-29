import 'dart:async';
import 'dart:math' as math;
import 'dart:ui' as ui;

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';
import 'package:flutter/services.dart';

const _hdrChannel = MethodChannel('pipo/hdr');

bool get _appleHdr =>
    !kIsWeb &&
    (defaultTargetPlatform == TargetPlatform.iOS ||
        defaultTargetPlatform == TargetPlatform.macOS);

List<double> _rect(Rect value) => [
  value.left,
  value.top,
  value.width,
  value.height,
];

typedef HdrDiscPose = ({
  Animation<double> turns,
  double seconds,
  double visible,
  Matrix4 Function(double) projection,
});

/// Keeps Flutter's cover and transitions underneath a highlight-only EDR layer.
class PipoHdrCover extends StatefulWidget {
  const PipoHdrCover({
    super.key,
    required this.image,
    required this.child,
    required this.horizontal,
    required this.zoom,
    required this.active,
    this.originalBytes,
    this.disc,
    this.bottomFade = 0,
    this.exclude = const [],
    this.fadeDuration = const Duration(milliseconds: 1100),
  });

  final HdrDiscPose? disc;
  final ImageProvider image;
  final Widget child;
  final bool horizontal;
  final double zoom, bottomFade;
  final bool active;

  /// Original encoded image, when the caller already owns these bytes.
  final Uint8List? originalBytes;

  /// Rectangles occupied by Flutter controls, in this cover's local coordinates.
  final List<Rect> exclude;
  final Duration fadeDuration;

  @override
  State<PipoHdrCover> createState() => _PipoHdrCoverState();
}

class _PipoHdrCoverState extends State<PipoHdrCover> {
  _HdrLease? _lease;
  Timer? _transition;
  ImageStream? _stream;
  ImageStreamListener? _listener;
  int _generation = 0;

  @override
  void didUpdateWidget(PipoHdrCover oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.image != widget.image ||
        oldWidget.originalBytes != widget.originalBytes) {
      _generation++;
      _detachImage();
      final lease = _lease;
      if (lease != null) unawaited(lease.call('clearCover'));
      _transition?.cancel();
      if (widget.active && widget.fadeDuration > Duration.zero) {
        _transition = Timer(widget.fadeDuration, () {
          if (mounted) setState(() => _transition = null);
        });
      } else {
        _transition = null;
      }
    }
  }

  @override
  void dispose() {
    _transition?.cancel();
    _detachImage();
    super.dispose();
  }

  void _detachImage() {
    final listener = _listener;
    if (listener != null) _stream?.removeListener(listener);
    _stream = null;
    _listener = null;
  }

  void _bind(_HdrLease? lease) {
    if (identical(_lease, lease)) return;
    _lease = lease;
    final generation = ++_generation;
    _detachImage();
    if (lease == null || !mounted) return;
    unawaited(_readCover(lease, generation));
  }

  Future<void> _readCover(_HdrLease lease, int generation) async {
    final image = widget.image;
    final configuration = createLocalImageConfiguration(context);
    Uint8List? encoded = widget.originalBytes;
    try {
      if (encoded == null && image is FileImage) {
        encoded = await image.file.readAsBytes();
      } else if (encoded == null && image is AssetBundleImageProvider) {
        final key = await image.obtainKey(configuration);
        final data = await key.bundle.load(key.name);
        encoded = data.buffer.asUint8List(
          data.offsetInBytes,
          data.lengthInBytes,
        );
      }
    } on Exception {
      // A failed encoded read can still use the already-resolved Flutter image.
    }
    if (!mounted || generation != _generation) return;
    if (encoded != null) {
      await lease.call('cover', {'bytes': encoded, 'original': true});
      return;
    }
    _listener = ImageStreamListener((info, synchronous) {
      _detachImage();
      unawaited(_encode(info, lease, generation));
    }, onError: (_, _) => _detachImage());
    _stream = image.resolve(configuration);
    _stream?.addListener(_listener!);
  }

  Future<void> _encode(ImageInfo info, _HdrLease lease, int generation) async {
    ui.Image? downsized;
    try {
      final original = info.image;
      final edge = math.max(original.width, original.height);
      if (edge > 2048) {
        final scale = 2048 / edge;
        final width = math.max(1, (original.width * scale).round());
        final height = math.max(1, (original.height * scale).round());
        final recording = ui.PictureRecorder();
        Canvas(recording).drawImageRect(
          original,
          Rect.fromLTWH(
            0,
            0,
            original.width.toDouble(),
            original.height.toDouble(),
          ),
          Rect.fromLTWH(0, 0, width.toDouble(), height.toDouble()),
          Paint()..filterQuality = FilterQuality.medium,
        );
        final picture = recording.endRecording();
        try {
          downsized = await picture.toImage(width, height);
        } finally {
          picture.dispose();
        }
      }
      final content = await (downsized ?? original).toByteData(
        format: ui.ImageByteFormat.png,
      );
      if (content != null && mounted && generation == _generation) {
        await lease.call('cover', {
          'bytes': content.buffer.asUint8List(
            content.offsetInBytes,
            content.lengthInBytes,
          ),
        });
      }
    } on Exception {
      // Flutter continues to render its original cover if EDR cannot decode it.
    } finally {
      downsized?.dispose();
      info.dispose();
    }
  }

  @override
  Widget build(BuildContext context) => _HdrAnchor(
    mode: 'cover',
    disc: widget.disc,
    active: widget.active && _transition == null,
    onLease: _bind,
    horizontal: widget.horizontal,
    zoom: widget.zoom,
    bottomFade: widget.bottomFade,
    exclude: widget.exclude,
    child: widget.child,
  );
}

/// The Flutter painter remains the text/layout source. The native layer only
/// receives masks for the already-shaped glyphs and the current sweep geometry.
class PipoHdrLyrics extends StatelessWidget {
  const PipoHdrLyrics({
    super.key,
    required this.controller,
    required this.child,
    required this.active,
    this.fadeTop = 0,
    this.fadeBottom = 0,
    this.exclude = const [],
  });

  final PipoHdrLyricsController controller;
  final Widget child;
  final bool active;
  final double fadeTop, fadeBottom;
  final List<Rect> exclude;

  @override
  Widget build(BuildContext context) => _HdrAnchor(
    mode: 'lyrics',
    active: active,
    onLease: controller._bind,
    fadeTop: fadeTop,
    fadeBottom: fadeBottom,
    exclude: exclude,
    child: child,
  );
}

class PipoHdrLyricGlyph {
  const PipoHdrLyricGlyph({
    required this.id,
    required this.mask,
    required this.bounds,
    required this.completed,
    required this.sweeps,
    this.opacity = 1,
  });

  /// Stable across sweep updates, and changes when the laid-out glyphs change.
  final Object id;

  /// Returns an owned image with a transparent background and glyph alpha.
  /// The controller disposes it after the first successful upload.
  final Future<ui.Image> Function() mask;

  final Rect bounds;
  final double opacity;
  final List<Rect> completed;
  final List<PipoHdrLyricSweep> sweeps;
}

class PipoHdrLyricSweep {
  const PipoHdrLyricSweep({
    required this.rect,
    required this.edge,
    required this.feather,
    required this.rtl,
    this.emphasis = 0,
    this.tint = Colors.white,
  });

  final Rect rect;
  final double edge, feather, emphasis;
  final Color tint;
  final bool rtl;

  @override
  bool operator ==(Object other) =>
      other is PipoHdrLyricSweep &&
      rect == other.rect &&
      edge == other.edge &&
      feather == other.feather &&
      rtl == other.rtl &&
      tint == other.tint &&
      emphasis == other.emphasis;

  @override
  int get hashCode => Object.hash(rect, edge, feather, rtl, emphasis, tint);

  Map<String, Object> _json() => {
    'rect': _rect(rect),
    'edge': edge,
    'feather': feather,
    'rtl': rtl,
    'emphasis': emphasis,
    if (tint != Colors.white) 'tint': [tint.r, tint.g, tint.b],
  };
}

class PipoHdrLyricsController extends ChangeNotifier {
  static const _maxMasks = 48;
  final _keys = <Object, int>{};
  final _failed = <Object>{};
  var _nextKey = 0;
  _HdrLease? _lease;
  List<PipoHdrLyricGlyph> _last = const [];
  List<PipoHdrLyricGlyph>? _pending;
  bool _scheduled = false;
  bool _sending = false;
  bool _disposed = false;

  bool get enabled => _lease != null && !_disposed;

  void _bind(_HdrLease? lease) {
    if (_disposed || identical(lease, _lease)) return;
    final previous = _lease;
    _lease = lease;
    if (previous != null && lease == null) {
      unawaited(previous.call('lyrics', {'reset': true, 'glyphs': const []}));
    }
    _last = const [];
    _pending = null;
    _keys.clear();
    _failed.clear();
    if (SchedulerBinding.instance.schedulerPhase ==
        SchedulerPhase.persistentCallbacks) {
      SchedulerBinding.instance.addPostFrameCallback((_) {
        if (!_disposed) notifyListeners();
      });
    } else {
      notifyListeners();
    }
  }

  /// Can be called from paint. Only one channel update is sent at a time.
  void submit(List<PipoHdrLyricGlyph> glyphs) {
    if (!enabled) return;
    _pending = glyphs;
    if (_scheduled || _sending) return;
    _scheduled = true;
    SchedulerBinding.instance.addPostFrameCallback((_) {
      _scheduled = false;
      unawaited(_drain());
    });
  }

  bool _same(List<PipoHdrLyricGlyph> first, List<PipoHdrLyricGlyph> second) {
    if (first.length != second.length) return false;
    for (var i = 0; i < first.length; i++) {
      final a = first[i];
      final b = second[i];
      if (a.id != b.id ||
          a.bounds != b.bounds ||
          a.opacity != b.opacity ||
          !listEquals(a.completed, b.completed) ||
          !listEquals(a.sweeps, b.sweeps)) {
        return false;
      }
    }
    return true;
  }

  Future<void> _drain() async {
    if (_sending) return;
    final lease = _lease;
    if (lease == null) return;
    _sending = true;
    try {
      while (identical(_lease, lease) && _pending != null) {
        final frame = _pending!;
        _pending = null;
        if (_same(_last, frame)) continue;
        // A whole row of independently animated letters shares one atlas.
        // Limit distinct textures, not the number of draws from that texture.
        final ids = <Object>{};
        final active = frame
            .where((glyph) {
              if (ids.length >= _maxMasks) return ids.contains(glyph.id);
              ids.add(glyph.id);
              return true;
            })
            .toList(growable: false);
        final newKeys = ids.where((id) => !_keys.containsKey(id)).length;
        final reset = _keys.length + newKeys > _maxMasks;
        if (reset) {
          _keys.clear();
          _failed.clear();
        }
        final uploads = <Map<String, Object>>[];
        final rows = <Map<String, Object>>[];
        for (final glyph in active) {
          if (glyph.bounds.isEmpty || _failed.contains(glyph.id)) continue;
          var key = _keys[glyph.id];
          if (key == null) {
            ui.Image? image;
            try {
              image = await glyph.mask();
              final bytes = await image.toByteData(
                format: ui.ImageByteFormat.png,
              );
              if (!identical(_lease, lease)) return;
              if (bytes == null) {
                _failed.add(glyph.id);
                continue;
              }
              key = _nextKey++;
              _keys[glyph.id] = key;
              uploads.add({
                'key': key,
                'bytes': bytes.buffer.asUint8List(
                  bytes.offsetInBytes,
                  bytes.lengthInBytes,
                ),
              });
            } on Exception {
              if (identical(_lease, lease)) _failed.add(glyph.id);
              continue;
            } finally {
              image?.dispose();
            }
          }
          rows.add({
            'key': key,
            'bounds': _rect(glyph.bounds),
            if (glyph.opacity != 1) 'opacity': glyph.opacity,
            'completed': glyph.completed.map(_rect).toList(growable: false),
            'sweeps': glyph.sweeps
                .map((sweep) => sweep._json())
                .toList(growable: false),
          });
        }
        if (!identical(_lease, lease)) return;
        final sent = await lease.call('lyrics', {
          'glyphs': rows,
          if (reset) 'reset': true,
          if (uploads.isNotEmpty) 'masks': uploads,
        });
        if (!identical(_lease, lease)) return;
        if (sent == true) {
          _last = frame;
        } else {
          _keys.clear();
        }
      }
    } finally {
      _sending = false;
      if (enabled && _pending != null) unawaited(_drain());
    }
  }

  @override
  void dispose() {
    _disposed = true;
    _lease = null;
    _pending = null;
    _last = const [];
    _keys.clear();
    _failed.clear();
    super.dispose();
  }
}

/// The player sends one sleeve sample per change. The compositor presents the
/// SDR texture within Flutter and only extends the unused edges on EDR screens.
class PipoHdrBackdrop extends StatefulWidget {
  const PipoHdrBackdrop({
    super.key,
    required this.pixels,
    required this.width,
    required this.height,
    required this.viewport,
    required this.clearance,
    required this.shadowTone,
    required this.active,
    required this.playing,
    required this.fallback,
  });

  final ByteData pixels;
  final int width, height;
  final Size viewport;
  final Offset clearance;
  final Color shadowTone;
  final bool active, playing;
  final Widget fallback;

  @override
  State<PipoHdrBackdrop> createState() => _PipoHdrBackdropState();
}

class _PipoHdrBackdropState extends State<PipoHdrBackdrop>
    with WidgetsBindingObserver {
  final _lease = _HdrLease();
  int? _texture;
  Object? _settings;
  ByteData? _uploaded;
  bool _inView = false, _reduce = false;
  int _revision = 0;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _reduce = MediaQuery.disableAnimationsOf(context);
    _inView =
        TickerMode.valuesOf(context).enabled &&
        (ModalRoute.isCurrentOf(context) ?? true);
    unawaited(_sync());
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    unawaited(_sync());
  }

  @override
  void didUpdateWidget(PipoHdrBackdrop oldWidget) {
    super.didUpdateWidget(oldWidget);
    unawaited(_sync());
  }

  Future<void> _sync() async {
    final life = WidgetsBinding.instance.lifecycleState;
    final active =
        widget.active &&
        _inView &&
        life != AppLifecycleState.hidden &&
        life != AppLifecycleState.paused;
    final pixels = widget.pixels;
    final size = widget.viewport;
    final safe = widget.clearance;
    final tone = widget.shadowTone;
    final next = (pixels, size, safe, tone, active, widget.playing, _reduce);
    if (next == _settings) return;
    _settings = next;
    final revision = ++_revision;
    final send = !identical(pixels, _uploaded);
    _uploaded = pixels;
    final id = await _lease.call('backdrop', {
      'size': [size.width, size.height],
      'safe': [safe.dx, safe.dy],
      'tint': [tone.r, tone.g, tone.b],
      'active': active,
      'moving': widget.playing,
      'reduce': _reduce,
      if (send) ...{
        'width': widget.width,
        'height': widget.height,
        'pixels': pixels.buffer.asUint8List(
          pixels.offsetInBytes,
          pixels.lengthInBytes,
        ),
      },
    });
    if (!mounted || revision != _revision) return;
    if (id is! int) _uploaded = null;
    final texture = id is int ? id : null;
    if (_texture != texture) setState(() => _texture = texture);
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _lease.end();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => AnimatedSwitcher(
    duration: _reduce ? Duration.zero : const Duration(milliseconds: 320),
    layoutBuilder: (current, outgoing) =>
        Stack(fit: StackFit.expand, children: [...outgoing, ?current]),
    child: _texture == null
        ? widget.fallback
        : Texture(textureId: _texture!, filterQuality: FilterQuality.low),
  );
}

class _HdrLease {
  _HdrLease() : id = _nextId++;
  static int _nextId = 0;
  final int id;
  bool live = true;

  Future<Object?> call(
    String method, [
    Map<String, Object> args = const {},
  ]) async {
    if (!live) return null;
    try {
      return await _hdrChannel.invokeMethod<Object?>(method, {
        'id': id,
        ...args,
      });
    } on PlatformException {
      return null;
    } on MissingPluginException {
      return null;
    }
  }

  void end() {
    unawaited(call('remove'));
    live = false;
  }
}

class _HdrAnchor extends StatefulWidget {
  const _HdrAnchor({
    required this.mode,
    this.disc,
    required this.active,
    required this.onLease,
    required this.child,
    this.horizontal = false,
    this.zoom = 1,
    this.bottomFade = 0,
    this.fadeTop = 0,
    this.fadeBottom = 0,
    this.exclude = const [],
  });

  final String mode;
  final HdrDiscPose? disc;
  final bool active;
  final ValueChanged<_HdrLease?> onLease;
  final Widget child;
  final bool horizontal;
  final double zoom, bottomFade;
  final double fadeTop, fadeBottom;
  final List<Rect> exclude;

  @override
  State<_HdrAnchor> createState() => _HdrAnchorState();
}

class _HdrAnchorState extends State<_HdrAnchor> with WidgetsBindingObserver {
  final _surface = GlobalKey();
  _HdrLease? _lease;
  Timer? _poll;
  bool _foreground = true;
  bool _visible = true;
  bool _enabled = false;
  bool _placing = false;

  bool get _active => widget.active && _foreground && _visible && _appleHdr;

  @override
  void initState() {
    super.initState();
    final state = WidgetsBinding.instance.lifecycleState;
    _foreground = state == null || state == AppLifecycleState.resumed;
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final visible =
        TickerMode.valuesOf(context).enabled &&
        (ModalRoute.isCurrentOf(context) ?? true);
    if (_lease == null || _visible != visible) {
      _visible = visible;
      _sync();
    }
  }

  @override
  void didUpdateWidget(_HdrAnchor oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.onLease != widget.onLease && _enabled) {
      oldWidget.onLease(null);
      widget.onLease(_lease);
    }
    if (oldWidget.active != widget.active) {
      _sync();
    } else if (_active &&
        (oldWidget.disc != widget.disc ||
            oldWidget.horizontal != widget.horizontal ||
            oldWidget.zoom != widget.zoom ||
            oldWidget.bottomFade != widget.bottomFade ||
            oldWidget.fadeTop != widget.fadeTop ||
            oldWidget.fadeBottom != widget.fadeBottom ||
            !listEquals(oldWidget.exclude, widget.exclude))) {
      WidgetsBinding.instance.addPostFrameCallback((_) => _place());
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    final foreground = state == AppLifecycleState.resumed;
    if (foreground != _foreground && mounted) {
      setState(() => _foreground = foreground);
      _sync();
    }
  }

  void _sync() {
    if (!_active) {
      _stop();
      return;
    }
    _lease ??= _HdrLease();
    _poll ??= Timer.periodic(
      const Duration(milliseconds: 450),
      (_) => _place(),
    );
    WidgetsBinding.instance.addPostFrameCallback((_) => _place());
  }

  void _notify(bool enabled) {
    if (_enabled == enabled) return;
    _enabled = enabled;
    widget.onLease(enabled ? _lease : null);
  }

  void _stop() {
    _poll?.cancel();
    _poll = null;
    _lease?.end();
    _lease = null;
    _notify(false);
  }

  Future<void> _place() async {
    final lease = _lease;
    if (!mounted || !_active || lease == null || _placing) return;
    final render = _surface.currentContext?.findRenderObject();
    if (render is! RenderBox || !render.attached || !render.hasSize) return;
    final origin = render.localToGlobal(Offset.zero);
    final frame = origin & render.size;
    if (!origin.isFinite || frame.isEmpty) return;
    final projection = widget.disc?.projection(frame.width);
    _placing = true;
    try {
      final result = await lease.call('place', {
        'frame': _rect(frame),
        'mode': widget.mode,
        if (widget.disc case final pose? when projection != null)
          'disc': {
            'turn': pose.turns.value,
            'seconds': pose.seconds,
            'visible': pose.visible,
            // Local z is zero. Only the two in-plane axes, translation and
            // perspective divide are needed by the native highlight plane.
            'xx': projection.entry(0, 0),
            'xy': projection.entry(1, 0),
            'xw': projection.entry(3, 0),
            'yx': projection.entry(0, 1),
            'yy': projection.entry(1, 1),
            'yw': projection.entry(3, 1),
            'dx': projection.entry(0, 3),
            'dy': projection.entry(1, 3),
          },
        'horizontal': widget.horizontal,
        'zoom': widget.zoom,
        'bottomFade': widget.bottomFade,
        'fadeTop': widget.fadeTop,
        'fadeBottom': widget.fadeBottom,
        if (widget.exclude.isNotEmpty)
          'exclude': widget.exclude.map(_rect).toList(growable: false),
      });
      if (!mounted || !identical(lease, _lease)) return;
      if (result == null) {
        _stop();
        return;
      }
      _notify(result is Map && result['enabled'] == true);
    } finally {
      _placing = false;
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _stop();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) =>
      SizedBox(key: _surface, child: widget.child);
}
