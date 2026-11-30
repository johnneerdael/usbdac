import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
plugins { id("com.android.library") }
android {
    namespace = "dev.usbdac.player.runtime"
    compileSdk = 36
    defaultConfig { minSdk = 26; consumerProguardFiles("consumer-rules.pro") }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    testOptions { unitTests.isReturnDefaultValues = true }
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17); languageVersion.set(KotlinVersion.KOTLIN_2_2); apiVersion.set(KotlinVersion.KOTLIN_2_2) } }
dependencies {
    api("androidx.media3:media3-datasource:1.11.1")
    implementation(project(":usbdac-player-core"))
    implementation(project(":usbdac-formats-essential"))
    api(project(":usbdac-formats-archive"))
    implementation(project(":usbdac-player"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    testImplementation("junit:junit:4.13.2")
}
