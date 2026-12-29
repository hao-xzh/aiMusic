part of '../player.dart';

// In focus mode a small, still tappable arc stays above the transport.
const _phoneFocusedArc = .127;

bool _hasPhoneTranslation(_Lyric line) =>
    line.translation.isNotEmpty ||
    line.roman.isNotEmpty ||
    line.companions.any(_hasPhoneTranslation);

extension _PhonePlayerLayout on _PlayerPageState {
  Widget _phoneStage(double width, double height) {
    final app = _app;
    final wide = phoneLandscape(context);
    final safe = MediaQuery.paddingOf(context);
    final gutter = wide ? math.max(safe.left, safe.right) : 0.0;
    final transition = _queueTransition(context);
    final art = transition?.displayedTrack(app) ?? app.current;
    final palette = _sample?.roomPalette ?? _emptyRoom;
    final reduce = MediaQuery.disableAnimationsOf(context);
    final active =
        _menuTrackKey == null &&
        _hdrRouteReady &&
        TickerMode.valuesOf(context).enabled &&
        (ModalRoute.isCurrentOf(context) ?? true);
    final route = _routeAnimation ?? kAlwaysCompleteAnimation;
    final turns = Listenable.merge([
      _content,
      transition?._moving,
      transition?.previewing,
      assistantActivity(app),
    ]);
    bool clear() =>
        active &&
        transition?._moving.value == null &&
        transition?.previewing.value == null &&
        !assistantActive(app);
    final title = playlistQueueTitles[app.queue] ?? app.current?.album ?? '';
    final header = Padding(
      padding: const EdgeInsets.symmetric(horizontal: 10),
      child: Row(
        children: [
          _PlayerButton(
            _immersive ? '退出歌词聚焦' : '收起播放器',
            _collapse,
            glyph: _Glyph.down,
            color: ink,
          ),
          if (wide)
            _PlayerButton(
              '返回竖屏',
              () => unawaited(app.returnToPortrait()),
              icon: Icons.screen_lock_portrait_rounded,
              color: ink,
              glyphSize: 19,
            ),
          Expanded(
            child: Text(
              title,
              textAlign: TextAlign.center,
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: const TextStyle(color: Colors.white60, fontSize: 13),
            ),
          ),
          if (wide) const SizedBox(width: 44),
          SizedBox.square(dimension: 44, child: phoneSettingsButton(app)),
        ],
      ),
    );

    final stage = Column(
      children: [
        header,
        Expanded(
          child: LayoutBuilder(
            builder: (context, box) {
              final w = box.maxWidth, h = box.maxHeight;
              if (w <= 0 || h <= 0) return const SizedBox.shrink();
              // Reserve the left side for the record, including the exposed
              // hub. The transport edge is the same in both orientations.
              final gap = wide ? (w * .032).clamp(14.0, 28.0) : 0.0;
              final diameter = wide
                  ? math.min(w * .455, h * .96 / _visibleDisc)
                  : math.min(w * 1.13, h * 1.34);
              final lyricWidth = wide
                  ? math.max(w * .46, w - diameter - gap)
                  : w;
              double arc() => ui.lerpDouble(
                _visibleDisc,
                _phoneFocusedArc,
                _content.value,
              )!;
              Rect discFrame(double visible) => Rect.fromLTWH(
                wide ? 0 : (w - diameter) / 2,
                h - diameter * visible,
                diameter,
                diameter,
              );
              // Match the horizontal Hero's final arc at the transport edge.
              // In portrait the print extends under the two rounded corners.
              // The lyric canvas always runs behind the foreground record.
              return Stack(
                fit: StackFit.expand,
                clipBehavior: wide ? Clip.hardEdge : Clip.none,
                children: [
                  AnimatedBuilder(
                    animation: turns,
                    builder: (_, _) {
                      final visible = arc();
                      final settled = clear() && !_content.isAnimating;
                      // Keep the lyric column clear of the exposed rim, even
                      // during focus and its reverse animation.
                      final left = w - lyricWidth;
                      final clip = discFrame(visible).shift(Offset(-left, 0));
                      return Positioned(
                        left: left,
                        width: lyricWidth,
                        top: 0,
                        height: h,
                        child: FractionalTranslation(
                          translation: !wide && _lyrics.isEmpty
                              ? Offset(0, -diameter * visible / (2 * h))
                              : Offset.zero,
                          child: _lines(
                            palette,
                            wide,
                            focus: _content.value,
                            typeWindow: wide
                                ? 1
                                : (1 - diameter * visible / h).clamp(0.0, 1.0),
                            settled: settled,
                            foregroundDisc:
                                art != null && settled && clip.right > 0
                                ? clip
                                : null,
                          ),
                        ),
                      );
                    },
                  ),
                  if (art != null)
                    AnimatedBuilder(
                      animation: turns,
                      builder: (context, _) {
                        final visible = arc();
                        final landed = clear();
                        return Positioned.fromRect(
                          rect: discFrame(visible),
                          child: Opacity(
                            opacity:
                                transition?.previewing.value == art.key ||
                                    _menuTrackKey == art.key
                                ? 0
                                : 1,
                            child: Semantics(
                              label: _immersive ? '退出歌词聚焦' : '聚焦歌词',
                              button: true,
                              onTap: () => _setLyrics(!_immersive),
                              onLongPress: () => _discActions(art),
                              child: GestureDetector(
                                key: ValueKey(art.key),
                                excludeFromSemantics: true,
                                onTap: () => _setLyrics(!_immersive),
                                onDoubleTap: () => app.go(PageId.chat),
                                onLongPress: () => _discActions(art),
                                onSecondaryTap: () => _discActions(art),
                                child: _PlayingDisc(
                                  key: transition?.target,
                                  track: art,
                                  tag: _discTag(art),
                                  visible: visible,
                                  playing: app.playing,
                                  active: landed && !reduce,
                                  hdrActive: landed && !_content.isAnimating,
                                ),
                              ),
                            ),
                          ),
                        );
                      },
                    ),
                  if (!_immersive && active) ...[
                    Positioned(
                      left: 18,
                      right: 18,
                      bottom: 10,
                      child: Center(child: AssistantCaption(app)),
                    ),
                    if (!app.pref('hideAiPetOrb', true) &&
                        !assistantActive(app))
                      Positioned(
                        right: 12,
                        bottom: 14,
                        child: AssistantOrb(app, attached: true),
                      ),
                  ],
                ],
              );
            },
          ),
        ),
      ],
    );
    final controls = _TransportEntrance(
      route: route,
      moving: transition?._moving,
      child: _PhoneTransport(
        app: app,
        focused: _immersive,
        onMore: _discActions,
        hasTranslation: _lyrics.any(_hasPhoneTranslation),
        onLyrics: () => _setLyrics(!_immersive),
      ),
    );
    return Stack(
      fit: StackFit.expand,
      children: [
        _ListeningRoom(
          palette: palette,
          sample: _sample,
          size: Size(width, height),
          active: active && !reduce,
          playing: app.playing && !reduce,
          clearance: Offset(
            wide ? ((width - 2 * gutter) / 2 + 12) / width : .49,
            .4,
          ),
        ),
        SafeArea(
          bottom: false,
          left: !wide,
          right: !wide,
          child: Column(
            children: [
              Expanded(
                child: Padding(
                  padding: EdgeInsets.symmetric(horizontal: gutter),
                  child: stage,
                ),
              ),
              controls,
            ],
          ),
        ),
      ],
    );
  }
}

