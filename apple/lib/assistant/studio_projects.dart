part of '../assistant.dart';

Future<Json> _readStudioDatabase(String path) => Isolate.run(() async {
  final value = await File(
    path,
  ).openRead().transform(utf8.decoder).transform(json.decoder).single;
  return _studioObject(value, 'studio database');
});

Future<void> _writeStudioDatabase(String path, Json data) =>
    Isolate.run(() async {
      final writer = File(path).openSync(mode: FileMode.writeOnly);
      try {
        await Stream<Object?>.value(data)
            .transform(JsonUtf8Encoder(null, null, 64 * 1024))
            .forEach(writer.writeFromSync);
        writer.flushSync();
      } finally {
        writer.closeSync();
      }
    });

class _StudioProjects {
  factory _StudioProjects(Pipo app) =>
      _instances[app] ??= _StudioProjects._(app);
  _StudioProjects._(this.app);
  static final _instances = Expando<_StudioProjects>();
  final Pipo app;

  static const readTools = {
    'get_studio_capabilities',
    'list_projects',
    'read_project',
    'get_job',
    'list_jobs',
    'list_models',
  };
  static const directTools = {
    ...readTools,
    'open_project',
    'apply_project_ops',
    'undo_project_ops',
    'redo_project_ops',
    'apply_job_result',
    'cancel_job',
    'retry_job',
  };
  static const jobTools = {
    ..._studioProjectArchiveTools,
    'import_audio',
    'search_assets',
    'tag_assets',
    'preview_asset',
    'remove_assets',
    'get_waveform',
    'analyze_audio',
    'stretch_pitch',
    'time_stretch',
    'separate_stems',
    'edit_audio_clips',
    'edit_stems',
    'detect_slices',
    'repair_audio',
    'measure_audio',
    'analyze_render_audio',
    'normalize_master',
  };

  Future<void> _writes = Future.value();
  final _hydrated = <String>{};
  final _retentionChecked = <String, DateTime>{};
  final _workCancellation = <String, File>{};
  bool _draining = false;
  (String, String, String)? _running;
  String? _cancelledRequest;
  Future<Json>? _contract;

  String get _owner => base64Url
      .encode(
        utf8.encode(
          jsonEncode([
            for (final provider in ['netease', 'qq'])
              _json(app.accounts[provider])['id']?.toString(),
          ]),
        ),
      )
      .replaceAll('=', '');

  Future<T> _locked<T>(Future<T> Function() work) {
    final result = _writes.then((_) => work());
    _writes = result.then<void>((_) {}, onError: (Object _, StackTrace _) {});
    return result;
  }

  Future<File> _file(String owner) async {
    final support = await getApplicationSupportDirectory();
    return File('${support.path}/Pipo Studio Projects/$owner.json');
  }

  Future<Json> _load(String owner) async {
    final file = await _file(owner);
    final pending = File('${file.path}.pending');
    Json data;
    if (await file.exists()) {
      data = await _readStudioDatabase(file.path);
    } else {
      data = {
        'version': 1,
        'projects': <String, dynamic>{},
        'jobs': <String, dynamic>{},
        'files': <String, dynamic>{},
      };
    }
    if (!_hydrated.contains(owner)) {
      if (await pending.exists()) await pending.delete();
      var changed = false;
      for (final job in _jobs(data).values.cast<Json>()) {
        if (job['state'] != 'running') continue;
        if (job['cancel_requested'] == true) {
          _terminal(job, 'cancelled', error: _StudioProjectJobs._cancelled);
        } else {
          _terminal(
            job,
            'interrupted',
            error: const _StudioIssue(
              'job_interrupted',
              '应用退出时作业尚未完成。',
              repair: 'retry_job',
              retryable: true,
            ),
          );
        }
        changed = true;
      }
      if (changed) await _save(owner, data);
      _hydrated.add(owner);
    }
    final now = DateTime.now().toUtc();
    final last = _retentionChecked[owner];
    if (last == null || now.difference(last) >= const Duration(hours: 1)) {
      if (_retireStudioJobs(_jobs(data), now)) await _save(owner, data);
      _retentionChecked[owner] = now;
    }
    return data;
  }

  Future<void> _save(String owner, Json data) async {
    final file = await _file(owner);
    await file.parent.create(recursive: true);
    final pending = File('${file.path}.pending');
    await _writeStudioDatabase(pending.path, data);
    await pending.rename(file.path);
  }

  Json _projects(Json data) => _studioObject(data['projects'], 'projects');
  Json _jobs(Json data) => _studioObject(data['jobs'], 'jobs');
  Json _files(Json data) => _studioObject(data['files'], 'files');
  Json _snapshot(Json entry) => _studioObject(entry['project'], 'project');

  String _projectId(Object? value) {
    if (value is! String || !_studioUuid.hasMatch(value)) {
      throw const _StudioIssue('missing_project_id', '制作工具需要有效工程 UUID。');
    }
    return value;
  }

  Json _project(Json data, Object? value) {
    final id = _projectId(value);
    final entry = _projects(data)[id];
    if (entry is! Json) {
      throw _StudioIssue(
        'project_not_found',
        '本机没有此工程。',
        details: {'project_id': id},
        repair: 'list_projects',
      );
    }
    return entry;
  }

  Json _job(Json data, Object? value) {
    final id = _studioText(value, 'job_id');
    final job = _jobs(data)[id];
    if (job is! Json) {
      throw _StudioIssue(
        'job_not_found',
        '本机没有此制作作业。',
        details: {'job_id': id},
        repair: 'list_jobs',
      );
    }
    return job;
  }

  Json _result(String tool, Json result, [String status = 'succeeded']) => {
    'ok': true,
    'status': status,
    'tool': tool,
    'result': result,
    'listening_verified': false,
  };

  Future<Json> _capabilities(Json args) async {
    final contract = await (_contract ??= rootBundle
        .loadString('assets/studio_tool_contract.json')
        .then((text) => _json(jsonDecode(text))));
    final definitions = _json(contract['arguments']);
    final query = (args['tool_names'] as List? ?? const [])
        .whereType<String>()
        .take(6)
        .toSet();
    final tools = [...directTools, ...jobTools];
    return {
      'schema_version': contract['schema_version'],
      'tools': tools,
      'direct_tools': directTools.toList(),
      'job_tools': jobTools.toList(),
      'arguments': {
        for (final name in tools)
          if (definitions.containsKey(name) &&
              (query.isEmpty || query.contains(name)))
            name: definitions[name],
      },
      if (query.isNotEmpty)
        'project_edit_operations': contract['project_edit_operations'],
      'time_units': contract['time_units'],
    };
  }

