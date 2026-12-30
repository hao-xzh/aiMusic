part of '../player.dart';

typedef _LyricClockRow = ({int start, int end, String text, int opposite});

bool get _androidLyrics =>
    !kIsWeb && defaultTargetPlatform == TargetPlatform.android;

// The last clock listener can leave while the queue covers the player.
// Reuse the same layout for that document without keeping its clock alive.
final _androidLyricLayouts = Expando<({String artist, List<_Lyric> lines})>();

List<_Lyric> _layoutLyrics(List<_Lyric> document, String artist) {
  if (!_androidLyrics) return _LyricTimeline.layoutLines(document, artist);
  final cached = _androidLyricLayouts[document];
  if (cached != null && cached.artist == artist) return cached.lines;
  final lines = _LyricTimeline.layoutLines(document, artist);
  _androidLyricLayouts[document] = (artist: artist, lines: lines);
  return lines;
}

/// One source clock and lyric document for the full view, dock and previews.
class DesktopLyricClock extends ChangeNotifier {
  DesktopLyricClock._(this._app);
  static final _instances = Expando<DesktopLyricClock>();
  static DesktopLyricClock of(Pipo app) =>
      _instances[app] ??= DesktopLyricClock._(app);

  final Pipo _app;
  final _anchor = Stopwatch();
  ValueNotifier<int>? _media;
  Object? _identity;
  LyricRecording? _recording;
  StreamSubscription<bool>? _analysis;
  bool _compared = false;
  List<_Lyric>? _document;
  List<_Lyric> _lines = const [];
  List<_LyricClockRow> _rows = const [];
  int _revision = -1;
  bool _advancing = false;

  int get lyricLineCount => _rows.length;

  // Synchronise only from already-loaded player and dock documents. Loading
  // lyrics, network requests and the media cache retain their existing owners.
  void sync() => _sync(null);

  void load(Json payload, int duration) {
    _sync(_readLyrics(payload, duration));
    notifyListeners();
  }

  void _sync(List<_Lyric>? document) {
    final media = _app.clock;
    final track = _app.current;
    final identity = (media, track?.key, _app.lyricVersion);
    final changed = _identity != identity;
    final source = !changed && _app.lyricSeekPending
        ? _recording
        : _app.lyricRecording;
    // Null only syncs playback. An explicitly loaded empty document clears
    // the previous rows, including the dock and progress-bar preview.
    final nextDocument = document == null
        ? (changed ? null : _document)
        : document.isEmpty || track == null
        ? null
        : document;
    final replaced = !identical(nextDocument, _document);
    final recordingChanged = _recording != source;
    if (changed || replaced || recordingChanged) {
      _cancelComparison();
      _recording = source;
      if (changed || replaced) {
        _identity = identity;
        _document = nextDocument;
        _lines = const [];
        _rows = const [];
      }
    }
    final running = _app.playing && !_app.loading && !_app.lyricSeekPending;
    if (_media != media) {
      _media?.removeListener(_mark);
      _media = media..addListener(_mark);
    }
    if (changed ||
        running != _advancing ||
        _revision != _app.lyricClockRevision) {
      _advancing = running;
      _mark();
    }
    final primary = _document;
    if (primary == null || track == null) return;
    if (_lines.isEmpty || changed || replaced || recordingChanged) {
      _setLines(_layoutLyrics(primary, track.artist));
    }
    final alternate = _alternateLyricDocuments[primary];
    if (source == null || alternate == null || _compared) return;
    final otherLines = _layoutLyrics(alternate, track.artist);
    // Prefer the richer document unless the alternative preserves its
    // coverage, timed detail and the existing backing/phonetic information.
    _compared = true;
    if (_lines.any(
      (line) => line.companions.isNotEmpty || line.roman.isNotEmpty,
    )) {
      return;
    }
    List<int> starts(List<_Lyric> lines) => {
      for (final line in lines)
        if (!line.interlude)
          for (final word in _LyricTimeline.words(line))
            for (final part in word.timingPartsOrSelf)
              if (_lyricHasLettersOrDigits.hasMatch(part.text)) part.start,
    }.toList()..sort();
    int coverage(List<_Lyric> lines) => lines.fold(
      0,
      (total, line) =>
          total +
          _lyricHasLettersOrDigits.allMatches(line.macText ?? line.text).length,
    );
    final first = starts(_lines);
    final second = starts(otherLines);
    if (first.length < 24 ||
        second.length < math.max(24, first.length * .9) ||
        coverage(otherLines) < coverage(_lines) * .9 ||
        (first.length == second.length &&
            first.indexed.every((entry) => entry.$2 == second[entry.$1]))) {
      return;
    }
    _analysis = source.preferAlternate(first, second).listen((prefer) {
      if (!prefer ||
          _identity != identity ||
          !identical(_document, primary) ||
          _recording != source ||
          _app.lyricRecording != source ||
          !hasListeners) {
        return;
      }
      _setLines(otherLines);
      notifyListeners();
    });
  }

