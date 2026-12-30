part of '../player.dart';

final _lyricHasLettersOrDigits = RegExp(r'[\p{L}\p{Nd}]', unicode: true);
final _lyricHan = RegExp(r'\p{Script=Han}', unicode: true);
final _lyricKanaOrHangul = RegExp(
  r'[\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}]',
  unicode: true,
);
final _lyricWhitespace = RegExp(r'\s');
final _lyricSyllableSuffix = RegExp(r'[\s\x00-\x1f\x7f-\x9f]+$');
final _lyricAsciiWord = RegExp(r'[A-Za-z0-9]');
final _lyricCjk = RegExp(r'[\u4e00-\u9fff\u3040-\u30ff\uac00-\ud7af]');
final _lyricSyllableParentheses = RegExp(r'[()]');

FontWeight _macLyricWeight(String text) =>
    _lyricHan.hasMatch(text) && !_lyricKanaOrHangul.hasMatch(text)
    ? FontWeight.w600
    : FontWeight.w700;

bool _isMacAsciiFragment(String text) =>
    _lyricAsciiWord.hasMatch(text) && !_lyricCjk.hasMatch(text);

bool _isMacAsciiJoiner(String character) =>
    character == "'" ||
    character == '’' ||
    character == '-' ||
    _lyricHasLettersOrDigits.hasMatch(character);

bool _mergeMacLyricWords(String left, String right) {
  if (left.trim().isEmpty || right.isEmpty) return false;
  if (!_lyricAsciiWord.hasMatch(right) && !_lyricCjk.hasMatch(right)) {
    return true;
  }
  if (!_isMacAsciiFragment(left) || !_isMacAsciiFragment(right)) return false;
  final leftTail = left[left.length - 1];
  final rightHead = right[0];
  return !_lyricWhitespace.hasMatch(leftTail) &&
      !_lyricWhitespace.hasMatch(rightHead) &&
      (_isMacAsciiJoiner(leftTail) || _isMacAsciiJoiner(rightHead));
}

List<_Word> _macLyricWordGroups(List<_Word> source) {
  final groups = <_Word>[];
  for (final word in source) {
    if (word.text.isEmpty) continue;
    final previous = groups.lastOrNull;
    if (previous == null || !_mergeMacLyricWords(previous.text, word.text)) {
      groups.add(word);
      continue;
    }
    final start = math.min(previous.start, word.start);
    groups[groups.length - 1] = _Word(
      previous.text + word.text,
      start,
      math.max(start + 1, math.max(previous.end, word.end)),
      timingParts: [...previous.timingPartsOrSelf, ...word.timingPartsOrSelf],
    );
  }
  return groups;
}

extension on _Word {
  List<_Word> get timingPartsOrSelf =>
      timingParts.isEmpty ? [this] : timingParts;
}

String _macSyllableText(String text) {
  final trimmed = text.replaceFirst(_lyricSyllableSuffix, '');
  if (trimmed.isEmpty) return text;
  final visible = trimmed.replaceAll(_lyricSyllableParentheses, '');
  return visible.isNotEmpty && trimmed.length != text.length
      ? '$visible\u2009'
      : visible;
}

List<String> _macPlainLyricGroups(String text) {
  final groups = <String>[];
  var offset = 0;
  while (offset < text.length) {
    final start = offset;
    if (_lyricCjk.hasMatch(text[offset])) {
      offset++;
    } else {
      while (offset < text.length &&
          !_lyricWhitespace.hasMatch(text[offset]) &&
          !_lyricCjk.hasMatch(text[offset])) {
        offset++;
      }
    }
    while (offset < text.length && _lyricWhitespace.hasMatch(text[offset])) {
      offset++;
    }
    groups.add(text.substring(start, offset));
  }
  return groups;
}

typedef _LyricGlyphSpan = ({_Word word, int start, int end});
typedef _MacLyricLayout = ({String text, List<_LyricGlyphSpan> words});
typedef _LyricGroupWidths = Map<(String, TextStyle, TextScaler), double>;

