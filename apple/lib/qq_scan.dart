part of 'qq.dart';

// One scan owns one provider session. The image does not live in a WebView
// that can navigate or regenerate its contents when QQ comes to the front.
class _QqScan {
  _QqScan(this.id, {required this.onChanged, required this.onAuthorized});

  static const _channel = MethodChannel('app.pipo.flutter/qq.qr');
  static const _expired = '二维码已过期，请刷新';
  final String id;
  final VoidCallback onChanged;
  final ValueChanged<String> onAuthorized;
  MemoryImage? image;
  String? _confirmed;
  String status = '正在请求二维码…';
  Timer? _timer, _expiry;
  bool _closed = false, _pending = false;
  bool _pollAgain = false, _connecting = false;
  bool get connecting => !_closed && _connecting;

  bool _foreground =
      WidgetsBinding.instance.lifecycleState == AppLifecycleState.resumed;

  Future<void> start() async {
    try {
      final png = await _channel.invokeMethod<Uint8List>('create', id);
      if (_closed) return;
      if (png == null || png.isEmpty) {
        _end('二维码加载失败，请检查网络后刷新');
        return;
      }
      image = MemoryImage(png);
      _expiry = Timer(const Duration(minutes: 3), () => _end(_expired));
      _setStatus('请使用 QQ 扫码登录');
      _schedule();
    } on Exception {
      _end('二维码加载失败，请检查网络后刷新');
    }
  }

  void setForeground(bool value) {
    if (_closed || value == _foreground) return;
    _foreground = value;
    _timer?.cancel();
    if (!value) return;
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
    if (_closed || !_foreground || _pending) return;
    _pending = true;
    try {
      final result = await _channel.invokeMapMethod<String, Object?>(
        'poll',
        id,
      );
      if (_closed) return;
      switch (result?['status']) {
        case 'waiting':
          _setStatus('请使用 QQ 扫码登录');
        case 'scanned':
          _setStatus('已扫码，请在 QQ 中确认');
        case 'connecting':
          if (!_connecting) {
            _connecting = true;
            _pollAgain = true;
          }
          _setStatus('已授权，正在连接 QQ 音乐…');
        case 'authorized':
          final code = result?['code'];
          if (code is! String || code.isEmpty) {
            _end('登录状态异常，请刷新二维码');
            return;
          }
          _complete(code);
        case 'expired':
          _end(_expired);
        case 'rejected':
          _end('已取消登录，请刷新二维码后重试');
        default:
          _end('登录状态异常，请刷新二维码');
      }
    } on PlatformException catch (e) {
      if (e.code == 'network') {
        // A short interruption while switching apps must not replace the QR.
        _setStatus('网络已断开，恢复后将继续登录…');
      } else {
        _end(e.code == 'expired' ? _expired : '登录状态获取失败，请刷新二维码');
      }
    } on Exception {
      _end('登录状态获取失败，请刷新二维码');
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
    unawaited(_release());
  }

  Future<void> _release() async {
    try {
      await _channel.invokeMethod<void>('close', id);
    } on Exception {
      // The engine may already be detaching. The native owner closes there.
    }
  }
}
