part of '../assistant.dart';

const _chatBg = Color(0xff121720);
const _composerBg = Color(0xff171a21);
const _userBubble = Color(0xff293244);
const _chatInk = Color(0xfff2f4f8);
const _accent = Color(0xffc8c3ba);
const _actionInk = Color(0xff1b1815);
const _suggestions = ['来点有劲的', '我刚才听了什么', '放几首类似的'];
const _chatStyle = TextStyle(color: _chatInk, fontSize: 15, height: 23 / 15);

class AssistantPage extends StatefulWidget {
  const AssistantPage(this.app, {super.key, this.phone = false});
  final bool phone;

  final Pipo app;

  @override
  State<AssistantPage> createState() => _AssistantPageState();
}

// Keep the last line above the composer during layout. A metrics notification
// arrives after paint, which is one frame too late when the viewport shrinks.
class _ChatViewportPhysics extends ScrollPhysics {
  const _ChatViewportPhysics(this.following, {super.parent});
  final bool Function() following;

  @override
  _ChatViewportPhysics applyTo(ScrollPhysics? ancestor) =>
      _ChatViewportPhysics(following, parent: buildParent(ancestor));

  @override
  double adjustPositionForNewDimensions({
    required ScrollMetrics oldPosition,
    required ScrollMetrics newPosition,
    required bool isScrolling,
    required double velocity,
  }) {
    if (!isScrolling &&
        following() &&
        newPosition.viewportDimension < oldPosition.viewportDimension &&
        (newPosition.pixels - oldPosition.maxScrollExtent).abs() <= 2 &&
        newPosition.maxScrollExtent.isFinite) {
      return newPosition.maxScrollExtent;
    }
    return super.adjustPositionForNewDimensions(
      oldPosition: oldPosition,
      newPosition: newPosition,
      isScrolling: isScrolling,
      velocity: velocity,
    );
  }
}

