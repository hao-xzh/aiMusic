part of '../engine.dart';

AudioSessionConfiguration _musicConfiguration(bool concurrent) =>
    const AudioSessionConfiguration.music().copyWith(
      avAudioSessionCategoryOptions: concurrent
          ? AVAudioSessionCategoryOptions.mixWithOthers
          : AVAudioSessionCategoryOptions.none,
    );

extension _MusicSession on PlaybackEngine {
  Future<void> _restoreMusicSession({
    bool reactivate = false,
    bool releaseIdle = false,
  }) {
    // The recorder owns the iOS session until the last capture has stopped.
    return _sessionUpdate = _sessionUpdate.then((_) async {
      final session = _session;
      if (_disposed || session == null || _voiceCaptures.isNotEmpty) return;
      try {
        await session.configure(_musicConfiguration(_concurrent ?? false));
        if (!reactivate ||
            _disposed ||
            _voiceCaptures.isNotEmpty ||
            _iosInterrupted ||
            externalPlayback) {
          return;
        }
        if (localPlayRequested) {
          await session.setActive(true);
        } else if (releaseIdle) {
          // record_ios leaves playAndRecord active after stopping a stream.
          await session.setActive(
            false,
            avAudioSessionSetActiveOptions:
                AVAudioSessionSetActiveOptions.notifyOthersOnDeactivation,
          );
        }
      } on PlatformException {
        // A call may still own the session. The next play can activate it.
      }
    });
  }
}

class _AndroidMusicFocus {
  _AndroidMusicFocus(this.engine) {
    _channel.setMethodCallHandler(_change);
  }

  static const _channel = MethodChannel('app.pipo.flutter/playbackFocus');
  static int _nextId = 0;
  final PlaybackEngine engine;
  int? _id;
  int? _startOwner;
  int _activation = 0;
  int _sequence = 0;
  double? _unduckedVolume;

  bool get starting =>
      _startOwner != null &&
      engine._valid(_startOwner!) &&
      engine.localPlayRequested;

  Future<void> start(int owner) async {
    if (!engine._valid(owner) ||
        !engine.localPlayRequested ||
        engine.externalPlayback) {
      return;
    }
    // Retain the lease through auto-resume. An unplug or permanent loss in
    // between pause and play must still cancel this very same request.
    _id ??= ++_nextId;
    _startOwner = owner;
    engine._media?.publish();
    await configure();
  }

  Future<void> configure() async {
    final id = _id;
    if (id == null) return;
    final activation = ++_activation;
    Map<String, dynamic>? snapshot;
    try {
      snapshot = await _channel.invokeMapMethod<String, dynamic>('activate', {
        'id': id,
        'concurrent': engine._concurrent ?? false,
        'live': engine._voiceCaptures.containsValue(true),
        'playing': engine.localPlayRequested,
      });
    } on Exception {
      if (id == _id && _activation == activation) _stop();
      return;
    }
    if (id != _id || activation != _activation) return;
    if (snapshot == null) {
      _stop();
      return;
    }
    await _accept(snapshot);
  }

  Future<void> _change(MethodCall call) async {
    if (call.method == 'change') await _accept(call.arguments as Map);
  }

  // Both channel directions use the same native sequence. An event queued
  // before a preference change must not supersede its later response.
  Future<void> _accept(Map snapshot) async {
    final id = _id;
    final sequence = snapshot['sequence'] as int;
    if (id == null || snapshot['id'] != id || sequence <= _sequence) return;
    _sequence = sequence;
    await _apply(snapshot['state'] as String?, id, sequence);
  }

  void _stop() {
    engine._resumeAfterInterruption = null;
    engine._advanceToken = null;
    release();
    if (engine.localPlayRequested) unawaited(engine._setPlaying(false));
  }

  Future<void> _apply(String? state, int id, int sequence) async {
    final entry = engine._playingEntry;
    if (engine._disposed ||
        engine.externalPlayback ||
        entry == null ||
        engine._finished) {
      release();
      return;
    }
    if (state == 'pending') return;
    if (state == 'resume') {
      // No focus is held. Re-enter the play path so audio_service can bring
      // the session to the foreground before Android grants a new request.
      _resumeIfHeld(entry);
      return;
    }
    if (state == 'transient' || state == 'local') {
      _startOwner = null;
      if (engine._resumeAfterInterruption == entry) return;
      // An ordinary transient loss while preparing an inaudible source must
      // not turn into an unsolicited play later. Voice input can hold a start.
      if (!engine.localPlayRequested ||
          (state == 'transient' &&
              (!engine._player.playing ||
                  engine._player.processingState != ProcessingState.ready))) {
        _stop();
        return;
      }
      engine._resumeAfterInterruption = entry;
      unawaited(engine._setPlaying(false));
      return;
    }
    if (state != 'ready' && state != 'duck') {
      // Permanent loss, denied focus and unplugging all cancel auto-resume.
      _stop();
      return;
    }

    final player = engine._player;
    final duck = state == 'duck';
    if (duck != (_unduckedVolume != null)) {
      final volume = _unduckedVolume ?? player.volume;
      _unduckedVolume = duck ? volume : null;
      try {
        await player.setVolume(duck ? volume * .20 : volume);
      } on Exception {
        if (_id == id && _sequence == sequence) _stop();
        return;
      }
      if (_id != id || _sequence != sequence) return;
    }
    final owner = _startOwner;
    _startOwner = null;
    if (owner != null) {
      if (engine._valid(owner) &&
          engine.localPlayRequested &&
          !engine.externalPlayback) {
        engine._startAudio(owner);
      } else {
        release();
      }
    } else {
      _resumeIfHeld(entry);
    }
  }

  void _resumeIfHeld(_QueueEntry entry) {
    if (engine._resumeAfterInterruption == entry &&
        engine._playingEntry == entry &&
        !engine.localPlayRequested &&
        !engine._finished &&
        !engine.externalPlayback) {
      unawaited(engine.resumeLocal());
    }
  }

  void release() {
    final id = _id;
    if (id == null) return;
    _id = _startOwner = null;
    _sequence = 0;
    ++_activation;
    unawaited(_release(id));
  }

  Future<void> _release(int id) async {
    try {
      await _channel.invokeMethod<void>('release', {'id': id});
    } on Exception {
      // The engine can already be detached. The plugin also cleans up there.
    }
  }

  void dispose() {
    release();
    _channel.setMethodCallHandler(null);
  }
}
