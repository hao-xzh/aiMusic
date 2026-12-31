part of '../entry.dart';

const _welcomeBg = Color(0xfff6f7f3);
const _welcomeInk = Color(0xff141817);
const _welcomeMuted = Color(0xff747975);

class _Welcome extends StatelessWidget {
  const _Welcome(this.app);

  final Pipo app;

  @override
  Widget build(BuildContext context) =>
      _desktopEntry ? _DesktopWelcome(app) : _mobile();

  Widget _mobile() => AnnotatedRegion<SystemUiOverlayStyle>(
    value: SystemUiOverlayStyle.dark,
    child: ColoredBox(
      color: _welcomeBg,
      child: SafeArea(
        child: LayoutBuilder(
          builder: (context, space) {
            final shortLandscape =
                space.maxWidth >= 520 &&
                space.maxHeight < 560 &&
                space.maxWidth > space.maxHeight;
            final wide = space.maxWidth >= 780;
            final compact = space.maxHeight < 740;
            final narrow = space.maxWidth < 360;
            final inset = narrow ? 24.0 : 28.0;
            final intro = Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                const _WelcomeBrand(),
                SizedBox(
                  height: shortLandscape
                      ? 18
                      : compact
                      ? 34
                      : 60,
                ),
                const Text(
                  '嗨，欢迎来到 PIPO',
                  style: TextStyle(
                    color: _welcomeInk,
                    fontSize: 19,
                    height: 28 / 19,
                  ),
                ),
                SizedBox(height: shortLandscape ? 12 : 22),
                Text(
                  '好音乐，\n也在等你。',
                  style: TextStyle(
                    color: _welcomeInk,
                    fontSize: shortLandscape
                        ? 36
                        : wide
                        ? 54
                        : narrow
                        ? 42
                        : 46,
                    height: 1.3,
                    fontWeight: FontWeight.bold,
                    letterSpacing: -1,
                  ),
                ),
                const SizedBox(height: 20),
                const Text(
                  '带上你的歌单，遇见新的喜欢。',
                  style: TextStyle(
                    color: _welcomeMuted,
                    fontSize: 16,
                    height: 1.5,
                  ),
                ),
              ],
            );
            final actions = Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                const Text(
                  '让熟悉的旋律，带来一点新鲜。',
                  style: TextStyle(
                    color: _welcomeMuted,
                    fontSize: 15,
                    height: 23 / 15,
                  ),
                ),
                SizedBox(height: shortLandscape ? 14 : 26),
                _EntryPress(
                  label: '连接我的音乐',
                  color: _welcomeInk,
                  foreground: Colors.white,
                  height: shortLandscape ? 50 : 58,
                  onTap: () => app.go(PageId.login),
                  child: const Row(
                    children: [
                      SizedBox(width: 24),
                      Expanded(
                        child: Text(
                          '连接我的音乐',
                          textAlign: TextAlign.center,
                          style: TextStyle(
                            fontSize: 20,
                            height: 1.4,
                            fontWeight: FontWeight.w600,
                          ),
                        ),
                      ),
                      Icon(Icons.arrow_forward_rounded, size: 24),
                    ],
                  ),
                ),
                const SizedBox(height: 12),
                const Text(
                  '支持网易云音乐 · QQ 音乐',
                  textAlign: TextAlign.center,
                  style: TextStyle(
                    color: _welcomeMuted,
                    fontSize: 13,
                    height: 20 / 13,
                  ),
                ),
                SizedBox(height: shortLandscape ? 4 : 14),
                Center(
                  child: _EntryPress(
                    label: '先逛逛',
                    foreground: _welcomeInk,
                    onTap: () => app.go(PageId.home),
                    child: const Text(
                      '先逛逛',
                      style: TextStyle(
                        fontSize: 17,
                        height: 24 / 17,
                        fontWeight: FontWeight.w500,
                      ),
                    ),
                  ),
                ),
              ],
            );
            if (shortLandscape) {
              return SingleChildScrollView(
                padding: const EdgeInsets.symmetric(
                  horizontal: 24,
                  vertical: 12,
                ),
                child: ConstrainedBox(
                  constraints: BoxConstraints(
                    minHeight: math.max(0, space.maxHeight - 24),
                  ),
                  child: Row(
                    children: [
                      Expanded(child: intro),
                      const SizedBox(width: 28),
                      Expanded(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.stretch,
                          children: [
                            SizedBox(
                              height: (space.maxHeight - 233).clamp(
                                82.0,
                                178.0,
                              ),
                              child: const _Ribbon(),
                            ),
                            const SizedBox(height: 10),
                            actions,
                          ],
                        ),
                      ),
                    ],
                  ),
                ),
              );
            }
            if (wide) {
              return SingleChildScrollView(
                padding: const EdgeInsets.all(40),
                child: ConstrainedBox(
                  constraints: BoxConstraints(minHeight: space.maxHeight - 80),
                  child: Center(
                    child: ConstrainedBox(
                      constraints: const BoxConstraints(maxWidth: 1240),
                      child: Row(
                        children: [
                          SizedBox(
                            width: math.min(400, space.maxWidth * .42),
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.stretch,
                              children: [
                                intro,
                                const SizedBox(height: 56),
                                actions,
                              ],
                            ),
                          ),
                          const SizedBox(width: 24),
                          Expanded(
                            child: SizedBox(
                              height: math.min(500, space.maxWidth * .37),
                              child: const _Ribbon(),
                            ),
                          ),
                        ],
                      ),
                    ),
                  ),
                ),
              );
            }
            final width = math.min(space.maxWidth, 560.0);
            return Align(
              alignment: Alignment.topCenter,
              child: SizedBox(
                width: width,
                child: SingleChildScrollView(
                  child: ConstrainedBox(
                    constraints: BoxConstraints(minHeight: space.maxHeight),
                    child: Padding(
                      padding: EdgeInsets.only(
                        top: compact ? 18 : 44,
                        bottom: 24,
                      ),
                      child: Column(
                        mainAxisAlignment: MainAxisAlignment.spaceBetween,
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          Padding(
                            padding: EdgeInsets.symmetric(horizontal: inset),
                            child: intro,
                          ),
                          SizedBox(
                            height: (width * .60).clamp(190.0, 330.0),
                            child: const _Ribbon(),
                          ),
                          Padding(
                            padding: EdgeInsets.symmetric(horizontal: inset),
                            child: actions,
                          ),
                        ],
                      ),
                    ),
                  ),
                ),
              ),
            );
          },
        ),
      ),
    ),
  );
}

