part of '../engine.dart';

class _BiquadMeter {
  _BiquadMeter(this.b0, this.b1, this.b2, this.a1, this.a2);
  final double b0, b1, b2, a1, a2;
  double _left = 0, _right = 0;

  double apply(double sample) {
    final output = b0 * sample + _left;
    _left = b1 * sample - a1 * output + _right;
    _right = b2 * sample - a2 * output;
    return output;
  }

  factory _BiquadMeter.shelf(int rate) {
    final k = math.tan(math.pi * 1681.974450955533 / rate);
    const q = 0.7071752369554196;
    final high = _fromDb(3.999843853973347);
    final mid = math.pow(high, .4996667741545416).toDouble();
    final a0 = 1 + k / q + k * k;
    return _BiquadMeter(
      (high + mid * k / q + k * k) / a0,
      2 * (k * k - high) / a0,
      (high - mid * k / q + k * k) / a0,
      2 * (k * k - 1) / a0,
      (1 - k / q + k * k) / a0,
    );
  }

  factory _BiquadMeter.rlb(int rate) {
    final k = math.tan(math.pi * 38.13547087602444 / rate);
    const q = .5003270373238773;
    final a0 = 1 + k / q + k * k;
    return _BiquadMeter(
      1,
      -2,
      1,
      2 * (k * k - 1) / a0,
      (1 - k / q + k * k) / a0,
    );
  }
}

class _StudioMeter {
  _StudioMeter(int rate, this.channels)
    : _hop = (rate / 10).round(),
      _ring = Float32List(32 * channels),
      _shelf = List.generate(channels, (_) => _BiquadMeter.shelf(rate)),
      _rlb = List.generate(channels, (_) => _BiquadMeter.rlb(rate));

  static const _radius = 12;
  static final _absoluteEnergy = math.pow(10, (-70 + .691) / 10).toDouble();
  static final _kernels = List.generate(3, (phase) {
    final kernel = List.generate(_radius * 2, (tap) {
      final x = tap - (_radius - 1) - (phase + 1) / 4;
      return math.sin(math.pi * x) /
          (math.pi * x) *
          (.42 +
              .5 * math.cos(math.pi * x / _radius) +
              .08 * math.cos(2 * math.pi * x / _radius));
    });
    final sum = kernel.reduce((a, b) => a + b);
    return kernel.map((tap) => tap / sum).toList(growable: false);
  });

  final int channels, _hop;
  final Float32List _ring;
  final List<_BiquadMeter> _shelf, _rlb;
  final _blocks = <double>[];
  final _segments = Float64List(30);
  final shorts = <double>[];
  int frames = 0, _segment = 0;
  double _weighted = 0, _peak = 0, _truePeak = 0, _energy = 0;
  double? integrated, lra;

  void add(Float32List samples) {
    for (var i = 0; i < samples.length; i += channels) {
      for (var ch = 0; ch < channels; ch++) {
        final x = samples[i + ch];
        _ring[(frames & 31) * channels + ch] = x;
        _peak = math.max(_peak, x.abs());
        _energy += x * x;
        final weighted = _rlb[ch].apply(_shelf[ch].apply(x));
        _weighted += weighted * weighted;
      }
      _truePeak = math.max(_truePeak, _peak);
      if (frames >= _radius) _fractionalPeak(frames - _radius, frames + 1);
      frames++;
      if (frames % _hop == 0) {
        _segments[_segment++ % _segments.length] = _weighted;
        _weighted = 0;
        if (_segment >= 4) {
          var power = 0.0;
          for (var back = 1; back <= 4; back++) {
            power += _segments[(_segment - back) % _segments.length];
          }
          power /= 4 * _hop;
          if (power >= _absoluteEnergy) _blocks.add(power);
        }
        if (_segment >= 30 && _segment % 10 == 0) {
          shorts.add(_segments.reduce((a, b) => a + b) / (30 * _hop));
        }
      }
    }
  }

  Json result() {
    for (var frame = math.max(0, frames - _radius); frame < frames; frame++) {
      _fractionalPeak(frame, frames);
    }
    if (_blocks.isNotEmpty) {
      final gate = math.max(_absoluteEnergy, _average(_blocks) / 10);
      final above = _blocks.where((e) => e >= gate).toList();
      if (above.isNotEmpty) integrated = _lufs(_average(above));
    }
    final absolute = shorts.where((e) => e >= _absoluteEnergy).toList();
    if (absolute.isNotEmpty) {
      final gate = math.max(_absoluteEnergy, _average(absolute) / 100);
      final above = absolute.where((e) => e >= gate).map(_lufs).toList()
        ..sort();
      if (above.isNotEmpty) {
        lra = _percentile(above, .95) - _percentile(above, .10);
      }
    }
    return {
      'integrated_lufs': integrated,
      'true_peak_dbtp': _toDb(_truePeak),
      'loudness_range_lu': lra,
      'peak_dbfs': _toDb(_peak),
      'rms_dbfs': _toDb(math.sqrt(_energy / (frames * channels))),
      'frames': frames,
      'channels': channels,
    };
  }