// Reserve the final panel height immediately. Hero therefore measures its
// real landing slot before the slide starts, even when the lyric loads late.
class _TransportEntrance extends StatelessWidget {
  const _TransportEntrance({
    required this.route,
    required this.moving,
    required this.child,
  });
  final Animation<double> route;
  final ValueListenable<String?>? moving;
  final Widget child;

  @override
  Widget build(BuildContext context) {
    if (MediaQuery.disableAnimationsOf(context)) return child;
    return ListenableBuilder(
      listenable: Listenable.merge([route, moving]),
      child: child,
      builder: (_, content) {
        final landed = route.isCompleted && moving?.value == null;
        return TweenAnimationBuilder<double>(
          tween: Tween(begin: 0, end: landed ? 1 : 0),
          duration: Duration(milliseconds: landed ? 400 : 240),
          curve: filmEase,
          child: content,
          builder: (_, value, panel) => IgnorePointer(
            ignoring: !landed || value < .96,
            child: ExcludeSemantics(
              excluding: !landed || value < .96,
              child: FractionalTranslation(
                translation: Offset(0, 1 - value),
                child: panel,
              ),
            ),
          ),
        );
      },
    );
  }
}

// Both the dock and the queue transport show a small, rotating print.
// Measure the actual print on demand, outside any Hero or rotation transform.
class _PhoneDiscActions extends StatefulWidget {
  _PhoneDiscActions(this.app, this.track, {required this.child})
    : super(key: ValueKey(track.key));
  final Pipo app;
  final Track track;
  final Widget child;

