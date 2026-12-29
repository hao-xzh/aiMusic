part of '../assistant.dart';

const _studioArchiveByteLimit = 4 * 1024 * 1024 * 1024;
const _studioArchiveEntries = 10000;
const _studioProjectArchiveTools = {
  'render_song',
  'render_preview',
  'freeze_track',
  'archive_project',
  'restore_project',
  'export_deliverables',
};

bool _retireStudioJobs(Json jobs, DateTime now) {
  const terminal = {'completed', 'failed', 'cancelled'};
  final protected = <String>{};
  void reference(Object? value) {
    if (value is String && jobs.containsKey(value)) {
      protected.add(value);
    } else if (value is Json) {
      value.values.forEach(reference);
    } else if (value is List) {
      value.forEach(reference);
    }
  }

  final rows = jobs.values.cast<Json>().toList();
  for (final row in rows) {
    if (terminal.contains(row['state']) || row['record_expired'] == true) {
      continue;
    }
    reference(row['arguments']);
    reference(row['project_snapshot']);
    reference(row['result']);
  }
  var changed = false;
  for (final row in rows) {
    final state = row['state'];
    final when = DateTime.tryParse(_string(row['updated_at']));
    if (!terminal.contains(state) ||
        protected.contains(row['job_id']) ||
        when == null ||
        now.difference(when) < const Duration(hours: 24)) {
      continue;
    }
    final snapshot = _json(row['project_snapshot']);
    final originalPaths = (snapshot['assets'] as List? ?? const [])
        .whereType<Json>()
        .map((asset) => asset['path'])
        .whereType<String>()
        .toSet();
    row.addAll({
      'state': 'record_expired',
      'record_expired': true,
      'terminal_state': state,
      'retry_allowed': false,
      'apply_allowed': false,
      'result_available': false,
      'retired_at': now.toIso8601String(),
      'source_paths': originalPaths.toList(),
      'message': '作业工作记录已按 24 小时规则回收，工程和本地音频仍可通过已登记引用访问。',
    });
    row.remove('arguments');
    row.remove('project_snapshot');
    row['result'] = null;
    row['error'] = null;
    changed = true;
  }
  return changed;
}

extension _StudioProjectRenderWork on _StudioProjects {
  Future<Json> _projectOutput(
    Json data,
    Json project,
    Json args,
    String tool,
    String request,
  ) async {
    final root = await (await _mediaRoot('renders')).create(recursive: true);
    final work = await root.createTemp('.project-job-');
    final cancellation = File('${work.path}/.cancel');
    _workCancellation[request] = cancellation;
    try {
      final run = _running;
      if (run == null ||
          (await _locked(
                () async => _job(await _load(run.$1), run.$2),
              ))['cancel_requested'] ==
              true) {
        throw _StudioProjectJobs._cancelled;
      }
      if (tool == 'archive_project') {
        return await _archiveProject(data, project, root, work, cancellation);
      }
      if (tool == 'restore_project') {
        return await _restoreProject(
          data,
          project,
          args,
          root,
          work,
          cancellation,
        );
      }
      if (tool == 'export_deliverables') {
        return await _exportProject(
          data,
          project,
          args,
          root,
          work,
          cancellation,
          request,
        );
      }
      if (tool == 'freeze_track') {
        final id = _studioText(args['track_id'], 'track_id');
        final target = _studioEntity(project['tracks'] as List, id, 'track');
        if (target['locked'] == true) {
          throw const _StudioIssue('track_locked', '请先解除音轨锁定。');
        }
        if (_studioBool(args['unfreeze'] ?? false, 'unfreeze')) {
          return _proposed([_freezeOperation(id, null)]);
        }
        if (target['mute'] == true) {
          throw const _StudioIssue('freeze_track_inaudible', '音轨已静音。');
        }
        return await _renderProject(
          data,
          project,
          {
            ...args,
            'track_ids': [id],
            'start_tick': 0,
            'include_stems': false,
          },
          root,
          work,
          cancellation,
          request,
          freeze: id,
        );
      }
      final result = await _renderProject(
        data,
        project,
        args,
        root,
        work,
        cancellation,
        request,
      );
      if (tool == 'render_preview') result['preview'] = true;
      return result;
    } finally {
      _workCancellation.remove(request);
      if (await work.exists()) await work.delete(recursive: true);
    }
  }

  Future<Json> _renderProject(
    Json data,
    Json project,
    Json args,
    Directory root,
    Directory work,
    File cancellation,
    String request, {
    String? freeze,
  }) async {
    final layout = _StudioRenderLayout(project, args);
    final active = layout.active;
    final assets = _studioIndex(project['assets'], 'assets');
    final prepared = <(String, _LegacyImport?), String>{};
    final converted = <String, ({String path, int frames})>{};
    final tracks = <Json>[];
    final stemIds = <String>[];
    for (final id in layout.order) {
      _checkProjectCancellation(cancellation);
      final track = layout.tracks[id]!;
      final inMix = active.contains(id);
      final detector = layout.detectors.contains(id);
      if ((!inMix && !detector) || track['mute'] == true) continue;
      if (track['kind'] == 'midi') {
        throw const _StudioIssue(
          'original_production_removed',
          '请先静音或移除遗留 MIDI 轨道，再渲染已有录音。',
        );
      }
      final context = layout.context(id);
      final cache = _json(track['freeze']);
      final cachedAsset = assets[cache['asset_id']];
      File? frozen;
      File? detectorFrozen;
      final shareDetector = inMix && detector && layout.sameDetectorInputs(id);
      if (cachedAsset != null && id != freeze) {
        final signature = _freezeSignature(project, id);
        final valid =
            _studioCanonical(signature) ==
                _studioCanonical(cache['signature']) &&
            cachedAsset['frames'] == layout.frames &&
            cachedAsset['channels'] == layout.channels &&
            cachedAsset['sample_rate'] == layout.rate;
        final saved = _studioCanonical(cache['render_context']);
        final mixMatch = inMix && _studioCanonical(context) == saved;
        final detectorMatch =
            detector &&
            _studioCanonical(layout.context(id, full: true)) == saved;
        if (valid && (mixMatch || detectorMatch)) {
          var present = true;
          for (final asset in _studioRows(signature['assets'], 'assets')) {
            present &=
                await _lookupFile(data, _studioRelative(asset['path'])) != null;
          }
          if (present) {
            final wave = await _lookupFile(
              data,
              _studioRelative(cachedAsset['path']),
            );
            if (mixMatch) frozen = wave;
            if (detectorMatch) detectorFrozen = wave;
          }
        }
      }
      final clips = <Json>[];
      if ((inMix && frozen == null) || (detector && detectorFrozen == null)) {
        for (final clip in _studioRows(track['clips'], 'clips')) {
          _checkProjectCancellation(cancellation);
          final tick = _studioInt(clip['start_tick'], 'start_tick');
          final first = layout.tempo.frame(tick);
          final end = math.min(
            layout.contentEnd,
            layout.tempo.frame(
              tick + _studioInt(clip['length_ticks'], 'length_ticks', 1),
            ),
          );
          if (end <= first) continue;
          final asset = assets[clip['asset_id']]!;
          final ref = _studioRelative(asset['path']);
          final legacy = _legacyImport(data, asset);
          final sourceKey = (ref, legacy);
          var source = prepared[sourceKey];
          if (source == null) {
            final file = await _lookupFile(data, ref);
            if (file == null) {
              throw const _StudioIssue('artifact_not_found', '工程音频素材已不可用。');
            }
            source = file.path;
            if (!source.toLowerCase().endsWith('.wav')) {
              final pcm = await _engine('edit_audio_clips', {
                'input': source,
                'request_id': request,
                'mode': 'trim',
                'legacy_import': ?legacy,
              });
              source = (await _stageProjectWave(pcm, root, work)).path;
            }
            prepared[sourceKey] = source;
          }
          var offset = _studioInt(
            clip['source_start_frame'],
            'source_start_frame',
          );
          var count = _studioInt(
            clip['source_frame_count'],
            'source_frame_count',
            1,
          );
          final speed = _projectRange(
            clip['playback_rate'],
            'playback_rate',
            .25,
            4,
          );
          final pitch = _projectRange(
            clip['pitch_semitones'],
            'pitch_semitones',
            -24,
            24,
          );
          final reverse = clip['reverse'] == true;
          if (speed != 1 || pitch != 0) {
            final preserve = _studioBool(
              clip['preserve_formants'] ?? true,
              'preserve_formants',
            );
            final key = _studioCanonical([
              ref,
              if (legacy != null) [legacy.frames, legacy.rate, legacy.channels],
              offset,
              count,
              speed,
              pitch,
              preserve,
            ]);
            var warp = converted[key];
            if (warp == null) {
              final pcm = await _engine('stretch_pitch', {
                'input': source,
                'start_frame': offset,
                'frame_count': count,
                'speed': speed,
                'pitch_semitones': pitch,
                'preserve_formants': preserve,
                'request_id': request,
              });
              final file = await _stageProjectWave(pcm, root, work);
              warp = (
                path: file.path,
                frames: _studioInt(pcm['frames'], 'frames', 1),
              );
              converted[key] = warp;
            }
            source = warp.path;
            offset = 0;
            count = warp.frames;
          }
          clips.add({
            ...clip,
            'path': source,
            'first': first,
            'end': end,
            'source_start_frame': offset,
            'source_frame_count': count,
            'source_rate': asset['sample_rate'],
            'source_channels': asset['channels'],
            'reverse': reverse,
          });
        }
      }
      if (layout.stems &&
          freeze == null &&
          inMix &&
          (layout.requested?.contains(id) ?? true)) {
        stemIds.add(id);
      }
      tracks.add({
        ...track,
        'routes': layout.routes[id],
        'clips': clips,
        'frozen_input': frozen?.path,
        'detector_frozen_input': detectorFrozen?.path,
        'in_mix': inMix,
        'is_detector': detector,
        'share_detector': shareDetector,
      });
    }
    if (!tracks.any(
      (track) =>
          track['in_mix'] == true &&
          ((track['clips'] as List).isNotEmpty ||
              track['frozen_input'] != null),
    )) {
      throw const _StudioIssue('empty_project', '所选范围没有可渲染的音频。');
    }
    final bytes = (layout.frames - layout.first) * layout.channels * 4;
    if ((bytes + 44) * (stemIds.length + 1) > _studioArchiveByteLimit ||
        layout.frames * layout.channels * 4 > 0xffffffff - 36) {
      throw const _StudioIssue(
        'job_artifact_budget',
        '输出超过单次作业容量，请缩短范围或选更少分轨。',
      );
    }
    final mix = File('${work.path}/${_studioId()}.wav');
    final stemFiles = {
      for (final id in stemIds) id: '${work.path}/${_studioId()}.wav',
    };
    final result = await _runProjectMix({
      'rate': layout.rate,
      'channels': layout.channels,
      'first': layout.first,
      'frames': layout.frames,
      'tempo_map': project['tempo_map'],
      'tracks': tracks,
      'mix': mix.path,
      'stems': stemFiles,
      'freeze': freeze,
      'cancel': cancellation.path,
    });
    _checkProjectCancellation(cancellation);
    final name = freeze == null
        ? '${project['name']} r${project['revision']}'
        : '${layout.tracks[freeze]!['name']} · 冻结';
    final metadata = {
      'project_id': project['id'],
      'revision': project['revision'],
      'start_tick': layout.startTick,
      'end_tick': layout.endTick,
      'tail_seconds': layout.tail,
      'track_ids': layout.requested?.toList(),
    };
    final format = {
      'sample_rate': layout.rate,
      'channels': layout.channels,
      'frames': layout.frames - layout.first,
    };
    final mixRef = await _publishProjectFile(data, mix, root);
    final asset = _outputAsset(
      format,
      mixRef,
      name,
      metadata: {'render': metadata},
    );
    final ops = <Json>[
      {'type': 'register_asset', 'asset': asset},
    ];
    if (freeze != null) {
      ops.add(
        _freezeOperation(freeze, {
          'asset_id': asset['id'],
          'signature': _freezeSignature(project, freeze),
          'render_context': layout.context(freeze),
        }),
      );
    }
    final outputs = [_outputRow(asset)];
    final stems = <Json>[];
    for (final raw in stemFiles.entries) {
      final ref = await _publishProjectFile(data, File(raw.value), root);
      final stem = _outputAsset(
        format,
        ref,
        _studioText(layout.tracks[raw.key]!['name'], 'track.name'),
      );
      outputs.add(_outputRow(stem));
      stems.add({
        'track_id': raw.key,
        'name': stem['name'],
        'path': ref,
        'start_frame': layout.first,
        'frames': stem['frames'],
      });
    }
    final peak = result['sample_peak'] as double;
    return _proposed(
      ops,
      outputs: outputs,
      payload: {
        'asset': asset,
        'stems': stems,
        'sample_peak': peak,
        'render_contexts': {
          for (final track in tracks.where((track) => track['in_mix'] == true))
            track['id'] as String: layout.context(track['id'] as String),
        },
        'effect_diagnostics': result['effect_diagnostics'],
        'warnings': [
          if (peak > 1)
            {
              'code': 'floating_master_above_full_scale',
              'sample_peak': peak,
              'reason': '浮点音频保留超过满刻度的峰值。',
            },
        ],
      },
    );
  }

