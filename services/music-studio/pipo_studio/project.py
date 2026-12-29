"""JSON project model, non-destructive edits, and musical time conversion."""

from bisect import bisect_right
from collections import deque
from decimal import Decimal, localcontext
from fractions import Fraction
import json
import math
from pathlib import PurePosixPath, PureWindowsPath
from uuid import UUID, uuid4


SCHEMA_VERSION = 1
PPQ = 960
DEFAULT_TEMPO = {"tick": 0, "bpm": 120, "numerator": 4, "denominator": 4}


class ProjectError(ValueError):
    def __init__(self, code: str, message: str, **details):
        super().__init__(message)
        self.code = code
        self.message = message
        self.details = details

    def to_dict(self) -> dict:
        return {"code": self.code, "message": self.message, **self.details}


def _invalid(path: str, requirement: str):
    raise ProjectError("invalid_project", f"{path} {requirement}", field=path)


def _json_copy(value, path: str):
    if isinstance(value, dict) and all(isinstance(key, str) for key in value):
        return {key: _json_copy(item, f"{path}.{key}") for key, item in value.items()}
    if isinstance(value, list):
        return [_json_copy(item, f"{path}[{index}]") for index, item in enumerate(value)]
    if value is None or isinstance(value, (str, bool, int)):
        return value
    if isinstance(value, float) and math.isfinite(value):
        return value
    _invalid(path, "must contain finite JSON values and string object keys")


def _object(value, path: str) -> dict:
    if not isinstance(value, dict):
        _invalid(path, "must be an object")
    return value


def _array(value, path: str) -> list:
    if not isinstance(value, list):
        _invalid(path, "must be an array")
    return value


def _objects(value, path: str) -> list[dict]:
    return [_object(item, f"{path}[{index}]") for index, item in enumerate(_array(value, path))]


def _string(value, path: str) -> str:
    if not isinstance(value, str) or not value.strip():
        _invalid(path, "must be a non-empty string")
    try:
        value.encode("utf-8")
    except UnicodeEncodeError:
        _invalid(path, "must be valid Unicode text")
    return value


def _integer(value, path: str, minimum: int, maximum: int | None = None) -> int:
    if type(value) is not int or value < minimum or (maximum is not None and value > maximum):
        bounds = f"between {minimum} and {maximum}" if maximum is not None else f"at least {minimum}"
        _invalid(path, f"must be an integer {bounds}")
    return value


def _number(value, path: str, minimum=None, maximum=None):
    if type(value) not in (float, int) or (type(value) is float and not math.isfinite(value)):
        _invalid(path, "must be a finite number")
    if (minimum is not None and value < minimum) or (maximum is not None and value > maximum):
        _invalid(path, "is outside the allowed range")
    return value


def _boolean(value, path: str) -> bool:
    if type(value) is not bool:
        _invalid(path, "must be a boolean")
    return value


def _project_id(value) -> str:
    try:
        return str(UUID(_string(value, "project.id")))
    except ValueError as exc:
        raise ProjectError("invalid_project", "project.id must be a UUID", field="project.id") from exc


def _tempo_points(value) -> list[dict]:
    points = _objects(value, "tempo_map")
    if not points or points[0].get("tick") != 0:
        _invalid("tempo_map", "must start at tick 0")
    previous = -1
    for index, point in enumerate(points):
        path = f"tempo_map[{index}]"
        previous = _integer(point.get("tick"), f"{path}.tick", previous + 1)
        if _number(point.get("bpm"), f"{path}.bpm") <= 0:
            _invalid(f"{path}.bpm", "must be positive")
        _integer(point.setdefault("numerator", 4), f"{path}.numerator", 1)
        denominator = _integer(point.setdefault("denominator", 4), f"{path}.denominator", 1)
        if denominator & (denominator - 1):
            _invalid(f"{path}.denominator", "must be a power of two")
    return points


def _asset(asset: dict, path: str):
    name = _string(asset.get("path"), f"{path}.path")
    parts = PurePosixPath(name)
    if (
        parts.is_absolute()
        or PureWindowsPath(name).drive
        or "\\" in name
        or "\0" in name
        or any(part in ("", ".", "..") for part in name.split("/"))
    ):
        _invalid(f"{path}.path", "must be a relative POSIX path within the production data root")
    _integer(asset.get("sample_rate"), f"{path}.sample_rate", 1)
    _integer(asset.get("channels"), f"{path}.channels", 1)
    _integer(asset.get("frames"), f"{path}.frames", 0)
    _object(asset.setdefault("metadata", {}), f"{path}.metadata")


