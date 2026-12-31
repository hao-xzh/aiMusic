import 'dart:async';
import 'dart:convert';
import 'dart:developer' show Timeline;
import 'dart:io';
import 'dart:isolate';
import 'dart:math' as math;

import 'package:audio_service/audio_service.dart';
import 'package:audio_session/audio_session.dart';
import 'package:crypto/crypto.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:just_audio/just_audio.dart';
import 'package:just_audio_platform_interface/just_audio_platform_interface.dart'
    as ja;
import 'package:just_audio_platform_interface/method_channel_just_audio.dart'
    as ja;
import 'package:path/path.dart' as path;
import 'package:path_provider/path_provider.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:xml/xml.dart';

import 'bridge.dart';
import 'core.dart';
import 'music_taste.dart';
import 'music_selection.dart';
import 'music_taste_rules.dart';

part 'engine/lyric_alignment.dart';
part 'engine/media.dart';
part 'engine/audio_focus.dart';
part 'engine/normal_seamless.dart';
part 'engine/mac_seamless.dart';
part 'engine/queue_seamless.dart';
part 'engine/mac_pcm.dart';
part 'engine/normal_transition.dart';
part 'engine/mixtape.dart';
part 'engine/mixtape_layers.dart';
part 'engine/recommendations.dart';
part 'engine/home_discovery.dart';
part 'engine/preferred_recordings.dart';
part 'engine/continuation.dart';

// Audio backends are independent of phone, tablet and desktop layout.
final _darwinQueue = Platform.isMacOS || Platform.isIOS;
final _guardNativeQueue = _darwinQueue || Platform.isWindows;
// Mac commits the bridge to its PCM output. Other local players retain
// their current native source and arm its end only after the bridge is ready.
final _usesQueueCut = isMobilePlatform || Platform.isWindows;

abstract class PlaybackEngine extends Pipo {
  MusicTaste get musicTaste;

  @override
  Json get recommendationContext => _recommendations.context();

  @override
  List<Track> rankEligibleTracks(List<Track> tracks) =>
      _recommendations.rank(tracks, eligible: true);

  @override
  bool allowsRecommendation(
    Track track, {
    Iterable<String> requestedArtists = const [],
    bool specificallyRequested = false,
  }) =>
      specificallyRequested ||
      _recommendations.accepts(track, requestedArtists);

  final _player = _SessionPlayer();
  final _sessionClock = ValueNotifier<int>(0);
  final _lyricRecordings = Expando<_LocalLyricRecording>();
  int _lyricClockRevision = 0;
  final _entries = <_QueueEntry>[];
  final _entryPositions = <_QueueEntry, int>{};
  final _writtenQueueRevisions = <String, int>{};
  ({String key, String position})? _lastSavedPosition;
  List<Track>? _queueSnapshot;
  final _listeners = <StreamSubscription<dynamic>>[];
  final _random = math.Random();
  late final _recommendations = _Recommendations(this);
  late final _takes = _MixtapeTakes(this);
  late final _PlaybackCache _cache;
  late final SharedPreferences _preferences;
  AudioSession? _session;
  _AndroidMusicFocus? _androidFocus;
  final _voiceCaptures = <Object, bool>{};
  Future<void> _sessionUpdate = Future.value();
  bool _iosInterrupted = false;
  _PipoAudioHandler? _media;
  ({
    SequenceState sequence,
    PlaybackEvent event,
    _Segment segment,
    int seek,
    int queueRevision,
    String? mode,
    int duration,
  })?
  _androidSequence;
  _QueueEntry? _playingEntry;
  _Segment? _activeSegment;
  Timer? _idleCheck;
  Timer? _endCheck;
  Object? _checkingFailedSource;
  int? _retriedEntry;
  bool _initializingSource = false;
  bool _ready = false;
  bool _disposed = false;
  bool _mixing = false;
  bool _intentToPlay = false;
  bool _finished = false;
  int? _failedPosition;
  ({int owner, _QueueEntry entry, bool manual, Object token})? _advanceToken;
  _QueueEntry? _resumeAfterInterruption;
  bool _started = false;
  bool _staging = false;
  bool? _concurrent;
  bool? _seamless;
  bool? _dolbyAtmos;
  String? _mode;
  _QueuePlan? _plan;
  _QueuePlan? _pausedRadioPlan;
  @override
  String get playbackMode =>
      externalPlayback ? super.playbackMode : _plan?.mode ?? super.playbackMode;
  String? _renderRequest;
  _NormalTransition? _normalTransition;
  _PcmSession? _pcm;
  _Segment? _streamNext;
  _DarwinStreamClock? _streamClock;
  _MacBufferWait? _macBufferWait;
  _Segment? _macPreload;
  int _generation = 0;
  int _timelineRevision = 0;
  int? _committedRevision;
  int _nextToken = 0;
  int _selection = 0;
  Completer<void>? _pendingSelection;
  int _seekRevision = 0;
  ({int revision, int target, int lyricPosition})? _pendingMacSeek;
  ({PlaybackEvent anchor, int position})? _unconfirmedLyricSeek;
  Timer? _lyricSeekTimeout;
  int? _failedStageToken;
  int _queueRevision = DateTime.now().microsecondsSinceEpoch;
  String _playbackAccount = 'local';
  int _duration = 0;
  int _entryStartPosition = 0;
  int _lastPosition = 0;
  int _heardMs = 0;
  DateTime? _lastObservation;
  Future<void> _platformTail = Future<void>.value();
  Future<void> _saveTail = Future<void>.value();
  Future<void>? _continuation;
  DateTime? _radioRetryAfter;
  Timer? _tasteRefill;
  Future<void>? _stageTask;
  bool _stageAgain = false;
  List<_Segment> _segments = [];

  void didStart(Track track);
  void recordRecommendation(String event);

  String? uncachedPlaybackIssue(Track track) => null;

  void onManualSkip(Track track, double completion) {}

  void onPlaybackOverride() {}

  void onQueueRevision(int revision) {}

  @override
  bool get externalPlayback => false;

  @override
  bool get playingDolby =>
      !externalPlayback &&
      _activeSegment?.entry == _playingEntry &&
      _activeSegment?.bridge == null &&
      _activeSegment?.input.dolby == true;

  void publishExternalPlayback({bool queueChanged = true}) {
    if (externalPlayback) _androidFocus?.release();
    if (queueChanged) _media?.publishQueue();
    _media?.publish();
  }

  @override
  List<Track> get queue => _localQueue;
  @override
  Object? queueItemIdentity(int index) =>
      index < 0 ? null : _entries.elementAtOrNull(index)?.token;
  List<Track> get _localQueue =>
      _queueSnapshot ??= List.unmodifiable(_entries.map((e) => e.track));
  @override
  int get index => _localIndex;
  int get _localIndex => _entryPositions[_playingEntry] ?? -1;
  @override
  Track? get current => _playingEntry?.track;
  @override
  Track? get nextArtworkTrack {
    final next = _nextEntry();
    return next == _playingEntry ? null : next?.track;
  }

  bool get localPlayRequested => _intentToPlay && !_finished;
  @override
  bool get playing =>
      localPlayRequested &&
      (_pcm != null
          ? _pcm!.playing
          : _player.playing &&
                (!_guardNativeQueue ||
                    _player.processingState != ProcessingState.idle));
  @override
  bool get loading =>
      _initializingSource ||
      _androidFocus?.starting == true ||
      _idleCheck != null ||
      (_pcm == null &&
          _intentToPlay &&
          _player.processingState == ProcessingState.buffering);
  @override
  ValueNotifier<int> get clock => _sessionClock;
  @override
  int get positionMs => _sessionClock.value;
  @override
  int get durationMs => _duration;

  @override
  int get lyricClockRevision => _lyricClockRevision;

  @override
  bool get lyricSeekPending =>
      Platform.isMacOS &&
      !externalPlayback &&
      (_pendingMacSeek != null || _optimisticSeekPosition != null);

  @override
  LyricRecording? get lyricRecording {
    final segment = _activeSegment;
    if (!isDesktop ||
        externalPlayback ||
        _disposed ||
        _initializingSource ||
        segment == null ||
        segment.entry != _playingEntry) {
      return null;
    }
    // The rendered handoff and the following clip share the same recording
    // and lyric document selection.
    return _lyricRecordings[segment.input] ??= _LocalLyricRecording(
      segment,
      _cache,
      _playbackAccount,
    );
  }

  @override
  int? get localLyricPositionMs {
    final frozen = _pendingMacSeek?.lyricPosition ?? _optimisticSeekPosition;
    if (frozen != null && !externalPlayback && !_disposed) {
      return frozen;
    }
    final segment = _activeSegment;
    final pcm = _pcm;
    if (pcm != null &&
        !externalPlayback &&
        !_initializingSource &&
        !_disposed &&
        segment?.entry == _playingEntry &&
        !_finished) {
      return pcm.position;
    }
    if (externalPlayback ||
        _disposed ||
        _initializingSource ||
        _finished ||
        segment == null ||
        segment.entry != _playingEntry ||
        !_intentToPlay ||
        !_player.playing ||
        _player.processingState != ProcessingState.ready ||
        !identical(_player.sequenceState.currentSource?.tag, segment)) {
      return null;
    }
    if (_darwinQueue && !_mixing && _streamClock?.segment != segment) {
      return positionMs;
    }
    final position = _darwinQueue
        ? _streamClock?.position ?? _player.lyricPosition
        : _player.position;
    return segment.sourcePosition(position.inMilliseconds);
  }

  int? get _optimisticSeekPosition {
    final seek = _unconfirmedLyricSeek;
    // Some backends can complete without replacing the event. Bound the
    // post-completion grace period so a lost notification cannot freeze time.
    return seek != null &&
            _lyricSeekTimeout?.isActive == true &&
            identical(_player.playbackEvent, seek.anchor)
        ? seek.position
        : null;
  }

