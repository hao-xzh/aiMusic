"""Non-destructive uploaded audio import and bounded PCM readers."""

from __future__ import annotations

from contextlib import contextmanager
from decimal import Decimal
from math import gcd
import os
from pathlib import Path
import re
import shutil
from typing import TYPE_CHECKING
from uuid import uuid4

from .capabilities import executable
from .errors import StudioError, unavailable
from .process import run
from .project import TempoMap
from .settings import Settings

if TYPE_CHECKING:
    from numpy import ndarray


_BLOCK_FRAMES = 32_768
_MAX_DURATION_SECONDS = 3_600
_MAX_PCM_BYTES = 1024**3
_MAX_MEMORY_BYTES = 128 * 1024**2
_MAX_BINS = 4_096
_WAV_MARGIN = 4 * 1024**2
_UPLOAD_PATH = re.compile(
    r"media/[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\.(wav|flac|mp3|m4a|aac|ogg|opus|mp4|aif|aiff|mid|midi)"
)
_INPUT_DEMUXERS = {
    ".wav": "wav", ".flac": "flac", ".mp3": "mp3", ".m4a": "mov", ".aac": "aac", ".ogg": "ogg",
    ".opus": "ogg", ".mp4": "mov",
    ".aif": "aiff", ".aiff": "aiff",
}


def _pcm_dependencies():
    try:
        import numpy as np
        import soundfile as sf
    except (ImportError, OSError) as exc:
        raise unavailable("soundfile", "读取 PCM 需要可用的 NumPy 和 SoundFile。", action="install_studio_dependencies") from exc
    return np, sf


def _int(value, field: str, minimum: int, maximum: int | None = None) -> int:
    if type(value) is not int or value < minimum or (maximum is not None and value > maximum):
        raise StudioError("invalid_audio_argument", "音频参数超出允许范围。",
                          details={"field": field, "minimum": minimum, "maximum": maximum},
                          repair_actions=[{"action": "correct_audio_arguments"}])
    return value


def _asset(asset_id: str, project: dict) -> dict:
    for asset in project["assets"]:
        if asset["id"] == asset_id:
            return asset
    raise StudioError("asset_not_found", "当前工程修订中没有该素材。",
                      details={"asset_id": asset_id if isinstance(asset_id, str) else None},
                      repair_actions=[{"action": "read_project_assets"}])


def asset_path(asset_id: str, project: dict, settings: Settings) -> Path:
    """Resolve a registered media or render file within the workstation data root."""
    relative = _asset(asset_id, project)["path"]
    folder = relative.split("/", 1)[0]
    resolved = settings.resolve(relative)
    if folder not in {"media", "renders"} or not resolved.is_relative_to(settings.data_root.resolve() / folder):
        raise StudioError("invalid_asset_path", "音频素材必须存放在工作站的媒体或渲染目录。",
                          repair_actions=[{"action": "reimport_asset"}])
    identity = _asset(asset_id, project).get("metadata", {}).get("file_identity")
    if identity:
        stat = resolved.stat()
        if identity.get("size") != stat.st_size or identity.get("mtime_ns") != stat.st_mtime_ns:
            raise StudioError("asset_file_changed", "素材文件已在工程外变更，请重新导入以建立新版本。",
                              details={"asset_id": asset_id}, repair_actions=[{"action": "reimport_asset"}])
    return resolved


@contextmanager
def _open_pcm(path: Path):
    _, sf = _pcm_dependencies()
    try:
        with sf.SoundFile(path, mode="r") as audio:
            yield audio
    except sf.LibsndfileError as exc:
        raise StudioError("pcm_read_failed", "无法读取音频的 PCM 数据。",
                          details={"filename": path.name, "backend_code": exc.code},
                          repair_actions=[{"action": "reimport_audio_or_check_file_integrity"}]) from exc


def _audio_info(audio) -> dict:
    return {"sample_rate": audio.samplerate, "channels": audio.channels, "frames": audio.frames}


