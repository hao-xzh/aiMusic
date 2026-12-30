import 'dart:math' as math;
import 'dart:ui' as ui;
import 'package:flutter/material.dart';

import 'core.dart';
import 'desktop_film.dart';

const discInk = DesktopPalette.paper;
const discStock = DesktopPalette.background;
const discPanel = Color(0xfa202947);
const discRule = Color(0x36ffffff);
const discSerif = TextStyle(
  color: discInk,
  fontFamily: 'Baskerville',
  fontFamilyFallback: ['Songti SC', 'STSong'],
  height: 1.1,
  fontWeight: FontWeight.w500,
  letterSpacing: -.65,
);

String discDuration(Track track) {
  final s = track.durationMs ~/ 1000;
  return s > 0 ? '${s ~/ 60}:${(s % 60).toString().padLeft(2, '0')}' : '';
}

class DiscBackdrop extends StatelessWidget {
  const DiscBackdrop({
    super.key,
    required this.tint,
    this.accent,
    this.art,
    this.stock = discStock,
  });
  final Color tint;
  final Color stock;
  final Color? accent;
  final Widget? art;
  @override
  Widget build(BuildContext context) {
    final color = HSVColor.fromColor(tint);
    final body = color.saturation < .08 || color.value < .09
        ? Color.lerp(const Color(0xff52678e), tint, .30)!
        : tint;
    final key = accent ?? body;
    final rim = Color.lerp(body, const Color(0xff686381), .36)!;
    return RepaintBoundary(
      child: ColoredBox(
        color: stock,
        child: Stack(
          fit: StackFit.expand,
          children: [
            if (art != null)
              ExcludeSemantics(
                child: Opacity(
                  opacity: .55,
                  child: RepaintBoundary(child: art),
                ),
              ),
            Opacity(
              opacity: art == null ? 1 : .48,
              child: RepaintBoundary(
                child: CustomPaint(
                  painter: FilmLight(body, body, rim, key, catalogue: true),
                ),
              ),
            ),
            if (art != null) ...[
              // Shade the metadata and the ruler, leaving the rest of the
              // actual playlist print visible between the moving records.
              const DecoratedBox(
                decoration: BoxDecoration(
                  gradient: RadialGradient(
                    center: Alignment.topLeft,
                    radius: .68,
                    colors: [Color(0xc8080a10), Color(0x00080a10)],
                  ),
                ),
              ),
              const DecoratedBox(
                decoration: BoxDecoration(
                  gradient: LinearGradient(
                    begin: Alignment.topCenter,
                    end: Alignment.bottomCenter,
                    colors: [
                      Color(0x74080a10),
                      Color(0x00080a10),
                      Color(0x00080a10),
                      Color(0xad080a10),
                    ],
                    stops: [0, .17, .66, 1],
                  ),
                ),
              ),
            ] else ...[
              const DecoratedBox(
                decoration: BoxDecoration(
                  gradient: LinearGradient(
                    begin: Alignment.topCenter,
                    end: Alignment.bottomCenter,
                    colors: [
                      discStock,
                      Color(0x3012162e),
                      Color(0x0812162e),
                      Color(0x1d12162e),
                      discStock,
                    ],
                    stops: [0, .24, .50, .74, 1],
                  ),
                ),
              ),
              const DecoratedBox(
                decoration: BoxDecoration(
                  gradient: LinearGradient(
                    colors: [
                      Color(0xc412162e),
                      Color(0x0012162e),
                      Color(0x0012162e),
                      Color(0x9512162e),
                    ],
                    stops: [0, .26, .83, 1],
                  ),
                ),
              ),
            ],
            const RepaintBoundary(child: CustomPaint(painter: FilmGrain())),
          ],
        ),
      ),
    );
  }
}

