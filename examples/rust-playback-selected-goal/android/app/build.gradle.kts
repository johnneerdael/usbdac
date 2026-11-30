plugins { id("com.android.application") }

val privateNative = providers.gradleProperty("usbdacSelectedGoalJni").orNull
    ?: error("Supply -PusbdacSelectedGoalJni=<absolute directory containing arm64-v8a/lib rust_selected_usb_goal.so>")
android {
    namespace = "dev.usbdac.goal"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.usbdac.goal.selected"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.0.0"
        ndk { abiFilters += "arm64-v8a" }
    }
    sourceSets.getByName("debug").jniLibs.srcDir(privateNative)
}
androidComponents { beforeVariants(selector().withBuildType("release")) { it.enable = false } }
dependencies {
    debugImplementation(project(":usbdac"))
    debugImplementation(project(":usbdac-player-core"))
    debugImplementation(project(":usbdac-player-android-runtime"))
    debugImplementation(project(":usbdac-formats-essential"))
}
