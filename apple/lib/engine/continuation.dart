part of '../engine.dart';

/// The user's normal playback setting stays independent of one AI or home
/// queue. An explicit mode change takes ownership of the current queue.
class _QueuePlan {
  _QueuePlan(this.mode, {this.home = false, this.goal = const {}});

  final String mode;
  final bool home;
  final Json goal;
  late final List<String> artists = selectionTerms(goal['artists']);
  late final List<String> included = selectionTerms(goal['include_artists']);
  late final Set<String> namedArtists = {
    if (goal['intent_mode'] == 'artist_focus' &&
        goal['artist_scope'] != 'Similar' &&
        goal['similar'] != true)
      ...artists,
    ...included,
  };
  late final List<String> excludes = selectionExcludes(goal);
  late final Set<String> albums = selectionCatalogNames(goal);
  late final Map<String, Set<String>> dimensions = selectionDimensions(goal);
  late final strictDimensions = selectionDimensions(goal, includeStyle: false);
  late final Set<String> artistKeys = {
    for (final name in [...artists, ...included])
      musicTasteValue('artist', name),
  };
  String get playlist =>
      goal['playlist_name'] is String ? goal['playlist_name'] as String : '';
  bool get strictArtist =>
      goal['artist_scope'] == 'Strict' && artistKeys.isNotEmpty;
  bool get similar =>
      goal['artist_scope'] == 'Similar' || goal['similar'] == true;

  static _QueuePlan? restore(Object? raw) {
    if (raw is! Json) return null;
    final mode = raw['mode'];
    if (mode is! String ||
        !const {'AiRadio', 'SingleLoop', 'OrderOnce'}.contains(mode)) {
      return null;
    }
    return _QueuePlan(
      mode,
      home: raw['home'] == true,
      goal: raw['goal'] is Json ? raw['goal'] as Json : const {},
    );
  }

  Json toJson() => {
    'mode': mode,
    if (home) 'home': true,
    if (goal.isNotEmpty) 'goal': goal,
  };

  bool allows(PlaybackEngine app, Track track) {
    if (!app.allowsRecommendation(track, requestedArtists: namedArtists)) {
      return false;
    }
    final credits = _Recommendations._artists(track, canonical: true);
    if (home &&
        app.musicTaste.score(track, credits, _Recommendations._genres(track)) <
            0) {
      return false;
    }
    if (strictArtist && !credits.any(artistKeys.contains)) return false;
    if (albums.isNotEmpty && !albums.contains(selectionKey(track.album))) {
      return false;
    }
    if (excludes.isNotEmpty && excludedFromSelection(track, excludes)) {
      return false;
    }
    return goal['strict_semantics'] != true ||
        matchesStrictDimensions(track, strictDimensions);
  }

  int relevance(Track track, Set<String> anchorGenres) {
    var value = 0;
    if (artistKeys.isNotEmpty &&
        _Recommendations._artists(
          track,
          canonical: true,
        ).any(artistKeys.contains)) {
      value += similar ? -1 : 5;
    }
    for (final dimension in dimensions.entries) {
      if (hasSelectionDimension(track, dimension.key, dimension.value)) {
        value += 3;
      }
    }
    if (anchorGenres.isNotEmpty &&
        _Recommendations._genres(
          track,
          canonical: true,
        ).any(anchorGenres.contains)) {
      value += 2;
    }
    return value;
  }
}

extension QueueRecommendations on PlaybackEngine {
  bool get assistantControlsQueue => _plan != null && !_plan!.home;

  void _setQueuePlan(_QueuePlan? plan) {
    _tasteRefill?.cancel();
    _plan = plan;
    _pausedRadioPlan = null;
    _mode = plan?.mode ?? pref('playbackMode', 'PlaylistLoop');
    _continuation = null;
    _radioRetryAfter = null;
  }

