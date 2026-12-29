part of '../assistant.dart';

const _workbenchTools = [
  _Tool(
    'load_production_tools',
    '查看制作工具',
    'List Apple production tools and their actual scope.',
    {},
  ),
  _Tool(
    'prepare_mixtape_audio',
    '准备制作音频',
    'Decode one selected, authorized track into a Studio asset. Requires a known duration.',
    {'track_key': _text},
    ['track_key'],
  ),
  _Tool(
    'open_mixtape_workbench',
    '打开 Mixtape 工作台',
    'Open or update the current ordered draft. Use resume_previous for a new revision from a published draft. '
        'Allow natural, unedited transitions only when the user authorizes them.',
    {
      'scene': _text,
      'track_keys': _strings,
      'required_track_keys': _strings,
      'requested_track_count': _integer,
      'allow_unmixed': _boolean,
      'resume_previous': _boolean,
      'mix_brief': _text,
      'allow_trim_intro': _boolean,
      'allow_trim_outro': _boolean,
    },
  ),
  _Tool(
    'get_mixtape_workbench',
    '读取 Mixtape 草稿',
    'Read a persisted draft, selected tracks and recorded audition takes.',
    {'workbench_id': _text},
  ),
  _Tool(
    'check_mixtape_order',
    '检查混音曲序',
    'Check exact adjacency, take IDs, required tracks and playback availability without publishing.',
    {'workbench_id': _text, 'order': _strings, 'take_ids': _strings},
    ['order'],
  ),
  _Tool(
    'publish_mixtape_workbench',
    '保存 Mixtape 曲序',
    'Publish the final explicit order and confirmed rendered take IDs. Use an empty take only for an authorized natural transition. '
        'Missing takes or incompatible source windows keep the draft open.',
    {
      'workbench_id': _text,
      'order': _strings,
      'take_ids': _strings,
      'name': _text,
      'tagline': _text,
    },
    ['order'],
  ),
  _Tool(
    'inspect_mixtape_audio',
    '检查混音音频',
    'Read measured audio structure for a real track. candidates mode only reads cached analysis.',
    {'mode': _text, 'track_key': _text, 'track_keys': _strings},
  ),
  _Tool(
    'analyze_mixtape_pair',
    '分析混音过渡',
    'Inspect the measured structure and any timed sidecar lyrics on two local files selected by the user. Does not render.',
    {
      'from_track_key': _text,
      'to_track_key': _text,
      'method': _mixtapeMethod,
      'cut_window': _windowSchema,
    },
    ['from_track_key', 'to_track_key'],
  ),
  _Tool(
    'try_mixtape_transition',
    '试制混音过渡',
    'Render a local layered audition at the explicit measured window in the original song tempo. '
        'Use harmony for harmonic stems, rhythm for a beat-aligned handoff, or melody_vocal for outgoing melody layered with the incoming timed lead vocal. '
        'Optional melody_edit affects only the separated outgoing melody. Only select the returned take_id after hearing this exact take.',
    {
      'from_track_key': _text,
      'to_track_key': _text,
      'method': _mixtapeMethod,
      'cut_window': _windowSchema,
      'melody_edit': _melodyEditSchema,
      'workbench_id': _text,
    },
    ['from_track_key', 'to_track_key', 'method', 'cut_window'],
  ),
  _Tool(
    'get_mixtape_quality',
    '查看混音结果',
    'Read the saved draft or audition measurements and render status. Use before reporting any technical result.',
    {'target': _text},
  ),
  _Tool(
    'deliver_studio_mixtape',
    '交付 Studio 音频',
    'Deliver an applied project render by its exact project_id, expected_revision, asset_id and job_id. '
        'For a standalone Assistant rendering use its returned asset_id and job_id. '
        'When present, artifact_id must match the exact logical artifact reference in the render receipt. Does not start playback.',
    {
      'project_id': _text,
      'expected_revision': _integer,
      'asset_id': _text,
      'artifact_id': _text,
      'job_id': _text,
      'title': _text,
      'preview': _boolean,
    },
    ['asset_id', 'job_id'],
  ),
  _Tool(
    'play_studio_mixtape',
    '播放 Studio 成品',
    'Play a delivered audio asset or the published continuous queue with its confirmed takes by exact result_id.',
    {'result_id': _text},
    ['result_id'],
  ),
];

