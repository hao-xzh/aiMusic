part of 'main.dart';

const _destinations = [
  (PageId.home, '首页', Icons.home_rounded),
  (PageId.library, '资料库', Icons.library_music_rounded),
  (PageId.search, '搜索', Icons.search_rounded),
  (PageId.taste, '音乐口味', Icons.graphic_eq_rounded),
  (PageId.settings, '设置', Icons.settings_rounded),
];

class _Rail extends StatelessWidget {
  const _Rail(this.app);
  final AppState app;
  @override
  Widget build(BuildContext context) {
    final labels = MediaQuery.sizeOf(context).width >= 1020;
    return ColoredBox(
      color: const Color(0xff0a0d14),
      child: SafeArea(
        right: false,
        child: SizedBox(
          width: labels ? 202 : 80,
          child: Column(
            children: [
              Padding(
                padding: const EdgeInsets.symmetric(
                  horizontal: 18,
                  vertical: 30,
                ),
                child: Row(
                  mainAxisAlignment: MainAxisAlignment.center,
                  children: [
                    SvgPicture.asset(
                      'assets/pipo_vinyl_icon.svg',
                      width: 42,
                      colorFilter: const ColorFilter.mode(ink, BlendMode.srcIn),
                    ),
                    if (labels)
                      const Padding(
                        padding: EdgeInsets.only(left: 10),
                        child: Text(
                          'PIPO',
                          style: TextStyle(
                            fontSize: 18,
                            letterSpacing: 4,
                            fontWeight: FontWeight.w600,
                          ),
                        ),
                      ),
                  ],
                ),
              ),
              Expanded(
                child: ListView(
                  padding: const EdgeInsets.symmetric(horizontal: 10),
                  children: [
                    for (final (id, name, icon) in _destinations)
                      Padding(
                        padding: const EdgeInsets.symmetric(vertical: 3),
                        child: Tooltip(
                          message: labels ? '' : name,
                          child: _Press(
                            action: () => app.go(id),
                            child: AnimatedContainer(
                              duration: const Duration(milliseconds: 220),
                              padding: EdgeInsets.symmetric(
                                horizontal: labels ? 18 : 0,
                                vertical: 14,
                              ),
                              decoration: BoxDecoration(
                                color: id == app.page
                                    ? mint.withValues(alpha: .115)
                                    : Colors.transparent,
                                borderRadius: BorderRadius.circular(14),
                              ),
                              child: Row(
                                mainAxisAlignment: labels
                                    ? MainAxisAlignment.start
                                    : MainAxisAlignment.center,
                                children: [
                                  Icon(
                                    icon,
                                    size: 23,
                                    color: id == app.page ? mint : muted,
                                  ),
                                  if (labels)
                                    Padding(
                                      padding: const EdgeInsets.only(left: 13),
                                      child: Text(
                                        name,
                                        style: TextStyle(
                                          fontSize: 16,
                                          color: app.page == id ? ink : muted,
                                          fontWeight: FontWeight.w500,
                                        ),
                                      ),
                                    ),
                                ],
                              ),
                            ),
                          ),
                        ),
                      ),
                  ],
                ),
              ),
              Padding(
                padding: const EdgeInsets.only(bottom: 20),
                child: IconButton(
                  tooltip: '音乐助手',
                  icon: const Icon(Icons.auto_awesome_rounded),
                  onPressed: () => app.go(PageId.chat),
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _Press extends StatefulWidget {
  const _Press({required this.action, required this.child});
  final VoidCallback action;
  final Widget child;
  @override
  State<_Press> createState() => _PressState();
}

class _PressState extends State<_Press> {
  bool held = false;
  void press(bool value) {
    if (held != value) setState(() => held = value);
  }

  @override
  Widget build(BuildContext context) => MouseRegion(
    cursor: SystemMouseCursors.click,
    child: GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: widget.action,
      onTapDown: (_) => press(true),
      onTapCancel: () => press(false),
      onTapUp: (_) => press(false),
      child: AnimatedScale(
        scale: held ? .95 : 1,
        duration: Duration(milliseconds: held ? 90 : 190),
        curve: _pageCurve,
        child: widget.child,
      ),
    ),
  );
}

class _Tabs extends StatelessWidget {
  const _Tabs(this.app, {required this.wall});
  final AppState app;
  final bool wall;
  @override
  Widget build(BuildContext context) {
    final active = app.page == PageId.search ? PageId.library : app.stack.first;
    return ClipRect(
      child: BackdropFilter(
        filter: ui.ImageFilter.blur(
          sigmaX: wall ? 0 : 24,
          sigmaY: wall ? 0 : 24,
        ),
        child: DecoratedBox(
          decoration: BoxDecoration(
            gradient: LinearGradient(
              begin: Alignment.topCenter,
              end: Alignment.bottomCenter,
              colors: wall
                  ? [Colors.transparent, Colors.black.withValues(alpha: .22)]
                  : [bg.withValues(alpha: .86), bg],
            ),
          ),
          child: SafeArea(
            top: false,
            child: Row(
              children: [
                for (final (id, name, icon) in _destinations.take(2))
                  Expanded(
                    child: Semantics(
                      button: true,
                      selected: active == id,
                      child: _Press(
                        action: () => app.go(id),
                        child: AnimatedOpacity(
                          duration: const Duration(milliseconds: 220),
                          opacity: active == id ? 1 : .64,
                          child: Padding(
                            padding: const EdgeInsets.only(top: 10, bottom: 12),
                            child: Column(
                              mainAxisSize: MainAxisSize.min,
                              children: [
                                Icon(icon, size: 26, color: Colors.white),
                                const SizedBox(height: 4),
                                Text(
                                  name,
                                  style: const TextStyle(
                                    fontSize: 12,
                                    height: 1.35,
                                    color: Colors.white,
                                  ),
                                ),
                              ],
                            ),
                          ),
                        ),
                      ),
                    ),
                  ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class _MiniDock extends StatefulWidget {
  const _MiniDock(this.app, {this.phone = false});
  final bool phone;
  final AppState app;
  @override
  State<_MiniDock> createState() => _MiniDockState();
}

class _MiniDockState extends State<_MiniDock> {
  List<(int, int, String)> _lines = const [];
  (AppState, ValueNotifier<int>, String?, int)? _lyricSource;
  int _lyricRequest = 0;
  bool _loadingLyrics = false, _lyricsFailed = false;
  late final _lyricsObserver = PlaybackLyricsObserver(
    fullPlayer: false,
    read: _readPresentation,
  );
  ValueNotifier<int>? _clock;
  final _subtitle = ValueNotifier<String>('');
  DesktopLyricClock? _timing;
  Timer? _boundary;

  bool _visible = true;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (!widget.phone && !usesDesktopLayout) return;
    final enabled = TickerMode.valuesOf(context).enabled;
    if (enabled == _visible) return;
    _visible = enabled;
    if (enabled) {
      update();
    } else {
      _boundary?.cancel();
      _clock?.removeListener(_advanceLine);
      _clock = null;
    }
  }

  void _advanceLine() {
    _boundary?.cancel();
    if (!_visible) return;
    final timing = _timing;
    if (timing == null) {
      _subtitle.value = _lineAt(_clock?.value ?? 0);
      return;
    }
    if (app.lyricSeekPending) return;
    final audio = timing.audioTime;
    _subtitle.value = timing.lyricAt(audio);
    final wait = timing.nextBoundaryMs(audio);
    if (wait != null) {
      _boundary = Timer(Duration(milliseconds: wait), _advanceLine);
    }
  }

  String _lineAt(int t) {
    var lo = 0, hi = _lines.length;
    while (lo < hi) {
      final mid = (lo + hi) >> 1;
      if (_lines[mid].$1 <= t) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }
    final line = lo == 0 ? null : _lines[lo - 1];
    return line == null || t >= line.$2 ? '' : line.$3;
  }

  @override
  void dispose() {
    _clock?.removeListener(_advanceLine);
    _boundary?.cancel();
    _timing?.removeListener(_advanceLine);
    _subtitle.dispose();
    super.dispose();
  }

  AppState get app => widget.app;
  @override
  void initState() {
    super.initState();
    update();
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
    final track = app.current;
    if (!_visible ||
        track == null ||
        _lyricSource != (app, app.clock, track.key, app.lyricVersion)) {
      return null;
    }
    final artwork = widget.phone && track.cover.trim().isEmpty
        ? app.artworkTrack
        : null;
    final shown = artwork != null && artwork.key == track.key ? artwork : track;
    final lineCount = _loadingLyrics || _lyricsFailed
        ? 0
        : _timing?.lyricLineCount ?? _lines.length;
    return {
      'media_id': track.key,
      'title': track.title,
      'artist': track.artist,
      'album': track.album,
      'has_artwork_uri': shown.cover.trim().isNotEmpty,
      'lyrics_status': _loadingLyrics
          ? 'loading'
          : _lyricsFailed
          ? 'load_failed'
          : lineCount == 0
          ? 'no_lyrics_returned'
          : 'loaded',
      'lyrics_line_count': lineCount,
    };
  }

  @override
  void didUpdateWidget(_MiniDock oldWidget) {
    super.didUpdateWidget(oldWidget);
    update();
  }

  void update() {
    if (!_visible) return;
    final owner = app;
    final track = owner.current;
    final clock = owner.clock;
    if (usesDesktopLayout || widget.phone) {
      final timing = DesktopLyricClock.of(owner);
      if (_timing != timing) {
        _timing?.removeListener(_advanceLine);
        _timing = timing..addListener(_advanceLine);
      }
      timing.sync();
    }
    if (_clock != clock) {
      _clock?.removeListener(_advanceLine);
      _clock = clock..addListener(_advanceLine);
    }
    final source = (owner, clock, track?.key, owner.lyricVersion);
    if (_lyricSource == source) {
      if (_timing != null) _advanceLine();
      return;
    }
    _boundary?.cancel();
    _lyricSource = source;
    final request = ++_lyricRequest;
    _loadingLyrics = track != null;
    _lyricsFailed = false;
    _lines = const [];
    _subtitle.value = '';
    if (track != null) unawaited(_loadLyrics(owner, track, request));
  }

  Future<void> _loadLyrics(AppState owner, Track track, int request) async {
    try {
      final json = await owner.lyrics(track);
      if (!mounted || request != _lyricRequest) return;
      final duration = owner.durationMs > 0
          ? owner.durationMs
          : track.durationMs;
      if (_timing case final timing?) {
        if (_lyricSource !=
            (owner, owner.clock, owner.current?.key, owner.lyricVersion)) {
          return;
        }
        timing.load(json, duration);
      } else {
        _lines = dockLyricRows(json, duration);
        _advanceLine();
      }
      _loadingLyrics = false;
    } on Exception {
      // While lyrics are unavailable the dock displays the artist.
      if (!mounted || request != _lyricRequest) return;
      _loadingLyrics = false;
      _lyricsFailed = true;
    }
  }

  @override
  Widget build(BuildContext context) {
    final track = app.current;
    if (track == null) return const SizedBox.shrink();
    void open(PageId target, {bool showLyrics = false}) {
      app.heroTag = 'mini:${track.key}';
      app.go(target, showLyrics: showLyrics);
    }

    if (usesDesktopLayout || widget.phone) {
      return DesktopDock(
        app,
        track: track,
        subtitle: _subtitle,
        lyricAt: _timing!.lyricAt,
        open: open,
      );
    }

    final view = MediaQuery.sizeOf(context);
    final wide = view.width >= 760;
    final settings = ModalRoute.settingsOf(context);
    final page = settings is _PipoRoutePage ? settings.id : app.page;
    final overHomeWall =
        page == PageId.home && !wide && view.height > view.width;
    return Padding(
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 6),
      child: MiniPlayerSurface(
        cover: track.cover,
        overHomeWall: overHomeWall,
        builder: (context, color) => Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Row(
              children: [
                Expanded(
                  child: Semantics(
                    container: true,
                    button: true,
                    excludeSemantics: true,
                    label: '打开播放器，${track.title}，${track.artist}',
                    onTap: () => open(PageId.player),
                    child: _Press(
                      action: () => open(PageId.player),
                      child: Padding(
                        padding: const EdgeInsets.only(
                          left: 8,
                          top: 7,
                          bottom: 7,
                        ),
                        child: Row(
                          children: [
                            Hero(
                              tag: 'mini:${track.key}',
                              child: ObservedPlaybackArtwork(
                                surface: 'player_cover:mini',
                                trackKey: track.key,
                                source: track.cover,
                                builder: (_, frame, error) => Cover(
                                  track.cover,
                                  size: 40,
                                  radius: 7,
                                  observeFrame: frame,
                                  observeError: error,
                                ),
                              ),
                            ),
                            Expanded(
                              child: Padding(
                                padding: const EdgeInsets.symmetric(
                                  horizontal: 12,
                                ),
                                child: Column(
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  mainAxisSize: MainAxisSize.min,
                                  children: [
                                    Text(
                                      track.title,
                                      maxLines: 1,
                                      overflow: TextOverflow.ellipsis,
                                      style: TextStyle(
                                        fontSize: 14,
                                        color: color,
                                      ),
                                    ),
                                    ValueListenableBuilder(
                                      valueListenable: _subtitle,
                                      builder: (context, text, _) => Text(
                                        text.isEmpty ? track.artist : text,
                                        style: TextStyle(
                                          fontSize: 12,
                                          color: color,
                                        ),
                                        maxLines: 1,
                                        overflow: TextOverflow.ellipsis,
                                      ),
                                    ),
                                  ],
                                ),
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
                ),
                if (wide)
                  IconButton(
                    tooltip: '上一首',
                    onPressed: app.previous,
                    icon: Icon(Icons.skip_previous_rounded, color: color),
                  ),
                IconButton(
                  tooltip: app.playing ? '暂停' : '播放',
                  onPressed: app.toggle,
                  icon: Icon(
                    app.playing
                        ? Icons.pause_rounded
                        : Icons.play_arrow_rounded,
                    color: color,
                    size: 29,
                  ),
                ),
                if (wide)
                  IconButton(
                    tooltip: '下一首',
                    onPressed: app.next,
                    icon: Icon(Icons.skip_next_rounded, color: color),
                  ),
                IconButton(
                  tooltip: '播放队列',
                  onPressed: () => open(PageId.queue),
                  icon: Icon(Icons.queue_music_rounded, color: color, size: 26),
                ),
              ],
            ),
            Padding(
              padding: const EdgeInsets.only(left: 12, right: 12, bottom: 7),
              child: ValueListenableBuilder(
                valueListenable: app.clock,
                builder: (context, ms, _) => LinearProgressIndicator(
                  minHeight: 2,
                  borderRadius: BorderRadius.circular(1),
                  value: app.durationMs > 0
                      ? (ms / app.durationMs).clamp(0.0, 1.0)
                      : 0,
                  color: color,
                  backgroundColor: color.withValues(alpha: .16),
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }
}
