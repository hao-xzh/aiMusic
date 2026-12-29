import 'dart:async';
import 'dart:convert';
import 'dart:io' show HttpClient;
import 'dart:math';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:http/http.dart' as http;
import 'package:http/io_client.dart';
import 'package:webview_flutter/webview_flutter.dart';

import 'core.dart';

/// Artist, playlist and audio requests use the same typed IDs as QqMusicProvider.
/// Only the provider's authorization page handles sign-in.
abstract final class Qq {
  // Keep pagination separate from authorization, playback and lyric requests.
  static final _catalogClient = IOClient(
    HttpClient()
      ..maxConnectionsPerHost = 3
      ..connectionTimeout = const Duration(seconds: 12),
  );
  static Future<List<Playlist>>? _directoryRequest;
  static (int, Json?)? _directoryOwner;

  static const _store = FlutterSecureStorage();
  static const _key = 'pipo.qq.account';
  static const _debugStorage = MethodChannel('app.pipo.flutter/qq.debug');
  static bool get _localMac =>
      defaultTargetPlatform == TargetPlatform.macOS &&
      (!kReleaseMode || const bool.fromEnvironment('PIPO_LOCAL_RELEASE'));
  static bool _needsLogin = false;
  static bool get needsLogin => _localMac && _needsLogin;
  static Future<String?>? _reading;
  static int _generation = 0;
  static Json? _session;
  static Json? _verifiedProfile;
  static final _dirs = <String, int>{'0': 201};
  static String get _id => _session?['id'] ?? '';
  static String get _encrypted => _session?['encryptUin'] ?? '';
  static bool get loginConfigured =>
      _AuthorizeState._hasQq || _AuthorizeState._hasWechat;

  static Future<bool> login(BuildContext context) async =>
      await Navigator.of(
        context,
      ).push<bool>(MaterialPageRoute(builder: (_) => const _Authorize())) ??
      false;

  static Future<void> logout() async {
    ++_generation;
    _reading = null;
    if (_localMac) {
      await _debugStorage.invokeMethod<void>('delete');
    } else {
      await _store.delete(key: _key);
    }
    _needsLogin = false;
    _session = null;
    _verifiedProfile = null;
    _dirs
      ..clear()
      ..['0'] = 201;
  }

  static Future<String?> _readAccount(int generation) async {
    if (!_localMac) return _store.read(key: _key);
    try {
      return await _debugStorage.invokeMethod<String>('read');
    } on PlatformException {
      // Keep the same library owner and cached playlists on a protected
      // legacy item. The settings page can reconnect via the normal QR flow.
      if (generation == _generation) _needsLogin = true;
      throw StateError('请重新登录 QQ 音乐');
    }
  }

  static Future<Json?> account() async {
    var session = _session;
    if (session == null) {
      if (needsLogin) throw StateError('请重新登录 QQ 音乐');
      final generation = _generation;
      final request = _reading ??= _readAccount(generation);
      String? saved;
      try {
        saved = await request;
      } finally {
        if (identical(request, _reading)) _reading = null;
      }
      if (generation != _generation) throw StateError('登录状态已更改');
      session = _session ?? (saved == null ? null : jsonDecode(saved) as Json);
      if (session == null) return null;
      _session = session;
    }
    final verified = _verifiedProfile;
    _verifiedProfile = null;
    if (verified != null) return verified;
    return _profile(session);
  }

  static Future<Json> _profile(Json auth) async {
    final profile = await _call(
      'music.UserInfo.userInfoServer',
      'GetLoginUserInfo',
      {},
      auth: auth,
    );
    final info = profile['info'] ?? profile;
    return {
      'id': auth['id'],
      'nickname': info['nick'] ?? info['nickname'] ?? auth['id'],
      'avatarUrl': info['headpic'] ?? info['avatarUrl'],
    };
  }

