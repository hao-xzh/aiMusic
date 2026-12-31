import 'dart:async';
import 'dart:math' as math;
import 'dart:ui' as ui;

import 'package:flutter/foundation.dart';
import 'package:flutter/gestures.dart' show GestureBinding, PointerScrollEvent;
import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';
import 'package:flutter/services.dart';
import 'package:flutter_svg/flutter_svg.dart';

import 'core.dart';
import 'desktop_artwork.dart';
import 'desktop_hint.dart';
import 'desktop_disc.dart';
import 'desktop_disc_catalog.dart';
import 'windows_cover.dart';

part 'browse/home.dart';
part 'browse/desktop_home.dart';
part 'browse/desktop_song_menu.dart';
part 'browse/library.dart';
part 'browse/desktop_library.dart';
part 'browse/jewel_case.dart';
part 'browse/playlist_catalog.dart';
part 'browse/playlist_detail.dart';
part 'browse/desktop_playlist_detail.dart';
part 'browse/search.dart';
part 'browse/taste.dart';
part 'browse/desktop_taste.dart';
part 'browse/track_actions.dart';
part 'browse/disc_actions.dart';

const _pageEase = Cubic(.2, .76, .22, 1);
bool get _recordMenus =>
    sharedDesktopStyle &&
    !isPadDevice &&
    defaultTargetPlatform != TargetPlatform.macOS;
Color get _browseSheet => _recordMenus ? discPanel : const Color(0xff191f26);
Color get _sheetMuted => _recordMenus ? DesktopPalette.muted : muted;
TextStyle _sheetHeading(double size) =>
    _recordMenus ? DesktopPalette.heading(size) : _heading(size);
const _rowAccent = Color(0xffa4e8ff);

typedef LibraryFooter = Widget Function(Animation<double>, Animation<double>);

class BrowsePage extends StatelessWidget {
  const BrowsePage(this.app, {super.key, this.page, this.libraryFooter});
  final LibraryFooter? libraryFooter;
  final Pipo app;
  final PageId? page;

  @override
  Widget build(BuildContext context) {
    final child = switch (page ?? app.page) {
      PageId.home => _HomePage(app, key: const ValueKey(PageId.home)),
      PageId.library => _LibraryPage(
        app,
        footer: libraryFooter,
        key: const ValueKey(PageId.library),
      ),
      PageId.search => _SearchPage(app, key: const ValueKey(PageId.search)),
      PageId.taste => _TastePage(app, key: const ValueKey(PageId.taste)),
      _ => const SizedBox.shrink(),
    };
    return ColoredBox(
      color: appBackground,
      child: AnimatedSwitcher(
        duration: const Duration(milliseconds: 240),
        reverseDuration: const Duration(milliseconds: 150),
        switchInCurve: _pageEase,
        transitionBuilder: (child, animation) => FadeTransition(
          opacity: animation,
          child: SlideTransition(
            position: Tween(
              begin: const Offset(0, .025),
              end: Offset.zero,
            ).animate(animation),
            child: child,
          ),
        ),
        child: child,
      ),
    );
  }
}

String _sourceName(String provider) => switch (provider) {
  'netease' => '网易云音乐',
  'qq' => 'QQ 音乐',
  'local' => '本机',
  _ => provider,
};

class _SourceIcon extends StatelessWidget {
  const _SourceIcon(this.provider, {required this.color, this.size = 16});
  final String provider;
  final Color color;
  final double size;

  @override
  Widget build(BuildContext context) {
    final resource = switch (provider) {
      'netease' => 'netease',
      'qq' => 'qq_music',
      _ => null,
    };
    if (resource == null) {
      return Icon(
        Icons.music_note_rounded,
        color: color,
        size: size,
        semanticLabel: _sourceName(provider),
      );
    }
    return SvgPicture.asset(
      'assets/ic_source_$resource.svg',
      width: size,
      height: size,
      semanticsLabel: _sourceName(provider),
      colorFilter: ColorFilter.mode(color, BlendMode.srcIn),
    );
  }
}

Widget _sourceIcons(Iterable<String> providers, Color color, double size) =>
    Row(
      mainAxisSize: MainAxisSize.min,
      spacing: 5,
      children: [
        for (final id in providers.toSet())
          _SourceIcon(id, color: color, size: size),
      ],
    );

