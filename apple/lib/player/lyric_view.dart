part of '../player.dart';

// Leave room for the first glyph's emphasis without moving its row on focus.
const _phoneLandscapeLyricInset = 4.0;
// LandscapePlayerLyricsScreen passes 6dp. AmllNativeLyricColumn uses four
// units between lyrics and a 52dp minimum before any sublines.
const _landscapeRowGap = 6.0 * 4;
const _landscapeRowMin = 52.0;

typedef _LyricExpansion = ({int start, int end, int slot});

typedef _MeasuredLyrics = ({
  List<_LyricSlot> slots,
  List<_LyricExpansion> expansions,
  bool hdrEligible,
});

// Only a disposed Android phone view can hand off its shaped paragraphs.
// The playback token identifies its clock without retaining the notifier.
class _RecentLyricLayout with WidgetsBindingObserver {
  final _sessions = Expando<Object>();
  Object sessionOf(ValueNotifier<int> clock) => _sessions[clock] ??= Object();

  Object? _key;
  _MeasuredLyrics? _layout;
  Timer? _expiry;

  bool store(Object key, _MeasuredLyrics layout) {
    _clear();
    final binding = WidgetsBinding.instance;
    final slots = layout.slots;
    if (slots.isEmpty ||
        slots.length > 320 ||
        !playerWindowVisible(binding.lifecycleState)) {
      return false;
    }
    var count = 0, length = 0;
    for (final row in slots) {
      for (final fragment in row.fragments) {
        length += fragment.displayText.length;
        if (++count > 640 || length > 24000) return false;
      }
    }
    for (final row in slots) {
      for (final fragment in row.fragments) {
        fragment.releaseInk();
      }
    }
    _key = key;
    _layout = layout;
    binding.addObserver(this);
    PaintingBinding.instance.systemFonts.addListener(_fontsChanged);
    _expiry = Timer(const Duration(seconds: 20), _clear);
    return true;
  }

  _MeasuredLyrics? take(Object key) {
    final hit = _key == key ? _layout : null;
    if (hit != null) _layout = null;
    _clear();
    return hit;
  }

  // The system font notifier iterates its listener set directly.
  void _fontsChanged() => scheduleMicrotask(_clear);

  void _clear() {
    if (_expiry == null) return;
    _expiry!.cancel();
    _expiry = null;
    WidgetsBinding.instance.removeObserver(this);
    PaintingBinding.instance.systemFonts.removeListener(_fontsChanged);
    for (final slot in _layout?.slots ?? const <_LyricSlot>[]) {
      slot.dispose();
    }
    _key = null;
    _layout = null;
  }

  @override
  void didHaveMemoryPressure() => _clear();

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (!playerWindowVisible(state)) _clear();
  }
}

class _LyricsView extends StatefulWidget {
  const _LyricsView({
    super.key,
    required this.app,
    required this.lines,
    required this.palette,
    required this.translation,
    required this.horizontal,
    required this.rowReveal,
    required this.loading,
    required this.visible,
    required this.hdrActive,
    this.centered = false,
    this.focus = 0,
    this.typeWindow = 1,
    this.foregroundDisc,
  });

  final Pipo app;
  final List<_Lyric> lines;
  final _CoverPalette palette;
  final double rowReveal, focus, typeWindow;
  final Rect? foregroundDisc;
  final bool translation, horizontal, loading, visible, hdrActive, centered;

  @override
  State<_LyricsView> createState() => _LyricsViewState();
}

