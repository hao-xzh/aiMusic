import 'dart:async';
import 'dart:collection';
import 'dart:convert';
import 'dart:io';
import 'dart:math' as math;
import 'dart:typed_data';

import 'package:audio_session/audio_session.dart';
import 'package:flutter/material.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:just_audio/just_audio.dart';
import 'package:qr_flutter/qr_flutter.dart';
import 'package:share_plus/share_plus.dart';

import 'core.dart';
import 'player.dart' show roomLyricRows;

part 'room/dialog.dart';
part 'room/lyrics.dart';
part 'room/media.dart';
part 'room/protocol.dart';
part 'room/session.dart';

class RoomController extends ChangeNotifier {
  RoomController(
    this.app, {
    this.pauseLocal,
    this.resumeLocal,
    this.resolveSource,
    this.readLocalLyrics,
    this.onRemoved,
  });

  final Pipo app;
  final Future<void> Function()? pauseLocal, resumeLocal;
  final Future<String> Function(Track)? resolveSource;
  final Future<Json> Function(Track)? readLocalLyrics;
  final void Function(Track)? onRemoved;

  static const _hostKey = 'pipo.listen_together.v2.host';
  static const _roomKey = 'pipo.listen_together.v2.room';
  static const _storage = FlutterSecureStorage(
    iOptions: IOSOptions(
      accessibility: KeychainAccessibility.first_unlock_this_device,
    ),
    mOptions: MacOsOptions(
      accessibility: KeychainAccessibility.first_unlock_this_device,
    ),
  );

  final _time = Stopwatch()..start();
  final clock = ValueNotifier<int>(0);
  _RoomSession? _room;
  _RoomTicket? _saved;
  Uri? _codeOrigin;
  bool _storageReady = false, _disposed = false;
  Future<void>? _loadingSettings;
  Timer? _ticker;
  StreamSubscription<void>? _noisy;
  StreamSubscription<AudioInterruptionEvent>? _interruption;
  _RoomApi? _openingApi;

  bool busy = false,
      reconnecting = false,
      librarySharing = false,
      libraryBusy = false;
  String? error, notice, libraryNotice;
  int _localNoticeUntil = 0;
  int _lyricVersion = 0;

  bool get active => _room != null;
  bool get settingsReady => _storageReady;
  String get address =>
      (_saved?.origin ?? _codeOrigin)?.toString() ?? _defaultRoomOrigin;
  bool hasRoomFor(String address) =>
      _saved?.origin != null && _saved!.origin == _roomOrigin(address);
  bool hasCodeFor(String address) =>
      _codeOrigin != null && _codeOrigin == _roomOrigin(address);
  bool get guestJoined => _room?.state.guest ?? false;
  bool get returnedToLocal => _now < _localNoticeUntil;
  String? get inviteUrl {
    final invite = _room?.ticket.invite;
    return invite == null || invite.isEmpty || guestJoined ? null : invite;
  }

  String? get mediaStatus {
    final state = _room?.state;
    if (reconnecting ||
        state == null ||
        state.status != 'buffering' ||
        state.track == null) {
      return null;
    }
    return state.mediaError.isEmpty ? '正在准备房间音频…' : state.mediaError;
  }

  List<Track> get queue => _room?.state.queue ?? const [];
  Track? get current => _room?.state.track;
  int get index =>
      queue.indexWhere((track) => _trackId(track) == _trackIdForCurrent);
  String? get _trackIdForCurrent => current == null ? null : _trackId(current!);
  bool get playing => !reconnecting && !busy && (_room?.state.playing ?? false);
  bool get loading =>
      active &&
      (reconnecting ||
          _room!.state.status == 'buffering' ||
          _room!.audio.loading);
  int get positionMs => _room?.pausedPosition ?? _room?.state.songAt(_now) ?? 0;
  int get durationMs => _room?.state.duration ?? 0;
  int get lyricVersion => _lyricVersion;
  int get _now => _time.elapsedMilliseconds;

