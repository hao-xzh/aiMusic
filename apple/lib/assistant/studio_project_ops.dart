part of '../assistant.dart';

const _studioMaxInt = 0x7fffffffffffffff;
final _studioUuid = RegExp(r'^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$');
final _studioRandom = math.Random.secure();

String _studioId() {
  final bytes = List.generate(16, (_) => _studioRandom.nextInt(256));
  bytes[6] = (bytes[6] & 15) | 64;
  bytes[8] = (bytes[8] & 63) | 128;
  final hex = bytes
      .map((byte) => byte.toRadixString(16).padLeft(2, '0'))
      .join();
  return '${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}';
}

class _StudioIssue implements Exception {
  const _StudioIssue(
    this.code,
    this.reason, {
    this.details = const {},
    this.repair = 'inspect_job_and_project_before_retry',
    this.retryable = false,
  });
  final String code, reason, repair;
  final Json details;
  final bool retryable;

  Json get receipt => {
    'ok': false,
    'status': 'failed',
    'error_code': code,
    'failure': {
      'code': code,
      'stage': 'apple_local',
      'reason': reason,
      'details': details,
      'retryable': retryable,
      'unchanged_retry_allowed': false,
      'repair_actions': [repair],
    },
  };
}

Never _studioInvalid(String field, String reason) => throw _StudioIssue(
  'invalid_project',
  '$field $reason。',
  details: {'field': field},
);

String _studioText(Object? value, String field) =>
    value is String && value.trim().isNotEmpty
    ? value
    : _studioInvalid(field, '必须为非空字符串');
int _studioInt(
  Object? value,
  String field, [
  int min = 0,
  int max = _studioMaxInt,
]) {
  if (value is! num ||
      !value.isFinite ||
      value != value.truncate() ||
      value < min ||
      value > max) {
    _studioInvalid(field, '必须为范围内的整数');
  }
  return value.toInt();
}

num _studioNumber(Object? value, String field) =>
    value is num && value.isFinite ? value : _studioInvalid(field, '必须为有限数值');
bool _studioBool(Object? value, String field) =>
    value is bool ? value : _studioInvalid(field, '必须为布尔值');
Json _studioObject(Object? value, String field) =>
    value is Json ? value : _studioInvalid(field, '必须为对象');
List<dynamic> _studioList(Object? value, String field) =>
    value is List ? value : _studioInvalid(field, '必须为数组');
List<Json> _studioRows(Object? value, String field) =>
    _studioList(value, field).map((row) => _studioObject(row, field)).toList();
Object? _studioDefault(Json row, String key, Object fallback) =>
    row.putIfAbsent(key, () => fallback);

Object? _studioSorted(Object? value) {
  if (value is Json) {
    final keys = value.keys.toList()..sort();
    return {for (final key in keys) key: _studioSorted(value[key])};
  }
  if (value is List) return value.map(_studioSorted).toList();
  if (value is num && value.isFinite && value == value.truncate()) {
    return value.toInt();
  }
  return value;
}

String _studioCanonical(Object? value) => jsonEncode(_studioSorted(value));
Json _studioCopy(Json value) => jsonDecode(jsonEncode(value)) as Json;
String _studioNow() => DateTime.now().toUtc().toIso8601String();

// Convert native paths only. Project references must already be relative POSIX paths.
String _studioPosixPath(String path) =>
    Platform.isWindows ? path.replaceAll('\\', '/') : path;

String _studioRelative(Object? input) {
  final value = _studioText(input, 'path');
  if (value.contains('\\') ||
      value.contains('\u0000') ||
      RegExp(r'^[A-Za-z]:').hasMatch(value) ||
      value
          .split('/')
          .any((part) => part.isEmpty || part == '.' || part == '..')) {
    _studioInvalid('path', '必须为制作目录内的相对 POSIX 路径');
  }
  return value;
}

Map<String, Json> _studioIndex(Object? value, String field) {
  final result = <String, Json>{};
  for (final row in _studioRows(value, field)) {
    final id = _studioText(row['id'], '$field.id');
    if (result.containsKey(id)) {
      throw _StudioIssue(
        'duplicate_id',
        '对象 ID 已存在。',
        details: {'entity': field, 'id': id},
      );
    }
    result[id] = row;
  }
  return result;
}

