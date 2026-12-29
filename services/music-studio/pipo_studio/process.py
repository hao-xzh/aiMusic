"""Bounded subprocess execution for fixed backend adapters."""
from __future__ import annotations

import os
from pathlib import Path
import re
import signal
import subprocess

from .errors import StudioError


def run(argv: list[str], *, timeout: int = 600, cwd: Path | None = None) -> str:
    if not argv or not all(isinstance(value, str) and "\0" not in value for value in argv):
        raise StudioError("invalid_backend_arguments", "后端执行参数无效。")
    # stdin is closed and no shell is involved. File-backed stderr bounds worker RAM.
    directory = Path(os.environ.get("PIPO_STUDIO_JOB_DIR", os.environ.get("TMPDIR", "/tmp")))
    directory.mkdir(parents=True, exist_ok=True)
    owned_job_group = bool(os.environ.get("PIPO_STUDIO_JOB_DIR"))
    import tempfile
    with tempfile.TemporaryFile(dir=directory) as log:
        try:
            process = subprocess.Popen(argv, stdin=subprocess.DEVNULL, stdout=log,
                                       stderr=subprocess.STDOUT, cwd=cwd, start_new_session=not owned_job_group)
        except OSError as error:
            raise StudioError("backend_start_failed", "无法启动配置的音频后端。",
                              details={"backend": Path(argv[0]).name, "exception_type": type(error).__name__},
                              repair_actions=[{"action": "verify_backend_installation"}]) from error
        try:
            code = process.wait(timeout=timeout)
        except BaseException as error:
            try:
                if owned_job_group:
                    process.kill()
                else:
                    os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            process.wait()
            if isinstance(error, subprocess.TimeoutExpired):
                raise StudioError("backend_timeout", "音频后端超过时间预算，已终止。",
                                  details={"backend": Path(argv[0]).name, "timeout_seconds": timeout},
                                  repair_actions=[{"action": "reduce_range_or_change_backend"}]) from error
            raise
        size = log.tell()
        log.seek(max(0, size - 16000))
        output = log.read().decode("utf-8", errors="replace")
    if code:
        # Signed URLs and credentials are not useful repair instructions.
        safe = re.sub(r"(?i)(token|api[_-]?key|authorization|password)([=: ]+)[^\s]+", r"\1\2[redacted]", output)
        safe = re.sub(r"https?://\S+", "[url]", safe)
        raise StudioError("backend_failed", "音频后端返回失败，请按诊断调整参数。",
                          details={"backend": Path(argv[0]).name, "exit_code": code, "diagnostic": safe[-6000:]},
                          repair_actions=[{"action": "inspect_backend_diagnostic_and_correct_parameters"}])
    return output
