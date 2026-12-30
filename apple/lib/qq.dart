import 'dart:async';
import 'dart:convert';
import 'dart:io' as io;
import 'dart:math';
import 'dart:typed_data' show BytesBuilder;

import 'package:cookie_jar/cookie_jar.dart' show CookieJar;
import 'package:flutter/cupertino.dart' show CupertinoPageRoute;
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:http/http.dart' as http;
import 'package:http/io_client.dart';
import 'package:path/path.dart' as path;
import 'package:path_provider/path_provider.dart';
import 'package:uuid/uuid.dart';
import 'package:webview_flutter/webview_flutter.dart';

import 'core.dart';
import 'entry/qr_panel.dart';

part 'qq_scan.dart';
part 'qq_phone_login.dart';

/// Artist, playlist and audio requests use the same typed IDs as QqMusicProvider.
/// The provider handles user approval. Both entry points share the same account exchange.
abstract final class Qq {
  // Catalogue pages and recommendation lookups can reuse connections without
  // consuming the playback, authorization or lyric request slots.
  static final _catalogClient = IOClient(
    io.HttpClient()
      ..maxConnectionsPerHost = 3
      ..connectionTimeout = const Duration(seconds: 12),
  );
  // Share only the transport. Each quality request supplies its own session.
  static final _playbackClient = IOClient();
  static bool get _usePlaybackClient => io.Platform.isIOS && isPhoneDevice;
  static Future<List<Playlist>>? _directoryRequest;
  static (int, Json?)? _directoryOwner;

  static const _store = FlutterSecureStorage();
  // Existing Windows installations used the desktop project's storage key.
  static String get _key => defaultTargetPlatform == TargetPlatform.windows
      ? 'pipo.mac.qq.account'
      : 'pipo.qq.account';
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
  static bool matchesAccount(Object? id) =>
      _id.isNotEmpty && _id == id?.toString();
  static String get _encrypted => _session?['encryptUin'] ?? '';
  static bool get loginConfigured =>
      _AuthorizeState._hasQq || _AuthorizeState._hasWechat;

