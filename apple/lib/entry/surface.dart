part of '../entry.dart';

const _entryFieldInk = Color(0xffe9efff);
const _entryFieldDim = Color(0x66e9efff);
const _entryRule = Color(0x1affffff);
bool get _desktopEntry => sharedDesktopStyle;
Color get _entryInk => _desktopEntry ? DesktopPalette.paper : ink;
Color get _entryAccent => _desktopEntry ? DesktopPalette.gold : mint;
Color get _entryMuted => _desktopEntry ? DesktopPalette.muted : muted;

// Account actions and dropdowns need room for both the label and its value.
bool _splitEntryColumns(BuildContext context, double width) {
  final labelSize = MediaQuery.textScalerOf(context).scale(16);
  return width >= 2 * math.max(256, 16 * labelSize) + 24;
}

class _EntrySurface extends StatelessWidget {
  const _EntrySurface({
    required this.onBack,
    required this.body,
    this.title,
    this.artwork = false,
    this.hasNavigation = false,
    this.coverSource,
  });

  final VoidCallback onBack;
  final Widget body;
  final String? title;
  final bool artwork;
  final bool hasNavigation;
  final String? coverSource;

  @override
  Widget build(BuildContext context) {
    if (!_desktopEntry || title == null) return _surface();
    final settings = _desktopSettings(title!);
    if (!phoneLayout(context)) return settings;
    return ColoredBox(
      color: DesktopPalette.background,
      child: SafeArea(bottom: !hasNavigation, child: settings),
    );
  }

