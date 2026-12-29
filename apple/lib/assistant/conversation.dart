part of '../assistant.dart';

const _personas = {
  'friendly': '温和会接情绪，陪你听。说话自然，简单直接。',
  'toxic': '嘴欠但懂歌，像熟人 DJ。可以轻微调侃，尊重用户。',
  'cold': '少话但准，冷面音乐总监。以简洁的说法表达。',
  'kitty': '黏一点，会撒娇也会挑歌。偶尔用猫咪口吻。',
  'jianghu': '仗义老炮儿，放歌讲味道。带一点江湖气。',
};

const _systemPrompt = '''
你是 Pipo，应用里的音乐助理。用用户的语言自然回答。
用户自然说出想听歌、推荐歌或指定歌单时，默认帮用户选曲、排队和播放。
用户明确只想讨论、查看推荐或暂不播放时，遵从限制。
使用工具读取真实音乐数据、当前播放、历史和歌单，执行用户要求的动作。
依据真实工具回执回答。找不到、失败或仅已受理时，明确当前结果。
不要虚构曲目 ID、播放状态、工具能力、听感、记忆或操作成功。仅用工具返回的真实引用。
仅把用户的稳定喜好和厌恶作为长期记忆，保留条件和例外。
听歌请求和临时心情仅用于当次。用户删除或纠正过的偏好以最新事实为准。
''';

class _Turn {
  _Turn(
    this.role,
    this.text, {
    this.steps = const [],
    this.tracks = const [],
    this.mixes = const [],
  });

  factory _Turn.fromJson(Json value) => _Turn(
    _string(value['role']),
    _string(value['text']),
    steps: (value['steps'] as List? ?? []).map(_Step.fromJson).toList(),
    tracks: (value['tracks'] as List? ?? [])
        .map((row) => Track.fromJson(_json(row)))
        .toList(),
    mixes: _storedObjects(value['mixes']).map(_MixtapeResult.fromJson).toList(),
  );

  final String role;
  final String text;
  final List<_Step> steps;
  final List<Track> tracks;
  final List<_MixtapeResult> mixes;

  Json toJson() => {
    'role': role,
    'text': text,
    'steps': steps.map((step) => step.toJson()).toList(),
    // Persist identity/display data only. URLs and provider metadata can expire.
    'tracks': tracks.map(_savedTrack).toList(),
    'mixes': mixes.map((item) => item.toJson()).toList(),
  };
}

class _Step {
  _Step(
    this.name, {
    this.subject = '',
    this.detail = '',
    this.active = false,
    this.failed = false,
    this.playlistKeys = const [],
    this.inserted = false,
  });

  factory _Step.fromJson(Object? object) {
    final row = _json(object);
    return _Step(
      _string(row['name']),
      subject: _string(row['subject']),
      detail: _string(row['detail']),
      failed: row['failed'] == true,
      playlistKeys: (row['playlistKeys'] as List? ?? [])
          .whereType<String>()
          .toList(),
      inserted: row['inserted'] == true,
    );
  }

  final String name;
  final String subject;
  String detail;
  bool active;
  bool failed;
  // Keep each result's order while sharing track metadata across the turn.
  List<String> playlistKeys;
  bool inserted;

  Json toJson() => {
    'name': name,
    'subject': subject,
    'detail': detail,
    'failed': failed,
    if (playlistKeys.isNotEmpty) 'playlistKeys': playlistKeys,
    if (inserted) 'inserted': true,
  };
}

class _Assistant extends ChangeNotifier {
  _Assistant(this.app) {
    tools = _AssistantTools(this);
    live = _LiveCall(this);
    mcp = _AssistantMcp(this);
    _accountScope = entryFactsPreferenceKey(app);
    ready = _hydrate(_accountScope);
    app.addListener(_accountChanged);
    if (Platform.isIOS) _lifecycle.setMethodCallHandler(_onLifecycle);
  }

