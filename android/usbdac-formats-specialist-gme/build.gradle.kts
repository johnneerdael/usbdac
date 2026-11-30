import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins { id("com.android.library") }
android {
    namespace = "dev.usbdac.formats.gme"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        val abis = providers.gradleProperty("usbdac.abis").orElse("arm64-v8a,armeabi-v7a,x86_64,x86").get().split(',')
        ndk { abiFilters.addAll(abis) }
        consumerProguardFiles("consumer-rules.pro")
        externalNativeBuild { cmake { arguments += listOf("-DUSBDAC_GME_ROOT=${layout.buildDirectory.dir("gme").get().asFile}", "-DANDROID_STL=c++_shared") } }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    testOptions { unitTests.isReturnDefaultValues = true }
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17); languageVersion.set(KotlinVersion.KOTLIN_2_2); apiVersion.set(KotlinVersion.KOTLIN_2_2) } }
dependencies {
    api(project(":usbdac-formats-archive"))
    api(project(":usbdac-source-io"))
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
val gmeAbis = providers.gradleProperty("usbdac.abis").orElse("arm64-v8a,armeabi-v7a,x86_64,x86").get().split(',')
val archive = providers.gradleProperty("usbdac.gmeArchive").orElse(providers.environmentVariable("USBDAC_GME_ARCHIVE"))
val ndkRoot = androidComponents.sdkComponents.ndkDirectory
val sdkRoot = androidComponents.sdkComponents.sdkDirectory
val gmeTasks = gmeAbis.map { abi ->
    tasks.register<Exec>("buildGme${abi.replace('-', '_')}") {
        val root = rootProject.projectDir.resolve("../native/gme")
        inputs.files(root.resolve("build-android.sh"), root.resolve("CMakeLists.txt"), root.resolve("tools/stage_source.py"))
        inputs.file(archive.map { file(it) })
        outputs.dir(layout.buildDirectory.dir("gme/$abi/install"))
        doFirst { require(archive.isPresent) { "Set -Pusbdac.gmeArchive or USBDAC_GME_ARCHIVE to the verified release archive" } }
        environment("CMAKE", sdkRoot.get().asFile.resolve("cmake/3.22.1/bin/cmake"))
        environment("NINJA", sdkRoot.get().asFile.resolve("cmake/3.22.1/bin/ninja"))
        commandLine("sh", root.resolve("build-android.sh"), abi, ndkRoot.get().asFile, layout.buildDirectory.dir("gme/$abi").get().asFile, archive.orElse("").get())
    }
}
tasks.named("preBuild") { dependsOn(gmeTasks) }
tasks.configureEach { if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) dependsOn(gmeTasks) }
