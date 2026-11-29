import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption

plugins { id("com.android.library") }

android {
    namespace = "dev.usbdac.soundfont.musescore"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    androidResources { noCompress += "sf2" }
}

abstract class PrepareSoundFont : DefaultTask() {
    @get:Input abstract val stagePath: Property<String>
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction fun prepare() {
        val inputPath = stagePath.get()
        require(inputPath.isNotEmpty()) { "Set -Pusbdac.specialistInputs to the verified offline stage" }
        val root = File(inputPath)
        require(root.isAbsolute && root.isDirectory) { "Specialist stage must be an absolute directory" }
        val dest = outputDirectory.get().asFile.resolve("usbdac/soundfonts")
        dest.mkdirs()
        fun copyVerified(source: File, target: File, expected: String, expectedSize: Long? = null) {
            require(source.isFile) { "Missing input: $source" }
            val temp = File.createTempFile(".soundfont-", ".tmp", target.parentFile)
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var count = 0L
                source.inputStream().buffered().use { input ->
                    temp.outputStream().buffered().use { out ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            digest.update(buffer, 0, n)
                            out.write(buffer, 0, n)
                            count += n
                        }
                    }
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                require(actual == expected && (expectedSize == null || count == expectedSize)) { "Input identity mismatch: $source" }
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally { temp.delete() }
        }
        copyVerified(root.resolve("inputs/MuseScore_General.sf2"), dest.resolve("MuseScore_General.sf2"), "ee51d2c4b1525e70f19a45909c4fd7a2e26d91d115fa89dbf5a6bc413d8b9bf3", 215614036L)
        val notices = mapOf(
            "MuseScore_General_License.md" to "5ad8d737e13c7f01f5b9674872a82a92b4ba253603e8ed14b9db12293550b4b9",
            "MuseScore_General_Readme.md" to "e4ee85d097cda49a7926ea73e59ea8b7bb90d6ad715f82d20c6bfddf5dcfeb4c",
            "MuseScore_General_Changelog.md" to "19fbda185cbe1492d2525b13ba882ad20fcdbbfa739622bc9edcaa899c46cdb4",
            "MuseScore_General_Sample_Sources.csv" to "cbec757614fa47d2ba71a2f1276bf010918261d94987cfb678352e9755e9bdd4",
            "VERSION" to "1f930dd1f133c1f97a94fe3acb8db34372cf4c01ffdb2b3ff4ca72f9494121e9"
        )
        notices.forEach { (name, hash) -> copyVerified(root.resolve("notices/$name"), dest.resolve(name), hash) }
        copyVerified(root.resolve("inventory.json"), dest.resolve("inventory.json"), "2e55149fbfe9ab4cd3493a380669efda90f28cd7b88d56badade76936451ae07")
        dest.resolve("manifest.json").writeText("{\"sha256\":\"ee51d2c4b1525e70f19a45909c4fd7a2e26d91d115fa89dbf5a6bc413d8b9bf3\",\"bytes\":215614036}\n")
    }
}
val stage = providers.gradleProperty("usbdac.specialistInputs").orElse(providers.environmentVariable("USBDAC_SPECIALIST_INPUTS"))
val prepareSoundFont = tasks.register<PrepareSoundFont>("prepareSoundFont") {
    stagePath.set(stage.orElse(""))
    inputs.files(stage.map { fileTree(it) })
    outputDirectory.set(layout.buildDirectory.dir("generated/soundfontAssets"))
}
androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(prepareSoundFont) { it.outputDirectory }
}