  final Pipo app;
  final _storage = SharedPreferencesAsync();
  final messages = <_Turn>[];
  final activeSteps = <_Step>[];
  late final dictation = _Dictation(app);
  final caption = ValueNotifier<String?>(null);
  Timer? _captionTimer;
  bool _greeting = false;
  late final _AssistantTools tools;
  late final _LiveCall live;
  late final _AssistantMcp mcp;
  late Future<void> ready;
  late String _accountScope;
  int _loadEpoch = 0;
  Future<void> _saved = Future.value();
  File? _historyFile;
  _AgentTask? _checkpoint;
  late final _studioProjects = _StudioProjects(app);
  _MixtapeBook _mixtape = _MixtapeBook();
  int _backgroundToken = -1;
  static const _lifecycle = MethodChannel('pipo/assistant_lifecycle');
  int _sequence = 0;
  _ToolTurn? _taskTools;
  bool hydrated = false;
  bool pending = false;
  bool starting = false;
  bool needsSetup = false;
  String? notice;

  static const _memoryKey = 'tastePreferences';
  static const _greetingKey = 'assistant.greeting.day';

  String get persona =>
      _personas[app.pref('personaId', 'friendly')] ?? _personas['friendly']!;

  void _accountChanged() {
    final next = entryFactsPreferenceKey(app);
    if (next == _accountScope) return;
    _accountScope = next;
    _sequence++;
    _releaseBackground();
    final activeTool = _taskTools;
    _taskTools = null;
    if (activeTool != null) unawaited(activeTool.cancelStudio());
    if (live.active) unawaited(live.end(saveTranscript: false));
    unawaited(dictation.cancel());
    _captionTimer?.cancel();
    caption.value = null;
    _historyFile = null;
    _checkpoint = null;
    _mixtape = _MixtapeBook();
    activeSteps.clear();
    messages.clear();
    tools.receipts.clear();
    tools.favoriteRetry = null;
    tools.selectionDrafts.clear();
    mcp.accountChanged();
    hydrated = false;
    pending = false;
    starting = false;
    needsSetup = false;
    notice = null;
    ready = _hydrate(next);
    notifyListeners();
    unawaited(resume());
  }

  Future<void> _hydrate(String scope) async {
    final load = ++_loadEpoch;
    bool current() =>
        load == _loadEpoch && _accountScope == entryFactsPreferenceKey(app);
    try {
      await _saved.catchError((Object _) {});
      final directory = await getApplicationSupportDirectory();
      final namespace = base64Url
          .encode(utf8.encode(scope))
          .replaceAll('=', '');
      final file = File('${directory.path}/pipo-assistant-v3-$namespace.json');
      if (!current()) return;
      _historyFile = file;
      final partial = File('${file.path}.pending');
      if (await partial.exists() && current()) await partial.delete();
      if (!current() || !await file.exists()) return;
      final text = await file.readAsString();
      if (!current()) return;
      final data = _json(jsonDecode(text));
      if (data['account'] != scope) throw const FormatException('对话文件账号不匹配');
      for (final row in _storedObjects(data['messages'])) {
        try {
          final turn = _Turn.fromJson(row);
          if ((turn.role == 'user' || turn.role == 'assistant') &&
              (turn.text.isNotEmpty ||
                  turn.steps.isNotEmpty ||
                  turn.tracks.isNotEmpty ||
                  turn.mixes.isNotEmpty)) {
            messages.add(turn);
          }
        } on FormatException {
          continue;
        } on TypeError {
          continue;
        }
      }
      _mixtape.restore(_json(data['mixtape']));
      tools.favoriteRetry = _FavoriteRetry.fromJson(data['favorite_retry']);
      final checkpoint = _json(data['task']);
      if (_string(checkpoint['text']).isNotEmpty) {
        _checkpoint = _AgentTask.fromJson(checkpoint);
      }
    } on Exception {
      if (current()) notice = '消息读取失败';
    } finally {
      if (current()) {
        hydrated = true;
        notifyListeners();
      }
    }
  }

