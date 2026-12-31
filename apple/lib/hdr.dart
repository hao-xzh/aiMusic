import 'dart:async';
import 'dart:math' as math;
import 'dart:ui' as ui;

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';
import 'package:flutter/services.dart';

import 'core.dart'
    show
        PhoneRouteFocus,
        PhoneViewport,
        phoneLayout,
        phoneViewportOf,
        playerWindowVisible;

part 'player/backdrop.dart';

const _hdrChannel = MethodChannel('pipo/hdr');

bool get _appleHdr =>
    !kIsWeb &&
    (defaultTargetPlatform == TargetPlatform.iOS ||
        defaultTargetPlatform == TargetPlatform.macOS);

bool get _androidHdr =>
    !kIsWeb && defaultTargetPlatform == TargetPlatform.android;

// The tablet renderer can highlight an untimed line on an EDR surface.
bool get supportsStaticLyricHdr => _appleHdr;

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
    this.disc,
    this.exclude = const [],
    this.fadeDuration = const Duration(milliseconds: 1100),
  });

  final HdrDiscPose? disc;
  final ImageProvider image;
  final Widget child;
  final bool horizontal;
  final double zoom;
  final bool active;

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
    if (_appleHdr && oldWidget.image != widget.image) {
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
    Uint8List? encoded;
    try {
      if (image is FileImage) {
        encoded = await image.file.readAsBytes();
      } else if (image is AssetBundleImageProvider) {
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
  Widget build(BuildContext context) {
    if (!_appleHdr) return widget.child;
    return _HdrAnchor(
      mode: 'cover',
      disc: widget.disc,
      active: widget.active && _transition == null,
      onLease: _bind,
      horizontal: widget.horizontal,
      zoom: widget.zoom,
      exclude: widget.exclude,
      child: widget.child,
    );
  }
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
    this.discRings = const [],
  });

  final PipoHdrLyricsController controller;
  final Widget child;
  final bool active;
  final double fadeTop, fadeBottom;
  final List<Rect> exclude;
  // Unit-circle transforms for the physical disc and its clear center.
  final List<List<double>> discRings;

  @override
  Widget build(BuildContext context) => _HdrAnchor(
    mode: 'lyrics',
    active: active,
    onLease: controller._bind,
    fadeTop: fadeTop,
    fadeBottom: fadeBottom,
    exclude: exclude,
    discRings: discRings,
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

// Android's StandardMessageCodec sends this as one DoubleArray. Keep the
// original doubles until LyricHdrSurface converts them to Canvas coordinates.
class _AndroidLyricFrame {
  _AndroidLyricFrame(List<PipoHdrLyricGlyph> frame)
    : _values = Float64List(_size(frame));

  final Float64List _values;
  int _offset = 0;

  // Header: key, bounds (xywh), opacity, completed count, sweep count.
  // Then completed rects, then sweeps (xywh, edge, feather, rtl, emphasis, rgb).
  static int _size(List<PipoHdrLyricGlyph> frame) {
    var size = 0;
    for (final glyph in frame) {
      size += 8 + 4 * glyph.completed.length + 11 * glyph.sweeps.length;
    }
    return size;
  }

  void _box(Rect rect) {
    _values[_offset++] = rect.left;
    _values[_offset++] = rect.top;
    _values[_offset++] = rect.width;
    _values[_offset++] = rect.height;
  }

  void add(int key, PipoHdrLyricGlyph glyph) {
    // Match Number.toInt() on the Android mask upload.
    _values[_offset++] = key.toSigned(32).toDouble();
    _box(glyph.bounds);
    _values[_offset++] = glyph.opacity;
    _values[_offset++] = glyph.completed.length.toDouble();
    _values[_offset++] = glyph.sweeps.length.toDouble();
    for (final rect in glyph.completed) {
      _box(rect);
    }
    for (final sweep in glyph.sweeps) {
      _box(sweep.rect);
      _values[_offset++] = sweep.edge;
      _values[_offset++] = sweep.feather;
      _values[_offset++] = sweep.rtl ? 1 : 0;
      _values[_offset++] = sweep.emphasis;
      _values[_offset++] = sweep.tint.r;
      _values[_offset++] = sweep.tint.g;
      _values[_offset++] = sweep.tint.b;
    }
  }

  // A failed or unavailable atlas can leave unused capacity at the end.
  Float64List get data => _offset == _values.length
      ? _values
      : Float64List.sublistView(_values, 0, _offset);
}

class PipoHdrLyricsController extends ChangeNotifier {
  static const _maxMasks = 48;
  final _keys = <Object, int>{};
  final _failed = <Object>{};
  var _nextKey = 0;
  int _binding = 0;
  _HdrLease? _lease;
  List<PipoHdrLyricGlyph>? _last = const [];
  List<PipoHdrLyricGlyph>? _pending;
  bool _scheduled = false;
  bool _sending = false;
  bool _disposed = false;

  bool get enabled => _lease != null && !_disposed;

  void _bind(_HdrLease? lease) {
    if (_disposed || identical(lease, _lease)) return;
    // Headroom can disappear and return on the same native lease. Each
    // binding owns its own pending frame, mask cache and send cycle.
    final binding = ++_binding;
    final previous = _lease;
    _lease = lease;
    _scheduled = false;
    _sending = false;
    if (previous != null && lease == null) {
      unawaited(
        previous.call('lyrics', {
          'reset': true,
          'glyphs': _androidHdr ? Float64List(0) : const [],
        }),
      );
    }
    _last = const [];
    _pending = null;
    _keys.clear();
    _failed.clear();
    if (SchedulerBinding.instance.schedulerPhase ==
        SchedulerPhase.persistentCallbacks) {
      SchedulerBinding.instance.addPostFrameCallback((_) {
        if (binding == _binding) notifyListeners();
      });
    } else {
      notifyListeners();
    }
  }

  /// Can be called from paint. Send one update at a time per binding.
  void submit(List<PipoHdrLyricGlyph> glyphs) {
    if (!enabled) return;
    _pending = glyphs;
    if (_scheduled || _sending) return;
    _scheduled = true;
    final binding = _binding;
    SchedulerBinding.instance.addPostFrameCallback((_) {
      if (binding != _binding) return;
      _scheduled = false;
      unawaited(_drain(binding));
    });
  }

  bool _same(List<PipoHdrLyricGlyph>? first, List<PipoHdrLyricGlyph> second) {
    if (first == null || first.length != second.length) return false;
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

  // A whole row of independently animated letters shares one atlas.
  // Limit distinct textures, not the number of draws from that texture.
  Map<Object, PipoHdrLyricGlyph> _atlases(List<PipoHdrLyricGlyph> frame) {
    final atlases = <Object, PipoHdrLyricGlyph>{};
    for (final glyph in frame) {
      if (glyph.bounds.isEmpty || (_androidHdr && _failed.contains(glyph.id))) {
        continue;
      }
      atlases[glyph.id] = glyph;
      if (atlases.length == _maxMasks) break;
    }
    return atlases;
  }

  // A moving line still needs its original mask. Abandon the batch only if
  // the latest Android frame has no visible atlas in common with it.
  bool _superseded(Map<Object, PipoHdrLyricGlyph>? batch) {
    final latest = _pending;
    return latest != null &&
        _androidHdr &&
        batch != null &&
        !latest.any(
          (glyph) => !glyph.bounds.isEmpty && batch.containsKey(glyph.id),
        );
  }

  Future<void> _drain(int binding) async {
    if (binding != _binding || _sending) return;
    final lease = _lease;
    if (lease == null) return;
    bool current() => binding == _binding && identical(_lease, lease);
    _sending = true;
    try {
      while (current() && _pending != null) {
        var frame = _pending!;
        _pending = null;
        if (_same(_last, frame)) continue;
        // A fully resident Android frame already fits the atlas limit. Pack
        // its draws in paint order, including repeated uses of the same mask.
        final cachedAndroid =
            _androidHdr &&
            (_keys.isNotEmpty || _failed.isNotEmpty) &&
            _keys.length <= _maxMasks &&
            frame.every(
              (glyph) =>
                  glyph.bounds.isEmpty ||
                  _keys.containsKey(glyph.id) ||
                  _failed.contains(glyph.id),
            );
        var atlases = cachedAndroid ? null : _atlases(frame);
        final newKeys =
            atlases?.keys.where((id) => !_keys.containsKey(id)).length ?? 0;
        var reset = _keys.length + newKeys > _maxMasks;
        if (_androidHdr) {
          if (!cachedAndroid &&
              _failed.isNotEmpty &&
              (reset || _failed.length > _maxMasks)) {
            _failed.retainAll(frame.map((glyph) => glyph.id));
          }
        } else if (reset) {
          _failed.clear();
        }
        // Prepare a bounded batch. Motion during encoding changes the pose,
        // not the mask, so don't restart the batch on every display refresh.
        final prepared = newKeys == 0
            ? const <Object, Uint8List>{}
            : <Object, Uint8List>{};
        for (final glyph in atlases?.values ?? const <PipoHdrLyricGlyph>[]) {
          if ((!reset && _keys.containsKey(glyph.id)) ||
              _failed.contains(glyph.id)) {
            continue;
          }
          if (_superseded(atlases)) break;
          ui.Image? image;
          try {
            image = await glyph.mask();
            if (!current()) return;
            if (_superseded(atlases)) break;
            final bytes = await image.toByteData(
              format: ui.ImageByteFormat.png,
            );
            if (!current()) return;
            if (bytes == null) {
              _failed.add(glyph.id);
              continue;
            }
            prepared[glyph.id] = bytes.buffer.asUint8List(
              bytes.offsetInBytes,
              bytes.lengthInBytes,
            );
          } on Exception {
            if (!current()) return;
            _failed.add(glyph.id);
          } finally {
            image?.dispose();
          }
        }
        // No awaits between taking the latest geometry and dispatch. If a
        // new line just entered, send the ready pieces and prepare it next.
        if (_pending case final latest?) {
          _pending = null;
          frame = latest;
          if (_same(_last, frame)) continue;
          final latestAtlases = _atlases(frame);
          atlases = latestAtlases;
          if (reset) {
            final additions = prepared.keys.where(
              (id) => latestAtlases.containsKey(id) && !_keys.containsKey(id),
            );
            reset = _keys.length + additions.length > _maxMasks;
          }
          bool ready(Object id) =>
              prepared.containsKey(id) || (!reset && _keys.containsKey(id));
          if (atlases.keys.any((id) => !_failed.contains(id) && !ready(id))) {
            _pending = frame;
            frame = [
              for (final glyph in frame)
                if (atlases.containsKey(glyph.id) && ready(glyph.id)) glyph,
            ];
            if (_same(_last, frame)) continue;
          }
        }
        Map<Object, int>? uploading;
        List<Map<String, Object>>? uploads;
        final packed = _androidHdr ? _AndroidLyricFrame(frame) : null;
        final rows = packed == null ? <Map<String, Object>>[] : null;
        for (final glyph in frame) {
          if (atlases?.containsKey(glyph.id) == false ||
              glyph.bounds.isEmpty ||
              _failed.contains(glyph.id)) {
            continue;
          }
          var key = (reset ? null : _keys[glyph.id]) ?? uploading?[glyph.id];
          if (key == null) {
            key = _nextKey++;
            (uploading ??= {})[glyph.id] = key;
            (uploads ??= []).add({'key': key, 'bytes': prepared[glyph.id]!});
          }
          if (packed != null) {
            packed.add(key, glyph);
            continue;
          }
          rows!.add({
            'key': key,
            'bounds': _rect(glyph.bounds),
            if (glyph.opacity != 1) 'opacity': glyph.opacity,
            'completed': glyph.completed.map(_rect).toList(growable: false),
            'sweeps': glyph.sweeps
                .map((sweep) => sweep._json())
                .toList(growable: false),
          });
        }
        final sent = await lease.call('lyrics', {
          'glyphs': packed?.data ?? rows!,
          if (reset) 'reset': true,
          'masks': ?uploads,
        });
        if (!current()) return;
        // Android reports only invalid mask keys. Other masks in this same
        // frame were published and should keep following the sweep.
        final rejected = packed != null && sent is Int32List ? sent : null;
        if (sent == true || (rejected != null && uploading != null)) {
          if (reset) _keys.clear();
          if (uploading != null) {
            if (rejected != null) {
              uploading.removeWhere((id, key) {
                if (!rejected.contains(key.toSigned(32))) return false;
                _failed.add(id);
                return true;
              });
            }
            _keys.addAll(uploading);
          }
          _last = frame;
        } else {
          _keys.clear();
          if (packed != null) _last = null;
        }
      }
    } finally {
      if (current()) {
        _sending = false;
        if (_pending != null) unawaited(_drain(binding));
      }
    }
  }

  @override
  void dispose() {
    _disposed = true;
    _binding++;
    _lease = null;
    _pending = null;
    _last = const [];
    _keys.clear();
    _failed.clear();
    super.dispose();
  }
}

/// All players use the same moving sleeve. Where available the Metal
/// compositor also extends the unused edges on EDR screens.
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
    this.fadingToFallback = false,
    this.revealingFromFallback = false,
  });

  final ByteData pixels;
  final int width, height;
  final Size viewport;
  final Offset clearance;
  final Color shadowTone;
  final bool active, playing;
  final bool fadingToFallback, revealingFromFallback;
  final Widget fallback;

  @override
  State<PipoHdrBackdrop> createState() => _PipoHdrBackdropState();
}

