"""Offline, revision-safe effects, automation and allowlisted plugin processing."""

from __future__ import annotations

import base64
from bisect import bisect_right
import json
import math
from pathlib import Path
import plistlib
import re
import sys
from xml.parsers.expat import ExpatError

from .errors import StudioError, safe_diagnostic, unavailable
from .media import _pcm_dependencies
from .project import TempoMap
from .settings import Settings


_AUTOMATION_BLOCK = 128
_DETECTOR_BLOCK = 64
_MAX_FX = 32
_MAX_ENVELOPES = 128
_MAX_POINTS = 10_000
_MAX_PRESET_BYTES = 256 * 1024
_MAX_PLUGIN_COUNT = 32
_MAX_AUDIO_BYTES = 512 * 1024**2
_MAX_TICK = (1 << 52) - 1
_WET_DRY_PARAMETER = "wet_dry_mix"
_ID = re.compile(r"[A-Za-z0-9_-]{1,96}")
_PARAMETER = re.compile(r"[A-Za-z_][A-Za-z0-9_]{0,127}")

_EQ = {"cutoff_frequency_hz": (1_000, 20, 20_000), "gain_db": (0, -24, 24), "q": (0.707, 0.1, 12)}
_DYNAMICS = {"threshold_db": (-18, -100, 0), "ratio": (4, 1, 40),
             "attack_ms": (10, 0.1, 1_000), "release_ms": (100, 1, 5_000)}
_BUILTINS = {
    "highpass": ("HighpassFilter", {"cutoff_frequency_hz": (80, 20, 20_000)}),
    "lowpass": ("LowpassFilter", {"cutoff_frequency_hz": (8_000, 20, 20_000)}),
    "high_shelf": ("HighShelfFilter", _EQ),
    "low_shelf": ("LowShelfFilter", _EQ),
    "peak_eq": ("PeakFilter", _EQ),
    "compressor": ("Compressor", _DYNAMICS),
    "gate": ("NoiseGate", {**_DYNAMICS, "threshold_db": (-50, -100, 0)}),
    "reverb": ("Reverb", {"room_size": (0.5, 0, 1), "damping": (0.5, 0, 1), "width": (1, 0, 1)}),
    "delay": ("Delay", {"delay_seconds": (0.25, 0.005, 2), "feedback": (0.25, 0, 0.95)}),
    "saturation": ("Distortion", {"drive_db": (6, 0, 36)}),
    "limiter": ("BrickwallLimiter", {"ceiling_db": (-1, -24, 0), "release_ms": (100, 1, 5_000),
                                     "lookahead_ms": (5, 0, 20), "true_peak": False}),
    "stereo": (None, {"width": (1, 0, 2)}),
    "deess": (None, {**_DYNAMICS, "frequency_hz": (6_000, 1_000, 12_000),
                     "max_reduction_db": (8, 0, 24)}),
    "sidechain_compressor": (None, _DYNAMICS),
}
_DEFAULT_MIX = {"reverb": 0.25, "delay": 0.35}
_PLUGIN_STATE_FIELDS = {"plugin_id", "plugin_version", "plugin_identifier", "preset_data", "preset_path"}
_MIDI_CHANNEL_MESSAGES = {"note_on", "note_off", "polytouch", "control_change", "program_change",
                          "aftertouch", "pitchwheel"}


def _invalid(field: str, reason: str, **details):
    raise StudioError("invalid_effect_configuration", reason, details={"field": field, **details},
                      repair_actions=[{"action": "correct_effect_chain_or_automation", "field": field}])


def _number(value, field: str, lower: float, upper: float) -> float:
    if type(value) not in (int, float) or not lower <= value <= upper:
        _invalid(field, "参数需要在允许范围内的有限数值。", minimum=lower, maximum=upper)
    return float(value)


def _integer(value, field: str, lower: int, upper: int) -> int:
    if type(value) is not int or not lower <= value <= upper:
        _invalid(field, "参数需要在允许范围内的整数。", minimum=lower, maximum=upper)
    return value


def _pedalboard():
    try:
        import pedalboard
    except (ImportError, OSError) as exc:
        raise unavailable("pedalboard", "该效果或乐器需要可用的 Pedalboard。",
                          action="install_studio_plugins_extra") from exc
    return pedalboard


def _track(project: dict, track_id) -> dict:
    for track in project["tracks"]:
        if track["id"] == track_id:
            return track
    raise StudioError("fx_track_not_found", "工程修订中没有此音轨。",
                      details={"track_id": track_id if isinstance(track_id, str) else None},
                      repair_actions=[{"action": "read_project_tracks"}])


def _registry(settings: Settings) -> dict[str, dict]:
    path = settings.resolve("plugins/registry.json", must_exist=False)
    if path != settings.data_root.resolve() / "plugins/registry.json":
        raise StudioError("plugin_registry_redirected", "插件白名单不能通过符号链接重定向。",
                          repair_actions=[{"action": "repair_local_plugin_registry"}])
    if not path.exists():
        return {}
    try:
        with path.open("rb") as stream:
            data = stream.read(128 * 1024 + 1)
        if len(data) > 128 * 1024:
            raise ValueError("registry size limit")
        rows = json.loads(data)
    except (OSError, ValueError) as exc:
        raise StudioError("plugin_registry_invalid", "无法读取工作站插件白名单。",
                          repair_actions=[{"action": "repair_local_plugin_registry"}]) from exc
    if not isinstance(rows, list) or len(rows) > _MAX_PLUGIN_COUNT:
        raise StudioError("plugin_registry_invalid", "白名单必须是最多 32 项的插件数组。",
                          repair_actions=[{"action": "repair_local_plugin_registry"}])
    result = {}
    for row in rows:
        if (not isinstance(row, dict) or not isinstance(row.get("id"), str) or not _ID.fullmatch(row["id"])
                or row["id"] in result or not isinstance(row.get("path"), str) or "\0" in row["path"]
                or row.get("kind", "effect") not in ("effect", "instrument")
                or any(row.get(key) is not None and not isinstance(row[key], str)
                       for key in ("plugin_name", "version", "identifier"))):
            raise StudioError("plugin_registry_invalid", "插件白名单包含无效或重复条目。",
                              repair_actions=[{"action": "repair_local_plugin_registry"}])
        result[row["id"]] = row
    return result