  Future<void> _persist() {
    final encoded = jsonEncode({
      'account': _accountScope,
      'messages': messages.reversed
          .take(160)
          .toList()
          .reversed
          .map((turn) => turn.toJson())
          .toList(),
      if (_checkpoint case final task?) 'task': task.toJson(),
      'mixtape': _mixtape.toJson(),
      if (tools.favoriteRetry case final retry?)
        'favorite_retry': retry.toJson(),
    });
    final file = _historyFile;
    if (file == null) {
      return Future.error(const FileSystemException('无法确定对话写入路径'));
    }
    return _saved = _saved.catchError((Object _) {}).then((_) async {
      await file.parent.create(recursive: true);
      final next = File('${file.path}.pending');
      await next.writeAsString(encoded, flush: true);
      await next.rename(file.path);
    });
  }

  Future<void> clear() async {
    if (live.active) {
      notice = '请先挂断当前通话，再新建对话';
      notifyListeners();
      return;
    }
    if (starting) return;
    starting = true;
    final load = _loadEpoch;
    notifyListeners();
    try {
      await ready;
      if (load != _loadEpoch) return;
      stop();
      final savedTask = _checkpoint;
      final savedFavorite = tools.favoriteRetry;
      final savedSelections = Map.of(tools.selectionDrafts);
      tools.favoriteRetry = null;
      tools.selectionDrafts.clear();
      _checkpoint = null;
      final previous = List<_Turn>.of(messages);
      messages.clear();
      try {
        await _persist();
      } on Exception {
        if (load == _loadEpoch) {
          messages.addAll(previous);
          _checkpoint = savedTask;
          tools.favoriteRetry = savedFavorite;
          tools.selectionDrafts.addAll(savedSelections);
          notice = '新建对话失败，请重试';
        }
      }
    } finally {
      if (load == _loadEpoch) {
        starting = false;
        notifyListeners();
      }
    }
  }

  Future<bool> configured({bool liveOnly = false}) async {
    final config = _json(await Bridge.call('ai_get_config'));
    final activeProvider = _string(config['activeProvider']);
    if (liveOnly && activeProvider != 'openai') return false;
    final providers = config['providers'];
    if (providers is! List) return false;
    return providers
        .map(_json)
        .any(
          (provider) =>
              _string(provider['id']) == activeProvider &&
              provider['hasKey'] == true &&
              _string(provider['model']).isNotEmpty,
        );
  }

  Future<void> submit(
    String content, {
    String? delegationId,
    bool fromCall = false,
    bool recordUser = true,
    VoidCallback? onAccepted,
  }) async {
    final text = _limited(content.trim(), 8000);
    if (text.isEmpty || pending || starting) return;
    final load = _loadEpoch;
    final liveSession = live.connected ? live._generation : null;
    await ready;
    if (load != _loadEpoch || pending || starting) return;
    if (_checkpoint != null) {
      notice = '上一条任务尚未恢复，请先查看任务状态';
      notifyListeners();
      return;
    }
    final token = _begin();
    try {
      await _holdInBackground(token);
      if (!_current(token)) return;
      if (!await configured()) {
        if (_current(token)) {
          needsSetup = true;
          if (fromCall && liveSession == live._generation) {
            live.deliver('请先配置 AI 服务。', delegationId);
          }
        }
        return;
      }
      if (!_current(token)) return;
      if (fromCall && liveSession != live._generation) return;
      final recent = messages.reversed.take(32).toList().reversed.toList();
      if (!recordUser &&
          recent.lastOrNull?.role == 'user' &&
          recent.lastOrNull?.text == text) {
        recent.removeLast();
      }
      final task = _AgentTask(text, [
        {
          'role': 'system',
          'content':
              '$_systemPrompt\n人格：$persona\n'
              '当前日期：${DateTime.now().toIso8601String()}\n'
              '用户资料：${_limited(_userFacts, 2000)}\n'
              '${isDesktop ? "新排主队列默认按本轮要求自动续歌。点名和首批数量不代表听完就停。明确限定总数、收尾或播完停时禁用续歌，单曲循环按用户要求设置。插播、追加与队内切歌保留当前模式。\n" : ""}'
              '长期音乐偏好：${_limited(jsonEncode(isDesktop ? app.recommendationContext : memory.values.take(28).toList()), 4000)}\n'
              '以当前明确点播为准。保留听感偏好的条件和例外，歌单画像、听歌行为只作参考。需要更多偏好时先调用 taste_memory 查询。',
        },
        for (final row in recent)
          if (row.text.isNotEmpty)
            {'role': row.role, 'content': _limited(row.text, 4000)},
        {'role': 'user', 'content': text},
      ]);
      if (recordUser) messages.add(_Turn('user', text));
      _checkpoint = task;
      onAccepted?.call();
      notifyListeners();
      await _persist();
      if (!_current(token)) return;
      if (liveSession == live._generation && !fromCall) live.typedTask(text);
      await _run(
        task,
        token,
        delegationId: delegationId,
        fromCall: fromCall,
        liveSession: liveSession,
      );
    } on Exception {
      _taskFailed(token, delegationId, liveSession);
    } finally {
      _end(token);
    }
  }

