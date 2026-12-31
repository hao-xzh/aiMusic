part of '../player.dart';

// The disc has a full square layout box. Its lower portion is behind the
// transport, including during a flight from the library or the queue.
const _visibleDisc = .445;
const _focusedDisc = .275;
const _spinPeriod = Duration(milliseconds: 44880);

bool _narrowPadPlayer(double width) => isPadDevice && width < 430;

// The floating dock sits in the usable window. The transport shares its
// top edge but extends the glass all the way under the home indicator.
Rect _playerDock(Size window, EdgeInsets safe) =>
    _dockFrame(safe.deflateSize(window)).shift(safe.topLeft);

double _desktopTransportTop(
  BuildContext context,
  Size window,
  EdgeInsets safe,
) {
  final dockTop = _playerDock(window, safe).top;
  if (!isPadDevice) return math.max(0.0, dockTop);
  final width = window.width - safe.horizontal;
  final narrow = _narrowPadPlayer(width);
  final stacked = stackedDesktopDock(width - desktopRailWidth);
  final scaler = MediaQuery.textScalerOf(context);
  // Keep the two-line title at the user's text size. All three consumers
  // (stage, folding transition and queue) must use the same top edge.
  final titleHeight =
      (scaler.scale(16) * 1.18).ceil() + (scaler.scale(12) * 1.18).ceil() + 4.0;
  final rows =
      titleHeight +
      (stacked ? _elasticProgressHeight : 0.0) +
      (narrow ? 44.0 : 0.0);
  final preferredTop = narrow ? window.height - safe.bottom - 144 : dockTop;
  return math.max(
    0.0,
    math.min(preferredTop, window.height - safe.bottom - rows),
  );
}

// Desktop and tablet stage geometry. Phones reserve a separate lyric column
// in landscape and share the same transport edge and record artwork.
double _stageDiscDiameter(double width, double height) =>
    math.min(width * .79, height * 1.035);

double _stageLyricWidth(double width) =>
    math.min(width * (width < 620 ? .83 : .685), 820.0);

// The route supplies a normalized exit even when a push is reversed midway.
// Scale around the transport's top edge, with a changing aperture rather
// than a different layout constraint on every frame. Hero flies above it.
Widget desktopPlayerTransition(
  BuildContext context,
  Widget child, {
  required double exposure,
  required double collapse,
}) {
  final size = MediaQuery.sizeOf(context);
  final safe = isPadDevice ? MediaQuery.paddingOf(context) : EdgeInsets.zero;
  final measured = isPadDevice && collapse > 0
      ? _queueTransition(context)?.dockBounds
      : null;
  final dock = measured ?? _playerDock(size, safe);
  final t = closeCurve.transform(collapse);
  final frame = Rect.lerp(Offset.zero & size, dock, t)!;
  final transportTop = _desktopTransportTop(context, size, safe);
  final anchor = ui.lerpDouble(transportTop, dock.top, t)!;
  final scale = size.isEmpty
      ? 1.0
      : math.max(
          frame.width / size.width,
          (frame.bottom - anchor) / (size.height - transportTop),
        );
  final x = frame.center.dx - size.width * scale / 2;
  final y = anchor - transportTop * scale;
  return _PlayerFold(
    stageScale: ((1 - t) / scale).clamp(0.0, 1.0),
    child: ClipRRect(
      clipBehavior: t > 0 ? Clip.antiAlias : Clip.none,
      clipper: _DockClip(frame, 19 * t),
      child: Transform(
        transform: Matrix4.diagonal3Values(scale, scale, 1)
          ..setTranslationRaw(x, y, 0),
        child: Opacity(
          opacity: exposure * (1 - _lyricReveal(t, .49, .97)),
          child: child,
        ),
      ),
    ),
  );
}

// The transport keeps its top edge. The stage above it fits into the
// remaining height as one layer, without laying out the lyrics again.
class _PlayerFold extends InheritedWidget {
  const _PlayerFold({required this.stageScale, required super.child});
  final double stageScale;

