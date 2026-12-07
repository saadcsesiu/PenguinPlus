import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.ZipFile
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  // alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

abstract class StageFfmpegCxxRuntimeTask : DefaultTask() {
  @get:Internal
  abstract val ndkDirectory: DirectoryProperty

  @get:OutputDirectory
  abstract val outputDirectory: DirectoryProperty

  @TaskAction
  fun stageRuntime() {
    val ndkRoot = ndkDirectory.get().asFile
    val prebuiltRoot = File(ndkRoot, "toolchains/llvm/prebuilt")
    val hostTag = when {
      System.getProperty("os.name").lowercase().contains("win") -> "windows-x86_64"
      System.getProperty("os.name").lowercase().contains("mac") -> "darwin-x86_64"
      else -> "linux-x86_64"
    }
    val toolchain = File(prebuiltRoot, hostTag).takeIf { it.isDirectory }
      ?: throw GradleException("Android NDK toolchain " + hostTag + " was not found.")
    val abiTriples = mapOf(
      "arm64-v8a" to "aarch64-linux-android",
      "armeabi-v7a" to "arm-linux-androideabi",
      "x86" to "i686-linux-android",
      "x86_64" to "x86_64-linux-android"
    )
    val outputRoot = outputDirectory.get().asFile
    outputRoot.deleteRecursively()
    abiTriples.forEach { (abi, triple) ->
      val source = File(toolchain, "sysroot/usr/lib/" + triple + "/libc++_shared.so")
      if (!source.isFile || source.length() == 0L) {
        throw GradleException("NDK libc++_shared.so is missing for ABI " + abi)
      }
      val destination = File(outputRoot, abi + "/libc++_shared.so")
      destination.parentFile.mkdirs()
      source.copyTo(destination, overwrite = true)
    }
    logger.lifecycle("Staged NDK libc++_shared.so for all supported ABIs.")
  }
}
abstract class SourceIdentityValueSource :
    ValueSource<String, SourceIdentityValueSource.Params> {
  interface Params : ValueSourceParameters {
    val rootDirPath: Property<String>
  }

  override fun obtain(): String {
    val rootDir = File(parameters.rootDirPath.get())
    val digest = MessageDigest.getInstance("SHA-256")
    var newestMtimeMillis = 0L

    val watchedRoots = listOf(
        File(rootDir, "app/src/main"),
        File(rootDir, "app/build.gradle.kts"),
        File(rootDir, "build.gradle.kts"),
        File(rootDir, "settings.gradle.kts"),
        File(rootDir, "gradle/libs.versions.toml"),
        File(rootDir, "gradle.properties"),
        File(rootDir, "metadata.json")
    )

    val filesToHash = mutableListOf<File>()
    watchedRoots.forEach { target ->
      if (target.isFile) {
        filesToHash.add(target)
      } else if (target.isDirectory) {
        target.walkTopDown()
            .filter { it.isFile }
            .forEach { filesToHash.add(it) }
      }
    }

    filesToHash.sortBy { it.relativeTo(rootDir).invariantSeparatorsPath }
    filesToHash.forEach { file ->
      val relPath = file.relativeTo(rootDir).invariantSeparatorsPath
      digest.update(relPath.toByteArray(Charsets.UTF_8))
      digest.update(0.toByte())
      val len = file.length()
      digest.update(len.toString().toByteArray(Charsets.UTF_8))
      digest.update(0.toByte())
      if (file.extension.lowercase() in setOf("kt", "kts", "xml", "json", "toml", "pro", "properties")) {
        digest.update(file.readBytes())
      } else {
        digest.update(file.lastModified().toString().toByteArray(Charsets.UTF_8))
      }
      if (file.lastModified() > newestMtimeMillis) {
        newestMtimeMillis = file.lastModified()
      }
    }

    val gitRev = resolveGitShortHead(rootDir)
    val treeHash = digest.digest().joinToString("") { "%02x".format(it) }.take(12)
    val sourceRevision = if (gitRev != null) "$gitRev-$treeHash" else "src-$treeHash"
    val effectiveInstant = if (newestMtimeMillis > 0L) Instant.ofEpochMilli(newestMtimeMillis) else Instant.EPOCH
    val timestampUtc = DateTimeFormatter.ISO_INSTANT.format(
        effectiveInstant.atOffset(ZoneOffset.UTC).toInstant()
    )
    return "$sourceRevision|$timestampUtc|$treeHash"
  }

  private fun resolveGitShortHead(rootDir: File): String? {
    val headFile = File(rootDir, ".git/HEAD")
    if (!headFile.isFile) return null
    val headText = headFile.readText().trim()
    if (headText.startsWith("ref:")) {
      val refPath = headText.removePrefix("ref:").trim()
      val refFile = File(rootDir, ".git/$refPath")
      if (refFile.isFile) {
        return refFile.readText().trim().take(7).ifBlank { null }
      }
      val packedRefs = File(rootDir, ".git/packed-refs")
      if (packedRefs.isFile) {
        val line = packedRefs.readLines().firstOrNull { !it.startsWith("#") && it.endsWith(" $refPath") }
        if (line != null) {
          return line.substringBefore(" ").trim().take(7).ifBlank { null }
        }
      }
      return null
    }
    return headText.take(7).ifBlank { null }
  }
}

