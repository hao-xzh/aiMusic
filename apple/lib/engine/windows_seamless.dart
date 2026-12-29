part of '../engine.dart';

// Keep the existing Windows player and its event channels. Only the eager
// session needs to arm a transition for the already preloaded next items.
class _WindowsAudioPlatform extends ja.MethodChannelJustAudio {
  @override
  Future<ja.AudioPlayerPlatform> init(ja.InitRequest request) async {
    final player = await super.init(request);
    return request.useLazyPreparation ? player : _DesktopSession(request.id);
  }

  static Future<bool> setEnd(
    _Segment active, {
    List<_Segment>? replacement,
  }) async {
    final id = active.desktopSource;
    if (id == null) return false;
    final channel = MethodChannel(
      'com.ryanheise.just_audio.methods.${id.player}',
    );
    final result = await channel.invokeMethod<bool>('pipoSetEnd', {
      'source': id.source,
      if (replacement != null) ...{
        'cutUs': replacement.first.bridge!.cutUs,
        'bridge': replacement.first.desktopSource?.source,
        'tail': replacement.last.desktopSource?.source,
      },
    });
    return result == true;
  }
}

extension _WindowsSeamless on PlaybackEngine {
  Future<void> _commitWindowsTransition(
    _DesktopTransition job,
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
        // Keep the uncut current item and the original next item recoverable
        // until the native queue confirms both new sources and the real cut.
        await _insertSegments(1, replacement);
        var armed = false;
        try {
          if (canCommit()) {
            armed = await _WindowsAudioPlatform.setEnd(
              active,
              replacement: replacement,
            );
          }
          if (!armed || !canCommit()) {
            if (armed) await _WindowsAudioPlatform.setEnd(active);
            return;
          }
          active.windowsCut = bridge.cut;
          _committedRevision = job.revision;
          await _removeSegments(1 + replacement.length, _segments.length);
          Timeline.instantSync('Pipo.audio.seam.committed');
        } finally {
          if (active.windowsCut == null) {
            await _removeSegments(1, 1 + replacement.length);
          }
        }
      });
    } finally {
      if (_desktopTransition == job) _desktopTransition = null;
      if (!_segments.any((part) => part.bridge == bridge)) {
        await bridge.discard();
      }
    }
  }
}
