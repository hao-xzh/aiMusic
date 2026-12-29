part of '../player.dart';

class _Word {
  const _Word(this.text, this.start, this.end, {this.timingParts = const []});
  final String text;
  final int start, end;
  final List<_Word> timingParts;
}

typedef _MacTtmlVoice = ({String? agent, int start, int end, bool? trailing});
typedef _MacTtmlToken = ({
  String text,
  String? agent,
  (int, int)? interval,
  bool ruby,
});

class _Lyric {
  const _Lyric({
    required this.text,
    required this.start,
    required this.end,
    this.words = const [],
    this.isTtml = false,
    this.macText,
    this.macWords,
    this.macTtmlVoice,
    this.translation = '',
    this.roman = '',
    this.companions = const [],
    this.trailing = false,
    this.interlude = false,
  });

  final String text, translation, roman;
  final int start, end;
  final List<_Word> words;
  final bool isTtml;
  // Keep the source used by mobile and room exports separate from macOS TTML choices.
  final String? macText;
  final List<_Word>? macWords;
  final _MacTtmlVoice? macTtmlVoice;
  final List<_Lyric> companions;
  final bool trailing, interlude;

  _Lyric annotated({
    String? translation,
    String? roman,
    bool? trailing,
    List<_Lyric>? companions,
    _MacTtmlVoice? macTtmlVoice,
  }) => _Lyric(
    text: text,
    start: start,
    end: end,
    words: words,
    isTtml: isTtml,
    macText: macText,
    macWords: macWords,
    macTtmlVoice: macTtmlVoice ?? this.macTtmlVoice,
    translation: translation ?? this.translation,
    roman: roman ?? this.roman,
    companions: companions ?? this.companions,
    trailing: trailing ?? this.trailing,
  );

  bool get hasTranslation =>
      translation.isNotEmpty ||
      (_macPlayer && roman.isNotEmpty) ||
      companions.any((line) => line.hasTranslation);
}

final _lrcStamp = RegExp(r'\[(\d+):([0-5]?\d)(?:[.:](\d+))?\]');
final _lrcOffset = RegExp(
  r'\[(?:offset|offsetMs)\s*:\s*([+-]?\d+)\]|"offset"\s*:\s*([+-]?\d+)',
  caseSensitive: false,
);
final _timedHeader = RegExp(r'^\[(\d+),(\d+)\]');
final _wordHeader = RegExp(r'\((\d+),(\d+)(?:,-?\d+)?\)');

// A payload's owner controls its lifetime. A weak identity key lets room and
// player reuse decoded timings without extending the lifetime of the JSON.
final _lyricDocuments = Expando<Map<int, List<_Lyric>>>();
final _alternateLyricDocuments = Expando<List<_Lyric>>();

List<_Lyric> _readLyrics(Json payload, int duration) {
  final durations = _lyricDocuments[payload] ??= {};
  // The two word-synced sources already carry end times. Keep their identity
  // shared even if the dock and full player see different duration snapshots.
  final first = durations.values.firstOrNull;
  if (first != null && _alternateLyricDocuments[first] != null) return first;
  final cached = durations[duration];
  if (cached != null) return cached;
  final result = _parseLyrics(payload, duration);
  if (durations.length == 2) durations.remove(durations.keys.first);
  return durations[duration] = result;
}

List<_Lyric> _parseLyrics(Json payload, int duration) {
  final ttml = _readTtml(payload['ttml'] as String? ?? '');
  final yrc = _readYrc(payload['yrc'] as String? ?? '');
  final plainTranslation = _readLrc(
    payload['tlyric'] as String? ?? '',
    duration,
  );
  final wordTranslation = _readLrc(payload['ytlrc'] as String? ?? '', duration);
  final lrc = (ttml.isEmpty && yrc.isEmpty) || plainTranslation.isNotEmpty
      ? _readLrc(payload['lrc'] as String? ?? '', duration)
      : const <_Lyric>[];
  final source = ttml.isNotEmpty
      ? ttml
      : yrc.isNotEmpty
      ? yrc
      : lrc;
  if (source.isEmpty) return const [];

  // Match each sidecar on its own timeline first. A word's onset can be
  // much later than the corresponding LRC timestamp in the same recording.
  final lookup = _TranslationLookup();
  lookup.collect(
    lrc,
    plainTranslation.isEmpty && yrc.isEmpty
        ? wordTranslation
        : plainTranslation,
  );
  lookup.collect(
    yrc,
    wordTranslation.isEmpty && lrc.isEmpty ? plainTranslation : wordTranslation,
  );
  lookup.collect(ttml, const []);
  List<_Lyric> decorate(List<_Lyric> lines) => _decorateLyrics(lines, lookup, [
    if (!identical(lines, yrc) && wordTranslation.isNotEmpty) wordTranslation,
    if (!identical(lines, lrc) && plainTranslation.isNotEmpty) plainTranslation,
  ]);
  final document = decorate(source);
  if (_macPlayer && ttml.isNotEmpty && yrc.isNotEmpty) {
    _alternateLyricDocuments[document] = decorate(yrc);
  }
  return document;
}

