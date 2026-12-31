part of '../browse.dart';

extension _DesktopHome on _HomePageState {
  Widget _desktopHome(BoxConstraints bounds) {
    final inset = (bounds.maxWidth * .025).clamp(12.0, 36.0);
    final lead = _tracks.firstOrNull;
    final safe = _phone ? MediaQuery.paddingOf(context) : EdgeInsets.zero;
    final landscape = _phone && phoneLandscape(context);
    final portraitPhone = _phone && !landscape;
    final rail = landscape
        ? phoneRailInset(context)
        : _phone
        ? safe.left
        : desktopRailWidth;
    final left = rail + inset;
    final right = safe.right + inset;
    final top = _phone ? safe.top + (landscape ? 8 : 50) : 0.0;
    final bottom = _phone
        ? phoneFooterHeight(context, app) + 9
        : app.current == null
        ? 14.0
        : desktopDockExtent(bounds.maxWidth - desktopRailWidth) + 7;
    final old = _latestGrid;
    // Rank the fresh wall around the unobscured area. Keep its centre stable
    // when starting a song introduces the transport during extraction.
    final centre = landscape
        ? Offset(
            (bounds.maxWidth + rail - safe.right) / 2,
            (bounds.maxHeight +
                    safe.top -
                    safe.bottom -
                    phoneBarHeight(context)) /
                2,
          )
        : null;
    final grid = !_hasWall
        ? null
        : old != null &&
              old.desktop &&
              old.size == bounds.biggest &&
              old.phone == portraitPhone &&
              old.centre == centre &&
              old.origin == _wallOrigin &&
              old.previousOrigin == _previousOrigin
        ? old
        : _WallGrid(
            bounds.biggest,
            desktop: true,
            phone: portraitPhone,
            centre: centre,
            origin: _wallOrigin,
            previousOrigin: _previousOrigin,
          );
    if (_phone &&
        grid != null &&
        old != null &&
        (old.size != grid.size || old.centre != grid.centre)) {
      final active = _openingIndex;
      final track = active == null
          ? _hover.value
          : _tracks.elementAtOrNull(active);
      _focus = track == null ? null : _wallCellFor(grid, track);
      if (_selecting) _hero = _focus;
    }
    _latestGrid = grid;
    return MouseRegion(
      onExit: (_) {
        if (grid == null) {
          _hover.value = null;
        } else {
          _hoverTile(grid, null);
        }
      },
      child: ClipRect(
        child: _ArtworkTint(
          lead?.cover ?? '',
          DesktopPalette.background,
          builder: (sample) => Stack(
            key: _homeStage,
            fit: StackFit.expand,
            children: [
              if (lead == null)
                Padding(
                  padding: EdgeInsets.fromLTRB(
                    left,
                    top +
                        (_refreshError == null && _dismissed == null ? 24 : 94),
                    right,
                    bottom,
                  ),
                  child: _emptyDesktopHome(),
                )
              else if (grid != null)
                _desktopWall(
                  grid,
                  Color.lerp(DesktopPalette.background, sample, .16)!,
                )
              else ...[
                DecoratedBox(
                  decoration: BoxDecoration(
                    gradient: RadialGradient(
                      center: const Alignment(0, -.22),
                      radius: .84,
                      colors: [
                        Color.lerp(DesktopPalette.background, sample, .43)!,
                        Color.lerp(DesktopPalette.background, sample, .19)!,
                        DesktopPalette.background,
                      ],
                      stops: const [0, .64, 1],
                    ),
                  ),
                ),
                Padding(
                  padding: EdgeInsets.fromLTRB(
                    left,
                    _phone ? top : 30,
                    right,
                    bottom + 44,
                  ),
                  child: _desktopSleeves(),
                ),
              ],
              if (_phone) ...[
                const IgnorePointer(
                  child: DecoratedBox(
                    decoration: BoxDecoration(
                      gradient: LinearGradient(
                        begin: Alignment.topCenter,
                        end: Alignment.bottomCenter,
                        colors: [
                          Color(0xeb0b1025),
                          Color(0x000b1025),
                          Color(0x000b1025),
                          Color(0xf5090e24),
                        ],
                        stops: [0, .24, .61, 1],
                      ),
                    ),
                  ),
                ),
                if (portraitPhone)
                  Positioned(
                    left: left + 6,
                    right: right,
                    top: safe.top,
                    child: Row(
                      children: [
                        SvgPicture.asset(
                          'assets/pipo_vinyl_icon.svg',
                          width: 29,
                          height: 29,
                          colorFilter: const ColorFilter.mode(
                            DesktopPalette.paper,
                            BlendMode.srcIn,
                          ),
                        ),
                        const SizedBox(width: 8),
                        Expanded(
                          child: Text(
                            'Pipo',
                            style: DesktopPalette.heading(31),
                          ),
                        ),
                        phoneSettingsButton(app),
                      ],
                    ),
                  ),
              ],
              ?_extracted,
              if (_dismissed != null || _refreshError != null)
                Positioned(
                  top: _phone ? top : 34,
                  left: left,
                  child: ConstrainedBox(
                    constraints: BoxConstraints(
                      maxWidth: math.min(420, bounds.maxWidth - left - right),
                    ),
                    child: _desktopNotices(),
                  ),
                ),
              if (lead != null)
                Positioned(
                  bottom: bottom,
                  left: left,
                  right: right,
                  child: _desktopWallActions(lead, grid),
                ),
            ],
          ),
        ),
      ),
    );
  }

