"""Safe, actionable failures shared by every production operation."""
from __future__ import annotations

from typing import Any
import re


def safe_diagnostic(error: BaseException) -> str:
    text = str(error)[:2000]
    text = re.sub(r"(?i)(token|api[_-]?key|authorization|password)([=: ]+)[^\s]+", r"\1\2[redacted]", text)
    return re.sub(r"https?://\S+", "[url]", text)


class StudioError(Exception):
    def __init__(self, code: str, message: str, *, details: dict[str, Any] | None = None,
                 retryable: bool = False, repair_actions: list[dict[str, Any]] | None = None,
                 status_code: int = 422):
        super().__init__(message)
        self.code = code
        self.message = message
        self.details = details or {}
        self.retryable = retryable
        self.repair_actions = repair_actions or [{"action": "correct_request_using_failure_details"}]
        self.status_code = status_code

    def to_observation(self, *, stage: str = "execution") -> dict[str, Any]:
        return {"ok": False, "status": "failed", "error_code": self.code,
                "failure": {"code": self.code, "stage": stage, "reason": self.message,
                            "details": self.details, "retryable": self.retryable,
                            "unchanged_retry_allowed": False, "repair_actions": self.repair_actions}}


def unavailable(capability: str, reason: str, *, action: str = "configure_backend") -> StudioError:
    return StudioError("capability_unavailable", reason, status_code=503,
                       details={"capability": capability},
                       repair_actions=[{"action": action, "capability": capability}])
