"""Source-addressed slices, stem placement and reversible local audio repair."""
from __future__ import annotations

from copy import deepcopy
import math
from uuid import uuid4

import numpy as np
import soundfile as sf
from scipy import signal

from .errors import StudioError
from .media import _asset, read_audio
from .project import TempoMap


def track_for(project, track_id, kind=None):
    track = next((t for t in project["tracks"] if t["id"] == track_id), None)
    if track is None or (kind and track["kind"] != kind):
        raise StudioError("track_not_found", "请选择当前工程内匹配类型的音轨。", details={"track_id": track_id})
    if track.get("locked"):
        raise StudioError("track_locked", "音轨已锁定，不能覆盖其内容。", details={"track_id": track_id})
    return track


def number(value, name, minimum, maximum):
    if type(value) not in (int, float) or not math.isfinite(value) or not minimum <= value <= maximum:
        raise StudioError("invalid_audio_parameter", f"{name} 必须在 {minimum}–{maximum} 范围。", details={"field": name})
    return value


def integer(value, name, minimum, maximum):
    number(value, name, minimum, maximum)
    if type(value) is not int:
        raise StudioError("invalid_audio_parameter", f"{name} 必须为整数。")
    return value


def publish_audio(samples, rate, settings, *, name, metadata):
    if samples.ndim != 2 or len(samples) == 0 or not np.isfinite(samples).all():
        raise StudioError("invalid_render_audio", "处理结果为空或含无效音频数据。")
    settings.require_space(samples.nbytes + 4096)
    asset_id = str(uuid4())
    relative = f"renders/{asset_id}.wav"
    temporary = settings.data_root / "tmp" / f"{asset_id}.wav"
    try:
        sf.write(temporary, samples, rate, subtype="FLOAT")
        temporary.replace(settings.resolve(relative, must_exist=False))
    finally:
        temporary.unlink(missing_ok=True)
    asset = {"id": asset_id, "path": relative, "sample_rate": rate, "channels": samples.shape[1],
             "frames": len(samples), "name": name, "metadata": metadata}
    return {"artifacts": [relative], "asset": asset, "proposed_operations": [{"type": "register_asset", "asset": asset}]}


def edit_stems(project, args, settings, progress):
    mode = args.get("mode", "place")
    operations = []
    if mode == "place":
        ids = args.get("asset_ids", [])
        if not isinstance(ids, list) or not 1 <= len(ids) <= 16 or len(set(ids)) != len(ids):
            raise StudioError("invalid_stems", "请选择 1–16 条不同分轨。")
        assets = [_asset(i, project) for i in ids]
        groups = {a["metadata"].get("stem_group") for a in assets}
        if len(groups) != 1 or None in groups or len({(a["frames"], a["sample_rate"]) for a in assets}) != 1:
            raise StudioError("stem_group_mismatch", "分轨须来自同一对齐结果。")
        start = integer(args.get("start_tick", 0), "start_tick", 0, 100000000)
        tempo = TempoMap(project)
        for asset in assets:
            end = tempo.seconds_to_tick(float(tempo.tick_to_seconds(start)) + asset["frames"] / asset["sample_rate"])
            track = {"id": str(uuid4()), "kind": "audio", "name": asset.get("name", "分轨"),
                     "metadata": {"stem_group": next(iter(groups)), "stem": asset["metadata"]["stem"]},
                     "clips": [{"id": str(uuid4()), "asset_id": asset["id"], "start_tick": start,
                                "length_ticks": max(1, end - start), "source_start_frame": 0, "source_frame_count": asset["frames"]}]}
            operations.append({"type": "add_track", "track": track})
    elif mode == "mix":
        track = track_for(project, args.get("track_id"), "audio")
        changes = {key: args[key] for key in ("mute", "solo", "gain_db", "pan") if key in args}
        if not changes:
            raise StudioError("empty_edit", "请指定 mute、solo、gain_db 或 pan。")
        operations.append({"type": "update_track", "track_id": track["id"], "changes": changes})
    elif mode == "replace":
        track = track_for(project, args.get("track_id"), "audio")
        clip = next((c for c in track["clips"] if c["id"] == args.get("clip_id")), None)
        asset = _asset(args.get("asset_id"), project)
        if clip is None or asset["frames"] != clip["source_frame_count"]:
            raise StudioError("replacement_alignment_mismatch", "替换素材须与所选片段具有相同帧数。")
        old = _asset(clip["asset_id"], project)
        if old["sample_rate"] != asset["sample_rate"]:
            raise StudioError("replacement_alignment_mismatch", "替换素材采样率不同。")
        operations.append({"type": "update_clip", "track_id": track["id"], "clip_id": clip["id"],
                           "changes": {"asset_id": asset["id"], "source_start_frame": 0}})
    else:
        raise StudioError("invalid_stem_edit", "分轨编辑支持 place、mix、replace。")
    return {"proposed_operations": operations}


