part of '../player.dart';

class _QueueShelf extends StatefulWidget {
  const _QueueShelf({
    super.key,
    required this.app,
    required this.slots,
    required this.onList,
    required this.roomPlayback,
    this.fullScreen = false,
    this.lift,
    this.heroTag,
    this.focusNode,
  });

  final Pipo app;
  final _QueueSlots slots;
  final VoidCallback onList;
  final bool roomPlayback, fullScreen;
  final Animation<double>? lift;
  final String? heroTag;
  final FocusNode? focusNode;

  @override
  State<_QueueShelf> createState() => _QueueShelfState();
}

class _QueueShelfState extends State<_QueueShelf>
    with TickerProviderStateMixin {
  late int _previousPlayingIndex;
  late final AnimationController _position;
  late final AnimationController _opening;
  Animation<double>? _catalogueMotion;
  int? _openIndex, _centering;
  bool _dragging = false, _selecting = false;
  int _operation = 0;
  double get _step => math.max(1.0, _shelfEdge(_stageSize) * _shelfSpacing);
  double _rawPosition = 0, _dragWeight = 1;
  Size _stageSize = Size.zero;
  final _scene = _ShelfScene();
  final _rackKey = GlobalKey();
  DiscCatalogMotion? _catalog;
  bool get _fan => _macPlayer || phoneLayout(context);
  late final _menu = DiscMenuLayer(
    context,
    queue: !widget.fullScreen || _macPlayer,
  );
  Object? _sceneKey;
  (Size, int, int)? _textureWindow;
  int? _paintedFocus;
  final _texVersion = ValueNotifier<int>(0);
  final _labels = _ShelfLabels();
  late final _rackUpdates = Listenable.merge([
    _position,
    _opening,
    _texVersion,
  ]);
  Set<String> _wantedTextures = const {};
  final _textures = <String, _ShelfTexture>{};
  final _streams = <String, (ImageStream, ImageStreamListener)>{};
  Color _ambient = const Color(0xff243958);

  Pipo get _app => widget.app;
  int get _last => math.max(0, widget.slots.tracks.length - 1);
  int get _focus => _position.value.round().clamp(0, _last);
  bool get _transitioning =>
      _catalogueMotion != null && !_catalogueMotion!.isCompleted;

  @override
  void initState() {
    super.initState();
    _previousPlayingIndex = _app.index;
    final initial = _app.index.clamp(0, _last);
    final open = _app.current != null;
    _openIndex = open ? initial : null;
    _position = AnimationController.unbounded(
      vsync: this,
      value: initial.toDouble(),
    )..addListener(_updateFocus);
    _opening = AnimationController(vsync: this, value: open ? 1 : 0);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (_fan) {
      _catalog ??= DiscCatalogMotion(_position, () => _last);
      if (MediaQuery.disableAnimationsOf(context)) _catalog!.reset();
    }
    _bindMotion();
  }

  void _bindMotion() {
    final motion = widget.fullScreen || phoneLandscape(context)
        ? widget.lift ?? ModalRoute.of(context)?.animation
        : null;
    if (_catalogueMotion == motion) return;
    _catalogueMotion?.removeStatusListener(_motionStatus);
    _catalogueMotion = motion;
    _catalogueMotion?.addStatusListener(_motionStatus);
  }

  void _motionStatus(AnimationStatus status) {
    // Refresh hit testing and resting sway only at the route boundaries.
    if (mounted) setState(() {});
  }

  @override
  void didUpdateWidget(covariant _QueueShelf oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.lift != widget.lift ||
        oldWidget.fullScreen != widget.fullScreen) {
      _bindMotion();
    }
    final changed = !identical(oldWidget.slots, widget.slots);
    if (!changed && _previousPlayingIndex == _app.index) return;
    if (!changed) {
      final wasFollowing = _previousPlayingIndex == _focus;
      _previousPlayingIndex = _app.index;
      if (wasFollowing && _canFollow && _app.index >= 0) {
        unawaited(_center(_app.index));
      }
      return;
    }
    _textureWindow = null;
    if (_previousPlayingIndex == _app.index &&
        widget.slots.appendsTo(oldWidget.slots)) {
      return;
    }
    final previous = oldWidget.slots.keys;
    final wasEmpty = previous.isEmpty;
    final previousFocus = wasEmpty
        ? null
        : previous[_position.value.round().clamp(0, previous.length - 1)];
    final previousOpen = _openIndex == null
        ? null
        : previous.elementAtOrNull(_openIndex!);
    final previousPlaying = _previousPlayingIndex < 0
        ? null
        : previous.elementAtOrNull(_previousPlayingIndex);
    final next = widget.slots.keys;
    final keepsPrefix =
        next.length >= previous.length &&
        previous.indexed.every((item) => next[item.$1] == item.$2);
    if (wasEmpty && _app.current != null) {
      _openIndex = _app.index.clamp(0, _last);
      _opening.value = 1;
      _position.value = _openIndex!.toDouble();
    } else if (!keepsPrefix) {
      _position.stop();
      _dragging = false;
      _centering = null;
      final opened = next.indexOf(previousOpen ?? ('', -1));
      final focused = next.indexOf(previousFocus ?? ('', -1));
      final retained = opened >= 0
          ? opened
          : focused >= 0
          ? focused
          : _app.index;
      _openIndex = opened >= 0 ? opened : null;
      if (_openIndex == null) _opening.value = 0;
      _position.value = retained.clamp(0, _last).toDouble();
      _catalog?.reset();
    }
    final playing = widget.slots.keyIfPresent(_app.index);
    if (_canFollow &&
        previousFocus == previousPlaying &&
        playing != previousPlaying) {
      unawaited(_center(_app.index));
    }
    _previousPlayingIndex = _app.index;
  }

  bool get _canFollow =>
      !_menu.presenting &&
      !_selecting &&
      !_dragging &&
      _catalog?.value != true &&
      !_position.isAnimating &&
      (_fan || _opening.value == 0);

  void _updateFocus() {
    if (!mounted) return;
    if (_catalog != null) return;
    final index = _focus;
    final tint = !_dragging && !_position.isAnimating
        ? _textures[widget.slots.tracks.elementAtOrNull(index)?.cover]?.tint
        : null;
    if (_paintedFocus == index && (tint == null || _ambient == tint)) return;
    setState(() {
      _paintedFocus = index;
      if (tint != null) _ambient = tint;
    });
  }

  void _watchTextures(Size size, List<Track> list) {
    final edge = _shelfEdge(size);
    if (edge <= 0) return;
    final radius = (size.width / (2 * edge * _shelfSpacing)).ceil().clamp(
      5,
      22,
    );
    final center = _focus;
    final window = (size, center, list.length);
    if (_textureWindow == window) return;
    _textureWindow = window;
    final order = [
      if (list.isNotEmpty) center,
      for (var distance = 1; distance <= radius; distance++) ...[
        if (center - distance >= 0) center - distance,
        if (center + distance < list.length) center + distance,
      ],
    ];
    final requested = {
      for (final index in order)
        if (list[index].cover.isNotEmpty) list[index].cover,
    };
    if (requested.length == _wantedTextures.length &&
        requested.every(_wantedTextures.contains)) {
      return;
    }
    _wantedTextures = requested;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !identical(_wantedTextures, requested)) return;
      for (final url
          in _streams.keys.where((url) => !requested.contains(url)).toList()) {
        _dropTexture(url);
      }
      for (final url in requested) {
        if (_streams.containsKey(url)) continue;
        final stream = ResizeImage.resizeIfNeeded(
          512,
          null,
          coverProvider(url),
        ).resolve(createLocalImageConfiguration(context));
        final listener = ImageStreamListener((image, _) {
          if (!mounted || !_wantedTextures.contains(url)) {
            image.dispose();
            return;
          }
          _textures.remove(url)?.image.dispose();
          final texture = _ShelfTexture(image);
          _textures[url] = texture;
          _texVersion.value++;
          unawaited(_sampleTint(url, texture));
        }, onError: (_, _) {});
        _streams[url] = (stream, listener);
        stream.addListener(listener);
      }
    });
  }

  Future<void> _sampleTint(String url, _ShelfTexture texture) async {
    final sample = await _samplePlayerArtwork(url, texture.image.image);
    if (sample == null || !mounted || _textures[url] != texture) return;
    texture.tint = sample.shelfTint;
    _texVersion.value++;
    _updateFocus();
  }

  void _dropTexture(String url) {
    final stream = _streams.remove(url);
    if (stream != null) stream.$1.removeListener(stream.$2);
    _textures.remove(url)?.image.dispose();
  }

  @override
  void dispose() {
    _catalogueMotion?.removeStatusListener(_motionStatus);
    _catalog?.dispose();
    _menu.dispose();
    for (final url in _streams.keys.toList()) {
      _dropTexture(url);
    }
    _position.dispose();
    _opening.dispose();
    _texVersion.dispose();
    _labels.dispose();
    super.dispose();
  }

  void _closeSleeve() {
    _centering = null;
    if (MediaQuery.disableAnimationsOf(context)) {
      _opening.value = 0;
    } else {
      unawaited(
        _opening.animateBack(
          0,
          duration: const Duration(milliseconds: 360),
          curve: Curves.easeInOut,
        ),
      );
    }
  }

  Future<void> _center(
    int destination, {
    bool open = false,
    double? speed,
  }) async {
    if (_fan) open = true;
    final index = destination.clamp(0, _last);
    final target = index.toDouble();
    final operation = ++_operation;
    final key = widget.slots.keyIfPresent(index);
    if (key == null) return;
    if (!_fan && (!open || _openIndex != index)) _closeSleeve();
    _centering = open ? index : null;
    final distance = (target - _position.value).abs();
    final disabled = MediaQuery.disableAnimationsOf(context);
    try {
      if (disabled || distance < .001) {
        _position.value = target;
      } else if (_fan) {
        await DiscFan.centerOn(_position, index).orCancel;
      } else if (speed case final velocity?) {
        const spring = SpringDescription(
          mass: 1,
          stiffness: 260,
          damping: 32.25,
        );
        final limited = velocity.clamp(-distance * 12, distance * 12);
        await _position
            .animateWith(
              SpringSimulation(
                spring,
                _position.value,
                target,
                (target - _position.value) * limited > 0 ? limited : 0,
                tolerance: const Tolerance(distance: .005, velocity: .005),
              ),
            )
            .orCancel;
        _position.value = target;
      } else {
        final duration = open
            ? (320 + 55 * math.min(distance, 6)).round()
            : 600;
        await _position
            .animateTo(
              target,
              duration: Duration(milliseconds: duration),
              curve: open ? Curves.easeInOut : const Cubic(.18, .82, .22, 1),
            )
            .orCancel;
      }
      if (!mounted ||
          _operation != operation ||
          widget.slots.keyIfPresent(index) != key ||
          !open) {
        return;
      }
      _openIndex = index;
      if (!disabled && !_fan) {
        await _opening
            .animateTo(
              1,
              duration: const Duration(milliseconds: 360),
              curve: Curves.easeInOut,
            )
            .orCancel;
      } else {
        _opening.value = 1;
      }
      if (_operation == operation) _centering = null;
      _updateFocus();
    } on TickerCanceled {
      // A newer gesture took ownership of the rack.
      if (_operation == operation) _centering = null;
    }
  }

  void _dragStart() {
    if (_selecting) return;
    ++_operation;
    _position.stop();
    final position = _position.value;
    _rawPosition = position < 0
        ? 1 - math.exp(-position / .22)
        : position > _last
        ? _last + math.exp((position - _last) / .22) - 1
        : position;
    _dragging = true;
    _closeSleeve();
  }

  void _dragBy(double delta) {
    if (!_dragging) return;
    _dragWeight = 1 - (1 - .18) * _opening.value;
    _rawPosition -= delta * _dragWeight / _step;
    final next = _rawPosition;
    _position.value = next < 0
        ? -math.log(1 - next) * .22
        : next > _last
        ? _last + math.log(1 + next - _last) * .22
        : next;
  }

  void _dragEnd(double velocity) {
    if (!_dragging) return;
    _dragging = false;
    final speed = -velocity * _dragWeight / _step;
    final nearest = (_position.value + (speed * .12).clamp(-3.0, 3.0)).round();
    unawaited(_center(nearest, speed: speed));
  }

  void _tapAt(Offset point) {
    final index = _scene.hit(point);
    if (index != null) _selectOrPlay(index);
  }

  void _selectOrPlay(int index) {
    if (_selecting || _dragging) return;
    if (widget.fullScreen ||
        (_fan
            ? (_position.value - index).abs() < .04
            : _openIndex == index && _opening.value > .5) ||
        _centering == index) {
      unawaited(_play(index));
    } else {
      unawaited(_center(index, open: true));
    }
  }

  Future<void> _collapseToPlayer({VoidCallback? onCentered}) async {
    if (_selecting || _app.page != PageId.queue) return;
    if (_app.current == null || widget.slots.keyIfPresent(_app.index) == null) {
      _app.back();
      return;
    }
    // Browsing never changes playback. Bring the playing occurrence back
    // into the centre before popping, without toggling a paused track.
    setState(() => _selecting = true);
    try {
      await _center(_app.index);
      if (!mounted || _app.page != PageId.queue) return;
      // A natural track change can land during the short centring animation.
      if (_app.index >= 0 && _app.index <= _last) {
        _position.value = _app.index.toDouble();
      }
      await WidgetsBinding.instance.endOfFrame;
      if (mounted && _app.page == PageId.queue) {
        (onCentered ?? _app.back)();
      }
    } finally {
      if (mounted) setState(() => _selecting = false);
    }
  }

  Future<void> _play(int index, {bool togglePlaying = false}) async {
    if (_selecting || _transitioning) return;
    final app = _app;
    // The engine can publish a new queue one frame before the shelf rebuilds.
    if (!identical(widget.slots.tracks, app.queue)) return;
    final key = widget.slots.keyIfPresent(index);
    final identity = app.queueItemIdentity(index);
    if (key == null || identity == null) return;
    final landscape = phoneLandscape(context);
    bool stillSelected() =>
        mounted &&
        widget.slots.keyIfPresent(index) == key &&
        app.queueItemIdentity(index) == identity &&
        (!landscape ||
            (!_transitioning &&
                !_position.isAnimating &&
                (_position.value - index).abs() <= .001 &&
                ModalRoute.isCurrentOf(context) == true));
    if (togglePlaying && index == app.index && app.playing) {
      await app.setPlaying(false);
      return;
    }
    setState(() => _selecting = true);
    try {
      await _center(index, open: true);
      if (!mounted || !stillSelected()) return;
      final transfer = _queueTransition(context);
      if (transfer != null) {
        await WidgetsBinding.instance.endOfFrame;
        if (!stillSelected()) return;
        // A full-window queue has a real matching Hero in the player. Only
        // the compact panel needs a separate overlay above the navigator.
        await transfer.play(
          app,
          index,
          widget.fullScreen ? null : _queueOrigin(_rackKey.currentContext),
          fromDisc: true,
        );
        return;
      }
      if (index == app.index) {
        if (!app.playing) await app.setPlaying(true);
      } else {
        await app.jump(index);
      }
      if (stillSelected() &&
          app.page == PageId.queue &&
          app.index == index &&
          app.current?.key == key.$1) {
        app.back();
        app.go(PageId.player);
      }
    } finally {
      if (mounted) setState(() => _selecting = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final app = _app;
    final queue = widget.slots.tracks;
    final index = _focus;
    final track = queue.elementAtOrNull(index);
    final current = track != null && index == app.index;
    final stage = _fan
        ? _desktopShelf(queue)
        : AnimatedContainer(
            duration: const Duration(milliseconds: 600),
            decoration: BoxDecoration(
              gradient: LinearGradient(
                begin: Alignment.topCenter,
                end: Alignment.bottomCenter,
                colors: [
                  Color.lerp(const Color(0xff142138), _ambient, .45)!,
                  const Color(0xff0b111c),
                  const Color(0xff06080d),
                ],
              ),
            ),
            child: Column(
              children: [
                _header(),
                Expanded(
                  child: queue.isEmpty
                      ? const Center(
                          child: Text('播放队列为空', style: TextStyle(color: muted)),
                        )
                      : ListenableBuilder(
                          listenable: _rackUpdates,
                          builder: (context, _) => _rack(queue, _focus),
                        ),
                ),
                _footer(queue.length, index, track, current),
              ],
            ),
          );
    if (phoneLayout(context) && widget.fullScreen) {
      final index = context
          .findAncestorStateOfType<_QueuePageState>()!
          ._indexVisible;
      return ListenableBuilder(
        listenable: Listenable.merge([_catalog!.selection, index]),
        child: stage,
        builder: (_, child) {
          // The page also observes this pop and may already have hidden
          // the index by the time this callback runs. Consume it only once.
          final returnToTrack =
              !index.value && _catalog!.selection.value != _app.index;
          return PopScope<void>(
            canPop: !_selecting && !returnToTrack,
            onPopInvokedWithResult: (popped, _) {
              if (!popped && !_selecting && returnToTrack) {
                unawaited(_collapseToPlayer());
              }
            },
            child: child!,
          );
        },
      );
    }
    if (!_macPlayer || track == null) return stage;
    return CallbackShortcuts(
      bindings: {
        for (final key in [
          LogicalKeyboardKey.arrowUp,
          LogicalKeyboardKey.arrowLeft,
        ])
          SingleActivator(key): () {
            if (!_selecting && !_transitioning) {
              unawaited(_center((_centering ?? _focus) - 1));
            }
          },
        for (final key in [
          LogicalKeyboardKey.arrowDown,
          LogicalKeyboardKey.arrowRight,
        ])
          SingleActivator(key): () {
            if (!_selecting && !_transitioning) {
              unawaited(_center((_centering ?? _focus) + 1));
            }
          },
      },
      child: Focus(
        focusNode: widget.focusNode,
        autofocus: true,
        onKeyEvent: (node, event) {
          if (!node.hasPrimaryFocus ||
              event is! KeyDownEvent ||
              event.logicalKey != LogicalKeyboardKey.enter) {
            return KeyEventResult.ignored;
          }
          unawaited(_play(_focus));
          return KeyEventResult.handled;
        },
        child: stage,
      ),
    );
  }

  Future<void> _discActions(int index, {List<Track>? displayedQueue}) async {
    final phone = phoneLayout(context);
    if (_selecting || (phone && _transitioning)) return;
    final slots = widget.slots;
    if (displayedQueue != null && !identical(displayedQueue, slots.tracks)) {
      return;
    }
    final track = slots.tracks.elementAtOrNull(index);
    if (track == null) return;
    final playing = phone ? (_app.index, _app.current?.key) : null;
    final centered = _center(index);
    final operation = _operation;
    await centered;
    if (!mounted ||
        _selecting ||
        _focus != index ||
        !identical(widget.slots, slots) ||
        (displayedQueue != null && !identical(_app.queue, displayedQueue)) ||
        (phone &&
            (_transitioning ||
                _operation != operation ||
                _position.isAnimating ||
                (_position.value - index).abs() > .001 ||
                playing != (_app.index, _app.current?.key) ||
                !identical(_app.queue, slots.tracks))) ||
        ModalRoute.isCurrentOf(context) != true) {
      return;
    }
    await showQueueDiscActions(
      context,
      _app,
      track,
      rim: _menu,
      remove: index <= _app.index
          ? null
          : () {
              // A queue can advance or be edited while the menu is open. Never
              // remove a different occurrence, or interrupt a newly current song.
              if (!mounted ||
                  index <= _app.index ||
                  !identical(_app.queue, slots.tracks)) {
                return;
              }
              _app.removeAt(index);
            },
    );
  }

  Widget _desktopShelf(List<Track> queue) {
    final catalog = _catalog!;
    final full = widget.fullScreen;
    final phone = phoneLayout(context);
    final wideQueue = full && phoneLandscape(context);
    final leadingSize = wideQueue ? 44.0 : 36.0;
    final overlayInsets = !full
        ? EdgeInsets.zero
        : phone
        ? MediaQuery.paddingOf(context).copyWith(bottom: 0) +
              (wideQueue
                  ? const EdgeInsets.symmetric(horizontal: 14)
                  : EdgeInsets.zero)
        : (isPadDevice
                  ? MediaQuery.paddingOf(context).copyWith(bottom: 0)
                  : EdgeInsets.zero) +
              const EdgeInsets.only(top: desktopTitleInset, bottom: 10);
    final motion = full ? _catalogueMotion : null;
    final locked = _selecting || _transitioning;
    Widget reveal(Widget child, double start, double end) {
      if (motion == null) return child;
      return FadeTransition(
        opacity: motion.drive(
          CurveTween(curve: Interval(start, end, curve: Curves.easeInOut)),
        ),
        child: child,
      );
    }

    final cover = _app.artworkTrack?.cover ?? '';
    Color surfaceOf(BuildContext context) =>
        context
            .dependOnInheritedWidgetOfExactType<_AlbumGlassTone>()
            ?.tone
            .surface ??
        discStock;
    void choose(int target) {
      if (!locked) unawaited(_center(target));
    }

    Widget fitRack(WidgetBuilder buildFan) {
      if (!phone) return buildFan(context);
      // Only the fast-scroll prints use the glass colour inside DiscFan.
      // While locked they cannot be baked or shown. Keep the rack across
      // tint ticks, then read the live colour again as soon as it unlocks.
      Widget? lockedFan;
      final fan = Builder(
        builder: (context) =>
            locked ? lockedFan ??= buildFan(context) : buildFan(context),
      );
      return LayoutBuilder(
        builder: (context, bounds) {
          final inset = _phoneRackInsets(context, bounds.biggest, full: full);
          return Padding(padding: inset, child: fan);
        },
      );
    }

    // The fan, camera cutout and transport corners share one background.
    Widget backdrop(Widget child) {
      if (!phone || !full) return child;
      final view = MediaQuery.sizeOf(context);
      return OverflowBox(
        alignment: Alignment.topLeft,
        minWidth: view.width,
        maxWidth: view.width,
        minHeight: view.height,
        maxHeight: view.height,
        child: child,
      );
    }

    return Stack(
      fit: StackFit.expand,
      clipBehavior: phone && full ? Clip.none : Clip.hardEdge,
      children: [
        if (full && queue.isEmpty) backdrop(const ColoredBox(color: discStock)),
        if (queue.isEmpty)
          const Center(
            child: Text('播放队列为空', style: TextStyle(color: discInk)),
          )
        else ...[
          ValueListenableBuilder<int>(
            valueListenable: catalog.artwork,
            builder: (background, index, _) {
              final track = queue.elementAtOrNull(index);
              return backdrop(
                DiscCatalogBackground(
                  cover: (phone || cover.isEmpty)
                      ? track?.cover ?? cover
                      : cover,
                  track: track,
                  surface: surfaceOf(phone ? background : context),
                  stock: full ? discStock : Colors.transparent,
                ),
              );
            },
          ),
          reveal(
            ValueListenableBuilder<int>(
              valueListenable: catalog.selection,
              builder: (_, index, child) => Semantics(
                container: true,
                label: '3D唱片架',
                value: '第${index + 1}张，共${queue.length}张',
                customSemanticsActions: {
                  if (index > 0)
                    const CustomSemanticsAction(label: '上一张'): () =>
                        _center(_focus - 1),
                  if (index < _last)
                    const CustomSemanticsAction(label: '下一张'): () =>
                        _center(_focus + 1),
                  const CustomSemanticsAction(label: '播放这首歌'): () =>
                      _play(_focus),
                },
                child: child,
              ),
              child: fitRack(
                (context) => DiscFan(
                  menu: _menu,
                  rushing: catalog,
                  tracks: queue,
                  // Even at full lift, the preview cannot scroll until the
                  // route takes over. A portrait dock can scroll as it opens.
                  paletteMotion: phone && widget.lift != null
                      ? kAlwaysDismissedAnimation
                      : phone && !full && !phoneLandscape(context)
                      ? ModalRoute.of(context)?.animation
                      : null,
                  focusKey: full ? null : _rackKey,
                  focusHeroTag: full ? (track) => 'mini:${track.key}' : null,
                  surface: surfaceOf(context),
                  busy: locked,
                  departure: full
                      ? (widget.lift != null
                            ? _queueTransition(context)?.previewing
                            : null)
                      : _queueTransition(context)?._moving,
                  onTap: _selectOrPlay,
                  onMore: _discActions,
                  onSettle: choose,
                ),
              ),
            ),
            .63,
            1,
          ),
        ],
        reveal(
          Padding(
            padding: overlayInsets,
            child: ValueListenableBuilder<int>(
              valueListenable: catalog.selection,
              builder: (_, index, _) {
                final track = queue.elementAtOrNull(index);
                final current = track != null && index == _app.index;
                return DiscCatalogOverlay(
                  track: track,
                  landscapeQueueLeadingWidth: wideQueue ? leadingSize : null,
                  motion: catalog,
                  name: widget.roomPlayback ? '房间队列' : '播放队列',
                  index: index,
                  length: queue.length,
                  providers: [if (track != null) track.provider],
                  onChoose: choose,
                  onIndex: locked ? null : widget.onList,
                  onMore: full && !locked && track != null
                      ? (_) => _discActions(index, displayedQueue: queue)
                      : null,
                  beforeIndex: [
                    _PlayerButton(
                      '收起播放队列',
                      full ? _collapseToPlayer : _app.back,
                      color: discInk,
                      glyph: full ? _Glyph.down : null,
                      icon: full ? null : Icons.keyboard_arrow_down_rounded,
                      size: leadingSize,
                      glyphSize: 24,
                    ),
                    if (current || track == null)
                      const SizedBox(width: 36)
                    else
                      _PlayerButton(
                        '播放',
                        _selecting ? null : () => unawaited(_play(_focus)),
                        color: discInk,
                        glyph: _Glyph.play,
                        size: 36,
                        glyphSize: 22,
                        loading: _selecting,
                      ),
                  ],
                  afterIndex: widget.roomPlayback ? null : _PlaybackMode(_app),
                );
              },
            ),
          ),
          .34,
          .84,
        ),
      ],
    );
  }

  Widget _header() => Padding(
    padding: const EdgeInsets.symmetric(horizontal: 8),
    child: Row(
      children: [
        _PlayerButton(
          '收起播放队列',
          _app.back,
          color: const Color(0xd1ffffff),
          glyph: _Glyph.down,
        ),
        Expanded(
          child: Text(
            widget.roomPlayback ? '房间队列' : '播放队列',
            style: const TextStyle(color: Color(0xb3ffffff), fontSize: 14),
          ),
        ),
        _PlayerButton(
          '切换到列表',
          _selecting ? null : widget.onList,
          color: const Color(0xd1ffffff),
          glyph: _Glyph.queue,
        ),
      ],
    ),
  );

  Widget _footer(int length, int index, Track? focused, bool current) {
    final action = _PlayerButton(
      current && _app.playing ? '暂停' : '播放',
      focused == null || _selecting
          ? null
          : () => unawaited(_play(index, togglePlaying: true)),
      color: Colors.white,
      glyph: current && _app.playing ? _Glyph.pause : _Glyph.play,
      size: 48,
      glyphSize: 28,
      loading: _selecting || current && _app.loading,
    );
    final count = length == 0 ? '0 / 0' : '${index + 1} / $length';
    return Padding(
      padding: const EdgeInsets.fromLTRB(22, 4, 22, 8),
      child: Column(
        children: [
          Text(
            focused?.title ?? '暂无歌曲',
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: const TextStyle(
              color: Colors.white,
              fontSize: 19,
              fontWeight: FontWeight.w500,
            ),
          ),
          if (focused?.artist.isNotEmpty == true)
            Text(
              focused!.artist,
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: const TextStyle(color: Color(0x91ffffff), fontSize: 13),
            ),
          Row(
            children: [
              Expanded(
                child: Align(
                  alignment: AlignmentDirectional.centerStart,
                  child: widget.roomPlayback ? null : _PlaybackMode(_app),
                ),
              ),
              action,
              Expanded(
                child: Text(
                  count,
                  textAlign: TextAlign.end,
                  style: const TextStyle(
                    color: Color(0x73ffffff),
                    fontSize: 12,
                  ),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }

  Widget _rack(List<Track> queue, int index) => LayoutBuilder(
    builder: (context, constraints) {
      if (constraints.maxWidth <= 0 || constraints.maxHeight <= 0) {
        return const SizedBox.shrink();
      }
      final size = constraints.biggest;
      _stageSize = size;
      _watchTextures(size, queue);
      final viewport = MediaQuery.sizeOf(context);
      final landscape =
          viewport.width > viewport.height || viewport.width >= 680;
      final sceneKey = (
        size,
        queue.length,
        _position.value,
        _openIndex,
        _opening.value,
        landscape,
      );
      if (sceneKey != _sceneKey) {
        _sceneKey = sceneKey;
        _scene.project(
          size,
          queue.length,
          _position.value,
          _openIndex,
          _opening.value,
          landscape,
        );
      }
      final flying = _scene.faces
          .where(
            (face) =>
                face.index == _app.index &&
                face.surface == _ShelfSurface.front &&
                face.opening > .5 &&
                queue[face.index].cover.isNotEmpty,
          )
          .firstOrNull;
      final number = index + 1;
      final total = queue.length;
      return Semantics(
        label: '3D唱片架',
        value: '第$number张，共$total张',
        customSemanticsActions: {
          if (index > 0)
            const CustomSemanticsAction(label: '上一张'): () =>
                unawaited(_center(index - 1)),
          if (index + 1 < queue.length)
            const CustomSemanticsAction(label: '下一张'): () =>
                unawaited(_center(index + 1)),
          const CustomSemanticsAction(label: '展开这张唱片'): () =>
              unawaited(_center(index, open: true)),
          const CustomSemanticsAction(label: '播放这首歌'): () =>
              unawaited(_play(index)),
        },
        child: Listener(
          onPointerSignal: (event) {
            if (event is! PointerScrollEvent || _selecting) return;
            final delta = event.scrollDelta.dx == 0
                ? event.scrollDelta.dy
                : event.scrollDelta.dx;
            if (delta.abs() < 8) return;
            GestureBinding.instance.pointerSignalResolver.register(event, (_) {
              unawaited(_center(index + delta.sign.toInt()));
            });
          },
          child: MediaQuery(
            data: MediaQuery.of(context).copyWith(
              gestureSettings: const DeviceGestureSettings(touchSlop: 10),
            ),
            child: GestureDetector(
              behavior: HitTestBehavior.opaque,
              onTapUp: (detail) => _tapAt(detail.localPosition),
              onHorizontalDragStart: (_) => _dragStart(),
              onHorizontalDragUpdate: (detail) => _dragBy(detail.delta.dx),
              onHorizontalDragEnd: (detail) =>
                  _dragEnd(detail.primaryVelocity ?? 0),
              onHorizontalDragCancel: () => _dragEnd(0),
              child: Stack(
                fit: StackFit.expand,
                clipBehavior: Clip.hardEdge,
                children: [
                  CustomPaint(
                    painter: _ShelfPainter(
                      _scene.faces,
                      queue,
                      _textures,
                      _labels,
                      flying,
                      _shelfEdge(size),
                    ),
                  ),
                  if (flying != null) _sharedFace(flying, queue[flying.index]),
                ],
              ),
            ),
          ),
        ),
      );
    },
  );

  Widget _sharedFace(_ShelfFace face, Track track) {
    final bounds = face.bounds;
    final key = track.key;
    return Positioned.fromRect(
      rect: bounds,
      child: Hero(
        tag: widget.heroTag ?? 'cover:$key',
        child: _ShelfCover(face, track.cover),
      ),
    );
  }
}

// The phone queue keeps its original projected Hero face.
class _ShelfCover extends StatelessWidget {
  const _ShelfCover(this.face, this.source);

  final _ShelfFace face;
  final String source;

  @override
  Widget build(BuildContext context) {
    return OverflowBox(
      alignment: Alignment.topLeft,
      minWidth: 256,
      maxWidth: 256,
      minHeight: 256,
      maxHeight: 256,
      child: Transform(
        transform: _shelfTransform(
          face.corners,
          256,
          256,
          origin: face.bounds.topLeft,
        ),
        transformHitTests: false,
        child: Cover(source, size: 256),
      ),
    );
  }
}