  Future<Json> lyrics(Track track) async {
    final state = _room?.state;
    if (state != null &&
        _trackId(track) == _trackIdForCurrent &&
        state.lyrics.isNotEmpty) {
      return _lyricPayload(state.lyrics);
    }
    return readLocalLyrics == null ? const {} : readLocalLyrics!(track);
  }

  Future<void> loadSettings() => _loadingSettings ??= _readSettings();

  Future<void> _readSettings() async {
    try {
      _saved = await _readTicket();
      final codeEntry = await _readSecure(_hostKey);
      if (_bearer(_text(codeEntry?['code']))) {
        _codeOrigin = _roomOrigin(_text(codeEntry?['origin']));
      }
    } catch (_) {
      notice = '无法读取已保存的一起听设置。';
    } finally {
      _storageReady = true;
      _notify();
    }
  }

  Future<Json?> _readSecure(String key) async {
    final value = await _storage.read(key: key);
    if (value == null) return null;
    final json = jsonDecode(value);
    return json is Json ? json : null;
  }

  Future<_RoomTicket?> _readTicket() async {
    final data = await _readSecure(_roomKey);
    final origin = _roomOrigin(_text(data?['origin']));
    return origin != null && data != null
        ? _RoomTicket.parse(origin, data)
        : null;
  }

  Future<void> _forget(_RoomTicket ticket) async {
    if (_saved?.id != ticket.id || _saved?.origin != ticket.origin) return;
    _saved = null;
    try {
      await _storage.delete(key: _roomKey);
    } catch (_) {
      /* The local ticket is already cleared. */
    }
  }