class _Brand extends StatelessWidget {
  const _Brand(this.app, {this.coverGlass = false, this.onSearch});
  final Pipo app;
  final bool coverGlass;
  final VoidCallback? onSearch;

  @override
  Widget build(BuildContext context) => SizedBox(
    height: 56,
    child: Row(
      children: [
        PipoVinylLogo(playing: app.playing),
        const SizedBox(width: 10),
        const Expanded(
          child: Text(
            'PIPO',
            style: TextStyle(
              fontSize: 18,
              letterSpacing: 3,
              fontWeight: FontWeight.w500,
            ),
          ),
        ),
        _toolbarButton(
          Icons.search_rounded,
          '搜索',
          onSearch ?? () => app.go(PageId.search),
          glass: coverGlass,
        ),
        _toolbarButton(
          Icons.settings_rounded,
          '设置',
          () => app.go(PageId.settings),
          glass: coverGlass,
        ),
      ],
    ),
  );
}

class PipoVinylLogo extends StatefulWidget {
  const PipoVinylLogo({super.key, required this.playing});
  final bool playing;

  @override
  State<PipoVinylLogo> createState() => _VinylLogoState();
}

class _VinylLogoState extends State<PipoVinylLogo>
    with SingleTickerProviderStateMixin {
  late final AnimationController _spin = AnimationController(
    vsync: this,
    duration: const Duration(seconds: 5),
  );
  Timer? _intro;
  bool _introduced = false;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (!_introduced && !MediaQuery.disableAnimationsOf(context)) {
      _introduced = true;
      _intro = Timer(const Duration(milliseconds: 1800), () {
        _intro = null;
        if (mounted) _update();
      });
    }
    _update();
  }

  @override
  void didUpdateWidget(covariant PipoVinylLogo oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.playing != widget.playing) _update();
  }

  void _update() {
    if ((widget.playing || _intro != null) &&
        !MediaQuery.disableAnimationsOf(context)) {
      if (!_spin.isAnimating) _spin.repeat();
    } else {
      _spin.stop();
    }
  }

  @override
  void dispose() {
    _intro?.cancel();
    _spin.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => ClipRRect(
    borderRadius: BorderRadius.circular(7.04),
    child: ColoredBox(
      color: const Color(0xfffaf9f7),
      child: SizedBox.square(
        dimension: 32,
        child: Stack(
          fit: StackFit.expand,
          children: [
            RotationTransition(
              turns: _spin,
              child: SvgPicture.string(_vinylDisc),
            ),
            SvgPicture.string(_vinylNeedle),
          ],
        ),
      ),
    ),
  );
}

const _vinylDisc =
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 384 384">'
    '<path fill="#111111" fill-rule="evenodd" '
    'd="M192,56 A136,136 0,1 1,192,328 A136,136 0,1 1,192,56 Z '
    'M192,169 A23,23 0,1 1,192,215 A23,23 0,1 1,192,169 Z '
    'M192,87 A105,105 0,0 1,296.916,196.199 A5,5 0,0 1,286.924,195.799 '
    'A95,95 0,0 0,192,97 A5,5 0,0 1,192,87 Z"/></svg>';

const _vinylNeedle =
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 384 384">'
    '<defs><clipPath id="disc"><circle cx="192" cy="192" r="136.5"/></clipPath></defs>'
    '<path clip-path="url(#disc)" fill="#FAF9F7" d="M84,334 L115,223 L157,226 L116,334 Z"/>'
    '</svg>';

class _VinylPlaceholder extends CustomPainter {
  const _VinylPlaceholder();

  @override
  void paint(Canvas canvas, Size size) {
    final center = size.center(Offset.zero);
    final side = size.shortestSide;
    final paint = Paint();
    canvas.drawRect(Offset.zero & size, paint..color = const Color(0xff29313a));
    canvas.drawCircle(
      center,
      side * .43,
      paint..color = const Color(0xff101319),
    );
    canvas.drawCircle(
      center,
      side * .12,
      paint..color = const Color(0xffb9c5cd),
    );
    canvas.drawCircle(center, side * .024, paint..color = Colors.black);
  }

