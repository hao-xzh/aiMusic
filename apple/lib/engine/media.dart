part of '../engine.dart';

class _SessionPlayer extends AudioPlayer {
  _SessionPlayer()
    : super(
        useLazyPreparation: false,
        handleInterruptions: false,
        // Only the Android music focus owner may request/abandon focus.
        handleAudioSessionActivation: !Platform.isAndroid,
      );

  // Native queues can announce the next index with the previous
  // item's time anchor. Keep that old position out of the new song's clock,
  // resume point and error recovery. A real seek always takes precedence.
  Stopwatch? _handoff;
  ({DateTime anchor, Stopwatch clock})? _lyricHandoff;

  void beginHandoff() {
    if (_guardNativeQueue) _handoff = Stopwatch();
  }

  void beginLyricHandoff() {
    _lyricHandoff = (anchor: playbackEvent.updateTime, clock: Stopwatch());
    updateLyricHandoff();
  }

  void updateLyricHandoff() {
    final handoff = _lyricHandoff;
    if (handoff == null) return;
    // Index-only events and buffer-range updates can reuse the old anchor.
    if (playbackEvent.updateTime.isAfter(handoff.anchor)) {
      _lyricHandoff = null;
    } else if (playing && processingState == ProcessingState.ready) {
      handoff.clock.start();
    } else {
      handoff.clock.stop();
    }
  }

  Duration get lyricPosition {
    final handoff = _lyricHandoff;
    return handoff == null ? _nativePosition() : handoff.clock.elapsed * speed;
  }

  void resetHandoff() {
    _handoff = null;
    _lyricHandoff = null;
  }

  @override
  Duration get position {
    final native = _nativePosition();
    final handoff = _handoff;
    if (handoff == null) return native;
    if (processingState == ProcessingState.completed) {
      _handoff = null;
      return native;
    }
    if (playing && processingState == ProcessingState.ready) {
      if (!handoff.isRunning) handoff.start();
    } else {
      handoff.stop();
    }
    final elapsed = handoff.elapsed * speed;
    if (native > elapsed + const Duration(milliseconds: 900)) return elapsed;
    if (native > Duration.zero && handoff.isRunning) _handoff = null;
    return native;
  }

  Duration _nativePosition() {
    // AVQueuePlayer can report a zero seekable range for a ready MP4. In
    // that case just_audio clamps its clock to zero, even after a seek. Use
    // the same native event anchor and speed, bounded by the catalogue length.
    final event = playbackEvent;
    if (!_guardNativeQueue ||
        !playing ||
        event.processingState != ProcessingState.ready ||
        event.duration != Duration.zero) {
      return super.position;
    }
    final segment = sequenceState.currentSource?.tag;
    if (segment is! _Segment) return super.position;
    if (!Platform.isIOS &&
        (segment.bridge != null || segment.end != null || segment.start != 0)) {
      return super.position;
    }
    // A mobile splice is timed from the clip's start, not from track zero.
    final length = segment.itemPosition(
      segment.end ?? segment.entry.track.durationMs,
    );
    if (length <= 0) return super.position;
    final limit = Duration(milliseconds: length);
    final elapsed = DateTime.now().difference(event.updateTime) * speed;
    final at = event.updatePosition + elapsed;
    return at.isNegative ? Duration.zero : (at < limit ? at : limit);
  }
}

class _QueueEntry {
  _QueueEntry(this.token, this.track, {this.automatic = false, this.homeGroup});
  int? homeGroup;
  final int token;
  final Track track;
  bool automatic;
  int? shuffleOrder;
  ({String account, bool dolby, Future<ResolvedAudio> result})? resolving;
  WeakReference<_PlaybackCachingSource>? failedPreloadWriter;
}

// One automatic search for a playable neighbour. A successful load ends the
// search, so an unavailable occurrence can be retried on a later user action.
class _UnavailableRun {
  String? failure;
  ({int owner, int token})? loaded;
  final seen = <int>{};
  bool extendedRadio = false;
}

int _integer(dynamic value) => value is num ? value.round() : 0;

Json _readEngineJson(String? raw) {
  if (raw == null) return {};
  try {
    final decoded = jsonDecode(raw);
    return decoded is Json ? decoded : {};
  } on FormatException {
    return {};
  }
}

class _MediaInput {
  const _MediaInput(
    this.track,
    this.uri, {
    this.cacheFile,
    this.dolby = false,
    this.trial = false,
    bool? requestedDolby,
    this.account = 'local',
  }) : requestedDolby = requestedDolby ?? dolby;

  final Track track;
  final Uri uri;
  final File? cacheFile;
  final String account;
  final bool dolby, requestedDolby, trial;

  String? get localPath => uri.scheme == 'file' ? uri.toFilePath() : null;

  Json deck(int start, {required bool gapless}) => {
    'trackId': _rustTrackId(track, account),
    'url': localPath == null ? uri.toString() : '',
    'path': ?localPath,
    'startMs': start,
    'gapless': gapless,
    'gain': 1.0,
  };
}

String _playbackOwner(Json accounts) {
  final identities =
      accounts.entries
          .where((entry) => entry.value is Map && entry.value['id'] != null)
          .map((entry) => '${entry.key}:${entry.value['id']}')
          .toList()
        ..sort();
  return identities.isEmpty ? 'local' : identities.join('|');
}

String _accountStorageKey(String account) =>
    sha256.convert(utf8.encode(account)).toString();

int _rustTrackId(Track track, String account) {
  final data = sha256.convert(utf8.encode('$account|${track.key}')).bytes;
  var id = data.first & 0x7f;
  for (final byte in data.skip(1).take(7)) {
    id = (id << 8) | byte;
  }
  return id;
}

// Native players probe the extensionless cache URL with bytes=0-1. Some origins
// omit Accept-Ranges, so just_audio hands the proxy a whole 200 response.
// Serve the exact local range while the original writer caches the file.
// ignore: experimental_member_use
class _PlaybackCachingSource extends LockCachingAudioSource {
  _PlaybackCachingSource(
    super.uri, {
    required File cacheFile,
    required super.tag,
  }) : _target = cacheFile,
       _flac = path.extension(cacheFile.path) == '.flac',
       super(cacheFile: cacheFile);

  final File _target;
  final bool _flac;
  bool _reported = false, _servedRange = false;
  bool _requested = false;
  WeakReference<_PlaybackCachingSource>? _delegatedWriter;
  ({int length, String type})? _rangeInfo;
  int _opening = 0;
  StreamSubscription<double>? _clearProgress;
  void Function()? _clearReady;

  // LockCachingAudioSource creates .part only after the HTTP response.
  // Keep the path reserved during that first request as well.
  bool get _writing =>
      _opening > 0 || File('${_target.path}.part').existsSync();

  void afterDownload(void Function() ready) {
    if (_clearReady != null) return;
    _clearReady = ready;
    _clearProgress = downloadProgressStream.listen(
      (value) {
        if (value >= 1) unawaited(_finishClear());
      },
      onDone: () => unawaited(_finishClear()),
      onError: (Object _) => unawaited(_finishClear()),
    );
  }

