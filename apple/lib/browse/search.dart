part of '../browse.dart';

class _SearchPage extends StatefulWidget {
  const _SearchPage(this.app, {super.key});
  final Pipo app;

  @override
  State<_SearchPage> createState() => _SearchPageState();
}

class _SearchPageState extends State<_SearchPage> {
  Pipo get app => widget.app;
  final _field = TextEditingController();
  final _focus = FocusNode();
  final _scroll = ScrollController();
  final _desktopFieldKey = GlobalKey();
  final _offsets = <String, int>{};
  final _failed = <String>{};
  final _tracks = <String, List<Track>>{};
  List<String> _providers = [];
  String _submitted = '';
  int _request = 0;
  bool _loading = false;
  static const _limit = 50;

  @override
  void didUpdateWidget(covariant _SearchPage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (app.page != PageId.search ||
        _submitted.isEmpty ||
        listEquals(_configuredSources, _providers)) {
      return;
    }
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted &&
          app.page == PageId.search &&
          _submitted.isNotEmpty &&
          !listEquals(_configuredSources, _providers)) {
        _submit();
      }
    });
  }

  @override
  void dispose() {
    _field.dispose();
    _focus.dispose();
    _scroll.dispose();
    super.dispose();
  }

  List<String> get _configuredSources => app.orderedSearchSources;

  List<Track>? _mergedResults;
  List<Track> get _results => _mergedResults ??= _mergeResults();

  List<Track> _mergeResults() {
    var count = 0;
    for (final source in _providers) {
      count = math.max(count, _tracks[source]?.length ?? 0);
    }
    return _uniqueTracks([
      for (var i = 0; i < count; i++)
        for (final source in _providers)
          if (i < (_tracks[source]?.length ?? 0)) _tracks[source]![i],
    ]).toList();
  }

  void _edit(String value) {
    if (_submitted.isEmpty || value.trim() == _submitted) return;
    _request++;
    setState(() {
      _submitted = '';
      _loading = false;
      _tracks.clear();
      _mergedResults = null;
      _failed.clear();
      _offsets.clear();
    });
  }

  void _submit() {
    final query = _field.text.trim();
    if (query.isEmpty) return;
    _focus.unfocus();
    if (_scroll.hasClients) _scroll.jumpTo(0);
    _request++;
    setState(() {
      _submitted = query;
      _loading = false;
      _providers = _configuredSources;
      _tracks.clear();
      _mergedResults = null;
      _failed.clear();
      _offsets
        ..clear()
        ..addEntries(_providers.map((id) => MapEntry(id, 0)));
    });
    unawaited(_load(_providers));
  }

  Future<void> _load(Iterable<String> providers) async {
    final sources = providers.toList();
    if (sources.isEmpty || _loading) return;
    final request = _request;
    final keyword = _submitted;
    setState(() => _loading = true);
    await Future.wait(
      sources.map((source) async {
        final offset = _offsets[source] ?? 0;
        try {
          final page = await app.search(
            keyword,
            provider: source,
            offset: offset,
          );
          if (!mounted || _request != request) return;
          setState(() {
            _tracks[source] = _uniqueTracks([
              ...?_tracks[source],
              ...page,
            ]).toList();
            _mergedResults = null;
            _failed.remove(source);
            if (page.length < _limit) {
              _offsets.remove(source);
            } else {
              _offsets[source] = offset + page.length;
            }
          });
        } catch (_) {
          if (!mounted || _request != request) return;
          setState(() => _failed.add(source));
        }
      }),
    );
    if (mounted && _request == request) setState(() => _loading = false);
  }

  @override
  Widget build(BuildContext context) {
    if (usesDesktopLayout) {
      return _desktopContent(context);
    }
    if (phoneLayout(context)) {
      return ColoredBox(
        color: DesktopPalette.background,
        child: SafeArea(bottom: false, child: _desktopContent(context)),
      );
    }
    return SafeArea(
      bottom: false,
      child: Center(
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 780),
          child: _content(context),
        ),
      ),
    );
  }

  Widget _desktopContent(BuildContext context) => Material(
    color: DesktopPalette.background,
    child: LayoutBuilder(
      builder: (context, constraints) {
        final width = constraints.maxWidth;
        final height = constraints.maxHeight;
        final phone = phoneLayout(context);
        final landscape = phoneLandscape(context);
        final keyboard = landscape && View.of(context).viewInsets.bottom > 0;
        final wide = width >= (landscape ? 480 : 720);
        final short = landscape || ((phone || isPadDevice) && height < 280);
        final inset = landscape
            ? (width * .035).clamp(14.0, 28.0)
            : (width * 84 / 1258).clamp(18.0, 108.0);
        final innerWidth = width - 2 * inset;
        final submitted = _submitted.isNotEmpty;
        final query = _desktopQuery(
          submitted: submitted,
          compact: !wide || phone,
          short: short,
          inlineCancel: keyboard,
          landscape: landscape,
        );
        if (!submitted) {
          final artworkWidth = wide
              ? math.min(width, height * 1258 / 766)
              : width;
          final artworkHeight = artworkWidth * 880 / 1258;
          final artwork = DesktopArtwork(
            DesktopScene.search,
            width: artworkWidth,
            height: artworkHeight,
          );
          final top = landscape && !keyboard
              ? (height * .10).clamp(8.0, 38.0)
              : short
              ? 4.0
              : wide
              ? (height * 203 / 766).clamp(24.0, 242.0)
              : (height * .13).clamp(20.0, 64.0);
          return Stack(
            fit: StackFit.expand,
            children: [
              if (wide && !keyboard)
                Positioned(
                  right: 0,
                  top: math.max(
                    height - artworkHeight,
                    -artworkWidth * 30 / 1258,
                  ),
                  child: IgnorePointer(child: artwork),
                ),
              SingleChildScrollView(
                controller: _scroll,
                keyboardDismissBehavior:
                    ScrollViewKeyboardDismissBehavior.onDrag,
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Padding(
                      padding: EdgeInsets.fromLTRB(inset, top, inset, 16),
                      child: SizedBox(
                        width: landscape && wide && !keyboard
                            ? innerWidth * .5
                            : wide && !keyboard
                            ? math.min(500.0, width * 500 / 1258)
                            : innerWidth,
                        child: query,
                      ),
                    ),
                    if (!wide && !keyboard) artwork,
                  ],
                ),
              ),
            ],
          );
        }
        final top = short ? 4.0 : (height * 67 / 766).clamp(16.0, 90.0);
        if (!wide) {
          return _desktopResultScroll(
            context,
            padding: EdgeInsets.fromLTRB(inset, top, inset, 20),
            beforeResults: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                query,
                const SizedBox(height: 12),
                if (!landscape)
                  Align(
                    alignment: Alignment.centerLeft,
                    child: _desktopResultsArtwork(
                      math.min(innerWidth, (height * .24).clamp(64.0, 155.0)),
                    ),
                  ),
              ],
            ),
          );
        }
        final queryWidth = landscape ? innerWidth * .42 : innerWidth * .39;
        final gap = landscape ? inset : (width * 96 / 1258).clamp(32.0, 112.0);
        return Padding(
          padding: EdgeInsets.fromLTRB(inset, top, inset, 0),
          child: Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              SizedBox(
                width: queryWidth,
                child: SingleChildScrollView(
                  primary: false,
                  keyboardDismissBehavior: phone || isPadDevice
                      ? ScrollViewKeyboardDismissBehavior.onDrag
                      : ScrollViewKeyboardDismissBehavior.manual,
                  padding: EdgeInsets.only(top: short ? 0 : 21, bottom: 20),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      query,
                      if (!keyboard) ...[
                        SizedBox(height: landscape ? 12 : 48),
                        _desktopResultsArtwork(
                          math.min(
                            queryWidth,
                            landscape ? height * .49 : 425.0,
                          ),
                        ),
                      ],
                    ],
                  ),
                ),
              ),
              SizedBox(width: gap),
              Expanded(
                child: _desktopResultScroll(
                  context,
                  padding: const EdgeInsets.only(bottom: 20),
                ),
              ),
            ],
          ),
        );
      },
    ),
  );

  Widget _desktopQuery({
    required bool submitted,
    required bool compact,
    required bool short,
    required bool inlineCancel,
    required bool landscape,
  }) {
    final sources = _configuredSources;
    final phone = phoneLayout(context);
    final cancel = TextButton(
      onPressed: () {
        _focus.unfocus();
        app.back();
      },
      style: TextButton.styleFrom(foregroundColor: DesktopPalette.muted),
      child: const Text('取消'),
    );
    final title = Text(
      '搜索',
      style: DesktopPalette.heading(
        short ? 28 : (compact ? 42 : (submitted ? 47 : 62)),
      ).copyWith(height: 1.14, letterSpacing: 2),
    );
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        if (phone && !inlineCancel)
          Row(
            mainAxisAlignment: MainAxisAlignment.spaceBetween,
            children: [
              Flexible(child: title),
              cancel,
            ],
          )
        else if (!phone)
          title,
        if (!inlineCancel)
          SizedBox(height: short ? 4 : (compact ? 16 : (submitted ? 25 : 33))),
        Container(
          constraints: BoxConstraints(minHeight: short ? 50 : 68),
          padding: EdgeInsets.only(bottom: short ? 2 : 13),
          decoration: const BoxDecoration(
            border: Border(bottom: BorderSide(color: Color(0xff8a93b1))),
          ),
          child: ValueListenableBuilder<TextEditingValue>(
            valueListenable: _field,
            builder: (_, value, _) => Row(
              children: [
                Expanded(
                  child: TextField(
                    key: _desktopFieldKey,
                    controller: _field,
                    focusNode: _focus,
                    autofocus: true,
                    onChanged: _edit,
                    onSubmitted: (_) => _submit(),
                    cursorColor: DesktopPalette.gold,
                    textInputAction: TextInputAction.search,
                    style: TextStyle(
                      color: DesktopPalette.paper,
                      fontSize: landscape
                          ? 17
                          : compact
                          ? 21
                          : (submitted ? 29 : 25),
                    ),
                    decoration: const InputDecoration(
                      isDense: true,
                      contentPadding: EdgeInsets.symmetric(vertical: 10),
                      border: InputBorder.none,
                      hintText: '搜索歌曲、歌手',
                      hintStyle: TextStyle(color: DesktopPalette.muted),
                    ),
                  ),
                ),
                if (value.text.isNotEmpty)
                  IconButton(
                    tooltip: '清除',
                    icon: const Icon(
                      Icons.close_rounded,
                      color: DesktopPalette.muted,
                      size: 20,
                    ),
                    onPressed: () {
                      _field.clear();
                      _edit('');
                      if (phone) _focus.requestFocus();
                    },
                  ),
                if (landscape && submitted)
                  IconButton.filled(
                    tooltip: '搜索',
                    onPressed: value.text.trim().isEmpty ? null : _submit,
                    style: IconButton.styleFrom(
                      foregroundColor: DesktopPalette.background,
                      backgroundColor: DesktopPalette.paper,
                    ),
                    icon: const Icon(Icons.search_rounded, size: 18),
                  )
                else ...[
                  const SizedBox(width: 8),
                  FilledButton.icon(
                    onPressed: value.text.trim().isEmpty ? null : _submit,
                    style: FilledButton.styleFrom(
                      foregroundColor: DesktopPalette.background,
                      backgroundColor: DesktopPalette.paper,
                      disabledForegroundColor: DesktopPalette.background,
                      disabledBackgroundColor: DesktopPalette.paper,
                      minimumSize: const Size(95, 41),
                      padding: const EdgeInsets.symmetric(horizontal: 16),
                      visualDensity: VisualDensity.standard,
                      tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                      textStyle: const TextStyle(
                        fontSize: 15,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                    icon: const Icon(Icons.search_rounded, size: 18),
                    label: const Text('搜索'),
                  ),
                ],
                if (inlineCancel && !submitted) cancel,
              ],
            ),
          ),
        ),
        if (sources.isNotEmpty) ...[
          SizedBox(height: landscape ? 8 : 15),
          Text(
            '搜索范围：${sources.map(_sourceName).join('、')}',
            style: const TextStyle(color: DesktopPalette.muted, fontSize: 13),
          ),
        ],
        if (inlineCancel && submitted)
          Align(alignment: Alignment.centerRight, child: cancel),
        if (!submitted) ...[
          SizedBox(
            height: landscape
                ? 8
                : compact
                ? 22
                : 31,
          ),
          TextButton(
            onPressed: () {
              _focus.unfocus();
              app.go(PageId.chat);
            },
            style: TextButton.styleFrom(
              foregroundColor: DesktopPalette.paper,
              padding: const EdgeInsets.only(right: 8),
            ),
            child: const Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                Icon(
                  Icons.auto_awesome_rounded,
                  color: DesktopPalette.gold,
                  size: 17,
                ),
                SizedBox(width: 10),
                Flexible(
                  child: Text(
                    '不知道听什么？让 Pipo 帮你选',
                    style: TextStyle(fontSize: 15),
                  ),
                ),
                SizedBox(width: 6),
                Icon(Icons.chevron_right_rounded, size: 15),
              ],
            ),
          ),
        ],
      ],
    );
  }

  Widget _desktopResultsArtwork(double width) {
    // Place the illustrated porthole in the left column using its bounds in
    // the SVG viewBox. The rest of the source artboard is transparent.
    final scale = width / 425;
    final artworkWidth = 1258 * scale;
    final artworkHeight = 880 * scale;
    return SizedBox(
      width: width,
      height: 383 * scale,
      child: ClipRect(
        child: OverflowBox(
          alignment: Alignment.topLeft,
          minWidth: artworkWidth,
          maxWidth: artworkWidth,
          minHeight: artworkHeight,
          maxHeight: artworkHeight,
          child: Transform.translate(
            offset: Offset(-84 * scale, -344 * scale),
            child: const DesktopArtwork(DesktopScene.results),
          ),
        ),
      ),
    );
  }

  Widget _desktopResultScroll(
    BuildContext context, {
    required EdgeInsets padding,
    Widget? beforeResults,
  }) {
    final results = _results;
    final landscape = phoneLandscape(context);
    final more = _offsets.keys.where((id) => !_failed.contains(id)).toList();
    final hasError = _failed.isNotEmpty;
    return CustomScrollView(
      controller: _scroll,
      keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
      slivers: [
        SliverPadding(
          padding: padding,
          sliver: SliverMainAxisGroup(
            slivers: [
              if (beforeResults != null)
                SliverToBoxAdapter(child: beforeResults),
              if (results.isNotEmpty) ...[
                SliverToBoxAdapter(
                  child: Container(
                    constraints: BoxConstraints(minHeight: landscape ? 48 : 63),
                    decoration: const BoxDecoration(
                      border: Border(
                        bottom: BorderSide(color: Color(0x56ffffff)),
                      ),
                    ),
                    child: Row(
                      children: [
                        Expanded(
                          child: Text(
                            '歌曲',
                            style: DesktopPalette.heading(landscape ? 21 : 28),
                          ),
                        ),
                        TextButton.icon(
                          onPressed: () => _play(app, results),
                          style: TextButton.styleFrom(
                            foregroundColor: DesktopPalette.gold,
                            padding: const EdgeInsets.only(left: 8),
                          ),
                          icon: const Icon(Icons.play_arrow_rounded, size: 18),
                          label: const Text('播放全部'),
                        ),
                      ],
                    ),
                  ),
                ),
                SliverList.builder(
                  itemCount: results.length,
                  itemBuilder: (_, index) =>
                      _desktopTrack(context, results[index], index, landscape),
                ),
              ],
              SliverToBoxAdapter(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    if (_loading) _desktopNotice('正在搜索…'),
                    if (!_loading && _providers.isEmpty)
                      _desktopNotice('未启用搜索来源')
                    else if (!_loading &&
                        more.isEmpty &&
                        !hasError &&
                        results.isEmpty)
                      _desktopNotice('没有找到相关歌曲，换个关键词试试'),
                    if (!_loading && hasError) ...[
                      _desktopNotice(
                        '${_failed.map(_sourceName).join('、')} 搜索失败',
                      ),
                      TextButton(
                        onPressed: () => _load(_failed),
                        style: TextButton.styleFrom(
                          foregroundColor: DesktopPalette.gold,
                        ),
                        child: const Text('重试'),
                      ),
                    ],
                    if (!_loading && more.isNotEmpty)
                      TextButton(
                        onPressed: () => _load(more),
                        style: TextButton.styleFrom(
                          foregroundColor: DesktopPalette.gold,
                        ),
                        child: const Text('加载更多'),
                      ),
                  ],
                ),
              ),
            ],
          ),
        ),
      ],
    );
  }

  Widget _desktopTrack(
    BuildContext context,
    Track track,
    int index,
    bool landscape,
  ) {
    final color = app.current?.key == track.key
        ? DesktopPalette.gold
        : DesktopPalette.paper;
    void showActions() => _trackActions(context, app, track);

    return DecoratedBox(
      key: ValueKey(track.key),
      decoration: const BoxDecoration(
        border: Border(bottom: BorderSide(color: DesktopPalette.line)),
      ),
      child: InkWell(
        onTap: () => _play(app, [track]),
        onLongPress: showActions,
        onSecondaryTap: showActions,
        child: ConstrainedBox(
          constraints: BoxConstraints(minHeight: landscape ? 64 : 84),
          child: Row(
            children: [
              SizedBox(
                width: landscape ? 26 : 38,
                child: ExcludeSemantics(
                  child: Text(
                    (index + 1).toString().padLeft(2, '0'),
                    style: TextStyle(
                      color: color.withValues(alpha: .64),
                      fontSize: 12,
                      fontFeatures: const [ui.FontFeature.tabularFigures()],
                    ),
                  ),
                ),
              ),
              _artwork(track.cover, size: landscape ? 40 : 51, radius: 5),
              Expanded(
                child: Padding(
                  padding: EdgeInsets.only(
                    left: landscape ? 10 : 17,
                    top: landscape ? 7 : 10,
                    bottom: landscape ? 7 : 10,
                  ),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        track.title,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(
                          color: color,
                          fontSize: 16,
                          fontWeight: FontWeight.w500,
                        ),
                      ),
                      const SizedBox(height: 6),
                      Text(
                        [
                          _sourceName(track.provider),
                          if (track.artist.isNotEmpty) track.artist,
                        ].join(' · '),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(
                          color: DesktopPalette.muted,
                          fontSize: 13,
                        ),
                      ),
                    ],
                  ),
                ),
              ),
              IconButton(
                tooltip: '${track.title}的歌曲操作',
                onPressed: showActions,
                icon: const Icon(
                  Icons.more_horiz_rounded,
                  color: DesktopPalette.muted,
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }

  Widget _desktopNotice(String text) => Padding(
    padding: const EdgeInsets.symmetric(vertical: 12),
    child: Text(
      text,
      style: const TextStyle(color: DesktopPalette.muted, fontSize: 14),
    ),
  );

  Widget _content(BuildContext context) {
    final results = _results;
    final more = _offsets.keys.where((id) => !_failed.contains(id)).toList();
    final hasError = _failed.isNotEmpty;
    final field = _SearchField(
      controller: _field,
      focus: _focus,
      hint: '搜索歌曲、歌手',
      autofocus: true,
      onChanged: _edit,
      onSubmit: _submit,
    );
    return CustomScrollView(
      controller: _scroll,
      keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
      slivers: [
        SliverPadding(
          padding: const EdgeInsets.symmetric(horizontal: 22),
          sliver: SliverToBoxAdapter(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                _Brand(app, onSearch: _focus.requestFocus),
                Row(
                  children: [
                    Expanded(
                      child: Text(
                        phoneLayout(context) ? '搜索' : '资料库',
                        style: _heading(36),
                      ),
                    ),
                    TextButton(
                      style: TextButton.styleFrom(foregroundColor: muted),
                      onPressed: app.back,
                      child: const Text('取消'),
                    ),
                  ],
                ),
                const SizedBox(height: 14),
                field,
                if (_loading && results.isEmpty) const _Notice('正在搜索…'),
                if (_submitted.isEmpty) ...[
                  TextButton(
                    onPressed: () {
                      _focus.unfocus();
                      app.go(PageId.chat);
                    },
                    style: TextButton.styleFrom(foregroundColor: muted),
                    child: const Text(
                      '不知道听什么？让 Pipo 帮你选',
                      style: TextStyle(fontSize: 13),
                    ),
                  ),
                ] else if (!_loading && _providers.isEmpty)
                  const _Notice('未启用搜索来源')
                else if (!_loading &&
                    more.isEmpty &&
                    !hasError &&
                    results.isEmpty) ...[
                  const _Notice('没有找到相关歌曲，换个关键词试试'),
                  const _EmptyArtwork('search'),
                ],
                if (results.isNotEmpty)
                  Row(
                    children: [
                      const Expanded(
                        child: Text('歌曲', style: TextStyle(color: muted)),
                      ),
                      TextButton(
                        onPressed: () => _play(app, results),
                        style: TextButton.styleFrom(foregroundColor: ink),
                        child: const Text('播放全部'),
                      ),
                    ],
                  ),
              ],
            ),
          ),
        ),
        SliverPadding(
          padding: const EdgeInsets.symmetric(horizontal: 22),
          sliver: SliverList.builder(
            itemCount: results.length,
            itemBuilder: (_, index) {
              final track = results[index];
              return _TrackRow(
                track,
                key: ValueKey(track.key),
                sourceLabel: true,
                onPlay: () => _play(app, [track]),
                onMore: () => _trackActions(context, app, track),
              );
            },
          ),
        ),
        SliverPadding(
          padding: const EdgeInsets.fromLTRB(22, 0, 22, 20),
          sliver: SliverToBoxAdapter(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                if (_loading && results.isNotEmpty) const _Notice('正在搜索…'),
                if (!_loading && hasError)
                  _Notice(
                    '${_failed.map(_sourceName).join('、')} 搜索失败',
                    action: '重试',
                    onAction: () => _load(_failed),
                  ),
                if (!_loading && more.isNotEmpty)
                  TextButton(
                    onPressed: () => _load(more),
                    style: TextButton.styleFrom(foregroundColor: ink),
                    child: const Text('加载更多'),
                  ),
              ],
            ),
          ),
        ),
      ],
    );
  }
}