  Future<Json> execute(Json request, {Track? track}) async {
    final tool = _string(request['tool']);
    final args = request['arguments'] is Json
        ? _json(request['arguments'])
        : (Json.of(request)..removeWhere(
            (key, _) => const {
              'tool',
              'project_id',
              'expected_revision',
              'operation_id',
              'arguments',
              'track_key',
            }.contains(key),
          ));
    final owner = _owner;
    try {
      if (tool == 'get_studio_capabilities') {
        return _result(tool, await _capabilities(args));
      }
      if (tool == 'list_models') {
        return _result(tool, await app.studio({'command': 'list_models'}));
      }
      if (!directTools.contains(tool) && !jobTools.contains(tool)) {
        throw const _StudioIssue(
          'unknown_tool',
          '当前 Apple Studio 没有此工具。',
          repair: 'get_studio_capabilities',
        );
      }
      final result = await _locked(() async {
        final data = await _load(owner);
        final id = request['project_id'];
        switch (tool) {
          case 'list_projects':
            return _result(tool, _listProjects(data, args));
          case 'open_project':
            if (id != null) {
              return _result(tool, {'project': _snapshot(_project(data, id))});
            }
            return _result(tool, await _open(owner, data, args));
          case 'read_project':
            return _result(
              tool,
              await _read(data, _snapshot(_project(data, id)), args),
            );
          case 'list_jobs':
            return _result(tool, _listJobs(data, id, args));
          case 'get_job':
            final job = await _publicJob(data, _job(data, args['job_id']));
            return _result(
              tool,
              job,
              job['record_expired'] == true ? 'record_expired' : 'succeeded',
            );
          case 'cancel_job':
            return _result(
              tool,
              await _cancel(owner, data, _job(data, args['job_id'])),
            );
          case 'retry_job':
            return _result(
              tool,
              await _retry(owner, data, _job(data, args['job_id']), args),
            );
        }
        final entry = _project(data, id);
        final project = _snapshot(entry);
        final operation = request['operation_id'];
        final revision = request['expected_revision'];
        if (operation is! String ||
            operation.trim().isEmpty ||
            operation.length > 200 ||
            revision == null) {
          throw const _StudioIssue(
            'missing_revision_or_operation',
            '编辑或制作需要当前修订及稳定操作 ID。',
            repair: 'read_project',
          );
        }
        final expected = _studioInt(revision, 'expected_revision');
        if (jobTools.contains(tool)) {
          final job = await _submit(
            owner,
            data,
            project,
            tool,
            expected,
            operation,
            args,
            track,
          );
          return _result(tool, await _publicJob(data, job), 'accepted');
        }
        final edited = await _edit(
          owner,
          data,
          entry,
          tool,
          expected,
          operation,
          args,
        );
        return _result(tool, edited);
      });
      if (jobTools.contains(tool) || tool == 'retry_job') _kick();
      if (owner != _owner) {
        return const _StudioIssue(
          'account_changed',
          '账号已切换，请在当前账号重新打开工程。',
        ).receipt;
      }
      return result;
    } on _StudioIssue catch (issue) {
      return issue.receipt;
    } on Object {
      return const _StudioIssue(
        'local_studio_failed',
        '未能完成本机制作操作，请检查工程和作业状态。',
      ).receipt;
    }
  }

  Future<Json> _open(String owner, Json data, Json args) async {
    final id = _projectId(args['project_id']);
    final name = _studioText(args['name'] ?? '新歌曲', 'name');
    final rate = _studioInt(
      args['sample_rate'] ?? 48000,
      'sample_rate',
      8000,
      384000,
    );
    final channels = _studioInt(args['channels'] ?? 2, 'channels', 1, 2);
    final prior = _projects(data)[id];
    if (prior is Json) {
      final project = _snapshot(prior);
      if (project['name'] != name ||
          project['sample_rate'] != rate ||
          project['channels'] != channels) {
        throw const _StudioIssue(
          'project_identity_conflict',
          '工程 ID 已用于不同创建参数。',
          repair: 'read_project',
        );
      }
      return {'project': project};
    }
    final project = _newStudioProject(id, name, rate, channels);
    _projects(data)[id] = {
      'project': project,
      'position': 0,
      'history': [project],
      'operations': <String, dynamic>{},
    };
    await _save(owner, data);
    return {'project': project};
  }

  Json _projectSummary(Json project) => {
    for (final key in ['id', 'name', 'revision']) key: project[key],
  };

  Json _page(List<Json> rows, Json args, String key) {
    final offset = _studioInt(args['offset'] ?? 0, 'offset', 0, 0x7fffffff);
    final limit = _studioInt(args['limit'] ?? 20, 'limit', 1, 50);
    final result = rows.skip(offset).take(limit).toList();
    return {
      key: result,
      'total': rows.length,
      'offset': offset,
      'limit': limit,
      'next_offset': offset + result.length < rows.length
          ? offset + result.length
          : null,
    };
  }

  Json _listProjects(Json data, Json args) {
    final query = _string(args['query']).toLowerCase();
    final projects =
        _projects(data).values
            .cast<Json>()
            .map(_snapshot)
            .where(
              (project) =>
                  _string(project['name']).toLowerCase().contains(query),
            )
            .toList()
          ..sort(
            (a, b) =>
                _string(b['updated_at']).compareTo(_string(a['updated_at'])),
          );
    return _page(projects.map(_projectSummary).toList(), args, 'projects');
  }

  Future<Json> _read(Json data, Json project, Json args) async {
    if (!args.containsKey('section')) {
      final missing = <Json>[];
      for (final asset in _studioRows(project['assets'], 'assets')) {
        if (await _lookupFile(data, _studioRelative(asset['path'])) == null) {
          missing.add({'asset_id': asset['id'], 'path': asset['path']});
        }
      }
      return {
        'project': project,
        'expired_artifacts': missing,
        'artifacts_message': missing.isEmpty ? '' : '部分音频文件已不可用，工程结构仍保留。',
      };
    }
    final section = _studioText(args['section'], 'section');
    const sections = ['tracks', 'assets', 'tempo_map', 'sections', 'metadata'];
    final index = {
      for (final field in [
        'id',
        'name',
        'revision',
        'sample_rate',
        'channels',
        'ppq',
        'created_at',
        'updated_at',
      ])
        field: project[field],
      'counts': {
        for (final field in sections.take(4))
          field: (project[field] as List).length,
      },
    };
    final result = {'project': index, 'section': section};
    if (section == 'overview') return {...result, 'read_sections': sections};
    if (section == 'metadata') {
      return result..['project'] = {...index, 'metadata': project['metadata']};
    }
    if (!sections.contains(section)) {
      throw const _StudioIssue(
        'invalid_project_section',
        '请选择 overview/tracks/assets/tempo_map/sections/metadata。',
      );
    }
    final ids = _studioList(
      args['ids'] ?? [],
      'ids',
    ).map((e) => _studioText(e, 'ids')).toSet();
    final text = _string(args['query']).toLowerCase();
    final detail = _studioBool(
      args['include_details'] ?? false,
      'include_details',
    );
    final matching = _studioRows(project[section], section)
        .where(
          (row) =>
              (ids.isEmpty || ids.contains(row['id'])) &&
              (_string(row['name']).toLowerCase().contains(text) ||
                  _string(row['label']).toLowerCase().contains(text)),
        )
        .toList();
    final page = _page(
      detail ? matching : matching.map(_shortRow).toList(),
      args,
      section,
    );
    index[section] = page.remove(section);
    return {...result, ...page, 'include_details': detail};
  }

  Json _shortRow(Json row) => {
    for (final entry in row.entries)
      if (entry.value is List)
        '${entry.key}_count': (entry.value as List).length
      else if (entry.key == 'metadata' && entry.value is Json)
        'metadata': {
          for (final field in (entry.value as Json).entries)
            if (field.key == 'tags' ||
                (field.value is! Map && field.value is! List))
              field.key: field.value,
        }
      else if (entry.value is! Map)
        entry.key: entry.value,
  };

  void _revision(Json project, int expected) {
    if (project['revision'] != expected) {
      throw _StudioIssue(
        'revision_conflict',
        '工程修订已变化。',
        repair: 'read_project_and_rebase',
        details: {
          'expected_revision': expected,
          'actual_revision': project['revision'],
        },
      );
    }
  }

  Never _idConflict() => throw const _StudioIssue(
    'operation_id_conflict',
    '此操作 ID 已用于不同请求。',
    repair: 'use_new_operation_id_for_changed_request',
  );