def detect_slices(project, args, settings, progress):
    asset = _asset(args.get("asset_id"), project)
    mode = args.get("mode", "transient")
    start = integer(args.get("start_frame", 0), "start_frame", 0, asset["frames"] - 1)
    count = integer(args.get("frame_count", asset["frames"] - start), "frame_count", 1, asset["frames"] - start)
    end = start + count
    if mode == "equal":
        parts = integer(args.get("parts", 16), "parts", 1, min(4096, count))
        points = [start + round(index * count / parts) for index in range(parts + 1)]
    elif mode in ("manual", "lyrics"):
        points = args.get("markers", [])
        if not isinstance(points, list) or len(points) > 4095 or any(type(p) is not int or not start < p < end for p in points):
            raise StudioError("invalid_slice_markers", "手工/歌词候选标记须使用范围内的绝对源帧。")
        points = [start, *sorted(set(points)), end]
    elif mode in ("beat", "transient"):
        analysis = asset["metadata"].get("analysis", {})
        field = "beats" if mode == "beat" else "onsets"
        markers = analysis.get(field, {}).get("items", [])
        points = [start, *[p["source_frame"] for p in markers if start < p["source_frame"] < end], end]
        if len(points) == 2:
            raise StudioError("slice_analysis_missing", "此范围没有可用拍点/起音，先分析或使用手工标记。",
                              repair_actions=[{"action": "analyze_audio_then_apply_job_result"}, {"action": "use_manual_or_equal_slices"}])
    else:
        raise StudioError("invalid_slice_mode", "切片模式为 transient、beat、equal、manual 或 lyrics。")
    if args.get("snap_zero", True):
        samples, _ = read_audio(asset["id"], project, settings, start, count, max_frames=30_000_000)
        mono = samples.mean(axis=1)
        radius = max(1, round(asset["sample_rate"] * .002))
        adjusted = [start]
        for point in points[1:-1]:
            lower = max(adjusted[-1] + 1, point - radius)
            upper = min(end - 1, point + radius)
            if lower <= upper:
                segment = mono[lower - start:upper - start + 1]
                crossings = np.where(np.signbit(segment[:-1]) != np.signbit(segment[1:]))[0]
                offset = int(crossings[np.argmin(abs(crossings + lower - point))]) if len(crossings) else int(np.argmin(abs(segment)))
                adjusted.append(lower + offset)
        points = [*adjusted, end]
    points = sorted(set(points))
    slices = [{"id": str(uuid4()), "source_start_frame": a, "source_frame_count": b - a,
               "fade_in_ms": min(5, (b - a) / asset["sample_rate"] * 250),
               "fade_out_ms": min(5, (b - a) / asset["sample_rate"] * 250)} for a, b in zip(points, points[1:]) if b > a]
    metadata = deepcopy(asset["metadata"])
    metadata["slices"] = {"mode": mode, "start_frame": start, "frame_count": count, "items": slices,
                          "requires_review": mode in ("beat", "transient", "lyrics")}
    return {"slices": slices, "proposed_operations": [{"type": "update_asset", "asset_id": asset["id"], "changes": {"metadata": metadata}}]}


