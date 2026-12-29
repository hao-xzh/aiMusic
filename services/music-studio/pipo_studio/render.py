"""Deterministic timeline rendering with disk-backed tracks and acyclic routing."""
from __future__ import annotations

from collections import deque
from copy import deepcopy
from uuid import uuid4

import numpy as np
import soundfile as sf
from scipy.signal import resample_poly
from math import gcd

from .audio_edit import track_for, integer, number
from .errors import StudioError
from .instruments import InstrumentRenderer
from .media import _asset, asset_path, read_audio, _job_workspace
from .project import TempoMap, apply_operations
from .warp import stretch_array


MAX_RENDER_BYTES = 128 * 1024**2


def routing_order(project):
    tracks = {t["id"]: t for t in project["tracks"]}
    edges = {key: set() for key in tracks}
    for key, track in tracks.items():
        destinations = [track.get("output", "master"), *[s["target_track_id"] for s in track.get("sends", [])]]
        for dest in destinations:
            if dest != "master":
                if dest not in tracks:
                    raise StudioError("routing_target_missing", "路由引用了不存在的音轨。", details={"track_id": key, "target": dest})
                edges[key].add(dest)
        for fx in track.get("fx", []):
            source = fx.get("sidechain_track_id")
            if source:
                if source not in tracks:
                    raise StudioError("sidechain_target_missing", "侧链信号源不存在。", details={"track_id": key, "source": source})
                edges[source].add(key)
    incoming = dict.fromkeys(tracks, 0)
    for targets in edges.values():
        for target in targets:
            incoming[target] += 1
    queue = deque(key for key, count in incoming.items() if count == 0)
    order = []
    while queue:
        key = queue.popleft()
        order.append(key)
        for target in edges[key]:
            incoming[target] -= 1
            if incoming[target] == 0:
                queue.append(target)
    if len(order) != len(tracks):
        raise StudioError("routing_cycle", "音频路由/侧链形成反馈环，不能渲染。")
    return order


def set_routing(project, args, settings, progress):
    track = track_for(project, args.get("track_id"))
    op = {"type": "set_track_routing", "track_id": track["id"]}
    for field in ("output", "sends"):
        if field in args:
            op[field] = args[field]
    changed = apply_operations(project, [op])
    routing_order(changed)
    return {"proposed_operations": [op], "routing_order": routing_order(changed)}


def _channels(samples, channels):
    if samples.shape[1] == channels:
        return samples
    if channels == 1:
        return samples.mean(axis=1, keepdims=True)
    if samples.shape[1] == 1:
        return np.repeat(samples, 2, axis=1)
    raise StudioError("unsupported_channel_downmix", "多声道素材请先明确下混为单/双声道。")


def _automation(track, target, default, tempo, frames, minimum, maximum):
    lane = next((l for l in track.get("automation", []) if l.get("target") == target), None)
    if lane is None:
        return number(default, target, minimum, maximum)
    points = lane.get("points", [])
    if not points or len(points) > 10000:
        raise StudioError("invalid_automation", "自动化必须有 1–10000 个节点。", details={"target": target})
    result = np.full(frames, number(default, target, minimum, maximum), np.float32)
    prior = -1
    for index, point in enumerate(points):
        tick = integer(point.get("tick"), "tick", 0, 100000000)
        if tick <= prior:
            raise StudioError("invalid_automation_order", "包络节点必须按 tick 严格递增。")
        prior = tick
        begin = min(frames, tempo.tick_to_frame(tick))
        value = number(point.get("value"), target, minimum, maximum)
        next_point = points[index + 1] if index + 1 < len(points) else None
        stop = min(frames, tempo.tick_to_frame(next_point["tick"])) if next_point else frames
        curve = point.get("curve", "linear")
        if curve not in ("linear", "step"):
            raise StudioError("unsupported_automation_curve", "自动化支持 linear/step。")
        if stop > begin:
            if next_point and curve == "linear":
                end_value = number(next_point.get("value"), target, minimum, maximum)
                full_stop = tempo.tick_to_frame(next_point["tick"])
                result[begin:stop] = value + (end_value - value) * np.arange(stop - begin, dtype=np.float32) / max(1, full_stop - begin)
            else:
                result[begin:stop] = value
    return result


def _fader(samples, track, tempo):
    gain = _automation(track, "gain_db", track.get("gain_db", 0), tempo, len(samples), -120, 24)
    pan = _automation(track, "pan", track.get("pan", 0), tempo, len(samples), -1, 1)
    amp = np.power(10, np.asarray(gain) / 20)
    samples *= amp[:, None] if np.ndim(amp) else amp
    if samples.shape[1] == 2:
        # Stereo balance preserves unity at center and attenuates the opposite side.
        samples[:, 0] *= np.cos(np.maximum(0, pan) * np.pi / 2)
        samples[:, 1] *= np.cos(np.minimum(0, pan) * np.pi / 2)
    return samples


