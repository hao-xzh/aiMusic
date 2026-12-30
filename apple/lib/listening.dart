import 'dart:async';
import 'dart:convert';
import 'dart:math' as math;

import 'package:crypto/crypto.dart';
import 'package:flutter/material.dart';
import 'package:flutter/foundation.dart'
    show ValueListenable, compute, defaultTargetPlatform;

import 'core.dart';

part 'listening/profile.dart';
part 'listening/status.dart';

const _linkedSources = ['netease', 'qq'];

String? _listeningOwner(Json accounts) {
  final parts = <String>[];
  for (final source in _linkedSources) {
    final raw = accounts[source];
    final id = raw is Map ? raw['id']?.toString().trim() : null;
    if (id != null && id.isNotEmpty) {
      parts.add('$source:${Uri.encodeComponent(id)}');
    }
  }
  return parts.isEmpty ? null : parts.join('|');
}

String _tasteKey(String owner) => 'listening.taste.$owner';

Json? _savedTaste(Json settings, String owner) {
  final profile = settings[_tasteKey(owner)];
  return profile is Json && profile['sourceAccountKey'] == owner
      ? profile
      : null;
}

/// Prefer the linked library's profile, then a complete profile for a source
/// whose account is still connected.
Json? listeningTasteProfile(Json settings, Json accounts) {
  final owner = _listeningOwner(accounts);
  if (owner == null) return null;
  if (_savedTaste(settings, owner) case final exact?) return exact;
  Json? fallback;
  for (final source in _linkedSources) {
    final single = _listeningOwner({source: accounts[source]});
    if (single == null) continue;
    final profile = _savedTaste(settings, single);
    if (profile == null || profile['sourceDataComplete'] != true) continue;
    final providers = profile['sourceProviderIds'];
    if (providers is! List ||
        providers.length != 1 ||
        providers.single != source) {
      continue;
    }
    final tracks = profile['totalTrackCount'];
    if (tracks is! num || tracks <= 0) continue;
    if (fallback == null || tracks > (fallback['totalTrackCount'] as num)) {
      fallback = profile;
    }
  }
  return fallback;
}

typedef _TasteCheck = ({String owner, List<Playlist> playlists});

typedef _Skip = ({Track track, DateTime at, int selection});

/// App-owned playback correction and mixed-library taste coordinator.
class ListeningController {
  ListeningController(
    this.app, {
    required List<Track> Function(List<Track>) rank,
    required Future<void> Function(List<Track>) replaceQueue,
    Future<List<Track>> Function(Playlist)? readPlaylist,
  }) : _rank = rank,
       _replaceQueue = replaceQueue,
       _readPlaylist =
           readPlaylist ?? ((playlist) => app.tracks(playlist, refresh: true));

  static const _pollEvery = Duration(seconds: 20);
  static const _freshGrace = Duration(seconds: 30);
  static const _skipWindow = Duration(minutes: 15);
  static const _correctionCooldown = Duration(minutes: 30);
  static const _tasteCadence = Duration(hours: 6);
  static const _tasteBackoff = Duration(minutes: 10);
  static const _captionDuration = Duration(milliseconds: 5600);

  final Pipo app;
  final List<Track> Function(List<Track>) _rank;
  final Future<void> Function(List<Track>) _replaceQueue;
  final Future<List<Track>> Function(Playlist) _readPlaylist;
  final _caption = ValueNotifier<String?>(null);
  final _status = ValueNotifier<_DistillStatus?>(null);

  /// Transient player caption. It is cleared when the player leaves the
  /// foreground or after 5.6 seconds.
  ValueListenable<String?> get correctionCaption => _caption;

  bool _disposed = false;
  bool _playerVisible = false;
  Object? _correction;
  int? _queueRevision;
  String? _queueOwner;
  DateTime _queueStarted = DateTime.now();
  DateTime? _lastCorrection;
  final _skips = <_Skip>[];
  Timer? _poll;
  Timer? _captionTimer;
  Timer? _errorTimer;

