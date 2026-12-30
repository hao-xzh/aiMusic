part of '../assistant.dart';

class _Dictation extends ChangeNotifier {
  _Dictation(this.app);

  final Pipo app;
  final _speech = SpeechToText();
  Completer<void>? _capture;
  Future<void>? _releasing;
  bool _activating = false;
  bool _initialized = false;
  Future<bool>? _initializing;
  int _generation = 0;
  bool busy = false;
  bool _accept = false;
  String? status;
  ValueChanged<String>? _onText;

  // The recognizer can be cancelled while activation or listen is in flight.
  // Retire the same token only after that start and the native stop complete.
  Future<void> _releaseCapture(Future<void> Function()? finish) {
    final token = _capture!;
    _capture = null;
    return _releasing = token.future
        .then<void>((_) async {
          try {
            if (finish != null) await finish();
          } finally {
            await app.voiceCaptureChanged(token, active: false, live: false);
          }
        })
        .whenComplete(() {
          _releasing = null;
        });
  }

  Future<void> _cancelSpeech() async {
    try {
      await _speech.cancel();
    } on Exception {
      // The system recognizer may already have stopped on an interruption.
    }
  }

  void _state(String? text, {required bool listening}) {
    if (!_accept) _onText = null;
    status = text;
    busy = listening;
    notifyListeners();
  }

  Future<void> start(ValueChanged<String> onText) async {
    if (busy) return;
    final session = ++_generation;
    if (_capture != null || _releasing != null) {
      _accept = false;
      await (_capture != null ? _releaseCapture(_cancelSpeech) : _releasing);
      if (session != _generation) return;
    }
    _accept = true;
    _onText = onText;
    _state('正在启动语音输入…', listening: true);
    try {
      if (!_initialized) {
        final initialization = _initializing ??= _speech
            .initialize(
              onStatus: (status) {
                if (_activating) return;
                // A final transcript can arrive before iOS restores the audio
                // session. Only "done" follows native teardown.
                if (status == SpeechToText.doneStatus && _capture != null) {
                  unawaited(_releaseCapture(null));
                }
                if (!_accept) return;
                if (status == SpeechToText.listeningStatus) {
                  _state('正在听，点麦克风结束', listening: true);
                } else if (status == SpeechToText.doneStatus) {
                  _state(null, listening: false);
                }
              },
              onError: (error) {
                if (_activating) return;
                if (_capture != null) unawaited(_releaseCapture(_cancelSpeech));
                if (!_accept) return;
                final message = switch (error.errorMsg) {
                  'error_permission' => '未获得麦克风权限，可以继续输入文字',
                  'error_no_match' || 'error_speech_timeout' => '没有听清，请重试或直接输入',
                  'error_network' ||
                  'error_network_timeout' => '语音服务连接失败，请重试或直接输入',
                  _ => '无法启用语音输入，可以继续输入文字',
                };
                _accept = false;
                _state(message, listening: false);
              },
            )
            .whenComplete(() {
              _initializing = null;
            });
        _initialized = await initialization;
      }
      if (session != _generation || !_accept) return;
      if (!_initialized) {
        _accept = false;
        _state('未获得语音识别或麦克风权限，可以继续输入文字', listening: false);
        return;
      }
      // Only iOS speech recognition replaces the app's music session.
      // Android's focus plugin observes the system recognizer directly.
      final token = Platform.isIOS && isPhoneDevice
          ? (_capture = Completer<void>())
          : null;
      try {
        if (token != null) {
          _activating = true;
          await app.voiceCaptureChanged(token, active: true, live: false);
          _activating = false;
          if (session != _generation || _capture != token) return;
        }
        await _speech.listen(
          listenOptions: SpeechListenOptions(
            partialResults: true,
            listenMode: ListenMode.dictation,
          ),
          onResult: (result) {
            if (session != _generation || !_accept) return;
            final text = result.recognizedWords.trim();
            if (text.isNotEmpty) _onText?.call(text);
            if (result.finalResult) {
              _accept = false;
              _state(text.isEmpty ? '没有听清，请重试或直接输入' : null, listening: false);
            }
          },
        );
      } finally {
        _activating = false;
        token?.complete();
      }
      // iOS can return false without an error callback (e.g. no input node).
      // The Dart plugin discards that return value but forwards "listening".
      if (token != null && _capture == token && !_speech.isListening) {
        await _startFailed(session);
      }
    } on Exception {
      await _startFailed(session);
    }
  }

