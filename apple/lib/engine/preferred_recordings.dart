part of '../engine.dart';

typedef _RecordingQuery = ({
  String owner,
  String source,
  String signature,
  bool artist,
});

final class _PreferredRecordings {
  final _clock = Stopwatch()..start();
  final _cache = <_RecordingQuery, ({Duration until, List<Track> rows})>{};
  final _pending = <_RecordingQuery, Future<List<Track>>>{};
  int _artistCursor = 0;

  Future<List<Track>> discoverQq(
    PlaybackEngine app, {
    required bool Function() current,
  }) async {
    final owner = _playbackOwner(app.accounts);
    final preferred = app.preferredRecommendationSource;
    bool active() =>
        current() &&
        !app._disposed &&
        app.accounts['qq']?['id'] != null &&
        app.orderedSearchSources.contains('qq') &&
        app.preferredRecommendationSource == preferred &&
        _playbackOwner(app.accounts) == owner;
    if (preferred != 'qq' || !active()) return [];

    final artists = _artistNames(app);
    if (artists.isEmpty) return [];
    final start = _artistCursor % artists.length;
    final batch = [
      for (var i = 0; i < math.min(2, artists.length); i++)
        artists[(start + i) % artists.length],
    ];
    final deadline = _clock.elapsed + const Duration(seconds: 8);
    final pages = await Future.wait([
      for (final artist in batch)
        _lookup(
          app,
          (owner: owner, source: 'qq', signature: artist.key, artist: true),
          artist.value,
          deadline,
          active,
        ),
    ]);
    if (!active()) return [];
    _artistCursor = (start + batch.length) % artists.length;

    final shown = app.home.take(_Recommendations._homeSize).toList();
    final result = <Track>[];
    for (final page in pages) {
      var added = 0;
      for (final hit in page) {
        if (app.uncachedPlaybackIssue(hit) != null ||
            !app._recommendations.accepts(hit, const []) ||
            _DiscoveryMatch.credits(hit.artist).any(app.musicTaste.avoids) ||
            shown.any((item) => sameMusicRecording(item, hit))) {
          continue;
        }
        shown.add(hit);
        result.add(hit);
        if (++added == 3) break;
      }
    }
    return result;
  }

