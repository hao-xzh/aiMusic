part of '../assistant.dart';

const _memoryDimensions = [
  'artist',
  'genre',
  'language',
  'vocal',
  'category',
  'listening_style',
];

const _text = {'type': 'string'};
const _integer = {'type': 'integer'};
const _boolean = {'type': 'boolean'};
const _strings = {'type': 'array', 'items': _text, 'maxItems': 80};

Json _choice(List<String> items) => {'type': 'string', 'enum': items};

final _trackLanguageSchema = _choice([
  'mandarin',
  'english',
  'cantonese',
  'japanese',
  'korean',
  'other',
  'unknown',
]);

class _Tool {
  const _Tool(
    this.name,
    this.title,
    this.description,
    this.fields, [
    this.required = const [],
  ]);

  final String name;
  final String title;
  final String description;
  final Json fields;
  final List<String> required;

  Json get schema => {
    'name': name,
    'description': description,
    'parameters': {
      'type': 'object',
      'properties': fields,
      'required': required,
      'additionalProperties': false,
    },
  };

  bool validates(Json args) {
    if (!required.every(args.containsKey)) return false;
    for (final entry in args.entries) {
      final schema = _json(fields[entry.key]);
      final value = entry.value;
      final valid = switch (schema['type']) {
        'string' => value is String && value.length <= 8000,
        'integer' => value is int,
        'array' =>
          value is List &&
              value.length <= (schema['maxItems'] as int? ?? 80) &&
              value.every((item) {
                final itemSchema = _json(schema['items']);
                return itemSchema['type'] == 'object'
                    ? item is Map && _matchesObject(itemSchema, _json(item))
                    : item is String && item.length <= 200;
              }),
        'boolean' => value is bool,
        'number' => value is num && value.isFinite,
        'object' => value is Map && _matchesObject(schema, _json(value)),
        _ => false,
      };
      if (!valid) return false;
      final allowed = schema['enum'];
      if (allowed is List && !allowed.contains(value)) return false;
    }
    return true;
  }
}

bool _matchesObject(Json schema, Json value) {
  final props = _json(schema['properties']);
  if (props.isEmpty) return true;
  final required = (schema['required'] as List? ?? [])
      .whereType<String>()
      .toList();
  return _Tool('', '', '', props, required).validates(value);
}

const _taskOnlyTools = {
  'plan_actions',
  'get_execution_context',
  'get_tool_result',
};

