part of '../assistant.dart';

class AssistantMcpStatus {
  const AssistantMcpStatus({
    this.enabled = false,
    this.running = false,
    this.detail = '仅本机可用，可控制播放、修改歌单和偏好。',
    this.endpoint = _AssistantMcp.endpoint,
    this.authorization,
  });

  final bool enabled;
  final bool running;
  final String detail;
  final String endpoint;
  final String? authorization;
}

class _AssistantMcp {
  _AssistantMcp(this.owner);

  late _ToolTurn _toolSession = owner.tools.createTurn();

  final _Assistant owner;
  final status = ValueNotifier(const AssistantMcpStatus());
  final _storage = const FlutterSecureStorage();
  HttpServer? _server;
  String? _token;
  Future<void> _state = Future.value();
  int _serving = 0;

  static const endpoint = 'http://127.0.0.1:18960/mcp';
  static const _secretKey = 'assistant.mcp.authorization.v1';
  static const _port = 18960;
  static const _legacy = [
    '2025-11-25',
    '2025-06-18',
    '2025-03-26',
    '2024-11-05',
  ];
  static const _modern = '2026-07-28';
  static const _versions = [_modern, ..._legacy];
  static const _serverInfo = {'name': 'Pipo', 'version': '0.4.34'};
  static const _capabilities = {'tools': {}};

  static const _quick = {
    'pipo_now_playing': _Tool(
      'pipo_now_playing',
      '查询当前歌曲',
      '查询本机 Pipo 当前歌曲的歌名、歌手和播放状态。',
      {},
    ),
    'pipo_next': _Tool('pipo_next', '切换下一首', '切换到本机 Pipo 播放队列的下一首。', {}),
    'pipo_search_and_play': _Tool(
      'pipo_search_and_play',
      '搜索并播放',
      '按歌名和可选歌手搜索，立即插播一首匹配歌曲，保留原队列。',
      {'query': _text, 'artist': _text},
      ['query'],
    ),
  };

  String _newToken() {
    final random = math.Random.secure();
    final bytes = List<int>.generate(32, (_) => random.nextInt(256));
    return base64Url.encode(bytes).replaceAll('=', '');
  }

  void _publish(String detail, {bool? enabled}) {
    status.value = AssistantMcpStatus(
      enabled: enabled ?? status.value.enabled,
      running: _server != null,
      authorization: _server != null && _token != null
          ? 'Bearer $_token'
          : null,
      detail: detail,
    );
  }

  Future<void> enable(bool value) {
    return _state = _state.catchError((Object _) {}).then((_) async {
      try {
        if (owner.app.pref('localMcpEnabled', false) != value) {
          await owner.app.setPref('localMcpEnabled', value);
        }
        if (!value) {
          final existing = _server;
          _server = null;
          _token = null;
          _toolSession = owner.tools.createTurn();
          _publish('本机服务已停止', enabled: false);
          await existing?.close(force: true);
          return;
        }
        if (_server != null) return;
        _publish('正在启动本机服务', enabled: true);
        _token = await _storage.read(key: _secretKey);
        if (_token == null || _token!.isEmpty) {
          _token = _newToken();
          await _storage.write(key: _secretKey, value: _token);
        }
        final server = await HttpServer.bind(
          InternetAddress.loopbackIPv4,
          _port,
        );
        _server = server;
        server.idleTimeout = const Duration(seconds: 15);
        server.listen(
          (request) => unawaited(_receive(request)),
          onError: (Object _) {
            if (identical(_server, server)) {
              _server = null;
              unawaited(server.close(force: true).then((_) {}));
              _publish('本机服务已断开', enabled: true);
            }
          },
        );
        _publish('本机监听正常', enabled: true);
      } on Exception {
        _publish('本机服务启动失败，请检查权限和端口', enabled: value);
      }
    });
  }

  Future<void> rotate() {
    return _state = _state.catchError((Object _) {}).then((_) async {
      if (_server == null) return;
      try {
        final next = _newToken();
        await _storage.write(key: _secretKey, value: next);
        _token = next;
        _toolSession = owner.tools.createTurn();
        _publish('本机服务授权已更新');
      } on Exception {
        _publish('本机服务授权更新失败');
      }
    });
  }

  void accountChanged() {
    _toolSession = owner.tools.createTurn();
  }

