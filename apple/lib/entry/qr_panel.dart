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
  });

  final Widget? image;
  final String status;
  final VoidCallback? onRefresh;
  final bool desktop;
  final double imageWidth;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: 400,
      padding: EdgeInsets.symmetric(
        horizontal: 16,
        vertical: desktop ? 26 : 16,
      ),
      decoration: BoxDecoration(
        color: DesktopPalette.rail,
        borderRadius: BorderRadius.circular(26),
        border: Border.all(color: DesktopPalette.line),
      ),
      child: Column(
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
          const SizedBox(height: 14),
          Semantics(
            liveRegion: true,
            child: Text(
              status,
              textAlign: TextAlign.center,
              style: const TextStyle(color: DesktopPalette.paper, fontSize: 14),
            ),
          ),
          const SizedBox(height: 10),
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
      ),
    );
  }
}