  Future<void> initEngine() async {
    if (_ready) return;
    if (_darwinQueue) {
      if (ja.JustAudioPlatform.instance is! _DarwinAudioPlatform) {
        ja.JustAudioPlatform.instance = _DarwinAudioPlatform();
      }
      if (Platform.isIOS) {
        _DarwinAudioPlatform.channel.setMethodCallHandler(_onIosQueueMessage);
      }
    } else if (_usesQueueCut &&
        ja.JustAudioPlatform.instance is! _QueueAudioPlatform) {
      ja.JustAudioPlatform.instance = _QueueAudioPlatform();
    }
    _preferences = await SharedPreferences.getInstance();
    _cache = _PlaybackCache(await getTemporaryDirectory());
    await _cache.open();
    _playbackAccount = _playbackOwner(accounts);
    await _cache.selectAccount(_playbackAccount);
    _recommendations.load(_preferences);
    _session = await AudioSession.instance;
    if (Platform.isAndroid) {
      await _session!.configure(const AudioSessionConfiguration.music());
      _androidFocus = _AndroidMusicFocus(this);
    }
    _media = await AudioService.init(
      builder: () => _PipoAudioHandler(this),
      config: const AudioServiceConfig(
        androidNotificationChannelId: 'app.pipo.playback',
        androidNotificationChannelName: 'Pipo',
        androidNotificationIcon: 'drawable/pipo_vinyl_notification',
        notificationColor: DesktopPalette.gold,
        artDownscaleWidth: 512,
        artDownscaleHeight: 512,
      ),
    );
    _listeners.addAll([
      _player.positionStream.listen((_) => _onPlayerEvent()),
      _player.playerStateStream.listen((_) => _onPlayerEvent(publish: true)),
      _player.sequenceStateStream.listen(
        (sequence) => _onPlayerEvent(publish: true, sequenceUpdate: sequence),
      ),
      _player.durationStream.listen((_) => _onPlayerEvent(publish: true)),
      _player.errorStream.listen(_onPlayerError),
      if (Platform.isMacOS)
        _player.bufferedPositionStream.listen(_onMacBufferProgress),
      if (!Platform.isAndroid) ...[
        _session!.becomingNoisyEventStream.listen((_) {
          _resumeAfterInterruption = null;
          _advanceToken = null;
          if (!externalPlayback && localPlayRequested) {
            unawaited(_setPlaying(false));
          }
        }),
        _session!.interruptionEventStream.listen(_onInterruption),
      ],
    ]);
    _ready = true;
    addListener(_preferencesChanged);
    _preferencesChanged();
    _restorePlayback();
    _publish(queueChanged: true);
  }

  String get _queueKey =>
      'pipo.playback.${_accountStorageKey(_playbackAccount)}';

  void _restorePlayback() {
    if (_entries.isNotEmpty) return;
    final key = _queueKey;
    final snapshot = _readEngineJson(_preferences.getString('$key.queue'));
    final revision = snapshot['revision'];
    final modern = revision is int && snapshot['tracks'] is List;
    final position = _readEngineJson(_preferences.getString('$key.position'));
    var legacy = modern
        ? <String, dynamic>{}
        : _readEngineJson(_preferences.getString(key));
    if (!modern && legacy.isEmpty && _playbackAccount == 'local') {
      final previous = _readEngineJson(_preferences.getString('pipo.playback'));
      final tracks = previous['queue'];
      if (tracks is List &&
          tracks.every(
            (track) => track is Json && track['provider'] == 'local',
          )) {
        legacy = previous;
      }
    }
    final saved = modern
        ? (position['revision'] == revision ? position : <String, dynamic>{})
        : legacy;
    final savedTracks = modern ? snapshot['tracks'] : legacy['queue'];
    if (savedTracks is List) {
      final restored = savedTracks
          .whereType<Map<String, dynamic>>()
          .map(Track.fromJson)
          .toList();
      final indices = <int>[
        for (final (index, track) in restored.indexed)
          if (supportsMusicSource(track.provider)) index,
      ];
      final automatic = snapshot['automatic'];
      final order = snapshot['shuffleOrder'];
      final homeGroups = snapshot['homeGroups'];
      final autoIndices = automatic is List
          ? automatic.whereType<int>().toSet()
          : const <int>{};
      _entries.addAll(
        indices.map((index) {
          final group = homeGroups is Map ? homeGroups['$index'] : null;
          final entry = _newEntry(
            restored[index],
            automatic: autoIndices.contains(index),
            homeGroup: group is int ? group : null,
          );
          if (isDesktop && order is List && order.length == restored.length) {
            final rank = order[index];
            if (rank is int && rank >= 0) entry.shuffleOrder = rank;
          }
          return entry;
        }),
      );
      // A filtered queue needs its own revision so the next save writes the
      // playable tracks and the corresponding positions together.
      if (modern && indices.length == restored.length) {
        _queueDataChanged(revision: revision);
        _writtenQueueRevisions[key] = revision;
      } else {
        _queueDataChanged();
      }
      if (indices.isNotEmpty) {
        final savedIndex = _integer(
          saved['index'],
        ).clamp(0, restored.length - 1);
        final following = indices.indexWhere((index) => index >= savedIndex);
        final at = following < 0 ? indices.length - 1 : following;
        _mixing = saved['mix'] == true;
        _playingEntry = _entries[at];
        if (!_mixing && modern) {
          _setQueuePlan(_QueuePlan.restore(snapshot['plan']));
          _pausedRadioPlan = _QueuePlan.restore(snapshot['pausedRadioPlan']);
          _filterUpcoming();
        }
        _duration = _playingEntry?.track.durationMs ?? 0;
        _setPosition(
          indices[at] == savedIndex ? _integer(saved['positionMs']) : 0,
        );
      }
    }
  }

  Future<void> resetPlaybackForAccount() async {
    if (!_ready || _disposed) return;
    final account = _playbackOwner(accounts);
    if (account == _playbackAccount) return;
    _cancelPlaybackChecks();
    _persistPlayback();
    _pendingMacSeek = null;
    _unconfirmedLyricSeek = null;
    final owner = ++_generation;
    ++_timelineRevision;
    _cancelRender();
    _continuation = null;
    _advanceToken = null;
    _playingEntry = null;
    _entries.clear();
    _setQueuePlan(null);
    _queueDataChanged();
    _mixing = false;
    _finished = false;
    _intentToPlay = false;
    _initializingSource = false;
    _resumeAfterInterruption = null;
    _started = false;
    _lastObservation = null;
    _heardMs = 0;
    _duration = 0;
    _entryStartPosition = 0;
    _setPosition(0);
    _playbackAccount = account;
    final cache = _cache.selectAccount(account);
    _publish(queueChanged: true);
    await _withPlatform(() async {
      if (_valid(owner)) await _stopPlatform();
    });
    await cache;
    await _saveTail;
    if (!_valid(owner)) return;
    _restorePlayback();
    _publish(queueChanged: true);
  }

  void _preferencesChanged() {
    if (!_ready || _disposed) return;
    final concurrent = pref('allowConcurrentPlayback', false);
    if (_concurrent != concurrent) {
      _concurrent = concurrent;
      if (Platform.isAndroid) {
        unawaited(_androidFocus?.configure());
      } else if (Platform.isIOS) {
        unawaited(_restoreMusicSession());
      } else {
        unawaited(_session!.configure(_musicConfiguration(concurrent)));
      }
    }
    final seamless = pref('smartSeamlessPlayback', true);
    final dolbyAtmos = pref('dolbyAtmos', false);
    final qualityChanged = _dolbyAtmos != null && _dolbyAtmos != dolbyAtmos;
    _dolbyAtmos = dolbyAtmos;
    final mode = _plan?.mode ?? super.playbackMode;
    if (_mode != mode || _seamless != seamless || qualityChanged) {
      final modeChanged = _mode != mode;
      final publishMode =
          modeChanged &&
          _mode != null &&
          !externalPlayback &&
          _plan == null &&
          _pausedRadioPlan == null;
      if (modeChanged) {
        _continuation = null;
        _radioRetryAfter = null;
        _advanceToken = null;
      }
      final shuffle = _mode != null && mode == 'ShufflePlay' && _mode != mode;
      final restore = isDesktop && modeChanged && _mode == 'ShufflePlay';
      _seamless = seamless;
      _mode = mode;
      if ((shuffle || restore) && _localIndex >= 0 && !_mixing) {
        _orderUpcoming(_localIndex + 1, restore: restore);
        _queueDataChanged();
        if (!externalPlayback) _media?.publishQueue();
        _persistPlayback();
      }
      // A paused queue has no upcoming position event to refresh system controls.
      if (publishMode) _media?.publish();
      _invalidateStage(qualityChanged: qualityChanged);
      if (modeChanged && mode == 'AiRadio' && _started && _intentToPlay) {
        unawaited(_extendRadio());
      }
    }
    final cacheMb = pref('cacheMaxMb', 0);
    if (_cache.maxMb != cacheMb) {
      _cache.maxMb = cacheMb;
      _trimCache();
    }
  }

  void _orderUpcoming(int from, {bool restore = false}) {
    if (restore) {
      // Restore only slots that were shuffled. Explicit inserts and drag
      // targets keep their positions, even for duplicate recordings.
      final slots = [
        for (var i = from; i < _entries.length; i++)
          if (_entries[i].shuffleOrder != null) i,
      ];
      final ordered = slots.map((i) => _entries[i]).toList()
        ..sort((a, b) => a.shuffleOrder!.compareTo(b.shuffleOrder!));
      for (final (i, slot) in slots.indexed) {
        _entries[slot] = ordered[i];
      }
      for (final entry in _entries) {
        entry.shuffleOrder = null;
      }
      return;
    }
    final tail = _entries.sublist(from);
    if (isDesktop) {
      for (final (i, entry) in tail.indexed) {
        entry.shuffleOrder = i;
      }
    }
    tail.shuffle(_random);
    if (isDesktop &&
        tail.length > 1 &&
        tail.indexed.every((e) => e.$1 == e.$2.shuffleOrder)) {
      tail.add(tail.removeAt(0));
    }
    _entries.replaceRange(from, _entries.length, tail);
  }

