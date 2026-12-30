part of '../player.dart';

// In focus mode a small, still tappable arc stays above the transport.
const _phoneFocusedArc = .127;
const _portraitPanelCorners = BorderRadius.vertical(top: Radius.circular(26));
const _landscapePanelCorners = BorderRadius.vertical(top: Radius.circular(22));
const _phoneQueueReveal = Interval(.04, .76, curve: Curves.easeInOut);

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
  bool get _opaque => (widget.motion?.value ?? 0) >= _phoneQueueReveal.end;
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

bool _hasPhoneTranslation(_Lyric line) =>
    line.translation.isNotEmpty ||
    line.roman.isNotEmpty ||
    line.companions.any(_hasPhoneTranslation);

extension _PhonePlayerLayout on _PlayerPageState {
  Widget _phoneStage(
    double width,
    double height, {
    required bool wide,
    required bool focused,
  }) {
    final app = _app;
    // Both columns are already visible in landscape. Leave any portrait
    // transition out of the disc geometry, lyric viewport and HDR state.
    final focus = wide ? null : _content;
    final VoidCallback? toggleFocus = wide
        ? null
        : () => _setLyrics(!_immersive);
    final safe = MediaQuery.paddingOf(context);
    // The print can bleed off the left edge. Only text and touch targets
    // need to stay inside the cutout, whichever side it is on.
    final columnLeft = wide ? width * .478 : 0.0;
    final headerLeft = 10.0 + (wide ? safe.left : 0.0);
    final headerRight = 10.0 + (wide ? safe.right : 0.0);
    final transition = _queueTransition(context)!;
    final art = transition.displayedTrack(app) ?? app.artworkTrack;
    final palette = _sample?.roomPalette ?? _emptyRoom;
    final reduce = MediaQuery.disableAnimationsOf(context);
    // Opaque routes disable the inherited ticker. The full queue is an
    // exception: it keeps the transport live but covers the stage once open.
    final queue = app.page == PageId.queue;
    final stageVisible =
        TickerMode.valuesOf(context).enabled &&
        !(queue && (_coveringRoute?.isCompleted ?? true));
    final active =
        stageVisible &&
        _menuTrackKey == null &&
        _hdrRouteReady &&
        PhoneRouteFocus.isCurrent(context);
    widget.onKeepScreenOn?.call(
      this,
      stageVisible && app.page == PageId.player && app.playing,
    );
    final route = _routeAnimation ?? kAlwaysCompleteAnimation;
    final animateArt = stageVisible && (_enteredPlayer || route.isCompleted);
    final turns = Listenable.merge([
      ?focus,
      transition._moving,
      transition.previewMotion,
      transition.previewing,
      assistantActivity(app),
    ]);
    bool clear() =>
        active &&
        transition._moving.value == null &&
        transition.previewMotion.value == null &&
        !assistantActive(app);
    bool inQueue() =>
        app.page == PageId.queue ||
        (transition.phoneCatalogue != null &&
            (_coveringRoute?.isAnimating ?? false));
    final title = playlistQueueTitles[app.queue] ?? app.current?.album ?? '';
    final header = Padding(
      padding: EdgeInsets.only(left: headerLeft, right: headerRight),
      child: Row(
        children: [
          _PlayerButton(
            focused ? '退出歌词聚焦' : '收起播放器',
            wide ? app.back : _collapse,
            glyph: _Glyph.down,
            color: ink,
          ),
          if (wide)
            SizedBox(
              width: math.max(
                0.0,
                columnLeft + _phoneLandscapeLyricInset - headerLeft - 44,
              ),
            ),
          Expanded(
            child: Text(
              title,
              textAlign: wide ? TextAlign.left : TextAlign.center,
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: const TextStyle(color: Colors.white60, fontSize: 13),
            ),
          ),
          if (wide)
            _PlayerButton(
              '返回竖屏',
              () => unawaited(app.returnToPortrait()),
              glyph: _Glyph.portrait,
              color: ink,
              glyphSize: 23,
            ),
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
              final gap = wide ? (w * .034).clamp(12.0, 34.0) : 0.0;
              final diameter = wide
                  ? math.min(w * .56, h * .96 / _visibleDisc)
                  : math.min(w * 1.13, h * 1.34);
              // Lift the centre hole clear of the landscape controls, stopping
              // at the header on shorter screens.
              final restingArc = wide
                  ? math.min(.5 + 34 / diameter, h / diameter)
                  : _visibleDisc;
              final lyricWidth = wide
                  ? math.max(1.0, w - columnLeft - headerRight)
                  : w;
              // Use a little of the header's lower whitespace. Move the fade
              // and highlight layer with the text, keeping the same type size
              // and the same bottom edge above the transport.
              final lyricLift = wide && _lyrics.isNotEmpty ? 6.0 : 0.0;
              double arc() => focus == null
                  ? restingArc
                  : ui.lerpDouble(restingArc, _phoneFocusedArc, focus.value)!;
              Rect discFrame(double visible) => Rect.fromLTWH(
                wide ? columnLeft - gap - diameter : (w - diameter) / 2,
                h - diameter * visible,
                diameter,
                diameter,
              );
              // Paint the actual print under the glass. The transport's
              // rounded mask, rather than a rectangular stage, reveals it.
              return Stack(
                fit: StackFit.expand,
                clipBehavior: Clip.none,
                children: [
                  AnimatedBuilder(
                    animation: turns,
                    builder: (_, _) {
                      final visible = arc();
                      final settled = clear() && focus?.isAnimating != true;
                      // Keep the lyric column clear of the exposed rim, even
                      // during focus and its reverse animation.
                      final left = columnLeft;
                      final clip = discFrame(
                        visible,
                      ).shift(Offset(-left, lyricLift));
                      return Positioned(
                        left: left,
                        width: lyricWidth,
                        top: -lyricLift,
                        bottom: 0,
                        child: FractionalTranslation(
                          translation: !wide && _lyrics.isEmpty
                              ? Offset(0, -diameter * visible / (2 * h))
                              : Offset.zero,
                          child: _QueueLyricCover(
                            motion:
                                transition.previewMotion.value ??
                                (inQueue() ? _coveringRoute : null),
                            child: _lines(
                              palette,
                              wide,
                              visible: stageVisible,
                              focus: focus?.value ?? 0,
                              typeWindow: wide
                                  ? h / (h + lyricLift)
                                  : (1 - diameter * visible / h).clamp(
                                      0.0,
                                      1.0,
                                    ),
                              settled: settled,
                              foregroundDisc:
                                  art != null && settled && clip.right > 0
                                  ? clip
                                  : null,
                            ),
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
                        final preview = transition.previewing.value == art.key;
                        return Positioned.fromRect(
                          rect: discFrame(visible),
                          child: _phoneDiscVisibility(
                            hidden:
                                (!wide && preview) || _menuTrackKey == art.key,
                            child: Semantics(
                              label: wide
                                  ? art.title
                                  : (focused ? '退出歌词聚焦' : '聚焦歌词'),
                              button: wide ? null : true,
                              onTap: toggleFocus,
                              onLongPress: () => _discActions(art),
                              child: GestureDetector(
                                key: ValueKey(art.key),
                                excludeFromSemantics: true,
                                onTap: toggleFocus,
                                onDoubleTap: () => app.go(PageId.chat),
                                onLongPress: () => _discActions(art),
                                onSecondaryTap: () => _discActions(art),
                                child: _PlayingDisc(
                                  key: transition.target,
                                  track: art,
                                  tag: _discTag(art),
                                  visible: visible,
                                  underTransportOnly:
                                      wide && (preview || inQueue()),
                                  playing: app.playing,
                                  active:
                                      animateArt &&
                                      !reduce &&
                                      !preview &&
                                      _menuTrackKey != art.key &&
                                      transition._moving.value == null,
                                  hdrActive:
                                      landed && focus?.isAnimating != true,
                                ),
                              ),
                            ),
                          ),
                        );
                      },
                    ),
                  if (!focused && active) ...[
                    Positioned(
                      left: 18 + (wide ? safe.left : 0),
                      right: 18 + (wide ? safe.right : 0),
                      bottom: 10,
                      child: Center(child: AssistantCaption(app)),
                    ),
                    if (!app.pref('hideAiPetOrb', true) &&
                        !assistantActive(app))
                      Positioned(
                        right: 12 + (wide ? safe.right : 0),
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
    // During a pop app.page already points at the player. Hold the foreground
    // until its covering route finishes, including an interrupted back drag.
    final queueFlight = inQueue() && (_coveringRoute?.isAnimating ?? false);
    final controls = CompositedTransformTarget(
      link: transition.phoneTransport,
      child: ValueListenableBuilder(
        valueListenable: transition.previewMotion,
        builder: (_, preview, child) => _PhoneTransportPlane(
          aboveFlight: preview != null || queueFlight,
          child: child!,
        ),
        child: _TransportEntrance(
          route: route,
          moving: transition._moving,
          child: _PhoneTransport(
            app: app,
            focused: focused,
            liftSeek: queue && !queueFlight,
            lyrics: _loadingLyrics ? null : _lyrics,
            onMore: (track) {
              if (queue) {
                transition.phoneCatalogue?._playingActions(track);
              } else {
                _discActions(track);
              }
            },
            onLyrics: queue && !wide
                ? () => transition.phoneCatalogue?._returnToLyrics(!_immersive)
                : toggleFocus,
            onQueue: () {
              if (queue) {
                transition.phoneCatalogue?._returnToPlayer();
              } else {
                app.go(PageId.queue);
              }
            },
          ),
        ),
      ),
    );
    final player = Stack(
      fit: StackFit.expand,
      children: [
        _ListeningRoom(
          palette: palette,
          sample: _sample,
          size: Size(width, height),
          active: animateArt,
          playing: app.playing,
          clearance: Offset(wide ? columnLeft / width : .49, .4),
        ),
        SafeArea(
          // The landscape status bar is hidden. Ignore a stale status inset
          // while rotating, but keep any real cutout along the top edge.
          top:
              !wide ||
              MediaQuery.displayFeaturesOf(context).any(
                (feature) =>
                    feature.type == ui.DisplayFeatureType.cutout &&
                    feature.bounds.top <= 0 &&
                    feature.bounds.bottom > 0,
              ),
          bottom: false,
          left: !wide,
          right: !wide,
          child: Column(
            children: [
              Expanded(
                child: ExcludeSemantics(excluding: queue, child: stage),
              ),
              controls,
            ],
          ),
        ),
      ],
    );
    return PlayerHighRefresh.wrap(
      player,
      enabled:
          stageVisible &&
          !reduce &&
          app.playing &&
          (art != null || _lyrics.isNotEmpty),
    );
  }
}

// Reserve the final panel height immediately. Hero therefore measures its
// real landing slot before the slide starts, even when the lyric loads late.
class _TransportEntrance extends StatusTransitionWidget {
  const _TransportEntrance({
    required Animation<double> route,
    required this.moving,
    required this.child,
  }) : super(animation: route);
  final ValueListenable<String?> moving;
  final Widget child;

  @override
  Widget build(BuildContext context) {
    if (MediaQuery.disableAnimationsOf(context)) return child;
    // The panel needs the landing status, not every step of the CD flight.
    // Its own tween still runs at the display's full refresh rate.
    return ValueListenableBuilder(
      valueListenable: moving,
      child: child,
      builder: (_, source, content) {
        final landed = animation.isCompleted && source == null;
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
                // Keep the landing geometry while the panel is fully below
                // the window. Resume the glass and clock on its first pixel.
                child: Visibility.maintain(
                  visible: value > 0,
                  child: TickerMode(enabled: value > 0, child: panel!),
                ),
              ),
            ),
          ),
        );
      },
    );
  }
}

// Only mute the hidden source. The overlay follows the shared rotation above
// this subtree, including while a long press or a queue preview is held.
Widget _phoneDiscVisibility({required bool hidden, required Widget child}) =>
    Opacity(
      opacity: hidden ? 0 : 1,
      child: TickerMode(enabled: !hidden, child: child),
    );

// The dock shows a small, rotating print.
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
    child: _phoneDiscVisibility(hidden: _raised, child: widget.child),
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
    required this.onMore,
    required this.onQueue,
    required this.focused,
    required this.liftSeek,
    required this.lyrics,
  });

  final Pipo app;
  final ValueChanged<Track> onMore;
  final VoidCallback? onLyrics;
  final VoidCallback onQueue;
  final bool focused, liftSeek;
  final List<_Lyric>? lyrics;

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
    final queue = app.page == PageId.queue;
    // The lyric viewport rests under the catalogue. Scrubbing still follows
    // the player's own document, including after a skip with the queue open.
    final timing = DesktopLyricClock.of(app).._sync(queue ? lyrics : null);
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
        if (!wide && track != null) ...[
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
            () => onMore(track),
            color: ink,
            icon: Icons.more_horiz_rounded,
          ),
        ],
      ],
    );
    final queueButton = _QueueHandle(
      app,
      child: _PlayerButton(
        queue ? '收起播放队列' : '播放队列',
        onQueue,
        color: queue ? DesktopPalette.gold : ink,
        selected: queue,
        colorOnly: true,
        glyph: _Glyph.queue,
      ),
    );
    final transport = wide
        ? _horizontalPlayback(app, skipSize: 44)
        : Row(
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
                decoration: const BoxDecoration(
                  shape: BoxShape.circle,
                  color: ink,
                ),
                child: _playButton(
                  app,
                  DesktopPalette.background,
                  size: compact ? 49 : 57,
                  glyphSize: 32,
                  animateGlyph: true,
                ),
              ),
              _nextButton(app, ink, size: 44, glyphSize: 30),
              queueButton,
            ],
          );
    final hasTranslation = lyrics?.any(_hasPhoneTranslation) == true;
    final persistentActions = <Widget>[
      if (wide) queueButton,
      _PlayerButton(
        '音乐口味',
        () => app.go(PageId.taste),
        color: ink,
        glyph: _Glyph.taste,
      ),
    ];
    final actions = Row(
      mainAxisSize: wide ? MainAxisSize.min : MainAxisSize.max,
      mainAxisAlignment: MainAxisAlignment.spaceEvenly,
      children: [
        if (onLyrics != null)
          _lyricModeButton(
            focused,
            track == null ? null : onLyrics,
            activeColor: DesktopPalette.gold,
          ),
        if (hasTranslation)
          _translationToggle(app, activeColor: DesktopPalette.gold),
        ...persistentActions,
      ],
    );
    final progress = _phoneSeekTarget(
      _ElasticProgress(
        key: ValueKey((track?.key, app.clock)),
        app: app,
        color: ink,
        // While the whole transport is in front, the spring travels with it.
        aboveQueue: liftSeek,
        lyricAt: timing.lyricAt,
      ),
    );
    // Both layouts use the current album's glass. Clip only the material so
    // the elastic seek preview can still extend above the panel.
    final glass = Positioned.fill(
      child: wide
          ? const DesktopGlass.transport(clipRadius: _landscapePanelCorners)
          : const DesktopGlass.transport(clipRadius: _portraitPanelCorners),
    );
    if (wide) {
      final safe = MediaQuery.paddingOf(context);
      // Only protect exposed bottom corners. A cutout side already has its
      // own SafeArea, and lifting the row above the gesture bar helps too.
      final corner = math.max(0.0, 22.0 - safe.bottom);
      return Stack(
        clipBehavior: Clip.none,
        children: [
          glass,
          SafeArea(
            top: false,
            minimum: EdgeInsets.only(
              left: safe.left == 0 ? corner : 0,
              right: safe.right == 0 ? corner : 0,
              bottom: 3,
            ),
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 14),
              child: LayoutBuilder(
                builder: (context, box) {
                  // Optional actions take their actual width from the seek
                  // bar. Late lyrics must not move the disc's landing slot.
                  const button = 44.0;
                  final controlsWidth = (3 + persistentActions.length) * button;
                  const identityWidth = 124.0;
                  final width = box.maxWidth;
                  // Allow for both time labels and a draggable track even
                  // with long recordings or enlarged system text.
                  final timeSize = MediaQuery.textScalerOf(context).scale(12);
                  final digits = _playTime(app.durationMs).length;
                  final minSeek = math.max(132.0, 64 + digits * 1.4 * timeSize);
                  final rowWidth =
                      controlsWidth + (hasTranslation ? button : 0);
                  final room = width - controlsWidth - 48 - minSeek;
                  final stacked = room < identityWidth;
                  // On short phones compress the title once, not the whole
                  // layout when a translation arrives. Expanded gets the
                  // entire freed button width whenever that button is absent.
                  final titleWidth = math.min(
                    (width * .205).clamp(identityWidth, 240.0),
                    math.max(identityWidth - button, room - button),
                  );
                  final fits =
                      width >=
                      math.max(controlsWidth + identityWidth + 16, minSeek);
                  return Padding(
                    padding: EdgeInsets.only(top: stacked ? 3 : 4),
                    child: fits
                        ? _horizontalControls(
                            stacked: stacked,
                            titleWidth: titleWidth,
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
                              width: math.max(
                                math.max(rowWidth, identityWidth + 8 + minSeek),
                                width,
                              ),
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
    return Stack(
      clipBehavior: Clip.none,
      children: [
        glass,
        Padding(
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
      ],
    );
  }
}

// Retain only the stationary under-glass strip when the queue covers the
// player. The moving disc has its own layer and never inherits this mask.
class _UnderPhoneTransport extends CustomClipper<Rect> {
  const _UnderPhoneTransport(this.visible);
  final double visible;

  @override
  Rect getClip(Size size) =>
      Rect.fromLTRB(0, visible * size.height, size.width, size.height);

  @override
  bool shouldReclip(_UnderPhoneTransport old) => visible != old.visible;
}

// Keep the rack clear of the live controls underneath the queue.
class _AbovePhoneTransport extends CustomClipper<Path> {
  const _AbovePhoneTransport(this.panel, this.corners);
  final Rect panel;
  final BorderRadius corners;

  @override
  Path getClip(Size size) => Path()
    ..fillType = PathFillType.evenOdd
    ..addRect(Offset.zero & size)
    ..addRRect(corners.toRRect(panel));

  @override
  bool shouldReclip(_AbovePhoneTransport old) =>
      panel != old.panel || corners != old.corners;
}

// The route Hero and the drag preview both paint in the inner Navigator's
// overlay. Keep a single live transport in the player's layout and hit tree.
// Only its composited paint moves above the flight, so the glass still samples
// the moving rim and the initiating drag never changes gesture recognizers.
class _PhoneTransportPlane extends StatefulWidget {
  const _PhoneTransportPlane({required this.aboveFlight, required this.child});
  final bool aboveFlight;
  final Widget child;

  @override
  State<_PhoneTransportPlane> createState() => _PhoneTransportPlaneState();
}

class _PhoneTransportPlaneState extends State<_PhoneTransportPlane> {
  final _panel = GlobalKey();

  @override
  Widget build(BuildContext context) => Stack(
    fit: StackFit.passthrough,
    clipBehavior: Clip.none,
    children: [
      Visibility.maintain(
        visible: !widget.aboveFlight,
        child: RepaintBoundary(key: _panel, child: widget.child),
      ),
      if (widget.aboveFlight)
        Positioned.fill(
          child: _PhoneQueuePaint(child: _TransportPaint(_panel)),
        ),
    ],
  );
}

class _TransportPaint extends LeafRenderObjectWidget {
  const _TransportPaint(this.panel);
  final GlobalKey panel;

  @override
  RenderBox createRenderObject(BuildContext context) =>
      _RenderTransportPaint(panel);
}

class _RenderTransportPaint extends RenderBox {
  _RenderTransportPaint(this.panel);
  final GlobalKey panel;

  @override
  bool get alwaysNeedsCompositing => true;

  @override
  bool get sizedByParent => true;

  @override
  Size computeDryLayout(BoxConstraints constraints) => constraints.biggest;

  @override
  void paint(PaintingContext context, Offset offset) {
    final layer = panel.currentContext?.findRenderObject();
    if (layer is RenderBox && layer.attached && layer.hasSize) {
      context.paintChild(layer, offset);
    }
  }
}

// The same root overlay also keeps the elastic seek preview above the rack.
class _PhoneQueuePaint extends StatefulWidget {
  const _PhoneQueuePaint({required this.child});
  final Widget child;

  @override
  State<_PhoneQueuePaint> createState() => _PhoneQueuePaintState();
}

class _PhoneQueuePaintState extends State<_PhoneQueuePaint> {
  final _portal = OverlayPortalController()..show();

  @override
  Widget build(BuildContext context) => OverlayPortal.overlayChildLayoutBuilder(
    controller: _portal,
    overlayLocation: OverlayChildLocation.rootOverlay,
    overlayChildBuilder: (_, info) => Positioned.fromRect(
      rect: MatrixUtils.transformRect(
        info.childPaintTransform,
        Offset.zero & info.childSize,
      ),
      child: IgnorePointer(child: widget.child),
    ),
    child: const SizedBox.expand(),
  );
}

extension _PhoneQueueLayout on _QueuePageState {
  Widget _aboveTransport(BoxConstraints box, Widget catalogue) {
    final panel = _phoneHost!.phoneTransport.leaderSize;
    if (panel == null) return catalogue;
    final wide = phoneLandscape(context);
    // A change of the system bars can resize the controls without rotating.
    final safe = MediaQuery.paddingOf(context);
    final origin = Offset(wide ? 0 : safe.left, box.maxHeight - panel.height);
    return ClipPath(
      clipper: _AbovePhoneTransport(
        origin & panel,
        // In landscape the room and CD already paint behind the glass.
        // Stop the queue cover at the seam so it cannot fill those corners.
        wide ? BorderRadius.zero : _portraitPanelCorners,
      ),
      child: Padding(
        padding: EdgeInsets.only(bottom: panel.height),
        child: catalogue,
      ),
    );
  }

  void _returnToLyrics(bool focused) {
    final app = widget.app;
    if (app.page != PageId.queue) return;
    if (_list) _showList(false);
    _playerShelf.currentState?._collapseToPlayer(
      onCentered: () => _phoneHost?._openPhonePlayer(app, lyrics: focused),
    );
  }

  void _playingActions(Track track) {
    final app = widget.app;
    if (app.page != PageId.queue || app.current?.key != track.key) return;
    if (_list) _showList(false);
    // The user can be browsing a different disc. Centre the playing
    // occurrence before using its live rim as the action menu's origin.
    _playerShelf.currentState?._discActions(
      app.index,
      displayedQueue: app.queue,
    );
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
    _QueueShelf shelf,
    _QueueList list,
    Animation<double> motion,
  ) {
    final opacity = motion.drive(CurveTween(curve: _phoneQueueReveal));
    return LayoutBuilder(
      builder: (context, space) => FadeTransition(
        opacity: opacity,
        child: _catalogueContents(
          shelf,
          list,
          space.maxWidth,
          space.maxHeight,
          background: const ColoredBox(color: DesktopPalette.background),
        ),
      ),
    );
  }

  Widget _phoneQueueLayer(BoxConstraints box, Widget catalogue) {
    final panel = _aboveTransport(box, catalogue);
    final current = widget.app.artworkTrack;
    final transfer = _phoneHost!;
    final start = transfer.previewStart;
    final motion = widget.lift;
    if (motion == null ||
        start == null ||
        current == null ||
        transfer.previewing.value != current.key) {
      return panel;
    }
    // Only the catalogue is cut around the controls. Project the shuttle
    // above that mask using the very same padded rack dimensions.
    final height = transfer.phoneTransport.leaderSize?.height ?? 0.0;
    final size = box.deflate(EdgeInsets.only(bottom: height)).biggest;
    final inset = _phoneRackInsets(context, size, full: true);
    final target = DiscFan.focusBounds(
      inset.deflateSize(size),
      phone: true,
    ).shift(inset.topLeft);
    final turns = DiscRotation.of(context);
    final angle = transfer.previewTurns;
    return Stack(
      fit: StackFit.expand,
      clipBehavior: Clip.none,
      children: [
        panel,
        AnimatedBuilder(
          // Holding the gesture fixes the projection, but not the live spin.
          // Keep one print and sample its angle once per frame in both cases.
          animation: motion,
          child: AnimatedBuilder(
            animation: Listenable.merge([motion, turns]),
            child: DiscFace(current, flight: motion),
            builder: (_, print) => Transform.rotate(
              angle: angle.sample(turns.value, 1 - motion.value) * 2 * math.pi,
              child: print,
            ),
          ),
          builder: (_, print) {
            final t = motion.value;
            return Positioned.fromRect(
              rect: Rect.lerp(start, target, t)!,
              child: IgnorePointer(
                child: DiscPlane.flight(
                  fromDisc: true,
                  progress: 1 - t,
                  movingRim: true,
                  child: print!,
                ),
              ),
            );
          },
        ),
      ],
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
  VoidCallback? _endSample;
  double _travel = 1;
  bool _settling = false;
  PhoneViewport? _startViewport;

  bool get _moved => _startViewport != _host?._viewport;

  @override
  void didUpdateWidget(_QueueHandle oldWidget) {
    super.didUpdateWidget(oldWidget);
    // A SafeArea can consume a swapped cutout without changing this
    // handle's own MediaQuery. Cancel the old preview before it settles.
    if (_source != null && _moved) {
      _lift.stop();
      _remove();
    }
  }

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
    _endSample?.call();
    _endSample = null;
    _overlay?.remove();
    _overlay?.dispose();
    _overlay = null;
    _shelf = null;
    _source = null;
    _settling = false;
    final host = _host;
    _host = null;
    _startViewport = null;
    if (host != null &&
        host.mounted &&
        identical(host.previewMotion.value, _lift)) {
      void clearPreview() {
        if (!host.mounted || !identical(host.previewMotion.value, _lift)) {
          return;
        }
        host.previewStart = null;
        host.previewing.value = null;
        host.previewMotion.value = null;
      }

      if (SchedulerBinding.instance.schedulerPhase ==
          SchedulerPhase.persistentCallbacks) {
        scheduleMicrotask(clearPreview);
      } else {
        clearPreview();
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
    if (_source == PageId.player) {
      _host?.beginPreview(_lift);
    }
    final panel = QueuePage(
      app,
      key: _shelf,
      roomPlayback: app.externalPlayback,
      overPlayer: _source == PageId.player,
      lift: _lift,
    );
    _overlay = OverlayEntry(
      builder: (_) {
        // A pointer update can arrive long after the last vsync when paused.
        // Start the sample in the first frame that actually builds the shelf.
        if (_source == PageId.player) {
          _endSample ??= _host?.widget.onQueueDrag?.call();
        }
        return Positioned.fill(
          child: ExcludeSemantics(child: IgnorePointer(child: panel)),
        );
      },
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
        _host?._currentRoute == true &&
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