Json _newStudioProject(String id, String name, int rate, int channels) {
  final at = _studioNow();
  return {
    'schema_version': 1,
    'id': id,
    'name': name,
    'revision': 0,
    'sample_rate': rate,
    'channels': channels,
    'ppq': 960,
    'created_at': at,
    'updated_at': at,
    'tracks': [],
    'assets': [],
    'sections': [],
    'metadata': <String, dynamic>{},
    'tempo_map': [
      {'tick': 0, 'bpm': 120, 'numerator': 4, 'denominator': 4},
    ],
  };
}

void _studioTimeline(Json item, String field) {
  final start = _studioInt(
    _studioDefault(item, 'start_tick', 0),
    '$field.start_tick',
  );
  _studioInt(
    item['length_ticks'],
    '$field.length_ticks',
    1,
    _studioMaxInt - start,
  );
}

void _validateStudioProject(Json project) {
  _studioText(project['name'], 'name');
  _studioInt(project['revision'], 'revision');
  _studioInt(project['sample_rate'], 'sample_rate', 8000, 384000);
  _studioInt(project['channels'], 'channels', 1, 2);
  final tempo = _studioRows(project['tempo_map'], 'tempo_map');
  if (tempo.isEmpty) _studioInvalid('tempo_map', '必须从 tick 0 开始');
  var prior = -1;
  for (final (index, point) in tempo.indexed) {
    final tick = _studioInt(point['tick'], 'tempo_map.tick');
    if ((index == 0 && tick != 0) || tick <= prior) {
      _studioInvalid('tempo_map.tick', '必须从零开始并严格递增');
    }
    prior = tick;
    if (_studioNumber(point['bpm'], 'tempo_map.bpm') <= 0) {
      _studioInvalid('tempo_map.bpm', '必须为正数');
    }
    _studioInt(_studioDefault(point, 'numerator', 4), 'tempo_map.numerator', 1);
    final denominator = _studioInt(
      _studioDefault(point, 'denominator', 4),
      'tempo_map.denominator',
      1,
    );
    if ((denominator & (denominator - 1)) != 0) {
      _studioInvalid('tempo_map.denominator', '必须为二的幂');
    }
  }

  final assets = _studioIndex(project['assets'], 'assets');
  for (final asset in assets.values) {
    _studioRelative(asset['path']);
    _studioInt(asset['sample_rate'], 'asset.sample_rate', 1, 0x7fffffff);
    _studioInt(asset['channels'], 'asset.channels', 1, 0x7fffffff);
    _studioInt(asset['frames'], 'asset.frames');
    _studioObject(
      _studioDefault(asset, 'metadata', <String, dynamic>{}),
      'asset.metadata',
    );
  }
  final tracks = _studioIndex(project['tracks'], 'tracks');
  for (final track in tracks.values) {
    final kind = _studioText(
      _studioDefault(track, 'kind', 'audio'),
      'track.kind',
    );
    if (!const {'audio', 'bus', 'midi'}.contains(kind)) {
      _studioInvalid('track.kind', '必须为 audio、bus 或历史 midi');
    }
    _studioText(
      _studioDefault(
        track,
        'name',
        '${kind[0].toUpperCase()}${kind.substring(1)}',
      ),
      'track.name',
    );
    for (final clip in _studioIndex(
      _studioDefault(track, 'clips', []),
      'clips',
    ).values) {
      final id = _studioText(clip['asset_id'], 'clip.asset_id');
      final asset = assets[id];
      if (asset == null) _studioInvalid('clip.asset_id', '引用了不存在的素材');
      _studioTimeline(clip, 'clip');
      final frames = _studioInt(asset['frames'], 'asset.frames');
      final sourceStart = _studioInt(
        _studioDefault(clip, 'source_start_frame', 0),
        'clip.source_start_frame',
        0,
        frames,
      );
      _studioInt(
        _studioDefault(clip, 'source_frame_count', frames - sourceStart),
        'clip.source_frame_count',
        1,
        frames - sourceStart,
      );
      if (_studioNumber(
            _studioDefault(clip, 'playback_rate', 1),
            'clip.playback_rate',
          ) <=
          0) {
        _studioInvalid('clip.playback_rate', '必须为正数');
      }
      for (final field in [
        'pitch_semitones',
        'gain_db',
        'fade_in_ms',
        'fade_out_ms',
      ]) {
        final number = _studioNumber(
          _studioDefault(clip, field, 0),
          'clip.$field',
        );
        if (field.startsWith('fade_') && number < 0) {
          _studioInvalid('clip.$field', '不能小于零');
        }
      }
      _studioBool(_studioDefault(clip, 'reverse', false), 'clip.reverse');
    }
    for (final note in _studioIndex(
      _studioDefault(track, 'notes', []),
      'notes',
    ).values) {
      _studioTimeline(note, 'note');
      _studioInt(note['pitch'], 'note.pitch', 0, 127);
      _studioInt(
        _studioDefault(note, 'velocity', 100),
        'note.velocity',
        1,
        127,
      );
      _studioInt(_studioDefault(note, 'channel', 0), 'note.channel', 0, 15);
    }
    for (final field in ['midi_events', 'fx', 'automation', 'sends']) {
      _studioRows(_studioDefault(track, field, []), 'track.$field');
    }
    _studioObject(
      _studioDefault(track, 'instrument', <String, dynamic>{}),
      'track.instrument',
    );
    _studioNumber(_studioDefault(track, 'gain_db', 0), 'track.gain_db');
    final pan = _studioNumber(_studioDefault(track, 'pan', 0), 'track.pan');
    if (pan < -1 || pan > 1) _studioInvalid('track.pan', '必须在 -1 到 1 之间');
    for (final field in ['mute', 'solo']) {
      _studioBool(_studioDefault(track, field, false), 'track.$field');
    }
    if (track.containsKey('locked')) {
      _studioBool(track['locked'], 'track.locked');
    }
    _studioText(_studioDefault(track, 'output', 'master'), 'track.output');
  }

  final edges = <String, Set<String>>{};
  final incoming = {for (final id in tracks.keys) id: 0};
  for (final entry in tracks.entries) {
    if (entry.key == 'master') _studioInvalid('track.id', 'master 为保留名称');
    final targets = <String>{};
    final output = entry.value['output'] as String;
    if (output != 'master') targets.add(output);
    for (final send in _studioRows(entry.value['sends'], 'track.sends')) {
      targets.add(_studioText(send['target_track_id'], 'send.target_track_id'));
      _studioNumber(_studioDefault(send, 'gain_db', 0), 'send.gain_db');
    }
    for (final target in targets) {
      if (!tracks.containsKey(target)) {
        _studioInvalid('track.routing', '引用了不存在的音轨');
      }
      incoming[target] = incoming[target]! + 1;
    }
    edges[entry.key] = targets;
  }
  final ready = [
    for (final row in incoming.entries)
      if (row.value == 0) row.key,
  ];
  for (var i = 0; i < ready.length; i++) {
    for (final target in edges[ready[i]]!) {
      final remaining = incoming[target]! - 1;
      incoming[target] = remaining;
      if (remaining == 0) ready.add(target);
    }
  }
  if (ready.length != tracks.length) {
    throw const _StudioIssue('routing_cycle', '轨道输出和发送形成循环。');
  }

  for (final section in _studioRows(project['sections'], 'sections')) {
    final start = _studioInt(section['start_tick'], 'section.start_tick');
    if (section.containsKey('length_ticks')) {
      _studioInt(
        section['length_ticks'],
        'section.length_ticks',
        1,
        _studioMaxInt - start,
      );
    }
  }
  _studioObject(project['metadata'], 'metadata');
}

