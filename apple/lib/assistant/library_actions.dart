part of '../assistant.dart';

const _libraryProviders = ['netease', 'qq'];
const _mandarinPlaylists = {'netease': '好听的国语', 'qq': '国语'};
final _libraryPlatformPrefix = RegExp(
  r'^(?:QQ\s*音乐|QQMusic|QQ|网易云音乐|网易云|NetEase)\s*(?:里的|上的|的)?\s*',
  caseSensitive: false,
);
final _libraryPlaylistSuffix = RegExp(
  r'(?:歌单|播放列表|playlist)$',
  caseSensitive: false,
);
const _libraryVersionWords =
    r'\b(?:live|acoustic|unplugged|remix|instrumental|karaoke|cover|demo|remaster(?:ed)?)\b|现场|現場|演唱会|演唱會|不插电|不插電|混音|伴奏|翻唱|重制|重製|国语版|國語版|粤语版|粵語版|原版';
final _libraryVersionWordsPattern = RegExp(
  _libraryVersionWords,
  caseSensitive: false,
);
final _libraryVersionSuffix = RegExp(
  r'\s*(?:[（(\[【]|\s+[-–—]\s+)[^）)\]】]*'
  '(?:$_libraryVersionWords)'
  r'[^）)\]】]*[）)\]】]?$',
  caseSensitive: false,
);

String _libraryPlatformLabel(String provider) =>
    provider == 'qq' ? 'QQ 音乐' : '网易云音乐';

String _librarySongLabel(String title, String artist) =>
    artist.isEmpty ? '「$title」' : '「$title」· $artist';

Set<String> _libraryPlaylistNames(String name) {
  final plain = name.trim().replaceFirst(_libraryPlatformPrefix, '');
  return {
    selectionKey(name),
    selectionKey(plain),
    selectionKey(plain.replaceFirst(_libraryPlaylistSuffix, '')),
  }..remove('');
}

String _librarySongTitle(Track track) =>
    normalizedSongField(track.title.replaceFirst(_libraryVersionSuffix, ''));

bool _librarySameRecording(Track left, Track right) {
  if (left.key == right.key) return true;
  final leftVersion = _libraryVersionWordsPattern.hasMatch(left.album);
  final rightVersion = _libraryVersionWordsPattern.hasMatch(right.album);
  return leftVersion == rightVersion && sameMusicRecording(left, right);
}

bool _libraryOtherVersion(Track candidate, Track selected) {
  if (sameMusicRecording(candidate, selected)) return false;
  final title = _librarySongTitle(selected);
  final artist = musicTasteValue('artist', selected.artist);
  if (title.isEmpty ||
      artist.isEmpty ||
      _librarySongTitle(candidate) != title ||
      musicTasteValue('artist', candidate.artist) != artist) {
    return false;
  }
  if (normalizedSongField(candidate.title) !=
      normalizedSongField(selected.title)) {
    return true;
  }
  return candidate.durationMs > 0 && selected.durationMs > 0;
}

bool _libraryIsMandarin(Track track, String hint) {
  const mandarin = {'mandarin', 'chinese'};
  final declared = selectionMetadataTerm(hint);
  if (declared.isNotEmpty && declared != 'unknown') {
    return mandarin.contains(declared);
  }
  final tags = selectionTags(track, selectionFields['languages']!)
      .map(selectionMetadataTerm)
      .where((tag) => tag.isNotEmpty && tag != 'unknown')
      .toSet();
  if (tags.isNotEmpty) return tags.every(mandarin.contains);
  final text = '${track.title} ${track.artist}';
  return !RegExp(r'[\u3040-\u30ff\u1100-\u11ff\uac00-\ud7a3]').hasMatch(text) &&
      RegExp(r'\p{Script=Han}', unicode: true).hasMatch(text);
}

extension _LibraryActions on _ToolTurn {
  bool Function() _libraryGuard(bool Function()? valid) {
    final scope = entryFactsPreferenceKey(app);
    return () =>
        _task?.hasUpdates != true &&
        valid?.call() != false &&
        entryFactsPreferenceKey(app) == scope;
  }

  bool _librarySignedIn(String provider) =>
      _json(app.accounts[provider])['id']?.toString().isNotEmpty == true;

