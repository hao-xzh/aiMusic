part of '../assistant.dart';

const _retryFavoriteTool = _Tool(
  'retry_favorite',
  '重试收藏',
  'Retry the recorded failed favorite operation for its original song and account. '
      'Does not reinterpret the currently playing song.',
  {},
);

const _refreshStudioMetadataTool = _Tool(
  'refresh_studio_metadata',
  '刷新混音歌曲信息',
  'Refresh real source covers and source-timed lyrics of an existing result when a source map is saved. '
      'Does not render, restart playback, replace audio or seek.',
  {'result_id': _text},
);

const _onlineMediaTool = _Tool(
  'analyze_online_media',
  '读取在线媒体元数据',
  'Apple reads public HTTP response headers for a media URL or webpage with HEAD only. '
      'It reports content type and available size, does not download audio, and cannot measure an audio interval, tempo, key or sound.',
  {
    'url': _text,
    'start_seconds': {'type': 'number'},
    'duration_seconds': {'type': 'number'},
  },
  ['url'],
);

class _FavoriteRetry {
  const _FavoriteRetry(this.track, this.account, this.liked);

  static _FavoriteRetry? fromJson(Object? object) {
    final row = _json(object);
    final track = _json(row['track']);
    final account = _string(row['account']);
    final liked = row['liked'];
    if (track.isEmpty || account.isEmpty || liked is! bool) return null;
    return _FavoriteRetry(Track.fromJson(track), account, liked);
  }

  final Track track;
  final String account;
  final bool liked;

  Json toJson() => {
    'track': _savedTrack(track),
    'account': account,
    'liked': liked,
  };
}

extension _CatalogTools on _ToolTurn {
  Future<List<Json>> modelSchemas() async {
    final config = _json(await Bridge.call('ai_get_config'));
    return [
      ...schemas,
      if (config['activeChatProtocol'] == 'responses')
        {'type': 'web_search', 'search_context_size': 'low'},
    ];
  }

  _Step? hostedSearchStep(Json answer) {
    final result = _json(answer.remove('_pipo_web_search'));
    final completed = result['calls'] as int? ?? 0;
    final failed = result['failedCalls'] as int? ?? 0;
    if (completed == 0 && failed == 0) return null;
    final sources = result['sources'] as List? ?? const [];
    return _Step(
      'web_search',
      subject: '联网搜索',
      detail: failed > 0
          ? '完成 $completed 次，失败 $failed 次'
          : '完成 $completed 次 · ${sources.length} 个来源',
      failed: failed > 0,
    );
  }

  String _favoriteAccount(Track track) {
    final id = _json(app.accounts[track.provider])['id'];
    return id?.toString() ?? '';
  }

  Future<Json> _retryFavorite(bool Function()? valid) async {
    final owner = _shared.owner;
    final scope = owner._accountScope;
    await owner.ready;
    if (scope != owner._accountScope || valid?.call() == false) {
      return _failed('已停止当前操作。');
    }
    final retry = _shared.favoriteRetry;
    if (retry == null) {
      return {
        'ok': false,
        'error': 'no_pending_favorite',
        'message': '当前会话没有可重试的收藏操作。',
      };
    }
    if (_favoriteAccount(retry.track) != retry.account) {
      return {
        'ok': false,
        'error': 'favorite_account_changed',
        'message': '原收藏操作的音乐账号已切换。',
      };
    }
    return _applyFavorite(retry.track, retry.liked, valid);
  }

  Future<Json> _applyFavorite(
    Track track,
    bool liked,
    bool Function()? valid,
  ) async {
    final owner = _shared.owner;
    final scope = owner._accountScope;
    await owner.ready;
    if (scope != owner._accountScope || valid?.call() == false) {
      return _failed('已停止当前操作。');
    }
    final account = _favoriteAccount(track);
    if (account.isEmpty || !['netease', 'qq'].contains(track.provider)) {
      return _failed('这首歌所在的平台没有已连接的收藏账号。');
    }
    if (valid?.call() == false) return _failed('已停止当前操作。');
    var completed = false;
    try {
      if (app.liked(track) != liked) await app.like(track);
      completed = app.liked(track) == liked;
    } on Exception {
      completed = false;
    } on StateError {
      completed = false;
    }
    if (scope != owner._accountScope ||
        _favoriteAccount(track) != account ||
        valid?.call() == false) {
      return _failed('收藏操作已中断，请先查看当前收藏状态。');
    }
    _shared.favoriteRetry = completed
        ? null
        : _FavoriteRetry(track, account, liked);
    try {
      await owner._persist();
    } on Exception {
      return completed
          ? {
              'ok': true,
              'track': _trackRow(track),
              'liked': liked,
              'message': '收藏状态已更新，重试记录未能保存。',
            }
          : _failed('未能更新收藏，也未能保存重试记录。');
    }
    if (!completed) {
      return {
        'ok': false,
        'error': 'favorite_write_failed',
        'message': '未能更新收藏，已保留原曲目和账号供重试。',
        'track': _trackRow(track),
        'requested_liked': liked,
      };
    }
    return {
      'ok': true,
      'message': liked ? '已收藏' : '已取消收藏',
      'track': _trackRow(track),
      'liked': liked,
    };
  }