  Future<void> _startFailed(int session) async {
    if (session != _generation) return;
    if (_capture != null) await _releaseCapture(_cancelSpeech);
    if (session != _generation || !_accept) return;
    _accept = false;
    _state('无法启用语音输入，可以继续输入文字', listening: false);
  }

  Future<void> stop() async {
    if (!busy) return;
    if (!_initialized || _activating) return cancel();
    final session = _generation;
    _state('正在识别…', listening: false);
    try {
      if (_capture != null) {
        await _releaseCapture(_speech.stop);
      } else {
        await _speech.stop();
      }
    } on Exception {
      if (session != _generation) return;
      _accept = false;
      _state('无法完成语音输入，可以继续输入文字', listening: false);
    }
  }

  Future<void> cancel() async {
    _generation++;
    if (!_accept && _capture == null) {
      if (_releasing != null) await _releasing;
      return;
    }
    _accept = false;
    _state(null, listening: false);
    if (_initialized) {
      if (_capture != null) {
        await _releaseCapture(_activating ? null : _cancelSpeech);
      } else if (_releasing != null) {
        await _releasing;
      } else {
        await _cancelSpeech();
      }
    }
  }
}

typedef _VoiceFrame = ({List<double> waveform, double energy});

enum _CallPhase { idle, connecting, connected, closing }

class _LiveCall extends ChangeNotifier with WidgetsBindingObserver {
  _LiveCall(this.owner);

  final _Assistant owner;
  static const _pcm = MethodChannel('pipo/voice');
  static const _endpoint = 'wss://api.openai.com/v1/live/sessions';
  static const _sampleRate = 24000;

  _CallPhase phase = _CallPhase.idle;
  final activity = ValueNotifier(false);
  bool dockRight = true;
  double dockHeight = .18;
  WebSocket? _socket;
  StreamSubscription<dynamic>? _events;
  HttpClient? _http;
  Future<void>? _captureJob;
  Object? _captureToken;
  StreamSubscription<Uint8List>? _mic;
  StreamSubscription<RecordState>? _micState;
  AudioRecorder? _recorder;
  Timer? _deadline, _seconds, _voiceFlush, _delegationDebounce;
  int _generation = 0;
  int _nativeQueue = 0;
  final _elapsed = Stopwatch();
  bool captions = true;
  bool _phoneCall = false;
  bool? _speaker;
  bool _speakerChanging = false;
  String? notice;
  String _spoken = '';
  String _heard = '';
  String _lastArchivedInput = '';
  int _lastArchivedAt = 0;
  String caption = '';
  final frame = ValueNotifier<_VoiceFrame>((waveform: const [], energy: 0));
  int _lastFrameAt = 0;
  int _outputAt = 0;
  final _accepted = <String>{};
  final _delegations = <String>[];
  final _waiting = <({String id, String text, bool recordUser})>[];
  String? _submitting;

