part of '../engine.dart';

// Keep the Android and Windows players and their event channels. Only the eager
// session needs to arm a transition for the already preloaded next items.
class _QueueAudioPlatform extends ja.MethodChannelJustAudio {
  @override
  Future<ja.AudioPlayerPlatform> init(ja.InitRequest request) async {
    final player = await super.init(request);
    return request.useLazyPreparation ? player : _NativeSession(request.id);
  }

  // Editing a playlist that Media3 has already read into the next item
  // can itself cause a seek, even if we subsequently decline the cut.
  static Future<bool> canInsert(
    _NormalTransition job,
    _RenderedBridge bridge,
  ) async {
    final current = job.active.nativeSource;
    final next = job.next.nativeSource;
    if (current == null ||
        next == null ||
        current.player != next.player ||
        bridge.cutUs == null) {
      return false;
    }
    final channel = MethodChannel(
      'com.ryanheise.just_audio.methods.${current.player}',
    );
    return await channel.invokeMethod<bool>('pipoCanSetEnd', {
          'source': current.source,
          'next': next.source,
          'cutUs': bridge.cutUs,
        }) ==
        true;
  }

  static Future<bool> setEnd(
    _Segment active, {
    List<_Segment>? replacement,
  }) async {
    final id = active.nativeSource;
    if (id == null) return false;
    final channel = Platform.isIOS
        ? _DarwinAudioPlatform.channel
        : MethodChannel('com.ryanheise.just_audio.methods.${id.player}');
    if (replacement != null &&
        (replacement.length < 2 ||
            replacement.first.nativeSource?.player != id.player ||
            replacement.last.nativeSource?.player != id.player ||
            replacement.first.bridge?.cutUs == null)) {
      return false;
    }
    final result = await channel.invokeMethod<bool>('pipoSetEnd', {
      if (Platform.isIOS) 'id': id.player,
      'source': id.source,
      if (replacement != null) ...{
        'cutUs': replacement.first.bridge!.cutUs,
        'bridge': replacement.first.nativeSource?.source,
        'tail': replacement.last.nativeSource?.source,
      },
    });
    return result == true;
  }
}

extension _QueueSeamless on PlaybackEngine {
  // A user can jump to the original ending long after an early commit.
  // Restore the full next track from the verified local input and keep the
  // current decoder alive for the seek. Never dismantle an ongoing handoff.
  Future<bool> _restoreBeforeTailSeek(_Segment active, int owner) async {
    final next = _segments.elementAtOrNull(1);
    bool onActive() =>
        _valid(owner) &&
        _activeSegment == active &&
        _segments.firstOrNull == active &&
        _player.sequenceState.currentSource?.tag == active;
    if (next == null ||
        next.bridge == null ||
        next.bridge!.takeId != null ||
        _segments.length != 3 ||
        _segments.last.entry != next.entry ||
        _nextEntry() != next.entry ||
        _committedRevision != _timelineRevision ||
        !onActive()) {
      return false;
    }
    if (!await _QueueAudioPlatform.setEnd(active) || !onActive()) return false;
    active.queueCut = null;
    _committedRevision = null;
    await _replaceFollowing(0, [_Segment(next.entry, next.input)]);
    return onActive();
  }

  Future<void> _commitQueueTransition(
    _NormalTransition job,
    _RenderedBridge bridge,
  ) async {
    final active = job.active;
    bool canCommit() =>
        _currentPair(job) &&
        _intentToPlay &&
        _player.processingState == ProcessingState.ready &&
        _segments.firstOrNull == active &&
        bridge.cut - positionMs >= 4000;
    try {
      await _withPlatform(() async {
        if (!canCommit() || _segments.elementAtOrNull(1) != job.next) return;
        // The analysis key includes a recording variant. Keep the original
        // account and requested quality for playback, recovery and later seams.
        final input = job.next.input;
        final tail = _MediaInput(
          input.track,
          Uri.file(input.cacheFile?.path ?? input.localPath!),
          cacheFile: input.cacheFile,
          account: input.account,
          requestedDolby: input.requestedDolby,
        );
        final replacement = await _bridgeSegments(job.next.entry, tail, bridge);
        if (!canCommit()) return;
        if (Platform.isAndroid) {
          final safe = await _QueueAudioPlatform.canInsert(job, bridge);
          if (!safe ||
              !canCommit() ||
              _segments.elementAtOrNull(1) != job.next) {
            if (!safe) Timeline.instantSync('Pipo.audio.seam.keptOriginal');
            return;
          }
        }
        // Keep the uncut current item and the original next item recoverable
        // until the native queue confirms both new sources and the real cut.
        await _insertSegments(1, replacement);
        // A missing acknowledgement leaves the actual cut unknown.
        bool? armed = false;
        try {
          if (canCommit()) {
            armed = null;
            armed = await _QueueAudioPlatform.setEnd(
              active,
              replacement: replacement,
            );
          }
          if (armed != true || !canCommit()) return;
          active.queueCut = bridge.cut;
          _committedRevision = job.revision;
          await _removeSegments(1 + replacement.length, _segments.length);
          Timeline.instantSync('Pipo.audio.seam.committed');
        } finally {
          if (active.queueCut == null && _valid(job.owner)) {
            await _withdrawBridge(job, replacement, restore: armed != false);
          }
        }
      });
    } finally {
      if (_normalTransition == job) _normalTransition = null;
      if (!_segments.any((part) => part.bridge == bridge)) {
        await bridge.discard();
      }
    }
  }

  Future<void> _withdrawBridge(
    _NormalTransition job,
    List<_Segment> replacement, {
    required bool restore,
  }) async {
    var restored = !restore;
    if (restore) {
      try {
        restored = await _QueueAudioPlatform.setEnd(job.active);
      } on Exception {
        // The native source may have advanced while the method was in flight.
      }
    }
    if (!_valid(job.owner)) return;
    final current = _player.sequenceState.currentSource?.tag;
    if (restored && current == job.active) {
      await _removeSegments(1, 1 + replacement.length);
    } else if (replacement.contains(current) &&
        _nextEntry() == job.next.entry &&
        _timelineRevision == job.revision) {
      // The bridge won the race. Retire only the redundant, full B.
      _committedRevision = job.revision;
      await _removeSegments(1 + replacement.length, _segments.length);
    } else {
      _recoverQueueEdit(job.owner);
    }
  }
}
