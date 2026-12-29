part of '../engine.dart';

class _Studio {
  _Studio(this.app);
  final PlaybackEngine app;
  final Map<String, String> _active = {};
  final Map<String, File> _jobCancellation = {};
  Future<List<String>>? _stemModels;
  bool _stemsVerified = false;
  static const _bridgeTools = {
    'audio_get_features',
    'audio_get_structure',
    'audio_decode_window',
    'audio_render_transition',
    'audio_render_splice',
    'audio_edit_stem',
    'audio_cancel_features',
  };

  Future<Json> run(Json args) async {
    final command = args['command'] ?? 'studio_transform';
    final values = Json.of(args)..remove('command');
    if (command == 'studio_transform' ||
        command == 'transform' ||
        command == 'stretch_pitch') {
      if (command == 'stretch_pitch' ||
          values['warp_markers'] != null ||
          values['start_frame'] != null ||
          values['frame_count'] != null) {
        return _warpSelection(values);
      }
      return _transform(values);
    }
    if (command == 'studio_cancel' || command == 'cancel') {
      return _cancel(values);
    }
    if (command == 'list_models') return _listModels();
    if (command == 'separate_stems') return _separate(values);
    if (command == 'validate_mixtape' || command == 'play_mixtape') {
      try {
        return await _publishableMixtape(
          values,
          playNow: command == 'play_mixtape',
        );
      } on StateError catch (error) {
        return {'ok': false, 'message': error.message};
      } on ArgumentError catch (error) {
        return {
          'ok': false,
          'message': error.message?.toString() ?? '混音曲序参数无效。',
        };
      }
    }
    if (command == 'inspect_mixtape_source') {
      return _inspectLocalMixtape(values);
    }
    if (command == 'audio_render_transition' &&
        (values.containsKey('outgoingTrack') ||
            values.containsKey('incomingTrack'))) {
      return _previewTransition(values);
    }
    if (const {
      'edit_stems',
      'edit_audio_clips',
      'detect_slices',
      'repair_audio',
      'get_waveform',
      'measure_audio',
      'analyze_render_audio',
      'normalize_master',
    }.contains(command)) {
      return _editFile(command.toString(), values);
    }
    if (!_bridgeTools.contains(command)) throw ArgumentError('未识别的 Studio 操作');
    final request = values['requestId'];
    if (values['track'] case final Json song) {
      final track = Track.fromJson(song);
      final input = await app._source(track);
      if (input.isApple) throw StateError('这首歌没有可编辑的音频。');
      values.remove('track');
      if (command == 'audio_decode_window') {
        values['deck'] = input.deck(
          _integer(values['startMs']),
          gapless: false,
        );
      } else {
        values.addAll(input.deck(0, gapless: false));
      }
    }
    if (command == 'audio_decode_window') {
      final output = values['outputPath'];
      if (output != null) {
        final decoded = await Bridge.call(command.toString(), values);
        if (decoded is! Json) throw const BridgeException('invalid_response');
        return decoded;
      }
      final wave = await _output('decode');
      final raw = File('${wave.path}.pcm');
      try {
        final result = await Bridge.call(command.toString(), {
          ...values,
          'outputPath': raw.path,
        });
        if (result is! Json) throw const BridgeException('invalid_response');
        final frames = await _packagePcm(wave, raw, result);
        final duration = (frames * 1000 / _integer(result['sampleRate']))
            .round();
        return {
          ...result,
          'path': wave.path,
          'durationMs': duration,
          'track': _asTrack(wave, '音频片段', duration),
        };
      } finally {
        if (await raw.exists()) await raw.delete();
      }
    }
    if (command == 'audio_render_transition' ||
        command == 'audio_render_splice' ||
        command == 'audio_edit_stem') {
      values['outputPath'] ??= (await _output(
        command.toString(),
        extension: command == 'audio_edit_stem' ? 'f32' : 'wav',
      )).path;
    }
    try {
      final result = await Bridge.call(command.toString(), values);
      if (result is! Json) return {'ok': true, 'result': result};
      final output = result['path'] ?? values['outputPath'];
      if (output is String && await File(output).exists()) {
        return {
          ...result,
          'path': output,
          if (command != 'audio_edit_stem')
            'track': _asTrack(
              File(output),
              command.toString(),
              _integer(result['totalMs'] ?? result['durationMs']),
            ),
        };
      }
      return result;
    } finally {
      if (request is String) _active.remove(request);
    }
  }