  static Future<bool> login(BuildContext context) async {
    Widget authorize(BuildContext context) => const _Authorize();
    // Keep the same edge swipe and reverse transition on both phones.
    final route = phoneLayout(context)
        ? CupertinoPageRoute<bool>(builder: authorize)
        : MaterialPageRoute<bool>(builder: authorize);
    return await Navigator.of(context).push<bool>(route) ?? false;
  }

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
    final owner = _owner;
    final profile = await _profile(session);
    _checkOwner(owner);
    return profile;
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
    final client = switch (method) {
      'GetPlaylistByUin' ||
      'CgiGetPlaylistFavInfo' ||
      'CgiGetDiss' ||
      'DoSearchForQQMusicMobile' => _catalogClient,
      'UrlGetVkey' when module == 'music.vkey.GetVkey' && _usePlaybackClient =>
        _playbackClient,
      _ => null,
    };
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
      final stream = await (client?.send(req) ?? req.send()).timeout(timeout);
      response = await http.Response.fromStream(stream).timeout(timeout);
    } on TimeoutException {
      abort.complete();
      rethrow;
    }
    if (response.statusCode != 200) throw StateError('暂时无法连接 QQ 音乐');
    final bytes = response.bodyBytes;
    if (bytes.length >= 32768) {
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
            if (isTrialAudio(s)) 'isTrial': true,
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

  static Future<ResolvedAudio> resolve(
    Track t, {
    bool allowTrial = false,
  }) async {
    if (_id.isEmpty) throw StateError('请先登录 QQ 音乐');
    final owner = _usePlaybackClient ? _owner : null;
    final mid = t.extra['mediaFileId'] ?? t.id;
    ResolvedAudio? preview;
    var matched = false;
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
      if (owner != null) _checkOwner(owner);
      final urls = (response['midurlinfo'] as List?) ?? [];
      final row = urls.where((r) => r['songmid'] == t.id).firstOrNull;
      if (row is! Json) continue;
      matched = true;
      final path = row['purl'];
      if (path is! String || path.trim().isEmpty) continue;
      final root =
          (response['sip'] as List?)?.whereType<String>().firstOrNull ??
          'https://dl.stream.qqmusic.qq.com/';
      final audio = (
        url: Uri.parse(root).replace(scheme: 'https').resolve(path).toString(),
        dolby: false,
        fileType: format.$2.substring(1),
        trial: isTrialAudio(row),
      );
      if (!audio.trial) return audio;
      if (allowTrial) preview ??= audio;
    }
    if (preview != null) return preview;
    if (matched) throw SongUnavailable('QQ 音乐未返回可播放链接');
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
        final more = {1, true}.contains(r['hasmore']);
        if (rows.isEmpty && more) throw StateError('QQ 收藏歌单未完整加载');
        add(rows, false);
        if (!more) break;
        offset += rows.length;
      }
    }
    return all.values.toList();
  }

  static Future<List<Track>> tracks(
    Playlist list, {
    bool firstPageOnly = false,
  }) async {
    final owner = _owner;
    if (!_dirs.containsKey(list.id)) await playlists();
    _checkOwner(owner);
    final songs = <Track>[];
    var expected = 0, offset = 0;
    while (true) {
      final response = await _call('music.srfDissInfo.DissInfo', 'CgiGetDiss', {
        'disstid': int.parse(list.id),
        'dirid': _dirs[list.id],
        'tag': true,
        'song_begin': offset,
        'song_num': firstPageOnly ? 24 : 100,
        'userinfo': true,
        'orderlist': true,
        'onlysonglist': false,
        if (list.favorite) 'enc_host_uin': _encrypted,
      });
      _checkOwner(owner);
      final rows = response['songlist'] as List;
      songs.addAll(_tracks(rows));
      if (firstPageOnly) return songs;
      offset += rows.length;
      final total = int.tryParse("${response['total_song_num']}");
      if (total != null) expected = max(expected, total);
      final more = {true, 1}.contains(response['hasmore']);
      if (rows.isEmpty) {
        if (more || offset < expected) throw IncompletePlaylist(songs);
        break;
      }
      if (!more && offset >= expected) break;
    }
    if (songs.length < offset) throw IncompletePlaylist(songs);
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
    bool remove, {
    bool Function()? canWrite,
  }) async {
    if (!list.owned || tracks.any((t) => t.extra['numericId'] == null)) {
      throw StateError('无法编辑歌单');
    }
    final owner = _owner;
    if (!_dirs.containsKey(list.id)) {
      final directory = await playlists();
      if (!directory.any((p) => p.key == list.key && p.owned)) {
        throw StateError('无法编辑歌单');
      }
    }
    _checkOwner(owner);
    if (canWrite?.call() == false) throw StateError('无法编辑歌单');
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
    _checkOwner(owner);
    if ((result['retcode'] ?? result['code'] ?? 0) != 0) {
      throw StateError('QQ 歌单写入失败');
    }
  }
}

enum _LoginMethod {
  scan('QQ 扫码'),
  wechat('微信扫码');

  const _LoginMethod(this.label);
  final String label;
}

class _Authorize extends StatefulWidget {
  const _Authorize();
  @override
  State<_Authorize> createState() => _AuthorizeState();
}

class _AuthorizeState extends State<_Authorize> with WidgetsBindingObserver {
  // The phone default is the public client identifier already used by the
  // native QQ Music QR flow. Desktop and tablet keep their explicit config.
  static const _configuredClient = String.fromEnvironment('PIPO_QQ_CLIENT_ID');
  static final qqClientId = isPhoneDevice && _configuredClient.isEmpty
      ? '100497308'
      : _configuredClient;
  static const wechatId = String.fromEnvironment('PIPO_WECHAT_APP_ID');
  static final _hasQq = RegExp(r'^[0-9]+$').hasMatch(qqClientId);
  static final _hasWechat = RegExp(r'^wx[0-9a-fA-F]{16}$').hasMatch(wechatId);
  static final _redirect = Uri.https('y.qq.com', '/portal/wx_redirect.html');
  late final _phone = isPhoneDevice;
  late final _phoneScan = _hasQq && _phone;
  late final _methods = [
    if (_hasQq) _LoginMethod.scan,
    if (_hasWechat) _LoginMethod.wechat,
  ];
  Widget? _webView;
  _QqScan? _scan;
  late _LoginMethod _method;
  bool busy = false;
  bool _saving = false, _closed = false;
  String? error;
  int generation = 0;
  Timer? _expiry;

