part of 'player.dart';

// One sample and one colour animation serve all visible desktop surfaces.
class _AlbumGlassTone extends InheritedWidget {
  const _AlbumGlassTone(this.tone, {required super.child});
  final _MiniCoverTone tone;

  @override
  bool updateShouldNotify(_AlbumGlassTone oldWidget) => tone != oldWidget.tone;
}

const _maxDockWidth = 1080.0;
const _dockInset = 14.0;
const _dockHeadroom = 6.0;
const _phoneGlassInset = EdgeInsets.symmetric(horizontal: 14, vertical: 4);

// The rail is outside a tab's layout, but the fullscreen player and its queue
// both receive the entire window. Resolve the visible glass in window space.
Rect _dockFrame(Size window) {
  final available = window.width - desktopRailWidth;
  final width = math.min(
    _maxDockWidth,
    math.max(1.0, available - 2 * _dockInset),
  );
  final left = desktopRailWidth + (available - width) / 2;
  final top = window.height - desktopDockExtent(available) + _dockHeadroom;
  return Rect.fromLTRB(left, top, left + width, window.height - _dockInset);
}

enum _GlassEdge { rail, dock, transport, queue }

class DesktopGlass extends StatelessWidget {
  const DesktopGlass.rail({super.key})
    : _edge = _GlassEdge.rail,
      _clipRadius = null,
      joined = false;
  const DesktopGlass.dock({super.key, required this.joined})
    : _edge = _GlassEdge.dock,
      _clipRadius = null;
  const DesktopGlass.transport({super.key, BorderRadius? clipRadius})
    : _edge = _GlassEdge.transport,
      _clipRadius = clipRadius,
      joined = false;
  const DesktopGlass.queue({super.key, required this.joined})
    : _edge = _GlassEdge.queue,
      _clipRadius = null;

  final bool joined;

  final _GlassEdge _edge;
  final BorderRadius? _clipRadius;
  static final _frost = ui.ImageFilter.blur(
    sigmaX: 16,
    sigmaY: 16,
    tileMode: ui.TileMode.clamp,
  );

  @override
  Widget build(BuildContext context) {
    final tone = context
        .dependOnInheritedWidgetOfExactType<_AlbumGlassTone>()!
        .tone;
    final rail = _edge == _GlassEdge.rail;
    final floating = _edge == _GlassEdge.dock;
    if (floating && isPadDevice) {
      _queueTransition(context)?.registerTabletDock(context);
    }
    final playback = floating || _edge == _GlassEdge.transport;
    const corner = Radius.circular(19);
    final radius = switch (_edge) {
      _GlassEdge.dock => BorderRadius.vertical(
        top: joined ? Radius.zero : corner,
        bottom: corner,
      ),
      _GlassEdge.queue when !joined => const BorderRadius.vertical(top: corner),
      _ => BorderRadius.zero,
    };
    final sample = Color.alphaBlend(
      tone.accent.withValues(alpha: tone.accent.a * .30),
      tone.surface,
    );
    // Keep the white transport legible even over a light album or a bright
    // neighbouring case. Only the material is clipped, never the seek gesture.
    final hsl = HSLColor.fromColor(sample);
    final albumTint = hsl
        .withLightness((hsl.lightness * .51 + .07).clamp(.09, .265))
        .withSaturation((hsl.saturation * .85).clamp(0.0, .66))
        .toColor();
    final tint = rail
        ? Color.lerp(DesktopPalette.rail, albumTint, tone.accent.a * .35)!
        : albumTint;
    const rim = BorderSide(width: .75, color: Color(0x3affffff));
    final surface = ClipRRect(
      // The phone panel clips the glass and its straight top rule together.
      borderRadius: _clipRadius ?? radius,
      child: BackdropFilter(
        filter: _frost,
        child: DecoratedBox(
          decoration: BoxDecoration(
            borderRadius: radius,
            border: switch (_edge) {
              _GlassEdge.rail => const Border(right: rim),
              _GlassEdge.transport => const Border(top: rim),
              _GlassEdge.dock => const Border.fromBorderSide(rim),
              _GlassEdge.queue =>
                joined
                    ? const Border(top: rim)
                    : const Border(top: rim, left: rim, right: rim),
            },
            gradient: LinearGradient(
              begin: rail ? Alignment.topCenter : Alignment.topLeft,
              end: rail ? Alignment.bottomCenter : Alignment.bottomRight,
              colors: [
                Color.lerp(
                  tint,
                  Colors.white,
                  .06,
                )!.withAlpha(playback ? 178 : 195),
                Color.lerp(
                  tint,
                  tone.accent,
                  tone.accent.a *
                      (rail
                          ? .18
                          : playback
                          ? .32
                          : .48),
                )!.withAlpha(playback ? 190 : 205),
              ],
            ),
          ),
        ),
      ),
    );
    if (!floating) return surface;
    return DecoratedBox(
      decoration: BoxDecoration(
        borderRadius: radius,
        boxShadow: const [
          BoxShadow(
            color: Color(0x44000000),
            blurRadius: 16,
            offset: Offset(0, 5),
          ),
        ],
      ),
      child: surface,
    );
  }
}

