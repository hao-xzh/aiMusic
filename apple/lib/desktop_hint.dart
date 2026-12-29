import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/gestures.dart' show PointerEnterEvent;
import 'package:flutter/material.dart';

// A desktop tooltip can outlive the tab under the pointer. Keep the accessible
// name on its button and paint only the floating label in the overlay, without
// reparenting a semantics node across routes (flutter/flutter#187198).
class DesktopHint extends StatefulWidget {
  const DesktopHint({
    super.key,
    required this.message,
    required this.child,
    this.excludeFromSemantics = false,
  });

  final String message;
  final Widget child;
  final bool excludeFromSemantics;

  @override
  State<DesktopHint> createState() => _DesktopHintState();
}

class _DesktopHintState extends State<DesktopHint> {
  Timer? _delay;
  OverlayEntry? _label;

  void _hide() {
    _delay?.cancel();
    _delay = null;
    _label?.remove();
    _label?.dispose();
    _label = null;
  }

  void _enter(PointerEnterEvent event) {
    _hide();
    if (event.buttons != 0 || widget.message.isEmpty) return;
    _delay = Timer(const Duration(milliseconds: 380), () {
      if (!mounted || ModalRoute.isCurrentOf(context) == false) return;
      final box = context.findRenderObject() as RenderBox?;
      final overlay = Overlay.maybeOf(context);
      if (overlay == null || box == null || !box.attached || !box.hasSize) {
        return;
      }
      final target = box.localToGlobal(
        box.size.center(Offset.zero),
        ancestor: overlay.context.findRenderObject(),
      );
      final message = widget.message;
      _label = OverlayEntry(
        builder: (context) => IgnorePointer(
          child: ExcludeSemantics(
            child: CustomSingleChildLayout(
              delegate: _HintPosition(target),
              child: TweenAnimationBuilder<double>(
                tween: Tween(begin: 0, end: 1),
                duration: const Duration(milliseconds: 120),
                builder: (_, opacity, child) =>
                    Opacity(opacity: opacity, child: child),
                child: Container(
                  constraints: const BoxConstraints(maxWidth: 320),
                  decoration: BoxDecoration(
                    color: const Color(0xeef7f7f7),
                    borderRadius: BorderRadius.circular(4),
                  ),
                  padding: const EdgeInsets.symmetric(
                    horizontal: 8,
                    vertical: 5,
                  ),
                  child: Text(
                    message,
                    maxLines: 3,
                    overflow: TextOverflow.ellipsis,
                    style: const TextStyle(
                      inherit: false,
                      color: Color(0xff141414),
                      fontSize: 12,
                    ),
                  ),
                ),
              ),
            ),
          ),
        ),
      );
      overlay.insert(_label!);
    });
  }

  @override
  void didUpdateWidget(DesktopHint oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.message != widget.message) _hide();
  }

  @override
  void deactivate() {
    _hide();
    super.deactivate();
  }

  @override
  Widget build(BuildContext context) {
    if (defaultTargetPlatform != TargetPlatform.macOS || kIsWeb) {
      return Tooltip(
        message: widget.message,
        excludeFromSemantics: widget.excludeFromSemantics,
        child: widget.child,
      );
    }
    return Semantics(
      tooltip: widget.excludeFromSemantics ? null : widget.message,
      child: MouseRegion(
        onEnter: _enter,
        onExit: (_) => _hide(),
        child: Listener(
          onPointerDown: (_) => _hide(),
          onPointerSignal: (_) => _hide(),
          child: widget.child,
        ),
      ),
    );
  }
}

class _HintPosition extends SingleChildLayoutDelegate {
  const _HintPosition(this.target);
  final Offset target;

  @override
  BoxConstraints getConstraintsForChild(BoxConstraints constraints) =>
      constraints.loosen();

  @override
  Offset getPositionForChild(Size size, Size childSize) => positionDependentBox(
    size: size,
    childSize: childSize,
    target: target,
    preferBelow: true,
    verticalOffset: 24,
  );

  @override
  bool shouldRelayout(_HintPosition oldDelegate) =>
      target != oldDelegate.target;
}
