part of '../engine.dart';

Future<Json> _mixFileIdentity(File source) async {
  final stat = await source.stat();
  if (stat.type != FileSystemEntityType.file || stat.size <= 0) {
    throw StateError('无法读取选择的本地素材。');
  }
  return {
    'path': source.path,
    'bytes': stat.size,
    'modified': stat.modified.microsecondsSinceEpoch,
  };
}

Future<bool> _sameMixFile(Json identity) async {
  final location = identity['path'];
  if (location is! String || !path.isAbsolute(location)) return false;
  try {
    final current = await _mixFileIdentity(File(location));
    return current['bytes'] == identity['bytes'] &&
        current['modified'] == identity['modified'];
  } on StateError {
    return false;
  } on FileSystemException {
    return false;
  }
}

({List<(int, int)> spans, String kind, bool instrumental}) _mixtapeTimedLyrics(
  Json lyrics,
) {
  final lines = <(int, int?, String)>[];
  var kind = 'timed_local_lyrics';
  if (lyrics['ttml'] case final String raw when raw.isNotEmpty) {
    try {
      for (final node in XmlDocument.parse(
        raw,
      ).descendants.whereType<XmlElement>()) {
        if (node.name.local != 'p') continue;
        final start = _mixTtmlMs(node.getAttribute('begin'));
        final end = _mixTtmlMs(node.getAttribute('end'));
        if (start != null && end != null && start >= 0 && end > start) {
          lines.add((start, end, node.innerText));
        }
      }
    } on XmlException {
      // Try the next available local format when the optional XML cannot be parsed.
    }
  }
  final offsetTag = RegExp(
    r'\[offset\s*:\s*([+-]?\d+)\]',
    caseSensitive: false,
  );
  int offsetOf(String raw) =>
      int.tryParse(offsetTag.firstMatch(raw)?.group(1) ?? '') ?? 0;
  if (lines.isEmpty && lyrics['yrc'] is String) {
    final yrc = lyrics['yrc'] as String;
    final offset = offsetOf(yrc);
    final header = RegExp(r'^\[(\d+),(\d+)\]');
    final tokens = RegExp(r'\((\d+),(\d+)(?:,-?\d+)?\)');
    for (final raw in yrc.split('\n')) {
      final row = raw.trim();
      final timed = header.firstMatch(row);
      if (timed == null) continue;
      final words = row.substring(timed.end);
      final marks = tokens.allMatches(words).toList();
      if (marks.isEmpty) continue;
      var first = int.parse(marks.first[1]!) + offset;
      var last = first;
      for (final mark in marks) {
        final at = int.parse(mark[1]!) + offset;
        first = math.min(first, at);
        last = math.max(last, at + int.parse(mark[2]!));
      }
      if (last > math.max(0, first)) {
        lines.add((math.max(0, first), last, words.replaceAll(tokens, '')));
      }
    }
  }
  if (lines.isEmpty && lyrics['lrc'] is String) {
    final lrc = lyrics['lrc'] as String;
    final offset = offsetOf(lrc);
    final timing = RegExp(r'\[(\d+):([0-5]?\d)(?:[.:](\d+))?\]');
    for (final row in lrc.split('\n')) {
      final stamps = timing.allMatches(row).toList();
      if (stamps.isEmpty) continue;
      final words = row.substring(stamps.last.end);
      for (final stamp in stamps) {
        final whole = int.parse(stamp[1]!) * 60 + int.parse(stamp[2]!);
        final tail = int.parse(
          (stamp[3] ?? '').padRight(3, '0').substring(0, 3),
        );
        lines.add((math.max(0, whole * 1000 + tail + offset), null, words));
      }
    }
    kind = 'estimated_local_lrc';
  }
  final units = RegExp(
    r"[\u3040-\u30ff\u3400-\u9fff\uac00-\ud7af]|[A-Za-z0-9']+",
  );
  final credits = RegExp(
    r'^\s*(?:作[词詞曲]|填[词詞]|[编編]曲|[製制]作人|[錄录]音|混音|原唱|演唱|lyrics?|composer|arranger|producer|written|mixing|vocals?)\s*(?:by)?\s*[:：]',
    caseSensitive: false,
  );
  final title = RegExp(r'^\S[^:：]{0,40}\s[-—–]\s.{1,40}$');
  lines.removeWhere((line) => !units.hasMatch(line.$3));
  lines.sort((a, b) => a.$1.compareTo(b.$1));
  var firstSung = 0;
  while (firstSung < lines.length &&
      (credits.hasMatch(lines[firstSung].$3) ||
          (firstSung == 0 &&
              lines[firstSung].$1 <= 1000 &&
              title.hasMatch(lines[firstSung].$3.trim())))) {
    firstSung++;
  }
  final sung = lines.skip(firstSung).toList();
  final instrumental =
      sung.isNotEmpty &&
      sung.length <= 2 &&
      sung.any(
        (line) => RegExp(
          r'^(?:此歌曲为没有填词的纯音乐|纯音乐|instrumental)\s*[。.]?$',
          caseSensitive: false,
        ).hasMatch(line.$3.trim()),
      );
  if (instrumental || sung.isEmpty) {
    return (
      spans: [],
      kind: instrumental ? 'instrumental' : 'unverified',
      instrumental: instrumental,
    );
  }

  final spacing = <double>[];
  for (var i = 0; i + 1 < sung.length; i++) {
    final line = sung[i];
    if (line.$2 != null) continue;
    final duration = sung[i + 1].$1 - line.$1;
    if (duration < 1000 || duration > 15000) continue;
    final count = units.allMatches(line.$3).length;
    if (count >= 3) {
      spacing.add((duration - 500) / count);
    }
  }
  spacing.sort();
  final pace = spacing.isEmpty
      ? 320
      : spacing[spacing.length ~/ 2].round().clamp(320, 700).toInt();
  final spans = <(int, int)>[];
  for (final (i, line) in sung.indexed) {
    var end = line.$2;
    if (end == null) {
      final guess = units.allMatches(line.$3).length * pace + 600;
      final next = sung.elementAtOrNull(i + 1)?.$1;
      end = next != null && next > line.$1
          ? math.min(next, line.$1 + guess)
          : line.$1 + guess;
    }
    if (spans.isNotEmpty && line.$1 - spans.last.$2 <= 600) {
      spans.last = (spans.last.$1, math.max(spans.last.$2, end));
    } else {
      spans.add((line.$1, end));
    }
  }
  return (spans: spans, instrumental: false, kind: kind);
}

int? _mixTtmlMs(String? value) {
  if (value == null) return null;
  if (value.endsWith('ms')) {
    final milliseconds = double.tryParse(value.substring(0, value.length - 2));
    return milliseconds?.isFinite == true ? milliseconds!.round() : null;
  }
  final parts = value.endsWith('s')
      ? [value.substring(0, value.length - 1)]
      : value.split(':');
  if (parts.length > 3) return null;
  var seconds = 0.0;
  for (final part in parts) {
    final number = double.tryParse(part);
    if (number == null || !number.isFinite || number < 0) return null;
    seconds = seconds * 60 + number;
  }
  return (seconds * 1000).round();
}

double? _numberFrom(dynamic value) =>
    value is num && value.isFinite ? value.toDouble() : null;