  @override
  Future<void> voiceCaptureChanged(
    Object token, {
    required bool active,
    required bool live,
  }) async {
    if (_disposed || !isMobilePlatform) return;
    if (active) {
      if (_voiceCaptures.containsKey(token)) return;
      _voiceCaptures[token] = live;
    } else if (_voiceCaptures.remove(token) == null) {
      return;
    }
    if (Platform.isAndroid) {
      if (live) await _androidFocus?.configure();
    } else if (active) {
      // Do not let a settings write overtake the recorder's category change.
      await _sessionUpdate;
    } else if (_voiceCaptures.isEmpty) {
      await _restoreMusicSession(reactivate: true, releaseIdle: live);
    }
  }

  void _onInterruption(AudioInterruptionEvent event) {
    if (Platform.isIOS) _iosInterrupted = event.begin;
    if (event.begin) {
      if (externalPlayback || !localPlayRequested) return;
      // On iOS the begin event is unknown. Only the end event carries
      // AVAudioSession's shouldResume decision.
      _resumeAfterInterruption =
          Platform.isIOS || event.type != AudioInterruptionType.unknown
          ? _playingEntry
          : null;
      unawaited(_setPlaying(false));
      return;
    }
    final interrupted = _resumeAfterInterruption;
    _resumeAfterInterruption = null;
    if (interrupted != null &&
        interrupted == _playingEntry &&
        !_finished &&
        !externalPlayback &&
        (event.type == AudioInterruptionType.pause ||
            (!Platform.isIOS && event.type == AudioInterruptionType.duck))) {
      unawaited(resumeLocal());
    }
  }

  _QueueEntry _newEntry(
    Track track, {
    bool automatic = false,
    int? homeGroup,
  }) => _QueueEntry(
    ++_nextToken,
    track,
    automatic: automatic,
    homeGroup: homeGroup,
  );

  void _queueDataChanged({int? revision}) {
    _continuation = null;
    _queueSnapshot = null;
    _queueRevision =
        revision ??
        math.max(_queueRevision + 1, DateTime.now().microsecondsSinceEpoch);
    _entryPositions
      ..clear()
      ..addEntries(
        _entries.indexed.map((entry) => MapEntry(entry.$2, entry.$1)),
      );
    onQueueRevision(_queueRevision);
  }

  @override
  Future<void> play(List<Track> tracks, {int start = 0}) =>
      _replaceQueue(tracks, start: start, mix: false);

  @override
  Future<void> playHome(List<Track> tracks) {
    if (!isDesktop || externalPlayback) return play(tracks);
    final plan = _QueuePlan('AiRadio', home: true);
    return _replaceQueue(
      tracks
          .where((t) => t == tracks.first || plan.allows(this, t))
          .take(_Recommendations._homeSize)
          .toList(),
      start: 0,
      mix: false,
      plan: plan,
      requestedKeys: {if (tracks.isNotEmpty) tracks.first.key},
    );
  }

  @override
  Future<bool> playAssistantQueue(
    List<Track> tracks, {
    required String continuation,
    required Json goal,
    Set<String> requestedKeys = const {},
    bool preserveCurrent = false,
  }) async {
    if (externalPlayback ||
        tracks.isEmpty ||
        tracks.any((track) => !supportsMusicSource(track.provider))) {
      return false;
    }
    final mode = switch (continuation) {
      'same_intent' => 'AiRadio',
      'single_loop' => 'SingleLoop',
      'disabled' => 'OrderOnce',
      _ => null,
    };
    if (mode == null) return false;
    final plan = _QueuePlan(mode, goal: goal);
    if (preserveCurrent && _localIndex >= 0) {
      _advanceToken = null;
      _mixing = false;
      _setQueuePlan(plan);
      _entries.replaceRange(
        _localIndex + 1,
        _entries.length,
        tracks.map(
          (track) => _newEntry(
            _withoutMixtape(track),
            automatic: !requestedKeys.contains(track.key),
          ),
        ),
      );
      _queueChanged();
      if (_intentToPlay) unawaited(_extendRadio());
      return true;
    }
    return _replaceQueue(
      tracks,
      start: 0,
      mix: false,
      plan: plan,
      requestedKeys: requestedKeys,
      unavailable: _UnavailableRun(),
    );
  }

  Future<bool> _replaceQueue(
    List<Track> tracks, {
    required int start,
    required bool mix,
    bool confirmed = false,
    _QueuePlan? plan,
    Set<String> requestedKeys = const {},
    _UnavailableRun? unavailable,
  }) async {
    if (tracks.isEmpty) return false;
    final taste = tasteRevision;
    final requested = start.clamp(0, tracks.length - 1);
    if (!supportsMusicSource(tracks[requested].provider)) return false;
    final selection = ++_selection;
    final song = tracks[requested];
    // A protected login can leave its catalogue available offline. Never
    // replace a working queue with a song we already know cannot resolve.
    if (uncachedPlaybackIssue(song) case final message?) {
      final owner = _generation;
      final revision = _queueRevision;
      final check = _pendingSelection = Completer<void>();
      try {
        final hit = await _cache.lookup(song, account: _playbackAccount);
        if (_pendingSelection != check ||
            !_valid(owner) ||
            revision != _queueRevision ||
            selection != _selection ||
            (plan != null && taste != tasteRevision) ||
            externalPlayback) {
          return false;
        }
        if (hit == null && uncachedPlaybackIssue(song) != null) {
          reportPlayback(message);
          return false;
        }
      } finally {
        if (_pendingSelection == check) _pendingSelection = null;
        check.complete();
      }
    }
    final target = tracks
        .take(requested)
        .where((track) => supportsMusicSource(track.provider))
        .length;
    _recordListening();
    _mixing = mix;
    _setQueuePlan(plan);
    _entries
      ..clear()
      ..addAll(
        tracks
            .where((track) => supportsMusicSource(track.provider))
            .map(
              (track) => _newEntry(
                confirmed ? track : _withoutMixtape(track),
                automatic: plan != null && !requestedKeys.contains(track.key),
                homeGroup: plan?.home == true
                    ? _recommendations.homeGroup(track)
                    : null,
              ),
            ),
      );
    final initial = _entries[target];
    if (!mix && _mode == 'ShufflePlay') {
      if (isDesktop) {
        _orderUpcoming(target + 1);
      } else {
        _entries
          ..removeAt(target)
          ..shuffle(_random)
          ..insert(0, initial);
      }
    }
    _queueDataChanged();
    await _load(
      initial,
      autoplay: true,
      queueChanged: true,
      requireTake: confirmed,
      unavailable: unavailable,
    );
    // A denied first choice may have been replaced within this request.
    // A manual jump, even to the same queue slot, has its own generation.
    final applied = unavailable == null
        ? _playingEntry == initial
        : localPlayRequested &&
              !externalPlayback &&
              unavailable.loaded ==
                  (owner: _generation, token: _playingEntry?.token);
    return !_disposed &&
        !_finished &&
        applied &&
        identical(plan, _plan) &&
        selection == _selection;
  }

  @override
  Future<void> jump(int index) async {
    if (index < 0 || index >= _entries.length) return;
    onPlaybackOverride();
    _recordListening();
    await _load(_entries[index], autoplay: true);
  }

  @override
  Future<void> toggle() async {
    if (localPlayRequested) {
      await pauseLocal();
    } else if (_playingEntry != null) {
      await resumeLocal();
    } else if (_entries.isNotEmpty) {
      await jump(0);
    }
  }

  @override
  Future<void> next() => _advance(manual: true);

  Future<void> pauseLocal() async {
    onPlaybackOverride();
    _resumeAfterInterruption = null;
    _androidFocus?.release();
    if (externalPlayback && _initializingSource) {
      // The room owns controls now. Retain the selected item and position
      // for exit, but retire any pending local preparation before it can play.
      final owner = ++_generation;
      ++_timelineRevision;
      _advanceToken = null;
      _intentToPlay = false;
      _initializingSource = false;
      _cancelPlaybackChecks();
      await _withPlatform(() async {
        if (_valid(owner)) await _stopPlatform();
      });
      if (_valid(owner)) _persistPlayback();
      return;
    }
    await _setPlaying(false);
  }

  Future<void> resumeLocal() async {
    _resumeAfterInterruption = null;
    if (localPlayRequested || externalPlayback) return;
    final entry = _playingEntry;
    if (entry == null) return;
    if (_initializingSource || (!_finished && _activeSegment != null)) {
      await _setPlaying(true);
    } else {
      await _load(
        entry,
        autoplay: true,
        position: _finished ? _failedPosition ?? 0 : positionMs,
      );
    }
  }

  @override
  Future<void> previous() async {
    if (_playingEntry == null) return;
    if (positionMs - _entryStartPosition >= 3000 || index <= 0) {
      await seek(0);
    } else {
      await jump(index - 1);
    }
  }

  bool get _playingTrial =>
      _activeSegment?.entry == _playingEntry &&
      _activeSegment?.input.trial == true;

  _QueueEntry? _nextEntry({
    bool manual = false,
    Set<int>? seen,
    bool afterRefill = false,
  }) {
    final at = _localIndex;
    if (at < 0) return null;
    if (_mode == 'SingleLoop' && !_mixing && !manual && !_playingTrial) {
      return _playingEntry;
    }
    for (var i = at + 1; i < _entries.length; i++) {
      if (seen?.contains(_entries[i].token) != true) return _entries[i];
    }
    if (!manual && _playingTrial && _entries.length == 1) return null;
    // Let an assistant queue try its original intent at the tail before
    // falling back to songs already in the queue.
    final radioPlan = _mode == 'AiRadio' && _plan?.home == false ? _plan : null;
    if (!_mixing &&
        (_mode == 'PlaylistLoop' ||
            _mode == 'ShufflePlay' ||
            (_mode == 'AiRadio' &&
                (afterRefill || !manual && radioPlan == null)))) {
      // Reordering during resolution can put a rejected entry before a
      // playable one. Visit only the remaining prefix on wraparound.
      for (var i = 0; i <= at; i++) {
        final item = _entries[i];
        if (seen?.contains(item.token) == true) continue;
        if (radioPlan != null &&
            (manual && item == _playingEntry ||
                item.automatic && !radioPlan.allows(this, item.track))) {
          continue;
        }
        return item;
      }
    }
    return null;
  }

