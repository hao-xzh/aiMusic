part of '../browse.dart';

class _PlaylistDetail extends StatefulWidget {
  const _PlaylistDetail(
    this.app, {
    required this.initial,
    required this.surface,
    required this.onClose,
    required this.onBound,
    required this.motion,
    required this.origin,
  });
  final Pipo app;
  final _PlaylistGroup? initial;
  final Color surface;
  final VoidCallback onClose;
  final ValueChanged<_PlaylistGroup> onBound;
  final Animation<double> motion;
  final Rect? origin;

  @override
  State<_PlaylistDetail> createState() => _PlaylistDetailState();
}

class _PlaylistDetailState extends State<_PlaylistDetail> {
  static const _coverPicker = MethodChannel('app.pipo.flutter/cover');

  Pipo get app => widget.app;
  late _GroupCatalog? _catalog = widget.initial == null
      ? null
      : _GroupCatalog(app, widget.initial!);
  final _query = TextEditingController();
  List<Track> _tracks = [];
  int _loadRevision = 0;
  bool _loading = true;
  bool _coverBusy = false;
  String? _error;

  @override
  void initState() {
    super.initState();
    unawaited(_load(sync: _catalog?.needsSync ?? false));
  }

  @override
  void didUpdateWidget(covariant _PlaylistDetail oldWidget) {
    super.didUpdateWidget(oldWidget);
    final latest = widget.initial;
    final catalog = _catalog;
    if (latest != null && catalog != null && latest.key == catalog.group.key) {
      catalog.group = latest;
    }
  }

  @override
  void dispose() {
    _query.dispose();
    super.dispose();
  }

  Future<void> _load({bool refresh = false, bool sync = false}) async {
    final revision = ++_loadRevision;
    final catalog = _catalog;
    final owner = _libraryOwner(app);
    bool current() =>
        mounted &&
        revision == _loadRevision &&
        identical(catalog, _catalog) &&
        _libraryOwner(app) == owner;
    setState(() {
      _loading = true;
      _error = null;
    });
    try {
      final tracks =
          await (catalog?.load(
                refresh: refresh,
                sync: sync,
                isCurrent: current,
                onLoaded: (rows) {
                  if (current()) setState(() => _tracks = rows);
                },
              ) ??
              app.cloud());
      if (!current()) return;
      setState(() => _tracks = tracks);
    } catch (_) {
      if (current()) {
        const message = '歌曲加载失败，请稍后重试';
        catalog?.errors
          ?..clear()
          ..add(message);
        setState(() => _error = message);
      }
    } finally {
      if (current()) setState(() => _loading = false);
    }
  }

  Future<void> _bind() async {
    final owner = _libraryOwner(app);
    final group = await _browseModal<_PlaylistGroup>(
      context,
      (_) => _BindSheet(app, owner),
    );
    if (group == null || !mounted || owner != _libraryOwner(app)) return;
    if (widget.initial?.playlists.any(
          (p) => group.playlists.any((q) => p.key == q.key),
        ) ??
        false) {
      setState(() {
        _catalog = _GroupCatalog(app, group);
      });
      widget.onBound(group);
      await _load(refresh: true, sync: true);
    } else {
      try {
        final catalog = _GroupCatalog(app, group);
        await catalog.load(refresh: true, sync: true);
        if (catalog.errors.isNotEmpty) app.report(catalog.errors.join('\n'));
      } catch (_) {
        app.report('歌单已绑定，请在同步详情中重试');
      }
    }
  }

  Future<void> _changeCover({required bool restore}) async {
    final key = widget.initial?.lead.key;
    if (key == null || _coverBusy) return;
    final owner = _libraryOwner(app);
    bool isCurrent() =>
        mounted &&
        app.page == PageId.library &&
        _libraryOwner(app) == owner &&
        widget.initial?.lead.key == key;

    setState(() => _coverBusy = true);
    var picking = !restore;
    try {
      final path = restore
          ? null
          : defaultTargetPlatform == TargetPlatform.windows
          ? await pickWindowsCover()
          : await _coverPicker.invokeMethod<String>('pick');
      if (!isCurrent() || (!restore && path == null)) return;
      picking = false;
      final playlist = app.playlists
          .where((entry) => entry.key == key)
          .firstOrNull;
      if (playlist == null) throw StateError('歌单当前不可用');
      await app.setPlaylistCover(playlist, path);
    } catch (_) {
      if (isCurrent()) {
        app.report(
          picking
              ? '无法打开系统图片选择器'
              : restore
              ? '恢复封面失败，请重试'
              : '无法保存封面，请重新选择图片',
        );
      }
    } finally {
      if (mounted) setState(() => _coverBusy = false);
    }
  }

