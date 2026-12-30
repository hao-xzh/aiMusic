import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/gestures.dart' show PointerEnterEvent;
import 'package:flutter/material.dart';

import 'core.dart' show DesktopPalette, isDesktop;

Widget desktopSettingsButton(
  VoidCallback action, {
  bool active = false,
  double size = 40,
}) => desktopDestination(
  '设置',
  Icons.settings_outlined,
  action,
  active: active,
  size: size,
);

Widget desktopDestination(
  String label,
  IconData icon,
  VoidCallback action, {
  bool active = false,
  double size = 40,
}) => Semantics(
  selected: active,
  child: DesktopHint(
    message: label,
    excludeFromSemantics: true,
    child: IconButton(
      onPressed: action,
      style: IconButton.styleFrom(
        backgroundColor: active ? const Color(0xff3a4166) : null,
        foregroundColor: active ? Colors.white : const Color(0xd9ffffff),
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(13)),
        fixedSize: Size.square(size),
        tapTargetSize: MaterialTapTargetSize.shrinkWrap,
      ),
      icon: Icon(icon, size: 20, semanticLabel: label),
    ),
  ),
);

// A desktop tooltip can outlive the tab under the pointer. Keep the accessible
// name on its button and paint only the floating label in the overlay, without
// reparenting a semantics node across routes (flutter/flutter#187198).
class DesktopHint extends StatefulWidget {
  const DesktopHint({
    super.key,
    required this.message,
    required this.child,
    this.excludeFromSemantics = false,
    this.visibleUnderRoute,
  });

  final String message;
  final Widget child;
  final bool excludeFromSemantics;
  final bool Function(BuildContext context)? visibleUnderRoute;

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
      if (!mounted ||
          (ModalRoute.isCurrentOf(context) == false &&
              widget.visibleUnderRoute?.call(context) != true)) {
        return;
      }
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
      final windows = defaultTargetPlatform == TargetPlatform.windows;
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
                    color: windows
                        ? DesktopPalette.panel
                        : const Color(0xeef7f7f7),
                    border: windows
                        ? Border.all(color: DesktopPalette.line, width: .8)
                        : null,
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
                    style: TextStyle(
                      inherit: false,
                      color: windows
                          ? DesktopPalette.paper
                          : const Color(0xff141414),
                      fontSize: 12,
                      fontWeight: windows ? FontWeight.w500 : null,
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
    if (!isDesktop || kIsWeb) {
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
