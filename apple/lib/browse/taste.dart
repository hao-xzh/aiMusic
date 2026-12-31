part of '../browse.dart';

const _tasteBg = Color(0xff080f12);
const _tasteMuted = Color(0xff94a4aa);
const _tasteRule = Color(0x1affffff);
const _genreColors = [mint, Color(0xffd4b77a), Color(0xff9bb7cf)];

List<Json> _tasteRows(Object? raw) => raw is List
    ? raw.whereType<Map>().map((row) => Map<String, dynamic>.from(row)).toList()
    : [];

String _tasteBasis(Map<dynamic, dynamic> profile) {
  final count = profile['analysisKind'] == 'local'
      ? profile['totalTrackCount']
      : profile['sampledTrackCount'];
  return '基于 ${profile['sourcePlaylistCount'] ?? 0} 个歌单中的 ${count ?? 0} 首歌曲';
}

double _strength(Object? value) =>
    value is num && value.isFinite ? value.clamp(0, 1).toDouble() : 0;

List<(String, int)> _artistCounts(Iterable<Track> tracks) {
  final counts = <String, int>{};
  for (final track in tracks) {
    for (final artist
        in track.artist.split(RegExp(r'[,、，]')).map((s) => s.trim()).toSet()) {
      if (artist.isNotEmpty) {
        counts.update(artist, (value) => value + 1, ifAbsent: () => 1);
      }
    }
  }
  return counts.entries.map((e) => (e.key, e.value)).toList()..sort((a, b) {
    final count = b.$2.compareTo(a.$2);
    return count == 0 ? a.$1.compareTo(b.$1) : count;
  });
}

List<Json> _observedGenres(List<Track> songs) {
  final counts = <String, int>{};
  final examples = <String, Set<String>>{};
  for (final track in songs) {
    final genres = track.extra['genres'] ?? track.extra['genre'];
    final tags = genres is List
        ? genres.whereType<String>()
        : genres is String
        ? [genres]
        : const <String>[];
    for (final tag
        in tags
            .map((genre) => genre.trim())
            .where((genre) => genre.isNotEmpty)
            .toSet()) {
      counts.update(tag, (n) => n + 1, ifAbsent: () => 1);
      if (track.artist.isNotEmpty) (examples[tag] ??= {}).add(track.artist);
    }
  }
  final sorted = counts.entries.toList()
    ..sort((a, b) => b.value.compareTo(a.value));
  return [
    for (final genre in sorted.take(8))
      {
        'tag': genre.key,
        'weight': genre.value / songs.length,
        'examples': examples[genre.key]?.take(3).toList() ?? const [],
      },
  ];
}

class _TastePage extends StatelessWidget {
  const _TastePage(this.app, {super.key});
  final Pipo app;