  bool _libraryWritableTrack(Track track) =>
      _availableToAssistant(track) &&
      switch (track.provider) {
        'netease' =>
          (int.tryParse(track.id) ?? 0) > 0 && track.extra['cloud'] != true,
        'qq' =>
          track.id.isNotEmpty &&
              track.id != 'null' &&
              (int.tryParse('${track.extra['numericId']}') ?? 0) > 0,
        _ => false,
      };

  bool _libraryNamedMatch(Track track, String title, String artist) =>
      normalizedSongField(track.title) == normalizedSongField(title) &&
      (artist.isEmpty || selectionArtistMatches(track, artist));

  Future<Track> _libraryNamedTrack(
    String title,
    String artist,
    bool Function() active, {
    String? provider,
  }) async {
    if (!active()) throw const _AssistantFailure('任务已停止或音乐账号已切换。');
    if (normalizedSongField(title).isEmpty) {
      throw const _AssistantFailure('需要提供准确歌名。');
    }
    final label = _librarySongLabel(title, artist);
    final current = app.current;
    bool matches(Track track) =>
        _libraryWritableTrack(track) &&
        (provider == null || track.provider == provider) &&
        _libraryNamedMatch(track, title, artist);
    if (provider == null && current != null && matches(current)) return current;

    final query = artist.isEmpty ? title : '$title $artist';
    var remote = await app.search(query, provider: provider);
    if (!active()) throw const _AssistantFailure('任务已停止或音乐账号已切换。');
    if (artist.isNotEmpty && !remote.any(matches)) {
      remote = await app.search(title, provider: provider);
      if (!active()) throw const _AssistantFailure('任务已停止或音乐账号已切换。');
    }
    final recordings = <Track>[];
    for (final candidate in _distinct(remote.where(matches))) {
      if (!recordings.any((track) => _librarySameRecording(track, candidate))) {
        recordings.add(candidate);
      }
    }
    if (recordings.isEmpty) {
      throw _AssistantFailure('没找到 $label 的准确匹配。');
    }
    if (recordings.length != 1) {
      throw _AssistantFailure('找到多个符合 $label 的版本，请指定歌手、专辑或曲目。');
    }
    return recordings.single;
  }

  Future<Track> _libraryProviderTrack(
    Track track,
    String provider,
    bool Function() active, {
    List<Track>? members,
  }) async {
    if (!active()) throw const _AssistantFailure('任务已停止或音乐账号已切换。');
    if (members == null &&
        track.provider == provider &&
        _libraryWritableTrack(track)) {
      return track;
    }
    final label = _librarySongLabel(track.title, track.artist);
    final candidates =
        members ??
        await app.search(
          [
            track.title,
            track.artist,
          ].where((text) => text.isNotEmpty).join(' '),
          provider: provider,
        );
    if (!active()) throw const _AssistantFailure('任务已停止或音乐账号已切换。');
    final matches = _distinct(
      candidates.where(
        (candidate) =>
            _libraryWritableTrack(candidate) &&
            candidate.provider == provider &&
            (track.provider == provider
                ? candidate.key == track.key
                : _librarySameRecording(track, candidate)),
      ),
    );
    if (matches.length != 1) {
      throw _AssistantFailure(
        matches.isEmpty ? '没找到 $label 的对应版本。' : '找到多个 $label 的对应版本，请指定曲目。',
      );
    }
    return matches.single;
  }

  List<Playlist> _libraryPlaylists(String id, String name, String provider) {
    final names = _libraryPlaylistNames(name);
    final pool = app.playlists.where(
      (list) =>
          _libraryProviders.contains(list.provider) &&
          (provider.isEmpty || list.provider == provider) &&
          _librarySignedIn(list.provider),
    );
    if (id.isNotEmpty) {
      return pool.where((list) => list.id == id || list.key == id).toList();
    }
    if (names.isEmpty) return [];
    final exact = selectionKey(name);
    final fullName = pool
        .where((list) => selectionKey(list.name) == exact)
        .toList();
    final matches = fullName.isNotEmpty
        ? fullName
        : pool
              .where(
                (list) => _libraryPlaylistNames(list.name).any(names.contains),
              )
              .toList();
    if (matches.isNotEmpty) {
      final editable = matches.where((list) => list.owned).toList();
      return editable.isEmpty ? matches : editable;
    }
    final loose = pool
        .where(
          (list) => _libraryPlaylistNames(list.name).any(
            (listed) => names.any(
              (wanted) =>
                  listed.length >= 2 &&
                  wanted.length >= 2 &&
                  (listed.contains(wanted) || wanted.contains(listed)),
            ),
          ),
        )
        .toList();
    return loose.length == 1 ? loose : [];
  }