  static Future<Json> _exchange(String code, bool wechat) async {
    final data = await _call(
      wechat ? 'music.login.LoginServer' : 'QQConnectLogin.LoginServer',
      wechat ? 'Login' : 'QQLogin',
      {'code': code, if (wechat) 'strAppid': _AuthorizeState.wechatId},
      type: wechat ? 1 : 2,
    );
    final stringId = data['str_musicid']?.toString().trim() ?? '';
    final id = stringId.isEmpty ? (data['musicid'] ?? '').toString() : stringId;
    if (id.isEmpty ||
        data['musickey'] is! String ||
        (data['musickey'] as String).isEmpty) {
      throw StateError('QQ 音乐登录失败');
    }
    return {
      'id': id,
      'key': data['musickey'],
      'type': data['loginType'] ?? (wechat ? 1 : 2),
      'encryptUin': data['encryptUin'],
    };
  }

  static Future<void> _saveAccount(Json auth, Json profile) async {
    ++_generation;
    _reading = null;
    if (_localMac) {
      await _debugStorage.invokeMethod<void>('write', jsonEncode(auth));
    } else {
      await _store.write(key: _key, value: jsonEncode(auth));
    }
    _needsLogin = false;
    if (_id != auth['id']) {
      _dirs
        ..clear()
        ..['0'] = 201;
    }
    _session = auth;
    _verifiedProfile = profile;
  }

  static Future<Json> _call(
    String module,
    String method,
    Json param, {
    Json? auth,
    int? type,
  }) async {
    final account = type == null ? (auth ?? _session) : null;
    final catalog =
        defaultTargetPlatform == TargetPlatform.macOS &&
        const {
          'GetPlaylistByUin',
          'CgiGetPlaylistFavInfo',
          'CgiGetDiss',
        }.contains(method);
    final abort = Completer<void>();
    final req =
        http.AbortableRequest(
            'POST',
            Uri.https('u.y.qq.com', '/cgi-bin/musicu.fcg'),
            abortTrigger: abort.future,
          )
          ..followRedirects = false
          ..headers.addAll({
            'Content-Type': 'application/json; charset=utf-8',
            'Accept': 'application/json',
          })
          ..body = jsonEncode({
            'comm': {
              'ct': 24,
              'format': 'json',
              'charset': 'utf-8',
              'tmeLoginType': ?type,
              if (account != null) ...{
                'qq': account['id'],
                'authst': account['key'],
                'tmeLoginType': account['type'],
              },
            },
            'req_0': {'module': module, 'method': method, 'param': param},
          });
    const timeout = Duration(seconds: 12);
    final http.Response response;
    try {
      final stream = await (catalog ? _catalogClient.send(req) : req.send())
          .timeout(timeout);
      response = await http.Response.fromStream(stream).timeout(timeout);
    } on TimeoutException {
      abort.complete();
      rethrow;
    }
    if (response.statusCode != 200) throw StateError('暂时无法连接 QQ 音乐');
    final bytes = response.bodyBytes;
    if (defaultTargetPlatform == TargetPlatform.macOS &&
        bytes.length >= 32768) {
      return compute(_decodeResponse, bytes);
    }
    return _decodeResponse(bytes);
  }

  static Json _decodeResponse(Uint8List bytes) {
    final body = jsonDecode(utf8.decode(bytes));
    if (body['code'] != 0 || body['req_0']?['code'] != 0) {
      throw StateError('QQ 音乐请求失败，请重新登录后再试');
    }
    return body['req_0']['data'] as Json;
  }