  @override
  Widget build(BuildContext context) {
    final raw = app.settings['tasteProfile'];
    final profile = raw is Map ? raw : const {};
    final genres =
        _tasteRows(
          profile['genres'],
        ).where((item) => item['tag'] is String).toList()..sort(
          (a, b) => _strength(b['weight']).compareTo(_strength(a['weight'])),
        );
    final artists =
        _tasteRows(
          profile['topArtists'],
        ).where((item) => item['name'] is String).toList()..sort(
          (a, b) =>
              _strength(b['affinity']).compareTo(_strength(a['affinity'])),
        );
    final preferences = _tasteRows(app.settings['tastePreferences']);
    final history = app.history.take(60).toList();
    final recentArtists = _artistCounts(history);
    final recent = recentArtists.take(4).map((e) => e.$1).toList();
    final library = app.library;
    final displayGenres = genres.isNotEmpty
        ? genres
        : _observedGenres(
            _uniqueTracks([...history, ...library]).take(300).toList(),
          );
    final displayArtists = artists.isNotEmpty
        ? artists
        : [
            for (final (name, count)
                in recentArtists.take(9).where((artist) => artist.$2 >= 2))
              {'name': name, 'affinity': count / history.length},
          ];
    final libraryArtists = _artistCounts(
      library,
    ).take(8).map((e) => e.$1).toList();
    final tasteArtists = libraryArtists.isNotEmpty ? libraryArtists : recent;
    final phone = phoneLayout(context);
    if (usesDesktopLayout || phone) {
      final page = _DesktopTastePage(
        profile: profile,
        genres: displayGenres,
        artists: displayArtists,
        preferences: [
          for (final row in preferences.reversed)
            _preference(row, desktop: true),
        ],
        recent: recent,
        historyCount: history.length,
        libraryArtists: tasteArtists,
        libraryCount: library.length,
      );
      return phone
          ? ColoredBox(
              color: DesktopPalette.background,
              child: SafeArea(bottom: false, child: page),
            )
          : page;
    }
    return ColoredBox(
      color: _tasteBg,
      child: SingleChildScrollView(
        child: Column(
          children: [
            _hero(context, profile),
            _wrap(
              Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  if (displayGenres.isNotEmpty) ...[
                    _GenreProfile(displayGenres),
                    const SizedBox(height: 28),
                  ],
                  if (displayArtists.isNotEmpty) ...[
                    _tasteTitle('常听歌手'),
                    _ArtistGrid(displayArtists),
                    const SizedBox(height: 28),
                  ],
                  _tasteTitle('你的偏好'),
                  if (preferences.isEmpty) ...[
                    const _EmptyArtwork('taste', size: 96),
                    const SizedBox(height: 8),
                    const _TasteText(
                      '还没有记录偏好。可以聊聊你喜欢的歌手或听感，比如“工作时更喜欢简单编曲”；单次点歌不会被记为偏好。',
                    ),
                  ],
                  for (
                    var index = preferences.length - 1;
                    index >= 0;
                    index--
                  ) ...[
                    if (index < preferences.length - 1)
                      const Divider(color: _tasteRule, height: 1),
                    _preference(preferences[index]),
                  ],
                  const SizedBox(height: 24),
                  _tasteTitle('最近在听'),
                  if (recent.isEmpty)
                    const _TasteText('多听一些歌后，这里会显示你最近的倾向')
                  else ...[
                    _TasteText('最近常听：${recent.join('、')}'),
                    const SizedBox(height: 8),
                    _TasteText('基于最近播放的 ${history.length} 首歌曲', size: 12),
                  ],
                  if (library.isNotEmpty) ...[
                    const SizedBox(height: 24),
                    _tasteTitle('资料库中的歌手'),
                    _TasteText('统计自资料库中的 ${library.length} 首歌曲', size: 12),
                    const SizedBox(height: 12),
                    _TasteChips(tasteArtists),
                  ],
                  const SizedBox(height: 24),
                  const _TasteText('Pipo 会优先满足你当下的点歌要求，再参考以上偏好选歌', size: 12),
                  const SizedBox(height: 28),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _hero(BuildContext context, Map<dynamic, dynamic> profile) {
    final title = (profile['summary'] as String?)?.trim();
    final summary = title?.isNotEmpty == true ? title! : '暂无口味画像';
    final compact = summary.length > 28;
    final moods = profile['moods'] is List
        ? (profile['moods'] as List).whereType<String>().toList()
        : <String>[];
    return Stack(
      children: [
        Positioned.fill(
          child: Image.asset(
            defaultCover,
            alignment: Alignment.topRight,
            fit: BoxFit.cover,
            excludeFromSemantics: true,
          ),
        ),
        Positioned.fill(
          child: DecoratedBox(
            decoration: BoxDecoration(
              gradient: LinearGradient(
                stops: const [0, .52, 1],
                colors: [
                  _tasteBg.withValues(alpha: .96),
                  _tasteBg.withValues(alpha: .48),
                  Colors.transparent,
                ],
              ),
            ),
          ),
        ),
        Positioned.fill(
          child: DecoratedBox(
            decoration: BoxDecoration(
              gradient: LinearGradient(
                begin: Alignment.topCenter,
                end: Alignment.bottomCenter,
                stops: const [0, .45, .78, 1],
                colors: [
                  _tasteBg.withValues(alpha: .12),
                  _tasteBg.withValues(alpha: .18),
                  _tasteBg.withValues(alpha: .82),
                  _tasteBg,
                ],
              ),
            ),
          ),
        ),
        SafeArea(
          bottom: false,
          child: Column(
            children: [
              if (!isDesktop)
                SizedBox(
                  height: 48,
                  child: Stack(
                    alignment: Alignment.center,
                    children: [
                      Center(child: Text('音乐口味', style: _heading(17))),
                      Align(
                        alignment: Alignment.centerLeft,
                        child: _toolbarButton(
                          Icons.chevron_left_rounded,
                          '返回',
                          app.back,
                        ),
                      ),
                    ],
                  ),
                ),
              _wrap(
                Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    const SizedBox(height: 20),
                    Row(
                      spacing: 10,
                      children: [
                        Container(
                          width: 18,
                          height: 2,
                          decoration: BoxDecoration(
                            color: mint,
                            borderRadius: BorderRadius.circular(2),
                          ),
                        ),
                        const _TasteText('你的口味画像', size: 13),
                      ],
                    ),
                    const SizedBox(height: 8),
                    ConstrainedBox(
                      constraints: BoxConstraints(
                        maxWidth: compact ? 520 : 260,
                      ),
                      child: Semantics(
                        header: true,
                        child: Text(
                          summary,
                          style: _heading(compact ? 28 : 36, spacing: -.6)
                              .copyWith(
                                fontWeight: FontWeight.bold,
                                height: compact ? 38 / 28 : 44 / 36,
                              ),
                        ),
                      ),
                    ),
                    const SizedBox(height: 12),
                    const _TasteText('根据你的对话、喜欢的歌曲和播放记录持续更新'),
                    if (profile.isEmpty) ...[
                      const SizedBox(height: 12),
                      const _TasteText('你的偏好和最近的播放记录可在下方查看', size: 13),
                    ] else ...[
                      if (moods.isNotEmpty) ...[
                        const SizedBox(height: 12),
                        _TasteChips(moods),
                      ],
                      const SizedBox(height: 12),
                      _TasteText(_tasteBasis(profile), size: 12),
                    ],
                    const SizedBox(height: 28),
                  ],
                ),
              ),
            ],
          ),
        ),
      ],
    );
  }

  Widget _wrap(Widget child) => Align(
    alignment: Alignment.topCenter,
    child: ConstrainedBox(
      constraints: const BoxConstraints(maxWidth: 680),
      child: SizedBox(
        width: double.infinity,
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 24),
          child: child,
        ),
      ),
    ),
  );

  Widget _preference(Json row, {bool desktop = false}) {
    final revision = app.tasteRevision;
    final fromSettings = row['fromSettings'] == true;
    final liked = row['liked'] == true;
    final listening = row['dimension'] == 'listening_style';
    final label = listening
        ? (liked ? '听感偏好' : '听感避开')
        : (liked ? '偏爱' : '尽量避开');
    final updated = row['updatedAt'];
    final date = updated is num && updated > 0
        ? DateTime.fromMillisecondsSinceEpoch(updated.toInt())
        : null;
    final dateLabel = date == null
        ? ''
        : ' · ${date.year}-${date.month.toString().padLeft(2, '0')}-${date.day.toString().padLeft(2, '0')}';
    final evidence = row['evidence']?.toString() ?? '';
    final value = row['value']?.toString() ?? '';
    final metadata =
        '${fromSettings ? '设置 · 关于你' : '对话$dateLabel'}'
        '${evidence.isEmpty ? '' : ' · “$evidence”'}';
    return Row(
      crossAxisAlignment: desktop
          ? CrossAxisAlignment.center
          : CrossAxisAlignment.start,
      children: [
        Expanded(
          child: Padding(
            padding: EdgeInsets.fromLTRB(
              0,
              desktop ? 16 : 12,
              12,
              desktop ? 16 : 12,
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              spacing: desktop ? 5 : 0,
              children: [
                Text(
                  '$label · $value',
                  style: desktop
                      ? const TextStyle(
                          color: DesktopPalette.paper,
                          fontSize: 16,
                          fontWeight: FontWeight.w500,
                          height: 1.5,
                        )
                      : _heading(16).copyWith(height: 1.5),
                ),
                if (desktop)
                  _DesktopTasteText(metadata, size: 13)
                else
                  _TasteText(metadata, size: 12),
              ],
            ),
          ),
        ),
        if (!fromSettings)
          TextButton(
            onPressed: () async {
              try {
                await app.updateTasteMemory(
                  row['key'] as String,
                  expectedRevision: revision,
                );
              } catch (_) {
                app.report('偏好删除失败，请重试');
              }
            },
            style: TextButton.styleFrom(
              foregroundColor: desktop ? DesktopPalette.muted : _tasteMuted,
              minimumSize: const Size(48, 48),
            ),
            child: Semantics(label: '删除偏好：$value', child: const Text('删除')),
          ),
      ],
    );
  }
}

Widget _tasteTitle(String title) => Padding(
  padding: const EdgeInsets.only(bottom: 12),
  child: Semantics(header: true, child: Text(title, style: _heading(18))),
);

class _TasteText extends StatelessWidget {
  const _TasteText(this.text, {this.size = 14});
  final String text;
  final double size;

  @override
  Widget build(BuildContext context) => Text(
    text,
    style: TextStyle(color: _tasteMuted, fontSize: size, height: 1.55),
  );
}

class _TasteChips extends StatelessWidget {
  const _TasteChips(this.items);
  final List<String> items;

  @override
  Widget build(BuildContext context) => Wrap(
    spacing: 8,
    runSpacing: 8,
    children: [
      for (final word in items)
        Container(
          decoration: BoxDecoration(
            border: Border.all(color: _tasteMuted.withValues(alpha: .65)),
            borderRadius: BorderRadius.circular(100),
          ),
          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 7),
          child: _TasteText(word, size: 12),
        ),
    ],
  );
}

class _GenreProfile extends StatelessWidget {
  const _GenreProfile(this.genres);
  final List<Json> genres;