class _LyricsViewState extends State<_LyricsView>
    with SingleTickerProviderStateMixin, WidgetsBindingObserver {
  static final _recent = _RecentLyricLayout();
  final _time = Stopwatch()..start();
  final _repaint = ValueNotifier<int>(0);
  final _hdr = PipoHdrLyricsController();
  late final Ticker _ticker;
  late ValueNotifier<int> _clock;
  late final _manageClock = _androidLyrics || isPhoneDevice;
  bool _tickerEnabled = true, _clockSuspended = false;
  List<_LyricSlot> _slots = [];
  Object? _measureKey;
  bool _measuredFromClock = false;
  late double _typeWindow = widget.typeWindow;
  Rect? _maskedDisc;
  List<List<double>> _discRings = const [];
  late bool _hdrEligible;
  Set<_LyricSlot> _painted = {};
  (int, int, int)? _lastInk;
  final _expansions = <_LyricExpansion>[];
  bool _clockRunning = false;
  int _lastLayoutPosition = 0, _enterAt = -1000, _fadeUntil = 0;
  double _entry = 1;
  double _translationProgress = 0, _translationFrom = 0;
  int _translationAt = -1000;
  bool _reduced = false;

  double _height = 0, _offset = 0, _target = 0;
  // Phone and desktop both follow the first visible row. Focus only reveals
  // more of the rows below it as the disc descends.
  double get _anchor => widget.centered ? 0 : (widget.horizontal ? 8 : 37);
  final _cascade = _LyricCascade();
  var _timeline = _LyricTimeline(const []);
  Map<int, double> _held = const {};
  double _uniformOrigin = 0;
  List<double> _origins = const [];
  int _active = -1, _transitionAt = 0, _transitionDuration = 350;
  int _mediaAt = 0, _media = 0, _rawPosition = 0, _holdUntil = 0;
  int _clockFrameAt = -1, _backstepAt = -1, _backstepDistance = 0;
  int _clockRevision = 0;
  DesktopLyricClock? _timing;
  int _pendingSeek = -1, _confirmUntil = 0;
  int? _seekTarget;
  int _seekUntil = 0;
  int _macSeekSlot = -1, _manualStartSlot = 0, _manualTail = 0;
  bool _macSeekAcknowledged = false;
  bool _dragging = false, _transition = false, _stagger = true;
  FrictionSimulation? _fling;
  int _flingAt = 0;

  Pipo get _app => widget.app;
  int get _now => _time.elapsedMilliseconds;
  int get _position => _rawPosition;

  @override
  void initState() {
    super.initState();
    _ticker = createTicker(_frame);
    _translationProgress = widget.translation ? 1 : 0;
    if (widget.centered && widget.lines.isNotEmpty) _enterAt = _now;
    _hdr.addListener(_repaintGlyphs);
    _clock = _app.clock;
    _updateLyricTiming();
    _resetClock();
    if (_manageClock) WidgetsBinding.instance.addObserver(this);
    if (_androidLyrics) {
      PaintingBinding.instance.systemFonts.addListener(_invalidateFonts);
    }
    _clock.addListener(_readClock);
    _updateTicker();
  }

  void _invalidateFonts() {
    // Fonts may change without a change of size or text scale. Disqualify
    // the old paragraphs immediately, including a pop before the next build.
    if (mounted && _measureKey != null) setState(() => _measureKey = null);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (!_manageClock) return;
    _tickerEnabled = TickerMode.valuesOf(context).enabled;
    _syncClockListener();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (mounted && _syncClockListener()) setState(() {});
  }

  // Muting the ticker alone leaves progress notifications running. A stale
  // frame position would turn ordinary background progress into repeated seeks.
  bool _syncClockListener() {
    final lifecycle = WidgetsBinding.instance.lifecycleState;
    final suspend =
        widget.centered &&
        (!widget.visible || !_tickerEnabled || !playerWindowVisible(lifecycle));
    if (_clockSuspended == suspend) return false;
    _clockSuspended = suspend;
    if (suspend) {
      _clock.removeListener(_readClock);
    } else {
      _clock.addListener(_readClock);
      _resetClock();
      if (widget.centered) _reflow(_mediaAt);
      if (!_app.lyricSeekPending && _active != _focusAt(_position)) {
        _follow(_mediaAt, direct: true);
      }
      _fadeUntil = _mediaAt + 260;
    }
    _updateTicker();
    return !suspend;
  }

  void _resetClock() {
    _media = _clock.value;
    _mediaAt = _now;
    _clockFrameAt = _backstepAt = -1;
    _clockRevision = _app.lyricClockRevision;
    _clockRunning = _app.playing && !_app.loading;
    _rawPosition = _timing?.audioTime ?? _media;
  }

  void _updateLyricTiming() {
    final timing = widget.centered && widget.visible
        ? DesktopLyricClock.of(_app)
        : null;
    if (_timing != timing) {
      _timing?.removeListener(_onLyricTiming);
      _timing = timing?..addListener(_onLyricTiming);
    }
    timing?._sync(widget.loading ? null : widget.lines);
  }

  void _onLyricTiming() {
    if (!mounted) return;
    setState(() => _fadeUntil = _now + 260);
    _updateTicker();
  }

  @override
  void didUpdateWidget(covariant _LyricsView oldWidget) {
    super.didUpdateWidget(oldWidget);
    _updateLyricTiming();
    final changedClock = _clock != _app.clock;
    if (changedClock || !identical(widget.lines, oldWidget.lines)) {
      _discardBrowse();
    }
    if (changedClock) {
      _clock.removeListener(_readClock);
      _clock = _app.clock;
      if (!_clockSuspended) _clock.addListener(_readClock);
      _resetClock();
      _holdUntil = 0;
      _seekTarget = null;
      _macSeekSlot = -1;
      _fling = null;
      _active = -1;
      _follow(_mediaAt, direct: true);
    }
    if (widget.centered) {
      final running = _app.playing && !_app.loading;
      if (running != _clockRunning ||
          (widget.visible && !oldWidget.visible) ||
          (widget.lines.isNotEmpty && oldWidget.lines.isEmpty)) {
        _resetClock();
        _fadeUntil = _now + 260;
      }
      if (widget.translation != oldWidget.translation) {
        _translationAt = _now;
        _translationFrom = _translationProgress;
      }
      if (widget.lines.isNotEmpty && oldWidget.lines.isEmpty) _enterAt = _now;
    }
    if (_manageClock) _syncClockListener();
    _updateTicker();
  }

  @override
  void dispose() {
    if (_manageClock) WidgetsBinding.instance.removeObserver(this);
    if (_androidLyrics) {
      PaintingBinding.instance.systemFonts.removeListener(_invalidateFonts);
    }
    _timing?.removeListener(_onLyricTiming);
    _clock.removeListener(_readClock);
    _ticker.dispose();
    _hdr.removeListener(_repaintGlyphs);
    _hdr.dispose();
    _repaint.dispose();
    final key = _measureKey;
    if (!_androidLyrics ||
        !widget.centered ||
        widget.loading ||
        key == null ||
        !_recent.store(key, (
          slots: _slots,
          expansions: _expansions,
          hdrEligible: _hdrEligible,
        ))) {
      for (final slot in _slots) {
        slot.dispose();
      }
    }
    super.dispose();
  }

  void _repaintGlyphs() => _repaint.value++;

  bool get _playingLyrics =>
      widget.lines.isNotEmpty && _app.playing && !_app.loading;

  void _updateTicker() {
    final motion =
        widget.visible &&
        !_clockSuspended &&
        (_playingLyrics ||
            _transition ||
            _fling != null ||
            _holdUntil > 0 ||
            _macSeekSlot >= 0 ||
            (widget.centered &&
                (_enterAt + 90 >= _now ||
                    _translationAt + 600 >= _now ||
                    _fadeUntil >= _now)) ||
            _seekTarget != null);
    if (motion && !_ticker.isActive) {
      _ticker.start();
    } else if (!motion && _ticker.isActive) {
      _ticker.stop();
    }
  }

  void _readClock() {
    if (widget.centered && _app.lyricSeekPending) return;
    final value = _clock.value;
    final now = _now;
    final selectedSeek =
        _macSeekSlot >= 0 &&
        !_macSeekAcknowledged &&
        (value - _macSeekAudioStart(_macSeekSlot)).abs() <= 80;
    final discontinuity =
        widget.centered && _clockRevision != _app.lyricClockRevision;
    final jump =
        discontinuity || selectedSeek || (value - _rawPosition).abs() > 750;
    _media = value;
    _mediaAt = now;
    if (widget.centered &&
        _macSeekSlot >= 0 &&
        (jump || (value - _macSeekAudioStart(_macSeekSlot)).abs() <= 80)) {
      _macSeekAcknowledged = true;
    }
    if (_seekTarget case final pending?) {
      if ((value - pending).abs() > 350 && now < _seekUntil) return;
      _seekTarget = null;
    }
    // Progress can resume after buffering before the player rebuilds.
    if (!_ticker.isActive &&
        !_ticker.muted &&
        _playingLyrics &&
        playerWindowVisible(WidgetsBinding.instance.lifecycleState)) {
      _updateTicker();
    }
    if (jump || !_app.playing) {
      _clockRevision = _app.lyricClockRevision;
      _rawPosition = _timing?.audioTime ?? value;
      _clockFrameAt = _backstepAt = -1;
      final previous = _active;
      final reflowed = widget.centered && _reflow(now);
      if (widget.centered && !_app.playing && !_reduced) {
        _fadeUntil = now + 260;
        _updateTicker();
      }
      _follow(now, direct: !widget.centered && jump, jumped: jump);
      if (reflowed || previous != _active) {
        setState(() {});
      } else {
        _repaint.value++;
      }
    }
  }

  // Smooth ordinary clock corrections without moving the sweep backwards.
  // An actual seek, a long frame gap or a confirmed step back reanchors it.
  int _desktopPosition(int now) {
    final last = _clockFrameAt;
    _clockFrameAt = now;
    if (_app.lyricSeekPending) {
      _backstepAt = -1;
      return _rawPosition;
    }
    if (!_app.playing || _app.loading) {
      _backstepAt = -1;
      return _media;
    }
    final dt = now - last;
    // Sample the actual clip on this frame. The progress notifier can be
    // hundreds of milliseconds old or silent while the queue is being staged.
    final media = _timing?.audioTime ?? _media;
    if (last < 0 || dt >= 500 || _clockRevision != _app.lyricClockRevision) {
      _clockRevision = _app.lyricClockRevision;
      _backstepAt = -1;
      return media;
    }
    final behind = _rawPosition - media;
    if (behind > 80) {
      if (_backstepAt < 0) {
        _backstepAt = now;
        _backstepDistance = behind;
      }
      final held = now - _backstepAt;
      final catchingUp =
          _backstepDistance <= 1200 &&
          held < 1200 &&
          _backstepDistance - behind >= held * .5;
      if (held < 140 || catchingUp) return _rawPosition;
      _backstepAt = -1;
      return media;
    }
    _backstepAt = -1;
    final predicted = _rawPosition + dt;
    final error = media - predicted;
    if (dt > 64 || error.abs() > 48) {
      return math.max(_rawPosition, media);
    }
    final filtered = predicted + error * (dt / 42).clamp(.18, 1.0);
    final limit = math.min<int>(dt, 10);
    return math.max(
      _rawPosition,
      filtered.round().clamp(media - limit, media + limit),
    );
  }

  void _frame(Duration _) {
    if (!mounted) return;
    final now = _now;
    final oldPosition = _position;
    final oldAnchor = _active;
    final oldSeekSlot = _macSeekSlot;
    final layoutMoving = _transition || _fling != null;
    final seek = _seekTarget;
    if (seek != null && now >= _seekUntil) {
      _seekTarget = null;
      _rawPosition = _media;
    }
    final elapsed = _app.playing && !_app.loading
        ? math.min(420, now - _mediaAt)
        : 0;
    final media = _media + elapsed;
    _rawPosition = widget.centered
        ? _desktopPosition(now)
        : _seekTarget ?? math.max(_media, math.max(_rawPosition, media));
    final reflowed = widget.centered && _reflow(now);
    if (_fling case final fling?) {
      final age = (now - _flingAt) / 1000;
      final next = fling.x(age);
      _offset = next.clamp(_minOffset, _maxOffset);
      if (next != _offset || fling.isDone(age)) {
        _fling = null;
        _holdUntil = now + 3000;
      }
    }
    final holdExpired =
        !_dragging && _fling == null && _holdUntil > 0 && now >= _holdUntil;
    if (holdExpired) {
      _holdUntil = 0;
      if (widget.centered) _fadeUntil = now + 260;
      if (!widget.centered) _active = -1;
      _follow(now, returning: true);
    }
    if (_holdUntil == 0 &&
        !_dragging &&
        _fling == null &&
        _macSeekSlot < 0 &&
        !(widget.centered && _transition && !_cascade.active)) {
      _follow(now);
    }
    if (_transition &&
        (_cascade.active
            ? _cascade.settled(now)
            : now - _transitionAt >=
                  _transitionDuration +
                      (widget.centered
                          ? _manualTail
                          : _stagger
                          ? 240
                          : 0))) {
      _transition = false;
      _cascade.clear();
      _held = const {};
      _offset = _target;
      if (_macSeekSlot >= 0) _seekUntil = now + 500;
    }
    if (_macSeekSlot >= 0 &&
        !_transition &&
        (_macSeekAcknowledged ||
            _timeline.follow(_position).slot == _macSeekSlot ||
            now >= _seekUntil)) {
      _macSeekSlot = -1;
      _follow(now, jumped: true);
    }
    if (holdExpired ||
        reflowed ||
        layoutMoving ||
        _transition ||
        oldAnchor != _active ||
        oldSeekSlot != _macSeekSlot) {
      setState(() {});
    } else if (widget.centered ? _inkChanged() : oldPosition != _position) {
      _repaint.value++;
    }
    _updateTicker();
  }

  (int, int, int) _readInkTime() {
    final position = _position;
    final now = _now;
    final current = widget.centered ? _timeline.current(position) : -1;
    final sample = (position, now, current);
    if (_androidLyrics && widget.centered) _lastInk = sample;
    return sample;
  }

  // Keep sampling the clock and following every frame. Only skip repainting
  // an unchanged viewport between vocal boundaries or at a frozen position.
  bool _inkChanged() {
    final last = _lastInk;
    if (last == null || _painted.isEmpty) return true;
    final (before, at, current) = last;
    final position = _position;
    final moved = position != before;
    if (moved &&
        (position < before || _timeline.current(position) != current)) {
      return true;
    }
    for (final slot in _painted) {
      final line = slot.line;
      if (line.interlude) {
        if (moved && position >= line.start && before < line.end) return true;
        continue;
      }
      if (slot.focusFade.changingAt(at) || slot.blurFade.changingAt(at)) {
        return true;
      }
      for (final vocal in slot.vocals) {
        if (moved &&
            ((vocal.height > 0 && vocal.text.movesBetween(before, position)) ||
                (before < vocal.start && position >= vocal.start) ||
                (before <= vocal.end && position > vocal.end))) {
          return true;
        }
        if (vocal.height > 0 &&
            (vocal.color.changingAt(at) || vocal.past.changingAt(at))) {
          return true;
        }
      }
    }
    return false;
  }

  double get _minOffset => -math.min(_height * .18, 70.0);
  double get _maxOffset =>
      (_slots.lastOrNull?.top ?? 0) + (widget.centered ? 0 : _height * .35);

  int _focusAt(int position) {
    if (widget.centered) return _timeline.follow(position).slot;
    if (_slots.isEmpty) return -1;
    var low = 0, high = _slots.length;
    while (low < high) {
      final middle = (low + high) ~/ 2;
      if (_slots[middle].line.start <= position) {
        low = middle + 1;
      } else {
        high = middle;
      }
    }
    return math.max(0, low - 1);
  }

  double _trackOffset(int index, int now) {
    if (_cascade.active) return _cascade.offset(index, now);
    if (widget.centered) {
      final held = _held[index] ?? 0;
      if (!_transition) return _offset + held;
      double eased(double elapsed) {
        final t = (elapsed / _transitionDuration).clamp(0.0, 1.0);
        return t < .5 ? 2 * t * t : 1 - 2 * (1 - t) * (1 - t);
      }

      final age = (now - _transitionAt).toDouble();
      final delay = _manualTail == 0
          ? 0.0
          : _LyricCascade.delay(
              index - _manualStartSlot,
              math.max(2.5, (_active - _manualStartSlot).toDouble()),
            );
      return ui.lerpDouble(_uniformOrigin, _target, eased(age - delay))! +
          held * (1 - eased(age));
    }
    if (!_transition ||
        (_origins.isNotEmpty && _origins.length != _slots.length)) {
      return _offset;
    }
    final age = now - _transitionAt;
    final rank = math.max(0, index - _active);
    final delay = _stagger
        ? math.min(240.0, 840 * (1 - math.pow(1 / 1.05, rank)))
        : 0.0;
    final t = ((age - delay) / _transitionDuration).clamp(0.0, 1.0);
    return ui.lerpDouble(
      _origins.isEmpty ? _uniformOrigin : _origins[index],
      _target,
      Curves.easeOutCubic.transform(t),
    )!;
  }

  void _follow(
    int now, {
    bool direct = false,
    bool returning = false,
    bool jumped = false,
  }) {
    final target = _focusAt(_position);
    if (widget.centered) {
      if (target < 0 ||
          _dragging ||
          _fling != null ||
          _holdUntil > now ||
          _macSeekSlot >= 0 ||
          (!returning && !direct && _transition && !_cascade.active)) {
        return;
      }
      if (returning) {
        _returnMac(now, target);
        return;
      }
      if (_active == target && !direct && !jumped) return;
      final distance = target - _active;
      final window = math.min(_slots.length, (_height / 52).floor() + 8);
      final to = _slots[target].top;
      if (direct ||
          !_app.playing ||
          MediaQuery.disableAnimationsOf(context) ||
          distance.abs() > window) {
        _cascade.clear();
        _active = target;
        _offset = _target = to;
        _transition = false;
        _held = const {};
        return;
      }
      final from = _cascade.active ? _cascade.center(now) : _offset;
      final last = _timeline.follow(_position).last;
      final stagger = !jumped && distance >= 0 && to > from + .5;
      _cascade.follow(
        to: to,
        offset: from,
        now: now,
        anchor: stagger ? (last > target ? last : target - 1) : null,
        tempo: _timeline.tempo(target),
        reset: jumped || distance < 0,
      );
      _active = target;
      _target = to;
      _transition = true;
      _updateTicker();
      return;
    }
    if (target < 0 || (_active == target && !returning)) return;
    final snap = direct || (target - _active).abs() > 8 && !returning;
    if (!snap) {
      // Only an interrupted stagger has a distinct starting offset per line.
      _uniformOrigin = _offset;
      _origins = _transition
          ? [for (var i = 0; i < _slots.length; i++) _trackOffset(i, now)]
          : const [];
    }
    _active = target;
    _target = _slots[target].top;
    if (snap) {
      _held = const {};
      _offset = _target;
      _transition = false;
      _origins = const [];
      return;
    }
    _transition = true;
    _stagger = !returning;
    _transitionAt = now;
    _transitionDuration = returning ? 350 : 330;
    _updateTicker();
  }

  void _returnMac(int now, int target) {
    if (_transition) _holdRows(now);
    _active = target;
    _target = _slots[target].top;
    _uniformOrigin = _offset;
    _manualStartSlot = _nearestRow(_offset);
    _manualTail = _target > _offset
        ? (240 / math.max(2.5, (_active - _manualStartSlot).toDouble())).round()
        : 0;
    if (MediaQuery.disableAnimationsOf(context) ||
        (_held.isEmpty && (_target - _offset).abs() <= .5)) {
      _offset = _target;
      _held = const {};
      _transition = false;
      return;
    }
    _transition = true;
    _transitionAt = now;
    _transitionDuration = 350;
    _updateTicker();
  }

  int _nearestRow(double offset) {
    var low = 0, high = _slots.length - 1;
    while (low < high) {
      final middle = (low + high) ~/ 2;
      final boundary = (_slots[middle].top + _slots[middle + 1].top) / 2;
      if (offset > boundary) {
        low = middle + 1;
      } else {
        high = middle;
      }
    }
    return low;
  }

  // Freeze only visible offsets when a pointer interrupts the stagger.
  void _holdRows(int now, [int? selected]) {
    if (!_transition || _slots.isEmpty) return;
    final fallback = _active.clamp(0, _slots.length - 1);
    final center = selected != null
        ? _trackOffset(selected, now)
        : _cascade.active
        ? _cascade.center(now)
        : _trackOffset(fallback, now);
    final anchor = _nearestRow(center);
    final radius = (_height / 52).ceil() + 3;
    _held = {
      for (
        var i = math.max(0, anchor - radius);
        i <= math.min(_slots.length - 1, anchor + radius);
        i++
      )
        i: _trackOffset(i, now) - center,
    };
    _offset = center;
    _cascade.clear();
  }

  void _startBrowse([int? selected]) {
    if (widget.centered) {
      _holdRows(_now, selected);
      _macSeekSlot = -1;
    } else {
      _offset = _slots.isEmpty ? 0 : _trackOffset(math.max(0, _active), _now);
    }
    _transition = false;
    _fling = null;
    _holdUntil = _now + 3000;
  }

  // Removing a gesture detector mid-drag need not send an end or cancel.
  void _discardBrowse() {
    if (!_dragging && _fling == null && _holdUntil == 0) return;
    _dragging = false;
    _fling = null;
    _holdUntil = 0;
    _pendingSeek = -1;
    _held = const {};
    _offset = _target;
  }

  void _tap(int index) {
    final now = _now;
    if (_pendingSeek == index && now <= _confirmUntil) {
      _seek(index);
      return;
    }
    final oldHoldUntil = _holdUntil;
    final browsing = oldHoldUntil > now;
    _startBrowse(index);
    _pendingSeek = index;
    _confirmUntil = now + 2800;
    _holdUntil = now + (browsing ? 2800 : 300);
    if (widget.centered) _holdUntil = math.max(oldHoldUntil, _holdUntil);
    setState(() {});
    _updateTicker();
  }

  int _selectedRow(int now) => _macSeekSlot >= 0
      ? _macSeekSlot
      : _holdUntil > now && now <= _confirmUntil
      ? _pendingSeek
      : -1;

  int _macSeekAudioStart(int index) {
    final line = _slots[index].line;
    return math.max(0, _LyricTimeline.voiceStart(line));
  }

  void _seek(int index) {
    final line = _slots[index].line;
    if (line.interlude) return;
    final now = _now;
    if (widget.centered) {
      final audioStart = _macSeekAudioStart(index);
      final current = _timeline.current(_position);
      final previewingNext =
          current == index + 1 &&
          _timeline.isActive(index, _position) &&
          _position < _timeline.start(current);
      final seekPlayer =
          audioStart > _rawPosition || (index != current && !previewingNext);
      _startBrowse(index);
      _pendingSeek = -1;
      _holdUntil = 0;
      _dragging = false;
      if (seekPlayer) {
        _macSeekSlot = index;
        _macSeekAcknowledged = false;
        _seekUntil = now + 500;
        _returnMac(now, index);
        unawaited(_app.seek(audioStart));
      } else {
        _follow(now, returning: true);
      }
      _updateTicker();
      setState(() {});
      return;
    }
    _pendingSeek = -1;
    _holdUntil = 0;
    _fling = null;
    if (!(_position >= line.start && _position < line.end)) {
      _seekTarget = line.start;
      _seekUntil = now + 500;
      _rawPosition = line.start;
      unawaited(_app.seek(line.start));
    }
    _active = -1;
    _follow(now, returning: true);
    _updateTicker();
    setState(() {});
  }

  bool _reflow(int now) {
    final entry = _reduced
        ? 1.0
        : _lineSwitch.transform(((now - _enterAt) / 90).clamp(0.0, 1.0));
    final entering = entry != _entry;
    _entry = entry;
    final t = _reduced ? 1.0 : ((now - _translationAt) / 600).clamp(0.0, 1.0);
    final translation = ui.lerpDouble(
      _translationFrom,
      widget.translation ? 1 : 0,
      t,
    )!;
    final old = _lastLayoutPosition;
    _lastLayoutPosition = _position;
    // Translation affects every row. Otherwise only interludes and backing
    // vocals crossed in either direction can change height. Windows are in
    // slot order, even when the voices overlap or start out of time order.
    var first = _slots.length, last = -1;
    if (translation != _translationProgress) {
      _translationProgress = translation;
      first = 0;
      last = _slots.length - 1;
    } else if (old != _position && _expansions.isNotEmpty) {
      final from = math.min(old, _position);
      final to = math.max(old, _position);
      for (final window in _expansions) {
        if (from >= window.end || to < window.start) continue;
        if (last < 0) first = window.slot;
        last = window.slot;
      }
    }
    if (last < 0) return entering;
    final anchor = _active.clamp(0, _slots.length - 1);
    final previousTop = _slots[anchor].top;
    var top = _slots[first].top;
    for (var i = first; i < _slots.length; i++) {
      final slot = _slots[i];
      if (i <= last) {
        slot.reflow(top, _position, translation);
      } else {
        // Vocal positions are relative to the row. Keep the same sequence
        // of additions as a full pass, without repeating their layout.
        if (slot.top == top) break;
        slot.top = top;
      }
      top += slot.height;
    }
    final shift = _slots[anchor].top - previousTop;
    if (shift != 0 && !_dragging && _fling == null && _holdUntil <= now) {
      _offset += shift;
      _target += shift;
      _uniformOrigin += shift;
      _cascade.shift(shift);
    }
    return true;
  }

  void _measure(
    BoxConstraints box,
    TextScaler scaler,
    double density, {
    required bool leftAligned,
  }) {
    final phone = widget.centered && !_macPlayer;
    final portraitPhone = phone && !widget.horizontal;
    // Keep the current line breaks and glyph atlases while the disc moves.
    // Only font size uses the unobstructed height above the disc.
    if (phone && (widget.focus == 0 || widget.focus == 1)) {
      _typeWindow = widget.typeWindow;
    }
    final typeHeight = box.maxHeight * (phone ? _typeWindow : 1);
    final inset = portraitPhone ? 24.0 : 0.0;
    final available = math.max(1.0, box.maxWidth - 2 * inset);
    final scale = widget.horizontal ? (phone ? .88 * 32 / 34 : .88) : 1.0;
    final font = widget.centered && _macPlayer
        ? math.min(box.maxWidth / 13.5, box.maxHeight / 16.2).clamp(20.0, 40.0)
        : math.min(available / 10, typeHeight / 6).clamp(28.0, 34.0) * scale;
    // Landscape focus grows rightward from the fixed left edge. Portrait
    // can still use both side gutters for the same 5% zoom.
    final lineWidth = leftAligned
        ? (available - 2 * _phoneLandscapeLyricInset) / 1.05
        : phone
        ? math.min(available, (available + inset - 2 / density) / 1.05)
        : (box.maxWidth - 4) / 1.05;
    final artist = widget.centered ? _app.current?.artist ?? '' : '';
    final fromClock = identical(_timing?._document, widget.lines);
    final android = phone && _androidLyrics;
    final layout = fromClock
        ? _timing!._lines
        : android
        ? _layoutLyrics(widget.lines, artist)
        : null;
    final key = (
      layout ?? widget.lines,
      android
          ? (
              _recent.sessionOf(_clock),
              _app.current?.key,
              widget.lines,
              density,
            )
          : null,
      android ? _app.lyricVersion : null,
      artist,
      box.maxWidth,
      box.maxHeight,
      font,
      lineWidth,
      scaler,
      !widget.centered && widget.translation,
      widget.horizontal,
      widget.centered,
      leftAligned,
    );
    final changedSource = _measuredFromClock != fromClock;
    _measuredFromClock = fromClock;
    final reuse = _measureKey == key;
    if (reuse && !(android && changedSource)) return;
    final restored = android && _measureKey == null ? _recent.take(key) : null;
    _measureKey = key;
    _height = box.maxHeight;
    _lastLayoutPosition = _position;
    if (widget.centered) {
      _entry = _reduced
          ? 1
          : _lineSwitch.transform(((_now - _enterAt) / 90).clamp(0.0, 1.0));
    }
    if (restored != null) {
      _slots = restored.slots;
      _expansions
        ..clear()
        ..addAll(restored.expansions);
      _hdrEligible = restored.hdrEligible;
      _timeline = _LyricTimeline(_slots);
    }
    if (reuse || restored != null) {
      // Queue dismissal and reopening the same song both need fresh visual
      // state at the current media time, even when the paragraphs still fit.
      var top = 0.0;
      for (final slot in _slots) {
        slot.focusFade.reset();
        slot.blurFade.reset();
        for (final vocal in slot.vocals) {
          vocal.color.reset();
          vocal.past.reset();
        }
        slot.reflow(top, _position, _translationProgress);
        top += slot.height;
      }
      _resetFollow();
      return;
    }
    final padding = widget.centered
        ? (box.maxHeight * .044).clamp(9.0, 31.0)
        : widget.horizontal
        ? 6.0
        : 7.75;
    final replacement = <_LyricSlot>[];
    // Keep measurements local to this pass, outside retained lyric slots.
    final groupWidths = android ? _LyricGroupWidths() : null;
    _expansions.clear();
    var top = 0.0;
    final layoutLines =
        layout ??
        (widget.centered
            ? _LyricTimeline.layoutLines(widget.lines, artist)
            : widget.lines);
    for (final line in layoutLines) {
      final row = _LyricSlot(
        line,
        top,
        box.maxWidth,
        font,
        padding,
        scaler,
        widget.translation,
        widget.centered,
        groupWidths: groupWidths,
        lineWidth: lineWidth,
        portraitPhone: portraitPhone,
        leftAligned: leftAligned,
      );
      if (widget.centered) {
        row.reflow(top, _position, _translationProgress);
        final slot = replacement.length;
        if (line.interlude) {
          _expansions.add((
            start: line.start,
            end: line.start + 100,
            slot: slot,
          ));
        }
        for (final child in row.vocals.skip(1)) {
          _expansions.add((
            start: child.start - 400,
            end: child.start,
            slot: slot,
          ));
        }
      }
      replacement.add(row);
      top += row.height;
    }
    final previous = _slots;
    _slots = replacement;
    // Centered static lines never emit HDR glyphs. Include timed backing
    // vocals and keep the separate iPad painter's static highlights.
    _hdrEligible = widget.centered
        ? _slots.any(
            (slot) => slot.vocals.any(
              (vocal) => vocal.text.selections.any(
                (span) => !phone || span.word.end > span.word.start,
              ),
            ),
          )
        : supportsStaticLyricHdr;
    if (widget.centered) {
      _timeline = _LyricTimeline(replacement);
    }
    WidgetsBinding.instance.addPostFrameCallback((_) {
      for (final slot in previous) {
        slot.dispose();
      }
    });
    _resetFollow();
  }

  void _resetFollow() {
    if (widget.centered) {
      _macSeekSlot = -1;
      _pendingSeek = -1;
    }
    _active = _focusAt(_position);
    _cascade.clear();
    _held = const {};
    _offset = _target = _active < 0 ? 0 : _slots[_active].top;
    _transition = false;
    _fling = null;
    _holdUntil = 0;
  }

  void _browseBy(double delta) {
    final min = _minOffset, max = _maxOffset;
    final next = _offset + delta;
    _offset = next < min
        ? min + (next - min) * .25
        : next > max
        ? max + (next - max) * .25
        : next;
    _holdUntil = _now + 3000;
    setState(() {});
    _updateTicker();
  }

  // Use the viewport's existing mask for the staggered row reveal.
  // This keeps the measured text and its cached paint colors unchanged.
  ui.Shader _edgeMask(
    Rect rect,
    double fadeTop,
    double fadeBottom,
    List<(_LyricSlot, double, int)> rows,
    bool browsing,
  ) {
    final reveal = widget.rowReveal * _entry;
    final first = fadeTop / rect.height;
    final last = 1 - fadeBottom;
    if (widget.centered) {
      return ui.Gradient.linear(
        rect.topCenter,
        rect.bottomCenter,
        const [
          Colors.transparent,
          Color(0x61000000),
          Colors.black,
          Colors.black,
          Color(0x73000000),
          Colors.transparent,
        ],
        const [0, .02, .05, .90, .98, 1],
      );
    }
    if (reveal >= .999 || rows.isEmpty) {
      return ui.Gradient.linear(
        rect.topCenter,
        rect.bottomCenter,
        const [
          Colors.transparent,
          Colors.black,
          Colors.black,
          Colors.transparent,
        ],
        [0, first, last, 1],
      );
    }
    final stops = <double>[0];
    final colors = <Color>[Colors.transparent];
    for (final (slot, top, index) in rows) {
      final distance = browsing ? 0 : (index - _active).abs();
      final delay = math.min(.32, distance * .035);
      final remaining = ((1 - reveal) / (1 - delay)).clamp(0.0, 1.0);
      final ink = Colors.black.withValues(
        alpha: 1 - remaining * remaining * remaining,
      );
      stops.add((top / rect.height).clamp(first, last));
      stops.add(((top + slot.height) / rect.height).clamp(first, last));
      colors
        ..add(ink)
        ..add(ink);
    }
    stops.add(1);
    colors.add(Colors.transparent);
    return ui.Gradient.linear(rect.topCenter, rect.bottomCenter, colors, stops);
  }

  @override
  Widget build(BuildContext context) {
    final leftAligned =
        widget.centered && widget.horizontal && phoneLandscape(context);
    if (widget.lines.isEmpty) {
      final message = Text(
        widget.loading ? '歌词加载中…' : '暂无歌词',
        style: TextStyle(color: widget.palette.dim, fontSize: 15),
      );
      if (!leftAligned) return Center(child: message);
      return Align(
        alignment: Alignment.centerLeft,
        child: Padding(
          padding: const EdgeInsets.only(left: _phoneLandscapeLyricInset),
          child: message,
        ),
      );
    }
    _reduced = widget.centered && MediaQuery.disableAnimationsOf(context);
    final scaler = MediaQuery.textScalerOf(context);
    return LayoutBuilder(
      builder: (context, box) {
        if (box.maxHeight < 12 || box.maxWidth < 12) {
          _discardBrowse();
          return const SizedBox.shrink();
        }
        final density = MediaQuery.devicePixelRatioOf(context);
        _measure(box, scaler, density, leftAligned: leftAligned);
        if (_slots.isEmpty) {
          _discardBrowse();
          return const SizedBox.shrink();
        }
        // As on desktop, let the disc cover the text in paint order.
        // Its bounding box would cut the exposed lines off on both sides.
        final viewportHeight = box.maxHeight;
        final now = _now;
        final browsing = _dragging || _fling != null || _holdUntil > now;
        final rows = <(_LyricSlot, double, int)>[];
        final offset = _transition
            ? _trackOffset(math.max(0, _active), now)
            : _offset;
        final padding = _transition ? (_target - offset).abs() + _height : 0.0;
        var first = 0, last = _slots.length;
        while (first < last) {
          final middle = (first + last) ~/ 2;
          final slot = _slots[middle];
          if (slot.top + slot.height < offset - _anchor - padding) {
            first = middle + 1;
          } else {
            last = middle;
          }
        }
        for (var i = first; i < _slots.length; i++) {
          final slot = _slots[i];
          if (slot.top > offset + viewportHeight - _anchor + padding) break;
          final y = slot.top - _trackOffset(i, now) + _anchor;
          if (y < viewportHeight && y + slot.height > 0) rows.add((slot, y, i));
        }
        if (widget.centered) {
          final visible = rows.map((row) => row.$1).toSet();
          for (final slot in _painted.difference(visible)) {
            for (final fragment in slot.fragments) {
              fragment.releaseAtlases();
            }
          }
          _painted = visible;
        }
        final scale = density.clamp(1.0, 2.5);
        final onDesktop =
            usesDesktopLayout ||
            Theme.of(context).platform == TargetPlatform.macOS;
        final topFade = widget.centered
            ? viewportHeight * .05
            : onDesktop
            ? box.maxHeight * .12
            : widget.horizontal
            ? box.maxHeight * .05
            : math.min(box.maxHeight * .22, 38.0);
        const bottomFade = .10;
        final hdrActive = widget.hdrActive && _hdrEligible;
        final disc = hdrActive ? widget.foregroundDisc : null;
        if (disc != _maskedDisc) {
          _maskedDisc = disc;
          _discRings = disc == null ? const [] : DiscPlane.playingRings(disc);
        }
        final ink = CustomPaint(
          painter: _LyricsPainter(
            rows,
            _active,
            browsing,
            widget.palette,
            timeline: _timeline,
            focusY: _anchor,
            entry: widget.rowReveal * _entry,
            selected: _selectedRow(now),
            readTime: _readInkTime,
            repaint: _repaint,
            hdr: hdrActive ? _hdr : null,
            scale: scale,
            centered: widget.centered,
            animateFocus: widget.centered && !_reduced,
          ),
        );
        final viewport = Listener(
          onPointerSignal: (event) {
            if (event is PointerScrollEvent) {
              if (_holdUntil <= _now || _transition) _startBrowse();
              _browseBy(event.scrollDelta.dy);
            }
          },
          child: GestureDetector(
            behavior: widget.centered
                ? HitTestBehavior.translucent
                : HitTestBehavior.opaque,
            onVerticalDragStart: (_) {
              _startBrowse();
              _dragging = true;
              _pendingSeek = -1;
            },
            onVerticalDragUpdate: (event) {
              if (_dragging) _browseBy(-event.delta.dy);
            },
            onVerticalDragEnd: (event) {
              if (!_dragging) return;
              _dragging = false;
              final velocity = (-event.velocity.pixelsPerSecond.dy * .6).clamp(
                -_height * 2.5,
                _height * 2.5,
              );
              _offset = _offset.clamp(_minOffset, _maxOffset);
              if (velocity.abs() > 24) {
                _flingAt = _now;
                _fling = FrictionSimulation(.045, _offset, velocity);
              }
              _holdUntil = _now + 3000;
              _updateTicker();
            },
            onVerticalDragCancel: () {
              if (!_dragging) return;
              _dragging = false;
              _holdUntil = _now + 3000;
              _updateTicker();
            },
            child: PipoHdrLyrics(
              controller: _hdr,
              active: hdrActive && _entry >= .999,
              fadeTop: topFade,
              fadeBottom: viewportHeight * bottomFade,
              discRings: _discRings,
              child: ShaderMask(
                blendMode: BlendMode.dstIn,
                shaderCallback: (rect) =>
                    _edgeMask(rect, topFade, bottomFade, rows, browsing),
                child: Stack(
                  clipBehavior: Clip.hardEdge,
                  fit: StackFit.expand,
                  children: [
                    if (widget.centered) RepaintBoundary(child: ink) else ink,
                    for (final (slot, y, i) in rows)
                      if (!slot.line.interlude &&
                          (!widget.centered ||
                              widget.rowReveal * _entry >= .995))
                        Positioned(
                          key: ValueKey(i),
                          // Leave the exposed sides of the disc interactive.
                          left: widget.centered && !slot.leftAligned
                              ? slot.hitInset
                              : 0,
                          top: math.max(0.0, y),
                          right: widget.centered ? slot.hitInset : 0,
                          height:
                              math.min(viewportHeight, y + slot.height) -
                              math.max(0.0, y),
                          child: Semantics(
                            container: true,
                            button: true,
                            label: slot.line.text,
                            onTap: () => _seek(i),
                            child: GestureDetector(
                              excludeFromSemantics: true,
                              behavior: HitTestBehavior.opaque,
                              onTap: () => _tap(i),
                            ),
                          ),
                        ),
                  ],
                ),
              ),
            ),
          ),
        );
        // A moving list of clipped buttons can leave stale accessibility
        // nodes. Give desktop screen readers one stable element with seek actions.
        if (!onDesktop) return viewport;
        final current = _active.clamp(0, _slots.length - 1);
        String spokenLine(int i) {
          final line = _slots[i].line;
          final text = line.macText ?? line.text;
          return text.isEmpty ? '•••' : text;
        }

        return Semantics(
          container: true,
          excludeSemantics: true,
          label: '歌词',
          value: spokenLine(current),
          increasedValue: current + 1 < _slots.length
              ? spokenLine(current + 1)
              : null,
          decreasedValue: current > 0 ? spokenLine(current - 1) : null,
          onIncrease: current + 1 < _slots.length
              ? () => _seek(current + 1)
              : null,
          onDecrease: current > 0 ? () => _seek(current - 1) : null,
          customSemanticsActions: {
            for (final (slot, _, i) in rows)
              if (!slot.line.interlude)
                CustomSemanticsAction(
                  label: '${i + 1} · ${slot.line.text}',
                ): () =>
                    _seek(i),
          },
          child: viewport,
        );
      },
    );
  }
}