  Future<void> _finishClear() async {
    final progress = _clearProgress;
    if (progress == null) return;
    _clearProgress = null;
    try {
      await progress.cancel();
    } catch (_) {
      // A failed stream cannot establish whether the file is still in use.
    }
    // just_audio reports 100% before the sink flush and .part rename.
    // Bound the wait to the handoff. Outstanding paths stay excluded on disk.
    for (var ms = 1; ms <= 4096 && _writing; ms *= 2) {
      await Future<void>.delayed(Duration(milliseconds: ms));
    }
    final ready = _clearReady;
    _clearReady = null;
    if (!_writing) ready?.call();
  }

  void warm() {
    if (_requested) return;
    unawaited(
      request(0, 2)
          .then((response) => response.stream.take(1).drain<void>())
          .catchError((Object _) {
            _requested = false;
          }),
    );
  }

  static Stream<List<int>> _slice(
    Stream<List<int>> source,
    int skip,
    int remaining,
  ) async* {
    await for (final chunk in source) {
      if (chunk.length <= skip) {
        skip -= chunk.length;
        continue;
      }
      final count = math.min(remaining, chunk.length - skip);
      yield skip == 0 && count == chunk.length
          ? chunk
          : chunk is Uint8List
          ? Uint8List.sublistView(chunk, skip, skip + count)
          : chunk.sublist(skip, skip + count);
      remaining -= count;
      if (remaining == 0) return;
      skip = 0;
    }
  }

  Stream<List<int>> _readWritten(File part, int start, int end) async* {
    // openRead owns the descriptor and closes it on cancellation. A rename
    // after opening keeps the same descriptor valid on iOS.
    try {
      // Receive asynchronous open errors here before forwarding the stream.
      await for (final bytes in part.openRead(start, end)) {
        yield bytes;
      }
    } on PathNotFoundException {
      // The writer finished between stat and the first listen.
      yield* _target.openRead(start, end);
    }
  }

  @override
  // ignore: experimental_member_use
  Future<StreamAudioResponse> request([int? start, int? end]) async {
    _requested = true;
    final writer = _Segment._writerFor(_target.path);
    if (writer != null && writer != this) {
      if (Platform.isIOS && !identical(_delegatedWriter?.target, writer)) {
        _delegatedWriter = WeakReference(writer);
      }
      return writer.request(start, end);
    }
    _delegatedWriter = null;
    if (writer == null) _rangeInfo = null;
    _Segment._writers[_target.path] = WeakReference(this);
    _opening++;
    // ignore: experimental_member_use
    final StreamAudioResponse response;
    try {
      // just_audio queues even fully cached ranges until the next network
      // chunk. Its writer appends sequentially, but progress precedes flush.
      final info = _rangeInfo;
      final stop = end ?? info?.length;
      if (info != null &&
          start != null &&
          start >= 0 &&
          stop != null &&
          stop > start &&
          stop <= info.length &&
          _clearReady == null) {
        // ignore: experimental_member_use
        StreamAudioResponse written(Stream<List<int>> bytes) =>
            // ignore: experimental_member_use
            StreamAudioResponse(
              sourceLength: info.length,
              contentLength: stop - start,
              offset: start,
              stream: bytes,
              contentType: info.type,
            );
        final part = File('${_target.path}.part');
        final stat = await part.stat();
        if (stat.type == FileSystemEntityType.file &&
            stat.size >= stop &&
            stat.size <= info.length) {
          return written(_readWritten(part, start, stop));
        }
        // The last chunk can arrive between stat and just_audio queuing the
        // request. Its EOF handler renames the file but does not drain late
        // requests. Race the live response against verified completion only.
        final pending = super.request(start, end);
        // ignore: experimental_member_use
        final finished = Completer<StreamAudioResponse>();
        var waiting = true;
        final progress = downloadProgressStream.listen((value) async {
          if (value < 1 || !waiting || finished.isCompleted) return;
          // 100% precedes flush and rename. No disk checks during buffering.
          for (var ms = 1; ms <= 4096; ms *= 2) {
            await Future<void>.delayed(Duration(milliseconds: ms));
            if (!waiting || _clearReady != null || finished.isCompleted) return;
            final file = await _target.stat();
            if (!waiting || _clearReady != null || finished.isCompleted) return;
            if (file.type == FileSystemEntityType.file &&
                file.size == info.length) {
              finished.complete(written(_target.openRead(start, stop)));
              return;
            }
          }
          // The origin reported EOF but the file never committed. Let the
          // normal source recovery handle it, without signalling track end.
          finished.completeError(
            const FileSystemException('Incomplete audio cache'),
          );
        });
        try {
          response = await Future.any([pending, finished.future]);
        } finally {
          waiting = false;
          // A delivered broadcast stream must reach the proxy immediately.
          unawaited(progress.cancel());
        }
      } else {
        response = await super.request(start, end);
      }
    } finally {
      _opening--;
      // An HTTP failure before .part creation has no progress notification.
      if (_clearProgress != null && !_writing) unawaited(_finishClear());
    }
    if (!_guardNativeQueue) return response;
    final mime = response.contentType.split(';').first.trim().toLowerCase();
    final correctType =
        _flac &&
        const {
          '',
          'null',
          'application/octet-stream',
          'binary/octet-stream',
          'audio/octet-stream',
          'audio/mpeg',
          'audio/mp3',
        }.contains(mime);
    if (correctType && !_reported) {
      _reported = true;
      Timeline.instantSync('Pipo.audio.flac.corrected');
    }
    final type = correctType ? 'audio/flac' : response.contentType;
    final length = response.contentLength;
    if (Platform.isIOS && isPhoneDevice && _rangeInfo == null) {
      final whole =
          response.offset == null &&
          (!response.rangeRequestsSupported || end == null);
      final total = response.sourceLength ?? (whole ? length : null);
      if (total != null && total > 0 && (correctType || mime.contains('/'))) {
        _rangeInfo = (length: total, type: type);
      }
    }
    if (start != null &&
        response.offset == null &&
        length != null &&
        start >= 0 &&
        start < length) {
      final stop = math.min(end ?? length, length);
      if (stop > start) {
        if (!_servedRange) {
          _servedRange = true;
          Timeline.instantSync('Pipo.audio.range.bounded');
        }
        // Bound both the advertised byte count and the stream. The normal
        // full-body request passes through without copying or buffering.
        // ignore: experimental_member_use
        return StreamAudioResponse(
          sourceLength: length,
          contentLength: stop - start,
          offset: start,
          stream: start == 0 && stop == length
              ? response.stream
              : _slice(response.stream, start, stop - start),
          contentType: type,
        );
      }
    }
    if (!correctType) return response;
    // ignore: experimental_member_use
    return StreamAudioResponse(
      rangeRequestsSupported: response.rangeRequestsSupported,
      sourceLength: response.sourceLength,
      contentLength: response.contentLength,
      offset: response.offset,
      stream: response.stream,
      contentType: type,
    );
  }
}

