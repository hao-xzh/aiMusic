part of '../browse.dart';

class _HomePage extends StatefulWidget {
  const _HomePage(this.app, {super.key});
  final Pipo app;

  @override
  State<_HomePage> createState() => _HomePageState();
}

class _HomePageState extends State<_HomePage> with TickerProviderStateMixin {
  Pipo get app => widget.app;
  late List<Track> _tracks = app.home;
  late Set<String> _trackKeys = _tracks.map((track) => track.key).toSet();
  List<Track> _outgoing = [];
  (int, int) _wallOrigin = (0, 0), _previousOrigin = (0, 0);
  late final AnimationController _flip = AnimationController(
    vsync: this,
    value: 1,
  );
  late final Ticker _ticker = createTicker(_tick);
  final _frames = ValueNotifier(0);
  final _wallOffset = ValueNotifier(Offset.zero);
  final _rhythmTime = ValueNotifier(0.0);
  Offset _position = Offset.zero, _velocity = Offset.zero;
  double _idle = 1;
  (int, int) get _step => (_position.dx.floor(), _position.dy.floor());
  Duration? _last;
  bool _pointerDown = false, _dragging = false, _selecting = false;
  (Track, (int, int))? _pressedTile;
  bool _refreshing = false, _reduceMotion = false, _cascade = false;
  String? _refreshError;
  Track? _preview, _selected;
  ({String owner, Track track})? _dismissal;
  Track? get _dismissed => _dismissal?.track;
  (int, int)? _focus, _hero;
  // Keep outgoing cases above their neighbours until the title has faded.
  final _liftOrder = <(int, int)>{};
  final _caseFaces = <(int, int), (Object, Widget, GlobalKey?)>{};
  ({Object layout, List<(int, Track)> tracks, Widget tiles})? _restingWall;
  final _wallGlass = _WallGlass();
  final _wallFocus = FocusNode(debugLabel: '推荐 CD 盒墙');
  final _homeStage = GlobalKey();
  final _caseAnchor = GlobalKey();
  late final _sleeves = <int, GlobalKey>{};
  final _moreAnchor = GlobalKey();
  bool _showingMenu = false;
  final _wallPointers = <int>{};
  bool _wallUpdatePending = false;
  late final _extract = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 405),
  );
  _ExtractedDisc? _extracted;
  PhoneViewport? _viewport;
  int? _openingIndex;
  _WallGrid? _latestGrid;
  bool _phone = false;
  bool get _cases => _phone || usesDesktopLayout;
  late bool _hasWall = _canFillWall(_tracks);
  final _hover = ValueNotifier<Track?>(null);

  // A guest may have only one sleeve. Repeating that sleeve across a
  // desktop hides the recommendation and needlessly runs the wall ticker.
  static bool _canFillWall(List<Track> tracks) {
    final covers = <String>{};
    for (final track in tracks) {
      if (track.cover.isNotEmpty &&
          covers.add(track.cover) &&
          covers.length >= 5) {
        return true;
      }
    }
    return false;
  }

  @override
  void initState() {
    super.initState();
    _flip.addListener(_repaint);
    if (usesDesktopLayout) {
      _hover.addListener(_updateTicker);
    }
    app.addListener(_recommendationsChanged);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _phone = phoneLayout(context);
    if (_phone) {
      final next = phoneViewportOf(context);
      if (_extracted != null && _viewport != next) {
        // Drop the old projected plane before this frame lays out the wall.
        // Complete the wait without cancelling the selected track's push.
        _extracted = null;
        _extract.stop(canceled: false);
      }
      _viewport = next;
    }
    _reduceMotion = MediaQuery.disableAnimationsOf(context);
    _updateTicker();
  }

  @override
  void didUpdateWidget(covariant _HomePage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.app != app) {
      oldWidget.app.removeListener(_recommendationsChanged);
      app.addListener(_recommendationsChanged);
    }
    _updateTicker();
  }

  @override
  void dispose() {
    app.removeListener(_recommendationsChanged);
    _ticker.dispose();
    _flip.dispose();
    if (_cases) _extract.dispose();
    _frames.dispose();
    _wallOffset.dispose();
    _rhythmTime.dispose();
    _wallGlass.dispose();
    _wallFocus.dispose();
    _hover.dispose();
    super.dispose();
  }

  void _updateTicker() {
    final size = MediaQuery.sizeOf(context);
    final needsFrames =
        (_tracks.length > 1 && (!_cases || _hover.value == null)) ||
        (app.playing && _trackKeys.contains(app.current?.key));
    final wallOnScreen = _cases
        ? _hasWall
        : size.width >= 760 || size.height > size.width;
    if (wallOnScreen &&
        !_showingMenu &&
        !_reduceMotion &&
        app.page == PageId.home &&
        needsFrames &&
        TickerMode.valuesOf(context).enabled) {
      if (!_ticker.isActive) {
        _last = null;
        _ticker.start();
      }
    } else if (_ticker.isActive) {
      _velocity = Offset.zero;
      _ticker.stop();
    }
  }

  void _releasePointer(int pointer) {
    _wallPointers.remove(pointer);
    // Let tap-up resolve the original case before the latest wall replaces it.
    if (_wallUpdatePending) scheduleMicrotask(_resumeWallUpdate);
  }

  void _resumeWallUpdate() {
    if (mounted && _wallUpdatePending) _recommendationsChanged();
  }

  void _recommendationsChanged() {
    if (!mounted) return;
    if (_extracted != null && !_selecting && app.page != PageId.player) {
      setState(() => _extracted = null);
    }
    final next = app.home;
    if (!identical(_tracks, next) &&
        _dismissal != null &&
        _dismissal!.owner != _libraryOwner(app)) {
      setState(() => _dismissal = null);
    }
    if (_cases &&
        !identical(_tracks, next) &&
        (_wallPointers.isNotEmpty || _selecting || _showingMenu)) {
      _wallUpdatePending = true;
      _updateTicker();
      return;
    }
    _wallUpdatePending = false;
    if (identical(_tracks, next)) {
      _updateTicker();
      return;
    }
    setState(() {
      _pressedTile = null;
      _outgoing = _tracks;
      _tracks = next;
      if (_cases) {
        _hasWall = _canFillWall(next);
        _liftOrder.clear();
        _restingWall = null;
        _caseFaces.clear();
        if (_phone) _sleeves.clear();
        _hover.value = null;
        _focus = null;
        _hero = null;
      }
      final dismissedKey = _dismissed?.key;
      final removing =
          dismissedKey != null && _trackKeys.contains(dismissedKey);
      _trackKeys = next.map((track) => track.key).toSet();
      final count = math.min(_outgoing.length, _tracks.length);
      var changed = 0;
      for (var i = 0; i < count; i++) {
        if (_outgoing[i].key != _tracks[i].key) changed++;
      }
      _cascade = _outgoing.length != _tracks.length || changed > 1;
      if (_cases) {
        _previousOrigin = _wallOrigin;
        if (_cascade && (!removing || _trackKeys.contains(dismissedKey))) {
          _wallOrigin = _step;
        }
      }
      if (_tracks.isEmpty ||
          _outgoing.isEmpty ||
          _reduceMotion ||
          (_cases && !_hasWall && _tracks.length == 1)) {
        _flip.stop();
        _flip.value = 1;
      } else {
        _velocity = Offset.zero;
        if (!_cases) _position = _position % _tracks.length.toDouble();
        _wallOffset.value = _position % 1.0;
        _flip.duration = Duration(milliseconds: _cascade ? 860 : 540);
        _flip.forward(from: 0);
      }
    });
    _updateTicker();
  }

  void _repaint() => _frames.value++;

  void _tick(Duration time) {
    final elapsed =
        (time - (_last ?? time)).inMicroseconds.clamp(0, 64000) / 1e6;
    _last = time;
    if (app.page != PageId.home || !(_latestGrid?.visible ?? false)) return;
    final rotation =
        _tracks.length > 1 &&
        !_pointerDown &&
        !_dragging &&
        (!_cases || _hover.value == null) &&
        !_selecting &&
        !_flip.isAnimating;
    if (rotation) _tickWall(elapsed);
    if (app.playing && _trackKeys.contains(app.current?.key)) {
      _rhythmTime.value += elapsed;
    }
  }

  void _tickWall(double seconds) {
    if (_velocity != Offset.zero) {
      // Android's HomeCoverWall decays a single velocity vector in tile units.
      final speed = _velocity.distance;
      final next = math.max(0.0, (speed + .4) * math.exp(-3.25 * seconds) - .4);
      final direction = _velocity / speed;
      _advance(direction * ((speed + next) * .5 * seconds));
      _velocity = direction * next;
      _idle = 0;
      return;
    }
    _idle = math.min(1.0, _idle + seconds);
    final ramp = ((_idle - .25) / .35).clamp(0.0, 1.0);
    if (ramp > 0) _advance(Offset(seconds * ramp / (_cases ? 9.5 : 11), 0));
  }

  void _advance(Offset delta) {
    if (_tracks.isEmpty || !delta.isFinite || delta == Offset.zero) return;
    final previous = _step;
    _position += delta;
    // Translate the cached plane until a whole row or column actually wraps.
    _wallOffset.value = _position % 1.0;
    if (_step != previous) _repaint();
  }

  void _stopGlide() {
    _velocity = Offset.zero;
    if (_cases) _idle = 0;
  }

  void _beginDrag(DragStartDetails _) {
    if (_selecting) return;
    _stopGlide();
    _pressedTile = null;
    _pointerDown = false;
    _dragging = true;
    _hover.value = null;
    _focus = null;
    _hero = null;
    _selected = null;
    _repaint();
  }

  void _releaseWall(_WallGrid grid, DragEndDetails event) {
    _dragging = false;
    if (_selecting || _reduceMotion) return;
    final point = event.localPosition;
    final speed =
        grid.displacement(point, point + event.velocity.pixelsPerSecond / 60) *
        60;
    if (speed.isFinite && speed.distance > .35) _velocity = speed * .9;
    _updateTicker();
  }

  void _wheelWall(_WallGrid grid, PointerScrollEvent event) {
    if (_selecting || _dragging || _flip.isAnimating) return;
    _stopGlide();
    if (_focus != null || _hero != null) {
      _hover.value = null;
      _focus = null;
      _hero = null;
      _repaint();
    }
    // The desktop wheel already delivers native momentum events.
    final point = event.localPosition;
    _advance(grid.displacement(point, point - event.scrollDelta));
  }

  Future<void> _refresh() async {
    if (_refreshing) return;
    setState(() {
      _refreshing = true;
      _refreshError = null;
    });
    try {
      await app.refreshHomeRecommendations();
    } catch (_) {
      if (mounted) setState(() => _refreshError = '推荐加载失败，请稍后重试');
    } finally {
      if (mounted) setState(() => _refreshing = false);
    }
  }

  Rect _wallViewport(Size size) {
    if (!_phone || !phoneLandscape(context)) return Offset.zero & size;
    final safe = MediaQuery.paddingOf(context);
    return Rect.fromLTRB(
      phoneRailInset(context),
      safe.top,
      size.width - safe.right,
      size.height - phoneFooterHeight(context, app),
    );
  }

  _ExtractedDisc? _discFromCase(Track track, Animation<double> motion) {
    final box = _caseAnchor.currentContext?.findRenderObject();
    final stage = _homeStage.currentContext?.findRenderObject();
    if (box is! RenderBox ||
        stage is! RenderBox ||
        !box.attached ||
        !stage.attached ||
        !box.hasSize ||
        !stage.hasSize ||
        box.size.isEmpty ||
        stage.size.isEmpty) {
      return null;
    }
    final plane = box.getTransformTo(stage);
    final size = box.size;
    final view = _wallViewport(stage.size);
    if (view.isEmpty) return null;
    final center = MatrixUtils.transformPoint(plane, size.center(Offset.zero));
    final right = center.dx < view.left + view.width * .58;
    final rim = MatrixUtils.transformPoint(
      plane,
      Offset(right ? size.width : 0, size.height / 2),
    );
    final printSize = (rim - center).distance * 1.84;
    final diameter = _phone && phoneLandscape(context)
        ? math.min(printSize, view.shortestSide)
        : printSize;
    if (!diameter.isFinite || diameter <= 0) return null;
    final exit = center + (rim - center) * 1.96;
    final margin = math.min(diameter * .52, view.shortestSide / 2);
    final landing = Rect.fromCenter(
      center: Offset(
        exit.dx.clamp(view.left + margin, view.right - margin),
        exit.dy.clamp(view.top + margin, view.bottom - margin),
      ),
      width: diameter,
      height: diameter,
    );
    return _ExtractedDisc(
      track: track,
      motion: motion,
      plane: plane,
      box: size,
      right: right,
      landing: landing,
    );
  }

  Future<void> _pullFromCase(Track track) async {
    final disc = _discFromCase(track, _extract);
    if (disc == null) return;
    _extract.reset();
    setState(() => _extracted = disc);
    await _extract.forward().orCancel;
  }

  Future<void> _playTile(Track track, (int, int)? cell) async {
    if (_selecting || (_cases && _flip.isAnimating)) return;
    final index = _tracks.indexWhere((item) => item.key == track.key);
    if (index < 0) return;
    final tracks = _tracks;
    final queue = [...tracks.skip(index), ...tracks.take(index)];
    final oldPage = app.page;
    final navigation = app.navigationRevision;
    var selection = app.playbackSelectionRevision;
    bool current() =>
        mounted &&
        app.page == oldPage &&
        (!isMobilePlatform ||
            (oldPage == PageId.home &&
                app.navigationRevision == navigation &&
                app.playbackSelectionRevision == selection));
    _stopGlide();
    setState(() {
      _hero = cell;
      if (_cases) _openingIndex = index;
      _selecting = true;
      _selected = null;
      _preview = null;
      _focus = _cases ? cell : null;
    });
    var opened = false;
    try {
      await SchedulerBinding.instance.endOfFrame;
      if (!current() || (isMobilePlatform && !identical(tracks, _tracks))) {
        return;
      }
      final viewport = _viewport;
      final playback = app.playHome(queue);
      selection = app.playbackSelectionRevision;
      // Local playback publishes the selected track before resolving its
      // stream. Don't leave the extracted CD parked outside the case while
      // waiting for the network. A room still needs its remote confirmation.
      if (_cases && !app.externalPlayback && app.current?.key == track.key) {
        unawaited(
          playback.catchError((Object _) {
            if (mounted &&
                (!isMobilePlatform ||
                    app.playbackSelectionRevision == selection) &&
                app.current?.key == track.key) {
              app.report('无法播放，请稍后重试');
            }
          }),
        );
        if (!_reduceMotion) await _pullFromCase(track);
      } else {
        await Future.wait([
          playback,
          if (_cases && !_reduceMotion) _pullFromCase(track),
        ]);
      }
      final remeasure =
          mounted && _phone && viewport != _viewport && !_reduceMotion;
      if (remeasure) await SchedulerBinding.instance.endOfFrame;
      if (current() && app.current?.key == track.key) {
        if (remeasure) {
          // A rotated wall may have no visible slot for this track. In that
          // case let the player draw its own disc without a stale Hero.
          _extracted = _discFromCase(track, kAlwaysCompleteAnimation);
        }
        app.go(PageId.player);
        opened = true;
      }
    } on TickerCanceled {
      return;
    } catch (_) {
      if (!isMobilePlatform || current()) app.report('无法播放，请稍后重试');
    } finally {
      if (mounted) {
        setState(() {
          _selecting = false;
          _openingIndex = null;
          if (!opened) _extracted = null;
          if (_cases) {
            _focus = null;
            _hover.value = null;
          }
        });
        _resumeWallUpdate();
      }
    }
  }

  Future<void> _more(
    Track track, {
    Offset? at,
    (int, int)? cell,
    GlobalKey? sleeve,
  }) async {
    if (_showingMenu) return;
    DiscMenuOrigin? phoneDisc;
    if (_phone) {
      if (_dragging || _selecting || _wallPointers.length > 1) return;
      // A list item already points at its next track during the sleeve flip.
      if (_latestGrid == null && _flip.isAnimating) return;
      // The same track can occupy several slots. Measure exactly the pressed
      // case, including the wall's perspective, glide, lift or sleeve rotation.
      final original = _latestGrid;
      phoneDisc = DiscMenuOrigin.cover(() {
        if (!mounted) return null;
        final grid = _latestGrid;
        if (grid == null) {
          return (sleeve ?? _sleeves[_tracks.indexOf(track)])?.currentContext;
        }
        // Rotation re-ranks the slots. Return to the same song in the new
        // projection rather than the song that inherited the previous slot.
        final at = identical(original, grid) && cell != null
            ? cell
            : _wallCellFor(grid, track);
        if (at == null) return null;
        final step = _step;
        return _caseFaces[(at.$1 + step.$2, at.$2 + step.$1)]
            ?.$3
            ?.currentContext;
      });
    }
    final owner = _libraryOwner(app);
    final button = !_phone && _cases ? _moreAnchor.currentContext : null;
    if (button != null || _phone) {
      _showingMenu = true;
      _stopGlide();
      _updateTicker();
    }
    try {
      await _trackActions(
        context,
        app,
        track,
        menuAnchor: button == null ? null : (button: button, point: at),
        phoneDisc: phoneDisc,
        onNotInterested: () {
          if (!mounted || owner != _libraryOwner(app)) return;
          app.dislike(track);
          if (mounted) {
            setState(() {
              _dismissal = (owner: owner, track: track);
              _selected = null;
              _focus = null;
            });
          }
        },
      );
    } finally {
      if (mounted && _showingMenu) {
        _showingMenu = false;
        _resumeWallUpdate();
        _updateTicker();
      }
    }
  }

  void _undoDismissal() {
    final dismissal = _dismissal;
    if (dismissal == null) return;
    if (dismissal.owner == _libraryOwner(app)) {
      app.restoreRecommendation(dismissal.track);
    }
    setState(() => _dismissal = null);
  }

  Widget _homeNotices() => Column(
    crossAxisAlignment: CrossAxisAlignment.start,
    children: [
      if (_refreshError case final message?)
        _Notice(message, action: '重试', onAction: _refresh),
      if (_dismissed case final track?)
        _Notice(
          '已将《${track.title}》标记为不感兴趣',
          action: '撤销',
          onAction: _undoDismissal,
        ),
      if (app.accounts.isEmpty)
        _Notice(
          '登录音乐账号后，推荐会参考你的歌单和喜欢的歌曲',
          action: '登录',
          onAction: () => app.go(PageId.login),
        ),
    ],
  );

  String get _caption {
    final caption = app.pref<String>('homeCaption', '');
    if (_tracks.isEmpty) return _refreshing ? '正在探索你会喜欢的歌…' : '暂无推荐';
    if (_refreshing) return '正在为你发现新的歌…';
    return caption.isEmpty ? '根据你的口味挑选' : caption;
  }

  Widget _refreshButton({bool wide = false}) {
    if (_refreshing) {
      return const Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          SizedBox.square(
            dimension: 14,
            child: CircularProgressIndicator(strokeWidth: 1.5, color: muted),
          ),
          SizedBox(width: 8),
          Text('探索中…', style: TextStyle(color: muted)),
        ],
      );
    }
    if (_refreshError != null) return const SizedBox.shrink();
    final label = _tracks.isEmpty ? '获取推荐' : '换一批';
    return TextButton(
      onPressed: _refresh,
      style: TextButton.styleFrom(foregroundColor: wide ? muted : ink),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        spacing: 6,
        children: [
          if (!wide) const Icon(Icons.refresh_rounded, size: 17),
          Text(label),
          if (wide) const Text('✦'),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) => LayoutBuilder(
    builder: (context, constraints) {
      if (_cases) {
        return Listener(
          onPointerDown: (event) => _wallPointers.add(event.pointer),
          onPointerUp: (event) => _releasePointer(event.pointer),
          onPointerCancel: (event) => _releasePointer(event.pointer),
          child: _desktopHome(constraints),
        );
      }
      final wide =
          MediaQuery.sizeOf(context).width >= 760 ||
          constraints.maxWidth > constraints.maxHeight;
      final cover = _tracks.firstOrNull?.cover ?? '';
      final artwork = cover.isNotEmpty
          ? cover
          : app.playlists.where((p) => p.cover.isNotEmpty).firstOrNull?.cover ??
                defaultCover;
      if (wide &&
          MediaQuery.sizeOf(context).width >= 760 &&
          constraints.maxWidth >= 660 &&
          constraints.maxHeight >= 400 &&
          _tracks.isNotEmpty) {
        return _splitHome(constraints);
      }
      if (wide) {
        _latestGrid = null;
        return _ArtworkTint(
          artwork,
          const Color(0xff1c2937),
          builder: (sample) =>
              _wideHome(constraints, artwork, Color.lerp(bg, sample, .25)!),
        );
      }
      final grid = _WallGrid(constraints.biggest);
      _latestGrid = grid;
      return _ArtworkTint(
        artwork,
        bg,
        builder: (sample) => _portraitHome(grid, Color.lerp(bg, sample, .16)!),
      );
    },
  );

  Widget _splitHome(BoxConstraints box) {
    final wallWidth = (box.maxWidth * .49).clamp(315.0, 690.0);
    final grid = _WallGrid(Size(wallWidth, box.maxHeight));
    _latestGrid = grid;
    return Row(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        SizedBox(
          width: wallWidth,
          child: _ArtworkTint(
            _tracks.first.cover,
            bg,
            builder: (sample) => _portraitHome(
              grid,
              Color.lerp(bg, sample, .16)!,
              embedded: true,
            ),
          ),
        ),
        Expanded(
          child: SafeArea(
            left: false,
            bottom: false,
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 20),
              child: Column(
                children: [
                  const SizedBox(height: 14),
                  Row(
                    children: [
                      Expanded(child: Text('为你推荐', style: _heading(22))),
                      _refreshButton(wide: true),
                    ],
                  ),
                  _homeNotices(),
                  const SizedBox(height: 12),
                  Expanded(child: _trackList(grid)),
                ],
              ),
            ),
          ),
        ),
      ],
    );
  }

  Widget _trackList(_WallGrid grid) => ListView.builder(
    key: const PageStorageKey('home-split-recommendations'),
    itemCount: _tracks.length,
    itemBuilder: (context, i) => _recommendationRow(i, grid),
  );

  Widget _recommendationRow(int index, _WallGrid? grid) {
    final track = _tracks[index];
    return Padding(
      key: ValueKey(track.key),
      padding: const EdgeInsets.only(bottom: 10),
      child: _TrackRow(
        track,
        current: app.current?.key == track.key,
        onPlay: () =>
            _playTile(track, grid == null ? null : _wallCellFor(grid, track)),
        onMore: () => _more(track),
      ),
    );
  }

  Widget _wideHome(BoxConstraints constraints, String cover, Color surface) {
    final bottom = MediaQuery.viewPaddingOf(context).bottom;
    return Stack(
      fit: StackFit.expand,
      children: [
        ColoredBox(color: surface),
        Align(
          alignment: Alignment.topCenter,
          child: SizedBox(
            width: double.infinity,
            height: math.min(460, constraints.maxHeight * .92),
            child: _FadedCover(
              cover,
              surface: surface,
              alignment: Alignment.topCenter,
            ),
          ),
        ),
        SafeArea(
          bottom: false,
          child: CustomScrollView(
            key: const PageStorageKey('home-recommendations'),
            slivers: [
              SliverPadding(
                padding: const EdgeInsets.symmetric(horizontal: 22),
                sliver: SliverToBoxAdapter(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      _Brand(app, coverGlass: true),
                      SizedBox(
                        height: (constraints.maxHeight * .17).clamp(72, 148),
                      ),
                      Row(
                        children: [
                          Expanded(
                            child: Text(
                              _caption,
                              style: _heading(_caption.length > 24 ? 22 : 26),
                            ),
                          ),
                          const SizedBox(width: 14),
                          _playButton(
                            _tracks.isEmpty || _selecting
                                ? null
                                : () => _playTile(_tracks.first, null),
                            size: 58,
                            label: '播放本批推荐',
                          ),
                        ],
                      ),
                      const SizedBox(height: 12),
                      Row(
                        children: [
                          const Expanded(
                            child: Text(
                              '为你推荐',
                              style: TextStyle(color: muted, fontSize: 14),
                            ),
                          ),
                          _refreshButton(wide: true),
                        ],
                      ),
                      if (_tracks.isEmpty &&
                          !_refreshing &&
                          _refreshError == null)
                        const _EmptyArtwork('home'),
                    ],
                  ),
                ),
              ),
              SliverPadding(
                padding: const EdgeInsets.symmetric(horizontal: 22),
                sliver: SliverList.builder(
                  itemCount: _tracks.length,
                  itemBuilder: (_, index) => _recommendationRow(index, null),
                ),
              ),
              SliverPadding(
                padding: EdgeInsets.fromLTRB(22, 0, 22, 20 + bottom),
                sliver: SliverToBoxAdapter(child: _homeNotices()),
              ),
            ],
          ),
        ),
      ],
    );
  }

  (Track, (int, int))? _hit(_WallGrid grid, Offset press) {
    if (_tracks.isEmpty || _selecting) return null;
    final point = MatrixUtils.transformPoint(grid.inverse, press);
    final index = _step;
    final offset = _wallOffset.value;
    final row = (point.dy / grid.pitch + offset.dy + .18).floor();
    final column = grid.columnAt(point.dx, offset, row + index.$2);
    final left = grid.left(column, offset, row + index.$2);
    final top = grid.top(row, offset);
    if (point.dx > left + grid.side || point.dy > top + grid.side) return null;
    final track = _tracks[grid.index(row, column, index, _tracks.length)];
    if (_flip.isAnimating &&
        _outgoing.isNotEmpty &&
        _outgoing[grid.index(
                  row,
                  column,
                  index,
                  _outgoing.length,
                  outgoing: true,
                )]
                .key !=
            track.key &&
        _phase(row, column) < .95) {
      return null;
    }
    return (track, (row, column));
  }

  double _phase(int row, int column) {
    final delay = _cascade ? ((row * 2 + column + 2) * .014).clamp(0, .32) : 0;
    final phase = ((_flip.value - delay) / (_cascade ? .68 : 1)).clamp(
      0.0,
      1.0,
    );
    return phase * phase * (3 - 2 * phase);
  }

  void _hoverTile(_WallGrid grid, Offset? point) {
    if (_dragging || _selecting || _velocity != Offset.zero || !mounted) return;
    final hit = point == null ? null : _hit(grid, point);
    if (_focus == hit?.$2 && _hover.value == hit?.$1) return;
    _focus = hit?.$2;
    if (_focus case final cell?) {
      final slot = (cell.$1 + _step.$2, cell.$2 + _step.$1);
      _liftOrder
        ..remove(slot)
        ..add(slot);
    }
    _hover.value = hit?.$1;
    _repaint();
  }

  Widget _portraitHome(
    _WallGrid grid,
    Color tint, {
    bool embedded = false,
    bool desktop = false,
  }) {
    final window = MediaQuery.viewPaddingOf(context);
    final bottom = embedded
        ? 18.0
        : window.bottom + 70 + (app.current != null ? 76 : 0);
    return ClipRect(
      child: Stack(
        fit: StackFit.expand,
        children: [
          ColoredBox(color: tint),
          Listener(
            onPointerDown: desktop || isMobilePlatform
                ? (event) {
                    if (desktop) {
                      _stopGlide();
                      if (!_wallFocus.hasFocus) _wallFocus.requestFocus();
                    }
                    if (isMobilePlatform) {
                      // The tap recognizer can wait for drag arbitration.
                      // Capture the visible sleeve before the next wall tick.
                      _pressedTile = _pointerDown
                          ? null
                          : _hit(grid, event.localPosition);
                      _pointerDown = true;
                    }
                  }
                : null,
            onPointerUp: isMobilePlatform ? (_) => _pointerDown = false : null,
            onPointerCancel: isMobilePlatform
                ? (_) {
                    _pointerDown = false;
                    _pressedTile = null;
                  }
                : null,
            onPointerSignal: desktop
                ? (event) {
                    if (event is PointerScrollEvent) _wheelWall(grid, event);
                  }
                : null,
            child: MouseRegion(
              cursor: desktop ? SystemMouseCursors.click : MouseCursor.defer,
              onHover: desktop
                  ? (event) => _hoverTile(grid, event.localPosition)
                  : null,
              onExit: desktop ? (_) => _hoverTile(grid, null) : null,
              child: GestureDetector(
                // Embedded pages expose each song separately.
                excludeFromSemantics: embedded,
                behavior: HitTestBehavior.opaque,
                onTapDown: (_) => _pointerDown = true,
                onTapCancel: () {
                  _pointerDown = false;
                  _pressedTile = null;
                },
                onTapUp: (event) {
                  _pointerDown = false;
                  final hit = isMobilePlatform
                      ? _pressedTile
                      : _hit(grid, event.localPosition);
                  _pressedTile = null;
                  if (hit != null) _playTile(hit.$1, hit.$2);
                },
                onLongPressStart: (event) {
                  final hit = _hit(grid, event.localPosition);
                  if (hit == null) return;
                  if (_phone || isPadDevice) {
                    _pointerDown = false;
                    unawaited(
                      _more(
                        hit.$1,
                        at: isPadDevice ? event.globalPosition : null,
                        cell: hit.$2,
                      ),
                    );
                    return;
                  }
                  setState(() {
                    _pointerDown = true;
                    _preview = hit.$1;
                    _selected = hit.$1;
                    _focus = hit.$2;
                  });
                },
                onLongPressEnd: (_) => setState(() {
                  _pointerDown = false;
                  _preview = null;
                  _focus = null;
                }),
                onSecondaryTapUp: (event) {
                  final hit = _hit(grid, event.localPosition);
                  if (hit != null) {
                    _more(hit.$1, at: event.globalPosition, cell: hit.$2);
                  }
                },
                onPanStart: desktop ? _beginDrag : null,
                onPanUpdate: !desktop
                    ? null
                    : (event) {
                        if (_selecting) return;
                        final to = event.localPosition;
                        _advance(grid.displacement(to - event.delta, to));
                      },
                onPanEnd: desktop ? (event) => _releaseWall(grid, event) : null,
                onPanCancel: desktop ? () => _dragging = false : null,
                onHorizontalDragStart: desktop ? null : _beginDrag,
                onHorizontalDragUpdate: desktop
                    ? null
                    : (event) {
                        if (!_selecting) {
                          _advance(Offset(-event.delta.dx / grid.pitch, 0));
                        }
                      },
                onHorizontalDragEnd: desktop ? null : (_) => _dragging = false,
                onHorizontalDragCancel: desktop
                    ? null
                    : () => _dragging = false,
                child: ValueListenableBuilder<Offset>(
                  valueListenable: _wallOffset,
                  child: ExcludeSemantics(
                    excluding: embedded && !desktop,
                    child: RepaintBoundary(
                      child: ValueListenableBuilder<int>(
                        valueListenable: _frames,
                        builder: (_, _, _) =>
                            _wallTiles(grid, exposeSongs: !embedded || desktop),
                      ),
                    ),
                  ),
                  builder: (_, offset, sleeves) => Transform(
                    transform: Matrix4.copy(grid.plane)
                      ..multiply(
                        Matrix4.translationValues(
                          -offset.dx * grid.pitch,
                          -offset.dy * grid.pitch,
                          0,
                        ),
                      ),
                    child: sleeves,
                  ),
                ),
              ),
            ),
          ),
          if (!desktop) ...[
            IgnorePointer(
              child: DecoratedBox(
                decoration: BoxDecoration(
                  gradient: LinearGradient(
                    begin: Alignment.topCenter,
                    end: Alignment.bottomCenter,
                    stops: const [0, .15, .33, .57, .77, 1],
                    colors: [
                      Colors.black.withValues(alpha: .65),
                      Colors.black.withValues(alpha: .5),
                      Colors.transparent,
                      Colors.transparent,
                      Colors.black.withValues(alpha: .54),
                      Colors.black.withValues(alpha: .78),
                    ],
                  ),
                ),
              ),
            ),
            Positioned(
              top: window.top,
              left: 22,
              right: 22,
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  if (embedded)
                    const SizedBox(height: 20)
                  else
                    _Brand(app, coverGlass: true),
                  const SizedBox(height: 6),
                  Text(
                    _preview?.title ?? _caption,
                    maxLines: 2,
                    overflow: TextOverflow.ellipsis,
                    style:
                        _heading(
                          _preview != null
                              ? 20
                              : _caption.length > 24
                              ? 19
                              : 22,
                        ).copyWith(
                          shadows: const [
                            Shadow(blurRadius: 4, color: Colors.black),
                          ],
                        ),
                  ),
                  if (_preview case final track?)
                    Text(
                      track.artist,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(
                        fontSize: 14,
                        color: Color(0xd6ffffff),
                      ),
                    ),
                ],
              ),
            ),
            Positioned(
              left: 22,
              right: 22,
              bottom: math.min(bottom + 8, grid.size.height * .35),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      if (!embedded) _refreshButton(),
                      const Spacer(),
                      if (_selected case final track?)
                        _toolbarButton(
                          Icons.more_horiz_rounded,
                          '${track.title}的歌曲操作',
                          () => _more(track),
                        ),
                      _playButton(
                        _tracks.isEmpty || _selecting
                            ? null
                            : () {
                                final track = _tracks.first;
                                final hit = _wallCellFor(grid, track);
                                _playTile(track, hit);
                              },
                        size: 52,
                        label: '播放本批推荐',
                      ),
                    ],
                  ),
                  if (!embedded) _homeNotices(),
                ],
              ),
            ),
          ],
        ],
      ),
    );
  }

  (int, int)? _wallCellFor(_WallGrid grid, Track track) {
    final step = _step;
    final viewport = _wallViewport(grid.size);
    for (var row = grid.desktop ? grid.firstRow : 2; row <= grid.rows; row++) {
      for (
        var column = grid.desktop ? grid.firstColumn : 0;
        column <= grid.columns;
        column++
      ) {
        if (_tracks[grid.index(row, column, step, _tracks.length)].key !=
            track.key) {
          continue;
        }
        final point = MatrixUtils.transformPoint(
          grid.plane,
          Offset(
            grid.left(column, _wallOffset.value, row + step.$2) + grid.side / 2,
            grid.top(row, _wallOffset.value) + grid.side / 2,
          ),
        );
        if (viewport.deflate(grid.side * .2).contains(point)) {
          return (row, column);
        }
      }
    }
    return null;
  }

  Widget _wallTiles(_WallGrid grid, {required bool exposeSongs}) {
    final step = _step;
    final current = app.current;
    final playing = app.playing;
    // The fractional drift and playing badge have their own listeners.
    // Reuse only the stationary grid below them across route notifications.
    final resting =
        _phone &&
        grid.desktop &&
        _flip.isCompleted &&
        !_selecting &&
        _openingIndex == null &&
        _extracted == null &&
        _focus == null &&
        _hover.value == null &&
        _preview == null &&
        _selected == null &&
        _liftOrder.isEmpty &&
        !_showingMenu &&
        !_wallUpdatePending &&
        !_pointerDown &&
        _pressedTile == null &&
        !_dragging &&
        _wallPointers.isEmpty &&
        _velocity == Offset.zero;
    final layout = resting
        ? (
            grid,
            step,
            _frames.value,
            _tracks,
            _tracks.length,
            current,
            playing,
            _reduceMotion,
            exposeSongs,
            _viewport,
            MediaQuery.devicePixelRatioOf(context),
          )
        : null;
    final cached = _restingWall;
    // A replacement with the same song key can change both the print and
    // the semantics callbacks. Check only the records used by this grid.
    if (cached != null &&
        cached.layout == layout &&
        cached.tracks.every((row) => identical(_tracks[row.$1], row.$2))) {
      return cached.tiles;
    }
    _restingWall = null;
    final records = resting ? <(int, Track)>[] : null;
    final seen = <String>{};
    final tiles = <Widget>[];
    final warm = <Widget>[];
    final entries = <Widget>[];
    final retained = <(int, int)>{};
    Widget? liftedTile;
    final fading = <(int, int), Widget>{};
    final side = grid.side;
    final currentKey = current?.key;
    final flipping = _flip.isAnimating && _outgoing.isNotEmpty;
    for (final cellFrame in grid.cells(step.$2)) {
      final row = cellFrame.row, column = cellFrame.column;
      final left = cellFrame.left, top = cellFrame.top;
      final index = _tracks.isEmpty
          ? null
          : grid.index(row, column, step, _tracks.length);
      final incoming = index == null ? null : _tracks[index];
      if (index != null && incoming != null) records?.add((index, incoming));
      final outgoing = !flipping
          ? null
          : _outgoing[grid.index(
              row,
              column,
              step,
              _outgoing.length,
              outgoing: true,
            )];
      final phase = outgoing == null || incoming?.key == outgoing.key
          ? 1.0
          : _phase(row, column);
      final track = phase < .5 ? outgoing : incoming;
      final angle = phase == 1
          ? 0.0
          : math.pi * (phase < .5 ? phase : phase - 1);
      final cell = (row, column);
      final slot = (row + step.$2, column + step.$1);
      if (grid.desktop) retained.add(slot);
      final lifted = grid.desktop && _focus == cell;
      Widget face = grid.desktop && track != null
          ? _caseTile(
              track,
              side,
              lifted,
              _hero == cell && _selecting,
              slot: slot,
              currentKey: currentKey,
              playing: playing,
            )
          : _WallSleeve(
              track?.cover ?? '',
              selected: _focus == cell || (_selecting && _hero == cell),
              current: track != null && track.key == currentKey,
              time: _rhythmTime,
              playing: playing,
              decodeWidth: (side * MediaQuery.devicePixelRatioOf(context))
                  .clamp(1, 384)
                  .ceil(),
            );
      if (!grid.desktop && track != null && _hero == cell) {
        face = Hero(tag: 'cover:${track.key}', child: face);
      }
      if (exposeSongs &&
          track != null &&
          cellFrame.onScreen &&
          seen.add(track.key)) {
        final action = Semantics(
          container: grid.desktop,
          button: true,
          label: [
            '播放${track.title}',
            track.artist,
          ].where((s) => s.isNotEmpty).join('，'),
          onTap: () => _playTile(track, cell),
          onLongPress: () => _more(track, cell: cell),
          child: grid.desktop ? const SizedBox.expand() : face,
        );
        if (grid.desktop) {
          // Keep hit descriptions in grid order even as hovered cases
          // change depth and the print underneath flips or leaves the wall.
          entries.add(
            Positioned(
              key: ValueKey(cell),
              left: left,
              top: top,
              width: side,
              height: side,
              child: action,
            ),
          );
        } else {
          face = action;
        }
      }
      final tile = Positioned(
        key: grid.desktop ? ValueKey(slot) : ValueKey(cell),
        left: left,
        top: top,
        width: side,
        height: side,
        child: grid.desktop && angle == 0
            ? face
            : Transform(
                alignment: Alignment.center,
                transform: Matrix4.identity()
                  ..setEntry(3, 2, .003)
                  ..rotateY(angle),
                child: face,
              ),
      );
      if (lifted) {
        liftedTile = tile;
      } else if (grid.desktop && _liftOrder.contains(slot)) {
        fading[slot] = tile;
      } else if (grid.desktop && !cellFrame.near) {
        warm.add(tile);
      } else {
        tiles.add(tile);
      }
    }
    if (!grid.desktop) return Stack(clipBehavior: Clip.none, children: tiles);
    _caseFaces.removeWhere((slot, _) => !retained.contains(slot));
    _liftOrder.removeWhere((slot) => !retained.contains(slot));
    final wall = Stack(
      clipBehavior: Clip.none,
      children: [
        Positioned.fill(
          child: ExcludeSemantics(
            child: Stack(
              clipBehavior: Clip.none,
              children: [
                ...tiles,
                ...warm,
                for (final slot in _liftOrder) ?fading[slot],
                ?liftedTile,
              ],
            ),
          ),
        ),
        ...entries,
      ],
    );
    if (layout != null && records != null) {
      _restingWall = (layout: layout, tracks: records, tiles: wall);
    }
    return wall;
  }
}

