part of '../room.dart';

class _RoomCommand {
  _RoomCommand(String kind, String? id, Json extra, this.track, {this.removed})
    : body = {'type': kind, 'requestId': _nonce(), 'id': ?id, ...extra};

  final Json body;
  final Track? track, removed;
  String get type => body['type'] as String;
  String get requestId => body['requestId'] as String;
  bool get isPlayingCommand => type == 'play' || type == 'pause';
}

class _RoomSession {
  _RoomSession(
    this.owner,
    this.ticket,
    this.api,
    this.state,
    this.known,
    this.cloud,
  ) : _lastContact = owner._now,
      _requested = state.requested,
      _libraryGeneration = state.libraryGeneration {
    audio = _RoomAudio(ticket, () => owner._now, owner._notify);
    _cloudIds.addAll(cloud.keys);
    _readCloudTracks();
  }

  final RoomController owner;
  final _RoomTicket ticket;
  final _RoomApi api;
  final Map<String, Track> known, cloud;
  final _cloudIds = <String>{}, _published = <String>{};
  final _attempted = <String, int>{};
  final _batches = Queue<(List<_RoomCommand>, Completer<bool>)>();
  late final _RoomAudio audio;
  _RoomState state;
  int? pausedPosition;
  Timer? _nextPoll;
  int _lastContact, _libraryGeneration, _minimumRevision = 0;
  int _libraryOperation = 0;
  bool localWasPlaying = false, finishing = false;
  bool _polling = false, _refresh = false, _requested, _forceSeek = false;
  bool _sending = false, _publishing = false, _disposed = false;
  (String, bool)? _pending;

  bool get requested => _pending?.$2 ?? _requested;
  bool get _usable =>
      !_disposed && !finishing && owner._owns(this) && !owner.busy;

  void accountChanged() {
    localWasPlaying = false;
    _libraryOperation++;
    cloud.clear();
    _pending = null;
    _discardQueued();
  }

  void _discardQueued() {
    while (_batches.isNotEmpty) {
      _batches.removeFirst().$2.complete(false);
    }
  }

  Future<Json> send(String method, {String? action, Json? body}) => api.send(
    method,
    ticket.token,
    room: ticket.id,
    action: action,
    body: body,
  );

  void start() {
    audio.sync(state);
    owner._updateClock();
    _publishNeeded();
    _schedulePoll(now: true);
  }

  void _schedulePoll({bool now = false}) {
    if (!_usable) return;
    if (_polling) {
      _refresh |= now;
      return;
    }
    _nextPoll?.cancel();
    _nextPoll = Timer(
      now ? Duration.zero : const Duration(milliseconds: 700),
      () => unawaited(_poll()),
    );
  }

  Future<void> _poll() async {
    if (!_usable || _polling) return;
    _polling = true;
    final started = owner._now;
    try {
      final raw = await api.send(
        'GET',
        ticket.token,
        room: ticket.id,
        action: 'state',
        known: state.revision,
      );
      if (!_usable) return;
      if (raw['mode'] != 'server') throw const _RoomProblem('房间状态无效，请重新开房。');
      final received = owner._now;
      _lastContact = received;
      final next = _RoomState(
        raw,
        received,
        ((received - started) ~/ 2).clamp(0, 1000),
        state,
      );
      if (next.revision < _minimumRevision || next.revision < state.revision) {
        _refresh = true;
        return;
      }
      if (!identical(state.lyrics, next.lyrics) &&
          jsonEncode(state.lyrics) != jsonEncode(next.lyrics)) {
        owner._lyricVersion++;
      }
      final queueChanged = !identical(state.queue, next.queue);
      final trackChanged = !identical(state.track, next.track);
      state = next;
      pausedPosition = null;
      _requested = next.requested;
      _libraryGeneration = math.max(_libraryGeneration, next.libraryGeneration);
      if (queueChanged || trackChanged) {
        _readCloudTracks(queueChanged: queueChanged);
      }
      owner.reconnecting = false;
      if (!owner.libraryBusy) owner.librarySharing = state.sharing;
      audio.sync(state, forceSeek: _forceSeek);
      _forceSeek = false;
      owner._updateClock();
      owner._notify();
      _publishNeeded();
    } catch (failure) {
      if (!_usable) return;
      if (_ended(failure) ||
          failure is _RoomProblem ||
          owner._now - _lastContact > 30000) {
        await owner._finish(this, _roomError(failure));
        return;
      }
      pausedPosition ??= state.songAt(owner._now);
      await audio.suspend();
      if (!_usable) return;
      owner.reconnecting = true;
      owner._notify();
    } finally {
      _polling = false;
      final refresh = _refresh;
      _refresh = false;
      _schedulePoll(now: refresh);
    }
  }

  void _readCloudTracks({bool queueChanged = true}) {
    final activeTrack = state.track;
    if (activeTrack?.extra['cloud'] == true && state.currentId != null) {
      _cloudIds.add(state.currentId!);
    }
    if (!queueChanged) return;
    for (final entry in state.positions.entries) {
      if (state.queue[entry.value].extra['cloud'] == true) {
        _cloudIds.add(entry.key);
      }
    }
  }

