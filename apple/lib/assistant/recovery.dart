part of '../assistant.dart';

class _AgentTask {
  _AgentTask(this.text, this.prompt);

  factory _AgentTask.fromJson(Json data) {
    final task = _AgentTask(
      _string(data['text']),
      _storedObjects(data['prompt']),
    );
    task.round = data['round'] is int ? (data['round'] as int).clamp(0, 12) : 0;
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

  final String text;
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

  Json toJson() => {
    'text': text,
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
    receipts[reference] = result;
    final encoded = jsonEncode(result);
    results.add({
      'role': 'tool',
      'tool_call_id': id,
      'content': encoded.length <= 12000
          ? encoded
          : jsonEncode({
              'ok': result['ok'],
              'message': result['message'],
              if (result.containsKey('status')) 'status': result['status'],
              '_result_view': {
                'tool_call_id': reference,
                'read_tool': 'get_tool_result',
              },
              for (final key in ['tracks', 'memories', 'stems', 'pairs'])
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
      track.extra.containsKey('versionKey'))
    'extra': {
      for (final key in ['recordingId', 'versionKey'])
        if (track.extra.containsKey(key)) key: track.extra[key],
    },
  if (track.provider == 'local' && Uri.tryParse(track.url)?.scheme == 'file')
    'url': track.url,
};

bool _isEffect(String name, Json args) {
  return switch (name) {
    'playback_tool' => args['operation'] != 'state',
    'taste_memory' => args['operation'] != 'search',
    'studio_tool' => _studioEffect(args),
    'commit_queue' ||
    'skip_current' ||
    'like_current' ||
    'like_track' ||
    'retry_favorite' ||
    'modify_playlist_current' ||
    'create_playlist_from_tracks' ||
    'prepare_mixtape_audio' ||
    'open_mixtape_workbench' ||
    'try_mixtape_transition' ||
    'publish_mixtape_workbench' ||
    'deliver_studio_mixtape' ||
    'play_studio_mixtape' => true,
    _ => false,
  };
}

bool _usesStudioProject(Json args) {
  final tool = _string(args['tool']);
  return _StudioProjects.directTools.contains(tool) ||
      (_string(args['project_id']).isNotEmpty &&
          _StudioProjects.jobTools.contains(tool));
}

bool _studioEffect(Json args) {
  final tool = _string(args['tool']);
  if (_usesStudioProject(args)) {
    return !_StudioProjects.readTools.contains(tool) &&
        !(tool == 'open_project' && _string(args['project_id']).isNotEmpty);
  }
  return !['list_models', 'analyze_audio'].contains(tool);
}

String _effectKey(String name, Json args) =>
    jsonEncode([name, _orderedArguments(args)]);

dynamic _orderedArguments(Object? args) {
  if (args is Map) {
    final entries =
        args.entries
            .where(
              (entry) => ![
                'operation_id',
                'expected_revision',
                'action_id',
              ].contains(entry.key),
            )
            .toList()
          ..sort((a, b) => a.key.toString().compareTo(b.key.toString()));
    return {
      for (final entry in entries) entry.key: _orderedArguments(entry.value),
    };
  }
  if (args is List) return args.map(_orderedArguments).toList();
  return args;
}
