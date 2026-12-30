part of '../room.dart';

const _defaultRoomOrigin = String.fromEnvironment('PIPO_ROOM_ORIGIN');
const _roomsPath = '/together/v2/rooms';
const _requestTimeout = Duration(seconds: 9);
final _roomId = RegExp(r'^[A-Za-z0-9_-]{1,64}$');
final _wireTrackId = RegExp(r'^[A-Za-z0-9._:-]{1,180}$');

Uri? _roomOrigin(String value) {
  final uri = Uri.tryParse(value.trim());
  if (uri == null ||
      uri.scheme != 'https' ||
      uri.host.isEmpty ||
      uri.userInfo.isNotEmpty ||
      uri.authority.contains('@') ||
      (uri.path.isNotEmpty && uri.path != '/') ||
      uri.hasQuery ||
      uri.hasFragment) {
    return null;
  }
  return Uri(
    scheme: 'https',
    host: uri.host,
    port: uri.port == 443 ? null : uri.port,
  );
}

String _text(Object? value) => value is String ? value : '';
int _integer(Object? value) => value is num ? math.max(0, value.toInt()) : 0;
bool _bearer(String value) =>
    value.isNotEmpty &&
    value.length <= 512 &&
    value.codeUnits.every((code) => code >= 33 && code <= 126);

String _nonce() => List.generate(
  16,
  (_) => _random.nextInt(256),
).map((byte) => byte.toRadixString(16).padLeft(2, '0')).join();
final _random = math.Random.secure();

class _RoomProblem implements Exception {
  const _RoomProblem(this.message);
  final String message;
}

class _RoomHttpError implements Exception {
  const _RoomHttpError(this.status);
  final int status;
  bool get ended => const {401, 403, 410}.contains(status);
}

String _roomError(Object error) => switch (error) {
  _RoomProblem(:final message) => message,
  HandshakeException() => '服务的 HTTPS 证书无法验证。',
  _RoomHttpError(:final status) => switch (status) {
    401 => '开房码不正确或房间已失效。',
    403 || 410 => '房间已结束，请重新开房。',
    404 => '此地址没有新版一起听服务。',
    409 => '房间暂不可用，请稍后再试。',
    429 => '请求过于频繁，请稍后重试。',
    _ => '服务暂时不可用，请稍后重试。',
  },
  _ => '无法连接一起听服务。',
};

class _RoomTicket {
  const _RoomTicket(this.origin, this.id, this.token, this.invite);
  final Uri origin;
  final String id, token, invite;

  static _RoomTicket? parse(Uri origin, Json raw) {
    final id = _text(raw['id']);
    final token = _text(raw['hostToken']);
    if (!_roomId.hasMatch(id) || !_bearer(token)) return null;
    final invite = _text(raw['inviteUrl']);
    final uri = Uri.tryParse(invite);
    final safeInvite =
        uri != null &&
        invite.length <= 512 &&
        _roomOrigin(uri.removeFragment().toString()) == origin &&
        RegExp('^join2=$id\\.[A-Za-z0-9_-]{1,96}\$').hasMatch(uri.fragment);
    return _RoomTicket(origin, id, token, safeInvite ? invite : '');
  }

  Json encode() => {
    'origin': origin.toString(),
    'id': id,
    'hostToken': token,
    'inviteUrl': invite,
  };
}

class _RoomApi {
  _RoomApi(this.origin);
  final Uri origin;
  final _client = HttpClient()..connectionTimeout = _requestTimeout;

