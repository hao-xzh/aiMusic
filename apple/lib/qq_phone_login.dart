part of 'qq.dart';

enum _QqScanState { waiting, scanned, approved, expired, rejected }

// Shared by both phone targets. This is the QR flow used by the native
// app's QqHttpQrLogin. Each attempt owns its network client and an in-memory
// cookie jar. It never reads a browser's account or opens another application.
final class _QqPhoneLogin {
  _QqPhoneLogin(this._state, this._canSubmit);

  static const _app = '716027609';
  static const _jump = 'https://graph.qq.com/oauth2.0/login_jump';
  static final _check = Uri.https('ssl.ptlogin2.graph.qq.com', '/check_sig');
  static final _authorize = Uri.https('graph.qq.com', '/oauth2.0/authorize');
  static final _callback = RegExp(
    r"""ptuiCB\(\s*'(\d+)'\s*,\s*'[^'\\\r\n]*'\s*,\s*'([^'\\\r\n"]*)'\s*[,)]""",
  );
  static const _png = [137, 80, 78, 71, 13, 10, 26, 10];
  static const _timeout = Duration(seconds: 15);
  static String get _clientId => _AuthorizeState.qqClientId;

  final String _state;
  final bool Function() _canSubmit;
  final _cookies = CookieJar();
  io.HttpClient _http = _newClient();
  static io.HttpClient _newClient() => io.HttpClient()
    ..connectionTimeout = _timeout
    ..maxConnectionsPerHost = 1;

  bool _closed = false;
  bool _sentApproval = false;
  bool _confirmed = false;
  String? _qr;
  Uri? _approval;

  // A foreground transition can leave an idle socket unusable. Replace only
  // the transport between requests, keeping this scan's cookie jar and state.
  void reconnect() {
    if (_closed) return;
    _http.close(force: true);
    _http = _newClient();
  }

  bool get canReconnect => !_closed && !_sentApproval;
  bool get needsConfirmation => _approval != null;

  void close() {
    if (_closed) return;
    _closed = true;
    _http.close(force: true);
    _qr = null;
    _approval = null;
    unawaited(_cookies.deleteAll());
  }

  // Only the project's fixed HTTPS endpoints receive requests. The two
  // redirects are validated as data and never followed by the HTTP stack.
  Future<({Uint8List bytes, String? location})> _request(
    Uri uri, {
    Map<String, String>? form,
    bool allowRedirect = false,
  }) async {
    if (_closed) throw const FormatException();
    final client = _http;
    void checkActive() {
      if (_closed || !identical(client, _http)) throw const FormatException();
    }

    Future<({Uint8List bytes, String? location})> send() async {
      final request = await client.openUrl(form == null ? 'GET' : 'POST', uri);
      checkActive();
      request.followRedirects = false;
      request.cookies.addAll(await _cookies.loadForRequest(uri));
      checkActive();
      // Until this point no one-time request has left the device. After it
      // has, a transport failure is ambiguous and must not trigger a replay.
      if (allowRedirect) {
        if (!_canSubmit()) {
          // The lifecycle can change while establishing TLS. Drop the unsent
          // request and use a fresh connection on the next foreground poll.
          request.done.ignore();
          request.abort();
          throw const io.HttpException('QQ login suspended');
        }
        _sentApproval = true;
      }
      if (form == null) {
        request.headers.set(
          io.HttpHeaders.refererHeader,
          'https://xui.ptlogin2.qq.com/',
        );
      } else {
        request.headers.contentType = io.ContentType(
          'application',
          'x-www-form-urlencoded',
          charset: 'utf-8',
        );
        request.add(utf8.encode(Uri(queryParameters: form).query));
      }
      final response = await request.close();
      checkActive();
      if (response.statusCode < 200 ||
          response.statusCode >= (allowRedirect ? 400 : 300)) {
        throw const FormatException();
      }
      final bytes = BytesBuilder(copy: false);
      if (allowRedirect) {
        // Both approval steps use only response headers. A truncated HTML
        // redirect body on app suspension must not discard a valid response.
        await response.listen(null).cancel();
      } else {
        await for (final chunk in response) {
          checkActive();
          if (bytes.length + chunk.length > 512 * 1024) {
            throw const FormatException();
          }
          bytes.add(chunk);
        }
      }
      checkActive();
      final cookies = <io.Cookie>[];
      for (final line
          in response.headers[io.HttpHeaders.setCookieHeader] ??
              const <String>[]) {
        try {
          final cookie = io.Cookie.fromSetCookieValue(line);
          final domain = cookie.domain?.toLowerCase().replaceFirst(
            RegExp(r'^\.'),
            '',
          );
          if (domain != null &&
              (!(domain == 'qq.com' || domain.endsWith('.qq.com')) ||
                  !(uri.host == domain || uri.host.endsWith('.$domain')))) {
            continue;
          }
          cookies.add(cookie);
        } on FormatException {
          // A malformed, unrelated cookie cannot authorize this attempt.
        }
      }
      await _cookies.saveFromResponse(uri, cookies);
      checkActive();
      return (
        bytes: bytes.takeBytes(),
        location: response.headers.value(io.HttpHeaders.locationHeader),
      );
    }

    return send().timeout(
      _timeout,
      onTimeout: () {
        client.close(force: true);
        if (!_closed && identical(client, _http)) _http = _newClient();
        throw TimeoutException('QQ');
      },
    );
  }

