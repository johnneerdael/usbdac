import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins { id("com.android.library") }
android {
    namespace = "dev.usbdac.player.iec"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        val abis = providers.gradleProperty("usbdac.abis").orElse("arm64-v8a,armeabi-v7a,x86_64,x86").get().split(',')
        ndk { abiFilters.addAll(abis) }
        externalNativeBuild { cmake { cppFlags += listOf("-std=c++17") } }
        consumerProguardFiles("consumer-rules.pro")
    }
    sourceSets.getByName("androidTest").assets.srcDir("../../native/iec/corpus")
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    testOptions { unitTests.isReturnDefaultValues = true }
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17); languageVersion.set(KotlinVersion.KOTLIN_2_2); apiVersion.set(KotlinVersion.KOTLIN_2_2) } }
dependencies {
    api(project(":usbdac-player-core"))
    implementation(project(":usbdac-player-digital"))
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
}