List<_Lyric> _decorateLyrics(
  List<_Lyric> source,
  _TranslationLookup lookup,
  List<List<_Lyric>> fallback,
) {
  final lyrics = <_Lyric>[];
  var previousEnd = 0;
  for (final line in source) {
    if (line.start - previousEnd > (lyrics.isEmpty ? 4000 : 9000)) {
      lyrics.add(
        _Lyric(
          text: '•••',
          start: previousEnd,
          end: line.start,
          interlude: true,
        ),
      );
    }
    lyrics.add(lookup.complete(line, source, fallback));
    previousEnd = math.max(previousEnd, line.end);
    for (final companion in line.companions) {
      previousEnd = math.max(previousEnd, companion.end);
    }
  }
  return List.unmodifiable(lyrics);
}

int _offsetFor(String raw) {
  final match = _lrcOffset.firstMatch(raw);
  return int.tryParse(match?.group(1) ?? match?.group(2) ?? '') ?? 0;
}

List<_Lyric> _readLrc(String raw, int duration) {
  final starts = <(int, String)>[];
  final offset = _offsetFor(raw);
  for (final row in raw.split('\n')) {
    final stamps = _lrcStamp.allMatches(row).toList();
    if (stamps.isEmpty) continue;
    final text = row.substring(stamps.last.end).trim();
    if (text.isEmpty) continue;
    for (final stamp in stamps) {
      final minute = int.parse(stamp[1]!);
      final second = int.parse(stamp[2]!);
      final fraction = (stamp[3] ?? '').padRight(3, '0').substring(0, 3);
      final start = (minute * 60 + second) * 1000 + int.parse(fraction);
      starts.add((math.max(0, start + offset), text));
    }
  }
  starts.sort((a, b) => a.$1.compareTo(b.$1));
  return [
    for (var i = 0; i < starts.length; i++)
      _Lyric(
        text: starts[i].$2,
        start: starts[i].$1,
        end: i + 1 < starts.length
            ? starts[i + 1].$1
            : math.max(duration, starts[i].$1 + 3000),
      ),
  ];
}

// A translation can only belong to one voice. Equal-distance candidates
// and simultaneous vocal lines need text evidence, never a row number.
_Lyric? _uniqueNearest(List<_Lyric> lines, int start, int tolerance) {
  var low = 0, high = lines.length;
  while (low < high) {
    final middle = (low + high) ~/ 2;
    if (lines[middle].start < start) {
      low = middle + 1;
    } else {
      high = middle;
    }
  }
  final left = low > 0 ? start - lines[low - 1].start : tolerance + 1;
  final right = low < lines.length ? lines[low].start - start : tolerance + 1;
  if (left == right || math.min(left, right) > tolerance) return null;
  final i = left < right ? low - 1 : low;
  final line = lines[i];
  if ((i > 0 && lines[i - 1].start == line.start) ||
      lines.elementAtOrNull(i + 1)?.start == line.start) {
    return null;
  }
  return line;
}

class _TranslationLookup {
  static final _punctuation = RegExp(r'[^\p{L}\p{Nd}]+', unicode: true);
  final _matched = <_Lyric, String>{};
  final _byText = <(bool, String), List<_Lyric>>{};
  final _originals = <_Lyric, String>{};

  String _key(String text) => text.toLowerCase().replaceAll(_punctuation, '');

  String? _atTime(
    _Lyric line,
    List<_Lyric> source,
    List<_Lyric> translation,
    int range,
  ) {
    final row = _uniqueNearest(translation, line.start, range);
    if (row == null || _uniqueNearest(source, row.start, range) != line) {
      return null;
    }
    if (!_lyricHasLettersOrDigits.hasMatch(row.text)) return null;
    // A sidecar already matched on its native timeline must not be used
    // again for a different sentence just because its onset is close.
    final original = _key(line.text);
    if ((_originals[row] ??= original) != original) return null;
    return row.text;
  }

  void collect(List<_Lyric> source, List<_Lyric> translation) {
    void save(_Lyric line, bool backing) {
      final text = line.translation.isNotEmpty
          ? line.translation
          : translation.isEmpty || backing
          ? null
          : _atTime(line, source, translation, 500);
      if (text == null) return;
      final key = _key(line.text);
      if (key.isEmpty || _key(text) == key) return;
      _matched[line] = text;
      (_byText[(backing, key)] ??= []).add(line);
    }

    for (final line in source) {
      save(line, false);
      for (final backing in line.companions) {
        save(backing, true);
      }
    }
  }

  String? _sameWords(_Lyric line, bool backing) {
    if (_byText.isEmpty) return null;
    final key = _key(line.text);
    final rows = _byText[(backing, key)];
    if (rows == null) return null;
    // As on Android, only reuse a distant refrain when every known
    // occurrence of that complete phrase has the same translation.
    final nearby = <String>{};
    final all = <String>{};
    for (final row in rows) {
      final text = _matched[row]!;
      all.add(text);
      if ((row.start - line.start).abs() <= 2000) nearby.add(text);
    }
    if (nearby.length == 1) return nearby.single;
    return key.length >= 6 && all.length == 1 ? all.single : null;
  }

