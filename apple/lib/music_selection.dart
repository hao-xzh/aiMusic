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
  'textures': ['textures', 'texture', 'tags'],
  'quality_words': ['quality_words', 'qualityWords', 'tags'],
  'vocal_types': ['vocal_types', 'vocalTypes', 'vocalType'],
  'ref_styles': ['ref_styles', 'refStyles', 'styles', 'genre', 'genres'],
};

Json selectionStyle(Json args) =>
    args['style'] is Json ? args['style'] as Json : const {};

String? selectionEnergy(Track track) {
  final energy = track.extra['energy'];
  if (energy is String) {
    final value = energy.trim().toLowerCase();
    if (const {'low', 'mid_low', 'mid', 'mid_high', 'high'}.contains(value)) {
      return value;
    }
  }
  if (energy is num && energy >= 0 && energy <= 1) {
    if (energy < .3) return 'low';
    if (energy < .45) return 'mid_low';
    if (energy <= .62) return 'mid';
    if (energy < .8) return 'mid_high';
    return 'high';
  }
  return null;
}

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
    ...selectionCatalogAliases(catalog),
  ].where(_catalogAliasIsSpecific).map(selectionKey).toSet();
}

List<String> selectionCatalogAliases(Json catalog) =>
    selectionTerms(catalog['aliases']).where(_catalogAliasIsSpecific).toList();

bool _catalogAliasIsSpecific(String name) {
  const generic = {
    'music',
    'song',
    'songs',
    'album',
    'soundtrack',
    'ost',
    'musical',
    'movie',
    'film',
    'game',
    'anime',
    'original',
    'motion',
    'picture',
    'score',
    'cast',
    'recording',
    'broadway',
    'deluxe',
    'edition',
    'version',
    'series',
    'a',
    'an',
    'the',
  };
  const genericCjk = {
    '音乐',
    '歌曲',
    '专辑',
    '原声',
    '原声带',
    '音乐剧',
    '电影',
    '影视',
    '游戏',
    '动漫',
    '作品',
    '系列',
  };
  final key = selectionKey(name);
  if (key.isEmpty || genericCjk.contains(key)) return false;
  final words = RegExp(
    r'[a-z0-9]+',
  ).allMatches(name.toLowerCase()).map((part) => part.group(0)!).toList();
  if (words.isEmpty ||
      RegExp(r'[^a-z0-9]', caseSensitive: false).hasMatch(key)) {
    return true;
  }
  final distinctive = words.where((word) => !generic.contains(word)).length;
  return distinctive > 0 &&
      (words.length == 1 || words.length > 3 || distinctive > 1);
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

List<String> selectionExcludes(Json args) => [
  ...selectionTerms(args['exclude_terms']),
  ...selectionTerms(selectionStyle(args)['avoid_tags']),
].map(selectionKey).where((term) => term.isNotEmpty).toSet().toList();

Map<String, Set<String>> selectionDimensions(
  Json args, {
  bool includeStyle = true,
}) {
  final style = includeStyle ? selectionStyle(args) : const {};
  final dimensions = <String, Set<String>>{};
  for (final key in selectionFields.keys) {
    final terms = [
      ...selectionTerms(args[key]),
      ...selectionTerms(style[key]),
    ].map(selectionMetadataTerm).where((term) => term.isNotEmpty).toSet();
    if (terms.isNotEmpty) dimensions[key] = terms;
  }
  return dimensions;
}

bool matchesStrictDimensions(
  Track track,
  Map<String, Set<String>> dimensions,
) => dimensions.entries
    .where((row) => row.key == 'genres' || row.key == 'languages')
    .every((row) => hasSelectionDimension(track, row.key, row.value));