abstract class GenerateBuildIdentityAssetTask : DefaultTask() {
  @get:Input abstract val applicationId: Property<String>
  @get:Input abstract val versionName: Property<String>
  @get:Input abstract val versionCode: Property<Int>
  @get:Input abstract val buildVariant: Property<String>
  @get:Input abstract val uniqueBuildId: Property<String>
  @get:Input abstract val sourceRevision: Property<String>
  @get:Input abstract val buildTimestampUtc: Property<String>

  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  @TaskAction
  fun generate() {
    val dir = outputDir.get().asFile
    dir.mkdirs()
    val payload = """
      {
        "applicationId": "${applicationId.get()}",
        "versionName": "${versionName.get()}",
        "versionCode": ${versionCode.get()},
        "buildVariant": "${buildVariant.get()}",
        "uniqueBuildId": "${uniqueBuildId.get()}",
        "sourceRevision": "${sourceRevision.get()}",
        "buildTimestampUtc": "${buildTimestampUtc.get()}"
      }
    """.trimIndent() + "\n"
    File(dir, "build_identity.json").writeText(payload, Charsets.UTF_8)
  }
}

abstract class VerifyDebugPreviewArtifactTask : DefaultTask() {
  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val apkFile: RegularFileProperty

  @get:InputFile
  @get:Optional
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val outputMetadataFile: RegularFileProperty

  @get:Input abstract val expectedApplicationId: Property<String>
  @get:Input abstract val expectedVersionName: Property<String>
  @get:Input abstract val expectedVersionCode: Property<Int>
  @get:Input abstract val expectedVariant: Property<String>
  @get:Input abstract val expectedUniqueBuildId: Property<String>
  @get:Input abstract val expectedSourceRevision: Property<String>
  @get:Input abstract val expectedBuildTimestampUtc: Property<String>
  @get:Input abstract val previewOutputsDirPath: Property<String>
  @get:Input abstract val identityReportPath: Property<String>

  @TaskAction
  fun verify() {
    val apk = apkFile.get().asFile
    if (!apk.isFile || apk.length() <= 0L) {
      throw GradleException("Missing or empty debug APK at ${apk.absolutePath}")
    }

    val embeddedJson = ZipFile(apk).use { zip ->
      val entry = zip.getEntry("assets/build_identity.json")
          ?: throw GradleException(
              "Stale or invalid APK: assets/build_identity.json missing in ${apk.absolutePath}. Run clean rebuild."
          )
      zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).readText()
    }

    val expectedAppId = expectedApplicationId.get()
    val expectedRev = expectedSourceRevision.get()
    val expectedBuildId = expectedUniqueBuildId.get()

    if (!embeddedJson.contains("\"applicationId\": \"$expectedAppId\"") ||
        !embeddedJson.contains("\"sourceRevision\": \"$expectedRev\"") ||
        !embeddedJson.contains("\"uniqueBuildId\": \"$expectedBuildId\"")) {
      throw GradleException(
          "STALE APK DETECTED at ${apk.absolutePath}!\n" +
              "Expected uniqueBuildId=$expectedBuildId, sourceRevision=$expectedRev.\n" +
              "Embedded APK identity:\n$embeddedJson\n" +
              "Run 'gradle :app:clean :app:assembleDebug' to rebuild cleanly."
      )
    }