final _tools = <String, _Tool>{
  _retryFavoriteTool.name: _retryFavoriteTool,
  _onlineMediaTool.name: _onlineMediaTool,
  _selectTracksTool.name: _selectTracksTool,

  for (final tool in [
    const _Tool(
      'search_tracks',
      '查找歌曲',
      'Search enabled music catalogs and signed-in NetEase cloud disk, or use local for device files. '
          'Read search_source, matching_sources, unavailable_sources and no_match_sources. '
          'Use exact_match for a song or version explicitly named by the user, and use only real returned track keys.',
      {
        'query': _text,
        'platform': _text,
        'offset': _integer,
        'limit': _integer,
        'exact_match': _boolean,
      },
      ['query'],
    ),
    const _Tool(
      'list_playlists',
      '查找歌单',
      'Find actual playlists by name or source.',
      {
        'query': _text,
        'platform': _text,
        'offset': _integer,
        'limit': _integer,
      },
    ),
    const _Tool(
      'get_playlist_tracks',
      '读取歌单曲目',
      'Read real tracks for a playlist ID/name or the NetEase cloud disk (我的网盘).',
      {
        'playlist_id': _text,
        'playlist_name': _text,
        'platform': _text,
        'query': _text,
        'offset': _integer,
        'limit': _integer,
      },
    ),
    const _Tool(
      'recent_history',
      '查看播放历史',
      'Read songs the user actually played, newest first.',
      {'offset': _integer, 'limit': _integer},
    ),
    _Tool(
      'playback_tool',
      '操作播放队列',
      'Use state to get the current song, real track keys and revision. '
          'For queue edits use expected_revision from state and a unique operation_id. '
          'Use insert without anchor_key to play next while preserving the queue, set jump=true only to play immediately. '
          'Use replace for a new requested queue; use play for a chosen queued or searched song. '
          'When starting a new local queue from keys, give the real intent_mode and structured music constraints, including genres, languages, moods or scenes when applicable. '
          'The new queue defaults to same_intent. Choose disabled for explicit stopping or a fixed total, and single_loop only for explicit single-track repeat. '
          'Use next without a track key for the queued next song. A named next song is inserted after the current song without jumping. '
          'Move accepts ordered track_keys and defaults to placing them just after the current song. The receipt records applied operations.',
      {
        'operation': _choice([
          'state',
          'insert',
          'append',
          'replace',
          'remove',
          'move',
          'play',
          'pause',
          'seek',
          'set_mode',
          'next',
          'previous',
        ]),
        'expected_revision': _integer,
        'operation_id': _text,
        'track_key': _text,
        'track_keys': _strings,
        'anchor_key': _text,
        'queue_query': _text,
        'queue_offset': _integer,
        'queue_limit': _integer,
        'position_ms': _integer,
        'jump': _boolean,
        'preserve_current': _boolean,
        ..._directSelectionFields,
        'mode': _choice([
          'sequential',
          'repeat_one',
          'repeat_all',
          'shuffle',
          'ai_radio',
        ]),
      },
      ['operation'],
    ),
    _Tool(
      'commit_queue',
      '更新播放队列',
      'Apply a validated select_tracks draft or explicit ordered track keys, using the latest playback revision. '
          'A draft retains its order, required tracks and timing. '
          'For direct keys, provide the same intent and constraints as select_tracks. '
          'Use insert_next to queue the whole batch after the current song, or set jump_to_inserted to switch now. '
          'With replace_queue, preserve_current replaces the upcoming tracks while keeping the current song. play_now starts the new queue.',
      {
        'draft_id': _text,
        'track_keys': _strings,
        'expected_revision': _integer,
        'operation_id': _text,
        'operation': _choice(['replace_queue', 'play_now', 'insert_next']),
        'preserve_current': _boolean,
        'jump_to_inserted': _boolean,
        ..._directSelectionFields,
      },
      ['expected_revision', 'operation_id'],
    ),
    const _Tool(
      'skip_current',
      '切换下一首',
      'Skip to the already queued next song.',
      {},
    ),
    _Tool(
      'like_current',
      '更新收藏',
      'Like or unlike the current song. Set favorites_only only for an explicit liked-songs destination. '
          'Use track_language for the actual sung language, with unknown when uncertain.',
      {
        'like': _boolean,
        'favorites_only': _boolean,
        'track_language': _trackLanguageSchema,
      },
    ),
    _Tool(
      'like_track',
      '更新收藏',
      'Like or unlike a specific track using a real key or its exact title and optional artist. '
          'Set favorites_only only for an explicit liked-songs destination. Use track_language for the actual sung language.',
      {
        'like': _boolean,
        'track_key': _text,
        'title': _text,
        'artist': _text,
        'favorites_only': _boolean,
        'track_language': _trackLanguageSchema,
      },
    ),
    _Tool(
      'modify_playlist_current',
      '更新歌单',
      'Add or remove the current song or specified existing tracks from an editable playlist. '
          'Set add=true and replace_other_versions=true when explicitly asked to replace the other versions with this one.',
      {
        'playlist_id': _text,
        'playlist_name': _text,
        'platform': _text,
        'operation': _choice(['add', 'remove']),
        'add': _boolean,
        'replace_other_versions': _boolean,
        'track_keys': _strings,
      },
    ),
    const _Tool(
      'create_playlist_from_tracks',
      '创建歌单',
      'Create a playlist using name or playlist_name and add tracks by their real keys or exact title and optional artist. Only call when explicitly requested.',
      {
        'name': _text,
        'playlist_name': _text,
        'platform': _text,
        'track_keys': _strings,
        'tracks': {'type': 'array', 'items': _namedTrackSchema, 'maxItems': 50},
        'operation_id': _text,
      },
      ['operation_id'],
    ),
    const _Tool(
      'plan_actions',
      '安排任务',
      'Track or revise user goals for this task by stable ID. Existing actions with other IDs are kept. Planning alone does not execute actions.',
      {
        'actions': {
          'type': 'array',
          'maxItems': 32,
          'items': {
            'type': 'object',
            'properties': {'id': _text, 'description': _text, 'tool': _text},
            'required': ['id', 'description'],
            'additionalProperties': false,
          },
        },
      },
      ['actions'],
    ),
    const _Tool(
      'get_execution_context',
      '读取当前任务记录',
      'Read this task’s preserved user request, actions, tracks, and tool receipt references. Does not re-execute anything.',
      {'section': _text, 'query': _text, 'offset': _integer, 'limit': _integer},
    ),
    const _Tool(
      'get_tool_result',
      '读取工具回执',
      'Read a preserved result by its exact tool_call_id. Optional RFC 6901 json_pointer and offset/limit select a bounded section.',
      {
        'tool_call_id': _text,
        'json_pointer': _text,
        'json_pointers': {'type': 'array', 'items': _text, 'maxItems': 6},
        'max_chars': _integer,
        'offset': _integer,
        'limit': _integer,
      },
      ['tool_call_id'],
    ),
    _Tool(
      'taste_memory',
      '读取或更新偏好',
      'Search durable user music preferences or update explicit stable preferences. '
          'Writes require the current revision and a verbatim quote from the current user request. '
          'Never store one-off requests or infer dislikes. Search first for the latest revision. '
          'Keep conditions and exceptions together in listening_style. Only the user can edit facts from Settings. '
          'Prefer updating the specific preference rather than restoring a conflicting preference from history.',
      {
        'operation': _choice(['search', 'remember', 'forget']),
        'query': _text,
        'dimension': _choice(_memoryDimensions),
        'key': _text,
        'value': _text,
        'liked': _boolean,
        'scope': _choice(['long_term']),
        'evidence': _text,
        'source_sequence': _integer,
        'expected_revision': _integer,
        'offset': _integer,
        'limit': _integer,
      },
      ['operation'],
    ),
  ])
    tool.name: tool,
};

Json _trackRow(Track track) => {
  'key': track.key,
  'id': track.id,
  'title': track.title,
  'artist': track.artist,
  'album': track.album,
  'cover': track.cover,
  'provider': track.provider,
  'durationMs': track.durationMs,
};

Json _failed(String message) => {'ok': false, 'message': message};
typedef _Page<T> = ({List<T> rows, int? next});
_Page<T> _page<T>(
  Iterable<T> items,
  Json args, {
  int max = 40,
  String offsetName = 'offset',
  String limitName = 'limit',
}) {
  final offset = (args[offsetName] as int? ?? 0).clamp(0, 100000);
  final limit = (args[limitName] as int? ?? 12).clamp(1, max);
  final values = items.skip(offset).take(limit + 1).toList();
  return (
    rows: values.take(limit).toList(),
    next: values.length > limit ? offset + limit : null,
  );
}

