part of '../browse.dart';

Future<void> _trackActions(
  BuildContext context,
  Pipo app,
  Track track, {
  _PlaylistGroup? group,
  VoidCallback? onChanged,
  VoidCallback? onNotInterested,
  DiscMenuLayer? rim,
  _SongMenuAnchor? menuAnchor,
  VoidCallback? removeFromQueue,
}) async {
  final content = _TrackActions(
    app,
    track,
    group: group,
    onChanged: onChanged,
    onNotInterested: onNotInterested,
    rim: rim,
    desktopMenu: menuAnchor != null,
    removeFromQueue: removeFromQueue,
  );
  if (menuAnchor != null) {
    await _showSongMenu(context, menuAnchor, content);
    return;
  }
  if (rim == null) {
    await _browseModal<void>(context, (_) => content);
    return;
  }
  if (rim.presenting) return;
  final route = RawDialogRoute<void>(
    barrierDismissible: true,
    barrierColor: const Color(0xbc080e20),
    barrierLabel: '关闭歌曲操作',
    transitionDuration: MediaQuery.disableAnimationsOf(context)
        ? Duration.zero
        : const Duration(milliseconds: 460),
    transitionBuilder: (_, animation, secondary, child) => child,
    pageBuilder: (_, animation, secondary) => content,
  );
  rim.value = track.key;
  try {
    final popped = Navigator.of(context, rootNavigator: true).push(route);
    // Keep the projection on top until the return animation has finished.
    route.animation?.addStatusListener((status) {
      if (status == AnimationStatus.dismissed) rim.lower();
    });
    await popped;
    await route.completed;
  } finally {
    rim.lower();
  }
}

Future<void> showQueueDiscActions(
  BuildContext context,
  Pipo app,
  Track track, {
  required DiscMenuLayer rim,
  VoidCallback? remove,
}) => _trackActions(context, app, track, rim: rim, removeFromQueue: remove);

class _TrackActions extends StatefulWidget {
  const _TrackActions(
    this.app,
    this.track, {
    this.group,
    this.onChanged,
    this.onNotInterested,
    this.rim,
    this.desktopMenu = false,
    this.removeFromQueue,
  });
  final Pipo app;
  final Track track;
  final _PlaylistGroup? group;
  final VoidCallback? onChanged, onNotInterested;
  final DiscMenuLayer? rim;
  final bool desktopMenu;
  final VoidCallback? removeFromQueue;

  @override
  State<_TrackActions> createState() => _TrackActionsState();
}

class _TrackActionsState extends State<_TrackActions> {
  Pipo get app => widget.app;
  Track get track => widget.track;
  bool _choosing = false, _busy = false;
  String? _message;
  Future<void> Function()? _retry;

  void _close() => Navigator.pop(context);

  void _backToMenu() => setState(() {
    _choosing = false;
    _message = null;
    _retry = null;
  });