  Future<bool> command(
    String kind, {
    String? id,
    Track? track,
    Json extra = const {},
  }) {
    final trackId = id ?? (track == null ? null : _trackId(track));
    if (track != null && trackId == null) return Future.value(false);
    return _queue([_RoomCommand(kind, trackId, extra, track)]);
  }

  Future<bool> commands(
    String kind,
    Iterable<Track> tracks, {
    bool register = true,
  }) => _queue([
    for (final track in tracks.take(180))
      if (_trackId(track) case final String id)
        _RoomCommand(
          kind,
          id,
          const {},
          register ? track : null,
          removed: kind == 'remove' ? track : null,
        ),
  ]);

  Future<bool> play(Iterable<Track> tracks) {
    final first = tracks.first;
    final id = _trackId(first);
    if (id == null) return Future.value(false);
    return _queue([
      _RoomCommand('select', id, const {}, first),
      for (final track in tracks.skip(1))
        if (_trackId(track) case final String id)
          _RoomCommand('enqueue', id, const {}, track),
    ]);
  }

  Future<bool> _queue(List<_RoomCommand> commands) {
    if (!_usable || commands.isEmpty) return Future.value(false);
    if (_batches.length >= 32) {
      owner.notice = '正在处理房间操作，请稍后重试。';
      owner._notify();
      return Future.value(false);
    }
    final done = Completer<bool>();
    _batches.add((commands, done));
    for (final command in commands) {
      if (command.isPlayingCommand) {
        _pending = (command.requestId, command.type == 'play');
      }
    }
    owner._notify();
    if (!_sending) unawaited(_sendQueued());
    return done.future;
  }

  Future<void> _sendQueued() async {
    _sending = true;
    try {
      while (_usable && _batches.isNotEmpty) {
        final (commands, done) = _batches.removeFirst();
        final account = owner._accountRevision;
        var confirmed = 0;
        try {
          for (final command in commands) {
            if (!_usable ||
                account != owner._accountRevision ||
                !await _sendCommand(command)) {
              break;
            }
            confirmed++;
          }
        } finally {
          if (confirmed < commands.length &&
              commands
                  .skip(confirmed)
                  .any((c) => _pending?.$1 == c.requestId)) {
            _pending = null;
          }
          done.complete(
            confirmed == commands.length &&
                _usable &&
                account == owner._accountRevision,
          );
        }
      }
    } finally {
      _sending = false;
    }
  }

  Future<bool> _sendCommand(_RoomCommand command) async {
    final account = owner._accountRevision;
    bool current() => _usable && account == owner._accountRevision;
    try {
      final track = command.track;
      if (track != null) {
        final id = command.body['id'] as String;
        known[id] = track;
        if (!state.positions.containsKey(id)) {
          await _sources(_roomTrack(track, id, _cloudIds));
        }
      }
      if (!current()) return false;
      Json response;
      try {
        response = await send('POST', action: 'commands', body: command.body);
      } on Exception catch (error) {
        if (error is _RoomHttpError && error.status < 500) rethrow;
        await Future<void>.delayed(const Duration(milliseconds: 350));
        if (!current()) return false;
        response = await send('POST', action: 'commands', body: command.body);
      }
      if (response['ok'] != true) {
        throw const _RoomProblem('房间操作未确认。');
      }
      if (!current()) return false;
      final removed = command.removed;
      if (removed != null) {
        try {
          owner.onRemoved?.call(removed);
        } catch (_) {
          // A local feedback error does not roll back the accepted room edit.
        }
      }
      if (!current()) return false;
      _minimumRevision = math.max(
        _minimumRevision,
        _integer(response['revision']),
      );
      _forceSeek |= command.type == 'seek';
      if (command.isPlayingCommand) _requested = command.type == 'play';
      owner.notice = null;
      return true;
    } catch (failure) {
      if (!current()) return false;
      if (_ended(failure)) {
        await owner._finish(this, _roomError(failure));
        return false;
      }
      final stale =
          command.type == 'seek' &&
          failure is _RoomHttpError &&
          failure.status == 409;
      owner.notice = stale ? '歌曲已切换，正在更新房间进度。' : '房间操作未确认，请稍后重试。';
      return false;
    } finally {
      if (_pending?.$1 == command.requestId) _pending = null;
      owner._notify();
      _schedulePoll(now: true);
    }
  }

  void _publishNeeded() {
    if (!_usable || _publishing) return;
    final current = state.track;
    final currentId = state.currentId;
    final upcoming = state.queue
        .skip(state.index + 1)
        .take(2)
        .map(_trackId)
        .whereType<String>();
    final needed = {
      ...state.hostNeeds,
      if (currentId != null && state.status != 'ready') currentId,
      ...upcoming.where((id) => _cloudIds.contains(id) || id.startsWith('qq:')),
    };
    final candidates = <String, Track>{};
    for (final id in needed) {
      final attempted = _attempted[id];
      final explicit = state.hostNeeds.contains(id);
      if (attempted != null &&
          (owner._now - attempted < (explicit ? 20000 : 60000) ||
              (_published.contains(id) && !explicit))) {
        continue;
      }
      final at = state.positions[id];
      final track =
          cloud[id] ??
          known[id] ??
          (id == currentId
              ? current
              : at == null
              ? null
              : state.queue[at]);
      if (track != null && const {'netease', 'qq'}.contains(track.provider)) {
        candidates[id] = track;
      }
    }
    if (candidates.isNotEmpty) unawaited(_publish(candidates));
  }