  Future<File> _stageProjectWave(
    Json receipt,
    Directory root,
    Directory work,
  ) async {
    final file = File(_studioText(receipt['path'], 'path'));
    final expected = await root.resolveSymbolicLinks();
    final actual = await file.resolveSymbolicLinks();
    if (!actual.startsWith('$expected${Platform.pathSeparator}') ||
        !actual.toLowerCase().endsWith('.wav')) {
      throw const _StudioIssue('invalid_artifact_path', '音频中间文件的位置无效。');
    }
    return file.rename('${work.path}/${_studioId()}.wav');
  }

  Future<String> _publishProjectFile(
    Json data,
    File source,
    Directory root,
  ) async {
    final extension = source.path.split('.').last;
    final destination = await source.rename(
      '${root.path}/${_studioId()}.$extension',
    );
    try {
      return await _registerFile(data, destination, rendered: true);
    } catch (_) {
      if (await destination.exists()) await destination.delete();
      rethrow;
    }
  }

  Json _freezeOperation(String id, Object? freeze) => {
    'type': 'update_track',
    'track_id': id,
    'changes': {'freeze': freeze},
  };

  Json _freezeSignature(Json project, String id) {
    final all = _studioRows(
      project['tracks'],
      'tracks',
    ).map((row) => Json.of(row)..remove('freeze')).toList();
    final referenced = <String>{};
    void scan(Object? value) {
      if (value is Json) {
        if (value['asset_id'] case final String asset) referenced.add(asset);
        value.values.forEach(scan);
      } else if (value is List) {
        value.forEach(scan);
      }
    }

    all.forEach(scan);
    return {
      'track': all.firstWhere((track) => track['id'] == id),
      'effect_renderer_version': 1,
      'dependency_tracks': all.where((track) => track['id'] != id).toList(),
      'tempo_map': project['tempo_map'],
      'sample_rate': project['sample_rate'],
      'channels': project['channels'],
      'assets': _studioRows(
        project['assets'],
        'assets',
      ).where((asset) => referenced.contains(asset['id'])).toList(),
    };
  }
}

double _projectRange(Object? value, String field, double low, double high) {
  final number = _studioNumber(value, field).toDouble();
  if (number < low || number > high) _studioInvalid(field, '必须为范围内的数值');
  return number;
}

void _checkProjectCancellation(File file) {
  if (file.existsSync()) throw _StudioProjectJobs._cancelled;
}

class _StudioRenderTempo {
  _StudioRenderTempo(List<Json> points, int rate) {
    var cursor = 0.0;
    for (final point in points) {
      final tick = _studioInt(point['tick'], 'tick');
      if (_points.isNotEmpty) {
        final prior = _points.last;
        cursor = prior.frames + (tick - prior.tick) * prior.ratio;
      }
      _points.add((
        tick: tick,
        frames: cursor,
        ratio: rate / (_studioNumber(point['bpm'], 'bpm') * 16),
      ));
    }
  }
  final _points = <({int tick, double frames, double ratio})>[];
  int frame(int tick) {
    final point = _points.lastWhere((point) => point.tick <= tick);
    final frames = point.frames + (tick - point.tick) * point.ratio;
    if (!frames.isFinite || frames > 0x7fffffff) {
      _studioInvalid('time', '时间超过项目 WAV 容量');
    }
    return frames.round();
  }
}

class _StudioRenderLayout {
  _StudioRenderLayout(Json project, Json args) {
    rate = _studioInt(project['sample_rate'], 'sample_rate', 8000, 384000);
    channels = _studioInt(project['channels'], 'channels', 1, 2);
    tracks = _studioIndex(project['tracks'], 'tracks');
    if (tracks.isEmpty || tracks.length > 64) {
      throw const _StudioIssue('track_budget_exceeded', '请选择包含 1–64 条音轨的工程。');
    }
    tempo = _StudioRenderTempo(
      _studioRows(project['tempo_map'], 'tempo_map'),
      rate,
    );
    var last = 0;
    for (final track in tracks.values) {
      for (final row in [
        ..._studioRows(track['clips'], 'clips'),
        ..._studioRows(track['notes'], 'notes'),
      ]) {
        last = math.max(
          last,
          (row['start_tick'] as int) + (row['length_ticks'] as int),
        );
      }
    }
    for (final row in _studioRows(project['sections'], 'sections')) {
      last = math.max(
        last,
        (row['start_tick'] as int) + (row['length_ticks'] as int? ?? 0),
      );
    }
    startTick = _studioInt(
      args['start_tick'] ?? 0,
      'start_tick',
      0,
      _studioMaxInt - 1,
    );
    endTick = _studioInt(args['end_tick'] ?? last, 'end_tick', startTick + 1);
    tail = _projectRange(args['tail_seconds'] ?? 2, 'tail_seconds', 0, 30);
    first = tempo.frame(startTick);
    contentEnd = tempo.frame(endTick);
    if (contentEnd <= first) {
      throw const _StudioIssue('invalid_render_range', '渲染范围必须跨越至少一帧。');
    }
    frames = contentEnd + (tail * rate).round();
    stems = _studioBool(args['include_stems'] ?? false, 'include_stems');
    if (args['track_ids'] != null) {
      requested = _studioList(
        args['track_ids'],
        'track_ids',
      ).map((id) => _studioText(id, 'track_id')).toSet();
      if (requested!.isEmpty || !tracks.keys.toSet().containsAll(requested!)) {
        throw const _StudioIssue('invalid_track_selection', '选定音轨为空或包含不存在的音轨。');
      }
    }
    for (final entry in tracks.entries) {
      final track = entry.value;
      routes[entry.key] = [
        {'id': track['output'], 'gain': 1.0},
        for (final send in _studioRows(track['sends'], 'sends'))
          {
            'id': send['target_track_id'],
            'gain': _projectAmp(
              _projectRange(send['gain_db'], 'gain_db', -120, 24),
            ),
          },
      ];
    }
    final audioEdges = routes.map(
      (id, rows) => MapEntry(
        id,
        rows
            .map((row) => row['id'] as String)
            .where((target) => target != 'master')
            .toSet(),
      ),
    );
    final edges = audioEdges.map((id, targets) => MapEntry(id, {...targets}));
    for (final entry in tracks.entries) {
      final inputs = sidechains.putIfAbsent(entry.key, () => <String>{});
      for (final effect in _studioRows(
        entry.value['fx'],
        'fx',
      ).where((fx) => fx['kind'] == 'sidechain_compressor')) {
        final source = _studioText(
          effect['sidechain_track_id'],
          'sidechain_track_id',
        );
        if (source == entry.key || !tracks.containsKey(source)) {
          throw const _StudioIssue(
            'invalid_sidechain_source',
            '侧链压缩必须引用另一条现有音轨。',
          );
        }
        edges[source]!.add(entry.key);
        if (effect['bypass'] != true) inputs.add(source);
      }
    }
    final indegree = {for (final id in tracks.keys) id: 0};
    for (final row in edges.values) {
      for (final id in row) {
        indegree[id] = indegree[id]! + 1;
      }
    }
    order.addAll(indegree.entries.where((e) => e.value == 0).map((e) => e.key));
    for (var index = 0; index < order.length; index++) {
      for (final target in edges[order[index]]!) {
        final degree = indegree[target]! - 1;
        indegree[target] = degree;
        if (degree == 0) order.add(target);
      }
    }
    if (order.length != tracks.length) {
      throw const _StudioIssue('routing_cycle', '音频路由形成循环。');
    }
    final solo = {...?requested};
    if (requested == null) {
      solo.addAll(
        tracks.entries.where((e) => e.value['solo'] == true).map((e) => e.key),
      );
    }
    if (solo.isEmpty) {
      active.addAll(tracks.keys);
    } else {
      active.addAll(solo);
      bool changed;
      do {
        final count = active.length + solo.length;
        for (final row in audioEdges.entries) {
          if (active.contains(row.key)) active.addAll(row.value);
          if (row.value.any(solo.contains)) {
            solo.add(row.key);
            active.add(row.key);
          }
        }
        changed = count != active.length + solo.length;
      } while (changed);
    }
    for (final id in order.reversed) {
      if (tracks[id]!['mute'] == true) continue;
      if (active.contains(id) || detectors.contains(id)) {
        detectors.addAll(sidechains[id]!);
      }
      if (detectors.contains(id)) {
        detectors.addAll(
          audioEdges.entries
              .where((edge) => edge.value.contains(id))
              .map((edge) => edge.key),
        );
      }
    }
  }