class _WelcomeBrand extends StatelessWidget {
  const _WelcomeBrand({this.desktop = false});
  final bool desktop;

  @override
  Widget build(BuildContext context) => Row(
    children: [
      CustomPaint(size: const Size(27, 30), painter: _WelcomeWave(desktop)),
      const SizedBox(width: 14),
      Text(
        'PIPO',
        style: TextStyle(
          color: desktop ? DesktopPalette.paper : _welcomeInk,
          fontSize: 17,
          fontWeight: FontWeight.w600,
          letterSpacing: 6,
        ),
      ),
      const SizedBox(width: 9),
      Container(
        width: 5,
        height: 5,
        decoration: BoxDecoration(
          color: desktop ? DesktopPalette.orange : const Color(0xff79cbaa),
          shape: BoxShape.circle,
        ),
      ),
    ],
  );
}

class _WelcomeWave extends CustomPainter {
  const _WelcomeWave(this.desktop);
  final bool desktop;

  @override
  void paint(Canvas canvas, Size size) {
    const heights = [.24, .56, .9, .56, .24];
    final paint = Paint()
      ..color = desktop ? DesktopPalette.paper : _welcomeInk
      ..strokeWidth = 2.2
      ..strokeCap = StrokeCap.round;
    for (var i = 0; i < heights.length; i++) {
      final x = size.width * (.08 + i * .21);
      final h = heights[i] * size.height / 2;
      canvas.drawLine(
        Offset(x, size.height / 2 - h),
        Offset(x, size.height / 2 + h),
        paint,
      );
    }
  }

  @override
  bool shouldRepaint(_WelcomeWave oldDelegate) =>
      oldDelegate.desktop != desktop;
}

class _DesktopWelcome extends StatelessWidget {
  const _DesktopWelcome(this.app);
  final Pipo app;

