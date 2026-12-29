import 'dart:convert';
import 'dart:io';
import 'dart:isolate';
import 'package:path/path.dart' as path;
import 'core.dart';

/// Only hydrate a playlist on demand. Large JSON payloads never pass through
/// the preferences store or block the first frame of the library.
class CatalogCache {
  CatalogCache(Directory root)
    : _root = Directory(path.join(root.path, 'catalog'));
  final Directory _root;
  final _requests = <String, Future<List<Track>>>{};
  final _subscribers = <String, void Function(List<Track>)>{};
  final _memory = <String, List<Track>>{};
  bool loaded(String key) => _memory.containsKey(key);
  // A sweep must not retain every track of every playlist or notify widgets
  // for each batch. Reuse any list the user has just opened or is loading.
  Future<List<Track>> readForAnalysis(
    String key,
    Future<List<Track>> Function() fetch,
  ) {
    final pending = _requests[key];
    if (pending != null) return pending;
    final list = _memory[key];
    if (list != null) return Future.value(list);
    return load(
      key,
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
    _memory.clear();
    _merged = null;
  }

  void retain(Iterable<String> ids) {
    final keep = ids.toSet();
    _requests.removeWhere((k, _) => !keep.contains(k));
    _subscribers.removeWhere((k, _) => !keep.contains(k));
    final count = _memory.length;
    _memory.removeWhere((k, _) => !keep.contains(k));
    if (count != _memory.length) _merged = null;
  }

  File _file(String key) =>
      File(path.join(_root.path, '${Uri.encodeComponent(key)}.json'));
  Future<void> invalidate(String key) async {
    _requests.remove(key);
    _subscribers.remove(key);
    if (_memory.remove(key) != null) _merged = null;
    try {
      await _file(key).delete();
    } on FileSystemException {
      /* No persisted copy. */
    }
  }

  Future<List<Track>> load(
    String key, {
    required bool refresh,
    required Future<List<Track>> Function() fetch,
    required void Function(List<Track>) onReady,
    bool retainRows = true,
  }) {
    final cached = _memory[key];
    if (!refresh && cached != null) return Future.value(cached);
    if (retainRows) _subscribers[key] = onReady;
    final current = _requests[key];
    if (current != null) return current;
    late final Future<List<Track>> request;
    bool valid() => identical(_requests[key], request);
    final file = _file(key);
    request =
        Future<List<Track>>(() async {
          List<Track>? rows;
          if (!refresh && await file.exists()) {
            try {
              rows = await _read(file.path);
            } on Exception {
              /* Truncated or obsolete cache. */
            }
          }
          if (!valid()) throw StateError('歌单已更新');
          final network = rows == null;
          rows ??= await fetch();
          if (!valid()) throw StateError('歌单已更新');
          final list = List<Track>.unmodifiable(rows);
          if (network) {
            try {
              final staged = await _write(file.path, list);
              if (valid()) {
                await staged.rename(file.path);
              } else {
                await staged.delete();
              }
            } on FileSystemException {
              /* Keep the verified in-memory copy on disk pressure. */
            }
          }
          if (!valid()) throw StateError('歌单已更新');
          final subscriber = _subscribers.remove(key);
          if (subscriber != null) {
            _memory[key] = list;
            _merged = null;
            subscriber(list);
          }
          return list;
        }).whenComplete(() {
          if (valid()) {
            _requests.remove(key);
            _subscribers.remove(key);
          }
        });
    return _requests[key] = request;
  }

  static Future<List<Track>> _read(String file) => Isolate.run(() {
    final decoded = jsonDecode(File(file).readAsStringSync());
    return (decoded as List).whereType<Json>().map(Track.fromJson).toList();
  });
  static Future<File> _write(String name, List<Track> rows) => Isolate.run(() {
    final staged = File('$name.${DateTime.now().microsecondsSinceEpoch}.part');
    staged.parent.createSync(recursive: true);
    try {
      staged.writeAsStringSync(jsonEncode(rows));
      return staged;
    } catch (_) {
      if (staged.existsSync()) staged.deleteSync();
      rethrow;
    }
  });
}
