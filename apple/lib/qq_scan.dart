part of 'qq.dart';

// One scan owns one provider session. The image does not live in a WebView
// that can navigate or regenerate its contents when QQ comes to the front.
class _QqScan {
  _QqScan(String state, {required this.onChanged, required this.onAuthorized}) {
    _login = _QqPhoneLogin(state, () => _foreground && !_reconnect && !_closed);
  }

  static const _expired = '二维码已过期，请刷新';
  static const _lifetime = Duration(minutes: 3);
  late final _QqPhoneLogin _login;
  DateTime? _deadline;
  final VoidCallback onChanged;
  final ValueChanged<String> onAuthorized;
  MemoryImage? image;
  String? _confirmed;
  String status = '正在请求二维码…';
  Timer? _timer, _expiry;
  bool _closed = false, _pending = false;
  bool _pollAgain = false, _connecting = false;
  bool _reconnect = false;
  int _connectionRetries = 0;
  bool get connecting => !_closed && _connecting;

  bool _foreground =
      WidgetsBinding.instance.lifecycleState == AppLifecycleState.resumed;

  Future<void> start(BuildContext context) async {
    try {
      final png = await _login.create();
      if (_closed || !context.mounted) return;
      _armDeadline();
      final qr = MemoryImage(png);
      var failed = false;
      await precacheImage(qr, context, onError: (_, _) => failed = true);
      if (_closed || failed) {
        unawaited(qr.evict());
        _end('二维码加载失败，请检查网络后刷新');
        return;
      }
      image = qr;
      _setStatus('请使用 QQ 扫码登录');
      _schedule();
    } catch (_) {
      _end('二维码加载失败，请检查网络后刷新');
    }
  }

  void _armDeadline() {
    _expiry?.cancel();
    _deadline = DateTime.now().add(_lifetime);
    _expiry = Timer(_lifetime, _timeout);
  }

  void _timeout() => _end(_connecting ? '登录超时，请刷新二维码后重试' : _expired);

  bool _expireIfNeeded() {
    final end = _deadline;
    if (end == null || DateTime.now().isBefore(end)) return false;
    _timeout();
    return true;
  }

  void setForeground(bool value) {
    if (_closed || value == _foreground) return;
    _foreground = value;
    _timer?.cancel();
    if (!value) {
      // Do not interrupt a response already on its way back from QQ.
      _reconnect = true;
      return;
    }
    if (_expireIfNeeded()) return;
    final code = _confirmed;
    if (code != null) {
      _complete(code);
    } else {
      _schedule(immediate: true);
    }
  }

  void _complete(String code) {
    // An already in-flight poll can finish as the user switches to QQ.
    // Defer account exchange until Pipo has foreground network access again.
    if (!_foreground) {
      _confirmed = code;
      return;
    }
    close();
    onAuthorized(code);
  }

  void _schedule({bool immediate = false}) {
    if (_closed || !_foreground || image == null) return;
    if (_pending) {
      // A foreground event during the last query still needs one fresh poll.
      _pollAgain |= immediate;
      return;
    }
    _timer?.cancel();
    _timer = Timer(
      immediate ? Duration.zero : const Duration(seconds: 2),
      _poll,
    );
  }

  void _setStatus(String next) {
    if (_closed || status == next) return;
    status = next;
    onChanged();
  }

  Future<void> _poll() async {
    if (_closed || !_foreground || _pending || _expireIfNeeded()) return;
    _pending = true;
    try {
      if (_reconnect) {
        _login.reconnect();
        _reconnect = false;
      }
      if (_connecting) {
        if (_login.needsConfirmation) {
          await _login.confirmScan();
          if (_closed || _expireIfNeeded()) return;
          _connectionRetries = 0;
          // Scheduling again also checks foreground state. Don't submit the
          // authorization while iOS is suspending the app after confirmation.
          _pollAgain = true;
          _setStatus('已授权，正在连接 QQ 音乐…');
          return;
        }
        final code = await _login.authorizationCode();
        _login.close();
        if (!_closed && !_expireIfNeeded()) _complete(code);
        return;
      }
      final result = await _login.poll();
      if (_closed || (result != _QqScanState.approved && _expireIfNeeded())) {
        return;
      }
      switch (result) {
        case _QqScanState.waiting:
          _setStatus('请使用 QQ 扫码登录');
        case _QqScanState.scanned:
          _setStatus('已扫码，请在 QQ 中确认');
        case _QqScanState.approved:
          _connecting = true;
          // Approval ends the QR lifetime. Limit the pending return separately
          // so an in-flight confirmation survives the old QR deadline.
          _armDeadline();
          _pollAgain = true;
          _setStatus('已授权，正在连接 QQ 音乐…');
        case _QqScanState.expired:
          _end(_expired);
        case _QqScanState.rejected:
          _end('已取消登录，请刷新二维码后重试');
      }
    } catch (e) {
      if (_closed || _expireIfNeeded()) return;
      final interrupted =
          e is io.SocketException ||
          e is io.HttpException ||
          e is io.HandshakeException ||
          e is TimeoutException;
      if (interrupted && _reconnect && _login.canReconnect) {
        // A lifecycle interruption doesn't consume a network retry.
        _pollAgain = true;
        return;
      }
      if (interrupted &&
          _login.canReconnect &&
          (!_connecting || ++_connectionRetries <= 2)) {
        _reconnect = true;
        _pollAgain = false;
        _setStatus('网络已断开，恢复后将继续登录…');
      } else {
        _end('登录状态获取失败，请刷新二维码');
      }
    } finally {
      _pending = false;
      _schedule(immediate: _pollAgain);
      _pollAgain = false;
    }
  }

  void _end(String message) {
    if (_closed) return;
    close();
    status = message;
    onChanged();
  }

  void close() {
    if (_closed) return;
    _closed = true;
    _timer?.cancel();
    _expiry?.cancel();
    _confirmed = null;
    final previous = image;
    image = null;
    if (previous != null) unawaited(previous.evict());
    _login.close();
  }
}
