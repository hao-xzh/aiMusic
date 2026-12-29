"""Standard MIDI interchange preserving non-note messages and exact tempo ownership."""
from __future__ import annotations

from collections import defaultdict, deque
from copy import deepcopy
from fractions import Fraction
import math
import random
from uuid import uuid4

import mido
from mido.midifiles.meta import meta_charset

from .errors import StudioError
from .project import PPQ, _round_position
from .settings import Settings


def _int(args: dict, key: str, default: int, minimum: int, maximum: int) -> int:
    value = args.get(key, default)
    if type(value) is not int or not minimum <= value <= maximum:
        raise StudioError("invalid_midi_parameter", f"{key} 必须是 {minimum} 到 {maximum} 的整数。", details={"field": key})
    return value


def import_midi(project: dict, args: dict, settings: Settings, progress) -> dict:
    relative = args.get("path", "")
    if not isinstance(relative, str) or not relative.startswith("media/"):
        raise StudioError("invalid_midi_path", "MIDI 必须先上传到素材目录。")
    path = settings.resolve(relative)
    if path.stat().st_size > 2 * 1024**2:
        raise StudioError("midi_too_large", "单次导入 MIDI 限制为 2 MiB，请拆分工程。")
    encoding = args.get("text_encoding", "auto")
    if not isinstance(encoding, str) or encoding not in {"auto", "utf-8", "latin1"}:
        raise StudioError("invalid_midi_text_encoding", "MIDI 文本编码须为 auto、utf-8 或 latin1。")
    try:
        try:
            midi = mido.MidiFile(str(path), clip=False, charset="utf-8" if encoding == "auto" else encoding)
        except UnicodeDecodeError:
            if encoding != "auto":
                raise
            midi = mido.MidiFile(str(path), clip=False, charset="latin1")
    except (OSError, ValueError, EOFError, KeyError) as error:
        raise StudioError("invalid_midi_file", "无法解析 MIDI 文件，请检查格式和文件完整性。",
                          details={"exception_type": type(error).__name__}) from error
    if midi.type == 2 or midi.ticks_per_beat <= 0:
        raise StudioError("unsupported_midi_timing", "当前支持同步 type 0/1 和 PPQ 时间；异步 type 2 或 SMPTE 请先转换。")
    if sum(map(len, midi.tracks)) > 100000:
        raise StudioError("midi_event_budget_exceeded", "MIDI 超过 100000 个事件，请拆分后导入。")
    offset = _int(args, "start_tick", 0, 0, 10**9)
    adopt = args.get("adopt_tempo", not project["tracks"])
    if not isinstance(adopt, bool) or adopt and offset:
        raise StudioError("invalid_tempo_import", "adopt_tempo 必须是布尔值，采用源变速图时 start_tick 必须为 0。")
    ratio = Fraction(PPQ, midi.ticks_per_beat)
    warnings, tracks, tempo_events = [], [], []
    if encoding == "auto" and midi.charset == "latin1":
        warnings.append("MIDI 文本不是有效 UTF-8，已按 Latin-1 读取；请核对轨名与歌词。")
    for index, source in enumerate(midi.tracks):
        track = {"id": str(uuid4()), "name": source.name or f"MIDI {index + 1}", "kind": "midi",
                 "notes": [], "midi_events": [], "instrument": {"backend": "builtin", "preset": "sine"},
                 "metadata": {"source_midi": relative, "source_track": index, "source_ppq": midi.ticks_per_beat}}
        pending = defaultdict(deque)
        absolute = 0
        for order, message in enumerate(source):
            absolute += message.time
            tick = _round_position(absolute * ratio)
            with meta_charset(midi.charset):
                record = {"tick": tick + offset, "order": order, "is_meta": message.is_meta,
                          "type": message.type, "bytes": message.bytes()}
            if message.is_meta:
                record["text_encoding"] = midi.charset
            if message.type == "note_on" and message.velocity > 0:
                pending[(message.channel, message.note)].append((tick + offset, message, record))
            elif message.type == "note_off" or message.type == "note_on" and message.velocity == 0:
                key = (message.channel, message.note)
                if pending[key]:
                    start, onset, _ = pending[key].popleft()
                    track["notes"].append({"id": str(uuid4()), "pitch": onset.note, "start_tick": start,
                                           "length_ticks": max(1, tick + offset - start), "velocity": onset.velocity,
                                           "channel": onset.channel, "release_velocity": message.velocity,
                                           "off_type": message.type})
                else:
                    track["midi_events"].append(record)
                    warnings.append(f"轨道 {index + 1} 的孤立 note-off 已作为原始事件保留。")
            else:
                track["midi_events"].append(record)
                if message.type in {"set_tempo", "time_signature"}:
                    tempo_events.append((tick, index, order, message))
        for starts in pending.values():
            for _, _, record in starts:
                track["midi_events"].append(record)
                warnings.append(f"轨道 {index + 1} 存在无 note-off 的音符，保留原始事件供修正。")
        track["midi_events"].sort(key=lambda event: (event["tick"], event["order"]))
        tracks.append(track)
        progress((index + 1) / max(1, len(midi.tracks)), "读取 MIDI 轨道及原始事件")
    points = {0: {"tick": 0, "bpm": 120, "numerator": 4, "denominator": 4}}
    current = dict(points[0])
    for tick, _, _, message in sorted(tempo_events, key=lambda item: item[:3]):
        current = dict(current, tick=tick)
        if message.type == "set_tempo":
            if message.tempo <= 0:
                raise StudioError("invalid_midi_tempo", "源 MIDI 包含非正 tempo，无法建立时间映射。")
            current["bpm"] = 60000000 / message.tempo
        else:
            current.update(numerator=message.numerator, denominator=message.denominator,
                           clocks_per_click=message.clocks_per_click,
                           notated_32nd_notes_per_beat=message.notated_32nd_notes_per_beat)
        points[tick] = current
    tempo_map = [points[tick] for tick in sorted(points)]
    operations = [{"type": "add_track", "track": track} for track in tracks]
    if adopt:
        operations.insert(0, {"type": "set_tempo_map", "tempo_map": tempo_map})
    else:
        warnings.append("音符按拍位置导入并使用现有工程 tempo map；源 tempo map 单独保留。")
    metadata = deepcopy(project["metadata"])
    metadata.setdefault("midi_sources", []).append({"path": relative, "type": midi.type,
                                                    "ppq": midi.ticks_per_beat, "tempo_map": tempo_map,
                                                    "text_encoding": midi.charset})
    operations.append({"type": "set_project_metadata", "metadata": metadata})
    return {"proposed_operations": operations, "artifacts": [relative], "track_count": len(tracks),
            "note_count": sum(len(track["notes"]) for track in tracks), "adopted_tempo": adopt,
            "warnings": list(dict.fromkeys(warnings))[:30], "source_tempo_map": tempo_map}


