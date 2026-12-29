part of '../room.dart';

List<Json> _publishLyrics(Json source, int duration) {
  final result = <Json>[];
  var bytes = 2;
  for (final row in roomLyricRows(source, duration).take(800)) {
    row['text'] = _limited(_text(row['text']), 550);
    if (row['translation'] case final String translation) {
      row['translation'] = _limited(translation, 550);
    }
    final words = (row['words'] as List? ?? const [])
        .whereType<Json>()
        .toList();
    if (words.length <= 100 &&
        words.every((word) => _text(word['text']).length <= 120)) {
      row['words'] = words;
    } else {
      row.remove('words');
    }
    bytes += utf8.encode(jsonEncode(row)).length + 1;
    if (bytes > 210000) break;
    result.add(row);
  }
  return result;
}

String _lrcTime(int position) {
  final min = (position ~/ 60000).toString().padLeft(2, '0');
  final sec = (position ~/ 1000 % 60).toString().padLeft(2, '0');
  final millis = (position % 1000).toString().padLeft(3, '0');
  return '[$min:$sec.$millis]';
}

Json _lyricPayload(List<Json> lyrics) {
  final standard = StringBuffer(),
      translation = StringBuffer(),
      timed = StringBuffer();
  for (var index = 0; index < lyrics.length; index++) {
    final row = lyrics[index];
    final start = _integer(row['ms']);
    final text = _text(row['text']);
    if (text.isEmpty) continue;
    standard.writeln('${_lrcTime(start)}$text');
    if (_text(row['translation']) case final String line when line.isNotEmpty) {
      translation.writeln('${_lrcTime(start)}$line');
    }
    final end = _integer(row['endMs']);
    final next = index + 1 < lyrics.length
        ? _integer(lyrics[index + 1]['ms'])
        : start + 4000;
    final duration = math.max(1, (end > start ? end : next) - start);
    final words = (row['words'] as List? ?? const []).whereType<Json>().map((
      word,
    ) {
      final at = _integer(word['ms']);
      final finish = _integer(word['endMs']);
      final token = _text(word['text']);
      return finish <= at || token.isEmpty
          ? ''
          : '($at,${finish - at},0)$token';
    }).join();
    timed.writeln(
      '[$start,$duration]${words.isEmpty ? '($start,$duration,0)$text' : words}',
    );
  }
  return {
    'lrc': standard.toString(),
    'tlyric': translation.toString(),
    'yrc': timed.toString(),
  };
}
