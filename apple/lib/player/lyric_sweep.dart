part of '../player.dart';

// As in NativeRowSweepBand, each visual line has one continuous front. Word
// and letter transforms never change the location or timing of that front.
class _SweepStep {
  const _SweepStep(this.start, this.end, this.from, this.to);
  final int start, end;
  final double from, to;

  double at(int time) =>
      from + (to - from) * ((time - start) / (end - start)).clamp(0.0, 1.0);
}

typedef _SweepCell = ({int start, int end, double edge, double lead});

class _SweepBand {
  _SweepBand(
    this.bounds,
    this.rtl,
    this.feather,
    List<_SweepCell> cells,
    this.ink,
  ) {
    cells.sort((a, b) => a.start.compareTo(b.start));
    for (var i = 0; i < cells.length;) {
      final start = cells[i].start;
      var furthest = cells[i++];
      var end = furthest.end;
      while (i < cells.length && cells[i].start == start) {
        final cell = cells[i++];
        if (cell.edge > furthest.edge) furthest = cell;
        end = math.max(end, cell.end);
      }
      final from = steps.lastOrNull?.at(start) ?? rest;
      final to = i == cells.length
          ? finish + feather
          : furthest.edge + feather * furthest.lead;
      steps.add(
        _SweepStep(start, math.max(start + 1, end), from, math.max(from, to)),
      );
    }
  }

  final Rect bounds;
  final bool rtl;
  final double feather;
  final List<_LyricInk> ink;
  final steps = <_SweepStep>[];
  late final _motion = _motionWindows();

  // Round outwards so fractional letter delays cannot trim the glow. The
  // longer lift is still sampled by placed() outside these intervals.
  late final _glowWindows = [
    for (final piece in ink)
      if (piece.slowStart case final slow?)
        (
          slow + piece.stagger.floor(),
          slow + piece.stagger.ceil() + piece.duration,
        ),
  ];

  bool canGlowAt(int time) {
    for (final (start, end) in _glowWindows) {
      if (time > start && time < end) return true;
    }
    return false;
  }

  // A gap in the sweep is quiet only after all word lifts and staggered
  // emphasis tails have settled. Merge once, including overlapping voices
  // and pronunciation slices whose timing differs from the parent word.
  List<(int, int)> _motionWindows() {
    final windows = [for (final step in steps) (step.start, step.end)];
    for (final piece in ink) {
      final word = piece.word;
      windows.add((word.start, math.max(word.start + 1000, word.end)));
      if (piece.slowStart case final slow?) {
        final tail = slow + piece.stagger + piece.duration * 1.4;
        windows.add((slow, tail.ceil() + 1));
      }
    }
    windows.sort((a, b) => a.$1.compareTo(b.$1));
    final merged = <(int, int)>[];
    var (start, end) = windows.first;
    for (var i = 1; i < windows.length; i++) {
      final next = windows[i];
      if (next.$1 > end) {
        merged.add((start, end));
        start = next.$1;
      }
      end = math.max(end, next.$2);
    }
    merged.add((start, end));
    return merged;
  }

  bool movesBetween(int before, int position) {
    // Compare against the last painted time so a jump across a whole
    // window still paints its final pose and submits the latest HDR mask.
    for (final (start, end) in _motion) {
      if (position < start) return false;
      if (before < end) return true;
    }
    return false;
  }

  double get rest => rtl ? -bounds.right : bounds.left;
  double get finish => rtl ? -bounds.left : bounds.right;

  double frontAt(int time) {
    var low = 0, high = steps.length;
    while (low + 1 < high) {
      final middle = (low + high) ~/ 2;
      if (steps[middle].start <= time) {
        low = middle;
      } else {
        high = middle;
      }
    }
    return steps[low].at(time);
  }

  ui.Image? _atlas;
  double _density = 0;
  Object _maskId = Object();
  (Offset, Color, int)? _stillKey;
  ui.Picture? _still;

