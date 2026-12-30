part of '../assistant.dart';

class _AgentTask {
  _AgentTask(String text, this.prompt, {this.mode = 'action', String? taskId})
    : id = taskId ?? DateTime.now().microsecondsSinceEpoch.toString(),
      inputs = [text];

  factory _AgentTask.fromJson(Json data) {
    final task = _AgentTask(
      _string(data['text']),
      _storedObjects(data['prompt']),
      mode: _string(data['mode']).isEmpty ? 'action' : _string(data['mode']),
      taskId: data['id'] as String?,
    );
    if (data['supplements'] case final List rows) {
      task.inputs.addAll(
        rows.whereType<String>().where((text) => text.isNotEmpty),
      );
    }
    task.consumed = (data['consumed'] as int? ?? 1).clamp(
      1,
      task.inputs.length,
    );
    task.round = data['round'] as int? ?? 0;
    task.failures = data['failures'] as int? ?? 0;
    task.allowWeb = data['allowWeb'] != false;
    task.plan.addAll(_storedObjects(data['plan']));
    task.forgotten.addAll(
      _json(data['forgotten']).map((key, value) => MapEntry(key, value as int)),
    );
    task.contextLimit = (data['contextLimit'] as int? ?? 64000).clamp(
      8000,
      64000,
    );
    task.stage = _storedObjects(data['stage']);
    task.results = _storedObjects(
      data['results'],
    ).take(task.stage.length).toList();
    task.steps.addAll(_storedObjects(data['steps']).map(_Step.fromJson));
    task.cards.addAll(_storedObjects(data['cards']).map(Track.fromJson));
    task.mixes.addAll(
      _storedObjects(data['mixes']).map(_MixtapeResult.fromJson),
    );
    task.found = _storedObjects(data['found']).map(Track.fromJson).toList();
    task.effects.addAll(
      _json(data['effects']).map((key, value) => MapEntry(key, _json(value))),
    );
    task.receipts.addAll(
      _json(data['receipts']).map((key, value) => MapEntry(key, _json(value))),
    );
    task.inFlight = data['inFlight'] == true;
    task.readOnly = data['readOnly'] == true;
    task.interruptedEffect = data['interruptedEffect'] == true;
    return task;
  }

  final String id;
  final List<String> inputs;
  String get text => inputs.first;
  int consumed = 1;
  bool get hasUpdates => consumed < inputs.length || revisingSpeech != null;
  Completer<void>? revisingSpeech;

  void finishRevision() {
    revisingSpeech?.complete();
    revisingSpeech = null;
  }

  final String mode;
  final plan = <Json>[];
  final forgotten = <String, int>{};
  int contextLimit = 64000;
  int failures = 0;
  bool allowWeb = true;
  // Only the live socket which accepted the delegation can receive its result.
  Future<void>? saving;
  int? liveSession;
  String? delegationId;
  Completer<void> _changed = Completer<void>();

  void signal() {
    _changed.complete();
    _changed = Completer<void>();
  }

  void append(String value) {
    inputs.add(value);
    failures = 0;
    signal();
  }

  // Finish the protocol's tool-call pairs before sending any new user input.
  // Calls already dispatched retain their real receipts, including failures.
  void consumeUpdates() {
    if (!hasUpdates) return;
    while (results.length < stage.length) {
      record(stage[results.length], {
        'ok': false,
        'status': 'superseded',
        'message': '用户已补充要求，这个操作未执行。',
      });
    }
    finishStage();
    for (final input in inputs.skip(consumed)) {
      prompt.add({'role': 'user', 'content': input});
    }
    consumed = inputs.length;
  }

  void finishStage() {
    if (stage.isEmpty) return;
    prompt.addAll(results);
    results = [];
    stage = [];
    round++;
  }

  final List<Json> prompt;
  final steps = <_Step>[];
  final cards = <Track>[];
  final mixes = <_MixtapeResult>[];
  final effects = <String, Json>{};
  final receipts = <String, Json>{};
  List<Track> found = [];
  List<Json> stage = [];
  List<Json> results = [];
  int round = 0;
  bool inFlight = false;
  bool readOnly = false;
  bool interruptedEffect = false;

