part of '../player.dart';

// In focus mode a small, still tappable arc stays above the transport.
const _phoneFocusedArc = .127;
const _portraitPanelCorners = BorderRadius.vertical(top: Radius.circular(26));
const _landscapePanelCorners = BorderRadius.vertical(top: Radius.circular(22));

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
    final active =
        _menuTrackKey == null &&
        _hdrRouteReady &&
        TickerMode.valuesOf(context).enabled &&
        (ModalRoute.isCurrentOf(context) ?? true);
    widget.onLandscapeLyrics?.call(this, active && wide && _lyrics.isNotEmpty);
    final route = _routeAnimation ?? kAlwaysCompleteAnimation;
    final turns = Listenable.merge([
      ?focus,
      transition._moving,
      transition.previewing,
      assistantActivity(app),
    ]);
    bool clear() =>
        active &&
        transition._moving.value == null &&
        transition.previewing.value == null &&
        !assistantActive(app);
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
                            focus: focus?.value ?? 0,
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
                        final preview = transition.previewing.value == art.key;
                        final inQueue =
                            app.page == PageId.queue ||
                            (transition.phoneCatalogue != null &&
                                (_coveringRoute?.isAnimating ?? false));
                        return Positioned.fromRect(
                          rect: discFrame(visible),
                          child: Opacity(
                            opacity:
                                (!wide && preview) || _menuTrackKey == art.key
                                ? 0
                                : 1,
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
                                      wide && (preview || inQueue),
                                  playing: app.playing,
                                  active: landed && !reduce,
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
    final queue = app.page == PageId.queue;
    final controls = CompositedTransformTarget(
      link: transition.phoneTransport,
      child: _TransportEntrance(
        route: route,
        moving: transition._moving,
        child: _PhoneTransport(
          app: app,
          focused: focused,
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
    );
    return Stack(
      fit: StackFit.expand,
      children: [
        _ListeningRoom(
          palette: palette,
          sample: _sample,
          size: Size(width, height),
          active: active,
          playing: app.playing,
          clearance: Offset(wide ? columnLeft / width : .49, .4),
        ),
        SafeArea(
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
                child: panel,
              ),
            ),
          ),
        );
      },
    );
  }
}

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
    required this.onMore,
    required this.onQueue,
    required this.focused,
    required this.lyrics,
  });

  final Pipo app;
  final ValueChanged<Track> onMore;
  final VoidCallback? onLyrics;
  final VoidCallback onQueue;
  final bool focused;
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
        if (lyrics?.any(_hasPhoneTranslation) == true)
          _translationToggle(app, activeColor: DesktopPalette.gold),
        if (wide) queueButton,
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
        aboveQueue: queue,
        lyricAt: timing.lyricAt,
      ),
    );
    // Both layouts use the current album's glass. Clip only the material so
    // the elastic seek preview can still extend above the panel.
    final glass = Positioned.fill(
      child: ClipRRect(
        borderRadius: wide ? _landscapePanelCorners : _portraitPanelCorners,
        child: const DesktopGlass.transport(),
      ),
    );
    if (wide) {
      return Stack(
        clipBehavior: Clip.none,
        children: [
          glass,
          SafeArea(
            top: false,
            // The gesture inset already provides the space below the row.
            minimum: const EdgeInsets.only(bottom: 3),
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 14),
              child: LayoutBuilder(
                builder: (context, box) {
                  // Reserve the full action row before translations load,
                  // so the record and open queue share a stable bottom edge.
                  const controlsWidth = 6 * 44.0;
                  const identityWidth = 124.0;
                  final width = box.maxWidth;
                  final stacked =
                      width < controlsWidth + identityWidth + 48 + 164;
                  return Padding(
                    padding: EdgeInsets.only(top: stacked ? 3 : 4),
                    child: width >= controlsWidth + identityWidth + 16
                        ? _horizontalControls(
                            stacked: stacked,
                            titleWidth: (width * .205).clamp(
                              identityWidth,
                              240.0,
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

// The spring and preview may extend above the panel, especially in landscape.
// Lift just their paint over the queue while the player keeps the pointer.
class _PhoneQueueSeekPaint extends StatefulWidget {
  const _PhoneQueueSeekPaint({required this.child});
  final Widget child;

  @override
  State<_PhoneQueueSeekPaint> createState() => _PhoneQueueSeekPaintState();
}

class _PhoneQueueSeekPaintState extends State<_PhoneQueueSeekPaint> {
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
    final opacity = motion.drive(
      CurveTween(curve: const Interval(.04, .76, curve: Curves.easeInOut)),
    );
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
          animation: Listenable.merge([motion, turns]),
          child: DiscFace(current, inFlight: true),
          builder: (_, print) {
            final t = motion.value;
            return Positioned.fromRect(
              rect: Rect.lerp(start, target, t)!,
              child: IgnorePointer(
                child: _DiscFlight(
                  startAsDisc: true,
                  progress: 1 - t,
                  spin: angle.sample(turns.value, 1 - t) * 2 * math.pi,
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