  // Active words invalidate the whole viewport. Keep the original drawing
  // commands for an unchanged, unlit band, not a resampled bitmap. Wait for
  // two equal placements so scrolling and fades don't create new pictures.
  bool paintStill(
    Canvas canvas,
    ui.Image image,
    Offset origin,
    Color color,
    int position,
    bool animate,
  ) {
    if (ink.length < 3 ||
        (animate &&
            position > _motion.first.$1 &&
            position < _motion.last.$2)) {
      return false;
    }
    final phase = !animate
        ? 0
        : position <= _motion.first.$1
        ? -1
        : 1;
    final key = (origin, color, phase);
    if (_stillKey != key) {
      _stillKey = key;
      _still?.dispose();
      _still = null;
      return false;
    }
    if (_still == null) {
      final recorder = ui.PictureRecorder();
      final layer = Canvas(recorder);
      final paint = Paint()
        ..filterQuality = FilterQuality.low
        ..colorFilter = ColorFilter.mode(color, BlendMode.srcIn);
      for (final piece in ink) {
        final (dst, _) = piece.placed(position, animate, origin);
        layer.drawImageRect(image, piece.source, dst, paint);
      }
      _still = recorder.endRecording();
    }
    canvas.drawPicture(_still!);
    return true;
  }

  // Pack independently moving pieces with clear bearings into one mask. Both
  // renderers sample the same ink and baseline, including before/after a word.
  ui.Image atlas(_LyricFragment fragment, double density) {
    if (_density == density && _atlas != null) return _atlas!;
    dispose();
    _density = density;
    _maskId = Object();
    final recorder = ui.PictureRecorder();
    final canvas = Canvas(recorder)..scale(density);
    final style = fragment.inkStyle.copyWith(height: 1.7);
    final pad = (fragment.scaler.scale(fragment.font) * .18 * density).ceil();
    var x = 0, height = 1;
    for (final piece in ink) {
      final painter = TextPainter(
        text: TextSpan(text: piece.text, style: style),
        textDirection: rtl ? TextDirection.rtl : TextDirection.ltr,
        textScaler: fragment.scaler,
        maxLines: 1,
      )..layout();
      final w = (painter.width * density).ceil() + pad * 2;
      final h = (painter.height * density).ceil() + 2;
      final baseline = painter.computeDistanceToActualBaseline(
        TextBaseline.alphabetic,
      );
      piece.source = Rect.fromLTWH(x.toDouble(), 0, w.toDouble(), h.toDouble());
      piece.target = Rect.fromLTWH(
        (rtl ? piece.box.right - painter.width : piece.box.left) -
            pad / density,
        piece.baseline - baseline - 1 / density,
        w / density,
        h / density,
      );
      painter.paint(canvas, Offset((x + pad) / density, 1 / density));
      painter.dispose();
      x += w;
      height = math.max(height, h);
    }
    final picture = recorder.endRecording();
    try {
      return _atlas = picture.toImageSync(x, height);
    } finally {
      picture.dispose();
    }
  }

  Future<ui.Image> Function() bindMask(Object id) => () async {
    final atlas = _atlas;
    if (atlas == null || id != _maskId) throw Exception('Lyric layout expired');
    return atlas.clone();
  };

  void dispose() {
    _still?.dispose();
    _still = null;
    _stillKey = null;
    _atlas?.dispose();
    _atlas = null;
  }
}

const _lyricEase = Cubic(.25, .1, .25, 1);
const _lineSwitch = Cubic(.42, 0, .58, 1);
const _wordEase = Cubic(0, 0, .58, 1);
const _slowAttack = Cubic(.2, .4, .58, 1);
const _slowRelease = Cubic(.3, 0, .58, 1);

class _LyricInk {
  _LyricInk(
    this.text,
    this.box,
    this.baseline,
    this.word, {
    this.slowStart,
    this.duration = 0,
    this.ordinal = 0,
    this.units = 1,
  });

  final String text;
  final Rect box;
  final double baseline;
  final _Word word;
  final int? slowStart;
  final int duration, ordinal, units;
  double get stagger => duration * .4 * ordinal / units;
  late Rect source, target;

  (Rect, double) placed(int time, bool animate, Offset origin) {
    final (bounds, emphasis) = pose(time, animate);
    return (bounds.shift(origin), emphasis);
  }

