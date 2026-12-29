package app.pipo.nativeapp.mcp

import android.content.Context
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.RecordingMatcher
import app.pipo.nativeapp.data.agent.execute.MediaControllerPlaybackTools
import app.pipo.nativeapp.playback.PlaybackSessionClock
import app.pipo.nativeapp.playback.listentogether.ListenTogetherHost
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class McpPlaybackFailure(message: String) : Exception(message)

internal object McpPlayback {
    private val separators = Regex("[\\p{P}\\s]+")
    private val artistSeparators = Regex("\\s*(?:[,/&、;，]|\\bfeat\\.?|\\bft\\.)\\s*")
    private val urlMarker = Regex("(?i)[a-z][a-z0-9+.-]*://|\\bwww\\.|\\b(?:content|file|mailto):")

    suspend fun call(context: Context, name: String, args: JSONObject): String {
        val playback = MediaControllerPlaybackTools(
            context,
            PipoGraph.repository,
            PlaybackSessionClock.currentSelectionRevision(),
            localPlaybackOnly = true,
        )
        return when (name) {
            "pipo_now_playing" -> playingStatus(readState(playback))
            "pipo_next" -> write(playback, "next")
            "pipo_search_and_play" -> {
                val track = findTrack(args.getString("query").trim(), args.optString("artist").trim())
                write(playback, "insert", track)
            }
            else -> throw McpPlaybackFailure("不支持的播放操作。")
        }
    }

    private suspend fun readState(playback: MediaControllerPlaybackTools): JSONObject {
        val receipt = playback.execute("", "state", JSONObject(), emptyList())
        return receipt.takeIf { it.optBoolean("ok") }?.optJSONObject("state")
            ?: throw McpPlaybackFailure("暂时无法读取播放器状态。")
    }

    private suspend fun write(
        playback: MediaControllerPlaybackTools,
        operation: String,
        track: NativeTrack? = null,
    ): String {
        val state = readState(playback)
        withContext(Dispatchers.Main.immediate) {
            if (ListenTogetherHost.isActive) throw McpPlaybackFailure("请在「一起听」结束后控制本机播放。")
        }
        if (operation == "next") {
            if (state.isNull("current_track")) throw McpPlaybackFailure("当前播放队列为空。")
            if (state.getJSONArray("queue").length() < 2) throw McpPlaybackFailure("当前队列没有下一首。")
        }
        val args = JSONObject().put("expected_revision", state.getLong("revision")).put("jump", true)
        val receipt = playback.execute(UUID.randomUUID().toString(), operation, args, listOfNotNull(track))
        if (!receipt.optBoolean("ok")) throw McpPlaybackFailure(
            when (receipt.optString("error_code")) {
                "queue_boundary" -> "当前播放模式下没有下一首。"
                "track_unplayable" -> "找到了歌曲，但目前无法播放。"
                "shared_playback" -> "请在「一起听」结束后控制本机播放。"
                "revision_conflict", "playback_selection_changed" -> "播放器状态已变化，请重试。"
                else -> "暂时无法确认播放操作结果，请先查看当前歌曲。"
            },
        )
        val updated = receipt.getJSONObject("state")
        if (!updated.isNull("playback_error")) throw McpPlaybackFailure("已切换歌曲，但播放器暂时无法播放。")
        return playingStatus(updated)
    }

    private suspend fun findTrack(query: String, artist: String): NativeTrack {
        val requested = searchKey(query)
        val requestedArtist = searchKey(artist)
        if (requested.isBlank()) throw McpPlaybackFailure("请输入歌名。")
        if (artist.isNotEmpty() && requestedArtist.isBlank()) throw McpPlaybackFailure("请输入有效的歌手名。")

        val lookup = if (requestedArtist.isEmpty() || requested == requestedArtist ||
            requested.startsWith("$requestedArtist ") || requested.endsWith(" $requestedArtist")
        ) query else "$query $artist"
        val matches = PipoGraph.music.searchCandidates(lookup, limit = 20) { track ->
            matchRank(track, requested, requestedArtist) > 0
        }
        return matches.maxByOrNull { matchRank(it, requested, requestedArtist) }
            ?: throw McpPlaybackFailure("没有找到匹配的歌曲。请核对歌名和歌手。")
    }

    private fun matchRank(track: NativeTrack, query: String, artist: String): Int {
        val title = searchKey(track.title)
        if (title.isEmpty() || !track.canResolveAudio) return 0
        val artists = (track.artist.split(artistSeparators) + track.artist)
            .map(::searchKey)
            .filter(String::isNotEmpty)
        if (artist.isNotEmpty() && artist !in artists) return 0
        if (query == title) return 2
        val relevantArtists = if (artist.isEmpty()) artists else listOf(artist)
        return if (relevantArtists.any { matchesPair(query, title, it) || matchesPair(query, it, title) }) 1 else 0
    }

    private fun matchesPair(query: String, first: String, second: String): Boolean =
        query == "$first $second" ||
            (first.last().isHan() && second.first().isHan() && query == first + second)

    private fun Char.isHan(): Boolean = Character.UnicodeScript.of(code) == Character.UnicodeScript.HAN

    private fun searchKey(value: String): String =
        RecordingMatcher.normalize(value).replace(separators, " ").trim()

    private fun playingStatus(state: JSONObject): String {
        val track = state.optJSONObject("current_track") ?: return "当前没有歌曲。"
        val title = displayMetadata(track, "title")?.let { "《$it》" } ?: "当前歌曲"
        val song = displayMetadata(track, "artist")?.let { "$title · $it" } ?: title
        val status = when {
            !state.isNull("playback_error") -> "播放遇到问题"
            state.optBoolean("isPlaying") -> "正在播放"
            state.optString("playback_state") == "ended" -> "播放已结束"
            !state.optBoolean("play_when_ready") -> "已暂停"
            state.optString("playback_state") == "buffering" -> "正在缓冲"
            else -> "等待播放"
        }
        return "$status：$song"
    }

    private fun displayMetadata(track: JSONObject, key: String): String? =
        (track.opt(key) as? String)?.trim()
            ?.takeIf { it.isNotEmpty() && !urlMarker.containsMatchIn(it) }
            ?.take(160)
}
