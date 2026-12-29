package app.pipo.nativeapp.data.agent.lifecycle

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDoneException
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.studio.local.LocalStudioJobs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.UUID

/** Owns studio retention metadata only. The coordinator validates and quarantines every candidate. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object AgentStudioCleanup {
    private const val PREFERENCES = "agent-studio-retention"
    private val finalTools = setOf("render_preview", "render_song", "normalize_master", "export_deliverables")
    private val activeStates = setOf("queued", "pending", "running", "interrupted")
    private val temporaryKinds = setOf("studio_upload_part", "studio_delivery_staging")

    fun noteTemporary(context: Context, file: File, kind: String, createdAtMs: Long = System.currentTimeMillis()) {
        require(kind in temporaryKinds)
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val key = "temporary:${file.canonicalPath}"
        prefs.edit().putString(key, JSONObject().put("kind", kind)
            .put("created_at_ms", createdAtMs).toString()).commit()
    }

    fun noteDownloadedArtifact(context: Context, file: File, artifact: String, workspace: String) {
        val root = File(context.cacheDir, "music-studio").canonicalFile
        val target = file.canonicalFile
        if (!target.toPath().startsWith(root.toPath()) || !target.isFile) return
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString("remote_cache:${target.path}", JSONObject().put("created_at_ms", System.currentTimeMillis())
                .put("artifact", artifact).put("workspace", workspace).put("bytes", target.length())
                .put("modified_ms", target.lastModified()).put("generated_audio", artifact.substringBefore('/') == "renders" &&
                    target.extension.lowercase() in setOf("wav", "flac", "mp3", "aac", "m4a", "ogg", "opus", "aif", "aiff")).toString()).commit()
    }

    fun chatUploadRetired(context: Context, workspace: String, transferId: String): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).contains("chat_upload_retired:$workspace:$transferId")

    fun artifactExpired(context: Context, relative: String): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).contains("expired:$relative")

    fun deliveryExpired(context: Context, id: String): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).contains("delivery:$id")

    fun expiredArtifacts(context: Context, result: JSONObject?): JSONArray {
        val paths = result?.optJSONArray("artifacts") ?: return JSONArray()
        return JSONArray().also { expired ->
            for (index in 0 until paths.length()) {
                val path = paths.optString(index)
                if (artifactExpired(context, path)) expired.put(path)
            }
        }
    }

    suspend fun collect(context: Context, nowMs: Long, audioOnly: Boolean = false): AgentCleanupPlan {
        val candidates = mutableListOf<AgentCleanupCandidate>()
        if (!audioOnly) {
            pruneTemporaryMetadata(context, nowMs)
            collectUploadParts(context, nowMs, candidates)
            collectChatRecords(context, nowMs, candidates)
        }
        collectDeliveries(context, nowMs, audioOnly, candidates)
        collectDownloadedArtifacts(context, nowMs, audioOnly, candidates)
        collectNativeMixtapes(context, candidates)
        val workbenchRoot = File(context.filesDir, "dj/chat-workbench").canonicalFile
        for (take in PipoGraph.djChatMixWorkbench.reclaimableAudio()) {
            candidates.add(AgentCleanupCandidate(take.directory, workbenchRoot, "dj_chat_audio", take.builtAtMs, true, take.stationId))
        }
        val local = File(context.filesDir, "music-studio-local").canonicalFile
        if (!local.isDirectory) return AgentCleanupPlan(candidates)
        val projects = File(local, "studio.sqlite3")
        val jobs = File(local, "studio-jobs.sqlite3")
        if (!projects.isFile && !jobs.isFile) return AgentCleanupPlan(candidates)
        if (!projects.isFile) return AgentCleanupPlan(emptyList(), "studio_project_reference_store_missing")
        var retiredRecords = 0
        try {
            if (!audioOnly && jobs.isFile) retiredRecords = retireTerminalRecords(context, local, nowMs)
            val protected = linkedSetOf<String>()
            val allAssets = linkedMapOf<String, MutableSet<String>>()
            val referencedIds = linkedSetOf<String>()
            fun references(value: Any?, field: String? = null) {
                when (value) {
                    is String -> {
                        if (value.startsWith("renders/") || value.startsWith("jobs/")) protected.add(value)
                        val absolute = when {
                            value.startsWith("/") -> File(value).canonicalFile
                            value.startsWith("file://") -> android.net.Uri.parse(value).path?.let { File(it).canonicalFile }
                            else -> null
                        }
                        if (absolute != null) {
                            protected.add(absolute.path)
                            if (absolute.toPath().startsWith(local.toPath())) protected.add(absolute.relativeTo(local).invariantSeparatorsPath)
                        }
                        if (field?.endsWith("asset_id") == true || field?.endsWith("asset_ids") == true) referencedIds.add(value)
                        allAssets[value]?.let(protected::addAll)
                    }
                    is JSONObject -> value.keys().forEach { references(value.opt(it), it) }
                    is JSONArray -> for (index in 0 until value.length()) references(value.opt(index), field)
                }
            }
            fun projectReferences(project: JSONObject, protectRegistered: Boolean = false) {
                // An asset's own registration is not an input. Clips, frozen tracks and sampler
                // mappings are inputs, including every undo/redo snapshot.
                project.keys().forEach { key -> if (key != "assets") references(project.opt(key), key) }
                val assets = project.getJSONArray("assets")
                for (index in 0 until assets.length()) {
                    val asset = assets.getJSONObject(index)
                    allAssets.getOrPut(asset.getString("id")) { linkedSetOf() }.add(asset.getString("path"))
                    if (protectRegistered) protected.add(asset.getString("path"))
                    references(asset.optJSONObject("metadata"))
                }
            }
            readOnly(projects) { db ->
                fun visit(project: JSONObject) {
                    val assets = project.getJSONArray("assets")
                    for (index in 0 until assets.length()) {
                        val asset = assets.getJSONObject(index)
                        allAssets.getOrPut(asset.getString("id")) { linkedSetOf() }.add(asset.getString("path"))
                    }
                    projectReferences(project)
                }
                val ids = db.rawQuery("SELECT id FROM studio_projects", null).use { cursor ->
                    buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
                }
                for (id in ids) {
                    visit(JSONObject(checkNotNull(text(db, "SELECT snapshot FROM studio_projects WHERE id = ?", id))))
                    val history = db.rawQuery("SELECT position FROM studio_project_history WHERE project_id = ?", arrayOf(id)).use { cursor ->
                        buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) }
                    }
                    for (position in history) visit(JSONObject(checkNotNull(text(db,
                        "SELECT snapshot FROM studio_project_history WHERE project_id = ? AND position = ?", id, position.toString()))))
                }
            }
            data class Job(val id: String, val tool: String, val state: String, val finished: Long, val attempt: Int)
            val records = mutableListOf<Job>()
            if (jobs.isFile) readOnly(jobs) { db ->
                val rows = db.rawQuery("SELECT job_id, tool, state, updated_at, attempt FROM studio_jobs", null).use { cursor ->
                    buildList {
                        while (cursor.moveToNext()) add(Job(cursor.getString(0), cursor.getString(1), cursor.getString(2),
                            ownerTime(context, "job:${cursor.getString(0)}", runCatching { Instant.parse(cursor.getString(3)).toEpochMilli() }.getOrDefault(0L), nowMs,
                                remember = !audioOnly), cursor.getInt(4)))
                    }
                }
                for (row in rows) {
                    val output = text(db, "SELECT result FROM studio_jobs WHERE job_id = ?", row.id)?.let(::JSONObject)
                    records.add(row)
                    if (row.state in activeStates || row.state !in setOf("completed", "failed", "cancelled")) {
                        val snapshot = JSONObject(checkNotNull(text(db, "SELECT project_snapshot FROM studio_jobs WHERE job_id = ?", row.id)))
                        projectReferences(snapshot, protectRegistered = true)
                        references(JSONObject(checkNotNull(text(db, "SELECT arguments FROM studio_jobs WHERE job_id = ?", row.id))))
                        references(output)
                        protected.add(LocalStudioJobs.workspace(row.id, row.attempt))
                    } else if (output?.optBoolean("retention_only") == true) {
                        references(output.optJSONObject("retention")?.optJSONArray("input_asset_ids"), "asset_ids")
                        references(output.optJSONObject("retention")?.optJSONArray("input_paths"))
                    } else {
                        // Pending edit proposals can use a render as a real clip/sampler input.
                        // register_asset alone merely records the produced file.
                        val operations = output?.optJSONArray("proposed_operations")
                        if (operations != null) for (index in 0 until operations.length()) {
                            val operation = operations.getJSONObject(index)
                            if (operation.optString("type") == "register_asset") references(operation.optJSONObject("asset")?.optJSONObject("metadata"))
                            else references(operation)
                        }
                        val external = output?.optString("proposed_operations_artifact").orEmpty()
                        if (external.isNotBlank()) {
                            val file = owned(local, external) ?: error("unsafe_operations_artifact")
                            if (!file.isFile) error("missing_operations_artifact")
                            val operationsFile = JSONArray(file.readText())
                            for (index in 0 until operationsFile.length()) {
                                val operation = operationsFile.getJSONObject(index)
                                if (operation.optString("type") == "register_asset") references(operation.optJSONObject("asset")?.optJSONObject("metadata"))
                                else references(operation)
                            }
                            protected.add(external)
                        }
                    }
                }
            }
            referencedIds.forEach { allAssets[it]?.let(protected::addAll) }
            fun used(path: String): Boolean = protected.any { ref -> ref == path || ref.startsWith("$path/") || path.startsWith("$ref/") }
            if (jobs.isFile) readOnly(jobs) { db -> for (job in records) {
                if (job.state == "completed" && job.tool in finalTools) {
                    val output = text(db, "SELECT result FROM studio_jobs WHERE job_id = ?", job.id)?.let(::JSONObject) ?: continue
                    val facts = generatedAudioOwners(local, job.tool, output)
                    val finalPaths = linkedMapOf<String, String?>()
                    for (index in 0 until facts.length()) {
                        val owner = facts.getJSONObject(index)
                        finalPaths[owner.getString("path")] = owner.optString("asset_id").takeIf { it.isNotBlank() && it != "null" }
                    }
                    val artifacts = output.getJSONArray("artifacts").let { array -> (0 until array.length()).map { array.getString(it) }.toSet() }
                    for ((path, assetId) in finalPaths) {
                        if (path !in artifacts || !isFinalAudioPath(path) || used(path)) continue
                        val file = owned(local, path)?.takeIf { it.isFile } ?: continue
                        candidates.add(AgentCleanupCandidate(file, local, "studio_render_audio", job.finished, true, assetId, job.id))
                    }
                }
                if (audioOnly || !AgentRetentionPolicy.expired(job.finished, nowMs, AgentRetentionPolicy.abandonedTemporaryAgeMs)) continue
                jobResultContexts(db, job.id).forEach { path ->
                    if (path == "renders/${job.id}-${job.attempt}-operations.json" && !used(path)) {
                        val contextFile = owned(local, path)?.takeIf { it.isFile }
                        if (contextFile != null) candidates.add(AgentCleanupCandidate(contextFile, local,
                            "studio_job_context", job.finished, false, jobId = job.id))
                    }
                }
                // This exact directory is created by LocalStudioJobs.execute, never a project
                // or raw media directory. Preserve recordings and any live/proposed references.
                if (job.state in setOf("completed", "failed", "cancelled") && job.tool != "record_take") {
                    val workspace = LocalStudioJobs.workspace(job.id, job.attempt)
                    val file = owned(local, workspace)
                    if (file?.isDirectory == true && !used(workspace)) candidates.add(AgentCleanupCandidate(file, local,
                        "studio_job_workspace", job.finished, false, jobId = job.id))
                }
            } }
            candidates.removeAll { it.generatedAudio && used(it.file.canonicalPath) }
        } catch (_: Exception) {
            return AgentCleanupPlan(emptyList(), "studio_reference_scan_unavailable", retiredRecords = retiredRecords)
        }
        return AgentCleanupPlan(candidates.distinctBy { it.file.absolutePath }, retiredRecords = retiredRecords)
    }

    /** Runs only inside the coordinator's idle gate; does not acquire a production lease. */
    private fun retireTerminalRecords(context: Context, root: File, nowMs: Long): Int {
        val file = File(root, "studio-jobs.sqlite3")
        return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("""CREATE TABLE IF NOT EXISTS studio_job_retired (
                job_id TEXT PRIMARY KEY REFERENCES studio_jobs(job_id), retired_at_ms INTEGER NOT NULL,
                terminal_state TEXT NOT NULL)""")
            val protectedJobs = linkedSetOf<String>()
            fun dependencies(value: Any?) {
                when (value) {
                    is String -> protectedJobs.add(value)
                    is JSONObject -> value.keys().forEach { dependencies(value.opt(it)) }
                    is JSONArray -> for (index in 0 until value.length()) dependencies(value.opt(index))
                }
            }
            val active = db.rawQuery("SELECT job_id FROM studio_jobs WHERE state NOT IN ('completed', 'failed', 'cancelled')", null).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            for (id in active) {
                dependencies(JSONObject(checkNotNull(text(db, "SELECT arguments FROM studio_jobs WHERE job_id = ?", id))))
                dependencies(JSONObject(checkNotNull(text(db, "SELECT project_snapshot FROM studio_jobs WHERE job_id = ?", id))))
                text(db, "SELECT result FROM studio_jobs WHERE job_id = ?", id)?.let { dependencies(JSONObject(it)) }
            }
            data class Terminal(val id: String, val state: String, val tool: String, val updated: String, val attempt: Int)
            val rows = db.rawQuery("""SELECT job_id, state, tool, updated_at, attempt FROM studio_jobs j
                WHERE state IN ('completed', 'failed', 'cancelled') AND NOT EXISTS
                (SELECT 1 FROM studio_job_retired r WHERE r.job_id = j.job_id)""", null).use { cursor ->
                buildList { while (cursor.moveToNext()) add(Terminal(cursor.getString(0), cursor.getString(1),
                    cursor.getString(2), cursor.getString(3), cursor.getInt(4))) }
            }
            var count = 0
            db.beginTransactionNonExclusive()
            try {
                for (row in rows) {
                    val finished = ownerTime(context, "job:${row.id}", runCatching { Instant.parse(row.updated).toEpochMilli() }.getOrDefault(0L), nowMs)
                    if (row.id in protectedJobs || !AgentRetentionPolicy.expired(finished, nowMs, AgentRetentionPolicy.terminalRecordAgeMs)) continue
                    val compact = runCatching {
                        val output = text(db, "SELECT result FROM studio_jobs WHERE job_id = ?", row.id)?.let(::JSONObject)
                        val paths = linkedSetOf<String>()
                        val assets = linkedSetOf<String>()
                        fun inputs(value: Any?, field: String? = null) {
                            when (value) {
                                is String -> {
                                    if (value.startsWith("renders/") || value.startsWith("jobs/") || value.startsWith("/") || value.startsWith("file://")) paths.add(value)
                                    if (field?.endsWith("asset_id") == true || field?.endsWith("asset_ids") == true) assets.add(value)
                                }
                                is JSONObject -> value.keys().forEach { inputs(value.opt(it), it) }
                                is JSONArray -> for (index in 0 until value.length()) inputs(value.opt(index), field)
                            }
                        }
                        val operations = output?.let { outputOperations(root, it) }
                        if (operations != null) for (index in 0 until operations.length()) {
                            val operation = operations.getJSONObject(index)
                            if (operation.optString("type") == "register_asset") inputs(operation.optJSONObject("asset")?.optJSONObject("metadata"))
                            else inputs(operation)
                        }
                        inputs(output?.optJSONObject("asset")?.optJSONObject("metadata"))
                        val external = output?.optString("proposed_operations_artifact").orEmpty()
                        val contexts = JSONArray()
                        if (external == "renders/${row.id}-${row.attempt}-operations.json") contexts.put(external)
                        val generated = if (output != null && row.tool in finalTools) generatedAudioOwners(root, row.tool, output, operations) else JSONArray()
                        if (row.state == "completed" && row.tool in finalTools) {
                            val artifacts = output?.optJSONArray("artifacts") ?: error("missing_audio_owner_artifacts")
                            val ownedPaths = (0 until artifacts.length()).map { artifacts.getString(it) }.toSet()
                            if (generated.length() == 0 || (0 until generated.length()).any { generated.getJSONObject(it).getString("path") !in ownedPaths })
                                error("incomplete_audio_owner")
                        }
                        val generatedPaths = (0 until generated.length()).map { generated.getJSONObject(it).getString("path") }.toSet()
                        val sourceAssets = linkedMapOf<String, JSONObject>()
                        fun sourceAsset(asset: JSONObject?) {
                            if (asset == null) return
                            val path = asset.optString("path")
                            if (path in generatedPaths || artifactExpired(context, path) || owned(root, path)?.isFile != true) return
                            val descriptor = JSONObject()
                            for (field in listOf("id", "path", "name", "sample_rate", "channels", "frames", "start_frame", "track_id"))
                                if (asset.has(field)) descriptor.put(field, asset.get(field))
                            asset.optJSONObject("metadata")?.optString("source_asset_id")?.takeIf(String::isNotBlank)?.let {
                                descriptor.put("metadata", JSONObject().put("source_asset_id", it))
                            }
                            sourceAssets[path] = descriptor
                        }
                        sourceAsset(output?.optJSONObject("asset"))
                        if (operations != null) for (index in 0 until operations.length())
                            sourceAsset(operations.getJSONObject(index).optJSONObject("asset"))
                        val stems = output?.optJSONArray("stems") ?: output?.optJSONObject("delivery")?.optJSONArray("stems")
                        if (stems != null) for (index in 0 until stems.length()) sourceAsset(stems.getJSONObject(index))
                        JSONObject().put("retention_only", true).put("source_revision", output?.opt("source_revision") ?: JSONObject.NULL)
                            .put("artifacts", output?.optJSONArray("artifacts") ?: JSONArray())
                            .put("retention", JSONObject().put("version", 1)
                                .put("generated_audio", generated)
                                .put("input_asset_ids", JSONArray(assets.toList())).put("input_paths", JSONArray(paths.toList()))
                                .put("source_assets", JSONArray(sourceAssets.values.toList()))
                                .put("context_artifacts", contexts))
                    }.getOrNull() ?: continue // Unreadable dependency/owner metadata stays intact.
                    db.execSQL("""UPDATE studio_jobs SET project_snapshot = '{}', progress = 0, message = '', error = NULL,
                        cancel_requested = 0, result = ? WHERE job_id = ? AND state = ?""",
                        arrayOf(compact.toString(), row.id, row.state))
                    db.execSQL("INSERT INTO studio_job_retired (job_id, retired_at_ms, terminal_state) VALUES (?, ?, ?)",
                        arrayOf(row.id, nowMs, row.state))
                    count += 1
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            // Free cleared SQLite pages after this stable batch; no project/history database is touched.
            if (count > 0) runCatching { db.execSQL("VACUUM") }
            count
        }
    }

    private fun outputOperations(root: File, output: JSONObject): JSONArray? {
        output.optJSONArray("proposed_operations")?.let { return it }
        val relative = output.optString("proposed_operations_artifact").takeIf(String::isNotBlank) ?: return null
        val file = owned(root, relative)?.takeIf { it.isFile } ?: error("missing_operations_artifact")
        if (file.length() !in 1L..LocalStudioJobs.MAX_OPERATIONS_BYTES.toLong()) error("invalid_operations_artifact_size")
        return JSONArray(file.readText())
    }

    private fun generatedAudioOwners(root: File, tool: String, output: JSONObject, operations: JSONArray? = null): JSONArray {
        if (output.optBoolean("retention_only")) return output.getJSONObject("retention").getJSONArray("generated_audio")
        val paths = linkedMapOf<String, String?>()
        output.optJSONObject("asset")?.let { paths[it.getString("path")] = it.optString("id").takeIf(String::isNotBlank) }
        val delivery = output.optJSONObject("delivery")
        val stems = (output.optJSONArray("stems") ?: delivery?.optJSONArray("stems"))?.let { list ->
            (0 until list.length()).map { list.getJSONObject(it).getString("path") }.toSet()
        }.orEmpty()
        if (tool == "export_deliverables") {
            val export = checkNotNull(delivery)
            export.optJSONObject("master")?.optString("path")?.takeIf(String::isNotBlank)?.let { paths[it] = null }
            export.optJSONObject("variants")?.let { variants -> variants.keys().forEach { paths[variants.getString(it)] = null } }
            val proposed = operations ?: outputOperations(root, output)
            if (proposed != null) for (index in 0 until proposed.length()) {
                val asset = proposed.getJSONObject(index).optJSONObject("asset") ?: continue
                val path = asset.optString("path")
                if (asset.optJSONObject("metadata")?.has("render") == true) paths[path] = asset.optString("id")
            }
        }
        paths.keys.removeAll(stems)
        return JSONArray().also { array -> paths.forEach { (path, id) -> array.put(JSONObject().put("path", path).put("asset_id", id ?: JSONObject.NULL)) } }
    }

    private fun jobResultContexts(db: SQLiteDatabase, jobId: String): List<String> {
        val output = text(db, "SELECT result FROM studio_jobs WHERE job_id = ?", jobId)?.let(::JSONObject) ?: return emptyList()
        if (!output.optBoolean("retention_only")) return emptyList()
        val paths = output.optJSONObject("retention")?.optJSONArray("context_artifacts") ?: return emptyList()
        return (0 until paths.length()).map { paths.getString(it) }
    }

    suspend fun onQuarantined(context: Context, candidate: AgentCleanupCandidate, nowMs: Long) {
        val edit = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
        when (candidate.kind) {
            "studio_render_audio" -> {
                val root = File(context.filesDir, "music-studio-local").canonicalFile
                val relative = candidate.file.relativeTo(root).invariantSeparatorsPath
                edit.putString("expired:$relative", JSONObject().put("expired_at_ms", nowMs)
                    .put("job_id", candidate.jobId).toString())
            }
            "studio_mixtape_delivery" -> candidate.resultId?.let { edit.putLong("delivery:$it", nowMs) }
            "dj_station_audio" -> candidate.resultId?.let { id ->
                val store = app.pipo.nativeapp.data.PipoGraph.djStations
                val current = store.byId(id)
                // A recovered journal may refer to an older production with the same station ID.
                if (current == null || (current.builtAtMs == candidate.createdAtMs &&
                        current.status == app.pipo.nativeapp.data.dj.station.DjStationStatus.Ready && !current.chatWorkbench)) {
                    check(store.expireGeneratedAudio(id, candidate.createdAtMs)) { "native_mixtape_owner_changed" }
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                        if (app.pipo.nativeapp.data.dj.DjMode.current()?.stationId == id) {
                            app.pipo.nativeapp.data.dj.DjMode.stop("generated_audio_expired")
                            app.pipo.nativeapp.playback.BackgroundAgentContinuation.clear()
                            app.pipo.nativeapp.data.PipoGraph.lastPlayback.setContinuation(null)
                        }
                    }
                }
            }
            "studio_chat_record" -> {
                val root = File(context.filesDir, "studio-chat").canonicalFile
                val parts = candidate.file.relativeTo(root).invariantSeparatorsPath.split('/')
                if (parts.size == 3 && parts[1] == "uploads" && parts[2].endsWith(".json") && validId(parts[2].removeSuffix(".json"))) {
                    edit.putLong("chat_upload_retired:${parts[0]}:${parts[2].removeSuffix(".json")}", nowMs)
                }
            }
            "studio_remote_cache" -> {
                val key = "remote_cache:${candidate.file.canonicalPath}"
                val current = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(key, null)?.let { runCatching { JSONObject(it) }.getOrNull() }
                if (current?.optLong("created_at_ms") == candidate.createdAtMs) edit.remove(key)
            }
        }
        edit.remove("temporary:${candidate.file.canonicalPath}")
        check(edit.commit()) { "studio_retention_metadata_unavailable" }
    }

    private fun collectDeliveries(context: Context, nowMs: Long, audioOnly: Boolean, candidates: MutableList<AgentCleanupCandidate>) {
        val owner = app.pipo.nativeapp.data.studio.StudioMixtapeDelivery(context, app.pipo.nativeapp.data.studio.MusicStudioClient(context))
        for (base in listOf(context.filesDir, context.cacheDir)) {
            val root = File(base.canonicalFile, "studio-mixtape-deliveries")
            if (root.canonicalFile != root) continue
            for (directory in root.listFiles().orEmpty()) {
                if (directory.canonicalFile != directory.absoluteFile || !directory.isDirectory) continue
                if (validId(directory.name)) {
                    val files = directory.listFiles() ?: continue
                    if (files.map { it.name }.toSet() != setOf("mix.wav", "record.json") ||
                        files.any { !it.isFile || it.canonicalFile != it.absoluteFile }) continue
                    val record = owner.result(directory.name)?.takeIf { it.audio.parentFile?.canonicalFile == directory } ?: continue
                    val created = ownerTime(context, "delivery:${record.id}", record.createdAtMs, nowMs, remember = !audioOnly)
                    candidates.add(AgentCleanupCandidate(directory, root, "studio_mixtape_delivery", created, true, record.id, record.jobId))
                } else if (!audioOnly && directory.name.startsWith(".") && directory.name.length == 74 &&
                    validId(directory.name.substring(1, 37)) && directory.name[37] == '-' && validId(directory.name.substring(38))
                ) temporary(context, directory, root, "studio_delivery_staging", nowMs)?.let(candidates::add)
            }
        }
    }

    private fun collectChatRecords(context: Context, nowMs: Long, candidates: MutableList<AgentCleanupCandidate>) {
        val root = File(context.filesDir, "studio-chat").canonicalFile
        val currentEpoch = app.pipo.nativeapp.data.PipoGraph.petMemory.conversationEpoch()
        fun record(file: File, workspace: String): JSONObject? {
            if (!file.isFile || file.canonicalFile != file.absoluteFile || file.length() !in 1..1_048_576L ||
                File(file.path + ".bak").exists() || File(file.path + ".new").exists()) return null
            return runCatching { JSONObject(file.readText()) }.getOrNull()?.takeIf { it.optString("workspace_key") == workspace }
        }
        val bindingName = Regex("conversation-(0|[1-9][0-9]*)\\.json")
        root.listFiles().orEmpty().forEach { workspace ->
            if (!workspace.isDirectory || workspace.canonicalFile != workspace.absoluteFile) return@forEach
            workspace.listFiles().orEmpty().forEach binding@ { file ->
                val match = bindingName.matchEntire(file.name) ?: return@binding
                val epoch = match.groupValues[1].toLongOrNull() ?: return@binding
                if (epoch == currentEpoch) return@binding
                val value = record(file, workspace.name) ?: return@binding
                if (!validId(value.optString("project_id")) || (value.has("conversation_epoch") && value.optLong("conversation_epoch", -1L) != epoch)) return@binding
                val updated = ownerTime(context, "chat_binding:${workspace.name}:$epoch", value.optLong("updated_at_ms"), nowMs)
                if (AgentRetentionPolicy.expired(updated, nowMs, AgentRetentionPolicy.terminalRecordAgeMs))
                    candidates.add(AgentCleanupCandidate(file, root, "studio_chat_record", updated, false))
            }
            val uploads = File(workspace, "uploads")
            if (uploads.canonicalFile != uploads.absoluteFile) return@forEach
            uploads.listFiles().orEmpty().forEach upload@ { file ->
                val id = file.name.removeSuffix(".json")
                if (!file.name.endsWith(".json") || !validId(id)) return@upload
                val value = record(file, workspace.name) ?: return@upload
                val epochValue = value.opt("conversation_epoch") as? Number ?: return@upload
                val epoch = epochValue.toLong()
                if (epoch < 0L || epoch.toDouble() != epochValue.toDouble() || epoch == currentEpoch ||
                    value.optString("track_id").isBlank() || value.optString("transfer_id", id) != id) return@upload
                val updated = ownerTime(context, "chat_upload:${workspace.name}:$id", value.optLong("updated_at_ms"), nowMs)
                if (AgentRetentionPolicy.expired(updated, nowMs, AgentRetentionPolicy.terminalRecordAgeMs))
                    candidates.add(AgentCleanupCandidate(file, root, "studio_chat_record", updated, false))
            }
        }
    }

    private fun collectDownloadedArtifacts(context: Context, nowMs: Long, audioOnly: Boolean, candidates: MutableList<AgentCleanupCandidate>) {
        val root = File(context.cacheDir.canonicalFile, "music-studio")
        if (root.canonicalFile != root) return
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).all.forEach { (key, value) ->
            if (!key.startsWith("remote_cache:") || value !is String) return@forEach
            val record = runCatching { JSONObject(value) }.getOrNull() ?: return@forEach
            val created = record.optLong("created_at_ms")
            val generatedAudio = record.optBoolean("generated_audio")
            if (!generatedAudio && (audioOnly || !AgentRetentionPolicy.expired(created, nowMs, AgentRetentionPolicy.abandonedTemporaryAgeMs))) return@forEach
            val workspace = record.optString("workspace")
            val artifact = record.optString("artifact")
            if (workspace != "offline" && !validId(workspace)) return@forEach
            val file = File(key.removePrefix("remote_cache:")).absoluteFile
            if (file != owned(root, "$workspace/$artifact") || !file.isFile ||
                file.length() != record.optLong("bytes") || file.lastModified() != record.optLong("modified_ms")) return@forEach
            // StudioMixtapeDelivery downloads audio after validating the completed job and asset descriptor.
            if (generatedAudio && (created <= 0L || !isFinalAudioPath(artifact))) return@forEach
            candidates.add(AgentCleanupCandidate(file, root, "studio_remote_cache", created, generatedAudio))
        }
    }

    private fun isFinalAudioPath(path: String): Boolean {
        val parts = path.split('/')
        if (parts.first() != "renders") return false
        return when (parts.size) {
            2 -> parts[1].endsWith(".wav") && validId(parts[1].removeSuffix(".wav"))
            3 -> parts[1].startsWith("master-") && validId(parts[1].removePrefix("master-")) && parts[2] == "master.wav"
            else -> false
        }
    }

    private fun collectNativeMixtapes(context: Context, candidates: MutableList<AgentCleanupCandidate>) {
        val root = File(context.filesDir, "dj/stems").canonicalFile
        val stations = app.pipo.nativeapp.data.PipoGraph.djStations.all()
        data class AudioOwner(val id: String, val finished: Long, val directory: File, val paths: List<String>)
        val owners = linkedMapOf<String, AudioOwner>()
        for (station in stations) {
            if (station.status != app.pipo.nativeapp.data.dj.station.DjStationStatus.Ready || station.chatWorkbench) continue
            val finished = station.builtAtMs ?: continue
            val directory = owned(root, station.id)?.takeIf { it.isDirectory } ?: continue
            val paths = station.boundaries.flatMap { it.outgoingStem?.paths().orEmpty() + it.incomingStem?.paths().orEmpty() }
            owners[station.id] = AudioOwner(station.id, finished, directory, paths)
        }
        root.listFiles().orEmpty().forEach { directory ->
            if (!directory.isDirectory || directory.canonicalFile != directory.absoluteFile) return@forEach
            val file = File(directory, "retention-owner.json")
            if (!file.isFile || file.canonicalFile != file.absoluteFile || file.length() !in 1..1_048_576L) return@forEach
            val record = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return@forEach
            val id = record.optString("station_id")
            if (record.optInt("version") != 1 || id != directory.name || record.optBoolean("chat_workbench", true) ||
                stations.any { it.id == id }) return@forEach
            val relative = record.optJSONArray("owned_paths") ?: return@forEach
            val paths = mutableListOf<String>()
            for (index in 0 until relative.length()) {
                val path = owned(directory, relative.optString(index)) ?: return@forEach
                paths.add(path.path)
            }
            owners[id] = AudioOwner(id, record.optLong("built_at_ms"), directory, paths)
        }
        for (owner in owners.values) {
            if (owner.finished <= 0L) continue
            if (owner.paths.isEmpty() || owner.paths.any { path ->
                    val file = File(path).absoluteFile
                    file.canonicalFile != file || !file.toPath().startsWith(owner.directory.toPath())
                }) continue
            val shared = stations.any { other -> other.id != owner.id && other.boundaries.any { boundary ->
                (boundary.outgoingStem?.paths().orEmpty() + boundary.incomingStem?.paths().orEmpty()).any {
                    File(it).canonicalFile.toPath().startsWith(owner.directory.toPath())
                }
            } }
            if (!shared) candidates.add(AgentCleanupCandidate(owner.directory, root, "dj_station_audio", owner.finished, true, owner.id))
        }
    }

    private fun collectUploadParts(context: Context, nowMs: Long, candidates: MutableList<AgentCleanupCandidate>) {
        val root = File(context.filesDir, "music-studio-local").canonicalFile
        File(root, "media").listFiles().orEmpty().forEach { file ->
            // LocalStudioEngine.importFile owns exactly media/.<upload UUID>.part.
            if (file.isFile && file.name.length == 42 && file.name.startsWith(".") && file.name.endsWith(".part") &&
                validId(file.name.substring(1, 37)) && file.canonicalFile == file.absoluteFile
            ) temporary(context, file, root, "studio_upload_part", nowMs)?.let(candidates::add)
        }
    }

    private fun temporary(context: Context, file: File, root: File, kind: String, nowMs: Long): AgentCleanupCandidate? {
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val key = "temporary:${file.canonicalPath}"
        val record = prefs.getString(key, null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (record == null) { noteTemporary(context, file, kind, nowMs); return null }
        val created = record.optLong("created_at_ms")
        return if (record.optString("kind") == kind && AgentRetentionPolicy.expired(created, nowMs, AgentRetentionPolicy.abandonedTemporaryAgeMs))
            AgentCleanupCandidate(file, root, kind, created, false) else null
    }

    private fun pruneTemporaryMetadata(context: Context, nowMs: Long) {
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val edit = prefs.edit()
        prefs.all.forEach { (key, value) ->
            if (key.startsWith("temporary:") && value is String) {
                val metadata = runCatching { JSONObject(value) }.getOrNull()
                if (metadata?.optString("kind") in temporaryKinds &&
                    AgentRetentionPolicy.expired(metadata?.optLong("created_at_ms") ?: 0L, nowMs, AgentRetentionPolicy.terminalRecordAgeMs) &&
                    !File(key.removePrefix("temporary:")).exists()
                ) edit.remove(key)
            }
        }
        edit.commit()
    }

    private fun ownerTime(context: Context, owner: String, timestampMs: Long, nowMs: Long, remember: Boolean = true): Long {
        if (timestampMs > 0L) return timestampMs
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val key = "first_seen:$owner"
        val previous = prefs.getLong(key, 0L)
        if (previous > 0L) return previous
        if (remember) prefs.edit().putLong(key, nowMs).commit()
        return nowMs
    }

    private fun owned(root: File, relative: String): File? {
        if (File(relative).isAbsolute || relative.split('/').any { it.isBlank() || it == "." || it == ".." }) return null
        val file = File(root, relative).absoluteFile
        return file.takeIf { it.canonicalFile == it && it.toPath().startsWith(root.toPath()) }
    }

    private fun <T> readOnly(file: File, action: (SQLiteDatabase) -> T): T =
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use(action)

    private fun text(db: SQLiteDatabase, sql: String, vararg arguments: String): String? = db.compileStatement(sql).use { statement ->
        arguments.forEachIndexed { index, value -> statement.bindString(index + 1, value) }
        try { statement.simpleQueryForString() } catch (_: SQLiteDoneException) { null }
    }

    private fun validId(value: String): Boolean = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
}
