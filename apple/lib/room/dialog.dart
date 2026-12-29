part of '../room.dart';

class RoomDialog extends StatefulWidget {
  const RoomDialog(this.room, {super.key});

  final RoomController room;

  @override
  State<RoomDialog> createState() => _RoomDialogState();
}

class _RoomDialogState extends State<RoomDialog> {
  final _address = TextEditingController();
  final _code = TextEditingController();
  final _shareButton = GlobalKey();
  bool _initialized = false, _wasActive = false;

  RoomController get room => widget.room;

  @override
  void initState() {
    super.initState();
    _address.text = room.address;
    _changed();
    room.addListener(_changed);
    unawaited(room.loadSettings());
  }

  @override
  void didUpdateWidget(covariant RoomDialog oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.room == room) return;
    oldWidget.room.removeListener(_changed);
    _initialized = false;
    _changed();
    room.addListener(_changed);
    unawaited(room.loadSettings());
  }

  void _changed() {
    if (!_initialized && room.settingsReady) {
      _address.text = room.address;
      _initialized = true;
    }
    if (room.active && !_wasActive) _code.clear();
    _wasActive = room.active;
    if (mounted) setState(() {});
  }

  void _dismiss() => Navigator.of(context).pop();

  Future<void> _share(String invite) async {
    final box = _shareButton.currentContext?.findRenderObject() as RenderBox?;
    final anchor = box == null
        ? null
        : box.localToGlobal(Offset.zero) & box.size;
    await SharePlus.instance.share(
      ShareParams(text: invite, sharePositionOrigin: anchor),
    );
  }

  @override
  Widget build(BuildContext context) {
    final address = _address.text;
    final ready = room.settingsReady && !room.busy;
    final invite = room.inviteUrl;
    final resume = room.hasRoomFor(address);
    final saved = room.hasCodeFor(address);
    final codeEntered = _code.text.trim().isNotEmpty;
    final active = room.active;
    return AlertDialog(
      title: const Text('一起听'),
      scrollable: true,
      content: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 430),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          spacing: 12,
          children: [
            if (!active) ...[
              const Text('房间由服务端播放。重新打开一起听，可以继续原房间。'),
              TextField(
                controller: _address,
                enabled: ready,
                autocorrect: false,
                keyboardType: TextInputType.url,
                decoration: const InputDecoration(
                  labelText: '服务地址',
                  border: OutlineInputBorder(),
                ),
                onChanged: (_) => setState(() {}),
              ),
              TextField(
                controller: _code,
                enabled: ready,
                obscureText: true,
                autocorrect: false,
                enableSuggestions: false,
                decoration: InputDecoration(
                  labelText: '开房码',
                  hintText: saved ? '已保存，可直接开房' : null,
                  border: const OutlineInputBorder(),
                ),
                onChanged: (_) => setState(() {}),
              ),
            ] else ...[
              if (room.guestJoined) const Text('朋友已加入房间'),
              if (invite != null) ...[
                const Text(
                  '请朋友用 iPhone 相机扫码，或在 Safari 打开邀请链接。邀请 15 分钟内有效，仅能使用一次。',
                ),
                Center(
                  child: Semantics(
                    label: '一起听邀请二维码',
                    child: QrImageView(
                      data: invite,
                      size: 180,
                      backgroundColor: Colors.white,
                    ),
                  ),
                ),
              ],
              Row(
                children: [
                  const Expanded(child: Text('允许朋友搜我的网盘歌曲')),
                  Switch(
                    value: room.librarySharing,
                    onChanged: ready ? room.setLibrarySharing : null,
                  ),
                ],
              ),
              const Text('仅本房间，最多分享 3000 首的曲名、歌手、封面和时长。'),
              if (room.libraryBusy)
                Text(room.librarySharing ? '正在更新网盘搜索…' : '正在关闭网盘搜索…'),
              if (room.libraryNotice case final String message) Text(message),
            ],
            if (room.reconnecting) const Text('正在重新连接房间…'),
            if (room.returnedToLocal) const Text('已切回本机播放'),
            if (room.mediaStatus case final String message) Text(message),
            if (room.notice case final String message) Text(message),
            if (room.error case final String message)
              Text(
                message,
                style: TextStyle(color: Theme.of(context).colorScheme.error),
              ),
          ],
        ),
      ),
      actions: [
        if (active)
          TextButton(
            onPressed: room.busy ? null : room.close,
            child: Text(room.busy ? '正在结束…' : '结束房间'),
          )
        else
          TextButton(onPressed: _dismiss, child: const Text('关闭')),
        if (active && invite != null)
          TextButton(
            key: _shareButton,
            onPressed: room.busy ? null : () => _share(invite),
            child: const Text('分享邀请'),
          )
        else if (active)
          TextButton(onPressed: _dismiss, child: const Text('收起'))
        else
          TextButton(
            onPressed: ready && (resume || saved || codeEntered)
                ? () => room.open(address, _code.text)
                : null,
            child: Text(
              room.busy
                  ? '正在连接…'
                  : resume
                  ? '继续原房间'
                  : '开房',
            ),
          ),
      ],
    );
  }

  @override
  void dispose() {
    room.removeListener(_changed);
    _address.dispose();
    _code.dispose();
    super.dispose();
  }
}
