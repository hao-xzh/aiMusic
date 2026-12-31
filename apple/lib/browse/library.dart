part of '../browse.dart';

class _PlaylistGroup {
  _PlaylistGroup(this.playlists);
  final List<Playlist> playlists;

  late final String key = playlists.map((p) => p.key).join('|');
  Playlist get lead => playlists.first;
  late final String cover =
      playlists.where((p) => p.cover.isNotEmpty).firstOrNull?.cover ?? '';
  Iterable<String> get providers => playlists.map((p) => p.provider);
  bool get bound => playlists.length > 1;
  Iterable<Playlist> get writable =>
      playlists.where((p) => p.owned && !p.favorite);
}

String _libraryOwner(Pipo app) => ['netease', 'qq']
    .map((provider) {
      final account = app.accounts[provider];
      return '$provider:${account is Map ? account['id'] ?? '' : ''}';
    })
    .join('|');

String _bindingKey(Pipo app) => 'libraryBindings:${_libraryOwner(app)}';

List<_PlaylistGroup> _playlistGroups(Pipo app) {
  final available = {
    for (final playlist in app.playlists) playlist.key: playlist,
  };
  final byFirst = <String, _PlaylistGroup>{};
  final hidden = <String>{};
  for (final value in app.pref<List<dynamic>>(_bindingKey(app), [])) {
    if (value is! List || value.length != 2) continue;
    final first = available[value[0]];
    final second = available[value[1]];
    if (first == null ||
        second == null ||
        hidden.contains(first.key) ||
        hidden.contains(second.key) ||
        byFirst.containsKey(first.key) ||
        byFirst.containsKey(second.key)) {
      continue;
    }
    byFirst[first.key] = _PlaylistGroup([first, second]);
    hidden.add(second.key);
  }
  return [
    for (final playlist in available.values)
      if (!hidden.contains(playlist.key))
        byFirst[playlist.key] ?? _PlaylistGroup([playlist]),
  ];
}

enum _LibrarySource {
  all('全部', Icons.format_list_bulleted_rounded),
  netease('网易云', null, 'netease'),
  qq('QQ 音乐', null, 'qq'),
  cloud('云盘', Icons.cloud_rounded);

  const _LibrarySource(this.label, this.icon, [this.provider]);
  final String label;
  final IconData? icon;
  final String? provider;
}

class _LibraryPage extends StatefulWidget {
  const _LibraryPage(this.app, {super.key, this.footer});
  final LibraryFooter? footer;
  final Pipo app;

  @override
  State<_LibraryPage> createState() => _LibraryPageState();
}

