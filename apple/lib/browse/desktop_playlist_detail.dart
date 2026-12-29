part of '../browse.dart';

class _DesktopPlaylist extends StatefulWidget {
  const _DesktopPlaylist({
    required this.app,
    required this.group,
    required this.cover,
    required this.surface,
    required this.origin,
    required this.motion,
    required this.tracks,
    required this.loading,
    required this.count,
    required this.notice,
    required this.actions,
    required this.onClose,
    required this.onMore,
  });
  final Pipo app;
  final _PlaylistGroup? group;
  final String cover, count;
  final Color surface;
  final Rect? origin;
  final Animation<double> motion;
  final List<Track> tracks;
  final bool loading;
  final Widget? notice;
  final Widget actions;
  final VoidCallback onClose;
  final void Function(Track, DiscMenuLayer) onMore;

  @override
  State<_DesktopPlaylist> createState() => _DesktopPlaylistState();
}

class _DesktopPlaylistState extends State<_DesktopPlaylist>
    with TickerProviderStateMixin {
  late final _position = AnimationController.unbounded(vsync: this)
    ..addListener(_updateFocus);
  late final _arrival = AnimationController(vsync: this);
  late final _launch = AnimationController(vsync: this, value: 1);
  late final _menu = DiscMenuLayer(context);
  final _selection = ValueNotifier<int>(0);
  final _tintSelection = ValueNotifier<int>(0);
  late final _rushing = DiscScrollMotion()..addListener(_syncFocus);
  final _focusClock = Stopwatch()..start();
  Timer? _tintDelay;
  int _index = 0;
  int _lastCrossing = 0;
  int _lastLabel = 0;
  bool _rapid = false;
  int? _target;
  String? _request;
  bool _started = false;
  bool _reduce = false;
  // animateTo(.45) reports completed while a slow request is still pending.
  // Only the end of the full reveal makes the stack interactive.
  bool get _revealed => _arrival.value >= _arrival.upperBound;
  int get _last => math.max(0, widget.tracks.length - 1);

  @override
  void initState() {
    super.initState();
    widget.motion.addStatusListener(_motionStatus);
    _arrival.addStatusListener((status) {
      if (status == AnimationStatus.completed && _revealed && mounted) {
        setState(() {});
      }
    });
  }

  void _motionStatus(AnimationStatus status) {
    if (status == AnimationStatus.completed) _reveal();
    if (status == AnimationStatus.reverse) {
      _rushing.stop();
      _arrival.stop();
    }
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _reduce = MediaQuery.disableAnimationsOf(context);
    if (_reduce) _rushing.stop();
    if (!_started || _reduce) {
      _started = true;
      _reveal();
    }
  }

  void _reveal() {
    if (_reduce) {
      _arrival.value = 1;
      return;
    }
    if (!widget.motion.isCompleted || _revealed) return;
    // Begin the counter only after the stack has cleared the case. Waiting
    // for data may prolong the count, never the stagger between records.
    if (widget.loading) {
      _arrival.animateTo(
        .45,
        duration: const Duration(milliseconds: 2200),
        curve: Curves.easeOut,
      );
    } else {
      _arrival.animateTo(
        1,
        duration: Duration(milliseconds: (1200 * (1 - _arrival.value)).round()),
      );
    }
  }

  @override
  void didUpdateWidget(_DesktopPlaylist oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.motion != oldWidget.motion) {
      oldWidget.motion.removeStatusListener(_motionStatus);
      widget.motion.addStatusListener(_motionStatus);
    }
    if (oldWidget.loading != widget.loading) _reveal();
    if (!identical(oldWidget.tracks, widget.tracks)) {
      // On first load the collection starts at track one, independently
      // of the playback queue. Preserve a browsed track only on refresh.
      final key = _revealed
          ? oldWidget.tracks.elementAtOrNull(_index)?.key
          : null;
      final retained = key == null
          ? -1
          : widget.tracks.indexWhere((track) => track.key == key);
      _index = key == null
          ? 0
          : retained < 0
          ? _index.clamp(0, _last)
          : retained;
      _rushing.stop();
      _selection.value = _index;
      _target = null;
      _tintDelay?.cancel();
      _lastCrossing = 0;
      _rapid = false;
      _tintSelection.value = _index;
      _position.value = _index.toDouble();
    }
  }

  void _syncFocus() {
    if (!_rushing.value) _selection.value = _index;
  }

  void _updateFocus() {
    final now = _focusClock.elapsedMicroseconds;
    final i = _position.value.round().clamp(0, _last);
    if (i == _index) return;
    final elapsed = now - _lastCrossing;
    final steps = (i - _index).abs();
    _rapid =
        _rushing.value ||
        (_lastCrossing > 0 && elapsed < 110000) ||
        steps > 1 ||
        _position.velocity.abs() > 8;
    _index = i;
    _lastCrossing = now;
    // The controller, ruler, keys and actions always use the exact index.
    // Only the expensive text layouts are sampled during the blur.
    if (!_rushing.value || now - _lastLabel >= 64000) {
      _selection.value = i;
      _lastLabel = now;
    }
    _tintDelay?.cancel();
    if (_rapid) {
      // Keep the print, title and ruler live. Only sample the final cover
      // instead of decoding and reading back every passing thumbnail.
      _tintDelay = Timer(const Duration(milliseconds: 90), () {
        _tintSelection.value = _index;
      });
    } else {
      _tintSelection.value = i;
    }
  }

  Future<void> _choose(int to) async {
    if (_request != null || widget.tracks.isEmpty || !_revealed) {
      return;
    }
    final dest = to.clamp(0, _last);
    _target = dest;
    final distance = (dest - _position.value).abs();
    if (_reduce || distance < .001) {
      _position.value = dest.toDouble();
    } else {
      try {
        await DiscFan.centerOn(_position, dest).orCancel;
      } on TickerCanceled {
        return;
      }
    }
  }

  Future<void> _options(int index) async {
    if (_request != null || !_revealed) return;
    final track = widget.tracks.elementAtOrNull(index);
    if (track == null) return;
    await _choose(index);
    if (!mounted ||
        _request != null ||
        widget.app.page != PageId.library ||
        _target != index ||
        (_position.value - index).abs() > .001 ||
        widget.motion.status == AnimationStatus.reverse ||
        widget.tracks.elementAtOrNull(index)?.key != track.key) {
      return;
    }
    _rushing.stop();
    widget.onMore(track, _menu);
  }

  Future<void> _start(int index) async {
    final track = widget.tracks.elementAtOrNull(index);
    if (track == null || _request != null || !_revealed) return;
    final app = widget.app;
    _rushing.stop();
    _choose(index);
    setState(() => _request = track.key);
    if (!_reduce) {
      _launch.value = 0;
      _launch.animateTo(
        .85,
        duration: const Duration(milliseconds: 1800),
        curve: Curves.easeOut,
      );
    }
    bool current() =>
        mounted &&
        app.page == PageId.library &&
        widget.motion.status != AnimationStatus.reverse &&
        _request == track.key &&
        app.current?.key == track.key;
    try {
      // Keep the playlist's original neighbours, including duplicate tracks.
      await _play(app, widget.tracks, start: index, inline: true);
      if (!current() ||
          (!app.externalPlayback &&
              app.error != null &&
              !app.playing &&
              !app.loading)) {
        return;
      }
      if (!_reduce) {
        await _launch
            .animateTo(
              1,
              curve: Curves.easeInOut,
              duration: Duration(
                milliseconds: (380 * (1 - _launch.value)).round(),
              ),
            )
            .orCancel;
      }
      if (current()) app.go(PageId.player);
    } on TickerCanceled {
      return;
    } finally {
      if (mounted) {
        _launch.value = 1;
        setState(() => _request = null);
      }
    }
  }

  @override
  void dispose() {
    widget.motion.removeStatusListener(_motionStatus);
    _tintDelay?.cancel();
    _rushing.dispose();
    _selection.dispose();
    _tintSelection.dispose();
    _position.dispose();
    _arrival.dispose();
    _launch.dispose();
    _menu.dispose();
    super.dispose();
  }

  Future<void> _openIndex() async {
    if (!_revealed) return;
    if (widget.tracks.isEmpty || _request != null) return;
    final box = context.findRenderObject() as RenderBox;
    final anchor = box.localToGlobal(Offset.zero) & box.size;
    final tracks = widget.tracks;
    final result = await showGeneralDialog<int>(
      context: context,
      barrierColor: const Color(0x60000000),
      barrierDismissible: true,
      barrierLabel: '收起曲目索引',
      transitionDuration: _reduce
          ? Duration.zero
          : const Duration(milliseconds: 260),
      pageBuilder: (context, animation, _) => LayoutBuilder(
        builder: (_, constraints) {
          final compact = constraints.maxWidth - desktopRailWidth < 665;
          final available = math.min(anchor.width, constraints.maxWidth);
          final width = DiscIndexSurface.widthFor(available);
          final left = (anchor.center.dx - width / 2).clamp(
            0.0,
            math.max(0.0, constraints.maxWidth - width),
          );
          final searchable = widget.group == null;
          final height = math.min(
            (tracks.length * discIndexRowHeight + (searchable ? 135 : 70))
                .clamp(166.0, 478.0),
            math.max(1.0, math.min(anchor.height, constraints.maxHeight) - 62),
          );
          final top = (compact ? anchor.bottom - height - 55 : anchor.top + 46)
              .clamp(0.0, math.max(0.0, constraints.maxHeight - height));
          final reveal = animation.drive(CurveTween(curve: _pageEase));
          return Stack(
            children: [
              Positioned(
                left: left.toDouble(),
                top: top.toDouble(),
                width: width,
                height: height,
                child: FadeTransition(
                  opacity: reveal,
                  child: ScaleTransition(
                    scale: Tween<double>(begin: .93, end: 1).animate(reveal),
                    alignment: compact
                        ? Alignment.bottomCenter
                        : Alignment.topCenter,
                    child: RepaintBoundary(
                      child: _SongIndex(
                        tracks: tracks,
                        selected: _index,
                        compact: compact,
                        searchable: searchable,
                      ),
                    ),
                  ),
                ),
              ),
            ],
          );
        },
      ),
    );
    if (!mounted || result == null) return;
    final chosen = tracks.elementAtOrNull(result);
    if (chosen == null) return;
    final index = widget.tracks.elementAtOrNull(result)?.key == chosen.key
        ? result
        : widget.tracks.indexWhere((t) => t.key == chosen.key);
    if (index < 0) return;
    if (widget.group != null && !widget.app.externalPlayback) {
      await _start(index);
    } else {
      await _choose(index);
    }
  }

  @override
  Widget build(BuildContext context) {
    final list = widget.tracks;
    final track = list.elementAtOrNull(_index);
    final group = widget.group;
    final name = group?.lead.name ?? '我的云盘';
    final pending = track == null && widget.loading;
    final busy = _request != null || pending || !_revealed;
    final discs = pending
        ? [
            Track(
              id: group?.key ?? 'netease-cloud',
              title: name,
              cover: widget.cover,
            ),
          ]
        : list;
    void advance(int delta) =>
        _choose((_position.isAnimating ? _target ?? _index : _index) + delta);
    return Material(
      type: MaterialType.transparency,
      child: CallbackShortcuts(
        bindings: {
          const SingleActivator(LogicalKeyboardKey.arrowLeft): () =>
              advance(-1),
          const SingleActivator(LogicalKeyboardKey.arrowRight): () =>
              advance(1),
          const SingleActivator(LogicalKeyboardKey.home): () => _choose(0),
          const SingleActivator(LogicalKeyboardKey.end): () => _choose(_last),
        },
        child: Focus(
          autofocus: true,
          onKeyEvent: (node, event) {
            if (node.hasPrimaryFocus &&
                event is KeyDownEvent &&
                event.logicalKey == LogicalKeyboardKey.enter) {
              unawaited(_start(_index));
              return KeyEventResult.handled;
            }
            return KeyEventResult.ignored;
          },
          child: LayoutBuilder(
            builder: (context, box) {
              final fade = widget.motion.drive(
                CurveTween(
                  curve: const Interval(.76, 1, curve: Curves.easeOut),
                ),
              );
              // Expand the print under the title bar, rail and transport.
              // Controls, CD geometry and the case origin stay in safe bounds.
              final bottom = math.max(
                0.0,
                MediaQuery.sizeOf(context).height -
                    box.maxHeight -
                    desktopTitleInset,
              );
              return Stack(
                fit: StackFit.expand,
                clipBehavior: Clip.none,
                children: [
                  Positioned.fill(
                    left: -desktopRailWidth,
                    top: -desktopTitleInset,
                    bottom: -bottom,
                    child: IgnorePointer(
                      child: FadeTransition(
                        opacity: widget.motion.drive(
                          CurveTween(
                            curve: const Interval(
                              0,
                              .43,
                              curve: Curves.easeOut,
                            ),
                          ),
                        ),
                        child: ValueListenableBuilder<int>(
                          valueListenable: _tintSelection,
                          builder: (_, index, _) => DiscCatalogBackground(
                            cover: widget.cover,
                            track: list.elementAtOrNull(index),
                            surface: widget.surface,
                          ),
                        ),
                      ),
                    ),
                  ),
                  if (discs.isNotEmpty)
                    DiscFan(
                      menu: _menu,
                      tracks: discs,
                      position: _position,
                      semanticIndex: _selection,
                      rushing: _rushing,
                      surface:
                          _ArtworkTintState._cached[track?.cover] ??
                          widget.surface,
                      arrival: _arrival,
                      extraction: widget.motion,
                      caseRect: widget.origin,
                      pendingCount: pending ? group?.lead.count ?? 0 : 0,
                      loading: _launch,
                      busy: busy,
                      onTap: _start,
                      onMore: pending ? null : _options,
                      onSettle: _choose,
                    )
                  else
                    FadeTransition(
                      opacity: fade,
                      child: const Center(
                        child: _EmptyArtwork('playlist', size: 120),
                      ),
                    ),
                  if (widget.origin case final origin?)
                    _SlidingCase(
                      rect: origin,
                      motion: widget.motion,
                      cover: group?.cover ?? widget.cover,
                      surface: widget.surface,
                    ),
                  FadeTransition(
                    opacity: fade,
                    child: ValueListenableBuilder<int>(
                      valueListenable: _selection,
                      builder: (_, index, _) => DiscCatalogOverlay(
                        track: list.elementAtOrNull(index),
                        rapid: _rapid,
                        name: name,
                        index: index,
                        length: list.length,
                        emptyCount: widget.count,
                        position: _position,
                        onChoose: _choose,
                        providers: group?.providers ?? const ['netease'],
                        onMore: busy ? null : (_) => _options(index),
                        notice: widget.notice,
                        onIndex: track == null || busy ? null : _openIndex,
                        beforeIndex: [
                          DesktopHint(
                            message: '返回',
                            child: Semantics(
                              container: true,
                              label: '返回',
                              child: IconButton(
                                onPressed: widget.onClose,
                                icon: const Icon(
                                  Icons.arrow_back_rounded,
                                  color: discInk,
                                  size: 19,
                                ),
                              ),
                            ),
                          ),
                          DesktopHint(
                            message: '播放全部',
                            child: Semantics(
                              container: true,
                              label: '播放全部',
                              child: IconButton(
                                onPressed: track == null || busy
                                    ? null
                                    : () => _start(0),
                                color: discInk,
                                disabledColor: Colors.white30,
                                icon: const Icon(
                                  Icons.play_arrow_rounded,
                                  size: 23,
                                ),
                              ),
                            ),
                          ),
                        ],
                        afterIndex: widget.actions,
                      ),
                    ),
                  ),
                ],
              );
            },
          ),
        ),
      ),
    );
  }
}

