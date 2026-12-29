import 'core.dart' show Track, Json;
import 'music_taste_rules.dart';

final _nonLabel = RegExp(r'[\s\p{P}\p{S}]', unicode: true);
String selectionKey(String input) =>
    input.toLowerCase().replaceAll(_nonLabel, '');

bool selectionArtistMatches(Track track, String artist) {
  final key = musicTasteValue('artist', artist);
  return key.isNotEmpty && musicArtistKeys(track.artist).contains(key);
}

List<String> selectionTerms(Object? row) => row is List
    ? row
          .whereType<String>()
          .map((value) => value.trim())
          .where((value) => value.isNotEmpty)
          .toList()
    : [];

Iterable<String> selectionTags(Track song, Iterable<String> keys) sync* {
  for (final key in keys) {
    final value = song.extra[key];
    if (value is String && value.trim().isNotEmpty) yield value;
    if (value is List) {
      yield* value.whereType<String>().where((tag) => tag.trim().isNotEmpty);
    }
  }
}

const selectionFields = <String, List<String>>{
  'genres': ['genres', 'genre', 'styles'],
  'languages': ['languages', 'language', 'vocalLanguage'],
  'moods': ['moods', 'mood', 'tags'],
  'scenes': ['scenes', 'scene', 'tags'],
};

String selectionMetadataTerm(String value) {
  final normalized = selectionKey(value);
  return const {
        '中文': 'chinese',
        '华语': 'chinese',
        'zh': 'chinese',
        'zhcn': 'mandarin',
        'cmn': 'mandarin',
        'yue': 'cantonese',
        '国语': 'mandarin',
        '普通话': 'mandarin',
        '英文': 'english',
        '英语': 'english',
        '粤语': 'cantonese',
        '广东话': 'cantonese',
        '日语': 'japanese',
        '日文': 'japanese',
        '韩语': 'korean',
        '韩文': 'korean',
      }[normalized] ??
      normalized;
}

Set<String> selectionCatalogNames(Json args) {
  final catalog = args['catalog'] is Json
      ? args['catalog'] as Json
      : const <String, dynamic>{};
  return [
    if (catalog['name'] is String) catalog['name'] as String,
    ...selectionTerms(catalog['aliases']),
  ].map(selectionKey).where((name) => name.isNotEmpty).toSet();
}

bool hasSelectionDimension(
  Track track,
  String dimension,
  Set<String> targets,
) => selectionTags(track, selectionFields[dimension]!)
    .map(selectionMetadataTerm)
    .any(
      (value) =>
          targets.contains(value) ||
          dimension == 'languages' &&
              targets.contains('chinese') &&
              const {
                'mandarin',
                'cantonese',
                'hakka',
                'minnan',
              }.contains(value),
    );

bool excludedFromSelection(Track track, List<String> excludes) => excludes.any(
  (term) => [
    track.title,
    track.artist,
    track.album,
    ...selectionTags(track, selectionFields.values.expand((fields) => fields)),
  ].any((text) => selectionKey(text).contains(term)),
);

List<String> selectionExcludes(Json args) => selectionTerms(
  args['exclude_terms'],
).map(selectionKey).where((term) => term.isNotEmpty).toList();

Map<String, Set<String>> selectionDimensions(Json args) => {
  for (final key in selectionFields.keys)
    if (selectionTerms(args[key]).isNotEmpty)
      key: selectionTerms(args[key]).map(selectionMetadataTerm).toSet(),
};

bool matchesStrictDimensions(
  Track track,
  Map<String, Set<String>> dimensions,
) => dimensions.entries
    .where((row) => row.key == 'genres' || row.key == 'languages')
    .every((row) => hasSelectionDimension(track, row.key, row.value));