  bool get active => phase != _CallPhase.idle;
  bool get connected => phase == _CallPhase.connected;
  bool get canToggleSpeaker => _speaker != null;
  bool get speaker => _speaker == true;
  int get seconds => _elapsed.elapsed.inSeconds;

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.paused ||
        state == AppLifecycleState.detached) {
      _interrupted(_generation, '语音连接已中断，请重新拨打');
    }
  }

  Future<void> begin() async {
    if (active) return;
    final session = ++_generation;
    phase = _CallPhase.connecting;
    activity.value = true;
    notice = null;
    caption = '';
    _heard = '';
    _lastArchivedInput = '';
    _lastArchivedAt = 0;
    _spoken = '';
    _accepted.clear();
    _delegations.clear();
    owner.addListener(_submitWaiting);
    _elapsed.reset();
    _outputAt = 0;
    frame.value = (waveform: const [], energy: 0);
    _lastFrameAt = 0;
    _phoneCall = isPhoneDevice;
    _speakerChanging = false;
    _speaker = !_phoneCall && Platform.isIOS ? false : null;
    if (_phoneCall) WidgetsBinding.instance.addObserver(this);
    notifyListeners();
    final recorder = AudioRecorder();
    _recorder = recorder;
    try {
      if (!await owner.configured(liveOnly: true)) {
        throw const _AssistantFailure('请先在 AI 设置中启用 OpenAI 并填写 API Key');
      }
      if (session != _generation) return;
      if (!await recorder.hasPermission()) {
        throw const _AssistantFailure('未获得麦克风权限，可以继续输入文字');
      }
      if (session != _generation) return;
      final credentials = _json(await Bridge.call('ai_live_credentials'));
      final key = _string(credentials['apiKey']);
      if (key.isEmpty ||
          key.codeUnits.any((value) => value < 33 || value > 126)) {
        throw const _AssistantFailure('请先在 AI 设置中填写有效的 OpenAI API Key');
      }
      if (session != _generation) return;
      final client = HttpClient()
        ..connectionTimeout = const Duration(seconds: 12);
      _http = client;
      final socket = await WebSocket.connect(
        _endpoint,
        headers: {'Authorization': 'Bearer $key'},
        customClient: client,
      ).timeout(const Duration(seconds: 12));
      if (session != _generation) {
        await socket.close();
        return;
      }
      _socket = socket;
      _events = socket.listen(
        (value) => _onEvent(value, session),
        onError: (Object _) => _interrupted(session, '语音连接已中断，请重新拨打'),
        onDone: () => _interrupted(session, '实时通话已断开'),
      );
      _deadline = Timer(
        const Duration(seconds: 12),
        () => _interrupted(session, '连接实时通话超时，请重新拨打'),
      );
      await owner.ready;
      if (session != _generation) return;
      final recent = owner.messages.reversed.take(20).toList().reversed;
      _send({
        'type': 'session.start',
        'session': {
          'model': 'gpt-live-1.1',
          'instructions': '${owner.persona}\n$_livePrompt',
          'input': [
            _voiceMessage('user', '当前应用背景：${_limited(owner._userFacts, 650)}'),
            if (isDesktop)
              _voiceMessage(
                'user',
                '音乐偏好参考：${jsonEncode(owner.app.recommendationContext)}',
              ),
            for (final message in recent)
              if (message.text.isNotEmpty)
                _voiceMessage(message.role, _limited(message.text, 400)),
            _voiceMessage('user', '【应用事件：新语音通话接通】以上是接通前的背景和聊天记录。本次通话从这里开始。'),
          ],
          'audio': {
            'format': {'type': 'audio/pcm', 'rate': _sampleRate},
            'output': {'voice': owner.app.pref('liveVoiceVoice', 'marin')},
          },
          'delegation': {'type': 'client'},
        },
      });
    } on _AssistantFailure catch (error) {
      _interrupted(session, error.message);
    } on Exception {
      _interrupted(session, '实时通话失败，请检查 Live 权限、地址和余额');
    }
  }

  Future<void> _capture(int session) async {
    final recorder = _recorder;
    if (recorder == null) return;
    try {
      if (_phoneCall) {
        final token = _captureToken = Object();
        await owner.app.voiceCaptureChanged(token, active: true, live: true);
        if (session != _generation) return;
        // A focus loss can pause the recorder without closing the PCM stream.
        // Ignore the initial stop before this recording has started.
        var started = false;
        _micState = recorder.onStateChanged().listen((state) {
          if (state == RecordState.record) {
            started = true;
          } else if (state == RecordState.pause ||
              (started && state == RecordState.stop)) {
            _interrupted(session, '麦克风连接已中断，请重新拨打');
          }
        }, onError: (Object _) => _interrupted(session, '麦克风连接已中断，请重新拨打'));
      }
      final stream = await recorder.startStream(
        RecordConfig(
          encoder: AudioEncoder.pcm16bits,
          sampleRate: _sampleRate,
          numChannels: 1,
          echoCancel: true,
          noiseSuppress: true,
          androidConfig: _phoneCall
              ? const AndroidRecordConfig(
                  audioManagerMode: AudioManagerMode.modeInCommunication,
                  audioSource: AndroidAudioSource.voiceCommunication,
                )
              : const AndroidRecordConfig(),
          // Clearing a speaker override must be able to return to the receiver.
          iosConfig: _phoneCall
              ? const IosRecordConfig(
                  categoryOptions: [
                    IosAudioCategoryOption.allowBluetooth,
                    IosAudioCategoryOption.allowBluetoothA2DP,
                  ],
                )
              : const IosRecordConfig(),
        ),
      );
      if (session != _generation) return;
      _mic = stream.listen((bytes) {
        if (session != _generation || !connected || bytes.isEmpty) return;
        if (_socket?.readyState != WebSocket.open) {
          _interrupted(session, '语音连接已中断，请重新拨打');
          return;
        }
        _send({
          'type': 'session.input_audio.append',
          'audio': base64Encode(bytes),
        });
        if (DateTime.now().millisecondsSinceEpoch - _outputAt > 150) {
          _visualize(bytes);
        }
      }, onError: (Object _) => _interrupted(session, '麦克风连接已中断，请重新拨打'));
      if (_phoneCall) {
        _pcm.setMethodCallHandler((call) async {
          if (call.method == 'route') {
            _routeChanged(session, call.arguments as bool?);
          }
        });
        try {
          _routeChanged(session, await _pcm.invokeMethod<bool>('route'));
        } on PlatformException {
          // An unavailable device selector must not end a working call.
          _routeChanged(session, null);
        }
        if (session != _generation) return;
        _markConnected();
        if (session == _generation) _events?.resume();
      }
    } on Exception {
      _interrupted(session, '无法启动麦克风，可以继续输入文字');
    }
  }

  void _markConnected() {
    _deadline?.cancel();
    _elapsed.start();
    phase = _CallPhase.connected;
    _seconds = Timer.periodic(
      const Duration(seconds: 1),
      (_) => notifyListeners(),
    );
    notifyListeners();
  }

  void _onEvent(Object? value, int session) {
    if (session != _generation || value is! String) return;
    try {
      final event = _json(jsonDecode(value));
      switch (event['type']) {
        case 'session.started' when phase == _CallPhase.connecting:
          if (_phoneCall) {
            // Apply backpressure to the socket until speech can be sent and
            // played. Keep the connection deadline until the mic is ready.
            _events?.pause();
          } else {
            _markConnected();
          }
          _captureJob = _capture(session);
        case 'session.output_audio.delta' when connected:
          final encoded = _string(event['delta']);
          if (encoded.isEmpty) return;
          final samples = base64Decode(encoded);
          if (samples.length.isOdd) throw const FormatException();
          _outputAt = DateTime.now().millisecondsSinceEpoch;
          _visualize(samples);
          unawaited(_write(samples, session));
        case 'session.input_transcript.delta' when connected:
          final delta = event['delta'];
          if (delta is! String) return;
          _heard = _limited(_heard + delta, 8000);
          _scheduleVoiceFlush(session);
          _scheduleDelegation(session);
        case 'session.output_transcript.delta' when connected:
          final delta = event['delta'];
          if (delta is! String) return;
          if (_delegations.isEmpty && _heard.trim().isNotEmpty) {
            _flushUser();
          }
          _spoken = _limited(_spoken + delta, 8000);
          caption = _spoken;
          _scheduleVoiceFlush(session);
          notifyListeners();
        case 'session.delegation.created' when connected:
          final id = _string(_json(event['delegation'])['id']);
          if (id.isEmpty || !_accepted.add(id)) return;
          _delegations.add(id);
          _scheduleDelegation(session);
        case 'session.closed':
          unawaited(_close(noticeText: '语音服务已结束通话', sendClose: false));
        case 'error':
          _interrupted(session, '实时通话失败，请检查 Live 权限、地址和余额');
      }
    } on FormatException {
      _interrupted(session, '语音服务返回了无法识别的数据，请检查 Live 地址');
    }
  }

  void _scheduleDelegation(int session) {
    final hasRecentInput =
        DateTime.now().millisecondsSinceEpoch - _lastArchivedAt < 2400;
    if (_delegations.isEmpty || (_heard.trim().isEmpty && !hasRecentInput)) {
      return;
    }
    _delegationDebounce?.cancel();
    _delegationDebounce = Timer(const Duration(milliseconds: 380), () {
      if (session != _generation || !connected || _delegations.isEmpty) return;
      final current = _heard.trim();
      final text = current.isEmpty ? _lastArchivedInput : current;
      if (text.isEmpty) return;
      _waiting.add((
        id: _delegations.removeAt(0),
        text: text,
        recordUser: current.isNotEmpty,
      ));
      _heard = '';
      _lastArchivedInput = '';
      _lastArchivedAt = 0;
      _submitWaiting();
    });
  }

  void _submitWaiting() {
    if (!connected ||
        _waiting.isEmpty ||
        _submitting != null ||
        owner.pending ||
        owner.starting ||
        owner._checkpoint != null) {
      return;
    }
    final session = _generation;
    final request = _waiting.first;
    _submitting = request.id;
    unawaited(
      owner
          .submit(
            request.text,
            fromCall: true,
            recordUser: request.recordUser,
            delegationId: request.id,
            onAccepted: () {
              if (session != _generation) return;
              _waiting.removeAt(0);
              _submitting = null;
            },
          )
          .whenComplete(() {
            if (session == _generation && _submitting == request.id) {
              _submitting = null;
            }
          }),
    );
  }

  void _scheduleVoiceFlush(int session) {
    _voiceFlush?.cancel();
    _voiceFlush = Timer(const Duration(milliseconds: 1400), () {
      if (session != _generation) return;
      if (_delegations.isEmpty) _flushUser();
      _flushReply();
    });
  }

  void _flushUser() {
    final text = _heard.trim();
    _heard = '';
    if (text.isEmpty) return;
    _lastArchivedInput = text;
    _lastArchivedAt = DateTime.now().millisecondsSinceEpoch;
    unawaited(owner.addVoiceTurn('user', text));
  }

  void _flushReply() {
    final text = _spoken.trim();
    _spoken = '';
    if (text.isNotEmpty) unawaited(owner.addVoiceTurn('assistant', text));
  }

  void _visualize(Uint8List bytes) {
    final now = _elapsed.elapsedMilliseconds;
    if (bytes.length < 4 || now - _lastFrameAt < 33) return;
    _lastFrameAt = now;
    final data = ByteData.sublistView(bytes);
    final length = bytes.length ~/ 2;
    var squares = 0.0;
    final waveform = List<double>.generate(32, (index) {
      final sample =
          data.getInt16(2 * (index * length ~/ 32), Endian.little) / 32768;
      squares += sample * sample;
      return sample;
    });
    frame.value = (
      waveform: waveform,
      energy: (math.sqrt(squares / waveform.length) * 4).clamp(0.0, 1.0),
    );
  }

  Future<void> _write(Uint8List samples, int session) async {
    if (_nativeQueue > 80) {
      _interrupted(session, '语音播放已中断，请重新拨打');
      return;
    }
    _nativeQueue++;
    try {
      await _pcm.invokeMethod<void>('write', {
        'pcm': samples,
        'sampleRate': _sampleRate,
      });
    } on Exception {
      _interrupted(session, '无法播放实时语音，请重新拨打');
    } finally {
      _nativeQueue--;
    }
  }

  void typedTask(String text) {
    if (!connected) return;
    _send({
      'type': 'session.thinking.append',
      'delegation_id': null,
      'content': '用户在同一聊天页输入了：${_limited(text, 240)}。该要求已经交给后台。',
    });
  }

  void deliver(String content, String? delegationId) {
    if (!connected || content.trim().isEmpty) return;
    _send({
      'type': 'session.commentary.append',
      'delegation_id': delegationId,
      'content': _limited(content, 400),
    });
  }

  void _send(Json event) => _socket?.add(jsonEncode(event));

  Future<void> end({bool saveTranscript = true}) => _close(
    noticeText: saveTranscript ? '通话已结束，任务会继续执行' : '通话已结束',
    saveTranscript: saveTranscript,
  );

  void _interrupted(int session, String message) {
    if (session == _generation && active) {
      unawaited(_close(noticeText: message, sendClose: false));
    }
  }

  Future<void> _close({
    required String noticeText,
    bool sendClose = true,
    bool saveTranscript = true,
  }) async {
    if (!active || phase == _CallPhase.closing) return;
    _generation++;
    phase = _CallPhase.closing;
    if (_phoneCall) {
      WidgetsBinding.instance.removeObserver(this);
      _pcm.setMethodCallHandler(null);
    }
    owner.removeListener(_submitWaiting);
    _deadline?.cancel();
    _seconds?.cancel();
    _voiceFlush?.cancel();
    _delegationDebounce?.cancel();
    _elapsed.stop();
    final recorder = _recorder;
    final captureJob = _captureJob;
    final captureToken = _captureToken;
    final mic = _mic;
    final micState = _micState;
    final events = _events;
    final socket = _socket;
    final client = _http;
    _http = null;
    _captureJob = null;
    _captureToken = null;
    _recorder = null;
    _mic = null;
    _micState = null;
    _events = null;
    if (sendClose && socket?.readyState == WebSocket.open) {
      _send({'type': 'session.close'});
    }
    _socket = null;
    if (saveTranscript) {
      for (final request in _waiting) {
        if (request.recordUser) {
          unawaited(owner.addVoiceTurn('user', request.text));
        }
      }
      _flushUser();
      _flushReply();
    } else {
      _heard = '';
      _spoken = '';
    }
    _waiting.clear();
    _submitting = null;
    notifyListeners();
    final silence = _pcm.invokeMethod<void>('stop').catchError((Object _) {});
    Future<void> releaseAudio() async {
      try {
        if (_phoneCall) {
          // The recorder restores the pre-call mode as it stops. Flush the
          // final samples before that change can move them to another output.
          await silence;
          await _releaseCapture(mic, captureJob, recorder);
        } else {
          await Future.wait<void>([
            _releaseCapture(mic, captureJob, recorder),
            silence,
          ]);
        }
      } finally {
        if (captureToken != null) {
          await owner.app.voiceCaptureChanged(
            captureToken,
            active: false,
            live: true,
          );
        }
      }
    }

    try {
      await Future.wait<void>([
        releaseAudio(),
        if (micState != null) micState.cancel(),
        if (events != null) events.cancel(),
        if (socket != null)
          socket.close().timeout(const Duration(seconds: 2)).then<void>((_) {}),
      ]);
    } on Exception {
      // A disconnected recorder, socket or route can already be gone.
    } finally {
      client?.close(force: true);
      frame.value = (waveform: const [], energy: 0);
      notice = noticeText;
      phase = _CallPhase.idle;
      activity.value = false;
      notifyListeners();
    }
  }

  Future<void> _releaseCapture(
    StreamSubscription<Uint8List>? microphone,
    Future<void>? starting,
    AudioRecorder? recorder,
  ) async {
    try {
      await starting;
      await microphone?.cancel();
      // Wait for native capture teardown before music resumes. In particular,
      // Android dispose alone only requests an asynchronous stop.
      if (_phoneCall && starting != null) await recorder?.stop();
    } on Exception {
      // The recording stream may have ended after an interruption.
    } finally {
      await recorder?.dispose().catchError((Object _) {});
    }
  }

  // Null means the current route has no built-in speaker/receiver choice.
  void _routeChanged(int session, bool? value) {
    if (session != _generation || _speaker == value) return;
    _speaker = value;
    if (connected) notifyListeners();
  }

  Future<void> toggleSpeaker() async {
    if (!connected || !canToggleSpeaker || _speakerChanging) return;
    final session = _generation;
    _speakerChanging = true;
    try {
      final value = await _pcm.invokeMethod<bool>('speaker', {
        'enabled': !speaker,
      });
      _routeChanged(session, value);
    } on Exception {
      if (session == _generation) {
        notice = '无法切换通话音频设备';
        notifyListeners();
      }
    } finally {
      if (session == _generation) _speakerChanging = false;
    }
  }

  void toggleCaptions() {
    captions = !captions;
    notifyListeners();
  }
}

Json _voiceMessage(String role, String text) => {
  'role': role,
  'content': [
    {'type': role == 'assistant' ? 'output_text' : 'input_text', 'text': text},
  ],
};

const _livePrompt =
    '''
你是音乐播放器里的 Pipo。用中文自然简短地说话，沿用真实工具回执。
普通寒暄、简单解释可直接回应。需要播放、查找真实歌曲、记忆偏好或执行复杂任务时，
先生成 <|SpawnThinking|> 把请求交给当前播放器里的文本助手。
听歌、按场景推荐歌默认视为需要选歌并播放，用户明确只讨论时除外。
$_queuePrompt
只在后台成功回执确认后说操作完成。进度报告、草稿或澄清问题不等于完成。
用户说先别说话或补充条件时，让出话轮。停止播报和停止后台任务是两种操作。
''';