  @override
  bool shouldRepaint(covariant _VinylPlaceholder oldDelegate) => false;
}

Widget phoneSettingsButton(Pipo app) => _toolbarButton(
  Icons.settings_outlined,
  '设置',
  () => app.go(PageId.settings),
);

Widget _toolbarButton(
  IconData icon,
  String label,
  VoidCallback? onPressed, {
  bool glass = false,
  Color color = ink,
}) => IconButton(
  tooltip: label,
  onPressed: onPressed,
  style: glass
      ? IconButton.styleFrom(backgroundColor: const Color(0x70000000))
      : null,
  icon: Icon(icon, color: color, size: 24),
);

Widget _playButton(
  VoidCallback? onPressed, {
  double size = 54,
  bool playing = false,
  String label = '播放歌单',
  Color onInk = bg,
}) => SizedBox.square(
  dimension: size,
  child: IconButton.filled(
    tooltip: playing ? '暂停' : label,
    onPressed: onPressed,
    style: IconButton.styleFrom(
      backgroundColor: ink,
      foregroundColor: onInk,
      disabledBackgroundColor: ink.withValues(alpha: .42),
      disabledForegroundColor: onInk,
    ),
    icon: Icon(
      playing ? Icons.pause_rounded : Icons.play_arrow_rounded,
      size: size * .61,
    ),
  ),
);

class _Notice extends StatelessWidget {
  const _Notice(this.text, {this.action, this.onAction, this.inline = false});
  final String text;
  final String? action;
  final VoidCallback? onAction;
  final bool inline;

  @override
  Widget build(BuildContext context) {
    final message = Text(
      text,
      style: TextStyle(color: _sheetMuted, fontSize: 14),
    );
    final button = action == null
        ? null
        : TextButton(
            onPressed: onAction,
            style: TextButton.styleFrom(
              foregroundColor: _recordMenus ? DesktopPalette.gold : ink,
            ),
            child: Text(action!),
          );
    if (inline) {
      return Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Flexible(child: message),
          ?button,
        ],
      );
    }
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 12),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [message, ?button],
      ),
    );
  }
}

class _EmptyArtwork extends StatelessWidget {
  const _EmptyArtwork(this.kind, {this.size = 162});
  final String kind;
  final double size;

  @override
  Widget build(BuildContext context) => Center(
    child: usesDesktopLayout || phoneLayout(context)
        ? SizedBox(
            width: size * 1.48,
            height: size,
            child: const DesktopArtwork(DesktopScene.empty),
          )
        : DesktopArtwork(
            switch (kind) {
              'search' => DesktopScene.results,
              'taste' => DesktopScene.taste,
              _ => DesktopScene.empty,
            },
            width: size,
            height: size,
          ),
  );
}

Widget _artwork(String source, {double? size, double radius = 9}) =>
    source.isEmpty
    ? Container(
        width: size,
        height: size,
        decoration: BoxDecoration(
          color: const Color(0xff14202c),
          borderRadius: BorderRadius.circular(radius),
        ),
        alignment: Alignment.center,
        child: const Icon(Icons.music_note_rounded, color: muted),
      )
    : Cover(source, size: size, radius: radius);

class _TrackRow extends StatelessWidget {
  const _TrackRow(
    this.track, {
    super.key,
    required this.onPlay,
    this.onMore,
    this.current = false,
    this.sourceLabel = false,
    this.sourceIcon = false,
  });
  final Track track;
  final VoidCallback onPlay;
  final VoidCallback? onMore;
  final bool current, sourceLabel, sourceIcon;

