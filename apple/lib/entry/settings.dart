part of '../entry.dart';

List<String> get _sources => AppleMusic.available
    ? const ['netease', 'qq', 'apple']
    : const ['netease', 'qq'];
const _sourceLabels = {
  'netease': '网易云音乐',
  'qq': 'QQ 音乐',
  'apple': 'Apple Music',
};
const _personas = <_Option>[
  (id: 'friendly', label: '亲和', description: '温和会接情绪，陪你听'),
  (id: 'toxic', label: '毒舌', description: '嘴欠但懂歌，像熟人 DJ'),
  (id: 'cold', label: '高冷', description: '少话但准，冷面音乐总监'),
  (id: 'kitty', label: '小猫咪', description: '黏一点，会撒娇也会挑歌'),
  (id: 'jianghu', label: '江湖', description: '仗义老炮儿，放歌讲味道'),
];
const _cacheOptions = <_Option>[
  (id: '0', label: '自动', description: null),
  (id: '1024', label: '1 GB', description: null),
  (id: '2048', label: '2 GB', description: null),
  (id: '4096', label: '4 GB', description: null),
  (id: '8192', label: '8 GB', description: null),
];

class _Settings extends StatefulWidget {
  const _Settings(this.app);

  final Pipo app;

  @override
  State<_Settings> createState() => _SettingsState();
}

class _SettingsState extends State<_Settings> {
  late final _aboutKey = GlobalKey();
  Json? _cache;
  int _cacheRequest = 0;
  String _aiStatus = '未配置';
  String? _reply;
  bool _busy = false;
  late bool _foreground;

  Pipo get app => widget.app;

  @override
  void initState() {
    super.initState();
    _foreground = app.page == PageId.settings;
    app.addListener(_visibility);
    _load();
  }

  void _visibility() {
    final wasVisible = _foreground;
    _foreground = app.page == PageId.settings;
    if (!wasVisible && _foreground) {
      unawaited(_loadAiStatus());
      unawaited(_loadCache());
    }
  }

