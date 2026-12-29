part of '../engine.dart';

const _mixtapeTakeKey = 'pipoMixtapeTake';
const _mixtapeModeKey = 'pipoMixtapeMode';
const _confirmedMixtape = 'confirmed';

Track _trackWithExtra(Track track, Json extra) => Track(
  id: track.id,
  title: track.title,
  artist: track.artist,
  album: track.album,
  cover: track.cover,
  url: track.url,
  durationMs: track.durationMs,
  provider: track.provider,
  extra: extra,
);

Track _withoutMixtape(Track track) {
  if (!track.extra.containsKey(_mixtapeTakeKey) &&
      !track.extra.containsKey(_mixtapeModeKey)) {
    return track;
  }
  return _trackWithExtra(
    track,
    {...track.extra}
      ..remove(_mixtapeTakeKey)
      ..remove(_mixtapeModeKey),
  );
}

class _MixtapeTake {
  const _MixtapeTake({
    required this.id,
    required this.from,
    required this.to,
    required this.bridge,
    required this.overlapMs,
    required this.requested,
    required this.timing,
    this.quality,
  });

  final String id;
  final Json from, to;
  final _RenderedBridge bridge;
  final int overlapMs;
  final Json requested, timing;
  final Json? quality;

  Json get reference => {
    'version': 1,
    'takeId': id,
    'fromTrackKey': from['key'],
    'toTrackKey': to['key'],
  };

  bool matches(Track a, Track b) => _matches(from, a) && _matches(to, b);

  static Json trackVersion(Track track) => {
    'key': track.key,
    'durationMs': track.durationMs,
    'recordingId': track.extra['recordingId'],
    'versionKey': track.extra['versionKey'],
    if (track.provider == 'local') 'source': track.url,
  };

  static bool _matches(Json version, Track track) {
    return version['key'] == track.key &&
        (_integer(version['durationMs']) == 0 ||
            track.durationMs == 0 ||
            (_integer(version['durationMs']) - track.durationMs).abs() <= 2) &&
        (version['recordingId'] == null ||
            version['recordingId'] == track.extra['recordingId']) &&
        (version['versionKey'] == null ||
            version['versionKey'] == track.extra['versionKey']) &&
        (version['source'] == null || version['source'] == track.url);
  }
}

class _MixtapeTakes {
  _MixtapeTakes(this.app);
  final PlaybackEngine app;
  final Map<String, Future<Directory>> _owners = {};

  Future<Directory> _directory(String account) =>
      _owners.putIfAbsent(account, () async {
        final support = await getApplicationSupportDirectory();
        return Directory(
          path.join(
            support.path,
            'Pipo Studio',
            'Mixtape',
            _accountStorageKey(account),
          ),
        ).create(recursive: true);
      });

  Future<_MixtapeTake> create({
    required String request,
    required String account,
    required _LocalMixtapeSource outgoing,
    required _LocalMixtapeSource incoming,
    required int cut,
    required int cue,
    required int overlap,
    required num? tempo,
    required void Function() check,
    _LayeredTake? layered,
  }) async {
    final from = outgoing.audio;
    final to = incoming.audio;
    final root = await _directory(account);
    final temporary = await root.createTemp('.render-');
    try {
      check();
      final id =
          'take-${path.basename(temporary.path).substring('.render-'.length)}';
      final output = File(path.join(temporary.path, 'bridge.wav'));
      final reply = await Bridge.call('audio_render_splice', {
        'requestId': request,
        'outgoing': {
          ...from.deck(cut, gapless: false),
          'stem': ?layered?.outgoingStem,
        },
        'incoming': {
          ...to.deck(cue, gapless: true),
          'stem': ?layered?.incomingStem,
        },
        'durationMs': overlap,
        'bridgeOnly': true,
        'outputPath': output.path,
        'style':
            layered?.method.style ??
            (tempo == null ? _EngineMedia._plain : app._withTempo()),
        ...?layered?.extras,
        if (tempo != null) 'incomingRecoveryMs': 1200,
        'tempoRatio': ?tempo,
      });
      check();
      if (reply is! Json) throw const BridgeException('invalid_response');
      final quality = layered?.assess(reply);
      if (!await _sameMixFile(outgoing.identity) ||
          !await _sameMixFile(incoming.identity)) {
        throw StateError('本地素材在分析或渲染期间发生变化。');
      }
      final measure = Json.of(reply)..remove('path');
      final evidence = {
        'version': 1,
        'takeId': id,
        'from': {
          ..._MixtapeTake.trackVersion(from.track),
          'fileIdentity': outgoing.identity,
        },
        'to': {
          ..._MixtapeTake.trackVersion(to.track),
          'fileIdentity': incoming.identity,
        },
        'requested': {
          'outgoingStartMs': cut,
          'incomingStartMs': cue,
          'overlapMs': overlap,
          'tempoRatio': tempo,
          'method': ?layered?.method.key,
        },
        'rendered': measure,
        'quality': ?quality,
      };
      final artifact = _read(evidence, output, id);
      if (artifact == null ||
          (from.track.durationMs > 0 &&
              artifact.bridge.cut >= from.track.durationMs) ||
          (to.track.durationMs > 0 &&
              artifact.bridge.incomingEnd >= to.track.durationMs) ||
          !await _validFile(artifact)) {
        throw StateError('已渲染接缝的真实时间轴超出选定歌曲。');
      }
      await File(
        path.join(temporary.path, 'take.json'),
      ).writeAsString(jsonEncode(evidence), flush: true);
      check();
      final published = await temporary.rename(path.join(root.path, id));
      try {
        check();
        return _read(
          evidence,
          File(path.join(published.path, 'bridge.wav')),
          id,
        )!;
      } catch (_) {
        await published.delete(recursive: true);
        rethrow;
      }
    } finally {
      if (await temporary.exists()) await temporary.delete(recursive: true);
    }
  }

