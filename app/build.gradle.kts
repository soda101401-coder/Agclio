import groovy.json.JsonSlurper
import java.io.File
import java.security.MessageDigest

val versionFile = rootProject.file("version.json")
val parsedVersion = if (versionFile.exists()) {
    @Suppress("UNCHECKED_CAST")
    JsonSlurper().parseText(versionFile.readText()) as Map<String, Any>
} else {
    mapOf("version_code" to 1, "version_name" to "1.0.0")
}

val appVersionCode = (parsedVersion["version_code"] as? Number)?.toInt() ?: 1
val appVersionName = (parsedVersion["version_name"] as? String) ?: "1.0.0"

// The IDE bridge (Go) reports the same version as the app: its build embeds a copy of version.json, refreshed here on
// each time the bridge needs to build.
val syncBridgeVersion by tasks.registering(Copy::class) {
    from(versionFile)
    into(rootProject.file("agy_ide_bridge/pkg/buildinfo"))
}

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
}

// The CPU the APK is built for. The normal build is arm64 (phones); `-Pabi=x86_64` makes the x86_64 one (emulators,
// Intel/AMD Chromebooks). The local environment has to match it: the bridge (GOARCH), the bundled glibc
// (src/abi/<abi>/assets) and the native libraries packaged.
val targetAbi = (findProperty("abi") as String?)?.trim()?.ifEmpty { null } ?: "arm64"
require(targetAbi == "arm64" || targetAbi == "x86_64") { "-Pabi must be arm64 or x86_64, not $targetAbi" }
val isX86 = targetAbi == "x86_64"
val isolatedRuntimePreview = findProperty("isolatedRuntimePreview") == "true"
// The formal ARM64 package uses the locked enhanced source bundle. Legacy
// deb input remains an explicit historical debug option, never a fallback.
val prootProfile = providers.gradleProperty("prootProfile").orElse(if (isX86) "stable" else "enhanced").get()
require(prootProfile in setOf("stable", "upstream", "enhanced")) { "Unknown PRoot profile: $prootProfile" }
val prootCandidatePath = providers.gradleProperty("prootCandidateDir").orNull
val prootCandidateDigest = providers.gradleProperty("prootProvenanceSha256").orNull
val prootCandidateDir = prootCandidatePath?.let { path ->
    require(!isX86 && prootProfile != "stable" && File(path).isAbsolute &&
        prootCandidateDigest?.matches(Regex("[0-9a-f]{64}")) == true) {
        "Specify an absolute source bundle and its recorded provenance SHA-256"
    }
    File(path).canonicalFile.also { directory ->
        require(directory.isDirectory && !directory.toPath().startsWith(rootProject.projectDir.canonicalFile.toPath())) {
            "Use an existing external source bundle"
        }
    }
}
require((prootCandidatePath == null) == (prootCandidateDigest == null)) { "PRoot bundle and provenance must be supplied together" }
val prootInputDir = prootCandidateDir ?: layout.buildDirectory.get().asFile.resolve(
    if (prootProfile == "stable") "proot" else "proot-source-not-staged")
val verifyProotCandidate = if (!isX86 && prootProfile != "stable") {
    tasks.register<Exec>("verifyProotCandidate") {
        doFirst {
            require(prootCandidateDir != null) { "Build and stage the locked PRoot source bundle; no deb fallback" }
        }
        commandLine("python3", rootProject.file("scripts/verify-proot-bundle.py").absolutePath,
            prootInputDir.absolutePath, "--profile", prootProfile, "--provenance-sha256", prootCandidateDigest.orEmpty())
    }
} else null
if (!isX86) {
    tasks.configureEach {
        if (name in setOf("preDebugBuild", "preReleaseBuild", "mergeDebugJniLibFolders", "mergeDebugNativeLibs",
                "mergeDebugAssets", "mergeReleaseJniLibFolders", "mergeReleaseNativeLibs", "mergeReleaseAssets")) {
            verifyProotCandidate?.let { dependsOn(it) }
            if (name.contains("Release")) doFirst {
                require(prootProfile == "enhanced" && prootCandidateDir != null) {
                    "Formal ARM64 release requires the locked enhanced PRoot source bundle"
                }
            }
        }
    }
}
val rustRuntimeJniDir = providers.gradleProperty("rustRuntimeJniDir").orNull?.let { path ->
    rootProject.file(path).also { directory ->
        require(!isX86 && directory.resolve("arm64-v8a/libagclio_runtime_core.so").isFile) {
            "-PrustRuntimeJniDir requires a built ARM64 runtime core"
        }
    }
}

