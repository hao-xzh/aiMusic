part of '../engine.dart';

class _NormalTrack {
  const _NormalTrack({
    required this.duration,
    required this.features,
    required this.structure,
    required this.vocals,
    required this.instrumental,
  });

  final int duration;
  final Json? features;
  final Json? structure;
  final List<(int, int)> vocals;
  final bool instrumental;

  bool get vocalsKnown => instrumental || vocals.isNotEmpty;
  int? get lastVocal => instrumental ? null : vocals.lastOrNull?.$2;
  int? get firstVocal => instrumental ? null : vocals.firstOrNull?.$1;
}

class _NormalPlan {
  const _NormalPlan({
    required this.cut,
    required this.cue,
    required this.overlap,
    required this.vocalUntil,
    required this.vocalFrom,
    required this.structured,
  });

  final int cut;
  final int cue;
  final int overlap;
  final int? vocalUntil;
  final int? vocalFrom;
  final bool structured;
}

const _normalSilenceDrift = 150;
const _normalMinimumPlay = 30000;
const _normalPulseTolerance = 80;
const _normalMinimumOverlap = 2600;
const _normalVocalLead = 750;
const _normalVocalTail = 600;

// Necessary conditions only. The actual windows stay in _normalStructured.
// The incoming cue is never negative. For the outgoing side the planner
// checks truncated duration, then rounds and subtracts the drift allowance.
bool _normalHasVocalRoom(
  List<(int, int)> spans,
  int duration, {
  required bool incoming,
}) {
  if (spans.isEmpty) return false;
  if (incoming) {
    return spans.first.$1 >= _normalVocalLead + _normalMinimumOverlap;
  }
  final earliestEnd = spans.last.$2 + _normalVocalTail + _normalMinimumOverlap;
  return earliestEnd <= duration + 1;
}

enum _NormalRejection { pulse, harmony, loudness, score, noCandidate }

_NormalPlan? _planNormal(
  _NormalTrack a,
  _NormalTrack b, {
  required int position,
  required int playedFrom,
}) {
  final readyAt = position + 6000;
  final rejections = <_NormalRejection, int>{};
  final structured = _normalStructured(a, b, readyAt, playedFrom, rejections);
  if (structured != null) return structured;

  _NormalRejection? reason;
  var count = 0;
  for (final entry in rejections.entries) {
    if (entry.value > count) {
      reason = entry.key;
      count = entry.value;
    }
  }
  final mismatch = switch (reason) {
    _NormalRejection.pulse ||
    _NormalRejection.harmony ||
    _NormalRejection.loudness ||
    _NormalRejection.score => true,
    _ => false,
  };
  return _normalFallback(a, b, readyAt, mismatch);
}

_NormalPlan _normalWindow(
  _NormalTrack a,
  _NormalTrack b,
  int cut,
  int cue,
  int overlap, {
  required bool structured,
}) {
  final firstVocal = b.firstVocal;
  return _NormalPlan(
    cut: cut,
    cue: cue,
    overlap: overlap,
    vocalUntil: (a.lastVocal ?? cut).clamp(cut, cut + overlap).toInt(),
    vocalFrom: firstVocal != null && firstVocal < cue + overlap
        ? firstVocal
        : null,
    structured: structured,
  );
}

