package app.pipo.nativeapp.playback.listentogether

import android.content.Context
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoLyricLine
import app.pipo.nativeapp.data.PipoLyricRole
import app.pipo.nativeapp.data.timingPartsForProgress
import app.pipo.nativeapp.ui.loadCoverEdgeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal suspend fun listenTogetherVisual(
    context: Context,
    track: NativeTrack,
    lyrics: List<PipoLyricLine>,
): JSONObject {
    val edges = track.artworkUrl?.takeIf { it.isNotBlank() }?.let { loadCoverEdgeColors(context, it) }
    return withContext(Dispatchers.Default) {
        val colors = JSONObject()
        edges?.let {
            colors.putColor("top", it.top)
            colors.putColor("bottom", it.bottom)
            colors.putColor("left", it.left)
            colors.putColor("right", it.right)
            colors.putColor("lower", it.lower)
            colors.putColor("bottomSurface", it.bottomSurface)
            colors.putColor("bottomLeft", it.bottomLeft)
            colors.putColor("bottomMiddle", it.bottomMiddle)
            colors.putColor("bottomRight", it.bottomRight)
            colors.putColor("rightSurface", it.rightSurface)
            colors.putColor("rightUpper", it.rightUpper)
            colors.putColor("rightMiddle", it.rightMiddle)
            colors.putColor("rightLower", it.rightLower)
            colors.putColor("ambient", it.ambient)
            colors.putColor("seam", it.seam)
            colors.putColor("accent", it.accent)
        }
        JSONObject().put("trackId", track.id).apply {
            if (track.album.isNotBlank()) put("album", track.album.take(300))
            if (colors.length() > 0) put("colors", colors)
            if (lyrics.isNotEmpty()) put("lyrics", roomArray(lyrics.asSequence(), 210_000, ::visualLyric))
        }
    }
}

private fun visualLyric(line: PipoLyricLine): JSONObject =
    JSONObject().put("ms", line.startMs).put("endMs", line.startMs + line.durationMs.coerceAtLeast(1L))
        .put("text", line.text.take(550)).apply {
        line.companionLines.firstOrNull { it.role == PipoLyricRole.Translation && it.text.isNotBlank() }
            ?.let { put("translation", it.text.take(550)) }
        val tokens = line.chars.flatMap { it.timingPartsForProgress() }
        if (tokens.size in 1..128 && tokens.all { it.startMs >= 0L && it.durationMs > 0L && it.text.length <= 120 }) {
            val words = JSONArray()
            tokens.forEach {
                words.put(JSONObject().put("ms", it.startMs).put("endMs", it.startMs + it.durationMs).put("text", it.text))
            }
            put("words", words)
        }
    }

private fun JSONObject.putColor(key: String, rgb: IntArray?) {
    if (rgb == null || rgb.size < 3) return
    val hex = rgb.take(3).joinToString("") { it.coerceIn(0, 255).toString(16).padStart(2, '0') }
    put(key, "#$hex")
}