bool _matches(Track track, String query) =>
    '${track.title} ${track.artist} ${track.album}'.toLowerCase().contains(
      query,
    );
String _normalized(String input) => input.toLowerCase().replaceAll(
  RegExp(r'[\s\p{P}\p{S}]', unicode: true),
  '',
);

class _AssistantTools {
  _AssistantTools(this.owner);

  final _Assistant owner;
  final receipts = <(String?, String), ({String input, Json output})>{};
  int revision = 0;
  int _index = -1;
  bool _playing = false;
  bool _external = false;
  String _queue = '';
  String _mode = '';
  bool mutating = false;
  _FavoriteRetry? favoriteRetry;
  final selectionDrafts = <String, _SelectionDraft>{};
  Json lastListeningRequest = {};

  _ToolTurn createTurn([_AgentTask? task]) => _ToolTurn(this, task);

  int get playerRevision {
    final app = owner.app;
    final queue = jsonEncode(app.queue.map((song) => song.key).toList());
    final mode = app.playbackMode;
    if (_queue != queue ||
        _index != app.index ||
        _playing != app.playing ||
        _external != app.externalPlayback ||
        _mode != mode) {
      revision++;
      _queue = queue;
      _index = app.index;
      _playing = app.playing;
      _external = app.externalPlayback;
      _mode = mode;
    }
    return revision;
  }

  Future<Json> mutate(
    Json args,
    String name,
    Future<Json> Function() run,
    bool Function()? valid,
    String? taskId,
  ) async {
    if (mutating) return _failed('正在处理另一条播放或资料指令，请稍后再试。');
    final operationId = _string(args['operation_id']);
    final encoded = _effectKey(name, args);
    final key = (taskId, operationId);
    final saved = receipts[key];
    if (operationId.isNotEmpty && saved != null) {
      return saved.input == encoded ? saved.output : _failed('操作编号已被使用。');
    }
    mutating = true;
    try {
      final result = await run();
      if (valid?.call() == false) return _failed('任务已停止。');
      if (operationId.isNotEmpty && result['ok'] == true) {
        if (receipts.length >= 128) receipts.remove(receipts.keys.first);
        receipts[key] = (output: result, input: encoded);
      }
      return result;
    } finally {
      mutating = false;
    }
  }
}

class _ToolTurn {
  _ToolTurn(this._shared, this._task);

  final _AssistantTools _shared;
  final _AgentTask? _task;
  Pipo get app => _shared.owner.app;
  bool get _localAssistantQueue => !app.externalPlayback;
  final found = <String, Track>{};
  final _exactSearchKeys = <String>{};

  List<Json> get schemas => [
    for (final tool in _tools.values)
      {'type': 'function', 'function': tool.schema},
  ];

  Iterable<Track> get _known => [
    ...app.queue,
    ...app.library,
    ...app.history,
    ...app.home,
    ..._shared.owner.messages.reversed.take(40).expand((turn) => turn.tracks),
    ...found.values,
  ].where(_availableToAssistant);

  bool _availableToAssistant(Track track) =>
      supportsMusicSource(track.provider) && !_isSavedRecording(track);

  Track? _find(String key) {
    final cached = found[key];
    if (cached != null && _availableToAssistant(cached)) {
      return cached;
    }
    return _known.where((song) => song.key == key).firstOrNull;
  }

  List<Track> _distinct(Iterable<Track> tracks) => {
    for (final track in tracks.where(
      (song) =>
          song.id.isNotEmpty &&
          song.id != 'null' &&
          _availableToAssistant(song),
    ))
      track.key: track,
  }.values.toList();

  List<Track> _resolve(Json args) {
    final keys =
        args['track_keys'] as List? ??
        [if (_string(args['track_key']).isNotEmpty) args['track_key']];
    final tracks = <Track>[];
    for (final key in keys) {
      final track = _find(_string(key));
      if (track == null) throw const _AssistantFailure('找不到指定曲目，请重新搜索。');
      tracks.add(track);
    }
    return tracks;
  }

  Json _trackPage(Iterable<Track> items, Json args, {int max = 40}) {
    final page = _page(_distinct(items), args, max: max);
    _remember(page.rows);
    return {
      'ok': true,
      'tracks': page.rows.map(_trackRow).toList(),
      'next_offset': page.next,
    };
  }

  void _remember(Iterable<Track> tracks) {
    for (final track in tracks) {
      if (!_availableToAssistant(track)) continue;
      found.remove(track.key);
      found[track.key] = track;
    }
    while (found.length > 240) {
      final key = found.keys.first;
      found.remove(key);
      _exactSearchKeys.remove(key);
    }
  }

