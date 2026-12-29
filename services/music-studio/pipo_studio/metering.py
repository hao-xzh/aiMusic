"""PCM meters and non-destructive two-pass EBU R128 mastering."""

from __future__ import annotations

import json
import math
import os
from contextlib import suppress
from pathlib import Path
import re
from uuid import uuid4

from .capabilities import executable
from .errors import StudioError, unavailable
from .media import (
    _BLOCK_FRAMES, _asset, _audio_info, _check_pcm, _frame_range, _int,
    _job_workspace, _open_pcm, _pcm_dependencies, _read_block, _registered_info, asset_path,
)
from .process import run
from .settings import Settings


_WAV_FORMATS = {"WAV", "WAVEX", "RF64"}
_WAV_MARGIN = 4 * 1024**2
_LOUDNORM_JSON = re.compile(r'\{\s*"input_i"\s*:')
_WAV_ENCODERS = {16: ("pcm_s16le", "s16", "PCM_16"), 24: ("pcm_s24le", "s32", "PCM_24")}
_DITHER_METHODS = {"none", "rectangular", "triangular", "triangular_hp"}
_MEASURED_RANGES = {
    "input_i": (-99.0, 0.0),
    "input_tp": (-99.0, 99.0),
    "input_lra": (0.0, 99.0),
    "input_thresh": (-99.0, 0.0),
    "target_offset": (-99.0, 99.0),
}


def _number(value, field: str, minimum: float, maximum: float) -> float:
    if type(value) not in (float, int) or not minimum <= value <= maximum:
        raise StudioError("invalid_metering_argument", "计量或母带参数超出允许范围。",
                          details={"field": field, "minimum": minimum, "maximum": maximum},
                          repair_actions=[{"action": "correct_metering_arguments"}])
    return float(value)


def _resolve_input(project: dict, args: dict, settings: Settings) -> tuple[Path, dict | None]:
    asset_id, render = args.get("asset_id"), args.get("path")
    if (asset_id is None) == (render is None):
        raise StudioError("invalid_metering_source", "请指定一个工程素材 asset_id 或一个工作站渲染 WAV 路径。",
                          repair_actions=[{"action": "choose_one_audio_source"}])
    if asset_id is not None:
        asset = _asset(asset_id, project)
        return asset_path(asset_id, project, settings), asset
    if (not isinstance(render, str) or not render.startswith("renders/") or "\\0" in render or "\\\\" in render
            or any(part in {"", ".", ".."} for part in render.split("/"))):
        raise StudioError("invalid_metering_source", "直接路径必须是工作站返回的 renders/... WAV。",
                          repair_actions=[{"action": "use_workstation_render_path"}])
    path = settings.resolve(render)
    if path != settings.data_root.resolve() / render:
        raise StudioError("invalid_metering_source", "渲染路径不能通过符号链接重定向。",
                          repair_actions=[{"action": "use_workstation_render_path"}])
    return path, None


def _canonical_audio_path(path: Path, settings: Settings) -> Path:
    root = settings.data_root.resolve()
    path = Path(path)
    if not path.is_absolute():
        path = settings.resolve(str(path))
    resolved = path.resolve()
    if (resolved != path or resolved.suffix.lower() != ".wav" or not resolved.is_file()
            or not any(resolved.is_relative_to(root / directory) for directory in ("media", "renders"))):
        raise StudioError("invalid_metering_source", "计量输入必须是工作站媒体或渲染目录内的真实 WAV 文件。",
                          repair_actions=[{"action": "select_or_render_pcm_wav"}])
    return resolved


def _identity(path: Path) -> dict:
    stat = path.stat()
    return {"size": stat.st_size, "mtime_ns": stat.st_mtime_ns}


def _verify_source(path: Path, identity: dict) -> None:
    try:
        unchanged = _identity(path) == identity
    except FileNotFoundError:
        unchanged = False
    if not unchanged:
        raise StudioError("metering_source_changed", "计量期间输入音频已变更或删除，请重新选择稳定版本。",
                          repair_actions=[{"action": "reselect_audio_source"}])