val rustCodexPackaged = rustRuntimeJniDir?.resolve("arm64-v8a/libagclio_local_bridge.so")?.isFile == true
// The Cloud helper has its own upstream toolchain and release gate.
val requireNativeCodexCloud = providers.gradleProperty("requireNativeCodexCloud").orElse("false").get().toBooleanStrict()
require(!requireNativeCodexCloud || (rustCodexPackaged &&
    rustRuntimeJniDir?.resolve("arm64-v8a/libagclio_codex_cloud.so")?.isFile == true)) {
    "-PrequireNativeCodexCloud=true requires the built ARM64 runtime core, local bridge and native Codex Cloud helper"
}

// One shared release keystore for CI and every local/agent checkout: an APK can only upgrade over the one
// already installed when both the applicationId and the signing certificate match. Resolution order:
// $ANTIGEM_KEYSTORE (absolute path, see docs/SIGNING.md), then app/release.jks.
// Defined outside android {} and kept as a plain path so the configuration cache can serialise it.
// Release cannot silently omit native services. Debug/IDE configuration remains usable.
if (!isX86) {
    tasks.configureEach {
        if (name == "preReleaseBuild") doFirst {
            require(rustCodexPackaged &&
                rustRuntimeJniDir?.resolve("arm64-v8a/libagclio_codex_cloud.so")?.isFile == true) {
                "Formal ARM64 release requires Rust Runtime, Rust Local Bridge and Codex Cloud"
            }
            require(layout.buildDirectory.get().asFile.resolve("crest/jniLibs/arm64-v8a/libcrest_chroot.so").isFile) {
                "Formal ARM64 release requires the pinned Crest launcher"
            }
        }
    }
}
val releaseKeystorePath = System.getenv("ANTIGEM_KEYSTORE")?.trim()?.takeIf { it.isNotEmpty() }
    ?: file("release.jks").absolutePath