// Every queue entry needs a distinct proxy URL and tag, even when the
// recording is already being cached by another entry. Reuse the existing
// writer's range service instead of starting a second full network stream.
// ignore: experimental_member_use
class _PlaybackCacheReader extends StreamAudioSource {
  _PlaybackCacheReader(this.writer, {required super.tag});
  final _PlaybackCachingSource writer;

  @override
  // ignore: experimental_member_use
  Future<StreamAudioResponse> request([int? start, int? end]) =>
      writer.request(start, end);
}

class _Segment {
  _Segment(
    this.entry,
    this.input, {
    this.start = 0,
    this.end,
    this.fallbackTail = false,
    this.bridge,
    this.take,
    int? preciseStartUs,
  }) {
    final uri = bridge == null ? input.uri : Uri.file(bridge!.file.path);
    if (bridge != null) {
      audio = AudioSource.uri(uri, tag: this);
    } else if (start != 0 || end != null) {
      audio = ClippingAudioSource(
        child: AudioSource.uri(uri),
        start: start == 0
            ? null
            : Duration(microseconds: preciseStartUs ?? start * 1000),
        end: end == null ? null : Duration(milliseconds: end!),
        tag: this,
      );
    } else if (input.cacheFile case final file? when uri.scheme != 'file') {
      audio = _cacheSource(uri, file);
    } else {
      audio = AudioSource.uri(uri, tag: this);
    }
  }

  final _QueueEntry entry;
  final _MediaInput input;
  final int start;
  final int? end;
  final bool fallbackTail;
  final _RenderedBridge? bridge;
  final _MixtapeTake? take;
  late final IndexedAudioSource audio;
  ({String player, String source})? nativeSource;
  int? queueCut;
  int? stageAfter;
  bool invalidPreload = false;
  int? retriedNext;
  _UnavailableRun? pendingRun;
  bool resumedFromBuffer = false;

  // Re-selecting the preloaded song can leave the first source writing its
  // .part file. Never let a second source truncate or rename that same file.
  static final _writers = <String, WeakReference<_PlaybackCachingSource>>{};

  static _PlaybackCachingSource? _writerFor(String target) {
    final writer = _writers[target]?.target;
    return writer != null && writer._writing ? writer : null;
  }

  IndexedAudioSource _cacheSource(Uri uri, File file) {
    _writers.removeWhere((_, source) => source.target == null);
    final writer = _writerFor(file.path);
    if (writer != null) return _PlaybackCacheReader(writer, tag: this);
    // Two queued sources can be created before either is requested. The
    // first actual request claims the path, the other joins it above.
    return _PlaybackCachingSource(uri, cacheFile: file, tag: this);
  }

  bool covers(int position) =>
      position >= start && (end == null || position < end!);
  int itemPosition(int sourcePosition) =>
      bridge?.itemPosition(sourcePosition) ??
      math.max(0, sourcePosition - start);
  int sourcePosition(int itemPosition) {
    final source = bridge?.sourcePosition(itemPosition) ?? start + itemPosition;
    final limit = end ?? (start == 0 ? null : entry.track.durationMs);
    return limit == null || limit < start
        ? math.max(start, source)
        : source.clamp(start, limit);
  }

  // AVQueuePlayer can still report the previous clip's duration while it
  // switches items. Only a whole source can authoritatively change the length.
  int reportedDuration(int? measured) =>
      start == 0 &&
          end == null &&
          bridge == null &&
          measured != null &&
          measured > 0
      ? measured
      : entry.track.durationMs;
}

class _RenderedBridge {
  const _RenderedBridge(
    this.file,
    this.cut,
    this.incomingStart,
    this.incomingEnd,
    this.points, {
    this.disposable = true,
    this.takeId,
    this.cutUs,
    this.resumeUs,
  });
  final File file;
  final int cut, incomingStart, incomingEnd;
  final List<(double, double)> points;
  final bool disposable;
  final String? takeId;
  final int? cutUs, resumeUs;

  Future<void> discard() async {
    if (disposable) await file.delete().catchError((Object _) => file);
  }

  int sourcePosition(int position) => _interpolate(position, inverse: false);
  int itemPosition(int position) => _interpolate(position, inverse: true);

  int _interpolate(int value, {required bool inverse}) {
    if (points.isEmpty) {
      return inverse
          ? math.max(0, value - incomingStart)
          : incomingStart + value;
    }
    (double, double) pair((double, double) point) =>
        inverse ? (point.$2, point.$1) : point;
    var start = pair(points.first);
    for (final point in points.skip(1)) {
      final end = pair(point);
      if (value <= end.$1 && end.$1 > start.$1) {
        final ratio = ((value - start.$1) / (end.$1 - start.$1)).clamp(
          0.0,
          1.0,
        );
        return (start.$2 + ratio * (end.$2 - start.$2)).round();
      }
      start = end;
    }
    return start.$2.round();
  }
}

extension _EngineMedia on PlaybackEngine {
  static const _plain = {
    'id': 'plain-crossfade',
    'beatmatch': 'never',
    'outgoing': {
      'gain': {
        'points': [
          {'t': 0, 'v': 1},
          {'t': 1, 'v': 0, 'curve': 'equal-power-out'},
        ],
      },
    },
    'incoming': {
      'gain': {
        'points': [
          {'t': 0, 'v': 0},
          {'t': 1, 'v': 1, 'curve': 'equal-power-in'},
        ],
      },
    },
  };

  _QueueEntry? _adjacentAfter(_QueueEntry entry) {
    final at = _entryPositions[entry];
    return at != null && at + 1 < _entries.length ? _entries[at + 1] : null;
  }

  bool _publishedTrack(_QueueEntry entry) =>
      _mixing && entry.track.extra[_mixtapeModeKey] == _confirmedMixtape;

  bool _preserveAlbum(Track a, Track b) {
    if (_mixing || a.album.isEmpty) return false;
    if (!isDesktop) return a.artist == b.artist && a.album == b.album;
    if (a.album.trim().isEmpty ||
        a.album.toLowerCase() != b.album.toLowerCase()) {
      return false;
    }
    Iterable<String> artists(String value) => value
        .toLowerCase()
        .split(RegExp(r'[/&,、]'))
        .map((name) => name.trim())
        .where((name) => name.isNotEmpty);
    return artists(a.artist).any(artists(b.artist).toSet().contains);
  }

  Future<List<_Segment>> _parts(
    _QueueEntry entry,
    _MediaInput input, {
    int position = 0,
  }) async {
    if (_publishedTrack(entry)) {
      final next = _adjacentAfter(entry);
      final ref = entry.track.extra[_mixtapeTakeKey];
      if (next != null && _publishedTrack(next) && ref is Json) {
        final take = await _takes.lookup(ref);
        if (take != null &&
            take.matches(entry.track, next.track) &&
            _adjacentAfter(entry) == next &&
            position < take.bridge.cut) {
          return [
            _Segment(entry, input, end: take.bridge.cut, take: take),
            _Segment(entry, input, start: take.bridge.cut, fallbackTail: true),
          ];
        }
      }
    }
    // Keep inserted tracks and legacy mixes whole unless a saved take matches.
    return [_Segment(entry, input)];
  }

