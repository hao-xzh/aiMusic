package app.pipo.nativeapp

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object DiagnosticsLogStore {
    private const val DIR_NAME = "diagnostics"
    private const val CURRENT_FILE = "diagnostics-current.ndjson"
    private const val SHARE_DIR_NAME = "diagnostics-share"
    private const val MAX_FILE_BYTES = 1_200_000L
    private const val MAX_ARCHIVE_FILES = 6
    private const val DEFAULT_SNAPSHOT_BYTES = 420_000
    /** 导出里每个历史块的最低预算（平分剩余时也不低于这个数）。 */
    private const val MIN_FILE_BUDGET = 48_000
    /** 接缝关键事件节：从每个块（含当前块）尾部这么多字节里筛。 */
    private const val SEAM_SCAN_TAIL_BYTES = 220_000
    private const val SEAM_SECTION_MAX_BYTES = 60_000
    private const val SEAM_LINE_MAX_CHARS = 400
    private val SEAM_EVENTS_ANY_AREA = setOf(
        "queue_commit",
        "transition_prepare_report",
        "transition_summary",
        "stale_transition_cancel",
        "player_error",
        "chat_mix_take", "chat_mix_publish", "chat_mix_take_selected", "dj_chat_mix_render", "mixtape_goal_result",
    )
    private val SEAM_FIXED_KEYS = setOf("ts", "area", "event")
    /** 先输出这些决定接缝走向的键，再按字母序输出其余字段；长文本放最后，整行截到 SEAM_LINE_MAX_CHARS 时先丢它们。 */
    private val SEAM_PRIORITY_KEYS = listOf(
        "pairKey", "style", "renderId", "takeId", "sourceTakeId", "bridgeApplied", "bridgeGenerated",
        "generatedBridgeNoteCount", "reason", "mode", "spliceMode", "success", "outcome", "move", "wow",
        "currentTitle", "nextTitle", "titles",
        "renderReady", "renderCandidate", "spliceStyle", "checkPassed", "frozen",
        "targetTransitionMode", "transitionModeSource", "committedTransitionRisk", "mixPolicy", "mixReason",
        "phase", "mainState", "leadMs", "cutSourceMs", "entrySourceMs", "durationMs", "queueVersion",
        "operation", "accepted", "reordered", "risk", "failureReason", "completedReason", "code", "errorType",
        "handoffDriftMs", "handoffGapMs", "resumeDriftMs", "signedDriftMs", "attempt", "actualOverlapMs", "auxReadyDelayMs",
        "featuresReadyCount", "resolvedCount",
    )
    private val SEAM_TRAILING_KEYS = listOf("reasons", "message", "cause", "stack")
    private val MUTED_AREAS = setOf("lyrics_speed", "amll_lyric")
    private val PRIVATE_TEXT_KEYS = setOf(
        "text", "input", "output", "reply", "detail", "details", "body", "summary", "message",
        "error", "stack", "cause", "headers", "args", "arguments", "resultpointer", "raw", "playlistname",
    )
    private val ENDPOINT_IN_TEXT = Regex(
        """(?i)\b(?:[a-z][a-z\d+.-]*(?::(?://|\\/\\/)|%3a%2f%2f)|www\.)[^\s"'<>]+|(?<![:/])//[^\s"'<>]+""",
    )
    private val CREDENTIAL_IN_TEXT = Regex(
        """(?i)\b(?:(?:authorization|(?:set-)?cookie)\s*:\s*[^\r\n]+|(?:bearer|basic)\s+\S+|(?:[a-z0-9_-]*token|api[_-]?key|cookie|authorization|password|signature|secret)\s*["']?\s*[:=]\s*(?:"[^"]*"|'[^']*'|(?:bearer|basic)\s+\S+|[^\s,;&]+))""",
    )
    private val CRASH_CLASS = Regex("[A-Za-z_$][A-Za-z0-9_$.]{0,180}")
    private val CRASH_FRAME = Regex(
        """at [A-Za-z0-9_.$/@<>-]+\((?:[A-Za-z0-9_.$-]+(?::\d+)?|Unknown Source|Native Method)\)""",
    )
    private val lock = Any()

    // 日志写盘挪到单线程后台 —— 之前 record() 在调用线程同步 appendText + mkdirs + 文件大小
    // 检查;而 record 大量从 Player.Listener 等主线程回调触发,切歌 / 暂停时会出现主线程磁盘
    // IO 卡顿甚至 ANR 隐患。单线程 executor 保持 FIFO,落盘顺序与提交顺序一致(等价旧的锁到达序)。
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pipo-diagnostics").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    @Volatile
    private var appContext: Context? = null

    fun install(context: Context) {
        val app = context.applicationContext
        appContext = app
        // 归档 + start 事件都走后台队列;FIFO 保证上次会话归档先于本次 start 落盘,且不阻塞冷启动主线程。
        ioExecutor.execute {
            runCatching {
                synchronized(lock) { archiveCurrentLogOnStartup(app) }
            }
        }
        runCatching {
            record(
                area = "app",
                event = "start",
                fields = mapOf(
                    "version" to appVersion(context),
                    "sdk" to Build.VERSION.SDK_INT,
                    "device" to deviceName(),
                ),
            )
        }
    }

    fun record(area: String, event: String, fields: Map<String, Any?> = emptyMap()) {
        if (area in MUTED_AREAS) return
        val context = appContext ?: return
        // 时间戳在调用时刻取(保证事件按发生时间排序,即便落盘稍晚);fields 在调用线程快照一份,
        // 之后的 JSON 组装 + 写盘全部在后台单线程做,调用方零磁盘 IO。
        val ts = timestamp()
        val snapshot = if (fields.isEmpty()) emptyMap() else HashMap(fields)
        runCatching {
            ioExecutor.execute {
                runCatching {
                    synchronized(lock) {
                        val dir = diagnosticsDir(context).apply { mkdirs() }
                        rotateIfNeeded(dir)
                        val json = JSONObject()
                            .put("ts", ts)
                            .put("area", area.take(40))
                            .put("event", event.take(80))
                        for ((key, value) in snapshot) {
                            if (key !in SEAM_FIXED_KEYS) json.put(key.take(48), sanitizeValue(area, event, key, value))
                        }
                        currentFile(dir).appendText(json.toString() + "\n")
                    }
                }
            }
        }
    }

    /** 等待后台队列里已提交的写入落盘 —— 分享 / 导出诊断前调用,保证快照包含最新事件。 */
    private fun flushPending() {
        val latch = CountDownLatch(1)
        val submitted = runCatching { ioExecutor.execute { latch.countDown() } }.isSuccess
        if (!submitted) return
        runCatching { latch.await(2, TimeUnit.SECONDS) }
    }

    fun snapshotText(context: Context, maxBytes: Int = DEFAULT_SNAPSHOT_BYTES): String {
        val app = context.applicationContext
        flushPending()
        return synchronized(lock) {
            val dir = diagnosticsDir(app).apply { mkdirs() }
            rotateIfNeeded(dir)
            val files = dir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".ndjson") }
                ?.sortedBy { it.lastModified() }
                .orEmpty()
            val seamSection = seamSectionText(files)
            // 预算分配（2026-10-29）：当前块是正在写的会话、最重要，至少拿总预算的一半；接缝节的占用和当前块
            // 用不满的部分一起从历史块里扣，历史块平分剩余、每块不低于 MIN_FILE_BUDGET。之前按块数平分，
            // 7 块时当前块只剩 117 KB（约 4 分钟），刚发生的接缝全被裁掉。
            val current = files.firstOrNull { it.name == CURRENT_FILE }
            val archives = files.filter { it.name != CURRENT_FILE }
            val currentBudget = maxBytes / 2
            val currentUsed = current?.let { minOf(it.length(), currentBudget.toLong()).toInt() } ?: 0
            val seamBytes = seamSection.toByteArray(Charsets.UTF_8).size
            val archiveBudget = ((maxBytes - seamBytes - currentUsed) / archives.size.coerceAtLeast(1))
                .coerceAtLeast(MIN_FILE_BUDGET)
            buildString {
                appendLine("Pipo diagnostic log")
                appendLine("generated=${timestamp()}")
                appendLine("app=${appVersion(app)}")
                appendLine("build=${BuildConfig.BUILD_TIME}")
                appendLine("device=${deviceName()}")
                appendLine("sdk=${Build.VERSION.SDK_INT}")
                appendLine()
                appendCrashSection(app)
                append(seamSection)
                appendLine("---- recent events ----")
                files.forEach { file ->
                    appendLine("## ${file.name}")
                    val budget = if (file.name == CURRENT_FILE) currentBudget else archiveBudget
                    for (line in tailText(file, budget).lineSequence()) {
                        exportEvent(line)?.let { appendLine(it.toString()) }
                    }
                }
            }
        }
    }

    fun createShareFile(context: Context): File {
        val app = context.applicationContext
        val dir = File(app.cacheDir, SHARE_DIR_NAME).apply {
            deleteRecursively()
            mkdirs()
        }
        return File(dir, "pipo-diagnostics-${fileTimestamp()}.txt").apply {
            writeText(snapshotText(app, maxBytes = 820_000))
        }
    }

    private fun archiveCurrentLogOnStartup(context: Context) {
        val dir = diagnosticsDir(context)
        val file = currentFile(dir)
        if (file.isFile && file.length() > 0L) {
            val archive = File(dir, "diagnostics-${fileTimestamp()}.ndjson")
            file.renameTo(archive)
        }
        trimArchives(dir)
    }

    private fun StringBuilder.appendCrashSection(context: Context) {
        val crash = CrashLogStore.latest(context)
        appendLine("---- latest crash ----")
        if (crash == null) {
            appendLine("none")
            appendLine()
            return
        }
        appendLine("time=${crash.time}")
        appendLine("thread=${if (crash.threadName == "main") "main" else "background"}")
        appendLine("type=${crashType(crash.summary) ?: "Throwable"}")
        val crashFile = File(crash.path)
        if (crashFile.isFile) {
            appendLine()
            for (raw in tailText(crashFile, maxBytes = 64_000).lineSequence()) {
                val line = raw.trim()
                when {
                    CRASH_FRAME.matches(line) -> appendLine("  $line")
                    line.startsWith("Caused by: ") ->
                        crashType(line.removePrefix("Caused by: "))?.let { appendLine("Caused by: $it") }
                    line.startsWith("Suppressed: ") ->
                        crashType(line.removePrefix("Suppressed: "))?.let { appendLine("Suppressed: $it") }
                }
            }
        }
        appendLine()
    }

    private class SeamEvent(val ts: String, val pairKey: String?, val text: String)

    private fun seamSectionText(files: List<File>): String {
        val events = recentSeamEvents(files)
        val seams = events.mapNotNullTo(HashSet()) { it.pairKey }.size
        return buildString {
            appendLine(
                "---- seam key events (recent ${events.size} lines, $seams seams; newest last, " +
                    "<=$SEAM_LINE_MAX_CHARS chars/line, <=${SEAM_SECTION_MAX_BYTES / 1000} KB) ----",
            )
            if (events.isEmpty()) appendLine("none") else events.forEach { appendLine(it.text) }
            appendLine()
        }
    }

    /**
     * 接缝诊断的关键事件（2026-10-29 按代码里实际事件名核对）：拼接渲染 / 提交 / 退休（`st_*`）、实时兜底全过程
     * （`realtime_crossfade_*`）、规划结果（`smart_transition_*`）、取消与降级、DJ 接缝反馈、播放器错误，以及原有的
     * 队列提交 / 过渡报告。`arm_diag`、`features_ready`、`structure_ready` 这类周期性或准备态事件不算。
     */
    private fun isSeamKeyEvent(area: String, event: String): Boolean {
        if (event in SEAM_EVENTS_ANY_AREA) return true
        return when (area) {
            "automix" -> event.startsWith("st_") ||
                event.startsWith("realtime_crossfade_") ||
                event.startsWith("smart_transition_") ||
                event == "cancel" ||
                event == "committed_transition_downgraded"
            "dj" -> event == "dj_seam_outcome"
            else -> false
        }
    }

    private fun recentSeamEvents(files: List<File>): List<SeamEvent> {
        val all = ArrayList<SeamEvent>()
        for (file in files) {
            for (raw in tailText(file, SEAM_SCAN_TAIL_BYTES).lineSequence()) {
                val line = raw.trim()
                if (!line.startsWith("{")) continue
                // 先用字符串粗筛 area/event，命中的行才解析 JSON（每块尾部 220 KB，逐行 JSONObject 太慢）。
                val area = quotedField(line, "area") ?: continue
                val event = quotedField(line, "event") ?: continue
                if (!isSeamKeyEvent(area, event)) continue
                val json = exportEvent(line) ?: continue
                all.add(
                    SeamEvent(
                        ts = json.optString("ts"),
                        pairKey = json.optCompact("pairKey"),
                        text = formatSeamLine(json).take(SEAM_LINE_MAX_CHARS),
                    ),
                )
            }
        }
        // ts 是固定格式 yyyy-MM-dd HH:mm:ss.SSS，按字符串排序即按时间排序；同一毫秒保持文件内顺序。
        all.sortBy { it.ts }
        // 从最新往回收，直到超出体积上限；输出仍按时间正序。
        var bytes = 0
        val kept = ArrayList<SeamEvent>()
        for (event in all.asReversed()) {
            val size = event.text.toByteArray(Charsets.UTF_8).size + 1
            if (bytes + size > SEAM_SECTION_MAX_BYTES) break
            kept.add(event)
            bytes += size
        }
        return kept.asReversed()
    }

    private fun formatSeamLine(json: JSONObject): String {
        val rest = json.keys().asSequence()
            .filter { it !in SEAM_FIXED_KEYS && it !in SEAM_PRIORITY_KEYS && it !in SEAM_TRAILING_KEYS }
            .sorted()
            .toList()
        val fields = (SEAM_PRIORITY_KEYS + rest + SEAM_TRAILING_KEYS).mapNotNull { key ->
            json.optCompact(key)?.let { "$key=$it" }
        }.joinToString(" ")
        return listOf(
            json.optCompact("ts").orEmpty(),
            "${json.optCompact("area").orEmpty()}/${json.optCompact("event").orEmpty()}",
            fields,
        ).filter { it.isNotBlank() }.joinToString(" ")
    }

    /** 从一行 ndjson 里取字符串字段的值；area/event 由 record() 写入，都是不含引号的短标识符。 */
    private fun quotedField(line: String, key: String): String? {
        val marker = "\"$key\":\""
        val start = line.indexOf(marker).takeIf { it >= 0 }?.plus(marker.length) ?: return null
        val end = line.indexOf('"', start).takeIf { it >= 0 } ?: return null
        return line.substring(start, end)
    }

    private fun JSONObject.optCompact(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).takeIf { it.isNotBlank() }?.take(120)
    }

    private fun rotateIfNeeded(dir: File) {
        val file = currentFile(dir)
        if (!file.exists() || file.length() <= MAX_FILE_BYTES) {
            trimArchives(dir)
            return
        }
        val archive = File(dir, "diagnostics-${fileTimestamp()}.ndjson")
        file.renameTo(archive)
        trimArchives(dir)
    }

    private fun trimArchives(dir: File) {
        val archives = dir.listFiles()
            ?.filter { it.isFile && it.name != CURRENT_FILE && it.name.startsWith("diagnostics-") && it.name.endsWith(".ndjson") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        archives.drop(MAX_ARCHIVE_FILES).forEach { it.delete() }
    }

    private fun exportEvent(line: String): JSONObject? {
        if (!line.trimStart().startsWith("{")) return null
        val event = runCatching { JSONObject(line) }.getOrNull() ?: return null
        val area = event.optString("area")
        val name = event.optString("event")
        for (key in event.keys().asSequence().filter { it !in SEAM_FIXED_KEYS }.toList()) {
            event.put(key, sanitizeValue(area, name, key, event.opt(key)))
        }
        return event
    }

    private fun crashType(raw: String): String? =
        raw.substringBefore(':').trim().takeIf(CRASH_CLASS::matches)

    private fun sanitizeValue(area: String, event: String, key: String, value: Any?): Any {
        if (value == null || value === JSONObject.NULL) return JSONObject.NULL
        val normalized = key.lowercase(Locale.US).filter(Char::isLetterOrDigit)
        if (value is Number && (normalized.endsWith("count") || normalized.endsWith("tokens"))) return value
        if (isSensitiveKey(normalized) || isPrivateTextKey(area, event, normalized)) return "[redacted]"
        if (normalized.contains("url") || normalized.contains("endpoint") || normalized.endsWith("uri")) return "[redacted-url]"
        return when (value) {
            is Number, is Boolean -> value
            else -> sanitizeText(value.toString())
        }
    }

    private fun isSensitiveKey(key: String): Boolean =
        key == "key" ||
            key.contains("token") ||
            key.contains("cookie") ||
            key.contains("authorization") ||
            key.contains("password") ||
            key.contains("signature") ||
            key.contains("secret") ||
            key.contains("apikey") ||
            key.contains("musickey")

    private fun isPrivateTextKey(area: String, event: String, key: String): Boolean =
        key in PRIVATE_TEXT_KEYS ||
            key.contains("userfacts") ||
            key.contains("query") ||
            key.contains("prompt") ||
            key.contains("transcript") ||
            key.contains("utterance") ||
            key.endsWith("message") ||
            key.endsWith("text") ||
            (key == "name" && area == "library" && event.startsWith("playlist_create")) ||
            (key == "reason" && event == "cross_provider_lookup_failed") ||
            (area.startsWith("ai_") && (key.contains("title") || key.contains("artist") || key.endsWith("preview")))

    private fun sanitizeText(raw: String): String =
        CREDENTIAL_IN_TEXT.replace(ENDPOINT_IN_TEXT.replace(raw, "[redacted-url]"), "[redacted]").take(280)

    private fun tailText(file: File, maxBytes: Int): String {
        if (!file.exists()) return ""
        val bytes = file.readBytes()
        val start = (bytes.size - maxBytes).coerceAtLeast(0)
        val text = bytes.copyOfRange(start, bytes.size).toString(Charsets.UTF_8)
        return if (start > 0) "... trimmed $start bytes from ${file.name}, kept last ${bytes.size - start} bytes ...\n$text" else text
    }

    private fun currentFile(dir: File): File = File(dir, CURRENT_FILE)

    private fun diagnosticsDir(context: Context): File = File(context.filesDir, DIR_NAME)

    private fun appVersion(context: Context): String {
        return runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode.toString()
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toString()
            }
            "${info.versionName ?: "unknown"} ($versionCode)"
        }.getOrDefault("unknown")
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())

    private fun fileTimestamp(): String =
        SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())

    private fun deviceName(): String = "${Build.MANUFACTURER} ${Build.MODEL}"
}
