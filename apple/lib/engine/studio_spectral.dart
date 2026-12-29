part of '../engine.dart';

extension _StudioSpectral on _Studio {
  Future<Json> _warpSelection(Json args) async {
    final request = _beginJob(args);
    Directory? work;
    try {
      final requested = args['output'];
      final destination = requested is String && requested.isNotEmpty
          ? File(requested)
          : await _output('stretch');
      if (!destination.isAbsolute || await destination.exists()) {
        throw ArgumentError('请选择一个尚不存在的绝对输出路径。');
      }
      final directory = await destination.parent.createTemp('.warp-');
      work = directory;
      _checkJob(request);
      final cancellation = File(path.join(directory.path, '.cancel'));
      _jobCancellation[request] = cancellation;
      final audio = await _prepareLocalWave(args, request, directory);
      final plan = await _readWarpPlan(audio.file.path, args);
      _checkJob(request);
      final output = File(path.join(directory.path, 'output.wav'));
      final input = File(path.join(directory.path, 'selection.wav'));
      if (!plan.segmented) {
        await _copyWarpSelection(
          audio.file.path,
          input.path,
          plan.start,
          plan.count,
          cancellation.path,
        );
        await _transformSegment(
          input,
          output,
          request,
          plan,
          plan.speed,
          plan.outputFrames,
        );
      } else {
        final spans = <_WarpSpan>[];
        final guard = math.max(32, (plan.rate * .01).round());
        for (var i = 0; i < plan.markers.length - 1; i++) {
          _checkJob(request);
          final left = plan.markers[i], right = plan.markers[i + 1];
          final sourceCount = right.source - left.source;
          final targetCount = right.target - left.target;
          final speed = sourceCount / targetCount;
          final begin = math.max(0, left.source - guard);
          final end = math.min(plan.count, right.source + guard);
          final frames = ((end - begin) / speed).round();
          final converted = File(path.join(directory.path, 'span-$i.wav'));
          await _copyWarpSelection(
            audio.file.path,
            input.path,
            plan.start + begin,
            end - begin,
            cancellation.path,
          );
          await _transformSegment(
            input,
            converted,
            request,
            plan,
            speed,
            frames,
          );
          final finalSegment = i == plan.markers.length - 2;
          final pad = finalSegment
              ? frames - targetCount
              : ((left.source - begin) / speed).round();
          final first = left.target - pad;
          spans.add(
            _WarpSpan(
              file: converted.path,
              first: first,
              last: first + frames,
              fadeIn: i == 0 ? null : left.target,
              fadeOut: finalSegment ? null : right.target,
              ramp: math.max(1, (guard / speed).round()),
            ),
          );
        }
        await _mixWarpSelection(spans, plan, output.path, cancellation.path);
      }
      _checkJob(request);
      if (await destination.exists()) throw StateError('输出文件已存在。');
      _checkJob(request);
      final file = await output.rename(destination.path);
      final duration = (plan.outputFrames * 1000 / plan.rate).round();
      return {
        'ok': true,
        'request_id': request,
        'path': file.path,
        'track': _asTrack(file, '${audio.title} · 变速移调', duration),
        'durationMs': duration,
        'sample_rate': plan.rate,
        'channels': plan.channels,
        'frames': plan.outputFrames,
        'source_start_frame': plan.start,
        'source_frame_count': plan.count,
        'backend': 'signalsmith_stretch',
        'preserve_formants': plan.preserveFormants,
        'warp': {
          'backend': 'signalsmith',
          'speed': plan.segmented ? null : plan.speed,
          'pitch_semitones': plan.pitch,
          'preserve_formants': plan.preserveFormants,
          'boundary_blend_ms': plan.segmented ? 10 : 0,
          'mapping': [
            for (final marker in plan.markers)
              {'source_frame': marker.source, 'target_frame': marker.target},
          ],
        },
        'warnings': ['极端变速、移调和局部映射边缘需要回听。'],
      };
    } finally {
      _active.remove(request);
      _jobCancellation.remove(request);
      if (work != null && await work.exists()) {
        await work.delete(recursive: true);
      }
    }
  }

