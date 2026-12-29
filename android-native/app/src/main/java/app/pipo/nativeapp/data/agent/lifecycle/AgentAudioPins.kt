package app.pipo.nativeapp.data.agent.lifecycle

import java.io.File

/** Direct studio previews use MediaPlayer rather than the main MediaSession. */
object AgentAudioPins {
    private val paths = mutableMapOf<String, Int>()

    @Synchronized fun pin(file: File) {
        val path = file.canonicalPath
        paths[path] = (paths[path] ?: 0) + 1
    }

    @Synchronized fun unpin(file: File) {
        val path = file.canonicalPath
        val remaining = (paths[path] ?: 0) - 1
        if (remaining <= 0) paths.remove(path) else paths[path] = remaining
    }

    @Synchronized fun protects(file: File): Boolean {
        val target = file.canonicalPath
        return paths.keys.any { it == target || it.startsWith(target + File.separator) || target.startsWith(it + File.separator) }
    }
}