def _clip(clip: dict, path: str, assets: dict[str, dict]):
    asset_id = _string(clip.get("asset_id"), f"{path}.asset_id")
    if asset_id not in assets:
        _invalid(f"{path}.asset_id", f"references unknown asset {asset_id!r}")
    frames = assets[asset_id]["frames"]
    _integer(clip.setdefault("start_tick", 0), f"{path}.start_tick", 0)
    _integer(clip.get("length_ticks"), f"{path}.length_ticks", 1)
    start = _integer(clip.setdefault("source_start_frame", 0), f"{path}.source_start_frame", 0, frames)
    _integer(clip.setdefault("source_frame_count", frames - start), f"{path}.source_frame_count", 1, frames - start)
    if _number(clip.setdefault("playback_rate", 1.0), f"{path}.playback_rate") <= 0:
        _invalid(f"{path}.playback_rate", "must be positive")
    for field in ("pitch_semitones", "gain_db"):
        _number(clip.setdefault(field, 0.0), f"{path}.{field}")
    for field in ("fade_in_ms", "fade_out_ms"):
        _number(clip.setdefault(field, 0.0), f"{path}.{field}", 0)
    _boolean(clip.setdefault("reverse", False), f"{path}.reverse")


def _note(note: dict, path: str):
    _integer(note.get("pitch"), f"{path}.pitch", 0, 127)
    _integer(note.setdefault("start_tick", 0), f"{path}.start_tick", 0)
    _integer(note.get("length_ticks"), f"{path}.length_ticks", 1)
    _integer(note.setdefault("velocity", 100), f"{path}.velocity", 1, 127)
    _integer(note.setdefault("channel", 0), f"{path}.channel", 0, 15)


def _indexed(items, path: str) -> dict[str, dict]:
    result = {}
    for index, item in enumerate(_objects(items, path)):
        field = f"{path}[{index}].id"
        item_id = _string(item.get("id"), field)
        if item_id in result:
            _invalid(field, f"duplicates ID {item_id!r}")
        result[item_id] = item
    return result


def _track(track: dict, path: str, assets: dict[str, dict]):
    kind = _string(track.setdefault("kind", "audio"), f"{path}.kind")
    if kind not in ("audio", "midi", "bus"):
        _invalid(f"{path}.kind", "must be audio, midi, or bus")
    _string(track.setdefault("name", kind.capitalize()), f"{path}.name")
    for index, clip in enumerate(_indexed(track.setdefault("clips", []), f"{path}.clips").values()):
        _clip(clip, f"{path}.clips[{index}]", assets)
    for index, note in enumerate(_indexed(track.setdefault("notes", []), f"{path}.notes").values()):
        _note(note, f"{path}.notes[{index}]")
    for field in ("midi_events", "fx", "automation", "sends"):
        _objects(track.setdefault(field, []), f"{path}.{field}")
    _object(track.setdefault("instrument", {}), f"{path}.instrument")
    _number(track.setdefault("gain_db", 0.0), f"{path}.gain_db")
    _number(track.setdefault("pan", 0.0), f"{path}.pan", -1, 1)
    _boolean(track.setdefault("mute", False), f"{path}.mute")
    _boolean(track.setdefault("solo", False), f"{path}.solo")
    if "locked" in track:
        _boolean(track["locked"], f"{path}.locked")
    _string(track.setdefault("output", "master"), f"{path}.output")


def _validate_routing(tracks: dict[str, dict]):
    edges = {}
    incoming = dict.fromkeys(tracks, 0)
    for track_id, track in tracks.items():
        path = f"tracks[{track_id}]"
        if track_id == "master":
            _invalid(f"{path}.id", "'master' is a reserved output")
        targets = set()
        output = track["output"]
        if output != "master":
            if output not in tracks:
                _invalid(f"{path}.output", f"references unknown track {output!r}")
            targets.add(output)
        for index, send in enumerate(track["sends"]):
            send_path = f"{path}.sends[{index}]"
            target = _string(send.get("target_track_id"), f"{send_path}.target_track_id")
            if target not in tracks:
                _invalid(f"{send_path}.target_track_id", f"references unknown track {target!r}")
            _number(send.setdefault("gain_db", 0.0), f"{send_path}.gain_db")
            targets.add(target)
        edges[track_id] = targets
        for target in targets:
            incoming[target] += 1

    ready = deque(track_id for track_id, count in incoming.items() if count == 0)
    visited = 0
    while ready:
        track_id = ready.popleft()
        visited += 1
        for target in edges[track_id]:
            incoming[target] -= 1
            if incoming[target] == 0:
                ready.append(target)
    if visited != len(tracks):
        raise ProjectError("routing_cycle", "Track outputs and sends must form an acyclic graph")


