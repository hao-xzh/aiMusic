pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "PipoNative"
include(":app")
// Keep the self-contained listening preview out of normal Pipo builds.
if (gradle.startParameter.taskNames.any { it.removePrefix(":").startsWith("local-player:") } ||
    providers.gradleProperty("includeLocalPlayer").isPresent) {
    include(":local-player")
}