  Future<Json> call(
    String name,
    Json args, {
    String userText = '',
    bool Function()? valid,
  }) async {
    final tool = _tools[name];
    if (tool == null || !tool.validates(args)) return _failed('工具或参数不可用。');
    if (!supportsMusicSource(_string(args['platform']))) {
      return _failed('当前音源暂不可用');
    }
    if (valid?.call() == false) return _failed('任务已停止。');
    Future<Json> mutate(Future<Json> Function() run) =>
        _shared.mutate(args, name, run, valid, _task?.id);
    try {
      switch (name) {
        case 'search_tracks':
          return await _search(args, valid);
        case 'list_playlists':
          final query = _string(args['query']).toLowerCase();
          final platform = _string(args['platform']);
          final page = _page(
            app.playlists.where(
              (item) =>
                  item.name.toLowerCase().contains(query) &&
                  (platform.isEmpty || item.provider == platform),
            ),
            args,
          );
          return {
            'ok': true,
            'playlists': page.rows
                .map((playlist) => playlist.toJson())
                .toList(),
            'next_offset': page.next,
          };
        case 'get_playlist_tracks':
          final name = _string(args['playlist_name']);
          final query = _string(args['query']).toLowerCase();
          final tracks =
              ['我的网盘', '网盘'].contains(name) ||
                  args['platform'] == 'netease_cloud'
              ? await app.cloud()
              : await app.tracks(_playlist(args));
          return _trackPage(
            tracks.where((track) => _matches(track, query)),
            args,
          );
        case 'recent_history':
          return _trackPage(app.history, args);
        case 'select_tracks':
          return await _selectTracks(args, userText, valid);
        case 'playback_tool' when args['operation'] == 'state':
          return _state(args);
        case 'playback_tool':
          if (_string(args['operation_id']).isEmpty) {
            return _failed('需要唯一的播放操作编号。');
          }
          return await mutate(() => _playback(args, valid, userText: userText));
        case 'commit_queue':
          if (_string(args['operation_id']).isEmpty) {
            return _failed('需要唯一的播放操作编号。');
          }
          return await mutate(() => _commitSelected(args, valid, userText));
        case 'skip_current':
          return await mutate(
            () => _playback({
              'operation': 'next',
              'expected_revision': _shared.playerRevision,
            }, valid),
          );
        case 'like_current':
        case 'like_track':
          return await mutate(() => _libraryFavorite(args, name, valid));
        case 'retry_favorite':
          return await mutate(() => _retryFavorite(valid));
        case 'analyze_online_media':
          return await _onlineMediaMetadata(args, valid);
        case 'modify_playlist_current':
        case 'create_playlist_from_tracks':
          return await mutate(() => _libraryPlaylist(args, name, valid));
        case 'plan_actions':
          return _task?.savePlan(args) ?? _failed('当前没有可记录的对话任务。');
        case 'get_execution_context':
          return _readTask(args);
        case 'get_tool_result':
          return _readReceipt(args);
        case 'taste_memory':
          if (args['operation'] == 'search') {
            return await _shared.owner.taste(
              args,
              userText,
              valid,
              task: _task,
            );
          }
          return await mutate(
            () => _shared.owner.taste(args, userText, valid, task: _task),
          );
      }
    } on _AssistantFailure catch (error) {
      return _failed(error.message);
    } on StateError catch (error) {
      return _failed(_limited(error.message, 240));
    } on ArgumentError {
      return _failed('工具参数超出支持范围。');
    } on Exception {
      if (name == 'create_playlist_from_tracks' ||
          name == 'modify_playlist_current') {
        return {
          'ok': false,
          'status': 'unknown',
          'message': '歌单操作未确认，请先核对歌单状态。',
        };
      }
      return _failed('未能完成操作，请检查当前状态和音乐账号。');
    }
    return _failed('工具不可用。');
  }

