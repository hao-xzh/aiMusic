package app.pipo.nativeapp.data.studio

import org.json.JSONObject
import java.util.UUID

/** A queue item references an interval of the immutable mix; it never copies/re-renders audio. */
data class StudioPlaybackSlice(val resultId: String, val startMs: Long, val endMs: Long) {
    init { require(UUID.fromString(resultId).toString() == resultId && startMs >= 0 && endMs > startMs) }
    fun json(): JSONObject = JSONObject().put("result_id", resultId).put("start_ms", startMs).put("end_ms", endMs)
    companion object {
        fun decode(value: JSONObject?): StudioPlaybackSlice? = value?.let {
            runCatching { StudioPlaybackSlice(it.getString("result_id"), it.getLong("start_ms"), it.getLong("end_ms")) }.getOrNull()
        }
        fun resultId(mediaId: String?): String? = mediaId?.takeIf { it.startsWith("studio-mixtape:") }
            ?.removePrefix("studio-mixtape:")?.substringBefore(":chapter:")
            ?.takeIf { runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) }
    }
}
