part of '../browse.dart';

const desktopLibraryBackground = DesktopPalette.background;
const _shelfWhite = Color(0xfff7f7f8);

typedef _OpenRecord =
    void Function(_PlaylistGroup group, BuildContext origin, Color surface);

class _RecordShelf extends StatefulWidget {
  const _RecordShelf({
    super.key,
    required this.groups,
    required this.selected,
    required this.active,
    required this.playingKey,
    required this.arrival,
    required this.onSelect,
    required this.onPlay,
    required this.onOpen,
    this.onReturnSlot,
  });

  final List<_PlaylistGroup> groups;
  final String selected;
  final bool active;
  final String? playingKey;
  final Animation<double> arrival;
  final ValueChanged<String> onSelect;
  final ValueChanged<_PlaylistGroup> onPlay;
  final _OpenRecord onOpen;
  final void Function(String groupKey, BuildContext slot)? onReturnSlot;

  @override
  State<_RecordShelf> createState() => _RecordShelfState();
}

class _RecordShelfState extends State<_RecordShelf>
    with TickerProviderStateMixin {
  static const _windowStep = 3;
  static const _glide = Cubic(.34, 0, .22, 1);
  late final _turn = AnimationController(vsync: this, value: 1);
  late final _scroll = AnimationController.unbounded(vsync: this);
  late final _motion = Listenable.merge([_turn, _scroll]);
  Timer? _scrollEnd;
  double? _wheelTarget;
  final _focus = FocusNode(debugLabel: '歌单架');
  final _origin = GlobalKey();
  late final _returnSlot = GlobalKey();
  DiscScrollMotion? _touch;
  double _lastScroll = 0;

  void _sampleGlide() {
    final position = _scroll.value;
    if (_scroll.isAnimating) {
      _touch?.input(position - _lastScroll, _scroll.lastElapsedDuration);
    }
    _lastScroll = position;
  }

  final _spines = <int, Widget>{};
  double? _cachedWidth, _cachedSpine;
  late int _index = _selectionIndex();
  late bool _closed = widget.selected.isEmpty;
  late double _from = _index.toDouble();
  Map<int, double> _departures = const {};

  int _selectionIndex() {
    final index = widget.groups.indexWhere((g) => g.key == widget.selected);
    return index < 0 ? 0 : index;
  }

  // Position and cover widths follow the same eased time. The selected
  // jacket takes over the space released by the outgoing one.
  double get _progress =>
      (_closed || _from == _index ? _pageEase : _glide).transform(_turn.value);
  double get _position => _wheelTarget == null
      ? ui.lerpDouble(_from, _index, _progress)!
      : _scroll.value;
  int get _cursor => _wheelTarget == null ? _index : _scroll.value.round();
  double _amountAt(int i, double progress) =>
      (_departures[i] ?? 0) * (1 - progress) +
      (i == _index && !_closed ? progress : 0);

  @override
  void didUpdateWidget(covariant _RecordShelf oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (!identical(oldWidget.groups, widget.groups) ||
        oldWidget.playingKey != widget.playingKey) {
      _spines.clear();
    }
    if (widget.active && !oldWidget.active) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted && widget.active) _focus.requestFocus();
      });
    }
    final closed = widget.selected.isEmpty;
    final next = closed
        ? _index.clamp(0, widget.groups.length - 1)
        : _selectionIndex();
    if (next != _index ||
        closed != _closed ||
        oldWidget.groups.length != widget.groups.length) {
      _stopBrowsing();
      _departures = const {};
      _index = next;
      _from = next.toDouble();
      _closed = closed;
      _turn.value = 1;
    }
  }

  @override
  void dispose() {
    _scrollEnd?.cancel();
    _touch?.dispose();
    _scroll.dispose();
    _focus.dispose();
    _turn.dispose();
    super.dispose();
  }

  void _stopBrowsing() {
    _scrollEnd?.cancel();
    _scroll.stop();
    _touch?.stop();
    _wheelTarget = null;
  }

  void _browse(double delta, double pitch) {
    if (!widget.active || widget.groups.length < 2 || delta == 0) return;
    final reduce = MediaQuery.disableAnimationsOf(context);
    final max = widget.groups.length - 1.0;
    final target = ((_wheelTarget ?? _position) + delta / pitch).clamp(
      0.0,
      max,
    );
    _beginBrowse(target);
    if (reduce || delta.abs() < pitch * .28) {
      _scroll.value = target;
    } else {
      _scroll.animateTo(
        target,
        duration: const Duration(milliseconds: 125),
        curve: Curves.easeOutCubic,
      );
    }
    _scrollEnd = Timer(const Duration(milliseconds: 105), _snapBrowse);
  }

  void _beginBrowse(double target) {
    _scrollEnd?.cancel();
    if (_wheelTarget == null) {
      // Fold once. Wheel events steer a separate continuous coordinate, so
      // they never restart a flip or select every intermediate playlist.
      final at = _position;
      if (!_closed) _choose(_index, close: true);
      _scroll.value = at;
    }
    _wheelTarget = target;
  }

  void _scrub(double position) {
    if (!widget.active) return;
    _beginBrowse(position);
    _scroll.value = position;
  }

  void _snapBrowse() {
    if (!mounted || _wheelTarget == null) return;
    final snapped = _wheelTarget!.round().clamp(0, widget.groups.length - 1);
    setState(() => _index = snapped);
    _wheelTarget = snapped.toDouble();
    if (MediaQuery.disableAnimationsOf(context)) {
      _scroll.value = _wheelTarget!;
    } else {
      _scroll.animateTo(
        _wheelTarget!,
        duration: const Duration(milliseconds: 125),
        curve: Curves.easeOutCubic,
      );
    }
  }

  void _fling(double speed, double pitch) {
    if (_wheelTarget == null || !widget.active) return;
    final velocity = -speed / pitch;
    if (MediaQuery.disableAnimationsOf(context) || velocity.abs() < 2) {
      _snapBrowse();
      return;
    }
    final last = widget.groups.length - 1;
    final target = (_scroll.value + velocity * .16).round().clamp(0, last);
    final distance = (target - _scroll.value).abs();
    setState(() => _index = target);
    _wheelTarget = target.toDouble();
    _scroll.animateTo(
      _wheelTarget!,
      curve: Curves.decelerate,
      duration: Duration(
        milliseconds: (2000 * distance / velocity.abs())
            .clamp(110, 440)
            .round(),
      ),
    );
  }

  void _choose(int index, {bool close = false}) {
    if (!widget.active) return;
    _focus.requestFocus();
    final target = index.clamp(0, widget.groups.length - 1);
    if (_index == target && _closed == close) return;
    // Snapshot the visible covers before redirecting an unfinished turn.
    // Only a click allocates this map, never an animation frame.
    final progress = _progress;
    final visible = <int, double>{};
    for (final i in {..._departures.keys, _index}) {
      final amount = _amountAt(i, progress);
      if (amount > .0001) visible[i] = amount;
    }
    _from = _position;
    _stopBrowsing();
    _departures = visible;
    final distance = (_from - target).abs();
    setState(() {
      _index = target;
      _closed = close;
    });
    widget.onSelect(close ? '' : widget.groups[target].key);
    if (MediaQuery.disableAnimationsOf(context)) {
      _turn.value = 1;
    } else {
      _turn.duration = Duration(
        milliseconds: distance > .001
            ? 395 + math.min(205, (distance * 21).round())
            : close
            ? 275
            : 335,
      );
      _turn.forward(from: 0);
    }
  }

  void _openSelection() {
    if (!widget.active) return;
    if (_closed) {
      _choose(_cursor);
      return;
    }
    final cover = _origin.currentContext;
    if (!_turn.isCompleted || cover == null) return;
    final group = widget.groups[_index];
    if (cover.findAncestorWidgetOfExactType<_RecordJacket>()?.group.key !=
        group.key) {
      return;
    }
    widget.onOpen(
      group,
      cover,
      cover.findAncestorWidgetOfExactType<Material>()?.color ??
          desktopLibraryBackground,
    );
  }

  @override
  Widget build(BuildContext context) => CallbackShortcuts(
    bindings: {
      const SingleActivator(LogicalKeyboardKey.arrowLeft): () =>
          _choose(_cursor - 1),
      const SingleActivator(LogicalKeyboardKey.arrowRight): () =>
          _choose(_cursor + 1),
      const SingleActivator(LogicalKeyboardKey.enter): _openSelection,
    },
    child: Focus(
      focusNode: _focus,
      autofocus: true,
      child: LayoutBuilder(
        builder: (context, limits) {
          final width = limits.maxWidth;
          final phone = phoneLayout(context);
          final landscape = phone && phoneLandscape(context);
          final inline = landscape && width >= 336;
          // The normal strip fills its viewport. If a system overlay leaves
          // less than one case and its controls, keep both reachable.
          final height = landscape
              ? math.max(inline ? 124.0 : 166.0, limits.maxHeight)
              : limits.maxHeight;
          if (phone && _touch == null) {
            _touch = DiscScrollMotion();
            _scroll.addListener(_sampleGlide);
          }
          if (!widget.active && !_closed && widget.onReturnSlot != null) {
            final groupKey = widget.groups[_index].key;
            WidgetsBinding.instance.addPostFrameCallback((_) {
              if (!mounted ||
                  widget.active ||
                  _closed ||
                  widget.groups[_index].key != groupKey) {
                return;
              }
              final slot = _returnSlot.currentContext;
              if (slot != null) widget.onReturnSlot?.call(groupKey, slot);
            });
          }
          final compact = height < 460;
          if ((phone || isPadDevice) && height < 110) {
            return const SizedBox.shrink();
          }
          final rulerSpace = !inline && widget.groups.length > 1
              ? (compact ? 42.0 : 48.0)
              : 0.0;
          final caption = compact ? 53.0 : 72.0;
          final space = math.max(1.0, height - rulerSpace - caption);
          final bottom = math.min(
            math.min(space * .945, 600.0),
            width * (phone && !landscape ? .69 : .55) / _JewelCase.ratio,
          );
          final jacket = bottom * _JewelCase.ratio;
          final spine = landscape
              ? math.min(bottom * .24, (bottom * .095).clamp(23.0, 42.0))
              : phone
              ? (bottom * .105).clamp(23.0, 36.0)
              : (bottom * .084).clamp(32.0, 52.0);
          final pitch = spine + (spine * .136).clamp(3.5, 7.0);
          final items = widget.groups;
          // Flat spines keep their elements and decoded thumbnails in motion.
          if (_cachedWidth != jacket || _cachedSpine != spine) {
            _spines.clear();
            _cachedWidth = jacket;
            _cachedSpine = spine;
          }
          final label = _closed || !widget.active
              ? null
              : AnimatedBuilder(
                  animation: _turn,
                  child: _RecordCaption(
                    group: items[_index],
                    compact: compact,
                    playing: widget.playingKey == items[_index].key,
                    onOpen: _openSelection,
                    onPlay: () => widget.onPlay(items[_index]),
                    onClose: () => _choose(_index, close: true),
                  ),
                  builder: (_, child) => IgnorePointer(
                    ignoring: !_turn.isCompleted,
                    child: Opacity(
                      alwaysIncludeSemantics: true,
                      opacity: const Interval(
                        .50,
                        1,
                        curve: Curves.easeOut,
                      ).transform(_turn.value),
                      child: child,
                    ),
                  ),
                );
          late final ruler = DiscRuler(
            count: items.length,
            index: _index,
            readPosition: () => _position,
            motion: _motion,
            onSelect: _choose,
            onScrub: _scrub,
            onRelease: _snapBrowse,
          );
          final shelf = Listener(
            behavior: HitTestBehavior.opaque,
            onPointerSignal: (event) {
              if (event is! PointerScrollEvent ||
                  !widget.active ||
                  items.length < 2) {
                return;
              }
              final delta = event.scrollDelta;
              final amount = delta.dx.abs() > delta.dy.abs()
                  ? delta.dx
                  : delta.dy;
              GestureBinding.instance.pointerSignalResolver.register(
                event,
                (_) => _browse(amount, pitch),
              );
            },
            child: Column(
              children: [
                SizedBox(height: (space - bottom) * .51),
                SizedBox(
                  height: bottom,
                  child: AnimatedBuilder(
                    animation: _motion,
                    builder: (context, _) {
                      final progress = _progress;
                      final position = _position;
                      final gap = spine * .17;
                      final extra = jacket - spine + 2 * gap;

                      Widget jacketAt(int i, double fraction) {
                        final group = items[i];
                        return _RecordJacket(
                          group: group,
                          motion: _turn,
                          arrival: widget.arrival,
                          arrivalDistance: (i - _index).abs(),
                          size: jacket,
                          spine: spine,
                          amount: fraction,
                          playing: widget.playingKey == group.key,
                          origin: fraction == 1 && i == _index && !_closed
                              ? _origin
                              : null,
                          onActivate: () {
                            if (!_closed && i == _index) {
                              _openSelection();
                            } else {
                              _choose(i);
                            }
                          },
                        );
                      }

                      // Keep a small buffer around the viewport when jumping
                      // across a long collection via the ruler.
                      final capacity = math.min(
                        items.length,
                        (width / pitch).ceil() + 2 * _windowStep + 2,
                      );
                      final center =
                          (position / _windowStep).round() * _windowStep;
                      final first = (center - capacity ~/ 2).clamp(
                        0,
                        items.length - capacity,
                      );
                      final end = first + capacity;
                      _spines.removeWhere((i, _) => i < first || i >= end);
                      // Include covers outside the virtual window in the offset.
                      // The strip stays continuous even on long ruler jumps.
                      double expansion = _closed ? 0 : progress;
                      double before = _index < first ? expansion : 0;
                      for (final entry in _departures.entries) {
                        final amount = entry.value * (1 - progress);
                        expansion += amount;
                        if (entry.key < first) before += amount;
                      }
                      final total =
                          spine +
                          (items.length - 1) * pitch +
                          extra * expansion;
                      final start =
                          (width - spine - extra * expansion) / 2 -
                          position * pitch;
                      final row = <Widget>[];
                      for (var i = first; i < end; i++) {
                        final f = _amountAt(i, progress);
                        final x = start + i * pitch + before * extra + f * gap;
                        before += f;
                        final w = ui.lerpDouble(spine, jacket, f)!;
                        // Expanded covers can occupy half of the strip. Count
                        // that space, but don't decode and tint hidden spines.
                        // Two extra slots on each side keep scrolling warm.
                        if (x + w < -2 * pitch || x > width + 2 * pitch) {
                          continue;
                        }
                        row.add(
                          Positioned(
                            key: ValueKey(items[i].key),
                            left: x,
                            width: w,
                            bottom: _wheelTarget == null
                                ? 0
                                : bottom *
                                      .038 *
                                      (1 - f) *
                                      (1 - (i - position).abs()).clamp(
                                        0.0,
                                        1.0,
                                      ),
                            height: bottom * (.947 + .053 * f),
                            child: !widget.active && i == _index && !_closed
                                ? SizedBox.expand(key: _returnSlot)
                                : f == 0 && widget.arrival.isCompleted
                                ? _spines.putIfAbsent(i, () => jacketAt(i, 0))
                                : jacketAt(i, f),
                          ),
                        );
                      }
                      return _ShelfEdges(
                        left: start < 0,
                        right: start + total > width,
                        child: Semantics(
                          container: true,
                          explicitChildNodes: true,
                          child:
                              phone && !MediaQuery.disableAnimationsOf(context)
                              ? AnimatedBuilder(
                                  animation: Listenable.merge([
                                    _touch!,
                                    _touch!.strength,
                                  ]),
                                  child: Stack(children: row),
                                  builder: (_, strip) => ImageFiltered(
                                    enabled: _touch!.value,
                                    imageFilter: ui.ImageFilter.blur(
                                      sigmaX: _touch!.strength.value * 4.5,
                                      sigmaY: 0,
                                    ),
                                    child: strip,
                                  ),
                                )
                              : Stack(children: row),
                        ),
                      );
                    },
                  ),
                ),
                if (inline) ...[
                  const Spacer(),
                  SizedBox(
                    height: caption,
                    child: Padding(
                      padding: EdgeInsets.symmetric(horizontal: width * .03),
                      child: Row(
                        mainAxisAlignment: MainAxisAlignment.center,
                        children: [
                          SizedBox(
                            width: items.length == 1
                                ? math.min(width * .90, 360.0)
                                : (width * .45).clamp(200.0, 356.0),
                            child: label,
                          ),
                          if (items.length > 1) ...[
                            const SizedBox(width: 14),
                            Expanded(child: ruler),
                          ],
                        ],
                      ),
                    ),
                  ),
                ] else ...[
                  SizedBox(
                    height: caption,
                    width: phone
                        ? width * .83
                        : math.min(width, math.max(285.0, jacket * .89)),
                    child: label,
                  ),
                  if (phone) const Spacer(),
                  if (items.length > 1)
                    Padding(
                      padding: EdgeInsets.fromLTRB(
                        width * .03,
                        compact ? 1 : 6,
                        width * .03,
                        0,
                      ),
                      child: ruler,
                    ),
                ],
              ],
            ),
          );
          final strip = height > limits.maxHeight
              ? SingleChildScrollView(
                  child: SizedBox(height: height, child: shelf),
                )
              : shelf;
          if ((!phone && !isPadDevice) || items.length < 2) return strip;
          return GestureDetector(
            behavior: HitTestBehavior.opaque,
            supportedDevices: isPadDevice
                ? const {
                    ui.PointerDeviceKind.touch,
                    ui.PointerDeviceKind.stylus,
                  }
                : null,
            onHorizontalDragStart: (_) {
              if (widget.active) _scrub(_position);
            },
            onHorizontalDragUpdate: (event) {
              final next = (_position - event.delta.dx / pitch).clamp(
                0.0,
                items.length - 1.0,
              );
              if (!MediaQuery.disableAnimationsOf(context)) {
                _touch?.input(next - _position, event.sourceTimeStamp);
              }
              _scrub(next);
            },
            onHorizontalDragEnd: (event) =>
                _fling(event.primaryVelocity ?? 0, pitch),
            onHorizontalDragCancel: _snapBrowse,
            child: strip,
          );
        },
      ),
    ),
  );
}