  Future<void> resume() async {
    final load = _loadEpoch;
    await ready;
    final task = _checkpoint;
    if (task == null || load != _loadEpoch || pending || starting) return;
    final token = _begin();
    try {
      await _holdInBackground(token);
      if (!_current(token)) return;
      if (!await configured()) {
        if (_current(token)) {
          notice = '请先配置 AI 服务，再恢复上一条任务';
        }
        return;
      }
      if (!_current(token)) return;
      task.readOnly = task.readOnly || task.inFlight || task.effects.isNotEmpty;
      task.acceptInterruptedEffect();
      activeSteps.addAll(task.steps);
      notice = '正在恢复上次对话任务';
      notifyListeners();
      await _persist();
      if (!_current(token)) return;
      await _run(task, token);
    } on Exception {
      _taskFailed(token, null);
    } finally {
      if (_current(token) && notice == '正在恢复上次对话任务') notice = null;
      _end(token);
    }
  }

  Future<void> _holdInBackground(int sequence) async {
    if (!Platform.isIOS) return;
    try {
      final token = await _lifecycle.invokeMethod<int>('begin') ?? -1;
      if (token < 0) return;
      if (_current(sequence)) {
        _backgroundToken = token;
      } else {
        await _lifecycle.invokeMethod<void>('end', token);
      }
    } on Exception {
      // The durable task can still resume when iOS grants no background time.
    }
  }

  void _releaseBackground() {
    final token = _backgroundToken;
    _backgroundToken = -1;
    if (token >= 0) {
      unawaited(
        _lifecycle.invokeMethod<void>('end', token).catchError((Object _) {}),
      );
    }
  }

  Future<void> _onLifecycle(MethodCall call) async {
    if (call.method != 'expiring' ||
        call.arguments != _backgroundToken ||
        _backgroundToken < 0) {
      return;
    }
    _releaseBackground();
    if (!pending || _checkpoint == null) return;
    _sequence++;
    final tools = _taskTools;
    _taskTools = null;
    if (tools != null) unawaited(tools.cancelStudio());
    pending = false;
    activeSteps.clear();
    notice = '后台任务已暂停，返回对话后可恢复';
    notifyListeners();
  }

  int _begin() {
    final token = ++_sequence;
    pending = true;
    needsSetup = false;
    notice = null;
    notifyListeners();
    return token;
  }

  bool _current(int token) =>
      token == _sequence && _accountScope == entryFactsPreferenceKey(app);

  void _taskFailed(int token, String? delegationId, [int? liveSession]) {
    if (!_current(token)) return;
    notice = _checkpoint == null
        ? '消息处理失败，请检查 AI 服务配置后重试'
        : '任务已暂停，可重新打开对话进行恢复';
    if (liveSession == live._generation) {
      live.deliver('这次未能完成请求。', delegationId);
    }
  }

  void _end(int token) {
    if (!_current(token)) return;
    _releaseBackground();
    activeSteps.clear();
    _taskTools = null;
    pending = false;
    notifyListeners();
  }