  Widget _emptyDesktopHome() => LayoutBuilder(
    builder: (context, size) {
      final short = size.maxHeight < 520;
      final artHeight = math.min(356.0, size.maxHeight * .54);
      return Center(
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              DesktopArtwork(
                DesktopScene.empty,
                width: math.min(size.maxWidth, artHeight * 500 / 356),
                height: artHeight,
              ),
              SizedBox(height: short ? 8 : 22),
              Text(
                '暂无推荐',
                style: DesktopPalette.heading(
                  short ? 27 : 35,
                ).copyWith(letterSpacing: 2.4),
              ),
              SizedBox(height: short ? 14 : 26),
              Wrap(
                spacing: 14,
                runSpacing: 8,
                alignment: WrapAlignment.center,
                children: [
                  if (app.accounts.isEmpty)
                    FilledButton.icon(
                      onPressed: () => app.go(PageId.login),
                      icon: const Icon(Icons.login_rounded, size: 19),
                      label: const Text('登录'),
                      style: FilledButton.styleFrom(
                        backgroundColor: DesktopPalette.paper,
                        foregroundColor: DesktopPalette.background,
                        minimumSize: const Size(104, 44),
                      ),
                    ),
                  OutlinedButton.icon(
                    onPressed: _refreshing ? null : _refresh,
                    icon: _refreshing
                        ? const SizedBox.square(
                            dimension: 17,
                            child: CircularProgressIndicator(
                              strokeWidth: 1.6,
                              color: DesktopPalette.paper,
                            ),
                          )
                        : const Icon(Icons.refresh_rounded, size: 19),
                    label: Text(_refreshing ? '正在获取推荐' : '获取推荐'),
                    style: OutlinedButton.styleFrom(
                      foregroundColor: DesktopPalette.paper,
                      minimumSize: const Size(134, 44),
                      side: const BorderSide(color: Color(0x66fff5df)),
                    ),
                  ),
                ],
              ),
            ],
          ),
        ),
      );
    },
  );

  Widget _desktopWall(_WallGrid grid, Color tint) {
    void advance(int direction) {
      if (_selecting || _flip.isAnimating) return;
      _stopGlide();
      _advance(Offset(direction.toDouble(), 0));
      final center = MatrixUtils.transformPoint(
        grid.inverse,
        grid.size.center(Offset.zero),
      );
      final offset = _wallOffset.value;
      final row = (center.dy / grid.pitch + .18 + offset.dy).floor();
      final column = grid.columnAt(center.dx, offset, row + _step.$2);
      _hoverTile(
        grid,
        MatrixUtils.transformPoint(
          grid.plane,
          Offset(
            grid.left(column, offset, row + _step.$2) + grid.side / 2,
            grid.top(row, offset) + grid.side / 2,
          ),
        ),
      );
    }

    return CallbackShortcuts(
      bindings: {
        const SingleActivator(LogicalKeyboardKey.arrowLeft): () => advance(-1),
        const SingleActivator(LogicalKeyboardKey.arrowRight): () => advance(1),
        const SingleActivator(LogicalKeyboardKey.enter): () {
          final track = _hover.value ?? _tracks.firstOrNull;
          if (track != null) {
            unawaited(_playTile(track, _focus ?? _wallCellFor(grid, track)));
          }
        },
      },
      child: Focus(
        focusNode: _wallFocus,
        autofocus: true,
        child: Semantics(
          container: true,
          explicitChildNodes: true,
          label: '推荐 CD 盒墙',
          onScrollLeft: () => advance(-1),
          onScrollRight: () => advance(1),
          // The extracted CD lives above this entire wall.
          child: HeroMode(
            enabled: false,
            child: _portraitHome(grid, tint, embedded: true, desktop: true),
          ),
        ),
      ),
    );
  }

  Widget _caseTile(
    Track track,
    double side,
    bool raised,
    bool opening, {
    (int, int)? slot,
    GlobalKey? sleeve,
    required String? currentKey,
    required bool playing,
  }) {
    final current = track.key == currentKey;
    final visual = (
      track,
      side,
      raised,
      opening,
      current,
      current && playing,
      _reduceMotion,
    );
    final cached = _caseFaces[slot];
    if (cached != null && cached.$1 == visual) return cached.$2;
    final anchor = _phone ? sleeve ?? cached?.$3 ?? GlobalKey() : null;
    final face = TickerMode(
      enabled: !opening,
      child: TweenAnimationBuilder<double>(
        tween: Tween(end: raised ? 1 : 0),
        curve: raised ? _pageEase : const Cubic(.25, .06, .28, 1),
        duration: _reduceMotion
            ? Duration.zero
            : Duration(milliseconds: raised ? 265 : 345),
        onEnd: () {
          if (!raised && slot != null) _liftOrder.remove(slot);
        },
        child: SizedBox.expand(
          key: opening ? _caseAnchor : anchor,
          child: RepaintBoundary(
            child: _JewelCase(
              width: side,
              wallGlass: _wallGlass,
              surface: const Color(0xff373a40),
              cover: track.cover,
              child: current
                  ? Positioned(
                      left: side * .13,
                      bottom: 9,
                      width: 28,
                      height: 22,
                      child: RepaintBoundary(
                        child: CustomPaint(
                          painter: _PlaybackBadge(_rhythmTime, playing),
                        ),
                      ),
                    )
                  : null,
            ),
          ),
        ),
        builder: (_, amount, child) => Transform.translate(
          offset: Offset(0, -(side * .08 + 9) * amount),
          transformHitTests: false,
          child: Transform.scale(
            scale: 1 + .047 * amount,
            transformHitTests: false,
            child: Stack(
              clipBehavior: Clip.none,
              fit: StackFit.expand,
              children: [
                DecoratedBox(
                  decoration: BoxDecoration(
                    borderRadius: BorderRadius.circular(
                      (side * .014).clamp(3.0, 8.0),
                    ),
                    boxShadow: [
                      BoxShadow(
                        color: const Color(0xbc030406),
                        offset: Offset(0, 3 + amount * 11),
                        blurRadius: 2 + amount * 17,
                      ),
                    ],
                  ),
                  child: child,
                ),
                if (amount > 0)
                  Positioned(
                    left: 2,
                    right: 2,
                    top: side + 4,
                    child: IgnorePointer(
                      child: ExcludeSemantics(
                        child: Opacity(
                          opacity: amount,
                          child: Text(
                            track.title,
                            textAlign: TextAlign.center,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(
                              color: Colors.white,
                              fontWeight: FontWeight.w600,
                              fontSize: (side * .086).clamp(13.0, 18.0),
                              height: 1.18,
                              shadows: const [
                                Shadow(color: Colors.black, blurRadius: 4),
                                Shadow(
                                  color: Color(0xb3000000),
                                  offset: Offset(0, 1),
                                  blurRadius: 2,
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
    if (slot != null) _caseFaces[slot] = (visual, face, anchor);
    return face;
  }

  Widget _desktopSleeves() => LayoutBuilder(
    builder: (context, bounds) {
      final count = _tracks.length;
      const gap = 14.0;
      final landscape = _phone && phoneLandscape(context);
      final visible = math.min(count, _phone && !landscape ? 2 : 4);
      final side = math
          .min(
            bounds.maxHeight * .76,
            (bounds.maxWidth - gap * (visible - 1)) / visible,
          )
          .clamp(1.0, count == 1 ? 408.0 : 252.0);
      final rowWidth = count * side + (count - 1) * gap;
      return Center(
        child: SizedBox(
          height: side * 1.24,
          child: ListView.separated(
            key: const PageStorageKey('desktop-home-sleeves'),
            scrollDirection: Axis.horizontal,
            clipBehavior: Clip.none,
            padding: EdgeInsets.symmetric(
              horizontal: math.max(0, (bounds.maxWidth - rowWidth) / 2),
            ),
            itemCount: count,
            separatorBuilder: (_, _) => const SizedBox(width: gap),
            itemBuilder: (context, index) {
              final track = _tracks[index];
              final sleeve = _phone
                  ? _sleeves.putIfAbsent(index, GlobalKey.new)
                  : null;
              return Center(
                child: SizedBox.square(
                  dimension: side,
                  child: Semantics(
                    button: true,
                    label: '播放${track.title}，${track.artist}',
                    child: InkWell(
                      onTap: () => _playTile(track, null),
                      onSecondaryTapUp: (event) => _more(
                        track,
                        at: event.globalPosition,
                        sleeve: sleeve,
                      ),
                      onLongPress: () => _more(track, sleeve: sleeve),
                      onHover: (value) {
                        if (!_selecting) _hover.value = value ? track : null;
                      },
                      onFocusChange: (value) {
                        if (!_selecting) _hover.value = value ? track : null;
                      },
                      child: AnimatedBuilder(
                        animation: Listenable.merge([_hover, _flip]),
                        builder: (_, _) {
                          final outgoing = _flip.isAnimating
                              ? _outgoing.elementAtOrNull(index)
                              : null;
                          final phase =
                              outgoing != null && outgoing.key != track.key
                              ? _phase(1, index % 4)
                              : 1.0;
                          final visible = phase < .5 ? outgoing! : track;
                          final angle =
                              math.pi * (phase < .5 ? phase : phase - 1);
                          return Transform(
                            alignment: Alignment.center,
                            transform: Matrix4.identity()
                              ..setEntry(3, 2, .003)
                              ..rotateY(angle)
                              ..rotateZ(
                                count == 1
                                    ? -.048
                                    : (index.isEven ? -.036 : .031),
                              ),
                            child: _caseTile(
                              visible,
                              side,
                              _hover.value?.key == track.key,
                              _openingIndex == index,
                              sleeve: sleeve,
                              currentKey: app.current?.key,
                              playing: app.playing,
                            ),
                          );
                        },
                      ),
                    ),
                  ),
                ),
              );
            },
          ),
        ),
      );
    },
  );

  Widget _desktopWallActions(
    Track lead,
    _WallGrid? grid,
  ) => ValueListenableBuilder<Track?>(
    valueListenable: _hover,
    builder: (_, hovered, _) {
      final focus = hovered ?? _preview ?? _selected;
      final actionsTrack = focus ?? lead;
      final landscape = _phone && phoneLandscape(context);
      final VoidCallback? openMenu = _selecting
          ? null
          : () => _more(actionsTrack, cell: landscape ? _focus : null);
      if (_phone && !landscape) {
        return Row(
          mainAxisAlignment: MainAxisAlignment.end,
          spacing: 10,
          children: [
            if (app.accounts.isEmpty)
              _toolbarButton(
                Icons.login_rounded,
                '登录',
                () => app.go(PageId.login),
                glass: true,
              ),
            if (_refreshError == null)
              DecoratedBox(
                decoration: const ShapeDecoration(
                  color: Color(0xda141a30),
                  shape: StadiumBorder(
                    side: BorderSide(color: DesktopPalette.line, width: .6),
                  ),
                ),
                child: Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 5),
                  child: _refreshButton(),
                ),
              ),
            _playButton(
              _selecting
                  ? null
                  : () => _playTile(
                      lead,
                      grid == null ? null : _wallCellFor(grid, lead),
                    ),
              size: 44,
              label: '播放本批推荐',
            ),
          ],
        );
      }
      final actions = <Widget>[
        Semantics(
          key: _moreAnchor,
          label: '${actionsTrack.title}的歌曲操作',
          excludeSemantics: true,
          enabled: openMenu != null,
          onTap: openMenu,
          button: true,
          child: _toolbarButton(
            Icons.more_horiz_rounded,
            '${actionsTrack.title}的歌曲操作',
            openMenu,
            glass: true,
          ),
        ),
        if (app.accounts.isEmpty)
          _toolbarButton(
            Icons.login_rounded,
            '登录',
            () => app.go(PageId.login),
            glass: true,
          ),
        if (_refreshing)
          const SizedBox.square(
            dimension: 40,
            child: Center(
              child: SizedBox.square(
                dimension: 15,
                child: CircularProgressIndicator(
                  color: ink,
                  strokeWidth: 1.6,
                  semanticsLabel: '正在获取推荐',
                ),
              ),
            ),
          )
        else
          _toolbarButton(Icons.refresh_rounded, '换一批', _refresh, glass: true),
        _playButton(
          _selecting
              ? null
              : () => _playTile(
                  lead,
                  grid == null ? null : _wallCellFor(grid, lead),
                ),
          size: 42,
          label: '播放本批推荐',
        ),
      ];
      if (isPadDevice) {
        return Wrap(
          alignment: WrapAlignment.end,
          crossAxisAlignment: WrapCrossAlignment.center,
          spacing: 6,
          runSpacing: 6,
          children: actions,
        );
      }
      return Row(
        spacing: 6,
        children: [
          if (landscape)
            Expanded(
              child: Text(
                focus?.title ?? _caption,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: DesktopPalette.heading(18).copyWith(
                  shadows: const [Shadow(blurRadius: 4, color: Colors.black)],
                ),
              ),
            )
          else
            const Spacer(),
          ...actions,
        ],
      );
    },
  );

  Widget _desktopNotices() => DecoratedBox(
    decoration: BoxDecoration(
      color: const Color(0xe4202947),
      borderRadius: BorderRadius.circular(9),
    ),
    child: Padding(
      padding: const EdgeInsets.only(left: 10, right: 4),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          if (_refreshError case final message?)
            _desktopNotice(message, '重试', _refresh),
          if (_dismissed case final track?)
            _desktopNotice('已将《${track.title}》标记为不感兴趣', '撤销', _undoDismissal),
        ],
      ),
    ),
  );

  Widget _desktopNotice(String message, String action, VoidCallback onAction) =>
      Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Flexible(
            child: Text(
              message,
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
              style: const TextStyle(color: ink, fontSize: 13),
            ),
          ),
          TextButton(onPressed: onAction, child: Text(action)),
        ],
      );
}

// Slide in the actual case's plane. The case stays in the wall, so the print
// is revealed only beyond its rim. Level it into a square Hero before push.
class _ExtractedDisc extends StatelessWidget {
  const _ExtractedDisc({
    required this.track,
    required this.motion,
    required this.box,
    required this.plane,
    required this.right,
    required this.landing,
  });

  final Track track;
  final Animation<double> motion;
  final Size box;
  final Matrix4 plane;
  final bool right;
  final Rect landing;

  @override
  Widget build(BuildContext context) {
    final diameter = box.width * .92;
    final scale = diameter / landing.width;
    final print = PlayerHighRefresh.wrap(
      DiscFace(track, borrowPrint: true),
      motion: motion,
    );
    final origin = Matrix4.translationValues(-landing.left, -landing.top, 0)
      ..multiply(plane);
    return Positioned.fromRect(
      rect: landing,
      child: IgnorePointer(
        child: Hero(
          tag: 'case:${track.key}',
          createRectTween: (a, b) => RectTween(begin: a, end: b),
          child: AnimatedBuilder(
            animation: motion,
            child: DiscPlane.flight(
              fromDisc: false,
              progress: 0,
              // Only the retained source sits below Hero's muted TickerMode.
              child: Builder(
                builder: (context) => RotationTransition(
                  turns: DiscRotation.visibleTurns(context),
                  child: print,
                ),
              ),
            ),
            builder: (context, child) {
              final t = motion.value;
              final draw = const Interval(
                0,
                .86,
                curve: Curves.easeInOutCubic,
              ).transform(t);
              final level = const Interval(
                .61,
                1,
                curve: Curves.easeInOut,
              ).transform(t);
              final dx = (box.width + diameter) / 2 * draw;
              final pose = Matrix4.copy(origin)
                ..multiply(
                  Matrix4.translationValues(
                    (box.width - diameter) / 2 + (right ? dx : -dx),
                    (box.height - diameter) / 2,
                    0,
                  ),
                )
                ..multiply(Matrix4.diagonal3Values(scale, scale, 1));
              // Normalise the projective transform before interpolation so
              // the centre doesn't accelerate towards the vanishing point.
              final w = pose.entry(3, 3);
              for (var i = 0; i < 16; i++) {
                pose.storage[i] = ui.lerpDouble(
                  pose.storage[i] / w,
                  i % 5 == 0 ? 1 : 0,
                  level,
                )!;
              }
              final exposed = ((dx - (box.width - diameter) / 2) / diameter)
                  .clamp(0.0, 1.0);
              return Transform(
                transform: pose,
                child: ClipRect(
                  clipper: _CaseRim(exposed, right),
                  child: child,
                ),
              );
            },
          ),
        ),
      ),
    );
  }
}

class _CaseRim extends CustomClipper<Rect> {
  const _CaseRim(this.exposed, this.right);
  final double exposed;
  final bool right;

  @override
  Rect getClip(Size size) => Rect.fromLTWH(
    right ? size.width * (1 - exposed) : 0,
    0,
    size.width * exposed,
    size.height,
  );

  @override
  bool shouldReclip(_CaseRim oldClipper) =>
      oldClipper.exposed != exposed || oldClipper.right != right;
}
