"""Project-scoped asset search and reversible metadata changes."""
from __future__ import annotations

from copy import deepcopy

from .errors import StudioError
from .media import asset_path


def _selected(project: dict, args: dict) -> list[dict]:
    ids = args.get("asset_ids")
    if not isinstance(ids, list) or not ids or not all(isinstance(item, str) for item in ids):
        raise StudioError("invalid_asset_selection", "请选择至少一个素材 ID。")
    found = [asset for asset in project["assets"] if asset["id"] in ids]
    missing = set(ids) - {asset["id"] for asset in found}
    if missing:
        raise StudioError("asset_not_found", "部分素材不在当前工程。", details={"missing_asset_ids": sorted(missing)})
    return found


def search_assets(project: dict, args: dict, settings, progress) -> dict:
    query = str(args.get("query", "")).casefold().strip()
    tags = args.get("tags", [])
    if not isinstance(tags, list) or not all(isinstance(item, str) for item in tags):
        raise StudioError("invalid_tags", "tags 必须是字符串数组。")
    wanted = {tag.casefold() for tag in tags}
    limit = args.get("limit", 50)
    if type(limit) is not int or not 1 <= limit <= 200:
        raise StudioError("invalid_limit", "素材查询 limit 必须为 1 到 200。")
    rows = []
    for asset in project["assets"]:
        meta = asset["metadata"]
        available_tags = {str(tag).casefold() for tag in meta.get("tags", [])}
        fields = " ".join([asset.get("name", ""), str(meta.get("name", "")), *available_tags, str(meta.get("timbre", ""))]).casefold()
        if query and query not in fields or not wanted.issubset(available_tags):
            continue
        if args.get("favorite_only") and not meta.get("favorite"):
            continue
        analysis = meta.get("analysis", {})
        bpm = analysis.get("bpm", {})
        bpm = bpm.get("value") if isinstance(bpm, dict) else bpm
        if args.get("bpm_min") is not None or args.get("bpm_max") is not None:
            low, high = args.get("bpm_min", 0), args.get("bpm_max", 1000)
            if type(low) not in (int, float) or type(high) not in (int, float) or low > high:
                raise StudioError("invalid_bpm_range", "BPM 查询范围无效。")
            if bpm is None or not low <= bpm <= high:
                continue
        key = analysis.get("key", {})
        key = key.get("value") if isinstance(key, dict) else key
        if args.get("key") and str(key).casefold() != str(args["key"]).casefold():
            continue
        try:
            asset_path(asset["id"], project, settings)
            available, failure = True, None
        except StudioError as error:
            available, failure = False, error.to_observation()
        rows.append({**asset, "available": available, "failure": failure,
                     "duration_seconds": asset["frames"] / asset["sample_rate"]})
    progress(1, "素材检索完成")
    return {"assets": rows[:limit], "total_matches": len(rows), "truncated": len(rows) > limit,
            "scope": "current_project", "status": "success" if rows else "no_result"}


def tag_assets(project: dict, args: dict, settings, progress) -> dict:
    assets = _selected(project, args)
    changes = args.get("metadata", {})
    if not isinstance(changes, dict) or set(changes) - {"tags", "favorite", "name", "timbre", "notes"}:
        raise StudioError("invalid_asset_metadata", "可编辑元数据为 tags/favorite/name/timbre/notes。")
    if "tags" in changes and (not isinstance(changes["tags"], list) or len(changes["tags"]) > 40 or
                              not all(isinstance(tag, str) and 0 < len(tag) <= 60 for tag in changes["tags"])):
        raise StudioError("invalid_tags", "最多 40 个标签，每个标签为 1 到 60 字符。")
    if "favorite" in changes and type(changes["favorite"]) is not bool:
        raise StudioError("invalid_favorite", "favorite 必须为布尔值。")
    for key in ("name", "timbre", "notes"):
        if key in changes and (not isinstance(changes[key], str) or len(changes[key]) > 2000):
            raise StudioError("invalid_asset_metadata", f"{key} 必须是不超过 2000 字符的文本。")
    operations = []
    for asset in assets:
        metadata = dict(deepcopy(asset["metadata"]), **changes)
        operations.append({"type": "update_asset", "asset_id": asset["id"], "changes": {"metadata": metadata}})
    return {"proposed_operations": operations, "asset_ids": [asset["id"] for asset in assets]}


def preview_asset(project: dict, args: dict, settings, progress) -> dict:
    asset_id = args.get("asset_id")
    path = asset_path(asset_id, project, settings)
    relative = path.relative_to(settings.data_root).as_posix()
    return {"artifacts": [relative], "path": relative, "asset_id": asset_id, "listening_verified": False}


def remove_assets(project: dict, args: dict, settings, progress) -> dict:
    assets = _selected(project, args)
    ids = {asset["id"] for asset in assets}
    references = []

    def scan(value, path):
        if isinstance(value, dict):
            for key, item in value.items():
                if key == "asset_id" and isinstance(item, str) and item in ids:
                    references.append({"asset_id": item, "reference": f"{path}.{key}"})
                else:
                    scan(item, f"{path}.{key}")
        elif isinstance(value, list):
            for index, item in enumerate(value):
                scan(item, f"{path}[{index}]")

    scan(project["tracks"], "tracks")
    scan(project["metadata"], "metadata")
    if references:
        raise StudioError("asset_in_use", "素材仍被片段、采样器或工程数据引用，请先移除引用。",
                          details={"references": references[:40]}, repair_actions=[{"action": "edit_referencing_objects"}])
    return {"proposed_operations": [{"type": "remove_asset", "asset_id": asset["id"]} for asset in assets],
            "warnings": ["仅从当前修订移除素材登记；文件保留以支持撤销和历史工程恢复。"], "deleted_files": []}
