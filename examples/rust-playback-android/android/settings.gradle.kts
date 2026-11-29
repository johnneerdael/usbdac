pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        val stage = providers.gradleProperty("usbdacStage").orNull ?: error("Supply -PusbdacStage=<immutable staged Maven repository>")
        maven { url = uri(stage) }
    }
}
rootProject.name = "RustPlaybackExample"
include(":app")