typedef _WallCell = ({
  int row,
  int column,
  double left,
  double top,
  bool near,
  bool onScreen,
});

class _WallGrid {
  _WallGrid(
    this.size, {
    this.desktop = false,
    this.phone = false,
    this.centre,
    this.origin = (0, 0),
    this.previousOrigin = (0, 0),
  }) : pitch = phone
           ? (size.shortestSide / 2.85).clamp(108.0, 167.0)
           : desktop
           ? (size.width / 4.35).clamp(114.0, 234.0)
           : math.max(1, math.min(size.width / 3.35, 142)),
       plane = _projection(size) {
    inverse = Matrix4.inverted(plane);
  }

  final Size size;
  final bool desktop, phone;
  final Offset? centre;
  final (int, int) origin, previousOrigin;
  final double pitch;
  final Matrix4 plane;
  late final Matrix4 inverse;
  bool get visible => !size.isEmpty;
  double get side => math.max(1, (pitch - (desktop ? 8 : 5)).roundToDouble());
  // Take the inverse projection of the complete window. The horizontal tilt
  // exposes extra rows near the corners of short, wide desktop windows.
  late final _visiblePlane = MatrixUtils.transformRect(
    inverse,
    Offset.zero & size,
  );
  late final firstColumn = desktop
      ? (_visiblePlane.left / pitch).floor() - 2
      : -3;
  late final firstRow = desktop
      ? (_visiblePlane.top / pitch + .18).floor() - 1
      : -2;
  late final columns = desktop
      ? (_visiblePlane.right / pitch).ceil() + 1
      : (size.width / pitch).ceil() + 3;
  late final rows = desktop
      ? (_visiblePlane.bottom / pitch + .18).ceil() + 1
      : (size.height / pitch).ceil() + 2;
  // Parity belongs to the absolute row. Wrapping a row during a vertical
  // glide must not flip the stagger of all the other printed cases.
  double _stagger(int row) => desktop && row.isOdd ? .5 : 0;
  double left(int col, Offset offset, int row) =>
      (col + _stagger(row) - offset.dx) * pitch;
  int columnAt(double x, Offset offset, int row) =>
      (x / pitch + offset.dx - _stagger(row)).floor();
  double top(int row, [Offset offset = Offset.zero]) =>
      (row - .18 - offset.dy) * pitch;

