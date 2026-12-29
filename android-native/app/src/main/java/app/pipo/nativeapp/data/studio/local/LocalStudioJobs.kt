package app.pipo.nativeapp.data.studio.local

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDoneException
import android.os.SystemClock
import android.util.AtomicFile
import app.pipo.nativeapp.data.studio.StudioArtifactLimits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.roundToLong
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.time.Instant
import java.time.format.DateTimeFormatterBuilder

/** Durable, revision-bound jobs executed by the on-device WorkManager queue. */
class LocalStudioJobs(
    context: Context,
    private val root: File,
    private val store: LocalStudioStore,
    private val handler: suspend (String, LocalStudioJobContext, JSONObject) -> JSONObject,
) {
    private val context = context.applicationContext
    private val database by lazy {
        if (!root.isDirectory && !root.mkdirs()) storageError()
        val opened = SQLiteDatabase.openOrCreateDatabase(File(root, "studio-jobs.sqlite3"), null)
        try {
            transaction(opened) {
                execSQL("""CREATE TABLE IF NOT EXISTS studio_jobs (
                    job_id TEXT PRIMARY KEY, project_id TEXT NOT NULL, expected_revision INTEGER NOT NULL,
                    operation_id TEXT NOT NULL, tool TEXT NOT NULL, arguments TEXT NOT NULL,
                    project_snapshot TEXT NOT NULL, state TEXT NOT NULL, attempt INTEGER NOT NULL DEFAULT 1,
                    progress REAL NOT NULL DEFAULT 0, message TEXT NOT NULL DEFAULT '',
                    cancel_requested INTEGER NOT NULL DEFAULT 0, result TEXT, error TEXT,
                    created_at TEXT NOT NULL, updated_at TEXT NOT NULL, UNIQUE (project_id, operation_id))""")
                execSQL("CREATE INDEX IF NOT EXISTS studio_jobs_queue ON studio_jobs (state, updated_at, job_id)")
                execSQL("""CREATE TABLE IF NOT EXISTS studio_job_retired (
                    job_id TEXT PRIMARY KEY REFERENCES studio_jobs(job_id), retired_at_ms INTEGER NOT NULL,
                    terminal_state TEXT NOT NULL)""")
            }
            acquireRunner()?.use { recover(opened) }
            opened
        } catch (error: Throwable) {
            opened.close()
            throw error
        }
    }

    internal fun presentationSnapshot(jobId: String, projectId: String, revision: Long, assetId: String): JSONObject? {
        fun registered(result: JSONObject): List<JSONObject> = buildList {
            result.optJSONObject("asset")?.let(::add)
            result.optJSONArray("proposed_operations")?.let { array -> for (i in 0 until minOf(1024,array.length())) {
                val operation = array.optJSONObject(i) ?: continue
                if (operation.optString("type") == "register_asset") operation.optJSONObject("asset")?.let(::add)
            } }
        }
        return database.rawQuery("""SELECT project_snapshot,result FROM studio_jobs WHERE job_id = ? AND project_id = ?
            AND expected_revision = ? AND state = 'completed' AND tool IN ('render_song','render_preview','normalize_master','export_deliverables')
            AND NOT EXISTS (SELECT 1 FROM studio_job_retired WHERE job_id = studio_jobs.job_id)""",
            arrayOf(jobId,projectId,revision.toString())).use { row ->
            if (!row.moveToFirst() || row.getString(0).length > 2_000_000) return@use null
            val snapshot = JSONObject(row.getString(0)); val result = JSONObject(row.getString(1))
            if (snapshot.optString("id") != projectId || snapshot.optLong("revision",-1) != revision ||
                result.optLong("source_revision",-1) != revision) return@use null
            val outputs = registered(result)
            val asset = outputs.firstOrNull { it.optString("id") == assetId } ?: return@use null
            val master = asset.optJSONObject("metadata")?.optJSONObject("mastering")
            var source = asset
            var offset = 0L
            var sourceFrames = asset.getLong("frames")
            if (master != null) {
                val identity = master.optJSONObject("source") ?: return@use null
                val range = master.optJSONObject("range") ?: return@use null
                offset = range.optLong("start_frame",-1)
                sourceFrames = range.optLong("frame_count",-1)
                if (offset < 0 || sourceFrames < 1) return@use null
                val path = identity.optString("path"); val id = identity.optString("asset_id")
                val assets = snapshot.optJSONArray("assets") ?: return@use null
                source = (outputs + (0 until assets.length()).mapNotNull(assets::optJSONObject)).firstOrNull {
                    it.optString("path") == path && (id.isBlank() || id == "null" || it.optString("id") == id)
                } ?: return@use null
                val sourceRate = source.optInt("sample_rate")
                val outputRate = asset.optInt("sample_rate")
                if (sourceRate !in 8000..384000 || outputRate !in 8000..192000 ||
                    sourceFrames > source.optLong("frames") - offset ||
                    (sourceFrames * outputRate.toDouble() / sourceRate).roundToLong().coerceAtLeast(1) != asset.optLong("frames")) return@use null
            }
            val render = source.optJSONObject("metadata")?.optJSONObject("render") ?: return@use null
            if (render.optString("project_id") != projectId) return@use null
            val sourceRevision = render.optLong("revision",-1)
            val origin = if (sourceRevision == revision) snapshot else {
                var found: JSONObject? = null
                database.rawQuery("""SELECT project_snapshot,result FROM studio_jobs WHERE project_id = ? AND expected_revision = ?
                    AND state = 'completed' AND tool IN ('render_song','render_preview')
                    AND NOT EXISTS (SELECT 1 FROM studio_job_retired WHERE job_id = studio_jobs.job_id) LIMIT 65""",
                    arrayOf(projectId,sourceRevision.toString())).use { candidates ->
                    var count = 0
                    while (candidates.moveToNext() && count++ < 64) {
                        if (candidates.getString(0).length > 2_000_000) continue
                        val receipt = JSONObject(candidates.getString(1))
                        val original = registered(receipt).firstOrNull { it.optString("id") == source.optString("id") && it.optString("path") == source.optString("path") }
                        if (original == null || original.optLong("frames") != source.optLong("frames") ||
                            original.optInt("sample_rate") != source.optInt("sample_rate") || original.optInt("channels") != source.optInt("channels") ||
                            original.optJSONObject("metadata")?.optJSONObject("render")?.toString() != render.toString()) continue
                        val project = JSONObject(candidates.getString(0))
                        if (receipt.optLong("source_revision",-1) == sourceRevision && project.optString("id") == projectId && project.optLong("revision",-1) == sourceRevision) found = project
                    }
                }
                found ?: return@use null
            }
            JSONObject().put("project",origin).put("render",render).put("offset_frames",offset)
                .put("frame_count",sourceFrames).put("sample_rate",source.getInt("sample_rate"))
        }
    }

    fun submit(tool: String, projectId: String, expectedRevision: Long, operationId: String, args: JSONObject): JSONObject {
        LocalStudioProject.text(tool, "tool")
        LocalStudioProject.text(operationId, "operation_id")
        if (tool.length > 96 || operationId.length > 200 || expectedRevision < 0) {
            throw LocalStudioException("invalid_job_arguments", "作业工具、修订或操作 ID 不符合要求。")
        }
        val id = LocalStudioProject.projectId(projectId)
        val arguments = LocalStudioProject.canonicalJson(args)
        if (arguments.toByteArray(Charsets.UTF_8).size > MAX_ARGUMENT_BYTES) {
            throw LocalStudioException("job_arguments_too_large", "作业参数过大，请引用已登记的工程对象。",
                repair = "reference_registered_assets")
        }
        return transaction(database) {
            val existing = queryText(this, "SELECT job_id FROM studio_jobs WHERE project_id = ? AND operation_id = ?", id, operationId)
            if (existing != null) {
                val row = read(this, existing)
                val prior = queryText(this, "SELECT arguments FROM studio_jobs WHERE job_id = ?", existing)
                if (row.getString("tool") != tool || row.getLong("expected_revision") != expectedRevision || prior != arguments) {
                    throw LocalStudioException("operation_id_conflict", "该操作 ID 已用于其他制作请求。",
                        JSONObject().put("job_id", existing).put("operation_id", operationId),
                        repair = "use_new_operation_id_for_changed_request")
                }
                if (row.getString("state") == "queued") schedule()
                return@transaction row
            }
            val project = store.get(id)
            val actual = project.getLong("revision")
            if (actual != expectedRevision) {
                throw LocalStudioException("revision_conflict", "工程修订已变化，作业未进入队列。",
                    JSONObject().put("expected_revision", expectedRevision).put("actual_revision", actual),
                    repair = "read_project_and_rebase")
            }
            val snapshot = LocalStudioProject.canonicalJson(project)
            if (snapshot.toByteArray(Charsets.UTF_8).size > MAX_SNAPSHOT_BYTES) {
                throw LocalStudioException("job_snapshot_too_large", "工程快照超过手机单次作业预算。",
                    repair = "split_project_or_reduce_scope")
            }
            val jobId = newStudioId()
            val now = timestamp()
            execSQL("""INSERT INTO studio_jobs (job_id, project_id, expected_revision, operation_id, tool, arguments,
                project_snapshot, state, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, 'queued', ?, ?)""",
                arrayOf(jobId, id, expectedRevision, operationId, tool, arguments, snapshot, now, now))
            // A scheduled worker must claim under this same write lock. If scheduling fails,
            // roll back the insert rather than acknowledge a job that cannot be woken.
            schedule()
            read(this, jobId)
        }
    }

    fun get(id: String): JSONObject = read(database, LocalStudioProject.text(id, "job_id"))

    fun list(projectId: String?): JSONArray {
        val id = projectId?.let(LocalStudioProject::projectId)
        val where = if (id == null) "" else " WHERE project_id = ?"
        return database.rawQuery("SELECT $PUBLIC_COLUMNS FROM studio_jobs$where ORDER BY created_at DESC, job_id",
            id?.let { arrayOf(it) }).use { cursor ->
            JSONArray().also { jobs -> while (cursor.moveToNext()) {
                val job = publicJob(cursor)
                if (!job.optBoolean("record_expired") || job.optJSONArray("source_assets")?.length()?.let { it > 0 } == true) jobs.put(job)
            } }
        }
    }

    fun queryJobs(projectId: String?, args: JSONObject): JSONObject {
        val project = projectId?.let(LocalStudioProject::projectId).orEmpty()
        val state = args.optString("state").trim()
        val offset = args.studioLong("offset", 0, 0, Int.MAX_VALUE.toLong()).toInt()
        val limit = args.studioLong("limit", 20, 1, 50).toInt()
        val where = " WHERE (? = '' OR project_id = ?) AND (? = '' OR state = ?)"
        val bindings = arrayOf(project, project, state, state)
        val total = database.rawQuery("SELECT count(*) FROM studio_jobs$where", bindings).use { it.moveToFirst(); it.getInt(0) }
        // Listing jobs must not decode every result, project snapshot or audio artifact.
        val rows = database.rawQuery("SELECT job_id, project_id, tool, state, attempt, progress, expected_revision FROM studio_jobs$where ORDER BY created_at DESC, job_id LIMIT ? OFFSET ?",
            bindings + arrayOf(limit.toString(), offset.toString())).use { cursor ->
            JSONArray().apply { while (cursor.moveToNext()) put(JSONObject().put("job_id", cursor.getString(0))
                .put("project_id", cursor.getString(1)).put("tool", cursor.getString(2)).put("state", cursor.getString(3))
                .put("attempt", cursor.getInt(4)).put("progress", cursor.getDouble(5)).put("expected_revision", cursor.getLong(6))) }
        }
        return JSONObject().put("jobs", rows).put("total", total).put("offset", offset).put("limit", limit)
            .put("next_offset", if (offset.toLong() + rows.length() < total) offset + rows.length() else JSONObject.NULL)
            .put("details", "目录状态不验证产物是否仍存在；需要使用某个结果时以 get_job(job_id) 的完整回执为准。")
    }

    fun cancel(id: String): JSONObject {
        LocalStudioProject.text(id, "job_id")
        return transaction(database) {
            val row = read(this, id)
            when (row.getString("state")) {
                "queued" -> saveTerminal(this, id, "cancelled", error = cancelled())
                "running" -> execSQL("UPDATE studio_jobs SET cancel_requested = 1, updated_at = ? WHERE job_id = ? AND cancel_requested = 0",
                    arrayOf(timestamp(), id))
            }
            read(this, id)
        }
    }

    fun retry(id: String, expectedAttempt: Int?): JSONObject {
        LocalStudioProject.text(id, "job_id")
        if (expectedAttempt != null && expectedAttempt <= 0) {
            throw LocalStudioException("invalid_job_attempt", "expected_attempt 必须为正整数。", repair = "get_job")
        }
        return transaction(database) {
            val row = read(this, id)
            if (row.optBoolean("record_expired")) throw LocalStudioException("job_record_expired",
                "作业工作记录已按 24 小时规则回收；请读取保留工程，用新的操作 ID 发起作业。", repair = "read_project_and_start_new_job")
            val attempt = row.getInt("attempt")
            val state = row.getString("state")
            val details = JSONObject().put("job_id", id).put("state", state).put("actual_attempt", attempt)
            if (expectedAttempt != null) {
                if (attempt.toLong() == expectedAttempt.toLong() + 1L) {
                    if (state == "queued") schedule()
                    return@transaction row
                }
                if (attempt != expectedAttempt) {
                    throw LocalStudioException("job_attempt_conflict", "作业尝试编号已变化。",
                        details.put("expected_attempt", expectedAttempt), repair = "get_job")
                }
            }
            if (state == "queued" || state == "running") {
                if (expectedAttempt != null) throw LocalStudioException("job_attempt_still_active",
                    "指定作业仍在排队或运行。", details, repair = "get_job")
                if (state == "queued") schedule()
                return@transaction row
            }
            val retryable = row.optJSONObject("error")?.optJSONObject("failure")?.optBoolean("retryable") == true
            if (attempt == Int.MAX_VALUE || (state != "interrupted" && state != "cancelled" && !(state == "failed" && retryable))) {
                throw LocalStudioException("job_not_retryable", "当前作业无法使用相同请求重试。", details,
                    repair = "inspect_existing_job_result")
            }
            execSQL("""UPDATE studio_jobs SET state = 'queued', attempt = attempt + 1, progress = 0, message = '',
                result = NULL, error = NULL, cancel_requested = 0, updated_at = ? WHERE job_id = ?""",
                arrayOf(timestamp(), id))
            schedule()
            read(this, id)
        }
    }

    /** Runs at most one job and returns whether more queued work remains. */
    suspend fun runPending(beforeExecute: suspend (String) -> Unit = {}): Boolean = app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate.withUse {
        runPendingWithLease(beforeExecute)
    }

    private suspend fun runPendingWithLease(beforeExecute: suspend (String) -> Unit = {}): Boolean = withContext(Dispatchers.IO) {
        val db = database
        val lease = acquireRunner() ?: return@withContext hasQueued(db)
        lease.use {
            recover(db)
            val job = claim(db) ?: return@withContext false
            execute(db, job, beforeExecute)
            hasQueued(db)
        }
    }

    private data class ClaimedJob(
        val id: String, val tool: String, val revision: Long, val attempt: Int, val snapshot: String, val arguments: String,
    )

    private fun claim(db: SQLiteDatabase): ClaimedJob? = transaction(db) {
        val head = rawQuery("""SELECT job_id, tool, expected_revision, attempt FROM studio_jobs
            WHERE state = 'queued' ORDER BY updated_at, job_id LIMIT 1""", null).use { cursor ->
            if (!cursor.moveToFirst()) return@transaction null
            ClaimedJob(cursor.getString(0), cursor.getString(1), cursor.getLong(2), cursor.getInt(3), "", "")
        }
        val snapshot = checkNotNull(queryText(this, "SELECT project_snapshot FROM studio_jobs WHERE job_id = ?", head.id))
        val arguments = checkNotNull(queryText(this, "SELECT arguments FROM studio_jobs WHERE job_id = ?", head.id))
        execSQL("""UPDATE studio_jobs SET state = 'running', updated_at = ?
            WHERE job_id = ? AND state = 'queued' AND attempt = ?""", arrayOf(timestamp(), head.id, head.attempt))
        head.copy(snapshot = snapshot, arguments = arguments)
    }

    private data class Outcome(val state: String, val result: JSONObject? = null, val error: JSONObject? = null)

    private suspend fun execute(db: SQLiteDatabase, job: ClaimedJob, beforeExecute: suspend (String) -> Unit) {
        val probe = CancelProbe(db, job.id, job.attempt)
        val progress = ProgressReporter(db, job.id, job.attempt)
        var outputs: LocalStudioJobContext? = null
        var cancellation: CancellationException? = null
        val outcome = try {
            val coroutine = currentCoroutineContext()
            val ctx = LocalStudioJobContext(context, root, JSONObject(job.snapshot), job.id, job.attempt,
                cancelled = { !coroutine.isActive || probe.requested() },
                report = progress::report)
            outputs = ctx
            ctx.checkCancelled()
            val free = root.usableSpace
            if (free < MIN_FREE_BYTES) {
                throw LocalStudioException("insufficient_disk_space", "手机制作目录空间不足。",
                    repair = "free_device_storage")
            }
            val artifactBudget = minOf(MAX_ARTIFACT_BYTES, free - MIN_FREE_BYTES)
            val folder = File(root, workspace(job.id, job.attempt))
            if (!folder.isDirectory && !folder.mkdirs()) storageError()
            beforeExecute(job.tool)
            ctx.checkCancelled()
            val output = handler(job.tool, ctx, JSONObject(job.arguments))
            ctx.checkCancelled()
            if (output.optBoolean("ok", true)) {
                val validated = validateResult(ctx, job, output, artifactBudget)
                ctx.checkCancelled()
                Outcome("completed", result = validated)
            } else {
                Outcome("failed", error = returnedFailure(output))
            }
        } catch (error: CancellationException) {
            if (!currentCoroutineContext().isActive) cancellation = error
            Outcome("interrupted", error = interrupted())
        } catch (error: LocalStudioException) {
            Outcome("failed", error = observation(error.code, error.message.orEmpty(), error.repair,
                retryable = error.code in setOf("insufficient_disk_space", "studio_storage_unavailable",
                    "recording_permission_required", "recording_foreground_required", "processing_foreground_unavailable"), details = error.details))
        } catch (error: Exception) {
            Outcome("failed", error = observation("local_studio_execution_failed", "本地制作执行器发生异常。",
                "inspect_local_studio_arguments", details = JSONObject().put("exception_type", error.javaClass.simpleName)))
        }

        withContext(NonCancellable) {
            // A commit failure can be ambiguous. Cleanup is allowed only after this transaction returns.
            val mayClean = try {
                finish(db, job, outcome)
            } catch (error: Exception) {
                throw LocalStudioException("studio_job_terminal_write_failed", "无法确认作业终态已保存，已保留生成的文件。",
                    JSONObject().put("job_id", job.id).put("attempt", job.attempt), repair = "read_job_after_storage_recovery")
                    .apply { initCause(error) }
            }
            if (mayClean && job.tool != "record_take") outputs?.cleanupOutputs()
        }
        cancellation?.let { throw it }
    }

    private fun validateResult(ctx: LocalStudioJobContext, job: ClaimedJob, output: JSONObject, artifactBudget: Long): JSONObject {
        if (output.has("source_revision") && output.optLong("source_revision", -1L) != job.revision) {
            throw LocalStudioException("job_result_revision_mismatch", "作业结果与源工程修订不一致。")
        }
        output.put("source_revision", job.revision).put("applied_revision", JSONObject.NULL)
        var artifacts = output.optJSONArray("artifacts")
        if (output.has("artifacts") && artifacts == null) {
            throw LocalStudioException("invalid_job_result", "作业的 artifacts 必须是路径数组。")
        }
        val operations = output.optJSONArray("proposed_operations")
        if (operations != null) {
            if (operations.length() > MAX_OPERATIONS) {
                throw LocalStudioException("job_operations_too_large", "作业工程修改超过手机单次提交预算。",
                    repair = "reduce_operation_scope")
            }
            val bytes = LocalStudioProject.canonicalJson(operations).toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_INLINE_OPERATIONS_BYTES) {
                val path = writeOperations(ctx, bytes)
                output.remove("proposed_operations")
                output.put("proposed_operations_artifact", path)
                artifacts = (artifacts ?: JSONArray()).put(path)
                output.put("artifacts", artifacts)
            }
        }
        if (artifacts != null) {
            val seen = HashSet<String>()
            var bytes = 0L
            for (index in 0 until artifacts.length()) {
                ctx.checkCancelled()
                val path = artifacts.opt(index) as? String
                    ?: throw LocalStudioException("invalid_job_result", "作业产物路径必须是字符串。")
                if (!seen.add(path)) continue
                val length = ctx.file(path).length()
                if (length <= 0L) throw LocalStudioException("empty_job_artifact", "本地制作产物为空。")
                if (length > artifactBudget - bytes) {
                    throw LocalStudioException("job_artifact_budget", "单次作业产物上限为 4 GiB，并受手机可用空间限制。",
                        JSONObject().put("maximum_bytes", MAX_ARTIFACT_BYTES).put("available_output_bytes", artifactBudget),
                        repair = "select_smaller_render_range_or_free_device_storage")
                }
                bytes += length
            }
        }
        if (root.usableSpace < MIN_FREE_BYTES) {
            throw LocalStudioException("insufficient_disk_space", "制作产物使手机可用空间低于 64 MiB 保留量。",
                repair = "free_device_storage")
        }
        if (LocalStudioProject.canonicalJson(output).toByteArray(Charsets.UTF_8).size > MAX_RESULT_BYTES) {
            throw LocalStudioException("job_result_too_large", "作业回执超过手机单次制作预算。",
                repair = "reduce_operation_scope")
        }
        return output
    }

    private fun writeOperations(ctx: LocalStudioJobContext, bytes: ByteArray): String {
        if (bytes.size > MAX_OPERATIONS_BYTES || root.usableSpace < MIN_FREE_BYTES + bytes.size) {
            throw LocalStudioException("job_operations_artifact_budget", "工程修改文件超过单次大小或可用空间预算。",
                repair = "reduce_operation_scope_or_free_device_storage")
        }
        val path = "renders/${ctx.jobId}-${ctx.attempt}-operations.json"
        val file = ctx.file(path, mustExist = false)
        val directory = checkNotNull(file.parentFile)
        if (!directory.isDirectory && !directory.mkdirs()) storageError()
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            for (offset in bytes.indices step 65_536) {
                ctx.checkCancelled()
                output.write(bytes, offset, minOf(65_536, bytes.size - offset))
            }
            ctx.checkCancelled()
            atomic.finishWrite(output)
        } catch (error: Exception) {
            atomic.failWrite(output)
            throw error
        }
        return path
    }

    private class CancelProbe(private val db: SQLiteDatabase, private val id: String, private val attempt: Int) {
        private var checkedAt = Long.MIN_VALUE
        private var value = false

        @Synchronized
        fun requested(): Boolean {
            if (value) return true
            val now = SystemClock.elapsedRealtime()
            if (checkedAt == Long.MIN_VALUE || now - checkedAt >= UPDATE_INTERVAL_MS) {
                value = db.rawQuery("""SELECT cancel_requested FROM studio_jobs
                    WHERE job_id = ? AND attempt = ? AND state = 'running'""", arrayOf(id, attempt.toString()))
                    .use { cursor -> !cursor.moveToFirst() || cursor.getInt(0) != 0 }
                checkedAt = now
            }
            return value
        }
    }

    private class ProgressReporter(private val db: SQLiteDatabase, private val id: String, private val attempt: Int) {
        private var last = Long.MIN_VALUE

        @Synchronized
        fun report(value: Double, message: String) {
            if (!value.isFinite()) return
            val now = SystemClock.elapsedRealtime()
            if (value != 1.0 && last != Long.MIN_VALUE && now - last < UPDATE_INTERVAL_MS) return
            db.execSQL("""UPDATE studio_jobs SET progress = ?, message = ?, updated_at = ?
                WHERE job_id = ? AND attempt = ? AND state = 'running' AND cancel_requested = 0 AND progress <= ?""",
                arrayOf(value, message.take(512), timestamp(), id, attempt, value))
            last = now
        }
    }

    private fun finish(db: SQLiteDatabase, job: ClaimedJob, outcome: Outcome): Boolean =
        transaction(db) {
            val row = read(this, job.id)
            if (row.getString("state") != "running" || row.getInt("attempt") != job.attempt) return@transaction false
            val terminal = if (row.getBoolean("cancel_requested")) Outcome("cancelled", error = cancelled()) else outcome
            saveTerminal(this, job.id, terminal.state, terminal.result, terminal.error)
            terminal.state != "completed"
        }

    private fun recover(db: SQLiteDatabase) {
        transaction(db) {
            execSQL("""UPDATE studio_jobs SET state = 'interrupted', error = ?, result = NULL,
                cancel_requested = 0, updated_at = ? WHERE state = 'running'""",
                arrayOf(LocalStudioProject.canonicalJson(interrupted(preserveOutputs = true)), timestamp()))
        }
    }

    private fun saveTerminal(db: SQLiteDatabase, id: String, state: String, result: JSONObject? = null, error: JSONObject? = null) {
        db.execSQL("""UPDATE studio_jobs SET state = ?, result = ?, error = ?, cancel_requested = 0,
            progress = CASE WHEN ? = 'completed' THEN 1 ELSE progress END, updated_at = ? WHERE job_id = ?""",
            arrayOf(state, result?.let(LocalStudioProject::canonicalJson), error?.let(LocalStudioProject::canonicalJson),
                state, timestamp(), id))
    }

    private fun read(db: SQLiteDatabase, id: String): JSONObject =
        db.rawQuery("SELECT $PUBLIC_COLUMNS FROM studio_jobs WHERE job_id = ?", arrayOf(id)).use { cursor ->
            if (!cursor.moveToFirst()) throw LocalStudioException("job_not_found", "手机上没有此制作作业。",
                JSONObject().put("job_id", id), repair = "list_jobs")
            publicJob(cursor)
        }

    private fun publicJob(cursor: Cursor): JSONObject {
        val id = cursor.getString(0)
        val attempt = cursor.getInt(6)
        return JSONObject().put("job_id", id).put("project_id", cursor.getString(1))
            .put("expected_revision", cursor.getLong(2)).put("operation_id", cursor.getString(3))
            .put("tool", cursor.getString(4)).put("state", cursor.getString(5)).put("attempt", attempt)
            .put("progress", cursor.getDouble(7)).put("message", cursor.getString(8))
            .put("created_at", cursor.getString(9)).put("updated_at", cursor.getString(10))
            .put("cancel_requested", cursor.getInt(11) != 0).put("workspace", workspace(id, attempt))
            .put("result", cursor.getString(12)?.let(::JSONObject) ?: JSONObject.NULL)
            .put("error", cursor.getString(13)?.let(::JSONObject) ?: JSONObject.NULL)
            .also { job ->
                val expired = app.pipo.nativeapp.data.agent.lifecycle.AgentStudioCleanup.expiredArtifacts(context, job.optJSONObject("result"))
                if (expired.length() > 0) job.put("state", "artifacts_expired").put("artifacts_expired", true)
                    .put("artifacts_available", false).put("expired_artifacts", expired)
                    .put("message", "成品音频缓存已清理，请重新渲染。")
                val retention = job.optJSONObject("result")?.optJSONObject("retention")
                val sourceAssets = retention?.optJSONArray("source_assets")
                val availableSources = JSONArray()
                if (sourceAssets != null) for (index in 0 until sourceAssets.length()) {
                    val asset = sourceAssets.getJSONObject(index)
                    val path = asset.optString("path")
                    val file = File(root.canonicalFile, path).absoluteFile
                    if (!File(path).isAbsolute && file.canonicalFile == file && file.toPath().startsWith(root.canonicalFile.toPath()) &&
                        file.isFile && !app.pipo.nativeapp.data.agent.lifecycle.AgentStudioCleanup.artifactExpired(context, path)) availableSources.put(asset)
                }
                retention?.put("source_assets", availableSources)
                job.put("source_assets", availableSources)
                database.rawQuery("SELECT terminal_state FROM studio_job_retired WHERE job_id = ?", arrayOf(id)).use { retired ->
                    if (retired.moveToFirst()) job.put("state", "record_expired").put("record_expired", true)
                        .put("terminal_state", retired.getString(0)).put("retry_allowed", false).put("apply_allowed", false).put("result_available", false)
                        .put("message", "作业工作记录已按 24 小时规则回收；工程与原始素材仍在，请读取工程后用新的操作 ID 发起作业。")
                }
            }
    }

    private fun queryText(db: SQLiteDatabase, sql: String, vararg args: String): String? =
        db.compileStatement(sql).use { statement ->
            args.forEachIndexed { index, argument -> statement.bindString(index + 1, argument) }
            try { statement.simpleQueryForString() } catch (_: SQLiteDoneException) { null }
        }

    private fun hasQueued(db: SQLiteDatabase): Boolean =
        db.rawQuery("SELECT 1 FROM studio_jobs WHERE state = 'queued' LIMIT 1", null).use { it.moveToFirst() }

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

    private class RunnerLease(private val file: RandomAccessFile, private val lock: FileLock, private val key: String) : Closeable {
        override fun close() {
            try {
                try { lock.release() } finally { file.close() }
            } finally {
                synchronized(activeRoots) { activeRoots.remove(key) }
            }
        }
    }

    private fun acquireRunner(): RunnerLease? {
        val path = File(root, "studio-runner.lock").canonicalFile
        val key = path.path
        // On POSIX, closing a second descriptor for this inode can release this process's lock.
        if (!synchronized(activeRoots) { activeRoots.add(key) }) return null
        var file: RandomAccessFile? = null
        var acquired = false
        try {
            val opened = RandomAccessFile(path, "rw")
            file = opened
            val lock = try { opened.channel.tryLock() } catch (_: OverlappingFileLockException) { null } ?: return null
            acquired = true
            return RunnerLease(opened, lock, key)
        } finally {
            if (!acquired) {
                try { file?.close() } finally { synchronized(activeRoots) { activeRoots.remove(key) } }
            }
        }
    }

    private fun schedule() {
        LocalStudioWorker.enqueue(context)
    }

    private fun storageError(): Nothing = throw LocalStudioException(
        "studio_storage_unavailable", "无法创建手机制作目录。", repair = "check_local_storage",
    )

    private fun interrupted(preserveOutputs: Boolean = false): JSONObject =
        observation("worker_interrupted",
            if (preserveOutputs) "上次作业未确认保存终态，已保留生成的文件。" else "手机制作进程已中断，作业尚未完成。",
            "retry_job", retryable = true)

    private fun cancelled(): JSONObject =
        observation("job_cancelled", "手机制作作业已取消。", "retry_job", retryable = true)

    private fun returnedFailure(output: JSONObject): JSONObject {
        val failure = output.optJSONObject("failure")
        val code = failure?.optString("code")?.takeIf { it.isNotBlank() } ?: "local_studio_operation_failed"
        val reason = failure?.optString("reason")?.takeIf { it.isNotBlank() } ?: "本地制作工具未返回成功结果。"
        val repair = failure?.optJSONArray("repair_actions")?.optJSONObject(0)?.optString("action")
            ?.takeIf { it.isNotBlank() } ?: "inspect_local_studio_arguments"
        return observation(code, reason, repair, retryable = failure?.optBoolean("retryable") == true,
            details = failure?.optJSONObject("details") ?: JSONObject())
    }

    private fun observation(code: String, reason: String, repair: String, retryable: Boolean = false,
                            details: JSONObject = JSONObject()): JSONObject {
        val bounded = try {
            if (LocalStudioProject.canonicalJson(details).toByteArray(Charsets.UTF_8).size <= MAX_ERROR_DETAILS_BYTES) details
            else JSONObject().put("truncated", true)
        } catch (_: Exception) {
            JSONObject().put("truncated", true)
        }
        return JSONObject().put("ok", false).put("status", "failed").put("error_code", code.take(96))
            .put("failure", JSONObject().put("code", code.take(96)).put("stage", "local_worker")
                .put("reason", reason.take(512)).put("details", bounded).put("retryable", retryable)
                .put("unchanged_retry_allowed", false)
                .put("repair_actions", JSONArray().put(JSONObject().put("action", repair.take(96)))))
    }

    internal companion object {
        const val PUBLIC_COLUMNS = "job_id, project_id, expected_revision, operation_id, tool, state, attempt, progress, " +
            "message, created_at, updated_at, cancel_requested, result, error"
        const val MAX_ARGUMENT_BYTES = 256 * 1024
        const val MAX_SNAPSHOT_BYTES = 16 * 1024 * 1024
        const val MAX_RESULT_BYTES = 1024 * 1024
        const val MAX_OPERATIONS = 10_000
        const val MAX_INLINE_OPERATIONS_BYTES = 256 * 1024
        const val MAX_OPERATIONS_BYTES = 32 * 1024 * 1024
        const val MAX_ERROR_DETAILS_BYTES = 16 * 1024
        const val MAX_ARTIFACT_BYTES = StudioArtifactLimits.MAX_BYTES
        const val MIN_FREE_BYTES = 64L * 1024 * 1024
        const val UPDATE_INTERVAL_MS = 250L
        private val activeRoots = HashSet<String>()
        private val TIMESTAMP = DateTimeFormatterBuilder().appendInstant(6).toFormatter()
        fun timestamp(): String = TIMESTAMP.format(Instant.now())
        fun workspace(jobId: String, attempt: Int): String = "jobs/$jobId/attempt-$attempt"
    }
}