  Future<Json> _refreshStudioMetadata(Json args, bool Function()? valid) async {
    final owner = _shared.owner;
    final scope = owner._accountScope;
    await owner.ready;
    bool current() => scope == owner._accountScope && valid?.call() != false;
    if (!current()) return _failed('已停止当前操作。');
    final publicMixes = {
      for (final turn in owner.messages) ...turn.mixes.map((mix) => mix.id),
      for (final mix in _task?.mixes ?? const <_MixtapeResult>[]) mix.id,
    };
    final publicTracks = {
      for (final turn in owner.messages)
        ...turn.tracks.map((track) => track.key),
      for (final track in _task?.cards ?? const <Track>[]) track.key,
    };
    bool inCurrentConversation(String id) {
      if (publicMixes.contains(id)) return true;
      final row = _json(_book.assets[id]?['track']);
      return row.isNotEmpty && publicTracks.contains(_string(row['key']));
    }

    final requested = _string(args['result_id']);
    final id =
        (requested.isEmpty ? [_book.lastDelivery, _book.lastMix] : [requested])
            .whereType<String>()
            .where(inCurrentConversation)
            .firstOrNull;
    final draft = _book.drafts[id];
    final asset = _book.assets[id];
    final queue = draft?['published'] == true;
    if (id == null || (!queue && asset?['delivered'] != true)) {
      return {
        'ok': false,
        'error': 'no_conversation_mixtape',
        'message': '当前没有可刷新歌曲信息的已发布混音。',
      };
    }

    final order = queue
        ? (draft?['order'] as List? ?? []).whereType<String>().toList()
        : <String>[];
    final declared = {
      for (final track in _storedObjects(draft?['tracks']).map(Track.fromJson))
        track.key: track,
    };
    final from = _string(asset?['from_track_key']);
    final to = _string(asset?['to_track_key']);
    final sources = queue
        ? [
            for (final key in order)
              if (declared[key] case final Track track) track,
          ]
        : [
            for (final key in [from, to])
              if (_find(key) case final Track track) track,
          ];
    if (sources.isEmpty || queue && sources.length != order.length) {
      return {
        'ok': false,
        'error': 'source_mapping_missing',
        'message': '这版音频缺少完整的原曲对应关系。',
      };
    }

    final refreshed = <String, Track>{};
    final availableCovers = {
      for (final track in [...app.home, ...app.queue, ...app.library])
        if (track.cover.isNotEmpty) track.key: track.cover,
    };
    var timed = 0;
    var covers = 0;
    for (final source in sources) {
      if (!current()) return _failed('已停止当前操作。');
      final cover = availableCovers[source.key] ?? source.cover;
      final lyrics = Json.of(queue ? await app.lyrics(source) : const {});
      if (!_hasTimedLyrics(lyrics)) {
        // Keep previously verified source lyric data if the catalogue service is temporarily empty.
        lyrics.addAll(_json(source.extra['lyrics']));
      }
      if (_hasTimedLyrics(lyrics)) timed++;
      if (cover.isNotEmpty) covers++;
      refreshed[source.key] = Track.fromJson({
        ...source.toJson(),
        'cover': cover,
        'extra': {...source.extra, if (lyrics.isNotEmpty) 'lyrics': lyrics},
      });
    }

    if (!current()) return _failed('已停止当前操作。');
    if (covers == 0 && timed == 0) {
      return {
        'ok': false,
        'error': 'source_metadata_unavailable',
        'message': '原曲来源未返回可用封面或时间轴歌词。已保留原有信息。',
      };
    }
    return _saveWorkbench(() {
      if (!current()) return _failed('已停止当前操作。');
      if (queue && draft != null && identical(_book.drafts[id], draft)) {
        _book.drafts[id] = {
          ...draft,
          'tracks': [
            for (final row in _storedObjects(draft['tracks']))
              if (refreshed[_string(row['key'])] case final Track track)
                {..._savedTrack(track), 'extra': track.extra}
              else
                row,
          ],
        };
      } else if (!queue &&
          asset != null &&
          identical(_book.assets[id], asset)) {
        final track = _json(asset['track']);
        final cover = refreshed.values.firstOrNull?.cover ?? '';
        _book.assets[id] = {
          ...asset,
          'track': {...track, if (cover.isNotEmpty) 'cover': cover},
        };
      } else {
        return _failed('混音在刷新过程中已更新，请重新读取。');
      }
      return {
        'ok': true,
        'result_id': id,
        'source_track_count': sources.length,
        'source_cover_count': covers,
        'timed_source_lyric_count': timed,
        'has_verified_lyrics_timeline': false,
        'has_timed_source_lyrics_for_all_tracks':
            queue && timed == sources.length,
        'mapping_status': queue ? 'source_queue' : 'cover_only',
        'message': queue ? '已刷新曲序中的原曲封面及可用歌词。' : '已刷新试听封面。该片段没有可验证的同步歌词映射。',
        'presentation_note': '更新已保存的来源映射，没有重新播放或改变播放进度。',
      };
    });
  }
}

bool _hasTimedLyrics(Json lyrics) {
  return RegExp(r'\[\d{1,3}:\d{2}').hasMatch(_string(lyrics['lrc'])) ||
      RegExp(r'\[\d+,\d+\]').hasMatch(_string(lyrics['yrc'])) ||
      RegExp(r'\bbegin=').hasMatch(_string(lyrics['ttml']));
}