  Future<void> _advance({
    required bool manual,
    _UnavailableRun? unavailable,
    _Segment? completed,
    _QueueEntry? failedPreload,
  }) async {
    final entry = _playingEntry;
    if (externalPlayback || entry == null) return;
    final owner = _generation;
    final pending = _advanceToken;
    if (!manual && (!localPlayRequested || _pendingMacSeek != null)) return;
    if (manual && _resumeAfterInterruption != null) {
      _resumeAfterInterruption = null;
      _androidFocus?.release();
    }
    if (pending != null &&
        pending.owner == owner &&
        pending.entry == entry &&
        (!manual || pending.manual)) {
      return;
    }
    final advance = (
      owner: owner,
      entry: entry,
      manual: manual,
      token: Object(),
    );
    _advanceToken = advance;
    bool current() =>
        _valid(owner) &&
        !externalPlayback &&
        _advanceToken == advance &&
        _playingEntry == entry &&
        (manual || localPlayRequested);
    try {
      // A manual selection waiting for its offline file takes precedence.
      // On a miss the original queue may still need to finish advancing.
      while (!manual && _pendingSelection != null) {
        await _pendingSelection!.future;
        if (!current()) return;
      }
      if (Platform.isIOS && completed != null) {
        if (_activeSegment != completed ||
            _player.processingState != ProcessingState.completed) {
          return;
        }
        // An exhausted bridge is followed by the original audio for the
        // same recording. Respect a pending user selection before resuming it.
        if (completed.bridge != null || completed.end != null) {
          final at = _segments.indexOf(completed);
          final tail = at < 0 ? null : _segments.elementAtOrNull(at + 1);
          if (tail != null && tail.entry == entry && tail.bridge == null) {
            await _load(
              entry,
              autoplay: true,
              position: tail.start,
              preserveListen: true,
            );
            return;
          }
        }
      }
      // A preview or denied item must not repeat itself in SingleLoop. Keep
      // automatic handoffs separate from negative manual-skip feedback.
      final trial = !manual && _playingTrial;
      final run = unavailable ?? (trial ? _UnavailableRun() : null);
      run?.seen.add(entry.token);
      var next = _nextEntry(
        manual: manual || unavailable != null,
        seen: run?.seen,
        afterRefill: run?.extendedRadio == true,
      );
      if (next == null &&
          _mode == 'AiRadio' &&
          !_mixing &&
          run?.extendedRadio != true) {
        run?.extendedRadio = true;
        await _extendRadio(force: manual || run != null);
        if (!current()) return;
        while (!manual && _pendingSelection != null) {
          await _pendingSelection!.future;
          if (!current()) return;
        }
        next = _nextEntry(
          manual: manual || unavailable != null,
          seen: run?.seen,
          afterRefill: true,
        );
      }
      if (next == null) {
        if (!manual) {
          _recordListening(completed: true);
          _started = false;
          _intentToPlay = false;
          _finished = true;
          if (run?.failure case final message?) reportPlayback(message);
          _publish();
          // just_audio keeps its position timer running after completion.
          // A replay or seek from this terminal state loads a new generation.
          if (Platform.isAndroid) {
            unawaited(
              _withPlatform(() async {
                if (_valid(owner) &&
                    _playingEntry == entry &&
                    _finished &&
                    !externalPlayback &&
                    _player.processingState == ProcessingState.completed) {
                  await _player.pause();
                }
              }),
            );
          }
        }
        return;
      }
      if (manual &&
          _duration > 0 &&
          _playingEntry != null &&
          // Skip correction may replace an automatic selection, never
          // an explicitly queued song from the user's playlist.
          (!isDesktop || (_mode == 'AiRadio' && next.automatic)) &&
          next != _playingEntry) {
        onManualSkip(
          _playingEntry!.track,
          (_heardMs / _duration).clamp(0.0, 1.0),
        );
      }
      _recordListening(completed: !manual, skipped: manual);
      await _load(
        next,
        autoplay: manual || _intentToPlay,
        unavailable: run,
        retryPreload: next == failedPreload,
      );
    } finally {
      if (_advanceToken == advance) _advanceToken = null;
    }
  }

  @override
  Future<void> seek(int milliseconds) async {
    final entry = _playingEntry;
    if (entry == null) return;
    onPlaybackOverride();
    _pendingSelection = null;
    final mac = Platform.isMacOS;
    final revision = ++_seekRevision;
    // A seek supersedes even a manual Next still waiting for radio tracks.
    _advanceToken = null;
    if (_normalTransition != null) _cancelRender();
    _cancelPlaybackChecks();
    final target = milliseconds.clamp(0, durationMs > 0 ? durationMs : 1 << 31);
    _lastObservation = null;
    if (mac) {
      _pendingMacSeek = (
        revision: revision,
        target: target,
        lyricPosition: localLyricPositionMs ?? positionMs,
      );
      _unconfirmedLyricSeek = null;
    }
    if (_initializingSource || _finished) {
      await _load(
        entry,
        autoplay: _intentToPlay,
        position: target,
        lyricSeekRevision: mac ? revision : null,
      );
      return;
    }
    final owner = _generation;
    bool currentSeek() =>
        _valid(owner) &&
        _playingEntry == entry &&
        revision == _seekRevision &&
        !externalPlayback;
    final pcm = _pcm;
    if (pcm != null) {
      await _seekPcm(pcm, entry, target, revision);
      return;
    }
    var reload = false;
    var applied = false;
    try {
      await _withPlatform(() async {
        if (!currentSeek()) return;
        final native = _player.sequenceState.currentSource?.tag;
        if (native is _Segment && native.entry != entry) {
          // The native queue crossed the boundary while Dart was staging.
          // Apply the seek to the song whose controls the user dragged.
          reload = true;
          return;
        }
        final at = _segments.indexWhere(
          (segment) => segment.entry == entry && segment.covers(target),
        );
        if (at < 0 ||
            _finished ||
            ((mac || isMobilePlatform) &&
                !_mixing &&
                _segments[at].bridge != null) ||
            (_guardNativeQueue &&
                _player.processingState == ProcessingState.idle)) {
          reload = true;
          return;
        }
        try {
          final cut = _activeSegment?.queueCut;
          if (cut != null && target >= cut - (isMobilePlatform ? 3000 : 1000)) {
            if (!isMobilePlatform ||
                _mixing ||
                at != 0 ||
                native is! _Segment ||
                cut - positionMs < 4000 ||
                !await _restoreBeforeTailSeek(native, owner)) {
              reload = true;
              return;
            }
            if (!currentSeek()) return;
          }
          if (Platform.isIOS) {
            // The plugin defers a seek on an unknown item until it becomes
            // ready. If that item fails, the pending seek never completes.
            final id = _segments[at].nativeSource;
            final ready =
                id != null &&
                await _DarwinAudioPlatform.channel.invokeMethod<bool>(
                      'canSeekSource',
                      {'id': id.player, 'source': id.source},
                    ) ==
                    true;
            if (!currentSeek()) return;
            if (!ready || _player.processingState == ProcessingState.idle) {
              reload = true;
              return;
            }
          }
          _player.resetHandoff();
          final before = _player.playbackEvent;
          final seeking = _player.seek(
            Duration(milliseconds: _segments[at].itemPosition(target)),
            index: at,
          );
          final optimistic = _player.playbackEvent;
          await seeking;
          // The method result can arrive before the replacement playback event.
          // Keep the old lyric position while just_audio still exposes its
          // own optimistic anchor.
          final pending = _pendingMacSeek;
          if (mac &&
              pending != null &&
              pending.revision == revision &&
              currentSeek() &&
              !identical(before, optimistic) &&
              identical(_player.playbackEvent, optimistic)) {
            _unconfirmedLyricSeek = (
              anchor: optimistic,
              position: pending.lyricPosition,
            );
            // A paused player may emit no further position tick.
            _lyricSeekTimeout = Timer(const Duration(milliseconds: 450), () {
              _lyricSeekTimeout = null;
              if (currentSeek() && _unconfirmedLyricSeek != null) {
                _onPlayerEvent(publish: true);
              }
            });
          }
          applied = true;
        } on Exception {
          // A displaced native item can also disappear during the seek.
          // The revision check below discards superseded failures.
          reload = true;
        }
      });
    } finally {
      if ((!reload || !currentSeek()) &&
          _pendingMacSeek?.revision == revision) {
        _pendingMacSeek = null;
      }
    }
    if (!currentSeek()) return;
    if (reload) {
      await _load(
        entry,
        autoplay: _intentToPlay,
        position: target,
        preserveListen: true,
        lyricSeekRevision: mac ? revision : null,
      );
      return;
    }
    if (applied && _unconfirmedLyricSeek == null) ++_lyricClockRevision;
    _onPlayerEvent(afterSeek: _darwinQueue && applied);
    if (!applied || !currentSeek()) return;
    if (!mac) _setPosition(target);
    if (!_mixing && _seamless == true) {
      _normalTransition?.nextCheck = 0;
      if (_normalTransition == null &&
          _activeSegment?.queueCut == null &&
          durationMs - target >= 7200) {
        _requestStage();
      }
    }
    if (_unconfirmedLyricSeek == null) {
      _publish();
      _persistPlayback();
    }
  }

  @override
  void enqueue(List<Track> tracks, {bool next = false}) {
    final supported = tracks
        .where((track) => supportsMusicSource(track.provider))
        .toList();
    if (supported.isEmpty) return;
    final start = next && index >= 0 ? index + 1 : _entries.length;
    _entries.insertAll(
      start,
      supported.map((track) => _newEntry(_withoutMixtape(track))),
    );
    _queueChanged();
  }