/// Both the playlist and the expanded queue use the same printed backdrop.
/// The artwork remains stationary while the tint follows the selected disc.
class DiscCatalogBackground extends StatelessWidget {
  const DiscCatalogBackground({
    super.key,
    required this.cover,
    required this.track,
    required this.surface,
    this.stock = discStock,
  });
  final String cover;
  final Track? track;
  final Color surface, stock;

  @override
  Widget build(BuildContext context) => _ArtworkTint(
    track?.cover ?? cover,
    surface,
    builder: (sample) => DiscBackdrop(
      tint: sample,
      accent: surface,
      stock: stock,
      art: cover.isEmpty
          ? null
          : _CoverImage(cover, alignment: const Alignment(0, -.36)),
    ),
  );
}

/// A single responsive layout for the title, track details, toolbar and
/// scrubber. Only the actions and the source of the tracks vary by host.
class DiscCatalogOverlay extends StatelessWidget {
  const DiscCatalogOverlay({
    super.key,
    required this.track,
    required this.name,
    required this.index,
    required this.length,
    required this.position,
    required this.onChoose,
    required this.providers,
    required this.onIndex,
    required this.beforeIndex,
    required this.afterIndex,
    this.emptyCount = '0 / 0',
    this.rapid = false,
    this.onMore,
    this.notice,
  });
  final Track? track;
  final String name, emptyCount;
  final bool rapid;
  final int index, length;
  final AnimationController position;
  final ValueChanged<int> onChoose;
  final Iterable<String> providers;
  final VoidCallback? onIndex;
  final List<Widget> beforeIndex;
  final Widget? afterIndex, notice;
  final ValueChanged<Track>? onMore;