// The rooted Ubuntu chroot runs a Linux build of the bridge (~4 MB), so the normal arm64 release leaves it out and the
// chroot one carries it: `-Pchroot=true` (AntiGem-v<version>-chroot.apk). The x86_64 APK always has it (there is one
// x86_64 APK). Without the flag debug builds have it and release builds don't; `-Pchroot=false` leaves it out of debug
// builds too (to see the normal build's "Get the chroot build" page).
val chrootProp = (findProperty("chroot") as String?)?.trim()?.lowercase()?.ifEmpty { null }
require(chrootProp == null || chrootProp == "true" || chrootProp == "false") { "-Pchroot must be true or false, not $chrootProp" }
fun hasChroot(buildType: String): Boolean = isX86 || when (chrootProp) {
    "true" -> true
    "false" -> false
    else -> buildType == "debug"
}
// the APK's name suffix in a release: the in-app updater downloads the file of its own kind
val apkSuffix = when {
    isX86 -> "-x86_64"
    chrootProp == "true" -> "-chroot"
    else -> ""
}
android {
    namespace = "ai.antigem"
    compileSdk = 37
    compileSdkMinor = 1
    defaultConfig {
        applicationId = "ai.antigcn"
        minSdk = 37
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        targetSdk = 28
        versionCode = appVersionCode
        versionName = appVersionName
        // Package only the 64-bit ABI matching this APK and its local runtime.
        ndk {
            abiFilters += if (isX86) listOf("x86_64") else listOf("arm64-v8a")
        }
        buildConfigField("String", "TARGET_ABI", "\"$targetAbi\"")
        // "", "-chroot" or "-x86_64": the release file the in-app updater downloads (AntiGem-v<version><suffix>.apk)
        buildConfigField("String", "APK_SUFFIX", "\"$apkSuffix\"")
    }

    // the glibc runtime of this build's CPU (assets/glibc-min-<abi>.tar.xz)
    sourceSets.getByName("main").assets.srcDir("src/abi/$targetAbi/assets")
    if (!isX86) {
        sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.get().asFile.resolve("crest/jniLibs"))
        sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.get().asFile.resolve("crest/assets"))
        sourceSets.getByName("main").jniLibs.srcDir(prootInputDir.resolve("jniLibs"))
        sourceSets.getByName("main").assets.srcDir(prootInputDir.resolve("assets"))
    }


    rustRuntimeJniDir?.let { sourceSets.getByName("main").jniLibs.srcDir(it) }

    signingConfigs {
        create("release") {
            // Always point at the shared keystore: when it is missing, AGP fails at validateSigningRelease with
            // "Keystore file ... not found" instead of quietly signing with something else.
            storeFile = file(releaseKeystorePath)
            storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD") ?: "UNCONFIGURED"
            keyAlias = System.getenv("RELEASE_KEY_ALIAS") ?: "antigem"
            keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
                ?: System.getenv("RELEASE_KEYSTORE_PASSWORD") ?: "UNCONFIGURED"
        }
    }

    // Local ports differ per app so they can all run side by side: the old com.termux build uses 1234/1235/8765,
    // official (ai.antigem) 1236/1237/8767, zh-CN release (ai.antigcn) 1240/1241/8769, debug (ai.antidev, see androidComponents below) 1238/1239/8768
    buildTypes {
        debug {
            buildConfigField("int", "BRIDGE_PORT", if (isolatedRuntimePreview) "25380" else "1238")
            buildConfigField("int", "HUB_PORT", if (isolatedRuntimePreview) "25381" else "1239")
            buildConfigField("int", "BROWSER_MCP_PORT", if (isolatedRuntimePreview) "25382" else "8768")
            // the Linux bridge for the Ubuntu chroot is packed (see hasChroot)
            buildConfigField("boolean", "HAS_CHROOT", "${hasChroot("debug")}")
            buildConfigField("boolean", "RUST_CODEX_PACKAGED", rustCodexPackaged.toString())
            buildConfigField("boolean", "RUST_BRIDGE_RELAY_PREVIEW", isolatedRuntimePreview.toString())
        }
        release {
            buildConfigField("int", "BRIDGE_PORT", "1240")
            buildConfigField("int", "HUB_PORT", "1241")
            buildConfigField("int", "BROWSER_MCP_PORT", "8769")
            buildConfigField("boolean", "HAS_CHROOT", "${hasChroot("release")}")
            buildConfigField("boolean", "RUST_CODEX_PACKAGED", rustCodexPackaged.toString())
            buildConfigField("boolean", "RUST_BRIDGE_RELAY_PREVIEW", "false")
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    base {
        // antiGem, antiGem-chroot or antiGem-x86_64
        archivesName.set("antiGem$apkSuffix")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
        disable += "ExpiredTargetSdkVersion"
    }

    buildFeatures {
      compose = true
      aidl = false
      buildConfig = true
      shaders = false
    }

    androidResources {
        noCompress += listOf("gz", "tgz", "tar.gz", "tar", "xz")
    }

    packaging {
      jniLibs {
        if (!isX86 || rustRuntimeJniDir != null) useLegacyPackaging = true
        keepDebugSymbols += setOf("**/libcrest_chroot.so", "**/libagclio_proot*.so")
        if (rustRuntimeJniDir != null) keepDebugSymbols += setOf("**/libagclio_runtime_core.so", "**/libagclio_local_bridge.so", "**/libagclio_codex_cloud.so")
      }
      resources {
        excludes += "/META-INF/{AL2.0,LGPL2.1}"
        excludes += "*.xsd"
        excludes += "**/*.xsd"
        excludes += "META-INF/INDEX.LIST"
        excludes += "META-INF/io.netty.versions.properties"
        excludes += "META-INF/DEPENDENCIES"
        excludes += "META-INF/LICENSE*"
        excludes += "META-INF/NOTICE*"
        // jcodings (pulled in by the editor's TextMate highlighting through joni) ships character-set converters
        // (Big5, EUC-JP, GBK…, 1.1 MB) that regex matching never uses; its Unicode tables (tables/CR_*) stay
        excludes += "tables/Transcoder_*"
      }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
  implementation(project(":core-domain"))
  implementation(project(":protocol-paseo"))
  implementation(project(":protocol-agy-proto"))
  implementation(project(":core-ui-resources"))
  implementation(project(":core-agent-api"))
  implementation(project(":core-bridge-api"))
  implementation(project(":core-prefs"))
  implementation(project(":core-runtime"))
  implementation(project(":core-device"))
  implementation(project(":core-ui-theme"))
  implementation(project(":core-designsystem"))
  implementation(project(":core-navigation"))
  implementation(project(":core-engine"))
  implementation(project(":core-network"))
  implementation(project(":feature-web"))
  implementation(project(":core-bridge"))
  implementation(project(":agent-paseo"))
  implementation(project(":agent-providers"))
  implementation(project(":core-ui-components"))
  implementation(project(":core-terminal-view"))
  implementation(project(":feature-files"))
  implementation(project(":feature-run"))
  implementation(project(":feature-settings"))
  implementation(project(":feature-chat"))
  implementation(project(":feature-ide"))
  implementation("dev.rikka.shizuku:api:13.1.5")
  implementation("dev.rikka.shizuku:provider:13.1.5")

  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)
  implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
  implementation("androidx.work:work-runtime-ktx:2.10.0")

  // Arch Components
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)

  // Compose
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.material.icons.extended)
  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  // Instrumented tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Networking and Serialization
  implementation(libs.okhttp)
  implementation(libs.okhttp.sse)
  implementation(libs.androidx.webkit)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.androidx.datastore.preferences)

  // Image Loading (Coil for Markdown Images and IDE Asset Viewer)
  implementation("io.coil-kt:coil-compose:2.7.0")
  implementation("io.coil-kt:coil-svg:2.7.0")

  // Native Android JLaTeXMath / LaTeX Renderer (Pure Android Canvas, Zero WebViews)
  implementation("io.noties.markwon:ext-latex:4.6.2")
  implementation("ru.noties:jlatexmath-android:0.2.0")

  // Pure Java/Kotlin SSH Client (Persistent Termux SSH connection pool)
  implementation("com.github.mwiede:jsch:0.2.20")

  // HTML Parser & Web Content Scraper (Free Web Search & Webpage Reader)
  implementation("org.jsoup:jsoup:1.18.3")

  // Archive and Compression Utilities (Supports tar, xz, ar, deb extraction)
  implementation("org.apache.commons:commons-compress:1.26.1")
  implementation("org.tukaani:xz:1.9")

  // Termux Terminal Emulator with Native PTY Support (Terminal View is compiled from source)
  implementation("com.github.termux.termux-app:terminal-emulator:v0.118.3")
  implementation("com.google.guava:listenablefuture:1.0")

  // Local tests: jUnit, coroutines, Android runner
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)

  // Instrumented tests: jUnit rules and runners
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)

  // Wire Protobuf & gRPC runtime
  implementation(libs.wire.runtime)
  implementation(libs.wire.grpc.client)

  // Navigation
  implementation(libs.androidx.navigation3.ui)
  implementation(libs.androidx.navigation3.runtime)
  implementation(libs.androidx.lifecycle.viewmodel.navigation3)
}

