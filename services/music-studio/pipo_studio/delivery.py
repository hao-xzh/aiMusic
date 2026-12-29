"""Version comparisons, portable project archives and explicit delivery manifests."""
from __future__ import annotations

from copy import deepcopy
import base64
import json
from pathlib import Path, PurePosixPath
import shutil
from uuid import uuid4
import zipfile

from .audio_edit import publish_audio, integer
from .errors import StudioError
from .media import _asset, asset_path, read_audio
from .metering import measure_path, normalize_master
from .midi import export_midi
from .project import validate_project, apply_operations
from .render import render_song


def compare_versions(project, args, settings, progress):
    ids = args.get("asset_ids", [])
    if not isinstance(ids, list) or not 2 <= len(ids) <= 4 or len(set(ids)) != len(ids):
        raise StudioError("invalid_comparison", "请选择 2–4 个不同音频版本。")
    assets = [_asset(key, project) for key in ids]
    if len({(a["sample_rate"], a["channels"]) for a in assets}) != 1:
        raise StudioError("comparison_format_mismatch", "比较版本须具有一致采样率和声道，请先统一格式。")
    start = integer(args.get("start_frame", 0), "start_frame", 0, min(a["frames"] for a in assets) - 1)
    count = integer(args.get("frame_count", min(a["frames"] for a in assets) - start), "frame_count", 1, min(a["frames"] for a in assets) - start)
    measurements = [measure_path(asset_path(a["id"], project, settings), settings, start_frame=start, frame_count=count) for a in assets]
    target = min(m["integrated_lufs"] for m in measurements)
    # Reduce the common target further if necessary to avoid raising any matched sample peak.
    gains = [target - m["integrated_lufs"] for m in measurements]
    outputs, artifacts, operations = [], [], []
    for index, (asset, gain) in enumerate(zip(assets, gains)):
        samples, rate = read_audio(asset["id"], project, settings, start, count, max_frames=30_000_000)
        samples *= 10 ** (gain / 20)
        rendered = publish_audio(samples, rate, settings, name=f"A/B {chr(65 + index)}", metadata={"comparison_source": asset["id"],
                                 "source_start_frame": start, "frame_count": count, "gain_db": gain, "matched_target_lufs": target})
        artifacts += rendered["artifacts"]
        operations += rendered["proposed_operations"]
        outputs.append({"label": chr(65 + index), "source_asset_id": asset["id"], "asset_id": rendered["asset"]["id"],
                        "path": rendered["asset"]["path"], "gain_db": gain, "measurement": measurements[index]})
        progress((index + 1) / len(assets), "已生成等响版本")
    return {"versions": outputs, "comparison_id": str(uuid4()), "target_lufs": target, "artifacts": artifacts,
            "proposed_operations": operations, "preferred_version": None, "listening_verified": False}


def archive_project(project, args, settings, progress):
    snapshot = deepcopy(project)
    media = {}
    for asset in project["assets"]:
        path = asset_path(asset["id"], project, settings)
        media[asset["path"]] = path
    # Inline validated preset state; never copy plugin binaries or model directories.
    def collect(value):
        if isinstance(value, dict):
            preset = value.get("preset_path")
            if preset:
                from .effects import _preset_bytes, _registry
                plugin = _registry(settings).get(value.get("plugin_id"))
                if plugin is None:
                    raise StudioError("preset_plugin_unregistered", "需先登记对应插件，才能验证并收集预设。")
                plugin_format = "vst3" if Path(plugin["path"]).suffix.lower() == ".vst3" else "au"
                data = _preset_bytes(value, plugin_format, settings)
                value["preset_data"] = base64.b64encode(data).decode("ascii")
                del value["preset_path"]
            for child in value.values():
                collect(child)
        elif isinstance(value, list):
            for child in value:
                collect(child)
    collect(snapshot["tracks"])
    size = sum(p.stat().st_size for p in media.values())
    if size > 4 * 1024**3:
        raise StudioError("archive_budget_exceeded", "当前归档最多 4GiB 媒体。")
    settings.require_space(size)
    identity = str(uuid4())
    relative = f"renders/{identity}-project.zip"
    temporary = settings.data_root / "tmp" / f"{identity}.zip"
    manifest = {"format": "pipo-studio-project", "version": 1, "project_id": project["id"], "revision": project["revision"],
                "media": list(media), "excluded": ["plugin_binaries", "models", "workstation_credentials"],
                "restoration": "Install matching plugins or use valid frozen tracks. No model/plugin license is transferred."}
    try:
        with zipfile.ZipFile(temporary, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=1) as archive:
            archive.writestr("project.json", json.dumps(snapshot, ensure_ascii=False, allow_nan=False))
            archive.writestr("manifest.json", json.dumps(manifest, ensure_ascii=False))
            for index, (name, path) in enumerate(media.items()):
                archive.write(path, "content/" + name)
                progress((index + 1) / max(1, len(media)), "收集工程媒体")
        temporary.replace(settings.resolve(relative, must_exist=False))
    finally:
        temporary.unlink(missing_ok=True)
    return {"artifacts": [relative], "manifest": manifest, "media_bytes": size}


