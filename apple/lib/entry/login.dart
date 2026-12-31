part of '../entry.dart';

enum _LoginProvider { netease, qq }

class _Login extends StatefulWidget {
  const _Login(this.app);

  final Pipo app;

  @override
  State<_Login> createState() => _LoginState();
}

class _LoginState extends State<_Login> {
  static final _validPhone = RegExp(r'^1[0-9]{10}$');
  static const _verificationMessage =
      '网易云音乐需要验证账号安全，请先在网易云音乐 App 中完成验证，或改用扫码登录';
  static const _qrInstruction = '使用网易云音乐 App 扫码登录';
  static const _qrAwaitingScan = '请扫码登录';

  final _phone = TextEditingController();
  final _captcha = TextEditingController();
  late final _formKey = GlobalKey();
  _LoginProvider? _provider;
  bool _showQr = isPadDevice;
  bool _sending = false;
  bool _loggingIn = false;
  bool _openingQq = false;
  String _status = '';
  String _qrStatus = _qrInstruction;
  String? _qr;
  int _qrRequest = 0;
  DateTime? _resendAt;
  DateTime? _loginAt;
  Timer? _cooldown;

  bool get _phoneOk => _validPhone.hasMatch(_phone.text);
  bool get _captchaOk => _captcha.text.length >= 4 && _captcha.text.length <= 6;
  bool get _busy => _sending || _loggingIn || _openingQq;

  int _remaining(DateTime? expiry) => expiry == null
      ? 0
      : math.max(
          0,
          (expiry.difference(DateTime.now()).inMilliseconds / 1000).ceil(),
        );

  void _startCooldown({required bool login}) {
    final expiry = DateTime.now().add(const Duration(seconds: 60));
    if (login) {
      _loginAt = expiry;
    } else {
      _resendAt = expiry;
    }
    _cooldown ??= Timer.periodic(const Duration(seconds: 1), (_) {
      if (!mounted) return;
      setState(() {});
      if (_remaining(_resendAt) == 0 && _remaining(_loginAt) == 0) {
        _cooldown?.cancel();
        _cooldown = null;
      }
    });
  }

  @override
  void dispose() {
    _cooldown?.cancel();
    _phone.dispose();
    _captcha.dispose();
    super.dispose();
  }

  bool _canShowQr(int request) =>
      mounted &&
      widget.app.page == PageId.login &&
      _provider == _LoginProvider.netease &&
      _showQr &&
      request == _qrRequest;

  void _qrState(int request, String status, [String? qr]) {
    if (!_canShowQr(request)) return;
    setState(() {
      _qrStatus = status;
      _qr = qr;
    });
  }

  Future<void> _qrFlow() async {
    if (_busy) return;
    final request = ++_qrRequest;
    final app = widget.app;
    _qrState(request, '正在请求二维码…');
    final Json start;
    try {
      start = await Bridge.call('netease_qr_start') as Json;
    } catch (_) {
      _qrState(request, '二维码加载失败，请检查网络后刷新');
      return;
    }
    final key = _entryString(start['key']);
    final content = _entryString(start['qrContent']);
    if (key == null) {
      _qrState(request, '二维码加载失败，请检查网络后刷新');
      return;
    }
    Json? confirmed;
    if (content == null) {
      _qrState(request, '二维码加载失败，请检查网络后刷新');
    } else {
      try {
        confirmed = await _pollQr(request, key, content);
      } catch (_) {
        _qrState(request, '登录状态获取失败，请刷新二维码');
      }
    }
    if (!_canShowQr(request)) confirmed = null;
    if (confirmed != null) setState(() => _loggingIn = true);
    try {
      await Bridge.call('netease_qr_finish', {
        'key': key,
        'commit': confirmed != null,
      });
      if (confirmed == null) return;
      final name = _entryString(confirmed['nickname']);
      _qrState(request, name == null ? '登录成功' : '已登录 · $name');
      await app.refreshAccounts(
        connectedProvider: _canShowQr(request) ? 'netease' : null,
      );
    } catch (_) {
      if (confirmed != null) _qrState(request, '账号状态刷新失败，请重试');
    } finally {
      if (confirmed != null && mounted) setState(() => _loggingIn = false);
    }
  }