  Future<void> _transformSegment(
    File input,
    File output,
    String request,
    _WarpPlan plan,
    double speed,
    int frames,
  ) async {
    _checkJob(request);
    final result = await _nativeStep(request, 'studio_transform', {
      'input': input.path,
      'output': output.path,
      'speed': speed,
      'pitch_semitones': plan.pitch,
      'preserve_formants': plan.preserveFormants,
    });
    _checkJob(request);
    _active[request] = 'preparing-local';
    if (result is! Json ||
        result['ok'] != true ||
        result['frames'] != frames ||
        result['sample_rate'] != plan.rate ||
        result['channels'] != plan.channels ||
        !await output.exists()) {
      throw const BridgeException('studio_transform_failed');
    }
  }
}

typedef _WarpMarker = ({int source, int target});

class _WarpPlan {
  const _WarpPlan({
    required this.start,
    required this.count,
    required this.rate,
    required this.channels,
    required this.speed,
    required this.pitch,
    required this.preserveFormants,
    required this.segmented,
    required this.markers,
  });

  final int start, count, rate, channels;
  final double speed, pitch;
  final bool preserveFormants, segmented;
  final List<_WarpMarker> markers;
  int get outputFrames => markers.last.target;
}

class _WarpSpan {
  const _WarpSpan({
    required this.file,
    required this.first,
    required this.last,
    required this.fadeIn,
    required this.fadeOut,
    required this.ramp,
  });
  final String file;
  final int first, last, ramp;
  final int? fadeIn, fadeOut;

  double weight(int frame) {
    var gain = 1.0;
    if (fadeIn case final center?) {
      gain *= ((frame - center + ramp) / (2 * ramp)).clamp(0.0, 1.0);
    }
    if (fadeOut case final center?) {
      gain *= ((center + ramp - frame) / (2 * ramp)).clamp(0.0, 1.0);
    }
    return gain;
  }
}

int _maximumFloatFrames(int channels) => (0xffffffff - 36) ~/ (channels * 4);

double _spectralNumber(
  Json args,
  String key,
  double fallback,
  double min,
  double max,
) {
  final value = args[key] ?? fallback;
  if (value is! num || !value.isFinite || value < min || value > max) {
    throw ArgumentError('$key 须在 $min 到 $max 之间。');
  }
  return value.toDouble();
}

Future<_WarpPlan> _readWarpPlan(String file, Json args) =>
    Isolate.run(() => _inspectWarpPlan(file, args));

_WarpPlan _inspectWarpPlan(String file, Json args) {
  final source = _PcmWave.open(File(file));
  try {
    final rate = source.rate;
    final start =
        _optionalInt(args, 'start_frame') ??
        _optionalInt(args, 'source_start_frame') ??
        ((_optionalInt(args, 'startMs') ?? 0) * rate / 1000).round();
    final endMs = _optionalInt(args, 'endMs');
    final count =
        _optionalInt(args, 'frame_count') ??
        _optionalInt(args, 'source_frame_count') ??
        ((endMs == null ? source.frames : (endMs * rate / 1000).round()) -
            start);
    if (start < 0 ||
        count <= 0 ||
        start >= source.frames ||
        count > source.frames - start) {
      throw ArgumentError('变速范围超出源素材时长。');
    }
    final max = _maximumFloatFrames(source.channels);
    if (count > max) throw ArgumentError('变速源区间超过 RIFF/WAV 容量。');
    final speed = _spectralNumber(args, 'speed', 1, .25, 4);
    final pitch = _spectralNumber(
      {'pitch_semitones': args['pitch_semitones'] ?? args['pitchSemitones']},
      'pitch_semitones',
      0,
      -24,
      24,
    );
    final preserve =
        args['preserve_formants'] ?? args['preserveFormants'] ?? true;
    if (preserve is! bool) throw ArgumentError('preserve_formants 须为布尔值。');
    if (args['backend'] != null && args['backend'] != 'signalsmith') {
      throw ArgumentError('音频变速使用 Signalsmith Stretch。');
    }
    final raw = args['warp_markers'];
    final markers = raw == null
        ? [
            (source: 0, target: 0),
            (source: count, target: (count / speed).round()),
          ]
        : _parseWarpMarkers(raw, count, max);
    if (markers.last.target < 1 || markers.last.target > max) {
      throw ArgumentError('变速结果超出 RIFF/WAV 容量，请调整区间或速度。');
    }
    return _WarpPlan(
      start: start,
      count: count,
      rate: rate,
      channels: source.channels,
      speed: speed,
      pitch: pitch,
      preserveFormants: preserve,
      segmented: raw != null,
      markers: markers,
    );
  } finally {
    source.close();
  }
}