  Future<void> _receive(HttpRequest request) async {
    final response = request.response;
    response.headers.set('cache-control', 'no-store');
    var admitted = false;
    final scope = owner._accountScope;
    try {
      final requestedHost = request.headers.value('host');
      final origin = request.headers.value('origin');
      const allowedHosts = ['127.0.0.1:$_port', 'localhost:$_port'];
      if (!allowedHosts.contains(requestedHost) ||
          (origin != null &&
              !allowedHosts.map((host) => 'http://$host').contains(origin))) {
        response.statusCode = HttpStatus.forbidden;
        return;
      }
      if (!['/mcp', '/mcp/'].contains(request.uri.path)) {
        response.statusCode = HttpStatus.notFound;
        return;
      }
      final token = _token;
      final auth = request.headers.value(HttpHeaders.authorizationHeader);
      if (token == null || !_sameSecret(auth ?? '', 'Bearer $token')) {
        response.statusCode = HttpStatus.unauthorized;
        response.headers.set('www-authenticate', 'Bearer');
        return;
      }
      if (request.method != 'POST') {
        response.statusCode = HttpStatus.methodNotAllowed;
        response.headers.set('allow', 'POST');
        return;
      }
      if (request.headers.contentType?.mimeType != 'application/json') {
        response.statusCode = HttpStatus.unsupportedMediaType;
        return;
      }
      if (_serving >= 8) {
        response.statusCode = HttpStatus.serviceUnavailable;
        return;
      }
      _serving++;
      admitted = true;
      const maxBody = 64 * 1024;
      if (request.contentLength > maxBody) {
        response.statusCode = HttpStatus.requestEntityTooLarge;
        return;
      }
      final bytes = <int>[];
      await for (final batch in request.timeout(const Duration(seconds: 8))) {
        if (bytes.length + batch.length > maxBody) {
          response.statusCode = HttpStatus.requestEntityTooLarge;
          return;
        }
        bytes.addAll(batch);
      }
      Object? data;
      try {
        data = jsonDecode(utf8.decode(bytes));
      } on FormatException {
        response.headers.contentType = ContentType.json;
        response.write(jsonEncode(_mcpError(null, -32700, 'Parse error')));
        return;
      }
      final result = await _handle(data, request, token, scope);
      if (owner._accountScope != scope) {
        response.statusCode = HttpStatus.conflict;
        return;
      }
      if (result == null) {
        response.statusCode = HttpStatus.accepted;
        return;
      }
      final accept = request.headers.value('accept') ?? '';
      final eventStream =
          accept.contains('text/event-stream') &&
          !accept.contains('application/json');
      response.headers.contentType = eventStream
          ? ContentType('text', 'event-stream', charset: 'utf-8')
          : ContentType.json;
      final encoded = jsonEncode(result);
      response.write(
        eventStream ? 'event: message\ndata: $encoded\n\n' : encoded,
      );
    } on TimeoutException {
      response.statusCode = HttpStatus.requestTimeout;
    } on Exception {
      response.statusCode = HttpStatus.badRequest;
    } finally {
      if (admitted) _serving--;
      try {
        await response.close();
      } on Exception {
        // The local client may have already closed its response stream.
      }
    }
  }