def _registered_info(asset: dict, audio) -> dict:
    info = _audio_info(audio)
    if any(asset[key] != value for key, value in info.items()):
        raise StudioError("asset_format_changed", "素材文件的帧数、采样率或声道与工程登记不一致。",
                          details={"asset_id": asset["id"], "actual": info},
                          repair_actions=[{"action": "reimport_asset"}])
    _int(info["channels"], "channels", 1, 32)
    return info


def _read_block(audio, frames: int):
    np, _ = _pcm_dependencies()
    samples = audio.read(frames, dtype="float32", always_2d=True)
    if len(samples) != frames or not np.isfinite(samples).all():
        raise StudioError("invalid_pcm_data", "音频数据提前结束或包含非有限采样值。",
                          repair_actions=[{"action": "check_source_audio"}])
    return samples


def _frame_range(total: int, start_frame: int, frame_count: int | None) -> tuple[int, int]:
    start = _int(start_frame, "start_frame", 0, total - 1)
    count = total - start if frame_count is None else _int(frame_count, "frame_count", 1, total - start)
    return start, count


def read_audio(
    asset_id: str, project: dict, settings: Settings, start_frame: int = 0,
    frame_count: int | None = None, max_frames: int = 8_000_000,
) -> tuple[ndarray, int]:
    """Return the selected PCM as float32 [frames, channels], with a hard memory ceiling."""
    asset = _asset(asset_id, project)
    with _open_pcm(asset_path(asset_id, project, settings)) as audio:
        _registered_info(asset, audio)
        start, count = _frame_range(audio.frames, start_frame, frame_count)
        maximum = min(_int(max_frames, "max_frames", 1), _MAX_MEMORY_BYTES // (audio.channels * 4))
        if count > maximum:
            raise StudioError("audio_read_budget", "读取范围超过单次内存预算。",
                              details={"requested_frames": count, "maximum_frames": maximum},
                              repair_actions=[{"action": "reduce_frame_range"}])
        audio.seek(start)
        return _read_block(audio, count), audio.samplerate


def get_waveform(project: dict, args: dict, settings: Settings, progress) -> dict:
    asset_id = args.get("asset_id")
    asset = _asset(asset_id, project)
    requested = _int(args.get("bins", 512), "bins", 1, _MAX_BINS)
    np, _ = _pcm_dependencies()
    with _open_pcm(asset_path(asset_id, project, settings)) as audio:
        info = _registered_info(asset, audio)
        start, count = _frame_range(audio.frames, args.get("start_frame", 0), args.get("frame_count"))
        bin_count = min(requested, count)
        # Limit the response and block size for multichannel assets as well.
        if audio.channels > 2 and bin_count * audio.channels > _MAX_BINS * 2:
            raise StudioError("waveform_response_budget", "多声道波形的采样桶数量过多。",
                              details={"maximum_bins": _MAX_BINS * 2 // audio.channels},
                              repair_actions=[{"action": "reduce_waveform_bins"}])
        audio.seek(start)
        minimums, maximums = [], []
        for index in range(bin_count):
            remaining = (index + 1) * count // bin_count - index * count // bin_count
            low = np.full(audio.channels, np.inf, dtype=np.float32)
            high = np.full(audio.channels, -np.inf, dtype=np.float32)
            while remaining:
                take = min(remaining, _BLOCK_FRAMES)
                block = _read_block(audio, take)
                np.minimum(low, block.min(axis=0), out=low)
                np.maximum(high, block.max(axis=0), out=high)
                remaining -= take
            minimums.append(low.tolist())
            maximums.append(high.tolist())
            progress((index + 1) / bin_count, "读取波形")
        return {"asset_id": asset_id, "sample_rate": info["sample_rate"], "channels": info["channels"],
                "start_frame": start, "frame_count": count, "bins": bin_count, "min": minimums, "max": maximums}


def _check_pcm(info: dict):
    rate = _int(info["sample_rate"], "sample_rate", 1, 384_000)
    channels = _int(info["channels"], "channels", 1, 32)
    frames = _int(info["frames"], "frames", 1)
    if frames > rate * _MAX_DURATION_SECONDS or frames * channels * 4 > _MAX_PCM_BYTES:
        raise StudioError("audio_decode_budget", "解码后的音频超过时长或 PCM 大小预算。",
                          details={"maximum_seconds": _MAX_DURATION_SECONDS, "maximum_pcm_bytes": _MAX_PCM_BYTES},
                          repair_actions=[{"action": "split_source_audio"}])


def _check_output_budget(settings: Settings, frames: int, channels: int) -> None:
    settings.require_space(frames * channels * 4 + _WAV_MARGIN)


def _ffmpeg_wav(ffmpeg: str, source: Path, target: Path, byte_limit: int, settings: Settings,
                rate: int | None = None, channels: int | None = None) -> None:
    # Select a fixed input demuxer and disable MOV external data references.
    demuxer = _INPUT_DEMUXERS[source.suffix]
    argv = [ffmpeg, "-hide_banner", "-nostdin", "-v", "error", "-xerror", "-n",
            "-protocol_whitelist", "file", "-f", demuxer]
    if demuxer == "mov":
        argv.extend(["-enable_drefs", "0", "-use_absolute_path", "0"])
    argv.extend(["-i", str(source), "-map", "0:a:0", "-map_metadata", "-1", "-map_chapters", "-1",
                 "-t", str(_MAX_DURATION_SECONDS + 1), "-fs", str(byte_limit), "-c:a", "pcm_f32le"])
    if rate is not None:
        argv.extend(["-ar", str(rate), "-ac", str(channels)])
    run([*argv, "-f", "wav", str(target)], timeout=settings.job_timeout_seconds)
    if target.stat().st_size >= byte_limit:
        raise StudioError("audio_decode_budget", "解码达到 PCM 大小或磁盘预算，音频未导入。",
                          details={"maximum_output_bytes": byte_limit},
                          repair_actions=[{"action": "split_audio_or_free_disk_space"}])


def _native_convert(source: Path, output: Path, info: dict, rate: int, channels: int, frames: int, progress):
    np, sf = _pcm_dependencies()
    if info["channels"] > 2:
        raise unavailable("ffmpeg", "多声道混缩需要 FFmpeg。", action="configure_ffmpeg")
    needs_resample = info["sample_rate"] != rate
    if needs_resample:
        try:
            from scipy.signal import resample_poly
        except ImportError as exc:
            raise unavailable("scipy", "采样率转换需要 SciPy 或 FFmpeg。", action="install_scipy_or_configure_ffmpeg") from exc
        divisor = gcd(rate, info["sample_rate"])
        up, down = rate // divisor, info["sample_rate"] // divisor
        # SciPy holds the source, converted signal, and polyphase filter in memory.
        memory = 8 * (info["frames"] * (info["channels"] + channels) + frames * channels + 40 * max(up, down))
        if memory > _MAX_MEMORY_BYTES or max(up, down) > 4_096:
            raise unavailable("ffmpeg", "这次重采样超过本地 SciPy 的内存或滤波预算。", action="configure_ffmpeg")

    def convert_channels(block):
        if block.shape[1] == channels:
            return block
        if channels == 1:
            return block.mean(axis=1, dtype=np.float32, keepdims=True)
        return np.repeat(block, 2, axis=1)

    with _open_pcm(source) as audio, sf.SoundFile(
        output, mode="w", samplerate=rate, channels=channels, subtype="FLOAT", format="WAV",
    ) as writer:
        if needs_resample:
            samples = convert_channels(_read_block(audio, info["frames"]))
            writer.write(resample_poly(samples, up, down, axis=0))
        else:
            for start in range(0, info["frames"], _BLOCK_FRAMES):
                count = min(_BLOCK_FRAMES, info["frames"] - start)
                writer.write(convert_channels(_read_block(audio, count)))
                progress(0.2 + 0.65 * (start + count) / info["frames"], "转换 PCM")


def _placement(project: dict, args: dict) -> tuple[str | None, dict | None, int]:
    track_id = args.get("track_id")
    create_track = args.get("create_track", False)
    start = _int(args.get("start_tick", 0), "start_tick", 0)
    if type(create_track) is not bool or (create_track and track_id is not None):
        raise StudioError("invalid_import_track", "请选择现有音轨或创建新音轨。",
                          repair_actions=[{"action": "choose_one_track_target"}])
    if create_track:
        name = args.get("track_name", "导入音频")
        if not isinstance(name, str) or not name.strip() or len(name) > 200:
            raise StudioError("invalid_track_name", "新音轨名称必须为 1 到 200 个字符。",
                              repair_actions=[{"action": "correct_track_name"}])
        try:
            name.encode("utf-8")
        except UnicodeEncodeError as exc:
            raise StudioError("invalid_track_name", "新音轨名称必须是有效的 Unicode 文本。",
                              repair_actions=[{"action": "correct_track_name"}]) from exc
        track_id = str(uuid4())
        return track_id, {"type": "add_track", "track": {"id": track_id, "kind": "audio", "name": name}}, start
    if track_id is not None:
        if not isinstance(track_id, str) or not any(
            track["id"] == track_id and track["kind"] == "audio" for track in project["tracks"]
        ):
            raise StudioError("invalid_import_track", "指定的音轨不存在或不是音频轨。",
                              repair_actions=[{"action": "select_audio_track"}])
    elif "start_tick" in args or "track_name" in args:
        raise StudioError("missing_import_track", "指定放置位置或轨道名称时，需要选择导入音轨。",
                          repair_actions=[{"action": "select_or_create_audio_track"}])
    return track_id, None, start


def _job_workspace(settings: Settings) -> Path:
    workspace = os.environ.get("PIPO_STUDIO_JOB_DIR")
    root = settings.data_root.resolve()
    relative = Path(workspace).relative_to(root) if workspace else Path("tmp")
    path = settings.resolve(str(relative), must_exist=False)
    path.mkdir(parents=True, exist_ok=True)
    return path


def import_audio(project: dict, args: dict, settings: Settings, progress) -> dict:
    relative = args.get("path")
    match = _UPLOAD_PATH.fullmatch(relative) if isinstance(relative, str) else None
    if match is None:
        raise StudioError("invalid_upload_path", "音频导入必须引用工作站上传接口返回的 media 路径。",
                          repair_actions=[{"action": "upload_source_audio"}])
    extension = match[1]
    if extension in {"mid", "midi"}:
        raise StudioError("midi_requires_import_midi", "此文件是 MIDI，请使用 MIDI 导入。",
                          repair_actions=[{"action": "import_midi", "path": relative}])
    source = settings.resolve(relative)
    if source != settings.data_root.resolve() / relative:
        raise StudioError("invalid_upload_path", "上传素材路径不能通过符号链接重定向。",
                          repair_actions=[{"action": "upload_source_audio"}])
    size = source.stat().st_size
    if not 0 < size <= settings.max_upload_bytes:
        raise StudioError("invalid_audio_size", "源文件为空或超过上传大小限制。",
                          details={"bytes": size, "maximum_bytes": settings.max_upload_bytes},
                          repair_actions=[{"action": "upload_smaller_audio"}])
    rate = _int(project["sample_rate"], "sample_rate", 1, 384_000)
    channels = project["channels"]
    track_id, add_track, start_tick = _placement(project, args)
    ffmpeg = executable("ffmpeg")
    asset_id = str(uuid4())
    workspace = _job_workspace(settings)
    temporary = workspace / f"{asset_id}-converted.wav"
    native = workspace / f"{asset_id}-source.wav"
    asset_relative = f"media/{asset_id}.wav"
    destination = settings.resolve(asset_relative, must_exist=False)

    try:
        progress(0.05, "读取源音频信息")
        if extension in {"wav", "flac", "aif", "aiff"}:
            with _open_pcm(source) as audio:
                original = _audio_info(audio)
                expected = {"WAV", "WAVEX", "RF64"} if extension == "wav" else {
                    "FLAC" if extension == "flac" else "AIFF",
                }
                if audio.format not in expected:
                    raise StudioError("audio_container_mismatch", "音频容器与上传文件扩展名不符。",
                                      repair_actions=[{"action": "reexport_audio_with_correct_container"}])
                original.update(format=audio.format, subtype=audio.subtype)
            pcm_source = source
        else:
            if ffmpeg is None:
                raise unavailable("ffmpeg", "当前压缩格式需要 FFmpeg 解码。", action="configure_ffmpeg")
            available = shutil.disk_usage(workspace).free - settings.min_free_bytes
            limit = min(_MAX_PCM_BYTES, available - _WAV_MARGIN)
            if limit <= 0:
                raise StudioError("insufficient_disk_space", "作业目录的可用空间不足以解码音频。",
                                  repair_actions=[{"action": "free_unreferenced_cache_or_change_data_root"}])
            _ffmpeg_wav(ffmpeg, source, native, limit, settings)
            with _open_pcm(native) as audio:
                original = {**_audio_info(audio), "format": extension, "frame_basis": "decoded_pcm"}
            pcm_source = native

        _check_pcm(original)
        frames = (original["frames"] * rate + original["sample_rate"] - 1) // original["sample_rate"]
        _check_pcm({"sample_rate": rate, "channels": channels, "frames": frames})
        progress(0.25, "转换到工程采样率和声道")
        if pcm_source == native and original["sample_rate"] == rate and original["channels"] == channels:
            os.replace(native, temporary)
        else:
            _check_output_budget(settings, frames, channels)
            if ffmpeg:
                _ffmpeg_wav(ffmpeg, pcm_source, temporary, frames * channels * 4 + _WAV_MARGIN, settings, rate, channels)
            else:
                _native_convert(pcm_source, temporary, original, rate, channels, frames, progress)

        with _open_pcm(temporary) as audio:
            decoded = _audio_info(audio)
            for start in range(0, audio.frames, _BLOCK_FRAMES):
                _read_block(audio, min(_BLOCK_FRAMES, audio.frames - start))
        _check_pcm(decoded)
        if decoded["sample_rate"] != rate or decoded["channels"] != channels or abs(decoded["frames"] - frames) > 1:
            raise StudioError("audio_conversion_mismatch", "转换结果与预计的工程音频格式或帧数不符。",
                              details={"actual": decoded, "expected_frames": frames},
                              repair_actions=[{"action": "check_decoder_or_reexport_source"}])

        display_name = args.get("name", "导入音频")
        if not isinstance(display_name, str) or not display_name.strip() or len(display_name) > 200:
            raise StudioError("invalid_asset_name", "素材名称需要 1–200 个字符。")
        asset = {"id": asset_id, "path": asset_relative, "name": display_name.strip(), **decoded,
                 "metadata": {"original": {**original, "path": relative, "bytes": size}}}
        operations = [{"type": "register_asset", "asset": asset}]
        if add_track is not None:
            operations.append(add_track)
        if track_id is not None:
            tempo = TempoMap(project)
            end = tempo.seconds_to_tick(tempo.tick_to_seconds(start_tick) + Decimal(decoded["frames"]) / rate)
            operations.append({"type": "add_clip", "track_id": track_id, "clip": {
                "id": str(uuid4()), "asset_id": asset_id, "start_tick": start_tick,
                "length_ticks": max(1, end - start_tick), "source_start_frame": 0,
                "source_frame_count": decoded["frames"],
            }})
        os.replace(temporary, destination)
        stat = destination.stat()
        asset["metadata"]["file_identity"] = {"size": stat.st_size, "mtime_ns": stat.st_mtime_ns}
        progress(1, "音频已解码，等待应用工程操作")
        return {"asset": asset, "artifacts": [asset_relative], "proposed_operations": operations}
    finally:
        temporary.unlink(missing_ok=True)
        native.unlink(missing_ok=True)
