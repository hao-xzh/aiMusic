part of '../engine.dart';

const _stemNames = ['vocals', 'drums', 'bass', 'other'];
const _stemModelId = 'apple-umxhq-int8';
const _modelRate = 44100;

extension _StudioSeparation on _Studio {
  Future<Json> _listModels() async {
    final manifest = await AssetManifest.loadFromAssetBundle(rootBundle);
    final assets = manifest.listAssets().toSet();
    final installed = _stemNames.every(
      (stem) => assets.contains(_stemAsset(stem)),
    );
    return {
      'ok': true,
      'models': [
        {
          'id': _stemModelId,
          'backend': 'open_unmix_onnx',
          'version': 'umxhq-int8',
          'source': 'Open-Unmix UMX-HQ',
          'license': 'MIT',
          'installed': installed,
          'load_verified': _stemsVerified,
          'stems': _stemNames,
        },
      ],
    };
  }

  Future<Json> _separate(Json args) async {
    final request = _beginJob(args);
    Directory? work;
    try {
      if (args['model_id'] case final String id
          when id != _stemModelId && id != 'android-umxhq-int8') {
        throw ArgumentError('请选择 Open-Unmix 四声部分轨。');
      }
      final outputRoot = await _studioDirectory();
      final directory = await outputRoot.createTemp('.stems-');
      work = directory;
      _checkJob(request);
      final cancel = File(path.join(directory.path, '.cancel'));
      _jobCancellation[request] = cancel;
      final prepared = await _prepareLocalWave(args, request, directory);
      final models = await _modelFiles();
      _checkJob(request);
      final stemDir = Directory(path.join(directory.path, 'output'));
      await stemDir.create();
      final params = _StemJob(
        input: prepared.file.path,
        modelPaths: models,
        destination: stemDir.path,
        cancelPath: cancel.path,
        startMs: _optionalInt(args, 'startMs'),
        endMs: _optionalInt(args, 'endMs'),
        sourceStartFrame: _optionalInt(args, 'source_start_frame'),
        sourceFrameCount: _optionalInt(args, 'source_frame_count'),
      );
      final result = await _separateInWorker(params);
      _checkJob(request);
      _stemsVerified = true;
      final group =
          'stems-${path.basename(directory.path).substring('.stems-'.length)}';
      final published = await stemDir.rename(path.join(outputRoot.path, group));
      final rate = _integer(result['sample_rate']);
      final frames = _integer(result['frames']);
      final duration = (frames * 1000 / rate).round();
      final stems = [
        for (final name in _stemNames)
          {
            'stem': name,
            'asset_id': '$group:$name',
            'path': path.join(published.path, '$name.wav'),
            'track': _asTrack(
              File(path.join(published.path, '$name.wav')),
              '${prepared.title} · ${_stemLabel(name)}',
              duration,
            ),
            'levels': (result['levels'] as Json)[name],
          },
      ];
      return {
        ...result,
        'ok': true,
        'backend': 'open_unmix_onnx',
        'model_id': _stemModelId,
        'stem_group': group,
        'request_id': request,
        'stems': stems,
      };
    } finally {
      _jobCancellation.remove(request);
      _active.remove(request);
      if (work != null && await work.exists()) {
        await work.delete(recursive: true);
      }
    }
  }

  String _stemLabel(String stem) => switch (stem) {
    'vocals' => '人声',
    'drums' => '鼓组',
    'bass' => '贝斯',
    _ => '其他乐器',
  };

  Future<List<String>> _modelFiles() => _stemModels ??= _extractModels()
      .onError((Object error, StackTrace trace) {
        _stemModels = null;
        Error.throwWithStackTrace(error, trace);
      });

  Future<List<String>> _extractModels() async {
    final root = await getApplicationSupportDirectory();
    final directory = Directory(
      path.join(root.path, 'Pipo Studio', 'umxhq-int8'),
    );
    await directory.create(recursive: true);
    final paths = <String>[];
    for (final stem in _stemNames) {
      final asset = await rootBundle.load(_stemAsset(stem));
      final model = File(path.join(directory.path, '$stem.onnx'));
      if (!await model.exists() ||
          await model.length() != asset.lengthInBytes) {
        final draft = File('${model.path}.part');
        await draft.writeAsBytes(
          asset.buffer.asUint8List(asset.offsetInBytes, asset.lengthInBytes),
          flush: true,
        );
        await draft.rename(model.path);
      }
      paths.add(model.path);
    }
    return paths;
  }
}