  Future<Json> _edit(
    String owner,
    Json data,
    Json entry,
    String tool,
    int expected,
    String operation,
    Json args,
  ) async {
    final records = _studioObject(entry['operations'], 'operations');
    final payload = _studioCanonical({
      'tool': tool,
      'expected_revision': expected,
      'arguments': args,
    });
    if (records[operation] case final Json prior) {
      if (prior['request'] != payload) _idConflict();
      return _studioObject(prior['result'], 'result');
    }
    final previous = _snapshot(entry);
    _revision(previous, expected);
    final history = _studioList(entry['history'], 'history');
    var position = entry['position'] as int;
    var project = previous;
    var changed = false;
    if (tool == 'undo_project_ops' || tool == 'redo_project_ops') {
      final next = position + (tool == 'undo_project_ops' ? -1 : 1);
      if (next >= 0 && next < history.length) {
        project = _studioCopy(history[next] as Json);
        position = next;
        changed = true;
      }
    } else {
      final List<Json> ops;
      if (tool == 'apply_job_result') {
        final job = _job(data, args['job_id']);
        if (job['record_expired'] == true) {
          throw const _StudioIssue(
            'job_record_expired',
            '作业记录已按 24 小时规则回收，请读取工程并用新操作 ID 发起作业。',
            repair: 'read_project_and_start_new_job',
          );
        }
        if (job['project_id'] != previous['id'] ||
            job['state'] != 'completed') {
          throw const _StudioIssue('invalid_job_result', '只能应用当前工程已完成作业的结果。');
        }
        if (job['expected_revision'] != expected) {
          throw const _StudioIssue(
            'revision_conflict',
            '作业来源修订不同，请重新读取工程。',
            repair: 'read_project_and_rebase',
          );
        }
        final public = await _publicJob(data, job);
        if (public['artifacts_expired'] == true) {
          throw const _StudioIssue(
            'artifacts_expired',
            '成品音频已不可用，请重新制作。',
            repair: 'render_audio_again',
          );
        }
        ops = _studioRows(
          _json(job['result'])['proposed_operations'] ?? [],
          'proposed_operations',
        );
        if (job['tool'] == 'analyze_audio' || job['tool'] == 'detect_slices') {
          for (final op in ops.where((op) => op['type'] == 'update_asset')) {
            final asset = _studioEntity(
              previous['assets'] as List,
              op['asset_id'],
              'asset',
            );
            if (await _lookupFile(data, _studioRelative(asset['path'])) ==
                null) {
              throw const _StudioIssue('artifact_not_found', '所选素材或成品文件已不可用。');
            }
          }
        }
      } else {
        ops = _studioRows(args['operations'], 'operations');
      }
      for (final op in ops.where((op) => op['type'] == 'register_asset')) {
        final ref = _studioRelative(
          _studioObject(op['asset'], 'asset')['path'],
        );
        if (await _lookupFile(data, ref) == null) {
          throw const _StudioIssue('artifact_not_found', '请选择本账号已登记的音频文件。');
        }
      }
      project = _studioApply(previous, ops);
      changed = _studioCanonical(project) != _studioCanonical(previous);
      if (changed) {
        position++;
        history.removeRange(position, history.length);
      }
    }
    if (changed) {
      project['revision'] = _studioInt(expected + 1, 'revision', 1);
      project['updated_at'] = _studioNow();
      entry['project'] = project;
      entry['position'] = position;
      if (tool != 'undo_project_ops' && tool != 'redo_project_ops') {
        history.add(project);
      }
    }
    final result = {
      'project': project,
      'saved_revision': project['revision'],
      'changed': changed,
      'operation_id': operation,
    };
    records[operation] = {'request': payload, 'result': result};
    await _save(owner, data);
    return result;
  }

  Json _listJobs(Json data, Object? id, Json args) {
    final filter = id == null ? '' : _projectId(id);
    final state = _string(args['state']);
    final jobs =
        _jobs(data).values
            .cast<Json>()
            .where(
              (job) =>
                  (filter.isEmpty || job['project_id'] == filter) &&
                  (state.isEmpty || job['state'] == state),
            )
            .toList()
          ..sort(
            (a, b) =>
                _string(b['created_at']).compareTo(_string(a['created_at'])),
          );
    return {
      ..._page(
        jobs
            .map(
              (job) => {
                for (final key in [
                  'job_id',
                  'project_id',
                  'tool',
                  'state',
                  'attempt',
                  'progress',
                  'expected_revision',
                ])
                  key: job[key],
              },
            )
            .toList(),
        args,
        'jobs',
      ),
      'details': '目录状态不查验产物文件，以 get_job 的完整回执为准。',
    };
  }
}

extension _StudioProjectJobs on _StudioProjects {
  Future<void> resume() async {
    final owner = _owner;
    try {
      await _locked(() => _load(owner));
      if (_owner == owner) _kick();
    } on Object {
      /* A failed read stays available to the explicit tools. */
    }
  }

  Future<Json> _publicJob(Json data, Json job) async {
    final result = Json.of(job)
      ..removeWhere(
        (key, _) =>
            const {'arguments', 'identity', 'project_snapshot'}.contains(key),
      );
    final output = _json(job['result']);
    final missing = <String>[];
    for (final ref
        in (output['artifacts'] as List? ?? const []).whereType<String>()) {
      if (await _lookupFile(data, ref) == null) missing.add(ref);
    }
    if (missing.isNotEmpty) {
      result.addAll({
        'state': 'artifacts_expired',
        'artifacts_expired': true,
        'artifacts_available': false,
        'expired_artifacts': missing,
        'message': '成品音频已不可用，请重新制作。',
      });
    } else if (output['artifacts'] is List) {
      result['artifacts_available'] = true;
    }
    return result;
  }

  Future<Json> _submit(
    String owner,
    Json data,
    Json project,
    String tool,
    int revision,
    String operation,
    Json args,
    Track? track,
  ) async {
    final identity = _studioCanonical({
      'arguments': args,
      'track_key': track?.key,
    });
    if (utf8.encode(identity).length > 512 * 1024) {
      throw const _StudioIssue(
        'job_arguments_too_large',
        '作业参数过大，请引用已登记的工程对象。',
      );
    }
    for (final job in _jobs(data).values.cast<Json>()) {
      if (job['project_id'] != project['id'] ||
          job['operation_id'] != operation) {
        continue;
      }
      if (job['tool'] != tool ||
          job['expected_revision'] != revision ||
          job['identity'] != identity) {
        _idConflict();
      }
      return job;
    }
    _revision(project, revision);
    if (utf8.encode(jsonEncode(project)).length > 8 * 1024 * 1024) {
      throw const _StudioIssue('job_snapshot_too_large', '工程快照超过单次作业容量。');
    }
    final effective = Json.of(args);
    if (tool == 'import_audio' && track != null) {
      final uri = Uri.tryParse(track.url);
      if (track.provider != 'local' ||
          uri == null ||
          uri.scheme != 'file' ||
          uri.hasQuery ||
          uri.hasFragment) {
        throw const _StudioIssue('invalid_upload_path', '请选择已导入本机的音频。');
      }
      effective['path'] = await _registerFile(
        data,
        File.fromUri(uri),
        rendered: false,
      );
      effective['name'] ??= track.title.isEmpty ? '导入音频' : track.title;
    }
    final id = _studioId();
    final now = _studioNow();
    final job = <String, dynamic>{
      'job_id': id,
      'project_id': project['id'],
      'expected_revision': revision,
      'operation_id': operation,
      'tool': tool,
      'state': 'queued',
      'attempt': 1,
      'progress': 0,
      'message': '',
      'created_at': now,
      'updated_at': now,
      'cancel_requested': false,
      'result': null,
      'error': null,
      'arguments': effective,
      'identity': identity,
      'project_snapshot': project,
    };
    _jobs(data)[id] = job;
    await _save(owner, data);
    return job;
  }

  void _terminal(Json job, String state, {Json? result, _StudioIssue? error}) {
    job.addAll({
      'state': state,
      'result': result,
      'error': error?.receipt,
      'updated_at': _studioNow(),
      'message': error?.reason ?? '',
      if (state == 'completed') 'progress': 1,
    });
  }

  Future<Json> _cancel(String owner, Json data, Json job) async {
    final state = job['state'];
    if (state == 'queued') {
      _terminal(job, 'cancelled', error: _cancelled);
      await _save(owner, data);
    } else if (state == 'running' && job['cancel_requested'] != true) {
      job.addAll({'cancel_requested': true, 'updated_at': _studioNow()});
      await _save(owner, data);
      final run = _running;
      if (run != null && run.$1 == owner && run.$2 == job['job_id']) {
        _cancelledRequest = run.$3;
        final signal = _workCancellation[run.$3];
        if (signal != null) {
          try {
            await signal.writeAsString('cancelled', flush: true);
          } on FileSystemException {
            /* Terminal state still follows the persisted cancellation. */
          }
        }
        unawaited(
          app
              .studio({'command': 'studio_cancel', 'request_id': run.$3})
              .then<void>((_) {}, onError: (Object _, StackTrace _) {}),
        );
      }
    }
    return _publicJob(data, job);
  }