  @override
  Widget build(BuildContext context) => InkWell(
    onTap: onPlay,
    onLongPress: onMore,
    onSecondaryTap: onMore,
    child: ConstrainedBox(
      constraints: const BoxConstraints(minHeight: 60),
      child: Row(
        children: [
          _artwork(track.cover, size: 46),
          Expanded(
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    track.title,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(
                      color: current ? _rowAccent : ink,
                      fontSize: 16,
                    ),
                  ),
                  Row(
                    children: [
                      Flexible(
                        child: Text(
                          [
                            if (sourceLabel) _sourceName(track.provider),
                            if (track.artist.isNotEmpty) track.artist,
                          ].join(' · '),
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: const TextStyle(color: muted, fontSize: 13),
                        ),
                      ),
                      if (sourceIcon) ...[
                        const SizedBox(width: 6),
                        _SourceIcon(track.provider, color: muted, size: 13),
                      ],
                    ],
                  ),
                ],
              ),
            ),
          ),
          if (onMore != null)
            IconButton(
              tooltip: '${track.title}的歌曲操作',
              icon: const Icon(Icons.more_horiz_rounded, color: muted),
              onPressed: onMore,
            ),
        ],
      ),
    ),
  );
}

TextStyle _heading(double size, {Color color = ink, double? spacing}) =>
    TextStyle(
      color: color,
      fontSize: size,
      fontWeight: FontWeight.w600,
      letterSpacing: spacing,
    );

Iterable<Track> _uniqueTracks(Iterable<Track> tracks) sync* {
  final seen = <String>{};
  for (final track in tracks) {
    if (seen.add(track.key)) yield track;
  }
}

Future<void> _play(
  Pipo app,
  List<Track> tracks, {
  int start = 0,
  bool inline = false,
}) async {
  if (tracks.isEmpty) return;
  final page = app.page;
  final navigation = app.navigationRevision;
  var selection = app.playbackSelectionRevision;
  bool current() =>
      app.page == page &&
      app.navigationRevision == navigation &&
      app.playbackSelectionRevision == selection;
  try {
    final playback = app.play(tracks, start: start);
    selection = app.playbackSelectionRevision;
    await playback;
    if (inline || !current() || app.current?.key != tracks[start].key) return;
    if (!app.externalPlayback &&
        app.playbackError != null &&
        !app.playing &&
        !app.loading) {
      return;
    }
    app.go(PageId.player);
  } catch (_) {
    if (current()) app.report('无法播放，请稍后重试');
  }
}

Future<T?> _browseModal<T>(BuildContext context, WidgetBuilder builder) =>
    showModalBottomSheet<T>(
      context: context,
      useSafeArea: true,
      isScrollControlled: true,
      showDragHandle: true,
      backgroundColor: _recordMenus ? null : _browseSheet,
      constraints: const BoxConstraints(maxWidth: 620),
      builder: !_recordMenus
          ? builder
          : (context) => Padding(
              padding: EdgeInsets.only(
                bottom: MediaQuery.viewInsetsOf(context).bottom,
              ),
              child: builder(context),
            ),
    );

Widget _sheetContents(BuildContext context, List<Widget> children) {
  final contents = ConstrainedBox(
    constraints: const BoxConstraints(maxHeight: 660),
    child: SafeArea(
      top: false,
      child: SingleChildScrollView(
        padding: EdgeInsets.fromLTRB(
          24,
          6,
          24,
          _recordMenus ? 18 : 18 + MediaQuery.viewInsetsOf(context).bottom,
        ),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          mainAxisSize: MainAxisSize.min,
          children: children,
        ),
      ),
    ),
  );
  if (!_recordMenus) return contents;
  return Theme(
    data: DesktopPalette.popupTheme(Theme.of(context)),
    child: ListTileTheme.merge(
      textColor: discInk,
      iconColor: DesktopPalette.muted,
      selectedColor: DesktopPalette.gold,
      selectedTileColor: DesktopPalette.gold.withValues(alpha: .10),
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(10)),
      child: contents,
    ),
  );
}

class _FadedCover extends StatelessWidget {
  const _FadedCover(
    this.url, {
    required this.surface,
    this.blend = true,
    this.alignment = Alignment.center,
  });
  final String url;
  final Color surface;
  final bool blend;
  final Alignment alignment;

  @override
  Widget build(BuildContext context) {
    if (url.isEmpty) return ColoredBox(color: surface);
    return Stack(
      fit: StackFit.expand,
      children: [
        _CoverImage(url, alignment: alignment),
        if (blend) _coverShade(surface),
      ],
    );
  }
}

