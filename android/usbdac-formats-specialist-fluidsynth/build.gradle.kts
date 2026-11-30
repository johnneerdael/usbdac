import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.security.MessageDigest
import java.io.File
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins { id("com.android.library") }
android {
    namespace = "dev.usbdac.formats.fluidsynth"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    defaultConfig {
        minSdk = 26
        testApplicationId = "dev.usbdac.formats.fluidsynth.test"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        val abis = providers.gradleProperty("usbdac.abis").orElse("arm64-v8a,armeabi-v7a,x86_64,x86").get().split(',')
        ndk { abiFilters.addAll(abis) }
        consumerProguardFiles("consumer-rules.pro")
        externalNativeBuild { cmake { arguments += listOf("-DUSBDAC_FLUID_ROOT=${layout.buildDirectory.dir("fluidsynth").get().asFile}", "-DANDROID_STL=c++_shared") } }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    androidResources { noCompress += "sf2" }
    sourceSets.getByName("androidTest").assets.srcDir(layout.buildDirectory.dir("generated/androidTestAssets").get().asFile)
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    testOptions { unitTests.isReturnDefaultValues = true }
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17); languageVersion.set(KotlinVersion.KOTLIN_2_2); apiVersion.set(KotlinVersion.KOTLIN_2_2) } }
dependencies {
    api(project(":usbdac-soundfont-musescore"))
    api(project(":usbdac-formats-archive"))
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
val stage = providers.gradleProperty("usbdac.specialistInputs").orElse(providers.environmentVariable("USBDAC_SPECIALIST_INPUTS"))
val abis = providers.gradleProperty("usbdac.abis").orElse("arm64-v8a,armeabi-v7a,x86_64,x86").get().split(',')
val ndkRoot = androidComponents.sdkComponents.ndkDirectory
val sdkRoot = androidComponents.sdkComponents.sdkDirectory
val nativeRoot = rootProject.projectDir.resolve("../native/fluidsynth-android")
fun registerFluidBuild(abi: String, stock: Boolean) = tasks.register<Exec>(
    (if (stock) "buildFluidStockProbe" else "buildFluidSynth") + abi.replace('-', '_')
) {
    val suffix = if (stock) "$abi-stock" else abi
    inputs.property("specialistStage", stage.orElse(""))
    inputs.files(nativeRoot.resolve("build-android.sh"), nativeRoot.resolve("CMakeLists.txt"), nativeRoot.resolve("source-receipt.json"))
    inputs.files(stage.map { root ->
        listOf(file("$root/inputs/fluidsynth-cd8b576.tar.gz"), file("$root/inputs/gcem-012ae73.zip"), file("$root/patches/0001-private-scoped-loader.patch"))
    })
    outputs.file(layout.buildDirectory.file("fluidsynth/$suffix/build/fluid/src/libfluidsynth.a"))
    executable = "bash"
    doFirst {
        val stagePath = stage.orNull ?: error("Set -Pusbdac.specialistInputs to the offline verified stage")
        require(File(stagePath).isAbsolute && file(stagePath).isDirectory) { "Specialist stage must be an existing absolute directory" }
        val cmakeBin = sdkRoot.get().asFile.resolve("cmake/3.22.1/bin")
        environment("USBDAC_CMAKE", cmakeBin.resolve("cmake").absolutePath)
        environment("USBDAC_NINJA", cmakeBin.resolve("ninja").absolutePath)
        environment("USBDAC_SCOPED_STOCK_PROBE", if (stock) "1" else "0")
        setArgs(listOf(nativeRoot.resolve("build-android.sh").absolutePath, abi,
            ndkRoot.get().asFile.absolutePath, stagePath,
            layout.buildDirectory.dir("fluidsynth/$suffix").get().asFile.absolutePath))
    }
}
val builds = abis.map { registerFluidBuild(it, false) }
tasks.named("preBuild") { dependsOn(builds) }
tasks.configureEach { if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) dependsOn(builds) }
abstract class PrepareAcceptedMidi : DefaultTask() {
    @get:Input abstract val stagePath: Property<String>
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction fun prepare() {
        val inputPath = stagePath.get()
        require(inputPath.isNotEmpty()) { "Verified specialist input stage required" }
        val root = File(inputPath)
        require(root.isAbsolute && root.isDirectory) { "Verified specialist input stage required" }
        val items = mapOf(
            "midi/timeline.mid" to "82d799d22b19b18ffcbcde14b22cae8eb0a6bac5b2ce67d357c281c9f7ca68f8",
            "midi/fractional.mid" to "ee6e30117979f4dceefeda132372374a565a1b3136778bf57c3d1333397ea52d",
            "midi/manifest.json" to "2b1e98668c7d30f250decc018f6dcc656f4b8a4bbce08d900fa239ad4eb3a11a",
            "inventory.json" to "2e55149fbfe9ab4cd3493a380669efda90f28cd7b88d56badade76936451ae07"
        )
        val dest = outputDirectory.get().asFile.resolve("fluid-accepted").apply { mkdirs() }
        items.forEach { (name, hash) ->
            val source = root.resolve(name)
            val bytes = source.readBytes() // Accepted MIDI and inventory are bounded, small test inputs.
            val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
            require(actual == hash) { "Accepted test input identity mismatch: $name" }
            dest.resolve(source.name).writeBytes(bytes)
        }
    }
}
val prepareAcceptedMidi = tasks.register<PrepareAcceptedMidi>("prepareAcceptedMidi") {
    stagePath.set(stage.orElse(""))
    inputs.files(stage.map { fileTree(it) })
    outputDirectory.set(layout.buildDirectory.dir("generated/androidTestAssets"))
}
tasks.configureEach { if (name.contains("AndroidTest") && name.startsWith("merge") && name.endsWith("Assets")) dependsOn(prepareAcceptedMidi) }
// Unpatched static library is linked only into the debug canary probe.
val stockProbeBuilds = abis.map { registerFluidBuild(it, true) }
tasks.configureEach {
    if ((name.startsWith("configureCMake") || name.startsWith("buildCMake")) && name.contains("Debug")) dependsOn(stockProbeBuilds)
}