configurations.all {
  resolutionStrategy {
    force("com.squareup.okhttp3:okhttp:4.12.0")
    force("com.squareup.okhttp3:okhttp-android:4.12.0")
  }
}

// Wire Protobuf & gRPC generation now lives in :protocol-agy-proto

// What decides the bridge binary: its Go sources and modules (version.json is embedded, synced above), the Go toolchain
// and the target. Declared so Gradle skips `go build` when none changed and rebuilds when any does; the output file is
// declared too, so a deleted or replaced binary is rebuilt rather than reused.
val goVersion: Provider<String> = providers.exec { commandLine("go", "version") }.standardOutput.asText
fun Exec.declareBridgeInputs(goos: String, goarch: String, extra: String = "") {
  val sources = layout.projectDirectory.dir("../agy_ide_bridge")
  inputs.files(fileTree(sources) {
    include("**/*.go", "go.mod", "go.sum", "pkg/buildinfo/version.json")
    exclude("**/*_test.go")
  }).withPropertyName("bridgeSources").withPathSensitivity(PathSensitivity.RELATIVE)
  inputs.property("goVersion", goVersion)
  inputs.property("goos", goos)
  inputs.property("goarch", goarch)
  inputs.property("cgoToolchain", extra)
}

// The bridge is built into build/ and shipped xz-compressed (13 MB -> 3.8 MB in the APK); the app unpacks it into the
// terminal's bin/ (LocalServerManager). Preset 6 compresses as well as -9e here, with an 8 MB dictionary, so unpacking
// needs little memory.
val agyIdeBridgeRaw = layout.buildDirectory.file("intermediates/agyIdeBridge/agy_ide_bridge")
val buildAgyIdeBridge = tasks.register<Exec>("buildAgyIdeBridge") {
  dependsOn(syncBridgeVersion) // the bridge embeds the app's version
  val bridgeSourceDir = layout.projectDirectory.dir("../agy_ide_bridge")
  val rawFile = agyIdeBridgeRaw.get().asFile
  outputs.file(rawFile)

  doFirst {
    rawFile.parentFile.mkdirs()
  }

  workingDir = bridgeSourceDir.asFile
  environment("GOOS", "android")
  environment("GOARCH", if (isX86) "amd64" else "arm64")
  if (isX86) {
    // Go links android/amd64 only through cgo (android/arm64 links on its own): the NDK's clang does it, from
    // ANDROID_NDK_HOME (set on GitHub's runners) or the newest NDK in the SDK
    val host = if (System.getProperty("os.name").startsWith("Mac")) "darwin-x86_64" else "linux-x86_64"
    val sdkDir = androidComponents.sdkComponents.sdkDirectory.get().asFile
    val ndkRoots = listOfNotNull(System.getenv("ANDROID_NDK_HOME"), System.getenv("ANDROID_NDK_LATEST_HOME")).map(::File) +
      (sdkDir.resolve("ndk").listFiles()?.sortedByDescending { it.name } ?: emptyList())
    val clang = ndkRoots.map { File(it, "toolchains/llvm/prebuilt/$host/bin/x86_64-linux-android24-clang") }.firstOrNull { it.exists() }
      ?: throw GradleException("The x86_64 build needs the Android NDK (Go links the bridge with its clang): install one in $sdkDir/ndk or set ANDROID_NDK_HOME")
    environment("CGO_ENABLED", "1")
    environment("CC", clang.absolutePath)
    declareBridgeInputs("android", "amd64", clang.absolutePath + ":" + clang.lastModified())
  } else {
    environment("CGO_ENABLED", "0")
    declareBridgeInputs("android", "arm64")
  }
  commandLine("go", "build", "-ldflags=-s -w", "-o", rawFile.absolutePath, "main.go")
}

