"""Offline pitch/time transforms with explicit source-to-output frame mapping."""
from __future__ import annotations

import math
import os
from uuid import uuid4

import numpy as np
import soundfile as sf

from .errors import StudioError, unavailable
from .media import _asset, read_audio
from .settings import Settings


def _number(value, name: str, low: float, high: float) -> float:
    if type(value) not in (int, float) or not math.isfinite(value) or not low <= value <= high:
        raise StudioError("invalid_warp_parameter", f"{name} 必须在 {low} 到 {high} 之间。", details={"field": name})
    return float(value)


def stretch_array(samples: np.ndarray, sample_rate: int, speed: float = 1.0, pitch: float = 0.0,
                  preserve_formants: bool = True) -> np.ndarray:
    speed = _number(speed, "speed", 0.25, 4)
    pitch = _number(pitch, "pitch_semitones", -24, 24)
    if type(preserve_formants) is not bool:
        raise StudioError("invalid_warp_parameter", "preserve_formants 必须为布尔值。")
    if speed == 1 and pitch == 0:
        return samples.copy()
    try:
        from pedalboard import time_stretch
    except (ImportError, OSError) as error:
        raise unavailable("pedalboard", "此变速/移调处理需要 Pedalboard 的离线 time_stretch。", action="install_studio_plugins_extra") from error
    output = time_stretch(np.ascontiguousarray(samples.T), sample_rate, stretch_factor=speed,
                          pitch_shift_in_semitones=pitch, preserve_formants=preserve_formants, high_quality=True)
    output = np.asarray(output, dtype=np.float32)
    if output.ndim == 1:
        output = output[None, :]
    output = output.T.copy()
    expected = round(len(samples) / speed)
    if output.shape[1] != samples.shape[1] or not np.isfinite(output).all() or abs(len(output) - expected) > max(4, round(sample_rate * 0.002)):
        raise StudioError("warp_output_mismatch", "变速后端的输出格式或长度不符合时间映射。",
                          details={"expected_frames": expected, "actual_frames": len(output)},
                          repair_actions=[{"action": "reduce_warp_ratio_or_check_backend_version"}])
    return output


def _warp_markers(samples, rate: int, markers: list, pitch: float, formants: bool, progress):
    if not 2 <= len(markers) <= 64:
        raise StudioError("invalid_warp_markers", "warp_markers 需要 2 到 64 个首尾在内的映射点。")
    previous_source = previous_target = -1
    for marker in markers:
        if not isinstance(marker, dict):
            raise StudioError("invalid_warp_markers", "每个映射点需要 source_frame 和 target_frame。")
        source, target = marker.get("source_frame"), marker.get("target_frame")
        if type(source) is not int or type(target) is not int or source <= previous_source or target <= previous_target:
            raise StudioError("invalid_warp_markers", "源帧和目标帧必须为严格递增的非负整数。")
        previous_source, previous_target = source, target
    if markers[0] != {"source_frame": 0, "target_frame": 0} or markers[-1]["source_frame"] != len(samples):
        raise StudioError("invalid_warp_markers", "映射必须从 (0,0) 到完整所选源帧数；坐标相对所选范围。")
    length = markers[-1]["target_frame"]
    if length * samples.shape[1] * 8 + samples.nbytes > 256 * 1024**2:
        raise StudioError("warp_memory_budget", "局部变速的输出超过 256 MiB 内存预算，请拆分片段。")
    mixed = np.zeros((length, samples.shape[1]), dtype=np.float32)
    weights = np.zeros(length, dtype=np.float32)
    guard = max(32, round(rate * 0.01))
    for index, (left, right) in enumerate(zip(markers, markers[1:])):
        a, b, x, y = left["source_frame"], right["source_frame"], left["target_frame"], right["target_frame"]
        speed = _number((b - a) / (y - x), "segment_speed", 0.25, 4)
        source_start, source_end = max(0, a - guard), min(len(samples), b + guard)
        converted = stretch_array(samples[source_start:source_end], rate, speed, pitch, formants)
        pad_left = round((a - source_start) / speed)
        desired_start = x - pad_left
        destination_start = max(0, desired_start)
        destination_end = min(length, desired_start + len(converted))
        data = converted[destination_start - desired_start:destination_end - desired_start]
        positions = np.arange(destination_start, destination_end)
        weight = np.ones(len(data), dtype=np.float32)
        if index:
            ramp = max(1, round(guard / speed))
            weight *= np.clip((positions - (x - ramp)) / (2 * ramp), 0, 1)
        if index < len(markers) - 2:
            ramp = max(1, round(guard / speed))
            weight *= np.clip(((y + ramp) - positions) / (2 * ramp), 0, 1)
        mixed[destination_start:destination_end] += data * weight[:, None]
        weights[destination_start:destination_end] += weight
        progress((index + 1) / (len(markers) - 1) * 0.9, "处理局部变速映射")
    if np.any(weights <= 0):
        raise StudioError("warp_uncovered_frames", "后端未覆盖完整目标时间线，未发布音频。")
    mixed /= weights[:, None]
    return mixed


