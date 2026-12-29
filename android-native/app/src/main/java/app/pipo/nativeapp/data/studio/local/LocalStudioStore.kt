package app.pipo.nativeapp.data.studio.local

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDoneException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.format.DateTimeFormatterBuilder

/** Durable local project snapshots, revision history, and idempotent operation receipts. */
class LocalStudioStore(root: File) {
    private val database by lazy {
        if (!root.isDirectory && !root.mkdirs()) {
            throw LocalStudioException("studio_storage_unavailable", "无法打开手机制作目录。",
                repair = "check_local_storage")
        }
        val opened = SQLiteDatabase.openOrCreateDatabase(File(root, "studio.sqlite3"), null)
        try {
            opened.setForeignKeyConstraintsEnabled(true)
            transaction(opened) {
                execSQL("""CREATE TABLE IF NOT EXISTS studio_projects (
                    id TEXT PRIMARY KEY, name TEXT NOT NULL, revision INTEGER NOT NULL,
                    history_position INTEGER NOT NULL, snapshot TEXT NOT NULL,
                    created_at TEXT NOT NULL, updated_at TEXT NOT NULL)""")
                execSQL("""CREATE TABLE IF NOT EXISTS studio_project_history (
                    project_id TEXT NOT NULL REFERENCES studio_projects(id), position INTEGER NOT NULL,
                    snapshot TEXT NOT NULL, PRIMARY KEY (project_id, position))""")
                execSQL("""CREATE TABLE IF NOT EXISTS studio_project_operations (
                    project_id TEXT NOT NULL REFERENCES studio_projects(id), operation_id TEXT NOT NULL,
                    payload TEXT NOT NULL, result TEXT NOT NULL, PRIMARY KEY (project_id, operation_id))""")
            }
            opened
        } catch (error: Throwable) {
            opened.close()
            throw error
        }
    }

    fun create(name: String, sampleRate: Int, channels: Int, id: String): JSONObject {
        val project = LocalStudioProject.create(name, sampleRate, channels, id)
        val projectId = project.getString("id")
        val now = timestamp()
        project.put("created_at", now).put("updated_at", now)
        val snapshot = LocalStudioProject.canonicalJson(project)
        return transaction(database) {
            val exists = rawQuery("SELECT 1 FROM studio_projects WHERE id = ?", arrayOf(projectId)).use { it.moveToFirst() }
            if (exists) throw LocalStudioException("project_exists", "工程 ID 已存在。", JSONObject().put("project_id", projectId))
            execSQL("""INSERT INTO studio_projects
                (id, name, revision, history_position, snapshot, created_at, updated_at) VALUES (?, ?, 0, 0, ?, ?, ?)""",
                arrayOf(projectId, name, snapshot, now, now))
            execSQL("INSERT INTO studio_project_history (project_id, position, snapshot) VALUES (?, 0, ?)",
                arrayOf(projectId, snapshot))
            project
        }
    }

    fun listProjects(): JSONArray =
        database.rawQuery("""SELECT id, name, revision, created_at, updated_at
            FROM studio_projects ORDER BY updated_at DESC, id""", null).use { cursor ->
            val result = JSONArray()
            while (cursor.moveToNext()) {
                result.put(JSONObject().put("id", cursor.getString(0)).put("name", cursor.getString(1))
                    .put("revision", cursor.getLong(2)).put("created_at", cursor.getString(3))
                    .put("updated_at", cursor.getString(4)))
            }
            result
        }

    fun queryProjects(args: JSONObject): JSONObject {
        val query = args.optString("query").trim()
        val offset = args.studioLong("offset", 0, 0, Int.MAX_VALUE.toLong()).toInt()
        val limit = args.studioLong("limit", 20, 1, 50).toInt()
        val where = " WHERE instr(lower(name), lower(?)) > 0 OR ? = ''"
        val bindings = arrayOf(query, query)
        val total = database.rawQuery("SELECT count(*) FROM studio_projects$where", bindings).use {
            it.moveToFirst(); it.getInt(0)
        }
        val rows = database.rawQuery("SELECT id, name, revision FROM studio_projects$where ORDER BY updated_at DESC, id LIMIT ? OFFSET ?",
            bindings + arrayOf(limit.toString(), offset.toString())).use { cursor ->
            JSONArray().apply { while (cursor.moveToNext()) put(JSONObject().put("id", cursor.getString(0))
                .put("name", cursor.getString(1)).put("revision", cursor.getLong(2))) }
        }
        return JSONObject().put("projects", rows).put("total", total).put("offset", offset).put("limit", limit)
            .put("next_offset", if (offset.toLong() + rows.length() < total) offset + rows.length() else JSONObject.NULL)
    }

    fun get(id: String): JSONObject = JSONObject(snapshot(database, LocalStudioProject.projectId(id)))

    fun apply(id: String, expectedRevision: Long, operationId: String, operations: JSONArray): JSONObject =
        mutate(id, expectedRevision, operationId, "apply", operations)

    fun undo(id: String, expectedRevision: Long, operationId: String): JSONObject =
        mutate(id, expectedRevision, operationId, "undo")

    fun redo(id: String, expectedRevision: Long, operationId: String): JSONObject =
        mutate(id, expectedRevision, operationId, "redo")