const _mixtapeMethod = {
  'type': 'string',
  'enum': ['harmony', 'rhythm', 'melody_vocal'],
};
const _melodyEditSchema = {
  'type': 'object',
  'additionalProperties': false,
  'properties': {
    'transpose_semitones': {'type': 'integer', 'minimum': -3, 'maximum': 3},
    'warp_rate': {'type': 'number', 'minimum': .9, 'maximum': 1.1},
    'phase_offset_ms': {'type': 'number', 'minimum': -125, 'maximum': 125},
    'gain_db': {'type': 'number', 'minimum': -6, 'maximum': 6},
    'high_pass_hz': {'type': 'number', 'minimum': 60, 'maximum': 400},
    'low_pass_hz': {'type': 'number', 'minimum': 1200, 'maximum': 12000},
    'pan': {'type': 'number', 'minimum': -.65, 'maximum': .65},
    'eq_frequency_hz': {'type': 'number', 'minimum': 150, 'maximum': 8000},
    'eq_gain_db': {'type': 'number', 'minimum': -6, 'maximum': 6},
    'eq_q': {'type': 'number', 'minimum': .4, 'maximum': 4},
    'compressor_threshold_db': {
      'type': 'number',
      'minimum': -30,
      'maximum': -8,
    },
    'compressor_ratio': {'type': 'number', 'minimum': 1.2, 'maximum': 4},
    'reverb_mix': {'type': 'number', 'minimum': 0, 'maximum': .22},
    'reverb_decay_seconds': {'type': 'number', 'minimum': .2, 'maximum': 1.2},
  },
};
const _windowSchema = {
  'type': 'object',
  'additionalProperties': false,
  'properties': {
    'outgoing_start_ms': _integer,
    'incoming_start_ms': _integer,
    'overlap_ms': _integer,
  },
  'required': ['outgoing_start_ms', 'incoming_start_ms', 'overlap_ms'],
};

class _MixtapeResult {
  const _MixtapeResult(
    this.id,
    this.title,
    this.trackCount,
    this.transitionCount,
  );

  factory _MixtapeResult.fromJson(Json value) => _MixtapeResult(
    _string(value['result_id']),
    _string(value['title']),
    value['track_count'] as int? ?? 0,
    value['mixed_count'] as int? ?? 0,
  );

  final String id;
  final String title;
  final int trackCount;
  final int transitionCount;

  Json toJson() => {
    'result_id': id,
    'title': title,
    'track_count': trackCount,
    'mixed_count': transitionCount,
  };
}

class _MixtapeBook {
  final drafts = <String, Json>{};
  final assets = <String, Json>{};
  String? currentDraft;
  String? lastMix;
  String? lastDelivery;
  String? playingMix;
  int replayRevision = 0;
  Future<Json> _lastWrite = Future.value(const {});

  Json toJson() => {
    'drafts': drafts,
    'assets': assets,
    'currentDraft': currentDraft,
    'lastMix': lastMix,
    'lastDelivery': lastDelivery,
  };

  void restore(Json book) {
    drafts
      ..clear()
      ..addAll(
        _json(book['drafts']).map((key, value) => MapEntry(key, _json(value))),
      );
    assets
      ..clear()
      ..addAll(
        _json(book['assets']).map((key, value) => MapEntry(key, _json(value))),
      );
    currentDraft = book['currentDraft'] as String?;
    lastMix = book['lastMix'] as String?;
    lastDelivery = book['lastDelivery'] as String?;
  }

  Iterable<Track> get knownTracks sync* {
    for (final asset in assets.values) {
      final source = _json(asset['track']);
      if (source.isNotEmpty) yield Track.fromJson(source);
    }
    for (final draft in drafts.values) {
      yield* _storedObjects(draft['tracks']).map(Track.fromJson);
    }
  }

  bool hasUnavailableSource(String? id) {
    if (!isPhoneDevice || assets[id]?['delivered'] == true) return false;
    // Only the published order needs its sources again. A workbench can
    // contain unused candidates, and a delivered file plays independently.
    final order = drafts[id]?['order'];
    return order is List &&
        order.whereType<String>().any(
          (key) => !AppleMusic.supportsProvider(key.split(':').first),
        );
  }

  Iterable<String> orderedCovers(String id) sync* {
    final draft = drafts[id];
    final covers = {
      for (final track in _storedObjects(draft?['tracks']))
        track['key']: _string(track['cover']),
    };
    for (final key in draft?['order'] as List? ?? const []) {
      if (covers[key] case final String cover) yield cover;
    }
  }
}

bool _studioFileReference(String id) =>
    id.startsWith('renders/') || id.startsWith('media/');

extension _MixtapeToolTurn on _ToolTurn {
  _MixtapeBook get _book => _shared.owner._mixtape;