  Widget _desktopSettings(String heading) => ColoredBox(
    color: DesktopPalette.background,
    child: SingleChildScrollView(
      keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
      child: Center(
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 1440),
          child: LayoutBuilder(
            builder: (context, size) {
              final phone = phoneLayout(context);
              final landscape = phoneLandscape(context);
              final wide = size.maxWidth >= 860;
              final inset = landscape
                  ? (size.maxWidth * .035).clamp(16.0, 32.0)
                  : (size.maxWidth * 85 / 1258).clamp(
                      phone ? 16.0 : 24.0,
                      96.0,
                    );
              final title = Semantics(
                header: true,
                child: Text(
                  heading,
                  style: DesktopPalette.heading(
                    landscape
                        ? 26
                        : phone
                        ? (size.maxWidth * .075).clamp(24.0, 32.0)
                        : hasNavigation
                        ? (wide ? 58 : 38)
                        : (wide ? 44 : 29),
                  ),
                ),
              );
              final poster = SizedBox(
                width: landscape
                    ? (size.maxWidth * .26).clamp(136.0, 184.0)
                    : size.maxWidth * (hasNavigation ? .45 : .36),
                child: const AspectRatio(
                  aspectRatio: 564 / 194,
                  child: DesktopArtwork(DesktopScene.settings),
                ),
              );
              return Padding(
                padding: EdgeInsets.fromLTRB(
                  inset,
                  landscape ? 4 : 12,
                  inset,
                  phone ? 24 : 64,
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Row(
                      children: [
                        if (phone || !hasNavigation) ...[
                          IconButton(
                            onPressed: onBack,
                            tooltip: '返回',
                            color: DesktopPalette.paper,
                            icon: const Icon(Icons.arrow_back_rounded),
                          ),
                          const SizedBox(width: 10),
                        ],
                        if (phone) ...[
                          ConstrainedBox(
                            constraints: BoxConstraints(
                              maxWidth: math.max(
                                0,
                                size.maxWidth - 2 * inset - 58,
                              ),
                            ),
                            child: title,
                          ),
                          Expanded(
                            child: Align(
                              alignment: Alignment.centerRight,
                              child: poster,
                            ),
                          ),
                        ] else ...[
                          Expanded(child: title),
                          poster,
                        ],
                      ],
                    ),
                    body,
                  ],
                ),
              );
            },
          ),
        ),
      ),
    ),
  );

  Widget _surface() => AnnotatedRegion<SystemUiOverlayStyle>(
    value: SystemUiOverlayStyle.light,
    child: LayoutBuilder(
      builder: (context, viewport) {
        final wide = viewport.maxWidth >= 760;
        final top = MediaQuery.paddingOf(context).top;
        final cover = artwork && !wide;
        return _EntryCover(cover ? defaultCover : coverSource, (sample) {
          final tone = sample?.tone(
            cropAspect: cover ? viewport.maxWidth / _entryCoverHeight : null,
          );
          return Stack(
            fit: StackFit.expand,
            children: [
              if (cover && tone != null)
                CustomPaint(painter: _EntryCoverBlend(tone))
              else
                ColoredBox(color: tone?.surface ?? appBackground),
              if (cover)
                Positioned(
                  top: 0,
                  left: 0,
                  right: 0,
                  height: _entryCoverHeight,
                  child: _LoginArtwork(seamShade: tone?.shade ?? .42),
                ),
              SafeArea(
                child: SingleChildScrollView(
                  keyboardDismissBehavior:
                      ScrollViewKeyboardDismissBehavior.onDrag,
                  padding: const EdgeInsets.only(bottom: 28),
                  child: Center(
                    child: ConstrainedBox(
                      constraints: BoxConstraints(
                        maxWidth: wide ? 1120 : 620,
                        minHeight: artwork && wide
                            ? math.max(0, viewport.maxHeight - top - 28)
                            : 0,
                      ),
                      child: Column(
                        mainAxisSize: MainAxisSize.min,
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          Row(
                            children: [
                              _EntryPress(
                                label: '返回',
                                onTap: onBack,
                                height: 56,
                                padding: EdgeInsets.zero,
                                child: const SizedBox(
                                  width: 48,
                                  child: Icon(Icons.arrow_back_rounded),
                                ),
                              ),
                              const Expanded(
                                child: Text(
                                  'PIPO',
                                  textAlign: TextAlign.center,
                                  style: TextStyle(
                                    color: ink,
                                    fontSize: 18,
                                    fontWeight: FontWeight.w500,
                                    letterSpacing: 3,
                                  ),
                                ),
                              ),
                              const SizedBox(width: 48),
                            ],
                          ),
                          Padding(
                            padding: EdgeInsets.symmetric(
                              horizontal: wide ? 36 : 22,
                            ),
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.stretch,
                              children: [
                                if (artwork && !wide)
                                  const SizedBox(height: 110),
                                if (title case final text?)
                                  Padding(
                                    padding: const EdgeInsets.only(
                                      top: 14,
                                      bottom: 18,
                                    ),
                                    child: Text(
                                      text,
                                      style: const TextStyle(
                                        color: ink,
                                        fontSize: 34,
                                        fontWeight: FontWeight.bold,
                                      ),
                                    ),
                                  ),
                                body,
                              ],
                            ),
                          ),
                        ],
                      ),
                    ),
                  ),
                ),
              ),
            ],
          );
        });
      },
    ),
  );
}

class _LoginArtwork extends StatelessWidget {
  const _LoginArtwork({this.seamShade = .60});

  final double seamShade;
  static final _toolbarShade = Colors.black.withValues(
    alpha: math.max(.42, _readableShade(Colors.white, ink)),
  );

  @override
  Widget build(BuildContext context) => ShaderMask(
    blendMode: BlendMode.dstIn,
    shaderCallback: (bounds) => const LinearGradient(
      begin: Alignment.topCenter,
      end: Alignment.bottomCenter,
      stops: [0, .48, .64, .80, .94, 1],
      colors: [
        Colors.black,
        Colors.black,
        Color(0xeb000000),
        Color(0x8a000000),
        Color(0x21000000),
        Colors.transparent,
      ],
    ).createShader(bounds),
    child: Stack(
      clipBehavior: Clip.hardEdge,
      fit: StackFit.expand,
      children: [
        Transform.scale(
          scale: _entryCoverZoom,
          child: Image.asset(defaultCover, fit: BoxFit.cover),
        ),
        DecoratedBox(
          decoration: BoxDecoration(
            gradient: LinearGradient(
              begin: Alignment.topCenter,
              end: Alignment.bottomCenter,
              stops: const [0, .16, .28, .35, .49, 1],
              colors: [
                _toolbarShade,
                _toolbarShade,
                const Color(0x6b000000),
                const Color(0x6b000000),
                Colors.black.withValues(alpha: seamShade),
                Colors.black.withValues(alpha: seamShade),
              ],
            ),
          ),
        ),
      ],
    ),
  );
}