def restore_project(project, args, settings, progress):
    if project["tracks"] or project["assets"]:
        raise StudioError("restore_target_not_empty", "归档恢复须使用空工程，避免覆盖现有作品。")
    path = args.get("path", "")
    if not isinstance(path, str) or path.split("/", 1)[0] not in {"media", "renders"} or not path.endswith(".zip"):
        raise StudioError("invalid_archive_path", "请选择已上传的工程 ZIP。")
    source = settings.resolve(path)
    mapping = {}
    folder = f"renders/{uuid4()}-restored"
    with zipfile.ZipFile(source) as archive:
        entries = archive.infolist()
        if len(entries) > 10000 or sum(e.file_size for e in entries) > 4 * 1024**3 or len({e.filename for e in entries}) != len(entries):
            raise StudioError("archive_budget_exceeded", "归档存在重复条目或超出文件/容量预算。")
        for entry in entries:
            parts = PurePosixPath(entry.filename)
            if parts.is_absolute() or ".." in parts.parts or "\\" in entry.filename or (entry.external_attr >> 16) & 0o170000 == 0o120000:
                raise StudioError("unsafe_archive_entry", "归档包含不安全路径或符号链接。")
        by_name = {e.filename: e for e in entries}
        if not {"manifest.json", "project.json"} <= by_name.keys() or by_name["project.json"].file_size > 32 * 1024**2:
            raise StudioError("invalid_project_archive", "归档缺少有效工程清单。")
        manifest = json.loads(archive.read("manifest.json"))
        if manifest.get("format") != "pipo-studio-project" or manifest.get("version") != 1:
            raise StudioError("unsupported_project_archive", "不支持此工程归档版本。")
        snapshot = validate_project(json.loads(archive.read("project.json")))
        if (snapshot["sample_rate"], snapshot["channels"]) != (project["sample_rate"], project["channels"]):
            raise StudioError("restore_format_mismatch", "空工程采样率和声道须与归档一致。", details={"sample_rate": snapshot["sample_rate"], "channels": snapshot["channels"]})
        files = manifest.get("media", [])
        if not isinstance(files, list) or any(not isinstance(name, str) or "content/" + name not in by_name for name in files):
            raise StudioError("archive_media_missing", "归档媒体缺失。")
        settings.require_space(sum(by_name["content/" + name].file_size for name in files))
        for index, name in enumerate(files):
            suffix = PurePosixPath(name).suffix[:16]
            relative = f"{folder}/{uuid4()}{suffix}"
            destination = settings.resolve(relative, must_exist=False)
            destination.parent.mkdir(parents=True, exist_ok=True)
            with archive.open("content/" + name) as src, destination.open("xb") as dst:
                shutil.copyfileobj(src, dst, length=65536)
            mapping[name] = relative
            progress((index + 1) / max(1, len(files)), "恢复工程媒体")
    def rewrite(value):
        if isinstance(value, dict):
            return {k: rewrite(v) for k, v in value.items() if k != "file_identity"}
        if isinstance(value, list):
            return [rewrite(v) for v in value]
        return mapping.get(value, value) if isinstance(value, str) else value
    snapshot = rewrite(snapshot)
    snapshot.update(id=project["id"], revision=project["revision"])
    snapshot = validate_project(snapshot)
    for asset in snapshot["assets"]:
        asset_path(asset["id"], snapshot, settings)
    operations = [{"type": "set_tempo_map", "tempo_map": snapshot["tempo_map"]}, {"type": "set_sections", "sections": snapshot["sections"]},
                  {"type": "set_project_metadata", "metadata": {**snapshot["metadata"], "restored_from": manifest["project_id"]}}]
    operations += [{"type": "register_asset", "asset": a} for a in snapshot["assets"]]
    operations += [{"type": "add_track", "track": t} for t in snapshot["tracks"]]
    return {"proposed_operations": operations, "restored_media": len(mapping), "warnings": ["插件与模型需在目标工作站单独配置；已冻结音轨仍保留。"]}


def export_deliverables(project, args, settings, progress):
    rendered = render_song(project, {**args, "include_stems": True}, settings, lambda v, s: progress(v * .5, s))
    artifacts = list(rendered["artifacts"])
    proposed = list(rendered["proposed_operations"])
    if args.get("mastering"):
        master = normalize_master(project, {**args["mastering"], "path": rendered["asset"]["path"]}, settings, lambda v, s: progress(.5 + v * .25, s))
        artifacts += master["artifacts"]
        proposed += master["proposed_operations"]
        master_info = {"path": master["asset"]["path"], "measurement": master["after"]}
    else:
        master_info = {"path": rendered["asset"]["path"], "measurement": measure_path(settings.resolve(rendered["asset"]["path"]), settings), "floating_mix": True}
    midi = export_midi(project, {}, settings, lambda v, s: None)
    artifacts += midi["artifacts"]
    archive = archive_project(apply_operations(project, proposed), {}, settings, lambda v, s: progress(.75 + v * .2, s))
    artifacts += archive["artifacts"]
    if args.get("variant_track_ids"):
        variants = args["variant_track_ids"]
        if not isinstance(variants, dict) or len(variants) > 4:
            raise StudioError("variant_budget", "最多提供四种人声/伴奏/其他轨道组合。")
        variant_files = {}
        for name, track_ids in variants.items():
            result = render_song(project, {**args, "track_ids": track_ids, "include_stems": False}, settings, lambda v, s: None)
            variant_files[name] = result["artifacts"][0]
            artifacts += result["artifacts"]
    else:
        variant_files = {}
    description = {"project_id": project["id"], "name": project["name"], "revision": project["revision"],
                   "master": master_info, "stems": rendered["stems"], "variants": variant_files,
                   "artifacts": artifacts, "warnings": rendered["warnings"], "listening_verified": False,
                   "exchange": {"audio": "aligned WAV", "midi": "standard MIDI", "project": "Pipo ZIP", "ableton_als_roundtrip": False}}
    relative = f"renders/{uuid4()}-delivery.json"
    settings.resolve(relative, must_exist=False).write_text(json.dumps(description, ensure_ascii=False, indent=2, allow_nan=False))
    artifacts.append(relative)
    progress(1, "交付文件已生成")
    return {"artifacts": artifacts, "delivery": description, "proposed_operations": proposed}