  @override
  void removeAt(int at) {
    if (at < 0 || at >= _entries.length) return;
    final removed = _entries[at];
    downrank(removed.track);
    final wasCurrent = removed == _playingEntry;
    if (wasCurrent) _recordListening();
    _entries.removeAt(at);
    _queueDataChanged();
    if (wasCurrent && _entries.isNotEmpty) {
      unawaited(
        _load(
          _entries[math.min(at, _entries.length - 1)],
          autoplay: _intentToPlay,
          queueChanged: true,
        ),
      );
    } else if (wasCurrent) {
      unawaited(_stopPlayback());
    } else {
      _queueChanged();
    }
  }

  @override
  void reorder(int oldIndex, int newIndex) {
    if (oldIndex < 0 || oldIndex >= _entries.length) return;
    final target = (oldIndex < newIndex ? newIndex - 1 : newIndex).clamp(
      0,
      _entries.length - 1,
    );
    if (oldIndex == target) return;
    _entries[oldIndex].automatic = false;
    _entries[oldIndex].shuffleOrder = null;
    _entries.insert(target, _entries.removeAt(oldIndex));
    _queueChanged();
  }

  @override
  void clearQueue() {
    _advanceToken = null;
    final active = _playingEntry;
    final removed = _entries
        .where((e) => e != active)
        .map((e) => e.track)
        .toList();
    _recommendations.downrank(removed);
    _entries.retainWhere((e) => e == active);
    if (_plan != null || _pausedRadioPlan != null || _mode == 'AiRadio') {
      _setQueuePlan(_QueuePlan('OrderOnce'));
    }
    _queueChanged(refill: false);
  }

  List<Track> rankHome(List<Track> candidates) =>
      _recommendations.rank(candidates);

  void downrank(Track track, {bool dismissed = false}) {
    _recommendations.downrank([track], dismissed: dismissed);
  }

  void undoDownrank(Track track) => _recommendations.undoDownrank(track);

  @override
  Future<Json> playSavedMixtape(Json args) => _playSavedMixtape(args);

  @override
  Future<Json> cacheStats() async {
    final stats = await _cache.stats();
    final native = await Bridge.call('audio_cache_stats');
    return {
      'count':
          _integer(stats['count']) +
          (native is Json ? _integer(native['count']) : 0),
      'totalBytes':
          _integer(stats['totalBytes']) +
          (native is Json ? _integer(native['totalBytes']) : 0),
      'maxBytes': _cache.limitBytes,
    };
  }

  @override
  Future<void> clearAudioCache() async {
    await _cache.clear(_cachePins);
    await Bridge.call('audio_cache_clear');
  }

  Future<void> trimAudioCache() {
    _cache.maxMb = pref('cacheMaxMb', 0);
    return _cache.trim(_cachePins);
  }

  void _queueChanged({bool refill = true}) {
    _queueDataChanged();
    _invalidateStage(queueEdit: true);
    _persistPlayback();
    _publish(queueChanged: true);
    if (refill && _started && _intentToPlay && !_finished) {
      unawaited(_extendRadio());
    }
  }

  Future<_MediaInput> _source(
    Track track, {
    bool cache = true,
    bool retryPreload = false,
    _Segment? prepared,
    _QueueEntry? entry,
    bool Function()? isCurrent,
  }) async {
    if (!supportsMusicSource(track.provider)) {
      throw StateError('当前音源暂不可用');
    }
    final account = _playbackAccount;
    final preferDolby =
        track.provider == 'netease' && pref('dolbyAtmos', false);
    if (cache && !(track.url.isNotEmpty && isTrialAudio(track.extra))) {
      final hit = await _cache.lookup(
        track,
        account: account,
        dolby: preferDolby,
      );
      if (hit != null) {
        return _MediaInput(
          track,
          Uri.file(hit.path),
          cacheFile: hit,
          account: account,
          dolby: preferDolby,
        );
      }
      // The next file can still be downloading when the current song ends.
      // Join the active writer instead of resolving the URL a second time.
      if (prepared != null &&
          prepared.input.account == account &&
          prepared.input.requestedDolby == preferDolby &&
          !prepared.input.trial &&
          prepared.input.cacheFile != null &&
          !_cache._pendingClear.contains(prepared.input.cacheFile!.path)) {
        final target = prepared.input.cacheFile!.path;
        if (Platform.isIOS &&
            !retryPreload &&
            prepared.bridge == null &&
            prepared.input.localPath == null) {
          final writer = _Segment._writerFor(target);
          if (writer != null &&
              !identical(writer, entry?.failedPreloadWriter?.target)) {
            return prepared.input;
          }
        }
        if (Platform.isMacOS &&
            prepared.audio is _PlaybackCachingSource &&
            (prepared.audio as _PlaybackCachingSource)._requested &&
            await File('$target.part').exists()) {
          return prepared.input;
        }
      }
    }
    void checkCurrent() {
      if (account != _playbackAccount || isCurrent?.call() == false) {
        throw StateError('播放请求已失效');
      }
    }

    checkCurrent();
    // Only the same queue occurrence can take over its pending prefetch.
    // Never retain a resolved URL or share a failed prefetch with a new play.
    final allowTrial = entry != null && !_mixing;
    Future<ResolvedAudio> resolveInput() async {
      if (entry == null || track.url.isNotEmpty) {
        return resolve(track, allowTrial: allowTrial);
      }
      final pending = entry.resolving;
      if (pending != null &&
          pending.account == account &&
          pending.dolby == preferDolby) {
        try {
          return await pending.result;
        } catch (_) {
          checkCurrent();
          if (_playingEntry != entry) rethrow;
        }
      }
      final result = resolve(track, allowTrial: allowTrial);
      entry.resolving = (account: account, dolby: preferDolby, result: result);
      try {
        return await result;
      } finally {
        if (identical(entry.resolving?.result, result)) entry.resolving = null;
      }
    }

    final media = await resolveInput();
    checkCurrent();
    final stream = media.url;
    final uri = isLocalPath(stream) ? Uri.file(stream) : Uri.tryParse(stream);
    if (uri == null || !{'file', 'https', 'http'}.contains(uri.scheme)) {
      throw StateError('这首歌暂无可播放音源。');
    }
    // Never give a preview the full recording's cache key or use it for a
    // rendered transition. Let the native source announce its actual end.
    final cacheTarget = cache && !media.trial
        ? _cache.target(
            track,
            uri,
            account: account,
            dolby: media.dolby,
            fileType: isMobilePlatform ? media.fileType : null,
          )
        : null;
    // The service may have returned a lossless file in place of Atmos.
    // Use an existing full file only after resolving the actual variant.
    final reuse =
        isDesktop &&
        cacheTarget != null &&
        media.dolby != preferDolby &&
        await _cache.complete(cacheTarget);
    // A new URL must not attach to the writer for the failed preload. Keep
    // the completed-file fast path, and leave the old writer's file alone.
    final failedWriter = Platform.isIOS
        ? entry?.failedPreloadWriter?.target
        : null;
    final writer = cacheTarget != null && (retryPreload || failedWriter != null)
        ? _Segment._writerFor(cacheTarget.path)
        : null;
    final bypassWriter =
        writer != null && (retryPreload || identical(writer, failedWriter));
    return _MediaInput(
      track,
      reuse ? Uri.file(cacheTarget.path) : uri,
      cacheFile: bypassWriter ? null : cacheTarget,
      account: account,
      dolby: media.dolby,
      requestedDolby: preferDolby,
      trial: media.trial,
    );
  }

