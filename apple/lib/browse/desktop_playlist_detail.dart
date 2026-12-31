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
  final _Notice? notice;
  final Widget actions;
  final VoidCallback onClose;
  final void Function(Track, DiscMenuLayer) onMore;

  @override
  State<_DesktopPlaylist> createState() => _DesktopPlaylistState();
}

class _DesktopPlaylistState extends State<_DesktopPlaylist>
    with TickerProviderStateMixin {
  late final _position = AnimationController.unbounded(vsync: this);
  late final _arrival = AnimationController(vsync: this);
  late final _launch = AnimationController(vsync: this, value: 1);
  late final _menu = DiscMenuLayer(context);
  late final _rushing = DiscCatalogMotion(_position, () => _last);
  ReverseAnimation? _paletteMotion;
  int get _index => _rushing.index;
  int? _target;
  String? _request;
  bool _started = false;
  bool _reduce = false;
  // animateTo(.45) reports completed while a slow request is still pending.
  // Only the end of the full reveal makes the stack interactive.
  bool get _revealed => _arrival.value >= _arrival.upperBound;
  bool get _interactive =>
      _revealed && (!phoneLayout(context) || widget.motion.isCompleted);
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
    if (status == AnimationStatus.completed) {
      _reveal();
      // An interrupted fling leaves the cursor between two records. On a
      // cancelled return, settle at the nearest slot without replaying it.
      if (phoneLayout(context) && _revealed && _position.value != _index) {
        unawaited(_choose(_index));
      }
    }
    if (status == AnimationStatus.reverse) {
      _arrival.stop();
      if (phoneLayout(context)) {
        _target = null;
        _position.stop();
        _rushing.reset();
      } else {
        _rushing.stop();
      }
    }
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    // Preparing fast-scroll prints can wait until the player has flown back.
    // Keep the same animation across rebuilds so the idle delay isn't reset.
    final covering = phoneLayout(context)
        ? ModalRoute.of(context)?.secondaryAnimation
        : null;
    if (_paletteMotion?.parent != covering) {
      _paletteMotion = covering == null ? null : ReverseAnimation(covering);
    }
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
          ? oldWidget.tracks.elementAtOrNull(_position.value.round())?.key
          : null;
      final retained = key == null
          ? -1
          : widget.tracks.indexWhere((track) => track.key == key);
      final index = key == null
          ? 0
          : retained < 0
          ? _index
          : retained;
      _target = null;
      _position.value = index.toDouble();
      _rushing.reset();
    }
  }

  Future<bool> _choose(int to) async {
    if (_request != null || widget.tracks.isEmpty || !_interactive) {
      return false;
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
        return false;
      }
    }
    return true;
  }

  Future<void> _options(int index) async {
    if (_request != null || !_interactive) return;
    final tracks = widget.tracks;
    final track = tracks.elementAtOrNull(index);
    if (track == null) return;
    final centered = await _choose(index);
    if (!mounted ||
        _request != null ||
        widget.app.page != PageId.library ||
        _target != index ||
        (_position.value - index).abs() > .001 ||
        widget.motion.status == AnimationStatus.reverse ||
        widget.tracks.elementAtOrNull(index)?.key != track.key ||
        (phoneLayout(context) &&
            (!centered ||
                _position.isAnimating ||
                !identical(widget.tracks, tracks)))) {
      return;
    }
    _rushing.stop();
    widget.onMore(track, _menu);
  }

  Future<void> _start(int index) async {
    final track = widget.tracks.elementAtOrNull(index);
    if (track == null || _request != null || !_interactive) return;
    final app = widget.app;
    final navigation = app.navigationRevision;
    final external = app.externalPlayback;
    _rushing.stop();
    final centered = _choose(index);
    setState(() => _request = track.key);
    if (!_reduce) {
      _launch.value = 0;
      _launch.animateTo(
        .85,
        duration: const Duration(milliseconds: 1800),
        curve: Curves.easeOut,
      );
    }
    try {
      // Keep the playlist's original neighbours, including duplicate tracks.
      final playback = _play(app, widget.tracks, start: index, inline: true);
      final selection = app.playbackSelectionRevision;
      bool current() =>
          mounted &&
          app.page == PageId.library &&
          app.navigationRevision == navigation &&
          app.playbackSelectionRevision == selection &&
          app.externalPlayback == external &&
          _interactive &&
          widget.motion.status != AnimationStatus.reverse &&
          _request == track.key &&
          _target == index &&
          widget.tracks.elementAtOrNull(index)?.key == track.key &&
          app.current?.key == track.key;
      await playback;
      if (!current() ||
          (!app.externalPlayback &&
              app.playbackError != null &&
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
      // A long index jump can outlast the launch. Only the centred slot
      // owns a Hero, even if its neighbours have the very same track key.
      final moving = _position.isAnimating;
      if (!await centered || !current()) return;
      if (moving) await SchedulerBinding.instance.endOfFrame;
      if (current() && _position.value == index) {
        if (mounted && phoneLayout(context) && !app.externalPlayback) {
          playlistQueueTitles[app.queue] = widget.group?.lead.name ?? '我的云盘';
        }
        app.go(PageId.player);
      }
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
    _rushing.dispose();
    _position.dispose();
    _arrival.dispose();
    _launch.dispose();
    _menu.dispose();
    super.dispose();
  }

  Future<void> _openIndex() async {
    if (!_interactive) return;
    if (widget.tracks.isEmpty || _request != null) return;
    final overlay = isPadDevice
        ? Navigator.of(
            context,
            rootNavigator: true,
          ).overlay?.context.findRenderObject()
        : null;
    final box = context.findRenderObject() as RenderBox;
    final anchor = box.localToGlobal(Offset.zero, ancestor: overlay) & box.size;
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
          final phone = phoneLayout(context);
          final pad = isPadDevice;
          final safe = phone || pad
              ? MediaQuery.paddingOf(context)
              : EdgeInsets.zero;
          final keyboard = phone || pad
              ? MediaQuery.viewInsetsOf(context).bottom
              : 0.0;
          final viewport = pad
              ? Rect.fromLTRB(
                  safe.left,
                  safe.top,
                  constraints.maxWidth - safe.right,
                  math.max(
                    safe.top,
                    constraints.maxHeight - math.max(safe.bottom, keyboard),
                  ),
                )
              : Offset.zero & constraints.biggest;
          final compact =
              (pad ? anchor.width : constraints.maxWidth - desktopRailWidth) <
              665;
          final available = phone
              ? constraints.maxWidth - safe.horizontal
              : math.min(anchor.width, viewport.width);
          final width = DiscIndexSurface.widthFor(available);
          final left =
              ((phone ? safe.left + available / 2 : anchor.center.dx) -
                      width / 2)
                  .clamp(
                    viewport.left,
                    math.max(viewport.left, viewport.right - width),
                  );
          final searchable = widget.group == null || phone;
          final height = math.min(
            (tracks.length * discIndexRowHeight + (searchable ? 135 : 70))
                .clamp(166.0, 478.0),
            math.max(
              1.0,
              phone
                  ? constraints.maxHeight - safe.vertical - keyboard - 16
                  : pad
                  ? math.min(anchor.height - 62, viewport.height)
                  : math.min(anchor.height, constraints.maxHeight) - 62,
            ),
          );
          final top =
              (phone
                      ? safe.top + 8
                      : compact
                      ? anchor.bottom - height - 55
                      : anchor.top + 46)
                  .clamp(
                    viewport.top,
                    math.max(viewport.top, viewport.bottom - height),
                  );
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
                        cloud: widget.group == null,
                        hideHeader: (phone || pad) && height < 155,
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
    void advance(int delta) {
      final seeking = _position.isAnimating && !_rushing.coasting;
      _choose((seeking ? _target ?? _index : _index) + delta);
    }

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
              final phone = phoneLayout(context);
              final landscape = phone && phoneLandscape(context);
              final safe = phone
                  ? MediaQuery.paddingOf(context)
                  : EdgeInsets.zero;
              final short = box.maxWidth > box.maxHeight;
              final footer = phone
                  ? phoneFooterHeight(context, widget.app, detail: true)
                  : 0.0;
              // Give the status its own row below the ruler. Both the fan and
              // the controls must stop above it, including after rotation.
              final status = widget.notice?.inline == true
                  ? widget.notice
                  : null;
              final contentBottom =
                  footer + (status == null ? 0 : kMinInteractiveDimension);
              Widget inset(EdgeInsets padding, Widget child) =>
                  phone ? Padding(padding: padding, child: child) : child;
              final view = EdgeInsets.fromLTRB(
                safe.left,
                safe.top,
                safe.right,
                contentBottom,
              );
              // In a wide pane the controls flank the arc. Let the centre
              // record use the space between them, as on the desktop.
              final stage = phone
                  ? EdgeInsets.fromLTRB(
                      safe.left,
                      safe.top +
                          (landscape
                              ? 8
                              : short
                              ? 44
                              : (box.maxHeight * .21).clamp(124, 180)),
                      safe.right,
                      contentBottom +
                          (landscape
                              ? 36
                              : short
                              ? 40
                              : 106),
                    )
                  : EdgeInsets.zero;
              return Stack(
                fit: StackFit.expand,
                clipBehavior: Clip.none,
                children: [
                  Positioned.fill(
                    left: phone ? 0 : -desktopRailWidth,
                    top: phone ? 0 : -desktopTitleInset,
                    bottom: phone ? 0 : -bottom,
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
                          valueListenable: _rushing.artwork,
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
                    inset(
                      stage,
                      DiscFan(
                        menu: _menu,
                        tracks: discs,
                        rushing: _rushing,
                        paletteMotion: _paletteMotion,
                        surface:
                            _ArtworkTintState._cached[track?.cover] ??
                            widget.surface,
                        arrival: _arrival,
                        extraction: widget.motion,
                        caseRect: phone
                            ? widget.origin?.shift(-stage.topLeft)
                            : widget.origin,
                        pendingCount: pending ? group?.lead.count ?? 0 : 0,
                        loading: _launch,
                        busy: busy,
                        onTap: _start,
                        onMore: pending ? null : _options,
                        onSettle: _choose,
                      ),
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
                      arrival: phone ? _arrival : null,
                      cover: group?.cover ?? widget.cover,
                      surface: widget.surface,
                    ),
                  inset(
                    view,
                    FadeTransition(
                      opacity: fade,
                      child: ValueListenableBuilder<int>(
                        valueListenable: _rushing.selection,
                        builder: (_, index, _) => DiscCatalogOverlay(
                          landscapeDetail: landscape,
                          track: list.elementAtOrNull(index),
                          motion: _rushing,
                          reveal: phone
                              ? _arrival.drive(
                                  CurveTween(
                                    curve: const Interval(
                                      .56,
                                      1,
                                      curve: Curves.easeOut,
                                    ),
                                  ),
                                )
                              : null,
                          name: name,
                          index: index,
                          length: list.length,
                          emptyCount: widget.count,
                          onChoose: _choose,
                          providers: group?.providers ?? const ['netease'],
                          onMore: busy
                              ? null
                              : (_) {
                                  if (identical(widget.tracks, list)) {
                                    unawaited(_options(index));
                                  }
                                },
                          notice: status == null ? widget.notice : null,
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
                  ),
                  if (status != null)
                    Positioned(
                      left: safe.left + 10,
                      right: safe.right + 10,
                      bottom: footer,
                      height: kMinInteractiveDimension,
                      child: FadeTransition(
                        opacity: fade,
                        child: Center(
                          child: _catalogNotice(
                            DefaultTextStyle.merge(
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              child: status,
                            ),
                          ),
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

Widget _catalogNotice(Widget child) => Material(
  color: _browseSheet,
  borderRadius: BorderRadius.circular(10),
  child: Padding(
    padding: const EdgeInsets.symmetric(horizontal: 16),
    child: child,
  ),
);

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
    retainWhileLoading: true,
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
  static bool _wide(Size usable) => usable.width >= usable.height * 1.35;
  static bool _inlineInfo(Size usable) =>
      usable.height < (_wide(usable) ? 230 : 420);

  // The fan and its flight preview both use the space inside the controls.
  // Hosts already account for the safe area and any transport below the fan.
  static EdgeInsets phoneFanInsets(Size usable) {
    if (_wide(usable)) return const EdgeInsets.only(top: 44, bottom: 40);
    if (_inlineInfo(usable)) return const EdgeInsets.only(top: 96, bottom: 80);
    return const EdgeInsets.only(top: 124, bottom: 90);
  }

  const DiscCatalogOverlay({
    super.key,
    required this.track,
    required this.name,
    required this.index,
    required this.length,
    required this.motion,
    required this.onChoose,
    required this.providers,
    required this.onIndex,
    required this.beforeIndex,
    required this.afterIndex,
    this.landscapeDetail = false,
    this.landscapeQueueLeadingWidth,
    this.reveal,
    this.emptyCount = '0 / 0',
    this.onMore,
    this.notice,
  });
  final Track? track;
  final String name, emptyCount;
  final bool landscapeDetail;
  final double? landscapeQueueLeadingWidth;
  final Animation<double>? reveal;
  final DiscCatalogMotion motion;
  final int index, length;
  AnimationController get position => motion.position;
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
      final phone = phoneLayout(context);
      final groupedQueue = landscapeQueueLeadingWidth != null;
      final besideBack = landscapeDetail || groupedQueue;
      final widePhone = phone && (besideBack || _wide(box.biggest));
      final inlineInfo = besideBack
          ? box.maxHeight < 264
          : phone && _inlineInfo(box.biggest);
      final small = !phone && box.maxWidth < 665;
      final short = box.maxHeight < 520;
      final left = (box.maxWidth * .013).clamp(10.0, 22.0);
      final infoWidth = besideBack
          ? math.min(
              box.maxWidth * .36,
              (box.maxWidth * .24).clamp(152.0, 285.0),
            )
          : widePhone
          ? math.max(box.maxWidth * .31, math.min(168.0, box.maxWidth * .44))
          : phone
          ? (inlineInfo ? box.maxWidth - 2 * left : box.maxWidth * .68)
          : small
          ? math.min(box.maxWidth * .44, 290.0)
          : (box.maxWidth * .219).clamp(170.0, 385.0);

      // During extraction the title stays with the case. The track and
      // scrubber appear only as the stack fans out. Back stays available.
      Widget details(Widget child) {
        final animation = reveal;
        if (animation == null) return child;
        return IgnorePointer(
          ignoring: animation.value < 1,
          child: FadeTransition(opacity: animation, child: child),
        );
      }

      late final changeDuration =
          motion.rapid ||
              MediaQuery.disableAnimationsOf(context) ||
              position.velocity.abs() > 8
          ? Duration.zero
          : const Duration(milliseconds: 170);
      Widget? more(Track track) => onMore == null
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
            );

      // The landscape title shares the back button's row. Only metadata
      // occupies the clear area above the left branch of the disc fan.
      final metadataTop = landscapeQueueLeadingWidth ?? 40.0;
      Widget trackInfo(Widget child) {
        if (!besideBack) return details(child);
        return details(
          ConstrainedBox(
            constraints: BoxConstraints(
              // The left disc rises between settled positions. Keep the
              // last row clear during a drag as well as after snapping.
              maxHeight: math.max(16.0, box.maxHeight * .31 - metadataTop),
            ),
            child: FittedBox(
              alignment: Alignment.topLeft,
              fit: BoxFit.scaleDown,
              child: SizedBox(width: infoWidth, child: child),
            ),
          ),
        );
      }

      // Equal flex on both sides centres the whole action group. Balance
      // the collapse button and asymmetric cutout insets outside that flex
      // so the centre stays on the screen axis in either landscape rotation.
      final safe = groupedQueue
          ? MediaQuery.paddingOf(context)
          : EdgeInsets.zero;
      final balance =
          (landscapeQueueLeadingWidth ?? 0) + safe.left - safe.right;
      final toolbar = Row(
        mainAxisSize: phone ? MainAxisSize.max : MainAxisSize.min,
        children: [
          if (phone) ...[
            beforeIndex.first,
            if (besideBack && track != null)
              Expanded(
                child: Align(
                  alignment: Alignment.centerLeft,
                  heightFactor: 1,
                  child: SizedBox(
                    width: infoWidth,
                    child: details(
                      MediaQuery.withClampedTextScaling(
                        maxScaleFactor: 1.3,
                        child: AnimatedSwitcher(
                          duration: changeDuration,
                          child: DiscInfo.heading(
                            track,
                            key: ValueKey(track.key),
                            compact: true,
                            end: more(track),
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
              )
            else
              const Spacer(),
            if (balance < 0) SizedBox(width: -balance),
            for (final button in beforeIndex.skip(1)) details(button),
          ] else
            ...beforeIndex,
          details(DiscIndexButton(onPressed: onIndex, above: small)),
          if (afterIndex != null) details(afterIndex!),
          if (groupedQueue) ...[
            if (balance > 0) SizedBox(width: balance),
            const Spacer(),
          ],
        ],
      );
      late final count = details(
        Row(
          mainAxisSize: MainAxisSize.min,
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
      );
      late final title = Text(
        name,
        maxLines: 1,
        overflow: TextOverflow.ellipsis,
        style: discSerif.copyWith(fontSize: short ? 17 : 21),
      );
      Widget phoneRuler() => details(
        SizedBox(
          height: 40,
          child: DiscRuler(
            count: length,
            index: index,
            readPosition: () => position.value,
            motion: position,
            label: '歌曲位置',
            inkColor: discInk,
            onSelect: onChoose,
            onScrub: onIndex == null
                ? null
                : (value) => motion.scrub(
                    value,
                    reduced: MediaQuery.disableAnimationsOf(context),
                  ),
            onRelease: onIndex == null
                ? null
                : () {
                    motion.reset();
                    onChoose(position.value.round());
                  },
          ),
        ),
      );
      return Stack(
        fit: StackFit.expand,
        children: [
          if (track != null)
            Positioned(
              top: besideBack
                  ? metadataTop
                  : phone
                  ? 49
                  : short
                  ? 6
                  : 12,
              left: landscapeQueueLeadingWidth ?? left,
              width: infoWidth,
              child: trackInfo(
                AnimatedSwitcher(
                  duration: changeDuration,
                  child: DiscInfo(
                    track,
                    key: ValueKey(track.key),
                    compact: short || (phone && box.maxHeight < 595),
                    inlineMetadata: inlineInfo,
                    metadataOnly: besideBack,
                    end: besideBack ? null : more(track),
                  ),
                ),
              ),
            ),
          if (notice != null)
            Align(
              alignment: Alignment.center,
              child: _catalogNotice(
                phone ? SingleChildScrollView(child: notice) : notice!,
              ),
            ),
          Positioned(
            left: 0,
            right: 0,
            top: small ? null : 0,
            bottom: small ? 10 : null,
            child: Center(child: toolbar),
          ),
          if (widePhone)
            Positioned(
              left: left,
              right: left,
              bottom: 0,
              height: 40,
              child: Row(
                spacing: 10,
                children: [
                  Expanded(flex: 3, child: title),
                  ConstrainedBox(
                    constraints: BoxConstraints(maxWidth: box.maxWidth * .42),
                    child: FittedBox(fit: BoxFit.scaleDown, child: count),
                  ),
                  if (length > 1) Expanded(flex: 5, child: phoneRuler()),
                ],
              ),
            )
          else if (!small)
            Positioned(
              left: box.maxWidth * (phone ? .10 : .31),
              right: box.maxWidth * (phone ? .10 : .31),
              bottom: short ? 5 : 13,
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  if (inlineInfo)
                    Row(
                      spacing: 8,
                      children: [
                        Expanded(child: title),
                        ConstrainedBox(
                          constraints: BoxConstraints(
                            maxWidth: box.maxWidth * .46,
                          ),
                          child: FittedBox(fit: BoxFit.scaleDown, child: count),
                        ),
                      ],
                    )
                  else ...[
                    count,
                    const SizedBox(height: 3),
                    title,
                  ],
                  if (length > 1 && phone)
                    SizedBox(width: box.maxWidth * .62, child: phoneRuler())
                  else if (length > 1 && !phone && box.maxHeight >= 414)
                    SizedBox(
                      width: 186,
                      height: 25,
                      child: FittedBox(
                        fit: BoxFit.fill,
                        child: SizedBox(
                          width: 284,
                          height: 40,
                          child: DiscRuler(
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
    this.arrival,
    required this.cover,
    required this.surface,
  });
  final Rect rect;
  final Animation<double> motion;
  final Animation<double>? arrival;
  final String cover;
  final Color surface;

  @override
  Widget build(BuildContext context) => AnimatedBuilder(
    animation: arrival == null ? motion : Listenable.merge([motion, arrival]),
    child: RepaintBoundary(
      child: _JewelCase(cover: cover, surface: surface, width: rect.width),
    ),
    builder: (context, child) {
      final t = motion.value;
      final reveal = arrival == null
          ? 1.0
          : const Interval(
                  .56,
                  .89,
                  curve: Curves.easeInOut,
                ).transform(arrival!.value) *
                const Interval(.58, 1, curve: Curves.easeInOut).transform(t);
      if (motion.isCompleted && reveal == 1) return const SizedBox.shrink();
      final x = arrival == null
          ? Curves.easeInOutCubic.transform(t) * rect.width * 1.23
          : Curves.easeInOutCubic.transform(t) *
                (rect.left + rect.width * (.72 + .32 * reveal));
      final fade = arrival != null
          ? reveal
          : const Interval(.55, .94, curve: Curves.easeIn).transform(t);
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
    required this.cloud,
    required this.hideHeader,
  });
  final List<Track> tracks;
  final int selected;
  final bool compact, searchable, cloud, hideHeader;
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
          if (!widget.hideHeader) bar,
          if (widget.searchable)
            Padding(
              padding: const EdgeInsets.fromLTRB(12, 5, 12, 7),
              child: _SearchField(
                controller: _query,
                hint: widget.cloud ? '在云盘中搜索' : '在歌单中搜索',
                desktop: true,
                onChanged: _filter,
              ),
            ),
          Expanded(
            child: count == 0
                ? const Center(
                    child: Text(
                      '没有匹配的歌曲',
                      style: TextStyle(color: DesktopPalette.muted),
                    ),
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
