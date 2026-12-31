import 'dart:async';
import 'dart:io';
import 'dart:ui' as ui;
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart' show MethodChannel;
import 'package:http/http.dart' as http;
import 'package:http/io_client.dart';
import 'package:path/path.dart' as path;

bool get isDesktop => Platform.isMacOS || Platform.isWindows;
bool get isMobilePlatform => Platform.isIOS || Platform.isAndroid;
const phoneSystemUi = MethodChannel('app.pipo.flutter/system_ui');
bool isLocalPath(String value) => path.isAbsolute(value);

const bg = Color(0xff070b12),
    ink = Color(0xfff3f5f7),
    muted = Color(0xff939da8),
    mint = Color(0xff9be3c6);

abstract final class DesktopPalette {
  static const background = Color(0xff12162e);
  static const rail = Color(0xff0e1226);
  static const panel = Color(0xff202947);
  static const paper = Color(0xfffff5df);
  static const muted = Color(0xffa6b0d0);
  static const gold = Color(0xffffd277);
  static const orange = Color(0xffff7856);
  static const blue = Color(0xff83acff);
  static const line = Color(0x33ffffff);

  static TextStyle heading(double size) => TextStyle(
    fontFamily: 'Songti SC',
    fontFamilyFallback: const ['STSong', 'Baskerville'],
    color: paper,
    fontWeight: FontWeight.w600,
    fontSize: size,
  );

  // Reuse the type, border and ink of the disc catalogue for transient UI.
  static const _panelShape = RoundedRectangleBorder(
    borderRadius: BorderRadius.all(Radius.circular(20)),
    side: BorderSide(color: line, width: .8),
  );
  static final dialog = DialogThemeData(
    backgroundColor: panel,
    surfaceTintColor: Colors.transparent,
    shadowColor: const Color(0xbb050916),
    iconColor: gold,
    shape: _panelShape,
    titleTextStyle: heading(23),
    contentTextStyle: const TextStyle(color: muted, fontSize: 15, height: 1.5),
  );
  static const menu = PopupMenuThemeData(
    color: panel,
    surfaceTintColor: Colors.transparent,
    shadowColor: Color(0xbb050916),
    elevation: 12,
    shape: RoundedRectangleBorder(
      borderRadius: BorderRadius.all(Radius.circular(14)),
      side: BorderSide(color: line, width: .8),
    ),
    textStyle: TextStyle(color: paper, fontSize: 14),
    labelTextStyle: WidgetStatePropertyAll(
      TextStyle(color: paper, fontSize: 14),
    ),
  );
  static const sheet = BottomSheetThemeData(
    backgroundColor: panel,
    modalBackgroundColor: panel,
    surfaceTintColor: Colors.transparent,
    modalBarrierColor: Color(0x78050916),
    dragHandleColor: muted,
    clipBehavior: Clip.antiAlias,
    shape: RoundedRectangleBorder(
      borderRadius: BorderRadius.vertical(top: Radius.circular(24)),
      side: BorderSide(color: line, width: .8),
    ),
  );

  // Keep button and input defaults scoped to a popup, never its source page.
  static ThemeData popupTheme(ThemeData base) => base.copyWith(
    dialogTheme: dialog,
    popupMenuTheme: menu,
    bottomSheetTheme: sheet,
    colorScheme: base.colorScheme.copyWith(
      primary: gold,
      onPrimary: background,
      surface: panel,
      onSurface: paper,
      onSurfaceVariant: muted,
      outline: line,
    ),
    textTheme: base.textTheme.apply(bodyColor: paper, displayColor: paper),
    iconTheme: base.iconTheme.copyWith(color: paper),
    textButtonTheme: TextButtonThemeData(
      style: TextButton.styleFrom(foregroundColor: gold),
    ),
    filledButtonTheme: FilledButtonThemeData(
      style: FilledButton.styleFrom(
        foregroundColor: background,
        backgroundColor: paper,
        shape: const StadiumBorder(),
      ),
    ),
    outlinedButtonTheme: OutlinedButtonThemeData(
      style: OutlinedButton.styleFrom(
        foregroundColor: paper,
        side: const BorderSide(color: line),
        shape: const StadiumBorder(),
      ),
    ),
    inputDecorationTheme: base.inputDecorationTheme.copyWith(
      hintStyle: const TextStyle(color: muted),
      labelStyle: const TextStyle(color: muted),
      enabledBorder: const UnderlineInputBorder(
        borderSide: BorderSide(color: line),
      ),
      focusedBorder: const UnderlineInputBorder(
        borderSide: BorderSide(color: gold),
      ),
    ),
  );
}