  static List<Track> _tracks(List songs) => [
    for (final s in songs.whereType<Json>())
      if (s['mid'] != null && s['name'] != null)
        Track(
          provider: 'qq',
          id: s['mid'],
          title: s['name'],
          artist: ((s['singer'] as List?) ?? [])
              .map((a) => a['name'])
              .join(', '),
          album: s['album']?['name'] ?? '',
          durationMs: ((s['interval'] ?? 0) as num).toInt() * 1000,
          cover: s['album']?['mid'] == null
              ? ''
              : 'https://y.gtimg.cn/music/photo_new/T002R300x300M000${s['album']['mid']}.jpg',
          extra: {
            'numericId': s['id'],
            'songType': s['type'] ?? 0,
            'mediaFileId': s['file']?['media_mid'],
          },
        ),
  ];
  static Future<List<Track>> search(String query, int offset) async {
    final result = await _call(
      'music.search.SearchCgiService',
      'DoSearchForQQMusicMobile',
      {
        'searchid': DateTime.now().microsecondsSinceEpoch.toString(),
        'query': query,
        'search_type': 0,
        'num_per_page': 50,
        'page_num': offset ~/ 50 + 1,
        'highlight': true,
        'grp': true,
        'selectors': {},
        'vec_selectors': [],
      },
    );
    return _tracks(result['body']['item_song']);
  }

  static Future<String> resolve(Track t) async {
    if (_id.isEmpty) throw StateError('请先登录 QQ 音乐');
    final mid = t.extra['mediaFileId'] ?? t.id;
    for (final format in [
      ('F000', '.flac'),
      ('M800', '.mp3'),
      ('M500', '.mp3'),
      ('C400', '.m4a'),
    ]) {
      final response = await _call('music.vkey.GetVkey', 'UrlGetVkey', {
        'filename': ['${format.$1}${t.id}$mid${format.$2}'],
        'guid': DateTime.now().microsecondsSinceEpoch.toString(),
        'songmid': [t.id],
        'songtype': [t.extra['songType'] ?? 0],
        'uin': _id,
        'ctx': 0,
      });
      final urls = (response['midurlinfo'] as List?) ?? [];
      final path = urls.where((r) => r['songmid'] == t.id).firstOrNull?['purl'];
      if (path is! String || path.isEmpty) continue;
      final root =
          (response['sip'] as List?)?.whereType<String>().firstOrNull ??
          'https://dl.stream.qqmusic.qq.com/';
      return Uri.parse(root).replace(scheme: 'https').resolve(path).toString();
    }
    throw StateError('QQ 音乐未返回可播放链接');
  }

  static Future<Json> lyrics(Track t) async {
    final r = await _call(
      'music.musichallSong.PlayLyricInfo',
      'GetPlayLyricInfo',
      {'songID': t.extra['numericId'], 'songMID': t.id, 'trans': 1, 'qrc': 0},
    );
    String decode(String key) {
      final data = r[key];
      if (data is! String) return '';
      try {
        return utf8.decode(base64Decode(data));
      } on FormatException {
        return data;
      }
    }

    return {'lrc': decode('lyric'), 'tlyric': decode('trans')};
  }

  static (int, Json?) get _owner => (_generation, _session);

  static void _checkOwner((int, Json?) owner) {
    if (owner != _owner) throw StateError('登录状态已更改');
  }

  static Future<List<Playlist>> playlists() {
    final owner = _owner;
    final pending = _directoryRequest;
    if (pending != null && _directoryOwner == owner) return pending;
    _directoryOwner = owner;
    final request = _loadDirectory(owner);
    _directoryRequest = request;
    return request.whenComplete(() {
      if (identical(request, _directoryRequest)) {
        _directoryRequest = null;
        _directoryOwner = null;
      }
    });
  }

