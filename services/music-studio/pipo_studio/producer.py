"""Bounded AI production steps grounded in project revisions and actual audio."""
from __future__ import annotations

import base64
from copy import deepcopy
import json
import os
from urllib.parse import urlparse
from urllib.request import Request, build_opener, HTTPRedirectHandler
from urllib.error import URLError, HTTPError
from uuid import uuid4

from .audio_edit import track_for, integer, number
from .composition import arrange_sections
from .errors import StudioError
from .media import _asset, asset_path
from .metering import measure_path
from .project import apply_operations, TempoMap
from .render import render_song


def plan_song(project, args, settings, progress):
    brief = args.get("brief", "")
    if not isinstance(brief, str) or not 1 <= len(brief.strip()) <= 4000:
        raise StudioError("invalid_production_brief", "请提供 1–4000 字的创作简报。")
    constraints = _constraints(args.get("constraints", {}))
    plan = {"id": str(uuid4()), "brief": brief.strip(), "seed": integer(args.get("seed", 0), "seed", 0, 2147483647),
            "key": args.get("key", "C major"), "parts": args.get("parts", ["drums", "bass", "chords", "melody"]),
            "sections": args.get("sections"), "source_revision": project["revision"],
            "max_revision_candidates": integer(args.get("max_revision_candidates", 3), "max_revision_candidates", 1, 5),
            "constraints": constraints, "state": "planned"}
    metadata = deepcopy(project["metadata"])
    metadata["production_plan"] = plan
    return {"plan": plan, "proposed_operations": [{"type": "set_project_metadata", "metadata": metadata}],
            "next_action": "apply_plan_then_produce_song", "audio_produced": False}


def _constraints(raw):
    if raw == []:
        raw = {}
    allowed = {"excluded_parts", "locked_track_ids", "max_duration_seconds", "ranges"}
    if not isinstance(raw, dict) or set(raw) - allowed:
        raise StudioError("unsupported_production_constraints", "约束须结构化为 excluded_parts、locked_track_ids、max_duration_seconds、ranges；其他简报要求需先转为明确编排参数。")
    if not isinstance(raw.get("excluded_parts", []), list) or set(raw.get("excluded_parts", [])) - {"drums", "bass", "chords", "melody"}:
        raise StudioError("invalid_excluded_parts", "排除声部仅支持 drums/bass/chords/melody。")
    if not isinstance(raw.get("locked_track_ids", []), list) or not all(isinstance(v, str) for v in raw.get("locked_track_ids", [])):
        raise StudioError("invalid_locked_tracks", "锁定音轨必须是 ID 数组。")
    if "max_duration_seconds" in raw:
        number(raw["max_duration_seconds"], "max_duration_seconds", 1, 600)
    return raw


def produce_song(project, args, settings, progress):
    plan = project["metadata"].get("production_plan")
    if plan is None:
        raise StudioError("production_plan_missing", "请先建立并应用制作简报。", repair_actions=[{"action": "plan_song_then_apply_job_result"}])
    # Existing music is protected by arrangement's explicit target and replacement checks.
    arrangement_args = {key: plan[key] for key in ("seed", "key", "parts", "sections") if plan.get(key) is not None}
    arrangement_args.update({k: args[k] for k in ("section_id", "start_tick", "track_ids", "reference_tracks", "replace_existing", "ranges", "swing") if k in args})
    constraints = _constraints(plan.get("constraints", {}))
    arrangement_args["parts"] = [part for part in arrangement_args.get("parts", ["drums", "bass", "chords", "melody"]) if part not in constraints.get("excluded_parts", [])]
    if "ranges" in constraints:
        arrangement_args["ranges"] = constraints["ranges"]
    if not arrangement_args["parts"]:
        raise StudioError("no_permitted_parts", "当前约束排除了所有生成声部。")
    arranged = arrange_sections(project, arrangement_args, settings, lambda v, s: progress(v * .25, s))
    proposed = arranged["proposed_operations"]
    candidate = apply_operations(project, proposed)
    for key in constraints.get("locked_track_ids", []):
        before = next((t for t in project["tracks"] if t["id"] == key), None)
        after = next((t for t in candidate["tracks"] if t["id"] == key), None)
        if before is None or before != after:
            raise StudioError("production_lock_violation", "生成方案改动了受保护音轨，未应用。", details={"track_id": key})
    if "max_duration_seconds" in constraints:
        end = max([0, *[x["start_tick"] + x["length_ticks"] for t in candidate["tracks"] for x in t["notes"] + t["clips"]]])
        if float(TempoMap(candidate).tick_to_seconds(end)) + args.get("tail_seconds", 3) > constraints["max_duration_seconds"]:
            raise StudioError("production_duration_exceeded", "编排超过简报时长限制，请减少段落小节数。")
    rendered = render_song(candidate, {"tail_seconds": args.get("tail_seconds", 3)}, settings, lambda v, s: progress(.25 + v * .6, s))
    measurement = measure_path(settings.resolve(rendered["asset"]["path"]), settings)
    metadata = deepcopy(candidate["metadata"])
    metadata["production_plan"] = {**plan, "state": "rendered", "render_asset_id": rendered["asset"]["id"], "listening_verified": False}
    metadata["production_versions"] = [*metadata.get("production_versions", []), {"id": str(uuid4()), "asset_id": rendered["asset"]["id"],
        "source_revision": project["revision"], "kind": "initial", "measurement": measurement, "accepted": False}]
    return {"artifacts": rendered["artifacts"], "asset": rendered["asset"], "arrangement": {k: v for k, v in arranged.items() if k != "proposed_operations"},
            "measurement": measurement, "proposed_operations": [*proposed, *rendered["proposed_operations"], {"type": "set_project_metadata", "metadata": metadata}],
            "warnings": rendered["warnings"], "listening_verified": False}


