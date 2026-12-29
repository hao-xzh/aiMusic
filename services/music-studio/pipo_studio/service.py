"""Authenticated local API sharing one project owner and a persistent worker queue."""
from __future__ import annotations

from contextlib import asynccontextmanager, contextmanager
import errno
import hmac
import json
import logging
import os
from pathlib import Path
from typing import Any
from uuid import UUID, uuid4

from fastapi import Depends, FastAPI, Header, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import FileResponse, JSONResponse
from pydantic import BaseModel, Field

from . import __version__
from .capabilities import DIRECT_TOOLS, OPERATION_MODULES, capabilities
from .errors import StudioError
from .jobs import JobManager
from .project import ProjectError
from .settings import Settings
from .store import ProjectStore

log = logging.getLogger(__name__)

_UPLOAD_SUFFIXES = {"wav", "flac", "mp3", "m4a", "aac", "ogg", "opus", "mp4", "aif", "aiff", "mid", "midi", "zip"}


class ToolRequest(BaseModel):
    tool: str = Field(min_length=1, max_length=100)
    project_id: str | None = None
    expected_revision: int | None = Field(default=None, ge=0)
    operation_id: str | None = Field(default=None, min_length=1, max_length=200)
    arguments: dict[str, Any] = Field(default_factory=dict)


def project_failure(error: ProjectError) -> StudioError:
    action = "read_project_and_rebase" if error.code == "revision_conflict" else "correct_parameters"
    return StudioError(error.code, error.message, details=error.details,
                       repair_actions=[{"action": action}],
                       status_code=409 if error.code.endswith("conflict") else 422)


def _upload_suffix(filename: str) -> str:
    suffix = filename.rsplit(".", 1)[-1].lower()
    if suffix not in _UPLOAD_SUFFIXES:
        raise StudioError("unsupported_file_type", "请选择音频、MIDI 或工程 ZIP 文件。")
    return suffix


async def _stream_upload(request: Request, temporary: Path, settings: Settings) -> int:
    size = 0
    with temporary.open("xb") as stream:
        async for chunk in request.stream():
            size += len(chunk)
            if size > settings.max_upload_bytes:
                raise StudioError("upload_too_large", "素材超过当前工作站单文件限制。", status_code=413,
                                  details={"maximum_bytes": settings.max_upload_bytes})
            settings.require_space(len(chunk))
            stream.write(chunk)
        stream.flush()
        os.fsync(stream.fileno())
    if not size:
        raise StudioError("empty_upload", "上传文件为空。")
    return size


def _upload_id(raw: str) -> str:
    try:
        return str(UUID(raw))
    except ValueError as exc:
        raise StudioError("invalid_upload_id", "upload_id 必须为 UUID。",
                          repair_actions=[{"action": "use_valid_upload_uuid"}]) from exc


def _upload_directory(settings: Settings) -> Path:
    directory = settings.resolve("uploads", must_exist=False)
    if directory != settings.data_root.resolve() / "uploads":
        raise StudioError("invalid_upload_receipt_directory", "上传回执目录不能通过符号链接重定向。", status_code=500)
    return directory