  Future<Json> _search(Json args, bool Function()? valid) async {
    final query = _string(args['query']);
    if (query.isEmpty) return _failed('需要提供歌曲、歌手或专辑。');
    final platform = _string(args['platform']);
    final enabled = app.orderedSearchSources;
    final publicPlatform = platform == 'netease_cloud' ? 'netease' : platform;
    if (platform.isNotEmpty &&
        platform != 'local' &&
        !enabled.contains(publicPlatform)) {
      return {
        ..._failed('此搜索来源未启用。'),
        'error': 'platform_disabled',
        'platform': platform,
      };
    }
    final scope = _shared.owner._accountScope;
    final offset = (args['offset'] as int? ?? 0).clamp(0, 3000);
    final limit = (args['limit'] as int? ?? 12).clamp(1, 20);
    final exact = args['exact_match'] == true;
    final normalized = _normalized(query);
    bool exactMatch(Track track) =>
        normalized == _normalized(track.title) ||
        normalized == _normalized('${track.title} ${track.artist}') ||
        normalized == _normalized('${track.artist} ${track.title}');
    bool literalMatch(Track track) =>
        exactMatch(track) || _matches(track, query.toLowerCase());
    final sources = [
      if (platform.isEmpty) ...enabled,
      if (enabled.contains(platform)) platform,
      if (platform == 'netease_cloud' ||
          (platform.isEmpty && enabled.contains('netease') ||
                  platform == 'netease') &&
              app.accounts['netease'] != null)
        'netease_cloud',
      if (platform.isEmpty || platform == 'local') 'local',
    ];
    final groups = await Future.wait(
      sources.map((source) async {
        try {
          final rows = switch (source) {
            'netease_cloud' =>
              (await app.cloud()).where(literalMatch).skip(offset),
            'local' => _distinct(
              _known.where(
                (track) => track.provider == 'local' && literalMatch(track),
              ),
            ).skip(offset),
            _ => await app.search(query, provider: source, offset: offset),
          };
          final tracks = _distinct(rows);
          return (source: source, tracks: tracks, available: true);
        } on StateError {
          return (source: source, tracks: <Track>[], available: false);
        } on Exception {
          return (source: source, tracks: <Track>[], available: false);
        }
      }),
    );
    if (valid?.call() == false) return _failed('任务已停止。');
    if (scope != _shared.owner._accountScope) return _failed('音乐账号已变化，请重新搜索。');

    if (platform.isEmpty || enabled.contains(platform)) {
      final recent = _distinct(
        _known.where(
          (track) =>
              enabled.contains(track.provider) &&
              (platform.isEmpty || track.provider == platform) &&
              track.extra['cloud'] != true &&
              literalMatch(track),
        ),
      ).skip(offset).take(limit + 1).toList();
      if (recent.isNotEmpty) {
        groups.add((source: 'recent_results', tracks: recent, available: true));
      }
    }

    final preferred = app.preferredRecommendationSource;
    final ordered = [
      ...groups.where((group) => group.source == preferred),
      ...groups.where((group) => group.source != preferred),
    ];
    final bySource = {
      for (final group in ordered)
        group.source: exact
            ? [
                ...group.tracks.where(exactMatch),
                ...group.tracks.where((track) => !exactMatch(track)),
              ]
            : group.tracks,
    };
    final provenance = <String, Set<String>>{};
    final seen = <Track>[];
    final byQuery = <String, Track>{};
    for (var i = 0; i < limit; i++) {
      for (final tracks in bySource.values) {
        if (i >= tracks.length) continue;
        final track = tracks[i];
        byQuery.putIfAbsent(track.key, () => track);
      }
    }
    for (final group in bySource.entries) {
      for (final track in group.value.take(limit)) {
        (provenance[track.key] ??= <String>{}).add(group.key);
        seen.add(track);
      }
    }
    final unavailable = groups
        .where((group) => !group.available)
        .map((group) => group.source)
        .toList();
    final visible = [
      if (exact) ...byQuery.values.where(exactMatch),
      ...byQuery.values.where((track) => !exact || !exactMatch(track)),
    ];
    _remember(visible);
    if (exact) {
      _exactSearchKeys.addAll(
        visible.where(exactMatch).map((track) => track.key),
      );
    }
    return {
      'ok': visible.isNotEmpty,
      'query': query,
      'tracks': visible.map((track) {
        final matched = <String>{
          ...provenance[track.key]!,
          for (final other in seen)
            if (other.key != track.key && sameMusicRecording(track, other))
              ...provenance[other.key]!,
        };
        return {
          ..._trackRow(track),
          'search_source': provenance[track.key]!.first,
          'matching_sources': matched.toList(),
          if (exact) 'exact_match': exactMatch(track),
          if (!exact && !app.allowsRecommendation(track))
            'low_selection_priority': true,
        };
      }).toList(),
      'preferred_platform': preferred,
      'unavailable_sources': unavailable,
      'no_match_sources': [
        for (final group in groups)
          if (group.available && group.tracks.isEmpty) group.source,
      ],
      'next_offset': groups.any((group) => group.tracks.length > limit)
          ? offset + limit
          : null,
      if (visible.isEmpty)
        'error': unavailable.isEmpty
            ? 'no_search_results'
            : 'music_search_unavailable',
    };
  }

  Playlist _playlist(Json args) {
    final id = _string(args['playlist_id']);
    final name = _string(args['playlist_name']);
    final platform = _string(args['platform']);
    if (id.isEmpty && name.isEmpty) throw const _AssistantFailure('需要指定歌单。');
    final matches = app.playlists.where(
      (item) =>
          (platform.isEmpty || item.provider == platform) &&
          (id.isNotEmpty ? item.id == id || item.key == id : item.name == name),
    );
    return matches.length == 1
        ? matches.single
        : throw const _AssistantFailure('没有找到唯一匹配的歌单，请先查找歌单。');
  }

  Json _state(Json args) {
    final query = _string(args['queue_query']).toLowerCase();
    final slice = _page(
      app.queue.where((track) => _matches(track, query)),
      {
        'queue_offset':
            args['queue_offset'] ??
            (query.isEmpty ? math.max(app.index - 2, 0) : 0),
        'queue_limit': args['queue_limit'],
      },
      offsetName: 'queue_offset',
      limitName: 'queue_limit',
    );
    final current = app.current;
    return {
      'ok': true,
      'revision': _shared.playerRevision,
      'current': current == null ? null : _trackRow(current),
      'playing': app.playing,
      'buffering': app.loading,
      'playback_error': app.playbackError,
      'position_ms': app.clock.value,
      'duration_ms': app.durationMs,
      'index': app.index,
      'mode': app.playbackMode,
      'queue_count': app.queue.length,
      'queue': slice.rows.map(_trackRow).toList(),
      'next_offset': slice.next,
      'observation_source': 'live_player',
      'observed_at_ms': DateTime.now().millisecondsSinceEpoch,
      'presentation': assistantPresentation(current?.key),
    };
  }

  void _recordPlaylist(List<Track> tracks, {bool inserted = false}) {
    final task = _task;
    if (task == null || tracks.isEmpty || task.steps.isEmpty) return;
    final known = task.cards.map((track) => track.key).toSet();
    task.cards.addAll(tracks.where((track) => known.add(track.key)));
    task.steps.last
      ..playlistKeys = tracks.map((track) => track.key).toList()
      ..inserted = inserted;
  }