class _TimedSelection {
  const _TimedSelection(
    this.word,
    this.textStart,
    this.textEnd, {
    this.boxes = const [],
    this.width = 0,
  });
  final _Word word;
  final List<ui.TextBox> boxes;
  final double width;
  final int textStart, textEnd;
  String get sourceText => word.text;
}

class _LyricFragment {
  _LyricFragment(
    this.text,
    this.dy,
    this.width,
    this.font,
    this.scaler,
    this.alignment, {
    this.role = 0,
    this.voice,
    this.useTimeline = false,
    _LyricGroupWidths? groupWidths,
  }) {
    final vocal = voice;
    final words = vocal?.words ?? const <_Word>[];
    if ((_macPlayer || useTimeline) && vocal != null) {
      final layout = _macLyricLayout(
        vocal.macText ?? text,
        vocal.macWords ?? words,
        width,
        inkStyle,
        scaler,
        groupWidths,
      );
      displayText = layout.text;
      painter = _layout(Colors.white);
      for (final span in layout.words) {
        selections.add(_TimedSelection(span.word, span.start, span.end));
      }
      return;
    }
    displayText = text;
    painter = _layout(Colors.white);
    var offset = 0;
    for (final word in words) {
      final end = offset + word.text.length;
      selections.add(_selection((word: word, start: offset, end: end)));
      offset = end;
    }
  }

