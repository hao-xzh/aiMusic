part of '../room.dart';

class _RoomMediaRelay {
  _RoomMediaRelay(this.ticket);
  final _RoomTicket ticket;
  final _client = HttpClient()..connectionTimeout = const Duration(seconds: 8);
  final _secretPath = _nonce();
  final timelineOrigin = <String, int>{};
  HttpServer? _server;
  bool _closed = false;

  String get _mediaBase => '$_roomsPath/${ticket.id}/media/';
  static final _name = RegExp(
    r'^(index\.m3u8|audio-[0-9a-f]{64}\.m4a|[0-9]{1,12}\.ts)$',
  );

  bool _valid(String path) {
    if (!path.startsWith(_mediaBase)) return false;
    final remainder = path.substring(_mediaBase.length).split('/');
    return remainder.length == 2 &&
        _roomId.hasMatch(remainder.first) &&
        _name.hasMatch(remainder.last);
  }

  Future<void> open() async {
    final server = await HttpServer.bind(
      InternetAddress.loopbackIPv4,
      0,
      shared: false,
    );
    if (_closed) {
      await server.close(force: true);
      return;
    }
    _server = server;
    server.listen((request) => unawaited(_relay(request)));
  }

  Uri? playerUrl(String path) {
    final server = _server;
    if (server == null || !_valid(path)) return null;
    return Uri(
      scheme: 'http',
      host: InternetAddress.loopbackIPv4.address,
      port: server.port,
      path: '/$_secretPath$path',
    );
  }

  Future<void> _relay(HttpRequest incoming) async {
    final reply = incoming.response;
    final prefix = '/$_secretPath';
    final localPath = incoming.uri.path;
    if (incoming.uri.hasQuery ||
        !localPath.startsWith(prefix) ||
        !const {'GET', 'HEAD'}.contains(incoming.method)) {
      reply.statusCode = HttpStatus.notFound;
      await reply.close();
      return;
    }
    final path = localPath.substring(prefix.length);
    if (!_valid(path)) {
      reply.statusCode = HttpStatus.notFound;
      await reply.close();
      return;
    }
    final playlist = path.endsWith('.m3u8');
    HttpClientRequest? request;
    try {
      final outgoing = request = await _client.openUrl(
        incoming.method,
        ticket.origin.replace(path: path),
      );
      outgoing.followRedirects = false;
      outgoing.headers.set(
        HttpHeaders.authorizationHeader,
        'Bearer ${ticket.token}',
      );
      final range = incoming.headers.value(HttpHeaders.rangeHeader);
      if (range != null && !playlist) {
        outgoing.headers.set(HttpHeaders.rangeHeader, range);
      }
      final remote = await outgoing.close().timeout(const Duration(seconds: 8));
      final ok =
          remote.statusCode == HttpStatus.ok ||
          remote.statusCode == HttpStatus.partialContent;
      if (!ok) {
        reply.statusCode = remote.isRedirect
            ? HttpStatus.badGateway
            : remote.statusCode;
        request.abort();
        return;
      }
      reply.statusCode = remote.statusCode;
      reply.headers.set(HttpHeaders.cacheControlHeader, 'no-store');
      for (final header in const [
        HttpHeaders.contentTypeHeader,
        HttpHeaders.contentRangeHeader,
        HttpHeaders.acceptRangesHeader,
      ]) {
        final value = remote.headers.value(header);
        if (value != null) reply.headers.set(header, value);
      }
      if (remote.contentLength >= 0 &&
          remote.compressionState !=
              HttpClientResponseCompressionState.decompressed) {
        reply.contentLength = remote.contentLength;
      }
      if (incoming.method == 'HEAD') {
        await remote.drain<void>().timeout(const Duration(seconds: 8));
      } else if (playlist) {
        final bytes = BytesBuilder(copy: false);
        await for (final chunk in remote.timeout(const Duration(seconds: 8))) {
          if (bytes.length + chunk.length > 256 * 1024) {
            throw const FormatException();
          }
          bytes.add(chunk);
        }
        final body = bytes.takeBytes();
        final manifest = const LineSplitter().convert(utf8.decode(body));
        int? firstDate;
        for (final line in manifest) {
          if (line.startsWith('#EXT-X-PROGRAM-DATE-TIME:')) {
            firstDate ??= DateTime.tryParse(
              line.substring(25).trim(),
            )?.millisecondsSinceEpoch;
          }
          // This service emits same-room relative TS references. Never hand an
          // external URL or a key URI to AVPlayer.
          if (line.isEmpty) continue;
          if (line.startsWith('#')
              ? line.contains('URI=')
              : !RegExp(r'^[0-9]{1,12}\.ts$').hasMatch(line)) {
            throw const FormatException();
          }
        }
        if (manifest.firstOrNull != '#EXTM3U') throw const FormatException();
        if (firstDate != null) {
          timelineOrigin[path] = firstDate;
          if (timelineOrigin.length > 8) {
            timelineOrigin.remove(timelineOrigin.keys.first);
          }
        }
        reply.contentLength = body.length;
        reply.add(body);
      } else {
        await reply.addStream(remote.timeout(const Duration(seconds: 8)));
      }
    } catch (_) {
      request?.abort();
      // Status and headers may already be committed by a partial audio response.
      try {
        reply.statusCode = HttpStatus.badGateway;
        reply.contentLength = 0;
      } catch (_) {
        /* The player handles a truncated response. */
      }
    } finally {
      try {
        await reply.close();
      } catch (_) {
        /* The player abandoned the request. */
      }
    }
  }