def _ffmpeg(settings: Settings) -> tuple[str, dict]:
    binary = executable("ffmpeg")
    if not binary:
        raise unavailable("ffmpeg", "响度和真峰值计量需要 FFmpeg loudnorm。", action="configure_ffmpeg")
    output = run([binary, "-version"], timeout=min(15, settings.job_timeout_seconds))
    version = re.search(r"^ffmpeg version (\S+)", output, re.MULTILINE)
    if version is None:
        raise StudioError("ffmpeg_identity_unavailable", "配置的 FFmpeg 没有返回有效的版本信息。",
                          repair_actions=[{"action": "verify_ffmpeg_installation"}])
    # Retain build features without exposing build-machine prefix paths.
    configuration = next((line for line in output.splitlines() if line.startswith("configuration:")), "")
    flags = re.findall(r"(?:--enable-|--disable-)[a-zA-Z0-9_+-]+", configuration)
    return binary, {"name": "ffmpeg", "version": version[1], "configuration_flags": flags[:64],
                    "filter": "loudnorm", "analysis_sample_rate_hz": 192_000}


def _frame_filter(start: int, count: int) -> str:
    return f"atrim=start_sample={start}:end_sample={start + count},asetpts=PTS-STARTPTS"


def _ffmpeg_input(binary: str, path: Path) -> list[str]:
    return [binary, "-hide_banner", "-nostdin", "-loglevel", "info", "-nostats", "-xerror",
            "-protocol_whitelist", "file", "-f", "wav", "-i", str(path), "-map", "0:a:0",
            "-map_metadata", "-1", "-map_chapters", "-1"]


def _loudnorm_json(output: str) -> dict:
    matches = list(_LOUDNORM_JSON.finditer(output))
    if matches:
        try:
            return json.JSONDecoder().raw_decode(output[matches[-1].start():])[0]
        except ValueError:
            pass
    raise StudioError("loudnorm_report_missing", "FFmpeg 没有返回可解析的响度测量结果。",
                      repair_actions=[{"action": "verify_ffmpeg_loudnorm_support"}])


def _levels(report: dict, names: tuple[str, ...], *, unmeasurable: bool = False, details: dict | None = None) -> dict:
    result = {}
    for name in names:
        raw = report.get(name)
        try:
            value = float(raw) if type(raw) in (str, int, float) else math.nan
        except (ValueError, OverflowError):
            value = math.nan
        if not math.isfinite(value):
            code = "loudness_not_measurable" if unmeasurable and value == -math.inf else "invalid_loudnorm_report"
            message = ("该区间的信号不足以得到有限的响度或真峰值读数。"
                       if code == "loudness_not_measurable" else "FFmpeg 返回了缺失或非有限的计量读数。")
            raise StudioError(code, message, details={"field": name, **(details or {})},
                              repair_actions=[{"action": "choose_audible_range_or_check_ffmpeg"}])
        result[name] = value
    return result


def _dbfs(amplitude: float) -> float | None:
    return 20 * math.log10(amplitude) if amplitude > 0 else None


