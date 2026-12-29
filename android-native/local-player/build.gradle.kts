plugins {
    id("com.android.application")
}

val playerAssets = layout.buildDirectory.dir("generated/playerAssets")
val requiredPlayerAssets = listOf(
    "index.html",
    "player.js",
    "player.css",
    "pwa/artwork/originals/afterglow.png",
    "pwa/artwork/originals/blue-hour.png",
    "pwa/artwork/originals/first-light.png",
)

android {
    namespace = "app.pipo.localplayer"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.pipo.localplayer"
        minSdk = 26
        targetSdk = 36
        versionCode = 3
        versionName = "1.0.2"
    }

    sourceSets.getByName("main").assets.srcDir(playerAssets)
}

val verifyPlayerAssets = tasks.register("verifyPlayerAssets") {
    doLast {
        val directory = playerAssets.get().asFile
        val missing = requiredPlayerAssets.filterNot { directory.resolve(it).isFile }
        check(missing.isEmpty()) {
            "Missing Pipo local player assets in $directory: ${missing.joinToString()}. " +
                "Run `pnpm build:local-player` at the repository root before building the APK."
        }
    }
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(verifyPlayerAssets)
}
