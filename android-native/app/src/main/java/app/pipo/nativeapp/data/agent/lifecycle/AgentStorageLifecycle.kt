package app.pipo.nativeapp.data.agent.lifecycle

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.agent.execute.MediaControllerPlaybackTools
import app.pipo.nativeapp.data.dj.DjMode
import app.pipo.nativeapp.playback.PipoPlaybackService
import app.pipo.nativeapp.playback.PlaybackSessionClock
import app.pipo.nativeapp.playback.GeneratedAudioEntry
import app.pipo.nativeapp.playback.PipoMediaCache
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Local lifecycle owner. No server deletion and no generic filesDir/cacheDir sweep. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object AgentStorageLifecycle {
    private val maintenanceMutex = Mutex()
    private val mutableChanges = MutableStateFlow(0L)
    val changes = mutableChanges.asStateFlow()
    private val constraints get() = Constraints.Builder().setRequiresBatteryNotLow(true).build()

    fun install(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork("agent-retention-periodic",
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<AgentRetentionWorker>(AgentRetentionPolicy.maintenanceIntervalMs, TimeUnit.MILLISECONDS)
                .setConstraints(constraints).build())
        request(context)
    }

    fun request(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork("agent-retention-now", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<AgentRetentionWorker>().setConstraints(constraints).build())
    }

    suspend fun newConversation(context: Context, clearHistory: Boolean = false): Long = withContext(Dispatchers.IO) {
        val epoch = PipoGraph.agentTasks.switchConversation {
            if (clearHistory) PipoGraph.petMemory.clearConversation() else PipoGraph.petMemory.startNewConversation()
        }
        request(context)
        epoch
    }

    suspend fun maintain(context: Context) {
        runMaintenance(context, audioOnly = false, clear = false)
    }

    suspend fun manageAudio(context: Context, clear: Boolean = false): Boolean =
        runMaintenance(context, audioOnly = true, clear = clear)

    private suspend fun runMaintenance(context: Context, audioOnly: Boolean, clear: Boolean): Boolean =
        maintenanceMutex.withLock { withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        // This owner only retires its own expired, inactive reference-download jobs.
        // No reference source is registered as a permanent project input by analysis.
        if (!audioOnly) runCatching { PipoGraph.onlineMediaAnalyzer.cleanupExpired() }
        val epoch = PipoGraph.petMemory.conversationEpoch()
        val tasks = PipoGraph.agentTasks.store
        val removedTasks = if (audioOnly) 0 else tasks.pruneExpiredRecords(now, epoch)
        val retained = tasks.tasks.value
        val protected = retained.filter { it.status.isPending || it.hasRecoverableCheckpoint }
        val removedArchives = if (audioOnly) 0 else PipoGraph.petMemory.pruneExpiredArchives(now, protected.map { it.conversationEpoch }.toSet() + epoch)
        val removedReceipts = if (audioOnly) 0 else MediaControllerPlaybackTools.pruneExpiredReceipts(context, retained.map { it.id }.toSet(), now)
        var files = 0
        var bytes = 0L
        var retiredStudioRecords = 0
        var skipped = ""
        if (protected.isNotEmpty()) skipped = "task_in_use"
        else {
            val ran = AgentStorageGate.whenIdle {
                if (hasProtectedTasks()) { skipped = "task_in_use"; return@whenIdle true }
                val plan = AgentStudioCleanup.collect(context, now, audioOnly = audioOnly)
                retiredStudioRecords = plan.retiredRecords
                if (plan.blockedReason != null) { skipped = plan.blockedReason; return@whenIdle true }
                // A stopped previous run may already have moved payloads. Finish the owner update first.
                for (box in trashRoot(context).listFiles().orEmpty()) {
                    coroutineContext.ensureActive()
                    val candidate = readJournal(context, box) ?: continue
                    if (audioOnly && !candidate.generatedAudio) continue
                    val payload = File(box, "payload")
                    if (payload.exists()) {
                        // After a process restart the producer may have created a new generation
                        // at the same logical path. Its owner must not be retired by an old journal.
                        if (candidate.file.exists()) { skipped = "replacement_owner_present"; continue }
                        AgentStudioCleanup.onQuarantined(context, candidate, now)
                        if (candidate.generatedAudio) PipoGraph.lastPlayback.pruneExpiredTracks(persistMetadata = candidate.kind == "dj_station_audio") { matches(it, candidate) }
                        val size = sizeOf(payload)
                        if (deleteOwnedTree(payload, trashRoot(context))) { files++; bytes += size }
                    }
                    if (!payload.exists()) deleteOwnedTree(box, trashRoot(context))
                }
                val eligible = plan.candidates.distinctBy { it.file }.filter { eligible(context, it, now) }
                val entries = eligible.filter { it.generatedAudio }.map { candidate ->
                    val key = when (candidate.kind) {
                        "studio_mixtape_delivery" -> "studio-mixtape:${candidate.resultId}:local"
                        "dj_chat_audio", "dj_station_audio" -> "dj:${candidate.resultId}:local"
                        else -> candidate.file.absolutePath
                    }
                    GeneratedAudioEntry(candidate.file, key, sizeOf(candidate.file), candidate.createdAtMs)
                }
                val selected = if (clear) entries.mapTo(HashSet()) { it.file }
                    else PipoMediaCache.selectForEviction(context, entries)
                var controller: MediaController? = null
                try {
                    if (selected.isNotEmpty()) controller = try { connect(context) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                    for (candidate in eligible) {
                        coroutineContext.ensureActive()
                        if (hasProtectedTasks()) { skipped = "task_in_use"; break }
                        if (candidate.generatedAudio && candidate.file !in selected) continue
                        if (audioOnly && !candidate.generatedAudio) continue
                        if (candidate.generatedAudio && controller == null) { skipped = "player_unavailable"; continue }
                        val box = File(trashRoot(context), UUID.randomUUID().toString()).apply { mkdirs() }
                        writeJournal(box, candidate)
                        val size = sizeOf(candidate.file)
                        val modified = candidate.file.lastModified()
                        val moved = withContext(Dispatchers.Main.immediate) {
                            if (hasProtectedTasks() || AgentAudioPins.protects(candidate.file) || candidate.file.lastModified() != modified) false
                            else if (candidate.generatedAudio) retirePlaybackReferences(controller!!, candidate) {
                                candidate.file.renameTo(File(box, "payload"))
                            } else candidate.file.renameTo(File(box, "payload"))
                        }
                        if (!moved) { deleteOwnedTree(box, trashRoot(context)); continue }
                        AgentStudioCleanup.onQuarantined(context, candidate, now)
                        if (candidate.generatedAudio) PipoGraph.lastPlayback.pruneExpiredTracks(persistMetadata = candidate.kind == "dj_station_audio") { matches(it, candidate) }
                        if (deleteOwnedTree(File(box, "payload"), trashRoot(context))) { files++; bytes += size }
                        else skipped = "delete_failed"
                        if (!File(box, "payload").exists()) deleteOwnedTree(box, trashRoot(context))
                    }
                } finally {
                    PipoMediaCache.updateGenerated(entries.filter { it.file.exists() })
                    withContext(NonCancellable + Dispatchers.Main.immediate) { controller?.release() }
                }
                true
            }
            if (ran == null) skipped = "producer_in_use"
        }
        if (!clear && skipped.isNotEmpty()) PipoMediaCache.trimPlaybackOnly()
        if (removedTasks + removedArchives + removedReceipts + retiredStudioRecords + files > 0) mutableChanges.value += 1L
        DiagnosticsLogStore.record("agent_retention", "maintenance", mapOf("expiredTasks" to removedTasks,
            "expiredArchives" to removedArchives, "expiredReceipts" to removedReceipts,
            "retiredStudioRecords" to retiredStudioRecords,
            "removedPayloads" to files, "freedBytes" to bytes, "skipReason" to skipped))
        skipped.isEmpty()
    } }

    private fun hasProtectedTasks(): Boolean = PipoGraph.agentTasks.store.tasks.value.any {
        it.status.isPending || it.hasRecoverableCheckpoint
    }

    /** Main looper: pin checks, timeline retirement and source rename cannot interleave with a UI play command. */
    private fun retirePlaybackReferences(player: Player, candidate: AgentCleanupCandidate, quarantine: () -> Boolean): Boolean {
        val active = player.isPlaying || player.playWhenReady && player.playbackState != Player.STATE_ENDED
        if (active && candidate.kind in setOf("dj_station_audio", "dj_chat_audio") &&
            DjMode.current()?.stationId == candidate.resultId) return false
        val indices = (0 until player.mediaItemCount).filter { matches(player.getMediaItemAt(it), candidate) }
        if (active && indices.isNotEmpty()) return false
        if (!quarantine()) return false
        if (indices.isNotEmpty()) {
            PlaybackSessionClock.noteExternalPlayerMutation()
            indices.asReversed().forEach(player::removeMediaItem)
            PlaybackSessionClock.bump("generated_audio_expired")
        }
        return true
    }

    private fun matches(item: MediaItem, candidate: AgentCleanupCandidate): Boolean =
        matchesId(item.mediaId, candidate) || listOfNotNull(item.localConfiguration?.uri, item.requestMetadata.mediaUri)
            .any { matchesUri(it.toString(), candidate) }

    private fun matches(track: NativeTrack, candidate: AgentCleanupCandidate): Boolean =
        matchesId(track.id, candidate) || matchesUri(track.streamUrl, candidate)

    private fun matchesId(id: String, candidate: AgentCleanupCandidate): Boolean {
        val result = candidate.resultId ?: return false
        return when (candidate.kind) {
            "studio_mixtape_delivery" -> id == "studio-mixtape:$result" || id.startsWith("studio-mixtape:$result:chapter:")
            "dj_station_audio" -> id.startsWith("mixtape:$result:") || id.startsWith("dj:$result:")
            else -> false
        }
    }

    private fun matchesUri(raw: String, candidate: AgentCleanupCandidate): Boolean = runCatching {
        val uri = Uri.parse(raw)
        if (uri.scheme != "file") false else {
            val path = File(uri.path ?: return@runCatching false).canonicalPath
            val source = candidate.file.canonicalPath
            path == source || path.startsWith(source + File.separator)
        }
    }.getOrDefault(false)

    private fun eligible(context: Context, candidate: AgentCleanupCandidate, now: Long): Boolean =
        candidate.kind in kinds && (candidate.kind !in audioKinds || candidate.generatedAudio) &&
            (candidate.generatedAudio || AgentRetentionPolicy.expired(candidate.createdAtMs, now, AgentRetentionPolicy.abandonedTemporaryAgeMs)) &&
            owned(context, candidate.file, candidate.allowedRoot) && candidate.file.exists() &&
            candidate.file.walkTopDown().none { Files.isSymbolicLink(it.toPath()) }

    private fun owned(context: Context, file: File, root: File): Boolean = runCatching {
        val bases = listOf(File(context.filesDir, "music-studio-local"), File(context.filesDir, "studio-mixtape-deliveries"),
            File(context.cacheDir, "studio-mixtape-deliveries"), File(context.filesDir, "dj/chat-workbench"),
            File(context.filesDir, "dj/stems"), File(context.filesDir, "studio-chat"), File(context.cacheDir, "music-studio"))
        val owner = root.canonicalFile
        if (bases.none { owner == it.canonicalFile || owner.path.startsWith(it.canonicalPath + File.separator) }) return@runCatching false
        if (!file.canonicalPath.startsWith(owner.path + File.separator)) return@runCatching false
        var current: File? = file.absoluteFile
        val stop = if (owner.path.startsWith(context.filesDir.canonicalPath + File.separator)) context.filesDir.absoluteFile else context.cacheDir.absoluteFile
        while (current != null) {
            if (Files.isSymbolicLink(current.toPath())) return@runCatching false
            if (current == stop) return@runCatching true
            current = current.parentFile
        }
        false
    }.getOrDefault(false)

    private fun trashRoot(context: Context) = File(context.filesDir, "agent-retention-trash").apply {
        check(canonicalFile == absoluteFile && !Files.isSymbolicLink(toPath())) { "Unsafe retention trash root" }
        check(isDirectory || mkdirs()) { "Retention trash is unavailable" }
    }

    private fun writeJournal(box: File, candidate: AgentCleanupCandidate) {
        val json = JSONObject().put("version", 1).put("source", candidate.file.absolutePath)
            .put("root", candidate.allowedRoot.absolutePath).put("kind", candidate.kind).put("created", candidate.createdAtMs)
            .put("audio", candidate.generatedAudio).put("result", candidate.resultId).put("job", candidate.jobId)
        File(box, "owner.json").outputStream().use { it.write(json.toString().toByteArray()); it.fd.sync() }
    }

    private fun readJournal(context: Context, box: File): AgentCleanupCandidate? = runCatching {
        UUID.fromString(box.name)
        if (Files.isSymbolicLink(box.toPath())) return@runCatching null
        val file = File(box, "owner.json")
        if (Files.isSymbolicLink(file.toPath()) || file.length() !in 1..16_384) return@runCatching null
        val row = JSONObject(file.readText())
        val candidate = AgentCleanupCandidate(File(row.getString("source")), File(row.getString("root")),
            row.getString("kind"), row.getLong("created"), row.getBoolean("audio"),
            row.optString("result").takeIf { it.isNotBlank() && it != "null" }, row.optString("job").takeIf { it.isNotBlank() && it != "null" })
        candidate.takeIf { row.optInt("version") == 1 && it.kind in kinds && (it.kind !in audioKinds || it.generatedAudio) && owned(context, it.file, it.allowedRoot) }
    }.getOrNull()

    private fun sizeOf(file: File): Long = if (file.isDirectory) file.walkTopDown().filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
        .sumOf { it.length() } else file.length()

    private fun deleteOwnedTree(file: File, root: File): Boolean {
        if (!file.absolutePath.startsWith(root.absolutePath + File.separator) || Files.isSymbolicLink(root.toPath())) return false
        if (Files.isSymbolicLink(file.toPath())) return file.delete()
        if (file.isDirectory && file.listFiles().orEmpty().any { !deleteOwnedTree(it, root) }) return false
        return !file.exists() || file.delete()
    }

    private suspend fun connect(context: Context): MediaController? = withContext(Dispatchers.Main.immediate) {
        withTimeoutOrNull(8_000L) {
            suspendCancellableCoroutine { continuation ->
                val future = MediaController.Builder(context, SessionToken(context, ComponentName(context, PipoPlaybackService::class.java))).buildAsync()
                future.addListener({
                    if (!continuation.isActive) { android.os.Handler(android.os.Looper.getMainLooper()).post { MediaController.releaseFuture(future) }; return@addListener }
                    try { continuation.resume(future.get()) { _, value, _ ->
                        android.os.Handler(android.os.Looper.getMainLooper()).post { value.release() }
                    } } catch (error: Exception) { if (continuation.isActive) continuation.resumeWithException(error) }
                }, MoreExecutors.directExecutor())
                continuation.invokeOnCancellation { android.os.Handler(android.os.Looper.getMainLooper()).post { MediaController.releaseFuture(future) } }
            }
        }
    }

    private val kinds = setOf("studio_mixtape_delivery", "studio_render_audio", "studio_upload_part",
        "studio_delivery_staging", "studio_job_workspace", "studio_job_context", "studio_chat_record", "studio_remote_cache",
        "dj_station_audio", "dj_chat_audio")
    private val audioKinds = setOf("studio_mixtape_delivery", "studio_render_audio", "dj_station_audio", "dj_chat_audio")
}

class AgentRetentionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        AgentStorageLifecycle.maintain(applicationContext)
        Result.success()
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { Result.retry() }
}
