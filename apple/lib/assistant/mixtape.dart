part of '../assistant.dart';

// Display names only. Old checkpoints with these steps are never dispatched.
const _savedProductionSteps = {
  'get_studio_capabilities': '查看音乐编辑能力',
  'studio_tool': '处理音频',
  'refresh_studio_metadata': '刷新混音歌曲信息',
  'load_production_tools': '查看制作工具',
  'prepare_mixtape_audio': '准备制作音频',
  'open_mixtape_workbench': '打开 Mixtape 工作台',
  'get_mixtape_workbench': '读取 Mixtape 草稿',
  'check_mixtape_order': '检查混音曲序',
  'publish_mixtape_workbench': '保存 Mixtape 曲序',
  'inspect_mixtape_audio': '检查混音音频',
  'analyze_mixtape_pair': '分析混音过渡',
  'try_mixtape_transition': '试制混音过渡',
  'get_mixtape_quality': '查看混音结果',
  'deliver_studio_mixtape': '交付 Studio 音频',
  'play_studio_mixtape': '播放 Studio 成品',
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
  // Preserve the complete legacy payload when saving later conversations.
  // Only an explicit tap on a historical card may use a published order.
  Json _saved = const {};
  int replayRevision = 0;
  Map<String, Json> drafts = const {};
  Map<String, Json> assets = const {};

  Json toJson() => _saved;

  void restore(Json book) {
    _saved = book;
    drafts = _json(
      book['drafts'],
    ).map((key, value) => MapEntry(key, _json(value)));
    assets = _json(
      book['assets'],
    ).map((key, value) => MapEntry(key, _json(value)));
  }

  bool hasUnavailableSource(String? id) {
    if (assets[id]?['delivered'] == true) return false;
    // Only the published order needs its sources again. A workbench can
    // contain unused candidates, and a delivered file plays independently.
    final order = drafts[id]?['order'];
    return order is List &&
        order.whereType<String>().any(
          (key) => !supportsMusicSource(key.split(':').first),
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

bool _isSavedRecording(Track track) =>
    track.provider == 'local' &&
    (_studioFileReference(track.id) ||
        track.url.startsWith('file:') ||
        track.url.startsWith('/'));

extension _SavedPlayback on _Assistant {
  Future<Track?> _localReplayTrack(Track track, String reference) async {
    if (reference.isNotEmpty) {
      final file = await _savedArtifactFile(app, reference);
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
    final book = _mixtape;
    final replay = ++book.replayRevision;
    final navigation = app.navigationRevision;
    final selection = app.playbackSelectionRevision;
    bool current() =>
        valid() &&
        identical(book, _mixtape) &&
        replay == book.replayRevision &&
        navigation == app.navigationRevision;
    bool stillSelected(int revision) =>
        current() &&
        !app.externalPlayback &&
        revision == app.playbackSelectionRevision;
    const stopped = {'ok': false, 'cancelled': true, 'message': '已停止当前操作。'};
    if (app.externalPlayback) return _failed('请在本机播放器中播放这条混音曲序。');
    await ready;
    if (!stillSelected(selection)) return stopped;
    final asset = book.assets[id];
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
    final draft = book.drafts[id];
    if (draft?['published'] != true) return _failed('没有已交付的音频或已保存的曲序。');
    if (book.hasUnavailableSource(id)) return _failed('当前音源暂不可用');
    final tracks = <String, Track>{};
    for (final track in _storedObjects(draft?['tracks']).map(Track.fromJson)) {
      tracks.putIfAbsent(track.key, () => track);
    }
    final order = (draft?['order'] as List? ?? []).whereType<String>();
    final selected = <Track>[];
    for (final key in order) {
      final track = tracks[key];
      if (track == null) return _failed('曲序中没有可播放的歌曲。');
      selected.add(track);
    }
    if (selected.isEmpty) return _failed('曲序中没有可播放的歌曲。');
    final stored = draft?['confirmed_takes'] as List?;
    final plan = stored == null
        ? List<Json?>.filled(selected.length - 1, null)
        : stored.map((item) => item is Map ? _json(item) : null).toList();
    if (plan.length != selected.length - 1) return _failed('保存的过渡数与曲序不匹配。');
    final playback = app.playSavedMixtape({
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
}