  void _setLines(List<_Lyric> lines) {
    _lines = lines;
    final ordered = [
      for (final line in lines)
        if (!line.interlude)
          (
            _LyricTimeline.voiceStart(line),
            _LyricTimeline.voiceEnd(line),
            line,
          ),
    ]..sort((a, b) => a.$1.compareTo(b.$1));
    // The newest line supersedes its own side only. Keep the other side
    // available when a shorter overlapping vocal ends first.
    final latest = [-1, -1];
    _rows = [];
    for (final (start, end, line) in ordered) {
      final side = line.trailing ? 1 : 0;
      latest[side] = _rows.length;
      _rows.add((
        start: start,
        end: end,
        text: line.macText ?? line.text,
        opposite: latest[1 - side],
      ));
    }
  }

  void _mark() {
    _revision = _app.lyricClockRevision;
    _anchor
      ..reset()
      ..start();
  }

  // Prefer the same live item position at every surface. The bounded
  // extrapolation is only for providers that publish periodic snapshots.
  int get audioTime {
    final media = _app.clock.value;
    if (_app.lyricSeekPending) return _app.localLyricPositionMs ?? media;
    if (!_app.playing || _app.loading) return media;
    final local = _app.localLyricPositionMs;
    if (local != null) return local;
    if (_app.externalPlayback) return _app.positionMs;
    return media + math.min(420, _anchor.elapsedMilliseconds);
  }

  int _next(int t) {
    var low = 0, high = _rows.length;
    while (low < high) {
      final mid = (low + high) >> 1;
      if (_rows[mid].start <= t) {
        low = mid + 1;
      } else {
        high = mid;
      }
    }
    return low;
  }

  _LyricClockRow? _current(int next, int t) {
    if (next == 0) return null;
    final row = _rows[next - 1];
    if (t < row.end) return row;
    if (row.opposite < 0) return null;
    final other = _rows[row.opposite];
    return t < other.end ? other : null;
  }

  String lyricAt(int audio) {
    final t = math.max(0, audio);
    return _current(_next(t), t)?.text ?? '';
  }

  // A one-shot wake-up at the next vocal boundary frees the dock from
  // waiting for the next coarse progress notification. No idle frame loop.
  int? nextBoundaryMs(int audio) {
    if (_rows.isEmpty ||
        !_app.playing ||
        _app.loading ||
        _app.lyricSeekPending ||
        _app.externalPlayback) {
      return null;
    }
    final t = math.max(0, audio);
    final next = _next(t);
    int? at = next < _rows.length ? _rows[next].start : null;
    final end = _current(next, t)?.end;
    if (end != null && (at == null || end < at)) at = end;
    if (at == null) return null;
    final remaining = at - t;
    return math.max(12, remaining);
  }

  void _cancelComparison() {
    unawaited(_analysis?.cancel());
    _analysis = null;
    _compared = false;
  }

  @override
  void removeListener(VoidCallback listener) {
    super.removeListener(listener);
    if (hasListeners) return;
    _cancelComparison();
    _media?.removeListener(_mark);
    _media = null;
    _identity = _recording = null;
    _document = null;
    _rows = const [];
    _lines = const [];
  }
}
