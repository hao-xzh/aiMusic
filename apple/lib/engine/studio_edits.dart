part of '../engine.dart';

class _PcmWave {
  _PcmWave(
    this._file,
    this.rate,
    this.channels,
    this.frames,
    this._offset,
    this._format,
    this._bits,
  );
  final RandomAccessFile _file;
  final int rate, channels, frames;
  final int _offset, _format, _bits;

  static _PcmWave open(File source) {
    final file = source.openSync();
    try {
      final length = file.lengthSync();
      if (length < 44) throw const FormatException('音频文件不完整。');
      final head = ByteData.sublistView(file.readSync(12));
      if (head.getUint32(0) != 0x52494646 || head.getUint32(8) != 0x57415645) {
        throw const FormatException('请选择 PCM 或浮点 WAV 文件。');
      }
      int? format, bits, channels, rate, stride, dataOffset, dataSize;
      while (file.positionSync() + 8 <= length) {
        final chunk = ByteData.sublistView(file.readSync(8));
        final id = chunk.getUint32(0);
        final size = chunk.getUint32(4, Endian.little);
        final start = file.positionSync();
        if (start + size > length) throw const FormatException('音频数据块不完整。');
        if (id == 0x666d7420) {
          if (size < 16 || size > 4096) {
            throw const FormatException('WAV 编码头无效。');
          }
          final info = ByteData.sublistView(file.readSync(size));
          format = info.getUint16(0, Endian.little);
          channels = info.getUint16(2, Endian.little);
          rate = info.getUint32(4, Endian.little);
          stride = info.getUint16(12, Endian.little);
          bits = info.getUint16(14, Endian.little);
          if (format == 0xfffe && size >= 40) {
            format = info.getUint16(24, Endian.little);
          }
        } else if (id == 0x64617461) {
          dataOffset = start;
          dataSize = size;
        }
        if (rate != null && dataOffset != null) break;
        file.setPositionSync(start + size + (size.isOdd ? 1 : 0));
      }
      if (channels == null ||
          channels < 1 ||
          channels > 2 ||
          rate == null ||
          rate < 8000 ||
          rate > 384000 ||
          bits == null ||
          stride == null ||
          stride != channels * (bits ~/ 8) ||
          dataOffset == null ||
          dataSize == null ||
          dataSize <= 0 ||
          dataSize % stride != 0 ||
          !(format == 1 && const {16, 24, 32}.contains(bits) ||
              format == 3 && bits == 32)) {
        throw const FormatException('请选择支持的单声道或双声道 WAV。');
      }
      return _PcmWave(
        file,
        rate,
        channels,
        dataSize ~/ stride,
        dataOffset,
        format!,
        bits,
      );
    } catch (_) {
      file.closeSync();
      rethrow;
    }
  }

  Float32List read(int start, int count) {
    final width = _bits ~/ 8;
    final length = count * channels;
    _file.setPositionSync(_offset + start * channels * width);
    final bytes = _file.readSync(length * width);
    if (bytes.length != length * width) {
      throw const FormatException('音频数据未完整读取。');
    }
    final data = ByteData.sublistView(bytes);
    final result = Float32List(length);
    for (var i = 0; i < length; i++) {
      final offset = i * width;
      final sample = switch ((_format, _bits)) {
        (3, 32) => data.getFloat32(offset, Endian.little),
        (1, 16) => data.getInt16(offset, Endian.little) / 32768,
        (1, 24) =>
          (bytes[offset] |
                  (bytes[offset + 1] << 8) |
                  (data.getInt8(offset + 2) << 16)) /
              8388608,
        _ => data.getInt32(offset, Endian.little) / 2147483648,
      };
      if (!sample.isFinite) throw const FormatException('音频包含无效采样。');
      result[i] = sample;
    }
    return result;
  }

  void close() => _file.closeSync();
}

class _WaveOutput {
  _WaveOutput(File file, this.rate, this.channels, this.frames)
    : _writer = file.openSync(mode: FileMode.writeOnly) {
    try {
      _writer.writeFromSync(
        _Studio._waveHeader(rate, channels, frames * channels * 4),
      );
    } catch (_) {
      _writer.closeSync();
      rethrow;
    }
  }

