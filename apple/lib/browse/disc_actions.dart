part of '../browse.dart';

// Reserve the icon and its label before sizing the phone disc. Moving
// the entire orbit keeps adjacent actions apart near a screen edge.
class _PhoneOrbit {
  _PhoneOrbit(BuildContext context, DiscMenuOrigin origin, int count) {
    final size = MediaQuery.sizeOf(context);
    final safe = MediaQuery.viewPaddingOf(
      context,
    ).deflateRect(Offset.zero & size);
    final width = math.max(1.0, safe.width - 16);
    buttonWidth = (width * .31).clamp(76.0, 124.0);
    final spanX = math.max(0.0, (width - buttonWidth) / 2);
    // The 48px icon is centered 24px below the top of its 75px action.
    final spanY = math.max(0.0, (safe.height - 16 - 75) / 2);
    final radius = math.min(200.0, math.min(spanX, spanY));
    final extent = math.max(1.0, radius - math.min(34.0, radius * .34));
    final center = safe.center - const Offset(0, 13.5);
    final preferred = origin.frame?.center ?? center;
    // On short phones height limits the disc, but the two lower labels
    // still need a full button width between their centres.
    final labelReach = phoneLandscape(context) && count > 1
        ? (buttonWidth + 8) / (2 * math.sin(math.pi / count))
        : 0.0;
    final rx = math.min(spanX, math.max(radius + 9, labelReach));
    final ry = math.min(spanY, radius + 18);
    final offset = preferred - center;
    final hub =
        center +
        Offset(
          offset.dx.clamp(rx - spanX, spanX - rx),
          offset.dy.clamp(ry - spanY, spanY - ry),
        );
    disc = Rect.fromCircle(center: hub, radius: extent);
    reach = Offset(rx, ry);
  }

  late final double buttonWidth;
  late final Rect disc;
  late final Offset reach;

  Offset anchor(int index, int count) {
    final angle =
        (index + (count.isEven ? .5 : 0)) * 2 * math.pi / count - math.pi / 2;
    return disc.center +
        Offset(math.cos(angle) * reach.dx, math.sin(angle) * reach.dy);
  }
}

/// The raised face follows its original moving plane. The buttons use its
/// resting outline so the pointer never has to chase a swaying hit target.
class _DiscActionOrbit extends StatelessWidget {
  const _DiscActionOrbit({
    required this.rim,
    required this.phoneDisc,
    required this.track,
    required this.actions,
    this.status,
  });
  final DiscMenuLayer? rim;
  final DiscMenuOrigin? phoneDisc;
  final Track track;
  final List<Widget> actions;
  final Widget? status;

  @override
  Widget build(BuildContext context) {
    final animation = ModalRoute.of(context)!.animation!;
    final size = MediaQuery.sizeOf(context);
    final origin = phoneDisc;
    final phone = origin == null
        ? null
        : _PhoneOrbit(context, origin, actions.length);
    final plane = phone == null
        ? rim!.measure()
        : (edge: DiscMenuOrigin.edge(phone.disc), diameter: phone.disc.width);
    final buttonWidth = phone?.buttonWidth ?? 148.0;
    final curve = plane?.edge.computeMetrics().firstOrNull;
    if (curve == null || plane == null) {
      return GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: () => Navigator.maybePop(context),
      );
    }
    final bounds = plane.edge.getBounds();
    final compact = bounds.shortestSide < 280;
    final lift = compact ? 49.0 : 59.0;
    final anchors = <(Offset, Offset, double)>[];
    for (var i = 0; i < actions.length; i++) {
      // Equal arc lengths remain evenly spaced on an oblique print.
      final fraction =
          (actions.length.isEven ? .115 : .008) + i / actions.length;
      final tangent = curve.getTangentForOffset(fraction * curve.length)!;
      final normal = Offset(tangent.vector.dy, -tangent.vector.dx);
      final edge = tangent.position;
      final outer = edge + normal * (lift + math.max(0, -normal.dy) * 10);
      final target =
          phone?.anchor(i, actions.length) ??
          Offset(
            outer.dx.clamp(77.0, math.max(77.0, size.width - 77)),
            outer.dy.clamp(65.0, math.max(65.0, size.height - 58)),
          );
      anchors.add((edge, target, fraction));
    }
    void dismiss() {
      if (animation.status != AnimationStatus.reverse &&
          ModalRoute.isCurrentOf(context) == true) {
        Navigator.maybePop(context);
      }
    }

