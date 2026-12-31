import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:ui' show FramePhase, FrameTiming;

import 'catalog_cache.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/scheduler.dart' show SchedulerBinding;
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart' show Orientation;
import 'package:shared_preferences/shared_preferences.dart';
import 'package:share_plus/share_plus.dart';
import 'package:path/path.dart' as path;
import 'package:path_provider/path_provider.dart';

import 'assistant.dart';
import 'bridge.dart';
import 'core.dart';
import 'engine.dart';
import 'entry/user_facts.dart' show entryFactsPreferenceKey;
import 'listening.dart';
import 'music_taste.dart';
import 'public_artwork.dart';
import 'qq.dart';
import 'room.dart';

class _PlayerFrameStats {
  int count = 0, over8 = 0, over16 = 0, maxBuild = 0, maxRaster = 0;
  int _first = 0, _last = 0, _maxGap = 0;

  void add(FrameTiming timing, int vsync) {
    if (count == 0) {
      _first = vsync;
    } else if (vsync - _last > _maxGap) {
      _maxGap = vsync - _last;
    }
    _last = vsync;
    final build = timing.buildDuration.inMicroseconds;
    final raster = timing.rasterDuration.inMicroseconds;
    count++;
    if (build > maxBuild) maxBuild = build;
    if (raster > maxRaster) maxRaster = raster;
    // The two stages are pipelined. These are workload thresholds, not
    // presented frames or dropped-frame counts.
    if (build > 8333 || raster > 8333) over8++;
    if (build > 16666 || raster > 16666) over16++;
  }

  @override
  String toString() {
    // Flutter's frame cadence, not the physical panel's presentation rate.
    final cadence = _last > _first
        ? ((count - 1) * 1000000 / (_last - _first)).toStringAsFixed(1)
        : '-';
    return 'n=$count flutterFps=$cadence maxGapUs=$_maxGap '
        'buildMaxUs=$maxBuild rasterMaxUs=$maxRaster >8.33ms=$over8 >16.67ms=$over16';
  }
}

// At most one current and one upcoming lookup. A queue handoff transfers
// ownership of the in-flight request as well as any already resolved cover.
class _ArtworkLookup {
  _ArtworkLookup(this.original, this.motion);

  final Track original;
  final bool motion;
  Track? display;
  PublicArtworkRequest? request;
  Timer? delay;

  void cancel() {
    delay?.cancel();
    request?.close();
    request = null;
  }
}

class AppState extends PlaybackEngine {
  final stack = <PageId>[PageId.welcome];
  @override
  PageId get page => stack.last;
  String? heroTag;
  // Only the entry intent travels with navigation. Once open, the player
  // owns its animation and keeps the current view under the queue.
  bool _playerStartsWithLyrics = false;
  bool get playerStartsWithLyrics => _playerStartsWithLyrics;
  int _generation = 0, _accountQuery = 0;
  Future<void>? _refreshingAccounts;
  bool _checkingAccountStatus = false;
  Completer<void>? _signingOut;
  bool _disposed = false;
  late final SharedPreferences storage;
  late final Directory directory;
  late final RoomController room = RoomController(
    this,
    localPlayRequested: () => localPlayRequested,
    pauseLocal: pauseLocal,
    resumeLocal: resumeLocal,
    readLocalLyrics: _loadLyrics,
    resolveSource: _roomSource,
    onRemoved: downrank,
  );
  @override
  Json settings = {};
  @override
  Json accounts = {};
  @override
  List<Track> history = [];
  @override
  List<Playlist> playlists = [];
  @override
  List<Track> home = [];
  @override
  String? playbackError;
  @override
  int playbackSelectionRevision = 0;
  final notices = ValueNotifier<String?>(null);
  final _likes = <String>{}, _pendingLikes = <String>{};
  late final CatalogCache catalog;
  static const _defaultSearchSources = ['netease', 'qq'];
  static const _searchSourceKey = 'searchProviderIds';
  static const _preferredSourceKey = 'preferredSearchProviderId';
  static const _accountsKey = 'pipo.accounts';
  bool _directoryComplete = false;
  @override
  bool get playlistDirectoryComplete => _directoryComplete;
  bool _playerVisible = false;
  bool _foreground = true;
  late final ListeningController listening = ListeningController(
    this,
    rank: rankHome,
    replaceQueue: (tracks) => playHome(tracks),
    readPlaylist: _readForTaste,
  );

  void setPlayerVisible(bool value) {
    _playerVisible = value;
    _updateVisibility();
  }

  void setForeground(bool value) {
    _foreground = value;
    _updateVisibility();
  }

  void _updateVisibility() {
    if (!_disposed) {
      if (_refiningHome != null && (!_foreground || page != PageId.home)) {
        _homeTastePending = true;
        _refiningHome = null;
      }
      if (_homeTastePending && _foreground && page == PageId.home) {
        _homeTastePending = false;
        if (accounts.isNotEmpty && (isDesktop || home.isNotEmpty)) {
          unawaited(
            _refineHome(home, discovery: {..._homeDiscovery}, seen: const {}),
          );
        }
      }
      _syncArtwork();
      listening.setPlayerVisible(
        _playerVisible && _foreground && page == PageId.player && !room.active,
      );
    }
  }

  @override
  void onManualSkip(Track track, double completion) {
    _homeInteraction++;
    if (assistantControlsQueue) return;
    listening.recordSkip(track, completion: completion);
  }

  @override
  void onPlaybackOverride() => listening.cancelCorrection();

  @override
  void onQueueRevision(int revision) {
    _homeInteraction++;
    listening.queueChanged(revision);
  }

  void _showCorrection() {
    final text = listening.correctionCaption.value;
    if (text != null && !_disposed) showAssistantCaption(this, text);
  }

  @override
  late MusicTaste musicTaste;
  @override
  int tasteRevision = DateTime.now().microsecondsSinceEpoch;

  void _projectTaste({required bool refreshExplicit}) {
    final previous = settings['tasteProfile'];
    final profile = listeningTasteProfile(settings, accounts);
    if (profile == null) {
      settings.remove('tasteProfile');
    } else {
      settings['tasteProfile'] = profile;
    }
    if (refreshExplicit) {
      musicTaste = MusicTaste.read(settings, entryFactsPreferenceKey(this));
    }
    settings['tastePreferences'] = musicTaste.ordered;
    if (refreshExplicit || !identical(previous, profile)) tasteRevision++;
  }

  final _lyricCache = <String, Future<Json>>{};
  final routeChanges = ValueNotifier<int>(0);
  @override
  int get navigationRevision => routeChanges.value;
  final _log = <String>[];
  int _refreshId = 0;
  Future<void>? _refreshing;
  (int, int, String)? _refreshScope;
  Future<void> _writes = Future.value();

  @override
  List<Track> get library => catalog.all;
  List<Track> _unique(Iterable<Track> input) {
    final seen = <String>{};
    return input.where((t) => seen.add(t.key)).toList();
  }

  String get _owner =>
      ['netease', 'qq'].map((p) => accounts[p]?['id'] ?? '-').join('.');
  String _key(String name) => 'pipo.$_owner.$name';
  String get _configKey => 'pipo.settings';
  dynamic _read(String key, dynamic fallback) {
    try {
      return jsonDecode(storage.getString(key) ?? 'null') ?? fallback;
    } catch (_) {
      return fallback;
    }
  }

  List<Track> _readTracks(String key) => (_read(key, []) as List)
      .whereType<Json>()
      .where(_visibleSavedRow)
      .map(Track.fromJson)
      .toList();

  bool _visibleSavedRow(Json row) => supportsMusicSource('${row['provider']}');

  Future<bool> _storeCollection(String name, List<Object> items) =>
      storage.setString(_key(name), jsonEncode(items));

  Future<bool> _storeAccounts() async {
    try {
      if (await storage.setString(_accountsKey, jsonEncode(accounts))) {
        return true;
      }
      _record('accounts.save');
    } catch (error) {
      _record('accounts.save', error);
    }
    return false;
  }

  void _projectSearchSources(Json values) {
    final configured = values[_searchSourceKey];
    final selected = configured is List
        ? configured
              .whereType<String>()
              .where(_defaultSearchSources.contains)
              .toList()
        : <String>[];
    final sources = selected.isEmpty ? _defaultSearchSources : selected;
    values[_searchSourceKey] = sources;
    if (!sources.contains(values[_preferredSourceKey])) {
      values[_preferredSourceKey] = sources.first;
    }
  }

  static const _coverChannel = MethodChannel('app.pipo.flutter/cover');
  Orientation? _playerOrientation;

  // The full queue shares the player's controls, unlike the mini-player queue.
  bool get _hasPlayerControls =>
      page == PageId.player ||
      (page == PageId.queue &&
          stack.length > 1 &&
          stack[stack.length - 2] == PageId.player);

