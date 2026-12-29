part of '../engine.dart';

/// Only inspect the exact recording the player has already opened. In
/// particular, do not resolve a second URL or decode an incomplete .part.
class _LocalLyricRecording implements LyricRecording {
  _LocalLyricRecording(_Segment segment, this.cache, this.owner)
    : input = segment.input,
      progressStream = switch (segment.audio) {
        _PlaybackCachingSource source => source.downloadProgressStream,
        _PlaybackCacheReader reader => reader.writer.downloadProgressStream,
        _ => null,
      };

  final _MediaInput input;
  final _PlaybackCache cache;
  final String owner;
  final Stream<double>? progressStream;
  static const _onsets = MethodChannel('app.pipo.flutter/lyric-onsets');
  List<int>? _lastPrimary, _lastAlternate;
  bool _lastPreference = false;

  @override
  Stream<bool> preferAlternate(List<int> primary, List<int> alternate) {
    if (listEquals(primary, _lastPrimary) &&
        listEquals(alternate, _lastAlternate)) {
      return Stream.value(_lastPreference);
    }
    final path = input.cacheFile?.path ?? input.localPath;
    if (path == null || input.track.durationMs > 900000) {
      return const Stream.empty();
    }
    final file = File(path);
    final useMacDecoder =
        Platform.isMacOS &&
        (input.dolby || path.toLowerCase().endsWith('.mp4'));
    final request = 'lyric-align-${DateTime.now().microsecondsSinceEpoch}';
    final output = StreamController<bool>();
    StreamSubscription<double>? progress;
    var analysing = false;
    var cancelled = false;

    Future<void> measure() async {
      try {
        final stat = await file.stat();
        if (cancelled ||
            stat.type != FileSystemEntityType.file ||
            stat.size <= 0) {
          return;
        }
        // The playback cache touches mtime for eviction on every hit. For a
        // user file follow the same identity as the local Mixtape analyser.
        final variant = input.cacheFile == null
            ? stat.modified.microsecondsSinceEpoch
            : 'cache-${input.dolby}';
        // A staged handoff may already carry the variant in input.account.
        final account = '$owner|${stat.size}|$variant';
        analysing = true;
        final facts = useMacDecoder
            ? await _macOnsetEnvelope(file, request)
            : await Bridge.call('audio_get_structure', {
                'trackId': _rustTrackId(input.track, account),
                'path': file.path,
                'requestId': request,
                'maxWorkMs': 12000,
              });
        analysing = false;
        if (cancelled || facts is! Json) return;
        final prefer = await _measureLyricPreference(facts, primary, alternate);
        if (!cancelled) {
          _lastPrimary = primary;
          _lastAlternate = alternate;
          _lastPreference = prefer;
          output.add(prefer);
        }
      } on Exception {
        // Missing, unsupported or evicted audio leaves the source timing intact.
      } finally {
        analysing = false;
        unawaited(output.close());
      }
    }

    Future<void> begin() async {
      if (await cache.complete(file)) {
        if (!cancelled) await measure();
        return;
      }
      if (cancelled) return;
      final stream = progressStream;
      if (stream == null) {
        unawaited(output.close());
        return;
      }
      // just_audio announces 100% just before renaming the partial file.
      progress = stream.where((p) => p >= 1).take(1).listen((_) async {
        for (final delay in [80, 250, 750]) {
          await Future<void>.delayed(Duration(milliseconds: delay));
          if (cancelled) return;
          if (await cache.complete(file)) {
            if (!cancelled) await measure();
            return;
          }
        }
        unawaited(output.close());
      }, onError: (Object _) => output.close());
    }

    output.onListen = () => unawaited(begin());
    output.onCancel = () async {
      cancelled = true;
      await progress?.cancel();
      if (analysing) {
        try {
          if (useMacDecoder) {
            await _onsets.invokeMethod<void>('cancel', {'requestId': request});
          } else {
            await Bridge.call('audio_cancel_features', {'requestId': request});
          }
        } on Exception {
          // The native analysis may already have finished.
        }
      }
    };
    return output.stream;
  }

  static Future<Json?> _macOnsetEnvelope(File file, String request) async {
    final data = await _onsets.invokeMethod<Uint8List>('measure', {
      'path': file.path,
      'requestId': request,
    });
    if (data == null || data.isEmpty) return null;
    const fps = 22050 / 256;
    return {
      'vocalOnset': data,
      'vocalOnsetFps': fps,
      'firstSoundS': 0,
      'lastSoundS': data.length / fps,
    };
  }
}

Future<bool> _measureLyricPreference(
  Json facts,
  List<int> primary,
  List<int> alternate,
) => Isolate.run(() => _preferAlternateLyrics(facts, primary, alternate));

// Compare the published timing, as Android does when ranking documents.
bool _preferAlternateLyrics(
  Json facts,
  List<int> primary,
  List<int> alternate,
) {
  final encoded = facts['vocalOnset'];
  final fps = facts['vocalOnsetFps'];
  final first = facts['firstSoundS'], last = facts['lastSoundS'];
  final peaks = switch (encoded) {
    Uint8List bytes => bytes,
    String value => base64Decode(value),
    _ => null,
  };
  if (peaks == null ||
      peaks.isEmpty ||
      fps is! num ||
      !fps.isFinite ||
      fps <= 0 ||
      first is! num ||
      last is! num ||
      last <= first) {
    return false;
  }

  final frames = [
    for (final starts in [primary, alternate])
      [
        for (final time in starts)
          if (time >= first * 1000 - 200 && time <= last * 1000)
            (time * fps / 1000).round(),
      ].where((frame) => frame >= 0 && frame < peaks.length).toList(),
  ];
  if (frames.any(
    (timing) => timing.length < 24 || timing.last - timing.first < fps * 10,
  )) {
    return false;
  }

  // Reject a candidate if its coverage or timing granularity fell away.
  if (frames[1].length < frames[0].length * .9) return false;
  final split =
      (math.min(frames[0].first, frames[1].first) +
          math.max(frames[0].last, frames[1].last)) ~/
      2;

  double score(List<int> timing, {required bool early}) {
    var sum = 0, count = 0;
    for (final frame in timing) {
      if ((frame < split) != early) continue;
      var local = 0;
      for (
        var j = math.max(0, frame - 2);
        j <= math.min(peaks.length - 1, frame + 2);
        j++
      ) {
        local = math.max(local, peaks[j]);
      }
      sum += local;
      count++;
    }
    return count < 6 ? double.nan : sum / (32 * count);
  }

  return score(frames[1], early: true) - score(frames[0], early: true) >= .15 &&
      score(frames[1], early: false) - score(frames[0], early: false) >= .15;
}