  // Projection and culling depend only on the viewport and absolute row
  // parity. Track assignments, hover order and flip timing stay live.
  late final _evenCells = _projectCells(0);
  late final _oddCells = _projectCells(1);
  List<_WallCell> cells(int stepY) =>
      desktop && stepY.isOdd ? _oddCells : _evenCells;

  List<_WallCell> _projectCells(int parity) {
    final screen = Offset.zero & size;
    final viewport = screen.inflate(pitch * 2);
    final near = screen.inflate(pitch * .62);
    final travel = Offset(-pitch, -pitch);
    final result = <_WallCell>[];
    for (var row = firstRow; row <= rows; row++) {
      final y = top(row);
      for (var column = firstColumn; column <= columns; column++) {
        final x = left(column, Offset.zero, row + parity);
        if (desktop) {
          final region = Rect.fromLTWH(x, y, side, side);
          final swept = region.expandToInclude(region.shift(travel));
          if (!swept.overlaps(_visiblePlane) ||
              !MatrixUtils.transformRect(plane, swept).overlaps(screen)) {
            continue;
          }
        }
        final point = MatrixUtils.transformPoint(
          plane,
          Offset(x + side / 2, y + side / 2),
        );
        if (!desktop && !viewport.contains(point)) continue;
        result.add((
          row: row,
          column: column,
          left: x,
          top: y,
          near: near.contains(point),
          onScreen: screen.contains(point),
        ));
      }
    }
    return result;
  }