// The pointer region stays in place when the artwork lifts. Hover has no
// selection callback and never changes the position of another jacket.
class _SpineLift extends StatefulWidget {
  const _SpineLift({
    required this.folded,
    required this.motion,
    required this.child,
  });

  final bool folded;
  final Animation<double> motion;
  final Widget child;

  @override
  State<_SpineLift> createState() => _SpineLiftState();
}

class _SpineLiftState extends State<_SpineLift> {
  bool _raised = false;

  void _enter(PointerEvent event) {
    if (!_raised &&
        widget.folded &&
        widget.motion.isCompleted &&
        event.buttons == 0) {
      setState(() => _raised = true);
    }
  }

  @override
  Widget build(BuildContext context) => MouseRegion(
    cursor: SystemMouseCursors.click,
    // Layout-driven enter events while scrolling are not mouse movement.
    onHover: _enter,
    onExit: (_) {
      if (_raised) setState(() => _raised = false);
    },
    child: TweenAnimationBuilder<double>(
      duration: MediaQuery.disableAnimationsOf(context)
          ? Duration.zero
          : const Duration(milliseconds: 145),
      curve: _pageEase,
      tween: Tween(end: _raised && widget.folded ? -.019 : 0.0),
      child: widget.child,
      builder: (_, y, child) => FractionalTranslation(
        translation: Offset(0, y),
        transformHitTests: false,
        child: child,
      ),
    ),
  );
}