  @override
  void initState() {
    super.initState();
    if (_phoneScan) WidgetsBinding.instance.addObserver(this);
    _open(_methods.first);
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    // Resume the existing scan. Foregrounding alone never authorizes a login.
    _scan?.setForeground(state == AppLifecycleState.resumed);
  }

  bool _isActive(int id) => mounted && !_closed && generation == id;

  bool _isCallback(Uri url) =>
      url.scheme == _redirect.scheme &&
      url.authority == _redirect.authority &&
      url.path == _redirect.path;

  void _open(_LoginMethod method) {
    _expiry?.cancel();
    _scan?.close();
    _scan = null;
    _webView = null;
    _method = method;
    final wx = method == _LoginMethod.wechat;
    error = null;
    final id = ++generation;
    final loginType = wx ? '2' : '1';
    final random = Random.secure();
    final state = base64Url.encode(
      List.generate(24, (_) => random.nextInt(256)),
    );
    if (method == _LoginMethod.scan && _phoneScan) {
      final scan = _scan = _QqScan(
        state,
        onChanged: () {
          if (_isActive(id)) setState(() {});
        },
        onAuthorized: (code) {
          if (!_isActive(id) || busy) return;
          setState(() => busy = true);
          unawaited(_finish(code, false, id));
        },
      );
      unawaited(scan.start(context));
      return;
    }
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
    bool active() => _isActive(id) && awaitingCallback;
    const loadError = '二维码加载失败，请检查网络后刷新';

    void fail(String message) {
      if (!active()) return;
      awaitingCallback = false;
      _expiry?.cancel();
      setState(() => error = message);
    }

    NavigationDecision receiveCallback(Uri url, {required bool topLevel}) {
      if (!active()) {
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
        if (topLevel) {
          fail('授权已失效，请刷新二维码后重试');
        }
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

    _expiry = Timer(const Duration(minutes: 3), () {
      fail('扫码已超时，请刷新二维码后重试');
    });
    if (defaultTargetPlatform == TargetPlatform.windows) {
      _webView = _WindowsAuthorization(
        key: ValueKey(id),
        uri: uri,
        redirect: _redirect,
        onCallback: (url) {
          if (!active()) return;
          if (url == null || !_isCallback(url)) {
            fail(loadError);
            return;
          }
          receiveCallback(url, topLevel: true);
          if (active()) fail(loadError);
        },
      );
      return;
    }

    final view = WebViewController();
    _webView = WebViewWidget(key: ValueKey(id), controller: view);
    final delegate = NavigationDelegate(
      onNavigationRequest: (nav) {
        final url = Uri.tryParse(nav.url);
        if (!active() || url == null || url.scheme != 'https') {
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
        fail(loadError);
      },
    );
    unawaited(_load(view, delegate, uri, active, () => fail(loadError)));
  }

  Future<void> _load(
    WebViewController view,
    NavigationDelegate delegate,
    Uri uri,
    bool Function() isActive,
    VoidCallback fail,
  ) async {
    try {
      await view.setNavigationDelegate(delegate);
      await view.setJavaScriptMode(JavaScriptMode.unrestricted);
      if (isActive()) await view.loadRequest(uri);
    } catch (_) {
      fail();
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
          : defaultTargetPlatform == TargetPlatform.windows
          ? '无法保存 QQ 音乐登录状态，请检查 Windows 凭据管理器后重试'
          : isPhoneDevice
          ? '无法在此设备保存 QQ 音乐登录状态，请重试'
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
    if (_phoneScan) WidgetsBinding.instance.removeObserver(this);
    _scan?.close();
    _expiry?.cancel();
    super.dispose();
  }

  Widget _methodPicker() {
    if (_methods.length == 1) {
      return Text(
        _method.label,
        style: const TextStyle(
          color: DesktopPalette.paper,
          fontWeight: FontWeight.w500,
        ),
      );
    }
    final buttons = SegmentedButton<_LoginMethod>(
      showSelectedIcon: !_phone,
      style: SegmentedButton.styleFrom(
        padding: _phone ? const EdgeInsets.symmetric(horizontal: 12) : null,
        foregroundColor: DesktopPalette.paper,
        backgroundColor: Colors.transparent,
        selectedForegroundColor: DesktopPalette.rail,
        selectedBackgroundColor: DesktopPalette.paper,
        disabledForegroundColor: DesktopPalette.muted,
        disabledBackgroundColor: DesktopPalette.rail,
        side: const BorderSide(color: DesktopPalette.line),
        shape: const StadiumBorder(),
      ),
      segments: [
        for (final method in _methods)
          ButtonSegment(value: method, label: Text(method.label)),
      ],
      selected: {_method},
      onSelectionChanged: busy || (_scan?.connecting ?? false)
          ? null
          : (selection) => setState(() => _open(selection.first)),
    );
    if (!_phone) return buttons;
    return SingleChildScrollView(
      scrollDirection: Axis.horizontal,
      padding: const EdgeInsets.symmetric(horizontal: 12),
      child: buttons,
    );
  }

  Widget _body(BuildContext context, BoxConstraints bounds) {
    final landscape = phoneLandscape(context);
    final split = landscape && bounds.maxWidth >= 460;
    final scan = _scan;
    if (scan != null) {
      final png = scan.image;
      // Keep the complete white margin in view above the home indicator.
      final side = split
          ? min(
              bounds.maxHeight - 34,
              (bounds.maxWidth - 72) / 2,
            ).clamp(168.0, 224.0)
          : 224.0;
      return SingleChildScrollView(
        padding: EdgeInsets.symmetric(
          horizontal: landscape ? 12 : 20,
          vertical: landscape ? 8 : 12,
        ),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            if (!split) ...[
              _methodPicker(),
              SizedBox(height: landscape ? 6 : 16),
            ],
            LoginQrPanel(
              sideHeader: split ? _methodPicker() : null,
              imageWidth: side,
              image: png == null
                  ? null
                  : ColoredBox(
                      color: Colors.white,
                      child: Padding(
                        padding: const EdgeInsets.all(12),
                        child: AspectRatio(
                          aspectRatio: 1,
                          child: Image(
                            image: png,
                            semanticLabel: 'QQ 音乐登录二维码',
                            fit: BoxFit.contain,
                            filterQuality: FilterQuality.none,
                          ),
                        ),
                      ),
                    ),
              status: busy ? '正在登录…' : error ?? scan.status,
              onRefresh: busy || scan.connecting
                  ? null
                  : () => setState(() => _open(_LoginMethod.scan)),
            ),
          ],
        ),
      );
    }
    final controls = Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        _methodPicker(),
        SizedBox(height: landscape ? 8 : 20),
        if (error != null)
          Text(
            error!,
            textAlign: TextAlign.center,
            style: const TextStyle(color: DesktopPalette.muted),
          ),
        if (busy)
          const LinearProgressIndicator(
            color: DesktopPalette.gold,
            backgroundColor: DesktopPalette.panel,
          ),
      ],
    );
    return Flex(
      direction: split ? Axis.horizontal : Axis.vertical,
      children: [
        if (_phone)
          ConstrainedBox(
            constraints: split
                ? BoxConstraints(maxWidth: bounds.maxWidth * .36)
                : BoxConstraints(maxHeight: bounds.maxHeight * .5),
            child: SingleChildScrollView(child: controls),
          )
        else
          controls,
        Expanded(
          child:
              defaultTargetPlatform == TargetPlatform.windows &&
                  (busy || error != null)
              ? const SizedBox.shrink()
              : _webView!,
        ),
      ],
    );
  }