  late final int rate, channels, startTick, endTick, first, contentEnd, frames;
  late final double tail;
  late final bool stems;
  late final _StudioRenderTempo tempo;
  late final Map<String, Json> tracks;
  Set<String>? requested;
  final active = <String>{};
  final detectors = <String>{};
  final sidechains = <String, Set<String>>{};
  final routes = <String, List<Json>>{};
  final order = <String>[];

  Set<String> _upstream(String id) {
    final ancestors = {id};
    for (final source in order.reversed) {
      if (routes[source]!.any((row) => ancestors.contains(row['id']))) {
        ancestors.add(source);
      }
    }
    return ancestors;
  }

  bool sameDetectorInputs(String id) => active.containsAll(_upstream(id));

  Json context(String id, {bool full = false}) {
    final ancestors = _upstream(id);
    return {
      'frames': frames,
      'content_end': contentEnd,
      'active_inputs':
          (full ? ancestors : ancestors.intersection(active)).toList()..sort(),
    };
  }
}

double _projectAmp(double db) => math.pow(10, db / 20).toDouble();

double _projectPan(double pan, int channel) =>
    (channel == 0 && pan > 0 || channel == 1 && pan < 0)
    ? math.cos(pan * math.pi / 2)
    : 1.0;

Future<Json> _runProjectMix(Json plan) =>
    Isolate.run(() => _mixStudioProject(plan));

Json _mixStudioProject(Json plan) {
  final rate = plan['rate'] as int, channels = plan['channels'] as int;
  final first = plan['first'] as int, frames = plan['frames'] as int;
  final cancel = File(plan['cancel'] as String);
  final tempo = _StudioRenderTempo(
    _studioRows(plan['tempo_map'], 'tempo_map'),
    rate,
  );
  final rows = _studioRows(plan['tracks'], 'tracks');
  final staged = rows.any(
    (row) =>
        row['is_detector'] == true ||
        _studioRows(
          row['fx'],
          'fx',
        ).any((fx) => fx['bypass'] != true && fx['kind'] == 'limiter'),
  );
  if (staged) return _StagedProjectMix(plan, rows, tempo).render();
  final tracks = rows
      .map((row) => _ProjectRenderTrack(row, tempo, rate, channels))
      .toList();
  final inputs = <String, _ProjectWave>{};
  final outputs = <String, RandomAccessFile>{};
  var peak = 0.0;

  _ProjectWave open(String path) {
    final previous = inputs.remove(path);
    if (previous != null) {
      inputs[path] = previous;
      return previous;
    }
    if (inputs.length >= 24) inputs.remove(inputs.keys.first)!.file.closeSync();
    return inputs[path] = _ProjectWave.open(path);
  }

  try {
    final destinations = {
      'master': plan['mix'] as String,
      ..._studioObject(plan['stems'], 'stems').cast<String, String>(),
    };
    for (final entry in destinations.entries) {
      final output = File(entry.value).openSync(mode: FileMode.writeOnly);
      outputs[entry.key] = output;
      output.writeFromSync(_projectWaveHeader(rate, channels, frames - first));
    }
    const block = 2048;
    // Process from the project start so tails, fades and envelopes are continuous
    // at the beginning of a preview. Only the selected range is written.
    for (var at = 0; at < frames; at += block) {
      _checkProjectCancellation(cancel);
      final count = math.min(block, frames - at);
      final bus = <String, Float64List>{};
      Float64List buffer(String id) =>
          bus.putIfAbsent(id, () => Float64List(count * channels));
      for (final track in tracks) {
        final target = buffer(track.id);
        final frozen = track.frozen;
        if (frozen != null) {
          final source = open(frozen);
          if (source.frames != frames ||
              source.channels != channels ||
              source.rate != rate) {
            throw const _StudioIssue(
              'invalid_freeze_format',
              '冻结文件与工程渲染范围不一致。',
            );
          }
          target.setAll(0, source.read(at, count));
        } else {
          for (final clip in track.clips) {
            if (clip['first'] as int >= at + count ||
                clip['end'] as int <= at) {
              continue;
            }
            _mixProjectClip(
              open(clip['path'] as String),
              clip,
              target,
              at,
              count,
              rate,
              channels,
            );
          }
          track.process(target, at, count, channels);
        }
        if (outputs[track.id] case final RandomAccessFile stem
            when at + count > first) {
          _writeProjectSamples(
            stem,
            target,
            math.max(0, first - at) * channels,
          );
        }
        for (final route in track.routes) {
          final dest = buffer(route['id'] as String),
              gain = route['gain'] as double;
          for (var sample = 0; sample < target.length; sample++) {
            dest[sample] += target[sample] * gain;
          }
        }
      }
      if (at + count > first) {
        final mixed = buffer(plan['freeze'] as String? ?? 'master');
        final skip = math.max(0, first - at) * channels;
        for (var index = skip; index < mixed.length; index++) {
          peak = math.max(peak, mixed[index].abs());
        }
        _writeProjectSamples(outputs['master']!, mixed, skip);
      }
    }
    if (plan['freeze'] != null &&
        tracks.every((track) => track.id != plan['freeze'])) {
      throw const _StudioIssue('freeze_track_inaudible', '所选音轨不可冻结。');
    }
    return {
      'sample_peak': peak,
      'effect_diagnostics': {
        for (final track in tracks) track.id: track.diagnostics,
      },
    };
  } finally {
    for (final reader in inputs.values) {
      reader.file.closeSync();
    }
    for (final writer in outputs.values) {
      writer.closeSync();
    }
  }
}

void _writeProjectSamples(RandomAccessFile file, Float64List data, int skip) {
  final bytes = ByteData((data.length - skip) * 4);
  for (var i = skip; i < data.length; i++) {
    final value = data[i];
    if (!value.isFinite || value.abs() > 3.4028234e38) {
      throw const _StudioIssue('invalid_audio_samples', '混音包含不可表示的采样值。');
    }
    bytes.setFloat32((i - skip) * 4, value, Endian.little);
  }
  file.writeFromSync(bytes.buffer.asUint8List());
}

/// Lookahead and unsoloed sidechains need stable track signals. Cache each
/// variant once, then split its effect chain only before a lookahead limiter.
class _StagedProjectMix {
  _StagedProjectMix(this.plan, this.rows, this.tempo)
    : rate = plan['rate'] as int,
      channels = plan['channels'] as int,
      first = plan['first'] as int,
      frames = plan['frames'] as int,
      work = File(plan['mix'] as String).parent,
      cancel = File(plan['cancel'] as String);

  final Json plan;
  final List<Json> rows;
  final _StudioRenderTempo tempo;
  final int rate, channels, first, frames;
  final Directory work;
  final File cancel;
  final _main = <String, String>{}, _detectors = <String, String>{};
  final _readers = <String, _ProjectWave>{};
  final _diagnostics = <String, Json>{};
  static const _block = 2048;

  Json render() {
    try {
      for (final row in rows) {
        _checkProjectCancellation(cancel);
        final id = row['id'] as String;
        final inMix = row['in_mix'] == true,
            detector = row['is_detector'] == true;
        if (inMix) _main[id] = _track(row, detector: false);
        if (detector) {
          _detectors[id] = row['share_detector'] == true
              ? _main[id]!
              : _track(row, detector: true);
        }
      }
      final freeze = plan['freeze'] as String?;
      final List<String> paths;
      if (freeze != null) {
        final frozen = _main[freeze];
        if (frozen == null) {
          throw const _StudioIssue('freeze_track_inaudible', '所选音轨不可冻结。');
        }
        paths = [frozen];
      } else {
        paths = [
          for (final row in rows)
            if (row['in_mix'] == true && row['output'] == 'master')
              _main[row['id']]!,
        ];
      }
      final peak = _export(plan['mix'] as String, paths);
      for (final stem in _studioObject(plan['stems'], 'stems').entries) {
        _export(stem.value as String, [_main[stem.key]!]);
      }
      return {'sample_peak': peak, 'effect_diagnostics': _diagnostics};
    } finally {
      for (final reader in _readers.values) {
        reader.file.closeSync();
      }
    }
  }

  String _track(Json row, {required bool detector}) {
    final upstream = detector ? _detectors : _main;
    final frozen = row[detector ? 'detector_frozen_input' : 'frozen_input'];
    final renderRow = {...row, 'frozen_input': frozen};
    final track = _ProjectRenderTrack(renderRow, tempo, rate, channels);
    _diagnostics[detector ? '${track.id}:sidechain' : track.id] =
        track.diagnostics;
    if (frozen is String) {
      final source = _open(frozen);
      if (source.frames != frames ||
          source.channels != channels ||
          source.rate != rate) {
        throw const _StudioIssue('invalid_freeze_format', '冻结文件与工程渲染范围不一致。');
      }
      return frozen;
    }
    final sources = <(String, double)>[];
    for (final input in rows) {
      final path = upstream[input['id']];
      if (path == null) continue;
      var gain = 0.0;
      for (final route in _studioRows(input['routes'], 'routes')) {
        if (route['id'] == track.id) gain += route['gain'] as double;
      }
      if (gain > 0) sources.add((path, gain));
    }
    final groups = <List<_ProjectEffect>>[[]];
    for (final effect in track.effects) {
      if (effect.hasLookahead) groups.add([]);
      groups.last.add(effect);
    }
    String? previous;
    for (final (index, group) in groups.indexed) {
      final destination = '${work.path}/${_studioId()}.wav';
      final output = File(destination).openSync(mode: FileMode.writeOnly);
      final last = index + 1 == groups.length;
      final lookahead = group.isNotEmpty && group.first.hasLookahead
          ? (rate * .02).round()
          : 0;
      try {
        output.writeFromSync(_projectWaveHeader(rate, channels, frames));
        for (var at = 0; at < frames; at += _block) {
          _checkProjectCancellation(cancel);
          final count = math.min(_block, frames - at);
          final read = math.min(count + lookahead, frames - at);
          final samples = previous == null
              ? _raw(sources, track.clips, at, read)
              : _open(previous).read(at, read);
          final signals = <String, Float64List>{};
          for (final effect in group) {
            final path = _detectors[effect.detectorId];
            final signal = path == null
                ? null
                : signals.putIfAbsent(path, () => _open(path).read(at, count));
            effect.process(samples, at, count, signal);
          }
          if (last) track.fader(samples, at, count, channels);
          _writeProjectSamples(
            output,
            Float64List.sublistView(samples, 0, count * channels),
            0,
          );
        }
      } finally {
        output.closeSync();
      }
      if (previous != null) {
        _readers.remove(previous)?.file.closeSync();
        File(previous).deleteSync();
      }
      previous = destination;
    }
    return previous!;
  }