    private fun mutate(
        id: String, expectedRevision: Long, operationId: String, action: String, operations: JSONArray? = null,
    ): JSONObject {
        val projectId = LocalStudioProject.projectId(id)
        LocalStudioProject.text(operationId, "operation_id")
        if (expectedRevision < 0) throw LocalStudioException("invalid_project", "expected_revision 不能小于零。",
            JSONObject().put("field", "expected_revision"))
        val operationPayload = LocalStudioProject.canonicalJson(operations)
        val payload = LocalStudioProject.canonicalJson(JSONObject().put("action", action)
            .put("expected_revision", expectedRevision).put("operations",
                if (operations == null) JSONObject.NULL else JSONArray(operationPayload)))

        return transaction(database) {
            val row = read(this, projectId)
            val previous = queryText(this, """SELECT payload FROM studio_project_operations
                WHERE project_id = ? AND operation_id = ?""", projectId, operationId)
            if (previous != null) {
                if (previous != payload) throw LocalStudioException("operation_id_conflict",
                    "此操作 ID 已用于不同的请求。", JSONObject().put("operation_id", operationId),
                    repair = "use_new_operation_id_for_changed_request")
                val saved = queryText(this, """SELECT result FROM studio_project_operations
                    WHERE project_id = ? AND operation_id = ?""", projectId, operationId)
                return@transaction JSONObject(checkNotNull(saved))
            }
            if (row.revision != expectedRevision) throw LocalStudioException("revision_conflict", "工程修订已变化。",
                JSONObject().put("expected_revision", expectedRevision).put("actual_revision", row.revision),
                repair = "read_project_and_rebase")

            var project = JSONObject(snapshot(this, projectId))
            var position = row.position
            val changed: Boolean
            if (action == "apply") {
                project = LocalStudioProject.applyOperations(project, JSONArray(operationPayload))
                changed = project.getLong("revision") != row.revision
                if (changed) {
                    position = LocalStudioProject.nextRevision(position)
                    execSQL("DELETE FROM studio_project_history WHERE project_id = ? AND position >= ?",
                        arrayOf(projectId, position))
                }
            } else {
                val nextPosition = if (action == "undo") position - 1 else LocalStudioProject.nextRevision(position)
                val historical = queryText(this,
                    "SELECT snapshot FROM studio_project_history WHERE project_id = ? AND position = ?",
                    projectId, nextPosition.toString())
                changed = historical != null
                if (historical != null) {
                    project = JSONObject(historical)
                    position = nextPosition
                }
            }

            if (changed) {
                val now = timestamp()
                val revision = LocalStudioProject.nextRevision(row.revision)
                project.put("revision", revision).put("created_at", row.createdAt).put("updated_at", now)
                val snapshot = LocalStudioProject.canonicalJson(project)
                if (action == "apply") {
                    execSQL("INSERT INTO studio_project_history (project_id, position, snapshot) VALUES (?, ?, ?)",
                        arrayOf(projectId, position, snapshot))
                }
                execSQL("""UPDATE studio_projects SET name = ?, revision = ?, history_position = ?, snapshot = ?,
                    updated_at = ? WHERE id = ?""", arrayOf(project.getString("name"), revision, position, snapshot, now, projectId))
            }
            val result = JSONObject().put("project", project).put("saved_revision", project.getLong("revision"))
                .put("changed", changed).put("operation_id", operationId)
            execSQL("""INSERT INTO studio_project_operations (project_id, operation_id, payload, result)
                VALUES (?, ?, ?, ?)""", arrayOf(projectId, operationId, payload, LocalStudioProject.canonicalJson(result)))
            result
        }
    }

    private data class Row(val revision: Long, val position: Long, val createdAt: String)

    private fun read(db: SQLiteDatabase, id: String): Row =
        db.rawQuery("SELECT revision, history_position, created_at FROM studio_projects WHERE id = ?", arrayOf(id))
            .use { cursor ->
                if (!cursor.moveToFirst()) missingProject(id)
                Row(cursor.getLong(0), cursor.getLong(1), cursor.getString(2))
            }

    private fun snapshot(db: SQLiteDatabase, id: String): String =
        queryText(db, "SELECT snapshot FROM studio_projects WHERE id = ?", id) ?: missingProject(id)

    // Snapshot and receipt JSON can exceed the per-row capacity of Android's CursorWindow.
    private fun queryText(db: SQLiteDatabase, sql: String, vararg args: String): String? =
        db.compileStatement(sql).use { statement ->
            args.forEachIndexed { index, argument -> statement.bindString(index + 1, argument) }
            try {
                statement.simpleQueryForString()
            } catch (_: SQLiteDoneException) {
                null
            }
        }

    private fun missingProject(id: String): Nothing = throw LocalStudioException(
        "project_not_found", "手机上没有此工程。", JSONObject().put("project_id", id), repair = "read_local_projects",
    )

    private fun <T> transaction(db: SQLiteDatabase, block: SQLiteDatabase.() -> T): T {
        db.beginTransactionNonExclusive()
        try {
            val result = db.block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    private fun timestamp(): String = TIMESTAMP.format(Instant.now())

    private companion object {
        val TIMESTAMP = DateTimeFormatterBuilder().appendInstant(6).toFormatter()
    }
}