  final String text;
  late final String displayText;
  final int role;
  final double dy;
  final _Lyric? voice;
  final double width, font;
  final TextScaler scaler;
  final TextAlign alignment;
  final bool useTimeline;
  late final TextPainter painter;
  final selections = <_TimedSelection>[];
  List<_SweepBand>? _bands;
  List<_SweepBand> get bands => _bands ??= _sweepBands(this);
  bool movesBetween(int before, int position) {
    if (selections.isEmpty) return false;
    // Never force paragraph shaping for a hidden or not-yet-painted row.
    final prepared = _bands;
    if (prepared == null) return true;
    for (final band in prepared) {
      if (band.movesBetween(before, position)) return true;
    }
    return false;
  }

  final _tints = <Color, TextPainter>{};
  final _maskId = Object();

  _TimedSelection _selection(_LyricGlyphSpan span) {
    final boxes = painter.getBoxesForSelection(
      TextSelection(baseOffset: span.start, extentOffset: span.end),
      boxHeightStyle: ui.BoxHeightStyle.max,
    );
    return _TimedSelection(
      span.word,
      span.start,
      span.end,
      boxes: boxes,
      width: boxes.fold(0.0, (sum, box) => sum + box.right - box.left),
    );
  }

  Future<ui.Image> _alphaMask(double scale) async {
    final glyphs = _layout(Colors.white);
    final size = glyphs.size;
    final recorder = ui.PictureRecorder();
    final canvas = Canvas(recorder)..scale(scale);
    glyphs.paint(canvas, Offset.zero);
    final picture = recorder.endRecording();
    glyphs.dispose();
    try {
      return await picture.toImage(
        math.max(1, (size.width * scale).ceil()),
        math.max(1, (size.height * scale).ceil()),
      );
    } finally {
      picture.dispose();
    }
  }