// The rooted Ubuntu chroot runs a plain Linux build of the bridge: the Android one asks for Android's linker
// (/system/bin/linker64), which a chroot does not have. Static (no cgo), so it runs on any glibc or musl rootfs.
val agyIdeBridgeLinuxRaw = layout.buildDirectory.file("intermediates/agyIdeBridge/agy_ide_bridge_linux")
val buildAgyIdeBridgeLinux = tasks.register<Exec>("buildAgyIdeBridgeLinux") {
  dependsOn(syncBridgeVersion)
  val bridgeSourceDir = layout.projectDirectory.dir("../agy_ide_bridge")
  val rawFile = agyIdeBridgeLinuxRaw.get().asFile
  outputs.file(rawFile)
  declareBridgeInputs("linux", if (isX86) "amd64" else "arm64")

  doFirst {
    rawFile.parentFile.mkdirs()
  }

  workingDir = bridgeSourceDir.asFile
  environment("GOOS", "linux")
  environment("GOARCH", if (isX86) "amd64" else "arm64")
  environment("CGO_ENABLED", "0")
  commandLine("go", "build", "-ldflags=-s -w", "-o", rawFile.absolutePath, "main.go")
}

// Remove the generated files left in the source tree by older builds before merging assets.
val deleteLegacyPackagedAssets = tasks.register<Delete>("deleteLegacyPackagedAssets") {
  val bin = layout.projectDirectory.dir("src/main/assets/bin")
  delete(
    listOf("agy_ide_bridge", "agy_ide_bridge.xz", "agy_ide_bridge.sha256", "agy_ide_bridge_linux.xz")
      .map { bin.file(it) },
    listOf("backup_bootstrap", "backup_chats", "restore_chats", "backup_projects", "restore_projects", "git_clone", "paseo-team")
      .map { bin.file(it) },
  )
}