  Float64List _raw(
    List<(String, double)> sources,
    List<Json> clips,
    int at,
    int count,
  ) {
    final output = Float64List(count * channels);
    for (final (source, gain) in sources) {
      final samples = _open(source).read(at, count);
      for (var i = 0; i < output.length; i++) {
        output[i] += samples[i] * gain;
      }
    }
    for (final clip in clips) {
      if ((clip['first'] as int) >= at + count || (clip['end'] as int) <= at) {
        continue;
      }
      _mixProjectClip(
        _open(clip['path'] as String),
        clip,
        output,
        at,
        count,
        rate,
        channels,
      );
    }
    return output;
  }

  double _export(String outputPath, List<String> sourcePaths) {
    final output = File(outputPath).openSync(mode: FileMode.writeOnly);
    var peak = 0.0;
    try {
      output.writeFromSync(_projectWaveHeader(rate, channels, frames - first));
      final sources = sourcePaths.map((path) => (path, 1.0)).toList();
      for (var at = first; at < frames; at += _block) {
        _checkProjectCancellation(cancel);
        final samples = _raw(
          sources,
          const [],
          at,
          math.min(_block, frames - at),
        );
        for (final sample in samples) {
          peak = math.max(peak, sample.abs());
        }
        _writeProjectSamples(output, samples, 0);
      }
    } finally {
      output.closeSync();
    }
    return peak;
  }

  _ProjectWave _open(String path) {
    final hit = _readers.remove(path);
    if (hit != null) return _readers[path] = hit;
    if (_readers.length >= 72) {
      _readers.remove(_readers.keys.first)!.file.closeSync();
    }
    return _readers[path] = _ProjectWave.open(path);
  }
}

Uint8List _projectWaveHeader(int rate, int channels, int frames) {
  final size = frames * channels * 4;
  return (ByteData(44)
        ..setUint32(0, 0x52494646)
        ..setUint32(4, size + 36, Endian.little)
        ..setUint32(8, 0x57415645)
        ..setUint32(12, 0x666d7420)
        ..setUint32(16, 16, Endian.little)
        ..setUint16(20, 3, Endian.little)
        ..setUint16(22, channels, Endian.little)
        ..setUint32(24, rate, Endian.little)
        ..setUint32(28, rate * channels * 4, Endian.little)
        ..setUint16(32, channels * 4, Endian.little)
        ..setUint16(34, 32, Endian.little)
        ..setUint32(36, 0x64617461)
        ..setUint32(40, size, Endian.little))
      .buffer
      .asUint8List();
}

class _ProjectWave {
  _ProjectWave(
    this.file,
    this.rate,
    this.channels,
    this.bits,
    this.format,
    this.offset,
    this.frames,
  );
  final RandomAccessFile file;
  final int rate, channels, bits, format, offset, frames;

  static _ProjectWave open(String path) {
    final file = File(path).openSync();
    try {
      final header = ByteData.sublistView(file.readSync(12));
      if (header.lengthInBytes < 12 ||
          header.getUint32(0) != 0x52494646 ||
          header.getUint32(8) != 0x57415645) {
        throw const _StudioIssue('invalid_wave', '素材必须是可读取的 RIFF/WAV。');
      }
      var rate = 0, channels = 0, bits = 0, format = 0, alignment = 0;
      final bytes = file.lengthSync();
      for (var offset = 12; offset + 8 <= bytes;) {
        file.setPositionSync(offset);
        final head = ByteData.sublistView(file.readSync(8));
        final id = head.getUint32(0), length = head.getUint32(4, Endian.little);
        final start = offset + 8;
        if (start + length > bytes) break;
        if (id == 0x666d7420 && length >= 16) {
          final info = ByteData.sublistView(
            file.readSync(math.min(length, 40)),
          );
          format = info.getUint16(0, Endian.little);
          channels = info.getUint16(2, Endian.little);
          rate = info.getUint32(4, Endian.little);
          alignment = info.getUint16(12, Endian.little);
          bits = info.getUint16(14, Endian.little);
          if (format == 0xfffe && info.lengthInBytes >= 40) {
            format = info.getUint16(24, Endian.little);
          }
        } else if (id == 0x64617461 && length > 0) {
          if (rate < 1 ||
              rate > 384000 ||
              channels < 1 ||
              channels > 2 ||
              alignment != channels * (bits ~/ 8) ||
              !((format == 1 && const {8, 16, 24, 32}.contains(bits)) ||
                  (format == 3 && bits == 32)) ||
              length % alignment != 0) {
            break;
          }
          return _ProjectWave(
            file,
            rate,
            channels,
            bits,
            format,
            start,
            length ~/ alignment,
          );
        }
        offset = start + length + (length & 1);
      }
      throw const _StudioIssue('invalid_wave', 'WAV 格式、声道或有效帧数不受支持。');
    } catch (_) {
      file.closeSync();
      rethrow;
    }
  }

  Float64List read(int first, int count) {
    if (first < 0 || count < 0 || first + count > frames) {
      throw const _StudioIssue('asset_format_changed', '音频素材帧数与登记信息不一致。');
    }
    final width = bits ~/ 8;
    file.setPositionSync(offset + first * channels * width);
    final data = ByteData.sublistView(file.readSync(count * channels * width));
    final result = Float64List(count * channels);
    for (var i = 0; i < result.length; i++) {
      final byte = i * width;
      final value = format == 3
          ? data.getFloat32(byte, Endian.little)
          : switch (bits) {
              8 => (data.getUint8(byte) - 128) / 128,
              16 => data.getInt16(byte, Endian.little) / 32768,
              24 =>
                (data.getUint8(byte) +
                        (data.getUint8(byte + 1) << 8) +
                        (data.getInt8(byte + 2) << 16)) /
                    8388608,
              _ => data.getInt32(byte, Endian.little) / 2147483648,
            };
      if (!value.isFinite) {
        throw const _StudioIssue('invalid_audio_samples', '音频包含无效采样。');
      }
      result[i] = value;
    }
    return result;
  }
}

void _mixProjectClip(
  _ProjectWave source,
  Json clip,
  Float64List output,
  int at,
  int count,
  int rate,
  int channels,
) {
  final start = clip['first'] as int;
  final sourceStart = clip['source_start_frame'] as int,
      sourceCount = clip['source_frame_count'] as int;
  if (sourceStart + sourceCount > source.frames ||
      source.rate != clip['source_rate'] ||
      source.channels != clip['source_channels']) {
    throw const _StudioIssue('asset_format_changed', '音频素材与登记格式或选区不一致。');
  }
  final length = math.min(
    (clip['end'] as int) - start,
    (sourceCount * rate / source.rate).round(),
  );
  final low = math.max(at, start), high = math.min(at + count, start + length);
  if (high <= low) return;
  final reverse = clip['reverse'] == true;
  final ratio = source.rate / rate;
  final cutoff = math.min(1.0, 1.0 / ratio);
  double position(int frame) {
    final local = (frame - start) * ratio;
    return sourceStart + (reverse ? sourceCount - 1 - local : local);
  }

  final beginning = math.max(
    sourceStart,
    math.min(position(low), position(high - 1)).floor() - 8,
  );
  final last = math.min(
    sourceStart + sourceCount,
    math.max(position(low), position(high - 1)).ceil() + 9,
  );
  final input = source.read(beginning, last - beginning);
  final gain = _projectAmp(
    _projectRange(clip['gain_db'], 'clip.gain_db', -120, 24),
  );
  final pan = _projectRange(clip['pan'] ?? 0, 'clip.pan', -1, 1);
  if (channels == 1 && pan != 0) {
    throw const _StudioIssue('pan_requires_stereo', '声像需要双声道工程。');
  }
  final fadeIn = math.min(
    length,
    (_projectRange(clip['fade_in_ms'], 'fade_in_ms', 0, 600000) * rate / 1000)
        .round(),
  );
  final fadeOut = math.min(
    length,
    (_projectRange(clip['fade_out_ms'], 'fade_out_ms', 0, 600000) * rate / 1000)
        .round(),
  );
  for (var frame = low; frame < high; frame++) {
    final sourceFrame = position(
      frame,
    ).clamp(sourceStart.toDouble(), (sourceStart + sourceCount - 1).toDouble());
    final ix = sourceFrame.floor();
    var left = 0.0, right = 0.0, weight = 0.0;
    if (ratio == 1.0) {
      final offset = (ix - beginning) * source.channels;
      left = input[offset];
      right = input[offset + source.channels - 1];
      weight = 1;
    } else {
      for (var tap = -7; tap <= 8; tap++) {
        final index = ix + tap;
        if (index < beginning || index >= last) continue;
        final delta = index - sourceFrame;
        final angle = math.pi * delta * cutoff;
        final sinc = angle.abs() < 1e-9 ? 1.0 : math.sin(angle) / angle;
        final coefficient = sinc * (.5 + .5 * math.cos(math.pi * delta / 8));
        final offset = (index - beginning) * source.channels;
        left += coefficient * input[offset];
        right += coefficient * input[offset + source.channels - 1];
        weight += coefficient;
      }
    }
    if (weight.abs() < 1e-9) continue;
    final local = frame - start;
    final up = local < fadeIn ? local / math.max(1, fadeIn - 1) : 1.0;
    final down = local >= length - fadeOut && fadeOut > 1
        ? (length - 1 - local) / (fadeOut - 1)
        : 1.0;
    final amp = gain * up * down / weight;
    final index = (frame - at) * channels;
    if (channels == 1) {
      output[index] += (left + right) * .5 * amp;
    } else {
      output[index] += left * amp * _projectPan(pan, 0);
      output[index + 1] += right * amp * _projectPan(pan, 1);
    }
  }
}