  Future<Json?> _pollQr(int request, String key, String content) async {
    _qrState(request, _qrAwaitingScan, content);
    for (var check = 0; check < 30 && _canShowQr(request); check++) {
      await Future<void>.delayed(const Duration(seconds: 2));
      if (!_canShowQr(request)) return null;
      final result =
          await Bridge.call('netease_qr_check', {'key': key}) as Json;
      if (!_canShowQr(request)) return null;
      final code = result['code'] as int?;
      switch (code) {
        case 801:
          _qrState(request, _qrAwaitingScan, content);
        case 802:
          _qrState(request, '已扫码，请在手机上确认', content);
        case 803:
          return result;
        case 800:
          _qrState(request, '二维码已过期，请刷新');
          return null;
        default:
          _qrState(
            request,
            _entryString(result['message']) ?? '登录状态异常，请刷新二维码',
            code == null || code < 0 ? null : content,
          );
          if (code == null || code < 0) return null;
      }
    }
    _qrState(request, '二维码已过期，请刷新');
    return null;
  }

  bool _restricted(int? code, String? message) =>
      const {-462, 503, 8821}.contains(code) ||
      (message != null &&
          const ['风险', '风控', '频繁', '行为验证'].any(message.contains));

  Future<void> _sendCaptcha() async {
    if (_busy ||
        !_phoneOk ||
        _remaining(_resendAt) > 0 ||
        _remaining(_loginAt) > 0) {
      return;
    }
    final phone = _phone.text;
    setState(() {
      _sending = true;
      _status = '正在发送验证码…';
      _startCooldown(login: false);
    });
    var status = '验证码发送失败，请检查网络后重试';
    try {
      final result =
          await Bridge.call('netease_captcha_sent', {
                'phone': phone,
                'ctcode': 86,
              })
              as Json;
      final code = result['code'] as int?;
      final message = _entryString(result['message']);
      status = switch (code) {
        200 => '验证码已发送',
        8821 => _verificationMessage,
        _ when _restricted(code, message) => '请求过于频繁，请稍后再试',
        _ when code != null => message ?? '验证码发送失败，请稍后重试',
        _ => status,
      };
    } catch (_) {
      // The bridge reports a transport error without echoing credentials.
    } finally {
      if (mounted) {
        setState(() {
          _sending = false;
          _status = status;
        });
      }
    }
  }

  Future<void> _phoneLogin() async {
    if (_busy || !_phoneOk || !_captchaOk || _remaining(_loginAt) > 0) return;
    final app = widget.app;
    final phone = _phone.text;
    final captcha = _captcha.text;
    setState(() {
      _loggingIn = true;
      _status = '正在登录…';
    });
    var status = '登录失败，请检查网络后重试';
    var restricted = false;
    try {
      final result =
          await Bridge.call('netease_phone_login', {
                'phone': phone,
                'captcha': captcha,
                'ctcode': 86,
              })
              as Json;
      final code = result['code'] as int?;
      final message = _entryString(result['message']);
      restricted = _restricted(code, message);
      final name = _entryString(result['nickname']);
      status = switch (code) {
        200 => name == null ? '登录成功' : '登录成功 · $name',
        8821 => _verificationMessage,
        _ when restricted => '登录过于频繁，请稍后再试',
        502 => '验证码错误，请重新输入',
        _ when code != null => message ?? '登录失败，请稍后重试',
        _ => status,
      };
      if (code == 200) {
        try {
          await app.refreshAccounts(connectedProvider: 'netease');
        } catch (_) {
          status = '账号状态刷新失败，请重试';
        }
      }
    } catch (_) {
      restricted = true;
    } finally {
      if (mounted) {
        setState(() {
          _loggingIn = false;
          _status = status;
          if (restricted) _startCooldown(login: true);
        });
      }
    }
  }

  Future<void> _qqLogin() async {
    if (_busy) return;
    final app = widget.app;
    if (!Qq.needsLogin && app.accounts['qq'] is Map) {
      app.back();
      return;
    }
    setState(() {
      _provider = _LoginProvider.qq;
      _openingQq = Qq.loginConfigured;
      _status = _openingQq ? '' : '此版本未配置 QQ 音乐登录';
      _qrRequest++;
      _qr = null;
    });
    if (!_openingQq) return;
    try {
      if (await Qq.login(context)) {
        await app.refreshAccounts(connectedProvider: 'qq');
      }
    } catch (_) {
      if (mounted) setState(() => _status = '登录失败，请检查网络后重试');
    } finally {
      if (mounted) setState(() => _openingQq = false);
    }
  }

