"""Durable job queue for fixed, isolated workstation operations."""

from __future__ import annotations

from contextlib import closing
import fcntl
import json
import math
import multiprocessing
from multiprocessing.connection import wait
import os
import signal
import sqlite3
import threading
import time
from uuid import uuid4

from .capabilities import OPERATION_MODULES
from .errors import StudioError, safe_diagnostic
from .project import ProjectError, _integer, _json_copy, _project_id, _string
from .settings import Settings
from .store import ProjectStore, _dump, _utc_now


_MAX_ARGUMENT_BYTES = 256 * 1024
_MAX_MESSAGE_BYTES = 1024 * 1024
_POLL_SECONDS = 0.2

_SCHEMA = """
CREATE TABLE IF NOT EXISTS studio_jobs (
    job_id TEXT PRIMARY KEY,
    project_id TEXT NOT NULL REFERENCES studio_projects(id),
    expected_revision INTEGER NOT NULL,
    operation_id TEXT NOT NULL,
    tool TEXT NOT NULL,
    arguments TEXT NOT NULL,
    project_snapshot TEXT NOT NULL,
    state TEXT NOT NULL,
    attempt INTEGER NOT NULL DEFAULT 1,
    progress REAL NOT NULL DEFAULT 0,
    message TEXT NOT NULL DEFAULT '',
    cancel_requested INTEGER NOT NULL DEFAULT 0,
    result TEXT,
    error TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    UNIQUE (project_id, operation_id)
);
CREATE INDEX IF NOT EXISTS studio_jobs_queue ON studio_jobs (state, updated_at, job_id);
"""

_PUBLIC_FIELDS = (
    "job_id", "project_id", "expected_revision", "operation_id", "tool", "state", "attempt",
    "progress", "message", "created_at", "updated_at",
)


def _workspace(job_id: str, attempt: int) -> str:
    return f"jobs/{job_id}/attempt-{attempt}"


def _failure(code: str, reason: str, action: str, *, retryable: bool = False, **details) -> dict:
    return StudioError(
        code, reason, details=details, retryable=retryable, repair_actions=[{"action": action}],
    ).to_observation(stage="worker")


def _bounded_error(value, depth: int = 0, budget: list[int] | None = None):
    if budget is None:
        budget = [64]
    budget[0] -= 1
    if depth == 6 or budget[0] < 0:
        return "[已截断]"
    if isinstance(value, dict):
        return {key[:80]: _bounded_error(item, depth + 1, budget)
                for index, (key, item) in enumerate(value.items()) if index < 20 and isinstance(key, str)}
    if isinstance(value, list):
        return [_bounded_error(item, depth + 1, budget) for item in value[:20]]
    if isinstance(value, str):
        return value[:512]
    if value is None or type(value) is bool:
        return value
    if type(value) is int:
        return value if value.bit_length() <= 128 else "[整数已截断]"
    if type(value) is float and math.isfinite(value):
        return value
    return str(type(value).__name__)


def _error_observation(error: StudioError) -> dict:
    observation = _bounded_error(error.to_observation(stage="worker"))
    if len(_dump(observation)) <= 16 * 1024:
        return observation
    observation["failure"]["details"] = {"truncated": True}
    observation["failure"]["repair_actions"] = [{"action": "inspect_worker_inputs"}]
    return observation