class _AssistantPageState extends State<AssistantPage>
    with SingleTickerProviderStateMixin {
  static const _desktopInset = 12.0;
  static const _composerActionSize = 44.0;
  static const _composerInset = 4.0;
  late final _Assistant _owner;
  late int _inputEpoch;
  _Dictation get _dictation => _owner.dictation;
  final _input = TextEditingController();
  late final _composerChanges = Listenable.merge([_input, _dictation]);
  final _scroll = ScrollController();
  late final _phonePhysics = _ChatViewportPhysics(() => _follow);
  final _focus = FocusNode();
  AnimationController? _wake;
  bool _follow = true;
  bool _away = false;
  bool _canCall = false;
  bool _hadLive = false;
  bool _callMinimized = false;
  bool _presentingSetup = false;

  @override
  void initState() {
    super.initState();
    _owner = _assistant(widget.app);
    _inputEpoch = _owner._loadEpoch;
    if (!usesDesktopLayout && !widget.phone) {
      _wake = AnimationController(
        vsync: this,
        duration: const Duration(milliseconds: 1080),
      )..forward();
    }
    _owner.addListener(_changed);
    _owner.live.addListener(_liveChanged);
    widget.app.addListener(_preferencesChanged);
    _hadLive = _owner.live.active;
    unawaited(_refreshVoice());
    unawaited(_owner.resume());
    _followLatest();
  }

  @override
  void dispose() {
    _owner.removeListener(_changed);
    _owner.live.removeListener(_liveChanged);
    widget.app.removeListener(_preferencesChanged);
    unawaited(_dictation.cancel());
    _wake?.dispose();
    _input.dispose();
    _focus.dispose();
    _scroll.dispose();
    super.dispose();
  }

  bool _livePreference = true;
  bool _visitedAiSettings = false;
  int _voiceRequest = 0;

  void _preferencesChanged() {
    final page = widget.app.page;
    if ((usesDesktopLayout || widget.phone) &&
        page != PageId.chat &&
        _dictation.busy) {
      unawaited(_dictation.cancel());
    }
    if (page == PageId.aiSettings) _visitedAiSettings = true;
    if (_visitedAiSettings && page != PageId.chat) return;
    final enabled = widget.app.pref('liveVoiceEnabled', true);
    final refresh = _visitedAiSettings && enabled;
    _visitedAiSettings = false;
    if (refresh || enabled != _livePreference) {
      unawaited(_refreshVoice());
    }
  }

  Future<void> _refreshVoice() async {
    final request = ++_voiceRequest;
    _livePreference = widget.app.pref('liveVoiceEnabled', true);
    var available = false;
    if (_livePreference) {
      try {
        available = await _owner.configured(liveOnly: true);
      } on Exception {
        available = false;
      }
    }
    if (mounted && request == _voiceRequest) {
      setState(() => _canCall = _livePreference && available);
    }
  }

  void _liveChanged() {
    final active = _owner.live.active;
    if (_hadLive == active) return;
    _hadLive = active;
    _callMinimized = false;
    if (mounted) setState(() {});
    if (!active) _followLatest();
  }

  void _changed() {
    if (!mounted) return;
    if (_inputEpoch != _owner._loadEpoch) {
      _inputEpoch = _owner._loadEpoch;
      _input.clear();
    }
    setState(() {});
    if (_owner.needsSetup && !_presentingSetup) {
      _presentingSetup = true;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) unawaited(_showSettings());
      });
    }
    _followLatest();
  }

  Future<void> _showSettings() async {
    final themed = widget.phone || Platform.isWindows;
    final configure = await showDialog<bool>(
      context: context,
      builder: (context) {
        final dialog = AlertDialog(
          scrollable: themed,
          title: const Text('需要先配置 AI 服务'),
          content: const Text('选择 AI 服务商并填写 API Key 后，Pipo 就能根据你的口味选歌并播放。'),
          actions: [
            TextButton(
              onPressed: () => Navigator.of(context).pop(false),
              child: const Text('稍后'),
            ),
            if (themed)
              FilledButton(
                onPressed: () => Navigator.of(context).pop(true),
                child: const Text('去配置'),
              )
            else
              TextButton(
                onPressed: () => Navigator.of(context).pop(true),
                child: const Text('去配置'),
              ),
          ],
        );
        return themed
            ? Theme(
                data: DesktopPalette.popupTheme(Theme.of(context)),
                child: dialog,
              )
            : dialog;
      },
    );
    _owner.needsSetup = false;
    _presentingSetup = false;
    if (configure == true && mounted) widget.app.go(PageId.aiSettings);
  }

  void _followLatest({bool animate = false}) {
    if (!_follow) return;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !_follow || !_scroll.hasClients) return;
      if (animate) {
        unawaited(
          _scroll.animateTo(
            _scroll.position.maxScrollExtent,
            duration: const Duration(milliseconds: 220),
            curve: flipCurve,
          ),
        );
      } else {
        _pinLatest();
      }
    });
  }

  void _pinLatest() {
    if (!_follow || !_scroll.hasClients) return;
    final position = _scroll.position;
    if (position.extentAfter > 2) position.jumpTo(position.maxScrollExtent);
  }

  void _browse() {
    _follow = false;
    if (_scroll.hasClients && _scroll.position.extentAfter > 12 && !_away) {
      setState(() => _away = true);
    }
  }

  bool _movement(ScrollNotification notification) {
    if (notification.depth != 0) return false;
    if (notification is ScrollStartNotification &&
        notification.dragDetails != null) {
      _browse();
    }
    if (notification is ScrollUpdateNotification &&
        notification.dragDetails != null) {
      _browse();
    }
    if (notification is UserScrollNotification &&
        notification.direction.name != 'idle') {
      _browse();
    }
    final atEnd = notification.metrics.extentAfter <= 12;
    if (notification is ScrollEndNotification && atEnd) _follow = true;
    final away = !_follow && !atEnd;
    if (_away != away) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted && _away != away) setState(() => _away = away);
      });
    }
    return false;
  }

  void _submitFromField() {
    if (widget.phone) _input.clearComposing();
    if (!_owner.starting && _input.text.trim().isNotEmpty) {
      unawaited(_send());
    } else if (widget.phone) {
      _focus.unfocus();
    }
  }

  Future<void> _send() async {
    final draft = _input.text;
    if (draft.trim().isEmpty) {
      if (_owner.pending) await _owner.stop();
      return;
    }
    final epoch = _inputEpoch;
    await _dictation.cancel();
    if (!mounted || epoch != _inputEpoch || _input.text != draft) return;
    await _owner.submit(
      draft,
      onAccepted: () {
        if (!mounted || epoch != _inputEpoch || _input.text != draft) return;
        _input.clear();
        _focus.unfocus();
        _follow = true;
        _away = false;
      },
    );
  }

  Future<void> _dial() async {
    final epoch = _inputEpoch;
    await _dictation.cancel();
    if (!mounted || epoch != _inputEpoch) return;
    _focus.unfocus();
    await _owner.live.begin();
  }

  void _voice() {
    if (_dictation.busy) {
      unawaited(_dictation.stop());
      return;
    }
    _focus.unfocus();
    unawaited(
      _dictation.start((text) {
        if (!mounted) return;
        _input.value = TextEditingValue(
          text: text,
          selection: TextSelection.collapsed(offset: text.length),
        );
      }),
    );
  }

  void _close() {
    _focus.unfocus();
    unawaited(_dictation.cancel());
    widget.app.back();
  }

  Future<void> _playTrack(Track track) async {
    if (_isSavedRecording(track)) {
      return _playStudioCard(track: track);
    }
    try {
      final active = widget.app.queue.indexWhere(
        (song) => song.key == track.key,
      );
      if (active >= 0) {
        await widget.app.jump(active);
      } else {
        await widget.app.play([track]);
      }
    } on Exception {
      widget.app.report('这首歌暂时无法播放');
    }
  }

  Future<void> _playStudioCard({Track? track, _MixtapeResult? mix}) async {
    final app = widget.app;
    final navigation = app.navigationRevision;
    final account = _owner._loadEpoch;
    bool current() =>
        mounted &&
        account == _owner._loadEpoch &&
        navigation == app.navigationRevision;
    try {
      final result = await _owner._playAssetOrOrder(
        current,
        id: mix?.id,
        card: track,
      );
      if (current() && result['ok'] != true && result['cancelled'] != true) {
        app.report(_string(result['message']));
      }
    } on StateError catch (error) {
      if (current()) app.report(_limited(error.message, 240));
    } on Exception {
      if (current()) app.report('这首歌暂时无法播放');
    }
  }

  Future<void> _playPlaylist(List<Track> tracks) async {
    if (tracks.length == 1) return _playTrack(tracks.single);
    try {
      await widget.app.play(tracks);
    } on Exception {
      widget.app.report('无法播放，请稍后重试');
    }
  }

  Iterable<Widget> _results(_Turn turn) sync* {
    final desktop = usesDesktopLayout || widget.phone;
    for (final mix in turn.mixes) {
      if (_owner._mixtape.hasUnavailableSource(mix.id)) continue;
      if (desktop) {
        yield _PlaylistCard(
          title: mix.title.isEmpty ? 'Mixtape' : mix.title,
          subtitle: '${mix.trackCount} 首 · ${mix.transitionCount} 段已确认过渡',
          covers: _owner._mixtape.orderedCovers(mix.id),
          play: () => _playStudioCard(mix: mix),
        );
      } else {
        yield _MixtapeCard(
          mix: mix,
          play: () => _playStudioCard(mix: mix),
        );
      }
    }
    if (turn.tracks.isEmpty) return;
    final grouped = <String>{};
    for (final result in turn.playlists) {
      final songs = result.tracks
          .where((track) => supportsMusicSource(track.provider))
          .toList();
      if (songs.isEmpty || songs.length != result.tracks.length) continue;
      if (desktop) {
        grouped.addAll(songs.map((track) => track.key));
        yield _PlaylistCard(
          title: result.title,
          subtitle: songs
              .map((track) => track.artist.trim())
              .where((name) => name.isNotEmpty)
              .toSet()
              .take(3)
              .join('、'),
          covers: songs.map((song) => song.cover),
          play: () => _playPlaylist(songs),
        );
      } else {
        // Tablet chat shows a short preview while history retains the full list.
        for (final track
            in songs.where((song) => grouped.add(song.key)).take(6)) {
          yield _TrackCard(track: track, play: () => _playTrack(track));
        }
        grouped.addAll(songs.map((track) => track.key));
      }
    }
    for (final track in turn.tracks) {
      if (supportsMusicSource(track.provider) && !grouped.contains(track.key)) {
        yield _TrackCard(track: track, play: () => _playTrack(track));
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final effectsDisabled = MediaQuery.disableAnimationsOf(context);
    final call = _owner.live;
    final wake = _wake;
    final body = Material(
      color: usesDesktopLayout || widget.phone
          ? DesktopPalette.background
          : _chatBg,
      child: SafeArea(
        bottom: !widget.phone,
        child: call.active && !_callMinimized
            ? _CallPanel(
                call: call,
                minimize: () {
                  setState(() => _callMinimized = true);
                  _followLatest();
                },
              )
            : widget.phone || isPadDevice
            ? LayoutBuilder(
                builder: (context, box) =>
                    _conversation(context, compact: box.maxHeight < 216),
              )
            : _conversation(context),
      ),
    );
    return CallbackShortcuts(
      bindings: {const SingleActivator(LogicalKeyboardKey.escape): _close},
      child: Focus(
        autofocus: true,
        child: wake == null
            ? body
            : AnimatedBuilder(
                animation: wake,
                child: body,
                builder: (context, child) {
                  final fade = ((wake.value - .24) / .76).clamp(0.0, 1.0);
                  return Stack(
                    fit: StackFit.expand,
                    children: [
                      if (effectsDisabled || fade == 1)
                        child!
                      else
                        Opacity(opacity: fade, child: child),
                      if (!effectsDisabled && fade < 1)
                        IgnorePointer(
                          child: CustomPaint(painter: _WakePainter(wake.value)),
                        ),
                    ],
                  );
                },
              ),
      ),
    );
  }

  Widget _conversation(BuildContext context, {bool compact = false}) {
    final desktop = usesDesktopLayout;
    final phone = widget.phone;
    final landscape = phone && phoneLandscape(context);
    final empty = _owner.hydrated && _owner.messages.isEmpty && !_owner.pending;
    final centered = (desktop || phone) && empty;
    final notice = _owner.live.notice != null || _owner.notice != null;
    // The phone viewport keeps the footer mounted. The iPad Scaffold
    // consumes its inset, so the iPad still reads the underlying view.
    final keyboard = phone
        ? MediaQuery.viewInsetsOf(context).bottom > 0
        : isPadDevice && View.of(context).viewInsets.bottom > 0;
    final tight = compact || (landscape && keyboard);

    Widget thread({BoxConstraints? controlsArea}) {
      // Only the phone adjusts its bottom gap during keyboard transitions.
      final gap = phone && controlsArea != null
          ? (controlsArea.maxHeight - _composerActionSize - 2 * _composerInset)
                .clamp(0.0, 8.0)
          : (desktop ? 16.0 : 8.0);
      final beside =
          controlsArea != null &&
          landscape &&
          centered &&
          !keyboard &&
          controlsArea.maxWidth >= 490;
      final controls = [
        if (tight && notice) _notices(),
        _composer(),
        if (centered && !keyboard) ...[
          if (phone) SizedBox(height: landscape ? 8 : 14),
          _suggested(),
        ],
        if (phone || !tight) SizedBox(height: gap),
      ];
      return Flex(
        direction: beside ? Axis.horizontal : Axis.vertical,
        mainAxisAlignment: MainAxisAlignment.center,
        children: [
          if (!desktop && !phone) _header(),
          if (!phone && notice && !compact) _notices(),
          Flexible(
            // The first accepted message must not relocate a focused field.
            fit: centered && !(phone && keyboard)
                ? FlexFit.loose
                : FlexFit.tight,
            child: landscape && keyboard && empty
                ? const SizedBox.shrink()
                : _transcript(),
          ),
          if (empty && !centered) _suggested(),
          if (controlsArea == null)
            ...controls
          else
            // Keep the input and voice controls reachable even when a
            // landscape keyboard leaves less room than a notice and a row.
            ConstrainedBox(
              constraints: BoxConstraints(
                maxHeight: controlsArea.maxHeight,
                maxWidth: beside
                    ? controlsArea.maxWidth * .68
                    : controlsArea.maxWidth,
              ),
              child: SingleChildScrollView(
                primary: false,
                reverse: true,
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  children: controls,
                ),
              ),
            ),
        ],
      );
    }

    if (!desktop) {
      return Center(
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 620),
          child: !phone
              ? thread()
              : Column(
                  children: [
                    if (!tight || !keyboard) _header(landscape: landscape),
                    if (!tight && notice) _notices(),
                    Expanded(
                      child: LayoutBuilder(
                        builder: (_, area) => thread(controlsArea: area),
                      ),
                    ),
                  ],
                ),
        ),
      );
    }
    // The route has already reserved the rail. Measure the text column against
    // the full window and let the remaining pane constrain it on narrow screens.
    final textWidth = MediaQuery.sizeOf(context).width * .8;
    return Column(
      children: [
        if (!compact || !keyboard) _header(),
        Expanded(
          child: SizedBox(
            width: textWidth + 2 * _desktopInset,
            child: isPadDevice
                ? LayoutBuilder(
                    builder: (_, area) => thread(controlsArea: area),
                  )
                : thread(),
          ),
        ),
      ],
    );
  }

  Widget _header({bool landscape = false}) => Padding(
    padding: EdgeInsets.symmetric(horizontal: usesDesktopLayout ? 24 : 12),
    child: Row(
      mainAxisAlignment: MainAxisAlignment.spaceBetween,
      children: [
        if (widget.phone)
          Expanded(
            child: Padding(
              padding: EdgeInsets.fromLTRB(
                9,
                landscape ? 4 : 10,
                0,
                landscape ? 4 : 10,
              ),
              child: Text(
                '音乐助手',
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: DesktopPalette.heading(landscape ? 21 : 28),
              ),
            ),
          )
        else if (usesDesktopLayout)
          const Text(
            '音乐助手',
            style: TextStyle(
              color: _chatInk,
              fontSize: 18,
              fontWeight: FontWeight.w600,
            ),
          )
        else
          IconButton(
            onPressed: _close,
            icon: const Icon(
              Icons.keyboard_arrow_down_rounded,
              color: _chatInk,
            ),
            tooltip: '关闭对话',
          ),
        TextButton(
          onPressed: _owner.starting
              ? null
              : () async {
                  final epoch = _inputEpoch;
                  _input.clear();
                  await _dictation.cancel();
                  if (!mounted || epoch != _inputEpoch) return;
                  await _owner.clear();
                },
          style: TextButton.styleFrom(
            foregroundColor: widget.phone ? DesktopPalette.gold : _accent,
          ),
          child: const Text('新建对话'),
        ),
      ],
    ),
  );

  Widget _notices() => Padding(
    padding: const EdgeInsets.symmetric(horizontal: 24, vertical: 4),
    child: Row(
      children: [
        Expanded(
          child: Text(
            _owner.notice ?? _owner.live.notice ?? '',
            style: const TextStyle(fontSize: 12, color: Color(0xffff9aa8)),
            maxLines: 2,
            overflow: TextOverflow.ellipsis,
          ),
        ),
        if (_owner._checkpoint != null && !_owner.pending)
          TextButton(
            onPressed: _owner.resume,
            child: const Text('恢复任务', style: TextStyle(color: _accent)),
          ),
        if (_owner.live.notice != null && _canCall)
          TextButton(
            onPressed: _owner.pending ? null : _dial,
            child: const Text('重新拨打', style: TextStyle(color: _accent)),
          ),
      ],
    ),
  );

  Widget _transcript() {
    final desktop = usesDesktopLayout;
    final turns = _owner.messages;
    if (turns.isEmpty && !_owner.pending) {
      return _owner.hydrated
          ? Center(
              heightFactor: desktop || widget.phone ? 1 : null,
              child: DesktopArtwork(
                DesktopScene.empty,
                width: widget.phone ? 210 : 140,
                height: 140,
              ),
            )
          : const SizedBox.expand();
    }
    return LayoutBuilder(builder: (_, box) => _messageList(box.maxHeight));
  }

  Widget _messageList(double height) {
    final desktop = usesDesktopLayout;
    final turns = _owner.messages;
    final thinking = _owner.pending;
    return Stack(
      fit: StackFit.expand,
      children: [
        NotificationListener<Notification>(
          onNotification: (notice) {
            if (notice is ScrollNotification) return _movement(notice);
            if (notice is ScrollMetricsNotification && notice.depth == 0) {
              // Follow new text or a changing viewport only while pinned.
              _pinLatest();
            }
            return false;
          },
          child: ListView.builder(
            controller: _scroll,
            physics: widget.phone ? _phonePhysics : null,
            keyboardDismissBehavior: widget.phone
                ? ScrollViewKeyboardDismissBehavior.onDrag
                : ScrollViewKeyboardDismissBehavior.manual,
            padding: EdgeInsets.symmetric(
              horizontal: desktop ? _desktopInset : 20,
              vertical: desktop ? 16 : 8,
            ),
            itemCount: turns.length + (thinking ? 1 : 0),
            itemBuilder: (context, index) {
              if (index == turns.length) {
                final steps = _owner.activeSteps;
                return Padding(
                  padding: const EdgeInsets.symmetric(vertical: 6),
                  child: steps.isEmpty
                      ? const _ThinkingDots()
                      : _ToolLog(
                          steps: List.of(steps),
                          active: true,
                          availableHeight: height,
                          onBrowse: _browse,
                          key: const ValueKey('active-tools'),
                        ),
                );
              }
              final turn = turns[index];
              return Padding(
                padding: EdgeInsets.symmetric(
                  vertical: desktop || widget.phone ? 10 : 4,
                ),
                child: turn.role == 'user'
                    ? Align(
                        alignment: Alignment.centerRight,
                        child: Container(
                          constraints: BoxConstraints(
                            maxWidth: desktop
                                ? MediaQuery.sizeOf(context).width * .6
                                : 440,
                          ),
                          margin: const EdgeInsets.only(left: 32),
                          padding: const EdgeInsets.symmetric(
                            horizontal: 13,
                            vertical: 8,
                          ),
                          decoration: BoxDecoration(
                            color: widget.phone
                                ? const Color(0xff303c60)
                                : _userBubble,
                            borderRadius: BorderRadius.circular(16),
                          ),
                          child: SelectableText(turn.text, style: _chatStyle),
                        ),
                      )
                    : Column(
                        key: ObjectKey(turn),
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          if (turn.steps.isNotEmpty)
                            _ToolLog(steps: turn.steps, onBrowse: _browse),
                          if (turn.text.isNotEmpty) _ChatText(turn.text),
                          ..._results(turn),
                        ],
                      ),
              );
            },
          ),
        ),
        if (_away)
          Positioned(
            bottom: 8,
            left: 0,
            right: 0,
            child: Center(
              child: IconButton.filled(
                tooltip: '回到最新消息',
                onPressed: () {
                  setState(() {
                    _follow = true;
                    _away = false;
                  });
                  _followLatest(animate: true);
                },
                style: IconButton.styleFrom(backgroundColor: _userBubble),
                icon: const Icon(
                  Icons.arrow_downward_rounded,
                  color: _chatInk,
                  size: 20,
                ),
              ),
            ),
          ),
      ],
    );
  }

  Widget _suggested() => Padding(
    padding: usesDesktopLayout
        ? const EdgeInsets.only(top: 14)
        : const EdgeInsets.fromLTRB(14, 0, 14, 8),
    child: SingleChildScrollView(
      scrollDirection: Axis.horizontal,
      child: Row(
        children: [
          for (final hint in _suggestions)
            Padding(
              padding: const EdgeInsets.only(right: 8),
              child: Material(
                color: _userBubble.withValues(alpha: .72),
                borderRadius: BorderRadius.circular(999),
                child: InkWell(
                  borderRadius: BorderRadius.circular(999),
                  onTap: () => _input.text = hint,
                  child: Padding(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 13,
                      vertical: 8,
                    ),
                    child: Text(
                      hint,
                      style: const TextStyle(
                        fontSize: 13,
                        color: _chatInk,
                        fontWeight: FontWeight.w500,
                      ),
                    ),
                  ),
                ),
              ),
            ),
        ],
      ),
    ),
  );

  Widget _composer() => ListenableBuilder(
    listenable: _composerChanges,
    builder: (context, _) {
      final hasDraft = _input.text.trim().isNotEmpty;
      final stopping = _owner.pending && !hasDraft;
      final canSend = !_owner.starting && (hasDraft || stopping);
      final listening = _dictation.busy;
      final inputHint = _owner.messages.isEmpty ? '想听什么，直接告诉我' : '输入消息…';
      final desktop = usesDesktopLayout;
      final border = BorderSide(color: _accent.withValues(alpha: .42));
      final micColor = widget.phone
          ? DesktopPalette.paper
          : const Color(0xbff2f3f6);
      final voice = _owner.live.active
          ? IconButton(
              tooltip: '返回语音通话',
              icon: Icon(Icons.call_rounded, color: micColor, size: 21),
              onPressed: () {
                _focus.unfocus();
                setState(() => _callMinimized = false);
              },
            )
          : _canCall && !listening
          ? PopupMenuButton<String>(
              tooltip: '语音输入',
              clipBehavior: widget.phone ? Clip.antiAlias : Clip.none,
              onSelected: (item) =>
                  item == 'call' ? unawaited(_dial()) : _voice(),
              itemBuilder: (context) => const [
                PopupMenuItem(value: 'dictation', child: Text('语音转文字')),
                PopupMenuItem(value: 'call', child: Text('实时通话')),
              ],
              icon: Icon(Icons.mic_rounded, color: micColor, size: 21),
            )
          : IconButton(
              tooltip: listening ? '结束语音输入' : '语音输入',
              onPressed: _owner.starting ? null : _voice,
              icon: Icon(
                listening ? Icons.stop_rounded : Icons.mic_rounded,
                color: listening
                    ? (widget.phone ? DesktopPalette.gold : _accent)
                    : micColor,
                size: 21,
              ),
            );
      final field = Padding(
        padding: const EdgeInsets.symmetric(horizontal: 8),
        child: TextField(
          controller: _input,
          focusNode: _focus,
          style: const TextStyle(
            fontSize: 15,
            height: 20 / 15,
            color: _chatInk,
          ),
          cursorColor: _accent,
          textInputAction: TextInputAction.send,
          minLines: 1,
          maxLines: desktop ? 5 : 1,
          onChanged: (_) => unawaited(_dictation.cancel()),
          // A phone send keeps focus until onAccepted. A second callback in
          // onSubmitted would restart the IME while the turn is being saved.
          onEditingComplete: widget.phone ? _submitFromField : null,
          onSubmitted: widget.phone ? null : (_) => _submitFromField(),
          decoration: InputDecoration(
            hintText: inputHint,
            hintStyle: const TextStyle(fontSize: 15, color: Color(0x8af2f3f6)),
            isDense: true,
            contentPadding: const EdgeInsets.symmetric(vertical: 10),
            border: InputBorder.none,
          ),
        ),
      );
      final mic = SizedBox.square(dimension: _composerActionSize, child: voice);
      final send = SizedBox.square(
        dimension: _composerActionSize,
        child: IconButton(
          tooltip: stopping ? '停止当前任务' : '发送',
          onPressed: canSend ? _send : null,
          icon: DecoratedBox(
            decoration: BoxDecoration(
              color: canSend ? _accent : const Color(0x0fffffff),
              shape: BoxShape.circle,
            ),
            child: SizedBox.square(
              dimension: 32,
              child: Icon(
                stopping ? Icons.stop_rounded : Icons.arrow_upward_rounded,
                color: canSend ? _actionInk : const Color(0x61f2f3f6),
                size: stopping ? 21 : 18,
              ),
            ),
          ),
        ),
      );
      return Padding(
        padding: EdgeInsets.symmetric(horizontal: desktop ? 0 : 18),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            if (_dictation.status case final String status)
              Padding(
                padding: const EdgeInsets.symmetric(
                  horizontal: 12,
                  vertical: 4,
                ),
                child: Text(
                  status,
                  style: const TextStyle(
                    fontSize: 12,
                    color: Color(0xa0f2f3f6),
                  ),
                ),
              ),
            DecoratedBox(
              decoration: ShapeDecoration(
                color: widget.phone ? DesktopPalette.rail : _composerBg,
                shape: desktop
                    ? RoundedRectangleBorder(
                        borderRadius: BorderRadius.circular(20),
                        side: border,
                      )
                    : StadiumBorder(side: border),
              ),
              child: Padding(
                padding: const EdgeInsets.all(_composerInset),
                child: desktop
                    ? Column(
                        children: [
                          field,
                          Row(
                            mainAxisAlignment: MainAxisAlignment.spaceBetween,
                            children: [mic, send],
                          ),
                        ],
                      )
                    : Row(
                        children: [
                          if (!widget.phone) mic,
                          Expanded(child: field),
                          if (widget.phone) mic,
                          send,
                        ],
                      ),
              ),
            ),
          ],
        ),
      );
    },
  );
}

