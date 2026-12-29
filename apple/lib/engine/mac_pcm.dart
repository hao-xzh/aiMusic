part of '../engine.dart';

// Streaming items keep AVFoundation's timebase. A just_audio ready event may
// precede actual output by the route's full preroll, especially over Bluetooth.
class _DarwinStreamClock {
  _DarwinStreamClock(this.segment, this.initial);
  final _Segment segment;
  final Duration initial;
  final _watch = Stopwatch()..start();
  int _due = 0, _at = -1;
  double _position = 0, _rate = 0;
  bool _pending = false;

  Duration? get position {
    // just_audio announces playing before the device leaves preroll. Keep
    // the last confirmed item position until AVFoundation answers.
    if (_at < 0) return _watch.elapsedMilliseconds < 1500 ? initial : null;
    final elapsed = _watch.elapsedMilliseconds - _at;
    if (elapsed > 1500) return null;
    return Duration(
      milliseconds: math.max(0, (_position + elapsed * _rate).round()),
    );
  }

  Future<void> refresh(VoidCallback reanchor) async {
    final id = segment.nativeSource;
    final start = _watch.elapsedMilliseconds;
    if (id == null || _pending || start < _due) return;
    _pending = true;
    _due =
        start +
        (_rate == 0
            ? 45
            : start < 1500
            ? 120
            : 750);
    try {
      final result = await _DarwinAudioPlatform.channel
          .invokeListMethod<double>('mediaClock', {
            'id': id.player,
            'source': id.source,
          });
      final end = _watch.elapsedMilliseconds;
      if (result == null || result.length != 2 || end - start > 100) return;
      final first = _at < 0;
      final moving = result.last > 0 && !first && result.first > _position;
      final changed = first || moving != (_rate > 0);
      _position = result.first;
      _rate = moving ? result.last : 0;
      _at = (start + end) ~/ 2;
      if (changed) reanchor();
    } on Exception {
      // A disappearing streaming player falls back to its last valid event.
    } finally {
      _pending = false;
    }
  }
}

// One native output timeline. The overlap belongs to B and its source-time
// map remains in force until the first unmodified B sample is audible.
class _PcmSession {
  _PcmSession(this.id, this.owner, this.anchor);
  final String id;
  final int owner;
  int anchor;
  final elapsed = Stopwatch();
  bool playing = false, reading = false, staging = false, closed = false;
  int epoch = 0, retryAfter = 0;
  Timer? timer;
  _Segment? next;
  _Segment? staged;
  _RenderedBridge? activeBridge, stagedBridge;
  int get position {
    final t = anchor + math.min<int>(180, elapsed.elapsedMilliseconds);
    return activeBridge?.sourcePosition(t) ?? t;
  }

  Future<bool> send(String method, [Json args = const {}]) async {
    try {
      return await _DarwinAudioPlatform.channel.invokeMethod<bool>(method, {
            'id': id,
            ...args,
          }) ==
          true;
    } on Exception {
      return false;
    }
  }

  void clearUpcoming() {
    next = staged = null;
    retryAfter = 0;
    final bridge = stagedBridge;
    stagedBridge = null;
    if (bridge != null) unawaited(bridge.discard());
  }

  Future<void> close() async {
    if (closed) return;
    closed = true;
    timer?.cancel();
    await send('pcmClose');
    clearUpcoming();
    await activeBridge?.discard();
    activeBridge = null;
  }
}

extension _MacPcmPlayback on PlaybackEngine {
  bool _livePcm(_PcmSession pcm) =>
      _pcm == pcm && !pcm.closed && _valid(pcm.owner) && !externalPlayback;

  Future<bool> _openPcm(_Segment segment, int owner, int position) async {
    final session = _PcmSession('local-$owner', owner, position);
    final start = _intentToPlay;
    final ok = await session.send('pcmOpen', {
      'token': segment.entry.token,
      'path': segment.input.localPath,
      'positionMs': position,
      'play': start,
    });
    if (!ok || !_valid(owner) || externalPlayback) {
      await session.close();
      return false;
    }
    _activeSegment = segment;
    _pcm = session;
    session.playing = start;
    if (start != _intentToPlay) await _setPcmPlaying(session, _intentToPlay);
    _pollPcm(session);
    return true;
  }