  Future<Json> _transform(Json args) async {
    final request =
        (args['request_id'] ??
                args['requestId'] ??
                'pipo-studio-${DateTime.now().microsecondsSinceEpoch}')
            .toString();
    if (!RegExp(r'^[A-Za-z0-9_-]{1,100}$').hasMatch(request) ||
        _active.containsKey(request)) {
      throw ArgumentError('Studio 作业编号无效或正在使用。');
    }
    final speed = args['speed'] ?? 1.0;
    final semitones = args['pitch_semitones'] ?? args['pitchSemitones'] ?? 0.0;
    if (speed is! num ||
        !speed.isFinite ||
        speed < .25 ||
        speed > 4 ||
        semitones is! num ||
        !semitones.isFinite ||
        semitones < -24 ||
        semitones > 24) {
      throw ArgumentError('变速或移调超出支持范围。');
    }
    _active[request] = 'preparing';
    File? temporary;
    try {
      final track = args['track'] is Json
          ? Track.fromJson(args['track'] as Json)
          : null;
      final pathValue = args['input'];
      final source =
          track == null && pathValue is String && pathValue.isNotEmpty
          ? File(
              pathValue.startsWith('file://')
                  ? Uri.parse(pathValue).toFilePath()
                  : pathValue,
            )
          : null;
      File? wave;
      if (source != null) {
        if (!await source.exists()) throw StateError('无法读取选择的音频。');
        if (path.extension(source.path).toLowerCase() == '.wav') wave = source;
      }
      if (wave == null) {
        final input = track != null
            ? await app._source(track)
            : source != null
            ? _MediaInput(
                Track(
                  id: source.path,
                  title: path.basename(source.path),
                  provider: 'local',
                ),
                Uri.file(source.path),
              )
            : null;
        if (input == null || input.isApple) throw StateError('请选择可编辑的音频。');
        if (_active[request] == 'cancelled') {
          throw const BridgeException('cancelled');
        }
        temporary = File(
          path.join(app._cache.splice.path, '$request-input.wav'),
        );
        _active[request] = 'decoding';
        await _decodeTrack(input, temporary, request);
        wave = temporary;
      }
      if (_active[request] == 'cancelled') {
        throw const BridgeException('cancelled');
      }
      final requested = args['output'];
      final output = requested is String && requested.isNotEmpty
          ? File(requested)
          : await _output('transform');
      if (_active[request] == 'cancelled') {
        throw const BridgeException('cancelled');
      }
      _active[request] = 'transform';
      final result = await Bridge.call('studio_transform', {
        'request_id': request,
        'input': wave.absolute.path,
        'output': output.absolute.path,
        'speed': speed,
        'pitch_semitones': semitones,
        'preserve_formants':
            args['preserve_formants'] ?? args['preserveFormants'] ?? true,
      });
      if (result is! Json || result['ok'] != true || !await output.exists()) {
        throw const BridgeException('studio_transform_failed');
      }
      final rate = _integer(result['sample_rate']);
      final duration = rate > 0
          ? (_integer(result['frames']) * 1000 / rate).round()
          : 0;
      return {
        ...result,
        'path': output.path,
        'request_id': request,
        'durationMs': duration,
        'track': _asTrack(
          output,
          track?.title ?? path.basenameWithoutExtension(source!.path),
          duration,
        ),
      };
    } finally {
      _active.remove(request);
      if (temporary != null && await temporary.exists()) {
        await temporary.delete();
      }
    }
  }

  Future<Json> _cancel(Json args) async {
    final request = args['request_id'] ?? args['requestId'];
    if (request is! String || request.isEmpty) {
      throw ArgumentError('缺少 Studio 作业编号。');
    }
    final stage = _active[request];
    if (stage == null) return {'ok': true, 'cancelled': false};
    _active[request] = 'cancelled';
    if (_jobCancellation[request] case final file?) {
      await file.writeAsString('cancelled', flush: true);
    }
    if (stage == 'decoding') {
      await Bridge.call('audio_cancel_features', {
        'requestId': '$request-duration',
      });
      await Bridge.call('audio_cancel_features', {
        'requestId': '$request-decode',
      });
    } else if (stage == 'native-preview' || stage == 'layered-preview') {
      final ids = [
        request,
        if (stage == 'layered-preview') ...[
          '$request-a-structure',
          '$request-b-structure',
          '$request-a-window',
          '$request-b-window',
          '$request-melody-edit',
        ],
      ];
      await Future.wait(
        ids.map(
          (id) => Bridge.call('audio_cancel_features', {'requestId': id}),
        ),
      );
    } else if (stage == 'transform') {
      await Bridge.call('studio_cancel', {'request_id': request});
    }
    return {'ok': true, 'cancelled': true};
  }