  @override
  Future<void> setPlayerOrientation(Orientation target) async {
    if (!isPhoneDevice || !_hasPlayerControls || _playerOrientation == target) {
      return;
    }
    if (_playerOrientation == Orientation.portrait) _stopPortraitWatch();
    _playerOrientation = target;
    try {
      await SystemChrome.setPreferredOrientations(
        target == Orientation.landscape
            ? [
                DeviceOrientation.landscapeLeft,
                DeviceOrientation.landscapeRight,
              ]
            : [DeviceOrientation.portraitUp],
      );
      // Manual landscape lasts until the user switches back or leaves the
      // player. As before, release portrait once the phone itself is upright.
      if (_playerOrientation != target || target == Orientation.landscape) {
        return;
      }
      _coverChannel.setMethodCallHandler((call) async {
        if (call.method == 'upright' &&
            _playerOrientation == Orientation.portrait) {
          _releasePlayerOrientation();
        }
      });
      await _coverChannel.invokeMethod<void>('portrait');
    } on PlatformException {
      if (_playerOrientation == target) _releasePlayerOrientation();
    } on MissingPluginException {
      if (_playerOrientation == target) _releasePlayerOrientation();
    }
  }

  void _stopPortraitWatch() {
    _coverChannel.setMethodCallHandler(null);
    unawaited(_stopWatchingOrientation());
  }

  void _releasePlayerOrientation() {
    if (_playerOrientation == null) return;
    if (_playerOrientation == Orientation.portrait) _stopPortraitWatch();
    _playerOrientation = null;
    unawaited(SystemChrome.setPreferredOrientations([]));
  }

  Future<void> _stopWatchingOrientation() async {
    try {
      await _coverChannel.invokeMethod<void>('stopOrientation');
    } on MissingPluginException {
      // The phone activity may already have detached its method channel.
    } on PlatformException {
      // Unlocking the system orientation is independent of observer cleanup.
    }
  }

  // Persist only a relative file name. iOS can relocate the app container.
  final _coverNames = <String, String>{};
  String get _coverRoot => path.join(directory.path, 'PipoCovers');
  Playlist _withCover(Playlist list) {
    final file = _coverNames[list.key];
    return list.withCover(file == null ? null : path.join(_coverRoot, file));
  }

  @override
  Future<void> setPlaylistCover(Playlist group, String? file) async {
    final owner = _owner;
    final key = _key('covers');
    final previous = _coverNames[group.key];
    if (!playlists.any((p) => p.key == group.key)) {
      throw StateError('歌单已变更');
    }
    if (file != null &&
        (!await FileSystemEntity.identical(path.dirname(file), _coverRoot) ||
            !file.endsWith('.jpg') ||
            !await File(file).exists())) {
      throw StateError('无法保存封面，请重新选择图片');
    }
    if (owner != _owner) return;
    final next = {..._coverNames};
    if (file == null) {
      next.remove(group.key);
    } else {
      next[group.key] = path.basename(file);
    }
    if (!await storage.setString(key, jsonEncode(next))) {
      throw StateError(file == null ? '恢复封面失败，请重试' : '无法保存封面，请重新选择图片');
    }
    if (owner == _owner) {
      _coverNames
        ..clear()
        ..addAll(next);
      playlists = [
        for (final p in playlists) p.key == group.key ? _withCover(p) : p,
      ];
      _changed();
    }
    if (previous != null && !next.containsValue(previous)) {
      final stale = File(path.join(_coverRoot, previous));
      try {
        await stale.delete();
      } on FileSystemException {
        // Missing local artwork must not undo a successful restoration.
      }
    }
  }

  Future<void> _restoreCollection({bool rerankHome = true}) async {
    _coverNames.clear();
    final covers = _read(_key('covers'), {});
    if (covers is Json) {
      for (final entry in covers.entries) {
        final file = entry.value;
        if (file is String &&
            path.basename(file) == file &&
            file.endsWith('.jpg')) {
          _coverNames[entry.key] = file;
        }
      }
    }
    _directoryComplete = false;
    listening.cancelTaste();
    _projectTaste(refreshExplicit: true);
    _likes
      ..clear()
      ..addAll((_read(_key('likes'), []) as List).whereType<String>());
    catalog.reset();
    _resetArtwork();
    _lyricCache.clear();
    history = _readTracks(_key('history'));
    playlists = (_read(_key('playlists'), []) as List)
        .whereType<Json>()
        .where(_visibleSavedRow)
        .map(Playlist.fromJson)
        .map(_withCover)
        .toList();
    final savedHome = (_read(_key('home'), []) as List).whereType<Json>().where(
      _visibleSavedRow,
    );
    _homeOwner = _owner;
    _homeTastePending = false;
    _refiningHome = null;
    _homeDiscovery.clear();
    resetPreferredRecordings();
    _homeCandidates = const [];
    home = [for (final row in savedHome) Track.fromJson(row)];
    for (final (index, row) in savedHome.indexed) {
      if (row['homeDiscovery'] == true) _homeDiscovery.add(home[index].key);
    }
    if (home.isEmpty) home = library;
    if (rerankHome) await _setHome(const [], notify: false);
  }

  Future<void> initialize() async {
    storage = await SharedPreferences.getInstance();
    directory = await getApplicationSupportDirectory();
    await Bridge.init(path.join(directory.path, 'Pipo'));
    settings = {
      'smartSeamlessPlayback': true,
      _searchSourceKey: _defaultSearchSources,
      _preferredSourceKey: 'netease',
      ...Map<String, dynamic>.from(_read(_configKey, {})),
    };
    final sources = settings[_searchSourceKey];
    final retired =
        sources is List &&
        sources.whereType<String>().any((id) => !supportsMusicSource(id));
    // Retain the existing cover-only opt-in without retaining a music source.
    if (retired) settings['publicMotionArtwork'] = true;
    final migrateSources =
        retired || !supportsMusicSource('${settings[_preferredSourceKey]}');
    _projectSearchSources(settings);
    catalog = CatalogCache(await getTemporaryDirectory());
    accounts = Map<String, dynamic>.from(_read(_accountsKey, {}));
    final accountCount = accounts.length;
    accounts.removeWhere((provider, _) => !supportsMusicSource(provider));
    if (accounts.length != accountCount) await _storeAccounts();
    final migrated = MusicTaste.migrate(
      settings,
      entryFactsPreferenceKey(this),
    );
    await _restoreCollection(rerankHome: false);
    if (accounts.isNotEmpty) stack[0] = PageId.home;
    listening.correctionCaption.addListener(_showCorrection);
    if (supportsListeningRoom) room.addListener(_roomChanged);
    await initEngine();
    addListener(_syncArtwork);
    if (migrated || migrateSources) {
      // The effective view is usable even if this disk write must be retried
      // with the next settings change.
      await setPrefs(const {}).catchError((Object e) {
        _record('taste.migration', e);
      });
    }
    await _setHome(const [], notify: false);
    unawaited(
      startAssistantServices(this).catchError((Object e) {
        _record('assistant', e);
      }),
    );
    // A provider can finish saving before the Flutter snapshot is written.
    final startup = accounts.isEmpty
        ? _loadAccounts(restoreSaved: true)
        : refreshAccounts();
    unawaited(startup.catchError((Object e) => _record('account', e)));
  }

  void _record(String event, [Object? failure]) {
    if (_log.length >= 300) _log.removeAt(0);
    _log.add(
      '${DateTime.now().toIso8601String()}  $event${failure == null ? '' : ' · ${failure.runtimeType}'}',
    );
  }

  @override
  void recordRecommendation(String event) => _record(event);

  final _playerSamples = <void Function(List<FrameTiming>), VoidCallback>{};
  VoidCallback? _closeSample;

  void _collectPlayerFrames(List<FrameTiming> timings) {
    for (final collect in _playerSamples.keys) {
      collect(timings);
    }
  }

  // Release builds report timings in batches. A quick return can happen
  // before the last batch arrives. Keep one listener and disjoint windows.
  VoidCallback samplePlayerEntry(String source, Duration transition) {
    _closeSample?.call();
    final scheduler = SchedulerBinding.instance;
    final start = scheduler.currentSystemFrameTimeStamp.inMicroseconds;
    final flight = _PlayerFrameStats(), settled = _PlayerFrameStats();
    var end = start + 3000000;
    late Timer stop;
    late final VoidCallback finish;
    void leave() {
      if (_closeSample != leave) return;
      _closeSample = null;
      final now = scheduler.currentSystemFrameTimeStamp.inMicroseconds;
      if (now < end) {
        end = now + 1;
        stop.cancel();
        stop = Timer(const Duration(milliseconds: 1200), finish);
      }
      routeChanges.removeListener(leave);
    }

    void collect(List<FrameTiming> timings) {
      for (final timing in timings) {
        final vsync = timing.timestampInMicroseconds(FramePhase.vsyncStart);
        if (vsync < start || vsync >= end) continue;
        (vsync - start < transition.inMicroseconds ? flight : settled).add(
          timing,
          vsync,
        );
      }
    }

    finish = () {
      stop.cancel();
      if (_closeSample == leave) _closeSample = null;
      _playerSamples.remove(collect);
      if (_playerSamples.isEmpty) {
        scheduler.removeTimingsCallback(_collectPlayerFrames);
      }
      routeChanges.removeListener(leave);
      if (!_disposed && flight.count + settled.count > 0) {
        _record(
          'player.frames source=$source flight[$flight] settled[$settled]',
        );
      }
    };

    if (_playerSamples.isEmpty) {
      scheduler.addTimingsCallback(_collectPlayerFrames);
    }
    _playerSamples[collect] = finish;
    _closeSample = leave;
    routeChanges.addListener(leave);
    stop = Timer(const Duration(milliseconds: 4200), finish);
    return leave;
  }