  Offset displacement(Offset from, Offset to) =>
      (MatrixUtils.transformPoint(inverse, from) -
          MatrixUtils.transformPoint(inverse, to)) /
      pitch;

  // Give the centre of a fresh wall the best-ranked records. In particular,
  // a partly visible first row must never wrap into the tail of the library.
  // Only the small viewport is ranked. A cell keeps its absolute slot during
  // a glide, including while its old and new sleeves turn over.
  late final _span = columns - firstColumn + 1;
  late final _evenOrder = _frontOrder(0);
  late final _oddOrder = _frontOrder(1);

  List<int> _frontOrder(int parity) {
    final centre =
        this.centre ??
        (phone
            ? Offset(size.width / 2, size.height * .43)
            : Offset(
                (size.width + desktopRailWidth) / 2,
                (size.height +
                        desktopTitleInset -
                        desktopDockExtent(size.width - desktopRailWidth)) /
                    2,
              ));
    final scores = <double>[];
    for (var row = firstRow; row <= rows; row++) {
      for (var col = firstColumn; col <= columns; col++) {
        final point = MatrixUtils.transformPoint(
          plane,
          Offset(
            left(col, Offset.zero, row + parity) + side / 2,
            top(row) + side / 2,
          ),
        );
        final delta = point - centre;
        scores.add(
          delta.scale(1 / size.width, 1 / size.height).distanceSquared,
        );
      }
    }
    final cells = List.generate(scores.length, (index) => index)
      ..sort((a, b) {
        final order = scores[a].compareTo(scores[b]);
        return order != 0 ? order : a.compareTo(b);
      });
    final order = List.filled(cells.length, 0);
    for (final (rank, cell) in cells.indexed) {
      order[cell] = rank;
    }
    return order;
  }

