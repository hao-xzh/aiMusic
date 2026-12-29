"""Fixed tool dispatch used inside isolated workers; no generated code execution."""
from __future__ import annotations

from importlib import import_module
import json
from typing import Callable
from uuid import uuid4

from .capabilities import OPERATION_MODULES
from .errors import StudioError
from .project import validate_project, apply_operations
from .settings import Settings


def run_operation(tool: str, project: dict, arguments: dict, settings: Settings,
                  progress: Callable[[float, str], None]) -> dict:
    entry = OPERATION_MODULES.get(tool)
    if entry is None:
        raise StudioError("unknown_tool", "工作站未注册此工具。", details={"tool": tool},
                          repair_actions=[{"action": "get_studio_capabilities"}])
    settings.require_space()
    project = validate_project(project)
    module, function = entry
    result = getattr(import_module(f"pipo_studio.{module}"), function)(project, arguments, settings, progress)
    if not isinstance(result, dict):
        raise StudioError("invalid_backend_result", "工具未返回合法结果，工程未自动修改。")
    # Derived artifacts never silently overwrite edits made after the captured revision.
    result.setdefault("source_revision", project["revision"])
    result.setdefault("applied_revision", None)
    result.setdefault("listening_verified", False)
    proposed = result.get("proposed_operations")
    if proposed is not None:
        apply_operations(project, proposed)  # Validate the whole atomic proposal, without saving it.
        # Keep long arrangements out of the model context and IPC message limit.
        encoded = json.dumps(proposed, ensure_ascii=False, allow_nan=False)
        if len(encoded.encode("utf-8")) > 256 * 1024:
            relative = f"renders/{uuid4()}-operations.json"
            settings.require_space(len(encoded.encode("utf-8")))
            settings.resolve(relative, must_exist=False).write_text(encoded)
            result.pop("proposed_operations")
            result["proposed_operations_artifact"] = relative
            result.setdefault("artifacts", []).append(relative)
    return result