  static Future<List<Playlist>> _loadDirectory((int, Json?) owner) async {
    final own = await _call(
      'music.musicasset.PlaylistBaseRead',
      'GetPlaylistByUin',
      {'uin': _id},
    );
    _checkOwner(owner);
    final all = <String, Playlist>{
      '0': const Playlist(
        id: '0',
        name: '我喜欢的音乐',
        provider: 'qq',
        owned: true,
        favorite: true,
      ),
    };
    void add(List rows, bool editable) {
      for (final r in rows) {
        final dir = int.tryParse('${r['dirId'] ?? r['dirid']}');
        final id = editable && dir == 201
            ? '0'
            : (r['tid'] ?? r['dissid'] ?? r['id'] ?? '').toString();
        if (dir == null || id.isEmpty || (!editable && all.containsKey(id))) {
          continue;
        }
        _dirs[id] = dir;
        // Created and collected playlists use different artwork fields.
        final art =
            [
                  r['bigpicUrl'],
                  r['picurl'],
                  r['picUrl'],
                  r['albumPicUrl'],
                  r['cover'],
                  r['logo'],
                ]
                .whereType<String>()
                .map((s) => s.trim())
                .firstWhere(
                  (s) =>
                      s.startsWith('https://') ||
                      s.startsWith('http://') ||
                      s.startsWith('//'),
                  orElse: () => '',
                );
        all[id] = Playlist(
          id: id,
          provider: 'qq',
          name: r['title'] ?? r['dissname'] ?? r['name'] ?? r['dirName'] ?? '',
          count:
              int.tryParse(
                '${r['songnum'] ?? r['songNum'] ?? r['song_cnt']}',
              ) ??
              0,
          cover: art.startsWith('//') ? 'https:$art' : art,
          owned: editable,
          favorite: editable && dir == 201,
        );
      }
    }

    add(own['v_playlist'], true);
    if (_encrypted.isNotEmpty) {
      var offset = 0;
      while (true) {
        final r = await _call(
          'music.musicasset.PlaylistFavRead',
          'CgiGetPlaylistFavInfo',
          {'uin': _encrypted, 'offset': offset, 'size': 100},
        );
        _checkOwner(owner);
        final rows = r['v_list'] as List;
        add(rows, false);
        if (rows.isEmpty || !{1, true}.contains(r['hasmore'])) break;
        offset += rows.length;
      }
    }
    return all.values.toList();
  }

  static Future<List<Track>> tracks(Playlist list) async {
    final owner = _owner;
    if (!_dirs.containsKey(list.id)) await playlists();
    _checkOwner(owner);
    final songs = <Track>[];
    var offset = 0;
    while (true) {
      final response = await _call('music.srfDissInfo.DissInfo', 'CgiGetDiss', {
        'disstid': int.parse(list.id),
        'dirid': _dirs[list.id],
        'tag': true,
        'song_begin': offset,
        'song_num': 100,
        'userinfo': true,
        'orderlist': true,
        'onlysonglist': false,
        if (list.favorite) 'enc_host_uin': _encrypted,
      });
      _checkOwner(owner);
      final rows = response['songlist'] as List;
      songs.addAll(_tracks(rows));
      offset += rows.length;
      if (rows.isEmpty ||
          (!{true, 1}.contains(response['hasmore']) &&
              offset >= (response['total_song_num'] ?? 0))) {
        break;
      }
    }
    return songs;
  }

  static Future<Playlist> create(String name) async {
    final owner = _owner;
    final r = await _call('music.musicasset.PlaylistBaseWrite', 'AddPlaylist', {
      'dirName': name,
    });
    _checkOwner(owner);
    final id = r['result']['tid'].toString();
    _dirs[id] = int.parse(r['result']['dirId'].toString());
    return Playlist(id: id, name: name, provider: 'qq', owned: true);
  }

  static Future<void> modify(
    Playlist list,
    List<Track> tracks,
    bool remove,
  ) async {
    if (!list.owned || tracks.any((t) => t.extra['numericId'] == null)) {
      throw StateError('无法编辑歌单');
    }
    final owner = _owner;
    if (!_dirs.containsKey(list.id)) await playlists();
    _checkOwner(owner);
    final result = await _call(
      'music.musicasset.PlaylistDetailWrite',
      remove ? 'DelSonglist' : 'AddSonglist',
      {
        'dirId': _dirs[list.id],
        'tid': int.parse(list.id),
        'bFmtUtf8': true,
        'v_songInfo': [
          for (final t in tracks)
            {
              'songId': t.extra['numericId'],
              'songType': t.extra['songType'] ?? 0,
            },
        ],
      },
    );
    if ((result['retcode'] ?? result['code'] ?? 0) != 0) {
      throw StateError('QQ 歌单写入失败');
    }
  }
}