List<_WarpMarker> _parseWarpMarkers(Object raw, int count, int max) {
  const message = '请提供 2 到 64 个递增的局部映射点，从 (0,0) 覆盖到选区末端，各段速度在 0.25 到 4 倍之间。';
  if (raw is! List || raw.length < 2 || raw.length > 64) {
    throw ArgumentError(message);
  }
  final markers = <_WarpMarker>[];
  for (final entry in raw) {
    if (entry case {'source_frame': int source, 'target_frame': int target}) {
      if (source < 0 || source > count || target < 0 || target > max) {
        throw ArgumentError(message);
      }
      if (markers.isNotEmpty) {
        final input = source - markers.last.source;
        final output = target - markers.last.target;
        if (input <= 0 ||
            output <= 0 ||
            input * 4 < output ||
            input > output * 4) {
          throw ArgumentError(message);
        }
      }
      markers.add((source: source, target: target));
    } else {
      throw ArgumentError(message);
    }
  }
  if (markers.first != (source: 0, target: 0) || markers.last.source != count) {
    throw ArgumentError(message);
  }
  return markers;
}

const _spectralBlock = 16384;

// Same source-frame coordinates and rhythm estimator as LocalStudioAnalysis.
// Keep one 20 ms flux value per step and only the current batch of PCM.
List<int> _rhythmMarkers(
  _PcmWave source,
  int start,
  int count, {
  required bool beats,
  required File cancel,
}) {
  final rate = source.rate, channels = source.channels;
  final hop = math.max(1, (rate * .02).round());
  final width = hop * 4;
  final steps = 1 + (count - 1) ~/ hop;
  if (steps < 3 || rate > 192000) return const [];
  if (steps > 0x7fffffff ~/ 512) {
    throw ArgumentError('分析特征超出手机当前内存，请缩短选区。');
  }
  final size = 1 << (width * 2 - 1).bitLength;
  final fft = _Radix2FFT(size);
  final window = Float64List(width);
  var normalizer = 0.0;
  for (var i = 0; i < width; i++) {
    window[i] = .5 - .5 * math.cos(2 * math.pi * i / width);
    normalizer += window[i];
  }
  normalizer *= channels;
  final binHz = rate / size;
  final low = math.max(1, (35 / binHz).ceil());
  final high = math.min(size ~/ 2, (10000 / binHz).floor());
  final real = Float64List(size), imaginary = Float64List(size);
  final spectrum = Float64List(high + 1), previous = Float64List(high + 1);
  final flux = Float64List(steps);
  for (var first = 0; first < steps; first += 48) {
    _checkStudioCancellation(cancel);
    final end = math.min(steps, first + 48);
    final offset = first * hop;
    final frames = math.min(count - offset, (end - first - 1) * hop + width);
    final pcm = source.read(start + offset, frames);
    for (var step = first; step < end; step++) {
      _checkStudioCancellation(cancel);
      final local = (step - first) * hop;
      final available = math.min(width, frames - local);
      spectrum.fillRange(low, high + 1, 0);
      for (var channel = 0; channel < channels; channel++) {
        for (var i = 0; i < available; i++) {
          real[i] = pcm[(local + i) * channels + channel] * window[i];
        }
        real.fillRange(available, size, 0);
        imaginary.fillRange(0, size, 0);
        fft.run(real, imaginary, inverse: false);
        for (var bin = low; bin <= high; bin++) {
          final x = real[bin], y = imaginary[bin];
          spectrum[bin] += math.sqrt(x * x + y * y) / normalizer;
        }
      }
      for (var bin = low; bin <= high; bin++) {
        final logged = math.log(1 + 40 * spectrum[bin]);
        if (step > 0) flux[step] += math.max(0.0, logged - previous[bin]);
        previous[bin] = logged;
      }
    }
  }

  final stepRate = rate / hop;
  final radius = math.max(1, (.1 * stepRate).round());
  final prefix = Float64List(steps + 1);
  for (var i = 0; i < steps; i++) {
    prefix[i + 1] = prefix[i] + flux[i];
  }
  // Once the prefix sum is complete, reuse the flux storage for activation.
  final activation = flux;
  var strongest = 0.0, total = 0.0;
  for (var i = 0; i < steps; i++) {
    final first = math.max(0, i - radius);
    final last = math.min(steps, i + radius + 1);
    final mean = (prefix[last] - prefix[first]) / (last - first);
    activation[i] = math.max(0.0, flux[i] - mean);
    strongest = math.max(strongest, activation[i]);
    total += activation[i];
  }
  _checkStudioCancellation(cancel);
  final sorted = Float64List.sublistView(prefix, 0, steps)
    ..setAll(0, activation)
    ..sort();
  final threshold = math.max(
    1e-8,
    math.max(strongest * .075, sorted[(steps * .9).floor()] * .8),
  );
  final distance = math.max(1, (.065 * stepRate).round());
  final peaks = <int>[];
  for (var i = 1; i < steps - 1; i++) {
    if (activation[i] < threshold ||
        activation[i] <= activation[i - 1] ||
        activation[i] < activation[i + 1]) {
      continue;
    }
    if (peaks.isEmpty || i - peaks.last >= distance) {
      peaks.add(i);
    } else if (activation[i] > activation[peaks.last]) {
      peaks.last = i;
    }
  }
  int position(num step) =>
      start + math.min(count - 1, (step * hop + width / 2).round());
  List<int> sample(List<int> points, int limit) => points.length <= limit
      ? points
      : List.generate(
          limit,
          (i) => points[i * (points.length - 1) ~/ (limit - 1)],
        );
  if (!beats) return sample(peaks, 512).map(position).toList();

  final shortest = (stepRate * 60 / 200).ceil();
  final longest = (stepRate * 60 / 55).floor();
  if (peaks.length < 4 || steps <= longest * 2) return const [];
  final mean = total / steps;
  var power = 0.0;
  for (final value in activation) {
    power += (value - mean) * (value - mean);
  }
  if (power <= 1e-12) return const [];
  final correlation = Float64List(longest + 2);
  var lag = shortest;
  for (var k = shortest - 1; k <= longest + 1; k++) {
    _checkStudioCancellation(cancel);
    var sum = 0.0;
    for (var i = k; i < steps; i++) {
      sum += (activation[i] - mean) * (activation[i - k] - mean);
    }
    correlation[k] = sum / power;
    if (k > shortest && k <= longest && correlation[k] > correlation[lag]) {
      lag = k;
    }
  }
  final score = correlation[lag];
  if (score < .12) return const [];
  final left = correlation[lag - 1], right = correlation[lag + 1];
  final curvature = left - 2 * score + right;
  final adjustment = curvature < 0
      ? (.5 * (left - right) / curvature).clamp(-.5, .5)
      : 0.0;
  final period = (lag + adjustment).clamp(
    shortest.toDouble(),
    longest.toDouble(),
  );
  var phaseX = 0.0, phaseY = 0.0, weight = 0.0;
  for (final index in peaks) {
    final angle = 2 * math.pi * index / period;
    phaseX += activation[index] * math.cos(angle);
    phaseY += activation[index] * math.sin(angle);
    weight += activation[index];
  }
  if (math.sqrt(phaseX * phaseX + phaseY * phaseY) / weight < .1) {
    return const [];
  }
  var phase = math.atan2(phaseY, phaseX) * period / (2 * math.pi);
  if (phase < 0) phase += period;
  final grid = <int>[];
  while (phase * hop + width / 2 < count) {
    if (grid.length % 512 == 0) _checkStudioCancellation(cancel);
    grid.add(position(phase));
    phase += period;
  }
  return sample(grid, 2048);
}

