part of '../engine.dart';

class _NativeSession extends ja.MethodChannelAudioPlayer {
  _NativeSession(super.id);

  // Source IDs cross the native boundary, Dart tags do not. Bind them when
  // serializing both the initial playlist and any later inserts.
  void _bind(ja.AudioSourceMessage message) {
    if (message is ja.ConcatenatingAudioSourceMessage) {
      message.children.forEach(_bind);
    } else if (message is ja.IndexedAudioSourceMessage &&
        message.tag is _Segment) {
      (message.tag as _Segment).nativeSource = (player: id, source: message.id);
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

class _NormalTransition {
  _NormalTransition(this.active, this.next, this.owner, this.revision);
  final _Segment active, next;
  final int owner, revision;
  bool busy = false;
  bool canUseStructure = true;
  final activeStructures = <String>{};
  int nextCheck = 0;
  int attempts = 0;
  int warmups = 0, nextWarmup = 0;
  _RenderedBridge? ready;
}

extension _NormalSeamless on PlaybackEngine {
  void _scheduleNormalTransition(_Segment active, _Segment next) {
    if (_seamless != true ||
        _mode == 'SingleLoop' ||
        (_usesQueueCut
            ? active.nativeSource == null || active.queueCut != null
            : _pcm == null) ||
        active.bridge != null ||
        active.input.trial ||
        next.input.trial ||
        active.input.dolby ||
        next.input.dolby ||
        active.entry.track.key == next.entry.track.key ||
        _adjacentAfter(active.entry) != next.entry ||
        _preserveAlbum(active.entry.track, next.entry.track) ||
        _player.speed != 1 ||
        next.entry.track.durationMs < 35000 ||
        _normalTransition?.active == active) {
      return;
    }
    for (final input in [active.input, next.input]) {
      if (input.localPath == null && input.cacheFile == null) return;
    }
    _normalTransition = _NormalTransition(
      active,
      next,
      _generation,
      _timelineRevision,
    );
    _driveNormalTransition();
  }

  bool _currentPair(_NormalTransition job) =>
      _normalTransition == job &&
      _valid(job.owner) &&
      !externalPlayback &&
      job.revision == _timelineRevision &&
      _activeSegment == job.active &&
      _playingEntry == job.active.entry &&
      _nextEntry() == job.next.entry &&
      _adjacentAfter(job.active.entry) == job.next.entry &&
      (_usesQueueCut
          ? _player.sequenceState.currentSource?.tag == job.active
          : _pcm?.staged == job.next) &&
      !_finished &&
      !_mixing &&
      _seamless == true &&
      _player.speed == 1;

  bool get _transitionPlaying => _usesQueueCut
      ? _player.playing && _player.processingState == ProcessingState.ready
      : _pcm?.playing == true;

  // Mobile players may already have queued the end of A and started reading
  // B by the last 20 seconds. Install a verified bridge as soon as it is
  // ready, before that read-ahead. Keep the desktop commit window intact.
  bool _waitToArmBridge(int leadMs) => !isMobilePlatform && leadMs > 20000;

  // Share the player's writer. No parallel HTTP fetch and no decode from a
  // .part file. A slow download of A must never be starved by preparing B.
  Future<void> _warmNextForTransition(
    _NormalTransition job, {
    required bool cachedA,
  }) async {
    final source = job.next.audio;
    if (source is! _PlaybackCachingSource ||
        !_intentToPlay ||
        !_transitionPlaying ||
        _cache._pendingClear.contains(source._target.path)) {
      return;
    }
    if (isMobilePlatform) {
      final remaining = durationMs - positionMs;
      if (remaining < 8000 ||
          job.warmups >= 3 ||
          positionMs < job.nextWarmup ||
          (positionMs < 15000 && remaining > 90000)) {
        return;
      }
      if (source._requested) {
        // A player probe can fail before the first bytes arrive. Retry only
        // after both the writer and its partial file have gone away.
        if (source._opening > 0 ||
            await File('${source._target.path}.part').exists() ||
            await source._target.exists() ||
            !_currentPair(job) ||
            !_intentToPlay ||
            !_transitionPlaying ||
            _cache._pendingClear.contains(source._target.path) ||
            _Segment._writerFor(source._target.path) != null) {
          return;
        }
      }
      final buffered =
          (_player.bufferedPosition - _player.position).inMilliseconds;
      if (!cachedA && buffered < math.min(25000, remaining - 200)) return;
      source._requested = false;
      job.warmups++;
      job.nextWarmup = positionMs + 2000 * job.warmups;
    }
    source.warm();
  }

  // Drive retries and the commit window from playback time. A slow cache
  // never occupies the platform queue or blocks staging a different song.
  void _driveNormalTransition() {
    final job = _normalTransition;
    if (job == null ||
        job.busy ||
        _staging ||
        _pendingMacSeek != null ||
        !_intentToPlay ||
        !_transitionPlaying) {
      return;
    }
    final remaining = (job.ready?.cut ?? durationMs) - positionMs;
    if (job.ready == null &&
        remaining >= 4000 &&
        (positionMs < job.nextCheck ||
            durationMs < 35000 ||
            remaining < 7200)) {
      return;
    }
    if (!_currentPair(job)) return;
    if (remaining < 4000) {
      _cancelRender();
      return;
    }
    if (job.ready != null) {
      if (_waitToArmBridge(remaining)) return;
    } else {
      job.nextCheck = positionMs + 1500;
    }
    job.busy = true;
    unawaited(_runNormalTransition(job));
  }

  Future<void> _runNormalTransition(_NormalTransition job) async {
    try {
      if (job.ready == null) {
        final outgoing = await _localForSplice(job.active.input);
        if (!_currentPair(job)) return;
        if (outgoing == null) {
          if (isMobilePlatform) {
            await _warmNextForTransition(job, cachedA: false);
          }
          return;
        }
        final incoming = await _localForSplice(job.next.input);
        if (!_currentPair(job)) return;
        if (incoming == null) {
          if (_usesQueueCut) await _warmNextForTransition(job, cachedA: true);
          return;
        }
        if (!_intentToPlay || !_transitionPlaying) return;
        final request = 'pipo-normal-${DateTime.now().microsecondsSinceEpoch}';
        _renderRequest = request;
        try {
          job.canUseStructure = true;
          final tracks = await Future.wait([
            _normalTrack(job, outgoing, durationMs, request, 'a'),
            _normalTrack(
              job,
              incoming,
              incoming.track.durationMs,
              request,
              'b',
            ),
          ]);
          if (!_currentPair(job)) return;
          final plan = _planNormal(
            tracks.first,
            tracks.last,
            position: positionMs,
            playedFrom: _entryStartPosition,
          );
          if (plan == null) {
            _normalTransition = null;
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
            if (_currentPair(job)) _normalTransition = null;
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
      if (_waitToArmBridge(bridge.cut - positionMs) ||
          !_intentToPlay ||
          !_transitionPlaying) {
        return;
      }
      job.ready = null;
      if (_usesQueueCut) {
        await _commitQueueTransition(job, bridge);
      } else {
        await _commitMacTransition(job, bridge);
      }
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
    _NormalTransition job,
    _MediaInput input,
    int duration,
    String request,
    String side,
  ) async {
    Future<Json?> structure() async {
      final id = '$request-$side-structure';
      job.activeStructures.add(id);
      try {
        final result = await Bridge.call('audio_get_structure', {
          ...input.deck(0, gapless: true),
          'requestId': id,
          'maxWorkMs': 12000,
        });
        if (result is Json) return result;
      } on BridgeException {
        // Coarse analysis or a short natural fade still works without bars.
      } finally {
        job.activeStructures.remove(id);
      }
      return null;
    }

    // Neither side waits for the other. Once either lyric rules out a
    // structured plan, the other side needn't decode its whole file for
    // bars. The natural-fade planner still receives both feature sets.
    final (features, timing) = await (
      _audioFeatures(input, '$request-$side'),
      lyrics(input.track)
          .timeout(const Duration(seconds: 3))
          .catchError((Object _) => <String, dynamic>{})
          .then((words) {
            final timing = _mixtapeTimedLyrics(words);
            if (Platform.isAndroid &&
                job.canUseStructure &&
                !timing.instrumental &&
                !_normalHasVocalRoom(
                  timing.spans,
                  duration,
                  incoming: side == 'b',
                )) {
              job.canUseStructure = false;
              // This side hasn't requested bars yet. Only the other side
              // can be running, and a single structure cannot be used.
              final other = job.activeStructures.singleOrNull;
              if (other != null && _renderRequest == request) {
                unawaited(
                  Bridge.cancelAudioRequests([other]).catchError((Object _) {}),
                );
              }
            }
            return timing;
          }),
    ).wait;
    final needsBars =
        job.canUseStructure &&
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
}
