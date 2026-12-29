part of '../browse.dart';

final _songSeparators = RegExp(r'[\s\p{P}]', unicode: true);
final _songSignatures = Expando<String>();

String _normalizedSongField(String value) =>
    value.toLowerCase().replaceAll(_songSeparators, '');

String _songSignature(Track track) => _songSignatures[track] ??=
    '${_normalizedSongField(track.title)}|${_normalizedSongField(track.artist)}';

bool _sameRecording(Track left, Track right) {
  if (left.key == right.key) return true;
  if (left.provider == right.provider ||
      left.artist.isEmpty ||
      right.artist.isEmpty) {
    return false;
  }
  if (_songSignature(left) != _songSignature(right)) return false;
  if (left.durationMs <= 0 || right.durationMs <= 0) {
    return left.album.isNotEmpty &&
        _normalizedSongField(left.album) == _normalizedSongField(right.album);
  }
  return (left.durationMs - right.durationMs).abs() < 2400;
}

class _PlaylistPending {
  const _PlaylistPending(
    this.track,
    this.target, {
    this.candidates = const [],
    this.failed = false,
    this.remove = false,
  });
  final Track track;
  final Playlist target;
  final List<Track> candidates;
  final bool failed, remove;
  String get id => '${track.key}>${target.key}';
}

class _GroupCatalog {
  _GroupCatalog(this.app, this.group) : _owner = _libraryOwner(app);
  final Pipo app;
  final _PlaylistGroup group;
  final String _owner;
  final errors = <String>[];
  final pending = <_PlaylistPending>[];
  final _byPlaylist = <String, List<Track>>{};
  static final _locks = Expando<Set<String>>();

  String get _stateKey => 'playlistSync:$_owner';
  bool get _current => _libraryOwner(app) == _owner;
  Map<String, dynamic> get _state =>
      app.pref<Map<String, dynamic>>(_stateKey, {});
  Map<String, dynamic> get _staged =>
      Map<String, dynamic>.from(_state['pending'] as Map? ?? {});
  Map<String, dynamic> get _suppressions =>
      Map<String, dynamic>.from(_state['suppressed'] as Map? ?? {});
  Map<String, dynamic> get _confirmed =>
      Map<String, dynamic>.from(_state['confirmed'] as Map? ?? {});

  bool get needsSync =>
      group.bound ||
      _staged.values.any(
        (value) =>
            value is Map && group.writable.any((p) => p.key == value['target']),
      );

  Future<void> synchronize() =>
      _serial(() => _sync(copyMissing: errors.isEmpty));

  String _targetSignature(Track track, Playlist target) =>
      '${target.key}>${_songSignature(track)}';
  void _requireCurrent() {
    if (!_current) throw StateError('账号已变化，请先刷新资料库');
  }

  Future<T> _serial<T>(Future<T> Function() block) async {
    final locks = _locks[app] ??= {};
    if (!locks.add(_owner)) throw StateError('歌单正在同步，请稍后重试');
    try {
      _requireCurrent();
      return await block();
    } finally {
      locks.remove(_owner);
    }
  }

  Future<List<Track>> load({bool refresh = false, bool sync = false}) async {
    errors.clear();
    await Future.wait(
      group.playlists.map((playlist) async {
        try {
          _byPlaylist[playlist.key] = await app.tracks(
            playlist,
            refresh: refresh,
          );
        } catch (_) {
          errors.add('${_sourceName(playlist.provider)}歌单同步失败');
        }
      }),
    );
    if (sync && _current && needsSync) await synchronize();
    return merged;
  }

  List<Track> get merged {
    final tracks = <Track>[];
    final sourceKeys = <String>{};
    final confirmed = _confirmed;
    // A single-source list needs only key deduplication. Keep the full path
    // for mixed rows and explicit recording matches, even on an unbound list.
    if (!group.bound && confirmed.isEmpty) {
      final playlist = group.lead;
      final rows = _byPlaylist[playlist.key] ?? const <Track>[];
      if (rows.every((track) => track.provider == playlist.provider)) {
        return _uniqueTracks(rows).toList();
      }
    }
    final firstBySignature = <String, List<Track>>{};
    final manualPairs = <String, Set<String>>{};
    for (final entry in confirmed.values) {
      if (entry is List &&
          entry.length == 2 &&
          entry[0] is String &&
          entry[1] is String) {
        final from = entry[0] as String, to = entry[1] as String;
        (manualPairs[from] ??= {}).add(to);
        (manualPairs[to] ??= {}).add(from);
      }
    }
    for (final playlist in group.playlists) {
      for (final track in _byPlaylist[playlist.key] ?? <Track>[]) {
        final signature = _songSignature(track);
        final same = firstBySignature[signature];
        if (sourceKeys.contains(track.key) ||
            (same?.any((item) => _sameRecording(item, track)) ?? false) ||
            (manualPairs[track.key]?.any(sourceKeys.contains) ?? false)) {
          continue;
        }
        tracks.add(track);
        sourceKeys.add(track.key);
        (firstBySignature[signature] ??= []).add(track);
      }
    }
    return tracks;
  }