  Future<Json> _workbench(
    String name,
    Json args,
    List<Track>? cards,
    bool Function()? valid,
  ) async {
    final owner = _shared.owner;
    final scope = owner._accountScope;
    bool current() => scope == owner._accountScope && valid?.call() != false;
    if (name == 'play_studio_mixtape') {
      final id = _string(args['result_id']);
      if (id.isEmpty) return _failed('请指定已交付音频或已发布曲序的编号。');
      return _playAssetOrOrder(current, id: id);
    }
    await owner.ready;
    if (!current()) return _failed('已停止当前操作。');
    switch (name) {
      case 'load_production_tools':
        return {
          'ok': true,
          'tools': [
            _tools['studio_tool']!.schema,
            ..._workbenchTools.skip(1).map((tool) => tool.schema),
          ],
        };
      case 'open_mixtape_workbench':
        return _openWorkbench(args);
      case 'get_mixtape_workbench':
        final draft = _findDraft(args);
        return draft == null
            ? _failed('没有找到混音草稿。')
            : {'ok': true, 'workbench': _viewDraft(draft)};
      case 'check_mixtape_order':
        return _checkOrder(args);
      case 'publish_mixtape_workbench':
        return _publishOrder(args, current);
      case 'inspect_mixtape_audio':
        final tracks = _resolve(args);
        if (tracks.isEmpty || tracks.length > 8) return _failed('请选择 1–8 首曲目。');
        final cached = args['mode'] == 'candidates';
        return {
          'ok': true,
          'tracks': [
            for (final track in tracks)
              await _inspect(track, cacheOnly: cached),
          ],
        };
      case 'analyze_mixtape_pair':
      case 'try_mixtape_transition':
        return _pairTool(name, args, cards, current);
      case 'get_mixtape_quality':
        final id = switch (args['target']) {
          'current' => _currentSavedMix(),
          'latest_chat' => _book.lastMix,
          _ => _currentSavedMix() ?? _book.lastMix ?? _book.currentDraft,
        };
        final draft = _book.drafts[id];
        return draft == null
            ? _failed('没有可核对的混音记录。')
            : {
                'ok': true,
                'workbench_id': id,
                'published': draft['published'] == true,
                'status': draft['status'],
                'takes': _viewDraft(draft)['takes'],
                'confirmed_take_count':
                    (draft['confirmed_takes'] as List? ?? [])
                        .whereType<Map>()
                        .length,
              };
      case 'prepare_mixtape_audio':
        return _prepareAudio(args, cards, current);
      case 'deliver_studio_mixtape':
        return _deliverAsset(args, cards, current);
      default:
        return _failed('工作台操作不可用。');
    }
  }

  Json _viewTake(Json take) => {...take}..remove('take_ref');

  Json _viewDraft(Json draft) => {
    ...draft,
    'takes': _json(
      draft['takes'],
    ).map((id, take) => MapEntry(id, _viewTake(_json(take)))),
  }..remove('confirmed_takes');

  Json? _findDraft(Json args) {
    final id = _string(args['workbench_id']);
    return _book.drafts[id.isEmpty ? _book.currentDraft : id];
  }

  Future<Json> _saveWorkbench(Json Function() change) {
    final book = _book;
    return book._lastWrite = book._lastWrite.then((_) async {
      if (!identical(_book, book)) return _failed('音乐账号已切换。');
      final previous = jsonEncode(book.toJson());
      final result = change();
      if (result['ok'] != true) return result;
      try {
        await _shared.owner._persist();
        return result;
      } on Exception {
        book.restore(_json(jsonDecode(previous)));
        return _failed('工作台记录未保存。');
      }
    });
  }

  Future<Json> _openWorkbench(Json args) async {
    final tracks = _resolve(args);
    final revise = args['resume_previous'] == true;
    final existing = _book.drafts[revise ? _book.lastMix : _book.currentDraft];
    final previous = !revise && existing?['published'] == true
        ? null
        : existing;
    if (revise && previous == null) return _failed('没有可继续编辑的已保存曲序。');
    final loaded = _storedObjects(previous?['tracks']).map(Track.fromJson);
    final candidates = _distinct([...loaded, ...tracks]);
    final required =
        args['required_track_keys'] as List? ??
        previous?['required_track_keys'] as List? ??
        [];
    if (required.any((key) => !candidates.any((track) => track.key == key))) {
      return _failed('必选曲目必须来自工作台真实曲目。');
    }
    final count =
        args['requested_track_count'] as int? ??
        previous?['requested_track_count'] as int? ??
        0;
    if (count < 0 || count > 80) return _failed('曲目数应在允许范围内。');
    final id = !revise && previous != null
        ? _string(previous['id'])
        : _localId('mixtape');
    final row = <String, dynamic>{
      'id': id,
      'scene': _string(args['scene'] ?? previous?['scene']),
      'mix_brief': _string(args['mix_brief'] ?? previous?['mix_brief']),
      'tracks': candidates.take(80).map(_savedTrack).toList(),
      'required_track_keys': required,
      'requested_track_count': count,
      'allow_unmixed':
          args['allow_unmixed'] ?? previous?['allow_unmixed'] ?? false,
      'allow_trim_intro':
          args['allow_trim_intro'] ?? previous?['allow_trim_intro'] ?? true,
      'allow_trim_outro':
          args['allow_trim_outro'] ?? previous?['allow_trim_outro'] ?? true,
      'takes': _json(previous?['takes']),
      'published': false,
      'status': 'draft',
    };
    return _saveWorkbench(() {
      _book.drafts[id] = row;
      _book.currentDraft = id;
      return {'ok': true, 'workbench_id': id, 'workbench': _viewDraft(row)};
    });
  }

