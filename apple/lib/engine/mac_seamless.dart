part of '../engine.dart';

// Eager local playback and the AVFoundation streaming fallback share this
// channel. Listening rooms still use just_audio's lazy player.
class _DarwinAudioPlatform extends ja.MethodChannelJustAudio {
  static const channel = MethodChannel('app.pipo.flutter/seamless');
  final _sessions = <String>{};

  @override
  Future<ja.AudioPlayerPlatform> init(ja.InitRequest request) async {
    if (request.useLazyPreparation) return super.init(request);
    await channel.invokeMethod<void>('init', request.toMap());
    _sessions.add(request.id);
    return _NativeSession(request.id);
  }

  @override
  Future<ja.DisposePlayerResponse> disposePlayer(
    ja.DisposePlayerRequest request,
  ) async {
    if (!_sessions.remove(request.id)) return super.disposePlayer(request);
    await channel.invokeMethod<void>('dispose', request.toMap());
    return ja.DisposePlayerResponse();
  }

  @override
  Future<ja.DisposeAllPlayersResponse> disposeAllPlayers(
    ja.DisposeAllPlayersRequest request,
  ) async {
    _sessions.clear();
    final cleared = channel.invokeMethod<void>('disposeAll');
    final stock = super.disposeAllPlayers(request);
    await cleared;
    return stock;
  }
}

// Measure playback seconds arriving per wall second during an actual
// mid-song wait. A short burst at the start is not a sustained rate.
class _MacBufferWait {
  _MacBufferWait(this.segment, this.position, this.buffered);
  final _Segment segment;
  final int position, buffered;
  final watch = Stopwatch()..start();
  int nextCheck = 5000;
  bool checking = false;
}

extension _MacSeamless on PlaybackEngine {
  void _warmMacNext(_Segment active) {
    final next = _macPreload;
    if (next == null) return;
    final source = next.audio;
    if (source is! _PlaybackCachingSource ||
        source._requested ||
        next == active ||
        (_segments.elementAtOrNull(1) != next && _streamNext != next) ||
        _segments.firstOrNull != active) {
      _macPreload = null;
      return;
    }
    if (!_intentToPlay ||
        !_player.playing ||
        _player.processingState != ProcessingState.ready ||
        _pendingMacSeek != null ||
        _finished ||
        externalPlayback) {
      return;
    }
    final remaining = durationMs - positionMs;
    final buffered =
        (_player.bufferedPosition - _player.position).inMilliseconds;
    // Keep the current track first. As on Android, a full next-track
    // warmup needs 25 seconds of runway or the rest of the current song.
    if (active.input.localPath == null &&
        buffered <
            (remaining > 0
                ? math.min(25000, math.max(0, remaining - 200))
                : 25000)) {
      return;
    }
    _macPreload = null;
    source.warm();
  }

  void _watchMacBuffer(
    _Segment segment,
    ProcessingState state,
    Duration position,
  ) {
    if (state != ProcessingState.buffering) {
      _macBufferWait = null;
      if (_macPreload != null) _warmMacNext(segment);
      return;
    }
    if (!_started ||
        !_intentToPlay ||
        !_player.playing ||
        _finished ||
        segment.nativeSource == null ||
        segment.resumedFromBuffer ||
        segment.input.localPath != null ||
        segment.bridge != null ||
        segment.start != 0 ||
        segment.end != null ||
        position.inMilliseconds < 1000 ||
        _player.speed != 1) {
      return;
    }
    if (_macBufferWait?.segment != segment) {
      _macBufferWait = _MacBufferWait(
        segment,
        position.inMilliseconds,
        _player.bufferedPosition.inMilliseconds,
      );
    }
  }

  void _onMacBufferProgress(Duration end) {
    final wait = _macBufferWait;
    if (wait == null ||
        wait.checking ||
        _disposed ||
        _initializingSource ||
        _staging ||
        _pendingMacSeek != null ||
        !_intentToPlay ||
        _finished ||
        externalPlayback ||
        !_player.playing ||
        _player.speed != 1 ||
        _player.processingState != ProcessingState.buffering ||
        _activeSegment != wait.segment ||
        _playingEntry != wait.segment.entry ||
        _player.sequenceState.currentSource?.tag != wait.segment) {
      return;
    }
    final elapsed = wait.watch.elapsedMilliseconds;
    if (elapsed < wait.nextCheck) return;
    wait.nextCheck = elapsed + 1000;
    final remaining = (_player.duration?.inMilliseconds ?? 0) - wait.position;
    final ahead = end.inMilliseconds - wait.position;
    final received =
        end.inMilliseconds - math.max(wait.position, wait.buffered);
    if (remaining <= 0 || received <= 0 || ahead < 12000) return;
    // Cover the projected shortfall to the end, allowing for variability.
    // Native playback remains in charge if there is not enough headroom.
    final rate = (received / elapsed).clamp(0.0, 1.0);
    final requiredMs = math.max(
      12000,
      (remaining * (1 - rate * .95)).ceil() + 5000,
    );
    if (ahead < requiredMs) return;
    wait.checking = true;
    unawaited(_resumeMacBuffer(wait, requiredMs));
  }

  Future<void> _resumeMacBuffer(_MacBufferWait wait, int requiredMs) async {
    final id = wait.segment.nativeSource!;
    try {
      final resumed = await _DarwinAudioPlatform.channel
          .invokeMethod<bool>('resumeBuffered', {
            'id': id.player,
            'source': id.source,
            'positionMs': wait.position,
            'requiredMs': requiredMs,
          });
      if (resumed == true) {
        wait.segment.resumedFromBuffer = true;
        if (_macBufferWait == wait) _macBufferWait = null;
      }
    } on PlatformException {
      // AVPlayer keeps its own stall recovery on any unsupported item.
    } on MissingPluginException {
      // The platform has already disposed the playback channel.
    } finally {
      wait.checking = false;
    }
  }

  Future<void> _commitMacTransition(
    _NormalTransition job,
    _RenderedBridge bridge,
  ) async {
    final pcm = _pcm;
    try {
      if (pcm == null ||
          !_currentPair(job) ||
          !_intentToPlay ||
          !pcm.playing ||
          bridge.cut - positionMs < 4000 ||
          _pendingMacSeek != null) {
        return;
      }
      final armed = await pcm.send('pcmStage', {
        'token': job.active.entry.token,
        'next': job.next.entry.token,
        'path': job.next.input.localPath,
        'bridge': bridge.file.path,
        'cutUs': bridge.cutUs,
        'resumeUs': bridge.resumeUs,
      });
      if (!armed || pcm.closed || pcm.staged != job.next) return;
      // Native owns the file after commit, even if a clear is now pending.
      pcm.stagedBridge = bridge;
      Timeline.instantSync('Pipo.audio.seam.committed');
    } finally {
      if (_normalTransition == job) _normalTransition = null;
      if (pcm?.stagedBridge != bridge) await bridge.discard();
    }
  }
}
