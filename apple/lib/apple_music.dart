import 'dart:convert';
import 'dart:io';
import 'dart:isolate';
import 'dart:typed_data';

import 'package:flutter/services.dart';
import 'package:http/http.dart' as http;
import 'core.dart';

abstract final class AppleMusic {
  // iPhone shares the phone catalogue with Android. Keep the existing iPad
  // source, including while its window is narrow or the device rotates.
  static bool get available => Platform.isIOS && !isPhoneDevice;

  static bool isProvider(String provider) => const {
    'apple',
    'applemusic',
    'apple_music',
    'apple-music',
  }.contains(provider.toLowerCase());

  static bool supportsProvider(String provider) =>
      available || !isProvider(provider);

  static const channel = MethodChannel('pipo/apple_music');
  static Future<bool> connect() async =>
      available && (await channel.invokeMethod<bool>('connect') ?? false);
  static Future<bool> authorized() async =>
      available && (await channel.invokeMethod<bool>('authorized') ?? false);
  static Future<List<Track>> search(String term, int offset) async {
    if (!available) return [];
    final client = http.Client();
    try {
      return await _search(client, term, offset);
    } finally {
      client.close();
    }
  }

  static Future<List<Track>> _search(
    http.Client client,
    String term,
    int offset,
  ) async {
    final url = Uri.https('itunes.apple.com', '/search', {
      'term': term,
      'entity': 'song',
      'country': 'CN',
      'limit': '50',
      'offset': '$offset',
    });
    final response = await client.get(url).timeout(const Duration(seconds: 8));
    if (response.statusCode != 200) throw StateError('无法连接 Apple Music 国区曲库');
    final songs =
        jsonDecode(utf8.decode(response.bodyBytes))['results'] as List;
    return [
      for (final s in songs)
        if (s['trackId'] != null)
          Track(
            provider: 'apple',
            id: s['trackId'].toString(),
            title: s['trackName'] ?? '',
            album: s['collectionName'] ?? '',
            artist: s['artistName'] ?? '',
            durationMs: s['trackTimeMillis'] ?? 0,
            cover: (s['artworkUrl100'] ?? '').toString().replaceFirst(
              '100x100bb',
              '1000x1000bb',
            ),
            extra: {'appleAlbumId': s['collectionId']?.toString()},
          ),
    ];
  }

  static String _word(String value) =>
      value.toLowerCase().replaceAll(RegExp(r'[\s·，、,.\-—_]+'), '');
  static Future<String?> _artwork(Track track, http.Client client) async {
    if (!available ||
        track.extra['cloud'] == true ||
        track.durationMs <= 0 ||
        !['apple', 'qq', 'netease'].contains(track.provider)) {
      return null;
    }
    final id = track.provider == 'apple'
        ? track.extra['appleAlbumId']?.toString()
        : null;
    Track? match;
    if (id == null) {
      if ([
        track.title,
        track.artist,
        track.album,
      ].any((s) => s.isEmpty || s.length > 256)) {
        return null;
      }
      final hits = await _search(
        client,
        '${track.title} ${track.artist} ${track.album}',
        0,
      );
      match = hits
          .where(
            (t) =>
                _word(t.title) == _word(track.title) &&
                _word(t.artist) == _word(track.artist) &&
                _word(t.album) == _word(track.album) &&
                (t.durationMs - track.durationMs).abs() < 2500,
          )
          .firstOrNull;
      if (match == null) return null;
    }
    final albumId = id ?? match?.extra['appleAlbumId']?.toString() ?? '';
    if (!RegExp(r'^[1-9]\d{0,18}$').hasMatch(albumId)) return null;
    var uri = Uri.https('music.apple.com', '/cn/album/$albumId');
    for (var redirects = 0; redirects < 2; redirects++) {
      final result = await client.send(
        http.Request('GET', uri)
          ..followRedirects = false
          ..headers['Accept-Language'] = 'zh-CN',
      );
      if (result.isRedirect) {
        final next = uri.resolve(result.headers['location'] ?? '');
        if (!_validAlbum(next, albumId)) return null;
        uri = next;
        continue;
      }
      if (result.statusCode != 200) return null;
      final data = BytesBuilder(copy: false);
      await for (final chunk in result.stream) {
        if (data.length + chunk.length > 2097152) return null;
        data.add(chunk);
      }
      return _parseArtwork(data.takeBytes(), albumId, match?.id, track.title);
    }
    return null;
  }

  static bool _validAlbum(Uri? uri, String albumId) =>
      uri != null &&
      uri.origin == 'https://music.apple.com' &&
      uri.path.startsWith('/cn/album/') &&
      uri.pathSegments.last == albumId &&
      uri.userInfo.isEmpty &&
      !uri.hasQuery;

  // Isolate only the bounded payload and matching fields, never the HTTP client
  // or Track.extra (which can itself include the original cover bytes).
  static Future<String?> _parseArtwork(
    Uint8List data,
    String albumId,
    String? matchId,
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
      if (matchId != null) {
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

final class AppleArtworkRequest {
  final _client = http.Client();
  bool _closed = false;

  Future<String?> load(Track track) =>
      AppleMusic._artwork(track, _client).timeout(const Duration(seconds: 8));

  void close() {
    if (_closed) return;
    _closed = true;
    _client.close();
  }
}
