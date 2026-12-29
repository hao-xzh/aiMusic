"""Deterministic, editable MIDI composition within an explicit project range."""

from __future__ import annotations

from bisect import bisect_left, bisect_right
from dataclasses import dataclass
from itertools import product
import random
import re
from uuid import UUID, uuid5

from .errors import StudioError


_ROLES = {
    "drums": ("鼓组", "drums", 9), "bass": ("贝斯", "bass", 1),
    "chords": ("和弦", "piano", 2), "melody": ("旋律", "pluck", 0),
}
_DEFAULT_RANGES = {"bass": (28, 52), "chords": (48, 76), "melody": (60, 84)}
_STYLES = {
    "intro": (0.32, "前奏"), "verse": (0.52, "主歌"), "pre_chorus": (0.72, "预副歌"),
    "chorus": (0.92, "副歌"), "bridge": (0.55, "桥段"), "interlude": (0.43, "间奏"),
    "break": (0.25, "休止段"), "outro": (0.35, "尾奏"),
}
_DEFAULT_FORM = (("intro", 4), ("verse", 8), ("pre_chorus", 4), ("chorus", 8), ("verse", 8),
                 ("chorus", 8), ("bridge", 4), ("interlude", 4), ("chorus", 8), ("outro", 4))
_SCALES = {"major": (0, 2, 4, 5, 7, 9, 11), "minor": (0, 2, 3, 5, 7, 8, 10)}
_PITCH_NAMES = ("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
_CHORDS = {"": (0, 4, 7), "m": (0, 3, 7), "dim": (0, 3, 6), "aug": (0, 4, 8),
           "sus2": (0, 2, 7), "sus4": (0, 5, 7), "7": (0, 4, 7, 10),
           "maj7": (0, 4, 7, 11), "m7": (0, 3, 7, 10), "m7b5": (0, 3, 6, 10)}
_MAX_BARS = 128
_MAX_TICK = 10**9
_MAX_NOTES = 16_000


def _error(code: str, message: str, action: str = "correct_composition_parameters", **details):
    raise StudioError(code, message, details=details, repair_actions=[{"action": action}])


def _integer(value, field: str, low: int, high: int) -> int:
    if type(value) is not int or not low <= value <= high:
        _error("invalid_composition_parameter", f"{field} 必须是 {low} 到 {high} 的整数。", field=field)
    return value


def _number(value, field: str, low: float, high: float) -> float:
    if type(value) not in (int, float) or not low <= value <= high:
        _error("invalid_composition_parameter", f"{field} 必须是 {low} 到 {high} 的有限数值。", field=field)
    return float(value)


def _boolean(value, field: str) -> bool:
    if type(value) is not bool:
        _error("invalid_composition_parameter", f"{field} 必须是布尔值。", field=field)
    return value


def _text(value, field: str, maximum: int = 100) -> str:
    if not isinstance(value, str) or not value.strip() or len(value) > maximum:
        _error("invalid_composition_parameter", f"{field} 必须为 1 到 {maximum} 个字符。", field=field)
    try:
        value.encode("utf-8")
    except UnicodeEncodeError:
        _error("invalid_composition_parameter", f"{field} 不是有效 Unicode 文本。", field=field)
    return value


def _locked(item: dict) -> bool:
    metadata = item.get("metadata")
    return bool(item.get("locked") or (isinstance(metadata, dict) and metadata.get("locked")))


def _pitch_class(name: str, accidental: str) -> int:
    return (_PITCH_NAMES.index(name.upper()) + {"": 0, "#": 1, "b": -1}[accidental.lower()]) % 12


def _key(value) -> tuple[int, str]:
    value = _text(value, "key")
    match = re.fullmatch(r"([A-G])([#b]?)\s+(major|minor)", value.strip(), re.IGNORECASE)
    if match is None:
        _error("invalid_composition_key", "key 格式为 C major、F# minor 或其他大小调。")
    return _pitch_class(match[1], match[2]), match[3].lower()


@dataclass(frozen=True)
class _Chord:
    root: int
    intervals: tuple[int, ...]

    @property
    def classes(self) -> tuple[int, ...]:
        return tuple((self.root + interval) % 12 for interval in self.intervals)

    @property
    def label(self) -> str:
        suffix = next(suffix for suffix, intervals in _CHORDS.items() if intervals == self.intervals)
        return f"{_PITCH_NAMES[self.root]}{suffix}"


def _degree_chord(root: int, mode: str, degree: int) -> _Chord:
    scale = _SCALES[mode]
    index = degree - 1
    degrees = [scale[(index + offset) % 7] + 12 * ((index + offset) // 7) for offset in (0, 2, 4)]
    return _Chord((root + degrees[0]) % 12, tuple(value - degrees[0] for value in degrees))


def _progression(value, root: int, mode: str) -> list[_Chord]:
    if not isinstance(value, list) or not 1 <= len(value) <= 32:
        _error("invalid_chord_progression", "和弦进行需要 1 到 32 项音级或和弦名。")
    result = []
    for item in value:
        if type(item) is int and 1 <= item <= 7:
            result.append(_degree_chord(root, mode, item))
            continue
        match = re.fullmatch(r"([A-Ga-g])([#b]?)(maj7|m7b5|m7|dim|aug|sus2|sus4|m|7)?", item) if isinstance(item, str) else None
        if match is None:
            _error("invalid_chord_progression", "和弦支持 1 到 7 音级与 C、Am、G7、Fmaj7 等符号。")
        result.append(_Chord(_pitch_class(match[1], match[2]), _CHORDS[match[3] or ""]))
    return result


@dataclass(frozen=True)
class _Bar:
    start: int
    end: int
    beat: int
    numerator: int
    denominator: int


class _Meter:
    def __init__(self, project: dict):
        self.ppq = project["ppq"]
        self.starts = []
        self.signatures = []
        for point in project["tempo_map"]:
            signature = point["numerator"], point["denominator"]
            if not self.signatures or signature != self.signatures[-1]:
                self.starts.append(point["tick"])
                self.signatures.append(signature)

    def bar(self, start: int) -> _Bar:
        index = bisect_right(self.starts, start) - 1
        origin = self.starts[index]
        numerator, denominator = self.signatures[index]
        beat, remainder = divmod(self.ppq * 4, denominator)
        if remainder or beat < 4 or numerator > 24:
            _error("unsupported_composition_meter", "该拍号超出编排拍号或整数 tick 网格范围。",
                   numerator=numerator, denominator=denominator, start_tick=start)
        length = numerator * beat
        if (start - origin) % length:
            _error("composition_start_not_bar_aligned", "编排开始位置需要对齐当前拍号的小节线。",
                   start_tick=start, meter_start_tick=origin, ticks_per_bar=length)
        end = start + length
        if index + 1 < len(self.starts) and self.starts[index + 1] < end:
            _error("meter_change_inside_bar", "所选范围含非小节线拍号切换，请先校正拍号或从切换点开始。",
                   start_tick=start, meter_change_tick=self.starts[index + 1])
        if end > _MAX_TICK:
            _error("composition_timeline_budget", "编排终点超出工程工具的 tick 范围。")
        return _Bar(start, end, beat, numerator, denominator)

    def bars(self, start: int, count: int | None = None, end: int | None = None) -> list[_Bar]:
        bars = []
        while (count is None or len(bars) < count) and (end is None or start < end):
            if len(bars) >= _MAX_BARS:
                _error("composition_bar_budget", f"一次最多生成 {_MAX_BARS} 小节。")
            bar = self.bar(start)
            if end is not None and bar.end > end:
                _error("composition_end_not_bar_aligned", "目标段落结束位置需要对齐小节线。", end_tick=end)
            bars.append(bar)
            start = bar.end
        if not bars or (end is not None and bars[-1].end != end) or (count is not None and len(bars) != count):
            _error("composition_range_mismatch", "指定小节数与现有段落范围不一致。")
        return bars


@dataclass
class _Section:
    marker: dict
    bars: list[_Bar]
    progression: list[_Chord] | None
    fill: bool
    break_last_beat: bool
    energy_start: float
    energy_end: float


def _section(marker: dict, bars: list[_Bar], definition: dict, root: int, mode: str) -> _Section:
    kind = definition.get("kind", marker.get("kind", "verse"))
    if not isinstance(kind, str) or kind not in _STYLES:
        _error("invalid_section_kind", "段落 kind 必须来自前奏、主歌、预副歌、副歌、桥段、间奏、休止段和尾奏的标准类型。")
    base_energy, default_name = _STYLES[kind]
    name = _text(definition.get("name", marker.get("name", default_name)), "section.name")
    energy = _number(definition.get("energy", marker.get("energy", base_energy)), "section.energy", 0, 1)
    end_energy = _number(definition.get("energy_end", marker.get("energy_end", energy)), "section.energy_end", 0, 1)
    fill = _boolean(definition.get("fill", marker.get("fill", kind in ("chorus", "pre_chorus", "bridge"))), "section.fill")
    breaks = _boolean(definition.get("break_last_beat", marker.get("break_last_beat", kind == "break")), "section.break_last_beat")
    progression = definition.get("progression", marker.get("progression"))
    chords = None if progression is None else _progression(progression, root, mode)
    marker = {**marker, "name": name, "kind": kind, "start_tick": bars[0].start,
              "length_ticks": bars[-1].end - bars[0].start, "bars": len(bars), "energy": energy,
              "energy_end": end_energy, "fill": fill, "break_last_beat": breaks}
    if progression is not None:
        marker["progression"] = progression
    return _Section(marker, bars, chords, fill, breaks, energy, end_energy)


def _target_section(project: dict, value) -> tuple[int, dict]:
    section_id = _text(value, "section_id", 300)
    matches = [(index, section) for index, section in enumerate(project["sections"]) if section.get("id") == section_id]
    if len(matches) != 1:
        _error("section_not_found", "没有找到唯一的目标段落。", "read_project_sections", section_id=section_id)
    index, section = matches[0]
    if _locked(section):
        _error("section_locked", "目标段落已锁定。", "select_unlocked_section", section_id=section_id)
    if "length_ticks" not in section:
        _error("section_has_no_range", "目标标记没有可编排的段落长度。", "select_section_with_length")
    return index, section


def _overlaps(section: dict, start: int, end: int) -> bool:
    section_start = section["start_tick"]
    return section_start < end and section_start + section.get("length_ticks", 1) > start


def _selected_bounds(args: dict, marker: dict) -> tuple[int, int]:
    if "start_tick" in args:
        _error("composition_scope_conflict", "section_id 与 start_tick 不能同时指定。")
    start = marker["start_tick"]
    return start, start + marker["length_ticks"]


def _section_definition(value) -> dict:
    if not isinstance(value, dict) or set(value) - {
        "kind", "name", "bars", "repeat", "energy", "energy_end", "progression", "fill", "break_last_beat",
    }:
        _error("invalid_section_definition", "段落定义只能包含类型、名称、小节数、重复、能量、和弦、fill 和 break 参数。")
    return value


def _plan(project: dict, args: dict, root: int, mode: str, arrange: bool) -> tuple[list[_Section], list[dict] | None]:
    meter = _Meter(project)
    current = project["sections"]
    if "section_id" in args:
        index, marker = _target_section(project, args["section_id"])
        start, end = _selected_bounds(args, marker)
        definitions = args.get("sections", [{}]) if arrange else [{}]
        if not isinstance(definitions, list) or len(definitions) != 1:
            _error("composition_scope_conflict", "局部修改现有段落时只能提交一个段落定义。")
        definition = _section_definition(definitions[0])
        if _integer(definition.get("repeat", 1), "section.repeat", 1, 8) != 1:
            _error("composition_scope_conflict", "局部修改不能重复现有段落。")
        if "bars" in definition and "bars" in args:
            _error("composition_scope_conflict", "现有段落的小节数只能指定一次。")
        count = definition.get("bars", args.get("bars"))
        if count is not None:
            count = _integer(count, "bars", 1, _MAX_BARS)
        planned = _section(marker, meter.bars(start, count=count, end=end), definition, root, mode)
        for position, other in enumerate(current):
            if position != index and _locked(other) and _overlaps(other, start, end):
                _error("section_locked", "目标范围与另一个锁定段落重叠。", "select_unlocked_section")
        markers = [planned.marker if position == index else other for position, other in enumerate(current)]
        return [planned], markers if arrange and planned.marker != marker else None

    start = _integer(args.get("start_tick", 0), "start_tick", 0, _MAX_TICK)
    if not arrange:
        count = _integer(args.get("bars", 4), "bars", 1, _MAX_BARS)
        bars = meter.bars(start, count=count)
        for marker in current:
            if _locked(marker) and _overlaps(marker, start, bars[-1].end):
                _error("section_locked", "目标范围包含锁定段落。", "select_unlocked_section")
        definition = {key: args[key] for key in ("kind", "energy", "energy_end", "fill", "break_last_beat") if key in args}
        return [_section({}, bars, definition, root, mode)], None

    if current and "start_tick" not in args:
        _error("arrangement_scope_required", "工程已有段落，请指定 section_id 或新段落的 start_tick。")
    definitions = args.get("sections", [{"kind": kind, "bars": bars} for kind, bars in _DEFAULT_FORM])
    if not isinstance(definitions, list) or not 1 <= len(definitions) <= 32:
        _error("invalid_section_definition", "sections 必须为 1 到 32 项的段落数组。")
    cursor, used, planned = start, 0, []
    for value in definitions:
        definition = _section_definition(value)
        count = _integer(definition.get("bars"), "section.bars", 1, _MAX_BARS)
        repeat = _integer(definition.get("repeat", 1), "section.repeat", 1, 8)
        if used + count * repeat > _MAX_BARS or len(planned) + repeat > 32:
            _error("composition_bar_budget", "展开重复后最多支持 128 小节、32 个段落。")
        used += count * repeat
        for _ in range(repeat):
            bars = meter.bars(cursor, count=count)
            marker = {"id": str(uuid5(UUID(project["id"]), f"composition-section:{cursor}"))}
            if any(item.get("id") == marker["id"] for item in current):
                _error("composition_section_id_conflict", "现有段落已使用此编排位置标识。", "select_existing_section")
            planned.append(_section(marker, bars, definition, root, mode))
            cursor = bars[-1].end
    if any(_overlaps(marker, start, cursor) for marker in current):
        _error("arrangement_section_overlap", "新编排与现有段落重叠，请指定一个现有段落或选择空白范围。",
               "select_existing_section_or_empty_range")
    additions = [section.marker for section in planned]
    insert_at = next((index for index, marker in enumerate(current) if marker["start_tick"] > start), len(current))
    return planned, [*current[:insert_at], *additions, *current[insert_at:]]


class _NoteIndex:
    def __init__(self, track: dict):
        if len(track["notes"]) > 100_000:
            _error("composition_reference_budget", "参考轨的音符数超出编排预算。", "select_shorter_reference_track")
        self.notes = sorted(track["notes"], key=lambda note: note["start_tick"])
        self.starts = [note["start_tick"] for note in self.notes]
        self.ends = [note["start_tick"] + note["length_ticks"] for note in self.notes]
        self.prefix_ends = []
        maximum = 0
        for end in self.ends:
            maximum = max(maximum, end)
            self.prefix_ends.append(maximum)

    def range(self, start: int, end: int) -> list[dict]:
        left = bisect_right(self.prefix_ends, start)
        right = bisect_left(self.starts, end)
        return [self.notes[index] for index in range(left, right) if self.ends[index] > start]


def _references(project: dict, args: dict) -> tuple[dict[str, _NoteIndex], dict[str, str]]:
    ids = args.get("reference_tracks", {})
    if not isinstance(ids, dict) or set(ids) - {"melody", "chords", "drums"}:
        _error("invalid_composition_reference", "reference_tracks 仅支持 melody、chords 和 drums 的参考轨 ID。")
    tracks = {track["id"]: track for track in project["tracks"]}
    references = {}
    for role, track_id in ids.items():
        track = tracks.get(_text(track_id, f"reference_tracks.{role}", 300))
        if track is None or track["kind"] != "midi" or not track["notes"]:
            _error("invalid_composition_reference", "参考轨必须为含有可编辑音符的 MIDI 轨。",
                   role=role, track_id=track_id)
        references[role] = _NoteIndex(track)
    return references, ids


def _parts(args: dict, references: dict) -> list[str]:
    parts = args.get("parts", [role for role in _ROLES if role not in references])
    if not isinstance(parts, list) or not 1 <= len(parts) <= 4 or any(
        not isinstance(role, str) or role not in _ROLES for role in parts
    ) or len(set(parts)) != len(parts):
        _error("invalid_composition_parts", "parts 需要 drums、bass、chords、melody 中互不重复的角色。")
    if set(parts) & set(references):
        _error("composition_reference_role_conflict", "同一角色不能既声明为保留参考轨又请求重新生成。")
    return [role for role in _ROLES if role in parts]


def _targets(project: dict, args: dict, parts: list[str], references: dict, seed: int, start: int, end: int):
    ids = args.get("track_ids", {})
    if not isinstance(ids, dict) or set(ids) - set(parts):
        _error("invalid_composition_targets", "track_ids 只能指定本次生成角色对应的现有音轨。")
    tracks = {track["id"]: track for track in project["tracks"]}
    target_ids, existing = {}, {}
    replace = _boolean(args.get("replace_existing", False), "replace_existing")
    for role in parts:
        if role not in ids:
            generated = str(uuid5(UUID(project["id"]), f"composition-track:{role}:{seed}:{start}:{end}"))
            if generated in tracks:
                _error("composition_track_already_exists", "此编排已存在，请显式指定目标轨。",
                       "select_existing_composition_track", role=role, track_id=generated)
            target_ids[role] = generated
            continue
        track_id = _text(ids[role], f"track_ids.{role}", 300)
        track = tracks.get(track_id)
        if track is None or track["kind"] != "midi":
            _error("invalid_composition_target", "目标轨必须是现有 MIDI 轨。", role=role, track_id=track_id)
        if _locked(track) or track_id in references.values():
            _error("track_locked", "锁定轨或参考轨不能作为编排目标。", "select_unlocked_target_track", track_id=track_id)
        if track_id in target_ids.values():
            _error("invalid_composition_targets", "独立声部不能共用同一目标轨。", track_id=track_id)
        preset = track.get("instrument", {}).get("preset")
        backend = track.get("instrument", {}).get("backend", "builtin")
        if backend == "builtin" and (preset == "drums") != (role == "drums"):
            _error("composition_instrument_mismatch", "鼓组与旋律声部需要各自兼容的目标轨音色。",
                   "select_target_with_matching_instrument", track_id=track_id, role=role)
        old = _NoteIndex(track).range(start, end)
        if old and not replace:
            _error("composition_target_occupied", "目标区间已含音符。需要明确 replace_existing 才能替换区间内音符。",
                   "select_empty_range_or_explicitly_replace", track_id=track_id)
        if any(_locked(note) or note["start_tick"] < start or note["start_tick"] + note["length_ticks"] > end for note in old):
            _error("composition_protected_note", "目标范围内有锁定音符或跨越范围边界的手工音符。",
                   "select_range_without_protected_notes", track_id=track_id)
        target_ids[role] = track_id
        existing[role] = old
    return target_ids, existing


def _ranges(args: dict) -> dict[str, tuple[int, int]]:
    values = args.get("ranges", {})
    if not isinstance(values, dict) or set(values) - set(_DEFAULT_RANGES):
        _error("invalid_composition_pitch_range", "ranges 只允许 bass、chords、melody 三类音域。")
    ranges = dict(_DEFAULT_RANGES)
    for role, interval in values.items():
        if not isinstance(interval, list) or len(interval) != 2:
            _error("invalid_composition_pitch_range", "音域必须为 [min_pitch,max_pitch]。", role=role)
        low = _integer(interval[0], f"ranges.{role}.min", 0, 127)
        high = _integer(interval[1], f"ranges.{role}.max", low, 127)
        ranges[role] = low, high
    return ranges


def _recognized_chord(notes: list[dict], key_root: int) -> _Chord | None:
    pitches = sorted({note["pitch"] for note in notes})
    classes = {pitch % 12 for pitch in pitches}
    if len(classes) not in (3, 4):
        return None
    matches = [_Chord(root, intervals) for root in sorted(classes) for intervals in _CHORDS.values()
               if len(intervals) == len(classes) and {(root + step) % 12 for step in intervals} == classes]
    if not matches:
        return None
    return min(matches, key=lambda chord: (chord.root != pitches[0] % 12, chord.root != key_root, chord.root))


def _harmony(bar: _Bar, reference, lead, previous: _Chord | None, default: _Chord,
             root: int, mode: str, adapt: bool) -> list[_Chord]:
    if reference is not None:
        result = []
        for start in range(bar.start, bar.end, bar.beat):
            at_beat = reference.range(start, start + 1)
            during_beat = reference.range(start, start + bar.beat)
            chord = _recognized_chord(at_beat, root) or _recognized_chord(during_beat, root)
            if chord is None and len({note["pitch"] % 12 for note in at_beat}) < 3 and not during_beat:
                chord = previous
            if chord is None:
                _error("unrecognized_reference_chord", "参考和弦轨该拍无法识别为受支持的三和弦或七和弦。",
                       "correct_reference_chord_or_supply_progression", start_tick=start)
            previous = chord
            result.append(chord)
        return result
    if lead is not None and adapt:
        notes = lead.range(bar.start, bar.end)
        if notes:
            weights = [0] * 12
            for note in notes:
                left = max(bar.start, note["start_tick"])
                right = min(bar.end, note["start_tick"] + note["length_ticks"])
                weights[note["pitch"] % 12] += (right - left) * (2 if (left - bar.start) % bar.beat == 0 else 1)
            candidates = [_degree_chord(root, mode, degree) for degree in range(1, 8)]
            default = max(candidates, key=lambda chord: (sum(weights[pitch] for pitch in chord.classes), chord == default))
    return [default] * bar.numerator


def _nearest(classes, low: int, high: int, target: float) -> int | None:
    options = [pitch for pitch in range(low, high + 1) if pitch % 12 in classes]
    return min(options, key=lambda pitch: (abs(pitch - target), pitch)) if options else None


def _voice(chord: _Chord, bounds: tuple[int, int], previous, cache: dict) -> tuple[int, ...]:
    key = (chord, bounds)
    if key not in cache:
        low, high = bounds
        choices = [[pitch for pitch in range(low, high + 1) if pitch % 12 == pitch_class]
                   for pitch_class in chord.classes]
        voicings = [tuple(sorted(pitches)) for pitches in product(*choices) if max(pitches) - min(pitches) <= 24]
        if not voicings:
            _error("composition_voicing_out_of_range", "和弦在指定音域内没有可用排列。",
                   "widen_chord_range", chord=chord.label, range=list(bounds))
        cache[key] = voicings
    center = sum(bounds) / 2

    def cost(pitches):
        span = pitches[-1] - pitches[0]
        mean = sum(pitches) / len(pitches)
        if not previous:
            return abs(mean - center) + span * 0.12
        # Match inner voices in order and match extra seventh voices to the nearest prior pitch.
        movement = sum(min(abs(pitch - old) for old in previous) for pitch in pitches)
        movement += sum(min(abs(old - pitch) for pitch in pitches) for old in previous)
        return movement + abs(mean - center) * 0.12 + span * 0.08

    return min(cache[key], key=cost)


class _Notes:
    def __init__(self, swing: float, humanize: int):
        self.swing = swing
        self.humanize = humanize
        self.items = {role: [] for role in _ROLES}

    def emit(self, role: str, pitch: int, bar: _Bar, content_end: int, beat: int, step: int,
             length: int, velocity: int, rng: random.Random, groove: bool = True):
        if beat >= bar.numerator:
            return
        tick = bar.start + beat * bar.beat + step * bar.beat // 4
        if tick >= content_end:
            return
        if groove:
            jitter = min(self.humanize, bar.beat // 12)
            if step % 2:
                tick += round(self.swing * bar.beat / 8)
            tick += rng.randint(-jitter, jitter)
            tick = max(bar.start, min(content_end - 1, tick))
            velocity += rng.randint(-4, 4)
        self.items[role].append({"pitch": pitch, "start_tick": tick,
                                 "length_ticks": max(1, min(length, content_end - tick)),
                                 "velocity": max(1, min(127, velocity)), "channel": _ROLES[role][2]})


def _drum_bar(notes: _Notes, bar: _Bar, end: int, energy: float, fill: bool, rng: random.Random):
    compound = bar.denominator >= 8 and bar.numerator >= 6 and bar.numerator % 3 == 0
    pulse = 3 if compound else 2
    strength = round(30 * energy)
    if bar.numerator == 1:
        snares = set()
    elif compound:
        snares = set(range(3, bar.numerator, 6))
    else:
        snares = set(range(1, bar.numerator, 2))
    for beat in range(bar.numerator):
        if beat == 0 or beat % pulse == 0 and energy >= 0.5:
            notes.emit("drums", 36, bar, end, beat, 0, bar.beat // 4, 70 + strength, rng)
        if beat in snares and energy >= 0.28:
            notes.emit("drums", 38, bar, end, beat, 0, bar.beat // 4, 64 + strength, rng)
            if energy >= 0.83 and beat + 1 < bar.numerator:
                notes.emit("drums", 39, bar, end, beat, 0, bar.beat // 5, 52 + strength, rng)
        steps = (0, 2) if energy >= 0.48 else (0,)
        if energy >= 0.85 and beat % 2 == 0:
            steps = (0, 1, 2, 3)
        for step in steps:
            open_hat = energy >= 0.72 and step == 2 and beat == bar.numerator - 1 and not fill
            notes.emit("drums", 46 if open_hat else 42, bar, end, beat, step, bar.beat // 6,
                       35 + strength + (8 if step == 0 else 0), rng)
    if fill:
        beat = max(0, (end - bar.start - 1) // bar.beat)
        for step, pitch in enumerate((45, 47, 50, 38)):
            notes.emit("drums", pitch, bar, end, beat, step, bar.beat // 5, 53 + strength + step * 3, rng)


def _generate(sections: list[_Section], args: dict, parts: list[str], references: dict,
              root: int, mode: str, seed: int, progress) -> tuple[dict, list[dict]]:
    ranges = _ranges(args)
    swing = _number(args.get("swing", 0.18), "swing", 0, 1)
    humanize = _integer(args.get("humanize_ticks", 8), "humanize_ticks", 0, 120)
    explicit = "progression" in args
    standard = [1, 5, 6, 4] if mode == "major" else [1, 6, 3, 7]
    progression = _progression(args.get("progression", standard), root, mode)
    if "chords" in references and (explicit or any(section.progression is not None for section in sections)):
        _error("composition_harmony_conflict", "参考和弦轨与显式和弦进行不能同时指定。")
    scale = tuple((root + pitch) % 12 for pitch in _SCALES[mode])
    notes = _Notes(swing, humanize)
    voicings = {}
    chord_map = []
    prior_voicing = prior_chord = None
    prior_bass, prior_lead = sum(ranges["bass"]) // 2, sum(ranges["melody"]) // 2
    used = 0
    total = sum(len(section.bars) for section in sections)
    for section in sections:
        kind = section.marker["kind"]
        motif_rng = random.Random(f"{seed}:motif:{kind}")
        motif = [motif_rng.choice((-3, -2, 0, 2, 3, 5)) for _ in range(8)]
        chords = section.progression or progression
        for index, bar in enumerate(section.bars):
            energy = section.energy_start + (section.energy_end - section.energy_start) * index / max(1, len(section.bars) - 1)
            last = index == len(section.bars) - 1
            end = bar.end - (bar.beat if last and section.break_last_beat else 0)
            groove = {role: random.Random(f"{seed}:{kind}:{bar.start}:{role}") for role in parts}
            beat_chords = _harmony(bar, references.get("chords"), references.get("melody"), prior_chord,
                                   chords[index % len(chords)], root, mode, not explicit and section.progression is None)
            prior_chord = beat_chords[-1]
            for beat, chord in enumerate(beat_chords):
                if beat == 0 or chord != beat_chords[beat - 1]:
                    chord_map.append({"start_tick": bar.start + beat * bar.beat, "chord": chord.label})
            if end > bar.start:
                if "drums" in parts:
                    _drum_bar(notes, bar, end, energy, last and section.fill, groove["drums"])
                if "chords" in parts:
                    prior_voicing = _voice(beat_chords[0], ranges["chords"], prior_voicing, voicings)
                    offsets = (0, bar.numerator // 2) if energy >= 0.7 and bar.numerator >= 4 else (0,)
                    for position, offset in enumerate(offsets):
                        next_offset = offsets[position + 1] if position + 1 < len(offsets) else bar.numerator
                        length = max(1, round((next_offset - offset) * bar.beat * (0.82 if energy >= 0.7 else 0.96)))
                        for pitch in prior_voicing:
                            notes.emit("chords", pitch, bar, end, offset, 0, length, round(45 + 35 * energy),
                                       groove["chords"], False)
                if "bass" in parts:
                    for beat, chord in enumerate(beat_chords):
                        change = beat > 0 and chord != beat_chords[beat - 1]
                        if beat != 0 and not change and not (energy >= 0.4 and (beat % 2 == 0 or energy >= 0.8)):
                            continue
                        anchor = chord.root if not beat or change else chord.classes[-1]
                        pitch = _nearest((anchor,), *ranges["bass"], prior_bass)
                        if pitch is None:
                            _error("composition_bass_out_of_range", "贝斯音域无法容纳所需和弦音。",
                                   "widen_bass_range", chord=chord.label)
                        prior_bass = pitch
                        length = round(bar.beat * (0.80 if energy >= 0.7 else 0.95))
                        notes.emit("bass", pitch, bar, end, beat, 0, length, round(56 + 35 * energy), groove["bass"])
                if "melody" in parts:
                    for beat, chord in enumerate(beat_chords):
                        if beat and energy < 0.5 and beat % 2:
                            continue
                        steps = (0, 2) if energy >= 0.72 and beat % 2 == 0 and not last else (0,)
                        for step in steps:
                            answering = index % 2
                            motion = motif[(beat + step + index * 2) % len(motif)] * (-1 if answering else 1)
                            goal = prior_lead + motion
                            # Accented entries and cadences use chord tones; weak notes use the key and current chord.
                            allowed = chord.classes if step == 0 and (beat == 0 or last) else tuple(set(scale + chord.classes))
                            pitch = _nearest(allowed, *ranges["melody"], goal)
                            if pitch is None:
                                _error("composition_melody_out_of_range", "旋律音域无法容纳该处音阶或和弦音。",
                                       "widen_melody_range", chord=chord.label)
                            prior_lead = pitch
                            length = round(bar.beat * (0.4 if len(steps) > 1 else 0.72))
                            notes.emit("melody", pitch, bar, end, beat, step, length, round(50 + 34 * energy),
                                       groove["melody"])
            used += 1
            progress(0.08 + 0.82 * used / total, "生成可编辑 MIDI 声部")
    if sum(len(items) for items in notes.items.values()) > _MAX_NOTES:
        _error("composition_note_budget", "生成音符数量超过单批预算，请缩小范围或减少声部。",
               "select_shorter_composition_range", maximum_notes=_MAX_NOTES)
    for role in ("bass", "melody"):
        items = sorted(notes.items[role], key=lambda item: item["start_tick"])
        deduplicated = []
        for item in items:
            if deduplicated and item["start_tick"] == deduplicated[-1]["start_tick"]:
                continue
            if deduplicated:
                last = deduplicated[-1]
                last["length_ticks"] = min(last["length_ticks"], item["start_tick"] - last["start_tick"])
            deduplicated.append(item)
        notes.items[role] = deduplicated
    return notes.items, chord_map


def _operations(project: dict, parts: list[str], target_ids: dict, existing: dict, notes: dict, seed: int, start: int):
    namespace = UUID(project["id"])
    operations, summary = [], []
    for role in parts:
        track_id = target_ids[role]
        name, preset, _ = _ROLES[role]
        items = sorted(notes[role], key=lambda note: (note["start_tick"], note["pitch"]))
        if not items:
            _error("composition_part_empty", "指定声部在该范围没有生成音符。", "change_section_or_part", role=role)
        for index, note in enumerate(items):
            note["id"] = str(uuid5(namespace, f"composition-note:{track_id}:{seed}:{start}:{index}"))
        if role in existing:
            operations.extend({"type": "remove_note", "track_id": track_id, "note_id": note["id"]} for note in existing[role])
            operations.extend({"type": "add_note", "track_id": track_id, "note": note} for note in items)
        else:
            operations.append({"type": "add_track", "track": {
                "id": track_id, "name": name, "kind": "midi", "notes": items,
                "instrument": {"backend": "builtin", "preset": preset, "seed": seed},
                "metadata": {"composition_role": role, "composition_seed": seed},
            }})
        summary.append({"part": role, "track_id": track_id, "note_count": len(items), "created": role not in existing})
    return operations, summary


def _compose(project: dict, args: dict, progress, arrange: bool) -> dict:
    seed = _integer(args.get("seed", 0), "seed", 0, (1 << 53) - 1)
    root, mode = _key(args.get("key", "C major"))
    sections, markers = _plan(project, args, root, mode, arrange)
    start, end = sections[0].bars[0].start, sections[-1].bars[-1].end
    references, reference_ids = _references(project, args)
    parts = _parts(args, references)
    target_ids, existing = _targets(project, args, parts, reference_ids, seed, start, end)
    progress(0.08, "已校验编排范围、参考轨和锁定内容")
    notes, harmony = _generate(sections, args, parts, references, root, mode, seed, progress)
    operations, summaries = _operations(project, parts, target_ids, existing, notes, seed, start)
    if markers is not None:
        operations.insert(0, {"type": "set_sections", "sections": markers})
    source_tracks = {**reference_ids, **target_ids}
    duck = None
    if "drums" in source_tracks and "bass" in source_tracks:
        drums = references["drums"].range(start, end) if "drums" in references else notes["drums"]
        kicks = sorted({note["start_tick"] for note in drums if note["pitch"] in (35, 36) and start <= note["start_tick"] < end})
        if kicks:
            duck = {"trigger_track_id": source_tracks["drums"], "target_track_id": source_tracks["bass"],
                    "trigger_ticks": kicks, "suggested_depth_db": 3, "suggested_release_ms": 95}
    progress(1, "编排已生成，等待应用工程操作")
    return {
        "seed": seed, "key": f"{_PITCH_NAMES[root]} {mode}", "range": {"start_tick": start, "end_tick": end},
        "sections": [section.marker for section in sections], "parts": summaries, "reference_tracks": reference_ids,
        "harmony": harmony, "bass_duck": duck, "proposed_operations": operations,
    }


def compose_parts(project: dict, args: dict, settings, progress) -> dict:
    """Generate parts for a fixed bar range or an existing section without changing section markers."""
    if "sections" in args:
        _error("composition_scope_conflict", "compose_parts 不创建段落，请使用 arrange_sections。")
    return _compose(project, args, progress, arrange=False)


def arrange_sections(project: dict, args: dict, settings, progress) -> dict:
    """Generate a song form or regenerate a single explicit existing section."""
    if "bars" in args and "section_id" not in args:
        _error("composition_scope_conflict", "新编排的小节数请在 sections 各项中指定。")
    return _compose(project, args, progress, arrange=True)
