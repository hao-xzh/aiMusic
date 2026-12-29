package app.pipo.nativeapp.data

import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Metadata exposed by the public Apple Music pages for mainland China. */
internal object AppleMusicCatalog {
    private const val MAX_RESPONSE_BYTES = 2L * 1024 * 1024
    private val searchUrl = "https://music.apple.com/cn/search".toHttpUrl()
    private val whitespace = Regex("[\\s\\p{Z}]+")
    private val adamId = Regex("[1-9][0-9]*")
    private val pageScript = Regex(
        """<script\b[^>]*\bid=["']serialized-server-data["'][^>]*>(.*?)</script\s*>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val client by lazy {
        PipoHttp.client.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    data class AlbumTrackMatch(val appleSongId: String, val track: NativeTrack)

    private data class CatalogPage(val html: String, val redirect: HttpUrl? = null)
    private data class AlbumSong(val title: String, val artist: String, val durationMs: Long)
    private data class AlbumDetails(val title: String, val songs: Map<String, AlbumSong>, val motionUrl: String?)
    private data class AlbumSongDetails(val albumId: String, val albumTitle: String, val song: AlbumSong)
    // Only public CN metadata lives here. Keep the IDs found during discovery, even when another
    // platform represents that recording in the deduplicated Pipo queue.
    private val recentSongs = LruCache<String, NativeTrack>(512)
    private val albumsById = LruCache<String, AlbumDetails>(48)
    private val lyricSongs = LruCache<String, AlbumSongDetails>(96)

    fun recentCandidates(): List<NativeTrack> = recentSongs.snapshot().values.toList().asReversed()

    suspend fun search(query: String, limit: Int, offset: Int): MusicPage<NativeTrack> {
        val term = whitespace.replace(query, " ").trim()
        if (term.isEmpty() || limit <= 0) return MusicPage(emptyList(), total = 0)
        val url = searchUrl.newBuilder().addQueryParameter("term", term).build()
        val html = requestPage(pageRequest(url)).html
        val tracks = withContext(Dispatchers.Default) {
            try {
                parsePage(html).map { track ->
                    val cached = recentSongs.get(track.sourceKey)
                    val enriched = if (cached != null && cached.appleAlbumId == track.appleAlbumId &&
                        cached.durationMs > 0 && track.durationMs <= 0) cached else track
                    recentSongs.put(track.sourceKey, enriched)
                    enriched
                }
            } catch (_: JSONException) {
                throw catalogError(MusicProviderError.REMOTE, "Apple Music 国区曲库页面格式异常")
            }
        }
        // The public page exposes a finite set of cards without a public continuation URL.
        val start = offset.coerceIn(0, tracks.size)
        val end = start + limit.coerceAtMost(tracks.size - start)
        return MusicPage(tracks.subList(start, end), tracks.size, end.takeIf { it < tracks.size })
    }

    private suspend fun albumDetails(albumId: String): AlbumDetails? {
        if (!adamId.matches(albumId)) return null
        albumsById.get(albumId)?.let { return it }
        val url = searchUrl.newBuilder().encodedPath("/cn/album/$albumId").build()
        val response = requestPage(pageRequest(url), albumId)
        val html = response.redirect?.let { requestPage(pageRequest(it)).html } ?: response.html
        return withContext(Dispatchers.Default) {
            try {
                parseAlbumDetails(html, albumId)?.also { if (it.songs.isNotEmpty()) albumsById.put(albumId, it) }
            } catch (_: JSONException) {
                throw catalogError(MusicProviderError.REMOTE, "Apple Music 国区专辑页面格式异常")
            }
        }
    }

    /** Search cards often omit duration. Only the exact album and song IDs can supply it. */
    suspend fun completeSong(track: NativeTrack): NativeTrack? {
        val source = track.musicSource?.takeIf { it.providerId == MusicProviders.APPLE } ?: return null
        if (track.durationMs > 0 && track.album.isNotBlank()) return track
        return songOnAlbum(track, source.mediaId, track.appleAlbumId ?: return null)
            ?.also { recentSongs.put(it.sourceKey, it) }
    }

    private suspend fun songOnAlbum(track: NativeTrack, songId: String, albumId: String): NativeTrack? {
        val album = albumDetails(albumId) ?: return null
        val song = album.songs[songId] ?: return null
        return track.copy(title = song.title, artist = song.artist, album = album.title,
            durationMs = song.durationMs, appleAlbumId = albumId)
    }

    /** Only for lyric matching. Never replace the queue item or trust a same-title search hit. */
    suspend fun lyricReference(track: NativeTrack): NativeTrack? {
        val source = track.musicSource?.takeIf {
            it.providerId == MusicProviders.APPLE && adamId.matches(it.mediaId)
        } ?: return null
        val albumId = track.appleAlbumId ?: recentSongs.get(source.key)?.appleAlbumId
        val exact = albumId?.let {
            try {
                withTimeoutOrNull(1_500L) { songOnAlbum(track, source.mediaId, it) }
            } catch (_: MusicProviderException) {
                null
            }
        }
        val reference = exact ?: run {
            val info = lookupSong(source.mediaId) ?: return null
            if (albumId != null && albumId != info.albumId) return null
            track.copy(appleAlbumId = info.albumId, title = info.song.title, artist = info.song.artist,
                album = info.albumTitle, durationMs = info.song.durationMs)
        }
        // Keep the playing session's duration for the final timeline check.
        if (track.durationMs > 0L && kotlin.math.abs(reference.durationMs - track.durationMs) > 2_000L) return null
        return reference.copy(album = reference.album.ifBlank { track.album },
            durationMs = track.durationMs.takeIf { it > 0L } ?: reference.durationMs)
    }

    // A session launched by song ID may have no album URL. Use the public CN lookup
    // to recover only recording metadata, without a title search or playback request.
    private suspend fun lookupSong(id: String): AlbumSongDetails? {
        lyricSongs.get(id)?.let { return it }
        val request = Request.Builder().url("https://itunes.apple.com/lookup?country=cn&entity=song&id=$id")
            .header("Accept", "application/json").build()
        val rows = JSONObject(requestPage(request).html).optJSONArray("results") ?: return null
        val row = rows.objects().singleOrNull {
            it.text("kind") == "song" && it.text("country") == "CHN" && it.optString("trackId") == id
        } ?: return null
        val albumId = row.optString("collectionId").takeIf(adamId::matches) ?: return null
        val song = AlbumSong(row.text("trackName") ?: return null, row.text("artistName") ?: return null,
            row.optLong("trackTimeMillis").takeIf { it > 0L } ?: return null)
        return AlbumSongDetails(albumId, row.text("collectionName").orEmpty(), song).also { lyricSongs.put(id, it) }
    }

    suspend fun albumMotionArtwork(albumId: String, match: AlbumTrackMatch?): String? {
        val album = albumDetails(albumId) ?: return null
        if (match != null) {
            val song = album.songs[match.appleSongId] ?: return null
            if (RecordingMatcher.normalize(album.title) != RecordingMatcher.normalize(match.track.album) ||
                RecordingMatcher.normalize(song.title) != RecordingMatcher.normalize(match.track.title) ||
                OnlineLyricSupport.matchScore(match.track, song.title, listOf(song.artist), album.title, song.durationMs) == null
            ) return null
        }
        return album.motionUrl
    }

    private fun pageRequest(url: HttpUrl): Request = Request.Builder().url(url)
        .header("Accept", "text/html")
        .header("Accept-Language", "zh-CN")
        .build()

    private suspend fun requestPage(request: Request, albumId: String? = null): CatalogPage = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) {
                    continuation.resumeWithException(
                        catalogError(MusicProviderError.NETWORK, "无法连接 Apple Music 国区曲库"),
                    )
                }
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use {
                        if (albumId != null && it.isRedirect) {
                            val target = it.header("Location")?.let(request.url::resolve)
                            if (target != request.url && isAlbumUrl(target, albumId)) {
                                return@use CatalogPage("", redirect = target)
                            }
                        }
                        if (it.code == 429) {
                            throw catalogError(MusicProviderError.RATE_LIMITED, "Apple Music 国区曲库请求过于频繁")
                        }
                        if (!it.isSuccessful) {
                            throw catalogError(MusicProviderError.REMOTE, "Apple Music 国区曲库不可用（${it.code}）")
                        }
                        val source = it.body?.source()
                            ?: throw catalogError(MusicProviderError.REMOTE, "Apple Music 国区曲库响应为空")
                        if (source.request(MAX_RESPONSE_BYTES + 1)) {
                            throw catalogError(MusicProviderError.REMOTE, "Apple Music 国区曲库响应过大")
                        }
                        CatalogPage(source.readUtf8())
                    }
                }
                if (continuation.isActive) {
                    result.fold({ continuation.resume(it) }) { error ->
                        continuation.resumeWithException(
                            if (error is IOException) {
                                catalogError(MusicProviderError.NETWORK, "无法读取 Apple Music 国区曲库")
                            } else {
                                error
                            },
                        )
                    }
                }
            }
        })
    }

    private fun parsePage(html: String): List<NativeTrack> {
        val entries = pageEntries(html)
        val page = (0 until entries.length()).asSequence()
            .map(entries::getJSONObject)
            .firstOrNull {
                val intent = it.optJSONObject("intent") ?: return@firstOrNull false
                intent.text("\$kind") == "SearchResultsPageIntent" &&
                    intent.text("storefront") == "cn" && !intent.optBoolean("inLibrary")
            }
            ?.getJSONObject("data") ?: throw JSONException("Missing CN search data")
        val canonical = cnCatalogUrl(page.text("canonicalURL"))
        if (canonical?.encodedPath != searchUrl.encodedPath || !page.optBoolean("search")) {
            throw JSONException("Unexpected CN search page")
        }
        val sections = page.getJSONArray("sections")
        val cards = buildList {
            for (sectionIndex in 0 until sections.length()) {
                val items = sections.getJSONObject(sectionIndex).getJSONArray("items")
                for (itemIndex in 0 until items.length()) add(items.getJSONObject(itemIndex))
            }
        }
        val albums = mutableMapOf<String, String>()
        for (card in cards) {
            val descriptor = card.optJSONObject("contentDescriptor") ?: continue
            if (descriptor.text("kind") != "album") continue
            val id = descriptor.catalogId() ?: continue
            val url = cnCatalogUrl(descriptor.text("url")) ?: continue
            if (url.pathSegments.getOrNull(1) != "album" || url.pathSegments.last() != id) continue
            val title = card.text("title") ?: card.optJSONArray("titleLinks")?.optJSONObject(0)?.text("title")
            if (title != null) albums[id] = title
        }

        val tracks = linkedMapOf<String, NativeTrack>()
        var sawSong = false
        for (card in cards) {
            val descriptor = card.optJSONObject("contentDescriptor") ?: continue
            if (descriptor.text("kind") != "song") continue
            sawSong = true
            val id = descriptor.catalogId() ?: continue
            val url = cnCatalogUrl(descriptor.text("url")) ?: continue
            if (url.pathSegments.getOrNull(1) != "album" || url.queryParameterValues("i") != listOf(id)) continue
            val albumId = url.pathSegments.last().takeIf(adamId::matches) ?: continue
            val title = card.text("title") ?: continue
            val source = MusicSourceRef(MusicProviders.APPLE, id)
            val previous = tracks[id]
            val artist = card.songArtist()
            val duration = card.optLong("duration").takeIf { it > 0 }
            tracks[id] = NativeTrack(
                id = source.key,
                title = title,
                artist = artist.ifEmpty { previous?.artist.orEmpty() },
                album = albums[albumId].orEmpty(),
                streamUrl = "",
                artworkUrl = card.artworkUrl() ?: previous?.artworkUrl,
                durationMs = duration ?: previous?.durationMs ?: 0L,
                sourceRef = source,
                appleAlbumId = albumId,
            )
        }
        if (sawSong && tracks.isEmpty()) throw JSONException("Unrecognized song cards")
        return tracks.values.toList()
    }

    private fun parseAlbumDetails(html: String, albumId: String): AlbumDetails? {
        val entry = pageEntries(html).objects().singleOrNull {
            val intent = it.optJSONObject("intent") ?: return@singleOrNull false
            intent.text("\$kind") == "AlbumDetailPageIntent" &&
                intent.isNull("prominentItemIdentifier") &&
                isAlbumDescriptor(intent.optJSONObject("contentDescriptor"), albumId)
        } ?: return null
        val page = entry.optJSONObject("data") ?: return null
        if (!isAlbumUrl(cnCatalogUrl(page.text("canonicalURL")), albumId)) return null
        val sections = page.optJSONArray("sections") ?: return null
        val header = sections.objects()
            .singleOrNull {
                it.text("itemKind") == "containerDetailHeaderLockup" &&
                    it.text("id") == "album-detail-header-section - $albumId"
            }
            ?.optJSONArray("items")?.objects()
            ?.singleOrNull {
                it.text("id") == "album-detail-header - $albumId" &&
                    isAlbumDescriptor(it.optJSONObject("contentDescriptor"), albumId)
            } ?: return null

        val url = header.motionUrl("videoArtwork", "motionDetailSquare")
            ?: header.motionUrl("tallVideoArtwork", "motionDetailTall")
        val tracks = sections.objects()
            .singleOrNull { it.text("itemKind") == "trackLockup" && it.text("id") == "track-list - $albumId" }
            ?.optJSONArray("items")?.objects().orEmpty()
        val songs = tracks.mapNotNull { song ->
            val descriptor = song.optJSONObject("contentDescriptor") ?: return@mapNotNull null
            if (descriptor.text("kind") != "song") return@mapNotNull null
            val id = descriptor.catalogId() ?: return@mapNotNull null
            val title = song.text("title") ?: return@mapNotNull null
            val artist = song.text("artistName") ?: return@mapNotNull null
            val duration = song.optLong("duration").takeIf { it > 0 } ?: return@mapNotNull null
            id to AlbumSong(title, artist, duration)
        }.toMap()
        return AlbumDetails(header.text("title").orEmpty(), songs, url)
    }

    private fun pageEntries(html: String): JSONArray {
        val serialized = pageScript.find(html)?.groupValues?.get(1) ?: throw JSONException("Missing page data")
        return JSONObject(serialized).getJSONArray("data")
    }

    private fun JSONArray.objects(): Sequence<JSONObject> = (0 until length()).asSequence().mapNotNull(::optJSONObject)

    private fun isAlbumDescriptor(descriptor: JSONObject?, albumId: String): Boolean =
        descriptor?.text("kind") == "album" && descriptor.catalogId() == albumId &&
            isAlbumUrl(cnCatalogUrl(descriptor.text("url")), albumId)

    private fun isAlbumUrl(url: HttpUrl?, albumId: String): Boolean = url != null &&
        url.isHttps && url.host == searchUrl.host && url.port == 443 && url.username.isEmpty() &&
        url.password.isEmpty() && url.query == null && url.fragment == null &&
        // The ID-only request redirects to /cn/album/<localized-title>/<id>.
        url.pathSegments.size in 3..4 && url.pathSegments[0] == "cn" &&
        url.pathSegments[1] == "album" && url.pathSegments.last() == albumId &&
        url.pathSegments[2].isNotBlank()

    private fun JSONObject.motionUrl(key: String, ratio: String): String? =
        optJSONObject(key)?.optJSONObject("dictionary")?.optJSONObject(ratio)?.text("video")
            ?.toHttpUrlOrNull()?.takeIf {
                AppleMotionArtwork.isVideoUrlAllowed(it) && it.encodedPath.endsWith(".m3u8")
            }?.toString()

    private fun JSONObject.songArtist(): String {
        val links = optJSONArray("subtitleLinks")
        if (links != null) {
            val names = (0 until links.length()).mapNotNull { links.optJSONObject(it)?.text("title") }
            if (names.isNotEmpty()) return names.joinToString("、")
        }
        return text("subtitle")?.substringAfter('·', "")?.trim().orEmpty()
    }

    private fun JSONObject.artworkUrl(): String? {
        val template = optJSONObject("artwork")?.optJSONObject("dictionary")?.text("url") ?: return null
        val expanded = template.replace("{w}", "1000").replace("{h}", "1000").replace("{f}", "jpg")
        if ('{' in expanded || '}' in expanded) return null
        return expanded.toHttpUrlOrNull()?.takeIf { it.isHttps && it.host.endsWith(".mzstatic.com") }?.toString()
    }

    private fun JSONObject.catalogId(): String? =
        optJSONObject("identifiers")?.text("storeAdamID")?.takeIf(adamId::matches)

    private fun JSONObject.text(key: String): String? = (opt(key) as? String)?.trim()?.takeIf(String::isNotEmpty)

    private fun cnCatalogUrl(raw: String?): HttpUrl? = raw?.toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.host == searchUrl.host && it.port == 443 && it.pathSegments.firstOrNull() == "cn"
    }

    private fun catalogError(code: MusicProviderError, message: String) =
        MusicProviderException(MusicProviders.APPLE, code, message)
}
