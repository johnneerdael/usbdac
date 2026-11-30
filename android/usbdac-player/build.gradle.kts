import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins { id("com.android.library") }
android {
    namespace = "dev.usbdac.player.standard"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17); languageVersion.set(KotlinVersion.KOTLIN_2_2); apiVersion.set(KotlinVersion.KOTLIN_2_2) } }
dependencies {
    api(project(":usbdac-player-core"))
    api(project(":usbdac-formats-archive"))
    api(project(":usbdac-formats-specialist-gme"))
    api(project(":usbdac-formats-specialist-sid"))
    api(project(":usbdac-formats-specialist-vgmstream"))
    implementation(project(":usbdac-formats-specialist-openmpt"))
    api(project(":usbdac-formats-specialist-fluidsynth"))
    api(project(":usbdac-player-digital"))
    api(project(":usbdac-output-iec"))
    runtimeOnly("androidx.media3:media3-exoplayer-hls:1.11.1")
    runtimeOnly("androidx.media3:media3-exoplayer-dash:1.11.1")
    runtimeOnly("androidx.media3:media3-exoplayer-rtsp:1.11.1")
    runtimeOnly("androidx.media3:media3-exoplayer-smoothstreaming:1.11.1")
}