  Future<Json> _checkOrder(Json args, {bool includePlan = false}) async {
    final draft = _findDraft(args);
    if (draft == null) return _failed('没有找到混音草稿。');
    final order = (args['order'] as List).whereType<String>().toList();
    final candidates = {
      for (final track in _storedObjects(draft['tracks']).map(Track.fromJson))
        track.key: track,
    };
    final takeIds = args['take_ids'] as List? ?? [];
    if (order.isEmpty ||
        order.toSet().length != order.length ||
        !order.every(candidates.containsKey) ||
        takeIds.length > order.length - 1) {
      return _failed('请使用草稿中的不重复曲目，并为相邻曲目提供对应试听编号。');
    }
    final required = draft['required_track_keys'] as List? ?? [];
    final count = draft['requested_track_count'] as int? ?? 0;
    if (!required.every(order.contains) || count > 0 && order.length != count) {
      return _failed('曲序未包含全部必选曲目，或曲目数不符合要求。');
    }
    final takes = _json(draft['takes']);
    final plan = <Json?>[];
    final pairs = <Json>[];
    final allowUnmixed = draft['allow_unmixed'] == true;
    var ready = true;
    for (var index = 0; index < order.length - 1; index++) {
      final from = order[index];
      final to = order[index + 1];
      final id = index < takeIds.length ? _string(takeIds[index]) : '';
      final take = _json(takes[id]);
      final reference = _json(take['take_ref']);
      final status = id.isEmpty
          ? allowUnmixed
                ? 'natural'
                : 'missing_take'
          : take['from_track_key'] != from || take['to_track_key'] != to
          ? 'take_pair_mismatch'
          : reference.isEmpty
          ? 'render_required'
          : 'selected';
      ready = ready && (status == 'selected' || status == 'natural');
      plan.add(status == 'selected' ? reference : null);
      pairs.add({
        'from_track_key': from,
        'to_track_key': to,
        'take_id': id,
        'status': status,
      });
    }
    Json? validation;
    if (ready) {
      validation = await app.studio({
        'command': 'validate_mixtape',
        'tracks': [for (final key in order) candidates[key]!.toJson()],
        'takes': plan,
        'allowUnmixed': allowUnmixed,
        'allowTrimIntro': draft['allow_trim_intro'] == true,
        'allowTrimOutro': draft['allow_trim_outro'] == true,
      });
    }
    final verified = validation?['ok'] == true;
    return {
      'ok': true,
      'workbench_id': draft['id'],
      'order': order,
      'pairs': verified ? (validation?['pairs'] ?? pairs) : pairs,
      'can_publish': verified,
      'mixed_count': ?validation?['mixed_count'],
      'unmixed_count': ?validation?['unmixed_count'],
      if (includePlan) 'confirmed_takes': plan,
      if (validation != null && !verified)
        'message': _string(validation['message']).isEmpty
            ? '播放器未能验证所选过渡。'
            : _string(validation['message']),
    };
  }

  Future<Json> _publishOrder(Json args, bool Function() current) async {
    final before = _findDraft(args);
    if (before == null) return _failed('没有找到混音草稿。');
    final checked = await _checkOrder(args, includePlan: true);
    if (!current()) return _failed('已停止当前操作。');
    if (checked['ok'] != true) return checked;
    final plan = checked.remove('confirmed_takes') as List<Json?>;
    if (checked['can_publish'] != true) {
      return {
        ...checked,
        'ok': false,
        'message': checked['message'] ?? '请选择相邻曲目对应的有效过渡。旧试听没有连续播放凭据时需要重新渲染。',
      };
    }
    final id = _string(checked['workbench_id']);
    final count = plan.whereType<Json>().length;
    final mode = count > 0 ? 'confirmed_transitions' : 'natural_order';
    final enteredName = _string(args['name']);
    final title = enteredName.isEmpty ? _string(before['scene']) : enteredName;
    return _saveWorkbench(() {
      final draft = _book.drafts[id];
      if (!identical(draft, before) || draft?['published'] == true) {
        return _failed('该工作台已更新，请重新确认曲序及试听。');
      }
      _book.drafts[id] = {
        ...before,
        'name': title,
        'tagline': _string(args['tagline']),
        'order': checked['order'],
        'confirmed_takes': plan,
        'published': true,
        'status': mode,
      };
      _book.lastMix = id;
      return {
        'ok': true,
        'published': true,
        'workbench_id': id,
        'result_id': id,
        'title': title,
        'track_count': (checked['order'] as List).length,
        'mode': mode,
        'mixed_count': count,
        'unmixed_count': plan.length - count,
        'message': count == 0 ? '已保存自然衔接曲序' : '已发布包含确认过渡的 Mixtape',
      };
    });
  }

  String? _currentSavedMix() {
    final id = _book.playingMix;
    final draft = _book.drafts[id];
    final current = app.queue.map((track) => track.key).toList();
    return draft != null && listEquals(draft['order'] as List?, current)
        ? id
        : null;
  }