  Future<String> _diagnosticVersion() async {
    if (!isMobilePlatform) return 'Pipo';
    try {
      final version = await phoneSystemUi.invokeMethod<String>(
        'diagnosticVersion',
      );
      if (version != null && version.isNotEmpty) return 'Pipo $version';
    } on MissingPluginException {
      // A retained audio engine may momentarily have no attached host.
    } on PlatformException {
      // Export the remaining diagnostics even without package metadata.
    }
    return 'Pipo';
  }

  @override
  Future<String> diagnosticsText() async => [
    await _diagnosticVersion(),
    Platform.operatingSystemVersion,
    '${accounts.keys.join(", ")} · ${playlists.length} playlists · ${queue.length} queued',
    ..._log,
  ].join('\n');
  @override
  Future<void> exportDiagnostics() async {
    final bytes = utf8.encode(await diagnosticsText());
    await SharePlus.instance.share(
      ShareParams(
        files: [XFile.fromData(bytes, mimeType: 'text/plain')],
        fileNameOverrides: ['Pipo-diagnostics.txt'],
        sharePositionOrigin: const Rect.fromLTWH(20, 20, 1, 1),
      ),
    );
  }

  void _changed() {
    if (!_disposed) notifyListeners();
  }

  @override
  void report(String? message) {
    if (_disposed) return;
    if (message == notices.value) notices.value = null;
    notices.value = message;
    if (message != null) _record('notice');
  }

  @override
  void reportPlayback(String? message) {
    playbackError = message;
    report(message);
  }

  @override
  void go(PageId destination, {bool showLyrics = false}) =>
      _navigate(destination, showLyrics: showLyrics);

  @override
  void openQueuePlayer({bool showLyrics = false}) =>
      _navigate(PageId.player, fromQueue: true, showLyrics: showLyrics);

  void _navigate(
    PageId destination, {
    bool showLyrics = false,
    bool syncFollows = false,
    bool fromQueue = false,
  }) {
    if (!supportsListeningRoom && destination == PageId.together) return;
    if (page == destination) return;
    if ((usesDesktopLayout || fromQueue) &&
        stack.length > 1 &&
        page == PageId.queue &&
        destination == PageId.player) {
      // The open queue owns its outgoing flight. Replace it in one navigation
      // update, without briefly uncovering the dock or starting a second Hero.
      stack.removeLast();
      if (page == PageId.player) {
        routeChanges.value++;
        _updateVisibility();
        _changed();
        return;
      }
      heroTag = 'queue:${current?.key}';
    }
    if (destination == PageId.player) _playerStartsWithLyrics = showLyrics;
    if (destination != PageId.queue && destination != PageId.player) {
      heroTag = null;
    }
    _record('open ${destination.name}');
    if (destination == PageId.home ||
        destination == PageId.library ||
        destination == PageId.welcome) {
      stack
        ..clear()
        ..add(destination);
    } else if (stack.contains(destination)) {
      stack.removeRange(stack.indexOf(destination) + 1, stack.length);
    } else {
      stack.add(destination);
    }
    if (!_hasPlayerControls) _releasePlayerOrientation();
    routeChanges.value++;
    _updateVisibility();
    if (destination == PageId.taste) {
      unawaited(
        listening.refreshTaste(playlists, catalogComplete: _directoryComplete),
      );
    }
    if (destination == PageId.home && home.isEmpty && !syncFollows) {
      unawaited(refreshHomeRecommendations());
    }
    _changed();
  }

  @override
  void back() {
    if (stack.length > 1) {
      stack.removeLast();
      if (!_hasPlayerControls) _releasePlayerOrientation();
      if (![PageId.player, PageId.queue].contains(page)) heroTag = null;
      routeChanges.value++;
      _updateVisibility();
      _changed();
    }
  }

  @override
  Future<void> setPref(String key, dynamic value) => setPrefs({key: value});
  @override
  Future<void> setPrefs(Json patch) => _commitSettings(() => patch);

  @override
  Future<void> updateTasteMemory(
    String key, {
    required int expectedRevision,
    Json? fact,
  }) => _commitSettings(() {
    if (expectedRevision != tasteRevision ||
        musicTaste.settingsKey != entryFactsPreferenceKey(this)) {
      throw StateError('偏好已更新，请重新查询');
    }
    if (musicTaste.facts[key]?['fromSettings'] == true) {
      throw StateError('请在设置的「关于你」中修改这条偏好');
    }
    final updated = {...musicTaste.memory};
    if (fact != null) {
      if (fact['key'] != key) throw StateError('偏好不匹配');
      updated[key] = fact;
    } else if (updated.remove(key) == null) {
      throw StateError('没有找到该偏好');
    }
    final field = MusicTaste.memoryKey(musicTaste.settingsKey);
    return {field: updated.values.toList()};
  });

  Future<void> _commitSettings(Json Function() prepare) {
    final change = _writes.then((_) async {
      final patch = prepare();
      final next = {...settings, ...patch}..removeWhere((k, v) => v == null);
      final changedFacts = patch.keys
          .where(
            (key) =>
                key.startsWith('userFacts:') &&
                !key.endsWith('.updatedAt') &&
                settings[key] != patch[key],
          )
          .toSet();
      for (final factsKey in changedFacts) {
        if (patch[factsKey] == '' || patch[factsKey] == null) {
          next.remove(factsKey);
          next.remove('$factsKey.updatedAt');
        } else {
          next['$factsKey.updatedAt'] = DateTime.now().millisecondsSinceEpoch;
        }
      }
      _projectSearchSources(next);
      final saved = {...next}
        ..remove('tasteProfile')
        ..remove('tastePreferences');
      if (!await storage.setString(_configKey, jsonEncode(saved))) {
        throw StateError('保存设置失败，请重试');
      }
      final revision = tasteRevision;
      final activeKey = entryFactsPreferenceKey(this);
      final catalogsChanged =
          (patch.containsKey(_searchSourceKey) ||
              patch.containsKey(_preferredSourceKey)) &&
          (next[_preferredSourceKey] != settings[_preferredSourceKey] ||
              !listEquals(
                next[_searchSourceKey] as List?,
                settings[_searchSourceKey] as List?,
              ));
      next['tasteProfile'] = settings['tasteProfile'];
      settings = next;
      _projectTaste(
        refreshExplicit:
            musicTaste.settingsKey != activeKey ||
            changedFacts.contains(activeKey) ||
            patch.containsKey(MusicTaste.memoryKey(activeKey)),
      );
      if (!_disposed && (revision != tasteRevision || catalogsChanged)) {
        _homeInteraction++;
        _homeTastePending =
            (isDesktop || catalogsChanged) && page != PageId.home;
        if (revision != tasteRevision) refreshQueueTaste();
        // A taste-only reorder has no new discoveries of its own. Let an
        // in-flight phone batch publish its candidates before reranking them.
        final pending = catalogsChanged ? null : _phoneHomeSort;
        if (catalogsChanged) _refiningHome = null;
        var reorder = true;
        if (pending != null) {
          final owner = (_accountQuery, _generation, _homeRevision, _rankingId);
          await pending.catchError((Object _) => null);
          // A newer request already captured the updated preferences.
          reorder =
              owner == (_accountQuery, _generation, _homeRevision, _rankingId);
        }
        if (reorder) {
          await _setHome(
            const [],
            notify: false,
            refine: (isDesktop || catalogsChanged) && page == PageId.home,
          );
        }
      }
      if (patch.containsKey('playbackMode')) applyManualPlaybackMode();
      final trim = patch.containsKey('cacheMaxMb') ? trimAudioCache() : null;
      _changed();
      if (trim != null) await trim;
    });
    _writes = change.catchError((Object e) {
      _record('settings', e);
    });
    return change;
  }