class _EntryPress extends StatefulWidget {
  const _EntryPress({
    required this.label,
    required this.onTap,
    required this.child,
    this.color = Colors.transparent,
    this.foreground = ink,
    this.height = 48,
    this.radius = 14,
    this.padding = const EdgeInsets.symmetric(horizontal: 16),
  });

  final String label;
  final VoidCallback? onTap;
  final Widget child;
  final Color color;
  final Color foreground;
  final double height;
  final double radius;
  final EdgeInsetsGeometry padding;

  @override
  State<_EntryPress> createState() => _EntryPressState();
}

class _EntryPressState extends State<_EntryPress> {
  bool _pressed = false;

  @override
  Widget build(BuildContext context) {
    final shape = RoundedRectangleBorder(
      borderRadius: BorderRadius.circular(widget.radius),
    );
    final animation = !MediaQuery.disableAnimationsOf(context);
    final enabled = widget.onTap != null;
    return Semantics(
      label: widget.label,
      button: true,
      enabled: enabled,
      onTap: widget.onTap,
      child: Material(
        color: enabled ? widget.color : widget.color.withValues(alpha: .12),
        shape: shape,
        child: InkWell(
          customBorder: shape,
          excludeFromSemantics: true,
          onTap: widget.onTap,
          onHighlightChanged: (value) => setState(() => _pressed = value),
          child: ConstrainedBox(
            constraints: BoxConstraints(minHeight: widget.height, minWidth: 48),
            child: Padding(
              padding: widget.padding,
              child: Center(
                widthFactor: 1,
                child: AnimatedScale(
                  scale: _pressed && animation ? .96 : 1,
                  duration: animation
                      ? Duration(milliseconds: _pressed ? 90 : 260)
                      : Duration.zero,
                  curve: _pressed ? Curves.easeInOut : Curves.easeOutBack,
                  child: IconTheme.merge(
                    data: IconThemeData(color: widget.foreground),
                    child: DefaultTextStyle.merge(
                      style: TextStyle(
                        color: enabled
                            ? widget.foreground
                            : muted.withValues(alpha: .72),
                      ),
                      child: ExcludeSemantics(child: widget.child),
                    ),
                  ),
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

Widget _entryNotice(String text) => Padding(
  padding: const EdgeInsets.symmetric(vertical: 14),
  child: Text(text, style: TextStyle(color: _entryMuted, fontSize: 14)),
);

Widget _entryRow(
  String title, {
  String? subtitle,
  Widget? trailing,
  VoidCallback? onTap,
}) {
  final row = ConstrainedBox(
    constraints: BoxConstraints(minHeight: subtitle == null ? 64 : 76),
    child: Padding(
      padding: const EdgeInsets.symmetric(vertical: 12),
      child: Row(
        children: [
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  title,
                  style: TextStyle(
                    color: _desktopEntry
                        ? DesktopPalette.paper
                        : _entryFieldInk,
                    fontSize: 16,
                    fontWeight: FontWeight.w500,
                  ),
                ),
                if (subtitle != null) ...[
                  const SizedBox(height: 4),
                  Text(
                    subtitle,
                    style: TextStyle(
                      color: _entryMuted,
                      fontSize: 13,
                      height: 18 / 13,
                    ),
                  ),
                ],
              ],
            ),
          ),
          if (trailing != null) ...[const SizedBox(width: 16), trailing],
        ],
      ),
    ),
  );
  return onTap == null ? row : InkWell(onTap: onTap, child: row);
}

Widget _entryToggle(
  String title,
  bool value,
  ValueChanged<bool>? onChanged, {
  String? subtitle,
}) => _entryRow(
  title,
  subtitle: subtitle,
  trailing: Semantics(
    label: title,
    child: Switch(
      value: value,
      onChanged: onChanged,
      trackOutlineColor: const WidgetStatePropertyAll(Colors.transparent),
      activeThumbColor: _desktopEntry
          ? DesktopPalette.background
          : Colors.white,
      activeTrackColor: _entryAccent,
      inactiveThumbColor: _entryFieldDim,
      inactiveTrackColor: const Color(0x14ffffff),
    ),
  ),
);

Widget _entryAction(String label, VoidCallback? onTap) => _EntryPress(
  label: label,
  foreground: _desktopEntry ? DesktopPalette.gold : muted,
  padding: EdgeInsets.zero,
  onTap: onTap,
  child: Text(label, style: const TextStyle(fontSize: 14)),
);

Widget _entrySection(String title, List<Widget> children) {
  if (_desktopEntry) {
    return Padding(
      padding: const EdgeInsets.only(top: 24, bottom: 8),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Semantics(
            header: true,
            child: Text(title, style: DesktopPalette.heading(25)),
          ),
          const SizedBox(height: 14),
          const Divider(height: 1, color: Color(0x55ffffff)),
          for (var i = 0; i < children.length; i++) ...[
            if (i != 0) const Divider(height: 1, color: _entryRule),
            children[i],
          ],
        ],
      ),
    );
  }
  return Padding(
    padding: const EdgeInsets.only(top: 24),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const Divider(height: .5, thickness: .5, color: _entryRule),
        Padding(
          padding: const EdgeInsets.only(top: 24, bottom: 8),
          child: Text(
            title,
            style: const TextStyle(
              color: ink,
              fontSize: 18,
              fontWeight: FontWeight.w600,
            ),
          ),
        ),
        ...children,
      ],
    ),
  );
}

Widget _entryLabel(String text) =>
    Text(text, style: const TextStyle(color: muted));
Widget _entryHint(String text) =>
    Text(text, style: const TextStyle(color: muted, fontSize: 12));

typedef _Option = ({String id, String label, String? description});

class _EntryDropdown extends StatefulWidget {
  const _EntryDropdown({
    required this.label,
    required this.current,
    required this.options,
    required this.onSelected,
    this.fullWidth = false,
  });