  _TasteCheck? _activeTaste;
  _TasteCheck? _queuedTaste;
  int _tasteGeneration = 0;
  String? _checkedOwner;
  DateTime? _checkedAt;
  String? _failedOwner;
  DateTime? _failedAt;

  /// True only on the foreground, normal portrait player, during local
  /// playback and while no modal or immersive view covers the player.
  void setPlayerVisible(bool visible) {
    if (_disposed || _playerVisible == visible) return;
    _playerVisible = visible;
    if (visible) {
      _poll = Timer.periodic(_pollEvery, (_) => unawaited(_correct()));
    } else {
      _poll?.cancel();
      _poll = null;
      _captionTimer?.cancel();
      _caption.value = null;
    }
  }

  /// Called for real queue content revisions, including a restored queue.
  /// Changing the current item within that queue does not change this revision.
  void queueChanged(int revision) {
    if (_disposed) return;
    final owner = _listeningOwner(app.accounts);
    if (revision == _queueRevision && _queueOwner == owner) return;
    _queueRevision = revision;
    _queueOwner = owner;
    _queueStarted = DateTime.now();
    _skips.clear();
  }

  void cancelCorrection() {
    _skips.clear();
    _correction = null;
  }

  /// Report a real manual next before the engine changes selections.
  /// Automatic advances and a late manual cut are excluded.
  void recordSkip(Track track, {required double completion}) {
    if (_disposed ||
        _queueRevision == null ||
        !supportsMusicSource(track.provider) ||
        !completion.isFinite ||
        completion >= .5) {
      return;
    }
    final owner = _listeningOwner(app.accounts);
    if (_queueOwner != owner) {
      _queueOwner = owner;
      _queueStarted = DateTime.now();
      _skips.clear();
    }
    final now = DateTime.now();
    _skips.removeWhere((skip) => now.difference(skip.at) > _skipWindow);
    _skips.add((
      track: track,
      at: now,
      selection: app.playbackSelectionRevision,
    ));
    if (_skips.length > 3) _skips.removeAt(0);
  }

  static Set<String> _artistNames(Track track) => track.artist
      .split(RegExp(r'\s+(?:feat\.?|ft\.?|featuring)\s+|[,/、&，]'))
      .map((artist) => artist.trim().toLowerCase())
      .where((artist) => artist.isNotEmpty)
      .toSet();

  static String _recording(Track track) {
    final recording = track.extra['recordingId'];
    if (recording is String && recording.isNotEmpty) {
      return 'recording:$recording';
    }
    final title = track.title.trim().toLowerCase();
    final artist = _artistNames(track).firstOrNull;
    return artist == null || title.isEmpty ? track.key : 'track:$artist|$title';
  }

  bool get _canCorrect {
    if (_disposed ||
        !_playerVisible ||
        app.page != PageId.player ||
        !app.playing) {
      return false;
    }
    final current = app.current;
    return current != null && supportsMusicSource(current.provider);
  }

