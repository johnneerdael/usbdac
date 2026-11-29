plugins { id("com.android.application") }
val inputAssets = providers.gradleProperty("usbdacInputAssets").orNull
    ?: error("Supply -PusbdacInputAssets=<immutable staged assets directory>")
android {
    namespace = "dev.usbdac.example.rustplayback"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    defaultConfig { applicationId = "dev.usbdac.example.rustplayback"; minSdk = 26; targetSdk = 36; versionCode = 1; versionName = "0.0.0"; ndk { abiFilters += "arm64-v8a" } }
    buildTypes { release { isMinifyEnabled = true; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt")) } }
    sourceSets.getByName("main").assets.srcDir(inputAssets)
}
val runtimeVersion = providers.gradleProperty("usbdacRuntimeVersion").orNull ?: error("Supply staged runtime version")
dependencies { implementation("dev.usbdac:usbdac-player-android-runtime:$runtimeVersion") }