  @override
  void didUpdateWidget(_Settings oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.app != app) {
      oldWidget.app.removeListener(_visibility);
      app.addListener(_visibility);
      _visibility();
    }
  }

  @override
  void dispose() {
    app.removeListener(_visibility);
    super.dispose();
  }

  Future<void> _load() async {
    final currentApp = app;
    await Future.wait([
      _loadAiStatus(),
      _loadCache(),
      () async {
        try {
          await currentApp.refreshAccounts();
        } catch (_) {
          if (mounted) setState(() => _reply = '账号状态刷新失败，请重试');
        }
      }(),
    ]);
  }

  Future<void> _loadAiStatus() async {
    try {
      final value = await Bridge.call('ai_get_config') as Json;
      final provider = _activeProvider(value);
      if (!mounted) return;
      setState(() {
        _aiStatus = provider?['hasKey'] == true
            ? '${provider!['label']} · ${provider['model']}'
            : '未配置';
      });
    } catch (_) {
      if (mounted) setState(() => _reply = '设置加载失败');
    }
  }

  Future<void> _loadCache({bool report = true}) async {
    final request = ++_cacheRequest;
    try {
      final stats = await app.cacheStats();
      if (!mounted || request != _cacheRequest) return;
      setState(() => _cache = stats);
    } catch (_) {
      if (!mounted || request != _cacheRequest) return;
      if (!report) rethrow;
      setState(() => _reply = '缓存占用读取失败');
    }
  }

  Future<void> _perform(
    Future<void> Function() action, {
    String? success,
    String? failure,
  }) async {
    if (_busy) return;
    setState(() {
      _busy = true;
      _reply = null;
    });
    try {
      await action();
      if (mounted && success != null) setState(() => _reply = success);
    } catch (_) {
      if (mounted) setState(() => _reply = failure ?? '操作失败，请重试');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _copy(String text, String success) async {
    await Clipboard.setData(ClipboardData(text: text));
    if (mounted) setState(() => _reply = success);
  }

  List<String> get _searchSources {
    final enabled = app.settings['searchProviderIds'];
    final selected = enabled is List
        ? _sources.where(enabled.contains).toList()
        : <String>[];
    return selected.isEmpty ? const ['netease', 'qq'] : selected;
  }

  String get _preferred {
    final candidate = app.pref('preferredSearchProviderId', 'netease');
    return _searchSources.contains(candidate)
        ? candidate
        : _searchSources.first;
  }

  void _setSearchSource(String provider, bool enabled) {
    final selected = _searchSources.toSet();
    if (enabled) {
      selected.add(provider);
    } else {
      selected.remove(provider);
    }
    if (selected.isEmpty) return;
    final ordered = _sources.where(selected.contains).toList();
    final preferred = selected.contains(_preferred)
        ? _preferred
        : ordered.first;
    _perform(
      () => app.setPrefs({
        'searchProviderIds': ordered,
        'preferredSearchProviderId': preferred,
      }),
    );
  }

  Widget _accountRow(String provider) {
    final reconnect = provider == 'qq' && Qq.needsLogin;
    final loggedIn = app.accounts[provider] is Map && !reconnect;
    final title = _sourceLabels[provider]!;
    return _entryRow(
      title,
      subtitle: _entryAccountName(app, provider) ?? (loggedIn ? '已登录' : '未登录'),
      trailing: _entryAction(
        loggedIn ? '退出登录' : (reconnect ? '重新登录' : '登录'),
        _busy
            ? null
            : () {
                if (loggedIn) {
                  _perform(() => app.logout(provider), success: '已退出 $title');
                } else {
                  app.go(PageId.login);
                }
              },
      ),
    );
  }

  Widget _accounts() {
    final accounts = [
      _accountRow('netease'),
      _accountRow('qq'),
      if (AppleMusic.available)
        _entryRow(
          'Apple Music',
          subtitle: '使用本机已登录的 App',
          trailing: _entryAction(
            '连接与授权',
            _busy
                ? null
                : () => _perform(() async {
                    if (await AppleMusic.connect()) await app.refreshAccounts();
                  }),
          ),
        ),
    ];
    return _desktopEntry
        ? _entrySection('音乐账号', accounts)
        : Column(children: accounts);
  }

  Widget _search() => _entrySection('搜索渠道', [
    for (final provider in _sources)
      _entryToggle(
        _sourceLabels[provider]!,
        _searchSources.contains(provider),
        _busy ||
                (_searchSources.length == 1 &&
                    _searchSources.contains(provider))
            ? null
            : (enabled) => _setSearchSource(provider, enabled),
        subtitle: [
          if (provider == 'apple') '国区曲库，在 Pipo 内控制播放',
          if (_searchSources.length == 1 && _searchSources.contains(provider))
            '至少保留一个搜索渠道',
        ].nonEmptyJoin(),
      ),
  ]);

  Widget _playback() => _entrySection('播放', [
    _preferenceToggle(
      '智能无缝接歌',
      'smartSeamlessPlayback',
      true,
      subtitle: '开启后，准备就绪时在两首歌之间淡入淡出，其余情况按原曲自然换歌',
    ),
    _preferenceToggle(
      '允许与其他应用同时播放',
      'allowConcurrentPlayback',
      false,
      subtitle: '开启后，Pipo 可与其他应用同时播放。遇到系统音频中断或耳机断开时，播放仍可能暂停',
    ),
    _preferenceToggle(
      '空间音频（杜比全景声）',
      'dolbyAtmos',
      false,
      subtitle: '有杜比全景声版本的歌曲自动播放杜比版，由手机的杜比解码器渲染；需要网易云黑胶 SVIP，更改后从下一首开始生效',
    ),
  ]);

  Widget _preferenceToggle(
    String label,
    String key,
    bool fallback, {
    String? subtitle,
  }) => _entryToggle(
    label,
    app.pref(key, fallback),
    _busy ? null : (enabled) => _perform(() => app.setPref(key, enabled)),
    subtitle: subtitle,
  );

  Widget _preferences() {
    final persona = _personas.firstWhere(
      (option) => option.id == app.pref('personaId', 'friendly'),
      orElse: () => _personas.first,
    );
    return _entrySection('AI 与偏好', [
      _entryRow(
        '首选平台',
        subtitle: '搜索时优先显示所选渠道的歌曲',
        trailing: _EntryDropdown(
          label: _preferred == 'netease' ? '网易云' : _sourceLabels[_preferred]!,
          current: _preferred,
          options: [
            for (final provider in _searchSources)
              (
                id: provider,
                label: provider == 'netease' ? '网易云' : _sourceLabels[provider]!,
                description: null,
              ),
          ],
          onSelected: _busy
              ? null
              : (value) => _perform(
                  () => app.setPref('preferredSearchProviderId', value),
                ),
        ),
      ),
      _entryRow(
        '音乐口味',
        subtitle: '查看 Pipo 对你口味的了解',
        onTap: () => app.go(PageId.taste),
        trailing: const Icon(Icons.chevron_right_rounded, color: muted),
      ),
      _entryRow(
        '服务商与模型',
        subtitle: _aiStatus,
        onTap: () => app.go(PageId.aiSettings),
        trailing: const Icon(Icons.chevron_right_rounded, color: muted),
      ),
      _entryRow(
        'AI 性格',
        subtitle: 'Pipo 说话的风格',
        trailing: _EntryDropdown(
          label: persona.label,
          current: persona.id,
          options: _personas,
          onSelected: _busy
              ? null
              : (value) => _perform(() => app.setPref('personaId', value)),
        ),
      ),
      _preferenceToggle(
        '每日问候',
        'aiNarration',
        false,
        subtitle: '每天首次打开时，Pipo 会在播放页打个招呼',
      ),
      _preferenceToggle('隐藏 AI 助手悬浮球', 'hideAiPetOrb', true),
      if (phoneLayout(context))
        _preferenceToggle('隐藏状态栏', 'hideStatusBar', true),
    ]);
  }

  Widget _mcp() => ValueListenableBuilder<AssistantMcpStatus>(
    valueListenable: assistantMcpStatus(app),
    builder: (context, status, _) => _entrySection('MCP 服务', [
      _entryToggle(
        '启用本机 MCP 服务',
        status.enabled,
        _busy
            ? null
            : (enabled) => _perform(() => assistantSetMcpEnabled(app, enabled)),
        subtitle: status.detail,
      ),
      if (status.running) ...[
        _entryRow(
          '服务名称',
          subtitle: 'Pipo',
          trailing: _entryAction(
            '复制',
            () => _perform(() => _copy('Pipo', '服务名称已复制')),
          ),
        ),
        _entryRow(
          '服务器 URL',
          subtitle: status.endpoint,
          trailing: _entryAction(
            '复制',
            () => _perform(() => _copy(status.endpoint, '服务器 URL 已复制')),
          ),
        ),
        _entryRow(
          'Auth Token',
          subtitle: 'Bearer ••••••••',
          trailing: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              _entryAction(
                '重置',
                _busy
                    ? null
                    : () => _perform(() => assistantRotateMcpToken(app)),
              ),
              const SizedBox(width: 16),
              _entryAction(
                '复制',
                status.authorization == null
                    ? null
                    : () => _perform(
                        () => _copy(status.authorization!, 'Auth Token 已复制'),
                      ),
              ),
            ],
          ),
        ),
        Padding(
          padding: EdgeInsets.only(top: _desktopEntry ? 12 : 0),
          child: Text(
            '将以上三项填入小爱的 MCP 服务。持有令牌的本机应用可控制播放、读写收藏、歌单和长期偏好，也可分析音频和编辑混音工程。工具结果会返回给调用方。',
            style: TextStyle(color: _entryMuted, fontSize: 13, height: 19 / 13),
          ),
        ),
      ],
    ]),
  );

  Widget _about() => _entrySection('关于你', [
    Padding(
      padding: EdgeInsets.only(top: _desktopEntry ? 12 : 0, bottom: 8),
      child: Text(
        isDesktop ? '音乐偏好会同步到口味库，用于首页推荐、AI 选歌和自动续歌' : 'Pipo 选歌和聊天时会参考这些信息',
        style: TextStyle(color: _entryMuted, fontSize: 13),
      ),
    ),
    _UserFacts(app, key: ValueKey(entryFactsPreferenceKey(app))),
    Align(
      alignment: Alignment.centerRight,
      child: Padding(
        padding: const EdgeInsets.only(top: 10),
        child: _entryAction(
          '清空 AI 对话记忆',
          _busy
              ? null
              : () => _perform(
                  () => clearAssistantConversation(app),
                  success: '已清空 AI 对话记忆',
                ),
        ),
      ),
    ),
  ]);

  Widget _storage() {
    const mib = 1024 * 1024;
    final limit = app.pref('cacheMaxMb', 0);
    final maxBytes = _cache?['maxBytes'] as num?;
    final maxMb = maxBytes == null ? limit : maxBytes.toInt() ~/ mib;
    final usedMb = (_cache?['totalBytes'] as num?)?.toInt();
    final currentMb = usedMb == null ? null : usedMb ~/ mib;
    return _entrySection('存储与诊断', [
      _entryRow(
        '音频缓存',
        subtitle: currentMb == null
            ? null
            : maxMb > 0
            ? '$currentMb MB / $maxMb MB'
            : '$currentMb MB',
        trailing: _entryAction(
          '清除',
          _busy
              ? null
              : () => _perform(() async {
                  await app.clearAudioCache();
                  await _loadCache(report: false);
                }, success: '可清理的缓存已清除'),
        ),
      ),
      _entryRow(
        '缓存容量上限',
        subtitle: limit == 0
            ? maxMb > 0
                  ? '按剩余空间调整，当前 ${_cacheLabel(maxMb)}'
                  : '按剩余空间调整'
            : null,
        trailing: _EntryDropdown(
          current: '$limit',
          label: limit == 0 ? '自动' : _cacheLabel(limit),
          options: _cacheOptions,
          onSelected: _busy
              ? null
              : (value) => _perform(() async {
                  await app.setPref('cacheMaxMb', int.parse(value));
                  await _loadCache(report: false);
                }),
        ),
      ),
      _entryRow(
        '诊断日志',
        subtitle: '反馈问题时可附上',
        trailing: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            _entryAction(
              '复制',
              _busy
                  ? null
                  : () => _perform(
                      () async => _copy(await app.diagnosticsText(), '诊断日志已复制'),
                    ),
            ),
            const SizedBox(width: 16),
            _entryAction(
              '分享',
              _busy ? null : () => _perform(app.exportDiagnostics),
            ),
          ],
        ),
      ),
    ]);
  }

  @override
  Widget build(BuildContext context) => _EntrySurface(
    title: '设置',
    hasNavigation: _desktopEntry,
    coverSource: app.playlists.firstOrNull?.cover,
    onBack: app.back,
    body: LayoutBuilder(
      builder: (context, viewport) {
        final landscape = phoneLandscape(context);
        final wide = landscape
            ? _splitEntryColumns(context, viewport.maxWidth)
            : viewport.maxWidth >= (_desktopEntry ? 800 : 688);
        // Reparent the editor with its pending changes when the phone rotates.
        final about = phoneLayout(context)
            ? KeyedSubtree(key: _aboutKey, child: _about())
            : _about();
        final status = [
          if (_reply case final text?) _entryNotice(text),
          if (_busy) _entryNotice('正在处理…'),
        ];
        if (!wide) {
          return Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              _accounts(),
              _search(),
              _playback(),
              _preferences(),
              _mcp(),
              about,
              _storage(),
              ...status,
            ],
          );
        }
        return Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Expanded(
                  child: Column(
                    children: [_accounts(), _search(), _playback(), _storage()],
                  ),
                ),
                SizedBox(
                  width: landscape
                      ? 24
                      : _desktopEntry
                      ? 72
                      : 48,
                ),
                Expanded(
                  child: Column(children: [_preferences(), _mcp(), about]),
                ),
              ],
            ),
            ...status,
          ],
        );
      },
    ),
  );
}