class _ToolLog extends StatefulWidget {
  const _ToolLog({
    required this.steps,
    required this.onBrowse,
    this.active = false,
    this.availableHeight,
    super.key,
  });

  final List<_Step> steps;
  final VoidCallback onBrowse;
  final bool active;
  final double? availableHeight;

  @override
  State<_ToolLog> createState() => _ToolLogState();
}

class _ToolLogState extends State<_ToolLog> {
  bool? _expanded;

  @override
  Widget build(BuildContext context) {
    // Reserve space for the latest bubble and the log header in short windows.
    final available = widget.availableHeight ?? double.infinity;
    final expanded = _expanded ?? (widget.active && available >= 166);
    final failed = widget.steps.where((step) => step.failed).length;
    final status = widget.active
        ? '执行中'
        : (failed > 0
              ? '${widget.steps.length} 个步骤，$failed 个未完成'
              : '${widget.steps.length} 个执行步骤');
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Semantics(
          expanded: expanded,
          button: true,
          child: InkWell(
            onTap: () {
              widget.onBrowse();
              setState(() => _expanded = !expanded);
            },
            child: Row(
              children: [
                const SizedBox(width: 2),
                if (widget.active)
                  const SizedBox.square(
                    dimension: 12,
                    child: CircularProgressIndicator(
                      strokeWidth: 1.5,
                      color: muted,
                    ),
                  )
                else
                  const Icon(Icons.subject_rounded, color: muted, size: 14),
                const SizedBox(width: 8),
                Padding(
                  padding: const EdgeInsets.symmetric(vertical: 11),
                  child: Text(
                    status,
                    style: const TextStyle(color: muted, fontSize: 13),
                  ),
                ),
                AnimatedRotation(
                  turns: expanded ? .25 : 0,
                  duration: const Duration(milliseconds: 180),
                  child: const Icon(
                    Icons.chevron_right_rounded,
                    color: muted,
                    size: 16,
                  ),
                ),
              ],
            ),
          ),
        ),
        AnimatedSize(
          duration: const Duration(milliseconds: 190),
          alignment: Alignment.topCenter,
          child: !expanded
              ? const SizedBox(width: double.infinity)
              : ConstrainedBox(
                  constraints: BoxConstraints(
                    maxHeight: math.min(
                      (MediaQuery.sizeOf(context).height * .42).clamp(
                        56.0,
                        300.0,
                      ),
                      math.max(40.0, available - 126),
                    ),
                  ),
                  child: Material(
                    type: MaterialType.transparency,
                    child: ListView.separated(
                      shrinkWrap: true,
                      primary: false,
                      padding: const EdgeInsets.all(10),
                      itemCount: widget.steps.length,
                      separatorBuilder: (_, _) => const SizedBox(height: 6),
                      itemBuilder: (_, index) {
                        final step = widget.steps[index];
                        final title =
                            _tools[step.name]?.title ??
                            _savedProductionSteps[step.name] ??
                            '执行操作';
                        return Row(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Icon(
                              step.active
                                  ? Icons.more_horiz_rounded
                                  : step.failed
                                  ? Icons.error_outline
                                  : Icons.check_rounded,
                              size: 14,
                              color: step.failed
                                  ? const Color(0xffff9aa8)
                                  : muted,
                            ),
                            const SizedBox(width: 8),
                            Expanded(
                              child: Text(
                                [
                                  title,
                                  step.subject,
                                  step.detail,
                                ].where((part) => part.isNotEmpty).join(' · '),
                                style: const TextStyle(
                                  color: _chatInk,
                                  fontSize: 13,
                                ),
                              ),
                            ),
                          ],
                        );
                      },
                    ),
                  ),
                ),
        ),
      ],
    );
  }
}