  @override
  Widget build(BuildContext context) {
    final leading = genres.take(3).toList();
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            Expanded(
              child: Semantics(
                header: true,
                child: Text('流派倾向', style: _heading(18)),
              ),
            ),
            const _TasteText('倾向强度', size: 12),
          ],
        ),
        const SizedBox(height: 12),
        LayoutBuilder(
          builder: (context, size) {
            final narrow =
                size.maxWidth < 300 ||
                MediaQuery.textScalerOf(context).scale(10) > 13;
            final diameter = size.maxWidth < 360 && !narrow ? 144.0 : 168.0;
            final record = ExcludeSemantics(
              child: CustomPaint(
                size: Size.square(diameter),
                painter: _GenreRecord(
                  leading.map((g) => _strength(g['weight'])).toList(),
                ),
              ),
            );
            final legend = Column(
              children: [
                for (var i = 0; i < leading.length; i++) ...[
                  if (i > 0) const Divider(color: _tasteRule, height: 1),
                  _GenreLabel(leading[i], _genreColors[i], prominent: true),
                ],
              ],
            );
            if (narrow) return Column(spacing: 16, children: [record, legend]);
            return Row(
              spacing: 20,
              children: [
                record,
                Expanded(child: legend),
              ],
            );
          },
        ),
        if (genres.length > 3) const SizedBox(height: 12),
        for (final genre in genres.skip(3)) ...[
          const Divider(color: _tasteRule, height: 1),
          _GenreLabel(genre, mint),
        ],
      ],
    );
  }
}

