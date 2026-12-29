part of '../browse.dart';

const _desktopGenreColors = [
  DesktopPalette.orange,
  DesktopPalette.gold,
  DesktopPalette.blue,
];

class _DesktopTastePage extends StatelessWidget {
  const _DesktopTastePage({
    required this.profile,
    required this.genres,
    required this.artists,
    required this.preferences,
    required this.recent,
    required this.historyCount,
    required this.libraryArtists,
    required this.libraryCount,
  });

  final Map<dynamic, dynamic> profile;
  final List<Json> genres;
  final List<Json> artists;
  final List<Widget> preferences;
  final List<String> recent;
  final int historyCount;
  final List<String> libraryArtists;
  final int libraryCount;

  @override
  Widget build(BuildContext context) => ColoredBox(
    color: DesktopPalette.background,
    child: SingleChildScrollView(
      child: Align(
        alignment: Alignment.topCenter,
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 1440),
          child: LayoutBuilder(
            builder: (context, size) {
              final width = size.maxWidth;
              final landscape = phoneLandscape(context);
              final gutter = landscape
                  ? (width * .04).clamp(16.0, 32.0)
                  : (width * 85 / 1258).clamp(20.0, 96.0).toDouble();
              final split =
                  width >= (landscape ? 550 : 940) &&
                  MediaQuery.textScalerOf(context).scale(10) <= 13;
              final gap = landscape
                  ? gutter
                  : (width * 72 / 1258).clamp(36.0, 80.0).toDouble();
              return Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  _hero(width, gutter, landscape: landscape),
                  Padding(
                    padding: EdgeInsets.fromLTRB(gutter, 0, gutter, 42),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        if (genres.isNotEmpty || artists.isNotEmpty) ...[
                          _columns(
                            split,
                            gap,
                            genres.isEmpty ? null : _genres(),
                            artists.isEmpty ? null : _artists(),
                          ),
                          SizedBox(height: landscape ? 28 : 50),
                        ],
                        _columns(split, gap, _preferences(), _activity()),
                        SizedBox(height: landscape ? 28 : 50),
                        const _DesktopTasteText(
                          'Pipo 会优先满足你当下的点歌要求，再参考以上偏好选歌',
                          size: 12,
                          align: TextAlign.center,
                        ),
                      ],
                    ),
                  ),
                ],
              );
            },
          ),
        ),
      ),
    ),
  );

  Widget _hero(double width, double gutter, {required bool landscape}) {
    final rawSummary = profile['summary'];
    final summary = rawSummary is String ? rawSummary.trim() : '';
    final rawMoods = profile['moods'];
    final moods = rawMoods is List
        ? rawMoods.whereType<String>()
        : const <String>[];
    final scale = width / DesktopScene.taste.width;
    final artHeight = DesktopScene.taste.height * scale;
    final wide = width >= (landscape ? 460 : 800);
    const artwork = ExcludeSemantics(
      child: DesktopArtwork(
        DesktopScene.taste,
        fit: BoxFit.contain,
        alignment: Alignment.center,
      ),
    );
    final copy = Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        const Row(
          spacing: 10,
          children: [
            SizedBox(
              width: 19,
              height: 2,
              child: ColoredBox(color: DesktopPalette.gold),
            ),
            Expanded(
              child: _DesktopTasteText(
                '你的口味画像',
                size: 15,
                color: DesktopPalette.paper,
              ),
            ),
          ],
        ),
        SizedBox(height: landscape ? 9 : 18),
        Semantics(
          header: true,
          child: Text(
            summary.isEmpty ? '暂无口味画像' : summary,
            style: DesktopPalette.heading(
              (width * 49 / 1258)
                  .clamp(landscape ? 23.0 : 28.0, 49.0)
                  .toDouble(),
            ).copyWith(height: 1.29, letterSpacing: .65),
          ),
        ),
        SizedBox(height: landscape ? 10 : 19),
        const _DesktopTasteText('根据你的对话、喜欢的歌曲和播放记录持续更新', size: 15),
        if (moods.isNotEmpty) ...[
          SizedBox(height: landscape ? 12 : 23),
          _chips(moods),
        ],
        SizedBox(height: landscape ? 8 : 14),
        _DesktopTasteText(
          profile.isEmpty ? '你的偏好和最近的播放记录可在下方查看' : _tasteBasis(profile),
        ),
      ],
    );

    if (!wide) {
      return Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Padding(
            padding: EdgeInsets.fromLTRB(gutter, 28, gutter, 0),
            child: copy,
          ),
          SizedBox(height: artHeight, child: artwork),
        ],
      );
    }

    return Stack(
      children: [
        Positioned(
          left: 0,
          right: 0,
          top: landscape ? 0 : null,
          bottom: landscape ? null : -34 * scale,
          height: artHeight,
          child: artwork,
        ),
        ConstrainedBox(
          constraints: BoxConstraints(minHeight: artHeight - 58 * scale),
          child: Padding(
            padding: EdgeInsets.only(
              left: gutter,
              top: landscape ? 16 : width * 57 / 1258,
              bottom: landscape ? 20 : 36,
            ),
            child: SizedBox(
              width: width * (landscape ? .50 : .44) - gutter,
              child: copy,
            ),
          ),
        ),
      ],
    );
  }

  Widget _columns(bool split, double gap, Widget? left, Widget? right) {
    if (left == null) return right!;
    if (right == null) return left;
    if (!split) {
      return Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        spacing: 32,
        children: [left, right],
      );
    }
    return Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      spacing: gap,
      children: [
        Expanded(flex: 131, child: left),
        Expanded(flex: 100, child: right),
      ],
    );
  }

  Widget _genres() => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      _sectionTitle('流派倾向', note: '倾向强度'),
      LayoutBuilder(
        builder: (_, size) {
          final inline = size.maxWidth >= 370;
          final diameter = math.min(
            size.maxWidth,
            inline && size.maxWidth < 490 ? 166.0 : 208.0,
          );
          final leading = genres.take(_desktopGenreColors.length).toList();
          final record = ExcludeSemantics(
            child: CustomPaint(
              size: Size.square(diameter),
              painter: _GenreRecord([
                for (final genre in leading) _strength(genre['weight']),
              ], desktop: true),
            ),
          );
          final legend = Column(
            children: [
              for (var i = 0; i < leading.length; i++) ...[
                if (i > 0) const Divider(color: DesktopPalette.line, height: 1),
                _genreRow(leading[i], color: _desktopGenreColors[i]),
              ],
            ],
          );
          return Padding(
            padding: const EdgeInsets.only(top: 8),
            child: inline
                ? Row(
                    spacing: size.maxWidth < 490 ? 22 : 42,
                    children: [
                      record,
                      Expanded(child: legend),
                    ],
                  )
                : Column(spacing: 12, children: [record, legend]),
          );
        },
      ),
      for (final genre in genres.skip(_desktopGenreColors.length)) ...[
        const Divider(color: DesktopPalette.line, height: 1),
        _genreRow(genre),
      ],
    ],
  );

  Widget _genreRow(Json genre, {Color? color}) {
    final rawExamples = genre['examples'];
    final examples = rawExamples is List
        ? rawExamples.whereType<String>().join(' · ')
        : '';
    return _dataRow(
      leading: color == null
          ? null
          : Padding(
              padding: const EdgeInsets.only(top: 7),
              child: DecoratedBox(
                decoration: BoxDecoration(color: color, shape: BoxShape.circle),
                child: const SizedBox.square(dimension: 9),
              ),
            ),
      label: genre['tag'] as String,
      detail: examples,
      value: _strength(genre['weight']),
      minHeight: 76,
      inlineLeading: false,
    );
  }

  Widget _artists() => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      _sectionTitle('常听歌手'),
      for (var index = 0; index < artists.length; index++) ...[
        if (index > 0) const Divider(color: DesktopPalette.line, height: 1),
        _dataRow(
          leading: Text(
            (index + 1).toString().padLeft(2, '0'),
            style: const TextStyle(
              color: DesktopPalette.muted,
              fontFamily: 'Baskerville',
              fontStyle: FontStyle.italic,
              fontSize: 20,
            ),
          ),
          label: artists[index]['name'] as String,
          value: _strength(artists[index]['affinity']),
          measure: '匹配度',
          minHeight: 80,
        ),
      ],
    ],
  );

  Widget _dataRow({
    Widget? leading,
    required String label,
    String detail = '',
    String? measure,
    required double value,
    required double minHeight,
    bool inlineLeading = true,
  }) => ConstrainedBox(
    constraints: BoxConstraints(minHeight: minHeight),
    child: Padding(
      padding: const EdgeInsets.symmetric(vertical: 12),
      child: LayoutBuilder(
        builder: (_, size) => Row(
          spacing: 12,
          children: [
            Expanded(
              child: Row(
                crossAxisAlignment: inlineLeading
                    ? CrossAxisAlignment.center
                    : CrossAxisAlignment.start,
                spacing: inlineLeading ? 24 : 11,
                children: [
                  ?leading,
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      spacing: 4,
                      children: [
                        _DesktopTasteText(
                          label,
                          color: DesktopPalette.paper,
                          size: inlineLeading ? 19 : 17,
                          weight: FontWeight.w500,
                        ),
                        if (detail.isNotEmpty)
                          _DesktopTasteText(detail, size: 12),
                      ],
                    ),
                  ),
                ],
              ),
            ),
            ConstrainedBox(
              constraints: BoxConstraints(maxWidth: size.maxWidth * .42),
              child: Wrap(
                alignment: WrapAlignment.end,
                crossAxisAlignment: WrapCrossAlignment.center,
                spacing: 14,
                children: [
                  if (measure != null) _DesktopTasteText(measure, size: 12),
                  Text.rich(
                    TextSpan(
                      text: '${(value * 100).toInt()}',
                      children: const [
                        TextSpan(text: '%', style: TextStyle(fontSize: 16)),
                      ],
                    ),
                    style: const TextStyle(
                      color: DesktopPalette.paper,
                      fontSize: 33,
                      height: 1,
                      fontFamily: 'Baskerville',
                      fontFeatures: [
                        ui.FontFeature.tabularFigures(),
                        ui.FontFeature.liningFigures(),
                      ],
                    ),
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
    ),
  );

  Widget _preferences() => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      _sectionTitle('你的偏好'),
      if (preferences.isEmpty)
        const Padding(
          padding: EdgeInsets.only(top: 18),
          child: _DesktopTasteText(
            '还没有记录偏好。可以聊聊你喜欢的歌手或听感，比如“工作时更喜欢简单编曲”；单次点歌不会被记为偏好。',
            size: 14,
          ),
        ),
      for (final preference in preferences) ...[
        ConstrainedBox(
          constraints: const BoxConstraints(minHeight: 82),
          child: Align(alignment: Alignment.centerLeft, child: preference),
        ),
        const Divider(color: DesktopPalette.line, height: 1),
      ],
    ],
  );

  Widget _activity() => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      _sectionTitle(
        '最近在听',
        note: recent.isEmpty ? null : '基于最近播放的 $historyCount 首歌曲',
      ),
      const SizedBox(height: 22),
      _DesktopTasteText(
        recent.isEmpty ? '多听一些歌后，这里会显示你最近的倾向' : '最近常听：${recent.join('、')}',
        size: 16,
        color: DesktopPalette.paper,
      ),
      if (libraryCount > 0) ...[
        const SizedBox(height: 36),
        _sectionTitle('资料库中的歌手', note: '统计自资料库中的 $libraryCount 首歌曲'),
        const SizedBox(height: 22),
        _chips(libraryArtists, large: true),
      ],
    ],
  );

  Widget _sectionTitle(String title, {String? note}) => Container(
    constraints: const BoxConstraints(minHeight: 60),
    alignment: Alignment.centerLeft,
    decoration: const BoxDecoration(
      border: Border(bottom: BorderSide(color: DesktopPalette.line)),
    ),
    padding: const EdgeInsets.symmetric(vertical: 8),
    child: SizedBox(
      width: double.infinity,
      child: Wrap(
        alignment: WrapAlignment.spaceBetween,
        crossAxisAlignment: WrapCrossAlignment.center,
        spacing: 12,
        runSpacing: 2,
        children: [
          Semantics(
            header: true,
            child: Text(title, style: DesktopPalette.heading(26)),
          ),
          if (note != null) _DesktopTasteText(note),
        ],
      ),
    ),
  );

  Widget _chips(Iterable<String> items, {bool large = false}) => Wrap(
    spacing: large ? 10 : 9,
    runSpacing: large ? 12 : 8,
    children: [
      for (final item in items)
        Container(
          decoration: BoxDecoration(
            color: DesktopPalette.panel,
            border: Border.all(color: const Color(0xff4e5a87)),
            borderRadius: BorderRadius.circular(100),
          ),
          padding: EdgeInsets.symmetric(
            horizontal: 15,
            vertical: large ? 8 : 6,
          ),
          child: Text(
            item,
            style: TextStyle(
              color: const Color(0xffffeecf),
              fontSize: large ? 14 : 13,
              height: 1.2,
            ),
          ),
        ),
    ],
  );
}

class _DesktopTasteText extends StatelessWidget {
  const _DesktopTasteText(
    this.text, {
    this.size = 13,
    this.color = DesktopPalette.muted,
    this.align,
    this.weight,
  });

  final String text;
  final double size;
  final Color color;
  final TextAlign? align;
  final FontWeight? weight;

  @override
  Widget build(BuildContext context) => Text(
    text,
    textAlign: align,
    style: TextStyle(
      color: color,
      fontSize: size,
      height: 1.45,
      fontWeight: weight,
    ),
  );
}
