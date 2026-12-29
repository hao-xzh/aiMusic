"""Transactional local storage for versioned studio projects."""

from contextlib import closing
from datetime import datetime, timezone
import json
from pathlib import Path
import sqlite3

from .project import ProjectError, _integer, _json_copy, _project_id, _string, apply_operations, new_project


_SCHEMA = """
BEGIN IMMEDIATE;
CREATE TABLE IF NOT EXISTS studio_projects (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    revision INTEGER NOT NULL,
    history_position INTEGER NOT NULL,
    snapshot TEXT NOT NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS studio_project_history (
    project_id TEXT NOT NULL REFERENCES studio_projects(id),
    position INTEGER NOT NULL,
    snapshot TEXT NOT NULL,
    PRIMARY KEY (project_id, position)
);
CREATE TABLE IF NOT EXISTS studio_project_operations (
    project_id TEXT NOT NULL REFERENCES studio_projects(id),
    operation_id TEXT NOT NULL,
    payload TEXT NOT NULL,
    result TEXT NOT NULL,
    PRIMARY KEY (project_id, operation_id)
);
COMMIT;
"""


def _dump(value) -> str:
    return json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False)


def _utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="microseconds").replace("+00:00", "Z")


class ProjectStore:
    def __init__(self, data_root: Path):
        data_root = Path(data_root)
        data_root.mkdir(parents=True, exist_ok=True)
        self.path = data_root / "studio.sqlite3"
        with closing(self._connect()) as db:
            db.executescript(_SCHEMA)

    def _connect(self) -> sqlite3.Connection:
        db = sqlite3.connect(self.path)
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA foreign_keys = ON")
        return db

    def create(self, name: str, **kwargs) -> dict:
        project = new_project(name, **kwargs)
        timestamp = _utc_now()
        project.update(created_at=timestamp, updated_at=timestamp)
        snapshot = _dump(project)
        project_id = project["id"]
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            if db.execute("SELECT 1 FROM studio_projects WHERE id = ?", (project_id,)).fetchone():
                raise ProjectError("project_exists", f"Project {project_id} already exists", project_id=project_id)
            db.execute(
                """INSERT INTO studio_projects
                   (id, name, revision, history_position, snapshot, created_at, updated_at)
                   VALUES (?, ?, 0, 0, ?, ?, ?)""",
                (project_id, project["name"], snapshot, timestamp, timestamp),
            )
            db.execute(
                "INSERT INTO studio_project_history (project_id, position, snapshot) VALUES (?, 0, ?)",
                (project_id, snapshot),
            )
        return project

    def list_projects(self) -> list[dict]:
        with closing(self._connect()) as db:
            return [
                dict(row)
                for row in db.execute(
                    """SELECT id, name, revision, created_at, updated_at
                       FROM studio_projects ORDER BY updated_at DESC, id"""
                )
            ]

    @staticmethod
    def _read(db: sqlite3.Connection, project_id: str) -> sqlite3.Row:
        row = db.execute(
            "SELECT * FROM studio_projects WHERE id = ?", (project_id,),
        ).fetchone()
        if row is None:
            raise ProjectError("project_not_found", f"Project {project_id} was not found", project_id=project_id)
        return row

    def get(self, project_id: str) -> dict:
        with closing(self._connect()) as db:
            return json.loads(self._read(db, _project_id(project_id))["snapshot"])

    def apply(self, project_id: str, expected_revision: int, operation_id: str, operations: list[dict]) -> dict:
        return self._mutate(project_id, expected_revision, operation_id, "apply", operations)

    def undo(self, project_id: str, expected_revision: int, operation_id: str) -> dict:
        return self._mutate(project_id, expected_revision, operation_id, "undo")

    def redo(self, project_id: str, expected_revision: int, operation_id: str) -> dict:
        return self._mutate(project_id, expected_revision, operation_id, "redo")

    def _mutate(
        self,
        project_id: str,
        expected_revision: int,
        operation_id: str,
        action: str,
        operations: list[dict] | None = None,
    ) -> dict:
        project_id = _project_id(project_id)
        _integer(expected_revision, "expected_revision", 0)
        _string(operation_id, "operation_id")
        operations = _json_copy(operations, "operations")
        payload = _dump({"action": action, "expected_revision": expected_revision, "operations": operations})
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            row = self._read(db, project_id)
            recorded = db.execute(
                """SELECT payload, result FROM studio_project_operations
                   WHERE project_id = ? AND operation_id = ?""",
                (project_id, operation_id),
            ).fetchone()
            if recorded is not None:
                if recorded["payload"] != payload:
                    raise ProjectError(
                        "operation_id_conflict", f"Operation {operation_id!r} was already used with another payload",
                        operation_id=operation_id,
                    )
                return json.loads(recorded["result"])

            revision = row["revision"]
            if revision != expected_revision:
                raise ProjectError(
                    "revision_conflict", f"Expected revision {expected_revision}, found {revision}",
                    expected_revision=expected_revision, actual_revision=revision,
                )

            project = json.loads(row["snapshot"])
            position = row["history_position"]
            if action == "apply":
                project = apply_operations(project, operations)
                changed = project["revision"] != revision
                if changed:
                    position += 1
                    db.execute(
                        "DELETE FROM studio_project_history WHERE project_id = ? AND position >= ?",
                        (project_id, position),
                    )
            else:
                next_position = position + (-1 if action == "undo" else 1)
                historical = db.execute(
                    "SELECT snapshot FROM studio_project_history WHERE project_id = ? AND position = ?",
                    (project_id, next_position),
                ).fetchone()
                changed = historical is not None
                if changed:
                    project = json.loads(historical["snapshot"])
                    position = next_position

            if changed:
                project.update(revision=revision + 1, created_at=row["created_at"], updated_at=_utc_now())
                snapshot = _dump(project)
                if action == "apply":
                    db.execute(
                        """INSERT INTO studio_project_history (project_id, position, snapshot)
                           VALUES (?, ?, ?)""",
                        (project_id, position, snapshot),
                    )
                db.execute(
                    """UPDATE studio_projects SET name = ?, revision = ?, history_position = ?,
                       snapshot = ?, updated_at = ? WHERE id = ?""",
                    (project["name"], project["revision"], position, snapshot, project["updated_at"], project_id),
                )

            result = {
                "project": project,
                "saved_revision": project["revision"],
                "changed": changed,
                "operation_id": operation_id,
            }
            db.execute(
                """INSERT INTO studio_project_operations (project_id, operation_id, payload, result)
                   VALUES (?, ?, ?, ?)""",
                (project_id, operation_id, payload, _dump(result)),
            )
            return result
