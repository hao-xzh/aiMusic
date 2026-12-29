package app.pipo.nativeapp.playback

import org.json.JSONArray
import org.json.JSONObject

/** UI facts are read from the live owner. Image results come from Coil callbacks, not URLs. */
internal object PlayerPresentationState {
    private var owner: Any? = null
    private var readCurrent: (() -> JSONObject)? = null
    private data class Artwork(val mediaId: String, val url: String?, val status: String, val at: Long)
    private val artwork = linkedMapOf<String, Artwork>()

    // Called on Main, the same dispatcher used to read the MediaController.
    fun attach(token: Any, read: () -> JSONObject) { owner = token; readCurrent = read }
    fun detach(token: Any) { if (owner === token) { owner = null; readCurrent = null } }

    fun imageState(surface: String, mediaId: String, url: String?, status: String) {
        val previous = artwork[surface]
        if (previous?.mediaId == mediaId && previous.url == url && previous.status == status) return
        artwork[surface] = Artwork(mediaId, url, status, System.currentTimeMillis())
        while (artwork.size > 32) artwork.remove(artwork.keys.first())
    }

    fun removeSurface(surface: String) { artwork.remove(surface) }

    fun snapshot(expectedMediaId: String?): JSONObject {
        val current = readCurrent?.invoke()
        fun matches(id: String?): Boolean = expectedMediaId != null && (id == expectedMediaId ||
            !expectedMediaId.contains(":chapter:") && id?.startsWith("$expectedMediaId:chapter:") == true)
        val same = matches(current?.optString("media_id"))
        val resultId = app.pipo.nativeapp.data.studio.StudioPlaybackSlice.resultId(expectedMediaId)
        fun surfaceJson(surface: String, value: Artwork) =
            JSONObject().put("surface", surface).put("status", value.status)
                .put("media_id", value.mediaId)
                .put("has_artwork_uri", !value.url.isNullOrBlank()).put("observed_at_ms", value.at)
        val covers = artwork.filter { (surface, value) -> surface.startsWith("player_cover:") && matches(value.mediaId) }
            .map { (surface, value) -> surfaceJson(surface, value) }
        val cards = artwork.filter { (surface, value) ->
            surface.startsWith("chat_card:") && resultId != null && value.mediaId == "studio-mixtape:$resultId"
        }.map { (surface, value) -> surfaceJson(surface, value) }
        return JSONObject().put("observed_at_ms", System.currentTimeMillis())
            .put("ui_owner_attached", current != null).put("matches_current_media", same)
            .put("current", if (same) current else JSONObject.NULL)
            .put("artwork_surfaces", JSONArray(covers))
            .put("related_result_artwork_surfaces", JSONArray(cards))
            .put("artwork_observation", if (same && current?.optBoolean("has_artwork_uri") == false) "missing_uri"
                else if (covers.isEmpty()) "not_observed_on_a_mounted_surface" else "image_loader_callbacks")
            .put("meaning", "MediaController reports playback; current reports live player UI/lyrics; artwork_surfaces reports mounted player covers. Related result-card images do not prove the current song's cover loaded. A URL or mapping is not image-load success. Missing/unmounted UI is unknown, not a load failure.")
    }
}