  Future<Json> _libraryFavorite(
    Json args,
    String tool,
    bool Function()? valid,
  ) async {
    final active = _libraryGuard(valid);
    final key = _string(args['track_key']);
    final track = tool == 'like_current'
        ? app.current
        : key.isNotEmpty
        ? _find(key)
        : await _libraryNamedTrack(
            _string(args['title']),
            _string(args['artist']),
            active,
          );
    if (track == null) return _failed('没找到需要收藏的曲目。');
    if (!_availableToAssistant(track)) return _failed('当前音源暂不可用。');
    if (!active()) return _failed('任务已停止或音乐账号已切换。');
    _remember([track]);
    final liked = args['like'] != false;
    if (liked &&
        args['favorites_only'] != true &&
        _libraryIsMandarin(track, _string(args['track_language']))) {
      final routed = await _libraryMandarin(track, active);
      if (routed != null) return routed;
      final fallback = await _libraryApplyLikes(track, liked, active);
      return {...fallback, 'message': '${fallback['message']}（未找到可编辑的国语歌单）'};
    }
    return _libraryApplyLikes(track, liked, active);
  }

  Future<Json?> _libraryMandarin(Track track, bool Function() active) async {
    Playlist? destination(String provider, String name) {
      final matches = _libraryPlaylists(
        '',
        name,
        provider,
      ).where((list) => list.owned && !list.favorite).toList();
      final exact = matches.where(
        (list) => selectionKey(list.name) == selectionKey(name),
      );
      return exact.singleOrNull ?? matches.singleOrNull;
    }

    final targets = _mandarinPlaylists.entries
        .where((entry) => _librarySignedIn(entry.key))
        .toList();
    if (targets.any((entry) => destination(entry.key, entry.value) == null)) {
      await app.refresh();
    }
    if (!active()) return _failed('任务已停止或音乐账号已切换。');
    final destinations = {
      for (final entry in targets)
        entry.key: destination(entry.key, entry.value),
    };
    if (destinations.values.every((playlist) => playlist == null)) {
      if (targets.isNotEmpty && !app.playlistDirectoryComplete) {
        return _failed('暂时无法确认国语歌单，请刷新资料库后重试。');
      }
      return null;
    }

    final receipts = <Json>[];
    for (final entry in destinations.entries) {
      if (!active()) break;
      final playlist = entry.value;
      if (playlist == null) {
        final name = _mandarinPlaylists[entry.key]!;
        receipts.add({
          'provider': entry.key,
          'playlist_name': name,
          'status': app.playlistDirectoryComplete ? 'missing' : 'unconfirmed',
          'message':
              '${_libraryPlatformLabel(entry.key)}「$name」${app.playlistDirectoryComplete ? '未找到' : '暂时无法读取'}',
        });
        continue;
      }
      final result = await _libraryChangePlaylist(playlist, [track], active);
      receipts.add({
        'provider': playlist.provider,
        'playlist': playlist.toJson(),
        'status': result['status'],
        'message': result['message'],
      });
    }
    return _libraryFavoriteReceipt(track, receipts, active);
  }