  Future<void> _details() async {
    final catalog = _catalog;
    if (catalog == null || _loading) return;
    await _browseModal<void>(
      context,
      (_) => _SyncSheet(
        catalog,
        load: () => _load(refresh: true, sync: true),
        loaded: () {
          if (mounted &&
              identical(catalog, _catalog) &&
              catalog._current &&
              !_loading) {
            setState(() => _tracks = catalog.merged);
          }
        },
      ),
    );
  }

  Widget _actions(_PlaylistGroup group, {Color color = ink}) =>
      PopupMenuButton<String>(
        tooltip: usesDesktopLayout ? '' : '歌单操作',
        icon: Icon(Icons.more_vert_rounded, color: color),
        onSelected: (value) {
          switch (value) {
            case 'custom-cover':
              unawaited(_changeCover(restore: false));
            case 'restore-cover':
              unawaited(_changeCover(restore: true));
            case 'refresh':
              unawaited(_load(refresh: true, sync: true));
            case 'sync':
              unawaited(_details());
            case 'bind':
              unawaited(_bind());
          }
        },
        itemBuilder: (_) => [
          PopupMenuItem(
            value: 'custom-cover',
            enabled: !_coverBusy,
            child: const Text('自定义封面'),
          ),
          if (group.lead.localCover != null)
            PopupMenuItem(
              value: 'restore-cover',
              enabled: !_coverBusy,
              child: const Text('恢复原封面'),
            ),
          PopupMenuItem(
            value: 'refresh',
            enabled: !_loading,
            child: const Text('刷新歌曲'),
          ),
          PopupMenuItem(
            value: 'sync',
            enabled: !_loading,
            child: const Text('同步详情'),
          ),
          if (app.accounts['netease'] != null && app.accounts['qq'] != null)
            const PopupMenuItem(value: 'bind', child: Text('绑定歌单')),
        ],
      );