  final int rate, channels, frames;
  final RandomAccessFile _writer;
  int _samples = 0;
  double _peak = 0;
  double _power = 0;

  void write(Float32List samples) {
    final out = ByteData(samples.length * 4);
    for (var i = 0; i < samples.length; i++) {
      final sample = samples[i];
      if (!sample.isFinite) throw const FormatException('音频处理产生了无效采样。');
      _peak = math.max(_peak, sample.abs());
      _power += sample * sample;
      out.setFloat32(i * 4, sample, Endian.little);
    }
    _samples += samples.length;
    _writer.writeFromSync(out.buffer.asUint8List());
  }

  Json levels() {
    if (_samples != frames * channels) throw StateError('音频处理未写满预期帧数。');
    return {
      'peak_dbfs': _toDb(_peak),
      'rms_dbfs': _toDb(math.sqrt(_power / _samples)),
    };
  }

  void close() => _writer.closeSync();
}

double? _toDb(double amplitude) =>
    amplitude > 0 ? 20 * math.log(amplitude) / math.ln10 : null;
double _fromDb(num db) => math.pow(10, db / 20).toDouble();

void _checkStudioCancellation(File file) {
  if (file.existsSync()) throw const BridgeException('cancelled');
}

int? _optionalInt(Json values, String name) {
  final raw = values[name];
  if (raw == null) return null;
  if (raw is! int) throw ArgumentError('$name 必须为整数。');
  return raw;
}

Float32List _resample(
  Float32List source,
  int frames,
  int channels,
  int count,
  int outputChannels,
) {
  if (frames == count && channels == outputChannels) return source;
  final result = Float32List(count * outputChannels);
  final scale = frames / count;
  final bandwidth = math.min(1.0, 1 / scale);
  for (var frame = 0; frame < count; frame++) {
    final position = frame * scale;
    final at = position.floor();
    var weight = 0.0, left = 0.0, right = 0.0;
    if (frames == count) {
      left = source[at * channels];
      right = source[at * channels + channels - 1];
      weight = 1;
    } else {
      for (var tap = -7; tap <= 8; tap++) {
        final delta = at + tap - position;
        final angle = math.pi * delta * bandwidth;
        final sinc = angle.abs() < 1e-7 ? 1.0 : math.sin(angle) / angle;
        final gain = sinc * (.5 + .5 * math.cos(math.pi * delta / 8));
        final sample = (at + tap).clamp(0, frames - 1) * channels;
        left += source[sample] * gain;
        right += source[sample + channels - 1] * gain;
        weight += gain;
      }
    }
    if (outputChannels == 1) {
      result[frame] = (left + right) / (2 * weight);
    } else {
      result[frame * 2] = left / weight;
      result[frame * 2 + 1] = right / weight;
    }
  }
  return result;
}

extension _StudioEdits on _Studio {
  String _beginJob(Json args) {
    final id =
        (args['request_id'] ??
                args['requestId'] ??
                'pipo-studio-${DateTime.now().microsecondsSinceEpoch}')
            .toString();
    if (!RegExp(r'^[A-Za-z0-9_-]{1,100}$').hasMatch(id) ||
        _active.containsKey(id)) {
      throw ArgumentError('Studio 作业编号无效或正在使用。');
    }
    if (_jobCancellation.isNotEmpty ||
        _active.containsValue('preparing-local')) {
      throw StateError('已有本地 Studio 作业正在处理。');
    }
    _active[id] = 'preparing-local';
    return id;
  }

  void _checkJob(String request) {
    if (_active[request] == 'cancelled') {
      throw const BridgeException('cancelled');
    }
  }

  Future<Directory> _studioDirectory() async {
    final docs = await getApplicationDocumentsDirectory();
    return Directory(
      path.join(docs.path, 'Pipo Studio'),
    ).create(recursive: true);
  }