    val metaFile = outputMetadataFile.orNull?.asFile
    if (metaFile != null && metaFile.isFile) {
      val metaText = metaFile.readText(Charsets.UTF_8)
      if (!metaText.contains("\"applicationId\": \"$expectedAppId\"") &&
          !metaText.contains("\"applicationId\":\"$expectedAppId\"")) {
        throw GradleException("output-metadata.json applicationId mismatch in ${metaFile.absolutePath}")
      }
    }

    val sha256 = MessageDigest.getInstance("SHA-256").let { md ->
      apk.inputStream().use { input ->
        val buf = ByteArray(64 * 1024)
        var read = input.read(buf)
        while (read > 0) {
          md.update(buf, 0, read)
          read = input.read(buf)
        }
      }
      md.digest().joinToString("") { "%02x".format(it) }
    }

    val reportPayload = """
      {
        "applicationId": "$expectedAppId",
        "versionName": "${expectedVersionName.get()}",
        "versionCode": ${expectedVersionCode.get()},
        "buildVariant": "${expectedVariant.get()}",
        "uniqueBuildId": "$expectedBuildId",
        "sourceRevision": "$expectedRev",
        "buildTimestampUtc": "${expectedBuildTimestampUtc.get()}",
        "apkPath": "${apk.absolutePath.replace("\\", "/")}",
        "apkSizeBytes": ${apk.length()},
        "apkSha256": "$sha256"
      }
    """.trimIndent() + "\n"

    val reportFile = File(identityReportPath.get())
    reportFile.parentFile?.mkdirs()
    reportFile.writeText(reportPayload, Charsets.UTF_8)

    val previewDir = File(previewOutputsDirPath.get())
    if (previewDir.isDirectory) {
      val stagedApk = File(previewDir, "app-debug.apk")
      val stagedTemp = File(previewDir, "app-debug.apk.tmp")
      apk.copyTo(stagedTemp, overwrite = true)
      if (stagedApk.exists()) stagedApk.delete()
      if (!stagedTemp.renameTo(stagedApk)) {
        apk.copyTo(stagedApk, overwrite = true)
        stagedTemp.delete()
      }
      File(previewDir, "build-identity.json").writeText(reportPayload, Charsets.UTF_8)
    }

    logger.lifecycle(
        "Penguin Plus+ build identity verified: id=$expectedBuildId rev=$expectedRev sha256=${sha256.take(12)} size=${apk.length()}"
    )
  }
}

val sourceIdentityProvider = providers.of(SourceIdentityValueSource::class.java) {
  parameters.rootDirPath.set(rootProject.projectDir.absolutePath)
}
val identityParts = sourceIdentityProvider.get().split("|")
val computedSourceRevision = identityParts.getOrElse(0) { "src-unknown" }
val computedBuildTimestampUtc = identityParts.getOrElse(1) { "1970-01-01T00:00:00Z" }
val computedShortHash = identityParts.getOrElse(2) { "00000000" }.take(8)

val appIdValue = "com.aistudio.penguinplus.dwnldr"
val appVersionCode = 5
val appVersionName = "1.3.1"

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }
  // FFmpeg 0.18.1 requires the shared C++ runtime for its bundled native libraries.
  ndkVersion = "28.2.13676358"

  defaultConfig {
    applicationId = appIdValue
    minSdk = 24
    targetSdk = 36
    versionCode = appVersionCode
    versionName = appVersionName

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    buildConfigField("String", "SOURCE_REVISION", "\"$computedSourceRevision\"")
    buildConfigField("String", "BUILD_TIMESTAMP_UTC", "\"$computedBuildTimestampUtc\"")
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
      buildConfigField("String", "BUILD_VARIANT", "\"release\"")
      buildConfigField(
          "String",
          "UNIQUE_BUILD_ID",
          "\"penguin-$appVersionName-c$appVersionCode-release-$computedShortHash\""
      )
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
      buildConfigField("String", "BUILD_VARIANT", "\"debug\"")
      buildConfigField(
          "String",
          "UNIQUE_BUILD_ID",
          "\"penguin-$appVersionName-c$appVersionCode-debug-$computedShortHash\""
      )
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
  packaging {
    jniLibs {
      useLegacyPackaging = true
    }
  }
}