@contextmanager
def _upload_lock(directory: Path, upload_id: str):
    try:
        import fcntl
    except ImportError as exc:
        raise StudioError("upload_lock_unavailable", "当前系统无法锁定幂等上传 ID。", status_code=503) from exc
    # Keep the lock file so concurrent callers and restarted workers use the same inode.
    fd = os.open(directory / f"{upload_id}.lock", os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    try:
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            if exc.errno not in {errno.EACCES, errno.EAGAIN, errno.EWOULDBLOCK}:
                raise
            raise StudioError("upload_in_progress", "同一上传 ID 正在处理，请稍后查询原回执。",
                              status_code=409, retryable=True,
                              repair_actions=[{"action": "get_upload_receipt", "upload_id": upload_id}]) from exc
        yield
    finally:
        os.close(fd)


def _sync_directory(directory: Path) -> None:
    fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def _upload_conflict(upload_id: str) -> StudioError:
    return StudioError("upload_id_conflict", "该上传 ID 已绑定其他文件名或内容，原素材未被覆盖。",
                       status_code=409, details={"upload_id": upload_id},
                       repair_actions=[{"action": "use_new_upload_id_for_different_input"}])


def _receipt_unavailable(upload_id: str) -> StudioError:
    return StudioError("upload_receipt_unavailable", "已记录的上传回执或素材无法完整读取。",
                       status_code=500, details={"upload_id": upload_id},
                       repair_actions=[{"action": "inspect_workstation_upload_storage"}])


def _upload_storage_failed(upload_id: str, error: OSError) -> StudioError:
    return StudioError("upload_storage_failed", "上传数据或回执无法可靠读写，未确认上传完成。",
                       status_code=500, retryable=True, details={"upload_id": upload_id, "errno": error.errno},
                       repair_actions=[{"action": "get_upload_receipt", "upload_id": upload_id}])


def _valid_upload_name(filename: str) -> bool:
    return 0 < len(filename) <= 1024 and "/" not in filename and "\\" not in filename and filename.isprintable()


def _load_upload_receipt(receipt_path: Path, upload_id: str) -> dict | None:
    if receipt_path.is_symlink():
        raise _receipt_unavailable(upload_id)
    try:
        with receipt_path.open("rb") as stream:
            data = stream.read(16_385)
    except FileNotFoundError:
        return None
    try:
        if len(data) > 16_384:
            raise ValueError("receipt too large")
        receipt = json.loads(data)
        filename = receipt["filename"]
        suffix = filename.rsplit(".", 1)[-1].lower()
        if (not isinstance(filename, str) or not _valid_upload_name(filename) or suffix not in _UPLOAD_SUFFIXES
                or receipt["artifact"] != f"media/{upload_id}.{suffix}"
                or type(receipt["bytes"]) is not int or receipt["bytes"] <= 0
                or type(receipt["mtime_ns"]) is not int):
            raise ValueError("invalid receipt")
        return receipt
    except (AttributeError, KeyError, TypeError, ValueError) as exc:
        raise _receipt_unavailable(upload_id) from exc


def _save_upload_receipt(path: Path, receipt: dict) -> None:
    temporary = path.with_suffix(".receipt.part")
    temporary.unlink(missing_ok=True)
    try:
        with temporary.open("xb") as stream:
            stream.write(json.dumps(receipt, ensure_ascii=False).encode("utf-8"))
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def _upload_destination(settings: Settings, artifact: str, upload_id: str) -> Path:
    target = settings.resolve(artifact, must_exist=False)
    if target != settings.data_root.resolve() / artifact:
        raise _receipt_unavailable(upload_id)
    return target


def _finish_upload(receipt: dict, staged: Path, settings: Settings, upload_id: str) -> Path:
    target = _upload_destination(settings, receipt["artifact"], upload_id)
    if staged.is_symlink():
        raise _receipt_unavailable(upload_id)
    if staged.exists():
        staged_stat = staged.stat()
        if (not staged.is_file() or staged_stat.st_size != receipt["bytes"]
                or staged_stat.st_mtime_ns != receipt["mtime_ns"]):
            raise _receipt_unavailable(upload_id)
        # Persist both the prepared receipt and the staged file's directory entry
        # before exposing the immutable artifact. Recovery may finish this link.
        _sync_directory(staged.parent)
        _sync_directory(staged.parent.parent)
        try:
            os.link(staged, target)
        except FileExistsError:
            if not target.is_file() or not os.path.samestat(target.stat(), staged_stat):
                raise _upload_conflict(upload_id) from None
        _sync_directory(target.parent)
        staged.unlink()
        _sync_directory(staged.parent)
    if not target.is_file():
        raise _receipt_unavailable(upload_id)
    target_stat = target.stat()
    if target_stat.st_size != receipt["bytes"] or target_stat.st_mtime_ns != receipt["mtime_ns"]:
        raise _receipt_unavailable(upload_id)
    return target


def _upload_result(receipt: dict) -> dict:
    return {"artifact": receipt["artifact"], "bytes": receipt["bytes"],
            "name": receipt["filename"][:200], "registered_in_project": False}


async def _check_upload_replay(request: Request, target: Path, size: int, upload_id: str) -> None:
    remaining = size
    with target.open("rb") as source:
        async for chunk in request.stream():
            if len(chunk) > remaining:
                raise _upload_conflict(upload_id)
            for offset in range(0, len(chunk), 1024**2):
                block = memoryview(chunk)[offset:offset + 1024**2]
                if source.read(len(block)) != block:
                    raise _upload_conflict(upload_id)
            remaining -= len(chunk)
    if remaining:
        raise _upload_conflict(upload_id)


async def _upload_once(request: Request, filename: str, raw_id: str, settings: Settings) -> dict:
    upload_id = _upload_id(raw_id)
    directory = _upload_directory(settings)
    directory.mkdir(mode=0o700, exist_ok=True)
    receipt_path = directory / f"{upload_id}.json"
    staged = directory / f"{upload_id}.audio.part"
    with _upload_lock(directory, upload_id):
        receipt = _load_upload_receipt(receipt_path, upload_id)
        if receipt is not None:
            if filename != receipt["filename"]:
                raise _upload_conflict(upload_id)
            target = _finish_upload(receipt, staged, settings, upload_id)
            await _check_upload_replay(request, target, receipt["bytes"], upload_id)
            return _upload_result(receipt)
        if not _valid_upload_name(filename):
            raise StudioError("invalid_upload_filename", "幂等上传需要文件名，不能包含路径或控制字符。")
        artifact = f"media/{upload_id}.{_upload_suffix(filename)}"
        if _upload_destination(settings, artifact, upload_id).exists():
            raise _upload_conflict(upload_id)
        settings.require_space()
        staged.unlink(missing_ok=True)
        try:
            size = await _stream_upload(request, staged, settings)
            receipt = {"artifact": artifact, "bytes": size, "filename": filename,
                       "mtime_ns": staged.stat().st_mtime_ns}
            _save_upload_receipt(receipt_path, receipt)
            _finish_upload(receipt, staged, settings, upload_id)
        finally:
            if not receipt_path.exists():
                staged.unlink(missing_ok=True)
        return _upload_result(receipt)


def create_app(settings: Settings | None = None) -> FastAPI:
    settings = settings or Settings.from_env()
    settings.prepare()
    token = settings.token()
    store = ProjectStore(settings.data_root)
    jobs = JobManager(settings, store)

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        jobs.start()
        try:
            yield
        finally:
            jobs.stop()

    app = FastAPI(title="Pipo Music Studio", version=__version__, lifespan=lifespan,
                  docs_url=None, redoc_url=None, openapi_url=None)

    @app.middleware("http")
    async def bound_json_requests(request: Request, call_next):
        if request.url.path == "/v1/tools":
            body = bytearray()
            async for chunk in request.stream():
                body.extend(chunk)
                if len(body) > 4 * 1024**2:
                    error = StudioError("request_too_large", "工具请求超过 4 MiB，请拆分编辑批次。", status_code=413)
                    return JSONResponse(error.to_observation(stage="validation"), status_code=413)
            request._body = bytes(body)
        return await call_next(request)

    async def authorize(authorization: str | None = Header(default=None)):
        if not authorization or not hmac.compare_digest(authorization, f"Bearer {token}"):
            raise StudioError("unauthorized", "工作站配对令牌缺失或不匹配。", status_code=401,
                              repair_actions=[{"action": "pair_workstation"}])

    @app.exception_handler(StudioError)
    async def studio_error(_: Request, error: StudioError):
        return JSONResponse(error.to_observation(), status_code=error.status_code)

    @app.exception_handler(ProjectError)
    async def project_error(_: Request, error: ProjectError):
        return await studio_error(_, project_failure(error))

    @app.exception_handler(RequestValidationError)
    async def invalid_request(_: Request, error: RequestValidationError):
        details = [{"field": ".".join(map(str, e["loc"])), "reason": e["msg"]} for e in error.errors()[:20]]
        failure = StudioError("invalid_arguments", "请求参数不符合工具协议。", details={"fields": details},
                              repair_actions=[{"action": "correct_parameters"}])
        return JSONResponse(failure.to_observation(stage="validation"), status_code=422)

    @app.exception_handler(Exception)
    async def unexpected(_: Request, error: Exception):
        log.exception("Studio request failed")
        failure = StudioError("internal_error", "工作站内部处理异常；未确认成功，请查询作业或最新工程。",
                              details={"exception_type": type(error).__name__}, status_code=500,
                              repair_actions=[{"action": "inspect_job_and_project_before_retry"}])
        return JSONResponse(failure.to_observation(), status_code=500)

    @app.get("/healthz")
    def health():
        return {"status": "ok", "version": __version__}

    @app.get("/v1/capabilities", dependencies=[Depends(authorize)])
    def get_capabilities():
        return capabilities(settings)

    @app.post("/v1/uploads", dependencies=[Depends(authorize)])
    async def upload(request: Request, filename: str = "audio.wav", upload_id: str | None = None):
        # Raw streamed uploads avoid multipart buffering; only generated names reach disk.
        if upload_id is not None:
            try:
                return {"ok": True, "status": "uploaded", **await _upload_once(request, filename, upload_id, settings)}
            except OSError as exc:
                raise _upload_storage_failed(_upload_id(upload_id), exc) from exc
        suffix = _upload_suffix(filename)
        settings.require_space()
        relative = f"media/{uuid4()}.{suffix}"
        destination = settings.resolve(relative, must_exist=False)
        temporary = settings.data_root / "tmp" / f"upload-{uuid4()}.part"
        try:
            size = await _stream_upload(request, temporary, settings)
            os.replace(temporary, destination)
        except BaseException:
            temporary.unlink(missing_ok=True)
            raise
        return {"ok": True, "status": "uploaded", "artifact": relative, "bytes": size,
                "name": filename[:200], "registered_in_project": False}

    @app.get("/v1/uploads/{upload_id}", dependencies=[Depends(authorize)])
    def get_upload(upload_id: str):
        upload_id = _upload_id(upload_id)
        try:
            directory = _upload_directory(settings)
            if not directory.exists():
                return {"ok": True, "found": False}
            receipt_path = directory / f"{upload_id}.json"
            lock_path = directory / f"{upload_id}.lock"
            if not (receipt_path.exists() or receipt_path.is_symlink() or lock_path.exists() or lock_path.is_symlink()):
                return {"ok": True, "found": False}
            with _upload_lock(directory, upload_id):
                receipt = _load_upload_receipt(receipt_path, upload_id)
                if receipt is None:
                    return {"ok": True, "found": False}
                _finish_upload(receipt, directory / f"{upload_id}.audio.part", settings, upload_id)
                return {"ok": True, "found": True, **_upload_result(receipt)}
        except OSError as exc:
            raise _upload_storage_failed(upload_id, exc) from exc

    @app.get("/v1/artifacts/{artifact_path:path}", dependencies=[Depends(authorize)])
    def download(artifact_path: str):
        # Never expose pairing secrets, job database or arbitrary paths via artifact route.
        if artifact_path.split("/", 1)[0] not in {"media", "renders"}:
            raise StudioError("artifact_access_denied", "只能下载制作媒体或渲染成品。", status_code=403)
        path = settings.resolve(artifact_path)
        return FileResponse(path, filename=path.name)

    @app.post("/v1/tools", dependencies=[Depends(authorize)])
    def execute(request: ToolRequest):
        tool, args = request.tool, request.arguments
        if tool not in DIRECT_TOOLS and tool not in OPERATION_MODULES:
            raise StudioError("unknown_tool", "工作站未注册此工具。", details={"tool": tool},
                              repair_actions=[{"action": "get_studio_capabilities"}])
        if tool == "get_studio_capabilities":
            result = capabilities(settings)
        elif tool == "scan_instruments":
            from .instruments import scan_instruments
            result = scan_instruments({}, args, settings, lambda *_: None)
            result.update(read_only=True, requires_project=False, requires_revision=False, requires_operation_id=False)
        elif tool == "list_projects":
            result = {"projects": store.list_projects()}
        elif tool == "open_project":
            if request.project_id:
                result = {"project": store.get(request.project_id)}
            else:
                # Require caller-generated UUID for safe create retries.
                if not args.get("project_id"):
                    raise StudioError("missing_project_id", "新建工程需要固定 UUID，保证重试不重复创建。")
                try:
                    project = store.create(args.get("name", "新歌曲"), project_id=args["project_id"],
                                           sample_rate=args.get("sample_rate", 48000), channels=args.get("channels", 2))
                except ProjectError as error:
                    if error.code != "project_exists":
                        raise
                    project = store.get(args["project_id"])
                    if any(project[field] != args.get(field, default) for field, default in
                           (("name", "新歌曲"), ("sample_rate", 48000), ("channels", 2))):
                        raise StudioError("project_identity_conflict", "此工程 ID 已存在且创建参数不同，请读取已有工程或生成新 UUID。",
                                          status_code=409, repair_actions=[{"action": "read_project"}])
                result = {"project": project}
        elif tool in {"get_job", "list_jobs", "cancel_job", "retry_job"}:
            if tool == "list_jobs":
                result = {"jobs": jobs.list(request.project_id)}
            else:
                job_id = args.get("job_id")
                if not isinstance(job_id, str) or not job_id:
                    raise StudioError("invalid_job_id", "必须指定已有作业 ID。")
                if tool == "retry_job":
                    if "expected_attempt" in args and args["expected_attempt"] is None:
                        raise StudioError("invalid_job_attempt", "expected_attempt 必须是有效的正整数作业尝试编号。",
                                          repair_actions=[{"action": "get_job"}])
                    result = jobs.retry(job_id, expected_attempt=args.get("expected_attempt"))
                else:
                    result = getattr(jobs, {"get_job": "get", "cancel_job": "cancel"}[tool])(job_id)
        else:
            if not request.project_id:
                raise StudioError("missing_project_id", "工具需要工程 ID。")
            if tool == "read_project":
                result = {"project": store.get(request.project_id)}
            else:
                if request.expected_revision is None or request.operation_id is None:
                    raise StudioError("missing_revision_or_operation", "编辑/作业必须指定当前修订和唯一操作 ID。",
                                      repair_actions=[{"action": "read_project"}])
                common = (request.project_id, request.expected_revision, request.operation_id)
                if tool in {"apply_project_ops", "apply_job_result"}:
                    if tool == "apply_job_result":
                        job = jobs.get(args.get("job_id", ""))
                        if job["project_id"] != request.project_id or job["state"] != "completed":
                            raise StudioError("invalid_job_result", "仅可应用当前工程已完成作业的建议操作。")
                        if job["expected_revision"] != request.expected_revision:
                            raise StudioError("revision_conflict", "作业依据的工程版本已变化，请读取最新工程并调整操作。",
                                              details={"source_revision": job["expected_revision"], "expected_revision": request.expected_revision},
                                              status_code=409, repair_actions=[{"action": "read_project_and_rebase"}])
                        result_data = job["result"] or {}
                        operations = result_data.get("proposed_operations")
                        if operations is None and result_data.get("proposed_operations_artifact"):
                            path = settings.resolve(result_data["proposed_operations_artifact"])
                            if path.stat().st_size > 32 * 1024**2:
                                raise StudioError("operations_too_large", "作业编辑结果超过当前工程提交上限。")
                            operations = json.loads(path.read_text())
                    else:
                        operations = args.get("operations")
                    if not isinstance(operations, list) or len(operations) > 10000:
                        raise StudioError("invalid_operations", "operations 必须是最多 10000 项的数组。")
                    # Prove each registered path belongs to the local media area.
                    for operation in operations:
                        if isinstance(operation, dict) and operation.get("type") == "register_asset":
                            asset = operation.get("asset") or {}
                            path = asset.get("path", "")
                            if not isinstance(path, str) or path.split("/", 1)[0] not in {"media", "renders"}:
                                raise StudioError("invalid_asset_path", "工程素材必须来自 media 或 renders。")
                            settings.resolve(path)
                    result = store.apply(*common, operations)
                elif tool in {"undo_project_ops", "redo_project_ops"}:
                    result = getattr(store, "undo" if tool == "undo_project_ops" else "redo")(*common)
                else:
                    result = jobs.submit(tool, *common, args)
        return {"ok": True, "status": "succeeded" if tool in DIRECT_TOOLS or tool not in OPERATION_MODULES else "accepted",
                "tool": tool, "result": result, "listening_verified": False}

    return app
