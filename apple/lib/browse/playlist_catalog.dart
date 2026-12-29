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
  _GroupCatalog(this.app, this.group, {_GroupCatalog? detail})
    : _owner = detail?._owner ?? _libraryOwner(app),
      pending = detail?.pending ?? [];
  final Pipo app;
  _PlaylistGroup group;
  final String _owner;
  final errors = <String>[];
  final List<_PlaylistPending> pending;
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

  // The detail can stay open after a directory refresh drops the playlist
  // or changes its ownership. A snapshot alone cannot authorize a write.
  Iterable<Playlist> get writable sync* {
    if (!_current) return;
    for (final item in group.writable) {
      final latest = app.playlists.where((p) => p.key == item.key).firstOrNull;
      if (latest != null && latest.owned && !latest.favorite) yield latest;
    }
  }

  void _requireWritable(Playlist target) {
    _requireCurrent();
    if (!writable.any((p) => p.key == target.key)) {
      throw StateError('这张歌单当前无法编辑');
    }
  }

  bool get needsSync =>
      group.bound ||
      _staged.values.any(
        (value) =>
            value is Map && writable.any((p) => p.key == value['target']),
      );

  String _targetSignature(Track track, Playlist target) =>
      '${target.key}>${_songSignature(track)}';

  String _removedMember(String key, Playlist target) =>
      'pair:${group.key}>${target.key}>$key';

  bool _suppressed(
    Track track,
    Playlist target,
    Map<String, dynamic> removed,
  ) =>
      removed.containsKey(_targetSignature(track, target)) ||
      (group.bound && removed.containsKey(_removedMember(track.key, target)));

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

  Future<List<Track>> load({
    bool refresh = false,
    bool sync = false,
    bool Function()? isCurrent,
    ValueChanged<List<Track>>? onLoaded,
  }) async {
    bool current() => _current && (isCurrent?.call() ?? true);
    final synchronize = sync && needsSync;
    if (synchronize && !refresh && onLoaded != null) {
      await Future.wait(
        group.playlists.map((playlist) async {
          final cached = await app.cachedTracks(playlist);
          if (cached != null && current()) _byPlaylist[playlist.key] = cached;
        }),
      );
      if (!current()) return merged;
      if (_byPlaylist.isNotEmpty) onLoaded(merged);
    }

    Future<void> read() async {
      final rows = <String, List<Track>>{};
      final failures = <String>[];
      await Future.wait(
        group.playlists.map((playlist) async {
          try {
            rows[playlist.key] = await app.tracks(
              playlist,
              refresh: refresh || synchronize,
            );
          } catch (_) {
            failures.add('${_sourceName(playlist.provider)}歌单同步失败');
          }
        }),
      );
      if (!current()) return;
      errors
        ..clear()
        ..addAll(failures);
      _byPlaylist.addAll(rows);
      if (synchronize) {
        onLoaded?.call(merged);
        // Only this read's complete snapshots can authorize a write. A
        // previous snapshot stays visible if a provider is offline.
        await _sync(rows.keys.toSet(), current);
      }
    }

    if (synchronize) {
      await _serial(read);
    } else {
      await read();
    }
    return merged;
  }

  Map<String, Set<String>> _manualPairs(Iterable<dynamic> confirmations) {
    final manualPairs = <String, Set<String>>{};
    for (final entry in confirmations) {
      if (entry is List &&
          entry.length == 2 &&
          entry[0] is String &&
          entry[1] is String) {
        final from = entry[0] as String, to = entry[1] as String;
        (manualPairs[from] ??= {}).add(to);
        (manualPairs[to] ??= {}).add(from);
      }
    }
    return manualPairs;
  }

  Map<String, Set<String>> get _boundPairs => _manualPairs([
    for (final entry in _confirmed.entries)
      if (group.playlists.any((p) => entry.key.endsWith('>${p.key}')))
        entry.value,
  ]);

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
    final manualPairs = _manualPairs(confirmed.values);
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

  Future<void> _sync(Set<String> fresh, bool Function() current) async {
    pending.clear();
    final proposed = <String, _PlaylistPending>{};
    final targets = writable.toList();
    for (final value in _staged.values) {
      if (value is! Map || value['track'] is! Map) continue;
      final target = targets
          .where((item) => item.key == value['target'])
          .firstOrNull;
      if (target == null) continue;
      final track = Track.fromJson(
        Map<String, dynamic>.from(value['track'] as Map),
      );
      final write = _PlaylistPending(
        track,
        target,
        remove: value['remove'] == true,
        failed: !fresh.contains(target.key),
      );
      if (write.failed) {
        pending.add(write);
        continue;
      }
      proposed[write.id] = write;
    }
    if (group.bound && group.playlists.every((p) => fresh.contains(p.key))) {
      final snapshots = {
        for (final p in group.playlists)
          p.key: List.of(_byPlaylist[p.key] ?? <Track>[]),
      };
      final suppressed = _suppressions;
      // A choice made for A -> B also satisfies B -> A while both members
      // are present in this binding's fresh snapshots.
      final pairs = _boundPairs;
      for (final target in targets) {
        final targetTracks = <String, List<Track>>{};
        final targetKeys = <String>{};
        for (final track in snapshots[target.key]!) {
          (targetTracks[_songSignature(track)] ??= []).add(track);
          if (pairs.isNotEmpty) targetKeys.add(track.key);
        }
        for (final origin in group.playlists.where(
          (other) => other.key != target.key,
        )) {
          for (final track in snapshots[origin.key]!) {
            if (_suppressed(track, target, suppressed) ||
                (pairs[track.key]?.any(targetKeys.contains) ?? false)) {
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
      if (!current()) break;
      final issue = await _attempt(write, isCurrent: current);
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
    } else if (desired) {
      removed.remove(signature);
    }
    // A confirmed counterpart may have a different title or artist. Only
    // suppress additions back into the side the user actually removed from.
    final partners = group.bound ? _boundPairs[write.track.key] : null;
    if (partners != null && (write.remove || desired)) {
      for (final key in [write.track.key, ...partners]) {
        final member = _removedMember(key, write.target);
        if (write.remove) {
          removed[member] = signature;
        } else {
          final previous = removed.remove(member);
          if (previous is String) removed.remove(previous);
        }
        if (desired && key != write.track.key) {
          final id = '$key>${write.target.key}';
          final previous = staged[id];
          if (previous is Map && previous['remove'] != write.remove) {
            staged.remove(id);
          }
        }
      }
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
    if (desired && partners != null) {
      pending.removeWhere(
        (item) =>
            item.target.key == write.target.key &&
            item.remove != write.remove &&
            partners.contains(item.track.key),
      );
    }
  }

  Future<_PlaylistPending?> _attempt(
    _PlaylistPending write, {
    Track? manual,
    bool Function()? isCurrent,
  }) async {
    final track = write.track, target = write.target;
    final contents = _byPlaylist[target.key] ?? [];
    Future<void> commit(Track item) async {
      _requireWritable(target);
      if (isCurrent?.call() == false) throw StateError('歌单已更新');
      await app.modifyPlaylist(target, [item], remove: write.remove);
      _requireCurrent();
      // modifyPlaylist already forces a network read after the provider write.
      final updated = await app.tracks(target);
      _requireCurrent();
      _byPlaylist[target.key] = updated;
      if (updated.any((row) => row.key == item.key) == write.remove) {
        throw StateError('歌单更新失败');
      }
    }

    try {
      _requireWritable(target);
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
        if (matched != null) await commit(matched);
      } else if (matched == null) {
        if (_suppressed(track, target, _suppressions)) {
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
        final candidateKey = candidate.key;
        if (!contents.any((item) => item.key == candidateKey)) {
          await commit(candidate);
        }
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
            !pending.contains(match) ||
            !match.candidates.any((item) => item.key == selected.key)) {
          throw StateError('这首歌已处理，请刷新同步详情');
        }
        _requireWritable(match.target);
        if (!_staged.containsKey(match.id)) {
          final origin = group.playlists.firstWhere(
            (p) => p.provider == match.track.provider,
          );
          final rows = await app.tracks(origin, refresh: true);
          _requireCurrent();
          _byPlaylist[origin.key] = rows;
          if (!rows.any((item) => item.key == match.track.key)) {
            throw StateError('这首歌已处理，请刷新同步详情');
          }
        }
        _byPlaylist[match.target.key] = await app.tracks(
          match.target,
          refresh: true,
        );
        _requireCurrent();
        final failed = await _attempt(match, manual: selected);
        if (failed != null) throw StateError('同步失败，请重试');
        pending.removeWhere((item) => item.id == match.id);
        final pair = _confirmed[match.id];
        if (pair is List && pair.length == 2 && pair[1] == selected.key) {
          final staged = _staged;
          pending.removeWhere(
            (item) =>
                !item.remove &&
                item.track.key == selected.key &&
                !staged.containsKey(item.id) &&
                (_byPlaylist[item.target.key]?.any(
                      (track) => track.key == match.track.key,
                    ) ??
                    false),
          );
        }
      });

  Future<String> change(Track track, {bool remove = false}) => _serial(
    () async {
      final targets = writable
          .where((p) => !remove || p.provider == track.provider)
          .toList();
      if (targets.isEmpty) throw StateError('这张歌单当前无法编辑');
      final statuses = <String>[];
      for (final target in targets) {
        _requireWritable(target);
        final write = _PlaylistPending(track, target, remove: remove);
        await _store(write, desired: true);
        _PlaylistPending? issue;
        try {
          _byPlaylist[target.key] = await app.tracks(target, refresh: true);
          issue = await _attempt(write);
        } catch (_) {
          issue = _PlaylistPending(track, target, failed: true, remove: remove);
        }
        pending.removeWhere((item) => item.id == write.id);
        if (issue != null) pending.add(issue);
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