  void _fractionalPeak(int frame, int total) {
    final first = frame - (_radius - 1);
    final begin = math.max(0, -first);
    final end = math.min(_radius * 2, total - first);
    for (var ch = 0; ch < channels; ch++) {
      for (final phase in _kernels) {
        var sample = 0.0;
        for (var tap = begin; tap < end; tap++) {
          sample += phase[tap] * _ring[((first + tap) & 31) * channels + ch];
        }
        _truePeak = math.max(_truePeak, sample.abs());
      }
    }
  }

  static double _lufs(double energy) =>
      -.691 + 10 * math.log(energy) / math.ln10;
  static double _average(List<double> values) =>
      values.reduce((a, b) => a + b) / values.length;
  static double _percentile(List<double> sorted, double part) {
    final point = part * (sorted.length - 1);
    final left = point.floor();
    return sorted[left] +
        (point - left) * (sorted[point.ceil()] - sorted[left]);
  }
}

_StudioMeter _meterAudio(_PcmWave source, int start, int end, File cancel) {
  final meter = _StudioMeter(source.rate, source.channels);
  for (var offset = start; offset < end; offset += 8192) {
    _checkStudioCancellation(cancel);
    meter.add(source.read(offset, math.min(8192, end - offset)));
  }
  return meter;
}

double _masterParameter(Json args, String key, double low, double high) {
  final value = args[key];
  if (value is! num || !value.isFinite || value < low || value > high) {
    throw ArgumentError('参数 $key 须在 $low 至 $high 之间。');
  }
  return value.toDouble();
}

