package app.pipo.nativeapp.data.agent.execute

import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.RecordingMatcher
import app.pipo.nativeapp.data.recommendationArtistKeys
import app.pipo.nativeapp.data.agent.domain.ActionExecutionResult
import app.pipo.nativeapp.data.agent.normalize.CommandTextSignals
import app.pipo.nativeapp.data.library.PlaylistWriteStatus
import kotlinx.coroutines.CancellationException
import app.pipo.nativeapp.data.library.UnifiedPlaylist

/** Finds a library playlist on any provider by name, optionally scoped to one platform. */
internal object LibraryPlaylistLookup {
    private val platformPrefix = Regex("^(?:qq\\s*音乐|qqmusic|qq|网易云音乐|网易云|netease)\\s*(?:的|里的|上的)?", RegexOption.IGNORE_CASE)
    private val playlistSuffix = Regex("(?:歌单|播放列表|playlist)$", RegexOption.IGNORE_CASE)

    suspend fun candidates(name: String, platform: String?): List<UnifiedPlaylist> =
        candidatesFor(listOf(name to platform)).single()

    /** 同一收藏请求的多个目的歌单共享一次目录读取和至多一次强制刷新。 */
    suspend fun candidatesFor(targets: List<Pair<String, String?>>): List<List<UnifiedPlaylist>> {
        val library = PipoGraph.music.library
        fun lookup(): List<List<UnifiedPlaylist>> {
            val playlists = library.state.value.playlists
            return targets.map { (name, platform) -> find(playlists, name, platform) }
        }
        val cached = lookup()
        if (cached.all { it.isNotEmpty() }) return cached
        library.refresh(force = true)
        return lookup()
    }

    private fun find(playlists: List<UnifiedPlaylist>, name: String, platform: String?): List<UnifiedPlaylist> {
        val wanted = keys(name)
        if (wanted.isEmpty()) return emptyList()
        val pool = playlists.filter { playlist ->
            platform == null || playlist.bindings.any { it.providerId == platform }
        }
        val matches = pool.filter { keys(it.name).any(wanted::contains) }.ifEmpty {
            // Spoken names are loose ("国语歌单" for a list named "我的国语"): accept a containment
            // match only when it singles out one playlist, never as a guess among several.
            pool.filter { playlist ->
                keys(playlist.name).any { key -> wanted.any { w -> minOf(key.length, w.length) >= 2 && (key in w || w in key) } }
            }.takeIf { it.size == 1 }.orEmpty()
        }
        // Prefer a playlist the user can actually edit when the same name exists elsewhere.
        return matches.filter { it.editableProviderIds.isNotEmpty() }.ifEmpty { matches }
    }

    fun platforms(playlist: UnifiedPlaylist): String =
        playlist.bindings.map { MusicProviders.label(it.providerId) }.distinct().joinToString("+")

    fun ambiguityMessage(name: String, matches: List<UnifiedPlaylist>): String = if (matches.isEmpty()) {
        "资料库没有歌单「$name」，可以先用 list_playlists 查看准确的歌单名。"
    } else {
        "歌单「$name」有多个：${matches.joinToString("、") { "${it.name}（${platforms(it)}）" }}，请说明要操作哪个平台的歌单。"
    }

    data class WriteReceipt(val confirmed: Boolean, val message: String)

    /** 用本次各绑定的真实结果，避免拿整个资料库的待同步总数推断单曲写入成功。 */
    suspend fun write(playlist: UnifiedPlaylist, track: NativeTrack, add: Boolean): WriteReceipt {
        val library = PipoGraph.music.library
        val statuses = if (add) library.add(playlist.id, track, explicit = true) else library.remove(playlist.id, track)
        val confirmed = statuses.isNotEmpty() && statuses.values.all { it == PlaylistWriteStatus.CONFIRMED }
        val message = statuses.entries.joinToString("，") { (provider, status) ->
            val outcome = when (status) {
                PlaylistWriteStatus.CONFIRMED -> if (add) "已加入" else "已移出"
                PlaylistWriteStatus.PENDING_WRITE -> "待同步"
                PlaylistWriteStatus.NEEDS_MATCH -> "需要在资料库确认歌曲版本"
                PlaylistWriteStatus.NO_MATCH -> "未找到对应版本"
                PlaylistWriteStatus.FAILED -> "未能确认写入"
            }
            MusicProviders.label(provider) + outcome
        }
        return WriteReceipt(confirmed, "「${playlist.name}」$message")
    }

    /** 只有新版本已确认加入，才执行用户明确要求的其它版本移除。 */
    suspend fun replaceAfterAdd(
        result: ActionExecutionResult,
        playlist: UnifiedPlaylist,
        track: NativeTrack,
    ): ActionExecutionResult {
        if (!result.success) return result
        val library = PipoGraph.music.library
        val linked = library.annotate(track)
        val current = library.state.value.playlists.firstOrNull { it.id == playlist.id } ?: return result
        if (current.hasUnavailableBinding || current.pendingWriteCount != 0) {
            return result.copy(message = result.message + "。歌单尚未完全同步，已保留原版本。")
        }
        val sources = (listOfNotNull(linked.musicSource) + linked.alternateSources).mapTo(mutableSetOf()) { it.key }
        sources += linked.sourceKey
        fun isSelected(candidate: NativeTrack) = candidate.sourceKey in sources ||
            (!linked.recordingId.isNullOrBlank() && candidate.recordingId == linked.recordingId)
        if (current.tracks.none(::isSelected)) {
            return result.copy(message = result.message + "。暂时无法核对新版本，已保留原版本。")
        }
        val title = RecordingMatcher.normalize(track.title)
        val artists = recommendationArtistKeys(track.artist)
        val others = current.tracks.filter { candidate ->
            !isSelected(candidate) && RecordingMatcher.normalize(candidate.title) == title &&
                recommendationArtistKeys(candidate.artist).any { it in artists }
        }
        if (others.isEmpty()) return result
        var removed = 0
        for (candidate in others) {
            val provider = candidate.musicSource?.providerId ?: continue
            if (provider !in current.editableProviderIds) continue
            try {
                if (write(current, candidate, add = false).confirmed) removed++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                break
            }
        }
        val note = if (removed == others.size) "已移出 $removed 个其它版本" else
            "已移出 $removed 个其它版本，另有 ${others.size - removed} 个未确认移除"
        return result.copy(message = result.message + "。$note")
    }

    private fun keys(value: String): Set<String> {
        val withoutPlatform = value.trim().replace(platformPrefix, "")
        return listOf(value, withoutPlatform, withoutPlatform.trim().replace(playlistSuffix, ""))
            .map(CommandTextSignals::normalizeForMatch).filterTo(linkedSetOf(), String::isNotBlank)
    }
}