def new_project(name: str, sample_rate: int = 48000, channels: int = 2, project_id: str | None = None) -> dict:
    return validate_project({
        "schema_version": SCHEMA_VERSION,
        "id": str(uuid4()) if project_id is None else project_id,
        "name": name,
        "revision": 0,
        "sample_rate": sample_rate,
        "channels": channels,
        "ppq": PPQ,
        "tempo_map": [DEFAULT_TEMPO],
        "tracks": [],
        "assets": [],
        "sections": [],
        "metadata": {},
    })


def validate_project(project: dict) -> dict:
    """Return a normalized independent copy of a schema-version-1 project."""
    result = _object(_json_copy(project, "project"), "project")
    _integer(result.get("schema_version"), "schema_version", SCHEMA_VERSION, SCHEMA_VERSION)
    result["id"] = _project_id(result.get("id"))
    _string(result.get("name"), "name")
    _integer(result.get("revision"), "revision", 0)
    _integer(result.get("sample_rate"), "sample_rate", 1)
    _integer(result.get("channels"), "channels", 1, 2)
    _integer(result.get("ppq"), "ppq", PPQ, PPQ)
    _tempo_points(result.get("tempo_map"))
    assets = _indexed(result.setdefault("assets", []), "assets")
    for index, asset in enumerate(assets.values()):
        _asset(asset, f"assets[{index}]")
    tracks = _indexed(result.setdefault("tracks", []), "tracks")
    for index, track in enumerate(tracks.values()):
        _track(track, f"tracks[{index}]", assets)
    _validate_routing(tracks)
    for index, section in enumerate(_objects(result.setdefault("sections", []), "sections")):
        path = f"sections[{index}]"
        _integer(section.get("start_tick"), f"{path}.start_tick", 0)
        if "length_ticks" in section:
            _integer(section["length_ticks"], f"{path}.length_ticks", 1)
    _object(result.setdefault("metadata", {}), "metadata")
    return result


def _find(items: list[dict], item_id, kind: str) -> dict:
    item_id = _string(item_id, f"{kind}_id")
    for item in items:
        if item.get("id") == item_id:
            return item
    raise ProjectError("entity_not_found", f"{kind} {item_id!r} was not found", entity=kind, id=item_id)


def _add(items: list[dict], value, kind: str):
    item = _object(value, kind)
    if "id" not in item:
        item["id"] = str(uuid4())
    item_id = _string(item["id"], f"{kind}.id")
    if any(existing.get("id") == item_id for existing in items):
        raise ProjectError("duplicate_id", f"{kind} {item_id!r} already exists", entity=kind, id=item_id)
    items.append(item)


def _update(item: dict, changes):
    changes = _object(changes, "changes")
    if "id" in changes:
        raise ProjectError("invalid_operation", "Entity IDs cannot be changed")
    item.update(changes)


_PROJECT_FIELDS = {"set_tempo_map": "tempo_map", "set_sections": "sections", "set_project_metadata": "metadata"}
_TRACK_FIELDS = {
    "set_track_instrument": "instrument",
    "set_track_fx": "fx",
    "set_track_automation": "automation",
    "set_track_midi_events": "midi_events",
}
_TRACK_OPERATIONS = {
    "update_track", "remove_track", "set_track_routing",
    "add_clip", "update_clip", "remove_clip", "add_note", "update_note", "remove_note",
    *_TRACK_FIELDS,
}