int _studioFind(List<dynamic> rows, Object? value, String entity) {
  final id = _studioText(value, '${entity}_id');
  final index = rows.indexWhere((row) => (row as Json)['id'] == id);
  if (index == -1) {
    throw _StudioIssue(
      'entity_not_found',
      '工程中没有指定对象。',
      details: {'entity': entity, 'id': id},
    );
  }
  return index;
}

Json _studioEntity(List<dynamic> rows, Object? value, String entity) =>
    rows[_studioFind(rows, value, entity)] as Json;

void _studioAdd(List<dynamic> rows, Json item, String entity) {
  final id = _studioText(item.putIfAbsent('id', _studioId), '$entity.id');
  if (rows.any((row) => (row as Json)['id'] == id)) {
    throw _StudioIssue(
      'duplicate_id',
      '对象 ID 已存在。',
      details: {'entity': entity, 'id': id},
    );
  }
  rows.add(item);
}

void _studioUpdate(Json item, Json changes) {
  if (changes.containsKey('id')) {
    throw const _StudioIssue('invalid_operation', '对象 ID 不能修改。');
  }
  item.addAll(changes);
}

void _rejectStudioOriginal(Json track) {
  if (track['kind'] == 'midi' ||
      ['notes', 'midi_events'].any(
        (field) => track[field] is List && (track[field] as List).isNotEmpty,
      ) ||
      (track['instrument'] is Json &&
          (track['instrument'] as Json).isNotEmpty)) {
    throw const _StudioIssue(
      'original_production_removed',
      '仅可编辑已有录音，不能创建乐器或 MIDI 内容。',
    );
  }
}