  Future<void> _publish(Map<String, Track> candidates) async {
    final account = owner._accountRevision;
    bool current() => _usable && account == owner._accountRevision;
    _publishing = true;
    try {
      for (final entry in candidates.entries) {
        if (!current()) return;
        final id = entry.key;
        final track = entry.value;
        _attempted[id] = owner._now;
        try {
          if (track.extra['trial'] == true || track.extra['isTrial'] == true) {
            continue;
          }
          final raw =
              await (owner.resolveSource?.call(track) ??
                      owner.app.resolve(track).then((source) => source.url))
                  .timeout(const Duration(seconds: 8));
          final url = _shareableMedia(raw) ?? _shareableMedia(track.url);
          if (!current() || url == null) continue;
          final source = _roomTrack(track, id, _cloudIds)..['mediaUrl'] = url;
          await _sources(source);
          if (!current()) return;
          _published.add(id);
          _schedulePoll(now: true);

          final lyrics = await (owner.readLocalLyrics ?? owner.app.lyrics)(
            track,
          ).timeout(const Duration(seconds: 4));
          final lines = _publishLyrics(lyrics, track.durationMs);
          if (!current() || lines.isEmpty) continue;
          source['lyrics'] = lines;
          await _sources(source);
          _schedulePoll(now: true);
        } catch (failure) {
          if (_usable && _ended(failure)) {
            await owner._finish(this, _roomError(failure));
            return;
          }
        }
      }
    } finally {
      _publishing = false;
    }
  }

  Future<Json> _sources(Json track) => send(
    'PUT',
    action: 'sources',
    body: {
      'tracks': [track],
    },
  );

  int _nextGeneration() => _libraryGeneration = math.max(
    _libraryGeneration + 1,
    DateTime.now().millisecondsSinceEpoch,
  );

  Future<void> share(bool enabled) async {
    if (!_usable || owner.librarySharing == enabled) return;
    final operation = ++_libraryOperation;
    final generation = _nextGeneration();
    owner.librarySharing = enabled;
    owner.libraryBusy = true;
    owner.libraryNotice = null;
    owner._notify();
    bool current() => _usable && _libraryOperation == operation;
    var published = false;
    try {
      if (enabled && cloud.isEmpty) {
        final rows = await owner._cloudTracks(const Duration(seconds: 8));
        if (!current()) return;
        cloud.addAll(rows);
      }
      if (!current()) return;
      _cloudIds.addAll(cloud.keys);
      final tracks = enabled
          ? cloud.entries.take(3000).toList()
          : <MapEntry<String, Track>>[];
      for (var start = 0; start == 0 || start < tracks.length; start += 75) {
        if (!current()) return;
        final batch = tracks
            .skip(start)
            .take(75)
            .map((entry) => _roomTrack(entry.value, entry.key, _cloudIds))
            .toList();
        published |= batch.isNotEmpty;
        await _sendLibrary(generation, reset: start == 0, tracks: batch);
      }
      if (!current()) return;
      owner.librarySharing = enabled && tracks.isNotEmpty;
      if (enabled && tracks.isEmpty) owner.libraryNotice = '当前账号没有可分享的网盘歌曲。';
    } catch (failure) {
      if (!current()) return;
      if (_ended(failure)) {
        await owner._finish(this, _roomError(failure));
        return;
      }
      var revoked = false;
      if (published) {
        try {
          await _sendLibrary(_nextGeneration(), reset: true, tracks: const []);
          revoked = true;
        } catch (_) {
          /* The room state will confirm whether sharing remains on. */
        }
      }
      if (!current()) return;
      owner.librarySharing = enabled ? published && !revoked : true;
      owner.libraryNotice = owner.librarySharing
          ? '服务尚未确认关闭网盘搜索，请重试。'
          : '网盘搜索暂时未能开启。';
    } finally {
      if (current()) {
        owner.libraryBusy = false;
        owner._notify();
        _schedulePoll(now: true);
      }
    }
  }

  Future<Json> _sendLibrary(
    int generation, {
    required bool reset,
    required List<Json> tracks,
  }) => send(
    'PUT',
    action: 'library',
    body: {'generation': generation, 'reset': reset, 'tracks': tracks},
  );

  bool _ended(Object value) => value is _RoomHttpError && value.ended;

  Future<void> dispose() async {
    if (_disposed) return;
    _disposed = true;
    _nextPoll?.cancel();
    api.close();
    _discardQueued();
    await audio.close();
  }
}