  @override
  Future<void> refreshAccounts({
    String? connectedProvider,
    bool syncLibrary = true,
  }) async {
    while (_signingOut != null) {
      await _signingOut!.future;
      if (connectedProvider == null && accounts.isEmpty) return;
    }
    if (_disposed) return;
    final pending = _refreshingAccounts;
    // A full refresh after login must supersede a Settings-only check that
    // may already have read the previous account.
    if (connectedProvider == null &&
        pending != null &&
        (!syncLibrary || !_checkingAccountStatus)) {
      return pending;
    }
    _checkingAccountStatus = !syncLibrary && connectedProvider == null;
    final request = _loadAccounts(
      connectedProvider: connectedProvider,
      statusOnly: _checkingAccountStatus,
    );
    _refreshingAccounts = request;
    try {
      await request;
    } finally {
      if (identical(_refreshingAccounts, request)) {
        _refreshingAccounts = null;
        _checkingAccountStatus = false;
      }
    }
  }

  Future<void> _loadAccounts({
    String? connectedProvider,
    bool restoreSaved = false,
    bool statusOnly = false,
  }) async {
    // Opening Settings verifies the profiles but must not supersede a library
    // refresh or home ranking already in progress for the same accounts.
    var id = statusOnly ? _accountQuery : ++_accountQuery;
    final qqReady = _qqAccountReady;
    final route = routeChanges.value;
    final updated = Json.of(accounts);
    final verified = <String>{};
    Future<void> get(String provider, Future<dynamic> Function() load) async {
      try {
        final a = await load().timeout(const Duration(seconds: 12));
        if (a == null) {
          updated.remove(provider);
        } else {
          verified.add(provider);
          updated[provider] = {
            ...a as Json,
            'id': (a['userId'] ?? a['id']).toString(),
          };
        }
      } catch (e) {
        _record(provider, e);
      }
    }

    await Future.wait([
      if (restoreSaved ||
          (connectedProvider == 'qq' && !accounts.containsKey('netease')))
        get('netease', () => Bridge.call('netease_account_if_saved'))
      else
        get('netease', () => Bridge.call('netease_account')),
      get('qq', Qq.account),
    ]);
    if (id != _accountQuery || _disposed) return;
    if (restoreSaved && updated.isEmpty) return;
    if (connectedProvider != null && !verified.contains(connectedProvider)) {
      throw StateError('账号状态刷新失败，请重试');
    }
    final previous = _owner;
    accounts = updated;
    final ownerChanged = previous != _owner;
    final availabilityChanged = qqReady != _qqAccountReady;
    if (statusOnly && (ownerChanged || availabilityChanged)) {
      id = ++_accountQuery;
    }
    if (ownerChanged) {
      _generation++;
      playbackSelectionRevision++;
      if (!isDesktop) room.accountChanged();
    }
    final saved = _storeAccounts();
    await Future.wait([
      if (ownerChanged) _restoreCollection(),
      if (ownerChanged) resetPlaybackForAccount(),
    ]);
    final persisted = await saved;
    if (id != _accountQuery || _disposed) return;
    if (accounts.isNotEmpty) {
      final finishingLogin =
          connectedProvider != null &&
          page == PageId.login &&
          route == routeChanges.value;
      if (page == PageId.welcome ||
          (finishingLogin && stack.first == PageId.welcome)) {
        // refresh() below owns the first daily and FM requests.
        _navigate(PageId.home, syncFollows: true);
      } else if (finishingLogin) {
        back();
      } else if (restoreSaved &&
          page == PageId.login &&
          stack.first == PageId.welcome) {
        // Keep the login page and any scan above it while fixing its return path.
        stack[0] = PageId.home;
        routeChanges.value++;
      }
    } else if (previous != _owner) {
      go(PageId.welcome);
    }
    _changed();
    if (!persisted) report('账号状态保存失败，请重试');
    if (!statusOnly ||
        ownerChanged ||
        availabilityChanged ||
        !_directoryComplete) {
      await refresh();
    }
  }

  @override
  Future<void> logout(String provider) async {
    if (!supportsMusicSource(provider)) return;
    while (_signingOut != null) {
      await _signingOut!.future;
    }
    if (_disposed || !accounts.containsKey(provider)) return;
    final done = _signingOut = Completer<void>();
    _refreshingAccounts = null;
    _checkingAccountStatus = false;
    final id = ++_accountQuery;
    final bool persisted;
    try {
      if (provider == 'qq') {
        await Qq.logout();
      } else if (provider == 'netease') {
        await Bridge.call('netease_logout');
      }
      if (_disposed) return;
      _generation++;
      playbackSelectionRevision++;
      accounts.remove(provider);
      if (!isDesktop) room.accountChanged();
      final saved = _storeAccounts();
      await Future.wait([_restoreCollection(), resetPlaybackForAccount()]);
      persisted = await saved;
      if (_disposed) return;
      if (accounts.isEmpty) go(PageId.welcome);
      _changed();
    } finally {
      _signingOut = null;
      done.complete();
    }
    if (accounts.isNotEmpty) await refresh();
    if (!persisted && id == _accountQuery && !_disposed) {
      throw StateError('账号已退出，本机状态保存失败');
    }
  }

  Future<List<Track>> _netease(String name, [Json args = const {}]) =>
      Bridge.callMapped('netease_$name', args, _decodeTracks);

  static List<Track> _decodeTracks(dynamic data) {
    final rows = data is List ? data : data['tracks'] as List;
    return rows.whereType<Json>().map(Track.fromJson).toList();
  }

  static List<Playlist> Function(dynamic) _decodePlaylists(
    String uid,
    Set<String> knownFavorites,
  ) =>
      (dynamic rows) => [
        for (final row in (rows as List).whereType<Json>())
          Playlist.fromJson({
            ...row,
            'owned': row['userId'].toString() == uid,
            // A missing type is not an explicit 0. Only trust an established
            // association for this owner's playlist, never an editable title.
            if (row['specialType'] == null && row['favorite'] is! bool)
              'favorite':
                  row['userId'].toString() == uid &&
                  knownFavorites.contains(row['id'].toString()),
          }),
      ];

  Future<List<Track>> _homeTracks(String event, String name) async {
    try {
      return await _netease(name).timeout(const Duration(seconds: 9));
    } catch (e) {
      _record(event, e);
      return [];
    }
  }

  @override
  Future<void> refresh() {
    final scope = (_accountQuery, _generation, _owner);
    final pending = _refreshing;
    if (pending != null && _refreshScope == scope) return pending;
    _refreshScope = scope;
    final request = _refreshLibrary();
    _refreshing = request;
    return request.whenComplete(() {
      if (identical(_refreshing, request)) _refreshing = null;
    });
  }