class _PipoHdrBackdropState extends State<PipoHdrBackdrop>
    with WidgetsBindingObserver {
  // Only the macOS host registers a backdrop texture. The Flutter renderer
  // also takes over if that texture could not be created.
  _HdrLease? _metal = !kIsWeb && defaultTargetPlatform == TargetPlatform.macOS
      ? _HdrLease()
      : null;
  int? _texture;
  Object? _settings;
  ByteData? _uploaded;
  bool _inView = false, _reduce = false;
  int _revision = 0;

  bool get _active => widget.active && _inView;

  @override
  void initState() {
    super.initState();
    if (_metal != null) WidgetsBinding.instance.addObserver(this);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _reduce = MediaQuery.disableAnimationsOf(context);
    _inView =
        TickerMode.valuesOf(context).enabled &&
        (phoneLayout(context) || (ModalRoute.isCurrentOf(context) ?? true));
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
    final metal = _metal;
    if (metal == null) return;
    final active = _active && _backdropForeground;
    final pixels = widget.pixels;
    final size = widget.viewport;
    final safe = widget.clearance;
    final tone = widget.shadowTone;
    final next = (
      pixels,
      size,
      safe,
      tone,
      active,
      widget.playing,
      _reduce,
      widget.fadingToFallback,
    );
    if (next == _settings) return;
    // A completed fallback removes the renderer. Only its replacement needs
    // an explicit starting opacity; a reversal keeps the same native layer.
    final reveal = _settings == null && widget.revealingFromFallback;
    _settings = next;
    final revision = ++_revision;
    final send = !identical(pixels, _uploaded);
    _uploaded = pixels;
    final id = await metal.call('backdrop', {
      'size': [size.width, size.height],
      'safe': [safe.dx, safe.dy],
      'tint': [tone.r, tone.g, tone.b],
      'active': active,
      'moving': widget.playing,
      'reduce': _reduce,
      'fadingToFallback': widget.fadingToFallback,
      if (reveal) 'revealingFromFallback': true,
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
    if (id is! int) {
      WidgetsBinding.instance.removeObserver(this);
      metal.end();
      setState(() => _metal = null);
    } else if (_texture != id) {
      setState(() => _texture = id);
    }
  }

  @override
  void dispose() {
    if (_metal != null) WidgetsBinding.instance.removeObserver(this);
    _metal?.end();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    if (_metal == null) {
      return _AlbumBackdrop(source: widget, active: _active, reduce: _reduce);
    }
    return AnimatedSwitcher(
      duration: _reduce ? Duration.zero : const Duration(milliseconds: 320),
      layoutBuilder: (current, outgoing) =>
          Stack(fit: StackFit.expand, children: [...outgoing, ?current]),
      child: _texture == null
          ? widget.fallback
          : Texture(textureId: _texture!, filterQuality: FilterQuality.low),
    );
  }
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
    this.fadeTop = 0,
    this.fadeBottom = 0,
    this.exclude = const [],
    this.discRings = const [],
  });

  final String mode;
  final HdrDiscPose? disc;
  final bool active;
  final ValueChanged<_HdrLease?> onLease;
  final Widget child;
  final bool horizontal;
  final double zoom;
  final double fadeTop, fadeBottom;
  final List<Rect> exclude;
  final List<List<double>> discRings;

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
  bool _metricsPending = false;
  bool _metricsScheduled = false;
  (PhoneViewport, double)? _viewport;

  bool get _androidLyrics => _androidHdr && widget.mode == 'lyrics';

  bool get _active =>
      widget.active && _foreground && _visible && (_appleHdr || _androidLyrics);

  @override
  void initState() {
    super.initState();
    final state = WidgetsBinding.instance.lifecycleState;
    _foreground = playerWindowVisible(state);
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final visible =
        TickerMode.valuesOf(context).enabled &&
        PhoneRouteFocus.isCurrent(context);
    // iPad lyrics also reflow when the window rotates or enters split view.
    final trackViewport =
        (widget.mode == 'lyrics' &&
            defaultTargetPlatform == TargetPlatform.iOS) ||
        ((widget.disc != null || widget.mode == 'lyrics') &&
            phoneLayout(context));
    final viewport = trackViewport
        ? (phoneViewportOf(context), MediaQuery.devicePixelRatioOf(context))
        : null;
    final moved = _viewport != null && _viewport != viewport;
    _viewport = viewport;
    if (_lease == null || _visible != visible) {
      _visible = visible;
      _sync();
    } else if (moved && _active) {
      // The native layer otherwise redraws the old rows in its new frame
      // while the reflowed glyph masks are still being encoded.
      if (widget.mode == 'lyrics') _notify(false);
      // The playing disc retains its pose across rotation. Its new frame
      // cannot be inferred from the pose or the visible arc alone.
      _placeAfterMetrics();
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
            oldWidget.fadeTop != widget.fadeTop ||
            oldWidget.fadeBottom != widget.fadeBottom ||
            oldWidget.discRings != widget.discRings ||
            !listEquals(oldWidget.exclude, widget.exclude))) {
      WidgetsBinding.instance.addPostFrameCallback((_) => _place());
    }
  }

  @override
  void didChangeMetrics() {
    if (!_active || (_viewport == null && !_androidLyrics)) return;
    // Insets, DPR or the global origin can change without changing either fade.
    _placeAfterMetrics();
  }

  void _placeAfterMetrics() {
    if (_metricsScheduled) return;
    _metricsScheduled = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _metricsScheduled = false;
      if (!mounted || !_active) return;
      if (_placing) {
        _metricsPending = true;
      } else {
        unawaited(_place());
      }
    });
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    final foreground = playerWindowVisible(state);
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
    if (!mounted || !_active || lease == null) return;
    if (_placing) {
      // A rotated phone or a new focus pose can supersede an in-flight frame.
      if (widget.discRings.isNotEmpty) _metricsPending = true;
      return;
    }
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
        // Frame and all sweep geometry are logical. Atlas pixels have their
        // own capped density and are mapped into the supplied glyph bounds.
        if (_androidLyrics) 'dpr': View.of(context).devicePixelRatio,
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
        'fadeTop': widget.fadeTop,
        'fadeBottom': widget.fadeBottom,
        if (widget.discRings.isNotEmpty) 'discRings': widget.discRings,
        if (widget.exclude.isNotEmpty)
          'exclude': widget.exclude.map(_rect).toList(growable: false),
      });
      if (!mounted || !identical(lease, _lease)) return;
      if (_viewport != null && _metricsPending) return;
      if (result == null ||
          (_androidLyrics && result is Map && result['potential'] == false)) {
        _stop();
        return;
      }
      // Android requests an HDR window first. Keep probing while the display
      // has potential but no headroom, without preparing any glyph masks.
      _notify(result is Map && result['enabled'] == true);
    } finally {
      _placing = false;
      if (_metricsPending) {
        _metricsPending = false;
        unawaited(_place());
      }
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