androidComponents {
  onVariants { variant ->
    val capVariant = variant.name.replaceFirstChar { it.uppercase() }
    val ffmpegCxxTask = tasks.register<StageFfmpegCxxRuntimeTask>("stage${capVariant}FfmpegCxxRuntime") {
      ndkDirectory.set(androidComponents.sdkComponents.ndkDirectory)
      outputDirectory.set(layout.buildDirectory.dir("generated/jniLibs/ffmpeg-cxx-runtime/${variant.name}"))
    }
    variant.sources.jniLibs?.addGeneratedSourceDirectory(
      ffmpegCxxTask,
      StageFfmpegCxxRuntimeTask::outputDirectory
    )
    val uniqueId = "penguin-$appVersionName-c$appVersionCode-${variant.name}-$computedShortHash"
    val assetTask = tasks.register<GenerateBuildIdentityAssetTask>(
        "generate${capVariant}BuildIdentityAsset"
    ) {
      applicationId.set(appIdValue)
      versionName.set(appVersionName)
      versionCode.set(appVersionCode)
      buildVariant.set(variant.name)
      uniqueBuildId.set(uniqueId)
      sourceRevision.set(computedSourceRevision)
      buildTimestampUtc.set(computedBuildTimestampUtc)
    }
    variant.sources.assets?.addGeneratedSourceDirectory(
        assetTask,
        GenerateBuildIdentityAssetTask::outputDir
    )
  }
}

val debugUniqueId = "penguin-$appVersionName-c$appVersionCode-debug-$computedShortHash"

val verifyDebugPreview by tasks.registering(VerifyDebugPreviewArtifactTask::class) {
  group = "verification"
  description = "Verifies debug APK build identity matches current workspace source and syncs preview output."
  apkFile.set(layout.buildDirectory.file("outputs/apk/debug/app-debug.apk"))
  outputMetadataFile.set(layout.buildDirectory.file("outputs/apk/debug/output-metadata.json"))
  expectedApplicationId.set(appIdValue)
  expectedVersionName.set(appVersionName)
  expectedVersionCode.set(appVersionCode)
  expectedVariant.set("debug")
  expectedUniqueBuildId.set(debugUniqueId)
  expectedSourceRevision.set(computedSourceRevision)
  expectedBuildTimestampUtc.set(computedBuildTimestampUtc)
  previewOutputsDirPath.set(File(rootProject.projectDir, ".build-outputs").absolutePath)
  identityReportPath.set(layout.buildDirectory.file("outputs/apk/debug/build-identity.json").get().asFile.absolutePath)
}

tasks.register("printSourceBuildIdentity") {
  group = "verification"
  description = "Prints current workspace source/build identity metadata as JSON."
  val outText = """
    {
      "applicationId": "$appIdValue",
      "versionName": "$appVersionName",
      "versionCode": $appVersionCode,
      "buildVariant": "debug",
      "uniqueBuildId": "$debugUniqueId",
      "sourceRevision": "$computedSourceRevision",
      "buildTimestampUtc": "$computedBuildTimestampUtc"
    }
  """.trimIndent()
  doLast {
    println(outText)
  }
}

tasks.matching { it.name == "assembleDebug" }.configureEach {
  finalizedBy(verifyDebugPreview)
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  implementation(platform(libs.androidx.compose.bom))
  // implementation(platform(libs.firebase.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  // implementation(libs.androidx.camera.camera2)
  // implementation(libs.androidx.camera.core)
  // implementation(libs.androidx.camera.lifecycle)
  // implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  // implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  // implementation(libs.androidx.navigation.compose)
  // implementation(libs.androidx.room.ktx)
  // implementation(libs.androidx.room.runtime)
  implementation(libs.coil.compose)
  // implementation(libs.converter.moshi)
  // implementation(libs.firebase.ai)
  // Uncomment to use Firestore:
  // implementation(libs.firebase.firestore)

  // Uncomment ALL FOUR of the following dependencies together to use Firebase Auth and Google
  // Sign-In via Credential Manager:
  // implementation(libs.firebase.auth)
  // implementation(libs.androidx.credentials)
  // implementation(libs.androidx.credentials.play.services)
  // implementation(libs.googleid)
  // implementation(libs.firebase.appcheck.recaptcha)
  // implementation(libs.firebase.appcheck.debug)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  // implementation(libs.logging.interceptor)
  // implementation(libs.moshi.kotlin)
  implementation(libs.okhttp)
  implementation(libs.youtubedl.library)
  implementation(libs.youtubedl.ffmpeg)
  implementation(libs.androidx.webkit)
  // implementation(libs.play.services.location)
  // implementation(libs.retrofit)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  // "ksp"(libs.androidx.room.compiler)
  // "ksp"(libs.moshi.kotlin.codegen)
}