class _ProjectRenderTrack {
  _ProjectRenderTrack(
    Json row,
    _StudioRenderTempo tempo,
    int rate,
    int channels,
  ) : id = row['id'] as String,
      clips = _studioRows(row['clips'], 'clips'),
      routes = _studioRows(row['routes'], 'routes'),
      frozen = row['frozen_input'] as String?,
      gain = _projectRange(row['gain_db'], 'gain_db', -120, 24),
      pan = _projectRange(row['pan'], 'pan', -1, 1) {
    if (frozen != null) return;
    final automation = _studioRows(row['automation'], 'automation');
    if (automation.length > 128) {
      throw const _StudioIssue(
        'automation_budget_exceeded',
        '每条音轨最多包含 128 条自动化包络。',
      );
    }
    var nodes = 0;
    for (final lane in automation) {
      final name = _studioText(lane['target'], 'automation.target');
      final words = name.split('.');
      final target =
          words.length == 3 && words.first == 'fx' && words.last == 'mix'
          ? 'fx.${words[1]}.wet_dry_mix'
          : name;
      if (envelopes.containsKey(target)) {
        throw const _StudioIssue('invalid_automation_points', '同一自动化目标只能定义一次。');
      }
      final points = _studioRows(lane['points'], 'points');
      nodes += points.length;
      if (points.isEmpty || nodes > 10000) {
        throw const _StudioIssue(
          'automation_budget_exceeded',
          '自动化须包含 1–10000 个节点。',
        );
      }
      envelopes[target] = _ProjectEnvelope(target, points, tempo);
    }
    if (channels == 1 && (pan != 0 || envelopes.containsKey('pan'))) {
      throw const _StudioIssue('pan_requires_stereo', '声像及其自动化需要双声道工程。');
    }
    if (envelopes.containsKey('gain_db') &&
        envelopes.containsKey('gain_linear')) {
      throw const _StudioIssue(
        'invalid_automation_points',
        'gain_db 与 gain_linear 不能同时自动化。',
      );
    }
    final known = {'gain_db', 'gain_linear', 'pan'};
    final effects = _studioRows(row['fx'], 'fx');
    if (effects.length > 32) {
      throw const _StudioIssue('invalid_effect_chain', '每条音轨最多包含 32 个效果。');
    }
    final ids = <String>{};
    final pattern = RegExp(r'^[A-Za-z0-9_-]{1,96}$');
    for (final fx in effects) {
      final effect = _studioText(fx['id'], 'effect.id');
      if (!pattern.hasMatch(effect) || !ids.add(effect)) {
        throw const _StudioIssue('invalid_effect_id', '效果 ID 必须合法并且在音轨内唯一。');
      }
      final enabled = !_studioBool(fx['bypass'] ?? false, 'bypass');
      final unit = _ProjectEffect(fx, rate, channels, enabled: enabled);
      unit.bindAutomation(envelopes, enabled: enabled);
      if (enabled) {
        if (unit.kind == 'stereo' && channels != 2) {
          throw const _StudioIssue(
            'stereo_effect_requires_stereo',
            '立体声宽度需要双声道工程。',
          );
        }
        this.effects.add(unit);
      }
      known.addAll(
        unit.parameters.keys.map((parameter) => 'fx.$effect.$parameter'),
      );
      known.add('fx.$effect.wet_dry_mix');
    }
    if (!known.containsAll(envelopes.keys)) {
      throw const _StudioIssue(
        'invalid_automation_target',
        '自动化目标不存在或当前渲染器不支持。',
      );
    }
  }

  final String id;
  final String? frozen;
  final List<Json> clips, routes;
  final double gain, pan;
  final envelopes = <String, _ProjectEnvelope>{};
  final effects = <_ProjectEffect>[];
  Json get diagnostics => {
    'effect_count': effects.length,
    'automation_block_frames': 128,
  };

  void process(Float64List samples, int at, int count, int channels) {
    for (final effect in effects) {
      effect.process(samples, at, count, null);
    }
    fader(samples, at, count, channels);
  }

  void fader(Float64List samples, int at, int count, int channels) {
    final linear = envelopes['gain_linear'],
        decibels = envelopes['gain_db'],
        balance = envelopes['pan'];
    final base = _projectAmp(gain);
    for (var i = 0; i < count; i++) {
      final absolute = at + i;
      final offset = i * channels;
      final amp = linear == null
          ? (decibels == null ? base : _projectAmp(decibels.at(absolute, gain)))
          : base * linear.at(absolute, 1);
      final value = balance?.at(absolute, pan) ?? pan;
      for (var channel = 0; channel < channels; channel++) {
        samples[offset + channel] *= amp * _projectPan(value, channel);
      }
    }
  }
}

class _ProjectEnvelope {
  _ProjectEnvelope(String target, List<Json> rows, _StudioRenderTempo tempo) {
    String? coordinate;
    var prior = -1;
    for (final row in rows) {
      final tick = row.containsKey('tick'), frame = row.containsKey('frame');
      if (tick == frame) {
        throw const _StudioIssue('invalid_automation_points', '包络必须只使用一种时间坐标。');
      }
      final unit = tick ? 'tick' : 'frame';
      final at = _studioInt(row[unit], unit);
      if ((coordinate != null && coordinate != unit) || at <= prior) {
        throw const _StudioIssue('invalid_automation_points', '包络时间坐标必须严格递增。');
      }
      prior = at;
      coordinate = unit;
      final curve = _string(row['curve']).isEmpty
          ? 'linear'
          : _string(row['curve']);
      if (!const {'linear', 'smooth', 'step', 'equal_power'}.contains(curve) ||
          curve == 'equal_power' && target != 'gain_linear') {
        throw const _StudioIssue('invalid_automation_points', '自动化插值曲线不受支持。');
      }
      final value = switch (target) {
        'gain_linear' => _projectRange(row['value'], 'value', 0, 4),
        'gain_db' => _projectRange(row['value'], 'value', -100, 36),
        'pan' => _projectRange(row['value'], 'value', -1, 1),
        _ => _studioNumber(row['value'], 'value').toDouble(),
      };
      points.add((at: tick ? tempo.frame(at) : at, curve: curve, value: value));
    }
  }
  final points = <({int at, String curve, double value})>[];
  int _index = -1;
  double at(int frame, double fallback) {
    while (_index + 1 < points.length && points[_index + 1].at <= frame) {
      _index++;
    }
    if (_index < 0) return fallback;
    final left = points[_index];
    if (_index + 1 == points.length || left.curve == 'step') return left.value;
    final right = points[_index + 1];
    final fraction = (frame - left.at) / (right.at - left.at);
    final smooth = fraction * fraction * (3 - 2 * fraction);
    if (left.curve == 'equal_power') {
      final weight = math.sin(smooth * math.pi / 2);
      return math.sqrt(
        left.value * left.value * (1 - weight * weight) +
            right.value * right.value * weight * weight,
      );
    }
    return left.value +
        (right.value - left.value) *
            (left.curve == 'smooth' ? smooth : fraction);
  }
}

class _ProjectEffect {
  _ProjectEffect(Json row, this.rate, this.channels, {required bool enabled})
    : id = _studioText(row['id'], 'effect.id'),
      kind = _studioText(row['kind'], 'effect.kind'),
      detectorId = row['kind'] == 'sidechain_compressor'
          ? _studioText(row['sidechain_track_id'], 'sidechain_track_id')
          : null,
      mix = _projectRange(
        row['mix'] ??
            switch (row['kind']) {
              'delay' => .35,
              'reverb' => .25,
              _ => 1.0,
            },
        'effect.mix',
        0,
        1,
      ),
      filter = _ProjectBiquad(channels),
      wet = Float64List(channels) {
    final params = _studioObject(
      row['params'] ?? <String, dynamic>{},
      'effect.params',
    );
    final fields = {
      'id',
      'kind',
      'params',
      'mix',
      'bypass',
      if (detectorId != null) 'sidechain_track_id',
    };
    if (!fields.containsAll(row.keys)) {
      throw const _StudioIssue('invalid_effect_field', '效果包含不适用的字段。');
    }
    if (kind == 'external') {
      throw const _StudioIssue(
        'unsupported_plugin_host',
        '工程渲染暂不支持外部 AU 或 VST 插件。',
      );
    }
    final cap = math.min(20000.0, rate * .45);
    final eq = {
      'cutoff_frequency_hz': (1000.0, 20.0, cap),
      'gain_db': (0.0, -24.0, 24.0),
      'q': (.707, .1, 12.0),
    };
    const dynamics = {
      'threshold_db': (-18.0, -100.0, 0.0),
      'ratio': (4.0, 1.0, 40.0),
      'attack_ms': (10.0, .1, 1000.0),
      'release_ms': (100.0, 1.0, 5000.0),
    };
    final schema = switch (kind) {
      'lowpass' => {'cutoff_frequency_hz': (8000.0, 20.0, cap)},
      'highpass' => {'cutoff_frequency_hz': (80.0, 20.0, cap)},
      'low_shelf' || 'high_shelf' || 'peak_eq' => eq,
      'compressor' || 'sidechain_compressor' => dynamics,
      'gate' => {...dynamics, 'threshold_db': (-50.0, -100.0, 0.0)},
      'deess' => {
        ...dynamics,
        'frequency_hz': (6000.0, 1000.0, math.min(12000.0, rate * .45)),
        'max_reduction_db': (8.0, 0.0, 24.0),
      },
      'limiter' => {
        'ceiling_db': (-1.0, -24.0, 0.0),
        'release_ms': (100.0, 1.0, 5000.0),
        'lookahead_ms': (5.0, 0.0, 20.0),
      },
      'delay' => {
        'delay_seconds': (.25, .005, 2.0),
        'feedback': (.25, 0.0, .95),
      },
      'reverb' => {
        'room_size': (.5, 0.0, 1.0),
        'damping': (.5, 0.0, 1.0),
        'width': (1.0, 0.0, 1.0),
      },
      'stereo' => {'width': (1.0, 0.0, 2.0)},
      'saturation' => {'drive_db': (6.0, 0.0, 36.0)},
      _ => throw _StudioIssue('unsupported_effect', '工程渲染不支持效果 $kind。'),
    };
    if (params.keys.any(
      (key) =>
          !schema.containsKey(key) &&
          !(kind == 'limiter' && key == 'true_peak'),
    )) {
      throw const _StudioIssue('invalid_effect_parameter', '效果包含不受支持的参数。');
    }
    if (kind == 'limiter' &&
        _studioBool(params['true_peak'] ?? false, 'true_peak')) {
      throw const _StudioIssue(
        'unsupported_true_peak_limiter',
        '轨道限制器处理采样峰值，真峰值请使用母带工具。',
        repair: 'normalize_master',
      );
    }
    for (final entry in schema.entries) {
      final (fallback, low, high) = entry.value;
      bounds[entry.key] = (low, high);
      parameters[entry.key] = _projectRange(
        params[entry.key] ?? math.min(fallback, high),
        entry.key,
        low,
        high,
      );
    }
    if (enabled && kind == 'reverb') {
      for (final ms in [29, 37, 43, 53]) {
        final offsets = [
          for (var channel = 0; channel < channels; channel++)
            math.max(1, rate * (ms + 2 * channel) ~/ 1000),
        ];
        reverbLengths.add(offsets);
        reverbLines.add(Float32List(offsets.last * channels));
      }
      dampState = Float64List(reverbLines.length * channels);
    }
    if (enabled && kind == 'limiter') {
      peakWindow = _ProjectPeakWindow(rate ~/ 50 + 2);
    }
  }