  Future<Json> _inspect(Track track, {bool cacheOnly = false}) async {
    if (track.provider != 'local' ||
        Uri.tryParse(track.url)?.scheme != 'file') {
      return {
        'track': _trackRow(track),
        'available': false,
        'message': '音频分析仅支持用户选择的本地文件。',
      };
    }
    try {
      final result = await app.studio({
        'command': 'inspect_mixtape_source',
        'track': track.toJson(),
        'cacheOnly': cacheOnly,
        'requestId': _localId('structure'),
      });
      final summary = <String, dynamic>{};
      for (final entry in result.entries) {
        if (entry.key == 'result' && entry.value == null) continue;
        if (entry.value is List) {
          final values = entry.value as List;
          summary[entry.key] = values.length <= 80
              ? values
              : [...values.take(40), ...values.skip(values.length - 40)];
        } else {
          summary[entry.key] = entry.value;
        }
      }
      return {
        'track': _trackRow(track),
        'available':
            summary.isNotEmpty &&
            summary['ok'] != false &&
            summary.keys.any((key) => key != 'ok'),
        'analysis': summary,
      };
    } on Exception {
      return {'track': _trackRow(track), 'available': false};
    } on StateError {
      return {'track': _trackRow(track), 'available': false};
    }
  }

  Future<Json> _pairTool(
    String tool,
    Json args,
    List<Track>? cards,
    bool Function()? valid,
  ) async {
    final from = _find(_string(args['from_track_key']));
    final to = _find(_string(args['to_track_key']));
    if (from == null || to == null || from.key == to.key) {
      return _failed('请选择两首不同的真实曲目。');
    }
    final window = _json(args['cut_window']);
    final outgoing = window['outgoing_start_ms'];
    final incoming = window['incoming_start_ms'];
    final overlap = window['overlap_ms'];
    final method = _string(args['method']);
    final bounded =
        outgoing is int &&
        incoming is int &&
        overlap is int &&
        outgoing >= 0 &&
        incoming >= 0 &&
        overlap >= 600 &&
        overlap <= 9000 &&
        (from.durationMs == 0 || outgoing + overlap <= from.durationMs) &&
        (to.durationMs == 0 || incoming + overlap < to.durationMs);
    if (tool == 'analyze_mixtape_pair') {
      return {
        'ok': true,
        'outgoing': await _inspect(from),
        'incoming': await _inspect(to),
        if (window.isNotEmpty)
          'window': {'scope': 'source_time_bounds', 'valid': bounded},
      };
    }
    if (!const {'harmony', 'rhythm', 'melody_vocal'}.contains(method) ||
        !bounded) {
      return _failed('请选择有效的分层方式及两首音频的源文件窗口。');
    }
    if (from.provider != 'local' ||
        to.provider != 'local' ||
        Uri.tryParse(from.url)?.scheme != 'file' ||
        Uri.tryParse(to.url)?.scheme != 'file') {
      return _failed('请选择两首用户有权编辑的本地音频文件。');
    }
    final draft = _findDraft(args);
    if (_string(args['workbench_id']).isNotEmpty && draft == null) {
      return _failed('没有找到指定混音草稿。');
    }
    if (draft?['published'] == true) return _failed('请在未发布草稿中保留试听。');
    return _studioJob('transition', valid, (request) async {
      final result = await app.studio({
        'command': 'audio_render_transition',
        'outgoingTrack': from.toJson(),
        'incomingTrack': to.toJson(),
        'outgoingStartMs': outgoing,
        'incomingStartMs': incoming,
        'overlapMs': overlap,
        'method': method,
        'allowTrimIntro': draft?['allow_trim_intro'] != false,
        'allowTrimOutro': draft?['allow_trim_outro'] != false,
        'melody_edit': ?args['melody_edit'],
        'requestId': request,
      });
      final evidence = <String, dynamic>{
        for (final key in [
          'leadInMs',
          'transitionMs',
          'tailStartMs',
          'totalMs',
          'outgoingSegmentStartMs',
          'incomingTailStartSourceMs',
          'tempoRatio',
          'limiterReductionDb',
        ])
          if (result.containsKey(key)) key: result[key],
      };
      final id = _localId('take');
      final reference = _json(result['takeRef']);
      return _registerStudioOutput(request, result, cards, valid, (preview) {
        if (draft != null && !identical(_book.drafts[draft['id']], draft)) {
          return _failed('该工作台已更新，请重新确认曲序及试听。');
        }
        final take = {
          'take_id': id,
          'asset_id': id,
          'job_id': request,
          'from_track_key': from.key,
          'to_track_key': to.key,
          'method': method,
          'requested_window': window,
          'measured_window': evidence,
          'quality': _json(result['quality']),
          if (reference.isNotEmpty) 'take_ref': reference,
          'track': _savedTrack(preview),
          'preview': true,
        };
        _book.assets[id] = take;
        if (draft != null) {
          final draftId = _string(draft['id']);
          _book.drafts[draftId] = {
            ...draft,
            'takes': {..._json(draft['takes']), id: take},
          };
        }
        return {
          'ok': true,
          'take': _viewTake(take),
          'publishable': reference.isNotEmpty,
          'message': reference.isEmpty ? '已生成过渡试听' : '已生成可试听并选择的过渡',
        };
      }, unavailable: '未生成可试听的过渡。');
    });
  }