  @override
  State<_PhoneDiscActions> createState() => _PhoneDiscActionsState();
}

class _PhoneDiscActionsState extends State<_PhoneDiscActions> {
  bool _raised = false;

  Future<void> _more() async {
    final app = widget.app;
    final track = widget.track;
    if (_raised || app.current?.key != track.key) return;
    setState(() => _raised = true);
    try {
      await showPlayingTrackActions(
        context,
        app,
        track,
        phoneDisc: DiscMenuOrigin.cover(
          () => mounted && app.current?.key == track.key ? context : null,
          turns: DiscRotation.of(context),
        ),
      );
    } finally {
      if (mounted) setState(() => _raised = false);
    }
  }

  @override
  Widget build(BuildContext context) => GestureDetector(
    behavior: HitTestBehavior.opaque,
    onLongPress: _more,
    onSecondaryTap: _more,
    child: Opacity(opacity: _raised ? 0 : 1, child: widget.child),
  );
}

// A vertical pull on the progress cord belongs to its spring, not the sheet.
Widget _phoneSeekTarget(Widget progress) => RawGestureDetector(
  excludeFromSemantics: true,
  gestures: {
    EagerGestureRecognizer:
        GestureRecognizerFactoryWithHandlers<EagerGestureRecognizer>(
          EagerGestureRecognizer.new,
          (_) {},
        ),
  },
  child: progress,
);

class _PhoneTransport extends StatelessWidget {
  const _PhoneTransport({
    required this.app,
    required this.onLyrics,
    this.onMore,
    this.onCloseQueue,
    this.focused = false,
    this.hasTranslation = false,
  }) : assert(onMore != null || onCloseQueue != null);

  final Pipo app;
  final ValueChanged<Track>? onMore;
  final VoidCallback? onCloseQueue;
  bool get queue => onCloseQueue != null;
  final bool focused, hasTranslation;
  final VoidCallback onLyrics;

  Future<void> _favorite(Track track) async {
    try {
      await app.like(track);
    } catch (error) {
      if (error is! Exception && error is! StateError) rethrow;
      app.report('无法更新「${track.title}」的喜欢状态');
    }
  }