  void _pollPcm(_PcmSession session) {
    session.timer?.cancel();
    if (!session.playing || !_livePcm(session)) return;
    session.timer = Timer.periodic(const Duration(milliseconds: 90), (_) {
      unawaited(_readPcm(session));
    });
  }

  // Prefer natural original playback over replaying an overlap or moving
  // the cursor if this device cannot maintain the current PCM timeline.
  void _fallbackPcm(_PcmSession pcm, {int? position}) {
    final entry = _playingEntry;
    if (!_livePcm(pcm) || entry == null) return;
    unawaited(
      _load(
        entry,
        autoplay: _intentToPlay,
        position: position ?? positionMs,
        preserveListen: true,
        streamFallback: true,
      ),
    );
  }

  Future<void> _setPcmPlaying(_PcmSession pcm, bool value) async {
    ++pcm.epoch;
    pcm.elapsed.stop();
    final ok = await pcm.send(value ? 'pcmPlay' : 'pcmPause');
    if (!_livePcm(pcm)) return;
    if (!ok) return _fallbackPcm(pcm);
    pcm.playing = value;
    ++_lyricClockRevision;
    await _readPcm(pcm, forced: true);
    _pollPcm(pcm);
  }

  Future<void> _seekPcm(
    _PcmSession pcm,
    _QueueEntry entry,
    int target,
    int revision,
  ) async {
    ++pcm.epoch;
    ++_timelineRevision;
    _stageTask = null;
    bool live() =>
        _livePcm(pcm) && _playingEntry == entry && _seekRevision == revision;
    var moved = false;
    await _withPlatform(() async {
      if (!live()) return;
      moved = await pcm.send('pcmSeek', {
        'token': entry.token,
        'positionMs': target,
      });
    });
    if (!live()) return;
    if (!moved) {
      await _load(
        entry,
        autoplay: _intentToPlay,
        position: target,
        preserveListen: true,
        lyricSeekRevision: revision,
      );
      return;
    }
    pcm.clearUpcoming();
    final old = pcm.activeBridge;
    pcm.activeBridge = null;
    if (old != null) unawaited(old.discard());
    pcm.anchor = target;
    pcm.elapsed
      ..stop()
      ..reset();
    _pendingMacSeek = null;
    ++_lyricClockRevision;
    _setPosition(target);
    _publish();
    _persistPlayback();
    _requestStage();
  }

  Future<void> _readPcm(_PcmSession pcm, {bool forced = false}) async {
    if (!_livePcm(pcm) ||
        _initializingSource ||
        _pendingMacSeek != null ||
        _finished ||
        (!forced && (pcm.reading || _staging))) {
      return;
    }
    final epoch = pcm.epoch;
    pcm.reading = true;
    try {
      final state = await _DarwinAudioPlatform.channel
          .invokeMapMethod<String, dynamic>('pcmPosition', {'id': pcm.id});
      if (!_livePcm(pcm) ||
          epoch != pcm.epoch ||
          _pendingMacSeek != null ||
          (!forced && _staging)) {
        return;
      }
      if (state == null) return _fallbackPcm(pcm);
      final entry = _playingEntry;
      if (entry == null) return;
      final token = state['token'];
      final changed = token != entry.token;
      final bridge = state['bridge'] == true;
      if (changed) {
        final next = pcm.staged;
        if (next == null ||
            token != next.entry.token ||
            next.entry != _nextEntry()) {
          return _fallbackPcm(pcm);
        }
        _cancelRender();
        _recordListening(completed: true);
        _retriedEntry = null;
        _continuation = null;
        _advanceToken = null;
        _resumeAfterInterruption = null;
        _playingEntry = next.entry;
        _activeSegment = next;
        _segments = [next];
        pcm.activeBridge = pcm.stagedBridge;
        pcm.stagedBridge = null;
        pcm.clearUpcoming();
        ++_lyricClockRevision;
        ++_timelineRevision;
        _stageTask = null;
        _entryStartPosition = pcm.activeBridge?.incomingStart ?? 0;
        _lastPosition = _entryStartPosition;
        _heardMs = 0;
        _started = false;
        _lastObservation = null;
        _trimCache();
      }
      if (bridge && pcm.activeBridge == null) return _fallbackPcm(pcm);
      if (state['failed'] == true) {
        final at = _integer(state['positionMs']);
        return _fallbackPcm(
          pcm,
          position: bridge ? pcm.activeBridge!.sourcePosition(at) : at,
        );
      }
      final joined = !bridge && pcm.activeBridge != null;
      if (joined) {
        unawaited(pcm.activeBridge!.discard());
        pcm.activeBridge = null;
      }
      final duration = _integer(state['durationMs']);
      final resized = duration > 0 && _duration != duration;
      if (resized) _duration = duration;
      final running =
          state['playing'] == true && _intentToPlay && state['ended'] != true;
      final previous = pcm.anchor;
      pcm.anchor = _integer(state['positionMs']);
      pcm.elapsed
        ..stop()
        ..reset();
      if (running && (changed || joined || pcm.anchor > previous)) {
        pcm.elapsed.start();
      }
      _observe(pcm.position, playingAudio: running);
      if (changed || resized) _publish();
      if (state['ended'] == true) {
        pcm.timer?.cancel();
        if (_intentToPlay) unawaited(_advance(manual: false));
        return;
      }
      if (!bridge && (changed || joined)) _requestStage();
      if (running && !bridge) {
        _preparePcmAudio(pcm);
        if (_normalTransition != null) _driveNormalTransition();
      }
    } on Exception {
      if (_livePcm(pcm) && epoch == pcm.epoch) _fallbackPcm(pcm);
    } finally {
      pcm.reading = false;
    }
  }