  Future<Json> send(
    String method,
    String token, {
    String? room,
    String? action,
    Json? body,
    int? known,
  }) async {
    final uri = origin.replace(
      path:
          '$_roomsPath${room == null ? '' : '/$room'}${action == null ? '' : '/$action'}',
      queryParameters: known == null ? null : {'known': '$known'},
    );
    HttpClientRequest? request;
    return (() async {
      final outgoing = request = await _client.openUrl(method, uri);
      outgoing.followRedirects = false;
      outgoing.headers.set(HttpHeaders.authorizationHeader, 'Bearer $token');
      outgoing.headers.set(HttpHeaders.acceptHeader, 'application/json');
      if (body != null) {
        outgoing.headers.contentType = ContentType.json;
        outgoing.add(utf8.encode(jsonEncode(body)));
      }
      final response = await outgoing.close();
      if (response.statusCode < 200 || response.statusCode >= 300) {
        await response.listen(null).cancel();
        throw _RoomHttpError(response.statusCode);
      }
      final bytes = BytesBuilder(copy: false);
      await for (final chunk in response) {
        if (bytes.length + chunk.length > 2 * 1024 * 1024) {
          throw const _RoomProblem('服务返回的房间信息无效。');
        }
        bytes.add(chunk);
      }
      if (bytes.isEmpty) return <String, dynamic>{};
      final value = jsonDecode(utf8.decode(bytes.takeBytes()));
      if (value is! Json) throw const _RoomProblem('服务返回的房间信息无效。');
      return value;
    })().timeout(
      _requestTimeout,
      onTimeout: () {
        request?.abort();
        throw TimeoutException('Room request timed out');
      },
    );
  }

  void close() => _client.close(force: true);
}

const _mediaDomains = {
  'music.126.net',
  'music.163.com',
  'qqmusic.qq.com',
  'music.tc.qq.com',
  'qqmusic.tc.qq.com',
  'kugou.com',
  'kgimg.com',
  'kuwo.cn',
  'kuwo.com.cn',
};
const _coverDomains = {
  'music.126.net',
  'music.163.com',
  'gtimg.cn',
  'gtimg.com',
  'kgimg.com',
  'kuwo.cn',
};
const _credentialKeys = {
  'cookie',
  'authorization',
  'access_token',
  'accesstoken',
  'refresh_token',
  'token',
  'session',
  'sessionid',
  'session_id',
  'music_u',
  'music_a',
  'musickey',
  'qm_keyst',
  'skey',
  'qqmusic_key',
  'csrf',
  '__csrf',
};

Uri? _publicCdn(String raw, Set<String> domains) {
  final url = Uri.tryParse(raw.startsWith('//') ? 'https:$raw' : raw);
  if (url == null ||
      !const {'https', 'http'}.contains(url.scheme) ||
      url.port != (url.scheme == 'https' ? 443 : 80) ||
      url.userInfo.isNotEmpty ||
      url.hasFragment ||
      !domains.any(
        (domain) => url.host == domain || url.host.endsWith('.$domain'),
      )) {
    return null;
  }
  return url;
}

String? _shareableMedia(String raw) {
  final url = _publicCdn(raw, _mediaDomains);
  if (url == null || utf8.encode(raw).length > 8192) return null;
  final query = url.queryParametersAll;
  if (query.keys.any((key) => _credentialKeys.contains(key.toLowerCase()))) {
    return null;
  }
  final cleaned = Map.of(query)
    ..removeWhere(
      (key, values) =>
          key.toLowerCase() == 'uin' && values.any((value) => value != '0'),
    );
  return Uri(
    scheme: 'https',
    host: url.host,
    path: url.path,
    query: cleaned.length == query.length ? url.query : null,
    queryParameters: cleaned.length == query.length || cleaned.isEmpty
        ? null
        : cleaned,
  ).toString();
}

String _publicCover(String raw) {
  final url = _publicCdn(raw, _coverDomains);
  if (url == null) return '';
  final cover = Uri(scheme: 'https', host: url.host, path: url.path).toString();
  return cover.length <= 1024 ? cover : '';
}

String? _trackId(Track track) {
  if (!supportsMusicSource(track.provider)) return null;
  final roomId = _text(track.extra['_pipoRoomTrackId']);
  final id = roomId.isNotEmpty
      ? roomId
      : track.provider == 'qq' && !track.id.startsWith('qq:')
      ? 'qq:${track.id}'
      : track.id;
  return _wireTrackId.hasMatch(id) ? id : null;
}

String _limited(String text, int maximum) => text.length <= maximum
    ? text
    : String.fromCharCodes(text.runes.take(maximum));

Json _roomTrack(Track track, String id, Set<String> cloudIds) => {
  'id': id,
  'title': _limited(track.title, 300),
  'artist': _limited(track.artist, 300),
  'album': _limited(track.album, 300),
  'durationMs': math.max(0, track.durationMs),
  'cover': _publicCover(track.cover),
  'provider': cloudIds.contains(id)
      ? 'netease_cloud'
      : const {'netease', 'qq'}.contains(track.provider)
      ? track.provider
      : '',
};