  Future<Json> _prepareAudio(
    Json args,
    List<Track>? cards,
    bool Function()? valid,
  ) async {
    final track = _find(_string(args['track_key']));
    if (track == null || track.durationMs <= 0) return _failed('请选择已确认时长的曲目。');
    return _studioJob('prepare', valid, (request) async {
      final result = await app.studio({
        'command': 'audio_decode_window',
        'track': track.toJson(),
        'startMs': 0,
        'endMs': track.durationMs,
        'actualFramesOnly': true,
        'requestId': request,
      });
      return _registerStudioOutput(request, result, cards, valid, (prepared) {
        final frames = result['frames'];
        final rate = result['sampleRate'];
        if (frames is! int ||
            frames <= 0 ||
            rate is! int ||
            rate <= 0 ||
            ((frames * 1000 / rate).round() - track.durationMs).abs() > 1000) {
          return _failed('读取的音频时长与原曲不符，未登记为完整素材。');
        }
        final id = _localId('asset');
        final asset = {
          'asset_id': id,
          'job_id': request,
          'track': _savedTrack(prepared),
        };
        _book.assets[id] = asset;
        return {'ok': true, ...asset, 'message': '已准备完整音频素材'};
      }, unavailable: '未能准备音频素材。');
    });
  }

  Future<Json> _registerStudioOutput(
    String request,
    Json result,
    List<Track>? cards,
    bool Function()? valid,
    Json Function(Track) register, {
    required String unavailable,
  }) async {
    final output = _json(result['track']);
    var recorded = false;
    try {
      if (valid?.call() == false) return _failed('任务已停止。');
      if (output.isEmpty || result['ok'] == false) {
        return _failed(unavailable);
      }
      final track = Track.fromJson(output);
      final saved = await _saveWorkbench(() {
        if (valid?.call() == false) return _failed('任务已停止。');
        return register(track);
      });
      recorded = saved['ok'] == true;
      if (recorded && valid?.call() != false) _showAudio(track, cards);
      return saved;
    } finally {
      if (!recorded) await _discardStudioOutput(request, result, output);
    }
  }

  Future<void> _discardStudioOutput(
    String request,
    Json result,
    Json output,
  ) async {
    final path = result['path'];
    if (result['request_id'] != request ||
        path is! String ||
        path != output['id'] ||
        File(path).absolute.uri.toString() != output['url']) {
      return;
    }
    final file = File(path);
    final outputPath = _studioPosixPath(path);
    final takeId = _json(result['takeRef'])['takeId'];
    if (takeId is String && outputPath.endsWith('/$takeId/bridge.wav')) {
      final receipt = File('${file.parent.path}/take.json');
      if (await file.exists()) await file.delete();
      if (await receipt.exists()) await receipt.delete();
      await file.parent.delete();
    } else if (RegExp(r'/Pipo Studio/decode-\d+\.wav$').hasMatch(outputPath) &&
        await file.exists()) {
      await file.delete();
    }
  }

  Future<Json> _deliverAsset(
    Json args,
    List<Track>? cards,
    bool Function() current,
  ) async {
    if (_string(args['project_id']).isNotEmpty) {
      return _deliverProjectAsset(args, cards, current);
    }
    if (args.containsKey('expected_revision') ||
        args.containsKey('artifact_id')) {
      return _failed('交付 Studio 工程音频需要指定工程。');
    }
    final id = _string(args['asset_id']);
    final asset = _book.assets[id];
    if (asset == null || asset['job_id'] != args['job_id']) {
      return _failed('找不到相符的已完成音频。');
    }
    final stored = _json(asset['track']);
    final file = Uri.tryParse(_string(stored['url']));
    if (file?.scheme != 'file' || !await File.fromUri(file!).exists()) {
      return _failed('已生成音频不在本机。');
    }
    if (!current()) return _failed('已停止当前操作。');
    final named = _string(args['title']);
    final track = Track.fromJson({
      ...stored,
      if (named.isNotEmpty) 'title': named,
    });
    final delivered = await _saveWorkbench(() {
      _book.assets[id] = {
        ...asset,
        'track': _savedTrack(track),
        'delivered': true,
      };
      _book.lastDelivery = id;
      return {
        'ok': true,
        'result_id': id,
        'track': _trackRow(track),
        'preview': asset['preview'] == true,
        'message': '已交付可播放音频',
      };
    });
    if (delivered['ok'] == true) _showAudio(track, cards);
    return delivered;
  }