def edit_audio_clips(project, args, settings, progress):
    track = track_for(project, args.get("track_id"), "audio")
    edits = args.get("edits", [])
    if not isinstance(edits, list) or not 1 <= len(edits) <= 4096:
        raise StudioError("invalid_clip_edits", "一次提供 1–4096 条片段编辑。")
    operations = []
    tempo = TempoMap(project)
    for edit in edits:
        mode = edit.get("mode", "add")
        if mode in ("update", "remove"):
            if not any(c["id"] == edit.get("clip_id") for c in track["clips"]):
                raise StudioError("clip_not_found", "所选片段不存在。")
            if mode == "remove":
                operations.append({"type": "remove_clip", "track_id": track["id"], "clip_id": edit["clip_id"]})
            else:
                allowed = {"start_tick", "length_ticks", "source_start_frame", "source_frame_count", "playback_rate", "pitch_semitones", "gain_db", "reverse", "fade_in_ms", "fade_out_ms"}
                changes = edit.get("changes", {})
                if not changes or set(changes) - allowed:
                    raise StudioError("invalid_clip_changes", "片段属性不合法。")
                operations.append({"type": "update_clip", "track_id": track["id"], "clip_id": edit["clip_id"], "changes": changes})
        elif mode == "add":
            asset = _asset(edit.get("asset_id"), project)
            clip = deepcopy(edit.get("clip", {}))
            if edit.get("slice_id"):
                sl = next((s for s in asset["metadata"].get("slices", {}).get("items", []) if s["id"] == edit["slice_id"]), None)
                if sl is None:
                    raise StudioError("slice_not_found", "切片标记不存在。")
                clip = {**sl, **clip}
            clip.update(id=str(uuid4()), asset_id=asset["id"])
            start = integer(clip.setdefault("start_tick", 0), "start_tick", 0, 100000000)
            frames = clip.setdefault("source_frame_count", asset["frames"] - clip.get("source_start_frame", 0))
            speed = number(clip.get("playback_rate", 1), "playback_rate", .25, 4)
            explicit_length = "length_ticks" in clip
            duration_seconds = frames / asset["sample_rate"] / speed
            clip.setdefault("length_ticks", max(1, tempo.seconds_to_tick(float(tempo.tick_to_seconds(start)) + duration_seconds) - start))
            repeat = integer(edit.get("repeat", 1), "repeat", 1, 512)
            gap = integer(edit.get("gap_ticks", 0), "gap_ticks", 0, 1000000)
            position = start
            for _ in range(repeat):
                length = clip["length_ticks"] if explicit_length else max(1, tempo.seconds_to_tick(float(tempo.tick_to_seconds(position)) + duration_seconds) - position)
                operations.append({"type": "add_clip", "track_id": track["id"], "clip": {**clip, "id": str(uuid4()), "start_tick": position, "length_ticks": length}})
                position += length + gap
        else:
            raise StudioError("invalid_clip_edit_mode", "片段编辑模式为 add、update、remove。")
    if len(operations) > 10000:
        raise StudioError("clip_edit_budget", "生成片段数超预算，请分批编辑。")
    return {"proposed_operations": operations}