Color get appBackground => sharedDesktopStyle ? DesktopPalette.background : bg;

// A landscape phone can exceed the tablet rail breakpoint. The physical
// display stays stable across rotation, the keyboard and iPad split view.
bool _isPhone(ui.FlutterView? view) {
  if (view == null || !isMobilePlatform) return false;
  final display = view.display;
  return display.size.shortestSide / display.devicePixelRatio < 600;
}

bool phoneLayout(BuildContext context) =>
    isMobilePlatform && _isPhone(View.of(context));

// Use window orientation, never a child pane or the space above the keyboard.
// In particular a short landscape window on an iPad is still a tablet.
bool phoneLandscape(BuildContext context) =>
    phoneLayout(context) &&
    MediaQuery.orientationOf(context) == Orientation.landscape;

// Both the window and its cutout matter. Switching landscape sides can
// invalidate drag distances and overlay anchors without a size change.
typedef PhoneViewport = (Size, EdgeInsets);

PhoneViewport phoneViewportOf(BuildContext context) =>
    (MediaQuery.sizeOf(context), MediaQuery.viewPaddingOf(context));

// Settings builders and navigation policy also run outside the widget tree.
// Use the same display breakpoint as the app's single root view.
bool get isPhoneDevice => _isPhone(ui.PlatformDispatcher.instance.implicitView);
// Window resizing must not switch a tablet to the phone navigation stack.
// Keep isDesktop for host APIs that do not exist on iPadOS.
bool get isPadDevice => Platform.isIOS && !isPhoneDevice;
bool get usesDesktopLayout => isDesktop || isPadDevice;
bool get sharedDesktopStyle => usesDesktopLayout || isPhoneDevice;
bool get supportsListeningRoom => !isDesktop && !isPhoneDevice;

// A system sheet can take input focus without hiding the phone window.
// Background work and audio focus still use their own lifecycle policies.
bool playerWindowVisible(AppLifecycleState? state) =>
    state == null ||
    state == AppLifecycleState.resumed ||
    (state == AppLifecycleState.inactive && isPhoneDevice);

// The phone has two navigators. A dialog in either one must cover native
// highlights, but a non-opaque route must not mute the Flutter scene below.
class PhoneRouteFocus extends InheritedWidget {
  const PhoneRouteFocus({
    super.key,
    required this.current,
    required super.child,
  });
  final bool current;

  static bool isCurrent(BuildContext context) =>
      (context.dependOnInheritedWidgetOfExactType<PhoneRouteFocus>()?.current ??
          true) &&
      (ModalRoute.isCurrentOf(context) ?? true);

  @override
  bool updateShouldNotify(PhoneRouteFocus oldWidget) =>
      current != oldWidget.current;
}

double phoneBarHeight(BuildContext context) =>
    phoneLandscape(context) ? 58 : 76;

double phoneFooterHeight(
  BuildContext context,
  Pipo app, {
  bool detail = false,
}) {
  final dock = app.current != null ? phoneBarHeight(context) : 0.0;
  final tabs = detail || phoneLandscape(context) ? 0.0 : 58.0;
  return MediaQuery.paddingOf(context).bottom + dock + tabs;
}

const flipCurve = Cubic(.32, .72, 0, 1), closeCurve = Cubic(.6, .04, .22, 1);
// 4x export of desktop_record.svg for ImageProvider / platform decoders.
const defaultCover = 'assets/desktop_record.png';
typedef Json = Map<String, dynamic>;
typedef ResolvedAudio = ({
  String url,
  bool dolby,
  String? fileType,
  bool trial,
});

// The provider replied for this song, but supplied no usable stream.
// Connection, login and decoding failures keep their normal error handling.
class SongUnavailable extends StateError {
  SongUnavailable(super.message);
}

bool isTrialAudio(Json data) =>
    data['freeTrialInfo'] != null ||
    data['isTrial'] == true ||
    data['trial'] == true;

// Old queues and conversations can still contain retired catalogue IDs.
// File, cloud and locally rendered entries have their own provider names.
bool supportsMusicSource(String provider) => !const {
  'apple',
  'applemusic',
  'apple_music',
  'apple-music',
}.contains(provider.toLowerCase());

