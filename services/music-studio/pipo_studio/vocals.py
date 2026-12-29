"""Explicit recording, take management and source-preserving vocal edits."""
from __future__ import annotations

from copy import deepcopy
import time
from uuid import uuid4

import numpy as np
import soundfile as sf

from .audio_edit import track_for, integer, number, publish_audio
from .errors import StudioError, unavailable, safe_diagnostic
from .media import _asset, read_audio
from .project import TempoMap
from .warp import stretch_array


def _sounddevice():
    try:
        import sounddevice
        return sounddevice
    except (ImportError, OSError) as exc:
        raise unavailable("audio_input", "工作站录音需要 sounddevice/PortAudio；也可导入已录制音频。", action="install_recording_extra_or_import_audio") from exc


def list_audio_inputs(project, args, settings, progress):
    sd = _sounddevice()
    try:
        return {"inputs": [{k: d[k] for k in ("name", "index", "max_input_channels", "default_samplerate")}
                            for d in sd.query_devices() if d["max_input_channels"] > 0]}
    except Exception as exc:
        raise StudioError("audio_input_unavailable", "无法枚举工作站录音设备。", details={"diagnostic": safe_diagnostic(exc)}) from exc


def register_take(project, args, settings, progress):
    asset = _asset(args.get("asset_id"), project)
    start = integer(args.get("start_tick", 0), "start_tick", 0, 100000000)
    offset = integer(args.get("latency_offset_frames", 0), "latency_offset_frames", -asset["sample_rate"] * 5, asset["sample_rate"] * 5)
    if args.get("track_id"):
        track = track_for(project, args["track_id"], "audio")
        metadata = deepcopy(track.get("metadata", {}))
    else:
        track = {"id": str(uuid4()), "kind": "audio", "name": args.get("name", "录音"), "clips": []}
        metadata = {}
    take = {"id": str(uuid4()), "asset_id": asset["id"], "name": args.get("name", asset.get("name", "Take")),
            "start_tick": start, "latency_offset_frames": offset, "source_start_frame": 0,
            "frame_count": asset["frames"], "status": "candidate"}
    metadata.setdefault("takes", []).append(take)
    if args.get("track_id"):
        operations = [{"type": "update_track", "track_id": track["id"], "changes": {"metadata": metadata}}]
    else:
        track["metadata"] = metadata
        operations = [{"type": "add_track", "track": track}]
    return {"take": take, "track_id": track["id"], "proposed_operations": operations}


def _take_clip(project, take, segment=None):
    segment = segment or {}
    asset = _asset(take["asset_id"], project)
    tempo = TempoMap(project)
    source = integer(segment.get("source_start_frame", take["source_start_frame"]), "source_start_frame", 0, asset["frames"] - 1)
    frames = integer(segment.get("frame_count", take["frame_count"]), "frame_count", 1, asset["frames"] - source)
    tick = integer(segment.get("start_tick", take["start_tick"]), "start_tick", 0, 100000000)
    offset = take.get("latency_offset_frames", 0)
    position = float(tempo.tick_to_seconds(tick)) - offset / asset["sample_rate"]
    if position < 0:
        trim = min(frames - 1, round(-position * asset["sample_rate"]))
        source += trim
        frames -= trim
        position = 0
    start_tick = tempo.seconds_to_tick(position)
    end_tick = tempo.seconds_to_tick(position + frames / asset["sample_rate"])
    return {"id": str(uuid4()), "asset_id": asset["id"], "source_start_frame": source,
            "source_frame_count": frames, "start_tick": start_tick, "length_ticks": max(1, end_tick - start_tick),
            "fade_in_ms": 8, "fade_out_ms": 8, "metadata": {"take_id": take["id"]}}


def select_take(project, args, settings, progress):
    track = track_for(project, args.get("track_id"), "audio")
    metadata = deepcopy(track.get("metadata", {}))
    takes = metadata.get("takes", [])
    selected = next((t for t in takes if t["id"] == args.get("take_id")), None)
    if not selected:
        raise StudioError("take_not_found", "当前音轨没有所选 take。")
    for take in takes:
        take["status"] = "selected" if take["id"] == selected["id"] else "candidate"
    clip = _take_clip(project, selected)
    operations = [{"type": "remove_clip", "track_id": track["id"], "clip_id": c["id"]} for c in track["clips"] if c.get("metadata", {}).get("take_id")]
    operations += [{"type": "update_track", "track_id": track["id"], "changes": {"metadata": metadata}}, {"type": "add_clip", "track_id": track["id"], "clip": clip}]
    return {"proposed_operations": operations, "take_id": selected["id"]}


