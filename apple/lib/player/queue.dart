part of '../player.dart';

const _queueSurface = Color(0xff0b1018);

// Local and room players both publish immutable queue snapshots. Keep the
// occurrence of each repeated song stable across shelf and list switches.
class _QueueSlots {
  _QueueSlots(this.tracks);
  final List<Track> tracks;
  final _keys = <(String, int)>[];
  final _repeats = <String, int>{};

  (String, int)? keyIfPresent(int index) =>
      index >= 0 && index < tracks.length ? keyAt(index) : null;

  // An immutable queue can grow during a flight. Identical entries keep
  // their occurrence numbers, including repeated songs in the prefix.
  bool appendsTo(_QueueSlots previous) {
    final before = previous.tracks;
    if (before.isEmpty || tracks.length <= before.length) return false;
    for (var i = 0; i < before.length; i++) {
      if (!identical(tracks[i], before[i])) return false;
    }
    return true;
  }

  // The index needs only visible rows. Keep occurrence numbering stable
  // across duplicates without scanning the entire tail on its first frame.
  (String, int) keyAt(int index) {
    while (_keys.length <= index) {
      final id = tracks[_keys.length].key;
      final occurrence = _repeats[id] ?? 0;
      _keys.add((id, occurrence));
      _repeats[id] = occurrence + 1;
      if (_keys.length == tracks.length) _repeats.clear();
    }
    return _keys[index];
  }

  List<(String, int)> get keys {
    if (_keys.length < tracks.length) keyAt(tracks.length - 1);
    return _keys;
  }
}

const _queueReveal = Interval(.04, .76, curve: Curves.easeInOut);

// Only the solid part of the full catalogue hides the lyric viewport. The
// disc, shared glass transport and translucent popups keep their own clocks.
class _QueueLyricCover extends StatefulWidget {
  const _QueueLyricCover({required this.motion, required this.child});
  final Animation<double>? motion;
  final Widget child;

  @override
  State<_QueueLyricCover> createState() => _QueueLyricCoverState();
}

class _QueueLyricCoverState extends State<_QueueLyricCover> {
  bool get _opaque => (widget.motion?.value ?? 0) >= _queueReveal.end;
  late bool _covered;

  @override
  void initState() {
    super.initState();
    _covered = _opaque;
    widget.motion?.addListener(_changed);
  }

  @override
  void didUpdateWidget(_QueueLyricCover oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.motion == widget.motion) return;
    oldWidget.motion?.removeListener(_changed);
    _covered = _opaque;
    widget.motion?.addListener(_changed);
  }

  void _changed() {
    final next = _opaque;
    if (_covered != next) setState(() => _covered = next);
  }

  @override
  void dispose() {
    widget.motion?.removeListener(_changed);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Visibility.maintain(
    visible: !_covered,
    child: TickerMode(enabled: !_covered, child: widget.child),
  );
}

class QueuePage extends StatefulWidget {
  const QueuePage(
    this.app, {
    super.key,
    this.heroTag,
    this.roomPlayback = false,
    this.overPlayer = false,
    this.lift,
  });
  final Animation<double>? lift;
  final Pipo app;
  final String? heroTag;
  final bool roomPlayback, overPlayer;

  static double popupTravel(BuildContext context) {
    final frame = _queueTransition(context)?.dockBounds;
    return frame == null
        ? MediaQuery.sizeOf(context).height
        : _phonePopupHeight(context, frame);
  }

  static GlobalKey? takeLiftedKey(BuildContext context) {
    final host = _queueTransition(context);
    final key = host?.liftedQueue;
    host?.liftedQueue = null;
    return key;
  }

  @override
  State<QueuePage> createState() => _QueuePageState();
}

// The catalogue fades continuously, but only its landing status changes
// hit testing. Follow the new route animation when a drag preview commits.
class _PhoneQueueGate extends StatusTransitionWidget {
  const _PhoneQueueGate({required super.animation, required this.child});
  final Widget child;

