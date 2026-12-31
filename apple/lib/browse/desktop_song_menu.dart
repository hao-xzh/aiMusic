part of '../browse.dart';

typedef _SongMenuAnchor = ({BuildContext button, Offset? point});

Future<void> _showSongMenu(
  BuildContext context,
  _SongMenuAnchor anchor,
  Widget content,
) async {
  final navigator = Navigator.of(context, rootNavigator: true);
  final overlay = isPadDevice
      ? navigator.overlay?.context.findRenderObject() as RenderBox?
      : null;
  final route = RawDialogRoute<void>(
    barrierColor: Colors.transparent,
    barrierLabel: '关闭歌曲操作',
    transitionDuration: MediaQuery.disableAnimationsOf(context)
        ? Duration.zero
        : const Duration(milliseconds: 210),
    pageBuilder: (_, _, _) => content,
    transitionBuilder: (context, animation, secondary, child) {
      final enter = animation.drive(CurveTween(curve: _pageEase));
      return CustomSingleChildLayout(
        delegate: _SongMenuPosition(
          anchor,
          overlay,
          isPadDevice ? MediaQuery.paddingOf(context) : EdgeInsets.zero,
        ),
        child: FadeTransition(
          opacity: enter,
          child: ScaleTransition(
            scale: enter.drive(Tween(begin: .92, end: 1.0)),
            alignment: anchor.point == null
                ? const Alignment(.65, 1)
                : Alignment.topLeft,
            child: child,
          ),
        ),
      );
    },
  );
  await navigator.push(route);
  await route.completed;
}

class _SongMenuPosition extends SingleChildLayoutDelegate {
  const _SongMenuPosition(this.anchor, this.overlay, this.safe);
  final _SongMenuAnchor anchor;
  final RenderBox? overlay;
  final EdgeInsets safe;

  EdgeInsets get _insets => EdgeInsets.fromLTRB(
    math.max(12.0, safe.left),
    math.max(34.0, safe.top),
    math.max(12.0, safe.right),
    math.max(12.0, safe.bottom),
  );

  @override
  BoxConstraints getConstraintsForChild(BoxConstraints constraints) {
    final insets = _insets;
    final width = (constraints.maxWidth - insets.horizontal).clamp(0.0, 290.0);
    return BoxConstraints(
      minWidth: width,
      maxWidth: width,
      maxHeight: (constraints.maxHeight - insets.vertical - 2).clamp(
        0.0,
        466.0,
      ),
    );
  }

  @override
  Offset getPositionForChild(Size size, Size childSize) {
    final insets = _insets;
    final box = anchor.button.mounted
        ? anchor.button.findRenderObject() as RenderBox?
        : null;
    final button = box != null && box.attached && box.hasSize
        ? box.localToGlobal(Offset(box.size.width / 2, 0), ancestor: overlay)
        : size.bottomRight(Offset.zero);
    final point = anchor.point;
    final pointer = point == null
        ? null
        : overlay?.globalToLocal(point) ?? point;
    final right = size.width - insets.right;
    final bottom = size.height - insets.bottom;
    final left = pointer == null
        ? button.dx - childSize.width * .82
        : pointer.dx + childSize.width <= right
        ? pointer.dx
        : pointer.dx - childSize.width;
    final top = pointer == null
        ? button.dy - childSize.height - 9
        : pointer.dy + childSize.height <= bottom
        ? pointer.dy
        : pointer.dy - childSize.height;
    return Offset(
      left.clamp(insets.left, math.max(insets.left, right - childSize.width)),
      top.clamp(insets.top, math.max(insets.top, bottom - childSize.height)),
    );
  }

  @override
  bool shouldRelayout(_SongMenuPosition oldDelegate) =>
      oldDelegate.anchor != anchor ||
      oldDelegate.overlay != overlay ||
      oldDelegate.safe != safe;
}

