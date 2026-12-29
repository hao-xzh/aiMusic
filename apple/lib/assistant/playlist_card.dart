part of '../assistant.dart';

extension _PlaylistResults on _Turn {
  Iterable<({String title, List<Track> tracks})> get playlists sync* {
    final groups = steps.where((step) => step.playlistKeys.isNotEmpty);
    if (groups.isEmpty) {
      // Older turns stored a flat preview. Only group it when a single queue
      // action accounts for the tracks, never combine separate Studio outputs.
      final actions = steps.where(
        (step) =>
            !step.failed &&
            (step.name == 'commit_queue' ||
                step.name == 'playback_tool' &&
                    const [
                      'play',
                      'replace',
                      'insert',
                      'append',
                    ].contains(step.subject)),
      );
      if (actions.length == 1 &&
          !steps.any(
            (step) =>
                step.name.contains('studio') || step.name.contains('mixtape'),
          )) {
        yield (
          title: _playlistTitle(actions.single, tracks.length),
          tracks: tracks,
        );
      }
      return;
    }
    final byKey = {for (final track in tracks) track.key: track};
    final shown = <List<String>>[];
    for (final step in groups) {
      final keys = step.playlistKeys;
      if (shown.any((previous) => listEquals(previous, keys))) continue;
      final songs = keys.map((key) => byKey[key]).whereType<Track>().toList();
      if (songs.length != keys.length) continue;
      shown.add(keys);
      yield (title: _playlistTitle(step, songs.length), tracks: songs);
    }
  }

  String _playlistTitle(_Step step, int count) {
    if (step.name == 'create_playlist_from_tracks' && step.subject.isNotEmpty) {
      return '${step.subject} · $count 首';
    }
    if (step.inserted || step.subject == 'insert') {
      return count == 1 ? '下一首播放' : '插播 · $count 首';
    }
    return '播放 · $count 首';
  }
}

class _PlaylistCard extends StatefulWidget {
  _PlaylistCard({
    required this.title,
    required this.subtitle,
    required Iterable<String> covers,
    required this.play,
  }) : cover =
           covers.where((source) => source.trim().isNotEmpty).firstOrNull ??
           defaultCover;

  final String title, subtitle, cover;
  final Future<void> Function() play;

  @override
  State<_PlaylistCard> createState() => _PlaylistCardState();
}

class _PlaylistCardState extends State<_PlaylistCard> {
  bool _loading = false;

  Future<void> _play() async {
    if (_loading) return;
    setState(() => _loading = true);
    try {
      await widget.play();
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  Widget _artwork(VoidCallback? action) => Stack(
    alignment: Alignment.center,
    children: [
      Positioned.fill(
        child: ShaderMask(
          blendMode: BlendMode.dstIn,
          shaderCallback: const LinearGradient(
            colors: [
              Colors.black,
              Colors.black,
              Color(0xe0000000),
              Color(0x47000000),
              Colors.transparent,
            ],
            stops: [0, .68, .82, .94, 1],
          ).createShader,
          child: Cover(widget.cover, size: 148),
        ),
      ),
      Center(
        child: DesktopHint(
          message: '播放',
          excludeFromSemantics: true,
          child: Semantics(
            container: true,
            label: '播放歌单，${widget.title}',
            button: true,
            enabled: action != null,
            onTap: action,
            excludeSemantics: true,
            child: IconButton(
              onPressed: action,
              style: IconButton.styleFrom(
                fixedSize: const Size.square(48),
                backgroundColor: const Color(0x94000000),
                foregroundColor: Colors.white,
              ),
              icon: _loading
                  ? const SizedBox.square(
                      dimension: 18,
                      child: CircularProgressIndicator(
                        strokeWidth: 1.5,
                        color: Colors.white,
                      ),
                    )
                  : const Icon(Icons.play_arrow_rounded, size: 28),
            ),
          ),
        ),
      ),
    ],
  );

  Widget _details(Color foreground) => Padding(
    padding: const EdgeInsets.fromLTRB(10, 14, 16, 14),
    child: Column(
      mainAxisAlignment: MainAxisAlignment.center,
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          widget.title,
          maxLines: 2,
          overflow: TextOverflow.ellipsis,
          style: TextStyle(
            fontSize: 14,
            height: 19 / 14,
            fontWeight: FontWeight.w600,
            color: foreground,
          ),
        ),
        if (widget.subtitle.isNotEmpty) ...[
          const SizedBox(height: 4),
          Text(
            widget.subtitle,
            maxLines: 2,
            overflow: TextOverflow.ellipsis,
            style: TextStyle(
              fontSize: 12,
              height: 17 / 12,
              color: foreground.withValues(alpha: .72),
            ),
          ),
        ],
      ],
    ),
  );

  @override
  Widget build(BuildContext context) {
    final action = _loading ? null : _play;
    return Padding(
      padding: const EdgeInsets.only(top: 10),
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 420, minHeight: 120),
        child: MiniPlayerSurface(
          cover: widget.cover,
          overHomeWall: false,
          builder: (context, foreground) => Material(
            type: MaterialType.transparency,
            child: InkWell(
              onTap: action,
              canRequestFocus: false,
              excludeFromSemantics: true,
              child: IntrinsicHeight(
                child: Row(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Expanded(flex: 35, child: _artwork(action)),
                    Expanded(flex: 65, child: _details(foreground)),
                  ],
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}