def repair_audio(project, args, settings, progress):
    asset = _asset(args.get("asset_id"), project)
    samples, rate = read_audio(asset["id"], project, settings, max_frames=30_000_000)
    start = integer(args.get("start_frame", 0), "start_frame", 0, len(samples) - 1)
    count = integer(args.get("frame_count", len(samples) - start), "frame_count", 1, len(samples) - start)
    original = samples[start:start + count].copy()
    fixed = original.copy()
    modes = args.get("operations", ["remove_dc"])
    if not isinstance(modes, list) or not modes or set(modes) - {"remove_dc", "dehum", "declick", "denoise", "deess", "silence_gate"}:
        raise StudioError("invalid_repair_operations", "支持 remove_dc/dehum/declick/denoise/deess/silence_gate。")
    if "remove_dc" in modes:
        fixed -= fixed.mean(axis=0)
    if "dehum" in modes:
        hz = number(args.get("hum_hz", 50), "hum_hz", 40, 70)
        for harmonic in range(1, 5):
            if hz * harmonic < rate / 2:
                b, a = signal.iirnotch(hz * harmonic, 30, fs=rate)
                fixed = signal.lfilter(b, a, fixed, axis=0).astype(np.float32)
    if "declick" in modes and count >= 5:
        for channel in range(fixed.shape[1]):
            x = fixed[:, channel]
            median = signal.medfilt(x, kernel_size=5)
            delta = abs(x - median)
            mask = delta > max(.1, float(np.median(delta)) * 20)
            fixed[mask, channel] = median[mask]
    if "denoise" in modes:
        strength = number(args.get("noise_reduction", .5), "noise_reduction", 0, 1)
        size = min(2048, count)
        if size < 64:
            raise StudioError("repair_range_too_short", "频谱降噪范围至少 64 帧。")
        for channel in range(fixed.shape[1]):
            _, _, spectrum = signal.stft(fixed[:, channel], fs=rate, nperseg=size, noverlap=size // 2)
            magnitude = abs(spectrum)
            noise = np.percentile(magnitude, 15, axis=1, keepdims=True)
            gain = np.clip(1 - strength * noise / np.maximum(magnitude, 1e-9), .1, 1)
            _, rebuilt = signal.istft(spectrum * gain, fs=rate, nperseg=size, noverlap=size // 2)
            fixed[:, channel] = rebuilt[:count]
    if "deess" in modes and rate <= 14000:
        raise StudioError("deess_sample_rate_too_low", "此去齿音频段要求采样率高于 14kHz。")
    if "deess" in modes:
        cutoff = min(5000, rate * .3)
        high = signal.sosfilt(signal.butter(2, cutoff, fs=rate, btype="high", output="sos"), fixed, axis=0)
        envelope = signal.lfilter([1 / max(1, round(rate * .005))] * max(1, round(rate * .005)), [1], abs(high), axis=0)
        threshold = 10 ** (number(args.get("deess_threshold_db", -24), "deess_threshold_db", -60, 0) / 20)
        fixed -= high * np.clip(1 - threshold / np.maximum(envelope, 1e-9), 0, .8)
    if "silence_gate" in modes:
        threshold = 10 ** (number(args.get("gate_threshold_db", -55), "gate_threshold_db", -90, -10) / 20)
        envelope = np.max(abs(fixed), axis=1)
        gate = np.minimum(1, envelope / threshold)
        width = min(count, max(1, round(rate * .01)))
        gate = signal.convolve(gate, np.ones(width) / width, mode="same")
        fixed *= gate[:, None]
    # Crossfade repaired boundaries; all samples outside the selection remain bitwise untouched in float PCM.
    edge = min(count // 2, round(rate * .01))
    mix = np.ones(count, dtype=np.float32)
    if edge:
        mix[:edge] = np.linspace(0, 1, edge)
        mix[-edge:] = np.linspace(1, 0, edge)
    samples[start:start + count] = original * (1 - mix[:, None]) + fixed * mix[:, None]
    progress(.9, "保存可对比的修复版本")
    result = publish_audio(samples, rate, settings, name=f"{asset.get('name', '素材')} · 修复", metadata={
        "source_asset_id": asset["id"], "repair": {"operations": modes, "start_frame": start, "frame_count": count}})
    result["warnings"] = ["修复为保守 DSP 处理，可能改变音色；不能恢复已丢失的削波信息。"]
    return result