  final String id, kind;
  final String? detectorId;
  final int rate, channels;
  final double mix;
  final _ProjectBiquad filter;
  final Float64List wet;
  final parameters = <String, double>{};
  final bounds = <String, (double, double)>{};
  final lanes = <String, _ProjectEnvelope>{};
  _ProjectEnvelope? mixLane;
  bool _configured = false;
  final reverbLengths = <List<int>>[];
  final reverbLines = <Float32List>[];
  Float32List? delayLine;
  Float64List? dampState;
  _ProjectPeakWindow? peakWindow;
  double level = 1, threshold = 1, ratio = 1, attack = 0, release = 0;
  double drive = 1, width = 1, feedback = .5, damping = .5, minGain = 0;
  int delay = 1, lookahead = 0;
  bool get hasLookahead => kind == 'limiter';

  void bindAutomation(
    Map<String, _ProjectEnvelope> envelopes, {
    required bool enabled,
  }) {
    for (final entry in bounds.entries) {
      final (low, high) = entry.value;
      final lane = envelopes['fx.$id.${entry.key}'];
      if (lane != null &&
          lane.points.any((point) => point.value < low || point.value > high)) {
        _studioInvalid(entry.key, '效果自动化超出范围');
      }
      if (lane != null) lanes[entry.key] = lane;
    }
    final wetLane = envelopes['fx.$id.wet_dry_mix'];
    if (wetLane != null &&
        wetLane.points.any((point) => point.value < 0 || point.value > 1)) {
      _studioInvalid('effect.mix', '效果自动化超出范围');
    }
    mixLane = wetLane;
    if (enabled && kind == 'delay') {
      var longest = parameters['delay_seconds']!;
      if (lanes['delay_seconds'] case final lane?) {
        for (final point in lane.points) {
          longest = math.max(longest, point.value);
        }
      }
      delayLine = Float32List(((longest * rate).round() + 1) * channels);
    }
  }

  void process(Float64List samples, int at, int count, Float64List? detector) {
    peakWindow?.reset();
    for (var local = 0; local < count; local++) {
      final frame = at + local;
      if (!_configured || (lanes.isNotEmpty && frame % 128 == 0)) {
        _configure(
          (name) =>
              lanes[name]?.at(frame, parameters[name]!) ?? parameters[name]!,
        );
        _configured = true;
      }
      final mix = mixLane?.at(frame, this.mix) ?? this.mix;
      final offset = local * channels;
      switch (kind) {
        case 'lowpass' ||
            'highpass' ||
            'low_shelf' ||
            'high_shelf' ||
            'peak_eq':
          for (var channel = 0; channel < channels; channel++) {
            wet[channel] = filter.sample(samples[offset + channel], channel);
          }
        case 'compressor' ||
            'sidechain_compressor' ||
            'gate' ||
            'deess' ||
            'limiter':
          final double amplitude;
          if (hasLookahead) {
            amplitude = peakWindow!.at(samples, local, lookahead, channels);
          } else if (kind == 'deess') {
            var high = 0.0;
            for (var channel = 0; channel < channels; channel++) {
              wet[channel] = filter.sample(samples[offset + channel], channel);
              high = math.max(high, wet[channel].abs());
            }
            amplitude = high;
          } else if (kind == 'sidechain_compressor') {
            amplitude = detector == null
                ? 0
                : _projectFramePeak(detector, offset, channels);
          } else {
            amplitude = _projectFramePeak(samples, offset, channels);
          }
          final desired = switch (kind) {
            'limiter' => math.min(1.0, threshold / math.max(amplitude, 1e-20)),
            'gate' =>
              math
                  .pow(math.min(1.0, amplitude / threshold), ratio - 1)
                  .toDouble(),
            _ => math.max(
              minGain,
              math
                  .pow(math.max(1.0, amplitude / threshold), 1 / ratio - 1)
                  .toDouble(),
            ),
          };
          final opens = kind == 'gate' ? desired > level : desired < level;
          level = desired + (level - desired) * (opens ? attack : release);
          for (var channel = 0; channel < channels; channel++) {
            final dry = samples[offset + channel];
            wet[channel] = kind == 'deess'
                ? dry + wet[channel] * (level - 1)
                : dry * level;
          }
        case 'delay':
          final line = delayLine!;
          final length = line.length ~/ channels;
          final write = frame % length * channels;
          final read = (frame - delay) % length * channels;
          for (var channel = 0; channel < channels; channel++) {
            wet[channel] = line[read + channel];
            line[write + channel] =
                samples[offset + channel] + wet[channel] * feedback;
          }
        case 'reverb':
          wet.fillRange(0, channels, 0);
          final state = dampState!;
          for (var lineIndex = 0; lineIndex < reverbLines.length; lineIndex++) {
            final line = reverbLines[lineIndex];
            for (var channel = 0; channel < channels; channel++) {
              final at =
                  frame % reverbLengths[lineIndex][channel] * channels +
                  channel;
              final echo = line[at];
              final key = lineIndex * channels + channel;
              state[key] = echo * (1 - damping) + state[key] * damping;
              line[at] = samples[offset + channel] + state[key] * feedback;
              wet[channel] += echo / reverbLines.length;
            }
          }
          if (channels == 2) _stereoWidth();
        case 'saturation':
          for (var channel = 0; channel < channels; channel++) {
            wet[channel] = _projectTanh(samples[offset + channel] * drive);
          }
        case 'stereo':
          wet[0] = samples[offset];
          wet[1] = samples[offset + 1];
          _stereoWidth();
      }
      for (var channel = 0; channel < channels; channel++) {
        final dry = samples[offset + channel];
        final value = dry + (wet[channel] - dry) * mix;
        if (!value.isFinite) {
          throw _StudioIssue('invalid_effect_output', '效果 $kind 输出无效采样。');
        }
        samples[offset + channel] = value;
      }
    }
  }

  void _configure(double Function(String) value) {
    double smoothing(String name) => math.exp(-1000 / (rate * value(name)));
    switch (kind) {
      case 'lowpass' || 'highpass':
        filter.configure(
          kind,
          rate,
          value('cutoff_frequency_hz'),
          .70710678,
          0,
        );
      case 'low_shelf' || 'high_shelf' || 'peak_eq':
        filter.configure(
          kind,
          rate,
          value('cutoff_frequency_hz'),
          value('q'),
          value('gain_db'),
        );
      case 'compressor' || 'sidechain_compressor' || 'gate' || 'deess':
        threshold = _projectAmp(value('threshold_db'));
        ratio = value('ratio');
        attack = smoothing('attack_ms');
        release = smoothing('release_ms');
        if (kind == 'deess') {
          filter.configure(
            'highpass',
            rate,
            value('frequency_hz'),
            .70710678,
            0,
          );
          minGain = _projectAmp(-value('max_reduction_db'));
        }
      case 'limiter':
        threshold = _projectAmp(value('ceiling_db'));
        release = smoothing('release_ms');
        lookahead = (value('lookahead_ms') * rate / 1000).round();
      case 'delay':
        delay = (value('delay_seconds') * rate).round();
        feedback = value('feedback');
      case 'reverb':
        feedback = .22 + .72 * value('room_size');
        damping = .96 * value('damping');
        width = value('width');
      case 'stereo':
        width = value('width');
      case 'saturation':
        drive = _projectAmp(value('drive_db'));
    }
  }

  void _stereoWidth() {
    final mid = (wet[0] + wet[1]) * .5;
    final side = (wet[0] - wet[1]) * .5 * width;
    wet[0] = mid + side;
    wet[1] = mid - side;
  }
}

class _ProjectBiquad {
  _ProjectBiquad(int channels)
    : one = Float64List(channels),
      two = Float64List(channels);
  final Float64List one, two;
  double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;

  void configure(String kind, int rate, double hz, double q, double db) {
    final omega = 2 * math.pi * hz / rate;
    final cosine = math.cos(omega), alpha = math.sin(omega) / (2 * q);
    final amplitude = math.pow(10, db / 40).toDouble();
    var a0 = 1 + alpha;
    a1 = -2 * cosine;
    a2 = 1 - alpha;
    switch (kind) {
      case 'lowpass':
        b1 = 1 - cosine;
        b0 = b2 = b1 / 2;
      case 'highpass':
        b1 = -(1 + cosine);
        b0 = b2 = -b1 / 2;
      case 'peak_eq':
        b0 = 1 + alpha * amplitude;
        b1 = -2 * cosine;
        b2 = 1 - alpha * amplitude;
        a0 = 1 + alpha / amplitude;
        a2 = 1 - alpha / amplitude;
      default:
        final plus = amplitude + 1, minus = amplitude - 1;
        final beta = 2 * math.sqrt(amplitude) * alpha;
        final sign = kind == 'high_shelf' ? 1.0 : -1.0;
        b0 = amplitude * (plus + sign * minus * cosine + beta);
        b1 = -sign * 2 * amplitude * (minus + sign * plus * cosine);
        b2 = amplitude * (plus + sign * minus * cosine - beta);
        a0 = plus - sign * minus * cosine + beta;
        a1 = sign * 2 * (minus - sign * plus * cosine);
        a2 = plus - sign * minus * cosine - beta;
    }
    b0 /= a0;
    b1 /= a0;
    b2 /= a0;
    a1 /= a0;
    a2 /= a0;
  }

  double sample(double value, int channel) {
    final result = b0 * value + one[channel];
    one[channel] = b1 * value - a1 * result + two[channel];
    two[channel] = b2 * value - a2 * result;
    return result;
  }
}

double _projectFramePeak(Float64List input, int offset, int channels) {
  var peak = 0.0;
  for (var channel = 0; channel < channels; channel++) {
    peak = math.max(peak, input[offset + channel].abs());
  }
  return peak;
}

class _ProjectPeakWindow {
  _ProjectPeakWindow(int capacity)
    : indices = Int32List(capacity),
      peaks = Float64List(capacity);
  final Int32List indices;
  final Float64List peaks;
  int first = 0, size = 0, through = -1;