  Future<void> _refreshLibrary() async {
    final request = ++_refreshId, scope = _generation;
    final homeId = ++_homeRevision;
    final owner = _owner;
    final account = _accountQuery;
    final lists = <String, List<Playlist>>{};
    bool current() =>
        !_disposed &&
        request == _refreshId &&
        account == _accountQuery &&
        scope == _generation &&
        owner == _owner;
    Future<void> collect(String label, Future<void> Function() f) async {
      try {
        await f().timeout(const Duration(seconds: 18));
      } catch (e) {
        _record(label, e);
      }
    }

    final uid = accounts['netease']?['id'];
    bool needsPreferred(String? source) =>
        source != null &&
        (home.length < 24 ||
            home.take(24).any((track) => track.provider != source));
    final needsFallback =
        preferredRecommendationSource != 'qq' ||
        !_qqAccountReady ||
        needsPreferred('qq');
    final discovery =
        Future.wait([
          if (uid != null && needsFallback)
            _homeTracks('daily', 'daily_recommended_tracks'),
          if (uid != null && needsFallback && page != PageId.welcome)
            _homeTracks('fm', 'personal_fm_tracks'),
        ]).then((batches) async {
          final results = batches.expand((tracks) => tracks).toList();
          if (current() &&
              homeId == _homeRevision &&
              results.any((track) => !_homeDiscovery.contains(track.key))) {
            await _setHome(results);
          }
          return results;
        });
    final directory =
        Future.wait([
          if (uid != null)
            collect('playlists', () async {
              lists['netease'] = await Bridge.callMapped(
                'netease_user_playlists',
                {'uid': int.parse('$uid'), 'limit': 1000},
                _decodePlaylists('$uid', {
                  for (final p in playlists)
                    if (p.provider == 'netease' && p.owned && p.favorite) p.id,
                }),
              );
            }),
          if (_qqAccountReady)
            collect('qq.playlists', () async {
              lists['qq'] = await Qq.playlists();
            }),
        ]).then((_) async {
          if (!current()) return;
          _directoryComplete = accounts.keys
              .where((source) => source == 'netease' || source == 'qq')
              .every(lists.containsKey);
          final previous = {for (final p in playlists) p.key: p};
          playlists = [
            for (final provider in accounts.keys)
              ...(lists[provider]?.map(_withCover) ??
                  playlists.where((p) => p.provider == provider)),
          ];
          for (final p in playlists) {
            final old = previous[p.key];
            if (old != null &&
                (old.count != p.count || old.updateTime != p.updateTime)) {
              catalog.markStale(_key(p.key));
            }
          }
          catalog.retain(playlists.map((p) => _key(p.key)));
          final saved = _storeCollection('playlists', playlists);
          _changed();
          try {
            if (!await saved && current()) _record('playlists.save');
          } catch (error) {
            if (current()) _record('playlists.save', error);
          }
        });
    // The preferred library need not wait for a slower fallback catalogue.
    await directory;
    if (!current()) return;
    final preferred = preferredRecommendationSource;
    var preferredLoaded = false;
    final favorites = playlists.where((p) => p.owned && p.favorite).toList();
    final ordered = [
      ...favorites.where((p) => p.provider == preferred),
      ...favorites.where((p) => p.provider != preferred),
    ];
    for (final list in ordered) {
      if (list.provider == 'qq' && !_qqAccountReady) continue;
      var addedPreferred = false;
      await collect('favorites', () async {
        final items = await tracks(list, refresh: true);
        if (items.isNotEmpty &&
            list.provider == preferredRecommendationSource) {
          addedPreferred = preferredLoaded = true;
        }
      });
      if (!current()) return;
      // Do not keep showing a fallback-only wall while the other account's
      // favourites are still loading. The final pass includes both catalogues.
      if (addedPreferred &&
          list != ordered.last &&
          needsPreferred(list.provider)) {
        await _setHome(const []);
        if (!current()) return;
      }
    }
    final qqSample = <Track>[];
    if (_qqAccountReady &&
        preferredRecommendationSource == 'qq' &&
        !preferredLoaded &&
        !home
            .followedBy(library)
            .followedBy(history)
            .any((t) => t.provider == 'qq')) {
      // An empty Likes list is common on a fresh account. Only read one
      // page from an existing playlist and never cache it as the full list.
      final seed = lists['qq']
          ?.where((p) => !p.favorite && p.count > 0)
          .firstOrNull;
      if (seed != null) {
        await collect('qq.home', () async {
          final page = await Qq.tracks(seed, firstPageOnly: true);
          if (current() &&
              _qqAccountReady &&
              preferredRecommendationSource == 'qq') {
            qqSample.addAll(page.where((t) => !isTrialAudio(t.extra)).take(24));
          }
        });
      }
    }
    final discovered = await discovery;
    if (!current()) return;
    if (homeId == _homeRevision) {
      await _setHome([...qqSample, ...discovered], refine: true);
    } else if ((preferredLoaded || qqSample.isNotEmpty) &&
        needsPreferred(preferredRecommendationSource)) {
      // A newer batch owns the wall. Incorporate the now-loaded favourites
      // without replaying the earlier daily/FM response over that batch.
      await _setHome(qqSample, refine: true);
    }
    if (!current()) return;
    if (page == PageId.taste ||
        (playlists.isNotEmpty &&
            playlists.every((list) => catalog.loaded(_key(list.key))))) {
      unawaited(
        listening.refreshTaste(playlists, catalogComplete: _directoryComplete),
      );
    }
  }

  int _homeRevision = 0, _rankingId = 0;
  int _homeInteraction = 0;
  Future<List<Track>?>? _phoneHomeSort;
  (int, int, String?) get _homeActivity =>
      (_homeInteraction, routeChanges.value, history.firstOrNull?.key);
  bool _homeTastePending = false;
  Object? _refiningHome;
  String? _homeOwner;
  final _homeDiscovery = <String>{};
  List<Track> _homeCandidates = const [];

  void _storeHome() {
    if (_homeOwner != _owner) return;
    unawaited(
      _storeCollection('home', [
        for (final track in home.take(180))
          {
            ...track.toJson(),
            if (_homeDiscovery.contains(track.key)) 'homeDiscovery': true,
          },
      ]),
    );
  }

  Future<void> _setHome(
    List<Track> discoveries, {
    bool rotate = false,
    bool refine = false,
    bool notify = true,
  }) async {
    if (_homeOwner != _owner || _disposed) return;
    final ranking = ++_rankingId;
    if (discoveries.isNotEmpty) {
      _homeCandidates = _unique(
        discoveries.followedBy(_homeCandidates),
      ).take(180).toList();
    }
    final preferred = preferredRecommendationSource;
    final pool = _unique(
      discoveries
          .followedBy(home.take(180))
          .followedBy(_homeCandidates)
          .followedBy(library)
          .followedBy(history)
          .where(
            (track) =>
                supportsMusicSource(track.provider) &&
                uncachedPlaybackIssue(track) == null,
          ),
    );
    if (pool.isEmpty) {
      if (isDesktop) {
        final filtered = home.where((t) => allowsRecommendation(t)).toList();
        if (filtered.length != home.length) {
          home = filtered;
          _storeHome();
          if (notify) _changed();
        }
        if (refine && accounts.isNotEmpty) {
          unawaited(_refineHome(home, discovery: const {}, seen: const {}));
        }
      }
      return;
    }
    final discovered = {
      ..._homeDiscovery,
      ..._homeCandidates.map((track) => track.key),
      ...discoveries.map((track) => track.key),
    };
    final sources = pool
        .map((track) => track.key)
        .where(discovered.contains)
        .toSet();
    final seen = rotate
        ? home.take(24).map((t) => t.key).toSet()
        : const <String>{};
    final List<Track> local;
    final activity = refine && !isDesktop ? _homeActivity : null;
    if (pool.length >= 256 &&
        (isDesktop || (Platform.isAndroid && isPhoneDevice))) {
      final account = _accountQuery,
          scope = _generation,
          revision = _homeRevision;
      final previous = home;
      // The result belongs to the account and this wall, not to a route.
      // Navigating away during a first load must not leave an empty wall.
      bool current() =>
          !_disposed &&
          ranking == _rankingId &&
          account == _accountQuery &&
          scope == _generation &&
          revision == _homeRevision &&
          preferred == preferredRecommendationSource &&
          identical(previous, home);
      List<Track>? ranked;
      final sort = rankLargeHome(
        pool,
        discovery: sources,
        seen: seen,
        isCurrent: current,
      );
      if (!isDesktop) _phoneHomeSort = sort;
      try {
        ranked = await sort;
      } catch (error) {
        if (!current()) return;
        _record('home.rank', error);
        ranked = rankHomeDiscoveries(pool, discovery: sources, seen: seen);
      } finally {
        if (identical(_phoneHomeSort, sort)) _phoneHomeSort = null;
      }
      if (ranked == null || !current()) return;
      local = ranked;
    } else {
      local = rankHomeDiscoveries(pool, discovery: sources, seen: seen);
    }
    final sourceChanged = !setEquals(_homeDiscovery, sources);
    _homeDiscovery
      ..clear()
      ..addAll(sources);
    final front = local.take(24);
    final profile = settings['tasteProfile'];
    final tasteTracks = profile is Json && profile['totalTrackCount'] is num
        ? (profile['totalTrackCount'] as num).toInt()
        : 0;
    _record(
      'home.local pool=${pool.length} front=${front.length} '
      'discovery=${front.where((track) => sources.contains(track.key) && !liked(track)).length} '
      'liked=${front.where(liked).length} artists=${front.map((t) => t.artist).toSet().length} '
      'covers=${front.map((t) => t.cover).toSet().length} tasteTracks=$tasteTracks '
      'preferences=${musicTaste.facts.length}',
    );
    final orderChanged = !listEquals(home, local);
    if (orderChanged) {
      home = local;
    }
    if (orderChanged || sourceChanged) _storeHome();
    if (refine &&
        accounts.isNotEmpty &&
        (activity == null || activity == _homeActivity)) {
      unawaited(_refineHome(home, discovery: sources, seen: seen));
    }
    if (orderChanged && notify) _changed();
  }

  Future<void> _refineHome(
    List<Track> local, {
    required Set<String> discovery,
    required Set<String> seen,
  }) async {
    if (page != PageId.home || !_foreground) {
      _homeTastePending = true;
      return;
    }
    final catalogs = isDesktop
        ? orderedSearchSources
              .where(
                (id) => id == 'qq' ? _qqAccountReady : accounts[id] != null,
              )
              .toList()
        : const <String>[];
    final preferred = preferredRecommendationSource;
    final owner = _owner;
    final account = _accountQuery;
    final scope = _generation;
    final request = _homeRevision;
    final activity = _homeActivity;
    final task = Object();
    var wall = local;
    _refiningHome = task;
    bool current() =>
        !_disposed &&
        _foreground &&
        page == PageId.home &&
        identical(_refiningHome, task) &&
        account == _accountQuery &&
        owner == _owner &&
        scope == _generation &&
        request == _homeRevision &&
        activity == _homeActivity &&
        preferred == preferredRecommendationSource &&
        identical(wall, home);
    void publish(HomeRefinement result) {
      if (result.discovered.isNotEmpty) {
        final additions = result.tracks.where(
          (t) => result.discovered.contains(t.key),
        );
        _homeCandidates = _unique(
          additions.followedBy(_homeCandidates),
        ).take(180).toList();
        _homeDiscovery.addAll(result.discovered);
      }
      home = wall = result.tracks;
      if (isDesktop) rememberHomeExposures(home);
      _storeHome();
      _changed();
    }

    if (isDesktop) rememberHomeExposures(local);
    try {
      // The first page is already usable. Resolve only a few missing versions
      // in the background, then let the AI reorder within the source groups.
      if (preferred != null &&
          (preferred != 'qq' || _qqAccountReady) &&
          local.isNotEmpty) {
        final seeds = local
            .take(24)
            .where((t) => t.provider != preferred)
            .take(6)
            .toList();
        final matched = await matchPreferredHome(
          local,
          seeds: seeds,
          discovery: discovery,
          seen: seen,
          isCurrent: current,
        );
        if (!current()) return;
        if (matched != null) publish(matched);
      }
      if (!current()) return;
      final result = await refineHomeDiscoveries(
        wall,
        catalogs: catalogs,
        discovery: {..._homeDiscovery},
        seen: seen,
        isCurrent: current,
        record: _record,
      );
      if (result != null && current()) publish(result);
    } finally {
      if (identical(_refiningHome, task)) _refiningHome = null;
    }
  }