String _stemAsset(String stem) => 'assets/models/umx_${stem}_int8.onnx';

Future<Json> _separateInWorker(_StemJob job) =>
    Isolate.run(() => _runStemJob(job));

class _StemJob {
  const _StemJob({
    required this.input,
    required this.modelPaths,
    required this.destination,
    required this.cancelPath,
    this.startMs,
    this.endMs,
    this.sourceStartFrame,
    this.sourceFrameCount,
    this.stems = _stemNames,
  });
  final String input, destination, cancelPath;
  final List<String> modelPaths, stems;
  final int? startMs, endMs, sourceStartFrame, sourceFrameCount;
}

Json _runStemJob(_StemJob job) {
  final input = _PcmWave.open(File(job.input));
  final models = <OrtSession>[];
  final output = <String, _WaveOutput>{};
  OrtSessionOptions? options;
  OrtRunOptions? runOptions;
  final cancel = File(job.cancelPath);
  try {
    final start =
        job.sourceStartFrame ??
        ((job.startMs ?? 0) * input.rate / 1000).round();
    final end = job.sourceFrameCount != null
        ? start + job.sourceFrameCount!
        : job.endMs == null
        ? input.frames
        : (job.endMs! * input.rate / 1000).round();
    if (start < 0 || end > input.frames || end <= start) {
      throw ArgumentError('分轨范围超出源素材时长。');
    }
    final total = end - start;
    if ((total * _modelRate / input.rate).round() < _UmxSpectrum.fftSize * 2) {
      throw ArgumentError('分轨至少需要约 0.19 秒音频。');
    }
    if (total * input.channels * 4 > 0xffffffff - 36) {
      throw StateError('分轨结果超过 WAV 容量。');
    }
    OrtEnv.instance.init();
    options = OrtSessionOptions()
      ..setIntraOpNumThreads(2)
      ..setInterOpNumThreads(1);
    runOptions = OrtRunOptions();
    for (final model in job.modelPaths) {
      _checkStudioCancellation(cancel);
      models.add(OrtSession.fromFile(File(model), options));
    }
    for (final stem in job.stems) {
      output[stem] = _WaveOutput(
        File(path.join(job.destination, '$stem.wav')),
        input.rate,
        input.channels,
        total,
      );
    }
    final chunks = (total / (input.rate * 8)).ceil();
    final overlap = math.min((input.rate * .25).round(), total ~/ chunks ~/ 4);
    final tails = List<Float32List?>.filled(models.length, null);
    final fft = _UmxSpectrum();
    for (var index = 0; index < chunks; index++) {
      _checkStudioCancellation(cancel);
      final coreStart = total * index ~/ chunks;
      final coreEnd = total * (index + 1) ~/ chunks;
      final begin = index == 0 ? coreStart : coreStart - overlap;
      final limit = index == chunks - 1 ? coreEnd : coreEnd + overlap;
      final frames = limit - begin;
      final read = input.read(start + begin, frames);
      final modelFrames = (frames * _modelRate / input.rate).round();
      final modelInput = _resample(
        read,
        frames,
        input.channels,
        modelFrames,
        2,
      );
      final spectrum = fft.analyze(modelInput, modelFrames);
      final magnitude = spectrum.magnitudes;
      final packed = OrtValueTensor.createTensorWithDataList(magnitude, [
        spectrum.frames,
        1,
        2,
        _UmxSpectrum.bins,
      ]);
      final power = <Float32List>[];
      final totalPower = Float32List(magnitude.length);
      try {
        for (final model in models) {
          _checkStudioCancellation(cancel);
          final prediction = model.run(runOptions, {
            model.inputNames.single: packed,
          });
          try {
            final tensor = prediction.singleOrNull;
            if (tensor is! OrtValueTensor) throw StateError('分轨模型没有返回音频掩码。');
            final values = _predictionPower(
              tensor.value,
              spectrum.frames,
              magnitude,
            );
            for (var item = 0; item < values.length; item++) {
              totalPower[item] += values[item];
            }
            power.add(values);
          } finally {
            for (final tensor in prediction) {
              tensor?.release();
            }
          }
        }
      } finally {
        packed.release();
      }
      for (final (stem, name) in _stemNames.indexed) {
        final writer = output[name];
        if (writer == null) continue;
        _checkStudioCancellation(cancel);
        final mask = power[stem];
        for (var bin = 0; bin < mask.length; bin++) {
          final sum = totalPower[bin];
          mask[bin] = sum > 1e-12
              ? (mask[bin] / sum).clamp(0, 1)
              : stem == 3
              ? 1
              : 0;
        }
        final separated = fft.synthesize(spectrum, mask, modelFrames);
        final restored = _resample(
          separated,
          modelFrames,
          2,
          frames,
          input.channels,
        );
        final flushFrames = index == chunks - 1
            ? frames
            : coreEnd - overlap - begin;
        final prior = tails[stem];
        if (prior != null) {
          final length = prior.length ~/ input.channels;
          for (var frame = 0; frame < math.min(length, flushFrames); frame++) {
            final ratio =
                .5 - .5 * math.cos(math.pi * frame / math.max(1, length - 1));
            final at = frame * input.channels;
            for (var channel = 0; channel < input.channels; channel++) {
              restored[at + channel] =
                  prior[at + channel] * (1 - ratio) +
                  restored[at + channel] * ratio;
            }
          }
        }
        final flushed = flushFrames * input.channels;
        writer.write(Float32List.sublistView(restored, 0, flushed));
        tails[stem] = flushFrames < frames ? restored.sublist(flushed) : null;
      }
    }
    _checkStudioCancellation(cancel);
    return {
      'sample_rate': input.rate,
      'channels': input.channels,
      'frames': total,
      'source_start_frame': start,
      'source_frame_count': total,
      'levels': {
        for (final entry in output.entries) entry.key: entry.value.levels(),
      },
    };
  } finally {
    for (final wave in output.values) {
      wave.close();
    }
    for (final model in models) {
      model.release();
    }
    runOptions?.release();
    options?.release();
    if (options != null) OrtEnv.instance.release();
    input.close();
  }
}