Future<Json> _onlineMediaMetadata(Json args, bool Function()? valid) async {
  const timeout = Duration(seconds: 5);
  var uri = Uri.tryParse(_string(args['url']));
  final initial = uri;
  for (var redirects = 0; redirects <= 4; redirects++) {
    if (valid?.call() == false) return _failed('已停止当前操作。');
    if (uri == null || !_isPublicMediaUri(uri)) {
      return _failed('需要公开的 HTTP 或 HTTPS 资源地址。');
    }
    final target = uri;
    HttpClient? client;
    try {
      final ips = await InternetAddress.lookup(target.host).timeout(timeout);
      if (valid?.call() == false) return _failed('已停止当前操作。');
      if (ips.isEmpty || !ips.every(_isPublicAddress)) {
        return _failed('此地址没有可读取的公网来源。');
      }
      client = HttpClient()..connectionTimeout = timeout;
      client.findProxy = (_) => 'DIRECT';
      client.connectionFactory = (uri, _, _) async {
        final transport = await Socket.startConnect(ips.first, target.port);
        if (target.scheme == 'http') return transport;
        Socket? connecting;
        final secured = transport.socket.then<Socket>((socket) async {
          connecting = socket;
          try {
            return await SecureSocket.secure(socket, host: target.host);
          } catch (_) {
            socket.destroy();
            rethrow;
          }
        });
        return ConnectionTask.fromSocket<Socket>(secured, () {
          connecting?.destroy();
          transport.cancel();
        });
      };
      final request = await client.openUrl('HEAD', target).timeout(timeout);
      request.followRedirects = false;
      request.headers.set(HttpHeaders.acceptEncodingHeader, 'identity');
      final response = await request.close().timeout(timeout);
      if (valid?.call() == false) return _failed('已停止当前操作。');
      final status = response.statusCode;
      if (const {301, 302, 303, 307, 308}.contains(status)) {
        final location = response.headers.value(HttpHeaders.locationHeader);
        uri = location == null ? null : target.resolve(location);
        continue;
      }
      if (status < 200 || status >= 300) {
        return {
          'ok': false,
          'status': 'metadata_unavailable',
          'http_status': status,
          'message': '此来源未提供可读取的公开响应头。',
        };
      }
      final mime = response.headers.contentType?.mimeType;
      return {
        'ok': true,
        'status': 'metadata_only',
        'backend': 'http_head',
        'redirected': target != initial,
        'kind': mime?.startsWith('audio/') == true
            ? 'audio'
            : mime?.startsWith('video/') == true
            ? 'video'
            : mime == 'text/html'
            ? 'webpage'
            : 'unknown',
        'content_type': ?mime,
        if (response.contentLength >= 0)
          'content_length': response.contentLength,
        'coverage': {'audio_analyzed': false},
        'message': '已读取响应头。没有下载或分析音频。',
      };
    } on Exception {
      return _failed('未能读取公开资源的响应头。');
    } finally {
      client?.close(force: true);
    }
  }
  return _failed('公开资源的重定向次数过多。');
}

bool _isPublicMediaUri(Uri uri) =>
    uri.host.isNotEmpty &&
    uri.userInfo.isEmpty &&
    ((uri.scheme == 'http' && uri.port == 80) ||
        (uri.scheme == 'https' && uri.port == 443));

bool _isPublicAddress(InternetAddress address) {
  final bytes = address.rawAddress;
  if (bytes.length == 4) {
    final a = bytes[0], b = bytes[1], c = bytes[2];
    return a > 0 &&
        a < 224 &&
        a != 10 &&
        a != 127 &&
        !(a == 100 && b >= 64 && b <= 127) &&
        !(a == 169 && b == 254) &&
        !(a == 172 && b >= 16 && b <= 31) &&
        !(a == 192 &&
            ((b == 0 && c <= 2) || b == 168 || (b == 88 && c == 99))) &&
        !(a == 198 && (b == 18 || b == 19 || (b == 51 && c == 100))) &&
        !(a == 203 && b == 0 && c == 113);
  }
  if (bytes.length != 16 || (bytes[0] & 0xe0) != 0x20) return false;
  // Exclude IETF special assignments, documentation and IPv4 transition space.
  return !(bytes[0] == 0x20 &&
          bytes[1] == 0x01 &&
          (bytes[2] < 2 || bytes[2] == 0x0d && bytes[3] == 0xb8)) &&
      !(bytes[0] == 0x20 && bytes[1] == 0x02) &&
      !(bytes[0] == 0x3f && bytes[1] == 0xfe) &&
      !(bytes[0] == 0x3f && bytes[1] == 0xff && (bytes[2] & 0xf0) == 0);
}

const _namedTrackSchema = {
  'type': 'object',
  'properties': {'title': _text, 'artist': _text},
  'required': ['title'],
  'additionalProperties': false,
};