  bool get containsProduction =>
      mixes.isNotEmpty ||
      steps.any((step) => _savedProductionSteps.containsKey(step.name)) ||
      stage.any(
        (call) =>
            _savedProductionSteps.containsKey(_json(call['function'])['name']),
      );

  Json toJson() => {
    'id': id,
    'text': text,
    'mode': mode,
    if (inputs.length > 1) 'supplements': inputs.skip(1).toList(),
    'consumed': consumed,
    'plan': plan,
    'forgotten': forgotten,
    'contextLimit': contextLimit,
    'failures': failures,
    'allowWeb': allowWeb,
    'prompt': prompt,
    'round': round,
    'stage': stage,
    'results': results,
    'steps': steps.map((step) => step.toJson()).toList(),
    'cards': cards.map(_savedTrack).toList(),
    'mixes': mixes.map((item) => item.toJson()).toList(),
    'found': found.map(_savedTrack).toList(),
    'effects': effects,
    'receipts': receipts,
    'inFlight': inFlight,
    'readOnly': readOnly,
    'interruptedEffect': interruptedEffect,
  };

  void acceptInterruptedEffect() {
    if (!inFlight) return;
    inFlight = false;
    interruptedEffect = true;
    if (results.length >= stage.length) return;
    final tool = stage[results.length];
    const message = '应用关闭时此操作正在执行，结果未确认。请先查看当前状态核对。';
    if (steps.lastOrNull case final _Step step) {
      step.active = false;
      step.failed = true;
      step.detail = message;
    }
    record(tool, {'ok': false, 'status': 'unknown', 'message': message});
  }

  void record(Json call, Json result) {
    final id = _string(call['id']);
    final reference = receipts.containsKey(id)
        ? '$round:${results.length}:$id'
        : id;
    final encoded = jsonEncode(result);
    receipts[reference] = result;
    if (receipts.length > 48) receipts.remove(receipts.keys.first);
    results.add({
      'role': 'tool',
      'tool_call_id': id,
      'content': encoded.length <= 12000
          ? encoded
          : jsonEncode({
              'ok': result['ok'],
              'message': result['message'],
              for (final key in [
                'status',
                'draft_id',
                'draft_policy',
                'next_offset',
              ])
                if (result.containsKey(key)) key: result[key],
              '_result_view': {
                'tool_call_id': reference,
                'read_tool': 'get_tool_result',
              },
              for (final key in ['tracks', 'memories'])
                if (result[key] is List)
                  key: (result[key] as List).take(6).toList(),
            }),
    });
  }
}

List<Json> _storedObjects(Object? values) =>
    values is List ? values.whereType<Map>().map(_json).toList() : [];

Json _savedTrack(Track track) => {
  ..._trackRow(track),
  if (track.extra.containsKey('recordingId') ||
      track.extra.containsKey('versionKey') ||
      track.provider == 'qq' && track.extra.containsKey('numericId'))
    'extra': {
      for (final key in [
        'recordingId',
        'versionKey',
        if (track.provider == 'qq') ...['numericId', 'songType'],
      ])
        if (track.extra.containsKey(key)) key: track.extra[key],
    },
  if (track.provider == 'local' && Uri.tryParse(track.url)?.scheme == 'file')
    'url': track.url,
};

bool _isEffect(String name, Json args) {
  return switch (name) {
    'playback_tool' => args['operation'] != 'state',
    'taste_memory' => args['operation'] != 'search',
    'commit_queue' ||
    'skip_current' ||
    'like_current' ||
    'like_track' ||
    'retry_favorite' ||
    'modify_playlist_current' ||
    'create_playlist_from_tracks' => true,
    _ => false,
  };
}

String _effectKey(String name, Json args) =>
    jsonEncode([name, _orderedArguments(args)]);

dynamic _orderedArguments(Object? args) {
  if (args is Map) {
    final entries = args.entries.toList()
      ..sort((a, b) => a.key.toString().compareTo(b.key.toString()));
    return {
      for (final entry in entries) entry.key: _orderedArguments(entry.value),
    };
  }
  if (args is List) return args.map(_orderedArguments).toList();
  return args;
}