void _streamWaveRange(
  _PcmWave input,
  int start,
  int end,
  File cancel,
  void Function(Float32List) write,
) {
  for (var first = start; first < end; first += _spectralBlock) {
    _checkStudioCancellation(cancel);
    write(input.read(first, math.min(_spectralBlock, end - first)));
  }
}

Future<void> _copyWarpSelection(
  String input,
  String output,
  int start,
  int frames,
  String cancellation,
) => Isolate.run(() {
  final source = _PcmWave.open(File(input));
  _WaveOutput? writer;
  try {
    if (frames * source.channels * 4 + 44 > 1024 * 1024 * 1024) {
      throw ArgumentError('单段变速的源区间超过 1 GiB，请增加局部映射点或缩短选区。');
    }
    writer = _WaveOutput(File(output), source.rate, source.channels, frames);
    _streamWaveRange(
      source,
      start,
      start + frames,
      File(cancellation),
      writer.write,
    );
    writer.levels();
  } finally {
    writer?.close();
    source.close();
  }
});

Future<void> _mixWarpSelection(
  List<_WarpSpan> spans,
  _WarpPlan plan,
  String output,
  String cancellation,
) => Isolate.run(() {
  final cancel = File(cancellation);
  final sources = <_PcmWave>[];
  _WaveOutput? writer;
  try {
    for (final span in spans) {
      final source = _PcmWave.open(File(span.file));
      sources.add(source);
      if (source.rate != plan.rate ||
          source.channels != plan.channels ||
          source.frames != span.last - span.first) {
        throw const BridgeException('studio_transform_failed');
      }
    }
    final channels = plan.channels;
    final length = plan.outputFrames;
    writer = _WaveOutput(File(output), plan.rate, channels, length);
    for (var first = 0; first < length; first += _spectralBlock) {
      _checkStudioCancellation(cancel);
      final last = math.min(length, first + _spectralBlock);
      final mixed = Float32List((last - first) * channels);
      final weights = Float32List(last - first);
      for (final (index, span) in spans.indexed) {
        final begin = math.max(first, span.first);
        final end = math.min(last, span.last);
        if (begin >= end) continue;
        final pcm = sources[index].read(begin - span.first, end - begin);
        for (var frame = begin; frame < end; frame++) {
          final gain = span.weight(frame);
          final destination = (frame - first) * channels;
          final source = (frame - begin) * channels;
          weights[frame - first] += gain;
          for (var channel = 0; channel < channels; channel++) {
            mixed[destination + channel] += pcm[source + channel] * gain;
          }
        }
      }
      for (var frame = 0; frame < weights.length; frame++) {
        final weight = weights[frame];
        if (weight <= 0) throw StateError('局部变速输出未覆盖完整目标时间范围。');
        for (var channel = 0; channel < channels; channel++) {
          mixed[frame * channels + channel] /= weight;
        }
      }
      writer.write(mixed);
    }
    writer.levels();
    _checkStudioCancellation(cancel);
  } finally {
    writer?.close();
    for (final source in sources) {
      source.close();
    }
  }
});