  final String label;
  final String current;
  final List<_Option> options;
  final ValueChanged<String>? onSelected;
  final bool fullWidth;

  @override
  State<_EntryDropdown> createState() => _EntryDropdownState();
}

class _EntryDropdownState extends State<_EntryDropdown> {
  bool _open = false;

  Future<void> _show() async {
    final themed =
        phoneLayout(context) || defaultTargetPlatform == TargetPlatform.windows;
    final overlay =
        Overlay.of(context).context.findRenderObject()! as RenderBox;
    final anchor = context.findRenderObject()! as RenderBox;
    final point = anchor.localToGlobal(Offset.zero, ancestor: overlay);
    final rect = point & anchor.size;
    final width = math.min(320.0, overlay.size.width - 16);
    final left = (rect.right - width).clamp(
      8.0,
      overlay.size.width - width - 8,
    );
    final top = rect.bottom + 6;
    setState(() => _open = true);
    final selected = await showMenu<String>(
      context: context,
      color: themed
          ? null
          : _desktopEntry
          ? DesktopPalette.panel
          : const Color(0xff0a0d14),
      surfaceTintColor: themed ? null : Colors.transparent,
      clipBehavior: themed ? Clip.antiAlias : Clip.none,
      constraints: BoxConstraints.tightFor(
        width: width,
      ).copyWith(maxHeight: 320),
      position: RelativeRect.fromSize(
        Rect.fromLTWH(left, top, width, 0),
        overlay.size,
      ),
      shape: themed
          ? null
          : RoundedRectangleBorder(borderRadius: BorderRadius.circular(8)),
      items: [
        for (final option in widget.options)
          PopupMenuItem(
            value: option.id,
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Expanded(
                      child: Text(
                        option.label,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(
                          color: option.id == widget.current
                              ? _entryAccent
                              : themed
                              ? DesktopPalette.paper
                              : _entryFieldInk,
                          fontSize: 13,
                          fontWeight: FontWeight.w500,
                        ),
                      ),
                    ),
                    if (option.id == widget.current)
                      Text(
                        '当前',
                        style: TextStyle(
                          color: _entryAccent,
                          fontSize: 10,
                          fontWeight: FontWeight.bold,
                          letterSpacing: 1,
                        ),
                      ),
                  ],
                ),
                if (option.description case final text? when text.isNotEmpty)
                  Padding(
                    padding: const EdgeInsets.only(top: 2),
                    child: Text(
                      text,
                      style: TextStyle(
                        color: themed ? DesktopPalette.muted : _entryFieldDim,
                        fontSize: 11,
                        height: 14 / 11,
                      ),
                    ),
                  ),
              ],
            ),
          ),
      ],
    );
    if (!mounted) return;
    setState(() => _open = false);
    if (selected != null && selected != widget.current) {
      widget.onSelected?.call(selected);
    }
  }

  @override
  Widget build(BuildContext context) {
    final fullWidth = widget.fullWidth;
    final themed =
        phoneLayout(context) || defaultTargetPlatform == TargetPlatform.windows;
    return Semantics(
      button: true,
      child: InkWell(
        onTap: widget.onSelected == null || widget.options.isEmpty
            ? null
            : _show,
        child: Container(
          constraints: const BoxConstraints(minHeight: 48),
          padding: const EdgeInsets.symmetric(vertical: 12),
          decoration: fullWidth
              ? BoxDecoration(
                  border: Border(
                    bottom: BorderSide(
                      color: themed
                          ? (_open ? DesktopPalette.gold : DesktopPalette.line)
                          : (_open ? ink : const Color(0x24ffffff)),
                      width: _open ? 1 : .5,
                    ),
                  ),
                )
              : null,
          child: Row(
            mainAxisSize: fullWidth ? MainAxisSize.max : MainAxisSize.min,
            children: [
              Flexible(
                fit: fullWidth ? FlexFit.tight : FlexFit.loose,
                child: ConstrainedBox(
                  constraints: fullWidth
                      ? const BoxConstraints()
                      : const BoxConstraints(maxWidth: 134),
                  child: Text(
                    widget.label,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(
                      color: _desktopEntry
                          ? DesktopPalette.gold
                          : fullWidth
                          ? ink
                          : muted,
                      fontSize: fullWidth ? 16 : 14,
                    ),
                  ),
                ),
              ),
              const SizedBox(width: 8),
              if (themed)
                Icon(
                  _open
                      ? Icons.keyboard_arrow_up_rounded
                      : Icons.keyboard_arrow_down_rounded,
                  color: _open ? DesktopPalette.gold : DesktopPalette.muted,
                  size: 16,
                )
              else
                Text(
                  _open ? '▴' : '▾',
                  style: const TextStyle(color: muted, fontSize: 10),
                ),
            ],
          ),
        ),
      ),
    );
  }
}

