import 'core.dart' show Json, Track;
import 'music_taste_rules.dart';

/// One immutable snapshot per connected account pair. The editor keeps its
/// original text. A manual fact shadows, but never deletes, a conversation fact.
class MusicTaste {
  MusicTaste._(this.settingsKey, this.memory, this.facts);

  final String settingsKey;
  final Map<String, Json> memory;
  final Map<String, Json> facts;

  static String memoryKey(String settingsKey) =>
      settingsKey.replaceFirst('userFacts:', 'tasteMemory:');

  static int _stamp(Json row) =>
      row['updatedAt'] is num ? (row['updatedAt'] as num).toInt() : 0;

  static Map<String, Json> _byKey(Object? rows) {
    final result = <String, Json>{};
    if (rows is! List) return result;
    for (final row in rows.whereType<Json>()) {
      if (row case {
        'dimension': String dimension,
        'value': String value,
        'liked': bool _,
      }) {
        if (row['fromSettings'] == true) continue;
        final kind = dimension.trim().toLowerCase();
        final key = musicTasteKey(kind, value);
        if (kind.isEmpty || key.endsWith(':') || value.trim().isEmpty) continue;
        final previous = result[key];
        if (previous != null && _stamp(previous) > _stamp(row)) continue;
        result[key] = {...row, 'key': key, 'dimension': kind};
      }
    }
    return result;
  }

  /// Import unscoped memory into the current account, then persist canonical
  /// keys for each already-scoped account independently.
  static bool migrate(Json settings, String settingsKey) {
    final legacy = settings.remove('tastePreferences');
    if (legacy is List) {
      settings.putIfAbsent(memoryKey(settingsKey), () => legacy);
    }
    var changed = legacy is List;
    final keys = settings.keys.where((key) => key.startsWith('tasteMemory:'));
    for (final key in keys) {
      final rows = settings[key];
      if (rows is! List) continue;
      final normalized = _byKey(rows).values.toList();
      if (rows.length == normalized.length &&
          normalized.indexed.every((entry) {
            final (index, row) = entry;
            final previous = rows[index];
            return previous is Json &&
                row['key'] == previous['key'] &&
                row['dimension'] == previous['dimension'];
          })) {
        continue;
      }
      settings[key] = normalized;
      changed = true;
    }
    return changed;
  }

  factory MusicTaste.read(Json settings, String key) {
    final memory = _byKey(settings[memoryKey(key)]);
    final text = settings[key];
    final stamp = settings['$key.updatedAt'];
    final facts = <String, Json>{
      ...memory,
      if (text is String && text.isNotEmpty)
        for (final fact in musicSettingsFacts(text, stamp is int ? stamp : 0))
          fact['key'] as String: fact,
    };
    return MusicTaste._(key, memory, facts);
  }

  late final List<Json> ordered = facts.values.toList()
    ..sort((a, b) => _stamp(b).compareTo(_stamp(a)));

  late final Set<String> _blocked = {
    for (final fact in facts.values)
      if (fact['dimension'] == 'artist' && fact['liked'] == false)
        musicTasteValue('artist', fact['value'] as String),
  };

  bool avoids(String artist) =>
      _blocked.contains(musicTasteValue('artist', artist));

  bool allows(
    Track track, {
    Iterable<String> requestedArtists = const [],
    bool specificallyRequested = false,
    Set<String>? credits,
  }) {
    if (specificallyRequested || _blocked.isEmpty) return true;
    for (final artist in credits ?? musicArtistKeys(track.artist)) {
      if (_blocked.contains(artist) &&
          !requestedArtists.any(
            (name) => musicTasteValue('artist', name) == artist,
          )) {
        return false;
      }
    }
    return true;
  }

  late final Set<String> _dimensions = {
    for (final row in facts.values) row['dimension'] as String,
  };

  // The absence of metadata is neutral. A conditional preference is read by
  // the model only. It must never become an unconditional ban or genre tag.
  double score(Track track, Set<String> credits, Set<String> genres) {
    if (facts.isEmpty) return 0;
    var liked = false;
    bool matches(String kind, String value) {
      final match = facts[musicTasteKey(kind, value)];
      if (match == null) return false;
      if (match['liked'] == false) return true;
      liked = true;
      return false;
    }

    if (_dimensions.contains('artist')) {
      for (final artist in credits) {
        if (matches('artist', artist)) return -1;
      }
    }
    if (_dimensions.contains('genre')) {
      for (final genre in genres) {
        if (matches('genre', genre)) return -1;
      }
    }
    if (_dimensions.contains('track') && matches('track', track.title)) {
      return -1;
    }
    for (final kind in const ['language', 'vocal', 'category']) {
      if (!_dimensions.contains(kind)) continue;
      final raw =
          track.extra[kind] ??
          track.extra[switch (kind) {
            'vocal' => 'vocalType',
            'category' => 'categories',
            _ => 'languages',
          }] ??
          (kind == 'language' ? track.extra['vocalLanguage'] : null);
      if (raw is String && matches(kind, raw)) return -1;
      if (raw is List && raw.whereType<String>().any((v) => matches(kind, v))) {
        return -1;
      }
    }
    return liked ? 1 : 0;
  }

  /// Never serialize evidence, raw profile text, account IDs or source IDs
  /// into a background recommendation request.
  List<Json> summary({int limit = 8}) {
    int priority(Json row) {
      if (row['dimension'] == 'artist' && row['liked'] == false) return 0;
      if (row['fromSettings'] == true) return 1;
      if (row['dimension'] == 'listening_style') return 2;
      return 3;
    }

    final rows = ordered.toList()
      ..sort((a, b) {
        final byPriority = priority(a).compareTo(priority(b));
        return byPriority == 0 ? _stamp(b).compareTo(_stamp(a)) : byPriority;
      });
    return [
      for (final row in rows.take(limit))
        {
          'dimension': row['dimension'],
          'value': String.fromCharCodes(
            (row['value'] as String).runes.take(120),
          ),
          'liked': row['liked'],
        },
    ];
  }
}