  Future<void> _sync({required bool copyMissing}) async {
    pending.clear();
    final proposed = <String, _PlaylistPending>{};
    for (final value in _staged.values) {
      if (value is! Map || value['track'] is! Map) continue;
      final target = group.writable
          .where((item) => item.key == value['target'])
          .firstOrNull;
      if (target == null || !_byPlaylist.containsKey(target.key)) continue;
      final track = Track.fromJson(
        Map<String, dynamic>.from(value['track'] as Map),
      );
      final write = _PlaylistPending(
        track,
        target,
        remove: value['remove'] == true,
      );
      proposed[write.id] = write;
    }
    if (copyMissing && group.bound) {
      final snapshots = {
        for (final p in group.playlists)
          p.key: List.of(_byPlaylist[p.key] ?? <Track>[]),
      };
      final suppressed = _suppressions;
      for (final target in group.writable) {
        final targetTracks = <String, List<Track>>{};
        for (final track in snapshots[target.key]!) {
          (targetTracks[_songSignature(track)] ??= []).add(track);
        }
        for (final origin in group.playlists.where(
          (other) => other.key != target.key,
        )) {
          for (final track in snapshots[origin.key]!) {
            if (suppressed.containsKey(_targetSignature(track, target))) {
              continue;
            }
            final matched = targetTracks[_songSignature(track)];
            if (matched?.any((item) => _sameRecording(track, item)) ?? false) {
              continue;
            }
            final write = _PlaylistPending(track, target);
            proposed.putIfAbsent(write.id, () => write);
          }
        }
      }
    }
    for (final write in proposed.values) {
      if (!_current) break;
      final issue = await _attempt(write);
      if (issue != null) pending.add(issue);
    }
  }

  Future<void> _store(_PlaylistPending write, {required bool desired}) async {
    _requireCurrent();
    final staged = _staged;
    final removed = _suppressions;
    final signature = _targetSignature(write.track, write.target);
    if (write.remove) {
      removed[signature] = true;
    } else {
      removed.remove(signature);
    }
    if (desired) {
      staged[write.id] = {
        'target': write.target.key,
        'track': write.track.toJson(),
        'remove': write.remove,
      };
    } else {
      staged.remove(write.id);
    }
    await app.setPref(_stateKey, {
      ..._state,
      'pending': staged,
      'suppressed': removed,
    });
  }

  Future<_PlaylistPending?> _attempt(
    _PlaylistPending write, {
    Track? manual,
  }) async {
    final track = write.track, target = write.target;
    final contents = _byPlaylist[target.key] ?? [];
    try {
      _requireCurrent();
      final existing = contents
          .where((item) => _sameRecording(track, item))
          .firstOrNull;
      final confirmation = _confirmed[write.id];
      final confirmedKey = confirmation is List && confirmation.length == 2
          ? confirmation[1]
          : null;
      final matched =
          existing ??
          contents.where((item) => item.key == confirmedKey).firstOrNull;
      if (write.remove) {
        if (matched != null) {
          await app.modifyPlaylist(target, [matched], remove: true);
          _requireCurrent();
          _byPlaylist[target.key] = contents
              .where((item) => item.key != matched.key)
              .toList();
        }
      } else if (matched == null) {
        if (_suppressions.containsKey(_targetSignature(track, target))) {
          return null;
        }
        var candidate =
            manual ?? (track.provider == target.provider ? track : null);
        if (candidate == null) {
          final results = await app.search(
            '${track.title} ${track.artist}',
            provider: target.provider,
          );
          _requireCurrent();
          final matching = results
              .where((item) => _sameRecording(track, item))
              .toList();
          if (matching.length == 1) {
            candidate = matching.single;
          } else {
            final title = _normalizedSongField(track.title);
            final choices = matching.isNotEmpty
                ? matching
                : results.where(
                    (item) => _normalizedSongField(item.title) == title,
                  );
            return _PlaylistPending(
              track,
              target,
              candidates: choices.take(5).toList(),
            );
          }
        }
        if (candidate.provider != target.provider) {
          throw StateError('曲目来源与歌单不匹配');
        }
        await app.modifyPlaylist(target, [candidate]);
        _requireCurrent();
        _byPlaylist[target.key] = [...contents, candidate];
        if (manual != null) {
          final confirmed = _confirmed..[write.id] = [track.key, candidate.key];
          await app.setPref(_stateKey, {..._state, 'confirmed': confirmed});
        }
      }
      if (_staged.containsKey(write.id)) await _store(write, desired: false);
      return null;
    } catch (_) {
      return _PlaylistPending(
        track,
        target,
        failed: true,
        remove: write.remove,
      );
    }
  }

  Future<void> confirm(_PlaylistPending match, Track selected) =>
      _serial(() async {
        if (match.remove ||
            !match.candidates.any((item) => item.key == selected.key)) {
          throw StateError('这首歌已处理，请刷新同步详情');
        }
        final failed = await _attempt(match, manual: selected);
        if (failed != null) throw StateError('同步失败，请重试');
        pending.removeWhere((item) => item.id == match.id);
      });

  Future<String> change(Track track, {bool remove = false}) => _serial(
    () async {
      final writable = group.writable
          .where((p) => !remove || p.provider == track.provider)
          .toList();
      if (writable.isEmpty) throw StateError('这张歌单当前无法编辑');
      final statuses = <String>[];
      for (final target in writable) {
        _requireCurrent();
        final write = _PlaylistPending(track, target, remove: remove);
        await _store(write, desired: true);
        _PlaylistPending? issue;
        try {
          _byPlaylist[target.key] = await app.tracks(target, refresh: true);
          issue = await _attempt(write);
        } catch (_) {
          issue = _PlaylistPending(track, target, failed: true, remove: remove);
        }
        final status = switch (issue) {
          null => remove ? '已从歌单移除' : '已加入歌单',
          _PlaylistPending(failed: true) => '待同步',
          _PlaylistPending(candidates: final choices) when choices.isNotEmpty =>
            '请在歌单的同步详情确认歌曲版本',
          _ => '未找到可同步的歌曲版本',
        };
        statuses.add('${_sourceName(target.provider)} · $status');
      }
      return statuses.join('\n');
    },
  );
}