  // Return the transformed mask bounds and the independent glow/HDR envelope.
  (Rect, double) pose(int time, bool animate) {
    if (!animate) return (target, 0);
    final elapsed = time - word.start;
    if (slowStart == null) {
      final t = (elapsed / math.max(1000, word.end - word.start)).clamp(
        0.0,
        1.0,
      );
      return (target.translate(0, -2 * _wordEase.transform(t)), 0);
    }
    final base = (elapsed / 600).clamp(0.0, 1.0);
    final t = (time - slowStart! - stagger) / duration;
    final phase = t.clamp(0.0, 1.0);
    final emphasis = phase < .5
        ? _slowAttack.transform(phase * 2)
        : 1 - _slowRelease.transform(phase * 2 - 1);
    final lift = math.sin(math.pi * (t / 1.4).clamp(0.0, 1.0));
    // Android uses a fixed 22 px motion reference, independent of text size.
    final dx = 22 * .015 * emphasis * (ordinal - (units - 1) / 2);
    final dy =
        -2 * base * base * (3 - 2 * base) -
        22 * (.05 * lift + .0125 * emphasis);
    final zoom = 1 + .05 * emphasis;
    final center = box.center;
    final origin = center + (target.topLeft - center) * zoom + Offset(dx, dy);
    return (origin & (target.size * zoom), emphasis);
  }
}

int _sweepLength(String text) =>
    text.replaceAll(_lyricWhitespace, '').runes.length;

List<_SweepBand> _sweepBands(_LyricFragment fragment) {
  final result = <_SweepBand>[];
  final em = fragment.scaler.scale(fragment.font);
  final painter = fragment.painter;
  final metrics = painter.computeLineMetrics();
  if (metrics.isEmpty) return result;
  var cells = <_SweepCell>[];
  var pieces = <_LyricInk>[];
  var bounds = Rect.zero;
  var rtl = false;
  void finish() {
    if (cells.isEmpty) return;
    result.add(_SweepBand(bounds, rtl, em * .8, cells, pieces));
    cells = <_SweepCell>[];
    pieces = <_LyricInk>[];
  }

  for (final token in fragment.selections) {
    final word = token.word;
    final visible = fragment.displayText.substring(
      token.textStart,
      token.textEnd,
    );
    final length = _sweepLength(visible);
    final units = visible.characters.where((c) => c.trim().isNotEmpty).length;
    // Only the sweep needs the pronunciation slices. Resolve them once,
    // when this row first builds its bands, using the final wrapped text.
    final slices =
        (_macPlayer || fragment.useTimeline) &&
            fragment.voice != null &&
            word.timingParts.length > 1
        ? _macLyricPronunciationParts(word, visible, token.textStart)
        : const <_LyricGlyphSpan>[];
    final parts = slices.isEmpty
        ? [token]
        : [
            for (final slice in slices)
              _TimedSelection(slice.word, slice.start, slice.end),
          ];
    var ordinal = 0;
    for (final part in parts) {
      final timing = part.word;
      final duration = timing.end - timing.start;
      final displayed = identical(part, token)
          ? visible
          : fragment.displayText.substring(part.textStart, part.textEnd);
      final slow =
          fragment.role == 0 &&
          duration >= 1000 &&
          part.sourceText.trimRight().characters.length <= 7;
      final lead = length >= 1 && length <= 2
          ? .5
          : _sweepLength(displayed) < 3
          ? .25
          : .12;
      var offset = part.textStart;
      var start = offset, end = offset;
      var area = Rect.zero;
      var isRtl = false;
      final letters = <(String, Rect, int)>[];
      void addRun() {
        if (area.isEmpty) return;
        final row = metrics.firstWhere(
          (m) => area.center.dy <= m.baseline + m.descent,
          orElse: () => metrics.last,
        );
        // Match Android's shaped advance where it extends past the ink.
        // An upstream caret keeps a wrapped run's end on its own row.
        final caret = painter.getOffsetForCaret(
          TextPosition(offset: end, affinity: TextAffinity.upstream),
          Rect.zero,
        );
        final inkEdge = isRtl ? area.left : area.right;
        final advanceEdge =
            caret.dy >= row.baseline - row.ascent - 1 &&
                caret.dy <= row.baseline + row.descent &&
                (caret.dx - inkEdge).abs() <= em
            ? caret.dx
            : inkEdge;
        final sweepArea = isRtl
            ? Rect.fromLTRB(
                math.min(area.left, advanceEdge),
                area.top,
                area.right,
                area.bottom,
              )
            : Rect.fromLTRB(
                area.left,
                area.top,
                math.max(area.right, advanceEdge),
                area.bottom,
              );
        if (cells.isNotEmpty &&
            (isRtl != rtl ||
                (area.center.dy - bounds.center.dy).abs() > em * .5)) {
          finish();
        }
        rtl = isRtl;
        bounds = cells.isEmpty ? sweepArea : bounds.expandToInclude(sweepArea);
        cells.add((
          start: timing.start,
          end: timing.end,
          edge: rtl ? -sweepArea.left : sweepArea.right,
          lead: lead,
        ));
        final baseline = row.baseline;
        if (slow && letters.isNotEmpty) {
          for (final (letter, box, index) in letters) {
            pieces.add(
              _LyricInk(
                letter,
                box,
                baseline,
                word,
                slowStart: timing.start,
                duration: duration,
                ordinal: index,
                units: math.max(1, units),
              ),
            );
          }
        } else {
          pieces.add(
            _LyricInk(
              fragment.displayText.substring(start, end),
              area,
              baseline,
              word,
            ),
          );
        }
        area = Rect.zero;
        letters.clear();
      }

      // A single ordinary run can be measured whole, preserving ligatures
      // even when a font provides no box for one constituent character.
      final trimmed = displayed.trim();
      if (trimmed.isEmpty) continue;
      if (!slow) {
        start = part.textStart + displayed.length - displayed.trimLeft().length;
        end = start + trimmed.length;
        final boxes = trimmed == displayed
            ? part.boxes
            : painter.getBoxesForSelection(
                TextSelection(baseOffset: start, extentOffset: end),
                boxHeightStyle: ui.BoxHeightStyle.max,
              );
        if (boxes.length == 1 && !boxes.first.toRect().isEmpty) {
          area = boxes.first.toRect();
          isRtl = boxes.first.direction == TextDirection.rtl;
          addRun();
          ordinal += trimmed.characters
              .where((c) => c.trim().isNotEmpty)
              .length;
          continue;
        }
      }

      // Measure the shaped paragraph only while preparing the plan. Spaces
      // advance the next onset but never move the previous syllable's target.
      for (final letter in displayed.characters) {
        final first = offset;
        offset += letter.length;
        if (letter.trim().isEmpty) continue;
        final boxes = painter.getBoxesForSelection(
          TextSelection(baseOffset: first, extentOffset: offset),
          boxHeightStyle: ui.BoxHeightStyle.max,
        );
        final index = ordinal++;
        if (boxes.isEmpty) continue;
        final box = boxes.first.toRect();
        if (box.isEmpty) continue;
        final reverse = boxes.first.direction == TextDirection.rtl;
        if (!area.isEmpty &&
            (reverse != isRtl ||
                (box.center.dy - area.center.dy).abs() > em * .5)) {
          addRun();
        }
        isRtl = reverse;
        if (area.isEmpty) start = first;
        end = offset;
        area = area.isEmpty ? box : area.expandToInclude(box);
        if (slow) letters.add((letter, box, index));
      }
      addRun();
    }
  }
  finish();
  return result;
}