  Future<List<_Segment>> _initialParts(
    _QueueEntry entry,
    _MediaInput input, {
    required int owner,
    required int position,
    required bool requireTake,
  }) async {
    final parts = await _parts(entry, input, position: position);
    final take = parts.first.take;
    final next = _adjacentAfter(entry);
    if (take == null || next == null) {
      if (requireTake && entry.track.extra[_mixtapeTakeKey] != null) {
        throw StateError('已确认的过渡无法与当前相邻曲目装配。');
      }
      return parts;
    }
    try {
      final source = await _source(
        next.track,
        entry: next,
        isCurrent: () => _valid(owner) && _adjacentAfter(entry) == next,
      );
      if (_adjacentAfter(entry) != next) {
        throw StateError('已确认过渡的下一首无法接入本机播放器。');
      }
      return [parts.first, ...await _bridgeSegments(next, source, take.bridge)];
    } catch (_) {
      if (requireTake) rethrow;
      return parts;
    }
  }

  Future<List<_Segment>> _bridgeSegments(
    _QueueEntry next,
    _MediaInput incoming,
    _RenderedBridge bridge,
  ) async {
    final incomingTail = await _parts(
      next,
      incoming,
      position: bridge.incomingEnd,
    );
    final tail = incomingTail.first;
    return [
      _Segment(
        next,
        incoming,
        bridge: bridge,
        start: bridge.incomingStart,
        end: bridge.incomingEnd,
      ),
      _Segment(
        next,
        incoming,
        start: bridge.incomingEnd,
        preciseStartUs: bridge.resumeUs,
        end: tail.end,
        take: tail.take,
      ),
      ...incomingTail.skip(1),
    ];
  }

  void _invalidateStage({bool queueEdit = false, bool qualityChanged = false}) {
    final active = _activeSegment;
    final next = _nextEntry();
    // Appending a radio batch should not tear down a valid A -> B seam.
    // Use queue entry identity, since two slots can hold the same track.
    if (queueEdit &&
        !qualityChanged &&
        !_mixing &&
        !_staging &&
        active != null &&
        active.entry == _playingEntry &&
        next != null &&
        next != active.entry &&
        _adjacentAfter(active.entry) == next &&
        (_pcm?.next?.entry == next ||
            _streamNext?.entry == next ||
            (_segments.lastOrNull?.entry == next &&
                _player.sequenceState.currentSource?.tag == active))) {
      return;
    }
    _macPreload = null;
    final released = _streamNext?.input.cacheFile;
    _streamNext = null;
    if (released != null) {
      _cache.retryPendingClear(_cachePins, target: released.path);
    }
    ++_timelineRevision;
    _cancelRender();
    // Don't wait for obsolete network work before staging the new neighbour.
    _stageTask = null;
    _stageAgain = false;
    if (active != null &&
        _pcm == null &&
        _segments.any(
          (part) =>
              part.entry != active.entry &&
              (part.bridge?.takeId != null ||
                  (qualityChanged && _outdatedQuality(part))),
        )) {
      final owner = _generation;
      final revision = _timelineRevision;
      unawaited(
        _withPlatform(() async {
          if (_valid(owner) &&
              revision == _timelineRevision &&
              _activeSegment == active) {
            await _reconcileUpcoming(active, _nextEntry(), revision);
          }
        }).then((_) => _onPlayerEvent(), onError: (Object _, StackTrace _) {}),
      );
    }
    _requestStage();
  }

  bool _outdatedQuality(_Segment part) =>
      part.entry.track.provider == 'netease' &&
      part.entry.track.url.isEmpty &&
      part.input.requestedDolby != pref('dolbyAtmos', false);

  Future<void> _onIosQueueMessage(MethodCall call) async {
    if (call.method != 'preloadFailed') throw MissingPluginException();
    final args = call.arguments;
    if (args is! Map || _disposed || _mixing || externalPlayback) return;
    final owner = _generation;
    final active = _activeSegment;
    if (active == null || active.bridge != null) return;
    // An insert can still be publishing indices. Never remove a source from
    // a half-edited queue or replace one that has since become current.
    await _platformTail;
    final id = active.nativeSource;
    final next = _nextEntry();
    if (!_valid(owner) ||
        _activeSegment != active ||
        _playingEntry != active.entry ||
        externalPlayback ||
        _initializingSource ||
        _finished ||
        id == null ||
        id.player != args['id'] ||
        id.source != args['playing'] ||
        next == null ||
        next == active.entry ||
        _player.sequenceState.currentSource?.tag != active) {
      return;
    }
    final failed = _segments
        .where(
          (part) =>
              part.entry == next &&
              part.nativeSource?.player == id.player &&
              part.nativeSource?.source == args['failed'],
        )
        .firstOrNull;
    if (failed == null || failed.invalidPreload) return;
    // The segment may be removed before a manual or automatic handoff.
    // Remember only its live writer, never a later download at the same path.
    final cacheSource = switch (failed.audio) {
      _PlaybackCachingSource source => source,
      _PlaybackCacheReader reader => reader.writer,
      _ => null,
    };
    if (cacheSource != null) {
      final writer = cacheSource._delegatedWriter?.target ?? cacheSource;
      if (identical(_Segment._writerFor(cacheSource._target.path), writer)) {
        failed.entry.failedPreloadWriter = WeakReference(writer);
      }
    }
    if ((active.queueCut ?? durationMs) - positionMs < 4000) return;
    failed.invalidPreload = true;
    _invalidateStage();
  }

  void _requestStage() {
    if (_failedStageToken != null &&
        _playingEntry?.token == _failedStageToken) {
      return;
    }
    // The original tail is already queued. Leave both items alone during
    // the short bridge, and prepare C once B's original audio becomes current.
    if (_pcm?.activeBridge != null ||
        _activeSegment?.stageAfter != null ||
        (isMobilePlatform && !_mixing && _activeSegment?.bridge != null)) {
      return;
    }
    if (!_ready ||
        _disposed ||
        externalPlayback ||
        _initializingSource ||
        _activeSegment == null) {
      return;
    }
    if (_stageTask != null) {
      _stageAgain = true;
      return;
    }
    _stageAgain = false;
    late final Future<void> task;
    task = _stageNext(_generation, _timelineRevision).whenComplete(() {
      if (identical(_stageTask, task)) {
        _stageTask = null;
        if (_stageAgain) _requestStage();
      }
    });
    _stageTask = task;
    unawaited(task);
  }

