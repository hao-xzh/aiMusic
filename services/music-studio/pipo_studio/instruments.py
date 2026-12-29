"""Algorithmic instruments and deterministic, range-addressable MIDI synthesis."""

from __future__ import annotations

from bisect import bisect_left, bisect_right
from collections import defaultdict
from dataclasses import dataclass
import os
from pathlib import Path
from uuid import uuid4

from .capabilities import plugin_registry
from .errors import StudioError, unavailable
from .media import _pcm_dependencies
from .project import TempoMap
from .settings import Settings


_MAX_SECONDS = 600
_MAX_PCM_BYTES = 512 * 1024**2
_BLOCK_FRAMES = 16_384
_MAX_NOTES = 100_000
_MAX_POLYPHONY = 128
_MAX_TIMELINE_FRAME = (1 << 52) - 1
_DEFAULT_SEED = 0
_MASK64 = (1 << 64) - 1
_BEND_SEMITONES = 2.0

# Attack seconds, decay seconds, sustain level, release seconds.
_PRESETS = {
    "sine": (0.012, 0.10, 0.82, 0.12),
    "triangle": (0.012, 0.14, 0.75, 0.16),
    "saw": (0.018, 0.13, 0.68, 0.17),
    "bass": (0.009, 0.16, 0.72, 0.10),
    "pluck": (0.004, 0.28, 0.08, 0.18),
    "pad": (0.32, 0.65, 0.72, 0.95),
    "piano": (0.004, 0.45, 0.32, 0.38),
    "organ": (0.020, 0.14, 0.90, 0.12),
    "drums": (0.002, 0.0, 1.0, 0.0),
}

# General MIDI note numbers for the listed synthesized kit pieces.
_DRUMS = {
    35: ("kick", 0.45, 47), 36: ("kick", 0.42, 52),
    38: ("snare", 0.31, 174), 40: ("snare", 0.34, 190),
    39: ("clap", 0.28, 0),
    41: ("tom", 0.42, 90), 43: ("tom", 0.38, 105), 45: ("tom", 0.34, 122),
    47: ("tom", 0.31, 140), 48: ("tom", 0.29, 162), 50: ("tom", 0.27, 185),
    42: ("hat", 0.11, 0), 44: ("hat", 0.13, 0), 46: ("hat", 0.38, 0),
}


def _invalid(field: str, reason: str):
    raise StudioError("invalid_instrument_argument", reason, details={"field": field},
                      repair_actions=[{"action": "correct_instrument_parameters"}])


def _int(value, field: str, minimum: int, maximum: int) -> int:
    if type(value) is not int or not minimum <= value <= maximum:
        _invalid(field, f"{field} 必须是 {minimum} 至 {maximum} 的整数。")
    return value


def _real(value, field: str, minimum: float, maximum: float) -> float:
    if type(value) not in (float, int) or not minimum <= value <= maximum:
        _invalid(field, f"{field} 必须是 {minimum} 至 {maximum} 的有限数值。")
    return float(value)


def _check_budget(frame_count: int, rate: int, channels: int):
    if frame_count > rate * _MAX_SECONDS or frame_count * channels * 4 > _MAX_PCM_BYTES:
        raise StudioError("instrument_render_budget", "本次合成范围超过时间或 PCM 大小预算。",
                          details={"maximum_seconds": _MAX_SECONDS, "maximum_pcm_bytes": _MAX_PCM_BYTES},
                          repair_actions=[{"action": "select_shorter_tick_range"}])


def _frame(tempo: TempoMap, tick: int) -> int:
    return _int(tempo.tick_to_frame(tick), "timeline_frame", 0, _MAX_TIMELINE_FRAME)


class _Curve:
    """Sparse frame-domain control with an exact piecewise-constant integral."""

    def __init__(self, points: dict[int, float], initial: float, np):
        self.np = np
        ordered = sorted({0: initial, **points}.items())
        self.frames = np.array([point[0] for point in ordered], dtype=np.int64)
        self.values = np.array([point[1] for point in ordered], dtype=np.float64)
        self.integrals = np.r_[0.0, np.cumsum(np.diff(self.frames) * self.values[:-1])]

    def _indices(self, frames):
        return self.np.searchsorted(self.frames, frames, side="right") - 1

    def at(self, frames):
        return self.values[self._indices(frames)]

    def integral(self, frames):
        indices = self._indices(frames)
        return self.integrals[indices] + (frames - self.frames[indices]) * self.values[indices]


