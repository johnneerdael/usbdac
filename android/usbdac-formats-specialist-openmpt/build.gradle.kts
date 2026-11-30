import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins { id("com.android.library") }
android {
    namespace = "dev.usbdac.formats.openmpt"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    defaultConfig {
        minSdk = 26
        val abis = providers.gradleProperty("usbdac.abis").orElse("arm64-v8a,armeabi-v7a,x86_64,x86").get().split(',')
        ndk { abiFilters.addAll(abis) }
        consumerProguardFiles("consumer-rules.pro")
        externalNativeBuild { cmake { arguments += listOf("-DUSBDAC_OPENMPT_ROOT=${layout.buildDirectory.dir("openmpt").get().asFile}", "-DANDROID_STL=c++_shared") } }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    testOptions { unitTests.isReturnDefaultValues = true }
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17); languageVersion.set(KotlinVersion.KOTLIN_2_2); apiVersion.set(KotlinVersion.KOTLIN_2_2) } }
dependencies { api(project(":usbdac-formats-archive")); testImplementation("junit:junit:4.13.2") }
val openmptAbis = providers.gradleProperty("usbdac.abis").orElse("arm64-v8a,armeabi-v7a,x86_64,x86").get().split(',')
val ndkRoot = androidComponents.sdkComponents.ndkDirectory
val openmptTasks = openmptAbis.map { abi ->
    tasks.register<Exec>("buildOpenMpt${abi.replace('-', '_')}") {
        val root = rootProject.projectDir.resolve("../native/openmpt-host")
        inputs.files(root.resolve("build-android.sh"), root.resolve("vendor/libopenmpt-0.8.10+release.makefile.tar.gz"))
        outputs.dir(layout.buildDirectory.dir("openmpt/$abi/install"))
        commandLine("sh", root.resolve("build-android.sh"), abi, ndkRoot.get().asFile, layout.buildDirectory.dir("openmpt/$abi").get().asFile)
    }
}
tasks.named("preBuild") { dependsOn(openmptTasks) }
tasks.configureEach { if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) dependsOn(openmptTasks) }