  Future<Json> _playback(
    Json args,
    bool Function()? valid, {
    String userText = '',
    Json? selectionPolicy,
    bool directCommit = false,
  }) async {
    final local = _localAssistantQueue;
    var operation = _string(args['operation']);
    if (args['expected_revision'] != _shared.playerRevision) {
      return _failed('播放队列或播放状态已变化，请先查询。');
    }
    final specified =
        args.containsKey('track_key') || args.containsKey('track_keys');
    if (args.containsKey('track_key') && args.containsKey('track_keys')) {
      return _failed('请只提供一组曲目编号。');
    }
    final tracks = _resolve(args);
    final selected = tracks.firstOrNull;
    final intent = _selectionArguments(args);
    if (operation == 'next' && specified) {
      if (selected == null) return _failed('需要指定下一首曲目。');
      operation = 'insert';
      args = {...args, 'jump': false}..remove('anchor_key');
    }
    if (directCommit && selected != null) {
      final issue = _selectionContractIssue(intent, keys: tracks);
      if (issue != null) return issue;
      if (tracks.length > 50 ||
          tracks.map((track) => track.key).toSet().length != tracks.length) {
        return _failed('提交需要 1–50 首不重复的曲目。');
      }
      final playlistName = _string(intent['playlist_name']);
      if (playlistName.isNotEmpty) {
        final scope = _shared.owner._accountScope;
        final platform = _string(intent['platform']);
        final playlist =
            platform == 'netease_cloud' || ['我的网盘', '网盘'].contains(playlistName)
            ? await app.cloud()
            : await app.tracks(_playlist(intent));
        final keys = playlist.map((track) => track.key).toSet();
        if (!tracks.every((track) => keys.contains(track.key))) {
          return _failed('提交的曲目不全在指定歌单内。');
        }
        if (valid?.call() == false ||
            scope != _shared.owner._accountScope ||
            args['expected_revision'] != _shared.playerRevision) {
          return _failed('播放状态已变化，请先查询。');
        }
      }
      if (!local) {
        final issue = _queueSelectionIssue(
          tracks,
          intent,
          userText,
          null,
          <String>{},
          checkPreference: false,
        );
        if (issue != null) return issue;
      }
    }
    if (_task?.hasUpdates == true) return _failed('用户已补充条件，未应用旧指令。');
    if (app.externalPlayback && operation != 'set_mode') {
      final confirmed = await app.applyRoomCommand(operation, tracks, args);
      if (valid?.call() == false) return _failed('任务已停止。');
      if (!confirmed) {
        return {
          'ok': false,
          'status': 'unknown',
          'message': '房间操作未确认，请先核对房间状态。',
        };
      }
      if (['insert', 'append', 'replace', 'play'].contains(operation)) {
        _recordPlaylist(tracks, inserted: operation == 'insert');
      }
      return {
        'ok': true,
        'status': 'confirmed',
        'message': '房间已确认指令，请查询房间状态核对播放结果。',
      };
    }
    final queued = selected == null
        ? -1
        : app.queue.indexWhere((track) => track.key == selected.key);
    final newLocalQueue =
        local &&
        selected != null &&
        (operation == 'replace' ||
            operation == 'play' && (queued < 0 || tracks.length > 1));
    String? appliedContinuation;
    int? selectionRevision;
    String switchedTo(Track requested) {
      // Automatic skips keep this selection. A later user action owns its own.
      final current =
          !app.externalPlayback &&
              selectionRevision == app.playbackSelectionRevision &&
              (app.playing || app.loading)
          ? app.current
          : null;
      return '已切换到 ${(current ?? requested).title}';
    }

    if (local &&
        selected != null &&
        (newLocalQueue || operation == 'insert' || operation == 'append')) {
      final matchingDraft =
          selectionPolicy ??
          (newLocalQueue ? _draftPolicyForTracks(tracks) : null);
      final hasNewGoal = _directSelectionFields.keys.any(
        (key) =>
            key != 'continuation_mode' &&
            key != 'count' &&
            args.containsKey(key),
      );
      final policy =
          selectionPolicy ??
          (hasNewGoal || directCommit ? null : matchingDraft);
      if (policy == null && !directCommit && args.containsKey('intent_mode')) {
        final issue = _selectionContractIssue(intent, keys: tracks);
        if (issue != null) return issue;
      }
      final requested = <String>{};
      final issue = _queueSelectionIssue(
        tracks,
        intent,
        userText,
        policy,
        requested,
      );
      if (issue != null) return issue;
      if (newLocalQueue) {
        final continuation = policy?['has_closer'] == true
            ? 'disabled'
            : _continuationMode(
                intent,
                fallback: _continuationMode(policy ?? {}),
              );
        final goal = policy == null
            ? _continuationGoal(intent, _namedArtists(intent, userText))
            : _json(policy['goal']);
        final playback = app.playAssistantQueue(
          tracks,
          continuation: continuation,
          goal: goal,
          requestedKeys: requested,
          preserveCurrent:
              operation == 'replace' && args['preserve_current'] == true,
        );
        selectionRevision = app.playbackSelectionRevision;
        if (!await playback) {
          return _failed(app.playbackError ?? '新播放队列未应用，请重新查询播放状态。');
        }
        if (valid?.call() == false) return _failed('任务已停止。');
        appliedContinuation = continuation;
        _shared.lastListeningRequest = {
          'intent_mode': requested.length == tracks.length
              ? 'exact_track'
              : 'open_recommendation',
          ...goal,
          'continuation_mode': continuation,
          'anchor_track_key': selected.key,
          'anchor_track_keys': tracks
              .take(50)
              .map((track) => track.key)
              .toList(),
        };
      }
    }
    var message = '已更新播放队列';
    switch (operation) {
      case 'insert':
        if (tracks.isEmpty) return _failed('需要指定歌曲。');
        if (app.queue.isEmpty) return _failed('当前没有播放队列，请用 play 播放。');
        final anchor = _string(args['anchor_key']);
        final at = anchor.isEmpty
            ? app.index
            : app.queue.indexWhere((track) => track.key == anchor);
        if (at < 0) return _failed('找不到队列中的插入位置。');
        if (at == app.index) {
          app.enqueue(tracks, next: true);
        } else {
          final previousLength = app.queue.length;
          app.enqueue(tracks);
          for (var i = 0; i < tracks.length; i++) {
            app.reorder(previousLength + i, at + i + 1);
          }
        }
        if (args['jump'] == true) {
          final playback = app.jump(at + 1);
          selectionRevision = app.playbackSelectionRevision;
          await playback;
          message = switchedTo(selected!);
        }
      case 'append':
        if (tracks.isEmpty) return _failed('需要指定歌曲。');
        app.enqueue(tracks);
      case 'replace':
        if (tracks.isEmpty) return _failed('需要指定歌曲。');
        if (newLocalQueue) {
          message = '已应用新播放队列';
        } else if (args['preserve_current'] == true && app.current != null) {
          for (var index = app.queue.length - 1; index > app.index; index--) {
            app.removeAt(index);
          }
          app.enqueue(tracks);
        } else {
          await app.play(tracks);
          message = '已应用新播放队列';
        }
      case 'play':
        if (selected != null) {
          if (!newLocalQueue) {
            final playback = queued >= 0 ? app.jump(queued) : app.play(tracks);
            selectionRevision = app.playbackSelectionRevision;
            await playback;
          }
          message = switchedTo(selected);
        } else {
          if (app.current == null) return _failed('当前没有可播放的曲目。');
          await app.setPlaying(true);
          message = '已继续播放';
        }
      case 'pause':
        await app.setPlaying(false);
        message = '已暂停';
      case 'next':
        final at = app.index;
        final current = app.current;
        if (at < 0 ||
            (app.queue.length <= 1 && app.playbackMode != 'AiRadio')) {
          return _failed('队列里没有下一首。');
        }
        await app.next();
        if (app.index == at && app.current?.key == current?.key) {
          return _failed(app.playbackError ?? '队列里没有下一首。');
        }
        message = '已切换到下一首';
      case 'previous':
        final at = app.index;
        if (at < 0) return _failed('当前没有可播放的曲目。');
        await app.previous();
        message = app.index == at ? '已回到当前歌曲开头' : '已切换到上一首';
      case 'seek':
        final position = args['position_ms'];
        if (position is! int || position < 0 || app.current == null) {
          return _failed('需要有效的播放进度。');
        }
        await app.seek(position);
        message = '已跳转播放进度';
      case 'set_mode':
        final mode = const {
          'sequential': 'OrderOnce',
          'repeat_one': 'SingleLoop',
          'repeat_all': 'PlaylistLoop',
          'shuffle': 'ShufflePlay',
          'ai_radio': 'AiRadio',
        }[args['mode']];
        if (mode == null) return _failed('需要有效的播放模式。');
        await app.setPref('playbackMode', mode);
        message = '已更新播放模式';
      case 'remove':
        if (tracks.isEmpty) return _failed('需要指定歌单内曲目。');
        final indexes =
            tracks
                .map(
                  (track) =>
                      app.queue.indexWhere((item) => item.key == track.key),
                )
                .toSet()
                .toList()
              ..sort((a, b) => b.compareTo(a));
        if (indexes.contains(-1) || indexes.contains(app.index)) {
          return _failed('不能移除当前曲目或队列之外的曲目。');
        }
        for (final index in indexes) {
          app.removeAt(index);
        }
      case 'move':
        if (tracks.isEmpty) return _failed('需要指定移动的曲目。');
        final keys = tracks.map((track) => track.key).toSet();
        final currentKey = app.current?.key;
        final explicit = _string(args['anchor_key']);
        final queuedKeys = app.queue.map((track) => track.key).toList();
        var anchorIndex = explicit.isEmpty
            ? app.index
            : queuedKeys.indexOf(explicit);
        if (anchorIndex < 0 ||
            anchorIndex >= queuedKeys.length ||
            (explicit.isNotEmpty &&
                anchorIndex != queuedKeys.lastIndexOf(explicit)) ||
            keys.contains(queuedKeys[anchorIndex]) ||
            keys.contains(currentKey) ||
            keys.length != tracks.length ||
            keys.any(
              (key) =>
                  !queuedKeys.contains(key) ||
                  queuedKeys.indexOf(key) != queuedKeys.lastIndexOf(key),
            )) {
          return _failed('请选择有效的移动位置。');
        }
        for (final key in keys) {
          final from = queuedKeys.indexOf(key);
          final after = anchorIndex + 1;
          app.reorder(from, after);
          queuedKeys.removeAt(from);
          anchorIndex = from < after ? after - 1 : after;
          queuedKeys.insert(anchorIndex, key);
        }
      default:
        return _failed('未知播放操作。');
    }
    final requestsPlayback =
        !newLocalQueue &&
        (['play', 'next', 'previous'].contains(operation) ||
            (operation == 'insert' && args['jump'] == true) ||
            (operation == 'replace' && args['preserve_current'] != true));
    if (valid?.call() == false) return _failed('任务已停止。');
    final playbackError = app.playbackError;
    if (requestsPlayback && playbackError != null && playbackError.isNotEmpty) {
      return _failed(playbackError);
    }
    if (['insert', 'append', 'replace', 'play'].contains(operation)) {
      _recordPlaylist(
        operation == 'play' && !newLocalQueue && queued >= 0
            ? [selected!]
            : tracks,
        inserted: operation == 'insert',
      );
    }
    return {
      'ok': true,
      'status': 'applied',
      'message': message,
      'continuation_mode': ?appliedContinuation,
      ..._state({}),
    };
  }

