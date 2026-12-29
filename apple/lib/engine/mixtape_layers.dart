part of '../engine.dart';

enum _MixtapeMethod {
  rhythm('rhythm'),
  harmony('harmony'),
  melodyVocal('melody_vocal');

  const _MixtapeMethod(this.key);
  final String key;
  bool get isolatesVoice => this == melodyVocal;
  double get instrumentalAt => isolatesVoice ? .10 : .50;
  double get melodyAt => isolatesVoice ? .22 : .50;
  double get incomingFullAt => this == rhythm ? .53 : .78;
  double get incomingStemUntil => isolatesVoice ? .62 : .50;
  int get incomingFadeMs => isolatesVoice ? 420 : 250;

  Json get style => _androidMixtapeStyles[key]!;

  double minimumAudible(int milliseconds) => isolatesVoice
      ? ((milliseconds * (incomingStemUntil - melodyAt) -
                    (250 + incomingFadeMs) / 2) *
                .75)
            .clamp(500, 850)
            .toDouble()
      : 500;
}

class _LocalMixtapeSource {
  const _LocalMixtapeSource(this.audio, this.identity, this.lyrics);
  final _MediaInput audio;
  final Json identity, lyrics;
}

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

class _MixtapeFacts {
  _MixtapeFacts(
    this.structure,
    this.lyricSpans, {
    required this.instrumental,
    required this.vocalTiming,
  });
  final Json structure;
  final List<(int, int)> lyricSpans;
  final bool instrumental;
  final String vocalTiming;

  int get duration => _millis(structure['durationS']);
  int get firstSound => _millis(structure['firstSoundS']);
  int get lastSound => _millis(structure['lastSoundS']);
  int? get firstVoice => lyricSpans.firstOrNull?.$1;
  int? get lastVoice => lyricSpans.lastOrNull?.$2;

  static int _millis(dynamic seconds) =>
      seconds is num && seconds.isFinite ? (seconds * 1000).round() : 0;

  List<int> get bars =>
      (structure['bars'] as List? ?? []).map(_millis).toList(growable: false);

  bool audioVoiceBetween(int begin, int finish) {
    if (finish <= begin || instrumental) return false;
    final times = bars;
    final vocal = structure['barVocal'];
    if (vocal is! List || times.isEmpty || vocal.length != times.length) {
      return true;
    }
    final limit = lyricSpans.isEmpty ? .50 : .72;
    for (var i = 0; i < times.length; i++) {
      final end = times.elementAtOrNull(i + 1) ?? duration;
      final value = vocal[i];
      if (value is! num || !value.isFinite) return true;
      if (value >= limit &&
          math.min(end, finish) - math.max(times[i], begin) > 250) {
        return true;
      }
    }
    return false;
  }

  int vocalOverlap(int begin, int end) => lyricSpans.fold(
    0,
    (total, span) =>
        total + math.max(0, math.min(span.$2, end) - math.max(span.$1, begin)),
  );

  double? meanPercussive(int begin, int finish) {
    final times = bars;
    final values = structure['barPercussive'];
    if (times.isEmpty || values is! List || times.length != values.length) {
      return null;
    }
    var count = 0;
    var sum = 0.0;
    for (var i = 0; i < times.length; i++) {
      final end = times.elementAtOrNull(i + 1) ?? duration;
      final value = values[i];
      if (value is! num || !value.isFinite) return null;
      if (times[i] <= finish && end > begin) {
        sum += value;
        count++;
      }
    }
    return count == 0 ? null : sum / count;
  }

  double? get bpm {
    final candidate = structure['bpm'];
    return candidate is num && candidate.isFinite && candidate > 0
        ? candidate.toDouble()
        : null;
  }

  bool get beatsReliable {
    final stability = structure['tempoStability'];
    final confidence = structure['bpmConfidence'];
    final meterConfidence = structure['meterConfidence'];
    return stability is num &&
        stability >= .45 &&
        confidence is num &&
        confidence >= .15 &&
        (structure['meter'] == 4 ||
            meterConfidence is num && meterConfidence < .50);
  }

  int? nextBeat(int start) {
    final values = structure['beats'] as List? ?? [];
    return values.map(_millis).where((value) => value >= start).firstOrNull;
  }