@dataclass(frozen=True)
class _Voice:
    start: int
    off: int
    end: int
    pitch: int
    velocity: int
    channel: int
    seed: int


def _controls(events: list[dict], tempo: TempoMap):
    controls = defaultdict(dict)
    ignored = defaultdict(int)
    parsed = []
    for index, event in enumerate(events):
        kind = event.get("type")
        label = kind[:64] if isinstance(kind, str) else "unknown_event"
        if kind in ("track_name", "end_of_track", "time_signature", "set_tempo", "key_signature"):
            continue
        if kind not in ("control_change", "pitchwheel"):
            ignored[label] += 1
            continue
        tick, raw = event.get("tick"), event.get("bytes")
        if (type(tick) is not int or tick < 0 or not isinstance(raw, list) or len(raw) != 3
                or any(type(value) is not int for value in raw)
                or not 0 <= raw[1] <= 127 or not 0 <= raw[2] <= 127
                or raw[0] & ~0x0F != (0xB0 if kind == "control_change" else 0xE0)):
            ignored[f"invalid_{label}"] += 1
            continue
        order = event.get("order")
        parsed.append((tick, order if type(order) is int else index, index, raw))
    for tick, _, _, raw in sorted(parsed):
        status, first, second = raw
        channel = status & 0x0F
        if status & 0xF0 == 0xE0:
            bend = ((second << 7) | first) - 8_192
            control, value = "bend", 2 ** ((bend / 8_192) * (_BEND_SEMITONES / 12))
        elif first == 7:
            control, value = "volume", second / 127
        elif first == 10:
            control, value = "pan", (second - 64) / (64 if second < 64 else 63)
        elif first == 64:
            control, value = "pedal", second >= 64
        else:
            ignored[f"control_change:{first}"] += 1
            continue
        controls[(channel, control)][_frame(tempo, tick)] = value
    return controls, ignored


def _noise(indices, seed: int, np):
    # A keyed sample-index transform makes noise independent of render block boundaries.
    bits = indices.astype(np.uint64) + np.uint64(seed) + np.uint64(0x9E3779B97F4A7C15)
    bits = (bits ^ (bits >> 30)) * np.uint64(0xBF58476D1CE4E5B9)
    bits = (bits ^ (bits >> 27)) * np.uint64(0x94D049BB133111EB)
    bits ^= bits >> 31
    return (bits >> 11).astype(np.float64) * (2.0 / (1 << 53)) - 1.0


