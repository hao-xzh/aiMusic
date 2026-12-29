"""All generated media, models and tool caches belong to the configured data disk."""
from __future__ import annotations

import os
import secrets
import shutil
from dataclasses import dataclass
from pathlib import Path

from .errors import StudioError


@dataclass(frozen=True)
class Settings:
    data_root: Path
    host: str = "127.0.0.1"
    port: int = 4341
    max_upload_bytes: int = 2 * 1024**3
    min_free_bytes: int = 2 * 1024**3
    worker_count: int = 1
    job_timeout_seconds: int = 1800

    @classmethod
    def from_env(cls) -> "Settings":
        path = os.environ.get("PIPO_STUDIO_DATA_ROOT")
        if not path:
            if not Path("/Volumes/soft").is_dir():
                raise StudioError("data_root_required", "请设置制作数据盘 PIPO_STUDIO_DATA_ROOT。")
            path = "/Volumes/soft/Claudio-data/studio"
        root = Path(path).expanduser()
        if not root.is_absolute():
            raise StudioError("invalid_data_root", "制作数据目录必须是绝对路径。")
        return cls(root.resolve(), os.environ.get("PIPO_STUDIO_HOST", "127.0.0.1"),
                   int(os.environ.get("PIPO_STUDIO_PORT", "4341")))

    def prepare(self) -> None:
        for child in ("media", "renders", "models", "plugins", "jobs", "projects", "tmp", "cache"):
            (self.data_root / child).mkdir(parents=True, exist_ok=True)
        for variable, child in (("TMPDIR", "tmp"), ("HF_HOME", "cache/huggingface"),
                                ("TORCH_HOME", "cache/torch"), ("XDG_CACHE_HOME", "cache")):
            directory = self.data_root / child
            directory.mkdir(parents=True, exist_ok=True)
            os.environ[variable] = str(directory)

    def token(self) -> str:
        supplied = os.environ.get("PIPO_STUDIO_TOKEN", "").strip()
        if supplied:
            if len(supplied) < 24:
                raise StudioError("invalid_pairing_token", "配对令牌至少需要 24 个字符。")
            return supplied
        path = self.data_root / "pairing-token"
        self.data_root.mkdir(parents=True, exist_ok=True)
        try:
            fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        except FileExistsError:
            token = path.read_text().strip()
            if len(token) < 24:
                raise StudioError("invalid_pairing_token", "工作站配对令牌无效，请重新配置。")
            return token
        token = secrets.token_urlsafe(32)
        with os.fdopen(fd, "w") as stream:
            stream.write(token + "\n")
            stream.flush()
            os.fsync(stream.fileno())
        return token

    def require_space(self, additional_bytes: int = 0) -> None:
        free = shutil.disk_usage(self.data_root).free
        if additional_bytes < 0 or free < self.min_free_bytes + additional_bytes:
            raise StudioError("insufficient_disk_space", "制作数据盘空间不足，当前作业未开始。",
                              details={"available_bytes": free, "required_bytes": max(0, additional_bytes) + self.min_free_bytes},
                              repair_actions=[{"action": "free_unreferenced_cache_or_change_data_root"}])

    def resolve(self, relative: str, *, must_exist: bool = True) -> Path:
        path = Path(relative)
        if path.is_absolute() or ".." in path.parts or not path.parts:
            raise StudioError("invalid_artifact_path", "素材路径必须位于当前制作数据目录内。")
        resolved = (self.data_root / path).resolve()
        if not resolved.is_relative_to(self.data_root):
            raise StudioError("invalid_artifact_path", "素材路径超出了当前制作数据目录。")
        if must_exist and not resolved.is_file():
            raise StudioError("artifact_not_found", "引用的素材文件不存在。", details={"artifact": relative},
                              repair_actions=[{"action": "reimport_asset", "artifact": relative}])
        return resolved
