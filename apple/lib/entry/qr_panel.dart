import 'package:flutter/material.dart';

import '../core.dart';

class LoginQrPanel extends StatelessWidget {
  const LoginQrPanel({
    super.key,
    required this.image,
    required this.status,
    required this.onRefresh,
    this.desktop = false,
    this.imageWidth = 200,
    this.sideHeader,
  });

  final Widget? image;
  final String status;
  final VoidCallback? onRefresh;
  final bool desktop;
  final double imageWidth;
  final Widget? sideHeader;

  @override
  Widget build(BuildContext context) {
    final compact = phoneLandscape(context);
    final side = sideHeader != null;
    final controls = Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        ?sideHeader,
        SizedBox(height: compact && !side ? 4 : 14),
        Semantics(
          liveRegion: true,
          child: Text(
            status,
            textAlign: TextAlign.center,
            style: const TextStyle(color: DesktopPalette.paper, fontSize: 14),
          ),
        ),
        SizedBox(height: compact && !side ? 4 : 10),
        OutlinedButton(
          onPressed: onRefresh,
          style: OutlinedButton.styleFrom(
            foregroundColor: DesktopPalette.paper,
            shape: const StadiumBorder(),
            side: const BorderSide(color: DesktopPalette.line),
          ),
          child: const Text('刷新二维码'),
        ),
      ],
    );
    return Container(
      width: side ? 544 : 400,
      padding: EdgeInsets.symmetric(
        horizontal: compact ? 12 : 16,
        vertical: compact
            ? 8
            : desktop
            ? 26
            : 16,
      ),
      decoration: BoxDecoration(
        color: DesktopPalette.rail,
        borderRadius: BorderRadius.circular(26),
        border: Border.all(color: DesktopPalette.line),
      ),
      child: Flex(
        direction: side ? Axis.horizontal : Axis.vertical,
        mainAxisSize: MainAxisSize.min,
        children: [
          if (desktop) Text('扫码登录', style: DesktopPalette.heading(28)),
          if (image != null)
            Padding(
              padding: EdgeInsets.only(top: desktop ? 20 : 0),
              child: SizedBox(
                width: imageWidth,
                child: ClipRRect(
                  borderRadius: BorderRadius.circular(12),
                  child: image,
                ),
              ),
            ),
          if (side && image != null) const SizedBox(width: 16),
          if (side) Expanded(child: controls) else controls,
        ],
      ),
    );
  }
}