  Future<void> _load(
    _QueueEntry entry, {
    required bool autoplay,
    int position = 0,
    bool queueChanged = false,
    bool preserveListen = false,
    bool requireTake = false,
    bool retryPreload = false,
    _MediaInput? retryFrom,
    int? lyricSeekRevision,
    bool streamFallback = false,
    _UnavailableRun? unavailable,
  }) async {
    _continuation = null;
    _advanceToken = null;
    if (autoplay || _playingEntry != entry) {
      if (_resumeAfterInterruption != null || _androidFocus?.starting == true) {
        _androidFocus?.release();
      }
      _resumeAfterInterruption = null;
    }
    _stageTask = null;
    final prepared = Platform.isIOS && !_mixing && entry != _playingEntry
        ? _segments
              .where((part) => part.entry == entry && part.bridge == null)
              .firstOrNull
        : _pcm?.next ?? _streamNext;
    _cancelPlaybackChecks();
    if (_guardNativeQueue) {
      if (_pendingMacSeek?.revision != lyricSeekRevision) {
        _pendingMacSeek = null;
      }
      _unconfirmedLyricSeek = null;
    }
    if (!preserveListen || _failedStageToken != entry.token) {
      _failedStageToken = null;
    }
    _retriedEntry = retryFrom == null ? null : entry.token;
    final owner = ++_generation;
    ++_lyricClockRevision;
    ++_timelineRevision;
    _cancelRender();
    _playingEntry = entry;
    _intentToPlay = autoplay;
    _finished = false;
    _failedPosition = null;
    _initializingSource = true;
    _started = preserveListen && _started;
    _lastObservation = null;
    if (!preserveListen) _heardMs = 0;
    _duration = entry.track.durationMs;
    _entryStartPosition = 0;
    _setPosition(position);
    reportPlayback(null);
    _publish(queueChanged: queueChanged);
    _MediaInput? attempted;
    try {
      final stopping = _withPlatform(() async {
        if (!_valid(owner)) return;
        await _stopPlatform();
      });
      Future<_MediaInput> resolveSource() => retryFrom == null
          ? _source(
              entry.track,
              entry: entry,
              isCurrent: () => _valid(owner),
              prepared: prepared?.entry == entry ? prepared : null,
              retryPreload: retryPreload,
            )
          : _resumeSource(retryFrom, entry, owner);
      final _MediaInput source;
      if (Platform.isIOS && retryFrom == null && !_mixing) {
        // File lookup and the provider request do not touch AVQueuePlayer.
        // Overlap them with teardown, but never attach before both settle.
        final results = await Future.wait<_MediaInput?>([
          stopping.then((_) => null),
          resolveSource(),
        ]);
        source = results.last!;
      } else {
        await stopping;
        if (!_valid(owner)) return;
        source = await resolveSource();
      }
      attempted = source;
      if (!_valid(owner)) return;
      final pairRevision = _timelineRevision;
      final selected = await _initialParts(
        entry,
        source,
        owner: owner,
        position: position,
        requireTake: requireTake,
      );
      if (!_valid(owner)) return;
      final parts = pairRevision == _timelineRevision
          ? selected
          : [_Segment(entry, source)];
      _segments = parts;
      final at = parts
          .indexWhere((part) => part.entry == entry && part.covers(position))
          .clamp(0, parts.length - 1);
      parts[at].pendingRun = unavailable;
      if (Platform.isMacOS &&
          !streamFallback &&
          !_mixing &&
          _seamless == true &&
          parts.length == 1 &&
          !source.trial &&
          !source.dolby &&
          source.localPath != null) {
        var opened = false;
        await _withPlatform(() async {
          if (_valid(owner)) {
            opened = await _openPcm(parts.first, owner, position);
          }
        });
        if (opened || !_valid(owner)) return;
      }
      // While initializing, queue edits and player events are already gated.
      // Let a newer generation stop a slow native load instead of queuing
      // that stop behind the very load it needs to interrupt.
      await _player.setAudioSources(
        parts.map((part) => part.audio).toList(),
        initialIndex: at,
        initialPosition: Duration(
          milliseconds: parts[at].itemPosition(position),
        ),
      );
      if (!_valid(owner)) return;
      _activeSegment = parts[at];
      // A newly selected iOS item must actually advance before AVQueuePlayer
      // can be handed its neighbour. Ready alone can still mean preroll.
      if (Platform.isIOS && !_mixing) parts[at].stageAfter = position;
      if (_intentToPlay && !externalPlayback) _playAudio(owner);
    } catch (error) {
      if (!_valid(owner)) return;
      if (error is SongUnavailable &&
          !_mixing &&
          localPlayRequested &&
          !externalPlayback &&
          _pendingMacSeek == null &&
          _playingEntry == entry) {
        // There is no native source to resume while a radio refill is
        // pending. Resume must start a new generation if the wait is cancelled.
        _initializingSource = false;
        final run = unavailable ?? _UnavailableRun();
        run.failure ??= error.message;
        await _advance(manual: false, unavailable: run);
        if (_valid(owner) &&
            _playingEntry == entry &&
            _advanceToken == null &&
            _activeSegment == null &&
            !_finished &&
            !externalPlayback) {
          _intentToPlay = false;
          _finished = true;
        }
        return;
      }
      if (attempted != null &&
          error is PlayerException &&
          (error.index == null ||
              _player.currentIndex == null ||
              error.index == _player.currentIndex) &&
          _mayRecover(entry, attempted)) {
        await _load(
          entry,
          autoplay: _intentToPlay,
          position: position,
          preserveListen: true,
          requireTake: requireTake,
          retryFrom: attempted,
          lyricSeekRevision: lyricSeekRevision,
          unavailable: unavailable,
        );
        return;
      }
      _intentToPlay = false;
      _finished = true;
      _failedPosition = position;
      _resumeAfterInterruption = null;
      await _withPlatform(() async {
        if (_valid(owner)) await _stopPlatform();
      });
      if (!_valid(owner)) return;
      reportPlayback(error is StateError ? error.message : '无法播放这首歌。');
    } finally {
      if (lyricSeekRevision != null &&
          _pendingMacSeek?.revision == lyricSeekRevision) {
        _pendingMacSeek = null;
      }
      if (_valid(owner)) {
        _initializingSource = false;
        _onPlayerEvent();
        if (unavailable != null &&
            _playingEntry == entry &&
            localPlayRequested &&
            !externalPlayback &&
            _activeSegment?.entry == entry) {
          unavailable.loaded = (owner: owner, token: entry.token);
        }
        _publish();
        _persistPlayback();
        _requestStage();
        _trimCache();
      }
    }
  }

  bool _valid(int owner) =>
      !_disposed &&
      owner == _generation &&
      _playbackOwner(accounts) == _playbackAccount;

  Future<void> _withPlatform(Future<void> Function() action) {
    final next = _platformTail.then((_) async {
      _staging = true;
      try {
        await action();
      } finally {
        _staging = false;
      }
    });
    _platformTail = next.then((_) {}, onError: (Object _, StackTrace _) {});
    return next;
  }

  void _playAudio(int owner) {
    final focus = _androidFocus;
    if (focus == null) {
      _startAudio(owner);
    } else {
      unawaited(focus.start(owner));
    }
  }

  void _startAudio(int owner) {
    unawaited(
      _player.play().catchError((Object error, StackTrace _) {
        if (_valid(owner) &&
            localPlayRequested &&
            !externalPlayback &&
            error is! PlayerInterruptedException) {
          _recoverOrStop();
        }
      }),
    );
  }

  Future<void> _setPlaying(bool value) async {
    _intentToPlay = value;
    if (!value) {
      _pendingSelection = null;
      _cancelPlaybackChecks();
      _advanceToken = null;
    }
    _lastObservation = null;
    final owner = _generation;
    try {
      if (_initializingSource) _publish();
      await _withPlatform(() async {
        if (!_valid(owner) ||
            _intentToPlay != value ||
            (value && externalPlayback)) {
          return;
        }
        if (_pcm case final session?) {
          await _setPcmPlaying(session, value);
        } else if (!value) {
          await _player.pause();
        } else if (_activeSegment case final segment?
            when segment.entry == _playingEntry) {
          _playAudio(owner);
        }
      });
      if (_valid(owner)) _onPlayerEvent();
    } catch (_) {
      if (_valid(owner) && _intentToPlay == value) _playbackFailed();
    }
    if (!_valid(owner) || _intentToPlay != value) return;
    if (value && _started) unawaited(_extendRadio());
    _persistPlayback();
    _publish();
  }

  Future<void> _stopPlayback() async {
    _resumeAfterInterruption = null;
    _advanceToken = null;
    _setQueuePlan(null);
    _cancelPlaybackChecks();
    _pendingMacSeek = null;
    _unconfirmedLyricSeek = null;
    final owner = ++_generation;
    ++_timelineRevision;
    _cancelRender();
    _playingEntry = null;
    _intentToPlay = false;
    _finished = false;
    _initializingSource = false;
    _duration = 0;
    _setPosition(0);
    await _withPlatform(() async {
      if (_valid(owner)) await _stopPlatform();
    });
    if (_valid(owner)) {
      _publish(queueChanged: true);
      _persistPlayback();
      _trimCache();
    }
  }

  Future<void> _stopPlatform() async {
    _streamNext = null;
    _streamClock = null;
    final pcm = _pcm;
    _pcm = null;
    if (pcm != null) await pcm.close();
    _macPreload = null;
    _macBufferWait = null;
    await _player.stop();
    _player.resetHandoff();
    final old = _segments;
    _activeSegment = null;
    _segments = [];
    _cache.retryPendingClear(_cachePins);
    for (final segment in old) {
      if (segment.bridge case final bridge? when bridge.disposable) {
        await bridge.discard();
      }
    }
  }