def revise_song(project, args, settings, progress):
    ids = args.get("track_ids", [])
    if not isinstance(ids, list) or not ids:
        raise StudioError("revision_targets_required", "请明确需要修改的轨道，其他轨道将保持原样。")
    for key in ids:
        track_for(project, key)
    operations = args.get("operations", [])
    if not isinstance(operations, list) or not 1 <= len(operations) <= 1000:
        raise StudioError("invalid_revision_operations", "修订需要 1–1000 个明确轨道操作。")
    allowed = {"update_track", "add_clip", "update_clip", "remove_clip", "add_note", "update_note", "remove_note", "set_track_fx", "set_track_automation", "set_track_instrument", "set_track_midi_events"}
    for op in operations:
        if not isinstance(op, dict) or op.get("type") not in allowed or op.get("track_id") not in ids:
            raise StudioError("revision_scope_violation", "修订操作超出已指定轨道范围。")
        if op["type"] == "update_track" and set(op.get("changes", {})) - {"gain_db", "pan", "mute", "solo"}:
            raise StudioError("revision_scope_violation", "轨道批量修订只允许增益、声像、静音和独奏；音符/片段请使用对象操作。")
    revisions = project["metadata"].get("production_versions", [])
    limit = project["metadata"].get("production_plan", {}).get("max_revision_candidates", 3)
    unreviewed = sum(v.get("kind") == "revision" and not v.get("accepted") and not v.get("reviewed") for v in revisions)
    if unreviewed >= limit:
        raise StudioError("revision_listening_required", "待听候选已达预算，请先试听并记录选择。", repair_actions=[{"action": "compare_versions_then_record_preference"}])
    candidate = apply_operations(project, operations)
    if candidate["revision"] == project["revision"]:
        raise StudioError("no_revision_change", "操作未产生实际工程变化，请调整参数。")
    before = render_song(project, {}, settings, lambda v, s: progress(v * .4, "原版：" + s))
    after = render_song(candidate, {}, settings, lambda v, s: progress(.4 + v * .4, "修订版：" + s))
    metadata = deepcopy(candidate["metadata"])
    metadata["production_versions"] = [*revisions, {"id": str(uuid4()), "asset_id": after["asset"]["id"], "previous_asset_id": before["asset"]["id"],
        "source_revision": project["revision"], "kind": "revision", "reason": str(args.get("reason", "定点修订"))[:2000], "track_ids": ids, "accepted": False}]
    progress(1, "前后版本已渲染，等待试听选择")
    return {"artifacts": before["artifacts"] + after["artifacts"], "before_asset_id": before["asset"]["id"], "after_asset_id": after["asset"]["id"],
            "proposed_operations": [*operations, *before["proposed_operations"], *after["proposed_operations"], {"type": "set_project_metadata", "metadata": metadata}],
            "warnings": after["warnings"], "listening_verified": False}