_NormalPlan? _normalStructured(
  _NormalTrack a,
  _NormalTrack b,
  int readyAt,
  int playedFrom,
  Map<_NormalRejection, int> rejections,
) {
  final sa = _NormalStructure.from(a);
  final sb = _NormalStructure.from(b);
  if (sa == null || sb == null || !a.vocalsKnown || !b.vocalsKnown) return null;

  final lastVocal = a.lastVocal;
  final firstVocal = b.firstVocal;
  final itemEnd = sa.duration.round();
  final endA = math.min(itemEnd, sa.lastSound.round());
  final endB = sb.lastSound.round();
  if (lastVocal != null && lastVocal >= endA ||
      firstVocal != null && (firstVocal < 0 || firstVocal >= endB)) {
    return null;
  }

  final audibleStart = math.max(0, sb.firstSound.round());
  final cue = math.max(0, audibleStart - 180);
  final earliestCut = math.max(
    math.max(0, playedFrom) + _normalMinimumPlay,
    readyAt,
  );
  final cleanA = lastVocal == null ? earliestCut : lastVocal + _normalVocalTail;
  final cleanB = firstVocal == null ? endB : firstVocal - _normalVocalLead;
  final plainEnd = math.min(endA, itemEnd - _normalSilenceDrift);
  final maxOverlap = math.min<int>(
    5500,
    math.min(
      plainEnd - math.max(earliestCut, cleanA),
      math.min(endB - _normalMinimumPlay, cleanB) - cue,
    ),
  );
  const minOverlap = _normalMinimumOverlap;
  if (maxOverlap < minOverlap) return null;

  final fadeOut = sa.fadeOutStart;
  final preferred = math.min<int>(
    maxOverlap,
    math.max(
      4200,
      math.max(
        fadeOut == null ? 0 : plainEnd - fadeOut.round(),
        sb.fadeInEnd.round() - audibleStart,
      ),
    ),
  );
  final durations = <int>{preferred, maxOverlap, 3000, 3600, 4800, minOverlap};
  // Keep both natural boundaries fixed. A change in overlap moves only A's cut.
  if (sa.beatsReliable && sb.beatsReliable) {
    final firstBeat = sb.beats.skipWhile((beat) => beat < cue).firstOrNull;
    if (firstBeat != null) {
      final offset = firstBeat.round() - cue;
      for (var i = sa.beats.length - 1; i >= 0; i--) {
        final overlap = plainEnd - sa.beats[i].round() + offset;
        if (overlap > maxOverlap) break;
        if (overlap > offset) durations.add(overlap);
      }
    }
  }

  void reject(_NormalRejection reason) {
    rejections.update(reason, (count) => count + 1, ifAbsent: () => 1);
  }

  int? bestOverlap;
  var bestScore = double.negativeInfinity;
  final key = _normalKeyCompatibility(sa, sb);
  for (final overlap in durations) {
    if (overlap < minOverlap || overlap > maxOverlap) continue;
    final cut = plainEnd - overlap;
    final end = cue + overlap;
    final drumsA = sa.meanPercussive(cut, plainEnd - 1);
    final drumsB = sb.meanPercussive(cue, end - 1);
    final bothRhythmic = (drumsA ?? 1) >= .08 && (drumsB ?? 1) >= .08;
    final pulseError = _normalPulseError(sa, sb, cut, cue, overlap);
    if (bothRhythmic && (pulseError == null || pulseError > 70)) {
      reject(_NormalRejection.pulse);
      continue;
    }

    final harmony = _normalCosine(
      sa.meanChroma(cut, plainEnd),
      sb.meanChroma(cue, end),
    );
    if (harmony < .54 || (key <= .3 && harmony < .72)) {
      reject(_NormalRejection.harmony);
      continue;
    }
    final loudA = sa.meanLoudness(cut, plainEnd);
    final loudB = sb.meanLoudness(cue, end);
    final loudAfter = sb.meanLoudness(end, end + overlap);
    final gap = math.max((loudA - loudB).abs(), (loudA - loudAfter).abs());
    if (math.min(loudA, math.min(loudB, loudAfter)) <= -50 || gap > 8) {
      reject(_NormalRejection.loudness);
      continue;
    }

    final pulse = 1 - ((pulseError ?? 70) / 70).clamp(0.0, 1.0);
    final tailSkip = (endA - plainEnd) / 1000;
    final quality =
        1.6 * harmony + .6 * key + .45 * pulse - .065 * gap - .12 * tailSkip;
    if (quality < .65) {
      reject(_NormalRejection.score);
      continue;
    }
    final score = quality - .08 * (overlap - preferred).abs() / 1000;
    if (score > bestScore) {
      bestScore = score;
      bestOverlap = overlap;
    }
  }
  if (bestOverlap == null) {
    reject(_NormalRejection.noCandidate);
    return null;
  }
  return _normalWindow(
    a,
    b,
    plainEnd - bestOverlap,
    cue,
    bestOverlap,
    structured: true,
  );
}