class _RecordJacket extends StatelessWidget {
  const _RecordJacket({
    required this.group,
    required this.motion,
    required this.arrival,
    required this.arrivalDistance,
    required this.size,
    required this.spine,
    required this.amount,
    required this.playing,
    required this.origin,
    required this.onActivate,
  });

  final _PlaylistGroup group;
  final Animation<double> motion, arrival;
  final int arrivalDistance;
  final double size, spine, amount;
  final bool playing;
  final GlobalKey? origin;
  final VoidCallback onActivate;

  @override
  Widget build(BuildContext context) {
    final open = origin != null;
    final title = group.lead.name;
    // Keep one actionable node through the flip, outside the transforms and
    // opacity of the artwork. The surrounding stack clips offscreen cases.
    return Semantics(
      container: true,
      excludeSemantics: true,
      button: true,
      selected: open,
      label: open ? '打开$title' : '展开$title',
      value: [
        ...group.providers.toSet().map(_sourceName),
        if (!group.bound) '${group.lead.count} 首歌曲',
      ].join('，'),
      onTap: onActivate,
      child: _SleeveArrival(
        index: arrivalDistance,
        animation: arrival,
        travel: 38,
        child: RepaintBoundary(
          child: GestureDetector(
            behavior: HitTestBehavior.opaque,
            excludeFromSemantics: true,
            onTap: onActivate,
            child: _artwork(),
          ),
        ),
      ),
    );
  }