const discIndexRowHeight = 52.0;
double discIndexRowExtent(BuildContext context) {
  if (!isPadDevice) return discIndexRowHeight;
  final scaler = MediaQuery.textScalerOf(context);
  final text =
      (scaler.scale(14) * 1.25).ceil() + (scaler.scale(12) * 1.18).ceil();
  // Two one-pixel margins and the gap between the title and artist.
  return math.max(discIndexRowHeight, text + 5.0);
}

Rect discIndexArtwork(int number, {double height = discIndexRowHeight}) =>
    Rect.fromLTWH(number >= 1000 ? 46 : 38, (height - 36) / 2, 36, 36);

class DiscIndexButton extends StatelessWidget {
  const DiscIndexButton({
    super.key,
    required this.onPressed,
    required this.above,
  });
  final VoidCallback? onPressed;
  final bool above;

  @override
  Widget build(BuildContext context) => Semantics(
    container: true,
    button: true,
    enabled: onPressed != null,
    label: '曲目索引',
    onTap: onPressed,
    excludeSemantics: true,
    child: TextButton(
      onPressed: onPressed,
      style: TextButton.styleFrom(
        foregroundColor: discInk,
        backgroundColor: const Color(0x82121729),
        disabledForegroundColor: Colors.white38,
        padding: const EdgeInsets.symmetric(horizontal: 12),
        minimumSize: const Size(0, 32),
        tapTargetSize: MaterialTapTargetSize.shrinkWrap,
        shape: const StadiumBorder(
          side: BorderSide(color: Color(0x55fff5df), width: .75),
        ),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Icon(
            Icons.queue_music_rounded,
            size: 18,
            color: onPressed == null ? null : DesktopPalette.gold,
          ),
          const SizedBox(width: 5),
          const Text(
            '曲目',
            style: TextStyle(
              fontWeight: FontWeight.w600,
              fontSize: 13,
              letterSpacing: .6,
            ),
          ),
          const SizedBox(width: 4),
          Icon(
            above
                ? Icons.keyboard_arrow_up_rounded
                : Icons.keyboard_arrow_down_rounded,
            size: 16,
          ),
        ],
      ),
    ),
  );
}

class DiscIndexSurface extends StatelessWidget {
  const DiscIndexSurface({super.key, required this.child});
  final Widget child;
  static double widthFor(double available) => (available * .57)
      .clamp(408.0, 604.0)
      .clamp(1.0, (available - 24).clamp(1.0, double.infinity));

  @override
  Widget build(BuildContext context) => Material(
    color: discPanel,
    elevation: 18,
    shadowColor: const Color(0xbb050916),
    surfaceTintColor: Colors.transparent,
    clipBehavior: Clip.antiAlias,
    shape: RoundedRectangleBorder(
      borderRadius: BorderRadius.circular(20),
      side: const BorderSide(color: Color(0x48fff5df), width: .8),
    ),
    child: Ink(
      decoration: const BoxDecoration(
        gradient: LinearGradient(
          begin: Alignment.topLeft,
          end: Alignment.bottomRight,
          colors: [Color(0x243e5281), Color(0x55141b34), Color(0x85161930)],
        ),
      ),
      child: child,
    ),
  );
}

class DiscIndexHeader extends StatelessWidget {
  const DiscIndexHeader({
    super.key,
    required this.title,
    required this.count,
    required this.actions,
    this.compact = false,
  });
  final String title;
  final int count;
  final List<Widget> actions;
  final bool compact;

