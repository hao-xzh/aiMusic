package app.pipo.nativeapp.data.agent.execute

import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.MusicPlaylist
import app.pipo.nativeapp.data.MusicProvider
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.MusicSourceRef
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.agent.domain.ActionExecutionResult
import app.pipo.nativeapp.data.agent.domain.TrackRequirement
import app.pipo.nativeapp.data.agent.normalize.CommandTextSignals
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * 把 AI 从用户原话中提取出的具名歌曲，安全地导入一个真实歌单（网易云或 QQ 音乐）。
 *
 * 关键约束：
 * - 先把所有歌解析成功，再创建歌单，避免留下正常路径下的半成品；
 * - 歌曲只在目标平台内解析，歌单里只放该平台自己的曲目；
 * - 同名歌手歧义时不猜，要求用户补歌手；
 * - 只按歌名（歌手可选）批量添加，不承诺或改写歌曲顺序；
 * - 同名歌单只有内容完全一致才视为已完成；内容不同绝不推断为半成品或自动改写。
 */
class PlaylistImportService {
    private val searchSemaphore = Semaphore(SEARCH_CONCURRENCY)

    /** [platform] is the provider the user named; null picks NetEase, then any other signed-in provider. */
    suspend fun create(
        actionId: String,
        playlistName: String,
        requestedTracks: List<TrackRequirement>,
        platform: String? = null,
    ): ActionExecutionResult {
        val cleanName = playlistName.trim()
        val requests = requestedTracks
            .map { it.copy(title = it.title.trim(), artist = it.artist?.trim()?.takeIf(String::isNotBlank)) }
            .filter { it.title.isNotBlank() }

        validationFailure(actionId, cleanName, requests)?.let { return it }

        val provider = targetProvider(platform)
            ?: return failure(actionId, cleanName, "请先登录${platform?.let(MusicProviders::label) ?: "网易云或 QQ 音乐"}账号，再让我创建歌单。")
        val label = MusicProviders.label(provider.id)
        val accountId = try {
            provider.refreshAccount()
            provider.connection.value.account?.id
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            recordFailure("account_check_failed", cleanName, error)
            provider.connection.value.account?.id
        } ?: return failure(actionId, cleanName, "请先登录${label}账号，再让我创建歌单。")

        val resolutions = coroutineScope {
            requests.map { target -> async { resolveTrack(provider, target) } }.map { it.await() }
        }
        val unresolved = resolutions.filterNot { it is TrackResolution.Match }
        if (unresolved.isNotEmpty()) {
            val details = unresolved.take(6).joinToString("；") { resolutionMessage(it) }
            val suffix = if (unresolved.size > 6) "；另有 ${unresolved.size - 6} 首未匹配" else ""
            DiagnosticsLogStore.record(
                area = "ai_agent",
                event = "playlist_import_resolution_blocked",
                fields = mapOf(
                    "playlistName" to cleanName,
                    "provider" to provider.id,
                    "requestedCount" to requests.size,
                    "unresolvedCount" to unresolved.size,
                ),
            )
            return failure(
                actionId,
                cleanName,
                "还不能在${label}创建「$cleanName」：$details$suffix。请补充准确歌手或歌名后再试。",
            )
        }

        val resolvedTracks = resolutions.map { (it as TrackResolution.Match).track }
        val sources = resolvedTracks.mapNotNull { it.musicSource?.takeIf { source -> source.providerId == provider.id } }
        if (sources.size != resolvedTracks.size) {
            return failure(actionId, cleanName, "有歌曲缺少${label}曲目 ID，歌单没有创建。")
        }
        val duplicateResolved = resolvedTracks
            .zip(sources)
            .groupBy { it.second.key }
            .values
            .firstOrNull { it.size > 1 }
            ?.firstOrNull()
            ?.first
        if (duplicateResolved != null) {
            return failure(
                actionId,
                cleanName,
                "清单中的不同写法匹配到了同一首「${duplicateResolved.title}」；${label}歌单不能重复放入同一曲目，请先确认清单。",
            )
        }

        val existing = try {
            provider.playlists()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            recordFailure("playlist_list_failed", cleanName, error)
            return failure(actionId, cleanName, "暂时读不到${label}歌单列表，为避免重复创建，歌单没有创建。")
        }.firstOrNull { playlist ->
            playlist.canEdit && !playlist.isFavorites && playlist.ownerId == accountId &&
                playlist.name.trim().equals(cleanName, ignoreCase = true)
        }
        if (existing != null) {
            return inspectExisting(actionId, provider, existing, cleanName, resolvedTracks, sources)
        }

        val playlist = try {
            provider.createPlaylist(cleanName)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            recordFailure("create_failed", cleanName, error)
            return failure(actionId, cleanName, "在${label}创建「$cleanName」失败，请确认登录状态后重试。")
        }
        return populatePlaylist(
            actionId = actionId,
            provider = provider,
            playlist = playlist,
            playlistName = cleanName,
            resolvedTracks = resolvedTracks,
            sources = sources,
        )
    }

