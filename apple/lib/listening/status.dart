part of '../listening.dart';

class _DistillStatus {
  const _DistillStatus({required this.label, this.running = false});

  final String label;
  final bool running;
}

/// Place at the top of the visible route's overlay. Only the chip itself is
/// interactive; the transparent area never intercepts browsing or controls.
class DistillStatusChip extends StatelessWidget {
  const DistillStatusChip(this.controller, {super.key});

  final ListeningController controller;

  @override
  Widget build(BuildContext context) => ValueListenableBuilder<_DistillStatus?>(
    valueListenable: controller._status,
    builder: (context, status, _) {
      final reducedMotion = MediaQuery.disableAnimationsOf(context);
      return SafeArea(
        bottom: false,
        child: Padding(
          padding: const EdgeInsets.fromLTRB(16, 6, 16, 0),
          child: Align(
            alignment: Alignment.topCenter,
            heightFactor: 1,
            child: IgnorePointer(
              ignoring: status == null,
              child: AnimatedSwitcher(
                duration: reducedMotion
                    ? Duration.zero
                    : const Duration(milliseconds: 220),
                reverseDuration: reducedMotion
                    ? Duration.zero
                    : const Duration(milliseconds: 180),
                transitionBuilder: (child, animation) => SlideTransition(
                  position: Tween<Offset>(
                    begin: const Offset(0, -1),
                    end: Offset.zero,
                  ).animate(animation),
                  child: FadeTransition(opacity: animation, child: child),
                ),
                child: status == null ? const SizedBox.shrink() : _chip(status),
              ),
            ),
          ),
        ),
      );
    },
  );

  Widget _chip(_DistillStatus status) => Material(
    key: ValueKey(status.running),
    color: const Color(0xe6151719),
    borderRadius: BorderRadius.circular(20),
    clipBehavior: Clip.antiAlias,
    child: InkWell(
      onTap: status.running ? controller.cancelTaste : controller.dismissError,
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            if (status.running) ...[
              const SizedBox(
                width: 40,
                child: LinearProgressIndicator(
                  minHeight: 2.5,
                  color: mint,
                  backgroundColor: Color(0x22ffffff),
                  borderRadius: BorderRadius.all(Radius.circular(20)),
                ),
              ),
              const SizedBox(width: 10),
            ],
            Flexible(
              child: Text(
                status.label,
                style: TextStyle(
                  color: status.running
                      ? const Color(0xffe9efff)
                      : const Color(0xffffb4b4),
                  fontSize: 12,
                  fontWeight: status.running
                      ? FontWeight.w500
                      : FontWeight.normal,
                ),
              ),
            ),
            const SizedBox(width: 12),
            Text(
              status.running ? '取消' : '知道了',
              style: const TextStyle(color: Color(0x99ffffff), fontSize: 11),
            ),
          ],
        ),
      ),
    ),
  );
}
