part of 'main.dart';

const _phoneOverlayStyle = SystemUiOverlayStyle(
  statusBarColor: Colors.transparent,
  statusBarIconBrightness: Brightness.light,
  statusBarBrightness: Brightness.dark,
  systemStatusBarContrastEnforced: false,
  systemNavigationBarColor: Colors.transparent,
  systemNavigationBarIconBrightness: Brightness.light,
);

bool _phoneTab(PageId page) =>
    page == PageId.chat || (_hasNavigation(page) && page != PageId.settings);

class _PhoneFooter extends StatelessWidget {
  const _PhoneFooter(this.app, this.page, {this.motion, this.edge});
  final AppState app;
  final PageId page;
  final Animation<double>? motion, edge;

  @override
  Widget build(BuildContext context) {
    final landscape =
        MediaQuery.orientationOf(context) == Orientation.landscape;
    final dock = app.current == null ? null : _MiniDock(app, phone: true);
    final duration = MediaQuery.disableAnimationsOf(context)
        ? Duration.zero
        : const Duration(milliseconds: 235);
    Widget tab(PageId id, String label, IconData icon) {
      final selected = page == id;
      return Expanded(
        child: Semantics(
          button: true,
          selected: selected,
          label: label,
          excludeSemantics: true,
          onTap: () => app.go(id),
          child: _Press(
            action: () => app.go(id),
            child: TweenAnimationBuilder<double>(
              tween: Tween(end: selected ? 1 : 0),
              duration: duration,
              curve: _pageCurve,
              builder: (_, value, _) {
                final color = Color.lerp(
                  DesktopPalette.muted,
                  DesktopPalette.gold,
                  value,
                )!;
                return Column(
                  mainAxisAlignment: MainAxisAlignment.center,
                  children: [
                    Transform.translate(
                      offset: Offset(0, -2 * value),
                      child: id == PageId.home
                          ? SvgPicture.asset(
                              'assets/pipo_vinyl_icon.svg',
                              width: 23,
                              height: 23,
                              colorFilter: ColorFilter.mode(
                                color,
                                BlendMode.srcIn,
                              ),
                            )
                          : Icon(icon, size: 23, color: color),
                    ),
                    if (!landscape) ...[
                      const SizedBox(height: 3),
                      Text(
                        label,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(
                          color: color,
                          fontSize: 11,
                          fontWeight: FontWeight.w500,
                        ),
                      ),
                    ],
                  ],
                );
              },
            ),
          ),
        ),
      );
    }

    final tabs = SizedBox(
      height: landscape ? 52 : 58,
      child: Row(
        children: [
          for (final (id, label, icon) in _destinations.take(4))
            tab(id, label, icon),
          tab(PageId.chat, '助手', Icons.auto_awesome_rounded),
        ],
      ),
    );
    Widget bar(double reveal) {
      final menu = IgnorePointer(
        ignoring: reveal > 0,
        child: Opacity(opacity: 1 - reveal, child: tabs),
      );
      // The open queue remeasures this dock after rotation. Keep its element
      // mounted while switching between natural height and remaining width.
      final inline = landscape && dock != null;
      return Flex(
        direction: inline ? Axis.horizontal : Axis.vertical,
        mainAxisSize: inline ? MainAxisSize.max : MainAxisSize.min,
        children: [
          if (dock != null) Expanded(flex: inline ? 1 : 0, child: dock),
          ClipRect(
            child: Align(
              widthFactor: inline ? 1 - reveal : null,
              heightFactor: inline ? null : 1 - reveal,
              alignment: inline ? Alignment.center : Alignment.topCenter,
              child: inline
                  ? SizedBox(
                      width: (MediaQuery.sizeOf(context).width * .35).clamp(
                        186.0,
                        310.0,
                      ),
                      child: menu,
                    )
                  : menu,
            ),
          ),
        ],
      );
    }

    return SafeArea(
      top: false,
      child: motion == null
          ? bar(0)
          : AnimatedBuilder(
              animation: Listenable.merge([motion!, edge!]),
              builder: (_, _) =>
                  bar(_pageCurve.transform(motion!.value) * (1 - edge!.value)),
            ),
    );
  }
}

// Drive the actual route, including its Hero, so reversing a drag never
// rebuilds the underlying page or requires an extra snapshot of the screen.
class _PhoneSheet extends StatefulWidget {
  const _PhoneSheet({
    required this.route,
    required this.animation,
    required this.queue,
    required this.child,
  });
  final _PipoRoute route;
  final Animation<double> animation;
  final bool queue;
  final Widget child;

  @override
  State<_PhoneSheet> createState() => _PhoneSheetState();
}

class _PhoneSheetState extends State<_PhoneSheet> {
  double _distance = 0;
  late double _travel;
  bool _blocked = false;

  @override
  Widget build(BuildContext context) {
    final route = widget.route;
    return AnimatedBuilder(
      animation: widget.animation,
      child: GestureDetector(
        behavior: HitTestBehavior.translucent,
        onVerticalDragStart: (_) {
          _distance = 0;
          // The queue measures the rotated dock after layout. Read the latest
          // travel at touch-down and keep it fixed through this gesture.
          _travel = widget.queue && !route.opaque
              ? QueuePage.popupTravel(context)
              : MediaQuery.sizeOf(context).height;
          _blocked = route.popDisposition == RoutePopDisposition.doNotPop;
          if (!_blocked) route.startDrag();
        },
        onVerticalDragUpdate: (event) {
          _distance = (_distance + event.delta.dy).clamp(0.0, _travel);
          if (!_blocked) route.drag(_distance / _travel);
        },
        onVerticalDragEnd: (event) {
          final speed = event.primaryVelocity ?? 0;
          final back =
              speed > -650 &&
              (_distance > _travel * .23 || (_distance > 12 && speed > 620));
          if (_blocked) {
            if (back && route.isCurrent) route.navigator?.maybePop();
          } else {
            route.release(back);
          }
        },
        onVerticalDragCancel: () => route.release(false),
        child: widget.child,
      ),
      builder: (_, sheet) {
        // The catalogue owns its reveal. Moving the whole route would also
        // slide the dock anchor and displace the destination of its Hero.
        if (widget.queue) return sheet!;
        final value = widget.animation.value;
        final drag = route.popGestureInProgress;
        final exposure = const Interval(
          0,
          .79,
          curve: filmEase,
        ).transform(value);
        return FractionalTranslation(
          translation: Offset(0, drag ? 1 - value : 0),
          child: Opacity(opacity: drag ? 1 : exposure, child: sheet),
        );
      },
    );
  }
}