class _Authorize extends StatefulWidget {
  const _Authorize();
  @override
  State<_Authorize> createState() => _AuthorizeState();
}

class _AuthorizeState extends State<_Authorize> {
  static const qqClientId = String.fromEnvironment('PIPO_QQ_CLIENT_ID');
  static const wechatId = String.fromEnvironment('PIPO_WECHAT_APP_ID');
  static final _hasQq = RegExp(r'^[0-9]+$').hasMatch(qqClientId);
  static final _hasWechat = RegExp(r'^wx[0-9a-fA-F]{16}$').hasMatch(wechatId);
  static final _redirect = Uri.https('y.qq.com', '/portal/wx_redirect.html');
  late WebViewController controller;
  bool wechat = false, busy = false;
  bool _saving = false, _closed = false;
  String? error;
  int generation = 0;
  Timer? _expiry;

  @override
  void initState() {
    super.initState();
    _open(!_hasQq && _hasWechat);
  }

  bool _isActive(int id) => mounted && !_closed && generation == id;

  bool _isCallback(Uri url) =>
      url.scheme == _redirect.scheme &&
      url.authority == _redirect.authority &&
      url.path == _redirect.path;

  void _open(bool wx) {
    _expiry?.cancel();
    wechat = wx;
    error = null;
    final id = ++generation;
    final loginType = wx ? '2' : '1';
    final random = Random.secure();
    final state = base64Url.encode(
      List.generate(24, (_) => random.nextInt(256)),
    );
    final uri = Uri.https(
      wx ? 'open.weixin.qq.com' : 'graph.qq.com',
      wx ? '/connect/qrconnect' : '/oauth2.0/authorize',
      {
        if (wx) 'appid': wechatId,
        if (!wx) 'client_id': qqClientId,
        'response_type': 'code',
        'scope': wx ? 'snsapi_login' : 'get_user_info',
        'state': state,
        'redirect_uri':
            '$_redirect?login_type=$loginType&surl=https://y.qq.com/',
      },
    );
    var awaitingCallback = true;

    void fail(String message) {
      if (!_isActive(id) || !awaitingCallback) return;
      awaitingCallback = false;
      _expiry?.cancel();
      setState(() => error = message);
    }

    NavigationDecision receiveCallback(Uri url, {required bool topLevel}) {
      if (!_isActive(id) || !awaitingCallback) {
        return NavigationDecision.prevent;
      }
      Map<String, List<String>> parameters;
      try {
        parameters = url.queryParametersAll;
      } on FormatException {
        return NavigationDecision.prevent;
      }
      String? parameter(String key) {
        final values = parameters[key];
        return values?.length == 1 ? values!.single : null;
      }

      final code = parameter('code');
      final denied =
          !parameters.containsKey('code') &&
          parameter('error')?.isNotEmpty == true;
      if (url.hasFragment ||
          parameter('state') != state ||
          parameter('login_type') != loginType ||
          (!denied &&
              (code == null ||
                  code.isEmpty ||
                  parameters.containsKey('error')))) {
        if (topLevel) fail('授权已失效，请刷新二维码后重试');
        return NavigationDecision.prevent;
      }
      // WebKit forwards popup requests to the main WebView. An iframe itself
      // cannot complete authorization, even when it has a matching URL.
      if (!topLevel) return NavigationDecision.navigate;
      if (denied) {
        fail('授权未完成，请刷新二维码后重试');
        return NavigationDecision.prevent;
      }
      awaitingCallback = false;
      _expiry?.cancel();
      setState(() {
        busy = true;
        error = null;
      });
      unawaited(Future<void>(() => _finish(code!, wx, id)));
      return NavigationDecision.prevent;
    }

    controller = WebViewController();
    final delegate = NavigationDelegate(
      onNavigationRequest: (nav) {
        final url = Uri.tryParse(nav.url);
        if (!_isActive(id) || url == null || url.scheme != 'https') {
          return NavigationDecision.prevent;
        }
        if (!_isCallback(url)) return NavigationDecision.navigate;
        return receiveCallback(url, topLevel: nav.isMainFrame);
      },
      onUrlChange: (change) {
        final url = Uri.tryParse(change.url ?? '');
        if (url != null && _isCallback(url)) {
          receiveCallback(url, topLevel: true);
        }
      },
      onWebResourceError: (e) {
        // WebKit reports canceled requests and policy changes as load errors.
        if (e.isForMainFrame != true ||
            e.errorCode == -999 ||
            e.errorCode == 102) {
          return;
        }
        fail('二维码加载失败，请检查网络后刷新');
      },
    );
    _expiry = Timer(const Duration(minutes: 3), () {
      fail('扫码已超时，请刷新二维码后重试');
    });
    unawaited(
      _load(
        controller,
        delegate,
        uri,
        () => _isActive(id) && awaitingCallback,
        fail,
      ),
    );
  }