  @override
  Widget build(BuildContext context) {
    final phone = phoneLayout(context);
    final heading = Text(
      title,
      maxLines: 1,
      overflow: TextOverflow.ellipsis,
      style: const TextStyle(
        color: discInk,
        fontSize: 16,
        fontWeight: FontWeight.w600,
        letterSpacing: .5,
      ),
    );
    final total = Text(
      '$count 首',
      maxLines: 1,
      overflow: TextOverflow.ellipsis,
      style: const TextStyle(
        color: DesktopPalette.muted,
        fontSize: 12,
        fontFeatures: [ui.FontFeature.tabularFigures()],
      ),
    );
    return Container(
      constraints: compact
          ? const BoxConstraints(minHeight: 44)
          : phone
          ? const BoxConstraints(minHeight: 54)
          : const BoxConstraints.tightFor(height: 54),
      margin: const EdgeInsets.fromLTRB(16, 0, 12, 4),
      decoration: const BoxDecoration(
        border: Border(
          bottom: BorderSide(width: .65, color: DesktopPalette.line),
        ),
      ),
      child: Row(
        children: [
          const Icon(
            Icons.queue_music_rounded,
            size: 21,
            color: DesktopPalette.gold,
          ),
          const SizedBox(width: 8),
          Expanded(
            child: phone && !compact
                ? Wrap(
                    spacing: 9,
                    crossAxisAlignment: WrapCrossAlignment.center,
                    children: [heading, total],
                  )
                : Row(
                    children: [
                      Flexible(child: heading),
                      const SizedBox(width: 9),
                      total,
                    ],
                  ),
          ),
          ...actions,
        ],
      ),
    );
  }
}

/// Metadata stays on a stable plane outside the projected disc.
class DiscInfo extends StatelessWidget {
  const DiscInfo(
    this.track, {
    super.key,
    this.compact = false,
    this.inlineMetadata = false,
    this.metadataOnly = false,
    this.end,
  });
  final Track track;
  final bool compact, inlineMetadata, metadataOnly;
  final Widget? end;

  static Widget heading(
    Track track, {
    Key? key,
    required bool compact,
    Widget? end,
  }) => Row(
    key: key,
    children: [
      Expanded(
        child: Text(
          track.title.toUpperCase(),
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
          style: discSerif.copyWith(fontSize: compact ? 22 : 28),
        ),
      ),
      ?end,
    ],
  );

  @override
  Widget build(BuildContext context) {
    final duration = discDuration(track);
    Widget row(String label, String value) => DecoratedBox(
      decoration: const BoxDecoration(
        border: Border(top: BorderSide(color: discRule, width: .55)),
      ),
      child: Padding(
        padding: EdgeInsets.symmetric(
          vertical: metadataOnly
              ? 1
              : compact
              ? 2.5
              : 4,
        ),
        child: Row(
          children: [
            Text(
              label,
              style: TextStyle(
                color: const Color(0xaaffffff),
                fontSize: compact ? 10 : 11,
                fontWeight: FontWeight.w500,
                letterSpacing: 1.3,
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: Text(
                value,
                textAlign: TextAlign.right,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(
                  color: discInk,
                  fontSize: compact ? 12 : 14,
                  height: 1.19,
                  letterSpacing: -.28,
                  fontWeight: FontWeight.w500,
                ),
              ),
            ),
          ],
        ),
      ),
    );
    return Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (!metadataOnly) ...[
          heading(track, compact: compact, end: end),
          SizedBox(height: compact ? 3 : 6),
        ],
        if (inlineMetadata)
          Text(
            [
              if (track.artist.isNotEmpty) track.artist,
              if (track.album.isNotEmpty) track.album,
              if (duration.isNotEmpty) duration,
            ].join(' · '),
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: const TextStyle(color: discInk, fontSize: 12, height: 1.19),
          )
        else ...[
          if (track.artist.isNotEmpty) row('歌手', track.artist),
          if (duration.isNotEmpty) row('时长', duration),
          if (track.album.isNotEmpty) row('专辑', track.album),
        ],
      ],
    );
  }
}

class DiscIndexRow extends StatefulWidget {
  const DiscIndexRow({
    super.key,
    required this.number,
    required this.track,
    required this.onTap,
    required this.selected,
    this.actions,
  });
  final int number;
  final Track track;
  final VoidCallback? onTap;
  final bool selected;
  final Widget? actions;
  @override
  State<DiscIndexRow> createState() => _DiscIndexRowState();
}

class _DiscIndexRowState extends State<DiscIndexRow> {
  bool _hover = false, _focus = false;