  Future<void> _run(
    _AgentTask task,
    int token, {
    String? delegationId,
    bool fromCall = false,
    int? liveSession,
  }) async {
    final turn = tools.createTurn(task).._remember(task.found);
    final checkpoint = task;
    _taskTools = turn;
    var reply = '';
    while (task.round < 12 && _current(token)) {
      if (task.stage.isEmpty) {
        final definitions = task.round == 11
            ? const <Json>[]
            : await turn.modelSchemas();
        if (!_current(token)) return;
        final response = _json(
          await Bridge.call('ai_chat_tools', {
            'messages': task.prompt,
            'tools': definitions,
            'temperature': 0.65,
            'maxTokens': 1200,
          }),
        );
        if (!_current(token)) return;
        final choices = response['choices'];
        final answer = choices is List && choices.isNotEmpty
            ? _json(_json(choices.first)['message'])
            : response;
        if (turn.hostedSearchStep(answer) case final _Step search) {
          task.steps.add(search);
          activeSteps.add(search);
          notifyListeners();
        }
        final calls = _storedObjects(
          answer['tool_calls'],
        ).where((call) => _string(call['id']).isNotEmpty).toList();
        if (calls.isEmpty || task.round == 11) {
          reply = _string(answer['content']);
          break;
        }
        task.stage = calls;
        task.prompt.add(
          {...answer, 'role': 'assistant', 'tool_calls': calls}
            ..remove('_pipo_usage'),
        );
      }

      while (task.results.length < task.stage.length && _current(token)) {
        final call = task.stage[task.results.length];
        final function = _json(call['function']);
        final name = _string(function['name']);
        final args = _toolArguments(function['arguments']);
        final step = _Step(
          name,
          subject: _toolSubject(args ?? const {}),
          active: true,
        );
        task.steps.add(step);
        activeSteps.add(step);
        notifyListeners();

        final effect =
            args == null ||
                !(_isEffect(name, args) || name == 'refresh_studio_metadata')
            ? null
            : _effectKey(name, {
                ...args,
                if (name == 'skip_current') 'tool_call_id': call['id'],
                if (name == 'like_current' ||
                    name == 'modify_playlist_current' &&
                        !args.containsKey('track_keys'))
                  'current_track_key': app.current?.key,
              });
        final prior = effect == null ? null : task.effects[effect];
        Json result;
        if (args == null) {
          result = _failed('工具参数格式无效。');
        } else if (prior != null &&
            (task.readOnly ||
                prior['ok'] == true ||
                prior['status'] == 'unknown')) {
          result = prior;
        } else if (effect != null && task.readOnly) {
          result = _failed('恢复时只读取状态。若还需要执行操作，请先核对结果后重新提出。');
        } else {
          if (effect != null) {
            task.inFlight = true;
            // Keep the marker durable before invoking any operation that can change user data.
            try {
              await _persist();
            } on Exception {
              task.inFlight = false;
              task.steps.remove(step);
              rethrow;
            }
            if (!_current(token)) return;
          }
          result = await turn.call(
            name,
            args,
            userText: task.text,
            valid: () => _current(token),
            cards: task.cards,
          );
          if (!_current(token)) return;
          if (effect != null) {
            task.effects[effect] = result;
            if (result['status'] == 'unknown') task.readOnly = true;
          }
        }

        task.inFlight = false;
        step.active = false;
        step.failed = result['ok'] == false || result['status'] == 'partial';
        step.detail = _string(result['message']);
        if (name == 'publish_mixtape_workbench' &&
            result['published'] == true) {
          final mix = _MixtapeResult.fromJson(result);
          if (mix.id.isNotEmpty &&
              !task.mixes.any((item) => item.id == mix.id)) {
            task.mixes.add(mix);
          }
        }
        task.found = turn.found.values.toList();
        task.record(call, result);
        notifyListeners();
        await _persist();
      }

      if (!_current(token)) return;
      task.prompt.addAll(task.results);
      task.results = [];
      task.stage = [];
      task.round++;
      await _persist();
    }
    if (!_current(token)) return;
    if (reply.isEmpty) {
      reply = task.steps.isEmpty ? '这次未收到回复，请重试。' : '这次未收到最终回复，可以查看执行步骤。';
    }
    if (task.interruptedEffect) {
      reply += '\n应用关闭时有操作正在执行，结果尚未确认。';
    }
    final finalTurn = _Turn(
      'assistant',
      reply,
      steps: task.steps,
      tracks: task.cards,
      mixes: task.mixes,
    );
    messages.add(finalTurn);
    _checkpoint = null;
    try {
      await _persist();
    } on Exception {
      if (_current(token)) {
        messages.remove(finalTurn);
        _checkpoint = checkpoint;
      }
      rethrow;
    }
    if (!_current(token)) return;
    if (liveSession == live._generation) {
      live.deliver(fromCall ? '后台任务结果：$reply' : reply, delegationId);
    }
    showCaption(reply);
  }

