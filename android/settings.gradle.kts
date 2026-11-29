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
        val releaseRepo = System.getenv("USBDAC_RELEASE_MAVEN")
        if (releaseRepo != null) {
            require(file(releaseRepo).isAbsolute && file(releaseRepo).isDirectory) { "Verified release Maven repository is unavailable" }
            maven { url = uri(file(releaseRepo)) }
        } else {
            google()
            mavenCentral()
        }
    }
}

rootProject.name = "usbdac-android"

include(":usbdac-formats-essential", ":usbdac-player-core", ":usbdac", ":sample", ":usbdac-media3", ":media3-example", ":validator")

include(":usbdac-player-digital")

include(":usbdac-output-iec")
include(":usbdac-source-io")
include(":usbdac-formats-archive")
include(":usbdac-formats-specialist-openmpt")
include(":usbdac-formats-specialist-fluidsynth", ":usbdac-soundfont-musescore")
include(":usbdac-formats-specialist-gme")
include(":usbdac-formats-specialist-sid")
include(":usbdac-formats-specialist-vgmstream")
include(":usbdac-player-android-runtime")
include(":usbdac-player")