Float32List _predictionPower(dynamic raw, int frames, Float32List magnitude) {
  if (raw is! List || raw.length != frames) throw StateError('分轨模型张量长度不一致。');
  final result = Float32List(magnitude.length);
  var offset = 0;
  for (final frame in raw) {
    if (frame is! List ||
        frame.length != 1 ||
        frame.single is! List ||
        frame.single.length != 2) {
      throw StateError('分轨模型张量声道不一致。');
    }
    for (final channel in frame.single as List) {
      if (channel is! List || channel.length != _UmxSpectrum.bins) {
        throw StateError('分轨模型频谱不一致。');
      }
      for (final bin in channel) {
        if (bin is! num || !bin.isFinite) throw StateError('分轨模型输出含无效值。');
        final amplitude = bin.clamp(0.0, magnitude[offset]).toDouble();
        result[offset++] = amplitude * amplitude;
      }
    }
  }
  return result;
}

class _SpectrumFrame {
  const _SpectrumFrame(this.frames, this.real, this.imaginary, this.magnitudes);
  final int frames;
  final Float32List real, imaginary, magnitudes;
}

class _UmxSpectrum {
  static const fftSize = 4096, hop = 1024, bins = fftSize ~/ 2 + 1;
  final _fft = _Radix2FFT(fftSize);
  final _window = Float64List.fromList(
    List.generate(
      fftSize,
      (i) => .5 - .5 * math.cos(2 * math.pi * i / fftSize),
    ),
  );