  void _onPlayerEvent({
    bool publish = false,
    bool afterSeek = false,
    SequenceState? sequenceUpdate,
  }) {
    if (_disposed ||
        _finished ||
        _playingEntry == null ||
        _pcm != null ||
        externalPlayback ||
        _staging ||
        _pendingMacSeek != null ||
        _initializingSource) {
      return;
    }
    _player.updateLyricHandoff();
    // AVQueuePlayer can drop the current item while inserting the next.
    // just_audio keeps its play intent even when there is no source tag.
    // Do not overwrite the last valid position with the idle clock's zero.
    if (_guardNativeQueue &&
        _player.processingState == ProcessingState.idle &&
        _activeSegment != null &&
        _intentToPlay &&
        !_finished) {
      _checkIdle();
      return;
    }
    if (_idleCheck != null) {
      _cancelPlaybackChecks();
      publish = true;
    }
    final sequence = _player.sequenceState;
    final segment = sequence.currentSource?.tag;
    if (segment is! _Segment || !_segments.contains(segment)) return;
    if (Platform.isIOS) {
      // just_audio clamps an out-of-range index to the last queue slot while
      // publishing a playlist edit. Never treat that slot as a handoff.
      final index = _player.playbackEvent.currentIndex;
      if (index == null ||
          index != sequence.currentIndex ||
          _segments.elementAtOrNull(index) != segment) {
        return;
      }
    }
    final confirmedSeek =
        _unconfirmedLyricSeek != null && _optimisticSeekPosition == null;
    if (confirmedSeek) {
      _lyricSeekTimeout?.cancel();
      _lyricSeekTimeout = null;
      _unconfirmedLyricSeek = null;
      ++_lyricClockRevision;
      afterSeek = true;
      publish = true;
    }
    final leaving = _playingEntry;
    final was = _activeSegment;
    if (!_mixing &&
        leaving != null &&
        was != null &&
        was.entry == leaving &&
        segment.entry != leaving &&
        segment.entry != _nextEntry()) {
      // A native handoff can beat removal of an obsolete item. Never publish
      // that item or count it as played. Restore A and stage its new neighbour.
      unawaited(
        _load(
          leaving,
          autoplay: _intentToPlay,
          position: positionMs,
          preserveListen: true,
        ),
      );
      return;
    }
    if (segment.bridge case final bridge?
        when bridge.takeId != null &&
            leaving != null &&
            segment.entry != leaving) {
      if (!_publishedTrack(leaving) ||
          _adjacentAfter(leaving) != segment.entry) {
        unawaited(
          _load(
            leaving,
            autoplay: _intentToPlay,
            position: bridge.cut,
            preserveListen: true,
          ),
        );
        return;
      }
    }
    if (segment != was) {
      if (_darwinQueue &&
          !afterSeek &&
          (segment.entry != _playingEntry ||
              (was?.bridge != null && segment.bridge == null))) {
        _player.beginLyricHandoff();
      }
      _cancelEndCheck();
      if (_normalTransition != null) _cancelRender();
      _activeSegment = segment;
      // A native handoff also has a preroll. Retiring A and inserting C
      // before B starts can interrupt its first buffer on AVQueuePlayer.
      if (Platform.isIOS && !_mixing && !afterSeek && segment.bridge == null) {
        segment.stageAfter = segment.start;
      }
      if (segment.entry != _playingEntry) {
        if (isMobilePlatform && !_mixing && segment.bridge != null) {
          Timeline.instantSync('Pipo.audio.seam.playing');
        }
        _retriedEntry = null;
        _continuation = null;
        _advanceToken = null;
        _resumeAfterInterruption = null;
        if (was?.input.trial != true) _recordListening(completed: true);
        _playingEntry = segment.entry;
        ++_lyricClockRevision;
        _player.beginHandoff();
        _duration = segment.entry.track.durationMs;
        _entryStartPosition = segment.bridge?.incomingStart ?? 0;
        _lastPosition = _entryStartPosition;
        _setPosition(_entryStartPosition);
        _started = false;
        _heardMs = 0;
        _lastObservation = null;
      } else if (!afterSeek && was?.bridge?.resumeUs != null) {
        _player.beginHandoff();
      }
      publish = true;
    }
    final state = _player.processingState;
    if (_darwinQueue && !_mixing) {
      if (_player.playing &&
          _intentToPlay &&
          state == ProcessingState.ready &&
          _optimisticSeekPosition == null) {
        if (_streamClock?.segment != segment || afterSeek) {
          _streamClock = _DarwinStreamClock(
            segment,
            afterSeek
                ? _player.playbackEvent.updatePosition
                : Duration(milliseconds: segment.itemPosition(positionMs)),
          );
        }
        final sample = _streamClock!;
        sample.refresh(() {
          if (_disposed ||
              _streamClock != sample ||
              _activeSegment != segment ||
              _pendingMacSeek != null ||
              !_intentToPlay ||
              externalPlayback) {
            return;
          }
          ++_lyricClockRevision;
          _onPlayerEvent(publish: true);
        });
      } else {
        _streamClock = null;
      }
    }
    final position = _player.position;
    _observe(
      _optimisticSeekPosition ??
          segment.sourcePosition(
            (_streamClock?.position ?? position).inMilliseconds,
          ),
      playingAudio: _player.playing && state == ProcessingState.ready,
    );
    final waitingAt = segment.stageAfter;
    if (waitingAt != null && afterSeek) {
      // A seek while paused may move behind the restored resume point.
      segment.stageAfter = positionMs;
    } else if (waitingAt != null &&
        _intentToPlay &&
        _player.playing &&
        state == ProcessingState.ready &&
        positionMs > waitingAt) {
      segment.stageAfter = null;
      _requestStage();
    }
    final measured = segment.queueCut != null && isMobilePlatform
        ? _duration
        : segment.reportedDuration(_player.duration?.inMilliseconds);
    if (measured > 0 && measured != _duration) {
      _duration = measured;
      publish = true;
    }
    if (confirmedSeek || segment.entry != was?.entry) _persistPlayback();
    if (segment != was) {
      // Rebuilding AVQueuePlayer precisely as its short fallback clip starts
      // can detach the already prepared next song. Retire both clips together
      // once that song is actually current.
      final keepingTail =
          _guardNativeQueue &&
          segment.fallbackTail &&
          segment.entry == was?.entry &&
          _segments.last.entry == _nextEntry();
      if (!keepingTail) _requestStage();
    }
    if (state == ProcessingState.completed && !_finished) {
      unawaited(_advance(manual: false, completed: segment));
    } else {
      if (Platform.isMacOS) _watchMacBuffer(segment, state, position);
      if (_guardNativeQueue || segment.input.trial) {
        _watchTrackEnd(segment, position);
      }
      if (_normalTransition != null) _driveNormalTransition();
    }
    if (publish) _publish(sequenceUpdate: sequenceUpdate);
  }

  void _onPlayerError(PlayerException error) {
    if (_pcm != null ||
        externalPlayback ||
        _finished ||
        _playingEntry == null ||
        _staging ||
        _initializingSource ||
        _disposed) {
      return;
    }
    if (Platform.isIOS && _player.processingState == ProcessingState.idle) {
      _checkIdle();
    } else if (error.index != null && error.index != _player.currentIndex) {
      _invalidateStage();
    } else {
      _recoverOrStop();
    }
  }

  void _cancelPlaybackChecks() {
    _checkingFailedSource = null;
    _streamClock = null;
    _lyricSeekTimeout?.cancel();
    _lyricSeekTimeout = null;
    _macBufferWait = null;
    _cancelEndCheck();
    _idleCheck?.cancel();
    _idleCheck = null;
  }

  void _cancelEndCheck() {
    _endCheck?.cancel();
    _endCheck = null;
  }