final _selectTracksTool = _Tool(
  'select_tracks',
  '选择歌曲',
  'Select real tracks without changing playback. Returns a validated draft_id and ordered track keys. '
      'For exact_track provide the ordered requested_tracks. For exact_catalog use verified album names in catalog. '
      'Use strict_semantics only for mandatory genre/language constraints. Missing evidence is reported. '
      'For a new local desktop queue, same_intent is the default even if the user requests a number of songs or names specific songs. '
      'Use disabled only if the user asks to stop, limits listening to only those songs or a fixed total, or specifies a closer. '
      'Use single_loop for explicit single-track repeat. Insertions do not change the active continuation. '
      'Use artist_focus for artists the user actually asks to hear, and contextual_continuation for similar or reference artists.',
  {
    'intent_mode': _choice([
      'exact_catalog',
      'exact_track',
      'artist_focus',
      'playlist',
      'open_recommendation',
      'contextual_continuation',
    ]),
    'operation': _choice(['replace_queue', 'play_now', 'insert_next']),
    'query': _text,
    'playlist_name': _text,
    'catalog': {
      'type': 'object',
      'properties': {
        'name': _text,
        'aliases': _strings,
        'search_queries': _strings,
      },
      'required': ['name', 'aliases', 'search_queries'],
      'additionalProperties': false,
    },
    'artists': _strings,
    'artist_scope': _choice(['Strict', 'Focus', 'Similar']),
    'count': _integer,
    'limit': _integer,
    'strict_semantics': _boolean,
    'continuation_mode': _choice(['same_intent', 'disabled', 'single_loop']),
    'target_title': _text,
    'target_artist': _text,
    'jump_to_inserted': _boolean,
    'preserve_current': _boolean,
    'similar': _boolean,
    'reference_context': _choice([
      'current_track',
      'current_style',
      'current_queue',
      'previous_intent',
      'mentioned_track',
    ]),
    'use_current_style_anchor': _boolean,
    'must_include_titles': _strings,
    'requested_tracks': {
      'type': 'array',
      'items': _namedTrackSchema,
      'maxItems': 50,
    },
    'must_include': {
      'type': 'array',
      'items': _namedTrackSchema,
      'maxItems': 50,
    },
    'first_track': _namedTrackSchema,
    'closer': _namedTrackSchema,
    'closer_title': _text,
    'include_artists': _strings,
    'exclude_terms': _strings,
    'moods': _strings,
    'scenes': _strings,
    'genres': _strings,
    'languages': _strings,
  },
);

final _directSelectionFields = <String, dynamic>{
  for (final key in [
    'intent_mode',
    'artists',
    'artist_scope',
    'include_artists',
    'playlist_name',
    'catalog',
    'exclude_terms',
    'genres',
    'languages',
    'moods',
    'scenes',
    'strict_semantics',
    'similar',
    'reference_context',
    'use_current_style_anchor',
    'requested_tracks',
    'target_title',
    'target_artist',
    'must_include',
    'must_include_titles',
    'first_track',
    'closer',
    'closer_title',
    'continuation_mode',
    'count',
  ])
    key: _selectTracksTool.fields[key],
};

class _TrackRequirement {
  const _TrackRequirement(this.title, this.artist);

  factory _TrackRequirement.fromJson(Json row) =>
      _TrackRequirement(_string(row['title']), _string(row['artist']));

  final String title;
  final String artist;

  String get query => artist.isEmpty ? title : '$title $artist';

  bool matches(Track track) =>
      title.isNotEmpty &&
      _normalized(title) == _normalized(track.title) &&
      (artist.isEmpty || selectionArtistMatches(track, artist));
}

// Only facts used by continuation belong in the player snapshot.
const _continuationTerms = [
  'artists',
  'include_artists',
  'exclude_terms',
  'genres',
  'languages',
  'moods',
  'scenes',
];

String _selectionTerm(Object? value) {
  final term = _string(value);
  return term.length <= 160 && !RegExp(r'[\r\n]|://').hasMatch(term)
      ? term
      : '';
}

bool _namedInRequest(String text, String name) {
  final key = _normalized(name);
  if (key.isEmpty) return false;
  if (RegExp(r'^[a-z0-9]+$').hasMatch(key)) {
    final pattern = name
        .trim()
        .split(RegExp(r'\s+'))
        .map(RegExp.escape)
        .join(r'\s+');
    return RegExp(
      '(?<![a-z0-9])$pattern(?![a-z0-9])',
      caseSensitive: false,
    ).hasMatch(text);
  }
  return _normalized(text).contains(key);
}

List<String> _namedArtists(Json args, String userText) {
  final mode = _string(args['intent_mode']);
  final artists = selectionTerms(args['artists']);
  final primaryIsNamed =
      mode == 'artist_focus' &&
      args['artist_scope'] != 'Similar' &&
      args['similar'] != true &&
      _string(args['reference_context']).isEmpty &&
      args['use_current_style_anchor'] != true;
  final referenceKeys = artists.expand(musicArtistKeys).toSet();
  return [
        if (primaryIsNamed) ...artists,
        ...selectionTerms(args['include_artists']).where(
          (artist) =>
              primaryIsNamed ||
              !musicArtistKeys(artist).any(referenceKeys.contains),
        ),
      ]
      .where(
        (artist) =>
            _namedInRequest(userText, artist) ||
            musicArtistKeys(
              artist,
            ).any((name) => _namedInRequest(userText, name)),
      )
      .toSet()
      .toList();
}

Json _continuationGoal(Json args, List<String> namedArtists) {
  final catalog = _json(args['catalog']);
  final catalogName = _selectionTerm(catalog['name']);
  final artistFocus =
      args['intent_mode'] == 'artist_focus' &&
      args['artist_scope'] != 'Similar';
  final terms = <String, List<String>>{};
  for (final key in _continuationTerms) {
    final explicitOnly =
        key == 'include_artists' || key == 'artists' && artistFocus;
    final values = selectionTerms(args[key])
        .where((term) => !explicitOnly || namedArtists.contains(term))
        .map(_selectionTerm)
        .where((term) => term.isNotEmpty)
        .toList();
    if (values.isNotEmpty) terms[key] = values;
  }
  return {
    for (final key in [
      'intent_mode',
      'artist_scope',
      'playlist_name',
      'reference_context',
    ])
      if (_selectionTerm(args[key]).isNotEmpty) key: _selectionTerm(args[key]),
    if (artistFocus && _selectionTerm(args['artist_scope']).isEmpty)
      'artist_scope': 'Strict',
    for (final key in [
      'strict_semantics',
      'similar',
      'use_current_style_anchor',
    ])
      if (args[key] == true) key: true,
    ...terms,
    if (catalogName.isNotEmpty)
      'catalog': {
        'name': catalogName,
        'aliases': selectionTerms(
          catalog['aliases'],
        ).map(_selectionTerm).where((term) => term.isNotEmpty).toList(),
      },
  };
}