def _scan_pcm(path: Path, asset: dict | None, start_frame: int, frame_count: int | None,
              threshold_dbfs: float, minimum_silence_seconds: float) -> dict:
    np, _ = _pcm_dependencies()
    with _open_pcm(path) as audio:
        if audio.format not in _WAV_FORMATS:
            raise StudioError("audio_container_mismatch", "计量输入扩展名与 WAV 容器不符。",
                              repair_actions=[{"action": "reexport_audio_with_correct_container"}])
        if audio.frames <= 0:
            raise StudioError("empty_metering_audio", "音频文件没有可计量的 PCM 帧。",
                              repair_actions=[{"action": "choose_nonempty_audio"}])
        info = _registered_info(asset, audio) if asset is not None else _audio_info(audio)
        _check_pcm(info)
        rate, channels = info["sample_rate"], info["channels"]
        if channels not in (1, 2) or not 8000 <= rate <= 192000:
            raise StudioError("unsupported_metering_format", "计量仅支持 8–192 kHz 的单声道或双声道 WAV。",
                              details={"sample_rate": rate, "channels": channels},
                              repair_actions=[{"action": "render_mono_or_stereo_wav"}])
        start, count = _frame_range(audio.frames, start_frame, frame_count)
        audio.seek(start)
        mean = np.zeros(channels, dtype=np.float64)
        energy = np.zeros(channels, dtype=np.float64)
        peak = np.zeros(channels, dtype=np.float64)
        centered_energy = np.zeros(channels, dtype=np.float64)
        covariance = 0.0
        silence_frames = 0
        silence_count = 0
        silence_examples = []
        pending_quiet = None
        quiet_amplitude = 10 ** (threshold_dbfs / 20)
        minimum_quiet_frames = math.ceil(minimum_silence_seconds * rate)

        def add_quiet_runs(starts, ends):
            nonlocal silence_frames, silence_count
            lengths = ends - starts
            valid = np.flatnonzero(lengths >= minimum_quiet_frames)
            silence_count += len(valid)
            silence_frames += int(lengths[valid].sum())
            for index in valid[:max(0, 16 - len(silence_examples))]:
                silence_examples.append({"start_frame": start + int(starts[index]), "frame_count": int(lengths[index])})

        for offset in range(0, count, _BLOCK_FRAMES):
            samples = _read_block(audio, min(_BLOCK_FRAMES, count - offset)).astype(np.float64)
            block_mean = samples.mean(axis=0)
            centered = samples - block_mean
            delta = block_mean - mean
            merge_weight = offset * len(samples) / (offset + len(samples))
            mean += delta * (len(samples) / (offset + len(samples)))
            energy += np.square(samples).sum(axis=0)
            centered_energy += np.square(centered).sum(axis=0) + np.square(delta) * merge_weight
            if channels == 2:
                covariance += float(np.dot(centered[:, 0], centered[:, 1]) + delta[0] * delta[1] * merge_weight)

            absolute = np.abs(samples)
            peak = np.maximum(peak, absolute.max(axis=0))
            quiet = absolute.max(axis=1) <= quiet_amplitude
            edges = np.flatnonzero(quiet != np.r_[pending_quiet is not None, quiet[:-1]])
            begins = edges[quiet[edges]] + offset
            ends = edges[~quiet[edges]] + offset
            if pending_quiet is not None:
                begins = np.r_[pending_quiet, begins]
            pending_quiet = int(begins[-1]) if len(begins) > len(ends) else None
            add_quiet_runs(begins[:len(ends)], ends)

        if pending_quiet is not None:
            add_quiet_runs(np.array([pending_quiet]), np.array([count]))

        correlation = None
        if channels == 2 and np.all(centered_energy > 0):
            correlation = max(-1.0, min(1.0, covariance / math.sqrt(float(centered_energy[0] * centered_energy[1]))))
        return {
            "format": {**info, "container": audio.format, "subtype": audio.subtype},
            "range": {"start_frame": start, "end_frame_exclusive": start + count, "frame_count": count,
                      "start_seconds": start / rate, "duration_seconds": count / rate},
            "rms_dbfs": _dbfs(math.sqrt(float(energy.sum()) / (channels * count))),
            "rms_per_channel_dbfs": [_dbfs(math.sqrt(float(value) / count)) for value in energy],
            "sample_peak_per_channel_dbfs": [_dbfs(float(value)) for value in peak],
            "dc_offset_per_channel_full_scale": mean.tolist(),
            "stereo_correlation": correlation,
            "silence": {"threshold_dbfs": threshold_dbfs, "minimum_run_seconds": minimum_silence_seconds,
                        "frames": silence_frames, "seconds": silence_frames / rate, "fraction": silence_frames / count,
                        "run_count": silence_count, "first_runs": silence_examples,
                        "method": "all_channels_peak_below_or_equal_threshold"},
        }


