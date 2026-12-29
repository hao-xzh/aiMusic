part of '../browse.dart';

// Use the cover's edge colour on the insert. Desaturated and missing images
// use the same stable paper for every presentation of that collection.
Color _spinePaper(Color sample, String key) {
  const stock = [
    Color(0xffde86ac),
    Color(0xffefe9d8),
    Color(0xff58484e),
    Color(0xffe1eeeb),
    Color(0xff596348),
    Color(0xffbba1a3),
    Color(0xffacbf65),
    Color(0xffdcdcc8),
    Color(0xffb88c61),
    Color(0xffbcbeb8),
    Color(0xff4b5344),
    Color(0xff393442),
  ];
  final color = HSLColor.fromColor(sample);
  if (sample == desktopLibraryBackground || color.saturation < .075) {
    return stock[key.codeUnits.fold<int>(
      0,
      (n, c) => (31 * n + c) % stock.length,
    )];
  }
  final l = color.lightness;
  return HSLColor.fromAHSL(
    1,
    color.hue,
    (color.saturation * 1.23).clamp(.15, .65),
    l < .36 ? (.19 + l * .45) : (.44 + l * .48),
  ).toColor();
}

class _SpineTitle extends StatelessWidget {
  const _SpineTitle(this.title, {required this.width, required this.color});
  final String title;
  final double width;
  final Color color;
  static final _space = RegExp(r'\s+');
  static final _ideograph = RegExp(
    r'[\u3000-\u30ff\u3400-\u9fff\uf900-\ufaff]',
  );

  @override
  Widget build(BuildContext context) {
    final name = title.trim().replaceAll(_space, ' ');
    final style = DefaultTextStyle.of(context).style.copyWith(
      color: color,
      fontSize: (width * .46).clamp(14.0, 24.0),
      fontWeight: FontWeight.w700,
      height: 1.04,
    );
    if (!_ideograph.hasMatch(name)) {
      return Align(
        alignment: Alignment.bottomCenter,
        child: RotatedBox(
          quarterTurns: 1,
          child: Text(
            name,
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: style.copyWith(fontFamily: 'Baskerville', height: 1.12),
          ),
        ),
      );
    }
    // The jacket supplies the accessible title. Lay out contiguous runs,
    // rather than constructing a widget and transform for every character.
    return SizedBox.expand(
      child: RepaintBoundary(
        child: CustomPaint(
          painter: _SpinePrint(name, style, MediaQuery.textScalerOf(context)),
        ),
      ),
    );
  }
}

class _SpinePrint extends CustomPainter {
  const _SpinePrint(this.name, this.style, this.scaler);
  final String name;
  final TextStyle style;
  final TextScaler scaler;

  @override
  void paint(Canvas canvas, Size size) {
    if (size.isEmpty) return;
    final step = scaler.scale(style.fontSize!) * style.height!;
    final runs = <(TextPainter, bool)>[];
    final chars = name.characters.take(42).toList();
    var room = size.height;
    var start = 0;
    while (start < chars.length && room >= 1) {
      final upright = _SpineTitle._ideograph.hasMatch(chars[start]);
      var end = start + 1;
      while (end < chars.length &&
          _SpineTitle._ideograph.hasMatch(chars[end]) == upright) {
        end++;
      }
      final fit = math.max(1, (room / step).floor());
      final trim =
          upright &&
          (end - start > fit || (end < chars.length && end - start == fit));
      final text = trim
          ? [...chars.getRange(start, start + fit - 1), '…'].join('\n')
          : chars.getRange(start, end).join(upright ? '\n' : '');
      final run = TextPainter(
        text: TextSpan(text: text, style: style),
        textDirection: TextDirection.ltr,
        textScaler: scaler,
        textAlign: TextAlign.center,
        maxLines: upright ? fit : 1,
        ellipsis: upright ? null : '…',
      )..layout(maxWidth: upright ? double.infinity : room);
      runs.add((run, upright));
      room -= upright ? run.height : run.width;
      if (trim || run.didExceedMaxLines) break;
      start = end;
    }
    canvas.save();
    canvas.clipRect(Offset.zero & size);
    canvas.translate(size.width / 2, math.max(0, room));
    for (final (run, upright) in runs) {
      if (upright) {
        run.paint(canvas, Offset(-run.width / 2, 0));
        canvas.translate(0, run.height);
      } else {
        canvas.save();
        canvas.rotate(math.pi / 2);
        run.paint(canvas, Offset(0, -run.height / 2));
        canvas.restore();
        canvas.translate(0, run.width);
      }
      run.dispose();
    }
    canvas.restore();
  }