  int index(
    int row,
    int col,
    (int, int) step,
    int total, {
    bool outgoing = false,
  }) {
    if (desktop) {
      final base = outgoing ? previousOrigin : origin;
      final slots = base.$2.isEven ? _evenOrder : _oddOrder;
      final cell =
          (row + step.$2 - base.$2 - firstRow) * _span +
          col +
          step.$1 -
          base.$1 -
          firstColumn;
      return (cell >= 0 && cell < slots.length ? slots[cell] : cell) % total;
    }
    final stride = (size.width / pitch).ceil();
    return ((row - 1 + step.$2) * (stride % total == 0 ? stride + 1 : stride) +
            col +
            step.$1) %
        total;
  }

  static Matrix4 _projection(Size size) {
    final x = size.width / 2, y = size.height / 2;
    final plane = Matrix4.identity()
      ..setEntry(0, 0, .89)
      ..setEntry(1, 1, .89 / 1.07)
      ..setEntry(3, 1, size.height <= 0 ? 0 : (.89 / 1.07 - 1) / size.height);
    return Matrix4.translationValues(x, y, 0)
      ..rotateZ(13 * math.pi / 180)
      ..multiply(Matrix4.translationValues(0, -y, 0))
      ..multiply(plane)
      ..multiply(Matrix4.translationValues(-x, 0, 0));
  }
}