  Future<void> _correct() async {
    if (_skips.length < 3 ||
        _correction != null ||
        !_canCorrect ||
        app.loading ||
        _skips.last.selection != app.playbackSelectionRevision) {
      return;
    }
    final now = DateTime.now();
    final oldest = _skips.first.at;
    final newest = _skips.last.at;
    if (newest.difference(oldest) > _skipWindow ||
        now.difference(newest) > _skipWindow ||
        now.difference(_queueStarted) < _freshGrace) {
      return;
    }
    final last = _lastCorrection;
    if (last != null && newest.difference(last) < _correctionCooldown) return;

    final queueRevision = _queueRevision;
    final owner = _listeningOwner(app.accounts);
    if (owner != _queueOwner) return;
    final attempt = _correction = Object();
    _lastCorrection = newest;
    try {
      final queue = app.queue;
      final excluded = {
        ...queue,
        ...app.history.take(12),
      }.map(_recording).toSet();
      final artists = _skips
          .map((skip) => _artistNames(skip.track).firstOrNull)
          .whereType<String>()
          .toList();
      final repeated = artists.length >= 2 && artists.toSet().length == 1
          ? artists.first
          : null;
      final preferred = app.preferredRecommendationSource;
      final pool = preferMusicSource(
        app.home.followedBy(app.library),
        preferred,
      );
      final candidates = uniqueMusicRecordings(
        pool.where(
          (item) =>
              supportsMusicSource(item.provider) &&
              (repeated == null || !_artistNames(item).contains(repeated)) &&
              app.allowsRecommendation(item) &&
              excluded.add(_recording(item)),
        ),
      );
      final ranked = _rank(candidates.toList());
      final selected = <Track>[];
      final artistCount = <String, int>{};
      // Energy can change the order within a source, but a fallback must
      // never displace an eligible preferred track. Share the artist cap.
      void selectFrom(Iterable<Track> tracks) {
        final ordered = [
          for (final (index, track) in tracks.take(40).indexed)
            (index: index, track: track, energy: _energy(track)),
        ];
        ordered.sort(
          (a, b) => (a.index + a.energy * 6).compareTo(b.index + b.energy * 6),
        );
        for (final item in ordered) {
          final artist = _artistNames(item.track).firstOrNull;
          if (artist != null) {
            final count = artistCount[artist] ?? 0;
            if (count >= 2) continue;
            artistCount[artist] = count + 1;
          }
          selected.add(item.track);
          if (selected.length >= 8) break;
        }
      }

      if (preferred != null) {
        selectFrom(ranked.where((track) => track.provider == preferred));
      }
      if (selected.length < 8) {
        selectFrom(ranked.where((track) => track.provider != preferred));
      }
      if (selected.isEmpty ||
          !_canCorrect ||
          _queueRevision != queueRevision ||
          _listeningOwner(app.accounts) != owner) {
        return;
      }

      // playHome starts its own selection synchronously. Later selections
      // belong to the user, even if they chose the same recording.
      final replacement = _replaceQueue(selected);
      final selection = app.playbackSelectionRevision;
      await replacement;
      if (_correction != attempt ||
          !_canCorrect ||
          _listeningOwner(app.accounts) != owner ||
          _queueRevision == queueRevision ||
          app.playbackSelectionRevision != selection ||
          app.current?.key != selected.first.key ||
          app.playbackError != null) {
        return;
      }
      _caption.value = '你连续跳过了几首，已换一组歌';
      _captionTimer?.cancel();
      _captionTimer = Timer(_captionDuration, () {
        if (!_disposed) _caption.value = null;
      });
    } catch (_) {
      // An unapplied queue correction has no success caption.
    } finally {
      if (_correction == attempt) _correction = null;
    }
  }

  double _energy(Track track) {
    final value = track.extra['energy'];
    return value is num && value.isFinite
        ? value.toDouble().clamp(0.0, 1.0)
        : .5;
  }

  /// The caller asserts a fresh, complete provider directory. Playlist rows
  /// are reloaded through the existing catalog so stale snapshots cannot be
  /// mistaken for successful completion.
  Future<void> refreshTaste(
    List<Playlist> playlists, {
    required bool catalogComplete,
    bool force = false,
  }) async {
    if (_disposed) return;
    final owner = _listeningOwner(app.accounts);
    if (_activeTaste?.owner != owner && _activeTaste != null) cancelTaste();
    if (!catalogComplete || owner == null) return;
    final snapshot = List<Playlist>.unmodifiable(
      playlists.where(
        (playlist) =>
            _linkedSources.contains(playlist.provider) &&
            app.accounts[playlist.provider] != null,
      ),
    );
    final input = (owner: owner, playlists: snapshot);
    if (_activeTaste != null) {
      if (force) _queuedTaste = input;
      return;
    }
    final now = DateTime.now();
    final previous = _savedTaste(app.settings, owner);
    if (!force) {
      final persisted = previous?['derivedAt'];
      final checked = _checkedOwner == owner
          ? _checkedAt
          : persisted is num && persisted > 0
          ? DateTime.fromMillisecondsSinceEpoch(persisted.toInt() * 1000)
          : null;
      if (checked != null && now.difference(checked) < _tasteCadence) return;
      if (_failedOwner == owner &&
          _failedAt != null &&
          now.difference(_failedAt!) < _tasteBackoff) {
        return;
      }
    }
    await _distill(input);
  }