  Future<void> _stageNext(int owner, int revision) async {
    if (_pcm case final pcm?) {
      await _stagePcmNext(pcm, revision);
      return;
    }
    final active = _activeSegment;
    final next = _nextEntry();
    if (active == null) return;
    final failedPreload =
        Platform.isIOS &&
        _segments.any((part) => part.entry == next && part.invalidPreload);
    final mac = Platform.isMacOS;
    bool live() =>
        _valid(owner) &&
        revision == _timelineRevision &&
        _playingEntry == active.entry &&
        _activeSegment == active &&
        _nextEntry() == next &&
        _player.sequenceState.currentSource?.tag == active;
    try {
      await _withPlatform(() async {
        if (!live()) return;
        await _reconcileUpcoming(active, next, revision);
      });
      if (_darwinQueue) _onPlayerEvent();
      if (!live() || next == null || next == active.entry) {
        return;
      }
      if (failedPreload) {
        // Only one fresh resolve per failed neighbour. If it fails again,
        // leave A intact and let normal completion select the next song.
        if (active.retriedNext == next.token) return;
        active.retriedNext = next.token;
      }
      final staged = _segments.where((part) => part.entry == next).firstOrNull;
      if (staged?.bridge != null) return;
      final incoming =
          staged?.input ??
          await _source(
            next.track,
            entry: next,
            isCurrent: live,
            retryPreload: failedPreload,
          );
      if (!live()) return;
      final anchor = _segments
          .where((part) => part.entry == active.entry && part.take != null)
          .firstOrNull;
      final take = anchor?.take;
      if (anchor != null &&
          take != null &&
          take.matches(anchor.entry.track, next.track) &&
          _adjacentAfter(anchor.entry) == next &&
          positionMs < take.bridge.cut) {
        final replacement = await _bridgeSegments(next, incoming, take.bridge);
        var committed = false;
        await _withPlatform(() async {
          if (!live() ||
              positionMs >= take.bridge.cut ||
              _adjacentAfter(anchor.entry) != next) {
            return;
          }
          final at = _segments.indexOf(anchor);
          if (at < 0 || _segments.indexOf(_activeSegment!) > at) return;
          await _replaceFollowing(at, replacement);
          _committedRevision = revision;
          committed = true;
        });
        if (committed) return;
      }
      if (mac &&
          !_mixing &&
          _seamless == true &&
          staged == null &&
          !incoming.dolby &&
          (incoming.localPath != null || incoming.cacheFile != null)) {
        // An uncached current song must keep streaming. Do not change its end
        // while playing: that operation makes AVFoundation seek and preroll.
        // Warm B now, then open its complete file on the continuous output.
        final pending = _streamNext = _Segment(next, incoming);
        _macPreload = pending.audio is _PlaybackCachingSource ? pending : null;
        _warmMacNext(active);
        return;
      }
      if (staged == null) {
        final prepared = await _parts(next, incoming);
        await _withPlatform(() async {
          if (!live() || _segments.isEmpty) return;
          await _insertSegments(_segments.length, prepared);
        });
      }
      if (!live()) return;
      _trimCache();
      if (!_mixing) {
        final queued = _segments
            .where((part) => part.entry == next)
            .firstOrNull;
        if (live() && _activeSegment == active && queued != null) {
          if (_usesQueueCut) {
            _scheduleNormalTransition(active, queued);
          } else {
            // A cache fill can use the very same source as the native item.
            _macPreload = queued.audio is _PlaybackCachingSource
                ? queued
                : null;
            _warmMacNext(active);
          }
        }
      }
    } catch (error) {
      // A transient URL failure must not abandon preloading for the entire
      // track. Retry on playback progress, without a timer or paused traffic.
      if (Platform.isIOS &&
          !_mixing &&
          error is! SongUnavailable &&
          next != null &&
          active.retriedNext != next.token &&
          live() &&
          durationMs - positionMs > 6000 &&
          !_segments.any((part) => part.entry == next)) {
        active.retriedNext = next.token;
        active.stageAfter = positionMs + 1500;
      }
    } finally {
      _onPlayerEvent();
    }
  }

  Future<void> _reconcileUpcoming(
    _Segment active,
    _QueueEntry? next,
    int revision,
  ) async {
    final at = _segments.indexOf(active);
    if (at < 0) return;
    bool stillCurrent() =>
        revision == _timelineRevision &&
        _activeSegment == active &&
        _playingEntry == active.entry &&
        _nextEntry() == next &&
        _player.sequenceState.currentSource?.tag == active;
    // The Darwin backend reindexes relative to the already decremented
    // playhead. Remove predecessors one at a time, newest first.
    for (var i = at; i > 0; i--) {
      if (!stillCurrent()) return;
      await _removeSegments(i - 1, i);
    }
    if (!stillCurrent()) return;
    final lastOwn = _segments.lastIndexWhere(
      (part) => part.entry == active.entry,
    );
    if (lastOwn < 0) return;
    final authored = _segments
        .where((part) => part.entry == active.entry && part.take != null)
        .firstOrNull
        ?.take;
    final stale = _segments
        .skip(lastOwn + 1)
        .any(
          (part) =>
              part.entry != next ||
              part.invalidPreload ||
              _outdatedQuality(part) ||
              (part.bridge != null &&
                  (part.bridge!.takeId == null
                      ? _committedRevision != revision
                      : part.bridge!.takeId != authored?.id)),
        );
    if (!stale) return;
    if (active.queueCut != null) {
      final owner = _generation;
      var restored = false;
      try {
        restored = await _QueueAudioPlatform.setEnd(active);
      } finally {
        // Do not leave a revoked bridge in front of the user's new choice.
        if (!restored && stillCurrent() && isMobilePlatform) {
          _recoverQueueEdit(owner);
        }
      }
      if (!restored) return;
      active.queueCut = null;
      if (!stillCurrent()) return;
    }
    final fallbackStart = active.end;
    if (active.bridge == null &&
        fallbackStart != null &&
        lastOwn == 0 &&
        positionMs < fallbackStart) {
      await _insertSegments(1, [
        _Segment(
          active.entry,
          active.input,
          start: fallbackStart,
          fallbackTail: true,
        ),
      ]);
    }
    final from =
        _segments.lastIndexWhere((part) => part.entry == active.entry) + 1;
    if (stillCurrent()) await _removeSegments(from, _segments.length);
  }

  Future<void> _replaceFollowing(int anchor, List<_Segment> replacement) async {
    final insert = anchor + 1;
    final oldEnd = _segments.length;
    await _insertSegments(insert, replacement);
    await _removeSegments(
      insert + replacement.length,
      oldEnd + replacement.length,
    );
  }

  // just_audio edits its local playlist before the native call completes.
  // After an exception, removing a guessed index can remove the wrong item.
  // Rebuild from the current recording once, retaining the user's last seek.
  void _recoverQueueEdit(int owner) {
    final entry = _playingEntry;
    if (!_valid(owner) ||
        entry == null ||
        _activeSegment?.entry != entry ||
        _initializingSource ||
        _finished ||
        externalPlayback) {
      return;
    }
    _failedStageToken = entry.token;
    unawaited(
      _load(
        entry,
        autoplay: _intentToPlay,
        position: _pendingMacSeek?.target ?? positionMs,
        preserveListen: true,
      ),
    );
  }

  Future<void> _insertSegments(int at, List<_Segment> segments) async {
    final owner = _generation;
    _segments.insertAll(at, segments);
    try {
      await _player.insertAudioSources(
        at,
        segments.map((part) => part.audio).toList(),
      );
    } on Exception {
      _recoverQueueEdit(owner);
      rethrow;
    }
  }