  @override
  Widget build(BuildContext context) => PlayerHighRefresh.wrap(
    AbsorbPointer(absorbing: !animation.isCompleted, child: child),
    // The first route frame can precede the Hero, notably while paused.
    enabled: !MediaQuery.disableAnimationsOf(context),
    motion: animation,
  );
}

class _QueuePageState extends State<QueuePage> {
  final _indexVisible = ValueNotifier(false);
  _DesktopQueueTransitionState? _playerHost;
  ModalRoute<dynamic>? _catalogueRoute;
  PhoneViewport? _viewport;

  // The same Navigator also handles back drags on pages above the catalogue.
  bool get _inFront =>
      _catalogueRoute?.isCurrent == true &&
      (_catalogueRoute?.secondaryAnimation?.isDismissed ?? true);

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final phone = phoneLayout(context);
    if (_overPlayer && !_joinedWindowsQueue && (phone || _macPlayer)) {
      _catalogueRoute = ModalRoute.of(context);
      // A retiring route can still receive inset changes after a quick reopen.
      // Only the newly mounted catalogue takes ownership of the buttons.
      if (_playerHost == null) {
        _playerHost = _queueTransition(context)!;
        _playerHost!.playerCatalogue = this;
      }
      return;
    }
    if (!phone && !isPadDevice) return;
    final viewport = phoneViewportOf(context);
    if (_viewport == viewport) return;
    _viewport = viewport;
    final host = _queueTransition(context)!;
    final old = host.dockBounds;
    // Layout the underlying footer first after rotation. The library detail
    // can have its tab row collapsed, so use the live dock as the anchor.
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || _viewport != viewport) return;
      host.measureDock();
      if (host.dockBounds != old) setState(() {});
    });
  }

  bool get _list => _indexVisible.value;
  // Keep the source geometry while the Navigator is already popping the route.
  late final bool _overPlayer = widget.overPlayer;
  bool get _joinedWindowsQueue =>
      _overPlayer && defaultTargetPlatform == TargetPlatform.windows;
  late final _playerShelf = GlobalKey<_QueueShelfState>();
  final _shelfKeys = FocusNode(debugLabel: 'Queue discs');
  final _indexKeys = FocusNode(debugLabel: 'Queue index');

  void _returnToPlayer([int? selection]) {
    if (widget.app.page != PageId.queue) return;
    final shelf = _playerShelf.currentState;
    if (shelf == null) return;
    if (_list) _showList(false);
    if (selection == null) {
      unawaited(shelf._collapseToPlayer());
    } else {
      unawaited(shelf._play(selection));
    }
  }

  void _returnToLyrics(bool focused) {
    final app = widget.app;
    if (app.page != PageId.queue) return;
    if (_list) _showList(false);
    _playerShelf.currentState?._collapseToPlayer(
      onCentered: () => _playerHost?._openQueuePlayer(app, lyrics: focused),
    );
  }

  void _showList(bool value) {
    if (_list == value) return;
    if (_macPlayer || phoneLayout(context)) {
      _indexVisible.value = value;
    } else {
      setState(() => _indexVisible.value = value);
    }
    if (!_macPlayer) return;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted &&
          _list == value &&
          ModalRoute.isCurrentOf(context) == true) {
        (value ? _indexKeys : _shelfKeys).requestFocus();
      }
    });
  }

  @override
  void dispose() {
    if (_playerHost?.playerCatalogue == this) {
      _playerHost?.playerCatalogue = null;
    }
    _indexVisible.dispose();
    _shelfKeys.dispose();
    _indexKeys.dispose();
    super.dispose();
  }

  late _QueueSlots _slots = _QueueSlots(widget.app.queue);

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: widget.app,
    builder: (context, _) => LayoutBuilder(
      builder: (context, box) {
        final tracks = widget.app.queue;
        if (!identical(_slots.tracks, tracks)) _slots = _QueueSlots(tracks);
        final shared = _macPlayer || phoneLayout(context);
        final fullQueue = shared && _overPlayer && !_joinedWindowsQueue;
        final shelf = _QueueShelf(
          key: fullQueue ? _playerShelf : const ValueKey('queue-shelf'),
          app: widget.app,
          slots: _slots,
          fullScreen: fullQueue,
          lift: widget.lift,
          heroTag: widget.heroTag,
          focusNode: _macPlayer ? _shelfKeys : null,
          onList: () => _showList(true),
          roomPlayback: widget.roomPlayback,
        );
        final list = _QueueList(
          key: const ValueKey('queue-list'),
          app: widget.app,
          slots: _slots,
          onShelf: () => _showList(false),
          onReturn: fullQueue ? _returnToPlayer : null,
          roomPlayback: widget.roomPlayback,
        );
        if (shared) {
          return HeroMode(
            enabled: fullQueue,
            child: ValueListenableBuilder(
              valueListenable: _indexVisible,
              builder: (_, _, _) {
                if (fullQueue) return _playerCatalogue(box, shelf, list);
                if (_macPlayer || widget.lift != null) {
                  return _expandedBar(box, shelf, list);
                }
                return ValueListenableBuilder(
                  valueListenable: Navigator.of(
                    context,
                  ).userGestureInProgressNotifier,
                  builder: (_, gesture, _) =>
                      _expandedBar(box, shelf, list, dragging: gesture),
                );
              },
            ),
          );
        }
        final full = box.maxWidth > box.maxHeight || box.maxWidth >= 680;
        final safe = MediaQuery.paddingOf(context);
        final contentHeight = _list
            ? math.min(620.0 + safe.bottom, box.maxHeight - safe.top)
            : math.min(
                box.maxHeight - safe.top,
                box.maxWidth * .56 + 168 + safe.bottom,
              );
        final panel = Material(
          color: _queueSurface,
          borderRadius: full
              ? null
              : const BorderRadius.vertical(top: Radius.circular(24)),
          clipBehavior: Clip.antiAlias,
          child: SafeArea(
            top: full,
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                if (!full)
                  Semantics(
                    button: true,
                    label: '收起播放队列',
                    child: GestureDetector(
                      behavior: HitTestBehavior.opaque,
                      onTap: widget.app.back,
                      onVerticalDragEnd: (details) {
                        if ((details.primaryVelocity ?? 0) > 200) {
                          widget.app.back();
                        }
                      },
                      child: SizedBox(
                        height: 24,
                        width: double.infinity,
                        child: Center(
                          child: Container(
                            width: 36,
                            height: 4,
                            decoration: BoxDecoration(
                              color: const Color(0xff626a77),
                              borderRadius: BorderRadius.circular(2),
                            ),
                          ),
                        ),
                      ),
                    ),
                  ),
                Expanded(
                  child: AnimatedSwitcher(
                    duration: const Duration(milliseconds: 220),
                    switchInCurve: flipCurve,
                    switchOutCurve: closeCurve,
                    child: _list ? list : shelf,
                  ),
                ),
              ],
            ),
          ),
        );
        return Stack(
          fit: StackFit.expand,
          children: [
            GestureDetector(
              onTap: widget.app.back,
              child: const ColoredBox(color: Color(0x9e070b12)),
            ),
            Align(
              alignment: Alignment.bottomCenter,
              child: SizedBox(
                width: full ? box.maxWidth : math.min(660, box.maxWidth),
                height: full ? box.maxHeight : math.max(0, contentHeight),
                child: panel,
              ),
            ),
          ],
        );
      },
    ),
  );

  // Keep the actual fan mounted under the index. Its focused disc is the
  // route Hero, so picking an index row also flies out of the disc rack.
  Widget _catalogueContents(
    _QueueShelf shelf,
    _QueueList list,
    double width,
    double height, {
    Widget? background,
  }) => Material(
    type: MaterialType.transparency,
    child: Stack(
      fit: StackFit.expand,
      children: [
        ?background,
        ExcludeFocus(
          excluding: _list,
          child: ExcludeSemantics(
            excluding: _list,
            child: IgnorePointer(
              ignoring: _list,
              child: TickerMode(enabled: !_list, child: shelf),
            ),
          ),
        ),
        if (_overPlayer && (isPadDevice || phoneLayout(context)))
          SafeArea(
            bottom: false,
            child: LayoutBuilder(
              builder: (_, bounds) =>
                  _queueIndex(list, bounds.maxWidth, bounds.maxHeight),
            ),
          )
        else
          _queueIndex(list, width, height),
      ],
    ),
  );

  Widget _playerCatalogue(
    BoxConstraints box,
    _QueueShelf shelf,
    _QueueList list,
  ) {
    final motion = widget.lift ?? ModalRoute.of(context)!.animation!;
    void close() {
      if (_list) {
        _showList(false);
      } else {
        _returnToPlayer();
      }
    }

    // Reserve the live transport's full extent, including the compact row.
    // Both the shelf and its index must leave that hit-test area untouched.
    final safe = isPadDevice ? MediaQuery.paddingOf(context) : EdgeInsets.zero;
    final stageHeight = _macPlayer
        ? _desktopTransportTop(context, box.biggest, safe)
        : box.maxHeight;
    final catalogue = PopScope<void>(
      canPop: !_macPlayer && !_list,
      onPopInvokedWithResult: (popped, _) {
        if (!popped && (_macPlayer || _list)) close();
      },
      child: CallbackShortcuts(
        bindings: {const SingleActivator(LogicalKeyboardKey.escape): close},
        child: !_macPlayer
            ? _PhoneQueueGate(
                animation: motion,
                child: _phoneQueue(shelf, list, motion),
              )
            : AnimatedBuilder(
                animation: motion,
                builder: (_, child) =>
                    AbsorbPointer(absorbing: !motion.isCompleted, child: child),
                child: FadeTransition(
                  opacity: motion.drive(CurveTween(curve: _queueReveal)),
                  child: _catalogueContents(
                    shelf,
                    list,
                    box.maxWidth,
                    stageHeight,
                  ),
                ),
              ),
      ),
    );
    if (!_macPlayer) return _phoneQueueLayer(box, catalogue);
    return Padding(
      padding: EdgeInsets.only(bottom: box.maxHeight - stageHeight),
      child: ClipRect(child: catalogue),
    );
  }

  Widget _expandedBar(
    BoxConstraints box,
    _QueueShelf shelf,
    _QueueList list, {
    bool dragging = false,
  }) {
    final phone = phoneLayout(context);
    final route = ModalRoute.of(context);
    final reveal =
        widget.lift ??
        (dragging
            ? route!.animation!
            : route!.animation!.drive(
                CurveTween(curve: const Cubic(.28, .04, .22, 1)),
              ));
    final measured = isPadDevice ? _queueTransition(context)?.dockBounds : null;
    final dock = phone
        ? _phoneDockFrame(box.biggest)
        : measured ??
              _playerDock(
                box.biggest,
                isPadDevice ? MediaQuery.paddingOf(context) : EdgeInsets.zero,
              );
    final joined = _joinedWindowsQueue;
    final width = joined ? box.maxWidth : dock.width;
    final bottom = box.maxHeight - dock.top;
    final height = phone
        ? _phonePopupHeight(context, dock)
        : math.min(
            math.max(1.0, box.maxHeight - bottom - 36),
            math.min((box.maxHeight * .52).clamp(240.0, 465.0), width * .62),
          );
    final panel = _catalogueContents(
      shelf,
      list,
      width,
      height,
      background: joined
          ? const DesktopGlass.queue(joined: true)
          : const DesktopGlass.queue(joined: false),
    );
    void collapse() => _list ? list.onShelf() : widget.app.back();
    return PopScope<void>(
      canPop: !_list,
      onPopInvokedWithResult: (popped, _) {
        if (!popped && _list) _showList(false);
      },
      child: CallbackShortcuts(
        bindings: {const SingleActivator(LogicalKeyboardKey.escape): collapse},
        child: Stack(
          fit: StackFit.expand,
          children: [
            Positioned.fill(
              bottom: bottom,
              child: FadeTransition(
                opacity: reveal,
                child: GestureDetector(
                  excludeFromSemantics: true,
                  onTap: collapse,
                  child: const ColoredBox(color: Color(0x36000000)),
                ),
              ),
            ),
            if (phone || isPadDevice)
              for (final area in [
                Rect.fromLTRB(0, dock.bottom, box.maxWidth, box.maxHeight),
                Rect.fromLTRB(0, dock.top, dock.left, dock.bottom),
                Rect.fromLTRB(dock.right, dock.top, box.maxWidth, dock.bottom),
              ])
                if (!area.isEmpty)
                  Positioned.fromRect(
                    rect: area,
                    child: GestureDetector(
                      behavior: HitTestBehavior.opaque,
                      excludeFromSemantics: true,
                      onTap: collapse,
                    ),
                  ),
            Positioned(
              left: joined ? 0 : dock.left,
              bottom: bottom,
              width: width,
              height: height,
              // Keep the hit area and the camera at their final size. The
              // moving panel is clipped exactly at the top of the transport.
              child: ClipRect(
                child: SlideTransition(
                  position: Tween<Offset>(
                    begin: const Offset(0, 1),
                    end: Offset.zero,
                  ).animate(reveal),
                  child: ClipRRect(
                    borderRadius: joined
                        ? BorderRadius.zero
                        : const BorderRadius.vertical(top: Radius.circular(19)),
                    child: panel,
                  ),
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _queueIndex(_QueueList list, double width, double available) {
    final count = _slots.tracks.length;
    final rows = count - widget.app.index.clamp(0, count);
    final landscape = phoneLandscape(context);
    final below = !landscape && width < 665;
    final padding = landscape ? 6.0 : 10.0;
    final height = math.min(
      (rows * discIndexRowExtent(context) + (landscape ? 54 : 70)).clamp(
        166.0,
        422.0,
      ),
      math.max(1.0, available - padding * 2),
    );
    final duration = MediaQuery.disableAnimationsOf(context)
        ? Duration.zero
        : const Duration(milliseconds: 280);
    return TweenAnimationBuilder<double>(
      duration: duration,
      tween: Tween(begin: 0, end: _list ? 1 : 0),
      curve: flipCurve,
      child: Focus(
        focusNode: _indexKeys,
        canRequestFocus: _list,
        autofocus: true,
        onKeyEvent: (_, event) {
          if (!_list ||
              event is! KeyDownEvent ||
              event.logicalKey != LogicalKeyboardKey.escape) {
            return KeyEventResult.ignored;
          }
          list.onShelf();
          return KeyEventResult.handled;
        },
        child: RepaintBoundary(
          child: SizedBox(
            width: DiscIndexSurface.widthFor(width),
            height: height,
            child: list,
          ),
        ),
      ),
      builder: (_, value, menu) {
        if (!_list && value == 0) return const SizedBox.shrink();
        return ExcludeSemantics(
          excluding: !_list,
          child: IgnorePointer(
            ignoring: !_list,
            child: Stack(
              fit: StackFit.expand,
              children: [
                GestureDetector(
                  onTap: list.onShelf,
                  excludeFromSemantics: true,
                  child: ColoredBox(
                    color: Colors.black.withValues(alpha: .35 * value),
                  ),
                ),
                Align(
                  alignment: below
                      ? Alignment.bottomCenter
                      : Alignment.topCenter,
                  child: Padding(
                    padding: EdgeInsets.all(padding),
                    child: FractionalTranslation(
                      translation: Offset(
                        0,
                        (1 - value) * (below ? .07 : -.07),
                      ),
                      child: Opacity(opacity: value, child: menu),
                    ),
                  ),
                ),
              ],
            ),
          ),
        );
      },
    );
  }
}

const _queueModes = [
  ('OrderOnce', '顺序播放', Icons.playlist_play_rounded),
  ('PlaylistLoop', '列表循环', Icons.repeat_rounded),
  ('SingleLoop', '单曲循环', Icons.repeat_one_rounded),
  ('ShufflePlay', '随机播放', Icons.shuffle_rounded),
  ('AiRadio', 'AI 续播', Icons.auto_awesome_rounded),
];

class _PlaybackMode extends StatelessWidget {
  const _PlaybackMode(this.app, {this.withLabel = false});
  final Pipo app;
  final bool withLabel;

  @override
  Widget build(BuildContext context) {
    final mode = app.playbackMode;
    final selected = _queueModes.indexWhere((option) => option.$1 == mode);
    final current = _queueModes[selected < 0 ? 1 : selected];
    void change() => unawaited(
      app.setPref(
        'playbackMode',
        _queueModes[(selected + 1) % _queueModes.length].$1,
      ),
    );
    return withLabel
        ? TextButton.icon(
            onPressed: change,
            icon: Icon(current.$3, size: 20),
            label: Text(current.$2),
            style: TextButton.styleFrom(foregroundColor: ink),
          )
        : _PlayerButton(
            current.$2,
            change,
            color: _macPlayer ? discInk : const Color(0xb8ffffff),
            size: _macPlayer ? 36 : 44,
            icon: current.$3,
            glyphSize: 23,
          );
  }
}

class _QueueList extends StatefulWidget {
  const _QueueList({
    super.key,
    required this.app,
    required this.slots,
    required this.onShelf,
    required this.roomPlayback,
    this.onReturn,
  });

  final Pipo app;
  final _QueueSlots slots;
  final VoidCallback onShelf;
  final void Function([int? selection])? onReturn;
  final bool roomPlayback;

  @override
  State<_QueueList> createState() => _QueueListState();
}

class _QueueListState extends State<_QueueList> {
  final _favoriteRequests = <String>{};

  Future<void> _favorite(Track track) async {
    if (!_favoriteRequests.add(track.key)) return;
    setState(() {});
    final app = widget.app;
    try {
      await app.like(track);
    } catch (error) {
      if (error is! Exception && error is! StateError) rethrow;
      app.report('无法更新「${track.title}」的喜欢状态');
    } finally {
      _favoriteRequests.remove(track.key);
      if (mounted) setState(() {});
    }
  }

  @override
  Widget build(BuildContext context) {
    final app = widget.app;
    final slots = widget.slots;
    final queue = slots.tracks;
    final first = (app.index + 1).clamp(0, queue.length);
    final count = queue.length - first;
    if (_macPlayer || phoneLayout(context)) return _desktopIndex(first, count);
    return Align(
      alignment: Alignment.topCenter,
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 760),
        child: ReorderableListView.builder(
          padding: const EdgeInsets.fromLTRB(22, 0, 22, 24),
          buildDefaultDragHandles: false,
          itemCount: count,
          header: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Expanded(
                    child: Text(
                      widget.roomPlayback ? '房间队列' : '播放队列',
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(color: ink, fontSize: 24),
                    ),
                  ),
                  _PlayerButton(
                    '切换到唱片架',
                    widget.onShelf,
                    color: ink,
                    icon: Icons.view_carousel_rounded,
                  ),
                  if (!widget.roomPlayback) _PlaybackMode(app, withLabel: true),
                  _PlayerButton(
                    '收起播放队列',
                    app.back,
                    color: ink,
                    glyph: _Glyph.down,
                  ),
                ],
              ),
              const Padding(
                padding: EdgeInsets.symmetric(vertical: 14),
                child: Text('正在播放', style: TextStyle(color: muted)),
              ),
              if (app.current case final track?)
                _row(track, current: true)
              else
                const Text('暂无正在播放的歌曲', style: TextStyle(color: muted)),
              const Padding(
                padding: EdgeInsets.symmetric(vertical: 18),
                child: Text('接下来', style: TextStyle(color: muted)),
              ),
            ],
          ),
          footer: count == 0
              ? Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    const Text('队列中没有更多歌曲', style: TextStyle(color: muted)),
                    if (queue.isEmpty)
                      const Center(
                        child: Padding(
                          padding: EdgeInsets.symmetric(vertical: 12),
                          child: DesktopArtwork(DesktopScene.empty, width: 160),
                        ),
                      ),
                  ],
                )
              : null,
          proxyDecorator: (child, index, animation) => Material(
            color: const Color(0xff243040),
            borderRadius: BorderRadius.circular(12),
            child: child,
          ),
          onReorder: (oldIndex, newIndex) =>
              app.reorder(first + oldIndex, first + newIndex),
          itemBuilder: (context, index) => KeyedSubtree(
            key: ValueKey(slots.keyAt(first + index)),
            child: _row(
              queue[first + index],
              position: first + index,
              drag: index,
              dragEnabled: count > 1,
            ),
          ),
        ),
      ),
    );
  }

  final _scroll = ScrollController();
  @override
  void dispose() {
    _scroll.dispose();
    super.dispose();
  }

  Widget _desktopIndex(int first, int count) {
    final app = widget.app;
    final slots = widget.slots;
    final rowHeight = discIndexRowExtent(context);
    return DiscIndexSurface(
      child: Column(
        children: [
          DiscIndexHeader(
            title: widget.roomPlayback ? '房间队列' : '播放队列',
            count: count + (app.current == null ? 0 : 1),
            compact: phoneLandscape(context),
            actions: [
              if (!widget.roomPlayback) _PlaybackMode(app),
              _PlayerButton(
                '切换到唱片架',
                widget.onShelf,
                color: discInk,
                icon: Icons.keyboard_arrow_down_rounded,
                size: 36,
              ),
              _PlayerButton(
                '收起播放队列',
                widget.onReturn ?? app.back,
                color: discInk,
                icon: Icons.close_rounded,
                size: 34,
                glyphSize: 18,
              ),
            ],
          ),
          Expanded(
            child: DiscIndexScroll(
              controller: _scroll,
              child: ReorderableListView.builder(
                scrollController: _scroll,
                padding: const EdgeInsets.fromLTRB(10, 2, 13, 10),
                buildDefaultDragHandles: false,
                itemCount: count,
                itemExtent: rowHeight,
                header: app.current == null
                    ? null
                    : _indexRow(app.current!, null, rowHeight),
                footer: count == 0
                    ? const Padding(
                        padding: EdgeInsets.all(8),
                        child: Text(
                          '队列中没有更多歌曲',
                          style: TextStyle(color: discInk, fontSize: 13),
                        ),
                      )
                    : null,
                proxyDecorator: (child, _, _) =>
                    Material(color: discPanel, elevation: 4, child: child),
                onReorder: (oldIndex, newIndex) =>
                    app.reorder(first + oldIndex, first + newIndex),
                itemBuilder: (_, i) => KeyedSubtree(
                  key: ValueKey(slots.keyAt(first + i)),
                  child: _indexRow(
                    slots.tracks[first + i],
                    first + i,
                    rowHeight,
                    drag: count > 1 ? i : null,
                  ),
                ),
              ),
            ),
          ),
        ],
      ),
    );
  }

  Widget _indexRow(Track track, int? position, double rowHeight, {int? drag}) {
    final app = widget.app;
    final liked = app.liked(track);
    return Builder(
      builder: (row) => SizedBox(
        height: rowHeight,
        child: DiscIndexRow(
          number: (position ?? app.index) + 1,
          track: track,
          selected: position == null,
          onTap: widget.onReturn != null
              ? () => widget.onReturn!(position ?? app.index)
              : position == null
              ? widget.onShelf
              : () {
                  final transfer = _queueTransition(context);
                  unawaited(
                    transfer == null
                        ? app.jump(position)
                        : transfer.play(
                            app,
                            position,
                            _queueOrigin(
                              row,
                              discIndexArtwork(position + 1, height: rowHeight),
                            ),
                          ),
                  );
                },
          actions: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              _PlayerButton(
                liked ? '取消喜欢${track.title}' : '喜欢${track.title}',
                _favoriteRequests.contains(track.key)
                    ? null
                    : () => unawaited(_favorite(track)),
                color: liked ? const Color(0xffff4d67) : Colors.white,
                glyph: _Glyph.heart,
                filled: liked,
                size: 29,
                glyphSize: 17,
              ),
              if (position == null)
                _playButton(app, Colors.white, size: 30, glyphSize: 17)
              else
                _PlayerButton(
                  '从播放队列移除${track.title}',
                  () => app.removeAt(position),
                  color: Colors.white,
                  icon: Icons.remove_circle_outline_rounded,
                  size: 29,
                  glyphSize: 17,
                ),
              if (drag != null)
                ReorderableDragStartListener(
                  index: drag,
                  child: Semantics(
                    label: '调整${track.title} 的顺序',
                    child: const SizedBox.square(
                      dimension: 29,
                      child: Icon(
                        Icons.drag_handle_rounded,
                        color: Colors.white,
                        size: 17,
                      ),
                    ),
                  ),
                ),
            ],
          ),
        ),
      ),
    );
  }

  Widget _row(
    Track track, {
    bool current = false,
    int? position,
    int? drag,
    bool dragEnabled = false,
  }) {
    final app = widget.app;
    final liked = app.liked(track);
    final title = track.title;
    const rowHeight = 64.0;
    final side = current ? 48.0 : 44.0;
    return Builder(
      builder: (rowContext) => SizedBox(
        height: rowHeight,
        child: Row(
          children: [
            Cover(track.cover, size: side, radius: 5),
            Expanded(
              child: InkWell(
                onTap: position == null
                    ? null
                    : () {
                        final transfer = _queueTransition(context);
                        unawaited(
                          transfer == null
                              ? app.jump(position)
                              : transfer.play(
                                  app,
                                  position,
                                  _queueOrigin(
                                    rowContext,
                                    Rect.fromLTWH(
                                      0,
                                      (rowHeight - side) / 2,
                                      side,
                                      side,
                                    ),
                                  ),
                                ),
                        );
                      },
                child: Padding(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 12,
                    vertical: 6,
                  ),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    mainAxisAlignment: MainAxisAlignment.center,
                    children: [
                      Text(
                        title,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(color: ink, fontSize: 15),
                      ),
                      const SizedBox(height: 3),
                      Text(
                        track.artist,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(color: muted, fontSize: 12),
                      ),
                    ],
                  ),
                ),
              ),
            ),
            _PlayerButton(
              liked ? '取消喜欢$title' : '喜欢$title',
              _favoriteRequests.contains(track.key)
                  ? null
                  : () => unawaited(_favorite(track)),
              glyph: _Glyph.heart,
              color: liked ? const Color(0xffff4d67) : muted,
              filled: liked,
            ),
            if (current)
              _playButton(app, mint)
            else if (position != null)
              _PlayerButton(
                '从播放队列移除$title',
                () => app.removeAt(position),
                color: muted,
                icon: Icons.remove_circle_outline_rounded,
                size: 40,
              ),
            if (drag != null && dragEnabled)
              ReorderableDragStartListener(
                index: drag,
                child: Semantics(
                  label: '调整$title 的顺序',
                  child: const SizedBox.square(
                    dimension: 32,
                    child: Icon(
                      Icons.drag_handle_rounded,
                      color: muted,
                      size: 20,
                    ),
                  ),
                ),
              ),
          ],
        ),
      ),
    );
  }
}