  late final TextStyle inkStyle = TextStyle(
    color: Colors.white,
    fontFamily: 'InterDisplay',
    fontSize: font,
    fontWeight: _macPlayer || useTimeline
        ? _macLyricWeight(voice?.macText ?? text)
        : role == 0
        ? FontWeight.w700
        : FontWeight.w600,
    height: !_macPlayer && useTimeline ? 1.2059624 : 1.206,
  );

  TextPainter _layout(Color tint) => TextPainter(
    text: TextSpan(
      text: displayText,
      style: inkStyle.copyWith(color: tint),
    ),
    textDirection: TextDirection.ltr,
    textAlign: alignment,
    textScaler: scaler,
    textWidthBasis: TextWidthBasis.parent,
  )..layout(minWidth: width, maxWidth: width);

  TextPainter tinted(Color tint) {
    if (tint == Colors.white) return painter;
    final cached = _tints[tint];
    if (cached != null) return cached;
    if (_tints.length == 4) _tints.remove(_tints.keys.first)?.dispose();
    return _tints[tint] = _layout(tint);
  }

  void releaseAtlases() {
    for (final band in _bands ?? const <_SweepBand>[]) {
      band.dispose();
    }
  }

  void releaseInk() {
    releaseAtlases();
    for (final tint in _tints.values) {
      tint.dispose();
    }
    _tints.clear();
  }

