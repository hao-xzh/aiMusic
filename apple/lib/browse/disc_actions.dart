part of '../browse.dart';

/// The raised face follows its original moving plane. The buttons use its
/// resting outline so the pointer never has to chase a swaying hit target.
class _DiscActionOrbit extends StatelessWidget {
  const _DiscActionOrbit({
    required this.rim,
    required this.track,
    required this.actions,
    this.status,
  });
  final DiscMenuLayer rim;
  final Track track;
  final List<Widget> actions;
  final Widget? status;

  @override
  Widget build(BuildContext context) {
    final animation = ModalRoute.of(context)!.animation!;
    final size = MediaQuery.sizeOf(context);
    final plane = rim.measure();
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
      final target = Offset(
        outer.dx.clamp(77.0, math.max(77.0, size.width - 77)),
        outer.dy.clamp(65.0, math.max(65.0, size.height - 58)),
      );
      anchors.add((edge, target, fraction));
    }
    void dismiss() => Navigator.maybePop(context);
    return Stack(
      fit: StackFit.expand,
      children: [
        GestureDetector(
          behavior: HitTestBehavior.opaque,
          excludeFromSemantics: true,
          onTap: dismiss,
          onSecondaryTap: dismiss,
        ),
        rim.foreground(track, plane.diameter, animation),
        for (final (i, child) in actions.indexed)
          AnimatedBuilder(
            animation: animation,
            child: child,
            builder: (_, action) {
              final (from, to, fraction) = anchors[i];
              final delay = (.72 * fraction - .045).clamp(.0, .57);
              final t = ((animation.value - delay) / .43).clamp(0.0, 1.0);
              final reveal = Curves.easeOutCubic.transform(t);
              final slide = const Cubic(.24, .9, .32, 1.085).transform(t);
              final lift = to - from;
              final point =
                  Offset.lerp(from, to, slide)! +
                  Offset(lift.dy, -lift.dx) * (.14 * math.sin(t * math.pi));
              return Positioned(
                left: point.dx - 74,
                top: point.dy - 24,
                width: 148,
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
            left: bounds.center.dx - 132,
            top: bounds.center.dy - 30,
            width: 264,
            height: 60,
            child: Center(
              child: Material(
                color: discPanel,
                borderRadius: BorderRadius.circular(16),
                child: Padding(
                  padding: const EdgeInsets.all(10),
                  child: message,
                ),
              ),
            ),
          ),
      ],
    );
  }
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
                FittedBox(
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
              ],
            ),
          ),
        ),
      ),
    );
  }
}