  Widget _artwork() {
    final f = amount;
    // Rotate two rigid planes about their shared edge. Reserve exactly the
    // width released by the other case, even when redirecting a turn.
    final width = ui.lerpDouble(spine, size, f)!;
    final side = spine * math.cos(f * math.pi / 2);
    final front = width - side;
    Matrix4 projection(double extent, double visible, double depth) =>
        Matrix4.identity()
          ..setEntry(0, 0, (visible / extent) * (1 + depth.abs()))
          ..setEntry(3, 0, depth / extent);
    return _SpineLift(
      folded: f == 0,
      motion: motion,
      child: _ArtworkTint(
        group.cover,
        desktopLibraryBackground,
        builder: (sample) {
          final surface = Color.lerp(desktopLibraryBackground, sample, .38)!;
          return Stack(
            fit: StackFit.expand,
            clipBehavior: Clip.none,
            children: [
              if (f < 1)
                Positioned(
                  left: side - spine,
                  width: spine,
                  top: 0,
                  bottom: 0,
                  child: Transform(
                    alignment: Alignment.centerRight,
                    transform: projection(spine, side, -.038 * f),
                    child: _caseSpine(sample),
                  ),
                ),
              if (f > 0)
                Positioned(
                  left: side,
                  width: size,
                  top: 0,
                  bottom: 0,
                  child: Transform(
                    alignment: Alignment.centerLeft,
                    transform: projection(
                      size,
                      front,
                      .33 * math.cos(f * math.pi / 2),
                    ),
                    child: Material(
                      color: surface,
                      borderRadius: BorderRadius.circular(size * .014),
                      child: _JewelCase(
                        key: origin,
                        cover: group.cover,
                        surface: surface,
                        width: size,
                        turn: f,
                      ),
                    ),
                  ),
                ),
            ],
          );
        },
      ),
    );
  }

