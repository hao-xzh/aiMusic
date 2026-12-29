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

const _taskOnlyTools = {'get_execution_context', 'get_tool_result'};

final _tools = <String, _Tool>{
  for (final tool in _workbenchTools) tool.name: tool,
  _retryFavoriteTool.name: _retryFavoriteTool,
  _refreshStudioMetadataTool.name: _refreshStudioMetadataTool,
  _onlineMediaTool.name: _onlineMediaTool,
  _selectTracksTool.name: _selectTracksTool,

  for (final tool in [
    const _Tool(
      'search_tracks',
      '查找歌曲',
      'Search available music catalogs, on-device library and recent results. Use real track keys for further actions.',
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
          'When starting a new local desktop queue from keys, give the real intent_mode and structured music constraints, including genres, languages, moods or scenes when applicable. '
          'The new queue defaults to same_intent. Choose disabled for explicit stopping or a fixed total, and single_loop only for explicit single-track repeat. '
          'Use next without a track key for the queued next song. The receipt records applied operations.',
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
          'A draft retains its order, required tracks, and replace/insert behavior. '
          'For direct keys on the local desktop player, provide the same intent and constraints as select_tracks.',
      {
        'draft_id': _text,
        'track_keys': _strings,
        'expected_revision': _integer,
        'operation_id': _text,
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
    const _Tool(
      'like_current',
      '更新收藏',
      'Like or unlike the current song. Reads the actual favorite state afterwards.',
      {'like': _boolean},
      ['like'],
    ),
    const _Tool(
      'like_track',
      '更新收藏',
      'Like or unlike a track found through Pipo.',
      {'like': _boolean, 'track_key': _text},
      ['like', 'track_key'],
    ),
    const _Tool(
      'modify_playlist_current',
      '更新歌单',
      'Add or remove the current song or specified existing tracks from an actual playlist you can edit.',
      {
        'playlist_id': _text,
        'playlist_name': _text,
        'platform': _text,
        'operation': _text,
        'track_keys': _strings,
      },
      ['operation'],
    ),
    const _Tool(
      'create_playlist_from_tracks',
      '创建歌单',
      'Create a playlist and add tracks with keys returned by tools. Only call when explicitly requested.',
      {
        'name': _text,
        'platform': _text,
        'track_keys': _strings,
        'operation_id': _text,
      },
      ['name', 'operation_id'],
    ),
    const _Tool(
      'get_execution_context',
      '读取当前任务记录',
      'Read this task’s preserved user request, actions, tracks, and tool receipt references. Does not re-execute anything.',
      {'section': _text, 'offset': _integer, 'limit': _integer},
    ),
    const _Tool(
      'get_tool_result',
      '读取工具回执',
      'Read a preserved result by its exact tool_call_id. Optional RFC 6901 json_pointer and offset/limit select a bounded section.',
      {
        'tool_call_id': _text,
        'json_pointer': _text,
        'offset': _integer,
        'limit': _integer,
      },
      ['tool_call_id'],
    ),
    const _Tool(
      'get_studio_capabilities',
      '查看音乐编辑能力',
      'Read Apple Studio tools for analysis or editing an existing authorized audio recording.',
      {},
    ),
    const _Tool(
      'studio_tool',
      '处理音频',
      'Use an available Studio operation returned by get_studio_capabilities. Use track_key from Pipo. '
          'Editing delivers a playable result card. Only edit when explicitly requested. '
          'time_stretch adjusts speed and pitch. list_models reports installed source separation models. '
          'separate_stems separates a local or cached track into vocals, drums, bass and other. '
          'For project operations use an actual project_id with expected_revision, operation_id and arguments. '
          'For a project audio input use arguments.asset_id from that project. '
          'Tools that accept arguments.path require the exact registered artifact reference from a Studio receipt, never a device path. '
          'Poll get_job for accepted jobs and apply them explicitly using apply_job_result.',
      {
        'tool': _text,
        'track_key': _text,
        'speed': {'type': 'number'},
        'pitch_semitones': {'type': 'number'},
        'preserve_formants': _boolean,
        'start_ms': _integer,
        'end_ms': _integer,
        'project_id': _text,
        'expected_revision': _integer,
        'operation_id': _text,
        'arguments': {'type': 'object'},
      },
      ['tool'],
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
  final receipts = <String, ({String input, Json output})>{};
  int revision = 0;
  int _index = -1;
  bool _playing = false;
  bool _external = false;
  String _queue = '';
  String _mode = '';
  bool mutating = false;
  bool studioBusy = false;
  _FavoriteRetry? favoriteRetry;
  final selectionDrafts = <String, _SelectionDraft>{};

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
  ) async {
    if (mutating) return _failed('正在处理另一条播放或资料指令，请稍后再试。');
    final operationId = _string(args['operation_id']);
    final encoded = _effectKey(name, args);
    final saved = receipts[operationId];
    if (operationId.isNotEmpty && saved != null) {
      return saved.input == encoded ? saved.output : _failed('操作编号已被使用。');
    }
    mutating = true;
    try {
      final result = await run();
      if (valid?.call() == false) return _failed('任务已停止。');
      if (operationId.isNotEmpty && result['ok'] == true) {
        if (receipts.length >= 128) receipts.remove(receipts.keys.first);
        receipts[operationId] = (output: result, input: encoded);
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
  bool get _localAssistantQueue => isDesktop && !app.externalPlayback;
  final found = <String, Track>{};
  String? _studioRequestId;

  List<Json> get schemas => [
    for (final tool in _tools.values)
      {'type': 'function', 'function': tool.schema},
  ];

  Iterable<Track> get _known => [
    ...app.queue,
    ...app.library,
    ...app.history,
    ...app.home,
    ..._shared.owner._mixtape.knownTracks,
    ..._shared.owner.messages.reversed.take(40).expand((turn) => turn.tracks),
    ...found.values,
  ].where((song) => AppleMusic.supportsProvider(song.provider));

  Track? _find(String key) {
    final cached = found[key];
    if (cached != null && AppleMusic.supportsProvider(cached.provider)) {
      return cached;
    }
    return _known.where((song) => song.key == key).firstOrNull;
  }

  List<Track> _distinct(Iterable<Track> tracks) => {
    for (final track in tracks.where(
      (song) => song.id.isNotEmpty && song.id != 'null',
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
      found.remove(track.key);
      found[track.key] = track;
    }
    while (found.length > 240) {
      found.remove(found.keys.first);
    }
  }

  Future<Json> call(
    String name,
    Json args, {
    String userText = '',
    bool Function()? valid,
    List<Track>? cards,
  }) async {
    final tool = _tools[name];
    if (tool == null || !tool.validates(args)) return _failed('工具或参数不可用。');
    if (valid?.call() == false) return _failed('任务已停止。');
    Future<Json> mutate(Future<Json> Function() run) =>
        _shared.mutate(args, name, run, valid);
    try {
      switch (name) {
        case 'search_tracks':
          return await _search(args);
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
          return await mutate(() => _favorite(args, name, valid));
        case 'retry_favorite':
          return await mutate(() => _retryFavorite(valid));
        case 'refresh_studio_metadata':
          return await _refreshStudioMetadata(args, valid);
        case 'analyze_online_media':
          return await _onlineMediaMetadata(args, valid);
        case 'modify_playlist_current':
        case 'create_playlist_from_tracks':
          return await mutate(() => _modifyPlaylist(args, name, valid));
        case 'get_execution_context':
          return _readTask(args);
        case 'get_tool_result':
          return _readReceipt(args);
        case 'get_studio_capabilities':
          return {
            'ok': true,
            'tools': [
              {
                'name': 'time_stretch',
                'speed_range': [.25, 4],
                'pitch_semitones_range': [-24, 24],
                'produces_audio': true,
              },
              {'name': 'analyze_audio', 'produces_audio': false},
              {'name': 'list_models', 'produces_audio': false},
              {
                'name': 'separate_stems',
                'produces_audio': true,
                'source': 'local_or_cached',
                'stems': ['vocals', 'drums', 'bass', 'other'],
              },
              for (final tool in _StudioProjects.directTools)
                {'name': tool, 'scope': 'studio_project'},
              for (final tool in _StudioProjects.jobTools)
                {'name': tool, 'scope': 'studio_project_job'},
            ],
          };
        case 'studio_tool':
          if (_usesStudioProject(args)) {
            return await _studioProject(args, cards, valid);
          }
          return await _studio(args, cards, valid);
        case 'load_production_tools':
        case 'prepare_mixtape_audio':
        case 'open_mixtape_workbench':
        case 'get_mixtape_workbench':
        case 'check_mixtape_order':
        case 'publish_mixtape_workbench':
        case 'inspect_mixtape_audio':
        case 'analyze_mixtape_pair':
        case 'try_mixtape_transition':
        case 'get_mixtape_quality':
        case 'deliver_studio_mixtape':
        case 'play_studio_mixtape':
          return await _workbench(name, args, cards, valid);
        case 'taste_memory':
          if (args['operation'] == 'search') {
            return await _shared.owner.taste(args, userText, valid);
          }
          return await mutate(() => _shared.owner.taste(args, userText, valid));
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

  Future<Json> _search(Json args) async {
    final query = _string(args['query']);
    if (query.isEmpty) return _failed('需要提供歌曲、歌手或专辑。');
    final platform = _string(args['platform']);
    final offset = (args['offset'] as int? ?? 0).clamp(0, 3000);
    final local = _known.where(
      (track) =>
          _matches(track, query.toLowerCase()) &&
          (platform.isEmpty || track.provider == platform),
    );
    List<Track> remote;
    try {
      remote = platform == 'local'
          ? []
          : platform == 'netease_cloud'
          ? (await app.cloud())
                .where((track) => _matches(track, query.toLowerCase()))
                .toList()
          : await app.search(
              query,
              provider: platform.isEmpty ? null : platform,
              offset: offset,
            );
    } on Exception {
      if (local.isEmpty) rethrow;
      remote = [];
    }
    var matches = _distinct([...remote, if (offset == 0) ...local]);
    if (args['exact_match'] == true) {
      final normalized = _normalized(query);
      final exact = matches.where((track) {
        final title = _normalized(track.title);
        final credit = _normalized('${track.title} ${track.artist}');
        return title == normalized || credit == normalized;
      }).toList();
      if (exact.isNotEmpty) matches = exact;
    }
    final limit = (args['limit'] as int? ?? 12).clamp(1, 20);
    final visible = matches.take(limit).toList();
    _remember(visible);
    return {
      'ok': true,
      'tracks': visible.map(_trackRow).toList(),
      'next_offset': matches.length > limit ? offset + limit : null,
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
      'position_ms': app.clock.value,
      'duration_ms': app.durationMs,
      'index': app.index,
      'mode': app.playbackMode,
      'queue_count': app.queue.length,
      'queue': slice.rows.map(_trackRow).toList(),
      'next_offset': slice.next,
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
  }) async {
    final local = _localAssistantQueue;
    var operation = _string(args['operation']);
    if (args['expected_revision'] != _shared.playerRevision) {
      return _failed('播放队列或播放状态已变化，请先查询。');
    }
    final tracks = _resolve(args);
    final selected = tracks.firstOrNull;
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
    if (local && operation == 'next' && selected != null) {
      operation = 'insert';
      args = {...args, 'jump': false}..remove('anchor_key');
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
      final policy = selectionPolicy ?? (hasNewGoal ? null : matchingDraft);
      final requested = <String>{};
      final issue = _queueSelectionIssue(
        tracks,
        args,
        userText,
        policy,
        requested,
      );
      if (issue != null) return issue;
      if (newLocalQueue) {
        final continuation = matchingDraft?['has_closer'] == true
            ? 'disabled'
            : _continuationMode(
                args,
                fallback: _continuationMode(matchingDraft ?? {}),
              );
        final goal = policy == null
            ? _continuationGoal(args, _namedArtists(args, userText))
            : _json(policy['goal']);
        final applied = await app.playAssistantQueue(
          tracks,
          continuation: continuation,
          goal: goal,
          requestedKeys: requested,
          preserveCurrent:
              operation == 'replace' && args['preserve_current'] == true,
        );
        if (!applied) {
          return _failed(app.playbackError ?? '新播放队列未应用，请重新查询播放状态。');
        }
        appliedContinuation = continuation;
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
          await app.jump(at + 1);
          message = '已切换到 ${selected!.title}';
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
            if (queued >= 0) {
              await app.jump(queued);
            } else {
              await app.play(tracks);
            }
          }
          message = '已切换到 ${selected.title}';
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
        if (at < 0 || app.queue.length <= 1) return _failed('队列里没有下一首。');
        await app.next();
        if (app.index == at) return _failed('队列里没有下一首。');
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
        if (selected == null) return _failed('需要指定移动的曲目。');
        final from = app.queue.indexWhere((track) => track.key == selected.key);
        final at = app.queue.indexWhere(
          (track) => track.key == _string(args['anchor_key']),
        );
        if (from < 0 || at < 0 || from == app.index || from == at) {
          return _failed('请选择有效的移动位置。');
        }
        app.reorder(from, at + 1);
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
      'tracks',
      'tool_results',
      'user_inputs',
      'drafts',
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
      'user_inputs' => [task.text],
      'drafts' => _book.drafts.values.map(
        (draft) => {
          'workbench_id': draft['id'],
          'scene': draft['scene'],
          'published': draft['published'],
        },
      ),
      'history' => _shared.owner.messages.map(
        (message) => {'role': message.role, 'text': message.text},
      ),
      '' || 'overview' => [
        {
          'request': task.text,
          'round': task.round,
          'read_only': task.readOnly,
          'receipt_count': task.receipts.length,
        },
      ],
      _ => [],
    };
    final page = _page(data, args, max: 24);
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

  Future<Json> _studioJob(
    String name,
    bool Function()? valid,
    Future<Json> Function(String request) run,
  ) async {
    if (_shared.studioBusy) return _failed('正在处理另一条音频，请稍后再试。');
    if (valid?.call() == false) return _failed('任务已停止。');
    final request = _localId(name);
    _shared.studioBusy = true;
    _studioRequestId = request;
    try {
      return await run(request);
    } on ArgumentError {
      return _failed('该音频或参数无法用于此操作。');
    } on StateError {
      return _failed('无法读取可编辑的音频。');
    } finally {
      _shared.studioBusy = false;
      _studioRequestId = null;
    }
  }

  Future<Json> _studioProject(
    Json args,
    List<Track>? cards,
    bool Function()? valid,
  ) async {
    final key = _string(args['track_key']);
    final track = key.isEmpty ? null : _find(key);
    if (key.isNotEmpty && track == null) return _failed('找不到指定曲目。');
    final projects = _shared.owner._studioProjects;
    final receipt = await projects.execute(args, track: track);
    if (valid?.call() == false) return _failed('任务已停止。');
    if (receipt['ok'] == true) {
      for (final artifact in await projects.artifactTracks(receipt)) {
        _showAudio(artifact, cards);
      }
    }
    return receipt;
  }

  Future<Json> _studio(
    Json args,
    List<Track>? cards,
    bool Function()? valid,
  ) async {
    final tool = _string(args['tool']);
    if (tool == 'list_models') return app.studio({'command': 'list_models'});
    final track = _find(_string(args['track_key']));
    if (track == null) return _failed('找不到指定曲目，请重新选择。');
    if (!['time_stretch', 'analyze_audio', 'separate_stems'].contains(tool)) {
      return _failed('请选择 Studio 支持的操作。');
    }
    if (_shared.studioBusy) return _failed('正在处理另一条音频，请稍后再试。');
    _shared.studioBusy = true;
    final request = 'assistant-${DateTime.now().microsecondsSinceEpoch}';
    _studioRequestId = request;
    try {
      if (tool == 'separate_stems') {
        final start = args['start_ms'] as int?;
        final end = args['end_ms'] as int?;
        if ((start ?? 0) < 0 || (end != null && end - (start ?? 0) < 186)) {
          return _failed('需要有效的分轨时间范围。');
        }
        final result = await app.studio({
          'command': 'separate_stems',
          'track': track.toJson(),
          'request_id': request,
          'startMs': ?start,
          'endMs': ?end,
        });
        if (valid?.call() == false) return _failed('任务已停止。');
        final rows = result['stems'];
        if (result['ok'] != true || rows is! List) {
          return _failed(
            _string(result['message']).isEmpty
                ? '未生成分轨音频。'
                : _string(result['message']),
          );
        }
        final outputs = <Json>[];
        final tracks = <Track>[];
        for (final row in rows.map(_json)) {
          final output = _json(row['track']);
          if (output.isEmpty) continue;
          final stem = Track.fromJson(output);
          tracks.add(stem);
          outputs.add({
            'stem': row['stem'],
            'asset_id': row['asset_id'],
            'track': _trackRow(stem),
          });
        }
        if (tracks.length != 4) return _failed('未生成完整的四条声部。');
        _remember(tracks);
        cards?.addAll(tracks);
        return {
          'ok': true,
          'backend': result['backend'],
          'message': '已分离人声、鼓、贝斯和其他乐器',
          'stems': outputs,
        };
      }
      if (tool == 'analyze_audio') {
        final result = await app.studio({
          'command': 'audio_get_features',
          'track': track.toJson(),
          'requestId': request,
        });
        if (valid?.call() == false) return _failed('任务已停止。');
        final summary = <String, dynamic>{};
        // Keep Acoustics units intact: seconds and RMS dBFS are distinct
        // from the optional millisecond and LUFS fields.
        for (final key in [
          'bpm',
          'bpmConfidence',
          'tonalKey',
          'tonalConfidence',
          'durationS',
          'rmsDb',
          'tempo',
          'key',
          'durationMs',
          'loudnessLufs',
          'confidence',
          'beatCount',
        ]) {
          if (result[key] != null) summary[key] = result[key];
        }
        if (result['ok'] == false || summary.isEmpty) {
          final message = _string(result['message']);
          return _failed(message.isEmpty ? '未能读取音频分析。' : message);
        }
        return {
          'ok': true,
          'message': '已读取音频分析',
          'track': _trackRow(track),
          'features': summary,
        };
      }
      final speed = args['speed'] as num? ?? 1;
      final pitch = args['pitch_semitones'] as num? ?? 0;
      if (speed < .25 || speed > 4 || pitch < -24 || pitch > 24) {
        return _failed('变速或移调超出支持范围。');
      }
      final result = await app.studio({
        'command': 'studio_transform',
        'track': track.toJson(),
        'request_id': request,
        'speed': speed,
        'pitch_semitones': pitch,
        'preserve_formants': args['preserve_formants'] ?? true,
      });
      if (valid?.call() == false) return _failed('任务已停止。');
      final output = _json(result['track']);
      if (result['ok'] != true || output.isEmpty) {
        return _failed('音频编辑没有生成可播放的结果。');
      }
      final edited = Track.fromJson(output);
      _remember([edited]);
      cards?.add(edited);
      return {'ok': true, 'message': '已生成可播放的音频', 'track': _trackRow(edited)};
    } on ArgumentError {
      return _failed('该音频或参数无法用于此编辑操作。');
    } on StateError {
      return _failed('无法读取可编辑的音频。');
    } finally {
      _studioRequestId = null;
      _shared.studioBusy = false;
    }
  }

  Future<void> cancelStudio() async {
    final active = _studioRequestId;
    if (active == null) return;
    try {
      await app.studio({'command': 'studio_cancel', 'request_id': active});
    } on Exception {
      // A finished native operation may have already released its request.
    }
  }

  Future<Json> _favorite(Json args, String tool, bool Function()? valid) async {
    final track = tool == 'like_current'
        ? app.current
        : _find(_string(args['track_key']));
    if (track == null) return _failed('没找到需要收藏的曲目。');
    return _applyFavorite(track, args['like'] == true, valid);
  }

  Future<Json> _modifyPlaylist(
    Json args,
    String tool,
    bool Function()? valid,
  ) async {
    var tracks = _resolve(args);
    if (tool == 'create_playlist_from_tracks') {
      if (_string(args['operation_id']).isEmpty ||
          _string(args['name']).isEmpty) {
        return _failed('需要指定歌单名称。');
      }
      final platform = _string(args['platform']);
      final provider = platform.isEmpty ? 'netease' : platform;
      if (tracks.any((track) => track.provider != provider)) {
        return _failed('歌曲与歌单来源不匹配或歌单不可编辑');
      }
      if (provider == 'qq' &&
          tracks.any((track) => track.extra['numericId'] == null)) {
        return _failed('找不到指定曲目，请重新搜索。');
      }
      final playlist = await app.createPlaylist(
        _string(args['name']),
        provider: provider,
      );
      if (valid?.call() == false) return _failed('任务已停止。');
      if (tracks.isNotEmpty) {
        Json partial() => {
          'ok': true,
          'status': 'partial',
          'message': '已创建歌单，添加歌曲未确认。',
          'playlist': playlist.toJson(),
        };
        try {
          await app.modifyPlaylist(playlist, tracks);
        } on StateError {
          return partial();
        } on Exception {
          return partial();
        }
        if (valid?.call() == false) return _failed('任务已停止。');
      }
      if (isDesktop) _recordPlaylist(tracks);
      return {'ok': true, 'message': '已创建歌单', 'playlist': playlist.toJson()};
    }
    final playlist = _playlist(args);
    final operation = _string(args['operation']);
    if (!['add', 'remove'].contains(operation)) return _failed('需要指定添加或移除。');
    final current = app.current;
    if (tracks.isEmpty && current != null) tracks = [current];
    if (tracks.isEmpty) return _failed('没有指定曲目。');
    await app.modifyPlaylist(playlist, tracks, remove: operation == 'remove');
    return {
      'ok': true,
      'message': operation == 'remove' ? '已从歌单移除曲目' : '已添加曲目到歌单',
      'playlist': playlist.toJson(),
    };
  }
}