  @override
  Widget build(BuildContext context) {
    final group = widget.initial;
    final cloud = group == null;
    final playlistCover = group?.cover ?? '';
    final cover = playlistCover.isNotEmpty
        ? playlistCover
        : _tracks.where((track) => track.cover.isNotEmpty).firstOrNull?.cover ??
              '';
    final busy = _loading && _tracks.isEmpty;
    final keyword = _query.text.trim().toLowerCase();
    final tracks = _tracks;
    final matches = keyword.isEmpty
        ? null
        : [
            for (final (index, track) in tracks.indexed)
              if (track.title.toLowerCase().contains(keyword) ||
                  track.artist.toLowerCase().contains(keyword))
                index,
          ];
    final count = busy ? '正在加载…' : '${_tracks.length} 首歌曲';
    final name = group?.lead.name ?? '我的云盘';
    final error = _error ?? _catalog?.errors.firstOrNull;
    final phone = phoneLayout(context);
    final inlineNotice = phone && (tracks.isNotEmpty || busy);
    final _Notice? notice;
    if (error != null) {
      notice = _Notice(
        error,
        inline: inlineNotice,
        action: cloud ? '重试' : '查看详情',
        onAction: _loading
            ? null
            : (cloud ? () => _load(refresh: true) : _details),
      );
    } else if (_catalog?.pending.isNotEmpty ?? false) {
      notice = _Notice(
        '有歌曲待同步',
        inline: inlineNotice,
        action: '查看详情',
        onAction: _loading ? null : _details,
      );
    } else if (!busy && _tracks.isEmpty) {
      notice = _Notice(cloud ? '云盘暂无歌曲' : '暂无歌曲');
    } else if (matches != null && matches.isEmpty) {
      notice = _Notice('没有匹配的歌曲', inline: inlineNotice);
    } else {
      notice = null;
    }

    List<Track> queueFrom(int index) => [
      tracks[index],
      ...tracks.take(index),
      ...tracks.skip(index + 1),
    ];
    void more(Track track, [DiscMenuLayer? rim]) => _trackActions(
      context,
      app,
      track,
      rim: rim,
      catalog: _catalog,
      onChanged: () => _load(refresh: true),
    );

    if (usesDesktopLayout || phone) {
      return _DesktopPlaylist(
        group: group,
        cover: cover,
        surface: widget.surface,
        origin: widget.origin,
        motion: widget.motion,
        tracks: _tracks,
        app: app,
        loading: busy,
        count: count,
        notice: notice,
        actions: cloud
            ? DesktopHint(
                message: '刷新云盘',
                child: IconButton(
                  onPressed: _loading ? null : () => _load(refresh: true),
                  icon: const Icon(
                    Icons.refresh_rounded,
                    size: 20,
                    semanticLabel: '刷新云盘',
                  ),
                  color: discInk,
                ),
              )
            : DesktopHint(
                message: '歌单操作',
                child: Semantics(
                  container: true,
                  label: '歌单操作',
                  child: _actions(group, color: discInk),
                ),
              ),
        onClose: widget.onClose,
        onMore: more,
      );
    }
    return _ArtworkTint(
      cover,
      widget.surface,
      builder: (sample) {
        final surface = cloud ? bg : Color.lerp(bg, sample, .38)!;
        return Material(
          color: surface,
          child: LayoutBuilder(
            builder: (context, constraints) {
              final safeTop = MediaQuery.viewPaddingOf(context).top;
              final gap = cloud
                  ? 200.0
                  : (constraints.maxWidth * .59).clamp(156.0, 246.0);
              final coverHeight = cloud
                  ? 420.0
                  : math.max(
                      safeTop + 44 + gap + 100,
                      math.min(460.0, constraints.maxWidth * 1.14),
                    );
              return CustomScrollView(
                keyboardDismissBehavior:
                    ScrollViewKeyboardDismissBehavior.onDrag,
                slivers: [
                  SliverToBoxAdapter(
                    child: AnimatedBuilder(
                      animation: widget.motion,
                      builder: (_, _) {
                        final p = _pageEase.transform(widget.motion.value);
                        final end = Rect.fromLTWH(
                          0,
                          0,
                          constraints.maxWidth,
                          coverHeight,
                        );
                        final coverFrame = Rect.lerp(
                          widget.origin ?? end,
                          end,
                          p,
                        )!;
                        final reveal = ((p - .25) / .75).clamp(0.0, 1.0);
                        return Stack(
                          children: [
                            Positioned.fromRect(
                              rect: coverFrame,
                              child: _FadedCover(
                                cover,
                                surface: surface,
                                alignment: Alignment.topCenter,
                              ),
                            ),
                            Opacity(
                              opacity: reveal,
                              child: Column(
                                children: [
                                  SizedBox(height: safeTop),
                                  Padding(
                                    padding: const EdgeInsets.symmetric(
                                      horizontal: 16,
                                    ),
                                    child: Row(
                                      children: [
                                        _toolbarButton(
                                          Icons.arrow_back_rounded,
                                          '返回',
                                          widget.onClose,
                                          glass: cloud,
                                        ),
                                        const Spacer(),
                                        if (cloud)
                                          _toolbarButton(
                                            Icons.refresh_rounded,
                                            '刷新云盘',
                                            _loading
                                                ? null
                                                : () => _load(refresh: true),
                                            glass: true,
                                          )
                                        else
                                          _actions(group),
                                      ],
                                    ),
                                  ),
                                  SizedBox(
                                    height: gap,
                                    child:
                                        _tracks.isEmpty &&
                                            !busy &&
                                            error == null &&
                                            cover.isEmpty
                                        ? const _EmptyArtwork('playlist')
                                        : null,
                                  ),
                                  Padding(
                                    padding: const EdgeInsets.fromLTRB(
                                      22,
                                      0,
                                      22,
                                      24,
                                    ),
                                    child: Row(
                                      spacing: 12,
                                      children: [
                                        Expanded(
                                          child: Column(
                                            crossAxisAlignment:
                                                CrossAxisAlignment.start,
                                            children: [
                                              Text(
                                                name,
                                                maxLines: 2,
                                                overflow: TextOverflow.ellipsis,
                                                style: _heading(
                                                  34,
                                                  spacing: -.9,
                                                ).copyWith(height: 1.24),
                                              ),
                                              const SizedBox(height: 9),
                                              Row(
                                                mainAxisSize: MainAxisSize.min,
                                                spacing: 9,
                                                children: [
                                                  if (cloud)
                                                    const Icon(
                                                      Icons.cloud_rounded,
                                                      size: 20,
                                                      color: muted,
                                                    )
                                                  else
                                                    _sourceIcons(
                                                      group.providers,
                                                      muted,
                                                      18,
                                                    ),
                                                  Container(
                                                    width: 1,
                                                    height: 13,
                                                    color: const Color(
                                                      0x5a939da8,
                                                    ),
                                                  ),
                                                  Text(
                                                    count,
                                                    style: const TextStyle(
                                                      color: muted,
                                                      fontSize: 14,
                                                    ),
                                                  ),
                                                ],
                                              ),
                                            ],
                                          ),
                                        ),
                                        _playButton(
                                          _tracks.isEmpty
                                              ? null
                                              : () => _play(app, _tracks),
                                          onInk: surface,
                                        ),
                                      ],
                                    ),
                                  ),
                                ],
                              ),
                            ),
                          ],
                        );
                      },
                    ),
                  ),
                  SliverPadding(
                    padding: const EdgeInsets.symmetric(horizontal: 22),
                    sliver: SliverToBoxAdapter(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          if (cloud)
                            _SearchField(
                              controller: _query,
                              hint: '在云盘中搜索',
                              onChanged: (_) => setState(() {}),
                            ),
                          ?notice,
                        ],
                      ),
                    ),
                  ),
                  SliverPadding(
                    padding: const EdgeInsets.fromLTRB(22, 0, 22, 22),
                    sliver: SliverList.builder(
                      itemCount: matches?.length ?? tracks.length,
                      itemBuilder: (_, index) {
                        final position = matches?[index] ?? index;
                        final track = tracks[position];
                        return _TrackRow(
                          track,
                          key: ValueKey((track.key, position)),
                          sourceIcon: true,
                          current: track.key == app.current?.key,
                          onPlay: () => _play(app, queueFrom(position)),
                          onMore: () => more(track),
                        );
                      },
                    ),
                  ),
                ],
              );
            },
          ),
        );
      },
    );
  }
}