  Future<_MixtapeTake?> lookup(Json reference) async {
    final id = reference['takeId'];
    if (reference['version'] != 1 ||
        id is! String ||
        !RegExp(r'^take-[A-Za-z0-9_-]{1,96}$').hasMatch(id)) {
      return null;
    }
    final root = await _directory(app._playbackAccount);
    final directory = path.join(root.path, id);
    try {
      final receipt = _readEngineJson(
        await File(path.join(directory, 'take.json')).readAsString(),
      );
      final wave = File(path.join(directory, 'bridge.wav'));
      final take = _read(receipt, wave, id);
      if (take != null &&
          take.from['key'] == reference['fromTrackKey'] &&
          take.to['key'] == reference['toTrackKey'] &&
          await _validFile(take) &&
          await _versionAvailable(take.from) &&
          await _versionAvailable(take.to)) {
        return take;
      }
    } on FileSystemException {
      return null;
    }
    return null;
  }

  static Future<bool> _versionAvailable(Json version) async {
    final identity = version['fileIdentity'];
    return identity == null ||
        (identity is Json && await _sameMixFile(identity));
  }

  static Future<bool> _validFile(_MixtapeTake take) async {
    final expected =
        _integer(take.timing['frames']) * _integer(take.timing['channels']) * 2;
    return expected > 0 &&
        await take.bridge.file.exists() &&
        await take.bridge.file.length() >= expected + 44;
  }

  static _MixtapeTake? _read(Json data, File audio, String id) {
    if (data case {
      'version': 1,
      'takeId': String storedId,
      'from': Json from,
      'to': Json to,
      'requested': Json requested,
      'rendered': Json timing,
    } when storedId == id) {
      final quality = data['quality'];
      if (requested['method'] != null &&
          (quality is! Json ||
              quality['passed'] != true ||
              timing['mixtapeLayersApplied'] != true)) {
        return null;
      }
      final cut = _integer(timing['outgoingCutMs']);
      final end = _integer(timing['incomingEndSourceMs']);
      final total = _integer(timing['totalMs']);
      final overlap = _integer(timing['overlapMs']);
      final raw = timing['timeMap'];
      if (cut <= 0 ||
          end <= 0 ||
          overlap < 500 ||
          total < overlap ||
          raw is! List ||
          raw.isEmpty) {
        return null;
      }
      final points = <(double, double)>[];
      for (final point in raw) {
        if (point case [
          num item,
          num source,
        ] when item.isFinite && source.isFinite) {
          final value = (item.toDouble(), source.toDouble());
          if (points.isNotEmpty &&
              (value.$1 < points.last.$1 || value.$2 < points.last.$2)) {
            return null;
          }
          if (points.isEmpty || value.$1 > points.last.$1) points.add(value);
        } else {
          return null;
        }
      }
      final start = points.first.$2.round();
      if (start < 0 || start >= end || points.first.$1 != 0) return null;
      final totalExact = (timing['totalMs'] as num).toDouble();
      final endExact = (timing['incomingEndSourceMs'] as num).toDouble();
      if (totalExact > points.last.$1 && endExact >= points.last.$2) {
        points.add((totalExact, endExact));
      }
      return _MixtapeTake(
        id: id,
        from: from,
        to: to,
        bridge: _RenderedBridge(
          audio,
          cut,
          start,
          end,
          points,
          disposable: false,
          takeId: id,
        ),
        overlapMs: overlap,
        requested: requested,
        timing: timing,
        quality: quality is Json ? quality : null,
      );
    }
    return null;
  }
}