  void dispose() {
    releaseInk();
    painter.dispose();
  }
}

class _LyricSlot {
  _LyricSlot(
    this.line,
    this.top,
    this.width,
    this.font,
    this.padding,
    TextScaler scaler,
    bool translation,
    bool centered, {
    required _LyricGroupWidths? groupWidths,
    required double lineWidth,
    required this.portraitPhone,
    required this.leftAligned,
  }) {
    if (line.interlude) {
      height = math.max(52, font * 1.206 + padding * 2);
      return;
    }
    if (centered) {
      final contentWidth = math.max(1.0, lineWidth);
      for (final voice in [line, ...line.companions]) {
        final main = identical(voice, line);
        final size = main
            ? font
            : portraitPhone
            ? font * 22 / 34
            : font * 14 / 22;
        _LyricFragment add(String text, double size, int role) {
          final fragment = _LyricFragment(
            text,
            0,
            contentWidth,
            size,
            scaler,
            leftAligned ? TextAlign.left : TextAlign.center,
            role: role,
            voice: role < 2 ? voice : null,
            useTimeline: true,
            groupWidths: groupWidths,
          );
          fragments.add(fragment);
          return fragment;
        }

        vocals.add(
          _VocalLayout(
            add(voice.macText ?? voice.text, size, main ? 0 : 1),
            voice.roman.isEmpty
                ? null
                : add(
                    voice.roman,
                    portraitPhone ? size * .64 : size * 15 / 22,
                    3,
                  ),
            voice.translation.isEmpty
                ? null
                : add(
                    voice.translation,
                    portraitPhone ? size * .54 : size * 13 / 22,
                    2,
                  ),
            minTextHeight: leftAligned && main
                ? _landscapeRowMin - _landscapeRowGap
                : 0,
          ),
        );
      }
      return;
    }
    var y = padding;
    final alignment = line.trailing ? TextAlign.right : TextAlign.left;
    void add(String text, double size, int role, _Lyric? voice) {
      if (text.trim().isEmpty) return;
      final fragment = _LyricFragment(
        text,
        y,
        width,
        size,
        scaler,
        alignment,
        role: role,
        voice: voice,
      );
      fragments.add(fragment);
      y += fragment.painter.height + (role == 0 ? 3 : 2);
    }

    add(line.text, font, 0, line);
    for (final companion in line.companions) {
      add(companion.text, font * .64, 1, companion);
      add(companion.roman, font * .46, 2, null);
      if (translation) add(companion.translation, font * .46, 2, null);
    }
    add(line.roman, font * .52, 2, null);
    if (translation) add(line.translation, font * .52, 2, null);
    height = math.max(52, y + padding);
  }