  Future<void> _load(
    WebViewController view,
    NavigationDelegate delegate,
    Uri uri,
    bool Function() isActive,
    void Function(String) fail,
  ) async {
    try {
      await view.setNavigationDelegate(delegate);
      await view.setJavaScriptMode(JavaScriptMode.unrestricted);
      if (isActive()) await view.loadRequest(uri);
    } catch (_) {
      fail('二维码加载失败，请检查网络后刷新');
    }
  }

  Future<void> _finish(String code, bool wx, int id) async {
    if (!_isActive(id)) return;
    final navigator = Navigator.of(context);
    var message = 'QQ 音乐授权失败，请刷新二维码后重试';
    try {
      final auth = await Qq._exchange(code, wx);
      if (!_isActive(id)) return;
      message = '无法验证 QQ 音乐账号，请检查网络后重试';
      final profile = await Qq._profile(auth);
      if (!_isActive(id)) return;
      message = Qq._localMac
          ? '无法在这台 Mac 上安全保存登录状态，请重试'
          : '无法保存 QQ 音乐登录状态，请检查系统钥匙串后重试';
      setState(() => _saving = true);
      await WidgetsBinding.instance.endOfFrame;
      if (!_isActive(id)) return;
      await Qq._saveAccount(auth, profile);
      if (_isActive(id)) navigator.pop(true);
      return;
    } on TimeoutException {
      message = '登录超时，请刷新二维码后重试';
    } catch (_) {
      // Only the fixed text for the failed stage is shown.
    }
    if (_isActive(id)) {
      setState(() {
        _saving = false;
        busy = false;
        error = message;
      });
    }
  }

  @override
  void dispose() {
    _expiry?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => PopScope<bool>(
    canPop: !_saving,
    onPopInvokedWithResult: (didPop, _) {
      if (didPop) {
        _closed = true;
        _expiry?.cancel();
      }
    },
    child: Scaffold(
      appBar: AppBar(
        title: const Text('QQ 音乐'),
        actions: [
          IconButton(
            onPressed: busy ? null : () => setState(() => _open(wechat)),
            icon: const Icon(Icons.refresh),
          ),
        ],
      ),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 620),
            child: Column(
              children: [
                if (_hasQq && _hasWechat)
                  SegmentedButton<bool>(
                    segments: const [
                      ButtonSegment(value: false, label: Text('QQ 扫码')),
                      ButtonSegment(value: true, label: Text('微信扫码')),
                    ],
                    selected: {wechat},
                    onSelectionChanged: busy
                        ? null
                        : (s) => setState(() => _open(s.first)),
                  )
                else
                  Text(_hasWechat ? '微信扫码' : 'QQ 扫码'),
                const SizedBox(height: 20),
                if (error != null)
                  Text(error!, style: const TextStyle(color: muted)),
                if (busy) const LinearProgressIndicator(),
                Expanded(
                  child: WebViewWidget(
                    key: ValueKey(generation),
                    controller: controller,
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    ),
  );
}
