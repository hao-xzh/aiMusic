part of '../engine.dart';

// Eager local playback and the AVFoundation streaming fallback share this
// channel. Listening rooms still use just_audio's lazy player.
class _MacAudioPlatform extends ja.MethodChannelJustAudio {
  static const channel = MethodChannel('app.pipo.flutter/seamless');
  final _sessions = <String>{};

  @override
  Future<ja.AudioPlayerPlatform> init(ja.InitRequest request) async {
    if (request.useLazyPreparation) return super.init(request);
    await channel.invokeMethod<void>('init', request.toMap());
    _sessions.add(request.id);
    return _MacSession(request.id);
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

class _MacSession extends ja.MethodChannelAudioPlayer {
  _MacSession(super.id);

  // Source IDs cross the native boundary, Dart tags do not. Bind them when
  // serializing both the initial playlist and any later inserts.
  void _bind(ja.AudioSourceMessage message) {
    if (message is ja.ConcatenatingAudioSourceMessage) {
      message.children.forEach(_bind);
    } else if (message is ja.IndexedAudioSourceMessage &&
        message.tag is _Segment) {
      (message.tag as _Segment).macSource = (player: id, source: message.id);
    }
  }

  @override
  Future<ja.LoadResponse> load(ja.LoadRequest request) {
    _bind(request.audioSourceMessage);
    return super.load(request);
  }

  @override
  Future<ja.ConcatenatingInsertAllResponse> concatenatingInsertAll(
    ja.ConcatenatingInsertAllRequest request,
  ) {
    request.children.forEach(_bind);
    return super.concatenatingInsertAll(request);
  }
}

class _MacTransition {
  _MacTransition(this.active, this.next, this.owner, this.revision);
  final _Segment active, next;
  final int owner, revision;
  bool busy = false;
  int nextCheck = 0;
  int attempts = 0;
  _RenderedBridge? ready;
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
    if (source is! _MacCachingSource ||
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
        segment.macSource == null ||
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
    final id = wait.segment.macSource!;
    try {
      final resumed = await _MacAudioPlatform.channel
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

  void _scheduleMacTransition(_Segment active, _Segment next) {
    if (_seamless != true ||
        _mode == 'SingleLoop' ||
        _pcm == null ||
        active.bridge != null ||
        active.input.dolby ||
        next.input.dolby ||
        active.entry.track.key == next.entry.track.key ||
        _adjacentAfter(active.entry) != next.entry ||
        _preserveAlbum(active.entry.track, next.entry.track) ||
        _player.speed != 1 ||
        next.entry.track.durationMs < 35000 ||
        _macTransition?.active == active) {
      return;
    }
    for (final input in [active.input, next.input]) {
      if (input.localPath == null && input.cacheFile == null) return;
    }
    _macTransition = _MacTransition(
      active,
      next,
      _generation,
      _timelineRevision,
    );
    _driveMacTransition();
  }

  bool _currentPair(_MacTransition job) =>
      _macTransition == job &&
      _valid(job.owner) &&
      !externalPlayback &&
      job.revision == _timelineRevision &&
      _activeSegment == job.active &&
      _playingEntry == job.active.entry &&
      _nextEntry() == job.next.entry &&
      _adjacentAfter(job.active.entry) == job.next.entry &&
      _pcm?.staged == job.next &&
      !_finished &&
      !_mixing &&
      _seamless == true &&
      _player.speed == 1;

  // Drive retries and the commit window from playback time. A slow cache
  // never occupies the platform queue or blocks staging a different song.
  void _driveMacTransition() {
    final job = _macTransition;
    if (job == null ||
        job.busy ||
        _staging ||
        _pendingMacSeek != null ||
        !_intentToPlay ||
        _pcm?.playing != true ||
        !_currentPair(job)) {
      return;
    }
    final remaining = (job.ready?.cut ?? durationMs) - positionMs;
    if (remaining < 4000) {
      _cancelRender();
      return;
    }
    if (job.ready != null) {
      if (remaining > 20000) return;
    } else {
      if (positionMs < job.nextCheck ||
          durationMs < 35000 ||
          remaining < 7200) {
        return;
      }
      job.nextCheck = positionMs + 1500;
    }
    job.busy = true;
    unawaited(_runMacTransition(job));
  }

  Future<void> _runMacTransition(_MacTransition job) async {
    try {
      if (job.ready == null) {
        final outgoing = await _localForSplice(job.active.input);
        if (!_currentPair(job) || outgoing == null) return;
        final incoming = await _localForSplice(job.next.input);
        if (!_currentPair(job)) return;
        if (incoming == null) return;
        final request = 'pipo-normal-${DateTime.now().microsecondsSinceEpoch}';
        _renderRequest = request;
        try {
          final tracks = await Future.wait([
            _normalTrack(outgoing, durationMs, request, 'a'),
            _normalTrack(incoming, incoming.track.durationMs, request, 'b'),
          ]);
          if (!_currentPair(job)) return;
          final plan = _planNormal(
            tracks.first,
            tracks.last,
            position: positionMs,
            playedFrom: _entryStartPosition,
          );
          if (plan == null) {
            _macTransition = null;
            return;
          }
          Timeline.instantSync(
            'Pipo.audio.seam.plan',
            arguments: {
              'structured': plan.structured,
              'cut': plan.cut,
              'cue': plan.cue,
              'overlap': plan.overlap,
            },
          );
          final bridge = await _renderBridge(
            job.active,
            incoming,
            request,
            normal: plan,
            localOutgoing: outgoing,
          );
          if (bridge == null) {
            if (_currentPair(job)) _macTransition = null;
            return;
          }
          if (!_currentPair(job)) {
            await bridge.discard();
            return;
          }
          job.ready = bridge;
        } finally {
          if (_renderRequest == request) _renderRequest = null;
        }
      }
      final bridge = job.ready!;
      if (bridge.cut - positionMs > 20000 ||
          !_intentToPlay ||
          _pcm?.playing != true) {
        return;
      }
      job.ready = null;
      await _commitMacTransition(job, bridge);
    } catch (error) {
      if (!_currentPair(job)) return;
      Timeline.instantSync(
        'Pipo.audio.seam.skipped',
        arguments: {'reason': error.runtimeType.toString()},
      );
      // Unsupported codecs are permanent. Retry transient file errors only.
      if (error is FileSystemException && ++job.attempts < 3) {
        job.nextCheck = positionMs + 2000 * job.attempts;
      } else {
        _cancelRender();
      }
    } finally {
      job.busy = false;
      _onPlayerEvent();
    }
  }

  Future<_MediaInput?> _localForSplice(_MediaInput input) async {
    final file = input.cacheFile ?? File(input.localPath!);
    if (!await _cache.complete(file)) return null;
    final stat = await file.stat();
    if (stat.size <= 0) return null;
    // Keep variants separate, matching the lyric recording's structure key.
    final variant = input.cacheFile == null
        ? stat.modified.microsecondsSinceEpoch
        : 'cache-${input.dolby}';
    return _MediaInput(
      input.track,
      Uri.file(file.path),
      cacheFile: input.cacheFile,
      account: '${input.account}|${stat.size}|$variant',
    );
  }

  Future<_NormalTrack> _normalTrack(
    _MediaInput input,
    int duration,
    String request,
    String side,
  ) async {
    Future<Json?> structure() async {
      try {
        final result = await Bridge.call('audio_get_structure', {
          ...input.deck(0, gapless: true),
          'requestId': '$request-$side-structure',
          'maxWorkMs': 12000,
        });
        if (result is Json) return result;
      } on BridgeException {
        // Coarse analysis or a short natural fade still works without bars.
      }
      return null;
    }

    // Bound simultaneous full-file decodes to one per track. Unknown lyrics
    // cannot pass the structured planner, but the short fade is still valid.
    final (features, words) = await (
      _audioFeatures(input, '$request-$side'),
      lyrics(input.track)
          .timeout(const Duration(seconds: 3))
          .catchError((Object _) => <String, dynamic>{}),
    ).wait;
    final timing = _mixtapeTimedLyrics(words);
    final needsBars =
        (timing.instrumental || timing.spans.isNotEmpty) &&
        _renderRequest == request &&
        durationMs - positionMs > 12000;
    return _NormalTrack(
      duration: duration,
      features: features,
      structure: needsBars ? await structure() : null,
      vocals: timing.spans,
      instrumental: timing.instrumental,
    );
  }

  Future<void> _commitMacTransition(
    _MacTransition job,
    _RenderedBridge bridge,
  ) async {
    final pcm = _pcm;
    try {
      if (pcm == null) return;
      await _withPlatform(() async {
        if (!_currentPair(job) ||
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
        if (!armed) return;
        // The serial transport owns the file until a clear, seek or close.
        pcm.stagedBridge = bridge;
        Timeline.instantSync('Pipo.audio.seam.committed');
      });
    } finally {
      if (_macTransition == job) _macTransition = null;
      if (pcm?.stagedBridge != bridge) await bridge.discard();
    }
  }
}