  @override
  Future<void> refreshHomeRecommendations() async {
    final generation = _generation;
    final request = ++_homeRevision;
    final owner = _owner;
    final account = _accountQuery;
    final preferred = preferredRecommendationSource;
    bool current() =>
        !_disposed &&
        owner == _owner &&
        account == _accountQuery &&
        generation == _generation &&
        request == _homeRevision &&
        preferred == preferredRecommendationSource;
    final qq = preferred == 'qq' && _qqAccountReady;
    // QQ has no daily/FM feed here. Refresh from real catalogue hits for
    // known artists. Reuse an existing fallback pool when it fills the wall.
    final batches = await Future.wait([
      if (qq)
        discoverPreferredQq(
          () =>
              current() &&
              _qqAccountReady &&
              _foreground &&
              page == PageId.home,
        ),
      if (accounts['netease'] != null && (!qq || home.length < 24))
        _homeTracks('fm', 'personal_fm_tracks'),
    ]);
    if (!current()) return;
    await _setHome(
      batches.expand((tracks) => tracks).toList(),
      rotate: true,
      refine: true,
    );
  }

  @override
  String? get preferredRecommendationSource {
    for (final source in orderedSearchSources) {
      // The first local ranking runs before the secure account read. Use
      // that owner's saved preference without launching network lookups.
      if (accounts[source] == null) continue;
      if (source != 'qq' || _qqAccountReady || _accountQuery == 0) {
        return source;
      }
    }
    return null;
  }

  @override
  List<String> get orderedSearchSources {
    final preferred = pref(_preferredSourceKey, 'netease');
    final sources = pref<List>(_searchSourceKey, _defaultSearchSources)
        .whereType<String>()
        .where(_defaultSearchSources.contains)
        .toSet()
        .toList();
    if (sources.remove(preferred)) sources.insert(0, preferred);
    return sources;
  }

  @override
  Future<List<Track>> search(
    String query, {
    String? provider,
    int offset = 0,
  }) async {
    final term = query.trim();
    if (term.isEmpty || (provider != null && !supportsMusicSource(provider))) {
      return [];
    }
    final sources = provider != null ? [provider] : orderedSearchSources;
    var successes = 0;
    final groups = await Future.wait(
      sources.map((source) async {
        try {
          final items = await switch (source) {
            'qq' => Qq.search(term, offset),
            'netease' => _netease('search', {
              'query': term,
              'limit': 50,
              'offset': offset,
            }),
            _ => Future.value(<Track>[]),
          };
          successes++;
          return items;
        } catch (e) {
          _record('search.$source', e);
          return <Track>[];
        }
      }),
    );
    if (successes == 0) throw StateError('搜索失败，请重试');
    return _unique([
      for (var i = 0; i < 50; i++)
        for (final g in groups)
          if (i < g.length) g[i],
    ]);
  }

  static List<Track> _decodePlaylistTracks(dynamic data) {
    final rows = _decodeTracks(data);
    if (data is! Json) throw const BridgeException('invalid_response');
    final diagnostics = data['hydrationDiagnostics'];
    final missing = diagnostics is Json
        ? diagnostics['missingAfterHydration']
        : null;
    final ids = data['trackIds'];
    final count = data['trackCount'];
    if ((missing is num && missing > 0) ||
        (ids is List && ids.length > rows.length) ||
        (count is num && count > rows.length)) {
      throw IncompletePlaylist(rows);
    }
    return rows;
  }

  List<Playlist>? _indexedPlaylists;
  Map<String, Playlist> _playlistIndex = const {};
  Playlist? _listedPlaylist(Playlist list) {
    if (!identical(_indexedPlaylists, playlists)) {
      _playlistIndex = {for (final item in playlists) item.key: item};
      _indexedPlaylists = playlists;
    }
    return _playlistIndex[list.key];
  }

  Playlist _latestPlaylist(Playlist list) => _listedPlaylist(list) ?? list;

  // The persisted library owner can outlive a failed or interrupted QQ login.
  bool get _qqAccountReady => Qq.matchesAccount(accounts['qq']?['id']);

  void _requireQqAccount() {
    if (!_qqAccountReady) throw StateError('请先登录 QQ 音乐');
  }

  Future<List<Track>> _fetchPlaylist(Playlist playlist) {
    if (playlist.provider == 'qq') {
      _requireQqAccount();
      return Qq.tracks(playlist);
    }
    return Bridge.callMapped('netease_playlist_detail', {
      'id': int.parse(playlist.id),
    }, _decodePlaylistTracks);
  }

  Future<List<Track>> _readForTaste(Playlist list) => catalog.readForAnalysis(
    _key(list.key),
    () => _fetchPlaylist(list),
    playlist: _latestPlaylist(list),
  );

  @override
  Future<List<Track>?> cachedTracks(Playlist playlist) =>
      catalog.readCached(_key(playlist.key));

  @override
  Future<List<Track>> tracks(Playlist playlist, {bool refresh = false}) {
    if (!supportsMusicSource(playlist.provider)) {
      return Future.value([]);
    }
    final scope = _generation;
    final owner = _owner;
    final key = _key(playlist.key);
    final request = catalog.load(
      key,
      playlist: _latestPlaylist(playlist),
      refresh: refresh,
      fetch: () => _fetchPlaylist(playlist),
      onReady: (values) {
        if (_disposed || scope != _generation || owner != _owner) return;
        final current = _listedPlaylist(playlist);
        if (current != null && current.owned && current.favorite) {
          _homeInteraction++;
          _likes
            ..removeWhere((s) => s.startsWith('${playlist.provider}:'))
            ..addAll(values.map((t) => t.key));
          unawaited(_saveLikes());
        }
        _changed();
      },
    );
    if (refresh) return request;
    return request.onError<IncompletePlaylist>((partial, _) async {
      final cached = await catalog.readCached(key);
      if (_disposed || scope != _generation || owner != _owner) {
        return <Track>[];
      }
      return cached ?? List<Track>.unmodifiable(partial.tracks);
    });
  }

  @override
  Future<List<Track>> cloud() async {
    if (accounts['netease'] == null) throw StateError('请先登录网易云音乐');
    final scope = _generation;
    final list = await _netease('user_cloud_tracks');
    if (scope != _generation) return [];
    return list
        .map(
          (t) => Track.fromJson({
            ...t.toJson(),
            'extra': {...t.extra, 'cloud': true},
          }),
        )
        .toList();
  }

  @override
  Future<Playlist> createPlaylist(
    String name, {
    String provider = 'netease',
  }) async {
    if (!accounts.containsKey(provider) || name.trim().isEmpty) {
      throw StateError('请登录后输入歌单名称');
    }
    if (provider == 'qq') _requireQqAccount();
    final scope = _generation;
    final p = provider == 'qq'
        ? await Qq.create(name.trim())
        : Playlist(
            id: (await Bridge.call('netease_playlist_create', {
              'name': name.trim(),
            }))['id'].toString(),
            name: name.trim(),
            owned: true,
          );
    if (scope != _generation ||
        int.tryParse(p.id) == null ||
        int.parse(p.id) <= 0) {
      throw StateError('新建歌单失败');
    }
    playlists = [p, ...playlists];
    await _storeCollection('playlists', playlists);
    _changed();
    return p;
  }