  final _Lyric line;
  final double width, font, padding;
  final bool portraitPhone, leftAligned;
  double top;
  late double height;
  final vocals = <_VocalLayout>[];
  final focusFade = _LyricFade();
  final blurFade = _LyricFade();

  void reflow(double y, int position, double translation) {
    top = y;
    if (line.interlude) {
      final focus = _lyricEase.transform(
        ((position - line.start) / 100).clamp(0.0, 1.0),
      );
      height = font * (30 / 28 + 8.5 / 22 * 1.4 + 24 / 22 * focus);
      return;
    }
    // Keep the first line at its existing screen position. Split the native
    // gap across neighbouring slots so the translation toggle never shrinks it.
    final inset = padding * (1 - translation * (1 - .032 / .044));
    final leading = leftAligned ? math.min(inset, _landscapeRowGap) : inset;
    var cursor = leading;
    for (var i = 0; i < vocals.length; i++) {
      cursor += vocals[i].place(
        cursor,
        position,
        translation,
        i == 1 ? (portraitPhone ? 8 : font * 7.5 / 22) : 0,
      );
    }
    height = leftAligned
        ? cursor + (_landscapeRowGap - leading)
        : math.max(52, cursor + inset);
  }

  final fragments = <_LyricFragment>[];
  late final double hitInset = _hitInset();