  Future<void> close() async {
    _closed = true;
    _client.close(force: true);
    await _server?.close(force: true);
  }
}

class _RoomAudio {
  _RoomAudio(_RoomTicket ticket, this.now, this.changed)
    : relay = _RoomMediaRelay(ticket) {
    _errors = player.errorStream.listen((_) => _failed());
    _processing = player.processingStateStream.listen((_) => changed());
  }

  final AudioPlayer player = AudioPlayer(handleAudioSessionActivation: true);
  final _RoomMediaRelay relay;
  final int Function() now;
  final VoidCallback changed;
  late final StreamSubscription<PlayerException> _errors;
  late final StreamSubscription<ProcessingState> _processing;
  _RoomState? _desired;
  String? _path, _epoch;
  int? _retryAt;
  Object? _pendingSeek;
  bool _working = false, _closed = false, _interrupted = false;

  bool get loading => const {
    ProcessingState.loading,
    ProcessingState.buffering,
  }.contains(player.processingState);

  Future<void> open() => relay.open();

  void sync(_RoomState state, {bool forceSeek = false}) {
    if (_desired?.mediaPath != state.mediaPath ||
        _desired?.epoch != state.epoch) {
      _pendingSeek = null;
    }
    _desired = state;
    if (forceSeek) _pendingSeek = Object();
    if (!_working) unawaited(_apply());
  }

  void interrupt(bool interrupted) {
    if (_closed) return;
    _interrupted = interrupted;
    if (!_working) unawaited(_apply());
  }

  void _failed() {
    if (_closed) return;
    _retryAt = now() + 1500;
    changed();
  }

  Future<void> _apply() async {
    _working = true;
    try {
      while (!_closed && _desired != null) {
        final state = _desired!;
        if (_interrupted) {
          await player.pause();
          if (_interrupted) break;
          continue;
        }
        final target = relay.playerUrl(state.mediaPath);
        if (target == null || state.track == null) {
          await player.pause();
          if (state.track == null && _path != null) {
            _path = _epoch = null;
            await player.stop();
          }
        } else {
          final retry = _retryAt;
          final load =
              _path != state.mediaPath ||
              _epoch != state.epoch ||
              (retry != null && now() >= retry);
          if (load) {
            await player.pause();
            if (_closed ||
                _interrupted ||
                _desired?.mediaPath != state.mediaPath ||
                _desired?.epoch != state.epoch) {
              continue;
            }
            _path = state.mediaPath;
            _epoch = state.epoch;
            _retryAt = null;
            // A newer poll may arrive while this URL is still loading.
            _pendingSeek ??= Object();
            await player
                .setUrl(target.toString())
                .timeout(const Duration(seconds: 12));
          }
          if (identical(_desired, state) &&
              !_closed &&
              !_interrupted &&
              _retryAt == null) {
            if (state.status == 'ready' &&
                player.processingState == ProcessingState.ready) {
              final windowDate = relay.timelineOrigin[state.mediaPath];
              final elapsed = state.elapsedAt(now());
              final position = windowDate != null && state.mediaOrigin > 0
                  ? state.mediaAbsolutePosition +
                        elapsed -
                        (windowDate - state.mediaOrigin)
                  : state.mediaPosition + elapsed;
              final duration = player.duration?.inMilliseconds;
              final offset = position.clamp(
                0,
                duration != null && duration > 0
                    ? duration
                    : math.max(0, position),
              );
              final seek = _pendingSeek;
              if (seek != null ||
                  (player.position.inMilliseconds - offset).abs() >
                      (state.playing ? 850 : 180)) {
                await player.seek(Duration(milliseconds: offset.toInt()));
                if (identical(seek, _pendingSeek)) _pendingSeek = null;
              }
            }
            if (identical(_desired, state) && !_closed && !_interrupted) {
              if (state.advancing && !player.playing) {
                unawaited(player.play().catchError((Object _) => _failed()));
              } else if (!state.advancing && player.playing) {
                await player.pause();
              }
            }
          }
        }
        if (identical(_desired, state) && !_interrupted) break;
      }
    } catch (_) {
      _failed();
    } finally {
      _working = false;
    }
  }

  Future<void> suspend() async {
    _desired = null;
    _pendingSeek = null;
    try {
      await player.pause();
    } catch (_) {
      /* The player can be closing. */
    }
  }

  Future<void> close() async {
    _closed = true;
    _desired = null;
    await _errors.cancel();
    await _processing.cancel();
    await relay.close();
    await player.dispose();
  }
}