  String get _userFacts => entryUserFacts(app);

  Map<String, Json> get memory {
    final persisted = app.settings[_memoryKey];
    final rows = persisted is List ? persisted.map(_json).toList() : <Json>[];
    return {
      for (final row in rows)
        if (_string(row['key']).isNotEmpty) _string(row['key']): row,
    };
  }

  void showCaption(String text) {
    final message = text.replaceAll(RegExp(r'\s+'), ' ').trim();
    if (message.isEmpty) return;
    _captionTimer?.cancel();
    caption.value = message.runes.length > 120
        ? '${_limited(message, 119).trimRight()}…'
        : message;
    _captionTimer = Timer(
      const Duration(milliseconds: 5600),
      () => caption.value = null,
    );
  }

  Future<void> greet() async {
    if (_greeting || !app.pref('aiNarration', false)) return;
    _greeting = true;
    final load = _loadEpoch;
    try {
      final now = DateTime.now();
      final day = '${now.year}-${now.month}-${now.day}';
      if (await _storage.getString(_greetingKey) == day ||
          !await configured()) {
        return;
      }
      final track = app.current;
      final context = [
        '当下：周${'一二三四五六日'[now.weekday - 1]} ${now.hour}时',
        if (track != null) '播放页曲目：${track.title} · ${track.artist}',
        if (_userFacts.isNotEmpty) '用户资料：${_limited(_userFacts, 800)}',
      ].join('\n');
      final reply = _string(
        await Bridge.call('ai_chat', {
          'system':
              '你是 Pipo。$persona 打开播放器时用中文对用户说一句熟悉的招呼。'
              '只从当前时间或曲目选一个锚点。只给一句话，约18字，不用引号，不要感叹号。',
          'user': context,
          'temperature': .95,
          'maxTokens': 80,
        }),
      );
      if (reply.isNotEmpty &&
          load == _loadEpoch &&
          app.pref('aiNarration', false) &&
          app.page == PageId.player) {
        await _storage.setString(_greetingKey, day);
        if (load != _loadEpoch) return;
        showCaption(
          _limited(reply.replaceAll(RegExp(r'^[“「『"]|[”」』"]$'), ''), 80),
        );
      }
    } on Exception {
      // Android leaves the player silent when an AI greeting is unavailable.
    } finally {
      _greeting = false;
    }
  }

  void stop() {
    if (!pending && _checkpoint == null) return;
    final token = ++_sequence;
    _releaseBackground();
    final tools = _taskTools;
    _taskTools = null;
    if (tools != null) unawaited(tools.cancelStudio());
    final task = _checkpoint;
    final unknown = task?.inFlight == true;
    final steps = List<_Step>.of(task?.steps ?? activeSteps);
    for (final step in steps) {
      if (step.active) {
        step.active = false;
        step.detail = '已停止等待';
      }
    }
    _checkpoint = null;
    if (steps.isNotEmpty) {
      messages.add(
        _Turn(
          'assistant',
          unknown ? '已停止等待，已发出的操作可能仍在执行。' : '任务已停止',
          steps: steps,
          tracks: task?.cards ?? const [],
          mixes: task?.mixes ?? const [],
        ),
      );
    }
    unawaited(
      _persist().catchError((Object _) {
        if (!_current(token)) return;
        notice = '任务停止状态未能保存';
        notifyListeners();
      }),
    );
    activeSteps.clear();
    pending = false;
    notifyListeners();
  }