  Json _readTask(Json args) {
    final task = _task;
    if (task == null) return _failed('当前没有可读取的对话任务。');
    final section = _string(args['section']);
    if (![
      '',
      'overview',
      'actions',
      'plan',
      'drafts',
      'tracks',
      'tool_results',
      'user_inputs',
      'history',
    ].contains(section)) {
      return _failed('当前未提供此任务记录范围。');
    }
    final Iterable<Object?> data = switch (section) {
      'actions' => task.steps.map((step) => step.toJson()),
      'tracks' => found.values.map(_trackRow),
      'tool_results' => task.receipts.entries.map(
        (entry) => {
          'tool_call_id': entry.key,
          'ok': entry.value['ok'],
          'message': entry.value['message'],
        },
      ),
      'user_inputs' => [
        for (final (index, input) in task.inputs.indexed)
          {'sequence': index, 'text': input},
      ],
      'plan' => task.plan,
      'drafts' =>
        task.receipts.values
            .where((item) => item.containsKey('draft_id'))
            .map(
              (item) => {
                'draft_id': item['draft_id'],
                'policy': item['draft_policy'],
              },
            ),
      'history' => _shared.owner.messages.map(
        (message) => {'role': message.role, 'text': message.text},
      ),
      '' || 'overview' => [
        {
          'request': task.text,
          'latest_input': task.inputs.last,
          'input_sequence': task.inputs.length - 1,
          'plan': task.plan,
          'round': task.round,
          'read_only': task.readOnly,
          'receipt_count': task.receipts.length,
        },
      ],
      _ => [],
    };
    final query = _string(args['query']).toLowerCase();
    final page = _page(
      query.isEmpty
          ? data
          : data.where(
              (item) => jsonEncode(item).toLowerCase().contains(query),
            ),
      args,
      max: 24,
    );
    return {
      'ok': true,
      'section': section.isEmpty ? 'overview' : section,
      'items': page.rows,
      'next_offset': page.next,
    };
  }