  static List<MapEntry<String, String>> _artistNames(PlaybackEngine app) {
    final names = <String, String>{};
    void add(String value) {
      final name = value.trim();
      final key = musicTasteValue('artist', name);
      if (key.isEmpty ||
          name.length > 96 ||
          name.startsWith('/') ||
          name.contains(r'\') ||
          name.contains('://') ||
          _PlaybackCache._extensions.contains(
            path.extension(name).toLowerCase(),
          ) ||
          const {
            'null',
            'unknown',
            'unknownartist',
            'variousartists',
            '未知',
            '未知艺人',
            '未知歌手',
            '群星',
            '佚名',
          }.contains(key) ||
          app.musicTaste.avoids(name)) {
        return;
      }
      names.putIfAbsent(key, () => name);
    }

    for (final fact in app.musicTaste.ordered) {
      if (fact['dimension'] == 'artist' && fact['liked'] == true) {
        add(fact['value'] as String);
      }
    }
    for (final name in app._recommendations._homeTasteLabels(
      'topArtists',
      'name',
    )) {
      add(name);
    }
    // Only the public catalog's artist credit can become a search term.
    // Never fall back to a title, file name or private cloud metadata.
    for (final track
        in app.history
            .take(32)
            .followedBy(app.library.take(64))
            .followedBy(app.home.take(24))) {
      if ((track.provider == 'qq' || track.provider == 'netease') &&
          track.url.isEmpty &&
          _catalogSong(track, track.provider)) {
        final name = track.artist.split(', ').first;
        if (selectionArtistMatches(track, name)) add(name);
      }
    }
    return names.entries.toList();
  }

  Future<List<Track>> resolve(
    PlaybackEngine app, {
    required String source,
    required List<Track> seeds,
    required bool Function() current,
  }) async {
    if (source != 'qq' && source != 'netease') return [];
    final owner = _playbackOwner(app.accounts);
    bool active() =>
        current() &&
        !app._disposed &&
        app.preferredRecommendationSource == source &&
        _playbackOwner(app.accounts) == owner;
    if (!active()) return [];

    bool eligible(Track track) =>
        app.uncachedPlaybackIssue(track) == null &&
        app._recommendations.accepts(track, const []);
    final other = source == 'qq' ? 'netease' : 'qq';
    final songs = seeds
        .take(6)
        .where((song) => _catalogSong(song, other) && eligible(song))
        .toList();
    final deadline = _clock.elapsed + const Duration(seconds: 8);
    final pages = await Future.wait([
      for (final song in songs)
        _lookup(
          app,
          (
            owner: owner,
            source: source,
            signature: recordingSignature(song),
            artist: false,
          ),
          '${song.title} ${song.artist}',
          deadline,
          active,
        ),
    ]);
    if (!active()) return [];

    // A search page can cover several releases. Recheck each seed's own
    // duration, album version and current exclusions even on cache hits.
    final found = <String, Track>{};
    for (final (i, song) in songs.indexed) {
      if (!eligible(song)) continue;
      final versions = _DiscoveryMatch.versions(song.title, album: song.album);
      final matches = <String, Track>{};
      for (final hit in pages[i]) {
        if (sameMusicRecording(song, hit) &&
            setEquals(
              versions,
              _DiscoveryMatch.versions(hit.title, album: hit.album),
            )) {
          matches[hit.key] = hit;
        }
      }
      if (matches.length == 1 && eligible(matches.values.single)) {
        found.addAll(matches);
      }
    }
    return found.values.toList();
  }

  static bool _catalogSong(Track song, String source) =>
      song.provider == source &&
      song.id.isNotEmpty &&
      song.id == song.id.trim() &&
      song.id != 'null' &&
      song.id != '0' &&
      song.extra['cloud'] != true &&
      !isLocalPath(song.url) &&
      !song.url.startsWith('file:') &&
      !song.url.startsWith('content:') &&
      song.title.length <= 256 &&
      song.artist.length <= 256 &&
      !isTrialAudio(song.extra) &&
      normalizedSongField(song.title).isNotEmpty &&
      normalizedSongField(song.artist).isNotEmpty;

  Future<List<Track>> _lookup(
    PlaybackEngine app,
    _RecordingQuery key,
    String query,
    Duration deadline,
    bool Function() active,
  ) async {
    while (active()) {
      final now = _clock.elapsed;
      if (now >= deadline) break;
      final cached = _cache[key];
      if (cached != null && now < cached.until) return cached.rows;
      if (!_pending.containsKey(key) && _pending.length >= 2) {
        await Future.any(
          _pending.values,
        ).timeout(deadline - now, onTimeout: () => const <Track>[]);
        continue;
      }
      // Future.timeout only stops waiting. Keep the slot occupied until
      // the real request finishes, including across overlapping batches.
      final request = _pending[key] ??= _search(app, key, query).whenComplete(
        () {
          _pending.remove(key);
        },
      );
      const limit = Duration(seconds: 4);
      final left = deadline - now;
      final rows = await request.timeout(
        left < limit ? left : limit,
        onTimeout: () => const <Track>[],
      );
      if (!active() || _clock.elapsed >= deadline) break;
      final ttl = rows.isEmpty
          ? const Duration(seconds: 30)
          : const Duration(minutes: 5);
      _cache[key] = (until: _clock.elapsed + ttl, rows: rows);
      if (_cache.length > 64) _cache.remove(_cache.keys.first);
      return rows;
    }
    return [];
  }

  static Future<List<Track>> _search(
    PlaybackEngine app,
    _RecordingQuery key,
    String query,
  ) async {
    try {
      final rows = await app.search(query, provider: key.source);
      return [
        for (final hit in rows)
          if (_catalogSong(hit, key.source) &&
              (key.artist
                  ? _DiscoveryMatch.credits(hit.artist).contains(key.signature)
                  : recordingSignature(hit) == key.signature))
            hit,
      ];
    } catch (_) {
      return [];
    }
  }
}