  Future<void> _removeSegments(int start, int end) async {
    if (start >= end) return;
    final removed = _segments.sublist(start, end);
    final owner = _generation;
    try {
      await _player.removeAudioSourceRange(start, end);
    } on Exception {
      _recoverQueueEdit(owner);
      rethrow;
    }
    _segments.removeRange(start, end);
    _cache.retryPendingClear(_cachePins);
    for (final part in removed) {
      if (part.bridge case final bridge? when bridge.disposable) {
        await bridge.discard();
      }
    }
  }

  Future<_RenderedBridge?> _renderBridge(
    _Segment outgoing,
    _MediaInput incoming,
    String request, {
    required _NormalPlan normal,
    _MediaInput? localOutgoing,
  }) async {
    final cut = normal.cut;
    final file = File(path.join(_cache.splice.path, '$request.wav'));
    var usable = false;
    try {
      if (_renderRequest != request) return null;
      final end = cut + normal.overlap;
      final result = await Bridge.call('audio_render_splice', {
        'requestId': request,
        'maxWorkMs': 65000,
        'outgoing': (localOutgoing ?? outgoing.input).deck(cut, gapless: false),
        'incoming': incoming.deck(normal.cue, gapless: true),
        'durationMs': normal.overlap,
        'bridgeOnly': true,
        'floatOutput': !Platform.isAndroid,
        'outputPath': file.path,
        'style': _plain,
        'outgoingVocalUntilMs': ?normal.vocalUntil?.clamp(cut, end),
        'incomingVocalFromMs': ?normal.vocalFrom,
      });
      if (result is! Json || _renderRequest != request) return null;
      final resume = _integer(result['incomingEndSourceMs']);
      final actualCut = _integer(result['outgoingCutMs']);
      if (resume <= 0 ||
          actualCut < cut ||
          actualCut >= durationMs ||
          (incoming.track.durationMs > 0 &&
              resume >= incoming.track.durationMs - 1000) ||
          !await file.exists()) {
        return null;
      }
      final rawPoints = result['timeMap'];
      final points = <(double, double)>[];
      if (rawPoints is List) {
        for (final raw in rawPoints) {
          if (raw case [num item, num source]) {
            points.add((item.toDouble(), source.toDouble()));
          }
        }
      }
      // Rust's map ends at the end of the overlap. Include the following
      // two seconds of dry audio so the lyric clock and inverse seek advance.
      final total = (result['totalMs'] as num).toDouble();
      final sourceEnd = (result['incomingEndSourceMs'] as num).toDouble();
      if (total <= 0 || sourceEnd <= normal.cue) return null;
      points.add((total, sourceEnd));
      if (isMobilePlatform) {
        Timeline.instantSync(
          'Pipo.audio.seam.ready',
          arguments: {
            'leadMs': actualCut - positionMs,
            'audibleOverlapMs': result['audibleOverlapMs'],
          },
        );
      }
      usable = true;
      return _RenderedBridge(
        file,
        actualCut,
        _integer(result['incomingStartSourceMs']),
        resume,
        points,
        cutUs: ((result['outgoingCutMs'] as num) * 1000).round(),
        resumeUs: ((result['incomingEndSourceMs'] as num) * 1000).round(),
      );
    } finally {
      if (_renderRequest == request) _renderRequest = null;
      if (!usable && await file.exists()) await file.delete();
    }
  }

  Future<Json?> _audioFeatures(_MediaInput input, String request) async {
    try {
      final result = await Bridge.call('audio_get_features', {
        ...input.deck(0, gapless: false),
        'requestId': request,
        'maxWorkMs': 12000,
      });
      return result is Json ? result : null;
    } catch (_) {
      return null;
    }
  }

  void _cancelRender() {
    final ready = _normalTransition?.ready;
    _normalTransition = null;
    if (ready != null) unawaited(ready.discard());
    final request = _renderRequest;
    if (request == null) return;
    _renderRequest = null;
    unawaited(
      Bridge.cancelAudioRequests([
        request,
        '$request-a',
        '$request-b',
        if (request.startsWith('pipo-normal-')) ...[
          '$request-a-structure',
          '$request-b-structure',
        ],
      ]).catchError((Object _) {}),
    );
  }

  Set<String> _cachePins() => {
    if (_pcm?.next?.input.cacheFile case final file?) file.path,
    if (_streamNext?.input.cacheFile case final file?) file.path,
    for (final part in _segments)
      if (part.input.cacheFile case final file?) file.path,
  };

  void _trimCache() {
    if (!_ready || _disposed) return;
    unawaited(_cache.trim(_cachePins).catchError((Object _, StackTrace _) {}));
  }
}

class _PlaybackCache {
  _PlaybackCache(Directory root)
    : _directory = Directory(path.join(root.path, 'pipo-playback')),
      splice = Directory(path.join(root.path, 'pipo-splice'));

  final Directory _directory, splice;
  String _account = 'local';
  final _pendingClear = <String>{};
  static const _clearKey = 'pipo.playback.pendingClear';
  static final _accountName = RegExp(r'^[0-9a-f]{64}$');
  static final _recordingName = RegExp(r'^[0-9a-f]{64}(?:\.dolby)?$');
  late final SharedPreferences _storage;
  static const _extensions = {
    '.mp3',
    '.m4a',
    '.alac',
    '.aac',
    '.flac',
    '.wav',
    '.aiff',
    '.ogg',
    '.opus',
    '.caf',
    '.mp4',
  };
  int maxMb = 0;
  Future<void> _pending = Future<void>.value();

  int get limitBytes => (maxMb > 0 ? maxMb : 512) * 1024 * 1024;

  Future<void> open() async {
    await _directory.create(recursive: true);
    if (await splice.exists()) await splice.delete(recursive: true);
    await splice.create();
    _storage = await SharedPreferences.getInstance();
    for (final saved in _storage.getStringList(_clearKey) ?? const <String>[]) {
      final parts = saved.split('/');
      if (parts.length == 2 &&
          _accountName.hasMatch(parts.first) &&
          _cacheName(parts.last)) {
        _pendingClear.add(path.join(_directory.path, parts.first, parts.last));
      }
    }
    // Restore exclusions before a saved queue can look up its first item.
    retryPendingClear(() => const <String>{});
  }

  static bool _cacheName(String name) =>
      _extensions.contains(path.extension(name)) &&
      _recordingName.hasMatch(path.withoutExtension(name));

  Directory _forAccount(String account) =>
      Directory(path.join(_directory.path, _accountStorageKey(account)));

  Future<void> selectAccount(String account) async {
    _account = account;
    final directory = await _forAccount(account).create(recursive: true);
    await for (final item in directory.list(followLinks: false)) {
      if (item is File &&
          path.extension(item.path) == '.part' &&
          _cacheName(path.basenameWithoutExtension(item.path)) &&
          _Segment._writerFor(path.withoutExtension(item.path)) == null) {
        try {
          await item.delete();
        } on PathNotFoundException {
          // A download can finish between listing and inspecting its .part.
        }
      }
    }
  }

  String _base(Track track, bool dolby) {
    final variant = track.extra['quality'] ?? track.extra['bitrate'] ?? '';
    final base = sha256.convert(utf8.encode('${track.key}|$variant'));
    return dolby ? '$base.dolby' : base.toString();
  }

