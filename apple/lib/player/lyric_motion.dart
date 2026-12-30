part of '../player.dart';

// An interrupted focus switch resumes from its current value. Colour and
// blur use UI time. Pronunciation, lift and emphasis use media time only.
class _LyricFade {
  int? _at;
  double _from = 0, _to = 0;

  void reset() => _at = null;

  // Check the last rendered sample, not the next frame's wall time. Even a
  // long frame must draw the final value of a fade (blur is the longest).
  bool changingAt(int sample) =>
      _at == null || (_from != _to && sample - _at! < 250);

  double value(
    bool on,
    int now, {
    Curve curve = _lyricEase,
    int duration = 100,
  }) {
    final target = on ? 1.0 : 0.0;
    final at = _at;
    if (at == null || duration == 0) {
      _at = now;
      _from = _to = target;
      return target;
    }
    final t = ((now - at) / duration).clamp(0.0, 1.0);
    final current = _from + (_to - _from) * curve.transform(t);
    if (_to != target) {
      _at = now;
      _from = current;
      _to = target;
    }
    return current;
  }
}

class _VocalLayout {
  _VocalLayout(
    this.text,
    this.roman,
    this.translation, {
    double minTextHeight = 0,
  }) : textHeight = math.max(minTextHeight, text.painter.height),
       start = _LyricTimeline.voiceStart(text.voice!),
       end = _LyricTimeline.voiceEnd(text.voice!);
  final _LyricFragment text;
  final _LyricFragment? roman, translation;
  final double textHeight;
  final int start, end;
  final color = _LyricFade(), past = _LyricFade();
  double top = 0, height = 0, margin = 0, reveal = 1, sub = 0;
  double get subTop => margin + textHeight;
  bool get background => text.role == 1;

  double place(double y, int position, double translationProgress, double gap) {
    top = y;
    margin = gap;
    reveal = background
        ? _lineSwitch.transform(
            ((position - start + 400) / 400).clamp(0.0, 1.0),
          )
        : 1;
    sub = translationProgress;
    var full = 0.0, limit = 0.0;
    for (final item in [roman, translation]) {
      if (item == null) continue;
      full += item.painter.height + item.font * .2 * sub;
      limit += text.font * 50 / 22;
    }
    if (full > 0 && !background) {
      full += text.font * .34;
      limit += text.font * .34;
    }
    final exposed = background
        ? full * sub
        : math.min(full, math.max(full, limit) * sub);
    height = (subTop + exposed) * reveal;
    return height;
  }
}

extension _DesktopLyricPainting on _LyricsPainter {
  static final _restingBlur = Paint()
    ..imageFilter = ui.ImageFilter.blur(
      sigmaX: 2,
      sigmaY: 2,
      tileMode: TileMode.decal,
    );

  void _paintInterlude(
    Canvas canvas,
    _LyricSlot slot,
    double top,
    int position,
  ) {
    final duration = math.max(1, slot.line.end - slot.line.start);
    final elapsed = position - slot.line.start;
    final current = elapsed.clamp(0, duration);
    if (current >= duration - 250) return;
    const easeIn = Cubic(.42, 0, 1, 1);
    double heartbeat(int ms) {
      final phase = (ms % 5000) / 2500;
      return phase <= 1
          ? 1 + .2 * easeIn.transform(phase)
          : 1.2 - .2 * easeIn.transform(phase - 1);
    }

    final ending = current - duration + 1500;
    final tail = 1 - ((ending - 1130) / 120).clamp(0.0, 1.0);
    final alpha = tail * tail;
    var zoom = 1.0;
    if (animateFocus && elapsed >= 0) {
      if (ending <= 0) {
        zoom = heartbeat(current);
      } else if (ending <= 1130) {
        zoom = ui.lerpDouble(
          heartbeat(duration - 1500),
          1.4,
          easeIn.transform(ending / 1130),
        )!;
      } else {
        zoom = 1.4 * alpha;
      }
    }
    final diameter = slot.font * 8.5 / 22 * zoom;
    final center = slot.leftAligned
        ? _phoneLandscapeLyricInset + 2 * diameter
        : slot.width / 2;
    for (var i = 0; i < 3; i++) {
      final t = _lyricEase.transform(
        (current * 3 / duration - i).clamp(0.0, 1.0),
      );
      canvas.drawCircle(
        Offset(
          center + (i - 1) * diameter * 1.5,
          top + (slot.height + slot.font * 30 / 28) / 2,
        ),
        diameter / 2,
        Paint()
          ..color = palette.foreground.withValues(alpha: alpha * (.3 + .7 * t)),
      );
    }
  }