    final statusWidth = phone == null
        ? 264.0
        : math.min(264.0, phone.disc.width * .8);
    return Stack(
      fit: StackFit.expand,
      children: [
        GestureDetector(
          behavior: HitTestBehavior.opaque,
          excludeFromSemantics: true,
          onTap: dismiss,
          onSecondaryTap: dismiss,
        ),
        if (phone != null)
          origin!.foreground(track, phone.disc, animation)
        else
          rim!.foreground(track, plane.diameter, animation),
        for (final (i, child) in actions.indexed)
          AnimatedBuilder(
            animation: animation,
            child: child,
            builder: (_, action) {
              final (edge, to, fraction) = anchors[i];
              final from = phone == null
                  ? edge
                  : origin!.movingEdge(edge, phone.disc, animation.value);
              final delay = (.72 * fraction - .045).clamp(.0, .57);
              final t = ((animation.value - delay) / .43).clamp(0.0, 1.0);
              final reveal = Curves.easeOutCubic.transform(t);
              final slide = const Cubic(.24, .9, .32, 1.085).transform(t);
              final lift = to - from;
              final point =
                  Offset.lerp(from, to, slide)! +
                  Offset(lift.dy, -lift.dx) * (.14 * math.sin(t * math.pi));
              return Positioned(
                left: point.dx - buttonWidth / 2,
                top: point.dy - 24,
                width: buttonWidth,
                height: 75,
                child: IgnorePointer(
                  ignoring:
                      t < .5 || animation.status == AnimationStatus.reverse,
                  child: Transform.scale(
                    alignment: const Alignment(0, -.36),
                    scale: .58 + .42 * slide,
                    child: Opacity(opacity: reveal, child: action),
                  ),
                ),
              );
            },
          ),
        if (status case final message?)
          Positioned(
            left: (phone?.disc.center.dx ?? bounds.center.dx) - statusWidth / 2,
            top:
                (phone?.disc.center.dy ?? bounds.center.dy) -
                (phone == null ? 30 : 36),
            width: statusWidth,
            height: phone == null ? 60 : 72,
            child: Center(
              child: phone == null
                  ? _notice(message)
                  : FittedBox(
                      fit: BoxFit.scaleDown,
                      child: ConstrainedBox(
                        constraints: const BoxConstraints(maxWidth: 264),
                        child: IntrinsicWidth(child: _notice(message)),
                      ),
                    ),
            ),
          ),
      ],
    );
  }

  Widget _notice(Widget message) => Material(
    color: discPanel,
    borderRadius: BorderRadius.circular(16),
    child: Padding(padding: const EdgeInsets.all(10), child: message),
  );
}

class _DiscActionButton extends StatefulWidget {
  const _DiscActionButton({
    required this.icon,
    required this.label,
    required this.tint,
    required this.onPressed,
  });
  final IconData icon;
  final String label;
  final Color tint;
  final VoidCallback? onPressed;

  @override
  State<_DiscActionButton> createState() => _DiscActionButtonState();
}

class _DiscActionButtonState extends State<_DiscActionButton> {
  bool _hover = false, _focus = false;
  @override
  Widget build(BuildContext context) {
    final lit = _hover || _focus;
    final enabled = widget.onPressed != null;
    final icon = widget.tint == ink ? discInk : widget.tint;
    final speed = MediaQuery.disableAnimationsOf(context)
        ? Duration.zero
        : const Duration(milliseconds: 165);
    return Align(
      alignment: Alignment.topCenter,
      child: Semantics(
        button: true,
        label: widget.label,
        enabled: enabled,
        onTap: widget.onPressed,
        excludeSemantics: true,
        child: Material(
          type: MaterialType.transparency,
          child: InkWell(
            onTap: widget.onPressed,
            onHover: (v) => setState(() => _hover = v),
            onFocusChange: (v) => setState(() => _focus = v),
            overlayColor: const WidgetStatePropertyAll(Colors.transparent),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                AnimatedScale(
                  duration: speed,
                  scale: lit ? 1.105 : 1,
                  curve: Curves.easeOut,
                  child: Container(
                    width: 48,
                    height: 48,
                    padding: const EdgeInsets.all(2.4),
                    decoration: const BoxDecoration(
                      shape: BoxShape.circle,
                      gradient: SweepGradient(
                        colors: [
                          Color(0xff93a2c4),
                          Color(0xffedfaff),
                          Color(0xff858caa),
                          Color(0xffffe3ae),
                          Color(0xffa8c2ce),
                          Color(0xff8593b1),
                          Color(0xfff8f7fe),
                          Color(0xffc3d4ec),
                          Color(0xff93a2c4),
                        ],
                      ),
                      boxShadow: [
                        BoxShadow(
                          color: Color(0x78030714),
                          offset: Offset(0, 5),
                          blurRadius: 13,
                        ),
                      ],
                    ),
                    child: AnimatedContainer(
                      duration: speed,
                      decoration: BoxDecoration(
                        shape: BoxShape.circle,
                        border: Border.all(
                          color: const Color(0xae0f1730),
                          width: 1.15,
                        ),
                        gradient: RadialGradient(
                          center: const Alignment(-.62, -.80),
                          radius: 1.03,
                          colors: lit
                              ? const [Color(0xff758aaa), Color(0xff293855)]
                              : const [Color(0xff505f7e), Color(0xff121a2c)],
                        ),
                      ),
                      child: Icon(
                        widget.icon,
                        size: 24,
                        color: !enabled
                            ? DesktopPalette.muted
                            : lit && icon == discInk
                            ? DesktopPalette.gold
                            : icon,
                      ),
                    ),
                  ),
                ),
                const SizedBox(height: 7),
                Flexible(
                  child: FittedBox(
                    fit: BoxFit.scaleDown,
                    child: Text(
                      widget.label,
                      maxLines: 1,
                      style: TextStyle(
                        color: lit ? DesktopPalette.gold : discInk,
                        fontSize: 13,
                        height: 1.22,
                        fontWeight: FontWeight.w600,
                        shadows: const [
                          Shadow(
                            color: Colors.black,
                            blurRadius: 7,
                            offset: Offset(0, 1),
                          ),
                        ],
                      ),
                    ),
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}