extension on List<String> {
  String? nonEmptyJoin() => isEmpty ? null : join(' · ');
}

String _cacheLabel(int mb) => switch (mb) {
  >= 1024 when mb % 1024 == 0 => '${mb ~/ 1024} GB',
  >= 1024 => '${(mb / 1024).toStringAsFixed(1)} GB',
  _ => '$mb MB',
};

class _UserFacts extends StatefulWidget {
  const _UserFacts(this.app, {super.key});

  final Pipo app;

  @override
  State<_UserFacts> createState() => _UserFactsState();
}

class _UserFactsState extends State<_UserFacts> with WidgetsBindingObserver {
  static const _maxLength = 400;
  late final String _key;
  late final _controller = TextEditingController(
    text: entryUserFacts(widget.app),
  );
  Timer? _timer;
  String? _pending;
  bool _saving = false;
  bool _failed = false;

  @override
  void initState() {
    super.initState();
    _key = entryFactsPreferenceKey(widget.app);
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.paused ||
        state == AppLifecycleState.hidden) {
      _flush();
    }
  }

  void _edit(String text) {
    _timer?.cancel();
    setState(() {
      _pending = text;
      _failed = false;
    });
    _timer = Timer(const Duration(milliseconds: 350), _flush);
  }

  void _flush() {
    _timer?.cancel();
    _timer = null;
    unawaited(_save());
  }

  Future<void> _save() async {
    if (_saving) return;
    final app = widget.app;
    _saving = true;
    try {
      // A pending edit belongs to the account pair that opened this field.
      while (_timer == null && _pending != null) {
        final text = _pending!;
        _pending = null;
        try {
          await app.setPref(_key, text);
          if (_failed && mounted) setState(() => _failed = false);
        } catch (_) {
          if (_pending != null) continue;
          _pending = text;
          if (mounted) setState(() => _failed = true);
          break;
        }
      }
    } finally {
      _saving = false;
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _flush();
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      _entryTextField(
        _controller,
        hint: '例如：喜欢 90 年代粤语歌，通勤时不听慢歌',
        minLines: 3,
        maxLines: 6,
        formatters: [LengthLimitingTextInputFormatter(_maxLength)],
        onChanged: _edit,
      ),
      Padding(
        padding: const EdgeInsets.only(top: 8),
        child: Wrap(
          alignment: WrapAlignment.end,
          crossAxisAlignment: WrapCrossAlignment.center,
          spacing: 8,
          children: [
            if (_failed) _entryAction('保存失败，重试', _flush),
            _entryHint('${_controller.text.characters.length} / $_maxLength'),
          ],
        ),
      ),
    ],
  );
}