  File? target(
    Track track,
    Uri uri, {
    required String account,
    required bool dolby,
    required String? fileType,
  }) {
    if (uri.scheme != 'https' && uri.scheme != 'http') return null;
    var ext = path.posix.extension(uri.path).toLowerCase();
    // A provider can return an opaque CDN path. Use its format only for the
    // cache filename. Never edit the playback URL or assume an unknown codec.
    if (!_extensions.contains(ext) && fileType != null) {
      ext = '.${fileType.trim().toLowerCase()}';
    }
    if (!_extensions.contains(ext)) return null;
    final file = File(
      path.join(_forAccount(account).path, '${_base(track, dolby)}$ext'),
    );
    return _pendingClear.contains(file.path) ? null : file;
  }

  Future<bool> complete(File file) async => await completedStat(file) != null;

  Future<FileStat?> completedStat(File file) async {
    if (_pendingClear.contains(file.path)) return null;
    final stat = await file.stat();
    if (stat.type != FileSystemEntityType.file ||
        stat.size <= 0 ||
        _pendingClear.contains(file.path)) {
      return null;
    }
    return stat;
  }

  Future<File?> lookup(
    Track track, {
    String? account,
    bool dolby = false,
  }) async {
    final directory = _forAccount(account ?? _account);
    final base = _base(track, dolby);
    for (final ext in _extensions) {
      final file = File(path.join(directory.path, '$base$ext'));
      if (!_pendingClear.contains(file.path) && await file.exists()) {
        try {
          await file.setLastModified(DateTime.now());
          if (await file.length() > 0 && !_pendingClear.contains(file.path)) {
            return file;
          }
        } on FileSystemException {
          // An eviction between lookup and read leaves the origin available.
        }
      }
    }
    return null;
  }

  Future<List<(File, FileStat)>> _files(String account) async {
    final result = <(File, FileStat)>[];
    final directory = _forAccount(account);
    if (!await directory.exists()) return result;
    await for (final item in directory.list(followLinks: false)) {
      if (item is File && _cacheName(path.basename(item.path))) {
        final stat = await item.stat();
        if (stat.type == FileSystemEntityType.file) result.add((item, stat));
      }
    }
    return result;
  }

  Future<Json> stats() async {
    final files = await _files(_account);
    return {
      'count': files.length,
      'totalBytes': files.fold<int>(0, (bytes, file) => bytes + file.$2.size),
    };
  }

  Future<void> trim(Set<String> Function() pins) => _mutate(pins, clear: false);
  Future<void> clear(Set<String> Function() pins) => _mutate(pins, clear: true);

  Future<void> _serialize(Future<void> Function() action) {
    final operation = _pending.then((_) => action());
    _pending = operation.then((_) {}, onError: (Object _, StackTrace _) {});
    return operation;
  }

  static Future<void> _deleteAudio(String target) async {
    for (final name in [target, '$target.mime']) {
      try {
        await File(name).delete();
      } on PathNotFoundException {
        // Temporary files may already have been evicted.
      }
    }
  }

  void retryPendingClear(Set<String> Function() pins, {String? target}) {
    if (_pendingClear.isEmpty) return;
    unawaited(_serialize(() => _releasePending(pins, target: target)));
  }

  Future<void> _releasePending(
    Set<String> Function() pins, {
    String? target,
    bool save = false,
  }) async {
    final released = <String>{};
    // A late completion belongs to the original directory, even if another
    // account is now playing. Never run an account-wide trim from a writer.
    for (final name in target == null ? _pendingClear : [target]) {
      if (!_pendingClear.contains(name)) continue;
      final directory = await FileSystemEntity.type(
        path.dirname(name),
        followLinks: false,
      );
      final writer = _Segment._writerFor(name);
      if (writer != null) {
        writer.afterDownload(() => retryPendingClear(pins, target: name));
        continue;
      }
      if (pins().contains(name)) continue;
      if (directory == FileSystemEntityType.directory) await _deleteAudio(name);
      released.add(name);
    }
    if (!save && released.isEmpty) return;
    // Persist only account-relative names. App container paths can change
    // across launches. An interrupted deletion is safe to finish on startup.
    final remaining = [
      for (final name in _pendingClear)
        if (!released.contains(name))
          path.posix.join(
            path.basename(path.dirname(name)),
            path.basename(name),
          ),
    ];
    final saved = remaining.isEmpty
        ? await _storage.remove(_clearKey)
        : await _storage.setStringList(_clearKey, remaining);
    if (!saved) throw const FileSystemException('无法保存缓存清理状态');
    _pendingClear.removeAll(released);
  }

  Future<void> _mutate(Set<String> Function() pins, {required bool clear}) {
    final account = _account;
    final directory = _forAccount(account).path;
    bool belongs(String target) =>
        path.dirname(target) == directory && _cacheName(path.basename(target));
    final requested = <String>{
      if (clear) ...pins().where(belongs),
      if (clear)
        for (final target in _Segment._writers.keys)
          if (belongs(target) && _Segment._writerFor(target) != null) target,
    };
    return _serialize(() async {
      _pendingClear.addAll(requested);
      if (_pendingClear.isNotEmpty) {
        await _releasePending(pins, save: requested.isNotEmpty);
      }
      final files = await _files(account);
      var size = files.fold<int>(0, (bytes, file) => bytes + file.$2.size);
      if (!clear && size <= limitBytes) return;
      if (!clear) {
        files.sort((a, b) => a.$2.modified.compareTo(b.$2.modified));
      }
      var deferred = false;
      for (final (file, stat) in files) {
        if (!clear && size <= limitBytes) break;
        if (_pendingClear.contains(file.path)) continue;
        if (pins().contains(file.path) ||
            _Segment._writerFor(file.path) != null) {
          if (clear) {
            _pendingClear.add(file.path);
            deferred = true;
          }
          continue;
        }
        await _deleteAudio(file.path);
        size -= stat.size;
      }
      if (deferred) await _releasePending(pins, save: true);
    });
  }
}

class _PipoAudioHandler extends BaseAudioHandler with SeekHandler {
  _PipoAudioHandler(this.engine);
  final PlaybackEngine engine;
  final bool _mobile = isPhoneDevice;
  bool get _closed => _mobile && engine._disposed;
  Uri? _artSource;

  Uri? _artUri(String cover) {
    if (_mobile || Platform.isWindows) {
      if (cover.startsWith('//')) cover = 'https:$cover';
      if (isLocalPath(cover)) return Uri.file(cover);
      if (_mobile && cover.startsWith('http://')) {
        cover = cover.replaceFirst('http://', 'https://');
      }
    }
    final art = Uri.tryParse(cover);
    if (art == null) return null;
    if (Platform.isAndroid && art.scheme == 'content') return art;
    return const {'http', 'https', 'file'}.contains(art.scheme) ? art : null;
  }

  MediaItem _item(Track track, int token, {int? duration}) {
    final length = duration ?? track.durationMs;
    return MediaItem(
      id: '$token:${track.key}',
      title: track.title,
      artist: track.artist,
      album: track.album,
      duration: length > 0 ? Duration(milliseconds: length) : null,
      artUri: _artUri(track.cover),
    );
  }