  Future<void> _perform(Future<void> Function() run) async {
    if (_busy) return;
    setState(() {
      _busy = true;
      _message = null;
      _retry = null;
    });
    try {
      await run();
    } catch (_) {
      if (mounted) {
        setState(() {
          _message = '操作失败，请重试';
          _retry = run;
        });
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _modify(_PlaylistGroup group, {bool remove = false}) {
    final catalog = _GroupCatalog(app, group);
    Future<void> commit() async {
      final result = await catalog.change(track, remove: remove);
      if (!mounted) return;
      setState(() {
        _message = result;
        if (result.contains('待同步')) _retry = commit;
      });
      widget.onChanged?.call();
    }

    return _perform(commit);
  }

  Future<void> _create() async {
    await _browseModal<void>(context, (_) => _CreatePlaylistSheet(app));
    if (mounted) setState(() {});
  }

  @override
  Widget build(BuildContext context) {
    final apple = track.provider == 'apple';
    final liked = app.liked(track);
    final source = _sourceName(track.provider);
    final group = widget.group;
    final canRemove =
        group?.writable.any((p) => p.provider == track.provider) ?? false;
    final rim = widget.rim;
    final orbit = rim != null;
    final actions = <Widget>[
      if (app.externalPlayback && !apple)
        _action(Icons.add_rounded, '加入房间队列', () {
          app.enqueue([track]);
          _close();
        }),
      if (!app.externalPlayback || !apple)
        _action(
          orbit ? Icons.skip_next_rounded : Icons.playlist_play_rounded,
          '下一首播放',
          () {
            app.enqueue([track], next: true);
            _close();
          },
        ),
      if (!apple) ...[
        _action(
          Icons.playlist_add_rounded,
          '添加到歌单',
          () => setState(() => _choosing = true),
          opensList: true,
        ),
        _action(
          liked ? Icons.favorite_rounded : Icons.favorite_border_rounded,
          liked ? '取消喜欢（$source）' : '喜欢',
          () => _perform(() async {
            await app.like(track);
            if (mounted) _close();
          }),
          tint: liked ? const Color(0xffff4d67) : ink,
        ),
        if (liked && !orbit && !widget.desktopMenu)
          Padding(
            padding: const EdgeInsets.only(left: 42, bottom: 6),
            child: Text(
              '仅在$source中取消，不影响其他平台',
              style: const TextStyle(color: muted, fontSize: 12),
            ),
          ),
      ],
      if (widget.onNotInterested case final onDismiss?)
        _action(Icons.remove_circle_outline_rounded, '不感兴趣', () {
          onDismiss();
          _close();
        }),
      if (canRemove && group != null) ...[
        if (!orbit) const Divider(color: Color(0x26939da8)),
        _action(
          Icons.remove_circle_outline_rounded,
          '从歌单移除',
          () => _modify(group, remove: true),
          tint: const Color(0xffff7668),
        ),
      ],

      if (widget.removeFromQueue case final remove?)
        _action(Icons.remove_circle_outline_rounded, '从队列移除', () {
          remove();
          _close();
        }, tint: const Color(0xffff9583)),
    ];
    if (orbit && !_choosing) {
      return PopScope(
        canPop: !_busy,
        child: _DiscActionOrbit(
          track: track,
          rim: rim,
          actions: actions,
          status: _busy
              ? const SizedBox.square(
                  dimension: 22,
                  child: CircularProgressIndicator(
                    strokeWidth: 2,
                    color: discInk,
                  ),
                )
              : _message == null
              ? null
              : _Notice(
                  _message!,
                  action: _retry == null ? null : '重试',
                  onAction: _retry == null ? null : () => _perform(_retry!),
                ),
        ),
      );
    }
    final groups = _choosing
        ? _playlistGroups(
            app,
          ).where((group) => group.writable.isNotEmpty).toList()
        : const <_PlaylistGroup>[];
    if (widget.desktopMenu) return _desktopMenu(actions, groups, liked, source);
    final sheet = _sheetContents(context, [
      Row(
        children: [
          _artwork(track.cover, size: 64, radius: 9),
          Expanded(
            child: Padding(
              padding: const EdgeInsets.all(14),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(track.title, style: _heading(24)),
                  Text(
                    [
                      track.artist,
                      track.album,
                    ].where((s) => s.isNotEmpty).join(' · '),
                    style: const TextStyle(fontSize: 13, color: muted),
                  ),
                ],
              ),
            ),
          ),
          _toolbarButton(Icons.close_rounded, '关闭', _busy ? null : _close),
        ],
      ),
      if (_message case final message?)
        _Notice(
          message,
          action: _retry == null ? null : '重试',
          onAction: _busy || _retry == null ? null : () => _perform(_retry!),
        ),
      if (_busy) const _Notice('正在处理…'),
      if (_choosing) ...[
        Align(
          alignment: Alignment.centerLeft,
          child: TextButton.icon(
            onPressed: _busy ? null : () => setState(() => _choosing = false),
            icon: const Icon(Icons.arrow_back_rounded, size: 18),
            label: const Text('返回'),
          ),
        ),
        Text('添加到歌单', style: _heading(22)),
        if (groups.isEmpty) const _Notice('暂无可编辑的歌单，可在资料库中新建'),
        for (final group in groups)
          ListTile(
            leading: _artwork(group.cover, size: 34),
            title: Text(group.lead.name),
            trailing: _sourceIcons(group.providers, muted, 14),
            contentPadding: EdgeInsets.zero,
            onTap: _busy ? null : () => _modify(group),
          ),
        if (app.accounts['netease'] != null || app.accounts['qq'] != null)
          _action(Icons.add_rounded, '新建歌单', _create),
      ] else
        ...actions,
      const SizedBox(height: 18),
      FilledButton.tonal(
        onPressed: _busy ? null : _close,
        style: FilledButton.styleFrom(minimumSize: const Size(0, 50)),
        child: const Text('关闭'),
      ),
    ]);
    return PopScope(
      canPop: !_busy,
      child: orbit
          ? Dialog(
              backgroundColor: discPanel,
              surfaceTintColor: Colors.transparent,
              constraints: const BoxConstraints(maxWidth: 500),
              child: sheet,
            )
          : sheet,
    );
  }

  Widget _action(
    IconData icon,
    String label,
    VoidCallback action, {
    Color tint = ink,
    bool opensList = false,
  }) => widget.desktopMenu
      ? _menuItem(
          Icon(icon, size: 19, color: tint == ink ? null : tint),
          label,
          action,
          trailing: opensList
              ? const Icon(Icons.chevron_right_rounded, size: 18)
              : null,
        )
      : widget.rim != null && !_choosing
      ? _DiscActionButton(
          icon: icon,
          label: label,
          tint: tint,
          onPressed: _busy ? null : action,
        )
      : ListTile(
          contentPadding: EdgeInsets.zero,
          minTileHeight: 56,
          leading: Icon(icon, color: tint, size: 24),
          title: Text(label, style: TextStyle(color: tint, fontSize: 18)),
          onTap: _busy ? null : action,
        );
}

class _CreatePlaylistSheet extends StatefulWidget {
  const _CreatePlaylistSheet(this.app);
  final Pipo app;

