import 'dart:convert';
import 'dart:isolate';
import 'dart:typed_data';

import 'package:http/http.dart' as http;

import 'core.dart' show Track, isLocalPath;

/// A single anonymous artwork lookup. Only public catalogue metadata leaves
/// the device, never provider IDs, account data or the rest of Track.extra.
final class PublicArtworkRequest {
  final _client = http.Client();
  bool _closed = false;

  Future<({String? cover, String? motion})?> load(
    Track track, {
    required bool motion,
  }) async {
    final missingCover = track.cover.trim().isEmpty;
    if (_closed ||
        (!motion && !missingCover) ||
        (track.provider != 'qq' && track.provider != 'netease') ||
        isLocalPath(track.url) ||
        track.url.startsWith('file:') ||
        track.url.startsWith('content:') ||
        track.extra['cloud'] == true ||
        track.durationMs <= 0 ||
        [
          track.title,
          track.artist,
          track.album,
        ].any((value) => value.length > 256 || _word(value).isEmpty)) {
      close();
      return null;
    }

    String? cover;
    Future<String?> lookup() async {
      final metadata = await _read(
        Uri.https('itunes.apple.com', '/search', {
          'term': '${track.title} ${track.artist} ${track.album}',
          'entity': 'song',
          'country': 'CN',
          'limit': '50',
        }),
      );
      if (_closed || metadata == null) return null;
      final match = await _match(
        metadata,
        _word(track.title),
        _word(track.artist),
        _word(track.album),
        track.durationMs,
      );
      if (_closed || match == null) return null;
      if (missingCover) cover = match.cover;
      if (!motion) return null;

      final page = await _read(
        Uri.https('music.apple.com', '/cn/album/${match.albumId}'),
        albumId: match.albumId,
      );
      if (_closed || page == null) return null;
      return _parseArtwork(page, match.albumId, match.trackId, track.title);
    }

    try {
      final video = await lookup().timeout(const Duration(seconds: 8));
      if (_closed || (cover == null && video == null)) return null;
      return (cover: cover, motion: video);
    } catch (_) {
      if (_closed) return null;
      // A failed or slow album page cannot invalidate the metadata match.
      if (cover == null) rethrow;
      return (cover: cover, motion: null);
    } finally {
      close();
    }
  }

  void close() {
    if (_closed) return;
    _closed = true;
    _client.close();
  }

  Future<Uint8List?> _read(Uri uri, {String? albumId}) async {
    const maxBytes = 2 * 1024 * 1024;
    for (var redirects = 0; redirects < 2; redirects++) {
      final request = http.Request('GET', uri)..followRedirects = false;
      if (albumId != null) request.headers['Accept-Language'] = 'zh-CN';
      final result = await _client.send(request);
      if (_closed) return null;
      if (result.isRedirect && albumId != null && redirects == 0) {
        final location = result.headers['location'];
        if (location == null) return null;
        final next = uri.resolve(location);
        if (!_validAlbum(next, albumId)) return null;
        await result.stream.listen(null).cancel();
        if (_closed) return null;
        uri = next;
        continue;
      }
      if (result.statusCode != 200 || (result.contentLength ?? 0) > maxBytes) {
        return null;
      }
      final data = BytesBuilder(copy: false);
      await for (final chunk in result.stream) {
        if (_closed || data.length + chunk.length > maxBytes) return null;
        data.add(chunk);
      }
      return data.takeBytes();
    }
    return null;
  }

  static String _word(String value) =>
      value.toLowerCase().replaceAll(RegExp(r'[\s·，、,.\-—_]+'), '');