  Future<Json> _previewTransition(Json args) async {
    final outgoing = args['outgoingTrack'];
    final incoming = args['incomingTrack'];
    if (outgoing is! Json || incoming is! Json) {
      throw ArgumentError('请从现有曲目中选择过渡的两首歌。');
    }
    final a = Track.fromJson(outgoing);
    final b = Track.fromJson(incoming);
    final aCut = _optionalInt(args, 'outgoingStartMs');
    final bCue = _optionalInt(args, 'incomingStartMs');
    final suppliedOverlap = _optionalInt(args, 'overlapMs');
    final overlap = suppliedOverlap ?? 2800;
    final aStart = aCut ?? math.max(0, a.durationMs - overlap);
    final bStart = bCue ?? 0;
    final tempo = args['tempoRatio'];
    final methodName = args['method'];
    final method = _MixtapeMethod.values
        .where((candidate) => candidate.key == methodName)
        .firstOrNull;
    final melody = args['melody_edit'];
    if (methodName != null && method == null ||
        method != null &&
            (aCut == null ||
                bCue == null ||
                suppliedOverlap == null ||
                tempo != null) ||
        melody != null && (method == null || melody is! Json)) {
      throw ArgumentError('分层过渡需要明确的方式、出入点和重叠时间，并保留原速。');
    }
    if (a.key == b.key ||
        overlap < 501 ||
        overlap > 30000 ||
        aStart < 0 ||
        bStart < 0 ||
        (a.durationMs > 0 && aStart + overlap > a.durationMs) ||
        (b.durationMs > 0 && bStart + overlap > b.durationMs) ||
        (tempo != null &&
            (tempo is! num || !tempo.isFinite || tempo < .8 || tempo > 1.2))) {
      throw ArgumentError('过渡起点、重叠时长或速度不在两首曲目的可用范围内。');
    }
    final request = _beginJob(args);
    final account = app._playbackAccount;
    Directory? work;
    void check() {
      _checkJob(request);
      if (app._playbackAccount != account ||
          _playbackOwner(app.accounts) != account) {
        throw const BridgeException('cancelled');
      }
    }

    try {
      final source = await Future.wait([
        _localMixtapeSource(a),
        _localMixtapeSource(b),
      ]);
      check();
      _LayeredTake? layered;
      if (method != null) {
        final staging = await app._cache.splice.createTemp('layered-take-');
        work = staging;
        check();
        final cancel = File(path.join(staging.path, '.cancel'));
        _jobCancellation[request] = cancel;
        _active[request] = 'layered-preview';
        layered = await _prepareMixtapeLayers(
          outgoing: source.first,
          incoming: source.last,
          method: method,
          cut: aStart,
          cue: bStart,
          overlap: overlap,
          request: request,
          cancel: cancel,
          work: staging,
          allowTrimIntro: args['allowTrimIntro'] != false,
          allowTrimOutro: args['allowTrimOutro'] != false,
          melodyEdit: melody as Json?,
        );
      } else {
        _active[request] = 'native-preview';
      }
      check();
      final take = await app._takes.create(
        request: request,
        account: account,
        outgoing: source.first,
        incoming: source.last,
        cut: aStart,
        cue: bStart,
        overlap: overlap,
        tempo: tempo as num?,
        layered: layered,
        check: check,
      );
      final file = take.bridge.file;
      final duration = _integer(take.timing['totalMs']);
      return {
        'ok': true,
        'path': file.path,
        'request_id': request,
        'takeRef': take.reference,
        'method': ?method?.key,
        'quality': ?take.quality,
        'leadInMs': 0,
        'transitionMs': take.overlapMs,
        'totalMs': duration,
        'tailStartMs': take.timing['restStartItemMs'],
        'outgoingSegmentStartMs': take.bridge.cut,
        'incomingTailStartSourceMs': take.timing['restStartSourceMs'],
        'tempoRatio': take.timing['tempoRatio'],
        'limiterReductionDb': take.timing['limiterReductionDb'],
        'incomingResumeMs': take.bridge.incomingEnd,
        'track': _asTrack(file, '${a.title} → ${b.title}', duration),
      };
    } finally {
      _jobCancellation.remove(request);
      _active.remove(request);
      if (work != null && await work.exists()) {
        await work.delete(recursive: true);
      }
    }
  }