class _LibraryPageState extends State<_LibraryPage>
    with TickerProviderStateMixin {
  Pipo get app => widget.app;
  bool get _cases => usesDesktopLayout || phoneLayout(context);
  final _root = GlobalKey();
  final _positions = <String, GlobalKey>{};
  bool _sortByTitle = false;
  final _selections = <_LibrarySource, String>{};
  final _playedTracks = <String>{};
  late final AnimationController _arrive = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 620),
  );
  late final AnimationController _detailMotion = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 500),
    reverseDuration: const Duration(milliseconds: 440),
  );
  late final AnimationController _edge = AnimationController(vsync: this);
  double _edgeDistance = 0;
  double? _phoneEdgeStart;
  bool _landscape = false;
  static final _sourceSelection = Expando<_LibrarySource>();
  late _LibrarySource _filter = _sourceSelection[app] ?? _LibrarySource.all;
  late String _account = _libraryOwner(app);
  String? _playingGroup, _failure;
  _PlaylistGroup? _detail;
  Rect? _sourceRect;
  bool _cloud = false,
      _closing = false,
      _readCloud = false,
      _arrivalStarted = false;
  int? _cloudCount;
  int _playRevision = 0, _refreshRevision = 0;
  Color _detailTint = bg;

  // The app publishes new lists on sync, cover changes, binding and account
  // changes. A playback event must not invalidate the entire virtual shelf.
  Object? _catalogKey, _visibleKey;
  List<_PlaylistGroup> _groups = const [], _visible = const [];
  List<_PlaylistGroup> _catalog() {
    final key = (app.playlists, _account, app.settings[_bindingKey(app)]);
    if (key != _catalogKey) {
      _catalogKey = key;
      _groups = _playlistGroups(app);
    }
    return _groups;
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final landscape = phoneLandscape(context);
    if (_landscape != landscape && _phoneEdgeStart != null) {
      // A drag measured against the old pane width cannot dismiss the new one.
      _releaseEdge(0, double.infinity);
    }
    _landscape = landscape;
    if (!_arrivalStarted && app.playlists.isNotEmpty) _startArrival();
  }

  @override
  void didUpdateWidget(covariant _LibraryPage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (_account != _libraryOwner(app)) {
      _account = _libraryOwner(app);
      _playingGroup = null;
      _playedTracks.clear();
      _detail = null;
      _cloud = false;
      _phoneEdgeStart = null;
      _detailMotion.value = 0;
      _selections.clear();
      _cloudCount = null;
      _readCloud = false;
      _failure = null;
      _playRevision++;
    }
    if (!_arrivalStarted && app.playlists.isNotEmpty) _startArrival();
  }

  void _startArrival() {
    _arrivalStarted = true;
    if (MediaQuery.disableAnimationsOf(context)) {
      _arrive.value = 1;
    } else {
      _arrive.forward();
    }
  }

  @override
  void dispose() {
    _arrive.dispose();
    _detailMotion.dispose();
    _edge.dispose();
    super.dispose();
  }

  Future<void> _refresh() async {
    final revision = ++_refreshRevision;
    final account = _account;
    final source = _filter;
    bool current() =>
        mounted &&
        revision == _refreshRevision &&
        _account == account &&
        _filter == source;
    setState(() => _failure = null);
    try {
      if (_filter == _LibrarySource.cloud) {
        final tracks = await app.cloud();
        if (current()) {
          setState(() => _cloudCount = tracks.length);
        }
      } else {
        await app.refresh();
      }
    } catch (_) {
      if (current()) {
        setState(
          () =>
              _failure = _filter == _LibrarySource.cloud ? '云盘加载失败' : '资料库同步失败',
        );
      }
    }
  }

  void _selectFilter(_LibrarySource source) {
    if (_cases &&
        source == _LibrarySource.cloud &&
        app.accounts['netease'] != null) {
      // The cloud is one collection. Preserve the current shelf for Back and
      // let the detail page own the only request for the list of tracks.
      _open();
      return;
    }
    if (source == _filter) return;
    setState(() {
      if (_cases) {
        _selections.remove(source);
      }
      _refreshRevision++;
      _filter = source;
      _sourceSelection[app] = source;
      _failure = null;
      _playRevision++;
    });
    if (source == _LibrarySource.cloud &&
        !_readCloud &&
        app.accounts['netease'] != null) {
      _readCloud = true;
      unawaited(_refresh());
    }
  }

  Future<void> _inlinePlay(_PlaylistGroup group) async {
    final revision = ++_playRevision;
    if (_playingGroup == group.key &&
        _playedTracks.contains(app.current?.key)) {
      await app.toggle();
      return;
    }
    final selection = app.playbackSelectionRevision;
    final external = app.externalPlayback;
    bool current(int expectedSelection) =>
        mounted &&
        revision == _playRevision &&
        app.playbackSelectionRevision == expectedSelection &&
        app.externalPlayback == external;
    try {
      final catalog = _GroupCatalog(app, group);
      final tracks = await catalog.load();
      if (!current(selection) || !catalog._current) return;
      if (tracks.isEmpty) {
        app.report(catalog.errors.firstOrNull ?? '暂无歌曲');
        return;
      }
      final playback = _play(app, tracks, inline: true);
      final started = app.playbackSelectionRevision;
      await playback;
      if (current(started) &&
          catalog._current &&
          app.current?.key == tracks.first.key) {
        setState(() {
          if (phoneLayout(context) && !external) {
            playlistQueueTitles[app.queue] = group.lead.name;
          }
          _playingGroup = group.key;
          _playedTracks
            ..clear()
            ..addAll(tracks.map((track) => track.key));
        });
      }
    } catch (_) {
      if (current(selection)) app.report('歌曲加载失败，请稍后重试');
    }
  }

  void _open({
    _PlaylistGroup? group,
    BuildContext? origin,
    Color surface = bg,
  }) {
    final sleeve = origin?.findRenderObject();
    final page = _root.currentContext?.findRenderObject();
    setState(() {
      _playRevision++;
      _detail = group;
      _cloud = group == null;
      _detailTint = surface;
      _edge.value = 0;
      _sourceRect = sleeve is RenderBox && page is RenderBox
          ? sleeve.localToGlobal(Offset.zero, ancestor: page) & sleeve.size
          : null;
    });
    if (MediaQuery.disableAnimationsOf(context)) {
      _detailMotion.value = 1;
    } else {
      _detailMotion.duration = Duration(
        milliseconds: _cases && group != null ? 650 : 500,
      );
      _detailMotion.forward(from: 0);
    }
  }

  Future<void> _close({bool edge = false}) async {
    if (_closing || (_detail == null && !_cloud)) return;
    _closing = true;
    _phoneEdgeStart = null;
    FocusScope.of(context).unfocus();
    try {
      if (MediaQuery.disableAnimationsOf(context)) {
        _detailMotion.value = 0;
      } else if (edge) {
        const duration = Duration(milliseconds: 240);
        final finish = phoneLayout(context)
            ? _detailMotion.animateBack(0, duration: duration, curve: _pageEase)
            : _edge.animateTo(1, duration: duration, curve: _pageEase);
        await finish.orCancel;
      } else {
        await _detailMotion.reverse().orCancel;
      }
      if (!mounted) return;
      setState(() {
        _sourceRect = null;
        _detail = null;
        _cloud = false;
      });
    } on TickerCanceled {
      return;
    } finally {
      _closing = false;
    }
  }

  void _releaseEdge(double speed, double width) {
    final phone = phoneLayout(context);
    if (phone && _phoneEdgeStart == null) return;
    _phoneEdgeStart = null;
    final distance = _edgeDistance;
    final dismiss =
        speed >= -850 &&
        (distance >= width * .33 || (distance >= 24 && speed > 850));
    if (dismiss) {
      unawaited(_close(edge: true));
    } else if (phone) {
      if (MediaQuery.disableAnimationsOf(context)) {
        _detailMotion.value = 1;
      } else {
        unawaited(
          _detailMotion.animateTo(
            1,
            duration: const Duration(milliseconds: 220),
            curve: _pageEase,
          ),
        );
      }
    } else {
      unawaited(
        _edge.animateBack(
          0,
          duration: const Duration(milliseconds: 220),
          curve: _pageEase,
        ),
      );
    }
  }

  @override
  Widget build(BuildContext context) {
    final groups = _catalog();
    final showing = _detail != null || _cloud;
    final detailKey = _detail?.key;
    final detail = detailKey == null
        ? null
        : groups.where((group) => group.key == detailKey).firstOrNull ??
              _detail;
    return PopScope(
      canPop: !showing || (!usesDesktopLayout && app.page != PageId.library),
      onPopInvokedWithResult: (popped, _) {
        if (!popped && showing && app.page == PageId.library) {
          unawaited(_close());
        }
      },
      child: LayoutBuilder(
        key: _root,
        builder: (_, constraints) => Stack(
          fit: StackFit.expand,
          children: [
            IgnorePointer(
              ignoring: showing,
              child: _cases
                  ? AnimatedBuilder(
                      animation: Listenable.merge([_detailMotion, _edge]),
                      builder: (_, shelf) => Visibility(
                        maintainState: true,
                        visible:
                            !showing ||
                            _detailMotion.value < .43 ||
                            _edge.value != 0,
                        child: shelf!,
                      ),
                      child: ExcludeFocus(
                        excluding: showing,
                        child: ExcludeSemantics(
                          excluding: showing,
                          child: HeroMode(
                            enabled: false,
                            child: _library(groups, constraints.maxWidth),
                          ),
                        ),
                      ),
                    )
                  : _library(groups, constraints.maxWidth),
            ),
            if (showing)
              AnimatedBuilder(
                animation: Listenable.merge([_detailMotion, _edge]),
                child: _detailFocus(
                  _PlaylistDetail(
                    app,
                    initial: detail,
                    surface: _detailTint,
                    onClose: _close,
                    onBound: (group) => setState(() {
                      _detail = group;
                      _selections[_filter] = group.key;
                    }),
                    motion: _detailMotion,
                    origin: _sourceRect,
                  ),
                ),
                builder: (_, detail) {
                  final progress = _pageEase.transform(_detailMotion.value);
                  final full = Offset.zero & constraints.biggest;
                  final origin = _sourceRect;
                  // A closed case and its stack move independently across the
                  // whole stage. Only the mobile panel needs a growing clip.
                  if (_cases) {
                    return Positioned.fill(
                      child: Transform.translate(
                        offset: Offset(_edge.value * constraints.maxWidth, 0),
                        child: detail,
                      ),
                    );
                  }
                  final rect = origin == null
                      ? full
                      : Rect.lerp(origin, full, progress)!;
                  return Positioned.fill(
                    child: Transform.translate(
                      offset: Offset(_edge.value * constraints.maxWidth, 0),
                      child: ClipPath(
                        clipper: _PanelClip(
                          rect,
                          origin == null ? 0 : 16 * (1 - progress),
                        ),
                        child: Opacity(
                          opacity: origin == null ? progress : 1,
                          child: detail,
                        ),
                      ),
                    ),
                  );
                },
              ),
            if (widget.footer case final footer?)
              Align(
                alignment: Alignment.bottomCenter,
                child: footer(_detailMotion, _edge),
              ),
            if (showing)
              Positioned(
                left: 0,
                top: 0,
                bottom: 0,
                width: phoneLayout(context) ? 24 : 56,
                child: GestureDetector(
                  behavior: HitTestBehavior.translucent,
                  onHorizontalDragStart: (_) {
                    if (!phoneLayout(context)) {
                      _edgeDistance = _edge.value * constraints.maxWidth;
                      return;
                    }
                    if (_closing) return;
                    _edgeDistance = 0;
                    _phoneEdgeStart = _detailMotion.value;
                    if (!MediaQuery.disableAnimationsOf(context)) {
                      // Keep reverse status while the finger owns the clock.
                      // A zero-duration animateBack reports dismissed instead.
                      _detailMotion.reverse();
                      _detailMotion.stop();
                    }
                  },
                  onHorizontalDragUpdate: (event) {
                    if (_closing ||
                        (!_detailMotion.isCompleted && !phoneLayout(context))) {
                      return;
                    }
                    _edgeDistance = (_edgeDistance + event.delta.dx).clamp(
                      0.0,
                      constraints.maxWidth,
                    );
                    if (!MediaQuery.disableAnimationsOf(context)) {
                      if (phoneLayout(context)) {
                        final start = _phoneEdgeStart;
                        if (start == null) return;
                        _detailMotion.value =
                            (start - _edgeDistance / constraints.maxWidth)
                                .clamp(.001, .999);
                      } else {
                        _edge.value = _edgeDistance / constraints.maxWidth;
                      }
                    }
                  },
                  onHorizontalDragEnd: (event) => _releaseEdge(
                    event.primaryVelocity ?? 0,
                    constraints.maxWidth,
                  ),
                  onHorizontalDragCancel: () =>
                      _releaseEdge(0, double.infinity),
                ),
              ),
          ],
        ),
      ),
    );
  }

  Widget _detailFocus(Widget detail) =>
      usesDesktopLayout ? FocusScope(autofocus: true, child: detail) : detail;

  Widget _library(List<_PlaylistGroup> groups, double width) {
    final filter = _filter;
    final provider = filter.provider;
    final key = (groups, filter, _sortByTitle);
    if (key != _visibleKey) {
      _visibleKey = key;
      _visible = provider == null
          ? groups
          : groups
                .where((group) => group.providers.contains(provider))
                .toList();
      if (_sortByTitle) {
        _visible = _visible.toList()
          ..sort((a, b) {
            final byName = a.lead.name.toLowerCase().compareTo(
              b.lead.name.toLowerCase(),
            );
            return byName == 0 ? a.key.compareTo(b.key) : byName;
          });
      }
    }
    final visible = _visible;
    final connected = switch (_filter) {
      _LibrarySource.all => app.accounts.isNotEmpty || groups.isNotEmpty,
      _LibrarySource.cloud => app.accounts['netease'] != null,
      _ => app.accounts[provider] != null || visible.isNotEmpty,
    };
    if (phoneLayout(context)) {
      return Material(
        color: desktopLibraryBackground,
        child: SafeArea(
          bottom: false,
          child: Padding(
            padding: EdgeInsets.only(
              bottom: widget.footer == null
                  ? 0
                  : phoneFooterHeight(context, app),
            ),
            child: _desktopLibrary(
              visible,
              _landscape
                  ? width - MediaQuery.paddingOf(context).horizontal
                  : width,
              connected: connected,
            ),
          ),
        ),
      );
    }
    if (usesDesktopLayout) {
      return _desktopLibrary(visible, width, connected: connected);
    }
    final selected = _selections[filter] ?? visible.firstOrNull?.key;
    final validSelection = visible.any((item) => item.key == selected);
    final large = width >= 820;
    final shelfWidth = math
        .min(width - 22, large ? 860.0 : 680.0)
        .clamp(1.0, 860.0);
    return ColoredBox(
      color: bg,
      child: SafeArea(
        bottom: false,
        child: Column(
          children: [
            Center(
              child: ConstrainedBox(
                constraints: BoxConstraints(maxWidth: shelfWidth + 22),
                child: Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 13),
                  child: SizedBox(
                    height: 56,
                    child: Row(
                      children: [
                        for (final source in _LibrarySource.values)
                          _sourceTab(source, width),
                        const Spacer(),
                        _toolbarButton(
                          Icons.search_rounded,
                          '搜索',
                          () => app.go(PageId.search),
                        ),
                        _toolbarButton(
                          Icons.settings_rounded,
                          '设置',
                          () => app.go(PageId.settings),
                        ),
                      ],
                    ),
                  ),
                ),
              ),
            ),
            Expanded(
              child: AnimatedSwitcher(
                duration: const Duration(milliseconds: 180),
                reverseDuration: const Duration(milliseconds: 125),
                child: RefreshIndicator(
                  key: ValueKey(_filter),
                  onRefresh: _refresh,
                  child: ListView.builder(
                    key: PageStorageKey((
                      'playlist-sleeves',
                      _filter,
                      _account,
                    )),
                    physics: const AlwaysScrollableScrollPhysics(),
                    padding: EdgeInsets.fromLTRB(
                      (width - shelfWidth) / 2,
                      0,
                      (width - shelfWidth) / 2,
                      8,
                    ),
                    itemCount: filter == _LibrarySource.cloud
                        ? 1
                        : visible.length + 1,
                    itemBuilder: (context, index) {
                      if (filter == _LibrarySource.cloud) {
                        return _cloudRow(connected);
                      }
                      if (index == 0) {
                        return Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            if (_failure case final failed?)
                              _Notice(failed, action: '重试', onAction: _refresh),
                            if (visible.isEmpty && _failure == null) ...[
                              if (connected)
                                const _Notice('暂无歌单')
                              else
                                _Notice(
                                  '登录音乐账号后查看歌单',
                                  action: '登录',
                                  onAction: () => app.go(PageId.login),
                                ),
                              const _EmptyArtwork('library'),
                            ],
                          ],
                        );
                      }
                      final group = visible[index - 1];
                      final key = _positions.putIfAbsent(
                        '$filter:${group.key}',
                        GlobalKey.new,
                      );
                      final expanded = validSelection
                          ? selected == group.key
                          : selected != '' && group == visible.first;
                      final playing =
                          _playingGroup == group.key &&
                          _playedTracks.contains(app.current?.key) &&
                          app.playing;
                      return _SleeveArrival(
                        index: index - 1,
                        animation: _arrive,
                        child: Padding(
                          padding: const EdgeInsets.only(bottom: 4),
                          child: _LibrarySleeve(
                            group: group,
                            width: shelfWidth,
                            expanded: expanded,
                            playing: playing,
                            origin: key,
                            onExpand: () {
                              setState(() {
                                _playRevision++;
                                _selections[_filter] = group.key;
                              });
                              unawaited(
                                Future<void>.delayed(
                                  const Duration(milliseconds: 180),
                                  () {
                                    final position = key.currentContext;
                                    if (position != null &&
                                        position.mounted &&
                                        _selections[_filter] == group.key) {
                                      unawaited(
                                        Scrollable.ensureVisible(
                                          position,
                                          alignmentPolicy:
                                              ScrollPositionAlignmentPolicy
                                                  .keepVisibleAtEnd,
                                          duration: const Duration(
                                            milliseconds: 180,
                                          ),
                                          curve: _pageEase,
                                        ),
                                      );
                                    }
                                  },
                                ),
                              );
                            },
                            onCollapse: () => setState(() {
                              _playRevision++;
                              _selections[_filter] = '';
                            }),
                            onOpen: (surface) => _open(
                              group: group,
                              origin: key.currentContext,
                              surface: surface,
                            ),
                            onPlay: () => _inlinePlay(group),
                          ),
                        ),
                      );
                    },
                  ),
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _desktopLibrary(
    List<_PlaylistGroup> groups,
    double width, {
    required bool connected,
  }) {
    final filter = _filter;
    final cloud = filter == _LibrarySource.cloud;
    final saved = _selections[filter];
    final selected =
        saved != null && (saved.isEmpty || groups.any((g) => g.key == saved))
        ? saved
        : groups.firstOrNull?.key;
    final phone = phoneLayout(context);
    final small = MediaQuery.sizeOf(context).height < 620;
    final syncLabel = cloud ? '刷新云盘' : '同步资料库';
    final sources = [
      for (final source in _LibrarySource.values) _sourceTab(source, width),
    ];
    Widget header(Widget child) => _landscape && width < 264
        ? SingleChildScrollView(
            scrollDirection: Axis.horizontal,
            child: SizedBox(width: 240, child: child),
          )
        : child;
    return Material(
      color: desktopLibraryBackground,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Padding(
            padding: EdgeInsets.fromLTRB(
              phone ? 10 : 13,
              small ? 2 : 16,
              phone ? 14 : 18,
              small ? 2 : 8,
            ),
            child: header(
              Row(
                children: [
                  if (isPadDevice)
                    Expanded(
                      child: SingleChildScrollView(
                        scrollDirection: Axis.horizontal,
                        child: Row(children: sources),
                      ),
                    )
                  else ...[
                    ...sources,
                    const Spacer(),
                  ],
                  if (!cloud && groups.length > 1)
                    DesktopHint(
                      message: '歌单排序',
                      excludeFromSemantics: true,
                      child: PopupMenuButton<bool>(
                        tooltip: '',
                        icon: const Icon(
                          Icons.sort_rounded,
                          color: ink,
                          semanticLabel: '歌单排序',
                        ),
                        position: PopupMenuPosition.under,
                        color: _recordMenus ? null : const Color(0xff202024),
                        onSelected: (value) {
                          if (value == _sortByTitle) return;
                          setState(() {
                            if (selected != null) {
                              _selections.putIfAbsent(filter, () => selected);
                            }
                            _sortByTitle = value;
                          });
                        },
                        itemBuilder: (_) => [
                          CheckedPopupMenuItem(
                            value: false,
                            checked: !_sortByTitle,
                            child: const Text('默认顺序'),
                          ),
                          CheckedPopupMenuItem(
                            value: true,
                            checked: _sortByTitle,
                            child: const Text('标题 A-Z'),
                          ),
                        ],
                      ),
                    ),
                  if (connected)
                    DesktopHint(
                      message: syncLabel,
                      excludeFromSemantics: true,
                      child: IconButton(
                        onPressed: _refresh,
                        icon: Icon(
                          Icons.sync_rounded,
                          color: ink,
                          semanticLabel: syncLabel,
                        ),
                      ),
                    ),
                ],
              ),
            ),
          ),
          if (!cloud && _failure != null && groups.isNotEmpty)
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 28),
              child: _Notice(
                _failure!,
                action: '重试',
                onAction: _refresh,
                inline: phone && small,
              ),
            ),
          Expanded(
            child: AnimatedSwitcher(
              duration: MediaQuery.disableAnimationsOf(context)
                  ? Duration.zero
                  : const Duration(milliseconds: 180),
              child: cloud || groups.isEmpty
                  ? ListView(
                      key: ValueKey((filter, _account, 'empty')),
                      padding: const EdgeInsets.symmetric(horizontal: 28),
                      children: [
                        if (cloud) ...[
                          _cloudRow(connected),
                          if (!connected) const _EmptyArtwork('library'),
                        ] else if (_failure case final failed?)
                          _Notice(failed, action: '重试', onAction: _refresh)
                        else ...[
                          _EmptyArtwork('library', size: _landscape ? 96 : 148),
                          Center(
                            child: connected
                                ? const _Notice('暂无歌单')
                                : _Notice(
                                    '登录音乐账号后查看歌单',
                                    action: '登录',
                                    onAction: () => app.go(PageId.login),
                                  ),
                          ),
                        ],
                      ],
                    )
                  : _RecordShelf(
                      key: ValueKey((filter, _account)),
                      groups: groups,
                      selected: selected!,
                      active: _detail == null && !_cloud,
                      arrival: _arrive,
                      playingKey:
                          app.playing &&
                              _playedTracks.contains(app.current?.key)
                          ? _playingGroup
                          : null,
                      onSelect: (key) {
                        _playRevision++;
                        _selections[filter] = key;
                      },
                      onReturnSlot: _detail == null
                          ? null
                          : (groupKey, context) {
                              // The shelf can resize or gain a dock under the
                              // detail. Only follow the case we actually opened.
                              if (!mounted || _detail?.key != groupKey) return;
                              final slot = context.findRenderObject();
                              final root = _root.currentContext
                                  ?.findRenderObject();
                              if (slot is! RenderBox ||
                                  root is! RenderBox ||
                                  !slot.attached ||
                                  !root.attached ||
                                  !slot.hasSize ||
                                  slot.size.isEmpty) {
                                return;
                              }
                              final rect =
                                  slot.localToGlobal(
                                    Offset.zero,
                                    ancestor: root,
                                  ) &
                                  slot.size;
                              if (rect.isFinite && _sourceRect != rect) {
                                setState(() => _sourceRect = rect);
                              }
                            },
                      onPlay: _inlinePlay,
                      onOpen: (group, origin, color) =>
                          _open(group: group, origin: origin, surface: color),
                    ),
            ),
          ),
        ],
      ),
    );
  }

  Widget _sourceTab(_LibrarySource source, double width) {
    final selected = _filter == source;
    return TweenAnimationBuilder<double>(
      tween: Tween(end: selected ? 1 : 0),
      duration: phoneLayout(context) && MediaQuery.disableAnimationsOf(context)
          ? Duration.zero
          : const Duration(milliseconds: 240),
      curve: _pageEase,
      builder: (context, p, _) {
        final color = Color.lerp(muted, ink, p)!;
        return Semantics(
          button: true,
          selected: selected,
          label: source.label,
          child: SizedBox(
            width: (width - 122).clamp(144.0, 216.0) / 4,
            height: 48,
            child: DesktopHint(
              message: source.label,
              child: InkWell(
                onTap: () => _selectFilter(source),
                borderRadius: BorderRadius.circular(10),
                child: Stack(
                  alignment: Alignment.center,
                  children: [
                    if (source.icon case final icon?)
                      Icon(icon, color: color, size: 25)
                    else
                      ExcludeSemantics(
                        child: _SourceIcon(
                          source.provider!,
                          color: color,
                          size: 24,
                        ),
                      ),
                    Positioned(
                      bottom: 0,
                      child: Container(
                        width: 21 * p,
                        height: 2.5,
                        decoration: BoxDecoration(
                          color: color,
                          borderRadius: BorderRadius.circular(2),
                        ),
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

  Widget _cloudRow(bool connected) {
    if (!connected) {
      return _Notice(
        '登录网易云音乐后查看云盘',
        action: '登录',
        onAction: () => app.go(PageId.login),
      );
    }
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        if (_failure case final failed?)
          _Notice(failed, action: '重试', onAction: _refresh),
        ListTile(
          contentPadding: const EdgeInsets.symmetric(
            horizontal: 8,
            vertical: 8,
          ),
          leading: const Icon(Icons.cloud_rounded, color: muted, size: 46),
          title: const Text('我的云盘', style: TextStyle(color: ink)),
          subtitle: Text(
            _cloudCount == null || _cloudCount == 0
                ? '网易云音乐云盘'
                : '$_cloudCount 首',
            style: const TextStyle(color: muted, fontSize: 13),
          ),
          trailing: const Icon(Icons.chevron_right_rounded, color: muted),
          onTap: () => _open(),
        ),
      ],
    );
  }
}

class _SleeveArrival extends StatelessWidget {
  const _SleeveArrival({
    required this.index,
    required this.animation,
    required this.child,
    this.travel,
  });
  final int index;
  final Animation<double> animation;
  final Widget child;
  final double? travel;

  @override
  Widget build(BuildContext context) => AnimatedBuilder(
    animation: animation,
    child: child,
    builder: (context, child) {
      if (travel == null && (animation.isCompleted || index >= 15)) {
        return child!;
      }
      final elapsed = animation.value * 620;
      final delay = math.min(index, 8) * 33;
      // Mount desktop jackets just ahead of their existing stagger. Keep
      // the transform in place at 1 so the image isn't remounted on landing.
      if (travel != null && index < 15 && elapsed + 48 < delay) {
        return const SizedBox.shrink();
      }
      final time = index >= 15
          ? 1.0
          : ((elapsed - delay) / 350).clamp(0.0, 1.0);
      final p = const Cubic(.25, .67, .23, 1).transform(time);
      return Transform.translate(
        offset: Offset(
          0,
          (1 - p) * (travel ?? MediaQuery.sizeOf(context).height * .58),
        ),
        child: Opacity(opacity: (p * 5).clamp(0, 1), child: child),
      );
    },
  );
}

Widget _playlistMeta(_PlaylistGroup group) => Row(
  mainAxisSize: MainAxisSize.min,
  spacing: 9,
  children: [
    _sourceIcons(group.providers, const Color(0xe0ffffff), 16),
    if (!group.bound) ...[
      Container(width: 1, height: 11, color: const Color(0x5affffff)),
      Flexible(
        child: Text(
          '${group.lead.count} 首歌曲',
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
          style: const TextStyle(color: Color(0xe0ffffff), fontSize: 13),
        ),
      ),
    ],
  ],
);

class _LibrarySleeve extends StatelessWidget {
  const _LibrarySleeve({
    required this.group,
    required this.width,
    required this.expanded,
    required this.playing,
    required this.origin,
    required this.onExpand,
    required this.onCollapse,
    required this.onOpen,
    required this.onPlay,
  });
  final _PlaylistGroup group;
  final double width;
  final bool expanded, playing;
  final GlobalKey origin;
  final VoidCallback onExpand, onCollapse, onPlay;
  final ValueChanged<Color> onOpen;

  @override
  Widget build(BuildContext context) => _ArtworkTint(
    group.cover,
    const Color(0xff293a4d),
    builder: (art) => TweenAnimationBuilder<double>(
      tween: Tween(end: expanded ? 1 : 0),
      duration: MediaQuery.disableAnimationsOf(context)
          ? Duration.zero
          : const Duration(milliseconds: 340),
      curve: const Cubic(.26, .73, .16, 1),
      builder: (_, p, _) {
        final openHeight = math.min((width + 22) * .56, 245) + 87;
        final cardWidth = width * (.95 + .05 * p);
        final coverWidth = cardWidth * (.33 + .67 * (p / .88).clamp(0, 1));
        final surface = Color.lerp(bg, art, .38)!;
        final paper = Color.lerp(
          art,
          art.computeLuminance() < .12 ? const Color(0xff657591) : Colors.white,
          .19,
        )!;
        final textColor = Color.lerp(
          paper.computeLuminance() > .45 ? bg : ink,
          ink,
          p,
        )!;
        final compact = (1 - (p - .06) / .50).clamp(0.0, 1.0);
        final meta = ((p - .18) / .54).clamp(0.0, 1.0);
        final controls = ((p - .22) / .52).clamp(0.0, 1.0);
        final border = BorderRadius.circular(8 + 8 * p);
        return Align(
          alignment: Alignment.centerLeft,
          child: SizedBox(
            key: origin,
            width: cardWidth,
            height: 48 + (openHeight - 48) * p,
            child: Material(
              clipBehavior: Clip.antiAlias,
              borderRadius: border,
              color: Color.lerp(paper, surface, p),
              child: InkWell(
                onTap: expanded ? () => onOpen(surface) : onExpand,
                child: Stack(
                  fit: StackFit.expand,
                  children: [
                    if (group.cover.isNotEmpty)
                      Positioned(
                        top: 0,
                        bottom: 0,
                        right: 0,
                        width: coverWidth,
                        child: ShaderMask(
                          blendMode: BlendMode.dstIn,
                          shaderCallback: (bounds) => LinearGradient(
                            colors: [
                              Colors.white.withValues(
                                alpha: (p / .88 - .85).clamp(0, 1),
                              ),
                              Colors.white,
                            ],
                            stops: [0, (.6 * (1 - p)).clamp(.01, .6)],
                          ).createShader(bounds),
                          child: _FadedCover(
                            group.cover,
                            surface: surface,
                            blend: p > .12,
                            alignment: Alignment.center,
                          ),
                        ),
                      )
                    else
                      Positioned(
                        top: 0,
                        bottom: 0,
                        right: 6,
                        width: coverWidth,
                        child: Icon(
                          Icons.music_note_rounded,
                          size: 24,
                          color: textColor.withValues(alpha: .54),
                        ),
                      ),
                    Positioned(
                      left: 17,
                      right: cardWidth * .29 * (1 - p) + 70 * p,
                      bottom: 26 * p,
                      height: 48 - 2 * p,
                      child: Align(
                        alignment: Alignment.centerLeft,
                        child: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Flexible(
                              child: Text(
                                group.lead.name,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: _heading(
                                  16 + 7 * p,
                                  color: textColor,
                                  spacing: -.22 - .38 * p,
                                ),
                              ),
                            ),
                            if (meta > 0)
                              Icon(
                                Icons.chevron_right_rounded,
                                size: 22,
                                color: textColor.withValues(alpha: .74 * meta),
                              ),
                            if (compact > .12) ...[
                              const SizedBox(width: 5),
                              if (playing)
                                Icon(
                                  Icons.equalizer_rounded,
                                  size: 14,
                                  color: textColor,
                                ),
                              Opacity(
                                opacity: compact,
                                child: _sourceIcons(
                                  group.providers,
                                  textColor.withValues(alpha: .72),
                                  14,
                                ),
                              ),
                              if (!group.bound && cardWidth > 280) ...[
                                const SizedBox(width: 6),
                                Text(
                                  '${group.lead.count} 首',
                                  maxLines: 1,
                                  style: TextStyle(
                                    fontSize: 12,
                                    color: textColor.withValues(
                                      alpha: .8 * compact,
                                    ),
                                  ),
                                ),
                              ],
                            ],
                          ],
                        ),
                      ),
                    ),
                    if (meta > 0)
                      Positioned(
                        left: 17,
                        right: 81,
                        bottom: 14,
                        height: 19,
                        child: Opacity(
                          opacity: meta,
                          child: _playlistMeta(group),
                        ),
                      ),
                    if (controls > 0) ...[
                      Positioned(
                        right: 15,
                        bottom: 16,
                        child: Opacity(
                          opacity: controls,
                          child: _playButton(
                            expanded ? onPlay : null,
                            size: 44,
                            playing: playing,
                            label: '播放${group.lead.name}',
                            onInk: surface,
                          ),
                        ),
                      ),
                      Positioned(
                        right: 10,
                        top: 10,
                        child: Opacity(
                          opacity: controls,
                          child: _toolbarButton(
                            Icons.keyboard_arrow_up_rounded,
                            '收起${group.lead.name}',
                            expanded ? onCollapse : null,
                            glass: true,
                          ),
                        ),
                      ),
                    ],
                  ],
                ),
              ),
            ),
          ),
        );
      },
    ),
  );
}

class _PanelClip extends CustomClipper<Path> {
  const _PanelClip(this.bounds, this.radius);
  final Rect bounds;
  final double radius;
  @override
  Path getClip(Size size) =>
      Path()
        ..addRRect(RRect.fromRectAndRadius(bounds, Radius.circular(radius)));
  @override
  bool shouldReclip(_PanelClip oldClipper) =>
      bounds != oldClipper.bounds || radius != oldClipper.radius;
}