class _WallSleeve extends StatelessWidget {
  const _WallSleeve(
    this.artwork, {
    required this.selected,
    required this.current,
    required this.time,
    required this.playing,
    required this.decodeWidth,
  });
  final String artwork;
  final bool selected, current, playing;
  final ValueListenable<double> time;
  final int decodeWidth;

  @override
  Widget build(BuildContext context) => DecoratedBox(
    decoration: BoxDecoration(
      borderRadius: BorderRadius.circular(6),
      boxShadow: const [
        BoxShadow(color: Color(0xff282528), offset: Offset(0, 2)),
        BoxShadow(color: Color(0x80000000), offset: Offset(0, 4)),
      ],
    ),
    child: ClipRRect(
      borderRadius: BorderRadius.circular(6),
      child: Stack(
        fit: StackFit.expand,
        children: [
          if (artwork.startsWith('http'))
            Image(
              image: ResizeImage.resizeIfNeeded(
                decodeWidth,
                null,
                coverProvider(artwork),
              ),
              fit: BoxFit.cover,
              gaplessPlayback: true,
              errorBuilder: (_, _, _) =>
                  const CustomPaint(painter: _VinylPlaceholder()),
            )
          else if (artwork.isNotEmpty)
            Cover(artwork)
          else
            const CustomPaint(painter: _VinylPlaceholder()),
          DecoratedBox(
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(6),
              border: Border.all(
                color: selected ? Colors.white : const Color(0x75ffffff),
                width: selected ? 2 : .65,
              ),
              gradient: const LinearGradient(
                begin: Alignment.topLeft,
                end: Alignment.bottomRight,
                stops: [0, .45, 1],
                colors: [
                  Color(0x33ffffff),
                  Colors.transparent,
                  Color(0x26000000),
                ],
              ),
            ),
          ),
          if (current)
            Positioned(
              left: 6,
              bottom: 6,
              width: 28,
              height: 22,
              child: RepaintBoundary(
                child: CustomPaint(painter: _PlaybackBadge(time, playing)),
              ),
            ),
        ],
      ),
    ),
  );
}