  @override
  Widget build(BuildContext context) => LayoutBuilder(
    builder: (context, box) {
      final track = this.track;
      final small = box.maxWidth < 665;
      final short = box.maxHeight < 520;
      final left = (box.maxWidth * .013).clamp(10.0, 22.0);
      final infoWidth = small
          ? math.min(box.maxWidth * .44, 290.0)
          : (box.maxWidth * .219).clamp(170.0, 385.0);

      final toolbar = Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          ...beforeIndex,
          DiscIndexButton(onPressed: onIndex, above: small),
          ?afterIndex,
        ],
      );
      return Stack(
        fit: StackFit.expand,
        children: [
          if (track != null)
            Positioned(
              top: short ? 6 : 12,
              left: left,
              width: infoWidth,
              child: AnimatedSwitcher(
                duration:
                    rapid ||
                        MediaQuery.disableAnimationsOf(context) ||
                        position.velocity.abs() > 8
                    ? Duration.zero
                    : const Duration(milliseconds: 170),
                child: DiscInfo(
                  track,
                  key: ValueKey(track.key),
                  compact: short,
                  end: onMore == null
                      ? null
                      : DesktopHint(
                          message: '${track.title}的歌曲操作',
                          child: Semantics(
                            container: true,
                            label: '${track.title}的歌曲操作',
                            child: IconButton(
                              onPressed: () => onMore!(track),
                              visualDensity: VisualDensity.compact,
                              padding: EdgeInsets.zero,
                              constraints: const BoxConstraints.tightFor(
                                width: 30,
                                height: 28,
                              ),
                              icon: const Icon(
                                Icons.more_horiz_rounded,
                                color: discInk,
                                size: 18,
                              ),
                            ),
                          ),
                        ),
                ),
              ),
            ),
          if (notice != null)
            Align(
              alignment: Alignment.center,
              child: Material(
                color: _browseSheet,
                borderRadius: BorderRadius.circular(10),
                child: Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 16),
                  child: notice,
                ),
              ),
            ),
          Positioned(
            left: 0,
            right: 0,
            top: small ? null : 0,
            bottom: small ? 10 : null,
            child: Center(child: toolbar),
          ),
          if (!small)
            Positioned(
              left: box.maxWidth * .31,
              right: box.maxWidth * .31,
              bottom: short ? 5 : 13,
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Row(
                    mainAxisAlignment: MainAxisAlignment.center,
                    children: [
                      _sourceIcons(providers, discInk, 13),
                      const SizedBox(width: 7),
                      Text(
                        track == null ? emptyCount : '${index + 1}  /  $length',
                        style: const TextStyle(
                          color: discInk,
                          fontWeight: FontWeight.w500,
                          letterSpacing: 1,
                          fontSize: 12,
                          fontFeatures: [ui.FontFeature.tabularFigures()],
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 3),
                  Text(
                    name,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: discSerif.copyWith(fontSize: short ? 17 : 21),
                  ),
                  if (length > 1 && box.maxHeight >= 414)
                    SizedBox(
                      width: 186,
                      height: 25,
                      child: FittedBox(
                        fit: BoxFit.fill,
                        child: SizedBox(
                          width: 284,
                          height: 40,
                          child: _ShelfRuler(
                            count: length,
                            index: index,
                            readPosition: () => position.value,
                            motion: position,
                            label: '歌曲位置',
                            inkColor: discInk,
                            onSelect: onChoose,
                          ),
                        ),
                      ),
                    ),
                ],
              ),
            )
          else
            Positioned(
              top: 10,
              right: left,
              width: box.maxWidth * .39,
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.end,
                children: [
                  Text(
                    name,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: discSerif.copyWith(fontSize: 17),
                  ),
                  Text(
                    track == null ? emptyCount : '${index + 1} / $length',
                    style: const TextStyle(color: discInk, fontSize: 12),
                  ),
                ],
              ),
            ),
        ],
      );
    },
  );
}