  _Lyric complete(
    _Lyric line,
    List<_Lyric> source,
    List<List<_Lyric>> fallback,
  ) {
    var text = line.translation.isNotEmpty
        ? line.translation
        : _matched[line] ?? _sameWords(line, false);
    if (text == null) {
      for (final sidecar in fallback) {
        final candidate = _atTime(line, source, sidecar, 250);
        if (candidate != null && _key(candidate) != _key(line.text)) {
          text = candidate;
          break;
        }
      }
    }
    List<_Lyric>? companions;
    for (final (i, child) in line.companions.indexed) {
      if (child.translation.isNotEmpty) continue;
      final translated = _sameWords(child, true);
      if (translated == null) continue;
      (companions ??= line.companions.toList())[i] = child.annotated(
        translation: translated,
      );
    }
    if (companions == null && (text == null || text == line.translation)) {
      return line;
    }
    return line.annotated(translation: text, companions: companions);
  }
}

List<_Lyric> _readYrc(String raw) {
  final lines = <_Lyric>[];
  final offset = _offsetFor(raw);
  for (final rawLine in raw.split('\n')) {
    final row = rawLine.trim();
    final header = _timedHeader.firstMatch(row);
    if (header == null) continue;
    final sourceStart = int.parse(header[1]!);
    final start = math.max(0, sourceStart + offset);
    final source = row.substring(header.end);
    final marks = _wordHeader.allMatches(source).toList();
    final words = <_Word>[];
    for (var i = 0; i < marks.length; i++) {
      final mark = marks[i];
      final end = i + 1 < marks.length ? marks[i + 1].start : source.length;
      final prefix = i == 0 ? source.substring(0, mark.start) : '';
      final text = prefix + source.substring(mark.end, end);
      final onset = math.max(0, int.parse(mark[1]!) + offset);
      if (text.isNotEmpty) {
        words.add(_Word(text, onset, onset + int.parse(mark[2]!)));
      }
    }
    if (words.isEmpty) continue;
    final end = words.fold(
      math.max(start, sourceStart + offset + int.parse(header[2]!)),
      (latest, word) => math.max(latest, word.end),
    );
    final text = words.map((word) => word.text).join();
    if (text.trim().isEmpty) continue;
    lines.add(_Lyric(text: text, start: start, end: end, words: words));
  }
  lines.sort((a, b) => a.start.compareTo(b.start));
  final voices = <_Lyric>[];
  for (final line in lines) {
    final previous = voices.lastOrNull;
    if (previous != null &&
        line.start < previous.end &&
        RegExp(r'^(?:\([^\n]+\)|（[^\n]+）)$').hasMatch(line.text.trim())) {
      voices[voices.length - 1] = previous.annotated(
        companions: [...previous.companions, line],
      );
    } else {
      voices.add(
        line.annotated(
          trailing:
              previous != null &&
              line.start - previous.start < 80 &&
              !previous.trailing,
        ),
      );
    }
  }
  return voices;
}

String? _attribute(XmlElement node, String name) {
  for (final attribute in node.attributes) {
    if (attribute.name.local == name) return attribute.value;
  }
  return null;
}

int? _ttmlTime(String? value) {
  final raw = value?.trim();
  if (raw == null || raw.isEmpty) return null;
  if (raw.endsWith('ms')) {
    return double.tryParse(raw.substring(0, raw.length - 2))?.round();
  }
  if (raw.endsWith('s')) {
    final seconds = double.tryParse(raw.substring(0, raw.length - 1));
    return seconds == null ? null : (seconds * 1000).round();
  }
  final parts = raw.split(':').map(double.tryParse).toList();
  if (parts.any((number) => number == null) || parts.length > 3) return null;
  var seconds = 0.0;
  for (final part in parts) {
    seconds = seconds * 60 + part!;
  }
  return (seconds * 1000).round();
}