class _TrackCard extends StatelessWidget {
  const _TrackCard({required this.track, required this.play});

  final Track track;
  final VoidCallback play;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.only(top: 6),
    child: Material(
      color: _userBubble,
      borderRadius: BorderRadius.circular(13),
      child: ListTile(
        visualDensity: VisualDensity.compact,
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(13)),
        leading: Cover(track.cover, size: 40, radius: 6),
        title: Text(
          track.title,
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
          style: const TextStyle(color: _chatInk, fontSize: 14),
        ),
        subtitle: track.artist.isEmpty
            ? null
            : Text(
                track.artist,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: const TextStyle(color: muted, fontSize: 12),
              ),
        trailing: const Icon(Icons.play_arrow_rounded, color: _chatInk),
        onTap: play,
      ),
    ),
  );
}

class _MixtapeCard extends StatefulWidget {
  const _MixtapeCard({required this.mix, required this.play});

  final _MixtapeResult mix;
  final Future<void> Function() play;

  @override
  State<_MixtapeCard> createState() => _MixtapeCardState();
}

class _MixtapeCardState extends State<_MixtapeCard> {
  bool loading = false;

  Future<void> _play() async {
    if (loading) return;
    setState(() => loading = true);
    try {
      await widget.play();
    } finally {
      if (mounted) setState(() => loading = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final mix = widget.mix;
    return Padding(
      padding: const EdgeInsets.only(top: 6),
      child: Material(
        color: _userBubble,
        borderRadius: BorderRadius.circular(13),
        child: ListTile(
          visualDensity: VisualDensity.compact,
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(13),
          ),
          leading: const Icon(Icons.queue_music_rounded, color: _chatInk),
          title: Text(
            mix.title.isEmpty ? 'Mixtape' : mix.title,
            style: const TextStyle(color: _chatInk, fontSize: 14),
          ),
          subtitle: Text(
            '${mix.trackCount} 首 · ${mix.transitionCount} 段已确认过渡',
            style: const TextStyle(color: muted, fontSize: 12),
          ),
          trailing: loading
              ? const SizedBox.square(
                  dimension: 16,
                  child: CircularProgressIndicator(
                    strokeWidth: 1.5,
                    color: _chatInk,
                  ),
                )
              : const Icon(Icons.play_arrow_rounded, color: _chatInk),
          onTap: loading ? null : _play,
        ),
      ),
    );
  }
}

class _ChatText extends StatefulWidget {
  const _ChatText(this.contents);