  Widget _caseSpine(Color sample) {
    final paper = _spinePaper(sample, group.key);
    final color = paper.computeLuminance() > .235
        ? const Color(0xff19171a)
        : _shelfWhite;
    return _JewelCase(
      cover: group.cover,
      surface: paper,
      width: spine,
      spine: true,
      child: Padding(
        padding: EdgeInsets.symmetric(
          horizontal: spine * .14,
          vertical: spine * .42,
        ),
        child: Column(
          children: [
            FittedBox(
              fit: BoxFit.scaleDown,
              child: _sourceIcons(
                group.providers,
                color.withValues(alpha: .74),
                15,
              ),
            ),
            if (playing)
              Padding(
                padding: const EdgeInsets.only(top: 4),
                child: Icon(Icons.equalizer_rounded, color: color, size: 16),
              ),
            SizedBox(height: spine * .20),
            Expanded(
              flex: 73,
              child: _SpineTitle(group.lead.name, width: spine, color: color),
            ),
            const Spacer(flex: 27),
          ],
        ),
      ),
    );
  }
}

class _RecordCaption extends StatelessWidget {
  const _RecordCaption({
    required this.group,
    required this.compact,
    required this.playing,
    required this.onOpen,
    required this.onPlay,
    required this.onClose,
  });
  final _PlaylistGroup group;
  final bool playing, compact;
  final VoidCallback onOpen, onPlay, onClose;