Json _normalizeMaster(
  _PcmWave source,
  int start,
  int end,
  Json args,
  File file,
  File cancel,
) {
  final target = _masterParameter(args, 'target_lufs', -70, -5);
  final targetPeak = _masterParameter(args, 'target_true_peak_dbtp', -9, 0);
  final targetRange = _masterParameter(args, 'target_lra_lu', 1, 50);
  final depth = _optionalInt(args, 'bit_depth') ?? 24;
  final rate =
      _optionalInt(args, 'sample_rate') ?? math.min(192000, source.rate);
  final dither = args['dither'] ?? 'triangular';
  final preferLinear = args['prefer_linear'] ?? true;
  if (!const {16, 24}.contains(depth) ||
      rate < 8000 ||
      rate > 192000 ||
      !const {
        'none',
        'rectangular',
        'triangular',
        'triangular_hp',
      }.contains(dither) ||
      preferLinear is! bool) {
    throw ArgumentError('母带参数中的位深、采样率或抖动方式无效。');
  }
  final meter = _meterAudio(source, start, end, cancel);
  final before = meter.result();
  final loudness = meter.integrated;
  final peak = before['true_peak_dbtp'];
  final range = meter.lra;
  if (loudness == null || peak is! double || range == null) {
    throw StateError('所选音频无法测量完整响度和动态范围，请增大可听选区。');
  }
  final count = math.max(1, ((end - start) * rate / source.rate).round());
  final channels = source.channels;
  final wide = depth ~/ 8;
  final bytes = count * channels * wide;
  var ceiling = targetPeak - .3;
  var compression = range > targetRange + .5
      ? (1 - targetRange / range).clamp(0.0, .95)
      : 0.0;
  var gain = target - loudness + 12 * compression;
  var dynamic = !preferLinear || peak + gain > ceiling || compression > 0;
  for (var attempt = 1; attempt <= 4; attempt++) {
    _checkStudioCancellation(cancel);
    final writer = file.openSync(mode: FileMode.writeOnly);
    try {
      writer.writeFromSync(
        _Studio._waveHeader(rate, channels, bytes, bits: depth, format: 1),
      );
      final amplitude = _fromDb(gain);
      final limit = _fromDb(ceiling);
      final release = math.exp(-1 / (rate * .08));
      var envelope = 1.0;
      final rng = math.Random(0);
      final lastNoise = Float64List(channels);
      final knee = loudness - 12;
      final scale = (1 << (depth - 1)).toDouble();
      final shortGain = meter.shorts
          .map(
            (power) => power <= 0
                ? 1.0
                : _fromDb(
                    -(_StudioMeter._lufs(power) - knee).clamp(0, 36) *
                        compression,
                  ),
          )
          .toList();
      for (var offset = 0; offset < count; offset += 8192) {
        _checkStudioCancellation(cancel);
        final frames = math.min(8192, count - offset);
        final samples = rate == source.rate
            ? source.read(start + offset, frames)
            : _masterResample(source, start, end, offset, frames, rate);
        final pcm = ByteData(samples.length * wide);
        for (var frame = 0; frame < frames; frame++) {
          final position = ((offset + frame) / rate - 1.5).clamp(
            0,
            shortGain.length - 1,
          );
          final from = position.floor();
          final comp =
              shortGain[from] +
              (shortGain[position.ceil()] - shortGain[from]) *
                  (position - from);
          final multiplier = amplitude * comp;
          final base = frame * channels;
          if (dynamic) {
            var peak = 0.0;
            for (var channel = 0; channel < channels; channel++) {
              peak = math.max(peak, samples[base + channel].abs() * multiplier);
            }
            final desired = peak > limit ? limit / peak : 1.0;
            envelope = math.min(desired, 1 - (1 - envelope) * release);
          }
          for (var channel = 0; channel < channels; channel++) {
            final nextNoise = dither == 'none' ? 0.0 : rng.nextDouble() - .5;
            final noise = switch (dither) {
              'triangular' => nextNoise - (rng.nextDouble() - .5),
              'triangular_hp' => nextNoise - lastNoise[channel],
              _ => nextNoise,
            };
            lastNoise[channel] = nextNoise;
            final value =
                (samples[base + channel] * multiplier * envelope * scale +
                        noise)
                    .round()
                    .clamp(-scale.toInt(), scale.toInt() - 1);
            final at = (base + channel) * wide;
            if (depth == 16) {
              pcm.setInt16(at, value, Endian.little);
            } else {
              pcm.setUint8(at, value & 255);
              pcm.setUint8(at + 1, (value >> 8) & 255);
              pcm.setUint8(at + 2, (value >> 16) & 255);
            }
          }
        }
        writer.writeFromSync(pcm.buffer.asUint8List());
      }
      if (bytes.isOdd) writer.writeByteSync(0);
    } finally {
      writer.closeSync();
    }
    final candidate = _PcmWave.open(file);
    Json after;
    try {
      after = _meterAudio(candidate, 0, candidate.frames, cancel).result();
    } finally {
      candidate.close();
    }
    final measuredLoudness = after['integrated_lufs'];
    final measuredPeak = after['true_peak_dbtp'];
    final measuredRange = after['loudness_range_lu'];
    if (measuredLoudness is! double ||
        measuredPeak is! double ||
        measuredRange is! double) {
      throw StateError('母带编码后无法复测响度、真峰值或响度范围。');
    }
    final difference = measuredLoudness - target;
    final peakOver = measuredPeak - targetPeak;
    final rangeOver = measuredRange - targetRange;
    if (difference.abs() <= .5 && peakOver <= 0 && rangeOver <= .5) {
      return {
        'sample_rate': rate,
        'channels': channels,
        'frames': count,
        'durationMs': (1000 * count / rate).round(),
        'bit_depth': depth,
        'normalization_mode': dynamic ? 'dynamic' : 'linear',
        'before': before,
        'after': after,
        'verification': {
          'loudness_delta_lu': difference,
          'true_peak_over_ceiling_db': peakOver,
          'lra_over_ceiling_lu': rangeOver,
          'remeasured_quantized_wav': true,
          'encoding_attempts': attempt,
        },
      };
    }
    if (peakOver > 0) {
      dynamic = true;
      ceiling -= peakOver + .15;
    }
    final extra = rangeOver > .5
        ? math.min(
            .95 - compression,
            (rangeOver / math.max(1, range)).clamp(.10, .35),
          )
        : 0.0;
    compression += extra;
    if (extra > 0) dynamic = true;
    gain = (gain - difference.clamp(-6, 6) + 12 * extra).clamp(-80, 48);
  }
  throw StateError('量化后的母带未达到指定响度、真峰值或动态范围。');
}

Float32List _masterResample(
  _PcmWave source,
  int start,
  int end,
  int offset,
  int frames,
  int rate,
) {
  final scale = source.rate / rate;
  final channels = source.channels;
  final bandwidth = math.min(1.0, 1 / scale);
  final first = math.max(start, start + (offset * scale).floor() - 11);
  final last = math.min(end, start + ((offset + frames) * scale).ceil() + 13);
  final samples = source.read(first, last - first);
  final result = Float32List(frames * channels);
  for (var i = 0; i < frames; i++) {
    final position = start + (offset + i) * scale;
    final at = position.floor();
    var norm = 0.0;
    final out = i * channels;
    for (var tap = -11; tap <= 12; tap++) {
      final delta = at + tap - position;
      final angle = math.pi * delta * bandwidth;
      final sinc = angle.abs() < 1e-7 ? 1.0 : math.sin(angle) / angle;
      final weight = sinc * (.5 + .5 * math.cos(math.pi * delta / 12));
      final base = ((at + tap).clamp(first, last - 1) - first) * channels;
      for (var channel = 0; channel < channels; channel++) {
        result[out + channel] += samples[base + channel] * weight;
      }
      norm += weight;
    }
    for (var channel = 0; channel < channels; channel++) {
      result[out + channel] /= norm;
    }
  }
  return result;
}