// This is the same front as on the shelf, above the real stack. The right
// edge masks the discs until they slide clear. No opening lid or zoom.
class _SlidingCase extends StatelessWidget {
  const _SlidingCase({
    required this.rect,
    required this.motion,
    required this.cover,
    required this.surface,
  });
  final Rect rect;
  final Animation<double> motion;
  final String cover;
  final Color surface;

  @override
  Widget build(BuildContext context) => AnimatedBuilder(
    animation: motion,
    child: RepaintBoundary(
      child: _JewelCase(cover: cover, surface: surface, width: rect.width),
    ),
    builder: (context, child) {
      if (motion.isCompleted) return const SizedBox.shrink();
      final t = motion.value;
      final x = Curves.easeInOutCubic.transform(t) * rect.width * 1.23;
      final fade = const Interval(.55, .94, curve: Curves.easeIn).transform(t);
      return Positioned.fromRect(
        rect: rect.shift(Offset(-x, 0)),
        child: IgnorePointer(
          child: Opacity(opacity: 1 - fade, child: child),
        ),
      );
    },
  );
}

class _SongIndex extends StatefulWidget {
  const _SongIndex({
    required this.tracks,
    required this.selected,
    required this.compact,
    required this.searchable,
  });
  final List<Track> tracks;
  final int selected;
  final bool compact, searchable;
  @override
  State<_SongIndex> createState() => _SongIndexState();
}