  @override
  Widget build(BuildContext context) {
    final phone = phoneLayout(context);
    final landscape = phone && phoneLandscape(context);
    final title = group.lead.name;
    final button = landscape
        ? 42.0
        : compact
        ? 35.0
        : 43.0;
    final metadata = Column(
      mainAxisAlignment: MainAxisAlignment.center,
      crossAxisAlignment: phone && !landscape
          ? CrossAxisAlignment.start
          : CrossAxisAlignment.center,
      children: [
        Text(
          title,
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
          style: discSerif.copyWith(
            fontSize: compact ? 16 : 22,
            height: 1.15,
            fontWeight: FontWeight.w700,
            color: _shelfWhite,
          ),
        ),
        SizedBox(height: compact ? 2 : 4),
        _playlistMeta(group),
      ],
    );
    return Row(
      children: [
        if (!phone || landscape)
          SizedBox.square(
            dimension: button,
            child: _toolbarButton(
              Icons.keyboard_arrow_up_rounded,
              '收起$title',
              onClose,
              color: Colors.white70,
            ),
          ),
        Expanded(
          child: ExcludeSemantics(
            child: MouseRegion(
              cursor: SystemMouseCursors.click,
              child: GestureDetector(
                onTap: onOpen,
                behavior: HitTestBehavior.opaque,
                child: Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 8),
                  child: landscape
                      ? LayoutBuilder(
                          builder: (_, bounds) => FittedBox(
                            fit: BoxFit.scaleDown,
                            child: SizedBox(
                              width: bounds.maxWidth,
                              child: metadata,
                            ),
                          ),
                        )
                      : metadata,
                ),
              ),
            ),
          ),
        ),
        Semantics(
          container: true,
          excludeSemantics: true,
          button: true,
          label: playing ? '暂停$title' : '播放$title',
          onTap: onPlay,
          child: _playButton(
            onPlay,
            size: button,
            playing: playing,
            label: '播放$title',
          ),
        ),
      ],
    );
  }
}