class _GenreRecord extends CustomPainter {
  const _GenreRecord(this.values, {this.desktop = false});
  final List<double> values;
  final bool desktop;

  @override
  void paint(Canvas canvas, Size size) {
    final center = size.center(Offset.zero);
    final outer = (size.shortestSide - 6) / 2;
    final line = Paint()..style = PaintingStyle.stroke;
    final colors = desktop ? _desktopGenreColors : _genreColors;
    for (var i = 1; i <= 18; i++) {
      canvas.drawCircle(
        center,
        outer * i / 19,
        line
          ..color = (desktop ? DesktopPalette.muted : mint).withValues(
            alpha: .09,
          )
          ..strokeWidth = .5,
      );
    }
    line.strokeWidth = desktop ? 5.5 : 6;
    line.strokeCap = StrokeCap.round;
    for (var i = 0; i < values.length; i++) {
      final radius = outer - i * (desktop ? outer * .19 : 18);
      canvas.drawCircle(center, radius, line..color = _tasteRule);
      if (values[i] == 1) {
        canvas.drawCircle(center, radius, line..color = colors[i]);
      } else if (values[i] > 0) {
        canvas.drawArc(
          Rect.fromCircle(center: center, radius: radius),
          -math.pi / 2,
          2 * math.pi * values[i],
          false,
          line..color = colors[i],
        );
      }
    }
    canvas.drawCircle(
      center,
      desktop ? 4 : 3,
      Paint()..color = desktop ? DesktopPalette.paper : ink,
    );
  }