  void applyManualPlaybackMode() {
    onPlaybackOverride();
    final source = _plan ?? _pausedRadioPlan;
    if (source == null) return;
    _tasteRefill?.cancel();
    // A mode toggle keeps this queue's recommendation context. Replacing
    // the queue or changing accounts discards it in _setQueuePlan.
    final resume = pref('playbackMode', 'PlaylistLoop') == 'AiRadio';
    _plan = resume
        ? _QueuePlan('AiRadio', home: source.home, goal: source.goal)
        : null;
    _pausedRadioPlan = resume ? null : source;
    _continuation = null;
    _radioRetryAfter = null;
    _queueDataChanged();
    _preferencesChanged();
    if (resume && _started && _intentToPlay) unawaited(_extendRadio());
    _persistPlayback();
    _media?.publish();
  }

  bool _filterUpcoming() {
    final at = _localIndex;
    if (at < 0 || _mixing) return false;
    final plan = _plan ?? _pausedRadioPlan;
    final previous = _entries.length;
    for (var i = previous - 1; i > at; i--) {
      final item = _entries[i];
      if (item.automatic &&
          !(plan?.allows(this, item.track) ??
              allowsRecommendation(item.track))) {
        _entries.removeAt(i);
      }
    }
    if (_entries.length == previous) return false;
    _queueDataChanged();
    return true;
  }

  void refreshQueueTaste() {
    if (_disposed || !_ready || _playbackOwner(accounts) != _playbackAccount) {
      return;
    }
    _continuation = null;
    _radioRetryAfter = null;
    if (_filterUpcoming()) {
      _invalidateStage(queueEdit: true);
      _persistPlayback();
      _media?.publishQueue();
      _media?.publish();
    }
    _tasteRefill?.cancel();
    if (_mode == 'AiRadio' && _started && _intentToPlay) {
      _tasteRefill = Timer(const Duration(seconds: 1), () {
        if (_started && _intentToPlay) unawaited(_extendRadio());
      });
    }
  }

  void _appendAutomatic(List<Track> tracks) {
    if (tracks.isEmpty) return;
    _entries.addAll(
      tracks.map((track) => _newEntry(_withoutMixtape(track), automatic: true)),
    );
    _queueChanged(refill: false);
  }

  Future<void> _extendRadio({bool force = false}) {
    if (_mixing ||
        _mode != 'AiRadio' ||
        _disposed ||
        externalPlayback ||
        _localIndex < 0 ||
        !_valid(_generation)) {
      return Future.value();
    }
    if (_continuation case final continuation?) return continuation;
    if (!force && _entries.length - _localIndex - 1 > 3) return Future.value();
    if (!force && _radioRetryAfter?.isAfter(DateTime.now()) == true) {
      return Future.value();
    }
    final generation = _generation;
    final revision = _queueRevision;
    final taste = tasteRevision;
    final plan = _plan;
    final anchor = _playingEntry;
    late final Future<void> task;
    bool currentRequest() =>
        identical(_continuation, task) &&
        _valid(generation) &&
        !externalPlayback &&
        !_mixing &&
        _mode == 'AiRadio' &&
        identical(plan, _plan) &&
        revision == _queueRevision &&
        taste == tasteRevision &&
        _playingEntry == anchor;
    task =
        Future<void>.microtask(() async {
          if (currentRequest()) await _fillRadio(plan, currentRequest);
        }).whenComplete(() {
          if (identical(_continuation, task)) _continuation = null;
        });
    return _continuation = task;
  }

  Future<void> _fillRadio(
    _QueuePlan? plan,
    bool Function() currentRequest,
  ) async {
    try {
      final candidates = await _recommendations.continuation(
        [?current, ...history.take(4)],
        excluded: _localQueue,
        plan: plan,
        current: currentRequest,
      );
      if (!currentRequest()) return;
      if (candidates.isNotEmpty) {
        _appendAutomatic(candidates);
        recordRecommendation('radio.append count=${candidates.length}');
        return;
      }
    } catch (_) {
      if (!currentRequest()) return;
    }
    _radioRetryAfter = DateTime.now().add(const Duration(minutes: 2));
  }
}