  Future<Json> _retry(String owner, Json data, Json job, Json args) async {
    if (job['record_expired'] == true) {
      throw const _StudioIssue(
        'job_record_expired',
        '作业记录已按 24 小时规则回收，请读取工程并用新操作 ID 发起作业。',
        repair: 'read_project_and_start_new_job',
      );
    }
    final asked = args.containsKey('expected_attempt')
        ? _studioInt(
            args['expected_attempt'],
            'expected_attempt',
            1,
            0x7fffffff,
          )
        : null;
    final attempt = job['attempt'] as int;
    if (asked != null && attempt == asked + 1) return _publicJob(data, job);
    if (asked != null && attempt != asked) {
      throw _StudioIssue(
        'job_attempt_conflict',
        '作业尝试编号已变化。',
        repair: 'get_job',
        details: {'expected_attempt': asked, 'actual_attempt': attempt},
      );
    }
    final state = job['state'];
    if (state == 'queued' || state == 'running') {
      if (asked != null) {
        throw const _StudioIssue(
          'job_attempt_still_active',
          '指定作业仍在排队或运行。',
          repair: 'get_job',
        );
      }
      return _publicJob(data, job);
    }
    final retryable =
        _json(_json(job['error'])['failure'])['retryable'] == true;
    if (attempt == 0x7fffffff ||
        (!const {'cancelled', 'interrupted'}.contains(state) &&
            !(state == 'failed' && retryable))) {
      throw const _StudioIssue(
        'job_not_retryable',
        '当前作业无法使用相同请求重试。',
        repair: 'inspect_existing_job_result',
      );
    }
    _terminal(job, 'queued');
    job.addAll({
      'attempt': attempt + 1,
      'progress': 0,
      'cancel_requested': false,
    });
    await _save(owner, data);
    return _publicJob(data, job);
  }

  void _kick() {
    if (_draining) return;
    _draining = true;
    unawaited(_drain());
  }

  Future<void> _drain() async {
    try {
      while (true) {
        final owner = _owner;
        final work = await _locked(() async {
          final data = await _load(owner);
          if (owner != _owner) return null;
          final job = _jobs(data).values
              .cast<Json>()
              .where((row) => row['state'] == 'queued')
              .firstOrNull;
          if (job == null) return null;
          final id = job['job_id'] as String;
          final request = 'studio-$id-${job['attempt']}';
          job.addAll({'state': 'running', 'updated_at': _studioNow()});
          await _save(owner, data);
          _running = (owner, id, request);
          // Rendering reads the submitted snapshot and file registry only.
          return (<String, dynamic>{'files': _files(data)}, job, request);
        });
        if (work == null) {
          if (owner != _owner) continue;
          break;
        }
        final (data, job, request) = work;
        final priorFiles = _files(data).keys.toSet();
        Json? result;
        _StudioIssue? failure;
        try {
          if (owner != _owner) {
            throw const _StudioIssue(
              'job_interrupted',
              '账号已切换。',
              retryable: true,
            );
          }
          result = await _perform(data, job, request);
          result.addAll({
            'source_revision': job['expected_revision'],
            'applied_revision': null,
          });
          if (utf8.encode(jsonEncode(result)).length > 4 * 1024 * 1024) {
            throw const _StudioIssue('job_result_too_large', '作业回执超过制作容量。');
          }
        } on _StudioIssue catch (issue) {
          failure = issue;
        } on ArgumentError {
          failure = const _StudioIssue(
            'invalid_job_arguments',
            '参数或素材不适用于此操作。',
          );
        } on StateError {
          failure = const _StudioIssue(
            'studio_source_unavailable',
            '无法读取可编辑的音频。',
            repair: 'reference_registered_assets',
          );
        } on BridgeException catch (issue) {
          failure = issue.code == 'cancelled'
              ? _cancelled
              : const _StudioIssue(
                  'native_studio_failed',
                  '原生音频处理没有返回可用结果。',
                  retryable: true,
                );
        } on Object {
          failure = const _StudioIssue(
            'local_studio_failed',
            '本机制作未能完成。',
            retryable: true,
          );
        }
        final added = {
          for (final entry in _files(data).entries)
            if (!priorFiles.contains(entry.key)) entry.key: entry.value,
        };
        var committed = false;
        try {
          await _locked(() async {
            final current = await _load(owner);
            final row = _job(current, job['job_id']);
            if (row['state'] != 'running' || row['attempt'] != job['attempt']) {
              return;
            }
            final interrupted = failure?.code == 'job_interrupted';
            final cancelled =
                row['cancel_requested'] == true ||
                failure?.code == 'job_cancelled';
            if (cancelled) {
              _terminal(row, 'cancelled', error: _cancelled);
            } else if (failure != null) {
              _terminal(
                row,
                interrupted ? 'interrupted' : 'failed',
                error: failure,
              );
            } else {
              _files(current).addAll(added);
              _terminal(row, 'completed', result: result);
            }
            await _save(owner, current);
            committed = row['state'] == 'completed';
          });
        } finally {
          if (!committed) {
            for (final ref in added.keys.where(
              (key) => key.startsWith('renders/'),
            )) {
              final file = await _lookupFile(data, ref);
              if (file != null) {
                try {
                  await file.delete();
                } on FileSystemException {
                  /* The output was already removed. */
                }
              }
            }
          }
        }
        _running = null;
        _cancelledRequest = null;
      }
    } on Object {
      // Reload next time a tool opens this account, so an uncommitted job is visible as interrupted.
      final run = _running;
      if (run != null) _hydrated.remove(run.$1);
    } finally {
      _running = null;
      _cancelledRequest = null;
      _draining = false;
    }
  }

  static const _cancelled = _StudioIssue(
    'job_cancelled',
    '制作作业已取消。',
    repair: 'retry_job',
    retryable: true,
  );

  Future<Directory> _mediaRoot(String root) async {
    final folder = root == 'renders'
        ? await getApplicationDocumentsDirectory()
        : await getApplicationSupportDirectory();
    return root == 'renders' ? Directory('${folder.path}/Pipo Studio') : folder;
  }

  Future<String> _registerFile(
    Json data,
    File file, {
    required bool rendered,
  }) async {
    if (!file.isAbsolute || !await file.exists() || await file.length() <= 0) {
      throw const _StudioIssue('artifact_not_found', '制作音频文件不存在。');
    }
    final candidate = await file.resolveSymbolicLinks();
    final stat = await file.stat();
    final directories = rendered ? ['renders'] : ['media', 'renders'];
    for (final root in directories) {
      final base = await _mediaRoot(root);
      if (!await base.exists()) continue;
      final canonical = await base.resolveSymbolicLinks();
      final prefix = '$canonical${Platform.pathSeparator}';
      if (!candidate.startsWith(prefix)) continue;
      final relative = _studioPosixPath(candidate.substring(prefix.length));
      final format = relative.split('.').last.toLowerCase();
      if (!(rendered && const {'zip', 'cue', 'json'}.contains(format)) &&
          !const {
            'wav',
            'mp3',
            'aiff',
            'aif',
            'flac',
            'm4a',
            'aac',
            'ogg',
            'opus',
            'caf',
            'mp4',
            'alac',
          }.contains(format)) {
        continue;
      }
      final registry = _files(data);
      for (final row in registry.entries) {
        final stored = _json(row.value);
        if (stored['root'] == root &&
            stored['relative'] == relative &&
            stored['bytes'] == stat.size &&
            stored['mtime_ms'] == stat.modified.millisecondsSinceEpoch) {
          return row.key;
        }
      }
      final ref = '${rendered ? 'renders' : 'media'}/${_studioId()}.$format';
      registry[ref] = {
        'root': root,
        'relative': relative,
        'bytes': stat.size,
        'mtime_ms': stat.modified.millisecondsSinceEpoch,
      };
      return ref;
    }
    throw const _StudioIssue('invalid_artifact_path', '请选择应用已保存的本地音频。');
  }