const _beforeDenoise = ['remove_dc', 'dehum', 'declick'];
const _afterDenoise = ['deess', 'silence_gate'];

Json _repairSpectralFile(
  _PcmWave source,
  int start,
  int end,
  Json args,
  File destination,
  File cancel,
) {
  final operations = args['operations'];
  const supported = {..._beforeDenoise, 'denoise', ..._afterDenoise};
  if (operations is! List ||
      operations.isEmpty ||
      operations.any((op) => op is! String || !supported.contains(op))) {
    throw ArgumentError('operations 须为非空数组，包含支持的音频修复操作。');
  }
  final count = end - start;
  if (count < 64) throw ArgumentError('频谱降噪范围至少 64 帧。');
  final strength = _spectralNumber(args, 'noise_reduction', .5, 0, 1);
  final order = operations.cast<String>().toSet();
  final preceding = _beforeDenoise.where(order.contains).toList();
  final following = _afterDenoise.where(order.contains).toList();
  final rate = source.rate;
  final channels = source.channels;
  if (source.frames > _maximumFloatFrames(channels)) {
    throw ArgumentError('修复后的音频超过 RIFF/WAV 容量。');
  }
  final pre = preceding.isEmpty
      ? null
      : _RepairState({...args, 'operations': preceding}, rate, channels);
  final post = following.isEmpty
      ? null
      : _RepairState({...args, 'operations': following}, rate, channels);
  final edge = math.min(count ~/ 2, (rate * .01).round());
  final temp = File('${destination.path}.pre-denoise');
  _PcmWave? prepared;
  _WaveOutput? writer;
  try {
    if (pre != null && strength > 0) {
      if (pre.removeDc) pre.prepare(source, start, end, cancel);
      final preOutput = _WaveOutput(temp, rate, channels, count);
      try {
        _streamWaveRange(source, start, end, cancel, (block) {
          pre.apply(block);
          preOutput.write(block);
        });
        preOutput.levels();
      } finally {
        preOutput.close();
      }
      prepared = _PcmWave.open(temp);
    } else if (pre?.removeDc == true) {
      pre!.prepare(source, start, end, cancel);
    }
    final output = writer = _WaveOutput(
      destination,
      rate,
      channels,
      source.frames,
    );
    _streamWaveRange(source, 0, start, cancel, output.write);
    var emitted = 0;
    void append(Float32List samples) {
      if (strength == 0) pre?.apply(samples);
      post?.apply(samples);
      final length = samples.length ~/ channels;
      if (edge > 1 && (emitted < edge || emitted + length > count - edge)) {
        final dry = source.read(start + emitted, length);
        for (var frame = 0; frame < length; frame++) {
          final absolute = emitted + frame;
          final distance = math.min(absolute, count - absolute - 1);
          if (distance >= edge) continue;
          final blend = distance / (edge - 1);
          for (var channel = 0; channel < channels; channel++) {
            final i = frame * channels + channel;
            samples[i] = dry[i] * (1 - blend) + samples[i] * blend;
          }
        }
      }
      output.write(samples);
      emitted += length;
    }

    if (strength == 0) {
      _streamWaveRange(source, start, end, cancel, append);
    } else {
      _SpectralDenoiser(channels, count, strength).process(
        prepared ?? source,
        prepared == null ? start : 0,
        cancel,
        append,
      );
    }
    if (emitted != count) throw StateError('降噪输出帧数与选区不一致。');
    _streamWaveRange(source, end, source.frames, cancel, output.write);
    _checkStudioCancellation(cancel);
    return {
      'sample_rate': rate,
      'channels': channels,
      'frames': source.frames,
      'source_start_frame': start,
      'source_frame_count': count,
      'durationMs': (source.frames * 1000 / rate).round(),
      'levels': output.levels(),
      'repair': {
        'operations': order.toList(),
        'start_frame': start,
        'frame_count': count,
        'noise_reduction': strength,
      },
      'warnings': ['频谱降噪可能改变音色，请回听修复前后的差异。'],
    };
  } finally {
    writer?.close();
    prepared?.close();
    if (temp.existsSync()) temp.deleteSync();
  }
}

