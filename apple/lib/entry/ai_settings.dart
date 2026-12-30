part of '../entry.dart';

const _liveVoices = [
  'marin',
  'cedar',
  'alloy',
  'ash',
  'ballad',
  'beacon',
  'bossa',
  'brise',
  'calandria',
  'cinder',
  'compas',
  'coral',
  'delta',
  'destello',
  'echo',
  'flitz',
  'gleam',
  'halo',
  'harema',
  'hornero',
  'juni',
  'luciernaga',
  'meridian',
  'nira',
  'noeul',
  'nuri',
  'pearl',
  'quartz',
  'ripple',
  'sage',
  'shida',
  'shimmer',
  'sillage',
  'stone',
  'tempo',
  'verse',
  'vesper',
  'willow',
];

Iterable<Json> _entryObjects(Object? value) =>
    value is List ? value.whereType<Json>() : const Iterable<Json>.empty();

Json? _activeProvider(Json config) {
  for (final provider in _entryObjects(config['providers'])) {
    if (provider['id'] == config['activeProvider']) return provider;
  }
  return null;
}

String _effortLabel(String effort) => switch (effort) {
  'default' => '服务商默认',
  'none' => '关闭',
  'minimal' => '最低',
  'enabled' => '开启',
  'low' => '低',
  'medium' => '中',
  'high' => '高',
  'xhigh' => '超高',
  'max' => '最高',
  _ => effort,
};

String _catalogDate(int timestamp) {
  final date = DateTime.fromMillisecondsSinceEpoch(timestamp);
  String pad(int value) => value.toString().padLeft(2, '0');
  return '${pad(date.month)}-${pad(date.day)} ${pad(date.hour)}:${pad(date.minute)}';
}

class _AiSettings extends StatefulWidget {
  const _AiSettings(this.app);

  final Pipo app;

  @override
  State<_AiSettings> createState() => _AiSettingsState();
}

class _AiSettingsState extends State<_AiSettings> {
  static const _catalogVersion = 2;
  late final _providerPane = GlobalKey();
  late final _connectionPane = GlobalKey();
  final _base = TextEditingController();
  final _key = TextEditingController();
  final _preferences = SharedPreferencesAsync();

  Json _config = const {};
  Json? _catalog;
  List<_Option> _knownModels = const [];
  String? _reply;
  String? _modelNote;
  bool _busy = false;
  bool _fetching = false;
  int _catalogRequest = 0;
  String? _liveModel;
  List<String>? _liveModels;
  String? _liveModelNote;
  bool _requestedLiveModels = false;
  bool _fetchingLiveModels = false;
  int _liveModelRequest = 0;

  Json? get _active => _activeProvider(_config);
  String get _provider => _active?['id'] as String? ?? '';
  String get _baseUrl => _active?['baseUrl'] as String? ?? '';
  String get _model => _active?['model'] as String? ?? '';
  bool get _hasKey => _active?['hasKey'] == true;

  @override
  void initState() {
    super.initState();
    _operate(() async {
      await _reloadConfig();
      await Future.wait([_loadModels(), _loadLiveModelSelection()]);
      return null;
    }, fallback: '设置加载失败');
  }

  @override
  void dispose() {
    _base.dispose();
    _key.dispose();
    super.dispose();
  }

  Future<void> _reloadConfig({bool openAiKeyChanged = false}) async {
    final config = await Bridge.call('ai_get_config') as Json;
    if (!mounted) return;
    final formerProvider = _provider;
    final formerBase = _baseUrl;
    final formerKey = _active?['keyPreview'];
    final formerlyHadKey = _hasKey;
    setState(() {
      _config = config;
      if (formerProvider != _provider) _key.clear();
      if (formerProvider != _provider || formerBase != _baseUrl) {
        _base.text = _baseUrl;
      }
      if (openAiKeyChanged ||
          formerProvider != _provider ||
          formerlyHadKey != _hasKey ||
          formerKey != _active?['keyPreview']) {
        _liveModelRequest++;
        _requestedLiveModels = false;
        _fetchingLiveModels = false;
        _liveModels = null;
        _liveModelNote = null;
      }
    });
    unawaited(_loadLiveModels());
  }

  Future<void> _loadLiveModelSelection() async {
    final model = await assistantLiveModel();
    if (mounted) setState(() => _liveModel = model);
  }