class _SearchField extends StatelessWidget {
  const _SearchField({
    required this.controller,
    required this.hint,
    this.focus,
    this.autofocus = false,
    this.onChanged,
    this.onSubmit,
    this.desktop = false,
  });
  final TextEditingController controller;
  final FocusNode? focus;
  final String hint;
  final bool autofocus;
  final ValueChanged<String>? onChanged;
  final VoidCallback? onSubmit;
  final bool desktop;

  @override
  Widget build(BuildContext context) => ValueListenableBuilder(
    valueListenable: controller,
    builder: (_, value, _) => TextField(
      controller: controller,
      focusNode: focus,
      autofocus: autofocus,
      onChanged: onChanged,
      onSubmitted: (_) => onSubmit?.call(),
      textInputAction: TextInputAction.search,
      cursorColor: desktop ? DesktopPalette.gold : null,
      style: TextStyle(color: desktop ? DesktopPalette.paper : ink),
      decoration: InputDecoration(
        isDense: true,
        filled: true,
        fillColor: desktop ? DesktopPalette.rail : const Color(0xff171f29),
        hintText: hint,
        hintStyle: TextStyle(
          color: desktop ? DesktopPalette.muted : muted,
          fontSize: 15,
        ),
        prefixIcon: desktop
            ? const Icon(
                Icons.search_rounded,
                color: DesktopPalette.muted,
                size: 21,
              )
            : IconButton(
                onPressed: onSubmit,
                tooltip: '搜索',
                icon: const Icon(Icons.search_rounded, color: muted, size: 21),
              ),
        suffixIcon: value.text.isEmpty
            ? null
            : IconButton(
                tooltip: '清除',
                icon: Icon(
                  Icons.close_rounded,
                  color: desktop ? DesktopPalette.muted : muted,
                  size: 18,
                ),
                onPressed: () {
                  controller.clear();
                  onChanged?.call('');
                },
              ),
        border: OutlineInputBorder(
          borderRadius: BorderRadius.circular(desktop ? 10 : 14),
          borderSide: desktop
              ? const BorderSide(color: DesktopPalette.line)
              : BorderSide.none,
        ),
        enabledBorder: desktop
            ? OutlineInputBorder(
                borderRadius: BorderRadius.circular(10),
                borderSide: const BorderSide(color: DesktopPalette.line),
              )
            : null,
        focusedBorder: desktop
            ? OutlineInputBorder(
                borderRadius: BorderRadius.circular(10),
                borderSide: const BorderSide(color: DesktopPalette.gold),
              )
            : null,
      ),
    ),
  );
}