  void reset() {
    first = 0;
    size = 0;
    through = -1;
  }

  double at(Float64List samples, int frame, int lookahead, int channels) {
    final limit = math.min(samples.length ~/ channels - 1, frame + lookahead);
    if (limit < through) reset();
    while (size > 0 && indices[first] < frame) {
      first = (first + 1) % indices.length;
      size--;
    }
    for (var index = math.max(frame, through + 1); index <= limit; index++) {
      final peak = _projectFramePeak(samples, index * channels, channels);
      while (size > 0 && peaks[(first + size - 1) % indices.length] <= peak) {
        size--;
      }
      final next = (first + size++) % indices.length;
      indices[next] = index;
      peaks[next] = peak;
    }
    through = limit;
    return peaks[first];
  }
}

double _projectTanh(double value) {
  final exponential = math.exp(-2 * value.abs());
  return (value < 0 ? -1 : 1) * (1 - exponential) / (1 + exponential);
}

extension _StudioProjectArchiveWork on _StudioProjects {
  Future<Json> _archiveProject(
    Json data,
    Json project,
    Directory root,
    Directory work,
    File cancel,
  ) async {
    final assets = _studioRows(project['assets'], 'assets');
    final files = <String, String>{};
    var size = 0;
    for (final asset in assets) {
      _checkProjectCancellation(cancel);
      final ref = _archiveMediaName(asset['path']);
      if (files.containsKey(ref)) continue;
      final file = await _lookupFile(data, ref);
      if (file == null) {
        throw const _StudioIssue('artifact_not_found', '原工程媒体缺失，无法生成完整归档。');
      }
      files[ref] = file.path;
      size += await file.length();
    }
    final manifest = {
      'format': 'pipo-studio-project',
      'version': 1,
      'project_id': project['id'],
      'revision': project['revision'],
      'media': files.keys.toList(),
      'excluded': ['plugin_binaries', 'models', 'workstation_credentials'],
      'restoration':
          'Plugins and models require separate installation on the destination.',
    };
    final file = File('${work.path}/${_studioId()}.zip');
    final projectText = jsonEncode(project),
        manifestText = jsonEncode(manifest);
    final projectBytes = utf8.encode(projectText).length,
        manifestBytes = utf8.encode(manifestText).length;
    if (projectBytes > 32 * 1024 * 1024 ||
        manifestBytes > 4 * 1024 * 1024 ||
        files.length + 2 > _studioArchiveEntries ||
        size + projectBytes + manifestBytes > _studioArchiveByteLimit) {
      throw const _StudioIssue('archive_budget', '工程归档超出大小或条目数上限。');
    }
    await _encodeStudioArchive(
      file.path,
      projectText,
      manifestText,
      files,
      cancel.path,
    );
    _checkProjectCancellation(cancel);
    final ref = await _publishProjectFile(data, file, root);
    return {
      ..._proposed([]),
      'path': ref,
      'artifacts': [ref],
      'manifest': manifest,
      'media_bytes': size,
    };
  }

  Future<Json> _restoreProject(
    Json data,
    Json target,
    Json args,
    Directory root,
    Directory work,
    File cancel,
  ) async {
    if ((target['assets'] as List).isNotEmpty ||
        (target['tracks'] as List).isNotEmpty) {
      throw const _StudioIssue('restore_target_not_empty', '请使用空工程恢复归档。');
    }
    final ref = _archiveMediaName(args['path']);
    if (!ref.toLowerCase().endsWith('.zip')) {
      throw const _StudioIssue('invalid_archive_path', '请选择本账号登记的工程 ZIP。');
    }
    final file = await _lookupFile(data, ref);
    if (file == null) {
      throw const _StudioIssue('artifact_not_found', '工程归档文件已不可用。');
    }
    final recovered = await _decodeStudioArchive(
      file.path,
      work.path,
      cancel.path,
      target['sample_rate'] as int,
      target['channels'] as int,
    );
    _checkProjectCancellation(cancel);
    final project = _studioObject(recovered['project'], 'project');
    final sources = _studioObject(recovered['sources'], 'sources');
    final paths = <String, String>{};
    for (final entry in sources.entries) {
      _checkProjectCancellation(cancel);
      paths[entry.key] = await _publishProjectFile(
        data,
        File(entry.value as String),
        root,
      );
    }
    final rewritten = _studioObject(
      _rewriteProjectPaths(project, paths),
      'restored_project',
    );
    final assets = _studioRows(rewritten['assets'], 'assets');
    final original = _studioIndex(project['assets'], 'assets');
    for (final asset in assets) {
      asset['metadata'] = {
        ..._json(asset['metadata']),
        'archived_asset_path': original[asset['id']]?['path'],
      };
    }
    final tracks = _studioRows(rewritten['tracks'], 'tracks');
    var invalidated = 0;
    for (final row in tracks) {
      if (row.remove('freeze') case final Json freeze) {
        row['archived_freeze'] = {
          'rendered_asset_id': freeze['asset_id'],
          'render_context': freeze['render_context'],
        };
        invalidated++;
      }
    }
    final ops = <Json>[
      {'type': 'set_tempo_map', 'tempo_map': rewritten['tempo_map']},
      {'type': 'set_sections', 'sections': rewritten['sections']},
      {
        'type': 'set_project_metadata',
        'metadata': {
          ..._json(rewritten['metadata']),
          'restored_from': project['id'],
          'restored_from_revision': project['revision'],
        },
      },
      for (final asset in assets) {'type': 'register_asset', 'asset': asset},
      for (final track in tracks) {'type': 'add_track', 'track': track},
    ];
    _studioApply(target, ops);
    return {
      ..._proposed(ops),
      'artifacts': paths.values.toList(),
      'restored_media': paths.length,
      'invalidated_freezes': invalidated,
      'warnings': [
        '插件和模型需在目标设备单独配置。',
        if (invalidated > 0) '已保留归档内的冻结音频，恢复后的音轨需重新冻结才能复用缓存。',
      ],
    };
  }