class DesktopDock extends StatelessWidget {
  const DesktopDock(
    this.app, {
    super.key,
    required this.track,
    required this.subtitle,
    required this.lyricAt,
    required this.open,
  });

  final Pipo app;
  final Track track;
  final ValueNotifier<String> subtitle;
  final String Function(int) lyricAt;
  final void Function(PageId target, {bool showLyrics}) open;

  Widget _title() => Column(
    crossAxisAlignment: CrossAxisAlignment.start,
    mainAxisSize: MainAxisSize.min,
    children: [
      Text(
        track.title,
        maxLines: 1,
        overflow: TextOverflow.ellipsis,
        style: const TextStyle(
          color: ink,
          fontSize: 14,
          height: 1.18,
          fontWeight: FontWeight.w700,
        ),
      ),
      const SizedBox(height: 4),
      ValueListenableBuilder(
        valueListenable: subtitle,
        builder: (context, text, _) => Text(
          text.isEmpty ? track.artist : text,
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
          style: const TextStyle(
            color: Colors.white60,
            fontSize: 12,
            height: 1.18,
          ),
        ),
      ),
    ],
  );

  Widget _identity(BuildContext context) {
    final phone = phoneLayout(context);
    // Pop removes the destination Image while the shuttle is in the overlay.
    // Borrow its matching live print until the dock's own 128px frame arrives.
    // A public cover may belong only to the player's display copy.
    final artwork = phone && track.cover.trim().isEmpty
        ? app.artworkTrack
        : null;
    final shown = artwork != null && artwork.key == track.key ? artwork : track;
    final print = ObservedPlaybackArtwork(
      surface: 'player_cover:mini',
      trackKey: track.key,
      source: shown.cover,
      builder: (_, frame, error) => DiscFace(
        shown,
        resolution: 128,
        borrowPrint: phone,
        observeFrame: frame,
        observeError: error,
      ),
    );
    final disc = SizedBox.square(
      dimension: 44,
      child: DiscPlane.flight(
        fromDisc: false,
        progress: 0,
        // Hero mutes the departing print below its own TickerMode.
        child: Builder(
          builder: (context) => RotationTransition(
            turns: DiscRotation.visibleTurns(context),
            child: print,
          ),
        ),
      ),
    );
    final hero = Hero(
      tag: 'mini:${track.key}',
      transitionOnUserGestures: phone,
      createRectTween: (a, b) => RectTween(begin: a, end: b),
      child: disc,
    );
    final info = Row(
      children: [
        if (phone) _PhoneDiscActions(app, track, child: hero) else hero,
        const SizedBox(width: 11),
        Expanded(
          child: phone
              ? ExcludeSemantics(
                  child: DesktopHint(message: '打开播放器', child: _title()),
                )
              : _title(),
        ),
      ],
    );
    void openPlayer() {
      if (app.page == PageId.queue) app.back();
      open(PageId.player);
    }

    final tap = InkWell(
      onTap: openPlayer,
      excludeFromSemantics: phone,
      borderRadius: BorderRadius.circular(12),
      hoverColor: const Color(0x10ffffff),
      child: info,
    );
    return Semantics(
      button: true,
      label: '打开播放器，${track.title}，${track.artist}',
      excludeSemantics: !phone,
      onTap: openPlayer,
      // Keep the phone tooltip off the CD's long-press recognizer.
      child: phone ? tap : DesktopHint(message: '打开播放器', child: tap),
    );
  }