def _measure(path: Path, source: dict, asset: dict | None, settings: Settings, binary: str, backend: dict,
             *, start_frame: int, frame_count: int | None, silence_threshold_dbfs: float,
             silence_min_seconds: float, target: str = "") -> tuple[dict, dict]:
    identity = _identity(path)
    registered_identity = asset.get("metadata", {}).get("file_identity") if asset else None
    if registered_identity and any(registered_identity.get(key) != value for key, value in identity.items()):
        raise StudioError("asset_file_changed", "素材文件已在工程外变更，请重新导入以建立新版本。",
                          details={"asset_id": asset["id"]}, repair_actions=[{"action": "reimport_asset"}])
    if not identity["size"]:
        raise StudioError("empty_metering_audio", "音频文件为空。",
                          details={"source": source}, repair_actions=[{"action": "choose_nonempty_audio"}])
    measurement = _scan_pcm(path, asset, start_frame, frame_count, silence_threshold_dbfs, silence_min_seconds)
    frame_range = measurement["range"]
    filters = f"{_frame_filter(frame_range['start_frame'], frame_range['frame_count'])},loudnorm={target}linear=false:print_format=json"
    output = run([*_ffmpeg_input(binary, path), "-af", filters, "-f", "null", "-"],
                 timeout=settings.job_timeout_seconds)
    _verify_source(path, identity)
    raw = _loudnorm_json(output)
    source = {**source, "file_identity": identity}
    levels = _levels(raw, ("input_i", "input_tp", "input_lra", "input_thresh"), unmeasurable=True,
                     details={"source": source, "range": frame_range, "silence": measurement["silence"]})
    measurement.update(source=source, backend=backend, integrated_lufs=levels["input_i"],
                       true_peak_dbtp=levels["input_tp"], loudness_range_lu=levels["input_lra"],
                       loudness_gate_lufs=levels["input_thresh"])
    if frame_range["duration_seconds"] < 3:
        measurement["warnings"] = ["选区不足三秒，响度范围缺少完整的短时响度窗口。"]
    return measurement, raw


def measure_path(path: Path, settings: Settings, *, start_frame: int = 0, frame_count: int | None = None,
                 silence_threshold_dbfs: float = -60.0, silence_min_seconds: float = 0.2, progress=None) -> dict:
    """Measure a local workstation media/render WAV, using source-frame bounds."""
    canonical = _canonical_audio_path(path, settings)
    return _measure_source(canonical, None, settings, start_frame=start_frame, frame_count=frame_count,
                           silence_threshold_dbfs=silence_threshold_dbfs,
                           silence_min_seconds=silence_min_seconds, progress=progress)


def _measure_source(path: Path, asset: dict | None, settings: Settings, *, start_frame: int, frame_count: int | None,
                    silence_threshold_dbfs: float, silence_min_seconds: float, progress) -> dict:
    threshold = _number(silence_threshold_dbfs, "silence_threshold_dbfs", -120, -20)
    minimum = _number(silence_min_seconds, "silence_min_seconds", 0.01, 30)
    binary, backend = _ffmpeg(settings)
    if progress is not None:
        progress(0.1, "分块计量 PCM 和 EBU R128 响度")
    source = {"path": str(path.relative_to(settings.data_root.resolve())), "asset_id": asset["id"] if asset else None}
    measurement, _ = _measure(path, source, asset, settings, binary, backend,
                              start_frame=start_frame, frame_count=frame_count,
                              silence_threshold_dbfs=threshold, silence_min_seconds=minimum)
    if progress is not None:
        progress(1, "音频计量完成")
    return measurement


def measure_audio(project: dict, args: dict, settings: Settings, progress) -> dict:
    path, asset = _resolve_input(project, args, settings)
    measurement = _measure_source(
        _canonical_audio_path(path, settings), asset, settings, start_frame=args.get("start_frame", 0),
        frame_count=args.get("frame_count"), silence_threshold_dbfs=args.get("silence_threshold_dbfs", -60),
        silence_min_seconds=args.get("silence_min_seconds", 0.2), progress=progress,
    )
    return {"measurement": measurement}