  Future<({File file, String title})> _prepareLocalWave(
    Json args,
    String request,
    Directory work, {
    String stem = 'input',
  }) async {
    final track = args['track'] is Json
        ? Track.fromJson(args['track'] as Json)
        : null;
    final raw = args['input'];
    File? file;
    if (track != null) {
      final uri = Uri.tryParse(track.url);
      if (uri?.scheme == 'file') file = File(uri!.toFilePath());
      file ??= await app._cache.lookup(track);
    } else if (raw is String && raw.isNotEmpty) {
      file = File(
        raw.startsWith('file://') ? Uri.parse(raw).toFilePath() : raw,
      );
    }
    if (file == null || !file.isAbsolute || !await file.exists()) {
      throw StateError('请选择本地或已完整缓存的音频。');
    }
    final title = track?.title ?? path.basenameWithoutExtension(file.path);
    if (path.extension(file.path).toLowerCase() == '.wav') {
      return (file: file, title: title);
    }
    final wave = File(path.join(work.path, '$stem.wav'));
    _checkJob(request);
    final meta =
        track ??
        Track(
          id: file.path,
          title: title,
          provider: 'local',
          url: file.uri.toString(),
        );
    await _decodeTrack(
      _MediaInput(meta, file.uri),
      wave,
      request,
      legacyImport: args['legacy_import'],
    );
    _checkJob(request);
    _active[request] = 'preparing-local';
    return (file: wave, title: title);
  }

  Future<Json> _editFile(String command, Json args) async {
    final request = _beginJob(args);
    Directory? work;
    try {
      final root = await _studioDirectory();
      final directory = await root.createTemp('.edit-');
      work = directory;
      _checkJob(request);
      final cancel = File(path.join(directory.path, '.cancel'));
      _jobCancellation[request] = cancel;
      final inputs = <({String file, Json spec})>[];
      String? title;
      if (command == 'edit_stems' && args['tracks'] is List) {
        final tracks = args['tracks'] as List;
        if (tracks.isEmpty ||
            tracks.length > 16 ||
            tracks.any((entry) => entry is! Json)) {
          throw ArgumentError('请选择 1–16 条可混合的分轨。');
        }
        for (final (index, spec) in tracks.cast<Json>().indexed) {
          final audio = await _prepareLocalWave(
            spec,
            request,
            directory,
            stem: 'stem-$index',
          );
          _checkJob(request);
          title ??= audio.title;
          inputs.add((file: audio.file.path, spec: spec));
        }
      } else {
        final audio = await _prepareLocalWave(args, request, directory);
        _checkJob(request);
        title = audio.title;
        inputs.add((file: audio.file.path, spec: args));
      }
      final staging = File(path.join(directory.path, 'output.wav'));
      final job = _EditJob(command, inputs, args, staging.path, cancel.path);
      final result = await _editInWorker(job);
      _checkJob(request);
      if (!await staging.exists()) {
        return {'ok': true, ...result, 'request_id': request};
      }
      final output = await staging.rename(
        path.join(
          root.path,
          '$command-${path.basename(directory.path).substring('.edit-'.length)}.wav',
        ),
      );
      return {
        'ok': true,
        ...result,
        'request_id': request,
        'path': output.path,
        'track': _asTrack(
          output,
          title ?? command,
          _integer(result['durationMs']),
        ),
      };
    } finally {
      _jobCancellation.remove(request);
      _active.remove(request);
      if (work != null && await work.exists()) {
        await work.delete(recursive: true);
      }
    }
  }
}

class _EditJob {
  const _EditJob(
    this.command,
    this.inputs,
    this.args,
    this.output,
    this.cancel,
  );
  final String command, output, cancel;
  final List<({String file, Json spec})> inputs;
  final Json args;
}

Future<Json> _editInWorker(_EditJob job) => Isolate.run(() => _runEdits(job));