  Future<void> _stagePcmNext(_PcmSession pcm, int revision) async {
    final active = _activeSegment;
    final next = _nextEntry();
    if (active == null || pcm.activeBridge != null) return;
    bool live() =>
        _livePcm(pcm) &&
        revision == _timelineRevision &&
        _activeSegment == active &&
        _nextEntry() == next;
    if (pcm.staged != null || pcm.staging) {
      await _withPlatform(() async {
        if (!live()) return;
        final cleared = await pcm.send('pcmClear', {
          'token': active.entry.token,
        });
        if (!live()) return;
        if (!cleared) {
          _fallbackPcm(pcm);
          return;
        }
        pcm.clearUpcoming();
      });
    } else {
      pcm.clearUpcoming();
    }
    if (!live() ||
        next == null ||
        next == active.entry ||
        _isAppleTrack(next.track)) {
      return;
    }
    try {
      final input = await _source(next.track, entry: next, isCurrent: live);
      if (!live()) return;
      final segment = _Segment(next, input);
      pcm.next = segment;
      final audio = segment.audio;
      if (audio is _PlaybackCachingSource) audio.warm();
      _preparePcmAudio(pcm);
    } on StateError {
      // The provider may have revoked access since this item was queued.
      // Surface that failure only if the item becomes the selected song.
    } on Exception {
      // An unresolved next song can be retried by the normal next command.
    }
  }

  Future<void> _preparePcmAudio(_PcmSession pcm) async {
    final active = _activeSegment;
    final next = pcm.next;
    if (next == null ||
        active == null ||
        pcm.staging ||
        pcm.staged != null ||
        positionMs < pcm.retryAfter ||
        pcm.activeBridge != null ||
        next.input.dolby ||
        (next.input.cacheFile == null && next.input.localPath == null)) {
      return;
    }
    final revision = _timelineRevision;
    bool live() =>
        _livePcm(pcm) &&
        revision == _timelineRevision &&
        _activeSegment == active &&
        pcm.next == next &&
        _nextEntry() == next.entry;
    pcm.staging = true;
    pcm.retryAfter = positionMs + 1200;
    try {
      final file = next.input.cacheFile ?? File(next.input.localPath!);
      if (!await _cache.complete(file) || !live()) return;
      final local = _MediaInput(
        next.entry.track,
        file.uri,
        cacheFile: next.input.cacheFile,
        account: next.input.account,
        requestedDolby: next.input.requestedDolby,
      );
      // Native preparation runs off the transport queue. Seek, clear and
      // close invalidate its stage revision without waiting for file I/O.
      final accepted = await pcm.send('pcmStage', {
        'token': active.entry.token,
        'next': next.entry.token,
        'path': file.path,
      });
      if (!live()) return;
      if (!accepted) {
        pcm.retryAfter = 1 << 31;
        return;
      }
      final staged = _Segment(next.entry, local);
      pcm.staged = staged;
      _scheduleNormalTransition(active, staged);
    } on Exception {
      // A missing cache file never changes the active output.
    } finally {
      pcm.staging = false;
    }
  }
}