  void _paintDesktopRow(
    Canvas canvas,
    _LyricSlot slot,
    double top,
    int index,
    int position,
    int now,
    bool current,
    List<PipoHdrLyricGlyph>? glyphs,
  ) {
    final singing = timeline.isActive(index, position);
    final independent = timeline.isIndependent(index);
    final picked = index == selected;
    final active = singing || (current && !browsing && !independent);
    final selectedFocus = slot.focusFade.value(
      picked || (browsing || independent ? singing : current),
      now,
      curve: _lineSwitch,
      duration: animateFocus ? 100 : 0,
    );
    final focus = browsing || independent || picked
        ? selectedFocus
        : timeline.focus(index, top - focusY);
    final blur =
        slot.blurFade.value(
          !active && !browsing && !picked && index > 0,
          now,
          curve: Curves.linear,
          duration: animateFocus ? 250 : 0,
        ) *
        2;
    final zoom = 1 + .05 * focus;
    final pivot = Offset(
      slot.leftAligned ? _phoneLandscapeLyricInset : slot.width / 2,
      top + slot.height / 2,
    );
    final shift = pivot * (1 - zoom);
    final blurred = blur > .05;
    // Both phone compositors draw sharp glyph masks. During the transition
    // let the blurred Flutter row finish before adding native highlights.
    final rowGlyphs = blurred && !_macPlayer ? null : glyphs;
    final firstGlyph = glyphs?.length ?? 0;
    canvas.save();
    canvas.translate(shift.dx, shift.dy);
    canvas.scale(zoom);
    if (blurred) {
      canvas.saveLayer(
        Rect.fromLTWH(0, top, slot.width, slot.height).inflate(8),
        blur == 2
            ? _restingBlur
            : (Paint()
                ..imageFilter = ui.ImageFilter.blur(
                  sigmaX: blur,
                  sigmaY: blur,
                  tileMode: TileMode.decal,
                )),
      );
    }
    for (final block in slot.vocals) {
      if (block.height <= 0) continue;
      final fragment = block.text;
      final vocal = position >= block.start && position <= block.end;
      final color = block.color.value(
        vocal,
        now,
        duration: animateFocus ? 100 : 0,
      );
      final expired = block.background
          ? position > block.end
          : !active && timeline.isPast(index, position);
      final past = block.past.value(
        expired,
        now,
        duration: animateFocus ? 100 : 0,
      );
      final rest = ui.lerpDouble(palette.unsung.a, .4, past)!;
      final sharedFocus =
          !browsing &&
          (!block.background || fragment.voice!.trailing == slot.line.trailing);
      final timed = fragment.selections.isNotEmpty;
      // The scroll cue may precede the vocal. On a line-only document the
      // brightness itself is the sung indicator, so follow the vocal clock.
      final strength = sharedFocus
          ? (timed ? math.max(focus, color) : color)
          : (picked && !vocal && !block.background ? selectedFocus : color);
      final base = top + block.top;
      final origin = Offset(
        slot.leftAligned
            ? _phoneLandscapeLyricInset
            : (slot.width - fragment.width) / 2,
        base + block.margin - (1 - block.reveal) * 4,
      );
      if (block.reveal < 1) {
        canvas.save();
        final clip = Rect.fromLTWH(0, base, slot.width, block.height);
        canvas.clipRect(clip);
        canvas.saveLayer(
          clip,
          Paint()..color = Colors.white.withValues(alpha: block.reveal),
        );
      }
      if (timed && !(picked && !vocal && browsing && !block.background)) {
        _paintTimedLine(
          canvas,
          fragment,
          origin,
          position,
          palette,
          rest,
          strength,
          block.reveal < 1 ? null : rowGlyphs,
          scale,
          animate: animateFocus,
        );
      } else {
        final alpha = ui.lerpDouble(rest, .92, strength)!;
        _paintStatic(canvas, fragment, origin, alpha);
      }
      if (block.sub > 0 && (block.roman != null || block.translation != null)) {
        canvas.save();
        final subY = origin.dy + block.textHeight;
        canvas.clipRect(
          Rect.fromLTRB(0, subY, slot.width, base + block.height),
        );
        var y = subY - (1 - block.sub) * fragment.font * 10 / 22;
        for (final item in [block.roman, block.translation]) {
          if (item == null) continue;
          y += item.font * .2 * block.sub;
          final alpha = item.role == 3
              ? ui.lerpDouble(palette.unsung.a, .92, color)!
              : .45;
          _paintStatic(canvas, item, Offset(origin.dx, y), alpha * block.sub);
          y += item.painter.height;
        }
        canvas.restore();
      }
      if (block.reveal < 1) {
        canvas.restore();
        canvas.restore();
      }
    }
    if (blurred) canvas.restore();
    canvas.restore();
    if (glyphs != null && zoom != 1) {
      for (var i = firstGlyph; i < glyphs.length; i++) {
        glyphs[i] = _scaleGlyph(glyphs[i], shift, zoom);
      }
    }
  }

  void _paintStatic(
    Canvas canvas,
    _LyricFragment fragment,
    Offset origin,
    double alpha,
  ) {
    // Keep the shaped paragraph through the fade rather than relaying it out
    // in every intermediate colour.
    canvas.saveLayer(
      (origin & fragment.painter.size).inflate(5),
      Paint()..color = Colors.white.withValues(alpha: alpha),
    );
    fragment.painter.paint(canvas, origin);
    canvas.restore();
  }
}