val compressAgyIdeBridge = tasks.register<Exec>("compressAgyIdeBridge") {
  dependsOn(buildAgyIdeBridge)
  val binDir = layout.buildDirectory.dir("intermediates/agyIdeBridge/assets").get().asFile
  val rawFile = agyIdeBridgeRaw.get().asFile
  val shaFile = File(binDir, "agy_ide_bridge.sha256")
  // declared, so Gradle knows the asset changed: without it mergeDebugAssets could package the bridge of an earlier
  // build (seen when switching -Pabi); unchanged bridge bytes skip the compression
  inputs.file(rawFile)
  outputs.files(File(binDir, "agy_ide_bridge.xz"), shaFile)

  doFirst {
    binDir.mkdirs()
  }

  commandLine("sh", "-c", "xz -6 -T1 -c \"$1\" > \"$2\"", "sh", rawFile.absolutePath, File(binDir, "agy_ide_bridge.xz").absolutePath)

  doLast {
    val digest = MessageDigest.getInstance("SHA-256")
    rawFile.inputStream().use { input ->
      val buf = ByteArray(64 * 1024)
      while (true) {
        val read = input.read(buf)
        if (read <= 0) break
        digest.update(buf, 0, read)
      }
    }
    val hex = digest.digest().joinToString("") { b -> "%02x".format(b) }
    shaFile.writeText("$hex\n")
  }
}

abstract class PackagedAssetsTask : Sync() {
  @get:OutputDirectory
  abstract val assetDirectory: DirectoryProperty

  init {
    into(assetDirectory)
  }
}

/**
 * am.apk: the Java code of the Linux system's `am` command (termux-am), built from the termux-am submodule
 * (termux/TermuxAm, see termux-am-build/build.gradle.kts) so that it sends intents as ai.antigem. Termux's own one says
 * com.termux, which Android refuses for this app; TermuxRelocation puts ours in place of it. Each app variant gets the
 * same build type of it (debug app: debug am.apk, release app: release am.apk) as assets/bin/am.apk, from its own
 * generated folder so variants built together can't mix them up.
 */
abstract class TermuxAmAssetTask : DefaultTask() {
    @get:InputFiles
    abstract val apkDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val apk = apkDir.get().asFile.listFiles { f -> f.extension == "apk" }?.singleOrNull()
            ?: throw GradleException("termux-am: no single .apk in ${apkDir.get().asFile}")
        val bin = outputDir.get().asFile.resolve("bin")
        bin.deleteRecursively()
        bin.mkdirs()
        apk.copyTo(File(bin, "am.apk"), overwrite = true)
    }
}

/**
 * The Linux build of the bridge for the Ubuntu chroot, xz-compressed into <outputDir>/bin/agy_ide_bridge_linux.xz (the
 * app unpacks it in ChrootManager.linuxBridgeFile). Used by independent ARM64 Linux and rooted chroot.
 */