List<_Lyric> _readTtml(String raw) {
  if (raw.trim().isEmpty) return const [];
  XmlDocument document;
  try {
    document = XmlDocument.parse(raw);
  } on XmlException {
    return const [];
  }
  final agents = <String, bool>{};
  final macAgents = <String, bool>{};
  final groupAgents = <String>{};
  final translations = <String, Set<String>>{};
  final roman = <String, Set<String>>{};
  final elements = document.descendants.whereType<XmlElement>();
  for (final element in elements) {
    final name = element.name.local;
    if (name == 'agent' && _attribute(element, 'type') == 'group') {
      final id = _attribute(element, 'id');
      if (id != null) groupAgents.add(id);
    }
    final entries = name == 'translation'
        ? translations
        : name == 'transliteration'
        ? roman
        : null;
    if (entries == null) continue;
    for (final text in element.childElements.where(
      (child) => child.name.local == 'text',
    )) {
      final reference = _attribute(text, 'for')?.replaceFirst('#', '');
      final value = text.innerText.trim();
      if (reference != null && value.isNotEmpty) {
        entries.putIfAbsent(reference, () => {}).add(value);
      }
    }
  }
  final result = <_Lyric>[];
  for (final node in elements) {
    if (node.name.local != 'p') continue;
    final start = _ttmlTime(_attribute(node, 'begin'));
    final end = _ttmlTime(_attribute(node, 'end'));
    if (start == null || end == null || end < start) continue;
    final agent = _attribute(node, 'agent');
    final trailing =
        agent != null &&
        !groupAgents.contains(agent) &&
        agents.putIfAbsent(agent, () => agents.length.isOdd);
    var line = _readTtmlVoice(node, start, end, trailing: trailing);
    if (_macPlayer) {
      line = _resolveMacTtmlSides(line, macAgents, groupAgents);
    }
    final key = _attribute(node, 'key') ?? _attribute(node, 'id');
    if (line.text.trim().isNotEmpty) {
      final text = <String>{
        if (line.translation.isNotEmpty) line.translation,
        ...?translations[key],
      }.join('\n');
      final romanized = <String>{
        if (line.roman.isNotEmpty) line.roman,
        ...?roman[key],
      }.join('\n');
      result.add(line.annotated(translation: text, roman: romanized));
    } else {
      result.addAll(line.companions);
    }
  }
  return result..sort((a, b) => a.start.compareTo(b.start));
}

_Lyric _resolveMacTtmlSides(
  _Lyric line,
  Map<String, bool> sides,
  Set<String> groups, {
  bool inheritedSide = false,
}) {
  final voice = line.macTtmlVoice!;
  final agent = voice.agent;
  final trailing = agent == null
      ? inheritedSide
      : !groups.contains(agent) &&
            sides.putIfAbsent(agent, () => sides.length.isOdd);
  return line.annotated(
    macTtmlVoice: (
      agent: agent,
      start: voice.start,
      end: voice.end,
      trailing: trailing,
    ),
    companions: [
      for (final child in line.companions)
        _resolveMacTtmlSides(child, sides, groups, inheritedSide: trailing),
    ],
  );
}

_Lyric _readTtmlVoice(
  XmlElement element,
  int start,
  int end, {
  required bool trailing,
  (int, int)? macBackgroundParent,
}) {
  final words = <_Word>[];
  final companions = <_Lyric>[];
  final translations = <String>[];
  final roman = <String>[];
  final macVocals = <_MacTtmlToken>[];
  var timed = false;

  void visit(
    XmlNode node,
    int? onset,
    int? finish, {
    (int, int)? macInterval,
    String? macAgent,
    bool includeMacText = true,
  }) {
    if (node is XmlText) {
      final text = node.value.replaceAll(RegExp(r'\s+'), ' ');
      if (text.isNotEmpty &&
          (!node.value.contains('\n') || text.trim().isNotEmpty)) {
        words.add(
          _Word(
            text,
            onset ?? (words.lastOrNull?.end ?? start),
            finish ?? onset ?? (words.lastOrNull?.end ?? start),
          ),
        );
        timed |= onset != null && finish != null && finish > onset;
        if (includeMacText) {
          macVocals.add((
            text: text,
            agent: macAgent,
            interval: macInterval,
            ruby: false,
          ));
        }
      }
      return;
    }
    if (node is! XmlElement) return;
    final begin = _ttmlTime(_attribute(node, 'begin')) ?? onset;
    final endTime = _ttmlTime(_attribute(node, 'end')) ?? finish;
    switch (_attribute(node, 'role')) {
      case 'x-translation':
        final text = node.innerText.trim();
        if (text.isNotEmpty) translations.add(text);
      case 'x-roman':
        final text = node.innerText.trim();
        if (text.isNotEmpty) roman.add(text);
      case 'x-bg':
        final child = _readTtmlVoice(
          node,
          begin ?? start,
          endTime ?? end,
          trailing: trailing,
          macBackgroundParent: (start, end),
        );
        if (child.text.trim().isNotEmpty) companions.add(child);
      case null:
        final ownStart = _ttmlTime(_attribute(node, 'begin'));
        final ownEnd = _ttmlTime(_attribute(node, 'end'));
        final interval = ownStart != null && ownEnd != null && ownEnd > ownStart
            ? (ownStart, ownEnd)
            : macInterval;
        final agent = _macSingerId(node) ?? macAgent;
        final ruby = includeMacText && _attribute(node, 'ruby') == 'container';
        if (ruby) _readMacRuby(node, interval, agent, macVocals);
        for (final child in node.children) {
          visit(
            child,
            begin,
            endTime,
            macInterval: interval,
            macAgent: agent,
            includeMacText: includeMacText && !ruby,
          );
        }
    }
  }

  for (final node in element.children) {
    visit(node, null, null, includeMacText: _macPlayer);
  }
  if (words.isNotEmpty) {
    final first = words.first;
    words[0] = _Word(first.text.trimLeft(), first.start, first.end);
    final last = words.last;
    words[words.length - 1] = _Word(
      last.text.trimRight(),
      last.start,
      last.end,
    );
  }
  final onset = words
      .where((word) => word.end > word.start)
      .fold(start, (time, word) => math.min(time, word.start));
  final finish = words.fold(end, (time, word) => math.max(time, word.end));
  final macVoice = _macPlayer
      ? _macTtmlVoice(element, macVocals, macBackgroundParent, start, end)
      : null;
  return _Lyric(
    text: words.map((word) => word.text).join(),
    start: onset,
    end: finish,
    words: timed ? words : const [],
    isTtml: true,
    macText: _macPlayer
        ? macVocals.map((vocal) => vocal.text).join().trim()
        : null,
    macWords: macVoice == null
        ? null
        : _readMacTtmlWords(macVocals, (macVoice.start, macVoice.end)),
    macTtmlVoice: macVoice,
    translation: translations.join('\n'),
    roman: roman.join('\n'),
    companions: companions,
    trailing: trailing,
  );
}

