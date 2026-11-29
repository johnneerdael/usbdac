import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import java.nio.file.Files
import java.nio.file.StandardCopyOption
plugins { id("com.android.library") }
android {
 namespace="dev.usbdac.formats.sid"; compileSdk=36; ndkVersion="28.2.13676358"
 defaultConfig {
  minSdk=26; testInstrumentationRunner="androidx.test.runner.AndroidJUnitRunner"
  val abis=providers.gradleProperty("usbdac.abis").orElse("arm64-v8a,armeabi-v7a,x86_64,x86").get().split(',')
  ndk { abiFilters.addAll(abis) }; consumerProguardFiles("consumer-rules.pro")
  externalNativeBuild { cmake { arguments+=listOf("-DUSBDAC_SID_ROOT=${layout.buildDirectory.dir("sid").get().asFile}","-DANDROID_STL=c++_shared") } }
 }
 externalNativeBuild { cmake { path=file("src/main/cpp/CMakeLists.txt"); version="3.22.1" } }
 compileOptions { sourceCompatibility=JavaVersion.VERSION_17; targetCompatibility=JavaVersion.VERSION_17 }
 testOptions { unitTests.isReturnDefaultValues=true }
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17); languageVersion.set(KotlinVersion.KOTLIN_2_2); apiVersion.set(KotlinVersion.KOTLIN_2_2) } }
dependencies { api(project(":usbdac-formats-archive")); api(project(":usbdac-source-io")); testImplementation("junit:junit:4.13.2"); androidTestImplementation("androidx.test:runner:1.7.0"); androidTestImplementation("androidx.test.ext:junit:1.3.0") }
val sidAbis=providers.gradleProperty("usbdac.abis").orElse("arm64-v8a,armeabi-v7a,x86_64,x86").get().split(',')
val sidRoot=rootProject.projectDir.resolve("../native/sid")
val playerArchive=providers.gradleProperty("usbdac.sidPlayerArchive").orElse(providers.environmentVariable("USBDAC_SID_PLAYER_ARCHIVE")).orElse(sidRoot.resolve("upstream/libsidplayfp-3.1.2-no-mus.tar.gz").absolutePath)
val residArchive=providers.gradleProperty("usbdac.sidResidArchive").orElse(providers.environmentVariable("USBDAC_SID_RESID_ARCHIVE")).orElse(sidRoot.resolve("upstream/libresidfp-1.3.0.tar.gz").absolutePath)
val ndkRoot=androidComponents.sdkComponents.ndkDirectory
val sidTasks=sidAbis.map { abi -> tasks.register("buildSid${abi.replace('-', '_')}") {
 inputs.files(sidRoot.resolve("build-android.sh"),playerArchive.map { file(it) },residArchive.map { file(it) })
 val dest=layout.buildDirectory.dir("sid/$abi/install"); outputs.dir(dest)
 doLast {
  val parent=layout.buildDirectory.dir("sid/$abi").get().asFile; parent.mkdirs()
  val scratch=Files.createTempDirectory(parent.toPath(),"job-").toFile(); val work=scratch.resolve("work")
  val result=providers.exec { commandLine("sh",sidRoot.resolve("build-android.sh"),abi,ndkRoot.get().asFile,work,playerArchive.get(),residArchive.get()); isIgnoreExitValue=true }.result.get()
  check(result.exitValue==0) { "SID build failed; retained logs in $scratch" }
  val destination=dest.get().asFile; val backup=parent.resolve("previous-${scratch.name}")
  if(destination.exists()) Files.move(destination.toPath(),backup.toPath(),StandardCopyOption.ATOMIC_MOVE)
  try { Files.move(work.resolve("stage").toPath(),destination.toPath(),StandardCopyOption.ATOMIC_MOVE) }
  catch (failure: Exception) { if(backup.exists()) Files.move(backup.toPath(),destination.toPath(),StandardCopyOption.ATOMIC_MOVE); throw failure }
  backup.deleteRecursively(); scratch.deleteRecursively()
 }
} }
tasks.named("preBuild") { dependsOn(sidTasks) }
tasks.configureEach { if(name.startsWith("configureCMake")||name.startsWith("buildCMake")) dependsOn(sidTasks) }
