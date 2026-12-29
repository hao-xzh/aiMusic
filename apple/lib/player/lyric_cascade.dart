part of '../player.dart';

class _LyricTimeline {
  _LyricTimeline(this._slots)
    : lines = _slots.map((slot) => slot.line).toList(growable: false) {
    _starts = lines.map(voiceStart).toList(growable: false);
    _ends = lines.map(voiceEnd).toList(growable: false);
    _duet = List.filled(lines.length, false);
    _preview = List.filled(lines.length, -1);
    _cues = List.filled(lines.length, 0);
    final ordered =
        [
          for (var i = 0; i < lines.length; i++)
            if (!lines[i].interlude && _ends[i] > _starts[i]) i,
        ]..sort((a, b) {
          final order = _starts[a].compareTo(_starts[b]);
          return order == 0 ? a.compareTo(b) : order;
        });
    final duetEnd = [..._ends];
    final next = List<int?>.filled(2, null);
    for (final index in ordered.reversed) {
      final side = _side(index);
      duetEnd[index] = math.min(duetEnd[index], next[side] ?? duetEnd[index]);
      next[side] = _starts[index];
    }
    final latestEnd = [-1, -1];
    final latestIndex = [-1, -1];
    for (final index in ordered) {
      final side = _side(index);
      _sides[side].add(index);
      if (latestEnd[1 - side] > _starts[index]) {
        _duet[index] = true;
        _preview[index] = math.min(index, latestIndex[1 - side]);
      }
      if (duetEnd[index] >= latestEnd[side]) {
        latestEnd[side] = duetEnd[index];
        latestIndex[side] = index;
      }
    }
    next.fillRange(0, 2, null);
    for (final index in ordered.reversed) {
      final side = _side(index);
      _duet[index] =
          _duet[index] ||
          (next[1 - side] != null && next[1 - side]! < duetEnd[index]);
      next[side] = _starts[index];
    }

    int? previousVocalEnd;
    for (var index = 0; index < lines.length; index++) {
      final line = lines[index];
      final start = _starts[index];
      var cue = start;
      if (!line.interlude) {
        final lead = words(line).isEmpty
            ? 250
            : previousVocalEnd == null
            ? 500
            : 480 +
                  ((start - previousVocalEnd).clamp(200, 750) - 200) *
                      270 /
                      550;
        previousVocalEnd = math.max(previousVocalEnd ?? 0, _ends[index]);
        if (index == 0 || lines[index - 1].interlude) {
          cue = math.max(0, start - lead.round());
        } else if (start == _starts[index - 1]) {
          cue = _cues[index - 1];
        } else {
          final interval = math.max(0, start - _starts[index - 1]);
          cue = start - math.min(lead.round(), (interval * .55).round());
        }
      }
      final earliest = index == 0
          ? 0
          : _cues[index - 1] + (start - _starts[index - 1]).clamp(0, 180);
      _cues[index] = math.max(cue, earliest);
    }
  }

  final List<_Lyric> lines;
  final List<_LyricSlot> _slots;
  late final List<int> _starts, _ends, _preview, _cues;
  late final List<bool> _duet;
  final _sides = <List<int>>[[], []];
  int? _position;
  var _selection = (slot: -1, last: -1);

  static List<_Lyric> layoutLines(List<_Lyric> source, String artist) {
    final lines = _macVocalLines(
      source.where((line) => !line.interlude).toList(growable: false),
      artist,
    );
    if (lines.isEmpty) return const [];
    final result = <_Lyric>[];
    void interlude(int start, int end) => result.add(
      _Lyric(text: '•••', start: start, end: end, interlude: true),
    );
    int firstVocal(_Lyric line) => line.companions.fold(
      voiceStart(line),
      (start, child) => math.min(start, voiceStart(child)),
    );
    final intro = firstVocal(lines.first);
    if (intro >= 4000) interlude(0, intro - 1);
    var sungThrough = 0;
    for (var index = 0; index < lines.length; index++) {
      final line = lines[index];
      result.add(line);
      sungThrough = line.companions.fold(
        math.max(sungThrough, voiceEnd(line)),
        (end, child) => math.max(end, voiceEnd(child)),
      );
      if (index + 1 < lines.length) {
        final next = firstVocal(lines[index + 1]);
        if (next - sungThrough > 9000) interlude(sungThrough + 1, next - 1);
      }
    }
    return result;
  }

  static List<_Word> words(_Lyric line) => line.macWords ?? line.words;

  static int voiceStart(_Lyric line) =>
      words(line).fold<int?>(null, (start, word) {
        return math.min(start ?? word.start, word.start);
      }) ??
      line.start;

  static int voiceEnd(_Lyric line) =>
      words(line).fold<int?>(null, (end, word) {
        final wordEnd = math.max(word.start + 1, word.end);
        return math.max(end ?? wordEnd, wordEnd);
      }) ??
      line.end;

  int start(int index) => _starts[index];
  int end(int index) => _ends[index];
  bool isActive(int index, int position) =>
      !lines[index].interlude &&
      position >= start(index) &&
      position <= end(index);
  bool isPast(int index, int position) =>
      !lines[index].interlude && position > end(index);
  bool isIndependent(int index) =>
      _duet[index] ||
      lines[index].companions.any(
        (child) => child.trailing != lines[index].trailing,
      );

  int _side(int index) => lines[index].trailing ? 1 : 0;

  int _upperBound(int count, int position, int Function(int) key) {
    var low = 0, high = count;
    while (low < high) {
      final middle = (low + high) ~/ 2;
      if (key(middle) <= position) {
        low = middle + 1;
      } else {
        high = middle;
      }
    }
    return low;
  }