Json _runEdits(_EditJob job) {
  final sources = <_PcmWave>[];
  _WaveOutput? output;
  final cancellation = File(job.cancel);
  try {
    for (final entry in job.inputs) {
      sources.add(_PcmWave.open(File(entry.file)));
    }
    final source = sources.first;
    if (sources.any(
      (entry) =>
          entry.rate != source.rate ||
          entry.channels != source.channels ||
          entry.frames != source.frames,
    )) {
      throw StateError('混音素材的帧数、采样率与声道须对齐。');
    }
    final args = job.args;
    final rate = source.rate;
    final channels = source.channels;
    final start =
        _optionalInt(args, 'start_frame') ??
        _optionalInt(args, 'source_start_frame') ??
        ((_optionalInt(args, 'startMs') ?? 0) * rate / 1000).round();
    final requestedFrames =
        _optionalInt(args, 'frame_count') ??
        _optionalInt(args, 'source_frame_count');
    final endMs = _optionalInt(args, 'endMs');
    final end = requestedFrames == null
        ? endMs == null
              ? source.frames
              : (endMs * rate / 1000).round()
        : start + requestedFrames;
    if (start < 0 || end > source.frames || end <= start) {
      throw ArgumentError('编辑范围超出源素材时长。');
    }
    final frames = end - start;
    final properties = {
      'sample_rate': rate,
      'channels': channels,
      'frames': frames,
      'source_start_frame': start,
      'source_frame_count': frames,
      'durationMs': (frames * 1000 / rate).round(),
    };
    final operations = args['operations'];
    if (job.command == 'repair_audio' &&
        operations is List &&
        operations.contains('denoise')) {
      return _repairSpectralFile(
        source,
        start,
        end,
        args,
        File(job.output),
        cancellation,
      );
    }
    if (job.command == 'detect_slices') {
      return {
        ...properties,
        'slices': _slices(source, start, end, args, cancellation),
      };
    }
    if (job.command == 'normalize_master') {
      return _normalizeMaster(
        source,
        start,
        end,
        args,
        File(job.output),
        cancellation,
      );
    }
    if (job.command == 'measure_audio' ||
        job.command == 'analyze_render_audio') {
      final meter = _meterAudio(source, start, end, cancellation);
      final measurement = meter.result();
      return {...properties, ...measurement, 'measurement': measurement};
    }
    if (job.command == 'get_waveform') {
      return {
        ...properties,
        ..._measure(
          source,
          start,
          end,
          (_optionalInt(args, 'bins') ?? 120).clamp(1, 1200),
          cancellation,
        ),
      };
    }
    final mode = args['mode'] ?? (job.command == 'edit_stems' ? 'mix' : 'trim');
    if (job.command == 'edit_audio_clips' &&
        !const {'trim', 'gain', 'fade', 'reverse'}.contains(mode)) {
      throw ArgumentError('请选择裁剪、增益、淡入淡出或反转。');
    }
    if (job.command == 'edit_stems' && mode != 'mix') {
      throw ArgumentError('分轨文件支持混合模式。');
    }
    final fadeIn = ((_optionalInt(args, 'fade_in_ms') ?? 0) * rate / 1000)
        .round()
        .clamp(0, frames);
    final fadeOut = ((_optionalInt(args, 'fade_out_ms') ?? 0) * rate / 1000)
        .round()
        .clamp(0, frames);
    final hasSolo = job.inputs.any(
      (input) => input.spec['solo'] == true && input.spec['mute'] != true,
    );
    final gains = job.inputs.map((entry) {
      final spec = entry.spec;
      final gain = spec['gain_db'] ?? 0;
      final pan = spec['pan'] ?? 0;
      if (gain is! num ||
          !gain.isFinite ||
          gain < -96 ||
          gain > 24 ||
          pan is! num ||
          !pan.isFinite ||
          pan < -1 ||
          pan > 1) {
        throw ArgumentError('请检查增益或声像范围。');
      }
      final magnitude =
          spec['mute'] == true || (hasSolo && spec['solo'] != true)
          ? 0.0
          : _fromDb(gain);
      return (
        magnitude * (pan > 0 ? 1 - pan : 1),
        magnitude * (pan < 0 ? 1 + pan : 1),
      );
    }).toList();
    final repair = job.command == 'repair_audio'
        ? _RepairState(args, rate, channels)
        : null;
    if (repair?.removeDc == true) {
      repair!.prepare(source, start, end, cancellation);
    }
    output = _WaveOutput(File(job.output), rate, channels, frames);
    const block = 8192;
    for (var offset = 0; offset < frames; offset += block) {
      _checkStudioCancellation(cancellation);
      final count = math.min(block, frames - offset);
      final mix = Float32List(count * channels);
      for (final (index, input) in sources.indexed) {
        final gain = gains[index];
        if (gain.$1 == 0 && gain.$2 == 0) continue;
        final reverse = mode == 'reverse';
        final data = input.read(
          reverse ? end - offset - count : start + offset,
          count,
        );
        for (var frame = 0; frame < count; frame++) {
          final position = offset + frame;
          final sourceFrame = (reverse ? count - 1 - frame : frame) * channels;
          final inGain = fadeIn > 0 ? (position / fadeIn).clamp(0.0, 1.0) : 1.0;
          final outGain = fadeOut > 0
              ? ((frames - position - 1) / fadeOut).clamp(0.0, 1.0)
              : 1.0;
          final envelope = inGain * outGain;
          mix[frame * channels] += data[sourceFrame] * gain.$1 * envelope;
          if (channels == 2) {
            mix[frame * channels + 1] +=
                data[sourceFrame + 1] * gain.$2 * envelope;
          }
        }
      }
      repair?.apply(mix);
      output.write(mix);
    }
    return {...properties, 'levels': output.levels()};
  } finally {
    output?.close();
    for (final source in sources) {
      source.close();
    }
  }
}