_NormalPlan? _normalFallback(
  _NormalTrack a,
  _NormalTrack b,
  int readyAt,
  bool mismatch,
) {
  final fa = a.features;
  final fb = b.features;
  final last = a.lastVocal;
  final first = b.firstVocal;
  final vocalEntry = _normalMs(fb?['vocalEntryS']);
  final headSilence = _normalMs(fb?['headSilenceS']);
  var cue = 0;
  if (headSilence != null &&
      _normalDurationAgrees(fb, b.duration) &&
      (fb?['vocalEntryS'] == null || vocalEntry != null)) {
    final skip = math.min(1800, headSilence.round() - 80);
    if (skip >= 220 &&
        (vocalEntry == null || vocalEntry.round() >= skip + 450) &&
        (first == null || first >= skip + 450)) {
      cue = skip;
    }
  }
  if (a.duration < 35000 || b.duration - cue < 35000) return null;

  final tailSilence = _normalMs(fa?['tailSilenceS']);
  final tailTrim = tailSilence != null && _normalDurationAgrees(fa, a.duration)
      ? (tailSilence.round() - 150).clamp(0, 8000).toInt()
      : 0;
  final protectedTail = last == null
      ? tailTrim
      : math.max(0, a.duration - last - 150);
  final end = a.duration - math.min<int>(tailTrim, protectedTail);
  final cleanTail = last == null ? null : math.max(0, end - last);
  final cleanHead = first == null ? null : math.max(0, first - cue);
  final vocalA = _normalNumber(fa?['outroVocalDensity']) ?? 0;
  final shortOverlap =
      mismatch ||
      (!b.vocalsKnown && vocalEntry != null && vocalEntry - cue < 4000) ||
      (!a.vocalsKnown && vocalA >= .42);
  final int preferred;
  if (shortOverlap) {
    preferred = 2800;
  } else if (fa == null || fb == null) {
    preferred = 4000;
  } else {
    final energyA = _normalNumber(fa['outroEnergy']) ?? 0;
    final energyB = _normalNumber(fb['introEnergy']) ?? 0;
    final vocalB = _normalNumber(fb['introVocalDensity']) ?? 0;
    if ((energyA - energyB).abs() > .22 ||
        vocalA * vocalB > .08 ||
        _normalTempoMismatch(fa, fb)) {
      preferred = 2800;
    } else {
      preferred = math.min(
        4500,
        math.min(_normalOutroBudget(fa), _normalIntroBudget(fb, cue)),
      );
    }
  }
  final int vocalWindow = switch ((cleanTail, cleanHead)) {
    (final int tail, final int head) => math.min(
      math.max(tail, head) + 1400,
      math.min(tail, head) + 2400,
    ),
    (final int tail, null) => tail + 2400,
    (null, final int head) => head + 2400,
    _ => preferred,
  };
  final earliestCut = math.max(_normalMinimumPlay, readyAt);
  final overlap = math.min<int>(
    preferred,
    math.min<int>(vocalWindow, end - earliestCut),
  );
  if (overlap < 1200) return null;
  return _normalWindow(a, b, end - overlap, cue, overlap, structured: false);
}

bool _normalDurationAgrees(Json? json, int duration) {
  final ms = _normalMs(json?['durationS']);
  return ms != null && (ms - duration).abs() <= _normalSilenceDrift;
}