  Future<Json> _deliverProjectAsset(
    Json args,
    List<Track>? cards,
    bool Function() current,
  ) async {
    final projectId = _string(args['project_id']);
    final assetId = _string(args['asset_id']);
    final jobId = _string(args['job_id']);
    final revision = args['expected_revision'];
    if (revision is! int || revision < 1 || assetId.isEmpty || jobId.isEmpty) {
      return _failed('工程交付需要当前工程修订、已完成作业及应用后的素材编号。');
    }
    final projects = _shared.owner._studioProjects;
    final receipt = await projects.execute({
      'tool': 'get_job',
      'project_id': projectId,
      'arguments': {'job_id': jobId},
    });
    if (!current()) return _failed('已停止当前操作。');
    final job = _json(receipt['result']);
    final output = _json(job['result']);
    final sourceRevision = job['expected_revision'];
    if (receipt['ok'] != true ||
        job['state'] != 'completed' ||
        job['record_expired'] == true ||
        job['artifacts_expired'] == true ||
        job['job_id'] != jobId ||
        job['project_id'] != projectId ||
        sourceRevision is! int ||
        sourceRevision < 0 ||
        sourceRevision >= revision ||
        output['source_revision'] != sourceRevision) {
      return _failed('找不到与当前工程修订相符的已完成音频作业。');
    }
    final preview = args['preview'] == true;
    final tool = _string(job['tool']);
    final produced = _json(output['asset']);
    final export = _json(output['delivery']);
    final isDeliverable = switch (tool) {
      'render_preview' => preview && output['preview'] == true,
      'render_song' || 'normalize_master' => !preview,
      'export_deliverables' =>
        !preview &&
            export['project_id'] == projectId &&
            export['revision'] == sourceRevision &&
            export['asset_id'] == assetId,
      _ => false,
    };
    final reference = _string(produced['path']);
    final requestedReference = _string(args['artifact_id']);
    final references = (output['artifacts'] as List? ?? const [])
        .whereType<String>();
    final rate = produced['sample_rate'];
    final frames = produced['frames'];
    final channels = produced['channels'];
    if (!isDeliverable ||
        produced['id'] != assetId ||
        reference.isEmpty ||
        !reference.toLowerCase().endsWith('.wav') ||
        !references.contains(reference) ||
        (requestedReference.isNotEmpty && requestedReference != reference) ||
        rate is! int ||
        rate < 8000 ||
        rate > 384000 ||
        frames is! int ||
        frames <= 0 ||
        channels is! int ||
        channels < 1 ||
        channels > 2) {
      return _failed('所选素材不是该作业生成的可交付 WAV 音频。');
    }

    final file = await projects.artifactFile(reference);
    if (!current()) return _failed('已停止当前操作。');
    if (file == null) return _failed('本机成品文件已不可用，请重新渲染。');
    final latest = await projects.execute({
      'tool': 'read_project',
      'project_id': projectId,
    });
    if (!current()) return _failed('已停止当前操作。');
    final project = _json(_json(latest['result'])['project']);
    if (latest['ok'] != true ||
        project['id'] != projectId ||
        project['revision'] != revision) {
      return _failed('工程修订已变化，请重新读取后交付。');
    }
    final applied = _storedObjects(
      project['assets'],
    ).where((asset) => asset['id'] == assetId).firstOrNull;
    if (applied == null ||
        applied['path'] != reference ||
        applied['sample_rate'] != rate ||
        applied['frames'] != frames ||
        applied['channels'] != channels ||
        !_sameRenderMetadata(applied, produced)) {
      return _failed('该作业生成的音频尚未应用到当前工程修订。');
    }
    final id = 'studio-$projectId-$revision-$jobId-$assetId';
    final existing = _book.assets[id];
    final name = _string(args['title']);
    final priorTitle = _string(_json(existing?['track'])['title']);
    final assetTitle = _string(produced['name']);
    final track = Track(
      id: reference,
      provider: 'local',
      title: _limited(
        priorTitle.isNotEmpty
            ? priorTitle
            : name.isNotEmpty
            ? name
            : assetTitle.isNotEmpty
            ? assetTitle
            : 'Mixtape',
        120,
      ),
      url: file.uri.toString(),
      durationMs: math.max(1, (frames * 1000 / rate).round()),
    );
    final delivered = await _saveWorkbench(() {
      if (!current()) return _failed('已停止当前操作。');
      _book.assets[id] = {
        'project_id': projectId,
        'revision': revision,
        'asset_id': assetId,
        'job_id': jobId,
        'artifact_id': reference,
        'track': _savedTrack(track),
        'delivered': true,
        'preview': preview,
      };
      _book.lastDelivery = id;
      return {
        'ok': true,
        'result_id': id,
        'project_id': projectId,
        'revision': revision,
        'asset_id': assetId,
        'artifact_id': reference,
        'preview': preview,
        'track': _trackRow(track),
        'playing': false,
        'message': '已交付可播放的 Studio 音频',
      };
    });
    if (delivered['ok'] == true && current()) _showAudio(track, cards);
    return delivered;
  }