class _BindSheet extends StatefulWidget {
  const _BindSheet(this.app, this.owner);
  final Pipo app;
  final String owner;

  @override
  State<_BindSheet> createState() => _BindSheetState();
}

class _BindSheetState extends State<_BindSheet> {
  Pipo get app => widget.app;
  static const _providers = ['netease', 'qq'];
  final _selected = <String, Playlist>{};
  bool _busy = false;
  String? _error;

  Future<void> _bind() async {
    final first = _selected[_providers.first],
        second = _selected[_providers.last];
    if (_busy ||
        first == null ||
        second == null ||
        widget.owner != _libraryOwner(app)) {
      return;
    }
    final key = _bindingKey(app);
    final bindings = app.pref<List<dynamic>>(key, []);
    final existing = bindings.whereType<List>().expand((item) => item).toSet();
    if (existing.contains(first.key) || existing.contains(second.key)) {
      setState(() => _error = '所选歌单中有已绑定的歌单，请重新选择');
      return;
    }
    setState(() {
      _busy = true;
      _error = null;
    });
    try {
      await app.setPref(key, [
        ...bindings,
        [first.key, second.key],
      ]);
      if (mounted) {
        Navigator.pop(
          context,
          widget.owner == _libraryOwner(app)
              ? _PlaylistGroup([first, second])
              : null,
        );
      }
    } catch (_) {
      if (mounted) setState(() => _error = '绑定失败，请重试');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) => PopScope(
    canPop: !_busy,
    child: _sheetContents(context, [
      Text('绑定歌单', style: _sheetHeading(28)),
      Text(
        '在网易云音乐和 QQ 音乐中各选一个歌单，绑定后两边保持同步',
        style: TextStyle(fontSize: 14, color: _sheetMuted),
      ),
      for (final source in _providers) ...[
        const SizedBox(height: 12),
        Text(_sourceName(source), style: _sheetHeading(17)),
        if (!app.playlists.any((p) => p.provider == source && !p.favorite))
          const _Notice('暂无可绑定的歌单'),
        for (final playlist in app.playlists.where(
          (p) => p.provider == source && !p.favorite,
        ))
          ListTile(
            leading: Icon(
              _selected[source]?.key == playlist.key
                  ? Icons.radio_button_checked
                  : Icons.radio_button_unchecked,
              color: _recordMenus
                  ? (_selected[source]?.key == playlist.key
                        ? DesktopPalette.gold
                        : DesktopPalette.muted)
                  : mint,
            ),
            title: Text(playlist.name),
            subtitle: Text(
              '${playlist.count} 首',
              style: TextStyle(fontSize: 12, color: _sheetMuted),
            ),
            selected: _selected[source]?.key == playlist.key,
            onTap: _busy
                ? null
                : () => setState(() => _selected[source] = playlist),
          ),
      ],
      if (_error case final error?) _Notice(error),
      const SizedBox(height: 12),
      FilledButton(
        onPressed: _selected.length == 2 && !_busy ? _bind : null,
        child: Text(_busy ? '正在绑定…' : '绑定歌单'),
      ),
    ]),
  );
}

class _SyncSheet extends StatefulWidget {
  const _SyncSheet(this.catalog, {required this.load, required this.loaded});
  final _GroupCatalog catalog;
  final Future<void> Function() load;
  final VoidCallback loaded;

