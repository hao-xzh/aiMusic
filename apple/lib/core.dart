import 'dart:async';
import 'dart:io';
import 'dart:ui' as ui;
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:http/http.dart' as http;
import 'package:http/io_client.dart';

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
}

Color get appBackground => Platform.isMacOS ? DesktopPalette.background : bg;

const flipCurve = Cubic(.32, .72, 0, 1), closeCurve = Cubic(.6, .04, .22, 1);
const defaultCover = 'assets/login-music-classics-handdrawn.webp';
typedef Json = Map<String, dynamic>;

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

@immutable
class Playlist {
  const Playlist({
    required this.id,
    required this.name,
    String cover = '',
    this.localCover,
    this.count = 0,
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
          provider: provider,
          owned: owned,
          favorite: favorite,
        );
  final int count;
  final bool owned, favorite;
  String get key => '$provider:$id';
  Json toJson() => {
    'id': id,
    'name': name,
    'cover': originalCover,
    'count': count,
    'provider': provider,
    'owned': owned,
    'favorite': favorite,
  };
  factory Playlist.fromJson(Json j) => Playlist(
    id: j['id'].toString(),
    name: j['name'] ?? '',
    cover: j['cover'] ?? j['coverUrl'] ?? j['coverImgUrl'] ?? '',
    count: j['count'] ?? j['trackCount'] ?? 0,
    provider: j['provider'] ?? 'netease',
    owned: j['owned'] == true,
    favorite:
        j['favorite'] == true ||
        j['specialType'] == 5 ||
        (j['owned'] == true && (j['name'] ?? '').toString().endsWith('喜欢的音乐')),
  );
}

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
  Future<void> refreshAccounts({String? connectedProvider});
  Future<void> logout(String provider);
  List<Track> get home;
  List<Playlist> get playlists;
  List<Track> get history;
  List<Track> get library;
  Future<void> refresh();
  Future<List<Track>> search(String query, {String? provider, int offset = 0});
  Future<List<Track>> tracks(Playlist playlist, {bool refresh = false});
  Future<List<Track>> cloud();
  Future<Playlist> createPlaylist(String name, {String provider = 'netease'});
  Future<void> setPlaylistCover(Playlist group, String? file);
  Future<void> returnToPortrait();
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
  int get index;
  Track? get current =>
      index >= 0 && index < queue.length ? queue[index] : null;
  bool get playing;
  bool get loading;
  int get positionMs;
  int get durationMs;
  ValueNotifier<int> get clock;
  // A frame can read the current song position without updating the rest of
  // the UI. Non-local players continue to own their published clock.
  int? get localLyricPositionMs => null;
  bool get lyricSeekPending => false;
  int get lyricClockRevision => 0;
  LyricRecording? get lyricRecording => null;
  String? get error;
  Future<void> play(List<Track> tracks, {int start = 0});
  Future<void> playHome(List<Track> tracks) => play(tracks);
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
  Future<({String url, bool dolby})> resolve(Track track);
  Future<void> recommend();
  Future<void> mix(List<Track> tracks);
  Future<Json> studio(Json args);
  void report(String? message);
}

class Cover extends StatelessWidget {
  const Cover(
    this.source, {
    super.key,
    this.size,
    this.radius = 0,
    this.fit = BoxFit.cover,
  });
  final String source;
  final double? size;
  final double radius;
  final BoxFit fit;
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
          errorBuilder: (_, _, _) =>
              Image.asset(defaultCover, cacheWidth: width, fit: fit),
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
  if (url.startsWith('/')) return FileImage(File(source));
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
  static final _recent = <Uri, Uint8List>{};
  static int _retained = 0;
  static const _budget = 12 * 1024 * 1024;

  Future<Uint8List> _bytes(Uri key) async {
    final cached = _recent.remove(key);
    if (cached != null) {
      _recent[key] = cached;
      return cached;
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
    if (Platform.isMacOS && bytes.isNotEmpty && bytes.length <= _budget ~/ 3) {
      while (_recent.length >= 128 || _retained + bytes.length > _budget) {
        _retained -= _recent.remove(_recent.keys.first)!.length;
      }
      _recent[key] = bytes;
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
      _retained -= _recent.remove(key)?.length ?? 0;
      rethrow;
    }
  }

  @override
  bool operator ==(Object other) => other is _MusicCover && other.uri == uri;
  @override
  int get hashCode => uri.hashCode;
}