class _PlaybackBadge extends CustomPainter {
  _PlaybackBadge(this.time, this.playing)
    : super(repaint: playing ? time : null);
  final ValueListenable<double> time;
  final bool playing;

  @override
  void paint(Canvas canvas, Size size) {
    canvas.drawRRect(
      RRect.fromRectAndRadius(Offset.zero & size, const Radius.circular(7)),
      Paint()..color = const Color(0x9e000000),
    );
    final bar = Paint()
      ..color = Colors.white
      ..strokeWidth = 2.2
      ..strokeCap = StrokeCap.round;
    const rates = [6, 8, 5, 7, 9];
    const resting = [.18, .45, .72, .38, .18];
    for (var i = 0; i < 5; i++) {
      final phase = time.value * math.pi / 2;
      final pulse = .5 + .5 * math.sin(phase * rates[i] + i * 1.7);
      final height =
          6.5 *
          (playing
              ? .14 + .58 * pulse * (1 - .12 * (i - 2).abs())
              : resting[i]);
      final x = size.width / 2 + (i - 2) * 4;
      canvas.drawLine(
        Offset(x, size.height / 2 - height),
        Offset(x, size.height / 2 + height),
        bar,
      );
    }
  }

  @override
  bool shouldRepaint(covariant _PlaybackBadge oldDelegate) =>
      oldDelegate.time != time || oldDelegate.playing != playing;
}