class InstrumentRenderer:
    """Dry instrument audio in the project PCM format, addressable by absolute frame."""

    def __init__(self, track: dict, project: dict, settings: Settings):
        self.np, _ = _pcm_dependencies()
        self.rate = _int(project["sample_rate"], "sample_rate", 8_000, 384_000)
        self.channels = project["channels"]
        self.tempo = TempoMap(project)
        self.warnings: list[dict] = []
        instrument = track.get("instrument", {})
        backend = instrument.get("backend", "builtin")
        if backend != "builtin":
            raise unavailable("instrument_backend", "当前合成器只支持内置音色；插件和采样器由各自后端渲染。",
                              action="select_builtin_or_configure_instrument_backend")
        if set(instrument) - {"backend", "preset", "attack_seconds", "release_seconds", "seed"}:
            _invalid("instrument", "内置乐器参数仅支持 backend、preset、attack_seconds、release_seconds 和 seed。")
        self.preset = instrument.get("preset", "sine")
        if not isinstance(self.preset, str) or self.preset not in _PRESETS:
            _invalid("preset", "预设必须来自内置乐器目录。")
        if len(track["notes"]) > _MAX_NOTES or len(track["midi_events"]) > 2 * _MAX_NOTES:
            raise StudioError("instrument_event_budget", "该轨的音符或 MIDI 事件超出合成预算。",
                              repair_actions=[{"action": "split_midi_track"}])

        attack, decay, sustain, release = _PRESETS[self.preset]
        self.attack = round(_real(instrument.get("attack_seconds", attack), "attack_seconds", 0, 5) * self.rate)
        self.decay = round(decay * self.rate)
        self.sustain = sustain
        self.release = round(_real(instrument.get("release_seconds", release), "release_seconds", 0, 10) * self.rate)
        seed = _int(instrument.get("seed", _DEFAULT_SEED), "seed", 0, _MASK64)
        controls, ignored = _controls(track["midi_events"], self.tempo)
        used_channels = {note["channel"] for note in track["notes"]}
        if self.channels == 1:
            for channel in used_channels:
                ignored["control_change:10:mono"] += len(controls.get((channel, "pan"), ()))
        if self.preset == "drums":
            for channel in used_channels:
                ignored["control_change:64:drums"] += len(controls.get((channel, "pedal"), ()))
                ignored["pitchwheel:drums"] += len(controls.get((channel, "bend"), ()))

        self._volume = {channel: _Curve(controls.get((channel, "volume"), {}), 1, self.np) for channel in used_channels}
        self._pan = {channel: _Curve(controls.get((channel, "pan"), {}), 0, self.np) for channel in used_channels}
        self._bend = {channel: _Curve(controls.get((channel, "bend"), {}), 1, self.np) for channel in used_channels}
        self._voices = self._build_voices(track["notes"], controls, seed)
        self._starts = [voice.start for voice in self._voices]
        self._prefix_ends = []
        end = 0
        for voice in self._voices:
            end = max(end, voice.end)
            self._prefix_ends.append(end)
        self.end_frame = end
        self.nominal_end_frame = max((voice.off for voice in self._voices), default=0)
        counts = {name: count for name, count in sorted(ignored.items()) if count}
        if counts:
            self.warnings.append({"code": "ignored_event_types", "event_types": list(counts)[:64],
                                  "counts": dict(list(counts.items())[:64]), "additional_types": max(0, len(counts) - 64),
                                  "message": "这些原始 MIDI 事件未参与内置合成，源工程事件保持原样。"})

    def _build_voices(self, notes, controls, seed):
        pedals = {}
        for (channel, kind), values in controls.items():
            if kind == "pedal":
                # Collapse repeated positions so the next pedal-up is the next transition.
                edges = []
                previous = False
                for frame, value in sorted(values.items()):
                    if value != previous:
                        edges.append(frame)
                        previous = value
                pedals[channel] = edges

        positions, channel_ends = [], defaultdict(int)
        for note in notes:
            start = _frame(self.tempo, note["start_tick"])
            off = max(start + 1, _frame(self.tempo, note["start_tick"] + note["length_ticks"]))
            positions.append((start, off, note))
            channel_ends[note["channel"]] = max(channel_ends[note["channel"]], off)

        voices, ignored_drums, out_of_band, unreleased = [], set(), set(), set()
        for index, (start, off, note) in enumerate(positions):
            channel, pitch = note["channel"], note["pitch"]
            if self.preset == "drums":
                definition = _DRUMS.get(pitch)
                if definition is None:
                    ignored_drums.add(pitch)
                    continue
                off = start + max(1, round(definition[1] * self.rate))
                end = off + self.release
            else:
                lowest_partial = 0.5 if self.preset in ("bass", "organ") else 0.997 if self.preset == "pad" else 1
                if lowest_partial >= self._harmonic_ceiling(pitch):
                    out_of_band.add(pitch)
                    continue
                edges = pedals.get(channel, ())
                pedal = bisect_right(edges, off)
                if pedal % 2:
                    if pedal < len(edges):
                        off = edges[pedal]
                    else:
                        off = max(off, channel_ends[channel])
                        unreleased.add(channel)
                end = off + self.release
            voice_seed = (seed + (index + 1) * 0x9E3779B97F4A7C15) & _MASK64
            voices.append(_Voice(start, off, end, pitch, note["velocity"], channel, voice_seed))

        if ignored_drums:
            self.warnings.append({"code": "ignored_drum_notes", "notes": sorted(ignored_drums),
                                  "message": "内置合成鼓组没有为这些音高配置鼓件。"})
        if out_of_band:
            self.warnings.append({"code": "notes_above_synthesis_band", "notes": sorted(out_of_band),
                                  "message": "这些音高超出当前采样率的可合成频带。"})
        if unreleased:
            self.warnings.append({"code": "sustain_pedal_held", "channels": sorted(unreleased),
                                  "message": "缺少踏板抬起事件的声道在其最后音符结束后释放。"})
        changes = sorted((time, direction) for voice in voices for time, direction in ((voice.start, 1), (voice.end, -1)))
        active = 0
        for _, delta in changes:
            active += delta
            if active > _MAX_POLYPHONY:
                raise StudioError("instrument_polyphony_budget", "同时发声和释放中的音符超出合成复音预算。",
                                  details={"maximum_polyphony": _MAX_POLYPHONY},
                                  repair_actions=[{"action": "split_midi_track_or_shorten_release"}])
        return sorted(voices, key=lambda voice: voice.start)

    def _ads(self, age):
        np = self.np
        attack = self.attack
        decay = self.decay
        fade = np.minimum(1, age / attack) if attack else np.ones_like(age, dtype=np.float64)
        level = self.sustain + (1 - self.sustain) * np.clip(1 - (age - attack) / decay, 0, 1) if decay else 1
        return fade * level

    def _envelope(self, age, held: int):
        np = self.np
        before = self._ads(np.minimum(age, held))
        if self.release:
            return before * np.clip(1 - (age - held) / self.release, 0, 1) ** 2
        return before

    def _harmonic_ceiling(self, pitch: int) -> float:
        frequency = 440 * 2 ** ((pitch - 69) / 12)
        return 0.48 * self.rate / (frequency * 2 ** (_BEND_SEMITONES / 12))

    def _oscillator(self, voice: _Voice, positions, age):
        np = self.np
        curve = self._bend[voice.channel]
        frequency = 440 * 2 ** ((voice.pitch - 69) / 12)
        phase = (2 * np.pi * frequency / self.rate) * (curve.integral(positions) - curve.integral(voice.start))
        time = age / self.rate
        preset = self.preset
        ceiling = self._harmonic_ceiling(voice.pitch)
        if preset == "sine":
            return np.sin(phase) if ceiling > 1 else np.zeros_like(phase)
        if preset == "triangle":
            partials = [(harmonic, (-1) ** ((harmonic - 1) // 2) / harmonic**2, 0)
                        for harmonic in range(1, 12, 2)]
        elif preset == "saw":
            partials = [(harmonic, 0.62 / harmonic, 0) for harmonic in range(1, 19)]
        elif preset == "bass":
            partials = [(0.5, 0.55, 0), (1, 0.7, 0), (2, 0.16, 0), (3, 0.08, 0)]
        elif preset == "pluck":
            partials = [(1, 0.78, 2), (2, 0.3, 5), (3, 0.18, 8), (5, 0.1, 14)]
        elif preset == "pad":
            partials = [(0.997, 0.38, 0), (1.003, 0.38, 0), (2, 0.18, 0), (3.007, 0.07, 0)]
        elif preset == "piano":
            partials = [(1, 0.8, 0.55), (2.003, 0.31, 2.4), (3.01, 0.18, 4.5),
                        (4.02, 0.10, 7), (5.04, 0.055, 11), (7.08, 0.035, 17)]
        else:
            partials = [(0.5, 0.14, 0), (1, 0.68, 0), (2, 0.32, 0), (3, 0.17, 0), (4, 0.12, 0)]
        output = np.zeros_like(phase)
        for ratio, level, damping in partials:
            if ratio < ceiling:
                partial = level * np.sin(ratio * phase)
                if damping:
                    partial *= np.exp(-time * damping)
                output += partial
        return output

    def _drum(self, voice: _Voice, age):
        np = self.np
        drum, duration, fundamental = _DRUMS[voice.pitch]
        time = age / self.rate
        noise = _noise(age, voice.seed, np)
        high_noise = (noise - _noise(age - 1, voice.seed, np)) * 0.5
        if drum in ("kick", "tom"):
            fall = 27 if drum == "kick" else 15
            sweep = fundamental * (2 if drum == "kick" else 0.8)
            phase = 2 * np.pi * (fundamental * time + (sweep / fall) * (-np.expm1(-fall * time)))
            output = 0.92 * np.sin(phase) * np.exp(-time * (10 if drum == "kick" else 12))
            output += high_noise * 0.13 * np.exp(-time * 140)
        elif drum == "snare":
            output = high_noise * 0.84 * np.exp(-time * 17)
            output += 0.32 * np.sin(2 * np.pi * fundamental * time) * np.exp(-time * 29)
        elif drum == "clap":
            output = high_noise * sum(
                weight * np.exp(-95 * np.maximum(0, time - offset)) * (time >= offset)
                for offset, weight in ((0, 0.4), (0.011, 0.43), (0.022, 0.5), (0.035, 0.7))
            )
        else:
            output = high_noise * 0.85 * np.exp(-time * (6 / duration))
            for frequency in (2_823, 3_913, 5_317, 7_177):
                if frequency < 0.48 * self.rate:
                    output += 0.045 * np.sin(2 * np.pi * frequency * time) * np.exp(-time * (7 / duration))
        # Fade the final few milliseconds without a discontinuity at the one-shot boundary.
        if self.attack:
            output *= np.minimum(1, age / self.attack)
        end = (voice.end - voice.start) / self.rate
        return output * np.clip((end - time) / 0.008, 0, 1)

    def _voice_indices(self, start: int, stop: int, cutoff: int | None) -> range:
        first = bisect_right(self._prefix_ends, start)
        last = bisect_left(self._starts, min(stop, cutoff) if cutoff is not None else stop)
        return range(first, last)

    def _render(self, start_frame: int, frame_count: int, note_cutoff: int | None = None):
        start_frame = _int(start_frame, "start_frame", 0, _MAX_TIMELINE_FRAME)
        frame_count = _int(frame_count, "frame_count", 0, _MAX_TIMELINE_FRAME - start_frame)
        _check_budget(frame_count, self.rate, self.channels)
        np = self.np
        output = np.zeros((frame_count, self.channels), dtype=np.float32)
        stop = start_frame + frame_count
        for index in self._voice_indices(start_frame, stop, note_cutoff):
            voice = self._voices[index]
            left, right = max(start_frame, voice.start), min(stop, voice.end)
            for block_start in range(left, right, _BLOCK_FRAMES):
                block_end = min(right, block_start + _BLOCK_FRAMES)
                frames = np.arange(block_start, block_end, dtype=np.int64)
                age = frames - voice.start
                if self.preset == "drums":
                    signal = self._drum(voice, age)
                else:
                    signal = self._oscillator(voice, frames, age) * self._envelope(age, voice.off - voice.start)
                signal *= 0.28 * (voice.velocity / 127) ** 1.35 * self._volume[voice.channel].at(frames)
                selected = output[block_start - start_frame:block_end - start_frame]
                if self.channels == 1:
                    selected[:, 0] += signal
                else:
                    angle = (self._pan[voice.channel].at(frames) + 1) * (np.pi / 4)
                    selected[:, 0] += signal * np.cos(angle)
                    selected[:, 1] += signal * np.sin(angle)
        return output

    def render(self, start_frame: int, frame_count: int):
        """Render float32 [frames, project.channels] without mutable voice state."""
        return self._render(start_frame, frame_count)


def scan_instruments(project: dict, args: dict, settings: Settings, progress) -> dict:
    _, sf = _pcm_dependencies()
    instruments = [
        {"backend": "builtin", "preset": preset, "kind": "algorithmic_synthesis",
         "attack_seconds": envelope[0], "decay_seconds": envelope[1], "sustain": envelope[2],
         "release_seconds": envelope[3]}
        for preset, envelope in _PRESETS.items()
    ]
    query = str(args.get("query", "")).strip().casefold()
    if query:
        instruments = [instrument for instrument in instruments if query in instrument["preset"].casefold()]
    progress(1, "内置乐器和本地插件登记已读取")
    return {
        "instruments": instruments, "plugin_registry": plugin_registry(settings),
        "drum_note_map": {str(note): definition[0] for note, definition in _DRUMS.items()},
        "midi_controls": {"cc": [7, 10, 64], "pitchwheel_semitones": _BEND_SEMITONES,
                          "pan_stereo_only": True, "drums_ignore_pitchwheel_and_sustain": True},
        "wav_backend": sf.__name__,
    }


def _temporary_path(settings: Settings, asset_id: str) -> Path:
    root = settings.data_root.resolve()
    workspace = os.environ.get("PIPO_STUDIO_JOB_DIR")
    relative = Path(workspace).relative_to(root) if workspace else Path("tmp")
    path = settings.resolve(str(relative), must_exist=False)
    path.mkdir(parents=True, exist_ok=True)
    return path / f"{asset_id}-instrument.wav"


def render_instrument(project: dict, args: dict, settings: Settings, progress) -> dict:
    track_id = args.get("track_id")
    track = next((track for track in project["tracks"] if track["id"] == track_id), None)
    if track is None or track["kind"] != "midi":
        raise StudioError("instrument_track_required", "请选择有可编辑音符的 MIDI 轨。",
                          repair_actions=[{"action": "select_midi_track"}])
    renderer = InstrumentRenderer(track, project, settings)
    if not renderer.end_frame:
        raise StudioError("empty_renderable_notes", "该轨没有可由所选内置音色合成的音符。",
                          details={"warnings": renderer.warnings},
                          repair_actions=[{"action": "add_or_repair_editable_midi_notes"}])
    start_tick = _int(args.get("start_tick", 0), "start_tick", 0, (1 << 52) - 1)
    start = _frame(renderer.tempo, start_tick)
    explicit_end = args.get("end_tick")
    cutoff = None
    if explicit_end is None:
        end = renderer.end_frame
    else:
        explicit_end = _int(explicit_end, "end_tick", start_tick + 1, (1 << 52) - 1)
        cutoff = _frame(renderer.tempo, explicit_end)
        if cutoff <= start:
            _invalid("end_tick", "结束 tick 与开始 tick 落在同一采样帧，请扩大区间。")
        end = cutoff
    if "tail_seconds" in args:
        tail = _real(args["tail_seconds"], "tail_seconds", 0, 10)
        boundary = cutoff if cutoff is not None else renderer.nominal_end_frame
        end = boundary + round(tail * renderer.rate)
    frames = end - start
    if frames <= 0:
        _invalid("start_tick", "合成区间为空，请调整开始或结束位置。")
    _int(end, "end_frame", 1, _MAX_TIMELINE_FRAME)
    _check_budget(frames, renderer.rate, renderer.channels)
    if not renderer._voice_indices(start, end, cutoff):
        raise StudioError("no_notes_in_render_range", "所选范围没有可合成的音符或尾音。",
                          repair_actions=[{"action": "select_range_with_midi_notes"}])
    settings.require_space(frames * renderer.channels * 4 + 65_536)
    np, sf = _pcm_dependencies()
    asset_id = str(uuid4())
    relative = f"renders/{asset_id}.wav"
    destination = settings.resolve(relative, must_exist=False)
    destination.parent.mkdir(parents=True, exist_ok=True)
    temporary = _temporary_path(settings, asset_id)
    peak = 0.0
    progress(0.03, "准备内置乐器合成")
    try:
        with sf.SoundFile(temporary, mode="w", samplerate=renderer.rate, channels=renderer.channels,
                          format="WAV", subtype="FLOAT") as output:
            for frame in range(start, end, _BLOCK_FRAMES):
                count = min(end - frame, _BLOCK_FRAMES)
                block = renderer._render(frame, count, cutoff)
                peak = max(peak, float(np.max(np.abs(block))))
                output.write(block)
                progress(0.03 + 0.94 * (frame + count - start) / frames, "按块合成音轨")
        os.replace(temporary, destination)
    finally:
        temporary.unlink(missing_ok=True)
    stat = destination.stat()
    asset = {"id": asset_id, "path": relative, "sample_rate": renderer.rate, "channels": renderer.channels,
             "frames": frames, "metadata": {"file_identity": {"size": stat.st_size, "mtime_ns": stat.st_mtime_ns},
                                            "instrument": {"track_id": track_id, "preset": renderer.preset,
                                                           "kind": "algorithmic_synthesis", "dry": True,
                                                           "timeline_start_frame": start, "timeline_end_frame": end}}}
    progress(1, "音轨 WAV 已生成")
    return {"artifacts": [relative], "asset": asset, "track_id": track_id, "warnings": renderer.warnings,
            "measurements": {"sample_peak_linear": peak}, "range": {"start_frame": start, "end_frame": end},
            "proposed_operations": [{"type": "register_asset", "asset": asset}]}