Json _measure(_PcmWave source, int start, int end, int bins, File cancel) {
  final buckets = List<double>.filled(bins, 0);
  var power = 0.0;
  var peak = 0.0;
  for (var offset = start; offset < end; offset += 8192) {
    _checkStudioCancellation(cancel);
    final count = math.min(8192, end - offset);
    final samples = source.read(offset, count);
    for (var i = 0; i < samples.length; i++) {
      final amplitude = samples[i].abs();
      final bin =
          (offset - start + i ~/ source.channels) * bins ~/ (end - start);
      power += amplitude * amplitude;
      peak = math.max(peak, amplitude);
      buckets[bin] = math.max(buckets[bin], amplitude);
    }
  }
  return {
    'peak_dbfs': _toDb(peak),
    'rms_dbfs': _toDb(math.sqrt(power / ((end - start) * source.channels))),
    'peaks': buckets,
  };
}

List<Json> _slices(
  _PcmWave source,
  int start,
  int end,
  Json args,
  File cancel,
) {
  final mode = args['mode'] ?? 'equal';
  final markers = <int>{start, end};
  if (mode == 'equal') {
    final count = (_optionalInt(args, 'parts') ?? 16).clamp(
      1,
      math.min(4096, end - start),
    );
    for (var i = 1; i < count; i++) {
      markers.add(start + ((end - start) * i / count).round());
    }
  } else if (const {'manual', 'lyrics', 'transient', 'beat'}.contains(mode) &&
      args['markers'] is List) {
    final supplied = args['markers'] as List;
    if (supplied.length > 4095 ||
        supplied.any(
          (marker) => marker is! int || marker <= start || marker >= end,
        )) {
      throw ArgumentError('切片标记需为所选范围内的源帧。');
    }
    markers.addAll(supplied.cast<int>());
  } else if ((mode == 'beat' || mode == 'transient') &&
      args['analysis_start_frame'] is int &&
      args['analysis_frame_count'] is int) {
    final first = args['analysis_start_frame'] as int;
    final count = args['analysis_frame_count'] as int;
    if (first < 0 || count <= 0 || count > source.frames - first) {
      throw ArgumentError('分析范围超出源素材时长。');
    }
    final detected = _rhythmMarkers(
      source,
      first,
      count,
      beats: mode == 'beat',
      cancel: cancel,
    ).where((frame) => frame > start && frame < end).toSet().toList();
    if (detected.isEmpty) return const [];
    if (args['snap_zero'] == false) {
      markers.addAll(detected);
    } else {
      final radius = math.max(1, (source.rate * .002).round());
      var previous = start;
      for (final (index, frame) in detected.indexed) {
        _checkStudioCancellation(cancel);
        final next = index + 1 < detected.length ? detected[index + 1] : end;
        previous = _snapSliceMarker(
          source,
          frame,
          math.max(previous + 1, frame - radius),
          math.min(next - 1, frame + radius),
        );
        markers.add(previous);
      }
    }
  } else {
    throw ArgumentError('此模式需要真实歌词、拍点或起音分析的源帧标记。');
  }
  final sorted = markers.toList()..sort();
  return [
    for (var i = 0; i + 1 < sorted.length; i++)
      {
        'start_frame': sorted[i],
        'frame_count': sorted[i + 1] - sorted[i],
        'start_ms': (sorted[i] * 1000 / source.rate).round(),
        'end_ms': (sorted[i + 1] * 1000 / source.rate).round(),
      },
  ];
}