String? _macSingerId(XmlElement element) {
  final id = _attribute(element, 'agent')?.trim();
  return id == null || id.isEmpty ? null : id;
}

_MacTtmlVoice _macTtmlVoice(
  XmlElement element,
  List<_MacTtmlToken> vocals,
  (int, int)? parent,
  int start,
  int end,
) {
  final singers = {
    for (final token in vocals)
      if (_lyricHasLettersOrDigits.hasMatch(token.text)) token.agent,
  };
  final agent =
      _macSingerId(element) ?? (singers.length == 1 ? singers.single : null);
  if (parent == null) {
    return (agent: agent, start: start, end: end, trailing: null);
  }

  final explicitStart = _ttmlTime(_attribute(element, 'begin'));
  final explicitEnd = _ttmlTime(_attribute(element, 'end'));
  int? first, last;
  for (final token in vocals) {
    final time = token.interval;
    if (time == null || token.text.trim().isEmpty) continue;
    first = math.min(first ?? time.$1, time.$1);
    last = math.max(last ?? time.$2, time.$2);
  }
  final begin =
      explicitStart ??
      (first != null && (explicitEnd == null || first < explicitEnd)
          ? first
          : parent.$1);
  final finish =
      explicitEnd ?? (last != null && last > begin ? last : parent.$2);
  return (
    agent: agent,
    start: begin,
    end: math.max(begin + 1, finish),
    trailing: null,
  );
}

void _readMacRuby(
  XmlElement node,
  (int, int)? fallback,
  String? agent,
  List<_MacTtmlToken> vocals,
) {
  final base = StringBuffer();
  int? onset, finish;
  for (final span in node.descendants.whereType<XmlElement>()) {
    switch (_attribute(span, 'ruby')) {
      case 'base':
        base.write(span.innerText);
      case 'text':
        final start = _ttmlTime(_attribute(span, 'begin'));
        final end = _ttmlTime(_attribute(span, 'end'));
        if (start != null && end != null && end > start) {
          onset = math.min(onset ?? start, start);
          finish = math.max(finish ?? end, end);
        }
    }
  }
  final text = base.toString().trim();
  if (text.isNotEmpty) {
    final time = onset != null && finish != null ? (onset, finish) : fallback;
    vocals.add((text: text, agent: agent, interval: time, ruby: true));
  }
}

List<_Word> _readMacTtmlWords(List<_MacTtmlToken> vocals, (int, int) lineTime) {
  final words = <_Word>[];
  final prefix = StringBuffer();
  for (final vocal in vocals) {
    final text = vocal.text;
    final interval = vocal.interval ?? (vocal.ruby ? lineTime : null);
    if (interval != null) {
      words.add(
        _Word(
          '$prefix$text',
          interval.$1,
          math.max(interval.$1 + 1, interval.$2),
        ),
      );
      prefix.clear();
    } else if (_lyricHasLettersOrDigits.hasMatch(text)) {
      // This line has incomplete vocal timing. The line clock can still be used.
      return const [];
    } else if (words.isEmpty) {
      prefix.write(text);
    } else {
      final previous = words.removeLast();
      words.add(_Word(previous.text + text, previous.start, previous.end));
    }
  }
  if (words.isEmpty) return words;
  final first = words.first;
  words[0] = _Word(first.text.trimLeft(), first.start, first.end);
  final last = words.last;
  words[words.length - 1] = _Word(last.text.trimRight(), last.start, last.end);
  return words;
}