String _continuationMode(Json args, {String fallback = 'same_intent'}) {
  if (_string(_json(args['closer'])['title']).isNotEmpty ||
      _string(args['closer_title']).isNotEmpty) {
    return 'disabled';
  }
  return switch (args['continuation_mode']) {
    'disabled' => 'disabled',
    'single_loop' => 'single_loop',
    'same_intent' => 'same_intent',
    _ => fallback,
  };
}

List<_TrackRequirement> _namedTracks(Json args, String userText) {
  final isReference =
      args['similar'] == true ||
      args['artist_scope'] == 'Similar' ||
      args['intent_mode'] == 'contextual_continuation' ||
      _string(args['reference_context']).isNotEmpty ||
      args['use_current_style_anchor'] == true;
  return [
    if (!isReference)
      _TrackRequirement(
        _string(args['target_title']),
        _string(args['target_artist']),
      ),
    for (final key in ['requested_tracks', 'must_include'])
      ..._storedObjects(args[key]).map(_TrackRequirement.fromJson),
    for (final title in selectionTerms(args['must_include_titles']))
      _TrackRequirement(title, ''),
    _TrackRequirement.fromJson(_json(args['first_track'])),
    _TrackRequirement.fromJson(_json(args['closer'])),
    _TrackRequirement(_string(args['closer_title']), ''),
  ].where((track) => _namedInRequest(userText, track.title)).toList();
}

bool _namedCatalogTrack(Track track, Json args, String userText) {
  if (args['intent_mode'] != 'exact_catalog') return false;
  final catalog = _json(args['catalog']);
  final names = [
    _string(catalog['name']),
    ...selectionTerms(catalog['aliases']),
  ];
  return names.any((name) => _namedInRequest(userText, name)) &&
      names.any((name) => _normalized(name) == _normalized(track.album));
}

bool _directlyNamedTrack(Track track, String userText) {
  final text = _normalized(userText);
  final title = _normalized(track.title);
  final artist = _normalized(track.artist);
  if (title.isEmpty) return false;
  final named = text.replaceFirst(
    RegExp(r'^(?:播放|我想听|想听|只听|只放|就听|听一下|切到|听|播|放|pleaseplay|play)'),
    '',
  );
  return named == title ||
      named == '$artist的$title' ||
      named == '$title$artist';
}

extension _SelectionTools on _ToolTurn {
  Json? _draftPolicyForTracks(List<Track> tracks) {
    final receipt = _task?.receipts.values.where((row) {
      if (row['status'] != 'validated') return false;
      final policy = _json(row['draft_policy']);
      if (policy['operation'] == 'insert_next') return false;
      final keys = _storedObjects(
        row['tracks'],
      ).map((track) => track['key']).toList();
      return listEquals(keys, tracks.map((track) => track.key).toList());
    }).lastOrNull;
    return receipt == null ? null : _json(receipt['draft_policy']);
  }

  Json? _queueSelectionIssue(
    List<Track> tracks,
    Json args,
    String userText,
    Json? policy,
    Set<String> requested,
  ) {
    final direct = policy == null;
    final goal = direct ? args : _json(policy['goal']);
    final namedArtists = direct
        ? _namedArtists(args, userText)
        : selectionTerms(policy['requested_artists']);
    final namedTracks = direct
        ? _namedTracks(args, userText)
        : const <_TrackRequirement>[];
    final requestedKeys = selectionTerms(
      policy?['requested_track_keys'],
    ).toSet();
    final catalog = selectionCatalogNames(goal);
    final dimensions = selectionDimensions(goal);
    final excludes = selectionExcludes(goal);
    final artists = selectionTerms(goal['artists']);
    final strictArtist =
        goal['artist_scope'] == 'Strict' ||
        (goal['intent_mode'] == 'artist_focus' && goal['artist_scope'] == null);
    final artistScope = [
      ...artists,
      ...selectionTerms(goal['include_artists']),
    ];
    final rejected = tracks.where((track) {
      final named =
          requestedKeys.contains(track.key) ||
          namedTracks.any((item) => item.matches(track)) ||
          (direct && _namedCatalogTrack(track, args, userText)) ||
          (direct && _directlyNamedTrack(track, userText)) ||
          (direct &&
              goal['intent_mode'] == 'exact_track' &&
              _namedInRequest(userText, track.title));
      if (named) requested.add(track.key);
      return !app.allowsRecommendation(
            track,
            requestedArtists: namedArtists,
            specificallyRequested: named,
          ) ||
          (strictArtist &&
              artists.isNotEmpty &&
              !artistScope.any((a) => selectionArtistMatches(track, a))) ||
          excludedFromSelection(track, excludes) ||
          (catalog.isNotEmpty && !catalog.contains(_normalized(track.album))) ||
          (goal['strict_semantics'] == true &&
              !matchesStrictDimensions(track, dimensions));
    }).toList();
    if (rejected.isNotEmpty) {
      return {
        'ok': false,
        'status': 'recommendation_selection_mismatch',
        'message': '部分曲目不符合当前口味或本轮选曲条件，请核对后重新选曲。',
        'rejected_tracks': rejected.take(12).map(_trackRow).toList(),
      };
    }
    final count = args['count'];
    if (count is int && count != tracks.length) {
      return _failed('提交的曲目数与指定数量不同。');
    }
    if (direct) {
      final requested = _storedObjects(
        args['requested_tracks'],
      ).map(_TrackRequirement.fromJson).toList();
      final first = _TrackRequirement.fromJson(_json(args['first_track']));
      final closer = _TrackRequirement.fromJson(_json(args['closer']));
      if ((args['intent_mode'] == 'exact_track' &&
              requested.isNotEmpty &&
              (requested.length != tracks.length ||
                  requested.indexed.any(
                    (row) => !row.$2.matches(tracks[row.$1]),
                  ))) ||
          (first.title.isNotEmpty && !first.matches(tracks.first)) ||
          (closer.title.isNotEmpty && !closer.matches(tracks.last)) ||
          (_string(args['closer_title']).isNotEmpty &&
              _normalized(_string(args['closer_title'])) !=
                  _normalized(tracks.last.title))) {
        return _failed('提交的曲序与指定曲目或首尾约束不同。');
      }
    }
    return null;
  }

