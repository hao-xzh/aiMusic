package app.pipo.nativeapp.data.studio.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.File

object LocalStudioNative {
    init { System.loadLibrary("pipo_native_bridge") }
    private external fun transformNative(arguments: String): String
    private external fun cancelNative(requestId: String)
    suspend fun transform(input: File, output: File, speed: Double, pitchSemitones: Double,
                          preserveFormants: Boolean = true, ctx: LocalStudioJobContext? = null): JSONObject = coroutineScope {
        require(input.canonicalFile != output.canonicalFile)
        val id = "studio-${newStudioId()}"
        val args = JSONObject().put("input", input.canonicalPath).put("output", output.canonicalPath)
            .put("speed", speed).put("pitch_semitones", pitchSemitones).put("preserve_formants", preserveFormants)
            .put("request_id", id)
        val work = async(Dispatchers.IO) { JSONObject(transformNative(args.toString())) }
        try {
            while (!work.isCompleted) { ctx?.checkCancelled(); delay(100) }
            val result = work.await()
            ctx?.checkCancelled()
            if (!result.optBoolean("ok")) throw LocalStudioException("audio_transform_failed",
                result.optString("message", "手机音频变速/移调失败。"), repair = "inspect_audio_range_and_parameters")
            result
        } finally { cancelNative(id) }
    }
}