  final String contents;
  @override
  State<_ChatText> createState() => _ChatTextState();
}

class _ChatTextState extends State<_ChatText> {
  late List<InlineSpan> _spans = _parse();

  @override
  void didUpdateWidget(_ChatText oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.contents != widget.contents) _spans = _parse();
  }

  static final _inline = RegExp(
    r'\*\*([^*]+)\*\*|`([^`]+)`|\[([^\]\n]+)\]\((https?://[^\s)]+)\)',
  );

  List<InlineSpan> _parse() {
    final blocks = widget.contents.split('\n');
    var code = false;
    final spans = <InlineSpan>[];
    for (var index = 0; index < blocks.length; index++) {
      var line = blocks[index];
      if (line.trim().startsWith('```')) {
        code = !code;
        continue;
      }
      if (spans.isNotEmpty) spans.add(const TextSpan(text: '\n'));
      if (code) {
        spans.add(
          TextSpan(
            text: line,
            style: const TextStyle(
              fontFamily: 'monospace',
              backgroundColor: _composerBg,
            ),
          ),
        );
        continue;
      }
      final heading = RegExp(r'^#{1,6}\s+').firstMatch(line);
      if (heading != null) line = line.substring(heading.end);
      line = line.replaceFirst(RegExp(r'^\s*[-*+]\s+'), '• ');
      final style = heading == null
          ? const TextStyle()
          : const TextStyle(fontWeight: FontWeight.w700);
      var start = 0;
      for (final match in _inline.allMatches(line)) {
        spans.add(
          TextSpan(text: line.substring(start, match.start), style: style),
        );
        if (match.group(1) case final String bold) {
          spans.add(
            TextSpan(
              text: bold,
              style: style.copyWith(fontWeight: FontWeight.w700),
            ),
          );
        } else if (match.group(2) case final String mono) {
          spans.add(
            TextSpan(
              text: mono,
              style: style.copyWith(
                fontFamily: 'monospace',
                backgroundColor: _composerBg,
              ),
            ),
          );
        } else {
          final label = match.group(3)!;
          final uri = Uri.tryParse(match.group(4)!);
          if (uri != null &&
              uri.hasAuthority &&
              (uri.scheme == 'https' || uri.scheme == 'http')) {
            spans.add(
              WidgetSpan(
                alignment: PlaceholderAlignment.baseline,
                baseline: TextBaseline.alphabetic,
                child: InkWell(
                  onTap: () =>
                      launchUrl(uri, mode: LaunchMode.externalApplication),
                  child: Text(
                    label,
                    style: _chatStyle.copyWith(
                      color: const Color(0xff96d5ff),
                      decoration: TextDecoration.underline,
                    ),
                  ),
                ),
              ),
            );
          } else {
            spans.add(TextSpan(text: label, style: style));
          }
        }
        start = match.end;
      }
      spans.add(TextSpan(text: line.substring(start), style: style));
    }
    return spans;
  }

  @override
  Widget build(BuildContext context) => SelectionArea(
    child: Text.rich(TextSpan(children: _spans), style: _chatStyle),
  );
}

class _ThinkingDots extends StatefulWidget {
  const _ThinkingDots();

  @override
  State<_ThinkingDots> createState() => _ThinkingDotsState();
}

class _ThinkingDotsState extends State<_ThinkingDots>
    with SingleTickerProviderStateMixin {
  late final _loop = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 1100),
  )..repeat();

  @override
  void dispose() {
    _loop.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => AnimatedBuilder(
    animation: _loop,
    builder: (context, _) => Padding(
      padding: const EdgeInsets.symmetric(vertical: 10),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          for (var index = 0; index < 3; index++)
            Padding(
              padding: const EdgeInsets.only(right: 5),
              child: DecoratedBox(
                decoration: BoxDecoration(
                  shape: BoxShape.circle,
                  color: _accent.withValues(
                    alpha:
                        .32 +
                        .64 *
                            (.5 +
                                .5 *
                                    math.sin(
                                      (_loop.value - index * .15) * math.pi * 2,
                                    )),
                  ),
                ),
                child: const SizedBox.square(dimension: 5),
              ),
            ),
        ],
      ),
    ),
  );
}

class AssistantOrb extends StatefulWidget {
  const AssistantOrb(this.app, {super.key, this.attached = false});

  final Pipo app;
  final bool attached;

  @override
  State<AssistantOrb> createState() => _AssistantOrbState();
}