  @override
  Widget build(BuildContext context) {
    final track = app.current;
    final liked = track != null && app.liked(track);
    final wide = phoneLandscape(context);
    final compact = MediaQuery.sizeOf(context).height < 665;
    final button = wide
        ? 44.0
        : compact
        ? 49.0
        : 57.0;
    final timing = DesktopLyricClock.of(app)..sync();
    final caption = _TrackTitle(
      track: track,
      color: ink,
      dim: Colors.white60,
      titleSize: compact ? 16 : 19,
      subSize: wide ? 12 : 13,
      playingDolby: app.playingDolby,
    );
    final identity = Row(
      children: [
        if (queue && track != null) ...[
          _PhoneDiscActions(
            app,
            track,
            child: SizedBox.square(
              dimension: 34,
              child: RotationTransition(
                turns: DiscRotation.visibleTurns(context),
                child: DiscFace(track, resolution: 128),
              ),
            ),
          ),
          const SizedBox(width: 10),
        ],
        Expanded(
          child: AnimatedSwitcher(
            duration: MediaQuery.disableAnimationsOf(context)
                ? Duration.zero
                : const Duration(milliseconds: 230),
            child: Align(
              key: ValueKey(track?.key),
              alignment: Alignment.centerLeft,
              child: caption,
            ),
          ),
        ),
        if (queue && track != null) ...[
          Icon(
            app.playing ? Icons.graphic_eq_rounded : Icons.pause_rounded,
            color: DesktopPalette.gold,
            size: 17,
          ),
          const SizedBox(width: 5),
          Text(
            app.playing ? '正在播放' : '已暂停',
            style: const TextStyle(color: Colors.white70, fontSize: 12),
          ),
        ] else if (track != null) ...[
          if (track.provider == 'netease' || track.provider == 'qq')
            _PlayerButton(
              liked ? '取消喜欢' : '喜欢',
              () => _favorite(track),
              glyph: _Glyph.heart,
              filled: liked,
              color: liked ? DesktopPalette.gold : ink,
            ),
          _PlayerButton(
            '歌曲操作',
            () => onMore!(track),
            color: ink,
            icon: Icons.more_horiz_rounded,
          ),
        ],
      ],
    );
    final transport = Row(
      mainAxisSize: wide ? MainAxisSize.min : MainAxisSize.max,
      mainAxisAlignment: MainAxisAlignment.spaceBetween,
      children: [
        if (app.externalPlayback)
          const SizedBox(width: 44)
        else
          _PlaybackMode(app),
        _PlayerButton(
          '上一首',
          track == null ? null : app.previous,
          glyph: _Glyph.previous,
          color: ink,
          glyphSize: 30,
        ),
        DecoratedBox(
          decoration: const BoxDecoration(shape: BoxShape.circle, color: ink),
          child: _playButton(
            app,
            DesktopPalette.background,
            size: button,
            glyphSize: 32,
            animateGlyph: true,
          ),
        ),
        _nextButton(app, ink, size: 44, glyphSize: 30),
        if (queue)
          _PlayerButton(
            '收起播放队列',
            onCloseQueue,
            color: DesktopPalette.gold,
            glyph: _Glyph.queue,
          )
        else
          _QueueHandle(
            app,
            child: _PlayerButton(
              '播放队列',
              () => app.go(PageId.queue),
              color: ink,
              glyph: _Glyph.queue,
            ),
          ),
      ],
    );
    final actions = Row(
      mainAxisSize: wide ? MainAxisSize.min : MainAxisSize.max,
      mainAxisAlignment: MainAxisAlignment.spaceEvenly,
      children: [
        _lyricModeButton(
          focused,
          track == null ? null : onLyrics,
          activeColor: DesktopPalette.gold,
        ),
        if (hasTranslation)
          _translationToggle(app, activeColor: DesktopPalette.gold),
        _PlayerButton(
          '音乐口味',
          () => app.go(PageId.taste),
          color: ink,
          glyph: _Glyph.taste,
        ),
      ],
    );
    final progress = _phoneSeekTarget(
      _ElasticProgress(
        key: ValueKey((track?.key, app.clock)),
        app: app,
        color: ink,
        lyricAt: timing.lyricAt,
      ),
    );
    if (wide) {
      // Let the glass meet the window edges while keeping every tap target
      // clear of cutouts. Only the glass is clipped, not the elastic cord.
      return Stack(
        clipBehavior: Clip.none,
        children: [
          const Positioned.fill(
            child: ClipRRect(
              borderRadius: BorderRadius.vertical(top: Radius.circular(22)),
              child: DesktopGlass.transport(),
            ),
          ),
          SafeArea(
            top: false,
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 14),
              child: LayoutBuilder(
                builder: (context, box) {
                  // Allow for all five transport and three action buttons
                  // even before translation metadata arrives. Keeping the
                  // height stable also fixes the Hero's landing position.
                  const controlsWidth = 8 * 44.0;
                  const identityWidth = 184.0;
                  final width = box.maxWidth;
                  final stacked =
                      width < controlsWidth + identityWidth + 48 + 176;
                  final inset = stacked ? 3.0 : 10.0;
                  return Padding(
                    padding: EdgeInsets.symmetric(vertical: inset),
                    child: width >= controlsWidth + identityWidth + 16
                        ? _horizontalControls(
                            stacked: stacked,
                            titleWidth: (width * .24).clamp(
                              identityWidth,
                              278.0,
                            ),
                            title: identity,
                            transport: transport,
                            progress: progress,
                            actions: actions,
                          )
                        : SingleChildScrollView(
                            clipBehavior: Clip.none,
                            scrollDirection: Axis.horizontal,
                            primary: false,
                            child: SizedBox(
                              width: math.max(controlsWidth, width),
                              child: Column(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  Row(
                                    children: [
                                      const SizedBox(width: 2),
                                      SizedBox(
                                        width: identityWidth,
                                        child: identity,
                                      ),
                                      const SizedBox(width: 6),
                                      Expanded(child: progress),
                                    ],
                                  ),
                                  Row(
                                    mainAxisAlignment:
                                        MainAxisAlignment.spaceBetween,
                                    children: [transport, actions],
                                  ),
                                ],
                              ),
                            ),
                          ),
                  );
                },
              ),
            ),
          ),
        ],
      );
    }
    return DecoratedBox(
      decoration: BoxDecoration(
        color: DesktopPalette.rail,
        borderRadius: const BorderRadius.vertical(top: Radius.circular(26)),
        border: Border.all(color: const Color(0x20ffffff), width: .6),
      ),
      child: Padding(
        padding: EdgeInsets.fromLTRB(
          18,
          compact ? 6 : 14,
          18,
          MediaQuery.paddingOf(context).bottom + 3,
        ),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            identity,
            progress,
            transport,
            SizedBox(height: compact ? 2 : 7),
            actions,
          ],
        ),
      ),
    );
  }
}