  Future<File?> _lookupFile(Json data, String path) async {
    final record = _json(_files(data)[path]);
    final root = _string(record['root']);
    if (record.isEmpty || !const {'media', 'renders'}.contains(root)) {
      return null;
    }
    try {
      final base = await _mediaRoot(root);
      final relative = _studioRelative(record['relative']);
      final file = File('${base.path}/$relative');
      if (!await file.exists() || await file.length() <= 0) return null;
      final stat = await file.stat();
      if (stat.size != record['bytes'] ||
          stat.modified.millisecondsSinceEpoch != record['mtime_ms']) {
        return null;
      }
      final canonical = await file.resolveSymbolicLinks();
      final parent = await base.resolveSymbolicLinks();
      return canonical.startsWith('$parent${Platform.pathSeparator}')
          ? File(canonical)
          : null;
    } on FileSystemException {
      return null;
    }
  }

  Future<List<Track>> artifactTracks(Json receipt) async {
    final id = _string(_json(receipt['result'])['job_id']);
    if (receipt['ok'] != true || id.isEmpty) return <Track>[];
    final owner = _owner;
    return _locked(() async {
      final data = await _load(owner);
      if (owner != _owner) return <Track>[];
      final stored = _json(_jobs(data)[id]);
      if (stored['state'] != 'completed') return <Track>[];
      final result = _json(stored['result']);
      final rows = (result['outputs'] as List? ?? const []).whereType<Json>();
      final tracks = <Track>[];
      for (final row in rows) {
        final ref = _string(row['path']);
        final file = await _lookupFile(data, ref);
        if (file != null) {
          tracks.add(
            Track(
              id: ref,
              title: _string(row['name']),
              provider: 'local',
              url: file.uri.toString(),
              durationMs: _studioInt(row['durationMs'] ?? 0, 'durationMs'),
            ),
          );
        }
      }
      return owner == _owner ? tracks : <Track>[];
    });
  }
}

typedef _LegacyImport = ({int frames, int rate, int channels});

extension _StudioProjectWork on _StudioProjects {
  // Older compressed imports were measured on a millisecond-rounded timeline.
  // Only use that timeline for the exact file version verified by _lookupFile.
  _LegacyImport? _legacyImport(Json data, Json asset) {
    final ref = _studioRelative(asset['path']);
    if (ref.toLowerCase().endsWith('.wav')) return null;
    final metadata = asset['metadata'];
    if (metadata is! Json || metadata.containsKey('frame_basis')) return null;
    final original = metadata['original'];
    final registered = _files(data)[ref];
    if (original is! Json ||
        registered is! Json ||
        original['path'] != ref ||
        original['bytes'] != registered['bytes'] ||
        original['mtime_ms'] != registered['mtime_ms']) {
      return null;
    }
    return (
      frames: _studioInt(asset['frames'], 'asset.frames', 1),
      rate: _studioInt(asset['sample_rate'], 'asset.sample_rate', 8000, 384000),
      channels: _studioInt(asset['channels'], 'asset.channels', 1, 2),
    );
  }

  Future<Json> _perform(Json data, Json job, String request) async {
    final project = _studioObject(job['project_snapshot'], 'project_snapshot');
    final args = _studioObject(job['arguments'], 'arguments');
    final tool = _studioText(job['tool'], 'tool');
    if (_studioProjectArchiveTools.contains(tool)) {
      return _projectOutput(data, project, args, tool, request);
    }
    if (tool == 'import_audio') {
      return _importAudio(data, project, args, request);
    }
    if (const {
      'search_assets',
      'preview_asset',
      'tag_assets',
      'remove_assets',
    }.contains(tool)) {
      return _assetJob(data, project, tool, args);
    }
    if (tool == 'edit_audio_clips' || tool == 'edit_stems') {
      final ops = tool == 'edit_audio_clips'
          ? _clipEdits(project, args)
          : await _stemEdits(data, project, args);
      _studioApply(project, ops);
      return _proposed(ops);
    }
    final id = args['asset_id'];
    final asset =
        id == null &&
            const {
              'measure_audio',
              'normalize_master',
              'analyze_render_audio',
            }.contains(tool)
        ? null
        : _studioEntity(project['assets'] as List, id, 'asset');
    final ref = _studioRelative(asset?['path'] ?? args['path']);
    final file = await _lookupFile(data, ref);
    if (file == null) {
      throw const _StudioIssue('artifact_not_found', '所选素材或成品文件已不可用。');
    }
    final base = <String, dynamic>{'input': file.path, 'request_id': request};
    if (args['start_frame'] != null || args['startFrame'] != null) {
      base['source_start_frame'] = _studioInt(
        args['start_frame'] ?? args['startFrame'],
        'start_frame',
      );
    }
    if (args['frame_count'] != null) {
      base['source_frame_count'] = _studioInt(
        args['frame_count'],
        'frame_count',
        1,
      );
    }
    if (asset != null) {
      final legacy = _legacyImport(data, asset);
      if (legacy != null) base['legacy_import'] = legacy;
      final frames = _studioInt(asset['frames'], 'asset.frames');
      final start = base['source_start_frame'] as int? ?? 0;
      _studioInt(start, 'start_frame', 0, frames - 1);
      if (base['source_frame_count'] case final int count) {
        _studioInt(count, 'frame_count', 1, frames - start);
      }
    }
    if (tool == 'get_waveform') {
      base['bins'] = _studioInt(args['bins'] ?? 120, 'bins', 1, 1200);
      return _proposed([], payload: await _engine(tool, base));
    }
    if (tool == 'analyze_audio') {
      final start = base['source_start_frame'] as int? ?? 0;
      final count =
          base['source_frame_count'] as int? ??
          (asset!['frames'] as int) - start;
      final metadata = _json(asset!['metadata']);
      final prior = _json(metadata['analysis']);
      final stat = await file.stat();
      final identity = {
        // Older reports could originate from the shared native track 0 cache.
        'path': ref,
        'bytes': stat.size,
        'mtime_ms': stat.modified.millisecondsSinceEpoch,
        'start_frame': start,
        'frame_count': count,
      };
      if (args['reuse_existing'] != false &&
          _studioCanonical(prior['source']) == _studioCanonical(identity)) {
        return _proposed([], payload: {'analysis': prior, 'reused': true});
      }
      File? trim;
      try {
        if (start != 0 || count != asset['frames']) {
          trim = await _trim(base);
        }
        final analysis = await _engine('audio_get_features', {
          'path': trim?.path ?? file.path,
          'requestId': request,
        });
        final report = {...analysis, 'source': identity};
        return _proposed(
          [
            _metadataOp(asset, {...metadata, 'analysis': report}),
          ],
          payload: {'analysis': report},
        );
      } finally {
        await _dropTrim(trim);
      }
    }
    if (tool == 'stretch_pitch' || tool == 'time_stretch') {
      final transformed = await _engine('stretch_pitch', {
        ...base,
        'speed': args['speed'] ?? 1,
        'pitch_semitones': args['pitch_semitones'] ?? 0,
        'preserve_formants': args['preserve_formants'] ?? true,
        if (args.containsKey('warp_markers'))
          'warp_markers': args['warp_markers'],
      });
      return _renderResult(data, transformed, name: '变速或移调');
    }
    if (tool == 'separate_stems') {
      if (args['model_id'] case final String model) base['model_id'] = model;
      final separated = await _engine(tool, base);
      final stems = _studioRows(separated['stems'], 'stems');
      if (stems.length != 4 ||
          stems.map((row) => row['stem']).toSet().length != 4) {
        throw const _StudioIssue('invalid_job_result', '未取得完整四声部分轨。');
      }
      final ops = <Json>[], outputs = <Json>[], rows = <Json>[];
      for (final row in stems) {
        final ref = await _registerFile(
          data,
          File(_studioText(row['path'], 'path')),
          rendered: true,
        );
        final label = _string(_json(row['track'])['title']);
        final asset = _outputAsset(
          separated,
          ref,
          label,
          metadata: {
            'stem_group': separated['stem_group'],
            'stem': row['stem'],
          },
        );
        ops.add({'type': 'register_asset', 'asset': asset});
        outputs.add(_outputRow(asset));
        rows.add({
          'asset_id': asset['id'],
          'stem': row['stem'],
          'path': ref,
          'levels': row['levels'],
        });
      }
      return _proposed(
        ops,
        outputs: outputs,
        payload: {
          'backend': separated['backend'],
          'model_id': separated['model_id'],
          'stem_group': separated['stem_group'],
          'stems': rows,
        },
      );
    }
    if (tool == 'detect_slices') {
      final mode = _string(args['mode']).isEmpty
          ? 'transient'
          : _string(args['mode']);
      base['mode'] = mode;
      if (args.containsKey('parts')) base['parts'] = args['parts'];
      final automatic = mode == 'beat' || mode == 'transient';
      final markers = args['markers'];
      if (args.containsKey('markers') &&
          !(automatic && markers is List && markers.isEmpty)) {
        base['markers'] = markers;
      }
      if (automatic && !base.containsKey('markers')) {
        final analysis = _json(_json(asset!['metadata'])['analysis']);
        final row = analysis[mode == 'beat' ? 'beats' : 'onsets'];
        final items = row is List
            ? row
            : (_json(row)['items'] as List? ?? const []);
        final first = base['source_start_frame'] as int? ?? 0;
        final end =
            first +
            (base['source_frame_count'] as int? ??
                (asset['frames'] as int) - first);
        final points =
            items
                .whereType<Json>()
                .map((item) => item['source_frame'])
                .whereType<int>()
                .where((frame) => frame > first && frame < end)
                .toSet()
                .toList()
              ..sort();
        if (points.isNotEmpty) {
          base['markers'] = points.take(4095).toList();
        } else {
          // Apple acoustic reports store the measured range, not a beat grid.
          // Only derive missing markers for an applied report of this file.
          final measured = _json(analysis['source']);
          final registered = _json(_files(data)[ref]);
          final start = measured['start_frame'],
              count = measured['frame_count'];
          if (row != null ||
              analysis['durationS'] is! num ||
              (measured.containsKey('path') && measured['path'] != ref) ||
              measured['bytes'] != registered['bytes'] ||
              measured['mtime_ms'] != registered['mtime_ms'] ||
              start is! int ||
              count is! int ||
              start < 0 ||
              count <= 0 ||
              start + count > (asset['frames'] as int) ||
              start >= end ||
              start + count <= first) {
            throw const _StudioIssue(
              'slice_analysis_missing',
              '选区没有可用拍点或起音候选。',
              repair: 'analyze_audio_then_apply_job_result',
            );
          }
          base['analysis_start_frame'] = start;
          base['analysis_frame_count'] = count;
          base['snap_zero'] = _studioBool(
            args['snap_zero'] ?? true,
            'snap_zero',
          );
        }
      }
      final sliced = await _engine(tool, base);
      final items = [
        for (final row in _studioRows(sliced['slices'], 'slices'))
          {
            'id': _studioId(),
            'source_start_frame': row['start_frame'],
            'source_frame_count': row['frame_count'],
          },
      ];
      if (items.isEmpty) {
        throw const _StudioIssue('slice_analysis_missing', '选区没有可用拍点或起音候选。');
      }
      final metadata = {
        ..._json(asset!['metadata']),
        'slices': {
          'mode': mode,
          'items': items,
          'start_frame': sliced['source_start_frame'],
          'frame_count': sliced['source_frame_count'],
          'requires_review': const {
            'beat',
            'transient',
            'lyrics',
          }.contains(mode),
        },
      };
      return _proposed(
        [_metadataOp(asset, metadata)],
        payload: {'slices': items},
      );
    }
    const engineOptions = {
      'repair_audio': [
        'operations',
        'hum_hz',
        'deess_threshold_db',
        'gate_threshold_db',
      ],
      'normalize_master': [
        'target_lufs',
        'target_true_peak_dbtp',
        'target_lra_lu',
        'sample_rate',
        'bit_depth',
        'dither',
        'prefer_linear',
      ],
    };
    for (final key in engineOptions[tool] ?? const <String>[]) {
      if (args.containsKey(key)) base[key] = args[key];
    }
    final result = await _engine(tool, base);
    if (tool == 'repair_audio' || tool == 'normalize_master') {
      return _renderResult(
        data,
        result,
        name: tool == 'repair_audio' ? '修复音频' : '响度标准化',
      );
    }
    return _proposed([], payload: result);
  }