Track? _readRoomTrack(Object? input) {
  if (input is! Json) return null;
  final id = _text(input['id']);
  if (!_wireTrackId.hasMatch(id)) return null;
  final provider = _text(input['provider']);
  if (!supportsMusicSource(provider)) return null;
  return Track(
    id: id.startsWith('qq:')
        ? id.substring(3)
        : id.replaceFirst(RegExp(r'^netease:'), ''),
    title: _text(input['title']),
    artist: _text(input['artist']),
    album: _text(input['album']),
    cover: _publicCover(_text(input['cover'])),
    durationMs: _integer(input['durationMs']),
    provider: id.startsWith('qq:')
        ? 'qq'
        : provider == 'netease_cloud'
        ? 'netease'
        : provider.isNotEmpty
        ? provider
        : int.tryParse(id) != null
        ? 'netease'
        : 'local',
    extra: {
      '_pipoRoomTrackId': id,
      if (provider == 'netease_cloud') 'cloud': true,
    },
  );
}

class _RoomState {
  _RoomState(
    Json raw,
    this.receivedAt,
    this.transportMs, [
    _RoomState? previous,
  ]) : revision = _integer(raw['revision']),
       queue = raw.containsKey('queue')
           ? List.unmodifiable(
               (raw['queue'] as List? ?? const [])
                   .map(_readRoomTrack)
                   .whereType<Track>(),
             )
           : previous?.queue ?? const [],
       track = raw.containsKey('track')
           ? _readRoomTrack(raw['track'])
           : previous?.track,
       lyrics = raw.containsKey('lyrics')
           ? List.unmodifiable(
               (raw['lyrics'] as List? ?? const []).whereType<Json>(),
             )
           : previous?.lyrics ?? const [],
       position = _integer(raw['positionMs']),
       duration = _integer(raw['durationMs']),
       mediaPosition = _integer(raw['mediaPositionMs']),
       mediaAbsolutePosition = _integer(raw['mediaAbsolutePositionMs']),
       mediaOrigin = _integer(raw['mediaOriginAtMs']),
       mediaPath = _text(raw['mediaPath']),
       epoch = _text(raw['mediaEpoch']),
       status = _text(raw['status']),
       mediaError = _text(raw['mediaError']),
       playing = raw['playing'] == true,
       requested = (raw['playRequested'] ?? raw['playing']) == true,
       guest = raw['guestJoined'] == true,
       sharing = raw['librarySharing'] == true,
       libraryGeneration = _integer(raw['libraryGeneration']),
       hostNeeds = (raw['hostNeeds'] as List? ?? const [])
           .whereType<String>()
           .where(_wireTrackId.hasMatch)
           .toSet() {
    // A state poll normally omits the queue. Reuse its immutable ID index
    // across those polls and across all reads of the same playback state.
    if (previous != null && identical(queue, previous.queue)) {
      positions = previous.positions;
    } else {
      positions = {};
      for (final (i, item) in queue.indexed) {
        final id = _trackId(item);
        if (id != null) positions[id] ??= i;
      }
    }
    currentId = track == null ? null : _trackId(track!);
  }

  late final Map<String, int> positions;
  late final String? currentId;
  int get index => positions[currentId] ?? -1;

  final int revision,
      receivedAt,
      transportMs,
      position,
      duration,
      mediaPosition,
      mediaAbsolutePosition,
      mediaOrigin,
      libraryGeneration;
  final List<Track> queue;
  final Track? track;
  final List<Json> lyrics;
  final String mediaPath, epoch, status, mediaError;
  final bool playing, requested, guest, sharing;
  final Set<String> hostNeeds;

  bool get advancing => playing && status == 'ready' && mediaPath.isNotEmpty;
  int elapsedAt(int now) =>
      advancing ? math.max(0, now - receivedAt) + transportMs : 0;
  int songAt(int now) {
    final elapsed = elapsedAt(now);
    return duration > 0
        ? math.min(position + elapsed, duration)
        : position + elapsed;
  }
}