  Future<void> open(String address, String enteredCode) async {
    if (Platform.isMacOS || busy || active || _disposed) return;
    final origin = _roomOrigin(address);
    if (origin == null) {
      error = '请输入完整的 HTTPS 服务地址。';
      _notify();
      return;
    }
    busy = true;
    error = notice = libraryNotice = null;
    _notify();
    final api = _RoomApi(origin);
    _openingApi = api;
    _RoomSession? session;
    try {
      await loadSettings();
      final cloud = await _cloudTracks(const Duration(milliseconds: 2500));
      if (_disposed) return;
      final localPlaying = app.playing;
      final localPosition = app.positionMs;
      final localCurrent = app.current;
      final start = app.index
          .clamp(0, math.max(0, app.queue.length - 180))
          .toInt();
      final localTracks = app.queue.skip(start).take(180).toList();
      final known = <String, Track>{};
      if (localCurrent != null &&
          localTracks.every((track) => track.key != localCurrent.key)) {
        localTracks.insert(0, localCurrent);
      }
      for (final track in localTracks) {
        final id = _trackId(track);
        if (id != null) known.putIfAbsent(id, () => track);
      }
      final currentId = localCurrent == null ? null : _trackId(localCurrent);
      var ticket = _saved?.origin == origin ? _saved : null;
      Json? raw;
      if (ticket != null) {
        try {
          raw = await api.send(
            'GET',
            ticket.token,
            room: ticket.id,
            action: 'state',
          );
        } on _RoomHttpError catch (failure) {
          if (failure.status == 410) {
            await _forget(ticket);
            throw const _RoomProblem('原房间已结束，可以重新开房。');
          }
          if (!failure.ended) rethrow;
          ticket = null;
        }
      }
      if (ticket == null) {
        var code = enteredCode.trim();
        if (code.isEmpty && _codeOrigin == origin) {
          final stored = await _readSecure(_hostKey);
          if (_roomOrigin(_text(stored?['origin'])) == origin) {
            code = _text(stored?['code']);
          }
        }
        if (!_bearer(code)) throw const _RoomProblem('请输入当前服务的开房码。');
        final startQueue = <Json>[];
        final cloudIds = cloud.keys.toSet();
        var bytes = 2;
        for (final entry in known.entries.take(180)) {
          final row = _roomTrack(entry.value, entry.key, cloudIds);
          bytes += utf8.encode(jsonEncode(row)).length + 1;
          if (bytes > 100000) break;
          startQueue.add(row);
        }
        Json response;
        try {
          response = await api.send(
            'POST',
            code,
            body: {
              'queue': startQueue,
              'trackId': currentId,
              'positionMs': localPosition,
              'playing': localPlaying,
            },
          );
        } on _RoomHttpError catch (failure) {
          if (failure.status != 409) rethrow;
          response = await api.send('POST', code, action: 'resume', body: {});
        }
        ticket = _RoomTicket.parse(origin, response);
        if (ticket == null) throw const _RoomProblem('服务返回的房间信息无效。');
        _saved = ticket;
        try {
          await _storage.write(
            key: _roomKey,
            value: jsonEncode(ticket.encode()),
          );
          await _storage.write(
            key: _hostKey,
            value: jsonEncode({'origin': origin.toString(), 'code': code}),
          );
          _codeOrigin = origin;
        } catch (_) {
          notice = '房间凭据未能保存，下次可能需要重新输入开房码。';
        }
        raw = await api.send(
          'GET',
          ticket.token,
          room: ticket.id,
          action: 'state',
        );
      }
      if (raw == null || raw['mode'] != 'server') {
        throw const _RoomProblem('房间状态无效。');
      }
      final state = _RoomState(raw, _now, 0);
      if (ticket.invite.isEmpty && !state.guest) {
        throw const _RoomProblem('服务返回的邀请地址无效。');
      }
      if (_disposed) return;
      final playerSession = await AudioSession.instance;
      if (_disposed) return;
      session = _RoomSession(this, ticket, api, state, known, cloud);
      await session.audio.open();
      if (_disposed) return;
      session.localWasPlaying = app.playing;
      if (session.localWasPlaying) await (pauseLocal ?? app.toggle)();
      if (_disposed) return;
      _room = session;
      _lyricVersion++;
      librarySharing = state.sharing;
      reconnecting = false;
      _ticker = Timer.periodic(
        const Duration(milliseconds: 250),
        (_) => _updateClock(),
      );
      _noisy = playerSession.becomingNoisyEventStream.listen(
        (_) => unawaited(session!.command('pause')),
      );
      _interruption = playerSession.interruptionEventStream.listen((event) {
        if (event.type != AudioInterruptionType.duck) {
          session!.audio.interrupt(event.begin);
        }
      });
      busy = false;
      session.start();
    } catch (failure) {
      if (session != null && _owns(session)) {
        await _finish(session, _roomError(failure));
      } else {
        error = _roomError(failure);
      }
    } finally {
      _openingApi = null;
      if (session == null || !_owns(session)) {
        if (session == null) {
          api.close();
        } else {
          await session.dispose();
        }
      }
      busy = false;
      _notify();
    }
  }

  Future<Map<String, Track>> _cloudTracks(Duration timeout) async {
    if (app.accounts['netease'] == null) return {};
    try {
      final tracks = await app.cloud().timeout(timeout);
      return {
        for (final track in tracks)
          if (RegExp(r'^[0-9]{1,32}$').hasMatch(track.id)) track.id: track,
      };
    } catch (_) {
      return {};
    }
  }

  Future<void> close() async {
    final session = _room;
    if (session == null || busy) return;
    session.pausedPosition = positionMs;
    busy = true;
    error = null;
    reconnecting = false;
    _notify();
    await session.audio.suspend();
    String? failure;
    try {
      await session.send('DELETE');
      await _forget(session.ticket);
    } on _RoomHttpError catch (reason) {
      if (reason.ended) {
        await _forget(session.ticket);
      } else {
        failure = '本机已退出，服务暂未确认结束房间。';
      }
    } catch (_) {
      failure = '本机已退出，服务暂未确认结束房间。';
    }
    await _finish(session, failure);
  }