@immutable
class Track {
  const Track({
    required this.id,
    required this.title,
    this.artist = '',
    this.album = '',
    this.cover = '',
    this.url = '',
    this.durationMs = 0,
    this.provider = 'netease',
    this.extra = const {},
  });
  final String id, title, artist, album, cover, url, provider;
  final int durationMs;
  final Json extra;
  String get key => '$provider:$id';
  factory Track.fromJson(Json j) {
    final album = j['album'];
    final artists = j['artists'];
    return Track(
      id: j['id'].toString(),
      title: (j['title'] ?? j['name'] ?? '').toString(),
      artist: artists is List
          ? artists.map((e) => e['name']).whereType<String>().join(', ')
          : j['artist'] ?? '',
      album: album is Map ? album['name'] ?? '' : album ?? '',
      cover: j['cover'] ?? (album is Map ? album['picUrl'] : null) ?? '',
      url: j['url'] ?? '',
      provider: j['provider'] ?? 'netease',
      durationMs: (j['durationMs'] as num?)?.toInt() ?? 0,
      extra: Map<String, dynamic>.from(j['extra'] ?? {}),
    );
  }
  Json toJson() => {
    'id': id,
    'title': title,
    'artist': artist,
    'album': album,
    'cover': cover,
    'provider': provider,
    'durationMs': durationMs,
    'url': url,
    'extra': extra,
  };
}

final _songSeparators = RegExp(r'[\s\p{P}]', unicode: true);
final _songSignatures = Expando<String>();

String normalizedSongField(String value) =>
    value.toLowerCase().replaceAll(_songSeparators, '');

String recordingSignature(Track track) => _songSignatures[track] ??=
    '${normalizedSongField(track.title)}|${normalizedSongField(track.artist)}';

bool sameMusicRecording(Track left, Track right) {
  if (left.key == right.key) return true;
  if (left.title.isEmpty ||
      right.title.isEmpty ||
      left.artist.isEmpty ||
      right.artist.isEmpty) {
    return false;
  }
  if (recordingSignature(left) != recordingSignature(right)) return false;
  if (left.durationMs <= 0 || right.durationMs <= 0) {
    return left.album.isNotEmpty &&
        normalizedSongField(left.album) == normalizedSongField(right.album);
  }
  return (left.durationMs - right.durationMs).abs() < 2400;
}

// Stable partition after eligibility and taste ranking. The order within
// each provider stays intact, including the AI's choices and batch rotation.
Iterable<Track> preferMusicSource(
  Iterable<Track> ranked,
  String? preferred,
) sync* {
  if (preferred == null) {
    yield* ranked;
    return;
  }
  final fallback = <Track>[];
  for (final track in ranked) {
    if (track.provider == preferred) {
      yield track;
    } else {
      fallback.add(track);
    }
  }
  yield* fallback;
}

Iterable<Track> uniqueMusicRecordings(
  Iterable<Track> tracks, {
  Iterable<Track> excluding = const [],
}) sync* {
  final keys = <String>{};
  final recordings = <String, List<Track>>{};
  bool keep(Track track) {
    if (!keys.add(track.key)) return false;
    if (track.title.isNotEmpty && track.artist.isNotEmpty) {
      final group = recordings[recordingSignature(track)] ??= [];
      if (group.any((other) => sameMusicRecording(other, track))) return false;
      group.add(track);
    }
    return true;
  }

  for (final track in excluding) {
    keep(track);
  }
  for (final track in tracks) {
    if (keep(track)) yield track;
  }
}

@immutable
class IncompletePlaylist implements Exception {
  const IncompletePlaylist(this.tracks);
  final List<Track> tracks;
  @override
  String toString() => '歌单尚未完整读取，请稍后重试';
}

@immutable
class Playlist {
  const Playlist({
    required this.id,
    required this.name,
    String cover = '',
    this.localCover,
    this.count = 0,
    this.updateTime,
    this.provider = 'netease',
    this.owned = false,
    this.favorite = false,
  }) : originalCover = cover;
  final String id, name, originalCover, provider;
  final String? localCover;
  String get cover => localCover ?? originalCover;