int _snapSliceMarker(_PcmWave source, int marker, int first, int last) {
  final pcm = source.read(first, last - first + 1);
  var quietest = marker, quietestLevel = double.infinity;
  var previous = 0.0;
  int? crossing;
  for (var frame = first; frame <= last; frame++) {
    final at = (frame - first) * source.channels;
    final sample = source.channels == 1 ? pcm[at] : (pcm[at] + pcm[at + 1]) / 2;
    if (frame > first &&
        (sample >= 0) != (previous >= 0) &&
        (crossing == null ||
            (frame - marker).abs() < (crossing - marker).abs())) {
      crossing = frame;
    }
    if (sample.abs() < quietestLevel) {
      quietest = frame;
      quietestLevel = sample.abs();
    }
    previous = sample;
  }
  return crossing ?? quietest;
}

class _RepairState {
  _RepairState(Json args, this.rate, this.channels)
    : operations = ((args['operations'] as List?) ?? ['remove_dc'])
          .whereType<String>()
          .toSet(),
      dc = Float64List(channels),
      _previous = Float64List(channels),
      _previousTwo = Float64List(channels),
      _filters = List.generate(channels, (_) => <_StudioNotch>[]),
      gate = _fromDb(
        (args['gate_threshold_db'] as num? ?? -55).clamp(-90, -10),
      ),
      deess = _fromDb(
        (args['deess_threshold_db'] as num? ?? -24).clamp(-60, 0),
      ) {
    if (operations.isEmpty ||
        operations.difference(const {
          'remove_dc',
          'dehum',
          'declick',
          'deess',
          'silence_gate',
        }).isNotEmpty) {
      throw ArgumentError('支持直流偏移、工频嗡声、爆点、齿音和静音门修复。');
    }
    if (operations.contains('dehum')) {
      final hz = (args['hum_hz'] as num? ?? 50).clamp(40, 70);
      for (final channel in _filters) {
        for (var i = 1; i <= 4; i++) {
          channel.add(_StudioNotch(hz * i / rate));
        }
      }
    }
  }

  final int rate, channels;
  final Set<String> operations;
  final Float64List dc, _previous, _previousTwo;
  final List<List<_StudioNotch>> _filters;
  final double gate, deess;
  bool get removeDc => operations.contains('remove_dc');
  int _observed = 0;

  void prepare(_PcmWave input, int start, int end, File cancel) {
    for (var first = start; first < end; first += 8192) {
      _checkStudioCancellation(cancel);
      final block = input.read(first, math.min(8192, end - first));
      for (var i = 0; i < block.length; i++) {
        dc[i % channels] += block[i];
      }
    }
    for (var channel = 0; channel < channels; channel++) {
      dc[channel] /= end - start;
    }
  }

  void apply(Float32List samples) {
    final click = operations.contains('declick');
    final sibilants = operations.contains('deess');
    final silence = operations.contains('silence_gate');
    for (var i = 0; i < samples.length; i++) {
      final ch = i % channels;
      var value = samples[i] - dc[ch];
      for (final notch in _filters[ch]) {
        value = notch.filter(value);
      }
      if (click &&
          _observed >= 2 * channels &&
          (value - _previous[ch]).abs() > .55 &&
          (_previous[ch] - _previousTwo[ch]).abs() < .12 &&
          i + channels < samples.length &&
          (samples[i + channels] - _previous[ch]).abs() < .12) {
        value = (_previous[ch] + samples[i + channels]) * .5;
      }
      final change = value - _previous[ch];
      _previousTwo[ch] = _previous[ch];
      _previous[ch] = value;
      _observed++;
      if (sibilants && change.abs() > deess) {
        value += (change.clamp(-deess, deess) - change) * .35;
      }
      if (silence && value.abs() < gate) value *= value.abs() / gate;
      samples[i] = value;
    }
  }
}

class _StudioNotch {
  _StudioNotch(double fraction)
    : _alpha = math.sin(2 * math.pi * fraction) / 60,
      _cos = -2 * math.cos(2 * math.pi * fraction);
  final double _alpha, _cos;
  double _first = 0, _second = 0;

  double filter(double sample) {
    final output = sample / (1 + _alpha) + _first;
    _first = _cos * (sample - output) / (1 + _alpha) + _second;
    _second = (sample - (1 - _alpha) * output) / (1 + _alpha);
    return output;
  }
}