class _ShelfEdges extends StatelessWidget {
  const _ShelfEdges({
    required this.left,
    required this.right,
    required this.child,
  });
  final bool left, right;
  final Widget child;
  static const _fade = LinearGradient(
    colors: [desktopLibraryBackground, Color(0x0012162e)],
  );

  @override
  Widget build(BuildContext context) => Stack(
    fit: StackFit.expand,
    children: [
      child,
      for (final trailing in [if (left) false, if (right) true])
        IgnorePointer(
          child: FractionallySizedBox(
            widthFactor: .075,
            alignment: trailing ? Alignment.centerRight : Alignment.centerLeft,
            child: RotatedBox(
              quarterTurns: trailing ? 2 : 0,
              child: const DecoratedBox(
                decoration: BoxDecoration(gradient: _fade),
              ),
            ),
          ),
        ),
    ],
  );
}

class DiscRuler extends StatelessWidget {
  const DiscRuler({
    super.key,
    this.onScrub,
    this.onRelease,
    this.label = '歌单位置',
    this.inkColor = _shelfWhite,
    required this.count,
    required this.index,
    required this.readPosition,
    required this.motion,
    required this.onSelect,
  });
  final String label;
  final Color inkColor;
  final int count, index;
  final ValueGetter<double> readPosition;
  final Listenable motion;
  final ValueChanged<int> onSelect;
  final ValueChanged<double>? onScrub;
  final VoidCallback? onRelease;

