part of 'main.dart';

class _DesktopRail extends StatelessWidget {
  const _DesktopRail(this.app, this.page);
  final AppState app;
  final PageId page;

  @override
  Widget build(BuildContext context) {
    Widget destination(
      String label,
      IconData icon,
      VoidCallback action, {
      bool active = false,
    }) {
      return Semantics(
        selected: active,
        child: DesktopHint(
          message: label,
          excludeFromSemantics: true,
          child: IconButton(
            onPressed: action,
            style: IconButton.styleFrom(
              backgroundColor: active ? const Color(0xff3a4166) : null,
              foregroundColor: active ? Colors.white : const Color(0xd9ffffff),
              shape: RoundedRectangleBorder(
                borderRadius: BorderRadius.circular(13),
              ),
              fixedSize: const Size.square(40),
              tapTargetSize: MaterialTapTargetSize.shrinkWrap,
            ),
            icon: Icon(icon, size: 20, semanticLabel: label),
          ),
        ),
      );
    }

    return Stack(
      fit: StackFit.expand,
      children: [
        if (page != PageId.home && page != PageId.library)
          const ColoredBox(color: DesktopPalette.rail),
        const DesktopGlass.rail(),
        Material(
          type: MaterialType.transparency,
          child: Column(
            children: [
              const SizedBox(height: 38),
              Semantics(
                button: true,
                label: 'Pipo 首页',
                selected: page == PageId.home,
                child: DesktopHint(
                  message: 'Pipo 首页',
                  excludeFromSemantics: true,
                  child: _Press(
                    action: () => app.go(PageId.home),
                    child: ExcludeSemantics(
                      child: ListenableBuilder(
                        listenable: app,
                        builder: (_, _) => PipoVinylLogo(
                          playing: app.playing && app.page == page,
                        ),
                      ),
                    ),
                  ),
                ),
              ),
              const SizedBox(height: 24),
              for (final (id, name, icon) in _destinations)
                if (id == PageId.library ||
                    id == PageId.search ||
                    id == PageId.taste)
                  Padding(
                    padding: const EdgeInsets.only(bottom: 5),
                    child: destination(
                      name,
                      icon,
                      () => app.go(id),
                      active: id == page,
                    ),
                  ),
              destination(
                '音乐助手',
                Icons.auto_awesome_rounded,
                () => app.go(PageId.chat),
                active: page == PageId.chat,
              ),
              const Spacer(),
              if (app.stack.indexOf(page) > 0)
                Padding(
                  padding: const EdgeInsets.only(bottom: 5),
                  child: destination(
                    '返回',
                    Icons.chevron_left_rounded,
                    app.back,
                  ),
                ),
              destination(
                '设置',
                Icons.settings_outlined,
                () => app.go(PageId.settings),
                active: page == PageId.settings,
              ),
              const SizedBox(height: 18),
            ],
          ),
        ),
      ],
    );
  }
}