  @override
  Widget build(BuildContext context) => PopScope<bool>(
    canPop: !_saving,
    onPopInvokedWithResult: (didPop, _) {
      if (didPop) {
        _closed = true;
        _scan?.close();
        _expiry?.cancel();
      }
    },
    child: Scaffold(
      backgroundColor: DesktopPalette.background,
      appBar: AppBar(
        toolbarHeight: phoneLandscape(context) ? 48 : null,
        centerTitle: phoneLayout(context) ? false : null,
        leading: phoneLayout(context)
            ? IconButton(
                tooltip: '返回',
                onPressed: _saving
                    ? null
                    : () => Navigator.of(context).maybePop(),
                icon: const Icon(Icons.arrow_back_rounded),
              )
            : null,
        backgroundColor: DesktopPalette.background,
        foregroundColor: DesktopPalette.paper,
        titleTextStyle: DesktopPalette.heading(23),
        title: const Text('QQ 音乐'),
        actions: [
          if (_scan == null)
            IconButton(
              tooltip: '刷新',
              onPressed: busy ? null : () => setState(() => _open(_method)),
              color: DesktopPalette.paper,
              disabledColor: DesktopPalette.muted,
              icon: const Icon(Icons.refresh_rounded),
            ),
        ],
      ),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 620),
            child: LayoutBuilder(builder: _body),
          ),
        ),
      ),
    ),
  );
}

