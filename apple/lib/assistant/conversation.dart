part of '../assistant.dart';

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
    if (Platform.isIOS || Platform.isAndroid) {
      _lifecycle.setMethodCallHandler(_onLifecycle);
    }
  }

  final Pipo app;
  final messages = <_Turn>[];
  final activeSteps = <_Step>[];
  late final dictation = _Dictation(app);
  final caption = ValueNotifier<String?>(null);
  Timer? _captionTimer;
  late final _AssistantTools tools;
  late final _LiveCall live;
  late final _AssistantMcp mcp;
  late Future<void> ready;
  late String _accountScope;
  int _loadEpoch = 0;
  Future<void> _saved = Future.value();
  File? _historyFile;
  _AgentTask? _checkpoint;
  _MixtapeBook _mixtape = _MixtapeBook();
  int _backgroundToken = -1;
  static const _lifecycle = MethodChannel('pipo/assistant_lifecycle');
  int _sequence = 0;
  bool hydrated = false;
  bool pending = false;
  bool starting = false;
  bool needsSetup = false;
  String? notice;

  static const _memoryKey = 'tastePreferences';

  String get persona =>
      _personas[app.pref('personaId', 'friendly')] ?? _personas['friendly']!;

  void _accountChanged() {
    final next = entryFactsPreferenceKey(app);
    if (next == _accountScope) return;
    _accountScope = next;
    for (final task in _tasks) {
      task.signal();
      task.finishRevision();
    }
    _suspended = false;
    _admitting = false;
    _queued.clear();
    tools.lastListeningRequest = {};
    _sequence++;
    _releaseBackground();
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
    unawaited(resumeOnStartup());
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
      if (await partial.exists() && current()) {
        // A complete flushed cancellation or receipt can outlive its rename.
        try {
          final candidate = _json(jsonDecode(await partial.readAsString()));
          if (current() &&
              candidate['account'] == scope &&
              candidate['messages'] is List) {
            await partial.rename(file.path);
          }
        } on FormatException {
          if (current()) await partial.delete();
        }
      }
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
      tools.lastListeningRequest = _json(data['lastListeningRequest']);
      for (final row in _storedObjects(data['queued'])) {
        if (_string(row['text']).isEmpty) continue;
        final task = _AgentTask.fromJson(row);
        if (!task.containsProduction) _queued.add(task);
      }
      final checkpoint = _json(data['task']);
      if (_string(checkpoint['text']).isNotEmpty) {
        _checkpoint = _AgentTask.fromJson(checkpoint);
      } else if (_queued.isNotEmpty) {
        _checkpoint = _queued.removeAt(0);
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
    final checkpoint = _checkpoint;
    final recoverable = checkpoint != null && !checkpoint.containsProduction;
    final encoded = jsonEncode({
      'account': _accountScope,
      'messages': messages.reversed
          .take(160)
          .toList()
          .reversed
          .map((turn) => turn.toJson())
          .toList(),
      if (_checkpoint case final task?) 'task': task.toJson(),
      if (_queued.isNotEmpty)
        'queued': _queued.map((task) => task.toJson()).toList(),
      'lastListeningRequest': tools.lastListeningRequest,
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
      if (checkpoint != null && _checkpoint == checkpoint) {
        await _syncBackgroundTask(checkpoint, recoverable);
      }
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
      await stop();
      if (load != _loadEpoch) return;
      final savedTask = _checkpoint;
      final savedFavorite = tools.favoriteRetry;
      final listeningRequest = tools.lastListeningRequest;
      tools.lastListeningRequest = {};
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
          tools.lastListeningRequest = listeningRequest;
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

  final _queued = <_AgentTask>[];
  bool _suspended = false;
  bool _admitting = false;

  Iterable<_AgentTask> get _tasks sync* {
    if (_checkpoint case final task?) yield task;
    yield* _queued;
  }

  List<Json> get liveTaskTargets => [
    for (final task in _tasks)
      {
        'task_id': task.id,
        'goal': task.text,
        'latest_input': task.inputs.last,
        'input_sequence': task.inputs.length - 1,
      },
  ];

  Future<void> submit(String content, {VoidCallback? onAccepted}) async {
    final text = _limited(content.trim(), 8000);
    if (text.isEmpty || starting || _admitting) return;
    final load = _loadEpoch;
    final session = live.connected ? live.sessionId : null;
    _admitting = true;
    try {
      await ready;
      if (load != _loadEpoch || starting) return;
      // An active task already has a provider. A correction must reach its
      // input sequence immediately, before another queued write can start.
      if (_checkpoint == null) {
        final sequence = _sequence;
        final available = await configured();
        if (load != _loadEpoch || sequence != _sequence || starting) return;
        if (!available) {
          needsSetup = true;
          notifyListeners();
          return;
        }
      }
      final current = _checkpoint;
      final task = current ?? _newTask(text, recorded: false, mode: 'action');
      final accepted = await _acceptInput(
        task,
        text,
        isNew: current == null,
        session: session,
        recordUser: true,
      );
      if (load != _loadEpoch || !accepted) return;
      onAccepted?.call();
      notifyListeners();
      if (session == live.sessionId) live.typedTask(text);
    } on Exception {
      if (load == _loadEpoch) {
        notice = '消息处理失败，请检查 AI 服务配置后重试';
        notifyListeners();
      }
    } finally {
      if (load == _loadEpoch) _admitting = false;
    }
  }

  _AgentTask _newTask(
    String text, {
    required bool recorded,
    required String mode,
  }) {
    final task = _AgentTask(
      text,
      _historyBefore(text, recorded: recorded),
      mode: mode,
    );
    if (_checkpoint == null) {
      _checkpoint = task;
    } else {
      _queued.add(task);
    }
    return task;
  }

  Future<bool> submitLive(
    String content, {
    required String delegationId,
    required String mode,
    required bool recordUser,
    String? targetTaskId,
    int? expectedInputSequence,
  }) async {
    final text = _limited(content.trim(), 8000);
    final load = _loadEpoch;
    final session = live.sessionId;
    await ready;
    if (load != _loadEpoch ||
        !live.connected ||
        session != live.sessionId ||
        text.isEmpty ||
        starting ||
        !const {
          'discussion',
          'memory_update',
          'action',
          'correction',
        }.contains(mode)) {
      return false;
    }
    final _AgentTask task;
    if (mode == 'correction') {
      final target = _tasks.where((t) => t.id == targetTaskId).firstOrNull;
      if (target == null || target.inputs.length - 1 != expectedInputSequence) {
        return false;
      }
      task = target;
    } else {
      task = _newTask(text, recorded: !recordUser, mode: mode);
    }
    return _acceptInput(
      task,
      text,
      isNew: mode != 'correction',
      recordUser: recordUser,
      session: session,
      delegation: delegationId,
    );
  }

  _AgentTask? holdLiveRevision(String delegation, int session) {
    final task = _tasks
        .where((t) => t.delegationId == delegation && t.liveSession == session)
        .firstOrNull;
    if (task == null) return null;
    task.revisingSpeech ??= Completer<void>();
    task.signal();
    return task;
  }

  Future<void> finishLiveRevision(
    _AgentTask task,
    String text,
    String delegation,
  ) async {
    final revision = task.revisingSpeech;
    if (revision == null) return;
    try {
      if (task.saving case final saving?) await saving;
      if (!_tasks.contains(task) ||
          task.delegationId != delegation ||
          revision != task.revisingSpeech ||
          text.isEmpty) {
        return;
      }
      await _acceptInput(
        task,
        text,
        isNew: false,
        recordUser: false,
        session: task.liveSession,
        delegation: delegation,
      );
    } finally {
      if (revision == task.revisingSpeech) task.finishRevision();
    }
  }

  Future<bool> _acceptInput(
    _AgentTask task,
    String text, {
    required bool isNew,
    required bool recordUser,
    int? session,
    String? delegation,
  }) async {
    if (task.saving != null) return false;
    if (delegation == null) task.finishRevision();
    final outcome = Completer<void>();
    task.saving = outcome.future;
    final previousSession = task.liveSession;
    final previousId = task.delegationId;
    if (!isNew) task.append(text);
    task.liveSession = session;
    task.delegationId = delegation;
    final message = recordUser ? _Turn('user', text) : null;
    if (message != null) messages.add(message);
    notice = null;
    try {
      await _persist();
      if (!_tasks.contains(task)) return false;
      notifyListeners();
      if (!pending) unawaited(resume());
      return true;
    } on Exception {
      if (_tasks.contains(task)) {
        if (message != null) messages.remove(message);
        if (isNew) {
          if (_checkpoint == task) {
            _checkpoint = _queued.isEmpty ? null : _queued.removeAt(0);
          } else {
            _queued.remove(task);
          }
        } else {
          task.inputs.removeLast();
          task.liveSession = previousSession;
          task.delegationId = previousId;
          // A failed correction must not let a superseded write slip through.
          task.readOnly = true;
        }
        notice = '消息保存失败，请重试';
        notifyListeners();
      }
      return false;
    } finally {
      task.saving = null;
      outcome.complete();
    }
  }

  Future<void> resumeOnStartup() async {
    final load = _loadEpoch;
    await ready;
    if (load != _loadEpoch) return;
    if (Platform.isAndroid) {
      try {
        final expected = await _lifecycle.invokeMethod<String>('recoveryTask');
        if (load != _loadEpoch) return;
        if (_checkpoint == null ||
            _checkpoint!.containsProduction ||
            (expected != null && _checkpoint!.id != expected)) {
          await _lifecycle.invokeMethod<void>('recoveryReady');
          if (expected != null) return;
        } else if (expected != null) {
          await resume(recoveryId: expected);
          return;
        }
      } on MissingPluginException {
        // An existing running engine may have no attached Activity.
      } on PlatformException {
        return;
      }
    }
    await resume();
  }

  Future<void> resume({String? recoveryId}) async {
    final load = _loadEpoch;
    await ready;
    if (load != _loadEpoch || _checkpoint == null || pending || starting) {
      return;
    }
    if (recoveryId != null && recoveryId != _checkpoint!.id) return;
    if (_checkpoint!.containsProduction) {
      await stop();
      return;
    }
    final token = _begin();
    try {
      await _holdInBackground(token);
      if (!_current(token)) return;
      if (recoveryId != null && _backgroundToken < 0) {
        _suspended = true;
        return;
      }
      if (!await configured()) {
        if (_current(token)) notice = '请先配置 AI 服务，再恢复上一条任务';
        return;
      }
      while (_current(token) && _checkpoint != null) {
        final task = _checkpoint!;
        if (task.saving case final saving?) await saving;
        if (!_current(token)) return;
        if (task != _checkpoint) continue;
        if (recoveryId != null && task.id != recoveryId) {
          _suspended = true;
          return;
        }
        if (task.inFlight) {
          task.readOnly = true;
          task.acceptInterruptedEffect();
        }
        activeSteps
          ..clear()
          ..addAll(task.steps);
        notifyListeners();
        await _persist();
        if (!_current(token)) return;
        await _run(task, token);
      }
    } on Exception {
      _taskFailed(token, _checkpoint?.delegationId, _checkpoint?.liveSession);
    } finally {
      _end(token);
    }
  }

  Future<void> _holdInBackground(int sequence) async {
    if (!Platform.isIOS && !Platform.isAndroid) return;
    try {
      final task = _checkpoint;
      if (task == null) return;
      final recoverable = !task.containsProduction;
      final token =
          await _lifecycle.invokeMethod<int>(
            'begin',
            Platform.isAndroid
                ? {'taskId': task.id, 'recoverable': recoverable}
                : null,
          ) ??
          -1;
      if (token < 0) return;
      if (_current(sequence)) {
        _backgroundToken = token;
        _backgroundTask = (task.id, recoverable);
      } else {
        await _lifecycle.invokeMethod<void>('end', token);
      }
    } on Exception {
      // The durable task can still resume when iOS grants no background time.
    }
  }

  (String, bool)? _backgroundTask;

  Future<void> _syncBackgroundTask(_AgentTask task, bool recoverable) async {
    final token = _backgroundToken;
    final state = (task.id, recoverable);
    if (!Platform.isAndroid || token < 0 || _backgroundTask == state) {
      return;
    }
    try {
      await _lifecycle.invokeMethod<void>('checkpoint', {
        'token': token,
        'taskId': task.id,
        'recoverable': recoverable,
      });
      if (_backgroundToken == token) _backgroundTask = state;
    } on Exception {
      // Disk recovery is independent of the OS background allowance.
    }
  }

  void _releaseBackground() {
    _backgroundTask = null;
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
    _checkpoint?.signal();
    _checkpoint?.finishRevision();
    _suspended = true;
    pending = false;
    activeSteps.clear();
    notice = '后台任务已暂停，返回对话后可恢复';
    notifyListeners();
  }

  int _begin() {
    final token = ++_sequence;
    pending = true;
    _suspended = false;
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
    pending = false;
    notifyListeners();
  }

  Future<Json?> _modelAnswer(_AgentTask task, _ToolTurn turn, int token) async {
    while (_current(token) && !task.hasUpdates) {
      final definitions = task.allowedSchemas(await turn.modelSchemas());
      if (!_current(token) || task.hasUpdates) return null;
      if (task.prompt.firstOrNull?['role'] != 'system') {
        task.prompt.insert(0, {'role': 'system'});
      }
      task.prompt.first['content'] = _instructions(task);
      task.fitContext();
      try {
        final response = _json(
          await Bridge.call('ai_chat_tools', {
            'messages': task.prompt,
            'tools': definitions,
            'temperature': 0.65,
            'maxTokens': 2400,
          }),
        );
        if (!_current(token) || task.hasUpdates) return null;
        final choices = response['choices'];
        final answer = choices is List && choices.isNotEmpty
            ? _json(_json(choices.first)['message'])
            : response;
        if (answer.isEmpty) throw const BridgeException('invalid_response');
        task.failures = 0;
        return answer;
      } on BridgeException catch (error) {
        if (!_current(token) || task.hasUpdates) return null;
        if (error.code == 'web_search_unavailable' && task.allowWeb) {
          task.allowWeb = false;
          continue;
        }
        if (error.code == 'context_full' && task.contextLimit > 8000) {
          task.contextLimit = math.max(8000, task.contextLimit ~/ 2);
          continue;
        }
        if (!const {
              'model_busy',
              'model_transport',
              'invalid_response',
            }.contains(error.code) ||
            task.failures >= 5) {
          rethrow;
        }
        final seconds = error.code == 'model_busy'
            ? const [5, 10, 20, 40, 60]
            : const [1, 2, 4, 8, 15];
        final delay = math.max(
          error.retryAfterMs,
          seconds[task.failures] * 1000,
        );
        task.failures++;
        notice =
            '模型请求暂未完成，约 ${(delay / 1000).ceil()} 秒后自动重试（${task.failures}/5）';
        notifyListeners();
        final wake = task._changed.future;
        await _persist();
        if (!_current(token)) return null;
        if (!task.hasUpdates) {
          await Future.any([
            wake,
            Future<void>.delayed(Duration(milliseconds: delay)),
          ]);
        }
        if (_current(token)) {
          notice = null;
          notifyListeners();
        }
      }
    }
    return null;
  }

  Future<void> _run(_AgentTask task, int token) async {
    final turn = tools.createTurn(task).._remember(task.found);
    var reply = '';
    var emptyReplies = 0;
    while (_current(token)) {
      if (task.revisingSpeech case final revision?) {
        await revision.future;
        if (!_current(token)) return;
      }
      if (task.saving case final saving?) {
        await saving;
        if (!_current(token)) return;
      }
      if (task.hasUpdates) {
        task.consumeUpdates();
        emptyReplies = 0;
        await _persist();
        if (!_current(token)) return;
        if (task.hasUpdates) continue;
      }
      if (task.stage.isEmpty) {
        final answer = await _modelAnswer(task, turn, token);
        if (!_current(token)) return;
        if (task.hasUpdates || answer == null) continue;
        if (turn.hostedSearchStep(answer) case final _Step search) {
          task.steps.add(search);
          activeSteps.add(search);
          notifyListeners();
        }
        final calls = _storedObjects(
          answer['tool_calls'],
        ).where((call) => _string(call['id']).isNotEmpty).toList();
        final progress = <String>[];
        reply = task.visibleReply(answer, calls.isNotEmpty, progress.add);
        for (final text in progress) {
          if (messages.lastOrNull?.role == 'assistant' &&
              messages.last.text == text) {
            continue;
          }
          messages.add(_Turn('assistant', text));
        }
        if (progress.isNotEmpty) notifyListeners();
        if (calls.isEmpty) {
          if (reply.isNotEmpty) break;
          if (++emptyReplies > 2) break;
          task.prompt.add({
            'role': 'assistant',
            'content': progress.join('\n'),
          });
          task.prompt.add({
            'role': 'user',
            'content': '请根据已有执行结果继续，或给出最终答复，不重复已执行的操作。',
          });
          await _persist();
          continue;
        }
        emptyReplies = 0;
        task.stage = calls;
        task.prompt.add(
          {...answer, 'role': 'assistant', 'tool_calls': calls}
            ..remove('_pipo_usage'),
        );
      }

      while (task.results.length < task.stage.length &&
          _current(token) &&
          !task.hasUpdates) {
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

        final effect = args == null || !_isEffect(name, args)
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
        final source = args?['source_sequence'] ?? task.consumed - 1;
        Json result;
        if (args == null) {
          result = _failed('工具参数格式无效。');
        } else if (!task.permits(name, args)) {
          result = _failed('当前任务不允许这项操作，请按本轮授权处理。');
        } else if (source is! int || source < 0 || source >= task.consumed) {
          result = _failed('请引用本轮有效的用户输入序号。');
        } else if (prior != null &&
            (prior['ok'] == true || prior['status'] == 'unknown')) {
          result = prior;
        } else {
          if (effect != null) {
            // A durable marker precedes any write. Recheck the input sequence
            // after the flush, immediately before crossing the side-effect boundary.
            task.inFlight = true;
            try {
              await _persist();
            } on Exception {
              task.inFlight = false;
              task.steps.remove(step);
              rethrow;
            }
            if (!_current(token)) return;
            if (task.hasUpdates) {
              task.inFlight = false;
              task.steps.remove(step);
              activeSteps.remove(step);
              break;
            }
          }
          result = await turn.call(
            name,
            name == 'taste_memory'
                ? {...args, 'source_sequence': source}
                : args,
            userText: name == 'taste_memory'
                ? task.inputs[source]
                : task.inputs.take(task.consumed).join('\n'),
            valid: () => _current(token),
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
        task.found = turn.found.values.toList();
        task.record(call, result);
        notifyListeners();
        await _persist();
      }
      if (!_current(token)) return;
      if (task.hasUpdates) continue;
      task.finishStage();
      await _persist();
    }
    if (!_current(token)) return;
    if (reply.isEmpty) {
      reply = task.steps.isEmpty ? '这次未收到回复，请重试。' : '这次未收到最终回复，可以查看执行步骤。';
    }
    if (task.interruptedEffect) {
      reply += '\n应用关闭时有操作正在执行，结果尚未确认。';
    }
    // No await between checking the latest input and retiring its task.
    // Any send during the flush belongs to a new task and is never dropped.
    final finalTurn = _Turn(
      'assistant',
      reply,
      steps: task.steps,
      tracks: task.cards,
      mixes: task.mixes,
    );
    messages.add(finalTurn);
    _checkpoint = _queued.isEmpty ? null : _queued.removeAt(0);
    activeSteps.clear();
    try {
      await _persist();
    } on Exception {
      if (_current(token)) {
        messages.remove(finalTurn);
        if (_checkpoint case final next?) _queued.insert(0, next);
        _checkpoint = task;
      }
      rethrow;
    }
    if (!_current(token)) return;
    if (task.liveSession == live.sessionId && live.connected) {
      live.deliver(
        task.delegationId == null ? reply : '后台任务结果：$reply',
        task.delegationId,
      );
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

  Future<void> stop() async {
    if (!pending && _checkpoint == null) return;
    final token = ++_sequence;
    _releaseBackground();
    final task = _checkpoint;
    for (final item in _tasks) {
      item.signal();
      item.finishRevision();
    }
    _queued.clear();
    _suspended = false;
    final unknown = task?.inFlight == true;
    final steps = List<_Step>.of(task?.steps ?? activeSteps);
    for (final step in steps) {
      if (step.active) {
        step.active = false;
        step.detail = '已停止等待';
      }
    }
    _checkpoint = null;
    if (task != null) {
      messages.add(
        _Turn(
          'assistant',
          unknown ? '已停止等待，已发出的操作可能仍在执行。' : '任务已停止',
          steps: steps,
          tracks: task.cards,
          mixes: task.mixes,
        ),
      );
    }
    activeSteps.clear();
    try {
      await _persist();
    } on Exception {
      if (_current(token)) notice = '任务停止状态未能保存';
    } finally {
      if (_current(token)) {
        pending = false;
        notifyListeners();
        if (_checkpoint != null && !starting) unawaited(resume());
      }
    }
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

  Future<Json> taste(
    Json args,
    String userText,
    bool Function()? valid, {
    _AgentTask? task,
  }) async {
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
    String keyFor(String kind, String data) => musicTasteKey(kind, data);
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
    final current = task;
    if (current?.hasUpdates == true) return _failed('用户已补充条件，未写入旧偏好。');
    final sequence = args['source_sequence'] as int?;
    if (current != null &&
        sequence != null &&
        action == 'remember' &&
        (current.forgotten[key] ?? -1) >= sequence) {
      return _failed('这条偏好已被删除，不能从旧消息恢复。');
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
      if (current != null && sequence != null && action == 'forget') {
        current.forgotten[key] = sequence;
      }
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