  Future<Json> _exportProject(
    Json data,
    Json project,
    Json args,
    Directory root,
    Directory work,
    File cancel,
    String request,
  ) async {
    if (_studioBool(args['include_midi'] ?? false, 'include_midi')) {
      throw const _StudioIssue('tool_retired', '请交付已有音频的混音文件。');
    }
    final includeArchive = _studioBool(
      args['include_archive'] ?? false,
      'include_archive',
    );
    final variants = _studioObject(
      args['variant_track_ids'] ?? <String, dynamic>{},
      'variant_track_ids',
    );
    if (variants.length > 4) {
      throw const _StudioIssue('variant_budget', '最多提供四种轨道组合。');
    }
    for (final entry in variants.entries) {
      _studioText(entry.key, 'variant');
      final ids = _studioList(entry.value, 'variant_track_ids');
      if (ids.isEmpty || ids.length != ids.toSet().length) {
        throw const _StudioIssue('invalid_track_selection', '变体须明确选定不同的音轨。');
      }
    }
    final masterArgs = args['mastering'] == null
        ? null
        : _studioObject(args['mastering'], 'mastering');
    final render = await _renderProject(
      data,
      project,
      args,
      root,
      work,
      cancel,
      request,
    );
    final artifacts = _studioList(
      render['artifacts'],
      'artifacts',
    ).cast<String>().toList();
    final proposals = _studioRows(
      render['proposed_operations'],
      'proposed_operations',
    );
    final outputs = _studioRows(render['outputs'], 'outputs');
    var deliveredAsset = _studioObject(render['asset'], 'asset');
    var master = {
      'path': deliveredAsset['path'],
      'floating_mix': true,
      'sample_peak': render['sample_peak'],
    };
    if (masterArgs != null) {
      _checkProjectCancellation(cancel);
      final mix = (await _lookupFile(data, deliveredAsset['path'] as String))!;
      final parameters = {
        for (final field in [
          'target_lufs',
          'target_true_peak_dbtp',
          'target_lra_lu',
          'sample_rate',
          'bit_depth',
          'dither',
          'prefer_linear',
        ])
          if (masterArgs.containsKey(field)) field: masterArgs[field],
      };
      final response = await _engine('normalize_master', {
        ...parameters,
        'input': mix.path,
        'request_id': request,
        if (masterArgs.containsKey('start_frame'))
          'source_start_frame': masterArgs['start_frame'],
        if (masterArgs.containsKey('frame_count'))
          'source_frame_count': masterArgs['frame_count'],
      });
      final resolved = await _renderResult(
        data,
        response,
        name: '${project['name']} · 母带',
      );
      proposals.addAll(
        _studioRows(resolved['proposed_operations'], 'proposed_operations'),
      );
      artifacts.addAll(
        _studioList(resolved['artifacts'], 'artifacts').cast<String>(),
      );
      outputs.addAll(_studioRows(resolved['outputs'], 'outputs'));
      deliveredAsset = _studioObject(resolved['asset'], 'asset');
      master = {
        'path': deliveredAsset['path'],
        'measurement': response['after'],
      };
    }
    final variantPaths = <String, String>{};
    for (final variant in variants.entries) {
      _checkProjectCancellation(cancel);
      final rendered = await _renderProject(
        data,
        project,
        {...args, 'track_ids': variant.value, 'include_stems': false},
        root,
        work,
        cancel,
        request,
      );
      final asset = _studioObject(rendered['asset'], 'asset');
      final path = asset['path'] as String;
      variantPaths[variant.key] = path;
      artifacts.add(path);
      outputs.add({..._outputRow(asset), 'name': variant.key});
    }
    String? archive;
    if (includeArchive) {
      final payload = await _archiveProject(
        data,
        _studioApply(project, proposals),
        root,
        work,
        cancel,
      );
      archive = payload['path'] as String;
      artifacts.add(archive);
    }
    final clock = _StudioRenderLayout(project, args);
    final cueFile = File('${work.path}/${_studioId()}.cue');
    final audio = (await _lookupFile(data, master['path'] as String))!;
    final cues = <int, String>{0: _studioText(project['name'], 'name')};
    final cueStart =
        clock.first +
        _studioInt(masterArgs?['start_frame'] ?? 0, 'start_frame');
    final cueEnd = math.min(
      clock.contentEnd,
      cueStart +
          _studioInt(
            masterArgs?['frame_count'] ?? clock.contentEnd,
            'frame_count',
          ),
    );
    for (final row in _studioRows(project['sections'], 'sections')) {
      final frame = clock.tempo.frame(row['start_tick'] as int);
      if (frame >= cueStart && frame < cueEnd) {
        cues[(frame - cueStart) * 75 ~/ clock.rate] =
            _string(row['name']).isEmpty ? 'Section' : _string(row['name']);
      }
    }
    String pad(int n) => n.toString().padLeft(2, '0');
    String quote(String value) =>
        '"${value.replaceAll(RegExp(r'["\x00-\x1f\x7f]'), ' ')}"';
    final body = StringBuffer()
      ..writeln('TITLE ${quote(project['name'] as String)}')
      ..writeln('FILE ${quote(audio.uri.pathSegments.last)} WAVE');
    final starts = cues.keys.toList()..sort();
    for (final (index, frame) in starts.take(99).indexed) {
      body.writeln('  TRACK ${pad(index + 1)} AUDIO');
      body.writeln('    TITLE ${quote(cues[frame]!)}');
      body.writeln(
        '    INDEX 01 ${pad(frame ~/ 4500)}:${pad(frame ~/ 75 % 60)}:${pad(frame % 75)}',
      );
    }
    await cueFile.writeAsString(body.toString(), flush: true);
    final cue = await _publishProjectFile(data, cueFile, root);
    artifacts.add(cue);
    final description = {
      'project_id': project['id'],
      'name': project['name'],
      'revision': project['revision'],
      'master': master,
      'asset_id': deliveredAsset['id'],
      'stems': render['stems'],
      'variants': variantPaths,
      'artifacts': artifacts.toList(),
      'cue': cue,
      'warnings': render['warnings'],
      'listening_verified': false,
      'exchange': {
        'audio': 'WAV',
        if (archive != null) 'project': 'Pipo ZIP',
        'cue': 'WAV cue sheet',
        'ableton_als_roundtrip': false,
      },
    };
    final manifest = File('${work.path}/${_studioId()}.json');
    await manifest.writeAsString(
      const JsonEncoder.withIndent('  ').convert(description),
      flush: true,
    );
    artifacts.add(await _publishProjectFile(data, manifest, root));
    return {
      ..._proposed(
        proposals,
        outputs: outputs,
        payload: {'asset': deliveredAsset, 'delivery': description},
      ),
      'artifacts': artifacts,
    };
  }

  Future<File?> artifactFile(String reference) async {
    final owner = _owner;
    return _locked(() async {
      final data = await _load(owner);
      final file = await _lookupFile(data, reference);
      return owner == _owner ? file : null;
    });
  }
}

String _archiveMediaName(Object? raw) {
  final value = _studioRelative(raw);
  if (!value.startsWith('media/') && !value.startsWith('renders/')) {
    throw const _StudioIssue('invalid_archive_path', '工程归档仅支持本地媒体和渲染引用。');
  }
  return value;
}

Object? _rewriteProjectPaths(Object? value, Map<String, String> replacement) =>
    switch (value) {
      String() => replacement[value] ?? value,
      Json() => {
        for (final row in value.entries)
          row.key: _rewriteProjectPaths(row.value, replacement),
      },
      List() =>
        value.map((entry) => _rewriteProjectPaths(entry, replacement)).toList(),
      _ => value,
    };

Future<void> _encodeStudioArchive(
  String output,
  String project,
  String manifest,
  Map<String, String> files,
  String cancel,
) => Isolate.run(() {
  final signal = File(cancel);
  final sink = OutputFileStream(output);
  final writer = ZipEncoder();
  try {
    writer.startEncode(sink);
    writer.add(
      ArchiveFile.string('project.json', project)
        ..compression = CompressionType.none,
    );
    writer.add(
      ArchiveFile.string('manifest.json', manifest)
        ..compression = CompressionType.none,
    );
    for (final row in files.entries) {
      _checkProjectCancellation(signal);
      final input = InputFileStream(row.value);
      try {
        writer.add(
          ArchiveFile.stream('content/${row.key}', input)
            ..compression = CompressionType.none,
        );
      } finally {
        input.closeSync();
      }
    }
    writer.endEncode();
  } finally {
    sink.closeSync();
  }
});

Future<Json> _decodeStudioArchive(
  String path,
  String work,
  String cancel,
  int rate,
  int channels,
) => Isolate.run(() => _readStudioArchive(path, work, cancel, rate, channels));

Json _readStudioArchive(
  String path,
  String work,
  String cancel,
  int rate,
  int channels,
) {
  if (File(path).lengthSync() > _studioArchiveByteLimit + 16 * 1024 * 1024) {
    throw const _StudioIssue('archive_budget', '工程归档超出容量。');
  }
  final signal = File(cancel);
  final stream = InputFileStream(path);
  try {
    final zip = ZipDirectory()..read(stream);
    if (zip.fileHeaders.length < 2 ||
        zip.fileHeaders.length > _studioArchiveEntries ||
        zip.fileHeaders.length != zip.totalCentralDirectoryEntries) {
      throw const _StudioIssue('archive_budget', '归档目录或条目数不受支持。');
    }
    final entries = <String, ZipFileHeader>{};
    var total = 0;
    for (final entry in zip.fileHeaders) {
      _checkProjectCancellation(signal);
      final name = entry.filename;
      final isDirectory = name.endsWith('/');
      final normalized = _studioRelative(
        isDirectory ? name.substring(0, name.length - 1) : name,
      );
      final type = (entry.externalFileAttributes >> 16) & 0xf000;
      final file = entry.file;
      if (file == null ||
          file.filename != name ||
          !const {0, 0x4000, 0x8000}.contains(type) ||
          (entry.generalPurposeBitFlag & 1) != 0 ||
          (file.flags & 1) != 0 ||
          !const {0, 8}.contains(entry.compressionMethod) ||
          entries.containsKey(normalized) ||
          entry.uncompressedSize < 0 ||
          entry.uncompressedSize != file.uncompressedSize) {
        throw const _StudioIssue('unsafe_archive_entry', '归档条目无效或含有不安全路径。');
      }
      entries[normalized] = entry;
      total += entry.uncompressedSize;
      if (total > _studioArchiveByteLimit) {
        throw const _StudioIssue('archive_budget', '归档解包数据超出容量。');
      }
    }
    Json json(String name, int limit) {
      final entry = entries[name];
      if (entry == null ||
          entry.filename.endsWith('/') ||
          entry.uncompressedSize <= 0 ||
          entry.uncompressedSize > limit) {
        throw const _StudioIssue('invalid_project_archive', '工程归档元数据不完整。');
      }
      final file = File('$work/$name');
      _extractStudioArchive(entry, file, signal);
      return _studioObject(jsonDecode(file.readAsStringSync()), name);
    }

    final manifest = json('manifest.json', 4 * 1024 * 1024);
    final project = json('project.json', 32 * 1024 * 1024);
    if (manifest['format'] != 'pipo-studio-project' ||
        manifest['version'] != 1 ||
        project['schema_version'] != 1 ||
        project['ppq'] != 960 ||
        project['id'] != manifest['project_id'] ||
        !_studioUuid.hasMatch(_studioText(project['id'], 'project_id')) ||
        project['revision'] != manifest['revision']) {
      throw const _StudioIssue('unsupported_project_archive', '不支持此工程归档版本。');
    }
    _validateStudioProject(project);
    if (project['sample_rate'] != rate || project['channels'] != channels) {
      throw _StudioIssue(
        'restore_format_mismatch',
        '空工程的采样率和声道须与归档一致。',
        details: {
          'sample_rate': project['sample_rate'],
          'channels': project['channels'],
        },
      );
    }
    final declared = _studioList(
      manifest['media'],
      'media',
    ).map(_archiveMediaName).toList();
    final assets = _studioRows(project['assets'], 'assets');
    final referenced = assets
        .map((row) => _archiveMediaName(row['path']))
        .toSet();
    if (declared.length != referenced.length ||
        !referenced.containsAll(declared) ||
        declared.toSet().length != declared.length) {
      throw const _StudioIssue('archive_media_missing', '归档媒体缺失、重复或与工程不一致。');
    }
    final registered = <String, String>{};
    for (final ref in declared) {
      final entry = entries['content/$ref'];
      final extension = ref.split('.').last.toLowerCase();
      if (entry == null ||
          entry.filename.endsWith('/') ||
          entry.uncompressedSize <= 0 ||
          !RegExp(r'^[a-z0-9]{1,12}$').hasMatch(extension)) {
        throw const _StudioIssue('archive_media_missing', '归档素材不完整或格式无效。');
      }
      final file = File('$work/${_studioId()}.$extension');
      _extractStudioArchive(entry, file, signal);
      if (extension == 'wav') {
        final audio = _ProjectWave.open(file.path);
        try {
          for (final asset in assets.where((row) => row['path'] == ref)) {
            if (asset['sample_rate'] != audio.rate ||
                asset['channels'] != audio.channels ||
                asset['frames'] != audio.frames) {
              throw const _StudioIssue(
                'invalid_project_archive',
                'WAV 的真实格式与归档素材登记不一致。',
              );
            }
          }
        } finally {
          audio.file.closeSync();
        }
      }
      registered[ref] = file.path;
    }
    return {'project': project, 'sources': registered};
  } on _StudioIssue {
    rethrow;
  } on Object {
    throw const _StudioIssue('invalid_project_archive', '无法完整读取工程归档。');
  } finally {
    stream.closeSync();
  }
}

void _extractStudioArchive(ZipFileHeader entry, File file, File cancel) {
  final output = _StudioArchiveOutput(
    file.path,
    entry.uncompressedSize,
    cancel,
  );
  try {
    entry.file!.decompress(output);
    if (output.length != entry.uncompressedSize ||
        (output.checksum ^ 0xffffffff) != entry.crc32) {
      throw const _StudioIssue('invalid_project_archive', '归档条目长度或校验值无效。');
    }
  } finally {
    output.closeSync();
  }
}

class _StudioArchiveOutput extends OutputFileStream {
  _StudioArchiveOutput(String path, this.limit, this.cancel)
    : super.withFileHandle(FileHandle(path, mode: FileAccess.write));
  final int limit;
  final File cancel;
  int checksum = 0xffffffff;

  void check(int additional) {
    if (additional < 0 || additional > limit - length) {
      throw const _StudioIssue('archive_budget', '解包条目超过声明的大小。');
    }
    if ((length & 65535) + additional >= 65536) {
      _checkProjectCancellation(cancel);
    }
  }

  @override
  void writeByte(int value) {
    check(1);
    checksum = getCrc32Byte(checksum, value);
    super.writeByte(value);
  }

  @override
  void writeBytes(List<int> bytes, {int? length}) {
    final count = length ?? bytes.length;
    check(count);
    for (var i = 0; i < count; i++) {
      checksum = getCrc32Byte(checksum, bytes[i]);
    }
    super.writeBytes(bytes, length: count);
  }
}
