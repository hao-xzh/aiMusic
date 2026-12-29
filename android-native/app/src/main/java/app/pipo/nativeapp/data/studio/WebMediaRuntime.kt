package app.pipo.nativeapp.data.studio

import android.content.Context
import android.util.AtomicFile
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.R
import com.yausername.youtubedl_android.YoutubeDL
import java.io.File
import java.nio.file.Files

/** Pinned extraction program, separate from disposable downloaded reference media. */
internal object WebMediaRuntime {
    const val VERSION = "2026.10.26"
    private var ready = false

    @Synchronized
    fun ensure(context: Context): YoutubeDL {
        val app = context.applicationContext
        if (!ready) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val nativeDir = File(app.applicationInfo.nativeLibraryDir)
            check(File(nativeDir, "libpython.so").canExecute() && File(nativeDir, "libqjs.so").canExecute()) {
                "media_extractor_runtime_missing"
            }
            // These are public constants of the pinned 0.18.1 wrapper. Install the
            // verified bundled program before init so no network update is needed.
            val base = File(app.noBackupFilesDir, YoutubeDL.baseName)
            val directory = File(base, YoutubeDL.ytdlpDirName)
            check(!Files.isSymbolicLink(base.toPath()) && !Files.isSymbolicLink(directory.toPath())) { "media_extractor_private_storage_invalid" }
            check(directory.isDirectory || directory.mkdirs()) { "media_extractor_private_storage_unavailable" }
            check(directory.canonicalFile.toPath().startsWith(app.noBackupFilesDir.canonicalFile.toPath())) { "media_extractor_private_storage_invalid" }
            val binary = File(directory, YoutubeDL.ytdlpBin)
            val marker = File(directory, "pipo-bundled-version")
            check(!Files.isSymbolicLink(binary.toPath()) && !Files.isSymbolicLink(marker.toPath())) { "media_extractor_private_storage_invalid" }
            if (!binary.isFile || marker.takeIf { it.isFile && it.length() < 64 }?.readText() != VERSION) {
                val target = AtomicFile(binary)
                val output = target.startWrite()
                try {
                    app.resources.openRawResource(R.raw.ytdlp).use { it.copyTo(output) }
                    target.finishWrite(output)
                } catch (error: Throwable) {
                    target.failWrite(output)
                    throw error
                }
                val version = AtomicFile(marker)
                val versionOutput = version.startWrite()
                try {
                    versionOutput.write(VERSION.toByteArray(Charsets.UTF_8))
                    version.finishWrite(versionOutput)
                } catch (error: Throwable) {
                    version.failWrite(versionOutput)
                    throw error
                }
            }
            YoutubeDL.getInstance().init(app)
            ready = true
            DiagnosticsLogStore.record("online_media_runtime", "initialized", mapOf(
                "wrapperVersion" to "0.18.1", "extractorVersion" to VERSION, "bundled" to true,
            ))
        }
        return YoutubeDL.getInstance()
    }
}
