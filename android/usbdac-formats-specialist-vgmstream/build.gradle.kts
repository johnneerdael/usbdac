import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.File
import java.security.MessageDigest

plugins { id("com.android.library") }
android {
    namespace = "dev.usbdac.formats.vgmstream"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        val abis = providers.gradleProperty("usbdac.abis").orElse("arm64-v8a,armeabi-v7a,x86_64,x86").get().split(',')
        ndk { abiFilters.addAll(abis) }
        consumerProguardFiles("consumer-rules.pro")
        externalNativeBuild { cmake { arguments += listOf("-DVGM_ANDROID_ROOT=${layout.buildDirectory.dir("vgmstream").get().asFile}", "-DANDROID_STL=c++_shared") } }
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
val vgmAbis = providers.gradleProperty("usbdac.abis").orElse("arm64-v8a,armeabi-v7a,x86_64,x86").get().split(',')
val archive = providers.gradleProperty("usbdac.vgmstreamArchive").orElse(providers.environmentVariable("USBDAC_VGMSTREAM_ARCHIVE"))
val sourceStage = providers.gradleProperty("usbdac.vgmstreamSource").orElse(providers.environmentVariable("USBDAC_VGMSTREAM_SOURCE"))
val ndkRoot = androidComponents.sdkComponents.ndkDirectory
val sdkRoot = androidComponents.sdkComponents.sdkDirectory
val buildCore = vgmAbis.map { abi ->
    tasks.register<Exec>("buildVgmstream${abi.replace('-', '_')}") {
        val root = rootProject.projectDir.resolve("../native/vgmstream")
        inputs.files(fileTree(root) { exclude("tests/**", "**/__pycache__/**", "**/*.pyc") })
        inputs.file(archive.map { file(it) })
        inputs.dir(sourceStage.map { file(it) })
        outputs.dir(layout.buildDirectory.dir("vgmstream/$abi/install"))
        doFirst { require(archive.isPresent && sourceStage.isPresent) { "Provide the verified private archive and prepared source stage" } }
        environment("CMAKE", sdkRoot.get().asFile.resolve("cmake/3.22.1/bin/cmake"))
        environment("NINJA", sdkRoot.get().asFile.resolve("cmake/3.22.1/bin/ninja"))
        commandLine("sh", root.resolve("build-android.sh"), abi, ndkRoot.get().asFile,
            archive.orElse("").get(), sourceStage.orElse("").get(), layout.buildDirectory.dir("vgmstream/$abi").get().asFile)
    }
}
abstract class StageVgmstreamPrivateReceipt : DefaultTask() {
    @get:Input abstract val abiNames: ListProperty<String>
    @get:Input abstract val modulePath: Property<String>
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val receiptInputs: ConfigurableFileCollection
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val bridgeInputs: ConfigurableFileCollection
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction fun stage() {
        val moduleRoot = File(modulePath.get())
        val records = abiNames.get().associateWith { abi ->
            val receipt = receiptInputs.files.single { it.parentFile.parentFile.name == abi }
            JsonSlurper().parse(receipt)
        }
        val hashes = bridgeInputs.files.sortedBy { it.path }.associate { file ->
            file.relativeTo(moduleRoot).invariantSeparatorsPath to MessageDigest.getInstance("SHA-256")
                .digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        val dest = outputDirectory.get().asFile
        dest.mkdirs()
        dest.resolve("vgmstream-build-receipt.json").writeText(
            JsonOutput.prettyPrint(JsonOutput.toJson(mapOf("distributionAllowed" to false, "abis" to records, "bridgeInputs" to hashes))) + "\n"
        )
    }
}
val privateReceipt = tasks.register<StageVgmstreamPrivateReceipt>("stageVgmstreamPrivateReceipt") {
    dependsOn(buildCore)
    abiNames.set(vgmAbis)
    modulePath.set(projectDir.absolutePath)
    receiptInputs.from(vgmAbis.map { layout.buildDirectory.file("vgmstream/$it/install/private-receipt.json") })
    bridgeInputs.from(files("build.gradle.kts", "consumer-rules.pro", "src/main/cpp/CMakeLists.txt",
        "src/main/cpp/vgmstream_jni.c", "src/main/cpp/exports.map", fileTree("src/main/kotlin")))
    outputDirectory.set(layout.buildDirectory.dir("generated/vgmstreamAssets"))
}
androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(privateReceipt) { it.outputDirectory }
}
tasks.named("preBuild") { dependsOn(buildCore, privateReceipt) }
tasks.configureEach { if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) dependsOn(buildCore) }