def midi_file(project: dict, track_ids: list[str] | None = None) -> mido.MidiFile:
    midi = mido.MidiFile(type=1, ticks_per_beat=PPQ, charset="utf-8")
    conductor = mido.MidiTrack()
    midi.tracks.append(conductor)
    previous = 0
    for point in project["tempo_map"]:
        conductor.append(mido.MetaMessage("set_tempo", tempo=round(60000000 / point["bpm"]), time=point["tick"] - previous))
        conductor.append(mido.MetaMessage("time_signature", numerator=point["numerator"], denominator=point["denominator"],
                                          clocks_per_click=point.get("clocks_per_click", 24),
                                          notated_32nd_notes_per_beat=point.get("notated_32nd_notes_per_beat", 8)))
        previous = point["tick"]
    for track in project["tracks"]:
        if track_ids is not None and track["id"] not in track_ids:
            continue
        if track["kind"] != "midi" and not track["notes"] and not track["midi_events"]:
            continue
        output = mido.MidiTrack([mido.MetaMessage("track_name", name=track["name"])])
        events = []
        for note in track["notes"]:
            events.append((note["start_tick"], 2, mido.Message("note_on", channel=note["channel"], note=note["pitch"], velocity=note["velocity"])))
            events.append((note["start_tick"] + note["length_ticks"], 0,
                           mido.Message(note.get("off_type", "note_off"), channel=note["channel"], note=note["pitch"],
                                        velocity=note.get("release_velocity", 0))))
        for event in track["midi_events"]:
            if event.get("type") in {"set_tempo", "time_signature", "track_name", "end_of_track"}:
                continue  # These values now belong to the canonical project, not the imported snapshot.
            try:
                if "bytes" in event:
                    if event.get("is_meta"):
                        encoding = event.get("text_encoding", "latin1")
                        if not isinstance(encoding, str) or encoding not in {"utf-8", "latin1"}:
                            raise ValueError("unsupported MIDI text encoding")
                        with meta_charset(encoding):
                            message = mido.MetaMessage.from_bytes(event["bytes"])
                    else:
                        message = mido.Message.from_bytes(event["bytes"])
                else:
                    message = mido.Message.from_dict(event["message"])
                tick = event["tick"]
                if type(tick) is not int or tick < 0:
                    raise ValueError("tick must be non-negative integer")
                events.append((tick, 1, message))
            except (ValueError, KeyError, TypeError, IndexError) as error:
                raise StudioError("invalid_midi_event", "某个原始 MIDI 事件无法导出；未静默丢弃。",
                                  details={"track_id": track["id"], "event": event, "exception_type": type(error).__name__}) from error
        last = 0
        for tick, _, message in sorted(events, key=lambda item: item[:2]):
            output.append(message.copy(time=tick - last))
            last = tick
        midi.tracks.append(output)
    return midi