  bool _sameRenderMetadata(Json applied, Json produced) {
    final appliedMetadata = _json(applied['metadata']);
    final jobMetadata = _json(produced['metadata']);
    return ['render', 'mastering', 'file_identity'].every(
      (key) =>
          _studioCanonical(appliedMetadata[key]) ==
          _studioCanonical(jobMetadata[key]),
    );
  }

  Future<Track?> _localReplayTrack(Track track, String reference) async {
    if (reference.isNotEmpty) {
      final file = await _shared.owner._studioProjects.artifactFile(reference);
      if (file == null) return null;
      return Track.fromJson({...track.toJson(), 'url': file.uri.toString()});
    }
    final uri = track.url.startsWith('/')
        ? Uri.file(track.url)
        : Uri.tryParse(track.url);
    if (uri == null || uri.scheme != 'file') return null;
    final stat = await File.fromUri(uri).stat();
    return stat.type == FileSystemEntityType.file && stat.size > 0
        ? track
        : null;
  }

  Future<Json> _playAssetOrOrder(
    bool Function() valid, {
    String? id,
    Track? card,
  }) async {
    final book = _book;
    final replay = ++book.replayRevision;
    final navigation = app.navigationRevision;
    final selection = app.playbackSelectionRevision;
    bool current() =>
        valid() &&
        identical(book, _book) &&
        replay == book.replayRevision &&
        navigation == app.navigationRevision;
    bool stillSelected(int revision) =>
        current() &&
        !app.externalPlayback &&
        revision == app.playbackSelectionRevision;
    const stopped = {'ok': false, 'cancelled': true, 'message': '已停止当前操作。'};
    if (app.externalPlayback) return _failed('请在本机播放器中播放这条混音曲序。');
    await _shared.owner.ready;
    if (!stillSelected(selection)) return stopped;
    final asset = _book.assets[id];
    if (card != null || asset?['delivered'] == true) {
      final source = card ?? Track.fromJson(_json(asset?['track']));
      final reference = _studioFileReference(source.id)
          ? source.id
          : _string(asset?['artifact_id']);
      final track = await _localReplayTrack(source, reference);
      if (!stillSelected(selection)) return stopped;
      if (track == null) return _failed('已交付音频不在本机或文件已变化。');
      final active = card == null
          ? -1
          : app.queue.indexWhere(
              (song) => song.key == track.key && song.url == track.url,
            );
      final playback = active >= 0 ? app.jump(active) : app.play([track]);
      final started = app.playbackSelectionRevision;
      await playback;
      if (!stillSelected(started)) return stopped;
      return app.playbackError == null && app.current?.key == track.key
          ? {'ok': true, 'result_id': id, 'message': '已开始播放交付音频'}
          : _failed('交付音频无法播放。');
    }
    final draft = _book.drafts[id];
    if (draft?['published'] != true) return _failed('没有已交付的音频或已保存的曲序。');
    if (book.hasUnavailableSource(id)) return _failed('当前音源暂不可用');
    final tracks = _storedObjects(draft?['tracks']).map(Track.fromJson);
    final order = (draft?['order'] as List? ?? []).whereType<String>().toList();
    final selected = [
      for (final key in order) tracks.firstWhere((track) => track.key == key),
    ];
    if (selected.isEmpty) return _failed('曲序中没有可播放的歌曲。');
    final stored = draft?['confirmed_takes'] as List?;
    final plan = stored == null
        ? List<Json?>.filled(selected.length - 1, null)
        : stored.map((item) => item is Map ? _json(item) : null).toList();
    if (plan.length != selected.length - 1) return _failed('保存的过渡数与曲序不匹配。');
    final playback = app.studio({
      'command': 'play_mixtape',
      'playbackCurrent': current,
      'tracks': selected.map((track) => track.toJson()).toList(),
      'takes': plan,
      'allowUnmixed': draft?['allow_unmixed'] == true || stored == null,
      'allowTrimIntro': draft?['allow_trim_intro'] == true,
      'allowTrimOutro': draft?['allow_trim_outro'] == true,
    });
    final started = app.playbackSelectionRevision;
    final player = await playback;
    if (!stillSelected(started)) return stopped;
    if (player['ok'] != true || app.playbackError != null) {
      final detail = _string(player['message']);
      return _failed(detail.isNotEmpty ? detail : '当前无法按已发布的过渡播放 Mixtape。');
    }
    _book.playingMix = id;
    return {
      'ok': true,
      'result_id': id,
      'mode': draft?['status'],
      'mixed_count': player['mixed_count'],
      'unmixed_count': player['unmixed_count'],
      if (player['staged_take_count'] case final int staged)
        'staged_take_count': staged,
      'message': '已开始播放发布的 Mixtape',
    };
  }

  void _showAudio(Track track, List<Track>? cards) {
    _remember([track]);
    if (cards != null && !cards.any((item) => item.key == track.key)) {
      cards.add(track);
    }
  }
}

String _localId(String prefix) =>
    '$prefix-${DateTime.now().microsecondsSinceEpoch}';