  @override
  State<_CreatePlaylistSheet> createState() => _CreatePlaylistSheetState();
}

class _CreatePlaylistSheetState extends State<_CreatePlaylistSheet> {
  final _name = TextEditingController();
  late String _provider = widget.app.accounts['netease'] != null
      ? 'netease'
      : 'qq';
  bool _busy = false;
  bool _failed = false;

  @override
  void dispose() {
    _name.dispose();
    super.dispose();
  }

  Future<void> _create() async {
    final name = _name.text.trim();
    if (name.isEmpty) return;
    setState(() {
      _busy = true;
      _failed = false;
    });
    try {
      await widget.app.createPlaylist(name, provider: _provider);
      if (mounted) Navigator.pop(context);
    } catch (_) {
      if (mounted) setState(() => _failed = true);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) => PopScope(
    canPop: !_busy,
    child: _sheetContents(context, [
      Text('新建歌单', style: _heading(24)),
      const SizedBox(height: 12),
      TextField(
        autofocus: true,
        controller: _name,
        enabled: !_busy,
        textInputAction: TextInputAction.done,
        decoration: const InputDecoration(labelText: '歌单名称'),
        onSubmitted: (_) => _create(),
      ),
      for (final provider in [
        'netease',
        'qq',
      ].where((p) => widget.app.accounts[p] != null))
        ListTile(
          leading: _SourceIcon(
            provider,
            color: _provider == provider ? mint : muted,
          ),
          title: Text(_sourceName(provider)),
          selected: _provider == provider,
          onTap: _busy ? null : () => setState(() => _provider = provider),
        ),
      if (_failed) const _Notice('新建歌单失败，请重试'),
      FilledButton(
        onPressed: _busy ? null : _create,
        child: Text(_busy ? '正在创建…' : '创建'),
      ),
    ]),
  );
}