extension _PhoneQueueLayout on _QueuePageState {
  Future<void> _loadQueueLyrics(
    DesktopLyricClock timing,
    Track track,
    Object? source,
  ) async {
    final app = widget.app;
    try {
      final payload = await app.lyrics(track);
      if (!mounted ||
          app.page != PageId.queue ||
          source != _queueLyrics ||
          source != (app.clock, app.current?.key, app.lyricVersion) ||
          timing._document != null) {
        return;
      }
      timing.load(
        payload,
        app.durationMs > 0 ? app.durationMs : track.durationMs,
      );
    } on Exception {
      // Seeking remains available for tracks without a lyric document.
    }
  }

  Rect _phoneDockFrame(Size size) {
    final anchor = _queueTransition(context)!.phoneDock;
    if (anchor != null &&
        anchor.top > 0 &&
        anchor.right <= size.width &&
        anchor.bottom <= size.height) {
      return anchor;
    }
    final safe = MediaQuery.paddingOf(context);
    final left = phoneLandscape(context) ? phoneRailInset(context) : safe.left;
    return _phoneGlassInset.deflateRect(
      Rect.fromLTWH(
        left,
        size.height - phoneFooterHeight(context, widget.app),
        math.max(1.0, size.width - left - safe.right),
        phoneBarHeight(context),
      ),
    );
  }