  Future<void> _loadLiveModels({bool force = false}) async {
    if (!mounted ||
        _provider != 'openai' ||
        !_hasKey ||
        _model.isEmpty ||
        _fetchingLiveModels ||
        (_requestedLiveModels && !force)) {
      return;
    }
    final request = ++_liveModelRequest;
    bool current() => mounted && _liveModelRequest == request;
    setState(() {
      _requestedLiveModels = true;
      _fetchingLiveModels = true;
      _liveModelNote = null;
    });
    try {
      final models = await assistantFetchLiveModels();
      if (current()) setState(() => _liveModels = models);
    } catch (_) {
      if (current()) setState(() => _liveModelNote = '通话模型列表刷新失败');
    } finally {
      if (current()) setState(() => _fetchingLiveModels = false);
    }
  }

  Future<void> _operate(
    Future<String?> Function() action, {
    String fallback = '操作失败，请重试',
  }) async {
    if (_busy) return;
    setState(() {
      _busy = true;
      _reply = null;
    });
    try {
      final reply = await action();
      if (mounted && reply != null) setState(() => _reply = reply);
    } catch (_) {
      if (mounted) setState(() => _reply = fallback);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  String _cacheKey(String provider) => 'pipo_ai_models.$provider';

  Future<Json?> _readCatalog(String provider, String base) async {
    final stored = await _preferences.getString(_cacheKey(provider));
    if (stored == null) return null;
    try {
      final value = jsonDecode(stored);
      if (value is! Json ||
          value['catalogVersion'] != _catalogVersion ||
          value['models'] is! List ||
          value['fetchedAtMs'] is! int) {
        return null;
      }
      final cachedBase = _entryString(value['baseUrl']);
      final trailingSlashes = RegExp(r'/+$');
      if (cachedBase != null &&
          base.isNotEmpty &&
          cachedBase.replaceFirst(trailingSlashes, '') !=
              base.replaceFirst(trailingSlashes, '')) {
        return null;
      }
      return value;
    } on FormatException {
      return null;
    }
  }

  bool _stale(Json? catalog) {
    if (catalog == null) return true;
    final age =
        DateTime.now().millisecondsSinceEpoch - (catalog['fetchedAtMs'] as int);
    final expiry = catalog['capabilityRefreshIncomplete'] == true
        ? const Duration(minutes: 5)
        : const Duration(days: 1);
    return age < 0 || age > expiry.inMilliseconds;
  }

  List<_Option> _modelOptions(Object? data) => [
    for (final model in _entryObjects(data))
      if (_entryString(model['id']) case final id?)
        (id: id, label: _entryString(model['label']) ?? id, description: id),
  ];

  Future<void> _loadModels({bool force = false}) async {
    if (!mounted || _provider.isEmpty) return;
    final provider = _provider;
    final base = _baseUrl;
    final request = ++_catalogRequest;
    bool current() =>
        mounted && _catalogRequest == request && _provider == provider;
    setState(() {
      _modelNote = null;
      _fetching = force;
      if (!force) {
        _knownModels = const [];
        _catalog = null;
      }
    });
    try {
      final cached = await _readCatalog(provider, base);
      if (!current()) return;
      setState(() => _catalog = cached);
    } catch (_) {
      if (current()) setState(() => _modelNote = '模型列表缓存读取失败');
    }

    if (!current()) return;
    try {
      final known = await Bridge.call('ai_list_models', {'provider': provider});
      if (!current()) return;
      setState(() => _knownModels = _modelOptions(known));
    } catch (_) {
      if (!current()) return;
      setState(() => _reply = '模型列表加载失败');
    }

    if (!_hasKey || (!force && !_stale(_catalog))) return;
    setState(() => _fetching = true);
    try {
      final result =
          await Bridge.call('ai_fetch_models', {'provider': provider}) as Json;
      if (!current()) return;
      setState(() => _catalog = result);
      await _preferences.setString(
        _cacheKey(provider),
        jsonEncode({...result, 'catalogVersion': _catalogVersion}),
      );
      if (current()) await _reloadConfig();
    } catch (_) {
      if (current()) setState(() => _modelNote = '模型列表刷新失败');
    } finally {
      if (current()) setState(() => _fetching = false);
    }
  }

  void _selectProvider(String provider) => _operate(() async {
    await Bridge.call('ai_set_provider', {'provider': provider});
    await _reloadConfig();
    await _loadModels();
    return null;
  });

  void _saveBase() {
    final provider = _provider;
    final base = _base.text.trim();
    _operate(() async {
      await Bridge.call('ai_set_base_url', {
        'provider': provider,
        'baseUrl': base,
      });
      await _reloadConfig();
      await _loadModels();
      return '接口地址已保存';
    });
  }

  void _saveKey() {
    final provider = _provider;
    final key = _key.text.trim();
    _operate(() async {
      await Bridge.call('ai_set_api_key', {'provider': provider, 'key': key});
      if (mounted) _key.clear();
      await _preferences.remove(_cacheKey(provider));
      await _reloadConfig(openAiKeyChanged: provider == 'openai');
      await _loadModels(force: true);
      return 'API Key 已保存';
    });
  }

  Widget _providerSection() => Column(
    key: isPhoneDevice ? _providerPane : null,
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      const Padding(
        padding: EdgeInsets.only(bottom: 24),
        child: Text('用于选歌与对话的 AI 服务', style: TextStyle(color: muted)),
      ),
      Padding(
        padding: const EdgeInsets.only(bottom: 20),
        child: Text(
          _hasKey ? '已配置 · ${_active?['label']}' : '未配置，添加 API Key 后即可使用',
          style: const TextStyle(
            color: ink,
            fontSize: 18,
            fontWeight: FontWeight.w500,
          ),
        ),
      ),
      const Divider(height: .5, thickness: .5, color: _entryRule),
      const SizedBox(height: 24),
      _entryLabel('服务商'),
      const SizedBox(height: 4),
      _EntryDropdown(
        label: _active?['label'] as String? ?? '选择服务商',
        current: _provider,
        fullWidth: true,
        options: [
          for (final provider in _entryObjects(_config['providers']))
            (
              id: provider['id'] as String,
              label: provider['label'] as String,
              description:
                  "${provider['hasKey'] == true ? "API Key：${provider['keyPreview'] ?? '已填写'}" : '未填写 API Key'} · ${provider['model']}",
            ),
        ],
        onSelected: _busy || _fetching ? null : _selectProvider,
      ),
      if (_provider == 'custom') ...[
        const SizedBox(height: 22),
        _entryTextField(
          _base,
          label: '接口地址',
          hint: '输入 OpenAI 兼容的 Base URL',
          onChanged: (_) => setState(() {}),
        ),
        Align(
          alignment: Alignment.centerLeft,
          child: _EntryPress(
            label: '保存地址',
            onTap:
                _base.text.trim().isNotEmpty &&
                    _base.text.trim() != _baseUrl &&
                    !_busy &&
                    !_fetching
                ? _saveBase
                : null,
            child: const Text('保存地址'),
          ),
        ),
      ],
    ],
  );

  String _modelDetail(List<_Option> options) {
    if (_fetching) return '正在从服务商获取模型列表…';
    final catalog = _catalog;
    if (catalog == null) {
      if (_modelNote case final note?) return '内置列表 · $note';
      return _hasKey ? '内置列表' : '填写 API Key 后可获取服务商的最新模型';
    }
    final timestamp = catalog['fetchedAtMs'] as int?;
    return [
      timestamp == null
          ? '服务商模型列表'
          : '服务商模型列表 · 更新于 ${_catalogDate(timestamp)}',
      if (options.isEmpty)
        '没有可选模型'
      else if (_model.isNotEmpty &&
          !options.any((option) => option.id == _model))
        '当前模型不在可选列表中',
      if (_modelNote case final note?)
        note
      else if (catalog['capabilityRefreshIncomplete'] == true)
        '部分能力资料暂未更新',
    ].join(' · ');
  }

  Widget _modelSection() {
    final catalog = _catalog;
    final available = catalog == null
        ? _knownModels
        : _modelOptions(catalog['models']);
    final options = [
      if (_provider != 'openai' &&
          _model.isNotEmpty &&
          !available.any((option) => option.id == _model))
        (id: _model, label: _model, description: '当前自定义模型'),
      ...available,
    ];
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const SizedBox(height: 22),
        Row(
          children: [
            Expanded(child: _entryLabel('模型')),
            Flexible(
              flex: 3,
              child: Align(
                alignment: Alignment.centerRight,
                child: _EntryPress(
                  label: '刷新模型与能力',
                  onTap: _hasKey && !_fetching && !_busy
                      ? () => _loadModels(force: true)
                      : null,
                  padding: EdgeInsets.zero,
                  child: Text(
                    _fetching ? '获取中…' : '刷新模型与能力',
                    style: const TextStyle(fontSize: 13),
                  ),
                ),
              ),
            ),
          ],
        ),
        const SizedBox(height: 4),
        if (_active != null) ...[
          _EntryDropdown(
            label: _model.isEmpty ? '选择模型' : _model,
            current: _model,
            options: options,
            fullWidth: true,
            onSelected: _busy || _fetching
                ? null
                : (model) => _operate(() async {
                    await Bridge.call('ai_set_model', {
                      'provider': _provider,
                      'model': model,
                    });
                    await _reloadConfig();
                    return null;
                  }),
          ),
          Padding(
            padding: const EdgeInsets.only(top: 6),
            child: _entryHint(_modelDetail(available)),
          ),
          const SizedBox(height: 22),
          _reasoningSection(_active!),
        ],
      ],
    );
  }

  Widget _reasoningSection(Json provider) {
    final source = _entryString(provider['reasoningSource']);
    final selected = _entryString(provider['reasoningEffort']) ?? 'default';
    final options =
        (provider['reasoningOptions'] as List?)?.whereType<String>() ??
        const <String>[];
    final description = switch (source) {
      'provider_metadata' => '服务商返回的档位',
      'official_catalog' => 'OpenAI 官方模型目录',
      'official_documentation' => 'DeepSeek 官方文档',
      'offline_fallback' => '内置兼容配置',
      _ => null,
    };
    final updated = provider['reasoningFetchedAtMs'] as int?;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        _entryLabel('思考强度'),
        const SizedBox(height: 4),
        if (options.isEmpty)
          _entryHint(
            _fetching
                ? '正在查询此模型的思考强度…'
                : !_hasKey
                ? '配置 API Key 后可查询模型能力'
                : source == 'provider_metadata'
                ? '服务商未提供可选择的思考档位'
                : '在线资料尚未确认此模型的可选档位，将使用服务商默认值',
          )
        else ...[
          _EntryDropdown(
            label: _effortLabel(selected),
            current: selected,
            fullWidth: true,
            options: [
              for (final effort in options)
                (id: effort, label: _effortLabel(effort), description: null),
            ],
            onSelected: _busy || _fetching
                ? null
                : (effort) => _operate(() async {
                    await Bridge.call('ai_set_reasoning_effort', {
                      'provider': _provider,
                      'effort': effort,
                    });
                    await _reloadConfig();
                    return null;
                  }),
          ),
          if (description != null)
            _entryHint(
              updated == null || updated <= 0
                  ? description
                  : '$description · ${_catalogDate(updated)}',
            ),
        ],
      ],
    );
  }

  Widget _connection({required bool landscape}) => Column(
    key: isPhoneDevice ? _connectionPane : null,
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      SizedBox(height: landscape ? 10 : 22),
      _entryTextField(
        _key,
        label: 'API Key',
        hint: '输入 API Key',
        secret: true,
        onChanged: (_) => setState(() {}),
      ),
      const SizedBox(height: 20),
      _EntryPress(
        label: '保存',
        height: 50,
        radius: 8,
        color: ink,
        foreground: Colors.black,
        onTap:
            _key.text.trim().isNotEmpty &&
                _active != null &&
                !_busy &&
                !_fetching
            ? _saveKey
            : null,
        child: const Text('保存'),
      ),
      const SizedBox(height: 8),
      _EntryPress(
        label: '测试连接',
        height: 50,
        onTap: _hasKey && !_busy
            ? () => _operate(() async => await Bridge.call('ai_ping') as String)
            : null,
        child: const Text('测试连接'),
      ),
      const SizedBox(height: 24),
      _entryLabel('连接结果'),
      const SizedBox(height: 12),
      _entryLabel(_busy ? '正在处理…' : _reply ?? '保存后可测试连接'),
    ],
  );

  Widget _liveModelPicker() {
    final model = _liveModel ?? assistantDefaultLiveModel;
    final models = _liveModels;
    final options = {
      model,
      if (models == null) assistantDefaultLiveModel,
      ...?models,
    };
    final note =
        _liveModelNote ??
        switch (models) {
          null when !_hasKey => '填写 OpenAI API Key 后可获取通话模型',
          null when _model.isEmpty => '请先选择执行任务的聊天模型',
          [] => '当前账号未返回可选通话模型',
          final List<String> ids when !ids.contains(model) =>
            '当前选择未出现在账号的模型列表中',
          _ => null,
        };
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Row(
          children: [
            Expanded(child: _entryLabel('通话模型')),
            Flexible(
              flex: 3,
              child: Align(
                alignment: Alignment.centerRight,
                child: _EntryPress(
                  label: '刷新通话模型',
                  onTap:
                      _hasKey &&
                          _model.isNotEmpty &&
                          !_fetchingLiveModels &&
                          !_busy
                      ? () => _loadLiveModels(force: true)
                      : null,
                  padding: EdgeInsets.zero,
                  child: Text(
                    _fetchingLiveModels ? '获取中…' : '刷新通话模型',
                    style: const TextStyle(fontSize: 13),
                  ),
                ),
              ),
            ),
          ],
        ),
        const SizedBox(height: 4),
        _EntryDropdown(
          label: model,
          current: model,
          fullWidth: true,
          options: [
            for (final id in options)
              (
                id: id,
                label: id,
                description: id == assistantDefaultLiveModel ? '默认模型' : null,
              ),
          ],
          onSelected: _busy || options.length < 2
              ? null
              : (value) => _operate(() async {
                  await assistantSetLiveModel(value);
                  if (mounted) setState(() => _liveModel = value);
                  return null;
                }),
        ),
        if (note != null)
          Padding(
            padding: const EdgeInsets.only(top: 8),
            child: _entryHint(note),
          ),
      ],
    );
  }

  Widget _liveVoice() {
    final app = widget.app;
    final enabled = app.pref('liveVoiceEnabled', true);
    final preferred = app.pref('liveVoiceVoice', 'marin');
    final voice = _liveVoices.contains(preferred) ? preferred : 'marin';
    String label(String text) => '${text[0].toUpperCase()}${text.substring(1)}';
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const SizedBox(height: 28),
        const Divider(height: .5, thickness: .5, color: _entryRule),
        const SizedBox(height: 20),
        _entryToggle(
          'GPT-Live 实时通话',
          enabled,
          _busy
              ? null
              : (value) => _operate(() async {
                  await app.setPref('liveVoiceEnabled', value);
                  return null;
                }),
          subtitle: '共用上方 OpenAI API Key，任务由当前聊天模型执行',
        ),
        if (enabled) ...[
          const SizedBox(height: 16),
          _liveModelPicker(),
          const SizedBox(height: 16),
          _entryLabel('通话音色'),
          const SizedBox(height: 4),
          _EntryDropdown(
            label: label(voice),
            current: voice,
            fullWidth: true,
            options: [
              for (final voice in _liveVoices)
                (
                  id: voice,
                  label: label(voice),
                  description: voice == 'marin' ? '默认音色' : null,
                ),
            ],
            onSelected: _busy
                ? null
                : (value) => _operate(() async {
                    await app.setPref('liveVoiceVoice', value);
                    return null;
                  }),
          ),
          Padding(
            padding: const EdgeInsets.only(top: 8),
            child: _entryHint(
              '通话模型和音色将在下次通话生效。需要当前 OpenAI 账号支持 GPT-Live，通话单独计费。',
            ),
          ),
        ],
      ],
    );
  }

  @override
  Widget build(BuildContext context) => _EntrySurface(
    title: '服务商与模型',
    coverSource: widget.app.playlists.firstOrNull?.cover,
    onBack: widget.app.back,
    body: LayoutBuilder(
      builder: (context, viewport) {
        final landscape = phoneLandscape(context);
        final wide = landscape
            ? _splitEntryColumns(context, viewport.maxWidth)
            : viewport.maxWidth >= 688;
        final provider = [
          if (phoneLayout(context)) SizedBox(height: landscape ? 10 : 18),
          _providerSection(),
          _modelSection(),
        ];
        final connection = [
          _connection(landscape: landscape),
          if (_provider == 'openai' && _model.isNotEmpty) _liveVoice(),
        ];
        if (!wide) {
          return Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [...provider, ...connection],
          );
        }
        return Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Expanded(child: Column(children: provider)),
            SizedBox(width: landscape ? 24 : 48),
            Expanded(child: Column(children: connection)),
          ],
        );
      },
    ),
  );
}