class _SpectralDenoiser {
  _SpectralDenoiser(this.channels, this.frames, this.strength)
    : size = 1 << (math.min(frames, 2048).bitLength - 1);

  final int channels, frames, size;
  final double strength;
  int get hop => size ~/ 2;
  int get bins => hop + 1;
  late final _fft = _Radix2FFT(size);
  late final _real = Float64List(size);
  late final _imag = Float64List(size);
  late final _window = Float64List.fromList(
    List.generate(
      size,
      (i) => math.sqrt(.5 - .5 * math.cos(2 * math.pi * i / size)),
    ),
  );
  late final _noise = List.generate(channels, (_) => Float64List(bins));

  void _spectrum(Float32List window, int channel) {
    _imag.fillRange(0, size, 0);
    for (var n = 0; n < size; n++) {
      _real[n] = window[n * channels + channel] * _window[n];
    }
    _fft.run(_real, _imag, inverse: false);
  }

  void _profile(_PcmWave source, int start, File cancel) {
    final examples = math.min(64, 1 + frames ~/ hop);
    final profile = List.generate(
      channels * bins,
      (_) => Float64List(examples),
    );
    for (var sample = 0; sample < examples; sample++) {
      _checkStudioCancellation(cancel);
      final window = source.read(
        start + sample * (frames - size) ~/ (examples - 1),
        size,
      );
      for (var channel = 0; channel < channels; channel++) {
        _spectrum(window, channel);
        for (var bin = 0; bin < bins; bin++) {
          profile[channel * bins + bin][sample] = math.sqrt(
            _real[bin] * _real[bin] + _imag[bin] * _imag[bin],
          );
        }
      }
    }
    final percentile = ((examples - 1) * .15).round();
    for (var channel = 0; channel < channels; channel++) {
      for (var bin = 0; bin < bins; bin++) {
        final values = profile[channel * bins + bin]..sort();
        _noise[channel][bin] = values[percentile];
      }
    }
  }