def compose_vocals(project, args, settings, progress):
    track = track_for(project, args.get("track_id"), "audio")
    takes = {t["id"]: t for t in track.get("metadata", {}).get("takes", [])}
    segments = args.get("segments", [])
    if not isinstance(segments, list) or not 1 <= len(segments) <= 1024:
        raise StudioError("invalid_comp_segments", "Comp 需要 1–1024 个真实 take 区间。")
    clips = []
    for segment in segments:
        if segment.get("take_id") not in takes:
            raise StudioError("take_not_found", "Comp 引用了不存在的 take。")
        clips.append(_take_clip(project, takes[segment["take_id"]], segment))
    new_track = {"id": str(uuid4()), "kind": "audio", "name": args.get("name", track["name"] + " · Comp"),
                 "clips": clips, "metadata": {"source_track_id": track["id"], "vocal_comp": True}}
    return {"proposed_operations": [{"type": "add_track", "track": new_track}], "source_takes_preserved": True}


def edit_vocals(project, args, settings, progress):
    asset = _asset(args.get("asset_id"), project)
    samples, rate = read_audio(asset["id"], project, settings, max_frames=30_000_000)
    regions = args.get("regions", [])
    if not isinstance(regions, list) or not 1 <= len(regions) <= 1024:
        raise StudioError("invalid_vocal_regions", "请提供 1–1024 个不重叠修音区间。")
    previous = 0
    cursor = 0
    parts = []
    mapping = []
    output_frame = 0
    for region in sorted(regions, key=lambda r: r.get("start_frame", -1)):
        start = integer(region.get("start_frame"), "start_frame", previous, len(samples) - 1)
        count = integer(region.get("frame_count"), "frame_count", 1, len(samples) - start)
        end = start + count
        pitch = number(region.get("pitch_semitones", 0), "pitch_semitones", -12, 12)
        strength = number(region.get("strength", 1), "strength", 0, 1)
        speed = number(region.get("speed", 1), "speed", .5, 2)
        prefix = samples[cursor:start]
        parts.append(prefix)
        output_frame += len(prefix)
        processed = stretch_array(samples[start:end], rate, speed, pitch * strength)
        gain = number(region.get("gain_db", 0), "gain_db", -60, 12)
        processed *= 10 ** (gain / 20)
        edge = min(round(rate * .008), len(processed) // 2, count // 2)
        if edge:
            blend = np.linspace(0, 1, edge)[:, None]
            processed[:edge] = samples[start:start + edge] * (1 - blend) + processed[:edge] * blend
            processed[-edge:] = processed[-edge:] * (1 - blend) + samples[end - edge:end] * blend
        parts.append(processed)
        mapping.append({"source_start_frame": start, "source_frame_count": count, "output_start_frame": output_frame, "output_frame_count": len(processed)})
        output_frame += len(processed)
        cursor, previous = end, end
    parts.append(samples[cursor:])
    result = publish_audio(np.concatenate(parts), rate, settings, name=asset.get("name", "人声") + " · 修整",
                           metadata={"source_asset_id": asset["id"], "vocal_edit": regions, "time_mapping": mapping})
    if args.get("harmony_semitones") is not None:
        semitones = number(args["harmony_semitones"], "harmony_semitones", -12, 12)
        harmony = publish_audio(stretch_array(samples, rate, 1, semitones), rate, settings,
                                name=asset.get("name", "人声") + " · 和声", metadata={"source_asset_id": asset["id"], "harmony_semitones": semitones})
        result["artifacts"] += harmony["artifacts"]
        result["proposed_operations"] += harmony["proposed_operations"]
    result["warnings"] = ["逐区间音高/时间修整保留原声；人声自然度、呼吸边界和和声适配需回听。"]
    return result


def record_take(project, args, settings, progress):
    if args.get("recording_authorized") is not True:
        raise StudioError("recording_consent_required", "录音前须由用户明确启用工作站麦克风。", repair_actions=[{"action": "ask_user_to_enable_workstation_recording"}])
    sd = _sounddevice()
    rate = project["sample_rate"]
    channels = integer(args.get("channels", 1), "channels", 1, 2)
    seconds = number(args.get("duration_seconds", 30), "duration_seconds", 1, 600)
    count_in = integer(args.get("count_in_beats", 4), "count_in_beats", 0, 32)
    loops = integer(args.get("loops", 1), "loops", 1, 16)
    if seconds * loops > 600:
        raise StudioError("recording_budget_exceeded", "总录音时间最多 600 秒。")
    settings.require_space(round(seconds * loops * rate * channels * 4))
    device = args.get("device")
    takes, artifacts, operations, warnings = [], [], [], []
    destination = settings.data_root / "renders" / "recordings" / project["id"]
    destination.mkdir(parents=True, exist_ok=True)
    try:
        sd.check_input_settings(device=device, channels=channels, samplerate=rate, dtype="float32")
        bpm = project["tempo_map"][0]["bpm"]
        for beat in range(count_in):
            progress(0, f"录音倒数 {count_in - beat} 拍")
            time.sleep(60 / bpm)
        with sd.InputStream(device=device, channels=channels, samplerate=rate, dtype="float32", blocksize=1024) as source:
            for loop in range(loops):
                identity = str(uuid4())
                path = destination / f"{identity}.wav"
                target_frames = round(seconds * rate)
                written = 0
                with sf.SoundFile(path, "w", samplerate=rate, channels=channels, subtype="FLOAT") as output:
                    while written < target_frames:
                        block, overflow = source.read(min(1024, target_frames - written))
                        if overflow:
                            warnings.append({"take": loop + 1, "code": "input_overflow", "at_frame": written})
                        if not np.isfinite(block).all():
                            raise StudioError("invalid_recording_samples", "录音设备返回无效采样，已保留有效区间。")
                        output.write(block)
                        output.flush()
                        written += len(block)
                        progress((loop + written / target_frames) / loops, f"正在录制 Take {loop + 1}")
                relative = str(path.relative_to(settings.data_root))
                asset = {"id": identity, "path": relative, "sample_rate": rate, "channels": channels, "frames": written,
                         "name": f"录音 Take {loop + 1}", "metadata": {"recorded": True, "reported_input_latency_seconds": float(source.latency),
                         "latency_calibrated": False, "loop": loop + 1}}
                artifacts.append(relative)
                operations.append({"type": "register_asset", "asset": asset})
                takes.append(asset)
    except Exception as exc:
        if isinstance(exc, StudioError):
            raise
        raise StudioError("recording_interrupted", "录音未完整结束，已写入的数据保留在当前工程录音目录。",
                          details={"diagnostic": safe_diagnostic(exc), "recovery_tool": "recover_recordings"},
                          repair_actions=[{"action": "check_microphone_permission_and_device"}, {"action": "recover_recordings"}]) from exc
    return {"artifacts": artifacts, "takes": takes, "proposed_operations": operations, "warnings": warnings,
            "latency_calibrated": False}


def recover_recordings(project, args, settings, progress):
    root = settings.data_root / "renders" / "recordings" / project["id"]
    used = {a["path"] for a in project["assets"]}
    assets = []
    for path in sorted(root.glob("*.wav")):
        relative = str(path.relative_to(settings.data_root))
        if relative in used:
            continue
        try:
            info = sf.info(path)
        except (RuntimeError, sf.LibsndfileError):
            continue
        if info.frames > 0:
            assets.append({"id": str(uuid4()), "path": relative, "sample_rate": info.samplerate, "channels": info.channels,
                           "frames": info.frames, "name": "恢复的录音", "metadata": {"recorded": True, "recovered_partial": True}})
            if len(assets) == 128:
                break
    return {"assets": assets, "proposed_operations": [{"type": "register_asset", "asset": a} for a in assets],
            "warnings": ["恢复素材可能只包含中断前的有效部分，需要试听确认。"]}