def record_preference(project, args, settings, progress):
    if args.get("user_confirmed") is not True:
        raise StudioError("preference_confirmation_required", "只记录用户实际试听后表达的选择，不根据响度自动偏好。")
    metadata = deepcopy(project["metadata"])
    preferences = metadata.setdefault("listening_preferences", [])
    if args.get("remove_id"):
        if not any(p["id"] == args["remove_id"] for p in preferences):
            raise StudioError("preference_not_found", "所选偏好记录不存在。")
        preferences[:] = [p for p in preferences if p["id"] != args["remove_id"]]
    else:
        selected = args.get("asset_id")
        _asset(selected, project)
        compared = args.get("compared_asset_ids", [])
        if not isinstance(compared, list) or len(compared) > 8:
            raise StudioError("invalid_compared_assets", "一次最多记录 8 个比较版本。")
        for key in compared:
            _asset(key, project)
        preferences.append({"id": str(uuid4()), "asset_id": selected, "compared_asset_ids": compared,
                            "reason": str(args.get("reason", ""))[:2000], "source": "user_listening", "revision": project["revision"]})
    selected_ids = {p["asset_id"] for p in preferences}
    reviewed = {key for p in preferences for key in [p["asset_id"], *p.get("compared_asset_ids", [])]}
    for version in metadata.get("production_versions", []):
        version["accepted"] = version["asset_id"] in selected_ids
        version["reviewed"] = version["asset_id"] in reviewed
    return {"preferences": preferences, "proposed_operations": [{"type": "set_project_metadata", "metadata": metadata}]}


def analyze_render_audio(project, args, settings, progress):
    asset = _asset(args.get("asset_id"), project)
    path = asset_path(asset["id"], project, settings)
    measurement = measure_path(path, settings)
    config_path = settings.data_root / "audio-review.json"
    if not config_path.is_file():
        return {"measurement": measurement, "model_review": None, "listening_verified": False,
                "unavailable_capabilities": ["audio_model_review"], "next_action": "user_listening_and_record_preference",
                "warnings": ["未配置真实音频分析服务；已返回客观测量，不代表模型听过。"]}
    if args.get("allow_audio_upload") is not True:
        raise StudioError("audio_upload_consent_required", "音频模型分析需要用户明确允许上传此素材。",
                          details={"asset_id": asset["id"]}, repair_actions=[{"action": "obtain_audio_upload_consent_or_use_local_measurement"}])
    try:
        config = json.loads(config_path.read_text())
    except (OSError, ValueError) as exc:
        raise StudioError("invalid_audio_review_config", "音频分析服务配置无法读取。") from exc
    endpoint = config.get("endpoint", "")
    parsed = urlparse(endpoint)
    if parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.password:
        raise StudioError("invalid_audio_review_endpoint", "音频分析服务须使用明确的 HTTPS 地址。")
    maximum = min(16 * 1024**2, int(config.get("max_bytes", 16 * 1024**2)))
    if path.stat().st_size > maximum:
        raise StudioError("audio_review_upload_budget", "素材超过音频分析上传预算，请先渲染较短试听范围。", details={"maximum_bytes": maximum})
    payload = {"schema_version": 1, "model": config.get("model"), "audio": {"mime_type": "audio/wav", "data_base64": base64.b64encode(path.read_bytes()).decode()},
               "task": "Analyze the supplied audio and return JSON with audio_consumed=true, summary, and time-localized segments. Do not claim playback based only on metadata.",
               "focus": str(args.get("focus", "arrangement, mix, timing and audible defects"))[:1000]}
    headers = {"Content-Type": "application/json"}
    token = os.environ.get(config.get("token_env", "PIPO_AUDIO_REVIEW_TOKEN"), "")
    if token:
        headers["Authorization"] = "Bearer " + token
    request = Request(endpoint, data=json.dumps(payload).encode(), headers=headers, method="POST")
    progress(.3, "提交已授权的音频分析")
    try:
        class NoRedirect(HTTPRedirectHandler):
            def redirect_request(self, req, fp, code, msg, headers, newurl):
                return None
        with build_opener(NoRedirect).open(request, timeout=90) as response:
            body = response.read(1024 * 1024 + 1)
            if len(body) > 1024 * 1024:
                raise StudioError("audio_review_response_budget", "音频服务响应过大。")
            result = json.loads(body)
    except HTTPError as exc:
        raise StudioError("audio_review_http_failed", "音频服务拒绝请求。", details={"http_status": exc.code}, repair_actions=[{"action": "check_audio_provider_contract_and_credentials"}]) from exc
    except (URLError, ValueError, OSError) as exc:
        raise StudioError("audio_review_request_failed", "音频服务未返回合法分析结果。", details={"exception_type": type(exc).__name__}) from exc
    if not isinstance(result, dict) or result.get("audio_consumed") is not True or not isinstance(result.get("summary"), str):
        raise StudioError("audio_review_not_confirmed", "服务未确认读取音频，不记录模型听评完成。")
    review = {"asset_id": asset["id"], "source_revision": project["revision"], "model": config.get("model"), "result": result}
    metadata = deepcopy(asset["metadata"])
    metadata["audio_review"] = review
    return {"measurement": measurement, "model_review": review, "model_audio_review_completed": True,
            "listening_verified": False, "proposed_operations": [{"type": "update_asset", "asset_id": asset["id"], "changes": {"metadata": metadata}}],
            "warnings": ["模型音频分析已返回；专业人工试听和用户接受仍是独立结果。"]}