  Future<Json> _selectTracks(
    Json args,
    String userText,
    bool Function()? valid,
  ) async {
    final local = _localAssistantQueue;
    final mode = _string(args['intent_mode']);
    final operation = _string(args['operation']);
    final playlist = _string(args['playlist_name']);
    final query = _string(args['query']);
    final strict = args['strict_semantics'] == true;
    final exact = mode == 'exact_track';
    final catalog = _json(args['catalog']);
    final catalogNames = selectionCatalogNames(args);
    if (mode == 'exact_catalog' && catalogNames.isEmpty) {
      return _failed('需要可和专辑元数据核对的完整目录名称。');
    }
    if (mode == 'playlist' && playlist.isEmpty) return _failed('需要指定真实歌单。');

    final requested = _storedObjects(
      args['requested_tracks'],
    ).map(_TrackRequirement.fromJson).toList();
    final target = _TrackRequirement(
      _string(args['target_title']),
      _string(args['target_artist']),
    );
    if (exact && requested.isEmpty && target.title.isNotEmpty) {
      requested.add(target);
    }
    if (exact && requested.isEmpty) {
      return _failed('请用 requested_tracks 提供要精确匹配的曲目和顺序。');
    }
    if (requested.length > 50 || requested.any((item) => item.title.isEmpty)) {
      return _failed('需要 1–50 首有效的指定曲目。');
    }
    final required = args.containsKey('must_include')
        ? _storedObjects(
            args['must_include'],
          ).map(_TrackRequirement.fromJson).toList()
        : selectionTerms(
            args['must_include_titles'],
          ).map((title) => _TrackRequirement(title, '')).toList();
    final first = _TrackRequirement.fromJson(_json(args['first_track']));
    final closer = args.containsKey('closer')
        ? _TrackRequirement.fromJson(_json(args['closer']))
        : _TrackRequirement(_string(args['closer_title']), '');
    if (exact &&
        (first.title.isNotEmpty &&
                _normalized(first.title) !=
                    _normalized(requested.first.title) ||
            closer.title.isNotEmpty &&
                _normalized(closer.title) !=
                    _normalized(requested.last.title))) {
      return _failed('首尾要求与指定曲目的顺序冲突。');
    }
    final explicitCount = args['count'] as int?;
    final count =
        explicitCount ??
        (exact ? requested.length : (args['limit'] as int? ?? 12));
    if (count < 1 || count > 50 || exact && count != requested.length) {
      return _failed('曲目数应为 1–50，精确列表的数量需与指定曲目数一致。');
    }

    final artists = selectionTerms(args['artists']);
    final includedArtists = selectionTerms(args['include_artists']);
    final excludes = selectionExcludes(args);
    final artistScope =
        args['artist_scope'] ?? (mode == 'artist_focus' ? 'Strict' : 'Focus');
    final namedArtists = local ? _namedArtists(args, userText) : <String>[];
    final namedTracks = local
        ? _namedTracks(args, userText)
        : <_TrackRequirement>[];
    final namedPlaylist =
        local && mode == 'playlist' && _namedInRequest(userText, playlist);
    bool specificallyRequested(Track track) =>
        namedPlaylist ||
        namedTracks.any((item) => item.matches(track)) ||
        _namedCatalogTrack(track, args, userText);
    final dimensions = selectionDimensions(args);
    bool evidence(Track track, String dimension) =>
        hasSelectionDimension(track, dimension, dimensions[dimension]!);

    bool eligible(Track track) =>
        AppleMusic.supportsProvider(track.provider) &&
        (!local ||
            app.allowsRecommendation(
              track,
              requestedArtists: namedArtists,
              specificallyRequested: specificallyRequested(track),
            )) &&
        (catalogNames.isEmpty ||
            catalogNames.contains(_normalized(track.album))) &&
        (artistScope != 'Strict' ||
            artists.isEmpty ||
            [
              ...artists,
              ...includedArtists,
            ].any((artist) => selectionArtistMatches(track, artist))) &&
        !excludedFromSelection(track, excludes) &&
        (!strict || matchesStrictDimensions(track, dimensions));

    final reference = _string(args['reference_context']);
    final anchor = switch (reference) {
      'mentioned_track' => _known.where(target.matches).firstOrNull,
      'previous_intent' =>
        _shared.selectionDrafts.values.lastOrNull?.tracks.firstOrNull,
      'current_track' || 'current_style' || 'current_queue' => app.current,
      _ => args['use_current_style_anchor'] == true ? app.current : null,
    };
    final anchorGenres = anchor == null
        ? <String>{}
        : selectionTags(
            anchor,
            selectionFields['genres']!,
          ).map(selectionMetadataTerm).toSet();
    final makeRelative =
        mode == 'contextual_continuation' ||
        artistScope == 'Similar' ||
        args['similar'] == true;
    final initial = <Track>[];
    if (playlist.isNotEmpty) {
      if (['我的网盘', '网盘'].contains(playlist)) {
        initial.addAll(await app.cloud());
      } else {
        initial.addAll(
          await app.tracks(_playlist({'playlist_name': playlist})),
        );
      }
    } else {
      initial.addAll([
        if (reference == 'current_queue') ...app.queue,
        ...app.home,
        ...app.library,
        ...found.values,
        if (exact || requested.isNotEmpty || required.isNotEmpty)
          ...app.history,
      ]);
    }
    if (valid?.call() == false) return _failed('已停止当前选曲。');

    final needs = [
      if (target.title.isNotEmpty) target,
      if (first.title.isNotEmpty) first,
      ...requested,
      ...required,
      if (closer.title.isNotEmpty) closer,
    ];
    final queries = <String>{
      for (final track in needs)
        if (!initial.any(
          (candidate) => eligible(candidate) && track.matches(candidate),
        ))
          track.query,
      ...selectionTerms(catalog['search_queries']).take(4),
      ...artists,
      ...includedArtists,
      if (query.isNotEmpty &&
          initial.where(eligible).isEmpty &&
          !exact &&
          catalogNames.isEmpty)
        query,
    }..remove('');
    var queryFailures = 0;
    if (playlist.isEmpty) {
      final ordered = queries.take(60).toList();
      for (var offset = 0; offset < ordered.length; offset += 4) {
        if (valid?.call() == false) return _failed('已停止当前选曲。');
        final batch = ordered.skip(offset).take(4);
        final hits = await Future.wait(
          batch.map((query) async {
            try {
              return (await app.search(query)).take(20).toList();
            } on Exception {
              queryFailures++;
              return <Track>[];
            } on StateError {
              queryFailures++;
              return <Track>[];
            }
          }),
        );
        initial.addAll(hits.expand((rows) => rows));
      }
    }
    if (valid?.call() == false) return _failed('已停止当前选曲。');

    final eligibleTracks = _distinct(initial).where(eligible).toList();
    // Preserve an explicit playlist or sequence. For an open request, taste
    // breaks ties after satisfying the current turn's constraints.
    final considered = local && !exact && playlist.isEmpty
        ? app.rankEligibleTracks(eligibleTracks)
        : eligibleTracks;
    int rank(Track track) {
      var score = 0;
      if (artists.any((artist) => selectionArtistMatches(track, artist))) {
        score += 5;
      }
      if (dimensions.keys.any((key) => evidence(track, key))) {
        score +=
            dimensions.keys.where((key) => evidence(track, key)).length * 3;
      }
      if (makeRelative &&
          anchorGenres.isNotEmpty &&
          selectionTags(
            track,
            selectionFields['genres']!,
          ).map(selectionMetadataTerm).any(anchorGenres.contains)) {
        score += 4;
      }
      if (query.isNotEmpty && _matches(track, query.toLowerCase())) score += 2;
      if (makeRelative && track.key == anchor?.key) score -= 8;
      return score;
    }

    final ranked =
        considered.indexed
            .map((row) => (index: row.$1, track: row.$2, score: rank(row.$2)))
            .toList()
          ..sort((a, b) {
            final score = b.score.compareTo(a.score);
            return score == 0 ? a.index.compareTo(b.index) : score;
          });
    final candidates = ranked.map((item) => item.track).toList();
    final selected = <Track>[];
    final missing = <String>[];
    Track? match(_TrackRequirement item) =>
        candidates.where(item.matches).firstOrNull;
    void add(Track item) {
      if (!selected.any((entry) => entry.key == item.key)) selected.add(item);
    }

    if (exact) {
      for (final (index, item) in requested.indexed) {
        final hit = candidates
            .where(
              (track) =>
                  item.matches(track) &&
                  (index != 0 || first.title.isEmpty || first.matches(track)) &&
                  (index != requested.length - 1 ||
                      closer.title.isEmpty ||
                      closer.matches(track)),
            )
            .firstOrNull;
        if (hit == null) {
          missing.add(item.query);
        } else {
          selected.add(hit);
        }
      }
      for (final item in required) {
        if (!selected.any(item.matches)) missing.add(item.query);
      }
      for (final artist in includedArtists) {
        if (!selected.any((item) => selectionArtistMatches(item, artist))) {
          missing.add(artist);
        }
      }
    } else {
      final opening = first.title.isNotEmpty ? first : target;
      final closed = closer.title.isEmpty ? null : match(closer);
      for (final item in [
        if (opening.title.isNotEmpty) opening,
        ...requested,
        ...required,
      ]) {
        final track = match(item);
        if (track == null) {
          missing.add(item.query);
        } else if (track.key != closed?.key || item == opening) {
          add(track);
        }
      }
      if (closer.title.isNotEmpty && closed == null) missing.add(closer.query);
      for (final artist in [
        ...includedArtists,
        if (artistScope == 'Focus' && mode == 'artist_focus') ...artists,
      ]) {
        if ([
          ...selected,
          ?closed,
        ].any((item) => selectionArtistMatches(item, artist))) {
          continue;
        }
        final song = candidates
            .where((item) => selectionArtistMatches(item, artist))
            .firstOrNull;
        if (song == null) {
          missing.add(artist);
        } else {
          add(song);
        }
      }
      if (closed != null && selected.any((item) => item.key == closed.key)) {
        return _failed('同一曲目不能同时作为这份曲序的开头和结尾。');
      }
      final space = count - (closed == null ? 0 : 1);
      if (selected.length > space) return _failed('指定数量无法同时容纳全部必选曲目与首尾约束。');
      for (final track in candidates) {
        if (selected.length >= space) break;
        if (track.key != closed?.key) add(track);
      }
      if (closed != null) add(closed);
    }
    _remember(selected);
    final unspecified = [
      for (final dimension in dimensions.keys)
        if (selected.any((track) => !evidence(track, dimension))) dimension,
    ];
    if (missing.isNotEmpty ||
        selected.isEmpty ||
        (exact || explicitCount != null) && selected.length != count) {
      return {
        'ok': false,
        'status': 'requirements_unmet',
        'message': '能核实的曲目不足以满足选曲条件。',
        'missing': missing.toSet().toList(),
        'requested_count': count,
        'tracks': selected.map(_trackRow).toList(),
        'failed_catalog_queries': queryFailures,
        'unsearched_catalog_queries': playlist.isEmpty
            ? math.max(0, queries.length - 60)
            : 0,
      };
    }
    final id = _localId('selection');
    final policy = {
      'operation': operation,
      'preserve_current': args['preserve_current'] == true,
      'jump_to_inserted': args['jump_to_inserted'] == true,
      'continuation_mode': local
          ? _continuationMode(args)
          : _string(args['continuation_mode']),
      if (local) ...{
        'goal': _continuationGoal(args, namedArtists),
        'requested_artists': namedArtists,
        'requested_track_keys': selected
            .where(specificallyRequested)
            .map((track) => track.key)
            .toList(),
        if (closer.title.isNotEmpty) 'has_closer': true,
      },
    };
    final draft = (
      tracks: selected,
      scope: _shared.owner._accountScope,
      policy: policy,
    );
    if (_shared.selectionDrafts.length >= 24) {
      _shared.selectionDrafts.remove(_shared.selectionDrafts.keys.first);
    }
    _shared.selectionDrafts[id] = draft;
    return {
      'ok': true,
      'status': 'validated',
      'draft_id': id,
      'draftId': id,
      'tracks': selected.map(_trackRow).toList(),
      'count': selected.length,
      'draft_policy': policy,
      'unverified_dimensions': unspecified,
      if (makeRelative)
        'similarity_basis': anchorGenres.isEmpty
            ? 'no_verified_style_reference'
            : 'catalog_genre_metadata',
      'failed_catalog_queries': queryFailures,
      'unsearched_catalog_queries': playlist.isEmpty
          ? math.max(0, queries.length - 60)
          : 0,
    };
  }

