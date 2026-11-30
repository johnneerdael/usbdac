import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import java.security.MessageDigest
import com.android.build.api.dsl.LibraryExtension
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication

// Plugin versions live here so both modules use the same ones.
plugins {
    id("com.android.library") version "9.1.0" apply false
    id("com.android.application") version "9.1.0" apply false
    id("org.jetbrains.kotlin.android") version "2.4.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.0" apply false
    id("org.jetbrains.dokka") version "2.3.0" apply false
}

// Packaging-only publications for the standard player's component modules.
// The standalone driver and Media3 adapter retain their existing publications.
// Parse the same ordered inventory as release staging and publication.
val releaseInventory = groovy.json.JsonSlurper().parse(
    rootProject.file("../.github/scripts/release_inventory.json")
) as Map<*, *>
require(releaseInventory["schema"] == 1) { "Unknown release inventory schema" }
val releaseModules = (releaseInventory["maven"] as List<*>).map { it as String }
require(releaseModules.size == releaseModules.toSet().size) { "Duplicate Maven release module" }
val playerPublications = releaseModules.toSet() - setOf("usbdac", "usbdac-media3")
require(playerPublications.all { findProject(":$it") != null }) { "Missing release module" }

subprojects {
    if (name in playerPublications) {
        pluginManager.withPlugin("com.android.library") {
            pluginManager.apply("maven-publish")
            group = providers.gradleProperty("GROUP").get()
            version = providers.gradleProperty("VERSION_NAME").get()
            extensions.configure<LibraryExtension> {
                publishing { singleVariant("release") { withSourcesJar() } }
            }
            extensions.configure<PublishingExtension> {
                publications.register<MavenPublication>("release") {
                    groupId = project.group.toString()
                    artifactId = project.name
                    version = project.version.toString()
                    afterEvaluate { from(components["release"]) }
                    pom {
                        name.set(project.name)
                        description.set("Android USB DAC playback component")
                        url.set("https://github.com/johnneerdael/android-usbdac")
                        licenses { license {
                            name.set("GNU General Public License, version 3 only")
                            url.set("https://www.gnu.org/licenses/gpl-3.0.html")
                        } }
                    }
                }
                repositories { maven {
                    name = "Staging"
                    url = uri(rootProject.layout.buildDirectory.dir("staging"))
                } }
            }
        }
    }
}

// Standard publication resolves exclusively from the preverified file repository.
// Capture the selected external artifact and variant identities for the release gate.
if (System.getenv("USBDAC_RELEASE_MAVEN") != null) {
    gradle.projectsEvaluated {
        tasks.register("attestReleaseResolution") {
            doLast {
                val rows = mutableListOf<Map<String, Any>>()
                allprojects.forEach { project ->
                    if (project.name in playerPublications + setOf("usbdac", "usbdac-media3")) {
                        listOf("releaseCompileClasspath", "releaseRuntimeClasspath").forEach { configName ->
                          val config = project.configurations.findByName(configName) ?: error("Missing $configName for ${project.name}")
                          config.incoming.artifacts.artifacts.forEach { artifact ->
                            val id = artifact.id.componentIdentifier
                            if (id is ModuleComponentIdentifier) {
                                val hash = MessageDigest.getInstance("SHA-256")
                                artifact.file.inputStream().use { input ->
                                    val bytes = ByteArray(65536)
                                    while (true) { val n = input.read(bytes); if (n < 0) break; hash.update(bytes, 0, n) }
                                }
                                val attrs = artifact.variant.attributes.keySet().associate { key ->
                                    key.name to artifact.variant.attributes.getAttribute(key).toString()
                                }.toSortedMap()
                                rows.add(mapOf("project" to project.name, "configuration" to config.name,
                                    "coordinate" to "${id.group}:${id.module}:${id.version}",
                                    "artifact" to artifact.file.name,
                                    "sha256" to hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) },
                                    "attributes" to attrs))
                            }
                          }
                        }
                    }
                }
                val sorted = rows.sortedWith(compareBy({ it["project"].toString() }, { it["configuration"].toString() },
                    { it["coordinate"].toString() }, { it["artifact"].toString() }, { it["attributes"].toString() }))
                layout.buildDirectory.file("release-resolution.json").get().asFile.writeText(groovy.json.JsonOutput.toJson(sorted))
            }
        }
    }
}