extension _DesktopSongActions on _TrackActionsState {
  Widget _menuItem(
    Widget icon,
    String label,
    VoidCallback action, {
    Widget? trailing,
  }) => TextButton(
    onPressed: _busy ? null : action,
    style: TextButton.styleFrom(
      foregroundColor: _recordMenus ? discInk : ink,
      overlayColor: _recordMenus ? DesktopPalette.gold : Colors.white,
      padding: const EdgeInsets.symmetric(horizontal: 11, vertical: 8),
      minimumSize: const Size(0, 39),
      tapTargetSize: MaterialTapTargetSize.shrinkWrap,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(10)),
    ),
    child: Row(
      children: [
        SizedBox(width: 23, child: Center(child: icon)),
        const SizedBox(width: 10),
        Expanded(
          child: Text(
            label,
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w500),
          ),
        ),
        if (trailing != null) ...[const SizedBox(width: 6), trailing],
      ],
    ),
  );

  Widget _desktopMenu(
    List<Widget> actions,
    List<_PlaylistGroup> groups,
    bool liked,
    String source,
  ) {
    final subtitle = [
      track.artist,
      track.album,
    ].where((s) => s.isNotEmpty).join(' · ');
    final canCreate =
        app.accounts['netease'] != null || app.accounts['qq'] != null;
    final themed = _recordMenus;
    final secondary = themed ? DesktopPalette.muted : Colors.white70;
    final line = Divider(
      height: 9,
      indent: 9,
      endIndent: 9,
      color: themed ? discRule : const Color(0x26ffffff),
    );
    final header = Padding(
      padding: const EdgeInsets.fromLTRB(7, 5, 1, 5),
      child: Row(
        children: [
          if (_choosing)
            IconButton(
              onPressed: _busy ? null : _backToMenu,
              tooltip: '返回',
              icon: const Icon(
                Icons.arrow_back_rounded,
                size: 18,
                semanticLabel: '返回',
              ),
            )
          else
            SizedBox.square(
              dimension: 43,
              child: DiscPlane.flight(
                fromDisc: false,
                progress: 0,
                child: DiscFace(track, resolution: 128),
              ),
            ),
          const SizedBox(width: 10),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              mainAxisSize: MainAxisSize.min,
              children: [
                Text(
                  _choosing ? '添加到歌单' : track.title,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: themed
                      ? DesktopPalette.heading(15)
                      : const TextStyle(
                          color: Colors.white,
                          fontSize: 15,
                          fontWeight: FontWeight.w600,
                        ),
                ),
                if (_choosing || subtitle.isNotEmpty) ...[
                  const SizedBox(height: 3),
                  Text(
                    _choosing ? track.title : subtitle,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(color: secondary, fontSize: 12),
                  ),
                ],
              ],
            ),
          ),
          IconButton(
            onPressed: _busy ? null : _close,
            tooltip: '关闭',
            icon: Icon(
              Icons.close_rounded,
              size: 17,
              semanticLabel: '关闭',
              color: secondary,
            ),
          ),
        ],
      ),
    );
    final notices = <Widget>[
      if (_busy)
        LinearProgressIndicator(
          minHeight: 2,
          color: themed ? DesktopPalette.gold : null,
        ),
      if (_message case final message?)
        _Notice(
          message,
          action: _retry == null ? null : '重试',
          onAction: _busy || _retry == null ? null : () => _perform(_retry!),
        ),
      if (_choosing) ...[
        if (canCreate) _action(Icons.add_rounded, '新建歌单', _create),
        if (groups.isEmpty) const _Notice('暂无可编辑的歌单，可在资料库中新建'),
      ],
    ];
    final items = <Widget>[
      if (themed) ...notices,
      if (!_choosing) ...[
        ...actions,
        if (liked)
          Padding(
            padding: const EdgeInsets.fromLTRB(11, 2, 11, 6),
            child: Text(
              '仅在$source中取消，不影响其他平台',
              style: TextStyle(color: secondary, fontSize: 12),
            ),
          ),
      ],
    ];
    final contents = Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        header,
        line,
        if (!themed) ...notices,
        if (themed || _choosing)
          Flexible(
            child: ListView.builder(
              key: themed ? ValueKey(_choosing) : null,
              primary: false,
              shrinkWrap: true,
              padding: EdgeInsets.zero,
              itemCount: items.length + groups.length,
              itemBuilder: (context, index) {
                if (index < items.length) return items[index];
                final group = groups[index - items.length];
                return _menuItem(
                  _artwork(group.cover, size: 23, radius: 5),
                  group.lead.name,
                  () => _modify(group),
                  trailing: _sourceIcons(
                    group.providers,
                    themed ? DesktopPalette.muted : Colors.white60,
                    13,
                  ),
                );
              },
            ),
          )
        else
          Flexible(
            child: SingleChildScrollView(
              primary: false,
              child: Column(children: items),
            ),
          ),
      ],
    );
    final body = Padding(padding: const EdgeInsets.all(8), child: contents);
    final radius = BorderRadius.circular(20);
    return PopScope(
      canPop: !_busy,
      child: DecoratedBox(
        decoration: BoxDecoration(
          borderRadius: radius,
          boxShadow: const [
            BoxShadow(
              color: Color(0x60030712),
              blurRadius: 24,
              offset: Offset(0, 9),
            ),
          ],
        ),
        child: ClipRRect(
          borderRadius: radius,
          child: BackdropFilter(
            filter: ui.ImageFilter.blur(sigmaX: 22, sigmaY: 22),
            child: _ArtworkTint(
              track.cover,
              DesktopPalette.panel,
              builder: (tone) => DecoratedBox(
                decoration: BoxDecoration(
                  gradient: LinearGradient(
                    begin: Alignment.topLeft,
                    end: Alignment.bottomRight,
                    colors: [
                      Color.lerp(
                        DesktopPalette.panel,
                        tone,
                        .43,
                      )!.withAlpha(198),
                      Color.lerp(
                        DesktopPalette.rail,
                        tone,
                        .19,
                      )!.withAlpha(225),
                    ],
                  ),
                  border: Border.all(color: const Color(0x42ffffff)),
                  borderRadius: radius,
                ),
                child: Material(
                  type: MaterialType.transparency,
                  child: themed
                      ? Theme(
                          data: DesktopPalette.popupTheme(Theme.of(context)),
                          child: body,
                        )
                      : body,
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}
