import 'package:flutter/widgets.dart';

final _lyricReaders = <PlaybackLyricsObserver>{};
final _artworkReaders = <_ObservedPlaybackArtworkState>{};

/// Reports the lyrics already requested by a mounted playback surface.
class PlaybackLyricsObserver {
  PlaybackLyricsObserver({required this.fullPlayer, required this.read});

  final bool fullPlayer;
  final Map<String, dynamic>? Function() read;

  void attach() => _lyricReaders.add(this);
  void detach() => _lyricReaders.remove(this);
}

Map<String, dynamic> assistantPresentation(String? currentTrackKey) {
  final hasObservers = _lyricReaders.isNotEmpty || _artworkReaders.isNotEmpty;
  final lifecycle = hasObservers
      ? WidgetsBinding.instance.lifecycleState
      : null;
  final visible =
      hasObservers &&
      lifecycle != AppLifecycleState.hidden &&
      lifecycle != AppLifecycleState.paused &&
      lifecycle != AppLifecycleState.detached;
  Map<String, dynamic>? current;
  if (visible) {
    for (final reader in _lyricReaders) {
      final observed = reader.read();
      if (observed == null) continue;
      if (currentTrackKey == null || observed['media_id'] != currentTrackKey) {
        continue;
      }
      current ??= observed;
      if (reader.fullPlayer) {
        current = observed;
        break;
      }
    }
  }
  final covers = [
    if (visible && currentTrackKey != null)
      for (final reader in _artworkReaders)
        if (reader.widget.trackKey == currentTrackKey) reader.snapshot(),
  ];
  return {
    'observed_at_ms': DateTime.now().millisecondsSinceEpoch,
    'ui_owner_attached': visible && _lyricReaders.isNotEmpty,
    'matches_current_media': current != null,
    'current': current,
    'artwork_surfaces': covers,
    'related_result_artwork_surfaces': const [],
    'artwork_observation': covers.isEmpty
        ? 'not_observed_on_a_mounted_surface'
        : covers.every((cover) => cover['status'] == 'missing_uri')
        ? 'missing_uri'
        : 'image_loader_callbacks',
  };
}

/// Listens to the configured Image builders. This never resolves an image or
/// asks the loader for another frame.
class ObservedPlaybackArtwork extends StatefulWidget {
  const ObservedPlaybackArtwork({
    super.key,
    required this.surface,
    required this.trackKey,
    required this.source,
    required this.builder,
  });

  final String surface, source;
  final String? trackKey;
  final Widget Function(BuildContext, ImageFrameBuilder, ImageErrorListener)
  builder;

  @override
  State<ObservedPlaybackArtwork> createState() =>
      _ObservedPlaybackArtworkState();
}

class _ObservedPlaybackArtworkState extends State<ObservedPlaybackArtwork> {
  late String _status;
  late int _observedAt;
  int _request = 0;
  Object? _lastError;
  int? _lastErrorRequest;

  void _reset() {
    _request++;
    _status = widget.source.trim().isEmpty ? 'missing_uri' : 'loading';
    _stamp();
  }

  void _stamp() => _observedAt = DateTime.now().millisecondsSinceEpoch;

  @override
  void initState() {
    super.initState();
    _reset();
    _artworkReaders.add(this);
  }

  @override
  void didUpdateWidget(covariant ObservedPlaybackArtwork oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.source != widget.source) {
      _reset();
    } else if (oldWidget.trackKey != widget.trackKey) {
      // A new track can still be using the very same mounted image request.
      _stamp();
    }
  }

  @override
  void activate() {
    super.activate();
    _artworkReaders.add(this);
  }

  @override
  void deactivate() {
    _artworkReaders.remove(this);
    super.deactivate();
  }

  void _observe(int request, String status) {
    if (request != _request || _status == 'missing_uri' || _status == status) {
      return;
    }
    _status = status;
    if (status == 'loaded') {
      _lastError = null;
      _lastErrorRequest = null;
    }
    _stamp();
  }

  void _observeError(int request, Object error) {
    if (request != _request || _status == 'missing_uri') return;
    // A gapless Image can keep building its last exception after switching
    // streams, until the next stream delivers a frame or its own error.
    if (identical(error, _lastError) && _lastErrorRequest != request) return;
    _lastError = error;
    _lastErrorRequest = request;
    _observe(request, 'load_failed');
  }

  Map<String, dynamic> snapshot() => {
    'surface': widget.surface,
    'media_id': widget.trackKey,
    'status': _status,
    'has_artwork_uri': _status != 'missing_uri',
    'observed_at_ms': _observedAt,
  };

  @override
  Widget build(BuildContext context) {
    final request = _request;
    return widget.builder(context, (_, child, frame, _) {
      if (frame != null) _observe(request, 'loaded');
      return child;
    }, (error, _) => _observeError(request, error));
  }
}