  Future<Json> _commitSelected(
    Json args,
    bool Function()? valid,
    String userText,
  ) async {
    final id = _string(args['draft_id']);
    if (id.isEmpty) {
      if ((args['track_keys'] as List? ?? []).isEmpty) {
        return _failed('需要已验证草稿或有序曲目编号。');
      }
      return _playback(
        {...args, 'operation': 'replace'},
        valid,
        userText: userText,
      );
    }
    final fromMemory = _shared.selectionDrafts[id];
    final receipt = _task?.receipts.values
        .where((result) => result['draft_id'] == id && result['ok'] == true)
        .firstOrNull;
    final tracks =
        fromMemory?.tracks ??
        _storedObjects(
          receipt?['tracks'],
        ).map((row) => _find(_string(row['key']))).whereType<Track>().toList();
    if (tracks.isEmpty ||
        (fromMemory != null &&
            fromMemory.scope != _shared.owner._accountScope) ||
        (receipt != null &&
            fromMemory == null &&
            tracks.length != (receipt['tracks'] as List).length)) {
      return _failed('该选曲草稿已不可用，请重新验证曲目。');
    }
    final requestedKeys = args['track_keys'] as List?;
    final keys = tracks.map((track) => track.key).toList();
    if (requestedKeys != null && !listEquals(requestedKeys, keys)) {
      return _failed('提交的曲序与已验证草稿不同。');
    }
    _remember(tracks);
    final policy = fromMemory?.policy ?? _json(receipt?['draft_policy']);
    final operation = _string(policy['operation']);
    final preserve = policy['preserve_current'] == true;
    final jump = policy['jump_to_inserted'] == true;
    final applied = await _playback(
      {
        'operation': operation == 'insert_next' ? 'insert' : 'replace',
        'expected_revision': args['expected_revision'],
        'operation_id': args['operation_id'],
        'track_keys': keys,
        'preserve_current': operation != 'play_now' && preserve,
        'jump': jump,
        if (_localAssistantQueue && args.containsKey('continuation_mode'))
          'continuation_mode': args['continuation_mode'],
      },
      valid,
      userText: userText,
      selectionPolicy: policy,
    );
    if (applied['ok'] == true) {
      applied['draft_id'] = id;
      final continuation = _string(policy['continuation_mode']);
      if (!_localAssistantQueue && continuation.isNotEmpty) {
        applied['continuation_mode_requested'] = continuation;
      }
    }
    return applied;
  }
}

typedef _SelectionDraft = ({List<Track> tracks, String scope, Json policy});