List<_Lyric> _macVocalLines(List<_Lyric> lines, String artist) {
  // TTML already identifies backing vocals and singers on both platforms.
  if (lines.firstOrNull?.isTtml == true) {
    if (!_macPlayer) return lines;
    final voices = <_Lyric>[];
    for (final source in lines) {
      final line = _macTtmlLayoutLine(source);
      if ((line.macText ?? line.text).trim().isEmpty) {
        voices.addAll(line.companions);
      } else {
        voices.add(line);
      }
    }
    return _macVocalOrder(voices);
  }
  final artists = _macArtistNames(artist);
  if (lines.every((line) => line.words.isEmpty)) {
    final plain = _macApplyYrcHeadings(lines, artists);
    return plain.isEmpty ? lines : [for (final item in plain) item.lyric];
  }

  // The shared YRC parser may have bundled parenthetical lines with the
  // previous row. Start again with every original timed line for macOS.
  final source = _macVocalOrder([
    for (final line in lines) ...[
      line.annotated(trailing: false, companions: const []),
      for (final child in line.companions) child.annotated(trailing: false),
    ],
  ]);
  final grouped = _organizeMacYrcVoices(source, artists);
  return grouped.isEmpty ? lines : grouped;
}

_Lyric _macTtmlLayoutLine(_Lyric line) {
  final voice = line.macTtmlVoice;
  if (voice == null) return line;
  return _Lyric(
    text: line.text,
    start: voice.start,
    end: voice.end,
    words: line.words,
    macText: line.macText,
    macWords: line.macWords,
    translation: line.translation,
    roman: line.roman,
    trailing: voice.trailing ?? false,
    companions: [
      for (final child in line.companions) _macTtmlLayoutLine(child),
    ],
  );
}

List<_Lyric> _macVocalOrder(List<_Lyric> lines) {
  final ordered = lines.indexed.toList()
    ..sort((a, b) {
      final time = a.$2.start.compareTo(b.$2.start);
      return time != 0 ? time : a.$1.compareTo(b.$1);
    });
  return [for (final (_, line) in ordered) line];
}

const _macYrcSimultaneousMs = 80;
const _macYrcCompanionLimit = 2;
final _macLyricSpaces = RegExp(r'\s+');
final _macAdlibBrackets = RegExp(r'[（）()]');
typedef _MacYrcSinger = ({String singer, int length});
typedef _MacYrcVoice = ({_Lyric lyric, String? singer});

final _macYrcColonHeading = RegExp(
  r'^\s*[（(\[【]?\s*([^:：（()）\[\]【】]{1,24}?)\s*[）)\]】]?\s*[:：]\s*',
);
final _macYrcBracketHeading = RegExp(
  r'^\s*[（(\[【]\s*([^:：（()）\[\]【】]{1,24}?)\s*[）)\]】]\s*',
);

final _artistSeparator = RegExp(
  r'\s*[/、&,，;；]\s*|\s+(?:feat\.?|ft\.?)\s+',
  caseSensitive: false,
);
final _sectionHeading = RegExp(
  r'^(?:pre-?chorus|chorus|verse|hook|intro|outro|bridge|rap|interlude|refrain|副歌|主歌|前奏|间奏|間奏|尾奏|桥段|橋段|说唱|說唱|念白|独白|獨白)\d*$',
);
final _quotedHeading = RegExp(r'(?:说|說|道|问|問|讲|講|曰|喊|says|said|asks|asked)$');
final _nonArtistCharacter = RegExp(r'[^\p{L}\p{Nd}]', unicode: true);
final _nonHan = RegExp(r'[^\u3400-\u9fff]');
List<String> _macArtistNames(String text) => text
    .split(_artistSeparator)
    .map((name) => name.trim())
    .where((name) => name.isNotEmpty)
    .toList();

String? _macSingerKey(String raw, List<String> artists) {
  final key = raw.replaceAll(_macLyricSpaces, '').toLowerCase();
  final singer = switch (key) {
    '男' ||
    '男声' ||
    '男聲' ||
    '男生' ||
    '男唱' ||
    '男方' ||
    '男性' ||
    '♂' ||
    'm' ||
    'male' ||
    '男声部' ||
    '남자' => 'male',
    '女' ||
    '女声' ||
    '女聲' ||
    '女生' ||
    '女唱' ||
    '女方' ||
    '女性' ||
    '♀' ||
    'f' ||
    'female' ||
    '女声部' ||
    '여자' => 'female',
    '合' ||
    '合唱' ||
    '齐' ||
    '齐唱' ||
    '齊' ||
    '齊唱' ||
    '男女' ||
    '女男' ||
    '男女合' ||
    '男女合唱' ||
    '全体' ||
    '全體' ||
    'all' ||
    'both' ||
    'together' ||
    'duet' ||
    '合唱部分' ||
    '全員' ||
    '다같이' => 'all',
    'a' ||
    'b' ||
    'v1' ||
    'v2' ||
    'singer1' ||
    'singer2' ||
    '歌手1' ||
    '歌手2' => key,
    _ => null,
  };
  if (singer != null) return singer;
  final normalized = key.replaceAll(_nonArtistCharacter, '');
  final han = key.replaceAll(_nonHan, '');
  for (final (index, artist) in artists.indexed) {
    if ((normalized.isNotEmpty &&
            normalized ==
                artist.toLowerCase().replaceAll(_nonArtistCharacter, '')) ||
        (han.length >= 2 && han == artist.replaceAll(_nonHan, ''))) {
      return 'artist:$index';
    }
  }
  final names = _macArtistNames(raw);
  if (names.length > 1 &&
      names.every((name) {
        final who = _macSingerKey(name, artists);
        return who != null && who != 'all';
      })) {
    return 'all';
  }
  return null;
}

