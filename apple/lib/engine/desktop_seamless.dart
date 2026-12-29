part of '../engine.dart';

class _DesktopSession extends ja.MethodChannelAudioPlayer {
  _DesktopSession(super.id);

  // Source IDs cross the native boundary, Dart tags do not. Bind them when
  // serializing both the initial playlist and any later inserts.
  void _bind(ja.AudioSourceMessage message) {
    if (message is ja.ConcatenatingAudioSourceMessage) {
      message.children.forEach(_bind);
    } else if (message is ja.IndexedAudioSourceMessage &&
        message.tag is _Segment) {
      (message.tag as _Segment).desktopSource = (
        player: id,
        source: message.id,
      );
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

class _DesktopTransition {
  _DesktopTransition(this.active, this.next, this.owner, this.revision);
  final _Segment active, next;
  final int owner, revision;
  bool busy = false;
  int nextCheck = 0;
  int attempts = 0;
  _RenderedBridge? ready;
}

extension _DesktopSeamless on PlaybackEngine {
  void _scheduleDesktopTransition(_Segment active, _Segment next) {
    if (_seamless != true ||
        _mode == 'SingleLoop' ||
        (Platform.isWindows
            ? active.desktopSource == null || active.windowsCut != null
            : _pcm == null) ||
        active.bridge != null ||
        active.input.dolby ||
        next.input.dolby ||
        active.entry.track.key == next.entry.track.key ||
        _adjacentAfter(active.entry) != next.entry ||
        _preserveAlbum(active.entry.track, next.entry.track) ||
        _player.speed != 1 ||
        next.entry.track.durationMs < 35000 ||
        _desktopTransition?.active == active) {
      return;
    }
    for (final input in [active.input, next.input]) {
      if (input.localPath == null && input.cacheFile == null) return;
    }
    _desktopTransition = _DesktopTransition(
      active,
      next,
      _generation,
      _timelineRevision,
    );
    _driveDesktopTransition();
  }

  bool _currentPair(_DesktopTransition job) =>
      _desktopTransition == job &&
      _valid(job.owner) &&
      !externalPlayback &&
      job.revision == _timelineRevision &&
      _activeSegment == job.active &&
      _playingEntry == job.active.entry &&
      _nextEntry() == job.next.entry &&
      _adjacentAfter(job.active.entry) == job.next.entry &&
      (Platform.isWindows
          ? _player.sequenceState.currentSource?.tag == job.active
          : _pcm?.staged == job.next) &&
      !_finished &&
      !_mixing &&
      _seamless == true &&
      _player.speed == 1;

  bool get _transitionPlaying => Platform.isWindows
      ? _player.playing && _player.processingState == ProcessingState.ready
      : _pcm?.playing == true;

  // Drive retries and the commit window from playback time. A slow cache
  // never occupies the platform queue or blocks staging a different song.
  void _driveDesktopTransition() {
    final job = _desktopTransition;
    if (job == null ||
        job.busy ||
        _staging ||
        _pendingMacSeek != null ||
        !_intentToPlay ||
        !_transitionPlaying ||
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
    unawaited(_runDesktopTransition(job));
  }

  Future<void> _runDesktopTransition(_DesktopTransition job) async {
    try {
      if (job.ready == null) {
        final outgoing = await _localForSplice(job.active.input);
        if (!_currentPair(job) || outgoing == null) return;
        final incoming = await _localForSplice(job.next.input);
        if (!_currentPair(job)) return;
        if (incoming == null) {
          // WinRT can defer opening B until the current item is nearly over.
          // Start the same cache writer that will serve the queued source.
          if (Platform.isWindows && job.next.audio is _PlaybackCachingSource) {
            (job.next.audio as _PlaybackCachingSource).warm();
          }
          return;
        }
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
            _desktopTransition = null;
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
            if (_currentPair(job)) _desktopTransition = null;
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
          !_transitionPlaying) {
        return;
      }
      job.ready = null;
      if (Platform.isWindows) {
        await _commitWindowsTransition(job, bridge);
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
}