  Playlist withCover(String? value) => value == localCover
      ? this
      : Playlist(
          id: id,
          name: name,
          cover: originalCover,
          localCover: value,
          count: count,
          updateTime: updateTime,
          provider: provider,
          owned: owned,
          favorite: favorite,
        );
  final int count;
  final int? updateTime;
  final bool owned, favorite;
  String get key => '$provider:$id';
  Json toJson() => {
    'id': id,
    'name': name,
    'cover': originalCover,
    'count': count,
    'updateTime': ?updateTime,
    'provider': provider,
    'owned': owned,
    'favorite': favorite,
  };
  factory Playlist.fromJson(Json j) => Playlist(
    id: j['id'].toString(),
    name: j['name'] ?? '',
    cover: j['cover'] ?? j['coverUrl'] ?? j['coverImgUrl'] ?? '',
    count: j['count'] ?? j['trackCount'] ?? 0,
    updateTime: (j['updateTime'] as num?)?.toInt(),
    provider: j['provider'] ?? 'netease',
    owned: j['owned'] == true,
    favorite: j['specialType'] != null
        ? j['specialType'] == 5
        : j['favorite'] is bool
        ? j['favorite'] == true
        : j['owned'] == true && (j['name'] ?? '').toString().endsWith('喜欢的音乐'),
  );
}

// A queue snapshot owns its source label. Replacing the queue cannot
// leave a previous playlist title on a recommendation or a room session.
final playlistQueueTitles = Expando<String>();

enum PageId {
  welcome,
  login,
  home,
  library,
  search,
  taste,
  settings,
  aiSettings,
  player,
  queue,
  chat,
  together,
}

/// Compare two word-synced documents against the local recording.
abstract interface class LyricRecording {
  Stream<bool> preferAlternate(List<int> primary, List<int> alternate);
}

abstract class Pipo extends ChangeNotifier {
  PageId get page;
  void go(PageId page);
  void openQueuePlayer({bool showLyrics = false});
  void back();
  Json get settings;
  T pref<T>(String key, T fallback) =>
      settings[key] is T ? settings[key] as T : fallback;
  Future<void> setPrefs(Json patch);
  Future<void> exportDiagnostics();
  Future<String> diagnosticsText();
  Future<Json> cacheStats();
  Future<void> clearAudioCache();
  void restoreRecommendation(Track track);
  Future<void> setPref(String key, dynamic value);
  int get tasteRevision;
  Json get recommendationContext;
  List<Track> rankEligibleTracks(List<Track> tracks);
  String get playbackMode => pref('playbackMode', 'PlaylistLoop');
  Future<void> updateTasteMemory(
    String key, {
    required int expectedRevision,
    Json? fact,
  });
  bool allowsRecommendation(
    Track track, {
    Iterable<String> requestedArtists = const [],
    bool specificallyRequested = false,
  });
  Json get accounts; // provider -> {id, nickname, avatarUrl}
  Future<void> refreshAccounts({
    String? connectedProvider,
    bool syncLibrary = true,
  });
  Future<void> logout(String provider);
  List<Track> get home;
  List<Playlist> get playlists;
  bool get playlistDirectoryComplete;
  List<Track> get history;
  List<Track> get library;
  Future<void> refresh();
  List<String> get orderedSearchSources;
  String? get preferredRecommendationSource;
  Future<List<Track>?> cachedTracks(Playlist playlist);
  Future<List<Track>> search(String query, {String? provider, int offset = 0});
  Future<List<Track>> tracks(Playlist playlist, {bool refresh = false});
  Future<List<Track>> cloud();
  Future<Playlist> createPlaylist(String name, {String provider = 'netease'});
  Future<void> setPlaylistCover(Playlist group, String? file);
  Future<void> setPlayerOrientation(Orientation target);
  bool get playingDolby;
  bool get externalPlayback;
  Future<void> modifyPlaylist(
    Playlist playlist,
    List<Track> tracks, {
    bool remove = false,
  });
  bool liked(Track track);
  Future<void> like(Track track);
  void dislike(Track track);
  Future<void> refreshHomeRecommendations();
  List<Track> get queue;
  Object? queueItemIdentity(int index);
  int get index;
  Track? get current =>
      index >= 0 && index < queue.length ? queue[index] : null;
  // Artwork enrichment belongs to the player, never to a saved queue or history.
  Track? get artworkTrack => current;
  Track? get nextArtworkTrack => null;
  bool get playing;
  bool get loading;
  int get positionMs;
  int get durationMs;
  ValueNotifier<int> get clock;
  // A frame can read the current song position without updating the rest of
  // the UI. Non-local players continue to own their published clock.
  int? get localLyricPositionMs;
  bool get lyricSeekPending;
  int get lyricClockRevision;
  LyricRecording? get lyricRecording;
  int get playbackSelectionRevision;
  int get navigationRevision;
  String? get playbackError;
  void reportPlayback(String? message);
  Future<bool> applyRoomCommand(
    String operation,
    List<Track> tracks,
    Json args,
  );
  Future<void> voiceCaptureChanged(
    Object token, {
    required bool active,
    required bool live,
  });
  Future<void> setPlaying(bool playing);
  Future<void> play(List<Track> tracks, {int start = 0});
  Future<void> playHome(List<Track> tracks);
  Future<bool> playAssistantQueue(
    List<Track> tracks, {
    required String continuation,
    required Json goal,
    Set<String> requestedKeys = const {},
    bool preserveCurrent = false,
  });
  Future<void> jump(int index);
  Future<void> toggle();
  Future<void> next();
  Future<void> previous();
  Future<void> seek(int milliseconds);
  void enqueue(List<Track> tracks, {bool next = false});
  void removeAt(int index);
  void reorder(int oldIndex, int newIndex);
  void clearQueue();
  int get lyricVersion;
  Future<Json> lyrics(Track track);
  Future<ResolvedAudio> resolve(Track track, {bool allowTrial = false});
  Future<Json> playSavedMixtape(Json args);
  void report(String? message);
}