  @override
  bool updateShouldNotify(_PlayerFold oldWidget) =>
      stageScale != oldWidget.stageScale;
}

class _FoldingLayer extends StatelessWidget {
  const _FoldingLayer({this.covered = false, required this.child});
  final bool covered;
  final Widget child;

  @override
  Widget build(BuildContext context) {
    final fold = context.dependOnInheritedWidgetOfExactType<_PlayerFold>();
    return Transform.scale(
      alignment: Alignment.bottomCenter,
      scale: fold?.stageScale ?? 1,
      child: ExcludeSemantics(excluding: covered, child: child),
    );
  }
}

class _DockClip extends CustomClipper<RRect> {
  const _DockClip(this.frame, this.radius);
  final Rect frame;
  final double radius;

  @override
  RRect getClip(Size size) =>
      RRect.fromRectAndRadius(frame, Radius.circular(radius));

  @override
  bool shouldReclip(_DockClip oldClipper) =>
      frame != oldClipper.frame || radius != oldClipper.radius;
}

// Keep the stage's layout and hit testing above the controls, but let its
// rotating print paint through to the bottom of the window under the glass.
class _StageWindowClip extends CustomClipper<Rect> {
  const _StageWindowClip(this.height);
  final double height;

  @override
  Rect getClip(Size size) => Rect.fromLTWH(0, 0, size.width, height);

  @override
  bool shouldReclip(_StageWindowClip old) => height != old.height;
}

extension _DesktopPlayerLayout on _PlayerPageState {
  String _discTag(Track track) {
    final entry = widget.heroTag;
    // The home case is a departure point only. Return to the live dock,
    // including after the queue advanced or the user changed songs.
    if (_app.page == PageId.queue ||
        _enteredPlayer ||
        entry?.startsWith('mini:') == true ||
        track.key != _entryTrack) {
      return 'mini:${track.key}';
    }
    return entry ?? 'cover:${track.key}';
  }

