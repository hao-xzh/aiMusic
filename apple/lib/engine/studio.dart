part of '../engine.dart';

class _Studio {
  _Studio(this.app);
  final PlaybackEngine app;
  final Map<String, String> _active = {};
  final Map<String, String> _nativeChild = {};
  int _nextChild = 0;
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
    if (request is String &&
        request.isNotEmpty &&
        const {
          'audio_get_features',
          'audio_get_structure',
          'audio_decode_window',
        }.contains(command)) {
      if (_active.containsKey(request)) {
        throw ArgumentError('Studio 作业编号无效或正在使用。');
      }
      _active[request] = 'native-audio';
      try {
        return await _bridgeAudio(command.toString(), values, request);
      } finally {
        _active.remove(request);
      }
    }
    return _bridgeAudio(command.toString(), values, null);
  }

  Future<Json> _bridgeAudio(
    String command,
    Json values,
    String? request,
  ) async {
    if (values['track'] case final Json song) {
      final track = Track.fromJson(song);
      final input = await app._source(track);
      if (request != null) _checkJob(request);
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
      if (values['targetSampleRate'] == null) values['actualFramesOnly'] = true;
      final output = values['outputPath'];
      if (output != null) {
        final decoded = await Bridge.call(command, values);
        if (request != null) _checkJob(request);
        if (decoded is! Json) throw const BridgeException('invalid_response');
        return decoded;
      }
      final wave = await _output('decode');
      final raw = File('${wave.path}.pcm');
      var complete = false;
      try {
        if (request != null) _checkJob(request);
        final result = await Bridge.call(command, {
          ...values,
          'outputPath': raw.path,
        });
        if (request != null) _checkJob(request);
        if (result is! Json || _integer(result['frames']) <= 0) {
          throw const BridgeException('invalid_response');
        }
        final frames = await _packagePcm(wave, raw, result);
        if (request != null) _checkJob(request);
        final duration = (frames * 1000 / _integer(result['sampleRate']))
            .round();
        final response = {
          ...result,
          'path': wave.path,
          'request_id': ?request,
          'durationMs': duration,
          'track': _asTrack(wave, '音频片段', duration),
        };
        complete = true;
        return response;
      } finally {
        if (!complete && await wave.exists()) await wave.delete();
        if (await raw.exists()) await raw.delete();
      }
    }
    if (command == 'audio_render_transition' ||
        command == 'audio_render_splice' ||
        command == 'audio_edit_stem') {
      values['outputPath'] ??= (await _output(
        command,
        extension: command == 'audio_edit_stem' ? 'f32' : 'wav',
      )).path;
    }
    final result = await Bridge.call(command, values);
    if (request != null) _checkJob(request);
    if (result is! Json) return {'ok': true, 'result': result};
    final output = result['path'] ?? values['outputPath'];
    if (output is String && await File(output).exists()) {
      return {
        ...result,
        'path': output,
        if (command != 'audio_edit_stem')
          'track': _asTrack(
            File(output),
            command,
            _integer(result['totalMs'] ?? result['durationMs']),
          ),
      };
    }
    return result;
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
    Directory? work;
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
        var input = track != null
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
        work = await app._cache.splice.createTemp('studio-input-');
        _checkJob(request);
        // Keep one local source for all decode windows.
        if (input.localPath == null) {
          final uri = input.uri!;
          final ext = path.posix.extension(uri.path).toLowerCase();
          final source = File(
            path.join(
              work.path,
              _PlaybackCache._extensions.contains(ext)
                  ? 'source$ext'
                  : 'source',
            ),
          );
          final prepared = await _nativeStep(request, 'studio_prepare_input', {
            'trackId': _rustTrackId(input.track, input.account),
            'url': uri.toString(),
            'outputPath': source.path,
          });
          _checkJob(request);
          if (prepared is! Json ||
              prepared['ok'] != true ||
              prepared['path'] != source.path) {
            throw const BridgeException('invalid_response');
          }
          input = _MediaInput(input.track, source.uri, account: input.account);
        }
        final temporary = File(path.join(work.path, 'input.wav'));
        await _decodeTrack(input, temporary, request);
        wave = temporary;
      }
      if (_active[request] == 'cancelled') {
        throw const BridgeException('cancelled');
      }
      final requested = args['output'];
      final customOutput = requested is String && requested.isNotEmpty;
      final output = customOutput
          ? File(requested)
          : await _output('transform');
      if (_active[request] == 'cancelled') {
        throw const BridgeException('cancelled');
      }
      final result = await _nativeStep(request, 'studio_transform', {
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
      if (_active[request] == 'cancelled') {
        if (!customOutput) await output.delete();
        throw const BridgeException('cancelled');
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
      if (work != null && await work.exists()) {
        await work.delete(recursive: true);
      }
    }
  }

  // One parent can decode several sources and transform multiple spans.
  // A retired native ID must never mask an early cancellation of the next call.
  Future<dynamic> _nativeStep(String request, String command, Json args) async {
    _checkJob(request);
    final transform = command == 'studio_transform';
    final child = '$request-step-${++_nextChild}';
    _active[request] = transform ? 'transform' : 'decoding';
    _nativeChild[request] = child;
    try {
      return await Bridge.call(command, {
        ...args,
        if (transform) 'request_id': child else 'requestId': child,
      });
    } finally {
      _nativeChild.remove(request);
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
    final signals = <Future<dynamic>>[];
    if (_jobCancellation[request] case final file?) {
      signals.add(file.writeAsString('cancelled', flush: true));
    }
    if (stage == 'decoding' || stage == 'transform') {
      final child = _nativeChild[request];
      if (child != null) {
        signals.add(
          stage == 'transform'
              ? Bridge.call('studio_cancel', {'request_id': child})
              : Bridge.call('audio_cancel_features', {'requestId': child}),
        );
      }
    } else if (stage == 'native-audio' ||
        stage == 'native-preview' ||
        stage == 'layered-preview') {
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
      signals.addAll(
        ids.map(
          (id) => Bridge.call('audio_cancel_features', {'requestId': id}),
        ),
      );
    }
    await Future.wait(signals);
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
    String request, {
    ({int frames, int rate, int channels})? legacyImport,
  }) async {
    const maxBytes = 1024 * 1024 * 1024 - 44;
    if (legacyImport != null &&
        legacyImport.frames > maxBytes ~/ (legacyImport.channels * 4)) {
      throw StateError('音频格式或大小超出 Studio 的移动处理范围。');
    }
    final duration = legacyImport == null
        ? input.track.durationMs
        : (legacyImport.frames * 1000 / legacyImport.rate).round();
    final raw = File('${output.path}.pcm');
    final writer = await output.open(mode: FileMode.writeOnly);
    try {
      await writer.writeFrom(Uint8List(44));
      var dataBytes = 0;
      var rate = 0;
      var channels = 0;
      // Unknown durations end at the first short window, or an empty window
      // when the source ends exactly on a boundary.
      const window = 12000;
      for (var start = 0; duration <= 0 || start < duration; start += window) {
        final end = duration > 0
            ? math.min(duration, start + window)
            : start + window;
        final result = await _nativeStep(request, 'audio_decode_window', {
          'deck': input.deck(start, gapless: true),
          'endMs': end,
          'actualFramesOnly': true,
          'outputPath': raw.path,
        });
        _checkJob(request);
        if (result is! Json) throw const BridgeException('invalid_response');
        final nextRate = _integer(result['sampleRate']);
        final nextChannels = _integer(result['channels']);
        final frames = result['frames'];
        rate = rate == 0 ? nextRate : rate;
        channels = channels == 0 ? nextChannels : channels;
        final bytes = await raw.length();
        if (rate <= 0 ||
            channels <= 0 ||
            (legacyImport != null &&
                (legacyImport.rate != rate ||
                    legacyImport.channels != channels)) ||
            rate != nextRate ||
            channels != nextChannels ||
            frames is! int ||
            frames < 0 ||
            bytes != frames * channels * 4 ||
            dataBytes + bytes > maxBytes) {
          throw StateError('音频格式或大小超出 Studio 的移动处理范围。');
        }
        if (frames == 0) break;
        await for (final chunk in raw.openRead()) {
          _checkJob(request);
          await writer.writeFrom(chunk);
        }
        dataBytes += bytes;
        if (frames * 1000 < (end - start) * rate) break;
      }
      _checkJob(request);
      if (dataBytes == 0) throw StateError('无法读取可编辑的音频。');
      if (legacyImport != null) {
        final registeredBytes = legacyImport.frames * channels * 4;
        if (registeredBytes > dataBytes) {
          // Legacy imports measured untrimmed audio in float seconds rounded
          // to milliseconds. Probe only that endpoint, allowing for both
          // rounding steps, before restoring the last window's silent tail.
          if (registeredBytes - dataBytes >
              window ~/ 1000 * rate * channels * 4) {
            throw StateError('音频素材与登记格式或选区不一致。');
          }
          final tail = await _nativeStep(request, 'audio_decode_window', {
            'deck': input.deck(math.max(0, duration - 3), gapless: false),
            'endMs': duration,
            'actualFramesOnly': true,
            'outputPath': raw.path,
          });
          _checkJob(request);
          if (tail is! Json ||
              tail['sampleRate'] != rate ||
              tail['channels'] != channels ||
              _integer(tail['frames']) <= 0 ||
              await raw.length() != _integer(tail['frames']) * channels * 4) {
            throw StateError('音频素材与登记格式或选区不一致。');
          }
          _checkJob(request);
        }
        if (registeredBytes != dataBytes) {
          await writer.truncate(44 + registeredBytes);
          dataBytes = registeredBytes;
        }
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