int _normalOutroBudget(Json features) {
  final duration = _normalMs(features['durationS']) ?? 0;
  final soundEnd = duration - (_normalMs(features['tailSilenceS']) ?? 0);
  final start = _normalMs(features['outroStartS']);
  if (start != null && start < soundEnd) {
    return (soundEnd - start).round().clamp(3000, 12000).toInt();
  }
  if ((_normalNumber(features['outroVocalDensity']) ?? 0) < .42 &&
      (_normalNumber(features['outroEnergy']) ?? 0) < .55) {
    return 4500;
  }
  if (features['vocalEntryS'] == null) {
    return (duration * .06).round().clamp(3000, 9000).toInt();
  }
  return 3000;
}

int _normalIntroBudget(Json features, int cue) {
  final drum = _normalMs(features['drumEntryS']);
  final vocal = _normalMs(features['vocalEntryS']);
  final entry = drum == null
      ? vocal
      : vocal == null
      ? drum
      : math.min(drum, vocal);
  final clean = entry == null ? 0 : entry.round() - cue;
  return clean > 500 ? clean.clamp(2500, 12000).toInt() : 4000;
}

bool _normalTempoMismatch(Json a, Json b) {
  final bpmA = _normalNumber(a['bpm']);
  final bpmB = _normalNumber(b['bpm']);
  if (bpmA == null ||
      bpmA <= 0 ||
      bpmB == null ||
      bpmB <= 0 ||
      (_normalNumber(a['bpmConfidence']) ?? 0) < .28 ||
      (_normalNumber(b['bpmConfidence']) ?? 0) < .28) {
    return false;
  }
  final ratio = bpmB / bpmA;
  return math.min(
        (ratio - 1).abs(),
        math.min((ratio / 2 - 1).abs(), (2 * ratio - 1).abs()),
      ) >
      .08;
}

double? _normalPulseError(
  _NormalStructure a,
  _NormalStructure b,
  int cut,
  int cue,
  int overlap,
) {
  List<double> offsets(_NormalStructure track, int start) => track.beats
      .map((beat) => beat - start)
      .skipWhile((offset) => offset < -_normalPulseTolerance)
      .takeWhile((offset) => offset < overlap - _normalPulseTolerance)
      .toList();
  final aa = offsets(a, cut);
  final bb = offsets(b, cue);
  if (aa.length < 2 || aa.length != bb.length) return null;
  var maxError = 0.0;
  for (var i = 0; i < aa.length; i++) {
    maxError = math.max(maxError, (aa[i] - bb[i]).abs());
  }
  return maxError;
}

double _normalCosine(List<double> a, List<double> b) {
  var dot = 0.0;
  var normA = 0.0;
  var normB = 0.0;
  for (var i = 0; i < 12; i++) {
    dot += a[i] * b[i];
    normA += a[i] * a[i];
    normB += b[i] * b[i];
  }
  return normA <= 1e-12 || normB <= 1e-12
      ? .5
      : dot / (math.sqrt(normA) * math.sqrt(normB));
}

double _normalKeyCompatibility(_NormalStructure a, _NormalStructure b) {
  final keyA = a.key;
  final keyB = b.key;
  if (keyA == null ||
      keyB == null ||
      a.keyConfidence < .03 ||
      b.keyConfidence < .03) {
    return .5;
  }
  int camelot(int key, bool minor) => ((key - (minor ? 9 : 0)) * 7 + 7) % 12;
  final difference = (camelot(keyA, a.minor) - camelot(keyB, b.minor)).abs();
  final wheel = math.min(difference, 12 - difference);
  final distance = wheel + (a.minor == b.minor ? 0 : 1);
  if (distance <= 1) return 1;
  if (distance == 2) return .6;
  return distance == 3 ? .3 : 0;
}

double? _normalNumber(Object? value) =>
    value is num && value.isFinite ? value.toDouble() : null;
double? _normalMs(Object? seconds) {
  final value = _normalNumber(seconds);
  return value == null ? null : value * 1000;
}