  @override
  Future<void> modifyPlaylist(
    Playlist playlist,
    List<Track> items, {
    bool remove = false,
  }) async {
    if (items.isEmpty) return;
    final current = _listedPlaylist(playlist);
    if (!playlist.owned ||
        current == null ||
        !current.owned ||
        current.favorite != playlist.favorite ||
        items.any((t) => t.provider != playlist.provider) ||
        !accounts.containsKey(playlist.provider)) {
      throw StateError('歌曲与歌单来源不匹配或歌单不可编辑');
    }
    final scope = _generation;
    if (playlist.provider == 'qq') {
      _requireQqAccount();
      await Qq.modify(
        current,
        items,
        remove,
        canWrite: () {
          final latest = _listedPlaylist(current);
          return !_disposed &&
              scope == _generation &&
              latest != null &&
              latest.owned &&
              latest.favorite == current.favorite;
        },
      );
    } else {
      final r = await Bridge.call('netease_playlist_modify_tracks', {
        'playlistId': int.parse(playlist.id),
        'op': remove ? 'del' : 'add',
        'trackIds': items.map((t) => int.parse(t.id)).toList(),
      });
      if (r['ok'] != true) throw StateError('歌单更新失败');
    }
    void ensureOwner() {
      if (_disposed || scope != _generation) throw StateError('账号已切换，请重新确认歌单');
    }

    ensureOwner();
    await catalog.invalidate(_key(playlist.key));
    ensureOwner();
    final newItems = await tracks(playlist, refresh: true);
    ensureOwner();
    final keys = newItems.map((track) => track.key).toSet();
    if (items.any((track) => keys.contains(track.key) == remove)) {
      await catalog.invalidate(_key(playlist.key));
      throw StateError('歌单更新尚未确认，请稍后刷新');
    }
    if (remove) {
      for (final t in items) {
        downrank(t);
      }
    }
    playlists = [
      for (final p in playlists)
        if (p.key == playlist.key)
          _withCover(
            Playlist.fromJson({...p.toJson(), 'count': newItems.length}),
          )
        else
          p,
    ];
    await _storeCollection('playlists', playlists);
    ensureOwner();
    _changed();
  }

  Future<void> _saveLikes() async {
    try {
      final saved = await storage.setString(
        _key('likes'),
        jsonEncode(_likes.toList()),
      );
      if (!saved) _record('likes.save');
    } catch (error) {
      _record('likes.save', error);
    }
  }

  @override
  bool liked(Track track) => _likes.contains(track.key);
  @override
  Future<void> like(Track track) async {
    if (!accounts.containsKey(track.provider)) {
      go(PageId.login);
      return;
    }
    if (track.provider == 'qq') _requireQqAccount();
    final pendingKey = _key(track.key);
    if (!_pendingLikes.add(pendingKey)) return;
    _homeInteraction++;
    final remove = liked(track), scope = _generation;
    try {
      if (track.provider == 'qq') {
        await Qq.modify(
          const Playlist(
            id: '0',
            name: '我喜欢的音乐',
            provider: 'qq',
            owned: true,
            favorite: true,
          ),
          [track],
          remove,
        );
      } else {
        final r = await Bridge.call('netease_like_song', {
          'id': int.parse(track.id),
          'like': !remove,
        });
        if (r['ok'] != true) throw StateError('喜欢状态更新失败');
      }
      if (scope != _generation) return;
      _homeInteraction++;
      if (remove) {
        _likes.remove(track.key);
        downrank(track);
      } else {
        _likes.add(track.key);
      }
      // Retire every pre-write snapshot before yielding to local storage.
      await Future.wait([
        for (final p in playlists)
          if (p.owned && p.favorite && p.provider == track.provider)
            catalog.invalidate(_key(p.key)),
        _saveLikes(),
      ]);
      if (_disposed || scope != _generation) return;
      _changed();
    } finally {
      _pendingLikes.remove(pendingKey);
    }
  }

  @override
  void dislike(Track track) {
    if (_homeOwner != _owner) return;
    _homeRevision++;
    downrank(track, dismissed: isDesktop);
    refreshQueueTaste();
    _homeCandidates = _homeCandidates.where((candidate) {
      if (candidate.key != track.key && !sameMusicRecording(track, candidate)) {
        return true;
      }
      _homeDiscovery.remove(candidate.key);
      return false;
    }).toList();
    _homeDiscovery.remove(track.key);
    home = home
        .where((t) => t.key != track.key && allowsRecommendation(t))
        .toList();
    _storeHome();
    _changed();
  }

  @override
  void restoreRecommendation(Track track) {
    if (_homeOwner != _owner || !supportsMusicSource(track.provider)) {
      return;
    }
    _homeRevision++;
    undoDownrank(track);
    if (allowsRecommendation(track)) {
      home = uniqueMusicRecordings(
        preferMusicSource([track, ...home], preferredRecommendationSource),
      ).toList();
    }
    _storeHome();
    _changed();
  }

  @override
  void didStart(Track track) {
    history = _unique([track, ...history]).take(300).toList();
    unawaited(_storeCollection('history', history));
    _record('play.${track.provider}');
    _changed();
  }

  @override
  String? uncachedPlaybackIssue(Track track) =>
      track.provider == 'qq' && track.url.isEmpty && Qq.needsLogin
      ? '请先登录 QQ 音乐'
      : null;

  @override
  Future<ResolvedAudio> resolve(Track track, {bool allowTrial = false}) async {
    if (!supportsMusicSource(track.provider)) {
      throw StateError('当前音源暂不可用');
    }
    if (track.url.isNotEmpty) {
      final trial = isTrialAudio(track.extra);
      if (trial && !allowTrial) throw SongUnavailable('当前歌曲暂无完整播放权限');
      return (url: track.url, dolby: false, fileType: null, trial: trial);
    }
    if (track.provider == 'qq') {
      return Qq.resolve(track, allowTrial: allowTrial);
    }
    if (track.provider != 'netease') throw StateError('当前音源暂不可用');
    final levels = [
      if (pref('dolbyAtmos', false)) 'dolby',
      'jymaster',
      'hires',
      'lossless',
      'exhigh',
      'higher',
      'standard',
    ];
    ResolvedAudio? preview;
    var matched = false;
    for (final level in levels) {
      final rows =
          await Bridge.call('netease_song_urls', {
                'ids': [int.parse(track.id)],
                'level': level,
              })
              as List;
      final row = rows.where((r) => r['id'].toString() == track.id).firstOrNull;
      if (row is! Json) continue;
      matched = true;
      final raw = row['url'];
      if (raw is! String || raw.trim().isEmpty) continue;
      if (level == 'dolby' && row['level'] != 'dolby') continue;
      if ({'sky', 'jyeffect'}.contains(row['level'])) continue;
      final audio = (
        url: raw.trim().replaceFirst('http://', 'https://'),
        dolby: row['level'] == 'dolby',
        fileType: (row['type'] ?? row['encodeType'])?.toString(),
        trial: isTrialAudio(row),
      );
      if (!audio.trial) return audio;
      // A lower quality may still provide the entire recording.
      if (allowTrial) preview ??= audio;
    }
    if (preview != null) return preview;
    if (matched) throw SongUnavailable('当前歌曲暂无完整播放权限');
    throw StateError('当前歌曲暂无完整播放权限');
  }

  @override
  Future<Json> lyrics(Track track) {
    if (room.active) return room.lyrics(track);
    final id = track.key;
    final hit = _lyricCache.remove(id);
    if (hit != null) return _lyricCache[id] = hit;
    if (_lyricCache.length >= 50) _lyricCache.remove(_lyricCache.keys.first);
    late final Future<Json> request;
    request = _loadLyrics(track).catchError((Object e) {
      if (identical(_lyricCache[id], request)) _lyricCache.remove(id);
      _record('lyrics', e);
      return <String, dynamic>{};
    });
    return _lyricCache[id] = request;
  }

  Future<Json> _loadLyrics(Track track) async {
    if (track.extra.containsKey('lyrics')) {
      return Map<String, dynamic>.from(track.extra['lyrics']);
    }
    if (track.provider == 'qq') return Qq.lyrics(track);
    if (track.provider != 'netease') return {};
    Json r = {};
    if (track.extra['cloud'] == true && accounts['netease'] != null) {
      try {
        r = await Bridge.call('netease_cloud_lyric', {
          'songId': int.parse(track.id),
          'userId': int.parse(accounts['netease']['id']),
        });
      } catch (e) {
        _record('cloud.lyric', e);
      }
    }
    if (r.isEmpty) {
      r = await Bridge.call('netease_song_lyric', {'id': int.parse(track.id)});
    }
    return {
      'lrc': r['lyric'] ?? '',
      'tlyric': r['translation'] ?? '',
      'ytlrc': r['ytlrc'] ?? '',
      'yrc': r['yrc'] ?? '',
      'ttml': r['ttml'] ?? '',
    };
  }

  @override
  int get lyricVersion => room.lyricVersion;
  @override
  bool get externalPlayback => room.active;
  List<Track>? _publishedRoomQueue;
  (String?, bool, bool, int, int)? _publishedRoomState;