  // The position stream can stop emitting distinct values at the boundary.
  // On iOS, Dart time only schedules the check. AVFoundation must confirm
  // the same paused item at its real end, never an estimate or a stall.
  void _watchTrackEnd(_Segment segment, Duration position) {
    final reported = _player.duration;
    final duration =
        Platform.isIOS && (reported == null || reported <= Duration.zero)
        ? Duration(
            milliseconds: segment.itemPosition(segment.entry.track.durationMs),
          )
        : reported;
    if (duration == null ||
        duration <= Duration.zero ||
        position < duration ||
        (Platform.isIOS && segment.queueCut != null) ||
        segment.end != null ||
        segment.bridge != null ||
        !_intentToPlay ||
        _finished ||
        !_player.playing ||
        _player.processingState != ProcessingState.ready) {
      if (_endCheck != null) _cancelEndCheck();
      return;
    }
    if (_endCheck != null) return;
    final owner = _generation;
    final seek = _seekRevision;
    final id = segment.nativeSource;
    late final Timer check;
    bool current() =>
        _endCheck == check &&
        _valid(owner) &&
        _seekRevision == seek &&
        _activeSegment == segment &&
        _playingEntry == segment.entry &&
        !_initializingSource &&
        !externalPlayback &&
        localPlayRequested &&
        _player.playing &&
        _player.processingState == ProcessingState.ready &&
        _player.sequenceState.currentSource?.tag == segment &&
        _player.duration == reported &&
        _player.position >= duration &&
        (!Platform.isIOS ||
            (segment.nativeSource == id && segment.queueCut == null));
    check = Timer(const Duration(milliseconds: 650), () async {
      try {
        if (Platform.isIOS) {
          if (id == null) return;
          // A late queue edit or delayed pause can race the first check.
          // Retry only this boundary; never poll during normal playback.
          for (var attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) {
              await Future<void>.delayed(const Duration(milliseconds: 500));
            }
            if (!current()) return;
            if (_staging) continue;
            final ended = await _DarwinAudioPlatform.channel.invokeMethod<bool>(
              'atSourceEnd',
              {'id': id.player, 'source': id.source},
            );
            if (ended != true || _staging) continue;
            if (!current()) return;
            Timeline.instantSync('Pipo.audio.end.recovered');
            unawaited(_advance(manual: false));
            return;
          }
        } else if (current() && !_staging) {
          Timeline.instantSync('Pipo.audio.end.recovered');
          unawaited(_advance(manual: false));
        }
      } on Exception {
        // A replaced or disposed player cannot confirm a real end.
      } finally {
        if (_endCheck == check) _endCheck = null;
      }
    });
    _endCheck = check;
  }

  // Snapshot the native successors while their queue still exists. The user
  // can reorder the logical queue before AVFoundation's idle event settles.
  Map<String, _QueueEntry> _iosSuccessors() {
    final active = _activeSegment;
    if (!Platform.isIOS || _mixing || active == null) return const {};
    final at = _segments.indexOf(active);
    if (at < 0) return const {};
    return {
      for (final part in _segments.skip(at + 1))
        if (part.entry != active.entry &&
            part.nativeSource != null &&
            part.nativeSource!.player == active.nativeSource?.player)
          part.nativeSource!.source: part.entry,
    };
  }

  void _checkIdle({Map<String, _QueueEntry>? pending}) {
    if (_idleCheck != null || _checkingFailedSource != null) return;
    final owner = _generation;
    final entry = _playingEntry;
    final active = _activeSegment;
    final upcoming = pending ?? _iosSuccessors();
    _idleCheck = Timer(const Duration(milliseconds: 220), () {
      _idleCheck = null;
      if (!_valid(owner) ||
          entry != _playingEntry ||
          active != _activeSegment ||
          !_intentToPlay ||
          _finished ||
          _initializingSource ||
          externalPlayback) {
        return;
      }
      if (_player.processingState != ProcessingState.idle) {
        _onPlayerEvent(publish: true);
      } else if (_staging) {
        _checkIdle(pending: upcoming);
      } else {
        _recoverOrStop(upcoming: upcoming);
      }
    });
    _publish();
  }

  bool _mayRecover(_QueueEntry entry, _MediaInput source) =>
      _guardNativeQueue &&
      !_disposed &&
      !externalPlayback &&
      !_finished &&
      _intentToPlay &&
      _retriedEntry != entry.token &&
      _playingEntry == entry &&
      !_publishedTrack(entry) &&
      source.cacheFile != null &&
      source.account == _playbackAccount;

  Future<_MediaInput> _resumeSource(
    _MediaInput previous,
    _QueueEntry entry,
    int owner,
  ) async {
    // A failed first request can have finished caching by the time Darwin
    // reports it. Reuse that exact quality, even after a Dolby fallback.
    if (previous.localPath == null) {
      final file = previous.cacheFile!;
      final complete = await _cache.complete(file);
      Timeline.instantSync(
        complete ? 'Pipo.audio.resume.file' : 'Pipo.audio.resume.origin',
      );
      return _MediaInput(
        previous.track,
        complete ? Uri.file(file.path) : previous.uri,
        cacheFile: complete ? file : null,
        account: previous.account,
        dolby: previous.dolby,
        requestedDolby: previous.requestedDolby,
      );
    }
    Timeline.instantSync('Pipo.audio.resume.resolve');
    return _source(
      previous.track,
      cache: false,
      entry: entry,
      isCurrent: () => _valid(owner),
    );
  }

  void _recoverOrStop({Map<String, _QueueEntry>? upcoming}) {
    if (!_guardNativeQueue) {
      _playbackFailed();
      return;
    }
    if (_disposed || externalPlayback || !_intentToPlay || _finished) return;
    final active = _activeSegment;
    if (Platform.isIOS &&
        !_mixing &&
        active != null &&
        active.nativeSource != null &&
        active.entry == _playingEntry) {
      final staged = upcoming ?? _iosSuccessors();
      if (staged.isNotEmpty) {
        if (_checkingFailedSource == null) {
          unawaited(_recoverIosQueue(active, staged));
        }
        return;
      }
    }
    _recoverCurrent(active);
  }

  Future<void> _recoverIosQueue(
    _Segment active,
    Map<String, _QueueEntry> staged,
  ) async {
    final owner = _generation;
    final seek = _seekRevision;
    final id = active.nativeSource!;
    final idle = _player.processingState == ProcessingState.idle;
    final token = _checkingFailedSource = Object();
    String? failed;
    try {
      failed = await _DarwinAudioPlatform.channel.invokeMethod<String>(
        'failedSource',
        {'id': id.player},
      );
    } on Exception {
      // Without evidence of a handoff, recover only the current recording.
    }
    if (_checkingFailedSource != token) return;
    _checkingFailedSource = null;
    if (!_valid(owner) ||
        seek != _seekRevision ||
        !localPlayRequested ||
        externalPlayback ||
        _initializingSource ||
        active.nativeSource != id ||
        _activeSegment != active ||
        active.entry != _playingEntry ||
        _pendingMacSeek != null ||
        (idle && _player.processingState != ProcessingState.idle)) {
      return;
    }
    if (_staging) {
      _checkIdle(pending: staged);
      return;
    }
    final failedEntry = staged[failed];
    if (failedEntry != null) {
      // The failed item really became current. Advance according to the
      // current queue, bypassing only that occurrence's failed writer.
      Timeline.instantSync('Pipo.audio.handoff.retry');
      await _advance(manual: false, failedPreload: failedEntry);
      return;
    }
    _recoverCurrent(active);
  }

  void _recoverCurrent(_Segment? active) {
    if (active != null && active.bridge?.resumeUs != null) {
      // A failed local bridge must not strand playback. Resume the original
      // B recording on its own clock, without replaying the crossfade.
      unawaited(
        _load(
          active.entry,
          autoplay: true,
          position: positionMs,
          preserveListen: true,
        ),
      );
      return;
    }
    if (active != null &&
        active.bridge == null &&
        _mayRecover(active.entry, active.input)) {
      unawaited(
        _load(
          active.entry,
          autoplay: true,
          position: positionMs,
          preserveListen: true,
          retryFrom: active.input,
          unavailable: active.pendingRun,
        ),
      );
    } else {
      _playbackFailed();
    }
  }

  void _playbackFailed() {
    if (_disposed) return;
    _resumeAfterInterruption = null;
    _advanceToken = null;
    _cancelPlaybackChecks();
    _intentToPlay = false;
    _finished = true;
    _failedPosition = _sessionClock.value;
    unawaited(_player.pause());
    _persistPlayback();
    reportPlayback('播放中断，请重试。');
    _publish();
  }

  void _observe(int position, {required bool playingAudio}) {
    final now = DateTime.now();
    final previous = _lastObservation;
    final progress = position - _lastPosition;
    if (playingAudio && previous != null && progress > 0) {
      final elapsed = now.difference(previous).inMilliseconds;
      // A seek or a timeline cut doesn't count as time heard.
      if (elapsed < 2500 && progress < elapsed + 350) {
        _heardMs += math.min(elapsed, progress);
      }
    }
    _lastObservation = playingAudio ? now : null;
    _lastPosition = position;
    _setPosition(position);
    if (current case final track? when playingAudio && !_started) {
      _started = true;
      didStart(track);
      _persistPlayback();
      unawaited(_extendRadio());
    }
    if (playingAudio &&
        previous != null &&
        position ~/ 5000 != (position - progress) ~/ 5000) {
      _persistPlayback();
    }
  }

  void _setPosition(int position) {
    final next = position < 0 ? 0 : position;
    if (_sessionClock.value != next) _sessionClock.value = next;
  }

  void _recordListening({bool completed = false, bool skipped = false}) {
    final track = _playingEntry?.track;
    if (track == null || !_started || _duration <= 0 || _playingTrial) return;
    final fraction = (_heardMs / _duration).clamp(0.0, 1.0);
    final weight = switch ((completed, skipped)) {
      (true, _) when fraction >= .8 => fraction * 1.15,
      (_, _) when fraction >= .8 => .28,
      (_, true) when _heardMs >= 1500 && fraction < .5 =>
        -1.15 * (1 - fraction),
      _ => 0.0,
    };
    if (weight != 0) {
      _recommendations.record(
        track,
        weight,
        homeGroup: _playingEntry?.homeGroup,
      );
    }
  }

  // just_audio emits a fresh SequenceState for every Android buffer update.
  // Keep the position and system buffer reports without rebuilding the route.
  bool _androidBufferOnly(SequenceState? sequence) {
    final previous = _androidSequence;
    _androidSequence = null;
    final segment = _activeSegment;
    if (sequence == null ||
        !identical(sequence, _player.sequenceState) ||
        segment == null ||
        !identical(sequence.currentSource?.tag, segment) ||
        externalPlayback ||
        !playing ||
        loading ||
        _player.processingState != ProcessingState.ready) {
      return false;
    }
    final event = _player.playbackEvent;
    if (event.currentIndex != sequence.currentIndex ||
        event.errorCode != null) {
      return false;
    }
    _androidSequence = (
      sequence: sequence,
      event: event,
      segment: segment,
      seek: _seekRevision,
      queueRevision: _queueRevision,
      mode: _mode,
      duration: _duration,
    );
    return previous != null &&
        previous.seek == _seekRevision &&
        previous.queueRevision == _queueRevision &&
        previous.mode == _mode &&
        previous.duration == _duration &&
        identical(previous.segment, segment) &&
        identical(previous.sequence.sequence, sequence.sequence) &&
        identical(previous.sequence.shuffleIndices, sequence.shuffleIndices) &&
        previous.sequence.shuffleModeEnabled == sequence.shuffleModeEnabled &&
        previous.sequence.loopMode == sequence.loopMode &&
        previous.event.bufferedPosition != event.bufferedPosition &&
        previous.event.copyWith(bufferedPosition: event.bufferedPosition) ==
            event;
  }

  void _publish({bool queueChanged = false, SequenceState? sequenceUpdate}) {
    if (_disposed) return;
    if (_androidFocus != null &&
        (!localPlayRequested && _resumeAfterInterruption == null ||
            externalPlayback ||
            _finished ||
            _playingEntry == null)) {
      _androidFocus!.release();
    }
    if (queueChanged) _media?.publishQueue();
    final bufferOnly = Platform.isAndroid && _androidBufferOnly(sequenceUpdate);
    _media?.publish(bufferOnly: bufferOnly);
    if (!bufferOnly) notifyListeners();
  }

  void _persistPlayback() {
    if (!_ready || _disposed) return;
    final index = _localIndex;
    final key = _queueKey;
    final revision = _queueRevision;
    final tracks = _localQueue;
    final plan = _plan;
    final pausedRadioPlan = _pausedRadioPlan;
    final homeGroups = <String, int>{
      if (isDesktop && _writtenQueueRevisions[key] != revision)
        for (final (i, entry) in _entries.indexed) '$i': ?entry.homeGroup,
    };
    final shuffleOrder =
        isDesktop &&
            _mode == 'ShufflePlay' &&
            _writtenQueueRevisions[key] != revision
        ? [for (final entry in _entries) entry.shuffleOrder]
        : null;
    final automatic = _writtenQueueRevisions[key] != revision
        ? [
            for (final (i, entry) in _entries.indexed)
              if (entry.automatic) i,
          ]
        : const <int>[];
    final position = jsonEncode({
      'revision': revision,
      'index': index,
      'positionMs': _sessionClock.value,
      'mix': _mixing,
    });
    _saveTail = _saveTail
        .then((_) async {
          if (_writtenQueueRevisions[key] != revision) {
            final snapshot = jsonEncode({
              'revision': revision,
              if (plan != null) 'plan': plan.toJson(),
              if (pausedRadioPlan != null)
                'pausedRadioPlan': pausedRadioPlan.toJson(),
              'shuffleOrder': ?shuffleOrder,
              if (automatic.isNotEmpty) 'automatic': automatic,
              if (homeGroups.isNotEmpty) 'homeGroups': homeGroups,
              'tracks': tracks.map((track) => track.toJson()).toList(),
            });
            if (!await _preferences.setString('$key.queue', snapshot)) return;
            _writtenQueueRevisions[key] = revision;
          }
          final saved = (key: key, position: position);
          if (_lastSavedPosition == saved) return;
          _lastSavedPosition = null;
          if (await _preferences.setString('$key.position', position)) {
            _lastSavedPosition = saved;
          }
        })
        .catchError((Object _, StackTrace _) {});
  }

  @override
  void dispose() {
    _tasteRefill?.cancel();
    _disposed = true;
    if (Platform.isIOS) _DarwinAudioPlatform.channel.setMethodCallHandler(null);
    _androidFocus?.dispose();
    _voiceCaptures.clear();
    _media?._clearMobileSession();
    _cancelPlaybackChecks();
    _cancelRender();
    for (final listener in _listeners) {
      unawaited(listener.cancel());
    }
    unawaited(_pcm?.close());
    _pcm = null;
    unawaited(_player.dispose());
    _sessionClock.dispose();
    super.dispose();
  }
}
