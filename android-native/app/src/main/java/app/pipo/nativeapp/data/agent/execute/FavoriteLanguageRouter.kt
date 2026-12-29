package app.pipo.nativeapp.data.agent.execute

import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.TrackLanguage
import app.pipo.nativeapp.data.agent.domain.ActionExecutionResult
import app.pipo.nativeapp.data.agent.normalize.CommandTextSignals
import app.pipo.nativeapp.data.library.UnifiedPlaylist

/**
 * 「喜欢这首」按语种分流（用户裁决 2026-10-27）：国语歌进网易云「好听的国语」和 QQ 音乐「国语」，
 * 英文及其它语种照旧进各平台「我喜欢」。用户点名我喜欢/红心、或取消收藏时不分流（见 [FavoriteRouting]）。
 */
internal object FavoriteLanguageRouter {
    private data class MandarinPlaylist(val name: String, val providerId: String)

    private val MANDARIN_PLAYLISTS = listOf(
        MandarinPlaylist("好听的国语", MusicProviders.NETEASE),
        MandarinPlaylist("国语", MusicProviders.QQ),
    )

    suspend fun routesToMandarinPlaylists(track: NativeTrack, like: Boolean, routing: FavoriteRouting): Boolean {
        if (!like || !routing.byLanguage) return false
        PipoGraph.trackSemanticStore.awaitLoaded()
        val language = language(track, routing.languageHint)
        DiagnosticsLogStore.record(
            area = "ai_agent",
            event = "favorite_language_route",
            fields = mapOf(
                "title" to track.title,
                "artist" to track.artist,
                "hint" to routing.languageHint.orEmpty(),
                "language" to language.key,
            ),
        )
        return language == TrackLanguage.Mandarin
    }

    /**
     * 语种：AI 按这首歌本身给出的判断优先（它知道《Mojito》是国语歌）；没给时用本地语义库，
     * 最后才看歌名歌手的文字——汉字且无假名/谚文算国语，纯拉丁字母算英文。
     */
    private fun language(track: NativeTrack, hint: String?): TrackLanguage {
        hintLanguage(hint)?.let { return it }
        runCatching { PipoGraph.trackSemanticStore.get(track.id) }.getOrNull()
            ?.takeIf { it.language != TrackLanguage.Unknown && it.languageConfidence >= 0.6 }
            ?.let { return it.language }
        val text = "${track.title} ${track.artist}"
        return when {
            text.any { it in '぀'..'ヿ' } -> TrackLanguage.Japanese
            text.any { it in '가'..'힯' } -> TrackLanguage.Korean
            text.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN } -> TrackLanguage.Mandarin
            text.any { it in 'a'..'z' || it in 'A'..'Z' } -> TrackLanguage.English
            else -> TrackLanguage.Unknown
        }
    }

    private fun hintLanguage(hint: String?): TrackLanguage? = when (hint?.trim()?.lowercase()) {
        "mandarin", "zh", "chinese", "国语", "普通话", "华语" -> TrackLanguage.Mandarin
        "english", "en", "英文", "英语" -> TrackLanguage.English
        "cantonese", "粤语" -> TrackLanguage.Cantonese
        "japanese", "ja" -> TrackLanguage.Japanese
        "korean", "ko" -> TrackLanguage.Korean
        "instrumental", "other" -> TrackLanguage.Mixed
        else -> null
    }

    /**
     * 两个国语歌单各写一次（同一个资料库歌单若同时绑了两边，只写一次）。找不到的歌单记为提醒；
     * 一个都找不到时返回 null，由调用方照旧收进「我喜欢」，不让用户的喜欢落空。
     */
    suspend fun addToMandarinPlaylists(
        actionId: String,
        track: NativeTrack,
        add: suspend (UnifiedPlaylist) -> ActionExecutionResult,
    ): ActionExecutionResult? {
        val targets = LinkedHashMap<String, UnifiedPlaylist>()
        val missing = ArrayList<String>()
        val candidates = LibraryPlaylistLookup.candidatesFor(MANDARIN_PLAYLISTS.map { it.name to it.providerId })
        for ((wanted, matches) in MANDARIN_PLAYLISTS.zip(candidates)) {
            val playlist = find(wanted, matches)
            if (playlist == null) {
                missing += "${MusicProviders.label(wanted.providerId)}「${wanted.name}」"
            } else {
                targets.putIfAbsent(playlist.id, playlist)
            }
        }
        if (targets.isEmpty()) return null
        val results = targets.values.map { add(it) }
        val failed = results.filterNot { it.success }
        val label = listOf(track.artist, track.title).filter(String::isNotBlank).joinToString(" - ").ifBlank { track.title }
        val warnings = missing.map { "没找到${it}歌单" }
        return ActionExecutionResult(
            actionId = actionId,
            type = "playlist",
            success = failed.isEmpty(),
            message = (results.map { it.message } + warnings).joinToString("；") + "：$label",
            tracks = listOf(track),
            acceptedByPlayer = failed.isEmpty(),
            currentTrack = results.last().currentTrack,
            queueSnapshot = results.last().queueSnapshot,
            playlistName = results.mapNotNull { it.playlistName }.distinct().joinToString("、"),
            warnings = warnings,
        )
    }

    private fun find(wanted: MandarinPlaylist, matches: List<UnifiedPlaylist>): UnifiedPlaylist? {
        val name = CommandTextSignals.normalizeForMatch(wanted.name)
        return matches.singleOrNull()
            ?: matches.firstOrNull { playlist ->
                playlist.bindings.any { it.providerId == wanted.providerId && CommandTextSignals.normalizeForMatch(it.name) == name }
            }
    }

    /** 分流后照旧收进「我喜欢」时补一句原因，避免用户以为进了国语歌单。 */
    fun favoritesFallbackNote(result: ActionExecutionResult): ActionExecutionResult =
        result.copy(message = result.message + "（没找到「好听的国语」「国语」歌单，先收进了我喜欢）")
}