class Cover extends StatelessWidget {
  const Cover(
    this.source, {
    super.key,
    this.size,
    this.radius = 0,
    this.fit = BoxFit.cover,
    this.observeFrame,
    this.observeError,
  });
  final String source;
  final double? size;
  final double radius;
  final BoxFit fit;
  final ImageFrameBuilder? observeFrame;
  final ImageErrorListener? observeError;
  @override
  Widget build(BuildContext context) {
    final edge = size;
    // Bound grid/list decodes without reducing artwork in the full player.
    // Use the same cache key for adjacent thumbnail sizes.
    final pixels = edge == null
        ? null
        : edge * MediaQuery.devicePixelRatioOf(context);
    final width = pixels == null || pixels > 512
        ? null
        : pixels <= 128
        ? 128
        : pixels <= 256
        ? 256
        : 512;
    final image = ResizeImage.resizeIfNeeded(
      width,
      null,
      coverProvider(source),
    );
    return ClipRRect(
      borderRadius: BorderRadius.circular(radius),
      child: SizedBox.square(
        dimension: size,
        child: Image(
          image: image,
          fit: fit,
          gaplessPlayback: true,
          frameBuilder: observeFrame,
          errorBuilder: (_, error, stack) {
            observeError?.call(error, stack);
            return Image.asset(defaultCover, cacheWidth: width, fit: fit);
          },
        ),
      ),
    );
  }
}

ImageProvider coverProvider(String source) {
  if (source.isEmpty) return const AssetImage(defaultCover);
  if (source.startsWith('assets/')) return AssetImage(source);
  final url = source.startsWith('//')
      ? 'https:$source'
      : source.replaceFirst('http://', 'https://');
  final uri = Uri.tryParse(url);
  if (uri?.scheme == 'file') return FileImage(File(uri!.toFilePath()));
  if (isLocalPath(url)) return FileImage(File(source));
  if (uri != null &&
      uri.scheme == 'https' &&
      (uri.host.endsWith('.music.126.net') ||
          uri.host.endsWith('.gtimg.cn') ||
          uri.host.endsWith('.gtimg.com'))) {
    return _MusicCover(uri);
  }
  return NetworkImage(url);
}

// Some artwork hosts reject Dart's default user agent. Keep the client
// specific to covers and share one download across thumbnail and tint decodes.
class _MusicCover extends ImageProvider<Uri> {
  const _MusicCover(this.uri);
  final Uri uri;
  static final _client = IOClient(
    HttpClient()
      ..userAgent = 'Pipo/0.4.34'
      ..connectionTimeout = const Duration(seconds: 8)
      ..maxConnectionsPerHost = 6,
  );
  static final _pending = <Uri, Future<Uint8List>>{};
  // Different decode widths have separate Flutter image cache keys. Retain a
  // short, byte-bounded window of compressed public artwork between them.
  static final _recent = <Uri, ({Uint8List bytes, DateTime? until})>{};
  static int _retained = 0;
  static const _desktopBudget = 12 * 1024 * 1024;
  static const _phoneBudget = 4 * 1024 * 1024;
  static const _phoneWindow = Duration(seconds: 3);