// WebView2 owns a child HWND on Windows. The Flutter route still owns the
// authorization attempt, its timeout and the exact space below the controls.
class _WindowsAuthorization extends StatefulWidget {
  const _WindowsAuthorization({
    super.key,
    required this.uri,
    required this.redirect,
    required this.onCallback,
  });

  final Uri uri, redirect;
  final ValueChanged<Uri?> onCallback;

  @override
  State<_WindowsAuthorization> createState() => _WindowsAuthorizationState();
}

class _WindowsAuthorizationState extends State<_WindowsAuthorization> {
  static const _channel = MethodChannel('pipo/qq_webview');
  static int _nextId = 0;
  final int _id = ++_nextId;
  Rect? _bounds;
  bool _opening = false, _sent = false;

  Future<void> _place() async {
    if (!mounted || ModalRoute.of(context)?.isCurrent != true) return;
    final box = context.findRenderObject() as RenderBox?;
    if (box == null || !box.hasSize || box.size.isEmpty) return;
    final scale = View.of(context).devicePixelRatio;
    final bounds = box.localToGlobal(Offset.zero) * scale & (box.size * scale);
    if (bounds == _bounds) return;
    _bounds = bounds;
    try {
      if (_sent) {
        await _channel.invokeMethod<void>('resize', _placement());
        return;
      }
      if (_opening) return;
      _opening = true;
      final support = await getApplicationSupportDirectory();
      if (!mounted || ModalRoute.of(context)?.isCurrent != true) return;
      _sent = true;
      final url = await _channel.invokeMethod<String>('open', {
        ..._placement(),
        'url': widget.uri.toString(),
        'redirect': widget.redirect.toString(),
        'profile': path.join(support.path, 'qq_webview2'),
      });
      if (mounted) widget.onCallback(url == null ? null : Uri.tryParse(url));
    } on Exception {
      if (mounted) widget.onCallback(null);
    }
  }

  Map<String, int> _placement() => {
    'id': _id,
    'left': _bounds!.left.round(),
    'top': _bounds!.top.round(),
    'right': _bounds!.right.round(),
    'bottom': _bounds!.bottom.round(),
  };

  @override
  void dispose() {
    if (_sent) unawaited(_channel.invokeMethod<void>('close', {'id': _id}));
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final route = ModalRoute.of(context);
    MediaQuery.sizeOf(context);
    MediaQuery.devicePixelRatioOf(context);
    return AnimatedBuilder(
      animation: route?.animation ?? kAlwaysCompleteAnimation,
      builder: (context, _) => LayoutBuilder(
        builder: (context, constraints) {
          if (route?.animation?.isCompleted ?? true) {
            WidgetsBinding.instance.addPostFrameCallback((_) => _place());
          }
          return const SizedBox.expand();
        },
      ),
    );
  }
}