  Future<Json?> _handle(
    Object? data,
    HttpRequest request,
    String token,
    String scope,
  ) async {
    final rpc = _json(data);
    final method = _string(rpc['method']);
    final id = rpc['id'];
    if (rpc['jsonrpc'] != '2.0' ||
        method.isEmpty ||
        (id != null && id is! String && id is! num)) {
      return _mcpError(null, -32600, 'Invalid Request');
    }
    if (id == null && method.startsWith('notifications/')) return null;
    if (id == null) return _mcpError(null, -32600, 'Invalid Request');
    if (rpc['params'] != null && rpc['params'] is! Map) {
      return _mcpError(id, -32602, 'Invalid params');
    }
    final params = _json(rpc['params']);
    final headers = request.headers;
    final version = headers.value('mcp-protocol-version');
    final metaVersion = _json(
      params['_meta'],
    )['io.modelcontextprotocol/protocolVersion'];
    final modern = version == _modern || metaVersion == _modern;
    if (version != null &&
        !_versions.contains(version) &&
        method != 'initialize') {
      request.response.statusCode = HttpStatus.badRequest;
      return _mcpError(id, -32022, 'Unsupported protocol version');
    }
    if (modern &&
        (version != metaVersion ||
            headers.value('mcp-method') != method ||
            (method == 'tools/call' &&
                headers.value('mcp-name') != params['name']))) {
      request.response.statusCode = HttpStatus.badRequest;
      return _mcpError(id, -32020, 'Header mismatch');
    }
    Json result;
    switch (method) {
      case 'initialize':
        final requested = params['protocolVersion'];
        result = {
          'protocolVersion': _legacy.contains(requested)
              ? requested
              : _legacy.first,
          'serverInfo': _serverInfo,
          'capabilities': _capabilities,
        };
        _publish('运行中，已收到初始化请求');
      case 'server/discover':
        result = {
          'supportedVersions': _versions,
          'capabilities': _capabilities,
        };
      case 'ping':
        result = {};
      case 'tools/list':
        result = {
          'tools': [
            for (final tool in _quick.values) _publicSchema(tool, direct: true),
            for (final tool in _tools.values)
              if (!_taskOnlyTools.contains(tool.name)) _publicSchema(tool),
          ],
        };
        _publish('已请求工具列表，共 ${_quick.length + _tools.length} 个工具');
      case 'tools/call':
        final name = _string(params['name']);
        final args = _json(params['arguments']);
        if (params['arguments'] != null && params['arguments'] is! Map) {
          return _mcpError(id, -32602, 'Invalid arguments');
        }
        if (_server == null ||
            _token != token ||
            owner._accountScope != scope) {
          return _mcpError(id, -32000, 'Authorization changed');
        }
        Json receipt;
        final quick = _quick[name];
        if (quick != null && quick.validates(args)) {
          receipt = await _callQuick(name, args, token, scope);
        } else {
          final internal = name.startsWith('pipo_') ? name.substring(5) : '';
          final tool = _taskOnlyTools.contains(internal)
              ? null
              : _tools[internal];
          final source = _string(args.remove('source_user_text'));
          if (tool == null || !tool.validates(args)) {
            return _mcpError(id, -32602, 'Unknown tool or invalid arguments');
          }
          receipt = await _toolSession.call(
            internal,
            args,
            userText: source,
            valid: () =>
                _server != null &&
                _token == token &&
                owner._accountScope == scope,
          );
        }
        if (_server != null) {
          _publish(receipt['ok'] == false ? '未完成 · $name' : '已响应 · $name');
        }
        result = {
          'isError': receipt['ok'] == false,
          'content': [
            {'type': 'text', 'text': jsonEncode(receipt)},
          ],
        };
      default:
        return _mcpError(id, -32601, 'Method not found');
    }
    if (modern) {
      result['resultType'] = 'complete';
      result['_meta'] = {'io.modelcontextprotocol/serverInfo': _serverInfo};
    }
    return {'jsonrpc': '2.0', 'id': id, 'result': result};
  }

  Json _publicSchema(_Tool tool, {bool direct = false}) {
    final schema = tool.schema;
    final fields = _json(schema['parameters']);
    if (tool.name == 'taste_memory') {
      fields['properties'] = {
        ..._json(fields['properties']),
        'source_user_text': _text,
      };
    }
    return {
      'name': direct ? tool.name : 'pipo_${tool.name}',
      'description': tool.description,
      'inputSchema': fields,
      'annotations': {
        'readOnlyHint': [
          'pipo_now_playing',
          'search_tracks',
          'list_playlists',
          'get_playlist_tracks',
          'recent_history',
          'select_tracks',
        ].contains(tool.name),
      },
    };
  }

  Future<Json> _callQuick(
    String name,
    Json args,
    String token,
    String scope,
  ) async {
    final app = owner.app;
    final tools = _toolSession;
    bool valid() =>
        _server != null && _token == token && owner._accountScope == scope;
    switch (name) {
      case 'pipo_now_playing':
        return tools.call('playback_tool', {'operation': 'state'});
      case 'pipo_next':
        return tools.call('skip_current', {}, valid: valid);
      case 'pipo_search_and_play':
        final query = _string(args['query']);
        final artist = _string(args['artist']);
        if (query.isEmpty || query.length > 160 || artist.length > 160) {
          return _failed('请提供歌名。');
        }
        final request = artist.isEmpty ? query : '$query $artist';
        final songs = await tools.call('search_tracks', {
          'query': request,
          'exact_match': true,
        }, valid: valid);
        final track = tools.found.values
            .where(
              (track) =>
                  _normalized(track.title) == _normalized(query) &&
                  (artist.isEmpty ||
                      _normalized(track.artist).contains(_normalized(artist))),
            )
            .firstOrNull;
        if (track == null) {
          return songs['ok'] == false ? songs : _failed('没有找到匹配的歌曲。');
        }
        return tools.call('playback_tool', {
          'operation': app.current == null ? 'play' : 'insert',
          'track_key': track.key,
          'jump': true,
          'expected_revision': owner.tools.playerRevision,
          'operation_id': _newToken(),
        }, valid: valid);
    }
    return _failed('未知工具。');
  }
}

bool _sameSecret(String candidate, String token) {
  if (candidate.length != token.length) return false;
  var differences = 0;
  for (var index = 0; index < token.length; index++) {
    differences |= candidate.codeUnitAt(index) ^ token.codeUnitAt(index);
  }
  return differences == 0;
}

Json _mcpError(Object? id, int code, String message) => {
  'jsonrpc': '2.0',
  'id': id,
  'error': {'code': code, 'message': message},
};
