"""Explicit, locally registered model adapters. Model names never imply stem quality."""
from __future__ import annotations

import csv
import json
import math
from pathlib import Path
from uuid import uuid4

from .errors import StudioError, unavailable
from .media import _pcm_dependencies, read_audio, _job_workspace
from .project import TempoMap


def model_catalog(settings) -> list[dict]:
    path = settings.data_root / "models" / "registry.json"
    if not path.exists():
        return []
    try:
        models = json.loads(path.read_text())
        if not isinstance(models, list):
            raise ValueError("registry must be an array")
        return [m for m in models if isinstance(m, dict)]
    except (ValueError, OSError) as exc:
        raise StudioError("invalid_model_registry", "模型登记文件无效。",
                          repair_actions=[{"action": "repair_models_registry"}]) from exc


def list_models(project, args, settings, progress):
    rows = []
    for model in model_catalog(settings):
        installed = False
        try:
            files = model.get("files", [model.get("path", "")])
            installed = bool(files) and all(settings.resolve(p).is_file() for p in files)
        except (StudioError, TypeError):
            pass
        rows.append({k: model.get(k) for k in ("id", "backend", "version", "stems", "source", "license")}
                    | {"installed": installed, "load_verified": False})
    return {"models": rows}


def _model(args, settings, backend):
    model = next((m for m in model_catalog(settings) if m.get("id") == args.get("model_id")), None)
    if model is None or model.get("backend") != backend:
        raise unavailable(backend, "请选择本地已登记且匹配的模型。", action="list_models_and_configure_local_model")
    if not model.get("version") or not model.get("source") or not model.get("license"):
        raise StudioError("model_provenance_missing", "模型必须登记版本、来源及使用条件。")
    path = settings.resolve(model["path"])
    if not path.is_relative_to(settings.data_root / "models"):
        raise StudioError("invalid_model_path", "模型文件必须位于数据盘 models 目录。")
    for relative in model.get("files", [model["path"]]):
        settings.resolve(relative)
    return model, path


def separate_stems(project, args, settings, progress):
    model, path = _model(args, settings, "audio_separator")
    stems = model.get("stems", [])
    if not isinstance(stems, list) or not 2 <= len(stems) <= 8 or len(set(stems)) != len(stems) or not all(isinstance(s, str) and s for s in stems):
        raise StudioError("invalid_stem_map", "模型登记须明确 2–8 个不同的实际输出声部名称。")
    try:
        from audio_separator.separator import Separator
    except ImportError as exc:
        raise unavailable("audio_separator", "工作站未安装 Audio Separator。", action="install_separation_extra") from exc
    np, sf = _pcm_dependencies()
    samples, rate = read_audio(args.get("asset_id"), project, settings, args.get("start_frame", 0), args.get("frame_count"), max_frames=30_000_000)
    settings.require_space(samples.nbytes * (len(stems) + 2))
    work = _job_workspace(settings) / str(uuid4())
    work.mkdir()
    source = work / "source.wav"
    sf.write(source, samples, rate, subtype="FLOAT")
    progress(.1, "加载已登记分轨模型")
    # A local model and associated YAML are preinstalled; this adapter never selects a remote model for the user.
    separator = Separator(model_file_dir=str(path.parent), output_dir=str(work),
                          output_format="WAV", sample_rate=rate, use_soundfile=True,
                          normalization_threshold=1.0, amplification_threshold=0.0)
    separator.load_model(model_filename=path.name)
    names = {stem: f"stem-{index}" for index, stem in enumerate(stems)}
    outputs = separator.separate(str(source), custom_output_names=names)
    actual = {(Path(p) if Path(p).is_absolute() else work / p).resolve() for p in outputs}
    expected = {(work / f"{name}.wav").resolve() for name in names.values()}
    if actual != expected or any(not p.is_file() for p in expected):
        raise StudioError("stem_output_mismatch", "模型输出与登记声部不一致，未发布分轨。",
                          details={"expected_stems": stems, "actual_file_count": len(actual)},
                          repair_actions=[{"action": "verify_model_stem_names"}])
    validated = []
    for stem, name in names.items():
        p = work / f"{name}.wav"
        info = sf.info(p)
        if info.frames != len(samples) or info.samplerate != rate or info.channels != samples.shape[1]:
            raise StudioError("stem_alignment_mismatch", "分轨长度/采样率/声道未对齐，未发布结果。",
                              details={"stem": stem, "frames": info.frames, "expected_frames": len(samples)})
        with sf.SoundFile(p) as audio:
            for block in audio.blocks(blocksize=65536, dtype="float32", always_2d=True):
                if not np.isfinite(block).all():
                    raise StudioError("invalid_stem_audio", "分轨含无效采样值。", details={"stem": stem})
        validated.append((stem, p))
    group = str(uuid4())
    operations, artifacts, records = [], [], []
    for stem, p in validated:
        asset_id = str(uuid4())
        relative = f"renders/{asset_id}.wav"
        p.replace(settings.resolve(relative, must_exist=False))
        asset = {"id": asset_id, "path": relative, "sample_rate": rate, "channels": samples.shape[1], "frames": len(samples),
                 "name": stem, "metadata": {"stem": stem, "stem_group": group, "source_asset_id": args["asset_id"],
                 "source_start_frame": args.get("start_frame", 0), "model_id": model["id"], "model_version": model["version"]}}
        operations.append({"type": "register_asset", "asset": asset})
        artifacts.append(relative)
        records.append({"stem": stem, "asset_id": asset_id})
    progress(1, "分轨输出已校验，等待应用到工程")
    return {"artifacts": artifacts, "stems": records, "stem_group": group, "proposed_operations": operations,
            "warnings": ["分离质量与串音尚需回听；声部名称来自模型登记，不代表转录或演奏真实性。"]}