  @override
  Widget build(BuildContext context) {
    final inspect = _hover || _focus;
    final track = widget.track;
    final selected = widget.selected;
    final showActions =
        widget.actions != null &&
        (inspect ||
            isPadDevice ||
            phoneLayout(context) ||
            MediaQuery.accessibleNavigationOf(context));
    final tone = selected ? DesktopPalette.gold : discInk;
    const corners = BorderRadius.all(Radius.circular(11));
    final time = discDuration(track);
    return Semantics(
      selected: selected,
      child: Focus(
        canRequestFocus: false,
        onFocusChange: (value) {
          if (mounted && _focus != value) setState(() => _focus = value);
        },
        child: MouseRegion(
          onEnter: (_) => setState(() => _hover = true),
          onExit: (_) => setState(() => _hover = false),
          child: AnimatedContainer(
            duration: MediaQuery.disableAnimationsOf(context)
                ? Duration.zero
                : const Duration(milliseconds: 145),
            margin: const EdgeInsets.symmetric(vertical: 1),
            decoration: BoxDecoration(
              borderRadius: corners,
              color: selected
                  ? Color(inspect ? 0x30ffd277 : 0x20ffd277)
                  : inspect
                  ? const Color(0x17ffffff)
                  : Colors.transparent,
            ),
            child: Row(
              children: [
                Expanded(
                  child: InkWell(
                    borderRadius: corners,
                    onTap: widget.onTap,
                    child: Row(
                      children: [
                        SizedBox(
                          width: discIndexArtwork(widget.number).left,
                          child: Text(
                            widget.number.toString().padLeft(2, '0'),
                            textAlign: TextAlign.center,
                            style: TextStyle(
                              fontFeatures: const [
                                ui.FontFeature.tabularFigures(),
                              ],
                              fontWeight: selected
                                  ? FontWeight.w600
                                  : FontWeight.w400,
                              fontSize: 11.5,
                              color: selected ? tone : DesktopPalette.muted,
                            ),
                          ),
                        ),
                        ExcludeSemantics(
                          child: Cover(track.cover, size: 36, radius: 6),
                        ),
                        const SizedBox(width: 11),
                        Expanded(
                          child: Column(
                            mainAxisSize: MainAxisSize.min,
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                track.title,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(
                                  color: tone,
                                  fontSize: 14,
                                  height: 1.25,
                                  fontWeight: selected
                                      ? FontWeight.w600
                                      : FontWeight.w500,
                                ),
                              ),
                              if (track.artist.isNotEmpty) ...[
                                const SizedBox(height: 3),
                                Text(
                                  track.artist,
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  style: const TextStyle(
                                    color: DesktopPalette.muted,
                                    fontSize: 12,
                                    height: 1.18,
                                  ),
                                ),
                              ],
                            ],
                          ),
                        ),
                        if (!showActions && time.isNotEmpty)
                          Padding(
                            padding: const EdgeInsets.only(left: 12, right: 13),
                            child: Text(
                              time,
                              style: TextStyle(
                                color: selected ? tone : DesktopPalette.muted,
                                fontSize: 12,
                                fontFeatures: const [
                                  ui.FontFeature.tabularFigures(),
                                ],
                              ),
                            ),
                          ),
                      ],
                    ),
                  ),
                ),
                if (showActions)
                  Padding(
                    padding: const EdgeInsets.only(right: 7),
                    child: widget.actions,
                  ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class DiscIndexScroll extends StatelessWidget {
  const DiscIndexScroll({
    super.key,
    required this.controller,
    required this.child,
  });
  final ScrollController controller;
  final Widget child;
  @override
  Widget build(BuildContext context) => ScrollConfiguration(
    behavior: ScrollConfiguration.of(context).copyWith(scrollbars: false),
    child: RawScrollbar(
      controller: controller,
      thumbVisibility: true,
      trackVisibility: false,
      thumbColor: const Color(0x85bcc6df),
      thickness: 3.5,
      radius: const Radius.circular(3),
      crossAxisMargin: 5,
      mainAxisMargin: 10,
      child: child,
    ),
  );
}