def export_midi(project: dict, args: dict, settings: Settings, progress) -> dict:
    ids = args.get("track_ids")
    if ids is not None and (not isinstance(ids, list) or any(item not in {t["id"] for t in project["tracks"]} for item in ids)):
        raise StudioError("invalid_track_selection", "MIDI 导出包含不存在的轨道。")
    relative = f"renders/{uuid4()}.mid"
    midi_file(project, ids).save(str(settings.resolve(relative, must_exist=False)))
    progress(1, "MIDI 已写入")
    return {"artifacts": [relative], "path": relative,
            "warnings": ["tempo、拍号与轨道名采用当前工程值；原导入事件仍保存在工程中。"]}


def edit_midi(project: dict, args: dict, settings: Settings, progress) -> dict:
    track = next((track for track in project["tracks"] if track["id"] == args.get("track_id")), None)
    if track is None or track["kind"] != "midi":
        raise StudioError("midi_track_not_found", "请选择当前工程的 MIDI 音轨。")
    if track.get("metadata", {}).get("locked"):
        raise StudioError("track_locked", "此音轨已锁定，请先明确解除锁定。")
    mode = args.get("mode")
    if mode == "append_events":
        incoming = args.get("events")
        if not isinstance(incoming, list) or len(incoming) > 10000:
            raise StudioError("invalid_midi_events", "events 必须为最多 10000 项的数组。")
        events = deepcopy(track["midi_events"])
        for event in incoming:
            if not isinstance(event, dict) or type(event.get("tick")) is not int or event["tick"] < 0:
                raise StudioError("invalid_midi_event", "MIDI 事件需要非负整数 tick 和 message 对象。")
            try:
                message = mido.Message.from_dict(event["message"])
                if message.type not in {"control_change", "pitchwheel", "aftertouch", "polytouch", "program_change"}:
                    raise ValueError("unsupported editable event")
            except (KeyError, TypeError, ValueError) as error:
                raise StudioError("invalid_midi_event", "可追加 CC、滑音、触后或 program change，请核对范围。") from error
            events.append({"tick": event["tick"], "type": message.type, "is_meta": False, "bytes": message.bytes()})
        return {"proposed_operations": [{"type": "set_track_midi_events", "track_id": track["id"], "midi_events": events}],
                "added_events": len(incoming)}
    selected = args.get("note_ids")
    if selected is not None and (not isinstance(selected, list) or not all(isinstance(item, str) for item in selected)):
        raise StudioError("invalid_note_selection", "note_ids 必须为音符 ID 数组。")
    start = _int(args, "start_tick", 0, 0, 10**9)
    end = _int(args, "end_tick", 10**9, start + 1, 10**10)
    notes = [note for note in track["notes"] if start <= note["start_tick"] < end and (selected is None or note["id"] in selected)]
    if not notes:
        raise StudioError("no_notes_selected", "选定区间没有可编辑音符。", repair_actions=[{"action": "read_project_and_select_notes"}])
    if selected and set(selected) - {note["id"] for note in notes}:
        raise StudioError("note_selection_mismatch", "部分音符不在所选音轨或区间。")
    transpose = _int(args, "semitones", 0, -48, 48)
    grid = _int(args, "grid_ticks", 240, 1, PPQ * 16)
    swing = args.get("swing", 0.0)
    if type(swing) not in (int, float) or not math.isfinite(swing) or not 0 <= swing <= 0.75:
        raise StudioError("invalid_swing", "swing 必须在 0 到 0.75 之间。")
    timing = _int(args, "timing_ticks", 12, 0, PPQ)
    velocity = _int(args, "velocity_range", 8, 0, 60)
    seed = _int(args, "seed", 0, 0, 2**32 - 1)
    randomizer = random.Random(seed)
    root = _int(args, "root_pitch_class", 0, 0, 11)
    scales = {"major": [0, 2, 4, 5, 7, 9, 11], "minor": [0, 2, 3, 5, 7, 8, 10],
              "dorian": [0, 2, 3, 5, 7, 9, 10], "pentatonic": [0, 2, 4, 7, 9]}
    scale = args.get("scale", "major")
    if mode == "scale" and scale not in scales:
        raise StudioError("invalid_scale", "音阶支持 major/minor/dorian/pentatonic。")
    operations = []
    for note in sorted(notes, key=lambda note: (note["start_tick"], note["pitch"], note["id"])):
        changes = {}
        if mode == "transpose":
            pitch = note["pitch"] + transpose
            if not 0 <= pitch <= 127:
                raise StudioError("note_out_of_range", "移调会超出 MIDI 音域；整批未修改。", details={"note_id": note["id"], "pitch": pitch})
            changes["pitch"] = pitch
        elif mode == "scale":
            allowed = {(root + interval) % 12 for interval in scales[scale]}
            changes["pitch"] = min((pitch for pitch in range(128) if pitch % 12 in allowed), key=lambda pitch: (abs(pitch - note["pitch"]), pitch))
        elif mode == "quantize":
            step = _round_position(Fraction(note["start_tick"], grid))
            changes["start_tick"] = step * grid + (round(swing * grid) if step % 2 else 0)
            if args.get("quantize_duration", False):
                changes["length_ticks"] = max(1, _round_position(Fraction(note["length_ticks"], grid)) * grid)
        elif mode == "humanize":
            changes["start_tick"] = max(0, note["start_tick"] + randomizer.randint(-timing, timing))
            changes["velocity"] = min(127, max(1, note["velocity"] + randomizer.randint(-velocity, velocity)))
        elif mode == "delete":
            operations.append({"type": "remove_note", "track_id": track["id"], "note_id": note["id"]})
            continue
        else:
            raise StudioError("unknown_midi_edit", "mode 支持 transpose/scale/quantize/humanize/delete/append_events。")
        operations.append({"type": "update_note", "track_id": track["id"], "note_id": note["id"], "changes": changes})
    progress(1, "MIDI 编辑已准备")
    return {"proposed_operations": operations, "affected_notes": len(notes), "seed": seed if mode == "humanize" else None,
            "preserved_unedited_events": len(track["midi_events"])}