const _sweepStops = <double>[0, .24, .48, .76, 1];
final _sweepGlowBlur = ui.ImageFilter.blur(sigmaX: 5, sigmaY: 5);

void _paintTimedLine(
  Canvas canvas,
  _LyricFragment fragment,
  Offset origin,
  int position,
  _CoverPalette palette,
  double restAlpha,
  double focus,
  List<PipoHdrLyricGlyph>? glyphs,
  double scale, {
  required Offset shift,
  required double zoom,
  required bool animate,
}) {
  Rect hdrRect(Rect rect) => zoom == 1
      ? rect
      : Rect.fromPoints(
          rect.topLeft * zoom,
          rect.bottomRight * zoom,
        ).shift(shift);

  final foreground = palette.foreground;
  final sung = foreground.withValues(
    alpha: ui.lerpDouble(restAlpha, 1, focus)!,
  );
  final unsung = foreground.withValues(
    alpha: ui.lerpDouble(restAlpha, .5, focus)!,
  );
  final accent = palette.accent;
  late final tint = _mixCoverColor(
    foreground,
    accent.withValues(alpha: 1),
    .4 * accent.a * focus,
  );
  Color at(double stop, double strength) => _mixCoverColor(
    foreground,
    tint,
    strength,
  ).withValues(alpha: ui.lerpDouble(sung.a, unsung.a, stop)!);
  final bands = fragment.bands;
  if (bands.isEmpty) {
    fragment.tinted(sung).paint(canvas, origin);
    return;
  }
  late final paint = Paint()..filterQuality = FilterQuality.low;
  Paint? glowPaint;
  for (final band in bands) {
    final image = band.atlas(fragment, scale);
    // At zero focus both sides of the sweep use the same base colour.
    // The surrounding row still applies its live blur, clip and transform.
    if (_androidLyrics &&
        focus == 0 &&
        band.paintStill(canvas, image, origin, unsung, position, animate)) {
      continue;
    }
    final front = band.frontAt(position);
    final direction = band.rtl ? -1.0 : 1.0;
    final start = origin.dx + (front - band.feather) * direction;
    final end = origin.dx + front * direction;
    final done = front >= band.finish + band.feather - .001;
    final future = front <= band.rest;
    final rect = band.bounds.shift(origin).inflate(band.feather * .6 + 5);
    // Compose the glyphs first. The stationary gradient then coats all the
    // moving letters exactly once, with no seams between timing fragments.
    final coating = Paint()..filterQuality = FilterQuality.low;
    if (done || future || focus <= 0) {
      coating.colorFilter = ColorFilter.mode(
        done ? sung : unsung,
        BlendMode.srcIn,
      );
    } else {
      coating.shader = ui.Gradient.linear(
        Offset(start, rect.top),
        Offset(end, rect.top),
        [sung, at(.24, .42), at(.48, 1), at(.76, .42), unsung],
        _sweepStops,
      );
    }
    // Only a long note can emit glow before the glyph pass. Keep sampling
    // every pose, including a word whose lift precedes this part's sweep.
    final noGlow =
        _androidLyrics &&
        (!animate ||
            focus <= 0 ||
            position <= band.steps.first.start ||
            !band.canGlowAt(position));
    final poses = noGlow ? null : <(Rect, double)>[];
    if (poses != null) {
      for (final piece in band.ink) {
        final pose = piece.placed(position, animate, origin);
        poses.add(pose);
        final glow = .4 * pose.$2 * focus;
        if (glow > .004) {
          canvas.drawImageRect(
            image,
            piece.source,
            pose.$1,
            (glowPaint ??= Paint()..imageFilter = _sweepGlowBlur)
              ..color = Colors.white.withValues(alpha: glow),
          );
        }
      }
    }
    final ramp = coating.shader != null;
    if (ramp) canvas.saveLayer(rect, Paint());
    final id = band._maskId;
    late final mask = band.bindMask(id);
    final edge = (start + end) / 2;
    final feather = band.feather / 2;
    for (var i = 0; i < band.ink.length; i++) {
      final piece = band.ink[i];
      final (dst, emphasis) =
          poses?[i] ?? piece.placed(position, animate, origin);
      canvas.drawImageRect(image, piece.source, dst, ramp ? paint : coating);
      if (glyphs == null ||
          focus <= .001 ||
          future ||
          (band.rtl ? dst.right <= end : dst.left >= end)) {
        continue;
      }
      final ratio = dst.width / piece.source.width;
      final atlasBounds =
          (dst.topLeft - piece.source.topLeft * ratio) &
          Size(image.width * ratio, image.height * ratio);
      // Android draws exactly the same solid coat once the whole feather
      // has passed. Use the existing completed-rect encoding, leaving a
      // pixel of clearance for the platform's float clipping coordinates.
      final solid =
          _androidLyrics &&
          !band.rtl &&
          emphasis == 0 &&
          start >= dst.right + 1;
      final clip = hdrRect(dst);
      glyphs.add(
        PipoHdrLyricGlyph(
          id: id,
          mask: mask,
          bounds: hdrRect(atlasBounds),
          opacity: focus,
          completed: solid ? [clip] : const [],
          sweeps: solid
              ? const []
              : [
                  PipoHdrLyricSweep(
                    rect: clip,
                    edge: zoom == 1 ? edge : edge * zoom + shift.dx,
                    feather: zoom == 1 ? feather : feather * zoom,
                    rtl: band.rtl,
                    emphasis: emphasis,
                    tint: tint,
                  ),
                ],
        ),
      );
    }
    if (ramp) {
      canvas.drawRect(rect, coating..blendMode = BlendMode.srcIn);
      canvas.restore();
    }
  }
}