  @override
  bool shouldRepaint(covariant _GenreRecord oldDelegate) =>
      desktop != oldDelegate.desktop || !listEquals(values, oldDelegate.values);
}

class _GenreLabel extends StatelessWidget {
  const _GenreLabel(this.genre, this.accent, {this.prominent = false});
  final Json genre;
  final Color accent;
  final bool prominent;

  @override
  Widget build(BuildContext context) {
    final raw = genre['examples'];
    final examples = raw is List ? raw.whereType<String>().join(' · ') : '';
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 10),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            spacing: 8,
            children: [
              Container(
                width: prominent ? 10 : 6,
                height: prominent ? 10 : 6,
                decoration: BoxDecoration(
                  color: accent,
                  shape: BoxShape.circle,
                ),
              ),
              Expanded(
                child: Text(genre['tag'] as String, style: _heading(15)),
              ),
              Text(
                '${(_strength(genre['weight']) * 100).toInt()}%',
                style: _heading(prominent ? 24 : 17),
              ),
            ],
          ),
          if (examples.isNotEmpty) ...[
            const SizedBox(height: 6),
            _TasteText(examples, size: 11),
          ],
        ],
      ),
    );
  }
}

class _ArtistGrid extends StatelessWidget {
  const _ArtistGrid(this.artists);
  final List<Json> artists;

  @override
  Widget build(BuildContext context) => LayoutBuilder(
    builder: (_, size) {
      final scale = MediaQuery.textScalerOf(context).scale(10) / 10;
      final columns = size.maxWidth < 240 || scale > 1.6
          ? 1
          : size.maxWidth < 320 || scale > 1.2
          ? 2
          : 3;
      return Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        spacing: 20,
        children: [
          for (var index = 0; index < artists.length; index += columns)
            IntrinsicHeight(
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  for (var col = 0; col < columns; col++)
                    Expanded(
                      child: col + index >= artists.length
                          ? const SizedBox.shrink()
                          : Container(
                              decoration: col == 0
                                  ? null
                                  : const BoxDecoration(
                                      border: Border(
                                        left: BorderSide(color: _tasteRule),
                                      ),
                                    ),
                              padding: EdgeInsets.only(
                                left: col == 0 ? 0 : 16,
                                right: 12,
                              ),
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                spacing: 4,
                                children: [
                                  _TasteText(
                                    (index + col + 1).toString().padLeft(
                                      2,
                                      '0',
                                    ),
                                    size: 11,
                                  ),
                                  Text(
                                    artists[index + col]['name'] as String,
                                    style: _heading(16),
                                  ),
                                  _TasteText(
                                    '匹配度 ${(_strength(artists[index + col]['affinity']) * 100).toInt()}%',
                                    size: 12,
                                  ),
                                ],
                              ),
                            ),
                    ),
                ],
              ),
            ),
        ],
      );
    },
  );
}