void _studioOp(Json project, Json operation) {
  final kind = _studioText(operation['type'], 'type');
  final tracks = project['tracks'] as List;
  final assets = project['assets'] as List;
  const fields = {
    'set_tempo_map': 'tempo_map',
    'set_sections': 'sections',
    'set_project_metadata': 'metadata',
  };
  if (fields[kind] case final String field) {
    project[field] = operation[field];
    return;
  }
  switch (kind) {
    case 'add_track':
      final track = _studioObject(operation['track'], 'track');
      _rejectStudioOriginal(track);
      track.putIfAbsent('clips', () => []);
      track.putIfAbsent('notes', () => []);
      _studioAdd(tracks, track, 'track');
      return;
    case 'register_asset':
      _studioAdd(assets, _studioObject(operation['asset'], 'asset'), 'asset');
      return;
    case 'update_asset':
      final changes = _studioObject(operation['changes'], 'changes');
      if (changes.isEmpty ||
          changes.keys.any((key) => key != 'name' && key != 'metadata')) {
        throw const _StudioIssue(
          'invalid_operation',
          '素材只能修改 name 和 metadata。',
        );
      }
      _studioUpdate(
        _studioEntity(assets, operation['asset_id'], 'asset'),
        changes,
      );
      return;
    case 'remove_asset':
      assets.removeAt(_studioFind(assets, operation['asset_id'], 'asset'));
      return;
    case 'add_note' ||
        'update_note' ||
        'set_track_instrument' ||
        'set_track_midi_events':
      throw const _StudioIssue(
        'original_production_removed',
        '仅可编辑已有录音，不能创建乐器或 MIDI 内容。',
      );
  }
  final at = _studioFind(tracks, operation['track_id'], 'track');
  final track = tracks[at] as Json;
  final changes = operation['changes'];
  if (track['locked'] == true &&
      !(kind == 'update_track' &&
          changes is Json &&
          changes.length == 1 &&
          changes['locked'] == false)) {
    throw _StudioIssue(
      'track_locked',
      '请先解除音轨锁定。',
      details: {'track_id': track['id']},
    );
  }
  switch (kind) {
    case 'update_track':
      final patch = _studioObject(changes, 'changes');
      _rejectStudioOriginal(patch);
      _studioUpdate(track, patch);
    case 'remove_track':
      tracks.removeAt(at);
    case 'set_track_routing':
      if (!operation.containsKey('output') && !operation.containsKey('sends')) {
        throw const _StudioIssue('invalid_operation', '路由需要 output 或 sends。');
      }
      for (final field in ['output', 'sends']) {
        if (operation.containsKey(field)) track[field] = operation[field];
      }
    case 'set_track_fx':
      track['fx'] = operation['fx'];
    case 'set_track_automation':
      track['automation'] = operation['automation'];
    case 'add_clip' || 'update_clip' || 'remove_clip':
      final clips = _studioList(track['clips'], 'track.clips');
      if (kind == 'add_clip') {
        _studioAdd(clips, _studioObject(operation['clip'], 'clip'), 'clip');
      } else {
        final at = _studioFind(clips, operation['clip_id'], 'clip');
        if (kind == 'remove_clip') {
          clips.removeAt(at);
        } else {
          _studioUpdate(clips[at] as Json, _studioObject(changes, 'changes'));
        }
      }
    case 'remove_note':
      final notes = _studioList(track['notes'], 'track.notes');
      notes.removeAt(_studioFind(notes, operation['note_id'], 'note'));
    default:
      throw const _StudioIssue('invalid_operation', '未知工程操作类型。');
  }
}

Json _studioApply(Json previous, List<Json> operations) {
  if (operations.length > 10000) {
    throw const _StudioIssue('invalid_operations', '一次最多应用 10000 项编辑。');
  }
  final project = _studioCopy(previous);
  for (final (index, operation) in operations.indexed) {
    try {
      _studioOp(project, _studioCopy(operation));
    } on _StudioIssue catch (issue) {
      throw _StudioIssue(
        issue.code,
        issue.reason,
        details: {...issue.details, 'operation_index': index},
        repair: issue.repair,
      );
    }
  }
  _validateStudioProject(project);
  return project;
}