def normalize_master(project: dict, args: dict, settings: Settings, progress) -> dict:
    target_i = _number(args.get("target_lufs"), "target_lufs", -70, -5)
    target_tp = _number(args.get("target_true_peak_dbtp"), "target_true_peak_dbtp", -9, 0)
    target_lra = _number(args.get("target_lra_lu"), "target_lra_lu", 1, 50)
    threshold = _number(args.get("silence_threshold_dbfs", -60), "silence_threshold_dbfs", -120, -20)
    minimum = _number(args.get("silence_min_seconds", 0.2), "silence_min_seconds", 0.01, 30)
    depth = args.get("bit_depth", 24)
    dither = args.get("dither", "triangular")
    prefer_linear = args.get("prefer_linear", True)
    if type(depth) is not int or depth not in _WAV_ENCODERS:
        raise StudioError("invalid_master_bit_depth", "母带 WAV 位深必须为 16 或 24。",
                          repair_actions=[{"action": "select_supported_pcm_bit_depth"}])
    if not isinstance(dither, str) or dither not in _DITHER_METHODS or type(prefer_linear) is not bool:
        raise StudioError("invalid_master_mode", "抖动方法或线性归一化选项无效。",
                          repair_actions=[{"action": "correct_master_mode"}])
    requested_rate = args.get("sample_rate")
    if requested_rate is not None:
        _int(requested_rate, "sample_rate", 8000, 192000)
    path, asset = _resolve_input(project, args, settings)
    path = _canonical_audio_path(path, settings)
    binary, backend = _ffmpeg(settings)
    source = {"path": str(path.relative_to(settings.data_root.resolve())), "asset_id": asset["id"] if asset else None}
    # loudnorm limits at its internal rate; final resampling can create higher
    # inter-sample peaks. Leave headroom and still verify the requested ceiling.
    limiter_ceiling = max(-9.0, target_tp - 0.3)
    target = f"I={target_i}:TP={limiter_ceiling}:LRA={target_lra}:"
    progress(0.08, "第一遍：测量输入响度、真峰值与动态")
    before, raw = _measure(path, source, asset, settings, binary, backend, start_frame=args.get("start_frame", 0),
                           frame_count=args.get("frame_count"), silence_threshold_dbfs=threshold,
                           silence_min_seconds=minimum, target=target)
    measured = _levels(raw, tuple(_MEASURED_RANGES))
    invalid = [key for key, (low, high) in _MEASURED_RANGES.items() if not low <= measured[key] <= high]
    if invalid:
        raise StudioError("loudnorm_input_out_of_range", "第一遍读数超出 FFmpeg 双遍归一化可接受的范围。",
                          details={"fields": {key: measured[key] for key in invalid}, "source": before["source"]},
                          repair_actions=[{"action": "select_audible_range_or_adjust_source_gain"}])
    source_rate = before["format"]["sample_rate"]
    rate = requested_rate if requested_rate is not None else source_rate
    channels = before["format"]["channels"]
    selected = before["range"]
    expected_frames = (selected["frame_count"] * rate + source_rate - 1) // source_rate
    _check_pcm({"sample_rate": rate, "channels": channels, "frames": expected_frames})
    byte_limit = expected_frames * channels * (depth // 8) + _WAV_MARGIN
    settings.require_space(byte_limit)
    encoder, sample_format, subtype = _WAV_ENCODERS[depth]
    measured_options = (f"measured_I={measured['input_i']}:measured_TP={measured['input_tp']}:"
                        f"measured_LRA={measured['input_lra']}:measured_thresh={measured['input_thresh']}:"
                        f"offset={measured['target_offset']}")
    filters = (f"{_frame_filter(selected['start_frame'], selected['frame_count'])},"
               f"loudnorm={target}{measured_options}:linear={'true' if prefer_linear else 'false'}:print_format=json,"
               f"aresample={rate}:osf={sample_format}:output_sample_bits={depth}:dither_method={dither}")
    artifact_id = str(uuid4())
    relative = f"renders/master-{artifact_id}/master.wav"
    destination = settings.resolve(relative, must_exist=False)
    if destination != settings.data_root.resolve() / relative:
        raise StudioError("invalid_artifact_path", "母带输出目录不能通过符号链接重定向。")
    temporary = _job_workspace(settings) / f"master-{artifact_id}.wav"

    try:
        _verify_source(path, before["source"]["file_identity"])
        progress(0.45, "第二遍：执行归一化、真峰值控制与 PCM 编码")
        output = run([*_ffmpeg_input(binary, path), "-n", "-af", filters, "-c:a", encoder, "-fs", str(byte_limit),
                      "-f", "wav", str(temporary)], timeout=settings.job_timeout_seconds)
        processing_mode = _loudnorm_json(output).get("normalization_type")
        if processing_mode not in ("linear", "dynamic"):
            raise StudioError("loudnorm_mode_unavailable", "FFmpeg 没有返回实际使用的归一化模式。",
                              repair_actions=[{"action": "verify_ffmpeg_loudnorm_support"}])
        if temporary.stat().st_size >= byte_limit:
            raise StudioError("master_output_budget", "母带编码达到文件大小预算，无法确认文件完整。",
                              repair_actions=[{"action": "reduce_frame_range"}])
        _verify_source(path, before["source"]["file_identity"])
        progress(0.78, "复测实际编码文件的响度、真峰值与格式")
        after, _ = _measure(temporary, {"path": relative, "asset_id": artifact_id}, None, settings, binary, backend,
                            start_frame=0, frame_count=None, silence_threshold_dbfs=threshold,
                            silence_min_seconds=minimum)
        actual = after["format"]
        if (actual["sample_rate"] != rate or actual["channels"] != channels or actual["subtype"] != subtype
                or abs(actual["frames"] - expected_frames) > 1):
            raise StudioError("master_format_mismatch", "编码后 WAV 的格式或帧数不符合请求。",
                              details={"actual": actual, "expected_frames": expected_frames,
                                       "expected_rate": rate, "expected_channels": channels, "expected_subtype": subtype},
                              repair_actions=[{"action": "verify_ffmpeg_pcm_output"}])
        loudness_delta = after["integrated_lufs"] - target_i
        peak_over = after["true_peak_dbtp"] - target_tp
        lra_over = after["loudness_range_lu"] - target_lra
        verification = {"loudness_delta_lu": loudness_delta, "true_peak_over_ceiling_db": peak_over,
                        "lra_over_ceiling_lu": lra_over, "loudness_tolerance_lu": 0.5,
                        "true_peak_readout_tolerance_db": 0.005, "lra_tolerance_lu": 0.5}
        if abs(loudness_delta) > 0.5 or peak_over > 0.005 or lra_over > 0.5:
            raise StudioError("master_target_missed", "编码后复测未达到母带响度、真峰值或动态约束，候选未发布。",
                              details={"source": before["source"], "verification": verification,
                                       "actual_lufs": after["integrated_lufs"], "actual_dbtp": after["true_peak_dbtp"],
                                       "actual_lra_lu": after["loudness_range_lu"], "normalization_mode": processing_mode},
                              repair_actions=[{"action": "adjust_master_targets_or_source_dynamics"}])

        processing = {"target_lufs": target_i, "target_true_peak_dbtp": target_tp, "target_lra_lu": target_lra,
                      "limiter_ceiling_dbtp": limiter_ceiling, "resampling_headroom_db": target_tp - limiter_ceiling,
                      "sample_rate": rate, "bit_depth": depth, "dither": dither, "prefer_linear": prefer_linear,
                      "normalization_mode": processing_mode, "passes": 2,
                      "loudness_change_lu": after["integrated_lufs"] - before["integrated_lufs"],
                      "true_peak_change_db": after["true_peak_dbtp"] - before["true_peak_dbtp"],
                      "lra_change_lu": after["loudness_range_lu"] - before["loudness_range_lu"]}
        _verify_source(path, before["source"]["file_identity"])
        try:
            destination.parent.mkdir(exist_ok=False)
        except FileExistsError as error:
            raise StudioError("master_output_conflict", "母带输出位置已存在，原文件未被覆盖。",
                              repair_actions=[{"action": "retry_with_new_output_identity"}]) from error
        except OSError as error:
            raise StudioError("master_output_directory_failed", "无法创建新的母带输出目录。",
                              details={"errno": error.errno},
                              repair_actions=[{"action": "verify_render_directory_permissions"}]) from error
        try:
            os.replace(temporary, destination)
        except OSError as error:
            with suppress(OSError):
                destination.parent.rmdir()
            raise StudioError("master_publish_failed", "母带通过复测但写入成品目录失败。",
                              details={"errno": error.errno},
                              repair_actions=[{"action": "verify_render_storage_and_permissions"}]) from error
        derived = {"id": artifact_id, "path": relative, "sample_rate": rate, "channels": channels,
                   "frames": actual["frames"], "metadata": {"file_identity": after["source"]["file_identity"],
                   "mastering": {"source": before["source"], "range": selected, "processing": processing,
                                 "verification": verification, "before": before, "after": after}}}
        progress(1, "母带复测通过并已保存，等待应用工程变更")
        return {"asset": derived, "artifacts": [relative], "before": before, "after": after,
                "processing": processing, "verification": verification,
                "proposed_operations": [{"type": "register_asset", "asset": derived}]}
    finally:
        temporary.unlink(missing_ok=True)
