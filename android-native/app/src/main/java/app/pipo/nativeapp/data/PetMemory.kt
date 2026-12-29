package app.pipo.nativeapp.data

import android.content.Context
import app.pipo.nativeapp.data.agent.lifecycle.AgentRetentionPolicy
import app.pipo.nativeapp.data.agent.runtime.AgentContextWindow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 跨 session 宠物记忆 —— 镜像 src/lib/pet-memory.ts。
 *
 * 设计原则（和 React 版完全一致，请别加"喂偏好艺人给 AI"这种逻辑——
 * 那是死亡螺旋开端，TS 顶部注释里专门写了原因）：
 *
 *   ❌ 不喂"偏爱/跳过率高"艺人给 AI：把瞬时心情误读成长期排斥，库丰富度被悄悄削平
 *   ✅ 记累积事实 + 最近原话：陪伴痕迹，不是把 TA 框成某种类型
 *   ✅ 用户自述和明确喜恶由 UserTasteStore 统一管理
 */
class PetMemory(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    /** 后台 IO 调度器 —— SharedPrefs JSON 构建 + 写盘都不能阻塞主线程 */
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    data class Memory(
        val version: Int,
        val utterances: MutableList<Utterance>,
        val conversation: MutableList<ConversationTurn>,
        val musicReferences: MutableList<MusicReference>,
        var firstSeenAt: Long,
        var lastSeenAt: Long,
        var conversationSummary: String,
        var conversationEpoch: Long,
        val voiceSources: MutableMap<String, VoiceSourceWatermark> = linkedMapOf(),
    )

    data class VoiceSourceWatermark(
        val revision: Int,
        val sequence: Long,
        val tsSec: Long,
        val linkedTaskId: String = "",
        val summaryExcerpt: String = "",
    )

    data class Utterance(val tsSec: Long, val text: String)
    data class ConversationTurn(
        val role: String,
        val text: String,
        val tsSec: Long,
        val taskId: String = "",
        /** Same task sequence is shared by its request and reply, so they recover as one pair. */
        val taskSequence: Long = 0L,
        val sourceRevision: Int = 0,
        val linkedTaskId: String = "",
    )
    data class MusicReference(
        val title: String,
        val artist: String = "",
        val reason: String = "",
        val tsSec: Long = 0L,
    )
    data class ConversationContext(
        val summary: String = "",
        val turns: List<ConversationTurn> = emptyList(),
        val musicReferences: List<MusicReference> = emptyList(),
        val conversationEpoch: Long = 0L,
    )

    @Volatile
    private var memo: Memory? = null
    private var savedMemo: Memory? = null

    private fun snapshot(m: Memory): Memory = m.copy(
        utterances = m.utterances.toMutableList(),
        conversation = m.conversation.toMutableList(),
        musicReferences = m.musicReferences.toMutableList(),
        voiceSources = m.voiceSources.toMutableMap(),
    )

    @Synchronized
    private fun load(): Memory {
        memo?.let { return it }
        val raw = prefs.getString(KEY, null)
        val parsed = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (parsed != null && parsed.optInt("version") == VERSION) {
            val utt = mutableListOf<Utterance>()
            val arr = parsed.optJSONArray("utterances")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    utt.add(Utterance(o.optLong("ts"), o.optString("text")))
                }
            }
            val conversation = decodeConversation(parsed)
            memo = Memory(
                version = VERSION,
                utterances = utt,
                conversation = conversation.turns.toMutableList(),
                musicReferences = conversation.musicReferences.toMutableList(),
                firstSeenAt = parsed.optLong("firstSeenAt"),
                lastSeenAt = parsed.optLong("lastSeenAt"),
                conversationSummary = conversation.summary,
                conversationEpoch = conversation.conversationEpoch,
                voiceSources = decodeVoiceSources(parsed, conversation.turns),
            ).also(::trimConversation)
        } else {
            val now = System.currentTimeMillis() / 1000
            memo = Memory(
                version = VERSION,
                utterances = mutableListOf(),
                conversation = mutableListOf(),
                musicReferences = mutableListOf(),
                firstSeenAt = now,
                lastSeenAt = now,
                conversationSummary = "",
                conversationEpoch = 0L,
            )
        }
        savedMemo = snapshot(memo!!)
        return memo!!
    }

    @Synchronized
    private fun save(durable: Boolean = true, archivedConversations: JSONArray? = null) {
        val m = memo ?: return
        try {
            val obj = encodeConversation(m).apply {
                put("version", m.version)
                put("firstSeenAt", m.firstSeenAt)
                put("lastSeenAt", m.lastSeenAt)
            }
            val editor = prefs.edit().putString(KEY, obj.toString())
            archivedConversations?.let {
                if (it.length() == 0) editor.remove(KEY_ARCHIVED_CONVERSATIONS)
                else editor.putString(KEY_ARCHIVED_CONVERSATIONS, it.toString())
            }
            if (durable) check(editor.commit()) { "conversation_persist_failed" } else editor.apply()
        } catch (failure: Exception) {
            // A failed commit must not make a retry look like an already-persisted revision.
            memo = savedMemo?.let(::snapshot)
            throw failure
        }
        savedMemo = snapshot(m)
        _revision.value += 1L
    }

    private fun encodeConversation(m: Memory): JSONObject {
        val arr = JSONArray()
        m.utterances.forEach {
            arr.put(JSONObject().apply { put("ts", it.tsSec); put("text", it.text) })
        }
        val convArr = JSONArray()
        m.conversation.forEach {
            convArr.put(JSONObject().apply {
                put("role", it.role)
                put("text", it.text)
                put("ts", it.tsSec)
                if (it.taskId.isNotBlank()) put("taskId", it.taskId)
                if (it.taskSequence > 0L) put("taskSequence", it.taskSequence)
                if (it.sourceRevision > 0) put("sourceRevision", it.sourceRevision)
                if (it.linkedTaskId.isNotBlank()) put("linkedTaskId", it.linkedTaskId)
            })
        }
        val refArr = JSONArray()
        m.musicReferences.forEach {
            refArr.put(JSONObject().apply {
                put("title", it.title)
                put("artist", it.artist)
                put("reason", it.reason)
                put("ts", it.tsSec)
            })
        }
        val voiceArr = JSONArray()
        m.voiceSources.forEach { (key, source) ->
            voiceArr.put(JSONObject().apply {
                put("key", key)
                put("revision", source.revision)
                put("sequence", source.sequence)
                put("ts", source.tsSec)
                put("linkedTaskId", source.linkedTaskId)
                put("summaryExcerpt", source.summaryExcerpt)
            })
        }
        return JSONObject().apply {
            put("voiceSources", voiceArr)
            put("utterances", arr)
            put("conversation", convArr)
            put("musicReferences", refArr)
            put("conversationSummary", m.conversationSummary)
            put("conversationEpoch", m.conversationEpoch)
        }
    }

    private fun decodeConversation(json: JSONObject, maxTurns: Int = Int.MAX_VALUE): ConversationContext {
        val turns = buildList {
            val items = json.optJSONArray("conversation") ?: return@buildList
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val role = normalizeRole(item.optString("role")) ?: continue
                val text = cleanConversationText(item.optString("text"))
                if (text.isNotBlank()) {
                    add(ConversationTurn(
                        role, text, item.optLong("ts"), item.optString("taskId"), item.optLong("taskSequence"),
                        item.optInt("sourceRevision"), item.optString("linkedTaskId"),
                    ))
                }
            }
        }
        val references = buildList {
            val items = json.optJSONArray("musicReferences") ?: return@buildList
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                cleanMusicReference(
                    title = item.optString("title"),
                    artist = item.optString("artist"),
                    reason = item.optString("reason"),
                    tsSec = item.optLong("ts"),
                )?.let { add(it) }
            }
        }
        return ConversationContext(
            summary = AgentContextWindow.summarize(json.optString("conversationSummary"), emptyList()),
            turns = turns.takeLast(maxTurns),
            musicReferences = references.takeLast(MAX_MUSIC_REFERENCES),
            conversationEpoch = json.optLong("conversationEpoch"),
        )
    }

    private fun voiceSourceKey(role: String, sourceId: String): String = "$role|$sourceId"

    private fun decodeVoiceSources(json: JSONObject, turns: List<ConversationTurn>): MutableMap<String, VoiceSourceWatermark> {
        val sources = linkedMapOf<String, VoiceSourceWatermark>()
        val items = json.optJSONArray("voiceSources") ?: JSONArray()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val key = item.optString("key")
            if (key.isBlank()) continue
            sources[key] = VoiceSourceWatermark(
                item.optInt("revision"), item.optLong("sequence"), item.optLong("ts"),
                item.optString("linkedTaskId"), item.optString("summaryExcerpt"),
            )
        }
        // Existing live rows can be upgraded without losing their identity or ordering.
        turns.filter { it.taskId.startsWith("live:") }.forEach { turn ->
            val key = voiceSourceKey(turn.role, turn.taskId)
            if (key !in sources) sources[key] = VoiceSourceWatermark(
                turn.sourceRevision, turn.taskSequence, turn.tsSec, turn.linkedTaskId,
            )
        }
        return sources
    }

    private fun readArchivedConversations(): List<JSONObject> {
        val items = runCatching { JSONArray(prefs.getString(KEY_ARCHIVED_CONVERSATIONS, "[]")) }.getOrDefault(JSONArray())
        return (0 until items.length()).mapNotNull(items::optJSONObject)
    }

    /** Active and still-referenced conversations outlive the archive retention window. */
    @Synchronized
    fun pruneExpiredArchives(nowMs: Long, protectedEpochs: Set<Long>): Int {
        val currentEpoch = load().conversationEpoch
        val archives = readArchivedConversations()
        var changed = false
        val retained = archives.filter { archive ->
            val archivedAtMs = archive.optLong("archivedAtMs")
            if (archivedAtMs <= 0L) {
                archive.put("archivedAtMs", nowMs)
                changed = true
            }
            val epoch = archive.optLong("conversationEpoch")
            val expired = epoch != currentEpoch && epoch !in protectedEpochs &&
                AgentRetentionPolicy.expired(archivedAtMs, nowMs, AgentRetentionPolicy.terminalRecordAgeMs)
            if (expired) changed = true
            !expired
        }
        if (changed) {
            val editor = prefs.edit()
            if (retained.isEmpty()) editor.remove(KEY_ARCHIVED_CONVERSATIONS)
            else editor.putString(KEY_ARCHIVED_CONVERSATIONS, JSONArray(retained).toString())
            check(editor.commit()) { "conversation_archive_maintenance_persist_failed" }
            _revision.value += 1L
        }
        return archives.size - retained.size
    }

    /**
     * 用户每次说话调一次。fire-and-forget —— JSON 构建 + 写盘都丢到 IO 调度器，
     * 主线程从 onSend 调用时不会被 SharedPrefs 写阻塞（之前在 30 条 utterance 时能 ~50ms）。
     * 自动过滤无意义短句。
     */
    fun recordUtterance(text: String, conversationEpoch: Long? = null) {
        val trimmed = text.trim()
        if (trimmed.length <= 2) return
        if (Regex("^(嗯|哦|好|谢谢|你好|您好|早|晚安|hi|hello|thanks|thx)$", RegexOption.IGNORE_CASE).matches(trimmed)) return

        ioScope.launch {
            recordUtteranceBlocking(trimmed, conversationEpoch)
        }
    }

    @Synchronized
    private fun recordUtteranceBlocking(text: String, conversationEpoch: Long?) {
        val m = load()
        if (conversationEpoch != null && m.conversationEpoch != conversationEpoch) return
        val now = System.currentTimeMillis() / 1000
        m.utterances.add(Utterance(now, text.take(80)))
        val cutoff = now - UTTERANCE_TTL_DAYS * 86400L
        val filtered = m.utterances.filter { it.tsSec >= cutoff }.takeLast(MAX_UTTERANCES)
        m.utterances.clear()
        m.utterances.addAll(filtered)
        m.lastSeenAt = now
        save()
    }

    /** 最后一句有意义的话 + 上次时间标签 */
    fun lastUtterance(): Utterance? = load().utterances.lastOrNull()

    @Synchronized
    fun conversationContext(maxTurns: Int = Int.MAX_VALUE, conversationEpoch: Long? = null): ConversationContext {
        val m = load()
        if (conversationEpoch != null && conversationEpoch != m.conversationEpoch) {
            return readArchivedConversations().lastOrNull { it.optLong("conversationEpoch") == conversationEpoch }
                ?.let { decodeConversation(it, maxTurns) }
                ?: ConversationContext(conversationEpoch = conversationEpoch)
        }
        return ConversationContext(
            summary = m.conversationSummary,
            turns = m.conversation.takeLast(maxTurns),
            musicReferences = m.musicReferences.toList(),
            conversationEpoch = m.conversationEpoch,
        )
    }

    /** Screen hydration remains small even when the agent has a long working history. */
    fun recentConversationContext(): ConversationContext = conversationContext(18)

    fun conversationEpoch(): Long = load().conversationEpoch

    suspend fun recordConversationTurn(
        role: String,
        text: String,
        taskId: String = "",
        taskSequence: Long = 0L,
        conversationEpoch: Long? = null,
    ) {
        withContext(Dispatchers.IO) {
            recordConversationTurnBlocking(role, text, taskId, taskSequence, conversationEpoch)
        }
    }

    @Synchronized
    private fun recordConversationTurnBlocking(
        role: String,
        text: String,
        taskId: String,
        taskSequence: Long,
        conversationEpoch: Long?,
    ) {
        val normalizedRole = normalizeRole(role) ?: return
        val cleaned = cleanConversationText(text)
        if (cleaned.isBlank()) return
        val m = load()
        if (conversationEpoch != null && m.conversationEpoch != conversationEpoch) return
        val normalizedTaskId = taskId.trim()
        if (
            normalizedTaskId.isNotBlank() &&
            m.conversation.any { it.taskId == normalizedTaskId && it.role == normalizedRole }
        ) {
            return
        }
        val now = System.currentTimeMillis() / 1000
        m.conversation.add(
            ConversationTurn(
                role = normalizedRole,
                text = cleaned,
                tsSec = now,
                taskId = normalizedTaskId,
                taskSequence = taskSequence.coerceAtLeast(0L),
            ),
        )
        trimConversation(m)
        m.lastSeenAt = now
        save()
    }

    /** A live transcript is mutable until a newer source revision replaces it. */
    suspend fun upsertVoiceTurn(
        role: String,
        text: String,
        sourceId: String,
        sourceRevision: Int,
        sequence: Long,
        conversationEpoch: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        upsertVoiceTurnBlocking(role, text, sourceId, sourceRevision, sequence, conversationEpoch)
    }

    @Synchronized
    private fun upsertVoiceTurnBlocking(
        role: String,
        text: String,
        sourceId: String,
        sourceRevision: Int,
        sequence: Long,
        conversationEpoch: Long,
    ): Boolean {
        val normalizedRole = normalizeRole(role) ?: return false
        val id = sourceId.trim()
        if (!id.startsWith("live:") || id.length <= 5 || sourceRevision < 0) return false
        val cleaned = cleanConversationText(text)
        if (cleaned.isBlank()) return false
        val m = load()
        if (m.conversationEpoch != conversationEpoch) return false
        val key = voiceSourceKey(normalizedRole, id)
        val previous = m.voiceSources[key]
        val index = m.conversation.indexOfFirst { it.role == normalizedRole && it.taskId == id }
        val oldTurn = m.conversation.getOrNull(index)
        val priorRevision = previous?.revision ?: oldTurn?.sourceRevision
        if (priorRevision != null && sourceRevision <= priorRevision) return false
        val now = System.currentTimeMillis() / 1000
        val source = VoiceSourceWatermark(
            revision = sourceRevision,
            sequence = previous?.sequence ?: oldTurn?.taskSequence ?: sequence.coerceAtLeast(0L),
            tsSec = previous?.tsSec ?: oldTurn?.tsSec ?: now,
            linkedTaskId = previous?.linkedTaskId ?: oldTurn?.linkedTaskId.orEmpty(),
            summaryExcerpt = previous?.summaryExcerpt.orEmpty(),
        )
        val revisedText = if (source.summaryExcerpt.isNotBlank()) {
            // Summaries are extractive: remove only this source's exact old line.
            m.conversationSummary = m.conversationSummary.lineSequence()
                .filter { it != source.summaryExcerpt }
                .joinToString("\n")
            "语音转写更正（来源 $id，修订 $sourceRevision；原摘录已被本次修订取代，以本次为准）：\n$cleaned"
        } else cleaned
        val turn = ConversationTurn(
            normalizedRole, revisedText, source.tsSec, id, source.sequence, sourceRevision, source.linkedTaskId,
        )
        if (index >= 0) m.conversation[index] = turn else m.conversation.add(turn)
        m.voiceSources[key] = source
        trimConversation(m)
        m.lastSeenAt = now
        save(durable = true)
        return true
    }

    suspend fun linkVoiceTurns(sourceIds: Set<String>, taskId: String, conversationEpoch: Long) {
        withContext(Dispatchers.IO) {
            linkVoiceTurnsBlocking(sourceIds, taskId, conversationEpoch)
        }
    }

    @Synchronized
    private fun linkVoiceTurnsBlocking(sourceIds: Set<String>, taskId: String, conversationEpoch: Long) {
        val id = taskId.trim()
        if (id.isBlank() || id.startsWith("live:")) return
        val m = load()
        if (m.conversationEpoch != conversationEpoch) return
        var changed = false
        sourceIds.filter { it.startsWith("live:") }.forEach { sourceId ->
            val key = voiceSourceKey(ROLE_USER, sourceId)
            val source = m.voiceSources[key] ?: return@forEach
            if (source.linkedTaskId != id) {
                m.voiceSources[key] = source.copy(linkedTaskId = id)
                changed = true
            }
            val index = m.conversation.indexOfFirst { it.role == ROLE_USER && it.taskId == sourceId }
            if (index >= 0 && m.conversation[index].linkedTaskId != id) {
                m.conversation[index] = m.conversation[index].copy(linkedTaskId = id)
                changed = true
            }
        }
        if (changed) save(durable = true)
    }

    suspend fun recordMusicReferences(references: List<MusicReference>, conversationEpoch: Long? = null) {
        if (references.isEmpty()) return
        withContext(Dispatchers.IO) {
            recordMusicReferencesBlocking(references, conversationEpoch)
        }
    }

    @Synchronized
    private fun recordMusicReferencesBlocking(references: List<MusicReference>, conversationEpoch: Long?) {
        val cleaned = references.mapNotNull {
            cleanMusicReference(it.title, it.artist, it.reason, it.tsSec)
        }
        if (cleaned.isEmpty()) return
        val m = load()
        if (conversationEpoch != null && m.conversationEpoch != conversationEpoch) return
        val now = System.currentTimeMillis() / 1000
        val byKey = LinkedHashMap<String, MusicReference>()
        for (old in m.musicReferences) {
            val key = musicReferenceKey(old)
            if (key.isNotBlank()) byKey[key] = old
        }
        for (ref in cleaned) {
            val stamped = ref.copy(tsSec = if (ref.tsSec > 0L) ref.tsSec else now)
            val key = musicReferenceKey(stamped)
            if (key.isBlank()) continue
            byKey.remove(key)
            byKey[key] = stamped
        }
        val cutoff = now - MUSIC_REFERENCE_TTL_DAYS * 86400L
        val fresh = byKey.values
            .filter { it.tsSec >= cutoff }
            .takeLast(MAX_MUSIC_REFERENCES)
        m.musicReferences.clear()
        m.musicReferences.addAll(fresh)
        m.lastSeenAt = now
        save()
    }

    fun firstSeenAt(): Long = load().firstSeenAt

    @Synchronized
    fun clear() {
        AgentContextWindow.clearHistoryDigest()
        val now = System.currentTimeMillis() / 1000
        val nextEpoch = load().conversationEpoch + 1L
        memo = Memory(VERSION, mutableListOf(), mutableListOf(), mutableListOf(), now, now, "", nextEpoch)
        save(archivedConversations = JSONArray())
    }

    @Synchronized
    fun startNewConversation(): Long {
        val m = load()
        val archives = readArchivedConversations().toMutableList()
        if (m.conversation.isNotEmpty() || m.musicReferences.isNotEmpty() ||
            m.utterances.isNotEmpty() || m.conversationSummary.isNotBlank()
        ) {
            archives += encodeConversation(m).put("archivedAtMs", System.currentTimeMillis())
        }
        resetActiveConversation(m)
        save(durable = true, archivedConversations = JSONArray(archives))
        return m.conversationEpoch
    }

    /**
     * 只清对话相关记忆（对话流 / 摘要 / 最近原话 / 可执行音乐指代），**保留** userFacts
     * （ABOUT YOU 是用户显式编辑的画像，不该被「清空对话」误删）和 firstSeenAt（相识时间）。
     * 供设置页「清空 AI 对话记忆」调用，与 PetChatStore.clear() 一起把界面与底层都归零。
     */
    @Synchronized
    fun clearConversation(): Long {
        val m = load()
        resetActiveConversation(m)
        save(durable = true, archivedConversations = JSONArray())
        return m.conversationEpoch
    }

    private fun resetActiveConversation(m: Memory) {
        AgentContextWindow.clearHistoryDigest()
        m.conversation.clear()
        m.voiceSources.clear()
        m.musicReferences.clear()
        m.utterances.clear()
        m.conversationSummary = ""
        m.conversationEpoch += 1L
        m.lastSeenAt = System.currentTimeMillis() / 1000
    }

    /**
     * AI prompt 用的一行 digest。
     * 镜像 React getMemoryDigest：陪伴痕迹（总播放数 + 上次说过的话）+ 用户自述
     * 故意**不**包含 loveArtists / skipHotArtists —— 见 React 顶部注释
     */
    fun digest(behaviorTotalEvents: Int, tasteSummary: String? = null): String {
        val m = load()
        val parts = mutableListOf<String>()
        if (behaviorTotalEvents > 0) parts.add("听过 $behaviorTotalEvents 首")
        m.utterances.lastOrNull()?.let { last ->
            val ageMin = ((System.currentTimeMillis() / 1000 - last.tsSec) / 60).toInt()
            val ageLabel = when {
                ageMin < 5 -> "刚刚"
                ageMin < 60 -> "$ageMin 分钟前"
                ageMin < 24 * 60 -> "${ageMin / 60} 小时前"
                else -> "${ageMin / (60 * 24)} 天前"
            }
            parts.add("上次说\"${last.text.take(30)}\"($ageLabel)")
        }
        PipoGraph.userTaste.userFacts.value.trim().takeIf { it.isNotEmpty() }?.let { parts.add("自述:$it") }
        if (!tasteSummary.isNullOrBlank()) parts.add(tasteSummary.trim())
        return parts.joinToString(" · ")
    }

    private fun trimConversation(m: Memory) {
        val costs = m.conversation.map { AgentContextWindow.textCost(JSONObject.quote(it.text)) + 96 }
        var total = costs.sumOf(Int::toLong)
        if (total < AgentContextWindow.HISTORY_COMPACT_AT) return
        var moveCount = 0
        while (total > AgentContextWindow.HISTORY_COMPACT_TO && moveCount < costs.size) {
            total -= costs[moveCount++]
        }
        // Keep an adjacent persisted request and reply together when advancing the summary.
        while (moveCount in 1 until m.conversation.size &&
            m.conversation[moveCount].taskId.isNotBlank() &&
            m.conversation[moveCount].taskId == m.conversation[moveCount - 1].taskId
        ) moveCount++
        val moved = m.conversation.take(moveCount)
        moved.filter { it.taskId.startsWith("live:") }.forEach { turn ->
            val key = voiceSourceKey(turn.role, turn.taskId)
            val source = m.voiceSources[key] ?: VoiceSourceWatermark(
                turn.sourceRevision, turn.taskSequence, turn.tsSec, turn.linkedTaskId,
            )
            m.voiceSources[key] = source.copy(
                summaryExcerpt = AgentContextWindow.summarize("", listOf(turn)),
            )
        }
        m.conversationSummary = AgentContextWindow.summarize(m.conversationSummary, moved)
        m.conversation.subList(0, moveCount).clear()
    }

    private fun cleanConversationText(text: String): String =
        text.trim().take(AgentContextWindow.MAX_TOKENS)

    private fun cleanMusicReference(
        title: String,
        artist: String,
        reason: String,
        tsSec: Long,
    ): MusicReference? {
        fun cleanField(value: String) = value.trim().replace(Regex("\\s+"), " ").take(80)
        val t = cleanField(title)
        if (t.isBlank() || t == "null") return null
        val a = cleanField(artist).takeUnless { it == "null" }.orEmpty()
        val r = cleanField(reason).takeUnless { it == "null" }.orEmpty()
        return MusicReference(title = t, artist = a, reason = r, tsSec = tsSec)
    }

    private fun musicReferenceKey(ref: MusicReference): String =
        (ref.title + "|" + ref.artist).lowercase()
            .replace(Regex("[\\s'\"`·・\\-－—_,，。.、!?！？()（）\\[\\]【】《》<>&/]+"), "")

    private fun normalizeRole(role: String): String? =
        when (role.trim().lowercase()) {
            ROLE_USER -> ROLE_USER
            ROLE_ASSISTANT -> ROLE_ASSISTANT
            else -> null
        }

    companion object {
        internal fun legacyUserFacts(context: Context): String {
            val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY, null) ?: return ""
            return runCatching { JSONObject(raw).optString("userFacts") }.getOrDefault("")
        }

        const val ROLE_USER = "user"
        const val ROLE_ASSISTANT = "assistant"
        private const val PREFS_NAME = "claudio_pet_memory"
        private const val KEY = "v1"
        private const val KEY_ARCHIVED_CONVERSATIONS = "archived_conversations"
        private const val VERSION = 1
        private const val MAX_UTTERANCES = 30
        private const val UTTERANCE_TTL_DAYS = 30
        private const val MAX_MUSIC_REFERENCES = 16
        private const val MUSIC_REFERENCE_TTL_DAYS = 7
    }
}