  @override
  bool shouldRepaint(_SpinePrint old) =>
      old.name != name || old.style != style || old.scaler != scaler;
}

// The print, the clear edge and the reflected light are separate layers.
// The bounded insert is reused throughout the turn and the slide-out.
class _JewelCase extends StatelessWidget {
  const _JewelCase({
    super.key,
    required this.cover,
    required this.surface,
    required this.width,
    this.turn = 1,
    this.spine = false,
    this.wallGlass,
    this.child,
  });

  static const ratio = 1.015;
  final String cover;
  final Color surface;
  final double width, turn;
  final bool spine;
  final _WallGlass? wallGlass;
  final Widget? child;

  @override
  Widget build(BuildContext context) {
    final radius = spine ? width * .115 : (width * .014).clamp(3.0, 8.0);
    final edge = spine ? width * .093 : (width * .012).clamp(3.0, 7.0);
    final cap = spine ? width * .20 : edge;
    return ExcludeSemantics(
      child: IgnorePointer(
        child: ClipRRect(
          borderRadius: BorderRadius.circular(radius),
          child: CustomPaint(
            foregroundPainter: _CaseFinish(
              spine,
              turn,
              edge,
              cap,
              radius,
              stamp: wallGlass,
              scale: wallGlass == null
                  ? 1
                  : MediaQuery.devicePixelRatioOf(context),
            ),
            child: ColoredBox(
              color: surface,
              child: Stack(
                fit: StackFit.expand,
                children: [
                  Positioned.fill(
                    left: edge,
                    right: edge,
                    top: cap,
                    bottom: cap,
                    child: RepaintBoundary(
                      child: Align(
                        alignment: Alignment.bottomCenter,
                        child: FractionallySizedBox(
                          heightFactor: spine ? .308 : 1,
                          widthFactor: 1,
                          child: Stack(
                            fit: StackFit.expand,
                            children: [
                              if (cover.isEmpty)
                                const CustomPaint(painter: _VinylPlaceholder())
                              else
                                Cover(cover, size: spine ? 128 : width),
                              if (spine)
                                DecoratedBox(
                                  decoration: BoxDecoration(
                                    gradient: LinearGradient(
                                      begin: Alignment.topCenter,
                                      end: Alignment.bottomCenter,
                                      colors: [
                                        surface,
                                        surface.withAlpha(164),
                                        surface.withAlpha(0),
                                      ],
                                      stops: const [0, .115, .36],
                                    ),
                                  ),
                                ),
                            ],
                          ),
                        ),
                      ),
                    ),
                  ),
                  ?child,
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}

// All wall inserts have the same square mould. A perspective transform keeps
// the individual boundaries out of the usual raster cache. Share just the
// transparent plastic at display resolution, leaving artwork and badges live.
class _WallGlass {
  ui.Image? _image;
  Size? _size;
  double? _scale;
  final _paint = Paint()..filterQuality = FilterQuality.low;

  void draw(Canvas canvas, Size size, _CaseFinish finish) {
    final scale = finish.scale;
    if (_size != size || _scale != scale || _image == null) {
      final width = (size.width * scale).ceil();
      final height = (size.height * scale).ceil();
      final recorder = ui.PictureRecorder();
      final mould = Canvas(recorder)
        ..scale(width / size.width, height / size.height);
      finish._draw(mould, size);
      final picture = recorder.endRecording();
      final image = picture.toImageSync(width, height);
      picture.dispose();
      _image?.dispose();
      _image = image;
      _size = size;
      _scale = scale;
    }
    final image = _image!;
    canvas.drawImageRect(
      image,
      Rect.fromLTWH(0, 0, image.width.toDouble(), image.height.toDouble()),
      Offset.zero & size,
      _paint,
    );
  }

  void dispose() {
    _image?.dispose();
    _image = null;
  }
}

class _CaseFinish extends CustomPainter {
  const _CaseFinish(
    this.spine,
    this.turn,
    this.edge,
    this.cap,
    this.radius, {
    this.stamp,
    this.scale = 1,
  });
  final _WallGlass? stamp;
  final double scale;
  final bool spine;
  final double turn, edge, cap, radius;

  static const _lip = [
    Color(0xa7334244),
    Color(0xd0eaf7f5),
    Color(0xaed6e4e1),
    Color(0x886c8180),
    Color(0x8ea2b7b4),
    Color(0xb2f2fffc),
    Color(0x9a768985),
    Color(0xb22f393a),
  ];
  static const _bands = [0.0, .12, .24, .46, .62, .78, .9, 1.0];

  @override
  void paint(Canvas canvas, Size size) {
    if (size.isEmpty) return;
    if (stamp case final glass? when !spine && turn == 1) {
      glass.draw(canvas, size, this);
      return;
    }
    _draw(canvas, size);
  }

  void _draw(Canvas canvas, Size size) {
    final w = size.width, h = size.height;
    if (w <= edge * 2 || h <= cap * 2) return;
    final rect = Offset.zero & size;
    final frame = RRect.fromRectAndRadius(rect, Radius.circular(radius));
    final glass = Paint();
    void lip(Rect r, Offset from, Offset to) {
      canvas.drawRect(
        r,
        glass..shader = ui.Gradient.linear(from, to, _lip, _bands),
      );
    }

    // Transparent refracting walls, darker along the paper-facing edge.
    lip(Rect.fromLTWH(0, 0, edge, h), Offset.zero, Offset(edge, 0));
    lip(Rect.fromLTWH(w - edge, 0, edge, h), Offset(w, 0), Offset(w - edge, 0));
    lip(Rect.fromLTWH(0, 0, w, cap), Offset.zero, Offset(0, cap));
    lip(Rect.fromLTWH(0, h - cap, w, cap), Offset(0, h), Offset(0, h - cap));
    final insert = Rect.fromLTRB(edge, cap, w - edge, h - cap);
    final bevel = (edge * .95 / insert.width).clamp(.001, .25);
    canvas.drawRect(
      insert,
      glass
        ..shader = ui.Gradient.linear(
          insert.topLeft,
          insert.topRight,
          const [
            Color(0x6417292b),
            Color(0x0a000000),
            Color(0x00ffffff),
            Color(0x12ffffff),
            Color(0x59203030),
          ],
          [0, bevel, .48, 1 - bevel, 1],
        ),
    );
    if (!spine) {
      // A soft translucent strip catches the image below the left side.
      final join = w * .103;
      final strip = Rect.fromLTRB(edge, cap, join, h - cap);
      canvas.drawRect(
        strip,
        glass
          ..shader = ui.Gradient.linear(
            strip.topLeft,
            strip.topRight,
            const [
              Color(0x70e4f5ed),
              Color(0x35d0e1dd),
              Color(0x41a8beb7),
              Color(0x4d637a79),
              Color(0x7af6ffff),
              Color(0x8f414a47),
            ],
            const [0, .10, .64, .90, .955, 1],
          ),
      );
      canvas.drawRect(
        Rect.fromLTWH(join, cap, edge * .45, h - cap * 2),
        glass
          ..shader = null
          ..color = const Color(0x68f6ffff),
      );
      final glint = (1 - turn) * .55;
      canvas.drawRect(
        insert,
        glass
          ..shader = ui.Gradient.linear(
            Offset(w * glint, 0),
            Offset(w, h * .72),
            [
              const Color(0x16edf4ff),
              Colors.white.withValues(alpha: .025 + glint * .2),
              const Color(0x00ffffff),
              const Color(0x0feafafa),
            ],
            const [0, .25, .44, 1],
          ),
      );
    }
    glass
      ..shader = ui.Gradient.linear(
        rect.topLeft,
        rect.bottomRight,
        const [
          Color(0xe6ffffff),
          Color(0x53788486),
          Color(0xb9f6ffff),
          Color(0x7f90a09d),
        ],
        const [0, .34, .67, 1],
      )
      ..style = PaintingStyle.stroke
      ..strokeWidth = edge * .25;
    canvas.drawRRect(frame.deflate(edge * .22), glass);
    canvas.drawRRect(
      frame.deflate(edge * .72),
      glass..strokeWidth = edge * .13,
    );
  }

  @override
  bool shouldRepaint(_CaseFinish oldDelegate) =>
      stamp != oldDelegate.stamp ||
      scale != oldDelegate.scale ||
      spine != oldDelegate.spine ||
      turn != oldDelegate.turn ||
      edge != oldDelegate.edge ||
      cap != oldDelegate.cap ||
      radius != oldDelegate.radius;
}