  // Keep both parsers isolated from the client and potentially large Track.extra.
  static Future<({String albumId, String trackId, String? cover})?> _match(
    Uint8List data,
    String title,
    String artist,
    String album,
    int durationMs,
  ) => Isolate.run(() {
    final rows = jsonDecode(utf8.decode(data))['results'] as List;
    final id = RegExp(r'^[1-9]\d{0,18}$');
    for (final row in rows) {
      final time = row['trackTimeMillis'];
      if (time is! int ||
          time <= 0 ||
          (time - durationMs).abs() >= 2500 ||
          _word(row['trackName'] ?? '') != title ||
          _word(row['artistName'] ?? '') != artist ||
          _word(row['collectionName'] ?? '') != album) {
        continue;
      }
      final albumId = row['collectionId']?.toString() ?? '';
      final trackId = row['trackId']?.toString() ?? '';
      if (!id.hasMatch(albumId) || !id.hasMatch(trackId)) continue;
      return (
        albumId: albumId,
        trackId: trackId,
        cover: _staticCover(row['artworkUrl100']),
      );
    }
    return null;
  });

  static String? _staticCover(Object? value) {
    if (value is! String) return null;
    final uri = Uri.tryParse(value);
    if (uri == null ||
        !uri.isScheme('https') ||
        !RegExp(r'^is\d+(?:-ssl)?\.mzstatic\.com$').hasMatch(uri.host) ||
        uri.port != 443 ||
        uri.userInfo.isNotEmpty ||
        uri.hasQuery ||
        uri.hasFragment ||
        !RegExp(
          r'^/image/thumb/Music\d*/.+/100x100bb\.(?:jpe?g|png|webp)$',
        ).hasMatch(uri.path)) {
      return null;
    }
    return uri.toString().replaceFirst('/100x100bb.', '/1000x1000bb.');
  }

  static bool _validAlbum(Uri? uri, String albumId) =>
      uri != null &&
      uri.isScheme('https') &&
      uri.host == 'music.apple.com' &&
      uri.port == 443 &&
      uri.path.startsWith('/cn/album/') &&
      uri.pathSegments.last == albumId &&
      uri.userInfo.isEmpty &&
      !uri.hasQuery &&
      !uri.hasFragment;

  static Future<String?> _parseArtwork(
    Uint8List data,
    String albumId,
    String matchId,
    String title,
  ) => Isolate.run<String?>(() {
    final html = utf8.decode(data);
    final script = RegExp(
      r'''<script\b[^>]*\bid=["']serialized-server-data["'][^>]*>(.*?)</script\s*>''',
      dotAll: true,
      caseSensitive: false,
    ).firstMatch(html)?[1];
    if (script == null) return null;
    final rows = jsonDecode(script)['data'] as List;
    for (final row in rows) {
      final intent = row['intent'], page = row['data'];
      if (intent?[r'$kind'] != 'AlbumDetailPageIntent' ||
          intent['contentDescriptor']?['identifiers']?['storeAdamID']
                  ?.toString() !=
              albumId ||
          !_validAlbum(Uri.tryParse(page?['canonicalURL'] ?? ''), albumId)) {
        continue;
      }
      final sections = page['sections'] as List;
      final songs = sections
          .where((s) => s['itemKind'] == 'trackLockup')
          .expand((s) => s['items'] as List);
      if (!songs.any(
        (s) =>
            s['contentDescriptor']?['identifiers']?['storeAdamID']
                    ?.toString() ==
                matchId &&
            _word(s['title'] ?? '') == _word(title),
      )) {
        continue;
      }
      for (final section in sections) {
        if (section['id'] != 'album-detail-header-section - $albumId') {
          continue;
        }
        for (final item in section['items']) {
          if (item['id'] != 'album-detail-header - $albumId') continue;
          final src =
              item['videoArtwork']?['dictionary']?['motionDetailSquare']?['video'] ??
              item['tallVideoArtwork']?['dictionary']?['motionDetailTall']?['video'];
          final video = Uri.tryParse(src ?? '');
          if (video != null &&
              video.isScheme('https') &&
              video.host == 'mvod.itunes.apple.com' &&
              video.port == 443 &&
              video.userInfo.isEmpty &&
              !video.hasFragment &&
              RegExp(
                r'^/itunes-assets/HLS(?:Music|Video)\d+/.+\.m3u8$',
              ).hasMatch(video.path)) {
            return video.toString();
          }
        }
      }
    }
    return null;
  });
}