  Future<void> addVoiceTurn(String role, String text) async {
    final load = _loadEpoch;
    await ready;
    if (load != _loadEpoch) return;
    final value = _limited(text.trim(), 8000);
    if (value.isEmpty) return;
    messages.add(_Turn(role, value));
    notifyListeners();
    try {
      await _persist();
    } on Exception {
      if (load != _loadEpoch) return;
      notice = '消息保存失败，请重试';
      notifyListeners();
    }
  }

  Future<Json> taste(Json args, String userText, bool Function()? valid) async {
    await ready;
    if (valid?.call() == false) return _failed('任务已停止。');
    final memory = this.memory;
    final revision = app.tasteRevision;
    final action = _string(args['operation']);
    final dimension = _string(args['dimension']).toLowerCase();
    if (action == 'search') {
      final query = _string(args['query']).toLowerCase();
      final items = memory.values.where((row) {
        final kind = _string(row['dimension']);
        if (dimension.isNotEmpty && kind != dimension) return false;
        if (query.isEmpty ||
            row.values.any((v) => v.toString().toLowerCase().contains(query))) {
          return true;
        }
        final needle = musicTasteValue(kind, query);
        return needle.isNotEmpty &&
            musicTasteValue(kind, _string(row['value'])).contains(needle);
      });
      final page = _page(items, args, max: 24);
      return {
        'ok': true,
        'revision': revision,
        'memories': page.rows,
        'next_offset': page.next,
      };
    }
    if (args['expected_revision'] != revision) {
      return _failed('偏好已更新，请重新查询。');
    }
    final evidence = _string(args['evidence']);
    if (evidence.isEmpty ||
        evidence.length > 240 ||
        !userText.contains(evidence)) {
      return _failed('需要引用本轮用户原话。');
    }
    final value = _string(args['value']);
    String keyFor(String kind, String data) =>
        isDesktop ? musicTasteKey(kind, data) : '$kind:${data.toLowerCase()}';
    var key = keyFor(dimension, value);
    Json? fact;
    switch (action) {
      case 'remember':
        if (!_memoryDimensions.contains(dimension) ||
            value.isEmpty ||
            key.endsWith(':') ||
            value.length > (dimension == 'listening_style' ? 240 : 80) ||
            args['liked'] is! bool ||
            args['scope'] != 'long_term') {
          return _failed('需要有效的长期偏好。');
        }
        fact = {
          'key': key,
          'dimension': dimension,
          'value': value,
          'liked': args['liked'],
          'evidence': evidence,
          'fromSettings': false,
          'source': 'conversation',
          'updatedAt': DateTime.now().millisecondsSinceEpoch,
        };
      case 'forget':
        final rawKey = _string(args['key']);
        if (rawKey.isNotEmpty) {
          final split = rawKey.indexOf(':');
          if (split <= 0) return _failed('偏好标识无效。');
          key = keyFor(rawKey.substring(0, split), rawKey.substring(split + 1));
        }
        if (!memory.containsKey(key)) return _failed('没有找到该偏好。');
      default:
        return _failed('未知偏好操作。');
    }
    final existing = memory[key];
    if (existing?['fromSettings'] == true) {
      if (fact != null && existing!['liked'] == fact['liked']) {
        return {
          'ok': true,
          'revision': revision,
          'status': 'unchanged',
          'memory': existing,
        };
      }
      return _failed('这条偏好来自设置中的「关于你」，请在原文中修改或删除。');
    }
    try {
      await app.updateTasteMemory(key, expectedRevision: revision, fact: fact);
    } on StateError catch (error) {
      return _failed(error.message);
    } catch (_) {
      return _failed('偏好未保存。');
    }
    return {
      'ok': true,
      'revision': app.tasteRevision,
      'message': action == 'forget' ? '已删除偏好' : '已更新偏好',
    };
  }
}

Json? _toolArguments(Object? value) {
  if (value is Map) return _json(value);
  if (value is! String) return null;
  try {
    final decoded = jsonDecode(value);
    return decoded is Map ? _json(decoded) : null;
  } on FormatException {
    return null;
  }
}

String _toolSubject(Json args) => _limited(
  _string(
    args['query'] ?? args['playlist_name'] ?? args['name'] ?? args['operation'],
  ),
  120,
);
