import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins { id("com.android.library") }
android {
    namespace = "dev.usbdac.formats.essential"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        val abis = providers.gradleProperty("usbdac.abis").orElse("arm64-v8a,armeabi-v7a,x86_64,x86").get().split(',')
        ndk { abiFilters.addAll(abis) }
        externalNativeBuild { cmake { arguments += "-DUSBDAC_FFMPEG_ROOT=${layout.buildDirectory.dir("ffmpeg").get().asFile}" } }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    testOptions { unitTests.isReturnDefaultValues = true }
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17); languageVersion.set(KotlinVersion.KOTLIN_2_2); apiVersion.set(KotlinVersion.KOTLIN_2_2) } }
dependencies {
    api(project(":usbdac-player-core"))
    api(project(":usbdac-source-io"))
    testImplementation("junit:junit:4.13.2")
}

val ffmpegAbis = providers.gradleProperty("usbdac.abis").orElse("arm64-v8a,armeabi-v7a,x86_64,x86").get().split(',')
val ndkRoot = androidComponents.sdkComponents.ndkDirectory
val ffmpegTasks = ffmpegAbis.map { abi ->
    tasks.register<Exec>("buildFfmpeg${abi.replace('-', '_')}") {
        val root = rootProject.projectDir.resolve("../native/ffmpeg")
        inputs.files(fileTree(root))
        outputs.dir(layout.buildDirectory.dir("ffmpeg/$abi/install"))
        commandLine(root.resolve("build-android.sh"), abi, ndkRoot.get().asFile, layout.buildDirectory.dir("ffmpeg/$abi").get().asFile)
    }
}
tasks.named("preBuild") { dependsOn(ffmpegTasks) }
tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) {
        dependsOn(ffmpegTasks)
        inputs.files(fileTree(rootProject.projectDir.resolve("../native/musepack")))
    }
}