  @override
  State<_SyncSheet> createState() => _SyncSheetState();
}

class _SyncSheetState extends State<_SyncSheet> {
  bool _busy = false;
  String? _error;

  Future<void> _run(Future<void> Function() action) async {
    setState(() {
      _busy = true;
      _error = null;
    });
    try {
      await action();
      widget.loaded();
    } catch (_) {
      if (mounted) setState(() => _error = '操作失败，请稍后重试');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final catalog = widget.catalog;
    final unmatched = catalog.pending
        .where((p) => !p.failed && p.candidates.isEmpty)
        .length;
    final pendingWrites = catalog.pending.where((p) => p.failed).length;
    final actionable = catalog.pending.where((p) => p.candidates.isNotEmpty);
    return PopScope(
      canPop: !_busy,
      child: _sheetContents(context, [
        Text('同步详情', style: _sheetHeading(26)),
        if (_busy) const _Notice('正在处理…'),
        if (_error case final error?) _Notice(error),
        for (final error in catalog.errors) _Notice(error),
        if (pendingWrites > 0) _Notice('$pendingWrites 首歌曲待同步'),
        if (unmatched > 0) _Notice('$unmatched 首歌曲在另一平台未找到，不影响在原平台播放'),
        if (!_busy &&
            catalog.errors.isEmpty &&
            catalog.pending.isEmpty &&
            _error == null)
          const _Notice('所有歌曲已同步'),
        if (!_busy &&
            (catalog.pending.isNotEmpty ||
                catalog.errors.isNotEmpty ||
                _error != null))
          Align(
            alignment: Alignment.centerLeft,
            child: TextButton(
              onPressed: () => _run(widget.load),
              child: const Text('重试'),
            ),
          ),
        if (actionable.isNotEmpty)
          Text('需要你确认（${actionable.length}）', style: _sheetHeading(18)),
        for (final match in actionable) ...[
          const SizedBox(height: 14),
          Text(
            '${match.track.title} · ${match.track.artist}',
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: TextStyle(color: _recordMenus ? discInk : ink),
          ),
          Text(
            '请在${_sourceName(match.target.provider)}中选出同一首歌',
            style: TextStyle(color: _sheetMuted, fontSize: 13),
          ),
          for (final candidate in match.candidates)
            ListTile(
              contentPadding: EdgeInsets.zero,
              title: Text(candidate.title),
              subtitle: Text(
                [
                  candidate.artist,
                  candidate.album,
                ].where((s) => s.isNotEmpty).join(' · '),
              ),
              trailing: TextButton(
                onPressed: _busy
                    ? null
                    : () => _run(() => catalog.confirm(match, candidate)),
                child: const Text('确认'),
              ),
            ),
        ],
        const SizedBox(height: 14),
        FilledButton.tonal(
          onPressed: _busy ? null : () => Navigator.pop(context),
          child: const Text('关闭'),
        ),
      ]),
    );
  }
}