  Future<Json> _engine(String tool, Json args) async {
    // Cancellation may arrive between the trim, analysis and render stages.
    if (_cancelledRequest != null &&
        _cancelledRequest == (args['request_id'] ?? args['requestId'])) {
      throw _StudioProjectJobs._cancelled;
    }
    final result = await app.studio({'command': tool, ...args});
    if (result['ok'] == false) {
      throw const _StudioIssue('studio_processing_failed', '未生成可确认的音频结果。');
    }
    return result;
  }

  Future<Json> _assetJob(
    Json data,
    Json project,
    String tool,
    Json args,
  ) async {
    final assets = _studioRows(project['assets'], 'assets');
    if (tool == 'preview_asset') {
      final asset = _studioEntity(assets, args['asset_id'], 'asset');
      final ref = _studioRelative(asset['path']);
      if (await _lookupFile(data, ref) == null) {
        throw const _StudioIssue('artifact_not_found', '素材音频文件已不可用。');
      }
      return _proposed(
        [],
        outputs: [_outputRow(asset)],
        payload: {'path': ref, 'asset_id': asset['id']},
      );
    }
    if (tool == 'search_assets') {
      final query = _string(args['query']).toLowerCase();
      final tags = _studioList(
        args['tags'] ?? [],
        'tags',
      ).map((tag) => _studioText(tag, 'tags').toLowerCase()).toSet();
      final favorite = _studioBool(
        args['favorite_only'] ?? false,
        'favorite_only',
      );
      final detail = _studioBool(
        args['include_details'] ?? false,
        'include_details',
      );
      final filterBpm = args['bpm_min'] != null || args['bpm_max'] != null;
      final low = _studioNumber(args['bpm_min'] ?? 0, 'bpm_min');
      final high = _studioNumber(args['bpm_max'] ?? 1000, 'bpm_max');
      if (low < 0 || high < low) _studioInvalid('bpm', '范围必须为非负数且上限不小于下限');
      final key = _string(args['key']).toLowerCase();
      final offset = _studioInt(args['offset'] ?? 0, 'offset', 0, 0x7fffffff);
      final limit = _studioInt(args['limit'] ?? 20, 'limit', 1, 200);
      final hits = assets.where((asset) {
        final meta = _json(asset['metadata']);
        final stored = (meta['tags'] as List? ?? const [])
            .whereType<String>()
            .map((tag) => tag.toLowerCase())
            .toSet();
        final fields = [
          _string(asset['name']),
          _string(meta['name']),
          _string(meta['timbre']),
          ...stored,
        ];
        if (!fields.any((term) => term.toLowerCase().contains(query)) ||
            !stored.containsAll(tags) ||
            (favorite && meta['favorite'] != true)) {
          return false;
        }
        final analysis = _json(meta['analysis']);
        final bpm = _json(analysis['bpm'])['value'] ?? analysis['bpm'];
        final note = _json(analysis['key'])['value'] ?? analysis['key'];
        return (!filterBpm || bpm is num && bpm >= low && bpm <= high) &&
            (key.isEmpty || _string(note).toLowerCase() == key);
      }).toList();
      final rows = <Json>[];
      for (final asset in hits.skip(offset).take(limit)) {
        final available =
            await _lookupFile(data, _studioRelative(asset['path'])) != null;
        rows.add({
          ...(detail ? asset : _shortRow(asset)),
          'available': available,
          'failure': available
              ? null
              : {'code': 'artifact_not_found', 'message': '素材音频文件已不可用。'},
          'duration_seconds':
              (asset['frames'] as num) / (asset['sample_rate'] as num),
        });
      }
      return _proposed(
        [],
        payload: {
          'assets': rows,
          'total_matches': hits.length,
          'offset': offset,
          'limit': limit,
          'next_offset': offset + rows.length < hits.length
              ? offset + rows.length
              : null,
          'include_details': detail,
          'truncated': hits.length > rows.length,
          'scope': 'current_project',
          'status': hits.isEmpty ? 'no_result' : 'success',
        },
      );
    }
    final requested = _studioList(
      args['asset_ids'],
      'asset_ids',
    ).map((id) => _studioText(id, 'asset_id')).toSet();
    if (requested.isEmpty) {
      throw const _StudioIssue('invalid_asset_selection', '请选择至少一个素材。');
    }
    final selected = requested
        .map((id) => _studioEntity(assets, id, 'asset'))
        .toList();
    if (tool == 'tag_assets') {
      final changes = _studioObject(args['metadata'], 'metadata');
      for (final entry in changes.entries) {
        switch (entry.key) {
          case 'tags':
            final tags = _studioList(entry.value, 'tags');
            if (tags.length > 40 ||
                tags.any(
                  (tag) =>
                      tag is! String || tag.trim().isEmpty || tag.length > 60,
                )) {
              _studioInvalid('tags', '最多 40 个标签，每项 1 到 60 个字符');
            }
          case 'favorite':
            _studioBool(entry.value, 'favorite');
          case 'name' || 'timbre' || 'notes':
            if (entry.value is! String ||
                (entry.value as String).length > 2000) {
              _studioInvalid(entry.key, '最多可写 2000 个字符');
            }
          default:
            _studioInvalid('metadata', '支持 tags、favorite、name、timbre 和 notes');
        }
      }
      return _proposed(
        [
          for (final asset in selected)
            _metadataOp(asset, {..._json(asset['metadata']), ...changes}),
        ],
        payload: {'asset_ids': requested.toList()},
      );
    }
    final references = <Json>[];
    void scan(Object? value, String location) {
      if (references.length >= 40) return;
      if (value is Json) {
        for (final entry in value.entries) {
          final path = '$location.${entry.key}';
          if (entry.key == 'asset_id' &&
              requested.contains(entry.value) &&
              references.length < 40) {
            references.add({'asset_id': entry.value, 'reference': path});
          } else {
            scan(entry.value, path);
          }
        }
      } else if (value is List) {
        for (final (index, child) in value.indexed) {
          scan(child, '$location[$index]');
        }
      }
    }

    scan(project['tracks'], 'tracks');
    scan(project['metadata'], 'metadata');
    if (references.isNotEmpty) {
      throw _StudioIssue(
        'asset_in_use',
        '素材仍被工程引用，请先移除相关引用。',
        details: {'references': references},
        repair: 'edit_referencing_objects',
      );
    }
    return _proposed(
      [
        for (final id in requested) {'type': 'remove_asset', 'asset_id': id},
      ],
      payload: {
        'warnings': ['音频文件保留以支持撤销和历史恢复。'],
        'deleted_files': [],
      },
    );
  }

