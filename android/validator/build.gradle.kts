import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import javax.inject.Inject
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}
val validatorVersionName = providers.gradleProperty("VERSION_NAME").get()
// 0.1.21 -> 1021: every release installs over the previous one.
val validatorVersionCode = validatorVersionName.substringBefore('-').split('.').map(String::toInt)
    .let { (major, minor, patch) -> major * 1_000_000 + minor * 1_000 + patch }
// Release builds sign with one pinned key, supplied by CI from repository
// secrets, so an installed validator upgrades in place. Without it, the
// machine's own debug key is used.
val pinnedKeystore = providers.environmentVariable("VALIDATOR_KEYSTORE").orNull
android {
    namespace = "dev.usbdac.validator"
    compileSdk = 36
    buildFeatures { aidl = true; compose = true; buildConfig = true }
    testOptions { unitTests.isReturnDefaultValues = true }
    defaultConfig { applicationId = "dev.usbdac.validator"; minSdk = 26; targetSdk = 34; versionCode = validatorVersionCode; versionName = validatorVersionName }
    if (pinnedKeystore != null) {
        val password = providers.environmentVariable("VALIDATOR_KEYSTORE_PASSWORD").get()
        val pinned = signingConfigs.create("pinned") {
            storeFile = file(pinnedKeystore)
            storePassword = password
            keyAlias = "usbdac-validator"
            keyPassword = password
        }
        buildTypes.getByName("debug").signingConfig = pinned
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }
dependencies {
    implementation(project(":usbdac"))
    implementation(project(":usbdac-media3"))
    implementation(project(":usbdac-player-core"))
    implementation(project(":usbdac-formats-essential"))
    implementation(project(":usbdac-formats-archive"))
    implementation(project(":usbdac-formats-specialist-openmpt"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.13.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}

// Import the exact analytical native corpus owned by the essential module; do not regenerate it here.
abstract class ImportNativeCorpus @Inject constructor(private val files: FileSystemOperations) : DefaultTask() {
    @get:InputDirectory abstract val sourceDirectory: DirectoryProperty
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction fun importCorpus() {
        files.sync {
            from(sourceDirectory.dir("expanded")) {
                into("native-corpus/expanded")
                include("*.flac", "*.m4af", "*.caff", "*.pcm", "provenance.json", "native-cases.json")
            }
            from(sourceDirectory) {
                into("native-corpus/special")
                include("flac32-no-seektable.flac", "flac32-reference.pcm", "flac32-provenance.txt")
            }
            into(outputDirectory)
        }
    }
}

val importNativeCorpus = tasks.register<ImportNativeCorpus>("importNativeCorpus") {
    sourceDirectory.set(project(":usbdac-formats-essential").layout.projectDirectory.dir("src/test/resources"))
    outputDirectory.set(layout.buildDirectory.dir("generated/native-corpus-assets"))
}
androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(importNativeCorpus) { it.outputDirectory }
}

// Import only the reviewed WavPack vectors, verifying the canonical source manifest
// and every selected file. Export a redacted mapping; the source manifest contains
// host build paths and must never be bundled into a report.
abstract class ImportWavPackCorpus @Inject constructor(private val files: FileSystemOperations) : DefaultTask() {
    @get:InputDirectory abstract val sourceDirectory: DirectoryProperty
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction fun importCorpus() {
        val source = sourceDirectory.get().asFile
        val manifest = source.resolve("manifest.json").readBytes()
        fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        check(digest(manifest) == "1a7b9388c629d25d533e3eda69cc1905468f24b566ef8bfcad62e5b17336a611")
        @Suppress("UNCHECKED_CAST")
        val parsed = groovy.json.JsonSlurper().parseText(manifest.toString(Charsets.UTF_8)) as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val hashes = parsed["files"] as Map<String, String>
        val names = listOf("i16", "i24", "i32", "f32").flatMap { stem ->
            listOf("$stem-pure.wv", "$stem.wv", "$stem.wvc", "$stem.s32", "$stem-alternate.wvc",
                "$stem-alternate.s32", "$stem-alternate.wv", "$stem-truncated-first.wvc", "$stem-truncated-last.wvc", "$stem-late-corrupt.wvc")
        }
        val entries = names.associateWith { name ->
            val file = source.resolve(name)
            check(file.isFile && file.length() in 1..(1024 * 1024))
            val hash = digest(file.readBytes())
            check(hash == hashes[name]) { "WavPack corpus asset checksum mismatch: $name" }
            mapOf("sha256" to hash, "bytes" to file.length())
        }
        val dest = outputDirectory.get().asFile
        files.sync { from(source) { into("wavpack-corpus"); include(names) }; into(dest) }
        val redacted = mapOf("schema_version" to 1, "corpus_id" to "wavpack-5.9.0-corrected-host-v1",
            "source_manifest_sha256" to digest(manifest), "license" to "CC0-1.0 synthetic original samples",
            "encoder" to "WavPack 5.9.0", "source_revision" to "5803634a030e2a11dba602ba057b89cc34486c67",
            "files" to entries)
        dest.resolve("wavpack-corpus/verified-assets.json").writeText(groovy.json.JsonOutput.toJson(redacted))
    }
}
val importWavPackCorpus = tasks.register<ImportWavPackCorpus>("importWavPackCorpus") {
    sourceDirectory.set(rootProject.layout.projectDirectory.dir("../native/wavpack/corpus"))
    outputDirectory.set(layout.buildDirectory.dir("generated/wavpack-corpus-assets"))
}
androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(importWavPackCorpus) { it.outputDirectory }
}

abstract class ImportStockProbe @Inject constructor(private val files: FileSystemOperations) : DefaultTask() {
    @get:org.gradle.api.tasks.InputFile abstract val sourceFile: org.gradle.api.file.RegularFileProperty
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty
    @TaskAction fun importProbe() {
        val input = sourceFile.get().asFile
        val hash = MessageDigest.getInstance("SHA-256").digest(input.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        check(hash == "ba7118d0806960fa7b24a8be0688f829e32f1ac94e5e44d8428dd7fdeb40be8d")
        files.sync { from(input) { into("wavpack-corpus"); rename { "stock-probe.mp3" } }; into(outputDirectory) }
    }
}
val importStockProbe = tasks.register<ImportStockProbe>("importStockProbe") {
    sourceFile.set(rootProject.layout.projectDirectory.file("media3-example/src/debug/assets/probe.mp3"))
    outputDirectory.set(layout.buildDirectory.dir("generated/wavpack-stock-probe"))
}
androidComponents.onVariants { variant -> variant.sources.assets?.addGeneratedSourceDirectory(importStockProbe) { it.outputDirectory } }

/** Imported host PCM is labeled same-lineage; the authored event ledger is independent. */
abstract class ImportOpenMptCorpus @Inject constructor(private val files: FileSystemOperations,
    private val exec: org.gradle.process.ExecOperations) : DefaultTask() {
    @get:InputDirectory abstract val sourceDirectory: DirectoryProperty
    @get:org.gradle.api.tasks.InputFile abstract val ordinaryAuthor: org.gradle.api.file.RegularFileProperty
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty
    @TaskAction fun importCorpus() {
        val source = sourceDirectory.get().asFile
        fun sha(file: java.io.File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }
        val hashes = mapOf(
            "manifest.json" to "76dba34ccc12cf5dc070920fc198eb1fb5d3734131c4225c7f511bf15019e430",
            "cc0-mod-simple.mod" to "5893e382c11bfd11e0752e6a764b18fc8bb340f605c0474b77a65f67036b418c",
            "cc0-xm-simple.xm" to "3bb4d088a2d8264d8b52cdaf7660c7c6bf0e7753b519a7a048c43fc9302c75a2",
            "cc0-it-simple.it" to "6a54aac7076f2666bea16a436e1d9a878786ed7ed60959b10c685141b4430f84",
            "cc0-mod-simple.host-render.f32" to "f478853da2809f85499a4232e3b2710d3bd805170918b6958eda99693207dde1",
            "cc0-xm-simple.host-render.f32" to "4d8e3083081ea871eea0c0b99549179571a9a0a44a79e766847733e64c79ac98",
            "cc0-it-simple.host-render.f32" to "6025c0f16a144b69e3bab34496f96640325cc4f5bbe6f98bbe66541c8cbba9dc",
            "cc0-mod-plain.mod" to "dc8de8c59a3c24ca20d0d21f3e82a9b1935fee181c163688fdc5d55417ad6d9b",
            "cc0-xm-loop.xm" to "c7bf07805b53823e4d09b7c30d9f1dad971d2147671e7fdf3ac53d8ecb3b6c6b",
            "cc0-it-jump.it" to "95b1a95b68b704c8c6d875c1bae9f6f9aba00aeb52ab41f3e2e712d95c9d9ea7",
        )
        hashes.forEach { (name, expected) -> check(sha(source.resolve(name)) == expected) { "OpenMPT corpus identity mismatch: $name" } }
        val out = outputDirectory.get().asFile
        files.sync { from(source) { into("openmpt-corpus"); include(hashes.keys) }; into(out) }
        val generated = out.resolve("openmpt-corpus/ordinary")
        exec.exec { commandLine("python3", ordinaryAuthor.get().asFile, generated) }.assertNormalExitValue()
        out.resolve("openmpt-corpus/verified-assets.json").writeText(groovy.json.JsonOutput.toJson(mapOf(
            "schema_version" to 1, "source_manifest_sha256" to hashes.getValue("manifest.json"),
            "settings_sha256" to "ff694e4327ac657061b6b8003fca7465f4e216167525d1880a158b6315844c11",
            "reference_kind" to "same_lineage_host_render", "license" to "CC0-1.0", "files" to hashes)))
    }
}
val importOpenMptCorpus = tasks.register<ImportOpenMptCorpus>("importOpenMptCorpus") {
    sourceDirectory.set(rootProject.layout.projectDirectory.dir("../native/openmpt-host/corpus"))
    ordinaryAuthor.set(rootProject.layout.projectDirectory.file("../native/openmpt-host/tools/author_ordinary_mod.py"))
    outputDirectory.set(layout.buildDirectory.dir("generated/openmpt-corpus-assets"))
}
androidComponents.onVariants { variant -> variant.sources.assets?.addGeneratedSourceDirectory(importOpenMptCorpus) { it.outputDirectory } }