class _AssistantOrbState extends State<AssistantOrb>
    with SingleTickerProviderStateMixin {
  late final _owner = _assistant(widget.app);
  late final _pulse = AnimationController(
    vsync: this,
    duration: const Duration(seconds: 4),
  )..repeat();
  bool _pressed = false;

  @override
  void dispose() {
    _pulse.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final reduced = MediaQuery.disableAnimationsOf(context);
    return AnimatedBuilder(
      animation: Listenable.merge([
        _pulse,
        _owner,
        _owner.live.activity,
        _owner.live.frame,
      ]),
      builder: (context, _) {
        final phase = reduced ? 0.0 : _pulse.value;
        final pending = _owner.pending;
        final connected = _owner.live.active;
        final beat = widget.app.playing
            ? math.sin(phase * 8 * math.pi) * .016
            : 0.0;
        final sway = pending
            ? math.sin(phase * 14 * math.pi) * .10
            : math.sin(phase * 2 * math.pi) * beat;
        final orb = connected
            ? _LiquidSurface(frame: _owner.live.frame.value, phase: phase)
            : _PetFace(phase: phase, pending: pending);
        return Tooltip(
          message: connected ? '返回语音通话' : 'Pipo 助手',
          child: Semantics(
            button: true,
            child: GestureDetector(
              behavior: HitTestBehavior.opaque,
              onTap: () => widget.app.go(PageId.chat),
              onTapDown: (_) => setState(() => _pressed = true),
              onTapUp: (_) => setState(() => _pressed = false),
              onTapCancel: () => setState(() => _pressed = false),
              child: FocusableActionDetector(
                shortcuts: const {
                  SingleActivator(LogicalKeyboardKey.enter): ActivateIntent(),
                  SingleActivator(LogicalKeyboardKey.space): ActivateIntent(),
                },
                actions: {
                  ActivateIntent: CallbackAction<ActivateIntent>(
                    onInvoke: (_) => widget.app.go(PageId.chat),
                  ),
                },
                child: AnimatedScale(
                  scale: _pressed ? .86 : 1 + beat,
                  duration: const Duration(milliseconds: 140),
                  curve: flipCurve,
                  child: Transform.rotate(
                    angle: sway,
                    alignment: Alignment.topCenter,
                    child: SizedBox(
                      width: 44,
                      height: widget.attached ? 58 : 44,
                      child: Column(
                        mainAxisAlignment: MainAxisAlignment.center,
                        children: [
                          if (widget.attached)
                            const SizedBox(
                              width: 1.6,
                              height: 14,
                              child: DecoratedBox(
                                decoration: BoxDecoration(
                                  gradient: LinearGradient(
                                    begin: Alignment.topCenter,
                                    end: Alignment.bottomCenter,
                                    colors: [
                                      Colors.transparent,
                                      Color(0x90c8c3ba),
                                      Colors.transparent,
                                    ],
                                    stops: [0, .45, 1],
                                  ),
                                ),
                              ),
                            ),
                          SizedBox.square(dimension: 36, child: orb),
                        ],
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ),
        );
      },
    );
  }
}

class _PetFace extends StatelessWidget {
  const _PetFace({required this.phase, required this.pending});

  final double phase;
  final bool pending;

  @override
  Widget build(BuildContext context) =>
      CustomPaint(painter: _FacePainter(phase, pending));
}

class _FacePainter extends CustomPainter {
  const _FacePainter(this.phase, this.pending);

  final double phase;
  final bool pending;

  @override
  void paint(Canvas canvas, Size size) {
    final s = size.shortestSide;
    final center = size.center(Offset.zero);
    final pulse = .5 + .5 * math.sin(phase * (pending ? 16 : 8) * math.pi);
    final paint = Paint();
    final radius = s / 2;
    final haloBounds = Rect.fromCircle(
      center: center,
      radius: radius * (1.2 + pulse * .3),
    );
    paint.shader = RadialGradient(
      colors: [
        _accent.withValues(alpha: .28 - pulse * .1),
        Colors.transparent,
      ],
      stops: const [.45, 1],
    ).createShader(haloBounds);
    canvas.drawCircle(center, haloBounds.width / 2, paint);
    paint.shader = const RadialGradient(
      center: Alignment(-.22, -.28),
      radius: .79,
      colors: [Color(0xffe0dad2), Color(0xffd4cfc6), _accent],
    ).createShader(Offset.zero & size);
    canvas.drawCircle(center, radius, paint);
    paint.shader = null;
    paint.color = _actionInk;
    final eyeHeight = s * (pending ? .04 : .16);
    for (final x in [.34, .66]) {
      canvas.drawOval(
        Rect.fromCenter(
          center: Offset(size.width * x, size.height * .36),
          width: s * .09,
          height: eyeHeight,
        ),
        paint,
      );
    }
    final mouth = Path()
      ..moveTo(s * .20, s * .64)
      ..cubicTo(s * .30, s * .75, s * .42, s * .78, s * .54, s * .69)
      ..cubicTo(s * .62, s * .61, s * .72, s * .58, s * .80, s * .63);
    paint
      ..style = PaintingStyle.stroke
      ..strokeCap = StrokeCap.round
      ..strokeJoin = StrokeJoin.round
      ..strokeWidth = s * .075;
    canvas.drawPath(mouth, paint);
  }

  @override
  bool shouldRepaint(_FacePainter old) =>
      old.phase != phase || old.pending != pending;
}

class _WakePainter extends CustomPainter {
  const _WakePainter(this.progress);

  final double progress;

  @override
  void paint(Canvas canvas, Size size) {
    if (size.isEmpty) return;
    const colors = [
      Color(0xff74d6ed),
      Color(0xffae8fdf),
      Color(0xffe39fbe),
      Color(0xffe0c29c),
    ];
    final spread = Curves.easeOutCubic.transform(progress);
    final alpha = (math.sin(progress * math.pi) * .66).clamp(0.0, 1.0);
    final paint = Paint()..blendMode = BlendMode.plus;
    for (var i = 0; i < colors.length; i++) {
      final center = Offset(
        size.width * (.14 + i * .24),
        size.height * (1 - spread * (.35 + .043 * i)),
      );
      final rect = Rect.fromCircle(
        center: center,
        radius: size.shortestSide * (.30 + spread * .53),
      );
      paint.shader = RadialGradient(
        colors: [
          colors[i].withValues(alpha: alpha),
          Colors.transparent,
        ],
      ).createShader(rect);
      canvas.drawRect(Offset.zero & size, paint);
    }
  }

  @override
  bool shouldRepaint(_WakePainter old) => old.progress != progress;
}

const _callBg = Color(0xff0b1018);
const _callInk = Color(0xfff8f3e9);

class _CallPanel extends StatefulWidget {
  const _CallPanel({required this.call, required this.minimize});

  final _LiveCall call;
  final VoidCallback minimize;

  @override
  State<_CallPanel> createState() => _CallPanelState();
}

class _CallPanelState extends State<_CallPanel>
    with SingleTickerProviderStateMixin {
  late final _wave = AnimationController(
    vsync: this,
    duration: const Duration(seconds: 8),
  )..repeat();

  final _captionScroll = ScrollController();

  @override
  void dispose() {
    _captionScroll.dispose();
    _wave.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final call = widget.call;
    final landscape = phoneLandscape(context);
    final panel = ColoredBox(
      color: _callBg,
      child: Center(
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 840),
          child: ListenableBuilder(
            listenable: call,
            builder: (context, _) => Column(
              children: [
                SizedBox(
                  height: landscape ? 48 : 66,
                  child: Stack(
                    fit: StackFit.expand,
                    children: [
                      Align(
                        alignment: Alignment.centerLeft,
                        child: Padding(
                          padding: const EdgeInsets.only(left: 10),
                          child: IconButton(
                            tooltip: '收起通话',
                            onPressed: widget.minimize,
                            icon: const Icon(
                              Icons.keyboard_arrow_down_rounded,
                              size: 30,
                              color: _callInk,
                            ),
                          ),
                        ),
                      ),
                      IgnorePointer(
                        child: Flex(
                          direction: landscape
                              ? Axis.horizontal
                              : Axis.vertical,
                          mainAxisAlignment: MainAxisAlignment.center,
                          children: [
                            const Text(
                              '语音通话',
                              style: TextStyle(
                                color: _callInk,
                                fontSize: 19,
                                fontWeight: FontWeight.w500,
                              ),
                            ),
                            SizedBox(width: landscape ? 12 : 0, height: 5),
                            Text(
                              _phase(call),
                              style: TextStyle(
                                color: _callInk.withValues(alpha: .58),
                                fontSize: 12,
                              ),
                            ),
                          ],
                        ),
                      ),
                    ],
                  ),
                ),
                Expanded(
                  child: LayoutBuilder(
                    builder: (context, constraints) {
                      final width = constraints.maxWidth;
                      final height = constraints.maxHeight;
                      final wide = width > height * 1.35;
                      final size = math.min(
                        280.0,
                        math.min(
                          height * (wide ? .9 : .56),
                          width * (wide ? .4 : .78),
                        ),
                      );
                      final reduced = MediaQuery.disableAnimationsOf(context);
                      final orb = Center(
                        child: SizedBox.square(
                          dimension: math.max(0, size),
                          child: AnimatedBuilder(
                            animation: Listenable.merge([_wave, call.frame]),
                            builder: (_, _) => _LiquidSurface(
                              frame: call.frame.value,
                              phase: reduced ? 0 : _wave.value,
                            ),
                          ),
                        ),
                      );
                      final captions = !call.captions
                          ? const SizedBox()
                          : Padding(
                              padding: EdgeInsets.symmetric(
                                horizontal: landscape ? 14 : 28,
                                vertical: landscape ? 4 : 12,
                              ),
                              child: Center(
                                child: AnimatedSwitcher(
                                  duration: const Duration(milliseconds: 180),
                                  child: call.caption.isEmpty
                                      ? const Center(
                                          key: ValueKey('voice-thinking'),
                                          child: _ThinkingDots(),
                                        )
                                      : Scrollbar(
                                          controller: _captionScroll,
                                          child: SingleChildScrollView(
                                            controller: _captionScroll,
                                            reverse: true,
                                            child: Text(
                                              call.caption,
                                              textAlign: TextAlign.center,
                                              style: const TextStyle(
                                                color: _callInk,
                                                fontSize: 22,
                                                height: 34 / 22,
                                              ),
                                            ),
                                          ),
                                        ),
                                ),
                              ),
                            );
                      if (wide) {
                        return Row(
                          children: [
                            Expanded(flex: 44, child: orb),
                            Expanded(flex: 56, child: captions),
                          ],
                        );
                      }
                      return Column(
                        children: [
                          orb,
                          Expanded(child: captions),
                        ],
                      );
                    },
                  ),
                ),
                if (call.notice case final String notice)
                  Padding(
                    padding: const EdgeInsets.symmetric(horizontal: 24),
                    child: Text(
                      notice,
                      style: const TextStyle(
                        color: Color(0xffff9aa8),
                        fontSize: 12,
                      ),
                    ),
                  ),
                Padding(
                  padding: EdgeInsets.symmetric(
                    horizontal: 28,
                    vertical: landscape ? 4 : 14,
                  ),
                  child: Row(
                    mainAxisAlignment: MainAxisAlignment.spaceEvenly,
                    children: [
                      if (call.canToggleSpeaker)
                        _callControl(
                          Icons.volume_up_rounded,
                          call.speaker ? '免提已开' : '免提已关',
                          diameter: landscape ? 48 : 56,
                          fill: call.speaker
                              ? _callInk
                              : const Color(0x1affffff),
                          color: call.speaker ? _callBg : _callInk,
                          action: call.connected ? call.toggleSpeaker : null,
                        ),
                      _callControl(
                        Icons.call_end_rounded,
                        '挂断',
                        diameter: landscape ? 54 : 72,
                        fill: const Color(0xffce695d),
                        action: call.phase == _CallPhase.closing
                            ? null
                            : call.end,
                      ),
                      _callControl(
                        Icons.closed_caption_rounded,
                        '字幕',
                        diameter: landscape ? 48 : 56,
                        fill: call.captions
                            ? _accent.withValues(alpha: .25)
                            : const Color(0x14ffffff),
                        action: call.toggleCaptions,
                      ),
                    ],
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
    if (!landscape) return panel;
    // The keyboard can still be sliding out when the call is connected.
    // Keep the hang-up control visible while the available height changes.
    return LayoutBuilder(
      builder: (_, box) {
        final minimum = 180 + MediaQuery.textScalerOf(context).scale(36);
        if (box.maxHeight >= minimum) return panel;
        return SingleChildScrollView(
          primary: false,
          reverse: true,
          child: SizedBox(height: minimum, child: panel),
        );
      },
    );
  }

  String _phase(_LiveCall call) {
    final min = (call.seconds ~/ 60).toString().padLeft(2, '0');
    final sec = (call.seconds % 60).toString().padLeft(2, '0');
    return switch (call.phase) {
      _CallPhase.connected => '通话中 · $min:$sec',
      _CallPhase.closing => '正在结束通话',
      _ => '正在连接',
    };
  }

  Widget _callControl(
    IconData icon,
    String label, {
    required double diameter,
    required Color fill,
    Color color = _callInk,
    required VoidCallback? action,
  }) {
    return Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        SizedBox.square(
          dimension: diameter,
          child: IconButton.filled(
            tooltip: label,
            onPressed: action,
            style: IconButton.styleFrom(
              backgroundColor: fill,
              foregroundColor: color,
            ),
            icon: Icon(icon, size: diameter * .42),
          ),
        ),
        const SizedBox(height: 7),
        Text(
          label,
          style: TextStyle(
            fontSize: 12,
            color: _callInk.withValues(alpha: .68),
          ),
        ),
      ],
    );
  }
}

class _LiquidSurface extends StatelessWidget {
  const _LiquidSurface({required this.frame, required this.phase});

  final _VoiceFrame frame;
  final double phase;

  @override
  Widget build(BuildContext context) => RepaintBoundary(
    child: CustomPaint(
      painter: _LiquidPainter(frame.energy, frame.waveform, phase),
    ),
  );
}

class _LiquidPainter extends CustomPainter {
  const _LiquidPainter(this.energy, this.waveform, this.phase);

  final double energy;
  final List<double> waveform;
  final double phase;

  @override
  void paint(Canvas canvas, Size size) {
    if (size.isEmpty) return;
    final center = size.center(Offset.zero);
    final radius = size.shortestSide * .43;
    final bounds = Rect.fromCircle(center: center, radius: radius);
    final halo = Rect.fromCircle(center: center, radius: radius * 1.21);
    final paint = Paint()
      ..shader = RadialGradient(
        colors: [
          _accent.withValues(alpha: .45 + .13 * energy),
          Colors.transparent,
        ],
        stops: const [.57, 1],
      ).createShader(halo);
    canvas.drawCircle(center, halo.width / 2, paint);

    final wave = Path();
    final circle = Path()..addOval(bounds);
    for (var i = 0; i <= 64; i++) {
      final fraction = i / 64;
      final amplitude = waveform.isEmpty
          ? 0.0
          : waveform[(fraction * (waveform.length - 1)).round()];
      final offset =
          math.sin((fraction * 2 + phase * 3) * math.pi * 2) *
              (.028 + .04 * energy) +
          amplitude * .13;
      final point = Offset(
        bounds.left + fraction * bounds.width,
        center.dy + offset * bounds.height,
      );
      if (i == 0) {
        wave.moveTo(point.dx, point.dy);
      } else {
        wave.lineTo(point.dx, point.dy);
      }
    }
    wave
      ..lineTo(bounds.right, bounds.bottom)
      ..lineTo(bounds.left, bounds.bottom)
      ..close();
    canvas.save();
    canvas.clipPath(circle);
    paint.shader = const RadialGradient(
      center: Alignment(-.28, -.42),
      radius: .88,
      colors: [Color(0xffbbb5ad), Color(0xff666364), Color(0xff1f2530)],
    ).createShader(bounds);
    canvas.drawCircle(center, radius, paint);
    paint.shader = LinearGradient(
      begin: Alignment.topCenter,
      end: Alignment.bottomCenter,
      colors: [_accent, const Color(0xff746e67), const Color(0xff242931)],
      stops: const [.40, .69, 1],
    ).createShader(bounds);
    canvas.drawPath(wave, paint);
    paint.shader = const RadialGradient(
      center: Alignment(-.26, -.35),
      radius: .85,
      colors: [Color(0x64fff9ef), Colors.transparent],
    ).createShader(bounds);
    canvas.drawCircle(center, radius, paint);
    canvas.restore();
  }

  @override
  bool shouldRepaint(_LiquidPainter old) =>
      old.phase != phase || old.energy != energy || old.waveform != waveform;
}

class AssistantCaption extends StatelessWidget {
  const AssistantCaption(this.app, {super.key});

  final Pipo app;

  @override
  Widget build(BuildContext context) {
    final owner = _assistant(app);
    final hidden = app.pref('hideAiPetOrb', true);
    return IgnorePointer(
      child: ListenableBuilder(
        listenable: Listenable.merge([owner.caption, owner.live]),
        builder: (context, _) {
          final text = hidden && !owner.live.active
              ? owner.caption.value
              : null;
          return AnimatedSwitcher(
            duration: const Duration(milliseconds: 260),
            reverseDuration: const Duration(milliseconds: 180),
            transitionBuilder: (child, animation) => FadeTransition(
              opacity: animation,
              child: SlideTransition(
                position: Tween(
                  begin: const Offset(0, .33),
                  end: Offset.zero,
                ).animate(CurvedAnimation(parent: animation, curve: flipCurve)),
                child: child,
              ),
            ),
            child: text == null
                ? const SizedBox.shrink(key: ValueKey('hidden'))
                : ConstrainedBox(
                    key: ValueKey(text),
                    constraints: const BoxConstraints(maxWidth: 360),
                    child: DecoratedBox(
                      decoration: BoxDecoration(
                        color: _userBubble.withValues(alpha: .78),
                        borderRadius: BorderRadius.circular(22),
                      ),
                      child: Padding(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 14,
                          vertical: 9,
                        ),
                        child: Text(
                          text,
                          maxLines: 3,
                          overflow: TextOverflow.ellipsis,
                          style: const TextStyle(
                            fontSize: 13,
                            height: 18 / 13,
                            color: _chatInk,
                            fontWeight: FontWeight.w500,
                          ),
                        ),
                      ),
                    ),
                  ),
          );
        },
      ),
    );
  }
}

class AssistantLiveOverlay extends StatefulWidget {
  const AssistantLiveOverlay(this.app, {super.key});

  final Pipo app;

  @override
  State<AssistantLiveOverlay> createState() => _AssistantLiveOverlayState();
}

class _AssistantLiveOverlayState extends State<AssistantLiveOverlay>
    with SingleTickerProviderStateMixin {
  late final _live = _assistant(widget.app).live;
  late final _wave = AnimationController(
    vsync: this,
    duration: const Duration(seconds: 8),
  )..repeat();
  Offset? _dragged;

  @override
  void dispose() {
    _wave.dispose();
    super.dispose();
  }

  void _open() => widget.app.go(PageId.chat);

  @override
  Widget build(BuildContext context) => SafeArea(
    minimum: const EdgeInsets.fromLTRB(8, 0, 8, 80),
    child: LayoutBuilder(
      builder: (context, box) {
        final diameter = math.min(76.0, math.min(box.maxWidth, box.maxHeight));
        if (diameter < 24) return const SizedBox.shrink();
        final available = Offset(
          box.maxWidth - diameter,
          box.maxHeight - diameter,
        );
        final right = available.dx;
        final bottom = available.dy;

        Offset bounded(Offset point) =>
            Offset(point.dx.clamp(0, right), point.dy.clamp(0, bottom));
        final anchor = bounded(
          _dragged ??
              Offset(_live.dockRight ? right : 0, bottom * _live.dockHeight),
        );
        final toLeft = (anchor.dx + diameter / 2) >= box.maxWidth / 2;
        final sideSpace = toLeft ? anchor.dx - 6 : right - anchor.dx - 6;
        final beside = sideSpace >= 150;
        final width = math.min(280.0, beside ? sideSpace : box.maxWidth);
        final onTop = !beside && anchor.dy >= bottom - anchor.dy;
        final bubbleLeft = beside
            ? (toLeft ? anchor.dx - 6 - width : anchor.dx + diameter + 6)
            : (toLeft ? anchor.dx + diameter - width : anchor.dx).clamp(
                0.0,
                box.maxWidth - width,
              );
        final duration = _dragged == null
            ? const Duration(milliseconds: 260)
            : Duration.zero;
        final reduceMotion = MediaQuery.disableAnimationsOf(context);

        void place(bool dockRight) => setState(() {
          _live.dockRight = dockRight;
          _live.dockHeight = bottom > 0 ? anchor.dy / bottom : 0;
          _dragged = null;
        });

        return ListenableBuilder(
          listenable: _live,
          builder: (context, _) {
            final waiting =
                _live.phase == _CallPhase.connecting ||
                (_assistant(widget.app).pending && _live.caption.isEmpty);
            return Stack(
              fit: StackFit.expand,
              children: [
                if (waiting || _live.captions && _live.caption.isNotEmpty)
                  AnimatedPositioned(
                    duration: duration,
                    curve: flipCurve,
                    left: bubbleLeft,
                    width: width,
                    top: onTop
                        ? null
                        : beside
                        ? (anchor.dy + 6).clamp(
                            0.0,
                            math.max(0.0, box.maxHeight - 100),
                          )
                        : anchor.dy + diameter + 6,
                    bottom: onTop ? box.maxHeight - anchor.dy + 6 : null,
                    child: Align(
                      alignment: toLeft
                          ? Alignment.centerRight
                          : Alignment.centerLeft,
                      child: Material(
                        color: const Color(0xf1212939),
                        borderRadius: BorderRadius.circular(17),
                        child: InkWell(
                          borderRadius: BorderRadius.circular(17),
                          onTap: _open,
                          child: Padding(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 13,
                              vertical: 9,
                            ),
                            child: waiting
                                ? const _ThinkingDots()
                                : Text(
                                    _live.caption,
                                    maxLines: 4,
                                    overflow: TextOverflow.ellipsis,
                                    style: const TextStyle(
                                      color: _callInk,
                                      fontSize: 15,
                                      height: 23 / 15,
                                    ),
                                  ),
                          ),
                        ),
                      ),
                    ),
                  ),
                AnimatedPositioned(
                  duration: duration,
                  curve: flipCurve,
                  left: anchor.dx,
                  top: anchor.dy,
                  width: diameter,
                  height: diameter,
                  child: Semantics(
                    button: true,
                    label: '返回语音通话',
                    customSemanticsActions: {
                      const CustomSemanticsAction(label: '移到左侧'): () =>
                          place(false),
                      const CustomSemanticsAction(label: '移到右侧'): () =>
                          place(true),
                      const CustomSemanticsAction(label: '挂断通话'): _live.end,
                    },
                    child: Tooltip(
                      message: '返回语音通话',
                      child: GestureDetector(
                        behavior: HitTestBehavior.opaque,
                        onTap: _open,
                        onPanStart: (_) => setState(() => _dragged = anchor),
                        onPanUpdate: (event) => setState(
                          () => _dragged = bounded(
                            (_dragged ?? anchor) + event.delta,
                          ),
                        ),
                        onPanEnd: (_) =>
                            place((_dragged ?? anchor).dx >= right / 2),
                        onPanCancel: () =>
                            place((_dragged ?? anchor).dx >= right / 2),
                        child: AnimatedBuilder(
                          animation: Listenable.merge([_wave, _live.frame]),
                          builder: (_, _) => _LiquidSurface(
                            frame: _live.frame.value,
                            phase: reduceMotion ? 0 : _wave.value,
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
              ],
            );
          },
        );
      },
    ),
  );
}