  Widget _desktopStage(double width, double height) {
    final safe = isPadDevice ? MediaQuery.paddingOf(context) : EdgeInsets.zero;
    final usableWidth = math.max(1.0, width - safe.horizontal);
    final transportTop = _desktopTransportTop(
      context,
      Size(width, height),
      safe,
    );
    final compact = stackedDesktopDock(usableWidth - desktopRailWidth);
    final stageHeight = math.max(1.0, transportTop - safe.top);
    final diameter = _stageDiscDiameter(usableWidth, stageHeight);
    final lyricWidth = _stageLyricWidth(usableWidth);
    final lyricTop = math.max(
      isPadDevice ? math.min(36.0, stageHeight * .19) : 36.0,
      stageHeight * .068,
    );
    final toolbarTop = isPadDevice ? math.min(32.0, stageHeight * .17) : 32.0;
    // Keep the active line above the record as its visible arc changes.
    final lyricBottom = _lyrics.isEmpty
        ? math.min(stageHeight * .40, diameter * .356)
        : stageHeight * .065;
    final transition = _queueTransition(context);
    final shared =
        transition != null && defaultTargetPlatform != TargetPlatform.windows;
    final queue = shared && _app.page == PageId.queue;
    final queueMotion = queue || (shared && transition.playerCatalogue != null)
        ? _coveringRoute
        : null;
    final reduce = MediaQuery.disableAnimationsOf(context);
    final art = transition?.displayedTrack(_app) ?? _app.artworkTrack;
    final palette = _sample?.roomPalette ?? _emptyRoom;
    final route = _routeAnimation ?? kAlwaysCompleteAnimation;
    final controls = Stack(
      fit: StackFit.expand,
      clipBehavior: Clip.none,
      children: [
        const DesktopGlass.transport(),
        Padding(
          padding: safe.copyWith(top: 0),
          child: _desktopControls(usableWidth, compact, queue: queue),
        ),
      ],
    );
    return Stack(
      fit: StackFit.expand,
      clipBehavior: Clip.none,
      children: [
        Positioned.fill(
          child: _ListeningRoom(
            palette: palette,
            sample: _sample,
            size: Size(width, height),
            active: _hdrRouteReady,
            playing: _app.playing,
            clearance: Offset(
              (lyricWidth / 2 + 12) / width,
              (transportTop - diameter * .54) / height,
            ),
          ),
        ),
        Positioned(
          left: safe.left,
          top: safe.top,
          right: safe.right,
          height: stageHeight,
          child: _FoldingLayer(
            covered: queue,
            child: ClipRect(
              clipper: _StageWindowClip(height - safe.top),
              child: Stack(
                fit: StackFit.expand,
                clipBehavior: Clip.none,
                children: [
                  // Keep the upper edge soft without dimming the whole print.
                  const IgnorePointer(
                    child: DecoratedBox(
                      decoration: BoxDecoration(
                        gradient: LinearGradient(
                          begin: Alignment.topCenter,
                          end: Alignment.bottomCenter,
                          colors: [
                            Colors.transparent,
                            Color(0x0d000000),
                            Color(0x57000000),
                            Color(0x00000000),
                          ],
                          stops: [0, .36, .66, .96],
                        ),
                      ),
                    ),
                  ),
                  Positioned(
                    left: (usableWidth - lyricWidth) / 2,
                    width: lyricWidth,
                    top: lyricTop,
                    bottom: lyricBottom,
                    child: TweenAnimationBuilder<_CoverPalette>(
                      // The backdrop darkens its accent for legibility. The
                      // sweep needs the unmodified, optional sleeve accent.
                      tween: _PaletteTween(
                        _CoverPalette(
                          palette.first,
                          palette.middle,
                          palette.last,
                          palette.surface,
                          _sample?.squareTone.accent ?? Colors.transparent,
                        ),
                      ),
                      duration: reduce ? Duration.zero : _coverFade,
                      curve: Curves.fastOutSlowIn,
                      builder: (_, colors, _) => AnimatedBuilder(
                        animation: route,
                        builder: (_, _) {
                          final p = reduce
                              ? 1.0
                              : _lyricReveal(route.value, .26, 1);
                          return Transform.translate(
                            offset: Offset(0, (1 - p) * stageHeight * .10),
                            child: Transform.scale(
                              alignment: Alignment.topCenter,
                              scale: .93 + .07 * p,
                              child: _QueueLyricCover(
                                motion: queueMotion,
                                child: _lines(
                                  colors,
                                  true,
                                  reveal: p,
                                  settled: !_content.isAnimating,
                                ),
                              ),
                            ),
                          );
                        },
                      ),
                    ),
                  ),
                  // Keep the moving print in front of the trailing lines.
                  // Defer taps to its clipped face so the exposed corners
                  // still scroll and seek the underlying lyrics.
                  if (art != null)
                    AnimatedBuilder(
                      animation: Listenable.merge([
                        _content,
                        transition?._moving,
                      ]),
                      builder: (context, _) {
                        final landed =
                            _hdrRouteReady && transition?._moving.value == null;
                        final visible = ui.lerpDouble(
                          _visibleDisc,
                          _focusedDisc,
                          _content.value,
                        )!;
                        return Positioned(
                          left: (usableWidth - diameter) / 2,
                          top: stageHeight - diameter * visible,
                          width: diameter,
                          height: diameter,
                          child: Semantics(
                            button: true,
                            label: _immersive ? '退出歌词聚焦' : '聚焦歌词',
                            onTap: () => _setLyrics(!_immersive),
                            customSemanticsActions: {
                              const CustomSemanticsAction(
                                label: '打开音乐助手',
                              ): () =>
                                  _app.go(PageId.chat),
                            },
                            child: GestureDetector(
                              excludeFromSemantics: true,
                              onTap: () => _setLyrics(!_immersive),
                              onDoubleTap: () => _app.go(PageId.chat),
                              child: _PlayingDisc(
                                key: transition?.target,
                                track: art,
                                diameter: diameter,
                                playing: _app.playing,
                                active: landed,
                                tag: _discTag(art),
                                visible: visible,
                                hdrActive: landed && !_content.isAnimating,
                              ),
                            ),
                          ),
                        );
                      },
                    ),
                  if (isPadDevice &&
                      width < 680 &&
                      width <= height &&
                      !_immersive &&
                      _app.page == PageId.player)
                    ..._assistantDecorations(
                      stageHeight * .54,
                      captionBottom: 10,
                    ),
                  Positioned(
                    left: 20,
                    top: toolbarTop,
                    child: _PlayerButton(
                      _immersive ? '退出歌词聚焦' : '收起播放器',
                      _collapse,
                      color: Colors.white,
                      glyph: _Glyph.down,
                      glyphSize: 27,
                    ),
                  ),
                  Positioned(
                    right: 20,
                    top: toolbarTop,
                    child: Material(
                      type: MaterialType.transparency,
                      child: desktopSettingsButton(
                        () => _app.go(PageId.settings),
                        size: 44,
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
        Positioned(
          // The floating dock owns the bottom inset. The player's full-width
          // glass meets the window edge, sharing only its top with the dock.
          top: transportTop,
          bottom: 0,
          left: 0,
          right: 0,
          child: _layeredTransport(transition, child: controls),
        ),
      ],
    );
  }

  Widget _desktopControls(double width, bool compact, {required bool queue}) {
    final app = _app;
    final track = app.current;
    final timing = DesktopLyricClock.of(app);
    if (queue) timing._sync(_loadingLyrics ? null : _lyrics);
    final reduced = MediaQuery.disableAnimationsOf(context);
    final inset = (width * .029).clamp(14.0, 54.0);
    final title = AnimatedSwitcher(
      duration: reduced ? Duration.zero : const Duration(milliseconds: 240),
      child: Align(
        key: ValueKey(track?.key),
        alignment: Alignment.centerLeft,
        child: _TrackTitle(
          track: track,
          color: ink,
          dim: Colors.white60,
          titleSize: 16,
          subSize: 12,
          playingDolby: app.playingDolby,
        ),
      ),
    );
    final transport = _horizontalPlayback(app);
    final actions = Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        _lyricModeButton(
          _immersive,
          track == null
              ? null
              : queue
              ? () => _queueTransition(
                  context,
                )?.playerCatalogue?._returnToLyrics(!_immersive)
              : () => _setLyrics(!_immersive),
        ),
        if (_lyrics.any((line) => line.hasTranslation)) _translationToggle(app),
        _queueButton(ink),
        _PlayerButton(
          '音乐口味',
          () => app.go(PageId.taste),
          color: ink,
          glyph: _Glyph.taste,
        ),
        if (isPadDevice) _togetherButton(ink),
      ],
    );
    final progress = _ElasticProgress(
      app: app,
      color: ink,
      aboveQueue: queue,
      lyricAt: timing.lyricAt,
    );
    if (_narrowPadPlayer(width)) {
      return Padding(
        padding: EdgeInsets.symmetric(horizontal: inset),
        child: Column(
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            Row(
              children: [
                Expanded(child: title),
                transport,
              ],
            ),
            progress,
            actions,
          ],
        ),
      );
    }
    return Padding(
      padding: EdgeInsets.symmetric(horizontal: inset),
      child: _horizontalControls(
        stacked: compact,
        titleWidth: (width * .178).clamp(154.0, 344.0),
        title: title,
        transport: transport,
        progress: progress,
        actions: actions,
      ),
    );
  }
}

Widget _horizontalPlayback(Pipo app, {double skipSize = 40}) => Row(
  mainAxisSize: MainAxisSize.min,
  children: [
    _PlayerButton(
      '上一首',
      app.current == null ? null : app.previous,
      color: ink,
      glyph: _Glyph.previous,
      size: skipSize,
      glyphSize: 26,
    ),
    _playButton(app, ink, size: 44, glyphSize: 32, animateGlyph: true),
    _nextButton(app, ink, size: skipSize, glyphSize: 26),
  ],
);

// Keep the same visual order and seek target in both horizontal layouts.
Widget _horizontalControls({
  required bool stacked,
  required double titleWidth,
  required Widget title,
  required Widget transport,
  required Widget progress,
  required Widget actions,
}) => stacked
    ? Column(
        mainAxisAlignment: MainAxisAlignment.center,
        children: [
          progress,
          Row(
            children: [
              Expanded(child: title),
              const SizedBox(width: 10),
              transport,
              const SizedBox(width: 6),
              actions,
            ],
          ),
        ],
      )
    : Row(
        children: [
          SizedBox(width: titleWidth, child: title),
          const SizedBox(width: 14),
          transport,
          const SizedBox(width: 16),
          Expanded(child: progress),
          const SizedBox(width: 18),
          actions,
        ],
      );

// Keep an album-coloured wash while the first frame is being prepared.
class _ListeningRoom extends StatefulWidget {
  const _ListeningRoom({
    required this.palette,
    required this.sample,
    required this.size,
    required this.clearance,
    required this.active,
    required this.playing,
  });

  final _CoverPalette palette;
  final _ArtworkPixels? sample;
  final Size size;
  final Offset clearance;
  final bool active, playing;

  @override
  State<_ListeningRoom> createState() => _ListeningRoomState();
}

class _ListeningRoomState extends State<_ListeningRoom> {
  // The renderer blends two valid sleeves itself. Keep it mounted across a
  // missing cover until the opaque fallback has actually hidden the old one.
  late _ArtworkPixels? _held = widget.sample;
  late _CoverPalette _palette = widget.palette;
  bool _recovering = false;

  @override
  void didUpdateWidget(_ListeningRoom oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.sample != null) {
      _recovering = _held == null;
      _held = widget.sample;
      _palette = widget.palette;
    }
  }

  Widget _still(_CoverPalette palette) => RepaintBoundary(
    child: CustomPaint(
      painter: FilmLight(
        palette.first,
        palette.middle,
        palette.last,
        palette.accent,
      ),
    ),
  );

  @override
  Widget build(BuildContext context) {
    final art = _held;
    final missing = widget.sample == null;
    return IgnorePointer(
      child: Stack(
        fit: StackFit.expand,
        children: [
          ColoredBox(color: _palette.surface),
          if (art != null)
            PipoHdrBackdrop(
              pixels: art.bytes,
              width: art.width,
              height: art.height,
              shadowTone: _palette.surface,
              viewport: widget.size,
              clearance: widget.clearance,
              active: widget.active,
              playing: !missing && widget.playing,
              fadingToFallback: missing,
              revealingFromFallback: _recovering,
              fallback: _still(_palette),
            ),
          AnimatedOpacity(
            key: const ValueKey('empty-sleeve'),
            opacity: missing ? 1 : 0,
            duration: MediaQuery.disableAnimationsOf(context)
                ? Duration.zero
                : _coverFade,
            onEnd: () {
              if (widget.sample == null && _held != null) {
                setState(() => _held = null);
              }
            },
            child: ColoredBox(
              color: _emptyRoom.surface,
              child: _still(_emptyRoom),
            ),
          ),
          const RepaintBoundary(child: CustomPaint(painter: FilmGrain())),
        ],
      ),
    );
  }
}

class _PlayingDisc extends StatefulWidget {
  const _PlayingDisc({
    super.key,
    required this.track,
    required this.diameter,
    required this.playing,
    required this.active,
    required this.hdrActive,
    required this.tag,
    required this.visible,
  });
  final Track track;
  final bool playing, active, hdrActive;
  final String tag;
  final double diameter, visible;

  @override
  State<_PlayingDisc> createState() => _PlayingDiscState();
}

class _PlayingDiscState extends State<_PlayingDisc> {
  // Focus changes the visible arc every frame but leaves the print intact.
  late Widget _disc = _print();
  late ImageProvider _cover = coverProvider(widget.track.cover);
  late String? _settledCover = widget.track.cover;

  void _onSettled(String source) {
    if (mounted && source == widget.track.cover && source != _settledCover) {
      setState(() => _settledCover = source);
    }
  }

  Widget _print() {
    final face = _PlayerPicture(
      track: widget.track,
      horizontal: true,
      playing: widget.playing,
      motion: widget.active,
      disc: true,
      onSettled: _onSettled,
    );
    return DiscPlane.playing(
      child: Builder(
        builder: (context) => RotationTransition(
          turns: DiscRotation.visibleTurns(context),
          child: face,
        ),
      ),
    );
  }

  @override
  void didUpdateWidget(_PlayingDisc oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.track.cover != widget.track.cover) {
      _cover = coverProvider(widget.track.cover);
      _settledCover = null;
    }
    if (!identical(oldWidget.track, widget.track) ||
        oldWidget.playing != widget.playing ||
        oldWidget.active != widget.active) {
      _disc = _print();
    }
  }

  Widget _dockFlight(
    Animation<double> motion,
    Animation<double> spin,
    Widget face,
  ) {
    final initialDiameter = widget.diameter;
    return PlayerHighRefresh.wrap(
      AnimatedBuilder(
        animation: motion,
        child: RotationTransition(turns: spin, child: face),
        builder: (_, print) {
          // Hero follows the destination's top-left, but freezes the first
          // measured size. Keep the print, hub and camera at the live player
          // diameter even if the insets or transport change in flight.
          final d = mounted ? widget.diameter : initialDiameter;
          final t = motion.value;
          final side = ui.lerpDouble(DesktopDock._discDiameter, d, t)!;
          return OverflowBox(
            alignment: Alignment.topLeft,
            minWidth: d,
            maxWidth: d,
            minHeight: d,
            maxHeight: d,
            child: Transform.scale(
              alignment: Alignment.topLeft,
              scale: side / d,
              child: DiscPlane.flight(
                progress: t,
                fromDisc: false,
                child: print!,
              ),
            ),
          );
        },
      ),
      motion: motion,
    );
  }

  @override
  Widget build(BuildContext context) {
    final track = widget.track;
    final visible = widget.visible;
    final spin = DiscRotation.of(context);
    final reduce = MediaQuery.disableAnimationsOf(context);
    final phone = phoneLayout(context);
    final video = track.extra['motionArtworkUrl'];
    final enhanced = PipoHdrCover(
      image: _cover,
      horizontal: true,
      zoom: 1,
      fadeDuration: Duration.zero,
      active:
          widget.hdrActive &&
          track.cover.isNotEmpty &&
          _settledCover == track.cover &&
          !(video is String && Uri.tryParse(video)?.scheme == 'https'),
      disc: (
        turns: spin,
        seconds: widget.playing && widget.active && !reduce
            ? _spinPeriod.inMilliseconds / 1000
            : 0.0,
        visible: visible,
        projection: DiscPlane.playingProjection,
      ),
      child: _disc,
    );
    final child =
        _queueTransition(context)?.landing(enhanced, track) ?? enhanced;
    if (reduce) return child;
    // Keep this provider paired with the captured track during a redirected
    // flight. A later track can replace the State's cover before landing.
    final cover = _cover;
    final mini = widget.tag.startsWith('mini:');
    // Keep only the moving print visible through the fixed transport glass.
    final hero = Hero(
      tag: widget.tag,
      transitionOnUserGestures: phone,
      createRectTween: (a, b) => RectTween(begin: a, end: b),
      flightShuttleBuilder: (context, animation, direction, from, to) {
        final pushing = direction == HeroFlightDirection.push;
        final peer = pushing ? from : to;
        final fan = peer.findAncestorWidgetOfExactType<DiscFan>() != null;
        // The player is the lower route for its own full-window queue.
        // Its angle therefore runs opposite to the usual
        // playlist -> player flight. Keep the nearest turn across wraparound.
        final queue =
            (pushing ? to : from)
                .findAncestorWidgetOfExactType<DiscFan>()
                ?.focusHeroTag !=
            null;
        final turns = queue
            ? _FlightTurns(spin.value, 1 - animation.value)
            : null;
        var lastTurn = spin.value;
        var laps = 0;
        // The dock has a 128px thumbnail. The player already requests the
        // original, so share its network image stream instead of decoding a
        // third size just for the shuttle. Keep local originals bounded.
        final sharedCover = phone && mini && !fan && !queue
            ? _PlayerPicture.flightCover(context, track.cover, cover)
            : null;
        if (mini && !fan && !queue) {
          final fromDock =
              from.findAncestorWidgetOfExactType<DesktopDock>() != null;
          final toDock =
              to.findAncestorWidgetOfExactType<DesktopDock>() != null;
          if (fromDock || toDock) {
            Widget face = DiscFace(
              track,
              artwork: sharedCover,
              borrowPrint: phone,
            );
            final blend = from
                .findAncestorStateOfType<_DiscHeroOriginState>()
                ?.blend;
            if (blend != null &&
                blend.target == track.cover &&
                blend.opacity < 1) {
              // Fade from the actual departure mix. Flight progress runs
              // forward on both routes, independently of disc geometry.
              final travel = pushing ? animation : ReverseAnimation(animation);
              final previous = blend.previous;
              face = Stack(
                fit: StackFit.expand,
                children: [
                  DiscFace(
                    previous,
                    artwork: _PlayerPicture.cover(
                      context,
                      previous.cover,
                      coverProvider(previous.cover),
                      width: fromDock ? 128 : null,
                    ),
                  ),
                  FadeTransition(
                    opacity: travel.drive(
                      Tween<double>(begin: blend.opacity, end: 1),
                    ),
                    child: face,
                  ),
                ],
              );
            }
            // The top route owns the clock, even when it is Settings and
            // the player stays underneath. Always map dock = 0, player = 1.
            return _dockFlight(
              fromDock == pushing ? animation : ReverseAnimation(animation),
              spin,
              face,
            );
          }
        }
        return AnimatedBuilder(
          animation: Listenable.merge([animation, spin]),
          child: DiscFace(
            track,
            flight: phone ? animation : null,
            artwork: sharedCover,
          ),
          builder: (_, image) {
            final progress = queue ? 1 - animation.value : animation.value;
            final live = spin.value;
            var rotation = turns?.sample(live, progress) ?? live;
            if (fan && !queue) {
              // Interpolate the continuous angle. Wrapping a whole turn
              // before scaling by progress would jump part of a turn midair.
              laps += (lastTurn - live).round();
              lastTurn = live;
              rotation = (laps + live) * progress;
            }
            return _DiscFlight(
              progress: progress,
              startAsDisc: fan || queue,
              spin: rotation * math.pi * 2,
              child: image!,
            );
          },
        );
      },
      child: child,
    );
    return _DiscHeroOrigin(hero);
  }
}

// Follow the live spin while held. On release or reversal, ease from the
// visible angle to the nearest equivalent endpoint, even after a long hold.
class _FlightTurns {
  _FlightTurns(double initial, this._progress)
    : _last = initial,
      _turns = (initial - initial.round()) * _progress;

  double _last, _turns, _progress;

  double sample(double current, double progress) {
    if (progress != _progress) {
      final towardPlayer = progress > _progress;
      final remaining = towardPlayer ? 1 - _progress : _progress;
      final gap = (towardPlayer ? _last : 0.0) - _turns;
      _turns += (gap - gap.round()) * (progress - _progress).abs() / remaining;
    }
    final delta = current - _last;
    _turns += (delta - delta.round()) * progress;
    _turns -= _turns.round();
    _last = current;
    _progress = progress;
    return _turns;
  }
}

// The player and its controls own the resting arc. Perspective can project
// the moving rim beyond even a full-height, axis-aligned Hero rectangle.
class _DiscFlight extends StatelessWidget {
  const _DiscFlight({
    required this.progress,
    required this.startAsDisc,
    required this.child,
    this.spin = 0,
  });
  final double progress, spin;
  final bool startAsDisc;
  final Widget child;
  @override
  Widget build(BuildContext context) => DiscPlane.flight(
    fromDisc: startAsDisc,
    progress: progress,
    movingRim: phoneLayout(context),
    child: Transform.rotate(angle: spin, child: child),
  );
}
