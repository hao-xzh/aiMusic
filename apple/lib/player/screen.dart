part of '../player.dart';

double _lyricReveal(double progress, double from, double to) {
  final t = ((progress - from) / (to - from)).clamp(0.0, 1.0);
  return t * t * (3 - 2 * t);
}

class PlayerPage extends StatefulWidget {
  const PlayerPage(
    this.app, {
    super.key,
    this.heroTag,
    this.onListeningVisible,
    this.onKeepScreenOn,
    this.initialLyrics = false,
  });

  final Pipo app;
  final String? heroTag;
  final ValueChanged<bool>? onListeningVisible;
  final void Function(Object owner, bool visible)? onKeepScreenOn;
  final bool initialLyrics;

  @override
  State<PlayerPage> createState() => _PlayerPageState();
}

class _PaletteTween extends Tween<_CoverPalette> {
  _PaletteTween(_CoverPalette end) : super(end: end);

  @override
  _CoverPalette lerp(double t) => _CoverPalette.lerp(begin!, end!, t);
}

class _PlayerPageState extends State<PlayerPage>
    with SingleTickerProviderStateMixin {
  late final AnimationController _content = AnimationController(vsync: this);
  Timer? _lyricEntrance;
  Animation<double>? _routeAnimation;
  Animation<double>? _coveringRoute;
  bool _listeningVisible = false, _listeningReportScheduled = false;
  bool? _reportedListeningVisible;
  bool _immersive = false, _loadingLyrics = false;
  bool _startedPlayerMode = false;
  bool _enteredPlayer = false;
  late final String? _entryTrack = _app.current?.key;
  String? _lyricTrackKey, _sampledSource, _menuTrackKey;
  int? _lyricVersion;
  int _lyricRequest = 0;
  int _lyricLineCount = 0;
  bool _lyricsFailed = false;
  late final _lyricsObserver = PlaybackLyricsObserver(
    fullPlayer: true,
    read: _readPresentation,
  );
  List<_Lyric> _lyrics = const [];
  ImageStream? _stream;
  ImageStreamListener? _imageListener;
  ImageInfo? _nextArtworkFrame;
  _ArtworkPixels? _sample;
  final _nextPrint = _UpcomingPrint();

  Pipo get _app => widget.app;
  bool get _translated => _app.pref('lyricTranslation', false);
  bool get _hdrRouteReady =>
      _app.page == PageId.player &&
      (_coveringRoute?.isDismissed ?? true) &&
      (_routeAnimation?.status.isCompleted ?? true);

  Future<void> _discActions(Track track) async {
    final host = _queueTransition(context);
    final original = _app.current;
    if (_menuTrackKey != null ||
        original == null ||
        original.key != track.key ||
        _app.page != PageId.player ||
        host?._moving.value != null ||
        host?.previewMotion.value != null ||
        ModalRoute.isCurrentOf(context) == false) {
      return;
    }
    final origin = DiscMenuOrigin.player(
      () => mounted && _app.current?.key == track.key
          ? host?.target.currentContext
          : null,
      DiscRotation.of(context),
    );
    setState(() => _menuTrackKey = track.key);
    try {
      await showPlayingTrackActions(context, _app, original, phoneDisc: origin);
    } finally {
      if (mounted) setState(() => _menuTrackKey = null);
    }
  }

  void _refreshSurface(AnimationStatus _) {
    if (_routeAnimation?.isCompleted == true) _enteredPlayer = true;
    if (mounted) {
      _preparePrint();
      setState(() {});
    }
  }

  @override
  void initState() {
    super.initState();
    _updateLyrics();
    _lyricsObserver.attach();
  }

  @override
  void activate() {
    super.activate();
    _lyricsObserver.attach();
  }

  @override
  void deactivate() {
    _lyricsObserver.detach();
    super.deactivate();
  }

  Json? _readPresentation() {
    final track = _app.current;
    if (track == null || track.key != _lyricTrackKey) return null;
    final loading = _loadingLyrics || _lyricVersion != _app.lyricVersion;
    return {
      'media_id': track.key,
      'title': track.title,
      'artist': track.artist,
      'album': track.album,
      'has_artwork_uri': _app.artworkTrack?.cover.trim().isNotEmpty ?? false,
      'lyrics_status': loading
          ? 'loading'
          : _lyricsFailed
          ? 'load_failed'
          : _lyricLineCount == 0
          ? 'no_lyrics_returned'
          : 'loaded',
      'lyrics_line_count': loading ? 0 : _lyricLineCount,
    };
  }

  void _startPlayerMode() {
    if (_startedPlayerMode) return;
    _startedPlayerMode = true;
    _immersive = widget.initialLyrics;
    if (_immersive) _content.value = 1;
    _content.addStatusListener(_refreshSurface);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final route = ModalRoute.of(context);
    final animation = route?.animation;
    if (_routeAnimation != animation) {
      _routeAnimation?.removeStatusListener(_refreshSurface);
      _routeAnimation = animation;
      _routeAnimation?.addStatusListener(_refreshSurface);
    }
    // A native HDR surface sits above Flutter's Hero overlay. Keep it off
    // until the incoming disc has landed on the turntable.
    final covering = route?.secondaryAnimation;
    if (_coveringRoute != covering) {
      _coveringRoute?.removeStatusListener(_refreshSurface);
      _coveringRoute = covering;
      _coveringRoute?.addStatusListener(_refreshSurface);
    }
    _updateArtwork();
  }

  @override
  void didUpdateWidget(covariant PlayerPage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.onKeepScreenOn != widget.onKeepScreenOn) {
      oldWidget.onKeepScreenOn?.call(this, false);
    }
    if (oldWidget.app != _app) {
      _reportedListeningVisible = null;
      _lyricTrackKey = null;
      _lyricVersion = null;
      _lyrics = const [];
    }
    if (oldWidget.onListeningVisible == null) _reportedListeningVisible = null;
    _updateLyrics();
    _updateArtwork();
  }

  void _updateLyrics() {
    final track = _app.current;
    final version = _app.lyricVersion;
    final changedTrack = _lyricTrackKey != track?.key;
    if (!changedTrack && _lyricVersion == version) return;
    _lyricTrackKey = track?.key;
    _lyricVersion = version;
    if (changedTrack) _lyrics = const [];
    // The previous revision can stay on screen while the new one loads, but
    // it must not become the clock's document for the new revision.
    _loadingLyrics = track != null;
    final request = ++_lyricRequest;
    if (track != null) unawaited(_fetchLyrics(track, _app, request));
  }

  Future<void> _fetchLyrics(Track track, Pipo app, int request) async {
    var updated = const <_Lyric>[];
    var failed = false;
    try {
      final payload = await app.lyrics(track);
      if (!mounted || app != _app || _lyricRequest != request) return;
      final duration = app.durationMs > 0 ? app.durationMs : track.durationMs;
      updated = _readLyrics(payload, duration);
    } on Exception {
      // The lyric viewport shows its existing empty state for unavailable lyrics.
      failed = true;
    }
    if (!mounted || app != _app || _lyricRequest != request) return;
    setState(() {
      _lyrics = updated;
      _lyricLineCount = updated.where((line) => !line.interlude).length;
      _lyricsFailed = failed;
      _loadingLyrics = false;
    });
  }

  void _removeImageListener() {
    final listener = _imageListener;
    _imageListener = null;
    if (listener != null) _stream?.removeListener(listener);
    _stream = null;
    _nextArtworkFrame?.dispose();
    _nextArtworkFrame = null;
  }

  void _preparePrint() {
    _nextPrint.schedule(
      context,
      _hdrRouteReady ? _app.nextArtworkTrack?.cover : null,
      current: _app.artworkTrack?.cover,
      stillNext: (source) =>
          mounted && _hdrRouteReady && _app.nextArtworkTrack?.cover == source,
    );
  }

  void _updateArtwork() {
    _preparePrint();
    final source = _app.artworkTrack?.cover ?? '';
    if (_sampledSource == source) return;
    _sampledSource = source;
    _removeImageListener();
    if (source.isEmpty) {
      _sample = null;
      return;
    }
    final cached = _artworkSamples[source]?.pixels;
    if (cached != null) {
      _sample = cached;
      return;
    }
    final image = coverProvider(source);
    final sampleImage = ResizeImage.resizeIfNeeded(128, null, image);
    final stream = sampleImage.resolve(createLocalImageConfiguration(context));
    late final ImageStreamListener listener;
    var sampling = false;
    bool current() => mounted && identical(_imageListener, listener);
    listener = ImageStreamListener(
      (info, _) async {
        if (!current()) {
          info.dispose();
          return;
        }
        // Keep only the latest arrival in case the first read fails.
        _nextArtworkFrame?.dispose();
        _nextArtworkFrame = info;
        if (sampling) return;
        sampling = true;
        try {
          while (_nextArtworkFrame != null) {
            final frame = _nextArtworkFrame!;
            _nextArtworkFrame = null;
            final sample = await _sampleArtwork(source, frame);
            if (!current()) return;
            if (sample != null) _removeImageListener();
            if (sample != _sample) setState(() => _sample = sample);
          }
        } finally {
          sampling = false;
        }
      },
      onError: (_, _) {
        if (current()) setState(() => _sample = null);
      },
    );
    // A cached image can be delivered synchronously by addListener.
    _stream = stream;
    _imageListener = listener;
    stream.addListener(listener);
  }

  Future<_ArtworkPixels?> _sampleArtwork(String source, ImageInfo image) {
    try {
      return _samplePlayerArtwork(source, image.image);
    } finally {
      image.dispose();
    }
  }

  void _setLyrics(bool visible) {
    if (visible == _immersive) return;
    setState(() => _immersive = visible);
    _lyricEntrance?.cancel();
    _content.stop();
    if (MediaQuery.disableAnimationsOf(context)) {
      _content.value = visible ? 1 : 0;
    } else if (visible) {
      _lyricEntrance = Timer(const Duration(milliseconds: 90), () {
        unawaited(
          _content.animateTo(
            1,
            duration: const Duration(milliseconds: 620),
            curve: const Cubic(.2, .9, .15, 1),
          ),
        );
      });
    } else {
      unawaited(
        _content.animateBack(
          0,
          duration: const Duration(milliseconds: 220),
          curve: const Cubic(.4, 0, 1, 1),
        ),
      );
    }
  }

  void _collapse() {
    if (_immersive) {
      _setLyrics(false);
    } else {
      _app.back();
    }
  }

  void _reportListeningVisibility(bool visible) {
    if (widget.onListeningVisible == null) return;
    _listeningVisible = visible;
    if (_listeningReportScheduled || _reportedListeningVisible == visible) {
      return;
    }
    _listeningReportScheduled = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _listeningReportScheduled = false;
      if (!mounted || _reportedListeningVisible == _listeningVisible) return;
      _reportedListeningVisible = _listeningVisible;
      widget.onListeningVisible?.call(_listeningVisible);
    });
  }

  @override
  void dispose() {
    widget.onKeepScreenOn?.call(this, false);
    _nextPrint.clear();
    _removeImageListener();
    _lyricEntrance?.cancel();
    _routeAnimation?.removeStatusListener(_refreshSurface);
    _coveringRoute?.removeStatusListener(_refreshSurface);
    _content.dispose();
    final report = widget.onListeningVisible;
    if (report != null) {
      WidgetsBinding.instance.addPostFrameCallback((_) => report(false));
    }
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final currentRoute = PhoneRouteFocus.isCurrent(context);
    return Material(
      color: _coverBase,
      child: LayoutBuilder(
        builder: (context, constraints) {
          final width = constraints.maxWidth, height = constraints.maxHeight;
          if (width <= 0 || height <= 0) {
            widget.onKeepScreenOn?.call(this, false);
            _reportListeningVisibility(false);
            return const SizedBox.shrink();
          }
          _startPlayerMode();
          if (phoneLayout(context)) {
            // Lyric focus only changes the stage, never the navigation stack.
            final wide = phoneLandscape(context);
            final focused = !wide && _immersive;
            _reportListeningVisibility(
              currentRoute && _hdrRouteReady && !focused && width <= height,
            );
            return _phoneStage(width, height, wide: wide, focused: focused);
          }
          if (_macPlayer) {
            _reportListeningVisibility(
              isPadDevice &&
                  currentRoute &&
                  _hdrRouteReady &&
                  width < 680 &&
                  width <= height &&
                  !_immersive,
            );
            return PopScope<void>(
              canPop: !_immersive,
              onPopInvokedWithResult: (didPop, _) {
                if (!didPop && _immersive) _setLyrics(false);
              },
              child: _desktopStage(width, height),
            );
          }
          final horizontal = width > height || width >= 680;
          final extent = horizontal
              ? math.min(height + 42, width * .5)
              : math.min(width * 1.20, height * .64);
          _reportListeningVisibility(
            currentRoute && _hdrRouteReady && !horizontal && !_immersive,
          );
          final room = _sample?.roomPalette ?? _emptyRoom;
          return TweenAnimationBuilder<_CoverPalette>(
            tween: _PaletteTween(room),
            duration: _coverFade,
            curve: flipCurve,
            child: Positioned(
              left: 0,
              top: 0,
              width: horizontal ? extent : width,
              height: horizontal ? height : extent,
              child: _art(
                horizontal,
                horizontal ? extent : width,
                height,
                horizontal ? height : extent,
              ),
            ),
            builder: (context, palette, artwork) =>
                AnnotatedRegion<SystemUiOverlayStyle>(
                  value: palette.foreground == Colors.black
                      ? SystemUiOverlayStyle.dark
                      : SystemUiOverlayStyle.light,
                  child: Stack(
                    fit: StackFit.expand,
                    children: [
                      _ListeningRoom(
                        palette: room,
                        sample: _sample,
                        size: Size(width, height),
                        active: currentRoute && _hdrRouteReady,
                        playing: _app.playing,
                        clearance: Offset(horizontal ? .47 : .49, .4),
                      ),
                      artwork!,
                      if (horizontal)
                        Padding(
                          padding: EdgeInsets.only(left: extent),
                          child: _landscape(palette),
                        )
                      else
                        _portrait(palette, width, height),
                      _toolbar(horizontal, extent),
                      if (!horizontal &&
                          !_immersive &&
                          _app.page == PageId.player)
                        ..._assistantDecorations(extent),
                    ],
                  ),
                ),
          );
        },
      ),
    );
  }

  List<Widget> _assistantDecorations(
    double coverEnd, {
    double? captionBottom,
  }) => [
    Positioned(
      bottom: captionBottom ?? MediaQuery.paddingOf(context).bottom + 32,
      left: 24,
      right: 24,
      child: Center(child: AssistantCaption(_app)),
    ),
    if (!_app.pref('hideAiPetOrb', true))
      Positioned(
        right: 14,
        top: coverEnd + 14,
        child: ListenableBuilder(
          listenable: assistantActivity(_app),
          builder: (context, _) => assistantActive(_app)
              ? const SizedBox.shrink()
              : AssistantOrb(_app, attached: true),
        ),
      ),
  ];

  Widget _art(
    bool horizontal,
    double width,
    double height,
    double coverHeight,
  ) {
    final safe = MediaQuery.paddingOf(context);
    final viewportHeight = math.max(0.0, height - safe.vertical - 12);
    final toolbarRight = horizontal ? width : width - safe.right;
    final titleTop = _immersive
        ? math.max(52.0, math.min(width - 18, height - safe.bottom - 175))
        : safe.top +
              math.min(
                math.max(viewportHeight * .515, width * 1.02),
                viewportHeight * .565,
              );
    final exclusions = [
      Rect.fromLTWH(safe.left + 10, safe.top, 48, 48),
      Rect.fromLTWH(toolbarRight - 58, safe.top, 48, 48),
      if (!horizontal && titleTop < coverHeight)
        Rect.fromLTWH(0, titleTop, width, coverHeight - titleTop),
    ];
    final track = _app.current;
    final tag = track == null ? null : _discTag(track);
    final closeLyrics = _immersive && !horizontal;
    return Semantics(
      container: true,
      excludeSemantics: true,
      button: true,
      label: closeLyrics ? '收起歌词' : '打开音乐助手',
      onTap: closeLyrics ? () => _setLyrics(false) : () => _app.go(PageId.chat),
      child: GestureDetector(
        excludeFromSemantics: true,
        behavior: HitTestBehavior.opaque,
        onTap: closeLyrics ? () => _setLyrics(false) : null,
        onDoubleTap: () => _app.go(PageId.chat),
        onVerticalDragEnd: horizontal
            ? null
            : (event) {
                if ((event.primaryVelocity ?? 0) > 450) _collapse();
              },
        child: _PlayerArtwork(
          track: _app.artworkTrack,
          horizontal: horizontal,
          playing: _app.playing,
          motion: _app.page == PageId.player,
          hdrActive:
              _hdrRouteReady &&
              (horizontal ||
                  !_content.isAnimating &&
                      (!_immersive || _content.isCompleted)),
          hdrExclusions: exclusions,
          heroTag: tag,
        ),
      ),
    );
  }

  Widget _toolbar(bool horizontal, double extent) {
    return Positioned(
      top: 0,
      left: 0,
      right: 0,
      child: SafeArea(
        bottom: false,
        child: Align(
          alignment: AlignmentDirectional.topStart,
          child: SizedBox(
            width: horizontal
                ? math.max(0, extent - MediaQuery.paddingOf(context).left)
                : null,
            height: 48,
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 12),
              child: Row(
                mainAxisAlignment: MainAxisAlignment.spaceBetween,
                children: [
                  _coverButton(
                    _immersive ? '返回播放页' : '收起播放器',
                    _Glyph.down,
                    _collapse,
                    28,
                  ),
                  _coverButton(
                    '设置',
                    _Glyph.gear,
                    () => _app.go(PageId.settings),
                    22,
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _coverButton(
    String label,
    _Glyph glyph,
    VoidCallback action,
    double glyphSize,
  ) => DecoratedBox(
    decoration: const BoxDecoration(
      color: Color(0x33000000),
      shape: BoxShape.circle,
    ),
    child: _PlayerButton(
      label,
      action,
      glyph: glyph,
      color: Colors.white,
      glyphSize: glyphSize,
    ),
  );

  Widget _playbackControls(Color color, double width, double viewportHeight) {
    final side = (width * .12).clamp(52.0, 66.0);
    final sideGlyph = (width * .11).clamp(42.0, 58.0);
    return Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        PlaybackProgress(
          _app,
          color,
          key: ValueKey(_app.current?.key),
          inline: false,
        ),
        SizedBox(height: (viewportHeight * .034).clamp(22.0, 32.0)),
        Row(
          mainAxisAlignment: MainAxisAlignment.spaceAround,
          children: [
            _PlayerButton(
              '上一首',
              _app.current == null ? null : _app.previous,
              color: color,
              glyph: _Glyph.previous,
              size: side,
              glyphSize: sideGlyph,
            ),
            _playButton(
              _app,
              color,
              size: (width * .16).clamp(66.0, 84.0),
              glyphSize: (width * .15).clamp(58.0, 78.0),
            ),
            _nextButton(_app, color, size: side, glyphSize: sideGlyph),
          ],
        ),
        SizedBox(
          height:
              30 +
              (viewportHeight * .014).clamp(9.0, 14.0) +
              (viewportHeight * .018).clamp(12.0, 18.0),
        ),
        Row(
          mainAxisAlignment: MainAxisAlignment.spaceAround,
          children: [
            _PlayerButton(
              '歌词',
              _lyrics.isNotEmpty ? () => _setLyrics(true) : null,
              color: color,
              glyph: _Glyph.lyrics,
            ),
            _queueButton(color),
            _PlayerButton(
              '音乐口味',
              () => _app.go(PageId.taste),
              color: color,
              glyph: _Glyph.taste,
            ),
            _togetherButton(color),
          ],
        ),
      ],
    );
  }

  Widget _portrait(_CoverPalette palette, double width, double height) {
    final app = _app;
    final safe = MediaQuery.paddingOf(context);
    final viewportHeight = math.max(0.0, height - safe.vertical - 12);
    final controlsWidth = math.max(
      0.0,
      math.min(width - 24, (width * .86).clamp(260.0, 420.0)),
    );
    final controlsTop =
        safe.top +
        math.min(
          math.max(viewportHeight * .515, width * 1.02),
          viewportHeight * .565,
        );
    final lyricTop = math.max(
      52.0,
      math.min(width - 18, height - safe.bottom - 175),
    );
    final lyricBottom = height - safe.bottom - 20;
    final gap = (viewportHeight * .033).clamp(21.0, 30.0);
    final color = palette.foreground;

    return AnimatedBuilder(
      animation: _content,
      builder: (context, _) {
        final progress = _content.value;
        double reveal(double from, double to) =>
            _lyricReveal(progress, from, to);

        final titleMove = reveal(0, .62);
        final titleSwap = reveal(.70, .86);
        final controlsExit = reveal(.08, .86);
        final lyricsEnter = reveal(.90, 1);
        final lyricButtons = reveal(.88, 1);
        final movingLeft = ui.lerpDouble(
          (width - controlsWidth) / 2,
          24,
          titleMove,
        )!;
        final movingTop = ui.lerpDouble(controlsTop, lyricTop, titleMove)!;
        final coverEnd = math.min(width * 1.20, height * .64);
        return Stack(
          fit: StackFit.expand,
          children: [
            if (progress > 0 && coverEnd + 12 > lyricTop)
              Positioned(
                left: 0,
                right: 0,
                top: math.max(0, lyricTop - 76),
                height: math.max(140, coverEnd - lyricTop + 172),
                child: IgnorePointer(
                  child: DecoratedBox(
                    decoration: BoxDecoration(
                      gradient: LinearGradient(
                        begin: Alignment.topCenter,
                        end: Alignment.bottomCenter,
                        colors: [
                          palette.surface.withValues(alpha: 0),
                          palette.surface.withValues(alpha: .72 * titleSwap),
                          palette.surface.withValues(alpha: .55 * titleSwap),
                          palette.surface.withValues(alpha: 0),
                        ],
                        stops: const [0, .32, .71, 1],
                      ),
                    ),
                  ),
                ),
              ),
            if (titleSwap < 1)
              Positioned(
                left: movingLeft,
                width: controlsWidth,
                top: movingTop,
                child: IgnorePointer(
                  child: Opacity(
                    opacity: 1 - titleSwap,
                    child: _TrackTitle(
                      track: app.current,
                      playingDolby: app.playingDolby,
                      color: color,
                      dim: palette.dim,
                      titleSize: ui.lerpDouble(
                        (width * .04).clamp(17.0, 22.0),
                        22,
                        titleMove,
                      )!,
                      subSize: (width * .032).clamp(12.0, 14.0),
                      showAlbum: true,
                      gap: 6,
                    ),
                  ),
                ),
              ),
            if (controlsExit < 1)
              Positioned(
                left: (width - controlsWidth) / 2,
                width: controlsWidth,
                top:
                    controlsTop +
                    (app.current == null ? 8 : 43) +
                    gap +
                    controlsExit * 18,
                bottom: safe.bottom + 8,
                child: IgnorePointer(
                  ignoring: _immersive,
                  child: Opacity(
                    opacity: 1 - controlsExit,
                    child: _layeredTransport(
                      null,
                      child: FittedBox(
                        fit: BoxFit.scaleDown,
                        alignment: Alignment.topCenter,
                        child: SizedBox(
                          width: controlsWidth,
                          child: _playbackControls(
                            color,
                            width,
                            viewportHeight,
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
              ),
            if (_immersive || progress > 0)
              Positioned(
                left: 24,
                right: 24,
                top: lyricTop,
                child: Row(
                  children: [
                    Expanded(
                      child: Opacity(
                        opacity: titleSwap,
                        child: _TrackTitle(
                          track: app.current,
                          color: color,
                          dim: color.withValues(alpha: .78),
                          titleSize: 22,
                        ),
                      ),
                    ),
                    IgnorePointer(
                      ignoring: lyricButtons < .8 || !_immersive,
                      child: Opacity(
                        opacity: lyricButtons,
                        child: Transform.translate(
                          offset: Offset(0, (1 - lyricButtons) * 8),
                          child: Row(
                            children: [
                              if (_lyrics.any((line) => line.hasTranslation))
                                _translationButton(palette),
                              _playButton(app, color),
                              _nextButton(app, color),
                            ],
                          ),
                        ),
                      ),
                    ),
                  ],
                ),
              ),
            if ((_immersive || progress > 0) && lyricBottom > lyricTop + 58)
              Positioned(
                top: lyricTop + 50 + (1 - lyricsEnter) * 24,
                bottom: safe.bottom + 20,
                left: 24,
                right: 24,
                child: IgnorePointer(
                  ignoring: lyricsEnter < .8 || !_immersive,
                  child: Opacity(
                    opacity: lyricsEnter,
                    child: _lines(palette, false, reveal: lyricsEnter),
                  ),
                ),
              ),
          ],
        );
      },
    );
  }

  Widget _landscape(_CoverPalette palette) {
    final app = _app;
    final color = palette.foreground;
    return SafeArea(
      left: false,
      child: Padding(
        padding: const EdgeInsets.fromLTRB(10, 8, 26, 0),
        child: Column(
          children: [
            SizedBox(
              height: 48,
              child: Row(
                children: [
                  Expanded(
                    child: Padding(
                      padding: const EdgeInsets.only(right: 12),
                      child: _TrackTitle(
                        track: app.current,
                        color: color,
                        dim: palette.dim,
                        showAlbum: true,
                        titleSize: 22,
                      ),
                    ),
                  ),
                  _landscapeActions(palette),
                ],
              ),
            ),
            const SizedBox(height: 8),
            Expanded(child: _lines(palette, true)),
            SizedBox(
              height: 54,
              child: Padding(
                padding: const EdgeInsets.only(top: 8),
                child: _layeredTransport(
                  null,
                  child: _landscapeTransport(color),
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _landscapeActions(_CoverPalette palette) => Row(
    mainAxisSize: MainAxisSize.min,
    children: [
      _queueButton(palette.foreground, horizontal: true),
      _togetherButton(palette.foreground),
      if (_lyrics.any((line) => line.hasTranslation))
        _translationButton(palette),
    ],
  );

  Widget _landscapeTransport(Color color) => Row(
    children: [
      Expanded(
        child: PlaybackProgress(
          _app,
          color,
          key: ValueKey(_app.current?.key),
          inline: true,
        ),
      ),
      const SizedBox(width: 12),
      _playButton(_app, color, size: 40),
      _nextButton(_app, color, size: 40),
    ],
  );

  Widget _translationButton(_CoverPalette palette) => _translationToggle(
    _app,
    activeColor: palette.foreground,
    inactiveColor: palette.dim,
  );

  Widget _queueButton(Color color, {bool horizontal = false}) => _PlayerButton(
    _macPlayer && _app.page == PageId.queue ? '收起播放队列' : '播放队列',
    () {
      if (!_macPlayer || _app.page != PageId.queue) {
        _app.go(PageId.queue);
        return;
      }
      final catalogue = _queueTransition(context)?.playerCatalogue;
      if (catalogue == null) {
        _app.back();
      } else {
        catalogue._returnToPlayer();
      }
    },
    selected: _macPlayer && _app.page == PageId.queue,
    color: color,
    glyph: horizontal ? null : _Glyph.queue,
    icon: horizontal ? Icons.queue_music_rounded : null,
  );

  Widget _togetherButton(Color color) => _PlayerButton(
    '一起听',
    () => _app.go(PageId.together),
    color: color,
    glyph: _Glyph.together,
  );

  Widget _lines(
    _CoverPalette palette,
    bool horizontal, {
    double reveal = 1,
    bool settled = true,
    double focus = 0,
    double typeWindow = 1,
    bool? visible,
    Rect? foregroundDisc,
  }) => _LyricsView(
    key: ValueKey(_lyricTrackKey),
    app: _app,
    lines: _lyrics,
    palette: palette,
    translation: _translated,
    horizontal: horizontal,
    rowReveal: horizontal ? reveal : 1,
    centered: _macPlayer || phoneLayout(context),
    focus: focus,
    typeWindow: typeWindow,
    foregroundDisc: foregroundDisc,
    loading: _loadingLyrics || _lyricVersion != _app.lyricVersion,
    visible: visible ?? _app.page == PageId.player,
    hdrActive:
        settled &&
        reveal >= .999 &&
        _hdrRouteReady &&
        palette.foreground == Colors.white,
  );
}

class _TrackTitle extends StatelessWidget {
  const _TrackTitle({
    required this.track,
    required this.color,
    required this.dim,
    required this.titleSize,
    this.subSize = 14,
    this.gap = 4,
    this.showAlbum = false,
    this.playingDolby = false,
  });

  final Track? track;
  final Color color, dim;
  final double titleSize, subSize, gap;
  final bool showAlbum, playingDolby;

  @override
  Widget build(BuildContext context) {
    final source = track;
    final title = source?.title ?? '';
    final subtitle = [
      if (source?.artist.isNotEmpty == true) source!.artist,
      if (showAlbum && source?.album.isNotEmpty == true) source!.album,
    ].join(' · ');
    final name = Text(
      title.isEmpty ? '—' : title,
      maxLines: 1,
      overflow: TextOverflow.ellipsis,
      style: TextStyle(
        color: color,
        fontSize: titleSize,
        fontWeight: FontWeight.w700,
        height: 1.18,
      ),
    );
    final metadata = Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        if (playingDolby && title.isNotEmpty)
          Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Flexible(child: name),
              const SizedBox(width: 6),
              Semantics(
                label: '杜比全景声',
                child: CustomPaint(
                  size: Size.square(
                    MediaQuery.textScalerOf(context).scale(titleSize) * 1.15,
                  ),
                  painter: _PlayerGlyph(_Glyph.dolby, color),
                ),
              ),
            ],
          )
        else
          name,
        SizedBox(height: gap),
        Text(
          subtitle.isEmpty ? ' ' : subtitle,
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
          style: TextStyle(
            color: dim,
            fontSize: subSize,
            fontWeight: FontWeight.w500,
            height: 1.18,
          ),
        ),
      ],
    );
    if (title.isEmpty || !_macPlayer) {
      return metadata;
    }
    return DesktopHint(
      message: subtitle.isEmpty ? title : '$title\n$subtitle',
      excludeFromSemantics: true,
      visibleUnderRoute: _sharedTransportVisible,
      child: metadata,
    );
  }
}