  Future<File> _trim(Json args) async {
    final trim = await _engine('edit_audio_clips', {...args, 'mode': 'trim'});
    final result = File(_studioText(trim['path'], 'path'));
    final root = await _mediaRoot('renders');
    final base = await root.resolveSymbolicLinks();
    final canonical = await result.resolveSymbolicLinks();
    if (!canonical.startsWith('$base${Platform.pathSeparator}')) {
      throw const _StudioIssue('invalid_artifact_path', '制作文件位置无效。');
    }
    return File(canonical);
  }

  Future<void> _dropTrim(File? file) async {
    if (file == null) return;
    try {
      await file.delete();
    } on FileSystemException {
      /* The temporary trim was already removed. */
    }
  }

  Future<Json> _importAudio(
    Json data,
    Json project,
    Json args,
    String request,
  ) async {
    final ref = _studioRelative(args['path']);
    final file = await _lookupFile(data, ref);
    if (file == null) {
      throw const _StudioIssue('invalid_upload_path', '请选择已导入本机的音频。');
    }
    final create = _studioBool(args['create_track'] ?? false, 'create_track');
    final target = _string(args['track_id']);
    if ((create && target.isNotEmpty) ||
        (!create &&
            target.isEmpty &&
            (args.containsKey('start_tick') ||
                args.containsKey('track_name')))) {
      throw const _StudioIssue('invalid_import_track', '请选择一个现有音轨或创建新音轨。');
    }
    if (target.isNotEmpty) _editableTrack(project, target);
    final stat = await file.stat();
    final version = {
      'path': ref,
      'bytes': stat.size,
      'mtime_ms': stat.modified.millisecondsSinceEpoch,
    };
    final current = _studioRows(project['assets'], 'assets')
        .where(
          (asset) =>
              _studioCanonical(_json(asset['metadata'])['original']) ==
              _studioCanonical(version),
        )
        .firstOrNull;
    final usePrior = args['reuse_existing'] != false && current != null;
    final name = _string(args['name']).isEmpty ? '导入音频' : _string(args['name']);
    final Json asset = usePrior
        ? current
        : _outputAsset(
            await _engine('measure_audio', {
              'input': file.path,
              'request_id': request,
            }),
            ref,
            name,
            metadata: {
              'original': version,
              if (!ref.toLowerCase().endsWith('.wav')) 'frame_basis': 'decoded',
            },
          );
    final ops = <Json>[
      if (!usePrior) {'type': 'register_asset', 'asset': asset},
    ];
    if (create || target.isNotEmpty) {
      final trackId = create ? _studioId() : target;
      final start = _studioInt(
        args['start_tick'] ?? 0,
        'start_tick',
        0,
        100000000,
      );
      if (create) {
        ops.add({
          'type': 'add_track',
          'track': {
            'id': trackId,
            'kind': 'audio',
            'name': _string(args['track_name']).isEmpty
                ? name
                : _string(args['track_name']),
          },
        });
      }
      ops.add({
        'type': 'add_clip',
        'track_id': trackId,
        'clip': _buildClip(project, asset, start),
      });
    }
    _studioApply(project, ops);
    return _proposed(
      ops,
      outputs: [_outputRow(asset)],
      payload: {'asset': asset, 'reused': usePrior},
    );
  }

  Json _outputAsset(
    Json result,
    String ref,
    String name, {
    Json metadata = const {},
  }) => {
    'id': _studioId(),
    'name': name,
    'path': ref,
    'sample_rate': _studioInt(
      result['sample_rate'] ?? result['sampleRate'],
      'sample_rate',
      1,
    ),
    'channels': _studioInt(result['channels'], 'channels', 1),
    'frames': _studioInt(result['frames'], 'frames', 1),
    'metadata': metadata,
  };

  Json _outputRow(Json asset) => {
    'asset_id': asset['id'],
    'path': asset['path'],
    'name': asset['name'],
    'durationMs':
        ((asset['frames'] as int) * 1000 / (asset['sample_rate'] as int))
            .round(),
  };

  Json _metadataOp(Json asset, Json metadata) => {
    'type': 'update_asset',
    'asset_id': asset['id'],
    'changes': {'metadata': metadata},
  };

  Future<Json> _renderResult(
    Json data,
    Json output, {
    required String name,
  }) async {
    final ref = await _registerFile(
      data,
      File(_studioText(output['path'], 'path')),
      rendered: true,
    );
    final asset = _outputAsset(output, ref, name);
    final payload = Json.of(output)
      ..remove('track')
      ..['path'] = ref;
    return _proposed(
      [
        {'type': 'register_asset', 'asset': asset},
      ],
      outputs: [_outputRow(asset)],
      payload: {...payload, 'asset': asset},
    );
  }