def _worker_entry(sender, tool: str, snapshot: str, arguments: str, settings: Settings, workspace: str):
    """Child entry point. The only dispatcher is the workstation's operation registry."""
    def send(kind: str, **fields):
        body = _dump({"kind": kind, **fields}).encode("ascii")
        if len(body) > _MAX_MESSAGE_BYTES:
            raise StudioError("worker_result_too_large", "作业返回值超出队列上限，请缩小操作范围。",
                              repair_actions=[{"action": "reduce_operation_scope"}])
        sender.send_bytes(body)

    last_progress = 0.0

    def progress(fraction: float, message: str):
        nonlocal last_progress
        now = time.monotonic()
        if now - last_progress >= _POLL_SECONDS:
            if type(fraction) not in (int, float) or not 0 <= fraction <= 1:
                raise StudioError("invalid_worker_progress", "作业进度必须是 0 到 1 之间的数值。",
                                  repair_actions=[{"action": "check_worker_implementation"}])
            send("progress", progress=fraction, message=str(message)[:512])
            last_progress = now

    try:
        os.setsid()
        parent = multiprocessing.parent_process()
        if parent is not None:
            if wait([parent.sentinel], timeout=0):
                return

            def stop_when_orphaned():
                wait([parent.sentinel])
                os.killpg(os.getpgrp(), signal.SIGKILL)

            threading.Thread(target=stop_when_orphaned, daemon=True).start()
        os.environ["PIPO_STUDIO_JOB_DIR"] = workspace
        from .operations import run_operation

        result = run_operation(tool, json.loads(snapshot), json.loads(arguments), settings, progress)
        if not isinstance(result, dict):
            raise StudioError("invalid_worker_result", "制作操作没有返回 JSON 对象。",
                              repair_actions=[{"action": "check_worker_implementation"}])
        if result.get("ok") is False:
            failure = result.get("failure")
            if isinstance(failure, dict) and isinstance(failure.get("reason"), str) and failure["reason"].strip():
                send("failed", error=_bounded_error({
                    "ok": False, "status": "failed", "error_code": result.get("error_code"),
                    "failure": failure,
                    "artifacts": result.get("artifacts", []),
                }))
            else:
                send("failed", error=_failure(
                    "operation_failed_without_reason", "制作操作报告失败，但没有提供失败原因。",
                    "check_worker_implementation",
                ))
        else:
            try:
                send("completed", result=_json_copy(result, "worker_result"))
            except (ValueError, RecursionError) as exc:
                raise StudioError("invalid_worker_result", "制作操作返回了不可序列化的结果。",
                                  repair_actions=[{"action": "check_worker_implementation"}]) from exc
    except StudioError as error:
        send("failed", error=_error_observation(error))
    except ProjectError as error:
        send("failed", error=_failure(error.code, error.message, "correct_project_operations", **error.details))
    except ModuleNotFoundError as error:
        send("failed", error=_failure("backend_dependency_missing", "制作后端依赖尚未安装。", "install_backend_dependencies",
                                      module=error.name))
    except Exception as error:
        send("failed", error=_failure(
            "worker_exception", "制作操作抛出未处理的异常。", "check_worker_implementation",
            exception_type=type(error).__name__, diagnostic=safe_diagnostic(error),
        ))
    finally:
        sender.close()