Widget _coverShade(Color surface, {double amount = 1}) => DecoratedBox(
  decoration: BoxDecoration(
    gradient: LinearGradient(
      begin: Alignment.topCenter,
      end: Alignment.bottomCenter,
      colors: [
        surface.withValues(alpha: .14 * amount),
        surface.withValues(alpha: .23 * amount),
        surface.withValues(alpha: surface.a * amount),
      ],
      stops: const [0, .45, 1],
    ),
  ),
);

class _CoverImage extends StatelessWidget {
  const _CoverImage(this.url, {this.alignment = Alignment.center});
  final String url;
  final Alignment alignment;

  @override
  Widget build(BuildContext context) => Image(
    image: coverProvider(url),
    fit: BoxFit.cover,
    alignment: alignment,
    gaplessPlayback: true,
    errorBuilder: (_, _, _) =>
        Image.asset(defaultCover, fit: BoxFit.cover, alignment: alignment),
  );
}

class _ArtworkTint extends StatefulWidget {
  const _ArtworkTint(
    this.url,
    this.fallback, {
    required this.builder,
    this.retainWhileLoading = false,
  });
  final String url;
  final Color fallback;
  final bool retainWhileLoading;
  final Widget Function(Color) builder;

  @override
  State<_ArtworkTint> createState() => _ArtworkTintState();
}

class _ArtworkTintState extends State<_ArtworkTint> {
  static final _cached = <String, Color>{};
  ImageStream? _stream;
  ImageStreamListener? _listener;
  Color? _sample;
  int _generation = 0;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (_stream == null) _listen();
  }

  @override
  void didUpdateWidget(covariant _ArtworkTint oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.url != widget.url) {
      _detach();
      _listen();
    }
  }

  void _listen() {
    final url = widget.url;
    final cached = _cached[url];
    final local = isLocalPath(url) || Uri.tryParse(url)?.scheme == 'file';
    if (cached != null ||
        (!local && !url.startsWith('http') && !url.startsWith('//'))) {
      _sample = cached;
      return;
    }
    // Avoid flashing the fallback between a scroll and its first decoded frame.
    if (!widget.retainWhileLoading) _sample = null;
    final generation = _generation;
    void fallback() {
      if (mounted && generation == _generation && _sample != null) {
        setState(() => _sample = null);
      }
    }

    _stream = ResizeImage(
      coverProvider(url),
      width: 32,
      height: 32,
    ).resolve(createLocalImageConfiguration(context));
    _listener = ImageStreamListener((info, _) async {
      try {
        if (!mounted || generation != _generation) return;
        final bytes = await info.image.toByteData(
          format: ui.ImageByteFormat.rawRgba,
        );
        if (!mounted || generation != _generation) return;
        if (bytes == null) {
          fallback();
          return;
        }
        final width = info.image.width;
        final height = info.image.height;
        var red = 0, green = 0, blue = 0, count = 0;
        for (var y = 0; y < height; y += 2) {
          for (var x = 0; x < width; x += 2) {
            if (x > width * .22 && x < width * .78 && y < height * .72) {
              continue;
            }
            final at = (y * width + x) * 4;
            if (bytes.getUint8(at + 3) < 200) continue;
            red += bytes.getUint8(at);
            green += bytes.getUint8(at + 1);
            blue += bytes.getUint8(at + 2);
            count++;
          }
        }
        if (count == 0) {
          fallback();
          return;
        }
        final result = Color.fromARGB(
          255,
          red ~/ count,
          green ~/ count,
          blue ~/ count,
        );
        if (_cached.length >= 96) _cached.remove(_cached.keys.first);
        _cached[url] = result;
        if (_sample != result) setState(() => _sample = result);
      } on Exception {
        fallback();
      } finally {
        info.dispose();
      }
    }, onError: (_, _) => fallback());
    _stream!.addListener(_listener!);
  }

  void _detach() {
    _generation++;
    if (_listener != null) _stream?.removeListener(_listener!);
    _stream = null;
    _listener = null;
  }

  @override
  void dispose() {
    _detach();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => TweenAnimationBuilder<Color?>(
    tween: ColorTween(end: _sample ?? widget.fallback),
    duration: const Duration(milliseconds: 260),
    builder: (_, color, _) => widget.builder(color ?? widget.fallback),
  );
}