  Json _proposed(
    List<Json> ops, {
    List<Json> outputs = const [],
    Json payload = const {},
  }) => {
    ...payload,
    'proposed_operations': ops,
    'requires_apply': ops.isNotEmpty,
    'outputs': outputs,
    'artifacts': outputs.map((row) => row['path']).toSet().toList(),
  };

  Json _editableTrack(Json project, Object? id) {
    final track = _studioEntity(project['tracks'] as List, id, 'track');
    if (track['locked'] == true) {
      throw const _StudioIssue('track_locked', '请先解除音轨锁定。');
    }
    if (track['kind'] != 'audio') {
      throw const _StudioIssue('invalid_track_kind', '请选择音频轨道。');
    }
    return track;
  }

  int _lengthAt(Json project, int tick, double seconds) {
    final tempo = _studioRows(project['tempo_map'], 'tempo_map');
    var at = tick;
    for (final (index, point) in tempo.indexed) {
      final next = index + 1 < tempo.length
          ? tempo[index + 1]['tick'] as int
          : null;
      if (next != null && at >= next) continue;
      final ticksPerSecond = (point['bpm'] as num) * 16;
      if (next == null || seconds * ticksPerSecond < next - at) {
        final span = seconds * ticksPerSecond;
        if (!span.isFinite || span > _studioMaxInt - at) {
          _studioInvalid('clip.length_ticks', '时间范围过大');
        }
        return math.max(1, at - tick + span.round());
      }
      seconds -= (next - at) / ticksPerSecond;
      at = next;
    }
    return 1;
  }

  Json _buildClip(Json project, Json asset, int tick, [Json patch = const {}]) {
    final frames = asset['frames'] as int;
    final first = _studioInt(
      patch['source_start_frame'] ?? 0,
      'source_start_frame',
      0,
      frames - 1,
    );
    final size = _studioInt(
      patch['source_frame_count'] ?? frames - first,
      'source_frame_count',
      1,
      frames - first,
    );
    final rate = _studioNumber(patch['playback_rate'] ?? 1, 'playback_rate');
    if (rate < .25 || rate > 4) {
      _studioInvalid('playback_rate', '须在 0.25 到 4 之间');
    }
    final span =
        patch['length_ticks'] ??
        _lengthAt(project, tick, size / (asset['sample_rate'] as int) / rate);
    return {
      ...patch,
      'id': _studioId(),
      'asset_id': asset['id'],
      'start_tick': tick,
      'length_ticks': _studioInt(span, 'length_ticks', 1),
      'source_start_frame': first,
      'source_frame_count': size,
    };
  }

  List<Json> _clipEdits(Json project, Json args) {
    final track = _editableTrack(project, args['track_id']);
    final trackId = track['id'];
    final edits = _studioRows(args['edits'], 'edits');
    if (edits.isEmpty || edits.length > 4096) {
      throw const _StudioIssue('invalid_clip_edits', '一次提供 1–4096 条片段编辑。');
    }
    final ops = <Json>[];
    for (final edit in edits) {
      final mode = edit['mode'] ?? 'add';
      if (mode == 'remove' || mode == 'update') {
        final clip = _studioEntity(
          track['clips'] as List,
          edit['clip_id'],
          'clip',
        );
        ops.add({
          'type': '${mode}_clip',
          'track_id': trackId,
          'clip_id': clip['id'],
          if (mode == 'update')
            'changes': _studioObject(edit['changes'], 'changes'),
        });
        continue;
      }
      if (mode != 'add') {
        throw const _StudioIssue(
          'invalid_clip_edit_mode',
          '片段编辑模式为 add、update、remove。',
        );
      }
      final asset = _studioEntity(
        project['assets'] as List,
        edit['asset_id'],
        'asset',
      );
      final slice = edit['slice_id'] == null
          ? <String, dynamic>{}
          : _studioEntity(
              _studioList(
                _json(_json(asset['metadata'])['slices'])['items'],
                'slices',
              ),
              edit['slice_id'],
              'slice',
            );
      final patch = {...slice, ..._json(edit['clip'])};
      var tick = _studioInt(
        patch['start_tick'] ?? 0,
        'start_tick',
        0,
        100000000,
      );
      final repeat = _studioInt(edit['repeat'] ?? 1, 'repeat', 1, 512);
      final gap = _studioInt(edit['gap_ticks'] ?? 0, 'gap_ticks', 0, 1000000);
      if (ops.length + repeat > 10000) {
        throw const _StudioIssue('clip_edit_budget', '片段数量超出预算，请分批编辑。');
      }
      for (var n = 0; n < repeat; n++) {
        final clip = _buildClip(project, asset, tick, patch);
        ops.add({'type': 'add_clip', 'track_id': trackId, 'clip': clip});
        tick = _studioInt(
          tick + (clip['length_ticks'] as int) + gap,
          'start_tick',
        );
      }
    }
    return ops;
  }

  Future<List<Json>> _stemEdits(Json data, Json project, Json args) async {
    final assets = project['assets'] as List;
    switch (args['mode'] ?? 'place') {
      case 'mix':
        final track = _editableTrack(project, args['track_id']);
        final changes = {
          for (final key in ['mute', 'solo', 'gain_db', 'pan'])
            if (args.containsKey(key)) key: args[key],
        };
        if (changes.isEmpty) {
          throw const _StudioIssue(
            'empty_edit',
            '请指定 mute、solo、gain_db 或 pan。',
          );
        }
        return [
          {'type': 'update_track', 'track_id': track['id'], 'changes': changes},
        ];
      case 'replace':
        final track = _editableTrack(project, args['track_id']);
        final clip = _studioEntity(
          track['clips'] as List,
          args['clip_id'],
          'clip',
        );
        final existing = _studioEntity(assets, clip['asset_id'], 'asset');
        final asset = _studioEntity(assets, args['asset_id'], 'asset');
        if (asset['frames'] != clip['source_frame_count'] ||
            asset['sample_rate'] != existing['sample_rate']) {
          throw const _StudioIssue(
            'replacement_alignment_mismatch',
            '替换素材须具有相同的帧数和采样率。',
          );
        }
        if (await _lookupFile(data, _studioRelative(asset['path'])) == null) {
          throw const _StudioIssue('artifact_not_found', '素材文件已不可用。');
        }
        return [
          {
            'type': 'update_clip',
            'track_id': track['id'],
            'clip_id': clip['id'],
            'changes': {'asset_id': asset['id'], 'source_start_frame': 0},
          },
        ];
      case 'place':
        final ids = _studioList(args['asset_ids'], 'asset_ids');
        if (ids.isEmpty ||
            ids.length > 16 ||
            ids.toSet().length != ids.length) {
          throw const _StudioIssue('invalid_stems', '请选择 1–16 条不同分轨。');
        }
        final stems = ids
            .map((id) => _studioEntity(assets, id, 'asset'))
            .toList();
        final first = stems.first;
        final group = _string(_json(first['metadata'])['stem_group']);
        final tick = _studioInt(
          args['start_tick'] ?? 0,
          'start_tick',
          0,
          100000000,
        );
        final ops = <Json>[];
        for (final asset in stems) {
          final meta = _json(asset['metadata']);
          if (group.isEmpty ||
              meta['stem_group'] != group ||
              _string(meta['stem']).isEmpty ||
              asset['frames'] != first['frames'] ||
              asset['sample_rate'] != first['sample_rate']) {
            throw const _StudioIssue('stem_group_mismatch', '请选择来自同一对齐结果的分轨。');
          }
          if (await _lookupFile(data, _studioRelative(asset['path'])) == null) {
            throw const _StudioIssue('artifact_not_found', '分轨文件已不可用。');
          }
          ops.add({
            'type': 'add_track',
            'track': {
              'id': _studioId(),
              'kind': 'audio',
              'name': asset['name'] ?? '分轨',
              'clips': [_buildClip(project, asset, tick)],
              'metadata': {'stem_group': group, 'stem': meta['stem']},
            },
          });
        }
        return ops;
      default:
        throw const _StudioIssue(
          'invalid_stem_edit',
          '分轨编辑支持 place、mix、replace。',
        );
    }
  }
}