class _SongIndexState extends State<_SongIndex> {
  final _query = TextEditingController();
  List<int>? _matches;

  void _filter(String text) {
    final query = text.trim().toLowerCase();
    setState(() {
      _matches = query.isEmpty
          ? null
          : [
              for (final (index, track) in widget.tracks.indexed)
                if (track.title.toLowerCase().contains(query) ||
                    track.artist.toLowerCase().contains(query))
                  index,
            ];
    });
    if (_controller.hasClients) _controller.jumpTo(0);
  }

  late final _controller = ScrollController(
    initialScrollOffset: math.max(0, widget.selected - 2) * discIndexRowHeight,
  );
  @override
  void dispose() {
    _query.dispose();
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final count = _matches?.length ?? widget.tracks.length;
    final bar = DiscIndexHeader(
      title: '曲目',
      count: count,
      actions: [
        DesktopHint(
          message: '收起曲目索引',
          child: IconButton(
            onPressed: () => Navigator.pop(context),
            icon: Icon(
              widget.compact
                  ? Icons.keyboard_arrow_down_rounded
                  : Icons.keyboard_arrow_up_rounded,
              semanticLabel: '收起曲目索引',
              color: discInk,
              size: 21,
            ),
          ),
        ),
      ],
    );
    return DiscIndexSurface(
      child: Column(
        children: [
          bar,
          if (widget.searchable)
            Padding(
              padding: const EdgeInsets.fromLTRB(12, 5, 12, 7),
              child: _SearchField(
                controller: _query,
                hint: '在云盘中搜索',
                desktop: true,
                onChanged: _filter,
              ),
            ),
          Expanded(
            child: count == 0
                ? const Center(
                    child: Text('没有匹配的歌曲', style: TextStyle(color: muted)),
                  )
                : DiscIndexScroll(
                    controller: _controller,
                    child: ListView.builder(
                      controller: _controller,
                      primary: false,
                      padding: const EdgeInsets.fromLTRB(10, 2, 13, 10),
                      itemExtent: discIndexRowHeight,
                      itemCount: count,
                      itemBuilder: (context, i) {
                        final index = _matches?[i] ?? i;
                        return DiscIndexRow(
                          number: index + 1,
                          track: widget.tracks[index],
                          selected: index == widget.selected,
                          onTap: () => Navigator.pop(context, index),
                        );
                      },
                    ),
                  ),
          ),
        ],
      ),
    );
  }
}