  Future<void> _distill(_TasteCheck input) async {
    _errorTimer?.cancel();
    _status.value = null;
    _activeTaste = input;
    final generation = ++_tasteGeneration;
    bool current() =>
        !_disposed &&
        generation == _tasteGeneration &&
        input.owner == _listeningOwner(app.accounts);

    try {
      final sources = <(Playlist, List<Track>)>[];
      final parallel = defaultTargetPlatform == TargetPlatform.macOS ? 2 : 4;
      for (var index = 0; index < input.playlists.length; index += parallel) {
        final batch = input.playlists.skip(index).take(parallel);
        final tracks = await Future.wait([
          for (final playlist in batch)
            _readPlaylist(playlist).timeout(const Duration(seconds: 30)),
        ]);
        if (!current()) return;
        for (final (position, playlist) in batch.indexed) {
          final rows = tracks[position];
          if (playlist.count > 0 && rows.length < playlist.count) {
            throw const FormatException('音乐资料库尚未完整读取');
          }
          sources.add((playlist, rows));
        }
      }
      if (!current()) return;
      final previous = _savedTaste(app.settings, input.owner);
      if (sources.every((slice) => slice.$2.isEmpty)) {
        if (previous != null) await app.setPref(_tasteKey(input.owner), null);
        if (current()) _markChecked(input.owner);
        return;
      }
      final playlistCount = sources.length;
      final signature = await compute(_tasteSignature, sources);
      if (!current()) return;

      if (previous?['sourceHash'] == signature) {
        _markChecked(input.owner);
        return;
      }
      _status.value = _DistillStatus(
        label: '正在分析你的口味 · 读取歌单 $playlistCount/$playlistCount',
        running: true,
      );
      final profile = await compute(_prepareTaste, sources);
      sources.clear();
      if (!current()) return;
      await app.setPref(_tasteKey(input.owner), {
        ...profile,
        'version': 2,
        'derivedAt': DateTime.now().millisecondsSinceEpoch ~/ 1000,
        'sourcePlaylistCount': playlistCount,
        'sourceHash': signature,
        'sourceProviderIds': [
          for (final provider in _linkedSources)
            if (app.accounts[provider] != null) provider,
        ],
        'sourceAccountKey': input.owner,
        'sourceDataComplete': true,
        'analysisKind': 'local',
      });
      if (current()) _markChecked(input.owner);
    } catch (_) {
      if (current()) {
        _failedOwner = input.owner;
        _failedAt = DateTime.now();
        if (_status.value?.running == true) {
          _status.value = const _DistillStatus(label: '口味分析失败，请稍后重试');
          _errorTimer = Timer(const Duration(seconds: 6), dismissError);
        }
      }
    } finally {
      if (generation == _tasteGeneration) {
        _activeTaste = null;
        if (_status.value?.running == true) _status.value = null;
        final pending = _queuedTaste;
        _queuedTaste = null;
        if (pending != null && current()) unawaited(_distill(pending));
      }
    }
  }

  void _markChecked(String owner) {
    _checkedOwner = owner;
    _checkedAt = DateTime.now();
    _failedOwner = null;
    _failedAt = null;
  }

  void cancelTaste() {
    if (_disposed) return;
    _tasteGeneration++;
    _activeTaste = null;
    _queuedTaste = null;
    _errorTimer?.cancel();
    _status.value = null;
  }

  void dismissError() {
    if (_disposed || _status.value?.running == true) return;
    _errorTimer?.cancel();
    _status.value = null;
  }

  /// Call once from app-state disposal. Existing work becomes unable to commit.
  void dispose() {
    if (_disposed) return;
    cancelTaste();
    _disposed = true;
    _poll?.cancel();
    _captionTimer?.cancel();
    _errorTimer?.cancel();
    _status.dispose();
    _caption.dispose();
  }
}