  Future<Json> _libraryApplyLikes(
    Track track,
    bool liked,
    bool Function() active,
  ) async {
    final sources = [
      if (_libraryProviders.contains(track.provider)) track.provider,
      ..._libraryProviders.where((source) => source != track.provider),
    ].where(_librarySignedIn).toList();
    if (sources.isEmpty) return _failed('请先连接网易云音乐或 QQ 音乐账号。');
    final receipts = <Json>[];
    var preserveRetry = false;
    for (final provider in sources) {
      if (!active()) break;
      final label = _libraryPlatformLabel(provider);
      Json receipt(String status, String message) => {
        'provider': provider,
        'status': status,
        'message': '$label$message',
      };
      try {
        List<Track>? members;
        if (!liked && track.provider != provider) {
          Playlist? favorites() => app.playlists
              .where(
                (list) =>
                    list.provider == provider && list.owned && list.favorite,
              )
              .singleOrNull;
          if (favorites() == null) await app.refresh();
          if (!active()) break;
          final playlist = favorites();
          if (playlist == null) throw const _AssistantFailure('暂时无法读取「我喜欢」。');
          members = await app.tracks(playlist, refresh: true);
          if (!active()) break;
          if (!members.any(
            (candidate) => _librarySameRecording(track, candidate),
          )) {
            if (members.any(
              (candidate) =>
                  _libraryNamedMatch(candidate, track.title, track.artist),
            )) {
              throw const _AssistantFailure('「我喜欢」中有同名曲目，无法确认对应版本。');
            }
            receipts.add(receipt('confirmed', '「我喜欢」中没有这首歌的对应版本。'));
            continue;
          }
        }
        final target = await _libraryProviderTrack(
          track,
          provider,
          active,
          members: members,
        );
        final retry = _shared.favoriteRetry;
        final result = await _applyFavorite(
          target,
          liked,
          active,
          preserveRetryOnSuccess:
              retry != null &&
              (retry.track.key != target.key ||
                  retry.account != _favoriteAccount(target)),
        );
        preserveRetry =
            preserveRetry || result['error'] == 'favorite_write_failed';
        receipts.add({
          ...receipt(
            result['ok'] == true ? 'confirmed' : 'unconfirmed',
            result['ok'] == true
                ? liked
                      ? '「我喜欢」已收藏。'
                      : '「我喜欢」已取消收藏。'
                : '${result['message']}',
          ),
          'track': _trackRow(target),
          if (result['error'] != null) 'error': result['error'],
        });
      } on _AssistantFailure catch (error) {
        receipts.add(receipt('unconfirmed', error.message));
      } on StateError catch (error) {
        receipts.add(receipt('unconfirmed', _limited(error.message, 120)));
      } on Exception {
        receipts.add(receipt('unconfirmed', '暂未确认收藏状态。'));
      }
    }
    return {
      ..._libraryFavoriteReceipt(track, receipts, active, liked: liked),
      if (active() && preserveRetry) 'retry_available': true,
    };
  }

  Json _libraryFavoriteReceipt(
    Track track,
    List<Json> receipts,
    bool Function() active, {
    bool? liked,
  }) {
    final confirmed = receipts
        .where((row) => row['status'] == 'confirmed')
        .length;
    final completed =
        active() &&
        confirmed > 0 &&
        !receipts.any(
          (row) => row['status'] != 'confirmed' && row['status'] != 'missing',
        );
    final message = receipts.map((row) => row['message']).join('；');
    return {
      'ok': completed,
      'status': !active()
          ? 'interrupted'
          : confirmed == receipts.length && completed
          ? 'confirmed'
          : confirmed > 0
          ? 'partial'
          : 'unconfirmed',
      'track': _trackRow(track),
      'requested_liked': ?liked,
      if (liked != null && completed) 'liked': liked,
      'destinations': receipts,
      'message': active() ? message : '$message 操作已中断，请核对当前状态。',
    };
  }

