import 'dart:convert';
import 'dart:io';
import 'dart:isolate';
import 'package:path/path.dart' as path;
import 'core.dart';

typedef _CatalogSnapshot = ({List<Track> rows, int? count, int? updateTime});

/// Only hydrate a playlist on demand. Large JSON payloads never pass through
/// the preferences store or block the first frame of the library.
class CatalogCache {
  CatalogCache(Directory root)
    : _root = Directory(path.join(root.path, 'catalog'));
  final Directory _root;
  final _requests = <String, Future<List<Track>>>{};
  final _subscribers = <String, void Function(List<Track>)>{};
  final _memory = <String, List<Track>>{};
  final _refreshing = <String>{}, _stale = <String>{};
  bool loaded(String key) => _memory.containsKey(key) && !_stale.contains(key);
  // A sweep must not retain every track of every playlist or notify widgets
  // for each batch. Reuse any list the user has just opened or is loading.
  Future<List<Track>> readForAnalysis(
    String key,
    Future<List<Track>> Function() fetch, {
    required Playlist playlist,
  }) {
    final pending = _requests[key];
    if (pending != null) return pending;
    final list = _memory[key];
    if (list != null && !_stale.contains(key)) return Future.value(list);
    return load(
      key,
      playlist: playlist,
      refresh: true,
      fetch: fetch,
      onReady: (_) {},
      retainRows: false,
    );
  }

  List<Track>? _merged;
  List<Track> get all => _merged ??= List.unmodifiable(
    {
      for (final list in _memory.values)
        for (final t in list) t.key: t,
    }.values,
  );
  void reset() {
    _requests.clear();
    _subscribers.clear();
    _refreshing.clear();
    _stale.clear();
    _memory.clear();
    _merged = null;
  }

  void retain(Iterable<String> ids) {
    final keep = ids.toSet();
    _requests.removeWhere((k, _) => !keep.contains(k));
    _subscribers.removeWhere((k, _) => !keep.contains(k));
    _refreshing.retainAll(keep);
    _stale.retainAll(keep);
    final count = _memory.length;
    _memory.removeWhere((k, _) => !keep.contains(k));
    if (count != _memory.length) _merged = null;
  }

  File _file(String key) =>
      File(path.join(_root.path, '${Uri.encodeComponent(key)}.json'));

  // A preview can stay visible offline, but must never authorize a write.
  Future<List<Track>?> readCached(String key) async {
    final cached = _memory[key];
    if (cached != null) return cached;
    return (await _read(_file(key).path))?.rows;
  }

  void markStale(String key) {
    _requests.remove(key);
    _subscribers.remove(key);
    _refreshing.remove(key);
    _stale.add(key);
  }

  Future<void> invalidate(String key) async {
    markStale(key);
    if (_memory.remove(key) != null) _merged = null;
    try {
      await _file(key).delete();
    } on FileSystemException {
      /* No persisted copy. */
    }
  }

  Future<List<Track>> load(
    String key, {
    required Playlist playlist,
    required bool refresh,
    required Future<List<Track>> Function() fetch,
    required void Function(List<Track>) onReady,
    bool retainRows = true,
  }) {
    if (!refresh && loaded(key)) return Future.value(_memory[key]!);
    List<Track>? preview;
    // Keep the shared request strict. Only a browsing caller may fall back
    // to a previous directory version when the provider is unavailable.
    Future<List<Track>> forCaller(Future<List<Track>> pending) {
      if (refresh) return pending;
      return pending.catchError((Object error, StackTrace stack) async {
        if (_stale.contains(key)) {
          final previous = preview ?? await readCached(key);
          if (previous != null && _stale.contains(key)) return previous;
        }
        Error.throwWithStackTrace(error, stack);
      });
    }

    if (retainRows) _subscribers[key] = onReady;
    if (refresh) _refreshing.add(key);
    final current = _requests[key];
    if (current != null) return forCaller(current);
    late final Future<List<Track>> request;
    bool valid() => identical(_requests[key], request);
    final file = _file(key);
    request =
        Future<List<Track>>(() async {
          List<Track>? rows;
          if (!_refreshing.contains(key) && !_stale.contains(key)) {
            final disk = await _read(file.path);
            if (!valid()) throw StateError('歌单已更新');
            if (disk != null) {
              if (disk.count != playlist.count ||
                  disk.count != disk.rows.length ||
                  disk.updateTime != playlist.updateTime) {
                _stale.add(key);
                preview = disk.rows;
              } else if (!_refreshing.contains(key)) {
                // A forced read can arrive while the disk isolate is busy.
                rows = disk.rows;
              }
            }
          }
          if (!valid()) throw StateError('歌单已更新');
          final network = rows == null;
          if (network) {
            try {
              rows = await fetch();
            } catch (_) {
              // A browsing caller can join a forced request before that
              // request has inspected the persisted version.
              if (valid() &&
                  _refreshing.contains(key) &&
                  !_memory.containsKey(key)) {
                _stale.add(key);
              }
              rethrow;
            }
          }
          if (!valid()) throw StateError('歌单已更新');
          final list = network ? List<Track>.unmodifiable(rows) : rows;
          if (network) {
            try {
              final staged = await _write(file.path, list, playlist.updateTime);
              if (valid()) {
                // No await between checking ownership and the atomic rename.
                // A retired writer cannot replace a newer directory version.
                try {
                  staged.renameSync(file.path);
                } on FileSystemException {
                  await staged.delete();
                }
              } else {
                await staged.delete();
              }
            } on FileSystemException {
              /* Keep the verified in-memory copy on disk pressure. */
            }
          }
          if (!valid()) throw StateError('歌单已更新');
          _stale.remove(key);
          final subscriber = _subscribers.remove(key);
          if (subscriber != null || _memory.containsKey(key)) {
            _memory[key] = list;
            _merged = null;
            subscriber?.call(list);
          }
          return list;
        }).whenComplete(() {
          if (valid()) {
            _requests.remove(key);
            _subscribers.remove(key);
            _refreshing.remove(key);
          }
        });
    _requests[key] = request;
    return forCaller(request);
  }

  static Future<_CatalogSnapshot?> _read(String file) => Isolate.run(() {
    try {
      final decoded = jsonDecode(File(file).readAsStringSync());
      // Previous versions stored a bare array. It can be previewed offline,
      // but carries no proof that it matches the restored directory.
      final snapshot = decoded is Json ? decoded : null;
      final tracks = snapshot == null ? decoded : snapshot['tracks'];
      return (
        rows: List<Track>.unmodifiable(
          (tracks as List).whereType<Json>().map(Track.fromJson),
        ),
        count: snapshot?['count'] as int?,
        updateTime: snapshot?['updateTime'] as int?,
      );
    } on Exception {
      return null;
    } on TypeError {
      return null;
    }
  });

  static Future<File> _write(String name, List<Track> rows, int? updateTime) =>
      Isolate.run(() {
        final staged = File(
          '$name.${DateTime.now().microsecondsSinceEpoch}.part',
        );
        staged.parent.createSync(recursive: true);
        try {
          staged.writeAsStringSync(
            jsonEncode({
              'count': rows.length,
              'updateTime': ?updateTime,
              'tracks': rows,
            }),
          );
          return staged;
        } catch (_) {
          if (staged.existsSync()) staged.deleteSync();
          rethrow;
        }
      });
}