_MacYrcSinger? _macYrcSinger(String text, List<String> artists) {
  final colon = _macYrcColonHeading.firstMatch(text);
  final match = colon ?? _macYrcBracketHeading.firstMatch(text);
  if (match == null) return null;
  final key = match[1]!.replaceAll(_macLyricSpaces, '').toLowerCase();
  var singer = _macSingerKey(match[1]!, artists);
  if (singer == null &&
      colon != null &&
      text.substring(match.end).trim().isEmpty &&
      key.isNotEmpty &&
      !RegExp(r'^\d+$').hasMatch(key) &&
      !_sectionHeading.hasMatch(key) &&
      !_quotedHeading.hasMatch(key)) {
    singer = 'name:$key';
  }
  return singer == null ? null : (singer: singer, length: match.end);
}

List<_MacYrcVoice> _macApplyYrcHeadings(
  List<_Lyric> source,
  List<String> artists,
) {
  final labels = [for (final line in source) _macYrcSinger(line.text, artists)];
  final singers = {
    for (final label in labels)
      if (label != null && label.singer != 'all') label.singer,
  };
  if (singers.length < 2) {
    return [for (final line in source) (lyric: line, singer: null)];
  }

  final sides = <String, bool>{
    for (final (index, singer) in singers.indexed) singer: index.isOdd,
  };
  final voices = <_MacYrcVoice>[];
  String? currentSinger;
  for (final (index, line) in source.indexed) {
    final label = labels[index];
    if (label != null) currentSinger = label.singer;
    final previous = voices.lastOrNull?.lyric;
    final simultaneous =
        label == null &&
        line.words.isNotEmpty &&
        previous != null &&
        previous.words.isNotEmpty &&
        (line.start - previous.start).abs() < _macYrcSimultaneousMs;
    final singer = simultaneous ? null : currentSinger;
    final cleaned = label == null
        ? line
        : _withoutMacYrcHeading(line, label.length);
    if (cleaned != null) {
      voices.add((
        lyric: cleaned.annotated(trailing: sides[singer] ?? false),
        singer: singer,
      ));
    }
  }
  return voices;
}

_Lyric? _withoutMacYrcHeading(_Lyric line, int length) {
  final text = line.text.substring(length).trim();
  if (text.isEmpty) return null;
  final words = <_Word>[];
  var remaining = length;
  for (final group in line.words) {
    for (final word in group.timingPartsOrSelf) {
      if (remaining <= 0) {
        words.add(word);
      } else if (word.text.length > remaining) {
        words.add(_Word(word.text.substring(remaining), word.start, word.end));
        remaining = 0;
      } else {
        remaining -= word.text.length;
      }
    }
  }
  final start = math.max(line.start, words.firstOrNull?.start ?? line.start);
  return _Lyric(
    text: text,
    start: start,
    end: math.max(start + 1, line.end),
    words: words,
    translation: line.translation,
    roman: line.roman,
    companions: line.companions,
    trailing: line.trailing,
  );
}

List<_Lyric> _organizeMacYrcVoices(List<_Lyric> source, List<String> artists) {
  final ordered = _macApplyYrcHeadings(source, artists).indexed.toList()
    ..sort((a, b) {
      final time = a.$2.lyric.start.compareTo(b.$2.lyric.start);
      return time != 0 ? time : a.$1.compareTo(b.$1);
    });
  final primary = <_MacYrcVoice>[];
  final backgrounds = <_MacYrcVoice>[];
  int? clusterStart;
  var nextSide = false;
  for (final (_, voice) in ordered) {
    final line = voice.lyric;
    if (line.words.isEmpty) {
      primary.add(voice);
      continue;
    }
    if (_isMacParentheticalLine(line.text)) {
      backgrounds.add(voice);
      continue;
    }
    final (main, adlib) = _splitMacYrcAdlib(line);
    var trailing = line.trailing;
    if (clusterStart == null ||
        line.start - clusterStart >= _macYrcSimultaneousMs) {
      clusterStart = line.start;
    } else if (voice.singer == null &&
        _macComparableLyric(main.text) !=
            _macComparableLyric(primary.last.lyric.text)) {
      trailing = nextSide;
    }
    nextSide = !trailing;
    primary.add((
      lyric: main.annotated(
        trailing: trailing,
        companions: [
          ...main.companions,
          if (adlib != null) adlib.annotated(trailing: trailing),
        ],
      ),
      singer: voice.singer,
    ));
  }

  final orphans = <_Lyric>[];
  for (final background in backgrounds) {
    final index = _findMacYrcCompanionHost(background, primary);
    if (index == null ||
        primary[index].lyric.companions.length >= _macYrcCompanionLimit) {
      orphans.add(background.lyric);
      continue;
    }
    final host = primary[index];
    final trailing = background.singer == null
        ? host.lyric.trailing
        : background.lyric.trailing;
    primary[index] = (
      lyric: host.lyric.annotated(
        companions: [
          ...host.lyric.companions,
          background.lyric.annotated(trailing: trailing),
        ],
      ),
      singer: host.singer,
    );
  }
  return _macVocalOrder([for (final voice in primary) voice.lyric, ...orphans]);
}