extension _StudioMixtape on _Studio {
  Future<Json> _publishableMixtape(Json args, {required bool playNow}) async {
    final trackPayload = args['tracks'];
    final takePayload = args['takes'];
    if (trackPayload is! List ||
        takePayload is! List ||
        trackPayload.isEmpty ||
        trackPayload.length > 80 ||
        trackPayload.any((track) => track is! Json) ||
        takePayload.length != trackPayload.length - 1) {
      throw ArgumentError('曲序须包含 1–80 首曲目，并为每对相邻歌曲提供过渡或明确的空项。');
    }
    if (playNow && app.externalPlayback) {
      throw StateError('请在本机播放器中播放这条混音曲序。');
    }
    final owner = app._playbackAccount;
    final selection = app.playbackSelectionRevision;
    final navigation = app.navigationRevision;
    final tracks = trackPayload
        .cast<Json>()
        .map(Track.fromJson)
        .map(_withoutMixtape)
        .toList();
    // Dropping a song here would attach its transitions to different tracks.
    if (isPhoneDevice &&
        tracks.any((track) => !AppleMusic.supportsProvider(track.provider))) {
      throw StateError('当前音源暂不可用');
    }
    if (tracks.length == 1 && args['allowUnmixed'] != true) {
      throw StateError('含已确认过渡的混音至少需要两首曲目。');
    }
    if (tracks.map((track) => track.key).toSet().length != tracks.length) {
      throw ArgumentError('混音曲序中的曲目不能重复。');
    }
    final output = <Track>[];
    final mixed = <Json>[];
    _MixtapeTake? previous;
    for (final (index, track) in tracks.indexed) {
      final marked = {...track.extra, _mixtapeModeKey: _confirmedMixtape};
      // A confirmed take already verifies the files on both sides of it.
      if (args['allowUnmixed'] == true &&
          track.provider == 'local' &&
          previous == null &&
          (index == takePayload.length || takePayload[index] == null)) {
        final uri = Uri.tryParse(track.url);
        if (uri == null || uri.scheme != 'file') {
          throw StateError('混音曲序中的本地音频不可用。');
        }
        try {
          await _mixFileIdentity(File.fromUri(uri));
        } on FileSystemException {
          throw StateError('无法读取选择的本地素材。');
        }
      }
      if (index + 1 < tracks.length) {
        final next = tracks[index + 1];
        final Json entry = {'fromTrackKey': track.key, 'toTrackKey': next.key};
        final selected = takePayload[index];
        if (selected == null) {
          if (args['allowUnmixed'] != true) throw StateError('相邻歌曲缺少已确认的过渡。');
          mixed.add({...entry, 'status': 'natural'});
          previous = null;
        } else {
          final take = selected is Json
              ? await app._takes.lookup(selected)
              : null;
          if (take == null || !take.matches(track, next)) {
            throw StateError('保存的过渡与相邻曲目或音源版本不匹配。');
          }
          if (previous != null &&
              previous.bridge.incomingEnd >= take.bridge.cut) {
            throw StateError('中间歌曲的入场桥接与出场接缝重叠。');
          }
          final quality = take.quality;
          final trimsIntro = quality == null
              ? take.bridge.incomingStart > 45
              : (_numberFrom(quality['effectiveIntroSkippedMs']) ??
                        double.infinity) >
                    1;
          final trimsOutro = quality == null
              ? track.durationMs > take.bridge.cut + take.overlapMs + 45
              : (_numberFrom(quality['effectiveOutroSkippedMs']) ??
                        double.infinity) >
                    1;
          if (args['allowTrimIntro'] == false && trimsIntro ||
              args['allowTrimOutro'] == false && trimsOutro) {
            throw StateError('已选择的过渡与保留曲目首尾的要求冲突。');
          }
          marked[_mixtapeTakeKey] = take.reference;
          previous = take;
          mixed.add({
            ...entry,
            'status': 'verified',
            'takeId': take.id,
            'method': ?take.requested['method'],
            'outgoingCutMs': take.bridge.cut,
            'incomingStartMs': take.bridge.incomingStart,
            'incomingResumeMs': take.bridge.incomingEnd,
          });
        }
      }
      output.add(_trackWithExtra(track, marked));
    }
    if (owner != app._playbackAccount ||
        owner != _playbackOwner(app.accounts)) {
      throw StateError('账号已切换，请重新选择混音。');
    }
    if (playNow) {
      final current = args['playbackCurrent'];
      if (app.externalPlayback ||
          selection != app.playbackSelectionRevision ||
          navigation != app.navigationRevision ||
          current is bool Function() && !current()) {
        throw StateError('已停止当前操作。');
      }
      final applied = await app._replaceQueue(
        output,
        start: 0,
        mix: true,
        confirmed: true,
      );
      if (!applied ||
          app.playbackError != null ||
          app.externalPlayback ||
          owner != app._playbackAccount ||
          app._localQueue.length != output.length ||
          !listEquals(
            app._localQueue.map((track) => track.key).toList(),
            output.map((track) => track.key).toList(),
          ) ||
          app._playingEntry?.track.key != output.first.key) {
        throw StateError(app.playbackError ?? '混音曲序未成功装配。');
      }
      final first = output.first.extra[_mixtapeTakeKey];
      if (first is Json &&
          !app._segments.any(
            (part) => part.bridge?.takeId == first['takeId'],
          )) {
        throw StateError('首个已确认过渡未成功装配。');
      }
    }
    final count = mixed.where((pair) => pair['status'] == 'verified').length;
    return {
      'ok': true,
      'mixed_count': count,
      'unmixed_count': mixed.length - count,
      if (playNow)
        'staged_take_count': app._segments
            .where((part) => part.bridge?.takeId != null)
            .length,
      'pairs': mixed,
    };
  }
}
