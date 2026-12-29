"""Range-addressable sample playback for MIDI tracks."""
from __future__ import annotations

from dataclasses import dataclass
import math

from .errors import StudioError
from .media import _pcm_dependencies, read_audio
from .project import TempoMap
from .settings import Settings

_MAX_SOURCE_BYTES = 128 * 1024**2
_MAX_POLYPHONY = 128
_MAX_SECONDS = 600
_MAX_NOTES = 100_000


def _invalid(field: str, message: str):
    raise StudioError("invalid_sampler_argument", message, details={"field": field},
                      repair_actions=[{"action": "correct_sampler_mapping"}])


def _integer(value, field: str, low: int, high: int | None = None) -> int:
    if type(value) is not int or value < low or (high is not None and value > high):
        _invalid(field, f"{field} 必须是有效整数。")
    return value


def _number(value, field: str, low: float, high: float) -> float:
    if type(value) not in (int, float) or not math.isfinite(value) or not low <= value <= high:
        _invalid(field, f"{field} 必须是 {low} 至 {high} 的有限数值。")
    return float(value)


@dataclass(frozen=True)
class _Voice:
    start: int
    off: int
    stop: int
    pitch: int
    choke_at: int | None
    mapping: dict
    velocity: int


class SamplerRenderer:
    """Render mapped sample slices at absolute project frames."""

    def __init__(self, track: dict, project: dict, settings: Settings):
        self.np, _ = _pcm_dependencies()
        self.rate = _integer(project["sample_rate"], "sample_rate", 8_000, 384_000)
        self.channels = _integer(project["channels"], "channels", 1, 32)
        self.tempo = TempoMap(project)
        self.warnings: list[dict] = []
        inst = track.get("instrument", {})
        if inst.get("backend") != "sampler":
            _invalid("instrument.backend", "音轨乐器必须使用 sampler 后端。")
        self.attack = round(_number(inst.get("attack_seconds", 0), "attack_seconds", 0, 5) * self.rate)
        self.release = round(_number(inst.get("release_seconds", 0.02), "release_seconds", 0, 10) * self.rate)
        mappings = inst.get("mappings")
        if not isinstance(mappings, list) or not mappings:
            _invalid("instrument.mappings", "至少需要一个采样映射。")
        self._samples = {}
        self._mapping_by_note = {}
        total_bytes = 0
        for index, raw in enumerate(mappings):
            p = f"instrument.mappings[{index}]"
            if not isinstance(raw, dict):
                _invalid(p, "映射必须是对象。")
            note = _integer(raw.get("note"), f"{p}.note", 0, 127)
            asset_id = raw.get("asset_id")
            if not isinstance(asset_id, str) or not asset_id:
                _invalid(f"{p}.asset_id", "必须指定工程素材 ID。")
            start = _integer(raw.get("source_start_frame"), f"{p}.source_start_frame", 0)
            count = _integer(raw.get("source_frame_count"), f"{p}.source_frame_count", 1)
            root = _integer(raw.get("root_note"), f"{p}.root_note", 0, 127)
            mode = raw.get("mode")
            if mode not in ("one_shot", "gate", "loop"):
                _invalid(f"{p}.mode", "mode 必须为 one_shot、gate 或 loop。")
            gain = _number(raw.get("gain_db", 0), f"{p}.gain_db", -120, 24)
            choke = raw.get("choke_group", "")
            if not isinstance(choke, str):
                _invalid(f"{p}.choke_group", "choke_group 必须是字符串。")
            key = (asset_id, start, count)
            if key not in self._samples:
                asset = next((item for item in project["assets"] if item["id"] == asset_id), None)
                if asset is None or start + count > asset.get("frames", 0):
                    _invalid(f"{p}.source_frame_count", "采样切片必须位于工程素材范围内。")
                channels = _integer(asset.get("channels"), f"{p}.asset_channels", 1, 32)
                if total_bytes + count * channels * 4 > _MAX_SOURCE_BYTES:
                    raise StudioError("sampler_source_budget", "采样器源缓存超过 128 MiB。",
                                      details={"maximum_source_bytes": _MAX_SOURCE_BYTES})
                pcm, source_rate = read_audio(asset_id, project, settings, start, count,
                                              max_frames=max(1, _MAX_SOURCE_BYTES // (channels * 4)))
                total_bytes += pcm.nbytes
                if total_bytes > _MAX_SOURCE_BYTES:
                    raise StudioError("sampler_source_budget", "采样器源缓存超过 128 MiB。",
                                      details={"maximum_source_bytes": _MAX_SOURCE_BYTES})
                self._samples[key] = (pcm, source_rate)
            mapping = {"key": key, "root_note": root, "mode": mode, "gain": 10 ** (gain / 20),
                       "choke_group": choke}
            if note in self._mapping_by_note:
                _invalid(f"{p}.note", "每个 MIDI 音高只能配置一个采样映射。")
            self._mapping_by_note[note] = mapping
        if len(track.get("notes", [])) > _MAX_NOTES:
            raise StudioError("sampler_event_budget", "该轨音符数量超过采样器预算。")
        self._voices = []
        selected = []
        for note in track.get("notes", []):
            start = self.tempo.tick_to_frame(note["start_tick"])
            off = self.tempo.tick_to_frame(note["start_tick"] + note["length_ticks"])
            mapping = self._mapping_by_note.get(note["pitch"])
            if mapping is not None:
                selected.append((start, off, mapping, note["velocity"], note["pitch"]))
        active = []
        for start, off, mapping, velocity, pitch in sorted(selected, key=lambda item: item[0]):
            active = [end for end in active if end > start]
            if len(active) >= _MAX_POLYPHONY:
                raise StudioError("sampler_polyphony_budget", "同一时刻采样器复音超过 128。")
            active.append(off + self.release)
            self._voices.append(_Voice(start, off, off, pitch, None, mapping, velocity))
        # A later note in the same non-empty choke group releases the previous voice.
        for index, voice in enumerate(self._voices):
            group = voice.mapping["choke_group"]
            stop = voice.off
            choke_at = None
            if group:
                later = next((other.start for other in self._voices[index + 1:]
                              if other.mapping["choke_group"] == group), None)
                if later is not None:
                    stop = min(stop, later)
                    choke_at = later
            self._voices[index] = _Voice(voice.start, voice.off, stop, voice.pitch, choke_at,
                                         voice.mapping, voice.velocity)
        self.end_frame = max((self._voice_end(v) for v in self._voices), default=0)
        if self.end_frame > self.rate * _MAX_SECONDS:
            raise StudioError("sampler_render_budget", "采样器渲染超过 600 秒。",
                              details={"maximum_seconds": _MAX_SECONDS})
        if any(event.get("type") == "control_change" and isinstance(event.get("bytes"), list)
               and len(event["bytes"]) == 3 and event["bytes"][1] == 64 for event in track.get("midi_events", [])):
            self.warnings.append({"code": "unsupported_cc64", "message": "采样器未实现 CC64 延音踏板，事件不影响渲染。"})

    def _voice_end(self, voice: _Voice) -> int:
        pcm, source_rate = self._samples[voice.mapping["key"]]
        ratio = source_rate / self.rate * 2 ** ((voice.pitch - voice.mapping["root_note"]) / 12)
        duration = math.ceil(len(pcm) / ratio)
        if voice.mapping["mode"] == "one_shot":
            return min(voice.start + duration, voice.choke_at + self.release
                       if voice.choke_at is not None else voice.start + duration)
        return max(voice.start, voice.stop) + self.release

    def render(self, start_frame: int, frame_count: int):
        np = self.np
        start_frame = _integer(start_frame, "start_frame", 0)
        frame_count = _integer(frame_count, "frame_count", 0)
        if frame_count > self.rate * _MAX_SECONDS or frame_count * self.channels * 4 > 512 * 1024**2:
            raise StudioError("sampler_render_budget", "本次采样器输出超过时长或 PCM 预算。")
        out = np.zeros((frame_count, self.channels), dtype=np.float32)
        stop_frame = start_frame + frame_count
        for note in self._voices:
            if note.start >= stop_frame or self._voice_end(note) <= start_frame:
                continue
            pcm, source_rate = self._samples[note.mapping["key"]]
            local_start = max(start_frame, note.start)
            local_end = min(stop_frame, self._voice_end(note))
            frames = np.arange(local_start, local_end, dtype=np.int64)
            elapsed = frames - note.start
            ratio = source_rate / self.rate * 2 ** ((note.pitch - note.mapping["root_note"]) / 12)
            positions = elapsed * ratio
            length = len(pcm)
            if note.mapping["mode"] == "loop":
                positions = np.mod(positions, length)
            valid = positions < length
            if note.mapping["mode"] != "one_shot":
                release_start = note.stop
            else:
                release_start = note.choke_at
            i0 = np.minimum(positions.astype(np.int64), length - 1)
            i1 = np.minimum(i0 + 1, length - 1)
            frac = (positions - i0)[:, None]
            audio = pcm[i0] * (1 - frac) + pcm[i1] * frac
            if self.attack:
                audio *= np.minimum(1.0, elapsed[:, None] / self.attack)
            if self.release and release_start is not None:
                rel = frames - release_start
                fade = np.where(rel >= 0, np.maximum(0.0, 1.0 - rel / self.release), 1.0)
                audio *= fade[:, None]
            audio *= (note.velocity / 127.0) * note.mapping["gain"]
            audio[~valid] = 0
            if self.channels == audio.shape[1]:
                shaped = audio
            elif self.channels == 1:
                shaped = audio.mean(axis=1, keepdims=True)
            elif audio.shape[1] == 1:
                shaped = np.repeat(audio, self.channels, axis=1)
            else:
                raise StudioError("unsupported_sampler_downmix", "多声道采样须先明确下混为单/双声道，不能隐式重排声道。")
            out[local_start - start_frame:local_end - start_frame] += shaped.astype(np.float32)
        return out


def map_sampler(project: dict, args: dict, settings: Settings, progress):
    """Propose a track instrument replacement from explicit, project-local slices."""
    track_id = args.get("track_id")
    track = next((item for item in project["tracks"] if item["id"] == track_id), None)
    if track is None:
        raise StudioError("track_not_found", "当前工程中没有指定 MIDI 音轨。", details={"track_id": track_id})
    if track.get("kind") != "midi":
        _invalid("track_id", "采样器映射只能应用于 MIDI 音轨。")
    if track.get("locked"):
        raise StudioError("track_locked", "所选音轨已锁定。", details={"track_id": track_id})
    mappings = args.get("mappings")
    if not isinstance(mappings, list) or not mappings:
        _invalid("mappings", "必须提供采样切片映射。")
    # Constructing the renderer validates mapping shape, asset ranges and cache limits.
    proposed = {"backend": "sampler", "mappings": mappings,
                "attack_seconds": args.get("attack_seconds", 0),
                "release_seconds": args.get("release_seconds", 0.02)}
    probe = dict(track, instrument=proposed)
    renderer = SamplerRenderer(probe, project, settings)
    progress(1.0, "验证采样器映射")
    return {"proposed_operations": [{"type": "set_track_instrument", "track_id": track_id,
                                     "instrument": proposed}],
            "mapping_count": len(mappings), "warnings": renderer.warnings}