  int _singing(List<int> side, int position) {
    final rank = _upperBound(
      side.length,
      position,
      (rank) => _starts[side[rank]],
    );
    if (rank == 0) return -1;
    final index = side[rank - 1];
    return position < _ends[index] ? index : -1;
  }

  ({int slot, int last}) follow(int position) {
    if (_position == position || lines.isEmpty) return _selection;
    _position = position;
    final left = _singing(_sides[0], position);
    final right = _singing(_sides[1], position);
    if (left >= 0 && right >= 0) {
      return _selection = (
        slot: math.min(left, right),
        last: math.max(left, right),
      );
    }
    final singing = math.max(left, right);
    if (singing >= 0 && _duet[singing]) {
      return _selection = (slot: singing, last: singing);
    }
    final cue = math.max(
      0,
      _upperBound(lines.length, position, (i) => _cues[i]) - 1,
    );
    final preview = _preview[cue];
    return _selection = (
      slot: position < _starts[cue] && preview >= 0 ? preview : cue,
      last: cue,
    );
  }

  int current(int position) {
    final index = follow(position).slot;
    return index >= 0 && !lines[index].interlude && position >= _cues[index]
        ? index
        : -1;
  }

  double focus(int index, double y) {
    final span = y > 0
        ? _slots[index].top - _slots[math.max(0, index - 1)].top
        : _slots[math.min(_slots.length - 1, index + 1)].top -
              _slots[index].top;
    final t = (1 - y.abs() / math.max(span, 1)).clamp(0.0, 1.0);
    return t * t * (3 - 2 * t);
  }

  double tempo(int index) {
    if (lines[index].interlude) return 1;
    int gap(int first) {
      if (first < 0 ||
          first + 1 >= lines.length ||
          lines[first].interlude ||
          lines[first + 1].interlude) {
        return 1 << 30;
      }
      final delta = _starts[first + 1] - _starts[first];
      return delta > 0 ? delta : 1 << 30;
    }

    bool short(int first) =>
        gap(first) <= 620 && !_duet[first] && !_duet[first + 1];
    final before = short(index - 1), after = short(index);
    if (before && (short(index - 2) || after) || after && short(index + 1)) {
      return 1.3;
    }
    return (480 / math.min(gap(index - 1), gap(index))).clamp(1.0, 2.25);
  }
}

// Timings from AmllNativeLyricColumn. Keep only the interrupted spring
// segments still visible in the 240 ms tail. Sampling a delayed trajectory
// avoids recording a new position for every line on every display refresh.
class _LyricCascade {
  static final _delays = () {
    final values = List<double>.filled(9, 0);
    var step = 40.0;
    for (var rank = 1; rank < values.length; rank++) {
      values[rank] = math.min(240.0, values[rank - 1] + step);
      step /= 1.05;
    }
    return values;
  }();

  final _history = <_LyricSpring>[];
  bool get active => _history.isNotEmpty;
  void clear() => _history.clear();
  double center(int now) => _history.last.x(now.toDouble());

  void shift(double delta) {
    // Move the coordinate system, preserving every spring's velocity and lag.
    for (final motion in _history) {
      motion.from += delta;
      motion.to += delta;
    }
  }

  static double delay(int rank, double tempo) =>
      _delays[rank.clamp(0, _delays.length - 1)] / tempo;

  void follow({
    required double to,
    required double offset,
    required int now,
    required int? anchor,
    required double tempo,
    required bool reset,
  }) {
    final last = _history.lastOrNull;
    final from = last?.x(now.toDouble()) ?? offset;
    final velocity = last?.velocity(now) ?? 0.0;
    if (reset) clear();
    last?.end = now;
    _history.removeWhere((m) => now - m.end! >= 240);
    _history.add(
      _LyricSpring(now, from, to, reset ? 0 : velocity, anchor, tempo),
    );
  }

  double offset(int index, int now) {
    final time = now.toDouble();
    var position = _history.last.x(time);
    for (var at = _history.length - 1; at >= 0; at--) {
      final motion = _history[at];
      final end = motion.end ?? now;
      if (now - end >= 240) break;
      final anchor = motion.anchor;
      if (anchor == null) continue;
      final rank = index - anchor;
      if (rank <= 0 || motion.to <= motion.from) continue;
      final delayed = time - delay(rank, motion.tempo);
      if (delayed < end) {
        position -= motion.x(end.toDouble()) - motion.x(delayed);
      }
    }
    return position;
  }

  bool settled(int now) {
    final last = _history.last;
    final t = now.toDouble();
    for (final motion in _history) {
      if (motion.anchor == null || motion.to <= motion.from) continue;
      final delayed = t - 240 / motion.tempo;
      if (motion == last) return (last.x(delayed) - last.to).abs() < .2;
      if (delayed < motion.end!) return false;
    }
    return (last.x(t) - last.to).abs() < .2;
  }
}

class _LyricSpring {
  _LyricSpring(
    this.start,
    this.from,
    this.to,
    double velocity,
    this.anchor,
    this.tempo,
  ) : omega = math.sqrt(320) * tempo,
      coefficient = velocity + math.sqrt(320) * tempo * (from - to);

  final int start;
  final int? anchor;
  int? end;
  double from, to;
  final double tempo, omega, coefficient;

  // Closed form of a critically damped spring, including incoming velocity.
  double x(double ms) {
    if (ms <= start) return from;
    final t = (ms - start) / 1000;
    return to + (from - to + coefficient * t) * math.exp(-omega * t);
  }

  double velocity(int ms) {
    final t = (ms - start) / 1000;
    return (coefficient - omega * (from - to + coefficient * t)) *
        math.exp(-omega * t);
  }
}