_MacLyricLayout _macLyricLayout(
  String sourceText,
  List<_Word> timings,
  double width,
  TextStyle style,
  TextScaler scaler,
  _LyricGroupWidths? groupWidths,
) {
  final words = _macLyricWordGroups(timings);
  final groups = words.isEmpty
      ? _macPlainLyricGroups(sourceText)
      : words.map((word) => _macSyllableText(word.text)).toList();
  final breaks = groups.length > 1 && !sourceText.contains('\n')
      ? _macLyricBreaks(groups, width, style, scaler, groupWidths)
      : const <int>{};
  final text = StringBuffer();
  final spans = <_LyricGlyphSpan>[];
  for (var index = 0; index < groups.length; index++) {
    if (breaks.contains(index)) text.write('\n');
    final group = groups[index];
    final start = text.length;
    text.write(breaks.contains(index + 1) ? group.trimRight() : group);
    if (words.isNotEmpty) {
      spans.add((word: words[index], start: start, end: text.length));
    }
  }
  return (text: text.toString(), words: spans);
}

Set<int> _macLyricBreaks(
  List<String> groups,
  double width,
  TextStyle style,
  TextScaler scaler,
  _LyricGroupWidths? groupWidths,
) {
  TextPainter? measurer;
  double measure(String group) {
    final painter = measurer ??= TextPainter(
      textDirection: TextDirection.ltr,
      textScaler: scaler,
    );
    painter.text = TextSpan(text: group, style: style);
    painter.layout();
    return painter.maxIntrinsicWidth;
  }

  final breaks = <int>{};
  var rowWidth = 0.0;
  for (var index = 0; index < groups.length; index++) {
    // Only the unbounded measurement is shared. Keep spaces and accumulate
    // the original group widths in order for this particular line.
    final group = groups[index];
    final groupWidth = groupWidths == null
        ? measure(group)
        : (groupWidths[(group, style, scaler)] ??= measure(group));
    if (rowWidth > 0 && rowWidth + groupWidth > width) {
      breaks.add(index);
      rowWidth = groupWidth;
    } else {
      rowWidth += groupWidth;
    }
  }
  measurer?.dispose();
  return breaks;
}

List<_LyricGlyphSpan> _macLyricPronunciationParts(
  _Word word,
  String visibleText,
  int textStart,
) {
  if (word.timingParts.length <= 1) return const [];
  final ordered = word.timingParts.indexed.toList()
    ..sort((a, b) {
      final byTime = a.$2.start.compareTo(b.$2.start);
      return byTime != 0 ? byTime : a.$1.compareTo(b.$1);
    });
  final parts = [for (final (_, part) in ordered) part];
  if (parts.any((part) => part.text.isEmpty || part.end <= part.start)) {
    return const [];
  }
  final pieces = parts.map((part) => _macSyllableText(part.text)).toList();
  final joined = pieces.join();
  // A line break trims the group's trailing display space. All vocal text
  // must still align exactly before restoring the source timing parts.
  if (joined != visibleText && joined.trimRight() != visibleText) {
    return const [];
  }

  final slices = <_LyricGlyphSpan>[];
  final prefix = <_Word>[];
  var start = textStart;
  var end = textStart;
  var sawPronunciation = false;
  for (var index = 0; index < pieces.length; index++) {
    final part = parts[index];
    final text = pieces[index];
    end = math.min(end + text.length, textStart + visibleText.length);
    if (_lyricHasLettersOrDigits.hasMatch(text) || _lyricCjk.hasMatch(text)) {
      if (sawPronunciation) {
        final previous = slices.last;
        start = previous.end;
        prefix.clear();
      }
      prefix.add(part);
      sawPronunciation = true;
      slices.add(_macLyricPronunciationSlice(prefix, start, end));
    } else {
      prefix.add(part);
      if (sawPronunciation) {
        slices[slices.length - 1] = _macLyricPronunciationSlice(
          prefix,
          start,
          end,
        );
      }
    }
  }
  if (slices.length <= 1 || slices.last.end != textStart + visibleText.length) {
    return const [];
  }
  // A source timestamp can land inside a combined glyph. Keep that word
  // intact so no isolated accent or half an emoji gets a separate mask.
  var offset = textStart;
  final boundaries = <int>{textStart};
  for (final cluster in visibleText.characters) {
    offset += cluster.length;
    boundaries.add(offset);
  }
  return slices.every((slice) => boundaries.contains(slice.end))
      ? slices
      : const [];
}

_LyricGlyphSpan _macLyricPronunciationSlice(
  List<_Word> parts,
  int start,
  int end,
) => (
  word: _Word(
    parts.map((part) => part.text).join(),
    parts.map((part) => part.start).reduce(math.min),
    parts.map((part) => part.end).reduce(math.max),
  ),
  start: start,
  end: end,
);
