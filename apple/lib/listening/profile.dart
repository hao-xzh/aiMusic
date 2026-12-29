part of '../listening.dart';

typedef _TasteSlices = List<(Playlist, List<Track>)>;

class _TasteDigest implements Sink<Digest> {
  late Digest result;

  @override
  void add(Digest data) => result = data;

  @override
  void close() {}
}

String _tasteText(Object? value, [int limit = 96]) {
  if (value is! String) return '';
  final cleaned = value
      .replaceAll(RegExp(r'[\u0000-\u001f\u007f]'), ' ')
      .trim();
  return cleaned.characters.take(limit).toString();
}

List<String> _tags(Track track) => {
  for (final key in ['genres', 'tags', 'styles'])
    if (track.extra[key] is List)
      ...(track.extra[key] as List)
          .whereType<String>()
          .map((tag) => _tasteText(tag, 36))
          .where((tag) => tag.isNotEmpty),
}.take(12).toList();

String? _decade(Track song, int currentYear) {
  final raw = song.extra['releaseYear'] ?? song.extra['year'];
  final year = raw is num
      ? raw.toInt()
      : raw is String
      ? int.tryParse(raw)
      : null;
  if (year == null || year < 1900 || year > currentYear) return null;
  return year >= 2020 ? '2020-now' : '${year ~/ 10 * 10}s';
}

String _tasteSignature(_TasteSlices sources) {
  final result = _TasteDigest();
  final input = sha256.startChunkedConversion(result);
  final currentYear = DateTime.now().year;
  final named = [...sources]..sort((a, b) => a.$1.key.compareTo(b.$1.key));
  for (final (playlist, tracks) in named) {
    input.add(
      utf8.encode(
        jsonEncode([
          playlist.key,
          for (final track in tracks)
            [
              track.key,
              track.title,
              track.artist,
              track.album,
              _tags(track),
              _decade(track, currentYear),
            ],
        ]),
      ),
    );
    input.add(const [10]);
  }
  input.close();
  return result.result.toString();
}

Json _prepareTaste(_TasteSlices sources) {
  final library = <String, Track>{};
  for (final (_, tracks) in sources) {
    for (final track in tracks) {
      final key = track.extra['recordingId'];
      final identity = key is String && key.isNotEmpty
          ? 'recording:$key'
          : track.key;
      if (library.containsKey(identity)) continue;
      library[identity] = track;
    }
  }
  final currentYear = DateTime.now().year;
  final artistCounts = <String, int>{};
  final genreCounts = <String, int>{};
  final eraCounts = <String, int>{};
  final genreExamples = <String, List<String>>{};
  for (final track in library.values) {
    final artist = _tasteText(track.artist, 72);
    final title = _tasteText(track.title);
    if (artist.isNotEmpty) {
      artistCounts.update(artist, (count) => count + 1, ifAbsent: () => 1);
    }
    if (_decade(track, currentYear) case final era?) {
      eraCounts.update(era, (count) => count + 1, ifAbsent: () => 1);
    }
    for (final tag in _tags(track)) {
      genreCounts.update(tag, (count) => count + 1, ifAbsent: () => 1);
      if (title.isEmpty) continue;
      final examples = genreExamples.putIfAbsent(tag, () => []);
      final example = artist.isEmpty ? title : '$title · $artist';
      if (examples.length < 3 && !examples.contains(example)) {
        examples.add(example);
      }
    }
  }

  List<MapEntry<String, int>> ranked(Map<String, int> values) =>
      values.entries.toList()..sort((a, b) {
        final byCount = b.value.compareTo(a.value);
        return byCount == 0 ? a.key.compareTo(b.key) : byCount;
      });
  final count = library.length;
  final artists = ranked(artistCounts);
  final effectiveCount = math.max(1, count);
  return {
    'totalTrackCount': count,
    'genres': [
      for (final entry in ranked(genreCounts).take(10))
        {
          'tag': entry.key,
          'weight': entry.value / effectiveCount,
          'examples': genreExamples[entry.key] ?? const <String>[],
        },
    ],
    'eras': [
      for (final entry in ranked(eraCounts).take(8))
        {'label': entry.key, 'weight': entry.value / effectiveCount},
    ],
    'topArtists': [
      for (final entry in artists.take(10))
        {
          'name': entry.key,
          'affinity': (entry.value / math.max(3, count * .04)).clamp(0.0, 1.0),
        },
    ],
    'moods': const <String>[],
    'culturalContext': const <String>[],
    'taglines': const <String>[],
    'summary': artists.isEmpty
        ? '已分析 $count 首曲目'
        : _tasteText('资料库里，${artists.first.key} 出现最多', 30),
  };
}