  Future<Json> _libraryPlaylist(
    Json args,
    String tool,
    bool Function()? valid,
  ) async {
    final active = _libraryGuard(valid);
    if (tool == 'create_playlist_from_tracks') {
      return _libraryCreatePlaylist(args, active);
    }

    final operation = _string(args['operation']);
    final add = switch (operation) {
      '' => args['add'] as bool?,
      'add' || 'replace_other_versions' => true,
      'remove' => false,
      _ => null,
    };
    if (add == null) return _failed('需要指定添加或移除。');
    final replace =
        operation == 'replace_other_versions' ||
        args['replace_other_versions'] == true;
    if (!add && replace) return _failed('替换版本需要先指定要添加的曲目。');

    final id = _string(args['playlist_id']);
    final name = _string(args['playlist_name']);
    final platform = _string(args['platform']);
    if (id.isEmpty && name.isEmpty) return _failed('需要指定歌单。');
    if (platform.isNotEmpty && !_librarySignedIn(platform)) {
      return _failed('请先登录目标音乐平台。');
    }
    final specified = _resolve(args);
    final current = app.current;
    final tracks = specified.isNotEmpty ? specified : [?current];
    if (tracks.isEmpty) return _failed('没有指定曲目。');
    if (tracks.any((track) => !_availableToAssistant(track))) {
      return _failed('当前音源暂不可用。');
    }

    var matches = _libraryPlaylists(id, name, platform);
    if (matches.isEmpty) {
      await app.refresh();
      if (!active()) return _failed('任务已停止或音乐账号已切换。');
      matches = _libraryPlaylists(id, name, platform);
    }
    if (matches.length != 1) {
      return {
        'ok': false,
        'status': matches.isEmpty ? 'playlist_not_found' : 'playlist_ambiguous',
        'playlists': matches.map((list) => list.toJson()).toList(),
        'message': matches.isNotEmpty
            ? '找到多个歌单，请指定平台或歌单。'
            : app.playlistDirectoryComplete
            ? '找不到指定歌单。'
            : '暂时无法确认歌单目录，请刷新资料库。',
      };
    }
    final playlist = matches.single;
    if (!playlist.owned) return _failed('指定歌单不可编辑。');
    return _libraryChangePlaylist(
      playlist,
      tracks,
      active,
      remove: !add,
      replace: replace,
    );
  }

  Future<Json> _libraryChangePlaylist(
    Playlist playlist,
    List<Track> tracks,
    bool Function() active, {
    bool remove = false,
    bool replace = false,
  }) async {
    final address =
        '${_libraryPlatformLabel(playlist.provider)}「${playlist.name}」';
    Json report(String status, String message, {int? removed}) => {
      'ok': status == 'confirmed',
      'status': status,
      'playlist': playlist.toJson(),
      'removed_other_versions': ?removed,
      'message': '$address$message',
    };
    if (!active()) return report('interrupted', '操作已停止。');
    final selected = <String, Track>{};
    try {
      final members = remove ? await app.tracks(playlist, refresh: true) : null;
      if (!active()) return report('interrupted', '操作已停止。');
      for (final track in tracks) {
        if (members != null &&
            track.provider == playlist.provider &&
            !members.any((candidate) => candidate.key == track.key)) {
          continue;
        }
        final target = await _libraryProviderTrack(
          track,
          playlist.provider,
          active,
          members: members,
        );
        selected[target.key] = target;
      }
      if (!active()) return report('interrupted', '操作已停止。');
      if (selected.isEmpty) return report('confirmed', '中没有指定曲目。');
      await app.modifyPlaylist(
        playlist,
        selected.values.toList(),
        remove: remove,
      );
    } on _AssistantFailure catch (error) {
      return report('unconfirmed', '：${error.message}');
    } on StateError catch (error) {
      return report('unconfirmed', '：${_limited(error.message, 120)}');
    } on Exception {
      return report('unconfirmed', remove ? '移除操作未确认。' : '添加操作未确认。');
    }
    final done = remove ? '已移除指定曲目。' : '已加入指定曲目。';
    if (!replace) return report('confirmed', done);
    if (!active()) return report('partial', '$done 其它版本尚未移除。');

    try {
      final members = await app.tracks(playlist, refresh: true);
      if (!active() ||
          !selected.keys.every(
            (key) => members.any((item) => item.key == key),
          )) {
        return report('partial', '$done 暂时无法复核新版本，已保留原版本。');
      }
      final otherVersions = members
          .where(
            (candidate) =>
                !selected.containsKey(candidate.key) &&
                selected.values.any(
                  (track) => _libraryOtherVersion(candidate, track),
                ),
          )
          .toList();
      if (otherVersions.isEmpty) return report('confirmed', done, removed: 0);
      final writable = otherVersions.where(_libraryWritableTrack).toList();
      if (writable.isNotEmpty) {
        await app.modifyPlaylist(playlist, writable, remove: true);
      }
      if (writable.length != otherVersions.length) {
        return report(
          'partial',
          '$done 已移出 ${writable.length} 个其它版本，另有 ${otherVersions.length - writable.length} 个版本缺少可写入的曲目编号。',
          removed: writable.length,
        );
      }
      return report(
        'confirmed',
        '$done 已移出 ${writable.length} 个其它版本。',
        removed: writable.length,
      );
    } on StateError {
      return report('partial', '$done 其它版本的移除状态未确认，请核对歌单。');
    } on Exception {
      return report('partial', '$done 其它版本的移除状态未确认，请核对歌单。');
    }
  }