def _signature(track, project):
    # Direct value comparison, not hashes, binds freezes to current source data.
    target = deepcopy(track)
    target.pop("freeze", None)
    dependencies = [{k: v for k, v in t.items() if k != "freeze"} for t in project["tracks"] if t["id"] != track["id"]]
    asset_ids = set()
    def references(value):
        if isinstance(value, dict):
            if isinstance(value.get("asset_id"), str):
                asset_ids.add(value["asset_id"])
            for v in value.values():
                references(v)
        elif isinstance(value, list):
            for v in value:
                references(v)
    references([target, *dependencies])
    return {"track": target, "tempo_map": project["tempo_map"], "sample_rate": project["sample_rate"],
            "channels": project["channels"], "assets": [a for a in project["assets"] if a["id"] in asset_ids],
            "dependency_tracks": dependencies}


def _dry_audio(track, project, settings, frames, content_end, warnings):
    rate, channels = project["sample_rate"], project["channels"]
    tempo = TempoMap(project)
    result = np.zeros((frames, channels), np.float32)
    if track["kind"] == "midi":
        limited = deepcopy(track)
        cutoff_tick = tempo.frame_to_tick(content_end)
        limited["notes"] = [{**n, "length_ticks": min(n["length_ticks"], cutoff_tick - n["start_tick"])}
                            for n in track["notes"] if n["start_tick"] < cutoff_tick]
        limited["midi_events"] = [e for e in track.get("midi_events", []) if e["tick"] < cutoff_tick]
        backend = limited.get("instrument", {}).get("backend", "builtin")
        if backend == "plugin":
            from .effects import render_plugin_instrument
            result, details = render_plugin_instrument(limited, project, settings, frames)
            warnings.extend(details.get("warnings", []))
        else:
            if backend == "sampler":
                from .sampler import SamplerRenderer
                renderer = SamplerRenderer(limited, project, settings)
            else:
                renderer = InstrumentRenderer(limited, project, settings)
            warnings.extend(renderer.warnings)
            for begin in range(0, frames, 16384):
                count = min(16384, frames - begin)
                result[begin:begin + count] = renderer.render(begin, count)
    for clip in track.get("clips", []):
        begin = tempo.tick_to_frame(clip["start_tick"])
        end = min(content_end, tempo.tick_to_frame(clip["start_tick"] + clip["length_ticks"]))
        if begin >= end:
            continue
        source, source_rate = read_audio(clip["asset_id"], project, settings, clip.get("source_start_frame", 0), clip["source_frame_count"], max_frames=30_000_000)
        source = _channels(source, channels)
        if source_rate != rate:
            divisor = gcd(source_rate, rate)
            source = resample_poly(source, rate // divisor, source_rate // divisor, axis=0).astype(np.float32)
        if clip.get("reverse"):
            source = source[::-1].copy()
        source = stretch_array(source, rate, clip.get("playback_rate", 1), clip.get("pitch_semitones", 0))
        length = min(len(source), end - begin)
        if length <= 0:
            continue
        source = source[:length]
        source *= 10 ** (number(clip.get("gain_db", 0), "clip.gain_db", -120, 24) / 20)
        fade_in = min(length, round(number(clip.get("fade_in_ms", 0), "fade_in_ms", 0, 600000) * rate / 1000))
        fade_out = min(length, round(number(clip.get("fade_out_ms", 0), "fade_out_ms", 0, 600000) * rate / 1000))
        if fade_in:
            source[:fade_in] *= np.linspace(0, 1, fade_in, dtype=np.float32)[:, None]
        if fade_out:
            source[-fade_out:] *= np.linspace(1, 0, fade_out, dtype=np.float32)[:, None]
        result[begin:begin + length] += source
    return result


def _audible_tracks(project):
    tracks = {t["id"]: t for t in project["tracks"]}
    solo = {key for key, track in tracks.items() if track.get("solo")}
    if not solo:
        return set(tracks)
    active = set(solo)
    # Solo a bus includes its audio ancestors; solo a source keeps its output/send path audible.
    changed = True
    while changed:
        before = set(active)
        previous_solo = set(solo)
        for key, track in tracks.items():
            targets = {track.get("output", "master"), *[s["target_track_id"] for s in track.get("sends", [])]}
            if key in active:
                active.update(targets & tracks.keys())
            if targets & solo:
                active.add(key)
                solo.add(key)
        changed = before != active or previous_solo != solo
    return active


def _render_context(tracks, key, active, frames, content_end):
    ancestors = {key}
    previous = set()
    while ancestors != previous:
        previous = set(ancestors)
        for source_id, source in tracks.items():
            targets = {source.get("output", "master"), *[s["target_track_id"] for s in source.get("sends", [])]}
            if targets & ancestors:
                ancestors.add(source_id)
    return {"frames": frames, "content_end": content_end, "active_inputs": sorted(ancestors & active)}


def render_song(project, args, settings, progress):
    if not project["tracks"]:
        raise StudioError("empty_project", "工程没有可渲染音轨。", repair_actions=[{"action": "import_or_compose_tracks"}])
    tempo = TempoMap(project)
    rate, channels = project["sample_rate"], project["channels"]
    start = integer(args.get("start_tick", 0), "start_tick", 0, 100000000)
    natural_end = max([0, *[x["start_tick"] + x["length_ticks"] for t in project["tracks"] for x in t["clips"] + t["notes"]]])
    end = integer(args.get("end_tick", natural_end), "end_tick", start + 1, 100000000)
    content_end = tempo.tick_to_frame(end)
    tail = number(args.get("tail_seconds", 2), "tail_seconds", 0, 30)
    frames = content_end + round(tail * rate)
    if frames / rate > 600 or frames * channels * 4 > MAX_RENDER_BYTES:
        raise StudioError("render_budget_exceeded", "当前工程渲染超过 600 秒或单轨 128MiB 预算，请分段渲染。",
                          details={"duration_seconds": frames / rate, "bytes_per_track": frames * channels * 4})
    tracks = {t["id"]: t for t in project["tracks"]}
    if len(tracks) > 64:
        raise StudioError("track_budget_exceeded", "单次渲染最多 64 轨。")
    settings.require_space(frames * channels * 4 * (2 * len(tracks) + 2))
    order = routing_order(project)
    requested = args.get("track_ids")
    if requested is not None and (not isinstance(requested, list) or not requested or set(requested) - tracks.keys()):
        raise StudioError("invalid_track_selection", "试听/导出轨道选择无效。")
    active = _audible_tracks(project)
    if requested is not None:
        # Selected tracks retain their downstream routing and sidechain dependencies.
        work_project = deepcopy(project)
        for t in work_project["tracks"]:
            t["solo"] = t["id"] in requested
        active = _audible_tracks(work_project)
    workspace = _job_workspace(settings) / str(uuid4())
    workspace.mkdir()
    files, rendered_paths, contexts = {}, {}, {}
    master = np.zeros((frames, channels), np.float32)
    warnings, diagnostics = [], {}
    from .effects import apply_effect_chain
    def render_track(key, use_solo=True):
        cache_key = (key, use_solo)
        if cache_key in rendered_paths:
            return rendered_paths[cache_key]
        track = tracks[key]
        context_active = active if use_solo else set(tracks)
        context = _render_context(tracks, key, context_active, frames, content_end)
        if use_solo:
            contexts[key] = context
        enabled = key in context_active and not track.get("mute")
        frozen = track.get("freeze")
        cached = False
        if enabled and frozen and frozen.get("render_context") == context and frozen.get("signature") == _signature(track, project):
            for source_asset in frozen["signature"]["assets"]:
                asset_path(source_asset["id"], project, settings)
            asset = _asset(frozen["asset_id"], project)
            if asset["frames"] == frames and asset["sample_rate"] == rate and asset["channels"] == channels:
                samples, _ = read_audio(asset["id"], project, settings, 0, frames, max_frames=30_000_000)
                cached = True
        input_paths = []
        sidechain_paths = {}
        if enabled and not cached:
            # Resolve dependencies first so recursive rendering does not retain large parent buffers.
            for source_id, source in tracks.items():
                if source_id not in context_active or source.get("mute"):
                    continue
                gains = ([0.0] if source.get("output", "master") == key else []) + [s.get("gain_db", 0) for s in source.get("sends", []) if s["target_track_id"] == key]
                if gains:
                    input_paths.append((render_track(source_id, use_solo), sum(10 ** (number(g, "send.gain_db", -120, 24) / 20) for g in gains)))
            for fx in track.get("fx", []):
                source_id = fx.get("sidechain_track_id")
                if source_id:
                    sidechain_paths[source_id] = render_track(source_id, False)
            if len(sidechain_paths) > 2:
                raise StudioError("sidechain_memory_budget", "每轨最多使用两个独立侧链输入，请先合并到侧链总线。")
        if not enabled:
            samples = np.zeros((frames, channels), np.float32)
        elif not cached:
            if frozen:
                warnings.append({"track_id": key, "code": "freeze_invalidated", "reason": "工程依赖或渲染范围变化，已重新渲染。"})
            samples = _dry_audio(track, project, settings, frames, content_end, warnings)
            for source_path, gain in input_paths:
                incoming, _ = sf.read(source_path, dtype="float32", always_2d=True)
                samples += incoming * gain
            sidechains = {}
            for source_id, source_path in sidechain_paths.items():
                sidechains[source_id], _ = sf.read(source_path, dtype="float32", always_2d=True)
            samples, detail = apply_effect_chain(samples, rate, track, project, settings, sidechains=sidechains)
            diagnostics[key + ("" if use_solo else ":sidechain")] = detail
            samples = _fader(samples, track, tempo)
        if not np.isfinite(samples).all() or samples.shape != master.shape:
            raise StudioError("invalid_track_render", "音轨渲染格式错误或包含非有限采样值。", details={"track_id": key})
        path = workspace / f"{order.index(key)}-{'mix' if use_solo else 'detector'}.wav"
        sf.write(path, samples, rate, subtype="FLOAT")
        rendered_paths[cache_key] = path
        return path

    for index, key in enumerate(order):
        track = tracks[key]
        if key in active and not track.get("mute") and track.get("output", "master") == "master":
            files[key] = render_track(key)
            samples, _ = sf.read(files[key], dtype="float32", always_2d=True)
            master += samples
        progress((index + 1) / len(order) * .9, f"已渲染音轨 {index + 1}/{len(order)}")
    first = tempo.tick_to_frame(start)
    output = master[first:]
    identity = str(uuid4())
    relative = f"renders/{identity}.wav"
    if not np.isfinite(output).all() or not len(output):
        raise StudioError("invalid_master_render", "总线渲染为空或包含无效采样。")
    peak = float(np.max(abs(output)))
    if peak > 1:
        warnings.append({"code": "floating_master_above_full_scale", "sample_peak": peak, "reason": "浮点母线保留超限峰值，请降低增益或执行母带处理。"})
    sf.write(settings.resolve(relative, must_exist=False), output, rate, subtype="FLOAT")
    asset = {"id": identity, "path": relative, "frames": len(output), "sample_rate": rate, "channels": channels,
             "name": f"{project['name']} r{project['revision']}", "metadata": {"render": {"project_id": project["id"], "revision": project["revision"],
             "start_tick": start, "end_tick": end, "tail_seconds": tail, "track_ids": requested}}}
    artifacts = [relative]
    stems = []
    if args.get("include_stems", False):
        for key in order:
            if key not in active or tracks[key].get("mute") or (requested and key not in requested):
                continue
            files[key] = render_track(key)
            stem_path = f"renders/{uuid4()}.wav"
            samples, _ = sf.read(files[key], dtype="float32", always_2d=True)
            sf.write(settings.resolve(stem_path, must_exist=False), samples[first:], rate, subtype="FLOAT")
            artifacts.append(stem_path)
            stems.append({"track_id": key, "name": tracks[key]["name"], "path": stem_path, "start_frame": first, "frames": len(output)})
    progress(1, "成品音频已生成，等待应用与试听")
    return {"artifacts": artifacts, "asset": asset, "stems": stems, "warnings": warnings, "effect_diagnostics": diagnostics,
            "proposed_operations": [{"type": "register_asset", "asset": asset}], "sample_peak": peak, "render_contexts": contexts}


def render_preview(project, args, settings, progress):
    result = render_song(project, args, settings, progress)
    result["preview"] = True
    return result


def freeze_track(project, args, settings, progress):
    track = track_for(project, args.get("track_id"))
    if args.get("unfreeze", False):
        return {"proposed_operations": [{"type": "update_track", "track_id": track["id"], "changes": {"freeze": None}}]}
    edited = deepcopy(project)
    target = next(t for t in edited["tracks"] if t["id"] == track["id"])
    target["freeze"] = None
    result = render_song(edited, {**args, "track_ids": [track["id"]], "include_stems": True, "start_tick": 0}, settings, progress)
    stem = next((s for s in result["stems"] if s["track_id"] == track["id"]), None)
    if stem is None:
        raise StudioError("freeze_track_inaudible", "所选音轨被静音，未生成冻结结果。")
    asset = {**result["asset"], "id": str(uuid4()), "path": stem["path"], "name": track["name"] + " · 冻结"}
    # The signature is captured after registering the freeze asset, excluding that derived asset itself.
    signature = _signature(track, project)
    result["proposed_operations"] = [{"type": "register_asset", "asset": asset},
        {"type": "update_track", "track_id": track["id"], "changes": {"freeze": {"asset_id": asset["id"], "signature": signature, "render_context": result["render_contexts"][track["id"]]}}}]
    result["asset"] = asset
    return result