  double _hitInset() {
    final ink = fragments.fold<double>(
      0,
      (w, f) => math.max(w, f.painter.maxIntrinsicWidth),
    );
    if (leftAligned) {
      final hitWidth = math.max(
        44.0,
        _phoneLandscapeLyricInset + ink * 1.05 + 14,
      );
      return math.max(0.0, width - hitWidth);
    }
    return math.max(0.0, (width - ink) / 2 - 14);
  }

  void dispose() {
    for (final fragment in fragments) {
      fragment.dispose();
    }
  }
}

class _LyricsPainter extends CustomPainter {
  _LyricsPainter(
    this.rows,
    this.anchor,
    this.browsing,
    this.palette, {
    required this.readTime,
    required this.hdr,
    required this.scale,
    required this.centered,
    required this.animateFocus,
    required this.timeline,
    required this.focusY,
    required this.entry,
    required this.selected,
    required Listenable repaint,
  }) : super(repaint: repaint);

  final List<(_LyricSlot, double, int)> rows;
  final int anchor;
  final bool browsing;
  final _CoverPalette palette;
  final (int, int, int) Function() readTime;
  final PipoHdrLyricsController? hdr;
  final double scale;
  final bool centered, animateFocus;
  final _LyricTimeline timeline;
  final double focusY, entry;
  final int selected;

  @override
  bool? hitTest(Offset position) => centered ? false : null;

  @override
  void paint(Canvas canvas, Size size) {
    // CustomPaint may draw outside a Stack even if its child boxes fit.
    // Clip before applying the edge fade, including partially visible rows.
    canvas.save();
    canvas.clipRect(Offset.zero & size, doAntiAlias: false);
    final (position, now, current) = readTime();
    final glyphs = hdr?.enabled == true ? <PipoHdrLyricGlyph>[] : null;
    for (final (slot, top, index) in rows) {
      final line = slot.line;
      if (centered) {
        if (entry < .999) {
          final delay = browsing
              ? 0.0
              : math.min(.32, (index - anchor).abs() * .035);
          if (entry <= delay) continue;
          final remaining = (1 - entry) / (1 - delay);
          final alpha = 1 - remaining * remaining * remaining;
          canvas.saveLayer(
            Rect.fromLTWH(0, top, slot.width, slot.height).inflate(12),
            Paint()..color = Colors.white.withValues(alpha: alpha),
          );
        }
        if (line.interlude) {
          _paintInterlude(canvas, slot, top, position);
        } else {
          _paintDesktopRow(
            canvas,
            slot,
            top,
            index,
            position,
            now,
            current == index,
            glyphs,
          );
        }
        if (entry < .999) canvas.restore();
        continue;
      }
      final focused = position >= line.start && position < line.end;
      final distance = (index - anchor).abs();
      if (line.interlude) {
        final fade = focused ? 1.0 : .25;
        final pulse = focused
            ? 1 + math.sin(now / 5000 * math.pi * 2) * .1
            : 1.0;
        const dotStart = 6.0;
        for (var i = 0; i < 3; i++) {
          final lit =
              focused &&
              position >= line.start + (line.end - line.start) * i / 3;
          canvas.drawCircle(
            Offset(dotStart + 14.0 * i, top + slot.height / 2),
            4.25 * pulse,
            Paint()
              ..color = palette.foreground.withValues(
                alpha: fade * (lit ? 1 : .30),
              ),
          );
        }
        continue;
      }

      final opacity = browsing
          ? .65
          : const [.58, .36, .28, .23, .19][math.min(4, distance)];
      for (final fragment in slot.fragments) {
        final voice = fragment.voice;
        final singing = voice == null
            ? focused
            : position >= voice.start && position < voice.end;
        final plainFocus = index == anchor && position >= line.start;
        final origin = Offset(0, top + fragment.dy);
        final normal = singing
            ? fragment.selections.isEmpty
                  ? palette.foreground
                  : palette.unsung
            : palette.foreground.withValues(
                alpha: plainFocus && fragment.selections.isEmpty ? .8 : opacity,
              );
        final tint = fragment.role == 2
            ? normal.withValues(alpha: normal.a * .7)
            : normal;
        fragment.tinted(tint).paint(canvas, origin);
        if (!singing) continue;
        final bounds = origin & fragment.painter.size;
        if (fragment.selections.isEmpty) {
          if (glyphs != null && fragment.role != 2) {
            glyphs.add(
              PipoHdrLyricGlyph(
                id: (fragment._maskId, scale),
                mask: () => fragment._alphaMask(scale),
                bounds: bounds,
                completed: [bounds],
                sweeps: const [],
              ),
            );
          }
          continue;
        }

        // Geometry follows TextPainter's real line breaks and bidi runs.
        // Each token keeps its own audio interval, including overlapping voices.
        final completed = Path();
        final sweeping = <(Rect, bool, double)>[];
        var hasCompleted = false;
        final completedRects = glyphs == null ? null : <Rect>[];
        final activeSweeps = glyphs == null ? null : <PipoHdrLyricSweep>[];
        for (final selection in fragment.selections) {
          final word = selection.word;
          if (position < word.start) continue;
          if (position >= word.end) {
            for (final box in selection.boxes) {
              final rect = box.toRect().shift(origin);
              completed.addRect(rect);
              completedRects?.add(rect);
              hasCompleted = true;
            }
            continue;
          }
          var remaining =
              selection.width *
              ((position - word.start) / math.max(1, word.end - word.start));
          for (final box in selection.boxes) {
            final rect = box.toRect().shift(origin);
            if (remaining >= rect.width) {
              completed.addRect(rect);
              completedRects?.add(rect);
              hasCompleted = true;
            } else if (remaining > 0) {
              sweeping.add((
                rect,
                box.direction == TextDirection.rtl,
                remaining,
              ));
            }
            remaining -= rect.width;
          }
        }
        final foreground = fragment.tinted(palette.foreground);
        if (hasCompleted) {
          canvas.save();
          canvas.clipPath(completed, doAntiAlias: false);
          foreground.paint(canvas, origin);
          canvas.restore();
        }

        for (final (rect, rtl, distance) in sweeping) {
          final edge = rtl ? rect.right - distance : rect.left + distance;
          final feather = math.min(7.0, rect.width * .35);
          activeSweeps?.add(
            PipoHdrLyricSweep(
              rect: rect,
              edge: edge,
              feather: feather,
              rtl: rtl,
            ),
          );
          canvas.save();
          canvas.clipRect(rect);
          canvas.saveLayer(rect, Paint());
          foreground.paint(canvas, origin);
          final start = Offset(edge + (rtl ? feather : -feather), rect.top);
          final end = Offset(edge + (rtl ? -feather : feather), rect.top);
          canvas.drawRect(
            rect,
            Paint()
              ..blendMode = BlendMode.dstIn
              ..shader = ui.Gradient.linear(start, end, [
                Colors.black,
                Colors.transparent,
              ]),
          );
          canvas.restore();
          canvas.restore();
        }
        if (glyphs != null && (hasCompleted || activeSweeps!.isNotEmpty)) {
          glyphs.add(
            PipoHdrLyricGlyph(
              id: (fragment._maskId, scale),
              mask: () => fragment._alphaMask(scale),
              bounds: bounds,
              completed: completedRects!,
              sweeps: activeSweeps!,
            ),
          );
        }
      }
    }
    canvas.restore();
    if (glyphs != null) hdr!.submit(glyphs);
  }

  @override
  bool shouldRepaint(_LyricsPainter oldDelegate) => true;
}