  @override
  Widget build(BuildContext context) => ColoredBox(
    color: DesktopPalette.background,
    child: LayoutBuilder(
      builder: (context, view) {
        final phone = phoneLayout(context);
        final safe = phone ? MediaQuery.paddingOf(context) : EdgeInsets.zero;
        final w = view.maxWidth - safe.horizontal;
        final h = view.maxHeight - safe.vertical;
        final landscape = phoneLandscape(context) && w >= 440;
        final portrait = (phone && !landscape) || (isPadDevice && w < 520);
        final short = h < 650;
        final inset = landscape
            ? (w * .05).clamp(16.0, 44.0)
            : (w / 12).clamp(phone ? 20.0 : 32.0, 140.0);
        final compact = w < 880 || short;
        // Leave the animated sail at x=581/1320 outside the action column.
        final artWidth = landscape
            ? math.min(h * 1.5, (w - inset - 244) / .57)
            : math.min(w, h * (phone ? 1.5 : 1.72));
        final copyWidth = math.min(
          w - artWidth * (landscape ? .57 : .52) - inset,
          540.0,
        );
        final title = portrait
            ? math.min(w * .126, h * .073).clamp(30.0, 60.0)
            : math.min((w * .056).clamp(33.0, 76.0), h * .095);
        final copy = Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          mainAxisSize: MainAxisSize.min,
          children: [
            const _WelcomeBrand(desktop: true),
            SizedBox(
              height: phone
                  ? (h * (short ? .025 : .046)).clamp(12.0, 46.0)
                  : short
                  ? 40
                  : (h * .14).clamp(54.0, 132.0),
            ),
            Text(
              '嗨，欢迎来到 PIPO',
              style: TextStyle(
                color: const Color(0xffd0d4ed),
                fontSize: compact ? 13 : 15,
                letterSpacing: .9,
              ),
            ),
            SizedBox(
              height: phone && short
                  ? 8
                  : compact
                  ? 12
                  : 20,
            ),
            Text(
              '好音乐，\n也在等你。',
              style: DesktopPalette.heading(
                title,
              ).copyWith(height: 1.26, letterSpacing: -title * .047),
            ),
            SizedBox(
              height: phone && short
                  ? 8
                  : compact
                  ? 16
                  : 27,
            ),
            Text(
              '带上你的歌单，遇见新的喜欢。\n让熟悉的旋律，带来一点新鲜。',
              style: TextStyle(
                color: const Color(0xffd0d4ed),
                height: 1.9,
                fontSize: compact ? 14 : 17,
                letterSpacing: compact ? 0 : 1,
              ),
            ),
          ],
        );
        final actions = Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          mainAxisSize: MainAxisSize.min,
          children: [
            Wrap(
              spacing: compact ? 12 : 28,
              runSpacing: phone ? 4 : 0,
              crossAxisAlignment: WrapCrossAlignment.center,
              children: [
                _EntryPress(
                  label: '连接我的音乐',
                  onTap: () => app.go(PageId.login),
                  color: DesktopPalette.paper,
                  foreground: DesktopPalette.background,
                  height: compact ? 46 : 52,
                  radius: 40,
                  padding: EdgeInsets.symmetric(horizontal: compact ? 15 : 25),
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    spacing: compact ? 10 : 24,
                    children: [
                      Flexible(
                        child: Text(
                          '连接我的音乐',
                          style: TextStyle(
                            fontSize: compact ? 14 : 16,
                            fontWeight: FontWeight.w600,
                          ),
                        ),
                      ),
                      const Icon(Icons.arrow_forward_rounded, size: 21),
                    ],
                  ),
                ),
                _EntryPress(
                  label: '先逛逛',
                  foreground: DesktopPalette.paper,
                  padding: EdgeInsets.zero,
                  onTap: () => app.go(PageId.home),
                  child: const Row(
                    mainAxisSize: MainAxisSize.min,
                    spacing: 5,
                    children: [
                      Text('先逛逛', style: TextStyle(fontSize: 15)),
                      Icon(Icons.chevron_right_rounded, size: 18),
                    ],
                  ),
                ),
              ],
            ),
            SizedBox(height: phone && short ? 8 : 14),
            const Text(
              '支持网易云音乐 · QQ 音乐',
              style: TextStyle(color: DesktopPalette.muted, fontSize: 13),
            ),
          ],
        );
        if (portrait) {
          final edge = short ? 12.0 : 20.0;
          final margin = EdgeInsets.symmetric(horizontal: inset);
          return SafeArea(
            child: SingleChildScrollView(
              padding: EdgeInsets.symmetric(vertical: edge),
              child: ConstrainedBox(
                constraints: BoxConstraints(
                  minHeight: math.max(0, h - 2 * edge),
                ),
                child: Column(
                  mainAxisAlignment: MainAxisAlignment.center,
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Padding(padding: margin, child: copy),
                    // Keep the portrait and the animated sail in one viewport.
                    SizedBox(
                      height: (h * (short ? .35 : .42)).clamp(
                        w * .53,
                        w * 1.06,
                      ),
                      child: const DesktopArtwork(
                        DesktopScene.welcome,
                        fit: BoxFit.cover,
                        alignment: Alignment.centerRight,
                      ),
                    ),
                    SizedBox(height: edge),
                    Padding(padding: margin, child: actions),
                  ],
                ),
              ),
            ),
          );
        }
        final edge = landscape ? 8.0 : 22.0;
        return Stack(
          fit: StackFit.expand,
          children: [
            Positioned(
              right: safe.right,
              bottom: safe.bottom,
              width: artWidth,
              height: artWidth / 1.5,
              child: const DesktopArtwork(DesktopScene.welcome),
            ),
            SingleChildScrollView(
              padding: EdgeInsets.only(
                left: inset + safe.left,
                top: safe.top + (landscape ? edge : 0),
                bottom: edge + safe.bottom,
              ),
              child: Align(
                alignment: Alignment.centerLeft,
                child: ConstrainedBox(
                  constraints: BoxConstraints(
                    minHeight: math.max(0, h - (landscape ? 2 * edge : edge)),
                  ),
                  child: SizedBox(
                    width: copyWidth,
                    child: Align(
                      alignment: const Alignment(-1, -.28),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          copy,
                          SizedBox(
                            height: phone
                                ? 14
                                : short
                                ? 24
                                : (h * .085).clamp(40.0, 78.0),
                          ),
                          actions,
                        ],
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ],
        );
      },
    ),
  );
}