  Json describe() => {
    ...structure,
    'vocalTiming': vocalTiming,
    'firstVocalMs': ?firstVoice,
    'lastVocalEndMs': ?lastVoice,
    'vocalSpansMs': lyricSpans.map((span) => [span.$1, span.$2]).toList(),
  };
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
    final duration = sung[i + 1].$1 - line.$1;
    final count = units.allMatches(line.$3).length;
    if (line.$2 == null &&
        duration >= 1000 &&
        duration <= 15000 &&
        count >= 3) {
      spacing.add((duration - 500) / count);
    }
  }
  spacing.sort();
  final pace = spacing.isEmpty
      ? 320
      : spacing[spacing.length ~/ 2].round().clamp(320, 700).toInt();
  final spans = <(int, int)>[];
  for (final (i, line) in sung.indexed) {
    final guess = units.allMatches(line.$3).length * pace + 600;
    final next = sung.elementAtOrNull(i + 1)?.$1;
    final end =
        line.$2 ??
        (next != null && next > line.$1
            ? math.min(next, line.$1 + guess)
            : line.$1 + guess);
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

class _LayeredTake {
  const _LayeredTake({
    required this.method,
    required this.a,
    required this.b,
    required this.allowTrimIntro,
    required this.allowTrimOutro,
    required this.outgoingStem,
    required this.incomingStem,
    required this.layers,
  });
  final _MixtapeMethod method;
  final _MixtapeFacts a, b;
  final bool allowTrimIntro, allowTrimOutro;
  final Json outgoingStem, incomingStem, layers;

  Json get extras => {
    'eventAnchorT': .5,
    if (a.bpm case final bpm?) 'outgoingBeatMs': 60000 / bpm,
  };

  Json assess(Json timing) {
    final actualCut = _numberFrom(timing['outgoingCutMs']);
    final nominalCue = _numberFrom(timing['incomingStartSourceMs']);
    final overlap = _numberFrom(timing['overlapMs']);
    final limiter = _numberFrom(timing['limiterReductionDb']);
    final cutLevel = _numberFrom(timing['outgoingCutLevelDb']);
    final audible = _numberFrom(timing['audibleOverlapMs']);
    final residual = _numberFrom(timing['beatPhaseResidualMs']);
    final confidence = _numberFrom(timing['beatPhaseConfidence']);
    final points = timing['timeMap'];
    final firstPoint = points is List ? points.firstOrNull : null;
    final incoming = firstPoint is List && firstPoint.length == 2
        ? _numberFrom(firstPoint[1])
        : nominalCue;
    if (actualCut == null || incoming == null || overlap == null) {
      throw StateError('Rust 未返回可校验的边界坐标。');
    }
    if (timing['mixtapeLayersApplied'] != true ||
        !_stemCoverage(outgoingStem, actualCut, overlap) ||
        !_stemCoverage(incomingStem, incoming, overlap)) {
      throw StateError('试听未覆盖完整分轨窗口。请选择有足够首尾余量的接缝。');
    }
    if (timing['tempoRatio'] != null) throw StateError('原速分层过渡产生了未授权的整轨变速。');
    if (limiter == null || limiter < -3) {
      throw StateError('渲染限幅超过 3 dB。请选择动态更接近的窗口。');
    }
    if (cutLevel == null || cutLevel < -42) throw StateError('出轨切点低于可听能量门槛。');
    if (audible == null || audible < method.minimumAudible(overlap.round())) {
      throw StateError('渲染的有效分层重叠过短。请选择更长或更清楚的素材窗口。');
    }
    if (method == _MixtapeMethod.rhythm &&
        (confidence == null ||
            confidence < .25 ||
            residual == null ||
            residual.abs() > 15)) {
      throw StateError('原速节奏过渡的拍相位没有通过复核。请选择拍点更接近的窗口。');
    }
    _validateWindow(
      a,
      b,
      method,
      cut: actualCut.round(),
      cue: incoming.round(),
      overlap: overlap.round(),
      allowTrimIntro: allowTrimIntro,
      allowTrimOutro: allowTrimOutro,
      rendered: true,
    );
    return {
      'passed': true,
      'vocalTimingSafe': true,
      'outgoingVocalTiming': a.vocalTiming,
      'incomingVocalTiming': b.vocalTiming,
      'mixtapeLayersApplied': true,
      'method': method.key,
      'outgoingCutMs': actualCut,
      'incomingStartMs': incoming,
      'effectiveIntroSkippedMs': math.max(0, incoming - b.firstSound),
      'effectiveOutroSkippedMs': math.max(
        0,
        a.lastSound - (actualCut + overlap),
      ),
      'audibleOverlapMs': audible,
      'outgoingCutLevelDb': cutLevel,
      'limiterReductionDb': limiter,
      'beatPhaseConfidence': ?confidence,
      'beatPhaseResidualMs': ?residual,
      'layerCoverage': layers,
    };
  }
}

double? _numberFrom(dynamic value) =>
    value is num && value.isFinite ? value.toDouble() : null;

void _validateWindow(
  _MixtapeFacts a,
  _MixtapeFacts b,
  _MixtapeMethod method, {
  required int cut,
  required int cue,
  required int overlap,
  required bool allowTrimIntro,
  required bool allowTrimOutro,
  bool rendered = false,
}) {
  final endA = cut + overlap, endB = cue + overlap;
  final introFloor = math.max(0, b.firstSound - 150);
  final codecTolerance = rendered ? 1 : 0;
  if (cut <= 0 ||
      cue < 0 ||
      overlap < 600 ||
      overlap > 9000 ||
      endA > a.duration + codecTolerance ||
      endB >= b.duration) {
    throw StateError('指定的出入点和重叠时长超出已分析的源素材范围。');
  }
  if (!allowTrimIntro && cue > introFloor + codecTolerance ||
      !allowTrimOutro && endA < a.lastSound - codecTolerance) {
    throw StateError('指定窗口会跳过需要保留的前奏或尾奏。');
  }
  final last = a.lastVoice;
  if (last != null && last + 450 > cut) throw StateError('出轨最后一句人声与所选混音窗冲突。');
  final opening = b.firstVoice;
  final int incomingGuard;
  if (method.isolatesVoice) {
    if (opening == null) throw StateError('旋律接唱需要本地逐字歌词或 TTML 的第一句人声时间。');
    final melodyOn = cue + (overlap * method.melodyAt).round();
    final vocalUntil =
        cue +
        (overlap * method.incomingStemUntil).round() -
        method.incomingFadeMs ~/ 2;
    if (opening < cue + 450 ||
        b.vocalOverlap(math.max(opening, melodyOn), vocalUntil) < 600) {
      throw StateError('第一句人声与旋律独立层的实际重叠不足 600 毫秒。');
    }
    incomingGuard = math.min(cue, opening - 450);
  } else {
    incomingGuard = cue + (overlap * method.incomingFullAt).round() + 450;
    if (opening != null && opening < incomingGuard) {
      throw StateError('入轨第一句人声早于完整切换位置。');
    }
  }
  if (a.audioVoiceBetween(cut - 450, a.lastSound) ||
      b.audioVoiceBetween(0, incomingGuard)) {
    throw StateError('音频人声证据与接缝或被跳过的窗口冲突。');
  }
  if (method == _MixtapeMethod.rhythm && !rendered) {
    final aDrums = a.meanPercussive(cut, endA),
        bDrums = b.meanPercussive(cue, endB);
    final ap = a.bpm, bp = b.bpm;
    final beatA = a.nextBeat(cut), beatB = b.nextBeat(cue);
    if (overlap < 4500) throw StateError('原速分层节奏过渡至少需要 4500 毫秒。');
    if (!a.beatsReliable ||
        !b.beatsReliable ||
        aDrums == null ||
        bDrums == null ||
        ap == null ||
        bp == null ||
        beatA == null ||
        beatB == null) {
      throw StateError('当前窗口缺少可信的原速拍点和打击乐证据。');
    }
    final ratio = bp / ap;
    final drift = [
      ratio,
      ratio / 2,
      ratio * 2,
    ].map((value) => (value - 1).abs()).reduce(math.min);
    if (a.structure['meter'] != b.structure['meter'] ||
        math.min(aDrums, bDrums) < .15 ||
        drift * overlap > 85 ||
        ((beatA - cut) - (beatB - cue)).abs() > 70) {
      throw StateError('当前两段音频的原速节奏、拍相位或打击感不适合分层交接。');
    }
  }
}

bool _stemCoverage(Json stem, double start, double length) {
  final position = _numberFrom(stem['startMs']);
  final frames = _numberFrom(stem['frames']);
  final from = _numberFrom(stem['fromT']);
  final until = _numberFrom(stem['toT']);
  final fade = _numberFrom(stem['fadeMs']);
  if (position == null ||
      frames == null ||
      from == null ||
      until == null ||
      fade == null) {
    return false;
  }
  final neededFrom = math.max(0, start + length * from - fade / 2);
  final neededTo = start + length * until + fade / 2;
  final nested = stem['next'];
  return position <= neededFrom + 1 &&
      position + frames * 1000 / _modelRate >= neededTo - 1 &&
      (nested is! Json || _stemCoverage(nested, start, length));
}

class _MixtapeStemWindow {
  const _MixtapeStemWindow(this.begin, this.frames, this.layers, this.ratios);
  final int begin, frames;
  final Map<String, String> layers;
  final Json ratios;

  Json reference(String name, double from, double to, int fade, {Json? next}) =>
      {
        'path': layers[name],
        'startMs': begin,
        'frames': frames,
        'fromT': from,
        'toT': to,
        'fadeMs': fade,
        'next': ?next,
      };
}

extension _StudioMixtapeLayers on _Studio {
  Future<_LocalMixtapeSource> _localMixtapeSource(Track track) async {
    final authorized = app.library
        .where((local) => local.key == track.key && local.provider == 'local')
        .firstOrNull;
    final original = authorized ?? track;
    final uri = Uri.tryParse(original.url);
    if (original.provider != 'local' || uri?.scheme != 'file') {
      throw StateError('分层混音只处理用户选定的本地音频文件。');
    }
    final identity = await _mixFileIdentity(File(uri!.toFilePath()));
    final lyrics = original.extra['lyrics'];
    final media = _MediaInput(
      original,
      uri,
      account:
          '${app._playbackAccount}|${identity['bytes']}|${identity['modified']}',
    );
    return _LocalMixtapeSource(media, identity, lyrics is Json ? lyrics : {});
  }

  Future<_MixtapeFacts?> _mixtapeFacts(
    _LocalMixtapeSource source,
    String request, {
    bool cacheOnly = false,
  }) async {
    final result = await Bridge.call('audio_get_structure', {
      ...source.audio.deck(0, gapless: true),
      'requestId': request,
      'cacheOnly': cacheOnly,
    });
    if (result is! Json || result['durationS'] is! num) return null;
    final lyrics = _mixtapeTimedLyrics(source.lyrics);
    return _MixtapeFacts(
      result,
      lyrics.spans,
      instrumental: lyrics.instrumental,
      vocalTiming: lyrics.kind,
    );
  }

  Future<Json> _inspectLocalMixtape(Json args) async {
    final track = args['track'];
    if (track is! Json) throw ArgumentError('请选择本地曲目。');
    final input = await _localMixtapeSource(Track.fromJson(track));
    final request =
        args['requestId']?.toString() ??
        'mixtape-facts-${DateTime.now().microsecondsSinceEpoch}';
    final facts = await _mixtapeFacts(
      input,
      request,
      cacheOnly: args['cacheOnly'] == true,
    );
    return facts?.describe() ?? {};
  }

  Future<_LayeredTake> _prepareMixtapeLayers({
    required _LocalMixtapeSource outgoing,
    required _LocalMixtapeSource incoming,
    required _MixtapeMethod method,
    required int cut,
    required int cue,
    required int overlap,
    required String request,
    required File cancel,
    required Directory work,
    required bool allowTrimIntro,
    required bool allowTrimOutro,
    Json? melodyEdit,
  }) async {
    final edits = melodyEdit == null || melodyEdit.isEmpty
        ? null
        : _melodyEditToNative(melodyEdit);
    final a = await _mixtapeFacts(outgoing, '$request-a-structure');
    _checkJob(request);
    final b = await _mixtapeFacts(incoming, '$request-b-structure');
    _checkJob(request);
    if (a == null || b == null) throw StateError('无法从本地文件取得可验证的音频结构。');
    _validateWindow(
      a,
      b,
      method,
      cut: cut,
      cue: cue,
      overlap: overlap,
      allowTrimIntro: allowTrimIntro,
      allowTrimOutro: allowTrimOutro,
    );
    final modelFiles = await _modelFiles();
    _checkJob(request);
    final left = await _splitMixtapeWindow(
      outgoing.audio,
      request,
      'a-window',
      work,
      cancel,
      begin: math.max(
        0,
        cut + (overlap * method.instrumentalAt).floor() - 2000,
      ),
      end: cut + overlap + 2500,
      stems: const ['vocals', 'other'],
      instrumental: true,
      modelFiles: modelFiles,
    );
    final to = method.isolatesVoice ? 'vocals' : 'other';
    final right = await _splitMixtapeWindow(
      incoming.audio,
      request,
      'b-window',
      work,
      cancel,
      begin: math.max(0, cue - 700),
      end: cue + (overlap * method.incomingStemUntil).floor() + 2000,
      stems: [to],
      modelFiles: modelFiles,
    );
    _checkJob(request);
    var melody = left.reference('other', method.melodyAt, 1, 250);
    Json? applied;
    if (edits != null) {
      final output = File(path.join(work.path, 'melody-edited.f32'));
      final edited = await Bridge.call('audio_edit_stem', {
        ...edits,
        'requestId': '$request-melody-edit',
        'inputPath': left.layers['other'],
        'outputPath': output.path,
        'sampleRate': _modelRate,
        'startMs': cut + overlap * method.melodyAt - left.begin,
        'endMs': cut + overlap - left.begin,
      });
      _checkJob(request);
      if (edited is! Json ||
          _integer(edited['frames']) != left.frames ||
          _integer(edited['editedFrames']) <= 0 ||
          !await output.exists() ||
          await output.length() != left.frames * 8) {
        throw StateError('旋律层编辑未返回等长有效音频。');
      }
      applied = edited;
      melody = {...melody, 'path': output.path};
    }
    return _LayeredTake(
      method: method,
      a: a,
      b: b,
      allowTrimIntro: allowTrimIntro,
      allowTrimOutro: allowTrimOutro,
      outgoingStem: left.reference(
        'instrumental',
        method.instrumentalAt,
        1,
        250,
        next: melody,
      ),
      incomingStem: right.reference(
        to,
        0,
        method.incomingStemUntil,
        method.incomingFadeMs,
      ),
      layers: {
        'outgoing': ['instrumental', 'melody'],
        'incoming': [method.isolatesVoice ? 'vocal' : 'harmony'],
        'outgoingEnergyRatios': left.ratios,
        'incomingEnergyRatios': right.ratios,
        if (applied != null)
          'melodyEdit': {
            'sampleRate': applied['sampleRate'],
            'editedFrames': applied['editedFrames'],
            'frames': applied['frames'],
          },
      },
    );
  }

  Future<_MixtapeStemWindow> _splitMixtapeWindow(
    _MediaInput input,
    String request,
    String token,
    Directory work,
    File cancel, {
    required int begin,
    required int end,
    required List<String> stems,
    required List<String> modelFiles,
    bool instrumental = false,
  }) async {
    _checkJob(request);
    final sub = await Directory(path.join(work.path, token)).create();
    final raw = File(path.join(sub.path, 'source.f32'));
    final wave = File(path.join(sub.path, 'source.wav'));
    final native = await Bridge.call('audio_decode_window', {
      'requestId': '$request-$token',
      'deck': input.deck(begin, gapless: true),
      'endMs': end,
      'targetSampleRate': _modelRate,
      'outputPath': raw.path,
    });
    _checkJob(request);
    if (native is! Json ||
        native['sampleRate'] != _modelRate ||
        native['channels'] != 2) {
      throw StateError('本地素材无法解码为 44.1 kHz 立体声分轨输入。');
    }
    final frames = await _packagePcm(wave, raw, native);
    final split = await _separateInWorker(
      _StemJob(
        input: wave.path,
        modelPaths: modelFiles,
        destination: sub.path,
        cancelPath: cancel.path,
        stems: stems,
      ),
    );
    _checkJob(request);
    if (split['frames'] != frames ||
        split['sample_rate'] != _modelRate ||
        split['channels'] != 2) {
      throw StateError('模型声部与源音频的采样坐标不一致。');
    }
    final result = await _exportMixRaw(
      _MixRawJob(
        source: wave.path,
        directory: sub.path,
        cancel: cancel.path,
        stems: stems,
        instrumental: instrumental,
      ),
    );
    return _MixtapeStemWindow(
      _integer(native['startMs']),
      frames,
      result.paths,
      result.ratios,
    );
  }
}

class _MixRawJob {
  const _MixRawJob({
    required this.source,
    required this.directory,
    required this.cancel,
    required this.stems,
    required this.instrumental,
  });
  final String source, directory, cancel;
  final List<String> stems;
  final bool instrumental;
}

Future<({Map<String, String> paths, Json ratios})> _exportMixRaw(
  _MixRawJob job,
) => Isolate.run(() => _writeMixRaw(job));

({Map<String, String> paths, Json ratios}) _writeMixRaw(_MixRawJob job) {
  final source = _PcmWave.open(File(job.source));
  final cancel = File(job.cancel);
  final names = [...job.stems, if (job.instrumental) 'instrumental'];
  final stemWaves = <String, _PcmWave>{};
  final files = <String, RandomAccessFile>{};
  final paths = <String, String>{};
  final energies = Float64List(names.length);
  var mixEnergy = 0.0;
  try {
    for (final stem in job.stems) {
      stemWaves[stem] = _PcmWave.open(
        File(path.join(job.directory, '$stem.wav')),
      );
    }
    for (final stem in names) {
      final file = File(path.join(job.directory, '$stem.f32'));
      paths[stem] = file.path;
      files[stem] = file.openSync(mode: FileMode.writeOnly);
    }
    if (stemWaves.values.any(
      (wave) =>
          wave.frames != source.frames ||
          wave.rate != source.rate ||
          wave.channels != source.channels,
    )) {
      throw StateError('分轨输出的帧数或声道不一致。');
    }
    for (var offset = 0; offset < source.frames; offset += 8192) {
      _checkStudioCancellation(cancel);
      final frames = math.min(8192, source.frames - offset);
      final original = source.read(offset, frames);
      final pcm = {
        for (final item in stemWaves.entries)
          item.key: item.value.read(offset, frames),
      };
      for (final value in original) {
        mixEnergy += value * value;
      }
      for (final (index, name) in names.indexed) {
        final samples = pcm[name];
        final bytes = ByteData(original.length * 4);
        for (var i = 0; i < original.length; i++) {
          final sample = samples?[i] ?? (original[i] - pcm['vocals']![i]);
          energies[index] += sample * sample;
          bytes.setFloat32(i * 4, sample, Endian.little);
        }
        files[name]!.writeFromSync(bytes.buffer.asUint8List());
      }
    }
    if (energies.any(
      (energy) => !energy.isFinite || energy > mixEnergy * 1.1 + 1e-6,
    )) {
      throw StateError('分轨输出能量超过原素材，已停止创建试听。');
    }
    return (
      paths: paths,
      ratios: {
        for (final (index, stem) in names.indexed)
          stem: mixEnergy > 0 ? math.sqrt(energies[index] / mixEnergy) : 0,
      },
    );
  } finally {
    source.close();
    for (final wave in stemWaves.values) {
      wave.close();
    }
    for (final file in files.values) {
      file.closeSync();
    }
  }
}

const _melodyParameters = <String, (String, num, num)>{
  'transpose_semitones': ('transposeSemitones', -3, 3),
  'warp_rate': ('warpRate', .9, 1.1),
  'phase_offset_ms': ('phaseOffsetMs', -125, 125),
  'gain_db': ('gainDb', -6, 6),
  'high_pass_hz': ('highPassHz', 60, 400),
  'low_pass_hz': ('lowPassHz', 1200, 12000),
  'pan': ('pan', -.65, .65),
  'eq_frequency_hz': ('eqFrequencyHz', 150, 8000),
  'eq_gain_db': ('eqGainDb', -6, 6),
  'eq_q': ('eqQ', .4, 4),
  'compressor_threshold_db': ('compressorThresholdDb', -30, -8),
  'compressor_ratio': ('compressorRatio', 1.2, 4),
  'reverb_mix': ('reverbMix', 0, .22),
  'reverb_decay_seconds': ('reverbDecaySeconds', .2, 1.2),
};

Json _melodyEditToNative(Json args) {
  const groups = [
    ['eq_frequency_hz', 'eq_gain_db', 'eq_q'],
    ['compressor_threshold_db', 'compressor_ratio'],
    ['reverb_mix', 'reverb_decay_seconds'],
  ];
  if (groups.any(
    (keys) => keys.any(args.containsKey) && !keys.every(args.containsKey),
  )) {
    throw ArgumentError('旋律层的均衡、压缩或混响参数必须成组填写。');
  }
  final result = <String, dynamic>{
    'transposeSemitones': 0,
    'warpRate': 1.0,
    'phaseOffsetMs': 0.0,
  };
  for (final entry in args.entries) {
    final key = _melodyParameters[entry.key];
    final value = entry.value;
    if (key == null ||
        value is! num ||
        !value.isFinite ||
        value < key.$2 ||
        value > key.$3 ||
        (entry.key == 'transpose_semitones' && value != value.round())) {
      throw ArgumentError('旋律层编辑参数无效。');
    }
    result[key.$1] = entry.key == 'transpose_semitones' ? value.round() : value;
  }
  return result;
}

// Render automation from Android assets/transition_styles.json.
const _androidMixtapeStyles = {
  "rhythm": {
    "id": "dj-stem-swap",
    "anchor": "incoming-section",
    "anchorT": 0.5,
    "beatmatch": "optional",
    "djOnly": true,
    "outgoing": {
      "tempo": {
        "points": [
          {"t": 0, "v": 0},
          {"t": 1, "v": 0},
        ],
      },
      "eqLow": {
        "points": [
          {"t": 0, "v": 1},
          {"t": 0.5, "v": 1},
          {"t": 0.53, "v": 0, "curve": "smooth"},
        ],
      },
      "eqMid": {
        "points": [
          {"t": 0, "v": 1},
          {"t": 0.5, "v": 1},
          {"t": 0.56, "v": 0.12, "curve": "smooth"},
          {"t": 0.58, "v": 0, "curve": "linear"},
        ],
      },
      "eqHigh": {
        "points": [
          {"t": 0, "v": 1},
          {"t": 0.5, "v": 1},
          {"t": 0.56, "v": 0.3, "curve": "smooth"},
          {"t": 0.58, "v": 0, "curve": "linear"},
        ],
      },
      "gain": {
        "points": [
          {"t": 0, "v": 1},
          {"t": 0.5, "v": 1},
          {"t": 0.58, "v": 0, "curve": "equal-power-out"},
        ],
      },
    },
    "incoming": {
      "tempo": {
        "points": [
          {"t": 0, "v": 1},
          {"t": 1, "v": 1},
        ],
      },
      "eqLow": {
        "points": [
          {"t": 0, "v": 0},
          {"t": 0.5, "v": 0},
          {"t": 0.53, "v": 1, "curve": "smooth"},
        ],
      },
      "eqMid": {
        "points": [
          {"t": 0, "v": 0},
          {"t": 0.46, "v": 0},
          {"t": 0.53, "v": 1, "curve": "smooth"},
        ],
      },
      "eqHigh": {
        "points": [
          {"t": 0, "v": 0.1},
          {"t": 0.4, "v": 0.45, "curve": "ease-out-2"},
          {"t": 0.53, "v": 1, "curve": "smooth"},
        ],
      },
      "gain": {
        "points": [
          {"t": 0, "v": 0},
          {"t": 0.25, "v": 1, "curve": "equal-power-in"},
        ],
      },
    },
  },
  "harmony": {
    "id": "mixtape-harmony-handoff",
    "anchor": "incoming-section",
    "anchorT": 0.5,
    "beatmatch": "never",
    "djOnly": true,
    "outgoing": {
      "gain": {
        "points": [
          {"t": 0, "v": 1},
          {"t": 0.35, "v": 0.94, "curve": "smooth"},
          {"t": 0.78, "v": 0, "curve": "equal-power-out"},
        ],
      },
    },
    "incoming": {
      "gain": {
        "points": [
          {"t": 0, "v": 0},
          {"t": 0.5, "v": 0.48, "curve": "smooth"},
          {"t": 0.78, "v": 1, "curve": "equal-power-in"},
        ],
      },
    },
  },
  "melody_vocal": {
    "id": "mixtape-melody-vocal",
    "anchor": "incoming-section",
    "anchorT": 0.5,
    "beatmatch": "never",
    "djOnly": true,
    "outgoing": {
      "gain": {
        "points": [
          {"t": 0, "v": 1},
          {"t": 0.22, "v": 0.9, "curve": "smooth"},
          {"t": 0.55, "v": 0.63, "curve": "smooth"},
          {"t": 0.9, "v": 0, "curve": "equal-power-out"},
        ],
      },
    },
    "incoming": {
      "gain": {
        "points": [
          {"t": 0, "v": 0},
          {"t": 0.2, "v": 0.85, "curve": "smooth"},
          {"t": 0.45, "v": 1, "curve": "smooth"},
        ],
      },
    },
  },
};