def _plugin_failure(code: str, reason: str, plugin_id: str, action: str, error: Exception | None = None, **details):
    facts = {"plugin_id": plugin_id, **details}
    if error is not None:
        facts.update(exception_type=type(error).__name__, diagnostic=safe_diagnostic(error)[:320])
    return StudioError(code, reason, details=facts, repair_actions=[{"action": action, "plugin_id": plugin_id}])


def _preset_bytes(config: dict, plugin_format: str, settings: Settings) -> bytes | None:
    encoded, relative = config.get("preset_data"), config.get("preset_path")
    if encoded is None and relative is None:
        return None
    plugin_id = config["plugin_id"]
    try:
        if encoded is not None:
            if not isinstance(encoded, str) or len(encoded) > 4 * ((_MAX_PRESET_BYTES + 2) // 3):
                raise ValueError("invalid base64 preset size")
            data = base64.b64decode(encoded, validate=True)
        else:
            suffix = ".vstpreset" if plugin_format == "vst3" else ".aupreset"
            if (not isinstance(relative, str) or not relative.startswith("plugins/presets/")
                    or "\0" in relative or "\\" in relative or Path(relative).suffix.lower() != suffix):
                raise ValueError("invalid preset path or format")
            path = settings.resolve(relative)
            if path != settings.data_root.resolve() / relative or not path.is_relative_to(settings.data_root.resolve() / "plugins/presets"):
                raise ValueError("redirected preset path")
            with path.open("rb") as stream:
                data = stream.read(_MAX_PRESET_BYTES + 1)
        if not 0 < len(data) <= _MAX_PRESET_BYTES:
            raise ValueError("invalid preset size")
        if plugin_format == "vst3" and not data.startswith(b"VST3"):
            raise ValueError("not a VST3 preset")
        if plugin_format == "au" and not isinstance(plistlib.loads(data), dict):
            raise ValueError("not an Audio Unit property list")
    except (OSError, ValueError, ExpatError, plistlib.InvalidFileException, StudioError) as exc:
        raise _plugin_failure("plugin_preset_invalid", "预设无法安全读取或与插件格式不符。", plugin_id,
                              "select_valid_workstation_plugin_preset", maximum_bytes=_MAX_PRESET_BYTES) from exc
    return data


def _load_external(registry: dict[str, dict], config: dict, settings: Settings, expected_kind: str):
    plugin_id = config["plugin_id"]
    entry = registry.get(plugin_id)
    if entry is None:
        raise _plugin_failure("plugin_not_allowlisted", "插件 ID 未登记在工作站白名单中。", plugin_id,
                              "register_plugin_on_workstation")
    try:
        path = Path(entry["path"]).expanduser()
        if not path.is_absolute():
            if not path.is_relative_to("plugins"):
                raise ValueError("registered relative path must begin with plugins/")
            path = settings.resolve(str(path), must_exist=False)
            if not path.is_relative_to(settings.data_root.resolve() / "plugins"):
                raise ValueError("registered relative path resolves outside plugins/")
    except (OSError, ValueError, RuntimeError, StudioError) as exc:
        raise _plugin_failure("invalid_registered_plugin_path", "插件白名单路径无效或超出了工作站插件目录。",
                              plugin_id, "repair_local_plugin_registry") from exc
    if not path.exists():
        raise _plugin_failure("plugin_not_installed", "白名单中的插件文件或包不存在。", plugin_id,
                              "install_registered_plugin")
    pedalboard = _pedalboard()
    if path.suffix.lower() == ".vst3":
        plugin_format, class_name = "vst3", "VST3Plugin"
    elif path.suffix.lower() in (".component", ".appex") and sys.platform == "darwin":
        plugin_format, class_name = "au", "AudioUnitPlugin"
    else:
        raise _plugin_failure("plugin_format_unavailable", "当前后端只接受此系统支持的 VST3 或 Audio Unit 包。",
                              plugin_id, "use_supported_plugin_format")
    plugin_class = getattr(pedalboard, class_name, None)
    if plugin_class is None:
        raise _plugin_failure("plugin_format_unavailable", "当前 Pedalboard 安装未提供该插件格式。",
                              plugin_id, "install_compatible_plugin_host", plugin_format=plugin_format)
    try:
        plugin = plugin_class(str(path), plugin_name=entry.get("plugin_name"), initialization_timeout=10.0)
        actual_kind = "instrument" if plugin.is_instrument else "effect" if plugin.is_effect else "unknown"
        actual_version = str(plugin.version)[:96]
        actual_identifier = str(plugin.identifier)[:512]
    except Exception as exc:
        raise _plugin_failure("plugin_load_failed", "工作站无法加载白名单插件。", plugin_id,
                              "verify_plugin_installation_or_activation", exc, plugin_format=plugin_format) from exc
    if actual_kind != expected_kind or actual_kind != entry.get("kind", "effect"):
        raise _plugin_failure("plugin_kind_mismatch", "实际插件类型与白名单或音轨要求不一致。", plugin_id,
                              "choose_plugin_of_correct_kind", expected_kind=expected_kind, actual_kind=actual_kind)
    for field, actual in (("version", actual_version), ("identifier", actual_identifier)):
        for expected in (entry.get(field), config.get(f"plugin_{field}")):
            if expected and expected != actual:
                raise _plugin_failure("plugin_identity_mismatch", "已加载插件与保存的版本或身份不符。", plugin_id,
                                      "restore_exact_plugin_version_or_confirm_replacement",
                                      field=field, expected=expected[:512], actual=actual)
    preset = _preset_bytes(config, plugin_format, settings)
    try:
        if preset is not None:
            if plugin_format == "vst3":
                plugin.preset_data = preset
            else:
                plugin.raw_state = preset
        parameters = plugin.parameters
    except Exception as exc:
        raise _plugin_failure("plugin_state_restore_failed", "无法恢复插件预设或读取实际参数。", plugin_id,
                              "check_plugin_preset_and_version", exc) from exc
    for name, value in config.get("params", {}).items():
        if name not in parameters:
            raise _plugin_failure("plugin_parameter_missing", "插件实际参数中没有该归一化参数 ID。", plugin_id,
                                  "scan_plugin_parameters", parameter=name)
        _set_parameter(parameters[name], name, value, plugin_id)
    metadata = {"plugin_id": plugin_id, "format": plugin_format, "kind": actual_kind,
                "name": str(plugin.name)[:120], "version": actual_version or None, "identifier": actual_identifier or None,
                "preset_restored": preset is not None}
    return plugin, parameters, metadata


def _set_parameter(parameter, name: str, value: float, plugin_id: str) -> None:
    try:
        parameter.raw_value = value
    except Exception as exc:
        raise _plugin_failure("plugin_parameter_write_failed", "插件拒绝设置归一化参数。", plugin_id,
                              "scan_plugin_parameters", exc, parameter=name, requested_value=value) from exc


def _read_normalized_parameter(parameter, name: str, plugin_id: str) -> float:
    try:
        value = float(parameter.raw_value)
    except (RuntimeError, AttributeError, ValueError, TypeError) as exc:
        raise _plugin_failure("plugin_parameter_read_failed", "无法读回插件的归一化参数。",
                              plugin_id, "scan_plugin_parameters", exc, parameter=name) from exc
    if not 0 <= value <= 1:
        raise _plugin_failure("plugin_parameter_value_invalid", "插件读回的参数超出归一化范围。",
                              plugin_id, "scan_plugin_parameters", parameter=name)
    return value


def _normalized_parameters(raw, field: str) -> dict[str, float]:
    if not isinstance(raw, dict) or len(raw) > 128:
        _invalid(field, "插件 params 需要最多 128 项的归一化参数对象。")
    result = {}
    for name, value in raw.items():
        if not isinstance(name, str) or not _PARAMETER.fullmatch(name):
            _invalid(field, "插件参数名必须是扫描返回的参数标识。")
        result[name] = _number(value, f"{field}.{name}", 0, 1)
    return result


def _plugin_config(raw: dict) -> dict:
    plugin_id = raw.get("plugin_id")
    if not isinstance(plugin_id, str) or not _ID.fullmatch(plugin_id):
        _invalid("plugin_id", "插件必须引用合法的白名单 ID。")
    result = {"plugin_id": plugin_id, "params": _normalized_parameters(raw.get("params", {}), "params")}
    if raw.get("preset_data") is not None and raw.get("preset_path") is not None:
        _invalid("preset", "preset_data 与 preset_path 只能提供一个。")
    for field, limit in (("plugin_version", 96), ("plugin_identifier", 512), ("preset_path", 512),
                         ("preset_data", 4 * ((_MAX_PRESET_BYTES + 2) // 3))):
        value = raw.get(field)
        if value is not None:
            if not isinstance(value, str) or not 0 < len(value) <= limit:
                _invalid(field, "插件身份或预设参数类型、长度无效。")
            result[field] = value
    return result


def _latency(plugin) -> int | None:
    value = getattr(plugin, "reported_latency_samples", None)
    return value if type(value) is int and value >= 0 else None


def scan_plugins(project: dict, args: dict, settings: Settings, progress) -> dict:
    registry = _registry(settings)
    selected = args.get("plugin_ids", list(registry))
    if (not isinstance(selected, list) or len(selected) > _MAX_PLUGIN_COUNT
            or any(not isinstance(item, str) or not _ID.fullmatch(item) for item in selected)
            or len(set(selected)) != len(selected)):
        _invalid("plugin_ids", "需要最多 32 个互不重复的白名单插件 ID。")
    plugins = []
    for index, plugin_id in enumerate(selected):
        progress(index / max(1, len(selected)), "探测工作站白名单插件")
        try:
            plugin, parameters, info = _load_external(registry, {"plugin_id": plugin_id}, settings,
                                                      registry.get(plugin_id, {}).get("kind", "effect"))
            exposed = []
            for name in sorted(parameters)[:96]:
                parameter = parameters[name]
                raw = float(parameter.raw_value)
                exposed.append({"id": name, "normalized_value": raw if math.isfinite(raw) and 0 <= raw <= 1 else None,
                                "display": str(parameter.string_value)[:100], "unit": parameter.label,
                                "automatable": bool(parameter.is_automatable), "discrete": bool(parameter.is_discrete)})
            plugins.append({**info, "load_verified": True, "render_verified": False,
                            "reported_latency_samples": _latency(plugin), "latency_stage": "after_load",
                            "parameter_count": len(parameters), "parameters": exposed})
        except StudioError as exc:
            plugins.append({"plugin_id": plugin_id, "load_verified": False, "failure": exc.to_observation(stage="plugin_load")["failure"]})
        except Exception as exc:
            error = _plugin_failure("plugin_probe_failed", "插件加载后无法读取完整探测信息。", plugin_id,
                                    "verify_plugin_parameter_support", exc)
            plugins.append({"plugin_id": plugin_id, "load_verified": False, "failure": error.to_observation(stage="plugin_probe")["failure"]})
    progress(1, "插件白名单探测已返回")
    registry_status = "ready" if registry else "empty" if (settings.data_root / "plugins/registry.json").is_file() else "missing"
    return {"plugins": plugins, "allowlisted_count": len(registry), "registry_status": registry_status,
            "loaded_count": sum(item["load_verified"] for item in plugins)}


def _parameter_spec(kind: str, name: str, rate: int):
    if name == _WET_DRY_PARAMETER or kind == "external":
        return (1, 0, 1)
    schema = _BUILTINS[kind][1]
    if name not in schema:
        _invalid("params", "此效果没有该参数。", kind=kind, parameter=name)
    spec = schema[name]
    if name in ("cutoff_frequency_hz", "frequency_hz"):
        default, minimum, maximum = spec
        maximum = min(maximum, rate * 0.45)
        return min(default, maximum), minimum, maximum
    return spec


def _chain(raw, rate: int, project: dict, track_id: str) -> list[dict]:
    if not isinstance(raw, list) or len(raw) > _MAX_FX:
        _invalid("fx", "效果链必须是最多 32 项的有序数组。")
    result, seen, inline_preset_chars = [], set(), 0
    for effect in raw:
        if not isinstance(effect, dict):
            _invalid("fx", "效果项必须是对象。")
        effect_id, kind = effect.get("id"), effect.get("kind")
        if not isinstance(effect_id, str) or not _ID.fullmatch(effect_id) or effect_id in seen:
            _invalid("fx.id", "效果 ID 必须合法且在轨道内唯一。")
        if not isinstance(kind, str) or kind not in _BUILTINS and kind != "external":
            _invalid("fx.kind", "工作站不支持该效果种类。", effect_id=effect_id)
        extra = _PLUGIN_STATE_FIELDS if kind == "external" else {"sidechain_track_id"} if kind == "sidechain_compressor" else set()
        if set(effect) - ({"id", "kind", "params", "mix", "bypass"} | extra):
            _invalid("fx", "效果项有不适用于此种类的字段。", effect_id=effect_id)
        bypass = effect.get("bypass", False)
        if type(bypass) is not bool:
            _invalid("fx.bypass", "旁通必须是布尔值。", effect_id=effect_id)
        item = {"id": effect_id, "kind": kind, "bypass": bypass,
                "mix": _number(effect.get("mix", _DEFAULT_MIX.get(kind, 1)), "fx.mix", 0, 1)}
        if kind == "external":
            item.update(_plugin_config(effect))
            inline_preset_chars += len(item.get("preset_data", ""))
            if inline_preset_chars > 512 * 1024:
                _invalid("preset_data", "效果链内嵌预设超出预算，请改用工作站预设路径。")
        else:
            params = effect.get("params", {})
            if not isinstance(params, dict) or set(params) - set(_BUILTINS[kind][1]):
                _invalid("params", "效果参数对象含未知字段。", effect_id=effect_id)
            item["params"] = {}
            for name in _BUILTINS[kind][1]:
                spec = _parameter_spec(kind, name, rate)
                if type(spec) is bool:
                    value = params.get(name, spec)
                    if type(value) is not bool:
                        _invalid(f"params.{name}", "此效果参数必须为布尔值。")
                else:
                    default, lower, upper = spec
                    value = _number(params.get(name, default), f"params.{name}", lower, upper)
                item["params"][name] = value
            if kind == "sidechain_compressor":
                sidechain = _track(project, effect.get("sidechain_track_id"))
                if sidechain["id"] == track_id:
                    _invalid("sidechain_track_id", "侧链压缩需要另一条真实音轨。")
                item["sidechain_track_id"] = sidechain["id"]
        result.append(item)
        seen.add(effect_id)
    return result


def _automation(raw, chain: list[dict], rate: int) -> list[dict]:
    if not isinstance(raw, list) or len(raw) > _MAX_ENVELOPES:
        _invalid("automation", "自动化必须是最多 128 条包络的数组。")
    by_id = {item["id"]: item for item in chain}
    used, total, result = set(), 0, []
    for envelope in raw:
        if not isinstance(envelope, dict) or set(envelope) != {"target", "points"}:
            _invalid("automation", "包络必须包含 target 和 points。")
        target, points = envelope["target"], envelope["points"]
        if not isinstance(target, str) or not isinstance(points, list) or not points:
            _invalid("automation.target", "自动化目标必须有效、唯一且至少有一个节点。")
        total += len(points)
        if total > _MAX_POINTS:
            _invalid("automation.points", "此音轨的自动化节点超过 10000 个。")
        if target in ("gain_db", "pan"):
            lower, upper = (-100, 36) if target == "gain_db" else (-1, 1)
        else:
            parts = target.split(".")
            if (len(parts) != 3 or parts[0] != "fx" or parts[1] not in by_id
                    or not _PARAMETER.fullmatch(parts[2])):
                _invalid("automation.target", "目标必须是 gain_db、pan 或现有效果的 fx.<id>.<parameter>。")
            kind = by_id[parts[1]]["kind"]
            if kind != "external" and parts[2] == "mix":
                parts[2] = _WET_DRY_PARAMETER
                target = ".".join(parts)
            spec = _parameter_spec(kind, parts[2], rate)
            if type(spec) is bool:
                _invalid("automation.target", "此布尔效果参数不支持数值自动化。", target=target)
            _, lower, upper = spec
        if target in used:
            _invalid("automation.target", "同一个效果参数只能有一条自动化包络。", target=target)
        checked, previous = [], -1
        for point in points:
            if not isinstance(point, dict) or not {"tick", "value"} <= set(point) <= {"tick", "value", "curve"}:
                _invalid("automation.points", "节点需要 tick、value 和可选 curve。", target=target)
            tick = _integer(point["tick"], "automation.tick", 0, _MAX_TICK)
            curve = point.get("curve", "linear")
            if tick <= previous or curve not in ("step", "linear"):
                _invalid("automation.points", "节点 tick 必须严格递增，curve 只支持 step 或 linear。", target=target)
            checked.append({"tick": tick, "value": _number(point["value"], target, lower, upper), "curve": curve})
            previous = tick
        used.add(target)
        result.append({"target": target, "points": checked})
    return result


def _fx_envelopes(envelopes: list[dict]) -> dict[str, dict[str, list[dict]]]:
    result = {}
    for envelope in envelopes:
        target = envelope["target"]
        if target.startswith("fx."):
            _, effect_id, name = target.split(".")
            result.setdefault(effect_id, {})[name] = envelope["points"]
    return result


def _active(effect: dict, envelopes: dict[str, list[dict]]) -> bool:
    return not effect["bypass"] and (
        effect["mix"] > 0 or any(point["value"] > 0 for point in envelopes.get(_WET_DRY_PARAMETER, []))
    )


def _validate_external_automation(effect: dict, envelopes: dict[str, list[dict]], parameters: dict) -> None:
    for name, points in envelopes.items():
        if name == _WET_DRY_PARAMETER:
            continue
        parameter = parameters.get(name)
        if parameter is None or not parameter.is_automatable:
            _invalid("automation.target", "外部插件未提供此可自动化参数。", effect_id=effect["id"], parameter=name)
        if parameter.is_discrete and any(point["curve"] == "linear" for point in points[:-1]):
            _invalid("automation.curve", "离散插件参数只支持 step 曲线。", effect_id=effect["id"], parameter=name)


def _pin_active_plugins(chain: list[dict], envelopes: list[dict], settings: Settings, *, pin: bool) -> None:
    mappings = _fx_envelopes(envelopes)
    external = [item for item in chain if item["kind"] == "external" and _active(item, mappings.get(item["id"], {}))]
    if not external:
        return
    registry = _registry(settings)
    for item in external:
        if not pin and item["id"] not in mappings:
            continue
        _, parameters, metadata = _load_external(registry, item, settings, "effect")
        _validate_external_automation(item, mappings.get(item["id"], {}), parameters)
        if pin:
            for field in ("version", "identifier"):
                if metadata[field]:
                    item[f"plugin_{field}"] = metadata[field]


def set_fx_chain(project: dict, args: dict, settings: Settings, progress) -> dict:
    track = _track(project, args.get("track_id"))
    rate = _integer(project["sample_rate"], "sample_rate", 8_000, 384_000)
    chain = _chain(args.get("fx"), rate, project, track["id"])
    envelopes = _automation(track.get("automation", []), chain, rate)
    progress(0.2, "核对效果链、侧链与已有包络")
    _pin_active_plugins(chain, envelopes, settings, pin=True)
    progress(1, "效果链提案已准备")
    return {"track_id": track["id"],
            "proposed_operations": [{"type": "set_track_fx", "track_id": track["id"], "fx": chain}]}


def write_automation(project: dict, args: dict, settings: Settings, progress) -> dict:
    track = _track(project, args.get("track_id"))
    rate = _integer(project["sample_rate"], "sample_rate", 8_000, 384_000)
    chain = _chain(track.get("fx", []), rate, project, track["id"])
    envelopes = _automation(args.get("automation"), chain, rate)
    progress(0.2, "核对包络目标、曲线与参数单位")
    _pin_active_plugins(chain, envelopes, settings, pin=False)
    progress(1, "自动化提案已准备")
    return {"track_id": track["id"], "fx_parameter_block_frames": _AUTOMATION_BLOCK,
            "proposed_operations": [{"type": "set_track_automation", "track_id": track["id"], "automation": envelopes}]}


class _Envelope:
    def __init__(self, points: list[dict], tempo: TempoMap):
        by_frame = {tempo.tick_to_frame(point["tick"]): point for point in points}
        self.frames = list(by_frame)
        self.points = list(by_frame.values())

    def at(self, frame: int, default: float) -> float:
        index = bisect_right(self.frames, frame) - 1
        if index < 0:
            return default
        point = self.points[index]
        if point["curve"] == "step" or index == len(self.frames) - 1:
            return point["value"]
        fraction = (frame - self.frames[index]) / (self.frames[index + 1] - self.frames[index])
        return point["value"] + fraction * (self.points[index + 1]["value"] - point["value"])


def _blocks(frames: int, block_size: int, minimum: int = 1):
    start = 0
    while start < frames:
        stop = min(frames, start + block_size)
        if 0 < frames - stop < minimum:
            stop = frames - minimum
        yield start, stop
        start = stop


def _peak(samples, np) -> float:
    return max(abs(float(np.min(samples))), abs(float(np.max(samples))))


def _float_audio(samples, np, *, track_id: str, field: str):
    audio = np.asarray(samples)
    if (audio.ndim != 2 or not audio.shape[0] or audio.shape[1] not in (1, 2)
            or audio.dtype.kind != "f" or audio.size * 4 > _MAX_AUDIO_BYTES or not np.isfinite(audio).all()):
        raise StudioError("invalid_effect_audio", "效果处理需要有限、非空的单声道或双声道浮点 PCM。",
                          details={"track_id": track_id, "field": field},
                          repair_actions=[{"action": "render_valid_pcm_or_reduce_range"}])
    if audio.dtype.itemsize > 4 and _peak(audio, np) > np.finfo(np.float32).max:
        raise StudioError("invalid_effect_audio", "PCM 采样值超出效果后端的浮点范围。",
                          details={"track_id": track_id, "field": field},
                          repair_actions=[{"action": "reduce_source_gain"}])
    return np.ascontiguousarray(audio, dtype=np.float32)


class _GainDetector:
    def __init__(self, rate: int, np):
        self.rate = rate
        self.np = np
        self.gain = 1.0
        self.indices = np.arange(1, _DETECTOR_BLOCK + 1, dtype=np.float64)

    def process(self, keys, params: dict):
        np = self.np
        gain = np.empty(len(keys), dtype=np.float32)
        exponent = 1 - 1 / params["ratio"]
        maximum_reduction = params.get("max_reduction_db", math.inf)
        for start, stop in _blocks(len(keys), _DETECTOR_BLOCK):
            peak_db = 20 * math.log10(max(1e-12, _peak(keys[start:stop], np)))
            reduction = min(maximum_reduction, max(0, peak_db - params["threshold_db"]) * exponent)
            target = 10 ** (-reduction / 20)
            milliseconds = params["attack_ms"] if target < self.gain else params["release_ms"]
            values = target + (self.gain - target) * np.exp(
                self.indices[:stop - start] * (-1000 / (self.rate * milliseconds)))
            gain[start:stop] = values
            self.gain = float(values[-1])
        return gain[:, None]


def _custom_effect(kind: str, audio, rate: int, sidechain, np):
    if kind == "stereo":
        if audio.shape[1] != 2:
            _invalid("fx.kind", "立体声宽度只能应用于双声道 PCM。")

        def stereo(samples, params, start):
            mid = (samples[:, 0] + samples[:, 1]) * 0.5
            side = (samples[:, 0] - samples[:, 1]) * (0.5 * params["width"])
            return np.column_stack((mid + side, mid - side))
        return stereo

    detector = _GainDetector(rate, np)
    if kind == "sidechain_compressor":
        return lambda samples, params, start: samples * detector.process(sidechain[start:start + len(samples)], params)
    try:
        from scipy.signal import butter, sosfilt
    except (ImportError, OSError) as exc:
        raise unavailable("scipy", "分带 de-esser 需要 SciPy 的带通滤波器。",
                          action="install_studio_dependencies") from exc
    frequency, coefficients, state = None, None, None

    def deess(samples, params, start):
        nonlocal frequency, coefficients, state
        if frequency != params["frequency_hz"]:
            frequency = params["frequency_hz"]
            low, high = frequency / math.sqrt(2), min(frequency * math.sqrt(2), rate * 0.48)
            coefficients = butter(2, (low, high), btype="bandpass", output="sos", fs=rate)
        if state is None:
            state = np.zeros((len(coefficients), 2, samples.shape[1]))
        band, state = sosfilt(coefficients, samples, axis=0, zi=state)
        return samples + (detector.process(band, params) - 1) * band

    return deess


def _channel_first(output, channels: int, np):
    output = np.asarray(output)
    if output.ndim == 1 and channels == 1:
        return output[:, None]
    if output.ndim == 2 and output.shape[0] == channels:
        return output.T
    return None


def _render_effect(audio, rate: int, effect: dict, envelopes: dict[str, _Envelope], sidechains, registry, settings, np):
    kind, effect_id = effect["kind"], effect["id"]
    plugin, parameters, info, custom = None, {}, {}, None
    try:
        if kind == "external":
            plugin, parameters, info = _load_external(registry, effect, settings, "effect")
            _validate_external_automation(effect, {name: envelope.points for name, envelope in envelopes.items()}, parameters)
        elif _BUILTINS[kind][0] is not None:
            name = _BUILTINS[kind][0]
            factory = getattr(_pedalboard(), name, None)
            if factory is None:
                raise unavailable(f"pedalboard.{name}", "安装的 Pedalboard 未提供此内置效果。",
                                  action="install_compatible_plugin_host")
            fixed = {"wet_level": 1, "dry_level": 0} if kind == "reverb" else {"mix": 1} if kind == "delay" else {}
            plugin = factory(**effect["params"], **fixed)
        else:
            sidechain = None
            if kind == "sidechain_compressor":
                source = effect["sidechain_track_id"]
                if sidechains is None or source not in sidechains:
                    raise StudioError("sidechain_audio_unavailable", "侧链压缩缺少已渲染的侧链音轨。",
                                      details={"sidechain_track_id": source, "effect_id": effect_id},
                                      repair_actions=[{"action": "render_sidechain_track_before_target"}])
                sidechain = _float_audio(sidechains[source], np, track_id=source, field="sidechain")
                if len(sidechain) != len(audio):
                    raise StudioError("sidechain_length_mismatch", "侧链音轨与目标轨的帧数不同。",
                                      details={"sidechain_track_id": source, "expected_frames": len(audio),
                                               "actual_frames": len(sidechain), "effect_id": effect_id},
                                      repair_actions=[{"action": "render_tracks_on_same_timeline"}])
                info.update(sidechain_track_id=source, detector_block_frames=_DETECTOR_BLOCK)
            elif kind == "deess":
                info["detector_block_frames"] = _DETECTOR_BLOCK
            custom = _custom_effect(kind, audio, rate, sidechain, np)

        frames, channels = audio.shape
        minimum = channels + 1 if plugin is not None else 1
        if frames < minimum:
            raise StudioError("effect_range_too_short", "音频范围过短，插件无法可靠识别声道布局。",
                              details={"effect_id": effect_id, "minimum_frames": minimum, "actual_frames": frames},
                              repair_actions=[{"action": "render_larger_frame_range"}])
        block_size = _AUTOMATION_BLOCK if envelopes else 8192
        wet = np.empty_like(audio)
        written = 0
        defaults = dict(effect["params"])
        if kind == "external":
            for name in envelopes:
                if name != _WET_DRY_PARAMETER and name not in defaults:
                    defaults[name] = _read_normalized_parameter(parameters[name], name, effect["plugin_id"])
        for start, stop in _blocks(frames, block_size, minimum):
            values = defaults.copy()
            for name, envelope in envelopes.items():
                if name == _WET_DRY_PARAMETER:
                    continue
                values[name] = envelope.at(start, values[name])
                if kind == "external":
                    _set_parameter(parameters[name], name, values[name], effect["plugin_id"])
                elif plugin is not None:
                    setattr(plugin, name, values[name])
            if plugin is None:
                output = custom(audio[start:stop], values, start)
            else:
                payload = np.array(audio[start:stop].T, dtype=np.float32, order="C", copy=True)
                result = plugin.process(payload, rate, buffer_size=block_size, reset=start == 0)
                output = _channel_first(result, channels, np)
            if (output is None or output.ndim != 2 or output.shape[1] != channels or output.dtype.kind != "f"
                    or len(output) > frames - written or not np.isfinite(output).all()
                    or (output.size and _peak(output, np) > np.finfo(np.float32).max)):
                raise StudioError("invalid_effect_output", "效果输出的声道、长度或采样值无效。",
                                  details={"effect_id": effect_id, "kind": kind},
                                  repair_actions=[{"action": "verify_effect_parameters_or_plugin_format"}])
            wet[written:written + len(output)] = output
            written += len(output)
        if written != frames:
            raise StudioError("effect_output_short", "插件实际返回的 PCM 帧数不足，未补零或提交结果。",
                              details={"effect_id": effect_id, "kind": kind, "expected_frames": frames,
                                       "actual_frames": written, "reported_latency_samples": _latency(plugin)},
                              repair_actions=[{"action": "check_plugin_buffering_or_use_compatible_plugin"}])
        for start, stop in _blocks(frames, block_size, minimum):
            mix = envelopes[_WET_DRY_PARAMETER].at(start, effect["mix"]) if _WET_DRY_PARAMETER in envelopes else effect["mix"]
            if mix < 1:
                wet[start:stop] = wet[start:stop] * mix + audio[start:stop] * (1 - mix)
        if not np.isfinite(wet).all():
            raise StudioError("invalid_effect_output", "湿干混合产生了非有限采样值。",
                              details={"effect_id": effect_id}, repair_actions=[{"action": "reduce_effect_gain"}])
        wet_peak = _peak(wet, np)
        info.update(effect_id=effect_id, kind=kind, status="processed", peak_full_scale=wet_peak,
                    silent_output=wet_peak <= 1e-8, reported_latency_samples=_latency(plugin))
        if kind == "external":
            readback = set(defaults) | (set(envelopes) - {_WET_DRY_PARAMETER})
            info["normalized_parameters"] = {
                name: _read_normalized_parameter(parameters[name], name, effect["plugin_id"]) for name in sorted(readback)
            }
        return wet, info
    except StudioError:
        raise
    except Exception as exc:
        raise StudioError("effect_processing_failed", "效果后端无法完成实际音频处理。",
                          details={"effect_id": effect_id, "kind": kind, "plugin_id": effect.get("plugin_id"),
                                   "exception_type": type(exc).__name__, "diagnostic": safe_diagnostic(exc)[:320]},
                          repair_actions=[{"action": "verify_effect_parameters_or_plugin_compatibility",
                                           "effect_id": effect_id}]) from exc


def apply_effect_chain(samples, rate: int, track: dict, project: dict, settings: Settings, *, sidechains=None):
    """Return finite frame-major PCM and diagnostics. Input arrays and the project are unchanged."""
    np, _ = _pcm_dependencies()
    rate = _integer(rate, "sample_rate", 8_000, 384_000)
    audio = _float_audio(samples, np, track_id=track["id"], field="samples")
    chain = _chain(track.get("fx", []), rate, project, track["id"])
    mappings = _fx_envelopes(_automation(track.get("automation", []), chain, rate))
    tempo = TempoMap(project, sample_rate=rate) if mappings else None
    registry = _registry(settings) if any(
        item["kind"] == "external" and _active(item, mappings.get(item["id"], {})) for item in chain
    ) else {}
    diagnostics = []
    for effect in chain:
        points = mappings.get(effect["id"], {})
        if not _active(effect, points):
            diagnostics.append({"effect_id": effect["id"], "kind": effect["kind"], "status": "bypassed"})
            continue
        envelopes = {name: _Envelope(values, tempo) for name, values in points.items()}
        audio, info = _render_effect(audio, rate, effect, envelopes, sidechains, registry, settings, np)
        diagnostics.append(info)
    return audio, {"effects": diagnostics, "automation_block_frames": _AUTOMATION_BLOCK,
                   "automation_basis": "project_tick_to_frame_then_block_start"}


def _midi_messages(track: dict, tempo: TempoMap, frame_count: int, mido):
    notes, raw_events = track.get("notes", []), track.get("midi_events", [])
    if len(notes) > 100_000 or len(raw_events) > 100_000:
        raise StudioError("plugin_midi_budget", "插件乐器 MIDI 事件超过单轨渲染预算。",
                          repair_actions=[{"action": "render_shorter_midi_track"}])
    events = []
    latest_frame = 0
    ignored_meta = 0
    for note in notes:
        tick = note["start_tick"]
        end_tick = tick + note["length_ticks"]
        end_frame = tempo.tick_to_frame(end_tick)
        latest_frame = max(latest_frame, end_frame)
        channel, pitch = note["channel"], note["pitch"]
        off = note.get("off_type", "note_off")
        release = note.get("release_velocity", 0)
        if off not in ("note_off", "note_on") or off == "note_on" and release != 0:
            _invalid("notes.off_type", "音符结束必须是 note_off 或零速度 note_on。")
        try:
            events.append((tick, 2, 0, mido.Message("note_on", channel=channel, note=pitch, velocity=note["velocity"])))
            events.append((end_tick, 0, 0, mido.Message(off, channel=channel, note=pitch, velocity=release)))
        except (TypeError, ValueError) as exc:
            raise StudioError("invalid_plugin_note", "插件乐器音符参数无效。",
                              details={"note_id": note.get("id")}, repair_actions=[{"action": "correct_midi_note"}]) from exc
    for index, event in enumerate(raw_events):
        event_type = event.get("type")
        meta = event.get("is_meta", False)
        if type(meta) is not bool or event_type is not None and not isinstance(event_type, str):
            _invalid("midi_event", "MIDI 事件类型字段无效。", event_index=index)
        if meta or event_type in {"set_tempo", "time_signature", "track_name", "end_of_track"}:
            ignored_meta += 1
            continue
        try:
            tick = _integer(event["tick"], "midi_event.tick", 0, _MAX_TICK)
            order = _integer(event.get("order", index), "midi_event.order", 0, _MAX_TICK)
            message = (mido.Message.from_bytes(event["bytes"]) if "bytes" in event
                       else mido.Message.from_dict(event["message"]))
        except (ValueError, KeyError, TypeError, IndexError) as exc:
            raise StudioError("invalid_plugin_midi_event", "插件乐器无法读取某条 MIDI 消息。",
                              details={"event_index": index},
                              repair_actions=[{"action": "correct_midi_event"}]) from exc
        if message.type not in _MIDI_CHANNEL_MESSAGES:
            raise StudioError("unsupported_plugin_midi_event", "插件乐器只接收标准声道 MIDI 消息。",
                              details={"event_index": index, "type": message.type},
                              repair_actions=[{"action": "remove_unsupported_plugin_midi_event"}])
        priority = 0 if message.type == "note_off" or (message.type == "note_on" and message.velocity == 0) else 1
        if message.type == "note_on" and message.velocity > 0:
            priority = 2
        latest_frame = max(latest_frame, tempo.tick_to_frame(tick))
        events.append((tick, priority, order, message))
    if latest_frame > frame_count:
        raise StudioError("plugin_midi_outside_render", "指定渲染长度不能覆盖全部插件乐器 MIDI 事件。",
                          details={"required_frames": latest_frame, "actual_frames": frame_count},
                          repair_actions=[{"action": "extend_plugin_instrument_render_range"}])
    messages = [message.copy(time=float(tempo.tick_to_seconds(tick)))
                for tick, _, _, message in sorted(events, key=lambda event: event[:3])]
    if any(message.type == "note_on" and message.velocity > 0 and message.time >= frame_count / tempo.sample_rate
           for message in messages):
        raise StudioError("plugin_midi_outside_render", "渲染边界上的音符启动没有可用输出帧。",
                          details={"actual_frames": frame_count},
                          repair_actions=[{"action": "extend_plugin_instrument_render_range"}])
    return messages, latest_frame, ignored_meta


def _render_midi_frames(plugin, messages: list, frames: int, rate: int, channels: int, plugin_id: str, np):
    # Pedalboard 0.9.26 multiplies single-precision duration and rate then truncates.
    duration = np.float32(frames / rate)
    expected = int(np.float32(duration * np.float32(rate)))
    if expected < frames:
        duration = np.nextafter(duration, np.float32(math.inf))
        expected = int(np.float32(duration * np.float32(rate)))
    if expected < frames or expected * channels * 4 > _MAX_AUDIO_BYTES:
        raise _plugin_failure("plugin_midi_duration_unrepresentable", "插件宿主无法在预算内表达要求的渲染长度。",
                              plugin_id, "reduce_plugin_instrument_render_range", requested_frames=frames)
    try:
        output = plugin.process(messages, float(duration), rate, num_channels=channels, buffer_size=8192, reset=True)
    except Exception as exc:
        raise _plugin_failure("plugin_instrument_render_failed", "插件无法完成 MIDI 渲染。", plugin_id,
                              "verify_plugin_state_or_midi_channels", exc) from exc
    audio = _channel_first(output, channels, np)
    if (audio is None or len(audio) != expected or audio.dtype.kind != "f" or not np.isfinite(audio).all()
            or _peak(audio, np) > np.finfo(np.float32).max):
        raise _plugin_failure("invalid_plugin_instrument_output", "插件乐器的输出长度、声道或采样值无效。",
                              plugin_id, "verify_plugin_buffering_and_output_channels", expected_frames=expected,
                              actual_frames=len(audio) if audio is not None else None)
    return audio[:frames], expected


def render_plugin_instrument(track: dict, project: dict, settings: Settings, frame_count: int):
    np, _ = _pcm_dependencies()
    try:
        import mido
    except ImportError as exc:
        raise unavailable("mido", "插件乐器需要 mido 转换工程 MIDI 消息。",
                          action="install_studio_dependencies") from exc
    instrument = track.get("instrument", {})
    if instrument.get("backend") != "plugin" or set(instrument) - (_PLUGIN_STATE_FIELDS | {"backend", "params", "tail_seconds"}):
        _invalid("instrument", "插件乐器需要 backend=plugin、白名单 ID 与受支持的状态参数。")
    config = _plugin_config(instrument)
    rate = _integer(project["sample_rate"], "sample_rate", 8_000, 384_000)
    channels = _integer(project["channels"], "channels", 1, 2)
    frames = _integer(frame_count, "frame_count", 1, _MAX_AUDIO_BYTES // (channels * 4))
    tail = _number(instrument.get("tail_seconds", 0), "tail_seconds", 0, 10)
    messages, latest, ignored_meta = _midi_messages(track, TempoMap(project), frames, mido)
    tail_frames = math.ceil(tail * rate)
    if latest + tail_frames > frames:
        raise _plugin_failure("plugin_tail_exceeds_render", "全轨渲染长度不能覆盖声明的插件尾音。",
                              config["plugin_id"], "extend_render_to_cover_declared_tail",
                              required_frames=latest + tail_frames, actual_frames=frames)
    plugin, parameters, info = _load_external(_registry(settings), config, settings, "instrument")
    latency = _latency(plugin) or 0
    audio, rendered_frames = _render_midi_frames(plugin, messages, frames + latency, rate, channels, config["plugin_id"], np)
    reported = _latency(plugin)
    if reported is not None and reported != latency:
        latency = reported
        audio, rendered_frames = _render_midi_frames(plugin, messages, frames + latency, rate, channels, config["plugin_id"], np)
        if _latency(plugin) != latency:
            raise _plugin_failure("plugin_latency_unstable", "插件在相同渲染配置下报告的延迟变化，无法确认时间对齐。",
                                  config["plugin_id"], "verify_plugin_latency_mode")
    # This version's MIDI renderer exposes the unshifted plugin buffer.
    audio = np.ascontiguousarray(audio[latency:latency + frames], dtype=np.float32)
    sounded_notes = sum(message.type == "note_on" and message.velocity > 0 for message in messages)
    peak = _peak(audio, np)
    if sounded_notes and peak <= 1e-8:
        raise _plugin_failure("plugin_instrument_silent", "插件收到了发声 MIDI 音符，但渲染音频仍静音。",
                              config["plugin_id"], "check_plugin_activation_preset_and_midi_channel",
                              midi_note_on_count=sounded_notes, peak_full_scale=peak)
    parameter_readback = {
        name: _read_normalized_parameter(parameters[name], name, config["plugin_id"]) for name in config["params"]
    }
    return audio, {**info, "backend_rendered_frames": rendered_frames, "output_frames": frames,
                   "declared_tail_frames": tail_frames, "midi_message_count": len(messages),
                   "midi_note_on_count": sounded_notes, "ignored_meta_events": ignored_meta,
                   "reported_latency_samples": _latency(plugin), "latency_compensated_frames": latency,
                   "silent_output": peak <= 1e-8, "peak_full_scale": peak,
                   "normalized_parameters": parameter_readback}