def _apply_one(project: dict, operation: dict):
    kind = operation.get("type")
    if not isinstance(kind, str):
        raise ProjectError("invalid_operation", "Operation type must be a string")
    tracks = project["tracks"]
    if kind == "add_track":
        track = _object(operation.get("track"), "track")
        for field in ("clips", "notes"):
            track.setdefault(field, [])
        _add(tracks, track, "track")
        return
    if kind == "register_asset":
        _add(project["assets"], operation.get("asset"), "asset")
        return
    if kind == "remove_asset":
        project["assets"].remove(_find(project["assets"], operation.get("asset_id"), "asset"))
        return
    if kind == "update_asset":
        changes = _object(operation.get("changes"), "changes")
        if not changes or set(changes) - {"metadata", "name"}:
            raise ProjectError("invalid_operation", "update_asset can change only name and metadata; import replacement audio as a new asset")
        _update(_find(project["assets"], operation.get("asset_id"), "asset"), changes)
        return
    if kind in _PROJECT_FIELDS:
        field = _PROJECT_FIELDS[kind]
        project[field] = operation.get(field)
        return
    if kind not in _TRACK_OPERATIONS:
        raise ProjectError("invalid_operation", f"Unknown operation type {kind!r}")

    track = _find(tracks, operation.get("track_id"), "track")
    if track.get("locked") and not (kind == "update_track" and operation.get("changes") == {"locked": False}):
        raise ProjectError("track_locked", "Unlock the track explicitly before changing it", track_id=track["id"])
    if kind == "update_track":
        _update(track, operation.get("changes"))
    elif kind == "remove_track":
        tracks.remove(track)
    elif kind in _TRACK_FIELDS:
        field = _TRACK_FIELDS[kind]
        track[field] = operation.get(field)
    elif kind == "set_track_routing":
        routing = {field: operation[field] for field in ("output", "sends") if field in operation}
        if not routing:
            raise ProjectError("invalid_operation", "set_track_routing requires output or sends")
        track.update(routing)
    else:
        action, entity = kind.split("_")
        items = _objects(track.get(f"{entity}s"), f"track.{entity}s")
        if action == "add":
            _add(items, operation.get(entity), entity)
        else:
            item = _find(items, operation.get(f"{entity}_id"), entity)
            if action == "update":
                _update(item, operation.get("changes"))
            else:
                items.remove(item)
        track[f"{entity}s"] = items


def apply_operations(project: dict, operations: list[dict]) -> dict:
    """Apply and validate one atomic batch, incrementing revision only on change."""
    original = validate_project(project)
    result = _json_copy(original, "project")
    for index, operation in enumerate(_objects(_json_copy(operations, "operations"), "operations")):
        try:
            _apply_one(result, operation)
        except ProjectError as exc:
            exc.details["operation_index"] = index
            raise
    result = validate_project(result)
    if json.dumps(result, sort_keys=True) != json.dumps(original, sort_keys=True):
        result["revision"] += 1
    return result


def _round_position(value: Fraction) -> int:
    quotient, remainder = divmod(value.numerator, value.denominator)
    return quotient + (2 * remainder >= value.denominator)


class TempoMap:
    """Accumulate exact rational time across tempo changes and round at the output."""

    def __init__(self, project_or_map: dict | list[dict], sample_rate: int | None = None, ppq: int | None = None):
        if isinstance(project_or_map, dict):
            source = project_or_map
            project_or_map = source.get("tempo_map")
            if sample_rate is None:
                sample_rate = source.get("sample_rate")
            if ppq is None:
                ppq = source.get("ppq")
        self.sample_rate = _integer(48000 if sample_rate is None else sample_rate, "sample_rate", 1)
        self.ppq = _integer(PPQ if ppq is None else ppq, "ppq", PPQ, PPQ)
        points = _tempo_points(_json_copy(project_or_map, "tempo_map"))
        self._ticks = [point["tick"] for point in points]
        self._seconds_per_tick = [Fraction(60, self.ppq) / Fraction(str(point["bpm"])) for point in points]
        self._seconds = [Fraction(0)]
        for index in range(1, len(points)):
            elapsed_ticks = self._ticks[index] - self._ticks[index - 1]
            self._seconds.append(self._seconds[-1] + elapsed_ticks * self._seconds_per_tick[index - 1])

    def _time_at_tick(self, tick: int) -> Fraction:
        tick = _integer(tick, "tick", 0)
        index = bisect_right(self._ticks, tick) - 1
        return self._seconds[index] + (tick - self._ticks[index]) * self._seconds_per_tick[index]

    def _tick_at_time(self, seconds: Fraction) -> int:
        index = bisect_right(self._seconds, seconds) - 1
        position = self._ticks[index] + (seconds - self._seconds[index]) / self._seconds_per_tick[index]
        return _round_position(position)

    def tick_to_seconds(self, tick: int) -> Decimal:
        value = self._time_at_tick(tick)
        with localcontext() as context:
            context.prec = 50
            return Decimal(value.numerator) / Decimal(value.denominator)

    def seconds_to_tick(self, seconds: Decimal | float | int) -> int:
        if isinstance(seconds, Decimal):
            if not seconds.is_finite() or seconds < 0:
                _invalid("seconds", "must be finite and non-negative")
        else:
            _number(seconds, "seconds", 0)
        return self._tick_at_time(Fraction(str(seconds)))

    def tick_to_frame(self, tick: int) -> int:
        return _round_position(self._time_at_tick(tick) * self.sample_rate)

    def frame_to_tick(self, frame: int) -> int:
        return self._tick_at_time(Fraction(_integer(frame, "frame", 0), self.sample_rate))