    private fun targetProvider(platform: String?): MusicProvider? {
        val writable = PipoGraph.music.providers.filter {
            it.capabilities.playlistCreate && it.capabilities.playlistWrite && it.connection.value.account != null
        }
        return if (platform != null) writable.firstOrNull { it.id == platform }
        else writable.firstOrNull { it.id == MusicProviders.NETEASE } ?: writable.firstOrNull()
    }

    private fun validationFailure(
        actionId: String,
        playlistName: String,
        requests: List<TrackRequirement>,
    ): ActionExecutionResult? {
        if (playlistName.isBlank()) return failure(actionId, playlistName, "歌单名称不能为空。")
        if (requests.isEmpty()) return failure(actionId, playlistName, "请至少给我一首明确的歌名。")
        if (requests.size > MAX_TRACKS) {
            return failure(actionId, playlistName, "一次最多导入 $MAX_TRACKS 首歌，请分成两个歌单或缩短清单。")
        }
        val duplicate = requests
            .groupBy { requestKey(it) }
            .entries
            .firstOrNull { it.key.isNotBlank() && it.value.size > 1 }
            ?.value
            ?.firstOrNull()
        if (duplicate != null) {
            return failure(
                actionId,
                playlistName,
                "清单里重复出现了「${trackRequestLabel(duplicate)}」；歌单不能按重复项保留两次，请先确认清单。",
            )
        }
        return null
    }

    private suspend fun resolveTrack(provider: MusicProvider, target: TrackRequirement): TrackResolution = searchSemaphore.withPermit {
        val primaryQuery = listOf(target.title, target.artist.orEmpty())
            .filter(String::isNotBlank)
            .joinToString(" ")
        val primary = search(provider, primaryQuery)
        val candidates = if (hasUsableTitleCandidate(primary, target)) {
            primary
        } else if (!target.artist.isNullOrBlank()) {
            (primary + search(provider, target.title)).distinctBy(::trackIdentity)
        } else {
            primary
        }
        selectCandidate(target, candidates)
    }

    private suspend fun search(provider: MusicProvider, query: String): List<NativeTrack> {
        if (query.isBlank()) return emptyList()
        return try {
            provider.search(query, SEARCH_LIMIT, 0).items
                .filter { it.musicSource?.providerId == provider.id && it.title.isNotBlank() }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            DiagnosticsLogStore.record(
                area = "ai_agent",
                event = "playlist_import_search_failed",
                fields = mapOf("provider" to provider.id, "query" to query.take(100), "errorType" to error::class.java.simpleName),
            )
            emptyList()
        }
    }

    private fun selectCandidate(target: TrackRequirement, candidates: List<NativeTrack>): TrackResolution {
        val wantedTitle = CommandTextSignals.normalizeForMatch(target.title)
        val exactTitle = candidates.filter {
            CommandTextSignals.normalizeForMatch(it.title) == wantedTitle
        }
        val artistFiltered = target.artist?.let { artist ->
            exactTitle.filter { artistMatches(it.artist, artist) }
        } ?: exactTitle
        if (artistFiltered.isEmpty()) return TrackResolution.Missing(target)

        if (target.artist.isNullOrBlank()) {
            val distinctArtists = artistFiltered
                .map { it.artist.trim() }
                .filter(String::isNotBlank)
                .distinctBy(CommandTextSignals::normalizeForMatch)
            if (distinctArtists.size > 1) {
                return TrackResolution.Ambiguous(target, distinctArtists.take(3))
            }
        }
        return TrackResolution.Match(
            target = target,
            track = artistFiltered.minByOrNull(::variantWeight) ?: return TrackResolution.Missing(target),
        )
    }