Widget _entryTextField(
  TextEditingController controller, {
  String? label,
  String? hint,
  bool secret = false,
  int minLines = 1,
  int maxLines = 1,
  List<TextInputFormatter>? formatters,
  ValueChanged<String>? onChanged,
}) => Column(
  crossAxisAlignment: CrossAxisAlignment.stretch,
  children: [
    if (label != null)
      Padding(
        padding: const EdgeInsets.only(bottom: 6),
        child: Text(
          label,
          style: const TextStyle(color: Color(0xff8a93a8), fontSize: 14),
        ),
      ),
    TextField(
      controller: controller,
      onChanged: onChanged,
      minLines: minLines,
      maxLines: maxLines,
      inputFormatters: formatters,
      obscureText: secret,
      autocorrect: !secret,
      enableSuggestions: !secret,
      style: const TextStyle(color: _entryFieldInk, fontSize: 16, height: 1.5),
      cursorColor: _entryFieldInk,
      decoration: InputDecoration(
        isDense: true,
        filled: false,
        hintText: hint,
        hintStyle: const TextStyle(color: _entryFieldDim),
        contentPadding: const EdgeInsets.symmetric(vertical: 16),
        enabledBorder: const UnderlineInputBorder(
          borderSide: BorderSide(color: Color(0x24ffffff), width: .5),
        ),
        focusedBorder: const UnderlineInputBorder(
          borderSide: BorderSide(color: ink),
        ),
      ),
    ),
  ],
);