def transcribe_notes(project, args, settings, progress):
    model, path = _model(args, settings, "basic_pitch")
    try:
        from basic_pitch.inference import predict
    except ImportError as exc:
        raise unavailable("basic_pitch", "工作站未安装 Basic Pitch 及其推理后端。", action="install_transcription_extra") from exc
    np, sf = _pcm_dependencies()
    samples, rate = read_audio(args.get("asset_id"), project, settings, args.get("start_frame", 0), args.get("frame_count"), max_frames=15_000_000)
    onset, frame = args.get("onset_threshold", .5), args.get("frame_threshold", .3)
    minimum = args.get("minimum_note_length_ms", 127.7)
    if any(type(v) not in (int, float) or not math.isfinite(v) for v in (onset, frame, minimum)) or not (0 < onset <= 1 and 0 < frame <= 1 and 10 <= minimum <= 2000):
        raise StudioError("invalid_transcription_threshold", "音符阈值须在 (0,1]，最短音符须在 10–2000ms。")
    work = _job_workspace(settings) / str(uuid4())
    work.mkdir()
    source = work / "source.wav"
    sf.write(source, samples, rate, subtype="FLOAT")
    progress(.1, "转录已选音频范围")
    _, midi, events = predict(str(source), model_or_model_path=str(path), onset_threshold=onset,
                             frame_threshold=frame, minimum_note_length=minimum, multiple_pitch_bends=False)
    if not events:
        raise StudioError("no_notes_detected", "已完成推理但未检测到音符。",
                          repair_actions=[{"action": "lower_threshold_or_use_isolated_pitched_stem"}])
    if len(events) > 100000:
        raise StudioError("note_budget_exceeded", "转录音符过多，请缩短范围。")
    tempo = TempoMap(project)
    start_tick = args.get("start_tick", 0)
    if type(start_tick) is not int or start_tick < 0:
        raise StudioError("invalid_start_tick", "工程起点须为非负 tick。")
    start_seconds = float(tempo.tick_to_seconds(start_tick))
    notes = []
    for begin, end, pitch, confidence, bends in events:
        values = (begin, end, confidence)
        if not all(math.isfinite(float(v)) for v in values) or end <= begin:
            raise StudioError("invalid_transcription_output", "转录后端返回无效音符。")
        tick = tempo.seconds_to_tick(start_seconds + float(begin))
        stop = tempo.seconds_to_tick(start_seconds + float(end))
        notes.append({"id": str(uuid4()), "pitch": int(pitch), "start_tick": tick,
                      "length_ticks": max(1, stop - tick), "velocity": max(1, min(127, round(float(confidence) * 127))),
                      "channel": 0, "metadata": {"confidence": float(confidence), "pitch_bend_contour": None if bends is None else [int(v) for v in bends]}})
    identity = str(uuid4())
    midi_path, csv_path = f"renders/{identity}.mid", f"renders/{identity}-notes.csv"
    midi.write(str(settings.resolve(midi_path, must_exist=False)))
    with settings.resolve(csv_path, must_exist=False).open("w", newline="") as output:
        writer = csv.writer(output)
        writer.writerow(["start_seconds", "end_seconds", "pitch", "confidence", "pitch_bends"])
        writer.writerows(events)
    # Keep the model's original MIDI incl. pitch bends, as well as the editable note view.
    # Imported event data cannot use upload-only paths; convert pretty_midi bends to the shared event schema here.
    midi_events = []
    for instrument in midi.instruments:
        for bend in instrument.pitch_bends:
            midi_events.append({"tick": tempo.seconds_to_tick(start_seconds + bend.time),
                                "message": {"type": "pitchwheel", "channel": 0, "pitch": bend.pitch, "time": 0}})
    track = {"id": str(uuid4()), "kind": "midi", "name": "音频转录", "notes": notes,
             "midi_events": midi_events, "instrument": {"backend": "builtin", "preset": "sine"},
             "metadata": {"source_asset_id": args["asset_id"], "model_id": model["id"], "source_start_frame": args.get("start_frame", 0)}}
    progress(1, "音符和 MIDI 已产出，等待人工校正")
    return {"artifacts": [midi_path, csv_path], "note_count": len(notes),
            "proposed_operations": [{"type": "add_track", "track": track}],
            "warnings": ["转录不是完整乐谱；混合音源和复音滑音仍需校正。"]}