  void _suppress(int channel) {
    final noise = _noise[channel];
    for (var bin = 0; bin < bins; bin++) {
      final r = _real[bin], i = _imag[bin];
      final magnitude = math.sqrt(r * r + i * i);
      final gain = (1 - strength * noise[bin] / math.max(magnitude, 1e-9))
          .clamp(.1, 1.0);
      _real[bin] *= gain;
      _imag[bin] *= gain;
      if (bin > 0 && bin < hop) {
        _real[size - bin] *= gain;
        _imag[size - bin] *= gain;
      }
    }
    _fft.run(_real, _imag, inverse: true);
  }

  void process(
    _PcmWave source,
    int start,
    File cancel,
    void Function(Float32List) write,
  ) {
    _profile(source, start, cancel);
    final width = hop * channels;
    final window = Float32List(size * channels);
    final overlap = Float32List(width);
    final output = Float32List(_spectralBlock * channels);
    var used = 0;
    for (var first = -hop; first < frames; first += hop) {
      _checkStudioCancellation(cancel);
      final incoming = first + hop;
      window.setRange(0, width, window, width);
      window.fillRange(width, window.length, 0);
      final fresh = math.min(hop, frames - incoming);
      if (fresh > 0) {
        final samples = source.read(start + incoming, fresh);
        window.setRange(width, width + samples.length, samples);
      }
      final emit = first < 0 ? 0 : math.min(hop, frames - first);
      for (var channel = 0; channel < channels; channel++) {
        _spectrum(window, channel);
        _suppress(channel);
        for (var n = 0; n < hop; n++) {
          final i = n * channels + channel;
          if (n < emit) output[used + i] = overlap[i] + _real[n] * _window[n];
          overlap[i] = _real[n + hop] * _window[n + hop];
        }
      }
      used += emit * channels;
      if (used == output.length) {
        write(output);
        used = 0;
      }
    }
    if (used > 0) write(Float32List.sublistView(output, 0, used));
  }
}