    private fun hasUsableTitleCandidate(candidates: List<NativeTrack>, target: TrackRequirement): Boolean {
        val wantedTitle = CommandTextSignals.normalizeForMatch(target.title)
        return candidates.any { track ->
            CommandTextSignals.normalizeForMatch(track.title) == wantedTitle &&
                (target.artist.isNullOrBlank() || artistMatches(track.artist, target.artist))
        }
    }

    private suspend fun inspectExisting(
        actionId: String,
        provider: MusicProvider,
        playlist: MusicPlaylist,
        playlistName: String,
        resolvedTracks: List<NativeTrack>,
        sources: List<MusicSourceRef>,
    ): ActionExecutionResult {
        val existingKeys = try {
            readAllSourceKeys(provider, playlist)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            recordFailure("existing_playlist_load_failed", playlistName, error)
            return failure(actionId, playlistName, "已存在同名歌单「$playlistName」，但暂时无法核对内容；没有重复创建。")
        }
        if (existingKeys == sources.map(MusicSourceRef::key).toSet()) {
            return success(
                actionId,
                playlistName,
                resolvedTracks,
                "「$playlistName」已经存在，${sources.size} 首指定歌曲都已添加，没有重复创建。",
            )
        }
        return failure(
            actionId,
            playlistName,
            "已存在同名歌单「$playlistName」，而且内容不同；为避免覆盖你的歌单，我没有修改或重复创建。请换一个歌单名。",
        )
    }