abstract class LinuxBridgeAssetTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val rawBridge: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun compress() {
        val bin = outputDir.get().asFile.resolve("bin")
        bin.deleteRecursively()
        bin.mkdirs()
        val out = File(bin, "agy_ide_bridge_linux.xz")
        // preset 6 with an 8 MB dictionary, like the Android bridge: little memory to unpack
        val xz = ProcessBuilder("xz", "-6", "-T1", "-c", rawBridge.get().asFile.absolutePath)
            .redirectOutput(out)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
        if (xz.waitFor() != 0) throw GradleException("xz failed to compress ${rawBridge.get().asFile}")
    }
}

abstract class ChangelogHistory : ValueSource<String, ChangelogHistory.Parameters> {
    interface Parameters : ValueSourceParameters {
        val repoDir: DirectoryProperty
    }

    override fun obtain(): String? = git(parameters.repoDir.get().asFile, "log", "--format=%H %cI", "--", "version.json")

    companion object {
        fun git(repoDir: File, vararg args: String): String? = try {
            val process = ProcessBuilder(listOf("git", "-C", repoDir.absolutePath) + args)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            val out = process.inputStream.bufferedReader().use { it.readText() }
            if (process.waitFor() == 0) out else null
        } catch (_: Exception) {
            null
        }
    }
}

// Changelog: the app's "What's new" page is built from the git history of version.json, one entry per version_code
// (the newest commit of each wins, dated by that commit). The version.json being built is used for its own version, so
// an uncommitted bump shows up too. Needs the full history: CI checks out with fetch-depth 0. Without git (or with a
// shallow clone) only the current version is listed.
abstract class GenerateChangelogTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val versionJson: RegularFileProperty

    @get:Input
    @get:Optional
    abstract val gitHistory: Property<String>

    @get:Internal
    abstract val repoDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    private fun changesOf(raw: Any?): List<String> = when (raw) {
        is List<*> -> raw.map { it.toString() }
        is String -> raw.split('\n')
        else -> emptyList()
    }.map { it.trim().trimStart('•', '-', '*', ' ').trim() }.filter { it.isNotEmpty() }

    @Suppress("UNCHECKED_CAST")
    private fun parse(text: String): Map<String, Any?>? = try {
        groovy.json.JsonSlurper().parseText(text) as? Map<String, Any?>
    } catch (_: Exception) {
        null
    }

    private fun kotlinString(s: String) = "\"" + s
        .replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")
        .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""

    @TaskAction
    fun generate() {
        data class Entry(val code: Int, val name: String, val date: String?, val changes: List<String>)
        val byCode = LinkedHashMap<Int, Entry>()

        // newest first: the first commit seen for a version_code is its latest edit
        val log = gitHistory.orNull
        val repo = repoDir.get().asFile
        if (log == null) logger.warn("Changelog: git history unavailable, listing only the current version")
        else if (ChangelogHistory.git(repo, "rev-parse", "--is-shallow-repository")?.trim() == "true") logger.warn("Changelog: shallow clone, older versions may be missing")
        log.orEmpty().lineSequence().filter { it.isNotBlank() }.forEach { line ->
            val sha = line.substringBefore(' ')
            val date = line.substringAfter(' ').take(10)
            val json = ChangelogHistory.git(repo, "show", "$sha:version.json")?.let(::parse) ?: return@forEach
            val code = (json["version_code"] as? Number)?.toInt() ?: return@forEach
            if (code in byCode) return@forEach
            byCode[code] = Entry(code, json["version_name"]?.toString() ?: "?", date, changesOf(json["changelog"]))
        }

        parse(versionJson.get().asFile.readText())?.let { json ->
            val code = (json["version_code"] as? Number)?.toInt() ?: return@let
            byCode[code] = Entry(code, json["version_name"]?.toString() ?: "?", byCode[code]?.date, changesOf(json["changelog"]))
        }

        val body = byCode.values.sortedByDescending { it.code }.joinToString(",\n") { e ->
            "        ChangelogEntry(${e.code}, ${kotlinString(e.name)}, ${e.date?.let(::kotlinString) ?: "null"}, listOf(" +
                e.changes.joinToString(", ") { kotlinString(it) } + "))"
        }
        val source = """
            |package ai.antigem.data.changelog
            |
            |// Generated by the generateChangelog Gradle task from the git history of version.json. Do not edit.
            |internal object GeneratedChangelog {
            |    val entries: List<ChangelogEntry> = listOf(
            |$body
            |    )
            |}
            |""".trimMargin()

        val out = outputDir.get().asFile.resolve("ai/antigem/data/changelog/GeneratedChangelog.kt")
        // Anything else in the folder is left over from an older build (e.g. the com/example/gemini one from master)
        // and would be compiled too
        outputDir.get().asFile.walkBottomUp()
            .filter { it != out && it != outputDir.get().asFile && !out.startsWith(it) }
            .forEach { it.delete() }
        out.parentFile.mkdirs()
        if (!out.exists() || out.readText() != source) out.writeText(source)
    }
}