  Future<void> _finish(_RoomSession session, String? failure) async {
    if (!_owns(session) || session.finishing) return;
    session.finishing = true;
    _ticker?.cancel();
    await _noisy?.cancel();
    _noisy = null;
    await _interruption?.cancel();
    _interruption = null;
    await session.dispose();
    _room = null;
    _lyricVersion++;
    if (session.localWasPlaying && !_disposed) {
      try {
        await (resumeLocal ?? app.toggle)();
      } catch (_) {
        /* The app player owns its error state. */
      }
    }
    busy = reconnecting = librarySharing = libraryBusy = false;
    error = failure;
    notice = libraryNotice = null;
    if (failure != null) {
      _localNoticeUntil = _now + 8000;
      Timer(const Duration(seconds: 8), _notify);
    }
    _notify();
  }

  bool _owns(_RoomSession session) => !_disposed && identical(_room, session);
  void _notify() {
    if (!_disposed) notifyListeners();
  }

  void _updateClock() {
    if (!_disposed) clock.value = positionMs;
  }

  Future<void> play(List<Track> tracks, {int start = 0}) async {
    final room = _room;
    if (room == null || tracks.isEmpty || start < 0 || start >= tracks.length) {
      return;
    }
    await room.play(tracks.skip(start).take(180));
  }

  Future<void> toggle() async {
    final room = _room;
    if (room != null) await room.command(room.requested ? 'pause' : 'play');
  }

  Future<void> setPlaying(bool playing) async =>
      _room?.command(playing ? 'play' : 'pause');
  Future<void> previous() async => _room?.command('previous');
  Future<void> next() async => _room?.command('next');

  Future<void> jump(int index) async {
    if (index >= 0 && index < queue.length) {
      await _room?.command('select', id: _trackId(queue[index]));
    }
  }

  Future<void> seek(int milliseconds) async {
    final room = _room;
    final currentId = _trackIdForCurrent;
    if (room == null || currentId == null) return;
    await room.command(
      'seek',
      extra: {
        'positionMs': math.max(0, milliseconds),
        'expectedTrackId': currentId,
        if (room.state.epoch.isNotEmpty) 'expectedEpoch': room.state.epoch,
      },
    );
  }

  void enqueue(List<Track> tracks, {bool next = false}) {
    final room = _room;
    if (room != null) {
      unawaited(
        room.commands(
          next ? 'playNext' : 'enqueue',
          next ? tracks.reversed : tracks,
        ),
      );
    }
  }

  void removeAt(int index) {
    if (index < 0 || index >= queue.length) return;
    final room = _room;
    if (room != null) {
      unawaited(room.commands('remove', [queue[index]], register: false));
    }
  }

  void reorder(int oldIndex, int newIndex) {
    final room = _room;
    final rows = queue.toList();
    if (room == null ||
        oldIndex < 0 ||
        oldIndex >= rows.length ||
        newIndex < 0 ||
        newIndex > rows.length) {
      return;
    }
    if (newIndex > oldIndex) newIndex--;
    if (oldIndex == newIndex) return;
    final item = rows.removeAt(oldIndex);
    final before = newIndex < rows.length ? _trackId(rows[newIndex]) : null;
    unawaited(
      room.command('move', id: _trackId(item), extra: {'beforeId': ?before}),
    );
  }

  void clearQueue() {
    final room = _room;
    if (room == null) return;
    final id = _trackIdForCurrent;
    unawaited(
      room.commands(
        'remove',
        queue.where((track) => _trackId(track) != id),
        register: false,
      ),
    );
  }

  Future<void> setLibrarySharing(bool value) async => _room?.share(value);

  @override
  void dispose() {
    _disposed = true;
    _openingApi?.close();
    _ticker?.cancel();
    unawaited(_noisy?.cancel());
    unawaited(_interruption?.cancel());
    final room = _room;
    _room = null;
    if (room != null) unawaited(room.dispose());
    clock.dispose();
    super.dispose();
  }
}