  Future<void> _decodeTrack(
    _MediaInput input,
    File output,
    String request,
  ) async {
    var duration = input.track.durationMs;
    if (duration <= 0) {
      final result = await Bridge.call('audio_get_features', {
        ...input.deck(0, gapless: true),
        'requestId': '$request-duration',
        'maxWorkMs': 30000,
      });
      final seconds = result is Json ? result['durationS'] : null;
      if (seconds is num) duration = (seconds * 1000).round();
    }
    if (duration <= 0) throw StateError('无法确定音频时长。');
    final raw = File('${output.path}.pcm');
    final writer = await output.open(mode: FileMode.writeOnly);
    try {
      await writer.writeFrom(Uint8List(44));
      var dataBytes = 0;
      var rate = 0;
      var channels = 0;
      // Rust's window decoder emits raw PCM. Keep its working allocation bounded.
      const window = 12000;
      for (var start = 0; start < duration; start += window) {
        if (_active[request] == 'cancelled') {
          throw const BridgeException('cancelled');
        }
        final result = await Bridge.call('audio_decode_window', {
          'requestId': '$request-decode',
          'deck': input.deck(start, gapless: true),
          'endMs': math.min(duration, start + window),
          'outputPath': raw.path,
        });
        if (result is! Json) throw const BridgeException('invalid_response');
        final nextRate = _integer(result['sampleRate']);
        final nextChannels = _integer(result['channels']);
        rate = rate == 0 ? nextRate : rate;
        channels = channels == 0 ? nextChannels : channels;
        final bytes = await raw.length();
        if (rate != nextRate ||
            channels != nextChannels ||
            bytes != _integer(result['frames']) * channels * 4 ||
            dataBytes + bytes > 1024 * 1024 * 1024 - 44) {
          throw StateError('音频格式或大小超出 Studio 的移动处理范围。');
        }
        await for (final chunk in raw.openRead()) {
          await writer.writeFrom(chunk);
        }
        dataBytes += bytes;
      }
      await writer.setPosition(0);
      await writer.writeFrom(_waveHeader(rate, channels, dataBytes));
    } finally {
      await writer.close();
      if (await raw.exists()) await raw.delete();
    }
  }

  Future<int> _packagePcm(File output, File raw, Json metadata) async {
    final frames = _integer(metadata['frames']);
    final channels = _integer(metadata['channels']);
    final bytes = await raw.length();
    if (bytes != frames * channels * 4) {
      throw const BridgeException('invalid_response');
    }
    final header = _waveHeader(
      _integer(metadata['sampleRate']),
      channels,
      bytes,
    );
    final writer = output.openWrite();
    try {
      writer.add(header);
      await writer.addStream(raw.openRead());
    } finally {
      await writer.close();
    }
    return frames;
  }

  static Uint8List _waveHeader(
    int rate,
    int channels,
    int size, {
    int bits = 32,
    int format = 3,
  }) {
    if (rate <= 0 || channels <= 0 || size <= 0 || size > 0xffffffff - 36) {
      throw const BridgeException('invalid_response');
    }
    final header = ByteData(44)
      ..setUint32(0, 0x52494646)
      ..setUint32(4, size + 36 + (size.isOdd ? 1 : 0), Endian.little)
      ..setUint32(8, 0x57415645)
      ..setUint32(12, 0x666d7420)
      ..setUint32(16, 16, Endian.little)
      ..setUint16(20, format, Endian.little)
      ..setUint16(22, channels, Endian.little)
      ..setUint32(24, rate, Endian.little)
      ..setUint32(28, rate * channels * bits ~/ 8, Endian.little)
      ..setUint16(32, channels * bits ~/ 8, Endian.little)
      ..setUint16(34, bits, Endian.little)
      ..setUint32(36, 0x64617461)
      ..setUint32(40, size, Endian.little);
    return header.buffer.asUint8List();
  }

  Future<File> _output(String operation, {String extension = 'wav'}) async {
    final dir = await _studioDirectory();
    return File(
      path.join(
        dir.path,
        '$operation-${DateTime.now().microsecondsSinceEpoch}.$extension',
      ),
    );
  }

  Json _asTrack(File file, String title, int duration) => Track(
    id: file.path,
    title: title,
    provider: 'local',
    url: file.absolute.uri.toString(),
    durationMs: duration,
  ).toJson();
}