val generateChangelog = tasks.register<GenerateChangelogTask>("generateChangelog") {
    versionJson.set(versionFile)
    val checkout = rootProject.layout.projectDirectory
    repoDir.set(checkout)
    gitHistory.set(providers.of(ChangelogHistory::class) {
        parameters.repoDir.set(checkout)
    })
    outputDir.set(layout.buildDirectory.dir("generated/changelog/kotlin"))
}
androidComponents {
    onVariants { variant ->
        variant.sources.kotlin?.addGeneratedSourceDirectory(generateChangelog, GenerateChangelogTask::outputDir)

        val packagedAssets = tasks.register<PackagedAssetsTask>("package${variant.name.replaceFirstChar { it.uppercase() }}GeneratedAssets") {
            dependsOn(deleteLegacyPackagedAssets)
            from(compressAgyIdeBridge) { into("bin") }
            from(rootProject.layout.projectDirectory.dir("scripts")) {
                include(
                    "backup_bootstrap.sh", "backup_chats.sh", "restore_chats.sh", "backup_projects.sh",
                    "restore_projects.sh", "git_clone.sh", "paseo-team.sh",
                )
                rename { it.removeSuffix(".sh") }
                into("bin")
            }
            from(rootProject.layout.projectDirectory.dir("extension_docs")) { into("extension-docs") }
        }
        variant.sources.assets?.addGeneratedSourceDirectory(packagedAssets, PackagedAssetsTask::assetDirectory)


        // Debug builds are their own app, ai.antidev ("AntiGem Dev"), so they install next to the release one. It must
        // have the length of com.termux (10): the Termux packages are rewritten for it byte for byte.
        // TEMPORARY: x86_64 debug builds stay ai.antigcn while the x86_64 rootfs is made on the emulator (its backup
        // must have ai.antigcn paths). Remove `&& !isX86` once that rootfs is hosted.
        if (variant.buildType == "debug" && !isX86) {
            variant.applicationId.set(if (isolatedRuntimePreview) "ai.antexec" else "ai.antidev")
        }

        val amBuildType = if (variant.buildType == "release") "release" else "debug"
        val termuxAm = tasks.register<TermuxAmAssetTask>("termuxAm${variant.name.replaceFirstChar { it.uppercase() }}") {
            dependsOn(":termux-am:assemble${amBuildType.replaceFirstChar { it.uppercase() }}")
            apkDir.set(project(":termux-am").layout.buildDirectory.dir("outputs/apk/$amBuildType"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(termuxAm, TermuxAmAssetTask::outputDir)

        // ARM64 independent Linux and the rooted chroot use the same Linux bridge asset.
        val linuxBridge = tasks.register<LinuxBridgeAssetTask>("linuxBridgeAsset${variant.name.replaceFirstChar { it.uppercase() }}") {
            dependsOn(buildAgyIdeBridgeLinux)
            rawBridge.set(agyIdeBridgeLinuxRaw)
        }
        variant.sources.assets?.addGeneratedSourceDirectory(linuxBridge, LinuxBridgeAssetTask::outputDir)
    }
}