  Json _readReceipt(Json args) {
    final reference = _string(args['tool_call_id']);
    Object? data = _task?.receipts[reference];
    if (data == null) return _failed('该回执不在当前任务的记录中。');
    final pointers = args['json_pointers'] as List? ?? [];
    if (pointers.isNotEmpty) {
      final single = {...args}..remove('json_pointers');
      final parts = [
        for (final path in pointers)
          _readReceipt({...single, 'json_pointer': path}),
      ];
      return {
        'ok': parts.every((row) => row['ok'] == true),
        'tool_call_id': reference,
        'results': parts,
      };
    }
    final pointer = _string(args['json_pointer']);
    if (pointer.isNotEmpty) {
      if (!pointer.startsWith('/')) return _failed('回执路径格式无效。');
      for (final token in pointer.substring(1).split('/')) {
        final key = token.replaceAll('~1', '/').replaceAll('~0', '~');
        final index = int.tryParse(key);
        if (data is Map && data.containsKey(key)) {
          data = data[key];
        } else if (data is List &&
            index != null &&
            index >= 0 &&
            index < data.length) {
          data = data[index];
        } else {
          return _failed('回执路径不存在。');
        }
      }
    }
    if (data is String) {
      final offset = (args['offset'] as int? ?? 0).clamp(0, data.length);
      final end = math.min(
        data.length,
        offset + (args['max_chars'] as int? ?? 2000).clamp(1, 4000),
      );
      return {
        'ok': true,
        'tool_call_id': reference,
        'json_pointer': pointer,
        'result': data.substring(offset, end),
        'next_offset': end < data.length ? end : null,
      };
    }
    // Large nested values use one stable character cursor. Do not page the
    // rows first and then apply the same offset a second time to the excerpt.
    final encoded = jsonEncode(data);
    if (encoded.length > 10000 && data is Map) {
      final offset = (args['offset'] as int? ?? 0).clamp(0, encoded.length);
      final end = math.min(
        encoded.length,
        offset + (args['max_chars'] as int? ?? 2000).clamp(1, 4000),
      );
      return {
        'ok': true,
        'tool_call_id': reference,
        'json_pointer': pointer,
        'json_excerpt': encoded.substring(offset, end),
        'next_offset': end < encoded.length ? end : null,
      };
    }
    final page = switch (data) {
      List<Object?> rows => _page(rows, args, max: 24),
      Map row => _page(
        row.entries.map((entry) => {'key': entry.key, 'value': entry.value}),
        args,
        max: 24,
      ),
      _ => null,
    };
    return {
      'ok': true,
      'tool_call_id': reference,
      'json_pointer': pointer,
      'result': page?.rows ?? data,
      'next_offset': page?.next,
    };
  }
}