    private suspend fun populatePlaylist(
        actionId: String,
        provider: MusicProvider,
        playlist: MusicPlaylist,
        playlistName: String,
        resolvedTracks: List<NativeTrack>,
        sources: List<MusicSourceRef>,
    ): ActionExecutionResult {
        val label = MusicProviders.label(provider.id)
        val requestedKeys = sources.map(MusicSourceRef::key).toSet()
        try {
            provider.modifyPlaylist(playlist, sources, add = true)

            var remoteKeys = readSourceKeysOrEmpty(provider, playlist)
            if (remoteKeys != requestedKeys) {
                val missing = sources.filterNot { it.key in remoteKeys }
                // A fresh read can lag the write; re-adding an already present song is harmless.
                delay(VERIFY_RETRY_DELAY_MS)
                if (missing.isNotEmpty() && readSourceKeysOrEmpty(provider, playlist) != requestedKeys) {
                    provider.modifyPlaylist(playlist, missing, add = true)
                    delay(VERIFY_RETRY_DELAY_MS)
                }
                remoteKeys = readSourceKeysOrEmpty(provider, playlist)
            }
            if (remoteKeys != requestedKeys) {
                DiagnosticsLogStore.record(
                    area = "ai_agent",
                    event = "playlist_import_verify_failed",
                    fields = mapOf(
                        "provider" to provider.id,
                        "playlistId" to playlist.remoteId,
                        "playlistName" to playlistName,
                        "expectedCount" to requestedKeys.size,
                        "actualCount" to remoteKeys.size,
                    ),
                )
                return failure(
                    actionId,
                    playlistName,
                    "「$playlistName」已经在${label}建立，但服务器回读到的指定歌曲还不完整（${remoteKeys.intersect(requestedKeys).size}/${requestedKeys.size}）。为避免误改同名歌单，我不会自动续写；请删除这份不完整歌单，或换个名称后重试。",
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            recordFailure("populate_failed", playlistName, error, playlist.remoteId)
            return failure(
                actionId,
                playlistName,
                "「$playlistName」已经在${label}建立，但导入歌曲时失败了。为避免误改同名歌单，我不会自动续写；请删除这份不完整歌单，或换个名称后重试。",
            )
        }

        PipoGraph.music.library.markCatalogStale()
        DiagnosticsLogStore.record(
            area = "ai_agent",
            event = "playlist_import_succeeded",
            fields = mapOf(
                "provider" to provider.id,
                "playlistId" to playlist.remoteId,
                "playlistName" to playlistName,
                "trackCount" to requestedKeys.size,
            ),
        )
        return success(
            actionId,
            playlistName,
            resolvedTracks,
            "已在${label}创建「$playlistName」，添加 ${requestedKeys.size} 首指定歌曲。",
        )
    }

    /** Complete read; a stalled page sequence is an error, never "fewer songs". */
    private suspend fun readAllSourceKeys(provider: MusicProvider, playlist: MusicPlaylist): Set<String> {
        val keys = linkedSetOf<String>()
        var offset = 0
        repeat(MAX_READ_PAGES) {
            val page = provider.playlistTracks(playlist, READ_PAGE_SIZE, offset)
            page.items.mapNotNullTo(keys) { it.musicSource?.key }
            val end = offset + page.items.size
            val next = page.nextOffset ?: page.total?.let { total -> end.takeIf { it < total } } ?: return keys
            check(next > offset && page.items.isNotEmpty()) { "远端分页未完整结束" }
            offset = next
        }
        error("远端分页未完整结束")
    }

    private suspend fun readSourceKeysOrEmpty(provider: MusicProvider, playlist: MusicPlaylist): Set<String> =
        try {
            readAllSourceKeys(provider, playlist)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            emptySet()
        }

    private fun success(
        actionId: String,
        playlistName: String,
        tracks: List<NativeTrack>,
        message: String,
    ) = ActionExecutionResult(
        actionId = actionId,
        type = "playlist_create",
        success = true,
        message = message,
        tracks = tracks,
        playlistName = playlistName,
    )

    private fun failure(
        actionId: String,
        playlistName: String,
        message: String,
        tracks: List<NativeTrack> = emptyList(),
    ) = ActionExecutionResult(
        actionId = actionId,
        type = "playlist_create",
        success = false,
        message = message,
        tracks = tracks,
        playlistName = playlistName.takeIf(String::isNotBlank),
        acceptedByPlayer = false,
        errorMessage = message,
    )

    private fun resolutionMessage(resolution: TrackResolution): String = when (resolution) {
        is TrackResolution.Match -> trackRequestLabel(resolution.target)
        is TrackResolution.Missing -> "没找到「${trackRequestLabel(resolution.target)}」"
        is TrackResolution.Ambiguous ->
            "「${resolution.target.title}」有多个歌手版本（${resolution.artists.joinToString("、")}）"
    }

    private fun requestKey(target: TrackRequirement): String = listOf(
        CommandTextSignals.normalizeForMatch(target.title),
        CommandTextSignals.normalizeForMatch(target.artist.orEmpty()),
    ).joinToString("|")

    private fun trackRequestLabel(target: TrackRequirement): String =
        listOf(target.title, target.artist.orEmpty()).filter(String::isNotBlank).joinToString(" - ")

    private fun artistMatches(candidateRaw: String, wantedRaw: String?): Boolean {
        if (wantedRaw.isNullOrBlank()) return true
        val candidate = CommandTextSignals.normalizeForMatch(candidateRaw)
        val wanted = CommandTextSignals.normalizeForMatch(wantedRaw)
        return candidate.isNotBlank() && wanted.isNotBlank() &&
            (candidate == wanted || candidate.contains(wanted) || wanted.contains(candidate))
    }

    private fun variantWeight(track: NativeTrack): Int {
        val lower = track.title.lowercase()
        var weight = track.title.length
        if ("live" in lower || "现场" in lower || "演唱会" in lower) weight += 1_000
        if ("伴奏" in lower || "instrumental" in lower || "karaoke" in lower) weight += 1_000
        if ("cover" in lower || "翻唱" in lower) weight += 800
        if ("remix" in lower || "混音" in lower) weight += 700
        return weight
    }

    private fun trackIdentity(track: NativeTrack): String = track.musicSource?.key ?: track.id

    private fun recordFailure(
        event: String,
        playlistName: String,
        error: Throwable,
        playlistId: String? = null,
    ) {
        DiagnosticsLogStore.record(
            area = "ai_agent",
            event = "playlist_import_$event",
            fields = mapOf(
                "playlistName" to playlistName,
                "playlistId" to playlistId,
                "errorType" to error::class.java.simpleName,
                "errorMessage" to error.message.orEmpty().take(180),
            ),
        )
    }

    private sealed interface TrackResolution {
        val target: TrackRequirement

        data class Match(
            override val target: TrackRequirement,
            val track: NativeTrack,
        ) : TrackResolution

        data class Missing(
            override val target: TrackRequirement,
        ) : TrackResolution

        data class Ambiguous(
            override val target: TrackRequirement,
            val artists: List<String>,
        ) : TrackResolution
    }

    private companion object {
        const val MAX_TRACKS = 50
        const val SEARCH_LIMIT = 18
        const val SEARCH_CONCURRENCY = 5
        const val VERIFY_RETRY_DELAY_MS = 450L
        const val READ_PAGE_SIZE = 200
        const val MAX_READ_PAGES = 20
    }
}