  void publishQueue() {
    if (_closed) return;
    queue.add(
      engine.externalPlayback
          ? engine.queue.indexed
                .map((entry) => _item(entry.$2, entry.$1))
                .toList()
          : engine._entries
                .map((entry) => _item(entry.track, entry.token))
                .toList(),
    );
  }

  // audio_service ignores null media items, so an in-flight network cover can
  // otherwise restore Now Playing after stop. Only publish the resolved file
  // while its source still belongs to the active session.
  Future<void> _loadArtwork(Uri source) async {
    try {
      final file = await AudioService.cacheManager.getSingleFile(
        source.toString(),
        headers: const {
          HttpHeaders.userAgentHeader: 'Pipo',
          HttpHeaders.acceptHeader: 'image/*',
        },
      );
      final item = mediaItem.value;
      if (!engine._disposed && identical(source, _artSource) && item != null) {
        mediaItem.add(item.copyWith(artUri: file.uri));
      }
    } catch (_) {
      // Metadata and transport remain usable when the cover is unavailable.
    }
  }

  void _publishMobileItem(MediaItem item) {
    final previous = mediaItem.value;
    final source = item.artUri;
    final changedArt = source != _artSource;
    if (!changedArt &&
        item.id == previous?.id &&
        item.duration == previous?.duration &&
        item.title == previous?.title &&
        item.artist == previous?.artist &&
        item.album == previous?.album) {
      return;
    }
    if (previous?.id != item.id) unawaited(seekForward(false));
    if (changedArt) _artSource = source;
    if (source != null &&
        (source.scheme == 'https' || source.scheme == 'http')) {
      mediaItem.add(
        item.copyWith(artUri: changedArt ? null : previous?.artUri),
      );
      if (changedArt) unawaited(_loadArtwork(source));
    } else {
      mediaItem.add(item);
    }
  }

  void _clearMobileSession() {
    if (!_mobile || mediaItem.value == null) return;
    unawaited(seekForward(false));
    _artSource = null;
    mediaItem.add(null);
    playbackState.add(PlaybackState());
  }

  void publish({bool bufferOnly = false}) {
    if (_closed) return;
    final entry = engine._playingEntry;
    final external = engine.externalPlayback;
    final track = external ? engine.current : entry?.track;
    final loading =
        engine.loading && (!_mobile || external || engine.localPlayRequested);
    final active = engine.playing || (_mobile && !external && loading);
    // Restoring a saved queue or editing it after Stop must not claim the
    // system player. A real play request starts the session even while loading.
    if (_mobile && (track == null || (!active && mediaItem.value == null))) {
      _clearMobileSession();
      return;
    }
    if (!bufferOnly) {
      final item = track == null
          ? null
          : _item(
              track,
              external ? engine.index : entry!.token,
              duration: engine.durationMs,
            );
      if (_mobile && item != null) {
        // Publish text immediately. Don't fetch a new cover for every skipped
        // item while its audio source is still being prepared.
        _publishMobileItem(
          !external && engine._initializingSource && item.artUri != _artSource
              ? item.copyWith(artUri: null)
              : item,
        );
      } else if (item?.id != mediaItem.value?.id ||
          item?.duration != mediaItem.value?.duration) {
        mediaItem.add(item);
      }
    }
    const actions = {
      MediaAction.seek,
      MediaAction.seekForward,
      MediaAction.seekBackward,
      MediaAction.skipToQueueItem,
    };
    final mode = engine._mode;
    playbackState.add(
      PlaybackState(
        controls: active
            ? const [
                MediaControl.skipToPrevious,
                MediaControl.pause,
                MediaControl.skipToNext,
              ]
            : const [
                MediaControl.skipToPrevious,
                MediaControl.play,
                MediaControl.skipToNext,
              ],
        systemActions: _mobile
            ? const {MediaAction.stop, MediaAction.playPause, ...actions}
            : actions,
        androidCompactActionIndices: const [0, 1, 2],
        processingState: track == null
            ? AudioProcessingState.idle
            : loading && _mobile && !external && !engine._initializingSource
            ? AudioProcessingState.buffering
            : loading
            ? AudioProcessingState.loading
            : !external && engine._finished
            ? AudioProcessingState.completed
            : AudioProcessingState.ready,
        playing: active,
        speed: _mobile && loading ? 0 : 1,
        updatePosition: Duration(milliseconds: engine.positionMs),
        bufferedPosition: Duration(
          milliseconds: engine._pcm != null && !external
              ? engine.durationMs
              : external
              ? engine.positionMs
              : engine._activeSegment?.sourcePosition(
                      engine._player.bufferedPosition.inMilliseconds,
                    ) ??
                    0,
        ),
        queueIndex: engine.index < 0 ? null : engine.index,
        shuffleMode: mode == 'ShufflePlay'
            ? AudioServiceShuffleMode.all
            : AudioServiceShuffleMode.none,
        repeatMode: switch (mode) {
          'SingleLoop' => AudioServiceRepeatMode.one,
          'PlaylistLoop' || 'ShufflePlay' => AudioServiceRepeatMode.all,
          'AiRadio' when !external && !engine._mixing =>
            AudioServiceRepeatMode.all,
          _ => AudioServiceRepeatMode.none,
        },
      ),
    );
  }

  @override
  Future<void> play() => _dispatch(() => engine.setPlaying(true));

  @override
  Future<void> pause() => _dispatch(() => engine.setPlaying(false));

  @override
  Future<void> stop() async {
    await pause();
    if (_mobile &&
        !engine._disposed &&
        !engine.externalPlayback &&
        !engine.playing &&
        !engine.localPlayRequested) {
      _clearMobileSession();
    }
  }

  Future<void> _dispatch(Future<void> Function() command) =>
      _closed ? Future<void>.value() : command();

  // The published state can lag a local load or a pending room command.
  @override
  Future<void> click([MediaButton button = MediaButton.media]) =>
      _mobile && button == MediaButton.media
      ? _dispatch(engine.toggle)
      : super.click(button);

  @override
  Future<void> skipToNext() => _dispatch(engine.next);

  @override
  Future<void> skipToPrevious() => _dispatch(engine.previous);

  @override
  Future<void> skipToQueueItem(int index) =>
      _dispatch(() => engine.jump(index));

  @override
  Future<void> seek(Duration position) =>
      _dispatch(() => engine.seek(position.inMilliseconds));

  @override
  Future<void> setShuffleMode(AudioServiceShuffleMode mode) => _dispatch(
    () => engine.setPref(
      'playbackMode',
      mode == AudioServiceShuffleMode.none ? 'PlaylistLoop' : 'ShufflePlay',
    ),
  );

  @override
  Future<void> setRepeatMode(AudioServiceRepeatMode mode) => _dispatch(
    () => engine.setPref('playbackMode', switch (mode) {
      AudioServiceRepeatMode.one => 'SingleLoop',
      AudioServiceRepeatMode.all ||
      AudioServiceRepeatMode.group => 'PlaylistLoop',
      _ => 'OrderOnce',
    }),
  );
}