  @override
  Widget build(BuildContext context) => LayoutBuilder(
    builder: (context, layout) {
      double seek(Offset at) {
        final ratio = ((at.dx - 5) / math.max(1, layout.maxWidth - 10)).clamp(
          0.0,
          1.0,
        );
        return ratio * (count - 1);
      }

      return Semantics(
        container: true,
        label: label,
        slider: true,
        value: '${index + 1} / $count',
        increasedValue: index + 1 < count ? '${index + 2} / $count' : null,
        decreasedValue: index > 0 ? '$index / $count' : null,
        onIncrease: index + 1 < count ? () => onSelect(index + 1) : null,
        onDecrease: index > 0 ? () => onSelect(index - 1) : null,
        child: MouseRegion(
          cursor: SystemMouseCursors.click,
          child: GestureDetector(
            behavior: HitTestBehavior.opaque,
            onTapUp: (event) => onSelect(seek(event.localPosition).round()),
            onHorizontalDragStart: onScrub == null
                ? null
                : (event) => onScrub!(seek(event.localPosition)),
            onHorizontalDragUpdate: onScrub == null
                ? null
                : (event) => onScrub!(seek(event.localPosition)),
            onHorizontalDragEnd: onRelease == null ? null : (_) => onRelease!(),
            onHorizontalDragCancel: onRelease,
            child: RepaintBoundary(
              child: CustomPaint(
                size: Size(layout.maxWidth, 40),
                painter: _RulerMarks(readPosition, count - 1, motion, inkColor),
              ),
            ),
          ),
        ),
      );
    },
  );
}

class _RulerMarks extends CustomPainter {
  _RulerMarks(this.readPosition, this.last, Listenable motion, this.inkColor)
    : super(repaint: motion);
  final ValueGetter<double> readPosition;
  final int last;
  final Color inkColor;

  @override
  void paint(Canvas canvas, Size size) {
    final width = size.width - 10;
    final x = 5 + width * readPosition() / last;
    final steps = math.max(1, (width / 12).round());
    final paint = Paint()
      ..strokeCap = StrokeCap.round
      ..strokeWidth = 3;
    for (var i = 0; i <= steps; i++) {
      final dx = 5 + width * i / steps;
      final distance = (dx - x).abs();
      if (distance < 5.5) continue;
      final lift = math.exp(-distance * distance / 2350);
      paint.color = inkColor.withValues(alpha: .26 + lift * .12);
      canvas.drawLine(Offset(dx, 33), Offset(dx, 30 - lift * 15), paint);
    }
    paint.color = inkColor;
    canvas.drawLine(Offset(x, 33), Offset(x, 15), paint);
    canvas.drawPath(
      Path()
        ..moveTo(x - 5, 1)
        ..lineTo(x + 5, 1)
        ..lineTo(x, 7)
        ..close(),
      paint,
    );
  }

  @override
  bool shouldRepaint(_RulerMarks oldDelegate) =>
      inkColor != oldDelegate.inkColor ||
      last != oldDelegate.last ||
      readPosition != oldDelegate.readPosition;
}