  Future<String> _value(Uri uri, String name) async {
    final matches =
        (await _cookies.loadForRequest(uri))
            .where((cookie) => cookie.name == name && cookie.value.isNotEmpty)
            .toList()
          ..sort(
            (a, b) => (b.path?.length ?? 0).compareTo(a.path?.length ?? 0),
          );
    if (_closed || matches.isEmpty) throw const FormatException();
    return matches.first.value;
  }

  static String _required(Uri uri, String key) {
    final values = uri.queryParametersAll[key];
    if (values == null || values.length != 1 || values.single.trim().isEmpty) {
      throw const FormatException();
    }
    return values.single;
  }

  static Uri _validate(String? value, Uri expected) {
    final uri = value == null ? null : Uri.tryParse(value);
    if (uri == null ||
        uri.scheme != expected.scheme ||
        uri.authority != expected.authority ||
        uri.path != expected.path ||
        uri.hasFragment) {
      throw const FormatException();
    }
    return uri;
  }

  static String _requestTag(String value, [int seed = 0]) {
    var tag = seed;
    for (final unit in value.codeUnits) {
      tag = (tag * 33 + unit) & 0x7fffffff;
    }
    return tag.toString();
  }

  Future<Uint8List> create() async {
    final uri = Uri.https('ssl.ptlogin2.qq.com', '/ptqrshow', {
      'appid': _app,
      'e': '2',
      'l': 'M',
      's': '3',
      'd': '72',
      'v': '4',
      't': Random.secure().nextDouble().toString(),
      'daid': '383',
      'pt_3rd_aid': _clientId,
    });
    final result = await _request(uri);
    if (result.bytes.length < 24 ||
        !listEquals(result.bytes.sublist(0, _png.length), _png)) {
      throw const FormatException();
    }
    final header = ByteData.sublistView(result.bytes);
    final width = header.getUint32(16);
    if (width == 0 || width > 2048 || width != header.getUint32(20)) {
      throw const FormatException();
    }
    _qr = await _value(uri, 'qrsig');
    return result.bytes;
  }

  Future<_QqScanState> poll() async {
    final qr = _qr;
    if (qr == null || _approval != null) throw const FormatException();
    final now = DateTime.now().millisecondsSinceEpoch;
    final uri = Uri.https('ssl.ptlogin2.qq.com', '/ptqrlogin', {
      'u1': _jump,
      'ptqrtoken': _requestTag(qr),
      'ptredirect': '0',
      'h': '1',
      't': '1',
      'g': '1',
      'from_ui': '1',
      'ptlang': '2052',
      'action': '0-0-$now',
      'js_ver': '20102616',
      'js_type': '1',
      'pt_uistyle': '40',
      'aid': _app,
      'daid': '383',
      'pt_3rd_aid': _clientId,
      'has_onekey': '1',
    });
    final response = await _request(uri);
    // Optional display fields can contain legacy-encoded names. Only the
    // matched callback participates in login and it must decode strictly.
    final result = _callback.firstMatch(latin1.decode(response.bytes));
    switch (result?.group(1)) {
      case '66':
        return _QqScanState.waiting;
      case '67':
        return _QqScanState.scanned;
      case '65':
        return _QqScanState.expired;
      case '68':
        return _QqScanState.rejected;
      case '0':
        final raw = result!.group(2)!;
        _approval = _validate(utf8.decode(latin1.encode(raw)), _check);
        _qr = null;
        return _QqScanState.approved;
      default:
        throw const FormatException();
    }
  }

  // Split the two one-time steps so QQ can return to Pipo between them.
  Future<void> confirmScan() async {
    final approved = _approval;
    if (approved == null || !canReconnect) throw const FormatException();
    final check = _check.replace(
      queryParameters: {
        'uin': _required(approved, 'uin'),
        'pttype': '1',
        'service': 'ptqrlogin',
        'nodirect': '0',
        'ptsigx': _required(approved, 'ptsigx'),
        's_url': _jump,
        'ptlang': '2052',
        'ptredirect': '100',
        'aid': _app,
        'daid': '383',
        'j_later': '0',
        'low_login_hour': '0',
        'regmaster': '0',
        'pt_login_type': '3',
        'pt_aid': '0',
        'pt_aaid': '16',
        'pt_3rd_aid': _clientId,
      },
    );
    await _request(check, allowRedirect: true);
    _approval = null;
    _sentApproval = false;
    _confirmed = true;
  }

  Future<String> authorizationCode() async {
    if (!_confirmed || !canReconnect) throw const FormatException();
    final redirect = _AuthorizeState._redirect;
    final token = _requestTag(await _value(_check, 'p_skey'), 5381);
    final now = DateTime.now().millisecondsSinceEpoch;
    final response = await _request(
      _authorize,
      allowRedirect: true,
      form: {
        'response_type': 'code',
        'client_id': _clientId,
        'redirect_uri': '$redirect?login_type=1&surl=https://y.qq.com/',
        'scope': 'get_user_info,get_app_friends',
        'state': _state,
        'switch': '',
        'from_ptlogin': '1',
        'src': '1',
        'update_auth': '1',
        'openapi': '1010_1030',
        'g_tk': token,
        'auth_time': (now ~/ 1000 * 1000).toString(),
        'ui': const Uuid().v4(),
      },
    );
    final callback = _validate(response.location, redirect);
    if (_required(callback, 'state') != _state ||
        _required(callback, 'login_type') != '1' ||
        callback.queryParametersAll.containsKey('error')) {
      throw const FormatException();
    }
    return _required(callback, 'code');
  }
}