  _SpectrumFrame analyze(Float32List signal, int length) {
    final frames = 1 + length ~/ hop;
    final size = frames * 2 * bins;
    final outReal = Float32List(size),
        outImag = Float32List(size),
        magnitude = Float32List(size);
    final real = Float64List(fftSize), imag = Float64List(fftSize);
    var offset = 0;
    for (var frame = 0; frame < frames; frame++) {
      for (var channel = 0; channel < 2; channel++) {
        for (var i = 0; i < fftSize; i++) {
          var sample = frame * hop + i - fftSize ~/ 2;
          if (sample < 0) sample = -sample;
          if (sample >= length) sample = 2 * length - 2 - sample;
          sample = sample.clamp(0, length - 1);
          real[i] = signal[sample * 2 + channel] * _window[i];
          imag[i] = 0;
        }
        _fft.run(real, imag, inverse: false);
        for (var bin = 0; bin < bins; bin++) {
          final a = real[bin], b = imag[bin];
          outReal[offset] = a;
          outImag[offset] = b;
          magnitude[offset++] = math.sqrt(a * a + b * b);
        }
      }
    }
    return _SpectrumFrame(frames, outReal, outImag, magnitude);
  }

  Float32List synthesize(_SpectrumFrame spec, Float32List mask, int length) {
    final count = (spec.frames - 1) * hop + fftSize;
    final accumulated = Float64List(count * 2), normalizer = Float64List(count);
    final real = Float64List(fftSize), imag = Float64List(fftSize);
    var index = 0;
    for (var frame = 0; frame < spec.frames; frame++) {
      final start = frame * hop;
      for (var channel = 0; channel < 2; channel++) {
        for (var bin = 0; bin < bins; bin++) {
          final weight = mask[index];
          real[bin] = spec.real[index] * weight;
          imag[bin] = spec.imaginary[index++] * weight;
        }
        for (var bin = 1; bin < fftSize ~/ 2; bin++) {
          real[fftSize - bin] = real[bin];
          imag[fftSize - bin] = -imag[bin];
        }
        _fft.run(real, imag, inverse: true);
        for (var n = 0; n < fftSize; n++) {
          accumulated[(start + n) * 2 + channel] += _window[n] * real[n];
          if (channel == 0) normalizer[start + n] += _window[n] * _window[n];
        }
      }
    }
    final output = Float32List(length * 2);
    for (var frame = 0; frame < length; frame++) {
      final source = frame + fftSize ~/ 2;
      final norm = normalizer[source];
      if (norm > 1e-8) {
        output[frame * 2] = accumulated[source * 2] / norm;
        output[frame * 2 + 1] = accumulated[source * 2 + 1] / norm;
      }
    }
    return output;
  }
}

class _Radix2FFT {
  _Radix2FFT(this.size)
    : _br = Int32List(size),
      _cos = Float64List(size ~/ 2),
      _sin = Float64List(size ~/ 2) {
    for (var index = 1; index < size; index++) {
      _br[index] = (_br[index >> 1] >> 1) | ((index & 1) * (size >> 1));
    }
    for (var index = 0; index < size ~/ 2; index++) {
      final angle = -2 * math.pi * index / size;
      _cos[index] = math.cos(angle);
      _sin[index] = math.sin(angle);
    }
  }

  final int size;
  final Int32List _br;
  final Float64List _cos, _sin;

  void run(Float64List real, Float64List imaginary, {required bool inverse}) {
    for (var i = 0; i < size; i++) {
      final j = _br[i];
      if (j <= i) continue;
      final a = real[i], b = imaginary[i];
      real[i] = real[j];
      imaginary[i] = imaginary[j];
      real[j] = a;
      imaginary[j] = b;
    }
    for (var step = 2; step <= size; step <<= 1) {
      final half = step >> 1;
      final stride = size ~/ step;
      for (var group = 0; group < size; group += step) {
        for (var i = 0; i < half; i++) {
          final left = group + i;
          final right = left + half;
          final phase = i * stride;
          final a = _cos[phase];
          final b = inverse ? -_sin[phase] : _sin[phase];
          final realProduct = real[right] * a - imaginary[right] * b;
          final imagProduct = real[right] * b + imaginary[right] * a;
          real[right] = real[left] - realProduct;
          imaginary[right] = imaginary[left] - imagProduct;
          real[left] += realProduct;
          imaginary[left] += imagProduct;
        }
      }
    }
    if (inverse) {
      for (var i = 0; i < size; i++) {
        real[i] /= size;
        imaginary[i] /= size;
      }
    }
  }
}