  @override
  Widget build(BuildContext context) {
    final info = _identity(context);
    final landscape = phoneLandscape(context);
    final transport = Row(
      mainAxisSize: MainAxisSize.min,
      spacing: 3,
      children: [
        _PlayerButton(
          '上一首',
          app.previous,
          color: ink,
          glyph: _Glyph.previous,
          size: landscape ? 44 : 36,
          glyphSize: 23,
        ),
        DecoratedBox(
          decoration: const BoxDecoration(shape: BoxShape.circle, color: ink),
          child: _playButton(
            app,
            const Color(0xff131418),
            size: landscape ? 44 : 38,
            glyphSize: 25,
            animateGlyph: true,
          ),
        ),
        _nextButton(app, ink, size: landscape ? 44 : 36, glyphSize: 23),
      ],
    );
    Widget progress({bool showTimes = true}) => _ElasticProgress(
      app: app,
      color: ink,
      showTimes: showTimes,
      lyricAt: lyricAt,
      key: ValueKey((track.key, app.clock)),
    );
    final actions = [
      _PlayerButton(
        '打开逐字歌词',
        () {
          if (app.page == PageId.queue) app.back();
          open(PageId.player, showLyrics: true);
        },
        glyph: _Glyph.lyrics,
        color: ink,
      ),
      _PlayerButton(
        app.page == PageId.queue ? '收起播放队列' : '播放队列',
        () {
          if (app.page == PageId.queue) {
            app.back();
          } else {
            if (phoneLayout(context)) {
              _queueTransition(context)?.captureDock(context);
            }
            open(PageId.queue);
          }
        },
        selected: app.page == PageId.queue,
        glyph: _Glyph.queue,
        color: ink,
      ),
    ];
    const rule = SizedBox(
      width: 1,
      height: 25,
      child: ColoredBox(color: Color(0x24ffffff)),
    );
    if (phoneLayout(context)) {
      final queue = _QueueHandle(app, dock: context, child: actions.last);
      return SizedBox(
        height: phoneBarHeight(context),
        child: Padding(
          padding: _phoneGlassInset,
          child: LayoutBuilder(
            builder: (context, box) {
              // Keep the actual glass as the queue anchor. Spend the space
              // freed by the rail on a real seek control, as on the Mac.
              final full = landscape && box.maxWidth >= 624;
              final lyrics = landscape && box.maxWidth >= 396;
              final row = Row(
                spacing: full
                    ? 6
                    : landscape
                    ? 3
                    : 0,
                children: [
                  if (landscape)
                    SizedBox(
                      width: full
                          ? (box.maxWidth * .265).clamp(164.0, 286.0)
                          : (box.maxWidth * .25).clamp(88.0, 148.0),
                      child: info,
                    )
                  else
                    Expanded(child: info),
                  if (full) rule,
                  transport,
                  if (landscape)
                    Expanded(
                      child: _phoneSeekTarget(progress(showTimes: full)),
                    ),
                  rule,
                  if (lyrics) actions.first,
                  queue,
                ],
              );
              return Stack(
                fit: StackFit.expand,
                clipBehavior: Clip.none,
                children: [
                  DesktopGlass.dock(joined: app.page == PageId.queue),
                  Material(
                    type: MaterialType.transparency,
                    child: Padding(
                      padding: const EdgeInsets.symmetric(horizontal: 9),
                      child: landscape && box.maxWidth < 352
                          ? SingleChildScrollView(
                              primary: false,
                              scrollDirection: Axis.horizontal,
                              clipBehavior: Clip.none,
                              child: SizedBox(width: 334, child: row),
                            )
                          : row,
                    ),
                  ),
                  if (!landscape)
                    Positioned(
                      left: 16,
                      right: 16,
                      bottom: 0,
                      height: 2,
                      child: ValueListenableBuilder<int>(
                        valueListenable: TickerMode.valuesOf(context).enabled
                            ? app.clock
                            : AlwaysStoppedAnimation(app.clock.value),
                        builder: (_, position, _) => LinearProgressIndicator(
                          value: app.durationMs <= 0
                              ? 0
                              : (position / app.durationMs).clamp(0.0, 1.0),
                          color: ink,
                          backgroundColor: Colors.transparent,
                          borderRadius: BorderRadius.circular(1),
                        ),
                      ),
                    ),
                ],
              );
            },
          ),
        ),
      );
    }
    return LayoutBuilder(
      builder: (context, box) {
        final width = box.maxWidth;
        final stacked = stackedDesktopDock(width);
        final narrowPad = isPadDevice && width < 368;
        final height = desktopDockExtent(width);
        final commands = ConstrainedBox(
          constraints: BoxConstraints(maxWidth: width * .34),
          child: FittedBox(
            fit: BoxFit.scaleDown,
            child: Row(mainAxisSize: MainAxisSize.min, children: actions),
          ),
        );
        final row = Row(
          spacing: stacked ? 8 : 14,
          children: [
            if (stacked)
              Expanded(child: info)
            else
              SizedBox(width: (width * .253).clamp(188.0, 286.0), child: info),
            rule,
            transport,
            if (!stacked) Expanded(child: progress()),
            rule,
            commands,
          ],
        );
        return SizedBox(
          height: height,
          child: Center(
            child: Padding(
              padding: const EdgeInsets.fromLTRB(
                _dockInset,
                _dockHeadroom,
                _dockInset,
                _dockInset,
              ),
              child: ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: _maxDockWidth),
                child: Stack(
                  fit: StackFit.expand,
                  clipBehavior: Clip.none,
                  children: [
                    DesktopGlass.dock(joined: app.page == PageId.queue),
                    Material(
                      type: MaterialType.transparency,
                      child: Padding(
                        padding: const EdgeInsets.only(left: 12, right: 9),
                        child: narrowPad
                            ? Column(
                                mainAxisAlignment: MainAxisAlignment.center,
                                children: [
                                  Row(
                                    children: [
                                      Expanded(child: info),
                                      const SizedBox(width: 8),
                                      Expanded(child: progress()),
                                    ],
                                  ),
                                  Row(
                                    children: [
                                      transport,
                                      Expanded(
                                        child: Align(
                                          alignment: Alignment.centerRight,
                                          child: ConstrainedBox(
                                            constraints: const BoxConstraints(
                                              maxWidth: 88,
                                            ),
                                            child: Row(
                                              children: [
                                                for (final action in actions)
                                                  Expanded(child: action),
                                              ],
                                            ),
                                          ),
                                        ),
                                      ),
                                    ],
                                  ),
                                ],
                              )
                            : stacked
                            ? Column(
                                children: [
                                  SizedBox(
                                    height: 44,
                                    child: Padding(
                                      padding: const EdgeInsets.symmetric(
                                        horizontal: 5,
                                      ),
                                      child: Center(child: progress()),
                                    ),
                                  ),
                                  Expanded(child: Center(child: row)),
                                  const SizedBox(height: 8),
                                ],
                              )
                            : row,
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ),
        );
      },
    );
  }
}