  void _roomChanged() {
    if (_disposed) return;
    final snapshot = room.active ? room.queue : null;
    if (snapshot == null && _publishedRoomQueue == null) return;
    if ((_publishedRoomQueue == null) != (snapshot == null)) {
      playbackSelectionRevision++;
      _updateVisibility();
    }
    final changed = !identical(snapshot, _publishedRoomQueue);
    _publishedRoomQueue = snapshot;
    final state = room.active
        ? (
            room.current?.key,
            room.playing,
            room.loading,
            room.durationMs,
            room.lyricVersion,
          )
        : null;
    // Keep the system progress anchor fresh even when the widget state is unchanged.
    publishExternalPlayback(queueChanged: changed);
    if (!changed && state == _publishedRoomState) return;
    _publishedRoomState = state;
    _changed();
  }

  @override
  int get index => room.active ? room.index : super.index;
  @override
  Track? get current => room.active ? room.current : super.current;

  @override
  Track? get artworkTrack {
    final track = current;
    if (room.active || !identical(_art?.original, track)) return track;
    return _art?.display ?? track;
  }

  Track? get _nextPrint {
    if (_disposed || !_foreground || !playing || loading) {
      return null;
    }
    if (room.active) {
      return room.index < 0 ? null : room.queue.elementAtOrNull(room.index + 1);
    }
    return super.nextArtworkTrack;
  }

  @override
  Track? get nextArtworkTrack {
    final track = _nextPrint;
    return identical(_upcomingArt?.original, track)
        ? _upcomingArt?.display ?? track
        : track;
  }

  _ArtworkLookup? _art, _upcomingArt;

  void _resetArtwork() {
    _art?.cancel();
    _upcomingArt?.cancel();
    _art = _upcomingArt = null;
  }

  void _syncArtwork() {
    final track = super.current;
    if (_disposed ||
        !_foreground ||
        page != PageId.player ||
        room.active ||
        track == null) {
      _upcomingArt?.cancel();
      _upcomingArt = null;
      if (_art?.request != null || !identical(_art?.original, track)) {
        _resetArtwork();
      }
      return;
    }

    final motion = pref('publicMotionArtwork', false);
    if (!identical(track, _art?.original) || _art?.motion != motion) {
      _art?.cancel();
      if (identical(track, _upcomingArt?.original) &&
          _upcomingArt?.motion == motion) {
        final promoted = _art = _upcomingArt!;
        _upcomingArt = null;
        if (promoted.request == null && promoted.display == null) {
          // An offline or timed-out prefetch must not consume the current
          // song's normal lookup. Reuse successful and in-flight requests.
          promoted.delay?.cancel();
          promoted.delay = null;
          unawaited(_requestArtwork(promoted));
        }
      } else {
        _art = _ArtworkLookup(track, motion);
        if (track.cover.trim().isEmpty || motion) {
          unawaited(_requestArtwork(_art!));
        }
      }
    }
    final next = _nextPrint;
    if (identical(next, _upcomingArt?.original) &&
        _upcomingArt?.motion == motion) {
      return;
    }
    _upcomingArt?.cancel();
    _upcomingArt = null;
    if (next == null || (next.cover.trim().isNotEmpty && !motion)) return;
    final lookup = _upcomingArt = _ArtworkLookup(next, motion);
    // Rapid skips should not each start an anonymous catalogue lookup.
    lookup.delay = Timer(const Duration(milliseconds: 450), () {
      lookup.delay = null;
      if (identical(_upcomingArt, lookup) && identical(_nextPrint, next)) {
        unawaited(_requestArtwork(lookup));
      }
    });
  }

  Future<void> _requestArtwork(_ArtworkLookup lookup) async {
    final track = lookup.original;
    final request = lookup.request = PublicArtworkRequest();
    try {
      final result = await request.load(track, motion: lookup.motion);
      if (_disposed || !identical(request, lookup.request) || result == null) {
        return;
      }
      lookup.display = Track.fromJson({
        ...track.toJson(),
        if (track.cover.trim().isEmpty && result.cover != null)
          'cover': result.cover,
        if (result.motion != null)
          'extra': {...track.extra, 'motionArtworkUrl': result.motion},
      });
      if (identical(_art, lookup) ||
          (identical(_upcomingArt, lookup) && result.cover != null)) {
        _changed();
      }
    } catch (e) {
      if (!_disposed &&
          identical(_art, lookup) &&
          identical(request, lookup.request)) {
        _record('artwork', e);
      }
    } finally {
      request.close();
      if (identical(request, lookup.request)) lookup.request = null;
    }
  }

  @override
  List<Track> get queue => room.active ? room.queue : super.queue;
  @override
  Object? queueItemIdentity(int index) {
    if (!room.active) return super.queueItemIdentity(index);
    return index < 0 ? null : room.queue.elementAtOrNull(index)?.key;
  }

  @override
  bool get playing => room.active ? room.playing : super.playing;
  @override
  bool get loading => room.active ? room.loading : super.loading;
  @override
  int get positionMs => room.active ? room.positionMs : super.positionMs;
  @override
  int get durationMs => room.active ? room.durationMs : super.durationMs;
  @override
  ValueNotifier<int> get clock => room.active ? room.clock : super.clock;
  @override
  Future<void> play(List<Track> tracks, {int start = 0}) {
    playbackSelectionRevision++;
    return room.active
        ? room.play(tracks, start: start)
        : super.play(tracks, start: start);
  }

  @override
  Future<Json> playSavedMixtape(Json args) {
    playbackSelectionRevision++;
    return super.playSavedMixtape(args);
  }

  @override
  Future<void> playHome(List<Track> tracks) {
    if (isDesktop && !room.active) playbackSelectionRevision++;
    if (tracks.length < 2 || room.active) return super.playHome(tracks);
    final preferred = preferredRecommendationSource;
    if (preferred == null) return super.playHome(tracks);
    return super.playHome([
      tracks.first,
      ...preferMusicSource(tracks.skip(1), preferred),
    ]);
  }

  @override
  Future<bool> playAssistantQueue(
    List<Track> tracks, {
    required String continuation,
    required Json goal,
    Set<String> requestedKeys = const {},
    bool preserveCurrent = false,
  }) {
    playbackSelectionRevision++;
    return super.playAssistantQueue(
      tracks,
      continuation: continuation,
      goal: goal,
      requestedKeys: requestedKeys,
      preserveCurrent: preserveCurrent,
    );
  }

  @override
  Future<void> setPlaying(bool playing) {
    if (room.active) return room.setPlaying(playing);
    if (!playing) return pauseLocal();
    if (super.current == null && super.queue.isNotEmpty) return jump(0);
    return resumeLocal();
  }

  @override
  Future<bool> applyRoomCommand(
    String operation,
    List<Track> tracks,
    Json args,
  ) {
    if (const {'play', 'next', 'previous', 'replace'}.contains(operation) ||
        (operation == 'insert' && args['jump'] == true)) {
      playbackSelectionRevision++;
    }
    return room.applyCommand(operation, tracks, args);
  }

  @override
  Future<void> toggle() => room.active ? room.toggle() : super.toggle();
  @override
  Future<void> next() {
    playbackSelectionRevision++;
    return room.active ? room.next() : super.next();
  }

  @override
  Future<void> previous() {
    playbackSelectionRevision++;
    return room.active ? room.previous() : super.previous();
  }

  @override
  Future<void> jump(int index) {
    playbackSelectionRevision++;
    return room.active ? room.jump(index) : super.jump(index);
  }

  @override
  Future<void> seek(int milliseconds) =>
      room.active ? room.seek(milliseconds) : super.seek(milliseconds);
  @override
  void enqueue(List<Track> tracks, {bool next = false}) => room.active
      ? room.enqueue(tracks, next: next)
      : super.enqueue(tracks, next: next);
  @override
  void removeAt(int at) => room.active ? room.removeAt(at) : super.removeAt(at);
  @override
  void reorder(int oldIndex, int newIndex) => room.active
      ? room.reorder(oldIndex, newIndex)
      : super.reorder(oldIndex, newIndex);
  @override
  void clearQueue() {
    playbackSelectionRevision++;
    room.active ? room.clearQueue() : super.clearQueue();
  }

  Future<String> _roomSource(Track track) async {
    if (track.provider == 'netease') {
      final rows =
          await Bridge.call('netease_song_urls', {
                'ids': [int.parse(track.id)],
                'level': 'standard',
              })
              as List;
      final row = rows
          .where(
            (r) => r['id'].toString() == track.id && r['freeTrialInfo'] == null,
          )
          .firstOrNull;
      if (row?['url'] is String) {
        return (row['url'] as String).replaceFirst('http://', 'https://');
      }
    }
    if (track.provider == 'qq') return (await Qq.resolve(track)).url;
    throw StateError('这首歌暂时无法在房间播放');
  }

  @override
  void dispose() {
    _disposed = true;
    for (final finish in _playerSamples.values.toList()) {
      finish();
    }
    removeListener(_syncArtwork);
    _releasePlayerOrientation();
    _resetArtwork();
    listening.correctionCaption.removeListener(_showCorrection);
    listening.dispose();
    room.dispose();
    routeChanges.dispose();
    notices.dispose();
    super.dispose();
  }
}
