part of 'main.dart';

class _DesktopRail extends StatelessWidget {
  const _DesktopRail(this.app, this.page, {this.phone = false});
  final bool phone;
  final AppState app;
  final PageId page;

  @override
  Widget build(BuildContext context) {
    final back = app.stack.indexOf(page) > 0;
    final size = phone ? 44.0 : 40.0;
    final logo = ExcludeSemantics(
      child: ListenableBuilder(
        listenable: app,
        builder: (_, _) =>
            PipoVinylLogo(playing: app.playing && app.page == page),
      ),
    );
    Widget buttons(double gap) => Column(
      children: [
        SizedBox(height: phone ? 4 : 38),
        Semantics(
          button: true,
          label: 'Pipo 首页',
          selected: page == PageId.home,
          child: DesktopHint(
            message: 'Pipo 首页',
            excludeFromSemantics: true,
            child: _Press(
              action: () => app.go(PageId.home),
              child: phone
                  ? SizedBox.square(
                      dimension: size,
                      child: Center(child: logo),
                    )
                  : logo,
            ),
          ),
        ),
        SizedBox(height: phone ? gap : 24),
        for (final (id, name, icon) in _destinations)
          if (id == PageId.library || id == PageId.search || id == PageId.taste)
            Padding(
              padding: EdgeInsets.only(bottom: gap),
              child: desktopDestination(
                name,
                icon,
                () => app.go(id),
                size: size,
                active: id == page,
              ),
            ),
        desktopDestination(
          '音乐助手',
          Icons.auto_awesome_rounded,
          () => app.go(PageId.chat),
          size: size,
          active: page == PageId.chat,
        ),
        const Spacer(),
        if (back)
          Padding(
            padding: EdgeInsets.only(bottom: gap),
            child: desktopDestination(
              '返回',
              Icons.chevron_left_rounded,
              app.back,
              size: size,
            ),
          ),
        desktopSettingsButton(
          () => app.go(PageId.settings),
          size: size,
          active: page == PageId.settings,
        ),
        SizedBox(height: phone ? 4 : 18),
      ],
    );
    return Stack(
      fit: StackFit.expand,
      children: [
        if (page != PageId.home && page != PageId.library)
          const ColoredBox(color: DesktopPalette.rail),
        const DesktopGlass.rail(),
        Material(
          type: MaterialType.transparency,
          child: phone
              ? SafeArea(
                  right: false,
                  maintainBottomViewPadding: page == PageId.chat,
                  child: LayoutBuilder(
                    builder: (context, box) {
                      // Fit the full set at normal phone heights. When the
                      // keyboard is visible, scroll instead of shrinking taps.
                      final count = back ? 7 : 6;
                      final gaps = count - 2;
                      final minimum = count * size + 8;
                      final gap = ((box.maxHeight - minimum) / (gaps + 1))
                          .clamp(0.0, 9.0);
                      return SingleChildScrollView(
                        primary: false,
                        child: SizedBox(
                          height: box.maxHeight < minimum
                              ? minimum
                              : box.maxHeight,
                          child: buttons(gap),
                        ),
                      );
                    },
                  ),
                )
              : isPadDevice
              ? SafeArea(
                  right: false,
                  child: CustomScrollView(
                    primary: false,
                    slivers: [
                      SliverFillRemaining(
                        hasScrollBody: false,
                        child: buttons(5),
                      ),
                    ],
                  ),
                )
              : buttons(5),
        ),
      ],
    );
  }
}