class JobManager:
    def __init__(self, settings: Settings, store: ProjectStore):
        self.settings = settings
        self.store = store
        self._context = multiprocessing.get_context("spawn")
        self._lifecycle_lock = threading.Lock()
        self._stopping = threading.Event()
        self._workers: list[threading.Thread] = []
        self._owner = None
        _integer(settings.worker_count, "worker_count", 1)
        _integer(settings.job_timeout_seconds, "job_timeout_seconds", 1)
        with closing(self._connect()) as db:
            db.executescript(_SCHEMA)

    def _connect(self) -> sqlite3.Connection:
        db = sqlite3.connect(self.store.path)
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA foreign_keys = ON")
        return db

    def start(self) -> None:
        with self._lifecycle_lock:
            if self._owner is not None:
                return
            owner = (self.settings.data_root / "studio-worker.lock").open("a+b")
            try:
                try:
                    fcntl.flock(owner, fcntl.LOCK_EX | fcntl.LOCK_NB)
                except BlockingIOError as exc:
                    raise StudioError(
                        "worker_already_running", "该制作数据目录已有一个运行中的工作站队列。",
                        status_code=409, repair_actions=[{"action": "connect_to_running_workstation"}],
                    ) from exc
                with closing(self._connect()) as db, db:
                    db.execute(
                        """UPDATE studio_jobs SET state = 'interrupted', error = ?, updated_at = ?,
                           cancel_requested = 0 WHERE state = 'running'""",
                        (_dump(_failure(
                            "worker_interrupted", "上次工作站退出前未保存作业终态。", "retry_job", retryable=True,
                        )), _utc_now()),
                    )
                self._stopping.clear()
                for index in range(self.settings.worker_count):
                    worker = threading.Thread(target=self._run_queue, name=f"studio-worker-{index}", daemon=True)
                    worker.start()
                    self._workers.append(worker)
            except BaseException:
                self._stop_threads()
                owner.close()
                raise
            self._owner = owner

    def _stop_threads(self):
        self._stopping.set()
        for worker in self._workers:
            worker.join()
        self._workers.clear()

    def stop(self) -> None:
        with self._lifecycle_lock:
            if self._owner is None:
                return
            self._stop_threads()
            self._owner.close()
            self._owner = None

    @staticmethod
    def _public(row: sqlite3.Row) -> dict:
        return {
            **{key: row[key] for key in _PUBLIC_FIELDS},
            "cancel_requested": bool(row["cancel_requested"]),
            "workspace": _workspace(row["job_id"], row["attempt"]),
            "result": json.loads(row["result"]) if row["result"] is not None else None,
            "error": json.loads(row["error"]) if row["error"] is not None else None,
        }

    @staticmethod
    def _read(db: sqlite3.Connection, job_id: str) -> sqlite3.Row:
        row = db.execute("SELECT * FROM studio_jobs WHERE job_id = ?", (job_id,)).fetchone()
        if row is None:
            raise StudioError("job_not_found", "找不到此制作作业。", status_code=404,
                              details={"job_id": job_id}, repair_actions=[{"action": "list_jobs"}])
        return row

    def submit(self, tool: str, project_id: str, expected_revision: int, operation_id: str, arguments: dict) -> dict:
        _string(tool, "tool")
        project_id = _project_id(project_id)
        _integer(expected_revision, "expected_revision", 0)
        _string(operation_id, "operation_id")
        if not isinstance(arguments, dict):
            raise StudioError("invalid_job_arguments", "作业参数必须是 JSON 对象。",
                              repair_actions=[{"action": "read_tool_parameters"}])
        payload = _dump(_json_copy(arguments, "arguments"))
        if len(payload) > _MAX_ARGUMENT_BYTES:
            raise StudioError("job_arguments_too_large", "作业参数过大，请改用已登记的素材和工程对象。",
                              status_code=413, repair_actions=[{"action": "reference_registered_assets"}])

        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            existing = db.execute(
                "SELECT * FROM studio_jobs WHERE project_id = ? AND operation_id = ?",
                (project_id, operation_id),
            ).fetchone()
            if existing is not None:
                if (existing["tool"], existing["expected_revision"], existing["arguments"]) != (
                    tool, expected_revision, payload,
                ):
                    raise StudioError(
                        "operation_id_conflict", "此操作 ID 已用于不同的制作请求。", status_code=409,
                        details={"job_id": existing["job_id"], "operation_id": operation_id},
                        repair_actions=[{"action": "use_new_operation_id_for_changed_request"}],
                    )
                return self._public(existing)
            if tool not in OPERATION_MODULES:
                raise StudioError("unknown_tool", "工作站未注册此作业工具。",
                                  details={"tool": tool[:64]}, repair_actions=[{"action": "get_studio_capabilities"}])
            snapshot = self.store.get(project_id)
            if snapshot["revision"] != expected_revision:
                raise StudioError(
                    "revision_conflict", "工程修订已变化，作业未进入队列。", status_code=409,
                    details={"expected_revision": expected_revision, "actual_revision": snapshot["revision"]},
                    repair_actions=[{"action": "reload_project_revision"}],
                )
            job_id = str(uuid4())
            now = _utc_now()
            db.execute(
                """INSERT INTO studio_jobs (job_id, project_id, expected_revision, operation_id,
                   tool, arguments, project_snapshot, state, created_at, updated_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, 'queued', ?, ?)""",
                (job_id, project_id, expected_revision, operation_id, tool, payload, _dump(snapshot), now, now),
            )
            return self._public(self._read(db, job_id))

    def get(self, job_id: str) -> dict:
        with closing(self._connect()) as db:
            return self._public(self._read(db, _string(job_id, "job_id")))

    def list(self, project_id: str | None = None) -> list[dict]:
        with closing(self._connect()) as db:
            if project_id is None:
                rows = db.execute("SELECT * FROM studio_jobs ORDER BY created_at DESC, job_id")
            else:
                rows = db.execute(
                    "SELECT * FROM studio_jobs WHERE project_id = ? ORDER BY created_at DESC, job_id",
                    (_project_id(project_id),),
                )
            return [self._public(row) for row in rows]

    def cancel(self, job_id: str) -> dict:
        _string(job_id, "job_id")
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            row = self._read(db, job_id)
            if row["state"] == "queued":
                self._save_terminal(db, job_id, "cancelled", error=self._cancelled())
            elif row["state"] == "running" and not row["cancel_requested"]:
                db.execute("UPDATE studio_jobs SET cancel_requested = 1, updated_at = ? WHERE job_id = ?",
                           (_utc_now(), job_id))
            return self._public(self._read(db, job_id))

    def retry(self, job_id: str, expected_attempt: int | None = None) -> dict:
        _string(job_id, "job_id")
        if expected_attempt is not None and (type(expected_attempt) is not int or not 1 <= expected_attempt < 2**63):
            raise StudioError("invalid_job_attempt", "expected_attempt 必须是有效的正整数作业尝试编号。",
                              repair_actions=[{"action": "get_job"}])
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            row = self._read(db, job_id)
            if expected_attempt is not None:
                if row["attempt"] == expected_attempt + 1:
                    return self._public(row)
                if row["attempt"] != expected_attempt:
                    raise StudioError(
                        "job_attempt_conflict", "作业尝试编号已变化，未再次重试。", status_code=409,
                        details={"job_id": job_id, "expected_attempt": expected_attempt,
                                 "actual_attempt": row["attempt"], "state": row["state"]},
                        repair_actions=[{"action": "get_job"}],
                    )
            if row["state"] in ("queued", "running"):
                if expected_attempt is None:
                    return self._public(row)
                raise StudioError(
                    "job_attempt_still_active", "指定尝试仍在运行或排队，未启动新的尝试。", status_code=409,
                    details={"job_id": job_id, "attempt": row["attempt"], "state": row["state"]},
                    repair_actions=[{"action": "get_job"}],
                )
            error = json.loads(row["error"]) if row["error"] is not None else {}
            if row["state"] not in ("interrupted", "cancelled") and not (
                row["state"] == "failed" and error.get("failure", {}).get("retryable") is True
            ):
                raise StudioError(
                    "job_not_retryable", "该状态的作业无法用相同请求重试。", status_code=409,
                    details={"job_id": job_id, "state": row["state"]},
                    repair_actions=[{"action": "inspect_existing_job_result"}],
                )
            db.execute(
                """UPDATE studio_jobs SET state = 'queued', attempt = attempt + 1, progress = 0,
                   message = '', result = NULL, error = NULL, cancel_requested = 0, updated_at = ?
                   WHERE job_id = ?""",
                (_utc_now(), job_id),
            )
            return self._public(self._read(db, job_id))

    @staticmethod
    def _cancelled() -> dict:
        return _failure("job_cancelled", "制作作业已取消。", "retry_job", retryable=True)

    @staticmethod
    def _cancel_requested(db, job_id: str) -> bool:
        return bool(db.execute("SELECT cancel_requested FROM studio_jobs WHERE job_id = ?", (job_id,)).fetchone()[0])

    @staticmethod
    def _save_terminal(db, job_id: str, state: str, *, result=None, error=None):
        db.execute(
            """UPDATE studio_jobs SET state = ?, result = ?, error = ?, cancel_requested = 0,
               progress = CASE WHEN ? = 'completed' THEN 1 ELSE progress END, updated_at = ?
               WHERE job_id = ?""",
            (state, _dump(result) if result is not None else None, _dump(error) if error is not None else None,
             state, _utc_now(), job_id),
        )

    def _claim(self) -> sqlite3.Row | None:
        with closing(self._connect()) as db, db:
            row = db.execute(
                "SELECT * FROM studio_jobs WHERE state = 'queued' ORDER BY updated_at, job_id LIMIT 1",
            ).fetchone()
            if row is None:
                return None
            updated = db.execute(
                """UPDATE studio_jobs SET state = 'running', updated_at = ?
                   WHERE job_id = ? AND state = 'queued' AND attempt = ?""",
                (_utc_now(), row["job_id"], row["attempt"]),
            )
            return row if updated.rowcount == 1 else None

    def _run_queue(self):
        while not self._stopping.is_set():
            job = self._claim()
            if job is None:
                self._stopping.wait(_POLL_SECONDS)
            else:
                self._execute(job)

    @staticmethod
    def _kill(process, *, completed: bool = False):
        if process.pid is None:
            return
        # A result can reach the pipe just before the child exits. Reap successful
        # workers normally instead of signalling a disappearing Darwin process group.
        if completed:
            process.join(timeout=1)
        if not process.is_alive():
            process.join()
            return
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        except PermissionError:
            # Group signalling may be denied while the owned child is still terminable.
            if process.is_alive():
                process.kill()
        if process.is_alive():
            process.kill()
        process.join(timeout=5)
        if process.is_alive():
            raise StudioError("worker_cleanup_failed", "制作进程未能在回收期限内退出。",
                              details={"pid": process.pid}, repair_actions=[{"action": "stop_owned_worker_and_restart_workstation"}])

    def _execute(self, job: sqlite3.Row):
        job_id = job["job_id"]
        try:
            with closing(self._connect()) as db:
                cancelled = self._cancel_requested(db, job_id)
            if cancelled:
                terminal = {"kind": "cancelled", "error": self._cancelled()}
            elif self._stopping.is_set():
                terminal = self._interrupted()
            else:
                self.settings.require_space()
                workspace = self.settings.resolve(_workspace(job_id, job["attempt"]), must_exist=False)
                workspace.mkdir(parents=True, exist_ok=True)
                terminal = self._supervise(job, str(workspace))
        except StudioError as error:
            terminal = {"kind": "failed", "error": _error_observation(error)}
        except Exception as error:
            terminal = {"kind": "failed", "error": _failure(
                "worker_start_failed", "工作站无法启动或监管制作进程。", "check_workstation_environment",
                exception_type=type(error).__name__, diagnostic=safe_diagnostic(error), errno=getattr(error, "errno", None),
            )}

        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            row = self._read(db, job_id)
            if row["cancel_requested"]:
                terminal = {"kind": "cancelled", "error": self._cancelled()}
            self._save_terminal(db, job_id, terminal["kind"], result=terminal.get("result"), error=terminal.get("error"))

    @staticmethod
    def _interrupted() -> dict:
        return {"kind": "interrupted", "error": _failure(
            "worker_interrupted", "工作站停止时作业仍在运行。", "retry_job", retryable=True,
        )}

    def _supervise(self, job: sqlite3.Row, workspace: str) -> dict:
        receiver, sender = self._context.Pipe(duplex=False)
        process = self._context.Process(
            target=_worker_entry,
            args=(sender, job["tool"], job["project_snapshot"], job["arguments"], self.settings, workspace),
            daemon=False,
        )
        terminal = None
        try:
            started = time.monotonic()
            process.start()
            sender.close()
            with closing(self._connect()) as db:
                terminal = self._monitor(db, job["job_id"], process, receiver, started)
                return terminal
        finally:
            sender.close()
            receiver.close()
            self._kill(process, completed=terminal is not None and terminal.get("kind") in {"completed", "failed"})
            process.close()

    def _monitor(self, db, job_id: str, process, receiver, started: float) -> dict:
        while True:
            if self._stopping.is_set():
                return self._interrupted()
            if self._cancel_requested(db, job_id):
                return {"kind": "cancelled", "error": self._cancelled()}
            remaining = self.settings.job_timeout_seconds - (time.monotonic() - started)
            if remaining <= 0:
                return {"kind": "failed", "error": _failure(
                    "job_timeout", "制作作业达到工作站时间上限。", "reduce_operation_scope",
                    timeout_seconds=self.settings.job_timeout_seconds,
                )}
            if not receiver.poll(min(remaining, _POLL_SECONDS)):
                continue
            try:
                message = json.loads(receiver.recv_bytes(_MAX_MESSAGE_BYTES))
            except EOFError:
                process.join(timeout=_POLL_SECONDS)
                return {"kind": "failed", "error": _failure(
                    "worker_exited_without_result", "制作进程退出前未返回结果。", "check_worker_environment",
                    exit_code=process.exitcode,
                )}
            if message["kind"] != "progress":
                return message
            with db:
                db.execute(
                    """UPDATE studio_jobs SET progress = ?, message = ?, updated_at = ?
                       WHERE job_id = ? AND progress <= ?""",
                    (message["progress"], message["message"], _utc_now(), job_id, message["progress"]),
                )