List<dynamic> _normalArray(Object? value) => value is List ? value : const [];

class _NormalStructure {
  _NormalStructure(this.raw, this.duration, this.bars)
    : beats = _normalArray(
        raw['beats'],
      ).map(_normalMs).whereType<double>().toList(),
      loudness = _normalArray(raw['barLoudnessDb']),
      chroma = _normalArray(raw['barChroma']),
      percussive = _normalArray(raw['barPercussive']);

  static _NormalStructure? from(_NormalTrack track) {
    final raw = track.structure;
    final duration = _normalMs(raw?['durationS']);
    if (raw == null ||
        duration == null ||
        track.duration <= 0 ||
        (duration.truncate() - track.duration).abs() > _normalSilenceDrift) {
      return null;
    }
    final bars = _normalArray(
      raw['bars'],
    ).map(_normalMs).whereType<double>().toList();
    return bars.length < 8 ? null : _NormalStructure(raw, duration, bars);
  }

  final Json raw;
  final double duration;
  final List<double> bars;
  final List<double> beats;
  final List<dynamic> loudness;
  final List<dynamic> chroma;
  final List<dynamic> percussive;

  double get firstSound => _normalMs(raw['firstSoundS']) ?? 0;
  double get lastSound => _normalMs(raw['lastSoundS']) ?? duration;
  double get fadeInEnd => _normalMs(raw['fadeInEndS']) ?? 0;
  double? get fadeOutStart => _normalMs(raw['fadeOutStartS']);
  int? get key => _normalNumber(raw['key'])?.toInt();
  bool get minor => raw['keyMode'] == 'minor';
  double get keyConfidence => _normalNumber(raw['keyConfidence']) ?? 0;
  bool get beatsReliable =>
      (_normalNumber(raw['tempoStability']) ?? 0) >= .55 &&
      (_normalNumber(raw['bpmConfidence']) ?? 0) >= .2 &&
      (_normalNumber(raw['downbeatConfidence']) ?? 0) >= .15;

  int _barAt(int ms) {
    var lo = 0;
    var hi = bars.length - 1;
    while (lo < hi) {
      final mid = (lo + hi + 1) ~/ 2;
      if (bars[mid] <= ms) {
        lo = mid;
      } else {
        hi = mid - 1;
      }
    }
    return lo;
  }

  Iterable<(int, double)> _weightedBars(int start, int end) sync* {
    final last = lastSound;
    for (var i = _barAt(start); i < bars.length && bars[i] < end; i++) {
      final barEnd = bars.elementAtOrNull(i + 1) ?? last;
      final weight =
          math.min(barEnd, end.toDouble()) -
          math.max(bars[i], start.toDouble());
      if (weight > 0) yield (i, weight);
    }
  }

  double? meanPercussive(int start, int end) {
    var sum = 0.0;
    var count = 0;
    final last = _barAt(end);
    for (var i = _barAt(start); i <= last && i < percussive.length; i++) {
      final value = _normalNumber(percussive[i]);
      if (value == null) continue;
      sum += value;
      count++;
    }
    return count == 0 ? null : sum / count;
  }

  List<double> meanChroma(int start, int end) {
    final sum = List<double>.filled(12, 0);
    for (final (i, weight) in _weightedBars(start, end)) {
      final bar = _normalArray(chroma.elementAtOrNull(i));
      for (var pitch = 0; pitch < 12 && pitch < bar.length; pitch++) {
        sum[pitch] += (_normalNumber(bar[pitch]) ?? 0) * weight;
      }
    }
    return sum;
  }

  double meanLoudness(int start, int end) {
    var sum = 0.0;
    var total = 0.0;
    for (final (i, weight) in _weightedBars(start, end)) {
      sum += (_normalNumber(loudness.elementAtOrNull(i)) ?? -60) * weight;
      total += weight;
    }
    return total > 0 ? sum / total : -60;
  }
}