  Widget _phoneQueue(
    BoxConstraints box,
    _QueueShelf shelf,
    _QueueList list,
    Animation<double> motion,
  ) {
    final app = widget.app;
    final wide = phoneLandscape(context);
    final timing = DesktopLyricClock.of(app)..sync();
    // A full-screen drawer suspends the dock and the player underneath it.
    // Keep the scrub preview on the current recording after a skip here.
    final current = app.current;
    if (current != null &&
        app.page == PageId.queue &&
        timing._document == null &&
        _queueLyrics != timing._identity) {
      _queueLyrics = timing._identity;
      unawaited(_loadQueueLyrics(timing, current, _queueLyrics));
    }
    final transfer = _queueTransition(context)!;
    final controls = ListenableBuilder(
      listenable: timing,
      builder: (_, _) => _PhoneTransport(
        app: app,
        onCloseQueue: _returnToPlayer,
        hasTranslation: timing._lines.any(_hasPhoneTranslation),
        onLyrics: () {
          if (_list) _showList(false);
          _playerShelf.currentState?._collapseToPlayer(
            onCentered: () => transfer._openPhonePlayer(app, lyrics: true),
          );
        },
      ),
    );
    final opacity = motion.drive(
      CurveTween(curve: const Interval(.04, .76, curve: Curves.easeInOut)),
    );
    final browser = LayoutBuilder(
      builder: (context, space) {
        final panel = FadeTransition(
          opacity: opacity,
          child: _catalogueContents(
            shelf,
            list,
            space.maxWidth,
            space.maxHeight,
            background: const ColoredBox(color: DesktopPalette.background),
          ),
        );
        // During touch-down the source route still owns the pointer. Project
        // one temporary shuttle on the same camera, then hand off to Hero.
        final start = transfer.previewStart;
        if (widget.lift == null ||
            start == null ||
            current == null ||
            transfer.previewing.value != current.key) {
          return panel;
        }
        final inset = _phoneRackInsets(context, space.biggest, full: true);
        final target = DiscFan.focusBounds(
          inset.deflateSize(space.biggest),
          phone: true,
        ).shift(inset.topLeft);
        final turns = DiscRotation.of(context);
        return Stack(
          fit: StackFit.expand,
          clipBehavior: Clip.none,
          children: [
            panel,
            AnimatedBuilder(
              animation: Listenable.merge([motion, turns]),
              child: DiscFace(current),
              builder: (_, print) {
                final t = motion.value;
                return Positioned.fromRect(
                  rect: Rect.lerp(start, target, t)!,
                  child: _DiscFlight(
                    startAsDisc: true,
                    progress: 1 - t,
                    visible: transfer.previewArc,
                    spin:
                        (turns.value - turns.value.round()) *
                        2 *
                        math.pi *
                        (1 - t),
                    child: print!,
                  ),
                );
              },
            ),
          ],
        );
      },
    );
    final transport = FadeTransition(
      opacity: opacity,
      child: SafeArea(
        top: false,
        bottom: false,
        left: !wide,
        right: !wide,
        child: controls,
      ),
    );
    // The artwork owns the entire window including the camera cutout. Only
    // foreground controls and the index are inset by the system safe area.
    return Material(
      type: MaterialType.transparency,
      child: Column(
        children: [
          Expanded(child: browser),
          transport,
        ],
      ),
    );
  }
}

EdgeInsets _phoneRackInsets(
  BuildContext context,
  Size size, {
  required bool full,
}) {
  final safe = full
      ? MediaQuery.paddingOf(context).copyWith(bottom: 0)
      : EdgeInsets.zero;
  final usable = safe.deflateSize(size);
  return safe + DiscCatalogOverlay.phoneFanInsets(usable);
}

double _phonePopupHeight(BuildContext context, Rect dock) {
  final available = math.max(
    1.0,
    dock.top - MediaQuery.paddingOf(context).top - 10,
  );
  return math.min(available, (dock.width * 1.18).clamp(310.0, 490.0));
}

// Keep the initiating pointer on its route until release. Pushing during a
// drag would cancel that pointer. Hand the same live shelf to Navigator once
// it reaches the top, so there is no second slide or duplicate artwork load.
class _QueueHandle extends StatefulWidget {
  const _QueueHandle(this.app, {this.dock, required this.child});
  final BuildContext? dock;
  final Pipo app;
  final Widget child;

  @override
  State<_QueueHandle> createState() => _QueueHandleState();
}