  void _selectNetease() {
    if (_busy) return;
    if (widget.app.accounts['netease'] is Map) {
      widget.app.back();
      return;
    }
    final changed = _provider != _LoginProvider.netease;
    setState(() {
      _provider = _LoginProvider.netease;
      if (isDesktop) _showQr = true;
      if (changed) _status = '';
    });
    if (changed && _showQr) unawaited(_qrFlow());
  }

  void _changeMode(bool qr) {
    if (_busy || qr == _showQr) return;
    FocusManager.instance.primaryFocus?.unfocus();
    setState(() {
      _showQr = qr;
      if (!qr) {
        _qrRequest++;
        _qr = null;
      }
    });
    if (qr) unawaited(_qrFlow());
  }

  @override
  Widget build(BuildContext context) =>
      _desktopEntry ? _desktopPage() : _mobilePage();

  Widget _desktopPage() => ColoredBox(
    color: DesktopPalette.background,
    child: SafeArea(
      child: LayoutBuilder(
        builder: (context, viewport) {
          final phone = phoneLayout(context);
          final supportsPhoneLogin = phone || isPadDevice;
          final landscape = phoneLandscape(context);
          final wide =
              viewport.maxWidth >=
              (landscape
                  ? 500
                  : phone
                  ? 600
                  : 800);
          final split = landscape && wide;
          final inset = landscape
              ? (viewport.maxWidth * .036).clamp(12.0, 32.0)
              : (viewport.maxWidth * .065).clamp(20.0, 88.0);
          final compact = phone || viewport.maxHeight < 620;
          final gutter = landscape
              ? 8.0
              : phone
              ? (wide ? 12.0 : 18.0)
              : compact
              ? 24.0
              : 40.0;
          final headingSize = landscape
              ? (viewport.maxWidth * .04).clamp(24.0, 34.0)
              : phone
              ? (viewport.maxWidth * (wide ? .053 : .096)).clamp(28.0, 42.0)
              : wide
              ? (viewport.maxWidth * .05).clamp(38.0, compact ? 48.0 : 60.0)
              : 42.0;
          final header = Row(
            children: [
              IconButton(
                tooltip: '返回',
                onPressed: widget.app.back,
                color: DesktopPalette.paper,
                icon: const Icon(Icons.arrow_back_rounded),
              ),
              const SizedBox(width: 12),
              const Flexible(
                child: Text(
                  'PIPO',
                  style: TextStyle(
                    color: DesktopPalette.paper,
                    fontSize: 17,
                    fontWeight: FontWeight.w600,
                    letterSpacing: 6,
                  ),
                ),
              ),
            ],
          );
          final intro = _desktopIntro(
            headingSize: headingSize,
            compact: compact,
            landscape: landscape,
          );
          final feature = _provider == _LoginProvider.netease
              ? supportsPhoneLogin
                    ? ConstrainedBox(
                        constraints: const BoxConstraints(maxWidth: 400),
                        child: _neteaseForm(
                          landscapeHeight: landscape
                              ? viewport.maxHeight
                              : null,
                        ),
                      )
                    : _desktopQrPanel()
              : ConstrainedBox(
                  constraints: BoxConstraints(
                    maxWidth: split
                        ? math.max(160, (viewport.maxHeight - 16) * 640 / 520)
                        : 640,
                  ),
                  child: const AspectRatio(
                    aspectRatio: 640 / 520,
                    child: DesktopArtwork(DesktopScene.login),
                  ),
                );
          return SingleChildScrollView(
            keyboardDismissBehavior: supportsPhoneLogin
                ? ScrollViewKeyboardDismissBehavior.onDrag
                : null,
            padding: EdgeInsets.fromLTRB(inset, 8, inset, gutter),
            child: Center(
              child: ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: 1280),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    if (!split) ...[header, SizedBox(height: gutter)],
                    ConstrainedBox(
                      constraints: BoxConstraints(
                        minHeight: split
                            ? math.max(0, viewport.maxHeight - 2 * gutter)
                            : wide
                            ? math.max(0, viewport.maxHeight - 56 - gutter * 2)
                            : 0,
                      ),
                      child: Align(
                        alignment: Alignment.center,
                        child: wide
                            ? Row(
                                children: [
                                  Expanded(
                                    flex: 5,
                                    child: split
                                        ? Column(
                                            crossAxisAlignment:
                                                CrossAxisAlignment.start,
                                            children: [
                                              header,
                                              SizedBox(height: gutter),
                                              intro,
                                            ],
                                          )
                                        : intro,
                                  ),
                                  SizedBox(width: phone ? 20 : 36),
                                  Expanded(
                                    flex: 7,
                                    child: Center(child: feature),
                                  ),
                                ],
                              )
                            : Column(
                                crossAxisAlignment: CrossAxisAlignment.stretch,
                                children: [
                                  intro,
                                  SizedBox(height: gutter),
                                  Center(child: feature),
                                ],
                              ),
                      ),
                    ),
                  ],
                ),
              ),
            ),
          );
        },
      ),
    ),
  );

  Widget _desktopIntro({
    required double headingSize,
    required bool compact,
    required bool landscape,
  }) => Column(
    crossAxisAlignment: CrossAxisAlignment.start,
    children: [
      Text(
        '把两份喜欢，\n放在一起。',
        style: DesktopPalette.heading(headingSize).copyWith(height: 1.25),
      ),
      SizedBox(
        height: landscape
            ? 8
            : compact
            ? 14
            : 22,
      ),
      Text(
        '登录网易云音乐和 QQ 音乐，两边的歌单和喜欢的歌曲会合并到资料库',
        style: TextStyle(
          color: DesktopPalette.muted,
          fontSize: landscape ? 14 : 16,
          height: landscape ? 1.4 : 1.6,
        ),
      ),
      SizedBox(
        height: landscape
            ? 12
            : compact
            ? 18
            : 32,
      ),
      Wrap(
        spacing: landscape ? 8 : 12,
        runSpacing: 10,
        children: [
          _desktopProvider(
            provider: _LoginProvider.netease,
            title: '网易云音乐',
            onTap: _selectNetease,
          ),
          _desktopProvider(
            provider: _LoginProvider.qq,
            title: 'QQ 音乐',
            onTap: _qqLogin,
          ),
        ],
      ),
      if (_provider == null ||
          (_status.isNotEmpty && (isDesktop || _provider == _LoginProvider.qq)))
        Padding(
          padding: EdgeInsets.only(top: landscape ? 6 : 14),
          child: Text(
            _provider == null ? '选择要登录的平台' : _status,
            style: const TextStyle(color: DesktopPalette.muted, fontSize: 14),
          ),
        ),
    ],
  );

  Widget _desktopProvider({
    required _LoginProvider provider,
    required String title,
    required VoidCallback onTap,
  }) {
    final landscape = phoneLandscape(context);
    final selected = _provider == provider;
    final filled =
        selected || (_provider == null && provider == _LoginProvider.netease);
    final foreground = filled ? DesktopPalette.rail : DesktopPalette.paper;
    final nickname = _entryAccountName(widget.app, provider.name);
    return Semantics(
      selected: selected,
      child: OutlinedButton(
        onPressed: _busy ? null : onTap,
        style: OutlinedButton.styleFrom(
          foregroundColor: foreground,
          backgroundColor: filled ? DesktopPalette.paper : Colors.transparent,
          disabledForegroundColor: foreground.withValues(alpha: .6),
          disabledBackgroundColor: filled
              ? DesktopPalette.paper
              : Colors.transparent,
          minimumSize: Size(0, landscape ? 48 : 56),
          padding: EdgeInsets.symmetric(
            horizontal: landscape
                ? 10
                : usesDesktopLayout
                ? 22
                : 14,
            vertical: landscape ? 6 : 8,
          ),
          shape: const StadiumBorder(),
          side: BorderSide(
            color: filled ? DesktopPalette.paper : DesktopPalette.line,
          ),
        ),
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 140),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(title),
              Text(
                nickname ?? '未登录',
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: const TextStyle(
                  fontSize: 12,
                  fontWeight: FontWeight.w400,
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }

  Widget _desktopQrPanel({double? landscapeHeight}) {
    final qr = _qr;
    return LoginQrPanel(
      image: qr == null ? null : _qrImage(qr, size: null),
      status: _qrStatus == _qrAwaitingScan ? _qrInstruction : _qrStatus,
      onRefresh: _busy ? null : _qrFlow,
      desktop: isDesktop,
      imageWidth: landscapeHeight == null
          ? 200
          : (landscapeHeight - 166).clamp(168.0, 200.0),
    );
  }

  Widget _mobilePage() => _EntrySurface(
    onBack: widget.app.back,
    artwork: true,
    body: LayoutBuilder(
      builder: (context, viewport) {
        final wide = viewport.maxWidth >= 688;
        final intro = Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              '把两份喜欢，\n放在一起。',
              style: TextStyle(
                color: ink,
                fontSize: wide ? 42 : 36,
                height: 4 / 3,
              ),
            ),
            const Padding(
              padding: EdgeInsets.only(top: 16, bottom: 40),
              child: Text(
                '登录网易云音乐和 QQ 音乐，两边的歌单和喜欢的歌曲会合并到资料库',
                style: TextStyle(color: muted, fontSize: 16),
              ),
            ),
          ],
        );
        final providers = Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Wrap(
              spacing: 12,
              runSpacing: 8,
              children: [
                _LoginPlatform(
                  title: '网易云音乐',
                  nickname: _entryAccountName(widget.app, 'netease'),
                  selected: _provider == _LoginProvider.netease,
                  onTap: _busy ? null : _selectNetease,
                ),
                _LoginPlatform(
                  title: 'QQ 音乐',
                  nickname: _entryAccountName(widget.app, 'qq'),
                  selected: _provider == _LoginProvider.qq,
                  onTap: _busy ? null : _qqLogin,
                ),
              ],
            ),
            switch (_provider) {
              _LoginProvider.netease => _neteaseForm(),
              _LoginProvider.qq => _qqForm(),
              null => _entryNotice('选择要登录的平台'),
            },
          ],
        );
        if (!wide) {
          return Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [intro, providers],
          );
        }
        return Padding(
          padding: const EdgeInsets.symmetric(vertical: 32),
          child: Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Expanded(
                child: LayoutBuilder(
                  builder: (context, panel) => ClipRRect(
                    borderRadius: BorderRadius.circular(14),
                    child: Stack(
                      fit: StackFit.passthrough,
                      children: [
                        const Positioned.fill(child: _LoginArtwork()),
                        ConstrainedBox(
                          constraints: BoxConstraints(
                            minHeight: panel.maxWidth / .9,
                          ),
                          child: Align(
                            alignment: Alignment.bottomLeft,
                            child: Padding(
                              padding: const EdgeInsets.fromLTRB(24, 18, 24, 0),
                              child: intro,
                            ),
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
              ),
              const SizedBox(width: 36),
              Expanded(
                child: Padding(
                  padding: const EdgeInsets.only(top: 32),
                  child: providers,
                ),
              ),
            ],
          ),
        );
      },
    ),
  );

  Widget _qqForm() {
    final name = _entryAccountName(widget.app, 'qq');
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        if (name != null) _entryNotice('已登录 · $name'),
        if (_status.isNotEmpty) _entryNotice(_status),
      ],
    );
  }

  Widget _neteaseForm({double? landscapeHeight}) {
    final name = _entryAccountName(widget.app, 'netease');
    final active = _desktopEntry ? DesktopPalette.gold : ink;
    return Column(
      key: isPhoneDevice ? _formKey : null,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (name != null) _entryNotice('已登录 · $name'),
        if (!_desktopEntry) const SizedBox(height: 18),
        Wrap(
          spacing: 20,
          children: [
            _EntryPress(
              label: '手机号登录',
              foreground: !_showQr ? active : _entryMuted,
              padding: EdgeInsets.symmetric(horizontal: _desktopEntry ? 8 : 16),
              onTap: _busy ? null : () => _changeMode(false),
              child: const Text('手机号登录'),
            ),
            _EntryPress(
              label: '扫码登录',
              foreground: _showQr ? active : _entryMuted,
              padding: EdgeInsets.symmetric(horizontal: _desktopEntry ? 8 : 16),
              onTap: _busy ? null : () => _changeMode(true),
              child: const Text('扫码登录'),
            ),
          ],
        ),
        if (_showQr && _desktopEntry)
          _desktopQrPanel(landscapeHeight: landscapeHeight)
        else if (_showQr) ...[
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 24),
            child: Center(
              child: _qr == null
                  ? Text(_qrStatus, style: const TextStyle(color: muted))
                  : _qrImage(_qr!),
            ),
          ),
          Text(_qrStatus, style: const TextStyle(color: muted)),
          Align(
            alignment: Alignment.centerLeft,
            child: _entryAction('刷新二维码', _busy ? null : _qrFlow),
          ),
        ] else
          ..._phoneForm(compact: landscapeHeight != null),
      ],
    );
  }

  Widget _qrImage(String content, {double? size = 200}) => Semantics(
    image: true,
    label: '网易云音乐登录二维码',
    child: QrImageView(
      data: content,
      size: size,
      backgroundColor: Colors.white,
    ),
  );

  List<Widget> _phoneForm({bool compact = false}) {
    final resend = _remaining(_resendAt);
    final login = _remaining(_loginAt);
    final sendLabel = _sending
        ? '发送中…'
        : resend > 0
        ? '$resend 秒后重发'
        : '发送验证码';
    final loginLabel = _loggingIn
        ? '登录中…'
        : login > 0
        ? '$login 秒后可重试'
        : '登录';
    return [
      SizedBox(height: compact ? 8 : 18),
      _outlinedField(
        controller: _phone,
        keyboardType: TextInputType.phone,
        hint: '手机号',
        length: 11,
        prefix: Text('+86  ', style: TextStyle(color: _entryInk)),
      ),
      SizedBox(height: compact ? 10 : 18),
      _outlinedField(
        controller: _captcha,
        keyboardType: TextInputType.number,
        hint: '短信验证码',
        length: 6,
        suffix: TextButton(
          onPressed: _phoneOk && !_busy && resend == 0 && login == 0
              ? _sendCaptcha
              : null,
          style: TextButton.styleFrom(foregroundColor: _entryInk),
          child: Text(sendLabel, style: const TextStyle(fontSize: 12)),
        ),
      ),
      SizedBox(height: compact ? 12 : 22),
      _EntryPress(
        label: loginLabel,
        onTap: _phoneOk && _captchaOk && !_busy && login == 0
            ? _phoneLogin
            : null,
        color: _entryInk,
        foreground: _desktopEntry ? DesktopPalette.background : Colors.black,
        radius: _desktopEntry ? 40 : 14,
        height: 52,
        child: Text(loginLabel),
      ),
      if (_status.isNotEmpty) _entryNotice(_status),
      Padding(
        padding: EdgeInsets.only(top: compact ? 8 : 14),
        child: Text(
          '仅支持已注册的网易云音乐账号',
          style: TextStyle(color: _entryMuted, fontSize: 13),
        ),
      ),
    ];
  }

  Widget _outlinedField({
    required TextEditingController controller,
    required TextInputType keyboardType,
    required String hint,
    required int length,
    Widget? prefix,
    Widget? suffix,
  }) {
    final border = OutlineInputBorder(
      borderRadius: BorderRadius.circular(14),
      borderSide: const BorderSide(color: Color(0x1fffffff)),
    );
    return TextField(
      controller: controller,
      keyboardType: keyboardType,
      readOnly: _busy,
      onChanged: (_) => setState(() {}),
      inputFormatters: [
        FilteringTextInputFormatter.digitsOnly,
        LengthLimitingTextInputFormatter(length),
      ],
      autofillHints: prefix == null
          ? const [AutofillHints.oneTimeCode]
          : const [AutofillHints.telephoneNumberNational],
      decoration: InputDecoration(
        filled: true,
        fillColor: const Color(0x06ffffff),
        enabledBorder: border,
        focusedBorder: border.copyWith(
          borderSide: BorderSide(color: _entryMuted),
        ),
        border: border,
        hintText: hint,
        hintStyle: TextStyle(color: _entryMuted),
        prefix: prefix,
        suffixIcon: suffix,
      ),
      cursorColor: _entryAccent,
      style: TextStyle(color: _entryInk, fontSize: 16),
    );
  }
}

class _LoginPlatform extends StatelessWidget {
  const _LoginPlatform({
    required this.title,
    required this.nickname,
    required this.selected,
    required this.onTap,
  });

  final String title;
  final String? nickname;
  final bool selected;
  final VoidCallback? onTap;

  @override
  Widget build(BuildContext context) => OutlinedButton(
    onPressed: onTap,
    style: OutlinedButton.styleFrom(
      foregroundColor: selected ? ink : muted,
      minimumSize: const Size(0, 58),
      padding: const EdgeInsets.symmetric(horizontal: 22, vertical: 10),
      side: BorderSide(color: selected ? ink : const Color(0x29ffffff)),
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(14)),
    ),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(title, style: const TextStyle(fontSize: 14)),
        Text(
          nickname ?? '未登录',
          style: const TextStyle(color: muted, fontSize: 12),
        ),
      ],
    ),
  );
}

String? _entryString(Object? value) =>
    value is String && value.trim().isNotEmpty ? value : null;

String? _entryAccountName(Pipo app, String provider) {
  if (provider == 'qq' && Qq.needsLogin) return null;
  final account = app.accounts[provider];
  return account is Map ? _entryString(account['nickname']) : null;
}