  Future<Json> _libraryCreatePlaylist(Json args, bool Function() active) async {
    final name = [
      _string(args['playlist_name']),
      _string(args['name']),
    ].firstWhere((value) => value.isNotEmpty, orElse: () => '');
    if (name.isEmpty) return _failed('需要指定歌单名称。');
    if (_string(args['operation_id']).isEmpty) return _failed('需要唯一的歌单操作编号。');
    final platform = _string(args['platform']);
    final provider = platform.isNotEmpty
        ? platform
        : _libraryProviders.where(_librarySignedIn).firstOrNull;
    if (provider == null ||
        !_libraryProviders.contains(provider) ||
        !_librarySignedIn(provider)) {
      return _failed('请先登录目标音乐平台，再创建歌单。');
    }
    final requested = args['tracks'];
    final named = requested is List ? requested.map(_json).toList() : <Json>[];
    if (requested != null && (named.isEmpty || named.length > 50)) {
      return _failed('一次请提供 1 至 50 首有明确歌名的歌曲。');
    }
    final selected = <String, Track>{};
    void add(Track track) {
      if (selected.containsKey(track.key)) {
        throw _AssistantFailure('清单中有多项对应同一曲目「${track.title}」，请先确认清单。');
      }
      selected[track.key] = track;
    }

    final requests = <Future<Track> Function()>[
      for (final track in _resolve(args))
        () => _libraryProviderTrack(track, provider, active),
      for (final row in named)
        () => _libraryNamedTrack(
          _string(row['title']),
          _string(row['artist']),
          active,
          provider: provider,
        ),
    ];
    const concurrency = 5;
    for (var offset = 0; offset < requests.length; offset += concurrency) {
      final resolved = await Future.wait(
        requests.skip(offset).take(concurrency).map((resolve) => resolve()),
      );
      resolved.forEach(add);
    }
    if (!active()) return _failed('任务已停止或音乐账号已切换。');
    await app.refresh();
    if (!active()) return _failed('任务已停止或音乐账号已切换。');
    if (!app.playlistDirectoryComplete) return _failed('暂时无法确认歌单目录，请刷新资料库后重试。');

    final address = '${_libraryPlatformLabel(provider)}「$name」';
    final tracks = selected.values.toList();
    final existing = app.playlists
        .where(
          (playlist) =>
              playlist.provider == provider &&
              playlist.owned &&
              !playlist.favorite &&
              playlist.name.trim().toLowerCase() == name.toLowerCase(),
        )
        .toList();
    if (existing.isNotEmpty) {
      final playlist = existing.singleOrNull;
      if (playlist == null) return _failed('$address有多个同名歌单，请换一个名称。');
      final members = await app.tracks(playlist, refresh: true);
      if (!active()) return _failed('任务已停止或音乐账号已切换。');
      final keys = members.map((track) => track.key).toSet();
      if (keys.length != selected.length || !keys.containsAll(selected.keys)) {
        return _failed('$address已有同名歌单，内容不同，请换一个名称。');
      }
      _recordPlaylist(tracks);
      return {
        'ok': true,
        'status': 'existing',
        'message': '$address已包含全部指定曲目。',
        'playlist': playlist.toJson(),
      };
    }

    final playlist = await app.createPlaylist(name, provider: provider);
    if (!active()) {
      return {
        'ok': false,
        'status': 'interrupted',
        'message': '$address已创建，操作已中断。',
        'playlist': playlist.toJson(),
      };
    }
    if (tracks.isNotEmpty) {
      final result = await _libraryChangePlaylist(playlist, tracks, active);
      if (result['ok'] != true) {
        return {
          'ok': false,
          'status': 'partial',
          'message': '$address已创建，指定曲目未能全部确认。${result['message']}',
          'playlist': playlist.toJson(),
        };
      }
    }
    if (active()) _recordPlaylist(tracks);
    return {
      'ok': true,
      'status': 'confirmed',
      'message':
          '$address已创建${tracks.isEmpty ? '' : '，添加 ${tracks.length} 首指定曲目'}。',
      'playlist': playlist.toJson(),
    };
  }
}