class _QueueHandleState extends State<_QueueHandle>
    with SingleTickerProviderStateMixin {
  late final _lift = AnimationController(vsync: this);
  OverlayEntry? _overlay;
  GlobalKey? _shelf;
  PageId? _source;
  _DesktopQueueTransitionState? _host;
  double _travel = 1;
  bool _settling = false;
  PhoneViewport? _startViewport;

  bool get _moved => _startViewport != _host?._viewport;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final enabled = TickerMode.valuesOf(context).enabled;
    // The dock lives inside a SafeArea. Its overlay host still sees the
    // original insets even when rotating between the two landscape sides.
    MediaQuery.sizeOf(context);
    if (_source != null && (!enabled || _moved)) {
      _lift.stop();
      _remove();
    }
  }

  void _remove() {
    _overlay?.remove();
    _overlay?.dispose();
    _overlay = null;
    _shelf = null;
    _source = null;
    _settling = false;
    final host = _host;
    _host = null;
    _startViewport = null;
    if (host != null && host.mounted && host.previewing.value != null) {
      host.previewStart = null;
      if (SchedulerBinding.instance.schedulerPhase ==
          SchedulerPhase.persistentCallbacks) {
        scheduleMicrotask(() {
          if (host.mounted && host.previewStart == null) {
            host.previewing.value = null;
          }
        });
      } else {
        host.previewing.value = null;
      }
    }
  }

  void _move(DragUpdateDetails event) {
    final app = widget.app;
    if (_settling || _source == null) return;
    if (_moved || app.page != _source || app.page == PageId.queue) {
      _remove();
      return;
    }
    final next = (_lift.value - event.delta.dy / _travel).clamp(0.0, 1.0);
    if (next == 0 && _overlay == null) return;
    _lift.value = next;
    if (_overlay != null || MediaQuery.disableAnimationsOf(context)) return;
    _shelf = GlobalKey();
    if (_source == PageId.player) _host?.beginPreview();
    final panel = QueuePage(
      app,
      key: _shelf,
      roomPlayback: app.externalPlayback,
      overPlayer: _source == PageId.player,
      lift: _lift,
    );
    _overlay = OverlayEntry(
      builder: (_) => Positioned.fill(
        child: ExcludeSemantics(child: IgnorePointer(child: panel)),
      ),
    );
    Overlay.of(context).insert(_overlay!);
  }

  Future<void> _finish(double speed, {bool canceled = false}) async {
    if (_source == null || _settling) return;
    _settling = true;
    final app = widget.app;
    final open =
        !canceled &&
        !_moved &&
        speed < 620 &&
        (_lift.value > .23 || (speed < -620 && _lift.value > .013));
    if (_overlay != null) {
      try {
        final target = open ? 1.0 : 0.0;
        final duration = _source == PageId.player
            ? (open ? 740 : 560)
            : (open ? 420 : 325);
        await _lift
            .animateTo(
              target,
              curve: Curves.easeOutCubic,
              duration: Duration(
                milliseconds: (duration * (target - _lift.value).abs()).round(),
              ),
            )
            .orCancel;
      } on TickerCanceled {
        return;
      }
    }
    if (!mounted) return;
    final commit =
        open &&
        !_moved &&
        app.page == _source &&
        _host?._visibleRoute == true &&
        ModalRoute.isCurrentOf(context) == true;
    if (commit) _queueTransition(context)?.liftedQueue = _shelf;
    _remove();
    if (commit) app.go(PageId.queue);
  }

  @override
  void dispose() {
    _remove();
    _lift.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => GestureDetector(
    excludeFromSemantics: true,
    onVerticalDragStart: (_) {
      if (_settling || _overlay != null || widget.app.page == PageId.queue) {
        return;
      }
      _lift.reset();
      _source = widget.app.page;
      _host = _queueTransition(context);
      _startViewport = _host?._viewport;
      if (widget.dock case final view?) _host?.captureDock(view);
      final dock = _host?.phoneDock;
      _travel = _source == PageId.player || dock == null
          ? MediaQuery.sizeOf(context).height
          : _phonePopupHeight(context, dock);
    },
    onVerticalDragUpdate: _move,
    onVerticalDragEnd: (event) => _finish(event.primaryVelocity ?? 0),
    onVerticalDragCancel: () => _finish(0, canceled: true),
    child: widget.child,
  );
}