bool _isMacParentheticalLine(String text) {
  final stripped = text.trim();
  if (stripped.length < 2) return false;
  return const {'(': ')', '（': '）', '[': ']', '【': '】'}[stripped[0]] ==
      stripped[stripped.length - 1];
}

String _macComparableLyric(String text) =>
    text.replaceAll(_macLyricSpaces, ' ').trim().toLowerCase();

int? _findMacYrcCompanionHost(
  _MacYrcVoice background,
  List<_MacYrcVoice> candidates,
) {
  final companion = background.lyric;
  final start = companion.words.firstOrNull?.start ?? companion.start;
  final end = _macYrcVoiceEnd(companion);
  int? bestIndex, bestScore;
  for (final (index, voice) in candidates.indexed) {
    final line = voice.lyric;
    final otherStart = line.words.firstOrNull?.start ?? line.start;
    final otherEnd = _macYrcVoiceEnd(line);
    final overlap =
        math.min<int>(end, otherEnd) - math.max<int>(start, otherStart);
    if (overlap <= 0) continue;
    final distance = ((start + end - otherStart - otherEnd) ~/ 2).abs();
    final sameSinger =
        background.singer != null &&
        voice.singer != null &&
        companion.trailing == line.trailing;
    final score = overlap * 10 - distance + (sameSinger ? 1000 : 0);
    if (bestScore == null || score > bestScore) {
      bestIndex = index;
      bestScore = score;
    }
  }
  return bestIndex;
}

int _macYrcVoiceEnd(_Lyric line) =>
    line.words.fold(line.end, (end, word) => math.max(end, word.end));

(_Lyric, _Lyric?) _splitMacYrcAdlib(_Lyric line) {
  final words = [for (final word in line.words) ...word.timingPartsOrSelf];
  final text = words.map((word) => word.text).join();
  final tail = text.trimRight();
  if (tail.length < 4 || !(tail.endsWith(')') || tail.endsWith('）'))) {
    return (line, null);
  }
  final open = math.max(text.lastIndexOf('('), text.lastIndexOf('（'));
  final close = tail.length - 1;
  if (open <= 0 ||
      close - open < 2 ||
      text.substring(0, open).trim().isEmpty ||
      _macAdlibBrackets.hasMatch(text.substring(open + 1, close))) {
    return (line, null);
  }

  var offset = 0;
  final mainWords = <_Word>[];
  final adlibWords = <_Word>[];
  for (final word in words) {
    final end = offset + word.text.length;
    if (end <= open) {
      mainWords.add(word);
    } else if (offset >= open) {
      adlibWords.add(word);
    } else {
      // A source timing atom crosses the split. Keep the original row.
      return (line, null);
    }
    offset = end;
  }
  if (mainWords.isEmpty || adlibWords.isEmpty) return (line, null);
  final mainEnd = mainWords.fold(
    line.start + 1,
    (end, word) => math.max(end, word.end),
  );
  final adlibStart = adlibWords.first.start;
  final adlibEnd = adlibWords.fold(
    adlibStart + 1,
    (end, word) => math.max(end, word.end),
  );
  return (
    _Lyric(
      text: text.substring(0, open).trim(),
      start: line.start,
      end: mainEnd,
      words: mainWords,
      translation: line.translation,
      roman: line.roman,
      companions: line.companions,
      trailing: line.trailing,
    ),
    _Lyric(
      text: text.substring(open),
      start: adlibStart,
      end: adlibEnd,
      words: adlibWords,
      trailing: line.trailing,
    ),
  );
}

// The dock needs only line boundaries and text, never a JSON copy of all
// word timings. Share the parsed lyric document with the full player.
List<(int, int, String)> dockLyricRows(Json payload, int durationMs) => [
  for (final line in _readLyrics(payload, durationMs))
    if (!line.interlude) (line.start, line.end, line.text),
];

List<Json> roomLyricRows(Json payload, int durationMs) => [
  for (final line in _readLyrics(payload, durationMs))
    if (!line.interlude)
      {
        'ms': line.start,
        'endMs': line.end,
        'text': line.text,
        if (line.translation.isNotEmpty) 'translation': line.translation,
        if (line.words.isNotEmpty)
          'words': [
            for (final word in line.words)
              {'ms': word.start, 'endMs': word.end, 'text': word.text},
          ],
      },
];