def stretch_pitch(project: dict, args: dict, settings: Settings, progress) -> dict:
    asset = _asset(args.get("asset_id"), project)
    if args.get("backend", "pedalboard") != "pedalboard":
        raise unavailable(str(args["backend"]), "当前工作站离线变速后端为 Pedalboard。", action="select_available_warp_backend")
    start = args.get("start_frame", 0)
    count = args.get("frame_count", asset["frames"] - start) if type(start) is int else None
    samples, rate = read_audio(asset["id"], project, settings, start, count, max_frames=asset["frames"])
    speed = _number(args.get("speed", 1.0), "speed", 0.25, 4)
    pitch = _number(args.get("pitch_semitones", 0.0), "pitch_semitones", -24, 24)
    formants = args.get("preserve_formants", True)
    markers = args.get("warp_markers")
    if markers is not None and not isinstance(markers, list):
        raise StudioError("invalid_warp_markers", "warp_markers 必须为映射点数组。")
    if samples.nbytes * (1 + 2 / speed) > 256 * 1024**2:
        raise StudioError("warp_memory_budget", "变速处理超过 256 MiB 内存预算，请缩小源范围。")
    output = _warp_markers(samples, rate, markers, pitch, formants, progress) if markers is not None else stretch_array(samples, rate, speed, pitch, formants)
    settings.require_space(output.nbytes + 4096)
    asset_id = str(uuid4())
    relative = f"media/{asset_id}.wav"
    destination = settings.resolve(relative, must_exist=False)
    temporary = settings.data_root / "tmp" / f"warp-{asset_id}.wav"
    try:
        sf.write(temporary, output, rate, subtype="FLOAT")
        os.replace(temporary, destination)
    finally:
        temporary.unlink(missing_ok=True)
    mapping = markers if markers is not None else [{"source_frame": 0, "target_frame": 0}, {"source_frame": len(samples), "target_frame": len(output)}]
    stat = destination.stat()
    derived = {"id": asset_id, "path": relative, "sample_rate": rate, "channels": output.shape[1], "frames": len(output),
               "metadata": {"source_asset_id": asset["id"], "source_start_frame": start,
                            "warp": {"backend": "pedalboard", "pitch_semitones": pitch, "speed": speed if markers is None else None,
                                     "preserve_formants": formants, "mapping": mapping, "boundary_blend_ms": 10 if markers is not None else 0},
                            "file_identity": {"size": stat.st_size, "mtime_ns": stat.st_mtime_ns}}}
    progress(1, "非破坏性变速版本已写入")
    return {"asset": derived, "artifacts": [relative], "proposed_operations": [{"type": "register_asset", "asset": derived}],
            "warnings": ["极端变速/移调与局部映射边缘需要回听；保留原声可随时对比。"]}