  // Cover the case, shuttle and landing decodes without retaining signed
  // links or extending the freshness of a time-limited response.
  static DateTime? _phoneExpiry(Uri key, http.Response response) {
    if (!isPhoneDevice ||
        key.hasQuery ||
        key.userInfo.isNotEmpty ||
        response.statusCode != HttpStatus.ok) {
      return null;
    }
    final headers = response.headers;
    final control = headers[HttpHeaders.cacheControlHeader] ?? '';
    final now = DateTime.now();
    final until = now.add(_phoneWindow);
    int? maxAge;
    for (final directive in control.toLowerCase().split(',')) {
      final parts = directive.split('=');
      switch (parts.first.trim()) {
        case 'no-store':
        case 'no-cache':
        case 'private':
          return null;
        case 'max-age':
          maxAge = int.tryParse(parts.last.trim());
          final age = int.tryParse(headers[HttpHeaders.ageHeader] ?? '0');
          if (maxAge == null ||
              age == null ||
              maxAge - age < _phoneWindow.inSeconds) {
            return null;
          }
      }
    }
    try {
      final expires = headers[HttpHeaders.expiresHeader];
      if (expires != null && HttpDate.parse(expires).isBefore(until)) {
        return null;
      }
      final date = headers[HttpHeaders.dateHeader];
      if (maxAge != null &&
          date != null &&
          until.difference(HttpDate.parse(date)).inSeconds >= maxAge) {
        return null;
      }
    } catch (_) {
      // An invalid freshness header should never prevent the image decoding.
      return null;
    }
    return until;
  }

  Future<Uint8List> _bytes(Uri key) async {
    final cached = _recent.remove(key);
    if (cached != null) {
      final until = cached.until;
      if (until == null || DateTime.now().isBefore(until)) {
        _recent[key] = cached;
        return cached.bytes;
      }
      _retained -= cached.bytes.length;
    }
    // A timed-out read must relinquish its connection too. Otherwise a few
    // stalled thumbnails can occupy every connection for the current cover.
    final abort = Completer<void>();
    final request = http.AbortableRequest(
      'GET',
      key,
      abortTrigger: abort.future,
    )..headers[HttpHeaders.acceptHeader] = 'image/*';
    final response = await _client
        .send(request)
        .then(http.Response.fromStream)
        .timeout(
          const Duration(seconds: 15),
          onTimeout: () {
            abort.complete();
            throw TimeoutException('Cover download timed out');
          },
        );
    if (response.statusCode >= 400) {
      throw http.ClientException('Cover HTTP ${response.statusCode}', key);
    }
    final bytes = response.bodyBytes;
    final budget = isDesktop ? _desktopBudget : _phoneBudget;
    if (bytes.isNotEmpty && bytes.length <= budget ~/ 3) {
      final until = isDesktop ? null : _phoneExpiry(key, response);
      if (!isDesktop && until == null) return bytes;
      while (_recent.length >= 128 || _retained + bytes.length > budget) {
        _retained -= _recent.remove(_recent.keys.first)!.bytes.length;
      }
      _recent[key] = (bytes: bytes, until: until);
      _retained += bytes.length;
    }
    return bytes;
  }

  @override
  Future<Uri> obtainKey(ImageConfiguration configuration) =>
      SynchronousFuture(uri);

  @override
  ImageStreamCompleter loadImage(Uri key, ImageDecoderCallback decode) =>
      MultiFrameImageStreamCompleter(codec: _load(key, decode), scale: 1);

  Future<ui.Codec> _load(Uri key, ImageDecoderCallback decode) async {
    final bytes = await _pending.putIfAbsent(
      key,
      () => _bytes(key).whenComplete(() {
        _pending.remove(key);
      }),
    );
    try {
      return await decode(await ui.ImmutableBuffer.fromUint8List(bytes));
    } catch (_) {
      if (identical(_recent[key]?.bytes, bytes)) {
        _retained -= _recent.remove(key)!.bytes.length;
      }
      rethrow;
    }
  }

  @override
  bool operator ==(Object other) => other is _MusicCover && other.uri == uri;
  @override
  int get hashCode => uri.hashCode;
}
